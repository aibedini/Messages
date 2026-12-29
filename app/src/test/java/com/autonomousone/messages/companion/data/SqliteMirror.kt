package com.autonomousone.messages.companion.data

import org.json.JSONObject
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/** Real SQLite behind the DAO's interfaces; a page is one transaction, as Room makes it. */
internal class SqliteMirror : MirrorRows, MirrorKeyRows, MirrorSyncStore, OutboxStore {
    val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    var headQueries = 0
    var lockedWalks = 0
    /** Where each page of a locked walk began. */
    val lockedAfter = mutableListOf<String?>()
    var failWalk: (walk: Int) -> Boolean = { false }
    var conversationQueries = 0
    var failContactWrite = false
    var failMetaDelete = false

    init {
        val schema = File("schemas/com.autonomousone.messages.companion.data.PhoneMirrorDatabase/1.json")
        val entities = JSONObject(schema.readText()).getJSONObject("database").getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            execute(entity.getString("createSql").replace("\${TABLE_NAME}", table))
            val indices = entity.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) {
                execute(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
            }
        }
    }

    override suspend fun applyPage(
        events: List<MirrorEvent>,
        meta: Map<String, String>,
        notifyAfter: Long?,
        resetContacts: Boolean,
    ) {
        transaction {
            if (resetContacts) {
                clearContacts()
                update(DELETE_CONTACT_ORDER_SQL)
                deleteMeta(MirrorPage.CONTACTS_FLOOR)
            }
            MirrorPage.write(this, events, meta, notifyAfter, contactsReset = resetContacts)
        }
    }

    override suspend fun replaceWithSnapshot(events: List<MirrorEvent>, meta: Map<String, String>) {
        transaction {
            for (sql in listOf(DELETE_MESSAGES_SQL, DELETE_CONVERSATIONS_SQL, DELETE_LOCKED_META_SQL, DELETE_CONTACT_ORDER_SQL)) {
                update(sql)
            }
            deleteMeta(MirrorPage.CONTACTS_FLOOR)
            MirrorPage.write(this, events, meta)
        }
    }

    override suspend fun lockedEvents(after: String?, limit: Int): LockedPage {
        lockedWalks++
        check(!failWalk(lockedWalks)) { "disk" }
        lockedAfter += after
        return MirrorPage.lockedEvents(this, after, limit)
    }

    override suspend fun stillUnread(messageIds: List<String>) = MirrorPage.stillUnread(this, messageIds)

    private inline fun <T> transaction(work: () -> T): T {
        connection.autoCommit = false
        try {
            return work().also { connection.commit() }
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    /** Unlink, as the DAO's wipe does. */
    fun wipe() {
        for (table in listOf("mirror_messages", "mirror_conversations", "mirror_contacts", "mirror_keys", "mirror_outbox", "mirror_meta")) {
            execute("DELETE FROM $table")
        }
    }

    fun count(table: String): Int = ids("SELECT COUNT(*) FROM $table", 1).single().toInt()

    fun execute(sql: String) = connection.createStatement().use { it.execute(sql); Unit }

    /** Binds Room's `:name` placeholders. */
    private fun prepare(sql: String, args: Array<out Pair<String, Any?>>): PreparedStatement {
        val values = args.toMap()
        val names = Regex(":(\\w+)").findAll(sql).map { it.groupValues[1] }.toList()
        val statement = connection.prepareStatement(sql.replace(Regex(":\\w+"), "?"))
        names.forEachIndexed { index, name -> statement.setObject(index + 1, values.getValue(name)) }
        return statement
    }

    private fun <T> query(sql: String, vararg args: Pair<String, Any?>, read: (ResultSet) -> T): List<T> =
        prepare(sql, args).use { statement ->
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
        }

    private fun update(sql: String, vararg args: Pair<String, Any?>) {
        prepare(sql, args).use { it.executeUpdate() }
    }

    fun ids(sql: String, column: String, vararg args: Pair<String, Any?>): List<String> =
        query(sql, *args) { it.getString(column) }

    fun ids(sql: String, column: Int): List<String> = query(sql) { it.getString(column) }

    /** The conversations whose newest thing cannot be read, as the list asks. */
    fun lockedHeads(limit: Int): List<String> = ids(LOCKED_HEADS_SQL, "conversationId", "limit" to limit)

    fun dump(): List<String> = listOf("mirror_conversations", "mirror_messages", "mirror_contacts", "mirror_meta")
        .flatMap { table ->
            query("SELECT * FROM $table ORDER BY 1") { row ->
                (1..row.metaData.columnCount).joinToString("|") { "${row.getObject(it)}" }
            }
        }

    private fun put(table: String, vararg values: Pair<String, Any?>) = update(
        "INSERT OR REPLACE INTO $table (${values.joinToString { "`${it.first}`" }}) " +
            "VALUES (${values.joinToString { ":${it.first}" }})",
        *values,
    )

    override suspend fun putOutbox(row: MirrorOutbox) = with(row) {
        put(
            "mirror_outbox", "clientMessageId" to clientMessageId, "conversationId" to conversationId,
            "recipient" to recipient, "body" to body, "simRef" to simRef, "androidThreadId" to androidThreadId,
            "idempotencyKey" to idempotencyKey, "payload" to payload, "targetAgentId" to targetAgentId,
            "commandId" to commandId, "state" to state, "errorCode" to errorCode, "createdAt" to createdAt,
            "updatedAt" to updatedAt,
        )
    }

    override suspend fun outbox(clientMessageId: String) =
        query(OUTBOX_SQL, "clientMessageId" to clientMessageId) { it.outbox() }.firstOrNull()

    override suspend fun allOutbox() = query(ALL_OUTBOX_SQL) { it.outbox() }

    override suspend fun deleteOutbox(clientMessageId: String) =
        update(DELETE_OUTBOX_SQL, "clientMessageId" to clientMessageId)

    override suspend fun replaceOutbox(oldClientMessageId: String, row: MirrorOutbox) {
        transaction {
            deleteOutbox(oldClientMessageId)
            putOutbox(row)
        }
    }

    override suspend fun sendCandidates(
        clientMessageId: String,
        commandId: String?,
        conversationId: String,
        body: String,
        since: Long,
    ) = query(
        SEND_CANDIDATES_SQL, "clientMessageId" to clientMessageId, "commandId" to commandId,
        "conversationId" to conversationId, "body" to body, "since" to since,
    ) { it.message() }

    private fun ResultSet.outbox() = MirrorOutbox(
        getString("clientMessageId"), getString("conversationId"), getString("recipient"), getString("body"),
        getString("simRef"), getLong("androidThreadId"), getString("idempotencyKey"), getString("payload"),
        getString("targetAgentId"), getString("commandId"), getString("state"), getString("errorCode"),
        getLong("createdAt"), getLong("updatedAt"),
    )

    private fun ResultSet.message() = MirrorMessage(
        getString("messageId"), getString("conversationId"), getString("direction"), getString("body"),
        getLong("dateMs"), getInt("status"), getString("address"), getString("contactName"), getBoolean("read"),
        getString("clientMessageId"), getString("originCommandId"), getString("simRef"), getLong("revision"),
        getLong("sequence"), getLong("sourceOrder"), getLong("createdOrder"), getBoolean("locked"),
        getBoolean("tombstone"),
        getString("rawEvent"),
    )

    private fun ResultSet.conversation() = MirrorConversation(
        getString("conversationId"), getString("title"), getString("address"), getString("contactName"),
        getObject("androidThreadId")?.let { (it as Number).toLong() }, getString("preferredSimRef"),
        getString("preview"), getLong("lastAt"), getLong("headOrder"), getInt("unreadCount"), getLong("lastSequence"),
        getLong("metadataSequence"), getLong("sourceOrder"), getLong("metadataSortKey"), getLong("summaryLastAt"),
        getLong("simSourceOrder"), getLong("simSequence"), getLong("readAtMs"), getBoolean("tombstone"),
    )

    override suspend fun message(messageId: String) =
        query(MESSAGE_SQL, "messageId" to messageId) { it.message() }.firstOrNull()

    override suspend fun putMessage(row: MirrorMessage) = with(row) {
        put(
            "mirror_messages", "messageId" to messageId, "conversationId" to conversationId,
            "direction" to direction, "body" to body, "dateMs" to dateMs, "status" to status, "address" to address,
            "contactName" to contactName, "read" to read, "clientMessageId" to clientMessageId,
            "originCommandId" to originCommandId, "simRef" to simRef, "revision" to revision, "sequence" to sequence,
            "sourceOrder" to sourceOrder, "createdOrder" to createdOrder, "locked" to locked, "tombstone" to tombstone, "rawEvent" to rawEvent,
        )
    }

    override suspend fun newestMessage(conversationId: String): MirrorMessage? {
        headQueries++
        return query(NEWEST_MESSAGE_SQL, "conversationId" to conversationId) { it.message() }.firstOrNull()
    }

    override suspend fun countUnread(conversationId: String, after: Long) =
        query(COUNT_UNREAD_SQL, "conversationId" to conversationId, "after" to after) { it.getInt(1) }.single()

    override suspend fun lockedMessages(after: String, limit: Int) =
        query(LOCKED_MESSAGES_SQL, "after" to after, "limit" to limit) { it.message() }

    override suspend fun conversation(conversationId: String) =
        also { conversationQueries++ }.query(CONVERSATION_SQL, "conversationId" to conversationId) { it.conversation() }.firstOrNull()

    override suspend fun allConversations() = query("SELECT * FROM mirror_conversations") { it.conversation() }

    override suspend fun putConversation(row: MirrorConversation) = with(row) {
        put(
            "mirror_conversations", "conversationId" to conversationId, "title" to title, "address" to address,
            "contactName" to contactName, "androidThreadId" to androidThreadId,
            "preferredSimRef" to preferredSimRef, "preview" to preview, "lastAt" to lastAt,
            "headOrder" to headOrder, "unreadCount" to unreadCount, "lastSequence" to lastSequence, "metadataSequence" to metadataSequence,
            "sourceOrder" to sourceOrder, "metadataSortKey" to metadataSortKey, "summaryLastAt" to summaryLastAt,
            "simSourceOrder" to simSourceOrder, "simSequence" to simSequence, "readAtMs" to readAtMs,
            "tombstone" to tombstone,
        )
    }

    override suspend fun contactName(normalizedPhone: String) =
        query(CONTACT_NAME_SQL, "normalizedPhone" to normalizedPhone) { it.getString(1) }.firstOrNull()

    override suspend fun allContacts() =
        query("SELECT * FROM mirror_contacts") { MirrorContact(it.getString("normalizedPhone"), it.getString("displayName")) }

    override suspend fun putContact(row: MirrorContact) {
        check(!failContactWrite) { "disk" }
        put("mirror_contacts", "normalizedPhone" to row.normalizedPhone, "displayName" to row.displayName)
    }

    override suspend fun deleteContact(normalizedPhone: String) =
        update(DELETE_CONTACT_SQL, "normalizedPhone" to normalizedPhone)

    override suspend fun clearContacts() = update(CLEAR_CONTACTS_SQL)

    override suspend fun meta(key: String) = query(META_SQL, "key" to key) { it.getString(1) }.firstOrNull()
    override suspend fun lockedMeta(after: String, limit: Int) =
        query(LOCKED_META_SQL, "after" to after, "limit" to limit) { MirrorMeta(it.getString("key"), it.getString("value")) }
    override suspend fun putMeta(row: MirrorMeta) = put("mirror_meta", "key" to row.key, "value" to row.value)
    override suspend fun deleteMeta(key: String) {
        check(!failMetaDelete) { "disk" }
        update(DELETE_META_SQL, "key" to key)
    }

    private fun ResultSet.key() =
        MirrorKey(getString("kind"), getString("keyId"), getString("scope"), getString("wrappedKey"))

    override fun keyRow(kind: String, keyId: String) =
        query(KEY_SQL, "kind" to kind, "keyId" to keyId) { it.key() }.firstOrNull()

    override fun allKeys() = query("SELECT * FROM mirror_keys") { it.key() }

    override fun putKey(row: MirrorKey) =
        put("mirror_keys", "kind" to row.kind, "keyId" to row.keyId, "scope" to row.scope, "wrappedKey" to row.wrappedKey)
}
