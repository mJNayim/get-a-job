package com.getajob.tracker.domain

import com.getajob.tracker.data.local.PendingDeletionEntity

data class SmsAutoMatchSelection(
    val selectedPostId: String?,
    val missingExactMatchHint: String? = null,
    val isBlockedByPendingDeletion: Boolean = false,
    val blockedPendingPostId: String? = null
)

/**
 * Pure-JVM auto-selection policy for pasted/shared Teletalk SMS messages.
 *
 * Guarantees:
 * - When an SMS contains explicit organization AND post-title hints, ONLY auto-selects an
 *   exact normalized org+post match (`isExactMatch == true`). NEVER silently auto-selects a
 *   partial sibling or different-org post (e.g., after the exact recruitment was deleted!).
 * - When the matching recruitment is currently pending Google Drive cleanup, blocks matching
 *   immediately with an honest message and NEVER exposes wrong or conflicting candidates.
 * - Never includes applicant names, User IDs, passwords, or raw SMS text in any hint.
 */
object SmsAutoMatchPolicy {

    const val PENDING_DELETION_BLOCK_MESSAGE =
        "This recruitment is currently pending Google Drive cleanup. Wait for cleanup to finish, refresh Jobs, then paste again."

    fun resolve(
        parsed: ParsedSmsCredential,
        matches: List<JobMatchCandidate>,
        activePendingDeletions: List<PendingDeletionEntity> = emptyList(),
        targetPostIdHint: String? = null
    ): SmsAutoMatchSelection {
        // Stable identity check FIRST when a specific post ID is known (e.g. from Job Detail or candidate).
        if (!targetPostIdHint.isNullOrBlank()) {
            val idMatch = activePendingDeletions.firstOrNull { entry ->
                entry.status != PendingDeletionEntity.STATUS_COMPLETED &&
                    entry.postPrimaryId == targetPostIdHint
            }
            if (idMatch != null) {
                return SmsAutoMatchSelection(
                    selectedPostId = null,
                    missingExactMatchHint = PENDING_DELETION_BLOCK_MESSAGE,
                    isBlockedByPendingDeletion = true,
                    blockedPendingPostId = idMatch.postPrimaryId
                )
            }
        }

        val eligibleMatches = matches.filterNot { it.hasOrgConflict }
        val best = eligibleMatches.firstOrNull()
        val hasExplicitOrg = !parsed.orgHint.isNullOrBlank()
        val hasExplicitPost = !parsed.postTitleHint.isNullOrBlank()

        if (best != null && best.isExactMatch) {
            val pendingForExact = activePendingDeletions.firstOrNull { entry ->
                entry.status != PendingDeletionEntity.STATUS_COMPLETED &&
                    entry.postPrimaryId == best.post.postPrimaryId
            }
            if (pendingForExact != null) {
                return SmsAutoMatchSelection(
                    selectedPostId = null,
                    missingExactMatchHint = PENDING_DELETION_BLOCK_MESSAGE,
                    isBlockedByPendingDeletion = true,
                    blockedPendingPostId = pendingForExact.postPrimaryId
                )
            }
            return SmsAutoMatchSelection(selectedPostId = best.post.postPrimaryId)
        }

        if (hasExplicitOrg && hasExplicitPost) {
            val matchingPending = findMatchingPendingDeletion(parsed, activePendingDeletions)
            if (matchingPending != null) {
                return SmsAutoMatchSelection(
                    selectedPostId = null,
                    missingExactMatchHint = PENDING_DELETION_BLOCK_MESSAGE,
                    isBlockedByPendingDeletion = true,
                    blockedPendingPostId = matchingPending.postPrimaryId
                )
            }
            val onlyConflicting = eligibleMatches.isEmpty() && matches.isNotEmpty()
            val hint = when {
                onlyConflicting ->
                    "No matching organization found in your Jobs list (remaining matches belong to different organizations). If it was deleted, refresh Jobs to reload it."
                else ->
                    "No exact match found in your Jobs list. If it was deleted, refresh Jobs to reload it, or select a post manually."
            }
            return SmsAutoMatchSelection(
                selectedPostId = null,
                missingExactMatchHint = hint
            )
        }

        val fallbackId = when {
            eligibleMatches.size == 1 && best != null && best.score >= 60 &&
                best.matchTier !in setOf(MatchTier.ORG_CONFLICT, MatchTier.ORG_ONLY) ->
                best.post.postPrimaryId
            best != null && best.score >= 80 &&
                best.matchTier !in setOf(MatchTier.ORG_CONFLICT, MatchTier.ORG_ONLY) &&
                (eligibleMatches.getOrNull(1)?.score ?: 0) + 10 <= best.score ->
                best.post.postPrimaryId
            else -> null
        }
        return SmsAutoMatchSelection(selectedPostId = fallbackId)
    }

    internal fun findMatchingPendingDeletion(
        parsed: ParsedSmsCredential,
        pending: List<PendingDeletionEntity>
    ): PendingDeletionEntity? {
        if (pending.isEmpty()) return null
        val orgHint = parsed.orgHint?.trim().orEmpty()
        val postCanon = RecruitmentMatcher.normalizePostTitle(parsed.postTitleHint)
        if (orgHint.length < 2 || postCanon.length < 3) return null

        return pending.firstOrNull { entry ->
            if (entry.status == PendingDeletionEntity.STATUS_COMPLETED) return@firstOrNull false
            val orgMatch = OrganizationIdentityResolver.matchesOrganization(
                orgHint = orgHint,
                candidateShortName = null,
                candidateOrgName = entry.orgName,
                portalHost = parsed.portalHost
            )
            val entryPostCanon = RecruitmentMatcher.normalizePostTitle(entry.postTitle)
            val postMatch = entryPostCanon == postCanon
            orgMatch && postMatch
        }
    }
}
