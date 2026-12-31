package com.getajob.tracker.ui.docs

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.getajob.tracker.data.doc.DocumentTextPipeline
import com.getajob.tracker.data.doc.ExtractedTextResult
import com.getajob.tracker.data.doc.ExtractionStatus
import com.getajob.tracker.data.doc.UploadErrorClassifier
import com.getajob.tracker.data.doc.UploadFailureInfo
import com.getajob.tracker.data.doc.UploadFailureStore
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.DocumentSaveOutcome
import com.getajob.tracker.data.remote.DocumentUploadService
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.data.remote.FindCorrectPostResult
import com.getajob.tracker.data.remote.RecruitmentDeletionOutcome
import com.getajob.tracker.data.remote.RecruitmentDeletionService
import com.getajob.tracker.data.remote.SmsFindCorrectPostCoordinator
import com.getajob.tracker.data.remote.SmsRecruitmentRecoveryService
import com.getajob.tracker.data.remote.SmsRecoveryLookupResult
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveAuthManager
import com.getajob.tracker.data.remote.PortalDocumentDownloadService
import com.getajob.tracker.data.remote.PortalDocumentOutcome
import com.getajob.tracker.data.remote.TeletalkApplicantCopyClient
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.ApplicationStatus
import com.getajob.tracker.domain.CircularEducationRequirement
import com.getajob.tracker.domain.CredentialAssociationAudit
import com.getajob.tracker.domain.CredentialDocumentLookup
import com.getajob.tracker.domain.DocumentIntelligence
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.ExtractedDocumentInfo
import com.getajob.tracker.domain.JobMatchCandidate
import com.getajob.tracker.domain.ParsedSmsCredential
import com.getajob.tracker.domain.SmsAutoMatchPolicy
import com.getajob.tracker.domain.SmsPasswordParser
import com.getajob.tracker.domain.TeletalkUrlHelper
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.worker.DriveUploadWorker
import com.getajob.tracker.worker.PendingUploadCache
import com.getajob.tracker.worker.StagedUploadFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class PendingImportReview(
    val sourceUri: Uri,
    val staged: StagedUploadFile,
    val extraction: ExtractedTextResult,
    val extracted: ExtractedDocumentInfo,
    val matchCandidates: List<JobMatchCandidate>,
    val selectedStage: DocumentStage,
    val selectedPostId: String?,
    val existingCredForSelectedJob: Boolean,
    val existingUserIdForSelectedJob: String?,
    val saveCredentialsConfirmed: Boolean,
    val applyToJob: Boolean,
    val inlineSmsStatus: String? = null,
    val inlineSmsIsError: Boolean = false,
    val inlineSmsConflictNeedsConfirmation: Boolean = false,
    val inlineSmsConflictAcknowledged: Boolean = false,
    val inlineSmsHasCompletedPayment: Boolean = false
) {
    val usedOcr: Boolean get() = extraction.usedOcr
}

enum class SmsRecoveryLookupStatus {
    IDLE,
    SEARCHING,
    RECOVERED,
    FAILED,
    NOT_FOUND,
    BLOCKED_PENDING_DELETION
}

data class PendingSmsReview(
    val requestId: Long = 0L,
    val transientRawText: String = "",
    val parsed: ParsedSmsCredential,
    val matchCandidates: List<JobMatchCandidate>,
    val selectedPostId: String?,
    val existingCredForSelectedJob: Boolean,
    val saveConfirmed: Boolean,
    val conflictNeedsConfirmation: Boolean = false,
    val conflictAcknowledged: Boolean = false,
    val missingExactMatchHint: String? = null,
    val recoveryStatus: SmsRecoveryLookupStatus = SmsRecoveryLookupStatus.IDLE,
    val recoveryMessage: String? = null,
    val canRetryRecovery: Boolean = false
)

data class DocumentsUiState(
    val isLoaded: Boolean = false,
    val allDocuments: List<DriveDocumentEntity> = emptyList(),
    val inboxDocuments: List<InboxDocumentEntity> = emptyList(),
    val savedCredentials: List<JobCredentialEntity> = emptyList(),
    val pendingDeletions: List<com.getajob.tracker.data.local.PendingDeletionEntity> = emptyList(),
    val uploadFailures: Map<String, UploadFailureInfo> = emptyMap(),
    val associationAudits: Map<String, CredentialAssociationAudit> = emptyMap(),
    val jobsById: Map<String, JobPostEntity> = emptyMap(),
    val allJobs: List<JobPostEntity> = emptyList(),
    val searchQuery: String = "",
    val driveConnected: Boolean = false,
    val isAnalyzingImport: Boolean = false,
    val analyzingStepLabel: String? = null,
    val pendingReview: PendingImportReview? = null,
    val pendingSmsReview: PendingSmsReview? = null,
    val smsRecoveryRequest: com.getajob.tracker.ui.components.SmsRecoveryRequest? = null,
    val message: String? = null
)

class DocumentsViewModel(
    private val jobRepository: JobRepository,
    private val profileRepository: FormFillKitRepository,
    private val settingsRepository: SettingsRepository,
    private val pendingUploadCache: PendingUploadCache,
    private val driveApiClient: GoogleDriveApiClient,
    private val driveAuthManager: GoogleDriveAuthManager,
    private val applicantCopyClient: TeletalkApplicantCopyClient = TeletalkApplicantCopyClient(),
    private val portalDownloadService: PortalDocumentDownloadService = PortalDocumentDownloadService(
        jobRepository = jobRepository,
        applicantCopyClient = applicantCopyClient,
        pendingUploadCache = pendingUploadCache
    ),
    private val documentTextPipeline: DocumentTextPipeline = DocumentTextPipeline(),
    private val documentUploadService: DocumentUploadService = DocumentUploadService(
        jobRepository = jobRepository,
        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
    ),
    private val recruitmentDeletionService: RecruitmentDeletionService = RecruitmentDeletionService(
        jobRepository = jobRepository,
        settingsRepository = settingsRepository,
        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
    ),
    private val smsRecruitmentRecoveryService: SmsRecruitmentRecoveryService = SmsRecruitmentRecoveryService(
        jobRepository = jobRepository
    ),
    private val smsFindCorrectPostCoordinator: SmsFindCorrectPostCoordinator = SmsFindCorrectPostCoordinator(
        jobRepository = jobRepository,
        recoveryService = smsRecruitmentRecoveryService
    ),
    private val uploadFailureStore: UploadFailureStore? = null
) : ViewModel() {

    private val isAnalyzing = MutableStateFlow(false)
    private val analyzingStep = MutableStateFlow<String?>(null)
    private val pendingReview = MutableStateFlow<PendingImportReview?>(null)
    private val pendingSmsReview = MutableStateFlow<PendingSmsReview?>(null)
    private val smsRecoveryRequest = MutableStateFlow<com.getajob.tracker.ui.components.SmsRecoveryRequest?>(null)
    private val searchQuery = MutableStateFlow("")
    private val message = MutableStateFlow<String?>(null)

    fun updateSearchQuery(query: String) {
        searchQuery.value = query
    }

    private val transientFlow = combine(
        isAnalyzing,
        analyzingStep,
        pendingReview,
        combine(pendingSmsReview, smsRecoveryRequest) { sms, rec -> sms to rec },
        combine(searchQuery, message) { q, m -> q to m }
    ) { a, step, r, (sms, rec), (q, m) ->
        ImportStatusTuple(a, step, r, sms, m, q, rec)
    }

    val uiState: StateFlow<DocumentsUiState> = combine(
        combine(
            jobRepository.observeAllDocuments(),
            jobRepository.observeAllCredentials()
        ) { docs, creds -> docs to creds },
        combine(
            jobRepository.observeInboxDocuments(),
            jobRepository.observeActivePendingDeletions()
        ) { inbox, pending -> inbox to pending },
        jobRepository.observeAllStoredPosts(),
        combine(
            settingsRepository.settingsFlow,
            uploadFailureStore?.failuresFlow ?: kotlinx.coroutines.flow.flowOf(emptyMap())
        ) { settings, failures -> settings to failures },
        transientFlow
    ) { (docs, creds), (inbox, pendingDel), posts, (settings, failures), status ->
        val activeJobs = posts.filter { !it.isDismissed }
        val jobsMap = posts.associateBy { it.postPrimaryId }
        val audits = jobRepository.auditCredentialAssociations(creds, jobsMap)
        DocumentsUiState(
            isLoaded = true,
            allDocuments = docs,
            inboxDocuments = inbox,
            savedCredentials = creds,
            pendingDeletions = pendingDel,
            uploadFailures = failures,
            associationAudits = audits,
            jobsById = jobsMap,
            allJobs = activeJobs,
            searchQuery = status.searchQuery,
            driveConnected = settings.driveConnected && !settings.driveNeedsReconnect,
            isAnalyzingImport = status.analyzing,
            analyzingStepLabel = status.stepLabel,
            pendingReview = status.review,
            pendingSmsReview = status.smsReview,
            smsRecoveryRequest = status.smsRecovery,
            message = status.message
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = DocumentsUiState()
    )

    // --- Smart Document Import (PDF / Image / Share Sheet) ---

    fun startSmartImport(context: Context, uri: Uri) {
        if (isAnalyzing.value) return
        viewModelScope.launch {
            isAnalyzing.value = true
            analyzingStep.value = "Validating and staging file…"
            var stagedForCleanup: StagedUploadFile? = null
            runCatching {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
                val staged = pendingUploadCache.stageFromUri(context.contentResolver, uri)
                stagedForCleanup = staged
                analyzeStagedDocument(context, uri, staged)
            }.onFailure { err ->
                stagedForCleanup?.let { pendingUploadCache.deleteFile(it.file.absolutePath) }
                val friendly = when (err) {
                    is SecurityException -> "Permission denied for shared file. Use the Import button to pick it."
                    else -> err.message ?: "invalid file"
                }
                message.value = "Could not import document: $friendly"
            }
            analyzingStep.value = null
            isAnalyzing.value = false
        }
    }

    fun retryPendingOcr(context: Context) {
        val current = pendingReview.value ?: return
        if (isAnalyzing.value) return
        viewModelScope.launch {
            isAnalyzing.value = true
            analyzingStep.value = "Retrying on-device OCR…"
            runCatching {
                analyzeStagedDocument(context, current.sourceUri, current.staged)
            }.onFailure { err ->
                message.value = "Retry failed: ${err.message ?: "error"}"
            }
            analyzingStep.value = null
            isAnalyzing.value = false
        }
    }

    private suspend fun analyzeStagedDocument(
        context: Context,
        sourceUri: Uri,
        staged: StagedUploadFile
    ) {
        analyzingStep.value = if (staged.mimeType == "application/pdf") {
            "Extracting PDF text (with OCR fallback)…"
        } else {
            "Running on-device OCR…"
        }
        val extraction = documentTextPipeline.extractForImport(
            context = context,
            file = staged.file,
            mimeType = staged.mimeType
        )
        analyzingStep.value = "Matching application records…"
        val info = DocumentIntelligence.analyze(extraction.text, staged.displayName)
        val jobs = jobRepository.getVisibleJobsSnapshot()
        val knownUserIds = runCatching { jobRepository.getKnownUserIdsByPost() }.getOrDefault(emptyMap())
        val matches = DocumentIntelligence.matchJobs(info, extraction.text, jobs, knownUserIds)
        val firstMatch = matches.firstOrNull()
        val bestMatchId = firstMatch?.takeIf {
            !it.hasOrgConflict && (it.isExactMatch || (matches.size == 1 && it.score >= 45) || it.score >= 60)
        }?.post?.postPrimaryId
        val existingCred = bestMatchId?.let { jobRepository.getVisibleCredentialByPostId(it) }
        val lowOcrQuality = (extraction.ocrEngineConfidence != null && extraction.ocrEngineConfidence < 55) ||
            (extraction.usedOcr && extraction.readableSignalScore < 0.72f)

        pendingReview.value = PendingImportReview(
            sourceUri = sourceUri,
            staged = staged,
            extraction = extraction,
            extracted = info,
            matchCandidates = matches,
            selectedStage = info.probableStage.activeNormalized(),
            selectedPostId = bestMatchId,
            existingCredForSelectedJob = existingCred != null,
            existingUserIdForSelectedJob = existingCred?.userId,
            // Never auto-confirm low-OCR-quality credentials without explicit review!
            saveCredentialsConfirmed = bestMatchId != null && info.hasCredentialFields() && existingCred == null && !lowOcrQuality,
            applyToJob = bestMatchId != null && !lowOcrQuality && (
                !info.rollNumber.isNullOrBlank() ||
                    !info.examVenue.isNullOrBlank() ||
                    info.examDateEpochMillis != null ||
                    info.educationRequirement != null ||
                    info.suggestedStatus != null
                )
        )
    }

    fun updateReviewExtractedFields(
        userId: String? = null,
        rollNumber: String? = null
    ) {
        val current = pendingReview.value ?: return
        val nextInfo = current.extracted.copy(
            userId = userId?.trim()?.takeIf { it.isNotEmpty() } ?: current.extracted.userId,
            rollNumber = rollNumber?.trim()?.takeIf { it.isNotEmpty() } ?: current.extracted.rollNumber
        )
        pendingReview.value = current.copy(
            extracted = nextInfo,
            saveCredentialsConfirmed = current.saveCredentialsConfirmed ||
                (current.selectedPostId != null && !userId.isNullOrBlank())
        )
    }

    fun updateReviewSelection(
        stage: DocumentStage? = null,
        postId: String? = null,
        clearPost: Boolean = false,
        saveCredentialsConfirmed: Boolean? = null,
        applyToJob: Boolean? = null
    ) {
        val current = pendingReview.value ?: return
        viewModelScope.launch {
            val nextPostId = if (clearPost) null else (postId ?: current.selectedPostId)
            val existingCred = if (nextPostId != current.selectedPostId && nextPostId != null) {
                jobRepository.getVisibleCredentialByPostId(nextPostId)
            } else null
            val hasCred = if (nextPostId != current.selectedPostId) existingCred != null else current.existingCredForSelectedJob
            val prevUid = if (nextPostId != current.selectedPostId) existingCred?.userId else current.existingUserIdForSelectedJob
            pendingReview.value = current.copy(
                selectedStage = stage?.activeNormalized() ?: current.selectedStage,
                selectedPostId = nextPostId,
                existingCredForSelectedJob = hasCred,
                existingUserIdForSelectedJob = prevUid,
                saveCredentialsConfirmed = saveCredentialsConfirmed ?: (
                    if (nextPostId != current.selectedPostId) {
                        nextPostId != null && current.extracted.hasCredentialFields() && existingCred == null
                    } else current.saveCredentialsConfirmed
                ),
                applyToJob = applyToJob ?: current.applyToJob,
                inlineSmsConflictNeedsConfirmation = if (nextPostId != current.selectedPostId) false else current.inlineSmsConflictNeedsConfirmation,
                inlineSmsConflictAcknowledged = if (nextPostId != current.selectedPostId) false else current.inlineSmsConflictAcknowledged
            )
        }
    }

    /**
     * One-tap inline clipboard extraction inside `SmartImportReviewDialog` (Pass K Part 3).
     * Never opens a second manual paste dialog, never loses document state, never logs clipboard
     * or credential values, and never silently overwrites conflicting credentials.
     */
    fun extractInlineSmsFromClipboard(rawText: String?) {
        val current = pendingReview.value ?: return
        val text = rawText?.trim().orEmpty()
        if (text.isEmpty()) {
            pendingReview.value = current.copy(
                inlineSmsStatus = "Clipboard is empty — copy a Teletalk payment SMS first.",
                inlineSmsIsError = true
            )
            return
        }
        val (parsed, recovery) = com.getajob.tracker.ui.components.SmsPasteRecoveryHelper.parseOrRecover(text)
        if (parsed == null) {
            pendingReview.value = current.copy(
                inlineSmsStatus = recovery?.message
                    ?: "Could not detect User ID and Password in this SMS.",
                inlineSmsIsError = true
            )
            // Automatically open the focused SMS paste recovery interface!
            smsRecoveryRequest.value = recovery
            return
        }

        viewModelScope.launch {
            val jobs = jobRepository.getVisibleJobsSnapshot()
            val knownUserIds = runCatching { jobRepository.getKnownUserIdsByPost() }.getOrDefault(emptyMap())
            val smsMatches = SmsPasswordParser.matchApplications(parsed, text, jobs, knownUserIds)

            val currentSelectedId = current.selectedPostId
            val currentScore = currentSelectedId?.let { id ->
                smsMatches.firstOrNull { it.post.postPrimaryId == id }?.score
            } ?: 0
            val bestSmsMatch = smsMatches.firstOrNull()

            // Merge candidates cleanly keeping the user's current selection visible!
            val mergedCandidates = (smsMatches + current.matchCandidates)
                .distinctBy { it.post.postPrimaryId }
                .sortedWith(
                    compareByDescending<JobMatchCandidate> { it.matchTier.rank }
                        .thenByDescending { it.rawRankScore }
                )

            val targetPostId = currentSelectedId
            val existingCred = targetPostId?.let { jobRepository.getVisibleCredentialByPostId(it) }
            val nextUserId = parsed.userId?.takeIf { it.isNotBlank() } ?: current.extracted.userId
            val nextPass = parsed.password?.takeIf { it.isNotBlank() } ?: current.extracted.extractedPassword
            val hasConflict = existingCred != null && (
                (existingCred.userId.isNotBlank() && !nextUserId.isNullOrBlank() && !existingCred.userId.equals(nextUserId, ignoreCase = true)) ||
                    (existingCred.password.isNotBlank() && !nextPass.isNullOrBlank() && existingCred.password != nextPass)
                )

            val statusMessage = when {
                bestSmsMatch != null && currentSelectedId != null &&
                    bestSmsMatch.post.postPrimaryId != currentSelectedId &&
                    bestSmsMatch.score >= 70 &&
                    bestSmsMatch.score > currentScore + 15 ->
                    "SMS better matches ${bestSmsMatch.post.shortName ?: bestSmsMatch.post.orgName} · ${bestSmsMatch.post.postTitle} (${bestSmsMatch.score}%). Review selection below."
                bestSmsMatch != null && currentSelectedId == null && bestSmsMatch.score >= 60 ->
                    "Extracted SMS credentials — select a recruitment below (${bestSmsMatch.score}% match available)."
                hasConflict ->
                    "Extracted credentials conflict with existing login — confirm replacement before uploading."
                parsed.userId.isNullOrBlank() ->
                    "Password extracted from SMS (User ID missing — verify before saving)."
                parsed.password.isNullOrBlank() ->
                    "User ID extracted from SMS (Password missing)."
                else ->
                    "SMS credentials extracted (${bestSmsMatch?.score?.let { "$it% match" } ?: "verify recruitment"})."
            }

            val isDiscrepancy = bestSmsMatch != null && currentSelectedId != null &&
                bestSmsMatch.post.postPrimaryId != currentSelectedId &&
                bestSmsMatch.score >= 70 &&
                bestSmsMatch.score > currentScore + 15

            val updatedInfo = current.extracted.copy(
                userId = nextUserId,
                extractedPassword = nextPass,
                passwordDetected = !nextPass.isNullOrBlank(),
                applicationUrl = parsed.portalHost?.let { "https://$it" } ?: current.extracted.applicationUrl,
                applicationRef = parsed.referenceHint ?: current.extracted.applicationRef
            )
            val paymentCompleted = text.contains("payment completed", ignoreCase = true) ||
                text.contains("congrats", ignoreCase = true) ||
                text.contains("payment successful", ignoreCase = true) ||
                text.contains("সম্পন্ন", ignoreCase = true) ||
                (!parsed.userId.isNullOrBlank() && !parsed.password.isNullOrBlank())

            pendingReview.value = current.copy(
                extracted = updatedInfo,
                matchCandidates = mergedCandidates.ifEmpty { current.matchCandidates },
                // Preserve selected recruitment unless unassigned? Keep user's explicit selection intact!
                selectedPostId = currentSelectedId,
                existingCredForSelectedJob = existingCred != null,
                existingUserIdForSelectedJob = existingCred?.userId,
                saveCredentialsConfirmed = currentSelectedId != null && !isDiscrepancy,
                inlineSmsStatus = statusMessage,
                inlineSmsIsError = hasConflict || isDiscrepancy,
                inlineSmsConflictNeedsConfirmation = hasConflict,
                inlineSmsConflictAcknowledged = false,
                inlineSmsHasCompletedPayment = paymentCompleted
            )
        }
    }

    fun cancelPendingReview() {
        val current = pendingReview.value
        pendingReview.value = null
        if (current != null) {
            pendingUploadCache.deleteFile(current.staged.file.absolutePath)
        }
    }

    fun confirmPendingReview(context: Context) {
        val review = pendingReview.value ?: return
        val info = review.extracted
        val targetPostId = review.selectedPostId

        // Conflict guard: never silently overwrite DIFFERENT existing credentials!
        if (targetPostId != null && review.saveCredentialsConfirmed &&
            review.inlineSmsConflictNeedsConfirmation && !review.inlineSmsConflictAcknowledged
        ) {
            pendingReview.value = review.copy(
                inlineSmsConflictAcknowledged = true,
                inlineSmsStatus = "Tap Confirm & Upload again to replace the existing credentials.",
                inlineSmsIsError = true
            )
            return
        }

        pendingReview.value = null
        viewModelScope.launch {
            // Pass I.4 Section 5.4: My Profile autofill workflow removed completely.
            // Extracted document details NEVER populate or modify My Profile!

            val ext = DriveFilenameSequencer.resolveExtension(review.staged.displayName, review.staged.mimeType)
            val activeStage = review.selectedStage.activeNormalized()

            if (targetPostId != null) {
                val existingPost = jobRepository.getVisibleJobById(targetPostId)
                if (existingPost == null) {
                    pendingUploadCache.deleteFile(review.staged.file.absolutePath)
                    message.value = "Selected recruitment is no longer available (possibly deleted)."
                    return@launch
                }

                // Save confirmed credentials only after verified DB write; track exact outcome honestly!
                var credSaveError: String? = null
                var credSaved = false
                if (review.saveCredentialsConfirmed && !info.userId.isNullOrBlank()) {
                    val existingCred = jobRepository.getVisibleCredentialByPostId(targetPostId)
                    val passwordToSave = info.extractedPassword ?: existingCred?.password.orEmpty()
                    val saveRes = jobRepository.saveCredential(
                        postPrimaryId = targetPostId,
                        teletalkSubdomain = existingCred?.teletalkSubdomain
                            ?: TeletalkUrlHelper.extractSubdomainHost(info.applicationUrl ?: existingPost.applicationUrl),
                        userId = info.userId,
                        password = passwordToSave,
                        paymentRef = existingCred?.paymentRef ?: info.applicationRef
                    )
                    if (saveRes.isFailure) {
                        credSaveError = saveRes.exceptionOrNull()?.message ?: "database error"
                    } else {
                        credSaved = true
                    }
                }

                // Mark matched recruitment APPLIED when inline payment SMS was saved (never regress later stages!).
                if (credSaved && review.inlineSmsHasCompletedPayment &&
                    existingPost.status in setOf(
                        ApplicationStatus.DISCOVERED,
                        ApplicationStatus.SAVED,
                        ApplicationStatus.FEE_PENDING
                    )
                ) {
                    jobRepository.updateApplicationStatus(targetPostId, ApplicationStatus.APPLIED)
                }

                if (review.applyToJob) {
                    if (activeStage == DocumentStage.ADMIT_CARD || info.examDateEpochMillis != null || info.rollNumber != null) {
                        jobRepository.applyAdmitCardDetails(
                            postPrimaryId = targetPostId,
                            examDateAt = info.examDateEpochMillis,
                            rollNumber = info.rollNumber,
                            examVenue = info.examVenue,
                            reportingTimeText = info.reportingTimeText,
                            examInstructions = info.examInstructions
                        )
                    }
                    info.educationRequirement?.let { req ->
                        jobRepository.saveCircularEducationRequirement(
                            postPrimaryId = targetPostId,
                            educationReqJson = CircularEducationRequirement.encode(req)
                        )
                    }
                    val nextStatus = info.suggestedStatus
                    if (nextStatus != null && existingPost.status == ApplicationStatus.DISCOVERED) {
                        jobRepository.updateApplicationStatus(targetPostId, nextStatus)
                    }
                }

                // Shared unified persistence & Drive upload workflow across ALL import entry points!
                val currentSettings = settingsRepository.getSettings()
                val saveOutcome = documentUploadService.saveAndQueueDocument(
                    context = context,
                    postPrimaryId = targetPostId,
                    stage = activeStage,
                    stagedFile = review.staged.file,
                    displayName = review.staged.displayName,
                    mimeType = review.staged.mimeType,
                    sizeBytes = review.staged.sizeBytes,
                    sourceUri = review.sourceUri.toString(),
                    settings = currentSettings
                )

                val outcomePrefix = when (saveOutcome) {
                    is DocumentSaveOutcome.Queued -> "Queued ${saveOutcome.fileName} for Google Drive"
                    is DocumentSaveOutcome.ReusedOrgCircular -> "Linked org Circular (${saveOutcome.fileName})"
                    is DocumentSaveOutcome.SkippedDuplicate -> "Already saved (${saveOutcome.existingFileName})"
                    is DocumentSaveOutcome.SavedLocallyOffline -> "Saved locally — ${saveOutcome.reason}"
                    is DocumentSaveOutcome.Rejected -> "Could not save document: ${saveOutcome.reason}"
                }

                // Pass F Phase 9: Automatic org-level Circular association/upload when confirming Applicant Copy.
                var circularNote = ""
                if (activeStage == DocumentStage.APPLICANT_COPY && saveOutcome !is DocumentSaveOutcome.Rejected) {
                    val ownCircular = jobRepository.getDriveDocumentByPostAndStage(targetPostId, DocumentStage.CIRCULAR)
                    val reusable = jobRepository.findReusableOrgCircular(existingPost)
                    circularNote = when {
                        reusable != null && !reusable.driveFileId.isNullOrBlank() -> {
                            if (ownCircular == null) {
                                jobRepository.upsertDriveDocument(
                                    DriveDocumentEntity(
                                        postPrimaryId = targetPostId,
                                        stage = DocumentStage.CIRCULAR,
                                        sequenceNumber = DocumentStage.CIRCULAR.sequencePrefix,
                                        fileName = reusable.fileName,
                                        mimeType = reusable.mimeType,
                                        sizeBytes = reusable.sizeBytes,
                                        driveFileId = reusable.driveFileId,
                                        webViewLink = reusable.webViewLink,
                                        uploadState = UploadState.UPLOADED,
                                        localTempPath = null,
                                        uploadedAt = reusable.uploadedAt
                                    )
                                )
                            }
                            " · Reused org Circular"
                        }
                        ownCircular != null && !ownCircular.localTempPath.isNullOrBlank() && DocumentUploadService.isDriveReady(currentSettings) -> {
                            DriveUploadWorker.enqueueJobDocument(context, ownCircular.id)
                            " · Queued org Circular"
                        }
                        DocumentUploadService.isDriveReady(currentSettings) -> {
                            DriveUploadWorker.enqueueCircularSync(context, targetPostId)
                            " · Queued Circular sync"
                        }
                        else -> " · Circular unavailable locally or in Drive"
                    }
                }

                message.value = when {
                    credSaveError != null -> "$outcomePrefix, but credential save failed: $credSaveError"
                    credSaved -> "$outcomePrefix & saved credentials$circularNote"
                    else -> "$outcomePrefix$circularNote"
                }
            } else {
                val fileName = review.staged.displayName?.takeIf { it.isNotBlank() }
                    ?: DriveFilenameSequencer.buildDocumentFileName(activeStage, ext)
                val inboxId = jobRepository.upsertInboxDocument(
                    InboxDocumentEntity(
                        fileName = fileName,
                        mimeType = review.staged.mimeType,
                        sizeBytes = review.staged.sizeBytes,
                        stage = activeStage,
                        uploadState = if (uiState.value.driveConnected) UploadState.QUEUED else UploadState.FAILED,
                        localTempPath = review.staged.file.absolutePath,
                        sourceUri = review.sourceUri.toString(),
                        detectedOrg = info.organization,
                        detectedPost = info.postTitle,
                        extractedSummary = info.summaryLine().ifBlank { null },
                        processingState = when (review.extraction.status) {
                            ExtractionStatus.OCR_MODEL_UNAVAILABLE -> "OCR_UNAVAILABLE"
                            ExtractionStatus.OCR_FAILED,
                            ExtractionStatus.MALFORMED_PDF -> "FAILED"
                            else -> "NEEDS_REVIEW"
                        },
                        confidence = info.confidence
                    )
                )
                if (uiState.value.driveConnected) {
                    DriveUploadWorker.enqueueInboxDocument(context, inboxId)
                    message.value = "Saved to Needs Review & queued for Drive"
                } else {
                    message.value = "Saved to Needs Review — connect Google Drive to upload"
                }
            }
        }
    }

    // --- Pass F Phase 10: Explicit Shared 16222 SMS Password Import (Zero broad SMS permissions!) ---

    /**
     * Real Teletalk Applicant Copy downloader invoked from Documents cards or right after SMS save.
     */
    fun downloadApplicantCopy(
        context: Context,
        post: JobPostEntity,
        onOpenPdf: (localPath: String) -> Unit = {},
        onOpenBrowser: (String) -> Unit
    ) {
        viewModelScope.launch {
            when (
                val outcome = portalDownloadService.downloadAndPersist(
                    context = context,
                    post = post,
                    stage = DocumentStage.APPLICANT_COPY,
                    driveConnected = uiState.value.driveConnected,
                    skipIfUploaded = true
                )
            ) {
                is PortalDocumentOutcome.Saved -> {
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
        }
    }

    fun checkApplicantCopyDownload(
        post: JobPostEntity,
        onOpenBrowser: (String) -> Unit
    ) {
        viewModelScope.launch {
            val adapter = com.getajob.tracker.domain.PortalAdapterRegistry.resolve(
                post.applicationUrl,
                DocumentStage.APPLICANT_COPY
            )
            when (
                val res = adapter.checkAvailability(
                    postPrimaryId = post.postPrimaryId,
                    stage = DocumentStage.APPLICANT_COPY,
                    applicationUrl = post.applicationUrl,
                    knownPublicDocUrl = null
                )
            ) {
                is com.getajob.tracker.domain.PortalAvailabilityResult.BrowserFallbackRequired -> {
                    message.value = res.message
                    onOpenBrowser(res.browserUrl)
                }
                is com.getajob.tracker.domain.PortalAvailabilityResult.Available -> {
                    message.value = "Opening official Applicant Copy link…"
                    onOpenBrowser(res.downloadUrl)
                }
                is com.getajob.tracker.domain.PortalAvailabilityResult.NotPublished -> {
                    message.value = res.message
                }
                is com.getajob.tracker.domain.PortalAvailabilityResult.Error -> {
                    message.value = res.message
                }
            }
        }
    }

    private val smsImportGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    private var activeSmsRecoveryJob: kotlinx.coroutines.Job? = null

    fun startSharedSmsImport(rawText: String) {
        val gen = smsImportGeneration.incrementAndGet()
        activeSmsRecoveryJob?.cancel()
        activeSmsRecoveryJob = null
        viewModelScope.launch {
            val (parsed, recovery) = com.getajob.tracker.ui.components.SmsPasteRecoveryHelper.parseOrRecover(rawText)
            if (smsImportGeneration.get() != gen) return@launch
            if (parsed == null) {
                // Automatic recovery: open focused SMS paste input with keyboard & Paste button!
                smsRecoveryRequest.value = recovery
                return@launch
            }
            smsRecoveryRequest.value = null
            val jobs = jobRepository.getVisibleJobsSnapshot()
            val knownUserIds = runCatching { jobRepository.getKnownUserIdsByPost() }.getOrDefault(emptyMap())
            val matches = SmsPasswordParser.matchApplications(parsed, rawText, jobs, knownUserIds)
            val activePending = runCatching { jobRepository.getActivePendingDeletionsSnapshot() }.getOrDefault(emptyList())
            val selection = SmsAutoMatchPolicy.resolve(parsed, matches, activePending)
            val bestId = selection.selectedPostId
            val hasCred = bestId != null && jobRepository.getVisibleCredentialByPostId(bestId) != null
            if (smsImportGeneration.get() != gen) return@launch

            val hasLocalExactMatch = matches.firstOrNull()?.isExactMatch == true
            val hasExplicitHints = !parsed.orgHint.isNullOrBlank() && !parsed.postTitleHint.isNullOrBlank()
            val blockedByPending = selection.isBlockedByPendingDeletion
            val shouldAttemptAutoRecovery = !blockedByPending && !hasLocalExactMatch && hasExplicitHints

            pendingSmsReview.value = PendingSmsReview(
                requestId = gen,
                transientRawText = rawText,
                parsed = parsed,
                // Never show wrong/conflicting/45% candidates when the exact recruitment is pending deletion!
                matchCandidates = if (blockedByPending) emptyList() else matches.filterNot { it.hasOrgConflict },
                selectedPostId = if (blockedByPending) null else bestId,
                existingCredForSelectedJob = if (blockedByPending) false else hasCred,
                saveConfirmed = false, // Always explicit user confirmation!
                missingExactMatchHint = if (blockedByPending || shouldAttemptAutoRecovery) null else selection.missingExactMatchHint,
                recoveryStatus = when {
                    blockedByPending -> SmsRecoveryLookupStatus.BLOCKED_PENDING_DELETION
                    shouldAttemptAutoRecovery -> SmsRecoveryLookupStatus.SEARCHING
                    else -> SmsRecoveryLookupStatus.IDLE
                },
                recoveryMessage = when {
                    blockedByPending -> SmsAutoMatchPolicy.PENDING_DELETION_BLOCK_MESSAGE
                    shouldAttemptAutoRecovery -> "Finding recruitment…"
                    else -> null
                },
                canRetryRecovery = false
            )

            if (shouldAttemptAutoRecovery) {
                launchSmsRecoveryLookup(gen = gen, parsed = parsed, rawText = rawText)
            }
        }
    }

    fun findCorrectPostForSms() {
        val current = pendingSmsReview.value ?: return
        if (current.recoveryStatus == SmsRecoveryLookupStatus.SEARCHING) return
        val gen = smsImportGeneration.incrementAndGet()
        activeSmsRecoveryJob?.cancel()
        pendingSmsReview.value = current.copy(
            requestId = gen,
            recoveryStatus = SmsRecoveryLookupStatus.SEARCHING,
            recoveryMessage = "Finding correct post…",
            missingExactMatchHint = null,
            canRetryRecovery = false
        )
        activeSmsRecoveryJob = viewModelScope.launch {
            val result = smsFindCorrectPostCoordinator.findCorrectPost(
                parsed = current.parsed,
                rawText = current.transientRawText,
                currentPostId = current.selectedPostId
            )
            if (smsImportGeneration.get() != gen) return@launch
            val latest = pendingSmsReview.value ?: return@launch
            if (latest.requestId != gen) return@launch

            when (result) {
                is FindCorrectPostResult.ExactMatch -> {
                    pendingSmsReview.value = latest.copy(
                        matchCandidates = result.allCandidates,
                        selectedPostId = result.candidate.post.postPrimaryId,
                        existingCredForSelectedJob = result.existingCredential != null,
                        saveConfirmed = false,
                        conflictNeedsConfirmation = false,
                        conflictAcknowledged = false,
                        missingExactMatchHint = null,
                        recoveryStatus = SmsRecoveryLookupStatus.RECOVERED,
                        recoveryMessage = if (result.recoveredFromAlljobs) {
                            "Recovered matching recruitment from Alljobs."
                        } else {
                            "Found matching recruitment."
                        },
                        canRetryRecovery = false
                    )
                }
                is FindCorrectPostResult.MultipleMatches -> {
                    pendingSmsReview.value = latest.copy(
                        matchCandidates = result.candidates,
                        selectedPostId = null,
                        existingCredForSelectedJob = false,
                        saveConfirmed = false,
                        conflictNeedsConfirmation = false,
                        conflictAcknowledged = false,
                        missingExactMatchHint = null,
                        recoveryStatus = SmsRecoveryLookupStatus.RECOVERED,
                        recoveryMessage = result.reason,
                        canRetryRecovery = false
                    )
                }
                is FindCorrectPostResult.BlockedByPendingDeletion -> {
                    pendingSmsReview.value = latest.copy(
                        recoveryStatus = SmsRecoveryLookupStatus.BLOCKED_PENDING_DELETION,
                        recoveryMessage = result.reason,
                        canRetryRecovery = true
                    )
                }
                is FindCorrectPostResult.NoValidMatch -> {
                    pendingSmsReview.value = latest.copy(
                        recoveryStatus = SmsRecoveryLookupStatus.NOT_FOUND,
                        recoveryMessage = result.reason,
                        canRetryRecovery = true
                    )
                }
                is FindCorrectPostResult.Failed -> {
                    pendingSmsReview.value = latest.copy(
                        recoveryStatus = SmsRecoveryLookupStatus.FAILED,
                        recoveryMessage = result.reason,
                        canRetryRecovery = true
                    )
                }
            }
        }
    }

    fun retrySmsRecovery() {
        findCorrectPostForSms()
    }

    private fun launchSmsRecoveryLookup(
        gen: Long,
        parsed: ParsedSmsCredential,
        rawText: String
    ) {
        activeSmsRecoveryJob = viewModelScope.launch {
            val lookupRes = smsRecruitmentRecoveryService.recover(parsed, rawText)
            if (smsImportGeneration.get() != gen) return@launch

            when (lookupRes) {
                is SmsRecoveryLookupResult.Recovered -> {
                    val refreshedJobs = jobRepository.getVisibleJobsSnapshot()
                    val knownUserIds = runCatching { jobRepository.getKnownUserIdsByPost() }.getOrDefault(emptyMap())
                    val refreshedMatches = SmsPasswordParser.matchApplications(parsed, rawText, refreshedJobs, knownUserIds)
                    val activePending = runCatching { jobRepository.getActivePendingDeletionsSnapshot() }.getOrDefault(emptyList())
                    val selection = SmsAutoMatchPolicy.resolve(parsed, refreshedMatches, activePending)
                    val bestId = selection.selectedPostId
                    val hasCred = bestId != null && jobRepository.getVisibleCredentialByPostId(bestId) != null
                    if (smsImportGeneration.get() != gen) return@launch

                    val current = pendingSmsReview.value ?: return@launch
                    if (current.requestId != gen) return@launch
                    pendingSmsReview.value = current.copy(
                        matchCandidates = refreshedMatches,
                        selectedPostId = bestId,
                        existingCredForSelectedJob = hasCred,
                        saveConfirmed = false,
                        missingExactMatchHint = selection.missingExactMatchHint,
                        recoveryStatus = SmsRecoveryLookupStatus.RECOVERED,
                        recoveryMessage = if (bestId != null) {
                            "Recovered recruitment from Alljobs."
                        } else {
                            "Found matching recruitments on Alljobs — select the correct post below."
                        },
                        canRetryRecovery = false
                    )
                }
                is SmsRecoveryLookupResult.BlockedByPendingDeletion -> {
                    val current = pendingSmsReview.value ?: return@launch
                    if (current.requestId != gen) return@launch
                    pendingSmsReview.value = current.copy(
                        recoveryStatus = SmsRecoveryLookupStatus.BLOCKED_PENDING_DELETION,
                        recoveryMessage = lookupRes.reason,
                        canRetryRecovery = true
                    )
                }
                is SmsRecoveryLookupResult.NotFound -> {
                    val current = pendingSmsReview.value ?: return@launch
                    if (current.requestId != gen) return@launch
                    val hasLocalCandidates = current.matchCandidates.any { !it.hasOrgConflict }
                    val honestMessage = if (hasLocalCandidates) {
                        "No exact match found on Alljobs. Review the local candidate(s) below before saving."
                    } else {
                        "No matching recruitment found in local Jobs or on Alljobs."
                    }
                    pendingSmsReview.value = current.copy(
                        recoveryStatus = SmsRecoveryLookupStatus.NOT_FOUND,
                        recoveryMessage = honestMessage,
                        canRetryRecovery = true
                    )
                }
                is SmsRecoveryLookupResult.Failed -> {
                    val current = pendingSmsReview.value ?: return@launch
                    if (current.requestId != gen) return@launch
                    pendingSmsReview.value = current.copy(
                        recoveryStatus = SmsRecoveryLookupStatus.FAILED,
                        recoveryMessage = lookupRes.message,
                        canRetryRecovery = true
                    )
                }
            }
        }
    }

    fun updateSmsSelection(postId: String? = null, saveConfirmed: Boolean? = null) {
        val current = pendingSmsReview.value ?: return
        viewModelScope.launch {
            val nextPostId = postId ?: current.selectedPostId
            val hasCred = if (nextPostId != current.selectedPostId) {
                nextPostId != null && jobRepository.getVisibleCredentialByPostId(nextPostId) != null
            } else current.existingCredForSelectedJob
            pendingSmsReview.value = current.copy(
                selectedPostId = nextPostId,
                existingCredForSelectedJob = hasCred,
                saveConfirmed = saveConfirmed ?: (if (nextPostId != current.selectedPostId) false else current.saveConfirmed),
                conflictNeedsConfirmation = if (nextPostId != current.selectedPostId) false else current.conflictNeedsConfirmation,
                conflictAcknowledged = if (nextPostId != current.selectedPostId) false else current.conflictAcknowledged
            )
        }
    }

    fun reportMessage(text: String) {
        message.value = text
    }

    fun dismissSmsRecovery() {
        smsRecoveryRequest.value = null
    }

    fun cancelSmsReview() {
        smsImportGeneration.incrementAndGet()
        activeSmsRecoveryJob?.cancel()
        activeSmsRecoveryJob = null
        pendingSmsReview.value = null
    }

    private val isConfirmingSms = java.util.concurrent.atomic.AtomicBoolean(false)

    fun confirmSmsCredential(
        context: Context? = null,
        downloadApplicantCopyAfter: Boolean = false,
        onOpenPdf: (String, String) -> Unit = { _, _ -> },
        onOpenBrowser: (String) -> Unit = {}
    ) {
        val review = pendingSmsReview.value ?: return
        val postId = review.selectedPostId
        if (postId == null) {
            message.value = "Select an application first."
            return
        }
        if (!isConfirmingSms.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
            val post = jobRepository.getVisibleJobById(postId)
            if (post == null) {
                message.value = "Selected recruitment is no longer available (possibly deleted)."
                return@launch
            }
            val existingCred = jobRepository.getVisibleCredentialByPostId(postId)
            val userIdToSave = review.parsed.userId?.takeIf { it.isNotBlank() }
                ?: existingCred?.userId.orEmpty()
            val passwordToSave = review.parsed.password?.takeIf { it.isNotBlank() }
                ?: existingCred?.password.orEmpty()
            if (userIdToSave.isBlank() && passwordToSave.isBlank()) {
                message.value = "No credential values to save."
                return@launch
            }
            // Conflict check: never silently overwrite DIFFERENT existing credentials!
            val hasConflict = SmsFindCorrectPostCoordinator.hasCredentialConflict(existingCred, review.parsed)
            if (hasConflict && !review.conflictAcknowledged) {
                pendingSmsReview.value = review.copy(
                    conflictNeedsConfirmation = true,
                    conflictAcknowledged = true
                )
                return@launch
            }
            // Never store generic alljobs.teletalk.com.bd inside saved credentials!
            val cleanSubdomain = applicantCopyClient.resolvePortalUrlForJob(
                credentialSubdomain = existingCred?.teletalkSubdomain ?: review.parsed.portalHost,
                postApplicationUrl = post.applicationUrl
            )?.let { TeletalkUrlHelper.extractSubdomainHost(it) }

            val saveRes = jobRepository.saveCredential(
                postPrimaryId = postId,
                teletalkSubdomain = cleanSubdomain,
                userId = userIdToSave,
                password = passwordToSave,
                paymentRef = existingCred?.paymentRef ?: review.parsed.referenceHint
            )
            if (saveRes.isFailure) {
                // Keep extracted result open and report the real failure!
                message.value = "Could not save credentials: ${saveRes.exceptionOrNull()?.message ?: "database error"}"
                return@launch
            }
            // Mark matched recruitment as APPLIED without regressing later stages (ADMIT_CARD/WRITTEN/VIVA/RESULT).
            if (post.status in setOf(
                    ApplicationStatus.DISCOVERED,
                    ApplicationStatus.SAVED,
                    ApplicationStatus.FEE_PENDING
                )
            ) {
                jobRepository.updateApplicationStatus(postId, ApplicationStatus.APPLIED)
            }
            smsImportGeneration.incrementAndGet()
            activeSmsRecoveryJob?.cancel()
            activeSmsRecoveryJob = null
            pendingSmsReview.value = null
            val targetLabel = "${post.shortName ?: post.orgName} · ${post.postTitle}"
            val currentSettings = settingsRepository.getSettings()
            val driveReady = DocumentUploadService.isDriveReady(currentSettings)
            val ownCircular = jobRepository.getDriveDocumentByPostAndStage(postId, DocumentStage.CIRCULAR)
            val needsCircularSync = driveReady && (
                ownCircular == null ||
                    ownCircular.uploadState != UploadState.UPLOADED ||
                    ownCircular.driveFileId.isNullOrBlank()
                )
            if (downloadApplicantCopyAfter && context != null) {
                downloadApplicantCopy(
                    context = context,
                    post = post,
                    onOpenPdf = { path -> onOpenPdf(post.postPrimaryId, path) },
                    onOpenBrowser = onOpenBrowser
                )
                // Always also ensure Circular sync runs (safe unique work; handles cases where Applicant Copy opens browser or fails).
                if (needsCircularSync) {
                    DriveUploadWorker.enqueueCircularSync(context, postId)
                }
            } else if (context != null && needsCircularSync) {
                DriveUploadWorker.enqueueCircularSync(context, postId)
                message.value = "Credentials saved, marked Applied & queued Circular for Drive: $targetLabel."
            } else {
                message.value = "Credentials saved & marked Applied: $targetLabel."
            }
            } finally {
                isConfirmingSms.set(false)
            }
        }
    }

    /**
     * Authoritative recruitment-level deletion invoked from Documents cards — executes the
     * EXACT SAME `RecruitmentDeletionService.deleteRecruitment(...)` operation as Applied!
     */
    fun deleteRecruitment(context: Context, postPrimaryId: String) {
        viewModelScope.launch {
            when (recruitmentDeletionService.deleteRecruitment(context, postPrimaryId)) {
                is RecruitmentDeletionOutcome.CompletedLocally ->
                    message.value = "Recruitment, documents, and credentials deleted."
                is RecruitmentDeletionOutcome.PendingCloudDeletion ->
                    message.value = "Deleted locally — removing cloud folder…"
                is RecruitmentDeletionOutcome.AlreadyInProgress ->
                    message.value = "Deletion already in progress."
                is RecruitmentDeletionOutcome.NotFound ->
                    message.value = "Recruitment was already removed."
            }
        }
    }

    /** Idempotently retries a pending Drive cleanup immediately + keeps durable WorkManager fallback. */
    fun retryPendingDeletion(
        context: Context,
        entry: com.getajob.tracker.data.local.PendingDeletionEntity,
        userConfirmedReview: Boolean = false
    ) {
        if (entry.status == com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_RESTORED_REVIEW && !userConfirmedReview) {
            message.value = "Confirm restored Drive deletion before resuming."
            return
        }
        val app = context.applicationContext as? com.getajob.tracker.GetAJobApp
        val needsNet = !entry.driveFolderId.isNullOrBlank() || entry.remainingDriveFileIdsJson != "[]"
        if (app != null) {
            viewModelScope.launch {
                val outcome = com.getajob.tracker.worker.RecruitmentDeletionWorker.runCleanupForPost(
                    container = app.container,
                    postPrimaryId = entry.postPrimaryId,
                    userConfirmedReview = userConfirmedReview
                )
                if (outcome == com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE) {
                    com.getajob.tracker.worker.RecruitmentDeletionWorker.enqueue(
                        context = context,
                        postPrimaryId = entry.postPrimaryId,
                        requiresNetwork = needsNet,
                        replaceExisting = true
                    )
                } else {
                    com.getajob.tracker.worker.RecruitmentDeletionWorker.cancel(app, entry.postPrimaryId)
                }
                message.value = when (outcome) {
                    com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.COMPLETED ->
                        "Google Drive cleanup finished."
                    com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.RETRYABLE_FAILURE ->
                        "Still waiting to finish cloud cleanup. Will retry automatically."
                    com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE ->
                        "Cloud cleanup paused — check the message above."
                }
            }
        } else {
            com.getajob.tracker.worker.RecruitmentDeletionWorker.enqueue(
                context = context,
                postPrimaryId = entry.postPrimaryId,
                requiresNetwork = needsNet,
                replaceExisting = true
            )
            message.value = "Retrying pending Google Drive cleanup."
        }
    }

    fun deleteCredential(postPrimaryId: String) {
        viewModelScope.launch {
            runCatching {
                jobRepository.deleteCredential(postPrimaryId)
            }.onSuccess {
                message.value = "Credentials removed."
            }.onFailure { err ->
                message.value = "Could not remove credentials: ${err.message ?: "database error"}"
            }
        }
    }

    // --- Pass F Phase 6: Safe Per-Post Document Deletion ---

    fun deleteDocumentsForPost(
        context: Context,
        postPrimaryId: String,
        deleteFromDrive: Boolean
    ) {
        viewModelScope.launch {
            val docs = uiState.value.allDocuments.filter { it.postPrimaryId == postPrimaryId }
            if (docs.isEmpty()) return@launch

            var driveFailedCount = 0
            val authToken = if (deleteFromDrive && docs.any { !it.driveFileId.isNullOrBlank() }) {
                when (val auth = driveAuthManager.requestAuthorization()) {
                    is DriveAuthOutcome.Authorized -> auth.accessToken
                    else -> null
                }
            } else null

            for (doc in docs) {
                DriveUploadWorker.cancelJobDocument(context, doc.id)
                pendingUploadCache.deleteFile(doc.localTempPath)

                val fileId = doc.driveFileId
                if (deleteFromDrive && !fileId.isNullOrBlank()) {
                    // Protect shared org-level Circular files referenced by another post!
                    val refCount = jobRepository.countReferencesToDriveFile(fileId)
                    if (refCount <= 1) {
                        val deleted = if (authToken != null) {
                            runCatching { driveApiClient.deleteFile(authToken, fileId) }.getOrDefault(false)
                        } else false
                        if (!deleted) driveFailedCount++
                    }
                }
                jobRepository.deleteDriveDocument(doc.id)
            }

            // Pass G: If deleting from Drive and this post has an exclusively-owned empty post folder
            // (NEVER the root or org folder!), remove the empty post folder from Drive safely.
            if (deleteFromDrive && authToken != null && driveFailedCount == 0) {
                val post = jobRepository.getAllJobsSnapshot().firstOrNull { it.postPrimaryId == postPrimaryId }
                val folderId = post?.driveFolderId
                val settings = settingsRepository.getSettings()
                if (!folderId.isNullOrBlank() &&
                    folderId != settings.driveRootFolderId &&
                    folderId != settings.driveKitFolderId &&
                    folderId != settings.driveInboxFolderId &&
                    jobRepository.countDocumentsForPost(postPrimaryId) == 0 &&
                    jobRepository.countPostsUsingDriveFolder(folderId) <= 1
                ) {
                    val folderDeleted = runCatching { driveApiClient.deleteFile(authToken, folderId) }.getOrDefault(false)
                    if (folderDeleted) {
                        jobRepository.clearDriveFolderId(postPrimaryId)
                    } else {
                        driveFailedCount++
                    }
                }
            }

            message.value = when {
                !deleteFromDrive -> "Removed ${docs.size} document(s) from Get a Job (Drive & original source files untouched)."
                driveFailedCount == 0 -> "Removed ${docs.size} document(s) from Get a Job and Google Drive."
                else -> "Removed from Get a Job, but $driveFailedCount item(s) could not be deleted from Google Drive."
            }
        }
    }

    fun assignInboxToJob(context: Context, inboxDoc: InboxDocumentEntity, targetPost: JobPostEntity) {
        viewModelScope.launch {
            val activeStage = inboxDoc.stage.activeNormalized()
            val ext = DriveFilenameSequencer.resolveExtension(inboxDoc.fileName, inboxDoc.mimeType)
            val otherNames = if (activeStage == DocumentStage.OTHER) {
                jobRepository.getOtherDriveFileNames(targetPost.postPrimaryId)
            } else emptyList()
            val newFileName = DriveFilenameSequencer.buildDocumentFileName(activeStage, ext, otherNames)
            val seq = if (activeStage == DocumentStage.OTHER) {
                DriveFilenameSequencer.nextOtherSequenceNumber(otherNames)
            } else activeStage.sequencePrefix

            var movedLink = inboxDoc.webViewLink
            var movedDriveId = inboxDoc.driveFileId
            if (!movedDriveId.isNullOrBlank() && uiState.value.driveConnected) {
                val auth = driveAuthManager.requestAuthorization()
                if (auth is DriveAuthOutcome.Authorized) {
                    runCatching {
                        val settings = settingsRepository.getSettings()
                        val rootId = driveApiClient.resolveValidatedRootFolder(
                            accessToken = auth.accessToken,
                            cachedRootFolderId = settings.driveRootFolderId
                        ).id
                        val orgFolder = driveApiClient.getOrCreateFolder(
                            auth.accessToken,
                            DriveFilenameSequencer.buildOrganizationFolderName(targetPost.shortName ?: targetPost.orgName),
                            rootId
                        )
                        // Pass G simplified hierarchy: Circular directly inside Org folder;
                        // Applicant Copy / Admit Card / Other directly inside Org/Post folder!
                        val targetParentId = if (activeStage == DocumentStage.CIRCULAR) {
                            orgFolder.id
                        } else {
                            val existingFolder = targetPost.driveFolderId
                            if (!existingFolder.isNullOrBlank() &&
                                driveApiClient.verifyBelongsToRoot(auth.accessToken, existingFolder, rootId)
                            ) {
                                existingFolder
                            } else {
                                driveApiClient.getOrCreateFolder(
                                    auth.accessToken,
                                    DriveFilenameSequencer.buildPostFolderName(targetPost.postTitle),
                                    orgFolder.id
                                ).id
                            }
                        }
                        val moved = driveApiClient.moveFileToFolder(
                            accessToken = auth.accessToken,
                            fileId = movedDriveId!!,
                            addParentId = targetParentId,
                            removeParentId = settings.driveInboxFolderId,
                            newName = newFileName
                        )
                        movedDriveId = moved.id
                        movedLink = moved.webViewLink ?: movedLink
                    }
                }
            }

            val docId = jobRepository.upsertDriveDocument(
                DriveDocumentEntity(
                    postPrimaryId = targetPost.postPrimaryId,
                    stage = activeStage,
                    sequenceNumber = seq,
                    fileName = newFileName,
                    mimeType = inboxDoc.mimeType,
                    sizeBytes = inboxDoc.sizeBytes,
                    driveFileId = movedDriveId,
                    webViewLink = movedLink,
                    uploadState = if (movedDriveId != null) UploadState.UPLOADED else inboxDoc.uploadState,
                    localTempPath = if (movedDriveId != null) null else inboxDoc.localTempPath,
                    uploadedAt = inboxDoc.uploadedAt,
                    sourceUri = inboxDoc.sourceUri
                )
            )
            jobRepository.deleteInboxDocument(inboxDoc.id)
            if (movedDriveId == null && uiState.value.driveConnected && !inboxDoc.localTempPath.isNullOrBlank()) {
                DriveUploadWorker.enqueueJobDocument(context, docId)
            }
            message.value = "Moved to ${targetPost.shortName ?: targetPost.orgName} · $newFileName"
        }
    }

    fun deleteInboxDocument(doc: InboxDocumentEntity, deleteFromDrive: Boolean = false) {
        viewModelScope.launch {
            pendingUploadCache.deleteFile(doc.localTempPath)
            var driveFailed = false
            if (deleteFromDrive && !doc.driveFileId.isNullOrBlank()) {
                val auth = driveAuthManager.requestAuthorization()
                if (auth is DriveAuthOutcome.Authorized) {
                    driveFailed = !runCatching {
                        driveApiClient.deleteFile(auth.accessToken, doc.driveFileId)
                    }.getOrDefault(false)
                } else {
                    driveFailed = true
                }
            }
            jobRepository.deleteInboxDocument(doc.id)
            message.value = when {
                !deleteFromDrive -> "Removed ${doc.fileName} from this device (Drive file untouched)."
                driveFailed -> "Removed locally, but could not delete from Google Drive."
                else -> "Removed ${doc.fileName} from this device and Google Drive."
            }
        }
    }

    fun retryDocumentUpload(
        context: Context,
        doc: DriveDocumentEntity,
        userConfirmedMobileData: Boolean = false
    ) {
        viewModelScope.launch {
            val settings = settingsRepository.getSettings()
            if (!DocumentUploadService.isDriveReady(settings)) {
                uploadFailureStore?.record(
                    UploadFailureStore.jobKey(doc.id),
                    UploadErrorClassifier.forDisconnected(needsReconnect = settings.driveNeedsReconnect)
                )
                message.value = if (settings.driveNeedsReconnect) {
                    UploadErrorClassifier.MSG_AUTH_EXPIRED
                } else {
                    UploadErrorClassifier.MSG_DRIVE_DISCONNECTED
                }
                return@launch
            }
            val allowMobile = userConfirmedMobileData || settings.allowUploadsOverMobileData
            val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
            val decision = com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateUpload(
                network = net,
                allowUploadsOverMobileData = allowMobile,
                isManualAction = true,
                userConfirmedOnce = userConfirmedMobileData
            )
            when (decision) {
                com.getajob.tracker.data.prefs.NetworkTransferDecision.BLOCKED_UNMETERED_ONLY -> {
                    jobRepository.upsertDriveDocument(doc.copy(uploadState = UploadState.QUEUED))
                    DriveUploadWorker.enqueueJobDocument(context, doc.id, allowMobileData = false)
                    message.value = "Queued for unmetered Wi-Fi (mobile data disabled)."
                    return@launch
                }
                com.getajob.tracker.data.prefs.NetworkTransferDecision.OFFLINE -> {
                    message.value = "Offline — upload will retry when internet is available."
                    return@launch
                }
                else -> Unit
            }
            uploadFailureStore?.clear(UploadFailureStore.jobKey(doc.id))
            jobRepository.upsertDriveDocument(doc.copy(uploadState = UploadState.QUEUED))
            DriveUploadWorker.enqueueJobDocument(context, doc.id, allowMobileData = allowMobile)
            message.value = "Retrying ${doc.fileName}"
        }
    }

    fun retryInboxUpload(
        context: Context,
        doc: InboxDocumentEntity,
        userConfirmedMobileData: Boolean = false
    ) {
        viewModelScope.launch {
            val settings = settingsRepository.getSettings()
            if (!DocumentUploadService.isDriveReady(settings)) {
                uploadFailureStore?.record(
                    UploadFailureStore.inboxKey(doc.id),
                    UploadErrorClassifier.forDisconnected(needsReconnect = settings.driveNeedsReconnect)
                )
                message.value = if (settings.driveNeedsReconnect) {
                    UploadErrorClassifier.MSG_AUTH_EXPIRED
                } else {
                    UploadErrorClassifier.MSG_DRIVE_DISCONNECTED
                }
                return@launch
            }
            val allowMobile = userConfirmedMobileData || settings.allowUploadsOverMobileData
            val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(context)
            val decision = com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateUpload(
                network = net,
                allowUploadsOverMobileData = allowMobile,
                isManualAction = true,
                userConfirmedOnce = userConfirmedMobileData
            )
            when (decision) {
                com.getajob.tracker.data.prefs.NetworkTransferDecision.BLOCKED_UNMETERED_ONLY -> {
                    jobRepository.upsertInboxDocument(doc.copy(uploadState = UploadState.QUEUED))
                    DriveUploadWorker.enqueueInboxDocument(context, doc.id, allowMobileData = false)
                    message.value = "Queued for unmetered Wi-Fi (mobile data disabled)."
                    return@launch
                }
                com.getajob.tracker.data.prefs.NetworkTransferDecision.OFFLINE -> {
                    message.value = "Offline — upload will retry when internet is available."
                    return@launch
                }
                else -> Unit
            }
            uploadFailureStore?.clear(UploadFailureStore.inboxKey(doc.id))
            jobRepository.upsertInboxDocument(doc.copy(uploadState = UploadState.QUEUED))
            DriveUploadWorker.enqueueInboxDocument(context, doc.id, allowMobileData = allowMobile)
            message.value = "Retrying ${doc.fileName}"
        }
    }

    fun clearMessage() {
        message.value = null
    }

    private data class ImportStatusTuple(
        val analyzing: Boolean,
        val stepLabel: String?,
        val review: PendingImportReview?,
        val smsReview: PendingSmsReview?,
        val message: String?,
        val searchQuery: String = "",
        val smsRecovery: com.getajob.tracker.ui.components.SmsRecoveryRequest? = null
    )

    companion object {
        fun factory(
            jobRepository: JobRepository,
            profileRepository: FormFillKitRepository,
            settingsRepository: SettingsRepository,
            pendingUploadCache: PendingUploadCache,
            driveApiClient: GoogleDriveApiClient,
            driveAuthManager: GoogleDriveAuthManager,
            applicantCopyClient: TeletalkApplicantCopyClient = TeletalkApplicantCopyClient(),
            portalDownloadService: PortalDocumentDownloadService? = null,
            documentTextPipeline: DocumentTextPipeline = DocumentTextPipeline(),
            documentUploadService: DocumentUploadService? = null,
            recruitmentDeletionService: RecruitmentDeletionService? = null,
            uploadFailureStore: UploadFailureStore? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return DocumentsViewModel(
                    jobRepository = jobRepository,
                    profileRepository = profileRepository,
                    settingsRepository = settingsRepository,
                    pendingUploadCache = pendingUploadCache,
                    driveApiClient = driveApiClient,
                    driveAuthManager = driveAuthManager,
                    applicantCopyClient = applicantCopyClient,
                    portalDownloadService = portalDownloadService ?: PortalDocumentDownloadService(
                        jobRepository = jobRepository,
                        applicantCopyClient = applicantCopyClient,
                        pendingUploadCache = pendingUploadCache
                    ),
                    documentTextPipeline = documentTextPipeline,
                    documentUploadService = documentUploadService ?: DocumentUploadService(
                        jobRepository = jobRepository,
                        uploadFailureStore = uploadFailureStore,
                        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
                    ),
                    recruitmentDeletionService = recruitmentDeletionService ?: RecruitmentDeletionService(
                        jobRepository = jobRepository,
                        settingsRepository = settingsRepository,
                        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
                    ),
                    uploadFailureStore = uploadFailureStore
                ) as T
            }
        }
    }
}
