package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.companion.crypto.CryptoFixtures.DEVICE
import com.autonomousone.messages.companion.crypto.CryptoFixtures.Tablet
import com.autonomousone.messages.companion.crypto.CryptoFixtures.editEnvelope
import com.autonomousone.messages.companion.crypto.CryptoFixtures.tamper
import com.autonomousone.messages.security.MessageCrypto
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.interfaces.ECPrivateKey
import java.security.spec.PKCS8EncodedKeySpec

class GrantOpenerTest {
    private val tablet = Tablet()
    private val raw = MessageCrypto.randomKey()

    private fun installed(result: GrantResult): ContentKey {
        assertTrue(result.toString(), result is GrantResult.Installed)
        return (result as GrantResult.Installed).key
    }

    private fun assertInvalid(result: GrantResult) = assertTrue(result.toString(), result is GrantResult.Invalid)

    @Test fun sharedProtocolVectorOpensGrantAndMessage() {
        val v = JSONObject(File("../protocol/message-crypto-v1.json").readText())
        val private = KeyFactory.getInstance("EC").generatePrivate(
            PKCS8EncodedKeySpec(MessageCrypto.unb64(v.getString("recipientPrivatePkcs8")))
        ) as ECPrivateKey
        val scalar = private.s.toByteArray().takeLast(32).toByteArray().let { ByteArray(32 - it.size) + it }
        val point = MessageCrypto.unb64(v.getString("recipientPublicRaw"))
        val pinned = PinnedPrimary("device-test", v.getString("rootPublicSpki"), "https://unused.example", 1,
            "unused", v.getString("recipientPublicRaw"))
        val grant = CryptoFixtures.event("KEY_GRANT", 1, v.getJSONObject("grant"),
            aggregateId = "conversation-test")

        val key = installed(GrantOpener("device-test", scalar, point, pinned).open(grant))
        assertEquals(KeyKind.CONVERSATION, key.kind)
        assertEquals("epoch-test", key.keyId)
        assertEquals("conversation-test", key.scope)

        val message = CryptoFixtures.event("MESSAGE_CREATED", 1, v.getJSONObject("message"),
            eventId = "event-test", aggregateId = "conversation-test")
        val opened = EventDecryptor { kind, id -> key.takeIf { it.kind == kind && it.keyId == id } }.decrypt(message)
        assertTrue(opened.toString(), opened is Decrypted.Ok)
        val expected = v.getJSONObject("payload")
        val actual = (opened as Decrypted.Ok).payload
        val names = expected.keys().asSequence().toSet()
        assertEquals(names, actual.keys().asSequence().toSet())
        names.forEach { assertEquals(expected.get(it).toString(), actual.get(it).toString()) }
    }

    @Test fun keyringEntryInstallsAccountKey() {
        val key = installed(tablet.opener().open(tablet.keyring(raw, domain = "READ_OTP")))
        assertEquals(KeyKind.ACCOUNT, key.kind)
        assertEquals("key-1", key.keyId)
        assertEquals("READ_OTP", key.scope)
        assertArrayEquals(raw, key.raw)
    }

    @Test fun historyGrantInstallsHistoryKey() {
        val key = installed(tablet.opener().open(tablet.history(raw)))
        assertEquals(KeyKind.HISTORY, key.kind)
        assertEquals("history-1", key.keyId)
        assertEquals("READ_MESSAGES", key.scope)
        assertArrayEquals(raw, key.raw)
    }

    @Test fun conversationAndContactsGrantsInstall() {
        for (type in listOf("KEY_GRANT", "CONTACTS_KEY_GRANT")) {
            val key = installed(tablet.opener().open(tablet.conversationGrant(raw, type = type)))
            assertEquals("conv-1", key.scope)
            assertArrayEquals(raw, key.raw)
        }
    }

    @Test fun grantForAnotherDeviceIsSkipped() {
        for (grant in listOf(tablet.keyring(raw), tablet.history(raw), tablet.conversationGrant(raw))) {
            val other = grant.editEnvelope { it.put("deviceId", "someone-else") }
            assertEquals(GrantResult.ForOtherDevice, tablet.opener().open(other))
        }
    }

    @Test fun olderTrustSequenceIsAPriorPairing() {
        assertEquals(GrantResult.PriorPairing, tablet.opener().open(tablet.history(raw, trustSequence = 6)))
    }

    @Test fun aHistoryGrantSignedAfterAnAccessChangeInstallsWithItsSequence() {
        val result = tablet.opener().open(tablet.history(raw, trustSequence = 9))
        assertEquals(9L, (result as GrantResult.Installed).trustSequence)
    }

    @Test fun historyGrantMustMatchThisPairing() {
        assertInvalid(tablet.opener().open(tablet.history(raw, trustSequence = 0)))
        assertInvalid(tablet.opener().open(tablet.history(raw, origin = "https://evil.example")))
        assertInvalid(tablet.opener().open(tablet.history(raw, transcript = "other")))
        assertInvalid(tablet.opener().open(tablet.history(raw, encryptionKey = MessageCrypto.b64(ByteArray(65)))))
    }

    @Test fun pinnedRecordMustBelongToTheseKeys() {
        val foreign = tablet.pinned().copy(encryptionPublicKeyB64 = Tablet().encryptionB64)
        assertInvalid(tablet.opener(foreign).open(tablet.keyring(raw)))
        assertInvalid(tablet.opener(tablet.pinned().copy(rootSpkiB64 = "AAAA")).open(tablet.keyring(raw)))
    }

    @Test fun pinForAnotherDeviceIsRejected() {
        val opener = tablet.opener(tablet.pinned().copy(deviceId = "someone-else"))
        assertEquals(GrantResult.Invalid(GrantOpener.PIN_UNUSABLE), opener.open(tablet.keyring(raw)))
        // Whose grant it is follows this tablet's id, not the pin's.
        val theirs = tablet.keyring(raw).editEnvelope { it.put("deviceId", "someone-else") }
        assertEquals(GrantResult.ForOtherDevice, opener.open(theirs))
    }

    /** `kind` is not signed, so only the opener's own check ties it to the event type. */
    @Test fun eachGrantTypeNeedsItsOwnKind() {
        for (grant in listOf(tablet.keyring(raw), tablet.history(raw), tablet.conversationGrant(raw))) {
            assertInvalid(tablet.opener().open(grant.editEnvelope { it.put("kind", "other") }))
        }
    }

    /** Version, encoding and envelope agree with each other; only the grant type disagrees. */
    @Test fun eachGrantTypeNeedsItsOwnCryptoVersion() {
        fun SyncEvent.atVersion(version: Int) = editEnvelope { it.put("v", version) }
            .copy(cryptoVersion = version, encoding = "envelope.v$version")
        assertInvalid(tablet.opener().open(tablet.keyring(raw).atVersion(1)))
        assertInvalid(tablet.opener().open(tablet.history(raw).atVersion(2)))
        assertInvalid(tablet.opener().open(tablet.conversationGrant(raw).atVersion(2)))
    }

    @Test fun correctlySignedNegativeCountersAreRejected() {
        assertInvalid(tablet.opener().open(tablet.keyring(raw, generation = -1)))
        assertInvalid(tablet.opener().open(tablet.conversationGrant(raw, historyFloor = -1)))
    }

    @Test fun nothingMayFollowTheEnvelopeObject() {
        val grant = tablet.keyring(raw)
        fun suffixed(suffix: String) = grant.copy(
            ciphertext = MessageCrypto.b64(MessageCrypto.unb64(grant.ciphertext) + suffix.toByteArray())
        )
        installed(tablet.opener().open(suffixed(" \n")))
        for (suffix in listOf("x", "{}", "\u0000x")) assertInvalid(tablet.opener().open(suffixed(suffix)))
        assertEquals("fallback", envelopeEventId(MessageCrypto.b64("""{"eventId":"e"}x""".toByteArray()), "fallback"))
    }

    @Test fun wrongSignerAndTamperingNeverInstall() {
        val wrongRoot = tablet.pinned().copy(rootSpkiB64 = CryptoFixtures.spkiB64(CryptoFixtures.pair()))
        for (grant in listOf(tablet.keyring(raw), tablet.history(raw), tablet.conversationGrant(raw))) {
            val wrapped = if (grant.cryptoVersion == 1) "wrappedCke" else "wrappedKey"
            assertInvalid(tablet.opener(wrongRoot).open(grant))
            assertInvalid(tablet.opener().open(grant.tamper(wrapped)))
            assertInvalid(tablet.opener().open(grant.tamper("rootSignature")))
        }
        assertInvalid(tablet.opener().open(tablet.keyring(raw).editEnvelope { it.put("domain", "READ_OTP") }))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).editEnvelope { it.put("generation", -1) }))
        assertInvalid(tablet.opener().open(tablet.conversationGrant(raw).editEnvelope { it.put("conversationId", "conv-2") }))
    }

    @Test fun wrappedValueMustBeExactly113BytesAndKey32() {
        val short = tablet.keyring(ByteArray(16))
        assertInvalid(tablet.opener().open(short))
        assertInvalid(tablet.opener().open(tablet.keyring(ByteArray(48))))
    }

    @Test fun typeKindAndVersionMustAgree() {
        assertInvalid(tablet.opener().open(tablet.keyring(raw).copy(type = "HISTORY_KEY_GRANT")))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).copy(cryptoVersion = 1)))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).copy(encoding = "envelope.v1")))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).copy(schemaVersion = 2)))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).copy(ciphertext = "not base64 !")))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).editEnvelope { it.put("v", "2") }))
        assertInvalid(tablet.opener().open(tablet.keyring(raw).editEnvelope { it.put("deviceId", DEVICE).remove("keyId") }))
    }
}
