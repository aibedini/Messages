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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /** A run that outlives whoever asked for it. */
    fun runInBackground(reason: String) {
        scope.launch { run(reason) }
    }

    /** Never throws but for cancellation: what failed is tried again by the next trigger. */
    suspend fun run(reason: String): Unit = withContext(dispatcher) {
        var passes = 0
        do {
            var more = false
            attempt {
                val outcome = sync(reason)
                if (outcome.newIncoming.isNotEmpty()) {
                    // Not confirmed unless announced, so a failure here loses nothing.
                    announce(outcome.newIncoming)
                    confirm(outcome.newIncoming.map { it.messageId })
                }
                more = outcome.moreToDo
            }
        } while (more && ++passes < MAX_PASSES)
        attempt(reconcile)
        attempt(flush)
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
            ).also { instance = it }
        }
    }
}
