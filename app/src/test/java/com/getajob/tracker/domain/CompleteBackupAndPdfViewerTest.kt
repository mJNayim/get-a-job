package com.getajob.tracker.domain

import com.getajob.tracker.ui.pdf.PdfViewerViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive verification suite covering:
 * - Complete cross-device encrypted `GAJB2` backup codec (no Android Keystore dependency!)
 * - Field-by-field completeness (DISCOVERED jobs, formSubmittedAt, feeDeadlineAt, reportingTimeText,
 *   examInstructions, all settings, credentials, profile, documents metadata, inbox metadata, rule reports)
 * - Wrong recovery secret, tampered header AAD, tampered ciphertext, truncated archive rejection
 * - Deterministic content SHA-256 (ignores volatile manifest timestamp for skip-if-unchanged)
 * - Legacy format detection (`GAJB1`, `.gajbackup` ZIP v1, `GAJS1`, `GAJU`)
 * - PDF Viewer normalized bounding-box coordinate validation & fallback guards
 * - Drive upload metadata/size verification contract & automatic full-backup contract
 */
class CompleteBackupAndPdfViewerTest {

    private fun samplePayload(): CompleteBackupPayload {
        val jobs = listOf(
            BackupJobPostRecord(
                postPrimaryId = "1001",
                circularId = "ADV-2026-01",
                orgName = "Ministry Example",
                shortName = "MEX",
                postTitle = "Assistant Officer",
                postTitleBn = "সহকারী কর্মকর্তা",
                rawVacancyText = "25",
                parsedVacancy = 25,
                applicationUrl = "https://mex.teletalk.com.bd",
                circularPdfUrl = "https://alljobs.teletalk.com.bd/sample.pdf",
                publishedAt = 1_767_000_000_000L,
                deadlineAt = 1_768_000_000_000L,
                firstSeenAt = 1_767_000_100_000L,
                status = ApplicationStatus.APPLIED.name,
                formSubmittedAt = 1_767_100_000_000L,
                feeDeadlineAt = 1_767_359_200_000L,
                examDateAt = 1_769_000_000_000L,
                driveFolderId = "drv_folder_1",
                rollNumber = "123456",
                examVenue = "Dhaka Center",
                notes = "Bring original NID",
                reportingTimeText = "09:00 AM",
                examInstructions = "Black ballpoint pen only.",
                openingAt = 1_766_900_000_000L,
                discoveredDateDhaka = "2026-12-29"
            ),
            BackupJobPostRecord(
                postPrimaryId = "1002",
                orgName = "Another Org",
                shortName = "AORG",
                postTitle = "Data Entry Operator",
                rawVacancyText = "12",
                parsedVacancy = 12,
                status = ApplicationStatus.DISCOVERED.name,
                firstSeenAt = 1_767_000_200_000L
            )
        )
        val creds = listOf(
            BackupCredentialRecord(
                postPrimaryId = "1001",
                teletalkSubdomain = "mex.teletalk.com.bd",
                userId = "SYNTHETIC_USER",
                password = "SYNTHETIC_PASS_VALUE",
                paymentRef = "TXN-SYNTH-01",
                updatedAt = 1_767_100_500_000L
            )
        )
        val docs = listOf(
            BackupDocumentMetadata(
                postPrimaryId = "1001",
                stage = DocumentStage.APPLICANT_COPY.name,
                sequenceNumber = 2,
                fileName = "Applicant_Copy.pdf",
                mimeType = "application/pdf",
                sizeBytes = 740_000L,
                driveFileId = "drv_file_abc",
                webViewLink = "https://drive.google.com/file/d/drv_file_abc/view",
                uploadedAt = 1_767_101_000_000L
            )
        )
        val inbox = listOf(
            BackupInboxDocumentRecord(
                fileName = "Unmatched.pdf",
                mimeType = "application/pdf",
                sizeBytes = 50_000L,
                driveFileId = "drv_inbox_1",
                detectedOrg = "UNKNOWN",
                createdAt = 1_767_102_000_000L
            )
        )
        val settings = CompleteSettingsBackupPayload(
            themeMode = "AMOLED",
            scanEnabled = true,
            scanHour = 11,
            scanMinute = 30,
            scanScheduleMode = ScanScheduleMode.TWICE_DAILY.name,
            scanTimeSlotsEncoded = "11:30,18:00",
            exactAlarmPreferred = true,
            notifyNewPosts = true,
            notifyDeadlineExtensions = false,
            notifySavedReminders = true,
            notifyExamReminders = true,
            minVacancyThreshold = 15,
            includeKeywords = "officer",
            excludeKeywords = "driver",
            hideExpiredInFeed = true,
            preloadWifiOnly = true,
            allowUploadsOverMobileData = false,
            allowBackupsOverMobileData = true,
            markedOrgKeys = listOf("aorg"),
            autoBackupEnabled = true,
            autoBackupFrequency = "EVERY_3_DAYS",
            dismissedUpdateVersion = "0.3.9",
            lastNotifiedUpdateVersion = "0.4.0"
        )
        val rule = CircularRuleDetectionReport(
            status = RuleDetectionStatus.DETECTED,
            matches = listOf(
                DetectedCircularRule(
                    ruleId = "bn_one_post",
                    classification = "Single-post restriction",
                    phrase = "একটি পদেই আবেদন",
                    matchedSnippet = "একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন",
                    pageNumber = 2,
                    quality = RuleMatchQuality.EXACT_MATCH,
                    boundingBox = NormalizedRect(0.10f, 0.42f, 0.88f, 0.47f)
                )
            ),
            multiAppPolicy = MultiAppPolicy.PROHIBITED,
            sourceUrlOrHash = "deadbeef",
            sourceSizeBytes = 1000L,
            analyzedAtEpochMillis = 1_767_103_000_000L,
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
            totalPages = 4,
            pagesProcessed = 4,
            coverageComplete = true
        )
        return CompleteBackupPayload(
            jobPosts = jobs,
            credentials = creds,
            documents = docs,
            inboxDocuments = inbox,
            pendingDeletionTombstones = listOf("9999"),
            profileJson = """{"fullName":"Synthetic User","nid":"0000000000"}""",
            settings = settings,
            ruleReports = mapOf("1001" to rule)
        )
    }

    @Test
    fun gajb2_roundTrip_crossDeviceEncrypted_noPlaintext_allFieldsPreserved() {
        val recoveryKey = CompleteBackupCodec.generateRecoveryKey()
        assertTrue(CompleteBackupCodec.isSecretStrongEnough(recoveryKey))
        assertTrue("Generated key must be grouped nicely (length=${recoveryKey.length})", recoveryKey.length == 39)

        val payload = samplePayload()
        val archive = CompleteBackupCodec.encrypt(
            payload = payload,
            secret = recoveryKey.toCharArray(),
            appVersionName = "0.3.0",
            appVersionCode = 2L,
            createdAtEpochMillis = 1_767_200_000_000L
        )
        assertEquals(CompleteBackupFormat.PORTABLE_ENCRYPTED_GAJB2, CompleteBackupCodec.detectFormat(archive))

        // Verify zero plaintext credentials/PII appear anywhere inside encrypted archive bytes.
        val rawLatin = String(archive, Charsets.ISO_8859_1)
        assertFalse(rawLatin.contains("SYNTHETIC_USER"))
        assertFalse(rawLatin.contains("SYNTHETIC_PASS_VALUE"))
        assertFalse(rawLatin.contains("Synthetic User"))
        assertFalse(rawLatin.contains("Assistant Officer"))
        assertFalse(rawLatin.contains("Bring original NID"))

        // Simulate clean device loss: decrypt strictly with archive bytes + recovery key (no Keystore!).
        val decoded = CompleteBackupCodec.decrypt(archive, recoveryKey.toCharArray())
        assertTrue(decoded is CompleteBackupDecodeResult.Success)
        val out = (decoded as CompleteBackupDecodeResult.Success).payload
        assertEquals(2, out.manifest.jobsCount)
        assertEquals(1, out.manifest.credentialsCount)
        assertEquals(1, out.manifest.documentsCount)
        assertEquals(1, out.manifest.inboxDocumentsCount)
        assertEquals(1, out.manifest.tombstonesCount)
        assertEquals(1, out.manifest.ruleReportsCount)
        assertTrue(out.manifest.hasProfile)
        assertTrue(out.manifest.hasSettings)

        // Previously omitted application fields MUST round-trip verbatim.
        val applied = out.jobPosts.first { it.postPrimaryId == "1001" }
        assertEquals(1_767_100_000_000L, applied.formSubmittedAt)
        assertEquals(1_767_359_200_000L, applied.feeDeadlineAt)
        assertEquals("09:00 AM", applied.reportingTimeText)
        assertEquals("Black ballpoint pen only.", applied.examInstructions)
        assertEquals("Bring original NID", applied.notes)
        // DISCOVERED-only job MUST also be included!
        assertTrue(out.jobPosts.any { it.postPrimaryId == "1002" && it.status == ApplicationStatus.DISCOVERED.name })

        // Complete settings MUST round-trip field by field.
        assertEquals(payload.settings, out.settings)
        assertEquals("drv_file_abc", out.documents.first().driveFileId)
        assertEquals(5, out.ruleReports["1001"]?.analysisVersion)
        assertEquals("SYNTHETIC_PASS_VALUE", out.credentials.first().password)
    }

    @Test
    fun gajb2_rejectsWrongKey_weakSecret_tamperedHeader_tamperedCiphertext_andTruncation() {
        val key = CompleteBackupCodec.generateRecoveryKey()
        val archive = CompleteBackupCodec.encrypt(samplePayload(), key.toCharArray())

        // Weak secret rejected on encrypt.
        val weakThrown = runCatching {
            CompleteBackupCodec.encrypt(samplePayload(), "short".toCharArray())
        }.isFailure
        assertTrue("Weak secret (<12 chars) must be rejected", weakThrown)

        // Wrong recovery key fails cleanly.
        val wrong = CompleteBackupCodec.decrypt(archive, "WRONG-RECOVERY-KEY-1234".toCharArray())
        assertTrue(wrong is CompleteBackupDecodeResult.Failure)

        // Tampered header AAD byte fails cleanly.
        val badHeader = archive.copyOf().also { it[10] = (it[10].toInt() xor 0xFF).toByte() }
        assertTrue(CompleteBackupCodec.decrypt(badHeader, key.toCharArray()) is CompleteBackupDecodeResult.Failure)

        // Tampered ciphertext byte fails cleanly.
        val badCipher = archive.copyOf().also { it[it.lastIndex - 5] = (it[it.lastIndex - 5].toInt() xor 0x01).toByte() }
        assertTrue(CompleteBackupCodec.decrypt(badCipher, key.toCharArray()) is CompleteBackupDecodeResult.Failure)

        // Truncated archive fails cleanly.
        val truncated = archive.copyOf(24)
        assertTrue(CompleteBackupCodec.decrypt(truncated, key.toCharArray()) is CompleteBackupDecodeResult.Failure)
    }

    @Test
    fun gajb2_contentHash_ignoresTimestamp_changesOnMutation() {
        val base = samplePayload()
        val a = CompleteBackupCodec.withComputedManifest(base, "0.3.0", 2L, createdAtEpochMillis = 1000L)
        val b = CompleteBackupCodec.withComputedManifest(base, "0.3.0", 2L, createdAtEpochMillis = 999999L)
        assertEquals(a.manifest.contentSha256, b.manifest.contentSha256)

        val changed = CompleteBackupCodec.withComputedManifest(
            base.copy(jobPosts = base.jobPosts.drop(1)),
            "0.3.0",
            2L,
            createdAtEpochMillis = 1000L
        )
        assertNotEquals(a.manifest.contentSha256, changed.manifest.contentSha256)
    }

    @Test
    fun legacyFormatDetection_recognizesAllPriorFormats() {
        val key = CompleteBackupCodec.generateRecoveryKey()
        val v2 = CompleteBackupCodec.encrypt(samplePayload(), key.toCharArray())
        assertEquals(CompleteBackupFormat.PORTABLE_ENCRYPTED_GAJB2, CompleteBackupCodec.detectFormat(v2))

        val v1 = EncryptedBackupCodec.encrypt(
            GetAJobBackupPayload(credentials = listOf(BackupCredentialRecord("1", null, "u", "p"))),
            "legacyPass123".toCharArray()
        )
        assertEquals(CompleteBackupFormat.LEGACY_PASSPHRASE_GAJB1, CompleteBackupCodec.detectFormat(v1))
        assertTrue(EncryptedBackupCodec.decrypt(v1, "legacyPass123".toCharArray()) is BackupDecodeResult.Success)

        val zipV1 = PortableFileBackupCodec.encode(GetAJobBackupPayload())
        assertEquals(CompleteBackupFormat.LEGACY_PORTABLE_ZIP_V1, CompleteBackupCodec.detectFormat(zipV1))

        val gajs1 = "GAJS1ciphertext_bytes".toByteArray(Charsets.UTF_8)
        assertEquals(CompleteBackupFormat.LEGACY_DEVICE_KEY_GAJS1, CompleteBackupCodec.detectFormat(gajs1))

        val gaju = "GAJUciphertext_bytes".toByteArray(Charsets.UTF_8)
        assertEquals(CompleteBackupFormat.LEGACY_UNIFIED_GAJU, CompleteBackupCodec.detectFormat(gaju))
    }

    @Test
    fun pdfViewer_boundingBoxValidation_andContracts() {
        // Valid normalized text line box passes.
        assertTrue(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(0.08f, 0.40f, 0.90f, 0.46f)))
        // Null, out-of-bounds, inverted, degenerate, NaN, and full-page boxes are rejected safely.
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(null))
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(-0.1f, 0.2f, 0.5f, 0.3f)))
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(0.1f, 0.2f, 1.2f, 0.3f)))
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(0.6f, 0.2f, 0.4f, 0.3f)))
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(0.1f, 0.1f, 0.102f, 0.12f)))
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(0f, 0f, 1f, 0.95f)))
        assertFalse(PdfViewerViewModel.isValidNormalizedRect(NormalizedRect(Float.NaN, 0.2f, 0.5f, 0.3f)))

        val viewerSrc = File("src/main/java/com/getajob/tracker/ui/pdf/PdfViewerScreen.kt").readText()
        assertTrue("Viewer must expose direct Go to restriction action", viewerSrc.contains("Go to restriction"))
        assertTrue("Viewer must use honest NO_MATCH wording", viewerSrc.contains("No matching restriction found"))
        assertTrue("Viewer must guard NO_MATCH against claiming certainty", viewerSrc.contains("cannot guarantee absence"))
        assertTrue("Viewer must provide Analyze action when NOT_ANALYZED", viewerSrc.contains("\"Analyze\""))
        assertTrue("Viewer must provide Retry action when failed", viewerSrc.contains("\"Retry\""))
        assertTrue("Viewer must validate highlight box coordinates before drawing", viewerSrc.contains("isValidNormalizedRect"))

        val uploadWorkerSrc = File("src/main/java/com/getajob/tracker/worker/DriveUploadWorker.kt").readText()
        assertTrue("All Drive upload paths must verify uploaded file ID and size", uploadWorkerSrc.contains("verifyUploadedDriveFile("))

        val autoBackupSrc = File("src/main/java/com/getajob/tracker/worker/DriveBackupWorker.kt").readText()
        assertTrue("Automatic backup must upload complete GAJD5 incremental archive, NOT settings-only JSON", autoBackupSrc.contains("CompleteBackupService.uploadIncrementalV5BackupToDrive"))
        assertFalse("Automatic backup must NOT upload settings-only JSON", autoBackupSrc.contains("AppSettingsBackupCodec.encode"))
        assertFalse("Automatic backup must NOT require a Recovery Key", autoBackupSrc.contains("backupRecoveryStore"))
    }
}
