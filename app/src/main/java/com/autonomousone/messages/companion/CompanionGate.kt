package com.autonomousone.messages.companion

import android.content.Context
import com.autonomousone.messages.gateway.GatewayPreferences
import com.autonomousone.messages.gateway.GatewayService

/** Why this device cannot become a linked tablet. */
enum class LinkBlocker { PRIMARY_ENROLLED, GATEWAY_ON }

/** A device is a phone-side gateway or a linked tablet, never both. */
object CompanionGate {

    fun blocksPrimaryRole(context: Context): Boolean = CompanionState.get(context).isCompanion

    fun linkBlocker(context: Context): LinkBlocker? {
        val prefs = GatewayPreferences(context)
        return linkBlocker(
            identityRegistered = prefs.identityRegistered,
            registered = prefs.isRegistered,
            gatewayDesired = prefs.gatewayDesiredEnabled,
            serviceRunning = GatewayService.isServiceRunning,
        )
    }

    fun linkBlocker(
        identityRegistered: Boolean,
        registered: Boolean,
        gatewayDesired: Boolean,
        serviceRunning: Boolean,
    ): LinkBlocker? = when {
        identityRegistered || registered -> LinkBlocker.PRIMARY_ENROLLED
        gatewayDesired || serviceRunning -> LinkBlocker.GATEWAY_ON
        else -> null
    }
}
