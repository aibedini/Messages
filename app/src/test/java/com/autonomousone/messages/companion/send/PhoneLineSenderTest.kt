package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox
import com.autonomousone.messages.companion.data.SqliteMirror
import com.autonomousone.messages.companion.net.ApiResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private const val NOW = 1_000_000_000_000L
private const val DAY = 24 * 3_600_000L
private val SIM_A = "sim:v1:" + "a".repeat(32)
private val SIM_B = "sim:v1:" + "b".repeat(32)

class PhoneLineSenderTest {
    private val db = SqliteMirror()
    private val server = FakeSendServer()
    private val state = CompanionState(MemoryRows())
    private val barrier = CompanionBarrier(state)
    private var clock = NOW
    private var canSend = true
    private var canMarkRead = true
    private var linkedAs = CryptoFixtures.DEVICE
    private var forbidden = 0
    private var lines = linesState()
    private val revoked = mutableListOf<String>()
    private var queued = 0
    private var queueingFails = false
    private var ids = 0

    private fun engine() = PhoneLineSender(
        barrier = barrier,
        store = db,
        lines = { lines },
        openSession = {
            if (state.isLinked) SendSession(linkedAs, server, canSend, canMarkRead) else null
        },
        onForbidden = { forbidden++ },
        onRevoked = { revoked += it },
        onQueued = { check(!queueingFails); queued++ },
        clock = { clock },
        newId = { "id-${++ids}" },
    )

    private val sender = engine()

    init {
        state.link(LinkRecord(CryptoFixtures.ORIGIN, "token", "{}", emptySet(), CryptoFixtures.Tablet().pinned()))
        server.now = { clock }
        conversation()
    }

    @After fun close() = db.connection.close()

    private fun linesState(freshness: Freshness = Freshness.FRESH, presence: Presence = Presence.ONLINE) =
        PhoneLinesState(
            listOf(PhoneLine(SIM_A, 0, "one", "A", true), PhoneLine(SIM_B, 1, "two", "B", false)),
            SimDiscovery.OK, freshness, presence,
        )

    private fun conversation(
        id: String = "c1",
        address: String = "+989121234567",
        threadId: Long? = 7,
        preferred: String? = null,
        unread: Int = 0,
    ) = runBlocking {
        db.putConversation(
            MirrorConversation(
                id, address = address, androidThreadId = threadId, preferredSimRef = preferred,
                unreadCount = unread, lastAt = 50,
            ),
        )
    }

    private fun send(body: String = "hello", line: LineChoice = LineChoice.Default, conversation: String = "c1") =
        runBlocking { sender.send(conversation, body, line) }

    private fun queue(body: String = "hello", line: LineChoice = LineChoice.Default) =
        (send(body, line) as SendAdmission.Queued).clientMessageId

    private fun rejection(line: LineChoice = LineChoice.Default, body: String = "hello") =
        (send(body, line) as SendAdmission.Rejected).reason

    private fun flush(with: PhoneLineSender = sender) = runBlocking { with.flush() }
    private fun row(id: String) = runBlocking { db.outbox(id) }
    private fun rows() = runBlocking { db.allOutbox() }
    private fun view(id: String) = runBlocking {
        val row = db.outbox(id)!!
        SendStatus.of(row, SendMatch.exact(row, messages()))
    }

    private suspend fun messages() = db.allOutbox().flatMap {
        db.sendCandidates(it.clientMessageId, it.commandId, it.conversationId, it.body, it.createdAt - 120_000)
    }.distinct()

    /** A message the phone's SMS store wrote: it may carry neither id. */
    private fun unnamed(messageId: String, status: Int = -1, at: Long = clock, command: String? = null) = runBlocking {
        db.putMessage(MirrorMessage(messageId, "c1", "out", "hello", at, status, originCommandId = command))
    }

    private fun synced(clientId: String, status: Int = -1) = runBlocking {
        db.putMessage(MirrorMessage("m-$clientId", "c1", "out", "hello", 60, status, clientMessageId = clientId))
    }

    // ── admission ──

    @Test fun admissionOnlyWritesTheOutbox() {
        val id = queue()
        assertEquals(1, queued)
        assertEquals(0, server.keyFetches)
        assertTrue(server.posts.isEmpty())
        val row = row(id)!!
        assertEquals("hello", row.body)
        assertEquals("+989121234567", row.recipient)
        assertEquals(7L, row.androidThreadId)
        assertNull(row.payload)
        assertNull(row.idempotencyKey)
        assertEquals(SendStatus.WAITING_CONNECTION, SendStatus.of(row, null).status)
    }

    @Test fun thePhoneReadsExactlyWhatWasAdmitted() {
        val id = queue(line = LineChoice.Sim(SIM_B))
        assertFalse("still waiting for the phone", flush())
        val command = server.commands.values.single()
        val payload = server.opened(command)
        assertEquals(
            setOf("type", "phone", "body", "clientMessageId", "simRef", "androidThreadId"),
            payload.keys().asSequence().toSet(),
        )
        assertEquals("SEND_SMS", payload.getString("type"))
        assertEquals("+989121234567", payload.getString("phone"))
        assertEquals("hello", payload.getString("body"))
        assertEquals(id, payload.getString("clientMessageId"))
        assertEquals(SIM_B, payload.getString("simRef"))
        assertEquals(7L, payload.getLong("androidThreadId"))
        val body = command.body
        assertEquals("SEND_SMS", body.getString("type"))
        assertEquals("envelope.v1", body.getString("encoding"))
        assertEquals(1, body.getInt("schemaVersion"))
        assertEquals(1, body.getInt("cryptoVersion"))
        assertEquals("phone-1", body.getString("targetAgentId"))
        assertEquals(NOW + DAY, body.getLong("expiresAt"))
        assertEquals(SendStatus.WAITING_PHONE, SendStatus.of(row(id), null).status)
    }

    @Test fun theDefaultLineNamesNoSim() {
        queue()
        flush()
        assertFalse(server.opened(server.commands.values.single()).has("simRef"))
    }

    @Test fun aPinnedConversationSendsOnItsSimAndNeverFallsBack() {
        conversation(preferred = SIM_B)
        val id = queue()
        assertEquals(SIM_B, row(id)!!.simRef)
        assertEquals(SendRejection.PINNED_TO_OTHER_SIM, rejection(LineChoice.Sim(SIM_A)))
        lines = linesState().copy(lines = listOf(PhoneLine(SIM_A, 0, "one", "A", true)))
        assertEquals(SendRejection.SIM_UNAVAILABLE, rejection())
        assertEquals(1, rows().size)
    }

    @Test fun aNamedSimWaitsWithItsNameWhenTheListIsOutdated() {
        lines = linesState(Freshness.STALE)
        assertEquals(SIM_A, row(queue(line = LineChoice.Sim(SIM_A)))!!.simRef)
        conversation(preferred = SIM_B)
        lines = linesState(Freshness.OLD).copy(lines = emptyList())
        assertEquals("not listed in old news: the phone decides", SIM_B, row(queue())!!.simRef)
    }

    @Test fun aSimThatLeftThePhoneIsKnownBeforeARetry() {
        fun failed(id: String) = id.also {
            runBlocking { db.putOutbox(row(it)!!.copy(state = OutboxState.FAILED, errorCode = "SMS_SEND_FAILED")) }
        }
        val waiting = queue(line = LineChoice.Sim(SIM_A))
        val named = failed(queue(line = LineChoice.Sim(SIM_A)))
        val default = failed(queue("plain"))
        fun gone(id: String, remove: Boolean = false) =
            runBlocking { sender.takeFromGoneSim(id, confirmed = false, remove = remove) }
        assertEquals(null, gone(named))
        lines = linesState(Freshness.STALE).copy(lines = emptyList())
        assertEquals("old news proves nothing", null, gone(named))
        lines = linesState().copy(lines = listOf(PhoneLine(SIM_B, 1, "two", "B", true)))
        assertEquals("a row that cannot be retried stays", null, gone(waiting, remove = true))
        assertEquals(null, gone(default, remove = true))
        assertEquals("hello", gone(named))
        assertTrue(row(named) != null)
        assertEquals("hello", gone(named, remove = true))
        assertEquals(null, row(named))
    }

    @Test fun aRowThatIsWrittenIsReportedQueuedEvenIfArrangingTheFlushFails() {
        queueingFails = true
        assertTrue(send() is SendAdmission.Queued)
        assertEquals(1, rows().size)
    }

    @Test fun recipientsThatCannotBeRepliedToAreRejected() {
        conversation(address = "PARSIANBANK")
        assertEquals(SendRejection.NOT_REPLYABLE, rejection())
        conversation(address = "")
        assertEquals(SendRejection.NO_RECIPIENT, rejection())
        conversation(address = "***")
        assertEquals(SendRejection.NOT_REPLYABLE, rejection())
        assertEquals(SendRejection.NO_RECIPIENT, (send(conversation = "gone") as SendAdmission.Rejected).reason)
        assertTrue(rows().isEmpty())
        assertEquals(0, server.keyFetches)
    }

    @Test fun theOtherReasonsToRefuse() {
        assertEquals(SendRejection.EMPTY_BODY, rejection(body = "  "))
        conversation(threadId = null)
        assertEquals("the phone ignores a SIM without it", SendRejection.THREAD_UNAVAILABLE, rejection())
        conversation()
        lines = linesState(presence = Presence.NEVER_SEEN)
        assertEquals(SendRejection.PHONE_NEVER_SEEN, rejection())
        lines = linesState().copy(lines = emptyList(), discovery = SimDiscovery.NO_ACTIVE_SIM)
        assertEquals(SendRejection.NO_ACTIVE_SIM, rejection())
        lines = linesState()
        canSend = false
        assertEquals(SendRejection.SEND_NOT_ALLOWED, rejection())
        state.clear()
        assertEquals(SendRejection.NOT_LINKED, rejection())
        assertTrue(rows().isEmpty())
    }

    // ── one press, one SMS ──

    @Test fun aDeathAfterTheSaveReusesTheSameKeyAndBytes() = runBlocking {
        val id = queue()
        val saved = CompletableDeferred<Unit>()
        server.beforePost = { saved.complete(Unit); awaitCancellation() }
        val dying = launch { sender.flush() }
        withTimeout(5_000) { saved.await() }
        dying.cancel()
        dying.join()
        val before = row(id)!!
        assertEquals(before.payload, server.posts.single().getString("payload"))

        server.beforePost = { null }
        server.phoneKey = CryptoFixtures.pair()
        server.phoneId = "phone-2"
        flush(engine())
        val replay = server.posts.last()
        assertEquals(server.posts.first().toString(), replay.toString())
        assertEquals("the key is not fetched again", 1, server.keyFetches)
        assertEquals(1, server.commands.size)
    }

    @Test fun aLostReplyAndAReplayMakeOneCommand() {
        val id = queue()
        server.loseReply = true
        assertFalse(flush())
        assertNull(row(id)!!.commandId)
        assertEquals(SendStatus.WAITING_CONNECTION, SendStatus.of(row(id), null).status)
        server.loseReply = false
        flush()
        assertEquals(1, server.commands.size)
        assertEquals(server.commands.values.single().id, row(id)!!.commandId)
        assertEquals(server.posts[0].getString("payload"), server.posts[1].getString("payload"))
    }

    @Test fun flushesAtTheSameTimeMakeOneCommand() = runBlocking {
        queue()
        List(8) { async(kotlinx.coroutines.Dispatchers.Default) { sender.flush() } }.awaitAll()
        assertEquals(1, server.posts.size)
        assertEquals(1, server.keyFetches)
    }

    @Test fun aLaterMessageNeverOvertakesAnEarlierOne() {
        queue("first")
        clock++
        queue("second")
        server.beforePost = { ApiResult.Network(IOException()) }
        assertFalse(flush())
        assertEquals(1, server.posts.size)
        server.beforePost = { null }
        flush()
        assertEquals(listOf("first", "second"), server.commands.values.map { server.opened(it).getString("body") })
    }

    // ── failures ──

    @Test fun transientAnswersAreRetriedAndRefusalsAreNot() {
        val id = queue()
        for (status in listOf(408, 425, 429, 500, 503, 200, 302)) {
            server.beforePost = { ApiResult.Http(status, null, null) }
            assertFalse("$status", flush())
            assertEquals("$status", SendStatus.WAITING_CONNECTION, SendStatus.of(row(id), null).status)
            clock += 60_000 // past the window a 429 opens
        }
        server.beforePost = { ApiResult.Http(403, "send_messages_capability_required", null) }
        assertTrue(flush())
        assertEquals(SendStatus.FAILED, SendStatus.of(row(id), null).status)
    }

    @Test fun aRateLimitIsWaitedOut() {
        queue()
        server.beforePost = { ApiResult.Http(429, "send_rate_limit", 30_000) }
        assertFalse(flush())
        clock += 29_000
        assertFalse(flush())
        assertEquals(1, server.posts.size)
        server.beforePost = { null }
        clock += 2_000
        flush()
        assertEquals(1, server.commands.size)
    }

    @Test fun aNewLinkIsNotHeldByTheOldOnesRateLimit() {
        queue()
        server.beforePost = { ApiResult.Http(429, "send_rate_limit", 30_000) }
        flush()
        server.beforePost = { null }
        state.clear()
        flush() // the pass the unlink leaves behind
        linkedAs = "tablet-2"
        state.link(
            LinkRecord(
                CryptoFixtures.ORIGIN, "token", "{}", emptySet(),
                CryptoFixtures.Tablet().pinned().copy(deviceId = linkedAs),
            ),
        )
        flush()
        assertEquals(1, server.commands.size)
    }

    @Test fun aForbiddenAnswerAsksForTheAccessToBeReadAgain() {
        queue()
        server.beforePost = { ApiResult.Http(403, "capability_denied", null) }
        flush()
        assertEquals(1, forbidden)
    }

    @Test fun aRefusalOfTheFirstAttemptMayBeRetriedUnderANewId() {
        val id = queue()
        server.beforePost = { ApiResult.Http(400, "bad", null) }
        flush()
        assertEquals(CanRetry.YES, SendStatus.of(row(id), null).canRetry)
        server.beforePost = { null }
        assertTrue(runBlocking { sender.retry(id) })
        assertFalse("once", runBlocking { sender.retry(id) })
        val fresh = rows().single()
        assertNotEquals(id, fresh.clientMessageId)
        assertNull(fresh.payload)
        flush()
        assertEquals(1, server.commands.size)
        assertEquals(fresh.clientMessageId, server.opened(server.commands.values.single()).getString("clientMessageId"))
    }

    @Test fun aRefusalAfterALostReplyMayNotBeRetried() {
        val id = queue()
        server.loseReply = true
        flush()
        server.loseReply = false
        server.beforePost = { ApiResult.Http(403, "x", null) }
        flush()
        val view = SendStatus.of(row(id), null)
        assertEquals(SendStatus.FAILED, view.status)
        assertEquals(CanRetry.NO, view.canRetry)
        assertFalse(runBlocking { sender.retry(id) })
        assertEquals(1, rows().size)
    }

    @Test fun aPhoneKeyThatCannotBeUsedFailsBeforeAnyPost() {
        val id = queue()
        server.keyAnswer = ApiResult.Http(404, "primary_command_key_unavailable", null)
        flush()
        assertEquals(CanRetry.YES, SendStatus.of(row(id), null).canRetry)
        assertTrue(server.posts.isEmpty())
    }

    @Test fun commandStatesAndWhatMayBeRetried() {
        val cases = listOf(
            Triple("DELIVERED_TO_AGENT", null, SendStatus.WAITING_PHONE),
            Triple("ACCEPTED_BY_AGENT", null, SendStatus.PHONE_SENDING),
            Triple("EXECUTING", null, SendStatus.PHONE_SENDING),
            Triple("COMPLETED", null, SendStatus.SENT),
        )
        val id = queue()
        flush()
        val command = server.commands.values.single()
        for ((serverState, _, shown) in cases) {
            command.state = serverState
            flush()
            assertEquals(serverState, shown, SendStatus.of(row(id), null).status)
        }
        assertTrue("nothing left to do", flush())
        assertEquals(1, server.posts.size)
    }

    private fun failedWith(serverState: String, result: String?, claims: Int = 0): SendStatusView {
        val id = queue("m$ids")
        flush()
        val command = server.commands.values.last()
        command.state = serverState
        command.result = result
        command.claimGeneration = claims
        flush()
        return SendStatus.of(row(id), null)
    }

    @Test fun onlyASendThePhoneSurelyNeverMadeMayBeRetried() {
        for (sure in listOf("SMS_SEND_FAILED", "SIM_NOT_AVAILABLE", "UNSUPPORTED_COMMAND_TYPE", "deferred: x", "protocol_error: y")) {
            assertEquals(sure, CanRetry.YES, failedWith("FAILED", sure).canRetry)
        }
        for (unsure in listOf("COMMAND_INTERRUPTED_AFTER_SUBMIT", "eyJ2IjoxfQ", null)) {
            val view = failedWith("FAILED", unsure)
            assertEquals(SendStatus.FAILED, view.status)
            assertEquals("$unsure", CanRetry.NO, view.canRetry)
        }
        assertEquals(CanRetry.YES, failedWith("EXPIRED", null).canRetry)
        assertEquals("claimed", CanRetry.NO, failedWith("EXPIRED", null, claims = 1).canRetry)
    }

    @Test fun aCommandTheServerForgotIsUnconfirmed() {
        val id = queue()
        flush()
        server.commands.clear()
        flush()
        assertEquals(CanRetry.NO, SendStatus.of(row(id), null).canRetry)
        assertEquals(SendStatus.FAILED, SendStatus.of(row(id), null).status)
        assertEquals(1, server.posts.size)
    }

    // ── age ──

    @Test fun anOldMessageThatWasNeverPostedIsNotSent() {
        val id = queue()
        clock += DAY
        assertTrue(flush())
        assertTrue(server.posts.isEmpty())
        assertEquals(CanRetry.YES, SendStatus.of(row(id), null).canRetry)
    }

    @Test fun anOldMessageTheServerNeverGotIsPostedDeadAndFails() {
        val id = queue()
        server.beforePost = { ApiResult.Network(IOException()) }
        flush()
        server.beforePost = { null }
        clock += DAY
        flush()
        assertEquals("already expired for the phone", 1L, server.posts.last().getLong("expiresAt"))
        assertEquals(CanRetry.YES, SendStatus.of(row(id), null).canRetry)
    }

    @Test fun anOldMessageTheServerDidGetFollowsThatCommand() {
        val id = queue()
        server.loseReply = true
        flush()
        server.loseReply = false
        server.commands.values.single().state = "COMPLETED"
        clock += 2 * DAY
        flush()
        assertEquals(1, server.commands.size)
        assertEquals(SendStatus.SENT, SendStatus.of(row(id), null).status)
    }

    // ── the synced message ──

    @Test fun theSyncedMessageReplacesTheOutboxRow() {
        val id = queue()
        flush()
        synced(id)
        flush()
        assertTrue(rows().isEmpty())
        assertEquals(1, server.posts.size)
    }

    @Test fun aFailureAfterPendingKeepsTheRowAndNeedsTheUsersWord() {
        val id = queue()
        flush()
        server.commands.values.single().state = "COMPLETED"
        synced(id, status = 32)
        flush()
        assertEquals("a pending message does not take the row's place", 1, rows().size)
        assertEquals(SendStatus.SENT, view(id).status)
        synced(id, status = 64)
        flush()
        assertEquals(SendStatus.FAILED, view(id).status)
        assertEquals(CanRetry.AFTER_CONFIRMATION, view(id).canRetry)
        assertFalse(runBlocking { sender.retry(id) })
        assertTrue(runBlocking { sender.retry(id, confirmed = true) })
        assertNotEquals(id, rows().single().clientMessageId)
    }

    @Test fun aPendingMessageShowsThePhoneSendingEvenOnAFailedRow() {
        val id = queue()
        flush()
        synced(id, status = 32)
        flush()
        assertEquals("the command is still followed", SendStatus.PHONE_SENDING, view(id).status)
        server.commands.values.single().run { state = "FAILED"; result = null }
        flush()
        assertEquals(SendStatus.PHONE_SENDING, view(id).status)
        assertEquals(CanRetry.NO, view(id).canRetry)
    }

    @Test fun whatThePhoneRefusedOutrightNeedsNoConfirmationWhenItsRowSaysFailed() {
        val id = queue()
        flush()
        server.commands.values.single().run { state = "FAILED"; result = "SMS_SEND_FAILED" }
        flush()
        synced(id, status = 64)
        flush()
        assertEquals(CanRetry.YES, view(id).canRetry)
    }

    // ── a synced message without the client id ──

    @Test fun theCommandIdFindsTheMessage() {
        queue()
        flush()
        unnamed("m1", command = server.commands.values.single().id, at = 1)
        flush()
        assertTrue(rows().isEmpty())
    }

    private fun complete() = server.commands.values.forEach { it.state = "COMPLETED" }

    @Test fun theOnlySameTextAfterThePressTakesThePlaceOfACompletedRow() {
        val id = queue()
        flush()
        complete()
        unnamed("early", at = NOW - 121_000)
        flush()
        assertEquals("too old to be it", listOf(id), rows().map { it.clientMessageId })
        unnamed("m1", at = NOW - 119_000)
        flush()
        assertTrue(rows().isEmpty())
    }

    @Test fun aCompletedCommandIsRemovedInTheSamePass() {
        queue()
        flush()
        unnamed("m1")
        complete()
        flush()
        assertTrue(rows().isEmpty())
    }

    @Test fun aGuessNeverDeletesFailsOrStopsAskingAboutAnUnfinishedRow() {
        for (status in listOf(-1, 64)) {
            val id = queue()
            flush()
            unnamed("typed on the phone", status)
            val asked = server.statusFetches
            flush()
            assertEquals("$status", OutboxState.ACCEPTED, row(id)!!.state)
            assertEquals("$status", asked + 1, server.statusFetches)
            assertEquals("$status", CanRetry.NO, view(id).canRetry)
            assertFalse(runBlocking { sender.retry(id, confirmed = true) })
            complete()
            flush()
            runBlocking { sender.discard(id) }
        }
    }

    @Test fun theSameTextTypedOnThePhoneLeavesAPostingRow() {
        server.beforePost = { ApiResult.Network(IOException()) }
        val id = queue()
        flush()
        assertEquals(OutboxState.POSTING, row(id)!!.state)
        unnamed("typed on the phone")
        flush()
        assertEquals(listOf(id), rows().map { it.clientMessageId })
        assertEquals(OutboxState.POSTING, row(id)!!.state)
    }

    @Test fun aTwinsMessageWithoutAnIdDoesNotRemoveTheOneStillPosting() {
        val a = queue()
        flush()
        server.beforePost = { ApiResult.Network(IOException()) }
        clock += 1
        val b = queue()
        flush()
        unnamed("a's message")
        complete()
        flush()
        assertEquals(OutboxState.POSTING, row(b)!!.state)
        assertEquals("two rows could claim it", listOf(a, b), rows().map { it.clientMessageId })
    }

    @Test fun aConfirmedRetryIsNotFailedByTheOldMessageWithoutAnId() {
        val id = queue()
        flush()
        server.commands.values.single().run { state = "FAILED"; result = "SMS_SEND_FAILED" }
        flush()
        unnamed("old", status = 64)
        clock += 60_000
        assertTrue(runBlocking { sender.retry(id, confirmed = true) })
        flush()
        flush()
        assertEquals(OutboxState.ACCEPTED, rows().single().state)
    }

    @Test fun twoSameTextsMatchNothing() {
        queue()
        flush()
        complete()
        unnamed("m1")
        unnamed("m2")
        flush()
        assertEquals(1, rows().size)
    }

    @Test fun oneMessageTwoRowsCouldClaimIsLeftAlone() {
        queue()
        queue()
        flush()
        complete()
        unnamed("m1")
        flush()
        assertEquals(2, rows().size)
    }

    @Test fun aRowNeverPostedIsNotTakenForAnotherMessage() {
        unnamed("m1")
        server.keyAnswer = ApiResult.Network(IOException())
        val id = queue()
        flush()
        assertEquals(listOf(id), rows().map { it.clientMessageId })
    }

    // ── nothing waits forever ──

    private fun afterExpiry(serverState: String, claims: Int = 0): String {
        val id = queue()
        flush()
        server.commands.values.last().run { state = serverState; claimGeneration = claims }
        clock += DAY + 4 * 60_000
        flush()
        assertEquals("$serverState within the margin", CanRetry.NO, view(id).canRetry)
        assertNotEquals(SendStatus.FAILED, view(id).status)
        clock += 2 * 60_000
        flush()
        assertEquals(serverState, SendStatus.FAILED, view(id).status)
        assertEquals("EXPIRED", view(id).errorCode)
        return id
    }

    @Test fun aCommandNobodyClaimedInItsLifeMayBeRetried() {
        assertEquals(CanRetry.YES, view(afterExpiry("QUEUED")).canRetry)
    }

    @Test fun aClaimedCommandThatWentQuietMayOnlyBeDiscarded() {
        for (serverState in listOf("DELIVERED_TO_AGENT", "EXECUTING")) {
            val id = afterExpiry(serverState, claims = 1)
            assertEquals(serverState, CanRetry.NO, view(id).canRetry)
            assertTrue(serverState, runBlocking { sender.discard(id) })
        }
    }

    @Test fun aTabletClockAheadOfTheServerDoesNotExpireAHealthyCommand() {
        server.now = { clock - 3_600_000 }
        val id = queue()
        flush()
        clock += DAY + 30 * 60_000
        flush()
        assertEquals("the server still lets the phone claim it", SendStatus.WAITING_PHONE, view(id).status)
    }

    // ── network and the saved payload ──

    @Test fun thePassStopsAskingAtTheFirstNetworkFailure() {
        queue("one")
        queue("two")
        flush()
        server.statusAnswer = ApiResult.Network(IOException())
        val before = server.statusFetches
        queue("three")
        val posts = server.posts.size
        flush()
        assertEquals(before + 1, server.statusFetches)
        assertEquals("nor posts", posts, server.posts.size)
    }

    @Test fun aSavedPayloadIsNeverOverwritten() {
        val id = queue()
        val racing = object : SendApi by server {
            override suspend fun commandKey() = server.commandKey().also {
                db.putOutbox(db.outbox(id)!!.copy(payload = "saved", idempotencyKey = "key", targetAgentId = "phone-0"))
            }
        }
        flush(
            PhoneLineSender(
                barrier, db, { lines }, { SendSession(CryptoFixtures.DEVICE, racing, true, true) },
                {}, {}, { clock }, { "x" },
            ),
        )
        assertEquals("saved", server.posts.single().getString("payload"))
        assertEquals("key", server.posts.single().getString("idempotencyKey"))
        assertEquals("saved", row(id)!!.payload)
    }

    // ── discard, unlink, revoke ──

    @Test fun onlyWhatCannotStillBeSentUnnoticedIsDiscarded() {
        val waiting = queue()
        assertTrue(runBlocking { sender.discard(waiting) })
        val posted = queue()
        flush()
        assertFalse(runBlocking { sender.discard(posted) })
        server.commands.values.single().state = "COMPLETED"
        flush()
        assertTrue(runBlocking { sender.discard(posted) })
        assertTrue(rows().isEmpty())
    }

    @Test fun aMessageDiscardedWhileItsKeyWasFetchedIsNotPosted() {
        val id = queue()
        server.beforePost = { null }
        val discarding = object : SendApi by server {
            override suspend fun commandKey() = server.commandKey().also { sender.discard(id) }
        }
        val other = PhoneLineSender(
            barrier, db, { lines }, { SendSession(CryptoFixtures.DEVICE, discarding, true, true) },
            {}, {}, { clock }, { "x" },
        )
        flush(other)
        assertTrue(server.posts.isEmpty())
        assertTrue(rows().isEmpty())
    }

    @Test fun nothingIsSentWhileUnlinking() {
        queue()
        state.markUnlinking()
        assertTrue(flush())
        assertEquals(SendRejection.NOT_LINKED, rejection())
        assertEquals(0, server.keyFetches)
        assertTrue(server.posts.isEmpty())
    }

    @Test fun anUnlinkDuringAPostLeavesNothingToWrite() = runBlocking {
        queue()
        val posting = CompletableDeferred<Unit>()
        server.beforePost = { posting.complete(Unit); awaitCancellation() }
        val flushing = async { sender.flush() }
        withTimeout(5_000) { posting.await() }
        state.markUnlinking()
        withTimeout(5_000) { barrier.exclusive { db.wipe() } }
        assertTrue(flushing.await())
        assertTrue(db.allOutbox().isEmpty())
    }

    @Test fun aRevokedAnswerEndsTheLink() {
        queue()
        server.beforePost = { ApiResult.Revoked }
        flush()
        assertEquals(listOf(CryptoFixtures.DEVICE), revoked)
    }

    // ── mark read ──

    @Test fun markReadClearsTheBadgeAndTellsThePhone() {
        conversation(unread = 3)
        runBlocking { sender.markRead("c1") }
        assertEquals(0, runBlocking { db.conversation("c1") }!!.unreadCount)
        val command = server.commands.values.single()
        assertEquals("MARK_THREAD_READ", command.body.getString("type"))
        val payload = server.opened(command)
        assertEquals("c1", payload.getString("conversationId"))
        assertEquals("MARK_THREAD_READ", payload.getString("type"))
        runBlocking { sender.markRead("c1") }
        assertEquals("already read", 1, server.posts.size)
    }

    @Test fun aMarkReadThatDidNotReachTheServerIsSentNextTime() {
        conversation(unread = 1)
        server.beforePost = { ApiResult.Network(IOException()) }
        runBlocking { sender.markRead("c1") }
        server.beforePost = { null }
        runBlocking { sender.markRead("c1") }
        assertEquals(1, server.commands.size)
    }

    @Test fun markReadNeedsItsCapability() {
        conversation(unread = 1)
        canMarkRead = false
        runBlocking { sender.markRead("c1") }
        assertEquals(1, runBlocking { db.conversation("c1") }!!.unreadCount)
        assertTrue(server.posts.isEmpty())
    }
}
