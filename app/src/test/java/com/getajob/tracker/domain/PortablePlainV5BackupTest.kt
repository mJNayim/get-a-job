package com.getajob.tracker.domain

import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.repository.CompleteRestoreCoordinator
import com.getajob.tracker.data.repository.CompleteRestoreExecutionResult
import com.getajob.tracker.data.repository.CompleteRestoreStoreAdapter
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies the unencrypted, account-free, passwordless portable File Backup format (`GAJF5`):
 * - Export & restore require zero Google account, zero encryption key, zero password, zero network.
 * - Clean-install restore recovers all supported data categories.
 * - Exported bytes are genuinely unencrypted and self-describe `encrypted = false`.
 * - Integrity checks reject corrupt, truncated, tampered, and incompatible archives.
 * - Legacy encrypted/account-bound formats produce clear errors and are never treated as unencrypted.
 * - UI discloses unencrypted status before export and Drive backup functionality remains intact.
 */
class PortablePlainV5BackupTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun richPayload(): CompleteBackupPayload = CompleteBackupPayload(
        jobPosts = listOf(
            BackupJobPostRecord(
                postPrimaryId = "post-101",
                circularId = "circ-1",
                orgName = "Alpha Directorate",
                shortName = "ALPHA",
                postTitle = "Assistant Programmer",
                rawVacancyText = "12",
                parsedVacancy = 12,
                status = ApplicationStatus.APPLIED.name,
                formSubmittedAt = 1_798_500_000_000L,
                rollNumber = "900123",
                examVenue = "Synthetic Venue",
                notes = "Saved portable note"
            ),
            BackupJobPostRecord(
                postPrimaryId = "post-102",
                orgName = "Beta Board",
                postTitle = "Office Assistant",
                status = ApplicationStatus.SAVED.name
            )
        ),
        credentials = listOf(
            BackupCredentialRecord(
                postPrimaryId = "post-101",
                teletalkSubdomain = "alpha.teletalk.com.bd",
                userId = "SYN_PORTABLE_1",
                password = "SyntheticPortablePass!1",
                paymentRef = "SYN-PAY-1",
                updatedAt = 1_798_500_100_000L
            )
        ),
        documents = listOf(
            BackupDocumentMetadata(
                postPrimaryId = "post-101",
                stage = DocumentStage.APPLICANT_COPY.name,
                sequenceNumber = 2,
                fileName = "02_Applicant_Copy.pdf",
                mimeType = "application/pdf",
                sizeBytes = 42_000L,
                driveFileId = "syn_doc_id_1",
                webViewLink = "https://drive.google.com/file/d/syn_doc_id_1/view"
            )
        ),
        inboxDocuments = listOf(
            BackupInboxDocumentRecord(
                fileName = "inbox_sample.pdf",
                mimeType = "application/pdf",
                sizeBytes = 12_345L,
                stage = DocumentStage.CIRCULAR.name,
                detectedOrg = "ALPHA"
            )
        ),
        pendingDeletionTombstones = listOf("deleted-post-99"),
        pendingDeletions = listOf(
            BackupPendingDeletionRecord(
                postPrimaryId = "deleted-post-99",
                orgName = "Old Org",
                postTitle = "Old Post",
                status = "COMPLETED"
            )
        ),
        profileJson = json.encodeToString(
            FormFillKit.serializer(),
            FormFillKit(fullName = "Synthetic Portable User", nid = "0000000000")
        ),
        settings = CompleteSettingsBackupPayload(
            themeMode = "AMOLED",
            scanEnabled = true,
            scanHour = 10,
            scanMinute = 30,
            scanScheduleMode = ScanScheduleMode.ONCE_DAILY.name,
            scanTimeSlotsEncoded = "10:30",
            minVacancyThreshold = 12,
            includeKeywords = "programmer",
            excludeKeywords = "driver",
            hideExpiredInFeed = true,
            preloadWifiOnly = false,
            allowUploadsOverMobileData = true,
            allowBackupsOverMobileData = true,
            markedOrgKeys = listOf("ALPHA"),
            autoBackupEnabled = false,
            autoBackupFrequency = "DAILY"
        ),
        ruleReports = mapOf(
            "post-101" to CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                totalPages = 2,
                pagesProcessed = 2,
                coverageComplete = true,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                analyzedAtEpochMillis = 1_798_500_200_000L
            )
        )
    )

    @Test
    fun exportAndDecode_requiresNoAccountNoSecret_isUnencrypted_andPreservesAllCategories() {
        val bytes = CompleteBackupCodec.encodePortablePlainV5(
            payload = richPayload(),
            appVersionName = "0.3.4",
            appVersionCode = 6L,
            createdAtEpochMillis = 1_798_502_400_000L
        )
        assertEquals(
            "Get_a_Job_Backup_2026-12-29.gajbackup",
            CompleteBackupCodec.suggestedPortableFileName(1_798_502_400_000L)
        )
        assertEquals(CompleteBackupFormat.PORTABLE_PLAIN_GAJF5, CompleteBackupCodec.detectFormat(bytes))

        // Confirm output is genuinely unencrypted (readable JSON with encrypted=false and no account hash/keyId/salt).
        val rawText = String(bytes, Charsets.UTF_8)
        assertTrue(rawText.startsWith("GAJF5\n"))
        assertTrue(rawText.contains("\"encrypted\":false"))
        assertTrue(rawText.contains("SYN_PORTABLE_1"))
        assertTrue(rawText.contains("Synthetic Portable User"))
        assertFalse(rawText.contains("ownerAccountHashHex"))
        assertFalse(rawText.contains("keyId"))
        assertFalse(rawText.contains("accessToken"))
        assertFalse(rawText.contains("refreshToken"))

        // Decode with zero account email, zero key, zero passphrase, zero network.
        val res = CompleteBackupCodec.decodePortablePlainV5(bytes)
        assertTrue(res is CompleteBackupDecodeResult.Success)
        val decoded = (res as CompleteBackupDecodeResult.Success).payload
        assertEquals(2, decoded.jobPosts.size)
        assertEquals("SYN_PORTABLE_1", decoded.credentials.single().userId)
        assertEquals("SyntheticPortablePass!1", decoded.credentials.single().password)
        assertEquals("02_Applicant_Copy.pdf", decoded.documents.single().fileName)
        assertEquals("inbox_sample.pdf", decoded.inboxDocuments.single().fileName)
        assertEquals(listOf("deleted-post-99"), decoded.pendingDeletionTombstones)
        assertEquals(1, decoded.pendingDeletions.size)
        assertTrue(decoded.profileJson!!.contains("Synthetic Portable User"))
        assertEquals("AMOLED", decoded.settings?.themeMode)
        assertEquals(10, decoded.settings?.scanHour)
        assertEquals(30, decoded.settings?.scanMinute)
        assertEquals(12, decoded.settings?.minVacancyThreshold)
        assertEquals(1, decoded.ruleReports.size)
    }

    @Test
    fun cleanInstallRestore_recoversAllSupportedCategoriesWithoutGoogleAccountOrNetwork() = runTest {
        val bytes = CompleteBackupCodec.encodePortablePlainV5(
            payload = richPayload(),
            appVersionName = "0.3.4",
            appVersionCode = 6L
        )
        val decoded = (CompleteBackupCodec.decodePortablePlainV5(bytes) as CompleteBackupDecodeResult.Success).payload

        var storedJobs = emptyList<BackupJobPostRecord>()
        var storedCreds = emptyList<BackupCredentialRecord>()
        var storedDocs = emptyList<BackupDocumentMetadata>()
        var storedInbox = emptyList<BackupInboxDocumentRecord>()
        var storedTombstones = emptyList<String>()
        var storedProfile = FormFillKit()
        var storedSettings = CompleteSettingsBackupPayload()
        var storedRules = emptyMap<String, CircularRuleDetectionReport>()

        val cleanDeviceAdapter = object : CompleteRestoreStoreAdapter<Unit> {
            override suspend fun captureDatabaseSnapshot() = Unit
            override suspend fun restoreDatabase(payload: CompleteBackupPayload, mode: RestoreMode): CompleteRestoreReport {
                storedJobs = payload.jobPosts
                storedCreds = payload.credentials
                storedDocs = payload.documents
                storedInbox = payload.inboxDocuments
                storedTombstones = payload.pendingDeletionTombstones
                return CompleteRestoreReport(
                    jobsRestored = payload.jobPosts.size,
                    credentialsRestored = payload.credentials.size,
                    documentsRestored = payload.documents.size,
                    inboxDocumentsRestored = payload.inboxDocuments.size,
                    tombstonesRestored = payload.pendingDeletionTombstones.size,
                    ruleReportsRestored = 0,
                    profileRestored = false,
                    settingsRestored = false
                )
            }
            override suspend fun restoreDatabaseSnapshot(snapshot: Unit) = Unit
            override suspend fun captureProfileSnapshot() = storedProfile
            override suspend fun restoreProfile(kit: FormFillKit) { storedProfile = kit }
            override suspend fun captureSettingsSnapshot() = storedSettings
            override suspend fun restoreSettings(settings: CompleteSettingsBackupPayload) { storedSettings = settings }
            override suspend fun captureRuleReportsSnapshot() = storedRules
            override suspend fun restoreRuleReports(reports: Map<String, CircularRuleDetectionReport>, replaceExisting: Boolean): Int {
                storedRules = reports
                return reports.size
            }
        }

        val exec = CompleteRestoreCoordinator.execute(decoded, RestoreMode.MERGE, cleanDeviceAdapter)
        assertTrue(exec is CompleteRestoreExecutionResult.Success)
        assertEquals(2, storedJobs.size)
        assertEquals("SYN_PORTABLE_1", storedCreds.single().userId)
        assertEquals("02_Applicant_Copy.pdf", storedDocs.single().fileName)
        assertEquals("inbox_sample.pdf", storedInbox.single().fileName)
        assertEquals(listOf("deleted-post-99"), storedTombstones)
        assertEquals("Synthetic Portable User", storedProfile.fullName)
        assertEquals("AMOLED", storedSettings.themeMode)
        assertEquals(1, storedRules.size)
    }

    @Test
    fun rejectsEmpty_truncated_corrupt_tamperedChecksum_encryptedFlag_andIncompatibleSchema() {
        val valid = CompleteBackupCodec.encodePortablePlainV5(richPayload(), "0.3.4", 6L)
        assertTrue(CompleteBackupCodec.decodePortablePlainV5(ByteArray(0)) is CompleteBackupDecodeResult.Failure)
        assertTrue(CompleteBackupCodec.decodePortablePlainV5("GAJF5\n".toByteArray()) is CompleteBackupDecodeResult.Failure)
        assertTrue(CompleteBackupCodec.decodePortablePlainV5(valid.copyOfRange(0, valid.size / 2)) is CompleteBackupDecodeResult.Failure)
        assertTrue(CompleteBackupCodec.decodePortablePlainV5("not-a-backup".toByteArray()) is CompleteBackupDecodeResult.Failure)

        // Tamper a character in payloadJson -> checksum mismatch
        val tampered = String(valid, Charsets.UTF_8).replace("Saved portable note", "Tampered note text!")
        val tamperRes = CompleteBackupCodec.decodePortablePlainV5(tampered.toByteArray(Charsets.UTF_8))
        assertTrue(tamperRes is CompleteBackupDecodeResult.Failure)
        assertTrue((tamperRes as CompleteBackupDecodeResult.Failure).reason.contains("checksum", ignoreCase = true))

        // encrypted=true rejected
        val markedEncrypted = String(valid, Charsets.UTF_8).replace("\"encrypted\":false", "\"encrypted\":true")
        val encRes = CompleteBackupCodec.decodePortablePlainV5(markedEncrypted.toByteArray(Charsets.UTF_8))
        assertTrue(encRes is CompleteBackupDecodeResult.Failure)
        assertTrue((encRes as CompleteBackupDecodeResult.Failure).reason.contains("Encrypted", ignoreCase = true))

        // Incompatible future roomSchemaVersion rejected
        val futureSchema = CompleteBackupCodec.encodePortablePlainV5(
            payload = richPayload(),
            roomSchemaVersion = CompleteBackupCodec.ROOM_SCHEMA_VERSION + 5
        )
        val schemaRes = CompleteBackupCodec.decodePortablePlainV5(futureSchema)
        assertTrue(schemaRes is CompleteBackupDecodeResult.Failure)
        assertTrue((schemaRes as CompleteBackupDecodeResult.Failure).reason.contains("schema version", ignoreCase = true))
    }

    @Test
    fun legacyEncryptedAndAccountBoundFormats_neverSilentlyDecodedAsUnencrypted_andExplainClearly() {
        val p = richPayload()
        val email = "owner@example.com"

        val gajp4 = CompleteBackupCodec.encodePrivateV4(p, email)
        val r4 = CompleteBackupCodec.decodePortablePlainV5(gajp4)
        assertTrue(r4 is CompleteBackupDecodeResult.Failure)
        assertTrue((r4 as CompleteBackupDecodeResult.Failure).reason.contains("GAJP4"))

        val gaja3 = CompleteBackupCodec.encryptWithAccountKey(p, email, "k1", 1, ByteArray(32) { 7 })
        val r3 = CompleteBackupCodec.decodePortablePlainV5(gaja3)
        assertTrue(r3 is CompleteBackupDecodeResult.Failure)
        assertTrue((r3 as CompleteBackupDecodeResult.Failure).reason.contains("GAJA3"))

        val gajb2 = CompleteBackupCodec.encrypt(p, CompleteBackupCodec.generateRecoveryKey().toCharArray())
        val r2 = CompleteBackupCodec.decodePortablePlainV5(gajb2)
        assertTrue(r2 is CompleteBackupDecodeResult.Failure)
        assertTrue((r2 as CompleteBackupDecodeResult.Failure).reason.contains("encrypted", ignoreCase = true))

        val gajs1 = "GAJS1".toByteArray() + ByteArray(16) { 3 }
        val rs = CompleteBackupCodec.decodePortablePlainV5(gajs1)
        assertTrue(rs is CompleteBackupDecodeResult.Failure)
        assertTrue((rs as CompleteBackupDecodeResult.Failure).reason.contains("GAJS1"))

        val gaju = UnifiedBackupCodec.encrypt(
            GetAJobBackupPayload(),
            email,
            RecoveredBackupKey("k1", 1, UnifiedBackupCodec.generateRandomDek())
        )
        val ru = CompleteBackupCodec.decodePortablePlainV5(gaju)
        assertTrue(ru is CompleteBackupDecodeResult.Failure)
        assertTrue((ru as CompleteBackupDecodeResult.Failure).reason.contains("GAJU"))

        val zipV1 = PortableFileBackupCodec.encode(GetAJobBackupPayload())
        val rz = CompleteBackupCodec.decodePortablePlainV5(zipV1)
        assertTrue(rz is CompleteBackupDecodeResult.Failure)
        assertTrue((rz as CompleteBackupDecodeResult.Failure).reason.contains("ZIP", ignoreCase = true))
    }

    @Test
    fun exportFlow_noAuthNoKeyNoSensitiveLogging_andUiWarnsBeforeExport() {
        val vmSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsViewModel.kt").readText()
        val exportFn = vmSrc.substringAfter("fun exportPortablePlainBackupToFile(")
            .substringBefore("suspend fun decryptAccountBackupFile(")
        assertFalse("Portable export must not request Google auth", exportFn.contains("driveAuthManager"))
        assertFalse("Portable export must not call Drive API", exportFn.contains("driveApiClient"))
        assertFalse("Portable export must not use GoogleDriveKeyVault", exportFn.contains("GoogleDriveKeyVault"))
        assertFalse("Portable export must not encrypt with account key", exportFn.contains("encryptWithAccountKey"))
        assertFalse("Portable export must not use Android Keystore cryptoManager", exportFn.contains("cryptoManager"))
        assertFalse("Portable export must not log backup contents", exportFn.contains("Log."))

        // Verify Google Drive cloud backup remains completely intact.
        assertTrue(vmSrc.contains("CompleteBackupService.uploadPrivateV4BackupToDrive"))
        assertTrue(vmSrc.contains("fun backupStandardToDrive("))
        assertTrue(vmSrc.contains("suspend fun inspectDriveBackupForRestore("))

        // Verify UI clearly warns before launching SAF CreateDocument picker (exact simplified copy, no permanent label).
        val screenSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        assertTrue(screenSrc.contains("showUnencryptedFileExportConfirmDialog"))
        assertFalse(screenSrc.contains("R.string.file_backup_unencrypted_hint"))
        assertTrue(screenSrc.contains("R.string.file_backup_export_warn_title"))
        assertTrue(screenSrc.contains("R.string.file_backup_export_warn_body"))
        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertTrue(stringsXml.contains("Export unencrypted backup?"))
        assertTrue(stringsXml.contains("Anyone with access to this file can read its contents, including your saved logins and personal information."))
    }
}
