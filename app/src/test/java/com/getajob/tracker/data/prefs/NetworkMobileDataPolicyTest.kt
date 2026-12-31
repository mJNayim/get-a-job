package com.getajob.tracker.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Verifies independent mobile-data permission defaults, metered/Data Saver detection,
 * manual confirmation requirements, and local-restore exemption.
 */
class NetworkMobileDataPolicyTest {

    private val wifi = NetworkSnapshot(isConnected = true, isMetered = false, isDataSaverActive = false)
    private val metered = NetworkSnapshot(isConnected = true, isMetered = true, isDataSaverActive = false)
    private val meteredDataSaver = NetworkSnapshot(isConnected = true, isMetered = true, isDataSaverActive = true)
    private val offline = NetworkSnapshot(isConnected = false, isMetered = false, isDataSaverActive = false)

    @Test
    fun defaults_bothMobileDataPermissionsAreOff_andIndependent() {
        val defaults = ScanSettings()
        assertFalse("Uploads over mobile data must default OFF", defaults.allowUploadsOverMobileData)
        assertFalse("Backups over mobile data must default OFF", defaults.allowBackupsOverMobileData)

        // Enabling upload permission must NOT enable backups over mobile data.
        val uploadOnly = defaults.copy(allowUploadsOverMobileData = true)
        assertEquals(
            NetworkTransferDecision.ALLOWED,
            NetworkPolicyHelper.evaluateUpload(metered, uploadOnly.allowUploadsOverMobileData, isManualAction = false)
        )
        assertEquals(
            NetworkTransferDecision.BLOCKED_UNMETERED_ONLY,
            NetworkPolicyHelper.evaluateBackup(metered, uploadOnly.allowBackupsOverMobileData, isManualAction = false)
        )

        // Enabling backup permission must NOT enable uploads over mobile data.
        val backupOnly = defaults.copy(allowBackupsOverMobileData = true)
        assertEquals(
            NetworkTransferDecision.ALLOWED,
            NetworkPolicyHelper.evaluateBackup(metered, backupOnly.allowBackupsOverMobileData, isManualAction = false)
        )
        assertEquals(
            NetworkTransferDecision.BLOCKED_UNMETERED_ONLY,
            NetworkPolicyHelper.evaluateUpload(metered, backupOnly.allowUploadsOverMobileData, isManualAction = false)
        )
    }

    @Test
    fun manualMeteredActions_requireConfirmation_andRespectDataSaverAndOffline() {
        assertEquals(
            NetworkTransferDecision.ALLOWED,
            NetworkPolicyHelper.evaluateUpload(wifi, allowUploadsOverMobileData = false, isManualAction = true)
        )
        assertEquals(
            NetworkTransferDecision.NEEDS_CONFIRMATION,
            NetworkPolicyHelper.evaluateUpload(metered, allowUploadsOverMobileData = true, isManualAction = true)
        )
        assertEquals(
            NetworkTransferDecision.ALLOWED,
            NetworkPolicyHelper.evaluateUpload(metered, allowUploadsOverMobileData = true, isManualAction = true, userConfirmedOnce = true)
        )
        assertEquals(
            NetworkTransferDecision.BLOCKED_DATA_SAVER,
            NetworkPolicyHelper.evaluateUpload(meteredDataSaver, allowUploadsOverMobileData = true, isManualAction = false)
        )
        assertEquals(
            NetworkTransferDecision.BLOCKED_DATA_SAVER,
            NetworkPolicyHelper.evaluateBackup(meteredDataSaver, allowBackupsOverMobileData = true, isManualAction = false)
        )
        assertEquals(
            NetworkTransferDecision.OFFLINE,
            NetworkPolicyHelper.evaluateUpload(offline, allowUploadsOverMobileData = true, isManualAction = true)
        )
        assertEquals(
            NetworkTransferDecision.NEEDS_CONFIRMATION,
            NetworkPolicyHelper.evaluateBackup(metered, allowBackupsOverMobileData = true, isManualAction = true)
        )
    }

    @Test
    fun cloudRestoreRequiresConfirmationOnMetered_localRestoreNeverWarns() {
        assertEquals(NetworkTransferDecision.ALLOWED, NetworkPolicyHelper.evaluateCloudRestore(wifi))
        assertEquals(NetworkTransferDecision.NEEDS_CONFIRMATION, NetworkPolicyHelper.evaluateCloudRestore(metered))
        assertEquals(NetworkTransferDecision.ALLOWED, NetworkPolicyHelper.evaluateCloudRestore(metered, userConfirmedOnce = true))
        assertEquals(NetworkTransferDecision.OFFLINE, NetworkPolicyHelper.evaluateCloudRestore(offline))
        assertEquals(NetworkTransferDecision.ALLOWED, NetworkPolicyHelper.evaluateLocalRestore())
    }
}
