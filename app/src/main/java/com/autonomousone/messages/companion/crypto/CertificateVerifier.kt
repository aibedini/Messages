package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.PairingCapabilityContract
import com.autonomousone.messages.security.PairingProtocol
import org.json.JSONArray
import org.json.JSONObject

/** Fail-closed check of the certificate the phone signed for this tablet (port of certVerify.ts). */
object CertificateVerifier {

    data class Expected(
        val deviceId: String,
        val pairingSessionId: String,
        val apiOrigin: String,
        val webOrigin: String,
        /** The origin this client independently expects the certificate to be issued for. */
        val origin: String,
        val transcriptHash: String,
        val signingPublicKeyB64: String,
        val encryptionPublicKeyB64: String,
        /** Pinned from the pairing approval, base64 SPKI. */
        val trustRootPublicKeyB64: String,
    )

    /** Null when [cert] is good, otherwise why it is not. */
    fun verify(cert: JSONObject, expected: Expected, now: Long): String? {
        fun eq(field: String, value: String) = cert.opt(field) == value
        return when {
            !eq("protocol", PairingProtocol.PROTOCOL) -> "unsupported certificate protocol"
            !eq("pairingSessionId", expected.pairingSessionId) -> "pairing session mismatch"
            !eq("apiOrigin", expected.apiOrigin) || !eq("webOrigin", expected.webOrigin) ->
                "certificate origins mismatch"
            !eq("deviceId", expected.deviceId) -> "deviceId mismatch"
            !eq("deviceType", DEVICE_TYPE) -> "deviceType must be $DEVICE_TYPE"
            !eq("pairingTranscriptHash", expected.transcriptHash) -> "pairingTranscriptHash mismatch (substitution?)"
            !eq("webOrigin", expected.origin) -> "certificate origin mismatch"
            !eq("signingPublicKey", expected.signingPublicKeyB64) -> "signingPublicKey is not OUR key (key substitution?)"
            !eq("encryptionPublicKey", expected.encryptionPublicKeyB64) -> "encryptionPublicKey is not OUR key"
            (cert.opt("capabilities") as? JSONArray)?.length().let { it == null || it == 0 } -> "capabilities missing"
            (cert.safeInteger("trustSequence") ?: 0L) <= 0L -> "trustSequence invalid"
            (cert.safeInteger("expiresAt") ?: 0L) <= now -> "certificate expired"
            !rootSigned(cert, expected.trustRootPublicKeyB64) -> "rootSignature verification failed"
            else -> null
        }
    }

    private fun rootSigned(cert: JSONObject, rootB64: String): Boolean = runCatching {
        P256.verify(
            P256.fromSpki(MessageCrypto.unb64(rootB64)),
            PairingProtocol.certificate(cert).toByteArray(Charsets.UTF_8),
            MessageCrypto.unb64(cert.string("rootSignature")),
        )
    }.getOrDefault(false)

    private const val DEVICE_TYPE = PairingCapabilityContract.DEVICE_TYPE_ANDROID_TABLET
}
