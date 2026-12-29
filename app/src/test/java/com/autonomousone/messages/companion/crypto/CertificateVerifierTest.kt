package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.PairingProtocol
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CertificateVerifierTest {
    private val root = CryptoFixtures.pair()
    private val now = 1_000_000L
    private val expected = CertificateVerifier.Expected(
        deviceId = CryptoFixtures.DEVICE, pairingSessionId = "session-1", apiOrigin = "https://api.example",
        webOrigin = "https://web.example", origin = "https://web.example", transcriptHash = "hash-1",
        signingPublicKeyB64 = "signing-key", encryptionPublicKeyB64 = "encryption-key",
        trustRootPublicKeyB64 = CryptoFixtures.spkiB64(root),
    )

    private fun cert(edit: JSONObject.() -> Unit = {}): JSONObject {
        val c = JSONObject().put("protocol", PairingProtocol.PROTOCOL).put("pairingSessionId", "session-1")
            .put("apiOrigin", "https://api.example").put("webOrigin", "https://web.example")
            .put("accountId", "default").put("deviceId", CryptoFixtures.DEVICE).put("deviceType", "ANDROID_TABLET")
            .put("signingPublicKey", "signing-key").put("encryptionPublicKey", "encryption-key")
            .put("capabilities", JSONArray(listOf("SEND_MESSAGES", "READ_MESSAGES"))).put("historyGrant", "FULL_HISTORY")
            .put("trustSequence", 3).put("issuedAt", now - 1).put("expiresAt", now + 1)
            .put("pairingTranscriptHash", "hash-1")
        c.edit()
        return c
    }

    private fun signed(c: JSONObject) = c.put("rootSignature",
        CryptoFixtures.sign(root, PairingProtocol.certificate(c).toByteArray()))

    private fun verify(c: JSONObject) = CertificateVerifier.verify(c, expected, now)

    @Test fun validCertificatePasses() = assertNull(verify(signed(cert())))

    @Test fun eachBindingIsChecked() {
        val cases = listOf<Pair<String, JSONObject.() -> Unit>>(
            "unsupported certificate protocol" to { put("protocol", "v0") },
            "pairing session mismatch" to { put("pairingSessionId", "session-2") },
            "certificate origins mismatch" to { put("apiOrigin", "https://evil.example") },
            "certificate origins mismatch" to { put("webOrigin", "https://evil.example") },
            "deviceId mismatch" to { put("deviceId", "other") },
            "deviceType must be ANDROID_TABLET" to { put("deviceType", "WEB_PWA") },
            "pairingTranscriptHash mismatch (substitution?)" to { put("pairingTranscriptHash", "hash-2") },
            "signingPublicKey is not OUR key (key substitution?)" to { put("signingPublicKey", "encryption-key") },
            "encryptionPublicKey is not OUR key" to { put("encryptionPublicKey", "signing-key") },
            "capabilities missing" to { put("capabilities", JSONArray()) },
            "capabilities missing" to { remove("capabilities") },
            "trustSequence invalid" to { put("trustSequence", 0) },
            "trustSequence invalid" to { put("trustSequence", "3") },
            "certificate expired" to { put("expiresAt", now) },
            "certificate expired" to { remove("expiresAt") },
        )
        for ((reason, edit) in cases) {
            val c = cert(edit)
            c.put("rootSignature", "AAAA")
            assertEquals(reason, verify(c))
        }
    }

    @Test fun pageOriginIsCheckedSeparately() {
        assertEquals("certificate origin mismatch",
            CertificateVerifier.verify(signed(cert()), expected.copy(origin = "https://other.example"), now))
    }

    @Test fun badRootSignatureIsRejected() {
        val failed = "rootSignature verification failed"
        val other = CryptoFixtures.pair()
        val foreign = cert()
        foreign.put("rootSignature", CryptoFixtures.sign(other, PairingProtocol.certificate(foreign).toByteArray()))
        assertEquals(failed, verify(foreign))
        assertEquals(failed, verify(signed(cert()).put("historyGrant", "FROM_NOW_ON")))
        assertEquals(failed, verify(cert()))
        assertEquals(failed, verify(cert().put("rootSignature", "not base64 !")))
        assertEquals(failed, CertificateVerifier.verify(
            signed(cert()), expected.copy(trustRootPublicKeyB64 = "AAAA"), now))
    }
}
