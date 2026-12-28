package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.gateway.CommandCrypto
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import javax.crypto.KeyAgreement

/** [code] is one of commandCrypto.ts's error codes. Carries no body, key or recipient. */
class CommandEncryptionException(val code: String) : Exception(code)

/** Encrypts a command to the phone's operational ECDH key (port of commandCrypto.ts). */
object CommandEncryptor {

    fun encrypt(
        recipientKeyB64: String,
        format: String?,
        type: String,
        idempotencyKey: String,
        payload: JSONObject,
    ): String {
        val recipient = importRecipient(recipientKeyB64, format)
        return try {
            val ephemeral = KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
            val shared = KeyAgreement.getInstance("ECDH").run {
                init(ephemeral.private)
                doPhase(recipient, true)
                generateSecret()
            }
            val aad = MessageCrypto.binding("GMweb-command-v1", type, idempotencyKey)
            val key = try {
                CommandCrypto.deriveKey(shared, aad)
            } finally {
                shared.fill(0)
            }
            val sealed = try {
                MessageCrypto.seal(key, payload.toString().toByteArray(Charsets.UTF_8), aad)
            } finally {
                key.fill(0)
            }
            val envelope = JSONObject().put("v", 1).put("kind", "command")
                .put("ephemeralPublicKey", MessageCrypto.b64(P256.point(ephemeral.public)))
                .put("iv", MessageCrypto.b64(sealed.iv))
                .put("ciphertext", MessageCrypto.b64(sealed.ciphertext))
            MessageCrypto.b64(envelope.toString().toByteArray(Charsets.UTF_8))
        } catch (_: Exception) {
            throw CommandEncryptionException("COMMAND_CRYPTO_FAILED")
        }
    }

    /**
     * The phone registers SPKI; raw points still come from older enrollments. A declared format wins
     * over sniffing, and one that contradicts the bytes is a protocol error.
     */
    private fun importRecipient(keyB64: String, format: String?): PublicKey {
        val bytes = runCatching { MessageCrypto.unb64(keyB64) }.getOrNull()
            ?: throw CommandEncryptionException("COMMAND_KEY_INVALID")
        if (bytes.isEmpty()) throw CommandEncryptionException("COMMAND_KEY_UNAVAILABLE")
        val declared = format?.takeIf { it == SPKI || it == RAW }
        val detected = when {
            bytes.size == 65 && bytes[0] == 0x04.toByte() -> RAW
            bytes.size == 91 && bytes[0] == 0x30.toByte() -> SPKI
            else -> null
        }
        val effective = declared ?: detected
            ?: throw CommandEncryptionException("COMMAND_KEY_FORMAT_UNSUPPORTED")
        if (declared != null && detected != null && declared != detected) {
            throw CommandEncryptionException("COMMAND_KEY_INVALID")
        }
        return runCatching { if (effective == SPKI) P256.fromSpki(bytes) else P256.fromPoint(bytes) }.getOrNull()
            ?: throw CommandEncryptionException("COMMAND_CRYPTO_IMPORT_FAILED")
    }

    private const val SPKI = "spki-p256"
    private const val RAW = "raw-p256"
}
