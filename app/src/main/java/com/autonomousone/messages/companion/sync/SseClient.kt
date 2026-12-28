package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.net.ApiResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.random.Random

/** 1 s doubling to 5 min, each wait drawn from the upper half so tablets do not return together. */
class SseBackoff(private val random: () -> Double = Random::nextDouble) {
    private var attempt = 0

    fun next(): Long {
        val ceiling = minOf(FIRST_MS shl minOf(attempt, MAX_SHIFT), MAX_MS)
        attempt++
        val floor = maxOf(FIRST_MS, ceiling / 2)
        return floor + ((ceiling - floor) * random()).toLong()
    }

    fun reset() {
        attempt = 0
    }

    companion object {
        const val MAX_MS = 300_000L
        private const val FIRST_MS = 1_000L
        private const val MAX_SHIFT = 20
    }
}

/**
 * Keeps one event stream open: [open] starts a new connection each time.
 *
 * @param networkChanges one value when the default network changes; the connection is made again at
 * once.
 */
class SseClient(
    private val open: () -> Flow<ApiResult<JSONObject>>,
    private val networkChanges: Flow<Unit>,
    private val backoff: SseBackoff = SseBackoff(),
    private val elapsed: () -> Long,
) {
    private class Ended(var revoked: Boolean = false, var connectedAt: Long? = null, var retryAfterMs: Long? = null)

    /**
     * Returns when the server says the link is revoked; otherwise runs until cancelled.
     *
     * @param onNews the server may have something new: on each connection, for what was missed, and
     * on each `sync.available`. It must not block, so that frames keep being read.
     */
    suspend fun run(onNews: () -> Unit) = coroutineScope {
        val changes = Channel<Unit>(Channel.CONFLATED)
        val watcher = launch { networkChanges.collect { changes.send(Unit) } }
        while (true) {
            // A change from before this attempt is covered by it.
            changes.tryReceive()
            val ended = Ended()
            val connection = launch { follow(ended, onNews) }
            val networkChanged = select {
                connection.onJoin { false }
                changes.onReceive { true }
            }
            if (networkChanged) {
                connection.cancelAndJoin()
                backoff.reset()
                continue
            }
            if (ended.revoked) break
            val since = ended.connectedAt
            if (since != null && elapsed() - since >= HEALTHY_MS) backoff.reset()
            val wait = maxOf(backoff.next(), minOf(ended.retryAfterMs ?: 0, SseBackoff.MAX_MS))
            if (withTimeoutOrNull(wait) { changes.receive() } != null) backoff.reset()
        }
        watcher.cancel()
    }

    private suspend fun follow(ended: Ended, onNews: () -> Unit) {
        try {
            open().collect { result ->
                when (result) {
                    is ApiResult.Ok -> {
                        val first = ended.connectedAt == null
                        if (first) ended.connectedAt = elapsed()
                        if (first || result.value.optString("type") == "sync.available") onNews()
                    }
                    ApiResult.Revoked -> ended.revoked = true
                    is ApiResult.Http -> ended.retryAfterMs = result.retryAfterMs
                    else -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A link that cannot be read or a socket that broke: wait and try again.
        }
    }

    companion object {
        /** A connection that lasted this long ends a run of failures. */
        const val HEALTHY_MS = 60_000L
    }
}
