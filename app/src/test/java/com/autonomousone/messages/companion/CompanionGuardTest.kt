package com.autonomousone.messages.companion

import com.autonomousone.messages.gateway.GatewayAccessPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CompanionGuardTest {

    @Test
    fun consentDoesNotOverrideTheLink() {
        for (consent in listOf(true, false)) {
            for (linked in listOf(true, false)) {
                assertEquals(consent && !linked, GatewayAccessPolicy.canStart(consent, linked))
            }
        }
    }

    @Test
    fun linkBlockerCases() {
        fun blocker(
            identity: Boolean = false,
            registered: Boolean = false,
            desired: Boolean = false,
            running: Boolean = false,
            enabled: Boolean = false,
        ) = CompanionGate.linkBlocker(identity, registered, desired, running, enabled)

        assertNull(blocker())
        assertEquals(LinkBlocker.PRIMARY_ENROLLED, blocker(identity = true))
        assertEquals(LinkBlocker.PRIMARY_ENROLLED, blocker(registered = true))
        assertEquals(LinkBlocker.GATEWAY_ON, blocker(desired = true))
        assertEquals(LinkBlocker.GATEWAY_ON, blocker(running = true))
        assertEquals(LinkBlocker.GATEWAY_ON, blocker(enabled = true))
        assertEquals(LinkBlocker.PRIMARY_ENROLLED, blocker(identity = true, desired = true, running = true))
    }

    /** Source scan: these entry points need Android, so the guard at each is pinned here. */
    @Test
    fun everyChokePointAsksWhetherTheTabletIsLinked() {
        val root = listOf("src/main", "app/src/main").map(::File).first { it.isDirectory }
            .resolve("java/com/autonomousone/messages")

        /** The declaration and its own body: up to the first later line that is not indented under it. */
        fun body(file: String, declaration: String): String {
            val text = root.resolve(file).readText()
            val at = text.indexOf(declaration)
            assertTrue("$declaration is missing from $file", at >= 0)
            val lines = text.substring(text.lastIndexOf('\n', at) + 1).lines()
            fun indent(line: String) = line.indexOfFirst { !it.isWhitespace() }
            val own = indent(lines.first())
            val rest = lines.drop(1).takeWhile {
                // A multi-line signature closes at the declaration's own indentation.
                it.isBlank() || indent(it) > own || it.trimStart().startsWith(")")
            }
            return (listOf(lines.first()) + rest).joinToString("\n")
        }

        val guarded = listOf(
            "gateway/GatewayService.kt" to "fun startGateway(",
            "gateway/GatewayService.kt" to "fun retryNow(context",
            "gateway/GatewayService.kt" to "fun reconnectNow(context",
            "gateway/GatewayService.kt" to "override fun onCreate()",
            "gateway/GatewayService.kt" to "override fun onStartCommand(",
            "gateway/GatewayService.kt" to "private fun scheduleRestartWatchdog()",
            "gateway/GatewayStartDeferral.kt" to "fun defer(context",
            "gateway/GatewayStartDeferral.kt" to "override suspend fun doWork()",
            "gateway/RegistrationManager.kt" to "private suspend fun registerInternal(",
            "data/GatewaySync.kt" to "suspend fun insertOrIgnore(event: GatewayEventOutboxEntity)",
            "data/TelephonySyncCoordinator.kt" to "internal var syncAllowed",
            "data/TelephonySyncCoordinator.kt" to "fun requestCloudBackfillForLinkedDevice(",
            "data/TelephonySyncCoordinator.kt" to "suspend fun reconcileMissingEvents(",
            "data/TelephonySyncCoordinator.kt" to "suspend fun verifyMirrorPage(",
            "MessagesApp.kt" to "private fun maybeTriggerStartupCloudBackfill()",
            "MessagesApp.kt" to "private fun reconcileMissedMessages()",
            "gateway/WebhookEngine.kt" to "fun sendLocalWebhook(",
            "gateway/WebhookEngine.kt" to "fun sendSentWebhook(",
            "gateway/WebhookEngine.kt" to "fun sendVisibilityWebhook(",
            "messaging/HistoryUploader.kt" to "suspend fun run(",
            "gateway/GatewayScheduler.kt" to "override suspend fun doWork()",
        )
        val unguarded = guarded.filterNot { (file, declaration) ->
            body(file, declaration).let { "isCompanion" in it || "processLinked" in it || "blocksPrimaryRole" in it }
        }
        assertEquals(emptyList<Pair<String, String>>(), unguarded)

        val bypass = root.walkTopDown().filter { it.extension == "kt" && "insertEventRow(" in it.readText() }
            .map { it.name }.toList()
        assertEquals("only the guarded DAO method may insert events", listOf("GatewaySync.kt"), bypass)
    }
}
