package com.getajob.tracker.data.update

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
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AppUpdateControllerTest {

    private fun release(
        version: String = "0.4.0",
        url: String = "https://github.com/example/getajob/releases/download/v$version/getajob-v$version-arm64-v8a-release.apk",
        checksumUrl: String? = "https://github.com/example/getajob/releases/download/v$version/SHA256SUMS.txt"
    ) = UpdateReleaseInfo(
        versionName = version,
        tagName = "v$version",
        releaseNotes = "Fixes and polish.",
        apkAssetName = "getajob-v$version-arm64-v8a-release.apk",
        apkDownloadUrl = url,
        apkSizeBytes = 9_000_000L,
        checksumDownloadUrl = checksumUrl,
        publishedAt = "2026-12-29",
        releasePageUrl = "https://github.com/example/getajob/releases/tag/v$version"
    )

    private fun fakeApk(name: String = "update_0.4.0_arm64.apk"): File =
        File.createTempFile(name, ".apk").apply { deleteOnExit() }

    @Test
    fun updateAvailable_showsNonBlockingBanner_dismissPersists_andResurfacesForNewerVersion() = runTest {
        val persisted = mutableListOf<String?>()
        var currentResult: UpdateCheckResult = UpdateCheckResult.UpdateAvailable(release("0.4.0"))
        val controller = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { currentResult },
            downloadAction = { _, _ -> Result.success(fakeApk()) },
            canInstallProvider = { true },
            persistDismissedVersion = { persisted += it },
            scope = TestScope(StandardTestDispatcher(testScheduler))
        )

        val job = controller.checkForUpdate(manual = true)
        assertNotNull(job)
        advanceUntilIdle()
        job?.join()

        assertTrue(controller.uiState.value.showBanner)
        assertFalse(controller.uiState.value.isMandatory)
        assertEquals("0.4.0", controller.uiState.value.availableRelease?.versionName)

        // Dismiss ("Later") hides banner & persists version while keeping release accessible in More.
        controller.dismissBannerForCurrentRelease()
        advanceUntilIdle()
        assertFalse(controller.uiState.value.showBanner)
        assertEquals(listOf<String?>("0.4.0"), persisted)
        assertEquals("0.4.0", controller.uiState.value.availableRelease?.versionName)

        // Re-checking the same 0.4.0 release stays dismissed.
        val job2 = controller.checkForUpdate(manual = false)
        advanceUntilIdle()
        job2?.join()
        assertFalse(controller.uiState.value.showBanner)

        // Syncing persisted dismissal across restart keeps 0.4.0 hidden.
        controller.syncDismissedVersion("0.4.0")
        assertFalse(controller.uiState.value.showBanner)

        // A strictly newer release (0.5.0) resurfaces the banner automatically.
        currentResult = UpdateCheckResult.UpdateAvailable(release("0.5.0"))
        val job3 = controller.checkForUpdate(manual = false)
        advanceUntilIdle()
        job3?.join()
        assertTrue(controller.uiState.value.showBanner)
        assertEquals("0.5.0", controller.uiState.value.availableRelease?.versionName)
    }

    @Test
    fun download_tracksProgress_notifies_preventsDuplicates_andResurfacesReadyBanner() = runTest {
        val gate = CompletableDeferred<Result<File>>()
        val downloadCalls = AtomicInteger(0)
        val progressEvents = mutableListOf<Pair<String, Int>>()
        val readyEvents = mutableListOf<String>()
        val cleared = AtomicInteger(0)
        val apk = fakeApk()
        val scope = TestScope(StandardTestDispatcher(testScheduler))

        val controller = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { UpdateCheckResult.UpdateAvailable(release("0.4.0")) },
            downloadAction = { _, onProgress ->
                downloadCalls.incrementAndGet()
                onProgress(15)
                onProgress(60)
                gate.await()
            },
            canInstallProvider = { true },
            initialDismissedVersion = "0.4.0",
            onDownloadProgressNotify = { ver, pct -> progressEvents += ver to pct },
            onDownloadReadyNotify = { ver -> readyEvents += ver },
            onClearProgressNotify = { cleared.incrementAndGet() },
            scope = scope
        )

        val checkJob = controller.checkForUpdate(manual = true)
        scope.testScheduler.advanceUntilIdle()
        checkJob?.join()
        assertFalse(controller.uiState.value.showBanner)

        assertTrue(controller.startDownload())
        assertFalse("Duplicate concurrent download must be rejected", controller.startDownload())
        scope.testScheduler.runCurrent()

        assertEquals(1, downloadCalls.get())
        assertTrue(controller.uiState.value.isDownloading)
        assertTrue("Active download must show compact banner", controller.uiState.value.showBanner)
        assertEquals(60, controller.uiState.value.downloadProgress)
        assertTrue(progressEvents.any { it == "0.4.0" to 0 })
        assertTrue(progressEvents.any { it == "0.4.0" to 60 })

        gate.complete(Result.success(apk))
        scope.testScheduler.advanceUntilIdle()

        assertFalse(controller.uiState.value.isDownloading)
        assertEquals(100, controller.uiState.value.downloadProgress)
        assertEquals(apk, controller.uiState.value.verifiedApk)
        assertTrue("Completed download started from More must surface Ready banner", controller.uiState.value.showBanner)
        assertEquals(1, cleared.get())
        assertEquals(listOf("0.4.0"), readyEvents)
    }

    @Test
    fun downloadFailure_andRetry_andUntrustedUrlRejection() = runTest {
        var attempt = 0
        val failures = mutableListOf<String>()
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val controller = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { UpdateCheckResult.UpdateAvailable(release("0.4.0")) },
            downloadAction = { _, _ ->
                attempt++
                if (attempt == 1) Result.failure(SecurityException("SHA-256 mismatch — update rejected."))
                else Result.success(fakeApk())
            },
            canInstallProvider = { true },
            onDownloadFailedNotify = { _, msg -> failures += msg },
            scope = scope
        )

        controller.checkForUpdate(manual = true)
        scope.testScheduler.advanceUntilIdle()

        assertTrue(controller.startDownload())
        scope.testScheduler.advanceUntilIdle()
        assertFalse(controller.uiState.value.isDownloading)
        assertNull(controller.uiState.value.verifiedApk)
        assertEquals("SHA-256 mismatch — update rejected.", controller.uiState.value.errorMessage)
        assertEquals(listOf("SHA-256 mismatch — update rejected."), failures)
        assertTrue(controller.uiState.value.showBanner)

        // Retry succeeds cleanly.
        assertTrue(controller.retryDownload())
        scope.testScheduler.advanceUntilIdle()
        assertNull(controller.uiState.value.errorMessage)
        assertNotNull(controller.uiState.value.verifiedApk)

        // Untrusted URL is rejected before download starts.
        val badController = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { UpdateCheckResult.UpdateAvailable(release("0.4.1", url = "https://evil.example.com/app.apk")) },
            downloadAction = { _, _ -> error("Must not download untrusted URL") },
            canInstallProvider = { true },
            scope = scope
        )
        badController.checkForUpdate(manual = true)
        scope.testScheduler.advanceUntilIdle()
        assertFalse(badController.startDownload())
        assertEquals("Untrusted update download URL.", badController.uiState.value.errorMessage)
    }

    @Test
    fun installHandoff_handlesPermissionSettings_installerLaunch_andDuplicateGuard() = runTest {
        var canInstall = false
        val settingsLaunches = AtomicInteger(0)
        val installerLaunches = AtomicInteger(0)
        val scope = TestScope(StandardTestDispatcher(testScheduler))

        val controller = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { UpdateCheckResult.UpdateAvailable(release("0.4.0")) },
            downloadAction = { _, _ -> Result.success(fakeApk()) },
            canInstallProvider = { canInstall },
            launchInstaller = {
                installerLaunches.incrementAndGet()
                Result.success(Unit)
            },
            launchPermissionSettings = {
                settingsLaunches.incrementAndGet()
                Result.success(Unit)
            },
            scope = scope
        )

        controller.checkForUpdate(manual = true)
        scope.testScheduler.advanceUntilIdle()
        controller.startDownload()
        scope.testScheduler.advanceUntilIdle()

        assertTrue(controller.uiState.value.needsInstallPermission)
        assertEquals(InstallHandoffOutcome.NeedsPermissionSettings, controller.requestInstall())
        assertEquals(1, settingsLaunches.get())
        assertEquals(0, installerLaunches.get())

        // User grants unknown-apps permission and returns (ON_RESUME).
        canInstall = true
        controller.refreshInstallPermissionState()
        assertFalse(controller.uiState.value.needsInstallPermission)

        // First install tap launches Android installer; second rapid tap is blocked.
        assertEquals(InstallHandoffOutcome.LaunchedInstaller, controller.requestInstall())
        assertTrue(controller.requestInstall() is InstallHandoffOutcome.Blocked)
        assertEquals(1, installerLaunches.get())

        // Cancelling installer & returning clears isInstalling so user can retry.
        controller.refreshInstallPermissionState()
        assertEquals(InstallHandoffOutcome.LaunchedInstaller, controller.requestInstall())
        assertEquals(2, installerLaunches.get())
    }

    @Test
    fun missingConfig_andInvalidReleaseMetadata_handledGracefully() = runTest {
        val scope = TestScope(StandardTestDispatcher(testScheduler))
        val unconfigured = AppUpdateController(
            isConfiguredProvider = { false },
            checkAction = { UpdateCheckResult.NotConfigured },
            downloadAction = { _, _ -> error("Must not run") },
            canInstallProvider = { true },
            scope = scope
        )
        unconfigured.checkForUpdate(manual = true)
        scope.testScheduler.advanceUntilIdle()
        assertFalse(unconfigured.uiState.value.isConfigured)
        assertFalse(unconfigured.uiState.value.showBanner)
        assertEquals(UpdateCheckResult.NotConfigured, unconfigured.uiState.value.checkResult)
        assertEquals("Update source is not configured for this build.", unconfigured.uiState.value.errorMessage)

        // Draft, prerelease, missing ARM64, and missing SHA256SUMS.txt checks.
        val draft = GitHubUpdateValidator.evaluateRelease(
            GitHubReleaseDto(tagName = "v0.4.0", draft = true),
            "0.3.0"
        )
        assertTrue(draft is UpdateCheckResult.UpToDate)

        val prerelease = GitHubUpdateValidator.evaluateRelease(
            GitHubReleaseDto(tagName = "v0.4.0-rc1", prerelease = true),
            "0.3.0"
        )
        assertTrue(prerelease is UpdateCheckResult.UpToDate)

        val missingApk = GitHubUpdateValidator.evaluateRelease(
            GitHubReleaseDto(tagName = "v0.4.0", assets = emptyList()),
            "0.3.0"
        )
        assertTrue(missingApk is UpdateCheckResult.Error)

        val missingSha = GitHubUpdateValidator.evaluateRelease(
            GitHubReleaseDto(
                tagName = "v0.4.0",
                assets = listOf(
                    GitHubAssetDto(
                        name = "getajob-v0.4.0-arm64-v8a-release.apk",
                        size = 9_000_000L,
                        browserDownloadUrl = "https://github.com/example/getajob/releases/download/v0.4.0/getajob-v0.4.0-arm64-v8a-release.apk"
                    )
                )
            ),
            "0.3.0"
        )
        assertTrue(missingSha is UpdateCheckResult.UpdateAvailable)
        assertNull((missingSha as UpdateCheckResult.UpdateAvailable).release.checksumDownloadUrl)
        // AppUpdateController must refuse to download any release missing SHA256SUMS.txt.
        val noShaController = AppUpdateController(
            isConfiguredProvider = { true },
            checkAction = { missingSha },
            downloadAction = { _, _ -> error("Must not download release without SHA256SUMS.txt") },
            canInstallProvider = { true },
            scope = scope
        )
        noShaController.checkForUpdate(manual = true)
        scope.testScheduler.advanceUntilIdle()
        assertFalse(noShaController.startDownload())
        assertEquals(
            "Release is missing integrity manifest (release-manifest.json or SHA256SUMS.txt).",
            noShaController.uiState.value.errorMessage
        )
    }

    @Test
    fun mandatoryFlag_preventsDismissal() = runTest {
        val state = AppUpdateUiState(
            isConfigured = true,
            availableRelease = release("0.4.0"),
            dismissedVersion = "0.4.0",
            isMandatory = true
        )
        assertTrue("Mandatory update must stay visible even if dismissed", state.showBanner)
    }
}
