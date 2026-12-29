package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.net.ApiResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SseClientTest {

    @Test
    fun theWaitDoublesFromASecondToFiveMinutesWithJitter() {
        val shortest = SseBackoff { 0.0 }
        assertEquals(
            listOf(1_000L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 64_000L, 128_000L, 150_000L, 150_000L),
            List(11) { shortest.next() },
        )
        val longest = SseBackoff { 0.999999 }
        val waits = List(12) { longest.next() }
        assertEquals(1_000L, waits.first())
        assertTrue(waits.all { it <= 300_000L })
        assertTrue(waits.last() > 299_000L)
        longest.reset()
        assertEquals(1_000L, longest.next())
    }

    private val frame = ApiResult.Ok(JSONObject().put("type", "heartbeat"))
    private val news = ApiResult.Ok(JSONObject().put("type", "sync.available"))
    private val opened = mutableListOf<Long>()
    private var signals = 0
    private val network = MutableSharedFlow<Unit>()

    private fun TestScope.client(connection: (Int) -> Flow<ApiResult<JSONObject>>) = SseClient(
        open = {
            opened += currentTime
            connection(opened.size)
        },
        networkChanges = network,
        backoff = SseBackoff { 0.0 },
        elapsed = { currentTime },
    )

    private fun failing() = flow<ApiResult<JSONObject>> { emit(ApiResult.Http(503, null, null)) }

    @Test
    fun aConnectionCatchesUpAndThenFollowsTheServersNews() = runTest {
        val client = client {
            flow {
                emit(frame)
                emit(frame)
                emit(news)
                awaitCancellation()
            }
        }
        val job = launch { client.run { signals++ } }
        runCurrent()
        assertEquals(2, signals)
        assertEquals(1, opened.size)
        job.cancel()
    }

    @Test
    fun failuresWaitLongerEachTimeAndARefusalThatIsNotOursIsAFailure() = runTest {
        val client = client { if (it == 1) flow { emit(ApiResult.Http(401, null, null)) } else failing() }
        val job = launch { client.run { signals++ } }
        advanceTimeBy(8_001)
        assertEquals(listOf(0L, 1_000L, 2_000L, 4_000L, 8_000L), opened)
        assertEquals(0, signals)
        job.cancel()
    }

    @Test
    fun aRetryAfterFromTheServerIsKept() = runTest {
        val client = client { flow { emit(ApiResult.Http(429, null, 30_000)) } }
        val job = launch { client.run { } }
        advanceTimeBy(30_001)
        assertEquals(listOf(0L, 30_000L), opened)
        job.cancel()
    }

    @Test
    fun aHealthyConnectionStartsTheWaitsOver() = runTest {
        val client = client { number ->
            if (number != 4) failing() else flow {
                emit(frame)
                kotlinx.coroutines.delay(SseClient.HEALTHY_MS)
            }
        }
        val job = launch { client.run { } }
        advanceTimeBy(4_000 + SseClient.HEALTHY_MS + 1_001)
        // 0, +1 s, +1 s, +2 s; the fourth stayed up, so the wait is a second again.
        assertEquals(listOf(0L, 1_000L, 2_000L, 4_000L, 4_000L + SseClient.HEALTHY_MS + 1_000L), opened)
        job.cancel()
    }

    @Test
    fun aNetworkChangeReconnectsAtOnce() = runTest {
        val client = client { number -> if (number < 6) failing() else flow { emit(frame); awaitCancellation() } }
        val job = launch { client.run { signals++ } }
        advanceTimeBy(8_500)
        assertEquals(5, opened.size)
        network.emit(Unit)
        runCurrent()
        assertEquals(6, opened.size)
        assertEquals(8_500L, opened.last())
        // While connected, the old socket is dropped for one on the new network.
        network.emit(Unit)
        runCurrent()
        assertEquals(7, opened.size)
        job.cancel()
    }

    @Test
    fun revocationEndsTheClient() = runTest {
        val client = client { flow { emit(frame); emit(ApiResult.Revoked) } }
        var ended = false
        launch {
            client.run { }
            ended = true
        }
        advanceUntilIdle()
        assertTrue(ended)
        assertEquals(1, opened.size)
    }

    @Test
    fun aConnectionThatCannotEvenBeOpenedIsAFailure() = runTest {
        val client = client { error("unreadable") }
        val job = launch { client.run { } }
        advanceTimeBy(1_001)
        assertEquals(2, opened.size)
        job.cancel()
    }
}
