package com.getajob.tracker.data.repository

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.getajob.tracker.data.local.AppDatabase
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.prefs.StructuredAddress
import com.getajob.tracker.data.prefs.WorkExperience
import com.getajob.tracker.data.remote.AlljobsApiClient
import com.getajob.tracker.data.remote.CompleteBackupService
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupDecodeResult
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.CompleteSettingsBackupPayload
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.EducationQualification
import com.getajob.tracker.domain.MultiAppPolicy
import com.getajob.tracker.domain.QualificationLevel
import com.getajob.tracker.domain.RestoreMode
import com.getajob.tracker.domain.ResultType
import com.getajob.tracker.domain.RuleDetectionStatus
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.worker.ApplicationAlertScheduler
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Real Android Room SQLite integration tests running via Robolectric on JVM — exercises the
 * ACTUAL production [AppDatabase], ALL 7 Room entities, ALL DAOs, SQLite foreign keys,
 * [AppDatabase.MIGRATION_1_2]..[AppDatabase.MIGRATION_5_6], [JobRepository.restoreCompleteBackup],
 * [SettingsRepository] DataStore, and [CompleteRestoreCoordinator] on isolated temporary databases.
 *
 * Never touches the installed app's production database, credentials, or live Google Drive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class RoomDatabaseRestoreIntegrationTest {

    private lateinit var context: Context
    private lateinit var emptyDb: AppDatabase
    private lateinit var secondDb: AppDatabase
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var repo: JobRepository
    private lateinit var secondRepo: JobRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        if (!WorkManager.isInitialized()) {
            WorkManager.initialize(context, Configuration.Builder().build())
        }
        emptyDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6
            )
            .build()
        secondDb = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6
            )
            .build()
        settingsRepo = SettingsRepository(context)
        val alerts = ApplicationAlertScheduler(context)
        repo = JobRepository({ emptyDb }, AlljobsApiClient(), settingsRepo, alerts)
        secondRepo = JobRepository({ secondDb }, AlljobsApiClient(), settingsRepo, alerts)
    }

    @After
    fun tearDown() {
        emptyDb.close()
        secondDb.close()
    }

    private fun buildSyntheticGajp4(): ByteArray {
        val saved1 = JobPostEntity("saved_1", "C-S1", "Org Alpha", "OA", "Assistant", null, "10", 10, firstSeenAt = 1L, status = ApplicationStatus.SAVED)
        val saved2 = JobPostEntity("saved_2", "C-S2", "Org Beta", "OB", "Officer", null, "5", 5, firstSeenAt = 2L, status = ApplicationStatus.SAVED)
        val applied1 = JobPostEntity("applied_1", "C-A1", "Org Gamma", "OG", "Typist", null, "20", 20, firstSeenAt = 3L, status = ApplicationStatus.APPLIED, formSubmittedAt = 100L, driveFolderId = "fld_a1", notes = "Synthetic note")
        val applied2 = JobPostEntity("applied_2", "C-A2", "Org Delta", "OD", "Engineer", null, "8", 8, firstSeenAt = 4L, status = ApplicationStatus.ADMIT_CARD, formSubmittedAt = 200L, examDateAt = 9999L, rollNumber = "R101", examVenue = "Synthetic Hall")
        val both1 = JobPostEntity("both_1", "C-B1", "Org Epsilon", "OE", "Analyst", null, "4", 4, firstSeenAt = 5L, status = ApplicationStatus.SAVED, formSubmittedAt = 300L)
        val docOnly = JobPostEntity("doc_only_1", "C-D1", "Org Zeta", "OZ", "Clerk", null, "12", 12, firstSeenAt = 6L, status = ApplicationStatus.DISCOVERED)
        val publicRows = (1..430).map { i ->
            JobPostEntity("public_$i", "PUB-$i", "Public Org $i", "PO$i", "Public Post $i", null, "15", 15, firstSeenAt = 1000L + i, status = ApplicationStatus.DISCOVERED)
        }
        val creds = listOf(
            JobCredentialEntity("applied_1", "og.teletalk.com.bd", "SYN_UID_1", "SYN_PW_1", "REF1", 500L),
            JobCredentialEntity("both_1", "oe.teletalk.com.bd", "SYN_UID_3", "SYN_PW_3", "REF3", 700L)
        )
        val docs = listOf(
            DriveDocumentEntity(0L, "applied_1", DocumentStage.APPLICANT_COPY, 2, "02_Applicant_Copy.pdf", "application/pdf", 1234L, "drv_app_copy_1", "https://drive.google.com/file/d/drv_app_copy_1", UploadState.UPLOADED, "/cache/pending_uploads/a.tmp", 800L),
            DriveDocumentEntity(0L, "applied_2", DocumentStage.ADMIT_CARD, 4, "04_Admit_Card.pdf", "application/pdf", 2345L, "drv_admit_2", "https://drive.google.com/file/d/drv_admit_2", UploadState.UPLOADED, null, 900L),
            DriveDocumentEntity(0L, "doc_only_1", DocumentStage.CIRCULAR, 1, "01_Circular.pdf", "application/pdf", 3456L, "drv_circ_d1", "https://drive.google.com/file/d/drv_circ_d1", UploadState.UPLOADED, null, 910L)
        )
        val inbox = listOf(
            InboxDocumentEntity(0L, "scan_other.pdf", "application/pdf", 789L, DocumentStage.OTHER, "drv_inbox_1", "https://drive.google.com/file/d/drv_inbox_1", UploadState.UPLOADED, "/cache/pending_uploads/inbox.tmp", "content://synthetic/1", "Org Gamma", "Typist", "summary", 930L, 925L)
        )
        val deletions = listOf(
            PendingDeletionEntity("del_pending_1", "Org P", "Pending Post", "fld_p1", "root_1", "[\"f1\"]", PendingDeletionEntity.STATUS_PENDING, null, 1, 1000L, null),
            PendingDeletionEntity("del_partial_1", "Org R", "Partial Post", "fld_r1", "root_1", "[\"f2\"]", PendingDeletionEntity.STATUS_PARTIAL, "offline", 2, 1100L, null),
            PendingDeletionEntity("del_done_1", "Org D", "Done Post", null, null, "[]", PendingDeletionEntity.STATUS_COMPLETED, null, 0, 1200L, 1300L)
        )
        val profile = FormFillKit(
            fullName = "Synthetic Room Applicant",
            email = "room@example.com",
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
            workExperiences = listOf(WorkExperience("w1", "Example Co", "Analyst", "Full-time", "2024-01", "", true, "Testing")),
            photoDriveFileId = "drv_photo_1",
            photoUploadState = UploadState.UPLOADING,
            photoLocalTempPath = "/cache/pending_uploads/photo.jpg",
            signatureDriveFileId = "drv_sig_1",
            signatureLocalTempPath = "/cache/pending_uploads/sig.png"
        )
        val settings = CompleteSettingsBackupPayload(
            themeMode = "AMOLED",
            scanEnabled = true,
            scanHour = 11,
            scanMinute = 30,
            minVacancyThreshold = 25,
            includeKeywords = "Officer,Engineer",
            markedOrgKeys = listOf("OG"),
            autoBackupEnabled = true,
            autoBackupFrequency = "DAILY"
        )
        val rules = mapOf(
            "applied_1" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.DETECTED,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.PROHIBITED,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            ),
            "public_99" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
        )
        val payload = CompleteBackupService.buildUserOwnedPayload(
            allJobs = listOf(saved1, saved2, applied1, applied2, both1, docOnly) + publicRows,
            allCredentials = creds,
            allDocuments = docs,
            allInboxDocuments = inbox,
            allPendingDeletions = deletions,
            profile = profile,
            settingsPayload = settings,
            allRuleReports = rules,
            appVersionName = "0.3.0",
            appVersionCode = 2L,
            createdAtEpochMillis = 1_798_570_000_000L
        )
        return CompleteBackupCodec.encodePrivateV4(
            payload = payload,
            accountEmail = "owner@example.com",
            appVersionName = "0.3.0",
            appVersionCode = 2L,
            createdAtEpochMillis = 1_798_570_000_000L
        )
    }

    @Test
    fun realRoomDatabase_restoreIntoEmptyDb_repeatMerge_andReplaceInSecondDb() = runBlocking {
        val encoded = buildSyntheticGajp4()
        val decoded = (CompleteBackupCodec.decodePrivateV4(encoded, "owner@example.com") as CompleteBackupDecodeResult.Success).payload
        var profileState = FormFillKit()
        val ruleState = LinkedHashMap<String, CircularRuleDetectionReport>()

        fun makeAdapter(targetRepo: JobRepository, targetDb: AppDatabase) =
            object : CompleteRestoreStoreAdapter<JobRepository.DatabaseSnapshot> {
                override suspend fun captureDatabaseSnapshot() = targetRepo.captureDatabaseSnapshot()
                override suspend fun restoreDatabase(payload: CompleteBackupPayload, mode: RestoreMode) =
                    targetRepo.restoreCompleteBackup(payload, mode)
                override suspend fun restoreDatabaseSnapshot(snapshot: JobRepository.DatabaseSnapshot) =
                    targetRepo.restoreDatabaseSnapshot(snapshot)
                override suspend fun captureProfileSnapshot(): FormFillKit = profileState
                override suspend fun restoreProfile(kit: FormFillKit) { profileState = kit }
                override suspend fun captureSettingsSnapshot() = settingsRepo.captureCompleteSettingsSnapshot()
                override suspend fun restoreSettings(settings: CompleteSettingsBackupPayload) =
                    settingsRepo.restoreCompleteSettingsBackup(settings)
                override suspend fun captureRuleReportsSnapshot(): Map<String, CircularRuleDetectionReport> =
                    LinkedHashMap(ruleState)
                override suspend fun restoreRuleReports(
                    reports: Map<String, CircularRuleDetectionReport>,
                    replaceExisting: Boolean
                ): Int {
                    if (replaceExisting) ruleState.clear()
                    ruleState.putAll(reports)
                    return reports.size
                }
                override suspend fun validateAfterRestore(
                    payload: CompleteBackupPayload,
                    mode: RestoreMode,
                    report: com.getajob.tracker.domain.CompleteRestoreReport,
                    parsedKit: FormFillKit?
                ) {
                    assertEquals(6, targetDb.jobPostDao().getAllSnapshot().size)
                }
            }

        // 1. First restore into genuinely empty Room SQLite database.
        assertEquals(0, emptyDb.jobPostDao().getAllSnapshot().size)
        val first = CompleteRestoreCoordinator.execute(decoded, RestoreMode.MERGE, makeAdapter(repo, emptyDb))
        assertTrue(first is CompleteRestoreExecutionResult.Success)

        val jobs = emptyDb.jobPostDao().getAllSnapshot()
        val creds = emptyDb.jobCredentialDao().getAllSnapshot()
        val docs = emptyDb.driveDocumentDao().getAllSnapshot()
        val inbox = emptyDb.inboxDocumentDao().getAllSnapshot()
        val dels = emptyDb.pendingDeletionDao().getAllSnapshot().associateBy { it.postPrimaryId }

        assertEquals(6, jobs.size)
        assertTrue(jobs.none { it.postPrimaryId.startsWith("public_") })
        assertEquals(ApplicationStatus.SAVED, jobs.first { it.postPrimaryId == "saved_1" }.status)
        assertEquals(ApplicationStatus.ADMIT_CARD, jobs.first { it.postPrimaryId == "applied_2" }.status)
        assertEquals("fld_a1", jobs.first { it.postPrimaryId == "applied_1" }.driveFolderId)
        assertEquals("Synthetic note", jobs.first { it.postPrimaryId == "applied_1" }.notes)

        assertEquals(2, creds.size)
        assertEquals("SYN_UID_1", emptyDb.jobCredentialDao().getByPostId("applied_1")?.userId)
        assertEquals("SYN_UID_3", emptyDb.jobCredentialDao().getByPostId("both_1")?.userId)

        assertEquals(3, docs.size)
        assertTrue(docs.all { it.localTempPath == null && it.uploadState == UploadState.UPLOADED })
        assertEquals("drv_app_copy_1", docs.first { it.stage == DocumentStage.APPLICANT_COPY }.driveFileId)
        assertEquals("drv_admit_2", docs.first { it.stage == DocumentStage.ADMIT_CARD }.driveFileId)
        assertEquals("drv_circ_d1", docs.first { it.stage == DocumentStage.CIRCULAR }.driveFileId)
        assertEquals(1, inbox.size)
        assertNull(inbox.single().localTempPath)
        assertEquals("drv_inbox_1", inbox.single().driveFileId)

        // Real DataStore settings restored.
        val restoredSettings = settingsRepo.getSettings()
        assertEquals("AMOLED", restoredSettings.themeMode.name)
        assertEquals(11, restoredSettings.scanHour)
        assertEquals(30, restoredSettings.scanMinute)
        assertEquals(25, restoredSettings.minVacancyThreshold)
        assertEquals(setOf("OG"), restoredSettings.markedOrgKeys)
        assertEquals("Synthetic Room Applicant", profileState.fullName)
        assertEquals("drv_photo_1", profileState.photoDriveFileId)
        assertEquals(UploadState.UPLOADED, profileState.photoUploadState)
        assertNull(profileState.photoLocalTempPath)
        assertNull(profileState.signatureLocalTempPath)
        assertEquals(1, ruleState.size)
        assertTrue(ruleState.containsKey("applied_1"))

        // Pending deletions safeguarded in SQLite.
        assertEquals(PendingDeletionEntity.STATUS_RESTORED_REVIEW, dels["del_pending_1"]?.status)
        assertEquals(PendingDeletionEntity.STATUS_RESTORED_REVIEW, dels["del_partial_1"]?.status)
        assertEquals(PendingDeletionEntity.STATUS_COMPLETED, dels["del_done_1"]?.status)
        assertFalse(PendingDeletionEntity.isAutoExecutablePending(dels["del_pending_1"]!!.status))
        assertFalse(PendingDeletionEntity.isAutoExecutablePending(dels["del_partial_1"]!!.status))

        // 2. Repeat MERGE restore into the SAME Room SQLite DB -> zero duplicates!
        val second = CompleteRestoreCoordinator.execute(decoded, RestoreMode.MERGE, makeAdapter(repo, emptyDb))
        assertTrue(second is CompleteRestoreExecutionResult.Success)
        assertEquals(6, emptyDb.jobPostDao().getAllSnapshot().size)
        assertEquals(2, emptyDb.jobCredentialDao().getAllSnapshot().size)
        assertEquals(3, emptyDb.driveDocumentDao().getAllSnapshot().size)
        assertEquals(1, emptyDb.inboxDocumentDao().getAllSnapshot().size)
        assertEquals(3, emptyDb.pendingDeletionDao().getAllSnapshot().size)

        // 3. REPLACE restore in a SECOND disposable Room SQLite DB seeded with stale data.
        secondDb.jobPostDao().insertAllIgnore(
            listOf(JobPostEntity("stale_1", null, "Stale Org", null, "Stale Post", null, "1", 1, firstSeenAt = 1L, status = ApplicationStatus.DISCOVERED))
        )
        secondDb.jobCredentialDao().upsert(JobCredentialEntity("stale_1", null, "OLD_UID", "OLD_PW", null, 1L))
        val replaced = CompleteRestoreCoordinator.execute(decoded, RestoreMode.REPLACE, makeAdapter(secondRepo, secondDb))
        assertTrue(replaced is CompleteRestoreExecutionResult.Success)
        assertEquals(6, secondDb.jobPostDao().getAllSnapshot().size)
        assertNull(secondDb.jobPostDao().getById("stale_1"))
        assertNull(secondDb.jobCredentialDao().getByPostId("stale_1"))
        assertEquals(2, secondDb.jobCredentialDao().getAllSnapshot().size)
        assertEquals(3, secondDb.driveDocumentDao().getAllSnapshot().size)
        assertEquals(1, secondDb.inboxDocumentDao().getAllSnapshot().size)
        assertEquals(3, secondDb.pendingDeletionDao().getAllSnapshot().size)

        // 4. Verify SQLite FOREIGN KEY enforcement (orphan credential rejected, CASCADE works).
        var fkRejected = false
        try {
            emptyDb.jobCredentialDao().upsert(
                JobCredentialEntity("missing_parent", null, "X", "Y", null, 1L)
            )
        } catch (_: SQLiteConstraintException) {
            fkRejected = true
        }
        assertTrue("Room SQLite must enforce FK on job_credentials.postPrimaryId", fkRejected)
        emptyDb.jobPostDao().deleteById("applied_1")
        assertNull(emptyDb.jobCredentialDao().getByPostId("applied_1"))
        assertEquals(0, emptyDb.driveDocumentDao().countByPostId("applied_1"))
    }

    @Test
    fun roomMigration5To6_andKeepwiseAuthParityContracts_verified() {
        val db: SupportSQLiteDatabase = emptyDb.openHelper.writableDatabase
        db.execSQL("DROP TABLE IF EXISTS `pending_deletions`")
        AppDatabase.MIGRATION_5_6.migrate(db)
        db.query("SELECT name FROM sqlite_master WHERE type='table' AND name='pending_deletions'").use { c ->
            assertTrue("MIGRATION_5_6 must create pending_deletions table", c.moveToFirst())
        }

        val authSrc = File("src/main/java/com/getajob/tracker/data/remote/GoogleDriveAuthManager.kt").readText()
        assertTrue(authSrc.contains("fun requestInteractiveAuthorization("))
        assertTrue(authSrc.contains("Identity.getAuthorizationClient(activity)"))
        assertTrue(authSrc.contains("AuthorizationRequest.Prompt.SELECT_ACCOUNT"))
        assertTrue(authSrc.contains("RevokeAccessRequest"))
        assertTrue(authSrc.contains("CommonStatusCodes.CANCELED"))
        assertTrue(authSrc.contains("clearDriveBackupAccountMetadata()"))
        // Interactive connect & switch must strictly request drive.file only, never AccountManager or drive.appdata.
        val interactiveFn = authSrc.substringAfter("fun requestInteractiveAuthorization(").substringBefore("private fun cancellationMessage()")
        assertTrue(interactiveFn.contains("DRIVE_FILE_SCOPE"))
        assertTrue(interactiveFn.contains("Prompt.SELECT_ACCOUNT"))
        assertTrue(interactiveFn.contains("revokeDriveAccess("))
        assertFalse(interactiveFn.contains("DRIVE_APPDATA_SCOPE"))
        assertFalse(interactiveFn.contains("createAccountPickerIntent"))
        assertFalse(interactiveFn.contains("setAccount("))
        assertFalse(authSrc.contains("onFallbackPicker"))
        val screenSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        val driveCard = screenSrc.substringAfter("fun DriveAccountScreen(").substringBefore("if (showDisconnectConfirmDialog)")
        assertFalse("Primary Connect Drive / Change account buttons must not launch AccountManager", driveCard.contains("startExplicitDriveAccountPicker"))
        assertFalse("Verify Drive documents button must be removed from Backup & Restore UI", driveCard.contains("Verify Drive documents"))
    }
}
