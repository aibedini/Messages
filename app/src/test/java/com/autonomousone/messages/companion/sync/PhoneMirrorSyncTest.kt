package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.GrantOpener
import com.autonomousone.messages.companion.data.KeyWrapper
import com.autonomousone.messages.companion.data.MirrorContact
import com.autonomousone.messages.companion.data.MirrorKeyStore
import com.autonomousone.messages.companion.data.SqliteMirror
import com.autonomousone.messages.companion.net.ApiResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HOUR = 3_600_000L
private const val LINKED_AT = 1_000 * HOUR

class PhoneMirrorSyncTest {
    private val phone = FakePhone()
    private val server = FakeGmweb()
    private val db = SqliteMirror()
    private val state = CompanionState(MemoryRows())
    private val barrier = CompanionBarrier(state)
    private var clock = LINKED_AT
    private val revoked = mutableListOf<String>()
    private var pin = phone.tablet.pinned()

    private val keys = MirrorKeyStore(db, object : KeyWrapper {
        override fun wrap(raw: ByteArray) = raw.joinToString(",")
        override fun unwrap(wrapped: String) = wrapped.split(",").map { it.toByte() }.toByteArray()
        override fun forget(wrapped: String) = Unit
    })

    private fun engine() = PhoneMirrorSync(
        barrier = barrier,
        store = db,
        keys = keys,
        openSession = {
            val encryption = phone.tablet.encryption
            val scalar = CryptoFixtures.scalar(encryption)
            SyncSession(
                CryptoFixtures.DEVICE, server,
                GrantOpener(CryptoFixtures.DEVICE, scalar, CryptoFixtures.point(encryption), pin), scalar,
            )
        },
        onRevoked = { revoked += it },
        clock = { clock },
    )

    private val sync = engine()

    init {
        state.link(LinkRecord(CryptoFixtures.ORIGIN, "token", "{}", setOf("READ_MESSAGES"), pin))
    }

    private fun grantKeys() {
        server.keyring += phone.historyGrant()
        server.keyring += phone.accountGrant()
    }

    @After fun close() = db.connection.close()

    /** A lost cancellation or wake-up fails here instead of hanging the build. */
    private fun bounded(test: suspend kotlinx.coroutines.CoroutineScope.() -> Unit): Unit =
        runBlocking { kotlinx.coroutines.withTimeout(20_000) { test() } }

    private fun run() = runBlocking { sync.sync("test") }
    private fun message(id: String) = runBlocking { db.message(id) }
    private fun conversation(id: String = "c1") = runBlocking { db.conversation(id) }
    private fun meta(key: String) = runBlocking { db.meta(key) }
    private fun ids(outcome: SyncOutcome) = outcome.newIncoming.map { it.messageId }

    /** A first sync against an empty phone, so later events arrive as delta. */
    private fun bootstrapped() {
        grantKeys()
        assertTrue(run().caughtUp)
    }

    @Test fun anInterruptedSnapshotResumesWhereItStopped() {
        grantKeys()
        repeat(250) { server.row(phone.message("m$it", LINKED_AT + it)) }
        server.snapshotPageSize = 100
        server.intercept = { if (it == "next 200") ApiResult.Network(java.io.IOException()) else null }

        val first = run()
        assertFalse(first.caughtUp)
        assertEquals(SyncError.NETWORK, sync.state.value.error)
        assertTrue(sync.state.value.firstSync)
        assertEquals(200, db.count("mirror_messages"))

        server.intercept = { null }
        server.calls.clear()
        val second = run()
        assertTrue(second.caughtUp)
        assertEquals(1, server.starts)
        assertTrue(server.calls.toString(), "next 200" in server.calls)
        assertEquals(250, db.count("mirror_messages"))
        assertTrue("snapshot rows never notify", (first.newIncoming + second.newIncoming).isEmpty())
        assertEquals("${server.baseline}", meta("sync.cursor"))
        assertFalse(sync.state.value.firstSync)
    }

    @Test fun anExpiredSnapshotStartsAgain() {
        grantKeys()
        repeat(150) { server.row(phone.message("m$it", LINKED_AT + it)) }
        server.intercept = { if (it == "next 100") ApiResult.Network(java.io.IOException()) else null }
        run()
        var expired = true
        server.intercept = {
            if (it == "next 100" && expired) ApiResult.SnapshotRequired.also { expired = false } else null
        }
        assertTrue(run().caughtUp)
        assertEquals(2, server.starts)
        assertEquals(150, db.count("mirror_messages"))
    }

    @Test fun aSnapshotRowCarriesItsOrderAndAConversationRowItsType() {
        grantKeys()
        server.row(phone.summary(LINKED_AT, 2))
        server.row(phone.event("CONVERSATION_DELETED", JSONObject(), "gone"))
        server.row(phone.message("m1", LINKED_AT))
        assertTrue(run().caughtUp)
        assertEquals(1L + phone.sequence - 3, conversation()!!.sourceOrder)
        assertEquals(2, conversation()!!.unreadCount)
        assertTrue(conversation("gone")!!.tombstone)
        assertEquals("body-m1", message("m1")!!.body)
        assertEquals(phone.sequence, message("m1")!!.sourceOrder)
    }

    @Test fun anInvalidSnapshotPageCommitsNothing() {
        grantKeys()
        repeat(3) { server.row(phone.message("m$it", LINKED_AT + it)) }
        server.snapshotPageSize = 2
        server.intercept = {
            if (it != "start") null else ApiResult.Ok(
                JSONObject().put("token", "t").put("replicaGeneration", "gen-1").put("snapshotVersion", 1)
                    .put("baselineSequence", 3).put("expiresAt", 1).put("hasMore", false)
                    .put("nextCursor", JSONObject.NULL)
                    .put("rows", org.json.JSONArray().put(JSONObject(server.rows[0].toString()).put("position", 2))),
            )
        }
        assertFalse(run().caughtUp)
        assertEquals(SyncError.INVALID_RESPONSE, sync.state.value.error)
        assertEquals(0, db.count("mirror_messages"))
    }

    @Test fun aDropInTheMiddleOfDeltaLosesAndRepeatsNothing() {
        bootstrapped()
        repeat(5) { server.events += phone.message("m$it", LINKED_AT + it) }
        server.deltaPageSize = 2
        var requests = 0
        server.intercept = {
            if (it.startsWith("sync") && ++requests == 2) ApiResult.Network(java.io.IOException()) else null
        }
        val dropped = run()
        assertFalse(dropped.caughtUp)
        assertTrue("held until a drain ends", dropped.newIncoming.isEmpty())
        assertEquals(2, db.count("mirror_messages"))

        server.intercept = { null }
        val resumed = run()
        assertTrue(resumed.caughtUp)
        assertEquals((0..4).map { "m$it" }, ids(resumed))
        assertEquals(5, db.count("mirror_messages"))
        assertEquals(5, conversation()!!.unreadCount)
        assertEquals("ack ${phone.sequence}", server.calls.last())
    }

    @Test fun theSamePageTwiceChangesNothing() {
        bootstrapped()
        val before = phone.sequence
        server.events += phone.message("m1", LINKED_AT)
        assertEquals(listOf("m1"), ids(run()))
        val dump = db.dump()
        runBlocking { db.putMeta(com.autonomousone.messages.companion.data.MirrorMeta("sync.cursor", "$before")) }
        assertTrue(run().newIncoming.isEmpty())
        assertEquals(dump, db.dump())
    }

    @Test fun aMessageBeforeItsKeyGrantIsReadAndReportedOnceTheGrantArrives() {
        assertTrue(run().caughtUp)
        server.events += phone.message("m1", LINKED_AT)
        assertTrue(run().newIncoming.isEmpty())
        assertTrue(message("m1")!!.locked)
        assertEquals("", message("m1")!!.body)

        grantKeys()
        assertEquals(listOf("m1"), ids(run()))
        assertEquals("body-m1", message("m1")!!.body)
        assertFalse(message("m1")!!.locked)
        assertTrue(run().newIncoming.isEmpty())
    }

    @Test fun lockedRowsAreWalkedOnlyAfterANewKey() {
        assertTrue(run().caughtUp)
        server.events += phone.message("m1", LINKED_AT)
        run()
        run()
        assertEquals(0, db.lockedWalks)
        grantKeys()
        run()
        assertEquals(1, db.lockedWalks)
        server.events += phone.historyGrant()
        assertTrue(run().caughtUp)
        assertEquals("the same key granted again is not new", 1, db.lockedWalks)
    }

    @Test fun theLockedWalkIsBoundedAndContinuesInTheNextRun() {
        assertTrue(run().caughtUp)
        server.deltaPageSize = 5_000
        repeat(2_100) { server.events += phone.message("m%04d".format(it), LINKED_AT) }
        run()
        grantKeys()
        run()
        assertEquals("body-m1999", message("m1999")!!.body)
        assertTrue(message("m2099")!!.locked)
        run()
        assertEquals("body-m2099", message("m2099")!!.body)
    }

    @Test fun aGrantInsideThePageOpensTheMessagesOfThatPage() {
        assertTrue(run().caughtUp)
        server.events += phone.historyGrant()
        server.events += phone.message("m1", LINKED_AT)
        assertEquals(listOf("m1"), ids(run()))
    }

    @Test fun anUnsupportedVersionStopsThePageBeforeTheCursor() {
        bootstrapped()
        val cursor = meta("sync.cursor")
        server.events += phone.message("m1", LINKED_AT)
        for (bad in listOf(
            phone.message("m2", LINKED_AT).copy(cryptoVersion = 4, encoding = "envelope.v4"),
            phone.message("m3", LINKED_AT).copy(encoding = "envelope.v9"),
            phone.message("m4", LINKED_AT).copy(schemaVersion = 2),
            phone.historyGrant().copy(cryptoVersion = 4, encoding = "envelope.v4"),
        )) {
            server.events += bad
            assertFalse(run().caughtUp)
            assertEquals(SyncError.UPDATE_REQUIRED, sync.state.value.error)
            assertNull(message("m1"))
            assertEquals(cursor, meta("sync.cursor"))
            server.events.remove(bad)
        }
    }

    @Test fun anEventThatCannotBeTrustedIsSkipped() {
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT).copy(eventId = "other")
        server.events += phone.message("m2", LINKED_AT)
        assertTrue(run().caughtUp)
        assertNull(message("m1"))
        assertEquals("body-m2", message("m2")!!.body)
    }

    @Test fun aPageThatDoesNotAdvanceIsRejected(): Unit = bounded {
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT)
        server.intercept = {
            if (!it.startsWith("sync")) null else ApiResult.Ok(
                JSONObject().put("events", org.json.JSONArray().put(server.json(server.events[0])))
                    .put("nextCursor", 0).put("hasMore", true),
            )
        }
        assertFalse(sync.sync("test").caughtUp)
        assertEquals(SyncError.INVALID_RESPONSE, sync.state.value.error)
        assertNull(db.message("m1"))
    }

    @Test fun aKeyFailureShowsWhileMessagesStillReplicate() {
        server.keyring += phone.historyGrant().copy(cryptoVersion = 4, encoding = "envelope.v4")
        server.events += phone.message("m1", LINKED_AT)
        assertTrue(run().caughtUp)
        assertEquals(SyncError.UPDATE_REQUIRED, sync.state.value.error)
        assertTrue(sync.state.value.keysDegraded)
        assertNull(meta("keys.keyringCursor"))
        assertTrue(message("m1")!!.locked)

        server.keyring.clear()
        server.intercept = { if (it == "keyring") ApiResult.Http(503, null, null) else null }
        assertTrue(run().caughtUp)
        assertTrue(sync.state.value.keysDegraded)
        assertNull(sync.state.value.error)
    }

    @Test fun aCancelledCallerLeavesNoSyncInProgress() = bounded {
        val asked = CompletableDeferred<Unit>()
        server.intercept = {
            asked.complete(Unit)
            CompletableDeferred<Unit>().await()
            null
        }
        val running = async { sync.sync("a") }
        asked.await()
        assertTrue(sync.state.value.syncing)
        running.cancel()
        running.join()
        assertFalse(sync.state.value.syncing)
    }

    @Test fun anUnusableTrustRootLeavesTheKeyCursors() {
        pin = pin.copy(rootSpkiB64 = "")
        grantKeys()
        val outcome = run()
        assertTrue("messages still replicate", outcome.caughtUp)
        assertTrue(sync.state.value.keysDegraded)
        assertNull(meta("keys.keyringCursor"))
        assertEquals(0, db.count("mirror_keys"))

        pin = phone.tablet.pinned()
        run()
        assertEquals(2, db.count("mirror_keys"))
        assertFalse(sync.state.value.keysDegraded)
    }

    @Test fun conversationGrantsAdvanceOnlyWhenEveryOneInstalls() {
        val good = phone.tablet.conversationGrant(ByteArray(32)).copy(sequence = 7)
        server.grants += good.copy(ciphertext = "AAAA", sequence = 6, eventId = "bad")
        server.grants += good
        run()
        assertNull(meta("keys.grantCursor"))
        server.grants.removeAt(0)
        run()
        assertEquals("7", meta("keys.grantCursor"))
    }

    @Test fun aNewGenerationRestartsTheSnapshotButKeepsOutboxKeysAndContacts() {
        bootstrapped()
        server.events += phone.message("old", LINKED_AT)
        run()
        runBlocking { db.putContact(MirrorContact("1111111", "Sara")) }
        db.execute(
            "INSERT INTO mirror_outbox (clientMessageId, conversationId, recipient, body, state, createdAt, updatedAt) " +
                "VALUES ('o1', 'c1', 'x', 'y', 'QUEUED', 1, 1)",
        )
        server.generation = "gen-2"
        server.events.clear()
        server.row(phone.message("new", LINKED_AT))

        val outcome = run()
        assertTrue(outcome.caughtUp)
        assertNull(message("old"))
        assertEquals("body-new", message("new")!!.body)
        assertEquals(1, db.count("mirror_outbox"))
        assertEquals(2, db.count("mirror_keys"))
        assertEquals("Sara", runBlocking { db.contactName("1111111") })
        assertTrue(outcome.newIncoming.isEmpty())
        assertEquals("gen-2", meta("sync.generation"))
    }

    @Test fun snapshotRequiredRestartsTheSnapshot() {
        bootstrapped()
        var once = true
        server.intercept = {
            if (it.startsWith("sync") && once) ApiResult.SnapshotRequired.also { once = false } else null
        }
        assertTrue(run().caughtUp)
        assertEquals(2, server.starts)
    }

    @Test fun aMessageReadInALaterPageIsNotReported() {
        bootstrapped()
        server.deltaPageSize = 1
        server.events += phone.message("m1", LINKED_AT)
        server.events += phone.event("THREAD_READ", JSONObject().put("readAtMs", LINKED_AT))
        assertTrue(run().newIncoming.isEmpty())
    }

    @Test fun aMessageWhoseRevivingSummaryComesLaterIsReported() {
        bootstrapped()
        server.events += phone.event("CONVERSATION_DELETED", JSONObject())
        run()
        server.deltaPageSize = 1
        server.events += phone.message("m1", LINKED_AT)
        server.events += phone.summary(LINKED_AT, 1)
        assertEquals(listOf("m1"), ids(run()))
    }

    @Test fun backfilledHistoryDoesNotNotify() {
        bootstrapped()
        server.events += phone.message("before-link", LINKED_AT - HOUR)
        server.events += phone.message("just-before", LINKED_AT - 60_000)
        server.events += phone.message("after", LINKED_AT + HOUR)
        assertEquals(listOf("just-before", "after"), ids(run()))

        clock = LINKED_AT + 200 * HOUR
        server.events += phone.message("stale", LINKED_AT + 100 * HOUR)
        server.events += phone.message("recent", LINKED_AT + 199 * HOUR)
        assertEquals(listOf("recent"), ids(run()))
    }

    @Test fun aRevokedDeviceIsReportedOnceAndNothingElseIs() {
        bootstrapped()
        server.intercept = { if (it.startsWith("sync")) ApiResult.Revoked else null }
        assertFalse(run().caughtUp)
        assertEquals(listOf(CryptoFixtures.DEVICE), revoked)
    }

    @Test fun serverErrorsAndPortalsKeepEverything() {
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT)
        run()
        val dump = db.dump()
        for (answer in listOf(
            ApiResult.Http(502, null, null), ApiResult.Http(401, "unauthorized", null),
            ApiResult.Http(429, "rate_limited", 5_000), ApiResult.Ok(JSONObject().put("html", true)),
        )) {
            server.intercept = { answer }
            assertFalse(run().caughtUp)
            assertEquals(dump, db.dump())
        }
        assertTrue(revoked.isEmpty())
        assertTrue(state.isCompanion)
    }

    @Test fun callsDuringADrainCauseExactlyOneMorePass() = bounded {
        grantKeys()
        sync.sync("first")
        server.calls.clear()
        val gate = CompletableDeferred<Unit>()
        server.intercept = { if (it.startsWith("sync")) gate.await().let { null } else null }
        val running = async { sync.sync("a") }
        while (server.calls.none { it.startsWith("sync") }) yield()
        val waiting = List(3) { async { sync.sync("b") } }
        repeat(5) { yield() }
        server.events += phone.message("m1", LINKED_AT)
        gate.complete(Unit)
        val outcomes = listOf(running.await()) + waiting.map { it.await() }
        assertEquals(2, server.calls.count { it == "keyring" })
        assertEquals(1, outcomes.sumOf { it.newIncoming.size })
        assertTrue(outcomes.all { it.caughtUp })
    }

    @Test fun unlinkCancelsAPageInFlightAndNothingIsWrittenAfterTheWipe() = bounded {
        grantKeys()
        sync.sync("first")
        server.events += phone.message("m1", LINKED_AT)
        val asked = CompletableDeferred<Unit>()
        server.intercept = {
            if (it.startsWith("sync")) { asked.complete(Unit); CompletableDeferred<Unit>().await() }
            null
        }
        val running = async { sync.sync("a") }
        asked.await()
        state.markUnlinking()
        barrier.exclusive { db.wipe() }
        assertFalse(running.await().caughtUp)
        assertEquals(0, db.count("mirror_messages") + db.count("mirror_meta") + db.count("mirror_keys"))

        server.calls.clear()
        assertFalse(sync.sync("b").caughtUp)
        assertTrue("nothing is downloaded while unlinking", server.calls.isEmpty())
    }
}
