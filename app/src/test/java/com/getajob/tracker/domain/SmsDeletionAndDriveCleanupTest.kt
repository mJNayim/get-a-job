package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.remote.DriveTreeDeleteResult
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveApiClient.DriveOwnershipStatus
import com.getajob.tracker.data.remote.GoogleDriveException
import com.getajob.tracker.worker.RecruitmentDeletionExecutor
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Fully synthetic regression suite covering:
 * - Drive ownership classification (404 ALREADY_MISSING vs TRASHED vs genuine OUTSIDE_ROOT)
 * - RecruitmentDeletionExecutor idempotency, Step 1 -> Step 2 child-ID subtraction,
 *   partial persistence, genuine outside-root blocking, sibling protection, retries & restarts
 * - Deterministic SMS re-parsing and safe auto-match across 3x delete + recreate cycles
 *
 * ZERO real SMS text, applicant names, User IDs, passwords, or Drive IDs are used anywhere.
 */
class SmsDeletionAndDriveCleanupTest {

    private val syntheticOrgA = "Synthetic Agency Alpha (SYNA)"
    private val syntheticOrgB = "Synthetic Agency Beta (SYNB)"
    private val syntheticPostExact = "Office Assistant cum Computer Typist"
    private val syntheticPostSibling = "Office Assistant"
    private val syntheticApplicant = "Test Applicant Example"
    private val syntheticUserId = "SYNA9001"
    private val syntheticPassword = "TestPass#2026"

    private val syntheticSmsExactEn =
        "Congrats! $syntheticApplicant, payment completed for $syntheticPostExact of SYNA through . " +
            "User: $syntheticUserId and Pass: $syntheticPassword. For more jobs, visit http://alljobs.teletalk.com.bd"

    private val syntheticSmsSiblingEn =
        "Congrats! $syntheticApplicant, payment completed for $syntheticPostSibling of SYNA through . " +
            "User: SYNA9002 and Pass: SibPass#2026. For more jobs, visit http://alljobs.teletalk.com.bd"

    private fun job(
        id: String,
        orgName: String = syntheticOrgA,
        shortName: String = "SYNA",
        postTitle: String = syntheticPostExact,
        firstSeenAt: Long = 1000L
    ) = JobPostEntity(
        postPrimaryId = id,
        orgName = orgName,
        shortName = shortName,
        postTitle = postTitle,
        rawVacancyText = "5",
        parsedVacancy = 5,
        firstSeenAt = firstSeenAt,
        status = ApplicationStatus.DISCOVERED
    )

    // --- 1. GoogleDriveApiClient.checkRootOwnership classification ---

    @Test
    fun checkRootOwnership_distinguishesInsideMissingTrashedOutsideCycleAndHttpErrors() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/drive/v3").toString()
            val graph = mapOf(
                "root" to """{"id":"root","name":"Get a Job","mimeType":"application/vnd.google-apps.folder","trashed":false}""",
                "org" to """{"id":"org","name":"SYNA","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["root"]}""",
                "post_dir" to """{"id":"post_dir","name":"Post","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["org"]}""",
                "live_child" to """{"id":"live_child","name":"02.pdf","mimeType":"application/pdf","trashed":false,"parents":["post_dir"]}""",
                "trashed_child" to """{"id":"trashed_child","name":"02.pdf","mimeType":"application/pdf","trashed":true,"parents":["post_dir"]}""",
                "trashed_parent" to """{"id":"trashed_parent","name":"Old","mimeType":"application/vnd.google-apps.folder","trashed":true,"parents":["org"]}""",
                "live_under_trashed" to """{"id":"live_under_trashed","name":"x.pdf","mimeType":"application/pdf","trashed":false,"parents":["trashed_parent"]}""",
                "orphan_live" to """{"id":"orphan_live","name":"y.pdf","mimeType":"application/pdf","trashed":false,"parents":["gone_parent"]}""",
                "other_root" to """{"id":"other_root","name":"Get a Job (Debug)","mimeType":"application/vnd.google-apps.folder","trashed":false}""",
                "outside_live" to """{"id":"outside_live","name":"z.pdf","mimeType":"application/pdf","trashed":false,"parents":["other_root"]}""",
                "outside_trashed" to """{"id":"outside_trashed","name":"z.pdf","mimeType":"application/pdf","trashed":true,"parents":["other_root"]}""",
                "cyc_a" to """{"id":"cyc_a","name":"A","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["cyc_b"]}""",
                "cyc_b" to """{"id":"cyc_b","name":"B","mimeType":"application/vnd.google-apps.folder","trashed":false,"parents":["cyc_a"]}"""
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = request.url.encodedPath.substringAfterLast('/')
                    if (id == "err_500") return MockResponse(code = 500, body = "{}")
                    val body = graph[id] ?: return MockResponse(code = 404, body = "{}")
                    return MockResponse(code = 200, body = body)
                }
            }
            val client = GoogleDriveApiClient(httpClient = OkHttpClient(), apiBaseUrl = base, uploadBaseUrl = base)
            val forbidden = setOf("Get a Job (Debug)")

            assertEquals(DriveOwnershipStatus.INSIDE_ROOT, client.checkRootOwnership("tok", "live_child", "root", forbidden))
            assertEquals(DriveOwnershipStatus.ALREADY_MISSING, client.checkRootOwnership("tok", "deleted_404", "root", forbidden))
            assertEquals(DriveOwnershipStatus.TRASHED_INSIDE_ROOT, client.checkRootOwnership("tok", "trashed_child", "root", forbidden))
            assertEquals(DriveOwnershipStatus.TRASHED_OUTSIDE_ROOT, client.checkRootOwnership("tok", "outside_trashed", "root", forbidden))
            assertEquals(DriveOwnershipStatus.OUTSIDE_ROOT, client.checkRootOwnership("tok", "outside_live", "root", forbidden))
            assertEquals(DriveOwnershipStatus.OUTSIDE_ROOT, client.checkRootOwnership("tok", "root", "root", forbidden, allowSelf = false))
            assertEquals(DriveOwnershipStatus.OUTSIDE_ROOT, client.checkRootOwnership("tok", "orphan_live", "root", forbidden))
            assertEquals(DriveOwnershipStatus.OUTSIDE_ROOT, client.checkRootOwnership("tok", "live_under_trashed", "root", forbidden))
            assertEquals(DriveOwnershipStatus.OUTSIDE_ROOT, client.checkRootOwnership("tok", "cyc_a", "root", forbidden))

            // verifyBelongsToRoot stays STRICT (live INSIDE_ROOT only).
            assertTrue(client.verifyBelongsToRoot("tok", "live_child", "root", forbidden))
            assertFalse(client.verifyBelongsToRoot("tok", "deleted_404", "root", forbidden))
            assertFalse(client.verifyBelongsToRoot("tok", "trashed_child", "root", forbidden))
            assertFalse(client.verifyBelongsToRoot("tok", "outside_live", "root", forbidden))

            try {
                client.checkRootOwnership("tok", "err_500", "root", forbidden)
                fail("Expected HTTP 500 to propagate for retry safety")
            } catch (e: GoogleDriveException.HttpError) {
                assertEquals(500, e.code)
            }
        } finally {
            server.close()
        }
    }

    // --- 2. RecruitmentDeletionExecutor lifecycle tests ---

    private class FakeCleanupOps(
        private val ownership: MutableMap<String, DriveOwnershipStatus>,
        private val folderChildren: Map<String, List<String>> = emptyMap(),
        private val failDeletes: MutableSet<String> = mutableSetOf(),
        private val sharedFolders: Set<String> = emptySet(),
        private val sharedFiles: Set<String> = emptySet()
    ) : RecruitmentDeletionExecutor.Ops {
        val checkedIds = mutableListOf<String>()
        val deletedTrees = mutableListOf<String>()
        val deletedExact = mutableListOf<String>()
        val persisted = mutableListOf<PendingDeletionEntity>()
        var completedPurgeCount = 0

        override suspend fun checkRootOwnership(targetId: String, expectedRootId: String): DriveOwnershipStatus {
            checkedIds.add(targetId)
            return ownership[targetId] ?: DriveOwnershipStatus.ALREADY_MISSING
        }

        override suspend fun inspectOwnership(targetId: String, expectedRootId: String): com.getajob.tracker.data.remote.GoogleDriveApiClient.OwnershipInspection {
            val status = checkRootOwnership(targetId, expectedRootId)
            val parent = folderChildren.entries.firstOrNull { targetId in it.value }?.key
            return com.getajob.tracker.data.remote.GoogleDriveApiClient.OwnershipInspection(
                status = status,
                directParentIds = listOfNotNull(parent)
            )
        }

        override suspend fun deleteFolderTree(folderId: String, protectedIds: Set<String>): DriveTreeDeleteResult {
            deletedTrees.add(folderId)
            val targets = folderChildren[folderId].orEmpty() + folderId
            val deleted = mutableListOf<String>()
            val missing = mutableListOf<String>()
            val failed = mutableListOf<String>()
            for (id in targets) {
                when {
                    id in protectedIds || id in failDeletes -> failed.add(id)
                    ownership[id] == DriveOwnershipStatus.ALREADY_MISSING -> missing.add(id)
                    else -> {
                        ownership[id] = DriveOwnershipStatus.ALREADY_MISSING
                        deleted.add(id)
                    }
                }
            }
            return DriveTreeDeleteResult(deleted, missing, failed, folderId, if (failed.isEmpty()) null else "HTTP 500")
        }

        override suspend fun deleteExactIds(fileIds: List<String>, protectedIds: Set<String>): DriveTreeDeleteResult {
            val deleted = mutableListOf<String>()
            val missing = mutableListOf<String>()
            val failed = mutableListOf<String>()
            for (id in fileIds) {
                deletedExact.add(id)
                when {
                    id in protectedIds || id in failDeletes -> failed.add(id)
                    ownership[id] == DriveOwnershipStatus.ALREADY_MISSING -> missing.add(id)
                    else -> {
                        ownership[id] = DriveOwnershipStatus.ALREADY_MISSING
                        deleted.add(id)
                    }
                }
            }
            return DriveTreeDeleteResult(deleted, missing, failed, "", if (failed.isEmpty()) null else "HTTP 500")
        }

        override suspend fun countPostsUsingFolder(folderId: String): Int = if (folderId in sharedFolders) 1 else 0
        override suspend fun countDocsUsingDriveFile(fileId: String): Int = if (fileId in sharedFiles) 1 else 0
        override suspend fun persistPending(entry: PendingDeletionEntity) { persisted.add(entry) }
        override suspend fun completeLocalPurge(entry: PendingDeletionEntity) { completedPurgeCount++ }
    }

    @Test
    fun executor_exactBugRepro_childFileDeletedWithFolderIsNeverFlaggedOutsideRoot() = runTest {
        val entry = PendingDeletionEntity(
            postPrimaryId = "p1",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "folder_p1",
            driveRootFolderId = "root",
            remainingDriveFileIdsJson = """["doc_in_folder"]"""
        )
        val ops = FakeCleanupOps(
            ownership = mutableMapOf(
                "folder_p1" to DriveOwnershipStatus.INSIDE_ROOT,
                "doc_in_folder" to DriveOwnershipStatus.INSIDE_ROOT
            ),
            folderChildren = mapOf("folder_p1" to listOf("doc_in_folder"))
        )
        val logs = mutableListOf<String>()

        val result = RecruitmentDeletionExecutor.execute(entry, "root", setOf("root", "kit", "inbox"), ops) { logs.add(it) }

        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, result.outcome)
        assertEquals(1, ops.completedPurgeCount)
        assertEquals(listOf("folder_p1"), ops.deletedTrees)
        // Both folder_p1 and doc_in_folder are inspected in parallel in Phase 1; doc_in_folder is NEVER blocked as outside-root!
        assertTrue(ops.checkedIds.contains("folder_p1"))
        assertEquals(0, result.blockedCount)
        assertTrue(result.deletedCount >= 2)
        // Verify logs stay strictly anonymized.
        logs.forEach { line ->
            assertFalse(line.contains("SYNA"))
            assertFalse(line.contains("folder_p1"))
            assertFalse(line.contains("doc_in_folder"))
        }
    }

    @Test
    fun executor_handlesStandaloneCircular_missing404_trashedInsideRoot_andGenuineOutsideRoot() = runTest {
        // Case A: Folder + standalone circular inside org folder -> both deleted cleanly.
        val entryA = PendingDeletionEntity(
            postPrimaryId = "pA",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "fA",
            remainingDriveFileIdsJson = """["childA","circA"]"""
        )
        val opsA = FakeCleanupOps(
            ownership = mutableMapOf(
                "fA" to DriveOwnershipStatus.INSIDE_ROOT,
                "childA" to DriveOwnershipStatus.INSIDE_ROOT,
                "circA" to DriveOwnershipStatus.INSIDE_ROOT
            ),
            folderChildren = mapOf("fA" to listOf("childA"))
        )
        val resA = RecruitmentDeletionExecutor.execute(entryA, "root", setOf("root"), opsA)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, resA.outcome)
        assertEquals(listOf("circA"), opsA.deletedExact)
        assertEquals(0, resA.blockedCount)
        assertEquals(0, resA.failedCount)

        // Case B: Folder & file already 404 externally -> idempotent COMPLETED (no false block).
        val entryB = PendingDeletionEntity(
            postPrimaryId = "pB",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "missing_f",
            remainingDriveFileIdsJson = """["missing_doc"]"""
        )
        val opsB = FakeCleanupOps(ownership = mutableMapOf())
        val resB = RecruitmentDeletionExecutor.execute(entryB, "root", setOf("root"), opsB)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, resB.outcome)
        assertEquals(0, resB.blockedCount)
        assertEquals(2, resB.alreadyMissingCount)

        // Case C: Genuine OUTSIDE_ROOT file mixed with safe in-root file -> safe deleted, outside STRICTLY BLOCKED!
        val entryC = PendingDeletionEntity(
            postPrimaryId = "pC",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = null,
            remainingDriveFileIdsJson = """["safe_doc","foreign_doc"]"""
        )
        val opsC = FakeCleanupOps(
            ownership = mutableMapOf(
                "safe_doc" to DriveOwnershipStatus.INSIDE_ROOT,
                "foreign_doc" to DriveOwnershipStatus.OUTSIDE_ROOT
            )
        )
        val resC = RecruitmentDeletionExecutor.execute(entryC, "root", setOf("root"), opsC)
        assertEquals(RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE, resC.outcome)
        assertEquals(listOf("safe_doc"), opsC.deletedExact)
        assertFalse(opsC.deletedExact.contains("foreign_doc"))
        assertEquals(0, opsC.completedPurgeCount)
        assertEquals("""["foreign_doc"]""", resC.updatedEntry?.remainingDriveFileIdsJson)
        assertEquals("Blocked deleting 1 item(s) outside the active Drive environment root.", resC.updatedEntry?.lastError)

        // Case D: Genuine OUTSIDE_ROOT folder -> strictly blocked, zero deletes.
        val entryD = PendingDeletionEntity(
            postPrimaryId = "pD",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "foreign_dir",
            remainingDriveFileIdsJson = "[]"
        )
        val opsD = FakeCleanupOps(ownership = mutableMapOf("foreign_dir" to DriveOwnershipStatus.OUTSIDE_ROOT))
        val resD = RecruitmentDeletionExecutor.execute(entryD, "root", setOf("root"), opsD)
        assertEquals(RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE, resD.outcome)
        assertTrue(opsD.deletedTrees.isEmpty())
        assertEquals(0, opsD.completedPurgeCount)
        assertEquals("Blocked deleting a folder outside the active Drive environment root.", resD.updatedEntry?.lastError)

        // Case E: Trashed inside-root folder -> permanently purged cleanly.
        val entryE = PendingDeletionEntity(
            postPrimaryId = "pE",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "trashed_f",
            remainingDriveFileIdsJson = "[]"
        )
        val opsE = FakeCleanupOps(ownership = mutableMapOf("trashed_f" to DriveOwnershipStatus.TRASHED_INSIDE_ROOT))
        val resE = RecruitmentDeletionExecutor.execute(entryE, "root", setOf("root"), opsE)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, resE.outcome)
        assertEquals(listOf("trashed_f"), opsE.deletedTrees)
    }

    @Test
    fun executor_retryAfterTempFailure_appRestartPartial_sharedProtection_andDuplicateNoOp() = runTest {
        // Temporary failure -> retry succeeds cleanly.
        val entry = PendingDeletionEntity(
            postPrimaryId = "pRetry",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "fRetry",
            remainingDriveFileIdsJson = """["d1"]"""
        )
        val failSet = mutableSetOf("d1", "fRetry")
        val ops = FakeCleanupOps(
            ownership = mutableMapOf(
                "fRetry" to DriveOwnershipStatus.INSIDE_ROOT,
                "d1" to DriveOwnershipStatus.INSIDE_ROOT
            ),
            folderChildren = mapOf("fRetry" to listOf("d1")),
            failDeletes = failSet
        )
        val firstRun = RecruitmentDeletionExecutor.execute(entry, "root", setOf("root"), ops)
        assertEquals(RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE, firstRun.outcome)
        assertEquals(PendingDeletionEntity.STATUS_PARTIAL, firstRun.updatedEntry?.status)
        assertEquals(0, ops.completedPurgeCount)

        // Simulate app restart picking up persisted STATUS_PARTIAL entry after network recovery.
        failSet.clear()
        val persistedAfterCrash = ops.persisted.last()
        val secondRun = RecruitmentDeletionExecutor.execute(persistedAfterCrash, "root", setOf("root"), ops)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, secondRun.outcome)
        assertEquals(1, ops.completedPurgeCount)

        // Duplicate execution on already COMPLETED entry is a safe no-op.
        val dupRun = RecruitmentDeletionExecutor.execute(secondRun.updatedEntry!!, "root", setOf("root"), ops)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, dupRun.outcome)
        assertEquals(1, ops.completedPurgeCount)

        // Sibling-shared folder & file must NEVER be deleted.
        val sharedEntry = PendingDeletionEntity(
            postPrimaryId = "pShared",
            orgName = "SYNA",
            postTitle = syntheticPostExact,
            driveFolderId = "shared_dir",
            remainingDriveFileIdsJson = """["shared_circ"]"""
        )
        val sharedOps = FakeCleanupOps(
            ownership = mutableMapOf(
                "shared_dir" to DriveOwnershipStatus.INSIDE_ROOT,
                "shared_circ" to DriveOwnershipStatus.INSIDE_ROOT
            ),
            sharedFolders = setOf("shared_dir"),
            sharedFiles = setOf("shared_circ")
        )
        val sharedRes = RecruitmentDeletionExecutor.execute(sharedEntry, "root", setOf("root"), sharedOps)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, sharedRes.outcome)
        assertTrue(sharedOps.deletedTrees.isEmpty())
        assertTrue(sharedOps.deletedExact.isEmpty())
        assertEquals(2, sharedRes.skippedSharedCount)
    }

    // --- 3. SMS deterministic re-parsing & 3x delete/recreate lifecycle ---

    @Test
    fun smsLifecycle_threeDeleteRecreateCycles_neverAutoMatchesWrongPostOrLeaksSecrets() {
        val exactPost = job("101", syntheticOrgA, "SYNA", syntheticPostExact)
        val siblingPost = job("102", syntheticOrgA, "SYNA", syntheticPostSibling)
        val otherOrgSamePost = job("201", syntheticOrgB, "SYNB", syntheticPostExact)

        val baselineParsed = SmsPasswordParser.parse(syntheticSmsExactEn)
        assertNotNull(baselineParsed)
        assertEquals(syntheticUserId, baselineParsed?.userId)
        assertEquals(syntheticPassword, baselineParsed?.password)
        assertEquals("SYNA", baselineParsed?.orgHint)
        assertEquals(syntheticPostExact, baselineParsed?.postTitleHint)

        // Duplicate paste without deletion produces identical parse + exact match.
        val dupParsed = SmsPasswordParser.parse(syntheticSmsExactEn)
        assertEquals(baselineParsed, dupParsed)
        val initialMatches = SmsPasswordParser.matchApplications(
            dupParsed!!,
            syntheticSmsExactEn,
            listOf(exactPost, siblingPost, otherOrgSamePost),
            emptyMap()
        )
        assertEquals("101", SmsAutoMatchPolicy.resolve(dupParsed, initialMatches).selectedPostId)

        // Run 3 full delete -> pending -> completed-missing -> recreate cycles.
        for (cycle in 1..3) {
            val parsed = SmsPasswordParser.parse(syntheticSmsExactEn)
            assertEquals("Cycle $cycle parse must be deterministic", baselineParsed, parsed)
            parsed!!

            // A. While deleted and Drive cleanup is PENDING: exact post is hidden; sibling & other-org remain.
            val pendingEntry = PendingDeletionEntity(
                postPrimaryId = "101",
                orgName = "SYNA",
                postTitle = syntheticPostExact,
                driveFolderId = "f$cycle",
                status = PendingDeletionEntity.STATUS_PENDING
            )
            val remainingJobs = listOf(siblingPost, otherOrgSamePost)
            val matchesWhileMissing = SmsPasswordParser.matchApplications(parsed, syntheticSmsExactEn, remainingJobs, emptyMap())
            val pendingSel = SmsAutoMatchPolicy.resolve(parsed, matchesWhileMissing, listOf(pendingEntry))
            assertNull("Cycle $cycle must NEVER auto-select a wrong partial post while pending deletion", pendingSel.selectedPostId)
            assertNotNull(pendingSel.missingExactMatchHint)
            assertTrue(pendingSel.missingExactMatchHint!!.contains("cleanup", ignoreCase = true))
            assertFalse(pendingSel.missingExactMatchHint!!.contains(syntheticApplicant))
            assertFalse(pendingSel.missingExactMatchHint!!.contains(syntheticUserId))
            assertFalse(pendingSel.missingExactMatchHint!!.contains(syntheticPassword))

            // Verify wrong-org same-post candidate is strictly flagged as ORG_CONFLICT (never Exact or plausible match).
            val wrongOrgCandidate = matchesWhileMissing.firstOrNull { it.post.postPrimaryId == "201" }
            if (wrongOrgCandidate != null) {
                assertFalse(wrongOrgCandidate.isExactMatch)
                assertTrue(wrongOrgCandidate.hasOrgConflict)
                assertEquals(MatchTier.ORG_CONFLICT, wrongOrgCandidate.matchTier)
                assertEquals(0, wrongOrgCandidate.score)
                assertTrue(wrongOrgCandidate.matchReason.contains("mismatch", ignoreCase = true))
            }

            // B. After cleanup COMPLETED but before Jobs refresh: still refuses wrong auto-select, gives refresh hint.
            val deletedSel = SmsAutoMatchPolicy.resolve(parsed, matchesWhileMissing, emptyList())
            assertNull("Cycle $cycle must NEVER auto-select a wrong post after deletion", deletedSel.selectedPostId)
            assertNotNull(deletedSel.missingExactMatchHint)
            assertTrue(deletedSel.missingExactMatchHint!!.contains("refresh Jobs", ignoreCase = true))

            // C. Different SMS (sibling post) still matches its own exact recruitment cleanly.
            val sibParsed = SmsPasswordParser.parse(syntheticSmsSiblingEn)!!
            val sibMatches = SmsPasswordParser.matchApplications(sibParsed, syntheticSmsSiblingEn, remainingJobs, emptyMap())
            assertEquals("102", SmsAutoMatchPolicy.resolve(sibParsed, sibMatches).selectedPostId)

            // D. After re-scan recreates post 101: exact match immediately auto-selects cleanly again.
            val recreatedPost = job("101", syntheticOrgA, "SYNA", syntheticPostExact, firstSeenAt = 1000L + cycle * 10_000L)
            val recreatedMatches = SmsPasswordParser.matchApplications(
                parsed,
                syntheticSmsExactEn,
                listOf(recreatedPost, siblingPost, otherOrgSamePost),
                emptyMap()
            )
            val recreatedSel = SmsAutoMatchPolicy.resolve(parsed, recreatedMatches, emptyList())
            assertEquals("101", recreatedSel.selectedPostId)
            assertNull(recreatedSel.missingExactMatchHint)
        }
    }
}
