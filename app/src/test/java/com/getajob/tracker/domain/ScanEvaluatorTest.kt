package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanEvaluatorTest {

    private fun post(
        id: String,
        title: String = "Assistant Director",
        org: String = "BIWTA",
        vacancy: Int? = 15,
        deadlineAt: Long? = 1_000_000L
    ) = IncomingJobPost(
        postPrimaryId = id,
        circularId = null,
        orgName = org,
        shortName = org,
        postTitle = title,
        postTitleBn = null,
        rawVacancyText = vacancy?.toString() ?: "Not Mentioned",
        parsedVacancy = vacancy,
        applicationUrl = "https://biwta.teletalk.com.bd/",
        circularPdfUrl = null,
        publishedAt = 500_000L,
        deadlineAt = deadlineAt
    )

    @Test
    fun baselineFirstScanSuppressesIndividualAlertsAndCountsQualifying() {
        val fetched = listOf(
            post("1", vacancy = 15),
            post("1", vacancy = 15), // duplicate in feed
            post("2", vacancy = 3),
            post("3", vacancy = 22)
        )

        val result = ScanEvaluator.evaluate(
            fetched = fetched,
            existingById = emptyMap(),
            criteria = FilterCriteria(minVacancyThreshold = 10)
        )

        assertTrue(result.isBaselineScan)
        assertEquals(3, result.deduplicatedPosts.size)
        assertEquals(3, result.newPosts.size)
        assertTrue(result.qualifyingNewPosts.isEmpty())
        assertEquals(2, result.baselineQualifyingCount)
    }

    @Test
    fun subsequentScanDeduplicatesAndDetectsNewQualifyingAndExtendedDeadlines() {
        val existing = mapOf(
            "1" to ExistingJobSnapshot("1", deadlineAt = 1_000_000L, ApplicationStatus.SAVED, isDismissed = false),
            "2" to ExistingJobSnapshot("2", deadlineAt = 1_000_000L, ApplicationStatus.DISCOVERED, isDismissed = true),
            "3" to ExistingJobSnapshot("3", deadlineAt = 1_000_000L, ApplicationStatus.ARCHIVED, isDismissed = false)
        )

        val fetched = listOf(
            post("1", deadlineAt = 2_000_000L), // extended!
            post("2", deadlineAt = 2_000_000L), // dismissed -> ignore extension
            post("3", deadlineAt = 2_000_000L), // archived -> ignore extension
            post("4", vacancy = 12),            // new qualifying
            post("5", vacancy = 4),             // new below threshold
            post("4", vacancy = 12)             // duplicate
        )

        val result = ScanEvaluator.evaluate(
            fetched = fetched,
            existingById = existing,
            criteria = FilterCriteria(minVacancyThreshold = 10)
        )

        assertFalse(result.isBaselineScan)
        assertEquals(listOf("4"), result.qualifyingNewPosts.map { it.postPrimaryId })
        assertEquals(listOf("1"), result.extendedDeadlinePosts.map { it.postPrimaryId })
        assertEquals(listOf("4", "5"), result.newPosts.map { it.postPrimaryId })
    }
}
