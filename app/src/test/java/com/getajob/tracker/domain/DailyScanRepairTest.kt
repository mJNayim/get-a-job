package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class DailyScanRepairTest {

    private val dhaka = DailyDigestCalculator.DHAKA_ZONE

    @Test
    fun nextTrigger_anchorsTo11AmAsiaDhaka() {
        // Before 11:00 AM Dhaka -> same day 11:00 AM
        val before = ZonedDateTime.of(2026, 12, 28, 9, 30, 0, 0, dhaka).toInstant().toEpochMilli()
        val nextSame = ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(
            nowEpochMillis = before,
            slots = listOf(ScanTimeSlot(11, 0)),
            zoneId = dhaka
        )
        val zSame = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nextSame), dhaka)
        assertEquals(28, zSame.dayOfMonth)
        assertEquals(11, zSame.hour)
        assertEquals(0, zSame.minute)

        // After 11:00 AM Dhaka -> next day 11:00 AM
        val after = ZonedDateTime.of(2026, 12, 28, 11, 5, 0, 0, dhaka).toInstant().toEpochMilli()
        val nextDay = ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(
            nowEpochMillis = after,
            slots = listOf(ScanTimeSlot(11, 0)),
            zoneId = dhaka
        )
        val zNext = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nextDay), dhaka)
        assertEquals(29, zNext.dayOfMonth)
        assertEquals(11, zNext.hour)
        assertEquals(0, zNext.minute)
    }

    @Test
    fun digestAccounting_resetsAtDhakaMidnight_deduplicatesAndSuppressesDuplicateNotifications() {
        val day1 = ZonedDateTime.of(2026, 12, 28, 11, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        val d1 = DailyDigestCalculator.applyScanSuccess(
            previous = null,
            nowEpochMillis = day1,
            newlyDiscoveredQualifyingIds = listOf("101", "102"),
            isBaselineScan = false
        )
        assertTrue(d1.shouldNotify)
        assertEquals(2, d1.newCountToday)
        assertEquals("2026-12-28", d1.nextState.dateKey)

        // Re-running with zero new posts on same day MUST NOT re-notify
        val d1Repeat = DailyDigestCalculator.applyScanSuccess(
            previous = d1.nextState,
            nowEpochMillis = day1 + 60_000L,
            newlyDiscoveredQualifyingIds = emptyList(),
            isBaselineScan = false
        )
        assertFalse(d1Repeat.shouldNotify)
        assertEquals(2, d1Repeat.newCountToday)

        // Failure MUST preserve existing day's state and mark failure status (never zero-result success)
        val failed = DailyDigestCalculator.applyScanFailure(d1.nextState, day1 + 120_000L, "NETWORK_ERROR")
        assertEquals("NETWORK_ERROR", failed.lastScanStatus)
        assertEquals(setOf("101", "102"), failed.newPostIds)

        // Past Dhaka midnight -> new calendar day resets count cleanly
        val day2 = ZonedDateTime.of(2026, 12, 29, 0, 5, 0, 0, dhaka).toInstant().toEpochMilli()
        val d2Zero = DailyDigestCalculator.applyScanSuccess(
            previous = d1.nextState,
            nowEpochMillis = day2,
            newlyDiscoveredQualifyingIds = emptyList(),
            isBaselineScan = false
        )
        assertEquals("2026-12-29", d2Zero.nextState.dateKey)
        assertEquals(0, d2Zero.newCountToday)
        assertFalse(d2Zero.shouldNotify)
    }

    @Test
    fun qualifyingNewPosts_excludesNonQualifyingFromDigestHashAndNotification() {
        val t = ZonedDateTime.of(2026, 12, 28, 11, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        // Baseline: zero qualifying new posts discovered
        val eval = ScanEvaluator.evaluate(
            fetched = listOf(
                IncomingJobPost(
                    postPrimaryId = "900",
                    circularId = null,
                    orgName = "Demo Org",
                    shortName = "DEMO",
                    postTitle = "Small Post",
                    postTitleBn = null,
                    rawVacancyText = "2",
                    parsedVacancy = 2,
                    applicationUrl = "https://demo.teletalk.com.bd/",
                    circularPdfUrl = null,
                    publishedAt = t,
                    deadlineAt = t + 86_400_000L * 10
                )
            ),
            existingById = mapOf(
                "1" to ExistingJobSnapshot("1", t + 86_400_000L * 10, ApplicationStatus.DISCOVERED, false)
            ),
            criteria = FilterCriteria(minVacancyThreshold = 10)
        )
        assertEquals(1, eval.newPosts.size)
        assertTrue(eval.qualifyingNewPosts.isEmpty())

        val decision = DailyDigestCalculator.applyScanSuccess(
            previous = null,
            nowEpochMillis = t,
            newlyDiscoveredQualifyingIds = eval.qualifyingNewPosts.map { it.postPrimaryId },
            isBaselineScan = false
        )
        assertEquals(0, decision.newCountToday)
        assertFalse(decision.shouldNotify)
    }
}
