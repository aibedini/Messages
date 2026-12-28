package com.autonomousone.messages.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SearchOff
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.autonomousone.messages.R
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.ui.components.AppSearchBar
import com.autonomousone.messages.ui.components.EmptyView
import com.autonomousone.messages.ui.components.MessagesBottomNav
import com.autonomousone.messages.ui.components.SmsItem
import com.autonomousone.messages.utils.formatFullTimestamp
import java.text.NumberFormat

/** The widest a phone-space column gets on a tablet, as on the link screen. */
internal val PHONE_CONTENT_MAX_WIDTH = 560.dp

/** The phone space's home: its conversations, its search, its own state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneSpaceScreen(navController: NavController, tabs: (@Composable () -> Unit)?) {
    val app = LocalContext.current.applicationContext
    val viewModel = viewModel { PhoneConversationListViewModel(AndroidPhoneListSource(app)) }
    val state by viewModel.state.collectAsStateWithLifecycle()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            stringResource(if (tabs == null) R.string.phone_space_title else R.string.app_name),
                            fontWeight = FontWeight.Bold,
                        )
                    },
                    actions = {
                        IconButton(onClick = { navController.navigate(Screen.Settings.route) }) {
                            Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.settings_title))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                )
                tabs?.invoke()
            }
        },
        bottomBar = { MessagesBottomNav(navController = navController) },
    ) { padding ->
        PhoneListContent(
            state = state,
            query = viewModel.query,
            refreshing = viewModel.refreshing,
            onQueryChange = viewModel::onQueryChange,
            onRefresh = { viewModel.refresh(pulled = true) },
            onLoadMore = viewModel::loadMore,
            onOpen = { navController.navigate(Screen.PhoneThread.createRoute(it)) },
            onLinkAgain = { navController.navigate(Screen.LinkToPhone.route) },
            onRetry = { viewModel.refresh(pulled = true) },
            modifier = Modifier.padding(padding),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneListContent(
    state: PhoneListState,
    query: String,
    refreshing: Boolean,
    onQueryChange: (String) -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onOpen: (conversationId: String) -> Unit,
    onLinkAgain: () -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    onRetry: () -> Unit = onRefresh,
) {
    // Search results scroll on their own, so that the list is where it was left afterwards.
    val resultsState = rememberSaveable(state.resultsFor, saver = LazyListState.Saver) { LazyListState() }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = PHONE_CONTENT_MAX_WIDTH).fillMaxSize()) {
            state.banner?.let { PhoneBannerCard(it, onLinkAgain, onRetry) }
            AppSearchBar(
                query = query,
                onQueryChange = onQueryChange,
                placeholderText = stringResource(R.string.phone_search_hint),
            )
            if (state.firstSync) FirstSyncStatus(state.firstSyncRows, state.firstSyncRunning)
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = onRefresh,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                when {
                    !state.loaded -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    state.rows.isEmpty() -> EmptyList(state, query)
                    else -> Rows(state, if (state.searching) resultsState else listState, onOpen, onLoadMore)
                }
            }
        }
    }
}

@Composable
private fun EmptyList(state: PhoneListState, query: String) {
    // Scrollable, so that pulling to refresh works on an empty list too.
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        when {
            state.searching -> EmptyView(
                title = stringResource(R.string.home_search_no_results),
                subtitle = stringResource(R.string.home_search_no_results_fmt, query),
                icon = Icons.Default.SearchOff,
                buttonText = null,
            )
            // The progress above says why it is empty.
            !state.firstSync -> EmptyView(
                title = stringResource(R.string.phone_empty_title),
                subtitle = stringResource(R.string.phone_empty_body),
                icon = Icons.Default.Smartphone,
                buttonText = null,
            )
        }
    }
}

@Composable
private fun Rows(
    state: PhoneListState,
    listState: LazyListState,
    onOpen: (String) -> Unit,
    onLoadMore: () -> Unit,
) {
    val rows = state.rows
    val nearEnd by remember(listState, rows.size) {
        derivedStateOf {
            (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= rows.size - LOAD_AHEAD
        }
    }
    LaunchedEffect(nearEnd, rows.size) { if (nearEnd) onLoadMore() }
    // A conversation that moves to the top must not slide in out of sight above the reader.
    val first = rows.first().conversationId
    val atTop = remember(first) { Snapshot.withoutReadObservation { listState.firstVisibleItemIndex == 0 } }
    LaunchedEffect(first) { if (atTop) listState.scrollToItem(0) }

    val lockedText = stringResource(R.string.phone_locked_short)
    val unknown = stringResource(R.string.phone_unknown_sender)
    val unreadText = stringResource(R.string.phone_unread)
    // On a wide screen the rows share the edges of the search box and the banner.
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val side = if (width > PHONE_CONTENT_MAX_WIDTH) 20.dp else 0.dp
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = side)) {
        items(rows, key = { it.conversationId }) { row ->
            val title = isolateNumber(row.title.ifBlank { unknown })
            SmsItem(
                sms = Sms(
                    id = 0, threadId = 0, sender = title,
                    message = if (row.locked) lockedText else row.preview,
                    date = row.time, unread = row.unread, type = 1,
                ),
                displayName = title,
                previewIcon = if (row.locked) Icons.Default.Lock else null,
                onClick = { onOpen(row.conversationId) },
                modifier = if (row.unread) Modifier.semantics { stateDescription = unreadText } else Modifier,
            )
        }
    }
}

private const val LOAD_AHEAD = 10

/** The first copy of the phone's messages; the server gives no total, so only a count. */
@Composable
fun FirstSyncStatus(rows: Long, running: Boolean) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(R.string.phone_first_sync), style = MaterialTheme.typography.bodyMedium)
        if (running) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Text(
                stringResource(R.string.phone_first_sync_paused),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (rows > 0) {
            Text(
                stringResource(R.string.phone_first_sync_rows, NumberFormat.getIntegerInstance().format(rows)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** What is wrong between this tablet and the phone, with the way out where there is one. */
@Composable
fun PhoneBannerCard(banner: PhoneBanner, onLinkAgain: () -> Unit, onRetry: () -> Unit = {}) {
    val text = when (banner) {
        PhoneBanner.UpdateRequired -> stringResource(R.string.phone_update_required)
        PhoneBanner.LinkAgain -> stringResource(R.string.phone_storage_error)
        PhoneBanner.ServerTrouble -> stringResource(R.string.phone_server_trouble)
        PhoneBanner.KeysDegraded -> stringResource(R.string.phone_keys_degraded)
        PhoneBanner.PhoneNeverSeen -> stringResource(R.string.phone_never_seen)
        is PhoneBanner.PhoneOffline ->
            listOfNotNull(stringResource(R.string.phone_offline), lastSeen(banner.seenAt)).joinToString(" ")
        is PhoneBanner.TabletOffline -> listOfNotNull(
            stringResource(R.string.phone_tablet_offline),
            lastSeen(banner.phoneSeenAt) ?: banner.updatedAt?.let {
                stringResource(R.string.phone_last_update, formatFullTimestamp(it))
            },
        ).joinToString(" ")
    }
    Card(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (banner == PhoneBanner.LinkAgain) {
                // Trying again loses nothing, so it comes first.
                FilledTonalButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                TextButton(onClick = onLinkAgain) { Text(stringResource(R.string.phone_link_again)) }
            }
        }
    }
}

@Composable
private fun lastSeen(at: Long?): String? =
    at?.let { stringResource(R.string.phone_last_seen, formatFullTimestamp(it)) }
