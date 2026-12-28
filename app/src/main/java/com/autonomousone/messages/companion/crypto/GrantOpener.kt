package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.Registry
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.proto.HpkeAead
import com.google.crypto.tink.proto.HpkeKdf
import com.google.crypto.tink.proto.HpkeKem
import com.google.crypto.tink.proto.HpkeParams
import com.google.crypto.tink.proto.HpkePrivateKey
import com.google.crypto.tink.proto.HpkePublicKey
import com.google.crypto.tink.shaded.protobuf.ByteString
import org.json.JSONObject
import java.security.PublicKey

/**
 * Verifies and unwraps the content keys the phone grants this device (port of `receiveKeyGrantPage`
 * in messageCrypto.ts). The pinned trust root's signature is checked before HPKE decapsulation, so the
 * server cannot invent a grant. [deviceId] is this tablet's own, and [privateKey] stays the caller's
 * to zero.
 */
class GrantOpener(
    private val deviceId: String,
    private val privateKey: ByteArray,
    private val publicPoint: ByteArray,
    private val pinned: PinnedPrimary,
) {
    private val root: PublicKey? =
        runCatching { P256.fromSpki(MessageCrypto.unb64(pinned.rootSpkiB64)) }.getOrNull()

    fun open(event: SyncEvent): GrantResult = try {
        openChecked(event)
    } catch (e: Rejected) {
        GrantResult.Invalid(e.reason)
    } catch (_: Exception) {
        GrantResult.Invalid("Invalid key grant")
    }

    private fun openChecked(event: SyncEvent): GrantResult {
        val o = envelope(event)
        val kind = o.opt("kind")
        val keyring = event.type == "KEYRING_ENTRY" && kind == "keyring-entry" && event.cryptoVersion == 2
        val history = event.type == "HISTORY_KEY_GRANT" && kind == "history-key-grant" && event.cryptoVersion == 3
        val conversation = (event.type == "KEY_GRANT" || event.type == "CONTACTS_KEY_GRANT") &&
            kind == "key-grant" && event.cryptoVersion == 1
        ensure(keyring || history || conversation, "Not a key grant")
        if (o.opt("deviceId") != deviceId) return GrantResult.ForOtherDevice
        val trustRoot = root
        if (trustRoot == null || pinned.deviceId != deviceId ||
            pinned.encryptionPublicKeyB64 != MessageCrypto.b64(publicPoint)
        ) {
            return GrantResult.Invalid(PIN_UNUSABLE)
        }
        return when {
            history -> history(o, trustRoot)
            keyring -> keyring(o, trustRoot)
            else -> conversation(o, trustRoot)
        }
    }

    private fun history(o: JSONObject, root: PublicKey): GrantResult {
        val sequence = o.safeInteger("trustSequence")?.takeIf { it >= 1 } ?: throw Rejected("Invalid trust sequence")
        // The server keeps the grants of earlier pairings of this device id. They cannot be installed
        // under the newer certificate and must not block the current grant in the same page.
        if (sequence < pinned.trustSequence) return GrantResult.PriorPairing
        val fields = arrayOf(
            o.string("keyId"), o.string("deviceId"), o.string("origin"), sequence.toString(),
            o.string("pairingTranscriptHash"), o.string("encryptionPublicKey"),
        )
        // The sequence rises when the phone changes this tablet's access; the pairing stays the same,
        // so everything else still has to be the pinned one. The caller rejects one that went back.
        ensure(
            fields[2] == pinned.webOrigin && fields[4] == pinned.transcriptHash &&
                fields[5] == pinned.encryptionPublicKeyB64,
            "History grant pairing binding mismatch",
        )
        val result = unwrap(o, root, "wrappedKey", "history-key", "v3", fields, KeyKind.HISTORY, fields[0], HISTORY_DOMAIN)
        return if (result is GrantResult.Installed) result.copy(trustSequence = sequence) else result
    }

    private fun keyring(o: JSONObject, root: PublicKey): GrantResult {
        val generation = o.safeInteger("generation") ?: throw Rejected("Invalid key generation")
        val fields = arrayOf(o.string("keyId"), o.string("domain"), o.string("deviceId"), generation.toString())
        return unwrap(o, root, "wrappedKey", "account-key", "v2", fields, KeyKind.ACCOUNT, fields[0], fields[1])
    }

    private fun conversation(o: JSONObject, root: PublicKey): GrantResult {
        val floor = o.safeInteger("historyFloor") ?: throw Rejected("Invalid history boundary")
        val fields = arrayOf(
            o.string("epochId"), o.string("conversationId"), o.string("deviceId"), o.string("category"),
            floor.toString(),
        )
        return unwrap(o, root, "wrappedCke", "CKE", "v1", fields, KeyKind.CONVERSATION, fields[0], fields[1])
    }

    /** Signature, then length, then HPKE; the domain strings are `GMweb-<name>[-signature]-<version>`. */
    private fun unwrap(
        o: JSONObject,
        root: PublicKey,
        wrappedField: String,
        name: String,
        version: String,
        fields: Array<String>,
        kind: KeyKind,
        keyId: String,
        scope: String,
    ): GrantResult {
        val wrapped = o.string(wrappedField)
        ensure(
            P256.verify(
                root,
                MessageCrypto.binding("GMweb-$name-signature-$version", *fields, wrapped),
                MessageCrypto.unb64(o.string("rootSignature")),
            ),
            "Invalid key grant signature",
        )
        val bytes = MessageCrypto.unb64(wrapped)
        ensure(bytes.size == WRAPPED_LENGTH, "Invalid HPKE grant length")
        val raw = hpkeOpen(privateKey, publicPoint, bytes, MessageCrypto.binding("GMweb-$name-$version", *fields))
        if (raw.size != 32) {
            raw.fill(0)
            throw Rejected("Invalid content key length")
        }
        return GrantResult.Installed(ContentKey(kind, keyId, scope, raw))
    }

    companion object {
        /** [GrantResult.Invalid.reason] when the pinned record, not the grant, is at fault. */
        const val PIN_UNUSABLE = "Pair again to verify the primary trust root"

        /** 65-byte encapsulated point, 32-byte key, 16-byte tag. */
        private const val WRAPPED_LENGTH = 113
        private const val HISTORY_DOMAIN = "READ_MESSAGES"

        /** RFC 9180 open, the counterpart of [MessageCrypto.wrapForDevice]. */
        internal fun hpkeOpen(privateKey: ByteArray, publicPoint: ByteArray, wrapped: ByteArray, info: ByteArray): ByteArray {
            require(privateKey.size == 32 && publicPoint.size == 65)
            HybridConfig.register()
            val params = HpkeParams.newBuilder().setKem(HpkeKem.DHKEM_P256_HKDF_SHA256)
                .setKdf(HpkeKdf.HKDF_SHA256).setAead(HpkeAead.AES_256_GCM).build()
            val public = HpkePublicKey.newBuilder().setVersion(0).setParams(params)
                .setPublicKey(ByteString.copyFrom(publicPoint)).build()
            val key = HpkePrivateKey.newBuilder().setVersion(0).setPublicKey(public)
                .setPrivateKey(ByteString.copyFrom(privateKey)).build()
            return Registry.getPrimitive(
                "type.googleapis.com/google.crypto.tink.HpkePrivateKey",
                key.toByteString(), HybridDecrypt::class.java,
            ).decrypt(wrapped, info)
        }
    }
}
