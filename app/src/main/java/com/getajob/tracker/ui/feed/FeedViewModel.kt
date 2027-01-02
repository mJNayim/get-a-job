package com.getajob.tracker.ui.feed

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.local.DailyDigestEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.ScanLogEntity
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.ScanSettings
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.data.repository.ScanOutcome
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CircularEducationRequirement
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.DailyDigestCalculator
import com.getajob.tracker.domain.EligibilityMatcher
import com.getajob.tracker.domain.EligibilityResult
import com.getajob.tracker.domain.EligibilityStatus
import com.getajob.tracker.domain.FeedFilter
import com.getajob.tracker.domain.FeedFilterHelper
import com.getajob.tracker.domain.FilterablePost
import com.getajob.tracker.domain.HomeFilterState
import com.getajob.tracker.domain.NewTodayCalculator
import com.getajob.tracker.domain.NewTodayCandidate
import com.getajob.tracker.domain.OrgGroup
import com.getajob.tracker.domain.OrganizationGrouper
import com.getajob.tracker.domain.PostReconciler
import com.getajob.tracker.domain.PostReconciliationReport
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.PreloadCandidate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface HomeBannerEvent {
    data class BaselineSync(val totalFetched: Int, val qualifyingCount: Int) : HomeBannerEvent
    data class DeltaSync(val totalFetched: Int, val newQualifying: Int) : HomeBannerEvent
    data class ScanFailed(val status: String) : HomeBannerEvent
    data object AllMarkedSeen : HomeBannerEvent
    data object PostHidden : HomeBannerEvent
}

data class HomeUiState(
    val posts: List<JobPostEntity> = emptyList(),
    val orgGroups: List<OrgGroup<JobPostEntity>> = emptyList(),
    /** Total non-expired, non-dismissed posts per org key (ignores vacancy/search filters) for honest counts. */
    val orgTotalCounts: Map<String, Int> = emptyMap(),
    val expandedOrgKeys: Set<String> = emptySet(),
    val markedOrgKeys: Set<String> = emptySet(),
    val eligibilityByPostId: Map<String, EligibilityResult> = emptyMap(),
    val ruleReportsByPostId: Map<String, CircularRuleDetectionReport> = emptyMap(),
    val reconciliation: PostReconciliationReport? = null,
    val latestScanLog: ScanLogEntity? = null,
    val lastScanFailed: Boolean = false,
    val filterState: HomeFilterState = HomeFilterState(),
    val newTodayOnly: Boolean = false,
    val minVacancyThreshold: Int = 10,
    val hideExpired: Boolean = true,
    val scanEnabled: Boolean = true,
    val nextScheduledEpochMillis: Long? = null,
    val isScanning: Boolean = false,
    val bannerEvent: HomeBannerEvent? = null,
    /** Currently available count reported by the live source on last successful scan. */
    val sourceAvailableCount: Int? = null,
    /** All retained local Room records (preserves historical circulars & app associations). */
    val totalStoredPosts: Int = 0,
    /** Non-expired posts currently stored locally. */
    val activeNonExpiredStoredCount: Int = 0,
    val filteredCount: Int = 0,
    val displayedCount: Int = 0,
    val newTodayCount: Int = 0,
    val savedCount: Int = 0,
    val notifBannerDismissed: Boolean = false
) {
    /** Consistent denominator for `X of Y available posts`. */
    val availableDenominator: Int
        get() = sourceAvailableCount ?: activeNonExpiredStoredCount

    val totalActivePosts: Int
        get() = availableDenominator
}

class FeedViewModel(
    private val jobRepository: JobRepository,
    private val settingsRepository: SettingsRepository,
    profileRepository: FormFillKitRepository,
    private val preloadManager: CircularPreloadManager? = null,
    private val circularRuleCache: CircularRuleCache? = null,
    private val sharedCircularStore: SharedCircularStore? = null,
    private val onRequestBackgroundPreload: ((String) -> Unit)? = null
) : ViewModel() {

    private val minVacancyOverride = MutableStateFlow<Int?>(null)
    private val expiringOnly = MutableStateFlow(false)
    private val unseenOnly = MutableStateFlow(false)
    private val newTodayOnly = MutableStateFlow(false)
    private val eligibleOnly = MutableStateFlow(false)
    private val manualCheckOnly = MutableStateFlow(false)
    private val searchQuery = MutableStateFlow("")
    private val isScanning = MutableStateFlow(false)
    private val bannerEvent = MutableStateFlow<HomeBannerEvent?>(null)
    private val expandedOrgKeys = MutableStateFlow<Set<String>>(emptySet())
    private val dhakaDateKey = MutableStateFlow(DailyDigestCalculator.dateKey(System.currentTimeMillis()))
    private var didPreloadInitialBatch = false
    @Volatile private var lastAutoRefreshAttemptMillis: Long? = null
    @Volatile private var pendingRetryWhenOnline: Boolean = false

    init {
        // Automatic Bangladesh midnight reset ticker (single exact delay, zero polling).
        viewModelScope.launch {
            while (true) {
                val now = System.currentTimeMillis()
                val currentKey = DailyDigestCalculator.dateKey(now)
                if (dhakaDateKey.value != currentKey) {
                    dhakaDateKey.value = currentKey
                }
                val delayMs = DailyDigestCalculator.millisUntilNextDhakaMidnight(now) + 500L
                kotlinx.coroutines.delay(delayMs)
                dhakaDateKey.value = DailyDigestCalculator.dateKey(System.currentTimeMillis())
            }
        }
    }

    fun refreshDhakaDateKey() {
        val nowKey = DailyDigestCalculator.dateKey(System.currentTimeMillis())
        if (dhakaDateKey.value != nowKey) {
            dhakaDateKey.value = nowKey
        }
    }

    // Pass I.3: Use unfiltered stored rows plus real document/credential IDs for exact reconciliation.
    private val docOrCredPostIdsFlow = combine(
        jobRepository.observeAllDocuments(),
        jobRepository.observeSavedCredentialPostIds()
    ) { docs, credPostIds ->
        credPostIds + docs.map { it.postPrimaryId }
    }

    private val dataFlow = combine(
        combine(
            jobRepository.observeActiveFeedPosts(),
            jobRepository.observeAllStoredPosts(),
            docOrCredPostIdsFlow
        ) { active, stored, docOrCredIds -> Triple(active, stored, docOrCredIds) },
        jobRepository.observePipelinePosts(),
        jobRepository.observeLatestScanLog(),
        jobRepository.observeTodayDigest(),
        profileRepository.kitFlow
    ) { (activePosts, allStored, docOrCredIds), pipelinePosts, latestLog, digest, profile ->
        DataTuple(activePosts, allStored, pipelinePosts, latestLog, digest, profile, docOrCredIds)
    }

    private val togglesFlow = combine(
        minVacancyOverride,
        expiringOnly,
        unseenOnly,
        newTodayOnly,
        combine(eligibleOnly, manualCheckOnly) { el, ma -> el to ma }
    ) { minOv, exp, uns, today, (elig, man) ->
        FilterToggles(minOv, exp, uns, today, elig, man)
    }

    private val uiControlsFlow = combine(
        togglesFlow,
        searchQuery,
        isScanning,
        bannerEvent,
        expandedOrgKeys
    ) { t, q, s, ev, expanded ->
        FilterUiTuple(t, q, s, ev, expanded)
    }

    private val mergedRuleReportsFlow = combine(
        circularRuleCache?.reportsByPostId ?: MutableStateFlow(emptyMap()),
        sharedCircularStore?.reportsByPostId ?: MutableStateFlow(emptyMap())
    ) { legacyReports, sharedReports ->
        // Reactive merge: SharedCircularStore is authoritative when both exist.
        legacyReports + sharedReports
    }

    val uiState: StateFlow<HomeUiState> = combine(
        dataFlow,
        settingsRepository.settingsFlow,
        uiControlsFlow,
        mergedRuleReportsFlow,
        dhakaDateKey
    ) { data, settings, ui, ruleReports, _ ->
        buildState(data, settings, ui, ruleReports)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState()
    )

    private fun buildState(
        data: DataTuple,
        settings: ScanSettings,
        ui: FilterUiTuple,
        ruleReports: Map<String, CircularRuleDetectionReport>
    ): HomeUiState {
        val criteria = settings.toFilterCriteria()
        val now = System.currentTimeMillis()
        val qualifications = data.profile.resolvedQualifications()

        val activeNonExpired = data.allPosts.count { p ->
            p.deadlineAt == null || p.deadlineAt >= now
        }

        // Accurate, deduplicated Asia/Dhaka "New Today" set (re-evaluated automatically past midnight).
        val todayKey = dhakaDateKey.value.takeIf { it == DailyDigestCalculator.dateKey(now) }
            ?: DailyDigestCalculator.dateKey(now)
        val discoveredTodayIds = if (data.digest?.dateKey == todayKey) {
            DailyDigestCalculator.decodeIds(data.digest.newPostIdsJson)
        } else {
            emptySet()
        }
        val newTodayIds = NewTodayCalculator.computeNewTodayIds(
            posts = data.allPosts.map {
                NewTodayCandidate(
                    postPrimaryId = it.postPrimaryId,
                    publishedAt = it.publishedAt,
                    deadlineAt = it.deadlineAt,
                    status = it.status,
                    isDismissed = it.isDismissed
                )
            },
            discoveredTodayIds = discoveredTodayIds,
            nowMillis = now,
            hideExpired = settings.hideExpiredInFeed
        )

        val effectiveMinVacancy: Int? = when (val ov = ui.toggles.minVacancyOverride) {
            null -> settings.minVacancyThreshold
            NO_MIN_SENTINEL -> null
            else -> ov
        }

        val filterState = HomeFilterState(
            minVacancy = if (ui.toggles.newTodayOnly) null else effectiveMinVacancy,
            expiringOnly = ui.toggles.expiringOnly,
            unseenOnly = ui.toggles.unseenOnly,
            eligibleOnly = ui.toggles.eligibleOnly,
            manualCheckOnly = ui.toggles.manualCheckOnly,
            searchQuery = ui.query
        )

        val eligibilityMap = data.allPosts.associate { post ->
            val req = CircularEducationRequirement.decode(post.educationReqJson)
            post.postPrimaryId to EligibilityMatcher.evaluate(qualifications, req)
        }

        val filtered = data.allPosts.filter { entity ->
            if (ui.toggles.newTodayOnly && entity.postPrimaryId !in newTodayIds) {
                return@filter false
            }

            if (ui.toggles.newTodayOnly) {
                val query = ui.query.trim().lowercase()
                if (query.isNotEmpty()) {
                    val match = entity.postTitle.lowercase().contains(query) ||
                        entity.postTitleBn?.lowercase()?.contains(query) == true ||
                        entity.orgName.lowercase().contains(query) ||
                        entity.shortName?.lowercase()?.contains(query) == true
                    if (!match) return@filter false
                }
                if (ui.toggles.expiringOnly) {
                    val deadline = entity.deadlineAt ?: return@filter false
                    if (deadline <= now || (deadline - now) > FeedFilterHelper.EXPIRING_WINDOW_MILLIS) return@filter false
                }
                if (ui.toggles.unseenOnly) {
                    if (entity.seenAt != null) return@filter false
                }
                return@filter true
            }

            val filterable = FilterablePost(
                postTitle = entity.postTitle,
                postTitleBn = entity.postTitleBn,
                orgName = if (entity.shortName.isNullOrBlank()) entity.orgName else "${entity.orgName} ${entity.shortName}",
                parsedVacancy = entity.parsedVacancy,
                deadlineAt = entity.deadlineAt
            )
            FeedFilterHelper.matches(
                post = filterable,
                seenAt = entity.seenAt,
                firstSeenAt = entity.firstSeenAt,
                status = entity.status,
                isEligible = eligibilityMap[entity.postPrimaryId]?.status == EligibilityStatus.LIKELY_ELIGIBLE,
                keywordCriteria = criteria,
                filter = filterState,
                lastAcknowledgedEpochMillis = settings.lastAcknowledgedFeedEpochMillis,
                hideExpired = settings.hideExpiredInFeed,
                nowMillis = now
            )
        }.sortedWith(
            // Pass I Section 8: Expiring view MUST sort earliest upcoming deadline first!
            if (ui.toggles.expiringOnly) PostReconciler.EARLIEST_EXPIRY_FIRST
            else NEWEST_FIRST_COMPARATOR
        )

        val reconciliation = PostReconciler.reconcile(
            storedPosts = data.allStoredPosts,
            livePostIds = settings.lastLivePostIds,
            postsWithDocsOrCreds = data.postsWithDocsOrCreds,
            nowMillis = now
        )

        // Group filtered posts into expandable organization folders.
        // Compute total non-expired posts per org so headers can report `3 of 5 posts` honestly!
        val orgTotalCounts = data.allPosts
            .filter { p -> !settings.hideExpiredInFeed || p.deadlineAt == null || p.deadlineAt >= now || p.status != ApplicationStatus.DISCOVERED }
            .groupingBy { OrganizationGrouper.normalizeOrgKey(it.shortName, it.orgName) }
            .eachCount()

        // When Expiring is active, order orgs by their earliest upcoming deadline first!
        val orgGroups = OrganizationGrouper.group(
            posts = filtered,
            shortNameOf = { it.shortName },
            orgNameOf = { it.orgName },
            publishedAtOf = { it.publishedAt },
            firstSeenAtOf = { it.firstSeenAt },
            postIdOf = { it.postPrimaryId },
            markedOrgKeys = settings.markedOrgKeys
        ).let { groups ->
            if (ui.toggles.expiringOnly) {
                groups.map { g ->
                    g.copy(posts = g.posts.sortedWith(PostReconciler.EARLIEST_EXPIRY_FIRST))
                }.sortedBy { g ->
                    g.posts.mapNotNull { it.deadlineAt }.minOrNull() ?: Long.MAX_VALUE
                }
            } else groups
        }

        // Schedule persistent WorkManager preload once per feed lifecycle when empty cache slots exist
        // so freshly scanned posts (even without circularPdfUrl yet) get resolved & preloaded on Wi-Fi!
        if (!didPreloadInitialBatch && filtered.isNotEmpty() && preloadManager != null) {
            didPreloadInitialBatch = true
            if (!preloadManager.isCacheFull()) {
                val scheduler = onRequestBackgroundPreload
                if (scheduler != null) {
                    scheduler("feed_initial")
                } else {
                    val preloadables = filtered.map { p ->
                        PreloadCandidate(
                            postPrimaryId = p.postPrimaryId,
                            circularPdfUrl = p.circularPdfUrl,
                            publishedAt = p.publishedAt,
                            deadlineAt = p.deadlineAt,
                            circularId = p.circularId,
                            orgKey = p.shortName?.takeIf { it.isNotBlank() } ?: p.orgName
                        )
                    }
                    preloadManager.preloadCandidates(
                        preloadables,
                        maxItems = CircularPreloadManager.MAX_CACHED_CIRCULARS,
                        triggerSource = "feed_initial"
                    )
                }
            }
        }

        val savedCount = data.pipelinePosts.count { it.status == ApplicationStatus.SAVED }
        val lastFailed = data.latestLog != null && data.latestLog.status != JobRepository.STATUS_SUCCESS

        return HomeUiState(
            posts = filtered,
            orgGroups = orgGroups,
            orgTotalCounts = orgTotalCounts,
            expandedOrgKeys = ui.expandedOrgKeys,
            markedOrgKeys = settings.markedOrgKeys,
            eligibilityByPostId = eligibilityMap,
            ruleReportsByPostId = ruleReports,
            reconciliation = reconciliation,
            latestScanLog = data.latestLog,
            lastScanFailed = lastFailed,
            filterState = filterState.copy(minVacancy = effectiveMinVacancy),
            newTodayOnly = ui.toggles.newTodayOnly,
            minVacancyThreshold = effectiveMinVacancy ?: settings.minVacancyThreshold,
            hideExpired = settings.hideExpiredInFeed,
            scanEnabled = settings.scanEnabled,
            nextScheduledEpochMillis = settings.nextScheduledEpochMillis,
            isScanning = ui.scanning,
            bannerEvent = ui.event,
            sourceAvailableCount = settings.lastSourceAvailableCount,
            totalStoredPosts = data.allStoredPosts.size,
            activeNonExpiredStoredCount = activeNonExpired,
            filteredCount = filtered.size,
            displayedCount = filtered.size,
            newTodayCount = newTodayIds.size,
            savedCount = savedCount,
            notifBannerDismissed = settings.notifBannerDismissed
        )
    }

    fun toggleOrgExpanded(orgKey: String) {
        val current = expandedOrgKeys.value
        expandedOrgKeys.value = if (orgKey in current) current - orgKey else current + orgKey
    }

    /**
     * Local-only organization marking (Pass H Part 2.4):
     * - Persists mark locally in DataStore (`markedOrgKeys`).
     * - Automatically collapses the folder when newly marked.
     * - Keeps folder manually expandable without removing the mark.
     * - NEVER deletes, archives, changes app status, modifies Drive, or triggers network calls.
     */
    fun toggleOrgMarked(orgKey: String) {
        viewModelScope.launch {
            val nowMarked = settingsRepository.toggleMarkedOrg(orgKey)
            if (nowMarked) {
                expandedOrgKeys.value = expandedOrgKeys.value - orgKey
            }
        }
    }

    fun preloadOnScroll(visibleEndIndex: Int) {
        val pm = preloadManager ?: return
        if (pm.isCacheFull()) return
        val currentGroups = uiState.value.orgGroups
        if (currentGroups.isEmpty()) return
        val next = selectScrollPreloadCandidates(
            posts = currentGroups.drop(visibleEndIndex.coerceAtLeast(0)).flatMap { it.posts },
            nowMillis = System.currentTimeMillis(),
            limit = 2
        )
        if (next.isNotEmpty()) {
            pm.preloadCandidates(next, maxItems = 2, triggerSource = "scroll")
        }
    }

    fun toggleNewToday() {
        val next = !newTodayOnly.value
        newTodayOnly.value = next
        if (next) {
            expiringOnly.value = false
            unseenOnly.value = false
            eligibleOnly.value = false
            manualCheckOnly.value = false
        }
    }

    fun toggleExpiring() {
        expiringOnly.value = !expiringOnly.value
    }

    fun toggleUnseen() {
        unseenOnly.value = !unseenOnly.value
    }

    fun clearSecondaryToggles() {
        newTodayOnly.value = false
        eligibleOnly.value = false
        manualCheckOnly.value = false
    }

    fun showUnseenOnly() {
        newTodayOnly.value = false
        unseenOnly.value = true
        expiringOnly.value = false
        eligibleOnly.value = false
        manualCheckOnly.value = false
    }

    fun selectFilter(filter: FeedFilter) {
        when (filter) {
            FeedFilter.QUALIFYING -> clearSecondaryToggles()
            FeedFilter.ELIGIBLE -> {
                eligibleOnly.value = !eligibleOnly.value
                if (eligibleOnly.value) manualCheckOnly.value = false
            }
            FeedFilter.UNSEEN -> showUnseenOnly()
            FeedFilter.EXPIRING_SOON -> {
                newTodayOnly.value = false
                expiringOnly.value = true
                eligibleOnly.value = false
                manualCheckOnly.value = false
            }
            FeedFilter.MANUAL_CHECK -> {
                manualCheckOnly.value = !manualCheckOnly.value
                if (manualCheckOnly.value) eligibleOnly.value = false
            }
        }
    }

    fun setMinVacancyThreshold(threshold: Int) {
        val coerced = threshold.coerceIn(FeedFilterHelper.MIN_CUSTOM_VACANCY, FeedFilterHelper.MAX_CUSTOM_VACANCY)
        newTodayOnly.value = false
        minVacancyOverride.value = coerced
        manualCheckOnly.value = false
        viewModelScope.launch {
            settingsRepository.setMinVacancyThreshold(coerced)
        }
    }

    fun clearMinVacancyFilter() {
        newTodayOnly.value = false
        minVacancyOverride.value = NO_MIN_SENTINEL
        manualCheckOnly.value = false
    }

    fun updateSearchQuery(query: String) {
        searchQuery.value = query
    }

    fun onPostOpened(post: JobPostEntity) {
        preloadManager?.preloadPriority(
            postPrimaryId = post.postPrimaryId,
            pdfUrl = post.circularPdfUrl,
            forceIgnoreWindow = true,
            circularId = post.circularId
        )
        viewModelScope.launch { jobRepository.markPostSeen(post.postPrimaryId) }
    }

    fun refreshOnForegroundIfNeeded(
        isOnline: Boolean,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        viewModelScope.launch {
            val s = settingsRepository.getSettings()
            val decision = com.getajob.tracker.domain.FeedAutoRefreshPolicy.evaluate(
                nowEpochMillis = nowEpochMillis,
                lastSuccessfulScanMillis = s.lastSuccessfulScanEpochMillis,
                lastAttemptMillis = lastAutoRefreshAttemptMillis,
                isCurrentlyScanning = isScanning.value,
                isOnline = isOnline
            )
            when (decision) {
                com.getajob.tracker.domain.FeedAutoRefreshPolicy.Decision.DEFER_OFFLINE -> {
                    pendingRetryWhenOnline = true
                }
                com.getajob.tracker.domain.FeedAutoRefreshPolicy.Decision.REFRESH_NOW -> {
                    pendingRetryWhenOnline = false
                    runBackgroundFeedRefresh(nowEpochMillis)
                }
                else -> Unit
            }
        }
    }

    fun onConnectivityRestored(
        isOnline: Boolean,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        if (!pendingRetryWhenOnline || !isOnline) return
        viewModelScope.launch {
            val s = settingsRepository.getSettings()
            if (com.getajob.tracker.domain.FeedAutoRefreshPolicy.shouldRetryOnConnectivityRestored(
                    pendingRetryWhenOnline = pendingRetryWhenOnline,
                    isOnline = isOnline,
                    isCurrentlyScanning = isScanning.value,
                    nowEpochMillis = nowEpochMillis,
                    lastSuccessfulScanMillis = s.lastSuccessfulScanEpochMillis,
                    lastAttemptMillis = lastAutoRefreshAttemptMillis
                )
            ) {
                pendingRetryWhenOnline = false
                runBackgroundFeedRefresh(nowEpochMillis)
            }
        }
    }

    private suspend fun runBackgroundFeedRefresh(nowEpochMillis: Long) {
        if (isScanning.value) return
        lastAutoRefreshAttemptMillis = nowEpochMillis
        isScanning.value = true
        try {
            // Silent background refresh: never gated on POST_NOTIFICATIONS, never clears cached posts on failure.
            when (val outcome = jobRepository.runScan()) {
                is ScanOutcome.Success -> {
                    pendingRetryWhenOnline = false
                    val eval = outcome.evaluation
                    if (eval.newPosts.isNotEmpty() || eval.isBaselineScan || preloadManager?.isCacheFull() == false) {
                        onRequestBackgroundPreload?.invoke(com.getajob.tracker.worker.CircularPreloadWorker.SOURCE_REFRESH)
                    }
                }
                is ScanOutcome.Failure -> {
                    pendingRetryWhenOnline = true
                }
            }
        } finally {
            isScanning.value = false
        }
    }

    fun dismissNotificationReminder() {
        viewModelScope.launch { settingsRepository.setNotifBannerDismissed(true) }
    }

    fun clearNotificationReminderDismissal() {
        viewModelScope.launch { settingsRepository.setNotifBannerDismissed(false) }
    }

    fun scanNow() {
        if (isScanning.value) return
        // Pass I.3 Section 11: Every manual refresh collapses all organization folders while keeping marks persistent!
        expandedOrgKeys.value = emptySet()
        pendingRetryWhenOnline = false
        lastAutoRefreshAttemptMillis = System.currentTimeMillis()
        viewModelScope.launch {
            isScanning.value = true
            bannerEvent.value = null
            when (val outcome = jobRepository.runScan()) {
                is ScanOutcome.Success -> {
                    val eval = outcome.evaluation
                    bannerEvent.value = if (eval.isBaselineScan) {
                        HomeBannerEvent.BaselineSync(outcome.totalFetched, eval.baselineQualifyingCount)
                    } else {
                        HomeBannerEvent.DeltaSync(outcome.totalFetched, eval.newPosts.size)
                    }
                    // Trigger persistent WorkManager preload for newly discovered/eligible posts!
                    if (eval.newPosts.isNotEmpty() || eval.isBaselineScan || preloadManager?.isCacheFull() == false) {
                        onRequestBackgroundPreload?.invoke(com.getajob.tracker.worker.CircularPreloadWorker.SOURCE_REFRESH)
                    }
                }
                is ScanOutcome.Failure -> {
                    bannerEvent.value = HomeBannerEvent.ScanFailed(outcome.status)
                }
            }
            isScanning.value = false
        }
    }

    fun markAllSeen() {
        viewModelScope.launch {
            jobRepository.markAllPostsSeen()
            bannerEvent.value = HomeBannerEvent.AllMarkedSeen
        }
    }

    fun clearBannerEvent() {
        bannerEvent.value = null
    }

    fun toggleSave(post: JobPostEntity) {
        viewModelScope.launch { jobRepository.toggleSave(post) }
    }

    private data class DataTuple(
        val allPosts: List<JobPostEntity>,
        val allStoredPosts: List<JobPostEntity>,
        val pipelinePosts: List<JobPostEntity>,
        val latestLog: ScanLogEntity?,
        val digest: DailyDigestEntity?,
        val profile: FormFillKit,
        val postsWithDocsOrCreds: Set<String>
    )

    private data class FilterToggles(
        val minVacancyOverride: Int?,
        val expiringOnly: Boolean,
        val unseenOnly: Boolean,
        val newTodayOnly: Boolean,
        val eligibleOnly: Boolean,
        val manualCheckOnly: Boolean
    )

    private data class FilterUiTuple(
        val toggles: FilterToggles,
        val query: String,
        val scanning: Boolean,
        val event: HomeBannerEvent?,
        val expandedOrgKeys: Set<String>
    )

    companion object {
        private const val NO_MIN_SENTINEL = -1

        val NEWEST_FIRST_COMPARATOR: Comparator<JobPostEntity> =
            compareByDescending<JobPostEntity> { it.publishedAt ?: Long.MIN_VALUE }
                .thenByDescending { it.firstSeenAt }
                .thenByDescending { it.postPrimaryId }

        /**
         * Defect #3 fix: filter eligible candidates -> normalize & deduplicate by canonical
         * circular identity (`circularId` -> normalized `sourceUrl` -> `postPrimaryId`) ->
         * THEN apply `.take(limit)` so sibling posts consume ONE slot, not two.
         */
        fun selectScrollPreloadCandidates(
            posts: List<JobPostEntity>,
            nowMillis: Long,
            limit: Int = 2
        ): List<PreloadCandidate> {
            val weekStart = nowMillis - CircularPreloadManager.PRELOAD_WINDOW_MILLIS
            return CircularPreloadManager.orderByOrganizationDiversity(
                posts
                    .asSequence()
                    .filter { p ->
                        !p.isDismissed &&
                            (p.deadlineAt == null || p.deadlineAt >= nowMillis) &&
                            (p.publishedAt == null || p.publishedAt >= weekStart) &&
                            (p.circularPdfUrl.isNullOrBlank() || p.circularPdfUrl.startsWith("https://", ignoreCase = true))
                    }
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
            ).take(limit)
        }

        fun factory(
            jobRepository: JobRepository,
            settingsRepository: SettingsRepository,
            profileRepository: FormFillKitRepository,
            preloadManager: CircularPreloadManager? = null,
            circularRuleCache: CircularRuleCache? = null,
            sharedCircularStore: SharedCircularStore? = null,
            onRequestBackgroundPreload: ((String) -> Unit)? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return FeedViewModel(
                    jobRepository,
                    settingsRepository,
                    profileRepository,
                    preloadManager,
                    circularRuleCache,
                    sharedCircularStore,
                    onRequestBackgroundPreload
                ) as T
            }
        }
    }
}
