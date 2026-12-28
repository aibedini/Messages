package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/** A check of ours that failed; [reason] is fixed text, safe to show and to log. */
internal class Rejected(val reason: String) : Exception(reason)

internal fun ensure(condition: Boolean, reason: String) {
    if (!condition) throw Rejected(reason)
}

private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

internal fun JSONObject.string(key: String): String = opt(key) as? String ?: throw Rejected("Missing $key")

/** A JSON number that is a whole, non-negative, JavaScript-safe integer; null otherwise. */
internal fun JSONObject.safeInteger(key: String): Long? {
    val value = opt(key) as? Number ?: return null
    val whole = value.toLong()
    return whole.takeIf { it in 0..MAX_SAFE_INTEGER && value.toDouble() == it.toDouble() }
}

/** Strict UTF-8, then exactly one JSON object with nothing after it. */
internal fun jsonObject(bytes: ByteArray): JSONObject {
    val tokens = JSONTokener(
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    )
    val value = tokens.nextValue() as? JSONObject ?: throw Rejected("Not a JSON object")
    ensure(tokens.nextClean() == '\u0000' && !tokens.more(), "Trailing content")
    return value
}

/** The event's envelope, only if its version, encoding and conversation agree with the event. */
internal fun envelope(event: SyncEvent): JSONObject {
    ensure(
        event.schemaVersion == 1 && event.cryptoVersion in 1..3 &&
            event.encoding == "envelope.v${event.cryptoVersion}",
        "Unsupported envelope",
    )
    val value = jsonObject(MessageCrypto.unb64(event.ciphertext))
    ensure(value.safeInteger("v") == event.cryptoVersion.toLong(), "Envelope binding mismatch")
    if (value.opt("kind") == "message") {
        ensure(
            event.aggregateId != null && value.opt("conversationId") == event.aggregateId,
            "Envelope binding mismatch",
        )
    }
    return value
}

/**
 * Snapshot rows keep the original envelope, whose event id is AEAD-bound, so it has to be read back
 * before decrypting them. A wrong value can only make decryption fail.
 */
fun envelopeEventId(ciphertextB64: String, fallback: String): String {
    val id = runCatching { jsonObject(MessageCrypto.unb64(ciphertextB64)).opt("eventId") }.getOrNull()
    return (id as? String)?.takeIf { it.length in 1..128 } ?: fallback
}
