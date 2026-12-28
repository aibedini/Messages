package com.autonomousone.messages.companion.sync

import android.content.Context
import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.LinkEndedException
import com.autonomousone.messages.companion.crypto.AndroidCompanionKeys
import com.autonomousone.messages.companion.crypto.CompanionKeys
import com.autonomousone.messages.companion.crypto.EventDecryptor
import com.autonomousone.messages.companion.crypto.GrantOpener
import com.autonomousone.messages.companion.data.MirrorKeyStore
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.data.MirrorPage
import com.autonomousone.messages.companion.data.MirrorSyncStore
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.data.SecureStoreKeyWrapper
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.security.MessageCrypto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

data class SyncUiState(
    val syncing: Boolean = false,
    /** The first copy of the phone's messages (or a new one) is not complete yet. */
    val firstSync: Boolean = false,
    /** Snapshot rows loaded so far; the server gives no total. */
    val firstSyncRows: Long = 0,
    val lastSyncedAt: Long? = null,
    val error: SyncError? = null,
    val retryAfterMs: Long? = null,
    /** The last key sync failed or a grant could not be installed, so some messages may stay locked. */
    val keysDegraded: Boolean = false,
)

/**
 * @property newIncoming messages to notify, oldest first. Each is returned once, by one call.
 * @property caughtUp true when everything the server had is applied.
 */
data class SyncOutcome(val newIncoming: List<MirrorMessage>, val caughtUp: Boolean)

/** What one pass needs of the current link. [close] zeroes [privateKey]. */
class SyncSession(
    val deviceId: String,
    val api: SyncApi,
    val grants: GrantOpener,
    private val privateKey: ByteArray,
) {
    fun close() = privateKey.fill(0)

    companion object {
        /** Null unless linked. Blocking: reads the Keystore. */
        fun open(state: CompanionState, keys: CompanionKeys): SyncSession? {
            if (!state.isLinked) return null
            val pinned = checkNotNull(state.pinned) { "The link cannot be read" }
            val origin = checkNotNull(state.serverOrigin) { "The link cannot be read" }
            val privateKey = keys.encryptionPrivateRaw()
            val opener = GrantOpener(
                pinned.deviceId, privateKey, MessageCrypto.unb64(keys.encryptionPublicB64), pinned,
            )
            return SyncSession(pinned.deviceId, CompanionSyncApi(CompanionApi(origin, state::token)), opener, privateKey)
        }
    }
}

/** The mirror as one link writes it: reads are free, every write goes through the barrier. */
internal class Mirror(val store: MirrorSyncStore, private val barrier: CompanionBarrier, private val deviceId: String) {
    suspend fun <T> write(block: suspend MirrorSyncStore.() -> T): T = barrier.commit(deviceId) { store.block() }
}

/**
 * Brings the phone's messages into the mirror: keys, then a snapshot when there is none, then the
 * event pages after it, each acknowledged once committed.
 *
 * Only one pass runs at a time, and any number of calls during it cause exactly one more.
 *
 * A message is reported for notification when an event after the snapshot first made it readable, it
 * is still unread when a drain ends, and it is dated after the link (less a few minutes of clock
 * difference) and within the last two days, so re-sent history stays quiet.
 */
class PhoneMirrorSync(
    private val barrier: CompanionBarrier,
    private val store: MirrorSyncStore,
    private val keys: MirrorKeyStore,
    private val openSession: () -> SyncSession?,
    /** Called outside the barrier with the tablet id the server refused. */
    private val onRevoked: suspend (deviceId: String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private val requested = AtomicLong()
    private var served = 0L
    private var lastCaughtUp = false
    private var stateOwner: String? = null

    private val mutable = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = mutable.asStateFlow()

    private class Pass(val outcome: SyncOutcome, val revoked: String? = null)

    /** [reason] names the trigger for the caller's sake; nothing depends on it. */
    suspend fun sync(reason: String): SyncOutcome {
        val ticket = requested.incrementAndGet()
        val pass = mutex.withLock {
            // A pass that began after this call has already done its work.
            if (served >= ticket) return SyncOutcome(emptyList(), lastCaughtUp)
            val covers = requested.get()
            val pass = withContext(Dispatchers.IO) { barrier.cancellable { pass() } }
                ?: Pass(SyncOutcome(emptyList(), false)).also { mutable.value = SyncUiState() }
            served = covers
            lastCaughtUp = pass.outcome.caughtUp
            pass
        }
        pass.revoked?.let { deviceId ->
            try {
                onRevoked(deviceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed wipe leaves the tablet unlinking; it is finished at the next start.
                mutable.update { it.copy(error = SyncError.STORAGE) }
            }
        }
        return pass.outcome
    }

    private suspend fun pass(): Pass {
        val stopped = Pass(SyncOutcome(emptyList(), false))
        var session: SyncSession? = null
        var keySync: KeySync? = null
        try {
            session = openSession() ?: return stopped
            if (stateOwner != session.deviceId) {
                stateOwner = session.deviceId
                mutable.value = SyncUiState()
            }
            mutable.update { it.copy(syncing = true) }
            val mirror = Mirror(store, barrier, session.deviceId)
            keySync = KeySync(session.api, session.grants, mirror, keys)
            val drained = drain(session, mirror, keySync)
            mutable.update {
                it.copy(
                    firstSync = false, lastSyncedAt = clock(), retryAfterMs = null,
                    // The one key failure that waiting does not cure is told to the user.
                    error = drained.keyError.takeIf { error -> error == SyncError.UPDATE_REQUIRED },
                    keysDegraded = it.keysDegraded || keySync.degraded,
                )
            }
            return Pass(SyncOutcome(drained.incoming, true))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncRevoked) {
            return Pass(stopped.outcome, session?.deviceId)
        } catch (e: LinkEndedException) {
            mutable.value = SyncUiState()
            return stopped
        } catch (e: SyncFailure) {
            mutable.update { it.copy(error = e.error, retryAfterMs = e.retryAfterMs) }
            return stopped
        } catch (e: Exception) {
            mutable.update { it.copy(error = SyncError.STORAGE, retryAfterMs = null) }
            return stopped
        } finally {
            mutable.update { it.copy(syncing = false) }
            session?.close()
        }
    }

    private class Drained(val incoming: List<MirrorMessage>, val keyError: SyncError?)

    private suspend fun drain(session: SyncSession, mirror: Mirror, keySync: KeySync): Drained {
        val linkedAt = store.meta(LINKED_AT)?.toLong()
            ?: clock().also { now -> mirror.write { putMeta(MirrorMeta(LINKED_AT, now.toString())) } }
        // Messages replicate even when keys cannot be fetched: they wait, locked.
        val keyFailure = try {
            keySync.refresh()
            null
        } catch (e: SyncFailure) {
            e
        } catch (e: SnapshotNeeded) {
            null
        }
        mutable.update { it.copy(keysDegraded = keyFailure != null) }

        val decryptor = EventDecryptor(keys)
        val snapshot = SnapshotBootstrap(session.api, mirror, decryptor) { rows ->
            mutable.update { it.copy(firstSyncRows = rows) }
        }
        var restarts = 0
        while (true) {
            try {
                if (!SnapshotBootstrap.isComplete(mirror)) {
                    mutable.update { it.copy(firstSync = true) }
                    snapshot.run()
                    mutable.update { it.copy(firstSync = false) }
                }
                delta(session.api, mirror, keySync, decryptor)
                break
            } catch (e: SnapshotNeeded) {
                if (++restarts > MAX_RESTARTS) throw SyncFailure(SyncError.SERVER)
                SnapshotBootstrap.invalidate(mirror)
            }
        }
        retryLocked(mirror, decryptor)
        return Drained(arrivals(mirror, linkedAt), keyFailure?.error)
    }

    /** Port of `replica-sync.ts`: rows and cursor commit together, then the server is told. */
    private suspend fun delta(api: SyncApi, mirror: Mirror, keySync: KeySync, decryptor: EventDecryptor) {
        while (true) {
            coroutineContext.ensureActive()
            val cursor = store.meta(SnapshotBootstrap.DELTA_CURSOR)?.toLong() ?: 0
            val generation = store.meta(SnapshotBootstrap.GENERATION).orEmpty()
            val version = store.meta(SnapshotBootstrap.VERSION)?.toLong() ?: 0
            val page = api.sync(cursor, DELTA_PAGE).value()
            val theirs = SyncWire.text(page, "replicaGeneration")
            if (theirs != null && (theirs != generation || SyncWire.number(page, "snapshotVersion") != version)) {
                throw SnapshotNeeded()
            }
            val events = SyncWire.events(page)
            SyncWire.requireSupported(events)
            if (events.isEmpty()) {
                ack(api, cursor, generation, version)
                return
            }
            val next = SyncWire.integer(page, "nextCursor")
            requireValid(next > cursor && events.all { it.sequence > cursor && it.sequence <= next })
            keySync.install(events)
            val decoded = SyncWire.decrypt(decryptor, events)
            val baseline = baseline()
            mirror.write { applyPage(decoded, mapOf(SnapshotBootstrap.DELTA_CURSOR to next.toString()), baseline) }
            ack(api, next, generation, version)
            if (page.opt("hasMore") != true) return
        }
    }

    private suspend fun baseline(): Long = store.meta(SnapshotBootstrap.BASELINE)?.toLong() ?: 0

    /** The acknowledgement only lets the server compact, so a failed one is left for the next page. */
    private suspend fun ack(api: SyncApi, cursor: Long, generation: String, version: Long) {
        if (generation.isEmpty()) return
        val result = api.ack(cursor, generation, version)
        if (result == ApiResult.Revoked || result == ApiResult.SnapshotRequired) result.value()
    }

    /**
     * After a new key, tries the locked rows again: a bounded number per pass, continuing in the next
     * one, so rows that stay locked are not read on every sync.
     */
    private suspend fun retryLocked(mirror: Mirror, decryptor: EventDecryptor) {
        var after = store.meta(KeySync.RETRY_LOCKED) ?: return
        val baseline = baseline()
        repeat(LOCKED_PAGES) {
            coroutineContext.ensureActive()
            val page = store.lockedEvents(after.ifEmpty { null }, LOCKED_PAGE)
            val opened = SyncWire.decrypt(decryptor, page.events).filter { it.payload != null }
            if (opened.isNotEmpty()) mirror.write { applyPage(opened, emptyMap(), baseline) }
            val next = page.next
            if (next == null) {
                mirror.write { deleteMeta(KeySync.RETRY_LOCKED) }
                return
            }
            after = next
            mirror.write { putMeta(MirrorMeta(KeySync.RETRY_LOCKED, next)) }
        }
    }

    /** Asked at the end of a drain, so what a later page read, deleted or revived is judged as it is now. */
    private suspend fun arrivals(mirror: Mirror, linkedAt: Long): List<MirrorMessage> {
        val stored = store.meta(MirrorPage.ARRIVED) ?: return emptyList()
        val oldest = maxOf(linkedAt - CLOCK_SKEW_MS, clock() - MAX_NOTIFY_AGE_MS)
        val live = store.stillUnread(MirrorPage.arrivedIds(stored))
            .filter { it.dateMs >= oldest }
            .sortedBy { it.dateMs }
        mirror.write { deleteMeta(MirrorPage.ARRIVED) }
        return live
    }

    companion object {
        private const val LINKED_AT = "sync.linkedAt"
        private const val DELTA_PAGE = 500
        private const val MAX_RESTARTS = 2
        private const val LOCKED_PAGE = 200
        private const val LOCKED_PAGES = 10
        private const val CLOCK_SKEW_MS = 5 * 60_000L
        private const val MAX_NOTIFY_AGE_MS = 48 * 3_600_000L

        @Volatile private var instance: PhoneMirrorSync? = null

        fun get(context: Context): PhoneMirrorSync = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: run {
                val dao = PhoneMirrorDatabase.get(app).dao()
                PhoneMirrorSync(
                    barrier = CompanionBarrier.get(app),
                    store = dao,
                    keys = MirrorKeyStore(dao, SecureStoreKeyWrapper()),
                    openSession = { SyncSession.open(CompanionState.get(app), AndroidCompanionKeys.get(app)) },
                    onRevoked = { CompanionUnlinker.get(app).unlink(it, notifyServer = false) },
                ).also { instance = it }
            }
        }
    }
}
