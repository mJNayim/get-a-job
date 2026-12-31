package com.getajob.tracker.worker

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveApiClient.DeleteVerificationStatus
import com.getajob.tracker.data.remote.GoogleDriveApiClient.DriveOwnershipStatus
import com.getajob.tracker.data.remote.GoogleDriveApiClient.OwnershipInspection
import com.getajob.tracker.data.remote.GoogleDriveException
import com.getajob.tracker.data.remote.DriveTreeDeleteResult
import com.getajob.tracker.domain.DriveFilenameSequencer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure, dependency-injected executor for durable Google Drive recruitment cleanup.
 *
 * Guarantees:
 * - Strictly distinguishes HTTP 404 (`ALREADY_MISSING`) and `TRASHED_INSIDE_ROOT` from genuine
 *   live items outside the active Drive environment root (`OUTSIDE_ROOT` / `TRASHED_OUTSIDE_ROOT`).
 * - Subtracts IDs already deleted/missing in Step 1 (`deleteFolderTreePermanently`) before Step 2
 *   so child files inside a just-deleted folder are NEVER falsely flagged as outside-root!
 * - Persists intermediate progress immediately after Step 1 so retries never re-hit a deleted folder.
 * - Strictly blocks deleting genuine outside-root items and protected folders, while still deleting
 *   other verified in-root items and keeping exact remaining/blocked IDs visible in `pending_deletions`.
 * - Protects any folder or standalone Drive file ID newly referenced by another live recruitment.
 * - Logs anonymized numeric counts only (never names, SMS, User IDs, passwords, tokens, or Drive IDs).
 */
object RecruitmentDeletionExecutor {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val perPostMutexes = ConcurrentHashMap<String, Mutex>()
    // Serializes parent organization folder emptiness checks & cleanup across concurrent deletions!
    private val orgCleanupMutex = Mutex()

    /** Serializes concurrent cleanup triggers (immediate attempt, WorkManager, cold start, Retry) per post. */
    suspend fun <T> withPostLock(postPrimaryId: String, block: suspend () -> T): T {
        val mutex = perPostMutexes.computeIfAbsent(postPrimaryId) { Mutex() }
        return mutex.withLock { block() }
    }

    data class ErrorClassification(
        val userMessage: String,
        val isRetryable: Boolean
    )

    /**
     * Maps temporary vs permanent failures into concise, non-sensitive user status messages.
     * Never exposes raw tokens, Drive IDs, SMS text, or internal stack traces.
     */
    fun classifyError(error: Throwable): ErrorClassification = when (error) {
        is GoogleDriveException.IsolationViolation ->
            ErrorClassification("Cloud deletion blocked for Drive safety.", isRetryable = false)
        is GoogleDriveException.AuthExpired ->
            ErrorClassification("Reconnect Google Drive to finish deleting the cloud folder.", isRetryable = false)
        is GoogleDriveException.HttpError -> when (error.code) {
            401, 403 -> ErrorClassification("Reconnect Google Drive to finish deleting the cloud folder.", isRetryable = false)
            429 -> ErrorClassification("Google Drive is busy. Will retry automatically.", isRetryable = true)
            in 500..599 -> ErrorClassification("Google Drive had a temporary error. Will retry automatically.", isRetryable = true)
            else -> ErrorClassification("Could not finish cloud deletion (HTTP ${error.code}).", isRetryable = true)
        }
        is SocketTimeoutException ->
            ErrorClassification("Connection timed out. Will retry automatically.", isRetryable = true)
        is UnknownHostException, is ConnectException ->
            ErrorClassification("Waiting for internet connection.", isRetryable = true)
        is IOException ->
            ErrorClassification("Waiting for internet connection.", isRetryable = true)
        else ->
            ErrorClassification("Cloud deletion paused temporarily. Will retry automatically.", isRetryable = true)
    }

    fun classifyHttpSummary(summary: String?): String = when {
        summary.isNullOrBlank() -> "Waiting for Google Drive to finish cleanup."
        summary.contains("HTTP 429") -> "Google Drive is busy. Will retry automatically."
        summary.contains("HTTP 5") -> "Google Drive had a temporary error. Will retry automatically."
        summary.contains("SocketTimeout", ignoreCase = true) -> "Connection timed out. Will retry automatically."
        summary.contains("UnknownHost", ignoreCase = true) || summary.contains("ConnectException", ignoreCase = true) ->
            "Waiting for internet connection."
        else -> summary
    }

    enum class Outcome {
        COMPLETED,
        RETRYABLE_FAILURE,
        BLOCKED_FAILURE
    }

    data class ExecutionResult(
        val outcome: Outcome,
        val updatedEntry: PendingDeletionEntity?,
        val deletedCount: Int = 0,
        val alreadyMissingCount: Int = 0,
        val blockedCount: Int = 0,
        val failedCount: Int = 0,
        val skippedSharedCount: Int = 0,
        val orgDeletedCount: Int = 0,
        val orgRetainedSharedCount: Int = 0
    )

    interface Ops {
        suspend fun checkRootOwnership(targetId: String, expectedRootId: String): DriveOwnershipStatus
        suspend fun inspectOwnership(targetId: String, expectedRootId: String): OwnershipInspection =
            OwnershipInspection(checkRootOwnership(targetId, expectedRootId))
        suspend fun deleteFolderTree(folderId: String, protectedIds: Set<String>): DriveTreeDeleteResult
        suspend fun deleteExactIds(fileIds: List<String>, protectedIds: Set<String>): DriveTreeDeleteResult
        suspend fun countPostsUsingFolder(folderId: String): Int
        suspend fun countDocsUsingDriveFile(fileId: String): Int
        suspend fun hasNonTrashedChildren(folderId: String): Boolean = true
        suspend fun hasLiveResourcesInOrg(orgFolderName: String): Boolean = false
        suspend fun findOrgFolderId(orgFolderName: String, expectedRootId: String): String? = null
        suspend fun verifyFolderDeleted(folderId: String): DeleteVerificationStatus =
            DeleteVerificationStatus.CONFIRMED_DELETED
        suspend fun deleteEmptyOrgFolder(orgFolderId: String, protectedIds: Set<String>): DeleteVerificationStatus =
            DeleteVerificationStatus.UNVERIFIED
        suspend fun persistPending(entry: PendingDeletionEntity)
        suspend fun completeLocalPurge(entry: PendingDeletionEntity)
    }

    suspend fun execute(
        entry: PendingDeletionEntity,
        validatedRootId: String,
        protectedBaseIds: Set<String>,
        ops: Ops,
        onLog: ((String) -> Unit)? = null
    ): ExecutionResult {
        if (entry.status == PendingDeletionEntity.STATUS_COMPLETED) {
            return ExecutionResult(Outcome.COMPLETED, entry)
        }

        val remainingIds = decodeIdList(entry.remainingDriveFileIdsJson)
        val initialFolderId = entry.driveFolderId?.takeIf { it.isNotBlank() }

        if (initialFolderId == null && remainingIds.isEmpty()) {
            ops.completeLocalPurge(entry)
            return ExecutionResult(Outcome.COMPLETED, entry.copy(status = PendingDeletionEntity.STATUS_COMPLETED))
        }

        val protectedIds = buildSet {
            add(validatedRootId)
            addAll(protectedBaseIds)
            entry.driveRootFolderId?.takeIf { it.isNotBlank() }?.let(::add)
            if (initialFolderId != null && ops.countPostsUsingFolder(initialFolderId) >= 1) {
                add(initialFolderId)
            }
        }

        val startMs = System.currentTimeMillis()
        var ownershipMs = 0L
        var deleteMs = 0L
        var orgCleanupMs = 0L
        var workingEntry = entry
        var activeFolderId: String? = initialFolderId
        val resolvedIdsInStep1 = HashSet<String>()
        val candidateOrgFolderIds = LinkedHashSet<String>()
        var deletedCount = 0
        var alreadyMissingCount = 0
        var skippedSharedCount = 0
        var orgDeletedCount = 0
        var orgRetainedSharedCount = 0
        val nextRemaining = LinkedHashSet<String>()
        val blockedIds = LinkedHashSet<String>()
        var blockedFolderId: String? = null
        var stepError: String? = null
        var madeProgress = false

        // Phase 1: Inspect Step 1 folder and Step 2 standalone candidates concurrently (single RTT wave!).
        val preCandidateIds = if (entry.status == PendingDeletionEntity.STATUS_PARTIAL) {
            remainingIds.distinct().filter { it.isNotBlank() }
        } else {
            remainingIds.filterNot { it == initialFolderId }.distinct().filter { it.isNotBlank() }
        }
        val shouldInspectFolder = initialFolderId != null && entry.status != PendingDeletionEntity.STATUS_PARTIAL
        val ownStart = System.currentTimeMillis()
        val (prefetchedFolderInspection, prefetchedFileInspections) = coroutineScope {
            val folderDef = if (shouldInspectFolder && initialFolderId !in protectedIds) {
                async { initialFolderId!! to ops.inspectOwnership(initialFolderId, validatedRootId) }
            } else null
            val fileDefs = preCandidateIds.mapNotNull { id ->
                if (id in protectedIds) null
                else async {
                    if (ops.countDocsUsingDriveFile(id) >= 1) id to null
                    else id to ops.inspectOwnership(id, validatedRootId)
                }
            }
            (folderDef?.await()?.second) to fileDefs.awaitAll().toMap()
        }
        ownershipMs += System.currentTimeMillis() - ownStart

        // Step 1 & Step 2 execute in parallel for independent targets (child files of initialFolderId
        // are excluded from Step 2 automatically using directParentIds!).
        val folderTreeDeferred = if (shouldInspectFolder) {
            if (initialFolderId in protectedIds) {
                if (ops.countPostsUsingFolder(initialFolderId) >= 1) {
                    skippedSharedCount++
                    activeFolderId = null
                    madeProgress = true
                } else {
                    blockedFolderId = initialFolderId
                    stepError = "Blocked deleting a protected Drive folder."
                }
                null
            } else {
                val folderInspection = prefetchedFolderInspection ?: OwnershipInspection(DriveOwnershipStatus.OUTSIDE_ROOT)
                folderInspection.directParentIds
                    .filter { it.isNotBlank() && it != validatedRootId && it !in protectedIds }
                    .forEach { candidateOrgFolderIds.add(it) }
                onLog?.invoke("step=folder status=${folderInspection.status.name}")
                when (folderInspection.status) {
                    DriveOwnershipStatus.INSIDE_ROOT,
                    DriveOwnershipStatus.TRASHED_INSIDE_ROOT -> folderInspection
                    DriveOwnershipStatus.ALREADY_MISSING -> {
                        alreadyMissingCount++
                        resolvedIdsInStep1.add(initialFolderId)
                        activeFolderId = null
                        madeProgress = true
                        null
                    }
                    DriveOwnershipStatus.OUTSIDE_ROOT,
                    DriveOwnershipStatus.TRASHED_OUTSIDE_ROOT -> {
                        blockedFolderId = initialFolderId
                        null
                    }
                }
            }
        } else null

        val safeStandaloneIds = ArrayList<String>()
        for (id in preCandidateIds) {
            if (id in protectedIds) {
                blockedIds.add(id)
                continue
            }
            if (!prefetchedFileInspections.containsKey(id)) continue
            val inspection = prefetchedFileInspections[id]
            if (inspection == null) {
                skippedSharedCount++
                madeProgress = true
                continue
            }
            // Skip files whose direct parent IS initialFolderId — Step 1 deletes them with the folder tree!
            if (folderTreeDeferred != null && initialFolderId in inspection.directParentIds) {
                resolvedIdsInStep1.add(id)
                continue
            }
            when (inspection.status) {
                DriveOwnershipStatus.INSIDE_ROOT,
                DriveOwnershipStatus.TRASHED_INSIDE_ROOT -> {
                    inspection.directParentIds
                        .filter { it.isNotBlank() && it != validatedRootId && it !in protectedIds }
                        .forEach { candidateOrgFolderIds.add(it) }
                    safeStandaloneIds.add(id)
                }
                DriveOwnershipStatus.ALREADY_MISSING -> {
                    alreadyMissingCount++
                    madeProgress = true
                }
                DriveOwnershipStatus.OUTSIDE_ROOT,
                DriveOwnershipStatus.TRASHED_OUTSIDE_ROOT -> {
                    onLog?.invoke("step=file status=${inspection.status.name} action=blocked")
                    blockedIds.add(id)
                }
            }
        }

        if (folderTreeDeferred != null || safeStandaloneIds.isNotEmpty()) {
            val delStart = System.currentTimeMillis()
            val (treeRes, filesRes) = coroutineScope {
                val tDef = if (folderTreeDeferred != null && initialFolderId != null) {
                    async { ops.deleteFolderTree(initialFolderId, protectedIds) }
                } else null
                val fDef = if (safeStandaloneIds.isNotEmpty()) {
                    async { ops.deleteExactIds(safeStandaloneIds, protectedIds) }
                } else null
                tDef?.await() to fDef?.await()
            }
            deleteMs += System.currentTimeMillis() - delStart

            if (treeRes != null && initialFolderId != null) {
                deletedCount += treeRes.deletedIds.size
                alreadyMissingCount += treeRes.alreadyMissingIds.size
                resolvedIdsInStep1.addAll(treeRes.deletedIds)
                resolvedIdsInStep1.addAll(treeRes.alreadyMissingIds)
                resolvedIdsInStep1.add(initialFolderId)
                if (treeRes.isComplete) {
                    activeFolderId = null
                    madeProgress = true
                } else {
                    if (initialFolderId !in treeRes.remainingFailedIds) activeFolderId = null
                    nextRemaining.addAll(treeRes.remainingFailedIds)
                    stepError = treeRes.errorSummary
                    madeProgress = madeProgress || treeRes.deletedIds.isNotEmpty() || treeRes.alreadyMissingIds.isNotEmpty()
                }
            }

            if (filesRes != null) {
                deletedCount += filesRes.deletedIds.size
                alreadyMissingCount += filesRes.alreadyMissingIds.size
                if (filesRes.deletedIds.isNotEmpty() || filesRes.alreadyMissingIds.isNotEmpty()) {
                    madeProgress = true
                }
                if (!filesRes.isComplete) {
                    nextRemaining.addAll(filesRes.remainingFailedIds)
                    if (stepError == null) stepError = filesRes.errorSummary
                }
            }

            // Persist intermediate partial progress when some targets remain.
            val pendingAfterDeletes = (nextRemaining + blockedIds).distinct()
            if (pendingAfterDeletes.isNotEmpty() && activeFolderId == null) {
                workingEntry = workingEntry.copy(
                    driveFolderId = null,
                    remainingDriveFileIdsJson = json.encodeToString(pendingAfterDeletes),
                    status = PendingDeletionEntity.STATUS_PARTIAL
                )
                ops.persistPending(workingEntry)
            }
        }

        // Step 3: Verify deleted recruitment folder (404) IN PARALLEL with parent org emptiness check,
        // then safely remove parent organization folder (`ACC`, `CCFFD`, `BEPZA`, ...) ONLY when:
        // - All recruitment-specific child deletions AND post-folder verification succeeded cleanly
        // - Parent is a DIRECT child of validatedRootId and NOT a protected global folder
        // - Drive reports zero remaining non-trashed children
        // - No other live recruitment/document in Room uses that organization folder
        // Serialized across concurrent deletions via orgCleanupMutex!
        val deletedPostFolderToVerify = initialFolderId?.takeIf {
            folderTreeDeferred != null && activeFolderId == null && it in resolvedIdsInStep1
        }
        if (blockedFolderId == null && blockedIds.isEmpty() && nextRemaining.isEmpty()) {
            val orgStart = System.currentTimeMillis()
            orgCleanupMutex.withLock {
                if (candidateOrgFolderIds.isEmpty() && entry.orgName.isNotBlank()) {
                    val sanitizedOrg = DriveFilenameSequencer.buildOrganizationFolderName(entry.orgName)
                    if (sanitizedOrg !in GoogleDriveApiClient.PROTECTED_GLOBAL_FOLDER_NAMES) {
                        ops.findOrgFolderId(sanitizedOrg, validatedRootId)?.let { foundId ->
                            if (foundId != validatedRootId && foundId !in protectedIds) {
                                candidateOrgFolderIds.add(foundId)
                            }
                        }
                    }
                }
                for (orgId in candidateOrgFolderIds) {
                    if (orgId == validatedRootId || orgId in protectedIds) continue
                    val orgInspection = ops.inspectOwnership(orgId, validatedRootId)
                    if (orgInspection.status == DriveOwnershipStatus.ALREADY_MISSING) continue
                    if (orgInspection.status != DriveOwnershipStatus.INSIDE_ROOT &&
                        orgInspection.status != DriveOwnershipStatus.TRASHED_INSIDE_ROOT
                    ) {
                        continue
                    }
                    // Strictly require DIRECT child of active environment root and non-protected folder name!
                    val isDirectChildOfRoot = validatedRootId in orgInspection.directParentIds
                    val orgNameSafe = !orgInspection.name.isNullOrBlank() &&
                        orgInspection.name !in GoogleDriveApiClient.PROTECTED_GLOBAL_FOLDER_NAMES
                    val isFolder = orgInspection.mimeType == null ||
                        orgInspection.mimeType == GoogleDriveApiClient.FOLDER_MIME_TYPE
                    if (!isDirectChildOfRoot || !orgNameSafe || !isFolder) continue

                    val localOrgBusy = orgInspection.name?.let { ops.hasLiveResourcesInOrg(it) } == true
                    // Overlap GET verify(post_folder) with GET hasNonTrashedChildren(org_folder) in a single RTT!
                    val (postVerifyStatus, hasChildren) = coroutineScope {
                        val vDef = if (deletedPostFolderToVerify != null && orgId == candidateOrgFolderIds.first()) {
                            async { ops.verifyFolderDeleted(deletedPostFolderToVerify) }
                        } else null
                        val cDef = if (!localOrgBusy) {
                            async { ops.hasNonTrashedChildren(orgId) }
                        } else null
                        (vDef?.await()) to (cDef?.await() ?: true)
                    }

                    if (postVerifyStatus != null &&
                        postVerifyStatus != DeleteVerificationStatus.CONFIRMED_DELETED &&
                        postVerifyStatus != DeleteVerificationStatus.ALREADY_MISSING &&
                        deletedPostFolderToVerify != null
                    ) {
                        nextRemaining.add(deletedPostFolderToVerify)
                        stepError = when (postVerifyStatus) {
                            DeleteVerificationStatus.STILL_IN_TRASH -> "Folder is still in Google Drive Trash."
                            DeleteVerificationStatus.STILL_PRESENT -> "Folder still exists on Google Drive after delete."
                            else -> "Could not verify permanent folder deletion."
                        }
                        break
                    }

                    if (localOrgBusy || hasChildren) {
                        orgRetainedSharedCount++
                        continue
                    }
                    when (ops.deleteEmptyOrgFolder(orgId, protectedIds)) {
                        DeleteVerificationStatus.CONFIRMED_DELETED -> {
                            orgDeletedCount++
                            deletedCount++
                        }
                        DeleteVerificationStatus.ALREADY_MISSING -> {
                            alreadyMissingCount++
                        }
                        DeleteVerificationStatus.STILL_IN_TRASH,
                        DeleteVerificationStatus.STILL_PRESENT,
                        DeleteVerificationStatus.UNVERIFIED -> {
                            // Do NOT fail silently if an eligible empty org folder refused deletion.
                            nextRemaining.add(orgId)
                            stepError = "Organization folder is still present on Google Drive."
                        }
                    }
                }
                // If no org folder was eligible to overlap verification with, still strictly verify post_folder!
                if (deletedPostFolderToVerify != null &&
                    nextRemaining.isEmpty() &&
                    (candidateOrgFolderIds.isEmpty() || orgDeletedCount == 0 && orgRetainedSharedCount == 0)
                ) {
                    val vStatus = ops.verifyFolderDeleted(deletedPostFolderToVerify)
                    if (vStatus != DeleteVerificationStatus.CONFIRMED_DELETED &&
                        vStatus != DeleteVerificationStatus.ALREADY_MISSING
                    ) {
                        nextRemaining.add(deletedPostFolderToVerify)
                        stepError = "Could not verify permanent folder deletion."
                    }
                }
            }
            orgCleanupMs = System.currentTimeMillis() - orgStart
        }

        val totalMs = System.currentTimeMillis() - startMs
        val allRemaining = (nextRemaining + blockedIds).distinct()
        onLog?.invoke(
            "cleanup totalMs=$totalMs ownershipMs=$ownershipMs deleteMs=$deleteMs orgCleanupMs=$orgCleanupMs " +
                "deleted=$deletedCount missing=$alreadyMissingCount orgDeleted=$orgDeletedCount " +
                "orgRetained=$orgRetainedSharedCount blocked=${blockedIds.size + if (blockedFolderId != null) 1 else 0} " +
                "failed=${nextRemaining.size} sharedSkipped=$skippedSharedCount"
        )

        if (blockedFolderId != null || blockedIds.isNotEmpty()) {
            val blockedMsg = when {
                stepError != null && blockedFolderId != null && blockedIds.isEmpty() -> stepError
                blockedFolderId != null && blockedIds.isNotEmpty() ->
                    "Blocked deleting a folder and ${blockedIds.size} item(s) outside the active Drive environment root."
                blockedFolderId != null ->
                    "Blocked deleting a folder outside the active Drive environment root."
                else ->
                    "Blocked deleting ${blockedIds.size} item(s) outside the active Drive environment root."
            }
            val nextFolderId = blockedFolderId ?: activeFolderId?.takeIf { it in nextRemaining }
            val updated = workingEntry.copy(
                driveFolderId = nextFolderId,
                remainingDriveFileIdsJson = json.encodeToString(allRemaining),
                status = if (nextFolderId == null || madeProgress) PendingDeletionEntity.STATUS_PARTIAL else PendingDeletionEntity.STATUS_PENDING,
                lastError = blockedMsg,
                retryCount = entry.retryCount + 1
            )
            ops.persistPending(updated)
            return ExecutionResult(
                outcome = Outcome.BLOCKED_FAILURE,
                updatedEntry = updated,
                deletedCount = deletedCount,
                alreadyMissingCount = alreadyMissingCount,
                blockedCount = blockedIds.size + if (blockedFolderId != null) 1 else 0,
                failedCount = nextRemaining.size,
                skippedSharedCount = skippedSharedCount
            )
        }

        if (nextRemaining.isNotEmpty()) {
            val stillHasFolder = activeFolderId != null && activeFolderId in nextRemaining
            val updated = workingEntry.copy(
                driveFolderId = if (stillHasFolder) activeFolderId else null,
                remainingDriveFileIdsJson = json.encodeToString(nextRemaining.toList()),
                status = PendingDeletionEntity.STATUS_PARTIAL,
                lastError = classifyHttpSummary(stepError),
                retryCount = entry.retryCount + 1
            )
            ops.persistPending(updated)
            return ExecutionResult(
                outcome = Outcome.RETRYABLE_FAILURE,
                updatedEntry = updated,
                deletedCount = deletedCount,
                alreadyMissingCount = alreadyMissingCount,
                blockedCount = 0,
                failedCount = nextRemaining.size,
                skippedSharedCount = skippedSharedCount
            )
        }

        ops.completeLocalPurge(workingEntry)
        return ExecutionResult(
            outcome = Outcome.COMPLETED,
            updatedEntry = workingEntry.copy(
                driveFolderId = null,
                remainingDriveFileIdsJson = "[]",
                status = PendingDeletionEntity.STATUS_COMPLETED,
                lastError = null
            ),
            deletedCount = deletedCount,
            alreadyMissingCount = alreadyMissingCount,
            blockedCount = 0,
            failedCount = 0,
            skippedSharedCount = skippedSharedCount,
            orgDeletedCount = orgDeletedCount,
            orgRetainedSharedCount = orgRetainedSharedCount
        )
    }

    internal fun decodeIdList(raw: String): List<String> = runCatching {
        json.decodeFromString<List<String>>(raw)
    }.getOrDefault(emptyList())
}

/**
 * Durable, retry-safe executor for full recruitment deletion including permanent Google Drive
 * recruitment folder + descendant deletion (Drive REST `DELETE`, NOT Trash).
 */
class RecruitmentDeletionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val postPrimaryId = inputData.getString(KEY_POST_ID)?.takeIf { it.isNotBlank() }
            ?: return Result.failure()
        val app = applicationContext as? GetAJobApp ?: return Result.failure()
        return when (runCleanupForPost(app.container, postPrimaryId)) {
            RecruitmentDeletionExecutor.Outcome.COMPLETED -> Result.success()
            RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE -> Result.failure()
            RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE ->
                if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val KEY_POST_ID = "post_primary_id"
        private const val MAX_RETRIES = 4
        private const val INITIAL_BACKOFF_SECONDS = 10L

        fun uniqueWorkName(postPrimaryId: String): String = "delete_recruitment_$postPrimaryId"

        /**
         * Shared serialized cleanup entrypoint invoked by:
         * 1. Immediate in-process attempt right after local deletion (zero JobScheduler delay)
         * 2. Durable `RecruitmentDeletionWorker` backup / connectivity-triggered retry
         * 3. App cold-start recovery (`GetAJobApp.onCreate`)
         * 4. Manual `Retry` button on Documents
         */
        suspend fun runCleanupForPost(
            container: com.getajob.tracker.di.AppContainer,
            postPrimaryId: String,
            userConfirmedReview: Boolean = false
        ): RecruitmentDeletionExecutor.Outcome =
            RecruitmentDeletionExecutor.withPostLock(postPrimaryId) {
                runCleanupForPostLocked(container, postPrimaryId, userConfirmedReview)
            }

        private suspend fun runCleanupForPostLocked(
            container: com.getajob.tracker.di.AppContainer,
            postPrimaryId: String,
            userConfirmedReview: Boolean = false
        ): RecruitmentDeletionExecutor.Outcome {
            val db = container.databaseProvider()
            val pendingDao = db.pendingDeletionDao()
            val entry = pendingDao.getByPostId(postPrimaryId)
                ?: return RecruitmentDeletionExecutor.Outcome.COMPLETED

            if (entry.status == PendingDeletionEntity.STATUS_COMPLETED) {
                return RecruitmentDeletionExecutor.Outcome.COMPLETED
            }
            // Critical safeguard: restored pending deletions NEVER execute automatically!
            if (entry.status == PendingDeletionEntity.STATUS_RESTORED_REVIEW) {
                if (!userConfirmedReview) {
                    return RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
                }
                pendingDao.upsert(
                    entry.copy(
                        status = PendingDeletionEntity.STATUS_PENDING,
                        lastError = "Confirmed by user — resuming Google Drive cleanup."
                    )
                )
            }

            // Always cancel reminders & remove shared-circular / OCR-cache refs up front (safe & idempotent).
            container.applicationAlertScheduler.cancelAllForPost(postPrimaryId)
            container.sharedCircularStore.removeReference(postPrimaryId)
            container.circularRuleCache.remove(postPrimaryId)

            val remainingIds = RecruitmentDeletionExecutor.decodeIdList(entry.remainingDriveFileIdsJson)
            val folderId = entry.driveFolderId?.takeIf { it.isNotBlank() }
            val hasCloudTargets = folderId != null || remainingIds.isNotEmpty()

            if (!hasCloudTargets) {
                finishLocalPurge(container, postPrimaryId, entry)
                return RecruitmentDeletionExecutor.Outcome.COMPLETED
            }

            val settings = container.settingsRepository.getSettings()
            if (!settings.driveConnected) {
                pendingDao.upsert(
                    entry.copy(
                        status = PendingDeletionEntity.STATUS_PENDING,
                        lastError = "Google Drive is disconnected. Connect your Google account to finish deleting the cloud folder.",
                        retryCount = entry.retryCount + 1
                    )
                )
                return RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
            }

            val auth = container.driveAuthManager.requestAuthorization()
            val accessToken = when (auth) {
                is DriveAuthOutcome.Authorized -> auth.accessToken
                is DriveAuthOutcome.ResolutionRequired,
                is DriveAuthOutcome.AccountPickerRequired -> {
                    pendingDao.upsert(
                        entry.copy(
                            status = PendingDeletionEntity.STATUS_PENDING,
                            lastError = "Reconnect Google Drive to finish deleting the cloud folder.",
                            retryCount = entry.retryCount + 1
                        )
                    )
                    return RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
                }
                is DriveAuthOutcome.Failed -> {
                    pendingDao.upsert(
                        entry.copy(
                            status = PendingDeletionEntity.STATUS_PENDING,
                            lastError = "Waiting for Google Drive (${auth.message}).",
                            retryCount = entry.retryCount + 1
                        )
                    )
                    return RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE
                }
            }

            // Resolve & strictly validate the current environment's Drive root BEFORE any deletion!
            val validatedRootId = try {
                val rootFolder = container.driveApiClient.resolveValidatedRootFolder(
                    accessToken = accessToken,
                    cachedRootFolderId = settings.driveRootFolderId
                )
                if (rootFolder.id != settings.driveRootFolderId) {
                    container.settingsRepository.setDriveFolderIds(rootFolder.id, null, null)
                }
                rootFolder.id
            } catch (e: Exception) {
                val classified = RecruitmentDeletionExecutor.classifyError(e)
                if (e is GoogleDriveException.AuthExpired) {
                    container.driveAuthManager.clearTokenAndMarkReconnect()
                }
                pendingDao.upsert(
                    entry.copy(
                        status = PendingDeletionEntity.STATUS_PENDING,
                        lastError = classified.userMessage,
                        retryCount = entry.retryCount + 1
                    )
                )
                return if (classified.isRetryable) {
                    RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE
                } else {
                    RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
                }
            }

            val protectedBaseIds = setOfNotNull(
                settings.driveRootFolderId,
                settings.driveKitFolderId,
                settings.driveInboxFolderId
            )

            return try {
                val metadataCache = ConcurrentHashMap<String, com.getajob.tracker.data.remote.DriveFileDto>()
                val execRes = RecruitmentDeletionExecutor.execute(
                    entry = entry,
                    validatedRootId = validatedRootId,
                    protectedBaseIds = protectedBaseIds,
                    ops = object : RecruitmentDeletionExecutor.Ops {
                        override suspend fun checkRootOwnership(targetId: String, expectedRootId: String): DriveOwnershipStatus =
                            inspectOwnership(targetId, expectedRootId).status

                        override suspend fun inspectOwnership(targetId: String, expectedRootId: String): OwnershipInspection =
                            container.driveApiClient.inspectOwnershipWithParents(
                                accessToken = accessToken,
                                targetId = targetId,
                                expectedRootId = expectedRootId,
                                allowSelf = false,
                                metadataCache = metadataCache
                            )

                        override suspend fun deleteFolderTree(folderId: String, protectedIds: Set<String>): DriveTreeDeleteResult =
                            container.driveApiClient.deleteFolderTreePermanently(
                                accessToken = accessToken,
                                targetFolderId = folderId,
                                protectedFolderIds = protectedIds,
                                knownRootMeta = metadataCache[folderId],
                                cascadeSingleFolderDelete = true,
                                skipChildListBeforeCascade = true,
                                verifyRootAfterDelete = false // Verified in parallel with org emptiness check in Step 3!
                            )

                        override suspend fun verifyFolderDeleted(folderId: String): DeleteVerificationStatus =
                            container.driveApiClient.verifyPermanentlyDeleted(accessToken, folderId)

                        override suspend fun deleteExactIds(fileIds: List<String>, protectedIds: Set<String>): DriveTreeDeleteResult =
                            container.driveApiClient.deleteExactIdsPermanently(
                                accessToken = accessToken,
                                fileIds = fileIds,
                                protectedIds = protectedIds,
                                verifyEachAfterDelete = false
                            )

                        override suspend fun countPostsUsingFolder(folderId: String): Int =
                            db.jobPostDao().countPostsUsingDriveFolder(folderId)

                        override suspend fun countDocsUsingDriveFile(fileId: String): Int =
                            db.driveDocumentDao().countReferencesToDriveFile(fileId)

                        override suspend fun hasNonTrashedChildren(folderId: String): Boolean =
                            container.driveApiClient.hasNonTrashedChildren(accessToken, folderId)

                        override suspend fun hasLiveResourcesInOrg(orgFolderName: String): Boolean {
                            val activeDocs = db.driveDocumentDao().getAllSnapshot()
                                .filter { !it.driveFileId.isNullOrBlank() }
                                .map { it.postPrimaryId }
                                .toSet()
                            return db.jobPostDao().getAllSnapshot().any { post ->
                                val postOrg = DriveFilenameSequencer.buildOrganizationFolderName(post.shortName ?: post.orgName)
                                postOrg.equals(orgFolderName, ignoreCase = true) &&
                                    (!post.driveFolderId.isNullOrBlank() || post.postPrimaryId in activeDocs)
                            }
                        }

                        override suspend fun findOrgFolderId(orgFolderName: String, expectedRootId: String): String? =
                            container.driveApiClient.findFolder(accessToken, orgFolderName, expectedRootId)?.id

                        override suspend fun deleteEmptyOrgFolder(
                            orgFolderId: String,
                            protectedIds: Set<String>
                        ): DeleteVerificationStatus =
                            container.driveApiClient.deleteSinglePermanentlyAndVerify(
                                accessToken = accessToken,
                                targetId = orgFolderId,
                                protectedIds = protectedIds
                            )

                        override suspend fun persistPending(entry: PendingDeletionEntity) {
                            pendingDao.upsert(entry)
                        }

                        override suspend fun completeLocalPurge(entry: PendingDeletionEntity) {
                            finishLocalPurge(container, postPrimaryId, entry)
                        }
                    },
                    onLog = { msg -> Log.i("RecruitmentDeletion", msg) }
                )
                execRes.outcome
            } catch (e: Exception) {
                val classified = RecruitmentDeletionExecutor.classifyError(e)
                if (e is GoogleDriveException.AuthExpired) {
                    container.driveAuthManager.clearTokenAndMarkReconnect()
                }
                pendingDao.upsert(
                    entry.copy(
                        status = PendingDeletionEntity.STATUS_PENDING,
                        lastError = classified.userMessage,
                        retryCount = entry.retryCount + 1
                    )
                )
                if (classified.isRetryable) {
                    RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE
                } else {
                    RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
                }
            }
        }

        private suspend fun finishLocalPurge(
            container: com.getajob.tracker.di.AppContainer,
            postPrimaryId: String,
            entry: PendingDeletionEntity
        ) {
            container.jobRepository.completeLocalRecruitmentPurge(
                postPrimaryId = postPrimaryId,
                deleteTempFile = { path -> container.pendingUploadCache.deleteFile(path) },
                pendingEntry = entry,
                markCompleted = true,
                isInitialPurge = false
            )
        }

        fun enqueue(
            context: Context,
            postPrimaryId: String,
            requiresNetwork: Boolean,
            replaceExisting: Boolean = false,
            initialDelaySeconds: Long = 0L
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (requiresNetwork) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
                .build()
            val req = OneTimeWorkRequestBuilder<RecruitmentDeletionWorker>()
                .setConstraints(constraints)
                .apply {
                    if (initialDelaySeconds > 0L) {
                        setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
                    }
                }
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, INITIAL_BACKOFF_SECONDS, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_POST_ID to postPrimaryId))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                uniqueWorkName(postPrimaryId),
                if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                req
            )
        }

        fun cancel(context: Context, postPrimaryId: String) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(uniqueWorkName(postPrimaryId))
        }
    }
}
