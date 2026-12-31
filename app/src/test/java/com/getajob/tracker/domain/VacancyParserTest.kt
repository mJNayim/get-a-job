package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VacancyParserTest {

    @Test
    fun parsesAsciiIntegersAndLeadingZeros() {
        assertEquals(1, VacancyParser.parse("01"))
        assertEquals(15, VacancyParser.parse("15"))
        assertEquals(302, VacancyParser.parse("302"))
    }

    @Test
    fun parsesFormattedStringsWithSuffixes() {
        assertEquals(10, VacancyParser.parse("10+"))
        assertEquals(12, VacancyParser.parse("12 (approx)"))
        assertEquals(25, VacancyParser.parse("approx. 25 posts"))
    }

    @Test
    fun normalizesAndParsesBanglaDigits() {
        assertEquals("0123456789", VacancyParser.normalizeBanglaDigits("০১২৩৪৫৬৭৮৯"))
        assertEquals(15, VacancyParser.parse("১৫"))
        assertEquals(10, VacancyParser.parse("১০+"))
        assertEquals(120, VacancyParser.parse("মোট ১২০ জন"))
    }

    @Test
    fun returnsNullForVacancyNotSpecificEvenIfNumberPresent() {
        assertNull(VacancyParser.parse("15", vacancyNotSpecific = true))
        assertNull(VacancyParser.parse("", vacancyNotSpecific = true))
    }

    @Test
    fun returnsNullForUnparseableAndZeroValuesWithoutCrashing() {
        assertNull(VacancyParser.parse("Not Mentioned"))
        assertNull(VacancyParser.parse("As per circular"))
        assertNull(VacancyParser.parse("   "))
        assertNull(VacancyParser.parse(null))
        assertNull(VacancyParser.parse("0"))
        assertNull(VacancyParser.parse("০"))
    }
}
