package com.getajob.tracker.ui.kit

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.getajob.tracker.data.doc.KitImageProcessor
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.AcademicRecord
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.prefs.StructuredAddress
import com.getajob.tracker.data.prefs.WorkExperience
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveAuthManager
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.EducationQualification
import com.getajob.tracker.domain.ImageInspectionResult
import com.getajob.tracker.domain.PortalImagePreset
import com.getajob.tracker.domain.PortalImageSpecs
import com.getajob.tracker.domain.PortalImageValidationResult
import com.getajob.tracker.domain.PortalImageValidationStatus
import com.getajob.tracker.domain.PortalImageValidator
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.worker.DriveUploadWorker
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class KitUiState(
    val kit: FormFillKit = FormFillKit(),
    val allDocuments: List<DriveDocumentEntity> = emptyList(),
    val jobsById: Map<String, JobPostEntity> = emptyMap(),
    val driveConnected: Boolean = false,
    val driveNeedsReconnect: Boolean = false
) {
    val canUploadToDrive: Boolean get() = driveConnected && !driveNeedsReconnect
}

data class PendingKitImageReview(
    val isPhoto: Boolean,
    val tempPath: String,
    val originalDisplayName: String?,
    val inspection: ImageInspectionResult,
    val validation: PortalImageValidationResult,
    val isResizing: Boolean = false,
    val resizeError: String? = null
)

data class PendingJpegSave(
    val isPhoto: Boolean,
    val tempPath: String,
    val suggestedFileName: String,
    val inspection: ImageInspectionResult
)

class KitViewModel(
    private val repository: FormFillKitRepository,
    settingsRepository: SettingsRepository,
    jobRepository: JobRepository,
    private val pendingUploadCache: PendingUploadCache,
    private val driveApiClient: GoogleDriveApiClient,
    private val driveAuthManager: GoogleDriveAuthManager
) : ViewModel() {

    val statusMessage = MutableStateFlow<String?>(null)

    private val _pendingImageReview = MutableStateFlow<PendingKitImageReview?>(null)
    val pendingImageReview: StateFlow<PendingKitImageReview?> = _pendingImageReview.asStateFlow()

    private val _pendingJpegSave = MutableStateFlow<PendingJpegSave?>(null)
    val pendingJpegSave: StateFlow<PendingJpegSave?> = _pendingJpegSave.asStateFlow()

    private val _busyPhotoAction = MutableStateFlow(false)
    val busyPhotoAction: StateFlow<Boolean> = _busyPhotoAction.asStateFlow()

    private val _busySignatureAction = MutableStateFlow(false)
    val busySignatureAction: StateFlow<Boolean> = _busySignatureAction.asStateFlow()

    val uiState: StateFlow<KitUiState> = combine(
        repository.kitFlow,
        settingsRepository.settingsFlow,
        jobRepository.observeAllDocuments(),
        jobRepository.observeActiveFeedPosts()
    ) { kit, settings, docs, posts ->
        KitUiState(
            kit = kit,
            allDocuments = docs,
            jobsById = posts.associateBy { it.postPrimaryId },
            driveConnected = settings.driveConnected,
            driveNeedsReconnect = settings.driveNeedsReconnect
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = KitUiState()
    )

    fun savePersonalInfo(
        fullName: String,
        fullNameBn: String,
        fatherName: String,
        fatherNameBn: String,
        motherName: String,
        motherNameBn: String,
        dateOfBirth: String,
        gender: String,
        religion: String,
        maritalStatus: String,
        nationality: String,
        bloodGroup: String,
        nid: String,
        birthRegNo: String,
        passportNo: String,
        passportExpiry: String,
        drivingLicenseNo: String,
        drivingLicenseExpiry: String
    ) {
        viewModelScope.launch {
            repository.update {
                it.copy(
                    fullName = fullName.trim(),
                    fullNameBn = fullNameBn.trim(),
                    fatherName = fatherName.trim(),
                    fatherNameBn = fatherNameBn.trim(),
                    motherName = motherName.trim(),
                    motherNameBn = motherNameBn.trim(),
                    dateOfBirth = dateOfBirth.trim(),
                    gender = gender.trim(),
                    religion = religion.trim(),
                    maritalStatus = maritalStatus.trim(),
                    nationality = nationality.trim(),
                    bloodGroup = bloodGroup.trim(),
                    nid = nid.trim(),
                    birthRegNo = birthRegNo.trim(),
                    passportNo = passportNo.trim(),
                    passportExpiry = passportExpiry.trim(),
                    drivingLicenseNo = drivingLicenseNo.trim(),
                    drivingLicenseExpiry = drivingLicenseExpiry.trim()
                )
            }
            statusMessage.value = "Personal information saved"
        }
    }

    fun saveContactInfo(mobile: String, email: String) {
        viewModelScope.launch {
            repository.update {
                it.copy(mobile = mobile.trim(), email = email.trim())
            }
            statusMessage.value = "Contact information saved"
        }
    }

    fun saveStructuredAddresses(
        present: StructuredAddress,
        permanent: StructuredAddress,
        sameAsPresent: Boolean
    ) {
        viewModelScope.launch {
            repository.update {
                it.copy(
                    presentAddressStructured = present,
                    permanentAddressStructured = if (sameAsPresent) it.permanentAddressStructured else permanent,
                    sameAsPresentAddress = sameAsPresent,
                    presentAddress = present.formatSingleLine(),
                    permanentAddress = if (sameAsPresent) present.formatSingleLine() else permanent.formatSingleLine()
                )
            }
            statusMessage.value = "Addresses saved"
        }
    }

    fun saveDefaultQuota(quota: String) {
        viewModelScope.launch {
            repository.update { it.copy(defaultQuota = quota.trim()) }
            statusMessage.value = "Default quota updated"
        }
    }

    fun upsertWorkExperience(exp: WorkExperience) {
        viewModelScope.launch {
            repository.update { current ->
                val list = current.workExperiences.toMutableList()
                val idx = list.indexOfFirst { it.id == exp.id }
                if (idx >= 0) list[idx] = exp else list.add(exp)
                current.copy(workExperiences = list)
            }
            statusMessage.value = "Work experience saved"
        }
    }

    fun deleteWorkExperience(id: String) {
        viewModelScope.launch {
            repository.update { current ->
                current.copy(workExperiences = current.workExperiences.filterNot { it.id == id })
            }
            statusMessage.value = "Work experience removed"
        }
    }

    fun saveIdentity(
        fullName: String,
        fatherName: String,
        motherName: String,
        nid: String,
        birthRegNo: String,
        mobile: String,
        email: String
    ) {
        viewModelScope.launch {
            repository.update {
                it.copy(
                    fullName = fullName.trim(),
                    fatherName = fatherName.trim(),
                    motherName = motherName.trim(),
                    nid = nid.trim(),
                    birthRegNo = birthRegNo.trim(),
                    mobile = mobile.trim(),
                    email = email.trim()
                )
            }
        }
    }

    fun saveAddresses(present: String, permanent: String) {
        viewModelScope.launch {
            repository.update {
                it.copy(presentAddress = present.trim(), permanentAddress = permanent.trim())
            }
        }
    }

    fun saveAcademic(level: String, record: AcademicRecord) {
        viewModelScope.launch {
            repository.update { current ->
                when (level) {
                    "SSC" -> current.copy(ssc = record)
                    "HSC" -> current.copy(hsc = record)
                    "Honours" -> current.copy(honours = record)
                    "Masters" -> current.copy(masters = record)
                    else -> current
                }
            }
        }
    }

    fun clearPersonalInfo() {
        viewModelScope.launch {
            repository.update { it.withoutPersonalInfo() }
            statusMessage.value = "Personal information cleared"
        }
    }

    fun clearContactInfo() {
        viewModelScope.launch {
            repository.update { it.withoutContactInfo() }
            statusMessage.value = "Contact information cleared"
        }
    }

    fun clearAddresses() {
        viewModelScope.launch {
            repository.update { it.withoutAddresses() }
            statusMessage.value = "Addresses cleared"
        }
    }

    fun clearWorkExperiences() {
        viewModelScope.launch {
            repository.update { it.withoutWorkExperiences() }
            statusMessage.value = "Work experience cleared"
        }
    }

    fun upsertQualification(qualification: EducationQualification) {
        viewModelScope.launch {
            repository.update { current ->
                current.withUpsertedQualification(qualification)
            }
            statusMessage.value = "Qualification saved"
        }
    }

    fun deleteQualification(id: String) {
        viewModelScope.launch {
            repository.update { current ->
                current.withDeletedQualification(id)
            }
            statusMessage.value = "Qualification removed"
        }
    }

    /**
     * Stages a user-picked image into `cacheDir/pending_uploads/`, inspects its ACTUAL bytes
     * (never trusting filename extensions like `.bin`), validates automatically against the
     * Alljobs Profile spec (`300×300 JPG/PNG ≤100 KB` for Photo, `300×80 JPG/PNG ≤50 KB` for
     * Signature), and opens the review dialog without silently modifying or uploading the file.
     */
    fun stageKitImageForReview(context: Context, isPhoto: Boolean, uri: Uri) {
        if (!uiState.value.canUploadToDrive) {
            statusMessage.value = "Connect Google Drive in More → Backup & Restore before uploading"
            return
        }
        viewModelScope.launch {
            runCatching {
                _pendingImageReview.value?.let { old -> pendingUploadCache.deleteFile(old.tempPath) }
                val staged = pendingUploadCache.stageFromUri(context.contentResolver, uri, imagesOnly = true)
                val inspection = withContext(Dispatchers.IO) { KitImageProcessor.inspectFile(staged.file) }
                val spec = PortalImageSpecs.specFor(PortalImagePreset.ALLJOBS_PROFILE, isPhoto)
                val validation = PortalImageValidator.validate(inspection, spec)
                _pendingImageReview.value = PendingKitImageReview(
                    isPhoto = isPhoto,
                    tempPath = staged.file.absolutePath,
                    originalDisplayName = staged.displayName,
                    inspection = inspection,
                    validation = validation
                )
            }.onFailure { err ->
                statusMessage.value = "Unable to inspect selected image: ${err.message ?: "invalid file"}"
            }
        }
    }

    /**
     * User-triggered resize/compression creating a separate verified JPEG in `cacheDir/pending_uploads/`
     * to satisfy the Alljobs Profile spec. Never touches the original source file.
     */
    fun resizeStagedImageToJpeg() {
        val current = _pendingImageReview.value ?: return
        val spec = PortalImageSpecs.specFor(PortalImagePreset.ALLJOBS_PROFILE, current.isPhoto) ?: return
        if (current.isResizing) return
        _pendingImageReview.value = current.copy(isResizing = true, resizeError = null)
        viewModelScope.launch {
            runCatching {
                val src = File(current.tempPath)
                val dest = pendingUploadCache.newTempFile()
                val newInspection = withContext(Dispatchers.IO) {
                    KitImageProcessor.exportVerifiedJpeg(
                        sourceFile = src,
                        destFile = dest,
                        targetWidth = spec.requiredWidth,
                        targetHeight = spec.requiredHeight,
                        maxBytes = spec.maxBytes
                    )
                }
                val newValidation = PortalImageValidator.validate(newInspection, spec)
                pendingUploadCache.deleteFile(current.tempPath)
                _pendingImageReview.value = current.copy(
                    tempPath = dest.absolutePath,
                    inspection = newInspection,
                    validation = newValidation,
                    isResizing = false,
                    resizeError = null
                )
            }.onFailure { err ->
                _pendingImageReview.value = current.copy(
                    isResizing = false,
                    resizeError = err.message ?: "Unable to convert image to required JPEG size."
                )
            }
        }
    }

    fun confirmUploadReviewedImage(context: Context) {
        val review = _pendingImageReview.value ?: return
        if (!uiState.value.canUploadToDrive) {
            statusMessage.value = "Connect Google Drive in More → Backup & Restore before uploading"
            return
        }
        if (review.validation.status != PortalImageValidationStatus.VALID) {
            statusMessage.value = review.validation.failures.firstOrNull()
                ?: "Image does not meet Alljobs requirements — fix or resize before uploading."
            return
        }
        viewModelScope.launch {
            val tempFile = File(review.tempPath)
            val finalInspection = withContext(Dispatchers.IO) { KitImageProcessor.inspectFile(tempFile) }
            val spec = PortalImageSpecs.specFor(PortalImagePreset.ALLJOBS_PROFILE, review.isPhoto)
            val finalValidation = PortalImageValidator.validate(finalInspection, spec)
            if (finalValidation.status != PortalImageValidationStatus.VALID) {
                pendingUploadCache.deleteFile(review.tempPath)
                _pendingImageReview.value = null
                statusMessage.value = finalValidation.failures.firstOrNull()
                    ?: "Final validation failed — existing Drive image preserved."
                return@launch
            }
            val verifiedExt = DriveFilenameSequencer.resolveExtension(null, finalInspection.mimeType)
            val fileName = DriveFilenameSequencer.buildKitAssetFileName(review.isPhoto, verifiedExt)
            val existingId = if (review.isPhoto) uiState.value.kit.photoDriveFileId else uiState.value.kit.signatureDriveFileId
            repository.update { current ->
                if (review.isPhoto) {
                    current.copy(photoUploadState = UploadState.QUEUED, photoLocalTempPath = review.tempPath)
                } else {
                    current.copy(signatureUploadState = UploadState.QUEUED, signatureLocalTempPath = review.tempPath)
                }
            }
            DriveUploadWorker.enqueueKitAsset(
                context = context,
                isPhoto = review.isPhoto,
                tempPath = review.tempPath,
                fileName = fileName,
                mimeType = finalInspection.mimeType,
                existingFileId = existingId
            )
            _pendingImageReview.value = null
            statusMessage.value = "Queued $fileName for Google Drive"
        }
    }

    fun cancelPendingImageReview() {
        val review = _pendingImageReview.value ?: return
        _pendingImageReview.value = null
        pendingUploadCache.deleteFile(review.tempPath)
    }

    /**
     * Fetches the current Photo or Signature (from Google Drive or pending local temp),
     * verifies actual bytes (ignoring `.bin` or misleading extensions), produces a genuine
     * verified `.jpg` temp copy, and exposes [pendingJpegSave] so the UI launches Android SAF
     * `CreateDocument("image/jpeg")` without ever silently overwriting existing files.
     */
    fun prepareKitImageDownload(isPhoto: Boolean) {
        val busyFlow = if (isPhoto) _busyPhotoAction else _busySignatureAction
        if (busyFlow.value) return
        val label = if (isPhoto) "Photo" else "Signature"
        val kit = uiState.value.kit
        val driveFileId = if (isPhoto) kit.photoDriveFileId else kit.signatureDriveFileId
        val localTemp = if (isPhoto) kit.photoLocalTempPath else kit.signatureLocalTempPath

        busyFlow.value = true
        viewModelScope.launch {
            var fetchedTemp: File? = null
            var jpegTemp: File? = null
            var handedOff = false
            try {
                val sourceFile: File = when {
                    !driveFileId.isNullOrBlank() -> {
                        val token = when (val auth = driveAuthManager.requestAuthorization()) {
                            is DriveAuthOutcome.Authorized -> auth.accessToken
                            else -> throw IllegalStateException("Reconnect Google Drive to download $label.")
                        }
                        val tmp = pendingUploadCache.newTempFile()
                        fetchedTemp = tmp
                        driveApiClient.downloadFileTo(token, driveFileId, tmp, maxBytes = 10L * 1024L * 1024L)
                        tmp
                    }
                    !localTemp.isNullOrBlank() && File(localTemp).exists() -> File(localTemp)
                    else -> throw IllegalStateException("No $label is available to download.")
                }

                val outJpeg = pendingUploadCache.newTempFile()
                jpegTemp = outJpeg
                val verified = withContext(Dispatchers.IO) {
                    KitImageProcessor.exportVerifiedJpeg(sourceFile, outJpeg)
                }
                if (!verified.isGenuineJpeg) {
                    throw IllegalStateException("Downloaded $label could not be verified as a valid JPEG.")
                }
                _pendingJpegSave.value?.let { old -> pendingUploadCache.deleteFile(old.tempPath) }
                _pendingJpegSave.value = PendingJpegSave(
                    isPhoto = isPhoto,
                    tempPath = outJpeg.absolutePath,
                    suggestedFileName = DriveFilenameSequencer.buildKitAssetFileName(isPhoto, "jpg"),
                    inspection = verified
                )
                handedOff = true
            } catch (e: Exception) {
                statusMessage.value = "$label download failed: ${e.message ?: "error"}"
            } finally {
                fetchedTemp?.let { pendingUploadCache.deleteFile(it.absolutePath) }
                if (!handedOff) {
                    jpegTemp?.let { pendingUploadCache.deleteFile(it.absolutePath) }
                }
                busyFlow.value = false
            }
        }
    }

    fun completeSaveJpegToUri(context: Context, destUri: Uri) {
        val pending = _pendingJpegSave.value ?: return
        _pendingJpegSave.value = null
        val label = if (pending.isPhoto) "Photo" else "Signature"
        viewModelScope.launch {
            try {
                val src = File(pending.tempPath)
                if (!src.exists()) throw IllegalStateException("Temporary JPEG is no longer available.")
                val writtenBytes = withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(destUri, "w")
                        ?: throw IllegalStateException("Unable to open chosen save location.")
                    out.use { output ->
                        src.inputStream().use { input -> input.copyTo(output) }
                    }
                }
                if (writtenBytes <= 0L) {
                    throw IllegalStateException("Saved file was empty.")
                }
                statusMessage.value = "$label saved as genuine JPEG (${ImageInspectionResult.formatKb(writtenBytes)})"
            } catch (e: Exception) {
                statusMessage.value = "Failed to save $label: ${e.message ?: "error"}"
            } finally {
                pendingUploadCache.deleteFile(pending.tempPath)
            }
        }
    }

    fun cancelSaveJpeg() {
        val pending = _pendingJpegSave.value ?: return
        _pendingJpegSave.value = null
        pendingUploadCache.deleteFile(pending.tempPath)
    }

    /**
     * Deletes ONLY the selected image (Photo OR Signature), leaving its sibling and all profile
     * fields intact. When a Drive file ID is stored, refuses to clear local metadata if Drive
     * deletion fails (offline / expired auth) so UI state stays honest.
     */
    fun deleteKitImage(isPhoto: Boolean) {
        val busyFlow = if (isPhoto) _busyPhotoAction else _busySignatureAction
        if (busyFlow.value) return
        val label = if (isPhoto) "Photo" else "Signature"
        val kit = uiState.value.kit
        val driveFileId = if (isPhoto) kit.photoDriveFileId else kit.signatureDriveFileId
        val localTemp = if (isPhoto) kit.photoLocalTempPath else kit.signatureLocalTempPath

        busyFlow.value = true
        viewModelScope.launch {
            try {
                if (!driveFileId.isNullOrBlank()) {
                    val token = when (val auth = driveAuthManager.requestAuthorization()) {
                        is DriveAuthOutcome.Authorized -> auth.accessToken
                        else -> throw IllegalStateException("Reconnect Google Drive before deleting $label.")
                    }
                    driveApiClient.deleteFile(token, driveFileId)
                }
                pendingUploadCache.deleteFile(localTemp)
                repository.update { current ->
                    if (isPhoto) {
                        current.copy(
                            photoDriveFileId = null,
                            photoWebViewLink = null,
                            photoUploadState = null,
                            photoLocalTempPath = null
                        )
                    } else {
                        current.copy(
                            signatureDriveFileId = null,
                            signatureWebViewLink = null,
                            signatureUploadState = null,
                            signatureLocalTempPath = null
                        )
                    }
                }
                statusMessage.value = "$label deleted"
            } catch (e: Exception) {
                statusMessage.value = "Failed to delete $label: ${e.message ?: "error"}"
            } finally {
                busyFlow.value = false
            }
        }
    }

    fun retryKitImage(context: Context, isPhoto: Boolean) {
        val kit = uiState.value.kit
        val tempPath = if (isPhoto) kit.photoLocalTempPath else kit.signatureLocalTempPath
        if (tempPath.isNullOrBlank() || !File(tempPath).exists()) {
            statusMessage.value = "Temp file unavailable — please select the image again"
            return
        }
        if (!uiState.value.canUploadToDrive) {
            statusMessage.value = "Reconnect Google Drive in More → Backup & Restore first"
            return
        }
        val existingId = if (isPhoto) kit.photoDriveFileId else kit.signatureDriveFileId
        viewModelScope.launch {
            val inspection = withContext(Dispatchers.IO) { KitImageProcessor.inspectFile(File(tempPath)) }
            val spec = PortalImageSpecs.specFor(PortalImagePreset.ALLJOBS_PROFILE, isPhoto)
            val validation = PortalImageValidator.validate(inspection, spec)
            if (validation.status != PortalImageValidationStatus.VALID) {
                statusMessage.value = validation.failures.firstOrNull() ?: validation.summaryMessage
                return@launch
            }
            val verifiedExt = DriveFilenameSequencer.resolveExtension(null, inspection.mimeType)
            val fileName = DriveFilenameSequencer.buildKitAssetFileName(isPhoto, verifiedExt)
            repository.update { current ->
                if (isPhoto) current.copy(photoUploadState = UploadState.QUEUED)
                else current.copy(signatureUploadState = UploadState.QUEUED)
            }
            DriveUploadWorker.enqueueKitAsset(
                context = context,
                isPhoto = isPhoto,
                tempPath = tempPath,
                fileName = fileName,
                mimeType = inspection.mimeType,
                existingFileId = existingId
            )
            statusMessage.value = "Retrying $fileName"
        }
    }

    fun cancelPendingKitImage(isPhoto: Boolean) {
        val kit = uiState.value.kit
        val tempPath = if (isPhoto) kit.photoLocalTempPath else kit.signatureLocalTempPath
        viewModelScope.launch {
            pendingUploadCache.deleteFile(tempPath)
            repository.update { current ->
                if (isPhoto) {
                    current.copy(
                        photoLocalTempPath = null,
                        photoUploadState = if (current.photoDriveFileId != null) UploadState.UPLOADED else null
                    )
                } else {
                    current.copy(
                        signatureLocalTempPath = null,
                        signatureUploadState = if (current.signatureDriveFileId != null) UploadState.UPLOADED else null
                    )
                }
            }
            statusMessage.value = "Pending temp image deleted"
        }
    }

    fun clearStatusMessage() {
        statusMessage.value = null
    }

    companion object {
        fun factory(
            repository: FormFillKitRepository,
            settingsRepository: SettingsRepository,
            jobRepository: JobRepository,
            pendingUploadCache: PendingUploadCache,
            driveApiClient: GoogleDriveApiClient,
            driveAuthManager: GoogleDriveAuthManager
        ): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return KitViewModel(
                        repository = repository,
                        settingsRepository = settingsRepository,
                        jobRepository = jobRepository,
                        pendingUploadCache = pendingUploadCache,
                        driveApiClient = driveApiClient,
                        driveAuthManager = driveAuthManager
                    ) as T
                }
            }
    }
}
