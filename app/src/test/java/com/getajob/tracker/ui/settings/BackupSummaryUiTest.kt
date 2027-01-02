package com.getajob.tracker.ui.settings

import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.remote.CompleteBackupService
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.CompleteSettingsBackupPayload
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.UploadState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackupSummaryUiTest {

    private fun sampleJob(
        id: String,
        status: ApplicationStatus,
        formSubmittedAt: Long? = null
    ) = JobPostEntity(
        postPrimaryId = id,
        circularId = "C-$id",
        orgName = "Test Org",
        postTitle = "Post $id",
        rawVacancyText = "5",
        parsedVacancy = 5,
        firstSeenAt = 1000L,
        status = status,
        formSubmittedAt = formSubmittedAt
    )

    @Test
    fun persistedBackupSummary_usesDocumentCountNotUniqueJobs_andExcludesDiscovered() {
        val jobs = listOf(
            sampleJob("s1", ApplicationStatus.SAVED),
            sampleJob("s2", ApplicationStatus.SAVED),
            sampleJob("a1", ApplicationStatus.APPLIED, formSubmittedAt = 2000L),
            sampleJob("a2", ApplicationStatus.APPLIED, formSubmittedAt = 2000L),
            sampleJob("a3", ApplicationStatus.ADMIT_CARD, formSubmittedAt = 2000L),
            sampleJob("o1", ApplicationStatus.DISCOVERED),
            sampleJob("d1", ApplicationStatus.DISCOVERED),
            sampleJob("d2", ApplicationStatus.DISCOVERED)
        )
        val docs = listOf(
            DriveDocumentEntity(
                id = 1L,
                postPrimaryId = "a1",
                stage = DocumentStage.APPLICANT_COPY,
                sequenceNumber = 1,
                fileName = "01_applicant.pdf",
                mimeType = "application/pdf",
                sizeBytes = 100L,
                driveFileId = "drv_1",
                uploadState = UploadState.UPLOADED,
                uploadedAt = 2000L
            ),
            DriveDocumentEntity(
                id = 2L,
                postPrimaryId = "a1",
                stage = DocumentStage.ADMIT_CARD,
                sequenceNumber = 2,
                fileName = "02_admit.pdf",
                mimeType = "application/pdf",
                sizeBytes = 200L,
                driveFileId = "drv_2",
                uploadState = UploadState.UPLOADED,
                uploadedAt = 2000L
            ),
            DriveDocumentEntity(
                id = 3L,
                postPrimaryId = "o1",
                stage = DocumentStage.OTHER,
                sequenceNumber = 3,
                fileName = "03_other.pdf",
                mimeType = "application/pdf",
                sizeBytes = 300L,
                driveFileId = "drv_3",
                uploadState = UploadState.UPLOADED,
                uploadedAt = 2000L
            )
        )
        val inboxDocs = listOf(
            InboxDocumentEntity(
                id = 10L,
                fileName = "inbox.pdf",
                mimeType = "application/pdf",
                sizeBytes = 400L,
                stage = DocumentStage.OTHER,
                driveFileId = "drv_4",
                uploadState = UploadState.UPLOADED,
                uploadedAt = 2000L,
                createdAt = 2000L
            )
        )
        val creds = listOf(
            JobCredentialEntity(
                postPrimaryId = "a1",
                userId = "USER123",
                password = "PASS_SYNTHETIC_ONLY",
                updatedAt = 2000L
            )
        )
        val payload = CompleteBackupService.buildUserOwnedPayload(
            allJobs = jobs,
            allCredentials = creds,
            allDocuments = docs,
            allInboxDocuments = inboxDocs,
            allPendingDeletions = emptyList(),
            profile = FormFillKit(fullName = "Test User"),
            settingsPayload = CompleteSettingsBackupPayload(),
            allRuleReports = emptyMap()
        )
        val category = CompleteBackupCodec.summarizePayload(payload)
        assertEquals(0, category.publicDiscoveredCount)
        assertEquals(6, category.uniqueJobsCount)
        assertEquals(4, category.totalDocumentsCount)

        val persisted = PersistedBackupSummary.fromCategorySummary(category)
        assertEquals(2, persisted.savedCount)
        assertEquals(3, persisted.appliedCount)
        assertEquals(4, persisted.documentsCount) // NOT uniqueJobsCount (6)
        assertEquals(1, persisted.credentialsCount)
        assertTrue(persisted.hasProfile)
        assertTrue(persisted.hasSettings)

        val roundTrip = PersistedBackupSummary.decodeOrNull(PersistedBackupSummary.encode(persisted))
        assertEquals(persisted, roundTrip)
        assertNull(PersistedBackupSummary.decodeOrNull(""))
        assertNull(PersistedBackupSummary.decodeOrNull("{broken"))
    }

    @Test
    fun persistedBackupSummary_reflectsAbsentProfileAndSettingsAccurately() {
        val payload = CompleteBackupPayload(
            jobPosts = emptyList(),
            credentials = emptyList(),
            documents = emptyList(),
            inboxDocuments = emptyList(),
            profileJson = null,
            settings = null
        )
        val persisted = PersistedBackupSummary.fromCategorySummary(CompleteBackupCodec.summarizePayload(payload))
        assertEquals(0, persisted.savedCount)
        assertEquals(0, persisted.appliedCount)
        assertEquals(0, persisted.documentsCount)
        assertEquals(0, persisted.credentialsCount)
        assertFalse(persisted.hasProfile)
        assertFalse(persisted.hasSettings)
    }

    @Test
    fun backupStatusFormatter_neverClaimsSuccessOnFailedCancelledIncompleteOrNoTimestamp() {
        assertNull(BackupStatusFormatter.resolveBadge(null, null))
        assertEquals(
            BackupResultBadge("Unknown", BackupResultTone.NEUTRAL),
            BackupStatusFormatter.resolveBadge(1000L, null)
        )
        assertEquals(
            BackupResultBadge("Ready", BackupResultTone.NEUTRAL),
            BackupStatusFormatter.resolveBadge(null, "Success")
        )
        assertEquals(
            BackupResultBadge("Successful", BackupResultTone.SUCCESS),
            BackupStatusFormatter.resolveBadge(1000L, "Success")
        )
        assertEquals(
            BackupResultBadge("Successful", BackupResultTone.SUCCESS),
            BackupStatusFormatter.resolveBadge(1000L, "Up to date (no changes)")
        )
        assertEquals(
            BackupResultBadge("Incomplete cleanup", BackupResultTone.WARNING),
            BackupStatusFormatter.resolveBadge(1000L, "Old backup cleanup skipped: timeout")
        )
        assertEquals(
            BackupResultBadge("Failed", BackupResultTone.ERROR),
            BackupStatusFormatter.resolveBadge(1000L, "Failed: HTTP 500")
        )
        assertEquals(
            BackupResultBadge("Cancelled", BackupResultTone.WARNING),
            BackupStatusFormatter.resolveBadge(1000L, "Cancelled by user")
        )
        assertEquals(
            BackupResultBadge("Needs reconnect", BackupResultTone.ERROR),
            BackupStatusFormatter.resolveBadge(1000L, "Reconnect Google Drive to back up")
        )
        assertEquals(
            BackupResultBadge("Pending", BackupResultTone.WARNING),
            BackupStatusFormatter.resolveBadge(1000L, "Waiting for unmetered Wi-Fi")
        )
    }

    @Test
    fun persistedDriveDocCheck_formatsHealthyMissingErrorsNoneAndRoundTrips() {
        val healthy = PersistedDriveDocCheck(2, 2, 0, 0, 123456L)
        assertTrue(healthy.isHealthy)
        assertEquals("Drive documents: 2/2 accessible", healthy.displayText())
        assertEquals(healthy, PersistedDriveDocCheck.decodeOrNull(PersistedDriveDocCheck.encode(healthy)))

        val missing = PersistedDriveDocCheck(1, 2, 1, 0, 123456L)
        assertFalse(missing.isHealthy)
        assertEquals("Drive documents: 1/2 accessible · 1 missing", missing.displayText())

        val withError = PersistedDriveDocCheck(1, 3, 1, 1, 123456L)
        assertFalse(withError.isHealthy)
        assertEquals("Drive documents: 1/3 accessible · 1 missing · 1 error", withError.displayText())

        val withErrors = PersistedDriveDocCheck(1, 4, 1, 2, 123456L)
        assertEquals("Drive documents: 1/4 accessible · 1 missing · 2 errors", withErrors.displayText())

        val none = PersistedDriveDocCheck(0, 0, 0, 0, 123456L)
        assertTrue(none.isHealthy)
        assertEquals("Drive documents: None referenced", none.displayText())
        assertNull(PersistedDriveDocCheck.decodeOrNull("invalid"))
    }

    @Test
    fun settingsScreenAndPersistence_useSingleRowCompactSummaryWithoutDriveCheckRow() {
        val screenSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        assertTrue(screenSrc.contains("GoogleDriveBackupStatusContent("))
        assertTrue(screenSrc.contains("BackupStatusFormatter.resolveBadge("))
        assertTrue(screenSrc.contains("BackupSummaryCompactCell("))
        assertTrue(screenSrc.contains("R.drawable.ic_bookmark_outline"))
        assertTrue(screenSrc.contains("R.drawable.ic_check_circle"))
        assertTrue(screenSrc.contains("R.drawable.ic_description"))
        assertTrue(screenSrc.contains("R.drawable.ic_key_round"))
        assertTrue(screenSrc.contains("R.drawable.ic_user_check"))
        assertTrue(screenSrc.contains("R.drawable.ic_settings"))
        assertTrue(screenSrc.contains("Summary available after next backup"))
        assertFalse(screenSrc.contains("30 Dec, 05:01 PM"))
        assertFalse(screenSrc.contains("2/2 accessible"))

        val statusFn = screenSrc
            .substringAfter("private fun GoogleDriveBackupStatusContent(")
            .substringBefore("private fun BackupStatusPill(")
        assertFalse("Removed Drive check text must not appear in backup card", statusFn.contains("Drive check"))
        assertFalse("Removed Drive documents row must not appear in backup card", statusFn.contains("Drive documents:"))
        assertFalse("Removed legacy unavailable timestamp must not appear in backup card", statusFn.contains("Earlier check"))
        assertFalse("Removed cloud check icon must not appear in backup card", statusFn.contains("ic_cloud_check"))
        // Required order: Saved -> Applied -> Documents -> Login -> Profile -> Settings
        val savedIdx = statusFn.indexOf("label = \"Saved\"")
        val appliedIdx = statusFn.indexOf("label = \"Applied\"")
        val docsIdx = statusFn.indexOf("label = \"Documents\"")
        val loginIdx = statusFn.indexOf("label = \"Login\"")
        val profileIdx = statusFn.indexOf("label = \"Profile\"")
        val settingsIdx = statusFn.indexOf("label = \"Settings\"")
        assertTrue(
            "All 6 categories must appear in exact order Saved, Applied, Documents, Login, Profile, Settings",
            savedIdx in 0 until appliedIdx &&
                appliedIdx < docsIdx &&
                docsIdx < loginIdx &&
                loginIdx < profileIdx &&
                profileIdx < settingsIdx
        )
        assertTrue("Single horizontal row must not chunk into 3x2 grid", !statusFn.contains(".chunked("))

        val vmSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsViewModel.kt").readText()
        assertTrue(vmSrc.contains("PersistedBackupSummary.fromCategorySummary"))
        assertTrue(vmSrc.contains("setLastDriveValidationResult("))
        assertNotNull(vmSrc.indexOf("inspectDriveBackupForRestore").takeIf { it >= 0 })

        val repoSrc = File("src/main/java/com/getajob/tracker/data/prefs/SettingsRepository.kt").readText()
        assertTrue(repoSrc.contains("LAST_FULL_BACKUP_SUMMARY_JSON"))
        assertTrue(repoSrc.contains("LAST_DRIVE_DOC_CHECK_JSON"))
        val clearBlock = repoSrc.substringAfter("fun clearDriveBackupAccountMetadata()").substringBefore("fun clearDriveState()")
        assertTrue(clearBlock.contains("LAST_FULL_BACKUP_SUMMARY_JSON"))
        assertTrue(clearBlock.contains("LAST_DRIVE_DOC_CHECK_JSON"))

        // Final polish invariants: no Backup ready badge, red text-only Disconnect in TopAppBar actions,
        // compact green AppGhostActionButton Change account, no Verify Drive documents button,
        // bodyMedium Frequency label, ordinary neutral Backup File controls, and Updates label.
        val driveScreen = screenSrc.substringAfter("fun DriveAccountScreen(").substringBefore("if (showDisconnectConfirmDialog)")
        assertFalse("Backup ready badge must be removed", driveScreen.contains("Backup ready"))
        assertFalse("Verify Drive documents button must be removed from Backup & Restore UI", driveScreen.contains("Verify Drive documents"))
        val topBarBlock = driveScreen.substringAfter("topBar = {").substringBefore("snackbarHost = {")
        assertTrue("Disconnect must sit in TopAppBar actions above the card", topBarBlock.contains("actions = {") && topBarBlock.contains("R.string.action_disconnect"))
        assertTrue("Disconnect must use error red text color", topBarBlock.contains("color = MaterialTheme.colorScheme.error"))
        assertFalse("Disconnect must NOT use solid red button style", driveScreen.contains("solid = true"))
        val driveCardBlock = driveScreen.substringAfter("backup_section_drive").substringBefore("backup_section_unified")
        assertTrue("Change account must use compact AppGhostActionButton", driveCardBlock.contains("AppGhostActionButton(") && driveCardBlock.contains("\"Change account\""))
        assertFalse("Disconnect must not be cramped inside the Google Drive card", driveCardBlock.contains("R.string.action_disconnect"))
        val freqBlock = driveScreen.substringAfter("R.string.backup_frequency_label").substringBefore("R.string.network_prefs_title")
        assertTrue("Frequency label must use bodyMedium matching prior typography", freqBlock.contains("MaterialTheme.typography.bodyMedium"))
        assertFalse("Frequency label must not use oversized bodyLarge", freqBlock.contains("MaterialTheme.typography.bodyLarge"))
        val fileCard = driveScreen.substringAfter("R.string.file_backup_title")
        assertTrue("Backup File must use ordinary neutral AppSecondaryActionButton controls", fileCard.contains("AppSecondaryActionButton("))
        assertFalse("Backup File must not use primary CTA buttons", fileCard.contains("AppPrimaryActionButton("))
        assertFalse("Backup File must not use subdued ghost buttons", fileCard.contains("AppGhostActionButton("))

        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertTrue("Updates label must replace Check for Updates", stringsXml.contains("<string name=\"more_check_updates_title\">Updates</string>"))
        assertFalse("Old Check for Updates title must not remain", stringsXml.contains(">Check for Updates<"))
    }
}
