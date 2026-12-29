package com.autonomousone.messages.companion.ui

import com.autonomousone.messages.companion.CompanionGate
import com.autonomousone.messages.companion.CompanionState
import com.autonomousone.messages.companion.FakeAndroidContext
import com.autonomousone.messages.companion.LinkBlocker
import com.autonomousone.messages.companion.MemoryRows
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class TurnGatewayOffTest {
    private val context = FakeAndroidContext()

    init {
        CompanionState.install(CompanionState(MemoryRows()))
    }

    @After fun reset() = CompanionState.install(null)

    @Test
    fun theRuntimeFlagIsClearedAndConsentStays() = runBlocking {
        context.gatewayPrefs().edit()
            .putInt("gateway_consent_version", 1)
            .putBoolean("gateway_enabled", true)
            .putBoolean("gateway_desired_enabled", true)
            .apply()
        assertEquals(LinkBlocker.GATEWAY_ON, CompanionGate.linkBlocker(context))

        var startsWhenCancelled = -1
        CompanionGate.turnGatewayOff(context) { startsWhenCancelled = (it as FakeAndroidContext).serviceStarts }

        assertEquals("the watchdog is cancelled after the service is told to stop", 1, startsWhenCancelled)

        assertNull(CompanionGate.linkBlocker(context))
        assertEquals(1, context.gatewayPrefs().getInt("gateway_consent_version", 0))
        assertFalse(context.gatewayPrefs().getBoolean("gateway_enabled", true))
        assertEquals(1, context.serviceStarts)
    }
}
