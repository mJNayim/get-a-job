package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.PdfTextExtractor
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.ui.feed.FeedViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

class PassCDocumentAndDiscoveryTest {

    @Test
    fun classifyAndExtractAdmitCardFieldsWithoutExposingPassword() {
        val text = """
            Bangladesh Inland Water Transport Authority (BIWTA)
            ADMIT CARD
            Post Name: Assistant Engineer
            Applicant's Name: Md. Rahim Uddin
            User ID: BIWTA8842
            Password: SuperSecretPassword123
            Roll No: 405812
            Exam Date: 18/01/2027
            Venue: Dhaka Residential Model College
            Memo No: 18.11.0000.123.45.2026
        """.trimIndent()

        val info = DocumentIntelligence.analyze(text, "admit_card.pdf")
        assertEquals(DocumentStage.ADMIT_CARD, info.probableStage)
        assertEquals("Md. Rahim Uddin", info.applicantName)
        assertEquals("BIWTA8842", info.userId)
        assertEquals("405812", info.rollNumber)
        assertEquals("18/01/2027", info.examDateText)
        assertEquals("Dhaka Residential Model College", info.examVenue)
        assertTrue("Should warn when password appears in document", info.passwordDetected)
        assertFalse(
            "Extracted summary must never include raw password",
            info.summaryLine().contains("SuperSecretPassword123")
        )
        assertEquals(ApplicationStatus.ADMIT_CARD, info.suggestedStatus)
    }

    @Test
    fun matchJobsRequiresOrgOrCircularEvidenceNotTitleAlone() {
        val target = JobPostEntity(
            postPrimaryId = "101",
            circularId = "31.00.0000.046.2026",
            orgName = "Ministry Of Land",
            shortName = "MINLANDIR",
            postTitle = "Surveyor",
            rawVacancyText = "302",
            parsedVacancy = 302,
            firstSeenAt = 100L
        )
        val unrelated = target.copy(
            postPrimaryId = "202",
            circularId = "99.99.9999.000.2026",
            orgName = "Department of Fisheries",
            shortName = "DOF"
        )

        val titleOnlyText = "Post Name: Surveyor\nRoll No: 123456"
        val titleOnlyMatches = DocumentIntelligence.matchJobs(
            DocumentIntelligence.analyze(titleOnlyText),
            titleOnlyText,
            listOf(target, unrelated)
        )
        assertTrue("Should not guess match from generic post title alone", titleOnlyMatches.isEmpty())

        val orgText = "MINLANDIR Circular 31.00.0000.046.2026\nPost Name: Surveyor"
        val matches = DocumentIntelligence.matchJobs(
            DocumentIntelligence.analyze(orgText),
            orgText,
            listOf(target, unrelated)
        )
        assertEquals(1, matches.size)
        assertEquals("101", matches.first().post.postPrimaryId)
    }

    @Test
    fun digitalPdfTextExtractorHandlesFlateDecodeStreamSafely() {
        val streamContent = "BT (ADMIT CARD) Tj (User ID: ABC1234) Tj (Roll No: 998877) Tj ET".toByteArray(Charsets.ISO_8859_1)
        val deflater = Deflater()
        deflater.setInput(streamContent)
        deflater.finish()
        val compressed = ByteArrayOutputStream().use { bos ->
            val buf = ByteArray(256)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                bos.write(buf, 0, n)
            }
            bos.toByteArray()
        }
        deflater.end()

        val fakePdf = ByteArrayOutputStream().apply {
            write("%PDF-1.4\n1 0 obj << /Filter /FlateDecode >> stream\n".toByteArray(Charsets.ISO_8859_1))
            write(compressed)
            write("\nendstream\nendobj\n%%EOF".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()

        val extracted = PdfTextExtractor.extractDigitalPdfText(fakePdf)
        assertTrue(extracted.contains("ADMIT CARD"))
        assertTrue(extracted.contains("ABC1234"))
        assertTrue(extracted.contains("998877"))
    }

    @Test
    fun newestFirstSortPlacesLatestPublishedFirstAndMissingTimestampsLast() {
        val oldPost = JobPostEntity(
            postPrimaryId = "1", orgName = "A", postTitle = "Old",
            rawVacancyText = "10", parsedVacancy = 10, publishedAt = 1_000L, firstSeenAt = 10L
        )
        val newPost = oldPost.copy(postPrimaryId = "2", postTitle = "New", publishedAt = 5_000L, firstSeenAt = 10L)
        val nullPub = oldPost.copy(postPrimaryId = "3", postTitle = "MissingPub", publishedAt = null, firstSeenAt = 9_999L)

        val sorted = listOf(nullPub, oldPost, newPost).sortedWith(FeedViewModel.NEWEST_FIRST_COMPARATOR)
        assertEquals(listOf("2", "1", "3"), sorted.map { it.postPrimaryId })
    }

    @Test
    fun manualCheckIdentifiesMissingVacancyOrMissingDeadline() {
        val criteria = FilterCriteria(minVacancyThreshold = 10)
        val complete = FilterablePost("Officer", null, "BIWTA", parsedVacancy = 20, deadlineAt = 999_999L)
        val missingVacancy = FilterablePost("Officer", null, "BIWTA", parsedVacancy = null, deadlineAt = 999_999L)
        val missingDeadline = FilterablePost("Officer", null, "BIWTA", parsedVacancy = 20, deadlineAt = null)

        assertFalse(JobFilterEngine.isManualCheck(complete, criteria))
        assertTrue(JobFilterEngine.isManualCheck(missingVacancy, criteria))
        assertTrue(JobFilterEngine.isManualCheck(missingDeadline, criteria))
    }

    @Test
    fun organizationAndJobFolderHierarchySanitizesSafely() {
        assertEquals("MINLANDIR", DriveFilenameSequencer.buildOrganizationFolderName("  MINLANDIR  "))
        assertEquals(
            "2026-12_Assistant_Engineer_15848",
            DriveFilenameSequencer.buildJobPostSubfolderName(
                publishedAtEpochMillis = 1797120000000L,
                postTitle = "Assistant Engineer",
                postPrimaryId = "15848"
            )
        )
        assertEquals(ApplicationStatus.APPLIED, ApplicationStatus.FEE_PENDING.normalizedForUi())
        assertFalse(ApplicationStatus.DETAIL_STAGES.contains(ApplicationStatus.FEE_PENDING))
        assertFalse(ApplicationStatus.TRACKABLE_STAGES.contains(ApplicationStatus.FEE_PENDING))
    }
}
