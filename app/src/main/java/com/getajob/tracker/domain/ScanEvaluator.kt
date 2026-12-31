package com.getajob.tracker.domain

data class IncomingJobPost(
    val postPrimaryId: String,
    val circularId: String?,
    val orgName: String,
    val shortName: String,
    val postTitle: String,
    val postTitleBn: String?,
    val rawVacancyText: String,
    val parsedVacancy: Int?,
    val applicationUrl: String?,
    val circularPdfUrl: String?,
    val publishedAt: Long?,
    val deadlineAt: Long?
)

data class ExistingJobSnapshot(
    val postPrimaryId: String,
    val deadlineAt: Long?,
    val status: ApplicationStatus,
    val isDismissed: Boolean
)

data class ScanEvaluationResult(
    val isBaselineScan: Boolean,
    val deduplicatedPosts: List<IncomingJobPost>,
    val newPosts: List<IncomingJobPost>,
    val qualifyingNewPosts: List<IncomingJobPost>,
    val extendedDeadlinePosts: List<IncomingJobPost>,
    val baselineQualifyingCount: Int
)

/**
 * Pure deduplication, baseline-scan suppression, and deadline-extension detector.
 */
object ScanEvaluator {

    fun evaluate(
        fetched: List<IncomingJobPost>,
        existingById: Map<String, ExistingJobSnapshot>,
        criteria: FilterCriteria
    ): ScanEvaluationResult {
        val deduplicated = fetched.distinctBy { it.postPrimaryId }
        val isBaseline = existingById.isEmpty()

        if (isBaseline) {
            val qualifyingCount = deduplicated.count { post ->
                JobFilterEngine.qualifiesForAlert(
                    FilterablePost(post.postTitle, post.postTitleBn, post.orgName, post.parsedVacancy),
                    criteria
                )
            }
            return ScanEvaluationResult(
                isBaselineScan = true,
                deduplicatedPosts = deduplicated,
                newPosts = deduplicated,
                qualifyingNewPosts = emptyList(),
                extendedDeadlinePosts = emptyList(),
                baselineQualifyingCount = qualifyingCount
            )
        }

        val newPosts = mutableListOf<IncomingJobPost>()
        val qualifyingNew = mutableListOf<IncomingJobPost>()
        val extended = mutableListOf<IncomingJobPost>()

        for (post in deduplicated) {
            val existing = existingById[post.postPrimaryId]
            if (existing == null) {
                newPosts.add(post)
                if (JobFilterEngine.qualifiesForAlert(
                        FilterablePost(post.postTitle, post.postTitleBn, post.orgName, post.parsedVacancy),
                        criteria
                    )
                ) {
                    qualifyingNew.add(post)
                }
            } else {
                val oldDeadline = existing.deadlineAt
                val newDeadline = post.deadlineAt
                val isTracked = existing.status != ApplicationStatus.ARCHIVED && !existing.isDismissed
                if (isTracked && oldDeadline != null && newDeadline != null && newDeadline > oldDeadline) {
                    extended.add(post)
                }
            }
        }

        return ScanEvaluationResult(
            isBaselineScan = false,
            deduplicatedPosts = deduplicated,
            newPosts = newPosts,
            qualifyingNewPosts = qualifyingNew,
            extendedDeadlinePosts = extended,
            baselineQualifyingCount = 0
        )
    }
}
