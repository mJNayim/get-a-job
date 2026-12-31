package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.ui.components.SmsPasteFailureReason
import com.getajob.tracker.ui.components.SmsPasteRecoveryHelper
import com.getajob.tracker.ui.util.ClipboardReadResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3.6 focused regression suite for Documents, Applicant Copy, Admit Card,
 * and SMS workflows using ONLY synthetic dummy credentials (`TEST_USER_123` / `TEST_PASS_456`).
 */
class Phase36DocumentsAndSmsTest {

    private val catalog = listOf(
        JobPostEntity(
            postPrimaryId = "101",
            orgName = "Local Government Engineering Department (LGED)",
            shortName = "LGED",
            postTitle = "Upper Division Assistant",
            postTitleBn = null,
            rawVacancyText = "12",
            parsedVacancy = 12,
            applicationUrl = "https://lged.teletalk.com.bd/",
            publishedAt = 1_798_000_000_000L,
            deadlineAt = 1_800_000_000_000L,
            firstSeenAt = 1_798_000_000_000L
        ),
        JobPostEntity(
            postPrimaryId = "202",
            orgName = "Office of the Chief Conservator of Forests (CCFFD)",
            shortName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            postTitleBn = null,
            rawVacancyText = "15",
            parsedVacancy = 15,
            applicationUrl = "https://ccffd.teletalk.com.bd/",
            publishedAt = 1_798_000_000_000L,
            deadlineAt = 1_800_000_000_000L,
            firstSeenAt = 1_798_000_000_000L
        ),
        JobPostEntity(
            postPrimaryId = "303",
            orgName = "Local Government Engineering Department (LGED)",
            shortName = "LGED",
            postTitle = "Surveyor",
            postTitleBn = null,
            rawVacancyText = "10",
            parsedVacancy = 10,
            applicationUrl = "https://lged.teletalk.com.bd/",
            publishedAt = 1_798_000_000_000L,
            deadlineAt = 1_800_000_000_000L,
            firstSeenAt = 1_798_000_000_000L
        )
    )

    // --- Part C: Applicant Copy content-only classification & credential extraction ---

    @Test
    fun docCls01_neverClassifiesFromFilenameAlone_evenWithNeutralBodyText() {
        val neutralBody = "This is a neutral document containing twenty-plus characters of plain text."
        val admitNamed = DocumentIntelligence.analyze(neutralBody, fileName = "Admit Card.pdf")
        assertEquals(DocumentStage.OTHER, admitNamed.probableStage)

        val applicantNamed = DocumentIntelligence.analyze(neutralBody, fileName = "Applicant Copy.pdf")
        assertEquals(DocumentStage.OTHER, applicantNamed.probableStage)

        val circularNamed = DocumentIntelligence.analyze(neutralBody, fileName = "Job Circular 2026.pdf")
        assertEquals(DocumentStage.OTHER, circularNamed.probableStage)
    }

    @Test
    fun applicantCopy_extractsCreds_ignoresMobile_andStripsPasswordFromPersistableCopy() {
        val text = """
            Applicant's Copy
            Post Name: Upper Division Assistant
            User ID: TEST_USER_123
            Pass: TEST_PASS_456.
            Mobile: 01300000000
            Date of Submission: 2026-12-20
            Submitted Successfully
        """.trimIndent()
        val info = DocumentIntelligence.analyze(text, fileName = "random_scan.pdf")
        assertEquals(DocumentStage.APPLICANT_COPY, info.probableStage)
        assertEquals("TEST_USER_123", info.userId)
        assertEquals("TEST_PASS_456", info.extractedPassword)
        assertTrue(info.passwordDetected)
        assertNull("Mobile numbers must NEVER be extracted", info.mobile)
        assertFalse("Summary line must NEVER contain password", info.summaryLine().contains("TEST_PASS_456"))
        assertNull("Persistable copy must strip transient password", info.toPersistableCopy().extractedPassword)
    }

    // --- Part D: Exact required SMS fixtures (synthetic credentials only!) ---

    @Test
    fun sms_bengaliLgedExactStructure_parsesAndMatchesExactPostOnly() {
        val sms = "TEST APPLICANT,  এর মাধ্যমে LGED এর Upper Division Assistant  এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: TEST_USER_123 এবং পাসওয়ার্ড: TEST_PASS_456. Powered by Teletalk."
        val (parsed, recovery) = SmsPasteRecoveryHelper.parseOrRecover(sms)
        assertNotNull(parsed)
        assertNull(recovery)
        assertEquals("LGED", parsed!!.orgHint)
        assertEquals("Upper Division Assistant", parsed.postTitleHint)
        assertEquals("TEST_USER_123", parsed.userId)
        assertEquals("TEST_PASS_456", parsed.password)

        val matches = SmsPasswordParser.matchApplications(parsed, sms, catalog, emptyMap())
        assertEquals("101", matches.first().post.postPrimaryId)
        assertFalse(parsed.conflictsWithJob(catalog[0]))
        assertTrue(parsed.conflictsWithJob(catalog[2])) // Surveyor must NOT match!
        assertTrue(parsed.conflictsWithJob(catalog[1])) // CCFFD must NOT match!
    }

    @Test
    fun sms_englishCcffdExactStructureWithThroughDot_parsesAndMatchesExactPostOnly() {
        val sms = "Congrats! TEST APPLICANT, payment completed for Office Assistant cum Computer Typist of CCFFD through . User: TEST_USER_123 and Pass: TEST_PASS_456. For more jobs, visit http://alljobs.teletalk.com.bd"
        val (parsed, recovery) = SmsPasteRecoveryHelper.parseOrRecover(sms)
        assertNotNull(parsed)
        assertNull(recovery)
        assertEquals("CCFFD", parsed!!.orgHint)
        assertEquals("Office Assistant cum Computer Typist", parsed.postTitleHint)
        assertEquals("TEST_USER_123", parsed.userId)
        assertEquals("TEST_PASS_456", parsed.password)

        val matches = SmsPasswordParser.matchApplications(parsed, sms, catalog, emptyMap())
        assertEquals("202", matches.first().post.postPrimaryId)
        assertFalse(parsed.conflictsWithJob(catalog[1]))
        assertTrue(parsed.conflictsWithJob(catalog[0]))
    }

    @Test
    fun smsRecovery_emptyMalformedAccessError_andManualTextNeverOverwrittenByClipboard() {
        val validSms = "Congrats! TEST APPLICANT, payment completed for Upper Division Assistant of LGED through . User: TEST_USER_123 and Pass: TEST_PASS_456."

        // Empty clipboard -> honest error, empty input
        val emptyOut = SmsPasteRecoveryHelper.handlePasteAction("") { ClipboardReadResult.Empty }
        assertNull(emptyOut.parsed)
        assertEquals("", emptyOut.nextInput)
        assertNotNull(emptyOut.errorMessage)

        // Clipboard access failure -> preserves manual text cleanly
        val errOut = SmsPasteRecoveryHelper.handlePasteAction("User: TEST_USER_123") {
            ClipboardReadResult.AccessError("denied")
        }
        assertNull(errOut.parsed)
        assertEquals("User: TEST_USER_123", errOut.nextInput)
        assertNotNull(errOut.errorMessage)

        // Manual valid text is parsed directly WITHOUT reading or overwriting from clipboard!
        var clipboardReadCount = 0
        val manualOut = SmsPasteRecoveryHelper.handlePasteAction(validSms) {
            clipboardReadCount++
            ClipboardReadResult.Success("unrelated text")
        }
        assertEquals(0, clipboardReadCount)
        assertNotNull(manualOut.parsed)
        assertEquals("TEST_USER_123", manualOut.parsed!!.userId)

        // Malformed text classifies cleanly without leaking content
        val (_, rec) = SmsPasteRecoveryHelper.parseOrRecover("Random hello message")
        assertEquals(SmsPasteFailureReason.UNSUPPORTED_FORMAT, rec?.reason)
        assertEquals("", rec?.initialText)
    }

    // --- Part E: Admit Card date extraction & anti-hallucination guarantees ---

    @Test
    fun admitCard_extractsExplicitDateTime_neverInventsTimeWhenMissingOrInvalid() {
        val complete = """
            Admit Card
            Roll No: 778899
            Exam Date: 15-01-2027
            Reporting Time: 9:30 AM
            Exam Time: 10:00 AM
            Exam Venue: Demo Govt College, Dhaka
        """.trimIndent()
        val info = DocumentIntelligence.analyze(complete, fileName = "doc.pdf")
        assertEquals(DocumentStage.ADMIT_CARD, info.probableStage)
        assertEquals("778899", info.rollNumber)
        assertEquals("9:30 AM", info.reportingTimeText)
        assertEquals("10:00 AM", info.examTimeText)
        assertNotNull("Explicit exam date + exam time must produce epoch", info.examDateEpochMillis)

        // Missing exam time (only reporting time present) -> MUST return null (never invent!)
        val noExamTime = """
            Admit Card
            Roll No: 778899
            Exam Date: 15-01-2027
            Reporting Time: 9:30 AM
        """.trimIndent()
        assertNull(DocumentIntelligence.analyze(noExamTime, "doc.pdf").examDateEpochMillis)

        // Invalid date -> MUST return null
        assertNull(DocumentIntelligence.parseDhakaExamDateTime("99-99-2027", "10:00 AM"))
        assertNull(DocumentIntelligence.parseDhakaExamDateTime(null, "10:00 AM"))

        // Duplicate exam alert scheduling uses identical unique work name -> idempotent replacement!
        val w1 = ApplicationAlertCalculator.uniqueWorkName("101", ApplicationAlertType.EXAM_48H)
        val w2 = ApplicationAlertCalculator.uniqueWorkName("101", ApplicationAlertType.EXAM_48H)
        assertEquals(w1, w2)
    }
}
