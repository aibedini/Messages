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
    suspend fun lockedMessages(after: String, limit: Int): List<MirrorMessage>
    suspend fun conversation(conversationId: String): MirrorConversation?
    suspend fun allConversations(): List<MirrorConversation>
    suspend fun putConversation(row: MirrorConversation)
    suspend fun contactName(normalizedPhone: String): String?
    suspend fun allContacts(): List<MirrorContact>
    suspend fun putContact(row: MirrorContact)
    suspend fun deleteContact(normalizedPhone: String)
    suspend fun clearContacts()
    suspend fun meta(key: String): String?
    suspend fun lockedMeta(after: String, limit: Int): List<MirrorMeta>
    suspend fun putMeta(row: MirrorMeta)
    suspend fun deleteMeta(key: String)
}

/** Events that still wait for a key; [next] continues the walk and is null at the end. */
data class LockedPage(val events: List<SyncEvent>, val next: String?)

/** Applies one decoded page. The caller provides the transaction. */
object MirrorPage {
    internal const val LOCKED_PREFIX = "locked:"

    /** Sequence of the newest full contacts snapshot: everything older than it is superseded. */
    internal const val CONTACTS_FLOOR = "contacts.floor"

    /** Sequence of the event that last named or removed one number. */
    internal const val CONTACT_PREFIX = "contact.seq:"

    /**
     * A conversation the phone deleted keeps its rows; nothing of it is reported.
     *
     * The sync engine must also hold the result back until its drain ends, since a later page can
     * still read or delete a message, and apply a link-time limit so that history does not notify.
     *
     * @return the incoming messages that became readable for the first time and are still live and
     * unread at the end of the page.
     */
    suspend fun apply(rows: MirrorRows, events: List<MirrorEvent>, meta: Map<String, String>): List<MirrorMessage> {
        val candidates = mutableListOf<String>()
        var contactsChanged = false
        for ((event, payload) in events) {
            val type = event.type
            if (type in MirrorProjector.MESSAGE_TYPES) {
                if (!event.aggregateId.isNullOrEmpty()) message(rows, event, payload)?.let(candidates::add)
                continue
            }
            val contacts = type in MirrorProjector.CONTACT_TYPES
            if (!contacts && type != "THREAD_READ" && type !in MirrorProjector.CONVERSATION_TYPES) continue
            // Every locked event is kept: what it says is unknown until it decrypts.
            val key = LOCKED_PREFIX + event.eventId
            if (payload == null) {
                rows.putMeta(MirrorMeta(key, MirrorJson.encode(event)))
                continue
            }
            rows.deleteMeta(key)
            when {
                contacts -> {
                    contacts(rows, event, payload)
                    contactsChanged = true
                }
                type == "THREAD_READ" -> threadRead(rows, event, payload)
                else -> MirrorProjector.applyConversation(
                    event, payload, rows.conversation(event.aggregateId.orEmpty()),
                )?.let { save(rows, it) }
            }
        }
        if (contactsChanged) retitle(rows)
        meta.forEach { (key, value) -> rows.putMeta(MirrorMeta(key, value)) }
        return candidates.mapNotNull { stillUnread(rows, it) }
    }

    /** Walks the events waiting for a key, so rows that stay locked never hide the ones behind them. */
    suspend fun lockedEvents(rows: MirrorRows, after: String?, limit: Int): LockedPage {
        val found = mutableListOf<String>()
        if (after == null || after.startsWith("m:")) {
            val messages = rows.lockedMessages(after?.removePrefix("m:").orEmpty(), limit)
            messages.mapNotNullTo(found) { it.rawEvent }
            if (messages.size == limit) return page(found, "m:" + messages.last().messageId)
        }
        val room = limit - found.size
        val metaAfter = if (after?.startsWith("k:") == true) after.removePrefix("k:") else LOCKED_PREFIX
        val stored = rows.lockedMeta(metaAfter, room)
        stored.mapTo(found) { it.value }
        return page(found, if (stored.size == room) "k:" + stored.last().key else null)
    }

    private fun page(found: List<String>, next: String?) =
        LockedPage(found.map(MirrorJson::decode).sortedBy { it.sequence }, next)

    /** @return the message id when the event made an incoming message readable for the first time. */
    private suspend fun message(rows: MirrorRows, event: SyncEvent, payload: JSONObject?): String? {
        val id = (payload?.opt("messageId") as? String)?.takeIf { it.isNotBlank() }
            ?: event.messageId ?: event.eventId
        val before = rows.message(id)
        val after = (
            if (payload == null) MirrorProjector.lock(event, before)
            else MirrorProjector.apply(event, payload, before)
            ) ?: return null
        rows.putMessage(after)
        val conversation = rows.conversation(after.conversationId)
        val newest = if (MirrorProjector.removesHead(conversation, before, after)) {
            rows.newestMessage(after.conversationId)
        } else null
        save(rows, MirrorProjector.afterMessage(event, conversation, before, after, newest))
        val first = before == null || before.direction.isEmpty()
        return id.takeIf { first && after.direction == "in" }
    }

    private suspend fun stillUnread(rows: MirrorRows, messageId: String): MirrorMessage? {
        val message = rows.message(messageId) ?: return null
        val conversation = rows.conversation(message.conversationId) ?: return null
        return message.takeIf {
            !it.tombstone && !it.read && !conversation.tombstone && it.dateMs > conversation.readAtMs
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

    /**
     * Ordered per number, so an event retried after its key arrived still makes its own renames and
     * deletions while nothing newer has spoken for those numbers.
     */
    private suspend fun contacts(rows: MirrorRows, event: SyncEvent, payload: JSONObject) {
        val floor = rows.meta(CONTACTS_FLOOR)?.toLongOrNull() ?: 0
        if (event.sequence < floor) return
        if (payload.optBoolean("replaceAll") && payload.optInt("chunkIndex", -1) == 0) {
            // Later chunks and changes may already be here; only what is older goes.
            for (contact in rows.allContacts()) {
                if (contactSequence(rows, contact.normalizedPhone) < event.sequence) {
                    rows.deleteContact(contact.normalizedPhone)
                }
            }
            rows.putMeta(MirrorMeta(CONTACTS_FLOOR, event.sequence.toString()))
        }
        val upserts = payload.optJSONArray("contacts")
        for (i in 0 until (upserts?.length() ?: 0)) {
            val contact = upserts!!.optJSONObject(i) ?: continue
            val phone = contact.opt("normalizedPhone") as? String ?: continue
            val name = contact.opt("displayName") as? String ?: continue
            if (claim(rows, phone, event)) rows.putContact(MirrorContact(phone, name))
        }
        val deleted = payload.optJSONArray("deleted")
        for (i in 0 until (deleted?.length() ?: 0)) {
            val phone = deleted!!.opt(i) as? String ?: continue
            if (claim(rows, phone, event)) rows.deleteContact(phone)
        }
    }

    private suspend fun contactSequence(rows: MirrorRows, phone: String): Long =
        rows.meta(CONTACT_PREFIX + phone)?.toLongOrNull() ?: 0

    /** True, and remembered, unless a newer event already spoke for [phone]. */
    private suspend fun claim(rows: MirrorRows, phone: String, event: SyncEvent): Boolean {
        if (event.sequence < contactSequence(rows, phone)) return false
        rows.putMeta(MirrorMeta(CONTACT_PREFIX + phone, event.sequence.toString()))
        return true
    }

    private suspend fun retitle(rows: MirrorRows) {
        val book = rows.allContacts().associate { it.normalizedPhone to it.displayName }
        for (row in rows.allConversations()) {
            val title = titleOf(row) { book[it] }
            if (title != row.title) rows.putConversation(row.copy(title = title))
        }
    }

    private suspend fun save(rows: MirrorRows, row: MirrorConversation) =
        rows.putConversation(row.copy(title = titleOf(row) { rows.contactName(it) }))

    private inline fun titleOf(row: MirrorConversation, contact: (String) -> String?): String {
        var book: String? = null
        if (SenderIdentity.classify(row.address, null) == SenderKind.PHONE) {
            for (key in PhoneIdentity.lookupKeys(row.address)) {
                book = contact(key)
                if (book != null) break
            }
        }
        return MirrorProjector.title(row.address, row.contactName, book)
    }
}
