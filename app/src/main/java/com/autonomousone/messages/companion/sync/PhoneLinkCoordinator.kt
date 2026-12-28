package com.autonomousone.messages.companion.sync

import android.content.Context
import androidx.work.ExistingWorkPolicy
import com.autonomousone.messages.companion.data.MirrorMessage
import com.autonomousone.messages.companion.notify.PhoneMessageNotifier
import com.autonomousone.messages.companion.send.OutboxWorker
import com.autonomousone.messages.companion.send.PhoneLineSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * The one thing every trigger runs (service, worker, app resume, the phone screens): sync, announce
 * what arrived and confirm it, again while there is more, then push the outbox.
 *
 * Concurrent runs are safe: the sync engine runs one pass at a time, and announcing remembers what
 * it has announced.
 */
class PhoneLinkCoordinator(
    private val sync: suspend (reason: String) -> SyncOutcome,
    private val confirm: suspend (messageIds: List<String>) -> Unit,
    private val announce: suspend (List<MirrorMessage>) -> Unit,
    /** Cancels and updates notifications for what has been read or deleted since. */
    private val reconcile: suspend () -> Unit,
    private val flush: suspend () -> Unit,
    /** What the server last asked to be waited, if anything. */
    private val retryAfterMs: () -> Long? = { null },
    private val random: () -> Double = Random::nextDouble,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** A run that outlives whoever asked for it. */
    fun runInBackground(reason: String) {
        scope.launch { run(reason) }
    }

    /**
     * Runs on each piece of [news], and again after a wait while a run does not catch up, as a
     * stream that stays open says nothing more about what was missed: 5 s doubling to 5 min, or what
     * the server asked for. News and success start the waits over. Every wait belongs to the caller,
     * so none is left once it is cancelled.
     */
    suspend fun keepUp(news: ReceiveChannel<Unit>): Nothing {
        var failures = 0
        var wait: Long? = null
        while (true) {
            val pause = wait
            // Null when the wait ran out.
            val asked = if (pause == null) news.receive() else withTimeoutOrNull(pause) { news.receive() }
            if (asked != null) failures = 0
            if (run("sse")) {
                failures = 0
                wait = null
            } else {
                val base = minOf(RETRY_FIRST_MS shl minOf(failures++, RETRY_SHIFT), RETRY_MAX_MS)
                // Up to a tenth early, so that tablets do not return together.
                wait = maxOf(base - (base / 10 * random()).toLong(), retryAfterMs() ?: 0)
            }
        }
    }

    /**
     * Never throws but for cancellation: what failed is tried again later.
     *
     * @return whether everything the server had is applied and announced.
     */
    suspend fun run(reason: String): Boolean = withContext(dispatcher) {
        var passes = 0
        var caughtUp = false
        do {
            var more = false
            caughtUp = false
            attempt {
                val outcome = sync(reason)
                if (outcome.newIncoming.isNotEmpty()) {
                    // Not confirmed unless announced, so a failure here loses nothing.
                    announce(outcome.newIncoming)
                    confirm(outcome.newIncoming.map { it.messageId })
                }
                more = outcome.moreToDo
                caughtUp = outcome.caughtUp
            }
        } while (more && ++passes < MAX_PASSES)
        attempt(reconcile)
        attempt(flush)
        caughtUp
    }

    private suspend fun attempt(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The sync state carries what the screens show.
        }
    }

    companion object {
        const val MAX_PASSES = 100
        private const val RETRY_FIRST_MS = 5_000L
        private const val RETRY_MAX_MS = 300_000L
        private const val RETRY_SHIFT = 10

        @Volatile private var instance: PhoneLinkCoordinator? = null

        fun get(context: Context): PhoneLinkCoordinator = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: PhoneLinkCoordinator(
                sync = { PhoneMirrorSync.get(app).sync(it) },
                confirm = { PhoneMirrorSync.get(app).confirmNotified(it) },
                announce = { PhoneMessageNotifier.announcer(app).announce(it) },
                reconcile = { PhoneMessageNotifier.announcer(app).reconcile() },
                flush = {
                    if (!PhoneLineSender.get(app).flush()) OutboxWorker.enqueue(app, ExistingWorkPolicy.KEEP)
                },
                retryAfterMs = { PhoneMirrorSync.get(app).state.value.retryAfterMs },
            ).also { instance = it }
        }
    }
}
