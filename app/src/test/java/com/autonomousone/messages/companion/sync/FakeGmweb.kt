package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** The phone's side: events encrypted with the phone's own primitives. */
/** [keys] names the message keys, so that another one's events stay locked for this tablet. */
internal class FakePhone(private val keys: String = "1") {
    val tablet = CryptoFixtures.Tablet()
    private val history = MessageCrypto.randomKey()
    private val account = MessageCrypto.randomKey()
    var sequence = 0L

    fun historyGrant() = tablet.history(history).at("g-history")

    /** This phone's message keys, granted to another tablet's [to]. */
    fun grantsFor(to: CryptoFixtures.Tablet) = listOf(
        to.history(history, keyId = "history-$keys").at("g-history"),
        to.keyring(account, keyId = "key-$keys").at("g-account"),
    )
    fun accountGrant() = tablet.keyring(account).at("g-account")

    private val book = MessageCrypto.randomKey()

    fun contactsGrant() = tablet.keyring(book, keyId = "key-contacts", domain = "CONTACTS_READ").at("g-contacts")

    fun historyGrantAt(trustSequence: Long, keyId: String) =
        tablet.history(MessageCrypto.randomKey(), trustSequence, keyId = keyId).at("g-$keyId")

    /** The statement the phone signs when "Manage" changes this tablet's access, as GMweb lists it. */
    fun accessChange(trustSequence: Long, vararg capabilities: String, device: String = CryptoFixtures.DEVICE): JSONObject {
        val payload = JSONObject()
            .put("version", 1).put("accountId", "default").put("statementId", "st-$trustSequence")
            .put("operation", "DEVICE_CAPABILITIES_CHANGED").put("deviceId", device)
            .put("trustSequence", trustSequence).put("capabilities", JSONArray(capabilities.toList()))
            .put("historyGrant", "FULL_HISTORY").put("issuedAt", trustSequence)
        payload.put("rootSignature", tablet.signStatement(payload))
        return JSONObject().put("trustSequence", trustSequence).put("payload", payload)
    }

    fun spareGrant(n: Int) = tablet.keyring(MessageCrypto.randomKey(), keyId = "spare-$n").at("g-spare")

    /** One chunk of a phone book, sealed as `ContactsSyncPublisher` does. */
    fun contacts(
        type: String,
        snapshotId: String,
        index: Int,
        count: Int,
        vararg entries: Pair<String, String>,
    ): SyncEvent {
        val seq = ++sequence
        val id = "c$seq"
        val payload = JSONObject().put("snapshotId", snapshotId).put("chunkIndex", index).put("chunkCount", count)
            .put("replaceAll", type == "CONTACTS_SNAPSHOT")
            .put("contacts", JSONArray(entries.map { JSONObject().put("normalizedPhone", it.first).put("displayName", it.second) }))
        val envelope = MessageCrypto.encryptMessageV2(
            book, "key-contacts", "CONTACTS_READ", id, type, "contacts", payload.toString().toByteArray(),
        )
        return SyncEvent(
            sequence = seq, eventId = id, type = type, aggregateId = "contacts", messageId = null,
            ciphertext = MessageCrypto.b64(envelope), encoding = "envelope.v2", schemaVersion = 1,
            cryptoVersion = 2, createdAt = seq, revision = null, sortKey = null,
        )
    }

    private fun SyncEvent.at(id: String): SyncEvent {
        val next = ++this@FakePhone.sequence
        return copy(sequence = next, eventId = "$id-$next", aggregateId = null)
    }

    fun event(type: String, payload: JSONObject, conversation: String = "c1", messageId: String? = null): SyncEvent {
        val seq = ++sequence
        val id = "e$seq"
        val envelope = MessageCrypto.encryptMessageV3(
            history, "history-$keys", account, "key-$keys", id, type, conversation, payload.toString().toByteArray(),
        )
        return SyncEvent(
            sequence = seq, eventId = id, type = type, aggregateId = conversation, messageId = messageId,
            ciphertext = MessageCrypto.b64(envelope), encoding = "envelope.v3", schemaVersion = 1,
            cryptoVersion = 3, createdAt = seq, revision = 1, sortKey = seq, sourceOrder = seq,
        )
    }

    fun message(
        id: String,
        dateMs: Long,
        body: String = "body-$id",
        conversation: String = "c1",
        read: Boolean = false,
    ) = event(
        "MESSAGE_CREATED",
        JSONObject().put("messageId", id).put("direction", "in").put("body", body).put("dateMs", dateMs)
            .put("status", -1).put("address", "+989121234567").put("read", read),
        conversation, id,
    )

    fun summary(lastAt: Long, unread: Int, conversation: String = "c1") = event(
        "CONVERSATION_UPSERTED",
        JSONObject().put("address", "+989121234567").put("lastMessagePreview", "p").put("lastMessageAt", lastAt)
            .put("unreadCount", unread),
        conversation,
    )
}

/** The server routes the engine uses, in memory. */
internal class FakeGmweb : SyncApi {
    val events = mutableListOf<SyncEvent>()
    val keyring = mutableListOf<SyncEvent>()
    val grants = mutableListOf<SyncEvent>()
    val contacts = mutableListOf<SyncEvent>()
    /** Snapshot rows in server order, without positions. */
    val rows = mutableListOf<JSONObject>()
    var baseline = 0L
    var generation = "gen-1"
    var contactPageSize = 100
    var snapshotPageSize = 100
    var deltaPageSize = 500
    /** Appended on the engine's thread while a test reads it. */
    val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
    var starts = 0

    /** A non-null answer replaces the real one; the argument is the call as logged. */
    var intercept: suspend (String) -> ApiResult<JSONObject>? = { null }

    private suspend fun answer(call: String, real: () -> JSONObject): ApiResult<JSONObject> {
        calls += call
        return intercept(call) ?: ApiResult.Ok(real())
    }

    override suspend fun sync(after: Long, limit: Int) = answer("sync $after") {
        val rest = events.filter { it.sequence > after }
        page(rest.take(deltaPageSize), after, rest.size > deltaPageSize)
            .put("replicaGeneration", generation).put("snapshotVersion", 1)
    }

    override suspend fun snapshotStart(limit: Int) = answer("start") {
        starts++
        snapshot(0)
    }

    override suspend fun snapshotNext(token: String, cursor: String, limit: Int): ApiResult<JSONObject> {
        val position = String(Base64.getUrlDecoder().decode(cursor)).toInt()
        return answer("next $position") { snapshot(position) }
    }

    override suspend fun keyring(limit: Int) = answer("keyring") { page(keyring, 0, false) }

    override suspend fun keyGrants(after: Long, limit: Int) = answer("grants $after") {
        page(grants.filter { it.sequence > after }, after, false)
    }

    /** [contacts] is the whole event log here; a snapshot carries only its last chunk and what follows. */
    override suspend fun contactsEvents(beforeSequence: Long?, limit: Int) = answer("contacts $beforeSequence") {
        val older = contacts.filter { beforeSequence == null || it.sequence < beforeSequence }
            .sortedByDescending { it.sequence }
        val page = older.take(contactPageSize)
        JSONObject().put("events", JSONArray(page.map(::json)))
            .put("nextBeforeSequence", page.lastOrNull()?.sequence ?: JSONObject.NULL)
            .put("hasMore", older.size > page.size)
    }

    /** What GMweb relays of the phone's signed trust statements. */
    val statements = mutableListOf<JSONObject>()

    override suspend fun trustStatements(after: Long) = answer("statements $after") {
        JSONObject().put("statements", JSONArray(statements.filter { it.getLong("trustSequence") > after }))
    }

    override suspend fun ack(cursor: Long, replicaGeneration: String, snapshotVersion: Long) =
        answer("ack $cursor") { JSONObject().put("ok", true) }

    private fun snapshot(from: Int): JSONObject {
        val slice = rows.drop(from).take(snapshotPageSize)
        val end = from + slice.size
        val more = end < rows.size
        return JSONObject()
            .put("token", "token-$starts").put("replicaGeneration", generation).put("snapshotVersion", 1)
            .put("baselineSequence", baseline).put("expiresAt", 1)
            .put("contactEvents", JSONArray(if (from == 0) bootstrapContacts().map(::json) else emptyList<JSONObject>()))
            .put("rows", JSONArray(slice.mapIndexed { i, row -> JSONObject(row.toString()).put("position", from + i + 1) }))
            .put("nextCursor", if (more) Base64.getUrlEncoder().withoutPadding().encodeToString("$end".toByteArray()) else JSONObject.NULL)
            .put("hasMore", more)
    }

    private fun bootstrapContacts(): List<SyncEvent> {
        val since = contacts.filter { it.type == "CONTACTS_SNAPSHOT" }.maxOfOrNull { it.sequence } ?: 0
        return contacts.filter { it.sequence >= since }
    }

    private fun page(found: List<SyncEvent>, after: Long, more: Boolean) = JSONObject()
        .put("events", JSONArray(found.map(::json)))
        .put("nextCursor", found.lastOrNull()?.sequence ?: after)
        .put("hasMore", more)

    fun json(event: SyncEvent): JSONObject = with(event) {
        JSONObject().put("sequence", sequence).put("eventId", eventId).put("type", type)
            .put("aggregateId", aggregateId ?: JSONObject.NULL).put("messageId", messageId ?: JSONObject.NULL)
            .put("ciphertext", ciphertext).put("encoding", encoding).put("schemaVersion", schemaVersion)
            .put("cryptoVersion", cryptoVersion).put("createdAt", createdAt)
            .put("revision", revision).put("sortKey", sortKey).put("sourceOrder", sourceOrder)
    }

    /** Puts an event into the state tables a snapshot is cut from. */
    fun row(event: SyncEvent) {
        val message = event.messageId != null
        rows += JSONObject()
            .put("kind", if (message) "message" else "conversation")
            .put("conversationId", event.aggregateId).put("messageId", event.messageId ?: JSONObject.NULL)
            .put("type", if (message) event.type else JSONObject.NULL)
            .put("tombstone", event.type.endsWith("DELETED"))
            .put("revision", event.revision).put("sortKey", event.sortKey).put("sourceOrder", event.sourceOrder)
            .put("envelope", event.ciphertext).put("encoding", event.encoding)
            .put("schemaVersion", event.schemaVersion).put("cryptoVersion", event.cryptoVersion)
            .put("lastServerSequence", event.sequence)
        baseline = maxOf(baseline, event.sequence)
    }
}
