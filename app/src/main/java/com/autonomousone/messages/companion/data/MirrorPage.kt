package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.repository.PhoneIdentity
import com.autonomousone.messages.sync.SenderIdentity
import com.autonomousone.messages.sync.SenderKind
import org.json.JSONArray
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

/** What the sync engine needs of the mirror; [PhoneMirrorDao] implements it. */
interface MirrorSyncStore {
    /**
     * Rows and [meta] (cursor) commit together. See [MirrorPage.write] for [notifyAfter].
     * [resetContacts] first forgets the phone book and its ordering, in the same transaction.
     */
    suspend fun applyPage(
        events: List<MirrorEvent>,
        meta: Map<String, String>,
        notifyAfter: Long?,
        resetContacts: Boolean = false,
    )

    /** The first page of a snapshot replaces the replica in one transaction. */
    suspend fun replaceWithSnapshot(events: List<MirrorEvent>, meta: Map<String, String>)

    /** Start with a null [after] and pass [LockedPage.next] until it is null. */
    suspend fun lockedEvents(after: String?, limit: Int): LockedPage

    /** Those of [messageIds] that are live, unread and in a live conversation now. */
    suspend fun stillUnread(messageIds: List<String>): List<MirrorMessage>

    suspend fun meta(key: String): String?
    suspend fun putMeta(row: MirrorMeta)
    suspend fun deleteMeta(key: String)
}

/** What sending through the phone needs of the mirror; [PhoneMirrorDao] implements it. */
interface OutboxStore {
    suspend fun conversation(conversationId: String): MirrorConversation?
    suspend fun putConversation(row: MirrorConversation)
    suspend fun outbox(clientMessageId: String): MirrorOutbox?
    /** Oldest first. */
    suspend fun allOutbox(): List<MirrorOutbox>
    suspend fun putOutbox(row: MirrorOutbox)
    suspend fun deleteOutbox(clientMessageId: String)
    suspend fun replaceOutbox(oldClientMessageId: String, row: MirrorOutbox)
    /** Every synced message that could be this row's send; [com.autonomousone.messages.companion.send.SendMatch] picks. */
    suspend fun sendCandidates(
        clientMessageId: String,
        commandId: String?,
        conversationId: String,
        body: String,
        since: Long,
    ): List<MirrorMessage>
    suspend fun meta(key: String): String?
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

    /** JSON array of the message ids the sync engine still has to consider for a notification. */
    internal const val ARRIVED = "sync.arrived"
    private const val MAX_ARRIVED = 500

    /**
     * [write], then which of its messages a user has not seen.
     *
     * @return the incoming messages that became readable for the first time and are still live and
     * unread at the end of the page. A conversation the phone deleted keeps its rows; nothing of it
     * is reported.
     */
    suspend fun apply(
        rows: MirrorRows,
        events: List<MirrorEvent>,
        meta: Map<String, String>,
        notifyAfter: Long? = null,
    ): List<MirrorMessage> = stillUnread(rows, write(rows, events, meta, notifyAfter))

    /**
     * With [notifyAfter], every message first made readable by an event after that sequence is also
     * recorded under [ARRIVED] in the same transaction, whether or not it is unread yet: a later
     * page can still read or delete it, or revive its conversation.
     *
     * @return the ids of the incoming messages that became readable for the first time.
     */
    suspend fun write(
        store: MirrorRows,
        events: List<MirrorEvent>,
        meta: Map<String, String>,
        notifyAfter: Long? = null,
        /** The phone book was just emptied, so every title is worked out again. */
        contactsReset: Boolean = false,
    ): List<String> {
        val rows = PageCache(store)
        val candidates = mutableListOf<String>()
        val arrived = mutableListOf<String>()
        var contactsChanged = contactsReset
        for ((event, payload) in events) {
            val type = event.type
            if (type in MirrorProjector.MESSAGE_TYPES) {
                if (event.aggregateId.isNullOrEmpty()) continue
                val id = message(rows, event, payload) ?: continue
                candidates += id
                if (notifyAfter != null && event.sequence > notifyAfter) arrived += id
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
        if (arrived.isNotEmpty()) {
            val all = newest(rows, (arrivedIds(rows.meta(ARRIVED)) + arrived).distinct())
            rows.putMeta(MirrorMeta(ARRIVED, JSONArray(all).toString()))
        }
        return candidates
    }

    /** At most [MAX_ARRIVED], dropping the oldest-dated: a walk adds old messages after new ones. */
    private suspend fun newest(rows: MirrorRows, ids: List<String>): List<String> {
        if (ids.size <= MAX_ARRIVED) return ids
        return ids.map { it to (rows.message(it)?.dateMs ?: 0) }
            .sortedBy { it.second }
            .takeLast(MAX_ARRIVED)
            .map { it.first }
    }

    internal fun arrivedIds(stored: String?): List<String> {
        val array = stored?.let(::JSONArray) ?: return emptyList()
        return (0 until array.length()).map(array::getString)
    }

    suspend fun stillUnread(rows: MirrorRows, messageIds: List<String>): List<MirrorMessage> =
        messageIds.mapNotNull { stillUnreadOne(rows, it) }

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
        var folded = MirrorProjector.afterMessage(event, conversation, before, after, newest)
        val threadId = (payload?.opt("androidThreadId") as? Number)?.toLong() ?: 0
        if (folded.androidThreadId == null && threadId > 0) folded = folded.copy(androidThreadId = threadId)
        save(rows, folded)
        val first = before == null || before.direction.isEmpty()
        return id.takeIf { first && after.direction == "in" }
    }

    private suspend fun stillUnreadOne(rows: MirrorRows, messageId: String): MirrorMessage? {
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

/** Reads each conversation and contact name once per page; writes go straight through. */
private class PageCache(private val rows: MirrorRows) : MirrorRows by rows {
    private val conversations = HashMap<String, MirrorConversation?>()
    private val names = HashMap<String, String?>()

    override suspend fun conversation(conversationId: String): MirrorConversation? =
        if (conversations.containsKey(conversationId)) conversations[conversationId]
        else rows.conversation(conversationId).also { conversations[conversationId] = it }

    override suspend fun putConversation(row: MirrorConversation) {
        rows.putConversation(row)
        conversations[row.conversationId] = row
    }

    override suspend fun contactName(normalizedPhone: String): String? =
        if (names.containsKey(normalizedPhone)) names[normalizedPhone]
        else rows.contactName(normalizedPhone).also { names[normalizedPhone] = it }

    override suspend fun putContact(row: MirrorContact) {
        rows.putContact(row)
        names.remove(row.normalizedPhone)
    }

    override suspend fun deleteContact(normalizedPhone: String) {
        rows.deleteContact(normalizedPhone)
        names.remove(normalizedPhone)
    }

    override suspend fun clearContacts() {
        rows.clearContacts()
        names.clear()
    }
}
