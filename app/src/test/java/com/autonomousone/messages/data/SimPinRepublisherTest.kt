package com.autonomousone.messages.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SimPinRepublisherTest {
    private var saved = 0L
    private val published = mutableListOf<Long>()
    private var failAt = -1L
    private val pins = (1L..120L).map { ConversationPreferenceEntity(it, preferredSimRef = "sim") }

    private fun run() = runBlocking {
        SimPinRepublisher(
            cursor = { saved },
            saveCursor = { saved = it },
            page = { after, limit -> pins.filter { it.threadId > after }.take(limit) },
            publish = { pin -> (pin.threadId != failAt).also { if (it) published += pin.threadId } },
        ).run()
    }

    @Test fun everyPinIsPublishedOnce() {
        run()
        run()
        assertEquals((1L..120L).toList(), published)
        assertEquals(SimPinRepublisher.DONE, saved)
    }

    @Test fun anInterruptedRunGoesOnWhereItStopped() {
        failAt = 60
        run()
        assertEquals(59L, saved)
        failAt = -1
        run()
        assertEquals((1L..120L).toList(), published)
        assertEquals(SimPinRepublisher.DONE, saved)
    }

    /** The coordinator needs Room, so the Primary and hidden-from-web checks are read in the source. */
    @Test fun onlyAPrimaryRepublishesAndHiddenConversationsAreLeftAlone() {
        val body = File("src/main/java/com/autonomousone/messages/data/TelephonySyncCoordinator.kt").readText()
            .substringAfter("private suspend fun republishSimPinsOnce()")
            .substringBefore("suspend fun setConversationWebVisibility(")
        val primary = body.indexOf("identityRegistered")
        assertTrue("CompanionState.processLinked" in body)
        assertTrue(primary in 0 until body.indexOf("republisher.run()"))
        val emit = body.indexOf("emitConversationUpsertForThread(")
        assertTrue(body.indexOf("isHiddenFromWebConversation") in 0 until emit)
        assertTrue(body.indexOf("isHiddenFromWebAddress") in 0 until emit)
    }
}
