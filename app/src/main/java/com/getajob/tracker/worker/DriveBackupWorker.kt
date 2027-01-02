package com.getajob.tracker.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.DriveAuthOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.util.concurrent.TimeUnit

data class DriveBackupProgressUi(
    val isRunning: Boolean = false,
    val percent: Int = 0,
    val phase: String = "",
    val filesDone: Int = 0,
    val totalFiles: Int = 0,
    val bytesUploaded: Long = 0L
)

/**
 * Supported automatic Google Drive backup intervals backed by WorkManager unique periodic work.
 */
enum class DriveBackupFrequency(
    val label: String,
    val intervalHours: Long?
) {
    DAILY("Daily", 24L),
    EVERY_3_DAYS("Every 3 days", 72L),
    WEEKLY("Weekly", 168L),
    MANUAL_ONLY("Manual only", null);

    companion object {
        fun fromStored(raw: String?): DriveBackupFrequency =
            entries.firstOrNull { it.name == raw } ?: DAILY
    }
}

/**
 * Duplicate-safe scheduler for incremental Google Drive `GAJD5` backups.
 *
 * - Runs both manual `Backup Now` and initial post-connect backups inside WorkManager so work
 *   continues safely when the user navigates away or closes the Backup screen.
 * - Respects `allowBackupsOverMobileData` without ever changing the user's preference.
 * - Emits truthful progress via WorkManager `setProgress` and [BackupProgressNotifier].
 */
class DriveBackupScheduler(
    private val context: Context,
    private val settingsRepository: SettingsRepository
) {
    private val appContext = context.applicationContext

    suspend fun rescheduleFromSettings(nowMillis: Long = System.currentTimeMillis()): Long? {
        val s = settingsRepository.getSettings()
        val wm = WorkManager.getInstance(appContext)
        val intervalHours = s.autoBackupFrequency.intervalHours

        if (!s.autoBackupEnabled || !s.driveConnected || s.driveNeedsReconnect || intervalHours == null) {
            wm.cancelUniqueWork(UNIQUE_PERIODIC_BACKUP_WORK)
            wm.cancelUniqueWork(UNIQUE_INITIAL_BACKUP_WORK)
            settingsRepository.setNextAutoBackupAt(null)
            return null
        }

        val networkType = if (s.allowBackupsOverMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
        val req = PeriodicWorkRequestBuilder<DriveAutoBackupWorker>(intervalHours, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build()
            )
            .setInitialDelay(intervalHours, TimeUnit.HOURS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.MINUTES)
            .build()

        wm.enqueueUniquePeriodicWork(
            UNIQUE_PERIODIC_BACKUP_WORK,
            ExistingPeriodicWorkPolicy.UPDATE,
            req
        )
        val nextAt = nowMillis + TimeUnit.HOURS.toMillis(intervalHours)
        settingsRepository.setNextAutoBackupAt(nextAt)
        return nextAt
    }

    /**
     * Enqueues a one-time initial full backup after Google account connection, respecting the
     * user's existing Wi-Fi / mobile-data setting. Duplicate-safe via [ExistingWorkPolicy.KEEP].
     */
    suspend fun enqueueInitialBackupIfEligible(forceFull: Boolean = true) {
        val s = settingsRepository.getSettings()
        if (!s.driveConnected || s.driveNeedsReconnect || !s.autoBackupEnabled) return
        val networkType = if (s.allowBackupsOverMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
        val req = OneTimeWorkRequestBuilder<DriveAutoBackupWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.MINUTES)
            .setInputData(
                workDataOf(
                    KEY_ALLOW_ONE_TIME_MOBILE to s.allowBackupsOverMobileData,
                    KEY_FORCE_FULL to forceFull,
                    KEY_IS_MANUAL to false
                )
            )
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            UNIQUE_INITIAL_BACKUP_WORK,
            ExistingWorkPolicy.KEEP,
            req
        )
    }

    /**
     * Runs manual `Backup Now` inside WorkManager (`ExistingWorkPolicy.KEEP` prevents duplicate
     * simultaneous backups and survives navigating away from the Backup screen).
     */
    fun enqueueManualBackupNow(allowMobileData: Boolean = false, forceFull: Boolean = false) {
        val networkType = if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
        val req = OneTimeWorkRequestBuilder<DriveAutoBackupWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10L, TimeUnit.MINUTES)
            .setInputData(
                workDataOf(
                    KEY_ALLOW_ONE_TIME_MOBILE to allowMobileData,
                    KEY_FORCE_FULL to forceFull,
                    KEY_IS_MANUAL to true
                )
            )
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            UNIQUE_MANUAL_BACKUP_WORK,
            ExistingWorkPolicy.KEEP,
            req
        )
    }

    fun observeActiveBackupProgress(): Flow<DriveBackupProgressUi> {
        val wm = WorkManager.getInstance(appContext)
        return combine(
            wm.getWorkInfosForUniqueWorkFlow(UNIQUE_MANUAL_BACKUP_WORK),
            wm.getWorkInfosForUniqueWorkFlow(UNIQUE_INITIAL_BACKUP_WORK),
            wm.getWorkInfosForUniqueWorkFlow(UNIQUE_PERIODIC_BACKUP_WORK)
        ) { manual, initial, periodic ->
            val active = (manual + initial + periodic).firstOrNull {
                it.state == WorkInfo.State.RUNNING
            } ?: return@combine DriveBackupProgressUi(isRunning = false)
            DriveBackupProgressUi(
                isRunning = true,
                percent = active.progress.getInt(KEY_PROGRESS_PERCENT, 0).coerceIn(0, 100),
                phase = active.progress.getString(KEY_PROGRESS_PHASE).orEmpty().ifBlank { "Preparing backup" },
                filesDone = active.progress.getInt(KEY_PROGRESS_FILES_DONE, 0),
                totalFiles = active.progress.getInt(KEY_PROGRESS_TOTAL_FILES, 0),
                bytesUploaded = active.progress.getLong(KEY_PROGRESS_BYTES, 0L)
            )
        }
    }

    fun cancelAllOnDisconnect() {
        val wm = WorkManager.getInstance(appContext)
        wm.cancelUniqueWork(UNIQUE_PERIODIC_BACKUP_WORK)
        wm.cancelUniqueWork(UNIQUE_INITIAL_BACKUP_WORK)
        wm.cancelUniqueWork(UNIQUE_MANUAL_BACKUP_WORK)
    }

    companion object {
        const val UNIQUE_PERIODIC_BACKUP_WORK = "drive_auto_backup_periodic"
        const val UNIQUE_INITIAL_BACKUP_WORK = "drive_auto_backup_initial"
        const val UNIQUE_MANUAL_BACKUP_WORK = "drive_auto_backup_manual"
        const val KEY_ALLOW_ONE_TIME_MOBILE = "allow_one_time_mobile"
        const val KEY_FORCE_FULL = "force_full"
        const val KEY_IS_MANUAL = "is_manual"

        const val KEY_PROGRESS_PERCENT = "progress_percent"
        const val KEY_PROGRESS_PHASE = "progress_phase"
        const val KEY_PROGRESS_FILES_DONE = "progress_files_done"
        const val KEY_PROGRESS_TOTAL_FILES = "progress_total_files"
        const val KEY_PROGRESS_BYTES = "progress_bytes"

        fun computeNextRunEpochMillis(
            enabled: Boolean,
            driveConnected: Boolean,
            driveNeedsReconnect: Boolean,
            frequency: DriveBackupFrequency,
            nowMillis: Long
        ): Long? {
            if (!enabled || !driveConnected || driveNeedsReconnect) return null
            val hours = frequency.intervalHours ?: return null
            return nowMillis + TimeUnit.HOURS.toMillis(hours)
        }
    }
}

class DriveAutoBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? GetAJobApp ?: return Result.success()
        val settingsRepo = app.container.settingsRepository
        val notifier = app.container.backupProgressNotifier
        val settings = settingsRepo.getSettings()
        if (!settings.driveConnected || settings.driveNeedsReconnect) {
            settingsRepo.setLastBackupStatus("Drive not connected")
            return Result.success()
        }

        val oneTimeConfirmed = inputData.getBoolean(DriveBackupScheduler.KEY_ALLOW_ONE_TIME_MOBILE, false)
        val forceFull = inputData.getBoolean(DriveBackupScheduler.KEY_FORCE_FULL, false)
        val isManual = inputData.getBoolean(DriveBackupScheduler.KEY_IS_MANUAL, false)

        val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(applicationContext)
        val decision = com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateBackup(
            network = net,
            allowBackupsOverMobileData = settings.allowBackupsOverMobileData,
            isManualAction = isManual,
            userConfirmedOnce = oneTimeConfirmed
        )
        when (decision) {
            com.getajob.tracker.data.prefs.NetworkTransferDecision.BLOCKED_UNMETERED_ONLY -> {
                settingsRepo.setLastBackupStatus("Waiting for unmetered Wi-Fi")
                return Result.retry()
            }
            com.getajob.tracker.data.prefs.NetworkTransferDecision.BLOCKED_DATA_SAVER -> {
                settingsRepo.setLastBackupStatus("Paused by Data Saver")
                return Result.retry()
            }
            com.getajob.tracker.data.prefs.NetworkTransferDecision.OFFLINE -> {
                settingsRepo.setLastBackupStatus("Waiting for internet connection")
                return Result.retry()
            }
            else -> Unit
        }

        suspend fun emitProgress(
            percent: Int,
            phase: String,
            filesDone: Int = 0,
            totalFiles: Int = 0,
            bytesUploaded: Long = 0L
        ) {
            setProgress(
                workDataOf(
                    DriveBackupScheduler.KEY_PROGRESS_PERCENT to percent.coerceIn(0, 100),
                    DriveBackupScheduler.KEY_PROGRESS_PHASE to phase,
                    DriveBackupScheduler.KEY_PROGRESS_FILES_DONE to filesDone,
                    DriveBackupScheduler.KEY_PROGRESS_TOTAL_FILES to totalFiles,
                    DriveBackupScheduler.KEY_PROGRESS_BYTES to bytesUploaded
                )
            )
            val detail = if (totalFiles > 0) "$filesDone of $totalFiles files" else null
            notifier.showProgress(percent, phase, detail)
        }

        emitProgress(5, "Preparing backup")

        val auth = app.container.driveAuthManager.requestAuthorization(includeAppDataScope = false)
        if (auth !is DriveAuthOutcome.Authorized) {
            val msg = "Reconnect Google Drive to back up"
            settingsRepo.setLastBackupStatus(msg)
            notifier.showFailed(msg)
            return Result.failure()
        }
        val accountEmail = auth.accountEmail?.takeIf { it.isNotBlank() }
            ?: settings.driveAccountEmail?.takeIf { it.isNotBlank() }
        if (accountEmail == null) {
            val msg = "Google account identity unavailable"
            settingsRepo.setLastBackupStatus(msg)
            notifier.showFailed(msg)
            return Result.failure()
        }

        val drive = app.container.driveApiClient
        return try {
            val payload = com.getajob.tracker.data.remote.CompleteBackupService.buildCompletePayload(
                jobRepository = app.container.jobRepository,
                formFillKitRepository = app.container.formFillKitRepository,
                settingsRepository = settingsRepo,
                circularRuleCache = app.container.circularRuleCache
            )
            val outcome = com.getajob.tracker.data.remote.CompleteBackupService.uploadIncrementalV5BackupToDrive(
                accessToken = auth.accessToken,
                accountEmail = accountEmail,
                driveApiClient = drive,
                pendingUploadCache = app.container.pendingUploadCache,
                cachedBackupFolderId = settings.driveBackupsRootFolderId,
                documentRootFolderId = settings.driveRootFolderId,
                payload = payload,
                forceFull = forceFull,
                onProgress = { snap ->
                    emitProgress(
                        percent = snap.percent,
                        phase = snap.phase,
                        filesDone = snap.filesProcessed,
                        totalFiles = snap.totalFiles,
                        bytesUploaded = snap.bytesUploaded
                    )
                }
            )
            val now = System.currentTimeMillis()
            val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
            when (outcome) {
                is com.getajob.tracker.data.remote.DriveFullBackupUploadOutcome.Uploaded -> {
                    outcome.backupFolderId?.let { settingsRepo.setDriveBackupsRootFolderId(it) }
                    settingsRepo.setLastDriveVaultBackupAt(now)
                    settingsRepo.setLastFullBackupMeta(
                        contentSha256 = outcome.contentSha256,
                        format = "GAJD5",
                        summary = com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                    )
                    val msg = outcome.cleanupWarning ?: "Success"
                    settingsRepo.setLastBackupStatus(msg)
                    notifier.showComplete(summary.formatCompactUploadMessage("Backup uploaded"))
                }
                is com.getajob.tracker.data.remote.DriveFullBackupUploadOutcome.SkippedUnchanged -> {
                    if (settings.lastBackupSummary == null) {
                        settingsRepo.setLastBackupSummary(
                            com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                        )
                    }
                    settingsRepo.setLastBackupStatus("Up to date (no changes)")
                    notifier.showComplete("Already up to date (no changes to upload).")
                }
            }
            val nextHours = settings.autoBackupFrequency.intervalHours
            if (settings.autoBackupEnabled && nextHours != null) {
                settingsRepo.setNextAutoBackupAt(now + TimeUnit.HOURS.toMillis(nextHours))
            } else {
                settingsRepo.setNextAutoBackupAt(null)
            }
            Result.success()
        } catch (e: com.getajob.tracker.data.remote.GoogleDriveException.HttpError) {
            if (e.code == 403 || e.code == 401) {
                val msg = "Reconnect Google Drive to back up"
                settingsRepo.setLastBackupStatus(msg)
                notifier.showFailed(msg)
                Result.failure()
            } else {
                val msg = "Failed: HTTP ${e.code}"
                settingsRepo.setLastBackupStatus(msg)
                notifier.showFailed(msg)
                Result.retry()
            }
        } catch (e: Exception) {
            val msg = "Failed: ${e.javaClass.simpleName}"
            settingsRepo.setLastBackupStatus(msg)
            notifier.showFailed(msg)
            Result.retry()
        }
    }
}
