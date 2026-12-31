package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplicationAlertCalculatorTest {

    private val hour = ApplicationAlertCalculator.HOUR_MILLIS

    @Test
    fun calculatesExact72HourFeeDeadline() {
        val submitted = 1_000_000_000L
        assertEquals(submitted + 72L * hour, ApplicationAlertCalculator.calculateFeeDeadline(submitted))
    }

    @Test
    fun plansAllThreeFeeAlertsWhenFullWindowRemains() {
        val now = 1_000_000_000L
        val deadline = ApplicationAlertCalculator.calculateFeeDeadline(now)
        val alerts = ApplicationAlertCalculator.planFeeAlerts("15864", deadline, now)
        assertEquals(3, alerts.size)
        assertEquals(48L * hour, alerts[0].delayMillis)
        assertEquals(66L * hour, alerts[1].delayMillis)
        assertEquals(71L * hour, alerts[2].delayMillis)
    }

    @Test
    fun skipsPastFeeAlertWindowsForBackdatedSubmissions() {
        val now = 1_000_000_000L
        val submittedEarlier = now - 67L * hour
        val deadline = ApplicationAlertCalculator.calculateFeeDeadline(submittedEarlier)
        val alerts = ApplicationAlertCalculator.planFeeAlerts("15864", deadline, now)
        assertEquals(listOf(ApplicationAlertType.FEE_1H), alerts.map { it.type })
        assertTrue(ApplicationAlertCalculator.planFeeAlerts("15864", now - hour, now).isEmpty())
    }

    @Test
    fun plansSavedDeadline48hAndSkipsIfWithin48h() {
        val now = 1_000_000_000L
        val fiveDaysLater = now + 5L * 24L * hour
        val alerts = ApplicationAlertCalculator.planSavedDeadlineAlerts("15684", fiveDaysLater, now)
        assertEquals(1, alerts.size)
        assertEquals(ApplicationAlertType.SAVED_48H, alerts[0].type)
        assertEquals(3L * 24L * hour, alerts[0].delayMillis)
        assertTrue(ApplicationAlertCalculator.planSavedDeadlineAlerts("15684", now + 24L * hour, now).isEmpty())
    }

    @Test
    fun plansExam48hOnlyAndSkipsWithin48h_noThreeHourReminder() {
        val now = 1_000_000_000L
        val inThreeDays = now + 72L * hour
        val full = ApplicationAlertCalculator.planExamAlerts("15684", inThreeDays, now)
        assertEquals(listOf(ApplicationAlertType.EXAM_48H), full.map { it.type })
        assertEquals(24L * hour, full[0].delayMillis) // 72 - 48 = 24h

        val inTenHours = now + 10L * hour
        assertTrue(ApplicationAlertCalculator.planExamAlerts("15684", inTenHours, now).isEmpty())

        val inFortyEightHours = now + 48L * hour
        assertTrue(ApplicationAlertCalculator.planExamAlerts("15684", inFortyEightHours, now).isEmpty())
    }
}
