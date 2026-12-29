package com.autonomousone.messages.companion.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox
import com.autonomousone.messages.companion.send.LineChoice
import com.autonomousone.messages.companion.send.PhoneLinesState
import com.autonomousone.messages.companion.send.SendAdmission
import com.autonomousone.messages.companion.send.SendRejection
import com.autonomousone.messages.companion.sync.SyncUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What one phone thread needs from the rest of the app. */
interface PhoneThreadSource {
    fun conversation(): Flow<MirrorConversation?>
    fun messages(limit: Int): Flow<List<MirrorMessage>>
    fun outbox(): Flow<List<MirrorOutbox>>
    val lines: Flow<PhoneLinesState>
    val sync: StateFlow<SyncUiState>

    /** Unsent text and what is on its way, shared by every screen of this conversation. */
    val compose: PhoneCompose

    /** Outlives the screen: what the user asked for is finished after they have left the thread. */
    val durable: CoroutineScope

    /** Whether the phone granted this tablet sending. */
    suspend fun canSend(): Boolean
    suspend fun tabletSms(): TabletSms
    suspend fun send(body: String, line: LineChoice): SendAdmission
    suspend fun retry(clientMessageId: String, confirmed: Boolean): Boolean
    suspend fun discard(clientMessageId: String): Boolean

    /** As `PhoneLineSender.takeFromGoneSim`. */
    suspend fun takeFromGoneSim(clientMessageId: String, confirmed: Boolean, remove: Boolean): String?
    suspend fun markRead()
    suspend fun refresh()

    /**
     * Moves a reply to this tablet's own line: puts [text] in that thread's draft, selects the
     * tablet tab and returns the route to open. Nothing is written to the phone space.
     */
    suspend fun handOff(address: String, text: String): String
}

data class PhoneThreadState(
    val loaded: Boolean = false,
    /** The conversation was deleted on the phone: leave the thread. */
    val gone: Boolean = false,
    /** Not in the mirror right now, as while it is copied again: the thread stays open. */
    val missing: Boolean = false,
    /** Messages read from the mirror, locked ones included: [items] folds a run of those into one. */
    val loadedCount: Int = 0,
    val hasMore: Boolean = false,
    val title: String = "",
    val unread: Int = 0,
    val items: List<ThreadItem> = emptyList(),
    val replyable: Boolean = true,
    val options: List<LineOption> = emptyList(),
    val selected: LineTarget = LineTarget.PhoneDefault(null),
    val block: SendRejection? = null,
    val rejection: SendRejection? = null,
    val sending: Boolean = false,
    val banner: PhoneBanner? = null,
    val askHandOff: Boolean = false,
    val askResend: String? = null,
    /** A retry or a delete was refused. */
    val failed: Boolean = false,
    /** A retry named a SIM that has left the phone: another line has to be chosen. */
    val simGone: Boolean = false,
    /** The row of the last message sent from here, so that the view can show it. */
    val sentId: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneThreadViewModel(
    private val source: PhoneThreadSource,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val compose = source.compose

    var draft by mutableStateOf(compose.state.value.draft)
        private set

    /** The tablet conversation to open after a confirmed hand-off; cleared once used. */
    var openRoute by mutableStateOf<String?>(null)
        private set

    private data class Choices(
        val pickedSim: String? = null,
        val canSend: Boolean = true,
        val tablet: TabletSms = TabletSms.NO_SMS,
        val askHandOff: Boolean = false,
        val askResend: String? = null,
    )

    private class History(val items: List<ThreadItem>, val count: Int, val limit: Int)

    private val choices = MutableStateFlow(Choices())
    private val limit = MutableStateFlow(PAGE)
    private var loaded = History(emptyList(), 0, PAGE)
    private var address = ""

    private val history = combine(
        limit.flatMapLatest { size -> source.messages(size).map { size to it } },
        source.outbox(),
    ) { (size, messages), outbox -> History(threadItems(messages, outbox), messages.size, size) }
        .flowOn(compute)

    init {
        viewModelScope.launch { compose.state.collect { draft = it.draft } }
        viewModelScope.launch { compose.routes.collect { openRoute = it } }
        // A sync may have learned that the phone changed what this tablet may do.
        viewModelScope.launch {
            source.sync.map { it.lastSyncedAt }.distinctUntilChanged().collect {
                val canSend = source.canSend()
                choices.update { it.copy(canSend = canSend) }
            }
        }
    }

    val state: StateFlow<PhoneThreadState> = combine(
        source.conversation(), history, source.lines, source.sync, combine(choices, compose.state, ::Pair),
    ) { conversation, history, lines, sync, (choice, composing) ->
        loaded = history
        if (conversation == null) {
            return@combine PhoneThreadState(loaded = true, missing = true, banner = bannerOf(sync, lines))
        }
        if (conversation.tombstone) return@combine PhoneThreadState(loaded = true, gone = true)
        address = conversation.address
        val options = lineOptions(lines, conversation.preferredSimRef, choice.tablet, choice.pickedSim)
        val selected = selectedLine(options, conversation.preferredSimRef, choice.pickedSim)
        PhoneThreadState(
            loaded = true,
            title = conversation.title.ifBlank { conversation.address },
            unread = conversation.unreadCount,
            items = history.items,
            loadedCount = history.count,
            hasMore = history.count >= history.limit,
            replyable = isReplyableAddress(conversation.address),
            options = options,
            selected = selected,
            block = phoneBlock(conversation, choice.canSend, lines, selected),
            rejection = composing.rejection,
            sending = composing.inFlight,
            banner = bannerOf(sync, lines),
            askHandOff = choice.askHandOff,
            askResend = choice.askResend,
            failed = composing.failed,
            simGone = composing.simGone,
            sentId = composing.sentId,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), PhoneThreadState())

    fun onDraftChange(text: String) {
        draft = text
        compose.state.update { it.copy(draft = text, rejection = null, failed = false, simGone = false) }
    }

    fun loadOlder() {
        if (loaded.limit == limit.value && loaded.count >= limit.value) limit.value += PAGE
    }

    /** Resume and pull: what the phone granted may have changed, and so may the messages. */
    fun refresh() {
        viewModelScope.launch {
            val canSend = source.canSend()
            val tablet = source.tabletSms()
            choices.update { it.copy(canSend = canSend, tablet = tablet) }
            source.refresh()
        }
    }

    fun markRead() {
        // Unread stays unread if it fails; the next look at the thread tries again.
        source.durable.launch { orNull { source.markRead() } }
    }

    fun pick(target: LineTarget) {
        if (target == LineTarget.Tablet) {
            choices.update { it.copy(askHandOff = true) }
        } else {
            compose.state.update { it.copy(rejection = null, simGone = false) }
            choices.update { it.copy(pickedSim = (target as? LineTarget.PhoneSim)?.simRef) }
        }
    }

    fun cancelHandOff() = choices.update { it.copy(askHandOff = false) }

    fun confirmHandOff() {
        if (!choices.value.askHandOff) return
        choices.update { it.copy(askHandOff = false) }
        if (compose.state.value.inFlight) return
        val handed = take()
        val to = address
        source.durable.launch {
            var route: String? = null
            try {
                route = orNull { source.handOff(to, handed) }
            } finally {
                settle(handed.takeIf { route == null })
            }
            val opened = route
            if (opened == null) compose.state.update { it.copy(failed = true) } else compose.routes.emit(opened)
        }
    }

    fun routeOpened() {
        openRoute = null
    }

    /** One press, one message: ignored while the previous one is being saved. */
    fun send() {
        val current = state.value
        val text = draft
        if (compose.state.value.inFlight || text.isBlank() || !current.replyable || current.block != null) return
        take()
        source.durable.launch {
            var queued: String? = null
            var rejection = SendRejection.STORAGE
            try {
                when (val result = orNull { source.send(text, current.selected.choice()) }) {
                    is SendAdmission.Queued -> queued = result.clientMessageId
                    is SendAdmission.Rejected -> rejection = result.reason
                    null -> Unit
                }
            } finally {
                settle(text.takeIf { queued == null }, rejection.takeIf { queued == null }, queued)
            }
        }
    }

    /** The text leaves the composer before the work starts, on every screen of this conversation. */
    private fun take(): String {
        val text = draft
        draft = ""
        compose.state.update { it.copy(draft = "", inFlight = true, rejection = null, failed = false, simGone = false) }
        return text
    }

    /** [returned] comes back ahead of whatever was typed meanwhile. */
    private fun settle(returned: String?, rejection: SendRejection? = null, sentId: String? = null) {
        compose.state.update {
            it.copy(
                draft = if (returned == null) it.draft else handoffDraft(returned, it.draft),
                inFlight = false,
                rejection = rejection,
                sentId = sentId ?: it.sentId,
            )
        }
        draft = compose.state.value.draft
    }

    fun retry(clientMessageId: String, needsConfirmation: Boolean) {
        if (needsConfirmation) {
            choices.update { it.copy(askResend = clientMessageId) }
        } else {
            resend(clientMessageId, confirmed = false)
        }
    }

    fun cancelResend() = choices.update { it.copy(askResend = null) }

    fun confirmResend() {
        val id = choices.value.askResend ?: return
        choices.update { it.copy(askResend = null) }
        resend(id, confirmed = true)
    }

    private fun resend(id: String, confirmed: Boolean) = act(id) {
        // The same SIM would only fail again. Typed text is not overwritten: then the row stays.
        val free = compose.state.value.let { it.draft.isEmpty() && !it.inFlight }
        val body = source.takeFromGoneSim(id, confirmed, remove = free)
            ?: return@act source.retry(id, confirmed)
        compose.state.update {
            // Merged here: something may have been typed, or another row returned, meanwhile.
            val draft = when {
                !free -> it.draft
                it.draft.isEmpty() -> body
                else -> body + "\n" + it.draft
            }
            it.copy(draft = draft, simGone = true)
        }
        draft = compose.state.value.draft
        free
    }

    fun delete(clientMessageId: String) = act(clientMessageId) { source.discard(clientMessageId) }

    /**
     * One action per row at a time; a second tap meanwhile is ignored. [action] answers whether it
     * changed the row, and the row stays busy until that can be seen.
     */
    private fun act(id: String, action: suspend () -> Boolean) {
        if (!compose.busyRows.add(id)) return
        compose.state.update { it.copy(failed = false, simGone = false) }
        source.durable.launch {
            try {
                val changed = orNull { action() }
                if (changed == true) {
                    withTimeoutOrNull(SEEN_MS) { source.outbox().first { rows -> rows.none { it.clientMessageId == id } } }
                } else if (changed == null || !compose.state.value.simGone) {
                    // Refused because the row is already gone is not a failure.
                    val there = orNull { source.outbox().first().any { it.clientMessageId == id } } ?: true
                    if (there) compose.state.update { it.copy(failed = true) }
                }
            } finally {
                compose.busyRows.remove(id)
            }
        }
    }

    /** Nothing that fails here may end the app: it outlives the screen that asked. */
    private suspend fun <T> orNull(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        const val PAGE = 50
        private const val SEEN_MS = 10_000L
        private const val STOP_AFTER_MS = 5_000L
    }
}
