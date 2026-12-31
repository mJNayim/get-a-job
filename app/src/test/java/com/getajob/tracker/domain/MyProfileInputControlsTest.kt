package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class MyProfileInputControlsTest {

    @Test
    fun dateHelpers_roundTripIsoAndFormatReadableDisplay() {
        val iso = "1999-08-21"
        val millis = ProfileInputHelpers.isoToUtcMillis(iso)
        assertNotNull(millis)
        assertEquals(iso, ProfileInputHelpers.utcMillisToIso(millis!!))
        assertEquals("21 Aug 1999", ProfileInputHelpers.formatDisplayDate(iso))
        assertEquals("", ProfileInputHelpers.formatDisplayDate(""))
        assertNull(ProfileInputHelpers.isoToUtcMillis("not-a-date"))
    }

    @Test
    fun dateBoundaries_rejectFutureDobAndOutOfRangeExpiry() {
        val today = LocalDate.of(2026, 12, 28)
        assertNull(ProfileInputHelpers.validateDateOfBirth("1998-05-10", today))
        assertNull(ProfileInputHelpers.validateDateOfBirth("2026-12-28", today))
        assertNotNull(ProfileInputHelpers.validateDateOfBirth("2026-12-29", today))
        assertNotNull(ProfileInputHelpers.validateDateOfBirth("1939-12-31", today))

        val tomorrowMillis = ProfileInputHelpers.isoToUtcMillis("2026-12-29")!!
        val todayMillis = ProfileInputHelpers.isoToUtcMillis("2026-12-28")!!
        assertTrue(ProfileInputHelpers.isSelectablePastOrToday(todayMillis, today))
        assertFalse(ProfileInputHelpers.isSelectablePastOrToday(tomorrowMillis, today))

        assertNull(ProfileInputHelpers.validateExpiryDate("2035-06-15", "Passport expiry"))
        assertNotNull(ProfileInputHelpers.validateExpiryDate("2055-01-01", "Passport expiry"))
        assertTrue(ProfileInputHelpers.isSelectableExpiry(ProfileInputHelpers.isoToUtcMillis("2035-06-15")!!))
        assertFalse(ProfileInputHelpers.isSelectableExpiry(ProfileInputHelpers.isoToUtcMillis("2055-01-01")!!))
    }

    @Test
    fun banglaFilter_permitsBanglaConjunctsSpacesPunctuation_andRejectsLatinAndOtherScripts() {
        val valid = "মোঃ রহিম উদ্দিন, (ক-১)। 'টেস্ট'"
        assertEquals(valid, ProfileInputHelpers.filterBanglaInput(valid))

        // ZWJ / ZWNJ preserved for Bangla conjuncts
        val withJoiner = "র\u200D্য\u200Cাব"
        assertEquals(withJoiner, ProfileInputHelpers.filterBanglaInput(withJoiner))

        // Latin, ASCII digits, Arabic rejected cleanly
        val mixed = ProfileInputHelpers.filterBanglaWithCursor("রহিমabc123 مرحبا উদ্দিন", cursorOffset = 14)
        assertEquals("রহিম  উদ্দিন", mixed.text)
        assertTrue(mixed.rejectedAny)
        assertEquals("রহিম ".length, mixed.cursorOffset)
    }

    @Test
    fun passingYearOptions_descendingIncludesCurrentYearAndLegacySavedYear() {
        val years = EducationOptions.passingYearOptions(currentYear = 2026)
        assertEquals("2026", years.first())
        assertEquals("1970", years.last())
        assertEquals(57, years.size)

        val withLegacy = EducationOptions.passingYearOptions(currentYear = 2026, existingYear = "1965")
        assertTrue(withLegacy.contains("1965"))
        assertEquals("1965", withLegacy.last())
    }

    @Test
    fun gpaScale_restrictedToTwoOptions_andScaleSwitchTriggersValidationWithoutMutatingGpa() {
        assertEquals(listOf("4.00", "5.00"), EducationOptions.GPA_SCALE_OPTIONS)
        assertNull(com.getajob.tracker.ui.kit.EducationResultValidator.validate("4.50", "5.00"))
        val errAfterSwitch = com.getajob.tracker.ui.kit.EducationResultValidator.validate("4.50", "4.00")
        assertNotNull("Switching scale to 4.00 with GPA 4.50 must show validation error", errAfterSwitch)
        assertTrue(errAfterSwitch!!.contains("4.00"))
    }

    @Test
    fun mobileValidation_remainsIntactForBangladeshNumbers() {
        assertNull(ProfileFieldValidators.validateMobile("01712345678"))
        assertNotNull(ProfileFieldValidators.validateMobile("01212345678"))
        assertNotNull(ProfileFieldValidators.validateMobile("0171234"))
    }

    @Test
    fun bloodGroupAndReligionOptions_exactValuesAndOptionalPreservation() {
        assertEquals(
            listOf("A+", "A-", "B+", "B-", "AB+", "AB-", "O+", "O-"),
            EducationOptions.BLOOD_GROUP_OPTIONS
        )
        assertEquals(8, EducationOptions.BLOOD_GROUP_OPTIONS.distinct().size)
        assertEquals(
            listOf("Islam", "Hinduism", "Christianity", "Buddhism", "Other"),
            EducationOptions.RELIGION_OPTIONS
        )
    }

    @Test
    fun dynamicPassingYear_rollsOverAtDhakaMidnightWithoutPremature2027() {
        // 2026-12-28 12:50:00 +06:00 (Dhaka) -> newest MUST be 2026, NO 2027 yet!
        val dec28 = java.time.ZonedDateTime.of(2026, 12, 28, 12, 50, 0, 0, EducationOptions.DHAKA_ZONE).toInstant()
        val dec28Clock = java.time.Clock.fixed(dec28, EducationOptions.DHAKA_ZONE)
        val dec28Years = EducationOptions.passingYearOptions(clock = dec28Clock)
        assertEquals("2026", dec28Years.first())
        assertFalse("2027 must NOT appear on 28 Dec 2026", dec28Years.contains("2027"))
        assertEquals("1970", dec28Years.last())
        assertEquals(dec28Years.size, dec28Years.distinct().size)

        // 2026-12-31 18:00:00 UTC == 2027-01-01 00:00:00 +06:00 (Dhaka New Year midnight!) -> 2027 appears!
        val jan1Utc = java.time.Instant.parse("2026-12-31T18:00:00Z")
        val jan1Clock = java.time.Clock.fixed(jan1Utc, EducationOptions.DHAKA_ZONE)
        val jan1Years = EducationOptions.passingYearOptions(clock = jan1Clock)
        assertEquals("2027", jan1Years.first())
        assertTrue(jan1Years.contains("2026"))
        assertEquals(jan1Years.size, jan1Years.distinct().size)

        // Legacy year outside normal range preserved without duplicates
        val withLegacy = EducationOptions.passingYearOptions(clock = dec28Clock, existingYear = "1968")
        assertTrue(withLegacy.contains("1968"))
        assertEquals("1968", withLegacy.last())
        assertEquals(withLegacy.size, withLegacy.distinct().size)
    }
}
