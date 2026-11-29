package com.autonomousone.messages

import com.autonomousone.messages.messaging.AiProbeResult
import com.autonomousone.messages.messaging.AiSuggestion
import com.autonomousone.messages.messaging.AiSuggestionsConfig
import com.autonomousone.messages.messaging.AiSuggestionsProtocol
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.44 `app-suggestion-chips` — pure-JVM proof of the GOD AI Android contract in
 * `docs/ai-quick-suggestions.md`:
 *
 * - URL building (`<base>/api/v1/app/suggestions`, feedback `/{id}/sent`,
 *   probe `<base>/api/v1/app/probe`),
 * - probe HTTP status mapping (200/401/403/503/network/unexpected) for the
 *   Settings "Test connection" banner,
 * - no compiled-in server address: blank stays blank (v0.45 owner feedback),
 * - tolerant JSON mapping (single object AND envelope; card + needs_human),
 * - "configured" detection (enabled + token + https),
 * - token/message-text redaction (a secret must never be printable),
 * - encrypted-cache payload round-trip with strict conversation keying,
 * - v0.45b local thread context: optional `last_inbound`/`last_outbound` bodies are
 *   trimmed/capped and sent only when known (fixes stale-import card suggestions).
 *
 * No network, no Android runtime: the HTTP call itself is kept thin in
 * `AiSuggestionsClient` and is not exercised here.
 */
class AiSuggestionsProtocolTest {

    private val base = "https://evechat.rooteam.ir/god-app"
    private val suggestionId = "11111111-1111-1111-1111-111111111111"

    // ── URL building ───────────────────────────────────────────────────────────

    @Test
    fun `suggestions url appends the api path to the raw base url`() {
        assertEquals(
            "$base/api/v1/app/suggestions",
            AiSuggestionsProtocol.suggestionsUrl(base)
        )
        assertEquals(
            "$base/api/v1/app/suggestions",
            AiSuggestionsProtocol.suggestionsUrl(" https://evechat.rooteam.ir/god-app/ ")
        )
    }

    @Test
    fun `blank base url is never replaced by a compiled-in default`() {
        // v0.45: the owner rejected a prefilled server address, so the app ships with
        // NO default. Blank stays blank; "configured" is simply false until typed.
        assertEquals("", AiSuggestionsProtocol.normalizeBaseUrl("   "))
        assertEquals("", AiSuggestionsProtocol.normalizeBaseUrl(""))
        assertEquals("/api/v1/app/suggestions", AiSuggestionsProtocol.suggestionsUrl(""))
    }

    @Test
    fun `a trailing slash never doubles the path and an old stored value still loads`() {
        assertEquals(base, AiSuggestionsProtocol.normalizeBaseUrl(" $base/ "))
        assertTrue(
            AiSuggestionsConfig(
                enabled = true,
                baseUrl = AiSuggestionsProtocol.normalizeBaseUrl("$base/"),
                token = "tok"
            ).isConfigured
        )
    }

    @Test
    fun `probe url appends the dedicated probe path`() {
        assertEquals("$base/api/v1/app/probe", AiSuggestionsProtocol.probeUrl(base))
        assertEquals("$base/api/v1/app/probe", AiSuggestionsProtocol.probeUrl(" $base/ "))
        assertEquals("/api/v1/app/probe", AiSuggestionsProtocol.probeUrl(""))
        // The probe must never reuse the suggestions route (the old fake-phone probe).
        assertFalse(AiSuggestionsProtocol.probeUrl(base) == AiSuggestionsProtocol.suggestionsUrl(base))
    }

    @Test
    fun `probe status maps to the settings banner states`() {
        assertEquals(AiProbeResult.Ok, AiSuggestionsProtocol.mapProbeStatus(200))
        assertEquals(AiProbeResult.Unauthorized, AiSuggestionsProtocol.mapProbeStatus(401))
        assertEquals(AiProbeResult.Unauthorized, AiSuggestionsProtocol.mapProbeStatus(403))
        assertEquals(AiProbeResult.ServerNotConfigured, AiSuggestionsProtocol.mapProbeStatus(503))
        assertEquals(AiProbeResult.NetworkError, AiSuggestionsProtocol.mapProbeStatus(0))
        assertEquals(AiProbeResult.Unexpected(500), AiSuggestionsProtocol.mapProbeStatus(500))
        assertEquals(AiProbeResult.Unexpected(404), AiSuggestionsProtocol.mapProbeStatus(404))
        assertEquals(AiProbeResult.Unexpected(429), AiSuggestionsProtocol.mapProbeStatus(429))
    }

    @Test
    fun `feedback url encodes the suggestion id as one path segment`() {
        assertEquals(
            "$base/api/v1/app/suggestions/$suggestionId/sent",
            AiSuggestionsProtocol.feedbackUrl(base, suggestionId)
        )
        assertEquals(
            "$base/api/v1/app/suggestions/a%2Fb/sent",
            AiSuggestionsProtocol.feedbackUrl(base, "a/b")
        )
    }

    @Test
    fun `only real https urls count as configured base urls`() {
        assertTrue(AiSuggestionsProtocol.isHttpsBaseUrl(base))
        assertFalse(AiSuggestionsProtocol.isHttpsBaseUrl("http://evechat.rooteam.ir/god-app"))
        assertFalse(AiSuggestionsProtocol.isHttpsBaseUrl("ftp://evechat.rooteam.ir"))
        assertFalse(AiSuggestionsProtocol.isHttpsBaseUrl("https://"))
        assertFalse(AiSuggestionsProtocol.isHttpsBaseUrl("not a url"))
    }

    // ── request body ───────────────────────────────────────────────────────────

    @Test
    fun `body carries the phone and omits an unknown last message id`() {
        val body = JSONObject(
            AiSuggestionsProtocol.buildSuggestionsBody("+989991716454", null)
        )
        assertEquals("+989991716454", body.getString("phone"))
        assertFalse(body.has("last_message_id"))
    }

    @Test
    fun `body includes the last message id when known`() {
        val body = JSONObject(
            AiSuggestionsProtocol.buildSuggestionsBody("+989991716454", "12345")
        )
        assertEquals("12345", body.getString("last_message_id"))
    }

    @Test
    fun `body omits blank local thread context`() {
        val body = JSONObject(
            AiSuggestionsProtocol.buildSuggestionsBody(
                phone = "+989991716454",
                lastMessageId = null,
                lastInbound = null,
                lastOutbound = "   "
            )
        )
        assertFalse(body.has("last_inbound"))
        assertFalse(body.has("last_outbound"))
        assertFalse(body.has("last_message_id"))
    }

    @Test
    fun `body carries the phone's newest inbound and outbound text`() {
        // v0.45b owner bug: GOD AI's import lagged the handset, so the server answered
        // from a stale «ممنون» instead of the «بله» that was actually on the phone after
        // our renewal prompt. The local thread context is what fixes that.
        val body = JSONObject(
            AiSuggestionsProtocol.buildSuggestionsBody(
                phone = "+989991716454",
                lastMessageId = "12345",
                lastInbound = "  بله  ",
                lastOutbound = "حجم p357-09224727960 رو به اتمامه تمدید می‌فرماید؟"
            )
        )
        assertEquals("+989991716454", body.getString("phone"))
        assertEquals("12345", body.getString("last_message_id"))
        assertEquals("بله", body.getString("last_inbound"))
        assertEquals(
            "حجم p357-09224727960 رو به اتمامه تمدید می‌فرماید؟",
            body.getString("last_outbound")
        )
    }

    @Test
    fun `local context is trimmed and clipped to the backend 2000 character cap`() {
        assertEquals(2000, AiSuggestionsProtocol.MAX_CONTEXT_CHARS)
        assertNull(AiSuggestionsProtocol.localContextText("   "))
        assertNull(AiSuggestionsProtocol.localContextText(null))
        assertEquals("سلام", AiSuggestionsProtocol.localContextText(" سلام "))
        assertEquals(
            AiSuggestionsProtocol.MAX_CONTEXT_CHARS,
            AiSuggestionsProtocol.localContextText("x".repeat(5_000))!!.length
        )
        // The SMS type constants mirror Telephony.Sms values without importing Android.
        assertEquals(1, AiSuggestionsProtocol.SMS_TYPE_INBOX)
        assertEquals(2, AiSuggestionsProtocol.SMS_TYPE_SENT)
    }

    // ── response mapping ──────────────────────────────────────────────────────

    private fun response(
        needsHuman: Boolean = false,
        withCard: Boolean = true,
        includeId: Boolean = true,
        intentLabel: String = "تمدید"
    ): String {
        val obj = JSONObject()
            .put("suggestion_id", if (includeId) suggestionId else "")
            .put("text", "مشتری گرامی، برای تمدید اشتراک مبلغ را به کارت 6037-****-1234 واریز کنید")
            .put("segments", 2)
            .put("intent", JSONObject().put("code", "renewal").put("label_fa", intentLabel))
            .put("tone", "friendly")
            .put("source", "template")
            .put("needs_human", needsHuman)
            .put("human_reason", "")
            .put("generated_at", "2026-11-29T00:00:00Z")
        if (withCard) {
            obj.put(
                "card",
                JSONObject().put("id", "card-1").put("masked", "****1234").put("label", "کارت اصلی")
            )
        }
        return obj.toString()
    }

    @Test
    fun `maps the 200 suggestion object including card and intent label`() {
        val parsed = AiSuggestionsProtocol.parseSuggestionsResponse(response())
        assertEquals(1, parsed.size)
        val suggestion = parsed.first()
        assertEquals(suggestionId, suggestion.id)
        assertEquals(2, suggestion.segments)
        assertEquals("تمدید", suggestion.intentLabel)
        assertEquals("****1234", suggestion.cardMasked)
        assertFalse(suggestion.needsHuman)
        assertEquals("friendly", suggestion.tone)
        assertEquals("template", suggestion.source)
        assertTrue(suggestion.text.contains("تمدید"))
    }

    @Test
    fun `needs_human suggestions are parsed but never sendable`() {
        val parsed = AiSuggestionsProtocol.parseSuggestionsResponse(response(needsHuman = true))
        assertEquals(1, parsed.size)
        assertTrue(parsed.first().needsHuman)
        assertTrue(AiSuggestionsProtocol.sendable(parsed).isEmpty())
    }

    @Test
    fun `card is optional and a missing id drops the row`() {
        val noCard = AiSuggestionsProtocol.parseSuggestionsResponse(response(withCard = false))
        assertEquals(1, noCard.size)
        assertNull(noCard.first().cardMasked)

        val noId = AiSuggestionsProtocol.parseSuggestionsResponse(response(includeId = false))
        assertTrue(noId.isEmpty())
    }

    @Test
    fun `missing intent label falls back to the intent code`() {
        val parsed = AiSuggestionsProtocol.parseSuggestionsResponse(
            """{"suggestion_id": "s-1", "text": "سلام", "intent": {"code": "payment"}}"""
        )
        assertEquals("payment", parsed.first().intentLabel)
    }

    @Test
    fun `a suggestions envelope is accepted too`() {
        val envelope = """{"suggestions": [${response()}, {"suggestion_id": "s-2", "text": "دوم"}]}"""
        assertEquals(2, AiSuggestionsProtocol.parseSuggestionsResponse(envelope).size)
    }

    @Test
    fun `malformed and blank bodies degrade to no chips`() {
        assertTrue(AiSuggestionsProtocol.parseSuggestionsResponse("").isEmpty())
        assertTrue(AiSuggestionsProtocol.parseSuggestionsResponse("{not json").isEmpty())
        assertTrue(AiSuggestionsProtocol.parseSuggestionsResponse("[]").isEmpty())
        assertTrue(AiSuggestionsProtocol.parseSuggestionsResponse("null").isEmpty())
        assertTrue(
            AiSuggestionsProtocol.parseSuggestionsResponse("""{"suggestion_id": "s-1", "text": "   "}""")
                .isEmpty()
        )
    }

    // ── configured detection ──────────────────────────────────────────────────

    @Test
    fun `configured requires enabled plus token plus https`() {
        assertTrue(AiSuggestionsConfig(enabled = true, baseUrl = base, token = "tok").isConfigured)
        assertFalse(AiSuggestionsConfig(enabled = false, baseUrl = base, token = "tok").isConfigured)
        assertFalse(AiSuggestionsConfig(enabled = true, baseUrl = base, token = "").isConfigured)
        assertFalse(AiSuggestionsConfig(enabled = true, baseUrl = base, token = "   ").isConfigured)
        assertFalse(
            AiSuggestionsConfig(enabled = true, baseUrl = "http://insecure", token = "tok").isConfigured
        )
        assertFalse(AiSuggestionsConfig(enabled = true, baseUrl = "", token = "tok").isConfigured)
    }

    // ── secrets never printable ──────────────────────────────────────────────

    @Test
    fun `the config toString redacts the bearer token`() {
        val secret = "tok_SUPER_SECRET_123"
        val printed = AiSuggestionsConfig(enabled = true, baseUrl = base, token = secret).toString()
        assertFalse(printed.contains(secret))
        assertTrue(printed.contains("<redacted>"))
        assertTrue(printed.contains(base))
    }

    @Test
    fun `the suggestion toString never contains the message body`() {
        val suggestion = AiSuggestion(
            id = "s-1",
            text = "برای تمدید مبلغ را به کارت 6037991234567890 واریز کنید",
            segments = 2,
            cardMasked = "****7890"
        )
        val printed = suggestion.toString()
        assertFalse(printed.contains("6037991234567890"))
        assertFalse(printed.contains("تمدید"))
        assertTrue(printed.contains("hasCard=true"))
    }

    // ── encrypted-cache payload ──────────────────────────────────────────────

    @Test
    fun `cache round-trips only for the same phone and newest inbound`() {
        val suggestion = AiSuggestion(
            id = "s-1",
            text = "متن پیشنهاد",
            segments = 2,
            intentLabel = "تمدید",
            cardMasked = "****1234",
            needsHuman = false
        )
        val payload = AiSuggestionsProtocol.buildCacheBody("+989991716454", 42L, listOf(suggestion))

        val restored = AiSuggestionsProtocol.parseCache(payload, "+989991716454", 42L)
        assertEquals(1, restored.size)
        assertEquals("s-1", restored.first().id)
        assertEquals("****1234", restored.first().cardMasked)
        assertEquals("تمدید", restored.first().intentLabel)

        // Different conversation or a newer inbound: the cached chip must NOT resurface.
        assertTrue(AiSuggestionsProtocol.parseCache(payload, "+989990000000", 42L).isEmpty())
        assertTrue(AiSuggestionsProtocol.parseCache(payload, "+989991716454", 43L).isEmpty())
        assertTrue(AiSuggestionsProtocol.parseCache(payload, "+989991716454", 0L).isEmpty())
        assertTrue(AiSuggestionsProtocol.parseCache("garbage", "+989991716454", 42L).isEmpty())
        assertTrue(AiSuggestionsProtocol.parseCache(payload, "", 42L).isEmpty())
    }
}
