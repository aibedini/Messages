package com.autonomousone.messages.companion

import android.content.Context
import com.autonomousone.messages.companion.crypto.KeyStoreRows
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.crypto.PreferencesRows
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [UNLINKING]: the wipe has been decided and is not finished; it can only end in [NONE]. */
enum class LinkStatus { NONE, LINKED, UNLINKING }

/** Everything a verified pairing produces. [pinned]'s device id is this tablet's. */
data class LinkRecord(
    val serverOrigin: String,
    val token: String,
    val certificate: String,
    val capabilities: Set<String>,
    val pinned: PinnedPrimary,
) {
    override fun toString() = "LinkRecord(token and keys not shown)"
}

/** [KeyStoreRows] that can say whether a set is stored without reading it. */
interface LinkRows : KeyStoreRows {
    fun present(): Boolean

    /** Whether [markUnlinking] was saved. Reads no secret. */
    fun unlinking(): Boolean

    /** One durable write that keeps the rows. [save] and [clear] remove the mark. */
    fun markUnlinking()
}

/**
 * Whether this install is a tablet linked to a phone, and what it needs to talk to the server.
 *
 * The link is one set of rows written as a unit, so it is either whole or absent: a process death
 * during pairing leaves [LinkStatus.NONE]. [isCompanion] and [isLinked] never touch the Keystore
 * and are safe on the main thread; every other member reads sealed values, so call them off it. A
 * link whose values cannot be read stays LINKED (the gateway must stay off) and reports nulls.
 *
 * [isCompanion] keeps the gateway off, also while unlinking. Syncing, sending and key use are allowed
 * only while [isLinked], and writes to the mirror only through [CompanionBarrier].
 */
class CompanionState(private val rows: LinkRows, private val onStatus: (LinkStatus) -> Unit = {}) {

    private val mutable = MutableStateFlow(
        when {
            !rows.present() -> LinkStatus.NONE
            rows.unlinking() -> LinkStatus.UNLINKING
            else -> LinkStatus.LINKED
        },
    )
    private var cached: LinkRecord? = null

    val status: StateFlow<LinkStatus> = mutable.asStateFlow()
    val isCompanion: Boolean get() = mutable.value != LinkStatus.NONE
    val isLinked: Boolean get() = mutable.value == LinkStatus.LINKED

    fun isLinkedAs(deviceId: String): Boolean = isLinked && this.deviceId == deviceId

    init {
        onStatus(mutable.value)
    }

    val serverOrigin: String? get() = record()?.serverOrigin
    val deviceId: String? get() = record()?.pinned?.deviceId
    val pinned: PinnedPrimary? get() = record()?.pinned
    val capabilities: Set<String> get() = record()?.capabilities.orEmpty()
    val certificate: String? get() = record()?.certificate
    fun token(): String? = record()?.token

    @Synchronized
    fun link(record: LinkRecord) {
        check(mutable.value != LinkStatus.UNLINKING) { "An unlink is not finished" }
        try {
            rows.save(encode(record))
        } catch (e: Exception) {
            runCatching { rows.clear() }
            throw e
        }
        cached = record
        publish(LinkStatus.LINKED)
    }

    /** What the phone has since allowed. Nothing else of the link changes, and only a live one does. */
    @Synchronized
    fun updateCapabilities(deviceId: String, capabilities: Set<String>) {
        if (mutable.value != LinkStatus.LINKED) return
        val current = record()?.takeIf { it.pinned.deviceId == deviceId } ?: return
        if (current.capabilities == capabilities) return
        val updated = current.copy(capabilities = capabilities)
        rows.save(encode(updated))
        cached = updated
    }

    /** Saved before anything is told or wiped, so a process death cannot bring the link back. */
    @Synchronized
    fun markUnlinking() {
        if (mutable.value == LinkStatus.NONE) return
        rows.markUnlinking()
        publish(LinkStatus.UNLINKING)
    }

    @Synchronized
    fun clear() {
        rows.clear()
        cached = null
        publish(LinkStatus.NONE)
    }

    private fun publish(status: LinkStatus) {
        mutable.value = status
        onStatus(status)
    }

    @Synchronized
    private fun record(): LinkRecord? =
        cached ?: runCatching { rows.load()?.let(::decode) }.getOrNull().also { cached = it }

    private fun encode(r: LinkRecord) = mapOf(
        "serverOrigin" to r.serverOrigin,
        "token" to r.token,
        "certificate" to r.certificate,
        "capabilities" to r.capabilities.joinToString(","),
        "deviceId" to r.pinned.deviceId,
        "rootSpki" to r.pinned.rootSpkiB64,
        "webOrigin" to r.pinned.webOrigin,
        "trustSequence" to r.pinned.trustSequence.toString(),
        "transcriptHash" to r.pinned.transcriptHash,
        "encryptionPublicKey" to r.pinned.encryptionPublicKeyB64,
    )

    private fun decode(m: Map<String, String>) = LinkRecord(
        serverOrigin = m.getValue("serverOrigin"),
        token = m.getValue("token"),
        certificate = m.getValue("certificate"),
        capabilities = m.getValue("capabilities").split(',').filter(String::isNotEmpty).toSet(),
        pinned = PinnedPrimary(
            deviceId = m.getValue("deviceId"),
            rootSpkiB64 = m.getValue("rootSpki"),
            webOrigin = m.getValue("webOrigin"),
            trustSequence = m.getValue("trustSequence").toLong(),
            transcriptHash = m.getValue("transcriptHash"),
            encryptionPublicKeyB64 = m.getValue("encryptionPublicKey"),
        ),
    )

    companion object {
        /**
         * [isCompanion] for code with no Context at hand. False until [get] first runs, which
         * `MessagesApp.onCreate` does before anything else can.
         */
        @Volatile var processLinked = false
            private set

        @Volatile private var instance: CompanionState? = null

        /** Test seam for the entry points that look the state up through [get]. */
        internal fun install(state: CompanionState?) {
            instance = state
        }

        fun get(context: Context): CompanionState = instance ?: synchronized(this) {
            instance ?: CompanionState(PreferencesRows(context.applicationContext, "companion_state")) {
                processLinked = it != LinkStatus.NONE
            }.also { instance = it }
        }
    }
}
