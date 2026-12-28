package com.autonomousone.messages.companion.crypto

import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.PairingCapabilityContract
import com.autonomousone.messages.security.PrimaryTrustRoot
import org.json.JSONObject

/**
 * What the phone has since allowed this tablet, from the trust statements it signs after "Manage".
 * The server relays them and narrows what it allows to match; only the pinned root's signature makes
 * one count, and none carries key material.
 */
object AccessStatements {
    private const val CHANGED = "DEVICE_CAPABILITIES_CHANGED"

    /** What one signed statement gives, and the sequence the phone signed it at. */
    data class Change(val trustSequence: Long, val capabilities: Set<String>)

    /** The newest statement for [pinned] signed after [after], or null. */
    fun newest(statements: List<JSONObject>, pinned: PinnedPrimary, after: Long): Change? =
        statements
            .mapNotNull { it.optJSONObject("payload") }
            .filter {
                it.opt("deviceId") == pinned.deviceId && it.opt("operation") == CHANGED &&
                    (it.safeInteger("trustSequence") ?: 0) > maxOf(after, pinned.trustSequence)
            }
            .sortedByDescending { it.safeInteger("trustSequence") }
            .firstNotNullOfOrNull { statement ->
                val sequence = statement.safeInteger("trustSequence")
                if (sequence == null || !signed(statement, pinned)) null else Change(sequence, capabilities(statement))
            }

    private fun signed(statement: JSONObject, pinned: PinnedPrimary): Boolean = runCatching {
        P256.verify(
            P256.fromSpki(MessageCrypto.unb64(pinned.rootSpkiB64)),
            PrimaryTrustRoot.canonicalTrustStatement(statement).toByteArray(Charsets.UTF_8),
            MessageCrypto.unb64(statement.string("rootSignature")),
        )
    }.getOrDefault(false)

    private fun capabilities(statement: JSONObject): Set<String> {
        val array = statement.optJSONArray("capabilities") ?: return emptySet()
        return (0 until array.length()).mapNotNullTo(HashSet()) { index ->
            (array.opt(index) as? String)?.takeIf { it in PairingCapabilityContract.ALLOWLISTED_BY_ANDROID }
        }
    }
}
