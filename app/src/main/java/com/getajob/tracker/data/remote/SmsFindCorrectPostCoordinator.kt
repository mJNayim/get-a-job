package com.getajob.tracker.data.remote

import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.JobMatchCandidate
import com.getajob.tracker.domain.MatchTier
import com.getajob.tracker.domain.ParsedSmsCredential
import com.getajob.tracker.domain.SmsAutoMatchPolicy
import com.getajob.tracker.domain.SmsPasswordParser

sealed class FindCorrectPostResult {
    data class ExactMatch(
        val candidate: JobMatchCandidate,
        val allCandidates: List<JobMatchCandidate>,
        val existingCredential: JobCredentialEntity?,
        val recoveredFromAlljobs: Boolean
    ) : FindCorrectPostResult()

    data class MultipleMatches(
        val candidates: List<JobMatchCandidate>,
        val existingCredentialsByPostId: Map<String, JobCredentialEntity>,
        val reason: String,
        val recoveredFromAlljobs: Boolean
    ) : FindCorrectPostResult()

    data class BlockedByPendingDeletion(val reason: String) : FindCorrectPostResult()

    data class NoValidMatch(val reason: String) : FindCorrectPostResult()

    data class Failed(
        val reason: String,
        val isNetworkError: Boolean = false,
        val isRateLimited: Boolean = false
    ) : FindCorrectPostResult()
}

/**
 * Shared coordinator for the explicit "Find correct post" action across both
 * Job Detail (`SmsPasteRecoveryDialog`) and Documents (`SmsCredentialReviewDialog`).
 *
 * Guarantees:
 * - Reuses already parsed SMS data without requiring re-paste.
 * - Searches local visible recruitments first using canonical org + post identity.
 * - Excludes explicit organization conflicts (`hasOrgConflict`) so body-text similarity
 *   can never override a mismatched organization.
 * - Never selects an organization-only or partial match.
 * - Falls back to [SmsRecruitmentRecoveryService] only when no exact local match exists
 *   and no active pending Drive deletion blocks recovery.
 * - Never modifies the currently open recruitment or saves credentials automatically.
 * - Never logs SMS contents, applicant names, User IDs, or passwords.
 */
class SmsFindCorrectPostCoordinator(
    private val ops: Ops,
    private val recoveryService: SmsRecruitmentRecoveryService
) {
    constructor(
        jobRepository: JobRepository,
        recoveryService: SmsRecruitmentRecoveryService = SmsRecruitmentRecoveryService(jobRepository)
    ) : this(
        ops = object : Ops {
            override suspend fun getVisibleJobsSnapshot(): List<JobPostEntity> =
                jobRepository.getVisibleJobsSnapshot()

            override suspend fun getKnownUserIdsByPost(): Map<String, String> =
                runCatching { jobRepository.getKnownUserIdsByPost() }.getOrDefault(emptyMap())

            override suspend fun getActivePendingDeletionsSnapshot(): List<PendingDeletionEntity> =
                runCatching { jobRepository.getActivePendingDeletionsSnapshot() }.getOrDefault(emptyList())

            override suspend fun getVisibleCredentialByPostId(postPrimaryId: String): JobCredentialEntity? =
                jobRepository.getVisibleCredentialByPostId(postPrimaryId)
        },
        recoveryService = recoveryService
    )

    interface Ops {
        suspend fun getVisibleJobsSnapshot(): List<JobPostEntity>
        suspend fun getKnownUserIdsByPost(): Map<String, String>
        suspend fun getActivePendingDeletionsSnapshot(): List<PendingDeletionEntity>
        suspend fun getVisibleCredentialByPostId(postPrimaryId: String): JobCredentialEntity?
    }

    suspend fun findCorrectPost(
        parsed: ParsedSmsCredential,
        rawText: String,
        currentPostId: String? = null
    ): FindCorrectPostResult {
        val orgHint = parsed.orgHint?.trim().orEmpty()
        val postHint = parsed.postTitleHint?.trim().orEmpty()
        if (orgHint.length < 2 && postHint.length < 3) {
            return FindCorrectPostResult.NoValidMatch(
                "This SMS does not include enough organization and post details to find a matching recruitment."
            )
        }

        val localMatches = matchLocal(parsed, rawText)
        val localResult = evaluateCandidates(
            parsed = parsed,
            candidates = localMatches,
            currentPostId = currentPostId,
            recoveredFromAlljobs = false
        )
        if (localResult != null) return localResult

        // Check if an active pending Drive cleanup blocks recovery before hitting the network.
        val activePending = ops.getActivePendingDeletionsSnapshot()
        val policyCheck = SmsAutoMatchPolicy.resolve(parsed, localMatches, activePending)
        if (policyCheck.isBlockedByPendingDeletion) {
            return FindCorrectPostResult.BlockedByPendingDeletion(
                SmsAutoMatchPolicy.PENDING_DELETION_BLOCK_MESSAGE
            )
        }

        if (orgHint.length < 2 || postHint.length < 3) {
            return FindCorrectPostResult.NoValidMatch(
                buildNoMatchExplanation(parsed, localMatches)
            )
        }

        return when (val recovery = recoveryService.recover(parsed, rawText)) {
            is SmsRecoveryLookupResult.Recovered -> {
                val refreshedMatches = matchLocal(parsed, rawText)
                evaluateCandidates(
                    parsed = parsed,
                    candidates = refreshedMatches,
                    currentPostId = currentPostId,
                    recoveredFromAlljobs = true
                ) ?: FindCorrectPostResult.NoValidMatch(
                    buildNoMatchExplanation(parsed, refreshedMatches)
                )
            }
            is SmsRecoveryLookupResult.BlockedByPendingDeletion ->
                FindCorrectPostResult.BlockedByPendingDeletion(recovery.reason)
            is SmsRecoveryLookupResult.NotFound ->
                FindCorrectPostResult.NoValidMatch(buildNoMatchExplanation(parsed, localMatches))
            is SmsRecoveryLookupResult.Failed ->
                FindCorrectPostResult.Failed(
                    reason = recovery.message,
                    isNetworkError = recovery.isNetworkError,
                    isRateLimited = recovery.isRateLimited
                )
        }
    }

    private suspend fun matchLocal(
        parsed: ParsedSmsCredential,
        rawText: String
    ): List<JobMatchCandidate> {
        val jobs = ops.getVisibleJobsSnapshot()
        if (jobs.isEmpty()) return emptyList()
        val knownUserIds = ops.getKnownUserIdsByPost()
        return SmsPasswordParser.matchApplications(
            sms = parsed,
            rawText = rawText,
            candidates = jobs,
            knownUserIdsByPost = knownUserIds
        )
    }

    private suspend fun evaluateCandidates(
        parsed: ParsedSmsCredential,
        candidates: List<JobMatchCandidate>,
        currentPostId: String?,
        recoveredFromAlljobs: Boolean
    ): FindCorrectPostResult? {
        val valid = candidates
            .filter { candidate ->
                !candidate.hasOrgConflict &&
                    candidate.matchTier in ACCEPTED_TIERS &&
                    candidate.orgConfidencePercent >= MIN_ORG_CONFIDENCE &&
                    candidate.postConfidencePercent >= MIN_POST_CONFIDENCE &&
                    !parsed.conflictsWithJob(candidate.post)
            }
            .distinctBy { it.post.postPrimaryId }

        if (valid.isEmpty()) return null

        if (valid.size == 1) {
            val single = valid.first()
            // Avoid returning the exact same post if it genuinely conflicts (already filtered above).
            if (currentPostId != null && single.post.postPrimaryId == currentPostId && parsed.conflictsWithJob(single.post)) {
                return null
            }
            val existingCred = ops.getVisibleCredentialByPostId(single.post.postPrimaryId)
            return FindCorrectPostResult.ExactMatch(
                candidate = single,
                allCandidates = valid,
                existingCredential = existingCred,
                recoveredFromAlljobs = recoveredFromAlljobs
            )
        }

        val credsByPostId = buildMap {
            valid.forEach { c ->
                ops.getVisibleCredentialByPostId(c.post.postPrimaryId)?.let { put(c.post.postPrimaryId, it) }
            }
        }
        return FindCorrectPostResult.MultipleMatches(
            candidates = valid,
            existingCredentialsByPostId = credsByPostId,
            reason = if (recoveredFromAlljobs) {
                "Found ${valid.size} matching recruitments on Alljobs — multiple posts share this organization and title. Select the exact one before saving."
            } else {
                "Found ${valid.size} matching recruitments — multiple posts share this organization and title. Select the exact one before saving."
            },
            recoveredFromAlljobs = recoveredFromAlljobs
        )
    }

    private fun buildNoMatchExplanation(
        parsed: ParsedSmsCredential,
        candidates: List<JobMatchCandidate>
    ): String {
        val orgLabel = parsed.orgHint?.trim()?.takeIf { it.isNotBlank() }
        val postLabel = parsed.postTitleHint?.trim()?.takeIf { it.isNotBlank() }
        val hasOnlyOrgConflict = candidates.isNotEmpty() && candidates.all { it.hasOrgConflict }
        val hasOnlyPartial = candidates.any { !it.hasOrgConflict && it.matchTier !in ACCEPTED_TIERS }
        return when {
            hasOnlyOrgConflict && orgLabel != null ->
                "No valid match found for $orgLabel. Similar post titles belong to a different organization and were excluded."
            hasOnlyPartial && orgLabel != null && postLabel != null ->
                "No exact match found for $orgLabel · $postLabel. Partial or organization-only matches were not selected."
            orgLabel != null && postLabel != null ->
                "No matching recruitment found for $orgLabel · $postLabel locally or on Alljobs. Extracted SMS data is retained."
            else ->
                "No sufficiently reliable matching recruitment found. Extracted SMS data is retained."
        }
    }

    companion object {
        const val MIN_ORG_CONFIDENCE = SmsRecruitmentRecoveryService.MIN_ORG_CONFIDENCE
        const val MIN_POST_CONFIDENCE = SmsRecruitmentRecoveryService.MIN_POST_CONFIDENCE
        private val ACCEPTED_TIERS = setOf(
            MatchTier.EXACT_ORG_AND_POST,
            MatchTier.EXACT_POST_STRONG_ORG
        )

        /**
         * Returns true when [existing] stores a DIFFERENT non-blank User ID (case-insensitive)
         * or a DIFFERENT non-blank Password than [incoming].
         */
        fun hasCredentialConflict(
            existing: JobCredentialEntity?,
            incoming: ParsedSmsCredential
        ): Boolean {
            if (existing == null) return false
            val incomingUser = incoming.userId?.trim().orEmpty()
            val incomingPass = incoming.password?.trim().orEmpty()
            val existingUser = existing.userId.trim()
            val existingPass = existing.password.trim()
            val userDiffers = existingUser.isNotBlank() && incomingUser.isNotBlank() &&
                !existingUser.equals(incomingUser, ignoreCase = true)
            val passDiffers = existingPass.isNotBlank() && incomingPass.isNotBlank() &&
                existingPass != incomingPass
            return userDiffers || passDiffers
        }
    }
}
