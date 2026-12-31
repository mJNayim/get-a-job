package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZonedDateTime

class PassJAcceptanceTest {

    // --- Part 2: SMS Extraction & Matching ---

    @Test
    fun smsParser_extractsBengaliAndEnglishVariations() {
        val en = SmsPasswordParser.parse(
            "Congrats! Your payment completed for SBC, Post: Typist. User: ABC12345 and Pass: XY9988ZZ."
        )
        assertNotNull(en)
        assertEquals("ABC12345", en!!.userId)
        assertEquals("XY9988ZZ", en.password)

        val bn = SmsPasswordParser.parse(
            "অভিনন্দন! আপনার আবেদন সম্পন্ন হয়েছে। User ID: BN778899, Password: P@SS1234।"
        )
        assertNotNull(bn)
        assertEquals("BN778899", bn!!.userId)
        assertEquals("P@SS1234", bn.password)
    }

    @Test
    fun smsReviewDialog_removesFirstMoreButton_andKeepsAlternativeMatchesMore() {
        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue(docsSrc.contains("alwaysShowDetails = true"))
        assertTrue(docsSrc.contains("RecruitmentMatchSelector"))
        assertTrue(docsSrc.contains("conflictNeedsConfirmation"))

        val selectorSrc = File("src/main/java/com/getajob/tracker/ui/components/RecruitmentMatchSelector.kt").readText()
        assertTrue(selectorSrc.contains("More (\${alternativeOptions.size})"))
    }

    @Test
    fun smsImport_marksMatchedJobApplied_andChecksCredentialConflict() {
        val docsVm = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue(docsVm.contains("hasConflict"))
        assertTrue(docsVm.contains("ApplicationStatus.APPLIED"))
        assertTrue(docsVm.contains("conflictNeedsConfirmation = true"))
    }

    // --- Part 3: User ID and Password UI & Clipboard Security ---

    @Test
    fun credentialsUi_hasSingleEditAndDeleteInHeader_compactCopyIcons_andNoMasking() {
        val detailSrc = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailScreen.kt").readText()
        assertTrue(detailSrc.contains("contentDescription = \"Copy User ID\""))
        assertTrue(detailSrc.contains("contentDescription = \"Copy Password\""))
        assertFalse("Must never mask passwords", detailSrc.contains("PasswordVisualTransformation"))
        val credBodyStart = detailSrc.indexOf("private fun CredentialsSectionBody(")
        val credBodyEnd = detailSrc.indexOf("private fun DocumentsSectionBody(", credBodyStart)
        val credBody = detailSrc.substring(credBodyStart, credBodyEnd)
        assertFalse("Duplicate bottom Edit button must be removed", credBody.contains("R.string.action_edit"))
        assertFalse("Duplicate bottom Delete button must be removed", credBody.contains("R.string.action_delete"))

        val clipSrc = File("src/main/java/com/getajob/tracker/ui/util/ClipboardHelper.kt").readText()
        assertTrue(clipSrc.contains("EXTRA_IS_SENSITIVE"))
        assertTrue(clipSrc.contains("SENSITIVE_CLEAR_DELAY_MS"))
    }

    // --- Part 4: Job Details Document Action Icons ---

    @Test
    fun jobDetailsDocuments_usesConsistentIconOnlyActionsWithAccessibility() {
        val detailSrc = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailScreen.kt").readText()
        assertTrue(detailSrc.contains("contentDescription = \"Open \$stageLabel\""))
        assertTrue(detailSrc.contains("contentDescription = \"Download \$stageLabel\""))
        assertTrue(detailSrc.contains("contentDescription = \"Upload \$stageLabel\""))
        assertTrue(detailSrc.contains("ic_open_browser"))
        assertTrue(detailSrc.contains("ic_download"))
        assertTrue(detailSrc.contains("ic_cloud_upload"))
    }

    // --- Part 5: Applicant Copy + Matching Circular Sync Policy ---

    @Test
    fun circularSyncPolicy_handlesReuse_none_ambiguous_andHonestSummaries() {
        val candidates = listOf(
            ExistingCircularCandidate("p1", "SBC", "CIRC-100", "https://alljobs.teletalk.com.bd/media/c1.pdf", "drv_1", "01_Circular.pdf"),
            ExistingCircularCandidate("p2", "HED", "CIRC-200", "https://alljobs.teletalk.com.bd/media/c2.pdf", "drv_2", "01_Circular.pdf")
        )

        val reuse = CircularSyncPolicy.findMatchingUploadedCircular(
            targetPostPrimaryId = "p9",
            targetOrgFolderName = "SBC",
            targetCircularId = "CIRC-100",
            targetCircularPdfUrl = null,
            candidates = candidates
        )
        assertTrue(reuse is CircularMatchDecision.Reuse)
        assertEquals("drv_1", (reuse as CircularMatchDecision.Reuse).candidate.driveFileId)

        // Different org with same circularId must NOT match!
        val wrongOrg = CircularSyncPolicy.findMatchingUploadedCircular(
            targetPostPrimaryId = "p9",
            targetOrgFolderName = "BEPZA",
            targetCircularId = "CIRC-100",
            targetCircularPdfUrl = null,
            candidates = candidates
        )
        assertTrue(wrongOrg is CircularMatchDecision.NoneFound)

        // Multiple distinct Drive Circulars matching the same post must be Ambiguous!
        val ambiguous = CircularSyncPolicy.findMatchingUploadedCircular(
            targetPostPrimaryId = "p9",
            targetOrgFolderName = "SBC",
            targetCircularId = "CIRC-100",
            targetCircularPdfUrl = null,
            candidates = candidates + ExistingCircularCandidate(
                "p3", "SBC", "CIRC-100", null, "drv_99", "01_Circular_alt.pdf"
            )
        )
        assertTrue(ambiguous is CircularMatchDecision.Ambiguous)

        // Honest summaries never claim both uploaded on partial/failure states!
        assertTrue(
            CircularSyncPolicy.formatUploadSummary(false, CircularSyncOutcome.CIRCULAR_UPLOADED)
                .contains("failed", ignoreCase = true)
        )
        assertTrue(
            CircularSyncPolicy.formatUploadSummary(true, CircularSyncOutcome.CIRCULAR_UPLOAD_FAILED)
                .contains("Circular upload failed", ignoreCase = true)
        )
        assertTrue(
            CircularSyncPolicy.formatUploadSummary(true, CircularSyncOutcome.CIRCULAR_UNAVAILABLE_LOCALLY)
                .contains("not available locally", ignoreCase = true)
        )
        assertTrue(
            CircularSyncPolicy.formatUploadSummary(true, CircularSyncOutcome.CIRCULAR_UPLOADED)
                .contains("both", ignoreCase = true) ||
                CircularSyncPolicy.formatUploadSummary(true, CircularSyncOutcome.CIRCULAR_UPLOADED)
                    .contains("Applicant Copy and matching Circular uploaded", ignoreCase = true)
        )
    }

    // --- Part 6: Bangladesh Midnight Reset & Notification Routing ---

    @Test
    fun dhakaMidnight_computesExactDelayAndResetsDailyDigest() {
        val beforeMidnight = ZonedDateTime.of(2026, 12, 27, 23, 59, 50, 0, DailyDigestCalculator.DHAKA_ZONE)
            .toInstant().toEpochMilli()
        val afterMidnight = ZonedDateTime.of(2026, 12, 28, 0, 0, 10, 0, DailyDigestCalculator.DHAKA_ZONE)
            .toInstant().toEpochMilli()

        assertEquals(10_000L, DailyDigestCalculator.millisUntilNextDhakaMidnight(beforeMidnight))
        assertEquals("2026-12-27", DailyDigestCalculator.dateKey(beforeMidnight))
        assertEquals("2026-12-28", DailyDigestCalculator.dateKey(afterMidnight))

        val day1 = DailyDigestCalculator.applyScanSuccess(
            previous = null,
            nowEpochMillis = beforeMidnight,
            newlyDiscoveredQualifyingIds = listOf("job_1"),
            isBaselineScan = false
        )
        assertEquals(1, day1.newCountToday)
        assertTrue(day1.shouldNotify)

        // Duplicate scan same Dhaka day suppresses duplicate notification!
        val day1Dup = DailyDigestCalculator.applyScanSuccess(
            previous = day1.nextState,
            nowEpochMillis = beforeMidnight + 2_000L,
            newlyDiscoveredQualifyingIds = emptyList(),
            isBaselineScan = false
        )
        assertEquals(1, day1Dup.newCountToday)
        assertFalse(day1Dup.shouldNotify)

        // Next Dhaka calendar day resets count to 0 (or only newly discovered posts)!
        val day2 = DailyDigestCalculator.applyScanSuccess(
            previous = day1.nextState,
            nowEpochMillis = afterMidnight,
            newlyDiscoveredQualifyingIds = listOf("job_2"),
            isBaselineScan = false
        )
        assertEquals(1, day2.newCountToday)
        assertEquals(setOf("job_2"), day2.nextState.newPostIds)
        assertTrue(day2.shouldNotify)

        // Failure never wipes existing day's new posts!
        val afterFail = DailyDigestCalculator.applyScanFailure(day2.nextState, afterMidnight + 5_000L, "NETWORK_ERROR")
        assertEquals(setOf("job_2"), afterFail.newPostIds)
        assertEquals("NETWORK_ERROR", afterFail.lastScanStatus)
    }

    @Test
    fun scheduler_verifiesWorkManagerRegistration_andNotifierRoutesSinglePost() {
        val schedSrc = File("src/main/java/com/getajob/tracker/worker/ScanScheduler.kt").readText()
        assertTrue(schedSrc.contains("isDelayedWorkRegistered()"))
        assertTrue(schedSrc.contains("getWorkInfosForUniqueWork"))

        val notifSrc = File("src/main/java/com/getajob/tracker/worker/ScanNotifier.kt").readText()
        assertTrue(notifSrc.contains("EXTRA_OPEN_POST_ID"))
        assertTrue(notifSrc.contains("launchPostDetailIntent"))
        assertTrue(notifSrc.contains("areNotificationsEnabled()"))
    }

    // --- Part 7: Jobs Reload FAB Icon ---

    @Test
    fun jobsFab_usesClockwiseRefreshVectorResource() {
        val mainSrc = File("src/main/java/com/getajob/tracker/ui/MainScreen.kt").readText()
        assertTrue(mainSrc.contains("painterResource(R.drawable.ic_refresh)"))
        val xml = File("src/main/res/drawable/ic_refresh.xml").readText()
        assertTrue(xml.contains("M19.07,4.93A10,10"))
        assertTrue(xml.contains("M12,12L18.5,5.5"))
        assertTrue(xml.contains("M12,12m-1.8,0"))
    }
}
