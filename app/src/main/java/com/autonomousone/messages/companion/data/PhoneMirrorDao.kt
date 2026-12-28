package com.autonomousone.messages.companion.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** The statements with a predicate are constants so a JVM test can run them on real SQLite. */
internal const val OBSERVE_CONVERSATIONS_SQL =
    "SELECT * FROM mirror_conversations WHERE tombstone = 0 AND lastAt > 0 " +
        "ORDER BY lastAt DESC, conversationId LIMIT :limit"

/** The newest [limit] messages, oldest first. */
internal const val OBSERVE_MESSAGES_SQL =
    // The unary plus keeps SQLite on the (conversationId, dateMs) index, so a long thread is not sorted.
    "SELECT * FROM (SELECT * FROM mirror_messages WHERE conversationId = :conversationId AND +tombstone = 0 " +
        "AND NOT EXISTS (SELECT 1 FROM mirror_conversations c " +
        "WHERE c.conversationId = :conversationId AND c.tombstone = 1) " +
        "ORDER BY dateMs DESC, createdOrder DESC LIMIT :limit) ORDER BY dateMs, createdOrder"

internal const val SEARCH_SQL =
    "SELECT * FROM mirror_conversations c WHERE c.tombstone = 0 AND c.lastAt > 0 AND (" +
        "c.title LIKE :pattern ESCAPE '\\' OR c.address LIKE :pattern ESCAPE '\\' OR EXISTS (" +
        "SELECT 1 FROM mirror_messages m WHERE m.conversationId = c.conversationId AND m.tombstone = 0 " +
        "AND m.body LIKE :pattern ESCAPE '\\')) ORDER BY c.lastAt DESC, c.conversationId LIMIT :limit"

/** Whether something newer than what the row shows is still unreadable. One index seek per row. */
private const val LOCKED_HEAD =
    "EXISTS (SELECT 1 FROM mirror_messages m WHERE m.conversationId = c.conversationId AND m.tombstone = 0 " +
        "AND m.direction = '' AND m.dateMs >= c.lastAt)"

/** Of the first [limit] rows of the list. */
internal const val LOCKED_HEADS_SQL =
    "SELECT c.conversationId FROM (SELECT conversationId, lastAt FROM mirror_conversations " +
        "WHERE tombstone = 0 AND lastAt > 0 ORDER BY lastAt DESC, conversationId LIMIT :limit) c WHERE " + LOCKED_HEAD

internal const val LOCKED_AMONG_SQL =
    "SELECT c.conversationId FROM mirror_conversations c WHERE c.conversationId IN (:ids) AND " + LOCKED_HEAD

internal const val UNREAD_TOTAL_SQL =
    "SELECT COALESCE(SUM(unreadCount), 0) FROM mirror_conversations WHERE tombstone = 0"
internal const val MESSAGE_SQL = "SELECT * FROM mirror_messages WHERE messageId = :messageId"
/** One index seek per direction: locked placeholders (empty direction) are never walked. */
internal const val NEWEST_MESSAGE_SQL =
    "SELECT * FROM (SELECT * FROM mirror_messages WHERE conversationId = :conversationId AND tombstone = 0 " +
        "AND direction = 'in' ORDER BY dateMs DESC, createdOrder DESC LIMIT 1) UNION ALL " +
        "SELECT * FROM (SELECT * FROM mirror_messages WHERE conversationId = :conversationId AND tombstone = 0 " +
        "AND direction = 'out' ORDER BY dateMs DESC, createdOrder DESC LIMIT 1) " +
        "ORDER BY dateMs DESC, createdOrder DESC LIMIT 1"
internal const val COUNT_UNREAD_SQL =
    "SELECT COUNT(*) FROM mirror_messages WHERE conversationId = :conversationId AND dateMs > :after " +
        "AND direction = 'in' AND read = 0 AND tombstone = 0"
internal const val LOCKED_MESSAGES_SQL =
    "SELECT * FROM mirror_messages WHERE locked = 1 AND messageId > :after ORDER BY messageId LIMIT :limit"
internal const val CONVERSATION_SQL = "SELECT * FROM mirror_conversations WHERE conversationId = :conversationId"
internal const val CONTACT_NAME_SQL =
    "SELECT displayName FROM mirror_contacts WHERE normalizedPhone = :normalizedPhone"
internal const val DELETE_CONTACT_SQL = "DELETE FROM mirror_contacts WHERE normalizedPhone = :normalizedPhone"
internal const val CLEAR_CONTACTS_SQL = "DELETE FROM mirror_contacts"
internal const val META_SQL = "SELECT value FROM mirror_meta WHERE `key` = :key"
/** 'locked;' is the first key after every "locked:" one. */
internal const val LOCKED_META_SQL =
    "SELECT * FROM mirror_meta WHERE `key` > :after AND `key` < 'locked;' ORDER BY `key` LIMIT :limit"
internal const val DELETE_META_SQL = "DELETE FROM mirror_meta WHERE `key` = :key"
internal const val KEY_SQL = "SELECT * FROM mirror_keys WHERE kind = :kind AND keyId = :keyId"

internal const val OUTBOX_SQL = "SELECT * FROM mirror_outbox WHERE clientMessageId = :clientMessageId"
internal const val ALL_OUTBOX_SQL = "SELECT * FROM mirror_outbox ORDER BY createdAt, clientMessageId"
internal const val SEND_CANDIDATES_SQL =
    "SELECT * FROM mirror_messages WHERE tombstone = 0 AND (clientMessageId = :clientMessageId " +
        "OR originCommandId = :commandId OR (conversationId = :conversationId AND direction = 'out' " +
        "AND clientMessageId IS NULL AND body = :body AND dateMs >= :since))"
internal const val DELETE_OUTBOX_SQL = "DELETE FROM mirror_outbox WHERE clientMessageId = :clientMessageId"

internal const val DELETE_MESSAGES_SQL = "DELETE FROM mirror_messages"
internal const val DELETE_CONVERSATIONS_SQL = "DELETE FROM mirror_conversations"
internal const val DELETE_LOCKED_META_SQL = "DELETE FROM mirror_meta WHERE `key` LIKE 'locked:%'"
internal const val DELETE_CONTACT_ORDER_SQL = "DELETE FROM mirror_meta WHERE `key` LIKE 'contact.seq:%'"

/** A LIKE pattern that matches [query] literally anywhere. */
internal fun likePattern(query: String): String =
    "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"

@Dao
abstract class PhoneMirrorDao : MirrorRows, MirrorKeyRows, MirrorSyncStore, OutboxStore {

    // ── what the screens read ────────────────────────────────────────────

    @Query(OBSERVE_CONVERSATIONS_SQL)
    abstract fun observeConversations(limit: Int): Flow<List<MirrorConversation>>

    @Query(LOCKED_HEADS_SQL)
    abstract fun observeLockedHeads(limit: Int): Flow<List<String>>

    /** For search results. */
    @Query(LOCKED_AMONG_SQL)
    abstract suspend fun lockedAmong(ids: List<String>): List<String>

    @Query(OBSERVE_MESSAGES_SQL)
    abstract fun observeMessages(conversationId: String, limit: Int): Flow<List<MirrorMessage>>

    /** One-shot: it scans message bodies, so it must not rerun on every write. */
    suspend fun search(query: String, limit: Int = 100): List<MirrorConversation> =
        searchPattern(likePattern(query.trim()), limit)

    @Query(SEARCH_SQL)
    protected abstract suspend fun searchPattern(pattern: String, limit: Int): List<MirrorConversation>

    @Query(UNREAD_TOTAL_SQL)
    abstract fun observeUnreadTotal(): Flow<Int>

    @Query(CONVERSATION_SQL)
    abstract fun observeConversation(conversationId: String): Flow<MirrorConversation?>

    // ── sync ─────────────────────────────────────────────────────────────

    /** Rows and [meta] (cursor) commit together. */
    @Transaction
    override suspend fun applyPage(
        events: List<MirrorEvent>,
        meta: Map<String, String>,
        notifyAfter: Long?,
        resetContacts: Boolean,
    ) {
        if (resetContacts) {
            clearContacts()
            deleteContactOrder()
            deleteMeta(MirrorPage.CONTACTS_FLOOR)
        }
        MirrorPage.write(this, events, meta, notifyAfter, contactsReset = resetContacts)
    }

    @Transaction
    override suspend fun replaceWithSnapshot(events: List<MirrorEvent>, meta: Map<String, String>) {
        clearForSnapshot()
        MirrorPage.write(this, events, meta)
    }

    override suspend fun stillUnread(messageIds: List<String>): List<MirrorMessage> =
        MirrorPage.stillUnread(this, messageIds)

    override suspend fun lockedEvents(after: String?, limit: Int): LockedPage = MirrorPage.lockedEvents(this, after, limit)

    /** Before a fresh snapshot. Keys, contacts, outbox and other meta stay. */
    @Transaction
    open suspend fun clearForSnapshot() {
        deleteMessages()
        deleteConversations()
        deleteLockedMeta()
        // A new replica may number its events from the start again.
        deleteContactOrder()
        deleteMeta(MirrorPage.CONTACTS_FLOOR)
    }

    /** Unlink: nothing of the phone stays, including cached key plaintext. */
    @Transaction
    open suspend fun wipe(keys: MirrorKeyStore) {
        keys.forgetCached()
        deleteMessages()
        deleteConversations()
        clearContacts()
        deleteKeys()
        deleteOutboxRows()
        deleteAllMeta()
    }

    @Query(MESSAGE_SQL)
    abstract override suspend fun message(messageId: String): MirrorMessage?

    @Upsert
    abstract override suspend fun putMessage(row: MirrorMessage)

    @Query(NEWEST_MESSAGE_SQL)
    abstract override suspend fun newestMessage(conversationId: String): MirrorMessage?

    @Query(COUNT_UNREAD_SQL)
    abstract override suspend fun countUnread(conversationId: String, after: Long): Int

    @Query(LOCKED_MESSAGES_SQL)
    abstract override suspend fun lockedMessages(after: String, limit: Int): List<MirrorMessage>

    @Query(CONVERSATION_SQL)
    abstract override suspend fun conversation(conversationId: String): MirrorConversation?

    @Query("SELECT * FROM mirror_conversations")
    abstract override suspend fun allConversations(): List<MirrorConversation>

    @Upsert
    abstract override suspend fun putConversation(row: MirrorConversation)

    @Query(CONTACT_NAME_SQL)
    abstract override suspend fun contactName(normalizedPhone: String): String?

    @Query("SELECT * FROM mirror_contacts")
    abstract override suspend fun allContacts(): List<MirrorContact>

    @Upsert
    abstract override suspend fun putContact(row: MirrorContact)

    @Query(DELETE_CONTACT_SQL)
    abstract override suspend fun deleteContact(normalizedPhone: String)

    @Query(CLEAR_CONTACTS_SQL)
    abstract override suspend fun clearContacts()

    @Query(META_SQL)
    abstract override suspend fun meta(key: String): String?

    @Query(LOCKED_META_SQL)
    abstract override suspend fun lockedMeta(after: String, limit: Int): List<MirrorMeta>

    @Upsert
    abstract override suspend fun putMeta(row: MirrorMeta)

    @Query(DELETE_META_SQL)
    abstract override suspend fun deleteMeta(key: String)

    // ── keys (blocking: the decryptor's lookup is not suspending) ────────

    @Query(KEY_SQL)
    abstract override fun keyRow(kind: String, keyId: String): MirrorKey?

    @Upsert
    abstract override fun putKey(row: MirrorKey)

    @Query("SELECT * FROM mirror_keys")
    abstract override fun allKeys(): List<MirrorKey>

    // ── outbox ───────────────────────────────────────────────────────────

    @Upsert
    abstract override suspend fun putOutbox(row: MirrorOutbox)

    @Query(OUTBOX_SQL)
    abstract override suspend fun outbox(clientMessageId: String): MirrorOutbox?

    @Query(ALL_OUTBOX_SQL)
    abstract override suspend fun allOutbox(): List<MirrorOutbox>

    @Query("SELECT * FROM mirror_outbox WHERE conversationId = :conversationId ORDER BY createdAt, clientMessageId")
    abstract fun observeOutbox(conversationId: String): Flow<List<MirrorOutbox>>

    @Query(SEND_CANDIDATES_SQL)
    abstract override suspend fun sendCandidates(
        clientMessageId: String,
        commandId: String?,
        conversationId: String,
        body: String,
        since: Long,
    ): List<MirrorMessage>

    @Query(DELETE_OUTBOX_SQL)
    abstract override suspend fun deleteOutbox(clientMessageId: String)

    @Transaction
    override suspend fun replaceOutbox(oldClientMessageId: String, row: MirrorOutbox) {
        deleteOutbox(oldClientMessageId)
        putOutbox(row)
    }

    // ── deletes ──────────────────────────────────────────────────────────

    @Query(DELETE_MESSAGES_SQL)
    protected abstract suspend fun deleteMessages()

    @Query(DELETE_CONVERSATIONS_SQL)
    protected abstract suspend fun deleteConversations()

    @Query("DELETE FROM mirror_keys")
    protected abstract suspend fun deleteKeys()

    @Query("DELETE FROM mirror_outbox")
    protected abstract suspend fun deleteOutboxRows()

    @Query("DELETE FROM mirror_meta")
    protected abstract suspend fun deleteAllMeta()

    @Query(DELETE_LOCKED_META_SQL)
    protected abstract suspend fun deleteLockedMeta()

    @Query(DELETE_CONTACT_ORDER_SQL)
    protected abstract suspend fun deleteContactOrder()
}
