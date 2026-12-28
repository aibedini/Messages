package com.autonomousone.messages.companion.sync

import android.content.Context
import android.os.SystemClock
import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.CompanionUnlinker
import com.autonomousone.messages.companion.LinkEndedException
import com.autonomousone.messages.companion.crypto.AccessStatements
import com.autonomousone.messages.companion.crypto.AndroidCompanionKeys
import com.autonomousone.messages.companion.crypto.CompanionKeys
import com.autonomousone.messages.companion.crypto.GrantOpener
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.crypto.SyncEvent
import com.autonomousone.messages.companion.data.MirrorEvent
import com.autonomousone.messages.companion.data.MirrorKeyStore
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.data.MirrorMeta
import com.autonomousone.messages.companion.data.MirrorPage
import com.autonomousone.messages.companion.data.MirrorProjector
import com.autonomousone.messages.companion.data.MirrorSyncStore
import com.autonomousone.messages.companion.data.PhoneMirrorDatabase
import com.autonomousone.messages.companion.data.SecureStoreKeyWrapper
import com.autonomousone.messages.companion.net.ApiResult
import com.autonomousone.messages.companion.net.CompanionApi
import com.autonomousone.messages.security.MessageCrypto
import com.autonomousone.messages.security.PairingCapabilityContract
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
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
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
 * @property newIncoming messages to notify, oldest first. They are returned again by later syncs
 * until [PhoneMirrorSync.confirmNotified] is called for them; also present when a pass failed part
 * way.
 * @property caughtUp true when everything the server had is applied and no locked row still waits to
 * be tried with a new key.
 * @property moreToDo the pass stopped early so that [newIncoming] can be notified now; call
 * [PhoneMirrorSync.sync] again, after confirming, for the rest.
 */
data class SyncOutcome(
    val newIncoming: List<MirrorMessage>,
    val caughtUp: Boolean,
    val moreToDo: Boolean = false,
)

/** What one pass needs of the current link. [close] zeroes [privateKey]. */
class SyncSession(
    val deviceId: String,
    val api: SyncApi,
    val grants: GrantOpener,
    private val privateKey: ByteArray,
    /** Whether the phone granted this tablet its contacts. */
    val readsContacts: Boolean,
    val pinned: PinnedPrimary,
    /** For a "From now on" link, when the phone signed it: nothing older is granted. Else null. */
    val historyFrom: Long?,
) {
    fun close() = privateKey.fill(0)

    companion object {
        const val CONTACTS_READ = "CONTACTS_READ"

        /** From the certificate that was verified at pairing. */
        internal fun historyFrom(certificate: String?): Long? {
            val signed = certificate?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
            if (signed.opt("historyGrant") != PairingCapabilityContract.HISTORY_FROM_NOW_ON) return null
            return (signed.opt("issuedAt") as? Number)?.toLong()
        }

        /** Null unless linked. Blocking: reads the Keystore. */
        fun open(state: CompanionState, keys: CompanionKeys): SyncSession? {
            if (!state.isLinked) return null
            val pinned = checkNotNull(state.pinned) { "The link cannot be read" }
            val origin = checkNotNull(state.serverOrigin) { "The link cannot be read" }
            val privateKey = keys.encryptionPrivateRaw()
            val opener = GrantOpener(
                pinned.deviceId, privateKey, MessageCrypto.unb64(keys.encryptionPublicB64), pinned,
            )
            return SyncSession(
                pinned.deviceId, CompanionSyncApi(CompanionApi(origin, state::token)), opener, privateKey,
                readsContacts = CONTACTS_READ in state.capabilities,
                pinned = pinned,
                historyFrom = historyFrom(state.certificate),
            )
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
 * difference) and within the last two days, so re-sent history stays quiet. It stays on record
 * until the caller confirms it, so a process death before the notification loses nothing.
 */
class PhoneMirrorSync(
    private val barrier: CompanionBarrier,
    private val store: MirrorSyncStore,
    private val keys: MirrorKeyStore,
    private val openSession: () -> SyncSession?,
    /** Called outside the barrier with the tablet id the server refused. */
    private val onRevoked: suspend (deviceId: String) -> Unit,
    /** Finishes an unlink left part way; does nothing when there is none. */
    private val finishUnlink: suspend () -> Unit,
    /** Stores what the phone has since allowed the tablet with this id. */
    private val saveAccess: (deviceId: String, capabilities: Set<String>) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Monotonic milliseconds, for waiting: the wall clock can be set. */
    private val elapsed: () -> Long = { System.nanoTime() / 1_000_000 },
    private val keyTimeoutMs: Long = KEY_TIMEOUT_MS,
) {
    private val mutex = Mutex()
    private val requested = AtomicLong()
    private var served = 0L
    private var lastCaughtUp = false
    @Volatile private var stateOwner: String? = null
    /** The end of the server's last 429 window, on [elapsed]. */
    private var blockedUntil: Long? = null

    /** Arrivals already handed to a caller: a pass stops early only for others. */
    private val reported: MutableSet<String> = ConcurrentHashMap.newKeySet()
    internal val reportedCount get() = reported.size

    /** When, on [elapsed], the phone's statements were last read. Null: read them at the next pass. */
    @Volatile private var accessReadAt: Long? = null

    /** The server refused something, or the app came to the front: access may have changed. */
    fun accessStale() {
        accessReadAt = null
    }

    private val mutable = MutableStateFlow(SyncUiState())
    val state: StateFlow<SyncUiState> = mutable.asStateFlow()

    private class Pass(val outcome: SyncOutcome, val revoked: String? = null)

    /** [reason] names the trigger; someone at the screen also has the access read again. */
    suspend fun sync(reason: String): SyncOutcome {
        if (reason in AT_THE_SCREEN) accessStale()
        // With a wipe still failing there is nothing to sync, and its error has to stay visible.
        if (!guarded(finishUnlink)) return SyncOutcome(emptyList(), false)
        val ticket = requested.incrementAndGet()
        val pass = mutex.withLock {
            // A pass that began after this call has already done its work.
            if (served >= ticket) return SyncOutcome(emptyList(), lastCaughtUp)
            val covers = requested.get()
            val pass = withContext(Dispatchers.IO) { barrier.cancellable { pass() } }
                ?: Pass(SyncOutcome(emptyList(), false)).also {
                    mutable.value = SyncUiState()
                    blockedUntil = null
                }
            pass.outcome.newIncoming.forEach { reported += it.messageId }
            // A pass that stopped early did not do the work of the calls that wait for it.
            if (!pass.outcome.moreToDo) served = covers
            lastCaughtUp = pass.outcome.caughtUp
            pass
        }
        pass.revoked?.let { deviceId -> guarded { onRevoked(deviceId) } }
        return pass.outcome
    }

    /** A failed wipe leaves the tablet unlinking; the next sync or start tries again. */
    private suspend fun guarded(unlinkWork: suspend () -> Unit): Boolean =
        try {
            unlinkWork()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            mutable.update { it.copy(error = SyncError.STORAGE) }
            false
        }

    /** The caller has shown notifications for [messageIds]; they are not returned again. */
    suspend fun confirmNotified(messageIds: Collection<String>) {
        val owner = stateOwner ?: return
        if (messageIds.isEmpty()) return
        try {
            withContext(Dispatchers.IO) {
                Mirror(store, barrier, owner).write { keepArrived { it !in messageIds } }
            }
            // Only now are they never returned again; until then a pass must not stop early for them.
            reported.removeAll(messageIds.toSet())
        } catch (e: LinkEndedException) {
            // Nothing left to remember.
        }
    }

    private suspend fun pass(): Pass {
        val stopped = Pass(SyncOutcome(emptyList(), false))
        var session: SyncSession? = null
        var mirror: Mirror? = null
        try {
            session = openSession() ?: return stopped
            if (stateOwner != session.deviceId) {
                stateOwner = session.deviceId
                mutable.value = SyncUiState()
                blockedUntil = null
                reported.clear()
                accessReadAt = null
            }
            if (blockedUntil?.let { elapsed() < it } == true) return stopped
            mutable.update { it.copy(syncing = true) }
            mirror = Mirror(store, barrier, session.deviceId)
            val keySync = KeySync(
                session.api, session.grants, mirror, keys, keyTimeoutMs,
                session.pinned.trustSequence, onAccessMoved = ::accessStale,
            )
            val drained = drain(session, mirror, keySync)
            mutable.update {
                it.copy(
                    firstSync = false, lastSyncedAt = clock(), retryAfterMs = null,
                    // The one key failure that waiting does not cure is told to the user.
                    error = drained.keyError.takeIf { error -> error == SyncError.UPDATE_REQUIRED },
                    keysDegraded = it.keysDegraded || keySync.degraded,
                )
            }
            val more = drained.moreToDo
            // Keys that did not come leave rows locked with nothing to announce them: run again.
            val keysWaiting = drained.keyError == SyncError.NETWORK || drained.keyError == SyncError.SERVER
            return Pass(SyncOutcome(drained.incoming, caughtUp = !more && !keysWaiting, moreToDo = more))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncRevoked) {
            return Pass(stopped.outcome, session?.deviceId)
        } catch (e: LinkEndedException) {
            mutable.value = SyncUiState()
            return stopped
        } catch (e: SyncFailure) {
            mutable.update { it.copy(error = e.error, retryAfterMs = e.retryAfterMs) }
            if (e.forbidden) accessStale()
            if (e.rateLimited) blockedUntil = elapsed() + (e.retryAfterMs ?: 0)
            // What did arrive before the failure should not wait for a pass that succeeds.
            return Pass(SyncOutcome(mirror?.let { arrivedSoFar(it) }.orEmpty(), false))
        } catch (e: Exception) {
            mutable.update { it.copy(error = SyncError.STORAGE, retryAfterMs = null) }
            return stopped
        } finally {
            mutable.update { it.copy(syncing = false) }
            session?.close()
        }
    }

    private class Drained(
        val incoming: List<MirrorMessage>,
        val keyError: SyncError?,
        val moreToDo: Boolean = false,
    )

    private suspend fun drain(session: SyncSession, mirror: Mirror, keySync: KeySync): Drained {
        if (store.meta(LINKED_AT) == null) mirror.write { putMeta(MirrorMeta(LINKED_AT, clock().toString())) }
        var readsContacts = session.readsContacts
        // Without the permission nothing of the phone book is stored, readable or not.
        val kept: (List<MirrorEvent>) -> List<MirrorEvent> = { events ->
            if (readsContacts) events else events.filterNot { it.event.type in MirrorProjector.CONTACT_TYPES }
        }
        var keyError: SyncError? = null
        // Messages replicate even when keys cannot be fetched: they wait, locked.
        val refreshKeys: suspend () -> Unit = {
            keyError = try {
                keySync.refresh()
                null
            } catch (e: SyncFailure) {
                e.error
            } catch (e: SnapshotNeeded) {
                null
            }
            mutable.update { it.copy(keysDegraded = keyError != null) }
        }
        // Keys first: a grant signed after "Manage" says that the access has to be read now.
        refreshKeys()
        readAccess(session, mirror)?.let { readsContacts = SyncSession.CONTACTS_READ in it }
        followContactsAccess(mirror, readsContacts)

        // Off only while the keys cannot be read; one grant that does not install changes nothing.
        val unreadableBefore = { session.historyFrom?.minus(CLOCK_SKEW_MS)?.takeIf { keySync.complete } }
        val snapshot = SnapshotBootstrap(session.api, mirror, keys, refreshKeys, kept, unreadableBefore) { rows ->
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
                // New messages first, and again between the pieces of a long walk. What has
                // arrived is handed over before more long work, the walk or the phone book.
                do {
                    delta(session, mirror, keySync, refreshKeys, kept)
                    val walked = walkLocked(mirror, kept)
                    if (!walked || (readsContacts && store.meta(ContactsBootstrap.PENDING) != null)) {
                        val live = arrivals(mirror, prune = false)
                        if (live.any { it.messageId !in reported }) return Drained(live, keyError, moreToDo = true)
                    }
                } while (!walked)
                break
            } catch (e: SnapshotNeeded) {
                SnapshotBootstrap.invalidate(mirror)
                if (++restarts > MAX_RESTARTS) throw SyncFailure(SyncError.SERVER)
            }
        }
        // A grant in the messages showed a change after the access was read.
        if (keySync.accessMoved && accessReadAt == null) {
            readAccess(session, mirror)?.let {
                readsContacts = SyncSession.CONTACTS_READ in it
                followContactsAccess(mirror, readsContacts)
            }
        }
        if (readsContacts) loadContacts(session.api, mirror)
        return Drained(arrivals(mirror, prune = true), keyError)
    }

    /**
     * Reads the statements the phone has signed since the last look, at most every few minutes.
     * A server that cannot say, or does not know the route, leaves things as they are.
     *
     * @return the capabilities a newer statement gives, or null.
     */
    private suspend fun readAccess(session: SyncSession, mirror: Mirror): Set<String>? {
        if (accessReadAt?.let { elapsed() - it < ACCESS_EVERY_MS } == true) return null
        val after = maxOf(session.pinned.trustSequence, store.meta(ACCESS_AFTER)?.toLong() ?: 0)
        val result = withTimeoutOrNull(keyTimeoutMs) { session.api.trustStatements(after) } ?: return null
        if (result == ApiResult.Revoked) result.value()
        val page = (result as? ApiResult.Ok)?.value ?: return null
        val array = page.optJSONArray("statements") ?: return null
        val statements = (0 until array.length()).mapNotNull(array::optJSONObject)
        accessReadAt = elapsed()
        // Only what the phone signed moves the mark: the relay's own numbers are not signed, and one
        // made up, or a statement held back, must not hide what comes later. The route has no pages.
        val change = AccessStatements.newest(statements, session.pinned, after) ?: return null
        mirror.write {
            saveAccess(session.deviceId, change.capabilities)
            putMeta(MirrorMeta(ACCESS_AFTER, change.trustSequence.toString()))
        }
        return change.capabilities
    }

    /** Contacts gained are loaded; contacts taken away are deleted, with what was waiting to load. */
    private suspend fun followContactsAccess(mirror: Mirror, readsContacts: Boolean) {
        val before = store.meta(ACCESS_CONTACTS)
        val now = if (readsContacts) "1" else "0"
        if (before == now) return
        mirror.write {
            if (readsContacts) {
                if (before != null) putMeta(MirrorMeta(ContactsBootstrap.PENDING, "1"))
                putMeta(MirrorMeta(ACCESS_CONTACTS, now))
            } else {
                deleteMeta(ContactsBootstrap.PENDING)
                deleteMeta(ContactsBootstrap.WAITING_AFTER)
                applyPage(emptyList(), mapOf(ACCESS_CONTACTS to now), null, resetContacts = true)
            }
        }
    }

    /** Names are not worth failing the messages for; a load that fails is tried again. */
    private suspend fun loadContacts(api: SyncApi, mirror: Mirror) {
        try {
            ContactsBootstrap(api, mirror, keys).run()
        } catch (e: SyncFailure) {
            if (e.error == SyncError.STORAGE) throw e
            if (e.forbidden) accessStale()
        }
    }

    /** Port of `replica-sync.ts`: rows and cursor commit together, then the server is told. */
    private suspend fun delta(
        session: SyncSession,
        mirror: Mirror,
        keySync: KeySync,
        refreshKeys: suspend () -> Unit,
        kept: (List<MirrorEvent>) -> List<MirrorEvent>,
    ) {
        val api = session.api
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
            val relevant = SyncWire.forDevice(events, session.deviceId)
            SyncWire.requireSupported(relevant)
            if (events.isEmpty()) {
                ack(api, cursor, generation, version, keySync, refreshKeys)
                return
            }
            val next = SyncWire.integer(page, "nextCursor")
            requireValid(next > cursor && events.all { it.sequence > cursor && it.sequence <= next })
            keySync.install(relevant)
            val decoded = kept(SyncWire.decrypt(keys, relevant))
            val baseline = baseline()
            val meta = mutableMapOf(SnapshotBootstrap.DELTA_CURSOR to next.toString())
            if (completesPhoneBook(relevant)) meta[ContactsBootstrap.PENDING] = "1"
            mirror.write { applyPage(decoded, meta, baseline) }
            ack(api, next, generation, version, keySync, refreshKeys)
            if (page.opt("hasMore") != true) return
        }
    }

    /** News for a phone book that was incomplete when it was last looked for. */
    private suspend fun completesPhoneBook(events: List<SyncEvent>): Boolean {
        val after = store.meta(ContactsBootstrap.WAITING_AFTER)?.toLong() ?: return false
        return events.any { it.type in MirrorProjector.CONTACT_TYPES && it.sequence > after }
    }

    private suspend fun baseline(): Long = store.meta(SnapshotBootstrap.BASELINE)?.toLong() ?: 0

    /**
     * The acknowledgement only lets the server compact, so a failed one is left for the next page,
     * unless it says this replica is not the server's: a cursor it never gave means it was restored,
     * so its keys are read again from the start too.
     */
    private suspend fun ack(
        api: SyncApi,
        cursor: Long,
        generation: String,
        version: Long,
        keySync: KeySync,
        refreshKeys: suspend () -> Unit,
    ) {
        if (generation.isEmpty()) return
        val result = api.ack(cursor, generation, version)
        if (result == ApiResult.Revoked || result == ApiResult.SnapshotRequired) result.value()
        if (result is ApiResult.Http && result.status == 400 && result.code == "invalid_cursor") {
            keySync.reset()
            refreshKeys()
            throw SnapshotNeeded()
        }
    }

    /**
     * After a new key, tries the locked rows again, a commit per page, so rows that stay locked are
     * read once per new key and not on every sync.
     *
     * @return true when no walk is pending; false after [WALK_PAGES] pages, to fetch new events.
     */
    private suspend fun walkLocked(mirror: Mirror, kept: (List<MirrorEvent>) -> List<MirrorEvent>): Boolean {
        val baseline = baseline()
        repeat(WALK_PAGES) {
            coroutineContext.ensureActive()
            val after = store.meta(KeySync.RETRY_LOCKED) ?: return true
            val page = store.lockedEvents(after.ifEmpty { null }, LOCKED_PAGE)
            val opened = kept(SyncWire.decrypt(keys, page.events)).filter { it.payload != null }
            if (opened.isNotEmpty()) mirror.write { applyPage(opened, emptyMap(), baseline) }
            val next = page.next
            mirror.write {
                if (next != null) {
                    putMeta(MirrorMeta(KeySync.RETRY_LOCKED, next))
                } else if (meta(KeySync.WALK_AGAIN) != null) {
                    deleteMeta(KeySync.WALK_AGAIN)
                    putMeta(MirrorMeta(KeySync.RETRY_LOCKED, ""))
                } else {
                    deleteMeta(KeySync.RETRY_LOCKED)
                }
            }
        }
        return store.meta(KeySync.RETRY_LOCKED) == null
    }

    /**
     * The recorded arrivals that are worth notifying now, so what a later page read, deleted or
     * revived is judged as it is now. [prune] drops the others, which only a finished drain may do.
     */
    private suspend fun arrivals(mirror: Mirror, prune: Boolean): List<MirrorMessage> {
        val stored = store.meta(MirrorPage.ARRIVED) ?: return emptyList()
        val linkedAt = store.meta(LINKED_AT)?.toLong() ?: return emptyList()
        val oldest = maxOf(linkedAt - CLOCK_SKEW_MS, clock() - MAX_NOTIFY_AGE_MS)
        val live = store.stillUnread(MirrorPage.arrivedIds(stored))
            .filter { it.dateMs >= oldest }
            .sortedBy { it.dateMs }
        if (prune) {
            val keep = live.mapTo(HashSet()) { it.messageId }
            mirror.write { keepArrived { it in keep } }
        }
        return live
    }

    /** For a pass that failed: whatever stops this too is already reported. */
    private suspend fun arrivedSoFar(mirror: Mirror): List<MirrorMessage> = try {
        arrivals(mirror, prune = false)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    private suspend fun MirrorSyncStore.keepArrived(keep: (String) -> Boolean) {
        val left = MirrorPage.arrivedIds(meta(MirrorPage.ARRIVED)).filter(keep)
        if (left.isEmpty()) deleteMeta(MirrorPage.ARRIVED)
        else putMeta(MirrorMeta(MirrorPage.ARRIVED, JSONArray(left).toString()))
    }

    companion object {
        private const val LINKED_AT = "sync.linkedAt"
        private const val DELTA_PAGE = 500
        private const val MAX_RESTARTS = 2
        private const val LOCKED_PAGE = 200
        private const val WALK_PAGES = 10
        private const val KEY_TIMEOUT_MS = 5_000L
        private const val ACCESS_EVERY_MS = 5 * 60_000L
        private const val ACCESS_AFTER = "access.after"
        private const val ACCESS_CONTACTS = "access.contacts"
        private val AT_THE_SCREEN = setOf("resume", "foreground")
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
                    finishUnlink = { CompanionUnlinker.get(app).resume() },
                    saveAccess = { id, capabilities -> CompanionState.get(app).updateCapabilities(id, capabilities) },
                    elapsed = SystemClock::elapsedRealtime,
                ).also { instance = it }
            }
        }
    }
}
