package com.autonomousone.messages.companion

import com.autonomousone.messages.companion.crypto.KeyStoreRows
import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.companion.crypto.SoftwareCompanionKeys
import com.autonomousone.messages.companion.net.CompanionApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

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
    private val unlinker = CompanionUnlinker(state, keys, { mirrorWipes++ }) { origin, token ->
        CompanionApi(origin, token, server.client)
    }

    @After fun close() = server.close()

    private fun link() {
        state.link(
            LinkRecord(server.origin, "device-token", "{}", setOf("READ_MESSAGES"),
                PinnedPrimary(keys.deviceId, "root", server.origin, 1, "hash", keys.encryptionPublicB64)),
        )
    }

    @Test
    fun unlinkTellsTheServerThenWipesEverything() = runBlocking {
        link()
        val oldId = keys.deviceId
        unlinker.unlink()

        val request = server.requests.single()
        assertEquals("DELETE /api/v1/linked-session", "${request.method} ${request.path}")
        assertEquals("Device device-token", request.headers["authorization"])
        assertEquals(1, mirrorWipes)
        assertNull(keyRows.rows)
        assertFalse(state.isCompanion)
        assertNull(rows.rows)
        assertNotEquals(oldId, keys.deviceId)
    }

    @Test
    fun aServerThatFailsDoesNotKeepTheTabletLinked() = runBlocking {
        link()
        reply = Reply(status = 502, body = "<html>bad gateway</html>")
        unlinker.unlink()
        assertFalse(state.isCompanion)
        assertEquals(1, mirrorWipes)
    }

    @Test
    fun aRevokedLinkIsWipedWithoutCallingTheServer() = runBlocking {
        link()
        unlinker.unlink(notifyServer = false)
        assertEquals(0, server.requests.size)
        assertFalse(state.isCompanion)
    }

    @Test
    fun unlinkWithoutALinkTouchesNothing() = runBlocking {
        unlinker.unlink()
        assertEquals(0, mirrorWipes)
        assertEquals(0, server.requests.size)
    }
}
