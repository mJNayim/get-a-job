package com.getajob.tracker.worker

import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.remote.DriveTreeDeleteResult
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveApiClient.DeleteVerificationStatus
import com.getajob.tracker.data.remote.GoogleDriveApiClient.DriveOwnershipStatus
import com.getajob.tracker.data.remote.GoogleDriveApiClient.OwnershipInspection
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fully synthetic regression suite for:
 * - Scenario A: single recruitment + empty parent org folder permanently deleted (child-before-parent)
 * - Scenario B: shared org folder preserved while another recruitment remains
 * - Scenario C: last remaining recruitment deleted -> org folder now empty & permanently deleted
 * - Scenario D: concurrent deletions in same org serialized safely (zero race, org deleted exactly once)
 * - Scenario E: previously orphaned empty org folder found via name & cleaned up safely
 * - Protected global folders never deleted
 * - Read-after-delete verification (CONFIRMED_DELETED vs STILL_IN_TRASH vs STILL_PRESENT vs 404 vs 500)
 * - Privacy-safe timing logs (zero raw IDs or org names)
 */
class OrgFolderCleanupAndVerificationTest {

    private class Node(
        val id: String,
        val name: String,
        val parentId: String?,
        val mimeType: String = GoogleDriveApiClient.FOLDER_MIME_TYPE
    )

    private class SyntheticDriveOps(
        private val nodes: MutableMap<String, Node>,
        private val rootId: String = "root",
        private val liveOrgNames: Set<String> = emptySet(),
        private val orgDeleteResultOverride: DeleteVerificationStatus? = null
    ) : RecruitmentDeletionExecutor.Ops {
        val deleteSequence = CopyOnWriteArrayList<String>()
        val orgDeleteCount = AtomicInteger(0)
        val completedCount = AtomicInteger(0)
        val persistedEntries = CopyOnWriteArrayList<PendingDeletionEntity>()

        override suspend fun checkRootOwnership(targetId: String, expectedRootId: String): DriveOwnershipStatus =
            inspectOwnership(targetId, expectedRootId).status

        override suspend fun inspectOwnership(targetId: String, expectedRootId: String): OwnershipInspection {
            val node = synchronized(nodes) { nodes[targetId] }
                ?: return OwnershipInspection(DriveOwnershipStatus.ALREADY_MISSING)
            val parents = listOfNotNull(node.parentId)
            var cursor: Node? = node
            var steps = 0
            while (cursor != null && steps < 10) {
                val p = cursor.parentId ?: break
                if (p == expectedRootId) {
                    return OwnershipInspection(DriveOwnershipStatus.INSIDE_ROOT, parents, node.name, node.mimeType)
                }
                cursor = synchronized(nodes) { nodes[p] }
                steps++
            }
            return OwnershipInspection(DriveOwnershipStatus.OUTSIDE_ROOT, parents, node.name, node.mimeType)
        }

        override suspend fun deleteFolderTree(folderId: String, protectedIds: Set<String>): DriveTreeDeleteResult {
            val deleted = mutableListOf<String>()
            synchronized(nodes) {
                val children = nodes.values.filter { it.parentId == folderId }.map { it.id }
                children.forEach { cid ->
                    nodes.remove(cid)
                    deleteSequence.add(cid)
                    deleted.add(cid)
                }
                if (nodes.remove(folderId) != null) {
                    deleteSequence.add(folderId)
                    deleted.add(folderId)
                }
            }
            return DriveTreeDeleteResult(deleted, emptyList(), emptyList(), folderId)
        }

        override suspend fun deleteExactIds(fileIds: List<String>, protectedIds: Set<String>): DriveTreeDeleteResult {
            val deleted = mutableListOf<String>()
            val missing = mutableListOf<String>()
            for (id in fileIds) {
                synchronized(nodes) {
                    if (nodes.remove(id) != null) {
                        deleteSequence.add(id)
                        deleted.add(id)
                    } else {
                        missing.add(id)
                    }
                }
            }
            return DriveTreeDeleteResult(deleted, missing, emptyList(), "")
        }

        override suspend fun countPostsUsingFolder(folderId: String): Int = 0
        override suspend fun countDocsUsingDriveFile(fileId: String): Int = 0

        override suspend fun hasNonTrashedChildren(folderId: String): Boolean {
            delay(15L) // widen window to stress orgCleanupMutex under Scenario D
            return synchronized(nodes) { nodes.values.any { it.parentId == folderId } }
        }

        override suspend fun hasLiveResourcesInOrg(orgFolderName: String): Boolean = orgFolderName in liveOrgNames

        override suspend fun findOrgFolderId(orgFolderName: String, expectedRootId: String): String? =
            synchronized(nodes) {
                nodes.values.firstOrNull {
                    it.parentId == expectedRootId && it.name.equals(orgFolderName, ignoreCase = true)
                }?.id
            }

        override suspend fun deleteEmptyOrgFolder(
            orgFolderId: String,
            protectedIds: Set<String>
        ): DeleteVerificationStatus {
            orgDeleteResultOverride?.let { return it }
            return synchronized(nodes) {
                if (nodes.values.any { it.parentId == orgFolderId }) {
                    return@synchronized DeleteVerificationStatus.STILL_PRESENT
                }
                if (nodes.remove(orgFolderId) != null) {
                    deleteSequence.add(orgFolderId)
                    orgDeleteCount.incrementAndGet()
                    DeleteVerificationStatus.CONFIRMED_DELETED
                } else {
                    DeleteVerificationStatus.ALREADY_MISSING
                }
            }
        }

        override suspend fun persistPending(entry: PendingDeletionEntity) {
            persistedEntries.add(entry)
        }

        override suspend fun completeLocalPurge(entry: PendingDeletionEntity) {
            completedCount.incrementAndGet()
        }
    }

    @Test
    fun scenarioA_singleRecruitment_deletesChildBeforeEmptyParentOrgFolder_andLogsTimingOnly() = runTest {
        val nodes = mutableMapOf(
            "root" to Node("root", "Get a Job", null),
            "org_syna" to Node("org_syna", "SYNA", "root"),
            "circ_1" to Node("circ_1", "Circular.pdf", "org_syna", "application/pdf"),
            "post_1" to Node("post_1", "Post One", "org_syna"),
            "doc_1" to Node("doc_1", "Applicant_Copy.pdf", "post_1", "application/pdf")
        )
        val ops = SyntheticDriveOps(nodes)
        val logs = mutableListOf<String>()
        val entry = PendingDeletionEntity(
            postPrimaryId = "101",
            orgName = "SYNA",
            postTitle = "Post One",
            driveFolderId = "post_1",
            remainingDriveFileIdsJson = """["doc_1","circ_1"]"""
        )

        val res = RecruitmentDeletionExecutor.execute(entry, "root", setOf("root"), ops) { logs.add(it) }
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, res.outcome)
        assertEquals(1, res.orgDeletedCount)
        assertEquals(0, res.orgRetainedSharedCount)
        // Child files & post folder deleted strictly BEFORE empty parent org folder!
        assertEquals(listOf("doc_1", "post_1", "circ_1", "org_syna"), ops.deleteSequence)
        assertTrue("Only root should remain", nodes.keys == setOf("root"))
        // Verify timing diagnostics without leaking IDs or org names.
        val summary = logs.last()
        assertTrue(summary.contains("totalMs="))
        assertTrue(summary.contains("ownershipMs="))
        assertTrue(summary.contains("deleteMs="))
        assertTrue(summary.contains("orgCleanupMs="))
        assertTrue(summary.contains("orgDeleted=1"))
        assertFalse(summary.contains("SYNA"))
        assertFalse(summary.contains("org_syna"))
    }

    @Test
    fun scenarioBAndC_sharedOrgPreserved_thenDeletedWhenLastRecruitmentRemoved() = runTest {
        val nodes = mutableMapOf(
            "root" to Node("root", "Get a Job", null),
            "org_syna" to Node("org_syna", "SYNA", "root"),
            "post_1" to Node("post_1", "Post One", "org_syna"),
            "post_2" to Node("post_2", "Post Two", "org_syna"),
            "doc_1" to Node("doc_1", "Applicant_Copy.pdf", "post_1", "application/pdf"),
            "doc_2" to Node("doc_2", "Applicant_Copy.pdf", "post_2", "application/pdf")
        )
        val ops = SyntheticDriveOps(nodes)

        // Scenario B: Delete post_1 while post_2 remains -> org_syna MUST stay!
        val res1 = RecruitmentDeletionExecutor.execute(
            PendingDeletionEntity("101", "SYNA", "Post One", driveFolderId = "post_1", remainingDriveFileIdsJson = """["doc_1"]"""),
            "root", setOf("root"), ops
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, res1.outcome)
        assertEquals(0, res1.orgDeletedCount)
        assertEquals(1, res1.orgRetainedSharedCount)
        assertTrue("Shared org folder must be preserved", "org_syna" in nodes)
        assertTrue("Sibling post folder must be untouched", "post_2" in nodes && "doc_2" in nodes)

        // Scenario C: Delete last remaining recruitment post_2 -> org_syna MUST now be removed!
        val res2 = RecruitmentDeletionExecutor.execute(
            PendingDeletionEntity("102", "SYNA", "Post Two", driveFolderId = "post_2", remainingDriveFileIdsJson = """["doc_2"]"""),
            "root", setOf("root"), ops
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, res2.outcome)
        assertEquals(1, res2.orgDeletedCount)
        assertFalse("Empty org folder should now be permanently deleted", "org_syna" in nodes)
    }

    @Test
    fun scenarioD_concurrentDeletionsInSameOrg_serializedSafelyAndDeleteOrgOnce() = runTest {
        val nodes = mutableMapOf(
            "root" to Node("root", "Get a Job", null),
            "org_syna" to Node("org_syna", "SYNA", "root"),
            "post_1" to Node("post_1", "Post One", "org_syna"),
            "post_2" to Node("post_2", "Post Two", "org_syna")
        )
        val ops = SyntheticDriveOps(nodes)
        val j1 = async {
            RecruitmentDeletionExecutor.execute(
                PendingDeletionEntity("101", "SYNA", "Post One", driveFolderId = "post_1", remainingDriveFileIdsJson = "[]"),
                "root", setOf("root"), ops
            )
        }
        val j2 = async {
            RecruitmentDeletionExecutor.execute(
                PendingDeletionEntity("102", "SYNA", "Post Two", driveFolderId = "post_2", remainingDriveFileIdsJson = "[]"),
                "root", setOf("root"), ops
            )
        }
        val r1 = j1.await()
        val r2 = j2.await()
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, r1.outcome)
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, r2.outcome)
        assertEquals(1, ops.orgDeleteCount.get())
        assertFalse("org_syna" in nodes)
    }

    @Test
    fun scenarioE_orphanedEmptyOrgCleaned_andProtectedFoldersNeverDeleted_andTrashNotCompleted() = runTest {
        // E1: Child post already 404, empty org folder still sitting under root -> cleaned safely!
        val orphanNodes = mutableMapOf(
            "root" to Node("root", "Get a Job", null),
            "org_empty" to Node("org_empty", "SYNA", "root")
        )
        val orphanOps = SyntheticDriveOps(orphanNodes)
        val orphanRes = RecruitmentDeletionExecutor.execute(
            PendingDeletionEntity("101", "SYNA", "Old Post", driveFolderId = "gone_post", remainingDriveFileIdsJson = "[]"),
            "root", setOf("root"), orphanOps
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, orphanRes.outcome)
        assertEquals(1, orphanRes.orgDeletedCount)
        assertFalse("org_empty" in orphanNodes)

        // E2: Protected global folder (_My_Profile / _Needs_Review) must NEVER be deleted even if empty!
        val protNodes = mutableMapOf(
            "root" to Node("root", "Get a Job", null),
            "prot" to Node("prot", "_My_Profile", "root"),
            "item" to Node("item", "temp.pdf", "prot", "application/pdf")
        )
        val protOps = SyntheticDriveOps(protNodes)
        val protRes = RecruitmentDeletionExecutor.execute(
            PendingDeletionEntity("102", "_My_Profile", "Temp", driveFolderId = null, remainingDriveFileIdsJson = """["item"]"""),
            "root", setOf("root"), protOps
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.COMPLETED, protRes.outcome)
        assertEquals(0, protRes.orgDeletedCount)
        assertTrue("Protected global folder must never be deleted", "prot" in protNodes)

        // E3: Org folder STILL_IN_TRASH after delete must NOT be falsely marked COMPLETED!
        val trashNodes = mutableMapOf(
            "root" to Node("root", "Get a Job", null),
            "org_trash" to Node("org_trash", "SYNA", "root"),
            "post_t" to Node("post_t", "Post T", "org_trash")
        )
        val trashOps = SyntheticDriveOps(trashNodes, orgDeleteResultOverride = DeleteVerificationStatus.STILL_IN_TRASH)
        val trashRes = RecruitmentDeletionExecutor.execute(
            PendingDeletionEntity("103", "SYNA", "Post T", driveFolderId = "post_t", remainingDriveFileIdsJson = "[]"),
            "root", setOf("root"), trashOps
        )
        assertEquals(RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE, trashRes.outcome)
        assertEquals(0, trashOps.completedCount.get())
        assertTrue(trashRes.updatedEntry?.remainingDriveFileIdsJson?.contains("org_trash") == true)
    }

    @Test
    fun driveClient_readAfterDeleteVerification_distinguishesConfirmedTrashPresentMissingAnd500() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/drive/v3").toString()
            val deletedOnce = mutableSetOf<String>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val id = request.url.encodedPath.substringAfterLast('/')
                    return when (request.method) {
                        "DELETE" -> when (id) {
                            "missing_id" -> MockResponse(code = 404, body = "")
                            "err_500" -> MockResponse(code = 500, body = "")
                            else -> {
                                deletedOnce.add(id)
                                MockResponse(code = 204, body = "")
                            }
                        }
                        "GET" -> when (id) {
                            "ok_id" -> if (id in deletedOnce) MockResponse(code = 404, body = "")
                            else MockResponse(code = 200, body = """{"id":"ok_id","trashed":false}""")
                            "trashed_id" -> MockResponse(code = 200, body = """{"id":"trashed_id","trashed":true}""")
                            "still_live" -> MockResponse(code = 200, body = """{"id":"still_live","trashed":false}""")
                            else -> MockResponse(code = 404, body = "")
                        }
                        else -> MockResponse(code = 404, body = "")
                    }
                }
            }
            val client = GoogleDriveApiClient(OkHttpClient(), apiBaseUrl = base, uploadBaseUrl = base)

            assertEquals(DeleteVerificationStatus.CONFIRMED_DELETED, client.deleteSinglePermanentlyAndVerify("tok", "ok_id"))
            assertEquals(DeleteVerificationStatus.ALREADY_MISSING, client.deleteSinglePermanentlyAndVerify("tok", "missing_id"))
            assertEquals(DeleteVerificationStatus.STILL_IN_TRASH, client.deleteSinglePermanentlyAndVerify("tok", "trashed_id"))
            assertEquals(DeleteVerificationStatus.STILL_PRESENT, client.deleteSinglePermanentlyAndVerify("tok", "still_live"))
            assertEquals(DeleteVerificationStatus.UNVERIFIED, client.deleteSinglePermanentlyAndVerify("tok", "err_500"))
        } finally {
            server.close()
        }
    }
}
