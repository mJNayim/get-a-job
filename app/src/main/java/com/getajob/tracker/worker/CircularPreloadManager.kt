package com.getajob.tracker.worker

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.StatFs
import android.util.Log
import androidx.work.WorkManager
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.prefs.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class PreloadCandidate(
    val postPrimaryId: String,
    val circularPdfUrl: String?,
    val publishedAt: Long?,
    val deadlineAt: Long?,
    val circularId: String? = null,
    val orgKey: String? = null
)

data class ResolvedCircularDetails(
    val circularPdfUrl: String?,
    val circularId: String? = null
)

sealed interface CircularDetailsResult {
    data class Found(val details: ResolvedCircularDetails) : CircularDetailsResult
    data object NotAvailable : CircularDetailsResult
    data class TransientFailure(val reason: String) : CircularDetailsResult
}

fun interface CircularDetailsResolver {
    suspend fun resolve(postPrimaryId: String): CircularDetailsResult
}

data class PreloadBatchResult(
    val completedDownloads: Int = 0,
    val skippedCached: Int = 0,
    val resolvedUrls: Int = 0,
    val deferredNoWifi: Boolean = false,
    val cacheFull: Boolean = false,
    val transientFailures: Int = 0,
    val permanentSkips: Int = 0
)

data class CircularCacheMetrics(
    val hits: Int,
    val misses: Int,
    val downloadsStarted: Int,
    val downloadsCompleted: Int,
    val inflightReused: Int,
    val bytesDownloaded: Long,
    val ocrEnqueueFailures: Int = 0,
    val detailsResolved: Int = 0,
    val detailsCoalesced: Int = 0,
    val detailsFailures: Int = 0
)

/**
 * Single authoritative cache-first Circular PDF service shared by:
 * - WorkManager background preloading (`CircularPreloadWorker`)
 * - Jobs feed preloading (`FeedViewModel`)
 * - Jobs, Applied, and Job Detail Circular viewing (`PdfViewerViewModel`)
 *
 * Guarantees:
 * - Stable lookup: exact post ID -> normalized `circularId` (`advertisement_no`) -> normalized `sourceUrl`.
 * - Bounded, deduplicated lazy `public-details` URL resolution for newly discovered posts lacking `circularPdfUrl`.
 * - `%PDF-` header validated on every hit; corrupt/missing files trigger safe recovery.
 * - Coalesces concurrent download & details requests via `CompletableDeferred`.
 * - Re-checks Wi-Fi eligibility before EVERY resolution/download in a batch.
 * - OCR scheduling runs strictly AFTER shared cache registration & staging cleanup so OCR errors never
 *   invalidate cache state or leave duplicate staging files.
 * - Authoritative diagnostic counters (`cachedFileCount()` / `totalCacheBytes()`) reflect valid
 *   entries in `SharedCircularStore`.
 */
class CircularPreloadManager(
    context: Context,
    private val httpClient: OkHttpClient,
    private val settingsRepository: SettingsRepository,
    internal val baseDir: File = File(context.applicationContext.cacheDir, CACHE_DIR_NAME),
    private val wifiChecker: () -> Boolean = { isUnmeteredWifi(context.applicationContext) },
    private val sharedCircularStore: SharedCircularStore? = null,
    private val detailsResolver: CircularDetailsResolver? = null,
    private val ocrEnqueueAction: (sha256: String, postPrimaryId: String) -> Unit = { sha, pid ->
        CircularOcrWorker.enqueueForSha256(context.applicationContext, sha, pid)
    }
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val semaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private val inFlightByKey = ConcurrentHashMap<String, CompletableDeferred<File?>>()
    private val inFlightDetailsByKey = ConcurrentHashMap<String, CompletableDeferred<CircularDetailsResult>>()
    private val resolvedNoPdfPostIds = ConcurrentHashMap<String, Long>()
    private val inFlightPostIds = ConcurrentHashMap.newKeySet<String>()
    private val activeUserDownloads = AtomicInteger(0)
    private val workerRunning = AtomicBoolean(false)
    private val followUpRequested = AtomicBoolean(false)
    private val sessionId = UUID.randomUUID().toString()
    private val sessionFile get() = File(baseDir, SESSION_FILE_NAME)

    private val hitCount = AtomicInteger(0)
    private val missCount = AtomicInteger(0)
    private val downloadStartCount = AtomicInteger(0)
    private val downloadDoneCount = AtomicInteger(0)
    private val inflightReuseCount = AtomicInteger(0)
    private val downloadedBytesTotal = AtomicLong(0L)
    private val ocrEnqueueFailureCount = AtomicInteger(0)
    private val detailsResolvedCount = AtomicInteger(0)
    private val detailsCoalescedCount = AtomicInteger(0)
    private val detailsFailureCount = AtomicInteger(0)

    /** Pure-JVM constructor helper for unit tests. */
    constructor(
        baseDir: File,
        httpClient: OkHttpClient,
        settingsRepository: SettingsRepository,
        wifiChecker: () -> Boolean,
        appContext: Context
    ) : this(appContext, httpClient, settingsRepository, baseDir, wifiChecker)

    fun metricsSnapshot(): CircularCacheMetrics = CircularCacheMetrics(
        hits = hitCount.get(),
        misses = missCount.get(),
        downloadsStarted = downloadStartCount.get(),
        downloadsCompleted = downloadDoneCount.get(),
        inflightReused = inflightReuseCount.get(),
        bytesDownloaded = downloadedBytesTotal.get(),
        ocrEnqueueFailures = ocrEnqueueFailureCount.get(),
        detailsResolved = detailsResolvedCount.get(),
        detailsCoalesced = detailsCoalescedCount.get(),
        detailsFailures = detailsFailureCount.get()
    )

    fun setWorkerRunning(running: Boolean) {
        workerRunning.set(running)
    }

    fun isWorkerRunning(): Boolean = workerRunning.get()

    fun markFollowUpPreloadRequested() {
        followUpRequested.set(true)
    }

    /**
     * Marks a bounded follow-up pass ONLY when a preload worker is actively running (DEF-04),
     * preventing idle `ExistingWorkPolicy.KEEP` enqueues from scheduling a redundant extra run.
     */
    fun markFollowUpIfWorkerRunning(): Boolean {
        return if (workerRunning.get()) {
            followUpRequested.set(true)
            true
        } else {
            false
        }
    }

    fun consumeFollowUpPreloadRequested(): Boolean = followUpRequested.getAndSet(false)

    fun isCacheFull(): Boolean {
        val storeCount = sharedCircularStore?.validPdfCount() ?: listCachedFiles().size
        val storeBytes = sharedCircularStore?.validPdfBytes() ?: listCachedFiles().sumOf { it.length() }
        return storeCount >= MAX_CACHED_CIRCULARS || storeBytes >= effectiveMaxCacheBytes()
    }

    fun remainingCacheSlots(): Int {
        val storeCount = sharedCircularStore?.validPdfCount() ?: listCachedFiles().size
        return (MAX_CACHED_CIRCULARS - storeCount).coerceAtLeast(0)
    }

    fun getCachedCircularFile(
        postPrimaryId: String,
        sourceUrl: String? = null,
        circularId: String? = null
    ): File? {
        sharedCircularStore?.getFileForPost(postPrimaryId, sourceUrl, circularId)?.let { cached ->
            return cached
        }
        val dir = postCacheDir(postPrimaryId)
        val file = File(dir, CIRCULAR_FILE_NAME)
        if (!SharedCircularStore.isValidPdfHeader(file)) return null
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    /** Records a verified cache hit and ensures missing/retryable OCR analysis is scheduled. */
    fun getCachedCircularFileWithMetrics(
        postPrimaryId: String,
        sourceUrl: String? = null,
        circularId: String? = null
    ): File? {
        val hit = getCachedCircularFile(postPrimaryId, sourceUrl, circularId)
        if (hit != null) {
            hitCount.incrementAndGet()
            logEvent("HIT", postPrimaryId, "bytes=${hit.length()}")
            ensureOcrScheduledIfNeeded(postPrimaryId, hit, "cache_hit")
        }
        return hit
    }

    /**
     * Ensures background Bengali OCR runs for ANY cached Circular PDF that has never been
     * analyzed, has a stale fingerprint, or previously failed/is retry-eligible.
     * NEVER repeats OCR when a fresh valid `DETECTED` or `NO_MATCH` report already exists.
     */
    fun ensureOcrScheduledIfNeeded(
        postPrimaryId: String,
        file: File,
        triggerSource: String = "cache_hit"
    ): Boolean {
        val store = sharedCircularStore ?: return false
        val entry = store.getEntryForFile(file)
            ?: store.getEntryForPost(postPrimaryId)
            ?: return false
        if (!store.needsOcrAnalysis(entry, file)) return false
        return runCatching {
            store.markOcrPendingForHash(entry.sha256)
            ocrEnqueueAction(entry.sha256, postPrimaryId)
            logEvent("OCR_ENQUEUED", postPrimaryId, "src=$triggerSource sha=${entry.sha256.take(8)}")
            true
        }.onFailure { ocrErr ->
            ocrEnqueueFailureCount.incrementAndGet()
            logEvent("OCR_ENQUEUE_ERR", postPrimaryId, "src=$triggerSource err=${ocrErr.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    fun onAppStarted() {
        ensureBaseDir()
        runCatching { sessionFile.writeText(sessionId) }
        evictIfOverLimits()
        cancelLegacyCleanupWork()
    }

    fun onAppResumed() {
        cancelLegacyCleanupWork()
    }

    fun onAppBackgrounded() {
        evictIfOverLimits()
    }

    private fun cancelLegacyCleanupWork() {
        runCatching {
            WorkManager.getInstance(appContext).cancelUniqueWork(UNIQUE_CLEANUP_WORK)
        }
    }

    /**
     * Priority preload for a user-opened post. Checks exact post ID, normalized `circularId`,
     * and normalized `sourceUrl` before starting any download.
     */
    fun preloadPriority(
        postPrimaryId: String,
        pdfUrl: String?,
        forceIgnoreWindow: Boolean = true,
        circularId: String? = null
    ) {
        scope.launch {
            preloadPrioritySuspend(
                postPrimaryId = postPrimaryId,
                pdfUrl = pdfUrl,
                forceIgnoreWindow = forceIgnoreWindow,
                circularId = circularId
            )
        }
    }

    internal suspend fun preloadPrioritySuspend(
        postPrimaryId: String,
        pdfUrl: String?,
        forceIgnoreWindow: Boolean = true,
        circularId: String? = null
    ): File? {
        // Fast cache-first check honoring postPrimaryId -> circularId -> sourceUrl
        getCachedCircularFile(postPrimaryId, pdfUrl, circularId)?.let { cached ->
            hitCount.incrementAndGet()
            logEvent("HIT", postPrimaryId, "src=priority bytes=${cached.length()}")
            return cached
        }
        val wifiOnly = runCatching { settingsRepository.getSettings().preloadWifiOnly }.getOrDefault(true)
        if (wifiOnly && !wifiChecker()) {
            logEvent("DEFER_NO_WIFI", postPrimaryId, "src=priority")
            return null
        }
        var targetUrl = pdfUrl?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
        var targetCircId = circularId
        if (targetUrl == null && detailsResolver != null) {
            when (val res = resolveDetailsCoalesced(postPrimaryId, circularId, "priority")) {
                is CircularDetailsResult.Found -> {
                    targetUrl = res.details.circularPdfUrl?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
                    targetCircId = targetCircId ?: res.details.circularId
                }
                is CircularDetailsResult.NotAvailable, is CircularDetailsResult.TransientFailure -> return null
            }
        }
        val cleanUrl = targetUrl ?: return null
        return downloadIfEligible(
            postPrimaryId = postPrimaryId,
            pdfUrl = cleanUrl,
            publishedAt = null,
            deadlineAt = null,
            ignoreWindow = forceIgnoreWindow,
            isUserInitiated = false,
            circularId = targetCircId,
            triggerSource = "priority"
        )
    }

    fun preloadCandidates(
        candidates: List<PreloadCandidate>,
        maxItems: Int,
        triggerSource: String = "feed"
    ) {
        if (candidates.isEmpty() || maxItems <= 0) return
        scope.launch {
            preloadCandidatesSuspend(
                candidates = candidates,
                maxItems = maxItems,
                triggerSource = triggerSource
            )
        }
    }

    /**
     * Bounded, cache-first batch preloader shared by both WorkManager (`CircularPreloadWorker`)
     * and in-process feed triggers.
     *
     * - Checks Wi-Fi eligibility immediately before EVERY resolution & download.
     * - Deduplicates candidates by normalized `circularId` -> normalized `sourceUrl` -> `postPrimaryId`.
     * - Resolves missing `circularPdfUrl` lazily (bounded per batch) via [activeDetailsResolver].
     * - Never evicts existing cached PDFs when cache is already at 5 PDFs / 25 MiB.
     */
    suspend fun preloadCandidatesSuspend(
        candidates: List<PreloadCandidate>,
        maxItems: Int,
        triggerSource: String = "worker",
        activeDetailsResolver: CircularDetailsResolver? = detailsResolver
    ): PreloadBatchResult = withContext(Dispatchers.IO) {
        if (candidates.isEmpty() || maxItems <= 0) return@withContext PreloadBatchResult()

        val wifiOnly = runCatching { settingsRepository.getSettings().preloadWifiOnly }.getOrDefault(true)
        if (wifiOnly && !wifiChecker()) {
            logEvent("DEFER_NO_WIFI", "batch", "src=$triggerSource stage=start")
            return@withContext PreloadBatchResult(deferredNoWifi = true)
        }
        if (isCacheFull()) {
            logEvent("CACHE_FULL_SKIP", "batch", "src=$triggerSource ${occupancyDetail()}")
            return@withContext PreloadBatchResult(cacheFull = true)
        }

        val now = System.currentTimeMillis()
        val weekStart = now - PRELOAD_WINDOW_MILLIS
        val eligible = orderByOrganizationDiversity(
            candidates
                .filter { c ->
                    val urlOk = c.circularPdfUrl.isNullOrBlank() ||
                        c.circularPdfUrl.startsWith("https://", ignoreCase = true)
                    urlOk &&
                        (c.deadlineAt == null || c.deadlineAt >= now) &&
                        (c.publishedAt == null || c.publishedAt >= weekStart)
                }
                .distinctBy { canonicalCandidateKey(it) }
        )

        val targetDownloads = maxItems.coerceAtMost(MAX_CACHED_CIRCULARS)
        val seenResolvedKeys = HashSet<String>()
        var completed = 0
        var skippedCached = 0
        var resolvedUrls = 0
        var detailsAttempted = 0
        var transientFailures = 0
        var permanentSkips = 0
        var deferredNoWifi = false
        var cacheFull = false

        for (c in eligible) {
            if (completed >= targetDownloads) break

            // Never let background preloading compete with an active user-requested PDF download.
            if (activeUserDownloads.get() > 0) {
                logEvent("YIELD_TO_USER", c.postPrimaryId, "src=$triggerSource stage=loop")
                break
            }

            // Re-check Wi-Fi immediately before EVERY candidate (Defect #4)!
            if (wifiOnly && !wifiChecker()) {
                logEvent("DEFER_NO_WIFI", c.postPrimaryId, "src=$triggerSource stage=loop")
                evictIfOverLimits()
                deferredNoWifi = true
                break
            }

            // Fill EMPTY cache slots only — NEVER thrash/evict existing cached Circulars!
            if (isCacheFull()) {
                logEvent("CACHE_FULL_SKIP", c.postPrimaryId, "src=$triggerSource ${occupancyDetail()}")
                cacheFull = true
                break
            }

            // 1. Check cache BEFORE any details request or download — still schedule OCR if missing/retryable!
            getCachedCircularFile(c.postPrimaryId, c.circularPdfUrl, c.circularId)?.let { cached ->
                skippedCached++
                hitCount.incrementAndGet()
                logEvent("HIT", c.postPrimaryId, "src=$triggerSource stage=pre_check")
                ensureOcrScheduledIfNeeded(c.postPrimaryId, cached, "preload_hit")
                continue
            }

            var targetUrl = c.circularPdfUrl?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
            var targetCircularId = c.circularId

            // 2. Lazy bounded public-details resolution if PDF URL is missing (Defect #1)!
            if (targetUrl == null) {
                if (activeDetailsResolver == null || !isSupportedDetailsCandidate(c)) {
                    permanentSkips++
                    logEvent("SKIP_UNSUPPORTED", c.postPrimaryId, "src=$triggerSource org=${safeOrg(c.orgKey)}")
                    continue
                }
                if (isConfirmedNoPdf(c.postPrimaryId, now)) {
                    permanentSkips++
                    continue
                }
                if (detailsAttempted >= MAX_DETAILS_RESOLVES_PER_BATCH) {
                    logEvent("DETAILS_CAP", c.postPrimaryId, "src=$triggerSource cap=$MAX_DETAILS_RESOLVES_PER_BATCH")
                    break
                }
                detailsAttempted++
                when (val det = resolveDetailsCoalesced(c.postPrimaryId, c.circularId, triggerSource, activeDetailsResolver)) {
                    is CircularDetailsResult.Found -> {
                        val url = det.details.circularPdfUrl?.trim()
                            ?.takeIf { it.startsWith("https://", ignoreCase = true) }
                        if (url == null) {
                            markConfirmedNoPdf(c.postPrimaryId, now)
                            permanentSkips++
                            logEvent("DETAILS_NO_PDF", c.postPrimaryId, "src=$triggerSource org=${safeOrg(c.orgKey)}")
                            continue
                        }
                        targetUrl = url
                        targetCircularId = det.details.circularId ?: targetCircularId
                        resolvedUrls++
                        logEvent("DETAILS_OK", c.postPrimaryId, "src=$triggerSource org=${safeOrg(c.orgKey)} hasCircId=${!targetCircularId.isNullOrBlank()}")
                    }
                    is CircularDetailsResult.NotAvailable -> {
                        markConfirmedNoPdf(c.postPrimaryId, now)
                        permanentSkips++
                        logEvent("DETAILS_NOT_AVAILABLE", c.postPrimaryId, "src=$triggerSource org=${safeOrg(c.orgKey)}")
                        continue
                    }
                    is CircularDetailsResult.TransientFailure -> {
                        transientFailures++
                        logEvent("DETAILS_TRANSIENT_ERR", c.postPrimaryId, "src=$triggerSource reason=${det.reason}")
                        continue
                    }
                }
            }

            // Deduplicate again using newly discovered circularId/URL (e.g. sibling MBCMLP posts!).
            val resolvedKey = SharedCircularStore.normalizeCircularId(targetCircularId)
                ?: SharedCircularStore.normalizeSourceUrl(targetUrl)
                ?: c.postPrimaryId
            if (!seenResolvedKeys.add(resolvedKey)) {
                skippedCached++
                logEvent("SKIP_DUP_KEY", c.postPrimaryId, "src=$triggerSource")
                continue
            }

            // Re-check cache after resolving advertisement_no — sibling post may already be cached!
            getCachedCircularFile(c.postPrimaryId, targetUrl, targetCircularId)?.let { cached ->
                skippedCached++
                hitCount.incrementAndGet()
                logEvent("HIT", c.postPrimaryId, "src=$triggerSource stage=post_details")
                ensureOcrScheduledIfNeeded(c.postPrimaryId, cached, "preload_post_details_hit")
                continue
            }

            // Final Wi-Fi & capacity check immediately before launching the HTTP download!
            if (wifiOnly && !wifiChecker()) {
                logEvent("DEFER_NO_WIFI", c.postPrimaryId, "src=$triggerSource stage=pre_download")
                evictIfOverLimits()
                deferredNoWifi = true
                break
            }
            if (isCacheFull()) {
                logEvent("CACHE_FULL_SKIP", c.postPrimaryId, "src=$triggerSource stage=pre_download ${occupancyDetail()}")
                cacheFull = true
                break
            }

            val beforeDone = downloadDoneCount.get()
            val file = downloadIfEligible(
                postPrimaryId = c.postPrimaryId,
                pdfUrl = targetUrl,
                publishedAt = c.publishedAt,
                deadlineAt = c.deadlineAt,
                ignoreWindow = false,
                isUserInitiated = false,
                circularId = targetCircularId,
                triggerSource = triggerSource
            )
            if (file != null) {
                if (downloadDoneCount.get() > beforeDone) {
                    completed++
                } else {
                    skippedCached++
                }
            } else {
                transientFailures++
            }
        }

        PreloadBatchResult(
            completedDownloads = completed,
            skippedCached = skippedCached,
            resolvedUrls = resolvedUrls,
            deferredNoWifi = deferredNoWifi,
            cacheFull = cacheFull,
            transientFailures = transientFailures,
            permanentSkips = permanentSkips
        )
    }

    /**
     * Coalesces concurrent `public-details` lookups for the same post / circular ID so
     * parallel callers share exactly ONE HTTP request. Transient errors are NEVER cached.
     */
    suspend fun resolveDetailsCoalesced(
        postPrimaryId: String,
        circularId: String? = null,
        triggerSource: String = "preload",
        activeDetailsResolver: CircularDetailsResolver? = detailsResolver
    ): CircularDetailsResult {
        val resolver = activeDetailsResolver ?: return CircularDetailsResult.NotAvailable
        val key = SharedCircularStore.normalizeCircularId(circularId)?.let { "circ:$it" }
            ?: "post:$postPrimaryId"
        val myDeferred = CompletableDeferred<CircularDetailsResult>()
        val existing = inFlightDetailsByKey.putIfAbsent(key, myDeferred)
        if (existing != null) {
            detailsCoalescedCount.incrementAndGet()
            logEvent("DETAILS_COALESCED", postPrimaryId, "src=$triggerSource")
            return existing.await()
        }
        var outcome: CircularDetailsResult = CircularDetailsResult.TransientFailure("unknown")
        try {
            outcome = try {
                resolver.resolve(postPrimaryId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                CircularDetailsResult.TransientFailure(e.javaClass.simpleName)
            }
            when (outcome) {
                is CircularDetailsResult.Found -> detailsResolvedCount.incrementAndGet()
                is CircularDetailsResult.TransientFailure -> detailsFailureCount.incrementAndGet()
                is CircularDetailsResult.NotAvailable -> Unit
            }
            return outcome
        } finally {
            inFlightDetailsByKey.remove(key, myDeferred)
            myDeferred.complete(outcome)
        }
    }

    /**
     * Single cache-first resolver used by BOTH viewer and preloader.
     * Returns `(file, fromCache)` or `(null, false)` if unavailable.
     */
    suspend fun resolveCircular(
        postPrimaryId: String,
        pdfUrl: String?,
        circularId: String? = null,
        isUserInitiated: Boolean = true
    ): Pair<File, Boolean>? {
        getCachedCircularFile(postPrimaryId, pdfUrl, circularId)?.let { cached ->
            hitCount.incrementAndGet()
            logEvent("HIT", postPrimaryId, "src=${if (isUserInitiated) "viewer" else "preload"} bytes=${cached.length()}")
            ensureOcrScheduledIfNeeded(postPrimaryId, cached, if (isUserInitiated) "viewer_hit" else "preload_hit")
            return cached to true
        }
        val cleanUrl = pdfUrl?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?: return null
        val downloaded = downloadIfEligible(
            postPrimaryId = postPrimaryId,
            pdfUrl = cleanUrl,
            ignoreWindow = true,
            isUserInitiated = isUserInitiated,
            circularId = circularId,
            triggerSource = if (isUserInitiated) "viewer" else "preload"
        ) ?: return null
        return downloaded to false
    }

    suspend fun downloadIfEligible(
        postPrimaryId: String,
        pdfUrl: String,
        publishedAt: Long? = null,
        deadlineAt: Long? = null,
        ignoreWindow: Boolean = false,
        isUserInitiated: Boolean = false,
        circularId: String? = null,
        triggerSource: String = if (isUserInitiated) "viewer" else "preload"
    ): File? = withContext(Dispatchers.IO) {
        val cleanedUrl = pdfUrl.trim()
        if (!cleanedUrl.startsWith("https://", ignoreCase = true)) return@withContext null
        val now = System.currentTimeMillis()
        if (deadlineAt != null && deadlineAt < now && !isUserInitiated) return@withContext null
        if (!ignoreWindow && publishedAt != null && publishedAt < now - PRELOAD_WINDOW_MILLIS) {
            return@withContext null
        }

        // Fast cache-first check (exact ID -> normalized circularId -> normalized sourceUrl!)
        getCachedCircularFile(postPrimaryId, cleanedUrl, circularId)?.let { cached ->
            hitCount.incrementAndGet()
            logEvent("HIT", postPrimaryId, "src=$triggerSource bytes=${cached.length()}")
            ensureOcrScheduledIfNeeded(postPrimaryId, cached, triggerSource)
            return@withContext cached
        }

        // Background preload must NEVER thrash/evict an already-full cache!
        if (!isUserInitiated && isCacheFull()) {
            logEvent("CACHE_FULL_SKIP", postPrimaryId, "src=$triggerSource ${occupancyDetail()}")
            return@withContext null
        }

        val normCirc = SharedCircularStore.normalizeCircularId(circularId)
        val normUrl = SharedCircularStore.normalizeSourceUrl(cleanedUrl)
        val flightKey = when {
            normCirc != null -> "circ:$normCirc"
            normUrl != null -> "url:$normUrl"
            else -> "post:$postPrimaryId"
        }
        val myDeferred = CompletableDeferred<File?>()
        val existingDeferred = inFlightByKey.putIfAbsent(flightKey, myDeferred)
        if (existingDeferred != null) {
            inflightReuseCount.incrementAndGet()
            logEvent("INFLIGHT_REUSED", postPrimaryId, "src=$triggerSource")
            val shared = existingDeferred.await()
            if (shared != null && SharedCircularStore.isValidPdfHeader(shared)) {
                sharedCircularStore?.attachPostReference(shared, postPrimaryId, cleanedUrl, circularId)
                return@withContext shared
            }
            return@withContext getCachedCircularFile(postPrimaryId, cleanedUrl, circularId)
        }

        missCount.incrementAndGet()
        logEvent("MISS", postPrimaryId, "src=$triggerSource ${occupancyDetail()}")
        inFlightPostIds.add(postPrimaryId)
        var resultFile: File? = null
        try {
            val executeDownload: suspend () -> File? = {
                getCachedCircularFile(postPrimaryId, cleanedUrl, circularId)?.let { cached ->
                    hitCount.incrementAndGet()
                    logEvent("HIT_POST_PERMIT", postPrimaryId, "src=$triggerSource bytes=${cached.length()}")
                    return@let cached
                } ?: run {
                ensureBaseDir()
                val postDir = postCacheDir(postPrimaryId).apply { mkdirs() }
                val partFile = File(postDir, "$CIRCULAR_FILE_NAME.part")
                val finalFile = File(postDir, CIRCULAR_FILE_NAME)

                try {
                    downloadStartCount.incrementAndGet()
                    logEvent("DOWNLOAD_START", postPrimaryId, "src=$triggerSource")
                    var etag: String? = null
                    var lastMod: String? = null
                    var downloadedSize = 0L

                    val req = Request.Builder().url(cleanedUrl).header("Accept", "application/pdf").get().build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            logEvent("DOWNLOAD_HTTP_ERR", postPrimaryId, "src=$triggerSource code=${resp.code}")
                            return@run getCachedCircularFile(postPrimaryId, cleanedUrl, circularId)
                        }
                        etag = resp.header("ETag")
                        lastMod = resp.header("Last-Modified")
                        val len = resp.header("Content-Length")?.toLongOrNull()
                        if (len != null && len > MAX_SINGLE_FILE_BYTES) {
                            logEvent("OVERSIZED_SKIP", postPrimaryId, "src=$triggerSource len=$len")
                            return@run null
                        }
                        partFile.parentFile?.mkdirs()
                        val (mime, copiedBytes) = resp.body.byteStream().use { input ->
                            UploadContentValidator.validateAndCopyStream(input, partFile, imagesOnly = false)
                        }
                        if (mime != "application/pdf" || !SharedCircularStore.isValidPdfHeader(partFile)) {
                            partFile.delete()
                            logEvent("INVALID_PDF", postPrimaryId, "src=$triggerSource mime=$mime")
                            return@run getCachedCircularFile(postPrimaryId, cleanedUrl, circularId)
                        }
                        downloadedSize = copiedBytes
                    }

                    downloadDoneCount.incrementAndGet()
                    downloadedBytesTotal.addAndGet(downloadedSize)

                    if (finalFile.exists()) finalFile.delete()
                    finalFile.parentFile?.mkdirs()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }
                    finalFile.setLastModified(System.currentTimeMillis())

                    // Defect #6: Transaction boundary — register shared cache entry FIRST, completely
                    // isolated from OCR scheduling so OCR errors NEVER invalidate registration or
                    // leave duplicate staging files!
                    val effectiveMax = effectiveMaxCacheBytes()
                    var ocrCandidateSha: String? = null
                    var needsOcr = false
                    val sharedFile = if (finalFile.length() <= effectiveMax) {
                        sharedCircularStore?.let { store ->
                            runCatching {
                                val entry = store.registerOrReuse(
                                    sourceFile = finalFile,
                                    postPrimaryId = postPrimaryId,
                                    sourceUrl = cleanedUrl,
                                    etag = etag,
                                    lastModifiedHeader = lastMod,
                                    circularId = circularId
                                )
                                val stored = store.getFileForPost(postPrimaryId, cleanedUrl, circularId)
                                ocrCandidateSha = entry.sha256
                                needsOcr = stored == null || store.needsOcrAnalysis(entry, stored)
                                stored
                            }.onFailure { regErr ->
                                logEvent("REGISTER_ERR", postPrimaryId, "src=$triggerSource err=${regErr.javaClass.simpleName}")
                            }.getOrNull()
                        }
                    } else null

                    if (sharedFile != null) {
                        finalFile.delete()
                        postDir.takeIf { it != baseDir && it.listFiles().isNullOrEmpty() }?.delete()
                    } else if (finalFile.length() > effectiveMax) {
                        finalFile.delete()
                        postDir.takeIf { it != baseDir && it.listFiles().isNullOrEmpty() }?.delete()
                        logEvent("OVERSIZED_DROP", postPrimaryId, "src=$triggerSource bytes=$downloadedSize")
                        return@run null
                    }
                    if (isUserInitiated && sharedFile != null) {
                        sharedCircularStore?.markFileInUse(sharedFile)
                    }
                    evictIfOverLimits()
                    logEvent(
                        "DOWNLOAD_DONE",
                        postPrimaryId,
                        "src=$triggerSource bytes=$downloadedSize registered=${sharedFile != null} ${occupancyDetail()}"
                    )

                    // Attempt OCR enqueue strictly AFTER cache registration & staging cleanup.
                    val shaForOcr = ocrCandidateSha
                    if (sharedFile != null && needsOcr && !shaForOcr.isNullOrBlank()) {
                        runCatching {
                            ocrEnqueueAction(shaForOcr, postPrimaryId)
                            logEvent("OCR_ENQUEUED", postPrimaryId, "src=$triggerSource sha=${shaForOcr.take(8)}")
                        }.onFailure { ocrErr ->
                            ocrEnqueueFailureCount.incrementAndGet()
                            logEvent("OCR_ENQUEUE_ERR", postPrimaryId, "src=$triggerSource err=${ocrErr.javaClass.simpleName}")
                        }
                    }

                    sharedFile ?: finalFile
                } catch (ce: CancellationException) {
                    partFile.delete()
                    throw ce
                } catch (e: Exception) {
                    partFile.delete()
                    logEvent("DOWNLOAD_ERR", postPrimaryId, "src=$triggerSource err=${e.javaClass.simpleName}")
                    getCachedCircularFile(postPrimaryId, cleanedUrl, circularId)
                }
                }
            }
            // Strictly enforce global <= 2 concurrent downloads while prioritizing user-initiated opens:
            // background downloads yield before acquiring a permit whenever a user download is waiting/active.
            resultFile = if (isUserInitiated) {
                activeUserDownloads.incrementAndGet()
                try {
                    semaphore.withPermit { executeDownload() }
                } finally {
                    activeUserDownloads.decrementAndGet()
                }
            } else {
                while (activeUserDownloads.get() > 0) {
                    kotlinx.coroutines.delay(50L)
                }
                semaphore.withPermit { executeDownload() }
            }
            resultFile
        } finally {
            inFlightPostIds.remove(postPrimaryId)
            inFlightByKey.remove(flightKey, myDeferred)
            myDeferred.complete(resultFile)
        }
    }

    /** Enforces dynamic bounded LRU eviction across both preload cache and shared circular store. */
    fun evictIfOverLimits(): Int {
        var removedCount = 0
        if (baseDir.exists()) {
            val safeActive = inFlightPostIds.map {
                it.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "post" }
            }.toSet()
            baseDir.listFiles()?.forEach { child ->
                if (!child.isDirectory) return@forEach
                if (child.name !in safeActive) {
                    val part = File(child, "$CIRCULAR_FILE_NAME.part")
                    if (part.exists() && part.isFile && part.delete()) removedCount++
                }
                if (child.listFiles().isNullOrEmpty()) {
                    child.delete()
                }
            }
        }
        val maxBytes = effectiveMaxCacheBytes()
        val entries = listCachedFiles().sortedBy { it.lastModified() }.toMutableList()
        var totalBytes = entries.sumOf { it.length() }
        while (entries.size > MAX_CACHED_CIRCULARS || totalBytes > maxBytes) {
            val oldest = entries.removeAt(0)
            totalBytes -= oldest.length()
            if (oldest.delete()) removedCount++
            oldest.parentFile?.takeIf { it != baseDir && it.listFiles().isNullOrEmpty() }?.delete()
        }
        removedCount += sharedCircularStore?.evictIfOverLimits(
            maxEntries = MAX_CACHED_CIRCULARS,
            maxTotalBytes = maxBytes
        ) ?: 0
        return removedCount
    }

    internal fun effectiveMaxCacheBytes(): Long {
        val available = runCatching {
            StatFs(baseDir.apply { mkdirs() }.absolutePath).availableBytes
        }.getOrDefault(MAX_CACHE_BYTES * 5L)
        return minOf(MAX_CACHE_BYTES, (available / 5L).coerceAtLeast(MIN_CACHE_BYTES))
    }

    fun cleanupAllCachedPreloads(): Int {
        if (!baseDir.exists()) return 0
        var removed = 0
        baseDir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                if (child.deleteRecursively()) removed++
            } else if (child.name != SESSION_FILE_NAME) {
                if (child.delete()) removed++
            }
        }
        return removed
    }

    /** Authoritative total bytes of valid registered Circular PDFs (Defect #7). */
    fun totalCacheBytes(): Long =
        sharedCircularStore?.validPdfBytes() ?: listCachedFiles().sumOf { it.length() }

    /** Authoritative count of valid registered Circular PDFs (Defect #7). */
    fun cachedFileCount(): Int =
        sharedCircularStore?.validPdfCount() ?: listCachedFiles().size

    private fun isSupportedDetailsCandidate(c: PreloadCandidate): Boolean =
        c.postPrimaryId.toLongOrNull() != null

    private fun isConfirmedNoPdf(postPrimaryId: String, now: Long): Boolean {
        val recordedAt = resolvedNoPdfPostIds[postPrimaryId] ?: return false
        if (now - recordedAt > CONFIRMED_NO_PDF_TTL_MILLIS) {
            resolvedNoPdfPostIds.remove(postPrimaryId)
            return false
        }
        return true
    }

    private fun markConfirmedNoPdf(postPrimaryId: String, now: Long) {
        if (resolvedNoPdfPostIds.size > 500) {
            resolvedNoPdfPostIds.entries.removeIf { now - it.value > CONFIRMED_NO_PDF_TTL_MILLIS }
        }
        resolvedNoPdfPostIds[postPrimaryId] = now
    }

    private fun listCachedFiles(): List<File> {
        if (!baseDir.exists()) return emptyList()
        return baseDir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                File(dir, CIRCULAR_FILE_NAME).takeIf { SharedCircularStore.isValidPdfHeader(it) }
            }.orEmpty()
    }

    private fun postCacheDir(postPrimaryId: String): File {
        val safe = postPrimaryId.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "post" }
        return File(baseDir, safe)
    }

    private fun ensureBaseDir() {
        if (!baseDir.exists()) baseDir.mkdirs()
    }

    private fun occupancyDetail(): String =
        "cache=${cachedFileCount()}/$MAX_CACHED_CIRCULARS(${totalCacheBytes()}B)"

    private fun safeOrg(orgKey: String?): String =
        orgKey?.trim()?.take(16)?.replace(Regex("""[^A-Za-z0-9_\-]"""), "_") ?: "na"

    private fun logEvent(event: String, @Suppress("UNUSED_PARAMETER") postPrimaryId: String, detail: String) {
        runCatching {
            Log.i(LOG_TAG, "event=$event $detail".trim())
        }
    }

    companion object {
        private const val LOG_TAG = "CircularCache"
        const val CACHE_DIR_NAME = "circular_preload"
        const val CIRCULAR_FILE_NAME = "circular.pdf"
        const val SESSION_FILE_NAME = ".session_id"
        const val MAX_CACHED_CIRCULARS = 5
        const val MAX_CACHE_BYTES = 25L * 1024L * 1024L
        const val MIN_CACHE_BYTES = 5L * 1024L * 1024L
        const val MAX_SINGLE_FILE_BYTES = 25L * 1024L * 1024L
        const val PRELOAD_WINDOW_MILLIS = 7L * 24L * 60L * 60L * 1000L
        const val MAX_CONCURRENT_DOWNLOADS = 2
        const val MAX_DETAILS_RESOLVES_PER_BATCH = 5
        const val CONFIRMED_NO_PDF_TTL_MILLIS = 24L * 60L * 60L * 1000L
        const val UNIQUE_CLEANUP_WORK = "circular_preload_cleanup"

        /** Single canonical identity key shared by scroll dedup, batch preload, and SharedCircularStore. */
        fun canonicalCandidateKey(c: PreloadCandidate): String =
            SharedCircularStore.normalizeCircularId(c.circularId)
                ?: SharedCircularStore.normalizeSourceUrl(c.circularPdfUrl)
                ?: c.postPrimaryId

        /**
         * Round-robin interleaving across distinct normalized organizations while preserving
         * priority order within each organization.
         *
         * Prevents a single organization with many unresolved posts (missing `circularId` and
         * `circularPdfUrl`) from starving other organizations in a bounded preload batch.
         * Never merges or discards genuinely different circulars from the same organization —
         * they remain eligible in subsequent round-robin passes.
         */
        fun orderByOrganizationDiversity(candidates: List<PreloadCandidate>): List<PreloadCandidate> {
            if (candidates.size <= 1) return candidates
            val queues = LinkedHashMap<String, ArrayDeque<PreloadCandidate>>()
            for (c in candidates) {
                val orgBucket = c.orgKey?.trim()?.lowercase(java.util.Locale.ENGLISH)
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { "org:$it" }
                    ?: "uniq:${canonicalCandidateKey(c)}"
                queues.getOrPut(orgBucket) { ArrayDeque() }.addLast(c)
            }
            if (queues.size == candidates.size) return candidates
            val out = ArrayList<PreloadCandidate>(candidates.size)
            while (true) {
                var addedAny = false
                for (q in queues.values) {
                    if (q.isNotEmpty()) {
                        out.add(q.removeFirst())
                        addedAny = true
                    }
                }
                if (!addedAny) break
            }
            return out
        }

        fun isUnmeteredWifi(context: Context): Boolean {
            return runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val network = cm.activeNetwork ?: return@runCatching false
                val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }.getOrDefault(false)
        }
    }
}
