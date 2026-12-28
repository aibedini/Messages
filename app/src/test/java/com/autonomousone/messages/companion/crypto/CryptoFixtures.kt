package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/** Throwaway keys plus the phone side of each wire format, built with the phone's own primitives. */
internal object CryptoFixtures {
    const val DEVICE = "tablet-0123456789abcdef0123456789abcdef"
    const val ORIGIN = "https://gmweb.example"
    const val TRANSCRIPT = "transcript-hash"

    fun pair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private fun fixed(value: java.math.BigInteger): ByteArray {
        val bytes = value.toByteArray().takeLast(32).toByteArray()
        return ByteArray(32 - bytes.size) + bytes
    }

    fun point(key: KeyPair): ByteArray = (key.public as ECPublicKey).w.let {
        byteArrayOf(4) + fixed(it.affineX) + fixed(it.affineY)
    }

    fun scalar(key: KeyPair): ByteArray = fixed((key.private as ECPrivateKey).s)

    fun spkiB64(key: KeyPair): String = MessageCrypto.b64(key.public.encoded)

    fun sign(key: KeyPair, data: ByteArray): String = MessageCrypto.b64(
        Signature.getInstance("SHA256withECDSA").run { initSign(key.private); update(data); sign() }
    )

    class Tablet(val root: KeyPair = pair(), val encryption: KeyPair = pair()) {
        val encryptionB64 = MessageCrypto.b64(point(encryption))
        fun pinned(trustSequence: Long = 7) =
            PinnedPrimary(DEVICE, spkiB64(root), ORIGIN, trustSequence, TRANSCRIPT, encryptionB64)
        fun opener(pinned: PinnedPrimary = pinned()) = GrantOpener(DEVICE, scalar(encryption), point(encryption), pinned)

        private fun wrapped(raw: ByteArray, info: ByteArray) =
            MessageCrypto.b64(MessageCrypto.wrapForDevice(point(encryption), raw, info))

        fun signStatement(statement: JSONObject): String = sign(
            root,
            com.autonomousone.messages.security.PrimaryTrustRoot.canonicalTrustStatement(statement)
                .toByteArray(Charsets.UTF_8),
        )

        fun keyring(
            raw: ByteArray,
            keyId: String = "key-1",
            domain: String = "READ_MESSAGES",
            generation: Int = 3,
        ): SyncEvent {
            val fields = arrayOf(keyId, domain, DEVICE, generation.toString())
            val w = wrapped(raw, MessageCrypto.binding("GMweb-account-key-v2", *fields))
            return event("KEYRING_ENTRY", 2, JSONObject().put("v", 2).put("kind", "keyring-entry")
                .put("keyId", keyId).put("domain", domain).put("deviceId", DEVICE).put("generation", generation)
                .put("wrappedKey", w)
                .put("rootSignature", sign(root, MessageCrypto.binding("GMweb-account-key-signature-v2", *fields, w))))
        }

        fun history(
            raw: ByteArray,
            trustSequence: Long = 7,
            origin: String = ORIGIN,
            transcript: String = TRANSCRIPT,
            encryptionKey: String = encryptionB64,
            keyId: String = "history-1",
        ): SyncEvent {
            val fields = arrayOf(keyId, DEVICE, origin, trustSequence.toString(), transcript, encryptionKey)
            val w = wrapped(raw, MessageCrypto.binding("GMweb-history-key-v3", *fields))
            return event("HISTORY_KEY_GRANT", 3, JSONObject().put("v", 3).put("kind", "history-key-grant")
                .put("keyId", keyId).put("deviceId", DEVICE).put("origin", origin)
                .put("trustSequence", trustSequence).put("pairingTranscriptHash", transcript)
                .put("encryptionPublicKey", encryptionKey).put("wrappedKey", w)
                .put("rootSignature", sign(root, MessageCrypto.binding("GMweb-history-key-signature-v3", *fields, w))))
        }

        fun conversationGrant(
            raw: ByteArray,
            conversation: String = "conv-1",
            type: String = "KEY_GRANT",
            historyFloor: Int = 0,
        ): SyncEvent {
            val fields = arrayOf("epoch-1", conversation, DEVICE, "", historyFloor.toString())
            val w = wrapped(raw, MessageCrypto.binding("GMweb-CKE-v1", *fields))
            return event(type, 1, JSONObject().put("v", 1).put("kind", "key-grant").put("epochId", "epoch-1")
                .put("conversationId", conversation).put("deviceId", DEVICE).put("category", "")
                .put("historyFloor", historyFloor).put("wrappedCke", w)
                .put("rootSignature", sign(root, MessageCrypto.binding("GMweb-CKE-signature-v1", *fields, w))))
        }
    }

    fun event(
        type: String,
        version: Int,
        envelope: JSONObject,
        eventId: String = "event-1",
        aggregateId: String? = "conv-1",
    ) = event(type, version, envelope.toString().toByteArray(), eventId, aggregateId)

    fun event(
        type: String,
        version: Int,
        envelope: ByteArray,
        eventId: String = "event-1",
        aggregateId: String? = "conv-1",
    ) = SyncEvent(
        sequence = 1, eventId = eventId, type = type, aggregateId = aggregateId, messageId = null,
        ciphertext = MessageCrypto.b64(envelope), encoding = "envelope.v$version", schemaVersion = 1,
        cryptoVersion = version, createdAt = 1, revision = null, sortKey = null,
    )

    fun envelopeOf(event: SyncEvent) = JSONObject(String(MessageCrypto.unb64(event.ciphertext), Charsets.UTF_8))

    fun SyncEvent.editEnvelope(edit: (JSONObject) -> Unit): SyncEvent = copy(
        ciphertext = MessageCrypto.b64(envelopeOf(this).also(edit).toString().toByteArray())
    )

    /** Flip one bit of a base64 envelope field. */
    fun SyncEvent.tamper(field: String): SyncEvent = editEnvelope {
        val bytes = MessageCrypto.unb64(it.getString(field))
        bytes[bytes.size - 1] = (bytes.last().toInt() xor 1).toByte()
        it.put(field, MessageCrypto.b64(bytes))
    }
}
