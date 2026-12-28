package com.autonomousone.messages.companion.ui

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
    override fun messages(limit: Int) = MutableStateFlow(
        List(limit) { MirrorMessage("m$it", "c", "in", "b", it.toLong()) },
    ).also { limits += limit }
    override fun outbox() = MutableStateFlow(emptyList<MirrorOutbox>())
    override val lines = MutableStateFlow(ONLINE)
    override val sync = MutableStateFlow(SyncUiState())
    override var draft = ""
    override suspend fun canSend() = granted
    override suspend fun tabletSms() = tablet
    override suspend fun send(body: String, line: LineChoice): SendAdmission {
        sent += body to line
        return answer.await()
    }
    override suspend fun retry(clientMessageId: String, confirmed: Boolean) =
        true.also { retried += clientMessageId to confirmed }
    override suspend fun discard(clientMessageId: String) = true
    override suspend fun markRead() = Unit
    override suspend fun refresh() = Unit
    override suspend fun handOff(address: String, text: String) =
        "conversation/0".also { handed += listOf(address, text) }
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

    private fun TestScope.thread(source: FakeThread) = PhoneThreadViewModel(source).also { model ->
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
    fun nothingIsSentWithoutTheGrant() = runTest(dispatcher) {
        val source = FakeThread().apply { granted = false }
        val model = thread(source)
        model.onDraftChange("hi")
        model.send()
        runCurrent()
        assertEquals(SendRejection.SEND_NOT_ALLOWED, model.state.value.block)
        assertTrue(source.sent.isEmpty())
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
