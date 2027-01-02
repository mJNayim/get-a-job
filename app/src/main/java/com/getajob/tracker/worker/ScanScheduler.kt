package com.getajob.tracker.worker

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.getajob.tracker.data.prefs.NetworkPolicyHelper
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.domain.DailyDigestCalculator
import com.getajob.tracker.domain.ScanDiagnosticEvent
import com.getajob.tracker.domain.ScanDiagnostics
import com.getajob.tracker.domain.ScanScheduleCalculator
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * Reliable WorkManager-only daily scan scheduler.
 *
 * - Anchors target window to `Asia/Dhaka` (`DailyDigestCalculator.DHAKA_ZONE`).
 * - Requires NO `SCHEDULE_EXACT_ALARM` permission and uses NO exact `AlarmManager` alarms.
 * - Uses unique delayed `OneTimeWorkRequest` with `NetworkType.CONNECTED` and exponential backoff,
 *   surviving process death, reboot, and offline periods without duplicate workers.
 */
class ScanScheduler(
    private val context: Context,
    private val settingsRepository: SettingsRepository
) {
    private val appContext = context.applicationContext
    private val workManager = WorkManager.getInstance(appContext)

    /** Exact alarms are intentionally not used or requested; WorkManager handles flexible scheduling. */
    fun canScheduleExactAlarms(): Boolean = false

    fun hasExactAlarmRegistered(): Boolean = false

    suspend fun ensureScheduledIfMissing(
        nowEpochMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = DailyDigestCalculator.DHAKA_ZONE
    ) {
        val settings = settingsRepository.getSettings()
        if (!settings.scanEnabled) return
        val existingNext = settings.nextScheduledEpochMillis
        val futureInPrefs = existingNext != null && existingNext > nowEpochMillis + 60_000L
        val pendingDelayedWork = isDelayedWorkRegistered()
        val pendingOverdueDelayedWork = pendingDelayedWork &&
            (existingNext == null || existingNext <= nowEpochMillis + 60_000L)
        val shouldReschedule = ScanDiagnostics.shouldEnsureReschedule(
            scanEnabled = settings.scanEnabled,
            futureInPrefs = futureInPrefs,
            activeInOs = pendingDelayedWork,
            hasPendingOverdueDelayedWork = pendingOverdueDelayedWork
        )
        if (!shouldReschedule) {
            if (pendingOverdueDelayedWork) {
                logDiag(
                    ScanDiagnosticEvent(
                        eventType = ScanDiagnostics.EVENT_PRESERVED_PENDING,
                        recordedAtEpochMillis = nowEpochMillis,
                        source = DailyScanWorker.SOURCE_SCHEDULED,
                        scheduledForEpochMillis = existingNext,
                        networkAtEnqueue = NetworkPolicyHelper.inspectCurrentNetwork(appContext).isConnected,
                        triggerReason = "app_start_overdue_pending"
                    )
                )
            }
            return
        }
        rescheduleFromSettings(
            nowEpochMillis = nowEpochMillis,
            zoneId = zoneId,
            forceReplace = false,
            preservePendingOverdue = true,
            triggerReason = "ensure_scheduled_if_missing"
        )
    }

    fun isDelayedWorkRegistered(): Boolean {
        return runCatching {
            val infos = workManager.getWorkInfosForUniqueWork(UNIQUE_DELAYED_SCAN_WORK).get()
            infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        }.getOrDefault(false)
    }

    fun isImmediateWorkRegistered(): Boolean {
        return runCatching {
            val infos = workManager.getWorkInfosForUniqueWork(UNIQUE_IMMEDIATE_SCAN_WORK).get()
            infos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        }.getOrDefault(false)
    }

    suspend fun rescheduleFromSettings(
        nowEpochMillis: Long = System.currentTimeMillis(),
        zoneId: ZoneId = DailyDigestCalculator.DHAKA_ZONE,
        forceReplace: Boolean = false,
        preservePendingOverdue: Boolean = true,
        triggerReason: String = "reschedule"
    ) {
        val settings = settingsRepository.getSettings()
        if (!settings.scanEnabled) {
            cancelScheduled()
            settingsRepository.setScheduleMetadata(nextEpochMillis = null, usedExactAlarm = false)
            return
        }

        val networkConnected = NetworkPolicyHelper.inspectCurrentNetwork(appContext).isConnected
        val triggerAt = ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(
            nowEpochMillis = nowEpochMillis,
            slots = settings.effectiveScanSlots(),
            zoneId = zoneId
        )

        val hasPendingDelayed = isDelayedWorkRegistered()
        if (ScanDiagnostics.shouldPreservePendingDelayedWork(
                hasPendingDelayedWork = hasPendingDelayed,
                isExplicitUserChange = forceReplace,
                preservePendingOverdue = preservePendingOverdue
            )
        ) {
            val existingNext = settings.nextScheduledEpochMillis
            if (existingNext == null || existingNext <= nowEpochMillis + 60_000L || existingNext == triggerAt) {
                logDiag(
                    ScanDiagnosticEvent(
                        eventType = ScanDiagnostics.EVENT_PRESERVED_PENDING,
                        recordedAtEpochMillis = nowEpochMillis,
                        source = DailyScanWorker.SOURCE_SCHEDULED,
                        scheduledForEpochMillis = existingNext,
                        networkAtEnqueue = networkConnected,
                        nextScheduledEpochMillis = existingNext ?: triggerAt,
                        usedExactAlarm = false,
                        triggerReason = triggerReason
                    )
                )
                return
            }
        }

        val delayMs = (triggerAt - nowEpochMillis).coerceAtLeast(15_000L)
        val request = OneTimeWorkRequestBuilder<DailyScanWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(
                workDataOf(
                    DailyScanWorker.KEY_TRIGGER_SOURCE to DailyScanWorker.SOURCE_SCHEDULED,
                    DailyScanWorker.KEY_SCHEDULED_FOR_EPOCH_MS to triggerAt,
                    DailyScanWorker.KEY_ENQUEUED_AT_EPOCH_MS to nowEpochMillis,
                    DailyScanWorker.KEY_NETWORK_AT_ENQUEUE to networkConnected
                )
            )
            .build()

        workManager.enqueueUniqueWork(
            UNIQUE_DELAYED_SCAN_WORK,
            ExistingWorkPolicy.REPLACE,
            request
        )
        settingsRepository.setScheduleMetadata(nextEpochMillis = triggerAt, usedExactAlarm = false)
        logDiag(
            ScanDiagnosticEvent(
                eventType = if (forceReplace) ScanDiagnostics.EVENT_REPLACED_SCHEDULE else ScanDiagnostics.EVENT_ENQUEUED,
                recordedAtEpochMillis = nowEpochMillis,
                source = DailyScanWorker.SOURCE_SCHEDULED,
                scheduledForEpochMillis = triggerAt,
                enqueuedAtEpochMillis = nowEpochMillis,
                networkAtEnqueue = networkConnected,
                nextScheduledEpochMillis = triggerAt,
                usedExactAlarm = false,
                triggerReason = triggerReason
            )
        )
    }

    fun enqueueImmediateScan(
        source: String = DailyScanWorker.SOURCE_MANUAL,
        scheduledForEpochMillis: Long? = null,
        alarmFiredAtEpochMillis: Long? = null,
        networkAtEnqueue: Boolean? = null
    ) {
        val now = System.currentTimeMillis()
        val hasNetwork = networkAtEnqueue ?: NetworkPolicyHelper.inspectCurrentNetwork(appContext).isConnected
        val builder = OneTimeWorkRequestBuilder<DailyScanWorker>()
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInputData(
                workDataOf(
                    DailyScanWorker.KEY_TRIGGER_SOURCE to source,
                    DailyScanWorker.KEY_SCHEDULED_FOR_EPOCH_MS to (scheduledForEpochMillis ?: -1L),
                    DailyScanWorker.KEY_ALARM_FIRED_AT_EPOCH_MS to (alarmFiredAtEpochMillis ?: -1L),
                    DailyScanWorker.KEY_ENQUEUED_AT_EPOCH_MS to now,
                    DailyScanWorker.KEY_NETWORK_AT_ENQUEUE to hasNetwork
                )
            )
        if (hasNetwork) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        val request = builder.build()

        workManager.enqueueUniqueWork(
            UNIQUE_IMMEDIATE_SCAN_WORK,
            ExistingWorkPolicy.KEEP,
            request
        )
        Log.i(
            "ScanDiag",
            ScanDiagnosticEvent(
                eventType = ScanDiagnostics.EVENT_ENQUEUED,
                recordedAtEpochMillis = now,
                source = source,
                scheduledForEpochMillis = scheduledForEpochMillis,
                alarmFiredAtEpochMillis = alarmFiredAtEpochMillis,
                enqueuedAtEpochMillis = now,
                networkAtEnqueue = hasNetwork,
                triggerReason = "immediate_keep"
            ).formatLogLine()
        )
    }

    fun cancelScheduled() {
        workManager.cancelUniqueWork(UNIQUE_DELAYED_SCAN_WORK)
    }

    private suspend fun logDiag(event: ScanDiagnosticEvent) {
        Log.i("ScanDiag", event.formatLogLine())
        runCatching { settingsRepository.appendScanDiagnosticEvent(event) }
    }

    companion object {
        const val ACTION_EXACT_SCAN_ALARM = "com.getajob.tracker.ACTION_EXACT_SCAN_ALARM"
        const val EXTRA_SCHEDULED_FOR_EPOCH_MS = "extra_scheduled_for_epoch_ms"
        const val UNIQUE_DELAYED_SCAN_WORK = "daily_scan_delayed_work"
        const val UNIQUE_IMMEDIATE_SCAN_WORK = "daily_scan_immediate_work"
    }
}
