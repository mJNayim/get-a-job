package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedAndPipelineFilterTest {

    @Test
    fun unseenUsesPersistentAcknowledgedTimestampNotLatestScan() {
        val day1Scan = 1_000_000L
        val acknowledgedBeforeDay1 = 500_000L
        // Even if Day 2 scan ran at 2_000_000L with 0 new posts, Day 1 post stays unseen until acknowledged!
        assertTrue(FeedFilterHelper.isUnseen(firstSeenAt = day1Scan, lastAcknowledgedEpochMillis = acknowledgedBeforeDay1))

        val acknowledgedAfterDay1 = 1_500_000L
        assertFalse(FeedFilterHelper.isUnseen(firstSeenAt = day1Scan, lastAcknowledgedEpochMillis = acknowledgedAfterDay1))
        assertTrue(FeedFilterHelper.isUnseen(firstSeenAt = 2_000_000L, lastAcknowledgedEpochMillis = acknowledgedAfterDay1))
    }

    @Test
    fun pipelineIsolatesArchivedFromActiveItems() {
        val items = listOf(
            "s1" to ApplicationStatus.SAVED,
            "f1" to ApplicationStatus.FEE_PENDING,
            "a1" to ApplicationStatus.APPLIED,
            "ar1" to ApplicationStatus.ARCHIVED
        )

        val allActive = PipelineFilterHelper.filter(items, { it.second }, selectedStage = null, showArchived = false)
        assertEquals(listOf("s1", "f1", "a1"), allActive.map { it.first })

        val onlySaved = PipelineFilterHelper.filter(items, { it.second }, selectedStage = ApplicationStatus.SAVED, showArchived = false)
        assertEquals(listOf("s1"), onlySaved.map { it.first })

        val onlyArchived = PipelineFilterHelper.filter(items, { it.second }, selectedStage = null, showArchived = true)
        assertEquals(listOf("ar1"), onlyArchived.map { it.first })
    }
}
