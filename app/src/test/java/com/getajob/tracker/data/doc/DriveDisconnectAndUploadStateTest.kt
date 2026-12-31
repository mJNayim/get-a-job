package com.getajob.tracker.data.doc

import com.getajob.tracker.data.remote.GoogleDriveException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Tests for upload failure classification, persistent sidecar recovery across restarts,
 * disconnect confirmation wiring, and reconnect eligibility (synthetic data only).
 */
class DriveDisconnectAndUploadStateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun uploadErrorClassifier_distinguishesAuthNetworkPermissionQuotaMissingAndPermanent() {
        val disconnected = UploadErrorClassifier.forDisconnected(needsReconnect = false)
        assertEquals(UploadFailureCategory.DRIVE_DISCONNECTED, disconnected.category)
        assertTrue(UploadErrorClassifier.shouldShowReconnectAction(disconnected, driveConnected = true))

        val expired = UploadErrorClassifier.classify(GoogleDriveException.AuthExpired())
        assertEquals(UploadFailureCategory.AUTH_EXPIRED, expired.category)
        assertTrue(UploadErrorClassifier.shouldShowReconnectAction(expired, driveConnected = true))

        val http401 = UploadErrorClassifier.classify(GoogleDriveException.HttpError(401, "Unauthorized"))
        assertEquals(UploadFailureCategory.AUTH_EXPIRED, http401.category)
        assertTrue(UploadErrorClassifier.shouldShowReconnectAction(http401, driveConnected = false))

        val network = UploadErrorClassifier.classify(UnknownHostException("offline"))
        assertEquals(UploadFailureCategory.NETWORK, network.category)
        assertFalse("Network error must NOT show disconnected-account message",
            UploadErrorClassifier.shouldShowReconnectAction(network, driveConnected = false)
        )
        assertTrue(network.category.isRetryableWhenConnected)

        val timeout = UploadErrorClassifier.classify(SocketTimeoutException("timeout"))
        assertEquals(UploadFailureCategory.NETWORK, timeout.category)

        val io = UploadErrorClassifier.classify(IOException("reset"))
        assertEquals(UploadFailureCategory.NETWORK, io.category)

        val permission = UploadErrorClassifier.classify(GoogleDriveException.HttpError(403, "Insufficient permissions"))
        assertEquals(UploadFailureCategory.PERMISSION_DENIED, permission.category)
        assertFalse("Permission 403 must NOT show disconnected-account message",
            UploadErrorClassifier.shouldShowReconnectAction(permission, driveConnected = false)
        )
        assertFalse(permission.category.isRetryableWhenConnected)

        val quota403 = UploadErrorClassifier.classify(GoogleDriveException.HttpError(403, "storageQuotaExceeded"))
        assertEquals(UploadFailureCategory.QUOTA_EXCEEDED, quota403.category)
        assertFalse("Quota error must NOT show disconnected-account message",
            UploadErrorClassifier.shouldShowReconnectAction(quota403, driveConnected = false)
        )

        val rate429 = UploadErrorClassifier.classify(GoogleDriveException.HttpError(429, "Too Many Requests"))
        assertEquals(UploadFailureCategory.QUOTA_EXCEEDED, rate429.category)

        val missing = UploadErrorClassifier.forMissingFile()
        assertEquals(UploadFailureCategory.FILE_MISSING, missing.category)
        assertFalse(UploadErrorClassifier.shouldShowReconnectAction(missing, driveConnected = false))

        val permanent = UploadErrorClassifier.classify(GoogleDriveException.HttpError(400, "Bad request"))
        assertEquals(UploadFailureCategory.PERMANENT, permanent.category)
        assertFalse(UploadErrorClassifier.shouldShowReconnectAction(permanent, driveConnected = false))
    }

    @Test
    fun uploadFailureStore_persistsAcrossRestart_clearsOnSuccess_andFiltersEligibleReconnectIds() {
        val file = File(tempFolder.root, UploadFailureStore.FILE_NAME)
        val store1 = UploadFailureStore(file)
        store1.record(UploadFailureStore.jobKey(10L), UploadErrorClassifier.forDisconnected(needsReconnect = false))
        store1.record(UploadFailureStore.jobKey(11L), UploadErrorClassifier.classify(GoogleDriveException.AuthExpired()))
        store1.record(UploadFailureStore.jobKey(12L), UploadErrorClassifier.classify(GoogleDriveException.HttpError(403, "Denied")))
        store1.record(UploadFailureStore.inboxKey(20L), UploadErrorClassifier.forDisconnected(needsReconnect = true))

        // Simulate app restart with fresh instance reading same persisted file.
        val store2 = UploadFailureStore(file)
        assertEquals(setOf(10L, 11L), store2.eligibleReconnectKeys(UploadFailureStore.JOB_PREFIX).toSet())
        assertEquals(listOf(20L), store2.eligibleReconnectKeys(UploadFailureStore.INBOX_PREFIX))
        assertEquals(UploadFailureCategory.PERMISSION_DENIED, store2.get(UploadFailureStore.jobKey(12L))?.category)

        // Clearing on successful upload removes entry persistently.
        store2.clear(UploadFailureStore.jobKey(10L))
        val store3 = UploadFailureStore(file)
        assertNull(store3.get(UploadFailureStore.jobKey(10L)))
        assertNotNull(store3.get(UploadFailureStore.jobKey(11L)))
    }

    @Test
    fun disconnectConfirmationAndReconnectResume_contractsAreWired() {
        val settingsScreen = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        assertTrue("Disconnect button must open confirmation dialog", settingsScreen.contains("showDisconnectConfirmDialog = true"))
        assertFalse("Disconnect button must NOT bypass confirmation", settingsScreen.contains("onClick = viewModel::disconnectDrive"))
        assertTrue("Confirmation dialog must use drive_disconnect_message", settingsScreen.contains("R.string.drive_disconnect_message"))
        assertTrue("Confirmation dialog must offer Cancel", settingsScreen.contains("R.string.action_cancel"))
        assertTrue("Confirmation dialog must offer Disconnect", settingsScreen.contains("R.string.action_disconnect"))
        assertFalse("Google Drive Backup section must remain compact without verbose desc", settingsScreen.contains("R.string.backup_unified_desc"))
        assertFalse("Backup File section must remain compact without verbose desc", settingsScreen.contains("R.string.file_backup_desc"))

        val docsScreen = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue("Pending deletion disconnected banner must show Connect Google account", docsScreen.contains("R.string.drive_connect_account"))
        assertTrue("Pending deletion disconnected banner must use exact plural resource", docsScreen.contains("R.plurals.pending_deletions_title"))
        assertTrue("Pending deletion disconnected banner must use exact disconnected message", docsScreen.contains("R.string.pending_deletion_drive_disconnected_msg"))

        val appContainer = File("src/main/java/com/getajob/tracker/di/AppContainer.kt").readText()
        assertTrue("AppContainer must resume pending deletions and disconnected uploads on reconnect", appContainer.contains("fun resumePendingDriveWorkAfterReconnect"))
        assertTrue("Reconnect must skip already-uploaded docs with driveFileId", appContainer.contains("if (!doc.driveFileId.isNullOrBlank()) continue"))
    }
}
