package com.autonomousone.messages.data

import androidx.core.content.edit
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.companion.CompanionState
import android.content.Context
import android.provider.Telephony
import android.util.Log
import com.autonomousone.messages.model.Sms
import com.autonomousone.messages.diagnostics.DiagnosticsBreadcrumbs
import com.autonomousone.messages.diagnostics.PerfMetric
import com.autonomousone.messages.diagnostics.PerfTelemetry
import com.autonomousone.messages.diagnostics.TraceSections
import com.autonomousone.messages.media.IndexableMessage
import com.autonomousone.messages.media.MessageAssetIndexer
import com.autonomousone.messages.messaging.VisibleConversationTracker
import com.autonomousone.messages.messaging.ConversationReadAudit
import com.autonomousone.messages.messaging.ReadCause
import com.autonomousone.messages.messaging.ReadSkipReason
import com.autonomousone.messages.repository.ContactRepository
import com.autonomousone.messages.repository.SmsRepository
import com.autonomousone.messages.sync.EnqueueAttempt
import com.autonomousone.messages.sync.HistoryRowObservation
import com.autonomousone.messages.sync.HistoryRowOutcome
import com.autonomousone.messages.sync.HistoryScanAccounting
import com.autonomousone.messages.sync.HistoryScanDelta
import com.autonomousone.messages.sync.HistorySyncSession
import com.autonomousone.messages.sync.MirrorVerifyPolicy
import com.autonomousone.messages.sync.MirrorReconcilePolicy
import com.autonomousone.messages.sync.MirrorReconcileStatus
import com.autonomousone.messages.sync.ReconcileResult
import com.autonomousone.messages.sync.SenderIdentity
import com.autonomousone.messages.sync.ThreadHistoryCommand
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import androidx.room.withTransaction
import com.autonomousone.messages.utils.DiagnosticLog
import java.util.concurrent.atomic.AtomicBoolean

internal fun cloudMessageDirection(type: Int): String? = when (type) {
    Telephony.Sms.MESSAGE_TYPE_INBOX -> "in"
    Telephony.Sms.MESSAGE_TYPE_SENT,
    Telephony.Sms.MESSAGE_TYPE_OUTBOX,
    Telephony.Sms.MESSAGE_TYPE_FAILED,
    Telephony.Sms.MESSAGE_TYPE_QUEUED -> "out"
    else -> null
}

/**
 * The outcome of one `FETCH_THREAD_HISTORY` page, with the cursor of the page it published.
 *
 * `publishedCount` is the number of rows handed to the encrypted replication path; `oldestDate` /
 * `oldestProviderId` are the keyset cursor for the NEXT (older) page, so a caller never has to guess
 * how to continue.
 */
data class ThreadHistoryPageResult(
    val status: ThreadHistoryCommand.Status,
    val publishedCount: Int,
    val hasMore: Boolean,
    val oldestDate: Long? = null,
    val oldestProviderId: Long? = null
)

/**
 * Keyset selection for one thread's history page. Pure, so page walking can be tested without a
 * provider: the `(date, _id)` tie-break is what stops equal timestamps from producing duplicates or
 * gaps, and a half-specified cursor is refused instead of being guessed.
 */
internal fun threadHistorySelection(
    source: String,
    threadId: Long,
    beforeDateMs: Long?,
    beforeProviderId: Long?
): Pair<String, Array<String>> {
    val threadColumn = if (source == MessageEntity.SOURCE_MMS) Telephony.Mms.THREAD_ID else Telephony.Sms.THREAD_ID
    val dateColumn = if (source == MessageEntity.SOURCE_MMS) Telephony.Mms.DATE else Telephony.Sms.DATE
    val idColumn = if (source == MessageEntity.SOURCE_MMS) Telephony.Mms._ID else Telephony.Sms._ID

    return if (beforeDateMs != null && beforeProviderId != null) {
        // Strictly older than the cursor, with the id breaking equal timestamps.
        "($threadColumn = ?) AND ($dateColumn < ? OR ($dateColumn = ? AND $idColumn < ?))" to
            arrayOf(
                threadId.toString(),
                beforeDateMs.toString(),
                beforeDateMs.toString(),
                beforeProviderId.toString()
            )
    } else {
        "$threadColumn = ?" to arrayOf(threadId.toString())
    }
}

enum class DiscoveryMode {
    REALTIME_EXACT,
    REALTIME_RECONCILE,
    STARTUP_DELTA,
    HISTORY_BACKFILL,
    INTEGRITY_AUDIT
}

private enum class ProviderTransition {
    NEW,
    CONTENT_CHANGED,
    STATUS_CHANGED,
    READ_CHANGED,
    UNCHANGED
}

/**
 * The SINGLE writer into Room. Two completely separate channels:
 *
 *  1. **Mutations** (exact, never conflated): every insert, delete, status
 *     change, and read-mark reaches Room exactly once. This is the realtime
 *     fast path — O(1) per message.
 *
 *  2. **Reconcile requests** (CONFLATED): N queued nudges collapse into
 *     exactly ONE bounded repair pass. Used for startup, crash recovery,
 *     and fallback when the observer cannot provide a specific URI/id.
 *
 * Hot path for an incoming SMS:
 *   Provider INSERT → providerId=348201, threadId=552
 *   → mutate(Upsert("sms", sms))
 *   → Room transaction { UPSERT message + UPDATE conversation }
 *   → Room Flow → UI
 *
 * No full scan. No rebuildConversations(). No countUnread(10K rows).
 */
class TelephonySyncCoordinator internal constructor(context: Context, private val databaseOverride: MessagesDatabase? = null) {


    private val appContext = context.applicationContext
    private val smsRepository = SmsRepository(appContext)
    private val messagingPrefs =
        com.autonomousone.messages.messaging.MessagingPreferences(appContext)
    private val db get() = databaseOverride ?: MessagesDatabase.get(appContext)

    /**
     * FEATURE 6 (v3.4.0): the Media / Links / Files index.
     *
     * Derived, rebuildable data — never a source of truth, and never allowed to
     * affect a message write. Every entry point on it is fail-safe and
     * non-blocking (see [MessageAssetIndexer.enqueue]), so a problem here can only
     * ever cost an index row, never an ingested message.
     */
    private val assetIndexer = MessageAssetIndexer.get(appContext)

    /**
     * ADR-006 SyncEligibility gate (kill-switch + future firewall hook).
     * Default true = current behaviour (SYNC). The SensitiveMessageFirewall
     * PR replaces this boolean with the per-message classifier decision;
     * enqueueCloudEvent remains the single choke point either way.
     */
    @Volatile
    internal var syncAllowed: Boolean = true
        get() = field && !CompanionState.processLinked // a linked tablet replicates nothing
        set(value) {
            if (field != value) {
                Log.i(TAG, "sync_allowed_changed previous=$field new=$value")
            }
            field = value
        }

    // ── Dual channels ──────────────────────────────────────────────────────

    /**
     * Exact mutations: sequential processing, NEVER drops events.
     *
     * A bounded channel + trySend could silently drop an event under a burst
     * (e.g. 100 SMS arriving in one second) — the row would then stay stale in
     * the shadow until the next reconcile. UNLIMITED trades bounded memory for
     * exactly-once delivery; each item is a small immutable value and the
     * consumer drains continuously, so the queue stays near-empty.
     */
    private val mutations = Channel<MutationWork>(capacity = Channel.UNLIMITED)

    /**
     * One unit of exact mutation work.
     *
     * [completion] is non-null only for a caller that must know the mutation was
     * DURABLY COMMITTED before it may consider its own work finished. The durable
     * exact-repair queue is exactly such a caller. A normal realtime caller passes
     * null and never waits.
     */
    private data class MutationWork(
        val mutation: MessageMutation,
        val completion: CompletableDeferred<Result<Unit>>? = null
    )

    /**
     * Reconcile NUEDGE channel: CONFLATED is correct here because it carries no
     * information — it is only a wakeup. The work itself lives in
     * [pendingReconciles], which merges by semantic union instead of last-value
     * wins (a conflated channel of typed requests silently dropped ForThread ids
     * and even a startup FullSync).
     */
    private val reconcileNudge = Channel<Unit>(Channel.CONFLATED)

    /**
     * In-process reliable reconcile accumulator.
     *
     * NOT durable: it is volatile and does not survive Android process death.
     * Process-death recovery depends on durable Room sync_state, not on this.
     */
    private val pendingReconciles = PendingReconciles()

    /**
     * FIX 2/3: one-shot cloud-history backfill requests — fired after a web
     * device is approved and once at startup for an enrolled-but-never-linked
     * install. CONFLATED (N approvals collapse into 1 pass — the runs are
     * idempotent: per-event cursors + eventUuid dedupe).
     */
    private val cloudBackfills = Channel<String>(Channel.CONFLATED)

    private val started = AtomicBoolean(false)

    /** P0: exactly ONE gateway-bootstrap FullSync per process lifecycle. */
    private val startupReconcileRequested = AtomicBoolean(false)

    /**
     * P0: single-flight boundary for reconciliation. syncNow() (manual) and the
     * CONFLATED reconciles consumer must never run applyReconcile concurrently
     * (that caused race windows and duplicate projection rebuilds). Ordinary
     * O(1) message mutations stay on their own channel and are NOT serialized
     * behind a full history crawl.
     */
    private val reconcileMutex = Mutex()

    /** Long-running work scope (mutations, reconcile, detached backfill). */
    private val syncScope = CoroutineScope(Dispatchers.IO)

    /**
     * Publish ONE bounded page of an existing conversation's history, for `FETCH_THREAD_HISTORY`.
     *
     * This is deliberately not a second replication path: the page is read from the provider with a
     * keyset cursor and handed to [ingestProviderRows] with [DiscoveryMode.HISTORY_BACKFILL] — the same
     * canonical ingest that normal history sync uses, which is what produces the encrypted events in
     * the existing outbox. Success therefore means "durably placed into the replication path", not
     * "a SQL query ran".
     *
     * The query is scoped to exactly one thread id and bounded by `limit + 1` rows: no full scan, no
     * OFFSET, no heuristic phone matching. The extra row is how `hasMore` is known without a second
     * query, and it is not ingested.
     */
    suspend fun publishThreadHistoryPage(
        source: String,
        threadId: Long,
        beforeDateMs: Long?,
        beforeProviderId: Long?,
        limit: Int
    ): ThreadHistoryPageResult = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext ThreadHistoryPageResult(ThreadHistoryCommand.Status.THREAD_NOT_FOUND, 0, false)

        val bounded = limit.coerceIn(1, ThreadHistoryCommand.MAX_LIMIT)
        val (selection, args) = threadHistorySelection(source, threadId, beforeDateMs, beforeProviderId)

        val rows = try {
            when (source) {
                MessageEntity.SOURCE_SMS -> smsRepository.querySmsRaw(
                    selection = selection,
                    selectionArgs = args,
                    sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
                    limit = bounded + 1
                )
                MessageEntity.SOURCE_MMS -> smsRepository.queryMmsRaw(
                    selection = selection,
                    selectionArgs = args,
                    sortOrder = "${Telephony.Mms.DATE} DESC, ${Telephony.Mms._ID} DESC",
                    limit = bounded + 1
                )
                else -> emptyList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "thread history read failed for thread $threadId", e)
            return@withContext ThreadHistoryPageResult(ThreadHistoryCommand.Status.HISTORY_QUERY_FAILED, 0, false)
        }

        if (rows.isEmpty()) {
            // Positively proven: no older rows in this thread.
            return@withContext ThreadHistoryPageResult(ThreadHistoryCommand.Status.END_OF_THREAD_HISTORY, 0, false)
        }

        val page = rows.take(bounded)
        val hasMore = rows.size > bounded
        val oldest = page.minWithOrNull(compareBy<Sms> { it.date }.thenBy { providerId(it) })

        try {
            ingestProviderRows(source, page, DiscoveryMode.HISTORY_BACKFILL)
        } catch (e: Exception) {
            // The rows were read but not durably handed on: that is a failure, never a completion.
            Log.e(TAG, "thread history ingest failed for thread $threadId", e)
            return@withContext ThreadHistoryPageResult(ThreadHistoryCommand.Status.EVENT_ENQUEUE_FAILED, 0, hasMore)
        }

        ThreadHistoryPageResult(
            status = ThreadHistoryCommand.Status.ROWS_PUBLISHED,
            publishedCount = page.size,
            hasMore = hasMore,
            oldestDate = oldest?.date,
            oldestProviderId = oldest?.let { providerId(it) }
        )
    }

    companion object {
        const val FIRST_BATCH = 500
        const val BACKFILL_BATCH = 500

        /**
         * The history generation every history event is stamped with.
         *
         * Named rather than left as a `4L` literal in three places: a history session records the
         * generation it scanned, and a session row whose generation disagrees with its events would
         * describe a scan that never happened.
         */
        const val HISTORY_GENERATION = 4L

        /**
         * Bounded provider window for a single-thread repair.
         *
         * A repair must never materialize a 100k-message thread, and it must
         * never delete Room rows outside the window it actually covered.
         */
        const val THREAD_REPAIR_LIMIT = 200

        /** Conversations written per transaction by a full projection rebuild. */
        const val REBUILD_CHUNK = 500

        /**
         * How far back reconciliation looks (mission §35).
         *
         * 48 hours: long enough to catch a message that arrived while the process was dead, short
         * enough that a run is bounded work. A deeper sweep is the integrity audit's job — this is
         * the safety net for the dangerous case, which is always recent.
         */
        const val RECONCILE_WINDOW_MS = 48 * 60 * 60_000L

        /**
         * Rows examined per reconciliation run.
         *
         * Each row costs one indexed lookup on the outbox's unique `eventUuid` index, so a run is
         * bounded work rather than proportional to a 360k history.
         */
        const val RECONCILE_LIMIT = 500

        /**
         * Marker for "one provider source of this thread could not be read".
         *
         * Thrown so the reconcile consumer NACKs instead of ACKing; the message
         * prefix is stable so a test can assert on it without a typed exception
         * leaking across layers.
         */
        const val PARTIAL_THREAD_REPAIR = "PARTIAL_THREAD_REPAIR"
        const val TAG = "SYNC_COORD"

        @Volatile
        private var instance: TelephonySyncCoordinator? = null

        fun get(context: Context): TelephonySyncCoordinator =
            instance ?: synchronized(this) {
                instance ?: TelephonySyncCoordinator(context).also { instance = it }
            }
    }

    // ── Public API ─────────────────────────────────────────────────────────

    /** Queue an exact mutation (insert/update/delete/status). O(1), never blocks. */
    fun mutate(mutation: MessageMutation) {
        ensureLoop()
        enqueue(MutationWork(mutation))
    }

    /**
     * Queue an exact mutation and WAIT until Room (and the durable outbox it
     * commits with) has actually accepted it.
     *
     * Why this exists: the durable exact-repair queue may only be ACKed once the
     * mutation it produced is DURABLE. Putting a mutation into an in-memory
     * channel is not durability - if the process died between the ACK and the
     * consumer running, the queue row would be gone and the repair lost, which is
     * precisely the failure the durable queue was built to prevent.
     *
     * @return true only when the mutation's Room transaction committed.
     */
    suspend fun mutateAndAwaitCommit(mutation: MessageMutation): Boolean {
        ensureLoop()
        val completion = CompletableDeferred<Result<Unit>>()
        mutations.send(MutationWork(mutation, completion))
        return completion.await().isSuccess
    }

    private fun enqueue(work: MutationWork) {
        val result = mutations.trySend(work)
        if (result.isFailure) {
            // Never silently drop correctness work on a closed channel.
            Log.e(TAG, "mutation channel rejected work: " + work.mutation)
            work.completion?.complete(
                Result.failure(IllegalStateException("mutation channel is closed"))
            )
        }
    }

    /** Exact O(1) provider-row nudge used immediately after an outgoing insert. */
    fun providerRowChanged(
        source: String,
        providerId: Long,
        originCommandId: String? = null,
        clientMessageId: String? = null,
    ) {
        ensureLoop()
        syncScope.launch {
            // P0-10: the identity is KNOWN here, so a transient read failure must
            // not simply lose the update. It goes to the durable repair queue and
            // converges on the queue's own timer, with no provider event needed.
            when (val read = readExactMessageStrict(source, providerId)) {
                is ProviderRead.Success -> {
                    val row = read.value
                    if (row != null) {
                        enqueue(
                            MutationWork(
                                MessageMutation.Upsert(source, row, originCommandId, clientMessageId)
                            )
                        )
                    } else {
                        // P0-2: an EMPTY exact read here is NOT a delete and must not
                        // drop the identity.
                        //
                        // This differs from a mature exact-observer delete on
                        // purpose: providerRowChanged is called immediately after an
                        // outgoing insert or a status callback, so the row is often
                        // not query-visible yet (provider transaction still open, OEM
                        // provider returning an empty page). Treating that instant as
                        // final would lose the update entirely. The durable queue
                        // re-reads and decides the stable state.
                        Log.i(TAG, "providerRowChanged row not visible yet " + source + ":" +
                            providerId + " -> durable EXPECT_EXISTS repair")
                        // EXPECT_EXISTS, not RECONCILE_EXACT: this path runs right
                        // after an outgoing insert, so absence must never delete.
                        ChangeRouter.enqueueExactRepair(
                            appContext, source, providerId, ProviderRepairIntent.EXPECT_EXISTS
                        )
                    }
                }
                is ProviderRead.Failure -> {
                    Log.w(TAG, "providerRowChanged read failed " + source + ":" + providerId +
                        " reason=" + read.reason + " -> durable EXPECT_EXISTS repair")
                    ChangeRouter.enqueueExactRepair(
                        appContext, source, providerId, ProviderRepairIntent.EXPECT_EXISTS
                    )
                }
            }
        }
    }

    /**
     * Strict counterpart of [readExactMessage].
     *
     * Success(null) is a PROOF OF ABSENCE; Failure is UNKNOWN. Used wherever the
     * outcome may influence a durable decision; the forgiving variant stays only
     * for non-destructive callers.
     */
    private suspend fun readExactMessageStrict(
        source: String,
        providerId: Long
    ): ProviderRead<Sms?> = withContext(Dispatchers.IO) {
        when (source) {
            MessageEntity.SOURCE_SMS -> smsRepository.readSmsExactStrict(providerId)
            MessageEntity.SOURCE_MMS -> smsRepository.readMmsMaterializedStrict(providerId)
            else -> ProviderRead.Failure(ProviderRead.Reason.UNEXPECTED)
        }
    }

    /** Queue reconcile work. Merged semantically — never last-value-wins. */
    fun reconcile(request: ReconcileRequest = ReconcileRequest.FullSync) {
        ensureLoop()
        pendingReconciles.add(request)
        reconcileNudge.trySend(Unit)
    }

    /** Start the shadow-sync loop without forcing a full reconcile.
     *  Called by ConnectionSupervisor once the gateway is online. */
    fun ensureLoopRunning() = ensureLoop()

    /**
     * P0 gateway bootstrap: starts the loop and queues exactly ONE
     * ReconcileRequest.FullSync per process lifecycle. ConnectionSupervisor
     * calls startSync() on every periodic reconcile — the AtomicBoolean
     * collapses all of them into that single initial mirror. A fresh process
     * gets a fresh FullSync so provider changes that happened while the
     * process was dead are re-mirrored and re-committed as durable events.
     */
    fun startGatewaySync() {
        ensureLoop()
        if (startupReconcileRequested.compareAndSet(false, true)) {
            syncScope.launch {
                // PHASE 6.2 / 6.3: the durable initial window decides. A process
                // RESTART is not a reason to re-crawl: the watermarks in
                // sync_state survived, so only the delta since them can be
                // missing. FullSync stays reachable for genuine bootstrap and
                // explicit recovery (ReconcileRequest.FullSync callers), but it
                // is no longer the automatic answer to "the app was reopened".
                val stateDao = db.syncStateDao()
                // P0-7: READY is a PER-SOURCE fact and BOTH sources must be ready.
                //
                // This used to be an OR. With SMS ready and MMS not, a restart
                // chose TailDelta mode - and TailDelta only covers rows newer than
                // the newest watermark, so the missing MMS initial window could
                // never be built. A half-bootstrapped install must never look READY.
                val smsState = try {
                    stateDao.forSource(MessageEntity.SOURCE_SMS)
                } catch (e: Exception) {
                    Log.e(TAG, "startup state read failed for sms", e)
                    null
                }
                val mmsState = try {
                    stateDao.forSource(MessageEntity.SOURCE_MMS)
                } catch (e: Exception) {
                    Log.e(TAG, "startup state read failed for mms", e)
                    null
                }
                val smsReady = smsState?.initialWindowReady == true
                val mmsReady = mmsState?.initialWindowReady == true

                if (smsReady && mmsReady) {
                    Log.i(TAG, "SYNC_BOOTSTRAP_SKIPPED reason=both_sources_ready mode=TAIL_DELTA")
                    reconcile(ReconcileRequest.TailDelta)
                    // Needs the mirrored conversations, so only once both sources are ready.
                    syncScope.launch { republishSimPinsOnce() }

                    // P0-8: a restart must RESUME an interrupted history crawl.
                    //
                    // TailDelta covers rows NEWER than the newest watermark; it
                    // never schedules the older crawl. Nothing else did either, so
                    // a process death mid-backfill left historyBackfillComplete at
                    // false forever and the app quietly stopped converging on old
                    // history. This is deliberately a STARTUP decision: an ordinary
                    // provider TailDelta event must not start a history crawl.
                    val smsComplete = smsState?.historyBackfillComplete == true
                    val mmsComplete = mmsState?.historyBackfillComplete == true
                    if (!smsComplete || !mmsComplete) {
                        Log.i(TAG, "BACKFILL_RESUME scheduled smsComplete=" + smsComplete +
                            " mmsComplete=" + mmsComplete)
                        scheduleBackfill()
                    }
                } else {
                    Log.i(TAG, "SYNC_BOOTSTRAP_STARTED sources=sms,mms firstBatch=$FIRST_BATCH " +
                        "smsReady=" + smsReady + " mmsReady=" + mmsReady)
                    reconcile(ReconcileRequest.FullSync)
                }
                // Exact work that was in flight when the process died is recovered
                // by the queue's own lease reclaim; nudging it here just makes the
                // first retry immediate instead of waiting for the first timer tick.
                ChangeRouter.retryPendingExactReads(appContext)
                scheduleIntegrityAudit()
            }
        }
    }

    /** Backward compat during migration. */
    fun requestSync() = reconcile(ReconcileRequest.FullSync)

    /**
     * FIX 2 (auto-backfill on first real approve): re-runs the durable
     * encrypted cloud-history production for BOTH sources
     * (`encrypted-history-v3:<source>` cursors) and then publishes the v3
     * history key or bounded capability keyring. Idempotent and cheap when
     * there is nothing new: the cursor page is empty and inserts deduplicate.
     */
    fun requestCloudBackfillForLinkedDevice(deviceId: String) {
        if (CompanionState.processLinked) return
        ensureLoop()
        cloudBackfills.trySend(deviceId)
    }

    /** Re-scan history after a browser gains a sensitive-message capability. */
    suspend fun requestSensitiveHistoryReplayForLinkedDevice(deviceId: String) {
        db.withTransaction {
            db.cloudHistoryCheckpointDao().all().forEach { checkpoint ->
                db.cloudHistoryCheckpointDao().upsert(checkpoint.copy(
                    producerCursorDate = Long.MAX_VALUE,
                    producerCursorProviderId = Long.MAX_VALUE,
                    sourceExhausted = false,
                    updatedAt = System.currentTimeMillis(),
                ))
            }
        }
        requestCloudBackfillForLinkedDevice(deviceId)
    }

    /** Suspends until one full sync cycle completes (serialized). */
    suspend fun syncNow() = runReconcile(ReconcileRequest.FullSync)

    /**
     * Claims and executes reconcile work until nothing is due.
     *
     * Every unit is ACKed or NACKed individually:
     *  - a failure never discards the work (it is requeued with backoff);
     *  - one poison thread cannot lose the rest of its claim;
     *  - a claimed tail is only consumed when the full sync that covered it
     *    actually SUCCEEDED.
     */
    /** Single retry timer; re-armed after every drain. Never the consumer itself. */
    private var retryTimer: kotlinx.coroutines.Job? = null

    /**
     * Arms (or re-arms) the wake-up timer for the earliest scheduled retry.
     *
     * Cancelled and recomputed after every drain, so the timer always reflects
     * the current retry schedule. It only nudges the conflated channel; it never
     * executes work itself.
     */
    private fun armRetryTimer() {
        retryTimer?.cancel()
        retryTimer = null
        val waitMs = pendingReconciles.nextWakeUpInMs(System.currentTimeMillis())
        if (waitMs <= 0L) return
        retryTimer = syncScope.launch {
            kotlinx.coroutines.delay(waitMs)
            reconcileNudge.trySend(Unit)
        }
    }

    private suspend fun drainReconcileWork() {
        while (true) {
            val claim = pendingReconciles.claim(System.currentTimeMillis()) ?: break

            if (claim.fullSync) {
                var ok = false
                try {
                    DiagnosticsBreadcrumbs.setSyncOperation("full_sync")
                    runReconcile(ReconcileRequest.FullSync)
                    ok = true
                } catch (e: Exception) {
                    Log.e(TAG, "FullSync failed; requeued", e)
                }
                // Also acks the claimed tail — but only on success.
                pendingReconciles.ackFullSync(claim, ok, System.currentTimeMillis())
            } else if (claim.tailEpoch != null) {
                var ok = false
                val startedNanos = PerfTelemetry.mark()
                try {
                    // Bounded newest-window repair for an event with no usable
                    // identity. The trace section and the sync-operation
                    // breadcrumb exist so a stall report can say WHICH sync
                    // operation was running when the main thread stopped.
                    TraceSections.trace(TraceSections.TAIL_DELTA) {
                        DiagnosticsBreadcrumbs.setSyncOperation("tail_delta")
                        runReconcile(ReconcileRequest.TailDelta)
                    }
                    ok = true
                } catch (e: Exception) {
                    Log.e(TAG, "TailDelta failed; requeued", e)
                } finally {
                    // Duration of the repair itself, independent of whether it
                    // succeeded. No number is claimed unless samples exist.
                    PerfTelemetry.recordSince(PerfMetric.TAIL_DELTA, startedNanos)
                }
                pendingReconciles.ackTail(claim, ok, System.currentTimeMillis())
            }

            claim.threads.forEach { claimed ->
                var ok = false
                val startedNanos = PerfTelemetry.mark()
                try {
                    TraceSections.trace(TraceSections.FOR_THREAD) {
                        DiagnosticsBreadcrumbs.setSyncOperation("for_thread")
                        runReconcile(ReconcileRequest.ForThread(claimed.threadId))
                    }
                    ok = true
                } catch (e: Exception) {
                    Log.e(TAG, "ForThread failed; requeued id=" + claimed.threadId, e)
                } finally {
                    PerfTelemetry.recordSince(PerfMetric.FOR_THREAD, startedNanos)
                }
                // The ACK is scoped to the generation this claim covered, so a
                // provider event that arrived WHILE the repair was executing is
                // never consumed by it.
                pendingReconciles.ackThread(claimed, ok, System.currentTimeMillis())
            }
        }

        // Quarantine is observable, never silent: quarantined thread repairs are
        // not retried every cycle (so they cannot starve healthy threads) and are
        // re-armed by the next provider event for the same thread.
        val quarantined = pendingReconciles.quarantinedThreadIds()
        if (quarantined.isNotEmpty()) {
            Log.w(TAG, "reconcile_quarantined threads=" + quarantined.size)
        }
    }

    /**
     * P0: single-flight reconcile boundary. Both [syncNow] (manual) and the
     * reconcile-work consumer execute through here so two
     * reconciliations can never overlap (no double provider scans, no doubled
     * projection rebuilds). Mutations are untouched — they keep their own
     * exact, never-conflated channel.
     */
    private suspend fun runReconcile(request: ReconcileRequest) =
        reconcileMutex.withLock {
            applyReconcile(request)
        }

    /**
     * P0 local mirror bootstrap (used by the post-pairing flow): guarantees the
     * Room shadow has its initial window BEFORE cloud-history backfill is asked
     * to enqueue durable events — backfill must never run against an empty
     * mirror. Deliberately does NOT wait for the full historical crawl: the
     * initial window (FIRST_BATCH per source) lands synchronously here, older
     * history continues asynchronously on the detached low-priority crawl, and
     * each batch mirrored later enqueues its own durable events.
     */
    suspend fun ensureLocalMirrorReady() {
        val wasReady = withContext(Dispatchers.IO) {
            val stateDao = db.syncStateDao()
            listOf(MessageEntity.SOURCE_SMS, MessageEntity.SOURCE_MMS).all {
                stateDao.forSource(it)?.initialWindowReady == true
            }
        }
        if (!wasReady) {
            Log.i(TAG, "SYNC_BOOTSTRAP_STARTED sources=sms,mms reason=ensureLocalMirrorReady firstBatch=$FIRST_BATCH")
        }
        // Bounded initial window when not ready; steady-state catch-up when ready.
        runReconcile(ReconcileRequest.FullSync)
    }

    /**
     * Read-cutover gate: Room may serve the UI only once BOTH sources have
     * completed their initial window. Until then every read falls back to
     * the provider path.
     */
    suspend fun isShadowReady(): Boolean = withContext(Dispatchers.IO) {
        val stateDao = db.syncStateDao()
        listOf(MessageEntity.SOURCE_SMS, MessageEntity.SOURCE_MMS).all { source ->
            stateDao.forSource(source)?.initialWindowReady == true
        }
    }

    // ── Loop ───────────────────────────────────────────────────────────────

    private fun ensureLoop() {
        if (!started.compareAndSet(false, true)) return
        // The durable exact-repair queue has its OWN timer. It must run even when
        // no provider event ever arrives (that was the in-process map's fatal
        // defect: a failed read during a quiet period was never retried).
        ChangeRouter.ensureRepairScheduler(appContext)
        syncScope.launch {
            // Exact mutations: sequential, never conflated.
            launch {
                for (work in mutations) {
                    try {
                        applyMutation(work.mutation)
                        // DURABLE COMMIT: only now may a caller (the exact-repair
                        // queue) treat its mutation as done.
                        work.completion?.complete(Result.success(Unit))
                    } catch (e: Exception) {
                        Log.e(TAG, "mutation failed: " + work.mutation, e)
                        work.completion?.complete(Result.failure(e))
                    }
                }
            }
            // FIX 2/3 consumer: cloud-history backfill + key-grant drain after a
            // device approval (or an enrolled app start). Lives on the SAME
            // coroutine as reconciles so Room write transactions stay ordered.
            launch {
                for (deviceId in cloudBackfills) {
                    try {
                        val startedAt = System.currentTimeMillis()
                        Log.i(TAG, "backfill_triggered_after_approve deviceId=$deviceId")
                        // P0: never backfill cloud history against an empty mirror —
                        // land the local initial window / catch up first.
                    ensureLocalMirrorReady()
                    val before = db.gatewayEventOutboxDao().pendingDepth()
                    if (deviceId != "outbox-drain") publishHistoricalConversationSnapshots()
                    backfillCloudHistory()
                        com.autonomousone.messages.security.ConversationKeyRepository(db)
                            .drainHistoryGrants()
                        val queued = (db.gatewayEventOutboxDao().pendingDepth() - before).coerceAtLeast(0)
                        Log.i(
                            TAG,
                            "history_backfill_progress deviceId=$deviceId queued=$queued " +
                                "durationMs=${System.currentTimeMillis() - startedAt}"
                        )
                    } catch (e: Exception) {
                        Log.e(TAG, "cloud backfill after link failed deviceId=$deviceId", e)
                    }
                }
            }
            // Reconcile work. The conflated nudge is only a wakeup; the real
            // queue is the merging accumulator. Drain until empty so work that
            // arrives WHILE we execute is picked up in the same nudge.
            for (nudge in reconcileNudge) {
                drainReconcileWork()
                // Arm a SEPARATE timer for the next scheduled retry.
                //
                // The consumer must NEVER park on the retry backoff: it is the
                // only consumer, so sleeping here would delay unrelated realtime
                // work (a new SMS, a TailDelta, another ForThread, a FullSync) by
                // the whole backoff window of a poison thread. reconcile() always
                // sends an immediate nudge, so that work is processed at once
                // while the timer waits independently.
                armRetryTimer()
            }
        }
    }

    // ── Exact mutation fast path ───────────────────────────────────────────

    private suspend fun applyMutation(m: MessageMutation) = withContext(Dispatchers.IO) {
        when (m) {
            is MessageMutation.Upsert -> {
                ingestProviderRows(
                    source = m.source,
                    rows = listOf(m.message),
                    mode = DiscoveryMode.REALTIME_EXACT,
                    originCommandId = m.originCommandId,
                    clientMessageId = m.clientMessageId
                )
                m.providerObservedAtNanos?.let {
                    PerfTelemetry.recordSince(PerfMetric.PROVIDER_PERSISTED_TO_ROOM_COMMIT, it)
                }
            }

            is MessageMutation.Delete -> {
                val dao = db.messageDao()
                val convDao = db.conversationDao()
                // PHASE 3: ONE transaction for the whole delete transition.
                //
                // Before: the row was deleted in transaction A, the projection
                // was rebuilt in transaction B, and the MESSAGE_DELETED /
                // CONVERSATION_* events were enqueued in transactions C and D. A
                // process death between them left Room, the projection and the
                // outbox disagreeing, and Home could be observed in the window
                // where the message was already gone but the conversation still
                // showed it.
                //
                // Now the message, the projection and BOTH cloud events commit
                // together or not at all.
                db.withTransaction {
                    // 1. Composite identity is the only lookup key: SMS 123 and
                    //    MMS 123 are different rows and must never alias.
                    val deleted = dao.findByKey(m.source, m.providerId)
                    if (deleted == null) {
                        // Idempotent: a duplicate delete must not emit a second
                        // logical event. The transition it describes is already
                        // durable, so there is nothing left to do.
                        Log.i(TAG, "delete no-op, row already absent: " + m.source + ":" + m.providerId)
                        return@withTransaction
                    }
                    val threadId = m.threadId ?: deleted.threadId

                    // 2. Remove exactly that composite key.
                    dao.deleteBySourceAndId(m.source, m.providerId)

                    // FEATURE 6: a PROVEN delete takes the message's assets with
                    // it, in the SAME transaction, so the Media / Links / Files
                    // browser can never show content of a message that no longer
                    // exists. Composite identity — SMS 100 never touches MMS 100.
                    db.messageAssetDao().deleteForMessage(m.source, m.providerId)

                    // 3. MESSAGE_DELETED commits with the delete. Its identity
                    //    comes from stable provider facts, so a re-notification of
                    //    the same deletion dedupes instead of manufacturing a new
                    //    logical event from the wall clock.
                    enqueueCloudEvent(
                        source = m.source,
                        providerId = m.providerId,
                        sender = SenderIdentity.eventAddress(deleted.rawAddress, deleted.normalizedAddress),
                        body = deleted.body
                    ) {
                        GatewayEventFactory.messageDeleted(
                            source = m.source,
                            providerId = m.providerId,
                            conversationId = conversationIdFor(threadId),
                            dateMs = deleted.date
                        )
                    }

                    if (threadId <= 0L) return@withTransaction

                    // 4. Recompute the projection from the canonical newest row
                    //    (date DESC, source DESC, providerId DESC). This is the
                    //    SAME order rebuildConversationProjection uses, so deleting
                    //    the newest message moves Home BACKWARDS to the true newest
                    //    surviving row, and mixed SMS/MMS fallback works.
                    //
                    //    ACTIVE, not RAW: `conversations` is the ACTIVE UI. When
                    //    the newest row is hidden (individually trashed, or inside
                    //    a trashed-conversation snapshot — TRASH, v3.4.0 FEATURE 8)
                    //    the projection must roll back to the newest row the user
                    //    can actually SEE, and to no row at all when none is left.
                    //    The RAW mirror keeps the hidden row: sync, the integrity
                    //    audit and the repair queue still see the whole provider.
                    val newest = dao.newestActiveForThread(threadId)
                    val conversationId = conversationIdFor(threadId)
                    if (newest == null) {
                        // 5a. The thread is now empty: the conversation must
                        //     disappear from Home immediately instead of keeping a
                        //     stale snippet and date forever.
                        convDao.delete(threadId)
                        enqueueCloudEvent(
                            source = m.source,
                            providerId = m.providerId,
                            sender = SenderIdentity.eventAddress(deleted.rawAddress, deleted.normalizedAddress),
                            body = deleted.body
                        ) {
                            GatewayEventFactory.conversationDeleted(conversationId)
                        }
                        return@withTransaction
                    }

                    // 5b. A surviving row owns the projection. replace (not
                    //     upsert) so the projection can move BACKWARDS; pinned and
                    //     archived are INSERT-only and stay user-owned.
                    val existing = convDao.byThread(threadId)
                    convDao.replaceProjectionPreservingFlags(
                        threadId = threadId,
                        normalizedAddress = newest.normalizedAddress,
                        rawAddress = newest.rawAddress,
                        snippet = newest.body,
                        lastMessageDate = newest.date,
                        unreadCount = dao.countActiveUnread(threadId),
                        pinnedOnInsert = existing?.pinned ?: (threadId in pinRepositoryIds()),
                        archivedOnInsert = existing?.archived ?: (threadId in archivedRepositoryIds()),
                        lastMessageType = newest.type,
                        lastMessageUiState = lastMessageUiStateOf(newest)
                    )

                    val direction = cloudMessageDirection(newest.type)
                    val projected = convDao.byThread(threadId)
                    if (direction != null && projected != null) {
                        enqueueCloudEvent(
                            source = newest.source,
                            providerId = newest.providerId,
                            sender = SenderIdentity.eventAddress(newest.rawAddress, newest.normalizedAddress),
                            body = newest.body
                        ) {
                            GatewayEventFactory.conversationUpserted(
                                conversationId, contactNameFor(newest.rawAddress, newest.normalizedAddress),
                                SenderIdentity.eventAddress(newest.rawAddress, newest.normalizedAddress),
                                newest.body, direction, newest.date,
                                projected.unreadCount, projected.pinned, projected.archived,
                                androidThreadId = threadId,
                            )
                        }
                    }
                }
            }

            is MessageMutation.RefreshStatus -> {
                // The provider row is re-read for provider-owned facts, but the app-owned transport
                // and delivery state is NOT part of it. `ingestProviderRows` can therefore classify
                // this row as UNCHANGED and never touch the projection — leaving Home saying
                // "Sending" while the chat bubble (which reads `messages` directly) says "Sent".
                // Re-project the thread from the local mirror unconditionally: the write that
                // produced this mutation already committed, and the projection must catch up.
                try {
                    when (val statusRead = readExactMessageStrict(m.source, m.providerId)) {
                        is ProviderRead.Success -> {
                            val fresh = statusRead.value
                            if (fresh != null) {
                                ingestProviderRows(
                                    source = m.source,
                                    rows = listOf(fresh),
                                    mode = DiscoveryMode.REALTIME_EXACT
                                )
                            } else {
                                ChangeRouter.enqueueExactRepair(
                                    appContext, m.source, m.providerId, ProviderRepairIntent.REFRESH_STATUS
                                )
                            }
                        }
                        is ProviderRead.Failure -> ChangeRouter.enqueueExactRepair(
                            appContext, m.source, m.providerId, ProviderRepairIntent.REFRESH_STATUS
                        )
                    }
                } finally {
                    val local = db.messageDao().findByKey(m.source, m.providerId)
                    if (local != null && local.threadId > 0L) {
                        rebuildConversationProjection(local.threadId, preserveFlags = true)
                    }
                }
            }

            is MessageMutation.MarkThreadRead -> {
                applyMarkThreadRead(m.threadId, m.upToProviderId, m.cause)
            }

            is MessageMutation.DeleteThread -> {
                db.messageDao().deleteThread(m.threadId)
                db.conversationDao().delete(m.threadId)
                // FEATURE 6: the thread's messages are gone, so its assets are now
                // orphans. The explicit orphan sweep is the replacement for an FK
                // CASCADE (a message delete must never silently abort, and a
                // provider repair must never take the index with it).
                assetIndexer.deleteOrphans()
            }
        }
    }

    private fun classifyTransition(old: MessageEntity?, next: MessageEntity): ProviderTransition = when {
        old == null -> ProviderTransition.NEW
        old.body != next.body || old.type != next.type ||
            old.normalizedAddress != next.normalizedAddress || old.rawAddress != next.rawAddress ->
            ProviderTransition.CONTENT_CHANGED
        old.status != next.status || old.dateSent != next.dateSent -> ProviderTransition.STATUS_CHANGED
        old.read != next.read -> ProviderTransition.READ_CHANGED
        else -> ProviderTransition.UNCHANGED
    }

    private fun stableRevision(seed: String): Long =
        java.util.UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8))
            .leastSignificantBits and Long.MAX_VALUE

    /**
     * ONE provider-fact ingest primitive for exact, delta, history and integrity paths.
     * Message state is canonical; batch callers repair each touched projection once.
     */
    private suspend fun ingestProviderRows(
        source: String,
        rows: List<Sms>,
        mode: DiscoveryMode,
        originCommandId: String? = null,
        clientMessageId: String? = null
    ): Set<Long> = withContext(Dispatchers.IO) {
        if (rows.isEmpty()) return@withContext emptySet()
        val touched = LinkedHashSet<Long>()
        // FEATURE 12: the rows this call actually wrote, classified off-thread
        // once the transaction below has committed. Local state only — never
        // part of the durable message row.
        val inserted = ArrayList<MessageEntity>(rows.size)
        val pinnedIds = pinRepositoryIds()
        val archivedIds = archivedRepositoryIds()
        TraceSections.begin(TraceSections.ROOM_INGEST)
        try {
            db.withTransaction {
                val dao = db.messageDao()
                val convDao = db.conversationDao()
                val transitions = ArrayList<Pair<ProviderTransition, MessageEntity>>()

                for (row in rows) {
                    val providerEntity = toEntity(row, source) ?: continue
                    val old = dao.findByKey(source, providerEntity.providerId)
                    // READ is monotonic in the local read model: once the user has
                    // read a row, a stale provider READ=0 cannot resurrect unread.
                    // A row arriving while its thread is GENUINELY VISIBLE is locally
                    // read in this same durable transaction.
                    //
                    // `isVisible` now means "that conversation's screen is RESUMED"
                    // (VisibleConversationTracker follows the screen lifecycle). It is
                    // hardened here as well: an unknown/zero thread id may never match,
                    // so a stale or unset identity cannot auto-read anything, and the
                    // decision is recorded with its reason.
                    val autoRead = !providerEntity.read &&
                        providerEntity.threadId > 0L &&
                        VisibleConversationTracker.isVisible(providerEntity.threadId)
                    var entity = if (autoRead ||
                        (old?.read == true && !providerEntity.read)
                    ) providerEntity.copy(read = true) else providerEntity

                    // Persist WHY/WHEN the read state changed. This is display evidence beside the
                    // read flag, never a new authority: `read` remains the only input to routing.
                    val readCause = when {
                        autoRead -> ReadCause.INCOMING_WHILE_VISIBLE
                        old == null && !entity.read && entity.threadId > 0L &&
                            entity.type == Telephony.Sms.MESSAGE_TYPE_INBOX ->
                            ReadCause.INCOMING_UNREAD
                        old != null && old.read != entity.read -> ReadCause.PROVIDER_SYNC
                        else -> null
                    }
                    if (readCause != null) {
                        entity = entity.copy(
                            readStateChangedAt = System.currentTimeMillis(),
                            readStateCause = readCause.name
                        )
                    }

                    val transition = classifyTransition(old, entity)
                    if (transition == ProviderTransition.UNCHANGED) continue
                    // Audited only for rows actually written: logging every unchanged unread row on
                    // each rescan flooded the log and did file I/O inside this transaction.
                    if (autoRead) {
                        ConversationReadAudit.allowed(
                            cause = ReadCause.INCOMING_WHILE_VISIBLE,
                            threadId = providerEntity.threadId,
                            source = source,
                            beforeRead = false
                        )
                    } else if (!providerEntity.read && providerEntity.threadId > 0L && old == null) {
                        ConversationReadAudit.skipped(
                            reason = ReadSkipReason.SCREEN_NOT_VISIBLE,
                            threadId = providerEntity.threadId,
                            source = source,
                            detail = "provider_unread"
                        )
                    }

                    // App-owned send state must survive the mirror write: the provider stores no such
                    // column, so this entity carries defaults that would otherwise erase a real outcome.
                    MessageSendStatePreserver.upsertPreservingSendState(dao, listOf(entity))
                    touched += entity.threadId
                    transitions += transition to entity
                    // FEATURE 12: collected for classification AFTER the commit.
                    // Captured inside the transaction on purpose: if it rolls
                    // back, the scope under which the coroutine resumes is gone,
                    // so this variable is never read.
                    inserted += entity

                    if (mode == DiscoveryMode.HISTORY_BACKFILL || mode == DiscoveryMode.STARTUP_DELTA) {
                        enqueueHistorical(entity)
                    } else {
                        val direction = cloudMessageDirection(entity.type) ?: continue
                        enqueueCloudEvent(
                            source = source,
                            providerId = entity.providerId,
                            sender = SenderIdentity.eventAddress(entity.rawAddress, entity.normalizedAddress),
                            body = entity.body
                        ) {
                            when (transition) {
                                ProviderTransition.NEW -> GatewayEventFactory.messageCreated(
                                    source = source,
                                    providerId = entity.providerId,
                                    conversationId = conversationIdFor(entity.threadId),
                                    direction = direction,
                                    body = entity.body,
                                    dateMs = entity.date,
                                    status = entity.status,
                                    address = SenderIdentity.eventAddress(entity.rawAddress, entity.normalizedAddress),
                                    contactName = contactNameFor(entity.rawAddress, entity.normalizedAddress),
                                    read = entity.read,
                                    originCommandId = originCommandId,
                                    clientMessageId = clientMessageId,
                                    androidThreadId = entity.threadId,
                                    revision = stableRevision("new:$source:${entity.providerId}:${entity.date}")
                                )
                                ProviderTransition.CONTENT_CHANGED -> {
                                    val created = GatewayEventFactory.messageCreated(
                                        source = source,
                                        providerId = entity.providerId,
                                        conversationId = conversationIdFor(entity.threadId),
                                        direction = direction,
                                        body = entity.body,
                                        dateMs = entity.date,
                                        status = entity.status,
                                        address = SenderIdentity.eventAddress(entity.rawAddress, entity.normalizedAddress),
                                        contactName = contactNameFor(entity.rawAddress, entity.normalizedAddress),
                                        read = entity.read,
                                        originCommandId = originCommandId,
                                        clientMessageId = clientMessageId,
                                        revision = stableRevision("content:$source:${entity.providerId}:${entity.body.hashCode()}:${entity.type}:${entity.normalizedAddress}")
                                    )
                                    created.copy(
                                        eventType = GatewayEventFactory.Types.MESSAGE_UPDATED,
                                        eventUuid = java.util.UUID.nameUUIDFromBytes(
                                            "message-update:$source:${entity.providerId}:${entity.date}:${entity.body.hashCode()}:${entity.type}:${entity.normalizedAddress}"
                                                .toByteArray(Charsets.UTF_8)
                                        ).toString()
                                    )
                                }
                                ProviderTransition.STATUS_CHANGED,
                                ProviderTransition.READ_CHANGED -> GatewayEventFactory.messageStatusChanged(
                                    source = source,
                                    providerId = entity.providerId,
                                    conversationId = conversationIdFor(entity.threadId),
                                    status = entity.status,
                                    dateMs = entity.date,
                                    direction = direction,
                                    body = entity.body,
                                    address = SenderIdentity.eventAddress(entity.rawAddress, entity.normalizedAddress),
                                    contactName = contactNameFor(entity.rawAddress, entity.normalizedAddress),
                                    read = entity.read,
                                    // The same two values the NEW branch above passes. They were
                                    // in scope here all along and simply were not forwarded, which
                                    // is why a web send's DELIVERED transition could not be matched
                                    // to its optimistic bubble (§49).
                                    originCommandId = originCommandId,
                                    clientMessageId = clientMessageId,
                                    androidThreadId = entity.threadId
                                ).copy(
                                    eventUuid = java.util.UUID.nameUUIDFromBytes(
                                        "message-state:$source:${entity.providerId}:${entity.date}:${entity.status}:${entity.dateSent}:${entity.read}"
                                            .toByteArray(Charsets.UTF_8)
                                    ).toString(),
                                    revision = stableRevision("state:$source:${entity.providerId}:${entity.status}:${entity.dateSent}:${entity.read}")
                                )
                                ProviderTransition.UNCHANGED -> error("unreachable")
                            }
                        }
                    }
                }

                TraceSections.begin(TraceSections.ROOM_PROJECTION)
                try {
                    for (threadId in touched) {
                        if (threadId <= 0L) continue
                        // ACTIVE-UI projection (TRASH, v3.4.0 FEATURE 8): the
                        // provider row was ingested into the RAW mirror above, but
                        // a reconciliation of a trashed conversation must NOT
                        // restore its UI item. Rebuilding from the ACTIVE rows
                        // means the tombstone keeps hiding the snapshot, while a
                        // genuinely NEW message (newer than the cutoff) becomes the
                        // newest active row and re-creates the conversation.
                        val newest = dao.newestActiveForThread(threadId)
                        if (newest == null) {
                            convDao.delete(threadId)
                            continue
                        }
                        val unread = dao.countActiveUnread(threadId)
                        val existing = convDao.byThread(threadId)
                        if (existing != null && existing.unreadCount != unread) {
                            ConversationReadAudit.readProjectionReconciled(
                                threadId = threadId,
                                unreadCount = unread,
                                source = "ingest_projection"
                            )
                        }
                        val pinned = existing?.pinned ?: (threadId in pinnedIds)
                        val archived = existing?.archived ?: (threadId in archivedIds)
                        val projectionChanged = existing == null ||
                            existing.normalizedAddress != newest.normalizedAddress ||
                            existing.rawAddress != newest.rawAddress ||
                            existing.snippet != newest.body ||
                            existing.lastMessageDate != newest.date ||
                            existing.unreadCount != unread ||
                            existing.lastMessageType != newest.type
                        convDao.replaceProjectionPreservingFlags(
                            threadId = threadId,
                            normalizedAddress = newest.normalizedAddress,
                            rawAddress = newest.rawAddress,
                            snippet = newest.body,
                            lastMessageDate = newest.date,
                            unreadCount = unread,
                            pinnedOnInsert = pinned,
                            archivedOnInsert = archived,
                            lastMessageType = newest.type,
                            lastMessageUiState = lastMessageUiStateOf(newest)
                        )
                        if (projectionChanged &&
                            mode != DiscoveryMode.HISTORY_BACKFILL &&
                            mode != DiscoveryMode.STARTUP_DELTA
                        ) {
                            val direction = cloudMessageDirection(newest.type) ?: continue
                            val conversationId = conversationIdFor(threadId)
                            enqueueCloudEvent(
                                source = newest.source,
                                providerId = newest.providerId,
                                sender = SenderIdentity.eventAddress(newest.rawAddress, newest.normalizedAddress),
                                body = newest.body
                            ) {
                                val revision = stableRevision(
                                    "conversation:$conversationId:${newest.source}:${newest.providerId}:${newest.date}:$unread:$pinned:$archived:${newest.body.hashCode()}"
                                )
                                GatewayEventFactory.conversationUpserted(
                                    conversationId = conversationId,
                                    displayName = contactNameFor(newest.rawAddress, newest.normalizedAddress),
                                    address = SenderIdentity.eventAddress(newest.rawAddress, newest.normalizedAddress),
                                    lastMessagePreview = newest.body,
                                    lastMessageDirection = direction,
                                    lastMessageAt = newest.date,
                                    unreadCount = unread,
                                    pinned = pinned,
                                    archived = archived,
                                    revision = revision,
                                    androidThreadId = threadId
                                )
                            }
                        }
                    }
                } finally {
                    TraceSections.end()
                }
            }
            if (touched.isNotEmpty()) PerfTelemetry.noteRoomCommit()
            // ── FEATURE 12 (Smart Categories): immediate local classification ──
            // AFTER the message transaction commits, and handed to a dedicated
            // background scope that returns immediately, so a classifier problem
            // can never break or delay ingest. Rows whose classification is lost
            // to process death are picked up by the checkpointed backfill.
            if (inserted.isNotEmpty()) {
                runCatching {
                    com.autonomousone.messages.classification.MessageClassificationService
                        .schedule(appContext, inserted)
                }
                // ── FEATURE 6 (Media / Links / Files): asset index ──────────────
                // AFTER the message transaction commits, and handed to a dedicated
                // bounded queue that returns immediately, so extracting links or
                // reading MMS part metadata can never fail or delay ingest.
                // LINKS come from the body we just read (no provider call at all);
                // MMS parts cost ONE part query per batch. No history scan here —
                // pre-existing rows are covered by the checkpointed sweep.
                assetIndexer.enqueue(
                    inserted.map {
                        IndexableMessage(
                            source = it.source,
                            providerId = it.providerId,
                            threadId = it.threadId,
                            body = it.body,
                            date = it.date
                        )
                    }
                )
            }
            touched
        } finally {
            TraceSections.end()
        }
    }

    // ── PR-02: cloud outbox helpers (called INSIDE Room transactions) ──────

    /**
     * Builds the event row via [build] and inserts it into the durable
     * outbox (INSERT OR IGNORE). Runs INSIDE the caller's Room transaction:
     * the event commits atomically with the mutation it describes (Rule 4 —
     * no critical fire-and-forget). A dropped insert means the SAME
     * deterministic eventUuid is already queued/ACKed — logged, never doubled.
     */
    /**
     * Best-effort contact name for an address. Returns null when READ_CONTACTS
     * is missing or the contact map is empty — the PWA then falls back to the
     * phone number. ContactRepository keeps a process-wide cache (one provider
     * scan at most); resolution is additive to the envelope payload only.
     */
    /**
     * A contact display name, but ONLY for a real phone-number sender.
     *
     * Contacts are matched for subscriber numbers. Looking up `PARSIANBANK`, `Google` or `Ssh3-652` in
     * the address book is meaningless, and the normalized helper is empty for them — which is how a
     * branded sender ended up with no name AND no address at all. The raw provider value is the
     * identity; the contact map only decorates it when the sender genuinely is a number.
     */
    private fun contactNameFor(rawAddress: String?, normalizedAddress: String? = null): String? {
        val key = SenderIdentity.contactLookupKey(rawAddress, normalizedAddress) ?: return null
        val contacts = ContactRepository(appContext).getContactNameMap()
        if (contacts.isEmpty()) return null
        return contacts[key] ?: contacts[rawAddress?.trim().orEmpty()]
    }


    /**
     * The single choke point for cloud-event creation, which now REPORTS what it did (mission §70).
     *
     * It used to return Unit, so a caller could not tell "the event was written" from "the firewall
     * refused" — which is precisely how the scan came to count every row it offered as queued and
     * report `eligible == queued`. Reporting the attempt is the minimum needed for the arithmetic to
     * mean anything.
     */
    private suspend fun enqueueCloudEvent(
        source: String,
        providerId: Long,
        sender: String,
        body: String,
        build: suspend () -> GatewayEventOutboxEntity
    ): EnqueueAttempt {
        if (!syncAllowed) return EnqueueAttempt.SKIPPED_SYNC_OFF
        // ADR-006: SensitiveMessageFirewall — the SINGLE choke point for cloud
        // event creation, and the ONLY classifier. A LOCAL_ONLY decision means
        // the event row is never built/inserted (not "inserted then deleted").
        // Local audit never logs message content (ADR-006 §21).
        val firewall = com.autonomousone.messages.security.SensitiveMessageFirewall
        val verdict = firewall.classify(sender, body)
        val category = when (verdict.category) {
            com.autonomousone.messages.security.SensitiveMessageFirewall.Category.NORMAL -> ""
            com.autonomousone.messages.security.SensitiveMessageFirewall.Category.OTP_SECURITY_CODE -> "READ_OTP"
            com.autonomousone.messages.security.SensitiveMessageFirewall.Category.BANK_SECURITY_CODE -> "READ_BANK_SECURITY"
            com.autonomousone.messages.security.SensitiveMessageFirewall.Category.PASSWORD_RESET_CODE -> "READ_PASSWORD_RESET"
            com.autonomousone.messages.security.SensitiveMessageFirewall.Category.AUTHENTICATION_CODE -> "READ_AUTH_CODES"
            com.autonomousone.messages.security.SensitiveMessageFirewall.Category.FINANCIAL_NOTIFICATION -> "READ_FINANCIAL_NOTIFICATIONS"
        }
        val policy = firewall.resolvePolicy(
            verdict = verdict,
            sender = sender,
            localOnlySenders = messagingPrefs.localOnlySenders,
            syncAllowlist = messagingPrefs.syncAllowlistSenders,
            financialPolicy = messagingPrefs.financialNotificationPolicy,
            ambiguityMode = messagingPrefs.ambiguityMode
        )
        val explicitlyAuthorized = category.isNotEmpty() &&
            com.autonomousone.messages.security.ConversationKeyRepository(db)
                .hasAuthorizedHistoryReader(category)
        if (policy == com.autonomousone.messages.security.SensitiveMessageFirewall.Policy.LOCAL_ONLY &&
            !explicitlyAuthorized
        ) {
            // ADR-006 §11: when the user's financial policy is ASK, surface a
            // per-message prompt (Sync once / Keep private) instead of a
            // silent keep-local. The DEFAULT is still local: until the user
            // answers (or if they swipe the prompt away) the message never
            // leaves the device — §16 fail-closed. A prior "Sync once" for
            // THIS exact message flips it to sync-eligible.
            if (verdict.category == com.autonomousone.messages.security.SensitiveMessageFirewall.Category.FINANCIAL_NOTIFICATION &&
                messagingPrefs.financialNotificationPolicy ==
                com.autonomousone.messages.security.SensitiveMessageFirewall.Policy.ASK
            ) {
                if (com.autonomousone.messages.security.AskPolicyLedger
                        .isSyncAllowed(appContext, source, providerId)
                ) {
                    // explicit per-message user grant → fall through to SYNC
                } else {
                    com.autonomousone.messages.security.AskPrompt.notifyFinancialAsk(
                        appContext, source, providerId, sender
                    )
                    android.util.Log.i(
                        TAG,
                        "SYNC_FIREWALL: $source/$providerId category=${verdict.category} " +
                            "policy=ASK_PENDING rule=${verdict.rule}"
                    )
                    return EnqueueAttempt.SKIPPED_ASK_PENDING
                }
            }
            android.util.Log.w(
                TAG,
                "MESSAGE_BLOCKED_BY_FIREWALL source=$source providerId=$providerId " +
                    "category=${verdict.category} rule=${verdict.rule}"
            )
            android.util.Log.i(
                TAG,
                "SYNC_FIREWALL: $source/$providerId category=${verdict.category} " +
                    "policy=LOCAL_ONLY rule=${verdict.rule}"
            )
            return EnqueueAttempt.SKIPPED_LOCAL_ONLY
        }
        return run {
            val row = build()
            // "Hide from web" is a USER decision on this phone. Every event of a hidden opaque
            // conversation (or a hidden contact address, which also covers a new thread split) is
            // skipped before encryption/insertion; the web replica is removed by the
            // CONVERSATION_DELETED control event queued by setConversationWebVisibility.
            if (messagingPrefs.isHiddenFromWebConversation(row.aggregateId) ||
                messagingPrefs.isHiddenFromWebAddress(sender)
            ) {
                Log.i(
                    TAG,
                    "WEB_VISIBILITY: skipped ${row.eventType} for hidden conversation"
                )
                return@run EnqueueAttempt.SKIPPED_HIDDEN_FROM_WEB
            }
            if (db.gatewayEventOutboxDao().idOf(row.eventUuid) != null) {
                return@run EnqueueAttempt.ALREADY_PRESENT
            }
            val payload = org.json.JSONObject(GatewayEventFactory.decodePayloadEnvelope(row.ciphertext))
            val at = payload.optLong("dateMs", db.messageDao().findByKey(source, providerId)?.date ?: 0L)
            val encrypted = com.autonomousone.messages.security.ConversationKeyRepository(db).encrypt(row, category)
            val direction = payload.optString("direction", "unknown")
            val inserted = db.gatewayEventOutboxDao().insertOrIgnore(encrypted)
            if (inserted == -1L) {
                Log.d(TAG, "cloud event ${row.eventType}/${row.eventUuid} already queued/ACKed — deduped")
                EnqueueAttempt.ALREADY_PRESENT
            } else {
                Log.i(
                    TAG,
                    "cloud_event_queued eventId=${row.eventUuid} type=${row.eventType} direction=$direction " +
                        "conversationId=${row.aggregateId} source=$source providerId=$providerId"
                )
                EnqueueAttempt.INSERTED
            }
        }
    }

    /**
     * Opaque conversation UUID (TechSpec §12) for the thread — created on
     * first use in remote_conversation_map. Empty string = threadId 0
     * (unresolvable thread): the event still ships, addressable by its own id.
     */
    private suspend fun conversationIdFor(threadId: Long): String {
        if (threadId <= 0L) return ""
        val mapDao = db.remoteConversationMapDao()
        mapDao.getByThreadId(threadId)?.let { return it.conversationId }
        val uuid = java.util.UUID.randomUUID().toString()
        mapDao.insertOrIgnore(RemoteConversationMapEntity(uuid, threadId, System.currentTimeMillis()))
        // Lost an insert race → the winner's row is the mapping.
        return mapDao.getByThreadId(threadId)?.conversationId ?: uuid
    }

    /**
     * The stable conversation id for a thread, minting and persisting the mapping when absent.
     *
     * Exposed for the LOCAL sticky-SIM path, which must address the same conversation id the sync
     * engine uses — minting a second id for the same thread would split one conversation into two on
     * GMweb and send the preference to a conversation nobody is looking at.
     */
    suspend fun conversationIdForThreadForPreference(threadId: Long): String =
        conversationIdFor(threadId)

    /**
     * Emit a canonical `CONVERSATION_UPSERTED` for one conversation RIGHT NOW, carrying its sticky SIM.
     *
     * ## Why this exists
     *
     * A preference change is not a message. Without this, the only way GMweb would learn that a
     * conversation now sends on a different line is the NEXT message, a full sync or an app restart —
     * so a user could change the SIM in the app and watch the web client keep showing the old one
     * indefinitely, with no way to tell that from a stalled sync.
     *
     * ## Where the preference travels
     *
     * Inside the ENCRYPTED payload, exactly like every other conversation field. The outer envelope is
     * unchanged: it still carries only ids, sequence and crypto metadata, so a SIM choice is not
     * visible to anything that can read the transport but not the ciphertext.
     *
     * ## The message text in it
     *
     * The preview is the newest message's text, and this event is sealed with the ordinary key that
     * every linked device can read. So it does not go through [enqueueCloudEvent], which would
     * withhold the whole event and drop a legitimate preference change; instead [summaryPreview]
     * classifies the text and leaves it out when the message path would protect or withhold it.
     *
     * @return true when the durable event row was queued.
     */
    suspend fun emitConversationUpsertForThread(
        threadId: Long,
        conversationId: String,
        preferredSim: GatewayEventFactory.PreferredSimPayload
    ): Boolean = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext false
        if (!syncAllowed) return@withContext false
        val conversation = db.conversationDao().byThread(threadId) ?: return@withContext false
        if (conversationId.isBlank()) return@withContext false
        // A hidden conversation must not reappear on the web through a SIM-preference upsert.
        if (messagingPrefs.isHiddenFromWebConversation(conversationId) ||
            messagingPrefs.isHiddenFromWebAddress(conversation.rawAddress)
        ) {
            return@withContext false
        }

        val direction = cloudMessageDirection(conversation.lastMessageType) ?: "inbound"
        return@withContext try {
            // A preference change must be DISTINGUISHABLE from the message-driven upsert for the same
            // conversation, or the outbox's deterministic event identity would collapse the two and
            // drop whichever arrived second. The revision therefore includes the new preference.
            val revision = System.currentTimeMillis()
            val event = GatewayEventFactory.conversationUpserted(
                conversationId = conversationId,
                displayName = contactNameFor(conversation.rawAddress, conversation.normalizedAddress),
                address = SenderIdentity.eventAddress(
                    conversation.rawAddress,
                    conversation.normalizedAddress
                ),
                lastMessagePreview = summaryPreview(conversation),
                lastMessageDirection = direction,
                lastMessageAt = conversation.lastMessageDate,
                unreadCount = conversation.unreadCount,
                pinned = conversation.pinned,
                archived = conversation.archived,
                revision = revision,
                priority = GatewayEventOutboxEntity.PRIORITY_REALTIME,
                androidThreadId = threadId,
                preferredSim = preferredSim
            )
            // Sealed like every other conversation event: a plaintext row is dead-lettered on upload.
            val queued = insertControlEvent(event)
            DiagnosticLog.event(
                "GM_SIM_PREF",
                "conversation-event thread=$threadId queued=$queued " +
                    "preferredSim=${preferredSim::class.simpleName}"
            )
            queued
        } catch (e: Exception) {
            DiagnosticLog.event(
                "GM_SIM_PREF",
                "conversation-event failed thread=$threadId"
            )
            false
        }
    }

    /**
     * Pins chosen before [emitConversationUpsertForThread] sealed its event never reached a linked
     * device. Publishes each once, on a Primary only; an interrupted run goes on at the next start.
     */
    private suspend fun republishSimPinsOnce() {
        if (CompanionState.processLinked || !GatewayPreferences(appContext).identityRegistered) return
        val state = appContext.getSharedPreferences("sim_pin_republish", Context.MODE_PRIVATE)
        val republisher = SimPinRepublisher(
            cursor = { state.getLong("after", 0L) },
            saveCursor = { state.edit { putLong("after", it) } },
            owed = {
                state.getStringSet("owed", emptySet()).orEmpty().associate {
                    it.substringBefore(':').toLong() to it.substringAfter(':').toInt()
                }
            },
            saveOwed = { owed ->
                state.edit { putStringSet("owed", owed.map { "${it.key}:${it.value}" }.toSet()) }
            },
            page = { after, limit ->
                db.conversationPreferenceDao().pinnedSimsAfter(after, limit).map { it.threadId }
            },
            canRun = { syncAllowed },
            publish = publish@{ threadId ->
                // Read now: the pin may have changed since the run began, or been cleared.
                val pin = db.conversationPreferenceDao().get(threadId)
                val simRef = pin?.preferredSimRef ?: return@publish true
                // Not mirrored yet: try again at a later start.
                val conversation = db.conversationDao().byThread(threadId) ?: return@publish false
                val conversationId = conversationIdFor(threadId)
                // Hidden from the web: nothing is owed.
                if (messagingPrefs.isHiddenFromWebConversation(conversationId) ||
                    messagingPrefs.isHiddenFromWebAddress(conversation.rawAddress)
                ) {
                    return@publish true
                }
                emitConversationUpsertForThread(
                    threadId = threadId,
                    conversationId = conversationId,
                    preferredSim = GatewayEventFactory.PreferredSimPayload.Set(
                        simRef = simRef,
                        displayName = pin.preferredSimDisplayName,
                        carrierName = pin.preferredSimCarrierName,
                        slotIndex = pin.preferredSimSlotIndex
                    )
                )
            }
        )
        runCatching { republisher.run() }
            .onFailure { Log.w(TAG, "SIM pin republish stopped; retried at the next start", it) }
    }

    /**
     * Hide or show one conversation/contact on the web companion.
     *
     * Hiding is a USER privacy decision and has three parts:
     *  1. persist the address aliases and the opaque conversation id (the phone is the authority),
     *  2. suppress every not-yet-delivered event of that conversation and make all future enqueues
     *     return [EnqueueAttempt.SKIPPED_HIDDEN_FROM_WEB],
     *  3. queue `CONVERSATION_DELETED` so GMweb removes the conversation and its messages.
     *
     * Showing reverses (1) and (2) and queues a summary upsert; historical events that were already
     * hidden are made eligible again, so the web copy can be rebuilt from them.
     *
     * @return true when the local decision and its control event were durably written.
     */
    suspend fun setConversationWebVisibility(
        threadId: Long,
        rawAddress: String,
        hidden: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext false
        try {
            val conversationId = conversationIdFor(threadId)
            if (conversationId.isBlank()) return@withContext false
            val now = System.currentTimeMillis()

            if (hidden) {
                messagingPrefs.hideAddressFromWeb(rawAddress)
                messagingPrefs.hideConversationFromWeb(conversationId)
                db.gatewayEventOutboxDao().hideOutboxForAggregate(conversationId, now)
                insertControlEvent(
                    GatewayEventFactory.conversationDeleted(conversationId, revision = now)
                )
            } else {
                messagingPrefs.showAddressOnWeb(rawAddress)
                messagingPrefs.showConversationOnWeb(conversationId)
                db.gatewayEventOutboxDao().restoreHiddenOutboxForAggregate(conversationId)
                publishConversationSummary(threadId, conversationId, now)
            }

            // The contact snapshot excludes hidden numbers. Nudging the observer makes the web
            // contact disappear on the next debounce instead of waiting for the next app start.
            runCatching {
                appContext.contentResolver.notifyChange(
                    android.provider.ContactsContract.Contacts.CONTENT_URI,
                    null
                )
            }
            DiagnosticLog.event(
                "WEB_VISIBILITY",
                if (hidden) "hidden thread=$threadId" else "shown thread=$threadId"
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "setConversationWebVisibility failed thread=$threadId", e)
            false
        }
    }

    /**
     * Seals and queues an already-built conversation event. It does not look at the hidden list:
     * [setConversationWebVisibility] must publish the delete that hides a conversation and the upsert
     * that shows it while that same conversation is hidden or being hidden, and
     * [emitConversationUpsertForThread] checks the list itself before calling.
     */
    private suspend fun insertControlEvent(row: GatewayEventOutboxEntity): Boolean {
        val encrypted = com.autonomousone.messages.security.ConversationKeyRepository(db)
            .encrypt(row, "")
        return db.gatewayEventOutboxDao().insertOrIgnore(encrypted) != -1L
    }

    /** The preview a summary under the ordinary key may carry; null leaves the text out. */
    private suspend fun summaryPreview(conversation: ConversationEntity): String? {
        val latest = db.messageDao().newestActiveForThread(conversation.threadId) ?: return null
        return com.autonomousone.messages.security.SummaryPreview.text(
            snippet = conversation.snippet,
            latestBody = latest.body,
            sender = SenderIdentity.eventAddress(latest.rawAddress, latest.normalizedAddress),
            localOnlySenders = messagingPrefs.localOnlySenders,
            syncAllowlist = messagingPrefs.syncAllowlistSenders,
            financialPolicy = messagingPrefs.financialNotificationPolicy,
            ambiguityMode = messagingPrefs.ambiguityMode
        )
    }

    private suspend fun publishConversationSummary(
        threadId: Long,
        conversationId: String,
        now: Long,
    ): Boolean {
        val conversation = db.conversationDao().byThread(threadId) ?: return false
        val direction = cloudMessageDirection(conversation.lastMessageType) ?: "inbound"
        val event = GatewayEventFactory.conversationUpserted(
            conversationId = conversationId,
            displayName = contactNameFor(conversation.rawAddress, conversation.normalizedAddress),
            address = SenderIdentity.eventAddress(
                conversation.rawAddress,
                conversation.normalizedAddress
            ),
            lastMessagePreview = summaryPreview(conversation),
            lastMessageDirection = direction,
            lastMessageAt = conversation.lastMessageDate,
            unreadCount = conversation.unreadCount,
            pinned = conversation.pinned,
            archived = conversation.archived,
            revision = now,
            priority = GatewayEventOutboxEntity.PRIORITY_REALTIME,
            androidThreadId = threadId
        )
        return insertControlEvent(event)
    }

    // ── Reconcile path (repair/recovery) ───────────────────────────────────

    private suspend fun applyReconcile(request: ReconcileRequest) = withContext(Dispatchers.IO) {
        when (request) {
            is ReconcileRequest.ForThread -> {
                repairThreadInShadow(request.threadId)
            }
            is ReconcileRequest.TailDelta -> {
                val mark = PerfTelemetry.mark()
                TraceSections.begin(TraceSections.TAIL_DELTA)
                try {
                    val sms = syncSource(MessageEntity.SOURCE_SMS)
                    val mms = syncSource(MessageEntity.SOURCE_MMS)
                    if (sms.initialWindowLanded || mms.initialWindowLanded) fullRebuildConversations()
                    val now = System.currentTimeMillis()
                    val stateDao = db.syncStateDao()
                    if (sms.initialWindowLanded) stateDao.markInitialWindowReady(MessageEntity.SOURCE_SMS, now)
                    if (mms.initialWindowLanded) stateDao.markInitialWindowReady(MessageEntity.SOURCE_MMS, now)
                    // Generic/unknown notifications get BOTH the newest-watermark
                    // delta and a small recent overlap. Never a FullSync.
                    repairRecentOverlap()
                } finally {
                    TraceSections.end()
                    PerfTelemetry.recordSince(PerfMetric.TAIL_DELTA, mark)
                }
            }
            is ReconcileRequest.FullSync -> {
                // Ledger hygiene piggybacks the periodic full sync (it runs
                // on app start + pulls, never mid-conversation): the send
                // stats only power a "today" chip, so a 90-day horizon is
                // generous while keeping the table bounded.
                db.sendSegmentDao().pruneBefore(System.currentTimeMillis() - 90L * 24 * 3600 * 1000)
                val sms = syncSource(MessageEntity.SOURCE_SMS)
                val mms = syncSource(MessageEntity.SOURCE_MMS)
                // ── Cutover ordering (fixes "list showed, then went empty") ──
                // syncSource deliberately leaves initialWindowReady FALSE when
                // the window just landed. The flag may only flip AFTER the
                // conversations projection has been rebuilt from the mirrored
                // messages — isShadowReady() gates Room reads, so the UI can
                // never observe "ready" against an empty/missing projection.
                // If the process dies in between, the next reconcile redoes
                // the (idempotent) window + rebuild before marking again.
                if (sms.projectionStale || mms.projectionStale) {
                    fullRebuildConversations()
                }
                val now = System.currentTimeMillis()
                val stateDao = db.syncStateDao()
                if (sms.initialWindowLanded) stateDao.markInitialWindowReady(MessageEntity.SOURCE_SMS, now)
                if (mms.initialWindowLanded) stateDao.markInitialWindowReady(MessageEntity.SOURCE_MMS, now)
                // History backfill must NEVER block the caller (that was the
                // startup hang: 360K rows awaited inside the first syncNow).
                // ONE detached job crawls SMS then MMS and rebuilds the
                // projection a single time at the end — two concurrent
                // crawlers each calling fullRebuildConversations() doubled
                // provider load and made Home flicker through the crawl.
                scheduleBackfill()
            }
        }
    }

    /** One in-flight backfill per source; guarded by the DURABLE flag, not memory. */
    private val backfillInFlight = java.util.concurrent.ConcurrentHashMap<String, AtomicBoolean>()

    /**
     * The crawl runs on its own single thread at MIN_PRIORITY. Provider keyset
     * reads are synchronous repository calls and stay on this lane; no nested
     * Dispatchers.IO hop escapes the executor. Room projection work may use its
     * own dispatcher after each bounded batch, but provider history I/O stays
     * serialized and lower priority than interactive work.
     */
    private val backfillDispatcher by lazy {
        val factory = java.util.concurrent.ThreadFactory { r ->
            Thread(r, "sms-backfill").apply { priority = Thread.MIN_PRIORITY }
        }
        val executor = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.LinkedBlockingQueue(), factory
        )
        executor.asCoroutineDispatcher()
    }

    /**
     * Single detached crawl for BOTH sources, one projection rebuild at the
     * end. Durable per-source keyset cursors mean a kill resumes exactly
     * where each crawl stopped; the per-source AtomicBoolean keeps two
     * reconciles from launching overlapping crawls.
     */
    private fun scheduleBackfill() {
        syncScope.launch(backfillDispatcher) {
            val smsGuard = backfillInFlight.getOrPut(MessageEntity.SOURCE_SMS) { AtomicBoolean(false) }
            val mmsGuard = backfillInFlight.getOrPut(MessageEntity.SOURCE_MMS) { AtomicBoolean(false) }
            var didWork = false
            if (smsGuard.compareAndSet(false, true)) {
                try {
                    didWork = backfillOlderKeyset(MessageEntity.SOURCE_SMS) || didWork
                } catch (e: Exception) {
                    Log.e(TAG, "backfill failed for SMS", e)
                } finally {
                    smsGuard.set(false)
                }
            }
            if (mmsGuard.compareAndSet(false, true)) {
                try {
                    didWork = backfillOlderKeyset(MessageEntity.SOURCE_MMS) || didWork
                } catch (e: Exception) {
                    Log.e(TAG, "backfill failed for MMS", e)
                } finally {
                    mmsGuard.set(false)
                }
            }
            // Canonical batch ingest repairs each touched projection once per
            // batch, so a global projection rebuild is no longer needed here.
            if (didWork) Log.d(TAG, "history backfill changed local Room rows")
            publishHistoricalConversationSnapshots()
            // Also repairs installations whose provider history was already
            // mirrored before cloud history production existed.
            backfillCloudHistory()
        }
    }

    /**
     * Produce the history event for one mirrored row and ACCOUNT for it (mission §33/§70).
     *
     * A thin wrapper on purpose: the accounting is applied on the single exit path, so no branch
     * inside the resolution can return an outcome the arithmetic never sees. Every way of losing a
     * clause here would show up as a scan that reports a smaller number than it read, which is the
     * failure mode §70 exists to make impossible.
     */
    internal suspend fun enqueueHistorical(entity: MessageEntity): HistoryRowOutcome {
        val outcome = resolveHistoryOutcome(entity)
        accountHistoryRow(entity.source, outcome)
        return outcome
    }

    /**
     * Fold one history row's outcome into its source's session (mission §25/§70).
     *
     * Called from [enqueueHistorical] because that is the ONE function both history producers go
     * through — the provider crawl and the mirror sweep — so a row is counted exactly once whichever
     * of them attributes it first, and neither producer can forget to count.
     *
     * The session is opened lazily and REUSED while it is open, across process restarts: an
     * unfinished scan of a source is the same session, whether the app died in the middle of it or
     * is simply still working. It is closed when the source's mirror sweep reaches exhaustion, and
     * the next history row after that opens a new one.
     */
    private suspend fun accountHistoryRow(source: String, outcome: HistoryRowOutcome) {
        if (!outcome.isAccounted) return
        val dao = db.historySyncSessionDao()
        val now = System.currentTimeMillis()
        val session = dao.openFor(source) ?: HistorySyncSessionEntity(
            sessionId = java.util.UUID.randomUUID().toString(),
            source = source,
            generation = HISTORY_GENERATION,
            startedAt = now,
            updatedAt = now,
        ).also { dao.upsert(it) }
        val delta = HistoryScanDelta.of(listOf(outcome))
        dao.accumulate(
            sessionId = session.sessionId,
            eligible = delta.eligible,
            enqueued = delta.enqueued,
            failed = delta.failed,
            skippedLocalOnly = delta.skippedLocalOnly,
            skippedAskPending = delta.skippedAskPending,
            skippedNoDirection = delta.skippedNoDirection,
            skippedSyncOff = delta.skippedSyncOff,
            updatedAt = now,
        )
    }

    /**
     * The history event for one mirrored row, and what became of it (mission §33).
     */
    private suspend fun resolveHistoryOutcome(entity: MessageEntity): HistoryRowOutcome {
        val direction = cloudMessageDirection(entity.type) ?: return HistoryScanAccounting.classify(
            HistoryRowObservation.NoDirection
        )
        val generation = HISTORY_GENERATION
        // The SAME identity realtime computes for this provider row (mission §33), so the two
        // paths converge on one outbox row instead of racing to create two.
        val eventId = GatewayEventFactory.eventUuidFor(
            GatewayEventFactory.Types.MESSAGE_CREATED, entity.source, entity.providerId, entity.date
        )
        val outbox = db.gatewayEventOutboxDao()

        // Realtime won the race: the row exists but carries no history metadata (it was created by
        // the realtime path, which knows nothing about ordinals). Stamp it rather than skipping —
        // an unstamped row is a permanent gap in the ack watermark walk.
        val existing = outbox.idOf(eventId)
        if (existing != null) {
            val checkpoint = db.cloudHistoryCheckpointDao().get(entity.source) ?: newCheckpoint(entity.source, generation)
            val ordinal = checkpoint.nextOrdinal
            val stamped = outbox.stampHistoryMetadata(
                eventUuid = eventId,
                source = entity.source,
                generation = generation,
                ordinal = ordinal,
                date = entity.date,
                providerId = entity.providerId
            )
            // stamped == 0 means the row already had history metadata (already swept, or a replay).
            // Its ordinal is deliberately left alone: rewriting it would remove the old ordinal
            // from the sequence and stall the watermark walk.
            if (stamped > 0) {
                db.cloudHistoryCheckpointDao().upsert(checkpoint.copy(
                    producerCursorDate = entity.date,
                    producerCursorProviderId = entity.providerId,
                    nextOrdinal = ordinal + 1,
                    sourceExhausted = false,
                    updatedAt = System.currentTimeMillis(),
                ))
                // First attribution of a row realtime had already replicated: a success, and counted
                // as one — but not as a NEW event, and the checkpoint has already moved.
                return HistoryScanAccounting.classify(HistoryRowObservation.AdoptedExistingEvent)
            }
            // Already attributed by an earlier pass of this session (or a cursor rewind re-reading
            // ground it covered). Counting it again would inflate `eligible` beyond the number of
            // messages the phone actually holds.
            return HistoryScanAccounting.classify(HistoryRowObservation.AlreadyAccounted)
        }

        val checkpoint = db.cloudHistoryCheckpointDao().get(entity.source) ?: newCheckpoint(entity.source, generation)
        val ordinal = checkpoint.nextOrdinal
        val sender = SenderIdentity.eventAddress(entity.rawAddress, entity.normalizedAddress)
        val attempt = enqueueCloudEvent(entity.source, entity.providerId, sender, entity.body) {
            GatewayEventFactory.messageCreated(
                source = entity.source,
                providerId = entity.providerId,
                conversationId = conversationIdFor(entity.threadId),
                direction = direction,
                body = entity.body,
                dateMs = entity.date,
                status = entity.status,
                address = SenderIdentity.eventAddress(entity.rawAddress, entity.normalizedAddress),
                contactName = contactNameFor(entity.rawAddress, entity.normalizedAddress),
                read = entity.read,
                revision = 1,
                priority = GatewayEventOutboxEntity.PRIORITY_BACKFILL,
            ).copy(
                historySource = entity.source,
                historyGeneration = generation,
                historyOrdinal = ordinal,
                historyDate = entity.date,
                historyProviderId = entity.providerId,
            )
        }
        if (outbox.idOf(eventId) != null) {
            db.cloudHistoryCheckpointDao().upsert(checkpoint.copy(
                producerCursorDate = entity.date,
                producerCursorProviderId = entity.providerId,
                nextOrdinal = ordinal + 1,
                sourceExhausted = false,
                updatedAt = System.currentTimeMillis(),
            ))
            return HistoryScanAccounting.classify(HistoryRowObservation.Attempted(attempt))
        }
        // The pipeline said it wrote something, or was not asked to, and there is no event. When it
        // was a deliberate skip that is the explained outcome; when it was not, this is the row that
        // §70 exists to count.
        return if (attempt == EnqueueAttempt.SKIPPED_LOCAL_ONLY ||
            attempt == EnqueueAttempt.SKIPPED_ASK_PENDING ||
            attempt == EnqueueAttempt.SKIPPED_SYNC_OFF ||
            attempt == EnqueueAttempt.SKIPPED_HIDDEN_FROM_WEB
        ) {
            HistoryScanAccounting.classify(HistoryRowObservation.Attempted(attempt))
        } else {
            HistoryScanAccounting.classify(HistoryRowObservation.EventMissingAfterInsert)
        }
    }

    private fun newCheckpoint(source: String, generation: Long) = CloudHistoryCheckpointEntity(
        source = source,
        generation = generation,
        producerCursorDate = Long.MAX_VALUE,
        producerCursorProviderId = Long.MAX_VALUE,
        nextOrdinal = 1,
        ackedContiguousOrdinal = 0,
        ackedCursorDate = Long.MAX_VALUE,
        ackedCursorProviderId = Long.MAX_VALUE,
        sourceExhausted = false,
        updatedAt = System.currentTimeMillis(),
    )

    /**
     * Enqueue the event a missed provider notification should have produced (mission §34).
     *
     * Deliberately NOT the history path: this carries no history ordinal and consumes no history
     * sequence number, so it cannot disturb the ack watermark. It is RECONCILIATION-priority and
     * RECONCILIATION-sourced, which keeps "where did this come from?" answerable.
     *
     * It still goes through [enqueueCloudEvent], so the ADR-006 firewall and encryption apply
     * exactly as they do for every other event — reconciliation cannot become a way around a
     * LOCAL_ONLY decision.
     *
     * @return true when an event row exists afterwards (newly inserted, or already present).
     */
    internal suspend fun enqueueReconciled(row: MirrorReconcileRow): Boolean {
        val direction = cloudMessageDirection(row.type) ?: return false
        val sender = SenderIdentity.eventAddress(row.rawAddress, row.normalizedAddress)
        enqueueCloudEvent(row.source, row.providerId, sender, row.body) {
            GatewayEventFactory.messageCreated(
                source = row.source,
                providerId = row.providerId,
                conversationId = conversationIdFor(row.threadId),
                direction = direction,
                body = row.body,
                dateMs = row.date,
                status = row.status,
                address = SenderIdentity.eventAddress(row.rawAddress, row.normalizedAddress),
                read = row.read,
                revision = 1,
                priority = GatewayEventOutboxEntity.PRIORITY_RECONCILIATION,
            )
        }
        val eventId = GatewayEventFactory.eventUuidFor(
            GatewayEventFactory.Types.MESSAGE_CREATED, row.source, row.providerId, row.date
        )
        return db.gatewayEventOutboxDao().idOf(eventId) != null
    }

    /**
     * Reconcile the recent mirror window against the outbox (mission §34/§35).
     *
     * Bounded and idempotent: it examines at most [limit] recent rows and enqueues only those with
     * no durable event. Running it twice changes nothing the second time.
     */
    suspend fun reconcileMissingEvents(
        now: Long = System.currentTimeMillis(),
        windowMs: Long = RECONCILE_WINDOW_MS,
        limit: Int = RECONCILE_LIMIT
    ): ReconcileResult = withContext(Dispatchers.IO) {
        if (CompanionState.processLinked) return@withContext ReconcileResult(examined = 0, recovered = 0)
        val since = now - windowMs
        val rows = runCatching { db.mirrorReconcileDao().recentWindow(since, limit) }
            .getOrDefault(emptyList())
        val outbox = db.gatewayEventOutboxDao()
        // Look the candidates up in ONE query, then let the pure policy decide. The canonical id is
        // computed rather than stored, so the ids have to be built here — but they are looked up as a
        // set, because a point query per row is the difference between a background pass and a
        // battery complaint once the same shape is reused by the full-mirror sweep (§35).
        val candidates = MirrorReconcilePolicy.candidates(rows)
        val existingIds = if (candidates.isEmpty()) {
            emptySet()
        } else {
            outbox.existingEventIds(candidates.map { MirrorReconcilePolicy.canonicalId(it) }).toHashSet()
        }
        val missing = MirrorReconcilePolicy.missing(rows, existingIds)
        var recovered = 0
        var skipped = 0
        for (row in missing) {
            // A row whose type maps to no cloud direction is intentionally not replicated.
            if (cloudMessageDirection(row.type) == null) {
                skipped++
                continue
            }
            if (enqueueReconciled(row)) recovered++
        }
        ReconcileResult(
            examined = rows.size,
            recovered = recovered,
            skippedNoDirection = skipped,
            windowSize = rows.size
        ).also { result ->
            // Publish the finding so diagnostics can report it (mission §70). A repair that only
            // reached a log line left "are any messages unexplained?" unanswerable.
            MirrorReconcileStatus.record(result, now)
        }
    }

    /**
     * Walk one bounded page of the full-mirror verification, per source (mission §35).
     *
     * The recent-window check above can only see the last 48 hours, so a message whose event was lost
     * three weeks ago is inside no window it examines — and once the history scan has finished, that
     * scan never revisits those rows either. This is the pass that asks the question over the whole
     * mirror, resumably: the cursor is durable, so a device that restarts repeatedly still advances.
     *
     * **Gated on the history scan being finished.** Verifying a mirror that is still being filled
     * would walk rows the producer is about to produce, and every one of them would look like a
     * recovered gap — noise that would also *hide* a real one.
     *
     * @return how many rows this call examined, or 0 when it did nothing (gate closed, or the sweep
     *   for that source is already complete).
     */
    suspend fun verifyMirrorPage(
        now: Long = System.currentTimeMillis(),
        limit: Int = MirrorVerifyPolicy.PAGE_LIMIT
    ): Int = withContext(Dispatchers.IO) {
        if (CompanionState.processLinked) return@withContext 0
        var examined = 0
        for (source in listOf(MessageEntity.SOURCE_SMS, MessageEntity.SOURCE_MMS)) {
            examined += runCatching { verifyMirrorPageFor(source, now, limit) }.getOrDefault(0)
        }
        examined
    }

    private suspend fun verifyMirrorPageFor(source: String, now: Long, limit: Int): Int {
        // The producer has not finished, so the mirror is still growing from the past. Verifying now
        // would manufacture findings.
        if (db.syncStateDao().forSource(source)?.historyBackfillComplete != true) return 0

        val dao = db.mirrorVerifyStateDao()
        val stored = dao.get(source)
        if (stored != null && stored.progress().complete) return 0
        val progress = stored?.progress() ?: MirrorVerifyPolicy.start(source, now)

        val page = db.mirrorReconcileDao().pageBefore(
            source = source,
            beforeDate = progress.cursor.date,
            beforeId = progress.cursor.providerId,
            limit = limit
        )

        // One batched existence query for the whole page rather than one per row: the single-row
        // lookup is correct and would make a 360k-row sweep 360k queries.
        val candidates = MirrorReconcilePolicy.candidates(page)
        val existingIds = if (candidates.isEmpty()) {
            emptySet()
        } else {
            db.gatewayEventOutboxDao()
                .existingEventIds(candidates.map { MirrorReconcilePolicy.canonicalId(it) })
                .toHashSet()
        }

        val missing = MirrorReconcilePolicy.missing(page, existingIds)
        var skipped = 0
        var recovered = 0
        for (row in missing) {
            if (cloudMessageDirection(row.type) == null) {
                skipped++
                continue
            }
            if (enqueueReconciled(row)) recovered++
        }
        val next = MirrorVerifyPolicy.nextCursor(page)
        val tally = MirrorVerifyPolicy.page(
            examined = page.size,
            eligible = candidates.size,
            missing = missing.size,
            skippedNoDirection = skipped,
            next = next,
            limit = limit
        )
        // A tally that does not balance is a bug in this accounting, not a lost message; assert it in
        // debug so it cannot silently become a reassuring number in a diagnostic.
        if (!tally.balances) {
            Log.e(TAG, "MIRROR_VERIFY tally does not balance source=$source page=${page.size}")
        }
        dao.upsert(MirrorVerifyStateEntity.of(MirrorVerifyPolicy.apply(progress, tally, now), now))
        if (recovered > 0) {
            Log.w(
                TAG,
                "MIRROR_VERIFY source=$source recovered=$recovered " +
                    "examinedSoFar=${progress.examined + page.size}"
            )
        }
        return page.size
    }

    private suspend fun publishHistoricalConversationSnapshots() {
        var available = 2_000 - db.gatewayEventOutboxDao().pendingBackfillDepth()
        if (available <= 0) return
        for (conversation in db.conversationDao().all()) {
            if (available-- <= 0) break
            val direction = cloudMessageDirection(conversation.lastMessageType) ?: continue
            enqueueCloudEvent(
                source = MessageEntity.SOURCE_SMS,
                providerId = 0,
                sender = SenderIdentity.eventAddress(conversation.rawAddress, conversation.normalizedAddress),
                body = conversation.snippet,
            ) {
                GatewayEventFactory.conversationUpserted(
                    conversationId = conversationIdFor(conversation.threadId),
                    displayName = contactNameFor(conversation.rawAddress, conversation.normalizedAddress),
                    address = SenderIdentity.eventAddress(conversation.rawAddress, conversation.normalizedAddress),
                    lastMessagePreview = conversation.snippet,
                    lastMessageDirection = direction,
                    lastMessageAt = conversation.lastMessageDate,
                    unreadCount = conversation.unreadCount,
                    pinned = conversation.pinned,
                    archived = conversation.archived,
                    revision = 1,
                    priority = GatewayEventOutboxEntity.PRIORITY_BACKFILL,
                )
            }
        }
    }

    private suspend fun backfillCloudHistory() {
        val maxPendingBackfill = 2_000
        for (source in listOf(MessageEntity.SOURCE_SMS, MessageEntity.SOURCE_MMS)) {
            // v3 intentionally starts a fresh cursor. v1 advanced its cursor
            // even when the old privacy-strict default rejected every normal
            // message, permanently skipping those rows on later retries.
            // v3 replays the phone source-of-truth with v3 event identities and
            // one full-history key. Run the server reset migration before
            // deploying this Android build so old and replacement events do not coexist.
            db.withTransaction {
                val checkpoint = db.cloudHistoryCheckpointDao().get(source)
                if (checkpoint != null && checkpoint.nextOrdinal > checkpoint.ackedContiguousOrdinal + 1) {
                    val first = db.gatewayEventOutboxDao().historyAfter(
                        source, checkpoint.generation, checkpoint.ackedContiguousOrdinal, 1
                    ).firstOrNull()
                    if (first == null || first.historyOrdinal != checkpoint.ackedContiguousOrdinal + 1) {
                        db.cloudHistoryCheckpointDao().upsert(checkpoint.copy(
                            producerCursorDate = checkpoint.ackedCursorDate,
                            producerCursorProviderId = checkpoint.ackedCursorProviderId,
                            nextOrdinal = checkpoint.ackedContiguousOrdinal + 1,
                            sourceExhausted = false,
                            updatedAt = System.currentTimeMillis(),
                        ))
                    }
                }
            }
            while (syncAllowed) {
                val available = maxPendingBackfill - db.gatewayEventOutboxDao().pendingBackfillDepth()
                if (available <= 0) break
                val count = db.withTransaction {
                    val cursor = db.cloudHistoryCheckpointDao().get(source)
                        ?: CloudHistoryCheckpointEntity(
                            source, HISTORY_GENERATION, Long.MAX_VALUE, Long.MAX_VALUE, 1,
                            0, Long.MAX_VALUE, Long.MAX_VALUE, false, System.currentTimeMillis()
                        ).also { db.cloudHistoryCheckpointDao().upsert(it) }
                    val beforeDate = cursor.producerCursorDate
                    val beforeId = cursor.producerCursorProviderId
                    val pageLimit = minOf(100, available)
                    val page = db.messageDao().cloudHistoryPage(source, beforeDate, beforeId, pageLimit)
                    // No local counters: each row is accounted for inside enqueueHistorical, because
                    // the provider crawl attributes some of these rows first and counting here as
                    // well would count those twice.
                    page.forEach { enqueueHistorical(it) }
                    val latest = db.cloudHistoryCheckpointDao().get(source)
                    if (page.isNotEmpty() && latest != null) {
                        db.cloudHistoryCheckpointDao().upsert(latest.copy(
                            producerCursorDate = page.last().date,
                            producerCursorProviderId = page.last().providerId,
                            sourceExhausted = page.size < pageLimit,
                            updatedAt = System.currentTimeMillis(),
                        ))
                    } else if (page.isEmpty() && latest != null) {
                        db.cloudHistoryCheckpointDao().upsert(latest.copy(
                            sourceExhausted = true,
                            updatedAt = System.currentTimeMillis(),
                        ))
                    }
                    page.size
                }
                if (count < minOf(100, available)) break
                yield()
            }
            // The source's mirror sweep has reached the end of what the mirror holds. Close the
            // session so its numbers describe a finished scan, and print the arithmetic instead of a
            // number that was structurally incapable of differing from `eligible`.
            //
            // `SYNC_REPORT` used to log `eligible=N queued=N` — the same value twice, because
            // `queued` counted every row OFFERED to the enqueue path including rows the firewall
            // refused. It is a log line, so nothing ever failed; it just quietly asserted that
            // nothing had been dropped (mission §70).
            val open = db.historySyncSessionDao().openFor(source)
            if (open != null) {
                val exhausted = db.cloudHistoryCheckpointDao().get(source)?.sourceExhausted == true
                if (exhausted) {
                    db.historySyncSessionDao().close(open.sessionId, System.currentTimeMillis(), true)
                }
                val session = db.historySyncSessionDao().get(open.sessionId)?.counters()
                if (session != null) {
                    Log.i(
                        TAG,
                        "SYNC_REPORT source=$source eligible=${session.eligible} " +
                            "enqueued=${session.enqueued} skipped=${session.skipped} " +
                            "failed=${session.failed} balanced=${session.balances} " +
                            "scanExhausted=${session.scanExhausted}"
                    )
                    HistoryScanAccounting.alarm(session)?.let { Log.w(TAG, "SYNC_GAP source=$source $it") }
                }
            }
        }
    }

    /** What a per-source sync pass achieved this reconcile. */
    private data class SourceSyncResult(
        /** The initial window landed THIS pass → caller must rebuild the
         *  projection and only then flip initialWindowReady. */
        val initialWindowLanded: Boolean,
        /** Rows changed → the conversation projection needs a rebuild. */
        val projectionStale: Boolean,
        /**
         * Threads touched by rows mirrored in THIS pass. The realtime path
         * recomputes exactly these projections — it must never rebuild the
         * global projection for a small delta.
         */
        val touchedThreadIds: List<Long> = emptyList()
    )

    // ── Provider sync (reconcile path only) ────────────────────────────────

    private suspend fun syncSource(source: String): SourceSyncResult {
        val stateDao = db.syncStateDao()
        val state = stateDao.forSource(source)
            ?: SyncStateEntity(source = source, newestDate = 0L).also { stateDao.upsert(it) }

        return if (!state.initialWindowReady) {
            val read = readOlderPageStrict(source, Long.MAX_VALUE, Long.MAX_VALUE, FIRST_BATCH)
            val batch = when (read) {
                is ProviderRead.Success -> read.value
                is ProviderRead.Failure -> throw IllegalStateException("provider bootstrap failed $source: ${read.reason}", read.cause)
            }
            val touched = ingestProviderRows(source, batch, DiscoveryMode.STARTUP_DELTA)
            val now = System.currentTimeMillis()
            if (batch.isNotEmpty()) {
                val newest = batch.maxWithOrNull(compareBy<Sms> { it.date }.thenBy { providerId(it) })!!
                stateDao.advanceNewest(source, newest.date, providerId(newest), now)
                val oldest = batch.minWithOrNull(compareBy<Sms> { it.date }.thenBy { providerId(it) })!!
                stateDao.advanceOldest(source, oldest.date, providerId(oldest), now)
            }
            SourceSyncResult(true, touched.isNotEmpty(), touched.toList())
        } else {
            val read = readNewerThanStrict(source, state.newestDate, state.newestId, FIRST_BATCH)
            val fresh = when (read) {
                is ProviderRead.Success -> read.value
                is ProviderRead.Failure -> throw IllegalStateException("provider delta failed $source: ${read.reason}", read.cause)
            }
            val touched = ingestProviderRows(source, fresh, DiscoveryMode.REALTIME_RECONCILE)
            if (fresh.isNotEmpty()) {
                val newest = fresh.maxWithOrNull(compareBy<Sms> { it.date }.thenBy { providerId(it) })!!
                stateDao.advanceNewest(source, newest.date, providerId(newest), System.currentTimeMillis())
            } else stateDao.touchReconcile(source, System.currentTimeMillis())
            SourceSyncResult(false, touched.isNotEmpty(), touched.toList())
        }
    }

    private suspend fun backfillOlderKeyset(source: String): Boolean {
        val stateDao = db.syncStateDao()
        var cursor = stateDao.forSource(source) ?: return false
        if (!HistoryWatermarkPolicy.needsProviderScan(source, cursor)) return false
        var changedAny = false
        while (true) {
            val mark = PerfTelemetry.mark()
            TraceSections.begin(TraceSections.HISTORY_BACKFILL_BATCH)
            val batch = try {
                when (val read = readOlderPageStrict(source, cursor.oldestDate, cursor.oldestId, BACKFILL_BATCH)) {
                    is ProviderRead.Success -> read.value
                    is ProviderRead.Failure -> throw IllegalStateException("history provider read failed $source: ${read.reason}", read.cause)
                }
            } finally {
                TraceSections.end()
                PerfTelemetry.recordSince(PerfMetric.HISTORY_BACKFILL_BATCH, mark)
            }
            if (batch.isEmpty()) break
            val touched = ingestProviderRows(source, batch, DiscoveryMode.HISTORY_BACKFILL)
            changedAny = changedAny || touched.isNotEmpty()
            val oldest = batch.minWithOrNull(compareBy<Sms> { it.date }.thenBy { providerId(it) })!!
            stateDao.advanceOldest(source, oldest.date, providerId(oldest), System.currentTimeMillis())
            if (batch.size < BACKFILL_BATCH) break
            cursor = stateDao.forSource(source) ?: return changedAny
            yield()
        }
        stateDao.markHistoryComplete(source, System.currentTimeMillis())
        Log.d(TAG, "backfill complete for $source (strict keyset watermark cursor)")
        return changedAny
    }

    /**
     * Read exactly ONE message from the provider by its native ID.
     * O(1) — no scan, no offset, no window.
     */
    private suspend fun readExactMessage(source: String, providerId: Long): Sms? =
        withContext(Dispatchers.IO) {
            when (source) {
                MessageEntity.SOURCE_SMS -> {
                    smsRepository.querySmsRaw(
                        selection = "${Telephony.Sms._ID} = ?",
                        selectionArgs = arrayOf(providerId.toString()),
                        sortOrder = "${Telephony.Sms.DATE} DESC",
                        limit = 1
                    ).firstOrNull()
                }
                MessageEntity.SOURCE_MMS -> {
                    smsRepository.queryMmsRaw(
                        selection = "${Telephony.Mms._ID} = ?",
                        selectionArgs = arrayOf(providerId.toString()),
                        sortOrder = "${Telephony.Mms.DATE} DESC",
                        limit = 1
                    ).firstOrNull()
                }
                else -> null
            }
        }

    /**
     * Rows strictly newer than the (date,id) watermark — keyset, so a message
     * inserted with the same timestamp as the watermark is still picked up.
     */
    private fun readOlderPageStrict(
        source: String,
        beforeDate: Long,
        beforeId: Long,
        limit: Int
    ): ProviderRead<List<Sms>> = if (source == MessageEntity.SOURCE_SMS) {
        smsRepository.readSmsStrict(
            selection = "(${Telephony.Sms.DATE} < ?) OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?)",
            selectionArgs = arrayOf(beforeDate.toString(), beforeDate.toString(), beforeId.toString()),
            sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            limit = limit
        )
    } else {
        smsRepository.readMmsStrict(
            selection = "(${Telephony.Mms.DATE} < ?) OR (${Telephony.Mms.DATE} = ? AND ${Telephony.Mms._ID} < ?)",
            selectionArgs = arrayOf((beforeDate / 1000L).toString(), (beforeDate / 1000L).toString(), beforeId.toString()),
            sortOrder = "${Telephony.Mms.DATE} DESC, ${Telephony.Mms._ID} DESC",
            limit = limit
        )
    }

    private fun readNewerThanStrict(
        source: String,
        newestMs: Long,
        newestId: Long,
        limit: Int
    ): ProviderRead<List<Sms>> = if (source == MessageEntity.SOURCE_SMS) {
        smsRepository.readSmsStrict(
            selection = "(${Telephony.Sms.DATE} > ?) OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} > ?)",
            selectionArgs = arrayOf(newestMs.toString(), newestMs.toString(), newestId.toString()),
            sortOrder = "${Telephony.Sms.DATE} ASC, ${Telephony.Sms._ID} ASC",
            limit = limit
        )
    } else {
        smsRepository.readMmsStrict(
            selection = "(${Telephony.Mms.DATE} > ?) OR (${Telephony.Mms.DATE} = ? AND ${Telephony.Mms._ID} > ?)",
            selectionArgs = arrayOf((newestMs / 1000L).toString(), (newestMs / 1000L).toString(), newestId.toString()),
            sortOrder = "${Telephony.Mms.DATE} ASC, ${Telephony.Mms._ID} ASC",
            limit = limit
        )
    }

    private fun toEntity(sms: Sms, source: String): MessageEntity? {
        val rawAddress = sms.sender.takeIf { it.isNotBlank() } ?: return null
        return MessageEntity(
            source = source,
            providerId = providerId(sms),
            threadId = sms.threadId,
            normalizedAddress = ContactRepository.normalizePhone(rawAddress),
            rawAddress = rawAddress,
            body = sms.message.orEmptyIfNull(),
            date = sms.date,
            type = sms.type,
            status = sms.status,
            dateSent = sms.dateSent,
            read = !sms.unread
        )
    }

    private fun String?.orEmptyIfNull() = this ?: ""

    /**
     * Native provider row id. SmsRepository encodes MMS rows with a NEGATIVE
     * `id` (id = -_id) to keep the UI's mixed list unambiguous — the
     * watermark and the Room `providerId` must use the same abs() mapping
     * toEntity writes, or the keyset predicates compare different id spaces.
     */
    private fun providerId(sms: Sms): Long = kotlin.math.abs(sms.id)

    // ── Mirror writes (app-initiated mutations) ────────────────────────────

    /**
     * Mirrors a conversation delete into Room.
     *
     * ONE transaction: the messages and the conversation projection must not be
     * observable in a half-deleted state (messages gone, conversation still on
     * Home) - a reader that catches that window renders a phantom conversation.
     */
    suspend fun deleteThreadFromShadow(threadId: Long) = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext
        db.withTransaction {
            db.messageDao().deleteThread(threadId)
            db.conversationDao().delete(threadId)
        }
    }

    /**
     * Rebuilds ONE thread's ACTIVE-UI conversation projection from the Room
     * mirror. NO provider access: it re-reads the mirror Room already holds.
     *
     * This is the whole Room-side half of TRASH (v3.4.0 FEATURE 8), and it is
     * deliberately ONE entry point for both directions:
     *
     *  - after a conversation is moved to Trash: the tombstone now hides its
     *    deleted snapshot, so the projection rolls back to the newest ACTIVE
     *    message (or disappears entirely when none is left). The user sees the
     *    row vanish immediately, and the RAW mirror keeps every row, which is
     *    what makes Undo a no-op for the provider;
     *  - after a Restore: the tombstone is gone, so the SAME call rebuilds the
     *    pre-trash projection (snippet, date, unread count) from the mirror.
     *
     * Idempotent and cheap: `newestActiveForThread` + `countActiveUnread` are
     * indexed single-thread reads, and the projection write is one statement.
     * The caller owns the tombstone state (TrashRepository) — this method only
     * makes the projection agree with it.
     */
    suspend fun rebuildThreadProjectionFromMirror(threadId: Long) = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext
        rebuildConversationProjection(threadId, preserveFlags = true)
    }

    /**
     * Startup/Home-load safety net for a stale attention projection.
     *
     * Sweeps every state Home renders as attention — SENDING, SEND_STATUS_UNKNOWN, NOT_SENT and
     * DELIVERY_UNKNOWN — not just SENDING. A thread is rebuilt when EITHER:
     *
     *  - its marker now CONTRADICTS the newest message (a delivery report landed after the last
     *    projection write, so the list still shows "Send status unknown" for a delivered message).
     *    This is repaired immediately: the row is already wrong, and the age rule below exists only
     *    to protect a send that is genuinely in flight; or
     *  - the marker is an attention state older than [staleAfterMs] (a refresh was missed entirely).
     *
     * Bounded and targeted: the DAO caps the candidate set at 50 attention threads and each check is
     * one indexed single-thread read, never a full rebuild.
     */
    suspend fun refreshStaleAttentionProjections(
        now: Long = System.currentTimeMillis(),
        staleAfterMs: Long = 2 * 60_000L
    ) {
        val stale = runCatching {
            db.conversationDao().attentionThreads()
                .mapNotNull { row ->
                    val newest = db.messageDao().newestActiveForThread(row.threadId)
                        ?: return@mapNotNull null
                    val derived = lastMessageUiStateOf(newest)
                    val wrongNow = StaleProjectionPolicy.disagrees(row.lastMessageUiState, derived)
                    val missed = StaleProjectionPolicy.isStale(
                        uiState = row.lastMessageUiState,
                        newestDate = newest.date,
                        now = now,
                        staleAfterMs = staleAfterMs
                    )
                    if (wrongNow || missed) {
                        if (wrongNow) {
                            // The list and the chat disagreed about one message; log the fact so a
                            // regression is visible in diagnostics, not only in a screenshot.
                            com.autonomousone.messages.utils.DiagnosticLog.event(
                                "PROJECTION",
                                "attention_mismatch thread=" + row.threadId +
                                    " projected=" + row.lastMessageUiState +
                                    " derived=" + derived
                            )
                        }
                        row.threadId
                    } else {
                        null
                    }
                }
        }.getOrDefault(emptyList())
        stale.forEach { threadId ->
            runCatching { rebuildConversationProjection(threadId, preserveFlags = true) }
        }
    }

    /** @deprecated use [refreshStaleAttentionProjections]; kept for callers from the v3.6.3 fix. */
    @Deprecated(
        "Use refreshStaleAttentionProjections",
        ReplaceWith("refreshStaleAttentionProjections(now, staleAfterMs)")
    )
    suspend fun refreshStaleSendingProjections(
        now: Long = System.currentTimeMillis(),
        staleAfterMs: Long = 2 * 60_000L
    ) = refreshStaleAttentionProjections(now, staleAfterMs)

    // PHASE 10.2 originally exposed `markThreadReadInShadow(threadId)` here: ONE transaction marking the
    // per-message read flags and the conversation unread counter together, because those are two views of
    // the same fact and a divergence lets Home clear a badge over messages that are still unread.
    //
    // It is DELETED rather than kept, because it had no callers and it was an UNBOUNDED read with no
    // authorization: `UPDATE messages SET read = 1 WHERE threadId = ? AND read = 0` marks every unread
    // message of the thread, including ones that arrived after the user last looked at it. Leaving an
    // unguarded whole-thread mutation reachable from anywhere is how the read bug would come back — the
    // next caller would have to remember to re-derive the authority that the read path already owns.
    //
    // The transaction itself was the right idea and it still exists, now carrying an explicit cause and
    // read horizon: `applyMarkThreadRead(threadId, upToProviderId)`.

    /**
     * Marks EVERY conversation read in Room, in ONE transaction.
     *
     * Home used to loop over the RENDERED conversations and run one shadow write
     * each: N transactions, and any conversation that was archived, filtered,
     * blocked or off-screen was silently skipped - leaving unread rows that
     * reappear as soon as the filter changes. Room is the authority, so this is
     * expressed over the whole table and the UI simply follows the Flow. The
     * provider write remains a separate, eventual bulk pass.
     */
    /**
     * Does Room still hold this exact identity?
     *
     * Used ONLY by the repair-intent maturity policy: a matured absence over an
     * EXPECT_EXISTS / REFRESH_STATUS row decides between "nothing to remove"
     * (resolve) and "a real local row may be stale" (become a delete CANDIDATE).
     * It is never used to justify a delete by itself.
     */
    suspend fun localRowExists(source: String, providerId: Long): Boolean =
        withContext(Dispatchers.IO) {
            db.messageDao().findByKey(source, providerId) != null
        }

    suspend fun markAllThreadsReadInShadow() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        db.withTransaction {
            db.messageDao().markAllRead(at = now, cause = ReadCause.MARK_ALL.name)
            db.conversationDao().markAllRead()
        }
    }

    /** Remote MARK_READ: update the shadow and durably publish THREAD_READ once. */
    suspend fun markThreadReadAndPublish(
        threadId: Long,
        upToProviderId: Long? = null,
        cause: ReadCause = ReadCause.REMOTE_MARK_READ
    ) {
        if (threadId > 0L) {
            applyMutation(MessageMutation.MarkThreadRead(threadId, upToProviderId, cause))
        }
    }

    /**
     * The highest mirrored provider id for a thread, or null when none can be established.
     *
     * Used as the READ HORIZON for a screen-authorised read: it is read before the mutation so the
     * boundary describes the past, and null tells the caller "this read cannot be bounded" rather than
     * silently permitting an unbounded one.
     */
    suspend fun readHorizonForThread(threadId: Long): Long? {
        if (threadId <= 0L) return null
        return runCatching { db.messageDao().highestProviderIdForThread(threadId) }.getOrNull()
    }

    /**
     * The conversation's durable unread count, or -1 when it cannot be read.
     *
     * Diagnostics only: it exists so a read can report the state it actually left behind, rather than
     * asserting success. -1 means "unknown", never "zero".
     */
    suspend fun conversationUnreadCount(threadId: Long): Int {
        if (threadId <= 0L) return -1
        return runCatching { db.conversationDao().byThread(threadId)?.unreadCount ?: -1 }.getOrDefault(-1)
    }

    /** Diagnostics: how many conversation badges disagree with the message rows. */
    suspend fun unreadProjectionMismatchCount(): Int =
        runCatching { db.conversationDao().unreadProjectionMismatchCount() }.getOrDefault(-1)

    /**
     * What actually happened when a read was applied — the FACT, not an assumption.
     *
     * The old path returned nothing, so a caller could not tell "the provider was updated and GMweb
     * will hear about it" from "the local read landed but the event was refused by a privacy gate"
     * from "nothing happened". A read command was acked COMPLETED in all three cases.
     */
    sealed interface ThreadReadOutcome {
        /** Local state updated AND the durable read event is in the outbox (queued or already there). */
        data object Published : ThreadReadOutcome

        /**
         * Local state updated, but no event left the device: the newest message of the thread is
         * LOCAL_ONLY (or sync is switched off). The phone is read; GMweb will not be told.
         */
        data class NotPublished(val attempt: String) : ThreadReadOutcome

        /** Nothing was applied (invalid thread id, or the write threw). */
        data object Failed : ThreadReadOutcome
    }

    /**
     * Apply a read and report whether the durable event was actually queued.
     *
     * The read event is gated on the thread's NEWEST message (content never leaves the device): a
     * conversation whose latest message is an OTP/bank/reset code is deliberately not published. That
     * gate must be VISIBLE to the caller rather than silently turning a refused publish into a
     * completed read command.
     */
    internal suspend fun applyMarkThreadRead(
        threadId: Long,
        cause: ReadCause
    ): ThreadReadOutcome = applyMarkThreadRead(threadId, upToProviderId = null, cause = cause)

    /**
     * Apply a read bounded to [upToProviderId] when the caller has one.
     *
     * [upToProviderId] is the highest provider row id that existed when the read was AUTHORISED. Passing
     * it makes the mutation describe the conversation as it was at that moment, so a message that
     * arrived after the user left is not consumed; null keeps the previous whole-thread behaviour, which
     * is correct for an explicit user or remote command ("mark this conversation read" is a decision
     * about the conversation, not about a snapshot of it).
     */
    internal suspend fun applyMarkThreadRead(
        threadId: Long,
        upToProviderId: Long?,
        cause: ReadCause
    ): ThreadReadOutcome {
        if (threadId <= 0L) return ThreadReadOutcome.Failed
        var published: EnqueueAttempt = EnqueueAttempt.SKIPPED_SYNC_OFF
        // What the conversation's unread counter was set to. Carried out of the transaction so the
        // published cloud event reports the same number the local projection holds.
        var remainingUnread = 0
        // Split into two phases: the essential DB mutations in a short transaction,
        // then cloud event enqueuing outside so arch_disk_io is not held during
        // firewall classification and outbox INSERTs.
        data class ReadSnapshot(
            val latest: MessageEntity?,
            val conversationId: String,
            val conversation: ConversationEntity?
        )
        var snapshot: ReadSnapshot? = null
        db.withTransaction {
            val now = System.currentTimeMillis()
            if (upToProviderId != null) {
                db.messageDao().markThreadReadUpTo(threadId, upToProviderId, now, cause.name)
            } else {
                db.messageDao().markThreadRead(threadId, now, cause.name)
            }
            remainingUnread = ConversationReadProjection.remainingUnreadAfter(
                bounded = upToProviderId != null,
                unreadIncomingInThread = { db.messageDao().unreadIncomingCountForThread(threadId) }
            )
            if (upToProviderId != null) {
                db.conversationDao().setUnreadCount(threadId, remainingUnread)
            } else {
                db.conversationDao().markRead(threadId)
            }
            val clearedBookmark = db.conversationPreferenceDao()
                .clearManualUnread(threadId, now = System.currentTimeMillis())
            if (clearedBookmark > 0) {
                ConversationReadAudit.manualUnreadCleared(threadId, source = "local_read")
            }
            val latest = db.messageDao().newestWindowForThread(threadId, 1).firstOrNull()
            snapshot = ReadSnapshot(
                latest = latest,
                conversationId = conversationIdFor(threadId),
                conversation = db.conversationDao().byThread(threadId)
            )
        }
        // Cloud event enqueuing runs OUTSIDE the transaction so arch_disk_io threads
        // are freed for Room queries (isShadowReady, UI reads) while this proceeds.
        val snap = snapshot
        if (snap != null) {
            published = enqueueCloudEvent(
                source = "sms",
                providerId = snap.latest?.providerId ?: 0L,
                sender = SenderIdentity.eventAddress(snap.latest?.rawAddress, snap.latest?.normalizedAddress),
                body = snap.latest?.body ?: ""
            ) {
                GatewayEventFactory.threadRead(
                    conversationId = snap.conversationId,
                    revisionKey = snap.latest?.let { "${it.source}:${it.providerId}:${it.date}" } ?: "empty"
                )
            }
            if (snap.latest != null && snap.conversation != null) {
                val direction = cloudMessageDirection(snap.latest.type)
                if (direction != null) {
                    enqueueCloudEvent(
                        source = snap.latest.source,
                        providerId = snap.latest.providerId,
                        // The raw address: a branded sender has no normalized one, and the
                        // firewall must still see who sent it.
                        sender = SenderIdentity.eventAddress(snap.latest.rawAddress, snap.latest.normalizedAddress),
                        body = snap.latest.body,
                    ) {
                        GatewayEventFactory.conversationUpserted(
                            conversationId = snap.conversationId,
                            displayName = contactNameFor(snap.latest.rawAddress, snap.latest.normalizedAddress),
                            address = SenderIdentity.eventAddress(snap.latest.rawAddress, snap.latest.normalizedAddress),
                            lastMessagePreview = snap.latest.body,
                            lastMessageDirection = direction,
                            lastMessageAt = snap.latest.date,
                            unreadCount = remainingUnread,
                            pinned = snap.conversation.pinned,
                            archived = snap.conversation.archived,
                        )
                    }
                }
            }
        }
        return when (published) {
            // Both mean the event is DURABLE: inserted now, or already there from an earlier read of
            // the same revision (the deterministic thread-read identity makes that a dedupe, §88).
            EnqueueAttempt.INSERTED, EnqueueAttempt.ALREADY_PRESENT -> ThreadReadOutcome.Published
            else -> ThreadReadOutcome.NotPublished(published.name)
        }
    }

    /**
     * Re-reads one thread's rows from the provider and repairs its shadow copy.
     * Cheap: one bounded window query.
     */
    suspend fun repairThreadInShadow(threadId: Long) = withContext(Dispatchers.IO) {
        if (threadId <= 0L) return@withContext
        val mark = PerfTelemetry.mark()
        TraceSections.begin(TraceSections.FOR_THREAD)
        try {
            val smsRead = smsRepository.querySmsThreadStrict(threadId, THREAD_REPAIR_LIMIT)
            val mmsRead = smsRepository.queryMmsThreadStrict(threadId, THREAD_REPAIR_LIMIT)
            val smsOk = smsRead is ProviderRead.Success
            val mmsOk = mmsRead is ProviderRead.Success
            val sms = (smsRead as? ProviderRead.Success)?.value.orEmpty()
            val mms = (mmsRead as? ProviderRead.Success)?.value.orEmpty()

            if (smsOk && mmsOk && sms.isEmpty() && mms.isEmpty()) {
                db.withTransaction {
                    db.messageDao().deleteThread(threadId)
                    db.conversationDao().delete(threadId)
                }
                return@withContext
            }

            if (smsOk) reconcileCoveredSource(threadId, MessageEntity.SOURCE_SMS, sms)
            if (mmsOk) reconcileCoveredSource(threadId, MessageEntity.SOURCE_MMS, mms)

            if (!smsOk || !mmsOk) {
                throw IllegalStateException(
                    PARTIAL_THREAD_REPAIR + " thread=" + threadId + " smsOk=" + smsOk + " mmsOk=" + mmsOk
                )
            }
        } finally {
            TraceSections.end()
            PerfTelemetry.recordSince(PerfMetric.FOR_THREAD, mark)
        }
    }

    private suspend fun reconcileCoveredSource(threadId: Long, source: String, providerRows: List<Sms>) {
        if (providerRows.isEmpty()) return
        ingestProviderRows(source, providerRows, DiscoveryMode.REALTIME_RECONCILE)
        val boundary = providerRows.last()
        val boundaryId = providerId(boundary)
        val localCovered = db.messageDao().rowsInCoveredThreadRange(
            source, threadId, boundary.date, boundaryId
        )
        val providerIds = providerRows.asSequence().map(::providerId).toHashSet()
        val queue = ProviderRepairQueue(appContext)
        var queued = false
        for (local in localCovered) {
            if (local.providerId !in providerIds) {
                queue.enqueue(source, local.providerId, ProviderRepairIntent.VERIFY_DELETE_CANDIDATE)
                queued = true
            }
        }
        if (queued) ChangeRouter.retryPendingExactReads(appContext)
    }

    private suspend fun repairRecentOverlap(limit: Int = 8) {
        var firstFailure: Throwable? = null
        for (threadId in db.messageDao().recentThreadIds(limit)) {
            try {
                repairThreadInShadow(threadId)
            } catch (t: Throwable) {
                if (firstFailure == null) firstFailure = t
            }
        }
        firstFailure?.let { throw it }
    }

    // ── Integrity audit ────────────────────────────────────────────────────

    private val integrityInFlight = AtomicBoolean(false)
    private val integrityDispatcher by lazy {
        val factory = java.util.concurrent.ThreadFactory { r ->
            Thread(r, "sms-integrity").apply { priority = Thread.MIN_PRIORITY }
        }
        java.util.concurrent.Executors.newSingleThreadExecutor(factory).asCoroutineDispatcher()
    }

    private fun scheduleIntegrityAudit() {
        if (!integrityInFlight.compareAndSet(false, true)) return
        syncScope.launch(integrityDispatcher) {
            try {
                runIntegrityAudit()
            } catch (e: Exception) {
                Log.e(TAG, "integrity audit failed; durable cursors retained", e)
            } finally {
                integrityInFlight.set(false)
                val states = kotlin.runCatching { db.integrityAuditDao().all() }.getOrDefault(emptyList())
                val now = System.currentTimeMillis()
                val delayMs = when {
                    states.any { it.state == IntegrityAuditStateEntity.STATE_RUNNING } -> 60_000L
                    states.isEmpty() -> 24L * 60L * 60L * 1000L
                    else -> states.map { (it.nextRunAt - now).coerceAtLeast(60_000L) }.minOrNull()
                        ?: 24L * 60L * 60L * 1000L
                }
                syncScope.launch {
                    kotlinx.coroutines.delay(delayMs)
                    scheduleIntegrityAudit()
                }
            }
        }
    }

    private suspend fun runIntegrityAudit() {
        for (source in listOf(MessageEntity.SOURCE_SMS, MessageEntity.SOURCE_MMS)) {
            auditRoomToProvider(source)
            auditProviderToRoom(source)
        }
    }

    private suspend fun beginAuditState(source: String, direction: IntegrityAuditDirection): IntegrityAuditStateEntity? {
        val dao = db.integrityAuditDao()
        val now = System.currentTimeMillis()
        val existing = dao.get(source, direction.name)
        if (existing != null && existing.state == IntegrityAuditStateEntity.STATE_IDLE && now < existing.nextRunAt) return null
        if (existing != null && existing.state == IntegrityAuditStateEntity.STATE_RUNNING) return existing
        val start = (existing ?: IntegrityAuditStateEntity(source, direction.name)).copy(
            cursorDate = Long.MAX_VALUE,
            cursorProviderId = Long.MAX_VALUE,
            cycleStartedAt = now,
            state = IntegrityAuditStateEntity.STATE_RUNNING,
            updatedAt = now
        )
        dao.upsert(start)
        return start
    }

    private suspend fun completeAuditState(state: IntegrityAuditStateEntity) {
        val now = System.currentTimeMillis()
        db.integrityAuditDao().upsert(state.copy(
            cursorDate = Long.MAX_VALUE,
            cursorProviderId = Long.MAX_VALUE,
            lastCompletedAt = now,
            nextRunAt = now + 24L * 60L * 60L * 1000L,
            state = IntegrityAuditStateEntity.STATE_IDLE,
            updatedAt = now
        ))
    }

    private suspend fun auditRoomToProvider(source: String) {
        var state = beginAuditState(source, IntegrityAuditDirection.ROOM_TO_PROVIDER) ?: return
        val repairQueue = ProviderRepairQueue(appContext)
        while (true) {
            val mark = PerfTelemetry.mark()
            TraceSections.begin(TraceSections.INTEGRITY_BATCH)
            try {
                val page = db.messageDao().auditPageForSource(source, state.cursorDate, state.cursorProviderId, 100)
                if (page.isEmpty()) {
                    completeAuditState(state)
                    return
                }
                var queued = false
                for (local in page) {
                    when (val read = readExactMessageStrict(source, local.providerId)) {
                        is ProviderRead.Success -> {
                            val provider = read.value
                            if (provider != null) {
                                // READ is a user-owned local fact once true. Repair the
                                // provider in the authoritative direction instead of
                                // letting a stale provider READ=0 resurrect unread.
                                if (local.read && provider.unread) {
                                    val write = smsRepository.markProviderRowReadStrict(source, local.providerId)
                                    if (write is com.autonomousone.messages.repository.SourceWriteResult.Failure) {
                                        repairQueue.enqueue(source, local.providerId, ProviderRepairIntent.EXPECT_EXISTS)
                                        queued = true
                                    }
                                }
                                ingestProviderRows(source, listOf(provider), DiscoveryMode.INTEGRITY_AUDIT)
                            } else {
                                // The page membership is first evidence; exact absence
                                // verification is the second independent observation.
                                repairQueue.enqueue(source, local.providerId, ProviderRepairIntent.VERIFY_DELETE_CANDIDATE)
                                queued = true
                            }
                        }
                        is ProviderRead.Failure -> {
                            // A provider failure is UNKNOWN, never delete evidence.
                            repairQueue.enqueue(source, local.providerId, ProviderRepairIntent.EXPECT_EXISTS)
                            queued = true
                        }
                    }
                }
                if (queued) ChangeRouter.retryPendingExactReads(appContext)
                val last = page.last()
                state = state.copy(cursorDate = last.date, cursorProviderId = last.providerId, updatedAt = System.currentTimeMillis())
                db.integrityAuditDao().upsert(state)
                yield()
            } finally {
                TraceSections.end()
                PerfTelemetry.recordSince(PerfMetric.INTEGRITY_BATCH, mark)
            }
        }
    }

    private suspend fun auditProviderToRoom(source: String) {
        var state = beginAuditState(source, IntegrityAuditDirection.PROVIDER_TO_ROOM) ?: return
        while (true) {
            val mark = PerfTelemetry.mark()
            TraceSections.begin(TraceSections.INTEGRITY_BATCH)
            try {
                val page = when (val read = readOlderPageStrict(source, state.cursorDate, state.cursorProviderId, 100)) {
                    is ProviderRead.Success -> read.value
                    is ProviderRead.Failure -> throw IllegalStateException("integrity provider page failed $source: ${read.reason}", read.cause)
                }
                if (page.isEmpty()) {
                    completeAuditState(state)
                    return
                }
                ingestProviderRows(source, page, DiscoveryMode.INTEGRITY_AUDIT)
                val last = page.last()
                state = state.copy(cursorDate = last.date, cursorProviderId = providerId(last), updatedAt = System.currentTimeMillis())
                db.integrityAuditDao().upsert(state)
                yield()
            } finally {
                TraceSections.end()
                PerfTelemetry.recordSince(PerfMetric.INTEGRITY_BATCH, mark)
            }
        }
    }

    // ── Conversation projection ────────────────────────────────────────────

    /**
     * Rebuilds ONE conversation row from the messages table.
     * Uses SQL COUNT for unread — O(unread_count) instead of O(total_messages).
     * Message + Conversation update in a single Room transaction.
     *
     * ACTIVE-UI, deliberately: `conversations` is what Home renders, so it is
     * rebuilt from the newest row the user can SEE. The RAW mirror is untouched.
     *
     * This ONE function therefore serves both halves of TRASH (v3.4.0 FEATURE 8):
     *
     *  - TRASH a conversation → the tombstone hides the snapshot, so the newest
     *    active row is either an OLDER surviving message (Home rolls back, never
     *    showing the deleted snippet) or nothing at all (the conversation leaves
     *    Home). No row is deleted from Room, so Restore needs no re-insert.
     *  - RESTORE it → clearing the tombstone makes the snapshot active again and
     *    the very same call rebuilds the pre-trash projection from the mirror.
     */
    private suspend fun rebuildConversationProjection(threadId: Long, preserveFlags: Boolean) {
        if (threadId <= 0L) return
        val database = db
        val dao = database.messageDao()
        val convDao = database.conversationDao()

        database.withTransaction {
            // ONE canonical newest order (date DESC, source DESC, providerId
            // DESC). pageForThread orders by date DESC, providerId DESC, so at an
            // equal timestamp SMS and MMS could disagree about which row is
            // newest depending on which query a caller happened to use.
            val newest = dao.newestActiveForThread(threadId)
            if (newest == null) {
                // No ACTIVE message is left in the thread — every row is deleted,
                // individually trashed, or hidden by a trashed-conversation
                // tombstone → the conversation must disappear from Home, not keep
                // a stale snippet/date forever.
                convDao.delete(threadId)
                return@withTransaction
            }
            val unread = dao.countActiveUnread(threadId)
            val existing = convDao.byThread(threadId)
            // ONE source of truth: the conversation badge is the count of unread incoming rows.
            // A stale projection is repaired here and recorded, so "the badge was wrong" becomes an
            // observable fact rather than a guess.
            if (existing != null && existing.unreadCount != unread) {
                ConversationReadAudit.readProjectionReconciled(
                    threadId = threadId,
                    unreadCount = unread,
                    source = "rebuild_projection"
                )
            }

            if (preserveFlags) {
                // A rebuild is authoritative: it must be able to move the
                // projection BACKWARDS after a delete. upsertPreservingFlags is
                // monotonic by design and is only for the realtime insert path.
                convDao.replaceProjectionPreservingFlags(
                    threadId = threadId,
                    normalizedAddress = newest.normalizedAddress,
                    rawAddress = newest.rawAddress,
                    snippet = newest.body,
                    lastMessageDate = newest.date,
                    unreadCount = unread,
                    // Same NOT NULL, no-default columns as the realtime path:
                    // a rebuild must satisfy them too or the whole thread
                    // vanishes. The row wins; the repositories only seed a
                    // genuine first insert.
                    pinnedOnInsert = existing?.pinned ?: (threadId in pinRepositoryIds()),
                    archivedOnInsert = existing?.archived ?: (threadId in archivedRepositoryIds()),
                    lastMessageType = newest.type,
                    lastMessageUiState = lastMessageUiStateOf(newest)
                )
            } else {
                convDao.upsertFull(
                    ConversationEntity(
                        threadId = threadId,
                        normalizedAddress = newest.normalizedAddress,
                        rawAddress = newest.rawAddress,
                        snippet = newest.body,
                        lastMessageDate = newest.date,
                        unreadCount = unread,
                        lastMessageType = newest.type,
                        pinned = existing?.pinned ?: (threadId in pinRepositoryIds()),
                        archived = existing?.archived ?: (threadId in archivedRepositoryIds()),
                        lastMessageUiState = lastMessageUiStateOf(newest)
                    )
                )
            }
        }
    }

    /**
     * Recomputes ONE thread's conversation projection using the canonical
     * projection rules.
     *
     * Shared by the recovery rebuild and the realtime tail so the two can never
     * diverge: a realtime delta must not need a different (or looser) copy of
     * these rules.
     */
    /**
     * Full rebuild: BOOTSTRAP / RECOVERY ONLY.
     *
     * Never on the realtime path — not from a ContentObserver event, not from
     * TailDelta for a small delta, not from marking read, not from resume.
     *
     * PHASE 5: the READ query count is CONSTANT, not linear in the number of
     * conversations.
     *
     * Before: rebuildConversationProjection() per thread, and that function is
     * newestForThread + countUnread + byThread, plus a pin/archive repository
     * round trip for every thread it had never seen - 3N+ reads.
     *
     * Now: two aggregate reads (newest row per thread, unread count per thread),
     * one projection read, and the pin/archive repositories consulted ONCE.
     * Only the WRITES remain per conversation, and no SQL shape avoids one row
     * per conversation.
     *
     * Each row still goes through the SAME
     * replaceProjectionPreservingFlags statement as the realtime and repair
     * paths, so a rebuild cannot diverge from them.
     */
    suspend fun fullRebuildConversations() = withContext(Dispatchers.IO) {
        val database = db
        val dao = database.messageDao()
        val convDao = database.conversationDao()

        // ACTIVE-UI authority (TRASH, v3.4.0 FEATURE 8). This rebuild OWNS the
        // `conversations` projection, and that projection is the ACTIVE UI. A
        // trashed conversation therefore does not appear in newestByThread — and
        // the stale-projection removal below then drops its row, which is exactly
        // "the item stays deleted" rather than "sync resurrected it from the
        // complete provider mirror it is allowed to keep in `messages`".
        val newestByThread = dao.newestActivePerThread()
        val unreadByThread = dao.unreadActiveCountsByThread().associate { it.threadId to it.unreadCount }
        val existingByThread = convDao.all().associateBy { it.threadId }
        val pinnedIds = pinRepositoryIds()
        val archivedIds = archivedRepositoryIds()

        // P0-13: a recovery rebuild is AUTHORITATIVE. A conversation projection
        // whose thread no longer has any message is a phantom: nothing else ever
        // revisits it, so it would stay on Home forever. (Pin/archive live in
        // their own repositories and are deliberately untouched: an archived
        // thread that no longer exists is still the user's archive state.)
        val liveThreadIds = newestByThread.mapTo(HashSet()) { it.threadId }
        val staleProjectionIds = existingByThread.keys - liveThreadIds
        if (staleProjectionIds.isNotEmpty()) {
            Log.i(TAG, "projection rebuild removing " + staleProjectionIds.size +
                " stale conversation(s)")
            staleProjectionIds.toList().chunked(REBUILD_CHUNK).forEach { chunk ->
                database.withTransaction {
                    for (staleId in chunk) convDao.delete(staleId)
                }
                yield()
            }
        }

        // Chunked transactions: a full rebuild can cover every conversation, and
        // one giant transaction would hold a write lock while blocking every
        // realtime mutation behind it. Each chunk is independently idempotent.
        newestByThread.chunked(REBUILD_CHUNK).forEach { chunk ->
            database.withTransaction {
                for (m in chunk) {
                    val existing = existingByThread[m.threadId]
                    convDao.replaceProjectionPreservingFlags(
                        threadId = m.threadId,
                        normalizedAddress = m.normalizedAddress,
                        rawAddress = m.rawAddress,
                        snippet = m.body,
                        lastMessageDate = m.date,
                        unreadCount = unreadByThread[m.threadId] ?: 0,
                        pinnedOnInsert = existing?.pinned ?: (m.threadId in pinnedIds),
                        archivedOnInsert = existing?.archived ?: (m.threadId in archivedIds),
                        lastMessageType = m.type,
                        lastMessageUiState = lastMessageUiStateOf(m)
                    )
                }
            }
            yield()
        }
    }

    /**
     * The `lastMessageUiState` value for a conversation whose newest message is [newest].
     *
     * ## Why this is derived here rather than in each surface
     *
     * The conversation list must show "⚠ Not sent · snippet" for the newest message. Deriving that in
     * Compose would mean the list and the chat bubble interpret the same row independently, which is
     * how one screen says "Not sent" while another says "Sent" about one message. So the state is
     * computed ONCE, from the same [SmsStatusPresentationMapper] the bubble uses, and denormalized onto
     * the conversation row — which is also what lets Home render a whole list in one query instead of a
     * per-row probe.
     *
     * @return the [com.autonomousone.messages.sms.SmsUiState] name when the newest message needs
     *   attention, or null when it does not. Null is the quiet case — an inbound message, a delivered
     *   message, a historical row with no app-owned evidence — and [SmsStatusPresentationMapper
     *   .conversationSummary] is the single place that decides which states are worth surfacing.
     */
    private fun lastMessageUiStateOf(newest: MessageEntity): String? {
        val isOutgoing = newest.type == Telephony.Sms.MESSAGE_TYPE_SENT
        val evidence = com.autonomousone.messages.sms.SendStateDerivation.evidenceFromPersisted(
            message = newest,
            isOutgoing = isOutgoing
        )
        val presentation = com.autonomousone.messages.sms.SmsStatusPresentationMapper.present(evidence)
        return if (
            com.autonomousone.messages.sms.SmsStatusPresentationMapper
                .conversationSummary(presentation, isOutgoing) != null
        ) {
            presentation.state.name
        } else {
            null
        }
    }

    private suspend fun pinRepositoryIds(): Set<Long> =
        com.autonomousone.messages.repository.PinRepository(appContext).getPinnedIds()
    private suspend fun archivedRepositoryIds(): Set<Long> =
        com.autonomousone.messages.repository.ArchiveRepository(appContext).getArchivedIds()

    // ── Provider readers (keyset) ──────────────────────────────────────────
    //
    // `beforeDate/beforeId` is the durable (date,id) watermark: strictly
    // OLDER rows, newest-first. A sentinel (MAX,MAX) reads from the top.
    // No OFFSET anywhere — a kill resumes from the persisted cursor.

    private suspend fun readSmsKeyset(beforeDate: Long, beforeId: Long, limit: Int): List<Sms> =
        smsRepository.querySmsRaw(
            selection = "(${Telephony.Sms.DATE} < ?) OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?)",
            selectionArgs = arrayOf(beforeDate.toString(), beforeDate.toString(), beforeId.toString()),
            sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            limit = limit
        )

    private suspend fun readMmsKeyset(beforeDate: Long, beforeId: Long, limit: Int): List<Sms> =
        smsRepository.queryMmsRaw(
            selection = "(${Telephony.Mms.DATE} < ?) OR (${Telephony.Mms.DATE} = ? AND ${Telephony.Mms._ID} < ?)",
            // Mms.DATE is SECONDS; watermark millis division is exact.
            selectionArgs = arrayOf(
                (beforeDate / 1000L).toString(),
                (beforeDate / 1000L).toString(),
                beforeId.toString()
            ),
            sortOrder = "${Telephony.Mms.DATE} DESC, ${Telephony.Mms._ID} DESC",
            limit = limit
        )
}
