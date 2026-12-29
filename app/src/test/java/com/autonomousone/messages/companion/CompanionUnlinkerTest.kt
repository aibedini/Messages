package com.autonomousone.messages.companion

import com.autonomousone.messages.companion.crypto.KeyStoreRows
import com.autonomousone.messages.companion.crypto.CompanionKeys
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.crypto.SoftwareCompanionKeys
import com.autonomousone.messages.companion.net.CompanionApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.autonomousone.messages.companion.ui.PhoneDrafts

class CompanionUnlinkerTest {
    private var reply = Reply(body = """{"ok":true}""")
    private val server = FakeHttpsServer { reply }
    private val rows = MemoryRows()
    private val state = CompanionState(rows)
    private val keyRows = object : KeyStoreRows {
        var rows: Map<String, String>? = null
        override fun load() = rows
        override fun save(rows: Map<String, String>) { this.rows = rows }
        override fun clear() { rows = null }
    }
    private val keys = SoftwareCompanionKeys(keyRows)
    private var mirrorWipes = 0
    private var mirrorRows = 3
    private var dieAfter: String? = null
    private val unlinker = unlinker(state, keys)

    /** A new one over the same storage stands for the next process. */
    private fun unlinker(state: CompanionState, keys: CompanionKeys) = CompanionUnlinker(
        state, keys, CompanionBarrier(state),
        {
            die("server")
            mirrorWipes++
            mirrorRows = 0
            die("mirror")
        },
    ) { origin, token -> CompanionApi(origin, token, server.client) }

    private fun die(step: String) {
        if (dieAfter == step) throw Died()
    }

    private class Died : Error()

    @After fun close() = server.close()

    private fun link() {
        keys.createIdentity()
        state.link(record())
    }

    private fun record() = LinkRecord(
        server.origin, "device-token", "{}", setOf("READ_MESSAGES"),
        PinnedPrimary(keys.deviceId, "root", server.origin, 1, "hash", keys.encryptionPublicB64),
    )

    @Test
    fun unlinkTellsTheServerThenWipesEverything() = runBlocking {
        link()
        val oldId = keys.deviceId
        unlinker.unlink(null)

        val request = server.requests.single()
        assertEquals("DELETE /api/v1/linked-session", "${request.method} ${request.path}")
        assertEquals("Device device-token", request.headers["authorization"])
        assertEquals(1, mirrorWipes)
        assertNull(keyRows.rows)
        assertFalse(state.isCompanion)
        assertNull(rows.rows)
        assertThrows("no new identity outside pairing", IllegalStateException::class.java) { keys.deviceId }
        assertNull(keyRows.rows)
        keys.createIdentity()
        assertNotEquals(oldId, keys.deviceId)
    }

    @Test
    fun aServerThatFailsDoesNotKeepTheTabletLinked() = runBlocking {
        link()
        reply = Reply(status = 502, body = "<html>bad gateway</html>")
        unlinker.unlink(null)
        assertFalse(state.isCompanion)
        assertEquals(1, mirrorWipes)
    }

    @Test
    fun aRevokedLinkIsWipedWithoutCallingTheServer() = runBlocking {
        link()
        unlinker.unlink(keys.deviceId, notifyServer = false)
        assertEquals(0, server.requests.size)
        assertFalse(state.isCompanion)
    }

    @Test
    fun unsentTextToThePhonesContactsEndsWithTheLink() = runBlocking {
        link()
        PhoneDrafts.set("c", "not sent")
        unlinker.unlink(null)
        assertEquals("", PhoneDrafts.get("c"))
    }

    @Test
    fun unlinkWithoutALinkTouchesNothing() = runBlocking {
        unlinker.unlink(null)
        assertEquals(0, mirrorWipes)
        assertEquals(0, server.requests.size)
    }

    @Test
    fun aLateRevocationOfAnOlderLinkLeavesTheNewOne() = runBlocking {
        link()
        unlinker.unlink("tablet-of-an-earlier-link", notifyServer = false)
        assertEquals(LinkStatus.LINKED, state.status.value)
        assertEquals(0, mirrorWipes)
        assertEquals(3, mirrorRows)
    }

    @Test
    fun aDeathAfterAnyStepIsFinishedByTheNextProcess() = runBlocking {
        for (step in listOf("marker", "server", "mirror", "keys")) {
            dieAfter = null
            state.clear()
            link()
            mirrorRows = 3
            val wiping = object : CompanionKeys by keys {
                override fun wipe() {
                    keys.wipe()
                    die("keys")
                }
            }
            dieAfter = step
            if (step == "marker") state.markUnlinking()
            else assertThrows(Died::class.java) { runBlocking { unlinker(state, wiping).unlink(null) } }

            dieAfter = null
            val restarted = CompanionState(rows)
            assertEquals(step, LinkStatus.UNLINKING, restarted.status.value)
            assertTrue(restarted.isCompanion)
            assertFalse(restarted.isLinked)
            assertThrows(IllegalStateException::class.java) { restarted.link(record()) }
            unlinker(restarted, keys).resume()

            assertEquals(step, LinkStatus.NONE, restarted.status.value)
            assertEquals(step, 0, mirrorRows)
            assertNull(step, keyRows.rows)
            assertNull(step, rows.rows)
        }
    }

    @Test
    fun theMarkerIsSavedBeforeTheServerIsCalled() = runBlocking {
        link()
        var seen: LinkStatus? = null
        CompanionUnlinker(state, keys, CompanionBarrier(state), {}) { origin, token ->
            seen = CompanionState(rows).status.value
            CompanionApi(origin, token, server.client)
        }.unlink(null)
        assertEquals(LinkStatus.UNLINKING, seen)
    }

    @Test
    fun resumeLeavesALinkedTabletAlone() = runBlocking {
        link()
        unlinker.resume()
        assertEquals(LinkStatus.LINKED, state.status.value)
    }
}
