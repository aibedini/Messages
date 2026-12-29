package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.crypto.GrantOpener
import com.autonomousone.messages.companion.crypto.GrantResult
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.data.MirrorKeyStore
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.security.EventCryptoPolicy
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Installs the content keys the phone granted (port of `key-sync.ts`). A key cursor moves only when
 * everything up to it was installed or is not meant for this pairing.
 */
internal class KeySync(
    private val api: SyncApi,
    private val opener: GrantOpener,
    private val mirror: Mirror,
    private val keys: MirrorKeyStore,
    private val timeoutMs: Long,
    /** The trust sequence of the link; a grant above it was signed after an access change. */
    private val linkTrustSequence: Long,
    private val onAccessMoved: () -> Unit,
) {
    /** True once a grant of a newer state of the access was installed. */
    var accessMoved = false
        private set

    /** True when the last [refresh] read every grant there is, whether or not each installed. */
    var complete = false
        private set

    /** True once a grant could not be installed. */
    var degraded = false
        private set

    /**
     * Once there are keys, messages can be read without this, so a request that hangs is given up
     * after [timeoutMs]; the first keys are waited for.
     */
    private var bounded = false

    suspend fun refresh() {
        complete = false
        bounded = !keys.isEmpty()
        // Both are read whatever the first one holds; a grant that cannot be installed is reported
        // once everything else is in.
        val keyringRejected = keyring()
        val grantsRejected = grants()
        complete = true
        if (keyringRejected || grantsRejected) {
            // The cursors have passed it, so a later refresh in this pass would not see it again.
            degraded = true
            throw SyncFailure(SyncError.KEYS)
        }
    }

    /** For a server that was restored: its sequences can be lower than the stored cursors. */
    suspend fun reset() = mirror.write {
        deleteMeta(KEYRING_CURSOR)
        deleteMeta(GRANT_CURSOR)
    }

    private suspend fun request(call: suspend () -> ApiResult<JSONObject>): JSONObject {
        if (!bounded) return call().value()
        return (withTimeoutOrNull(timeoutMs) { call() } ?: throw SyncFailure(SyncError.NETWORK)).value()
    }

    /**
     * The account keyring is small and whole in one page.
     *
     * @return true when it held a grant that cannot be installed.
     */
    private suspend fun keyring(): Boolean {
        val page = request { api.keyring(KEYRING_LIMIT) }
        requireValid(page.opt("hasMore") == false)
        val events = SyncWire.events(page)
        SyncWire.requireSupported(events)
        requireValid(events.all { it.type == "KEYRING_ENTRY" || it.type == "HISTORY_KEY_GRANT" })
        val next = SyncWire.integer(page, "nextCursor")
        if (next <= (mirror.store.meta(KEYRING_CURSOR)?.toLong() ?: 0)) return false
        var rejected = false
        for (event in events) {
            when (val result = open(event)) {
                is GrantResult.Installed -> add(result)
                GrantResult.PriorPairing -> Unit
                else -> rejected = true
            }
        }
        mirror.write { putMeta(MirrorMeta(KEYRING_CURSOR, next.toString())) }
        return rejected
    }

    /** With an unusable pin no grant says anything, so no cursor may pass one. */
    private fun open(event: SyncEvent): GrantResult {
        val result = opener.open(event)
        if (result is GrantResult.Invalid && result.reason == GrantOpener.PIN_UNUSABLE) {
            throw SyncFailure(SyncError.KEYS)
        }
        return result
    }

    /** Conversation grants of older phones, paged. */
    private suspend fun grants(): Boolean {
        var cursor = mirror.store.meta(GRANT_CURSOR)?.toLong() ?: 0
        var rejected = false
        while (true) {
            val page = request { api.keyGrants(cursor, GRANT_PAGE) }
            val events = SyncWire.events(page)
            if (events.isEmpty()) return rejected
            val next = SyncWire.integer(page, "nextCursor")
            requireValid(
                next > cursor && events.all {
                    it.sequence > cursor && it.sequence <= next &&
                        (it.type == "KEY_GRANT" || it.type == "CONTACTS_KEY_GRANT")
                },
            )
            SyncWire.requireSupported(events)
            for (event in events) {
                val result = open(event)
                if (result is GrantResult.Installed) add(result) else rejected = true
            }
            cursor = next
            mirror.write { putMeta(MirrorMeta(GRANT_CURSOR, next.toString())) }
            if (page.opt("hasMore") != true) return rejected
        }
    }

    /**
     * Grants that arrive in the message stream, so the messages beside them open at once. The stream
     * carries every device's grants; the cursors above are what decide, so a bad one only degrades.
     */
    suspend fun install(events: List<SyncEvent>) {
        for (event in events) {
            if (event.type !in EventCryptoPolicy.keyVersions) continue
            when (val result = opener.open(event)) {
                is GrantResult.Installed -> add(result)
                is GrantResult.Invalid -> degraded = true
                GrantResult.ForOtherDevice, GrantResult.PriorPairing -> Unit
            }
        }
    }

    /** A history grant signed for an earlier state of the access than one accepted is a replay. */
    private suspend fun add(grant: GrantResult.Installed) {
        val key = grant.key
        try {
            mirror.write {
                val sequence = grant.trustSequence
                if (sequence != null) {
                    val highest = meta(TRUST_SEQUENCE)?.toLong() ?: 0
                    if (sequence < highest) return@write
                    if (sequence > highest) {
                        putMeta(MirrorMeta(TRUST_SEQUENCE, sequence.toString()))
                        if (sequence > linkTrustSequence) {
                            accessMoved = true
                            onAccessMoved()
                        }
                    }
                }
                // Marked before the key is stored: a death in between must not skip the walk.
                if (!keys.has(key.kind, key.keyId)) {
                    // A walk under way is finished first, then run once more.
                    val walk = meta(RETRY_LOCKED)
                    if (walk == null) putMeta(MirrorMeta(RETRY_LOCKED, ""))
                    else if (walk.isNotEmpty()) putMeta(MirrorMeta(WALK_AGAIN, "1"))
                    if (key.scope in CONTACT_SCOPES) putMeta(MirrorMeta(ContactsBootstrap.PENDING, "1"))
                }
                keys.install(key)
            }
        } finally {
            key.raw.fill(0)
        }
    }

    companion object {
        private const val KEYRING_CURSOR = "keys.keyringCursor"
        private const val GRANT_CURSOR = "keys.grantCursor"
        private const val KEYRING_LIMIT = 1000
        private const val GRANT_PAGE = 100
        private const val TRUST_SEQUENCE = "keys.trustSequence"

        /** The account key's domain, and the conversation of an older phone's contacts grant. */
        private val CONTACT_SCOPES = setOf("CONTACTS_READ", "contacts")

        /** Set when a new key arrived while a walk was part way. */
        const val WALK_AGAIN = "keys.retryAgain"

        /** Present while locked rows still have to be tried with a new key; holds the walk position. */
        const val RETRY_LOCKED = "keys.retryLocked"
    }
}
