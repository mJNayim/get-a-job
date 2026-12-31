package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.AcademicRecord
import com.getajob.tracker.data.prefs.FormFillKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PassDComprehensiveTest {

    @Test
    fun dailyDigestCountsDeduplicatedNewPostsHandlesMidnightAndFailures() {
        // 2026-12-23 23:30 Asia/Dhaka == 2026-12-23 17:30 UTC
        val beforeMidnight = Instant.parse("2026-12-23T17:30:00Z").toEpochMilli()
        // 2026-12-24 00:15 Asia/Dhaka == 2026-12-23 18:15 UTC
        val afterMidnight = Instant.parse("2026-12-23T18:15:00Z").toEpochMilli()

        assertEquals("2026-12-23", DailyDigestCalculator.dateKey(beforeMidnight))
        assertEquals("2026-12-24", DailyDigestCalculator.dateKey(afterMidnight))

        // Baseline scan never spams notification
        val baseline = DailyDigestCalculator.applyScanSuccess(
            previous = null,
            nowEpochMillis = beforeMidnight,
            newlyDiscoveredQualifyingIds = listOf("a", "b"),
            isBaselineScan = true
        )
        assertFalse(baseline.shouldNotify)
        assertEquals(0, baseline.newCountToday)

        // First delta scan with 2 new posts notifies once
        val firstDelta = DailyDigestCalculator.applyScanSuccess(
            previous = baseline.nextState,
            nowEpochMillis = beforeMidnight,
            newlyDiscoveredQualifyingIds = listOf("101", "102"),
            isBaselineScan = false
        )
        assertTrue(firstDelta.shouldNotify)
        assertEquals(2, firstDelta.newCountToday)

        // Repeated scan with zero new posts suppresses duplicate notification
        val duplicateScan = DailyDigestCalculator.applyScanSuccess(
            previous = firstDelta.nextState,
            nowEpochMillis = beforeMidnight + 60_000L,
            newlyDiscoveredQualifyingIds = emptyList(),
            isBaselineScan = false
        )
        assertFalse(duplicateScan.shouldNotify)
        assertEquals(2, duplicateScan.newCountToday)

        // Failed scan preserves previous count & records failure status distinctly
        val failed = DailyDigestCalculator.applyScanFailure(
            previous = duplicateScan.nextState,
            nowEpochMillis = beforeMidnight + 120_000L,
            errorStatus = "NETWORK_ERROR"
        )
        assertEquals("NETWORK_ERROR", failed.lastScanStatus)
        assertEquals(2, failed.newPostIds.size)

        // After Dhaka midnight, daily counter naturally resets to 0 for the new date
        val nextDayScan = DailyDigestCalculator.applyScanSuccess(
            previous = failed,
            nowEpochMillis = afterMidnight,
            newlyDiscoveredQualifyingIds = listOf("201"),
            isBaselineScan = false
        )
        assertEquals("2026-12-24", nextDayScan.nextState.dateKey)
        assertTrue(nextDayScan.shouldNotify)
        assertEquals(1, nextDayScan.newCountToday)
    }

    @Test
    fun admitCardDistinguishesReportingTimeFromExamTimeInDhakaAndRejectsAmbiguousDate() {
        val text = """
            ADMIT CARD
            BIWTA
            Post Name: Assistant Engineer
            Roll No: ৪০৫৮১২
            Exam Date: 18/01/2027
            Reporting Time: 09:00 AM
            Exam Time: 10:00 AM
            Venue: Dhaka College
            Instructions: Bring black ballpoint pen and original admit card.
        """.trimIndent()

        val info = DocumentIntelligence.analyze(text, "admit.pdf")
        assertEquals(DocumentStage.ADMIT_CARD, info.probableStage)
        assertEquals("405812", info.rollNumber) // Bangla digits normalized!
        assertEquals("09:00 AM", info.reportingTimeText)
        assertEquals("10:00 AM", info.examTimeText)
        assertNotNull(info.examDateEpochMillis)
        val dhakaHour = Instant.ofEpochMilli(info.examDateEpochMillis!!)
            .atZone(DailyDigestCalculator.DHAKA_ZONE).hour
        assertEquals(10, dhakaHour) // Strictly exam start time, NOT 09:00 reporting time!

        // Missing explicit exam time returns null (never guesses a reminder time)
        assertNull(DocumentIntelligence.parseDhakaExamDateTime("18/01/2027", null))
    }

    @Test
    fun applicantCopyExtractsTransientPasswordButStripsItFromPersistableCopy() {
        val text = """
            Applicant's Copy
            User ID: ABC9981
            Password: MySecretValue99
            Memo No: 12.34.5678.001
        """.trimIndent()

        val info = DocumentIntelligence.analyze(text, "applicant_copy.pdf")
        assertEquals(DocumentStage.APPLICANT_COPY, info.probableStage)
        assertEquals("ABC9981", info.userId)
        assertEquals("MySecretValue99", info.extractedPassword)
        assertTrue(info.passwordDetected)
        assertFalse(info.summaryLine().contains("MySecretValue99"))
        assertNull(info.toPersistableCopy().extractedPassword)
    }

    @Test
    fun educationRequirementsAndEligibilityMatcherEvaluateProperly() {
        val req = EducationRequirementExtractor.extract(
            "Educational Qualification: Bachelor's degree in Computer Science with minimum CGPA 3.00 out of 4.00."
        )
        assertNotNull(req)
        assertEquals(QualificationLevel.BACHELOR, req!!.minimumLevel)
        assertTrue(req.requiredSubjects.contains("computer science"))
        assertEquals(3.0, req.minResultNumeric!!, 0.001)
        assertEquals(4.0, req.resultScale!!, 0.001)

        val eligibleUser = listOf(
            EducationQualification(
                level = QualificationLevel.BACHELOR,
                degreeName = "B.Sc Honours",
                subject = "Computer Science and Engineering",
                resultType = ResultType.CGPA,
                resultValue = "3.45",
                scale = "4.00"
            )
        )
        assertEquals(EligibilityStatus.LIKELY_ELIGIBLE, EligibilityMatcher.evaluate(eligibleUser, req).status)

        val lowGpaUser = listOf(eligibleUser.first().copy(resultValue = "2.50"))
        assertEquals(EligibilityStatus.DOES_NOT_MATCH, EligibilityMatcher.evaluate(lowGpaUser, req).status)

        val hscOnlyUser = listOf(EducationQualification(level = QualificationLevel.HSC, degreeName = "HSC"))
        assertEquals(EligibilityStatus.DOES_NOT_MATCH, EligibilityMatcher.evaluate(hscOnlyUser, req).status)

        assertEquals(EligibilityStatus.NEEDS_VERIFICATION, EligibilityMatcher.evaluate(emptyList(), req).status)

        val withExperience = req.copy(hasExperienceOrAgeCondition = true)
        assertEquals(EligibilityStatus.NEEDS_VERIFICATION, EligibilityMatcher.evaluate(eligibleUser, withExperience).status)
    }

    @Test
    fun legacyFormFillKitConvertsNonDestructivelyToDynamicQualifications() {
        val legacy = FormFillKit(
            ssc = AcademicRecord(boardOrUniversity = "Cumilla", gpaOrCgpa = "5.00", passingYear = "2018", groupOrSubject = "Science"),
            honours = AcademicRecord(boardOrUniversity = "DU", gpaOrCgpa = "3.60", passingYear = "2024", groupOrSubject = "CSE")
        )
        val resolved = legacy.resolvedQualifications()
        assertEquals(2, resolved.size)
        assertEquals(QualificationLevel.SSC, resolved[0].level)
        assertEquals(QualificationLevel.BACHELOR, resolved[1].level)
    }

    @Test
    fun jobMatcherUsesKnownUserIdAndRollNumberSignals() {
        val target = JobPostEntity(
            postPrimaryId = "555",
            orgName = "Bangladesh Water Development Board",
            shortName = "BWDB",
            postTitle = "Assistant Engineer",
            rawVacancyText = "12",
            parsedVacancy = 12,
            rollNumber = "778899",
            firstSeenAt = 1L
        )
        val info = DocumentIntelligence.analyze("User ID: BWDB4455\nRoll No: 778899", "doc.pdf")
        val matches = DocumentIntelligence.matchJobs(
            info = info,
            fullText = "User ID: BWDB4455 Roll No: 778899",
            candidates = listOf(target),
            knownUserIdsByPost = mapOf("555" to "BWDB4455")
        )
        assertEquals(1, matches.size)
        assertEquals("555", matches.first().post.postPrimaryId)
        assertTrue(matches.first().matchReason.contains("User ID"))
        assertTrue(matches.first().matchReason.contains("Roll No."))
    }
}
