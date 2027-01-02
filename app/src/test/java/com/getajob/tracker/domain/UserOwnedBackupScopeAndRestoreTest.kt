package com.getajob.tracker.domain

import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.StructuredAddress
import com.getajob.tracker.data.prefs.WorkExperience
import com.getajob.tracker.data.remote.CompleteBackupService
import com.getajob.tracker.data.repository.CompleteRestoreCoordinator
import com.getajob.tracker.data.repository.CompleteRestoreExecutionResult
import com.getajob.tracker.data.repository.CompleteRestoreStoreAdapter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * End-to-end verification of the corrected user-owned backup scope (`GAJP4`),
 * non-double-counted category summaries, isolated empty-database restore, repeat-restore
 * idempotency, pending-deletion review safeguards, legacy pre-fix payload readability,
 * and account-switch metadata clearing.
 *
 * Uses strictly synthetic test records and isolated in-memory stores — never touches
 * production data, credentials, or live Google Drive.
 */
class UserOwnedBackupScopeAndRestoreTest {

    private data class IsolatedStore(
        var jobs: LinkedHashMap<String, JobPostEntity> = LinkedHashMap(),
        var creds: LinkedHashMap<String, JobCredentialEntity> = LinkedHashMap(),
        var docs: MutableList<DriveDocumentEntity> = mutableListOf(),
        var inbox: MutableList<InboxDocumentEntity> = mutableListOf(),
        var pendingDeletions: LinkedHashMap<String, PendingDeletionEntity> = LinkedHashMap(),
        var profile: FormFillKit = FormFillKit(),
        var settings: CompleteSettingsBackupPayload = CompleteSettingsBackupPayload(),
        var ruleReports: LinkedHashMap<String, CircularRuleDetectionReport> = LinkedHashMap()
    ) {
        fun copySnap(): IsolatedStore = IsolatedStore(
            jobs = LinkedHashMap(jobs),
            creds = LinkedHashMap(creds),
            docs = docs.toMutableList(),
            inbox = inbox.toMutableList(),
            pendingDeletions = LinkedHashMap(pendingDeletions),
            profile = profile,
            settings = settings,
            ruleReports = LinkedHashMap(ruleReports)
        )
    }

    /** Mirrors JobRepository.restoreCompleteBackup() semantics on an isolated empty store. */
    private class IsolatedAdapter(val store: IsolatedStore = IsolatedStore()) :
        CompleteRestoreStoreAdapter<IsolatedStore> {

        override suspend fun captureDatabaseSnapshot(): IsolatedStore = store.copySnap()

        override suspend fun restoreDatabase(
            payload: CompleteBackupPayload,
            mode: RestoreMode
        ): CompleteRestoreReport {
            if (mode == RestoreMode.REPLACE) {
                store.docs.clear()
                store.inbox.clear()
                store.creds.clear()
                store.jobs.clear()
                store.pendingDeletions.clear()
            }

            var tombstonesRestored = 0
            val richIds = HashSet<String>()
            for (pd in payload.pendingDeletions.distinctBy { it.postPrimaryId }) {
                if (pd.postPrimaryId.isBlank()) continue
                richIds.add(pd.postPrimaryId)
                if (!store.pendingDeletions.containsKey(pd.postPrimaryId) || mode == RestoreMode.REPLACE) {
                    val isCompleted = pd.status == PendingDeletionEntity.STATUS_COMPLETED
                    store.pendingDeletions[pd.postPrimaryId] = PendingDeletionEntity(
                        postPrimaryId = pd.postPrimaryId,
                        orgName = pd.orgName,
                        postTitle = pd.postTitle,
                        driveFolderId = if (isCompleted) null else pd.driveFolderId,
                        driveRootFolderId = if (isCompleted) null else pd.driveRootFolderId,
                        remainingDriveFileIdsJson = if (isCompleted) "[]" else pd.remainingDriveFileIdsJson,
                        status = if (isCompleted) PendingDeletionEntity.STATUS_COMPLETED
                        else PendingDeletionEntity.STATUS_RESTORED_REVIEW,
                        lastError = if (isCompleted) null else "Restored from backup — confirm before deleting from Google Drive.",
                        retryCount = pd.retryCount.coerceAtLeast(0),
                        requestedAt = pd.requestedAt,
                        completedAt = pd.completedAt
                    )
                    tombstonesRestored++
                }
            }
            for (tid in payload.pendingDeletionTombstones.distinct()) {
                if (tid.isBlank() || tid in richIds || store.pendingDeletions.containsKey(tid)) continue
                store.pendingDeletions[tid] = PendingDeletionEntity(
                    postPrimaryId = tid,
                    orgName = "",
                    postTitle = "",
                    status = PendingDeletionEntity.STATUS_COMPLETED,
                    completedAt = 1_700_000_000_000L
                )
                tombstonesRestored++
            }

            val allTombstones = store.pendingDeletions.keys +
                payload.pendingDeletionTombstones +
                payload.pendingDeletions.map { it.postPrimaryId }

            var jobsRestored = 0
            for (rec in payload.jobPosts.distinctBy { it.postPrimaryId }) {
                if (mode == RestoreMode.MERGE && rec.postPrimaryId in allTombstones) continue
                val parsed = runCatching { ApplicationStatus.valueOf(rec.status) }.getOrDefault(ApplicationStatus.DISCOVERED)
                val existing = if (mode == RestoreMode.REPLACE) null else store.jobs[rec.postPrimaryId]
                store.jobs[rec.postPrimaryId] = if (existing == null) {
                    JobPostEntity(
                        postPrimaryId = rec.postPrimaryId,
                        circularId = rec.circularId,
                        orgName = rec.orgName,
                        shortName = rec.shortName,
                        postTitle = rec.postTitle,
                        postTitleBn = rec.postTitleBn,
                        rawVacancyText = rec.rawVacancyText,
                        parsedVacancy = rec.parsedVacancy,
                        applicationUrl = rec.applicationUrl,
                        circularPdfUrl = rec.circularPdfUrl,
                        admitCardUrl = rec.admitCardUrl,
                        noticeUrl = rec.noticeUrl,
                        resultUrl = rec.resultUrl,
                        publishedAt = rec.publishedAt,
                        deadlineAt = rec.deadlineAt,
                        firstSeenAt = rec.firstSeenAt,
                        status = parsed,
                        formSubmittedAt = rec.formSubmittedAt,
                        examDateAt = rec.examDateAt,
                        driveFolderId = rec.driveFolderId,
                        isDismissed = rec.isDismissed,
                        seenAt = rec.seenAt,
                        rollNumber = rec.rollNumber,
                        examVenue = rec.examVenue,
                        notes = rec.notes,
                        educationReqJson = rec.educationReqJson,
                        reportingTimeText = rec.reportingTimeText,
                        examInstructions = rec.examInstructions,
                        openingAt = rec.openingAt,
                        discoveredDateDhaka = rec.discoveredDateDhaka
                    )
                } else {
                    existing.copy(
                        status = if (existing.status == ApplicationStatus.DISCOVERED || parsed.ordinal > existing.status.ordinal) parsed else existing.status,
                        notes = existing.notes ?: rec.notes,
                        driveFolderId = existing.driveFolderId ?: rec.driveFolderId,
                        formSubmittedAt = existing.formSubmittedAt ?: rec.formSubmittedAt
                    )
                }
                jobsRestored++
            }

            var credsRestored = 0
            for (c in payload.credentials.distinctBy { it.postPrimaryId }) {
                if (mode == RestoreMode.MERGE && c.postPrimaryId in allTombstones) continue
                if (!store.jobs.containsKey(c.postPrimaryId)) continue
                val existing = if (mode == RestoreMode.REPLACE) null else store.creds[c.postPrimaryId]
                if (existing != null && c.updatedAt > 0L && existing.updatedAt > c.updatedAt) continue
                store.creds[c.postPrimaryId] = JobCredentialEntity(
                    postPrimaryId = c.postPrimaryId,
                    teletalkSubdomain = c.teletalkSubdomain,
                    userId = c.userId,
                    password = c.password,
                    paymentRef = c.paymentRef,
                    updatedAt = c.updatedAt
                )
                credsRestored++
            }

            var docsRestored = 0
            for (d in payload.documents) {
                if (mode == RestoreMode.MERGE && d.postPrimaryId in allTombstones) continue
                if (!store.jobs.containsKey(d.postPrimaryId)) continue
                val stage = runCatching { DocumentStage.valueOf(d.stage) }.getOrDefault(DocumentStage.OTHER)
                val dup = if (mode == RestoreMode.REPLACE) false else if (!d.driveFileId.isNullOrBlank()) {
                    store.docs.any { it.postPrimaryId == d.postPrimaryId && it.stage == stage && it.driveFileId == d.driveFileId }
                } else {
                    store.docs.any { it.postPrimaryId == d.postPrimaryId && it.stage == stage && it.fileName == d.fileName }
                }
                if (!dup) {
                    store.docs.add(
                        DriveDocumentEntity(
                            postPrimaryId = d.postPrimaryId,
                            stage = stage,
                            sequenceNumber = d.sequenceNumber,
                            fileName = d.fileName,
                            mimeType = d.mimeType,
                            sizeBytes = d.sizeBytes,
                            driveFileId = d.driveFileId,
                            webViewLink = d.webViewLink,
                            uploadState = if (!d.driveFileId.isNullOrBlank()) UploadState.UPLOADED else UploadState.FAILED,
                            localTempPath = null,
                            uploadedAt = d.uploadedAt
                        )
                    )
                    docsRestored++
                }
            }

            var inboxRestored = 0
            for (inDoc in payload.inboxDocuments) {
                val dup = store.inbox.any {
                    (!inDoc.driveFileId.isNullOrBlank() && it.driveFileId == inDoc.driveFileId) ||
                        (it.fileName == inDoc.fileName && it.sizeBytes == inDoc.sizeBytes && it.createdAt == inDoc.createdAt)
                }
                if (!dup) {
                    store.inbox.add(
                        InboxDocumentEntity(
                            fileName = inDoc.fileName,
                            mimeType = inDoc.mimeType,
                            sizeBytes = inDoc.sizeBytes,
                            stage = runCatching { DocumentStage.valueOf(inDoc.stage) }.getOrDefault(DocumentStage.OTHER),
                            driveFileId = inDoc.driveFileId,
                            webViewLink = inDoc.webViewLink,
                            uploadState = if (!inDoc.driveFileId.isNullOrBlank()) UploadState.UPLOADED else UploadState.FAILED,
                            localTempPath = null,
                            detectedOrg = inDoc.detectedOrg,
                            detectedPost = inDoc.detectedPost,
                            extractedSummary = inDoc.extractedSummary,
                            uploadedAt = inDoc.uploadedAt,
                            createdAt = inDoc.createdAt,
                            processingState = inDoc.processingState,
                            extractedJson = inDoc.extractedJson,
                            confidence = inDoc.confidence
                        )
                    )
                    inboxRestored++
                }
            }

            return CompleteRestoreReport(
                jobsRestored = jobsRestored,
                credentialsRestored = credsRestored,
                documentsRestored = docsRestored,
                inboxDocumentsRestored = inboxRestored,
                tombstonesRestored = tombstonesRestored,
                ruleReportsRestored = 0,
                profileRestored = false,
                settingsRestored = false
            )
        }

        override suspend fun restoreDatabaseSnapshot(snapshot: IsolatedStore) {
            store.jobs = LinkedHashMap(snapshot.jobs)
            store.creds = LinkedHashMap(snapshot.creds)
            store.docs = snapshot.docs.toMutableList()
            store.inbox = snapshot.inbox.toMutableList()
            store.pendingDeletions = LinkedHashMap(snapshot.pendingDeletions)
            store.profile = snapshot.profile
            store.settings = snapshot.settings
            store.ruleReports = LinkedHashMap(snapshot.ruleReports)
        }

        override suspend fun captureProfileSnapshot(): FormFillKit = store.profile
        override suspend fun restoreProfile(kit: FormFillKit) { store.profile = kit }
        override suspend fun captureSettingsSnapshot(): CompleteSettingsBackupPayload = store.settings
        override suspend fun restoreSettings(settings: CompleteSettingsBackupPayload) { store.settings = settings }
        override suspend fun captureRuleReportsSnapshot(): Map<String, CircularRuleDetectionReport> =
            LinkedHashMap(store.ruleReports)

        override suspend fun restoreRuleReports(
            reports: Map<String, CircularRuleDetectionReport>,
            replaceExisting: Boolean
        ): Int {
            if (replaceExisting) store.ruleReports.clear()
            store.ruleReports.putAll(reports)
            return reports.size
        }
    }

    private fun buildRepresentativeDataset(): Pair<CompleteBackupPayload, ByteArray> {
        val saved1 = JobPostEntity("saved_1", "C-S1", "Org Alpha", "OA", "Assistant", null, "10", 10, firstSeenAt = 1L, status = ApplicationStatus.SAVED)
        val saved2 = JobPostEntity("saved_2", "C-S2", "Org Beta", "OB", "Officer", null, "5", 5, firstSeenAt = 2L, status = ApplicationStatus.SAVED)
        val applied1 = JobPostEntity("applied_1", "C-A1", "Org Gamma", "OG", "Typist", null, "20", 20, firstSeenAt = 3L, status = ApplicationStatus.APPLIED, formSubmittedAt = 100L, driveFolderId = "fld_a1", notes = "Synthetic note")
        val applied2 = JobPostEntity("applied_2", "C-A2", "Org Delta", "OD", "Engineer", null, "8", 8, firstSeenAt = 4L, status = ApplicationStatus.ADMIT_CARD, formSubmittedAt = 200L, examDateAt = 9999L, rollNumber = "R101", examVenue = "Synthetic Hall")
        // Overlap: SAVED status AND submitted + has credential -> counts in Saved AND Applied, ONCE in unique total.
        val both1 = JobPostEntity("both_1", "C-B1", "Org Epsilon", "OE", "Analyst", null, "4", 4, firstSeenAt = 5L, status = ApplicationStatus.SAVED, formSubmittedAt = 300L)
        // DISCOVERED listing with a linked circular doc -> retained to preserve document association.
        val docOnly = JobPostEntity("doc_only_1", "C-D1", "Org Zeta", "OZ", "Clerk", null, "12", 12, firstSeenAt = 6L, status = ApplicationStatus.DISCOVERED)
        // 430 public website DISCOVERED listings -> MUST ALL BE EXCLUDED!
        val publicRows = (1..430).map { i ->
            JobPostEntity("public_$i", "PUB-$i", "Public Org $i", "PO$i", "Public Post $i", null, "15", 15, firstSeenAt = 1000L + i, status = ApplicationStatus.DISCOVERED)
        }
        val allJobs = listOf(saved1, saved2, applied1, applied2, both1, docOnly) + publicRows

        val creds = listOf(
            JobCredentialEntity("applied_1", "og.teletalk.com.bd", "SYN_UID_1", "SYN_PW_1", "REF1", 500L),
            JobCredentialEntity("applied_2", "od.teletalk.com.bd", "SYN_UID_2", "SYN_PW_2", "REF2", 600L),
            JobCredentialEntity("both_1", "oe.teletalk.com.bd", "SYN_UID_3", "SYN_PW_3", "REF3", 700L)
        )
        val docs = listOf(
            DriveDocumentEntity(1L, "applied_1", DocumentStage.APPLICANT_COPY, 2, "02_Applicant_Copy.pdf", "application/pdf", 1234L, "drv_app_copy_1", "https://drive.google.com/file/d/drv_app_copy_1", UploadState.UPLOADED, "/cache/pending_uploads/app_copy.tmp", 800L),
            DriveDocumentEntity(2L, "applied_2", DocumentStage.ADMIT_CARD, 4, "04_Admit_Card.pdf", "application/pdf", 2345L, "drv_admit_2", "https://drive.google.com/file/d/drv_admit_2", UploadState.UPLOADED, "/cache/pending_uploads/admit.tmp", 900L),
            DriveDocumentEntity(3L, "doc_only_1", DocumentStage.CIRCULAR, 1, "01_Circular.pdf", "application/pdf", 3456L, "drv_circ_d1", "https://drive.google.com/file/d/drv_circ_d1", UploadState.UPLOADED, null, 910L),
            DriveDocumentEntity(4L, "applied_1", DocumentStage.OTHER, 7, "07_Other.pdf", "application/pdf", 456L, "drv_other_1", "https://drive.google.com/file/d/drv_other_1", UploadState.UPLOADED, null, 920L)
        )
        val inbox = listOf(
            InboxDocumentEntity(10L, "scan_other.pdf", "application/pdf", 789L, DocumentStage.OTHER, "drv_inbox_1", "https://drive.google.com/file/d/drv_inbox_1", UploadState.UPLOADED, "/cache/pending_uploads/inbox.tmp", "content://synthetic/1", "Org Gamma", "Typist", "summary", 930L, 925L)
        )
        val deletions = listOf(
            PendingDeletionEntity("del_pending_1", "Org P", "Pending Post", "fld_p1", "root_1", "[\"f1\"]", PendingDeletionEntity.STATUS_PENDING, null, 1, 1000L, null),
            PendingDeletionEntity("del_partial_1", "Org R", "Partial Post", "fld_r1", "root_1", "[\"f2\"]", PendingDeletionEntity.STATUS_PARTIAL, "offline", 2, 1100L, null),
            PendingDeletionEntity("del_done_1", "Org D", "Done Post", null, null, "[]", PendingDeletionEntity.STATUS_COMPLETED, null, 0, 1200L, 1300L)
        )
        val profile = FormFillKit(
            fullName = "Synthetic Applicant",
            email = "applicant@example.com",
            presentAddressStructured = StructuredAddress(division = "Dhaka", district = "Dhaka", upazila = "Mirpur"),
            sameAsPresentAddress = true,
            qualifications = listOf(
                EducationQualification(
                    id = "q1",
                    level = QualificationLevel.SSC,
                    degreeName = "SSC",
                    subject = "Science",
                    boardOrUniversity = "Dhaka",
                    passingYear = "2018",
                    resultType = ResultType.GPA,
                    resultValue = "5.00",
                    scale = "5.00"
                )
            ),
            qualificationsInitialized = true,
            workExperiences = listOf(WorkExperience("w1", "Example Co", "Intern", "Full-time", "2024-01", "", true, "Testing")),
            photoDriveFileId = "drv_photo_1",
            photoUploadState = UploadState.UPLOADING,
            photoLocalTempPath = "/cache/pending_uploads/photo.jpg",
            signatureDriveFileId = "drv_sig_1",
            signatureUploadState = UploadState.QUEUED,
            signatureLocalTempPath = "/cache/pending_uploads/sig.png"
        )
        val settings = CompleteSettingsBackupPayload(
            themeMode = "AMOLED",
            scanEnabled = true,
            scanHour = 11,
            scanMinute = 30,
            minVacancyThreshold = 25,
            includeKeywords = "Engineer,Officer",
            markedOrgKeys = listOf("OG"),
            autoBackupEnabled = true,
            autoBackupFrequency = "DAILY"
        )
        val ruleReports = mapOf(
            "applied_1" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.DETECTED,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.PROHIBITED,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            ),
            "public_5" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
        )

        val payload = CompleteBackupService.buildUserOwnedPayload(
            allJobs = allJobs,
            allCredentials = creds,
            allDocuments = docs,
            allInboxDocuments = inbox,
            allPendingDeletions = deletions,
            profile = profile,
            settingsPayload = settings,
            allRuleReports = ruleReports,
            appVersionName = "0.3.0",
            appVersionCode = 2L,
            createdAtEpochMillis = 1_798_570_000_000L
        )
        val encoded = CompleteBackupCodec.encodePrivateV4(
            payload = payload,
            accountEmail = "owner@example.com",
            appVersionName = "0.3.0",
            appVersionCode = 2L,
            createdAtEpochMillis = 1_798_570_000_000L
        )
        return payload to encoded
    }

    @Test
    fun userOwnedScope_excludes430PublicRows_countsOverlapOnce_andScrubsTempPaths() {
        val (payload, encoded) = buildRepresentativeDataset()
        val summary = CompleteBackupCodec.summarizePayload(payload)
        val info = CompleteBackupCodec.readPrivateV4Info(encoded)!!

        // Strictly excludes all 430 public DISCOVERED listings AND public_5 OCR report.
        assertEquals(6, payload.jobPosts.size)
        assertTrue(payload.jobPosts.none { it.postPrimaryId.startsWith("public_") })
        assertEquals(0, summary.publicDiscoveredCount)
        assertEquals(1, payload.ruleReports.size)
        assertTrue(payload.ruleReports.containsKey("applied_1"))

        // Accurate non-double-counted category breakdown.
        assertEquals(6, summary.uniqueJobsCount)
        assertEquals(3, summary.savedJobsCount)           // saved_1, saved_2, both_1
        assertEquals(3, summary.appliedJobsCount)         // applied_1, applied_2, both_1
        assertEquals(1, summary.savedAndAppliedOverlapCount) // both_1
        assertEquals(1, summary.otherUserJobsCount)       // doc_only_1
        assertEquals(3, summary.credentialsCount)
        assertEquals(4, summary.jobDocumentsCount)
        assertEquals(1, summary.inboxDocumentsCount)
        assertEquals(5, summary.totalDocumentsCount)
        assertTrue(summary.hasProfile)
        assertTrue(summary.hasSettings)
        assertEquals(3, summary.pendingDeletionsCount)

        // Envelope preview info matches serialized summary identically.
        assertEquals(summary.uniqueJobsCount, info.jobsCount)
        assertEquals(summary.savedJobsCount, info.savedJobsCount)
        assertEquals(summary.appliedJobsCount, info.appliedJobsCount)
        assertEquals(summary.savedAndAppliedOverlapCount, info.savedAndAppliedOverlapCount)
        assertEquals(summary.totalDocumentsCount, info.documentsCount)

        val msg = summary.formatCompactUploadMessage("Backup uploaded")
        assertTrue(msg.contains("6 jobs (3 saved, 3 applied, 1 overlap, 1 other)"))
        assertTrue(msg.contains("3 logins"))
        assertTrue(msg.contains("5 docs"))
        assertFalse(msg.contains("(s)"))
        assertFalse(msg.contains("doc ref"))
        assertTrue(msg.contains("profile"))
        assertTrue(msg.contains("settings"))

        // Zero local temp paths, PDF binaries, OAuth tokens, or Keystore keys in wire bytes.
        val wireText = String(encoded, Charsets.UTF_8)
        assertFalse(wireText.contains("/cache/pending_uploads/"))
        assertFalse(wireText.contains("content://synthetic/"))
        assertFalse(wireText.contains("%PDF-"))
        assertFalse(wireText.contains("accessToken", ignoreCase = true))
        assertFalse(wireText.contains("refreshToken", ignoreCase = true))
        assertFalse(wireText.contains("android-keystore", ignoreCase = true))

        // Account binding check.
        assertTrue(CompleteBackupCodec.decodePrivateV4(encoded, "owner@example.com") is CompleteBackupDecodeResult.Success)
        assertTrue(CompleteBackupCodec.decodePrivateV4(encoded, "other@example.com") is CompleteBackupDecodeResult.Failure)
    }

    @Test
    fun restoreIntoEmptyStore_andRepeatRestore_preservesAllUserOwnedStateAndDeletionGuards() = runBlocking {
        val (_, encoded) = buildRepresentativeDataset()
        val decoded = (CompleteBackupCodec.decodePrivateV4(encoded, "owner@example.com") as CompleteBackupDecodeResult.Success).payload
        val adapter = IsolatedAdapter()

        // First restore into an EMPTY store.
        val first = CompleteRestoreCoordinator.execute(decoded, RestoreMode.MERGE, adapter)
        assertTrue(first is CompleteRestoreExecutionResult.Success)
        assertEquals(6, adapter.store.jobs.size)
        assertTrue(adapter.store.jobs.keys.none { it.startsWith("public_") })
        assertEquals(3, adapter.store.creds.size)
        assertEquals("SYN_UID_1", adapter.store.creds["applied_1"]?.userId)
        assertEquals("SYN_UID_3", adapter.store.creds["both_1"]?.userId)
        assertEquals(4, adapter.store.docs.size)
        assertTrue(adapter.store.docs.all { it.localTempPath == null && it.uploadState == UploadState.UPLOADED })
        assertEquals(1, adapter.store.inbox.size)
        assertNull(adapter.store.inbox.single().localTempPath)
        assertEquals("Synthetic Applicant", adapter.store.profile.fullName)
        assertEquals("drv_photo_1", adapter.store.profile.photoDriveFileId)
        assertEquals(UploadState.UPLOADED, adapter.store.profile.photoUploadState)
        assertNull(adapter.store.profile.photoLocalTempPath)
        assertNull(adapter.store.profile.signatureLocalTempPath)
        assertEquals("AMOLED", adapter.store.settings.themeMode)
        assertEquals(25, adapter.store.settings.minVacancyThreshold)
        assertEquals(1, adapter.store.ruleReports.size)

        // Pending-deletion safeguard: active deletions land in RESTORED_REVIEW (never auto-executable!).
        assertEquals(PendingDeletionEntity.STATUS_RESTORED_REVIEW, adapter.store.pendingDeletions["del_pending_1"]?.status)
        assertEquals(PendingDeletionEntity.STATUS_RESTORED_REVIEW, adapter.store.pendingDeletions["del_partial_1"]?.status)
        assertEquals(PendingDeletionEntity.STATUS_COMPLETED, adapter.store.pendingDeletions["del_done_1"]?.status)
        assertFalse(PendingDeletionEntity.isAutoExecutablePending(adapter.store.pendingDeletions["del_pending_1"]!!.status))
        assertFalse(PendingDeletionEntity.isAutoExecutablePending(adapter.store.pendingDeletions["del_partial_1"]!!.status))

        // Repeat restore (idempotency): ZERO duplicates, ZERO resurrected tombstones.
        val second = CompleteRestoreCoordinator.execute(decoded, RestoreMode.MERGE, adapter)
        assertTrue(second is CompleteRestoreExecutionResult.Success)
        assertEquals(6, adapter.store.jobs.size)
        assertEquals(3, adapter.store.creds.size)
        assertEquals(4, adapter.store.docs.size)
        assertEquals(1, adapter.store.inbox.size)
        assertEquals(3, adapter.store.pendingDeletions.size)

        // REPLACE restore yields identical clean state.
        val replaced = CompleteRestoreCoordinator.execute(decoded, RestoreMode.REPLACE, adapter)
        assertTrue(replaced is CompleteRestoreExecutionResult.Success)
        assertEquals(6, adapter.store.jobs.size)
        assertEquals(3, adapter.store.creds.size)
        assertEquals(4, adapter.store.docs.size)
        assertEquals(1, adapter.store.inbox.size)
        assertEquals(3, adapter.store.pendingDeletions.size)
    }

    @Test
    fun legacyPreFixPayloadAndGaja3AndAccountSwitchMetadataClear_verified() {
        // Legacy pre-fix GAJP4 payload containing 430 public DISCOVERED rows remains readable and accurately labeled.
        val publicRecords = (1..430).map { i ->
            BackupJobPostRecord("public_$i", "PUB-$i", "Public Org $i", "PO$i", "Post $i", status = ApplicationStatus.DISCOVERED.name)
        }
        val legacyPreFix = CompleteBackupCodec.withComputedManifest(
            CompleteBackupPayload(
                jobPosts = listOf(
                    BackupJobPostRecord("s1", "C1", "Org", "O", "Saved", status = ApplicationStatus.SAVED.name),
                    BackupJobPostRecord("a1", "C2", "Org", "O", "Applied", status = ApplicationStatus.APPLIED.name)
                ) + publicRecords
            ),
            appVersionName = "0.3.0",
            appVersionCode = 2L
        )
        val encodedLegacy = CompleteBackupCodec.encodePrivateV4(legacyPreFix, "owner@example.com")
        val legacyInfo = CompleteBackupCodec.readPrivateV4Info(encodedLegacy)!!
        assertEquals(432, legacyInfo.jobsCount)
        assertEquals(1, legacyInfo.savedJobsCount)
        assertEquals(1, legacyInfo.appliedJobsCount)
        assertEquals(430, legacyInfo.publicDiscoveredCount)

        // GAJA3 compatibility with corrected user-owned payload.
        val (scopedPayload, _) = buildRepresentativeDataset()
        val key = ByteArray(32) { (it + 7).toByte() }
        val gaja3 = CompleteBackupCodec.encryptWithAccountKey(scopedPayload, "owner@example.com", "k1", 1, key)
        val gaja3Dec = CompleteBackupCodec.decryptWithAccountKey(gaja3, "owner@example.com", "k1", 1, key)
        assertTrue(gaja3Dec is CompleteBackupDecodeResult.Success)
        assertEquals(6, (gaja3Dec as CompleteBackupDecodeResult.Success).payload.jobPosts.size)

        // Account switching clears ALL stale Drive folder IDs and backup metadata.
        val authSrc = File("src/main/java/com/getajob/tracker/data/remote/GoogleDriveAuthManager.kt").readText()
        assertTrue(authSrc.contains("clearDriveBackupAccountMetadata()"))
        val settingsRepoSrc = File("src/main/java/com/getajob/tracker/data/prefs/SettingsRepository.kt").readText()
        val clearFn = settingsRepoSrc.substringAfter("fun clearDriveBackupAccountMetadata()").substringBefore("fun clearDriveState()")
        assertTrue(clearFn.contains("DRIVE_ROOT_FOLDER_ID"))
        assertTrue(clearFn.contains("DRIVE_BACKUPS_ROOT_FOLDER_ID"))
        assertTrue(clearFn.contains("LAST_FULL_BACKUP_CONTENT_SHA256"))
        assertTrue(clearFn.contains("LAST_DRIVE_VAULT_BACKUP_AT"))
        assertTrue(clearFn.contains("LAST_DRIVE_VALIDATION_SUMMARY"))
    }
}
