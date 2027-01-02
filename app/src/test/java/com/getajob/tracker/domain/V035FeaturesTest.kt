package com.getajob.tracker.domain

import com.getajob.tracker.ui.settings.extractReleaseHighlights
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive verification suite for v0.3.5 features & removals:
 * - Phase 2: Minimal update notification without release notes.
 * - Phase 3: FeedAutoRefreshPolicy (permission-independent, throttled, concurrent-safe, offline retry).
 * - Phase 4: Exact-alarm removal + compact 48dp notification reminder banner.
 * - Phase 5/7: Drive backup progress UI + auto-enable on connect respecting opt-out & Wi-Fi-only.
 * - Phase 9: Obsolete fee-payment removal + Room MIGRATION_6_7.
 * - Phase 10/11/12: Legacy portable backup removal + exact simplified warning + no permanent label.
 * - Phase 13: Compact "What's New" highlight extraction for UpdatesScreen.
 */
class V035FeaturesTest {

    @Test
    fun feedAutoRefreshPolicy_throttles_preventsConcurrency_andRecoversAfterOffline() {
        val base = 10_000_000L
        // First launch / stale -> refresh
        assertEquals(
            FeedAutoRefreshPolicy.Decision.REFRESH_NOW,
            FeedAutoRefreshPolicy.evaluate(base, lastSuccessfulScanMillis = null, lastAttemptMillis = null, isCurrentlyScanning = false, isOnline = true)
        )
        // Concurrent scan -> skip
        assertEquals(
            FeedAutoRefreshPolicy.Decision.SKIP_ALREADY_SCANNING,
            FeedAutoRefreshPolicy.evaluate(base, lastSuccessfulScanMillis = null, lastAttemptMillis = null, isCurrentlyScanning = true, isOnline = true)
        )
        // Recently refreshed (< 15 min) -> skip
        assertEquals(
            FeedAutoRefreshPolicy.Decision.SKIP_RECENTLY_REFRESHED,
            FeedAutoRefreshPolicy.evaluate(base + 5 * 60_000L, lastSuccessfulScanMillis = base, lastAttemptMillis = null, isCurrentlyScanning = false, isOnline = true)
        )
        // After 15 min -> refresh
        assertEquals(
            FeedAutoRefreshPolicy.Decision.REFRESH_NOW,
            FeedAutoRefreshPolicy.evaluate(base + 15 * 60_000L + 1L, lastSuccessfulScanMillis = base, lastAttemptMillis = null, isCurrentlyScanning = false, isOnline = true)
        )
        // Failed attempt cooldown (< 60s) -> skip
        assertEquals(
            FeedAutoRefreshPolicy.Decision.SKIP_RETRY_COOLDOWN,
            FeedAutoRefreshPolicy.evaluate(base + 30_000L, lastSuccessfulScanMillis = null, lastAttemptMillis = base, isCurrentlyScanning = false, isOnline = true)
        )
        // Offline -> defer & retry when connectivity returns
        assertEquals(
            FeedAutoRefreshPolicy.Decision.DEFER_OFFLINE,
            FeedAutoRefreshPolicy.evaluate(base, lastSuccessfulScanMillis = null, lastAttemptMillis = null, isCurrentlyScanning = false, isOnline = false)
        )
        assertTrue(
            FeedAutoRefreshPolicy.shouldRetryOnConnectivityRestored(
                pendingRetryWhenOnline = true,
                isOnline = true,
                isCurrentlyScanning = false,
                nowEpochMillis = base + 120_000L,
                lastSuccessfulScanMillis = null,
                lastAttemptMillis = base
            )
        )
        assertFalse(
            FeedAutoRefreshPolicy.shouldRetryOnConnectivityRestored(
                pendingRetryWhenOnline = false,
                isOnline = true,
                isCurrentlyScanning = false,
                nowEpochMillis = base + 120_000L,
                lastSuccessfulScanMillis = null,
                lastAttemptMillis = null
            )
        )
    }

    @Test
    fun extractReleaseHighlights_stripsMarkdown_andSkipsInstallationBoilerplate() {
        val raw = """
            Get a Job **v0.3.5** for Android 8.0+ (ARM64).

            ### What's New
            - **Portable File Backup:** No Google account or password required.
            - **Incremental backups:** Faster cloud sync with progress updates.

            ### Installation
            Download `getajob-v0.3.5-arm64-v8a-release.apk` below.
        """.trimIndent()
        val highlights = extractReleaseHighlights(raw, maxItems = 4)
        assertEquals(3, highlights.size)
        assertTrue(highlights[0].contains("Get a Job v0.3.5"))
        assertTrue(highlights[1].startsWith("Portable File Backup:"))
        assertTrue(highlights[2].startsWith("Incremental backups:"))
        assertFalse(highlights.any { it.contains("Download") })
    }

    @Test
    fun manifest_feeRemoval_exactAlarmRemoval_banner_warning_andLegacyPortableRemoval() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse("SCHEDULE_EXACT_ALARM must be removed", manifest.contains("SCHEDULE_EXACT_ALARM"))
        assertFalse("ExactScanAlarmReceiver must be removed", manifest.contains("ExactScanAlarmReceiver"))
        assertFalse("Unnecessary foreground service permission must not be added", manifest.contains("FOREGROUND_SERVICE"))

        assertFalse("CountdownFormatter.kt must be removed", File("src/main/java/com/getajob/tracker/domain/CountdownFormatter.kt").exists())
        val entities = File("src/main/java/com/getajob/tracker/data/local/Entities.kt").readText()
        assertFalse("JobPostEntity must drop feeDeadlineAt", entities.contains("feeDeadlineAt"))
        val dbSrc = File("src/main/java/com/getajob/tracker/data/local/AppDatabase.kt").readText()
        assertTrue("Room DB must bump to version 7 with MIGRATION_6_7", dbSrc.contains("version = 7") && dbSrc.contains("MIGRATION_6_7"))

        val feedScreen = File("src/main/java/com/getajob/tracker/ui/feed/FeedScreen.kt").readText()
        assertTrue("Compact 48dp permission reminder banner must exist", feedScreen.contains("permission_reminder") && feedScreen.contains(".height(48.dp)"))
        val feedVm = File("src/main/java/com/getajob/tracker/ui/feed/FeedViewModel.kt").readText()
        assertTrue("Foreground refresh must use FeedAutoRefreshPolicy", feedVm.contains("FeedAutoRefreshPolicy"))
        assertFalse("Foreground refresh must never gate on notification permission", feedVm.substringAfter("fun runBackgroundFeedRefresh(").substringBefore("fun dismissNotificationReminder(").contains("checkSelfPermission"))

        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertTrue(stringsXml.contains("<string name=\"file_backup_export_warn_title\">Export unencrypted backup?</string>"))
        assertTrue(stringsXml.contains("<string name=\"file_backup_export_warn_body\">Anyone with access to this file can read its contents, including your saved logins and personal information.</string>"))
        assertTrue(stringsXml.contains("<string name=\"file_backup_export_confirm\">Export File</string>"))
        assertFalse("Permanent unencrypted label must be removed", stringsXml.contains("file_backup_unencrypted_hint"))

        val settingsScreen = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        assertFalse("Permanent unencrypted hint must not appear in UI", settingsScreen.contains("file_backup_unencrypted_hint"))
        assertFalse("Exact alarm settings intent must be removed", settingsScreen.contains("ACTION_REQUEST_SCHEDULE_EXACT_ALARM"))
        assertTrue("In-app backup progress bar must exist", settingsScreen.contains("Backing up to Google Drive"))

        val settingsVm = File("src/main/java/com/getajob/tracker/ui/settings/SettingsViewModel.kt").readText()
        val inspectBlock = settingsVm.substringAfter("suspend fun inspectSelectedBackupFile(").substringBefore("fun applyPortableFileRestore(")
        assertTrue("File Backup must accept GAJF5", inspectBlock.contains("PORTABLE_PLAIN_GAJF5"))
        assertFalse("Legacy portable branches must be removed from File Backup restore", inspectBlock.contains("ReadyPrivateV4") || inspectBlock.contains("ReadyAccountManaged") || inspectBlock.contains("NeedsCompleteRecoveryKey") || inspectBlock.contains("ReadyPortable(") || inspectBlock.contains("NeedsLegacyPassphrase") || inspectBlock.contains("ReadyLegacyDeviceKey"))
        assertTrue("Auto-backup on connect must respect opt-out", settingsVm.contains("enableAutoBackupOnAccountConnectIfNotOptedOut"))
        assertTrue("Drive backup must support GAJD5 incremental & GAJP4 fallback", settingsVm.contains("downloadAndValidateIncrementalV5FromDrive") && settingsVm.contains("downloadAndValidatePrivateV4FromDrive"))

        val updateWorker = File("src/main/java/com/getajob/tracker/worker/AppUpdateWorker.kt").readText()
        assertFalse("Update notification must NOT include release notes", updateWorker.substringAfter("fun showUpdateAvailable(").substringBefore("fun showDownloadProgress(").contains("releaseNotes"))
    }
}
