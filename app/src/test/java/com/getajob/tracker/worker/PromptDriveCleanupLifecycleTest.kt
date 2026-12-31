package com.getajob.tracker.worker

import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.remote.DriveTreeDeleteResult
import com.getajob.tracker.data.remote.GoogleDriveApiClient.DriveOwnershipStatus
import com.getajob.tracker.data.remote.GoogleDriveException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Focused regression suite verifying prompt Drive cleanup execution, serialization,
 * temporary-vs-permanent error classification, and no-delay scheduling contracts.
 * Synthetic data only — zero real Drive IDs, tokens, or credentials.
 */
class PromptDriveCleanupLifecycleTest {

    @Test
    fun classifyError_separatesRetryableTemporaryFailuresFromPermanentBlockers() {
        val offline = RecruitmentDeletionExecutor.classifyError(UnknownHostException("offline"))
        assertTrue(offline.isRetryable)
        assertTrue(offline.userMessage.contains("internet", ignoreCase = true))

        val conn = RecruitmentDeletionExecutor.classifyError(ConnectException("refused"))
        assertTrue(conn.isRetryable)

        val io = RecruitmentDeletionExecutor.classifyError(IOException("broken pipe"))
        assertTrue(io.isRetryable)

        val timeout = RecruitmentDeletionExecutor.classifyError(SocketTimeoutException("timeout"))
        assertTrue(timeout.isRetryable)
        assertTrue(timeout.userMessage.contains("timed out", ignoreCase = true))

        val rateLimit = RecruitmentDeletionExecutor.classifyError(GoogleDriveException.HttpError(429, "HTTP 429"))
        assertTrue(rateLimit.isRetryable)
        assertTrue(rateLimit.userMessage.contains("busy", ignoreCase = true))

        val serverErr = RecruitmentDeletionExecutor.classifyError(GoogleDriveException.HttpError(503, "HTTP 503"))
        assertTrue(serverErr.isRetryable)
        assertTrue(serverErr.userMessage.contains("temporary error", ignoreCase = true))
        assertFalse(serverErr.userMessage.contains("outside", ignoreCase = true))

        val authExp = RecruitmentDeletionExecutor.classifyError(GoogleDriveException.AuthExpired())
        assertFalse(authExp.isRetryable)
        assertTrue(authExp.userMessage.contains("Reconnect", ignoreCase = true))

        val auth401 = RecruitmentDeletionExecutor.classifyError(GoogleDriveException.HttpError(401, "HTTP 401"))
        assertFalse(auth401.isRetryable)

        val auth403 = RecruitmentDeletionExecutor.classifyError(GoogleDriveException.HttpError(403, "HTTP 403"))
        assertFalse(auth403.isRetryable)

        val isolation = RecruitmentDeletionExecutor.classifyError(GoogleDriveException.IsolationViolation("mismatch"))
        assertFalse(isolation.isRetryable)
        assertTrue(isolation.userMessage.contains("blocked", ignoreCase = true))
    }

    @Test
    fun classifyHttpSummary_mapsTransientErrorsWithoutExposingOwnershipMislabel() {
        assertTrue(RecruitmentDeletionExecutor.classifyHttpSummary("HTTP 429 deleting Drive item.").contains("busy"))
        assertTrue(RecruitmentDeletionExecutor.classifyHttpSummary("HTTP 500 deleting Drive item.").contains("temporary error"))
        assertTrue(RecruitmentDeletionExecutor.classifyHttpSummary("SocketTimeoutException").contains("timed out"))
        assertTrue(RecruitmentDeletionExecutor.classifyHttpSummary("UnknownHostException").contains("internet"))
    }

    @Test
    fun withPostLock_serializesConcurrentTriggersForSamePost() = runTest {
        val concurrent = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        val j1 = async {
            RecruitmentDeletionExecutor.withPostLock("synth_post_1") {
                val now = concurrent.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, now) }
                delay(50L)
                concurrent.decrementAndGet()
            }
        }
        val j2 = async {
            RecruitmentDeletionExecutor.withPostLock("synth_post_1") {
                val now = concurrent.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, now) }
                delay(50L)
                concurrent.decrementAndGet()
            }
        }
        j1.await()
        j2.await()
        assertEquals(1, maxConcurrent.get())
    }

    @Test
    fun executor_server500Failure_staysRetryablePartialWithFriendlyMessage() = runTest {
        val entry = PendingDeletionEntity(
            postPrimaryId = "synth_500",
            orgName = "SYNA",
            postTitle = "Synthetic Post",
            driveFolderId = "synth_dir",
            remainingDriveFileIdsJson = "[]"
        )
        var persisted: PendingDeletionEntity? = null
        val res = RecruitmentDeletionExecutor.execute(
            entry = entry,
            validatedRootId = "root",
            protectedBaseIds = setOf("root"),
            ops = object : RecruitmentDeletionExecutor.Ops {
                override suspend fun checkRootOwnership(targetId: String, expectedRootId: String) =
                    DriveOwnershipStatus.INSIDE_ROOT
                override suspend fun deleteFolderTree(folderId: String, protectedIds: Set<String>) =
                    DriveTreeDeleteResult(emptyList(), emptyList(), listOf(folderId), folderId, "HTTP 500 deleting Drive item.")
                override suspend fun deleteExactIds(fileIds: List<String>, protectedIds: Set<String>) =
                    DriveTreeDeleteResult(emptyList(), emptyList(), emptyList(), "")
                override suspend fun countPostsUsingFolder(folderId: String) = 0
                override suspend fun countDocsUsingDriveFile(fileId: String) = 0
                override suspend fun persistPending(entry: PendingDeletionEntity) { persisted = entry }
                override suspend fun completeLocalPurge(entry: PendingDeletionEntity) {
                    error("Must not complete while HTTP 500 failed")
                }
            }
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE, res.outcome)
        assertEquals(PendingDeletionEntity.STATUS_PARTIAL, persisted?.status)
        assertTrue(persisted?.lastError?.contains("temporary error", ignoreCase = true) == true)
        assertFalse(persisted?.lastError?.contains("outside", ignoreCase = true) == true)
    }

    @Test
    fun schedulingContracts_immediateExecution_noInitialDelay_andDurableFallback() {
        val workerSrc = File("src/main/java/com/getajob/tracker/worker/RecruitmentDeletionWorker.kt").readText()
        assertTrue("Direct/retry enqueue default must have zero initial delay", workerSrc.contains("initialDelaySeconds: Long = 0L"))
        assertTrue("Backoff should start at 10 seconds", workerSrc.contains("INITIAL_BACKOFF_SECONDS = 10L"))
        assertTrue("Worker must expose serialized runCleanupForPost entrypoint", workerSrc.contains("suspend fun runCleanupForPost("))
        assertTrue("Worker must expose cancel helper after immediate completion", workerSrc.contains("fun cancel(context: Context, postPrimaryId: String)"))

        val svcSrc = File("src/main/java/com/getajob/tracker/data/remote/RecruitmentDeletionService.kt").readText()
        assertTrue("Service must replace stale WorkManager entries on delete", svcSrc.contains("replaceExisting = true"))
        assertTrue("Service must run immediate cleanup attempt after enqueueing durable fallback", svcSrc.indexOf("enqueueCloudWorker(") in 1 until svcSrc.indexOf("runImmediateCleanup("))
        assertTrue("Service must cancel backup worker on COMPLETED/BLOCKED_FAILURE", svcSrc.contains("RecruitmentDeletionWorker.cancel(app, postId)"))

        val appSrc = File("src/main/java/com/getajob/tracker/GetAJobApp.kt").readText()
        assertTrue("Cold start must immediately resume pending deletions", appSrc.contains("RecruitmentDeletionWorker.runCleanupForPost("))

        val vmSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue("DocumentsViewModel must provide immediate retryPendingDeletion", vmSrc.contains("fun retryPendingDeletion("))

        val screenSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue("Retry button must invoke immediate retryPendingDeletion", screenSrc.contains("viewModel.retryPendingDeletion(context, entry)"))
    }
}
