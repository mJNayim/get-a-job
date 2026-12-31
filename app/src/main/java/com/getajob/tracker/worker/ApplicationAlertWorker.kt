package com.getajob.tracker.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.domain.ApplicationAlertType
import com.getajob.tracker.domain.ApplicationStatus

class ApplicationAlertWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val postId = inputData.getString(KEY_POST_ID) ?: return Result.success()
        val typeName = inputData.getString(KEY_ALERT_TYPE) ?: return Result.success()
        val alertType = runCatching { ApplicationAlertType.valueOf(typeName) }.getOrNull()
            ?: return Result.success()

        val container = (applicationContext as GetAJobApp).container
        val post = container.databaseProvider().jobPostDao().getById(postId) ?: return Result.success()

        val settings = runCatching { container.settingsRepository.getSettings() }.getOrNull()
        // Re-check current state so cancelled/archived jobs or muted categories never emit stale alerts.
        // Fee-management alerts were retired in Pass C and are never emitted.
        @Suppress("DEPRECATION")
        val stillRelevant = when (alertType) {
            ApplicationAlertType.FEE_24H,
            ApplicationAlertType.FEE_6H,
            ApplicationAlertType.FEE_1H,
            ApplicationAlertType.EXAM_3H -> false
            ApplicationAlertType.SAVED_48H ->
                settings?.notifySavedReminders != false &&
                    post.status == ApplicationStatus.SAVED &&
                    !post.isDismissed &&
                    post.deadlineAt != null
            ApplicationAlertType.EXAM_48H ->
                settings?.notifyExamReminders != false &&
                    post.status != ApplicationStatus.ARCHIVED &&
                    post.examDateAt != null
        }

        if (stillRelevant) {
            container.applicationNotifier.showAlert(
                postPrimaryId = post.postPrimaryId,
                alertType = alertType,
                orgLabel = post.shortName ?: post.orgName,
                postTitle = post.postTitle
            )
        }
        return Result.success()
    }

    companion object {
        const val KEY_POST_ID = "post_primary_id"
        const val KEY_ALERT_TYPE = "alert_type"
    }
}
