package com.autonomousone.messages.classification

import android.content.Context
import com.autonomousone.messages.messaging.SpamHeuristics
import com.autonomousone.messages.repository.ClassificationRepository
import com.autonomousone.messages.utils.DiagnosticLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * MSG-GA-002 — one-time reclassification after the local spam heuristic changes.
 *
 * WHY THIS EXISTS
 * ---------------
 * The classification tables (`message_classification`, `conversation_classification`) are DERIVED
 * data: every row was produced by whatever heuristic version was installed when that message was
 * classified. When [SpamHeuristics.ALGORITHM_VERSION] moves forward, a conversation the old
 * heuristic filed as PROMOTION (or UNKNOWN) may now be SPAM — and Home filters on the
 * `conversation_classification` projection, so without a rescan the new algorithm would only apply
 * to newly arriving messages and an upgraded user's existing Filimo/Tapsi campaigns would stay in
 * the Inbox.
 *
 * WHAT IT DOES, ONCE PER ALGORITHM VERSION
 * ----------------------------------------
 *  1. drops both classification tables ([ClassificationRepository.clearClassificationsForRescan]);
 *  2. schedules the checkpointed backfill from the newest row
 *     ([ClassificationBackfillWorker.reindex]).
 *
 * WHAT IT NEVER TOUCHES
 * ---------------------
 * Provider messages (`messages`), `conversation_preferences` (manual spam flags, category
 * overrides, mutes, bookmarks), the blocklist, AI grants/sessions, outbox rows and trash state.
 * Spam is a derived, reversible visibility state, never user data. See
 * [ClassificationRepository.clearClassificationsForRescan] for the same contract on the writer.
 *
 * FAILURE HANDLING
 * ----------------
 * The stored version is written ONLY after both steps succeed, so a failed clear or enqueue is
 * retried on the next app start; clearing and re-indexing are idempotent. A version read failure is
 * treated as "never scanned" (the safe direction). Every step is fail-safe: a classification
 * refresh must never stop the app from starting or delay [android.app.Application.onCreate].
 *
 * The orchestration is a pure class over injected lambdas so it unit-tests on the JVM; the Android
 * wiring ([create]/[startOnAppStart]) is a thin adapter that runs everything on [Dispatchers.IO].
 */
class SpamHeuristicRescan(
    private val readStoredVersion: () -> Int?,
    private val writeStoredVersion: (Int) -> Unit,
    private val clearClassifications: suspend () -> Boolean,
    private val enqueueReindex: () -> Unit,
    private val currentVersion: Int = SpamHeuristics.ALGORITHM_VERSION,
    private val onEvent: (String) -> Unit = {},
) {

    enum class Outcome {
        /** Stored version is already current (or newer, e.g. after an app downgrade): nothing to do. */
        UP_TO_DATE,

        /** Classifications were cleared and the reindex sweep was scheduled. */
        RESCANNED,

        /** Clearing failed. Version not written, so the next app start retries. */
        CLEAR_FAILED,

        /** Tables were cleared but scheduling failed. Version not written, so the next start retries. */
        REINDEX_FAILED,
    }

    /** Runs the one-time upgrade check. Safe to call on every app start; never throws. */
    suspend fun run(): Outcome {
        val stored = runCatching(readStoredVersion).getOrNull()
        // A stored version at or above the current one means this install has already been scanned
        // under this (or a newer, downgraded-from) algorithm. Only a strictly older/missing version
        // needs the one-time rescan.
        if (stored != null && stored >= currentVersion) return Outcome.UP_TO_DATE

        val cleared = try {
            clearClassifications()
        } catch (e: CancellationException) {
            throw e
        } catch (error: Throwable) {
            false
        }
        if (!cleared) {
            onEvent("spam-rescan clear-failed version=$currentVersion")
            return Outcome.CLEAR_FAILED
        }

        val scheduled = try {
            enqueueReindex()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (error: Throwable) {
            false
        }
        if (!scheduled) {
            onEvent("spam-rescan reindex-failed version=$currentVersion")
            return Outcome.REINDEX_FAILED
        }

        // Written last on purpose: if the process dies between the clear and here, the next start
        // repeats the (idempotent) rescan instead of skipping it forever. A write failure still
        // reports RESCANNED because the work itself succeeded; the next start simply repeats it.
        runCatching { writeStoredVersion(currentVersion) }
            .onFailure { onEvent("spam-rescan version-write-failed version=$currentVersion") }
        onEvent("spam-rescan done from=${stored ?: "none"} to=$currentVersion")
        return Outcome.RESCANNED
    }

    companion object {
        /** Dedicated preferences file, separate from spam rules/learning so a reset cannot lose them. */
        const val PREFS = "spam_heuristic"

        /** Stored algorithm version; absent on installs that predate the versioning. */
        const val KEY_VERSION = "algorithm_version"

        /** The version this install has been classified under, or null when never recorded. */
        fun storedVersion(context: Context): Int? {
            val prefs = context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return if (prefs.contains(KEY_VERSION)) prefs.getInt(KEY_VERSION, 0) else null
        }

        fun storeVersion(context: Context, version: Int) {
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_VERSION, version)
                .commit()
        }

        /** Build the production wiring. Does no I/O itself. */
        fun create(context: Context): SpamHeuristicRescan {
            val appContext = context.applicationContext
            return SpamHeuristicRescan(
                readStoredVersion = { storedVersion(appContext) },
                writeStoredVersion = { version -> storeVersion(appContext, version) },
                clearClassifications = {
                    ClassificationRepository(appContext).clearClassificationsForRescan()
                },
                enqueueReindex = { ClassificationBackfillWorker.reindex(appContext) },
                onEvent = { event -> DiagnosticLog.event("SPAM_RESCAN", event) },
            )
        }

        /**
         * Startup entry point (called from `MessagesApp.onCreate`).
         *
         * Never blocks the caller: the version read, the table clear and the WorkManager enqueue all
         * happen in a coroutine on [Dispatchers.IO]. Any failure is swallowed and reported as a
         * body-free diagnostic event, because a classification refresh must never stop the app from
         * starting. Idempotent: a second call after the version is stored is a cheap no-op.
         */
        fun startOnAppStart(context: Context, scope: CoroutineScope) {
            val appContext = context.applicationContext
            scope.launch(Dispatchers.IO) {
                try {
                    create(appContext).run()
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Throwable) {
                    DiagnosticLog.event("SPAM_RESCAN", "spam-rescan-failed")
                }
            }
        }
    }
}
