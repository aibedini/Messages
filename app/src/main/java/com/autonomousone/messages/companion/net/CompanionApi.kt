package com.autonomousone.messages.companion.net

import kotlinx.coroutines.withContext
import com.autonomousone.messages.gateway.GmwebServerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T> {
        /** A body can hold the device token or message data: it is never printed. */
        override fun toString() = "Ok"
    }

    /** The server itself ended the link. Nothing else may be read as that. */
    data object Revoked : ApiResult<Nothing>

    data object SnapshotRequired : ApiResult<Nothing>
    data class Http(val status: Int, val code: String?, val retryAfterMs: Long?) : ApiResult<Nothing>
    data class Network(val cause: Throwable) : ApiResult<Nothing>
}

/**
 * The server routes a linked device uses, JSON in and out. HTTPS only, redirects are never
 * followed, and the device token goes only in `Authorization: Device`, never on the pairing routes.
 */
class CompanionApi(
    baseUrl: String,
    private val token: () -> String?,
    client: OkHttpClient = sharedClient,
) {
    private val base: HttpUrl = requireNotNull(GmwebServerProfile.profileOf(baseUrl)) {
        "The server address must be an https origin"
    }.origin.toHttpUrl()

    private val client = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    // ── Pairing (anonymous) ──
    suspend fun session(body: JSONObject) = post("api/v1/pairing/session", body, authorized = false)

    suspend fun status(pairingSessionId: String, pollSecret: String) = get(
        "api/v1/pairing/status", "pairingSessionId" to pairingSessionId, "pollSecret" to pollSecret,
        authorized = false,
    )

    suspend fun challenge(pollSecret: String) =
        get("api/v1/pairing/challenge", "pollSecret" to pollSecret, authorized = false)

    suspend fun complete(body: JSONObject) = post("api/v1/pairing/complete", body, authorized = false)

    // ── Replication ──
    suspend fun sync(after: Long, limit: Int = 500) =
        get("api/v1/sync", "after" to "$after", "limit" to "$limit")

    suspend fun snapshotStart(limit: Int = 100) =
        post("api/v1/web/snapshot-v2", JSONObject().put("limit", limit))

    /** An expired or foreign snapshot is [ApiResult.SnapshotRequired]: start again. */
    suspend fun snapshotNext(token: String, cursor: String, limit: Int = 100): ApiResult<JSONObject> {
        val result = get("api/v1/web/snapshot-v2", "token" to token, "cursor" to cursor, "limit" to "$limit")
        val restart = result is ApiResult.Http &&
            (result.status == 409 || result.code == "snapshot_forbidden")
        return if (restart) ApiResult.SnapshotRequired else result
    }

    suspend fun keyring(limit: Int = 1000) = get("api/v1/linked-device/keyring", "limit" to "$limit")

    suspend fun keyGrants(after: Long, limit: Int = 1000) =
        get("api/v1/linked-device/key-grants", "after" to "$after", "limit" to "$limit")

    /** The phone's signed trust statements after a trust sequence. */
    suspend fun trustStatements(after: Long) = get("api/v1/trust/statements", "after" to "$after")

    suspend fun contactsEvents(beforeSequence: Long? = null, limit: Int = 50) = get(
        "api/v1/linked-device/contacts/events", "limit" to "$limit",
        "beforeSequence" to beforeSequence?.toString(),
    )

    suspend fun ack(cursor: Long, replicaGeneration: String, snapshotVersion: Long) = post(
        "api/v1/web/sync/ack",
        JSONObject().put("cursor", cursor).put("replicaGeneration", replicaGeneration)
            .put("snapshotVersion", snapshotVersion),
    )

    // ── The phone ──
    suspend fun telemetry() = get("api/v1/linked-device/telemetry")

    suspend fun phoneStatus() = get("api/v1/linked-device/status")

    suspend fun commandKey() = get("api/v1/linked-device/command-key")

    suspend fun createCommand(body: JSONObject) = post("api/v1/commands", body)

    suspend fun command(id: String) =
        execute { request(base.newBuilder().addPathSegments("api/v1/commands").addPathSegment(id).build(), true).get() }

    suspend fun unlink() = execute { request(url("api/v1/linked-session"), true).delete() }

    /**
     * One `Ok` of type [STREAM_OPEN] once the server has answered with the stream, then one per data
     * frame, heartbeats included. Ends after [ApiResult.Revoked] or a failure, or
     * when the server closes the stream; reconnecting is the caller's job. Cancelling the collector
     * closes the connection.
     */
    fun openSse(): Flow<ApiResult<JSONObject>> = callbackFlow {
        val call = client.newBuilder()
            .readTimeout(SSE_READ_TIMEOUT_S, TimeUnit.SECONDS)
            .build()
            .newCall(request(url("api/v1/sse"), true).header("Accept", "text/event-stream").get().build())
        launch(Dispatchers.IO) {
            try {
                call.execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful) {
                        send(failure(response))
                    } else if (body == null || body.contentType()?.subtype != "event-stream") {
                        send(ApiResult.Http(response.code, null, null))
                    } else {
                        send(ApiResult.Ok(JSONObject().put("type", STREAM_OPEN)))
                        val source = body.source()
                        while (true) {
                            val line = source.readUtf8Line() ?: break
                            if (!line.startsWith("data:")) continue
                            val frame = jsonOrNull(line.removePrefix("data:").trim()) ?: continue
                            if (frame.optString("type") == "device.revoked") {
                                send(ApiResult.Revoked)
                                break
                            }
                            send(ApiResult.Ok(frame))
                        }
                    }
                }
            } catch (e: IOException) {
                if (!call.isCanceled()) send(ApiResult.Network(e))
            }
            close()
        }
        awaitClose { call.cancel() }
    }.flowOn(Dispatchers.IO)

    private fun url(path: String, vararg query: Pair<String, String?>): HttpUrl =
        base.newBuilder().addPathSegments(path).apply {
            query.forEach { (name, value) -> if (value != null) addQueryParameter(name, value) }
        }.build()

    private fun request(url: HttpUrl, authorized: Boolean): Request.Builder =
        Request.Builder().url(url).apply {
            // A value with other characters would make OkHttp throw with the token in the message.
            val value = if (authorized) token()?.takeIf { t -> t.all { it in '!'..'~' } } else null
            if (value != null) header("Authorization", "Device $value")
        }

    private suspend fun get(path: String, vararg query: Pair<String, String?>, authorized: Boolean = true) =
        execute { request(url(path, *query), authorized).get() }

    private suspend fun post(path: String, body: JSONObject, authorized: Boolean = true) =
        execute { request(url(path), authorized).post(body.toString().toByteArray().toRequestBody(JSON)) }

    /** [builder] runs on IO: reading the token may go to the Keystore. */
    private suspend fun execute(builder: () -> Request.Builder): ApiResult<JSONObject> {
        val request = withContext(Dispatchers.IO) { builder().build() }
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(ApiResult.Network(e))

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(
                        try {
                            response.use(::result)
                        } catch (e: IOException) {
                            ApiResult.Network(e)
                        },
                    )
                }
            })
        }
    }

    private fun result(response: Response): ApiResult<JSONObject> {
        if (!response.isSuccessful) return failure(response)
        // A 200 that is not JSON is a captive portal or a proxy page, not an answer.
        val body = jsonOrNull(response.body?.string().orEmpty())
        return if (body != null) ApiResult.Ok(body) else ApiResult.Http(response.code, null, null)
    }

    private fun failure(response: Response): ApiResult<Nothing> {
        val body = jsonOrNull(response.body?.string().orEmpty())
        val code = body?.opt("error") as? String
        return when {
            response.code == 401 && code == "invalid_device_token" -> ApiResult.Revoked
            response.code == 409 && code == "snapshot_required" -> ApiResult.SnapshotRequired
            else -> {
                val seconds = response.header("Retry-After")?.toLongOrNull()
                    ?: (body?.opt("retryAfterSeconds") as? Number)?.toLong()
                ApiResult.Http(response.code, code, seconds?.times(1000))
            }
        }
    }

    private fun jsonOrNull(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    companion object {
        const val STREAM_OPEN = "stream.open"

        /** One connection pool and dispatcher for every instance. */
        private val sharedClient by lazy { OkHttpClient() }

        private val JSON = "application/json".toMediaType()

        /** The server sends a heartbeat every 20 s; three missed ones mean a dead connection. */
        private const val SSE_READ_TIMEOUT_S = 60L
    }
}
