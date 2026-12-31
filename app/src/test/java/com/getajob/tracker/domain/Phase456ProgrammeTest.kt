package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

class Phase456ProgrammeTest {

    private val dhaka = ZoneId.of("Asia/Dhaka")

    @Test
    fun scanScheduleCalculator_parsesEncodesAndResolvesMultiSlotSchedules() {
        val parsed = ScanScheduleCalculator.parseSlots("20:30, 08:00, 20:30, bad, 14:15, 09:00, 22:00")
        assertEquals(
            listOf(
                ScanTimeSlot(8, 0),
                ScanTimeSlot(9, 0),
                ScanTimeSlot(14, 15),
                ScanTimeSlot(20, 30)
            ),
            parsed
        )
        assertEquals("08:00,09:00,14:15,20:30", ScanScheduleCalculator.encodeSlots(parsed))

        val fallback = ScanScheduleCalculator.parseSlots("", fallbackHour = 11, fallbackMinute = 30)
        assertEquals(listOf(ScanTimeSlot(11, 30)), fallback)

        val twice = ScanScheduleCalculator.resolveEffectiveSlots(
            mode = ScanScheduleMode.TWICE_DAILY,
            scanHour = 11,
            scanMinute = 0,
            customSlots = listOf(ScanTimeSlot(11, 0))
        )
        assertEquals(listOf(ScanTimeSlot(11, 0), ScanTimeSlot(20, 0)), twice)
    }

    @Test
    fun scanScheduleCalculator_picksEarliestUpcomingSlotAcrossMidnight() {
        val slots = listOf(ScanTimeSlot(11, 0), ScanTimeSlot(20, 0))

        val morning = ZonedDateTime.of(2026, 12, 27, 9, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        val expected11 = ZonedDateTime.of(2026, 12, 27, 11, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        assertEquals(expected11, ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(morning, slots, dhaka))

        val afternoon = ZonedDateTime.of(2026, 12, 27, 15, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        val expected20 = ZonedDateTime.of(2026, 12, 27, 20, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        assertEquals(expected20, ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(afternoon, slots, dhaka))

        val lateNight = ZonedDateTime.of(2026, 12, 27, 22, 30, 0, 0, dhaka).toInstant().toEpochMilli()
        val expectedNextDay11 = ZonedDateTime.of(2026, 12, 28, 11, 0, 0, 0, dhaka).toInstant().toEpochMilli()
        assertEquals(expectedNextDay11, ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(lateNight, slots, dhaka))
    }

    @Test
    fun documentsUxContracts_copyIconsPresent_noDeleteOnDocsCreds_singleConfirmAction() {
        val docsSrc = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()
        assertTrue(docsSrc.contains("contentDescription = \"Copy User ID\""))
        assertTrue(docsSrc.contains("contentDescription = \"Copy Password\""))
        assertFalse("Credential-level Delete button must NOT appear on Documents credential row", docsSrc.contains("Delete User ID and Password"))
        assertFalse("Separate Save Credentials button must be removed from SmartImportReviewDialog", docsSrc.contains("text = if (info.passwordDetected) \"Save Credentials\""))
        assertTrue("SmartImportReviewDialog must avoid duplicating User ID/Password above Credentials card", docsSrc.contains("showConsolidatedCreds"))
        assertTrue("Doc type selector must be compact single-row scrollable", docsSrc.contains("horizontalScroll(rememberScrollState())"))
    }

    @Test
    fun scanAndFiltersContracts_multiSlot_notifications_noEducationFilter_andExactAlarmDriftGuard() {
        val settingsSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        assertTrue(settingsSrc.contains("Text(\"Scan Settings\")"))
        assertFalse("Smart Filters section must be removed from Scan Settings", settingsSrc.contains("Text(\"Smart Filters\""))
        assertTrue("Hide closed jobs toggle must remain in Scan Settings", settingsSrc.contains("R.string.settings_hide_expired"))
        assertTrue(settingsSrc.contains("ScanScheduleMode.entries.forEach"))
        assertTrue(settingsSrc.contains("New qualifying posts"))
        assertTrue(settingsSrc.contains("Saved job 48h reminders"))
        assertFalse("Education filter must remain excluded from Scan Settings", settingsSrc.contains("label = { Text(\"Education", ignoreCase = true))
        assertFalse("Education filter must remain excluded from Scan Settings", settingsSrc.contains("Text(\"Education", ignoreCase = true))

        val schedulerSrc = File("src/main/java/com/getajob/tracker/worker/ScanScheduler.kt").readText()
        assertTrue(schedulerSrc.contains("nextTriggerFromSlotsEpochMillis("))
        assertTrue(schedulerSrc.contains("settings.usedExactAlarm && !canScheduleExactAlarms()"))

        val scanWorkerSrc = File("src/main/java/com/getajob/tracker/worker/DailyScanWorker.kt").readText()
        assertTrue(scanWorkerSrc.contains("settings?.notifyNewPosts != false"))
        assertTrue(scanWorkerSrc.contains("settings?.notifyDeadlineExtensions != false"))

        val alertWorkerSrc = File("src/main/java/com/getajob/tracker/worker/ApplicationAlertWorker.kt").readText()
        assertTrue(alertWorkerSrc.contains("settings?.notifySavedReminders != false"))
        assertTrue(alertWorkerSrc.contains("settings?.notifyExamReminders != false"))
    }
}
