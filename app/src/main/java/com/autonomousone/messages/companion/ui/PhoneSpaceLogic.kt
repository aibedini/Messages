package com.autonomousone.messages.companion.ui

import com.autonomousone.messages.navigation.AppLaunchTarget
import com.autonomousone.messages.repository.ContactRepository
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorOutbox
import com.autonomousone.messages.companion.send.CanRetry
import com.autonomousone.messages.companion.send.Freshness
import com.autonomousone.messages.companion.send.LineChoice
import com.autonomousone.messages.companion.send.LineRouting
import com.autonomousone.messages.companion.send.OutboxState
import com.autonomousone.messages.companion.send.PhoneLine
import com.autonomousone.messages.companion.send.PhoneLinesState
import com.autonomousone.messages.companion.send.Presence
import com.autonomousone.messages.companion.send.SendMatch
import com.autonomousone.messages.companion.send.SendRejection
import com.autonomousone.messages.companion.send.SendStatus
import com.autonomousone.messages.companion.sync.SyncError
import com.autonomousone.messages.companion.sync.SyncUiState
import com.autonomousone.messages.sync.SenderIdentity
import com.autonomousone.messages.sync.SenderKind
import java.util.Calendar

/** The two spaces of a linked tablet. Nothing of one is ever listed in the other. */
enum class Space {
    TABLET, PHONE;

    companion object {
        /** A freshly linked tablet opens on the phone: that is what it was linked for. */
        fun remembered(name: String?): Space = entries.firstOrNull { it.name == name } ?: PHONE
    }
}

/** A device without SMS has no space of its own to switch to. */
fun showsSpaceTabs(linked: Boolean, smsCapable: Boolean): Boolean = linked && smsCapable

// ── banner ──────────────────────────────────────────────────────────────

sealed interface PhoneBanner {
    data object UpdateRequired : PhoneBanner
    /** The mirror or its keys cannot be used; only linking again helps. */
    data object LinkAgain : PhoneBanner
    data object KeysDegraded : PhoneBanner
    data class TabletOffline(val phoneSeenAt: Long?, val updatedAt: Long?) : PhoneBanner
    data object ServerTrouble : PhoneBanner
    data class PhoneOffline(val seenAt: Long?) : PhoneBanner
    data object PhoneNeverSeen : PhoneBanner
}

fun bannerOf(sync: SyncUiState, lines: PhoneLinesState): PhoneBanner? = when (sync.error) {
    SyncError.UPDATE_REQUIRED -> PhoneBanner.UpdateRequired
    SyncError.STORAGE, SyncError.KEYS -> PhoneBanner.LinkAgain
    SyncError.NETWORK -> PhoneBanner.TabletOffline(lines.lastSeenAt, sync.lastSyncedAt)
    SyncError.SERVER, SyncError.INVALID_RESPONSE -> PhoneBanner.ServerTrouble
    null -> when (lines.presence) {
        Presence.OFFLINE -> PhoneBanner.PhoneOffline(lines.lastSeenAt)
        Presence.NEVER_SEEN -> PhoneBanner.PhoneNeverSeen
        // Below the states that explain more: the phone being away is the likelier reason.
        else -> PhoneBanner.KeysDegraded.takeIf { sync.keysDegraded }
    }
}

// ── list ────────────────────────────────────────────────────────────────

/** [locked]: nothing readable is known about the last message. */
data class PhoneRowUi(
    val conversationId: String,
    val title: String,
    val preview: String,
    val locked: Boolean,
    val time: Long,
    val unread: Boolean,
)

fun phoneRows(conversations: List<MirrorConversation>, lockedHeads: Set<String>): List<PhoneRowUi> =
    conversations.map {
        PhoneRowUi(
            conversationId = it.conversationId,
            title = it.title.ifBlank { it.address },
            preview = it.preview,
            locked = it.preview.isBlank() || it.conversationId in lockedHeads,
            time = it.lastAt,
            unread = it.unreadCount > 0,
        )
    }

// ── thread ──────────────────────────────────────────────────────────────

fun isReplyableAddress(address: String): Boolean {
    val kind = SenderIdentity.classify(address, null)
    return kind == SenderKind.PHONE || kind == SenderKind.SHORT_CODE
}

/** What is written under an outgoing bubble. */
enum class StatusNote {
    WAITING_CONNECTION, WAITING_PHONE, PHONE_SENDING, SENT, DELIVERED,
    NOT_SENT, NOT_SENT_SIM, EXPIRED, MAYBE_SENT,
}

sealed interface ThreadItem {
    val key: String

    data class Day(override val key: String, val time: Long) : ThreadItem
    /** A run of messages this tablet cannot read. */
    data class Locked(override val key: String, val count: Int) : ThreadItem

    /**
     * @param rowId the outbox row behind the bubble, for [canRetry] and [canDelete].
     * @param note null when the tick says enough.
     */
    data class Bubble(
        override val key: String,
        val body: String,
        val time: Long,
        val outgoing: Boolean,
        val note: StatusNote? = null,
        val tick: StatusNote? = note,
        val rowId: String? = null,
        val canRetry: CanRetry = CanRetry.NO,
        val canDelete: Boolean = false,
    ) : ThreadItem
}

/**
 * The thread as drawn, newest first (the list is laid out from the bottom).
 *
 * @param messages oldest first, as the mirror returns them.
 */
fun threadItems(messages: List<MirrorMessage>, outbox: List<MirrorOutbox>): List<ThreadItem> {
    val matched = SendMatch.match(outbox, messages)
    val hidden = HashSet<String>()
    val entries = ArrayList<Pair<Long, ThreadItem>>(messages.size + outbox.size)
    val rows = outbox.map { row ->
        val exact = SendMatch.exact(row, messages)
        val shown = matched[row.clientMessageId]
        // A guessed message that failed is evidence of its own, so it stays beside the row.
        val stands = shown != null && !(exact == null && shown.status == SendStatus.FAILED_STATUS)
        if (stands) hidden += shown!!.messageId
        val at = if (stands) shown!!.dateMs else row.createdAt
        at to rowBubble(row, exact, at)
    }
    messages.filter { it.messageId !in hidden }.forEach { entries += it.dateMs to messageItem(it) }
    entries += rows
    entries.sortBy { it.first }

    val items = ArrayList<ThreadItem>(entries.size + 8)
    var day: Long? = null
    for ((at, item) in entries) {
        val itemDay = dayOf(at)
        if (itemDay != day) {
            items += ThreadItem.Day("day:$itemDay", at)
            day = itemDay
        }
        val previous = items.lastOrNull()
        if (item is ThreadItem.Locked && previous is ThreadItem.Locked) {
            // Keyed by the newest of the run, which loading older messages does not change.
            items[items.lastIndex] = item.copy(count = previous.count + 1)
        } else {
            items += item
        }
    }
    items.reverse()
    return items
}

private fun dayOf(time: Long): Long = Calendar.getInstance().run {
    timeInMillis = time
    get(Calendar.YEAR) * 1000L + get(Calendar.DAY_OF_YEAR)
}

private fun messageItem(message: MirrorMessage): ThreadItem {
    if (message.direction.isEmpty()) return ThreadItem.Locked("locked:${message.messageId}", 1)
    val outgoing = message.direction == "out"
    val status = if (outgoing) SendStatus.of(null, message).status else null
    val note = when (status) {
        SendStatus.FAILED -> StatusNote.NOT_SENT
        SendStatus.PHONE_SENDING -> StatusNote.PHONE_SENDING
        else -> null
    }
    val tick = note ?: if (status == SendStatus.DELIVERED) StatusNote.DELIVERED else StatusNote.SENT
    return ThreadItem.Bubble(
        key = "m:${message.messageId}", body = message.body, time = message.dateMs, outgoing = outgoing,
        note = note, tick = tick.takeIf { outgoing },
    )
}

/** [exact]: only an id match may speak for the row. */
private fun rowBubble(row: MirrorOutbox, exact: MirrorMessage?, at: Long): ThreadItem.Bubble {
    val view = SendStatus.of(row, exact)
    val note = when (view.status) {
        SendStatus.WAITING_CONNECTION -> StatusNote.WAITING_CONNECTION
        SendStatus.WAITING_PHONE -> StatusNote.WAITING_PHONE
        SendStatus.PHONE_SENDING -> StatusNote.PHONE_SENDING
        SendStatus.SENT -> StatusNote.SENT
        SendStatus.DELIVERED -> StatusNote.DELIVERED
        SendStatus.FAILED -> when {
            view.canRetry == CanRetry.AFTER_CONFIRMATION || row.state == OutboxState.UNCONFIRMED ->
                StatusNote.MAYBE_SENT
            view.errorCode == "SIM_NOT_AVAILABLE" -> StatusNote.NOT_SENT_SIM
            view.errorCode == "EXPIRED" -> StatusNote.EXPIRED
            else -> StatusNote.NOT_SENT
        }
    }
    return ThreadItem.Bubble(
        key = "o:${row.clientMessageId}", body = row.body, time = at, outgoing = true, note = note,
        rowId = row.clientMessageId, canRetry = view.canRetry,
        canDelete = row.state == OutboxState.QUEUED || row.state !in OutboxState.PENDING &&
            view.status == SendStatus.FAILED,
    )
}

// ── lines ───────────────────────────────────────────────────────────────

/** Whether this tablet can send a reply itself. */
enum class TabletSms { READY, NO_SMS, NOT_ALLOWED }

sealed interface LineTarget {
    /** [line] only when it is certain which SIM the phone will use. */
    data class PhoneDefault(val line: PhoneLine?) : LineTarget
    /** [line] null: the named SIM is not among the phone's lines. */
    data class PhoneSim(val simRef: String, val line: PhoneLine?, val gone: Boolean = false) : LineTarget
    data object Tablet : LineTarget
}

enum class LineDisabled { PINNED_OTHER, UNAVAILABLE, TABLET_NO_SMS, TABLET_NOT_ALLOWED }

data class LineOption(val target: LineTarget, val disabled: LineDisabled? = null)

fun lineOptions(
    lines: PhoneLinesState,
    pinnedSimRef: String?,
    tablet: TabletSms,
    pickedSimRef: String? = null,
): List<LineOption> {
    val pinned = pinnedSimRef?.takeIf { it.isNotBlank() }
    val fresh = lines.freshness == Freshness.FRESH
    val options = ArrayList<LineOption>()
    // A pinned conversation has no "default": the phone uses the pinned SIM.
    // A line is named only when it can be named to the phone too: what is shown is what is sent.
    if (pinned == null) {
        val single = lines.lines.singleOrNull()?.takeIf { fresh && it.simRef != null }
        options += LineOption(LineTarget.PhoneDefault(single))
    }
    for (line in lines.lines) {
        val ref = line.simRef ?: continue
        val disabled = LineDisabled.PINNED_OTHER.takeIf { pinned != null && ref != pinned }
        options += LineOption(LineTarget.PhoneSim(ref, line), disabled)
    }
    val named = pinned ?: pickedSimRef
    if (named != null && lines.lines.none { it.simRef == named }) {
        val gone = LineRouting.knownInactive(lines, named)
        options += LineOption(LineTarget.PhoneSim(named, null, gone), LineDisabled.UNAVAILABLE.takeIf { gone })
    }
    options += LineOption(
        LineTarget.Tablet,
        when (tablet) {
            TabletSms.READY -> null
            TabletSms.NO_SMS -> LineDisabled.TABLET_NO_SMS
            TabletSms.NOT_ALLOWED -> LineDisabled.TABLET_NOT_ALLOWED
        },
    )
    return options
}

/** The pinned SIM, else the picked one, else the phone's default. A named SIM is never swapped. */
fun selectedLine(options: List<LineOption>, pinnedSimRef: String?, pickedSimRef: String?): LineTarget {
    val ref = pinnedSimRef?.takeIf { it.isNotBlank() } ?: pickedSimRef
        ?: return options.map { it.target }.filterIsInstance<LineTarget.PhoneDefault>().firstOrNull()
            ?: LineTarget.PhoneDefault(null)
    return options.map { it.target }.filterIsInstance<LineTarget.PhoneSim>().firstOrNull { it.simRef == ref }
        ?: LineTarget.PhoneSim(ref, null)
}

/** The argument of `PhoneLineSender.send` for a phone line; the tablet's line is not sent there. */
fun LineTarget.choice(): LineChoice {
    val named = when (this) {
        is LineTarget.PhoneSim -> simRef
        is LineTarget.PhoneDefault -> line?.simRef
        LineTarget.Tablet -> null
    }
    return named?.let { LineChoice.Sim(it) } ?: LineChoice.Default
}

/** Why the phone line cannot send right now, by the rules the sender applies. */
fun phoneBlock(
    conversation: MirrorConversation,
    canSend: Boolean,
    lines: PhoneLinesState,
    target: LineTarget,
): SendRejection? {
    if (conversation.address.isBlank()) return SendRejection.NO_RECIPIENT
    if (!isReplyableAddress(conversation.address)) return SendRejection.NOT_REPLYABLE
    if (!canSend) return SendRejection.SEND_NOT_ALLOWED
    val route = LineRouting.route(lines, conversation.preferredSimRef, target.choice())
    if (route is LineRouting.Route.Blocked) return route.reason
    if ((conversation.androidThreadId ?: 0) <= 0) return SendRejection.THREAD_UNAVAILABLE
    return SendRejection.PHONE_NEVER_SEEN.takeIf { lines.presence == Presence.NEVER_SEEN }
}

/** "SIM 1" as a name for the first slot, however it is spaced. */
fun isSlotName(name: String, slotIndex: Int): Boolean =
    name.replace(" ", "").equals("SIM${slotIndex + 1}", ignoreCase = true)

// ── hand-off ────────────────────────────────────────────────────────────

/** A country code or the leading 0 of a national number may differ; the number itself may not. */
fun samePerson(requested: String, stored: String): Boolean {
    if (ContactRepository.sameConversation(requested, stored)) return true
    val a = ContactRepository.normalizePhone(requested)
    val b = ContactRepository.normalizePhone(stored)
    return a.length >= NATIONAL_DIGITS && b.length >= NATIONAL_DIGITS &&
        a.takeLast(NATIONAL_DIGITS) == b.takeLast(NATIONAL_DIGITS)
}

private const val NATIONAL_DIGITS = 10

/** A number keeps its own left to right order inside right-to-left text; a name stays as it is. */
fun isolateNumber(text: String): String =
    if (text.any { it.isDigit() } && text.all { it.isDigit() || it in " +-()*#" }) "\u2066$text\u2069" else text

/** The space a tapped notification or another app's request belongs to, when it names one. */
fun spaceFor(target: AppLaunchTarget, linked: Boolean): Space? = when {
    !linked -> null
    target is AppLaunchTarget.Conversation -> Space.TABLET
    target is AppLaunchTarget.PhoneConversation -> Space.PHONE
    else -> null
}

/** The tablet thread's draft after a hand-off: what was already typed there stays. */
fun handoffDraft(existing: String, handed: String): String = when {
    handed.isBlank() || existing.trim() == handed.trim() -> existing.ifBlank { handed }
    existing.isBlank() -> handed
    else -> existing + "\n" + handed
}
