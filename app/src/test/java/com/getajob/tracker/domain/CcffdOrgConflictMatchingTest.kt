package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Fully synthetic regression suite for the CCFFD vs DCCHANDPUR SMS matching failure.
 * Uses public organization names/acronyms from Alljobs and strictly synthetic applicant/credential data.
 */
class CcffdOrgConflictMatchingTest {

    private val ccffdOrgName = "Office of the Chief Conservator of Forests(CCFFD)"
    private val dcChandpurOrgName = "DC Office Chandpur ( DCCHANDPUR )"
    private val forestResearchOrgName = "Bangladesh Forest Research Institute"

    private val ccffdSms =
        "Congrats! TEST APPLICANT, payment completed for Office Assistant cum Computer Typist of CCFFD through . " +
            "User: SYN_CCFFD1 and Pass: SynPass#101. For more jobs, visit http://alljobs.teletalk.com.bd"

    private val ccffdFullNameSms =
        "Congrats! TEST APPLICANT, payment completed for Office Assistant cum Computer Typist of Office of the Chief Conservator of Forests through . " +
            "User: SYN_CCFFD2 and Pass: SynPass#102. For more jobs, visit http://alljobs.teletalk.com.bd"

    private val dcChandpurSms =
        "Congrats! TEST APPLICANT, payment completed for Office Assistant Cum Computer Typist of DCCHANDPUR through . " +
            "User: SYN_DCC1 and Pass: SynPass#201. For more jobs, visit http://alljobs.teletalk.com.bd"

    private val ccffdExact = JobPostEntity(
        postPrimaryId = "15872",
        orgName = ccffdOrgName,
        shortName = "CCFFD",
        postTitle = "Office Assistant cum Computer Typist",
        postTitleBn = "অফিস সহকারী কাম কম্পিউটার মুদ্রাক্ষরিক",
        rawVacancyText = "94",
        parsedVacancy = 94,
        applicationUrl = "https://ccffd.teletalk.com.bd/",
        publishedAt = 1_798_084_800_000L,
        deadlineAt = 1_799_924_400_000L,
        firstSeenAt = 1_798_100_000_000L
    )

    private val ccffdSibling = ccffdExact.copy(
        postPrimaryId = "15873",
        postTitle = "Office Support Staff",
        postTitleBn = "অফিস সহায়ক",
        rawVacancyText = "220",
        parsedVacancy = 220
    )

    private val dcChandpurSamePost = JobPostEntity(
        postPrimaryId = "15702",
        orgName = dcChandpurOrgName,
        shortName = "DCCHANDPUR",
        postTitle = "Office Assistant Cum Computer Typist",
        rawVacancyText = "12",
        parsedVacancy = 12,
        applicationUrl = "https://dcchandpur.teletalk.com.bd/",
        publishedAt = 1_797_480_000_000L,
        deadlineAt = 1_800_010_800_000L,
        firstSeenAt = 1_797_500_000_000L
    )

    private val unrelatedForestInstitute = JobPostEntity(
        postPrimaryId = "15999",
        orgName = forestResearchOrgName,
        shortName = "BFRI",
        postTitle = "Office Assistant cum Computer Typist",
        rawVacancyText = "5",
        parsedVacancy = 5,
        applicationUrl = "https://bfri.teletalk.com.bd/",
        publishedAt = 1_797_480_000_000L,
        deadlineAt = 1_800_010_800_000L,
        firstSeenAt = 1_797_500_000_000L
    )

    @Test
    fun ccffdAcronymAndFullName_bothMatchExactCcffdPost_andBeatDcChandpur() {
        val catalog = listOf(dcChandpurSamePost, ccffdSibling, ccffdExact, unrelatedForestInstitute)

        val pAcronym = SmsPasswordParser.parse(ccffdSms)!!
        assertEquals("CCFFD", pAcronym.orgHint)
        val mAcronym = SmsPasswordParser.matchApplications(pAcronym, ccffdSms, catalog, emptyMap())
        assertEquals("15872", mAcronym.first().post.postPrimaryId)
        assertTrue(mAcronym.first().isExactMatch)
        assertFalse(mAcronym.first().hasOrgConflict)
        assertEquals(MatchTier.EXACT_ORG_AND_POST, mAcronym.first().matchTier)
        assertEquals(100, mAcronym.first().orgConfidencePercent)
        assertEquals(100, mAcronym.first().postConfidencePercent)
        assertEquals("15872", SmsAutoMatchPolicy.resolve(pAcronym, mAcronym).selectedPostId)

        // Same-org CCFFD sibling ranks strictly above conflicting DCCHANDPUR post!
        val sibIdx = mAcronym.indexOfFirst { it.post.postPrimaryId == "15873" }
        val dccIdx = mAcronym.indexOfFirst { it.post.postPrimaryId == "15702" }
        assertTrue("CCFFD sibling must outrank DCCHANDPUR conflict", sibIdx in 0 until dccIdx)

        // DCCHANDPUR is strictly ORG_CONFLICT with score 0!
        val dcc = mAcronym[dccIdx]
        assertTrue(dcc.hasOrgConflict)
        assertFalse(dcc.isExactMatch)
        assertEquals(MatchTier.ORG_CONFLICT, dcc.matchTier)
        assertEquals(0, dcc.orgConfidencePercent)
        assertEquals(0, dcc.score)
        assertTrue(dcc.matchReason.contains("Org mismatch", ignoreCase = true))

        // Full organization name matches the exact same CCFFD record!
        val pFull = SmsPasswordParser.parse(ccffdFullNameSms)!!
        val mFull = SmsPasswordParser.matchApplications(pFull, ccffdFullNameSms, catalog, emptyMap())
        assertEquals("15872", mFull.first().post.postPrimaryId)
        assertTrue(mFull.first().isExactMatch)
        assertEquals("15872", SmsAutoMatchPolicy.resolve(pFull, mFull).selectedPostId)
    }

    @Test
    fun ccffdMissingFromJobs_neverPromotesDcChandpurAsBestMatchOrAutoSelectsIt() {
        val parsed = SmsPasswordParser.parse(ccffdSms)!!
        val catalogWithoutCcffd = listOf(dcChandpurSamePost, unrelatedForestInstitute)
        val matches = SmsPasswordParser.matchApplications(parsed, ccffdSms, catalogWithoutCcffd, emptyMap())

        assertTrue(matches.isNotEmpty())
        assertTrue("Every remaining candidate has an explicit org conflict", matches.all { it.hasOrgConflict })
        assertTrue(matches.all { it.matchTier == MatchTier.ORG_CONFLICT })
        assertTrue(matches.all { it.score == 0 })

        val selection = SmsAutoMatchPolicy.resolve(parsed, matches, emptyList())
        assertNull("Conflicting DCCHANDPUR must NEVER be auto-selected", selection.selectedPostId)
        assertNotNull(selection.missingExactMatchHint)
        assertTrue(selection.missingExactMatchHint!!.contains("different organizations", ignoreCase = true))
        assertTrue(selection.missingExactMatchHint!!.contains("refresh Jobs", ignoreCase = true))
        // Hint must never leak synthetic applicant/credential data.
        assertFalse(selection.missingExactMatchHint!!.contains("TEST APPLICANT"))
        assertFalse(selection.missingExactMatchHint!!.contains("SYN_CCFFD1"))
        assertFalse(selection.missingExactMatchHint!!.contains("SynPass#101"))
    }

    @Test
    fun ccffdHiddenByPendingDeletion_surfacesCleanupHint_andKeepsDcChandpurConflicting() {
        val parsed = SmsPasswordParser.parse(ccffdSms)!!
        val pendingCcffd = PendingDeletionEntity(
            postPrimaryId = "15872",
            orgName = "CCFFD",
            postTitle = "Office Assistant cum Computer Typist",
            driveFolderId = "synth_folder",
            status = PendingDeletionEntity.STATUS_PENDING
        )
        val matches = SmsPasswordParser.matchApplications(parsed, ccffdSms, listOf(dcChandpurSamePost), emptyMap())
        val selection = SmsAutoMatchPolicy.resolve(parsed, matches, listOf(pendingCcffd))

        assertNull(selection.selectedPostId)
        assertTrue(matches.first().hasOrgConflict)
        assertTrue(selection.missingExactMatchHint!!.contains("cleanup", ignoreCase = true))
    }

    @Test
    fun explicitOrgHint_doesNotMatchUnrelatedOrgViaBodyTextWords() {
        // Explicit orgHint="CCFFD" must NOT treat "Forest" in SMS body as a partial org match for BFRI!
        val smsWithForestWord =
            "Congrats! TEST APPLICANT, payment completed for Forest Office Assistant cum Computer Typist of CCFFD through . " +
                "User: SYN_CCFFD3 and Pass: SynPass#103. For more jobs, visit http://alljobs.teletalk.com.bd"
        val parsed = SmsPasswordParser.parse(smsWithForestWord)!!
        val matches = SmsPasswordParser.matchApplications(
            parsed,
            smsWithForestWord,
            listOf(unrelatedForestInstitute),
            emptyMap()
        )
        val bfri = matches.firstOrNull { it.post.postPrimaryId == "15999" }
        assertNotNull(bfri)
        assertEquals(0, bfri!!.orgConfidencePercent)
        assertTrue(bfri.hasOrgConflict)
        assertEquals(MatchTier.ORG_CONFLICT, bfri.matchTier)
    }

    @Test
    fun unknownOrgSms_remainsPostOnlyNotOrgConflict() {
        val noOrgSms = "User: SYN_UNK1 Pass: SynPass#301. Office Assistant cum Computer Typist payment completed. Powered by Teletalk."
        val parsed = SmsPasswordParser.parse(noOrgSms)!!
        assertNull(parsed.orgHint)
        val matches = SmsPasswordParser.matchApplications(parsed, noOrgSms, listOf(dcChandpurSamePost), emptyMap())
        assertTrue(matches.isNotEmpty())
        assertFalse("Missing org hint must NOT be labeled an explicit org conflict", matches.first().hasOrgConflict)
        assertEquals(MatchTier.ORG_ONLY, matches.first().matchTier)
        assertTrue(matches.first().matchReason.contains("Post only", ignoreCase = true))
    }

    @Test
    fun refreshRestoresDeletedCcffd_rankingIsDeterministic_andNoStaleCrossParseResult() {
        // Simulate refresh (ScanEvaluator) after 15872 was deleted from job_posts (only 15702 remains).
        val existingSnapshots = mapOf(
            "15702" to ExistingJobSnapshot("15702", dcChandpurSamePost.deadlineAt, ApplicationStatus.DISCOVERED, false)
        )
        val incoming = listOf(
            IncomingJobPost(
                postPrimaryId = "15872",
                circularId = null,
                orgName = ccffdOrgName,
                shortName = "CCFFD",
                postTitle = "Office Assistant cum Computer Typist",
                postTitleBn = "অফিস সহকারী কাম কম্পিউটার মুদ্রাক্ষরিক",
                rawVacancyText = "94",
                parsedVacancy = 94,
                applicationUrl = "https://ccffd.teletalk.com.bd/",
                circularPdfUrl = null,
                publishedAt = ccffdExact.publishedAt,
                deadlineAt = ccffdExact.deadlineAt
            ),
            IncomingJobPost(
                postPrimaryId = "15702",
                circularId = null,
                orgName = dcChandpurOrgName,
                shortName = "DCCHANDPUR",
                postTitle = "Office Assistant Cum Computer Typist",
                postTitleBn = null,
                rawVacancyText = "12",
                parsedVacancy = 12,
                applicationUrl = "https://dcchandpur.teletalk.com.bd/",
                circularPdfUrl = null,
                publishedAt = dcChandpurSamePost.publishedAt,
                deadlineAt = dcChandpurSamePost.deadlineAt
            )
        )
        val eval = ScanEvaluator.evaluate(incoming, existingSnapshots, FilterCriteria())
        assertEquals(listOf("15872"), eval.newPosts.map { it.postPrimaryId })

        // Repeated identical inputs produce identical ranking order and scores.
        val restoredCatalog = listOf(dcChandpurSamePost, ccffdSibling, ccffdExact)
        val pCcffd = SmsPasswordParser.parse(ccffdSms)!!
        val run1 = SmsPasswordParser.matchApplications(pCcffd, ccffdSms, restoredCatalog, emptyMap())
        val run2 = SmsPasswordParser.matchApplications(pCcffd, ccffdSms, restoredCatalog, emptyMap())
        assertEquals(run1.map { it.post.postPrimaryId to it.score }, run2.map { it.post.postPrimaryId to it.score })
        assertEquals("15872", run1.first().post.postPrimaryId)
        assertTrue(run1.first().isExactMatch)

        // Parsing DCCHANDPUR SMS immediately afterward produces DCCHANDPUR exact match (no stale CCFFD state).
        val pDcc = SmsPasswordParser.parse(dcChandpurSms)!!
        val mDcc = SmsPasswordParser.matchApplications(pDcc, dcChandpurSms, restoredCatalog, emptyMap())
        assertEquals("15702", mDcc.first().post.postPrimaryId)
        assertTrue(mDcc.first().isExactMatch)
        assertTrue(mDcc.first { it.post.postPrimaryId == "15872" }.hasOrgConflict)
    }

    @Test
    fun uiContracts_selectorNeverPromotesOrgConflictToBestMatchCard() {
        val selectorSrc = File("src/main/java/com/getajob/tracker/ui/components/RecruitmentMatchSelector.kt").readText()
        assertTrue(selectorSrc.contains("options.firstOrNull { !it.hasOrgConflict }"))
        assertTrue(selectorSrc.contains("Different organizations ("))
        assertTrue(selectorSrc.contains("Org mismatch"))
        val docsVmSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        assertTrue(docsVmSrc.contains("!it.hasOrgConflict &&"))
    }
}
