package com.getajob.tracker.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.prefs.NetworkPolicyHelper
import com.getajob.tracker.data.repository.ScanOutcome
import com.getajob.tracker.domain.ScanDiagnosticEvent
import com.getajob.tracker.domain.ScanDiagnostics

class DailyScanWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as GetAJobApp
        val container = app.container
        val baseSource = inputData.getString(KEY_TRIGGER_SOURCE) ?: SOURCE_MANUAL
        val scheduledFor = inputData.getLong(KEY_SCHEDULED_FOR_EPOCH_MS, -1L).takeIf { it > 0L }
        val alarmFiredAt = inputData.getLong(KEY_ALARM_FIRED_AT_EPOCH_MS, -1L).takeIf { it > 0L }
        val enqueuedAt = inputData.getLong(KEY_ENQUEUED_AT_EPOCH_MS, -1L).takeIf { it > 0L }
        val networkAtEnqueue = if (inputData.keyValueMap.containsKey(KEY_NETWORK_AT_ENQUEUE)) {
            inputData.getBoolean(KEY_NETWORK_AT_ENQUEUE, false)
        } else {
            null
        }
        val startedAt = System.currentTimeMillis()
        val networkAtStart = NetworkPolicyHelper.inspectCurrentNetwork(applicationContext).isConnected
        val delayMs = ScanDiagnostics.computeDelayMillis(scheduledFor, startedAt)
        val isDelayed = ScanDiagnostics.isDelayedScan(scheduledFor, startedAt)
        val effectiveSource = ScanDiagnostics.classifyEffectiveSource(
            baseSource = baseSource,
            attemptCount = runAttemptCount,
            scheduledForEpochMillis = scheduledFor,
            startedAtEpochMillis = startedAt
        )
        val isScheduledFamily = ScanDiagnostics.isScheduledFamily(baseSource)
        var terminalResult = false

        runCatching {
            container.settingsRepository.recordScanDiagnostics(
                startedAtEpochMillis = startedAt,
                sourcesAttempted = 1,
                sourcesSucceeded = 0
            )
            val startEvent = ScanDiagnosticEvent(
                eventType = ScanDiagnostics.EVENT_WORKER_STARTED,
                recordedAtEpochMillis = startedAt,
                source = effectiveSource,
                scheduledForEpochMillis = scheduledFor,
                alarmFiredAtEpochMillis = alarmFiredAt,
                enqueuedAtEpochMillis = enqueuedAt,
                startedAtEpochMillis = startedAt,
                delayMillis = delayMs,
                isDelayed = isDelayed,
                attemptCount = runAttemptCount,
                networkAtEnqueue = networkAtEnqueue,
                networkAtStart = networkAtStart
            )
            Log.i("ScanDiag", startEvent.formatLogLine())
            container.settingsRepository.appendScanDiagnosticEvent(startEvent)
        }

        return try {
            if (ScanDiagnostics.shouldDeferForOffline(isScheduledFamily, networkAtStart)) {
                val willRetry = ScanDiagnostics.shouldRetryAttempt(
                    isOfflineDeferral = true,
                    runAttemptCount = runAttemptCount
                )
                terminalResult = !willRetry
                val notifOutcome = if (willRetry) {
                    ScanDiagnostics.NOTIF_OFFLINE_DEFERRED
                } else {
                    container.scanNotifier.showScanFailed("OFFLINE_TIMEOUT")
                }
                val finishedAt = System.currentTimeMillis()
                runCatching {
                    container.settingsRepository.recordScanDiagnostics(notifOutcome = notifOutcome)
                    val deferEvent = ScanDiagnosticEvent(
                        eventType = if (willRetry) ScanDiagnostics.EVENT_OFFLINE_DEFERRED else ScanDiagnostics.EVENT_WORKER_FAILED,
                        recordedAtEpochMillis = finishedAt,
                        source = effectiveSource,
                        scheduledForEpochMillis = scheduledFor,
                        alarmFiredAtEpochMillis = alarmFiredAt,
                        enqueuedAtEpochMillis = enqueuedAt,
                        startedAtEpochMillis = startedAt,
                        delayMillis = delayMs,
                        isDelayed = isDelayed,
                        attemptCount = runAttemptCount,
                        networkAtEnqueue = networkAtEnqueue,
                        networkAtStart = false,
                        notifOutcome = notifOutcome,
                        triggerReason = "OFFLINE_NO_VALIDATED_NETWORK"
                    )
                    Log.i("ScanDiag", deferEvent.formatLogLine())
                    container.settingsRepository.appendScanDiagnosticEvent(deferEvent)
                }
                Log.i(
                    "DailyScanWorker",
                    "source=$effectiveSource baseSource=$baseSource status=offline_deferred attempt=$runAttemptCount retry=$willRetry delayed=$isDelayed delayMs=$delayMs netEnqueue=$networkAtEnqueue netStart=false notif=$notifOutcome"
                )
                return if (willRetry) Result.retry() else Result.failure()
            }

            when (val outcome = container.jobRepository.runScan(nowEpochMillis = startedAt)) {
                is ScanOutcome.Success -> {
                    terminalResult = true
                    val eval = outcome.evaluation
                    val settings = runCatching { container.settingsRepository.getSettings() }.getOrNull()
                    val deliveryBlocker = container.scanNotifier.diagnoseDeliveryBlocker()
                    val eligibility = ScanDiagnostics.resolveNotificationEligibility(
                        isBaselineScan = eval.isBaselineScan,
                        notifyNewPosts = settings?.notifyNewPosts != false,
                        qualifyingNewCount = eval.qualifyingNewPosts.size,
                        digestShouldNotify = outcome.digestDecision?.shouldNotify == true,
                        deliveryBlocker = deliveryBlocker
                    )
                    val primaryNotifOutcome = if (eligibility == ScanDiagnostics.NOTIF_ELIGIBLE) {
                        if (eval.isBaselineScan) {
                            container.scanNotifier.showBaselineSummary(
                                totalFetched = outcome.totalFetched,
                                qualifyingCount = eval.baselineQualifyingCount,
                                minVacancy = outcome.minVacancyThreshold
                            )
                        } else {
                            container.scanNotifier.showNewQualifyingPosts(
                                posts = eval.qualifyingNewPosts,
                                minVacancy = outcome.minVacancyThreshold
                            )
                        }
                    } else {
                        eligibility
                    }
                    val deadlineNotifOutcome = if (!eval.isBaselineScan && eval.extendedDeadlinePosts.isNotEmpty()) {
                        if (settings?.notifyDeadlineExtensions != false) {
                            container.scanNotifier.showDeadlineExtensions(eval.extendedDeadlinePosts)
                        } else {
                            ScanDiagnostics.NOTIF_SKIPPED_PREF
                        }
                    } else {
                        null
                    }
                    val notifOutcome = ScanDiagnostics.combineNotificationOutcome(
                        primaryOutcome = primaryNotifOutcome,
                        deadlineExtensionOutcome = deadlineNotifOutcome
                    )
                    val finishedAt = System.currentTimeMillis()
                    runCatching {
                        container.settingsRepository.recordScanDiagnostics(
                            succeededAtEpochMillis = finishedAt,
                            sourcesAttempted = 1,
                            sourcesSucceeded = 1,
                            notifOutcome = notifOutcome
                        )
                    }
                    Log.i(
                        "DailyScanWorker",
                        "source=$effectiveSource baseSource=$baseSource status=success fetched=${outcome.totalFetched} baseline=${eval.isBaselineScan} newAll=${eval.newPosts.size} newQual=${eval.qualifyingNewPosts.size} extended=${eval.extendedDeadlinePosts.size} delayed=$isDelayed delayMs=$delayMs netEnqueue=$networkAtEnqueue netStart=$networkAtStart notif=$notifOutcome deadlineNotif=$deadlineNotifOutcome"
                    )
                    // Schedule persistent WorkManager preload for newly discovered/eligible Circulars!
                    if (eval.isBaselineScan || eval.newPosts.isNotEmpty() || !container.circularPreloadManager.isCacheFull()) {
                        CircularPreloadWorker.enqueue(
                            context = applicationContext,
                            triggerSource = "scan_$effectiveSource"
                        )
                    }
                    val nextScheduledAfter = if (isScheduledFamily) {
                        runCatching {
                            container.scanScheduler.rescheduleFromSettings(
                                forceReplace = false,
                                preservePendingOverdue = false,
                                triggerReason = "worker_success_$effectiveSource"
                            )
                            container.settingsRepository.getSettings().nextScheduledEpochMillis
                        }.getOrNull()
                    } else {
                        runCatching { container.settingsRepository.getSettings().nextScheduledEpochMillis }.getOrNull()
                    }
                    terminalResult = false // Already rescheduled above so diagnostic event carries nextScheduledEpochMillis.
                    runCatching {
                        val doneEvent = ScanDiagnosticEvent(
                            eventType = ScanDiagnostics.EVENT_WORKER_COMPLETED,
                            recordedAtEpochMillis = finishedAt,
                            source = effectiveSource,
                            scheduledForEpochMillis = scheduledFor,
                            alarmFiredAtEpochMillis = alarmFiredAt,
                            enqueuedAtEpochMillis = enqueuedAt,
                            startedAtEpochMillis = startedAt,
                            delayMillis = delayMs,
                            isDelayed = isDelayed,
                            attemptCount = runAttemptCount,
                            networkAtEnqueue = networkAtEnqueue,
                            networkAtStart = networkAtStart,
                            totalFetched = outcome.totalFetched,
                            newPostsCount = eval.newPosts.size,
                            qualifyingNewCount = eval.qualifyingNewPosts.size,
                            extendedDeadlineCount = eval.extendedDeadlinePosts.size,
                            notifOutcome = notifOutcome,
                            deadlineNotifOutcome = deadlineNotifOutcome,
                            nextScheduledEpochMillis = nextScheduledAfter
                        )
                        Log.i("ScanDiag", doneEvent.formatLogLine())
                        container.settingsRepository.appendScanDiagnosticEvent(doneEvent)
                    }
                    Result.success()
                }

                is ScanOutcome.Failure -> {
                    val willRetry = ScanDiagnostics.shouldRetryAttempt(
                        isOfflineDeferral = false,
                        runAttemptCount = runAttemptCount
                    )
                    terminalResult = !willRetry
                    val notifOutcome = if (!willRetry && isScheduledFamily) {
                        container.scanNotifier.showScanFailed(outcome.status)
                    } else {
                        if (willRetry) ScanDiagnostics.NOTIF_RETRY_PENDING else ScanDiagnostics.NOTIF_SKIPPED_MANUAL_FAIL
                    }
                    val finishedAt = System.currentTimeMillis()
                    runCatching {
                        container.settingsRepository.recordScanDiagnostics(
                            sourcesAttempted = 1,
                            sourcesSucceeded = 0,
                            notifOutcome = notifOutcome
                        )
                        val failEvent = ScanDiagnosticEvent(
                            eventType = if (willRetry) ScanDiagnostics.EVENT_WORKER_RETRY else ScanDiagnostics.EVENT_WORKER_FAILED,
                            recordedAtEpochMillis = finishedAt,
                            source = effectiveSource,
                            scheduledForEpochMillis = scheduledFor,
                            alarmFiredAtEpochMillis = alarmFiredAt,
                            enqueuedAtEpochMillis = enqueuedAt,
                            startedAtEpochMillis = startedAt,
                            delayMillis = delayMs,
                            isDelayed = isDelayed,
                            attemptCount = runAttemptCount,
                            networkAtEnqueue = networkAtEnqueue,
                            networkAtStart = networkAtStart,
                            notifOutcome = notifOutcome,
                            triggerReason = outcome.status
                        )
                        Log.i("ScanDiag", failEvent.formatLogLine())
                        container.settingsRepository.appendScanDiagnosticEvent(failEvent)
                    }
                    Log.w(
                        "DailyScanWorker",
                        "source=$effectiveSource baseSource=$baseSource status=${outcome.status} attempt=$runAttemptCount retry=$willRetry delayed=$isDelayed delayMs=$delayMs netEnqueue=$networkAtEnqueue netStart=$networkAtStart notif=$notifOutcome"
                    )
                    if (willRetry) Result.retry() else Result.failure()
                }
            }
        } finally {
            // Reschedule ONLY on terminal outcome — never overwrite pending backoff during Result.retry().
            if (terminalResult && isScheduledFamily) {
                container.scanScheduler.rescheduleFromSettings(
                    forceReplace = false,
                    preservePendingOverdue = false,
                    triggerReason = "worker_terminal_$effectiveSource"
                )
            }
        }
    }

    companion object {
        const val KEY_TRIGGER_SOURCE = "trigger_source"
        const val KEY_SCHEDULED_FOR_EPOCH_MS = "scheduled_for_epoch_ms"
        const val KEY_ALARM_FIRED_AT_EPOCH_MS = "alarm_fired_at_epoch_ms"
        const val KEY_ENQUEUED_AT_EPOCH_MS = "enqueued_at_epoch_ms"
        const val KEY_NETWORK_AT_ENQUEUE = "network_at_enqueue"
        const val SOURCE_MANUAL = ScanDiagnostics.SOURCE_MANUAL
        const val SOURCE_SCHEDULED = ScanDiagnostics.SOURCE_SCHEDULED
        const val SOURCE_EXACT_ALARM = ScanDiagnostics.SOURCE_EXACT_ALARM
        const val SOURCE_RECOVERY = ScanDiagnostics.SOURCE_RECOVERY
        const val SOURCE_RETRY = ScanDiagnostics.SOURCE_RETRY
    }
}
