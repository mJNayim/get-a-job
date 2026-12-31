package com.getajob.tracker.domain

import com.getajob.tracker.data.repository.JobRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZonedDateTime

class ScanOfflineAndDiagnosticsTest {

    private val dhaka = DailyDigestCalculator.DHAKA_ZONE

    private fun dhakaEpoch(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        ZonedDateTime.of(year, month, day, hour, minute, second, 0, dhaka).toInstant().toEpochMilli()

    private fun samplePost(id: String, vacancy: Int = 20): IncomingJobPost = IncomingJobPost(
        postPrimaryId = id,
        circularId = "circ_$id",
        orgName = "Sample Org",
        shortName = "SMP",
        postTitle = "Assistant",
        postTitleBn = null,
        rawVacancyText = vacancy.toString(),
        parsedVacancy = vacancy,
        applicationUrl = "https://example.teletalk.com.bd/",
        circularPdfUrl = null,
        publishedAt = dhakaEpoch(2026, 12, 29, 9, 0),
        deadlineAt = dhakaEpoch(2027, 1, 20, 17, 0)
    )

    // 1. Online device at scheduled time
    @Test
    fun onlineAtScheduledTime_classifiesAsOnTimeScheduled() {
        val scheduled = dhakaEpoch(2026, 12, 29, 11, 0, 0)
        val started = dhakaEpoch(2026, 12, 29, 11, 0, 11)
        assertFalse(ScanDiagnostics.isDelayedScan(scheduled, started))
        assertEquals(11_000L, ScanDiagnostics.computeDelayMillis(scheduled, started))
        assertEquals(
            ScanDiagnostics.SOURCE_EXACT_ALARM,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_EXACT_ALARM, 0, scheduled, started)
        )
        assertEquals(
            ScanDiagnostics.SOURCE_SCHEDULED,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_SCHEDULED, 0, scheduled, started)
        )
    }

    // 2. Offline device at scheduled time — opening app must NOT discard overdue pending scan
    @Test
    fun offlineAtScheduledTime_ensureScheduledPreservesOverduePendingDelayedWork() {
        assertFalse(
            ScanDiagnostics.shouldEnsureReschedule(
                scanEnabled = true,
                futureInPrefs = false,
                activeInOs = true,
                hasPendingOverdueDelayedWork = true
            )
        )
        // Missing from OS (no pending delayed work) -> MUST reschedule
        assertTrue(
            ScanDiagnostics.shouldEnsureReschedule(
                scanEnabled = true,
                futureInPrefs = false,
                activeInOs = false,
                hasPendingOverdueDelayedWork = false
            )
        )
        // Disabled -> never reschedule
        assertFalse(
            ScanDiagnostics.shouldEnsureReschedule(
                scanEnabled = false,
                futureInPrefs = false,
                activeInOs = false,
                hasPendingOverdueDelayedWork = false
            )
        )
    }

    // 3. Network restoration after scheduled time (57-minute delay like Device B)
    @Test
    fun networkRestoredAfter57Minutes_classifiesAsDelayedRecovery() {
        val scheduled = dhakaEpoch(2026, 12, 29, 11, 0, 0)
        val started = dhakaEpoch(2026, 12, 29, 11, 57, 0)
        assertTrue(ScanDiagnostics.isDelayedScan(scheduled, started))
        assertEquals(57L * 60L * 1000L, ScanDiagnostics.computeDelayMillis(scheduled, started))
        assertEquals(
            ScanDiagnostics.SOURCE_RECOVERY,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_EXACT_ALARM, 0, scheduled, started)
        )
        assertEquals(
            ScanDiagnostics.SOURCE_RECOVERY,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_SCHEDULED, 0, scheduled, started)
        )
        assertTrue(ScanDiagnostics.isScheduledFamily(ScanDiagnostics.SOURCE_RECOVERY))
    }

    // 4. Network restoration before pending worker starts — non-user reschedule keeps it
    @Test
    fun pendingWorkBeforeExecution_preservedOnNonUserReschedule() {
        assertTrue(
            ScanDiagnostics.shouldPreservePendingDelayedWork(
                hasPendingDelayedWork = true,
                isExplicitUserChange = false,
                preservePendingOverdue = true
            )
        )
    }

    // 5. Network loss during scan — digest failure preserves existing day state
    @Test
    fun networkLossDuringScan_preservesDailyDigestState() {
        val day = dhakaEpoch(2026, 12, 29, 11, 0)
        val ok = DailyDigestCalculator.applyScanSuccess(
            previous = null,
            nowEpochMillis = day,
            newlyDiscoveredQualifyingIds = listOf("p1"),
            isBaselineScan = false
        ).nextState
        val failed = DailyDigestCalculator.applyScanFailure(ok, day + 60_000L, "NETWORK_ERROR")
        assertEquals("NETWORK_ERROR", failed.lastScanStatus)
        assertEquals(setOf("p1"), failed.newPostIds)
        assertEquals(ok.lastNotifiedHash, failed.lastNotifiedHash)
    }

    // 6. WorkManager retry after network restoration
    @Test
    fun retryAttempt_classifiesAsRetry() {
        val scheduled = dhakaEpoch(2026, 12, 29, 11, 0)
        val retryStarted = dhakaEpoch(2026, 12, 29, 11, 15)
        assertEquals(
            ScanDiagnostics.SOURCE_RETRY,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_SCHEDULED, 1, scheduled, retryStarted)
        )
        assertEquals(
            ScanDiagnostics.SOURCE_RETRY,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_EXACT_ALARM, 2, scheduled, retryStarted)
        )
    }

    // 7. No duplicate scan after connectivity restoration once slot already completed
    @Test
    fun connectivityRestorationAfterCompletion_detectsCompletedSlot() {
        val slot = dhakaEpoch(2026, 12, 29, 11, 0)
        assertTrue(ScanDiagnostics.isSlotAlreadyCompleted(slot + 15_000L, slot))
        assertTrue(ScanDiagnostics.isSlotAlreadyCompleted(slot + 57L * 60_000L, slot))
        // Tomorrow's slot is NOT completed yet
        val tomorrowSlot = dhakaEpoch(2026, 12, 30, 11, 0)
        assertFalse(ScanDiagnostics.isSlotAlreadyCompleted(slot + 57L * 60_000L, tomorrowSlot))
        assertFalse(ScanDiagnostics.isSlotAlreadyCompleted(null, slot))
    }

    // 8. Correct next-day scheduling
    @Test
    fun nextDayScheduling_rollsForwardToNext11AmDhaka() {
        val afterDelayedRun = dhakaEpoch(2026, 12, 29, 11, 57)
        val next = ScanScheduleCalculator.nextTriggerFromSlotsEpochMillis(
            nowEpochMillis = afterDelayedRun,
            slots = listOf(ScanTimeSlot(11, 0)),
            zoneId = dhaka
        )
        val z = Instant.ofEpochMilli(next).atZone(dhaka)
        assertEquals(2026, z.year)
        assertEquals(12, z.monthValue)
        assertEquals(30, z.dayOfMonth)
        assertEquals(11, z.hour)
        assertEquals(0, z.minute)
    }

    // 9 & 10. Changing configured scan time / stale alarm replacement
    @Test
    fun explicitUserChangeOrClockChange_replacesStalePendingWork() {
        assertFalse(
            ScanDiagnostics.shouldPreservePendingDelayedWork(
                hasPendingDelayedWork = true,
                isExplicitUserChange = true,
                preservePendingOverdue = false
            )
        )
        assertFalse(
            ScanDiagnostics.shouldPreservePendingDelayedWork(
                hasPendingDelayedWork = true,
                isExplicitUserChange = true,
                preservePendingOverdue = true
            )
        )
    }

    // 11. Reboot and app-update rescheduling preserve overdue work when enabled
    @Test
    fun rebootAndPackageReplaced_preservePendingOverdueWork() {
        assertTrue(
            ScanDiagnostics.shouldPreservePendingDelayedWork(
                hasPendingDelayedWork = true,
                isExplicitUserChange = false,
                preservePendingOverdue = true
            )
        )
        assertFalse(
            ScanDiagnostics.shouldPreservePendingDelayedWork(
                hasPendingDelayedWork = false,
                isExplicitUserChange = false,
                preservePendingOverdue = true
            )
        )
    }

    // 12. Bangladesh timezone and midnight rollover
    @Test
    fun dhakaTimezoneAndMidnightRollover_resetsDigestCleanly() {
        val beforeMidnight = dhakaEpoch(2026, 12, 29, 23, 55)
        val afterMidnight = dhakaEpoch(2026, 12, 30, 0, 5)
        assertEquals("2026-12-29", DailyDigestCalculator.dateKey(beforeMidnight))
        assertEquals("2026-12-30", DailyDigestCalculator.dateKey(afterMidnight))

        val next = ScanScheduleCalculator.nextTriggerEpochMillis(beforeMidnight, 11, 0, dhaka)
        val z = Instant.ofEpochMilli(next).atZone(dhaka)
        assertEquals(30, z.dayOfMonth)
        assertEquals(11, z.hour)
        assertEquals(0, z.minute)
    }

    // 13. Successful scan with no qualifying new posts (+ deadline extension combination)
    @Test
    fun zeroQualifyingNewPosts_skipsPrimaryAndReportsDeadlineExtensionWhenPosted() {
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_NO_NEW,
            ScanDiagnostics.resolveNotificationEligibility(
                isBaselineScan = false,
                notifyNewPosts = true,
                qualifyingNewCount = 0,
                digestShouldNotify = false,
                deliveryBlocker = null
            )
        )
        assertEquals(
            ScanDiagnostics.NOTIF_POSTED_DEADLINE_EXTENSION,
            ScanDiagnostics.combineNotificationOutcome(
                primaryOutcome = ScanDiagnostics.NOTIF_SKIPPED_NO_NEW,
                deadlineExtensionOutcome = ScanDiagnostics.NOTIF_POSTED
            )
        )
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_NO_NEW,
            ScanDiagnostics.combineNotificationOutcome(
                primaryOutcome = ScanDiagnostics.NOTIF_SKIPPED_NO_NEW,
                deadlineExtensionOutcome = null
            )
        )
    }

    // 14. Successful scan with qualifying new posts
    @Test
    fun qualifyingNewPosts_eligibleWhenAllowed() {
        assertEquals(
            ScanDiagnostics.NOTIF_ELIGIBLE,
            ScanDiagnostics.resolveNotificationEligibility(
                isBaselineScan = false,
                notifyNewPosts = true,
                qualifyingNewCount = 3,
                digestShouldNotify = true,
                deliveryBlocker = null
            )
        )
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_PREF,
            ScanDiagnostics.resolveNotificationEligibility(
                isBaselineScan = false,
                notifyNewPosts = false,
                qualifyingNewCount = 3,
                digestShouldNotify = true,
                deliveryBlocker = null
            )
        )
    }

    // 15 & 16. Runtime permission denied, app notifications disabled, channel disabled
    @Test
    fun notificationBlockers_distinguishedExplicitly() {
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_RUNTIME_PERMISSION,
            ScanDiagnostics.resolveNotificationBlocker(
                runtimePermissionGranted = false,
                appNotificationsEnabled = true,
                channelEnabled = true
            )
        )
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_APP_NOTIFS_DISABLED,
            ScanDiagnostics.resolveNotificationBlocker(
                runtimePermissionGranted = true,
                appNotificationsEnabled = false,
                channelEnabled = true
            )
        )
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_CHANNEL_DISABLED,
            ScanDiagnostics.resolveNotificationBlocker(
                runtimePermissionGranted = true,
                appNotificationsEnabled = true,
                channelEnabled = false
            )
        )
        assertNull(
            ScanDiagnostics.resolveNotificationBlocker(
                runtimePermissionGranted = true,
                appNotificationsEnabled = true,
                channelEnabled = true
            )
        )
    }

    // 17. Notification deduplication & tombstoned deleted post exclusion
    @Test
    fun notificationDedupAndTombstoneExclusion_preventsGhostAlerts() {
        assertEquals(
            ScanDiagnostics.NOTIF_SKIPPED_DUPLICATE,
            ScanDiagnostics.resolveNotificationEligibility(
                isBaselineScan = false,
                notifyNewPosts = true,
                qualifyingNewCount = 2,
                digestShouldNotify = false,
                deliveryBlocker = null
            )
        )
        val filtered = JobRepository.excludeTombstonedNewPosts(
            newPosts = listOf(samplePost("keep_1"), samplePost("deleted_1")),
            tombstoneIds = setOf("deleted_1")
        )
        assertEquals(listOf("keep_1"), filtered.map { it.postPrimaryId })
    }

    // 18. Source identification + bounded ring-buffer diagnostics codec
    @Test
    fun diagnosticCodec_boundsRingBufferAndFormatsPrivacySafeLine() {
        var encoded: String? = null
        val base = dhakaEpoch(2026, 12, 29, 11, 0)
        for (i in 1..30) {
            encoded = ScanDiagnosticLogCodec.appendAndEncode(
                existingRaw = encoded,
                newEvent = ScanDiagnosticEvent(
                    eventType = ScanDiagnostics.EVENT_WORKER_COMPLETED,
                    recordedAtEpochMillis = base + i * 1_000L,
                    source = if (i % 2 == 0) ScanDiagnostics.SOURCE_RECOVERY else ScanDiagnostics.SOURCE_MANUAL,
                    scheduledForEpochMillis = base,
                    startedAtEpochMillis = base + 57L * 60_000L,
                    delayMillis = 57L * 60_000L,
                    isDelayed = true,
                    networkAtEnqueue = false,
                    networkAtStart = true,
                    totalFetched = 100,
                    newPostsCount = 2,
                    qualifyingNewCount = 1,
                    notifOutcome = ScanDiagnostics.NOTIF_POSTED
                )
            )
        }
        val decoded = ScanDiagnosticLogCodec.decode(encoded)
        assertEquals(ScanDiagnostics.MAX_EVENTS, decoded.size)
        assertEquals(base + 6_000L, decoded.first().recordedAtEpochMillis)
        assertEquals(base + 30_000L, decoded.last().recordedAtEpochMillis)
        val line = decoded.last().formatLogLine()
        assertTrue(line.contains("event=WORKER_COMPLETED"))
        assertTrue(line.contains("delayed=true"))
        assertTrue(line.contains("netEnqueue=false"))
        assertTrue(line.contains("netStart=true"))
        assertTrue(line.contains("notif=POSTED"))
        assertEquals(
            ScanDiagnostics.SOURCE_MANUAL,
            ScanDiagnostics.classifyEffectiveSource(ScanDiagnostics.SOURCE_MANUAL, 0, base, base + 90L * 60_000L)
        )
    }

    @Test
    fun offlineDeferralAndRetryBounds_preventBogusErrorsAndCoverExtendedOutages() {
        // Scheduled/recovery scans defer immediately without HTTP timeout when offline.
        assertTrue(ScanDiagnostics.shouldDeferForOffline(isScheduledFamily = true, networkAvailable = false))
        assertFalse(ScanDiagnostics.shouldDeferForOffline(isScheduledFamily = true, networkAvailable = true))
        // Manual scans are NOT silently deferred so the user gets immediate feedback.
        assertFalse(ScanDiagnostics.shouldDeferForOffline(isScheduledFamily = false, networkAvailable = false))

        // Offline deferrals cover 4 exponential backoff retries (10m+20m+40m+80m = 150m).
        assertTrue(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = true, runAttemptCount = 0))
        assertTrue(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = true, runAttemptCount = 2))
        assertTrue(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = true, runAttemptCount = 3))
        assertFalse(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = true, runAttemptCount = 4))

        // Genuine HTTP/parse failures remain tightly capped at 2 retries.
        assertTrue(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = false, runAttemptCount = 0))
        assertTrue(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = false, runAttemptCount = 1))
        assertFalse(ScanDiagnostics.shouldRetryAttempt(isOfflineDeferral = false, runAttemptCount = 2))
    }
}
