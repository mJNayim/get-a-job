package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive regression suite for:
 * - Exact ACC Bengali payment SMS matching (all 8 live Alljobs ACC posts)
 * - Shared `RecruitmentMatcher` consistency across SMS and Document review
 * - Normalization edge cases (sender prefixes, NBSP, slashes, hyphens, punctuation, Bengali/English)
 * - Candidate completeness (> 5 posts, zero premature `.take(5)` truncation)
 * - Transparent confidence & tier separation (wrong post never ties with exact match at 100%)
 * - Jobs `Unseen | Expiring` filter order and `RecruitmentMatchSelector` post-name-only `More` rows
 */
class AccSmsMatchingAndUiTest {

    private fun job(
        id: String,
        shortName: String = "ACC",
        orgName: String = "Anti-Corruption Commission(ACC)",
        postTitle: String,
        postTitleBn: String? = null,
        vacancy: Int = 10,
        appUrl: String = "https://acc.teletalk.com.bd/acc_2026/",
        circularId: String? = null,
        status: ApplicationStatus = ApplicationStatus.DISCOVERED
    ) = JobPostEntity(
        postPrimaryId = id,
        orgName = orgName,
        shortName = shortName,
        postTitle = postTitle,
        postTitleBn = postTitleBn,
        rawVacancyText = "$vacancy",
        parsedVacancy = vacancy,
        applicationUrl = appUrl,
        publishedAt = 1_766_289_600_000L,
        deadlineAt = 1_768_388_400_000L,
        firstSeenAt = 1_766_300_000_000L,
        circularId = circularId,
        status = status
    )

    // Exact live 8-post ACC dataset retrieved from alljobs.teletalk.com.bd on 2026-12-27
    private val liveAccPosts = listOf(
        job("15831", postTitle = "Office Support Staff", postTitleBn = "অফিস সহায়ক", vacancy = 10, status = ApplicationStatus.APPLIED),
        job("15830", postTitle = "Constable", postTitleBn = "কনস্টেবল", vacancy = 30),
        job("15653", postTitle = "Cashier", postTitleBn = "ক্যাশিয়ার", vacancy = 1),
        job("15652", postTitle = "Data Entry/Control Operator", postTitleBn = "ডাটা এন্ট্রি/কন্ট্রোল অপারেটর", vacancy = 120),
        job("15651", postTitle = "Stenotypist-Cum-Computer Operator", postTitleBn = "সাঁটমুদ্রাক্ষরিক-কাম-কম্পিউটার অপারেটর", vacancy = 17),
        job("15650", postTitle = "Stenographer-Cum-Computer Operator", postTitleBn = "সাঁটলিপিকার-কাম-কম্পিউটার অপারেটর", vacancy = 3),
        job("15649", postTitle = "Accountant", postTitleBn = "হিসাবরক্ষক", vacancy = 3),
        job("15648", postTitle = "Assistant Inspector", postTitleBn = "সহকারী পরিদর্শক", vacancy = 15)
    )

    private val exactUserAccSms =
        "JANNATUN NAYIM,  এর মাধ্যমে ACC এর Data Entry/Control Operator  এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: DYXSW7G5 এবং পাসওয়ার্ড: E546967K. Powered by Teletalk."

    @Test
    fun exactAccBengaliSms_extractsAllFields_andRanksDataEntryFirstAsExactMatch() {
        val parsed = SmsPasswordParser.parse(exactUserAccSms)
        assertNotNull(parsed)
        assertEquals("ACC", parsed!!.orgHint)
        assertEquals("Data Entry/Control Operator", parsed.postTitleHint)
        assertEquals("DYXSW7G5", parsed.userId)
        assertEquals("E546967K", parsed.password)

        val matches = SmsPasswordParser.matchApplications(parsed, exactUserAccSms, liveAccPosts, emptyMap())
        assertEquals(8, matches.size)

        val best = matches.first()
        assertEquals("15652", best.post.postPrimaryId)
        assertEquals("Data Entry/Control Operator", best.post.postTitle)
        assertTrue("Expected exact match flag", best.isExactMatch)
        assertEquals(MatchTier.EXACT_ORG_AND_POST, best.matchTier)
        assertEquals(100, best.orgConfidencePercent)
        assertEquals(100, best.postConfidencePercent)
        assertTrue("Exact match score should be >= 96, was ${best.score}", best.score >= 96)

        val oss = matches.first { it.post.postPrimaryId == "15831" }
        assertFalse("Office Support Staff must NOT be marked exact", oss.isExactMatch)
        assertEquals(MatchTier.ORG_ONLY, oss.matchTier)
        assertTrue("Wrong post must score far below exact match", oss.score <= 50)
        assertEquals(best.score, matches.maxOf { it.score })
    }

    @Test
    fun exactAccSms_withSenderHeaderPrefix_andNbsp_stillMatchesDataEntryFirst() {
        val withHeader = "16222\nTeletalk\u00A0SMS\n$exactUserAccSms"
        val parsed = SmsPasswordParser.parse(withHeader)
        assertNotNull(parsed)
        assertEquals("ACC", parsed!!.orgHint)
        assertEquals("Data Entry/Control Operator", parsed.postTitleHint)

        val matches = SmsPasswordParser.matchApplications(parsed, withHeader, liveAccPosts, emptyMap())
        assertEquals("15652", matches.first().post.postPrimaryId)
        assertTrue(matches.first().isExactMatch)
    }

    @Test
    fun exactAccSms_withSlashHyphenAndSpacingVariations_stillMatchesExactPost() {
        val variants = listOf(
            "JANNATUN NAYIM, এর মাধ্যমে ACC এর Data Entry / Control Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: DYXSW7G5 এবং পাসওয়ার্ড: E546967K. Powered by Teletalk.",
            "JANNATUN NAYIM, এর মাধ্যমে ACC এর Data Entry-Control Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: DYXSW7G5 এবং পাসওয়ার্ড: E546967K. Powered by Teletalk.",
            "JANNATUN NAYIM, এর মাধ্যমে ACC এর data  entry control  operator পদের জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: DYXSW7G5 এবং পাসওয়ার্ড: E546967K. Powered by Teletalk."
        )
        variants.forEach { sms ->
            val parsed = SmsPasswordParser.parse(sms)
            assertNotNull("Should parse variant: $sms", parsed)
            val matches = SmsPasswordParser.matchApplications(parsed!!, sms, liveAccPosts, emptyMap())
            assertEquals("Failed for variant: $sms", "15652", matches.first().post.postPrimaryId)
            assertTrue("Expected exact match for variant: $sms", matches.first().isExactMatch)
        }
    }

    @Test
    fun similarPostNamesInSameOrg_stenotypistVsStenographer_doNotCrossMatch() {
        val smsTypist =
            "APPLICANT, এর মাধ্যমে ACC এর Stenotypist-Cum-Computer Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: ABC12345 এবং পাসওয়ার্ড: PASS9988. Powered by Teletalk."
        val smsGrapher =
            "APPLICANT, এর মাধ্যমে ACC এর Stenographer-Cum-Computer Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: XYZ98765 এবং পাসওয়ার্ড: PASS1122. Powered by Teletalk."

        val p1 = SmsPasswordParser.parse(smsTypist)!!
        val m1 = SmsPasswordParser.matchApplications(p1, smsTypist, liveAccPosts, emptyMap())
        assertEquals("15651", m1.first().post.postPrimaryId)
        assertTrue(m1.first().isExactMatch)

        val p2 = SmsPasswordParser.parse(smsGrapher)!!
        val m2 = SmsPasswordParser.matchApplications(p2, smsGrapher, liveAccPosts, emptyMap())
        assertEquals("15650", m2.first().post.postPrimaryId)
        assertTrue(m2.first().isExactMatch)
    }

    @Test
    fun englishSmsFormat_andOrgAlias_rankExactPostFirst() {
        val englishSms =
            "Congrats! APPLICANT, payment completed for Data Entry/Control Operator of Anti-Corruption Commission through Teletalk. User: DYXSW7G5 and Pass: E546967K. For more jobs, visit http://alljobs.teletalk.com.bd"
        val parsed = SmsPasswordParser.parse(englishSms)
        assertNotNull(parsed)
        assertEquals("DYXSW7G5", parsed!!.userId)
        assertEquals("E546967K", parsed.password)
        assertEquals("Data Entry/Control Operator", parsed.postTitleHint)

        val matches = SmsPasswordParser.matchApplications(parsed, englishSms, liveAccPosts, emptyMap())
        assertEquals("15652", matches.first().post.postPrimaryId)
        assertTrue(matches.first().isExactMatch)
    }

    @Test
    fun missingOrAmbiguousPostName_returnsOrgOnlyLowConfidence_neverClaimsExact() {
        val noPostSms =
            "User: DYXSW7G5 Pass: E546967K. ACC payment completed. Powered by Teletalk."
        val parsed = SmsPasswordParser.parse(noPostSms)
        assertNotNull(parsed)
        val matches = SmsPasswordParser.matchApplications(parsed!!, noPostSms, liveAccPosts, emptyMap())
        assertTrue(matches.isNotEmpty())
        assertFalse("Org-only must NEVER claim exact match", matches.first().isExactMatch)
        assertEquals(MatchTier.ORG_ONLY, matches.first().matchTier)
        assertEquals(45, matches.first().score)
    }

    @Test
    fun documentMatching_sharesSameExactRanking_andDoesNotInflateMemoOnlyWrongPost() {
        val memo = "53.07.0000.000.11.001.26"
        val sbcPosts = listOf(
            job("s1", shortName = "SBC", orgName = "Sadharan Bima Corporation(SBC)", postTitle = "M.L.S.S. (Office Support Staff)", appUrl = "https://sbc.teletalk.com.bd/sbc2026/", circularId = memo),
            job("s2", shortName = "SBC", orgName = "Sadharan Bima Corporation(SBC)", postTitle = "Office Assistant Cum-Computer Typist", appUrl = "https://sbc.teletalk.com.bd/sbc2026/", circularId = memo),
            job("s3", shortName = "SBC", orgName = "Sadharan Bima Corporation(SBC)", postTitle = "Driver", appUrl = "https://sbc.teletalk.com.bd/sbc2026/", circularId = null)
        )
        val docText = """
            Applicant's Copy
            Sadharan Bima Corporation (SBC)
            Memo No: $memo
            Post Name: Office Assistant Cum-Computer Typist
            User ID: 7JML382K
        """.trimIndent()
        val info = DocumentIntelligence.analyze(docText, "SBC_7JML382K.pdf")
        val matches = DocumentIntelligence.matchJobs(info, docText, sbcPosts, emptyMap())
        assertEquals(3, matches.size)
        assertEquals("s2", matches[0].post.postPrimaryId)
        assertTrue(matches[0].isExactMatch)
        assertTrue(matches[0].score >= 96)

        val wrongMemoPost = matches.first { it.post.postPrimaryId == "s1" }
        assertFalse(wrongMemoPost.isExactMatch)
        assertEquals(MatchTier.SUPPORTING_IDENTITY, wrongMemoPost.matchTier)
        assertTrue("Memo-only wrong post must NOT inflate to 100% (was ${wrongMemoPost.score})", wrongMemoPost.score <= 70)

        val orgOnlyDriver = matches.first { it.post.postPrimaryId == "s3" }
        assertEquals(MatchTier.ORG_ONLY, orgOnlyDriver.matchTier)
        assertEquals(45, orgOnlyDriver.score)
    }

    @Test
    fun candidateSetLargerThanFive_evaluatesAllBeforeLimit() {
        val many = (1..12).map { i ->
            job("acc_$i", postTitle = "Junior Assistant Grade $i")
        } + job("target", postTitle = "Data Entry/Control Operator")

        val parsed = SmsPasswordParser.parse(exactUserAccSms)!!
        val matches = SmsPasswordParser.matchApplications(parsed, exactUserAccSms, many, emptyMap())
        assertEquals("target", matches.first().post.postPrimaryId)
        assertTrue(matches.first().isExactMatch)
    }

    @Test
    fun exactPostInDocument_matchesSameWhenRunThroughSmsMatcher() {
        val accDoc = """
            Applicant's Copy
            Anti-Corruption Commission (ACC)
            Post Name: Data Entry/Control Operator
            User ID: DYXSW7G5
        """.trimIndent()
        val info = DocumentIntelligence.analyze(accDoc, "ACC_copy.pdf")
        val docMatches = DocumentIntelligence.matchJobs(info, accDoc, liveAccPosts, emptyMap())
        val smsMatches = SmsPasswordParser.matchApplications(
            SmsPasswordParser.parse(exactUserAccSms)!!,
            exactUserAccSms,
            liveAccPosts,
            emptyMap()
        )
        assertEquals(smsMatches.first().post.postPrimaryId, docMatches.first().post.postPrimaryId)
        assertTrue(docMatches.first().isExactMatch)
    }

    @Test
    fun uiContracts_feedFilterOrderIsUnseenThenExpiring_andMoreRowsDoNotRepeatOrg() {
        val feedSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedScreen.kt").readText()
        val unseenIdx = feedSrc.indexOf("R.string.home_filter_unseen")
        val expiringIdx = feedSrc.indexOf("R.string.home_filter_expiring_short")
        assertTrue("Unseen filter missing", unseenIdx > 0)
        assertTrue("Expiring filter missing", expiringIdx > 0)
        assertTrue("Expected Unseen before Expiring in Jobs filter row", unseenIdx < expiringIdx)

        val selectorSrc = File("src/main/java/com/getajob/tracker/ui/components/RecruitmentMatchSelector.kt").readText()
        assertTrue(selectorSrc.contains("sameOrgAlternatives"))
        assertTrue(selectorSrc.contains("AlternativePostRow"))
        assertFalse("Old duplicated altOrg per alternative row must be removed", selectorSrc.contains("val altOrg ="))
        assertTrue(selectorSrc.contains("Exact match"))

        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertFalse(
            "Credential ExtractionResultCard must not duplicate 'Best match' badge",
            docsSrc.contains("badgeLabel = \"Best match\"")
        )
    }
}
