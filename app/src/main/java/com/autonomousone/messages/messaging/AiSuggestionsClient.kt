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
 *   body `{"phone": "...", "last_message_id"?}` -> 200 one suggestion.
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

    /**
     * Reserved test number for the "test connection" button. It matches no real
     * conversation, so the server answers "no conversation" — proving TLS, the route
     * and the bearer token without touching any customer data. No SMS is ever sent.
     */
    private const val PROBE_PHONE = "+10000000000"

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Outcome of the Settings "test connection" probe. */
    sealed class ProbeResult {
        /** Server answered as expected (auth accepted; no conversation for the test number). */
        object Ok : ProbeResult()
        /** Server reachable but the bearer token was rejected. */
        object Unauthorized : ProbeResult()
        /** Not enabled / no token / non-https URL — nothing was sent. */
        object NotConfigured : ProbeResult()
        /** DNS/TLS/timeout. */
        object NetworkError : ProbeResult()
        /** Server answered, but with a status we did not expect. */
        data class Unexpected(val status: Int) : ProbeResult()
    }

    /**
     * Fetches suggestions for [phone], using [lastMessageId] only as a staleness hint.
     *
     * @return success with ONLY sendable suggestions (needs_human rows are dropped), or
     * failure with a quiet [AiSuggestionsException]. Never throws.
     */
    suspend fun fetch(
        context: Context,
        phone: String,
        lastMessageId: Long? = null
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
                body = AiSuggestionsProtocol.buildSuggestionsBody(phone, hint)
            )

            // Tolerant optional-hint negotiation: if the backend's last_message_id has a
            // different JSON type, it answers 400. One retry WITHOUT the optional hint keeps
            // the feature alive either way — the backend resolves the newest inbound itself.
            if (response.status == 400 && hint != null) {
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
     * Settings "test connection": one real HTTPS request to the suggestions route with a
     * reserved test number. It proves reachability + token acceptance; it sends no SMS and
     * carries no customer data. (The backend has no dedicated health route for the app.)
     */
    suspend fun probe(context: Context): ProbeResult = withContext(Dispatchers.IO) {
        try {
            val prefs = AiSuggestionsPreferences(context.applicationContext)
            if (!prefs.isConfigured) return@withContext ProbeResult.NotConfigured
            val config = prefs.readConfig()
            val response = postJson(
                url = AiSuggestionsProtocol.suggestionsUrl(config.baseUrl),
                bearer = config.token,
                body = AiSuggestionsProtocol.buildSuggestionsBody(PROBE_PHONE, null)
            )
            when {
                response.status == 0 -> ProbeResult.NetworkError
                // 400 (invalid test phone) is proof the server answered the app
                // contract AFTER accepting the bearer token, so the test is a pass.
                response.status == 200 || response.status == 400 ||
                    response.status == 404 || response.status == 409 ||
                    response.status == 429 -> ProbeResult.Ok
                response.status == 401 || response.status == 403 -> ProbeResult.Unauthorized
                else -> ProbeResult.Unexpected(response.status)
            }
        } catch (t: Throwable) {
            ProbeResult.NetworkError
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
