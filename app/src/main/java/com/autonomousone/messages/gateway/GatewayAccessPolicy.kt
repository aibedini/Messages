package com.autonomousone.messages.gateway

object GatewayAccessPolicy {
    /** A linked tablet is never a gateway, whatever asked for the start. */
    fun canStart(hasConsent: Boolean, isCompanion: Boolean = false): Boolean = hasConsent && !isCompanion
    fun canTransmit(hasConsent: Boolean, isEnabled: Boolean): Boolean = hasConsent && isEnabled

    /** Keep reconnecting only while both consent and persisted user intent allow it. */
    fun shouldAutoReconnect(hasConsent: Boolean, desiredEnabled: Boolean): Boolean =
        hasConsent && desiredEnabled
}
