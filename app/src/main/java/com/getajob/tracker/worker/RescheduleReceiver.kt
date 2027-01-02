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

class RescheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val app = context.applicationContext as GetAJobApp
        val now = System.currentTimeMillis()
        val networkConnected = NetworkPolicyHelper.inspectCurrentNetwork(app).isConnected
        val isClockOrZoneChange = action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val event = ScanDiagnosticEvent(
                    eventType = ScanDiagnostics.EVENT_RESCHEDULE_TRIGGER,
                    recordedAtEpochMillis = now,
                    source = DailyScanWorker.SOURCE_SCHEDULED,
                    networkAtEnqueue = networkConnected,
                    triggerReason = action.substringAfterLast('.')
                )
                Log.i("ScanDiag", event.formatLogLine())
                runCatching { app.container.settingsRepository.appendScanDiagnosticEvent(event) }

                // Clock/timezone changes replace stale schedules immediately; boot and app-update
                // preserve any pending overdue offline scan waiting for connectivity.
                AppUpdateWorker.schedulePeriodicCheck(app)
                runCatching {
                    AppUpdateWorker.enqueueOneTimeCheckIfDue(
                        context = app,
                        settingsRepository = app.container.settingsRepository,
                        force = action == Intent.ACTION_MY_PACKAGE_REPLACED,
                        nowEpochMillis = now
                    )
                }
                app.container.scanScheduler.rescheduleFromSettings(
                    nowEpochMillis = now,
                    forceReplace = isClockOrZoneChange,
                    preservePendingOverdue = !isClockOrZoneChange,
                    triggerReason = action.substringAfterLast('.')
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED
        )
    }
}
