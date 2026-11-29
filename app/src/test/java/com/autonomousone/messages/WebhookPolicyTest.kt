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
            WebhookDispatchPolicy.eventSkip(archived = true, messageLength = 11),
        )
        assertEquals("webhook_skipped_archived", WebhookDispatchPolicy.Skip.ARCHIVED.code)
    }

    @Test
    fun `non-archived thread passes the event gate`() {
        assertNull(WebhookDispatchPolicy.eventSkip(archived = false, messageLength = 11))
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
        assertNull(WebhookDispatchPolicy.eventSkip(archived = false, messageLength = max))
        assertEquals(
            WebhookDispatchPolicy.Skip.MESSAGE_TOO_LONG,
            WebhookDispatchPolicy.eventSkip(archived = false, messageLength = max + 1),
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
}
