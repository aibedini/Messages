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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What one phone thread needs from the rest of the app. */
interface PhoneThreadSource {
    fun conversation(): Flow<MirrorConversation?>
    fun messages(limit: Int): Flow<List<MirrorMessage>>
    fun outbox(): Flow<List<MirrorOutbox>>
    val lines: Flow<PhoneLinesState>
    val sync: StateFlow<SyncUiState>

    /** Unsent text, kept in memory only: the tablet's draft store is its own space. */
    var draft: String

    /** Outlives the screen: what the user asked for is finished after they have left the thread. */
    val durable: CoroutineScope

    /** Whether the phone granted this tablet sending. */
    suspend fun canSend(): Boolean
    suspend fun tabletSms(): TabletSms
    suspend fun send(body: String, line: LineChoice): SendAdmission
    suspend fun retry(clientMessageId: String, confirmed: Boolean): Boolean
    suspend fun discard(clientMessageId: String): Boolean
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
    /** The row of the last message sent from here, so that the view can show it. */
    val sentId: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneThreadViewModel(
    private val source: PhoneThreadSource,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    var draft by mutableStateOf(source.draft)
        private set

    /** The tablet conversation to open after a confirmed hand-off; cleared once used. */
    var openRoute by mutableStateOf<String?>(null)
        private set

    private data class Choices(
        val pickedSim: String? = null,
        val canSend: Boolean = true,
        val tablet: TabletSms = TabletSms.NO_SMS,
        val sending: Boolean = false,
        val rejection: SendRejection? = null,
        val askHandOff: Boolean = false,
        val askResend: String? = null,
        val failed: Boolean = false,
        val sentId: String? = null,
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

    val state: StateFlow<PhoneThreadState> = combine(
        source.conversation(), history, source.lines, source.sync, choices,
    ) { conversation, history, lines, sync, choice ->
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
            rejection = choice.rejection,
            sending = choice.sending,
            banner = bannerOf(sync, lines),
            askHandOff = choice.askHandOff,
            askResend = choice.askResend,
            failed = choice.failed,
            sentId = choice.sentId,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), PhoneThreadState())

    fun onDraftChange(text: String) {
        draft = text
        source.draft = text
        choices.update { it.copy(rejection = null, failed = false) }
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
        source.durable.launch { source.markRead() }
    }

    fun pick(target: LineTarget) {
        if (target == LineTarget.Tablet) {
            choices.update { it.copy(askHandOff = true) }
        } else {
            choices.update { it.copy(pickedSim = (target as? LineTarget.PhoneSim)?.simRef, rejection = null) }
        }
    }

    fun cancelHandOff() = choices.update { it.copy(askHandOff = false) }

    fun confirmHandOff() {
        if (!choices.value.askHandOff) return
        choices.update { it.copy(askHandOff = false) }
        val handed = draft
        source.durable.launch {
            openRoute = source.handOff(address, handed)
            onDraftChange("")
        }
    }

    fun routeOpened() {
        openRoute = null
    }

    /** One press, one message: ignored while the previous one is being saved. */
    fun send() {
        val current = state.value
        val text = draft
        if (choices.value.sending || text.isBlank() || !current.replyable || current.block != null) return
        choices.update { it.copy(sending = true, rejection = null, failed = false) }
        source.durable.launch {
            var rejection: SendRejection? = SendRejection.STORAGE
            try {
                when (val result = source.send(text, current.selected.choice())) {
                    is SendAdmission.Queued -> {
                        rejection = null
                        choices.update { it.copy(sentId = result.clientMessageId) }
                        // The stored draft too: the screen that typed it may be gone.
                        if (source.draft == text) onDraftChange("")
                    }
                    is SendAdmission.Rejected -> rejection = result.reason
                }
            } finally {
                choices.update { it.copy(sending = false, rejection = rejection) }
            }
        }
    }

    fun retry(clientMessageId: String, needsConfirmation: Boolean) {
        if (needsConfirmation) {
            choices.update { it.copy(askResend = clientMessageId) }
        } else {
            act { source.retry(clientMessageId, false) }
        }
    }

    fun cancelResend() = choices.update { it.copy(askResend = null) }

    fun confirmResend() {
        val id = choices.value.askResend ?: return
        choices.update { it.copy(askResend = null) }
        act { source.retry(id, true) }
    }

    fun delete(clientMessageId: String) = act { source.discard(clientMessageId) }

    private fun act(action: suspend () -> Boolean) {
        choices.update { it.copy(failed = false) }
        source.durable.launch {
            if (!action()) choices.update { it.copy(failed = true) }
        }
    }

    companion object {
        const val PAGE = 50
        private const val STOP_AFTER_MS = 5_000L
    }
}
