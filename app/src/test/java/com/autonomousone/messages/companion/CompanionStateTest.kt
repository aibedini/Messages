package com.autonomousone.messages.companion

import com.autonomousone.messages.companion.crypto.PinnedPrimary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionStateTest {
    private val rows = MemoryRows()
    private val record = LinkRecord(
        serverOrigin = "https://gmweb.example", token = "secret-token", certificate = "{}",
        capabilities = setOf("READ_MESSAGES", "SEND_MESSAGES"),
        pinned = PinnedPrimary("tablet-1", "root", "https://gmweb.example", 4, "hash", "enc"),
    )

    @Test
    fun anUnlinkedStateExposesNothing() {
        val state = CompanionState(rows)
        assertEquals(LinkStatus.NONE, state.status.value)
        assertFalse(state.isCompanion)
        assertNull(state.token())
        assertNull(state.pinned)
        assertNull(state.serverOrigin)
        assertNull(state.deviceId)
        assertTrue(state.capabilities.isEmpty())
    }

    @Test
    fun aLinkSurvivesANewProcessAndClearRemovesIt() {
        CompanionState(rows).link(record)

        val restarted = CompanionState(rows)
        assertTrue(restarted.isCompanion)
        assertEquals("secret-token", restarted.token())
        assertEquals(record.pinned, restarted.pinned)
        assertEquals("https://gmweb.example", restarted.serverOrigin)
        assertEquals("tablet-1", restarted.deviceId)
        assertEquals(record.capabilities, restarted.capabilities)
        assertEquals("{}", restarted.certificate)

        restarted.clear()
        assertEquals(LinkStatus.NONE, restarted.status.value)
        assertNull(restarted.token())
        assertNull(rows.rows)
    }

    @Test
    fun aFailedWriteLeavesTheTabletUnlinked() {
        val state = CompanionState(rows)
        rows.failSave = true
        assertThrows(IllegalStateException::class.java) { state.link(record) }
        assertFalse(state.isCompanion)
        assertNull(state.token())
        assertNull(rows.rows)
    }

    @Test
    fun unreadableStorageStaysLinkedWithoutAToken() {
        val state = CompanionState(object : LinkRows by rows {
            override fun present() = true
            override fun load(): Map<String, String> = error("Keystore is gone")
        })
        assertTrue(state.isCompanion)
        assertNull(state.token())
        assertNull(state.pinned)
    }

    @Test
    fun everyStatusChangeIsReported() {
        val seen = mutableListOf<LinkStatus>()
        val state = CompanionState(rows) { seen += it }
        state.link(record)
        state.clear()
        assertEquals(listOf(LinkStatus.NONE, LinkStatus.LINKED, LinkStatus.NONE), seen)
    }
}
