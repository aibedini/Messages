package com.autonomousone.messages.gateway

import com.autonomousone.messages.model.Sms
import org.json.JSONObject

/**
 * v0.41 (`messages-live-webhook-v1`) — the ONE place that decides whether an
 * inbound SMS may become a local-webhook POST, plus the ONE place that shapes
 * the wire payload.
 *
 * Deliberately Android-free: [WebhookEngine] reads the preferences/archive
 * stores and hands the facts to these functions, so the privacy/limits
 * contract is JVM-unit-testable without a device or emulator.
 *
 * Contract (`docs/live-webhook-ai.md`):
 *  - best effort, never retried, never queued — a dropped event is recovered
 *    by the existing SMS backup import / GMweb outbound sync;
 *  - HIDE/archive in the app hides the conversation from AI too (same thread
 *    ids as [com.autonomousone.messages.repository.ArchiveRepository]);
 *  - v0.48 HIDE-FROM-WEB is absolute and is skipped exactly like archived: a
 *    hidden-from-web address (`MessagingPreferences.isHiddenFromWebAddress`) or
 *    conversation id (`isHiddenFromWebConversation`) never leaves the phone;
 *  - after a durable hide/show decision the app additionally sends a signed
 *    visibility event (conversation_hidden / conversation_shown) with the SAME
 *    URL/secret/HMAC contract and the body {event, phone, timestamp};
 *  - HTTPS only, gateway consent required; blocked senders never reach this
 *    path (they are dropped earlier in `IncomingMessageDispatcher`);
 *  - at most [MAX_POSTS_PER_MINUTE] POSTs per fixed 60 s window, in-process;
 *  - messages longer than [MAX_MESSAGE_CHARS] are DROPPED, never truncated.
 */
object WebhookDispatchPolicy {

    /** Payload message cap. Longer messages are dropped, never truncated. */
    const val MAX_MESSAGE_CHARS = 8_000

    /** Fixed-window in-process cap: at most this many POSTs per 60 s. */
    const val MAX_POSTS_PER_MINUTE = 60

    const val HTTPS_PREFIX = "https://"

    /** Code-only log tokens: never a body, phone number, URL or secret. */
    enum class Skip(val code: String) {
        CONSENT_OR_GATEWAY_DISABLED("webhook_skipped_no_consent"),
        URL_BLANK("webhook_skipped_no_url"),
        URL_NOT_HTTPS("webhook_skipped_not_https"),
        ARCHIVED("webhook_skipped_archived"),
        HIDDEN_FROM_WEB("webhook_skipped_hidden_from_web"),
        MESSAGE_TOO_LONG("webhook_skipped_too_long"),
        RATE_LIMITED("webhook_rate_limited"),
    }

    /**
     * Static configuration gates, in the same order the pre-v0.41 code
     * evaluated them: consent + gateway enabled, URL present, HTTPS only.
     */
    fun configurationSkip(hasConsentAndEnabled: Boolean, webhookUrl: String): Skip? = when {
        !hasConsentAndEnabled -> Skip.CONSENT_OR_GATEWAY_DISABLED
        webhookUrl.isBlank() -> Skip.URL_BLANK
        !webhookUrl.startsWith(HTTPS_PREFIX) -> Skip.URL_NOT_HTTPS
        else -> null
    }

    /**
     * Per-message gates. [archived] is the app's HIDE/archive state for the
     * message's thread — an archived conversation must not leave the phone.
     * [hiddenFromWeb] is the v0.48 HIDE-FROM-WEB state of the same thread or of
     * its address, which is skipped exactly like archived (no body, no phone).
     */
    fun eventSkip(archived: Boolean, hiddenFromWeb: Boolean, messageLength: Int): Skip? = when {
        archived -> Skip.ARCHIVED
        hiddenFromWeb -> Skip.HIDDEN_FROM_WEB
        messageLength > MAX_MESSAGE_CHARS -> Skip.MESSAGE_TOO_LONG
        else -> null
    }

    /**
     * A visibility event carries only the conversation phone. A blank address
     * cannot identify one conversation, so it must not be sent (it would let the
     * receiver hide unrelated rows); the caller logs a code-only reason.
     */
    fun visibilityAddressUsable(address: String): Boolean = address.trim().isNotEmpty()

    /**
     * The send verdict of one outgoing SMS once the radio answered for EVERY part, or null while a
     * part is outstanding or when any part was refused: a message that did not leave the phone must
     * never appear on the web as sent. An ambiguous radio answer is reported as [STATUS_UNVERIFIED],
     * because affected modems return it for messages that were really sent.
     */
    fun sentStatus(confirmedParts: Int, ambiguousParts: Int, failedParts: Int, partCount: Int): String? = when {
        failedParts > 0 -> null
        confirmedParts + ambiguousParts < partCount.coerceAtLeast(1) -> null
        ambiguousParts > 0 -> STATUS_UNVERIFIED
        else -> STATUS_SENT
    }

    const val STATUS_SENT = "sent"
    const val STATUS_UNVERIFIED = "unverified"
}

/** Fixed rate-limit window. Kept file-private so the class default reads clearly. */
private const val RATE_WINDOW_MS = 60_000L

/**
 * Fixed-window, in-process rate limiter (no persistence, no timer, no wakelock).
 *
 * A fixed window is enough for "don't hammer the receiver" and costs one
 * synchronized compare — the cheap, battery-neutral choice the v0.41 contract
 * asks for. The window opens on the first admitted post and resets when
 * [windowMs] has elapsed; a backward clock jump also resets it rather than
 * wedging the limiter shut.
 */
class PerMinuteRateLimiter(
    private val maxPostsPerWindow: Int = WebhookDispatchPolicy.MAX_POSTS_PER_MINUTE,
    private val windowMs: Long = RATE_WINDOW_MS,
) {
    private var windowStartMs: Long = 0L
    private var postsInWindow: Int = 0

    /** @return true when this post fits in the current window. */
    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        if (nowMs - windowStartMs >= windowMs || nowMs < windowStartMs) {
            windowStartMs = nowMs
            postsInWindow = 0
        }
        if (postsInWindow >= maxPostsPerWindow) return false
        postsInWindow++
        return true
    }
}

/**
 * Wire payload for the signed local webhook.
 *
 * Additive-only: the receiver (GOD AI v0.41) accepts the historical keys
 * unchanged and treats `archived` as a forward-compatible flag. This build only
 * ever sends `archived=false` — archived threads are skipped before dispatch.
 */
object WebhookPayload {
    /** v0.48 visibility event kinds (same signed endpoint as sms_received). */
    const val CONVERSATION_HIDDEN = "conversation_hidden"
    const val CONVERSATION_SHOWN = "conversation_shown"

    /** v3.11.29: one outgoing SMS the radio accepted (same signed endpoint). */
    const val SMS_SENT = "sms_sent"

    fun build(sms: Sms, archived: Boolean): JSONObject = JSONObject().apply {
        put("event", "sms_received")
        put("sender", sms.sender)
        put("message", sms.message)
        put("timestamp", sms.date)
        put("threadId", sms.threadId)
        put("archived", archived)
    }

    /** Body of one outgoing SMS: `recipient` replaces `sender`, `status` is [WebhookDispatchPolicy.sentStatus]. */
    fun buildSent(recipient: String, message: String, timestamp: Long, threadId: Long, status: String): JSONObject =
        JSONObject().apply {
            put("event", SMS_SENT)
            put("recipient", recipient)
            put("message", message)
            put("timestamp", timestamp)
            put("threadId", threadId)
            put("archived", false)
            put("status", status)
        }

    /** The event kind of one hide/show visibility decision. */
    fun visibilityEvent(hidden: Boolean): String =
        if (hidden) CONVERSATION_HIDDEN else CONVERSATION_SHOWN

    /**
     * Body of one hide-from-web visibility event:
     * `{event, phone, timestamp}` — no message, no threadId, no archive flag.
     *
     * The receiver uses `phone` only to derive its privacy digest and to delete
     * the phone's web copy; it never logs or returns it.
     */
    fun buildVisibility(phone: String, hidden: Boolean, timestamp: Long): JSONObject =
        JSONObject().apply {
            put("event", visibilityEvent(hidden))
            put("phone", phone)
            put("timestamp", timestamp)
        }
}
