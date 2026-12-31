package com.getajob.tracker.data.repository

import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.BackupCredentialRecord
import com.getajob.tracker.domain.BackupDocumentMetadata
import com.getajob.tracker.domain.BackupJobPostRecord
import com.getajob.tracker.domain.BackupPendingDeletionRecord
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupDecodeResult
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.CompleteRestoreReport
import com.getajob.tracker.domain.CompleteSettingsBackupPayload
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.MultiAppPolicy
import com.getajob.tracker.domain.RestoreMode
import com.getajob.tracker.domain.RuleDetectionStatus
import com.getajob.tracker.domain.UploadState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic failure-injection tests for [CompleteRestoreCoordinator] across ALL 5
 * failure points + incomplete rollback + disposable Recovery Key portability checks.
 */
class CompleteRestoreCoordinatorTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private data class FakeDb(
        var jobs: List<String> = listOf("orig_job"),
        var tag: String = "original"
    )

    private class FakeAdapter(
        var db: FakeDb = FakeDb(),
        var profile: FormFillKit = FormFillKit(fullName = "Original User", nid = "1111111111"),
        var settings: CompleteSettingsBackupPayload = CompleteSettingsBackupPayload(
            themeMode = "DARK", scanHour = 11, scanMinute = 0, minVacancyThreshold = 10
        ),
        var rules: Map<String, CircularRuleDetectionReport> = mapOf(
            "orig_job" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.DETECTED,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.PROHIBITED,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
        ),
        var failSnapshot: Boolean = false,
        var failDbRestore: Boolean = false,
        var failProfileRestore: Boolean = false,
        var failSettingsRestore: Boolean = false,
        var failRulesRestore: Boolean = false,
        var failPostValidation: Boolean = false,
        var failDbRollback: Boolean = false,
        var failProfileOnce: Boolean = false,
        var failSettingsOnce: Boolean = false,
        var dbRestoreCalls: Int = 0,
        var profileRestoreCalls: Int = 0,
        var settingsRestoreCalls: Int = 0,
        var rulesRestoreCalls: Int = 0,
        var rescheduleCalls: Int = 0
    ) : CompleteRestoreStoreAdapter<FakeDb> {
        override suspend fun captureDatabaseSnapshot(): FakeDb {
            if (failSnapshot) error("snapshot unreadable")
            return db.copy()
        }

        override suspend fun restoreDatabase(payload: CompleteBackupPayload, mode: RestoreMode): CompleteRestoreReport {
            dbRestoreCalls++
            if (failDbRestore) error("sqlite constraint failure")
            db = FakeDb(jobs = payload.jobPosts.map { it.postPrimaryId }, tag = "restored")
            return CompleteRestoreReport(
                jobsRestored = payload.jobPosts.size,
                credentialsRestored = payload.credentials.size,
                documentsRestored = payload.documents.size,
                inboxDocumentsRestored = payload.inboxDocuments.size,
                tombstonesRestored = payload.pendingDeletions.size,
                ruleReportsRestored = 0,
                profileRestored = false,
                settingsRestored = false
            )
        }

        override suspend fun restoreDatabaseSnapshot(snapshot: FakeDb) {
            if (failDbRollback) error("db rollback I/O error")
            db = snapshot.copy()
        }

        override suspend fun captureProfileSnapshot(): FormFillKit = profile
        override suspend fun restoreProfile(kit: FormFillKit) {
            profileRestoreCalls++
            if (failProfileOnce) {
                failProfileOnce = false
                error("datastore transient write failure")
            }
            if (failProfileRestore) error("datastore write failure")
            profile = kit
        }

        override suspend fun captureSettingsSnapshot(): CompleteSettingsBackupPayload = settings
        override suspend fun restoreSettings(settings: CompleteSettingsBackupPayload) {
            settingsRestoreCalls++
            if (failSettingsOnce) {
                failSettingsOnce = false
                error("settings transient write failure")
            }
            if (failSettingsRestore) error("settings write failure")
            this.settings = settings
        }

        override suspend fun captureRuleReportsSnapshot(): Map<String, CircularRuleDetectionReport> = rules
        override suspend fun restoreRuleReports(
            reports: Map<String, CircularRuleDetectionReport>,
            replaceExisting: Boolean
        ): Int {
            rulesRestoreCalls++
            if (failRulesRestore) error("rule cache write failure")
            rules = if (replaceExisting) reports else rules + reports
            return reports.size
        }

        override suspend fun validateAfterRestore(
            payload: CompleteBackupPayload,
            mode: RestoreMode,
            report: CompleteRestoreReport,
            parsedKit: FormFillKit?
        ) {
            if (failPostValidation) error("post-restore count mismatch")
        }

        override suspend fun rescheduleBackgroundWork() {
            rescheduleCalls++
        }
    }

    private fun validPayload(): CompleteBackupPayload = CompleteBackupPayload(
        jobPosts = listOf(
            BackupJobPostRecord(
                postPrimaryId = "new_1",
                orgName = "New Org",
                postTitle = "Officer",
                status = ApplicationStatus.SAVED.name
            )
        ),
        credentials = listOf(
            BackupCredentialRecord(postPrimaryId = "new_1", teletalkSubdomain = null, userId = "USR1", password = "PW1")
        ),
        documents = listOf(
            BackupDocumentMetadata(
                postPrimaryId = "new_1",
                stage = DocumentStage.APPLICANT_COPY.name,
                sequenceNumber = 2,
                fileName = "Applicant_Copy.pdf",
                mimeType = "application/pdf",
                sizeBytes = 1024L,
                driveFileId = "drv_1"
            )
        ),
        pendingDeletionTombstones = listOf("del_1"),
        pendingDeletions = listOf(
            BackupPendingDeletionRecord(
                postPrimaryId = "del_1",
                orgName = "Del Org",
                postTitle = "Clerk",
                driveFolderId = "drv_fold_del",
                driveRootFolderId = "drv_root",
                remainingDriveFileIdsJson = """["f1"]""",
                status = "PENDING",
                lastError = "offline",
                retryCount = 2,
                requestedAt = 1_767_000_000_000L,
                completedAt = null
            )
        ),
        profileJson = json.encodeToString(
            FormFillKit.serializer(),
            FormFillKit(fullName = "Restored User", nid = "2222222222")
        ),
        settings = CompleteSettingsBackupPayload(
            themeMode = "AMOLED", scanHour = 9, scanMinute = 30, minVacancyThreshold = 25
        ),
        ruleReports = mapOf(
            "new_1" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                totalPages = 2,
                pagesProcessed = 2,
                coverageComplete = true,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
        )
    )

    @Test
    fun failureBeforeDb_invalidPayloadOrSnapshotError_zeroMutations() = runBlocking {
        val adapter1 = FakeAdapter()
        val badProfile = validPayload().copy(profileJson = "{not-valid-json")
        val r1 = CompleteRestoreCoordinator.execute(badProfile, RestoreMode.REPLACE, adapter1)
        assertTrue(r1 is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.PreValidation, (r1 as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals(0, adapter1.dbRestoreCalls)
        assertEquals(0, adapter1.profileRestoreCalls)
        assertEquals(0, adapter1.settingsRestoreCalls)
        assertEquals(0, adapter1.rescheduleCalls)

        val badSettings = validPayload().copy(
            settings = CompleteSettingsBackupPayload(scanHour = 29, scanMinute = 0, minVacancyThreshold = 10)
        )
        val r2 = CompleteRestoreCoordinator.execute(badSettings, RestoreMode.REPLACE, adapter1)
        assertTrue(r2 is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.PreValidation, (r2 as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals(0, adapter1.dbRestoreCalls)

        val adapter2 = FakeAdapter(failSnapshot = true)
        val r3 = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter2)
        assertTrue(r3 is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.SnapshotCapture, (r3 as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals("original", adapter2.db.tag)
        assertEquals(0, adapter2.dbRestoreCalls)
    }

    @Test
    fun failureDuringDbRestore_rollsBackAllStoresAndSkipsSchedulers() = runBlocking {
        val adapter = FakeAdapter(failDbRestore = true)
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.DatabaseRestore, (res as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals("original", adapter.db.tag)
        assertEquals("Original User", adapter.profile.fullName)
        assertEquals("DARK", adapter.settings.themeMode)
        assertEquals(0, adapter.profileRestoreCalls)
        assertEquals(0, adapter.settingsRestoreCalls)
        assertEquals(0, adapter.rescheduleCalls)
    }

    @Test
    fun failureAfterDbBeforeSettings_profileThrows_rollsBackDbAndProfile() = runBlocking {
        val adapter = FakeAdapter(failProfileOnce = true)
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.ProfileRestore, (res as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals("original", adapter.db.tag)
        assertEquals(listOf("orig_job"), adapter.db.jobs)
        assertEquals("Original User", adapter.profile.fullName)
        assertEquals("DARK", adapter.settings.themeMode)
        assertEquals(0, adapter.settingsRestoreCalls)
        assertEquals(0, adapter.rescheduleCalls)
    }

    @Test
    fun failureDuringSettingsRestore_rollsBackDbProfileAndSettings() = runBlocking {
        val adapter = FakeAdapter(failSettingsOnce = true)
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.SettingsRestore, (res as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals("original", adapter.db.tag)
        assertEquals("Original User", adapter.profile.fullName)
        assertEquals("DARK", adapter.settings.themeMode)
        assertTrue(adapter.rules.containsKey("orig_job"))
        assertEquals(0, adapter.rescheduleCalls)
    }

    @Test
    fun failureDuringPostRestoreValidation_rollsBackAllFourStores_noReschedule() = runBlocking {
        val adapter = FakeAdapter(failPostValidation = true)
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.RolledBack)
        assertEquals(RestoreFailureStage.PostValidation, (res as CompleteRestoreExecutionResult.RolledBack).stage)
        assertEquals("original", adapter.db.tag)
        assertEquals("Original User", adapter.profile.fullName)
        assertEquals(11, adapter.settings.scanHour)
        assertTrue(adapter.rules.containsKey("orig_job"))
        assertFalse(adapter.rules.containsKey("new_1"))
        assertEquals(0, adapter.rescheduleCalls)
    }

    @Test
    fun rollbackFailure_reportsRollbackIncompleteHonestly() = runBlocking {
        val adapter = FakeAdapter(failSettingsOnce = true, failDbRollback = true)
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.RollbackIncomplete)
        val inc = res as CompleteRestoreExecutionResult.RollbackIncomplete
        assertEquals(RestoreFailureStage.SettingsRestore, inc.stage)
        assertEquals(listOf("database"), inc.failedRollbackStores)
        // Even though DB rollback failed, profile & settings rollback still executed!
        assertEquals("Original User", adapter.profile.fullName)
        assertEquals("DARK", adapter.settings.themeMode)
    }

    @Test
    fun persistentSettingsFailure_reportsSettingsAndDbStateHonestly() = runBlocking {
        val adapter = FakeAdapter(failSettingsRestore = true)
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.RollbackIncomplete)
        val inc = res as CompleteRestoreExecutionResult.RollbackIncomplete
        assertEquals(listOf("settings"), inc.failedRollbackStores)
        // Database and profile were STILL rolled back cleanly even though settings rollback failed.
        assertEquals("original", adapter.db.tag)
        assertEquals("Original User", adapter.profile.fullName)
    }

    @Test
    fun successfulRestore_commitsAllStoresAndReschedulesAfterValidation() = runBlocking {
        val adapter = FakeAdapter()
        val res = CompleteRestoreCoordinator.execute(validPayload(), RestoreMode.REPLACE, adapter)
        assertTrue(res is CompleteRestoreExecutionResult.Success)
        assertEquals("restored", adapter.db.tag)
        assertEquals("Restored User", adapter.profile.fullName)
        assertEquals("AMOLED", adapter.settings.themeMode)
        assertEquals(25, adapter.settings.minVacancyThreshold)
        assertTrue(adapter.rules.containsKey("new_1"))
        assertEquals(1, adapter.rescheduleCalls)
    }

    @Test
    fun recoveryKey_decryptsBothPortableAndDriveArchives_andNormalizesStaleUploadState() {
        val sharedKey = CompleteBackupCodec.generateRecoveryKey()
        val payload = validPayload()

        // Simulate portable export and Drive backup created with the SAME disposable Recovery Key.
        val portableBytes = CompleteBackupCodec.encrypt(payload, sharedKey.toCharArray(), "0.3.0", 2L, 1_000L)
        val driveBytes = CompleteBackupCodec.encrypt(payload, sharedKey.toCharArray(), "0.3.0", 2L, 2_000L)

        // Fresh decode with ZERO BackupRecoveryStore / Keystore dependency.
        val pRes = CompleteBackupCodec.decrypt(portableBytes, sharedKey.toCharArray())
        val dRes = CompleteBackupCodec.decrypt(driveBytes, sharedKey.toCharArray())
        assertTrue(pRes is CompleteBackupDecodeResult.Success)
        assertTrue(dRes is CompleteBackupDecodeResult.Success)

        val restoredPending = (pRes as CompleteBackupDecodeResult.Success).payload.pendingDeletions.single()
        assertEquals("PENDING", restoredPending.status)
        assertEquals("Del Org", restoredPending.orgName)
        assertEquals("drv_fold_del", restoredPending.driveFolderId)

        // Verify empty pendingDeletions is omitted from JSON (EncodeDefault.Mode.NEVER compatibility).
        val legacyLikeJson = json.encodeToString(
            CompleteBackupPayload.serializer(),
            CompleteBackupPayload(jobPosts = payload.jobPosts)
        )
        assertFalse(legacyLikeJson.contains("pendingDeletions"))

        // Verify stale QUEUED/UPLOADING states & local temp paths are normalized safely.
        val normalized = CompleteBackupCodec.normalizeProfileForTransfer(
            FormFillKit(
                photoDriveFileId = "photo_drv_1",
                photoUploadState = UploadState.UPLOADING,
                photoLocalTempPath = "/cache/pending_uploads/a.tmp",
                signatureDriveFileId = null,
                signatureUploadState = UploadState.QUEUED,
                signatureLocalTempPath = "/cache/pending_uploads/b.tmp"
            )
        )
        assertNull(normalized.photoLocalTempPath)
        assertNull(normalized.signatureLocalTempPath)
        assertEquals(UploadState.UPLOADED, normalized.photoUploadState)
        assertEquals(UploadState.FAILED, normalized.signatureUploadState)
    }
}
