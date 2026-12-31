package com.getajob.tracker.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class DailyDigestState(
    val dateKey: String,
    val newPostIds: Set<String>,
    val lastNotifiedHash: String?,
    val lastScanStatus: String,
    val updatedAt: Long
)

data class DailyDigestDecision(
    val nextState: DailyDigestState,
    val shouldNotify: Boolean,
    val digestHash: String,
    val newCountToday: Int
)

/**
 * Deterministic daily new-post digest accounting strictly anchored to Asia/Dhaka calendar date.
 * - Counts genuinely new posts discovered across multiple scans on the same Dhaka day.
 * - Resets naturally when the Dhaka date rolls over past midnight (no brittle midnight alarm).
 * - Never zeroes out or hides failures when a scan fails.
 * - Suppresses duplicate notifications for an identical digest hash.
 */
object DailyDigestCalculator {

    val DHAKA_ZONE: ZoneId = ZoneId.of("Asia/Dhaka")
    private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE
    private val json = Json { ignoreUnknownKeys = true }

    fun dateKey(epochMillis: Long): String =
        Instant.ofEpochMilli(epochMillis).atZone(DHAKA_ZONE).toLocalDate().format(DATE_FMT)

    /**
     * Exact milliseconds remaining until the next `00:00:00` in `Asia/Dhaka` (never hardcoded UTC offset).
     */
    fun millisUntilNextDhakaMidnight(nowEpochMillis: Long): Long {
        val nowZdt = Instant.ofEpochMilli(nowEpochMillis).atZone(DHAKA_ZONE)
        val nextMidnight = nowZdt.toLocalDate().plusDays(1).atStartOfDay(DHAKA_ZONE).toInstant().toEpochMilli()
        return (nextMidnight - nowEpochMillis).coerceAtLeast(1_000L)
    }

    fun encodeIds(ids: Set<String>): String =
        json.encodeToString(ListSerializer(String.serializer()), ids.sorted())

    fun decodeIds(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), raw).toSet()
        }.getOrDefault(emptySet())
    }

    fun computeHash(dateKey: String, postIds: Set<String>, status: String): String {
        val sorted = postIds.sorted().joinToString(",")
        return "$dateKey|$status|${postIds.size}|${sorted.hashCode()}"
    }

    fun applyScanSuccess(
        previous: DailyDigestState?,
        nowEpochMillis: Long,
        newlyDiscoveredQualifyingIds: Collection<String>,
        isBaselineScan: Boolean,
        notifyEvenWhenZero: Boolean = false
    ): DailyDigestDecision {
        val today = dateKey(nowEpochMillis)
        val sameDayIds = if (previous != null && previous.dateKey == today) {
            previous.newPostIds
        } else {
            emptySet()
        }
        val mergedIds = if (isBaselineScan) sameDayIds else sameDayIds + newlyDiscoveredQualifyingIds
        val hash = computeHash(today, mergedIds, "SUCCESS")
        val prevHash = if (previous != null && previous.dateKey == today) previous.lastNotifiedHash else null
        val shouldNotify = !isBaselineScan &&
            hash != prevHash &&
            (newlyDiscoveredQualifyingIds.isNotEmpty() || (notifyEvenWhenZero && mergedIds.isEmpty()))

        val next = DailyDigestState(
            dateKey = today,
            newPostIds = mergedIds,
            lastNotifiedHash = if (shouldNotify) hash else prevHash,
            lastScanStatus = "SUCCESS",
            updatedAt = nowEpochMillis
        )
        return DailyDigestDecision(
            nextState = next,
            shouldNotify = shouldNotify,
            digestHash = hash,
            newCountToday = mergedIds.size
        )
    }

    fun applyScanFailure(
        previous: DailyDigestState?,
        nowEpochMillis: Long,
        errorStatus: String
    ): DailyDigestState {
        val today = dateKey(nowEpochMillis)
        val sameDayIds = if (previous != null && previous.dateKey == today) previous.newPostIds else emptySet()
        val prevHash = if (previous != null && previous.dateKey == today) previous.lastNotifiedHash else null
        return DailyDigestState(
            dateKey = today,
            newPostIds = sameDayIds,
            lastNotifiedHash = prevHash,
            lastScanStatus = errorStatus,
            updatedAt = nowEpochMillis
        )
    }
}
