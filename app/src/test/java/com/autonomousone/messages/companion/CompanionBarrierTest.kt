package com.autonomousone.messages.companion

import com.autonomousone.messages.companion.crypto.PinnedPrimary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionBarrierTest {
    private val state = CompanionState(MemoryRows()).apply {
        link(
            LinkRecord("https://gmweb.example", "t", "{}", emptySet(),
                PinnedPrimary("tablet-1", "r", "https://gmweb.example", 1, "h", "e")),
        )
    }
    private val barrier = CompanionBarrier(state)
    private val log = mutableListOf<String>()

    @Test fun aCommitRunsOnlyForTheCurrentLink() = runBlocking {
        barrier.commit("tablet-1") { log += "current" }
        val other = runCatching { barrier.commit("tablet-0") { log += "old link" } }
        assertTrue(other.exceptionOrNull() is LinkEndedException)
        state.markUnlinking()
        val after = runCatching { barrier.commit("tablet-1") { log += "unlinking" } }
        assertTrue(after.exceptionOrNull() is LinkEndedException)
        assertNull(barrier.cancellable { "drain" })
        assertEquals(listOf("current"), log)
    }

    @Test fun aCommitRacingWithUnlinkWritesNothingAfterTheWipe(): Unit = runBlocking { withTimeout(20_000) {
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async { barrier.commit("tablet-1") { inside.complete(Unit); release.await(); log += "page 1" } }
        inside.await()
        val second = async { runCatching { barrier.commit("tablet-1") { log += "page 2" } } }
        yield()
        state.markUnlinking()
        val unlink = async { barrier.exclusive { log += "wipe" } }
        yield()
        release.complete(Unit)
        first.await()
        unlink.await()
        assertTrue(second.await().isFailure)
        assertEquals(listOf("page 1", "wipe"), log)
    } }

    @Test fun theWipeWaitsForCancelledWorkToEnd(): Unit = runBlocking { withTimeout(20_000) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val drain = async {
            barrier.cancellable {
                withContext(NonCancellable) {
                    started.complete(Unit)
                    release.await()
                    log += "drain ended"
                }
            }
        }
        started.await()
        state.markUnlinking()
        val unlink = async { barrier.exclusive { log += "wipe" } }
        repeat(5) { yield() }
        release.complete(Unit)
        unlink.await()
        drain.await()
        assertEquals(listOf("drain ended", "wipe"), log)
    } }

    @Test fun theWipeWaitsForWorkWhoseCallerWasCancelled(): Unit = runBlocking { withTimeout(20_000) {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val caller = async {
            barrier.cancellable {
                withContext(NonCancellable) {
                    started.complete(Unit)
                    release.await()
                    log += "drain ended"
                }
            }
        }
        started.await()
        caller.cancel()
        repeat(5) { yield() }
        state.markUnlinking()
        val unlink = async { barrier.exclusive { log += "wipe" } }
        repeat(5) { yield() }
        release.complete(Unit)
        unlink.await()
        assertEquals(listOf("drain ended", "wipe"), log)
    } }
}
