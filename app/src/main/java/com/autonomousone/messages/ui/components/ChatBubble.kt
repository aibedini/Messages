package com.autonomousone.messages.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.util.Patterns
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.autonomousone.messages.messaging.IphoneReactionParser
import com.autonomousone.messages.messaging.MessagingPreferences
import androidx.compose.ui.res.stringResource
import com.autonomousone.messages.R
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.ui.theme.FailedTint
import com.autonomousone.messages.utils.formatFullTimestamp
import com.autonomousone.messages.utils.formatMessageTime

/** Status icon + accessibility label for outgoing bubbles. */
private data class StatusVisual(
    val icon: ImageVector,
    val label: String,
    /**
     * True when the message did NOT reach the recipient by any evidence we have.
     *
     * A flag rather than comparing icons at the call site: "is this a failure" is a fact about the
     * state, and deriving it from which glyph was chosen would silently break the moment two states
     * shared an icon.
     */
    val isFailure: Boolean = false
)

/** A tappable entity (link or phone number) inside a message body. */
internal data class MessageEntity(val text: String, val start: Int, val end: Int, val isUrl: Boolean)

/** Finds URLs and phone numbers with their ranges; URLs take precedence. */
internal fun findMessageEntities(text: String): List<MessageEntity> {
    val entities = mutableListOf<MessageEntity>()
    val taken = mutableListOf<IntRange>()

    fun overlaps(range: IntRange) = taken.any { range.start <= it.endInclusive && range.endInclusive >= it.start }

    // Persian/Arabic digits map 1:1 to ASCII (DigitNormalizer), so indexes in
    // the mirrored string are IDENTICAL to the original text's. We run the
    // platform detectors on the mirror so Patterns.PHONE can see ۰۹۱۲… numbers,
    // then slice the ORIGINAL text with the same ranges (keeping Persian digits
    // for display and dialing).
    val asciiMirror = com.autonomousone.messages.utils.DigitNormalizer.toAsciiDigits(text)

    Patterns.WEB_URL.matcher(asciiMirror).let { m ->
        while (m.find()) {
            val range = m.start() until m.end()
            if (!overlaps(range)) {
                entities.add(MessageEntity(m.group(), m.start(), m.end(), isUrl = true))
                taken.add(range)
            }
        }
    }
    Patterns.PHONE.matcher(asciiMirror).let { m ->
        while (m.find()) {
            val candidateAscii = asciiMirror.substring(m.start(), m.end())
            val digits = candidateAscii.filter { it.isDigit() }
            // Skip year-like fragments and too-short groups.
            if (digits.length in 7..15) {
                val range = m.start() until m.end()
                if (!overlaps(range)) {
                    // Show/copy the number exactly as the sender wrote it.
                    val asWritten = text.substring(range)
                    entities.add(MessageEntity(asWritten, m.start(), m.end(), isUrl = false))
                    taken.add(range)
                }
            }
        }
    }
    return entities.sortedBy { it.start }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatBubble(
    sms: Sms,
    modifier: Modifier = Modifier,
    onForward: ((String) -> Unit)? = null,
    onPhoneClick: ((String) -> Unit)? = null,
    /** v2.6.12: invoked with the original body when the user taps Resend. */
    onResend: ((String) -> Unit)? = null,
    /**
     * Opens the full Message Details destination for THIS message.
     *
     * A callback rather than an inline dialog so Details is a real destination: scrollable, surviving
     * configuration change, and returning to this conversation on Back. Null hides the action rather
     * than opening something degraded.
     */
    onOpenDetails: ((Sms) -> Unit)? = null,
    /**
     * FEATURE 9: multi-select is active for this list. Taps toggle the bubble's
     * membership and a selected bubble is painted with a distinct container and
     * an outline, so the selection is legible at a glance.
     */
    selectionActive: Boolean = false,
    /** This bubble is part of the current selection. */
    selected: Boolean = false,
    /**
     * Long-press entry point for selection mode. A long-press outside selection
     * mode enters selection; a long-press INSIDE selection mode still opens the
     * legacy action menu (copy / copy link / forward / details). Forward
     * therefore stays the existing single-message workflow.
     */
    onEnterSelection: (() -> Unit)? = null,
    /** Tap while [selectionActive]. */
    onToggleSelection: (() -> Unit)? = null,
    /**
     * v3.4.0 FEATURE 7: the message's durable star state.
     *
     * Additive and defaulted, so every existing call site keeps its exact current
     * rendering. The indicator is READ-ONLY: starring is toggled from the
     * long-press menu (owned by the conversation screen) or from the starred list,
     * and a second control inside the bubble would race those for the same state.
     */
    isStarred: Boolean = false,
    /**
     * False for a message that has no record on this device (the phone space of a linked tablet):
     * the send detail line and the technical details, which read that record, are left out.
     */
    deviceRecord: Boolean = true
) {
    val incoming = sms.type == 1

    val context = LocalContext.current
    // iPhone tapback → emoji, only when the user enabled it in Settings > Messaging.
    val showReactionsAsEmoji = remember { MessagingPreferences(context).showIphoneReactionsAsEmoji }
    val reaction = if (incoming && showReactionsAsEmoji) {
        IphoneReactionParser.parse(sms.message)
    } else null

    // Long-press opens the action menu (copy / forward / link / details).
    var menuOpen by remember(sms.id) { mutableStateOf(false) }
    var showDetails by remember(sms.id) { mutableStateOf(false) }
    // Needed for the on-demand technical-details read, which touches Room and therefore cannot run on
    // the composition thread.
    val copyScope = rememberCoroutineScope()

    fun copyToClipboard(label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        android.widget.Toast.makeText(context, "Copied", android.widget.Toast.LENGTH_SHORT).show()
    }

    // Parse image tag if present [IMAGE:uri]
    // Only this device's own records carry the tag; text that came from elsewhere is never loaded.
    val imageUriString = if (deviceRecord && sms.message.contains("[IMAGE:")) {
        sms.message.substringAfter("[IMAGE:").substringBefore("]")
    } else null

    val captionText = if (imageUriString != null) {
        sms.message.substringAfter("]", "").trim()
    } else {
        sms.message
    }

    val entities = remember(captionText) { findMessageEntities(captionText) }

    // Asymmetrical rounded corner shape with bubble tail indicator
    val bubbleShape = if (incoming) {
        RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomEnd = 24.dp, bottomStart = 6.dp)
    } else {
        RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 24.dp, bottomEnd = 6.dp)
    }

    // Flat Google Messages-style surfaces — no gradients. A SELECTED bubble
    // swaps container + outline so multi-select is visible, not implied.
    val bubbleColor = when {
        selected -> MaterialTheme.colorScheme.tertiaryContainer
        incoming -> MaterialTheme.colorScheme.surfaceVariant
        else -> MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = when {
        selected -> MaterialTheme.colorScheme.onTertiaryContainer
        incoming -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.onPrimaryContainer
    }
    val linkColor = if (incoming) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }

    // v2.6.8: the fake `AnimatedVisibility(visible = true)` wrapper that
    // used to sit here never actually animated (a constant-visible AV plays
    // no enter on first composition) and it captured the incoming modifier
    // inside a dead lambda. Row identity/motion is now the LazyColumn's job
    // via Modifier.animateItem() at the call site — one coordinated motion
    // system, not two competing ones.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(
                if (selected) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)
                } else {
                    Color.Transparent
                }
            )
            .padding(vertical = 3.dp),
        horizontalArrangement = if (incoming) Arrangement.Start else Arrangement.End
    ) {
        Column(horizontalAlignment = if (incoming) Alignment.Start else Alignment.End) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.82f)   // RFP §17: ~78-82% max bubble width
                        .widthIn(min = 80.dp)
                        .clip(bubbleShape)
                        .background(bubbleColor)
                        .then(
                            if (selected) {
                                Modifier.border(2.dp, MaterialTheme.colorScheme.primary, bubbleShape)
                            } else {
                                Modifier
                            }
                        )
                        .combinedClickable(
                            onClick = {
                                when {
                                    selectionActive && onToggleSelection != null -> onToggleSelection()
                                    !incoming && deviceRecord -> showDetails = !showDetails
                                }
                            },
                            onLongClick = {
                                // Selection entry when idle; the legacy menu once
                                // selection mode is on (never a lost action).
                                if (!selectionActive && onEnterSelection != null) {
                                    onEnterSelection()
                                } else {
                                    menuOpen = true
                                }
                            }
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Column {
                        if (imageUriString != null) {
                            AsyncImage(
                                model = Uri.parse(imageUriString),
                                contentDescription = "Attached Image",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp)
                                    .clip(RoundedCornerShape(16.dp))
                            )
                            if (captionText.isNotBlank()) {
                                Spacer(modifier = Modifier.height(6.dp))
                            }
                        }

                        if (reaction != null) {
                            Text(
                                text = reaction.emoji,
                                fontSize = 30.sp,
                                lineHeight = 34.sp
                            )
                            reaction.quotedText?.let { quoted ->
                                Spacer(modifier = Modifier.height(3.dp))
                                // The quoted text takes its direction from ITSELF, not
                                // from the surrounding reaction emoji.
                                Text(
                                    text = "\u201C${quoted.take(80)}\u201D",
                                    style = contentAwareTextStyle(
                                        quoted,
                                        MaterialTheme.typography.bodySmall
                                    ),
                                    fontStyle = FontStyle.Italic,
                                    color = contentColor.copy(alpha = 0.85f),
                                    // Own line box, for the same reason as the body.
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        } else if (captionText.isNotBlank()) {
                            val bodyText = remember(captionText, linkColor) {
                                buildAnnotatedString {
                                    var cursor = 0
                                    entities.forEach { e ->
                                        append(captionText.substring(cursor, e.start))
                                        val entity = e
                                        if (entity.isUrl) {
                                            withLink(
                                                LinkAnnotation.Clickable(entity.text) {
                                                    runCatching {
                                                        context.startActivity(
                                                            Intent(Intent.ACTION_VIEW, Uri.parse(entity.text))
                                                        )
                                                    }
                                                }
                                            ) {
                                                withStyle(
                                                    SpanStyle(
                                                        color = linkColor,
                                                        textDecoration = TextDecoration.Underline
                                                    )
                                                ) { append(entity.text) }
                                            }
                                        } else {
                                            withLink(
                                                LinkAnnotation.Clickable(entity.text) {
                                                    onPhoneClick?.invoke(entity.text)
                                                }
                                            ) {
                                                withStyle(SpanStyle(color = linkColor, fontWeight = FontWeight.SemiBold)) {
                                                    append(entity.text)
                                                }
                                            }
                                        }
                                        cursor = e.end
                                    }
                                    append(captionText.substring(cursor))
                                }
                            }
                            Text(
                                text = bodyText,
                                color = contentColor,
                                // Direction comes from the CONTENT only. The bubble's
                                // side, tail, metadata row and actions are untouched, so
                                // a Persian OUTGOING message stays on the outgoing side
                                // and simply starts from the right.
                                style = contentAwareTextStyle(
                                    captionText,
                                    MaterialTheme.typography.bodyLarge
                                ),
                                fontSize = 15.sp,
                                lineHeight = 21.sp,
                                // THE PARAGRAPH NEEDS ROOM TO ALIGN ITSELF. `TextAlign`
                                // positions the line inside the Text node's own width,
                                // and a Text that wraps to its intrinsic content is only
                                // as wide as its longest line — so without this, an RTL
                                // paragraph with `TextDirection.Rtl` still sat on the
                                // LEFT of a wide bubble. Filling the width makes
                                // `TextAlign.Start` mean "start of the paragraph" on a
                                // real line box. It constrains only the TEXT: the bubble
                                // side, the metadata row below and every control keep
                                // their own layout.
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Row(
                            modifier = Modifier
                                .align(Alignment.End)
                                .padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // v2.6.12: GENERIC_FAILURE is ambiguous — the modem
                            // reports a failure yet the SMSC may still deliver
                            // the message (seen with UCS-2 / Persian texts on
                            // some carriers). Offer an explicit one-tap resend
                            // instead of only a dead red error icon.
                            if (sms.status == Telephony.Sms.STATUS_FAILED && onResend != null) {
                                Text(
                                    text = stringResource(R.string.bubble_resend),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = FailedTint,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { onResend?.invoke(sms.message) }
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                            }
                            // v3.4.0 FEATURE 7: a starred message is EXEMPT from
                            // global OTP cleanup, so the marker is durable user
                            // state — not decoration — and it is labelled for
                            // screen readers instead of colour-only.
                            if (isStarred) {
                                Icon(
                                    imageVector = Icons.Default.Star,
                                    contentDescription = stringResource(R.string.starred_indicator_cd),
                                    tint = contentColor.copy(alpha = 0.9f),
                                    modifier = Modifier
                                        .padding(end = 4.dp)
                                        .size(13.dp)
                                )
                            }
                            Text(
                                text = formatMessageTime(sms.date),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Normal,
                                color = contentColor.copy(alpha = 0.65f)
                            )

                            if (!incoming) {
                                Spacer(modifier = Modifier.width(4.dp))
                                // The tick reads the APP-OWNED verdict, never the raw provider status.
                                //
                                // `statusVisualFor(sms.status)` could only see Telephony.Sms.STATUS_*,
                                // which cannot express the two cases that matter most: an AMBIGUOUS
                                // transport result (the message may have left the phone) and a negative
                                // CARRIER report (it left, the network refused it). Both used to fall
                                // through to the "Sent" / "Delivered" branches and show a success tick
                                // for a message that failed — the precise defect this state model exists
                                // to end.
                                val visual = statusVisualForState(sms.uiState, sms.status)
                                Icon(
                                    imageVector = visual.icon,
                                    contentDescription = visual.label,
                                    tint = if (visual.isFailure) {
                                        FailedTint
                                    } else {
                                        contentColor.copy(alpha = 0.8f)
                                    },
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }

                    // Long-press action menu
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.action_copy)) },
                            onClick = {
                                menuOpen = false
                                copyToClipboard("message", sms.message)
                            }
                        )
                        entities.firstOrNull()?.let { e ->
                            DropdownMenuItem(
                                text = { Text(if (e.isUrl) stringResource(R.string.conv_copy_link) else stringResource(R.string.conv_copy_number)) },
                                onClick = {
                                    menuOpen = false
                                    copyToClipboard(if (e.isUrl) "link" else "number", e.text)
                                }
                            )
                        }
                        if (onForward != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_forward)) },
                                onClick = {
                                    menuOpen = false
                                    onForward(sms.message)
                                }
                            )
                        }
                        // Message Details is offered for EVERY message, incoming or outgoing.
                        //
                        // It used to be outgoing-only, which meant a received SMS — the case where a
                        // user most often wonders where a message came from — had no route to the
                        // screen at all. Received time, sender and read state are real evidence for an
                        // incoming message; the screen simply must not invent SENT/DELIVERED callbacks
                        // for one, and it does not.
                        if (onOpenDetails != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.conv_menu_message_details)) },
                                onClick = {
                                    menuOpen = false
                                    // Real destination, not an inline expansion: it needs to scroll,
                                    // it must survive a configuration change, and Back has to return to
                                    // this conversation.
                                    onOpenDetails.invoke(sms)
                                }
                            )
                        }
                        if (!incoming && deviceRecord) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.conv_copy_technical_details)) },
                                onClick = {
                                    menuOpen = false
                                    // OUTGOING ONLY. The export is a send diagnostic — transport state,
                                    // SENT result, radio error, delivery report. None of those exist for
                                    // a received message, so offering it would produce a report full of
                                    // blanks that reads like a failure.
                                    //
                                    // Read the PERSISTED row for THIS message, on demand. The bubble
                                    // holds a projection, so the diagnostics have to be fetched — and
                                    // fetching them by (source, providerId) is what guarantees the
                                    // copied text belongs to the message the user opened rather than
                                    // to whichever row rendered last.
                                    copyScope.launch {
                                        val technical = com.autonomousone.messages.sms.TechnicalDetailsText
                                            .buildFromDao(
                                                sms = sms,
                                                appVersion = com.autonomousone.messages.BuildConfig.APP_VERSION
                                            ) ?: return@launch
                                        copyToClipboard("technical details", technical)
                                    }
                                }
                            )
                        }
                    }
                }

                // Detail line: when it was sent, and the ACTUAL evidence about what happened.
                //
                // This used to be built from `sms.status` and could therefore only ever say three
                // things: "Not delivered" for STATUS_FAILED, "Delivered <time>" once dateSent filled
                // in, or "Sending…". It could not name a reason, could not distinguish an ambiguous
                // result from a pending one, and never mentioned the carrier's own report — so the
                // user could see that something failed but never WHY.
                AnimatedVisibility(visible = showDetails && !incoming) {
                    val presentation = statusPresentationFor(sms)
                    val detail = buildString {
                        append(presentation.label.ifBlank { "Sent" })
                        append(" · ")
                        append(formatFullTimestamp(sms.date))
                        presentation.detail?.let { append(" · ").append(it) }
                        if (presentation.duplicateRisk) {
                            append(" · Retrying may send it twice")
                        }
                    }
                    Text(
                        text = detail,
                        fontSize = 11.sp,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                }
            }
        }
}

/**
 * The full presentation for one outgoing message, from the app-owned state where it exists.
 *
 * Falls back to a provider-status-only presentation for historical rows that have no app-owned
 * evidence, so an old message keeps rendering exactly as it did before the state model existed.
 */
private fun statusPresentationFor(sms: com.autonomousone.messages.model.Sms):
    com.autonomousone.messages.sms.SmsStatusPresentation {
    val state = com.autonomousone.messages.sms.SmsUiState.from(sms.uiState)
    if (state != null) {
        return com.autonomousone.messages.sms.SmsStatusPresentation(
            state = state,
            label = when (state) {
                com.autonomousone.messages.sms.SmsUiState.SENDING -> "Sending…"
                com.autonomousone.messages.sms.SmsUiState.SENT -> "Sent"
                com.autonomousone.messages.sms.SmsUiState.DELIVERED -> "Delivered"
                com.autonomousone.messages.sms.SmsUiState.NOT_SENT -> "Not sent"
                com.autonomousone.messages.sms.SmsUiState.NOT_DELIVERED -> "Not delivered"
                com.autonomousone.messages.sms.SmsUiState.SEND_STATUS_UNKNOWN -> "Send status unknown"
                com.autonomousone.messages.sms.SmsUiState.DELIVERY_UNKNOWN -> "Delivery unknown"
            },
            detail = when (state) {
                // The one place the user is warned that a retry could duplicate the message. A blind
                // resend of an ambiguous send is the failure this wording exists to prevent.
                com.autonomousone.messages.sms.SmsUiState.SEND_STATUS_UNKNOWN ->
                    com.autonomousone.messages.sms.SmsStatusPresentationMapper.AMBIGUOUS_DETAIL
                // A missing delivery report is NOT a failure, so this says exactly that and no more.
                com.autonomousone.messages.sms.SmsUiState.DELIVERY_UNKNOWN ->
                    "No conclusive delivery report was received"
                else -> null
            },
            canRetry = state == com.autonomousone.messages.sms.SmsUiState.NOT_SENT ||
                state == com.autonomousone.messages.sms.SmsUiState.NOT_DELIVERED ||
                state == com.autonomousone.messages.sms.SmsUiState.SEND_STATUS_UNKNOWN,
            duplicateRisk = state == com.autonomousone.messages.sms.SmsUiState.SEND_STATUS_UNKNOWN
        )
    }
    // Historical row: no app-owned state, so the provider field is the only evidence there is.
    return com.autonomousone.messages.sms.SmsStatusPresentation(
        state = com.autonomousone.messages.sms.SmsUiState.SENT,
        label = if (sms.status == Telephony.Sms.STATUS_FAILED) "Not delivered" else "Sent",
        detail = if (sms.dateSent > 0) {
            "Delivered " + formatFullTimestamp(sms.dateSent)
        } else {
            null
        },
        canRetry = false,
        duplicateRisk = false
    )
}

private fun statusVisualFor(status: Int): StatusVisual = when (status) {
    Telephony.Sms.STATUS_FAILED -> StatusVisual(Icons.Default.Error, "Failed")
    Telephony.Sms.STATUS_COMPLETE -> StatusVisual(Icons.Default.DoneAll, "Delivered")
    Telephony.Sms.STATUS_PENDING -> StatusVisual(Icons.Default.Schedule, "Sending")
    else -> StatusVisual(Icons.Default.Check, "Sent")
}

/**
 * The tick for one outgoing message, from the app-owned state where it exists.
 *
 * ## Why the provider status is only a fallback
 *
 * `Telephony.Sms.STATUS_*` is a delivery field with four values and no room for the distinctions that
 * matter: it cannot say "the result is genuinely ambiguous" (distinct from "still waiting"), and it
 * cannot say "the carrier reported a delivery failure" (distinct from "the phone never sent it").
 * Before this, both collapsed into a success tick — a message the network refused rendered identically
 * to one that was delivered.
 *
 * `SMS status unknown` deliberately uses a warning glyph rather than a tick, because a tick asserts
 * the message left the phone and an ambiguous result does not prove that.
 *
 * The fallback keeps every historical row — which has no app-owned state at all — rendering exactly as
 * it did before this change.
 */
private fun statusVisualForState(uiState: String?, providerStatus: Int): StatusVisual {
    val state = com.autonomousone.messages.sms.SmsUiState.from(uiState)
    return when (state) {
        com.autonomousone.messages.sms.SmsUiState.SENDING ->
            StatusVisual(Icons.Default.Schedule, "Sending")
        com.autonomousone.messages.sms.SmsUiState.SENT ->
            StatusVisual(Icons.Default.Check, "Sent")
        com.autonomousone.messages.sms.SmsUiState.DELIVERED ->
            StatusVisual(Icons.Default.DoneAll, "Delivered")
        com.autonomousone.messages.sms.SmsUiState.NOT_SENT ->
            StatusVisual(Icons.Default.Error, "Not sent", isFailure = true)
        com.autonomousone.messages.sms.SmsUiState.NOT_DELIVERED ->
            StatusVisual(Icons.Default.Error, "Not delivered", isFailure = true)
        com.autonomousone.messages.sms.SmsUiState.SEND_STATUS_UNKNOWN ->
            StatusVisual(Icons.Default.Warning, "Send status unknown", isFailure = true)
        com.autonomousone.messages.sms.SmsUiState.DELIVERY_UNKNOWN ->
            StatusVisual(Icons.Default.Schedule, "Delivery unknown")
        // No app-owned state (historical or inbound): the provider status is all there is.
        null -> statusVisualFor(providerStatus)
    }
}
