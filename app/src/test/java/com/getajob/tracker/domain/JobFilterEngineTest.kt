package com.getajob.tracker.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobFilterEngineTest {

    @Test
    fun evaluatesIndividualPostThresholdStrictly() {
        val criteria = FilterCriteria(minVacancyThreshold = 10)
        assertTrue(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Assistant Director", "সহকারী পরিচালক", "BIWTA", 10),
                criteria
            )
        )
        assertFalse(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Instructor", "প্রশিক্ষক", "BIWTA", 9),
                criteria
            )
        )
        assertFalse(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Officer", null, "BIWTA", null),
                criteria
            )
        )
    }

    @Test
    fun routesUnparseablePostsToManualCheck() {
        val criteria = FilterCriteria(minVacancyThreshold = 10, excludeKeywordsRaw = "Driver")
        assertTrue(
            JobFilterEngine.isManualCheck(
                FilterablePost("Assistant Engineer", null, "LGED", null),
                criteria
            )
        )
        assertFalse(
            JobFilterEngine.isManualCheck(
                FilterablePost("Driver", null, "LGED", null),
                criteria
            )
        )
        assertFalse(
            JobFilterEngine.isManualCheck(
                FilterablePost("Surveyor", null, "LGED", 223),
                criteria
            )
        )
    }

    @Test
    fun supportsCaseInsensitiveIncludeAndExcludeAcrossEnglishBanglaAndOrg() {
        val criteria = FilterCriteria(
            minVacancyThreshold = 5,
            includeKeywordsRaw = " assistant , অফিসার, biwta ",
            excludeKeywordsRaw = "diploma, driver, office sohayok"
        )

        // Matches English title
        assertTrue(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Assistant Director", null, "Ministry of Land", 12),
                criteria
            )
        )
        // Matches Bangla title
        assertTrue(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Officer", "অফিসার (জেনারেল)", "Custom Dept", 15),
                criteria
            )
        )
        // Matches org name
        assertTrue(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Bhandari", "ভান্ডারী", "BIWTA", 22),
                criteria
            )
        )
        // Excluded overrides include
        assertFalse(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Assistant Driver", null, "BIWTA", 20),
                criteria
            )
        )
        // Does not match include list
        assertFalse(
            JobFilterEngine.qualifiesForAlert(
                FilterablePost("Surveyor", "সার্ভেয়ার", "LGED", 223),
                criteria
            )
        )
    }
}
