package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.ContentKey
import com.autonomousone.messages.companion.crypto.ContentKeyLookup
import com.autonomousone.messages.companion.crypto.Decrypted
import com.autonomousone.messages.companion.crypto.EventDecryptor
import com.autonomousone.messages.companion.crypto.KeyKind
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.crypto.jsonObject
import com.autonomousone.messages.companion.crypto.safeInteger
import com.autonomousone.messages.companion.data.MirrorEvent
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.security.EventCryptoPolicy
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONArray
import org.json.JSONObject

/** The replication routes of [CompanionApi]. */
interface SyncApi {
    suspend fun sync(after: Long, limit: Int): ApiResult<JSONObject>
    suspend fun snapshotStart(limit: Int): ApiResult<JSONObject>
    suspend fun snapshotNext(token: String, cursor: String, limit: Int): ApiResult<JSONObject>
    suspend fun keyring(limit: Int): ApiResult<JSONObject>
    suspend fun keyGrants(after: Long, limit: Int): ApiResult<JSONObject>
    suspend fun contactsEvents(beforeSequence: Long?, limit: Int): ApiResult<JSONObject>
    suspend fun ack(cursor: Long, replicaGeneration: String, snapshotVersion: Long): ApiResult<JSONObject>
    suspend fun trustStatements(after: Long): ApiResult<JSONObject>
}

class CompanionSyncApi(private val api: CompanionApi) : SyncApi {
    override suspend fun sync(after: Long, limit: Int) = api.sync(after, limit)
    override suspend fun snapshotStart(limit: Int) = api.snapshotStart(limit)
    override suspend fun snapshotNext(token: String, cursor: String, limit: Int) = api.snapshotNext(token, cursor, limit)
    override suspend fun keyring(limit: Int) = api.keyring(limit)
    override suspend fun keyGrants(after: Long, limit: Int) = api.keyGrants(after, limit)
    override suspend fun contactsEvents(beforeSequence: Long?, limit: Int) = api.contactsEvents(beforeSequence, limit)
    override suspend fun ack(cursor: Long, replicaGeneration: String, snapshotVersion: Long) =
        api.ack(cursor, replicaGeneration, snapshotVersion)
    override suspend fun trustStatements(after: Long) = api.trustStatements(after)
}

/** Why a sync stopped. Deliberately no text: nothing of the phone's can end up in it. */
enum class SyncError {
    NETWORK,
    SERVER,
    /** A page that fails its checks. */
    INVALID_RESPONSE,
    /** Something this version of the app cannot read. */
    UPDATE_REQUIRED,
    /** A key grant that cannot be installed. */
    KEYS,
    STORAGE,
}

internal class SyncFailure(
    val error: SyncError,
    val retryAfterMs: Long? = null,
    val rateLimited: Boolean = false,
    /** The server refused: what this tablet may do has probably changed. */
    val forbidden: Boolean = false,
) : Exception(error.name)

internal class SyncRevoked : Exception()

internal class SnapshotNeeded : Exception()

internal fun ApiResult<JSONObject>.value(): JSONObject = when (this) {
    is ApiResult.Ok -> value
    ApiResult.Revoked -> throw SyncRevoked()
    ApiResult.SnapshotRequired -> throw SnapshotNeeded()
    is ApiResult.Http -> throw SyncFailure(
        SyncError.SERVER, retryAfterMs, rateLimited = status == 429, forbidden = status == 403,
    )
    is ApiResult.Network -> throw SyncFailure(SyncError.NETWORK)
}

internal fun requireValid(valid: Boolean) {
    if (!valid) throw SyncFailure(SyncError.INVALID_RESPONSE)
}

/** The server's JSON; anything of the wrong shape fails the whole page. */
internal object SyncWire {
    fun text(o: JSONObject, name: String): String? = (o.opt(name) as? String)?.takeIf { it.isNotEmpty() }

    fun integer(o: JSONObject, name: String): Long =
        o.safeInteger(name) ?: throw SyncFailure(SyncError.INVALID_RESPONSE)

    fun objects(o: JSONObject, name: String): List<JSONObject> {
        val array: JSONArray = o.optJSONArray(name) ?: throw SyncFailure(SyncError.INVALID_RESPONSE)
        return (0 until array.length()).map {
            array.optJSONObject(it) ?: throw SyncFailure(SyncError.INVALID_RESPONSE)
        }
    }

    fun events(o: JSONObject, name: String = "events"): List<SyncEvent> = objects(o, name).map(::event)

    private fun event(o: JSONObject) = SyncEvent(
        sequence = integer(o, "sequence"),
        eventId = required(o, "eventId"),
        type = required(o, "type"),
        aggregateId = o.opt("aggregateId") as? String,
        messageId = text(o, "messageId"),
        ciphertext = required(o, "ciphertext"),
        encoding = required(o, "encoding"),
        schemaVersion = integer(o, "schemaVersion").toInt(),
        cryptoVersion = integer(o, "cryptoVersion").toInt(),
        createdAt = integer(o, "createdAt"),
        revision = number(o, "revision"),
        sortKey = number(o, "sortKey"),
        sourceOrder = number(o, "sourceOrder") ?: 0,
    )

    fun required(o: JSONObject, name: String): String = text(o, name) ?: throw SyncFailure(SyncError.INVALID_RESPONSE)

    /** The phone's revision is a hash, so it may be negative. */
    fun number(o: JSONObject, name: String): Long? = (o.opt(name) as? Number)?.toLong()

    /**
     * A content event or key grant in a form this build cannot read stops the page before any cursor
     * moves, so an updated app can still read it. [EventDecryptor] alone cannot tell it apart.
     */
    fun requireSupported(events: List<SyncEvent>) {
        for (event in events) {
            val versions = EventCryptoPolicy.contentVersions[event.type]
                ?: EventCryptoPolicy.keyVersions[event.type] ?: continue
            if (event.schemaVersion != 1 || event.cryptoVersion !in versions ||
                event.encoding != "envelope.v${event.cryptoVersion}"
            ) {
                throw SyncFailure(SyncError.UPDATE_REQUIRED)
            }
        }
    }

    /** The device a key grant is addressed to, readable even in a version this build does not know. */
    private fun addressee(event: SyncEvent): String? = runCatching {
        jsonObject(MessageCrypto.unb64(event.ciphertext)).opt("deviceId") as? String
    }.getOrNull()

    /** The stream carries every device's grants; another device's cannot matter here. */
    fun forDevice(events: List<SyncEvent>, deviceId: String): List<SyncEvent> = events.filterNot {
        it.type in EventCryptoPolicy.keyVersions && addressee(it).let { to -> to != null && to != deviceId }
    }

    /**
     * Content events as the mirror takes them; one that cannot be trusted is left out. Each key is
     * read once per call.
     *
     * @throws SyncFailure with [SyncError.STORAGE] when the key store cannot answer: that says
     * nothing about the event, which must not be stored as locked.
     */
    fun decrypt(keys: ContentKeyLookup, events: List<SyncEvent>): List<MirrorEvent> {
        val read = HashMap<Pair<KeyKind, String>, ContentKey?>()
        var unreadable = false
        val decryptor = EventDecryptor { kind, keyId ->
            val id = kind to keyId
            if (!read.containsKey(id)) {
                read[id] = try {
                    keys.find(kind, keyId)
                } catch (e: Exception) {
                    unreadable = true
                    throw e
                }
            }
            read[id]
        }
        try {
            return events.filter { it.type in EventCryptoPolicy.contentVersions }.mapNotNull {
                val result = decryptor.decrypt(it)
                if (unreadable) throw SyncFailure(SyncError.STORAGE)
                when (result) {
                    is Decrypted.Ok -> MirrorEvent(it, result.payload)
                    is Decrypted.Locked -> MirrorEvent(it, null)
                    is Decrypted.Invalid -> null
                }
            }
        } finally {
            read.values.forEach { it?.raw?.fill(0) }
        }
    }
}
