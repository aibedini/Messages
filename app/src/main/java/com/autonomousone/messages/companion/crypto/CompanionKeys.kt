package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec

/** The tablet's own identity as a linked device. */
interface CompanionKeys {
    val deviceId: String
    /** Base64 uncompressed point. */
    val signingPublicB64: String
    /** Base64 uncompressed point. */
    val encryptionPublicB64: String
    /** DER ECDSA/SHA-256, which `/pairing/complete` accepts. */
    fun sign(data: ByteArray): ByteArray
    /** A fresh copy of the 32-byte scalar; the caller zeroes it. */
    fun encryptionPrivateRaw(): ByteArray
    /** Creates the identity unless one is stored. Only pairing calls it. */
    fun createIdentity()
    fun wipe()
}

/** Secret-at-rest storage for one set of rows, written and removed as a unit. */
interface KeyStoreRows {
    /** Null when nothing is stored; throws when something is stored but unreadable. */
    fun load(): Map<String, String>?
    /** Returns only once [rows] are durable. */
    fun save(rows: Map<String, String>)
    fun clear()
}

/**
 * Software P-256 pairs: HPKE needs the raw scalar, which the Keystore never gives out. Created only
 * by [createIdentity] and handed out only once saved. Using keys that are absent or damaged throws;
 * they are never silently replaced, because the server and the phone know the old ones, and a wiped
 * tablet must stay without any.
 */
open class SoftwareCompanionKeys(private val store: KeyStoreRows) : CompanionKeys {
    private var cached: Map<String, String>? = null

    override val deviceId get() = row(DEVICE_ID)
    override val signingPublicB64 get() = row(SIGNING_PUBLIC)
    override val encryptionPublicB64 get() = row(ENCRYPTION_PUBLIC)

    override fun sign(data: ByteArray): ByteArray {
        val pkcs8 = MessageCrypto.unb64(row(SIGNING_PRIVATE))
        val key = try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        } finally {
            pkcs8.fill(0)
        }
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(data)
            sign()
        }
    }

    override fun encryptionPrivateRaw(): ByteArray = MessageCrypto.unb64(row(ENCRYPTION_PRIVATE))

    @Synchronized
    override fun createIdentity() {
        if (cached != null || store.load() != null) return
        val created = create()
        store.save(created)
        cached = created
    }

    @Synchronized
    override fun wipe() {
        cached = null
        store.clear()
    }

    @Synchronized
    private fun row(name: String): String = rows().getValue(name)

    private fun rows(): Map<String, String> {
        cached?.let { return it }
        val stored = checkNotNull(store.load()) { "This device has no keys; pair first" }
        check(ROWS.all { !stored[it].isNullOrEmpty() }) { "Stored device keys are invalid; reset and pair again" }
        return stored.also { cached = it }
    }

    private fun create(): Map<String, String> {
        val signing = pair()
        val encryption = pair()
        val id = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val signingPrivate = signing.private.encoded
        val encryptionPrivate = P256.fixed((encryption.private as ECPrivateKey).s)
        return mapOf(
            DEVICE_ID to "tablet-$id",
            SIGNING_PRIVATE to MessageCrypto.b64(signingPrivate),
            SIGNING_PUBLIC to MessageCrypto.b64(P256.point(signing.public)),
            ENCRYPTION_PRIVATE to MessageCrypto.b64(encryptionPrivate),
            ENCRYPTION_PUBLIC to MessageCrypto.b64(P256.point(encryption.public)),
        ).also {
            signingPrivate.fill(0)
            encryptionPrivate.fill(0)
        }
    }

    private fun pair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private companion object {
        const val DEVICE_ID = "deviceId"
        const val SIGNING_PRIVATE = "signingPrivate"
        const val SIGNING_PUBLIC = "signingPublic"
        const val ENCRYPTION_PRIVATE = "encryptionPrivate"
        const val ENCRYPTION_PUBLIC = "encryptionPublic"
        val ROWS = listOf(DEVICE_ID, SIGNING_PRIVATE, SIGNING_PUBLIC, ENCRYPTION_PRIVATE, ENCRYPTION_PUBLIC)
    }
}
