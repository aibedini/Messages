package com.autonomousone.messages.messaging

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * v0.50 complete SMS history sync (contract docs/delivery/v050-live-history-security.md
 * section B, Messages-app half).
 *
 * This file is the ANDROID-FREE, JVM-unit-tested contract of the uploader:
 *  - [historyUrl] derives the history endpoint from the configured live webhook
 *    URL (`…/sms` -> `…/history`, same origin/secret/HMAC contract);
 *  - [uploadReadiness] is the fail-closed gate (consent, URL, secret);
 *  - [directionForType]/[skipReason] are the privacy filters: a LOCAL_ONLY
 *    (OTP/bank) or hidden-from-web message never leaves the phone, exactly like
 *    the live receiver's own rule;
 *  - [batch] packs pages into <=100-message AND <=200 KiB batches (the server
 *    caps a batch at 500 messages / 256 KiB; the margin keeps a multi-byte
 *    Persian SMS batch under the HTTP body cap);
 *  - [buildPayload]/[parseCounts] are the frozen wire contract;
 *  - [rfc3339NanoUtc]/[storeBodyHashHex]/[fingerprintHex] reproduce the server
 *    digest formula byte-for-byte, so a local run can dedupe repeated rows and
 *    the unit tests lock the cross-repo formula.
 *
 * Nothing in this file logs, stores or returns a message body, a phone number or
 * the webhook secret.
 */
object HistorySyncProtocol {

    /** Server contract: max 500 messages per POST. The app sends far smaller batches. */
    const val MAX_BATCH_MESSAGES = 100

    /** Server body cap is 256 KiB; leave a safety margin (UTF-8 Persian text). */
    const val MAX_BATCH_BYTES = 200 * 1024

    /** SMS provider page size of one history read. */
    const val PAGE_SIZE = 500

    /** Bounded retry/backoff of one batch POST (foreground coroutine only). */
    const val MAX_RETRIES = 3
    const val RETRY_BASE_DELAY_MS = 1_000L

    /** Suffix of the configured live webhook URL; the history URL replaces it. */
    const val WEBHOOK_SUFFIX = "/sms"
    const val HISTORY_SUFFIX = "/history"

    /** The one accepted batch event kind. */
    const val EVENT_SMS_HISTORY = "sms_history"

    /** One SMS as it goes on the wire. threadId is carried for observability only. */
    data class WireMessage(
        val sender: String,
        val direction: String,
        val message: String,
        val timestamp: Long,
        val threadId: Long,
    )

    /** Why one local row is not uploaded. Codes only; never content. */
    enum class Skip {
        NOT_SMS,
        EMPTY,
        BLANK_SENDER,
        LOCAL_ONLY,
        HIDDEN_FROM_WEB,
        ARCHIVED,
    }

    /** Fail-closed readiness of the uploader. */
    enum class Readiness {
        READY,
        NO_CONSENT,
        NO_WEBHOOK,
        INVALID_URL,
    }

    /** Counts returned by the signed history receiver. */
    data class BatchCounts(
        val received: Int = 0,
        val stored: Int = 0,
        val duplicates: Int = 0,
        val skippedLocalOnly: Int = 0,
        val hiddenIgnored: Int = 0,
        val invalid: Int = 0,
    )

    /** True only for a genuine SMS/MMS conversation row direction. */
    fun directionForType(type: Int): String? = when (type) {
        1 -> "inbound"
        2 -> "outbound"
        else -> null
    }

    /**
     * Derives the signed history URL from the configured live webhook URL.
     *
     * The auto-provisioned URL is the v0.41 live endpoint (`…/sms`); the history
     * batch endpoint is its sibling (`…/history`) on the same origin and with the
     * same HMAC secret. Null when the stored URL is not an HTTPS `/sms` webhook:
     * the uploader then fails closed instead of guessing a receiver.
     */
    fun historyUrl(webhookUrl: String): String? {
        val configured = webhookUrl.trim()
        if (!configured.startsWith("https://")) return null
        if (!configured.endsWith(WEBHOOK_SUFFIX)) return null
        val base = configured.removeSuffix(WEBHOOK_SUFFIX)
        if (base.isEmpty() || !base.startsWith("https://")) return null
        return base + HISTORY_SUFFIX
    }

    /** Fail-closed uploader gate: consent + a usable webhook URL/secret. */
    fun uploadReadiness(
        hasConsent: Boolean,
        webhookUrl: String,
        webhookSecret: String,
    ): Readiness {
        if (!hasConsent) return Readiness.NO_CONSENT
        if (webhookUrl.isBlank() || webhookSecret.isBlank()) return Readiness.NO_WEBHOOK
        if (historyUrl(webhookUrl) == null) return Readiness.INVALID_URL
        return Readiness.READY
    }

    /**
     * Decides whether one local row may be uploaded. This is the SAME privacy
     * rule as the live receiver: LOCAL_ONLY (OTP/bank, ADR-006) and every
     * hidden-from-web or archived conversation never leave the phone. The
     * server re-checks classification and hidden state; this is the phone's
     * half of the guarantee.
     */
    fun skipReason(
        sender: String,
        body: String,
        direction: String?,
        archived: Boolean,
        hiddenFromWeb: Boolean,
        localOnly: Boolean,
    ): Skip? = when {
        direction == null -> Skip.NOT_SMS
        body.isBlank() -> Skip.EMPTY
        sender.isBlank() -> Skip.BLANK_SENDER
        localOnly -> Skip.LOCAL_ONLY
        hiddenFromWeb -> Skip.HIDDEN_FROM_WEB
        archived -> Skip.ARCHIVED
        else -> null
    }

    /** Approximate UTF-8/JSON size of one wire message, used only for batching. */
    fun wireMessageBytes(message: WireMessage): Int =
        message.sender.toByteArray(Charsets.UTF_8).size +
            message.message.toByteArray(Charsets.UTF_8).size +
            message.direction.length + 24 + 48

    /**
     * Packs a flat list into batches that respect BOTH the message-count cap and
     * the byte cap. Order is preserved; no message is dropped. A single message
     * larger than [maxBytes] is sent alone (an SMS body is far below the cap).
     */
    fun batch(
        messages: List<WireMessage>,
        maxMessages: Int = MAX_BATCH_MESSAGES,
        maxBytes: Int = MAX_BATCH_BYTES,
    ): List<List<WireMessage>> {
        require(maxMessages > 0 && maxBytes > 0) { "batch caps must be positive" }
        val batches = mutableListOf<List<WireMessage>>()
        var current = mutableListOf<WireMessage>()
        var currentBytes = 0
        for (message in messages) {
            val size = wireMessageBytes(message)
            if (current.isNotEmpty() &&
                (current.size >= maxMessages || currentBytes + size > maxBytes)
            ) {
                batches.add(current)
                current = mutableListOf()
                currentBytes = 0
            }
            current.add(message)
            currentBytes += size
        }
        if (current.isNotEmpty()) batches.add(current)
        return batches
    }

    /** Builds the frozen `{event, messages:[{sender,direction,message,timestamp,threadId}]}` body. */
    fun buildPayload(messages: List<WireMessage>): String {
        val array = JSONArray()
        for (message in messages) {
            array.put(
                JSONObject().apply {
                    put("sender", message.sender)
                    put("direction", message.direction)
                    put("message", message.message)
                    put("timestamp", message.timestamp)
                    put("threadId", message.threadId)
                }
            )
        }
        return JSONObject().apply {
            put("event", EVENT_SMS_HISTORY)
            put("messages", array)
        }.toString()
    }

    /** Parses the receiver's counts object. Null (fail closed) on anything unexpected. */
    fun parseCounts(body: String): BatchCounts? {
        if (body.isBlank()) return null
        return try {
            val root = JSONObject(body)
            BatchCounts(
                received = root.optInt("received", 0),
                stored = root.optInt("stored", 0),
                duplicates = root.optInt("duplicates", 0),
                skippedLocalOnly = root.optInt("skipped_local_only", 0),
                hiddenIgnored = root.optInt("hidden_ignored", 0),
                invalid = root.optInt("invalid", 0),
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Indeterminate progress is null; a known total clamps to 0..100. */
    fun percentOrNull(processed: Long, total: Long): Int? {
        if (total <= 0L) return null
        return ((processed * 100L) / total).coerceIn(0L, 100L).toInt()
    }

    /** HMAC-SHA256 hex of "<timestamp>.<body>" - the v1 signed-webhook contract. */
    fun hmacSha256Hex(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** Lowercase SHA-256 hex of the UTF-8 text. */
    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /**
     * Go's time.RFC3339Nano for a UTC instant: fractional seconds with trailing
     * zeros removed (0..9 digits). Kotlin's Instant.toString() keeps three-digit
     * groups, so the fraction is trimmed here to match the server's digest.
     */
    fun rfc3339NanoUtc(timestampMillis: Long): String {
        val text = Instant.ofEpochMilli(timestampMillis).toString()
        val dot = text.indexOf('.')
        if (dot < 0) return text
        val head = text.substring(0, dot)
        val fraction = text.substring(dot + 1, text.length - 1).trimEnd('0')
        return if (fraction.isEmpty()) head + "Z" else head + "." + fraction + "Z"
    }

    /**
     * The server's messages.body_hash formula:
     * sha256(direction NUL RFC3339Nano(occurred_at) NUL body). Kept identical so
     * the server-side one-time backfill (which reads the stored column) and this
     * uploader agree on the same message identity.
     */
    fun storeBodyHashHex(direction: String, timestampMillis: Long, body: String): String =
        sha256Hex(direction + "\u0000" + rfc3339NanoUtc(timestampMillis) + "\u0000" + body)

    /**
     * The history dedupe fingerprint:
     * sha256(sender "|" direction "|" timestamp_ms "|" bodyHashHex).
     *
     * Used ONLY for the uploader's local run de-duplication (a provider page can
     * overlap after an interrupted run); the server computes its own canonical
     * fingerprint from the normalised phone. Never sent, never logged.
     */
    fun fingerprintHex(
        sender: String,
        direction: String,
        timestampMillis: Long,
        body: String,
    ): String = sha256Hex(
        sender + "|" + direction + "|" + timestampMillis + "|" +
            storeBodyHashHex(direction, timestampMillis, body)
    )
}
