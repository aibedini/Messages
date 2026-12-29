package com.autonomousone.messages.companion

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/** The link a write was meant for has ended or is ending. */
class LinkEndedException : Exception("The link has ended")

/**
 * The one lock between everything that writes the mirror and the unlink that wipes it. Every writer
 * goes through [commit]; long work runs in [cancellable] so that unlinking does not wait for it.
 */
class CompanionBarrier(private val state: CompanionState) {
    private val mutex = Mutex()
    private val running: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /**
     * Runs [write] only if the tablet is still linked as [deviceId], and keeps the wipe out until it
     * returns. Not reentrant.
     *
     * @throws LinkEndedException without running [write] otherwise.
     */
    suspend fun <T> commit(deviceId: String, write: suspend () -> T): T = mutex.withLock {
        if (!state.isLinkedAs(deviceId)) throw LinkEndedException()
        write()
    }

    /** Null when the tablet is not linked, or an unlink cancelled [work]. */
    suspend fun <T : Any> cancellable(work: suspend () -> T): T? = coroutineScope {
        val job = async(start = CoroutineStart.LAZY) { work() }
        running += job
        // On completion, not when this caller stops waiting: a cancelled caller leaves while the
        // work may still be ending, and the wipe has to see it until it has.
        job.invokeOnCompletion { running -= job }
        try {
            // Registered before the check: an unlink either sees the job or is seen here.
            if (!state.isLinked) job.cancel()
            job.await()
        } catch (e: CancellationException) {
            ensureActive()
            null
        }
    }

    fun cancelRunning() = running.forEach { it.cancel() }

    /**
     * For the wipe: cancels [cancellable] work and waits for it to end, then for the commit in
     * progress, and holds the lock. Never call it from inside [cancellable].
     */
    suspend fun <T> exclusive(block: suspend () -> T): T {
        val cancelled = running.toList()
        cancelled.forEach { it.cancel() }
        cancelled.joinAll()
        return mutex.withLock { block() }
    }

    companion object {
        @Volatile private var instance: CompanionBarrier? = null

        fun get(context: Context): CompanionBarrier = instance ?: synchronized(this) {
            instance ?: CompanionBarrier(CompanionState.get(context)).also { instance = it }
        }
    }
}
