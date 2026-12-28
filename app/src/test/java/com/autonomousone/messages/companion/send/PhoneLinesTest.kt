package com.autonomousone.messages.companion.send

import com.autonomousone.messages.companion.CompanionBarrier
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.LinkRecord
import com.autonomousone.messages.companion.MemoryRows
import com.autonomousone.messages.companion.crypto.CryptoFixtures
import com.autonomousone.messages.companion.net.ApiResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private const val NOW = 1_000_000_000_000L

class PhoneLinesTest {
    private val state = CompanionState(MemoryRows())
    private var clock = NOW
    private var device = CryptoFixtures.DEVICE
    private val revoked = mutableListOf<String>()

    private var telemetry: ApiResult<JSONObject> = ApiResult.Ok(telemetry(NOW - 1_000, sim("x", "a", true), sim("y", "b", false)))
    private var status: ApiResult<JSONObject> = ApiResult.Ok(status("ONLINE", "FRESH"))

    private val lines = PhoneLines(
        CompanionBarrier(state),
        openSession = {
            if (!state.isLinked) null else LinesSession(
                device,
                object : LinesApi {
                    override suspend fun telemetry() = telemetry
                    override suspend fun phoneStatus() = status
                },
            )
        },
        onRevoked = { revoked += it },
        clock = { clock },
    )

    init {
        state.link(LinkRecord(CryptoFixtures.ORIGIN, "token", "{}", emptySet(), CryptoFixtures.Tablet().pinned()))
    }

    private fun sim(ref: String, name: String, default: Boolean, active: Boolean = true) = JSONObject()
        .put("simRef", ref).put("slotIndex", 0).put("displayName", name).put("carrierName", "c")
        .put("isDefaultSms", default).put("isActive", active)

    private fun telemetry(receivedAt: Long, vararg sims: JSONObject, available: Boolean = true) = JSONObject().put(
        "telemetry",
        JSONObject().put("receivedAt", receivedAt)
            .put("smsSubscriptions", JSONObject().put("available", available).put("items", JSONArray(sims.toList()))),
    )

    private fun status(phone: String, telemetry: String) = JSONObject()
        .put("phone", JSONObject().put("state", phone)).put("telemetry", JSONObject().put("state", telemetry))

    private fun refresh() = runBlocking { lines.refresh() }

    @Test fun linesDefaultFreshnessAndPresenceAreRead() {
        val read = refresh()
        assertEquals(listOf("x", "y"), read.lines.map { it.simRef })
        assertEquals("x", read.defaultLine?.simRef)
        assertEquals(SimDiscovery.OK, read.discovery)
        assertEquals(Freshness.FRESH, read.freshness)
        assertEquals(Presence.ONLINE, read.presence)
        assertEquals(read, runBlocking { lines.observe().first() })
    }

    @Test fun inactiveAndSendIncapableLinesAreLeftOut() {
        telemetry = ApiResult.Ok(
            telemetry(NOW, sim("x", "a", true, active = false), sim("y", "b", false).put("sendCapable", false)),
        )
        assertEquals(SimDiscovery.NO_ACTIVE_SIM, refresh().discovery)
        telemetry = ApiResult.Ok(telemetry(NOW, available = false))
        assertEquals(SimDiscovery.UNAVAILABLE, refresh().discovery)
        telemetry = ApiResult.Ok(JSONObject().put("telemetry", JSONObject.NULL))
        assertEquals(SimDiscovery.NOT_REPORTED, refresh().discovery)
    }

    @Test fun aFailedRefreshKeepsTheLinesAndLetsThemAge() {
        refresh()
        telemetry = ApiResult.Network(IOException())
        status = ApiResult.Network(IOException())
        clock += 100_000
        val aged = refresh()
        assertEquals(2, aged.lines.size)
        assertEquals(Freshness.STALE, aged.freshness)
        assertEquals(Presence.UNKNOWN, aged.presence)
    }

    @Test fun linesThatCouldNotBeReadAgainAreNeverFresh() {
        refresh()
        telemetry = ApiResult.Network(IOException())
        val read = refresh()
        assertEquals(2, read.lines.size)
        assertEquals("the status alone does not vouch for them", Freshness.STALE, read.freshness)
    }

    @Test fun thePreviousLinksLinesAreNeverReturned() {
        refresh()
        state.clear()
        assertTrue(lines.current().lines.isEmpty())
        val other = CryptoFixtures.Tablet().pinned()
        state.link(LinkRecord(CryptoFixtures.ORIGIN, "token", "{}", emptySet(), other))
        device = "another-device"
        assertTrue(lines.current().lines.isEmpty())
    }

    @Test fun withoutAStatusTheReportTimeDecides() {
        status = ApiResult.Http(500, null, null)
        telemetry = ApiResult.Ok(telemetry(NOW - 100_000, sim("x", "a", true)))
        val read = refresh()
        assertEquals(Freshness.STALE, read.freshness)
        assertEquals(Presence.STALE, read.presence)
    }

    @Test fun aRevokedAnswerEndsTheLinkAndAnUnlinkedTabletShowsNothing() {
        refresh()
        telemetry = ApiResult.Revoked
        refresh()
        assertEquals(listOf(CryptoFixtures.DEVICE), revoked)
        state.clear()
        val gone = refresh()
        assertTrue(gone.lines.isEmpty())
        assertNull(gone.defaultLine)
        assertEquals(Freshness.NEVER_REPORTED, gone.freshness)
    }
}
