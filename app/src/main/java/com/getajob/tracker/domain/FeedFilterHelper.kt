package com.getajob.tracker.domain

/**
 * Pure composable filter state & helpers for Home job discovery.
 *
 * Pass E fix:
 * - Vacancy threshold (`minVacancy`, nullable to clear/unfilter) composes cleanly via AND
 *   with `expiringOnly`, `unseenOnly`, `eligibleOnly`, and `manualCheckOnly`.
 * - Preserves the Pass A Unseen fix using persistent `lastAcknowledgedEpochMillis`.
 */
data class HomeFilterState(
    val minVacancy: Int? = 10,
    val expiringOnly: Boolean = false,
    val unseenOnly: Boolean = false,
    val eligibleOnly: Boolean = false,
    val manualCheckOnly: Boolean = false,
    val searchQuery: String = ""
) {
    val activeVacancyLabel: String
        get() = minVacancy?.let { "$it+" } ?: "All"
}

object FeedFilterHelper {

    const val MIN_CUSTOM_VACANCY = 1
    const val MAX_CUSTOM_VACANCY = 5000
    val VACANCY_PRESETS: List<Int> = listOf(10, 15, 20)
    const val EXPIRING_WINDOW_MILLIS: Long = 7L * 24L * 60L * 60L * 1000L

    fun isUnseen(firstSeenAt: Long, lastAcknowledgedEpochMillis: Long): Boolean {
        return firstSeenAt > lastAcknowledgedEpochMillis
    }

    fun parseCustomMinVacancy(raw: String): Int? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (!trimmed.all { it.isDigit() }) return null
        val value = trimmed.toIntOrNull() ?: return null
        return value.takeIf { it in MIN_CUSTOM_VACANCY..MAX_CUSTOM_VACANCY }
    }

    /**
     * Evaluates whether a single post passes ALL active composable filters (logical AND).
     */
    fun matches(
        post: FilterablePost,
        seenAt: Long?,
        firstSeenAt: Long,
        status: ApplicationStatus,
        isEligible: Boolean,
        keywordCriteria: FilterCriteria,
        filter: HomeFilterState,
        lastAcknowledgedEpochMillis: Long,
        hideExpired: Boolean,
        nowMillis: Long
    ): Boolean {
        if (hideExpired &&
            post.deadlineAt != null &&
            post.deadlineAt < nowMillis &&
            status == ApplicationStatus.DISCOVERED
        ) {
            return false
        }

        if (!JobFilterEngine.matchesKeywords(post, keywordCriteria)) {
            return false
        }

        // Vacancy filter (ignored only if user explicitly selects All/null OR Manual Check mode)
        if (filter.manualCheckOnly) {
            if (post.parsedVacancy != null && post.deadlineAt != null) return false
        } else if (filter.minVacancy != null) {
            val v = post.parsedVacancy ?: return false
            if (v < filter.minVacancy) return false
        }

        if (filter.expiringOnly) {
            val deadline = post.deadlineAt ?: return false
            if (deadline <= nowMillis || (deadline - nowMillis) > EXPIRING_WINDOW_MILLIS) return false
        }

        if (filter.unseenOnly) {
            if (seenAt != null || !isUnseen(firstSeenAt, lastAcknowledgedEpochMillis)) return false
        }

        if (filter.eligibleOnly && !isEligible) {
            return false
        }

        val query = filter.searchQuery.trim().lowercase()
        if (query.isNotEmpty()) {
            val titleMatch = post.postTitle.lowercase().contains(query)
            val bnMatch = post.postTitleBn?.lowercase()?.contains(query) == true
            val orgMatch = post.orgName.lowercase().contains(query)
            if (!titleMatch && !bnMatch && !orgMatch) return false
        }

        return true
    }
}
