package com.getajob.tracker.data.remote

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.IncomingJobPost
import com.getajob.tracker.domain.MatchTier
import com.getajob.tracker.domain.ParsedSmsCredential
import com.getajob.tracker.domain.RecruitmentMatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

sealed class SmsRecoveryLookupResult {
    data class Recovered(
        val recoveredPostIds: List<String>,
        val alreadyExistingIds: List<String> = emptyList()
    ) : SmsRecoveryLookupResult()

    data class NotFound(val reason: String = "No matching recruitment found on Alljobs.") : SmsRecoveryLookupResult()

    data class BlockedByPendingDeletion(
        val reason: String = "This recruitment is currently pending Google Drive cleanup. Wait for cleanup to finish, then retry."
    ) : SmsRecoveryLookupResult()

    data class Failed(
        val message: String,
        val isRateLimited: Boolean = false,
        val isNetworkError: Boolean = false
    ) : SmsRecoveryLookupResult()
}

/**
 * Targeted, safe public recruitment recovery service invoked ONLY when an explicit
 * SMS organization + post title has no exact match in the local database.
 *
 * Guarantees:
 * - Never substitutes a conflicting or unrelated organization's recruitment.
 * - Never restores deleted credentials, documents, Drive folder IDs, or pending deletions.
 * - Never restores a recruitment whose Drive deletion is still active (`PENDING`/`PARTIAL`).
 * - Deduplicates concurrent in-flight recovery lookups for the same normalized org+post key.
 * - Never logs SMS contents, applicant names, User IDs, or passwords.
 */
class SmsRecruitmentRecoveryService(
    private val ops: Ops
) {
    constructor(jobRepository: JobRepository) : this(
        ops = object : Ops {
            override suspend fun searchPublishedJobs(keyword: String): List<IncomingJobPost> =
                jobRepository.searchPublishedGovtJobs(keyword)

            override suspend fun persistRecoveredPublicPosts(
                candidates: List<IncomingJobPost>
            ): JobRepository.RecoveryPersistResult =
                jobRepository.recoverPublicRecruitmentForSms(candidates)
        }
    )

    interface Ops {
        suspend fun searchPublishedJobs(keyword: String): List<IncomingJobPost>
        suspend fun persistRecoveredPublicPosts(candidates: List<IncomingJobPost>): JobRepository.RecoveryPersistResult
    }

    private val inFlightMutex = Mutex()
    private val inFlight = HashMap<String, CompletableDeferred<SmsRecoveryLookupResult>>()

    suspend fun recover(
        parsed: ParsedSmsCredential,
        rawText: String
    ): SmsRecoveryLookupResult {
        val orgHint = parsed.orgHint?.trim().orEmpty()
        val postHint = parsed.postTitleHint?.trim().orEmpty()
        if (orgHint.length < 2 || postHint.length < 3) {
            return SmsRecoveryLookupResult.NotFound()
        }

        val key = "${RecruitmentMatcher.normalizePhrase(orgHint)}|${RecruitmentMatcher.normalizePhrase(postHint)}"
        val (deferred, isLeader) = inFlightMutex.withLock {
            val existing = inFlight[key]
            if (existing != null) {
                existing to false
            } else {
                val created = CompletableDeferred<SmsRecoveryLookupResult>()
                inFlight[key] = created
                created to true
            }
        }

        if (!isLeader) {
            return deferred.await()
        }

        return try {
            val result = performLookupAndValidate(parsed, rawText, orgHint, postHint)
            deferred.complete(result)
            result
        } catch (cancel: CancellationException) {
            deferred.cancel(cancel)
            throw cancel
        } catch (e: Exception) {
            val mapped = mapFailure(e)
            deferred.complete(mapped)
            mapped
        } finally {
            inFlightMutex.withLock {
                if (inFlight[key] === deferred) {
                    inFlight.remove(key)
                }
            }
        }
    }

    private suspend fun performLookupAndValidate(
        parsed: ParsedSmsCredential,
        rawText: String,
        orgHint: String,
        postHint: String
    ): SmsRecoveryLookupResult {
        val fetchedPrimary = ops.searchPublishedJobs(orgHint)
        var validated = filterValidatedMatches(parsed, rawText, fetchedPrimary)

        // Fallback search by post title ONLY when the org-keyword search yielded zero validated org+post matches.
        // Every returned candidate still undergoes identical strict canonical organization validation!
        if (validated.isEmpty() && !postHint.equals(orgHint, ignoreCase = true)) {
            val fetchedFallback = ops.searchPublishedJobs(postHint)
            validated = filterValidatedMatches(parsed, rawText, fetchedFallback)
        }

        if (validated.isEmpty()) {
            return SmsRecoveryLookupResult.NotFound()
        }

        val persistRes = ops.persistRecoveredPublicPosts(validated)
        return when {
            persistRes.insertedIds.isNotEmpty() || persistRes.alreadyExistingIds.isNotEmpty() ->
                SmsRecoveryLookupResult.Recovered(
                    recoveredPostIds = persistRes.insertedIds,
                    alreadyExistingIds = persistRes.alreadyExistingIds
                )
            persistRes.blockedPendingIds.isNotEmpty() ->
                SmsRecoveryLookupResult.BlockedByPendingDeletion()
            else ->
                SmsRecoveryLookupResult.NotFound()
        }
    }

    private fun filterValidatedMatches(
        parsed: ParsedSmsCredential,
        rawText: String,
        fetched: List<IncomingJobPost>
    ): List<IncomingJobPost> {
        val validPublic = fetched
            .distinctBy { it.postPrimaryId }
            .filter { post ->
                val idLong = post.postPrimaryId.toLongOrNull()
                idLong != null &&
                    idLong > 0L &&
                    post.orgName.isNotBlank() &&
                    post.postTitle.isNotBlank()
            }
        if (validPublic.isEmpty()) return emptyList()

        val tempEntities = validPublic.map { it.toValidationEntity() }
        val byId = validPublic.associateBy { it.postPrimaryId }

        val ranked = RecruitmentMatcher.match(
            input = RecruitmentMatcher.MatchInput(
                rawText = rawText,
                orgHint = parsed.orgHint,
                postTitleHint = parsed.postTitleHint,
                portalHost = parsed.portalHost,
                memoOrCircularId = parsed.referenceHint,
                userId = parsed.userId,
                limit = RecruitmentMatcher.DEFAULT_LIMIT
            ),
            candidates = tempEntities
        )

        return ranked.mapNotNull { candidate ->
            val acceptable = !candidate.hasOrgConflict &&
                candidate.orgConfidencePercent >= MIN_ORG_CONFIDENCE &&
                candidate.postConfidencePercent >= MIN_POST_CONFIDENCE &&
                candidate.matchTier in ACCEPTED_TIERS
            if (acceptable) byId[candidate.post.postPrimaryId] else null
        }
    }

    private fun IncomingJobPost.toValidationEntity(): JobPostEntity = JobPostEntity(
        postPrimaryId = postPrimaryId,
        circularId = circularId,
        orgName = orgName,
        shortName = shortName,
        postTitle = postTitle,
        postTitleBn = postTitleBn,
        rawVacancyText = rawVacancyText,
        parsedVacancy = parsedVacancy,
        applicationUrl = applicationUrl,
        circularPdfUrl = circularPdfUrl,
        publishedAt = publishedAt,
        deadlineAt = deadlineAt,
        firstSeenAt = 0L,
        status = ApplicationStatus.DISCOVERED
    )

    private fun mapFailure(error: Exception): SmsRecoveryLookupResult.Failed = when (error) {
        is AlljobsApiException.HttpError -> when (error.code) {
            429 -> SmsRecoveryLookupResult.Failed(
                message = "Alljobs is temporarily busy (rate limited). Please retry in a moment.",
                isRateLimited = true
            )
            else -> SmsRecoveryLookupResult.Failed(
                message = "Could not reach Alljobs (HTTP ${error.code}). You can retry below."
            )
        }
        is AlljobsApiException.InvalidResponse -> SmsRecoveryLookupResult.Failed(
            message = "Received an unexpected response from Alljobs. Please retry."
        )
        is IOException -> SmsRecoveryLookupResult.Failed(
            message = "Offline or connection problem while finding this recruitment. Check internet and retry.",
            isNetworkError = true
        )
        else -> SmsRecoveryLookupResult.Failed(
            message = "Could not look up this recruitment right now. You can retry below."
        )
    }

    companion object {
        const val MIN_ORG_CONFIDENCE = 85
        const val MIN_POST_CONFIDENCE = 80
        private val ACCEPTED_TIERS = setOf(
            MatchTier.EXACT_ORG_AND_POST,
            MatchTier.EXACT_POST_STRONG_ORG
        )
    }
}
