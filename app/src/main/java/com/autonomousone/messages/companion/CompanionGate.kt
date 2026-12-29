package com.autonomousone.messages.companion

import android.content.Context
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.gateway.GatewayService
import com.autonomousone.messages.gateway.GatewayStartDeferral
import androidx.work.WorkManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Why this device cannot become a linked tablet. */
enum class LinkBlocker { PRIMARY_ENROLLED, GATEWAY_ON }

/** A device is a phone-side gateway or a linked tablet, never both. */
object CompanionGate {

    private const val STOP_TIMEOUT_MS = 5_000L

    /**
     * Runs a check-then-commit that pairing and Primary enrollment both do, so neither lands
     * between the other's check and its write. [block] must not suspend.
     */
    fun <T> exclusiveRole(block: () -> T): T = synchronized(this, block)

    fun blocksPrimaryRole(context: Context): Boolean = CompanionState.get(context).isCompanion

    /**
     * The user's choice on the link screen. Consent and server credentials stay. The runtime flag is
     * cleared here because a stop leaves it set (see [linkBlocker]), and again after the service has
     * stopped, since a reconcile already running may set it once more.
     */
    suspend fun turnGatewayOff(
        context: Context,
        cancelWatchdog: (Context) -> Unit = GatewayService::cancelRestartWatchdog,
    ) {
        val prefs = GatewayPreferences(context)
        prefs.gatewayDesiredEnabled = false
        prefs.isEnabled = false
        // A queued retry of an earlier refused start would turn it back on.
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(GatewayStartDeferral.WORK_NAME) }
        runCatching { GatewayService.stopGateway(context) }
        // An alarm armed by an earlier death of the service would start it again.
        runCatching { cancelWatchdog(context) }
        withTimeoutOrNull(STOP_TIMEOUT_MS) { while (GatewayService.isServiceRunning) delay(100) }
        prefs.isEnabled = false
    }

    fun linkBlocker(context: Context): LinkBlocker? {
        val prefs = GatewayPreferences(context)
        return linkBlocker(
            identityRegistered = prefs.identityRegistered,
            registered = prefs.isRegistered,
            gatewayDesired = prefs.gatewayDesiredEnabled,
            serviceRunning = GatewayService.isServiceRunning,
            gatewayEnabled = prefs.isEnabled,
        )
    }

    fun linkBlocker(
        identityRegistered: Boolean,
        registered: Boolean,
        gatewayDesired: Boolean,
        serviceRunning: Boolean,
        /**
         * The runtime transmit flag. A normal stop leaves it set (the service cancels the
         * supervisor before it can clear it), and the gateway's webhook still honours it.
         */
        gatewayEnabled: Boolean,
    ): LinkBlocker? = when {
        identityRegistered || registered -> LinkBlocker.PRIMARY_ENROLLED
        gatewayDesired || serviceRunning || gatewayEnabled -> LinkBlocker.GATEWAY_ON
        else -> null
    }
}
