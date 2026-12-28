package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.GrantOpener
import com.autonomousone.messages.companion.data.MirrorMeta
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
    private var elapsed = 0L
    private var linkedId = CryptoFixtures.DEVICE
    private val revoked = mutableListOf<String>()
    private var pin = phone.tablet.pinned()

    /** What the tablet has stored as its access, once a statement changed it. */
    private var granted: Set<String>? = null
    private var historyFrom: Long? = null
    private var keystoreDown = false
    private var unwraps = 0
    private var finishedUnlinks = 0
    private var finishUnlink: suspend () -> Unit = { finishedUnlinks++ }
    private var revoke: suspend (String) -> Unit = { revoked += it }

    private val keys = MirrorKeyStore(db, object : KeyWrapper {
        override fun wrap(raw: ByteArray) = raw.joinToString(",")
        override fun unwrap(wrapped: String): ByteArray {
            check(!keystoreDown) { "Keystore busy" }
            unwraps++
            return wrapped.split(",").map { it.toByte() }.toByteArray()
        }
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
                linkedId, server,
                GrantOpener(CryptoFixtures.DEVICE, scalar, CryptoFixtures.point(encryption), pin), scalar,
                readsContacts = granted?.contains("CONTACTS_READ") ?: true,
                pinned = pin,
                historyFrom = historyFrom,
            )
        },
        onRevoked = { revoke(it) },
        finishUnlink = { finishUnlink() },
        saveAccess = { _, capabilities -> granted = capabilities },
        clock = { clock },
        elapsed = { elapsed },
        keyTimeoutMs = 200,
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

    /** A caller that notifies, as it should. */
    private fun run() = runBlocking {
        sync.sync("test").also { sync.confirmNotified(it.newIncoming.map { m -> m.messageId }) }
    }
    /** A caller that goes on while there is more, as it should; returns every outcome. */
    private fun settle(): List<SyncOutcome> {
        val outcomes = mutableListOf(run())
        while (outcomes.last().moreToDo) {
            check(outcomes.size < 100) { "no progress" }
            outcomes += run()
        }
        return outcomes
    }
    private fun unconfirmed() = runBlocking { sync.sync("test") }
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
        assertEquals(listOf("m0", "m1"), ids(dropped))
        assertEquals(2, db.count("mirror_messages"))

        server.intercept = { null }
        val resumed = run()
        assertTrue(resumed.caughtUp)
        assertEquals("the confirmed ones are not repeated", (2..4).map { "m$it" }, ids(resumed))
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

    @Test fun theLockedWalkGoesOnUntilItEndsAndKeepsFetchingNewMessages() {
        assertTrue(run().caughtUp)
        server.deltaPageSize = 5_000
        repeat(2_100) { server.events += phone.message("m%04d".format(it), LINKED_AT) }
        run()
        grantKeys()
        server.calls.clear()
        assertTrue(settle().last().caughtUp)
        assertEquals("body-m2099", message("m2099")!!.body)
        assertNull(meta("keys.retryLocked"))
        assertEquals("delta runs again between pieces of the walk", 2, server.calls.count { it.startsWith("sync") })
    }

    @Test fun aRunningWalkFinishesBeforeOneMoreStarts() {
        assertTrue(run().caughtUp)
        server.deltaPageSize = 5_000
        repeat(500) { server.events += phone.message("m%04d".format(it), LINKED_AT) }
        run()
        db.failWalk = { it == 2 }
        grantKeys()
        assertFalse("a walk is still pending", run().caughtUp)
        val position = meta("keys.retryLocked")!!
        assertTrue(position.isNotEmpty())

        db.failWalk = { false }
        db.lockedAfter.clear()
        server.keyring += phone.spareGrant(1)
        assertTrue(run().caughtUp)
        assertEquals("it goes on where it was", position, db.lockedAfter.first())
        assertEquals("and then once more", 1, db.lockedAfter.count { it == null })
        assertNull(meta("keys.retryLocked"))
    }

    @Test fun keysThatArriveDuringTheSnapshotOpenItsRowsInTheSameSync() {
        repeat(100) { server.row(phone.message("m%03d".format(it), LINKED_AT + it)) }
        server.snapshotPageSize = 10
        val later = listOf(phone.historyGrant(), phone.accountGrant())
        server.intercept = {
            if (it == "next 20") server.keyring += later
            null
        }
        assertTrue(run().caughtUp)
        assertEquals("body-m000", message("m000")!!.body)
        assertEquals("body-m099", message("m099")!!.body)
        val keyrings = server.calls.count { it == "keyring" }
        assertTrue("bounded: $keyrings", keyrings in 2..3)
        assertTrue("asked while loading", server.calls.indexOf("next 90") > server.calls.lastIndexOf("keyring"))
    }

    @Test fun aPhoneBookOfSeveralChunksArrivesWhole() {
        server.keyring += phone.contactsGrant()
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "old", 0, 1, "9999999" to "Gone")
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 0, 2, "1111111" to "First")
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 1, 2, "2222222" to "Second")
        server.contacts += phone.contacts("CONTACTS_CHANGED", "d1", 0, 1, "3333333" to "Changed")
        server.baseline = phone.sequence
        server.contactPageSize = 2
        grantKeys()
        assertTrue(run().caughtUp)
        fun name(number: String) = runBlocking { db.contactName(number) }
        assertEquals("First", name("1111111"))
        assertEquals("Second", name("2222222"))
        assertEquals("Changed", name("3333333"))
        assertNull(name("9999999"))
        server.calls.clear()
        run()
        assertTrue("loaded once", server.calls.none { it.startsWith("contacts") })
    }

    @Test fun thePhoneBookIsLoadedAgainWhenItsKeyArrives() {
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 0, 2, "1111111" to "First")
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 1, 2, "2222222" to "Second")
        server.baseline = phone.sequence
        bootstrapped()
        assertNull(runBlocking { db.contactName("1111111") })
        server.keyring += phone.contactsGrant()
        assertTrue(run().caughtUp)
        assertEquals("First", runBlocking { db.contactName("1111111") })
        assertEquals("Second", runBlocking { db.contactName("2222222") })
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
        assertFalse(run().caughtUp)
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
        assertTrue(run().caughtUp)
        assertEquals("the bad one does not hold back the rest", "7", meta("keys.grantCursor"))
        assertEquals(1, db.count("mirror_keys"))
    }

    @Test fun aBadKeyringGrantStopsNeitherTheCursorNorTheConversationGrants() {
        server.keyring += phone.historyGrant().copy(ciphertext = "AAAA")
        server.keyring += phone.accountGrant()
        server.grants += phone.tablet.conversationGrant(ByteArray(32)).copy(sequence = 7)
        assertTrue(run().caughtUp)
        assertTrue(sync.state.value.keysDegraded)
        assertEquals(2, db.count("mirror_keys"))
        assertTrue(meta("keys.keyringCursor") != null)
        assertEquals("7", meta("keys.grantCursor"))
    }

    @Test fun grantsSignedAfterAnAccessChangeAreAcceptedAndOlderOnesRejected() {
        bootstrapped()
        server.keyring += phone.historyGrantAt(9, "history-9")
        assertTrue(run().caughtUp)
        assertFalse(sync.state.value.keysDegraded)
        assertEquals("9", meta("keys.trustSequence"))
        val keys = db.count("mirror_keys")

        server.keyring += phone.historyGrantAt(8, "history-8")
        assertTrue(run().caughtUp)
        assertEquals("a replay is not installed", keys, db.count("mirror_keys"))
        assertEquals("9", meta("keys.trustSequence"))
        assertFalse(sync.state.value.keysDegraded)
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

    @Test fun anArrivalIsReportedAgainUntilItIsConfirmed() {
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT)
        assertEquals(listOf("m1"), ids(unconfirmed()))
        assertEquals(listOf("m1"), ids(unconfirmed()))
        runBlocking { sync.confirmNotified(listOf("m1")) }
        assertTrue(unconfirmed().newIncoming.isEmpty())
    }

    @Test fun aPassThatFailsStillReportsWhatArrived() {
        bootstrapped()
        server.deltaPageSize = 1
        server.events += phone.message("m1", LINKED_AT)
        server.events += phone.message("m2", LINKED_AT + 1)
        var requests = 0
        server.intercept = {
            if (it.startsWith("sync") && ++requests == 2) ApiResult.Network(java.io.IOException()) else null
        }
        val failed = run()
        assertFalse(failed.caughtUp)
        assertEquals(listOf("m1"), ids(failed))
        server.intercept = { null }
        assertEquals(listOf("m2"), ids(run()))
    }

    @Test fun anAckOfACursorTheServerNeverHadStartsOver() {
        bootstrapped()
        var once = true
        server.intercept = {
            if (it.startsWith("ack") && once) ApiResult.Http(400, "invalid_cursor", null).also { once = false } else null
        }
        assertTrue(run().caughtUp)
        assertEquals(2, server.starts)
        server.intercept = { if (it.startsWith("ack")) ApiResult.Http(500, "sync_ack_failed", null) else null }
        assertTrue(run().caughtUp)
        assertEquals(2, server.starts)
    }

    @Test fun aRestoredServerHasItsKeysReadFromTheStartAgain() {
        bootstrapped()
        runBlocking { db.putMeta(MirrorMeta("keys.grantCursor", "5000")) }
        server.calls.clear()
        run()
        assertTrue("grants 5000" in server.calls)
        // A restored server can number its grants and keyring from below where this tablet stopped.
        var once = true
        server.intercept = {
            if (it.startsWith("ack") && once) ApiResult.Http(400, "invalid_cursor", null).also { once = false } else null
        }
        server.calls.clear()
        assertTrue(run().caughtUp)
        assertTrue("grants 0" in server.calls)
    }

    @Test fun aConversationKnownFromItsMessagesKeepsTheThreadTheyName() {
        bootstrapped()
        server.events += phone.event(
            "MESSAGE_CREATED",
            org.json.JSONObject().put("messageId", "m1").put("direction", "in").put("body", "b")
                .put("dateMs", LINKED_AT).put("address", "+989121234567").put("androidThreadId", 12),
            messageId = "m1",
        )
        run()
        assertEquals(12L, conversation()!!.androidThreadId)
    }

    @Test fun aSnapshotThatKeepsExpiringStopsAfterTheRestarts(): Unit = bounded {
        grantKeys()
        repeat(150) { server.row(phone.message("m$it", LINKED_AT + it)) }
        server.intercept = { if (it == "next 100") ApiResult.SnapshotRequired else null }
        assertFalse(sync.sync("a").caughtUp)
        assertEquals(SyncError.SERVER, sync.state.value.error)
        assertEquals(3, server.starts)
        assertNull("the dead token is not kept", db.meta("snapshot.token"))
    }

    @Test fun aKeyStoreThatCannotAnswerStopsThePage() {
        bootstrapped()
        val cursor = meta("sync.cursor")
        server.events += phone.message("m1", LINKED_AT)
        keystoreDown = true
        assertFalse(run().caughtUp)
        assertEquals(SyncError.STORAGE, sync.state.value.error)
        assertEquals(cursor, meta("sync.cursor"))
        assertNull(message("m1"))
        keystoreDown = false
        assertEquals(listOf("m1"), ids(run()))
        assertFalse(message("m1")!!.locked)
    }

    @Test fun aKeyStoreThatCannotAnswerStopsTheLockedWalkWhereItIs() {
        assertTrue(run().caughtUp)
        server.events += phone.message("m1", LINKED_AT)
        run()
        grantKeys()
        keystoreDown = true
        assertFalse(run().caughtUp)
        assertEquals(SyncError.STORAGE, sync.state.value.error)
        assertEquals("", meta("keys.retryLocked"))
        keystoreDown = false
        assertTrue(run().caughtUp)
        assertEquals("body-m1", message("m1")!!.body)
    }

    @Test fun aPageReadsEachKeyAndConversationOnce() {
        bootstrapped()
        repeat(50) { server.events += phone.message("m$it", LINKED_AT + it) }
        unwraps = 0
        db.conversationQueries = 0
        assertTrue(unconfirmed().caughtUp)
        assertEquals(1, unwraps)
        // One for the page, then one per reported message at the end of the drain.
        assertEquals(51, db.conversationQueries)
    }

    @Test fun anUnsupportedGrantForAnotherDeviceDoesNotStopThePage() {
        bootstrapped()
        val theirs = phone.historyGrant().let { grant ->
            val envelope = CryptoFixtures.envelopeOf(grant).put("deviceId", "tablet-other").put("v", 4)
            grant.copy(
                cryptoVersion = 4, encoding = "envelope.v4",
                ciphertext = com.autonomousone.messages.security.MessageCrypto.b64(envelope.toString().toByteArray()),
            )
        }
        server.events += theirs
        server.events += phone.message("m1", LINKED_AT)
        assertEquals(listOf("m1"), ids(run()))
        assertFalse(sync.state.value.keysDegraded)
    }

    @Test fun aRateLimitWindowIsHonoured() {
        bootstrapped()
        server.intercept = { if (it.startsWith("sync")) ApiResult.Http(429, "rate_limited", 30_000) else null }
        assertFalse(run().caughtUp)
        server.intercept = { null }
        server.calls.clear()
        elapsed += 29_000
        clock += 24 * HOUR
        assertFalse(run().caughtUp)
        assertTrue("setting the clock does not end the window", server.calls.isEmpty())
        assertEquals(SyncError.SERVER, sync.state.value.error)
        elapsed += 2_000
        clock -= 48 * HOUR
        assertTrue(run().caughtUp)
    }

    @Test fun aNewLinkIsNotHeldByTheOldOnesRateLimit() {
        bootstrapped()
        server.intercept = { if (it.startsWith("sync")) ApiResult.Http(429, "rate_limited", 30_000) else null }
        assertFalse(run().caughtUp)
        server.intercept = { null }
        state.clear()
        db.wipe()
        linkedId = "tablet-2"
        state.link(LinkRecord(CryptoFixtures.ORIGIN, "token", "{}", setOf("READ_MESSAGES"), pin.copy(deviceId = linkedId)))
        server.calls.clear()
        run()
        assertTrue(server.calls.isNotEmpty())
    }

    @Test fun aWipeThatKeepsFailingStaysVisible() {
        bootstrapped()
        state.markUnlinking()
        finishUnlink = { error("disk full") }
        assertFalse(run().caughtUp)
        assertEquals(SyncError.STORAGE, sync.state.value.error)
    }

    @Test fun theCapOnArrivalsDropsTheOldestNeverAFreshOne() {
        bootstrapped()
        server.events += phone.message("fresh", LINKED_AT + HOUR)
        repeat(500) { server.events += phone.message("old%03d".format(it), LINKED_AT + it) }
        val arrived = ids(unconfirmed())
        assertEquals(500, arrived.size)
        assertEquals("fresh", arrived.last())
        assertFalse("old000" in arrived)
    }

    /** 2 100 messages that wait for keys, older than the link so that they never notify. */
    private fun longLockedHistory(locked: FakePhone = phone, rows: Int = 2_100) {
        assertTrue(run().caughtUp)
        server.deltaPageSize = 5_000
        repeat(rows) { server.events += locked.message("h%04d".format(it), LINKED_AT - 100 * HOUR) }
        run()
    }

    @Test fun aMessageArrivingMidWalkIsReportedBeforeTheWalkEnds() {
        longLockedHistory(rows = 4_100)
        grantKeys()
        // It arrives after the first piece of the walk.
        var deltas = 0
        server.intercept = {
            if (it.startsWith("sync") && ++deltas == 2) server.events += phone.message("new", LINKED_AT)
            null
        }
        val first = run()
        assertEquals(listOf("new"), ids(first))
        assertTrue(first.moreToDo)
        assertFalse(first.caughtUp)
        assertTrue("the walk goes on", meta("keys.retryLocked") != null)
        assertTrue(settle().last().caughtUp)
        assertEquals("body-h4099", message("h4099")!!.body)
    }

    @Test fun anArrivalThatIsNeverConfirmedDoesNotStallTheWalk() {
        longLockedHistory(rows = 4_100)
        grantKeys()
        server.events += phone.message("new", LINKED_AT)
        assertTrue(unconfirmed().moreToDo)
        val second = unconfirmed()
        assertTrue(second.caughtUp)
        assertEquals(listOf("new"), ids(second))
    }

    @Test fun cancellingDuringAWalkAgainAndAgainLosesNoArrival(): Unit = bounded {
        longLockedHistory()
        grantKeys()
        server.events += phone.message("new", LINKED_AT)
        var outcome: SyncOutcome? = null
        var attempts = 0
        // Each attempt is cancelled after a few more steps than the one before.
        while (outcome == null) {
            attempts++
            val running = async { sync.sync("a") }
            val asked = server.calls.size
            while (server.calls.size < asked + attempts.coerceAtMost(4) && !running.isCompleted) yield()
            if (attempts < 6) running.cancel()
            outcome = runCatching { running.await() }.getOrNull()
        }
        assertTrue(attempts > 1)
        assertEquals(listOf("new"), ids(outcome))
    }

    @Test fun rowsThatStayLockedAfterANewKeyDoNotHoldBackArrivals() {
        longLockedHistory(FakePhone())
        phone.sequence = 10_000 // the two phones number their events apart
        grantKeys()
        server.events += phone.message("new", LINKED_AT)
        assertEquals(listOf("new"), ids(run()))
        assertTrue(settle().last().caughtUp)
        assertNull(meta("keys.retryLocked"))
        assertTrue(message("h0000")!!.locked)
    }

    @Test fun anIncompletePhoneBookIsNotFetchedAgainUntilThereIsNews() {
        server.keyring += phone.contactsGrant()
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 0, 2, "1111111" to "First")
        server.baseline = phone.sequence
        bootstrapped()
        fun fetches() = server.calls.count { it.startsWith("contacts") }
        assertEquals(1, fetches())
        run()
        server.events += phone.message("m1", LINKED_AT)
        run()
        assertEquals("an unrelated event is no news", 1, fetches())

        val second = phone.contacts("CONTACTS_SNAPSHOT", "s1", 1, 2, "2222222" to "Second")
        server.contacts += second
        server.events += second
        assertTrue(run().caughtUp)
        assertEquals(2, fetches())
        assertEquals("Second", runBlocking { db.contactName("2222222") })
        assertEquals("First", runBlocking { db.contactName("1111111") })
        assertNull(meta("contacts.waitingAfter"))
    }

    @Test fun anAbandonedNewerPhoneBookGivesTheCompleteOneBeforeIt() {
        server.keyring += phone.contactsGrant()
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "whole", 0, 1, "1111111" to "Whole")
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "part", 0, 2, "2222222" to "Part")
        server.baseline = phone.sequence
        server.contactPageSize = 1
        grantKeys()
        assertTrue(run().caughtUp)
        assertEquals("Whole", runBlocking { db.contactName("1111111") })
        assertNull(runBlocking { db.contactName("2222222") })
        assertTrue(meta("contacts.waitingAfter") != null)
    }

    private fun name(number: String) = runBlocking { db.contactName(number) }

    /** A two-chunk book's chunk, its number naming both the book and the chunk. */
    private fun chunk(book: String, index: Int) = phone.contacts(
        "CONTACTS_SNAPSHOT", book, index, 2, "$book$index$book$index$book$index" to "$book$index",
    )

    @Test fun interleavedPhoneBooksGiveTheNewestCompleteOne() {
        server.keyring += phone.contactsGrant()
        for ((book, index) in listOf("7" to 0, "8" to 0, "7" to 1, "8" to 1)) server.contacts += chunk(book, index)
        server.baseline = phone.sequence
        server.contactPageSize = 1
        grantKeys()
        assertTrue(run().caughtUp)
        assertEquals("80", name("808080"))
        assertEquals("81", name("818181"))
        assertNull(name("707070"))
        assertNull(name("717171"))
        assertNull(meta("contacts.waitingAfter"))
    }

    @Test fun anIncompleteBookBetweenTheChunksOfAnotherDoesNotHideIt() {
        server.keyring += phone.contactsGrant()
        for ((book, index) in listOf("8" to 0, "7" to 0, "8" to 1)) server.contacts += chunk(book, index)
        server.baseline = phone.sequence
        server.contactPageSize = 1
        grantKeys()
        assertTrue(run().caughtUp)
        assertEquals("80", name("808080"))
        assertEquals("81", name("818181"))
        assertNull(name("707070"))
    }

    @Test fun aPhoneBookThatFailsToStoreLeavesTheOldOne() {
        bootstrapped()
        runBlocking { db.putContact(MirrorContact("1111111", "Kept")) }
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "whole", 0, 1, "2222222" to "Whole")
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "part", 0, 2, "3333333" to "Part")
        server.keyring += phone.contactsGrant()
        db.failContactWrite = true
        assertFalse(run().caughtUp)
        assertEquals(SyncError.STORAGE, sync.state.value.error)
        assertEquals("Kept", name("1111111"))

        db.failContactWrite = false
        assertTrue(run().caughtUp)
        assertEquals("Whole", name("2222222"))
        assertNull(name("1111111"))
    }

    @Test fun confirmedArrivalsAreForgotten() {
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT)
        unconfirmed()
        assertEquals(1, sync.reportedCount)
        runBlocking { sync.confirmNotified(listOf("m1")) }
        assertEquals(0, sync.reportedCount)
    }

    /** Each book is published whole, oldest first, and all of them lie in one server page. */
    private fun booksInOnePage(complete: Int, chunks: Int) {
        server.keyring += phone.contactsGrant()
        for (book in 1..complete) {
            for (index in 0 until chunks) {
                server.contacts += phone.contacts(
                    "CONTACTS_SNAPSHOT", "b$book", index, chunks, "${1_000_000 + book * 10 + index}" to "B$book-$index",
                )
            }
        }
    }

    private fun assertLoaded(book: Int, chunks: Int) {
        grantKeys()
        assertTrue(run().caughtUp)
        for (index in 0 until chunks) assertEquals("B$book-$index", name("${1_000_000 + book * 10 + index}"))
        assertNull(name("${1_000_000 + (book - 1) * 10}"))
    }

    @Test fun ofTenBooksInOnePageTheNewestIsLoaded() {
        booksInOnePage(complete = 10, chunks = 1)
        assertLoaded(book = 10, chunks = 1)
        assertNull(meta("contacts.waitingAfter"))
    }

    @Test fun ofSixLongerBooksInOnePageTheNewestIsLoaded() {
        booksInOnePage(complete = 6, chunks = 2)
        assertLoaded(book = 6, chunks = 2)
        assertNull(meta("contacts.waitingAfter"))
    }

    @Test fun anIncompleteNewestBookGivesTheNewestCompleteOfMany() {
        booksInOnePage(complete = 5, chunks = 1)
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "part", 0, 2, "3333333" to "Part")
        assertLoaded(book = 5, chunks = 1)
        assertNull(name("3333333"))
        assertTrue(meta("contacts.waitingAfter") != null)
    }

    @Test fun anArrivalWhoseConfirmationFailsIsStillRemembered() {
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT)
        unconfirmed()
        db.failMetaDelete = true
        assertTrue(runCatching { runBlocking { sync.confirmNotified(listOf("m1")) } }.isFailure)
        assertEquals(1, sync.reportedCount)
    }

    private fun statementReads() = server.calls.count { it.startsWith("statements") }

    @Test fun theAccessIsReadAtMostEveryFewMinutesAndAfterARefusalOrAResume() {
        bootstrapped()
        server.calls.clear()
        run()
        assertEquals(0, statementReads())
        elapsed += 5 * 60_000
        run()
        assertEquals(1, statementReads())
        runBlocking { sync.sync("resume") }
        assertEquals(2, statementReads())
        server.intercept = { if (it.startsWith("sync")) ApiResult.Http(403, "capability_denied", null) else null }
        run()
        server.intercept = { null }
        run()
        assertEquals(3, statementReads())
    }

    @Test fun contactsTakenAwayAreDeletedAndNothingOfThemIsStoredAfterwards() {
        server.keyring += phone.contactsGrant()
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 0, 1, "989121234567" to "Sara")
        server.baseline = phone.sequence
        server.row(phone.message("m1", LINKED_AT))
        bootstrapped()
        assertTrue(db.count("mirror_contacts") > 0)

        server.statements += phone.accessChange(8, "READ_MESSAGES")
        server.events += phone.contacts("CONTACTS_CHANGED", "d1", 0, 1, "2222222" to "New")
        // One that cannot be opened either.
        server.events += phone.contacts("CONTACTS_CHANGED", "d2", 0, 1, "3333333" to "Locked").copy(
            cryptoVersion = 2, ciphertext = FakePhone().contacts("CONTACTS_CHANGED", "x", 0, 1).ciphertext,
        )
        elapsed += 5 * 60_000
        server.calls.clear()
        run()

        assertEquals(setOf("READ_MESSAGES"), granted)
        assertEquals(0, db.count("mirror_contacts"))
        assertEquals("+989121234567", conversation()!!.title)
        assertTrue(server.calls.none { it.startsWith("contacts") })
        assertEquals(0, runBlocking { db.lockedMeta("locked:", 100) }.size)
    }

    @Test fun contactsGivenAreLoaded() {
        granted = setOf("READ_MESSAGES")
        server.keyring += phone.contactsGrant()
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 0, 1, "1111111" to "First")
        server.baseline = phone.sequence
        bootstrapped()
        assertEquals(0, db.count("mirror_contacts"))

        server.statements += phone.accessChange(8, "READ_MESSAGES", "CONTACTS_READ")
        elapsed += 5 * 60_000
        assertTrue(run().caughtUp)
        assertEquals("First", name("1111111"))
    }

    @Test fun onlyAStatementThePhoneSignedForThisTabletAfterItsLinkCounts() {
        bootstrapped()
        val forged = phone.accessChange(9, "READ_MESSAGES")
        forged.getJSONObject("payload").put("capabilities", org.json.JSONArray().put("READ_MESSAGES").put("READ_OTP"))
        server.statements += forged
        server.statements += FakePhone().accessChange(10, "READ_MESSAGES")
        server.statements += phone.accessChange(11, "READ_MESSAGES", device = "tablet-other")
        server.statements += phone.accessChange(7, "READ_MESSAGES")
        elapsed += 5 * 60_000
        run()
        assertNull(granted)

        server.statements += phone.accessChange(12, "READ_MESSAGES", "SEND_MESSAGES", "MANAGE_DEVICES")
        elapsed += 5 * 60_000
        run()
        assertEquals("never more than a tablet may hold", setOf("READ_MESSAGES", "SEND_MESSAGES"), granted)
    }

    @Test fun aSequenceTheServerMadeUpDoesNotHideTheStatementsThatFollow() {
        bootstrapped()
        val unsigned = phone.accessChange(9, "READ_MESSAGES")
        unsigned.put("trustSequence", Long.MAX_VALUE).getJSONObject("payload").put("trustSequence", 1L shl 50)
        server.statements += unsigned
        elapsed += 5 * 60_000
        run()
        assertNull(granted)

        server.statements += phone.accessChange(9, "READ_MESSAGES")
        elapsed += 5 * 60_000
        run()
        assertEquals(setOf("READ_MESSAGES"), granted)
    }

    @Test fun aStatementHeldBackAndDeliveredLaterStillCounts() {
        bootstrapped()
        server.statements += phone.accessChange(12, "READ_MESSAGES", device = "tablet-other")
        elapsed += 5 * 60_000
        run()
        server.statements += phone.accessChange(10, "READ_MESSAGES")
        elapsed += 5 * 60_000
        run()
        assertEquals(setOf("READ_MESSAGES"), granted)
    }

    @Test fun aGrantOfALaterSequenceHasTheAccessReadAtOnce() {
        bootstrapped()
        server.statements += phone.accessChange(9, "READ_MESSAGES")
        server.keyring += phone.historyGrantAt(9, "history-9")
        server.calls.clear()
        run()
        assertEquals(1, statementReads())
        assertEquals(setOf("READ_MESSAGES"), granted)

        // Also one that comes with the messages.
        server.statements += phone.accessChange(11, "READ_MESSAGES", "SEND_MESSAGES")
        server.events += phone.historyGrantAt(11, "history-11")
        server.calls.clear()
        run()
        assertEquals(1, statementReads())
        assertEquals(setOf("READ_MESSAGES", "SEND_MESSAGES"), granted)

        server.calls.clear()
        run()
        assertEquals("the same sequence again changes nothing", 0, statementReads())
    }

    @Test fun keysThatCouldNotBeFetchedAreTriedAgain() {
        bootstrapped()
        for (failure in listOf(ApiResult.Network(java.io.IOException()), ApiResult.Http(503, null, null))) {
            server.intercept = { if (it == "keyring") failure else null }
            assertFalse(run().caughtUp)
        }
        server.intercept = { null }
        assertTrue(run().caughtUp)
    }

    /** A row sealed with keys this tablet is never given, dated [dateMs]. */
    private fun sealedAway(other: FakePhone, id: String, dateMs: Long, conversation: String) =
        other.message(id, dateMs, conversation = conversation).copy(sortKey = dateMs)

    /** Old history in two conversations, one of them with a newer readable message. */
    private fun rowsAroundTheLink() {
        val other = FakePhone("earlier")
        server.row(sealedAway(other, "old-alone", LINKED_AT - HOUR, "alone"))
        server.row(other.summary(LINKED_AT - HOUR, 0, "alone").copy(sortKey = LINKED_AT - HOUR))
        server.row(sealedAway(other, "old-beside", LINKED_AT - HOUR, "c1"))
        server.row(sealedAway(other, "newer-locked", LINKED_AT + HOUR, "late"))
        server.row(phone.message("readable", LINKED_AT + HOUR).copy(sortKey = LINKED_AT + HOUR))
    }

    @Test fun aFromNowOnLinkDoesNotKeepWhatItWillNeverOpen() {
        historyFrom = LINKED_AT
        rowsAroundTheLink()
        grantKeys()
        assertTrue(run().caughtUp)
        assertNull(message("old-alone"))
        assertNull(message("old-beside"))
        assertNull("a conversation with nothing else", conversation("alone"))
        assertEquals(0, runBlocking { db.lockedMeta("locked:", 100) }.size)
        assertEquals("its key may be late", true, message("newer-locked")?.locked)
        assertEquals("body-readable", message("readable")!!.body)

        // What arrives after the snapshot locks as ever, however old.
        server.events += sealedAway(FakePhone("earlier").also { it.sequence = 100 }, "live", LINKED_AT - HOUR, "live")
        run()
        assertEquals(true, message("live")?.locked)
    }

    @Test fun aFullHistoryLinkKeepsRowsItCannotOpenYet() {
        rowsAroundTheLink()
        grantKeys()
        assertTrue(run().caughtUp)
        assertEquals(true, message("old-alone")?.locked)
        assertEquals(true, message("old-beside")?.locked)
        assertTrue(conversation("alone") != null)
    }

    @Test fun nothingIsLeftOutWhileTheKeysCannotBeRead() {
        historyFrom = LINKED_AT
        rowsAroundTheLink()
        grantKeys()
        server.intercept = { if (it == "keyring") ApiResult.Http(503, null, null) else null }
        assertFalse(run().caughtUp)
        assertEquals(true, message("old-beside")?.locked)
    }

    @Test fun aRowJustBeforeTheLinkIsKeptForTheClockDifference() {
        historyFrom = LINKED_AT
        server.row(sealedAway(FakePhone("earlier"), "near", LINKED_AT - 4 * 60_000, "near"))
        server.row(sealedAway(FakePhone("earlier").also { it.sequence = 10 }, "far", LINKED_AT - 6 * 60_000, "far"))
        grantKeys()
        assertTrue(run().caughtUp)
        assertEquals(true, message("near")?.locked)
        assertNull(message("far"))
    }

    @Test fun aKeyGrantedWhileTheSnapshotStartsIsAskedForBeforeARowIsLeftOut() {
        historyFrom = LINKED_AT
        val late = FakePhone("late").also { it.sequence = 100 }
        server.row(sealedAway(late, "old", LINKED_AT - HOUR, "c1"))
        grantKeys()
        server.intercept = {
            if (it == "start") {
                server.keyring += late.grantsFor(phone.tablet)
            }
            null
        }
        assertTrue(run().caughtUp)
        assertEquals("body-old", message("old")?.body)
    }

    @Test fun oneRejectedGrantDoesNotKeepTheOldHistory() {
        historyFrom = LINKED_AT
        rowsAroundTheLink()
        grantKeys()
        server.keyring += phone.historyGrant().copy(ciphertext = "AAAA")
        assertTrue(run().caughtUp)
        assertTrue(sync.state.value.keysDegraded)
        assertNull(message("old-alone"))
    }

    @Test fun onlyAFromNowOnCertificateSetsABoundary() {
        val signed = JSONObject().put("historyGrant", "FROM_NOW_ON").put("issuedAt", 5_000L)
        assertEquals(5_000L, SyncSession.historyFrom(signed.toString()))
        assertNull(SyncSession.historyFrom(signed.put("historyGrant", "FULL_HISTORY").toString()))
        assertNull(SyncSession.historyFrom("{}"))
        assertNull(SyncSession.historyFrom(null))
    }

    @Test fun arrivalsAreReportedBeforeThePhoneBookIsLoaded() {
        bootstrapped()
        server.contacts += phone.contacts("CONTACTS_SNAPSHOT", "s1", 0, 1, "1111111" to "First")
        server.keyring += phone.contactsGrant()
        server.events += phone.message("m1", LINKED_AT)
        server.calls.clear()
        val first = run()
        assertEquals(listOf("m1"), ids(first))
        assertTrue(first.moreToDo)
        assertTrue(server.calls.none { it.startsWith("contacts") })
        assertTrue(run().caughtUp)
        assertEquals("First", runBlocking { db.contactName("1111111") })
    }

    @Test fun aSlowKeyRequestDoesNotDelayMessages(): Unit = bounded {
        grantKeys()
        sync.sync("first")
        server.events += phone.message("m1", LINKED_AT)
        server.intercept = {
            if (it == "keyring") CompletableDeferred<Unit>().await()
            null
        }
        val outcome = sync.sync("a")
        assertFalse(outcome.caughtUp)
        assertEquals(listOf("m1"), ids(outcome))
        assertTrue(sync.state.value.keysDegraded)
    }

    @Test fun aSyncRetriesAnUnfinishedUnlink() {
        bootstrapped()
        finishedUnlinks = 0
        state.markUnlinking()
        finishUnlink = { finishedUnlinks++; state.clear() }
        server.calls.clear()
        assertFalse(run().caughtUp)
        assertEquals(1, finishedUnlinks)
        assertFalse(state.isCompanion)
        assertTrue(server.calls.isEmpty())
    }

    @Test fun aRevokedDrainEndsUnlinkedWithNothingLeft() {
        val keyRows = object : com.autonomousone.messages.companion.crypto.KeyStoreRows {
            var rows: Map<String, String>? = null
            override fun load() = rows
            override fun save(rows: Map<String, String>) { this.rows = rows }
            override fun clear() { rows = null }
        }
        val identity = com.autonomousone.messages.companion.crypto.SoftwareCompanionKeys(keyRows)
        identity.createIdentity()
        val unlinker = com.autonomousone.messages.companion.CompanionUnlinker(
            state, identity, barrier, { db.wipe() },
        ) { _, _ -> error("a revoked link is not reported back") }
        revoke = { unlinker.unlink(it, notifyServer = false) }
        bootstrapped()
        server.events += phone.message("m1", LINKED_AT)
        run()
        server.intercept = { if (it.startsWith("sync")) ApiResult.Revoked else null }

        assertFalse(run().caughtUp)

        assertEquals(com.autonomousone.messages.companion.LinkStatus.NONE, state.status.value)
        assertNull(keyRows.rows)
        assertEquals(
            0,
            listOf("mirror_messages", "mirror_conversations", "mirror_contacts", "mirror_keys", "mirror_meta")
                .sumOf { db.count(it) },
        )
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
        assertEquals(listOf("m1"), outcomes.flatMap { ids(it) }.distinct())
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
