package com.getajob.tracker.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultAccessPolicyTest {

    @Test
    fun allowsAccessWhenVaultLockIsDisabled() {
        VaultAccessPolicy.AuthOutcome.entries.forEach { outcome ->
            assertTrue(VaultAccessPolicy.shouldGrantAccess(false, outcome))
        }
    }

    @Test
    fun grantsOnlyOnSuccessWhenVaultLockIsEnabled() {
        assertTrue(VaultAccessPolicy.shouldGrantAccess(true, VaultAccessPolicy.AuthOutcome.SUCCESS))
        assertFalse(VaultAccessPolicy.shouldGrantAccess(true, VaultAccessPolicy.AuthOutcome.CANCELLED))
        assertFalse(VaultAccessPolicy.shouldGrantAccess(true, VaultAccessPolicy.AuthOutcome.ERROR))
        assertFalse(VaultAccessPolicy.shouldGrantAccess(true, VaultAccessPolicy.AuthOutcome.UNAVAILABLE))
    }
}
