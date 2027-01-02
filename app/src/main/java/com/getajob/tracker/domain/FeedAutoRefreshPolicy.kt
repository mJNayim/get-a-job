package com.getajob.tracker.domain

/**
 * Pure-JVM policy controlling automatic job feed refreshes on app launch and foreground resume.
 *
 * Design guarantees:
 * - Completely independent of notification permission (denied/revoked/not-requested NEVER blocks refresh).
 * - Prevents duplicate concurrent scans.
 * - Throttles repeated launches/resumes (`MIN_SUCCESS_INTERVAL_MS = 15 min`, `MIN_ATTEMPT_INTERVAL_MS = 60 s`).
 * - Skips offline attempts without blocking the UI and requests a single retry when connectivity returns.
 */
object FeedAutoRefreshPolicy {
    const val MIN_SUCCESS_INTERVAL_MS = 15L * 60L * 1000L
    const val MIN_ATTEMPT_INTERVAL_MS = 60L * 1000L

    enum class Decision {
        REFRESH_NOW,
        SKIP_ALREADY_SCANNING,
        SKIP_RECENTLY_REFRESHED,
        SKIP_RETRY_COOLDOWN,
        DEFER_OFFLINE
    }

    fun evaluate(
        nowEpochMillis: Long,
        lastSuccessfulScanMillis: Long?,
        lastAttemptMillis: Long?,
        isCurrentlyScanning: Boolean,
        isOnline: Boolean
    ): Decision {
        if (isCurrentlyScanning) return Decision.SKIP_ALREADY_SCANNING
        if (!isOnline) return Decision.DEFER_OFFLINE
        if (lastSuccessfulScanMillis != null &&
            nowEpochMillis >= lastSuccessfulScanMillis &&
            (nowEpochMillis - lastSuccessfulScanMillis) < MIN_SUCCESS_INTERVAL_MS
        ) {
            return Decision.SKIP_RECENTLY_REFRESHED
        }
        if (lastAttemptMillis != null &&
            nowEpochMillis >= lastAttemptMillis &&
            (nowEpochMillis - lastAttemptMillis) < MIN_ATTEMPT_INTERVAL_MS
        ) {
            return Decision.SKIP_RETRY_COOLDOWN
        }
        return Decision.REFRESH_NOW
    }

    fun shouldRetryOnConnectivityRestored(
        pendingRetryWhenOnline: Boolean,
        isOnline: Boolean,
        isCurrentlyScanning: Boolean,
        nowEpochMillis: Long,
        lastSuccessfulScanMillis: Long?,
        lastAttemptMillis: Long?
    ): Boolean {
        if (!pendingRetryWhenOnline) return false
        return evaluate(
            nowEpochMillis = nowEpochMillis,
            lastSuccessfulScanMillis = lastSuccessfulScanMillis,
            lastAttemptMillis = lastAttemptMillis,
            isCurrentlyScanning = isCurrentlyScanning,
            isOnline = isOnline
        ) == Decision.REFRESH_NOW
    }
}
