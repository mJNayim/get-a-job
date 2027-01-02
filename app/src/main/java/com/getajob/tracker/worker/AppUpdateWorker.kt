package com.getajob.tracker.worker

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.MainActivity
import com.getajob.tracker.R
import com.getajob.tracker.data.update.GitHubUpdateValidator
import com.getajob.tracker.data.update.UpdateCheckResult
import com.getajob.tracker.data.update.UpdateReleaseInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM deduplication gate ensuring the same compatible GitHub release never generates
 * repeated automatic notifications, while still allowing manual checks at any time.
 */
object UpdateNotificationPolicy {
    fun shouldNotify(
        result: UpdateCheckResult,
        lastNotifiedVersion: String?
    ): UpdateReleaseInfo? {
        if (result !is UpdateCheckResult.UpdateAvailable) return null
        val release = result.release
        if (!GitHubUpdateValidator.isTrustedDownloadUrl(release.apkDownloadUrl)) return null
        if (!lastNotifiedVersion.isNullOrBlank() &&
            GitHubUpdateValidator.compareVersions(release.versionName, lastNotifiedVersion) <= 0
        ) {
            return null
        }
        return release
    }
}

/**
 * Process-wide mutex-guarded coordinator shared by both background [AppUpdateWorker] and
 * foreground [com.getajob.tracker.data.update.AppUpdateController] checks so duplicate
 * notifications can never race, and blocked notifications never suppress future checks.
 */
class UpdateNotificationCoordinator(
    private val settingsRepository: com.getajob.tracker.data.prefs.SettingsRepository,
    private val updateNotifier: UpdateNotifier
) {
    private val gateMutex = Mutex()

    suspend fun notifyIfNewerAndAllowed(release: UpdateReleaseInfo, source: String): Boolean =
        gateMutex.withLock {
            val lastNotified = settingsRepository.getSettings().lastNotifiedUpdateVersion
            val toNotify = UpdateNotificationPolicy.shouldNotify(
                result = UpdateCheckResult.UpdateAvailable(release),
                lastNotifiedVersion = lastNotified
            )
            if (toNotify == null) {
                android.util.Log.i(
                    LOG_TAG,
                    "notify_skip source=$source version=${release.versionName} lastNotified=${lastNotified.orEmpty()}"
                )
                return@withLock false
            }
            val hasPerm = updateNotifier.hasPermission()
            val canPost = updateNotifier.canPostUpdateNotifications()
            val shown = updateNotifier.showUpdateAvailable(toNotify)
            if (shown) {
                settingsRepository.setLastNotifiedUpdateVersion(toNotify.versionName)
            }
            android.util.Log.i(
                LOG_TAG,
                "notify_attempt source=$source target=${toNotify.versionName} hasPerm=$hasPerm canPost=$canPost shown=$shown"
            )
            shown
        }

    companion object {
        private const val LOG_TAG = "AppUpdateWorker"
    }
}

class UpdateNotifier(private val context: Context) {
    private val appContext = context.applicationContext

    fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            appContext.getString(R.string.notif_channel_updates_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = appContext.getString(R.string.notif_channel_updates_desc)
        }
        nm.createNotificationChannel(channel)
    }

    fun hasPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun isChannelEnabled(channelId: String = CHANNEL_ID): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return true
        val channel = nm.getNotificationChannel(channelId) ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun canPostUpdateNotifications(): Boolean {
        if (!hasPermission()) return false
        if (!NotificationManagerCompat.from(appContext).areNotificationsEnabled()) return false
        ensureChannel()
        return isChannelEnabled(CHANNEL_ID)
    }

    fun showUpdateAvailable(release: UpdateReleaseInfo): Boolean {
        if (!canPostUpdateNotifications()) return false
        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ScanNotifier.EXTRA_OPEN_DESTINATION, ScanNotifier.OPEN_DEST_UPDATES)
        }
        val pi = PendingIntent.getActivity(
            appContext,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Minimal update notification — release highlights live strictly on the Updates screen.
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(appContext.getString(R.string.update_notification_title))
            .setContentText(appContext.getString(R.string.update_notification_default_summary, release.versionName))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        return runCatching {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun showDownloadProgress(versionName: String, percent: Int): Boolean {
        if (!hasPermission()) return false
        ensureChannel()
        val pi = openAppPendingIntent()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Downloading Get a Job v$versionName")
            .setContentText("${percent.coerceIn(0, 100)}%")
            .setProgress(100, percent.coerceIn(0, 100), percent <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return runCatching {
            NotificationManagerCompat.from(appContext).notify(DOWNLOAD_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun showDownloadReady(versionName: String): Boolean {
        if (!hasPermission()) return false
        ensureChannel()
        val pi = openAppPendingIntent()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_check_circle)
            .setContentTitle("Get a Job v$versionName ready to install")
            .setContentText("Tap to review and approve installation.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        return runCatching {
            NotificationManagerCompat.from(appContext).notify(DOWNLOAD_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun showDownloadFailed(versionName: String, reason: String): Boolean {
        if (!hasPermission()) return false
        ensureChannel()
        val pi = openAppPendingIntent()
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_warning)
            .setContentTitle("Update v$versionName download failed")
            .setContentText(reason.take(140))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        return runCatching {
            NotificationManagerCompat.from(appContext).notify(DOWNLOAD_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun cancelDownloadNotification() {
        runCatching { NotificationManagerCompat.from(appContext).cancel(DOWNLOAD_NOTIFICATION_ID) }
    }

    private fun openAppPendingIntent(): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(ScanNotifier.EXTRA_OPEN_DESTINATION, ScanNotifier.OPEN_DEST_UPDATES)
        }
        return PendingIntent.getActivity(
            appContext,
            DOWNLOAD_NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val CHANNEL_ID = "app_updates"
        const val NOTIFICATION_ID = 4201
        const val DOWNLOAD_NOTIFICATION_ID = 4202
    }
}

/**
 * Periodic automatic GitHub update-check worker.
 * - Uses the exact same [com.getajob.tracker.data.update.GitHubUpdateManager] and
 *   [GitHubUpdateValidator] rules as the manual More-page check.
 * - NEVER downloads or installs APKs in the background.
 * - NEVER notifies repeatedly for the same release version.
 */
class AppUpdateWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? GetAJobApp ?: return Result.success()
        val updater = app.container.gitHubUpdateManager
        if (!updater.isConfigured()) {
            android.util.Log.i(LOG_TAG, "skip=not_configured")
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val result = runCatching { updater.checkForUpdate() }
            .getOrElse { err ->
                android.util.Log.w(LOG_TAG, "check_exception=${err.javaClass.simpleName} attempt=$runAttemptCount")
                return if (runAttemptCount < 3) Result.retry() else Result.success()
            }
        if (result is UpdateCheckResult.Error && result.isRetryable && runAttemptCount < 3) {
            android.util.Log.w(LOG_TAG, "check_retryable_error=${result.message} attempt=$runAttemptCount")
            return Result.retry()
        }
        runCatching { app.container.settingsRepository.setLastBackgroundUpdateCheckAt(now) }
        when (result) {
            is UpdateCheckResult.UpdateAvailable -> {
                app.container.updateNotificationCoordinator.notifyIfNewerAndAllowed(
                    release = result.release,
                    source = "background_worker"
                )
            }
            is UpdateCheckResult.UpToDate -> {
                android.util.Log.i(LOG_TAG, "no_notify detail=up_to_date:${result.currentVersion}")
            }
            is UpdateCheckResult.Error -> {
                android.util.Log.w(LOG_TAG, "no_notify detail=error:${result.message}")
            }
            UpdateCheckResult.NotConfigured -> {
                android.util.Log.i(LOG_TAG, "no_notify detail=not_configured")
            }
        }
        return Result.success()
    }

    companion object {
        private const val LOG_TAG = "AppUpdateWorker"
        const val UNIQUE_PERIODIC_WORK = "github_app_update_check"
        const val UNIQUE_ONETIME_WORK = "github_app_update_onetime_check"
        const val MIN_BACKGROUND_CHECK_INTERVAL_MILLIS = 6L * 60L * 60L * 1000L

        fun shouldRunImmediateCheck(
            lastCheckAtEpochMillis: Long?,
            nowEpochMillis: Long,
            force: Boolean = false,
            minIntervalMillis: Long = MIN_BACKGROUND_CHECK_INTERVAL_MILLIS
        ): Boolean {
            if (force) return true
            if (lastCheckAtEpochMillis == null || lastCheckAtEpochMillis <= 0L) return true
            if (nowEpochMillis < lastCheckAtEpochMillis) return true
            return (nowEpochMillis - lastCheckAtEpochMillis) >= minIntervalMillis
        }

        fun schedulePeriodicCheck(context: Context) {
            val req = PeriodicWorkRequestBuilder<AppUpdateWorker>(24L, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setInitialDelay(1L, TimeUnit.HOURS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        suspend fun enqueueOneTimeCheckIfDue(
            context: Context,
            settingsRepository: com.getajob.tracker.data.prefs.SettingsRepository,
            force: Boolean = false,
            nowEpochMillis: Long = System.currentTimeMillis()
        ): Boolean {
            val lastCheck = settingsRepository.getSettings().lastBackgroundUpdateCheckAt
            if (!shouldRunImmediateCheck(lastCheck, nowEpochMillis, force = force)) {
                android.util.Log.i(LOG_TAG, "onetime_skip=recent lastCheck=$lastCheck")
                return false
            }
            enqueueOneTimeCheck(context)
            android.util.Log.i(LOG_TAG, "onetime_enqueued force=$force lastCheck=${lastCheck ?: -1L}")
            return true
        }

        /**
         * Enqueues a single one-time background check immediately when connectivity is available.
         * Uses the exact same worker, validation, and deduplication policy as the periodic job.
         */
        fun enqueueOneTimeCheck(context: Context) {
            val req = androidx.work.OneTimeWorkRequestBuilder<AppUpdateWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30L, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                UNIQUE_ONETIME_WORK,
                androidx.work.ExistingWorkPolicy.KEEP,
                req
            )
        }
    }
}
