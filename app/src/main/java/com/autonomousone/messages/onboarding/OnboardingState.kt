package com.autonomousone.messages.onboarding

enum class OnboardingStep {
    DISCLOSURE,
    DEFAULT_SMS_ROLE,
    SMS_PERMISSIONS,
    OPTIONAL_PERMISSIONS,
    COMPLETE,
}

data class OnboardingState(
    val step: OnboardingStep,
    val smsPermissionPermanentlyDenied: Boolean = false,
    val contactsPermissionPermanentlyDenied: Boolean = false,
    val notificationsPermissionPermanentlyDenied: Boolean = false,
)

object OnboardingPolicy {
    fun resolveStep(
        disclosureAccepted: Boolean,
        isDefaultSmsApp: Boolean,
        hasSmsPermissions: Boolean,
        optionalStepCompleted: Boolean,
        /** False on a device that cannot do SMS: nothing about SMS may stand in its way. */
        smsCapable: Boolean = true,
    ): OnboardingStep = when {
        !disclosureAccepted -> OnboardingStep.DISCLOSURE
        smsCapable && !isDefaultSmsApp -> OnboardingStep.DEFAULT_SMS_ROLE
        smsCapable && !hasSmsPermissions -> OnboardingStep.SMS_PERMISSIONS
        !optionalStepCompleted -> OnboardingStep.OPTIONAL_PERMISSIONS
        else -> OnboardingStep.COMPLETE
    }
}
