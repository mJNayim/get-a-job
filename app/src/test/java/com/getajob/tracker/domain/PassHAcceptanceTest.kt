package com.getajob.tracker.domain

import com.getajob.tracker.data.remote.GoogleDriveApiClient
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PassHAcceptanceTest {

    private data class StubPost(
        val id: String,
        val shortName: String?,
        val orgName: String?,
        val title: String,
        val publishedAt: Long?,
        val firstSeenAt: Long = 1000L
    )

    @Test
    fun organizationGrouper_normalizesHarmlessFormatting_keepsDistinctSeparate_sortsNewestFirst() {
        val posts = listOf(
            StubPost("1", " BEPZA ", "Bangladesh Export Processing Zones Authority", "Office Sohayok", publishedAt = 2000L),
            StubPost("2", "bepza", "BEPZA", "Cum Computer Typist", publishedAt = 3000L),
            StubPost("3", "CCFFD", "CCFFD", "Office Assistant", publishedAt = 5000L),
            StubPost("4", null, "  ", "Unknown Org Post", publishedAt = 1000L)
        )
        val groups = OrganizationGrouper.group(
            posts = posts,
            shortNameOf = { it.shortName },
            orgNameOf = { it.orgName },
            publishedAtOf = { it.publishedAt },
            firstSeenAtOf = { it.firstSeenAt },
            postIdOf = { it.id },
            markedOrgKeys = setOf("bepza")
        )
        assertEquals(3, groups.size)
        // Sorted by newest post first: CCFFD (5000), BEPZA (3000), Other Organizations (1000)
        assertEquals("CCFFD", groups[0].displayName)
        assertEquals(1, groups[0].postCount)
        assertFalse(groups[0].isMarked)

        assertEquals("bepza", groups[1].orgKey)
        assertEquals(2, groups[1].postCount)
        assertTrue(groups[1].isMarked)
        // Posts inside BEPZA sorted newest first
        assertEquals("2", groups[1].posts[0].id)
        assertEquals("1", groups[1].posts[1].id)

        assertEquals(OrganizationGrouper.FALLBACK_ORG_NAME, groups[2].displayName)
        assertEquals(1, groups[2].postCount)
    }

    @Test
    fun circularRuleDetector_detectsTargetBengaliRuleAndExcludesUnrelatedInstructions() {
        val pages = listOf(
            1 to "নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়।",
            2 to "আবেদন ফি অফেরতযোগ্য এবং অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে।",
            3 to "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।",
            4 to "একজন প্রার্থী শুধুমাত্র একটি পদে আবেদন করতে পারবেন।"
        )
        val report = CircularRuleDetector.detectAcrossPages(pages, ocrAvailable = true, ocrFailed = false)
        assertEquals(RuleDetectionStatus.DETECTED, report.status)
        assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
        // Pages 1 & 2 contain ONLY excluded instructions -> MUST NOT trigger any match!
        assertFalse(report.matches.any { it.pageNumber == 1 })
        assertFalse(report.matches.any { it.pageNumber == 2 })
        // Pages 3 & 4 trigger exact single-purpose restriction!
        assertTrue(report.matches.any { it.pageNumber == 3 && it.quality == RuleMatchQuality.EXACT_MATCH })
        assertTrue(report.matches.any { it.pageNumber == 4 && it.quality == RuleMatchQuality.EXACT_MATCH })
        assertTrue(report.note.contains("verify", ignoreCase = true))
    }

    @Test
    fun circularRuleDetector_noMatchNeverImpliesAllowed_andHandlesUnavailableOrFailed() {
        val none = CircularRuleDetector.detectAcrossPages(listOf(1 to "সাধারণ বিজ্ঞপ্তি"), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.NO_MATCH, none.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, none.multiAppPolicy)
        assertEquals(CircularRuleDetectionReport.NO_RESTRICTION_MESSAGE, none.note)
        assertFalse(none.note.contains("not verified", ignoreCase = true))
        assertFalse(none.note.contains("allowed", ignoreCase = true))

        val unavail = CircularRuleDetector.detectAcrossPages(emptyList(), ocrAvailable = false)
        assertEquals(RuleDetectionStatus.OCR_UNAVAILABLE, unavail.status)

        val failed = CircularRuleDetector.detectAcrossPages(emptyList(), ocrAvailable = true, ocrFailed = true)
        assertEquals(RuleDetectionStatus.OCR_FAILED, failed.status)
    }

    @Test
    fun documentIntelligence_andPrioritizer_neverExtractOrDisplayMobileNumber_andRankBestFirst() {
        val sample = """
            Admit Card
            Applicant's Name: MD RAHIM UDDIN
            User ID: BEPZA88421
            Roll No: 2201945
            Mobile: 01712345678
            Venue: Dhaka Polytechnic Institute
            Exam Date: 15/02/2027
            Exam Time: 10:00 AM
            Reporting Time: 09:00 AM
        """.trimIndent()
        val info = DocumentIntelligence.analyze(sample, "admit.pdf")
        assertNull("Mobile numbers must NOT be extracted per Pass H", info.mobile)

        val prioritized = ExtractionPrioritizer.prioritize(info, extractionSucceeded = true)
        assertEquals("User ID", prioritized.primaryResult?.label)
        assertEquals("BEPZA88421", prioritized.primaryResult?.value)
        assertTrue(prioritized.otherDetectedResults.isNotEmpty())
        assertFalse(prioritized.otherDetectedResults.any { it.label.contains("Mobile", ignoreCase = true) })
        assertFalse(prioritized.otherDetectedResults.any { it.value.contains("01712345678") })
    }

    @Test
    fun portalAdapter_honestPublicAdmitCardAndApplicantCopyFallback() = runTest {
        val adapter = PortalAdapterRegistry.resolve("http://bepza.teletalk.com.bd", DocumentStage.APPLICANT_COPY)
        val appCopy = adapter.checkAvailability(
            postPrimaryId = "101",
            stage = DocumentStage.APPLICANT_COPY,
            applicationUrl = "https://bepza.teletalk.com.bd/apply.php",
            knownPublicDocUrl = null
        )
        assertTrue(appCopy is PortalAvailabilityResult.BrowserFallbackRequired)

        val admitPdf = adapter.checkAvailability(
            postPrimaryId = "101",
            stage = DocumentStage.ADMIT_CARD,
            applicationUrl = "https://bepza.teletalk.com.bd/apply.php",
            knownPublicDocUrl = "https://alljobs.teletalk.com.bd/media/admit_101.pdf"
        )
        assertTrue(admitPdf is PortalAvailabilityResult.Available)
        assertEquals("https://alljobs.teletalk.com.bd/media/admit_101.pdf", (admitPdf as PortalAvailabilityResult.Available).downloadUrl)

        val missing = adapter.checkAvailability(
            postPrimaryId = "101",
            stage = DocumentStage.ADMIT_CARD,
            applicationUrl = null,
            knownPublicDocUrl = null
        )
        assertTrue(missing is PortalAvailabilityResult.NotPublished)
    }

    @Test
    fun encryptedBackupV1_roundTripsCredentialsAppStatesAndDocumentMetadata_withoutPlaintext() {
        val payload = GetAJobBackupPayload(
            credentials = listOf(
                BackupCredentialRecord("101", "bepza.teletalk.com.bd", "BEP9911", "S3cr3t!Pass1", "TX1", 10L),
                BackupCredentialRecord("102", "ndr.teletalk.com.bd", "NDR7722", "S3cr3t!Pass2", "TX2", 20L)
            ),
            applicationStates = listOf(
                BackupApplicationState("101", ApplicationStatus.APPLIED.name, notes = "Paid on time"),
                BackupApplicationState("102", ApplicationStatus.ADMIT_CARD.name, rollNumber = "550123")
            ),
            documents = listOf(
                BackupDocumentMetadata(
                    postPrimaryId = "101",
                    stage = DocumentStage.APPLICANT_COPY.name,
                    sequenceNumber = 2,
                    fileName = "Applicant_Copy.pdf",
                    mimeType = "application/pdf",
                    sizeBytes = 102400L,
                    driveFileId = "drv_app_copy_101",
                    webViewLink = "https://drive.google.com/file/d/drv_app_copy_101/view",
                    uploadedAt = 1234L
                )
            )
        )
        val pw = "StrongRecovery#2026".toCharArray()
        val encrypted = EncryptedBackupCodec.encrypt(payload, pw)
        val rawStr = String(encrypted, Charsets.ISO_8859_1)
        assertFalse(rawStr.contains("S3cr3t!Pass1"))
        assertFalse(rawStr.contains("BEP9911"))
        assertFalse(rawStr.contains("drv_app_copy_101"))

        val decoded = EncryptedBackupCodec.decrypt(encrypted, pw)
        assertTrue(decoded is BackupDecodeResult.Success)
        val ok = (decoded as BackupDecodeResult.Success).payload
        assertEquals(2, ok.credentials.size)
        assertEquals("BEP9911", ok.credentials.first { it.postPrimaryId == "101" }.userId)
        assertEquals("S3cr3t!Pass2", ok.credentials.first { it.postPrimaryId == "102" }.password)
        assertEquals(1, ok.documents.size)
        assertEquals("drv_app_copy_101", ok.documents.first().driveFileId)
    }

    @Test
    fun driveApiClient_verifiesBepzaFlatHierarchy_parentIds_andAtomicDownload() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/drive/v3").toString()
            val uploadBase = server.url("/upload/drive/v3").toString()
            val client = GoogleDriveApiClient(
                httpClient = OkHttpClient(),
                apiBaseUrl = base,
                uploadBaseUrl = uploadBase,
                requireHttpsSessionUrl = false
            )

            // 1. Metadata returns exact parent IDs
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """{"id":"f_app_1","name":"Applicant_Copy.pdf","mimeType":"application/pdf","parents":["folder_office_sohayok"]}"""
                )
            )
            val meta = client.getFileMetadata("tok", "f_app_1")
            assertEquals("Applicant_Copy.pdf", meta.name)
            assertEquals(listOf("folder_office_sohayok"), meta.parents)

            // 2. Drive alt=media atomic download writes PDF bytes cleanly
            val pdfBytes = "%PDF-1.4\n%test\n".toByteArray()
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = String(pdfBytes, Charsets.ISO_8859_1)
                )
            )
            val tempDir = Files.createTempDirectory("gaj_drive_dl").toFile()
            val dest = File(tempDir, "circular.pdf")
            try {
                val downloaded = client.downloadFileTo("tok", "f_circ_1", dest)
                assertEquals(pdfBytes.size.toLong(), downloaded)
                assertTrue(dest.exists())
                assertTrue(dest.readText().startsWith("%PDF-1.4"))
            } finally {
                tempDir.deleteRecursively()
            }

            // 3. Drive flat hierarchy contract: NO redundant document-type subfolder
            assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.CIRCULAR))
            assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.APPLICANT_COPY))
            assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.ADMIT_CARD))
            assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.OTHER))
        } finally {
            server.close()
        }
    }
}
