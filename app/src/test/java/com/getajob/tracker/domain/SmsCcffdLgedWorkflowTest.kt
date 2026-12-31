package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.ui.components.SmsPasteRecoveryHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Synthetic regression suite mirroring the exact two requested Teletalk SMS formats
 * (English CCFFD + Bengali LGED) WITHOUT storing or logging any real personal credentials.
 */
class SmsCcffdLgedWorkflowTest {

    private fun post(id: String, org: String, short: String, title: String) = JobPostEntity(
        postPrimaryId = id,
        orgName = org,
        shortName = short,
        postTitle = title,
        postTitleBn = null,
        rawVacancyText = "10",
        parsedVacancy = 10,
        applicationUrl = "https://${short.lowercase()}.teletalk.com.bd/",
        publishedAt = 1_798_000_000_000L,
        deadlineAt = 1_800_000_000_000L,
        firstSeenAt = 1_798_000_000_000L
    )

    private val catalog = listOf(
        post("1001", "Chief Controller of Factories & Field Duties", "CCFFD", "Office Assistant cum Computer Typist"),
        post("1002", "Chief Controller of Factories & Field Duties", "CCFFD", "Office Support Staff"),
        post("2001", "Local Government Engineering Department", "LGED", "Upper Division Assistant"),
        post("2002", "Local Government Engineering Department", "LGED", "Surveyor"),
        post("3001", "Anti-Corruption Commission", "ACC", "Office Assistant cum Computer Typist")
    )

    @Test
    fun englishCcffd_withAndWithoutThrough_matchesExactOrgAndPositionOnly() {
        val smsWithThrough = "Congrats! SYNTHETIC USER, payment completed for Office Assistant cum Computer Typist of CCFFD through . User: SYN1001A and Pass: SYNP9001. For more jobs, visit http://alljobs.teletalk.com.bd"
        val (p1, rec1) = SmsPasteRecoveryHelper.parseOrRecover(smsWithThrough)
        assertNotNull(p1)
        assertNull(rec1)
        assertEquals("CCFFD", p1!!.orgHint)
        assertEquals("Office Assistant cum Computer Typist", p1.postTitleHint)
        assertEquals("SYN1001A", p1.userId)
        assertEquals("SYNP9001", p1.password)

        val matches1 = SmsPasswordParser.matchApplications(p1, smsWithThrough, catalog, emptyMap())
        assertTrue(matches1.isNotEmpty())
        assertEquals("1001", matches1.first().post.postPrimaryId)
        assertFalse(p1.conflictsWithJob(catalog[0]))
        assertTrue(p1.conflictsWithJob(catalog[1]))
        assertTrue(p1.conflictsWithJob(catalog[2]))
        assertTrue(p1.conflictsWithJob(catalog[4]))

        // Also handle English SMS omitting the word "through"
        val smsWithoutThrough = "Congrats! SYNTHETIC USER, payment completed for Office Assistant cum Computer Typist of CCFFD. User: SYN1001B and Pass: SYNP9002. Powered by Teletalk."
        val (p2, rec2) = SmsPasteRecoveryHelper.parseOrRecover(smsWithoutThrough)
        assertNotNull(p2)
        assertNull(rec2)
        assertEquals("CCFFD", p2!!.orgHint)
        assertEquals("Office Assistant cum Computer Typist", p2.postTitleHint)
    }

    @Test
    fun bengaliLged_matchesExactOrgAndPositionOnly_andIgnoresMobileNumbers() {
        val sms = "16222\nSYNTHETIC APPLICANT, এর মাধ্যমে LGED এর Upper Division Assistant এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: SYN2001A এবং পাসওয়ার্ড: SYNP8001. Contact 01700000000. Powered by Teletalk."
        val (p, rec) = SmsPasteRecoveryHelper.parseOrRecover(sms)
        assertNotNull(p)
        assertNull(rec)
        assertEquals("LGED", p!!.orgHint)
        assertEquals("Upper Division Assistant", p.postTitleHint)
        assertEquals("SYN2001A", p.userId)
        assertEquals("SYNP8001", p.password)
        assertFalse(p.toString().contains("01700000000"))

        val matches = SmsPasswordParser.matchApplications(p, sms, catalog, emptyMap())
        assertTrue(matches.isNotEmpty())
        assertEquals("2001", matches.first().post.postPrimaryId)
        assertFalse(p.conflictsWithJob(catalog[2]))
        assertTrue(p.conflictsWithJob(catalog[3]))
        assertTrue(p.conflictsWithJob(catalog[0]))
    }
}
