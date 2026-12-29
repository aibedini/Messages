package com.autonomousone.messages.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import com.autonomousone.messages.R
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.ui.theme.StatusError
import com.autonomousone.messages.ui.theme.UnreadBadgeColor
import com.autonomousone.messages.utils.formatConversationDate

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun SmsItem(
    sms: Sms,
    /** Resolved display name (contact lookup is done in the ViewModel/caller,
     *  never inside composition — RFP §8). */
    displayName: String,
    onClick: () -> Unit,
    onArchive: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    /** Long-press → Pin / Unpin. */
    onPin: (() -> Unit)? = null,
    /** Long-press → Block number. */
    onBlock: (() -> Unit)? = null,
    /** Spam folder → "Not spam", returning the conversation to the Inbox. */
    onNotSpam: (() -> Unit)? = null,
    /** Any row → "Mark as spam" (blocks and moves to the Spam folder). */
    onReportSpam: (() -> Unit)? = null,
    /** Short provenance badge shown on a Spam-folder row ("Auto-filtered" / "Reported"). */
    spamBadge: String? = null,
    /** True when this thread is pinned (shows a filled pin badge). */
    isPinned: Boolean = false,
    /** Non-empty → show italic "Draft: …" instead of the message snippet. */
    draftText: String = "",
    /** True when this row is the user's most recent conversation (shows a tiny "you" under the date). */
    showYouMarker: Boolean = false,
    /** When true, the left swipe shows "Unarchive" instead of "Archive". */
    isArchived: Boolean = false,
    /**
     * FEATURE 9: multi-select is active for this list. Taps toggle selection and
     * the row paints a checkbox; a long-press still opens the row menu so Pin /
     * Block / Archive / Delete stay reachable while selecting.
     */
    selectionMode: Boolean = false,
    /** This row is part of the current selection. */
    selected: Boolean = false,
    /**
     * Long-press entry point for selection mode. When it is set, a long-press
     * outside selection mode SELECTS the row instead of opening the menu (the
     * menu moves to the trailing overflow button, so nothing becomes
     * unreachable).
     */
    onLongPress: (() -> Unit)? = null,
    /** Tap while [selectionMode] is on. */
    onToggleSelect: (() -> Unit)? = null,
    /** Drawn before the preview, for a preview that stands in for the text. */
    previewIcon: ImageVector? = null,
    modifier: Modifier = Modifier
) {
    var menuOpen by remember { mutableStateOf(false) }

    val hasRowMenu = onPin != null || onBlock != null || onArchive != null ||
        onNotSpam != null || onReportSpam != null || onDelete != null

    val dismissState = rememberSwipeToDismissBoxState(
        // v2.6.19: accidental side-drags while scrolling vertically used
        // to fire archive/delete at the default 50% threshold. A swipe
        // action is now a TWO-STAGE gesture: bold "release" feedback at
        // ~72% and commit only past 85% of the row width — a fast fling
        // that doesn't carry the row that far bounces back harmlessly.
        positionalThreshold = { distance -> distance * 0.85f },
        confirmValueChange = { value ->
            when (value) {
                SwipeToDismissBoxValue.StartToEnd -> {
                    onArchive?.invoke()
                    false   // keep the item in the list — Home shows a confirm sheet
                }
                SwipeToDismissBoxValue.EndToStart -> {
                    onDelete?.invoke()
                    false   // confirm before anything moves
                }
                SwipeToDismissBoxValue.Settled -> false
            }
        }
    )

    // Determine which direction is active
    val isStartToEnd = dismissState.targetValue == SwipeToDismissBoxValue.StartToEnd
    val isEndToStart = dismissState.targetValue == SwipeToDismissBoxValue.EndToStart

    // How far past the trigger threshold the drag currently is (0f..1f) —
    // drives the "release to archive" confirmation state. Commit happens at
    // 85% of the row (see positionalThreshold), so the bold copy appears a
    // beat before the gesture actually fires.
    val progress = dismissState.progress
    val pastThreshold = progress >= 0.72f

    // Background colour for each direction
    val archiveColor = MaterialTheme.colorScheme.secondary
    val deleteColor = StatusError

    val bgColor by animateColorAsState(
        targetValue = when {
            isStartToEnd -> if (pastThreshold) archiveColor else archiveColor.copy(alpha = 0.55f)
            isEndToStart -> deleteColor
            else -> Color.Transparent
        },
        label = "swipeBgColor"
    )

    // Icon scale pops up when the swipe passes the threshold
    val iconScale by animateFloatAsState(
        targetValue = when {
            isStartToEnd || isEndToStart -> 1.15f
            else -> 0.85f
        },
        animationSpec = spring(),
        label = "swipeIconScale"
    )

    SwipeToDismissBox(
        state = dismissState,
        // FEATURE 9: swipes are disabled while selecting — a horizontal drag
        // during multi-select must never fire archive/delete on one row.
        enableDismissFromStartToEnd = onArchive != null && !selectionMode,
        enableDismissFromEndToStart = onDelete != null && !selectionMode,
        backgroundContent = {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(bgColor)
                    .padding(horizontal = 24.dp),
                contentAlignment = if (isStartToEnd) Alignment.CenterStart else Alignment.CenterEnd
            ) {
                when {
                    isStartToEnd -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.scale(iconScale)
                        ) {
                            Icon(
                                imageVector = if (isArchived) Icons.Default.Unarchive else Icons.Default.Archive,
                                contentDescription = if (isArchived) stringResource(R.string.list_unarchive) else stringResource(R.string.list_archive_cd),
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                            Text(
                                // Confirmation copy: dim while dragging, bold at release point.
                                text = when {
                                    isArchived -> stringResource(R.string.list_release_to_unarchive)
                                    pastThreshold -> stringResource(R.string.list_release_to_archive)
                                    else -> stringResource(R.string.list_archive)
                                },
                                color = Color.White,
                                fontWeight = if (pastThreshold || isArchived) FontWeight.Bold else FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                        }
                    }
                    isEndToStart -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.scale(iconScale)
                        ) {
                            Text(
                                text = stringResource(R.string.action_delete),
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp
                            )
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = stringResource(R.string.action_delete),
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        },
        content = {
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .combinedClickable(
                        onClick = {
                            if (selectionMode && onToggleSelect != null) onToggleSelect() else onClick()
                        },
                        onLongClick = when {
                            // FEATURE 9: long-press is the selection entry gesture.
                            !selectionMode && onLongPress != null -> onLongPress
                            // In selection mode (and for rows without a selection
                            // entry) the row menu keeps every legacy action reachable.
                            hasRowMenu -> ({ menuOpen = true })
                            else -> null
                        }
                    ),
                color = when {
                    selected -> MaterialTheme.colorScheme.secondaryContainer
                    sms.unread -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.12f)
                    else -> MaterialTheme.colorScheme.background
                }
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (selectionMode) {
                            // Display-only: the whole row is the touch target.
                            Checkbox(
                                checked = selected,
                                onCheckedChange = null,
                                modifier = Modifier.padding(end = 4.dp)
                            )
                        }

                        Avatar(
                            name = displayName,
                            size = AvatarSize.Medium
                        )

                        Spacer(modifier = Modifier.width(16.dp))

                        Column(
                            modifier = Modifier.weight(1f)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (isPinned) {
                                    Icon(
                                        imageVector = Icons.Default.PushPin,
                                        contentDescription = "Pinned",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .size(14.dp)
                                            .padding(end = 4.dp)
                                    )
                                }
                                Text(
                                    text = displayName,
                                    fontWeight = if (sms.unread) FontWeight.ExtraBold else FontWeight.SemiBold,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (!spamBadge.isNullOrBlank()) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = MaterialTheme.colorScheme.errorContainer
                                    ) {
                                        Text(
                                            text = spamBadge,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(4.dp))

                            if (draftText.isNotBlank()) {
                                // WhatsApp/Telegram-style draft line.
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = stringResource(R.string.list_draft_label),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 1
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = draftText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontStyle = FontStyle.Italic,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            } else {
                                // The newest outgoing message's verdict, when it needs attention.
                                //
                                // The prefix answers "is something wrong with this conversation?" at a
                                // glance, which a snippet alone cannot: without it a failed send and an
                                // ordinary message look identical in the list. A success state yields
                                // null, so a recovered conversation stops shouting on its own.
                                //
                                // Drafts keep precedence (the branch above), because a draft is the
                                // user's own unsent text and matters more than the last sent message.
                                val stateMarker = sms.uiState
                                    ?.let { com.autonomousone.messages.sms.SmsUiState.from(it) }
                                    ?.let { state ->
                                        com.autonomousone.messages.sms.SmsStatusPresentationMapper
                                            .rowMarker(
                                                com.autonomousone.messages.sms.SmsStatusPresentation(
                                                    state = state,
                                                    label = "",
                                                    detail = null,
                                                    canRetry = false,
                                                    duplicateRisk = false
                                                ),
                                                isOutgoing = sms.type == 2
                                            )
                                    }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (stateMarker != null) {
                                        Text(
                                            text = "$stateMarker · ",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = if (
                                                sms.uiState ==
                                                com.autonomousone.messages.sms.SmsUiState.SENDING.name
                                            ) {
                                                // A send in progress is not an error, so it is not red.
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                            maxLines = 1
                                        )
                                    }
                                    if (previewIcon != null) {
                                        Icon(
                                            imageVector = previewIcon,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(end = 4.dp).size(14.dp)
                                        )
                                    }
                                    Text(
                                        text = sms.message,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (sms.unread) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (sms.unread) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.width(12.dp))

                        Column(
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = formatConversationDate(sms.date),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = if (sms.unread) FontWeight.Bold else FontWeight.Medium,
                                color = if (sms.unread) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                                }
                            )

                            // Tiny "you" marker: the last message in this
                            // conversation was sent by the user.
                            if (showYouMarker && sms.type == 2) {
                                Text(
                                    text = "you",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                                )
                            }

                            if (sms.unread) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(UnreadBadgeColor)
                                )
                            }
                        }

                        // FEATURE 9: the row menu's permanent affordance. With
                        // long-press taken by selection mode, this is what keeps
                        // Pin / Block / Archive / Delete reachable on Home.
                        if (hasRowMenu) {
                            IconButton(
                                onClick = { menuOpen = true },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = stringResource(R.string.list_more_actions),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // Long-press conversation menu
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        if (onNotSpam != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.spam_not_spam)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.CheckCircle,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    onNotSpam()
                                }
                            )
                        }
                        if (onReportSpam != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.list_mark_spam)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Block,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    onReportSpam()
                                }
                            )
                        }
                        if (onPin != null) {
                            DropdownMenuItem(
                                text = { Text(if (isPinned) stringResource(R.string.list_unpin) else stringResource(R.string.list_pin_to_top)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (isPinned) Icons.Outlined.PushPin else Icons.Default.PushPin,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    onPin()
                                }
                            )
                        }
                        // v2.6.19: in the Archived view the same callback means
                        // "unarchive" (Home's confirm dialog branches on the
                        // current tab) — previously the long-press menu hid ALL
                        // archive actions in that view, leaving swipe as the
                        // only way out.
                        if (onArchive != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(
                                    if (isArchived) R.string.list_unarchive else R.string.list_archive)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (isArchived) Icons.Default.Unarchive else Icons.Default.Archive,
                                        contentDescription = null)
                                },
                                onClick = {
                                    menuOpen = false
                                    onArchive()
                                }
                            )
                        }
                        if (onBlock != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.list_block_number)) },
                                leadingIcon = { Icon(Icons.Outlined.Block, contentDescription = null) },
                                onClick = {
                                    menuOpen = false
                                    onBlock()
                                }
                            )
                        }
                        if (onDelete != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_delete), color = StatusError) },
                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = StatusError) },
                                onClick = {
                                    menuOpen = false
                                    onDelete()
                                }
                            )
                        }
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(start = 84.dp),
                        thickness = 0.5.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                    )
                }
            }
        }
    )
}