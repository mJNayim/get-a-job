package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveException
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PassFAcceptanceTest {

    // --- Phase 2: New Today (Asia/Dhaka, deduplicated, midnight transition) ---

    @Test
    fun `new today matches dhaka publication date or delta digest without duplicates`() {
        // 2026-12-23 15:00 +06:00 == 2026-12-23T09:00:00Z
        val now = Instant.parse("2026-12-23T09:00:00Z").toEpochMilli()
        val futureDeadline = Instant.parse("2027-01-20T11:00:00Z").toEpochMilli()
        val pastDeadline = Instant.parse("2026-12-20T11:00:00Z").toEpochMilli()

        val posts = listOf(
            NewTodayCandidate("pub_today", Instant.parse("2026-12-23T04:00:00Z").toEpochMilli(), futureDeadline, ApplicationStatus.DISCOVERED, false),
            NewTodayCandidate("delta_today", Instant.parse("2026-12-21T04:00:00Z").toEpochMilli(), futureDeadline, ApplicationStatus.DISCOVERED, false),
            NewTodayCandidate("both_once", Instant.parse("2026-12-23T05:00:00Z").toEpochMilli(), futureDeadline, ApplicationStatus.DISCOVERED, false),
            NewTodayCandidate("yesterday", Instant.parse("2026-12-22T04:00:00Z").toEpochMilli(), futureDeadline, ApplicationStatus.DISCOVERED, false),
            NewTodayCandidate("null_pub_not_delta", null, futureDeadline, ApplicationStatus.DISCOVERED, false),
            NewTodayCandidate("dismissed_today", Instant.parse("2026-12-23T04:00:00Z").toEpochMilli(), futureDeadline, ApplicationStatus.DISCOVERED, true),
            NewTodayCandidate("expired_today", Instant.parse("2026-12-23T04:00:00Z").toEpochMilli(), pastDeadline, ApplicationStatus.DISCOVERED, false)
        )

        val ids = NewTodayCalculator.computeNewTodayIds(
            posts = posts,
            discoveredTodayIds = setOf("delta_today", "both_once"),
            nowMillis = now,
            hideExpired = true
        )
        assertEquals(setOf("pub_today", "delta_today", "both_once"), ids)
    }

    @Test
    fun `new today respects asia dhaka midnight boundary`() {
        val beforeMidnightDhaka = Instant.parse("2026-12-23T17:59:59Z").toEpochMilli() // 23:59:59 +06:00 Dec 23
        val afterMidnightDhaka = Instant.parse("2026-12-23T18:00:00Z").toEpochMilli()  // 00:00:00 +06:00 Dec 24

        assertEquals("2026-12-23", NewTodayCalculator.dhakaDateKey(beforeMidnightDhaka))
        assertEquals("2026-12-24", NewTodayCalculator.dhakaDateKey(afterMidnightDhaka))

        val post = listOf(
            NewTodayCandidate("p1", Instant.parse("2026-12-23T04:00:00Z").toEpochMilli(), null, ApplicationStatus.DISCOVERED, false)
        )
        assertEquals(setOf("p1"), NewTodayCalculator.computeNewTodayIds(post, emptySet(), beforeMidnightDhaka))
        assertTrue(NewTodayCalculator.computeNewTodayIds(post, emptySet(), afterMidnightDhaka).isEmpty())
    }

    // --- Phase 5: Applications Saved vs Active ---

    @Test
    fun `applications tab keeps saved separate from active and excludes completed or archived`() {
        val all = ApplicationStatus.entries.toList()
        val saved = PipelineFilterHelper.filterByTab(all, { it }, ApplicationsTab.SAVED)
        val active = PipelineFilterHelper.filterByTab(all, { it }, ApplicationsTab.ACTIVE)

        assertEquals(listOf(ApplicationStatus.SAVED), saved)
        assertEquals(
            listOf(
                ApplicationStatus.FEE_PENDING,
                ApplicationStatus.APPLIED,
                ApplicationStatus.ADMIT_CARD,
                ApplicationStatus.WRITTEN,
                ApplicationStatus.VIVA
            ),
            active
        )
        assertFalse(ApplicationStatus.RESULT in active)
        assertFalse(ApplicationStatus.ARCHIVED in active)
        assertFalse(ApplicationStatus.DISCOVERED in active)
    }

    // --- Phase 8: BEPZA Drive Hierarchy ---

    @Test
    fun `bepza drive hierarchy puts circular directly inside org folder and prevents collisions`() {
        // Pass G simplified hierarchy: NO redundant Applicant Copy / Admit Card / Other subfolders.
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.CIRCULAR))
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.APPLICANT_COPY))
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.ADMIT_CARD))
        assertNull(DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(DocumentStage.OTHER))

        assertEquals("Office Sohayok", DriveFilenameSequencer.buildPostFolderName("Office Sohayok"))
        assertEquals("Office Sohayok (15848)", DriveFilenameSequencer.buildPostFolderName("Office Sohayok", "15848"))

        assertEquals("Circular.pdf", DriveFilenameSequencer.buildOrganizationCircularFileName("pdf"))
        assertEquals(
            "Circular_BEPZA_2026_77.pdf",
            DriveFilenameSequencer.buildOrganizationCircularFileName("pdf", "BEPZA/2026/77", listOf("Circular.pdf"))
        )
        assertEquals(
            "Circular_2.pdf",
            DriveFilenameSequencer.buildOrganizationCircularFileName(
                "pdf",
                "BEPZA/2026/77",
                listOf("Circular.pdf", "Circular_BEPZA_2026_77.pdf")
            )
        )
    }

    // --- Phase 6: Drive Delete API ---

    @Test
    fun `drive delete handles 204 404 and 401 properly`() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("/drive/v3").toString()
            val client = GoogleDriveApiClient(apiBaseUrl = base, uploadBaseUrl = base)

            server.enqueue(MockResponse.Builder().code(204).build())
            assertTrue(client.deleteFile("tok", "file_1"))

            server.enqueue(MockResponse.Builder().code(404).build())
            assertTrue(client.deleteFile("tok", "file_missing"))

            server.enqueue(MockResponse.Builder().code(401).build())
            var threwAuth = false
            try {
                client.deleteFile("tok", "file_expired")
            } catch (_: GoogleDriveException.AuthExpired) {
                threwAuth = true
            }
            assertTrue(threwAuth)
        } finally {
            server.close()
        }
    }

    // --- Phase 10: SMS 16222 Parser & Strict Matcher ---

    @Test
    fun `sms parser extracts dummy 16222 credentials and ignores spam`() {
        assertNull(SmsPasswordParser.parse("Get 50% off pizza today! Call 01700000000"))

        val smsText = "From 16222: Congratulations! Your application for BEPZA submitted. User ID: DEMO9988, Password: DummyPass42. Portal: https://bepza.teletalk.com.bd"
        val parsed = SmsPasswordParser.parse(smsText)
        assertNotNull(parsed)
        assertTrue(parsed!!.isFrom16222)
        assertEquals("DEMO9988", parsed.userId)
        assertEquals("DummyPass42", parsed.password)
        assertEquals("bepza.teletalk.com.bd", parsed.portalHost)

        val bepzaJob = JobPostEntity(
            postPrimaryId = "101",
            orgName = "BEPZA",
            shortName = "BEPZA",
            postTitle = "Office Sohayok",
            rawVacancyText = "12",
            parsedVacancy = 12,
            applicationUrl = "https://bepza.teletalk.com.bd/",
            firstSeenAt = 1000L,
            status = ApplicationStatus.APPLIED
        )
        val otherJob = JobPostEntity(
            postPrimaryId = "202",
            orgName = "BIWTA",
            shortName = "BIWTA",
            postTitle = "Surveyor",
            rawVacancyText = "10",
            parsedVacancy = 10,
            applicationUrl = "https://biwta.teletalk.com.bd/",
            firstSeenAt = 1000L,
            status = ApplicationStatus.SAVED
        )

        val matches = SmsPasswordParser.matchApplications(
            sms = parsed,
            rawText = smsText,
            candidates = listOf(bepzaJob, otherJob),
            knownUserIdsByPost = mapOf("101" to "DEMO9988")
        )
        assertEquals(1, matches.size)
        assertEquals("101", matches.first().post.postPrimaryId)
        assertTrue(matches.first().matchReason.contains("User ID"))
    }

    // --- Phase 11: Contextual Education Options ---

    @Test
    fun `education options adapt dynamically per level and preserve eligibility checks`() {
        assertEquals("Board", EducationOptions.institutionLabelFor(QualificationLevel.SSC))
        assertEquals("University / Institution", EducationOptions.institutionLabelFor(QualificationLevel.BACHELOR))
        assertTrue(EducationOptions.SSC_BOARDS.contains("Cumilla"))
        assertTrue(EducationOptions.degreeSuggestionsFor(QualificationLevel.SSC).contains("Dakhil"))
        assertEquals("5.00", EducationOptions.defaultScaleFor(QualificationLevel.SSC, ResultType.GPA))
        assertEquals("4.00", EducationOptions.defaultScaleFor(QualificationLevel.BACHELOR, ResultType.CGPA))
        assertTrue(EducationOptions.usesScale(ResultType.CGPA))
        assertFalse(EducationOptions.usesScale(ResultType.DIVISION))
        assertTrue(EducationOptions.usesDivisionOrClass(ResultType.CLASS))
    }
}
