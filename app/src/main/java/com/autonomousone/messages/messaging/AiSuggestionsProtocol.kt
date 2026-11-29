package com.autonomousone.messages.messaging

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

/**
 * One GOD AI reply suggestion, as returned by
 * `POST /api/v1/app/suggestions`.
 *
 * The phone never sends anything on its own: a suggestion is only ever sent when the
 * operator TAPS its chip, and the tap is the human approval (see
 * `docs/ai-quick-suggestions.md`).
 *
 * [toString] deliberately never contains [text]: a suggestion can carry a bank-card
 * number chosen by the backend, and this class must be safe to put in a log line or a
 * crash report by accident.
 */
data class AiSuggestion(
    /** Server suggestion id (UUID string) — required for the `/sent` feedback POST. */
    val id: String,
    /** Full SMS body to send. Tapping the chip sends exactly this text. */
    val text: String,
    /** SMS segment count the backend computed (1..2 under the current contract). */
    val segments: Int = 1,
    /** Persian intent label, e.g. "تمدید اشتراک" (empty when the backend sent no intent). */
    val intentLabel: String = "",
    /** Masked card (e.g. "****1234") when the suggestion carries one. Never the full PAN here. */
    val cardMasked: String? = null,
    /** True when GOD AI itself says a human must answer. Such a row is never shown as sendable. */
    val needsHuman: Boolean = false,
    /** Persona tone label from the backend ("friendly", "formal", ...). */
    val tone: String = "",
    /** "model" or "template" — which composer produced the text. */
    val source: String = ""
) {
    /** Safe for logs: identity/metadata only, never the message body. */
    override fun toString(): String =
        "AiSuggestion(id=${id.take(8)}, needsHuman=$needsHuman, hasCard=${cardMasked != null}, segments=$segments)"
}

/**
 * The non-secret, JVM-testable view of the GOD AI settings.
 *
 * [toString] redacts the bearer token, so a stray log/exception can never leak it.
 */
data class AiSuggestionsConfig(
    val enabled: Boolean,
    val baseUrl: String,
    val token: String
) {
    /** Configured = enabled + a token is stored + the base URL is a real https:// URL. */
    val isConfigured: Boolean
        get() = enabled && token.isNotBlank() && AiSuggestionsProtocol.isHttpsBaseUrl(baseUrl)

    override fun toString(): String =
        "AiSuggestionsConfig(enabled=$enabled, baseUrl=$baseUrl, token=${if (token.isBlank()) "<unset>" else "<redacted>"})"
}

/**
 * Result of the Settings "Test connection" probe against `POST /api/v1/app/probe`
 * (v0.45). Pure JVM so the Settings screen and the unit tests share one mapping and
 * no Android/network type leaks into the UI state.
 */
sealed class AiProbeResult {
    /** 200: the server answered and accepted the bearer token. */
    object Ok : AiProbeResult()

    /** 401/403: the server answered but rejected the token. */
    object Unauthorized : AiProbeResult()

    /** 503: the server is reachable but has no app token configured yet. */
    object ServerNotConfigured : AiProbeResult()

    /** Nothing was sent: disabled, missing token, or not an https URL. */
    object NotConfigured : AiProbeResult()

    /** DNS/TLS/timeout — status 0 from the transport. */
    object NetworkError : AiProbeResult()

    /** Any other HTTP status; shown with its code so the operator can report it. */
    data class Unexpected(val status: Int) : AiProbeResult()
}

/**
 * Pure request/response helpers for the GOD AI suggestion chip feature.
 *
 * Everything here is Android-free so it runs as plain JVM unit tests: URL building,
 * the tolerant response mapping (needs_human / card), the encrypted-cache payload
 * parser, and the body builder. The network call itself lives in
 * [AiSuggestionsClient]; nothing in this file logs.
 */
object AiSuggestionsProtocol {

    /**
     * v0.45: there is deliberately NO compiled-in server address. The address is
     * user configuration typed in Settings (the owner explicitly rejected a
     * prefilled value); [normalizeBaseUrl] therefore keeps blank as blank. A value
     * already stored by v3.11.20 still loads unchanged.
     */
    private const val SUGGESTIONS_PATH = "/api/v1/app/suggestions"
    private const val PROBE_PATH = "/api/v1/app/probe"

    /** `Telephony.Sms.MESSAGE_TYPE_INBOX` without importing Android Telephony. */
    const val SMS_TYPE_INBOX = 1

    /**
     * `Telephony.Sms.MESSAGE_TYPE_SENT` (outbound) without importing Android Telephony.
     * v0.45b: used to pick the phone's newest outbound body as local thread context.
     */
    const val SMS_TYPE_SENT = 2

    /**
     * Backend cap for each local-context string (`last_inbound`/`last_outbound`): 2000
     * characters. A longer body is clipped here so a hint can never turn into a 400.
     */
    const val MAX_CONTEXT_CHARS = 2000

    /**
     * Trims and drops trailing slashes. A blank value stays blank — there is no
     * prefilled server address any more (v0.45 owner feedback). Callers that need a
     * usable URL must check [isHttpsBaseUrl] first, which a blank value fails.
     *
     * Normalising on the way IN (and on every read) means a pasted trailing slash can
     * never produce `//api/v1/...`, which nginx would 404.
     */
    fun normalizeBaseUrl(raw: String): String = raw.trim().trimEnd('/')

    /** HTTPS-only, with a non-empty host. Anything else is rejected, never silently used. */
    fun isHttpsBaseUrl(raw: String): Boolean {
        val value = raw.trim()
        if (!value.startsWith("https://", ignoreCase = true)) return false
        return try {
            val uri = URI(value)
            !uri.host.isNullOrBlank()
        } catch (e: Exception) {
            false
        }
    }

    fun suggestionsUrl(baseUrl: String): String = normalizeBaseUrl(baseUrl) + SUGGESTIONS_PATH

    /**
     * `POST .../api/v1/app/probe` — the v0.45 Settings "test connection" route.
     * Same bearer token as the suggestions routes, empty JSON body, no phone and no
     * conversation data. The old fake-phone suggestions probe is gone.
     */
    fun probeUrl(baseUrl: String): String = normalizeBaseUrl(baseUrl) + PROBE_PATH

    /**
     * Pure status mapping for the probe response, unit-tested on the JVM:
     * 200 = reachable + bearer accepted; 401/403 = token rejected; 503 = the server
     * has no app token configured; 0 = transport failure; anything else = unexpected.
     */
    fun mapProbeStatus(status: Int): AiProbeResult = when (status) {
        0 -> AiProbeResult.NetworkError
        200 -> AiProbeResult.Ok
        401, 403 -> AiProbeResult.Unauthorized
        503 -> AiProbeResult.ServerNotConfigured
        else -> AiProbeResult.Unexpected(status)
    }

    /** `POST .../suggestions/{id}/sent` — the feedback ping after a tap. */
    fun feedbackUrl(baseUrl: String, suggestionId: String): String =
        suggestionsUrl(baseUrl) + "/" + encodePathSegment(suggestionId) + "/sent"

    /** Percent-encodes one PATH segment (a suggestion id must never change the route). */
    fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    /**
     * Request body for `POST .../suggestions`.
     *
     * [phone] is required. Every other field is an optional hint and is omitted when
     * unknown/blank:
     *  - [lastMessageId]: provider message id (string form) of the newest inbound;
     *  - [lastInbound]/[lastOutbound]: the phone's own newest inbound/outbound SMS
     *    bodies (v0.45b). GOD AI's SMS import can lag the handset, so the server uses
     *    this local thread context as the authority for the reply when present — a bare
     *    «بله» after our renewal prompt must get the renewal/payment-card reply, not a
     *    thank-you built from a stale imported inbound.
     *
     * Both context strings are trimmed and clipped to [MAX_CONTEXT_CHARS], matching the
     * backend's 2000-character cap, so a very long SMS cannot turn a hint into a 400.
     */
    fun buildSuggestionsBody(
        phone: String,
        lastMessageId: String?,
        lastInbound: String? = null,
        lastOutbound: String? = null
    ): String =
        JSONObject().apply {
            put("phone", phone)
            if (!lastMessageId.isNullOrBlank()) put("last_message_id", lastMessageId)
            localContextText(lastInbound)?.let { put("last_inbound", it) }
            localContextText(lastOutbound)?.let { put("last_outbound", it) }
        }.toString()

    /**
     * Normalises one local-context string for the request body: trimmed, clipped to
     * [MAX_CONTEXT_CHARS], and null when blank (blank means "not known" and is never
     * sent). Pure/JVM so the exact rule is unit-tested.
     */
    fun localContextText(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CONTEXT_CHARS)

    /**
     * Tolerant response mapping. The contract returns ONE suggestion object, but this
     * also accepts a `{ "suggestions": [...] }` envelope and ignores anything it does
     * not understand: a malformed/partial body must degrade to "no chips", never crash
     * the conversation screen.
     *
     * Suggestions without an id or without text are dropped (an id is required for the
     * feedback POST; blank text cannot be sent).
     */
    fun parseSuggestionsResponse(body: String): List<AiSuggestion> {
        if (body.isBlank()) return emptyList()
        return try {
            val root = JSONObject(body)
            val envelope = root.optJSONArray("suggestions")
            when {
                envelope != null ->
                    (0 until envelope.length()).mapNotNull { i -> parseSuggestion(envelope.optJSONObject(i)) }
                root.has("text") || root.has("suggestion_id") -> listOfNotNull(parseSuggestion(root))
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * The subset of [suggestions] that may be shown as a tappable chip: never a
     * needs_human suggestion (GOD AI itself abstained; a human must answer) and never
     * an empty body.
     */
    fun sendable(suggestions: List<AiSuggestion>): List<AiSuggestion> =
        suggestions.filter { !it.needsHuman && it.text.isNotBlank() }

    /** Serialises one suggestion for the encrypted local cache. */
    fun toJson(suggestion: AiSuggestion): JSONObject =
        JSONObject().apply {
            put("id", suggestion.id)
            put("text", suggestion.text)
            put("segments", suggestion.segments)
            put("intentLabel", suggestion.intentLabel)
            put("needsHuman", suggestion.needsHuman)
            put("tone", suggestion.tone)
            put("source", suggestion.source)
            if (suggestion.cardMasked != null) put("cardMasked", suggestion.cardMasked)
        }

    /**
     * Reads the encrypted "last suggestion" cache, but ONLY when it belongs to exactly
     * this conversation and this newest inbound. Any mismatch or malformed payload
     * returns an empty list, so a cached chip can never be sent to the wrong contact.
     */
    fun parseCache(json: String, phone: String, lastInboundId: Long): List<AiSuggestion> {
        if (json.isBlank() || phone.isBlank() || lastInboundId <= 0L) return emptyList()
        return try {
            val root = JSONObject(json)
            if (root.optString("phone") != phone) return emptyList()
            if (root.optLong("lastInboundId", -1L) != lastInboundId) return emptyList()
            val items = root.optJSONArray("items") ?: JSONArray()
            (0 until items.length()).mapNotNull { i ->
                val item = items.optJSONObject(i) ?: return@mapNotNull null
                val id = item.optString("id")
                val text = item.optString("text")
                if (id.isBlank() || text.isBlank()) return@mapNotNull null
                AiSuggestion(
                    id = id,
                    text = text,
                    segments = item.optInt("segments", 1).coerceAtLeast(1),
                    intentLabel = item.optString("intentLabel"),
                    cardMasked = item.optString("cardMasked").takeIf { it.isNotBlank() },
                    needsHuman = item.optBoolean("needsHuman", false),
                    tone = item.optString("tone"),
                    source = item.optString("source")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Cache payload shape; mirrored by [parseCache]. */
    fun buildCacheBody(
        phone: String,
        lastInboundId: Long,
        suggestions: List<AiSuggestion>
    ): String =
        JSONObject().apply {
            put("phone", phone)
            put("lastInboundId", lastInboundId)
            put("items", JSONArray().also { arr -> suggestions.forEach { arr.put(toJson(it)) } })
        }.toString()

    private fun parseSuggestion(obj: JSONObject?): AiSuggestion? {
        if (obj == null) return null
        val text = obj.optString("text").trim()
        if (text.isEmpty()) return null
        val id = obj.optString("suggestion_id").ifBlank { obj.optString("id") }
        if (id.isBlank()) return null
        val intent = obj.optJSONObject("intent")
        val card = obj.optJSONObject("card")
        val cardMasked = card
            ?.optString("masked")
            ?.takeIf { it.isNotBlank() }
            ?: card?.optString("label")?.takeIf { it.isNotBlank() }
        return AiSuggestion(
            id = id,
            text = text,
            segments = obj.optInt("segments", 1).coerceAtLeast(1),
            intentLabel = intent?.optString("label_fa").orEmpty().ifBlank {
                intent?.optString("code").orEmpty()
            },
            cardMasked = cardMasked,
            needsHuman = obj.optBoolean("needs_human", false),
            tone = obj.optString("tone"),
            source = obj.optString("source")
        )
    }
}
