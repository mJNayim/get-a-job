package com.getajob.tracker.ui.settings

import com.getajob.tracker.data.update.AppUpdateController
import com.getajob.tracker.data.update.AppUpdateUiState
import com.getajob.tracker.data.update.InstallHandoffOutcome
import com.getajob.tracker.data.update.UpdateCheckResult
import com.getajob.tracker.data.update.UpdateReleaseInfo
import com.getajob.tracker.ui.navigation.AppDestination
import com.getajob.tracker.ui.navigation.isTopLevel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class UpdatesScreenAndNavigationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun release(version: String = "0.3.4") = UpdateReleaseInfo(
        versionName = version,
        tagName = "v$version",
        releaseNotes = "Bug fixes",
        apkAssetName = "getajob-v$version-arm64-v8a-release.apk",
        apkDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v$version/getajob-v$version-arm64-v8a-release.apk",
        apkSizeBytes = 9_300_000L,
        checksumDownloadUrl = "https://github.com/mJNayim/get-a-job/releases/download/v$version/SHA256SUMS.txt",
        versionCode = 6L,
        expectedSha256 = "a".repeat(64),
        minimumSupportedSdk = 26
    )

    @Test
    fun heroStateResolution_andLatestVersionPlaceholder_coverEveryState() {
        val rel = release()
        val dummyApk = tempFolder.newFile("verified.apk")

        // 1. IDLE: must NOT imply up-to-date and latestKnownVersionName must be null!
        val idle = AppUpdateUiState(isConfigured = true)
        assertEquals(UpdatesHeroKind.IDLE, resolveUpdatesHeroKind(idle))
        assertNull(idle.latestKnownVersionName)
        assertNull(idle.lastCheckedAtEpochMillis)

        // 2. CHECKING
        val checking = idle.copy(isChecking = true)
        assertEquals(UpdatesHeroKind.CHECKING, resolveUpdatesHeroKind(checking))

        // 3. UP_TO_DATE
        val upToDate = idle.copy(checkResult = UpdateCheckResult.UpToDate("0.3.3"), lastCheckedAtEpochMillis = 1234L)
        assertEquals(UpdatesHeroKind.UP_TO_DATE, resolveUpdatesHeroKind(upToDate))
        assertEquals("0.3.3", upToDate.latestKnownVersionName)

        // 4. UPDATE_AVAILABLE
        val available = idle.copy(availableRelease = rel, checkResult = UpdateCheckResult.UpdateAvailable(rel), lastCheckedAtEpochMillis = 1234L)
        assertEquals(UpdatesHeroKind.UPDATE_AVAILABLE, resolveUpdatesHeroKind(available))
        assertEquals("0.3.4", available.latestKnownVersionName)

        // 5. DOWNLOADING
        val downloading = available.copy(isDownloading = true, downloadProgress = 54)
        assertEquals(UpdatesHeroKind.DOWNLOADING, resolveUpdatesHeroKind(downloading))
        assertEquals("0.3.4", downloading.latestKnownVersionName)

        // 6. READY_TO_INSTALL
        val ready = available.copy(verifiedApk = dummyApk)
        assertEquals(UpdatesHeroKind.READY_TO_INSTALL, resolveUpdatesHeroKind(ready))
        assertEquals("0.3.4", ready.latestKnownVersionName)

        // 7. DOWNLOAD_ERROR
        val dlError = available.copy(errorMessage = "SHA-256 mismatch")
        assertEquals(UpdatesHeroKind.DOWNLOAD_ERROR, resolveUpdatesHeroKind(dlError))

        // 8. CHECK_ERROR (latest version remains unknown!)
        val chkError = idle.copy(checkResult = UpdateCheckResult.Error("Unable to reach GitHub"))
        assertEquals(UpdatesHeroKind.CHECK_ERROR, resolveUpdatesHeroKind(chkError))
        assertNull(chkError.latestKnownVersionName)

        // 9. NOT_CONFIGURED
        val notCfg = idle.copy(isConfigured = false, checkResult = UpdateCheckResult.NotConfigured)
        assertEquals(UpdatesHeroKind.NOT_CONFIGURED, resolveUpdatesHeroKind(notCfg))
        assertNull(notCfg.latestKnownVersionName)
    }

    @Test
    fun checkAndDownloadLifecycle_preventDuplicates_handleCancelRetryInstall_andFailedCheckTimestamp() = runTest {
        val checkGate = CompletableDeferred<UpdateCheckResult>()
        val downloadGate = CompletableDeferred<Result<File>>()
        val checkCalls = AtomicInteger(0)
        val downloadCalls = AtomicInteger(0)
        val cleaned = AtomicInteger(0)
        val cleared = AtomicInteger(0)
        val failedNotified = AtomicBoolean(false)
        val installerLaunches = AtomicInteger(0)
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        var shouldFailCheck = true
        val apkFile = tempFolder.newFile("upd_ok.apk")

        val controller = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = {
                checkCalls.incrementAndGet()
                if (shouldFailCheck) {
                    checkGate.await()
                } else {
                    UpdateCheckResult.UpdateAvailable(release())
                }
            },
            downloadAction = { _, onProgress ->
                val n = downloadCalls.incrementAndGet()
                if (n == 1) {
                    onProgress(42)
                    downloadGate.await()
                } else {
                    onProgress(100)
                    Result.success(apkFile)
                }
            },
            canInstallProvider = { true },
            onClearProgressNotify = { cleared.incrementAndGet() },
            onDownloadFailedNotify = { _, _ -> failedNotified.set(true) },
            onCancelCleanup = { cleaned.incrementAndGet() },
            launchInstaller = {
                installerLaunches.incrementAndGet()
                Result.success(Unit)
            },
            scope = scope
        )

        // Duplicate check prevention + failed check must NOT set lastCheckedAtEpochMillis.
        assertNotNull(controller.checkForUpdate(manual = true))
        assertNull("Concurrent duplicate check must be ignored", controller.checkForUpdate(manual = true))
        assertEquals(UpdatesHeroKind.CHECKING, resolveUpdatesHeroKind(controller.uiState.value))
        checkGate.complete(UpdateCheckResult.Error("GitHub rate limit reached. Try again later."))
        advanceUntilIdle()
        assertEquals(1, checkCalls.get())
        assertEquals(UpdatesHeroKind.CHECK_ERROR, resolveUpdatesHeroKind(controller.uiState.value))
        assertNull(controller.uiState.value.lastCheckedAtEpochMillis)

        // Successful check updates lastCheckedAtEpochMillis and transitions to UPDATE_AVAILABLE.
        shouldFailCheck = false
        controller.checkForUpdate(manual = true)
        advanceUntilIdle()
        assertNotNull(controller.uiState.value.lastCheckedAtEpochMillis)
        assertEquals(UpdatesHeroKind.UPDATE_AVAILABLE, resolveUpdatesHeroKind(controller.uiState.value))

        // Start download, verify duplicate download blocked & progress persists across "navigation away".
        assertTrue(controller.startDownload())
        assertFalse("Concurrent duplicate download must be rejected", controller.startDownload())
        scope.testScheduler.runCurrent()
        assertEquals(UpdatesHeroKind.DOWNLOADING, resolveUpdatesHeroKind(controller.uiState.value))
        assertEquals(42, controller.uiState.value.downloadProgress)

        // Cancel stops download, cleans temp state, and triggers NO failure notification.
        controller.cancelDownload()
        advanceUntilIdle()
        assertEquals(UpdatesHeroKind.UPDATE_AVAILABLE, resolveUpdatesHeroKind(controller.uiState.value))
        assertEquals(0, controller.uiState.value.downloadProgress)
        assertNull(controller.uiState.value.verifiedApk)
        assertFalse(failedNotified.get())
        assertTrue(cleared.get() >= 1 && cleaned.get() >= 1)

        // Retry downloads & verifies cleanly -> READY_TO_INSTALL -> secure installer handoff.
        assertTrue(controller.retryDownload())
        advanceUntilIdle()
        assertEquals(UpdatesHeroKind.READY_TO_INSTALL, resolveUpdatesHeroKind(controller.uiState.value))
        assertEquals(InstallHandoffOutcome.LaunchedInstaller, controller.requestInstall())
        assertEquals(1, installerLaunches.get())
    }

    @Test
    fun processRecreation_startsCleanIdleWithNoFalseState() {
        val recreated = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { UpdateCheckResult.UpToDate("0.3.3") },
            downloadAction = { _, _ -> error("Must not run") },
            canInstallProvider = { true }
        )
        assertEquals(UpdatesHeroKind.IDLE, resolveUpdatesHeroKind(recreated.uiState.value))
        assertFalse(recreated.uiState.value.isDownloading)
        assertNull(recreated.uiState.value.verifiedApk)
        assertNull(recreated.uiState.value.latestKnownVersionName)
        assertNull(recreated.uiState.value.lastCheckedAtEpochMillis)
    }

    @Test
    fun navigationAndNotificationBackStack_routeUpdatesUnderMore() {
        assertFalse(AppDestination.Updates.isTopLevel())
        val mainSrc = File("src/main/java/com/getajob/tracker/ui/MainScreen.kt").readText()
        assertTrue(mainSrc.contains("onOpenUpdates = { backStack.add(AppDestination.Updates) }"))
        assertTrue(mainSrc.contains("entry<AppDestination.Updates>") && mainSrc.contains("onBack = popBack"))

        val notifBlock = mainSrc.substringAfter("OPEN_DEST_UPDATES ->").substringBefore("onOpenDestinationConsumed()")
        val homeIdx = notifBlock.indexOf("backStack.add(AppDestination.Home)")
        val moreIdx = notifBlock.indexOf("backStack.add(AppDestination.More)")
        val updIdx = notifBlock.indexOf("backStack.add(AppDestination.Updates)")
        assertTrue(homeIdx in 0 until moreIdx && moreIdx < updIdx)
    }

    @Test
    fun userFriendlyErrorFormatter_andUiSource_hideAllTechnicalMetadata() {
        val errors = listOf(
            "GitHub rate limit reached. Try again later." to "Too many checks",
            "SHA-256 mismatch — update rejected." to "couldn't be verified",
            "APK signature does not match the installed app." to "couldn't be verified",
            "Package ID mismatch (com.evil.app)." to "couldn't be verified",
            "APK size mismatch (expected 100 B, got 50 B)." to "couldn't be verified",
            "Unable to reach GitHub (UnknownHostException)." to "Couldn't connect",
            "Update v0.4.0 requires Android API 34+." to "isn't compatible",
            "Update check failed (HTTP 503)." to "Something went wrong"
        )
        for ((raw, expectedSnippet) in errors) {
            val friendly = formatUserFriendlyUpdateError(raw)
            assertTrue("Expected '$expectedSnippet' in '$friendly'", friendly.contains(expectedSnippet))
            for (bad in listOf("SHA-256", "versionCode", "com.evil", "Exception", "GitHub", "HTTP", "503", "api.")) {
                assertFalse("Must hide '$bad' in '$friendly'", friendly.contains(bad, ignoreCase = true))
            }
        }

        val screenSrc = File("src/main/java/com/getajob/tracker/ui/settings/UpdatesScreen.kt").readText()
        val uiSection = screenSrc.substringAfter("fun UpdatesScreenContent(")
        for (forbidden in listOf("versionCode", "packageName", "expectedSha256", "EXPECTED_SIGNER_SHA256", "WorkManager", "apkAssetName", "api.github.com", "SHA-256", "Color(0x")) {
            assertFalse("UpdatesScreen UI must not display or hardcode $forbidden", uiSection.contains(forbidden))
        }

        // Exact content order: Status Hero -> Version info -> Primary Action -> Safety Footer.
        val heroIdx = uiSection.indexOf("UpdatesStatusHeroCard(")
        val versionIdx = uiSection.indexOf("R.string.updates_version_section_title")
        val actionIdx = uiSection.indexOf("UpdatesPrimaryAction(")
        val footerIdx = uiSection.indexOf("R.string.updates_safety_footer")
        assertTrue(
            "Content order must be Hero -> Version info -> Primary Action -> Footer",
            heroIdx in 0 until versionIdx && versionIdx < actionIdx && actionIdx < footerIdx
        )
        assertTrue("Must reuse native AppPrimaryActionButton", screenSrc.contains("AppPrimaryActionButton("))

        // Concise non-duplicated hero titles across all states in strings.xml.
        val stringsXml = File("src/main/res/values/strings.xml").readText()
        val expectedStrings = mapOf(
            "updates_idle_heading" to "Ready to check",
            "updates_idle_body" to "Check whether a newer version is available.",
            "update_check_button" to "Check for updates",
            "updates_checking_heading" to "Checking for updates",
            "update_up_to_date_heading" to "You\\'re up to date",
            "updates_available_heading" to "A new version is available",
            "updates_downloading_heading" to "Downloading your update",
            "updates_ready_heading" to "Your update is ready",
            "update_check_failed_title" to "Couldn\\'t check for updates"
        )
        for ((name, expected) in expectedStrings) {
            val line = stringsXml.lines().firstOrNull { it.contains("name=\"$name\"") } ?: error("Missing string $name")
            assertTrue("Expected '$expected' in $line", line.contains(">$expected<"))
        }
        assertFalse(
            "Idle heading must not duplicate primary button wording",
            expectedStrings["updates_idle_heading"] == expectedStrings["update_check_button"]
        )
        for (name in listOf(
            "more_check_updates_sub",
            "updates_appbar_subtitle",
            "updates_idle_body",
            "updates_up_to_date_body",
            "updates_available_body",
            "updates_safety_footer",
            "updates_not_configured_body",
            "update_notification_default_summary"
        )) {
            val line = stringsXml.lines().firstOrNull { it.contains("name=\"$name\"") } ?: error("Missing string $name")
            for (bad in listOf("ARM64", "GitHub", "SHA-256", "versionCode", "WorkManager", "HTTP", ".apk")) {
                assertFalse("$name must not expose $bad", line.contains(bad, ignoreCase = true))
            }
        }
    }
}
