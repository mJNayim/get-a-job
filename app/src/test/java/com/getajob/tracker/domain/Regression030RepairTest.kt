package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.ExtractedTextResult
import com.getajob.tracker.data.doc.ExtractionStatus
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.ScanSettings
import com.getajob.tracker.data.remote.DocumentUploadService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Regression030RepairTest {

    /** Verified live Alljobs CCFFD fixture (2026-12-27): 5 posts total, 3 with 10+ vacancies. */
    private fun ccffdFivePosts(): List<JobPostEntity> = listOf(
        JobPostEntity(
            postPrimaryId = "15873",
            orgName = "Office of the Chief Conservator of Forests(CCFFD)",
            shortName = "CCFFD",
            postTitle = "Office Support Staff",
            rawVacancyText = "220",
            parsedVacancy = 220,
            applicationUrl = "https://ccffd.teletalk.com.bd/",
            deadlineAt = System.currentTimeMillis() + 18L * 86_400_000L,
            firstSeenAt = 1000L
        ),
        JobPostEntity(
            postPrimaryId = "15872",
            orgName = "Office of the Chief Conservator of Forests(CCFFD)",
            shortName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            rawVacancyText = "94",
            parsedVacancy = 94,
            applicationUrl = "https://ccffd.teletalk.com.bd/",
            deadlineAt = System.currentTimeMillis() + 18L * 86_400_000L,
            firstSeenAt = 1000L
        ),
        JobPostEntity(
            postPrimaryId = "15871",
            orgName = "Office of the Chief Conservator of Forests(CCFFD)",
            shortName = "CCFFD",
            postTitle = "Surveyor",
            rawVacancyText = "08",
            parsedVacancy = 8,
            applicationUrl = "https://ccffd.teletalk.com.bd/",
            deadlineAt = System.currentTimeMillis() + 18L * 86_400_000L,
            firstSeenAt = 1000L
        ),
        JobPostEntity(
            postPrimaryId = "15870",
            orgName = "Office of the Chief Conservator of Forests(CCFFD)",
            shortName = "CCFFD",
            postTitle = "Draftsman (Non-Diploma Holder)",
            rawVacancyText = "07",
            parsedVacancy = 7,
            applicationUrl = "https://ccffd.teletalk.com.bd/",
            deadlineAt = System.currentTimeMillis() + 18L * 86_400_000L,
            firstSeenAt = 1000L
        ),
        JobPostEntity(
            postPrimaryId = "15869",
            orgName = "Office of the Chief Conservator of Forests(CCFFD)",
            shortName = "CCFFD",
            postTitle = "Stenotypist cum-Computer Operator",
            rawVacancyText = "16",
            parsedVacancy = 16,
            applicationUrl = "https://ccffd.teletalk.com.bd/",
            deadlineAt = System.currentTimeMillis() + 18L * 86_400_000L,
            firstSeenAt = 1000L
        )
    )

    @Test
    fun ccffdFixture_allFivePostsEvaluated_neverCollapsedOrTruncated() {
        val posts = ccffdFivePosts()
        val now = System.currentTimeMillis()

        // FeedFilterHelper: 10+ keeps 3 (220, 94, 16), All keeps all 5!
        val qualifying10 = posts.filter { p ->
            FeedFilterHelper.matches(
                post = FilterablePost(p.postTitle, p.postTitleBn, "${p.orgName} ${p.shortName}", p.parsedVacancy, p.deadlineAt),
                seenAt = null,
                firstSeenAt = p.firstSeenAt,
                status = p.status,
                isEligible = true,
                keywordCriteria = FilterCriteria(minVacancyThreshold = 10),
                filter = HomeFilterState(minVacancy = 10),
                lastAcknowledgedEpochMillis = 0L,
                hideExpired = true,
                nowMillis = now
            )
        }
        val qualifyingAll = posts.filter { p ->
            FeedFilterHelper.matches(
                post = FilterablePost(p.postTitle, p.postTitleBn, "${p.orgName} ${p.shortName}", p.parsedVacancy, p.deadlineAt),
                seenAt = null,
                firstSeenAt = p.firstSeenAt,
                status = p.status,
                isEligible = true,
                keywordCriteria = FilterCriteria(minVacancyThreshold = 1),
                filter = HomeFilterState(minVacancy = null),
                lastAcknowledgedEpochMillis = 0L,
                hideExpired = true,
                nowMillis = now
            )
        }
        assertEquals(3, qualifying10.size)
        assertEquals(5, qualifyingAll.size)

        // OrganizationGrouper keeps all 5 distinct posts in 1 CCFFD folder.
        val groups = OrganizationGrouper.group(
            posts = posts,
            shortNameOf = { it.shortName },
            orgNameOf = { it.orgName },
            publishedAtOf = { it.publishedAt },
            firstSeenAtOf = { it.firstSeenAt },
            postIdOf = { it.postPrimaryId }
        )
        assertEquals(1, groups.size)
        assertEquals(5, groups.first().postCount)

        // SMS matcher returns ALL 5 CCFFD posts (not truncated to 1 or collapsed).
        val smsText = "Congrats! Applicant, payment completed for Surveyor of CCFFD through Teletalk. User: AB12CD34 and Pass: XY9988Z. Visit https://ccffd.teletalk.com.bd/"
        val parsed = SmsPasswordParser.parse(smsText)
        assertNotNull(parsed)
        val smsMatches = SmsPasswordParser.matchApplications(parsed!!, smsText, posts, emptyMap())
        assertEquals(5, smsMatches.size)
        assertEquals("15871", smsMatches.first().post.postPrimaryId)
        assertTrue(SmsPasswordParser.DEFAULT_MATCH_LIMIT >= 25)

        // Document matcher also returns ALL 5 distinct CCFFD posts.
        val docText = "Applicant's Copy\nOffice of the Chief Conservator of Forests (CCFFD)\nPost Name: Office Support Staff\nhttps://ccffd.teletalk.com.bd/"
        val docInfo = DocumentIntelligence.analyze(docText)
        val docMatches = DocumentIntelligence.matchJobs(docInfo, docText, posts)
        assertEquals(5, docMatches.size)
        assertEquals("15873", docMatches.first().post.postPrimaryId)
    }

    @Test
    fun ocrConfidence_separatesTextQuality_fromClassification_andFlagsUncertainFields() {
        val digital = ExtractedTextResult(
            text = "Admit Card\nRoll No: 123456\nExam Date: 20/01/2027\nExam Time: 10:00 AM",
            status = ExtractionStatus.SUCCESS_NATIVE,
            usedOcr = false,
            ocrEngineConfidence = null
        )
        assertEquals("Digital PDF text", digital.textQualityLabel())

        val goodOcr = ExtractedTextResult(
            text = "Applicant's Copy User ID: ABC12345",
            status = ExtractionStatus.SUCCESS_OCR,
            usedOcr = true,
            ocrEngineConfidence = 79
        )
        assertEquals("OCR quality ~79%", goodOcr.textQualityLabel())

        val poorOcr = ExtractedTextResult(
            text = "User ID: AB12",
            status = ExtractionStatus.SUCCESS_OCR,
            usedOcr = true,
            ocrEngineConfidence = 42
        )
        assertEquals("Low OCR quality (~42%)", poorOcr.textQualityLabel())

        val info = DocumentIntelligence.analyze("Applicant's Copy\nUser ID: AB12")
        val lowPriority = ExtractionPrioritizer.prioritize(
            info = info,
            extractionSucceeded = true,
            ocrEngineConfidence = 42,
            readableSignalScore = poorOcr.readableSignalScore
        )
        assertTrue(lowPriority.needsManualReview)
        assertTrue(lowPriority.hasAmbiguousCredential)
        assertEquals(FieldConfidenceTier.AMBIGUOUS, lowPriority.primaryResult?.tier)
        assertNotNull(lowPriority.primaryResult?.validationNote)

        val goodInfo = DocumentIntelligence.analyze("Applicant's Copy\nUser ID: ABC12345")
        val highPriority = ExtractionPrioritizer.prioritize(
            info = goodInfo,
            extractionSucceeded = true,
            ocrEngineConfidence = 88,
            readableSignalScore = 0.95f
        )
        assertNotEquals(FieldConfidenceTier.FAILED, highPriority.overallTier)
        assertTrue((highPriority.primaryResult?.confidence ?: 0f) > (lowPriority.primaryResult?.confidence ?: 1f))
    }

    @Test
    fun unifiedArchitectureContracts_noCredDeleteOnDocs_sharedCircularService_andDriveReadyCheck() {
        val docsScreen = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertFalse("Must NOT have credential Delete button on Documents page", docsScreen.contains("Delete User ID and Password"))
        assertFalse("Must NOT retain deleteCredentialTarget dialog", docsScreen.contains("deleteCredentialTarget"))
        assertTrue("Must retain Copy User ID", docsScreen.contains("Copy User ID"))
        assertTrue("Must retain Copy Password", docsScreen.contains("Copy Password"))
        assertTrue("Must expose raw extracted text review toggle", docsScreen.contains("Raw text"))
        assertTrue("Must expose inline extracted field editing", docsScreen.contains("Edit fields"))

        val docsVm = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue("DocumentsViewModel must route uploads through shared DocumentUploadService", docsVm.contains("documentUploadService.saveAndQueueDocument"))
        assertTrue("DocumentsViewModel must exclude pending-deleted posts when matching", docsVm.contains("getVisibleJobsSnapshot()"))
        assertTrue("DocumentsViewModel must check visible credentials only", docsVm.contains("getVisibleCredentialByPostId"))

        val detailVm = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailViewModel.kt").readText()
        assertTrue("JobDetailViewModel must route Circular/SAF uploads through shared DocumentUploadService", detailVm.contains("documentUploadService.saveAndQueueDocument"))
        assertTrue("JobDetailViewModel must use shared isDriveReady check", detailVm.contains("DocumentUploadService.isDriveReady(settings)"))
        assertTrue("JobDetailViewModel must report 48h exam reminder only", detailVm.contains("Exam reminder scheduled (48h before)"))

        val daos = File("src/main/java/com/getajob/tracker/data/local/Daos.kt").readText()
        assertTrue("Pending-deletion filter must exclude active deletions only so completed tombstones cannot black-hole fresh re-listings", daos.contains("WHERE status != 'COMPLETED'"))

        val pipeline = File("src/main/java/com/getajob/tracker/ui/pipeline/PipelineScreen.kt").readText()
        assertTrue("Applied deletion must invoke shared RecruitmentDeletionService", pipeline.contains("svc?.deleteRecruitment("))
        val delSvc = File("src/main/java/com/getajob/tracker/data/remote/RecruitmentDeletionService.kt").readText()
        assertTrue("Local-only Applied deletions must purge synchronously", delSvc.contains("purgeImmediatelyIfLocalOnly = true"))

        assertTrue(DocumentUploadService.isDriveReady(ScanSettings(driveConnected = true, driveNeedsReconnect = false)))
        assertFalse(DocumentUploadService.isDriveReady(ScanSettings(driveConnected = true, driveNeedsReconnect = true)))
        assertFalse(DocumentUploadService.isDriveReady(ScanSettings(driveConnected = false, driveNeedsReconnect = false)))
    }
}
