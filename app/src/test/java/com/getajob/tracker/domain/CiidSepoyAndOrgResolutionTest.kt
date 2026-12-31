package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive 100% synthetic regression suite covering:
 * - CIID / Sepoy abbreviation + full-name + post-wrapper exact matching
 * - General initial-based abbreviation resolution & canonical alias handling
 * - Post-title normalization (`Sepoy`, `Sepoy post`, `Post of Sepoy`) without stripping meaningful words
 * - Future-proof Teletalk SMS parser wording/label variants & mobile-number rejection
 * - Distinct local vs Alljobs messaging & CCFFD/DCCHANDPUR non-regression
 */
class CiidSepoyAndOrgResolutionTest {

    private fun job(
        id: String,
        orgName: String,
        shortName: String?,
        postTitle: String,
        appUrl: String? = null
    ) = JobPostEntity(
        postPrimaryId = id,
        orgName = orgName,
        shortName = shortName,
        postTitle = postTitle,
        rawVacancyText = "20",
        parsedVacancy = 20,
        applicationUrl = appUrl,
        publishedAt = 1_797_811_200_000L,
        deadlineAt = 1_800_000_000_000L,
        firstSeenAt = 1_797_820_000_000L
    )

    private val ciidFullWithPrefix = job(
        id = "15601",
        orgName = "CIID Customs Intelligence & Investigation Directorate",
        shortName = "CIID",
        postTitle = "Sepoy",
        appUrl = "https://ciid.teletalk.com.bd/"
    )

    private val ciidFullNoShortName = job(
        id = "15602",
        orgName = "Customs Intelligence & Investigation Directorate",
        shortName = null,
        postTitle = "Sepoy"
    )

    private val ciidOtherPost = job(
        id = "15603",
        orgName = "CIID Customs Intelligence & Investigation Directorate",
        shortName = "CIID",
        postTitle = "Office Assistant cum Computer Typist",
        appUrl = "https://ciid.teletalk.com.bd/"
    )

    private val otherOrgSamePost = job(
        id = "15699",
        orgName = "Bangladesh Coast Guard",
        shortName = "BCG",
        postTitle = "Sepoy",
        appUrl = "https://bcg.teletalk.com.bd/"
    )

    // --- 1. CIID / Sepoy exact match regressions ---

    @Test
    fun ciidSepoy_abbreviatedFullNameAndPostWrappers_allProduceExactMatch() {
        val variants = listOf(
            "Congrats! SYN APPLICANT, payment completed for Sepoy of CIID through . User: SYN_CIID1 and Pass: SynPass#11. For more jobs, visit http://alljobs.teletalk.com.bd",
            "Congrats! SYN APPLICANT, payment completed for Sepoy post of CIID through . User: SYN_CIID2 and Pass: SynPass#22.",
            "Congrats! SYN APPLICANT, payment completed for Post of Sepoy of CIID. User ID: SYN_CIID3, Password: SynPass#33.",
            "Congrats! SYN APPLICANT, payment completed for SEPOY POST of C.I.I.D. via Teletalk. User: SYN_CIID4 and Pass: SynPass#44.",
            "Congrats! SYN APPLICANT, payment completed for Sepoy of Customs Intelligence & Investigation Directorate. User: SYN_CIID5 and Pass: SynPass#55.",
            "Congrats! SYN APPLICANT, payment completed for sepoy   post of customs intelligence and investigation directorate. User: SYN_CIID6 and Pass: SynPass#66.",
            "CIID payment completed. Post: Sepoy. User: SYN_CIID7 and Pass: SynPass#77. Powered by Teletalk."
        )

        val catalogWithShort = listOf(otherOrgSamePost, ciidOtherPost, ciidFullWithPrefix)
        val catalogWithoutShort = listOf(otherOrgSamePost, ciidFullNoShortName)

        for (sms in variants) {
            val parsed = SmsPasswordParser.parse(sms)
            assertNotNull("Failed to parse SMS: $sms", parsed)

            val m1 = SmsPasswordParser.matchApplications(parsed!!, sms, catalogWithShort, emptyMap())
            assertEquals("Expected CIID Sepoy first for: $sms", "15601", m1.first().post.postPrimaryId)
            assertTrue("Expected isExactMatch=true for: $sms (got tier=${m1.first().matchTier}, org=${m1.first().orgConfidencePercent}, post=${m1.first().postConfidencePercent})", m1.first().isExactMatch)
            assertEquals(MatchTier.EXACT_ORG_AND_POST, m1.first().matchTier)
            assertFalse("conflictsWithJob must be false for: $sms", parsed.conflictsWithJob(ciidFullWithPrefix))
            assertTrue("Other post in CIID must conflict for: $sms", parsed.conflictsWithJob(ciidOtherPost))
            assertTrue("Same post in BCG must conflict for: $sms", parsed.conflictsWithJob(otherOrgSamePost))
            assertEquals("15601", SmsAutoMatchPolicy.resolve(parsed, m1).selectedPostId)

            val bcg = m1.first { it.post.postPrimaryId == "15699" }
            assertTrue("BCG Sepoy must be ORG_CONFLICT for: $sms", bcg.hasOrgConflict)
            assertEquals(MatchTier.ORG_CONFLICT, bcg.matchTier)

            // Also works when shortName is NULL and only full official name is stored!
            val m2 = SmsPasswordParser.matchApplications(parsed, sms, catalogWithoutShort, emptyMap())
            assertEquals("15602", m2.first().post.postPrimaryId)
            assertTrue("Expected exact match without shortName for: $sms", m2.first().isExactMatch)
            assertFalse(parsed.conflictsWithJob(ciidFullNoShortName))
        }
    }

    @Test
    fun ciidSepoy_withoutExtractedPostHint_stillMatchesSingleWordSepoyAsExact() {
        val smsNoStructuredPost = "CIID payment done for Sepoy. User: SYN_CIID9 and Pass: SynPass#99. Powered by Teletalk."
        val parsed = SmsPasswordParser.parse(smsNoStructuredPost)!!
        val matches = SmsPasswordParser.matchApplications(
            parsed,
            smsNoStructuredPost,
            listOf(otherOrgSamePost, ciidOtherPost, ciidFullWithPrefix),
            emptyMap()
        )
        assertEquals("15601", matches.first().post.postPrimaryId)
        assertTrue(matches.first().isExactMatch)
        assertEquals(MatchTier.EXACT_ORG_AND_POST, matches.first().matchTier)
    }

    // --- 2. General organization identity resolution ---

    @Test
    fun organizationIdentityResolver_derivesInitialsHandlesAliasesAndBlocksConflicts() {
        // Derived initials work for ANY organization, NOT hardcoded to CIID!
        val brta = OrganizationIdentityResolver.resolve(
            orgHint = "BRTA",
            candidateShortName = null,
            candidateOrgName = "Bangladesh Road Transport Authority"
        )
        assertFalse(brta.isConflict)
        assertTrue("BRTA should resolve with high confidence, got ${brta.confidencePercent}", brta.confidencePercent >= 92)
        assertEquals(OrgMatchSource.ABBREVIATION_INITIALS, brta.source)

        val lged = OrganizationIdentityResolver.resolve(
            orgHint = "L.G.E.D.",
            candidateShortName = null,
            candidateOrgName = "Local Government Engineering Department"
        )
        assertFalse(lged.isConflict)
        assertTrue(lged.confidencePercent >= 92)

        val dphe = OrganizationIdentityResolver.resolve(
            orgHint = "DPHE",
            candidateShortName = null,
            candidateOrgName = "Department of Public Health Engineering"
        )
        assertFalse(dphe.isConflict)
        assertTrue(dphe.confidencePercent >= 92)

        // Renamed / verified alias equivalence (REB <-> BREB)
        val reb = OrganizationIdentityResolver.resolve(
            orgHint = "REB",
            candidateShortName = "BREB",
            candidateOrgName = "Bangladesh Rural Electrification Board"
        )
        assertFalse(reb.isConflict)
        assertEquals(100, reb.confidencePercent)
        assertEquals(OrgMatchSource.CANONICAL_ALIAS, reb.source)

        // Similar but genuinely different organizations MUST conflict (BIWTA vs BIWTC)!
        val biwtaVsBiwtc = OrganizationIdentityResolver.resolve(
            orgHint = "BIWTA",
            candidateShortName = "BIWTC",
            candidateOrgName = "Bangladesh Inland Water Transport Corporation"
        )
        assertTrue(biwtaVsBiwtc.isConflict)
        assertEquals(0, biwtaVsBiwtc.confidencePercent)

        // Substring safety: "acc" must NOT match "Account" / "Access"
        val accVsAccess = OrganizationIdentityResolver.resolve(
            orgHint = "ACC",
            candidateShortName = null,
            candidateOrgName = "Access to Information Authority"
        )
        assertTrue(accVsAccess.isConflict)
        assertEquals(0, accVsAccess.confidencePercent)

        // CCFFD vs DCCHANDPUR remains a strict conflict
        val ccffdVsDcc = OrganizationIdentityResolver.resolve(
            orgHint = "CCFFD",
            candidateShortName = "DCCHANDPUR",
            candidateOrgName = "DC Office Chandpur ( DCCHANDPUR )"
        )
        assertTrue(ccffdVsDcc.isConflict)
        assertEquals(0, ccffdVsDcc.confidencePercent)

        // Initials derivation utility spot checks
        assertTrue("ciid" in OrganizationIdentityResolver.deriveInitialAbbreviations("Customs Intelligence & Investigation Directorate"))
        assertTrue("acc" in OrganizationIdentityResolver.deriveInitialAbbreviations("Anti-Corruption Commission"))
        assertTrue("brta" in OrganizationIdentityResolver.deriveInitialAbbreviations("Bangladesh Road Transport Authority"))
        assertTrue("dshe" in OrganizationIdentityResolver.deriveInitialAbbreviations("Directorate of Secondary and Higher Education"))
    }

    // --- 3. Post-title normalization ---

    @Test
    fun normalizePostTitle_stripsHarmlessWrappersButPreservesDistinguishingWords() {
        assertEquals("sepoy", RecruitmentMatcher.normalizePostTitle("Sepoy"))
        assertEquals("sepoy", RecruitmentMatcher.normalizePostTitle("Sepoy post"))
        assertEquals("sepoy", RecruitmentMatcher.normalizePostTitle("Post of Sepoy"))
        assertEquals("sepoy", RecruitmentMatcher.normalizePostTitle("  POST:   Sepoy. "))
        assertEquals("sepoy", RecruitmentMatcher.normalizePostTitle("the post of Sepoy post"))

        // Distinguishing words MUST remain intact!
        assertFalse(
            RecruitmentMatcher.normalizePostTitle("Assistant Inspector") ==
                RecruitmentMatcher.normalizePostTitle("Inspector")
        )
        assertFalse(
            RecruitmentMatcher.normalizePostTitle("Stenotypist-Cum-Computer Operator") ==
                RecruitmentMatcher.normalizePostTitle("Stenographer-Cum-Computer Operator")
        )
        assertFalse(
            RecruitmentMatcher.normalizePostTitle("Senior Officer") ==
                RecruitmentMatcher.normalizePostTitle("Junior Officer")
        )

        // Same post under different org is NEVER exact
        val parsed = SmsPasswordParser.parse(
            "Congrats! SYN USER, payment completed for Sepoy post of CIID. User: SYN_1 and Pass: SYN_P1."
        )!!
        val wrongOrgMatches = SmsPasswordParser.matchApplications(
            parsed,
            "Sepoy post of CIID",
            listOf(otherOrgSamePost),
            emptyMap()
        )
        assertTrue(wrongOrgMatches.first().hasOrgConflict)
        assertFalse(wrongOrgMatches.first().isExactMatch)
    }

    // --- 4. Resilient Teletalk SMS parser ---

    @Test
    fun smsParser_handlesFutureLabelOrderPaymentNoise_andRejectsMobileNumbersAndMalformed() {
        // Reversed order + User ID / Password + extra payment text + mobile number
        val reversed = """
            16222
            Pass: SynPass#77, User-ID: SYN_REV7.
            Fee paid Tk. 223. TrxID: AB12CD34EF. Helpline: 01712345678.
            Payment successful for the post of Sepoy of CIID via Teletalk.
        """.trimIndent()
        val pRev = SmsPasswordParser.parse(reversed)
        assertNotNull(pRev)
        assertEquals("SYN_REV7", pRev!!.userId)
        assertEquals("SynPass#77", pRev.password)
        assertEquals("Sepoy", pRev.postTitleHint)
        assertEquals("CIID", pRev.orgHint)
        assertFalse(pRev.toString().contains("01712345678"))

        // Structured key-value lines with unrelated alphanumeric codes
        val structured = """
            Ref: TXN987654
            Org: Customs Intelligence & Investigation Directorate
            Position: Sepoy
            User: SYN_KV11
            Password: SynKey#11
            Call 01812345678 for help.
        """.trimIndent()
        val pKv = SmsPasswordParser.parse(structured)
        assertNotNull(pKv)
        assertEquals("SYN_KV11", pKv!!.userId)
        assertEquals("SynKey#11", pKv.password)
        assertEquals("Sepoy", pKv.postTitleHint)
        assertEquals("Customs Intelligence & Investigation Directorate", pKv.orgHint)
        assertFalse(pKv.toString().contains("01812345678"))

        // Mobile number accidentally placed in User/Pass field must be rejected!
        val mobileAsUser = "User ID: 01712345678 and Pass: +8801812345678. Powered by Teletalk."
        assertNull(SmsPasswordParser.parse(mobileAsUser))

        // Prose mentioning "User ID: versus User:" must NOT extract "versus" as a credential!
        val proseText = "Format examples: User ID: versus User: and Password: versus Pass: for Sepoy of CIID on Teletalk."
        assertNull(SmsPasswordParser.parse(proseText))

        // Malformed / missing fields / unrelated alphanumeric noise
        assertNull(SmsPasswordParser.parse("Your OTP is 482910. Order AB99XY12 confirmed."))
        assertNull(SmsPasswordParser.parse("Payment completed via Teletalk. Ref: AB12CD34."))
        assertNull(SmsPasswordParser.parse("   "))
    }
}
