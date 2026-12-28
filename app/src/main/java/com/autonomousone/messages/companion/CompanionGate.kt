package com.autonomousone.messages.companion

import android.content.Context
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.gateway.GatewayService

/** Why this device cannot become a linked tablet. */
enum class LinkBlocker { PRIMARY_ENROLLED, GATEWAY_ON }

/** A device is a phone-side gateway or a linked tablet, never both. */
object CompanionGate {

    /**
     * Runs a check-then-commit that pairing and Primary enrollment both do, so neither lands
     * between the other's check and its write. [block] must not suspend.
     */
    fun <T> exclusiveRole(block: () -> T): T = synchronized(this, block)

    fun blocksPrimaryRole(context: Context): Boolean = CompanionState.get(context).isCompanion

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
