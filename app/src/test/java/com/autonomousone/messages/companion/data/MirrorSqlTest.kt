package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.crypto.ContentKey
import com.autonomousone.messages.companion.crypto.KeyKind
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.data.MirrorFixtures.conversation
import com.autonomousone.messages.companion.data.MirrorFixtures.event
import com.autonomousone.messages.companion.data.MirrorFixtures.message
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet

/**
 * The page applier against a real SQLite database: Room's exported schema, and the DAO's own
 * query constants for every query with a predicate.
 */
class MirrorSqlTest {

    private val db = SqliteMirror()

    @After fun close() = db.connection.close()

    private fun apply(vararg events: Pair<SyncEvent, JSONObject?>, meta: Map<String, String> = emptyMap()) =
        runBlocking { MirrorPage.apply(db, events.map { MirrorEvent(it.first, it.second) }, meta) }

    private fun conv(id: String = "c1") = runBlocking { db.conversation(id) }!!
    private fun msg(id: String) = runBlocking { db.message(id) }!!

    private fun created(id: String, order: Long, dateMs: Long, body: String = "hi", read: Boolean = false) =
        event("MESSAGE_CREATED", order = order) to message(id, body = body, dateMs = dateMs, read = read)

    @Test fun replayOfTheSamePageIsANoOp() {
        val page = arrayOf(
            created("m1", 1, 100), created("m2", 2, 200, body = "two"),
            event("CONVERSATION_UPSERTED", order = 3) to conversation(preview = "two", lastAt = 200, unread = 2),
        )
        assertEquals(listOf("m1", "m2"), apply(*page, meta = mapOf("cursor" to "3")).map { it.messageId })
        val before = db.dump()
        assertTrue(apply(*page, meta = mapOf("cursor" to "3")).isEmpty())
        assertEquals(before, db.dump())
        assertEquals(2, conv().unreadCount)
        assertEquals("two", conv().preview)
    }

    @Test fun messagesAloneMaintainPreviewAndUnread() {
        apply(created("m2", 2, 200, body = "new"), created("m1", 1, 100, body = "old"))
        assertEquals("new", conv().preview)
        assertEquals(200L, conv().lastAt)
        assertEquals(2, conv().unreadCount)
        apply(created("m3", 3, 300, body = "read one", read = true))
        assertEquals(2, conv().unreadCount)
    }

    @Test fun snapshotKeepsThePhoneCountOverStaleReadFlags() {
        // Conversation rows come first and carry a later enqueue order than the messages.
        apply(
            event("CONVERSATION_UPSERTED", order = 50) to conversation(preview = "c", lastAt = 300, unread = 1),
            created("m3", 30, 300, body = "c"), created("m2", 20, 200), created("m1", 10, 100),
        )
        assertEquals(1, conv().unreadCount)
        assertEquals("c", conv().preview)
    }

    @Test fun threadReadClearsOnlyOlderMessages() {
        apply(created("m1", 1, 100), created("m2", 2, 500))
        val read = event("THREAD_READ", order = 3) to JSONObject().put("readAtMs", 300)
        apply(read)
        assertEquals(1, conv().unreadCount)
        assertEquals(300L, conv().readAtMs)
        apply(read)
        assertEquals(1, conv().unreadCount)
        apply(created("m0", 4, 50))
        assertEquals(1, conv().unreadCount)
    }

    @Test fun deleteThenLateOlderCreateStaysDeleted() {
        apply(created("m1", 1, 100, body = "one"), created("m2", 2, 200, body = "two"))
        apply(event("MESSAGE_DELETED", order = 9) to JSONObject().put("messageId", "m2"))
        assertEquals("one", conv().preview)
        assertEquals(1, conv().unreadCount)
        apply(created("m2", 2, 200, body = "two"))
        assertTrue(msg("m2").tombstone)
        assertEquals("one", conv().preview)
        apply(event("MESSAGE_DELETED", order = 10) to JSONObject().put("messageId", "late"))
        apply(created("late", 3, 900, body = "ghost"))
        assertEquals("one", conv().preview)
    }

    @Test fun conversationDeleteHidesUntilSomethingNewerArrives() {
        apply(created("m1", 1, 100))
        apply(event("CONVERSATION_DELETED", order = 5) to JSONObject().put("conversationId", "c1"))
        assertTrue(conv().tombstone)
        apply(created("m0", 2, 50))
        assertTrue(conv().tombstone)
        apply(created("m2", 6, 600))
        assertEquals(false, conv().tombstone)
    }

    @Test fun contactNamesRetitleAndAlphanumericSendersStaySeparate() {
        apply(
            event("CONVERSATION_UPSERTED", order = 1, conversationId = "a") to conversation(address = "PARSIANBANK"),
            event("CONVERSATION_UPSERTED", order = 2, conversationId = "b") to conversation(address = "ResalatBank"),
            event("CONVERSATION_UPSERTED", order = 3, conversationId = "p") to conversation(address = "+989121234567"),
        )
        assertEquals("+989121234567", conv("p").title)
        val contacts = JSONObject().put("replaceAll", true).put("chunkIndex", 0).put(
            "contacts", JSONArray().put(JSONObject().put("normalizedPhone", "09121234567").put("displayName", "Sara")),
        )
        apply(event("CONTACTS_SNAPSHOT", order = 4, conversationId = "contacts") to contacts)
        assertEquals("Sara", conv("p").title)
        assertEquals("PARSIANBANK", conv("a").title)
        assertEquals("ResalatBank", conv("b").title)
        apply(
            event("CONTACTS_CHANGED", order = 5, conversationId = "contacts") to
                JSONObject().put("deleted", JSONArray().put("09121234567")),
        )
        assertEquals("+989121234567", conv("p").title)
    }

    @Test fun lockedEventsAreStoredAndCanBeRetried() {
        val message = event("MESSAGE_CREATED", order = 1, messageId = "m1", createdAt = 700)
        val read = event("THREAD_READ", order = 2)
        apply(message to null, read to null)
        assertTrue(msg("m1").locked)
        assertEquals(700L, conv().lastAt)
        assertEquals(0, conv().unreadCount)
        val pending = runBlocking { MirrorPage.lockedEvents(db, 10) }
        assertEquals(listOf("MESSAGE_CREATED", "THREAD_READ"), pending.map { it.type })
        apply(message to message("m1", body = "open", dateMs = 700), read to JSONObject().put("readAtMs", 10))
        assertEquals("open", conv().preview)
        assertEquals(1, conv().unreadCount)
        assertTrue(runBlocking { MirrorPage.lockedEvents(db, 10) }.isEmpty())
    }

    @Test fun eventsWithoutAConversationAreSkipped() {
        apply(event("MESSAGE_CREATED", order = 1, conversationId = "") to message("m1"))
        assertNull(runBlocking { db.message("m1") })
    }

    @Test fun listThreadAndSearchQueriesArePagedAndUseIndexes() {
        apply(
            created("m1", 1, 100, body = "100% sure"), created("m2", 2, 200, body = "b"),
            created("m3", 3, 300, body = "c"),
            event("MESSAGE_CREATED", order = 4, conversationId = "c2") to message("x", body = "other", dateMs = 900),
        )
        assertEquals(listOf("c2"), db.ids(OBSERVE_CONVERSATIONS_SQL, "conversationId", "limit" to 1))
        assertEquals(listOf("m2", "m3"), db.ids(OBSERVE_MESSAGES_SQL, "messageId", "conversationId" to "c1", "limit" to 2))
        assertEquals(listOf("c1"), db.ids(SEARCH_SQL, "conversationId", "pattern" to likePattern("100%"), "limit" to 9))
        assertEquals(listOf("4"), db.ids(UNREAD_TOTAL_SQL, 1))
        for (sql in listOf(OBSERVE_CONVERSATIONS_SQL, OBSERVE_MESSAGES_SQL, NEWEST_MESSAGE_SQL, COUNT_UNREAD_SQL)) {
            val plan = db.ids("EXPLAIN QUERY PLAN $sql", "detail", "limit" to 1, "conversationId" to "c1", "after" to 0)
            assertTrue("$sql -> $plan", plan.any { "USING INDEX" in it || "USING COVERING INDEX" in it })
        }
    }

    @Test fun keysAreStoredWrappedAndUnwrappedByTheWrapper() {
        val store = MirrorKeyStore(db, object : KeyWrapper {
            override fun wrap(raw: ByteArray) = raw.reversedArray().joinToString(",")
            override fun unwrap(wrapped: String) = wrapped.split(",").map { it.toByte() }.toByteArray().reversedArray()
        })
        val raw = ByteArray(32) { it.toByte() }
        store.install(ContentKey(KeyKind.ACCOUNT, "k1", "READ_MESSAGES", raw.copyOf()))
        val found = store.find(KeyKind.ACCOUNT, "k1")!!
        assertArrayEquals(raw, found.raw)
        assertEquals("READ_MESSAGES", found.scope)
        assertNull(store.find(KeyKind.HISTORY, "k1"))
        assertTrue(raw.joinToString(",") != db.ids("SELECT wrappedKey FROM mirror_keys", "wrappedKey").single())
    }
}

private class SqliteMirror : MirrorRows, MirrorKeyRows {
    val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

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

    private fun execute(sql: String) = connection.createStatement().use { it.execute(sql) }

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

    private fun ResultSet.message() = MirrorMessage(
        getString("messageId"), getString("conversationId"), getString("direction"), getString("body"),
        getLong("dateMs"), getInt("status"), getString("address"), getString("contactName"), getBoolean("read"),
        getString("clientMessageId"), getString("originCommandId"), getString("simRef"), getLong("revision"),
        getLong("sequence"), getLong("sourceOrder"), getBoolean("locked"), getBoolean("tombstone"),
        getString("rawEvent"),
    )

    private fun ResultSet.conversation() = MirrorConversation(
        getString("conversationId"), getString("title"), getString("address"), getString("contactName"),
        getObject("androidThreadId")?.let { (it as Number).toLong() }, getString("preferredSimRef"),
        getString("preview"), getLong("lastAt"), getInt("unreadCount"), getLong("lastSequence"),
        getLong("metadataSequence"), getLong("sourceOrder"), getLong("readAtMs"), getBoolean("tombstone"),
    )

    override suspend fun message(messageId: String) =
        query(MESSAGE_SQL, "messageId" to messageId) { it.message() }.firstOrNull()

    override suspend fun putMessage(row: MirrorMessage) = with(row) {
        put(
            "mirror_messages", "messageId" to messageId, "conversationId" to conversationId,
            "direction" to direction, "body" to body, "dateMs" to dateMs, "status" to status, "address" to address,
            "contactName" to contactName, "read" to read, "clientMessageId" to clientMessageId,
            "originCommandId" to originCommandId, "simRef" to simRef, "revision" to revision, "sequence" to sequence,
            "sourceOrder" to sourceOrder, "locked" to locked, "tombstone" to tombstone, "rawEvent" to rawEvent,
        )
    }

    override suspend fun newestMessage(conversationId: String) =
        query(NEWEST_MESSAGE_SQL, "conversationId" to conversationId) { it.message() }.firstOrNull()

    override suspend fun countUnread(conversationId: String, after: Long) =
        query(COUNT_UNREAD_SQL, "conversationId" to conversationId, "after" to after) { it.getInt(1) }.single()

    override suspend fun lockedMessageEvents(limit: Int) =
        query(LOCKED_MESSAGES_SQL, "limit" to limit) { it.getString(1) }

    override suspend fun conversation(conversationId: String) =
        query(CONVERSATION_SQL, "conversationId" to conversationId) { it.conversation() }.firstOrNull()

    override suspend fun allConversations() = query("SELECT * FROM mirror_conversations") { it.conversation() }

    override suspend fun putConversation(row: MirrorConversation) = with(row) {
        put(
            "mirror_conversations", "conversationId" to conversationId, "title" to title, "address" to address,
            "contactName" to contactName, "androidThreadId" to androidThreadId,
            "preferredSimRef" to preferredSimRef, "preview" to preview, "lastAt" to lastAt,
            "unreadCount" to unreadCount, "lastSequence" to lastSequence, "metadataSequence" to metadataSequence,
            "sourceOrder" to sourceOrder, "readAtMs" to readAtMs, "tombstone" to tombstone,
        )
    }

    override suspend fun contactName(normalizedPhone: String) =
        query(CONTACT_NAME_SQL, "normalizedPhone" to normalizedPhone) { it.getString(1) }.firstOrNull()

    override suspend fun putContact(row: MirrorContact) =
        put("mirror_contacts", "normalizedPhone" to row.normalizedPhone, "displayName" to row.displayName)

    override suspend fun deleteContact(normalizedPhone: String) =
        update(DELETE_CONTACT_SQL, "normalizedPhone" to normalizedPhone)

    override suspend fun clearContacts() = update(CLEAR_CONTACTS_SQL)

    override suspend fun meta(key: String) = query(META_SQL, "key" to key) { it.getString(1) }.firstOrNull()
    override suspend fun lockedMeta(limit: Int) = query(LOCKED_META_SQL, "limit" to limit) { it.getString(1) }
    override suspend fun putMeta(row: MirrorMeta) = put("mirror_meta", "key" to row.key, "value" to row.value)
    override suspend fun deleteMeta(key: String) = update(DELETE_META_SQL, "key" to key)

    override fun keyRow(kind: String, keyId: String) = query(KEY_SQL, "kind" to kind, "keyId" to keyId) {
        MirrorKey(it.getString("kind"), it.getString("keyId"), it.getString("scope"), it.getString("wrappedKey"))
    }.firstOrNull()

    override fun putKey(row: MirrorKey) =
        put("mirror_keys", "kind" to row.kind, "keyId" to row.keyId, "scope" to row.scope, "wrappedKey" to row.wrappedKey)
}
