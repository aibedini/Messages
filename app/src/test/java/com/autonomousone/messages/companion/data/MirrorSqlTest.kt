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

    private fun summary(order: Long, lastAt: Long, unread: Int, preview: String = "c") =
        event("CONVERSATION_UPSERTED", order = order) to conversation(preview = preview, lastAt = lastAt, unread = unread)

    @Test fun aBackfillAfterItsSummaryDoesNotDoubleTheUnreadCount() {
        apply(summary(10, 300, 3), created("m1", 11, 100), created("m2", 12, 200), created("m3", 13, 300))
        assertEquals(3, conv().unreadCount)
        apply(created("m4", 14, 400))
        assertEquals(4, conv().unreadCount)
    }

    @Test fun applyingLockedMessagesNeverSearchesForTheHead() {
        val locked = (1L..20L).map { event("MESSAGE_CREATED", order = it, messageId = "l$it", createdAt = it) to null }
        apply(*locked.toTypedArray())
        apply(created("m1", 30, 500), created("m2", 31, 600))
        apply(event("MESSAGE_STATUS_CHANGED", order = 32) to message("m1", dateMs = 500))
        assertEquals(0, db.headQueries)
        apply(event("MESSAGE_DELETED", order = 33) to JSONObject().put("messageId", "m2"))
        assertEquals(1, db.headQueries)
        assertEquals(500L, conv().lastAt)
        val plan = db.ids("EXPLAIN QUERY PLAN $NEWEST_MESSAGE_SQL", "detail", "conversationId" to "c1")
        val searches = plan.filter { "mirror_messages" in it }
        assertEquals(plan.toString(), 2, searches.size)
        assertTrue(plan.toString(), searches.all { "conversationId=? AND tombstone=? AND direction=?" in it })
    }

    @Test fun lockedEventsArePagedPastTheOnesThatStayLocked() {
        val locked = (1L..5L).map { event("MESSAGE_CREATED", order = it, messageId = "l$it") to null }
        val reads = (6L..8L).map { event("THREAD_READ", order = it) to null }
        apply(*(locked + reads).toTypedArray())
        val seen = mutableListOf<String>()
        var after: String? = null
        var pages = 0
        do {
            val page = runBlocking { MirrorPage.lockedEvents(db, after, 2) }
            seen += page.events.map { it.eventId }
            after = page.next
            pages++
        } while (after != null && pages < 20)
        assertEquals((locked + reads).map { it.first.eventId }.sorted(), seen.sorted())
    }

    @Test fun onlyMessagesStillUnreadAtTheEndOfThePageAreReported() {
        fun arrived(vararg later: Pair<SyncEvent, JSONObject?>): List<String> {
            val id = "n${later.first().first.sequence}"
            val first = event("MESSAGE_CREATED", order = 1, conversationId = id) to message(id, dateMs = 100)
            val rest = later.map { it.first.copy(aggregateId = id) to it.second?.put("messageId", id) }
            return apply(first, *rest.toTypedArray()).map { it.messageId }
        }
        assertTrue(arrived(event("THREAD_READ", order = 2) to JSONObject().put("readAtMs", 100)).isEmpty())
        assertTrue(arrived(event("MESSAGE_DELETED", order = 3) to JSONObject()).isEmpty())
        assertTrue(arrived(event("MESSAGE_STATUS_CHANGED", order = 4) to JSONObject().put("read", true)).isEmpty())
        assertTrue(arrived(event("CONVERSATION_DELETED", order = 5) to JSONObject()).isEmpty())
        assertTrue(arrived(summary(6, 100, 0)).isEmpty())
        assertEquals(1, arrived(summary(7, 100, 1)).size)
    }

    @Test fun aLockedSimChoiceSurvivesLaterSilentSummaries() {
        val ref = "sim:v1:" + "b".repeat(32)
        val pinned = event("CONVERSATION_UPSERTED", order = 1)
        val silent = event("CONVERSATION_UPSERTED", order = 2)
        apply(pinned to null, silent to null)
        assertEquals(2, runBlocking { MirrorPage.lockedEvents(db, null, 10) }.events.size)
        apply(silent to conversation(preview = "latest"))
        apply(pinned to conversation(preview = "older").put("preferredSim", JSONObject().put("simRef", ref)))
        assertEquals(ref, conv().preferredSimRef)
        assertEquals("latest", conv().preview)
        assertTrue(runBlocking { MirrorPage.lockedEvents(db, null, 10) }.events.isEmpty())
    }

    @Test fun aRetriedOlderContactSnapshotKeepsNewerChanges() {
        fun contacts(vararg entries: Pair<String, String>) = JSONObject().put(
            "contacts",
            JSONArray(entries.map { JSONObject().put("normalizedPhone", it.first).put("displayName", it.second) }),
        )
        val snapshot = event("CONTACTS_SNAPSHOT", order = 1, conversationId = "contacts")
        val changed = event("CONTACTS_CHANGED", order = 2, conversationId = "contacts")
        apply(snapshot to null)
        apply(changed to contacts("1111111" to "New", "2222222" to "Added"))
        apply(snapshot to contacts("1111111" to "Old", "3333333" to "Kept").put("replaceAll", true).put("chunkIndex", 0))
        fun name(phone: String) = runBlocking { db.contactName(phone) }
        assertEquals("New", name("1111111"))
        assertEquals("Added", name("2222222"))
        assertEquals("Kept", name("3333333"))
    }

    private fun book(vararg entries: Pair<String, String>) = JSONObject().put(
        "contacts",
        JSONArray(entries.map { JSONObject().put("normalizedPhone", it.first).put("displayName", it.second) }),
    )

    private fun contactsEvent(type: String, order: Long) = event(type, order = order, conversationId = "contacts")

    private fun name(phone: String) = runBlocking { db.contactName(phone) }

    @Test fun aRetriedOlderContactChangeKeepsItsOwnRenamesAndDeletions() {
        apply(contactsEvent("CONTACTS_SNAPSHOT", 1) to book("1111111" to "A", "2222222" to "B", "3333333" to "C"))
        val older = contactsEvent("CONTACTS_CHANGED", 2)
        apply(older to null)
        apply(contactsEvent("CONTACTS_CHANGED", 3) to book("3333333" to "Newest"))
        apply(older to book("1111111" to "Renamed", "3333333" to "Older").put("deleted", JSONArray().put("2222222")))
        assertEquals("Renamed", name("1111111"))
        assertNull(name("2222222"))
        assertEquals("Newest", name("3333333"))
    }

    @Test fun aRetriedOlderChangeDoesNotUndoANewerDeletion() {
        apply(contactsEvent("CONTACTS_SNAPSHOT", 1) to book("1111111" to "A"))
        val older = contactsEvent("CONTACTS_CHANGED", 2)
        apply(older to null)
        apply(contactsEvent("CONTACTS_CHANGED", 3) to JSONObject().put("deleted", JSONArray().put("1111111")))
        apply(older to book("1111111" to "Back"))
        assertNull(name("1111111"))
    }

    @Test fun aRetriedFirstSnapshotChunkDropsOldNamesAndKeepsLaterChunks() {
        apply(contactsEvent("CONTACTS_SNAPSHOT", 1) to book("9999999" to "Gone"))
        val first = contactsEvent("CONTACTS_SNAPSHOT", 2)
        apply(first to null)
        apply(contactsEvent("CONTACTS_SNAPSHOT", 3) to book("2222222" to "Second chunk").put("replaceAll", true).put("chunkIndex", 1))
        apply(first to book("1111111" to "First chunk").put("replaceAll", true).put("chunkIndex", 0))
        assertNull(name("9999999"))
        assertEquals("First chunk", name("1111111"))
        assertEquals("Second chunk", name("2222222"))
    }

    @Test fun nothingOlderThanAFullSnapshotComesBack() {
        val stale = contactsEvent("CONTACTS_CHANGED", 1)
        apply(stale to null)
        apply(contactsEvent("CONTACTS_SNAPSHOT", 2) to book("1111111" to "A").put("replaceAll", true).put("chunkIndex", 0))
        apply(stale to book("2222222" to "Removed since"))
        assertNull(name("2222222"))
    }

    @Test fun onEqualDatesTheLaterMessageStaysTheHead() {
        apply(created("m1", 1, 100, body = "first"), created("m2", 2, 100, body = "second"))
        assertEquals("second", conv().preview)
        apply(event("MESSAGE_STATUS_CHANGED", order = 3) to message("m1", body = "first", dateMs = 100))
        assertEquals("second", conv().preview)
        assertEquals(listOf("m1", "m2"), db.ids(OBSERVE_MESSAGES_SQL, "messageId", "conversationId" to "c1", "limit" to 9))
        apply(event("MESSAGE_UPDATED", order = 4) to message("m2", body = "second, edited", dateMs = 100))
        assertEquals("second, edited", conv().preview)
        apply(created("m3", 5, 100, body = "third"))
        apply(event("MESSAGE_STATUS_CHANGED", order = 6) to message("m1", body = "first", dateMs = 100))
        apply(event("MESSAGE_DELETED", order = 7) to JSONObject().put("messageId", "m3"))
        assertEquals("second, edited", conv().preview)
    }

    @Test fun installingAKeyAgainForgetsTheFirstWrappedCopy() {
        var wraps = 0
        val forgotten = mutableListOf<String>()
        val store = MirrorKeyStore(db, object : KeyWrapper {
            override fun wrap(raw: ByteArray) = "wrapped-${++wraps}"
            override fun unwrap(wrapped: String) = ByteArray(32)
            override fun forget(wrapped: String) { forgotten += wrapped }
        })
        repeat(2) { store.install(ContentKey(KeyKind.ACCOUNT, "k1", "READ_MESSAGES", ByteArray(32))) }
        assertEquals(listOf("wrapped-1"), forgotten)
    }

    @Test fun aDeletedConversationIsLeftOutUntilASummaryReturns() {
        apply(created("m1", 1, 100))
        apply(event("CONVERSATION_DELETED", order = 5) to JSONObject().put("conversationId", "c1"))
        assertTrue(conv().tombstone)
        apply(created("m0", 2, 50))
        assertTrue(conv().tombstone)
        assertTrue(apply(created("m2", 6, 600)).isEmpty())
        assertTrue(conv().tombstone)
        fun list() = db.ids(OBSERVE_CONVERSATIONS_SQL, "conversationId", "limit" to 9)
        fun thread() = db.ids(OBSERVE_MESSAGES_SQL, "messageId", "conversationId" to "c1", "limit" to 9)
        fun found() = db.ids(SEARCH_SQL, "conversationId", "pattern" to likePattern("hi"), "limit" to 9)
        assertEquals(emptyList<String>(), list() + thread() + found())
        assertEquals(listOf("0"), db.ids(UNREAD_TOTAL_SQL, 1))
        apply(summary(7, 600, 1))
        assertEquals(listOf("c1"), list())
        assertEquals(listOf("m0", "m1", "m2"), thread())
        assertEquals(listOf("1"), db.ids(UNREAD_TOTAL_SQL, 1))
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
        val pending = runBlocking { MirrorPage.lockedEvents(db, null, 10) }.events
        assertEquals(listOf("MESSAGE_CREATED", "THREAD_READ"), pending.map { it.type })
        apply(message to message("m1", body = "open", dateMs = 700), read to JSONObject().put("readAtMs", 10))
        assertEquals("open", conv().preview)
        assertEquals(1, conv().unreadCount)
        assertTrue(runBlocking { MirrorPage.lockedEvents(db, null, 10) }.events.isEmpty())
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
        val thread = db.ids("EXPLAIN QUERY PLAN $OBSERVE_MESSAGES_SQL", "detail", "conversationId" to "c1", "limit" to 1)
        assertTrue(thread.toString(), thread.any { "index_mirror_messages_conversationId_dateMs" in it })
    }

    @Test fun keysAreStoredWrappedAndUnwrappedByTheWrapper() {
        val forgotten = mutableListOf<String>()
        val store = MirrorKeyStore(db, object : KeyWrapper {
            override fun wrap(raw: ByteArray) = raw.reversedArray().joinToString(",")
            override fun unwrap(wrapped: String) = wrapped.split(",").map { it.toByte() }.toByteArray().reversedArray()
            override fun forget(wrapped: String) { forgotten += wrapped }
        })
        val raw = ByteArray(32) { it.toByte() }
        store.install(ContentKey(KeyKind.ACCOUNT, "k1", "READ_MESSAGES", raw.copyOf()))
        val found = store.find(KeyKind.ACCOUNT, "k1")!!
        assertArrayEquals(raw, found.raw)
        assertEquals("READ_MESSAGES", found.scope)
        assertNull(store.find(KeyKind.HISTORY, "k1"))
        val stored = db.ids("SELECT wrappedKey FROM mirror_keys", "wrappedKey")
        assertTrue(raw.joinToString(",") != stored.single())
        store.forgetCached()
        assertEquals(stored, forgotten)
    }
}

private class SqliteMirror : MirrorRows, MirrorKeyRows {
    val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    var headQueries = 0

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
        query(CONVERSATION_SQL, "conversationId" to conversationId) { it.conversation() }.firstOrNull()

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

    override suspend fun putContact(row: MirrorContact) =
        put("mirror_contacts", "normalizedPhone" to row.normalizedPhone, "displayName" to row.displayName)

    override suspend fun deleteContact(normalizedPhone: String) =
        update(DELETE_CONTACT_SQL, "normalizedPhone" to normalizedPhone)

    override suspend fun clearContacts() = update(CLEAR_CONTACTS_SQL)

    override suspend fun meta(key: String) = query(META_SQL, "key" to key) { it.getString(1) }.firstOrNull()
    override suspend fun lockedMeta(after: String, limit: Int) =
        query(LOCKED_META_SQL, "after" to after, "limit" to limit) { MirrorMeta(it.getString("key"), it.getString("value")) }
    override suspend fun putMeta(row: MirrorMeta) = put("mirror_meta", "key" to row.key, "value" to row.value)
    override suspend fun deleteMeta(key: String) = update(DELETE_META_SQL, "key" to key)

    private fun ResultSet.key() =
        MirrorKey(getString("kind"), getString("keyId"), getString("scope"), getString("wrappedKey"))

    override fun keyRow(kind: String, keyId: String) =
        query(KEY_SQL, "kind" to kind, "keyId" to keyId) { it.key() }.firstOrNull()

    override fun allKeys() = query("SELECT * FROM mirror_keys") { it.key() }

    override fun putKey(row: MirrorKey) =
        put("mirror_keys", "kind" to row.kind, "keyId" to row.keyId, "scope" to row.scope, "wrappedKey" to row.wrappedKey)
}
