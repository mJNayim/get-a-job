package com.getajob.tracker.worker

import android.content.Context
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.domain.DocumentIntelligence
import com.getajob.tracker.domain.UploadState
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Recoverable background document analysis worker (Pass D).
 * Processes persisted Needs Review entries across process restarts without storing passwords.
 */
class DocumentProcessingWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val inboxId = inputData.getLong(KEY_INBOX_ID, -1L)
        if (inboxId <= 0L) return Result.failure()

        val container = (applicationContext as GetAJobApp).container
        val inboxDao = container.databaseProvider().inboxDocumentDao()
        val row = inboxDao.getById(inboxId) ?: return Result.success()

        val stagedFile = row.localTempPath?.let(::File)?.takeIf { it.exists() }
            ?: row.sourceUri?.let { raw ->
                runCatching {
                    container.pendingUploadCache.stageFromUri(
                        applicationContext.contentResolver,
                        Uri.parse(raw)
                    ).file
                }.getOrNull()
            }

        if (stagedFile == null) {
            inboxDao.upsert(row.copy(processingState = "FAILED", uploadState = UploadState.FAILED))
            return Result.failure()
        }

        inboxDao.upsert(row.copy(processingState = "PROCESSING", localTempPath = stagedFile.absolutePath))

        return try {
            val extracted = container.documentTextPipeline.extractForImport(applicationContext, stagedFile, row.mimeType)
            if (extracted.isFailure) {
                val nextState = when (extracted.status) {
                    com.getajob.tracker.data.doc.ExtractionStatus.OCR_MODEL_UNAVAILABLE -> "OCR_UNAVAILABLE"
                    else -> "FAILED"
                }
                inboxDao.upsert(
                    row.copy(
                        processingState = nextState,
                        extractedSummary = extracted.errorDetail?.take(120),
                        localTempPath = stagedFile.absolutePath
                    )
                )
                return if (extracted.status == com.getajob.tracker.data.doc.ExtractionStatus.OCR_MODEL_UNAVAILABLE &&
                    runAttemptCount < MAX_RETRIES
                ) Result.retry() else Result.failure()
            }
            val info = DocumentIntelligence.analyze(extracted.text, row.fileName)
            // Persist ONLY non-secret summary/classification fields (never raw passwords!).
            val safeInfo = info.toPersistableCopy()
            inboxDao.upsert(
                row.copy(
                    stage = safeInfo.probableStage,
                    detectedOrg = safeInfo.organization,
                    detectedPost = safeInfo.postTitle,
                    extractedSummary = safeInfo.summaryLine().ifBlank { null },
                    confidence = safeInfo.confidence,
                    processingState = "NEEDS_REVIEW",
                    localTempPath = stagedFile.absolutePath
                )
            )
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                inboxDao.upsert(row.copy(processingState = "FAILED"))
                Result.failure()
            }
        }
    }

    companion object {
        const val KEY_INBOX_ID = "inbox_id"
        private const val MAX_RETRIES = 2

        fun enqueue(context: Context, inboxId: Long) {
            val req = OneTimeWorkRequestBuilder<DocumentProcessingWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_INBOX_ID to inboxId))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "doc_process_$inboxId",
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
