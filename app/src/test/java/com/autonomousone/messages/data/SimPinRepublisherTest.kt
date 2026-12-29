package com.autonomousone.messages.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SimPinRepublisherTest {
    private var saved = 0L
    private var owed = mapOf<Long, Int>()
    private val published = mutableListOf<Long>()
    private val failing = mutableSetOf<Long>()
    private var tries = 0
    private var allowed = true
    private var stopAfter = Long.MAX_VALUE
    private val pins = (1L..120L).toList()

    private fun run() = runBlocking {
        SimPinRepublisher(
            cursor = { saved },
            saveCursor = { saved = it },
            owed = { owed },
            saveOwed = { owed = it.toMap() },
            page = { after, limit -> pins.filter { it > after }.take(limit) },
            publish = { id ->
                tries++
                if (id == stopAfter) allowed = false
                check(id != 7L || id !in failing)
                (id !in failing).also { if (it) published += id }
            },
            canRun = { allowed },
        ).run()
    }

    @Test fun everyPinIsPublishedOnce() {
        run()
        run()
        assertEquals(pins, published)
        assertEquals(SimPinRepublisher.DONE, saved)
    }

    @Test fun anInterruptedRunGoesOnWhereItStopped() {
        stopAfter = 59
        run()
        assertEquals(59L, saved)
        stopAfter = Long.MAX_VALUE
        allowed = true
        run()
        assertEquals(pins, published)
    }

    @Test fun aPinThatFailsDoesNotHoldUpTheOthersAndIsTriedLater() {
        failing += listOf(7L, 60L) // 7 throws, 60 answers no
        run()
        assertEquals(118, published.size)
        assertEquals(SimPinRepublisher.DONE, saved)
        assertEquals(mapOf(7L to 1, 60L to 1), owed)
        failing -= 7L
        run()
        assertEquals(7L, published.last())
        assertEquals(mapOf(60L to 2), owed)
    }

    @Test fun aPinThatNeverSucceedsIsGivenUp() {
        failing += 60L
        repeat(10) { run() }
        assertEquals(pins.size - 1 + SimPinRepublisher.MAX_ATTEMPTS, tries)
        assertTrue(owed.isEmpty())
    }

    /** The coordinator needs Room, so the Primary and hidden-from-web checks are read in the source. */
    @Test fun onlyAPrimaryRepublishesAndHiddenConversationsAreLeftAlone() {
        val body = File("src/main/java/com/autonomousone/messages/data/TelephonySyncCoordinator.kt").readText()
            .substringAfter("private suspend fun republishSimPinsOnce()")
            .substringBefore("suspend fun setConversationWebVisibility(")
        val primary = body.indexOf("identityRegistered")
        assertTrue("CompanionState.processLinked" in body)
        assertTrue(primary in 0 until body.indexOf("republisher.run()"))
        assertTrue("read just before publishing", "conversationPreferenceDao().get(threadId)" in body)
        val emit = body.indexOf("emitConversationUpsertForThread(")
        assertTrue(body.indexOf("isHiddenFromWebConversation") in 0 until emit)
        assertTrue(body.indexOf("isHiddenFromWebAddress") in 0 until emit)
    }
}
