package com.getajob.tracker.data.update

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class AppUpdateUiState(
    val isConfigured: Boolean = false,
    val isChecking: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadProgress: Int = 0,
    val availableRelease: UpdateReleaseInfo? = null,
    val dismissedVersion: String? = null,
    val verifiedApk: File? = null,
    val needsInstallPermission: Boolean = false,
    val errorMessage: String? = null,
    val checkResult: UpdateCheckResult? = null,
    val lastCheckedAtEpochMillis: Long? = null,
    val isInstalling: Boolean = false,
    val isMandatory: Boolean = false
) {
    /**
     * Latest version name learned from a successful check, or null when not yet known.
     * Never implies the app is up to date before a check completes.
     */
    val latestKnownVersionName: String?
        get() = availableRelease?.versionName
            ?: (checkResult as? UpdateCheckResult.UpToDate)?.currentVersion

    /**
     * True when the compact non-blocking banner should appear on top-level screens:
     * - Update available and not dismissed (unless policy explicitly marks it mandatory), OR
     * - Active background download in progress, OR
     * - Verified APK ready to install and not dismissed, OR
     * - Download failed while user has not dismissed the failure notice.
     */
    val showBanner: Boolean
        get() {
            if (isDownloading) return true
            val rel = availableRelease ?: return false
            val isDismissedForVersion = !isMandatory &&
                !dismissedVersion.isNullOrBlank() &&
                GitHubUpdateValidator.compareVersions(rel.versionName, dismissedVersion) <= 0
            if (verifiedApk != null) return !isDismissedForVersion
            if (!errorMessage.isNullOrBlank()) return !isDismissedForVersion
            return !isDismissedForVersion
        }
}

sealed interface InstallHandoffOutcome {
    data object LaunchedInstaller : InstallHandoffOutcome
    data object NeedsPermissionSettings : InstallHandoffOutcome
    data class Blocked(val reason: String) : InstallHandoffOutcome
}

/**
 * App-scoped, non-blocking update coordinator keeping downloads safe across navigation changes.
 *
 * Guarantees:
 * - Zero duplicate concurrent checks or downloads.
 * - Background-safe download scope (`SupervisorJob + Dispatchers.IO`) survives leaving screens.
 * - Dismissing ("Later") persists the dismissed version while keeping updates accessible from More.
 * - Never forces updates unless explicitly marked mandatory.
 * - Validates APK SHA-256, package ID, versionCode, and signer via [GitHubUpdateManager].
 */
class AppUpdateController(
    private val isConfiguredProvider: () -> Boolean,
    private val checkAction: suspend () -> UpdateCheckResult,
    private val downloadAction: suspend (UpdateReleaseInfo, (Int) -> Unit) -> Result<File>,
    private val canInstallProvider: () -> Boolean,
    private val initialDismissedVersion: String? = null,
    private val persistDismissedVersion: suspend (String?) -> Unit = {},
    private val onDownloadProgressNotify: (version: String, percent: Int) -> Unit = { _, _ -> },
    private val onDownloadReadyNotify: (version: String) -> Unit = {},
    private val onDownloadFailedNotify: (version: String, reason: String) -> Unit = { _, _ -> },
    private val onClearProgressNotify: () -> Unit = {},
    private val onCancelCleanup: () -> Unit = {},
    private val launchInstaller: (File) -> Result<Unit> = { Result.failure(IllegalStateException("Installer unavailable")) },
    private val launchPermissionSettings: () -> Result<Unit> = { Result.failure(IllegalStateException("Settings unavailable")) },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val _uiState = MutableStateFlow(
        AppUpdateUiState(
            isConfigured = isConfiguredProvider(),
            dismissedVersion = initialDismissedVersion
        )
    )
    val uiState: StateFlow<AppUpdateUiState> = _uiState.asStateFlow()

    private val checkingGuard = AtomicBoolean(false)
    private val downloadingGuard = AtomicBoolean(false)
    private val installGuard = AtomicBoolean(false)
    private var activeDownloadJob: Job? = null

    fun syncDismissedVersion(version: String?) {
        val current = _uiState.value
        if (current.dismissedVersion != version) {
            _uiState.value = current.copy(dismissedVersion = version)
        }
    }

    fun refreshInstallPermissionState() {
        val ready = _uiState.value.verifiedApk != null
        val canInstall = canInstallProvider()
        _uiState.value = _uiState.value.copy(
            needsInstallPermission = ready && !canInstall,
            isInstalling = false
        )
        installGuard.set(false)
    }

    fun checkForUpdate(manual: Boolean = false): Job? {
        if (!checkingGuard.compareAndSet(false, true)) return null
        val configured = isConfiguredProvider()
        _uiState.value = _uiState.value.copy(
            isConfigured = configured,
            isChecking = true,
            errorMessage = if (manual) null else _uiState.value.errorMessage
        )
        return scope.launch {
            try {
                val res = checkAction()
                val cur = _uiState.value
                when (res) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        val rel = res.release
                        val keepApk = cur.verifiedApk?.takeIf {
                            cur.availableRelease?.versionName == rel.versionName && it.exists()
                        }
                        _uiState.value = cur.copy(
                            isConfigured = true,
                            isChecking = false,
                            checkResult = res,
                            availableRelease = rel,
                            verifiedApk = keepApk,
                            needsInstallPermission = keepApk != null && !canInstallProvider(),
                            lastCheckedAtEpochMillis = System.currentTimeMillis(),
                            errorMessage = null
                        )
                    }
                    is UpdateCheckResult.UpToDate -> {
                        _uiState.value = cur.copy(
                            isConfigured = true,
                            isChecking = false,
                            checkResult = res,
                            availableRelease = null,
                            verifiedApk = null,
                            needsInstallPermission = false,
                            lastCheckedAtEpochMillis = System.currentTimeMillis(),
                            errorMessage = null
                        )
                    }
                    UpdateCheckResult.NotConfigured -> {
                        _uiState.value = cur.copy(
                            isConfigured = false,
                            isChecking = false,
                            checkResult = res,
                            availableRelease = null,
                            verifiedApk = null,
                            needsInstallPermission = false,
                            errorMessage = if (manual) "Update source is not configured for this build." else null
                        )
                    }
                    is UpdateCheckResult.Error -> {
                        _uiState.value = cur.copy(
                            isChecking = false,
                            checkResult = res,
                            errorMessage = if (manual) res.message else cur.errorMessage
                        )
                    }
                }
            } finally {
                checkingGuard.set(false)
            }
        }
    }

    /** Dismisses the compact banner for the active release version; stays accessible in More. */
    fun dismissBannerForCurrentRelease() {
        val cur = _uiState.value
        if (cur.isMandatory) return
        val version = cur.availableRelease?.versionName ?: return
        _uiState.value = cur.copy(dismissedVersion = version)
        scope.launch { persistDismissedVersion(version) }
    }

    /**
     * Starts downloading and verifying the available release APK on the app-scoped coroutine.
     * Rejects duplicate concurrent downloads immediately.
     */
    fun startDownload(): Boolean {
        val release = _uiState.value.availableRelease ?: return false
        if (!GitHubUpdateValidator.isTrustedDownloadUrl(release.apkDownloadUrl)) {
            _uiState.value = _uiState.value.copy(errorMessage = "Untrusted update download URL.")
            return false
        }
        val hasManifestSha = !release.expectedSha256.isNullOrBlank()
        val checksumUrl = release.checksumDownloadUrl
        val hasChecksumFile = !checksumUrl.isNullOrBlank() && GitHubUpdateValidator.isTrustedDownloadUrl(checksumUrl)
        if (!hasManifestSha && !hasChecksumFile) {
            _uiState.value = _uiState.value.copy(errorMessage = "Release is missing integrity manifest (release-manifest.json or SHA256SUMS.txt).")
            return false
        }
        if (!downloadingGuard.compareAndSet(false, true)) return false

        _uiState.value = _uiState.value.copy(
            isDownloading = true,
            downloadProgress = 0,
            verifiedApk = null,
            needsInstallPermission = false,
            errorMessage = null
        )
        onDownloadProgressNotify(release.versionName, 0)

        activeDownloadJob = scope.launch {
            try {
                var lastNotifiedPct = -1
                val result = downloadAction(release) { pct ->
                    val clamped = pct.coerceIn(0, 100)
                    _uiState.value = _uiState.value.copy(downloadProgress = clamped)
                    if (clamped - lastNotifiedPct >= 5 || clamped == 100) {
                        lastNotifiedPct = clamped
                        onDownloadProgressNotify(release.versionName, clamped)
                    }
                }
                result.onSuccess { apkFile ->
                    val canInstall = canInstallProvider()
                    onClearProgressNotify()
                    onDownloadReadyNotify(release.versionName)
                    _uiState.value = _uiState.value.copy(
                        isDownloading = false,
                        downloadProgress = 100,
                        verifiedApk = apkFile,
                        needsInstallPermission = !canInstall,
                        errorMessage = null,
                        // Re-surface compact Ready banner if user dismissed before starting from More.
                        dismissedVersion = if (_uiState.value.dismissedVersion == release.versionName) null else _uiState.value.dismissedVersion
                    )
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "Update download failed."
                    onClearProgressNotify()
                    onDownloadFailedNotify(release.versionName, msg)
                    _uiState.value = _uiState.value.copy(
                        isDownloading = false,
                        downloadProgress = 0,
                        verifiedApk = null,
                        needsInstallPermission = false,
                        errorMessage = msg
                    )
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                onClearProgressNotify()
                runCatching { onCancelCleanup() }
                _uiState.value = _uiState.value.copy(
                    isDownloading = false,
                    downloadProgress = 0,
                    verifiedApk = null,
                    needsInstallPermission = false,
                    errorMessage = null
                )
            } finally {
                downloadingGuard.set(false)
            }
        }
        return true
    }

    fun cancelDownload() {
        val job = activeDownloadJob ?: return
        if (!_uiState.value.isDownloading) return
        activeDownloadJob = null
        job.cancel()
        onClearProgressNotify()
        runCatching { onCancelCleanup() }
        _uiState.value = _uiState.value.copy(
            isDownloading = false,
            downloadProgress = 0,
            verifiedApk = null,
            needsInstallPermission = false,
            errorMessage = null
        )
    }

    fun retryDownload(): Boolean = startDownload()

    /**
     * Hands off a verified APK to Android's standard Package Installer (or Unknown Apps settings
     * if permission is missing). Blocks duplicate concurrent launches and never installs silently.
     */
    fun requestInstall(): InstallHandoffOutcome {
        val apk = _uiState.value.verifiedApk
            ?: return InstallHandoffOutcome.Blocked("No verified update APK is ready to install.")
        if (_uiState.value.isDownloading) {
            return InstallHandoffOutcome.Blocked("Update download is still in progress.")
        }
        if (_uiState.value.isInstalling) {
            return InstallHandoffOutcome.Blocked("Installation approval screen is already opening.")
        }
        if (!installGuard.compareAndSet(false, true)) {
            return InstallHandoffOutcome.Blocked("Installation approval screen is already opening.")
        }
        return try {
            if (!canInstallProvider()) {
                _uiState.value = _uiState.value.copy(needsInstallPermission = true, isInstalling = false)
                val launched = launchPermissionSettings()
                if (launched.isSuccess) {
                    InstallHandoffOutcome.NeedsPermissionSettings
                } else {
                    _uiState.value = _uiState.value.copy(errorMessage = launched.exceptionOrNull()?.message ?: "Unable to open install settings.")
                    InstallHandoffOutcome.Blocked("Unable to open install settings.")
                }
            } else {
                _uiState.value = _uiState.value.copy(needsInstallPermission = false, isInstalling = true)
                val launched = launchInstaller(apk)
                if (launched.isSuccess) {
                    InstallHandoffOutcome.LaunchedInstaller
                } else {
                    val reason = launched.exceptionOrNull()?.message ?: "Unable to launch package installer."
                    _uiState.value = _uiState.value.copy(isInstalling = false, errorMessage = reason)
                    InstallHandoffOutcome.Blocked(reason)
                }
            }
        } finally {
            installGuard.set(false)
        }
    }

    companion object {
        fun create(
            context: Context,
            updateManager: GitHubUpdateManager,
            updateNotifier: com.getajob.tracker.worker.UpdateNotifier,
            persistDismissedVersion: suspend (String?) -> Unit
        ): AppUpdateController {
            val appContext = context.applicationContext
            return AppUpdateController(
                isConfiguredProvider = { updateManager.isConfigured() },
                checkAction = { updateManager.checkForUpdate() },
                downloadAction = { release, onProgress -> updateManager.downloadAndVerifyUpdate(release, onProgress) },
                canInstallProvider = { updateManager.canRequestPackageInstalls() },
                persistDismissedVersion = persistDismissedVersion,
                onDownloadProgressNotify = { ver, pct -> updateNotifier.showDownloadProgress(ver, pct) },
                onDownloadReadyNotify = { ver -> updateNotifier.showDownloadReady(ver) },
                onDownloadFailedNotify = { ver, reason -> updateNotifier.showDownloadFailed(ver, reason) },
                onClearProgressNotify = { updateNotifier.cancelDownloadNotification() },
                onCancelCleanup = { updateManager.cleanupStaleUpdates() },
                launchInstaller = { apk ->
                    runCatching { appContext.startActivity(updateManager.createInstallIntent(apk)) }
                },
                launchPermissionSettings = {
                    runCatching { appContext.startActivity(updateManager.createUnknownAppsSettingsIntent()) }
                }
            )
        }
    }
}
