package com.autonomousone.messages

import com.autonomousone.messages.gateway.PerMinuteRateLimiter
import com.autonomousone.messages.gateway.WebhookDispatchPolicy
import com.autonomousone.messages.gateway.WebhookPayload
import com.autonomousone.messages.model.Sms
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.41 `messages-live-webhook-v1` — pure-JVM proof of the webhook hardening
 * contract in `docs/live-webhook-ai.md`.
 *
 * These are the decisions taken before a single byte leaves the phone, so they
 * are extracted into Android-free functions and tested here; the HTTP POST
 * itself keeps the pre-existing best-effort behaviour and is unchanged.
 */
class WebhookPolicyTest {

    private fun sms(
        threadId: Long = 7L,
        sender: String = "+15550000001",
        message: String = "hello",
        date: Long = 1_700_000_000_000L,
    ) = Sms(
        id = 42L,
        threadId = threadId,
        sender = sender,
        message = message,
        date = date,
        unread = true,
        type = 1,
    )

    // ── HIDE/archive ──

    @Test
    fun `archived thread is skipped with a code-only reason`() {
        assertEquals(
            WebhookDispatchPolicy.Skip.ARCHIVED,
            WebhookDispatchPolicy.eventSkip(archived = true, hiddenFromWeb = false, messageLength = 11),
        )
        assertEquals("webhook_skipped_archived", WebhookDispatchPolicy.Skip.ARCHIVED.code)
    }

    @Test
    fun `non-archived thread passes the event gate`() {
        assertNull(WebhookDispatchPolicy.eventSkip(archived = false, hiddenFromWeb = false, messageLength = 11))
    }

    // ── existing consent / HTTPS gates stay ──

    @Test
    fun `consent and gateway-enabled are both required`() {
        assertEquals(
            WebhookDispatchPolicy.Skip.CONSENT_OR_GATEWAY_DISABLED,
            WebhookDispatchPolicy.configurationSkip(
                hasConsentAndEnabled = false,
                webhookUrl = "https://example.test/hook",
            ),
        )
        assertNull(
            WebhookDispatchPolicy.configurationSkip(
                hasConsentAndEnabled = true,
                webhookUrl = "https://example.test/hook",
            ),
        )
    }

    @Test
    fun `blank and non-HTTPS URLs are skipped`() {
        assertEquals(
            WebhookDispatchPolicy.Skip.URL_BLANK,
            WebhookDispatchPolicy.configurationSkip(true, "   "),
        )
        assertEquals(
            WebhookDispatchPolicy.Skip.URL_NOT_HTTPS,
            WebhookDispatchPolicy.configurationSkip(true, "http://example.test/hook"),
        )
        assertEquals(
            WebhookDispatchPolicy.Skip.URL_NOT_HTTPS,
            WebhookDispatchPolicy.configurationSkip(true, "ftp://example.test/hook"),
        )
    }

    // ── message length boundary (drop, never truncate) ──

    @Test
    fun `max length is a drop boundary and never truncates`() {
        val max = WebhookDispatchPolicy.MAX_MESSAGE_CHARS
        assertEquals(8_000, max)
        assertNull(WebhookDispatchPolicy.eventSkip(archived = false, hiddenFromWeb = false, messageLength = max))
        assertEquals(
            WebhookDispatchPolicy.Skip.MESSAGE_TOO_LONG,
            WebhookDispatchPolicy.eventSkip(archived = false, hiddenFromWeb = false, messageLength = max + 1),
        )
        assertEquals("webhook_skipped_too_long", WebhookDispatchPolicy.Skip.MESSAGE_TOO_LONG.code)
    }

    // ── per-minute rate cap ──

    @Test
    fun `at most sixty posts are admitted per fixed minute window`() {
        assertEquals(60, WebhookDispatchPolicy.MAX_POSTS_PER_MINUTE)
        val limiter = PerMinuteRateLimiter()
        val start = 5_000_000L
        repeat(60) { index ->
            assertTrue("post ${index + 1} should fit", limiter.tryAcquire(start + index))
        }
        assertFalse(
            "61st post in the same window must be dropped",
            limiter.tryAcquire(start + 59),
        )
    }

    @Test
    fun `window resets after a minute and survives a backward clock jump`() {
        val limiter = PerMinuteRateLimiter(maxPostsPerWindow = 2, windowMs = 1_000L)
        assertTrue(limiter.tryAcquire(0L))
        assertTrue(limiter.tryAcquire(1L))
        assertFalse(limiter.tryAcquire(2L))
        assertTrue(limiter.tryAcquire(1_000L)) // window elapsed since t=0
        assertTrue(limiter.tryAcquire(500L)) // clock jumped backwards: reset, not wedged
    }

    // ── payload: additive-only keys, existing values unchanged ──

    @Test
    fun `payload keeps the legacy keys and adds archived false`() {
        val json = WebhookPayload.build(sms(threadId = 7L), archived = false)
        assertEquals(
            setOf("event", "sender", "message", "timestamp", "threadId", "archived"),
            json.keys().asSequence().toSet(),
        )
        assertEquals("sms_received", json.getString("event"))
        assertEquals("+15550000001", json.getString("sender"))
        assertEquals("hello", json.getString("message"))
        assertEquals(1_700_000_000_000L, json.getLong("timestamp"))
        assertEquals(7L, json.getLong("threadId"))
        assertFalse(json.getBoolean("archived"))
    }

    // ── v0.48 HIDE-FROM-WEB is absolute ──

    @Test
    fun `hidden-from-web thread is skipped exactly like archived with a code-only reason`() {
        assertEquals(
            WebhookDispatchPolicy.Skip.HIDDEN_FROM_WEB,
            WebhookDispatchPolicy.eventSkip(
                archived = false,
                hiddenFromWeb = true,
                messageLength = 11,
            ),
        )
        assertEquals(
            "webhook_skipped_hidden_from_web",
            WebhookDispatchPolicy.Skip.HIDDEN_FROM_WEB.code,
        )
        // A normal, non-hidden message still passes.
        assertNull(
            WebhookDispatchPolicy.eventSkip(
                archived = false,
                hiddenFromWeb = false,
                messageLength = 11,
            ),
        )
    }

    @Test
    fun `archive wins before hide-from-web and both win before length`() {
        assertEquals(
            WebhookDispatchPolicy.Skip.ARCHIVED,
            WebhookDispatchPolicy.eventSkip(
                archived = true,
                hiddenFromWeb = true,
                messageLength = WebhookDispatchPolicy.MAX_MESSAGE_CHARS + 1,
            ),
        )
        assertEquals(
            WebhookDispatchPolicy.Skip.HIDDEN_FROM_WEB,
            WebhookDispatchPolicy.eventSkip(
                archived = false,
                hiddenFromWeb = true,
                messageLength = WebhookDispatchPolicy.MAX_MESSAGE_CHARS + 1,
            ),
        )
    }

    @Test
    fun `visibility payload is exactly event phone timestamp and never message content`() {
        val hidden = WebhookPayload.buildVisibility(
            phone = "+989121234567",
            hidden = true,
            timestamp = 1_700_000_000_000L,
        )
        assertEquals(
            setOf("event", "phone", "timestamp"),
            hidden.keys().asSequence().toSet(),
        )
        assertEquals(WebhookPayload.CONVERSATION_HIDDEN, hidden.getString("event"))
        assertEquals("+989121234567", hidden.getString("phone"))
        assertEquals(1_700_000_000_000L, hidden.getLong("timestamp"))
        assertFalse(hidden.has("message"))
        assertFalse(hidden.has("threadId"))
        assertFalse(hidden.has("archived"))

        val shown = WebhookPayload.buildVisibility(
            phone = "+989121234567",
            hidden = false,
            timestamp = 1_700_000_000_001L,
        )
        assertEquals(WebhookPayload.CONVERSATION_SHOWN, shown.getString("event"))
    }

    @Test
    fun `visibility event kinds are the stable wire contract`() {
        assertEquals("conversation_hidden", WebhookPayload.CONVERSATION_HIDDEN)
        assertEquals("conversation_shown", WebhookPayload.CONVERSATION_SHOWN)
        assertEquals(
            WebhookPayload.CONVERSATION_HIDDEN,
            WebhookPayload.visibilityEvent(hidden = true),
        )
        assertEquals(
            WebhookPayload.CONVERSATION_SHOWN,
            WebhookPayload.visibilityEvent(hidden = false),
        )
    }

    @Test
    fun `blank visibility address is never sent and existing gates still apply`() {
        assertFalse(WebhookDispatchPolicy.visibilityAddressUsable("   "))
        assertTrue(WebhookDispatchPolicy.visibilityAddressUsable("+989121234567"))
        // The visibility POST reuses the consent/URL/HTTPS gates unchanged.
        assertEquals(
            WebhookDispatchPolicy.Skip.CONSENT_OR_GATEWAY_DISABLED,
            WebhookDispatchPolicy.configurationSkip(false, "https://example.test/hook"),
        )
        assertEquals(
            WebhookDispatchPolicy.Skip.URL_BLANK,
            WebhookDispatchPolicy.configurationSkip(true, " "),
        )
        assertEquals(
            WebhookDispatchPolicy.Skip.URL_NOT_HTTPS,
            WebhookDispatchPolicy.configurationSkip(true, "http://example.test/hook"),
        )
    }

    // ── outgoing SMS ──

    @Test
    fun `a sent message is reported only after every part was accepted`() {
        fun status(ok: Int, ambiguous: Int, failed: Int, parts: Int) =
            WebhookDispatchPolicy.sentStatus(ok, ambiguous, failed, parts)
        assertEquals("sent", status(1, 0, 0, 1))
        assertEquals("sent", status(3, 0, 0, 3))
        assertEquals("unverified", status(2, 1, 0, 3))
        assertNull("a part is still outstanding", status(2, 0, 0, 3))
        assertNull("a refused part means the message did not go out", status(2, 0, 1, 3))
        assertNull(status(0, 0, 0, 1))
    }

    @Test
    fun `sent payload names the recipient and the send verdict`() {
        val json = WebhookPayload.buildSent("+989121234567", "hello", 1_700_000_000_000L, 7L, "sent")
        assertEquals(
            setOf("event", "recipient", "message", "timestamp", "threadId", "archived", "status"),
            json.keys().asSequence().toSet(),
        )
        assertEquals("sms_sent", json.getString("event"))
        assertEquals("+989121234567", json.getString("recipient"))
        assertEquals("sent", json.getString("status"))
    }
}
