package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** The phone's side: events encrypted with the phone's own primitives. */
internal class FakePhone {
    val tablet = CryptoFixtures.Tablet()
    private val history = MessageCrypto.randomKey()
    private val account = MessageCrypto.randomKey()
    var sequence = 0L

    fun historyGrant() = tablet.history(history).at("g-history")
    fun accountGrant() = tablet.keyring(account).at("g-account")

    private fun SyncEvent.at(id: String): SyncEvent {
        val next = ++this@FakePhone.sequence
        return copy(sequence = next, eventId = "$id-$next", aggregateId = null)
    }

    fun event(type: String, payload: JSONObject, conversation: String = "c1", messageId: String? = null): SyncEvent {
        val seq = ++sequence
        val id = "e$seq"
        val envelope = MessageCrypto.encryptMessageV3(
            history, "history-1", account, "key-1", id, type, conversation, payload.toString().toByteArray(),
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
    var snapshotPageSize = 100
    var deltaPageSize = 500
    val calls = mutableListOf<String>()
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

    override suspend fun ack(cursor: Long, replicaGeneration: String, snapshotVersion: Long) =
        answer("ack $cursor") { JSONObject().put("ok", true) }

    private fun snapshot(from: Int): JSONObject {
        val slice = rows.drop(from).take(snapshotPageSize)
        val end = from + slice.size
        val more = end < rows.size
        return JSONObject()
            .put("token", "token-$starts").put("replicaGeneration", generation).put("snapshotVersion", 1)
            .put("baselineSequence", baseline).put("expiresAt", 1)
            .put("contactEvents", JSONArray(if (from == 0) contacts.map(::json) else emptyList<JSONObject>()))
            .put("rows", JSONArray(slice.mapIndexed { i, row -> JSONObject(row.toString()).put("position", from + i + 1) }))
            .put("nextCursor", if (more) Base64.getUrlEncoder().withoutPadding().encodeToString("$end".toByteArray()) else JSONObject.NULL)
            .put("hasMore", more)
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
