package com.getajob.tracker.data.repository

import androidx.room.withTransaction
import com.getajob.tracker.data.local.AppDatabase
import com.getajob.tracker.data.local.DailyDigestEntity
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.ScanLogEntity
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.AlljobsApiClient
import com.getajob.tracker.data.remote.AlljobsApiException
import com.getajob.tracker.data.remote.AlljobsMediaHelper
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.DailyDigestCalculator
import com.getajob.tracker.domain.DailyDigestDecision
import com.getajob.tracker.domain.DailyDigestState
import com.getajob.tracker.domain.DateTimeParser
import com.getajob.tracker.domain.ExistingJobSnapshot
import com.getajob.tracker.domain.IncomingJobPost
import com.getajob.tracker.domain.ScanEvaluationResult
import com.getajob.tracker.domain.ScanEvaluator
import com.getajob.tracker.worker.ApplicationAlertScheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed class ScanOutcome {
    data class Success(
        val totalFetched: Int,
        val evaluation: ScanEvaluationResult,
        val minVacancyThreshold: Int,
        val digestDecision: DailyDigestDecision? = null
    ) : ScanOutcome()

    data class Failure(
        val status: String,
        val message: String
    ) : ScanOutcome()
}

class JobRepository(
    private val databaseProvider: suspend () -> AppDatabase,
    private val apiClient: AlljobsApiClient,
    private val settingsRepository: SettingsRepository,
    private val alertScheduler: ApplicationAlertScheduler
) {
    private val scanMutex = Mutex()

    fun observeActiveFeedPosts(): Flow<List<JobPostEntity>> = flow {
        emitAll(databaseProvider().jobPostDao().observeActiveFeedPosts())
    }

    fun observeAllStoredPosts(): Flow<List<JobPostEntity>> = flow {
        emitAll(databaseProvider().jobPostDao().observeAllStoredPosts())
    }

    fun observePipelinePosts(): Flow<List<JobPostEntity>> = flow {
        emitAll(databaseProvider().jobPostDao().observePipelinePosts())
    }

    fun observeJobById(postPrimaryId: String): Flow<JobPostEntity?> = flow {
        emitAll(databaseProvider().jobPostDao().observeById(postPrimaryId))
    }

    fun observeCredential(postPrimaryId: String): Flow<JobCredentialEntity?> = flow {
        emitAll(databaseProvider().jobCredentialDao().observeByPostId(postPrimaryId))
    }

    fun observeAllCredentials(): Flow<List<JobCredentialEntity>> = flow {
        emitAll(databaseProvider().jobCredentialDao().observeAll())
    }

    fun observeSavedCredentialPostIds(): Flow<Set<String>> = flow {
        emitAll(
            databaseProvider().jobCredentialDao().observeAllSavedPostIds().map { it.toSet() }
        )
    }

    fun observeDriveDocuments(postPrimaryId: String): Flow<List<DriveDocumentEntity>> = flow {
        emitAll(databaseProvider().driveDocumentDao().observeByPostId(postPrimaryId))
    }

    fun observeAllDocuments(): Flow<List<DriveDocumentEntity>> = flow {
        emitAll(databaseProvider().driveDocumentDao().observeAllDocuments())
    }

    fun observeInboxDocuments(): Flow<List<InboxDocumentEntity>> = flow {
        emitAll(databaseProvider().inboxDocumentDao().observeAll())
    }

    suspend fun upsertInboxDocument(doc: InboxDocumentEntity): Long {
        val result = databaseProvider().inboxDocumentDao().upsert(doc)
        return if (result > 0L) result else doc.id
    }

    suspend fun getInboxDocumentById(id: Long): InboxDocumentEntity? =
        databaseProvider().inboxDocumentDao().getById(id)

    suspend fun deleteInboxDocument(id: Long) {
        databaseProvider().inboxDocumentDao().deleteById(id)
    }

    suspend fun findPotentialDuplicate(
        postPrimaryId: String,
        stage: com.getajob.tracker.domain.DocumentStage,
        sizeBytes: Long
    ): DriveDocumentEntity? =
        databaseProvider().driveDocumentDao().findPotentialDuplicate(postPrimaryId, stage, sizeBytes)

    suspend fun getAllJobsSnapshot(): List<JobPostEntity> =
        databaseProvider().jobPostDao().getAllSnapshot()

    fun observeLatestScanLog(): Flow<ScanLogEntity?> = flow {
        emitAll(databaseProvider().scanLogDao().observeLatest())
    }

    fun observeRecentScanLogs(): Flow<List<ScanLogEntity>> = flow {
        emitAll(databaseProvider().scanLogDao().observeRecent())
    }

    fun observeTodayDigest(nowEpochMillis: Long = System.currentTimeMillis()): Flow<DailyDigestEntity?> = flow {
        val dateKey = DailyDigestCalculator.dateKey(nowEpochMillis)
        emitAll(databaseProvider().dailyDigestDao().observeByDate(dateKey))
    }

    /** Returns only visible recruitments (excludes active `PENDING`/`PARTIAL` deletions). */
    suspend fun getVisibleJobsSnapshot(): List<JobPostEntity> {
        val db = databaseProvider()
        val activePendingIds = db.pendingDeletionDao().getActivePendingIds().toSet()
        return db.jobPostDao().getAllSnapshot().filter { it.postPrimaryId !in activePendingIds }
    }

    suspend fun getVisibleJobById(postPrimaryId: String): JobPostEntity? {
        val db = databaseProvider()
        val pending = db.pendingDeletionDao().getByPostId(postPrimaryId)
        if (pending != null && pending.status != com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED) {
            return null
        }
        return db.jobPostDao().getById(postPrimaryId)
    }

    suspend fun getKnownUserIdsByPost(): Map<String, String> {
        val db = databaseProvider()
        val activePendingIds = db.pendingDeletionDao().getActivePendingIds().toSet()
        val visiblePostIds = db.jobPostDao().getAllSnapshot()
            .asSequence()
            .map { it.postPrimaryId }
            .filter { it !in activePendingIds }
            .toSet()
        // Include ALL visible saved credentials (even if post status is still DISCOVERED)
        // so duplicate checks & matching never miss a saved record.
        return db.jobCredentialDao().getAllSnapshot()
            .filter { it.postPrimaryId in visiblePostIds && it.userId.isNotBlank() }
            .associate { it.postPrimaryId to it.userId }
    }

    suspend fun getVisibleCredentialByPostId(postPrimaryId: String): JobCredentialEntity? {
        val db = databaseProvider()
        val pending = db.pendingDeletionDao().getByPostId(postPrimaryId)
        if (pending != null && pending.status != com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED) {
            return null
        }
        if (db.jobPostDao().getById(postPrimaryId) == null) return null
        return db.jobCredentialDao().getByPostId(postPrimaryId)
    }

    suspend fun applyAdmitCardDetails(
        postPrimaryId: String,
        examDateAt: Long?,
        rollNumber: String?,
        examVenue: String?,
        reportingTimeText: String?,
        examInstructions: String?,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        val db = databaseProvider()
        db.jobPostDao().updateAdmitCardDetails(
            postPrimaryId = postPrimaryId,
            examDateAt = examDateAt,
            rollNumber = rollNumber?.trim()?.takeIf { it.isNotEmpty() },
            examVenue = examVenue?.trim()?.takeIf { it.isNotEmpty() },
            reportingTimeText = reportingTimeText?.trim()?.takeIf { it.isNotEmpty() },
            examInstructions = examInstructions?.trim()?.takeIf { it.isNotEmpty() }
        )
        if (examDateAt != null) {
            alertScheduler.scheduleExamAlerts(postPrimaryId, examDateAt, nowEpochMillis)
        }
    }

    suspend fun saveCircularEducationRequirement(
        postPrimaryId: String,
        educationReqJson: String?,
        openingAt: Long? = null
    ) {
        databaseProvider().jobPostDao().updateEducationRequirement(postPrimaryId, educationReqJson, openingAt)
    }

    suspend fun getCredentialByPostId(postPrimaryId: String): JobCredentialEntity? =
        databaseProvider().jobCredentialDao().getByPostId(postPrimaryId)

    suspend fun runScan(nowEpochMillis: Long = System.currentTimeMillis()): ScanOutcome =
        scanMutex.withLock {
            val db = databaseProvider()
            val postDao = db.jobPostDao()
            val logDao = db.scanLogDao()
            val settings = settingsRepository.getSettings()
            val criteria = settings.toFilterCriteria()
            settingsRepository.setLastSourceScanMeta(availableCount = null, status = STATUS_RUNNING)

            try {
                val fetched = apiClient.fetchAllPublishedGovtJobs()
                val existingSnapshots = postDao.getAllSnapshot().associate { entity ->
                    entity.postPrimaryId to ExistingJobSnapshot(
                        postPrimaryId = entity.postPrimaryId,
                        deadlineAt = entity.deadlineAt,
                        status = entity.status,
                        isDismissed = entity.isDismissed
                    )
                }

                val evaluation = ScanEvaluator.evaluate(fetched, existingSnapshots, criteria)
                // Ordinary scans must NOT resurrect intentionally deleted (tombstoned) recruitments
                // or emit ghost digest/notification entries for them.
                val tombstoneIds = db.pendingDeletionDao().getAllTombstoneIds().toSet()
                val newPostsExcludingTombstones = excludeTombstonedNewPosts(evaluation.newPosts, tombstoneIds)
                val qualifyingExcludingTombstones = excludeTombstonedNewPosts(evaluation.qualifyingNewPosts, tombstoneIds)
                val effectiveEvaluation = if (tombstoneIds.isEmpty()) {
                    evaluation
                } else {
                    evaluation.copy(
                        newPosts = newPostsExcludingTombstones,
                        qualifyingNewPosts = qualifyingExcludingTombstones
                    )
                }

                val todayDhaka = DailyDigestCalculator.dateKey(nowEpochMillis)
                val newEntities = newPostsExcludingTombstones.map {
                    it.toEntity(firstSeenAt = nowEpochMillis).copy(discoveredDateDhaka = todayDhaka)
                }
                if (newEntities.isNotEmpty()) {
                    postDao.insertAllIgnore(newEntities)
                }

                val existingIds = existingSnapshots.keys
                for (post in evaluation.deduplicatedPosts) {
                    if (post.postPrimaryId in existingIds) {
                        val existing = existingSnapshots[post.postPrimaryId]
                        postDao.refreshRemoteFields(
                            postPrimaryId = post.postPrimaryId,
                            orgName = post.orgName,
                            shortName = post.shortName,
                            postTitle = post.postTitle,
                            postTitleBn = post.postTitleBn,
                            rawVacancyText = post.rawVacancyText,
                            parsedVacancy = post.parsedVacancy,
                            applicationUrl = post.applicationUrl,
                            publishedAt = post.publishedAt,
                            deadlineAt = post.deadlineAt
                        )
                        // Reschedule SAVED_48H reminder if a tracked SAVED job's deadline changed.
                        if (existing != null &&
                            existing.status == ApplicationStatus.SAVED &&
                            !existing.isDismissed &&
                            post.deadlineAt != existing.deadlineAt
                        ) {
                            alertScheduler.scheduleSavedDeadlineAlert(
                                postPrimaryId = post.postPrimaryId,
                                deadlineAtEpochMillis = post.deadlineAt,
                                nowEpochMillis = nowEpochMillis
                            )
                        }
                    }
                }

                // On first baseline scan, set acknowledged marker so initial backfill isn't flagged as Unseen.
                if (evaluation.isBaselineScan) {
                    settingsRepository.setLastAcknowledgedFeedEpochMillis(nowEpochMillis)
                }

                // Update persistent daily digest anchored to Asia/Dhaka.
                val digestDao = db.dailyDigestDao()
                val prevDigest = digestDao.getByDate(todayDhaka)?.let { row ->
                    DailyDigestState(
                        dateKey = row.dateKey,
                        newPostIds = DailyDigestCalculator.decodeIds(row.newPostIdsJson),
                        lastNotifiedHash = row.lastNotifiedHash,
                        lastScanStatus = row.lastScanStatus,
                        updatedAt = row.updatedAt
                    )
                }
                val decision = DailyDigestCalculator.applyScanSuccess(
                    previous = prevDigest,
                    nowEpochMillis = nowEpochMillis,
                    newlyDiscoveredQualifyingIds = effectiveEvaluation.qualifyingNewPosts.map { it.postPrimaryId },
                    isBaselineScan = effectiveEvaluation.isBaselineScan
                )
                digestDao.upsert(
                    DailyDigestEntity(
                        dateKey = decision.nextState.dateKey,
                        newPostIdsJson = DailyDigestCalculator.encodeIds(decision.nextState.newPostIds),
                        lastNotifiedHash = decision.nextState.lastNotifiedHash,
                        lastScanStatus = decision.nextState.lastScanStatus,
                        updatedAt = decision.nextState.updatedAt
                    )
                )

                val qualifyingLogged = if (effectiveEvaluation.isBaselineScan) {
                    effectiveEvaluation.baselineQualifyingCount
                } else {
                    effectiveEvaluation.qualifyingNewPosts.size
                }

                val scanStatusLabel = if (effectiveEvaluation.newPosts.isNotEmpty() && !effectiveEvaluation.isBaselineScan) {
                    STATUS_COMPLETED_NEW
                } else {
                    STATUS_COMPLETED_NO_NEW
                }
                settingsRepository.setLastSourceScanMeta(
                    availableCount = effectiveEvaluation.deduplicatedPosts.size,
                    status = scanStatusLabel,
                    livePostIds = effectiveEvaluation.deduplicatedPosts.map { it.postPrimaryId }.toSet()
                )

                logDao.insert(
                    ScanLogEntity(
                        ranAt = nowEpochMillis,
                        totalPostsFetched = effectiveEvaluation.deduplicatedPosts.size,
                        qualifyingNewPosts = qualifyingLogged,
                        status = STATUS_SUCCESS,
                        errorMessage = null,
                        newPostsCount = effectiveEvaluation.newPosts.size,
                        digestDateDhaka = todayDhaka
                    )
                )

                ScanOutcome.Success(
                    totalFetched = effectiveEvaluation.deduplicatedPosts.size,
                    evaluation = effectiveEvaluation,
                    minVacancyThreshold = settings.minVacancyThreshold,
                    digestDecision = decision
                )
            } catch (e: AlljobsApiException.InvalidResponse) {
                val todayDhaka = DailyDigestCalculator.dateKey(nowEpochMillis)
                val digestDao = db.dailyDigestDao()
                val prev = digestDao.getByDate(todayDhaka)?.let { row ->
                    DailyDigestState(row.dateKey, DailyDigestCalculator.decodeIds(row.newPostIdsJson), row.lastNotifiedHash, row.lastScanStatus, row.updatedAt)
                }
                val failedState = DailyDigestCalculator.applyScanFailure(prev, nowEpochMillis, STATUS_PARSE_ERROR)
                digestDao.upsert(
                    DailyDigestEntity(
                        failedState.dateKey,
                        DailyDigestCalculator.encodeIds(failedState.newPostIds),
                        failedState.lastNotifiedHash,
                        failedState.lastScanStatus,
                        failedState.updatedAt
                    )
                )
                settingsRepository.setLastSourceScanMeta(availableCount = null, status = STATUS_FAILED)
                logDao.insert(
                    ScanLogEntity(
                        ranAt = nowEpochMillis,
                        totalPostsFetched = 0,
                        qualifyingNewPosts = 0,
                        status = STATUS_PARSE_ERROR,
                        errorMessage = e.message?.take(200),
                        newPostsCount = 0,
                        digestDateDhaka = todayDhaka
                    )
                )
                ScanOutcome.Failure(STATUS_PARSE_ERROR, e.message ?: "Invalid server response")
            } catch (e: Exception) {
                val todayDhaka = DailyDigestCalculator.dateKey(nowEpochMillis)
                val digestDao = db.dailyDigestDao()
                val prev = digestDao.getByDate(todayDhaka)?.let { row ->
                    DailyDigestState(row.dateKey, DailyDigestCalculator.decodeIds(row.newPostIdsJson), row.lastNotifiedHash, row.lastScanStatus, row.updatedAt)
                }
                val failedState = DailyDigestCalculator.applyScanFailure(prev, nowEpochMillis, STATUS_NETWORK_ERROR)
                digestDao.upsert(
                    DailyDigestEntity(
                        failedState.dateKey,
                        DailyDigestCalculator.encodeIds(failedState.newPostIds),
                        failedState.lastNotifiedHash,
                        failedState.lastScanStatus,
                        failedState.updatedAt
                    )
                )
                settingsRepository.setLastSourceScanMeta(availableCount = null, status = STATUS_FAILED)
                logDao.insert(
                    ScanLogEntity(
                        ranAt = nowEpochMillis,
                        totalPostsFetched = 0,
                        qualifyingNewPosts = 0,
                        status = STATUS_NETWORK_ERROR,
                        errorMessage = e.message?.take(200),
                        newPostsCount = 0,
                        digestDateDhaka = todayDhaka
                    )
                )
                ScanOutcome.Failure(STATUS_NETWORK_ERROR, e.message ?: "Network error")
            }
        }

    /**
     * Lazily fetches public-details on demand when viewing JobDetail and persists enriched
     * circular/admit/notice/result metadata to Room for offline access.
     */
    suspend fun fetchAndPersistPublicDetails(
        postPrimaryId: String,
        forceRefresh: Boolean = false
    ): Result<Unit> {
        val idLong = postPrimaryId.toLongOrNull()
            ?: return Result.failure(IllegalArgumentException("Invalid job_primary_id"))
        val db = databaseProvider()
        val existing = db.jobPostDao().getById(postPrimaryId)
            ?: return Result.failure(IllegalStateException("Post not found"))

        if (!forceRefresh && !existing.circularPdfUrl.isNullOrBlank() && !existing.circularId.isNullOrBlank()) {
            return Result.success(Unit)
        }

        return runCatching {
            val details = apiClient.fetchPublicDetails(idLong)
            val circularPdfUrl = AlljobsMediaHelper.resolveUrl(details.advertisementFile)
            val admitCardUrl = AlljobsMediaHelper.resolveUrl(details.admitCardUpload)
                ?: details.downloadUrl?.trim()?.takeIf { it.isNotEmpty() }
            val noticeUrl = AlljobsMediaHelper.resolveUrl(details.noticeUpload)
                ?: details.noticeDownloadUrl?.trim()?.takeIf { it.isNotEmpty() }
            val resultUrl = AlljobsMediaHelper.resolveUrl(details.resultUpload)
            val circularId = details.advertisementNo?.trim()?.takeIf { it.isNotEmpty() }
            val applicationUrl = details.applicationSite?.trim()?.takeIf { it.isNotEmpty() }
            val deadlineAt = DateTimeParser.parseIsoToEpochMillis(details.deadlineDate)

            db.jobPostDao().updateEnrichedDetails(
                postPrimaryId = postPrimaryId,
                circularId = circularId,
                circularPdfUrl = circularPdfUrl,
                admitCardUrl = admitCardUrl,
                noticeUrl = noticeUrl,
                resultUrl = resultUrl,
                applicationUrl = applicationUrl,
                deadlineAt = deadlineAt
            )
        }
    }

    suspend fun toggleSave(post: JobPostEntity): Boolean {
        val db = databaseProvider()
        val currentStatus = db.jobPostDao().getById(post.postPrimaryId)?.status ?: post.status
        val nextStatus = resolveToggleSaveTarget(currentStatus) ?: return false
        updateApplicationStatus(post.postPrimaryId, nextStatus)
        return true
    }

    suspend fun updateApplicationStatus(
        postPrimaryId: String,
        newStatus: ApplicationStatus,
        customFormSubmittedAt: Long? = null,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        val db = databaseProvider()
        val existing = db.jobPostDao().getById(postPrimaryId) ?: return
        val normalized = newStatus.normalizedForUi()

        db.jobPostDao().updateStatusAndFeeWindow(
            postPrimaryId = postPrimaryId,
            status = normalized,
            formSubmittedAt = customFormSubmittedAt ?: existing.formSubmittedAt,
            feeDeadlineAt = null
        )

        // Always cancel any legacy fee alerts when updating status.
        alertScheduler.cancelFeeAlerts(postPrimaryId)

        when (normalized) {
            ApplicationStatus.SAVED -> {
                alertScheduler.scheduleSavedDeadlineAlert(postPrimaryId, existing.deadlineAt, nowEpochMillis)
            }
            ApplicationStatus.ARCHIVED -> {
                alertScheduler.cancelAllForPost(postPrimaryId)
            }
            else -> {
                alertScheduler.cancelSavedDeadlineAlert(postPrimaryId)
                if (existing.examDateAt != null) {
                    alertScheduler.scheduleExamAlerts(postPrimaryId, existing.examDateAt, nowEpochMillis)
                }
            }
        }
    }

    suspend fun updateExamDate(
        postPrimaryId: String,
        examDateAt: Long?,
        nowEpochMillis: Long = System.currentTimeMillis()
    ) {
        val db = databaseProvider()
        val existing = db.jobPostDao().getById(postPrimaryId) ?: return
        db.jobPostDao().updateExamDate(postPrimaryId, examDateAt)
        if (examDateAt != null && existing.status != ApplicationStatus.ARCHIVED) {
            alertScheduler.scheduleExamAlerts(postPrimaryId, examDateAt, nowEpochMillis)
        } else {
            alertScheduler.cancelExamAlerts(postPrimaryId)
        }
    }

    suspend fun dismissPost(postPrimaryId: String) {
        databaseProvider().jobPostDao().updateDismissed(postPrimaryId, true)
        alertScheduler.cancelSavedDeadlineAlert(postPrimaryId)
    }

    suspend fun markPostSeen(postPrimaryId: String, nowEpochMillis: Long = System.currentTimeMillis()) {
        databaseProvider().jobPostDao().markSeen(postPrimaryId, nowEpochMillis)
    }

    suspend fun markAllPostsSeen(nowEpochMillis: Long = System.currentTimeMillis()) {
        databaseProvider().jobPostDao().markAllSeen(nowEpochMillis)
        settingsRepository.setLastAcknowledgedFeedEpochMillis(nowEpochMillis)
    }

    suspend fun updateNotes(postPrimaryId: String, notes: String?) {
        databaseProvider().jobPostDao().updateNotes(postPrimaryId, notes?.trim()?.takeIf { it.isNotEmpty() })
    }

    suspend fun updateExamDetails(postPrimaryId: String, rollNumber: String?, examVenue: String?) {
        databaseProvider().jobPostDao().updateExamDetails(
            postPrimaryId = postPrimaryId,
            rollNumber = rollNumber?.trim()?.takeIf { it.isNotEmpty() },
            examVenue = examVenue?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    /**
     * Persists credential inside SQLCipher-encrypted Room and reads it back immediately
     * to guarantee durability before any success message is shown.
     * Never logs userId, password, or paymentRef; never stores generic `alljobs.teletalk.com.bd`.
     */
    suspend fun saveCredential(
        postPrimaryId: String,
        teletalkSubdomain: String?,
        userId: String,
        password: String,
        paymentRef: String?
    ): Result<JobCredentialEntity> = runCatching {
        val cleanUser = userId.trim()
        require(cleanUser.isNotEmpty()) { "User ID cannot be empty." }
        val cleanHost = teletalkSubdomain?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("alljobs.teletalk.com.bd", ignoreCase = true)
        }
        val db = databaseProvider()
        val pending = db.pendingDeletionDao().getByPostId(postPrimaryId)
        require(pending == null || pending.status == com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED) {
            "This recruitment is currently pending deletion."
        }
        require(db.jobPostDao().getById(postPrimaryId) != null) {
            "Associated recruitment record no longer exists."
        }
        val entity = JobCredentialEntity(
            postPrimaryId = postPrimaryId,
            teletalkSubdomain = cleanHost,
            userId = cleanUser,
            password = password,
            paymentRef = paymentRef?.trim()?.takeIf { it.isNotEmpty() },
            updatedAt = System.currentTimeMillis()
        )
        val dao = db.jobCredentialDao()
        dao.upsert(entity)
        val persisted = dao.getByPostId(postPrimaryId)
            ?: error("Credential write could not be verified.")
        if (persisted.userId != cleanUser || persisted.password != password) {
            error("Saved credential verification mismatch.")
        }
        persisted
    }

    suspend fun deleteCredential(postPrimaryId: String) {
        databaseProvider().jobCredentialDao().deleteByPostId(postPrimaryId)
    }

    /**
     * Authoritative credential lookup served exclusively through the universal Documents service.
     * Never silently guesses or borrows another recruitment's credentials; flags missing or
     * empty/conflicting records clearly for the Applicant Copy downloader.
     */
    suspend fun getCredentialDocumentForPost(
        postPrimaryId: String
    ): com.getajob.tracker.domain.CredentialDocumentLookup {
        val dao = databaseProvider().jobCredentialDao()
        val cred = dao.getByPostId(postPrimaryId)
            ?: return com.getajob.tracker.domain.CredentialDocumentLookup.Missing
        if (cred.userId.isBlank() || cred.password.isBlank()) {
            return com.getajob.tracker.domain.CredentialDocumentLookup.Missing
        }
        return com.getajob.tracker.domain.CredentialDocumentLookup.Found(
            postPrimaryId = cred.postPrimaryId,
            userId = cred.userId,
            password = cred.password,
            teletalkSubdomain = cred.teletalkSubdomain
        )
    }

    /**
     * Audits saved `User ID and Password` document artifacts across all recruitments to flag
     * duplicate/shared User IDs cleanly inside Documents without moving or deleting any record.
     */
    fun auditCredentialAssociations(
        creds: List<JobCredentialEntity>,
        jobsById: Map<String, JobPostEntity>
    ): Map<String, com.getajob.tracker.domain.CredentialAssociationAudit> {
        val byNormalizedUserId = creds
            .filter { it.userId.isNotBlank() }
            .groupBy { it.userId.trim().uppercase() }
        val out = LinkedHashMap<String, com.getajob.tracker.domain.CredentialAssociationAudit>()
        creds.forEach { c ->
            val key = c.userId.trim().uppercase()
            val siblings = byNormalizedUserId[key].orEmpty().filter { it.postPrimaryId != c.postPrimaryId }
            val otherLabels = siblings.map { s ->
                val j = jobsById[s.postPrimaryId]
                j?.let { "${it.shortName ?: it.orgName} · ${it.postTitle}" } ?: "Post ${s.postPrimaryId}"
            }
            out[c.postPrimaryId] = com.getajob.tracker.domain.CredentialAssociationAudit(
                postPrimaryId = c.postPrimaryId,
                isSharedAcrossMultiplePosts = siblings.isNotEmpty(),
                otherPostLabels = otherLabels
            )
        }
        return out
    }

    suspend fun upsertDriveDocument(document: DriveDocumentEntity): Long {
        val result = databaseProvider().driveDocumentDao().upsert(document)
        return if (result > 0L) result else document.id
    }

    suspend fun getDriveDocumentByPostAndStage(
        postPrimaryId: String,
        stage: com.getajob.tracker.domain.DocumentStage
    ): DriveDocumentEntity? = databaseProvider().driveDocumentDao().getByPostAndStage(postPrimaryId, stage)

    suspend fun getOtherDriveFileNames(postPrimaryId: String): List<String> =
        databaseProvider().driveDocumentDao().getOtherFileNames(postPrimaryId)

    suspend fun deleteDriveDocument(documentId: Long) {
        databaseProvider().driveDocumentDao().deleteById(documentId)
    }

    suspend fun deleteDriveDocumentsByPost(postPrimaryId: String) {
        databaseProvider().driveDocumentDao().deleteByPostId(postPrimaryId)
    }

    suspend fun countReferencesToDriveFile(driveFileId: String): Int =
        databaseProvider().driveDocumentDao().countReferencesToDriveFile(driveFileId)

    suspend fun countDocumentsForPost(postPrimaryId: String): Int =
        databaseProvider().driveDocumentDao().countByPostId(postPrimaryId)

    suspend fun countPostsUsingDriveFolder(driveFolderId: String): Int =
        databaseProvider().jobPostDao().countPostsUsingDriveFolder(driveFolderId)

    suspend fun clearDriveFolderId(postPrimaryId: String) {
        databaseProvider().jobPostDao().updateDriveFolderId(postPrimaryId, null)
    }

    /**
     * Transaction-safe removal of an entry from Applications ONLY (Pass H Part 4.2).
     *
     * Strictly guarantees:
     * - Job post remains in Jobs (`DISCOVERED`).
     * - Documents, Google Drive IDs, shared circulars, and credentials are NEVER deleted.
     */
    suspend fun removeApplicationEntry(postPrimaryId: String) {
        val db = databaseProvider()
        db.jobPostDao().updateStatusAndFeeWindow(
            postPrimaryId = postPrimaryId,
            status = ApplicationStatus.DISCOVERED,
            formSubmittedAt = null,
            feeDeadlineAt = null
        )
        alertScheduler.cancelAllForPost(postPrimaryId)
    }

    suspend fun getAllDocumentsSnapshot(): List<DriveDocumentEntity> =
        databaseProvider().driveDocumentDao().getAllSnapshot()

    suspend fun getAllCredentialsSnapshot(): List<JobCredentialEntity> =
        databaseProvider().jobCredentialDao().getAllSnapshot()

    fun observeActivePendingDeletions(): Flow<List<com.getajob.tracker.data.local.PendingDeletionEntity>> = flow {
        emitAll(databaseProvider().pendingDeletionDao().observeActivePending())
    }

    suspend fun searchPublishedGovtJobs(
        keyword: String,
        maxPages: Int = AlljobsApiClient.DEFAULT_RECOVERY_MAX_PAGES
    ): List<IncomingJobPost> = apiClient.searchPublishedGovtJobs(keyword, maxPages)

    data class RecoveryPersistResult(
        val insertedIds: List<String>,
        val alreadyExistingIds: List<String>,
        val blockedPendingIds: List<String>
    )

    /**
     * Deliberately restores ONLY validated public recruitment rows requested by the SMS recovery flow.
     *
     * Data-integrity invariants:
     * - Refuses any ID that currently has an active (`PENDING`/`PARTIAL`) deletion request.
     * - Uses `insertAllIgnore` so an existing live row (and any newer user edits/application state)
     *   is NEVER overwritten.
     * - Creates strictly clean `DISCOVERED` records (no credentials, no documents, no Drive IDs,
     *   no reminders, no stale application fields).
     * - Leaves completed tombstones intact so stale backups still cannot resurrect old private data.
     */
    suspend fun recoverPublicRecruitmentForSms(
        candidates: List<IncomingJobPost>,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): RecoveryPersistResult {
        if (candidates.isEmpty()) {
            return RecoveryPersistResult(emptyList(), emptyList(), emptyList())
        }
        val db = databaseProvider()
        val todayDhaka = DailyDigestCalculator.dateKey(nowEpochMillis)
        return db.withTransaction {
            val postDao = db.jobPostDao()
            val pendingDao = db.pendingDeletionDao()
            val activePendingIds = pendingDao.getActivePendingIds().toSet()

            val insertedIds = mutableListOf<String>()
            val existingIds = mutableListOf<String>()
            val blockedIds = mutableListOf<String>()
            val toInsert = mutableListOf<JobPostEntity>()

            for (post in candidates.distinctBy { it.postPrimaryId }) {
                val idLong = post.postPrimaryId.toLongOrNull()
                if (idLong == null || idLong <= 0L || post.orgName.isBlank() || post.postTitle.isBlank()) {
                    continue
                }
                if (post.postPrimaryId in activePendingIds) {
                    blockedIds.add(post.postPrimaryId)
                    continue
                }
                if (postDao.getById(post.postPrimaryId) != null) {
                    existingIds.add(post.postPrimaryId)
                    continue
                }
                toInsert.add(
                    post.toEntity(firstSeenAt = nowEpochMillis).copy(
                        status = ApplicationStatus.DISCOVERED,
                        driveFolderId = null,
                        formSubmittedAt = null,
                        feeDeadlineAt = null,
                        examDateAt = null,
                        rollNumber = null,
                        examVenue = null,
                        notes = null,
                        isDismissed = false,
                        discoveredDateDhaka = todayDhaka
                    )
                )
            }

            if (toInsert.isNotEmpty()) {
                postDao.insertAllIgnore(toInsert)
                toInsert.forEach { entity ->
                    if (postDao.getById(entity.postPrimaryId) != null) {
                        insertedIds.add(entity.postPrimaryId)
                    } else {
                        existingIds.add(entity.postPrimaryId)
                    }
                }
            }

            RecoveryPersistResult(
                insertedIds = insertedIds,
                alreadyExistingIds = existingIds,
                blockedPendingIds = blockedIds
            )
        }
    }

    suspend fun getActivePendingDeletionsSnapshot(): List<com.getajob.tracker.data.local.PendingDeletionEntity> =
        databaseProvider().pendingDeletionDao().getActivePendingSnapshot()

    /**
     * Initiates durable full-recruitment deletion (local DB, documents, credentials, reminders,
     * and permanent Google Drive recruitment folder + descendant files).
     *
     * Idempotent & duplicate-safe:
     * - Guards against ever targeting root, `Backups`/`_Backups`, `My_Profile`/`_My_Profile`/`_Form_Fill_Kit`, or `_Inbox` folders.
     * - If a deletion entry already exists, returns it without creating duplicate jobs.
     * - When NO exclusive cloud Drive targets exist and [purgeImmediatelyIfLocalOnly] is true,
     *   purges local data synchronously (zero delayed hide-only limbo!).
     */
    suspend fun requestFullRecruitmentDeletion(
        postPrimaryId: String,
        rootFolderId: String?,
        protectedFolderIds: Set<String> = emptySet(),
        purgeImmediatelyIfLocalOnly: Boolean = false,
        deleteTempFile: (String?) -> Boolean = { path ->
            if (path.isNullOrBlank()) false else java.io.File(path).delete()
        },
        onLocalPurged: suspend () -> Unit = {}
    ): com.getajob.tracker.data.local.PendingDeletionEntity? {
        val db = databaseProvider()
        val existingPending = db.pendingDeletionDao().getByPostId(postPrimaryId)
        if (existingPending != null && existingPending.status != com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED) {
            return existingPending
        }

        val post = db.jobPostDao().getById(postPrimaryId) ?: return null
        val docs = db.driveDocumentDao().getAllSnapshot().filter { it.postPrimaryId == postPrimaryId }

        val allProtected = protectedFolderIds + setOfNotNull(rootFolderId)
        // Only delete folder if NOT protected and NOT shared by any other recruitment row!
        val folderId = post.driveFolderId?.takeIf { fid ->
            fid.isNotBlank() &&
                fid !in allProtected &&
                db.jobPostDao().countPostsUsingDriveFolder(fid) == 1
        }
        // Only delete individual Drive files owned EXCLUSIVELY by this recruitment (never shared org Circulars!).
        val exclusiveFileIds = docs.mapNotNull { doc ->
            val fid = doc.driveFileId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (fid !in allProtected && db.driveDocumentDao().countReferencesToDriveFile(fid) == 1) fid else null
        }.distinct()

        val encodedIds = kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(kotlinx.serialization.serializer<String>()),
            exclusiveFileIds
        )
        val hasInitialCloudTargets = folderId != null || exclusiveFileIds.isNotEmpty()
        val entry = com.getajob.tracker.data.local.PendingDeletionEntity(
            postPrimaryId = post.postPrimaryId,
            orgName = post.shortName ?: post.orgName,
            postTitle = post.postTitle,
            driveFolderId = folderId,
            driveRootFolderId = rootFolderId,
            remainingDriveFileIdsJson = encodedIds,
            status = com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_PENDING,
            lastError = if (hasInitialCloudTargets) "Removing cloud folder…" else null,
            requestedAt = System.currentTimeMillis()
        )
        db.pendingDeletionDao().upsert(entry)
        alertScheduler.cancelAllForPost(postPrimaryId)

        val hasCloudTargets = folderId != null || exclusiveFileIds.isNotEmpty()
        if (purgeImmediatelyIfLocalOnly) {
            // Instant local purge: remove job/credentials/docs/temp files/reminders/digest immediately
            // so the UI NEVER lags waiting for slow/offline Google Drive HTTP DELETE calls!
            // When cloud targets exist, keep `PendingDeletionEntity` as PENDING (NOT COMPLETED)
            // so `RecruitmentDeletionWorker` still durably deletes every exact Drive target!
            completeLocalRecruitmentPurge(
                postPrimaryId = postPrimaryId,
                deleteTempFile = deleteTempFile,
                pendingEntry = entry,
                markCompleted = !hasCloudTargets,
                isInitialPurge = true
            )
            onLocalPurged()
            return db.pendingDeletionDao().getByPostId(postPrimaryId)
        }
        return entry
    }

    /**
     * Completes local database + temp-file purge.
     * - When [markCompleted] is `true`, flips the tombstone to `COMPLETED` so older backups cannot
     *   resurrect the deleted recruitment.
     * - When [markCompleted] is `false`, keeps `PendingDeletionEntity` active (`PENDING`) with all
     *   exact Drive folder/file IDs intact so `RecruitmentDeletionWorker` finishes cloud cleanup durably.
     * - When [isInitialPurge] is `false` (delayed worker completion), guards against wiping out a
     *   newly recreated recruitment sharing the same `postPrimaryId` after `pendingEntry.requestedAt`.
     */
    suspend fun completeLocalRecruitmentPurge(
        postPrimaryId: String,
        deleteTempFile: (String?) -> Boolean,
        pendingEntry: com.getajob.tracker.data.local.PendingDeletionEntity,
        markCompleted: Boolean = true,
        isInitialPurge: Boolean = false
    ) {
        val db = databaseProvider()
        val existingPost = db.jobPostDao().getById(postPrimaryId)
        val docs = db.driveDocumentDao().getAllSnapshot().filter { it.postPrimaryId == postPrimaryId }
        val existingCred = db.jobCredentialDao().getByPostId(postPrimaryId)

        val wasRecreatedAfterRequest = !isInitialPurge && existingPost != null && (
            existingPost.firstSeenAt > pendingEntry.requestedAt ||
                (!existingPost.driveFolderId.isNullOrBlank() && existingPost.driveFolderId != pendingEntry.driveFolderId) ||
                (existingCred != null && existingCred.updatedAt > pendingEntry.requestedAt) ||
                docs.any { (it.uploadedAt ?: 0L) > pendingEntry.requestedAt }
            )

        if (!wasRecreatedAfterRequest) {
            docs.forEach { doc -> deleteTempFile(doc.localTempPath) }
            alertScheduler.cancelAllForPost(postPrimaryId)
            // Remove deleted post ID from daily_digest so counts stay accurate immediately.
            runCatching {
                val digestDao = db.dailyDigestDao()
                digestDao.getAllSnapshot().forEach { row ->
                    val ids = DailyDigestCalculator.decodeIds(row.newPostIdsJson)
                    if (postPrimaryId in ids) {
                        digestDao.upsert(row.copy(newPostIdsJson = DailyDigestCalculator.encodeIds(ids - postPrimaryId)))
                    }
                }
            }
            // Foreign keys CASCADE cleanly to job_credentials & drive_documents!
            db.jobPostDao().deleteById(postPrimaryId)
        }

        if (markCompleted) {
            val latest = db.pendingDeletionDao().getByPostId(postPrimaryId)
            if (latest == null || latest.requestedAt <= pendingEntry.requestedAt) {
                db.pendingDeletionDao().upsert(
                    pendingEntry.copy(
                        driveFolderId = null,
                        remainingDriveFileIdsJson = "[]",
                        status = com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED,
                        lastError = null,
                        completedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    /**
     * Restores portable encrypted backup credentials & application states safely without
     * wiping existing records, resurrecting deleted tombstoned recruitments, or logging secrets.
     */
    suspend fun restoreBackup(payload: com.getajob.tracker.domain.GetAJobBackupPayload): Pair<Int, Int> {
        val db = databaseProvider()
        return db.withTransaction {
            val postDao = db.jobPostDao()
            val credDao = db.jobCredentialDao()
            val tombstones = db.pendingDeletionDao().getAllTombstoneIds().toSet()
            var restoredApps = 0
            var restoredCreds = 0

            for (appState in payload.applicationStates) {
                if (appState.postPrimaryId in tombstones) continue
                val existing = postDao.getById(appState.postPrimaryId) ?: continue
                val parsedStatus = runCatching {
                    ApplicationStatus.valueOf(appState.status)
                }.getOrDefault(existing.status)
                // Non-destructive merge: never regress a newer local application stage back to DISCOVERED/SAVED.
                if (existing.status == ApplicationStatus.DISCOVERED || parsedStatus.ordinal > existing.status.ordinal) {
                    postDao.updateStatus(appState.postPrimaryId, parsedStatus)
                }
                if (appState.examDateAt != null && existing.examDateAt == null) {
                    postDao.updateExamDate(appState.postPrimaryId, appState.examDateAt)
                }
                if ((!appState.rollNumber.isNullOrBlank() || !appState.examVenue.isNullOrBlank() ||
                        !appState.reportingTimeText.isNullOrBlank() || !appState.examInstructions.isNullOrBlank()) &&
                    (existing.rollNumber.isNullOrBlank() || existing.examVenue.isNullOrBlank() ||
                        existing.reportingTimeText.isNullOrBlank() || existing.examInstructions.isNullOrBlank())
                ) {
                    postDao.updateAdmitCardDetails(
                        postPrimaryId = appState.postPrimaryId,
                        examDateAt = if (existing.examDateAt == null) appState.examDateAt else null,
                        rollNumber = if (existing.rollNumber.isNullOrBlank()) appState.rollNumber else null,
                        examVenue = if (existing.examVenue.isNullOrBlank()) appState.examVenue else null,
                        reportingTimeText = if (existing.reportingTimeText.isNullOrBlank()) appState.reportingTimeText else null,
                        examInstructions = if (existing.examInstructions.isNullOrBlank()) appState.examInstructions else null
                    )
                }
                if (!appState.notes.isNullOrBlank() && existing.notes.isNullOrBlank()) {
                    postDao.updateNotes(appState.postPrimaryId, appState.notes)
                }
                if (!appState.driveFolderId.isNullOrBlank() && existing.driveFolderId.isNullOrBlank()) {
                    postDao.updateDriveFolderId(appState.postPrimaryId, appState.driveFolderId)
                }
                restoredApps++
            }

            for (cred in payload.credentials) {
                if (cred.postPrimaryId in tombstones) continue
                val existingPost = postDao.getById(cred.postPrimaryId) ?: continue
                val existingCred = credDao.getByPostId(existingPost.postPrimaryId)
                // Never silently overwrite a newer local credential with an older backup snapshot.
                if (existingCred != null && cred.updatedAt > 0L && existingCred.updatedAt > cred.updatedAt) {
                    continue
                }
                credDao.upsert(
                    JobCredentialEntity(
                        postPrimaryId = existingPost.postPrimaryId,
                        teletalkSubdomain = cred.teletalkSubdomain,
                        userId = cred.userId,
                        password = cred.password,
                        paymentRef = cred.paymentRef,
                        updatedAt = if (cred.updatedAt > 0L) cred.updatedAt else System.currentTimeMillis()
                    )
                )
                restoredCreds++
            }

            val docDao = db.driveDocumentDao()
            for (docMeta in payload.documents) {
                if (docMeta.postPrimaryId in tombstones) continue
                val existingPost = postDao.getById(docMeta.postPrimaryId) ?: continue
                val stage = runCatching {
                    com.getajob.tracker.domain.DocumentStage.valueOf(docMeta.stage)
                }.getOrDefault(com.getajob.tracker.domain.DocumentStage.OTHER)
                val alreadyExists = if (!docMeta.driveFileId.isNullOrBlank()) {
                    docDao.countReferencesToDriveFile(docMeta.driveFileId) > 0 &&
                        docDao.getByPostAndStage(existingPost.postPrimaryId, stage)?.driveFileId == docMeta.driveFileId
                } else {
                    docDao.getByPostAndStage(existingPost.postPrimaryId, stage)?.fileName == docMeta.fileName
                }
                if (!alreadyExists) {
                    docDao.upsert(
                        DriveDocumentEntity(
                            postPrimaryId = existingPost.postPrimaryId,
                            stage = stage,
                            sequenceNumber = docMeta.sequenceNumber,
                            fileName = docMeta.fileName,
                            mimeType = docMeta.mimeType,
                            sizeBytes = docMeta.sizeBytes,
                            driveFileId = docMeta.driveFileId,
                            webViewLink = docMeta.webViewLink,
                            uploadState = if (!docMeta.driveFileId.isNullOrBlank()) {
                                com.getajob.tracker.domain.UploadState.UPLOADED
                            } else {
                                com.getajob.tracker.domain.UploadState.FAILED
                            },
                            localTempPath = null,
                            uploadedAt = docMeta.uploadedAt
                        )
                    )
                }
            }
            restoredApps to restoredCreds
        }
    }

    suspend fun getAllInboxDocumentsSnapshot(): List<com.getajob.tracker.data.local.InboxDocumentEntity> =
        databaseProvider().inboxDocumentDao().getAllSnapshot()

    suspend fun getAllTombstoneIdsSnapshot(): List<String> =
        databaseProvider().pendingDeletionDao().getAllTombstoneIds()

    suspend fun getAllPendingDeletionsSnapshot(): List<com.getajob.tracker.data.local.PendingDeletionEntity> =
        databaseProvider().pendingDeletionDao().getAllSnapshot()

    data class DatabaseSnapshot(
        val jobPosts: List<JobPostEntity>,
        val jobCredentials: List<JobCredentialEntity>,
        val driveDocuments: List<DriveDocumentEntity>,
        val inboxDocuments: List<InboxDocumentEntity>,
        val pendingDeletions: List<com.getajob.tracker.data.local.PendingDeletionEntity>,
        val dailyDigests: List<DailyDigestEntity>
    )

    suspend fun captureDatabaseSnapshot(): DatabaseSnapshot {
        val db = databaseProvider()
        return db.withTransaction {
            DatabaseSnapshot(
                jobPosts = db.jobPostDao().getAllSnapshot(),
                jobCredentials = db.jobCredentialDao().getAllSnapshot(),
                driveDocuments = db.driveDocumentDao().getAllSnapshot(),
                inboxDocuments = db.inboxDocumentDao().getAllSnapshot(),
                pendingDeletions = db.pendingDeletionDao().getAllSnapshot(),
                dailyDigests = db.dailyDigestDao().getAllSnapshot()
            )
        }
    }

    /** Restores a previously captured Room snapshot inside a single SQLite transaction (rollback). */
    suspend fun restoreDatabaseSnapshot(snapshot: DatabaseSnapshot) {
        val db = databaseProvider()
        db.withTransaction {
            val postDao = db.jobPostDao()
            val credDao = db.jobCredentialDao()
            val docDao = db.driveDocumentDao()
            val inboxDao = db.inboxDocumentDao()
            val delDao = db.pendingDeletionDao()
            val digestDao = db.dailyDigestDao()

            docDao.deleteAll()
            inboxDao.deleteAll()
            credDao.deleteAll()
            postDao.deleteAll()
            delDao.deleteAll()
            digestDao.deleteAll()

            if (snapshot.jobPosts.isNotEmpty()) postDao.insertAllIgnore(snapshot.jobPosts)
            snapshot.jobCredentials.forEach { credDao.upsert(it) }
            snapshot.driveDocuments.forEach { docDao.upsert(it) }
            snapshot.inboxDocuments.forEach { inboxDao.upsert(it) }
            snapshot.pendingDeletions.forEach { delDao.upsert(it) }
            snapshot.dailyDigests.forEach { digestDao.upsert(it) }
        }
    }

    /**
     * Atomic, order-safe restore for complete cross-device `GAJB2` backups:
     * 1. Optionally clears existing records inside the same transaction (`RestoreMode.REPLACE`).
     * 2. Restores ALL `job_posts` (including `DISCOVERED`, closed/expired, `formSubmittedAt`,
     *    `feeDeadlineAt`, `reportingTimeText`, `examInstructions`) so an empty DB reconstructs everything.
     * 3. Restores `job_credentials` (newer `updatedAt` wins in `MERGE`).
     * 4. Restores `drive_documents` metadata (deduplicated; `localTempPath` always `null`).
     * 5. Restores `inbox_documents` metadata (deduplicated; `localTempPath` always `null`).
     * 6. Restores `pending_deletions` tombstones.
     *
     * Any exception rolls back the entire Room transaction automatically.
     */
    suspend fun restoreCompleteBackup(
        payload: com.getajob.tracker.domain.CompleteBackupPayload,
        mode: com.getajob.tracker.domain.RestoreMode
    ): com.getajob.tracker.domain.CompleteRestoreReport {
        val db = databaseProvider()
        return db.withTransaction {
            val postDao = db.jobPostDao()
            val credDao = db.jobCredentialDao()
            val docDao = db.driveDocumentDao()
            val inboxDao = db.inboxDocumentDao()
            val delDao = db.pendingDeletionDao()

            if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) {
                docDao.deleteAll()
                inboxDao.deleteAll()
                credDao.deleteAll()
                postDao.deleteAll()
                delDao.deleteAll()
            }

            val existingTombstones = if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) {
                emptySet()
            } else {
                delDao.getAllTombstoneIds().toSet()
            }
            var tombstonesRestored = 0
            val richDeletionIds = HashSet<String>()
            for (pd in payload.pendingDeletions.distinctBy { it.postPrimaryId }) {
                if (pd.postPrimaryId.isBlank()) continue
                richDeletionIds.add(pd.postPrimaryId)
                val existingPd = delDao.getByPostId(pd.postPrimaryId)
                if (existingPd == null || (mode == com.getajob.tracker.domain.RestoreMode.REPLACE)) {
                    // Critical pending-deletion safeguard: NEVER auto-execute restored active deletions!
                    // Mark PENDING/PARTIAL/RESTORED_REVIEW as STATUS_RESTORED_REVIEW requiring explicit
                    // user confirmation. Completed tombstones remain COMPLETED and never execute again.
                    val isCompleted = pd.status == com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED
                    val restoredStatus = if (isCompleted) {
                        com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED
                    } else {
                        com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_RESTORED_REVIEW
                    }
                    val restoredError = if (isCompleted) null else {
                        "Restored from backup — confirm before deleting from Google Drive."
                    }
                    delDao.upsert(
                        com.getajob.tracker.data.local.PendingDeletionEntity(
                            postPrimaryId = pd.postPrimaryId,
                            orgName = pd.orgName,
                            postTitle = pd.postTitle,
                            driveFolderId = if (isCompleted) null else pd.driveFolderId,
                            driveRootFolderId = if (isCompleted) null else pd.driveRootFolderId,
                            remainingDriveFileIdsJson = if (isCompleted) "[]" else pd.remainingDriveFileIdsJson,
                            status = restoredStatus,
                            lastError = restoredError,
                            retryCount = pd.retryCount.coerceAtLeast(0),
                            requestedAt = if (pd.requestedAt > 0L) pd.requestedAt else System.currentTimeMillis(),
                            completedAt = pd.completedAt
                        )
                    )
                    tombstonesRestored++
                }
            }
            for (tid in payload.pendingDeletionTombstones.distinct()) {
                if (tid.isBlank() || tid in richDeletionIds) continue
                if (delDao.getByPostId(tid) == null) {
                    delDao.upsert(
                        com.getajob.tracker.data.local.PendingDeletionEntity(
                            postPrimaryId = tid,
                            orgName = "",
                            postTitle = "",
                            status = com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED,
                            completedAt = System.currentTimeMillis()
                        )
                    )
                    tombstonesRestored++
                }
            }

            val allTombstones = existingTombstones +
                payload.pendingDeletionTombstones +
                payload.pendingDeletions.map { it.postPrimaryId }
            var jobsRestored = 0
            val incomingPosts = payload.jobPosts.distinctBy { it.postPrimaryId }
            val entitiesToInsert = mutableListOf<JobPostEntity>()
            for (rec in incomingPosts) {
                if (mode == com.getajob.tracker.domain.RestoreMode.MERGE && rec.postPrimaryId in allTombstones) continue
                val parsedStatus = runCatching { ApplicationStatus.valueOf(rec.status) }.getOrDefault(ApplicationStatus.DISCOVERED)
                val existing = if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) null else postDao.getById(rec.postPrimaryId)
                if (existing == null) {
                    entitiesToInsert.add(
                        JobPostEntity(
                            postPrimaryId = rec.postPrimaryId,
                            circularId = rec.circularId,
                            orgName = rec.orgName,
                            shortName = rec.shortName,
                            postTitle = rec.postTitle,
                            postTitleBn = rec.postTitleBn,
                            rawVacancyText = rec.rawVacancyText,
                            parsedVacancy = rec.parsedVacancy,
                            applicationUrl = rec.applicationUrl,
                            circularPdfUrl = rec.circularPdfUrl,
                            admitCardUrl = rec.admitCardUrl,
                            noticeUrl = rec.noticeUrl,
                            resultUrl = rec.resultUrl,
                            publishedAt = rec.publishedAt,
                            deadlineAt = rec.deadlineAt,
                            firstSeenAt = if (rec.firstSeenAt > 0L) rec.firstSeenAt else System.currentTimeMillis(),
                            status = parsedStatus,
                            formSubmittedAt = rec.formSubmittedAt,
                            feeDeadlineAt = rec.feeDeadlineAt,
                            examDateAt = rec.examDateAt,
                            driveFolderId = rec.driveFolderId,
                            isDismissed = rec.isDismissed,
                            seenAt = rec.seenAt,
                            rollNumber = rec.rollNumber,
                            examVenue = rec.examVenue,
                            notes = rec.notes,
                            educationReqJson = rec.educationReqJson,
                            reportingTimeText = rec.reportingTimeText,
                            examInstructions = rec.examInstructions,
                            openingAt = rec.openingAt,
                            discoveredDateDhaka = rec.discoveredDateDhaka
                        )
                    )
                    jobsRestored++
                } else {
                    val nextStatus = if (existing.status == ApplicationStatus.DISCOVERED || parsedStatus.ordinal > existing.status.ordinal) {
                        parsedStatus
                    } else existing.status
                    val nextSubmitted = existing.formSubmittedAt ?: rec.formSubmittedAt
                    val nextFee = existing.feeDeadlineAt ?: rec.feeDeadlineAt
                    postDao.updateStatusAndFeeWindow(rec.postPrimaryId, nextStatus, nextSubmitted, nextFee)
                    postDao.updateEnrichedDetails(
                        postPrimaryId = rec.postPrimaryId,
                        circularId = existing.circularId ?: rec.circularId,
                        circularPdfUrl = existing.circularPdfUrl ?: rec.circularPdfUrl,
                        admitCardUrl = existing.admitCardUrl ?: rec.admitCardUrl,
                        noticeUrl = existing.noticeUrl ?: rec.noticeUrl,
                        resultUrl = existing.resultUrl ?: rec.resultUrl,
                        applicationUrl = existing.applicationUrl ?: rec.applicationUrl,
                        deadlineAt = existing.deadlineAt ?: rec.deadlineAt
                    )
                    postDao.updateAdmitCardDetails(
                        postPrimaryId = rec.postPrimaryId,
                        examDateAt = existing.examDateAt ?: rec.examDateAt,
                        rollNumber = existing.rollNumber?.takeIf { it.isNotBlank() } ?: rec.rollNumber,
                        examVenue = existing.examVenue?.takeIf { it.isNotBlank() } ?: rec.examVenue,
                        reportingTimeText = existing.reportingTimeText?.takeIf { it.isNotBlank() } ?: rec.reportingTimeText,
                        examInstructions = existing.examInstructions?.takeIf { it.isNotBlank() } ?: rec.examInstructions
                    )
                    if (existing.notes.isNullOrBlank() && !rec.notes.isNullOrBlank()) {
                        postDao.updateNotes(rec.postPrimaryId, rec.notes)
                    }
                    if (existing.driveFolderId.isNullOrBlank() && !rec.driveFolderId.isNullOrBlank()) {
                        postDao.updateDriveFolderId(rec.postPrimaryId, rec.driveFolderId)
                    }
                    if ((existing.educationReqJson.isNullOrBlank() && !rec.educationReqJson.isNullOrBlank()) ||
                        (existing.openingAt == null && rec.openingAt != null)
                    ) {
                        postDao.updateEducationRequirement(
                            postPrimaryId = rec.postPrimaryId,
                            educationReqJson = existing.educationReqJson?.takeIf { it.isNotBlank() } ?: rec.educationReqJson,
                            openingAt = existing.openingAt ?: rec.openingAt
                        )
                    }
                    if (existing.seenAt == null && rec.seenAt != null) {
                        postDao.markSeen(rec.postPrimaryId, rec.seenAt)
                    }
                    if (existing.discoveredDateDhaka.isNullOrBlank() && !rec.discoveredDateDhaka.isNullOrBlank()) {
                        postDao.setDiscoveredDateIfMissing(rec.postPrimaryId, rec.discoveredDateDhaka)
                    }
                    jobsRestored++
                }
            }
            if (entitiesToInsert.isNotEmpty()) {
                postDao.insertAllIgnore(entitiesToInsert)
            }

            var credsRestored = 0
            for (cred in payload.credentials.distinctBy { it.postPrimaryId }) {
                if (mode == com.getajob.tracker.domain.RestoreMode.MERGE && cred.postPrimaryId in allTombstones) continue
                if (postDao.getById(cred.postPrimaryId) == null) continue
                val existingCred = if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) null else credDao.getByPostId(cred.postPrimaryId)
                if (existingCred != null && cred.updatedAt > 0L && existingCred.updatedAt > cred.updatedAt) {
                    continue
                }
                credDao.upsert(
                    JobCredentialEntity(
                        postPrimaryId = cred.postPrimaryId,
                        teletalkSubdomain = cred.teletalkSubdomain,
                        userId = cred.userId,
                        password = cred.password,
                        paymentRef = cred.paymentRef,
                        updatedAt = if (cred.updatedAt > 0L) cred.updatedAt else System.currentTimeMillis()
                    )
                )
                credsRestored++
            }

            var docsRestored = 0
            for (docMeta in payload.documents) {
                if (mode == com.getajob.tracker.domain.RestoreMode.MERGE && docMeta.postPrimaryId in allTombstones) continue
                if (postDao.getById(docMeta.postPrimaryId) == null) continue
                val stage = runCatching {
                    com.getajob.tracker.domain.DocumentStage.valueOf(docMeta.stage)
                }.getOrDefault(com.getajob.tracker.domain.DocumentStage.OTHER)
                val duplicate = if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) {
                    false
                } else if (!docMeta.driveFileId.isNullOrBlank()) {
                    docDao.getAllSnapshot().any {
                        it.postPrimaryId == docMeta.postPrimaryId &&
                            it.stage == stage &&
                            it.driveFileId == docMeta.driveFileId
                    }
                } else {
                    docDao.getByPostAndStage(docMeta.postPrimaryId, stage)?.fileName == docMeta.fileName
                }
                if (!duplicate) {
                    docDao.upsert(
                        DriveDocumentEntity(
                            postPrimaryId = docMeta.postPrimaryId,
                            stage = stage,
                            sequenceNumber = docMeta.sequenceNumber,
                            fileName = docMeta.fileName,
                            mimeType = docMeta.mimeType,
                            sizeBytes = docMeta.sizeBytes,
                            driveFileId = docMeta.driveFileId,
                            webViewLink = docMeta.webViewLink,
                            uploadState = if (!docMeta.driveFileId.isNullOrBlank()) {
                                com.getajob.tracker.domain.UploadState.UPLOADED
                            } else {
                                com.getajob.tracker.domain.UploadState.FAILED
                            },
                            localTempPath = null,
                            uploadedAt = docMeta.uploadedAt
                        )
                    )
                    docsRestored++
                }
            }

            var inboxRestored = 0
            val seenInbox = if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) {
                mutableListOf()
            } else {
                inboxDao.getAllSnapshot().toMutableList()
            }
            for (inDoc in payload.inboxDocuments) {
                val duplicate = seenInbox.any {
                    (!inDoc.driveFileId.isNullOrBlank() && it.driveFileId == inDoc.driveFileId) ||
                        (it.fileName == inDoc.fileName && it.sizeBytes == inDoc.sizeBytes && it.createdAt == inDoc.createdAt)
                }
                if (!duplicate) {
                    val stage = runCatching { com.getajob.tracker.domain.DocumentStage.valueOf(inDoc.stage) }
                        .getOrDefault(com.getajob.tracker.domain.DocumentStage.OTHER)
                    val entity = com.getajob.tracker.data.local.InboxDocumentEntity(
                        fileName = inDoc.fileName,
                        mimeType = inDoc.mimeType,
                        sizeBytes = inDoc.sizeBytes,
                        stage = stage,
                        driveFileId = inDoc.driveFileId,
                        webViewLink = inDoc.webViewLink,
                        uploadState = if (!inDoc.driveFileId.isNullOrBlank()) {
                            com.getajob.tracker.domain.UploadState.UPLOADED
                        } else {
                            com.getajob.tracker.domain.UploadState.FAILED
                        },
                        localTempPath = null,
                        detectedOrg = inDoc.detectedOrg,
                        detectedPost = inDoc.detectedPost,
                        extractedSummary = inDoc.extractedSummary,
                        uploadedAt = inDoc.uploadedAt,
                        createdAt = inDoc.createdAt,
                        processingState = inDoc.processingState,
                        extractedJson = inDoc.extractedJson,
                        confidence = inDoc.confidence
                    )
                    inboxDao.upsert(entity)
                    seenInbox.add(entity)
                    inboxRestored++
                }
            }

            com.getajob.tracker.domain.CompleteRestoreReport(
                jobsRestored = jobsRestored,
                credentialsRestored = credsRestored,
                documentsRestored = docsRestored,
                inboxDocumentsRestored = inboxRestored,
                tombstonesRestored = tombstonesRestored,
                ruleReportsRestored = 0,
                profileRestored = false,
                settingsRestored = false
            )
        }
    }

    /**
     * Finds an existing uploaded Circular document belonging to the same organization and
     * circularId/PDF URL so multi-post circulars reuse the single org-level Drive file
     * without uploading duplicates.
     */
    suspend fun findReusableOrgCircular(targetPost: JobPostEntity): DriveDocumentEntity? {
        val db = databaseProvider()
        val targetOrg = com.getajob.tracker.domain.DriveFilenameSequencer.buildOrganizationFolderName(
            targetPost.shortName ?: targetPost.orgName
        )
        val activePendingIds = db.pendingDeletionDao().getActivePendingIds().toSet()
        val allPostsById = db.jobPostDao().getAllSnapshot()
            .filter { it.postPrimaryId !in activePendingIds }
            .associateBy { it.postPrimaryId }
        val uploadedCirculars = db.driveDocumentDao().getAllUploadedCirculars()
        return uploadedCirculars.firstOrNull { doc ->
            if (doc.uploadState != com.getajob.tracker.domain.UploadState.UPLOADED || doc.driveFileId.isNullOrBlank()) {
                return@firstOrNull false
            }
            if (doc.postPrimaryId in activePendingIds) return@firstOrNull false
            if (doc.postPrimaryId == targetPost.postPrimaryId) return@firstOrNull true
            val otherPost = allPostsById[doc.postPrimaryId] ?: return@firstOrNull false
            val otherOrg = com.getajob.tracker.domain.DriveFilenameSequencer.buildOrganizationFolderName(
                otherPost.shortName ?: otherPost.orgName
            )
            if (otherOrg != targetOrg) return@firstOrNull false
            val sameCircularId = !targetPost.circularId.isNullOrBlank() &&
                targetPost.circularId == otherPost.circularId
            val samePdfUrl = !targetPost.circularPdfUrl.isNullOrBlank() &&
                targetPost.circularPdfUrl == otherPost.circularPdfUrl
            sameCircularId || samePdfUrl
        }
    }

    suspend fun getActivePendingTempPaths(): Set<String> {
        val db = databaseProvider()
        return (db.driveDocumentDao().getActiveTempPaths() + db.inboxDocumentDao().getActiveTempPaths()).toSet()
    }

    private fun IncomingJobPost.toEntity(firstSeenAt: Long): JobPostEntity = JobPostEntity(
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
        firstSeenAt = firstSeenAt,
        status = ApplicationStatus.DISCOVERED,
        isDismissed = false
    )

    companion object {
        /**
         * Pure filter ensuring ordinary background/manual scans do not silently resurrect
         * recruitments that the user previously deleted (tracked as tombstones).
         */
        internal fun excludeTombstonedNewPosts(
            newPosts: List<IncomingJobPost>,
            tombstoneIds: Set<String>
        ): List<IncomingJobPost> =
            if (tombstoneIds.isEmpty()) newPosts
            else newPosts.filter { it.postPrimaryId !in tombstoneIds }

        /**
         * Pure-JVM save/bookmark transition policy (DEF-12).
         * Only `DISCOVERED <-> SAVED` may be toggled via Save/bookmark; post-application
         * statuses (`FEE_PENDING`, `APPLIED`, `ADMIT_CARD`, `WRITTEN`, `VIVA`, `RESULT`,
         * `ARCHIVED`) must never be silently downgraded by a bookmark tap.
         */
        fun resolveToggleSaveTarget(current: ApplicationStatus): ApplicationStatus? =
            when (current.normalizedForUi()) {
                ApplicationStatus.DISCOVERED -> ApplicationStatus.SAVED
                ApplicationStatus.SAVED -> ApplicationStatus.DISCOVERED
                else -> null
            }

        const val STATUS_SUCCESS = "SUCCESS"
        const val STATUS_RUNNING = "RUNNING"
        const val STATUS_COMPLETED_NEW = "COMPLETED_NEW"
        const val STATUS_COMPLETED_NO_NEW = "COMPLETED_NO_NEW"
        const val STATUS_FAILED = "FAILED"
        const val STATUS_DEFERRED_NO_NETWORK = "DEFERRED_NO_NETWORK"
        const val STATUS_NETWORK_ERROR = "NETWORK_ERROR"
        const val STATUS_PARSE_ERROR = "PARSE_ERROR"
    }
}
