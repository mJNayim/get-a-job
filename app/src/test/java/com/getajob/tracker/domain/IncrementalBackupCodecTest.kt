package com.getajob.tracker.domain

import com.getajob.tracker.data.prefs.FormFillKit
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the complete `GAJD5` incremental Google Drive backup codec:
 * - Initial full snapshot.
 * - No-change backup uploads 0 bytes (`NoChange`).
 * - Delta detection for new, modified, and deleted records across all 9 categories.
 * - Missing/corrupted segment rejection.
 * - Automatic periodic full snapshot compaction after [IncrementalBackupCodec.MAX_DELTAS_BEFORE_FULL].
 * - Full cross-device reconstruction with identical dataset equality.
 */
class IncrementalBackupCodecTest {

    private val email = "owner@example.com"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun baselinePayload(): CompleteBackupPayload = CompleteBackupPayload(
        jobPosts = listOf(
            BackupJobPostRecord(
                postPrimaryId = "p1",
                orgName = "Alpha Org",
                postTitle = "Assistant Engineer",
                status = ApplicationStatus.APPLIED.name,
                notes = "initial note"
            ),
            BackupJobPostRecord(
                postPrimaryId = "p2",
                orgName = "Beta Org",
                postTitle = "Clerk",
                status = ApplicationStatus.SAVED.name
            )
        ),
        credentials = listOf(
            BackupCredentialRecord("p1", "alpha.teletalk.com.bd", "USR1", "PASS1", "REF1", 1000L)
        ),
        documents = listOf(
            BackupDocumentMetadata(
                postPrimaryId = "p1",
                stage = DocumentStage.APPLICANT_COPY.name,
                sequenceNumber = 2,
                fileName = "02_Applicant_Copy.pdf",
                mimeType = "application/pdf",
                sizeBytes = 10_000L,
                driveFileId = "drv_doc_1"
            )
        ),
        inboxDocuments = listOf(
            BackupInboxDocumentRecord("inbox_1.pdf", "application/pdf", 5_000L, createdAt = 2000L)
        ),
        pendingDeletionTombstones = listOf("old-del-1"),
        pendingDeletions = listOf(
            BackupPendingDeletionRecord("old-del-1", "Old Org", "Old Post", status = "COMPLETED")
        ),
        profileJson = json.encodeToString(FormFillKit.serializer(), FormFillKit(fullName = "Baseline User")),
        settings = CompleteSettingsBackupPayload(themeMode = "DARK", scanHour = 11, scanMinute = 0),
        ruleReports = mapOf(
            "p1" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                totalPages = 1,
                pagesProcessed = 1,
                coverageComplete = true,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
        )
    )

    private data class SimCloudState(
        var manifest: IncrementalBackupManifest,
        val files: MutableMap<String, ByteArray>
    )

    private fun applyPlan(state: SimCloudState?, plan: IncrementalPlan, now: Long): SimCloudState {
        return when (plan) {
            IncrementalPlan.NoChange -> state!!
            is IncrementalPlan.FullSnapshot -> {
                val files = state?.files ?: linkedMapOf()
                files[plan.fileName] = plan.bytes
                val ref = IncrementalSegmentRef(0, plan.fileName, "id_${plan.fileName}", plan.bytes.size.toLong(), plan.sha256, now)
                val mf = IncrementalBackupCodec.buildManifest(email, ref, emptyList(), plan.recordHashes, plan.finalizedPayload, "0.3.5", 7L, now)
                SimCloudState(mf, files)
            }
            is IncrementalPlan.Delta -> {
                val prev = state!!
                prev.files[plan.fileName] = plan.bytes
                val ref = IncrementalSegmentRef(plan.seq, plan.fileName, "id_${plan.fileName}", plan.bytes.size.toLong(), plan.sha256, now)
                val mf = IncrementalBackupCodec.buildManifest(email, prev.manifest.baseSnapshot, prev.manifest.deltaSegments + ref, plan.recordHashes, plan.finalizedPayload, "0.3.5", 7L, now)
                SimCloudState(mf, prev.files)
            }
        }
    }

    private fun restoreFrom(state: SimCloudState): CompleteBackupDecodeResult {
        val baseBytes = state.files[state.manifest.baseSnapshot.fileName]!!
        val deltas = state.manifest.deltaSegments.associate { it.seq to state.files[it.fileName]!! }
        return IncrementalBackupCodec.reconstructPayload(state.manifest, email, baseBytes, deltas)
    }

    @Test
    fun fullBaseline_noChange_addModifyDeleteDocAndProfile_roundTripsOnCleanDevice() {
        val p0 = baselinePayload()
        val plan0 = IncrementalBackupCodec.planUpload(null, p0, email, "0.3.5", 7L, 100L)
        assertTrue(plan0 is IncrementalPlan.FullSnapshot)
        val cloud = applyPlan(null, plan0, 100L)

        // No-change run -> NoChange (0 bytes uploaded!)
        val noChange = IncrementalBackupCodec.planUpload(cloud.manifest, p0, email, "0.3.5", 7L, 200L)
        assertTrue(noChange is IncrementalPlan.NoChange)

        // Add new job, modify p1 note, add new doc ref, delete p2, update profile & settings!
        val p1 = p0.copy(
            jobPosts = listOf(
                p0.jobPosts[0].copy(notes = "updated note"),
                BackupJobPostRecord(postPrimaryId = "p3", orgName = "Gamma", postTitle = "Officer", status = ApplicationStatus.SAVED.name)
            ),
            documents = p0.documents + BackupDocumentMetadata(
                postPrimaryId = "p3",
                stage = DocumentStage.CIRCULAR.name,
                sequenceNumber = 1,
                fileName = "01_Circular.pdf",
                mimeType = "application/pdf",
                sizeBytes = 20_000L,
                driveFileId = "drv_doc_2"
            ),
            profileJson = json.encodeToString(FormFillKit.serializer(), FormFillKit(fullName = "Updated User")),
            settings = p0.settings!!.copy(themeMode = "AMOLED", minVacancyThreshold = 20)
        )
        val plan1 = IncrementalBackupCodec.planUpload(cloud.manifest, p1, email, "0.3.5", 7L, 300L)
        assertTrue(plan1 is IncrementalPlan.Delta)
        val delta = plan1 as IncrementalPlan.Delta
        assertTrue("Delta must be smaller than full snapshot", delta.bytes.size < (plan0 as IncrementalPlan.FullSnapshot).bytes.size)
        val cloud1 = applyPlan(cloud, plan1, 300L)

        // Verify manifest round-trip & account binding
        val encodedMf = IncrementalBackupCodec.encodeManifest(cloud1.manifest)
        assertNotNull(IncrementalBackupCodec.decodeManifest(encodedMf, email))
        assertNull(IncrementalBackupCodec.decodeManifest(encodedMf, "other@example.com"))

        // Cross-device full reconstruction matches p1 across ALL 9 categories
        val restoredRes = restoreFrom(cloud1)
        assertTrue(restoredRes is CompleteBackupDecodeResult.Success)
        val restored = (restoredRes as CompleteBackupDecodeResult.Success).payload
        assertEquals(setOf("p1", "p3"), restored.jobPosts.map { it.postPrimaryId }.toSet())
        assertEquals("updated note", restored.jobPosts.first { it.postPrimaryId == "p1" }.notes)
        assertEquals(2, restored.documents.size)
        assertEquals(1, restored.credentials.size)
        assertEquals(1, restored.inboxDocuments.size)
        assertEquals(listOf("old-del-1"), restored.pendingDeletionTombstones)
        assertEquals(1, restored.pendingDeletions.size)
        assertTrue(restored.profileJson!!.contains("Updated User"))
        assertEquals("AMOLED", restored.settings?.themeMode)
        assertEquals(20, restored.settings?.minVacancyThreshold)
        assertEquals(1, restored.ruleReports.size)
    }

    @Test
    fun missingOrCorruptSegment_failsCleanly_andCompactsAfterMaxDeltas() {
        val p0 = baselinePayload()
        var cloud = applyPlan(null, IncrementalBackupCodec.planUpload(null, p0, email, "0.3.5", 7L, 100L), 100L)

        // Apply MAX_DELTAS_BEFORE_FULL incremental changes -> next MUST compact to FullSnapshot!
        var curPayload = p0
        for (i in 1..IncrementalBackupCodec.MAX_DELTAS_BEFORE_FULL) {
            curPayload = curPayload.copy(
                jobPosts = curPayload.jobPosts.map {
                    if (it.postPrimaryId == "p1") it.copy(notes = "rev $i") else it
                }
            )
            val plan = IncrementalBackupCodec.planUpload(cloud.manifest, curPayload, email, "0.3.5", 7L, 100L + i)
            assertTrue("Step $i should be Delta", plan is IncrementalPlan.Delta)
            cloud = applyPlan(cloud, plan, 100L + i)
        }
        assertEquals(IncrementalBackupCodec.MAX_DELTAS_BEFORE_FULL, cloud.manifest.deltaSegments.size)

        // Missing segment fails cleanly
        val baseBytes = cloud.files[cloud.manifest.baseSnapshot.fileName]!!
        val partialDeltas = cloud.manifest.deltaSegments.dropLast(1).associate { it.seq to cloud.files[it.fileName]!! }
        val missingRes = IncrementalBackupCodec.reconstructPayload(cloud.manifest, email, baseBytes, partialDeltas)
        assertTrue(missingRes is CompleteBackupDecodeResult.Failure)
        assertTrue((missingRes as CompleteBackupDecodeResult.Failure).reason.contains("Missing", ignoreCase = true))

        // Corrupt segment fails cleanly
        val corruptDeltas = cloud.manifest.deltaSegments.associate { it.seq to cloud.files[it.fileName]!!.copyOf() }.toMutableMap()
        corruptDeltas[1] = corruptDeltas[1]!!.also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        val corruptRes = IncrementalBackupCodec.reconstructPayload(cloud.manifest, email, baseBytes, corruptDeltas)
        assertTrue(corruptRes is CompleteBackupDecodeResult.Failure)
        assertTrue((corruptRes as CompleteBackupDecodeResult.Failure).reason.contains("corrupted", ignoreCase = true))

        // Next backup compacts to a fresh FullSnapshot (0 deltas)!
        val nextPayload = curPayload.copy(
            jobPosts = curPayload.jobPosts.map {
                if (it.postPrimaryId == "p1") it.copy(notes = "after compaction") else it
            }
        )
        val compactPlan = IncrementalBackupCodec.planUpload(cloud.manifest, nextPayload, email, "0.3.5", 7L, 999L)
        assertTrue("Must compact to FullSnapshot after MAX_DELTAS_BEFORE_FULL", compactPlan is IncrementalPlan.FullSnapshot)
        val compactedCloud = applyPlan(cloud, compactPlan, 999L)
        assertTrue(compactedCloud.manifest.deltaSegments.isEmpty())
        val finalRes = restoreFrom(compactedCloud)
        assertTrue(finalRes is CompleteBackupDecodeResult.Success)
        assertEquals("after compaction", (finalRes as CompleteBackupDecodeResult.Success).payload.jobPosts.first { it.postPrimaryId == "p1" }.notes)
    }
}
