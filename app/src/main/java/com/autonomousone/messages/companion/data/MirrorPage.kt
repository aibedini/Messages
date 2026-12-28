package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.repository.PhoneIdentity
import com.autonomousone.messages.sync.SenderIdentity
import com.autonomousone.messages.sync.SenderKind
import org.json.JSONObject

/** One event of a page. [payload] is null when its key is not available yet. */
data class MirrorEvent(val event: SyncEvent, val payload: JSONObject?)

/** The row access [MirrorPage] needs; [PhoneMirrorDao] implements it. */
interface MirrorRows {
    suspend fun message(messageId: String): MirrorMessage?
    suspend fun putMessage(row: MirrorMessage)
    suspend fun newestMessage(conversationId: String): MirrorMessage?
    suspend fun countUnread(conversationId: String, after: Long): Int
    suspend fun lockedMessageEvents(limit: Int): List<String>
    suspend fun conversation(conversationId: String): MirrorConversation?
    suspend fun allConversations(): List<MirrorConversation>
    suspend fun putConversation(row: MirrorConversation)
    suspend fun contactName(normalizedPhone: String): String?
    suspend fun putContact(row: MirrorContact)
    suspend fun deleteContact(normalizedPhone: String)
    suspend fun clearContacts()
    suspend fun meta(key: String): String?
    suspend fun lockedMeta(limit: Int): List<String>
    suspend fun putMeta(row: MirrorMeta)
    suspend fun deleteMeta(key: String)
}

/** Applies one decoded page. The caller provides the transaction. */
object MirrorPage {
    internal const val LOCKED_PREFIX = "locked:"

    /** @return the incoming unread messages that became readable for the first time. */
    suspend fun apply(rows: MirrorRows, events: List<MirrorEvent>, meta: Map<String, String>): List<MirrorMessage> {
        val arrived = mutableListOf<MirrorMessage>()
        var contactsChanged = false
        for ((event, payload) in events) {
            val type = event.type
            if (type in MirrorProjector.MESSAGE_TYPES) {
                if (!event.aggregateId.isNullOrEmpty()) message(rows, event, payload)?.let(arrived::add)
                continue
            }
            val contacts = type in MirrorProjector.CONTACT_TYPES
            if (!contacts && type != "THREAD_READ" && type !in MirrorProjector.CONVERSATION_TYPES) continue
            // Contact chunks are all needed; for a conversation only the newest of each type is.
            val key = LOCKED_PREFIX + type + ":" + if (contacts) event.eventId else event.aggregateId.orEmpty()
            if (payload == null) {
                rows.putMeta(MirrorMeta(key, MirrorJson.encode(event)))
                continue
            }
            rows.meta(key)?.let { stored ->
                val waiting = MirrorJson.decode(stored)
                if (waiting.sequence <= event.sequence) rows.deleteMeta(key)
            }
            when {
                contacts -> {
                    contacts(rows, payload)
                    contactsChanged = true
                }
                type == "THREAD_READ" -> threadRead(rows, event, payload)
                else -> MirrorProjector.applyConversation(
                    event, payload, rows.conversation(event.aggregateId.orEmpty()),
                )?.let { save(rows, it) }
            }
        }
        if (contactsChanged) rows.allConversations().forEach { save(rows, it, onlyIfRetitled = true) }
        meta.forEach { (key, value) -> rows.putMeta(MirrorMeta(key, value)) }
        return arrived
    }

    /** Events still waiting for a key, for a retry after new keys arrive. */
    suspend fun lockedEvents(rows: MirrorRows, limit: Int): List<SyncEvent> =
        (rows.lockedMessageEvents(limit) + rows.lockedMeta(limit)).map(MirrorJson::decode)
            .sortedBy { it.sequence }

    private suspend fun message(rows: MirrorRows, event: SyncEvent, payload: JSONObject?): MirrorMessage? {
        val id = (payload?.opt("messageId") as? String)?.takeIf { it.isNotBlank() }
            ?: event.messageId ?: event.eventId
        val before = rows.message(id)
        val after = (
            if (payload == null) MirrorProjector.lock(event, before)
            else MirrorProjector.apply(event, payload, before)
            ) ?: return null
        rows.putMessage(after)
        val conversation = rows.conversation(after.conversationId)
        val updated = MirrorProjector.afterMessage(
            event, conversation, before, after, rows.newestMessage(after.conversationId),
        )
        save(rows, updated)
        val first = before == null || before.direction.isEmpty()
        return after.takeIf {
            first && it.direction == "in" && !it.read && !it.tombstone && it.dateMs > updated.readAtMs
        }
    }

    private suspend fun threadRead(rows: MirrorRows, event: SyncEvent, payload: JSONObject) {
        val id = event.aggregateId?.takeIf { it.isNotEmpty() } ?: return
        val current = rows.conversation(id) ?: MirrorConversation(id)
        val readAt = MirrorProjector.readAt(event, payload)
        if (readAt <= current.readAtMs) return
        // A newer summary from the phone already reflects this read.
        val unread = if (MirrorProjector.coveredByMetadata(event, current)) current.unreadCount
        else rows.countUnread(id, readAt)
        save(rows, current.copy(readAtMs = readAt, unreadCount = unread))
    }

    private suspend fun contacts(rows: MirrorRows, payload: JSONObject) {
        if (payload.optBoolean("replaceAll") && payload.optInt("chunkIndex", -1) == 0) rows.clearContacts()
        val upserts = payload.optJSONArray("contacts")
        for (i in 0 until (upserts?.length() ?: 0)) {
            val contact = upserts!!.optJSONObject(i) ?: continue
            val phone = contact.opt("normalizedPhone") as? String ?: continue
            val name = contact.opt("displayName") as? String ?: continue
            rows.putContact(MirrorContact(phone, name))
        }
        val deleted = payload.optJSONArray("deleted")
        for (i in 0 until (deleted?.length() ?: 0)) {
            (deleted!!.opt(i) as? String)?.let { rows.deleteContact(it) }
        }
    }

    private suspend fun save(rows: MirrorRows, row: MirrorConversation, onlyIfRetitled: Boolean = false) {
        var book: String? = null
        if (SenderIdentity.classify(row.address, null) == SenderKind.PHONE) {
            for (key in PhoneIdentity.lookupKeys(row.address)) {
                book = rows.contactName(key)
                if (book != null) break
            }
        }
        val title = MirrorProjector.title(row.address, row.contactName, book)
        if (!onlyIfRetitled || title != row.title) rows.putConversation(row.copy(title = title))
    }
}
