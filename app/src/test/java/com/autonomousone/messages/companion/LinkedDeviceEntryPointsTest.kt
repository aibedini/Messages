package com.autonomousone.messages.companion

import com.autonomousone.messages.companion.crypto.PinnedPrimary
import com.autonomousone.messages.gateway.BackendClient
import com.autonomousone.messages.gateway.GatewayForegroundStartPolicy.StartReason
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.gateway.GatewayService
import com.autonomousone.messages.gateway.RegistrationManager
import com.autonomousone.messages.gateway.WebhookEngine
import com.autonomousone.messages.messaging.HistorySyncOutcome
import com.autonomousone.messages.messaging.HistoryUploader
import com.autonomousone.messages.model.Sms
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The real entry points, run against a linked and an unlinked install. */
class LinkedDeviceEntryPointsTest {
    private val context = FakeAndroidContext()
    private val state = CompanionState(MemoryRows()).also { CompanionState.install(it) }

    @After fun reset() = CompanionState.install(null)

    private fun link() = state.link(
        LinkRecord("https://gmweb.example", "token", "{}", setOf("READ_MESSAGES"),
            PinnedPrimary("tablet-1", "root", "https://gmweb.example", 1, "hash", "enc")),
    )

    private val webhooks: List<() -> Unit> = listOf(
        { WebhookEngine.sendLocalWebhook(context, Sms(id = 1, threadId = 2, sender = "+15550000001", message = "hi", date = 3, type = 1, unread = false)) },
        { WebhookEngine.sendSentWebhook(context, "+15550000001", "hi", 3, 2, "sent") },
        { WebhookEngine.sendVisibilityWebhook(context, "+15550000001", true) },
    )

    @Test
    fun aLinkedTabletNeverReachesTheWebhook() {
        link()
        webhooks.forEach { it() }
        assertEquals(emptyList<String>(), context.opened)
    }

    @Test
    fun anUnlinkedPhoneStillEvaluatesTheWebhook() {
        for (webhook in webhooks) {
            context.opened.clear()
            webhook()
            assertTrue("sms_gateway_prefs" in context.opened)
        }
    }

    @Test
    fun aLinkedTabletUploadsNoHistory() = runBlocking {
        link()
        val result = HistoryUploader.run(context) {}
        assertEquals(HistorySyncOutcome.NOT_READY, result.outcome)
        assertEquals("LINKED_TABLET", result.errorCode)
        assertEquals(emptyList<String>(), context.opened)
    }

    @Test
    fun noStartReasonStartsTheGatewayOnALinkedTablet() {
        context.gatewayPrefs().edit().putInt("gateway_consent_version", 1).apply()
        for (reason in StartReason.entries) {
            assertTrue("$reason", GatewayService.startGateway(context, reason, deferOnFailure = false))
        }
        assertEquals(StartReason.entries.size, context.serviceStarts)

        link()
        context.serviceStarts = 0
        for (reason in StartReason.entries) {
            assertFalse("$reason", GatewayService.startGateway(context, reason, deferOnFailure = false))
        }
        GatewayService.retryNow(context)
        GatewayService.reconnectNow(context)
        assertEquals(0, context.serviceStarts)
    }

    @Test
    fun aGatewayThatIsStillEnabledBlocksLinking() {
        assertNull(CompanionGate.linkBlocker(context))
        // What a normal stop leaves behind: intent off, runtime flag still on.
        context.gatewayPrefs().edit()
            .putBoolean("gateway_enabled", true).putBoolean("gateway_desired_enabled", false).apply()
        assertEquals(LinkBlocker.GATEWAY_ON, CompanionGate.linkBlocker(context))
    }

    @Test
    fun anEnrollmentAnsweredAfterLinkingIsNotCommitted() {
        val prefs = GatewayPreferences(context)
        val manager = RegistrationManager(context, prefs, BackendClient(prefs))
        link()
        assertFalse(manager.commitEnrollment("device"))
        assertFalse(prefs.identityRegistered)
        assertFalse(prefs.isRegistered)

        state.clear()
        assertTrue(manager.commitEnrollment("device"))
        assertTrue(prefs.identityRegistered)
        assertTrue(prefs.isRegistered)
    }

    @Test
    fun printingALinkNeverShowsItsToken() {
        link()
        val record = LinkRecord("https://gmweb.example", "secret-token", "{}", emptySet(), state.pinned!!)
        assertFalse("secret-token" in record.toString())
    }
}
