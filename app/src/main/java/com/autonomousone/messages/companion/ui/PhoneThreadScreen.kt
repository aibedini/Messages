package com.autonomousone.messages.companion.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.autonomousone.messages.R
import com.autonomousone.messages.companion.notify.OpenPhoneThread
import com.autonomousone.messages.companion.notify.PhoneMessageNotifier
import com.autonomousone.messages.companion.send.CanRetry
import com.autonomousone.messages.companion.send.SendRejection
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.navigation.Screen
import com.autonomousone.messages.sms.SmsUiState
import com.autonomousone.messages.ui.components.ChatBubble
import com.autonomousone.messages.ui.components.contentAwareTextStyle
import com.autonomousone.messages.ui.conversation.DateSeparatorChip
import com.autonomousone.messages.ui.design.MessagesSpacing
import com.autonomousone.messages.utils.AppLockState
import com.autonomousone.messages.utils.formatDateHeader
import kotlinx.coroutines.launch

/** What the thread can ask for. */
data class PhoneThreadActions(
    val onBack: () -> Unit = {},
    val onLinkAgain: () -> Unit = {},
    val onDraftChange: (String) -> Unit = {},
    val onSend: () -> Unit = {},
    val onPick: (LineTarget) -> Unit = {},
    val onLoadOlder: () -> Unit = {},
    val onRetry: (rowId: String, needsConfirmation: Boolean) -> Unit = { _, _ -> },
    val onDelete: (rowId: String) -> Unit = {},
    val onConfirmHandOff: () -> Unit = {},
    val onCancelHandOff: () -> Unit = {},
    val onConfirmResend: () -> Unit = {},
    val onCancelResend: () -> Unit = {},
    val onRefresh: () -> Unit = {},
)

/** One conversation of the phone. */
@Composable
fun PhoneThreadScreen(navController: NavController, conversationId: String) {
    val app = LocalContext.current.applicationContext
    val viewModel = viewModel(key = "phone_thread_$conversationId") {
        PhoneThreadViewModel(AndroidPhoneThreadSource(app, conversationId))
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val linked = rememberIsLinked()

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    // While on screen it is not notified about, and what was is cancelled.
    LifecycleResumeEffect(conversationId, AppLockState.locked) {
        if (OpenPhoneThread.shown(conversationId, AppLockState.locked)) {
            PhoneMessageNotifier(app).cancel(conversationId)
        }
        onPauseOrDispose { OpenPhoneThread.hidden(conversationId) }
    }
    // Read only while someone is looking.
    LifecycleResumeEffect(state.loaded, state.unread, AppLockState.locked) {
        if (state.loaded && !AppLockState.locked) viewModel.markRead()
        onPauseOrDispose {}
    }
    // A thread that closes by itself says why.
    val context = LocalContext.current
    val deleted = stringResource(R.string.phone_thread_deleted)
    val unlinked = stringResource(R.string.phone_reject_not_linked)
    LaunchedEffect(state.gone, linked) {
        if (state.gone || !linked) {
            Toast.makeText(context, if (linked) deleted else unlinked, Toast.LENGTH_LONG).show()
            navController.popBackStack(Screen.PhoneThread.route, inclusive = true)
        }
    }
    LaunchedEffect(viewModel.openRoute) {
        val route = viewModel.openRoute ?: return@LaunchedEffect
        viewModel.routeOpened()
        // Back from there lands on the tablet tab.
        navController.navigate(route) { popUpTo(Screen.Home.route) }
    }

    PhoneThreadContent(
        state = state,
        draft = viewModel.draft,
        actions = PhoneThreadActions(
            onBack = { navController.popBackStack() },
            onLinkAgain = { navController.navigate(Screen.LinkToPhone.route) },
            onDraftChange = viewModel::onDraftChange,
            onSend = viewModel::send,
            onPick = viewModel::pick,
            onLoadOlder = viewModel::loadOlder,
            onRetry = viewModel::retry,
            onDelete = viewModel::delete,
            onConfirmHandOff = viewModel::confirmHandOff,
            onCancelHandOff = viewModel::cancelHandOff,
            onConfirmResend = viewModel::confirmResend,
            onCancelResend = viewModel::cancelResend,
            onRefresh = viewModel::refresh,
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneThreadContent(
    state: PhoneThreadState,
    draft: String,
    actions: PhoneThreadActions,
    listState: LazyListState = rememberLazyListState(),
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    // Nothing is claimed about the sender before the conversation is read.
                    val known = state.loaded && !state.missing && !state.gone
                    val unknown = stringResource(R.string.phone_unknown_sender)
                    ThreadTitle(if (known) isolateNumber(state.title.ifBlank { unknown }) else "")
                },
                navigationIcon = {
                    IconButton(onClick = actions.onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.link_back),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(Modifier.widthIn(max = PHONE_CONTENT_MAX_WIDTH).fillMaxSize()) {
                state.banner?.let { PhoneBannerCard(it, actions.onLinkAgain, actions.onRefresh) }
                when {
                    !state.loaded -> Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    state.missing -> ThreadNotice(R.string.phone_thread_missing, Modifier.weight(1f))
                    state.items.isEmpty() -> ThreadNotice(R.string.phone_thread_empty, Modifier.weight(1f))
                    else -> History(state, listState, actions, Modifier.weight(1f))
                }
                if (state.loaded && !state.gone && !state.missing) ReplyArea(state, draft, actions)
            }
        }
    }

    if (state.askHandOff) {
        ConfirmDialog(
            title = R.string.phone_handoff_title,
            body = R.string.phone_handoff_body,
            confirm = R.string.phone_handoff_confirm,
            onConfirm = actions.onConfirmHandOff,
            onDismiss = actions.onCancelHandOff,
        )
    }
    if (state.askResend != null) {
        ConfirmDialog(
            title = R.string.phone_resend_title,
            body = R.string.phone_resend_body,
            confirm = R.string.phone_resend_confirm,
            onConfirm = actions.onConfirmResend,
            onDismiss = actions.onCancelResend,
        )
    }
}

/** The second line says which space this is: the same contact also has a thread on the tablet. */
@Composable
private fun ThreadTitle(title: String) {
    Column {
        Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Default.Smartphone,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text(
                stringResource(R.string.phone_from),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun ThreadNotice(text: Int, modifier: Modifier) {
    Box(modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(
            stringResource(text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun History(
    state: PhoneThreadState,
    listState: LazyListState,
    actions: PhoneThreadActions,
    modifier: Modifier,
) {
    val items = state.items
    val scope = rememberCoroutineScope()
    val nearOldest by remember(listState, items.size) {
        derivedStateOf {
            items.isNotEmpty() &&
                (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= items.size - LOAD_AHEAD
        }
    }
    // Keyed on what was read, not on what is shown: a page of locked messages adds no item.
    LaunchedEffect(nearOldest, state.loadedCount) { if (nearOldest && state.hasMore) actions.onLoadOlder() }
    // Follow new messages only for a reader at the newest one; anyone reading back stays put.
    val newest = items.firstOrNull()?.key
    val wasAtBottom = remember(newest) {
        Snapshot.withoutReadObservation { listState.firstVisibleItemIndex == 0 }
    }
    LaunchedEffect(newest) { if (wasAtBottom) listState.scrollToItem(0) }
    // One's own message is shown even to a reader who was further back.
    val ownArrived = state.sentId != null && (items.firstOrNull() as? ThreadItem.Bubble)?.rowId == state.sentId
    LaunchedEffect(ownArrived) { if (ownArrived) listState.scrollToItem(0) }
    val showJump by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex > 2 } }

    Box(modifier.fillMaxWidth()) {
        LazyColumn(
            state = listState,
            reverseLayout = true,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = MessagesSpacing.Md + 2.dp, vertical = MessagesSpacing.Sm),
            verticalArrangement = Arrangement.spacedBy(MessagesSpacing.Xs),
        ) {
            items(items, key = { it.key }, contentType = { it.javaClass }) { item ->
                when (item) {
                    is ThreadItem.Day -> DateSeparatorChip(formatDateHeader(item.time))
                    is ThreadItem.Locked -> LockedMessagesRow(item.count)
                    is ThreadItem.Bubble -> PhoneBubble(item, actions.onRetry, actions.onDelete)
                }
            }
        }
        if (showJump) {
            SmallFloatingActionButton(
                onClick = { scope.launch { listState.animateScrollToItem(0) } },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp),
            ) {
                Icon(Icons.Default.ArrowDownward, contentDescription = stringResource(R.string.jump_to_latest))
            }
        }
    }
}

private const val LOAD_AHEAD = 10

/** A run of messages this tablet has no key for yet: one line, never an empty bubble. */
@Composable
fun LockedMessagesRow(count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Default.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (count > 1) pluralStringResource(R.plurals.phone_locked_many, count, count)
            else stringResource(R.string.phone_locked),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** The app's bubble, with what became of an outgoing message written under it. */
@Composable
fun PhoneBubble(
    item: ThreadItem.Bubble,
    onRetry: (rowId: String, needsConfirmation: Boolean) -> Unit,
    onDelete: (rowId: String) -> Unit,
) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        ChatBubble(
            sms = Sms(
                id = 0, threadId = 0, sender = "", message = item.body, date = item.time, unread = false,
                type = if (item.outgoing) 2 else 1,
                uiState = item.tick?.let { tickState(it).name },
            ),
            // A number in the phone's message is copied; dialling or texting it is the reader's choice.
            onPhoneClick = { copy(context, it) },
            deviceRecord = false,
        )
        val note = item.note
        if (note != null) {
            val failed = note in FAILURES
            Text(
                stringResource(noteText(note)),
                style = MaterialTheme.typography.labelSmall,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }
        val rowId = item.rowId
        if (rowId != null && (item.canRetry != CanRetry.NO || item.canDelete)) {
            Row {
                if (item.canRetry != CanRetry.NO) {
                    TextButton(onClick = { onRetry(rowId, item.canRetry == CanRetry.AFTER_CONFIRMATION) }) {
                        Text(stringResource(R.string.action_retry))
                    }
                }
                if (item.canDelete) {
                    TextButton(onClick = { onDelete(rowId) }) { Text(stringResource(R.string.action_delete)) }
                }
            }
        }
    }
}

private val FAILURES = setOf(StatusNote.NOT_SENT, StatusNote.NOT_SENT_SIM, StatusNote.EXPIRED, StatusNote.MAYBE_SENT)

/** The bubble's own icon: a clock until the phone has sent it. */
private fun tickState(note: StatusNote): SmsUiState = when (note) {
    StatusNote.WAITING_CONNECTION, StatusNote.WAITING_PHONE, StatusNote.PHONE_SENDING -> SmsUiState.SENDING
    StatusNote.SENT -> SmsUiState.SENT
    StatusNote.DELIVERED -> SmsUiState.DELIVERED
    StatusNote.NOT_SENT, StatusNote.NOT_SENT_SIM, StatusNote.EXPIRED -> SmsUiState.NOT_SENT
    StatusNote.MAYBE_SENT -> SmsUiState.SEND_STATUS_UNKNOWN
}

private fun noteText(note: StatusNote): Int = when (note) {
    StatusNote.WAITING_CONNECTION -> R.string.phone_status_waiting_connection
    StatusNote.WAITING_PHONE -> R.string.phone_status_waiting_phone
    StatusNote.PHONE_SENDING -> R.string.phone_status_sending
    StatusNote.SENT -> R.string.phone_status_sent
    StatusNote.DELIVERED -> R.string.phone_status_delivered
    StatusNote.NOT_SENT -> R.string.phone_status_not_sent
    StatusNote.NOT_SENT_SIM -> R.string.phone_status_not_sent_sim
    StatusNote.EXPIRED -> R.string.phone_status_expired
    StatusNote.MAYBE_SENT -> R.string.phone_status_maybe_sent
}

private fun copy(context: Context, text: String) {
    Toast.makeText(context, context.getString(R.string.conv_number_copied), Toast.LENGTH_SHORT).show()
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("number", text))
}

@Composable
private fun ReplyArea(state: PhoneThreadState, draft: String, actions: PhoneThreadActions) {
    // A sender that takes no reply gets the explanation instead of a composer: nothing is wrong.
    if (!state.replyable) {
        ThreadNotice(rejectionText(state.block ?: SendRejection.NOT_REPLYABLE), Modifier)
        return
    }
    val reason = state.rejection ?: state.block
    Column(Modifier.fillMaxWidth()) {
        if (state.failed || state.simGone) {
            Text(
                stringResource(if (state.simGone) R.string.phone_retry_sim_gone else R.string.phone_action_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        reason?.let {
            Text(
                stringResource(rejectionText(it)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        LinePicker(state.options, state.selected, actions.onPick)
        PhoneComposer(
            draft = draft,
            onDraftChange = actions.onDraftChange,
            enabled = true,
            canSend = state.block == null && !state.sending && draft.isNotBlank(),
            sending = state.sending,
            onSend = actions.onSend,
        )
    }
}

/** The conversation screen's input bar, without attachments: phone messages are text only. */
@Composable
fun PhoneComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    enabled: Boolean,
    canSend: Boolean,
    sending: Boolean,
    onSend: () -> Unit,
) {
    val hint = stringResource(R.string.phone_reply_hint)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 3.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.weight(1f).padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                if (draft.isEmpty()) {
                    Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), fontSize = 16.sp)
                }
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    enabled = enabled,
                    textStyle = contentAwareTextStyle(
                        draft,
                        MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 16.sp,
                        ),
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = hint },
                )
            }
            FilledIconButton(onClick = onSend, enabled = canSend, shape = CircleShape) {
                if (sending) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(
                        Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.phone_send),
                    )
                }
            }
        }
    }
}

private fun rejectionText(reason: SendRejection): Int = when (reason) {
    SendRejection.NOT_LINKED -> R.string.phone_reject_not_linked
    SendRejection.EMPTY_BODY -> R.string.phone_reject_empty
    SendRejection.NO_RECIPIENT -> R.string.phone_reject_no_recipient
    SendRejection.NOT_REPLYABLE -> R.string.phone_reject_not_replyable
    SendRejection.SEND_NOT_ALLOWED -> R.string.phone_reject_not_allowed
    SendRejection.PINNED_TO_OTHER_SIM -> R.string.phone_line_pinned
    SendRejection.SIM_UNAVAILABLE -> R.string.phone_reject_sim_unavailable
    SendRejection.NO_ACTIVE_SIM -> R.string.phone_reject_no_sim
    SendRejection.THREAD_UNAVAILABLE -> R.string.phone_reject_thread
    SendRejection.PHONE_NEVER_SEEN -> R.string.phone_never_seen
    SendRejection.STORAGE -> R.string.phone_reject_storage
}

@Composable
private fun ConfirmDialog(title: Int, body: Int, confirm: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(body)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
