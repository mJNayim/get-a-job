package com.getajob.tracker.worker

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.DailyDigestCalculator
import java.util.concurrent.TimeUnit

/**
 * Persistent background WorkManager worker for automatic Circular PDF preloading.
 *
 * - Runs under `NetworkType.UNMETERED` AND verifies actual unmetered Wi-Fi via
 *   [CircularPreloadManager.isUnmeteredWifi] (stops/defers immediately if Wi-Fi drops).
 * - Reuses the single authoritative [CircularPreloadManager] & [SharedCircularStore].
 * - Lazily resolves missing `circularPdfUrl` via bounded, deduplicated `public-details`.
 * - Uses `ExistingWorkPolicy.KEEP` + a follow-up flag so rapid triggers never pile up
 *   while new scans arriving mid-run are never permanently lost.
 * - Never evicts existing valid cached PDFs when cache is full (`5 PDFs / 25 MiB`).
 */
class CircularPreloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? GetAJobApp ?: return Result.success()
        val container = app.container
        val preloadManager = container.circularPreloadManager
        val trigger = inputData.getString(KEY_TRIGGER_SOURCE) ?: SOURCE_SCAN

        preloadManager.setWorkerRunning(true)
        try {
            return executePreload(container, preloadManager, trigger)
        } finally {
            preloadManager.setWorkerRunning(false)
        }
    }

    private suspend fun executePreload(
        container: com.getajob.tracker.di.AppContainer,
        preloadManager: CircularPreloadManager,
        trigger: String
    ): Result {

        val settings = runCatching { container.settingsRepository.getSettings() }.getOrNull()
        val wifiOnly = settings?.preloadWifiOnly ?: true
        val wifiAvailable = CircularPreloadManager.isUnmeteredWifi(applicationContext)
        if (wifiOnly && !wifiAvailable) {
            Log.i(TAG, "worker=$id trigger=$trigger outcome=DEFER_NO_WIFI attempt=$runAttemptCount")
            return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
        }

        if (preloadManager.isCacheFull()) {
            Log.i(
                TAG,
                "worker=$id trigger=$trigger outcome=CACHE_FULL_SKIP " +
                    "cache=${preloadManager.cachedFileCount()}/${CircularPreloadManager.MAX_CACHED_CIRCULARS}" +
                    "(${preloadManager.totalCacheBytes()}B)"
            )
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val todayDhaka = DailyDigestCalculator.dateKey(now)
        val visiblePosts = runCatching { container.jobRepository.getVisibleJobsSnapshot() }
            .getOrElse { err ->
                Log.w(TAG, "worker=$id trigger=$trigger outcome=DB_ERR err=${err.javaClass.simpleName}")
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }

        val candidates = selectOrderedCandidates(visiblePosts, todayDhaka, now)
        val batch = preloadManager.preloadCandidatesSuspend(
            candidates = candidates,
            maxItems = preloadManager.remainingCacheSlots(),
            triggerSource = "worker:$trigger"
        )

        Log.i(
            TAG,
            "worker=$id trigger=$trigger eligible=${candidates.size} resolved=${batch.resolvedUrls} " +
                "completed=${batch.completedDownloads} skippedCached=${batch.skippedCached} " +
                "permanentSkips=${batch.permanentSkips} transientFailures=${batch.transientFailures} " +
                "deferredNoWifi=${batch.deferredNoWifi} cacheFull=${batch.cacheFull} " +
                "cache=${preloadManager.cachedFileCount()}/${CircularPreloadManager.MAX_CACHED_CIRCULARS}" +
                "(${preloadManager.totalCacheBytes()}B)"
        )

        // If a new scan arrived while this worker was running AND capacity remains, queue one bounded follow-up.
        val needsFollowUp = preloadManager.consumeFollowUpPreloadRequested()
        if (needsFollowUp && !batch.deferredNoWifi && !batch.cacheFull && !preloadManager.isCacheFull()) {
            enqueue(applicationContext, triggerSource = "follow_up", policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
        }

        return when {
            batch.deferredNoWifi -> if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
            batch.transientFailures > 0 && batch.completedDownloads == 0 && !batch.cacheFull ->
                if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
            else -> Result.success()
        }
    }

    companion object {
        private const val TAG = "CircularPreloadWorker"
        const val UNIQUE_WORK_NAME = "circular_preload_sync"
        const val KEY_TRIGGER_SOURCE = "trigger_source"
        const val SOURCE_SCAN = "scan"
        const val SOURCE_REFRESH = "refresh"
        const val SOURCE_APP_START = "app_start"
        const val MAX_CANDIDATES_PER_RUN = 10
        const val MAX_RETRIES = 3

        /**
         * Orders active non-expired posts matching Section 12 priority:
         * 1. Newly discovered today (`discoveredDateDhaka == todayDhaka`)
         * 2. Newest `publishedAt` within the 7-day preload window
         * 3. Most recently seen (`firstSeenAt`)
         */
        fun selectOrderedCandidates(
            posts: List<JobPostEntity>,
            todayDhaka: String,
            nowMillis: Long
        ): List<PreloadCandidate> {
            val weekStart = nowMillis - CircularPreloadManager.PRELOAD_WINDOW_MILLIS
            return CircularPreloadManager.orderByOrganizationDiversity(
                posts
                    .asSequence()
                    .filter { p ->
                        !p.isDismissed &&
                            (p.deadlineAt == null || p.deadlineAt >= nowMillis) &&
                            (p.publishedAt == null || p.publishedAt >= weekStart)
                    }
                    .sortedWith(
                        compareByDescending<JobPostEntity> { it.discoveredDateDhaka == todayDhaka }
                            .thenByDescending { it.publishedAt ?: 0L }
                            .thenByDescending { it.firstSeenAt }
                    )
                    .map { p ->
                        PreloadCandidate(
                            postPrimaryId = p.postPrimaryId,
                            circularPdfUrl = p.circularPdfUrl,
                            publishedAt = p.publishedAt,
                            deadlineAt = p.deadlineAt,
                            circularId = p.circularId,
                            orgKey = p.shortName?.takeIf { it.isNotBlank() } ?: p.orgName
                        )
                    }
                    .distinctBy { CircularPreloadManager.canonicalCandidateKey(it) }
                    .toList()
            ).take(MAX_CANDIDATES_PER_RUN)
        }

        fun buildRequest(triggerSource: String) =
            OneTimeWorkRequestBuilder<CircularPreloadWorker>()
                .setInputData(workDataOf(KEY_TRIGGER_SOURCE to triggerSource))
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()

        fun enqueue(
            context: Context,
            triggerSource: String = SOURCE_SCAN,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP
        ) {
            val app = context.applicationContext as? GetAJobApp
            if (policy == ExistingWorkPolicy.KEEP && app != null) {
                app.container.circularPreloadManager.markFollowUpIfWorkerRunning()
            }
            val request = buildRequest(triggerSource)
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(UNIQUE_WORK_NAME, policy, request)
            }.onFailure { err ->
                Log.w(TAG, "enqueue failed trigger=$triggerSource err=${err.javaClass.simpleName}")
            }
        }
    }
}
