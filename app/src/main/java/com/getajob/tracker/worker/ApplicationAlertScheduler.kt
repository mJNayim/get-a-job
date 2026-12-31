package com.getajob.tracker.worker

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.getajob.tracker.domain.ApplicationAlertCalculator
import com.getajob.tracker.domain.ApplicationAlertType
import com.getajob.tracker.domain.PlannedApplicationAlert
import java.util.concurrent.TimeUnit

class ApplicationAlertScheduler(context: Context) {

    private val workManager = WorkManager.getInstance(context.applicationContext)

    fun cancelLegacyFeeAlerts(postPrimaryId: String) {
        cancelFeeAlerts(postPrimaryId)
    }

    fun cancelFeeAlerts(postPrimaryId: String) {
        listOf(
            ApplicationAlertType.FEE_24H,
            ApplicationAlertType.FEE_6H,
            ApplicationAlertType.FEE_1H
        ).forEach { type ->
            workManager.cancelUniqueWork(ApplicationAlertCalculator.uniqueWorkName(postPrimaryId, type))
        }
    }

    fun scheduleSavedDeadlineAlert(
        postPrimaryId: String,
        deadlineAtEpochMillis: Long?,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        cancelSavedDeadlineAlert(postPrimaryId)
        if (deadlineAtEpochMillis == null) return
        val alerts = ApplicationAlertCalculator.planSavedDeadlineAlerts(
            postPrimaryId = postPrimaryId,
            deadlineAtEpochMillis = deadlineAtEpochMillis,
            nowEpochMillis = nowEpochMillis
        )
        enqueueAll(alerts)
    }

    fun cancelSavedDeadlineAlert(postPrimaryId: String) {
        workManager.cancelUniqueWork(
            ApplicationAlertCalculator.uniqueWorkName(postPrimaryId, ApplicationAlertType.SAVED_48H)
        )
    }

    fun scheduleExamAlerts(
        postPrimaryId: String,
        examDateAtEpochMillis: Long?,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        cancelExamAlerts(postPrimaryId)
        if (examDateAtEpochMillis == null) return
        val alerts = ApplicationAlertCalculator.planExamAlerts(
            postPrimaryId = postPrimaryId,
            examDateAtEpochMillis = examDateAtEpochMillis,
            nowEpochMillis = nowEpochMillis
        )
        enqueueAll(alerts)
    }

    @Suppress("DEPRECATION")
    fun cancelLegacyExam3hAlert(postPrimaryId: String) {
        workManager.cancelUniqueWork(
            ApplicationAlertCalculator.uniqueWorkName(postPrimaryId, ApplicationAlertType.EXAM_3H)
        )
    }

    @Suppress("DEPRECATION")
    fun cancelExamAlerts(postPrimaryId: String) {
        listOf(
            ApplicationAlertType.EXAM_48H,
            ApplicationAlertType.EXAM_3H
        ).forEach { type ->
            workManager.cancelUniqueWork(ApplicationAlertCalculator.uniqueWorkName(postPrimaryId, type))
        }
    }

    fun cancelAllForPost(postPrimaryId: String) {
        cancelFeeAlerts(postPrimaryId)
        cancelSavedDeadlineAlert(postPrimaryId)
        cancelExamAlerts(postPrimaryId)
    }

    private fun enqueueAll(alerts: List<PlannedApplicationAlert>) {
        for (alert in alerts) {
            val request = OneTimeWorkRequestBuilder<ApplicationAlertWorker>()
                .setInitialDelay(alert.delayMillis, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        ApplicationAlertWorker.KEY_POST_ID to alert.postPrimaryId,
                        ApplicationAlertWorker.KEY_ALERT_TYPE to alert.type.name
                    )
                )
                .build()
            workManager.enqueueUniqueWork(
                alert.uniqueWorkName,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
