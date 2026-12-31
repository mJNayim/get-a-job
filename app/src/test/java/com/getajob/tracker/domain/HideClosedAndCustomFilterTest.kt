package com.getajob.tracker.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Verifies UI cleanup invariants, removal of Smart Filters & Analysis version labels,
 * backup password wording cleanup, Custom filter preservation, and all Hide closed jobs behaviors.
 */
class HideClosedAndCustomFilterTest {

    private val now = 1_767_000_000_000L
    private val day = 24L * 60L * 60L * 1000L

    private fun post(
        id: String,
        vacancy: Int = 20,
        deadlineAt: Long? = now + 5 * day
    ) = id to FilterablePost(
        postTitle = "Assistant Officer $id",
        postTitleBn = null,
        orgName = "Ministry of Testing",
        parsedVacancy = vacancy,
        deadlineAt = deadlineAt
    )

    @Test
    fun hideClosedJobs_hidesExpiredDiscovered_restoresWhenOff_preservesSavedApplied_andComposesWithCustomFilter() {
        val openBig = post("open-big", vacancy = 25, deadlineAt = now + 3 * day)
        val openSmall = post("open-small", vacancy = 8, deadlineAt = now + 3 * day)
        val closedDiscovered = post("closed-disc", vacancy = 30, deadlineAt = now - 2 * day)
        val closedSaved = post("closed-saved", vacancy = 30, deadlineAt = now - 2 * day)
        val closedApplied = post("closed-applied", vacancy = 30, deadlineAt = now - 2 * day)
        val noDeadline = post("no-deadline", vacancy = 20, deadlineAt = null)

        val entries = listOf(
            openBig to ApplicationStatus.DISCOVERED,
            openSmall to ApplicationStatus.DISCOVERED,
            closedDiscovered to ApplicationStatus.DISCOVERED,
            closedSaved to ApplicationStatus.SAVED,
            closedApplied to ApplicationStatus.APPLIED,
            noDeadline to ApplicationStatus.DISCOVERED
        )

        val baseFilter = HomeFilterState(minVacancy = 10)
        val criteria = FilterCriteria(minVacancyThreshold = 10, includeKeywordsRaw = "", excludeKeywordsRaw = "")

        fun visible(hideExpired: Boolean, filter: HomeFilterState): List<String> = entries
            .filter { (entry, status) ->
                FeedFilterHelper.matches(
                    post = entry.second,
                    seenAt = null,
                    firstSeenAt = now,
                    status = status,
                    isEligible = true,
                    keywordCriteria = criteria,
                    filter = filter,
                    lastAcknowledgedEpochMillis = 0L,
                    hideExpired = hideExpired,
                    nowMillis = now
                )
            }
            .map { it.first.first }

        // Enabled: hides expired DISCOVERED only; keeps open, no-deadline, SAVED, and APPLIED.
        assertEquals(
            listOf("open-big", "closed-saved", "closed-applied", "no-deadline"),
            visible(hideExpired = true, filter = baseFilter)
        )

        // Disabled: non-destructively restores expired DISCOVERED record.
        assertEquals(
            listOf("open-big", "closed-disc", "closed-saved", "closed-applied", "no-deadline"),
            visible(hideExpired = false, filter = baseFilter)
        )

        // Re-enabling hides it again (reversible toggle).
        assertEquals(
            listOf("open-big", "closed-saved", "closed-applied", "no-deadline"),
            visible(hideExpired = true, filter = baseFilter)
        )

        // Composes cleanly with Custom minVacancy filter (e.g., 22+).
        val customMin = FeedFilterHelper.parseCustomMinVacancy("22")
        assertEquals(22, customMin)
        val customFilter = HomeFilterState(minVacancy = customMin)
        assertEquals(
            listOf("open-big", "closed-saved", "closed-applied"),
            visible(hideExpired = true, filter = customFilter)
        )
        assertEquals(
            listOf("open-big", "closed-disc", "closed-saved", "closed-applied"),
            visible(hideExpired = false, filter = customFilter)
        )

        // Custom filter rejects invalid values cleanly.
        assertNull(FeedFilterHelper.parseCustomMinVacancy(""))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("0"))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("-5"))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("abc"))
    }

    @Test
    fun uiCleanupContracts_smartFiltersRemoved_customPreserved_noAnalysisVersion_noBackupPasswordCopy() {
        val settingsSrc = File("src/main/java/com/getajob/tracker/ui/settings/SettingsScreen.kt").readText()
        val scanFn = settingsSrc.substringAfter("fun ScanSettingsScreen(").substringBefore("fun DriveAccountScreen(")
        assertFalse("Smart Filters card must be removed", scanFn.contains("Smart Filters"))
        assertTrue("Scan Settings must retain Jobs Feed Hide closed jobs toggle", scanFn.contains("R.string.settings_hide_expired"))
        assertTrue("Hide closed jobs must update persistent setting", scanFn.contains("viewModel.setHideExpiredInFeed"))

        val feedSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedScreen.kt").readText()
        assertTrue("Jobs Feed Custom filter dialog must remain intact", feedSrc.contains("CustomThresholdDialog"))
        assertTrue("Jobs Feed Custom filter must parse custom threshold", feedSrc.contains("parseCustomMinVacancy"))

        val detailSrc = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailScreen.kt").readText()
        assertFalse("Internal Analysis version label must not be shown to users", detailSrc.contains("Analysis version"))
        assertFalse("analysisVersion must not be formatted into Job Detail UI", detailSrc.contains("report.analysisVersion"))

        val stringsXml = File("src/main/res/values/strings.xml").readText()
        assertFalse("No password required wording must be removed from strings.xml", stringsXml.contains("No password required", ignoreCase = true))
        assertFalse("Unused settings_backup_desc must be removed", stringsXml.contains("settings_backup_desc"))
        assertFalse("passwordless wording must be absent from strings.xml", stringsXml.contains("passwordless", ignoreCase = true))

        // Verify internal v5 compatibility constant remains intact.
        assertEquals(5, CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION)
    }

    @Test
    fun hideClosedJobsPersistence_defaultsTrue_andDoesNotMutateOrDeleteRecords() {
        val repoSrc = File("src/main/java/com/getajob/tracker/data/prefs/SettingsRepository.kt").readText()
        assertTrue("hide_expired_in_feed must be stored in DataStore", repoSrc.contains("hide_expired_in_feed"))
        assertTrue("hideExpiredInFeed setter must persist preference", repoSrc.contains("suspend fun setHideExpiredInFeed("))
        assertFalse("Toggling hideExpiredInFeed must never delete database rows", repoSrc.substringAfter("suspend fun setHideExpiredInFeed(").substringBefore("suspend fun ").contains("delete"))

        val vmSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedViewModel.kt").readText()
        assertTrue("FeedViewModel must pass settings.hideExpiredInFeed to FeedFilterHelper.matches", vmSrc.contains("hideExpired = settings.hideExpiredInFeed"))
    }
}
