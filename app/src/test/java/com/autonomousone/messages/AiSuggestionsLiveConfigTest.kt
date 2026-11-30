package com.autonomousone.messages

import com.autonomousone.messages.messaging.AiLiveConfigProtocol
import com.autonomousone.messages.messaging.AiLiveProvisionPlan
import com.autonomousone.messages.messaging.AiLiveWebhookConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.49 auto-provisioning of the Messages live inbound webhook — pure-JVM proof of the contract in
 * god-ai/docs/delivery/v049 (GET /api/v1/app/live-config):
 *
 * - URL building under the same user-typed base URL as suggestions/probe,
 * - fail-closed parsing of the 200 body (ok/enabled must be true, HTTPS URL, non-blank secret),
 * - quiet failure-code mapping for the class-only logging contract,
 * - the idempotent "write only when blank or already matching" provisioning rule that must never
 *   overwrite a manual Gateway webhook value,
 * - redaction: neither the URL nor the HMAC secret is printable.
 *
 * No network, no Android runtime.
 */
class AiSuggestionsLiveConfigTest {

    private val base = "https://evechat.rooteam.ir/god-app"
    private val serverUrl = "https://evechat.rooteam.ir/god-webhook/sms"
    private val serverSecret = "hmac-secret-fixture-do-not-log"

    private fun body(
        ok: Boolean = true,
        enabled: Boolean = true,
        url: String? = serverUrl,
        secret: String? = serverSecret
    ): String {
        val parts = mutableListOf<String>()
        parts.add("\"ok\":" + ok)
        parts.add("\"enabled\":" + enabled)
        if (url != null) parts.add("\"webhook_url\":\"" + url + "\"")
        if (secret != null) parts.add("\"webhook_secret\":\"" + secret + "\"")
        return "{" + parts.joinToString(",") + "}"
    }

    private fun server(): AiLiveWebhookConfig =
        AiLiveWebhookConfig(webhookUrl = serverUrl, webhookSecret = serverSecret)

    // ── URL ────────────────────────────────────────────────────────────────────

    @Test
    fun liveConfigUrlAppendsTheApiPath() {
        assertEquals(
            base + "/api/v1/app/live-config",
            AiLiveConfigProtocol.liveConfigUrl(base)
        )
        assertEquals(
            base + "/api/v1/app/live-config",
            AiLiveConfigProtocol.liveConfigUrl(" " + base + "/ ")
        )
    }

    @Test
    fun blankBaseUrlStillProducesTheApiPath() {
        // v0.45 owner rule: there is no compiled-in server address, so blank stays blank.
        assertEquals("/api/v1/app/live-config", AiLiveConfigProtocol.liveConfigUrl(""))
    }

    // ── parse ──────────────────────────────────────────────────────────────────

    @Test
    fun parsesTheContractBody() {
        val parsed = AiLiveConfigProtocol.parse(body())
        assertNotNull(parsed)
        assertEquals(serverUrl, parsed!!.webhookUrl)
        assertEquals(serverSecret, parsed.webhookSecret)
    }

    @Test
    fun parsesDespiteAdditiveFields() {
        val parsed = AiLiveConfigProtocol.parse(
            "{\"ok\":true,\"enabled\":true,\"webhook_url\":\"" + serverUrl +
                "\",\"webhook_secret\":\"" + serverSecret + "\",\"future\":1}"
        )
        assertNotNull(parsed)
    }

    @Test
    fun rejectsBlankMalformedAndNonObjectBodies() {
        assertNull(AiLiveConfigProtocol.parse(""))
        assertNull(AiLiveConfigProtocol.parse("   "))
        assertNull(AiLiveConfigProtocol.parse("not json"))
        assertNull(AiLiveConfigProtocol.parse("\"ok\""))
        assertNull(AiLiveConfigProtocol.parse("null"))
    }

    @Test
    fun rejectsDisabledOrUnacknowledgedResponses() {
        assertNull(AiLiveConfigProtocol.parse(body(ok = false)))
        assertNull(AiLiveConfigProtocol.parse(body(enabled = false)))
        // enabled missing entirely -> fail closed
        assertNull(
            AiLiveConfigProtocol.parse(
                "{\"ok\":true,\"webhook_url\":\"" + serverUrl +
                    "\",\"webhook_secret\":\"" + serverSecret + "\"}"
            )
        )
    }

    @Test
    fun rejectsANonHttpsOrBlankWebhookUrl() {
        assertNull(AiLiveConfigProtocol.parse(body(url = "http://evechat.rooteam.ir/god-webhook/sms")))
        assertNull(AiLiveConfigProtocol.parse(body(url = "")))
        assertNull(AiLiveConfigProtocol.parse(body(url = null)))
    }

    @Test
    fun rejectsABlankSecret() {
        assertNull(AiLiveConfigProtocol.parse(body(secret = "")))
        assertNull(AiLiveConfigProtocol.parse(body(secret = null)))
    }

    // ── failure codes (class-only logging contract) ───────────────────────────

    @Test
    fun mapsHttpStatusToAQuietFailureCode() {
        assertNull(AiLiveConfigProtocol.failureCode(200))
        assertEquals("network", AiLiveConfigProtocol.failureCode(0))
        assertEquals("http_401", AiLiveConfigProtocol.failureCode(401))
        assertEquals("http_403", AiLiveConfigProtocol.failureCode(403))
        assertEquals("http_429", AiLiveConfigProtocol.failureCode(429))
        assertEquals("http_503", AiLiveConfigProtocol.failureCode(503))
        assertEquals("http_500", AiLiveConfigProtocol.failureCode(500))
    }

    // ── provisioning plan (never clobber a manual value) ─────────────────────

    @Test
    fun blankStoredValuesAreProvisionedFromTheServer() {
        val plan = AiLiveConfigProtocol.plan("", "", server())
        assertFalse(plan.manualConflict)
        assertTrue(plan.hasWrites)
        assertEquals(serverUrl, plan.urlToWrite)
        assertEquals(serverSecret, plan.secretToWrite)
    }

    @Test
    fun alreadyMatchingValuesWriteNothing() {
        val plan = AiLiveConfigProtocol.plan(serverUrl, serverSecret, server())
        assertFalse(plan.manualConflict)
        assertFalse(plan.hasWrites)
        assertNull(plan.urlToWrite)
        assertNull(plan.secretToWrite)
    }

    @Test
    fun storedUrlWithSurroundingSpacesStillMatches() {
        val plan = AiLiveConfigProtocol.plan(" " + serverUrl + " ", serverSecret, server())
        assertFalse(plan.manualConflict)
        assertFalse(plan.hasWrites)
    }

    @Test
    fun writesOnlyTheBlankFieldWhenTheOtherAlreadyMatches() {
        val urlOnly = AiLiveConfigProtocol.plan(serverUrl, "", server())
        assertFalse(urlOnly.manualConflict)
        assertNull(urlOnly.urlToWrite)
        assertEquals(serverSecret, urlOnly.secretToWrite)

        val secretOnly = AiLiveConfigProtocol.plan("", serverSecret, server())
        assertFalse(secretOnly.manualConflict)
        assertEquals(serverUrl, secretOnly.urlToWrite)
        assertNull(secretOnly.secretToWrite)
    }

    @Test
    fun aDifferentManualUrlIsNeverOverwritten() {
        val plan = AiLiveConfigProtocol.plan(
            "https://my-own-receiver.example.com/sms",
            "",
            server()
        )
        assertTrue(plan.manualConflict)
        assertFalse(plan.hasWrites)
        assertNull(plan.urlToWrite)
        assertNull(plan.secretToWrite)
    }

    @Test
    fun aDifferentManualSecretIsNeverOverwritten() {
        val plan = AiLiveConfigProtocol.plan(serverUrl, "my-own-secret", server())
        assertTrue(plan.manualConflict)
        assertFalse(plan.hasWrites)
    }

    @Test
    fun mixedManualValuesAreAConflict() {
        // An empty URL with a hand-set secret must not be auto-filled with a server URL:
        // the pair would no longer belong together.
        val plan = AiLiveConfigProtocol.plan("", "my-own-secret", server())
        assertTrue(plan.manualConflict)
        assertFalse(plan.hasWrites)

        val plan2 = AiLiveConfigProtocol.plan("https://manual.example.com/hook", serverSecret, server())
        assertTrue(plan2.manualConflict)
        assertFalse(plan2.hasWrites)
    }

    // ── redaction ─────────────────────────────────────────────────────────────

    @Test
    fun neitherUrlNorSecretIsPrintable() {
        val config = server()
        val text = config.toString()
        assertFalse(text.contains(serverUrl))
        assertFalse(text.contains(serverSecret))
        assertFalse(text.contains("evechat"))

        val plan = AiLiveConfigProtocol.plan("", "", server())
        val planText: String = plan.toString()
        assertFalse(planText.contains(serverUrl))
        assertFalse(planText.contains(serverSecret))
        assertTrue(planText.contains("manualConflict"))

        val blankPlan: AiLiveProvisionPlan =
            AiLiveConfigProtocol.plan("https://manual.example.com/hook", "manual-secret", server())
        assertFalse(blankPlan.toString().contains("manual-secret"))
    }
}
