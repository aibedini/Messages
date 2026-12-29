package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.gateway.CommandCrypto
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test

class CommandEncryptorTest {
    private val phone = CryptoFixtures.pair()
    private val spki = CryptoFixtures.spkiB64(phone)
    private val point = MessageCrypto.b64(CryptoFixtures.point(phone))
    private val payload = JSONObject().put("type", "SEND_SMS").put("body", "سلام")

    private fun encrypt(key: String, format: String?) =
        CommandEncryptor.encrypt(key, format, "SEND_SMS", "idem-1", payload)

    private fun phoneDecrypts(envelope: String, type: String = "SEND_SMS", idempotency: String = "idem-1") =
        JSONObject(String(CommandCrypto.decryptWith({ phone.private }, MessageCrypto.unb64(envelope), type, idempotency)))

    private fun assertRefused(code: String, block: () -> Unit) {
        try {
            block()
            fail("accepted")
        } catch (e: CommandEncryptionException) {
            assertEquals(code, e.code)
        }
    }

    @Test fun thePhoneDecryptorOpensItForBothKeyEncodings() {
        for ((key, format) in listOf(spki to "spki-p256", point to "raw-p256", spki to null, point to null, spki to "unknown")) {
            assertEquals("سلام", phoneDecrypts(encrypt(key, format)).getString("body"))
        }
    }

    @Test fun bindsTypeAndIdempotencyKey() {
        val envelope = encrypt(spki, null)
        for (attempt in listOf({ phoneDecrypts(envelope, type = "OTHER") }, { phoneDecrypts(envelope, idempotency = "idem-2") })) {
            try {
                attempt()
                fail("binding substitution accepted")
            } catch (_: javax.crypto.AEADBadTagException) { }
        }
    }

    @Test fun eachCallUsesAFreshEphemeralKey() {
        fun ephemeral() = JSONObject(String(MessageCrypto.unb64(encrypt(spki, null)))).getString("ephemeralPublicKey")
        assertNotEquals(ephemeral(), ephemeral())
    }

    @Test fun refusesUnusableRecipientKeys() {
        assertRefused("COMMAND_KEY_UNAVAILABLE") { encrypt("", null) }
        assertRefused("COMMAND_KEY_INVALID") { encrypt("not base64 !", null) }
        assertRefused("COMMAND_KEY_FORMAT_UNSUPPORTED") { encrypt(MessageCrypto.b64(ByteArray(40)), null) }
        assertRefused("COMMAND_KEY_INVALID") { encrypt(spki, "raw-p256") }
        assertRefused("COMMAND_KEY_INVALID") { encrypt(point, "spki-p256") }
        val offCurve = MessageCrypto.unb64(point).also { it[64] = (it[64].toInt() xor 1).toByte() }
        assertRefused("COMMAND_CRYPTO_IMPORT_FAILED") { encrypt(MessageCrypto.b64(offCurve), null) }
    }
}
