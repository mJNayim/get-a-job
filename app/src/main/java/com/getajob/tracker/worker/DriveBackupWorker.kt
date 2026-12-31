package com.getajob.tracker.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.domain.AppSettingsBackupCodec
import com.getajob.tracker.domain.AppSettingsBackupPayload
import com.getajob.tracker.domain.DriveFilenameSequencer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Supported automatic Google Drive backup intervals (Pass I.3 Section 14.3).
 * All intervals are backed reliably by WorkManager unique periodic work (no duplicate workers).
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
 * Duplicate-safe scheduler for automatic private Google Drive `GAJP4` backups.
 *
 * Security note:
 * - Automatic background backups upload the complete `GAJP4` app-data snapshot to the separate
 *   `Get a Job Backups` folder using only the `drive.file` OAuth scope (no Recovery Key, no
 *   hidden key, and NOT app-layer encrypted — relies on Google account access controls and
 *   encryption in transit and at rest).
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

    fun enqueueManualBackupNow(allowMobileData: Boolean = false) {
        val networkType = if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
        val req = OneTimeWorkRequestBuilder<DriveAutoBackupWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(networkType)
                    .build()
            )
            .setInputData(androidx.work.workDataOf(KEY_ALLOW_ONE_TIME_MOBILE to allowMobileData))
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(
            UNIQUE_MANUAL_BACKUP_WORK,
            ExistingWorkPolicy.REPLACE,
            req
        )
    }

    companion object {
        const val UNIQUE_PERIODIC_BACKUP_WORK = "drive_auto_backup_periodic"
        const val UNIQUE_MANUAL_BACKUP_WORK = "drive_auto_backup_manual"
        const val KEY_ALLOW_ONE_TIME_MOBILE = "allow_one_time_mobile"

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
        val settings = settingsRepo.getSettings()
        if (!settings.driveConnected || settings.driveNeedsReconnect) {
            settingsRepo.setLastBackupStatus("Drive not connected")
            return Result.success()
        }

        // Recheck current mobile-data permission & Data Saver at EXECUTION time!
        val oneTimeConfirmed = inputData.getBoolean(DriveBackupScheduler.KEY_ALLOW_ONE_TIME_MOBILE, false)
        val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(applicationContext)
        val decision = com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateBackup(
            network = net,
            allowBackupsOverMobileData = settings.allowBackupsOverMobileData,
            isManualAction = false,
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

        val auth = app.container.driveAuthManager.requestAuthorization(includeAppDataScope = false)
        if (auth !is DriveAuthOutcome.Authorized) {
            settingsRepo.setLastBackupStatus(
                if (auth is DriveAuthOutcome.ResolutionRequired) {
                    "Reconnect Google Drive to back up"
                } else {
                    "Reconnect Google Drive to back up"
                }
            )
            return Result.failure()
        }
        val accountEmail = auth.accountEmail?.takeIf { it.isNotBlank() }
            ?: settings.driveAccountEmail?.takeIf { it.isNotBlank() }
        if (accountEmail == null) {
            settingsRepo.setLastBackupStatus("Google account identity unavailable")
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
            val outcome = com.getajob.tracker.data.remote.CompleteBackupService.uploadPrivateV4BackupToDrive(
                accessToken = auth.accessToken,
                accountEmail = accountEmail,
                driveApiClient = drive,
                pendingUploadCache = app.container.pendingUploadCache,
                cachedBackupFolderId = settings.driveBackupsRootFolderId,
                documentRootFolderId = settings.driveRootFolderId,
                payload = payload,
                lastUploadedContentSha256 = settings.lastFullBackupContentSha256,
                lastUploadedFormat = settings.lastFullBackupFormat,
                skipIfUnchanged = true
            )
            val now = System.currentTimeMillis()
            when (outcome) {
                is com.getajob.tracker.data.remote.DriveFullBackupUploadOutcome.Uploaded -> {
                    outcome.backupFolderId?.let { settingsRepo.setDriveBackupsRootFolderId(it) }
                    settingsRepo.setLastDriveVaultBackupAt(now)
                    val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                    settingsRepo.setLastFullBackupMeta(
                        contentSha256 = outcome.contentSha256,
                        format = "GAJP4",
                        summary = com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                    )
                    settingsRepo.setLastBackupStatus(outcome.cleanupWarning ?: "Success")
                }
                is com.getajob.tracker.data.remote.DriveFullBackupUploadOutcome.SkippedUnchanged -> {
                    if (settings.lastBackupSummary == null) {
                        val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                        settingsRepo.setLastBackupSummary(
                            com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                        )
                    }
                    settingsRepo.setLastBackupStatus("Up to date (no changes)")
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
                settingsRepo.setLastBackupStatus("Reconnect Google Drive to back up")
                Result.failure()
            } else {
                settingsRepo.setLastBackupStatus("Failed: HTTP ${e.code}")
                Result.retry()
            }
        } catch (e: Exception) {
            settingsRepo.setLastBackupStatus("Failed: ${e.javaClass.simpleName}")
            Result.retry()
        }
    }
}
