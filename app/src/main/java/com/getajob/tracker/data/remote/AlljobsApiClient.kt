package com.getajob.tracker.data.remote

import com.getajob.tracker.domain.DateTimeParser
import com.getajob.tracker.domain.IncomingJobPost
import com.getajob.tracker.domain.VacancyParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class AlljobsApiException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class HttpError(val code: Int, message: String) : AlljobsApiException(message)
    class InvalidResponse(message: String, cause: Throwable? = null) : AlljobsApiException(message, cause)
}

/**
 * Live Alljobs client built from verified docs/API_SCHEMA.md.
 * - Paginates fixed 20 items/page with hard safety cap of 50 pages.
 * - Does NOT call public-details during daily scans.
 * - Guards against the server's HTTP 200 plain-text "404 Not Found!" quirk.
 */
class AlljobsApiClient(
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
    private val baseApiUrl: String = DEFAULT_BASE_API_URL,
    private val maxPages: Int = MAX_PAGES
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        explicitNulls = false
    }

    suspend fun fetchAllPublishedGovtJobs(): List<IncomingJobPost> = withContext(Dispatchers.IO) {
        val collected = LinkedHashMap<String, IncomingJobPost>()
        var expectedCount: Int? = null

        for (page in 1..maxPages) {
            val response = fetchSearchPage(page)
            if (expectedCount == null && response.count > 0) {
                expectedCount = response.count
            }

            if (response.govtJobs.isEmpty()) {
                break
            }

            var addedThisPage = 0
            for (dto in response.govtJobs) {
                val mapped = dto.toDomain()
                if (collected.putIfAbsent(mapped.postPrimaryId, mapped) == null) {
                    addedThisPage++
                }
            }

            if (addedThisPage == 0) {
                break
            }

            if (expectedCount != null && collected.size >= expectedCount) {
                break
            }
        }

        collected.values.toList()
    }

    /**
     * Narrow, bounded keyword search reusing the verified published-jobs endpoint.
     * Used exclusively for deliberate SMS recruitment recovery so a missing public circular
     * can be restored without fetching the entire catalog.
     */
    suspend fun searchPublishedGovtJobs(
        keyword: String,
        maxPages: Int = DEFAULT_RECOVERY_MAX_PAGES
    ): List<IncomingJobPost> = withContext(Dispatchers.IO) {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val collected = LinkedHashMap<String, IncomingJobPost>()
        var expectedCount: Int? = null

        for (page in 1..maxPages.coerceIn(1, MAX_PAGES)) {
            val response = fetchSearchPage(page = page, searchKeyword = trimmed)
            if (expectedCount == null && response.count > 0) {
                expectedCount = response.count
            }
            if (response.govtJobs.isEmpty()) break

            var addedThisPage = 0
            for (dto in response.govtJobs) {
                val mapped = dto.toDomain()
                if (collected.putIfAbsent(mapped.postPrimaryId, mapped) == null) {
                    addedThisPage++
                }
            }
            if (addedThisPage == 0) break
            if (expectedCount != null && collected.size >= expectedCount) break
        }
        collected.values.toList()
    }

    suspend fun fetchSearchPage(page: Int, searchKeyword: String = ""): PublishedJobsSearchResponseDto =
        withContext(Dispatchers.IO) {
            val url = "${baseApiUrl.trimEnd('/')}/published-jobs/search".toHttpUrl().newBuilder()
                .addQueryParameter("searchKeyword", searchKeyword)
                .addQueryParameter("page", page.toString())
                .build()

            val body = executeJsonGet(url.toString())
            val parsed = try {
                json.decodeFromString(PublishedJobsSearchResponseDto.serializer(), body)
            } catch (e: SerializationException) {
                throw AlljobsApiException.InvalidResponse(
                    "Unexpected non-schema response from search endpoint (page=$page)",
                    e
                )
            }

            if (parsed.statusCode != 200 || !parsed.status.equals("success", ignoreCase = true)) {
                throw AlljobsApiException.InvalidResponse(
                    "Search API envelope error: status=${parsed.status}, statusCode=${parsed.statusCode}"
                )
            }

            parsed
        }

    /**
     * On-demand public job details (circular PDF, advertisement_no, admit card, notice, result).
     * Intentionally NOT called during daily scans.
     */
    suspend fun fetchPublicDetails(jobPrimaryId: Long): PublicJobDetailsDto =
        withContext(Dispatchers.IO) {
            val url = "${baseApiUrl.trimEnd('/')}/govt-jobs/public-details".toHttpUrl().newBuilder()
                .addQueryParameter("id", jobPrimaryId.toString())
                .build()

            val body = executeJsonGet(url.toString())
            val parsed = try {
                json.decodeFromString(PublicJobDetailsResponseDto.serializer(), body)
            } catch (e: SerializationException) {
                throw AlljobsApiException.InvalidResponse(
                    "Unexpected non-schema response from public-details endpoint (id=$jobPrimaryId)",
                    e
                )
            }

            if (parsed.statusCode != 200 || !parsed.status.equals("success", ignoreCase = true) || parsed.details == null) {
                throw AlljobsApiException.InvalidResponse(
                    "Detail API envelope error: status=${parsed.status}, statusCode=${parsed.statusCode}"
                )
            }

            parsed.details
        }

    private fun executeJsonGet(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body.string()
            if (!response.isSuccessful) {
                throw AlljobsApiException.HttpError(
                    response.code,
                    "HTTP ${response.code} from Alljobs API"
                )
            }

            val contentType = response.header("Content-Type").orEmpty()
            val looksLikePlainNotFound = rawBody.trim().startsWith("404 Not Found", ignoreCase = true)
            if (looksLikePlainNotFound) {
                throw AlljobsApiException.InvalidResponse(
                    "Server returned HTTP 200 with plain-text 404 body"
                )
            }
            if (contentType.isNotEmpty() && !contentType.contains("json", ignoreCase = true)) {
                throw AlljobsApiException.InvalidResponse(
                    "Expected JSON Content-Type but received '$contentType'"
                )
            }
            if (!rawBody.trimStart().startsWith("{")) {
                throw AlljobsApiException.InvalidResponse(
                    "Expected JSON object payload from Alljobs API"
                )
            }
            return rawBody
        }
    }

    private fun GovtJobListItemDto.toDomain(): IncomingJobPost {
        val rawVacancy = vacancy?.trim().orEmpty()
        val trimmedOrg = orgName.trim()
        val trimmedShort = shortName?.trim()?.takeIf { it.isNotEmpty() }
            ?: shortCode?.trim()?.takeIf { it.isNotEmpty() }
            ?: trimmedOrg
        return IncomingJobPost(
            postPrimaryId = jobPrimaryId.toString(),
            circularId = null,
            orgName = trimmedOrg,
            shortName = trimmedShort,
            postTitle = jobTitle.trim(),
            postTitleBn = jobTitleBn?.trim()?.takeIf { it.isNotEmpty() },
            rawVacancyText = rawVacancy,
            parsedVacancy = VacancyParser.parse(rawVacancy, vacancyNotSpecific),
            applicationUrl = applicationSiteUrl?.trim()?.takeIf { it.isNotEmpty() },
            circularPdfUrl = null,
            publishedAt = DateTimeParser.parseIsoToEpochMillis(publishedDate),
            deadlineAt = DateTimeParser.parseIsoToEpochMillis(deadlineDate)
        )
    }

    companion object {
        const val DEFAULT_BASE_API_URL = "https://alljobs.teletalk.com.bd/api/v1"
        const val MAX_PAGES = 50
        const val DEFAULT_RECOVERY_MAX_PAGES = 3

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
