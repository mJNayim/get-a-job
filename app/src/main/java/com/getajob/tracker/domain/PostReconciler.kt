package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity

/**
 * Mutually exclusive record-level classification reconciling ALL stored Room records
 * against the live Alljobs API snapshot (Pass I Section 7).
 *
 * Sum invariant: `availableLive + expired + removedFromSource + retainedForHistory == totalStored`.
 */
data class PostReconciliationReport(
    val totalStored: Int,
    val availableLive: Int,
    val expired: Int,
    val removedFromSource: Int,
    val retainedForHistory: Int,
    val dismissed: Int = 0,
    val duplicatesDetected: Int
) {
    val accountedTotal: Int
        get() = availableLive + expired + removedFromSource + retainedForHistory + dismissed
}

object PostReconciler {

    fun reconcile(
        storedPosts: List<JobPostEntity>,
        livePostIds: Set<String>,
        postsWithDocsOrCreds: Set<String>,
        nowMillis: Long
    ): PostReconciliationReport {
        val seenIds = HashSet<String>()
        var duplicates = 0
        var availableLive = 0
        var expired = 0
        var removedFromSource = 0
        var retainedForHistory = 0
        var dismissed = 0

        for (post in storedPosts) {
            if (!seenIds.add(post.postPrimaryId)) {
                duplicates++
                continue
            }
            val inLive = livePostIds.isNotEmpty() && post.postPrimaryId in livePostIds
            val isExpired = post.deadlineAt != null && post.deadlineAt < nowMillis
            val hasUserHistory = post.status != ApplicationStatus.DISCOVERED ||
                post.postPrimaryId in postsWithDocsOrCreds ||
                !post.notes.isNullOrBlank() ||
                post.examDateAt != null

            when {
                inLive && !post.isDismissed -> availableLive++
                post.isDismissed && !hasUserHistory -> dismissed++
                hasUserHistory -> retainedForHistory++
                isExpired -> expired++
                livePostIds.isNotEmpty() -> removedFromSource++
                else -> availableLive++ // No live ID snapshot recorded yet; treat non-expired as available.
            }
        }

        return PostReconciliationReport(
            totalStored = seenIds.size,
            availableLive = availableLive,
            expired = expired,
            removedFromSource = removedFromSource,
            retainedForHistory = retainedForHistory,
            dismissed = dismissed,
            duplicatesDetected = duplicates
        )
    }

    /**
     * Earliest-expiry-first ascending comparator for the Expiring section (Pass I Section 8).
     * Missing deadlines sink cleanly to the end.
     */
    val EARLIEST_EXPIRY_FIRST: Comparator<JobPostEntity> =
        compareBy<JobPostEntity> { it.deadlineAt ?: Long.MAX_VALUE }
            .thenByDescending { it.publishedAt ?: Long.MIN_VALUE }
            .thenBy { it.postPrimaryId }
}
