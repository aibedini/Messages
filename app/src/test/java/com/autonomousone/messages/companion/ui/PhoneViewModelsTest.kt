package com.autonomousone.messages.companion.ui

import androidx.lifecycle.viewModelScope
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox
import com.autonomousone.messages.companion.send.Freshness
import com.autonomousone.messages.companion.send.LineChoice
import com.autonomousone.messages.companion.send.PhoneLine
import com.autonomousone.messages.companion.send.PhoneLinesState
import com.autonomousone.messages.companion.send.Presence
import com.autonomousone.messages.companion.send.SendAdmission
import com.autonomousone.messages.companion.send.SendRejection
import com.autonomousone.messages.companion.send.SimDiscovery
import com.autonomousone.messages.companion.sync.SyncUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private val ONLINE = PhoneLinesState(
    listOf(PhoneLine("a", 0, "Line", "Carrier", true)), SimDiscovery.OK, Freshness.FRESH, Presence.ONLINE,
)

private fun conversation(id: String, at: Long = 1) = MirrorConversation(
    id, title = id, address = "+989120000000", androidThreadId = 3, preview = "text", lastAt = at,
)

private class FakeList : PhoneListSource {
    val all = MutableStateFlow(List(120) { conversation("c$it", 1_000L - it) })
    val limits = mutableListOf<Int>()
    val searches = mutableListOf<String>()
    var refreshes = 0
    override fun conversations(limit: Int) = all.also { limits += limit }.map { it.take(limit) }
    override fun lockedHeads(limit: Int) = MutableStateFlow(listOf("c1"))
    override suspend fun search(query: String) = listOf(conversation("found")).also { searches += query }
    override suspend fun lockedAmong(ids: List<String>) = emptyList<String>()
    override val sync = MutableStateFlow(SyncUiState())
    override val lines = MutableStateFlow(ONLINE)
    override suspend fun refresh() {
        refreshes++
    }
    var snapshot = true
    override suspend fun hasSnapshot() = snapshot
}

private class FakeThread : PhoneThreadSource {
    val row = MutableStateFlow<MirrorConversation?>(conversation("c"))
    val sent = mutableListOf<Pair<String, LineChoice>>()
    var answer = CompletableDeferred<SendAdmission>(SendAdmission.Queued("1"))
    val handed = mutableListOf<List<String>>()
    val retried = mutableListOf<Pair<String, Boolean>>()
    val limits = mutableListOf<Int>()
    var tablet = TabletSms.READY
    var granted = true
    override fun conversation() = row
    var locked = false
    override fun messages(limit: Int) = MutableStateFlow(
        List(limit) { MirrorMessage("m$it", "c", if (locked) "" else "in", "b", it.toLong()) },
    ).also { limits += limit }
    override val durable: CoroutineScope get() = CoroutineScope(Dispatchers.Main)
    val queued = mutableListOf<String>()
    var reads = 0
    var accepts = true
    val rows = MutableStateFlow(emptyList<MirrorOutbox>())
    override fun outbox() = rows
    var broken = false
    override val lines = MutableStateFlow(ONLINE)
    override val sync = MutableStateFlow(SyncUiState())
    override val compose = PhoneCompose()
    val draft get() = compose.state.value.draft
    var handOffAnswer = CompletableDeferred(Unit)
    var goneSim: String? = null
    var gate = CompletableDeferred(Unit)
    val discarded = mutableListOf<String>()
    override suspend fun takeFromGoneSim(clientMessageId: String, confirmed: Boolean, remove: Boolean): String? {
        check(!broken)
        val body = goneSim?.let { if (clientMessageId == "1") it else it + clientMessageId } ?: return null
        if (remove) discarded += clientMessageId
        gate.await()
        return body
    }
    override suspend fun canSend() = granted
    override suspend fun tabletSms() = tablet
    override suspend fun send(body: String, line: LineChoice): SendAdmission {
        sent += body to line
        check(!broken)
        return answer.await().also { if (it is SendAdmission.Queued) queued += body }
    }
    override suspend fun retry(clientMessageId: String, confirmed: Boolean) =
        accepts.also {
            retried += clientMessageId to confirmed
            gate.await()
        }
    override suspend fun discard(clientMessageId: String) = accepts.also {
        discarded += clientMessageId
        gate.await()
    }
    override suspend fun markRead() {
        reads++
    }
    override suspend fun refresh() = Unit
    override suspend fun handOff(address: String, text: String) =
        "conversation/0".also {
            handed += listOf(address, text)
            handOffAnswer.await()
            check(!broken)
        }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneViewModelsTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.list(source: FakeList) = PhoneConversationListViewModel(source).also { model ->
        backgroundScope.launch { model.state.collect {} }
        runCurrent()
    }

    private fun TestScope.thread(source: FakeThread) = PhoneThreadViewModel(source, dispatcher).also { model ->
        backgroundScope.launch { model.state.collect {} }
        model.refresh()
        runCurrent()
    }

    @Test
    fun theListGrowsOnePageAtATime() = runTest(dispatcher) {
        val source = FakeList()
        val model = list(source)
        assertEquals(50, model.state.value.rows.size)
        assertTrue(model.state.value.rows[1].locked)
        model.loadMore()
        runCurrent()
        assertEquals(100, model.state.value.rows.size)
        model.loadMore()
        runCurrent()
        model.loadMore()
        runCurrent()
        assertEquals(120, model.state.value.rows.size)
        assertEquals(listOf(50, 100, 150), source.limits)
    }

    @Test
    fun searchWaitsForTypingToStop() = runTest(dispatcher) {
        val source = FakeList()
        val model = list(source)
        model.onQueryChange("he")
        advanceTimeBy(200)
        model.onQueryChange("hello")
        advanceTimeBy(399)
        assertEquals(emptyList<String>(), source.searches)
        advanceTimeBy(2)
        assertEquals(listOf("hello"), source.searches)
        assertEquals(listOf("found"), model.state.value.rows.map { it.conversationId })
        assertTrue(model.state.value.searching)
        model.onQueryChange("")
        runCurrent()
        assertEquals(50, model.state.value.rows.size)
    }

    @Test
    fun aSecondPressWhileSavingSendsNothing() = runTest(dispatcher) {
        val source = FakeThread().apply { answer = CompletableDeferred() }
        val model = thread(source)
        model.onDraftChange("hi")
        model.send()
        runCurrent()
        assertTrue(model.state.value.sending)
        model.send()
        runCurrent()
        assertEquals(1, source.sent.size)
        source.answer.complete(SendAdmission.Queued("1"))
        runCurrent()
        assertEquals("", model.draft)
        assertEquals("", source.draft)
    }

    @Test
    fun aRefusedMessageStaysTypedAndSaysWhy() = runTest(dispatcher) {
        val source = FakeThread().apply {
            answer = CompletableDeferred(SendAdmission.Rejected(SendRejection.STORAGE))
        }
        val model = thread(source)
        model.onDraftChange("hi")
        model.send()
        runCurrent()
        assertEquals("hi", model.draft)
        assertEquals(SendRejection.STORAGE, model.state.value.rejection)
    }

    @Test
    fun leavingTheThreadWhileSavingLosesNothingAndSendsOnce() = runTest(dispatcher) {
        val source = FakeThread().apply { answer = CompletableDeferred() }
        val model = thread(source)
        model.onDraftChange("hi")
        model.send()
        runCurrent()
        model.markRead()
        model.viewModelScope.cancel()
        source.answer.complete(SendAdmission.Queued("1"))
        runCurrent()
        assertEquals(listOf("hi"), source.queued)
        assertEquals("", source.draft)
        assertEquals(1, source.reads)
    }

    @Test
    fun aReopenedThreadShowsThePendingSendAndCannotSendItAgain() = runTest(dispatcher) {
        val source = FakeThread().apply { answer = CompletableDeferred() }
        val first = thread(source)
        first.onDraftChange("hi")
        first.send()
        runCurrent()
        first.viewModelScope.cancel()
        val second = thread(source)
        assertEquals("", second.draft)
        assertTrue(second.state.value.sending)
        second.send()
        runCurrent()
        source.answer.complete(SendAdmission.Queued("1"))
        runCurrent()
        assertEquals(listOf("hi"), source.queued)
        assertEquals(1, source.sent.size)
        assertEquals("", second.draft)
        assertFalse(second.state.value.sending)
    }

    @Test
    fun aRejectionReachesTheReopenedThreadWithItsText() = runTest(dispatcher) {
        val source = FakeThread().apply { answer = CompletableDeferred() }
        val first = thread(source)
        first.onDraftChange("hi")
        first.send()
        runCurrent()
        first.viewModelScope.cancel()
        val second = thread(source)
        second.onDraftChange("more")
        source.answer.complete(SendAdmission.Rejected(SendRejection.STORAGE))
        runCurrent()
        assertEquals("hi\nmore", second.draft)
        assertEquals(SendRejection.STORAGE, second.state.value.rejection)
    }

    @Test
    fun aPendingHandOffIsNotRepeatedByAReopenedThread() = runTest(dispatcher) {
        val source = FakeThread().apply { handOffAnswer = CompletableDeferred() }
        val first = thread(source)
        first.onDraftChange("on my way")
        first.pick(LineTarget.Tablet)
        runCurrent()
        first.confirmHandOff()
        runCurrent()
        first.viewModelScope.cancel()
        val second = thread(source)
        assertEquals("", second.draft)
        assertTrue(second.state.value.sending)
        second.pick(LineTarget.Tablet)
        runCurrent()
        second.confirmHandOff()
        second.onDraftChange("x")
        second.send()
        runCurrent()
        assertEquals(1, source.handed.size)
        assertTrue(source.sent.isEmpty())
        source.handOffAnswer.complete(Unit)
        runCurrent()
        assertEquals("the open screen is taken there", "conversation/0", second.openRoute)
        assertEquals("x", second.draft)
        assertFalse(second.state.value.sending)
    }

    @Test
    fun aRetryOnASimThatIsGonePutsTheTextBackInsteadOfRepeating() = runTest(dispatcher) {
        val source = FakeThread().apply { goneSim = "hello" }
        val model = thread(source)
        model.retry("1", needsConfirmation = false)
        runCurrent()
        assertTrue(source.retried.isEmpty())
        assertEquals(listOf("1"), source.discarded)
        assertEquals("hello", model.draft)
        assertTrue(model.state.value.simGone)
        model.retry("2", needsConfirmation = false)
        runCurrent()
        assertEquals("with text typed the row stays", listOf("1"), source.discarded)
        assertEquals("hello", model.draft)
        assertTrue(model.state.value.simGone)
        assertFalse(model.state.value.failed)
    }

    @Test
    fun aSecondTapWhileRetryOrDeleteRunsIsIgnored() = runTest(dispatcher) {
        val source = FakeThread().apply { gate = CompletableDeferred() }
        val model = thread(source)
        model.retry("1", needsConfirmation = false)
        runCurrent()
        source.accepts = false
        model.retry("1", needsConfirmation = false)
        model.delete("1")
        runCurrent()
        source.gate.complete(Unit)
        runCurrent()
        assertEquals(1, source.retried.size)
        assertTrue(source.discarded.isEmpty())
        assertFalse(model.state.value.failed)
    }

    @Test
    fun textTypedWhileARowIsTakenBackIsKept() = runTest(dispatcher) {
        val source = FakeThread().apply {
            goneSim = "hello"
            gate = CompletableDeferred()
        }
        val model = thread(source)
        model.retry("1", needsConfirmation = false)
        runCurrent()
        model.onDraftChange("typed")
        source.gate.complete(Unit)
        runCurrent()
        assertEquals("hello\ntyped", model.draft)
    }

    @Test
    fun twoRowsTakenBackTogetherLoseNothing() = runTest(dispatcher) {
        val source = FakeThread().apply {
            goneSim = "hello"
            gate = CompletableDeferred()
        }
        val model = thread(source)
        model.retry("1", needsConfirmation = false)
        model.retry("2", needsConfirmation = false)
        runCurrent()
        source.gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("1", "2"), source.discarded)
        assertEquals(setOf("hello", "hello2"), model.draft.split("\n").toSet())
    }

    @Test
    fun whatThrowsIsSaidAndTheTextIsKept() = runTest(dispatcher) {
        val source = FakeThread().apply { broken = true }
        val model = thread(source)
        model.onDraftChange("hi")
        model.send()
        runCurrent()
        assertEquals("hi", model.draft)
        assertEquals(SendRejection.STORAGE, model.state.value.rejection)
        model.pick(LineTarget.Tablet)
        runCurrent()
        model.confirmHandOff()
        runCurrent()
        assertEquals("hi", model.draft)
        assertTrue(model.state.value.failed)
        assertFalse(model.state.value.sending)
        model.onDraftChange("")
        source.rows.value = listOf(MirrorOutbox("1", "c", "+989120000000", "b", null, 3, null, null, null, null, "FAILED", null, 1, 1))
        model.retry("1", needsConfirmation = false)
        runCurrent()
        assertTrue(model.state.value.failed)
    }

    @Test
    fun aRowStaysBusyUntilItsChangeIsSeen() = runTest(dispatcher) {
        val source = FakeThread()
        source.rows.value = listOf(MirrorOutbox("1", "c", "+989120000000", "b", null, 3, null, null, null, null, "FAILED", null, 1, 1))
        val model = thread(source)
        model.retry("1", needsConfirmation = false)
        runCurrent()
        source.accepts = false
        model.retry("1", needsConfirmation = false)
        runCurrent()
        assertEquals(1, source.retried.size)
        source.rows.value = emptyList()
        runCurrent()
        model.retry("1", needsConfirmation = false)
        runCurrent()
        assertEquals("released", 2, source.retried.size)
        assertFalse("a row that is gone did not fail", model.state.value.failed)
    }

    @Test
    fun aReopenedThreadStillSaysWhatHappened() = runTest(dispatcher) {
        val source = FakeThread().apply { goneSim = "hello" }
        val first = thread(source)
        first.retry("1", needsConfirmation = false)
        runCurrent()
        first.viewModelScope.cancel()
        assertTrue(thread(source).state.value.simGone)
    }

    @Test
    fun searchResultsSayWhichQueryTheyAnswer() = runTest(dispatcher) {
        val model = list(FakeList())
        assertNull(model.state.value.resultsFor)
        model.onQueryChange("he")
        advanceTimeBy(401)
        assertEquals("he", model.state.value.resultsFor)
    }

    @Test
    fun olderMessagesLoadBehindALongLockedRun() = runTest(dispatcher) {
        val source = FakeThread().apply { locked = true }
        val model = thread(source)
        assertEquals(1, model.state.value.items.count { it is ThreadItem.Locked })
        assertEquals(50, model.state.value.loadedCount)
        assertTrue(model.state.value.hasMore)
        model.loadOlder()
        runCurrent()
        assertEquals("the view asks again on this change", 100, model.state.value.loadedCount)
        assertEquals(listOf(50, 100), source.limits)
    }

    @Test
    fun aConversationThatIsMissingForNowStaysOpenButADeletedOneCloses() = runTest(dispatcher) {
        val source = FakeThread()
        val model = thread(source)
        source.row.value = null
        runCurrent()
        assertTrue(model.state.value.missing)
        assertFalse(model.state.value.gone)
        source.row.value = conversation("c").copy(tombstone = true)
        runCurrent()
        assertTrue(model.state.value.gone)
    }

    @Test
    fun aRefusedRetryOrDeleteIsSaid() = runTest(dispatcher) {
        val source = FakeThread().apply { accepts = false }
        source.rows.value = listOf(MirrorOutbox("1", "c", "+989120000000", "b", null, 3, null, null, null, null, "FAILED", null, 1, 1))
        val model = thread(source)
        model.delete("1")
        runCurrent()
        assertTrue(model.state.value.failed)
        model.onDraftChange("x")
        runCurrent()
        assertFalse(model.state.value.failed)
        model.retry("1", needsConfirmation = false)
        runCurrent()
        assertTrue(model.state.value.failed)
    }

    @Test
    fun aMirrorThatNeverSyncedReadsAsItsFirstCopyPausedUntilASyncRuns() = runTest(dispatcher) {
        val source = FakeList().apply { snapshot = false }
        val model = list(source)
        assertTrue(model.state.value.firstSync)
        assertFalse(model.state.value.firstSyncRunning)
        source.sync.value = SyncUiState(syncing = true, firstSync = true)
        runCurrent()
        assertTrue(model.state.value.firstSyncRunning)
        source.snapshot = true
        source.sync.value = SyncUiState()
        runCurrent()
        assertFalse("a finished snapshot is not a first copy", model.state.value.firstSync)
    }

    @Test
    fun nothingIsSentWithoutTheGrant() = runTest(dispatcher) {
        val source = FakeThread().apply { granted = false }
        val model = thread(source)
        model.onDraftChange("hi")
        model.send()
        runCurrent()
        assertEquals(SendRejection.SEND_NOT_ALLOWED, model.state.value.block)
        assertTrue(source.sent.isEmpty())

        // Allowed again on the phone, which the next sync learns.
        source.granted = true
        source.sync.value = SyncUiState(lastSyncedAt = 1)
        runCurrent()
        assertNull(model.state.value.block)
    }

    @Test
    fun theTabletLineAsksFirstAndSendsNothingThroughThePhone() = runTest(dispatcher) {
        val source = FakeThread()
        val model = thread(source)
        model.onDraftChange("on my way")
        model.pick(LineTarget.Tablet)
        runCurrent()
        assertTrue(model.state.value.askHandOff)
        assertTrue(source.handed.isEmpty())
        model.confirmHandOff()
        runCurrent()
        assertEquals(listOf(listOf("+989120000000", "on my way")), source.handed)
        assertEquals("conversation/0", model.openRoute)
        assertEquals("", model.draft)
        assertTrue(source.sent.isEmpty())
    }

    @Test
    fun aDeletedConversationLeavesTheThread() = runTest(dispatcher) {
        val source = FakeThread()
        val model = thread(source)
        source.row.value = conversation("c").copy(tombstone = true)
        runCurrent()
        assertTrue(model.state.value.gone)
    }

    @Test
    fun olderMessagesArriveOnePageAtATime() = runTest(dispatcher) {
        val source = FakeThread()
        val model = thread(source)
        model.loadOlder()
        runCurrent()
        assertEquals(listOf(50, 100), source.limits)
    }

    @Test
    fun aResendThatMayDuplicateWaitsForTheUser() = runTest(dispatcher) {
        val source = FakeThread()
        val model = thread(source)
        model.retry("x", needsConfirmation = true)
        runCurrent()
        assertTrue(source.retried.isEmpty())
        model.confirmResend()
        runCurrent()
        assertEquals(listOf("x" to true), source.retried)
        assertNull(model.state.value.askResend)
    }
}
