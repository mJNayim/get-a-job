package com.getajob.tracker.data.update

import com.getajob.tracker.worker.UpdateNotificationPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies GitHub update validation, automatic notification deduplication,
 * More-page manual Check for Updates placement, and About-page removal of Update button.
 */
class GitHubUpdateNotificationAndPlacementTest {

    private fun releaseDto(
        tag: String,
        assetName: String = "getajob-v0.4.0-arm64-v8a-release.apk",
        assetUrl: String = "https://github.com/example/getajob/releases/download/v0.4.0/$assetName",
        htmlUrl: String = "https://github.com/example/getajob/releases/tag/$tag",
        publishedAt: String = "2026-12-29T00:00:00Z",
        body: String = "Bug fixes and improvements."
    ) = GitHubReleaseDto(
        tagName = tag,
        body = body,
        publishedAt = publishedAt,
        htmlUrl = htmlUrl,
        assets = listOf(
            GitHubAssetDto(name = assetName, size = 9_500_000L, browserDownloadUrl = assetUrl),
            GitHubAssetDto(
                name = "SHA256SUMS.txt",
                size = 128L,
                browserDownloadUrl = "https://github.com/example/getajob/releases/download/v0.4.0/SHA256SUMS.txt"
            )
        )
    )

    @Test
    fun evaluatesNewerCompatibleRelease_withDateAndTrustedLink_andDedupesNotifications() {
        val eval = GitHubUpdateValidator.evaluateRelease(releaseDto("v0.4.0"), "0.3.0")
        assertTrue(eval is UpdateCheckResult.UpdateAvailable)
        val rel = (eval as UpdateCheckResult.UpdateAvailable).release
        assertEquals("0.4.0", rel.versionName)
        assertEquals("2026-12-29", rel.publishedAt)
        assertEquals("https://github.com/example/getajob/releases/tag/v0.4.0", rel.releasePageUrl)

        // First automatic check notifies.
        assertNotNull(UpdateNotificationPolicy.shouldNotify(eval, lastNotifiedVersion = null))
        assertNotNull(UpdateNotificationPolicy.shouldNotify(eval, lastNotifiedVersion = "0.3.1"))

        // Same or older version never notifies twice (even after manual checks).
        assertNull(UpdateNotificationPolicy.shouldNotify(eval, lastNotifiedVersion = "0.4.0"))
        assertNull(UpdateNotificationPolicy.shouldNotify(eval, lastNotifiedVersion = "0.5.0"))

        // Up-to-date never notifies.
        val upToDate = GitHubUpdateValidator.evaluateRelease(releaseDto("v0.3.0"), "0.3.0")
        assertTrue(upToDate is UpdateCheckResult.UpToDate)
        assertNull(UpdateNotificationPolicy.shouldNotify(upToDate, lastNotifiedVersion = null))
    }

    @Test
    fun rejectsIncompatibleArchitecture_untrustedHosts_andMalformedTags() {
        val armv7Only = GitHubUpdateValidator.evaluateRelease(
            releaseDto("v0.4.0", assetName = "getajob-v0.4.0-armeabi-v7a-release.apk"),
            "0.3.0"
        )
        assertTrue("ARMv7-only release must be rejected safely", armv7Only is UpdateCheckResult.Error)

        val untrustedUrl = GitHubUpdateValidator.evaluateRelease(
            releaseDto(
                "v0.4.0",
                assetUrl = "https://evil.example.com/getajob-arm64.apk",
                htmlUrl = "https://evil.example.com/release"
            ),
            "0.3.0"
        )
        assertTrue("Untrusted download host must be rejected", untrustedUrl is UpdateCheckResult.Error)

        val badTag = GitHubUpdateValidator.evaluateRelease(releaseDto("not-a-semver"), "0.3.0")
        assertTrue("Malformed tag must not crash or trigger notification", badTag is UpdateCheckResult.Error)
        assertNull(UpdateNotificationPolicy.shouldNotify(badTag, lastNotifiedVersion = null))
    }

    @Test
    fun morePageHasManualCheckForUpdates_andAboutPageHasNoUpdateButton() {
        val src = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        val moreFn = src.substringAfter("fun MoreScreen(").substringBefore("fun ScanSettingsScreen(")
        val aboutFn = src.substringAfter("fun AboutScreen(")

        assertTrue("More page must contain Updates navigation row", moreFn.contains("R.string.more_check_updates_title") && moreFn.contains("onOpenUpdates"))
        assertTrue(
            "More page must reflect UpdateAvailable, UpToDate, NotConfigured, and Error states via appUpdateController",
            moreFn.contains("appUpdateController") &&
                moreFn.contains("availableRelease") &&
                moreFn.contains("UpdateCheckResult.UpToDate") &&
                moreFn.contains("UpdateCheckResult.NotConfigured") &&
                moreFn.contains("UpdateCheckResult.Error")
        )
        val updatesSrc = File("src/main/java/com/getajob/tracker/ui/settings/UpdatesScreen.kt").readText()
        assertTrue("Dedicated UpdatesScreen must expose Check for updates, Download, Cancel, Retry, and Install",
            updatesSrc.contains("R.string.update_check_button") &&
                updatesSrc.contains("R.string.update_download_simple_action") &&
                updatesSrc.contains("R.string.action_cancel") &&
                updatesSrc.contains("R.string.action_retry") &&
                updatesSrc.contains("R.string.update_install_short") ||
                updatesSrc.contains("R.string.updates_install_update_action")
        )
        val mainSrc = File("src/main/java/com/getajob/tracker/ui/MainScreen.kt").readText()
        assertTrue("MainScreen must mount non-blocking UpdateBanner and dedicated AppDestination.Updates",
            mainSrc.contains("UpdateBanner(") && mainSrc.contains("entry<AppDestination.Updates>")
        )

        assertFalse("About page must NOT contain Check for Updates", aboutFn.contains("more_check_updates_title") || aboutFn.contains("Check for updates", ignoreCase = true))
        assertFalse("About page must NOT instantiate updater", aboutFn.contains("gitHubUpdateManager") || aboutFn.contains("downloadAndVerifyUpdate"))
        assertTrue("About page must keep installed version display", aboutFn.contains("BuildConfig.VERSION_NAME"))
        assertTrue("About page must keep website and privacy links", aboutFn.contains("R.string.about_privacy_policy") && aboutFn.contains("R.string.about_terms"))

        val appSrc = File("src/main/java/com/getajob/tracker/GetAJobApp.kt").readText()
        assertTrue("Automatic periodic update check must be scheduled on startup", appSrc.contains("AppUpdateWorker.schedulePeriodicCheck(this)"))

        val backupFn = src.substringAfter("fun DriveAccountScreen(").substringBefore("private fun BackupPassphraseDialog(")
        assertTrue("Backup & Restore must use unified A/B/C/D layout with single Back Up Now & Restore Backup",
            backupFn.contains("R.string.backup_section_drive") &&
                backupFn.contains("R.string.backup_section_unified") &&
                backupFn.contains("R.string.backup_section_auto") &&
                !backupFn.contains("R.string.backup_section_portable") &&
                !backupFn.contains("R.string.backup_section_same_device") &&
                backupFn.contains("R.string.network_prefs_title") &&
                backupFn.contains("R.string.network_allow_uploads_mobile") &&
                backupFn.contains("R.string.network_allow_backups_mobile")
        )
    }
}
