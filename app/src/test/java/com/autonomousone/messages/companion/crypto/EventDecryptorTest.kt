package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.companion.crypto.CryptoFixtures.editEnvelope
import com.autonomousone.messages.companion.crypto.CryptoFixtures.tamper
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EventDecryptorTest {
    private val cke = MessageCrypto.randomKey()
    private val account = MessageCrypto.randomKey()
    private val history = MessageCrypto.randomKey()
    private val payload = """{"messageId":"m1","body":"سلام"}""".toByteArray()

    private fun key(kind: KeyKind, id: String, scope: String, raw: ByteArray) = ContentKey(kind, id, scope, raw)
    private val all = listOf(
        key(KeyKind.CONVERSATION, "epoch-1", "conv-1", cke),
        key(KeyKind.ACCOUNT, "key-1", "READ_MESSAGES", account),
        key(KeyKind.HISTORY, "history-1", "READ_MESSAGES", history),
    )

    private fun decryptor(keys: List<ContentKey> = all) =
        EventDecryptor { kind, id -> keys.firstOrNull { it.kind == kind && it.keyId == id } }

    private fun v1() = CryptoFixtures.event("MESSAGE_CREATED", 1,
        MessageCrypto.encryptMessage(cke, "epoch-1", "event-1", "MESSAGE_CREATED", "conv-1", payload))
    private fun v2() = CryptoFixtures.event("MESSAGE_CREATED", 2,
        MessageCrypto.encryptMessageV2(account, "key-1", "READ_MESSAGES", "event-1", "MESSAGE_CREATED", "conv-1", payload))
    private fun v3(type: String = "MESSAGE_CREATED") = CryptoFixtures.event(type, 3,
        MessageCrypto.encryptMessageV3(history, "history-1", account, "key-1", "event-1", type, "conv-1", payload))

    private fun assertOk(result: Decrypted) {
        assertTrue(result.toString(), result is Decrypted.Ok)
        assertEquals("سلام", (result as Decrypted.Ok).payload.getString("body"))
    }
    private fun assertInvalid(result: Decrypted) = assertTrue(result.toString(), result is Decrypted.Invalid)
    private fun assertLocked(result: Decrypted) = assertTrue(result.toString(), result is Decrypted.Locked)

    @Test fun everyEnvelopeVersionRoundTrips() {
        for (event in listOf(v1(), v2(), v3(), v3("CONVERSATION_UPSERTED"))) assertOk(decryptor().decrypt(event))
    }

    @Test fun v3OpensByHistoryKeyOrByLiveKeyAlone() {
        assertOk(decryptor(all.filter { it.kind == KeyKind.HISTORY }).decrypt(v3()))
        assertOk(decryptor(all.filter { it.kind == KeyKind.ACCOUNT }).decrypt(v3()))
    }

    @Test fun missingKeyIsLocked() {
        for (event in listOf(v1(), v2(), v3())) assertLocked(decryptor(emptyList()).decrypt(event))
    }

    @Test fun failingKeyStorageIsLockedNotInvalid() {
        assertLocked(EventDecryptor { _, _ -> error("keystore busy") }.decrypt(v2()))
    }

    @Test fun keyOutsideItsScopeIsRejected() {
        val wrong = listOf(
            key(KeyKind.CONVERSATION, "epoch-1", "conv-2", cke),
            key(KeyKind.ACCOUNT, "key-1", "READ_OTP", account),
        )
        for (event in listOf(v1(), v2(), v3())) assertInvalid(decryptor(wrong).decrypt(event))
    }

    @Test fun substitutedBindingNeverDecrypts() {
        for (event in listOf(v1(), v2(), v3())) {
            assertInvalid(decryptor().decrypt(event.copy(aggregateId = "conv-2")))
            assertInvalid(decryptor().decrypt(event.copy(aggregateId = null)))
            // The bytes still authenticate here; only the envelope's own claim disagrees with the event.
            assertInvalid(decryptor().decrypt(event.editEnvelope { it.put("conversationId", "conv-2") }))
            assertInvalid(decryptor().decrypt(event.copy(eventId = "event-2")))
            assertInvalid(decryptor().decrypt(event.copy(type = "MESSAGE_UPDATED")))
            assertInvalid(decryptor().decrypt(event.editEnvelope { it.put("conversationId", "conv-2") }.copy(aggregateId = "conv-2")))
            assertInvalid(decryptor().decrypt(event.editEnvelope { it.put("eventId", "event-2") }.copy(eventId = "event-2")))
            assertInvalid(decryptor().decrypt(event.copy(encoding = "envelope.v9")))
            assertInvalid(decryptor().decrypt(event.copy(schemaVersion = 2)))
            assertInvalid(decryptor().decrypt(event.editEnvelope { it.put("kind", "other") }))
        }
    }

    /** The event is untouched, so the AEAD still authenticates: only the envelope's claim is wrong. */
    @Test fun envelopeMustNameTheSameEventAndType() {
        for (event in listOf(v1(), v2(), v3())) {
            assertInvalid(decryptor().decrypt(event.editEnvelope { it.put("eventId", "event-2") }))
            assertInvalid(decryptor().decrypt(event.editEnvelope { it.put("type", "MESSAGE_UPDATED") }))
        }
    }

    @Test fun v3WithAnotherDomainSealedInItsBindingsIsRejected() {
        val fields = arrayOf("history-1", "key-1", "READ_OTP", "event-1", "MESSAGE_CREATED", "conv-1")
        val dek = MessageCrypto.randomKey()
        val body = MessageCrypto.seal(dek, payload, MessageCrypto.binding("GMweb-message-v3", *fields))
        val wrap = MessageCrypto.seal(history, dek, MessageCrypto.binding("GMweb-history-DEK-v3", *fields))
        val event = CryptoFixtures.event("MESSAGE_CREATED", 3, JSONObject()
            .put("v", 3).put("kind", "message").put("historyKeyId", "history-1").put("liveKeyId", "key-1")
            .put("domain", "READ_OTP").put("eventId", "event-1").put("type", "MESSAGE_CREATED")
            .put("conversationId", "conv-1")
            .put("iv", MessageCrypto.b64(body.iv)).put("ciphertext", MessageCrypto.b64(body.ciphertext))
            .put("historyWrapIv", MessageCrypto.b64(wrap.iv))
            .put("historyWrappedDek", MessageCrypto.b64(wrap.ciphertext)))
        assertInvalid(decryptor().decrypt(event))
    }

    @Test fun tamperedBytesNeverDecrypt() {
        for (event in listOf(v1(), v2())) {
            for (field in listOf("iv", "ciphertext", "wrapIv", "wrappedDek")) {
                assertInvalid(decryptor().decrypt(event.tamper(field)))
            }
        }
        for (field in listOf("iv", "ciphertext", "historyWrapIv", "historyWrappedDek")) {
            assertInvalid(decryptor().decrypt(v3().tamper(field)))
        }
        val live = decryptor(all.filter { it.kind == KeyKind.ACCOUNT })
        for (field in listOf("iv", "ciphertext", "liveWrapIv", "liveWrappedDek")) {
            assertInvalid(live.decrypt(v3().tamper(field)))
        }
        assertInvalid(decryptor().decrypt(v3().editEnvelope { it.put("domain", "READ_OTP") }))
    }

    @Test fun payloadMustBeAJsonObject() {
        val event = CryptoFixtures.event("MESSAGE_CREATED", 1, MessageCrypto.encryptMessage(
            cke, "epoch-1", "event-1", "MESSAGE_CREATED", "conv-1", "[1]".toByteArray()))
        assertInvalid(decryptor().decrypt(event))
    }

    @Test fun contentTypesKeepTheirAllowedCryptoVersions() {
        val downgraded = CryptoFixtures.event("CONVERSATION_UPSERTED", 1, MessageCrypto.encryptMessage(
            cke, "epoch-1", "event-1", "CONVERSATION_UPSERTED", "conv-1", payload))
        assertInvalid(decryptor().decrypt(downgraded))
        assertInvalid(decryptor().decrypt(v1().copy(cryptoVersion = 0)))
        assertLocked(decryptor().decrypt(v1().copy(type = "SOMETHING_ELSE", cryptoVersion = 4)))
    }

    @Test fun envelopeEventIdReadsTheBoundIdOrFallsBack() {
        assertEquals("event-1", envelopeEventId(v3().ciphertext, "fallback"))
        assertEquals("fallback", envelopeEventId("!!!", "fallback"))
        fun of(json: String) = envelopeEventId(MessageCrypto.b64(json.toByteArray()), "fallback")
        assertEquals("fallback", of("""{"eventId":""}"""))
        assertEquals("fallback", of("""{"eventId":5}"""))
        assertEquals("fallback", of("""{"eventId":"${"x".repeat(129)}"}"""))
        assertEquals("x".repeat(128), of("""{"eventId":"${"x".repeat(128)}"}"""))
    }
}
