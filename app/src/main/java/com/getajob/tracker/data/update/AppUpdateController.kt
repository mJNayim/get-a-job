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
    val failureStage: UpdateFailureStage? = null,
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
    private val lastCheckEpochProvider: suspend () -> Long? = { null },
    private val recordCheckEpoch: suspend (Long) -> Unit = {},
    private val isNetworkAvailableProvider: () -> Boolean = { true },
    private val onNewReleaseDetected: suspend (UpdateReleaseInfo) -> Unit = {},
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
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
    @Volatile
    private var lastAttemptedEpochMillis: Long = 0L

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

    /**
     * Non-blocking foreground update check invoked on app open, resume, or explicit feed refresh.
     * Shares throttling (`lastBackgroundUpdateCheckAt`), single-flight protection, and notification
     * deduplication with [com.getajob.tracker.worker.AppUpdateWorker].
     */
    fun checkForUpdateIfDue(
        minIntervalMillis: Long = DEFAULT_FOREGROUND_CHECK_INTERVAL_MILLIS,
        source: String = "foreground"
    ): Job? {
        if (!isConfiguredProvider()) return null
        if (!isNetworkAvailableProvider()) return null
        val now = clockMillis()
        if (lastAttemptedEpochMillis > 0L && now >= lastAttemptedEpochMillis &&
            (now - lastAttemptedEpochMillis) < FOREGROUND_ATTEMPT_COOLDOWN_MILLIS
        ) {
            return null
        }
        if (!checkingGuard.compareAndSet(false, true)) return null
        lastAttemptedEpochMillis = now
        return scope.launch {
            try {
                val lastCheck = lastCheckEpochProvider()
                val due = com.getajob.tracker.worker.AppUpdateWorker.shouldRunImmediateCheck(
                    lastCheckAtEpochMillis = lastCheck,
                    nowEpochMillis = now,
                    force = false,
                    minIntervalMillis = minIntervalMillis
                )
                if (!due) return@launch
                performCheckInternal(manual = false, source = source)
            } finally {
                checkingGuard.set(false)
            }
        }
    }

    fun checkForUpdate(manual: Boolean = false): Job? {
        if (!checkingGuard.compareAndSet(false, true)) return null
        lastAttemptedEpochMillis = clockMillis()
        val configured = isConfiguredProvider()
        _uiState.value = _uiState.value.copy(
            isConfigured = configured,
            isChecking = true,
            errorMessage = if (manual) null else _uiState.value.errorMessage,
            failureStage = if (manual) null else _uiState.value.failureStage
        )
        return scope.launch {
            try {
                performCheckInternal(manual = manual, source = if (manual) "manual" else "foreground")
            } finally {
                checkingGuard.set(false)
            }
        }
    }

    private suspend fun performCheckInternal(manual: Boolean, source: String) {
        val configured = isConfiguredProvider()
        _uiState.value = _uiState.value.copy(
            isConfigured = configured,
            isChecking = true,
            errorMessage = if (manual) null else _uiState.value.errorMessage,
            failureStage = if (manual) null else _uiState.value.failureStage
        )
        val res = checkAction()
        val cur = _uiState.value
        val now = clockMillis()
        when (res) {
            is UpdateCheckResult.UpdateAvailable -> {
                runCatching { recordCheckEpoch(now) }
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
                    lastCheckedAtEpochMillis = now,
                    errorMessage = null,
                    failureStage = null
                )
                // Shared notification coordinator (respects permission, channel, and dedupe).
                runCatching { onNewReleaseDetected(rel) }
            }
            is UpdateCheckResult.UpToDate -> {
                runCatching { recordCheckEpoch(now) }
                _uiState.value = cur.copy(
                    isConfigured = true,
                    isChecking = false,
                    checkResult = res,
                    availableRelease = null,
                    verifiedApk = null,
                    needsInstallPermission = false,
                    lastCheckedAtEpochMillis = now,
                    errorMessage = null,
                    failureStage = null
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
                    errorMessage = if (manual) "Update source is not configured for this build." else null,
                    failureStage = if (manual) UpdateFailureStage.CHECK else null
                )
            }
            is UpdateCheckResult.Error -> {
                _uiState.value = cur.copy(
                    isChecking = false,
                    checkResult = res,
                    errorMessage = if (manual) res.message else cur.errorMessage,
                    failureStage = if (manual) UpdateFailureStage.CHECK else cur.failureStage
                )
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
            errorMessage = null,
            failureStage = null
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
                        failureStage = null,
                        // Re-surface compact Ready banner if user dismissed before starting from More.
                        dismissedVersion = if (_uiState.value.dismissedVersion == release.versionName) null else _uiState.value.dismissedVersion
                    )
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) throw err
                    val stage = (err as? UpdateFlowException)?.stage ?: UpdateFailureStage.DOWNLOAD
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "Update download failed."
                    onClearProgressNotify()
                    onDownloadFailedNotify(release.versionName, msg)
                    _uiState.value = _uiState.value.copy(
                        isDownloading = false,
                        downloadProgress = 0,
                        verifiedApk = null,
                        needsInstallPermission = false,
                        errorMessage = msg,
                        failureStage = stage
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
                    _uiState.value = _uiState.value.copy(
                        errorMessage = launched.exceptionOrNull()?.message ?: "Unable to open install settings.",
                        failureStage = UpdateFailureStage.INSTALL
                    )
                    InstallHandoffOutcome.Blocked("Unable to open install settings.")
                }
            } else {
                _uiState.value = _uiState.value.copy(needsInstallPermission = false, isInstalling = true, errorMessage = null, failureStage = null)
                val launched = launchInstaller(apk)
                if (launched.isSuccess) {
                    InstallHandoffOutcome.LaunchedInstaller
                } else {
                    val reason = launched.exceptionOrNull()?.message ?: "Unable to launch package installer."
                    _uiState.value = _uiState.value.copy(
                        isInstalling = false,
                        errorMessage = reason,
                        failureStage = UpdateFailureStage.INSTALL
                    )
                    InstallHandoffOutcome.Blocked(reason)
                }
            }
        } finally {
            installGuard.set(false)
        }
    }

    companion object {
        const val DEFAULT_FOREGROUND_CHECK_INTERVAL_MILLIS = 6L * 60L * 60L * 1000L
        const val FOREGROUND_ATTEMPT_COOLDOWN_MILLIS = 60L * 1000L

        fun create(
            context: Context,
            updateManager: GitHubUpdateManager,
            updateNotifier: com.getajob.tracker.worker.UpdateNotifier,
            persistDismissedVersion: suspend (String?) -> Unit,
            lastCheckEpochProvider: suspend () -> Long? = { null },
            recordCheckEpoch: suspend (Long) -> Unit = {},
            isNetworkAvailableProvider: () -> Boolean = { true },
            onNewReleaseDetected: suspend (UpdateReleaseInfo) -> Unit = {}
        ): AppUpdateController {
            val appContext = context.applicationContext
            return AppUpdateController(
                isConfiguredProvider = { updateManager.isConfigured() },
                checkAction = { updateManager.checkForUpdate() },
                downloadAction = { release, onProgress -> updateManager.downloadAndVerifyUpdate(release, onProgress) },
                canInstallProvider = { updateManager.canRequestPackageInstalls() },
                persistDismissedVersion = persistDismissedVersion,
                lastCheckEpochProvider = lastCheckEpochProvider,
                recordCheckEpoch = recordCheckEpoch,
                isNetworkAvailableProvider = isNetworkAvailableProvider,
                onNewReleaseDetected = onNewReleaseDetected,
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
