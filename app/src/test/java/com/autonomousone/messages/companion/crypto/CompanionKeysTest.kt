package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

class CompanionKeysTest {
    private class MemoryRows : KeyStoreRows {
        var rows: Map<String, String>? = null
        var failSave = false
        override fun load() = rows
        override fun save(rows: Map<String, String>) {
            check(!failSave) { "disk full" }
            this.rows = rows
        }
        override fun clear() { rows = null }
    }

    private val store = MemoryRows()

    /** As pairing does. */
    private fun created() = SoftwareCompanionKeys(store).apply { createIdentity() }

    /** The server's own import of a raw point, see `verifyP256` in GMweb-API/src/pairingRoutes.js. */
    private fun serverVerifies(keys: CompanionKeys, data: ByteArray, signature: ByteArray): Boolean {
        val prefix = "3059301306072a8648ce3d020106082a8648ce3d030107034200"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val public = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(prefix + MessageCrypto.unb64(keys.signingPublicB64)))
        return Signature.getInstance("SHA256withECDSA").run { initVerify(public); update(data); verify(signature) }
    }

    @Test fun spkiOfAnotherCurveIsRefused() {
        val p384 = KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        try {
            P256.fromSpki(p384.public.encoded)
            fail("P-384 key accepted")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun identityHasTheWireShapes() {
        val keys = created()
        assertTrue(Regex("tablet-[0-9a-f]{32}").matches(keys.deviceId))
        for (public in listOf(keys.signingPublicB64, keys.encryptionPublicB64)) {
            val bytes = MessageCrypto.unb64(public)
            assertEquals(65, bytes.size)
            assertEquals(4.toByte(), bytes[0])
        }
        assertNotEquals(keys.signingPublicB64, keys.encryptionPublicB64)
        assertEquals(32, keys.encryptionPrivateRaw().size)
    }

    @Test fun signatureIsDerTheServerAccepts() {
        val keys = created()
        val data = "GMweb-Pairing-v1:challenge\n".toByteArray()
        val signature = keys.sign(data)
        assertEquals(0x30.toByte(), signature[0])
        assertTrue(signature.size != 64)
        assertTrue(serverVerifies(keys, data, signature))
    }

    @Test fun encryptionKeyOpensAPhoneGrant() {
        val keys = created()
        val root = CryptoFixtures.pair()
        val point = MessageCrypto.unb64(keys.encryptionPublicB64)
        val raw = MessageCrypto.randomKey()
        val info = MessageCrypto.binding("info")
        val wrapped = MessageCrypto.wrapForDevice(point, raw, info)
        assertArrayEquals(raw, GrantOpener.hpkeOpen(keys.encryptionPrivateRaw(), point, wrapped, info))
    }

    @Test fun identitySurvivesReloadAndWipeReplacesIt() {
        val first = created()
        val id = first.deviceId
        val again = SoftwareCompanionKeys(store)
        assertEquals(id, again.deviceId)
        assertEquals(first.signingPublicB64, again.signingPublicB64)
        assertArrayEquals(first.encryptionPrivateRaw(), again.encryptionPrivateRaw())

        again.wipe()
        assertEquals(null, store.rows)
        try {
            again.deviceId
            fail("a new identity appeared outside pairing")
        } catch (_: IllegalStateException) { }
        assertEquals(null, store.rows)
        again.createIdentity()
        assertNotEquals(id, again.deviceId)
    }

    @Test fun returnedPrivateBytesAreACopy() {
        val keys = created()
        val copy = keys.encryptionPrivateRaw()
        copy.fill(0)
        assertTrue(keys.encryptionPrivateRaw().any { it != 0.toByte() })
    }

    @Test fun damagedStorageFailsClosedInsteadOfReplacingTheKeys() {
        created()
        val broken = store.rows!! - "encryptionPrivate"
        store.rows = broken
        try {
            SoftwareCompanionKeys(store).deviceId
            fail("regenerated over damaged storage")
        } catch (_: IllegalStateException) { }
        assertEquals(broken, store.rows)
    }

    @Test fun unsavedKeysAreNeverHandedOut() {
        store.failSave = true
        val keys = SoftwareCompanionKeys(store)
        try {
            keys.createIdentity()
            fail("saved on a full disk")
        } catch (_: IllegalStateException) { }
        repeat(2) {
            try {
                keys.deviceId
                fail("unsaved identity used")
            } catch (_: IllegalStateException) { }
        }
    }
}
