package com.getajob.tracker.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.prefs.NetworkPolicyHelper
import com.getajob.tracker.domain.ScanDiagnosticEvent
import com.getajob.tracker.domain.ScanDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ExactScanAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScanScheduler.ACTION_EXACT_SCAN_ALARM) return
        val app = context.applicationContext as GetAJobApp
        val scheduler = app.container.scanScheduler
        val settingsRepository = app.container.settingsRepository
        val alarmFiredAt = System.currentTimeMillis()
        val scheduledFor = intent.getLongExtra(ScanScheduler.EXTRA_SCHEDULED_FOR_EPOCH_MS, -1L)
            .takeIf { it > 0L }
        val networkConnected = NetworkPolicyHelper.inspectCurrentNetwork(app).isConnected
        val delayMs = ScanDiagnostics.computeDelayMillis(scheduledFor, alarmFiredAt)
        val isDelayed = ScanDiagnostics.isDelayedScan(scheduledFor, alarmFiredAt)

        // Enqueue scan immediately (deduped via ExistingWorkPolicy.KEEP and waiting for CONNECTED if offline).
        scheduler.enqueueImmediateScan(
            source = DailyScanWorker.SOURCE_EXACT_ALARM,
            scheduledForEpochMillis = scheduledFor,
            alarmFiredAtEpochMillis = alarmFiredAt,
            networkAtEnqueue = networkConnected
        )

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val alarmEvent = ScanDiagnosticEvent(
                    eventType = ScanDiagnostics.EVENT_ALARM_FIRED,
                    recordedAtEpochMillis = alarmFiredAt,
                    source = DailyScanWorker.SOURCE_EXACT_ALARM,
                    scheduledForEpochMillis = scheduledFor,
                    alarmFiredAtEpochMillis = alarmFiredAt,
                    enqueuedAtEpochMillis = alarmFiredAt,
                    delayMillis = delayMs,
                    isDelayed = isDelayed,
                    networkAtEnqueue = networkConnected,
                    usedExactAlarm = true,
                    triggerReason = "exact_alarm_broadcast"
                )
                Log.i("ScanDiag", alarmEvent.formatLogLine())
                runCatching { settingsRepository.appendScanDiagnosticEvent(alarmEvent) }

                // Always register the next Asia/Dhaka daily alarm even if immediate work was KEEP-ed
                // or is waiting for connectivity, so the daily schedule can never silently drop.
                scheduler.rescheduleFromSettings(
                    forceReplace = false,
                    preservePendingOverdue = true,
                    triggerReason = "exact_alarm_next"
                )
                Log.i("ExactScanAlarmReceiver", "alarm_fired_and_next_rescheduled")
            } catch (e: Exception) {
                Log.w("ExactScanAlarmReceiver", "reschedule_failed=${e.javaClass.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
