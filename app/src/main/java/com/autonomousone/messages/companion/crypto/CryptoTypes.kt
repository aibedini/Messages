package com.autonomousone.messages.companion.crypto

import org.json.JSONObject

/** One server sync event; [ciphertext] is the base64 envelope, still opaque here. */
data class SyncEvent(
    val sequence: Long, val eventId: String, val type: String, val aggregateId: String?,
    val messageId: String?, val ciphertext: String, val encoding: String, val schemaVersion: Int,
    val cryptoVersion: Int, val createdAt: Long, val revision: Long?, val sortKey: Long?,
    /** The phone's outbox enqueue order; 0 when the server did not send it. */
    val sourceOrder: Long = 0,
)

/** What pairing verified and stored about the phone; every key grant is checked against it. */
data class PinnedPrimary(
    val deviceId: String, val rootSpkiB64: String, val webOrigin: String,
    val trustSequence: Long, val transcriptHash: String, val encryptionPublicKeyB64: String,
)

enum class KeyKind { CONVERSATION, ACCOUNT, HISTORY }

/**
 * A content key. [scope] is the conversation id for [KeyKind.CONVERSATION], otherwise the capability
 * domain. Whoever receives it from [GrantOpener] owns [raw] and zeroes it once it is stored.
 */
data class ContentKey(val kind: KeyKind, val keyId: String, val scope: String, val raw: ByteArray)

/**
 * [Invalid] with [GrantOpener.PIN_UNUSABLE] (no usable trust root, or a pin that is not this tablet's)
 * says nothing about the grant: the caller must not advance the key cursor past it.
 */
sealed interface GrantResult {
    /** [trustSequence] is the one a history grant was signed for; other grants carry none. */
    data class Installed(val key: ContentKey, val trustSequence: Long? = null) : GrantResult
    data object ForOtherDevice : GrantResult
    data object PriorPairing : GrantResult
    data class Invalid(val reason: String) : GrantResult
}

fun interface ContentKeyLookup {
    fun find(kind: KeyKind, keyId: String): ContentKey?
}

sealed interface Decrypted {
    data class Ok(val payload: JSONObject) : Decrypted
    data class Locked(val reason: String) : Decrypted
    data class Invalid(val reason: String) : Decrypted
}
