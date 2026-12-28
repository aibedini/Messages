package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.data.MirrorMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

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
}
