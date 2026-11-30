package com.autonomousone.messages.messaging

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Quiet failure: [code] is a short non-secret code ("not_configured", "http_404",
 * "network", "no_phone"). The exception message is the same code — never a response
 * body, a token or a phone number — so it is safe even if an outer handler logs it.
 */
class AiSuggestionsException(val code: String) : Exception(code)

/**
 * HTTP client for the GOD AI suggestion chip feature (v0.44).
 *
 * Contract (see `docs/ai-quick-suggestions.md`):
 * - `POST <base>/api/v1/app/suggestions` with `Authorization: Bearer <token>`,
 *   body `{"phone": "...", "last_message_id"?, "last_inbound"?, "last_outbound"?}`
 *   -> 200 one suggestion. The optional inbound/outbound bodies are the phone's local
 *   thread context (v0.45b): GOD AI's SMS import can lag the handset, so the server
 *   takes the on-screen conversation as the authority for the suggested reply.
 * - `POST <base>/api/v1/app/suggestions/{id}/sent` with the same bearer, empty body —
 *   fire-and-forget feedback that marks the suggested card as used today.
 *
 * Privacy/behaviour rules baked in here:
 * - logs are CLASS-ONLY: an HTTP status / exception class name; never a body, token,
 *   message text or phone number;
 * - failures stay quiet ([Result.failure]); the conversation screen just hides the row;
 * - 8 s connect / 12 s read, bounded response read (64 KiB);
 * - HTTPS-only base URL is enforced by [AiSuggestionsPreferences.isConfigured];
 * - nothing here runs in the background: [fetch] only runs while the conversation
 *   screen is visible (debounced by the caller), and [feedback] runs once per human tap.
 */
object AiSuggestionsClient {

    private const val TAG = "AI_SUGGESTIONS"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_RESPONSE_CHARS = 65_536


    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Fetches suggestions for [phone].
     *
     * [lastMessageId] is an optional staleness hint (newest inbound provider id).
     * [lastInbound]/[lastOutbound] are the phone's own newest inbound/outbound SMS
     * bodies (v0.45b); sending them lets the server answer from what is actually in
     * the open thread even while GOD AI's SMS import lags the handset.
     *
     * @return success with ONLY sendable suggestions (needs_human rows are dropped), or
     * failure with a quiet [AiSuggestionsException]. Never throws.
     */
    suspend fun fetch(
        context: Context,
        phone: String,
        lastMessageId: Long? = null,
        lastInbound: String? = null,
        lastOutbound: String? = null
    ): Result<List<AiSuggestion>> = withContext(Dispatchers.IO) {
        try {
            val prefs = AiSuggestionsPreferences(context.applicationContext)
            if (!prefs.isConfigured) {
                return@withContext Result.failure(AiSuggestionsException("not_configured"))
            }
            if (phone.isBlank()) {
                return@withContext Result.failure(AiSuggestionsException("no_phone"))
            }
            val config = prefs.readConfig()
            val hint = lastMessageId?.takeIf { it > 0L }?.toString()
            val url = AiSuggestionsProtocol.suggestionsUrl(config.baseUrl)

            var response = postJson(
                url = url,
                bearer = config.token,
                body = AiSuggestionsProtocol.buildSuggestionsBody(
                    phone = phone,
                    lastMessageId = hint,
                    lastInbound = lastInbound,
                    lastOutbound = lastOutbound
                )
            )

            // Tolerant optional-field negotiation: an older backend can reject an optional
            // field it does not know with 400. One retry with the REQUIRED field only keeps
            // the feature alive — the backend then resolves the newest inbound itself.
            if (response.status == 400 &&
                (hint != null || !lastInbound.isNullOrBlank() || !lastOutbound.isNullOrBlank())
            ) {
                response = postJson(
                    url = url,
                    bearer = config.token,
                    body = AiSuggestionsProtocol.buildSuggestionsBody(phone, null)
                )
            }

            if (response.status != 200) {
                // Class-only log: a status is not content.
                Log.i(TAG, "fetch status=${response.status}")
                return@withContext Result.failure(AiSuggestionsException("http_${response.status}"))
            }

            val sendable = AiSuggestionsProtocol.sendable(
                AiSuggestionsProtocol.parseSuggestionsResponse(response.body)
            )
            if (sendable.isEmpty()) {
                Log.i(TAG, "fetch ok, no sendable suggestion")
                return@withContext Result.success(emptyList())
            }
            hint?.let { id -> prefs.saveCached(phone, id.toLong(), sendable) }
            Result.success(sendable)
        } catch (t: Throwable) {
            // Class name only — exception messages from URL/HTTP code can echo the URL.
            Log.i(TAG, "fetch failed ${t.javaClass.simpleName}")
            Result.failure(AiSuggestionsException("network"))
        }
    }

    /**
     * Marks a tapped suggestion as sent (card rotation bookkeeping). Fire-and-forget by
     * design: the SMS has already gone through the normal send path, and a failed
     * feedback ping must never surface an error or block the UI.
     */
    fun feedback(context: Context, suggestionId: String) {
        if (suggestionId.isBlank()) return
        val appContext = context.applicationContext
        ioScope.launch {
            try {
                val prefs = AiSuggestionsPreferences(appContext)
                if (!prefs.isConfigured) return@launch
                val config = prefs.readConfig()
                val response = postJson(
                    url = AiSuggestionsProtocol.feedbackUrl(config.baseUrl, suggestionId),
                    bearer = config.token,
                    body = null
                )
                Log.i(TAG, "feedback status=${response.status}")
            } catch (t: Throwable) {
                Log.i(TAG, "feedback failed")
            }
        }
    }

    /**
     * Settings "test connection" (v0.45): one real HTTPS POST to `/api/v1/app/probe`
     * with the usual bearer token and an empty JSON body. The server answers
     * 200 `{"ok":true,"configured":true}` for a valid token, 401 for a bad token and
     * 503 when it has no app token configured. No phone number and no conversation data
     * are sent — this is a token/route check, not a suggestions request. The status is
     * mapped by the pure [AiSuggestionsProtocol.mapProbeStatus] so JVM tests cover it.
     */
    suspend fun probe(context: Context): AiProbeResult = withContext(Dispatchers.IO) {
        try {
            val prefs = AiSuggestionsPreferences(context.applicationContext)
            if (!prefs.isConfigured) return@withContext AiProbeResult.NotConfigured
            val config = prefs.readConfig()
            val response = postJson(
                url = AiSuggestionsProtocol.probeUrl(config.baseUrl),
                bearer = config.token,
                body = "{}"
            )
            AiSuggestionsProtocol.mapProbeStatus(response.status)
        } catch (t: Throwable) {
            AiProbeResult.NetworkError
        }
    }

    /**
     * v0.49: fetches the live inbound webhook URL + HMAC secret from
     * GET <base>/api/v1/app/live-config with the same bearer token as suggestions/probe.
     *
     * The secret is used only to be written into [com.autonomousone.messages.gateway.GatewayPreferences]
     * (Keystore-encrypted there); it is never logged and never returned to the UI. 8 s connect /
     * 12 s read, the same bounded 64 KiB read as every other call, HTTPS-only base URL enforced by
     * [AiSuggestionsPreferences.isConfigured].
     *
     * @return success with a validated [AiLiveWebhookConfig] (the pure
     *   [AiLiveConfigProtocol.parse] rejects a disabled/malformed/non-HTTPS/blank-secret body), or
     *   failure with a quiet [AiSuggestionsException] code: "not_configured", "network",
     *   "http_<status>" or "invalid_config".
     */
    suspend fun fetchLiveConfig(context: Context): Result<AiLiveWebhookConfig> =
        withContext(Dispatchers.IO) {
            try {
                val prefs = AiSuggestionsPreferences(context.applicationContext)
                if (!prefs.isConfigured) {
                    return@withContext Result.failure(AiSuggestionsException("not_configured"))
                }
                val config = prefs.readConfig()
                val response = getJson(
                    url = AiLiveConfigProtocol.liveConfigUrl(config.baseUrl),
                    bearer = config.token
                )
                val failureCode = AiLiveConfigProtocol.failureCode(response.status)
                if (failureCode != null) {
                    // Class-only log: a status is not content, and the URL is never logged.
                    Log.i(TAG, "live-config status=" + response.status)
                    return@withContext Result.failure(AiSuggestionsException(failureCode))
                }
                val parsed = AiLiveConfigProtocol.parse(response.body)
                    ?: return@withContext Result.failure(
                        AiSuggestionsException("invalid_config")
                    )
                Result.success(parsed)
            } catch (t: Throwable) {
                // Class name only — exception messages from URL/HTTP code can echo the URL.
                Log.i(TAG, "live-config failed " + t.javaClass.simpleName)
                Result.failure(AiSuggestionsException("network"))
            }
        }

    private data class HttpResult(val status: Int, val body: String)

    private fun postJson(url: String, bearer: String, body: String?): HttpResult = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", "Bearer $bearer")
            connection.setRequestProperty("Accept", "application/json")
            if (body == null) {
                // Empty body: still a POST, with an explicit zero length.
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(0)
                connection.outputStream.use { }
            } else {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream: InputStream? =
                if (status in 200..299) connection.inputStream else connection.errorStream
            HttpResult(status, readBounded(stream))
        } finally {
            connection.disconnect()
        }
    } catch (t: Throwable) {
        HttpResult(0, "")
    }

    /**
     * Bounded GET for the token-only routes (v0.49 live-config). Same timeouts, no redirects, the
     * bearer in the header only; the response body is read with [readBounded].
     */
    private fun getJson(url: String, bearer: String): HttpResult = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", "Bearer " + bearer)
            connection.setRequestProperty("Accept", "application/json")
            val status = connection.responseCode
            val stream: InputStream? =
                if (status in 200..299) connection.inputStream else connection.errorStream
            HttpResult(status, readBounded(stream))
        } finally {
            connection.disconnect()
        }
    } catch (t: Throwable) {
        HttpResult(0, "")
    }

    /** Reads at most [MAX_RESPONSE_CHARS] characters; a hostile server cannot balloon memory. */
    private fun readBounded(stream: InputStream?): String {
        if (stream == null) return ""
        return try {
            stream.bufferedReader().use { reader ->
                val builder = StringBuilder()
                val buffer = CharArray(4_096)
                while (builder.length < MAX_RESPONSE_CHARS) {
                    val wanted = minOf(buffer.size, MAX_RESPONSE_CHARS - builder.length)
                    val read = reader.read(buffer, 0, wanted)
                    if (read <= 0) break
                    builder.append(buffer, 0, read)
                }
                builder.toString()
            }
        } catch (t: Throwable) {
            ""
        }
    }
}