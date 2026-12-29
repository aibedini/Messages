package com.autonomousone.messages.companion.notify

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.data.MirrorSyncStore
import com.autonomousone.messages.data.MessageCategory
import com.autonomousone.messages.messaging.KnownContactLookup
import com.autonomousone.messages.messaging.MessageClassifier
import com.autonomousone.messages.messaging.SpamPolicy
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray

data class NoticeLine(val messageId: String, val body: String, val dateMs: Long)

/** The notification of one phone conversation. [alert] is false for a quiet update. */
data class PhoneNotice(
    val conversationId: String,
    /** Name or address; empty when the mirror knows neither. */
    val title: String,
    /** Unread messages, oldest first. */
    val lines: List<NoticeLine>,
    val alert: Boolean,
)

/** The system's notifications; they outlive the process. */
interface PhoneNotificationSurface {
    /** The message ids shown now, per conversation. */
    fun shown(): Map<String, List<String>>
    fun post(notice: PhoneNotice)
    fun cancel(conversationId: String)
}

/** Whether a tap from outside the app may open [conversation]: the activity that takes it is exported. */
fun phoneTargetAllowed(linked: Boolean, conversation: MirrorConversation?): Boolean =
    linked && conversation != null && !conversation.tombstone

/**
 * Keeps one notification per conversation, built from the mirror.
 *
 * Every notice is built before any is posted, and each is posted and then recorded in the mirror
 * without a chance to be cancelled between, so a message is neither lost nor, with what is still
 * shown, announced again. All of it runs inside the barrier, so nothing is posted after an unlink
 * wiped. What the app's classifier calls spam is not notified, as for SMS.
 */
class PhoneAnnouncer(
    private val barrier: CompanionBarrier,
    private val store: MirrorSyncStore,
    private val conversation: suspend (String) -> MirrorConversation?,
    private val surface: PhoneNotificationSurface,
    private val openConversation: () -> String?,
    private val deviceId: () -> String?,
    private val spamPolicy: () -> SpamPolicy = { SpamPolicy() },
) {
    suspend fun announce(arrivals: List<MirrorMessage>) {
        val device = deviceId() ?: return
        barrier.commit(device) {
            val record = announced()
            val known = record.toHashSet()
            val shown = surface.shown()
            // Posted by a run that ended before it could record it: the notification says so.
            val covered = arrivals.groupBy { it.conversationId }
                .filter { (id, rows) -> rows.maxBy { it.dateMs }.messageId in shown[id].orEmpty() }
                .keys
            val fresh = arrivals.filter { it.messageId !in known && it.conversationId !in covered }
            val live = unread(record + arrivals.map { it.messageId })
            val open = openConversation()
            val notices = fresh.groupBy { it.conversationId }.filterKeys { it != open }.mapNotNull { (id, rows) ->
                val row = conversation(id)
                val visible = live.filter { it.conversationId == id && !isSpam(it, row) }
                val ids = rows.mapTo(HashSet()) { it.messageId }
                if (visible.none { it.messageId in ids }) null else notice(id, row, visible, alert = true) to ids
            }
            val posting = notices.flatMapTo(HashSet()) { it.second }
            // What was read or deleted no longer needs remembering.
            val done = live.map { it.messageId }.filterTo(mutableListOf()) { it !in posting }
            record(done)
            for ((notice, ids) in notices) {
                withContext(NonCancellable) {
                    // Its thread may have been opened since the notices were built.
                    if (notice.conversationId != openConversation()) surface.post(notice)
                    done += ids
                    record(done)
                }
                // Opened while it was being posted.
                if (notice.conversationId == openConversation()) surface.cancel(notice.conversationId)
            }
        }
    }

    /** Cancels what is read, deleted or open now, and quietly redraws what lost a message. */
    suspend fun reconcile() {
        val device = deviceId() ?: return
        val shown = surface.shown()
        if (shown.isEmpty()) return
        barrier.commit(device) {
            val live = unread(announced() + shown.values.flatten())
            for ((id, ids) in shown) {
                val row = conversation(id)
                val rows = live.filter { it.conversationId == id && !isSpam(it, row) }
                when {
                    rows.isEmpty() || id == openConversation() -> surface.cancel(id)
                    rows.takeLast(MAX_LINES).map { it.messageId } != ids ->
                        surface.post(notice(id, row, rows, alert = false))
                }
            }
        }
    }

    private suspend fun announced(): List<String> {
        val array = store.meta(ANNOUNCED)?.let(::JSONArray) ?: return emptyList()
        return (0 until array.length()).map(array::getString)
    }

    private suspend fun record(ids: List<String>) =
        store.putMeta(MirrorMeta(ANNOUNCED, JSONArray(ids.takeLast(MAX_RECORD)).toString()))

    /** Oldest first. */
    private suspend fun unread(ids: List<String>): List<MirrorMessage> =
        store.stillUnread(ids.distinct()).sortedBy { it.dateMs }

    /** The phone's contact name stands for the contact book: someone in it is never spam. */
    private fun isSpam(message: MirrorMessage, row: MirrorConversation?): Boolean {
        val sender = row?.address?.takeIf { it.isNotBlank() } ?: message.address
        val named = !message.contactName.isNullOrBlank() ||
            (row != null && row.title.isNotBlank() && row.title != row.address)
        return MessageClassifier(knownContacts = KnownContactLookup { named })
            .classify(sender = sender, body = message.body, type = 1, spamPolicy = spamPolicy())
            .category == MessageCategory.SPAM
    }

    private fun notice(id: String, row: MirrorConversation?, rows: List<MirrorMessage>, alert: Boolean) =
        PhoneNotice(
            conversationId = id,
            title = row?.title?.ifBlank { row.address }.orEmpty(),
            lines = rows.takeLast(MAX_LINES).map { NoticeLine(it.messageId, it.body, it.dateMs) },
            alert = alert,
        )

    companion object {
        private const val ANNOUNCED = "notify.announced"
        private const val MAX_RECORD = 500
        private const val MAX_LINES = 6
    }
}
