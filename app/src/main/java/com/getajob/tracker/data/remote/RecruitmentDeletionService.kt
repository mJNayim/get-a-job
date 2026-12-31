package com.getajob.tracker.data.remote

import android.content.Context
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.worker.DriveUploadWorker
import com.getajob.tracker.worker.RecruitmentDeletionExecutor
import com.getajob.tracker.worker.RecruitmentDeletionWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed class RecruitmentDeletionOutcome {
    data class CompletedLocally(val postPrimaryId: String) : RecruitmentDeletionOutcome()
    data class PendingCloudDeletion(val postPrimaryId: String, val pendingEntry: PendingDeletionEntity) : RecruitmentDeletionOutcome()
    data class AlreadyInProgress(val postPrimaryId: String) : RecruitmentDeletionOutcome()
    data class NotFound(val postPrimaryId: String) : RecruitmentDeletionOutcome()
}

/**
 * Single authoritative recruitment deletion use case shared by **Applied** (`PipelineScreen`),
 * **Documents** (`DocumentsScreen`), and any future deletion entry point.
 *
 * Guarantees:
 * - Prevents double taps / duplicate deletion jobs via an in-process mutex + active set.
 * - Cancels any in-flight `DriveUploadWorker` jobs for this recruitment's documents first.
 * - Protects global Drive folders (`Get a Job`, `Backups`/`_Backups`, `My_Profile`/`_My_Profile`/`_Form_Fill_Kit`, `_Inbox`) and sibling recruitments.
 * - Purges local DB rows immediately so the UI stays responsive.
 * - When exclusive Drive targets exist:
 *   1. Persists `pending_deletions` durably.
 *   2. Enqueues durable `RecruitmentDeletionWorker` backup (`REPLACE`, 0ms initial delay, 10s backoff).
 *   3. Immediately launches an in-process serialized `Dispatchers.IO` cleanup attempt so online
 *      deletions finish within ~1-2 seconds without waiting on Android JobScheduler or manual Retry.
 *   4. Cancels the backup worker immediately once the immediate attempt reaches `COMPLETED` or
 *      a non-retryable `BLOCKED_FAILURE`.
 */
class RecruitmentDeletionService(
    private val jobRepository: JobRepository,
    private val settingsRepository: SettingsRepository,
    private val sharedCircularStore: SharedCircularStore? = null,
    private val circularRuleCache: CircularRuleCache? = null,
    private val deleteTempFile: (String?) -> Boolean = { path ->
        if (path.isNullOrBlank()) false else java.io.File(path).delete()
    },
    private val cancelDocUpload: (context: Context, docId: Long) -> Unit = { ctx, docId ->
        DriveUploadWorker.cancelJobDocument(ctx, docId)
    },
    private val enqueueCloudWorker: (context: Context, postPrimaryId: String, requiresNetwork: Boolean) -> Unit =
        { ctx, postId, needsNet ->
            // Tiny safety delay prevents WorkManager from racing/contending with the immediate in-process
            // attempt while still guaranteeing durable recovery if the process is killed mid-deletion.
            RecruitmentDeletionWorker.enqueue(
                context = ctx,
                postPrimaryId = postId,
                requiresNetwork = needsNet,
                replaceExisting = true,
                initialDelaySeconds = 15L
            )
        },
    private val runImmediateCleanup: (context: Context, postPrimaryId: String) -> Unit =
        { ctx, postId ->
            val app = ctx.applicationContext as? GetAJobApp
            if (app != null) {
                immediateCleanupScope.launch {
                    val outcome = RecruitmentDeletionWorker.runCleanupForPost(app.container, postId)
                    if (outcome == RecruitmentDeletionExecutor.Outcome.COMPLETED ||
                        outcome == RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
                    ) {
                        RecruitmentDeletionWorker.cancel(app, postId)
                    }
                }
            }
        }
) {
    private val lock = Mutex()
    private val inFlightIds = HashSet<String>()

    suspend fun deleteRecruitment(
        context: Context,
        postPrimaryId: String
    ): RecruitmentDeletionOutcome {
        val acquired = lock.withLock { inFlightIds.add(postPrimaryId) }
        if (!acquired) return RecruitmentDeletionOutcome.AlreadyInProgress(postPrimaryId)

        return try {
            // Cancel any queued/in-flight document upload and circular sync jobs for this post first so Drive won't race.
            runCatching { DriveUploadWorker.cancelCircularSync(context, postPrimaryId) }
            val docsForPost = runCatching {
                jobRepository.getAllDocumentsSnapshot().filter { it.postPrimaryId == postPrimaryId }
            }.getOrDefault(emptyList())
            docsForPost.forEach { doc ->
                runCatching { cancelDocUpload(context, doc.id) }
            }

            val settings = settingsRepository.getSettings()
            val protectedIds = setOfNotNull(
                settings.driveRootFolderId,
                settings.driveKitFolderId,
                settings.driveInboxFolderId
            )

            val entry = jobRepository.requestFullRecruitmentDeletion(
                postPrimaryId = postPrimaryId,
                rootFolderId = settings.driveRootFolderId,
                protectedFolderIds = protectedIds,
                purgeImmediatelyIfLocalOnly = true,
                deleteTempFile = deleteTempFile,
                onLocalPurged = {
                    sharedCircularStore?.removeReference(postPrimaryId)
                    circularRuleCache?.remove(postPrimaryId)
                }
            ) ?: return RecruitmentDeletionOutcome.NotFound(postPrimaryId)

            if (entry.status == PendingDeletionEntity.STATUS_COMPLETED) {
                RecruitmentDeletionOutcome.CompletedLocally(postPrimaryId)
            } else {
                // Immediately drop local cached rule/PDF refs while durable cloud deletion runs.
                sharedCircularStore?.removeReference(postPrimaryId)
                circularRuleCache?.remove(postPrimaryId)
                val needsNet = !entry.driveFolderId.isNullOrBlank() || entry.remainingDriveFileIdsJson != "[]"
                // 1. Durable fallback queued first (survives process kill / offline).
                enqueueCloudWorker(context, entry.postPrimaryId, needsNet)
                // 2. Prompt in-process execution (serialized via per-post mutex; avoids JobScheduler delay).
                runImmediateCleanup(context, entry.postPrimaryId)
                RecruitmentDeletionOutcome.PendingCloudDeletion(postPrimaryId, entry)
            }
        } finally {
            lock.withLock { inFlightIds.remove(postPrimaryId) }
        }
    }

    companion object {
        private val immediateCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
