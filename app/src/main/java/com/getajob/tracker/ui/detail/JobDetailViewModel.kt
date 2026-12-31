package com.getajob.tracker.ui.detail

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.getajob.tracker.data.doc.BengaliOcrEngine
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.DocumentSaveOutcome
import com.getajob.tracker.data.remote.DocumentUploadService
import com.getajob.tracker.data.remote.FindCorrectPostResult
import com.getajob.tracker.data.remote.PortalDocumentDownloadService
import com.getajob.tracker.data.remote.PortalDocumentOutcome
import com.getajob.tracker.data.remote.SmsFindCorrectPostCoordinator
import com.getajob.tracker.data.remote.SmsRecruitmentRecoveryService
import com.getajob.tracker.data.remote.TeletalkApplicantCopyClient
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CircularEducationRequirement
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.EligibilityMatcher
import com.getajob.tracker.domain.EligibilityResult
import com.getajob.tracker.domain.ParsedSmsCredential
import com.getajob.tracker.domain.TeletalkUrlHelper
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.worker.DriveUploadWorker
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicLong

sealed class FindCorrectPostUiState {
    data object Idle : FindCorrectPostUiState()
    data object Searching : FindCorrectPostUiState()
    data class Matched(val result: FindCorrectPostResult.ExactMatch) : FindCorrectPostUiState()
    data class Multiple(val result: FindCorrectPostResult.MultipleMatches) : FindCorrectPostUiState()
    data class Blocked(val reason: String) : FindCorrectPostUiState()
    data class NotFound(val reason: String) : FindCorrectPostUiState()
    data class Error(val reason: String) : FindCorrectPostUiState()
}

data class DownloadedOpenTarget(
    val title: String,
    val localPath: String,
    val remoteUrl: String? = null,
    val isCircular: Boolean = false
)

data class JobDetailUiState(
    val post: JobPostEntity? = null,
    val credential: JobCredentialEntity? = null,
    val driveDocuments: List<DriveDocumentEntity> = emptyList(),
    val driveConnected: Boolean = false,
    val driveNeedsReconnect: Boolean = false,
    val isFetchingDetails: Boolean = false,
    val isDownloadingApplicantCopy: Boolean = false,
    val isDownloadingAdmitCard: Boolean = false,
    val message: String? = null,
    val lastDownloadedOpenTarget: DownloadedOpenTarget? = null,
    val lastSafUriForDeletePrompt: Uri? = null,
    val eligibility: EligibilityResult? = null,
    val ruleReport: CircularRuleDetectionReport? = null
)

class JobDetailViewModel(
    private val postPrimaryId: String,
    private val jobRepository: JobRepository,
    private val settingsRepository: SettingsRepository,
    private val pendingUploadCache: PendingUploadCache,
    private val sharedHttpClient: OkHttpClient,
    profileRepository: FormFillKitRepository? = null,
    private val applicantCopyClient: TeletalkApplicantCopyClient = TeletalkApplicantCopyClient(),
    private val circularRuleCache: CircularRuleCache? = null,
    private val bengaliOcrEngine: BengaliOcrEngine? = null,
    private val sharedCircularStore: SharedCircularStore? = null,
    private val circularPreloadManager: com.getajob.tracker.worker.CircularPreloadManager? = null,
    private val portalDownloadService: PortalDocumentDownloadService = PortalDocumentDownloadService(
        jobRepository = jobRepository,
        applicantCopyClient = applicantCopyClient,
        pendingUploadCache = pendingUploadCache
    ),
    private val documentUploadService: DocumentUploadService = DocumentUploadService(
        jobRepository = jobRepository,
        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
    ),
    private val smsFindCorrectPostCoordinator: SmsFindCorrectPostCoordinator = SmsFindCorrectPostCoordinator(
        jobRepository = jobRepository,
        recoveryService = SmsRecruitmentRecoveryService(jobRepository)
    )
) : ViewModel() {

    private val findCorrectPostGeneration = AtomicLong(0L)
    private var activeFindPostJob: Job? = null
    private val _findCorrectPostState = MutableStateFlow<FindCorrectPostUiState>(FindCorrectPostUiState.Idle)
    val findCorrectPostState: StateFlow<FindCorrectPostUiState> = _findCorrectPostState

    private val isFetching = MutableStateFlow(false)
    private val isDownloadingAppCopy = MutableStateFlow(false)
    private val isDownloadingAdmit = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)
    private val lastDownloadedTarget = MutableStateFlow<DownloadedOpenTarget?>(null)
    // S6: Track pending SAF source URIs strictly until Drive confirms UPLOADED + driveFileId.
    private val pendingSafSourceUris = MutableStateFlow<Map<Long, Uri>>(emptyMap())
    private val safDeletePromptUri = MutableStateFlow<Uri?>(null)

    private val liveReportsFlow = combine(
        sharedCircularStore?.reportsByPostId ?: kotlinx.coroutines.flow.flowOf(emptyMap()),
        circularRuleCache?.reportsByPostId ?: kotlinx.coroutines.flow.flowOf(emptyMap())
    ) { sharedMap, localMap ->
        sharedMap[postPrimaryId] ?: localMap[postPrimaryId]
    }

    val uiState: StateFlow<JobDetailUiState> = combine(
        jobRepository.observeJobById(postPrimaryId),
        jobRepository.observeCredential(postPrimaryId),
        jobRepository.observeDriveDocuments(postPrimaryId),
        settingsRepository.settingsFlow,
        combine(
            isFetching,
            isDownloadingAppCopy,
            isDownloadingAdmit,
            message,
            safDeletePromptUri,
            liveReportsFlow
        ) { arr ->
            @Suppress("UNCHECKED_CAST")
            DetailTransient(
                fetching = arr[0] as Boolean,
                downloadingAppCopy = arr[1] as Boolean,
                downloadingAdmitCard = arr[2] as Boolean,
                msg = arr[3] as String?,
                uri = arr[4] as Uri?,
                liveRuleReport = arr[5] as CircularRuleDetectionReport?
            )
        }
    ) { post, cred, docs, settings, tr ->
        val fetching = tr.fetching
        val msg = tr.msg
        val uri = tr.uri
        val confirmedUri = uri ?: docs.firstNotNullOfOrNull { doc ->
            val source = pendingSafSourceUris.value[doc.id]
                ?: doc.sourceUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            if (source != null &&
                doc.uploadState == UploadState.UPLOADED &&
                !doc.driveFileId.isNullOrBlank() &&
                pendingSafSourceUris.value.containsKey(doc.id)
            ) {
                doc.id to source
            } else {
                null
            }
        }?.let { (docId, source) ->
            pendingSafSourceUris.value = pendingSafSourceUris.value - docId
            safDeletePromptUri.value = source
            source
        }

        JobDetailUiState(
            post = post,
            credential = cred,
            driveDocuments = docs,
            driveConnected = DocumentUploadService.isDriveReady(settings),
            driveNeedsReconnect = settings.driveNeedsReconnect,
            isFetchingDetails = fetching,
            isDownloadingApplicantCopy = tr.downloadingAppCopy,
            isDownloadingAdmitCard = tr.downloadingAdmitCard,
            message = msg,
            lastDownloadedOpenTarget = lastDownloadedTarget.value,
            lastSafUriForDeletePrompt = confirmedUri,
            ruleReport = tr.liveRuleReport
                ?: sharedCircularStore?.getEntryForPost(postPrimaryId)?.ocrReport
                ?: circularRuleCache?.get(postPrimaryId)
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = JobDetailUiState()
    )

    init {
        fetchDetails(forceRefresh = false)
        ensureCachedCircularAnalysis()
    }

    /**
     * Automatically triggers background analysis when Job Detail opens for an already-cached
     * circular PDF that has no valid completed v2 report (deduped via `ExistingWorkPolicy.KEEP`).
     */
    private fun ensureCachedCircularAnalysis() {
        val store = sharedCircularStore ?: return
        val manager = circularPreloadManager ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val post = jobRepository.getVisibleJobById(postPrimaryId)
            val entry = store.getEntryForPostOrCircular(
                postPrimaryId = postPrimaryId,
                sourceUrl = post?.circularPdfUrl,
                circularId = post?.circularId
            ) ?: return@launch
            val file = store.getFileForHash(entry.sha256) ?: return@launch
            manager.ensureOcrScheduledIfNeeded(postPrimaryId, file, "job_detail_open")
        }
    }

    /** Explicitly retries one-post rule analysis for the shared cached circular PDF. */
    fun retryOnePostRuleAnalysis(context: Context) {
        val store = sharedCircularStore ?: return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val post = jobRepository.getVisibleJobById(postPrimaryId)
            val entry = store.getEntryForPostOrCircular(
                postPrimaryId = postPrimaryId,
                sourceUrl = post?.circularPdfUrl,
                circularId = post?.circularId
            )
            if (entry == null) {
                message.value = "Open the Circular PDF first to download and analyze it."
                return@launch
            }
            val file = store.getFileForHash(entry.sha256)
            if (file == null) {
                message.value = "Circular PDF is not cached yet. Open it to download and analyze."
                return@launch
            }
            if (entry.ocrReport?.status == com.getajob.tracker.domain.RuleDetectionStatus.PENDING) {
                message.value = "Analysis is already running for this circular."
                return@launch
            }
            if (entry.ocrReport?.isDeterministicPageLimit == true) {
                message.value = "This circular exceeds the 16-page automatic limit. Check remaining pages in the PDF."
                return@launch
            }
            // Preserve any existing valid report if the retry worker is interrupted or cancelled.
            store.markOcrPendingForHash(entry.sha256, force = false)
            com.getajob.tracker.worker.CircularOcrWorker.enqueueForSha256(
                context = context.applicationContext,
                sha256 = entry.sha256,
                primaryPostId = postPrimaryId,
                policy = androidx.work.ExistingWorkPolicy.KEEP,
                forceRetry = true
            )
            message.value = "Checking circular for one-post application rule…"
        }
    }

    fun fetchDetails(forceRefresh: Boolean) {
        if (isFetching.value) return
        viewModelScope.launch {
            isFetching.value = true
            val result = jobRepository.fetchAndPersistPublicDetails(postPrimaryId, forceRefresh)
            result.onFailure { err ->
                if (forceRefresh) {
                    message.value = "Could not refresh details: ${err.message ?: "network error"}"
                }
            }
            if (forceRefresh && result.isSuccess) {
                message.value = "Circular details refreshed"
            }
            isFetching.value = false
        }
    }

    fun updateStatus(status: ApplicationStatus) {
        viewModelScope.launch {
            val normalized = status.normalizedForUi()
            jobRepository.updateApplicationStatus(postPrimaryId, normalized)
            message.value = "Status updated to ${normalized.name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }}"
        }
    }

    fun toggleSave() {
        val post = uiState.value.post ?: return
        viewModelScope.launch {
            jobRepository.toggleSave(post)
        }
    }

    fun updateExamDate(epochMillis: Long?) {
        viewModelScope.launch {
            jobRepository.updateExamDate(postPrimaryId, epochMillis)
            message.value = if (epochMillis != null) {
                "Exam reminder scheduled (48h before)"
            } else {
                "Exam date cleared"
            }
        }
    }

    fun saveExamDetails(rollNumber: String, examVenue: String) {
        viewModelScope.launch {
            jobRepository.updateExamDetails(postPrimaryId, rollNumber, examVenue)
            message.value = "Exam details saved"
        }
    }

    fun saveNotes(notes: String) {
        viewModelScope.launch {
            jobRepository.updateNotes(postPrimaryId, notes)
            message.value = "Notes saved"
        }
    }

    fun saveCredential(
        subdomain: String,
        userId: String,
        password: String,
        paymentRef: String,
        markAppliedIfEarlier: Boolean = false
    ) {
        if (userId.isBlank() || password.isBlank()) {
            message.value = "User ID and Password are required"
            return
        }
        viewModelScope.launch {
            val res = jobRepository.saveCredential(
                postPrimaryId = postPrimaryId,
                teletalkSubdomain = subdomain,
                userId = userId,
                password = password,
                paymentRef = paymentRef
            )
            res.onSuccess {
                val curStatus = uiState.value.post?.status
                if (markAppliedIfEarlier && curStatus in setOf(
                        ApplicationStatus.DISCOVERED,
                        ApplicationStatus.SAVED,
                        ApplicationStatus.FEE_PENDING
                    )
                ) {
                    jobRepository.updateApplicationStatus(postPrimaryId, ApplicationStatus.APPLIED)
                    message.value = "Credentials saved & marked Applied"
                } else {
                    message.value = "Credentials saved"
                }
            }.onFailure { err ->
                message.value = "Could not save credentials: ${err.message ?: "database error"}"
            }
        }
    }

    fun reportMessage(text: String) {
        message.value = text
    }

    fun deleteCredential() {
        viewModelScope.launch {
            runCatching {
                jobRepository.deleteCredential(postPrimaryId)
            }.onSuccess {
                message.value = "Credentials removed"
            }.onFailure { err ->
                message.value = "Could not remove credentials: ${err.message ?: "database error"}"
            }
        }
    }

    /**
     * Searches local recruitments (and targeted Alljobs recovery if missing locally) for the
     * actual recruitment matching an already-parsed Teletalk SMS.
     *
     * Guarantees:
     * - Never modifies the currently open Job Detail recruitment.
     * - Never saves or overwrites any credentials automatically.
     * - Deduplicates taps while a search is already in flight.
     * - Ignores stale results if cancelled, edited, or dismissed.
     */
    fun findCorrectPostForSms(parsed: ParsedSmsCredential, rawText: String) {
        if (_findCorrectPostState.value is FindCorrectPostUiState.Searching) return
        val gen = findCorrectPostGeneration.incrementAndGet()
        activeFindPostJob?.cancel()
        _findCorrectPostState.value = FindCorrectPostUiState.Searching
        activeFindPostJob = viewModelScope.launch {
            val res = smsFindCorrectPostCoordinator.findCorrectPost(
                parsed = parsed,
                rawText = rawText,
                currentPostId = postPrimaryId
            )
            if (findCorrectPostGeneration.get() != gen) return@launch
            _findCorrectPostState.value = when (res) {
                is FindCorrectPostResult.ExactMatch -> FindCorrectPostUiState.Matched(res)
                is FindCorrectPostResult.MultipleMatches -> FindCorrectPostUiState.Multiple(res)
                is FindCorrectPostResult.BlockedByPendingDeletion -> FindCorrectPostUiState.Blocked(res.reason)
                is FindCorrectPostResult.NoValidMatch -> FindCorrectPostUiState.NotFound(res.reason)
                is FindCorrectPostResult.Failed -> FindCorrectPostUiState.Error(res.reason)
            }
        }
    }

    fun resetFindCorrectPost() {
        findCorrectPostGeneration.incrementAndGet()
        activeFindPostJob?.cancel()
        activeFindPostJob = null
        _findCorrectPostState.value = FindCorrectPostUiState.Idle
    }

    /**
     * Saves extracted SMS credentials to an explicitly confirmed recruitment (which may differ
     * from the currently open Job Detail recruitment).
     * Never silently overwrites DIFFERENT existing credentials on the target recruitment.
     */
    fun saveCredentialForConfirmedPost(
        context: Context,
        targetPostId: String,
        parsed: ParsedSmsCredential,
        downloadApplicantCopyAfter: Boolean,
        confirmOverwrite: Boolean,
        onConflictNeedsConfirmation: (JobCredentialEntity) -> Unit,
        onCompleted: () -> Unit,
        onOpenPdf: (title: String, postId: String, localPath: String) -> Unit,
        onOpenBrowser: (String) -> Unit
    ) {
        viewModelScope.launch {
            val targetPost = jobRepository.getVisibleJobById(targetPostId)
            if (targetPost == null) {
                message.value = "Selected recruitment is no longer available (possibly deleted)."
                return@launch
            }
            val existingCred = jobRepository.getVisibleCredentialByPostId(targetPostId)
            if (SmsFindCorrectPostCoordinator.hasCredentialConflict(existingCred, parsed) && !confirmOverwrite) {
                onConflictNeedsConfirmation(existingCred!!)
                return@launch
            }
            val userIdToSave = parsed.userId?.takeIf { it.isNotBlank() } ?: existingCred?.userId.orEmpty()
            val passwordToSave = parsed.password?.takeIf { it.isNotBlank() } ?: existingCred?.password.orEmpty()
            if (userIdToSave.isBlank() && passwordToSave.isBlank()) {
                message.value = "No credential values to save."
                return@launch
            }
            val cleanSubdomain = applicantCopyClient.resolvePortalUrlForJob(
                credentialSubdomain = existingCred?.teletalkSubdomain ?: parsed.portalHost,
                postApplicationUrl = targetPost.applicationUrl
            )?.let { TeletalkUrlHelper.extractSubdomainHost(it) }

            val saveRes = jobRepository.saveCredential(
                postPrimaryId = targetPostId,
                teletalkSubdomain = cleanSubdomain,
                userId = userIdToSave,
                password = passwordToSave,
                paymentRef = existingCred?.paymentRef ?: parsed.referenceHint
            )
            if (saveRes.isFailure) {
                message.value = "Could not save credentials: ${saveRes.exceptionOrNull()?.message ?: "database error"}"
                return@launch
            }
            if (targetPost.status in setOf(
                    ApplicationStatus.DISCOVERED,
                    ApplicationStatus.SAVED,
                    ApplicationStatus.FEE_PENDING
                )
            ) {
                jobRepository.updateApplicationStatus(targetPostId, ApplicationStatus.APPLIED)
            }
            resetFindCorrectPost()
            onCompleted()

            val targetLabel = "${targetPost.shortName ?: targetPost.orgName} · ${targetPost.postTitle}"
            val settings = settingsRepository.getSettings()
            val driveReady = DocumentUploadService.isDriveReady(settings)
            val ownCircular = jobRepository.getDriveDocumentByPostAndStage(targetPostId, DocumentStage.CIRCULAR)
            val needsCircularSync = driveReady && (
                ownCircular == null ||
                    ownCircular.uploadState != UploadState.UPLOADED ||
                    ownCircular.driveFileId.isNullOrBlank()
                )

            if (downloadApplicantCopyAfter) {
                if (needsCircularSync) {
                    DriveUploadWorker.enqueueCircularSync(context, targetPostId)
                }
                when (
                    val outcome = portalDownloadService.downloadAndPersist(
                        context = context,
                        post = targetPost,
                        stage = DocumentStage.APPLICANT_COPY,
                        driveConnected = driveReady,
                        skipIfUploaded = true
                    )
                ) {
                    is PortalDocumentOutcome.Saved -> {
                        message.value = outcome.message
                        onOpenPdf("${targetPost.shortName ?: targetPost.orgName} — Applicant Copy", targetPostId, outcome.localPath)
                    }
                    is PortalDocumentOutcome.OpenBrowser -> {
                        message.value = outcome.message
                        onOpenBrowser(outcome.url)
                    }
                    is PortalDocumentOutcome.Failed -> {
                        message.value = "Saved to $targetLabel. ${outcome.message}"
                    }
                }
            } else if (needsCircularSync) {
                DriveUploadWorker.enqueueCircularSync(context, targetPostId)
                message.value = "Credentials saved to $targetLabel & queued Circular for Drive."
            } else {
                message.value = "Credentials saved to $targetLabel."
            }
        }
    }

    fun clearMessage() {
        message.value = null
    }

    fun dismissSafDeletePrompt() {
        safDeletePromptUri.value = null
    }

    fun stageAndUploadSafDocument(context: Context, stage: DocumentStage, uri: Uri) {
        viewModelScope.launch {
            runCatching {
                // Attempt persistable read permission so pending uploads survive process death safely.
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                val staged = pendingUploadCache.stageFromUri(context.contentResolver, uri)
                val settings = settingsRepository.getSettings()
                when (
                    val outcome = documentUploadService.saveAndQueueDocument(
                        context = context,
                        postPrimaryId = postPrimaryId,
                        stage = stage,
                        stagedFile = staged.file,
                        displayName = staged.displayName,
                        mimeType = staged.mimeType,
                        sizeBytes = staged.sizeBytes,
                        sourceUri = uri.toString(),
                        settings = settings,
                        forceReplace = stage != DocumentStage.OTHER
                    )
                ) {
                    is DocumentSaveOutcome.Queued -> {
                        pendingSafSourceUris.value = pendingSafSourceUris.value + (outcome.docId to uri)
                        message.value = "Queued ${outcome.fileName} for Google Drive"
                    }
                    is DocumentSaveOutcome.ReusedOrgCircular -> {
                        message.value = "Linked org Circular (${outcome.fileName})"
                    }
                    is DocumentSaveOutcome.SkippedDuplicate -> {
                        message.value = "Duplicate file skipped — already uploaded as ${outcome.existingFileName}"
                    }
                    is DocumentSaveOutcome.SavedLocallyOffline -> {
                        message.value = "Saved ${outcome.fileName} locally — ${outcome.reason}"
                    }
                    is DocumentSaveOutcome.Rejected -> {
                        message.value = outcome.reason
                    }
                }
            }.onFailure { err ->
                message.value = "Unable to stage file: ${err.message ?: "error"}"
            }
        }
    }

    private fun recordDownloadedTarget(
        stage: DocumentStage,
        label: String,
        localPath: String,
        remoteUrl: String? = null
    ) {
        val orgLabel = uiState.value.post?.shortName ?: uiState.value.post?.orgName ?: "Job"
        lastDownloadedTarget.value = DownloadedOpenTarget(
            title = "$orgLabel — $label",
            localPath = localPath,
            remoteUrl = remoteUrl,
            isCircular = stage == DocumentStage.CIRCULAR
        )
    }

    private suspend fun persistDownloadedDocument(
        context: Context,
        stage: DocumentStage,
        label: String,
        file: java.io.File,
        sizeBytes: Long,
        existingDoc: DriveDocumentEntity?,
        previousLocalPath: String?,
        onOpenPdf: (localPath: String) -> Unit
    ) {
        val fileName = DriveFilenameSequencer.buildDocumentFileName(stage, "pdf")
        val docId = jobRepository.upsertDriveDocument(
            DriveDocumentEntity(
                id = existingDoc?.id ?: 0L,
                postPrimaryId = postPrimaryId,
                stage = stage,
                sequenceNumber = stage.sequencePrefix,
                fileName = fileName,
                mimeType = "application/pdf",
                sizeBytes = sizeBytes,
                driveFileId = existingDoc?.driveFileId,
                webViewLink = existingDoc?.webViewLink,
                uploadState = if (uiState.value.driveConnected) UploadState.QUEUED else UploadState.FAILED,
                localTempPath = file.absolutePath,
                uploadedAt = existingDoc?.uploadedAt
            )
        )
        if (!previousLocalPath.isNullOrBlank() && previousLocalPath != file.absolutePath) {
            pendingUploadCache.deleteFile(previousLocalPath)
        }
        recordDownloadedTarget(stage, label, file.absolutePath)
        if (uiState.value.driveConnected) {
            DriveUploadWorker.enqueueJobDocument(context, docId)
            message.value = if (existingDoc != null) {
                "$label replaced & queued for Google Drive."
            } else {
                "$label downloaded & queued for Google Drive."
            }
        } else {
            message.value = if (existingDoc != null) {
                "$label replaced locally."
            } else {
                "$label downloaded locally."
            }
        }
        onOpenPdf(file.absolutePath)
    }

    fun clearLastDownloadedOpenTarget() {
        lastDownloadedTarget.value = null
    }

    fun downloadApplicantCopy(
        context: Context,
        onOpenPdf: (localPath: String) -> Unit,
        onOpenBrowser: (String) -> Unit,
        forceReplace: Boolean = false
    ) {
        if (isDownloadingAppCopy.value) return
        val post = uiState.value.post ?: return
        val existingDoc = uiState.value.driveDocuments.firstOrNull { it.stage == DocumentStage.APPLICANT_COPY }

        viewModelScope.launch {
            isDownloadingAppCopy.value = true
            try {
                when (
                    val outcome = portalDownloadService.downloadAndPersist(
                        context = context,
                        post = post,
                        stage = DocumentStage.APPLICANT_COPY,
                        driveConnected = uiState.value.driveConnected,
                        skipIfUploaded = false,
                        existingDocOverride = existingDoc
                    )
                ) {
                    is PortalDocumentOutcome.Saved -> {
                        recordDownloadedTarget(DocumentStage.APPLICANT_COPY, "Applicant Copy", outcome.localPath)
                        message.value = outcome.message
                        onOpenPdf(outcome.localPath)
                    }
                    is PortalDocumentOutcome.OpenBrowser -> {
                        message.value = outcome.message
                        onOpenBrowser(outcome.url)
                    }
                    is PortalDocumentOutcome.Failed -> {
                        message.value = outcome.message
                    }
                }
            } finally {
                isDownloadingAppCopy.value = false
            }
        }
    }

    fun checkAndDownloadAdmitCard(
        context: Context,
        onOpenPdf: (localPath: String?, remoteUrl: String?) -> Unit,
        onOpenBrowser: (String) -> Unit
    ) {
        if (isDownloadingAdmit.value) return
        val post = uiState.value.post ?: return
        val existingDoc = uiState.value.driveDocuments.firstOrNull { it.stage == DocumentStage.ADMIT_CARD }

        viewModelScope.launch {
            // 1. If a direct public Admit Card PDF URL is already published via Alljobs, download it directly.
            val publicRes = com.getajob.tracker.domain.AlljobsPublicPortalAdapter.checkAvailability(
                postPrimaryId = post.postPrimaryId,
                stage = DocumentStage.ADMIT_CARD,
                applicationUrl = post.applicationUrl,
                knownPublicDocUrl = post.admitCardUrl
            )
            if (publicRes is com.getajob.tracker.domain.PortalAvailabilityResult.Available) {
                isDownloadingAdmit.value = true
                try {
                    val previousLocalPath = existingDoc?.localTempPath
                    val staged = pendingUploadCache.stageFromUrl(sharedHttpClient, publicRes.downloadUrl)
                    persistDownloadedDocument(
                        context = context,
                        stage = DocumentStage.ADMIT_CARD,
                        label = "Admit Card",
                        file = staged.file,
                        sizeBytes = staged.sizeBytes,
                        existingDoc = existingDoc,
                        previousLocalPath = previousLocalPath,
                        onOpenPdf = { path -> onOpenPdf(path, publicRes.downloadUrl) }
                    )
                } catch (err: Exception) {
                    message.value = "Could not download Admit Card: ${err.message ?: "error"}"
                } finally {
                    isDownloadingAdmit.value = false
                }
                return@launch
            }

            // 2. For Teletalk portals, reuse the unified PortalDocumentDownloadService pipeline.
            val credLookup = jobRepository.getCredentialDocumentForPost(postPrimaryId)
            val credSubdomain = (credLookup as? com.getajob.tracker.domain.CredentialDocumentLookup.Found)?.teletalkSubdomain
            val portalUrl = applicantCopyClient.resolvePortalUrlForJob(
                credentialSubdomain = credSubdomain,
                postApplicationUrl = post.applicationUrl
            )
            if (portalUrl != null) {
                isDownloadingAdmit.value = true
                try {
                    when (
                        val outcome = portalDownloadService.downloadAndPersist(
                            context = context,
                            post = post,
                            stage = DocumentStage.ADMIT_CARD,
                            driveConnected = uiState.value.driveConnected,
                            skipIfUploaded = false,
                            existingDocOverride = existingDoc
                        )
                    ) {
                        is PortalDocumentOutcome.Saved -> {
                            recordDownloadedTarget(DocumentStage.ADMIT_CARD, "Admit Card", outcome.localPath)
                            message.value = outcome.message
                            onOpenPdf(outcome.localPath, null)
                        }
                        is PortalDocumentOutcome.OpenBrowser -> {
                            message.value = outcome.message
                            onOpenBrowser(outcome.url)
                        }
                        is PortalDocumentOutcome.Failed -> {
                            message.value = outcome.message
                        }
                    }
                } finally {
                    isDownloadingAdmit.value = false
                }
                return@launch
            }

            // 3. Non-Teletalk fallback.
            when (publicRes) {
                is com.getajob.tracker.domain.PortalAvailabilityResult.BrowserFallbackRequired -> {
                    message.value = publicRes.message
                    onOpenBrowser(publicRes.browserUrl)
                }
                is com.getajob.tracker.domain.PortalAvailabilityResult.NotPublished -> {
                    message.value = publicRes.message
                }
                is com.getajob.tracker.domain.PortalAvailabilityResult.Error -> {
                    message.value = publicRes.message
                }
                is com.getajob.tracker.domain.PortalAvailabilityResult.Available -> Unit
            }
        }
    }

    fun archiveCircularPdfToDrive(context: Context) {
        val pdfUrl = uiState.value.post?.circularPdfUrl
        if (pdfUrl.isNullOrBlank()) {
            message.value = "Circular PDF URL unavailable — tap Refresh first"
            return
        }
        viewModelScope.launch {
            isFetching.value = true
            runCatching {
                val staged = pendingUploadCache.stageFromUrl(sharedHttpClient, pdfUrl)
                val settings = settingsRepository.getSettings()
                message.value = when (
                    val outcome = documentUploadService.saveAndQueueDocument(
                        context = context,
                        postPrimaryId = postPrimaryId,
                        stage = DocumentStage.CIRCULAR,
                        stagedFile = staged.file,
                        displayName = staged.displayName ?: "circular.pdf",
                        mimeType = "application/pdf",
                        sizeBytes = staged.sizeBytes,
                        sourceUri = pdfUrl,
                        settings = settings
                    )
                ) {
                    is DocumentSaveOutcome.Queued -> "Queued ${outcome.fileName} for Google Drive"
                    is DocumentSaveOutcome.ReusedOrgCircular -> "Linked org Circular (${outcome.fileName})"
                    is DocumentSaveOutcome.SkippedDuplicate -> "Circular already saved (${outcome.existingFileName})"
                    is DocumentSaveOutcome.SavedLocallyOffline -> "Saved Circular locally — ${outcome.reason}"
                    is DocumentSaveOutcome.Rejected -> outcome.reason
                }
            }.onFailure { err ->
                message.value = "PDF download failed: ${err.message ?: "error"}"
            }
            isFetching.value = false
        }
    }

    fun retryDocumentUpload(context: Context, doc: DriveDocumentEntity) {
        if (doc.localTempPath.isNullOrBlank() && doc.sourceUri.isNullOrBlank()) {
            message.value = "File reference missing — please re-pick the file"
            return
        }
        viewModelScope.launch {
            jobRepository.upsertDriveDocument(doc.copy(uploadState = UploadState.QUEUED))
            DriveUploadWorker.enqueueJobDocument(context, doc.id)
            message.value = "Retrying ${doc.fileName}"
        }
    }

    fun cancelOrRemovePendingDocument(doc: DriveDocumentEntity) {
        viewModelScope.launch {
            pendingSafSourceUris.value = pendingSafSourceUris.value - doc.id
            pendingUploadCache.deleteFile(doc.localTempPath)
            if (doc.driveFileId.isNullOrBlank()) {
                jobRepository.deleteDriveDocument(doc.id)
            } else {
                jobRepository.upsertDriveDocument(
                    doc.copy(uploadState = UploadState.UPLOADED, localTempPath = null)
                )
            }
            message.value = "Pending temp file deleted"
        }
    }

    private data class DetailTransient(
        val fetching: Boolean,
        val downloadingAppCopy: Boolean,
        val downloadingAdmitCard: Boolean,
        val msg: String?,
        val uri: Uri?,
        val liveRuleReport: CircularRuleDetectionReport? = null
    )

    companion object {
        fun factory(
            postPrimaryId: String,
            jobRepository: JobRepository,
            settingsRepository: SettingsRepository,
            pendingUploadCache: PendingUploadCache,
            sharedHttpClient: OkHttpClient,
            profileRepository: FormFillKitRepository? = null,
            applicantCopyClient: TeletalkApplicantCopyClient = TeletalkApplicantCopyClient(),
            circularRuleCache: CircularRuleCache? = null,
            bengaliOcrEngine: BengaliOcrEngine? = null,
            sharedCircularStore: SharedCircularStore? = null,
            circularPreloadManager: com.getajob.tracker.worker.CircularPreloadManager? = null,
            portalDownloadService: PortalDocumentDownloadService? = null,
            documentUploadService: DocumentUploadService? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return JobDetailViewModel(
                    postPrimaryId,
                    jobRepository,
                    settingsRepository,
                    pendingUploadCache,
                    sharedHttpClient,
                    profileRepository,
                    applicantCopyClient,
                    circularRuleCache,
                    bengaliOcrEngine,
                    sharedCircularStore,
                    circularPreloadManager,
                    portalDownloadService ?: PortalDocumentDownloadService(
                        jobRepository = jobRepository,
                        applicantCopyClient = applicantCopyClient,
                        pendingUploadCache = pendingUploadCache
                    ),
                    documentUploadService ?: DocumentUploadService(
                        jobRepository = jobRepository,
                        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
                    )
                ) as T
            }
        }
    }
}
