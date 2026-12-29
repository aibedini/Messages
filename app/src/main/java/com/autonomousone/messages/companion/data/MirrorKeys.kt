package com.autonomousone.messages.companion.data

import com.autonomousone.messages.companion.crypto.ContentKey
import com.autonomousone.messages.companion.crypto.ContentKeyLookup
import com.autonomousone.messages.companion.crypto.KeyKind
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.utils.SecureStore

/** Protects content keys at rest. Both calls throw when the platform store cannot answer. */
interface KeyWrapper {
    fun wrap(raw: ByteArray): String
    fun unwrap(wrapped: String): ByteArray
    /** Drops any plaintext cached for [wrapped]. */
    fun forget(wrapped: String)
}

/** Keystore AES through [SecureStore]. */
class SecureStoreKeyWrapper : KeyWrapper {
    override fun wrap(raw: ByteArray): String =
        checkNotNull(SecureStore.encrypt(MessageCrypto.b64(raw))) { "Key could not be protected" }

    override fun unwrap(wrapped: String): ByteArray =
        MessageCrypto.unb64(checkNotNull(SecureStore.decrypt(wrapped)) { "Key could not be read" })

    override fun forget(wrapped: String) = SecureStore.forget(wrapped)
}

interface MirrorKeyRows {
    fun keyRow(kind: String, keyId: String): MirrorKey?
    fun putKey(row: MirrorKey)
    fun allKeys(): List<MirrorKey>
}

/** The content keys granted to this tablet. Blocking; call off the main thread. */
class MirrorKeyStore(private val rows: MirrorKeyRows, private val wrapper: KeyWrapper) : ContentKeyLookup {

    /** Stores the key and zeroes [ContentKey.raw]. */
    fun install(key: ContentKey) {
        try {
            val previous = rows.keyRow(key.kind.name, key.keyId)?.wrappedKey
            rows.putKey(MirrorKey(key.kind.name, key.keyId, key.scope, wrapper.wrap(key.raw)))
            // Wrapping again gives new text; the old one would stay cached past unlink.
            previous?.let(wrapper::forget)
        } finally {
            key.raw.fill(0)
        }
    }

    fun isEmpty(): Boolean = rows.allKeys().isEmpty()

    fun has(kind: KeyKind, keyId: String): Boolean = rows.keyRow(kind.name, keyId) != null

    /** For unlink, before the rows are deleted. */
    fun forgetCached() = rows.allKeys().forEach { wrapper.forget(it.wrappedKey) }

    override fun find(kind: KeyKind, keyId: String): ContentKey? =
        rows.keyRow(kind.name, keyId)?.let { ContentKey(kind, keyId, it.scope, wrapper.unwrap(it.wrappedKey)) }
}
