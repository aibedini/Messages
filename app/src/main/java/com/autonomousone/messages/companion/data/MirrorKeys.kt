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
}

/** Keystore AES through [SecureStore]. */
class SecureStoreKeyWrapper : KeyWrapper {
    override fun wrap(raw: ByteArray): String =
        checkNotNull(SecureStore.encrypt(MessageCrypto.b64(raw))) { "Key could not be protected" }

    override fun unwrap(wrapped: String): ByteArray =
        MessageCrypto.unb64(checkNotNull(SecureStore.decrypt(wrapped)) { "Key could not be read" })
}

interface MirrorKeyRows {
    fun keyRow(kind: String, keyId: String): MirrorKey?
    fun putKey(row: MirrorKey)
}

/** The content keys granted to this tablet. Blocking; call off the main thread. */
class MirrorKeyStore(private val rows: MirrorKeyRows, private val wrapper: KeyWrapper) : ContentKeyLookup {

    /** Stores the key and zeroes [ContentKey.raw]. */
    fun install(key: ContentKey) {
        try {
            rows.putKey(MirrorKey(key.kind.name, key.keyId, key.scope, wrapper.wrap(key.raw)))
        } finally {
            key.raw.fill(0)
        }
    }

    override fun find(kind: KeyKind, keyId: String): ContentKey? =
        rows.keyRow(kind.name, keyId)?.let { ContentKey(kind, keyId, it.scope, wrapper.unwrap(it.wrappedKey)) }
}
