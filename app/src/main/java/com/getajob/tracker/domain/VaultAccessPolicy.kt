package com.getajob.tracker.domain

/**
 * Pure fail-closed policy governing biometric/device-credential vault access.
 */
object VaultAccessPolicy {

    enum class AuthOutcome {
        SUCCESS,
        CANCELLED,
        ERROR,
        UNAVAILABLE
    }

    fun shouldGrantAccess(biometricVaultEnabled: Boolean, outcome: AuthOutcome): Boolean {
        if (!biometricVaultEnabled) return true
        return outcome == AuthOutcome.SUCCESS
    }
}
