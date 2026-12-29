package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.data.MirrorMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhoneLinkCoordinatorTest {
    private val log = mutableListOf<String>()
    private var outcomes = ArrayDeque<SyncOutcome>()
    private var announceFails = false

    private val coordinator = PhoneLinkCoordinator(
        sync = { reason ->
            log += "sync:$reason"
            outcomes.removeFirstOrNull() ?: SyncOutcome(emptyList(), true)
        },
        confirm = { log += "confirm:${it.joinToString()}" },
        announce = { messages ->
            check(!announceFails)
            log += "announce:${messages.joinToString { it.messageId }}"
        },
        reconcile = { log += "reconcile" },
        flush = { log += "flush" },
        dispatcher = Dispatchers.Unconfined,
    )

    private fun arrival(id: String, more: Boolean = false) =
        SyncOutcome(listOf(MirrorMessage(id, "c1")), !more, more)

    @Test
    fun eachPassIsAnnouncedThenConfirmedUntilNothingIsLeft() = runBlocking {
        outcomes.addAll(listOf(arrival("a", more = true), arrival("b")))
        coordinator.run("sse")
        assertEquals(
            listOf("sync:sse", "announce:a", "confirm:a", "sync:sse", "announce:b", "confirm:b", "reconcile", "flush"),
            log,
        )
    }

    @Test
    fun whatCouldNotBeAnnouncedIsNotConfirmedAndTheOutboxStillGoes() = runBlocking {
        outcomes.add(arrival("a", more = true))
        announceFails = true
        coordinator.run("worker")
        assertEquals(listOf("sync:worker", "reconcile", "flush"), log)
    }

    @Test
    fun aPassThatAlwaysWantsMoreEnds() = runBlocking {
        repeat(500) { outcomes.add(SyncOutcome(emptyList(), false, true)) }
        coordinator.run("boot")
        assertEquals(PhoneLinkCoordinator.MAX_PASSES, log.count { it == "sync:boot" })
    }

    /** A coordinator on virtual time that records when each pass began. */
    private fun kotlinx.coroutines.test.TestScope.timed(
        answers: ArrayDeque<Boolean>,
        at: MutableList<Long>,
        retryAfter: () -> Long? = { null },
    ) = PhoneLinkCoordinator(
        sync = {
            at += testScheduler.currentTime
            SyncOutcome(emptyList(), answers.removeFirstOrNull() ?: true)
        },
        confirm = {},
        announce = {},
        reconcile = {},
        flush = {},
        retryAfterMs = retryAfter,
        random = { 0.0 },
        dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler),
    )

    @Test
    fun anInterruptedFirstSyncIsRunAgainWithoutNewsUntilItSucceeds() = kotlinx.coroutines.test.runTest {
        val at = mutableListOf<Long>()
        val news = Channel<Unit>(Channel.CONFLATED)
        val job = launch { timed(ArrayDeque(List(9) { false }), at).keepUp(news) }
        news.send(Unit) // the stream opened; nothing else is heard from it
        testScheduler.advanceUntilIdle()
        assertEquals(
            listOf(5_000L, 10_000, 20_000, 40_000, 80_000, 160_000, 300_000, 300_000, 300_000),
            at.zipWithNext { a, b -> b - a },
        )
        testScheduler.advanceTimeBy(3_600_000)
        testScheduler.runCurrent()
        assertEquals("no timer once it has caught up", 10, at.size)
        job.cancel()
    }

    @Test
    fun newsRunsAtOnceAndStartsTheWaitsOver() = kotlinx.coroutines.test.runTest {
        val at = mutableListOf<Long>()
        val news = Channel<Unit>(Channel.CONFLATED)
        val job = launch { timed(ArrayDeque(List(4) { false }), at).keepUp(news) }
        news.send(Unit)
        testScheduler.advanceTimeBy(6_000) // passes at 0 and 5 000, the next would be at 15 000
        news.send(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(0L, 5_000, 6_000, 11_000, 21_000), at)
        job.cancel()
    }

    @Test
    fun theServersWaitIsHonouredAndNothingRunsAfterCancellation() = kotlinx.coroutines.test.runTest {
        val at = mutableListOf<Long>()
        val news = Channel<Unit>(Channel.CONFLATED)
        val job = launch { timed(ArrayDeque(listOf(false, false, false)), at, { 60_000 }).keepUp(news) }
        news.send(Unit)
        testScheduler.advanceTimeBy(61_000)
        assertEquals(listOf(0L, 60_000), at)
        job.cancel()
        testScheduler.advanceUntilIdle()
        assertEquals(2, at.size)
    }
}
