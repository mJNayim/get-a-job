package com.getajob.tracker.domain

import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Pure-JVM calculator for the Home "New Today" count and filtered list.
 *
 * Definition (Pass F):
 * A non-dismissed, non-expired post counts as "New Today" on the current Asia/Dhaka calendar date
 * if EITHER:
 *   1. Its reliable `publishedAt` timestamp falls on today's Asia/Dhaka date, OR
 *   2. Its `postPrimaryId` is inside today's `daily_digest` delta discovery set (posts genuinely
 *      discovered by a post-baseline scan today, never baseline backfill from older dates).
 *
 * Guarantees:
 * - Always anchored to `Asia/Dhaka` calendar date (rolls cleanly past midnight).
 * - Deduplicated strictly by `postPrimaryId` (multiple scans never double-count).
 * - Never fabricates `publishedAt` when missing.
 * - Card count ALWAYS equals the exact size of the filtered "New Today" list.
 */
object NewTodayCalculator {

    fun dhakaDateKey(epochMillis: Long): String =
        DailyDigestCalculator.dateKey(epochMillis)

    fun isNewToday(
        postPrimaryId: String,
        publishedAt: Long?,
        discoveredTodayIds: Set<String>,
        todayDhakaKey: String
    ): Boolean {
        if (postPrimaryId in discoveredTodayIds) return true
        if (publishedAt != null && publishedAt > 0L) {
            return dhakaDateKey(publishedAt) == todayDhakaKey
        }
        return false
    }

    /**
     * Returns the exact deduplicated set of `postPrimaryId` values qualifying for "New Today".
     */
    fun computeNewTodayIds(
        posts: List<NewTodayCandidate>,
        discoveredTodayIds: Set<String>,
        nowMillis: Long,
        hideExpired: Boolean = true
    ): Set<String> {
        val todayKey = dhakaDateKey(nowMillis)
        val result = LinkedHashSet<String>()
        for (p in posts) {
            if (p.isDismissed) continue
            if (hideExpired && p.deadlineAt != null && p.deadlineAt < nowMillis && p.status == ApplicationStatus.DISCOVERED) {
                continue
            }
            if (isNewToday(p.postPrimaryId, p.publishedAt, discoveredTodayIds, todayKey)) {
                result.add(p.postPrimaryId)
            }
        }
        return result
    }
}

data class NewTodayCandidate(
    val postPrimaryId: String,
    val publishedAt: Long?,
    val deadlineAt: Long?,
    val status: ApplicationStatus,
    val isDismissed: Boolean
)
