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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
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
    /** The conversation was deleted or the link ended: leave the thread. */
    val gone: Boolean = false,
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
)

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneThreadViewModel(private val source: PhoneThreadSource) : ViewModel() {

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
    )

    private val choices = MutableStateFlow(Choices())
    private val limit = MutableStateFlow(PAGE)
    private var loadedCount = 0
    private var address = ""

    private val history = combine(limit.flatMapLatest { source.messages(it) }, source.outbox()) { messages, outbox ->
        loadedCount = messages.size
        threadItems(messages, outbox)
    }

    val state: StateFlow<PhoneThreadState> = combine(
        source.conversation(), history, source.lines, source.sync, choices,
    ) { conversation, items, lines, sync, choice ->
        if (conversation == null || conversation.tombstone) {
            return@combine PhoneThreadState(loaded = true, gone = true)
        }
        address = conversation.address
        val options = lineOptions(lines, conversation.preferredSimRef, choice.tablet)
        val selected = selectedLine(options, conversation.preferredSimRef, choice.pickedSim)
        PhoneThreadState(
            loaded = true,
            title = conversation.title.ifBlank { conversation.address },
            unread = conversation.unreadCount,
            items = items,
            replyable = isReplyableAddress(conversation.address),
            options = options,
            selected = selected,
            block = phoneBlock(conversation, choice.canSend, lines, selected),
            rejection = choice.rejection,
            sending = choice.sending,
            banner = bannerOf(sync, lines),
            askHandOff = choice.askHandOff,
            askResend = choice.askResend,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), PhoneThreadState())

    fun onDraftChange(text: String) {
        draft = text
        source.draft = text
        choices.update { it.copy(rejection = null) }
    }

    fun loadOlder() {
        if (loadedCount >= limit.value) limit.value += PAGE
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
        viewModelScope.launch { source.markRead() }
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
        viewModelScope.launch {
            openRoute = source.handOff(address, draft)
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
        choices.update { it.copy(sending = true, rejection = null) }
        viewModelScope.launch {
            var rejection: SendRejection? = SendRejection.STORAGE
            try {
                when (val result = source.send(text, current.selected.choice())) {
                    is SendAdmission.Queued -> {
                        rejection = null
                        if (draft == text) onDraftChange("")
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
            viewModelScope.launch { source.retry(clientMessageId, false) }
        }
    }

    fun cancelResend() = choices.update { it.copy(askResend = null) }

    fun confirmResend() {
        val id = choices.value.askResend ?: return
        choices.update { it.copy(askResend = null) }
        viewModelScope.launch { source.retry(id, true) }
    }

    fun delete(clientMessageId: String) {
        viewModelScope.launch { source.discard(clientMessageId) }
    }

    companion object {
        const val PAGE = 50
        private const val STOP_AFTER_MS = 5_000L
    }
}
