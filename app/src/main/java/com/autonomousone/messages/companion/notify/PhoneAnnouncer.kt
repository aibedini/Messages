package com.autonomousone.messages.companion.notify

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.data.MirrorConversation
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.data.MirrorSyncStore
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
 * Each message is announced at most once: its id is recorded in the mirror before the notification
 * is posted. All of it runs inside the barrier, so nothing is posted after an unlink wiped.
 */
class PhoneAnnouncer(
    private val barrier: CompanionBarrier,
    private val store: MirrorSyncStore,
    private val conversation: suspend (String) -> MirrorConversation?,
    private val surface: PhoneNotificationSurface,
    private val openConversation: () -> String?,
    private val deviceId: () -> String?,
) {
    suspend fun announce(arrivals: List<MirrorMessage>) {
        val device = deviceId() ?: return
        barrier.commit(device) {
            val record = announced()
            val known = record.toHashSet()
            val fresh = arrivals.filter { it.messageId !in known }
            if (fresh.isEmpty()) return@commit
            val live = unread(record + fresh.map { it.messageId })
            // What was read or deleted no longer needs remembering.
            val keep = live.takeLast(MAX_RECORD).map { it.messageId }
            store.putMeta(MirrorMeta(ANNOUNCED, JSONArray(keep).toString()))
            for (id in fresh.map { it.conversationId }.distinct()) {
                if (id == openConversation()) continue
                val rows = live.filter { it.conversationId == id }
                if (rows.isEmpty()) continue
                surface.post(notice(id, rows, alert = true))
                // Opened while it was being posted.
                if (id == openConversation()) surface.cancel(id)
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
                val rows = live.filter { it.conversationId == id }
                when {
                    rows.isEmpty() || id == openConversation() -> surface.cancel(id)
                    rows.takeLast(MAX_LINES).map { it.messageId } != ids -> surface.post(notice(id, rows, alert = false))
                }
            }
        }
    }

    private suspend fun announced(): List<String> {
        val array = store.meta(ANNOUNCED)?.let(::JSONArray) ?: return emptyList()
        return (0 until array.length()).map(array::getString)
    }

    /** Oldest first. */
    private suspend fun unread(ids: List<String>): List<MirrorMessage> =
        store.stillUnread(ids.distinct()).sortedBy { it.dateMs }

    private suspend fun notice(id: String, rows: List<MirrorMessage>, alert: Boolean): PhoneNotice {
        val row = conversation(id)
        return PhoneNotice(
            conversationId = id,
            title = row?.title?.ifBlank { row.address }.orEmpty(),
            lines = rows.takeLast(MAX_LINES).map { NoticeLine(it.messageId, it.body, it.dateMs) },
            alert = alert,
        )
    }

    companion object {
        private const val ANNOUNCED = "notify.announced"
        private const val MAX_RECORD = 500
        private const val MAX_LINES = 6
    }
}
