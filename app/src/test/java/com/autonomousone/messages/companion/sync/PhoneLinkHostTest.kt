package com.autonomousone.messages.companion.sync

import com.autonomousone.messages.companion.LinkStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneLinkHostTest {
    private val status = MutableStateFlow(LinkStatus.LINKED)
    private val log = mutableListOf<String>()
    private var shows = true
    private var link: suspend () -> Unit = { awaitCancellation() }
    private var whileShowing: () -> Unit = {}

    private fun TestScope.host() = PhoneLinkHost(
        status,
        CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        show = {
            log += "show"
            whileShowing()
            shows
        },
        stopSelf = { log += "stop $it" },
        runLink = {
            log += "run"
            try {
                link()
            } finally {
                log += "end"
            }
        },
    )

    @Test
    fun aStartWithoutALinkShowsItselfBeforeItStops() = runTest {
        status.value = LinkStatus.NONE
        assertFalse(host().onStart(3))
        assertEquals(listOf("show", "stop 3"), log)
    }

    @Test
    fun aStartThatCannotShowItselfEnds() = runTest {
        shows = false
        assertFalse(host().onStart(1))
        assertEquals(listOf("show", "stop 1"), log)
    }

    @Test
    fun theEndOfTheLinkStopsWithTheLatestStart() = runTest {
        val host = host()
        assertTrue(host.onStart(1))
        assertTrue(host.onStart(2))
        assertEquals(listOf("show", "run", "show"), log)
        status.value = LinkStatus.UNLINKING
        assertEquals(listOf("show", "run", "show", "end", "stop 2"), log)
    }

    @Test
    fun aLinkThatEndsWhileAStartIsBeingShownDoesNotStopThatStartEarly() = runTest {
        val host = host()
        host.onStart(1)
        whileShowing = {
            status.value = LinkStatus.UNLINKING
            log += "shown"
        }
        host.onStart(2)
        assertEquals(listOf("show", "run", "show", "end", "stop 1", "shown", "stop 2"), log)
    }

    @Test
    fun aNewLinkInTheSameServiceRunsAgain() = runTest {
        host().onStart(1)
        status.value = LinkStatus.NONE
        // The stop was refused, as it is while a newer start waits to be delivered.
        status.value = LinkStatus.LINKED
        assertEquals(listOf("show", "run", "end", "stop 1", "run"), log)
    }

    @Test
    fun aLinkThatEndsByItselfStopsTheService() = runTest {
        link = { }
        host().onStart(4)
        assertEquals(listOf("show", "run", "end", "stop 4"), log)
    }

    /** A stop from outside can beat the start to `startForeground`, which crashes the app. */
    @Test
    fun nothingStopsTheServiceFromOutside() {
        val sources = File("src/main/java/com/autonomousone/messages").walk().filter { it.extension == "kt" }
        assertTrue(sources.none { "stopService(" in it.readText() && "PhoneLinkService" in it.readText() })
    }
}
