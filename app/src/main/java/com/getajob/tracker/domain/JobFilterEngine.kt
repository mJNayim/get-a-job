package com.getajob.tracker.domain

data class FilterCriteria(
    val minVacancyThreshold: Int = 10,
    val includeKeywordsRaw: String = "",
    val excludeKeywordsRaw: String = ""
) {
    val includeKeywords: List<String> = parseKeywords(includeKeywordsRaw)
    val excludeKeywords: List<String> = parseKeywords(excludeKeywordsRaw)

    companion object {
        fun parseKeywords(raw: String): List<String> =
            raw.split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct()
    }
}

data class FilterablePost(
    val postTitle: String,
    val postTitleBn: String?,
    val orgName: String,
    val parsedVacancy: Int?,
    val deadlineAt: Long? = 0L
)

/**
 * Evaluates strictly at the individual post level (never organization totals).
 */
object JobFilterEngine {

    fun matchesKeywords(post: FilterablePost, criteria: FilterCriteria): Boolean {
        val haystack = buildString {
            append(post.postTitle.lowercase())
            if (!post.postTitleBn.isNullOrBlank()) {
                append(' ')
                append(post.postTitleBn.lowercase())
            }
            append(' ')
            append(post.orgName.lowercase())
        }

        if (criteria.excludeKeywords.any { keyword -> haystack.contains(keyword) }) {
            return false
        }

        if (criteria.includeKeywords.isNotEmpty()) {
            return criteria.includeKeywords.any { keyword -> haystack.contains(keyword) }
        }

        return true
    }

    /**
     * Returns true when the post meets the individual vacancy threshold AND passes keyword rules.
     * Posts with null parsedVacancy (e.g. vacancy_not_specific or "As per circular") return false
     * here and should be surfaced via [isManualCheck].
     */
    fun qualifiesForAlert(post: FilterablePost, criteria: FilterCriteria): Boolean {
        val vacancy = post.parsedVacancy ?: return false
        if (vacancy < criteria.minVacancyThreshold) return false
        return matchesKeywords(post, criteria)
    }

    /**
     * Identifies circulars genuinely requiring human review because vacancy count is
     * missing/unspecified OR the application deadline could not be parsed.
     */
    fun isManualCheck(post: FilterablePost, criteria: FilterCriteria): Boolean {
        val needsReview = post.parsedVacancy == null || post.deadlineAt == null
        if (!needsReview) return false
        return matchesKeywords(post, criteria)
    }
}
