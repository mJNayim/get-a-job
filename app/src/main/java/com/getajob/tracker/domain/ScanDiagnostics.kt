package com.getajob.tracker.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Pure-JVM structured scan diagnostics, offline recovery policy, and notification
 * eligibility/blocker classification.
 *
 * Privacy invariant: events contain strictly timestamps, booleans, counts, and fixed
 * status tokens — NEVER credentials, SMS text, applicant details, URLs, or document contents.
 */
object ScanDiagnostics {

    const val DELAYED_SCAN_THRESHOLD_MS = 5L * 60L * 1000L
    const val COMPLETED_SLOT_DEDUPE_WINDOW_MS = 5L * 60L * 1000L
    const val MAX_EVENTS = 25
    const val MAX_TRANSIENT_RETRIES = 2
    const val MAX_OFFLINE_RETRIES = 4

    const val SOURCE_SCHEDULED = "scheduled"
    const val SOURCE_EXACT_ALARM = "exact_alarm"
    const val SOURCE_MANUAL = "manual"
    const val SOURCE_RECOVERY = "recovery"
    const val SOURCE_RETRY = "retry"

    const val EVENT_ALARM_FIRED = "ALARM_FIRED"
    const val EVENT_ENQUEUED = "ENQUEUED"
    const val EVENT_PRESERVED_PENDING = "PRESERVED_PENDING"
    const val EVENT_REPLACED_SCHEDULE = "REPLACED_SCHEDULE"
    const val EVENT_RESCHEDULE_TRIGGER = "RESCHEDULE_TRIGGER"
    const val EVENT_WORKER_STARTED = "WORKER_STARTED"
    const val EVENT_WORKER_COMPLETED = "WORKER_COMPLETED"
    const val EVENT_WORKER_RETRY = "WORKER_RETRY"
    const val EVENT_WORKER_FAILED = "WORKER_FAILED"
    const val EVENT_OFFLINE_DEFERRED = "OFFLINE_DEFERRED"

    const val NOTIF_POSTED = "POSTED"
    const val NOTIF_POSTED_DEADLINE_EXTENSION = "POSTED_DEADLINE_EXTENSION"
    const val NOTIF_SKIPPED_PREF = "SKIPPED_PREF"
    const val NOTIF_SKIPPED_NO_NEW = "SKIPPED_NO_NEW"
    const val NOTIF_SKIPPED_DUPLICATE = "SKIPPED_DUPLICATE"
    const val NOTIF_SKIPPED_RUNTIME_PERMISSION = "SKIPPED_RUNTIME_PERMISSION"
    const val NOTIF_SKIPPED_APP_NOTIFS_DISABLED = "SKIPPED_APP_NOTIFS_DISABLED"
    const val NOTIF_SKIPPED_CHANNEL_DISABLED = "SKIPPED_CHANNEL_DISABLED"
    const val NOTIF_SECURITY_EXCEPTION = "SECURITY_EXCEPTION"
    const val NOTIF_RETRY_PENDING = "RETRY_PENDING"
    const val NOTIF_OFFLINE_DEFERRED = "OFFLINE_DEFERRED"
    const val NOTIF_SKIPPED_MANUAL_FAIL = "SKIPPED_MANUAL_FAIL"
    const val NOTIF_ELIGIBLE = "ELIGIBLE"

    fun computeDelayMillis(scheduledForEpochMillis: Long?, actualEpochMillis: Long): Long {
        if (scheduledForEpochMillis == null || scheduledForEpochMillis <= 0L) return 0L
        return (actualEpochMillis - scheduledForEpochMillis).coerceAtLeast(0L)
    }

    fun isDelayedScan(
        scheduledForEpochMillis: Long?,
        actualEpochMillis: Long,
        thresholdMs: Long = DELAYED_SCAN_THRESHOLD_MS
    ): Boolean = computeDelayMillis(scheduledForEpochMillis, actualEpochMillis) > thresholdMs

    /**
     * Classifies the effective execution source so delayed offline runs and retries are
     * distinguished cleanly from on-time scheduled and manual runs.
     */
    fun classifyEffectiveSource(
        baseSource: String,
        attemptCount: Int,
        scheduledForEpochMillis: Long?,
        startedAtEpochMillis: Long,
        thresholdMs: Long = DELAYED_SCAN_THRESHOLD_MS
    ): String = when {
        attemptCount > 0 -> SOURCE_RETRY
        (baseSource == SOURCE_SCHEDULED || baseSource == SOURCE_EXACT_ALARM) &&
            isDelayedScan(scheduledForEpochMillis, startedAtEpochMillis, thresholdMs) -> SOURCE_RECOVERY
        else -> baseSource
    }

    fun isScheduledFamily(source: String): Boolean =
        source == SOURCE_SCHEDULED || source == SOURCE_EXACT_ALARM || source == SOURCE_RECOVERY

    /**
     * Scheduled/recovery scans must defer immediately when validated connectivity is absent
     * rather than hanging on HTTP timeouts or polluting Scan History with bogus failure rows.
     * Manual scans proceed normally so the user receives immediate failure feedback.
     */
    fun shouldDeferForOffline(isScheduledFamily: Boolean, networkAvailable: Boolean): Boolean =
        isScheduledFamily && !networkAvailable

    /**
     * Offline deferrals allow up to 4 exponential retries (10m+20m+40m+80m = 150m total)
     * so temporary outages (such as a 57-minute disconnect) recover cleanly without looping
     * forever. Genuine HTTP/parse errors cap at 2 retries.
     */
    fun shouldRetryAttempt(isOfflineDeferral: Boolean, runAttemptCount: Int): Boolean {
        val maxRetries = if (isOfflineDeferral) MAX_OFFLINE_RETRIES else MAX_TRANSIENT_RETRIES
        return runAttemptCount < maxRetries
    }

    /**
     * Decides whether a pending overdue or active WorkManager delayed scan must be preserved
     * instead of replaced by an unrelated scheduling request (app launch, reboot, app update).
     */
    fun shouldPreservePendingDelayedWork(
        hasPendingDelayedWork: Boolean,
        isExplicitUserChange: Boolean,
        preservePendingOverdue: Boolean
    ): Boolean = hasPendingDelayedWork && !isExplicitUserChange && preservePendingOverdue

    /**
     * Decides whether `ensureScheduledIfMissing()` needs to invoke `rescheduleFromSettings()`.
     * Preserves an overdue pending delayed scan waiting for connectivity so opening the app
     * while offline cannot cancel today's pending scan and skip to tomorrow.
     */
    fun shouldEnsureReschedule(
        scanEnabled: Boolean,
        futureInPrefs: Boolean,
        activeInOs: Boolean,
        hasPendingOverdueDelayedWork: Boolean
    ): Boolean {
        if (!scanEnabled) return false
        if (hasPendingOverdueDelayedWork) return false
        return !(futureInPrefs && activeInOs)
    }

    /**
     * Prevents unnecessary duplicate execution if connectivity flickers right after a scan
     * already completed successfully for the same scheduled slot.
     */
    fun isSlotAlreadyCompleted(
        lastSuccessfulScanEpochMillis: Long?,
        slotScheduledEpochMillis: Long?,
        completedWindowMs: Long = COMPLETED_SLOT_DEDUPE_WINDOW_MS
    ): Boolean {
        if (lastSuccessfulScanEpochMillis == null || slotScheduledEpochMillis == null) return false
        return lastSuccessfulScanEpochMillis >= slotScheduledEpochMillis - completedWindowMs
    }

    /**
     * Distinguishes runtime permission denial, app-level notification toggle, and disabled
     * notification channel so missing notifications are diagnosable without guessing.
     */
    fun resolveNotificationBlocker(
        runtimePermissionGranted: Boolean,
        appNotificationsEnabled: Boolean,
        channelEnabled: Boolean
    ): String? = when {
        !runtimePermissionGranted -> NOTIF_SKIPPED_RUNTIME_PERMISSION
        !appNotificationsEnabled -> NOTIF_SKIPPED_APP_NOTIFS_DISABLED
        !channelEnabled -> NOTIF_SKIPPED_CHANNEL_DISABLED
        else -> null
    }

    fun resolveNotificationEligibility(
        isBaselineScan: Boolean,
        notifyNewPosts: Boolean,
        qualifyingNewCount: Int,
        digestShouldNotify: Boolean,
        deliveryBlocker: String?
    ): String = when {
        !notifyNewPosts -> NOTIF_SKIPPED_PREF
        isBaselineScan -> deliveryBlocker ?: NOTIF_ELIGIBLE
        qualifyingNewCount <= 0 -> NOTIF_SKIPPED_NO_NEW
        !digestShouldNotify -> NOTIF_SKIPPED_DUPLICATE
        deliveryBlocker != null -> deliveryBlocker
        else -> NOTIF_ELIGIBLE
    }

    fun combineNotificationOutcome(
        primaryOutcome: String,
        deadlineExtensionOutcome: String?
    ): String = if (
        (primaryOutcome == NOTIF_SKIPPED_NO_NEW || primaryOutcome == NOTIF_SKIPPED_DUPLICATE) &&
        deadlineExtensionOutcome == NOTIF_POSTED
    ) {
        NOTIF_POSTED_DEADLINE_EXTENSION
    } else {
        primaryOutcome
    }
}

@Serializable
data class ScanDiagnosticEvent(
    val eventType: String,
    val recordedAtEpochMillis: Long,
    val source: String,
    val scheduledForEpochMillis: Long? = null,
    val alarmFiredAtEpochMillis: Long? = null,
    val enqueuedAtEpochMillis: Long? = null,
    val startedAtEpochMillis: Long? = null,
    val delayMillis: Long = 0L,
    val isDelayed: Boolean = false,
    val attemptCount: Int = 0,
    val networkAtEnqueue: Boolean? = null,
    val networkAtStart: Boolean? = null,
    val totalFetched: Int? = null,
    val newPostsCount: Int? = null,
    val qualifyingNewCount: Int? = null,
    val extendedDeadlineCount: Int? = null,
    val notifOutcome: String? = null,
    val deadlineNotifOutcome: String? = null,
    val nextScheduledEpochMillis: Long? = null,
    val usedExactAlarm: Boolean? = null,
    val triggerReason: String? = null
) {
    fun formatLogLine(): String = buildString {
        append("event=").append(eventType)
        append(" source=").append(source)
        append(" at=").append(recordedAtEpochMillis)
        scheduledForEpochMillis?.let { append(" scheduledFor=").append(it) }
        alarmFiredAtEpochMillis?.let { append(" alarmFiredAt=").append(it) }
        enqueuedAtEpochMillis?.let { append(" enqueuedAt=").append(it) }
        startedAtEpochMillis?.let { append(" startedAt=").append(it) }
        if (delayMillis > 0L || isDelayed) {
            append(" delayMs=").append(delayMillis).append(" delayed=").append(isDelayed)
        }
        if (attemptCount > 0) append(" attempt=").append(attemptCount)
        networkAtEnqueue?.let { append(" netEnqueue=").append(it) }
        networkAtStart?.let { append(" netStart=").append(it) }
        totalFetched?.let { append(" fetched=").append(it) }
        newPostsCount?.let { append(" newAll=").append(it) }
        qualifyingNewCount?.let { append(" newQual=").append(it) }
        extendedDeadlineCount?.let { append(" extended=").append(it) }
        notifOutcome?.let { append(" notif=").append(it) }
        deadlineNotifOutcome?.let { append(" deadlineNotif=").append(it) }
        nextScheduledEpochMillis?.let { append(" next=").append(it) }
        usedExactAlarm?.let { append(" exact=").append(it) }
        triggerReason?.let { append(" reason=").append(it) }
    }
}

object ScanDiagnosticLogCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(ScanDiagnosticEvent.serializer())

    fun decode(raw: String?): List<ScanDiagnosticEvent> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyList())
    }

    fun appendAndEncode(
        existingRaw: String?,
        newEvent: ScanDiagnosticEvent,
        maxEvents: Int = ScanDiagnostics.MAX_EVENTS
    ): String {
        val current = decode(existingRaw)
        val updated = (current + newEvent).takeLast(maxEvents.coerceAtLeast(1))
        return json.encodeToString(serializer, updated)
    }
}
