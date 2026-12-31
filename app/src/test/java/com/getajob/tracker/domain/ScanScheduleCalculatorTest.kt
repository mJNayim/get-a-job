package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class ScanScheduleCalculatorTest {

    private val dhakaZone = ZoneId.of("Asia/Dhaka")
    private val nyZone = ZoneId.of("America/New_York")

    @Test
    fun schedulesSameDayWhenBefore11Am() {
        val now = ZonedDateTime.of(2026, 12, 23, 8, 30, 0, 0, dhakaZone).toInstant().toEpochMilli()
        val expected = ZonedDateTime.of(2026, 12, 23, 11, 0, 0, 0, dhakaZone).toInstant().toEpochMilli()
        assertEquals(expected, ScanScheduleCalculator.nextTriggerEpochMillis(now, 11, 0, dhakaZone))
    }

    @Test
    fun schedulesNextDayWhenAtOrAfter11Am() {
        val atEleven = ZonedDateTime.of(2026, 12, 23, 11, 0, 0, 0, dhakaZone).toInstant().toEpochMilli()
        val afterEleven = ZonedDateTime.of(2026, 12, 23, 11, 0, 1, 0, dhakaZone).toInstant().toEpochMilli()
        val expectedTomorrow = ZonedDateTime.of(2026, 12, 24, 11, 0, 0, 0, dhakaZone).toInstant().toEpochMilli()

        assertEquals(expectedTomorrow, ScanScheduleCalculator.nextTriggerEpochMillis(atEleven, 11, 0, dhakaZone))
        assertEquals(expectedTomorrow, ScanScheduleCalculator.nextTriggerEpochMillis(afterEleven, 11, 0, dhakaZone))
    }

    @Test
    fun handlesMidnightAndYearRollover() {
        val lateNight = ZonedDateTime.of(2026, 12, 31, 23, 55, 0, 0, dhakaZone).toInstant().toEpochMilli()
        val expected = ZonedDateTime.of(2027, 1, 1, 11, 0, 0, 0, dhakaZone).toInstant().toEpochMilli()
        assertEquals(expected, ScanScheduleCalculator.nextTriggerEpochMillis(lateNight, 11, 0, dhakaZone))
    }

    @Test
    fun handlesTimezoneDifferencesAccurately() {
        // 04:30 UTC is 10:30 AM in Asia/Dhaka (UTC+6) -> same-day 11:00 AM Dhaka (05:00 UTC)
        val nowUtc = Instant.parse("2026-12-23T04:30:00Z").toEpochMilli()
        val triggerDhaka = ScanScheduleCalculator.nextTriggerEpochMillis(nowUtc, 11, 0, dhakaZone)
        assertEquals(Instant.parse("2026-12-23T05:00:00Z").toEpochMilli(), triggerDhaka)

        // Same instant in UTC is 04:30 -> 11:00 UTC
        val triggerUtc = ScanScheduleCalculator.nextTriggerEpochMillis(nowUtc, 11, 0, ZoneId.of("UTC"))
        assertEquals(Instant.parse("2026-12-23T11:00:00Z").toEpochMilli(), triggerUtc)
    }

    @Test
    fun handlesDstSpringForwardAndFallBack() {
        // Spring forward in America/New_York on 2026-03-08 (clocks jump 02:00 -> 03:00, EST -> EDT)
        val beforeSpring = ZonedDateTime.of(2026, 3, 7, 12, 0, 0, 0, nyZone).toInstant().toEpochMilli()
        val springTrigger = ScanScheduleCalculator.nextTriggerEpochMillis(beforeSpring, 11, 0, nyZone)
        val springZoned = Instant.ofEpochMilli(springTrigger).atZone(nyZone)
        assertEquals(2026, springZoned.year)
        assertEquals(3, springZoned.monthValue)
        assertEquals(8, springZoned.dayOfMonth)
        assertEquals(11, springZoned.hour)
        assertEquals(0, springZoned.minute)

        // Fall back in America/New_York on 2026-11-01 (EDT -> EST)
        val beforeFall = ZonedDateTime.of(2026, 10, 31, 15, 0, 0, 0, nyZone).toInstant().toEpochMilli()
        val fallTrigger = ScanScheduleCalculator.nextTriggerEpochMillis(beforeFall, 11, 0, nyZone)
        val fallZoned = Instant.ofEpochMilli(fallTrigger).atZone(nyZone)
        assertEquals(11, fallZoned.monthValue)
        assertEquals(1, fallZoned.dayOfMonth)
        assertEquals(11, fallZoned.hour)
        assertEquals(0, fallZoned.minute)
    }
}
