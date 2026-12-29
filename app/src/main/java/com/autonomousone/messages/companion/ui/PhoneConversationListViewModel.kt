package com.autonomousone.messages.companion.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.send.PhoneLinesState
import com.autonomousone.messages.companion.sync.SyncUiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** What the phone list needs from the rest of the app. */
interface PhoneListSource {
    fun conversations(limit: Int): Flow<List<MirrorConversation>>
    fun lockedHeads(limit: Int): Flow<List<String>>
    suspend fun search(query: String): List<MirrorConversation>
    suspend fun lockedAmong(ids: List<String>): List<String>
    val sync: StateFlow<SyncUiState>
    val lines: Flow<PhoneLinesState>

    /** Brings the mirror up to date and pushes what waits in the outbox. */
    suspend fun refresh()

    /** Whether a copy of the phone's messages has ever finished. */
    suspend fun hasSnapshot(): Boolean
}

/** [loaded] false until the mirror has answered; [searching] while [rows] are search results. */
data class PhoneListState(
    val loaded: Boolean = false,
    val rows: List<PhoneRowUi> = emptyList(),
    val searching: Boolean = false,
    /** The query [rows] answer while searching; a new one starts at the top. */
    val resultsFor: String? = null,
    val banner: PhoneBanner? = null,
    val firstSync: Boolean = false,
    val firstSyncRows: Long = 0,
    /** False while a first copy waits for another pass. */
    val firstSyncRunning: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneConversationListViewModel(private val source: PhoneListSource) : ViewModel() {

    var query by mutableStateOf("")
        private set
    var refreshing by mutableStateOf(false)
        private set

    private val typed = MutableStateFlow("")
    private val limit = MutableStateFlow(PAGE)
    private var loadedCount = 0

    private val page = limit.flatMapLatest { size ->
        combine(source.conversations(size), source.lockedHeads(size)) { rows, locked ->
            phoneRows(rows, locked.toSet())
        }
    }

    /** Null while there is no search. One-shot: it reads message bodies. */
    private val results: Flow<Pair<String, List<PhoneRowUi>>?> = typed.map { it.trim() }.distinctUntilChanged()
        .transformLatest { text ->
            if (text.isEmpty()) {
                emit(null)
            } else {
                delay(SEARCH_DEBOUNCE_MS)
                val found = source.search(text)
                val locked = source.lockedAmong(found.map { it.conversationId })
                emit(text to phoneRows(found, locked.toSet()))
            }
        }

    val state: StateFlow<PhoneListState> = combine(
        flow { page.collect { emit(it) } },
        results,
        source.sync.map { it to (it.lastSyncedAt == null && !source.hasSnapshot()) },
        source.lines,
    ) { rows, found, (sync, never), lines ->
        loadedCount = rows.size
        PhoneListState(
            loaded = true,
            rows = found?.second ?: rows,
            searching = found != null,
            resultsFor = found?.first,
            banner = bannerOf(sync, lines),
            firstSync = sync.firstSync || never,
            firstSyncRows = sync.firstSyncRows,
            firstSyncRunning = sync.syncing,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), PhoneListState())

    fun onQueryChange(text: String) {
        query = text
        typed.value = text
    }

    /** The list's end is near: ask for one page more, unless the last one was not filled. */
    fun loadMore() {
        if (typed.value.isBlank() && loadedCount >= limit.value) limit.value += PAGE
    }

    /** [pulled]: the user asked, so the wait is shown; a resume syncs quietly. */
    fun refresh(pulled: Boolean = false) {
        if (refreshing) return
        if (pulled) refreshing = true
        viewModelScope.launch {
            try {
                source.refresh()
            } finally {
                if (pulled) refreshing = false
            }
        }
    }

    companion object {
        const val PAGE = 50
        const val SEARCH_DEBOUNCE_MS = 400L
        private const val STOP_AFTER_MS = 5_000L
    }
}
