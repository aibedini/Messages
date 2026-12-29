package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.EventCryptoPolicy
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject

/**
 * Opens a content event (port of `decryptMessage` in messageCrypto.ts).
 *
 * [Decrypted.Locked] means "try again once more keys have arrived"; [Decrypted.Invalid] means the
 * event itself cannot be trusted. Keys from [keys] are read, never zeroed here.
 *
 * An [Decrypted.Invalid] caused by a version this build does not support (schema, encoding, or a
 * content type's crypto version, see [EventCryptoPolicy.contentVersions]) is not a bad event: the
 * caller must stop the page before the cursor moves, so an updated app can still read it.
 */
class EventDecryptor(private val keys: ContentKeyLookup) {

    fun decrypt(event: SyncEvent): Decrypted {
        val allowed = EventCryptoPolicy.contentVersions[event.type]
        if (allowed != null && event.cryptoVersion !in allowed) {
            return Decrypted.Invalid("Unsupported encrypted content event")
        }
        if (event.cryptoVersion !in 1..3) return Decrypted.Locked("Unsupported crypto version")
        return try {
            val o = envelope(event)
            ensure(
                o.opt("kind") == "message" && o.opt("eventId") == event.eventId && o.opt("type") == event.type,
                "Message binding mismatch",
            )
            if (event.cryptoVersion == 3) openV3(event, o) else openSingleWrap(event, o)
        } catch (e: Rejected) {
            Decrypted.Invalid(e.reason)
        } catch (_: KeyUnavailable) {
            Decrypted.Locked("Authorized key unavailable")
        } catch (_: Exception) {
            Decrypted.Invalid("AEAD authentication failed")
        }
    }

    private fun openSingleWrap(event: SyncEvent, o: JSONObject): Decrypted {
        val v2 = event.cryptoVersion == 2
        val conversation = event.aggregateId!!
        val keyId = o.string(if (v2) "keyId" else "epochId")
        val domain = if (v2) o.string("domain") else null
        val key = find(if (v2) KeyKind.ACCOUNT else KeyKind.CONVERSATION, keyId)
            ?: return Decrypted.Locked("Authorized key grant unavailable")
        ensure(key.scope == (domain ?: conversation), "Key scope mismatch")
        val fields = listOfNotNull(keyId, domain, event.eventId, event.type, conversation).toTypedArray()
        val version = "v${event.cryptoVersion}"
        return open(o, key, "wrapIv", "wrappedDek", "GMweb-DEK-$version", "GMweb-message-$version", fields)
    }

    private fun openV3(event: SyncEvent, o: JSONObject): Decrypted {
        val historyKeyId = o.string("historyKeyId")
        val liveKeyId = o.string("liveKeyId")
        val domain = o.string("domain")
        ensure(domain == "READ_MESSAGES", "History domain mismatch")
        val fields = arrayOf(historyKeyId, liveKeyId, domain, event.eventId, event.type, event.aggregateId!!)
        val history = find(KeyKind.HISTORY, historyKeyId)
        val live = if (history == null) find(KeyKind.ACCOUNT, liveKeyId) else null
        val key = history ?: live ?: return Decrypted.Locked("Authorized history key unavailable")
        if (live != null) ensure(live.scope == domain, "Account key domain mismatch")
        val slot = if (history != null) "history" else "live"
        return open(o, key, "${slot}WrapIv", "${slot}WrappedDek", "GMweb-$slot-DEK-v3", "GMweb-message-v3", fields)
    }

    private fun open(
        o: JSONObject,
        key: ContentKey,
        wrapIvField: String,
        wrappedDekField: String,
        dekDomain: String,
        bodyDomain: String,
        fields: Array<String>,
    ): Decrypted {
        fun bytes(field: String) = MessageCrypto.unb64(o.string(field))
        val wrapIv = bytes(wrapIvField)
        val iv = bytes("iv")
        ensure(iv.size == 12 && wrapIv.size == 12, "Invalid AEAD nonce length")
        val dek = MessageCrypto.open(
            key.raw, MessageCrypto.Sealed(wrapIv, bytes(wrappedDekField)), MessageCrypto.binding(dekDomain, *fields),
        )
        try {
            ensure(dek.size == 32, "Invalid DEK length")
            val plaintext = MessageCrypto.open(
                dek, MessageCrypto.Sealed(iv, bytes("ciphertext")), MessageCrypto.binding(bodyDomain, *fields),
            )
            return Decrypted.Ok(jsonObject(plaintext))
        } finally {
            dek.fill(0)
        }
    }

    /** A key store that cannot answer right now says nothing about the event. */
    private fun find(kind: KeyKind, keyId: String): ContentKey? = try {
        keys.find(kind, keyId)
    } catch (e: Exception) {
        throw KeyUnavailable(e)
    }

    private class KeyUnavailable(cause: Exception) : Exception(cause)
}
