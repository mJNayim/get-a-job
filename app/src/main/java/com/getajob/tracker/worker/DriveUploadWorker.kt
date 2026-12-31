package com.getajob.tracker.worker

import android.content.Context
import android.net.Uri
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
import com.getajob.tracker.data.doc.UploadErrorClassifier
import com.getajob.tracker.data.doc.UploadFailureStore
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.data.remote.GoogleDriveException
import android.util.Log
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.domain.CircularMatchDecision
import com.getajob.tracker.domain.CircularSyncOutcome
import com.getajob.tracker.domain.CircularSyncPolicy
import com.getajob.tracker.domain.DocumentStage
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.ExistingCircularCandidate
import com.getajob.tracker.domain.UploadState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Uploads staged files from cacheDir/pending_uploads/ to Google Drive v3 API using the
 * hierarchical Organization -> Job Post structure (`Get a Job/<Org>/<YYYY-MM>_<Post>_<Id>/`),
 * saves ONLY metadata to Room/DataStore, and immediately deletes the local temp file once Drive
 * confirms upload. Existing flat job folders are preserved untouched via driveFolderId.
 */
class DriveUploadWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as GetAJobApp).container
        return when (inputData.getString(KEY_MODE) ?: MODE_JOB_DOC) {
            MODE_KIT_ASSET -> uploadKitAsset(container)
            MODE_INBOX_DOC -> uploadInboxDocument(container)
            MODE_CIRCULAR_SYNC -> syncCircularOnly(container)
            else -> uploadJobDocument(container)
        }
    }

    private suspend fun restageIfMissing(
        container: com.getajob.tracker.di.AppContainer,
        tempPath: String?,
        sourceUri: String?,
        imagesOnly: Boolean = false
    ): File? {
        if (!tempPath.isNullOrBlank()) {
            val f = File(tempPath)
            if (f.exists() && f.length() > 0L) return f
        }
        if (sourceUri.isNullOrBlank()) return null
        return runCatching {
            val parsed = Uri.parse(sourceUri)
            container.pendingUploadCache.stageFromUri(
                contentResolver = applicationContext.contentResolver,
                uri = parsed,
                imagesOnly = imagesOnly
            ).file
        }.getOrNull()
    }

    private suspend fun canExecuteUploadNow(container: com.getajob.tracker.di.AppContainer): Boolean {
        val settings = container.settingsRepository.getSettings()
        val net = com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(applicationContext)
        val decision = com.getajob.tracker.data.prefs.NetworkPolicyHelper.evaluateUpload(
            network = net,
            allowUploadsOverMobileData = settings.allowUploadsOverMobileData,
            isManualAction = false
        )
        return decision == com.getajob.tracker.data.prefs.NetworkTransferDecision.ALLOWED
    }

    private suspend fun uploadJobDocument(container: com.getajob.tracker.di.AppContainer): Result {
        val docId = inputData.getLong(KEY_DOC_ID, -1L)
        if (docId <= 0L) return Result.failure()

        val db = container.databaseProvider()
        val docDao = db.driveDocumentDao()
        val postDao = db.jobPostDao()
        val doc = docDao.getById(docId) ?: return Result.success()
        // Recheck current mobile-data permission & Data Saver at EXECUTION time!
        if (!canExecuteUploadNow(container)) {
            if (doc.uploadState != UploadState.UPLOADED) {
                docDao.upsert(doc.copy(uploadState = UploadState.QUEUED))
            }
            return Result.retry()
        }
        val tempFile = restageIfMissing(container, doc.localTempPath, doc.sourceUri)
        if (tempFile == null) {
            container.uploadFailureStore.record(
                UploadFailureStore.jobKey(doc.id),
                UploadErrorClassifier.forMissingFile()
            )
            docDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = null))
            return Result.failure()
        }
        val activeTempPath = tempFile.absolutePath

        val post = postDao.getById(doc.postPrimaryId) ?: run {
            container.pendingUploadCache.deleteFile(activeTempPath)
            docDao.deleteById(doc.id)
            return Result.success()
        }

        // Refuse uploading if this recruitment is currently pending deletion (prevents Drive race/resurrection!).
        val pendingDel = db.pendingDeletionDao().getByPostId(doc.postPrimaryId)
        if (pendingDel != null && pendingDel.status != com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED) {
            container.pendingUploadCache.deleteFile(activeTempPath)
            return Result.success()
        }

        val token = when (val auth = container.driveAuthManager.requestAuthorization()) {
            is DriveAuthOutcome.Authorized -> auth.accessToken
            is DriveAuthOutcome.ResolutionRequired,
            is DriveAuthOutcome.AccountPickerRequired -> {
                val settings = container.settingsRepository.getSettings()
                val needsReconnect = auth is DriveAuthOutcome.ResolutionRequired || settings.driveNeedsReconnect
                container.settingsRepository.setDriveAuthState(connected = false, needsReconnect = needsReconnect)
                container.uploadFailureStore.record(
                    UploadFailureStore.jobKey(doc.id),
                    UploadErrorClassifier.forDisconnected(needsReconnect = needsReconnect)
                )
                docDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
                return Result.failure()
            }
            is DriveAuthOutcome.Failed -> {
                val settings = container.settingsRepository.getSettings()
                val failureInfo = if (!settings.driveConnected || settings.driveNeedsReconnect) {
                    UploadErrorClassifier.forDisconnected(needsReconnect = settings.driveNeedsReconnect)
                } else {
                    UploadErrorClassifier.classify(java.io.IOException(auth.message))
                }
                container.uploadFailureStore.record(UploadFailureStore.jobKey(doc.id), failureInfo)
                docDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
        }

        docDao.upsert(doc.copy(uploadState = UploadState.UPLOADING, localTempPath = activeTempPath))
        container.pendingUploadCache.markInUse(activeTempPath)

        return try {
            val rootFolderId = resolveRootFolderId(container, token)
            val orgName = DriveFilenameSequencer.buildOrganizationFolderName(post.shortName ?: post.orgName)
            val orgFolderId = container.driveApiClient.getOrCreateFolder(token, orgName, rootFolderId).id

            val normalizedStage = doc.stage.activeNormalized()
            val existingDriveId = if (normalizedStage != DocumentStage.OTHER) doc.driveFileId else null

            // Pass F exact BEPZA Drive hierarchy:
            //   Get a Job / <Org> / Circular.pdf                   (FILE directly inside Org folder!)
            //   Get a Job / <Org> / <Post Name> / Applicant Copy/  (or Admit Card/, Other/)
            // Existing driveFileIds are updated in place without silently moving prior files.
            val targetParentId: String
            val finalFileName: String
            if (normalizedStage == DocumentStage.CIRCULAR && existingDriveId.isNullOrBlank()) {
                targetParentId = orgFolderId
                val existingInOrg = runCatching {
                    container.driveApiClient.listCircularFilesInFolder(token, orgFolderId).map { it.name }
                }.getOrDefault(emptyList())
                val ext = DriveFilenameSequencer.resolveExtension(doc.fileName, doc.mimeType)
                finalFileName = DriveFilenameSequencer.buildOrganizationCircularFileName(
                    extension = ext,
                    circularIdOrMemo = post.circularId ?: post.postPrimaryId,
                    existingCircularNamesInOrg = existingInOrg
                )
            } else if (!existingDriveId.isNullOrBlank()) {
                val validatedPostFolder = post.driveFolderId?.takeIf { fid ->
                    container.driveApiClient.verifyBelongsToRoot(token, fid, rootFolderId)
                }
                targetParentId = validatedPostFolder ?: orgFolderId
                finalFileName = doc.fileName
            } else {
                var jobFolderId = post.driveFolderId
                if (jobFolderId.isNullOrBlank() ||
                    !container.driveApiClient.verifyBelongsToRoot(token, jobFolderId, rootFolderId)
                ) {
                    val siblingPosts = postDao.getAllSnapshot().filter {
                        it.postPrimaryId != post.postPrimaryId &&
                            DriveFilenameSequencer.buildOrganizationFolderName(it.shortName ?: it.orgName) == orgName
                    }
                    val cleanBase = DriveFilenameSequencer.buildPostFolderName(post.postTitle)
                    val collides = siblingPosts.any {
                        DriveFilenameSequencer.buildPostFolderName(it.postTitle).equals(cleanBase, ignoreCase = true)
                    }
                    val postFolderName = if (collides) {
                        DriveFilenameSequencer.buildPostFolderName(post.postTitle, post.postPrimaryId)
                    } else cleanBase
                    jobFolderId = container.driveApiClient.getOrCreateFolder(token, postFolderName, orgFolderId).id
                    postDao.updateDriveFolderId(post.postPrimaryId, jobFolderId)
                }
                val typeFolderName = DriveFilenameSequencer.buildDocumentTypeFolderNameOrNull(normalizedStage)
                // Pass G: Applicant Copy, Admit Card & Other live directly inside `<Org>/<Post>/`!
                targetParentId = if (typeFolderName != null) {
                    container.driveApiClient.getOrCreateFolder(token, typeFolderName, jobFolderId).id
                } else {
                    jobFolderId
                }
                finalFileName = doc.fileName
            }

            val uploaded = try {
                container.driveApiClient.uploadFile(
                    accessToken = token,
                    file = tempFile,
                    fileName = finalFileName,
                    mimeType = doc.mimeType,
                    parentFolderId = targetParentId,
                    existingFileId = existingDriveId
                )
            } catch (e: GoogleDriveException.HttpError) {
                // If an old stored driveFileId was deleted externally (404), recreate cleanly!
                if (e.code == 404 && !existingDriveId.isNullOrBlank()) {
                    container.driveApiClient.uploadFile(
                        accessToken = token,
                        file = tempFile,
                        fileName = finalFileName,
                        mimeType = doc.mimeType,
                        parentFolderId = targetParentId,
                        existingFileId = null
                    )
                } else throw e
            }

            // Drive verification gate: confirm non-empty ID & matching size metadata before deleting temp copy.
            val verified = verifyUploadedDriveFile(container, token, uploaded, tempFile.length())

            // Save metadata and clear localTempPath BEFORE releasing lock and deleting the staged file.
            docDao.upsert(
                doc.copy(
                    fileName = finalFileName,
                    driveFileId = verified.id,
                    webViewLink = verified.webViewLink ?: "https://drive.google.com/file/d/${verified.id}/view",
                    sizeBytes = verified.size?.toLongOrNull() ?: tempFile.length(),
                    uploadState = UploadState.UPLOADED,
                    localTempPath = null,
                    uploadedAt = System.currentTimeMillis()
                )
            )
            container.uploadFailureStore.clear(UploadFailureStore.jobKey(doc.id))
            container.pendingUploadCache.releaseInUse(activeTempPath)
            container.pendingUploadCache.deleteFile(activeTempPath)

            // Pass J Part 5: Whenever an Applicant Copy finishes uploading, ensure its matching
            // Circular is also present in Google Drive (reuse if active, upload local copy if missing,
            // never duplicate, never overwrite, never claim both uploaded if Circular fails).
            val circularSync = if (normalizedStage == DocumentStage.APPLICANT_COPY) {
                ensureMatchingCircularOnDrive(
                    container = container,
                    token = token,
                    orgFolderId = orgFolderId,
                    orgName = orgName,
                    post = post
                )
            } else {
                CircularSyncOutcome.NOT_APPLICABLE
            }
            Log.i("DriveUploadWorker", "stage=${normalizedStage.name} circularSync=${circularSync.name}")
            Result.success(workDataOf(KEY_CIRCULAR_SYNC_OUTCOME to circularSync.name))
        } catch (e: GoogleDriveException.AuthExpired) {
            container.driveAuthManager.clearTokenAndMarkReconnect()
            container.uploadFailureStore.record(
                UploadFailureStore.jobKey(doc.id),
                UploadErrorClassifier.classify(e)
            )
            docDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
            Result.failure()
        } catch (e: Exception) {
            container.uploadFailureStore.record(
                UploadFailureStore.jobKey(doc.id),
                UploadErrorClassifier.classify(e)
            )
            docDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        } finally {
            container.pendingUploadCache.releaseInUse(activeTempPath)
        }
    }

    private suspend fun uploadInboxDocument(container: com.getajob.tracker.di.AppContainer): Result {
        val inboxId = inputData.getLong(KEY_INBOX_ID, -1L)
        if (inboxId <= 0L) return Result.failure()

        val inboxDao = container.databaseProvider().inboxDocumentDao()
        val doc = inboxDao.getById(inboxId) ?: return Result.success()
        // Recheck current mobile-data permission & Data Saver at EXECUTION time!
        if (!canExecuteUploadNow(container)) {
            if (doc.uploadState != UploadState.UPLOADED) {
                inboxDao.upsert(doc.copy(uploadState = UploadState.QUEUED))
            }
            return Result.retry()
        }
        val tempFile = restageIfMissing(container, doc.localTempPath, doc.sourceUri)
        if (tempFile == null) {
            container.uploadFailureStore.record(
                UploadFailureStore.inboxKey(doc.id),
                UploadErrorClassifier.forMissingFile()
            )
            inboxDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = null))
            return Result.failure()
        }
        val activeTempPath = tempFile.absolutePath

        val token = when (val auth = container.driveAuthManager.requestAuthorization()) {
            is DriveAuthOutcome.Authorized -> auth.accessToken
            is DriveAuthOutcome.ResolutionRequired,
            is DriveAuthOutcome.AccountPickerRequired -> {
                val settings = container.settingsRepository.getSettings()
                val needsReconnect = auth is DriveAuthOutcome.ResolutionRequired || settings.driveNeedsReconnect
                container.settingsRepository.setDriveAuthState(connected = false, needsReconnect = needsReconnect)
                container.uploadFailureStore.record(
                    UploadFailureStore.inboxKey(doc.id),
                    UploadErrorClassifier.forDisconnected(needsReconnect = needsReconnect)
                )
                inboxDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
                return Result.failure()
            }
            is DriveAuthOutcome.Failed -> {
                val settings = container.settingsRepository.getSettings()
                val failureInfo = if (!settings.driveConnected || settings.driveNeedsReconnect) {
                    UploadErrorClassifier.forDisconnected(needsReconnect = settings.driveNeedsReconnect)
                } else {
                    UploadErrorClassifier.classify(java.io.IOException(auth.message))
                }
                container.uploadFailureStore.record(UploadFailureStore.inboxKey(doc.id), failureInfo)
                inboxDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
        }

        inboxDao.upsert(doc.copy(uploadState = UploadState.UPLOADING, localTempPath = activeTempPath))
        container.pendingUploadCache.markInUse(activeTempPath)

        return try {
            val rootFolderId = resolveRootFolderId(container, token)
            val inboxFolderId = resolveInboxFolderId(container, token, rootFolderId)
            val uploaded = container.driveApiClient.uploadFile(
                accessToken = token,
                file = tempFile,
                fileName = doc.fileName,
                mimeType = doc.mimeType,
                parentFolderId = inboxFolderId,
                existingFileId = doc.driveFileId
            )

            // Drive verification gate: confirm non-empty ID & matching size metadata before deleting temp copy.
            val verified = verifyUploadedDriveFile(container, token, uploaded, tempFile.length())

            inboxDao.upsert(
                doc.copy(
                    driveFileId = verified.id,
                    webViewLink = verified.webViewLink ?: "https://drive.google.com/file/d/${verified.id}/view",
                    sizeBytes = verified.size?.toLongOrNull() ?: tempFile.length(),
                    uploadState = UploadState.UPLOADED,
                    localTempPath = null,
                    uploadedAt = System.currentTimeMillis()
                )
            )
            container.uploadFailureStore.clear(UploadFailureStore.inboxKey(doc.id))
            container.pendingUploadCache.releaseInUse(activeTempPath)
            container.pendingUploadCache.deleteFile(activeTempPath)
            Result.success()
        } catch (e: GoogleDriveException.AuthExpired) {
            container.driveAuthManager.clearTokenAndMarkReconnect()
            container.uploadFailureStore.record(
                UploadFailureStore.inboxKey(doc.id),
                UploadErrorClassifier.classify(e)
            )
            inboxDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
            Result.failure()
        } catch (e: Exception) {
            container.uploadFailureStore.record(
                UploadFailureStore.inboxKey(doc.id),
                UploadErrorClassifier.classify(e)
            )
            inboxDao.upsert(doc.copy(uploadState = UploadState.FAILED, localTempPath = activeTempPath))
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        } finally {
            container.pendingUploadCache.releaseInUse(activeTempPath)
        }
    }

    private suspend fun uploadKitAsset(container: com.getajob.tracker.di.AppContainer): Result {
        val isPhoto = inputData.getBoolean(KEY_KIT_IS_PHOTO, true)
        val tempPath = inputData.getString(KEY_TEMP_PATH) ?: return Result.failure()
        val fileName = inputData.getString(KEY_FILE_NAME) ?: return Result.failure()
        val mimeType = inputData.getString(KEY_MIME_TYPE) ?: "image/jpeg"
        val existingFileId = inputData.getString(KEY_EXISTING_FILE_ID)
        val tempFile = File(tempPath)

        suspend fun setKitState(state: UploadState?, path: String?, fileId: String? = null, viewLink: String? = null) {
            container.formFillKitRepository.update { current ->
                if (isPhoto) {
                    current.copy(
                        photoDriveFileId = fileId ?: current.photoDriveFileId,
                        photoWebViewLink = viewLink ?: current.photoWebViewLink,
                        photoUploadState = state,
                        photoLocalTempPath = path
                    )
                } else {
                    current.copy(
                        signatureDriveFileId = fileId ?: current.signatureDriveFileId,
                        signatureWebViewLink = viewLink ?: current.signatureWebViewLink,
                        signatureUploadState = state,
                        signatureLocalTempPath = path
                    )
                }
            }
        }

        if (!tempFile.exists()) {
            setKitState(UploadState.FAILED, path = null)
            return Result.failure()
        }

        val token = when (val auth = container.driveAuthManager.requestAuthorization()) {
            is DriveAuthOutcome.Authorized -> auth.accessToken
            is DriveAuthOutcome.ResolutionRequired,
            is DriveAuthOutcome.AccountPickerRequired -> {
                container.settingsRepository.setDriveAuthState(connected = false, needsReconnect = true)
                setKitState(UploadState.FAILED, path = tempPath)
                return Result.failure()
            }
            is DriveAuthOutcome.Failed -> {
                setKitState(UploadState.FAILED, path = tempPath)
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
        }

        setKitState(UploadState.UPLOADING, path = tempPath)

        return try {
            val rootFolderId = resolveRootFolderId(container, token)
            val kitFolderId = resolveKitFolderId(container, token, rootFolderId)
            val uploaded = container.driveApiClient.uploadFile(
                accessToken = token,
                file = tempFile,
                fileName = fileName,
                mimeType = mimeType,
                parentFolderId = kitFolderId,
                existingFileId = existingFileId
            )

            val verified = verifyUploadedDriveFile(container, token, uploaded, tempFile.length())
            val viewLink = verified.webViewLink ?: "https://drive.google.com/file/d/${verified.id}/view"
            setKitState(UploadState.UPLOADED, path = null, fileId = verified.id, viewLink = viewLink)
            container.pendingUploadCache.deleteFile(tempPath)
            Result.success()
        } catch (_: GoogleDriveException.AuthExpired) {
            container.driveAuthManager.clearTokenAndMarkReconnect()
            setKitState(UploadState.FAILED, path = tempPath)
            Result.failure()
        } catch (_: Exception) {
            setKitState(UploadState.FAILED, path = tempPath)
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    /**
     * Verifies a Drive upload response before deleting the local staging copy:
     * 1. Requires a non-empty Drive file ID.
     * 2. If `size` is absent in the upload response, queries `getFileMetadata` to confirm existence & size.
     * 3. Rejects truncated/mismatched byte counts so local data is NEVER destroyed after a partial upload.
     */
    private suspend fun verifyUploadedDriveFile(
        container: com.getajob.tracker.di.AppContainer,
        token: String,
        uploaded: com.getajob.tracker.data.remote.DriveFileDto,
        expectedSizeBytes: Long
    ): com.getajob.tracker.data.remote.DriveFileDto {
        if (uploaded.id.isBlank()) {
            throw java.io.IOException("Google Drive returned empty file ID")
        }
        val verified = if (uploaded.size == null) {
            container.driveApiClient.getFileMetadata(token, uploaded.id)
        } else {
            uploaded
        }
        if (verified.trashed == true) {
            throw java.io.IOException("Uploaded Drive file is unexpectedly trashed")
        }
        val remoteSize = verified.size?.toLongOrNull()
        if (expectedSizeBytes > 0L && remoteSize != null && remoteSize != expectedSizeBytes) {
            throw java.io.IOException(
                "Drive size verification mismatch (local=$expectedSizeBytes, remote=$remoteSize)"
            )
        }
        return verified
    }

    private suspend fun resolveRootFolderId(
        container: com.getajob.tracker.di.AppContainer,
        token: String
    ): String {
        val settings = container.settingsRepository.getSettings()
        val folder = container.driveApiClient.resolveValidatedRootFolder(
            accessToken = token,
            cachedRootFolderId = settings.driveRootFolderId
        )
        if (folder.id != settings.driveRootFolderId) {
            container.settingsRepository.setDriveFolderIds(
                rootFolderId = folder.id,
                kitFolderId = null,
                inboxFolderId = null
            )
        }
        return folder.id
    }

    private suspend fun resolveKitFolderId(
        container: com.getajob.tracker.di.AppContainer,
        token: String,
        rootFolderId: String
    ): String {
        val settings = container.settingsRepository.getSettings()
        val cached = settings.driveKitFolderId
        if (!cached.isNullOrBlank() &&
            container.driveApiClient.verifyBelongsToRoot(token, cached, rootFolderId)
        ) {
            val meta = runCatching { container.driveApiClient.getFileMetadata(token, cached) }.getOrNull()
            if (meta?.name == DriveFilenameSequencer.LEGACY_KIT_FOLDER_NAME_UNDERSCORE) {
                val migrated = container.driveApiClient.resolveOrMigrateAppFolder(
                    accessToken = token,
                    parentId = rootFolderId,
                    targetName = DriveFilenameSequencer.KIT_FOLDER_NAME,
                    legacyNames = listOf(DriveFilenameSequencer.LEGACY_KIT_FOLDER_NAME_UNDERSCORE),
                    createIfMissing = false
                )
                return migrated.folder?.id ?: cached
            }
            return cached
        }
        // Rename single legacy `_My_Profile` -> `My_Profile` in place; preserve `_Form_Fill_Kit` if present.
        val migrated = container.driveApiClient.resolveOrMigrateAppFolder(
            accessToken = token,
            parentId = rootFolderId,
            targetName = DriveFilenameSequencer.KIT_FOLDER_NAME,
            legacyNames = listOf(DriveFilenameSequencer.LEGACY_KIT_FOLDER_NAME_UNDERSCORE),
            createIfMissing = false
        )
        val folder = migrated.folder ?: run {
            val existingLegacy = container.driveApiClient.findFolder(
                accessToken = token,
                name = DriveFilenameSequencer.LEGACY_KIT_FOLDER_NAME,
                parentId = rootFolderId
            )
            existingLegacy ?: container.driveApiClient.getOrCreateFolder(
                accessToken = token,
                name = DriveFilenameSequencer.KIT_FOLDER_NAME,
                parentId = rootFolderId
            )
        }
        container.settingsRepository.setDriveFolderIds(
            rootFolderId = rootFolderId,
            kitFolderId = folder.id,
            inboxFolderId = settings.driveInboxFolderId
        )
        return folder.id
    }

    private suspend fun resolveInboxFolderId(
        container: com.getajob.tracker.di.AppContainer,
        token: String,
        rootFolderId: String
    ): String {
        val settings = container.settingsRepository.getSettings()
        val cached = settings.driveInboxFolderId
        if (!cached.isNullOrBlank() &&
            container.driveApiClient.verifyBelongsToRoot(token, cached, rootFolderId)
        ) {
            return cached
        }
        val folder = container.driveApiClient.getOrCreateFolder(
            accessToken = token,
            name = DriveFilenameSequencer.INBOX_FOLDER_NAME,
            parentId = rootFolderId
        )
        container.settingsRepository.setDriveFolderIds(
            rootFolderId = rootFolderId,
            kitFolderId = settings.driveKitFolderId,
            inboxFolderId = folder.id
        )
        return folder.id
    }

    /**
     * Ensures the matching official Circular PDF is linked/uploaded to Google Drive for a post
     * (used when a user saves SMS payment credentials without downloading Applicant Copy, or
     * when Smart Document Import confirms an Applicant Copy whose Circular isn't cached locally).
     */
    private suspend fun syncCircularOnly(container: com.getajob.tracker.di.AppContainer): Result {
        val postPrimaryId = inputData.getString(KEY_POST_ID)?.takeIf { it.isNotBlank() }
            ?: return Result.failure()

        val db = container.databaseProvider()
        val post = db.jobPostDao().getById(postPrimaryId) ?: return Result.success()
        val pendingDel = db.pendingDeletionDao().getByPostId(postPrimaryId)
        if (pendingDel != null && pendingDel.status != com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_COMPLETED) {
            return Result.success()
        }

        val token = when (val auth = container.driveAuthManager.requestAuthorization()) {
            is DriveAuthOutcome.Authorized -> auth.accessToken
            is DriveAuthOutcome.ResolutionRequired,
            is DriveAuthOutcome.AccountPickerRequired -> {
                container.settingsRepository.setDriveAuthState(connected = false, needsReconnect = true)
                return Result.failure()
            }
            is DriveAuthOutcome.Failed -> {
                return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
            }
        }

        return try {
            val rootFolderId = resolveRootFolderId(container, token)
            val orgName = DriveFilenameSequencer.buildOrganizationFolderName(post.shortName ?: post.orgName)
            val orgFolderId = container.driveApiClient.getOrCreateFolder(token, orgName, rootFolderId).id
            val outcome = ensureMatchingCircularOnDrive(
                container = container,
                token = token,
                orgFolderId = orgFolderId,
                orgName = orgName,
                post = post
            )
            Log.i("DriveUploadWorker", "mode=circular_sync outcome=${outcome.name}")
            if (outcome == CircularSyncOutcome.CIRCULAR_UPLOAD_FAILED && runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                Result.success(workDataOf(KEY_CIRCULAR_SYNC_OUTCOME to outcome.name))
            }
        } catch (_: GoogleDriveException.AuthExpired) {
            container.driveAuthManager.clearTokenAndMarkReconnect()
            Result.failure()
        } catch (_: Exception) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.failure()
        }
    }

    private suspend fun ensureMatchingCircularOnDrive(
        container: com.getajob.tracker.di.AppContainer,
        token: String,
        orgFolderId: String,
        orgName: String,
        post: JobPostEntity
    ): CircularSyncOutcome = circularSyncMutex.withLock {
        ensureMatchingCircularOnDriveLocked(container, token, orgFolderId, orgName, post)
    }

    private suspend fun ensureMatchingCircularOnDriveLocked(
        container: com.getajob.tracker.di.AppContainer,
        token: String,
        orgFolderId: String,
        orgName: String,
        post: JobPostEntity
    ): CircularSyncOutcome {
        val db = container.databaseProvider()
        val docDao = db.driveDocumentDao()
        val postDao = db.jobPostDao()

        // Ensure official circularPdfUrl & circularId (advertisement_no) are populated BEFORE matching/downloading
        // so sibling-post reuse works accurately and freshly re-scanned jobs can stream the PDF straight to Drive!
        val activePost = if (post.circularPdfUrl.isNullOrBlank() || post.circularId.isNullOrBlank()) {
            runCatching { container.jobRepository.fetchAndPersistPublicDetails(post.postPrimaryId, forceRefresh = false) }
            postDao.getById(post.postPrimaryId) ?: post
        } else {
            post
        }

        val allPostsById = postDao.getAllSnapshot().associateBy { it.postPrimaryId }
        val candidates = docDao.getAllUploadedCirculars().mapNotNull { doc ->
            val owner = allPostsById[doc.postPrimaryId] ?: return@mapNotNull null
            val fid = doc.driveFileId ?: return@mapNotNull null
            ExistingCircularCandidate(
                postPrimaryId = doc.postPrimaryId,
                orgFolderName = DriveFilenameSequencer.buildOrganizationFolderName(owner.shortName ?: owner.orgName),
                circularId = owner.circularId,
                circularPdfUrl = owner.circularPdfUrl,
                driveFileId = fid,
                fileName = doc.fileName
            )
        }

        val ownCircular = docDao.getByPostAndStage(activePost.postPrimaryId, DocumentStage.CIRCULAR)
        when (
            val match = CircularSyncPolicy.findMatchingUploadedCircular(
                targetPostPrimaryId = activePost.postPrimaryId,
                targetOrgFolderName = orgName,
                targetCircularId = activePost.circularId,
                targetCircularPdfUrl = activePost.circularPdfUrl,
                candidates = candidates
            )
        ) {
            is CircularMatchDecision.Ambiguous -> return CircularSyncOutcome.CIRCULAR_AMBIGUOUS
            is CircularMatchDecision.Reuse -> {
                val active = runCatching {
                    container.driveApiClient.verifyFileActive(token, match.candidate.driveFileId)
                }.getOrDefault(true)
                if (active) {
                    if (ownCircular == null) {
                        val refDoc = docDao.getAllUploadedCirculars().firstOrNull { it.driveFileId == match.candidate.driveFileId }
                        if (refDoc != null) {
                            docDao.upsert(
                                DriveDocumentEntity(
                                    postPrimaryId = activePost.postPrimaryId,
                                    stage = DocumentStage.CIRCULAR,
                                    sequenceNumber = DocumentStage.CIRCULAR.sequencePrefix,
                                    fileName = refDoc.fileName,
                                    mimeType = refDoc.mimeType,
                                    sizeBytes = refDoc.sizeBytes,
                                    driveFileId = refDoc.driveFileId,
                                    webViewLink = refDoc.webViewLink,
                                    uploadState = UploadState.UPLOADED,
                                    localTempPath = null,
                                    uploadedAt = refDoc.uploadedAt
                                )
                            )
                        }
                    }
                    return CircularSyncOutcome.CIRCULAR_REUSED_EXISTING
                }
            }
            CircularMatchDecision.NoneFound -> Unit
        }

        // Locate local Circular PDF first (staged file or SharedCircularStore),
        // then fall back to streaming the official Alljobs circular PDF into cacheDir/pending_uploads/
        // so freshly scanned or previously deleted recruitments ALWAYS auto-archive to Drive!
        val ownTemp = ownCircular?.localTempPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        val sharedCopy = container.sharedCircularStore.getFileForPost(activePost.postPrimaryId)
        val sourceFile: File
        val deleteAfterUpload: Boolean
        when {
            ownTemp != null -> {
                sourceFile = ownTemp
                deleteAfterUpload = true
            }
            sharedCopy != null -> {
                val staged = runCatching {
                    val temp = container.pendingUploadCache.newTempFile()
                    sharedCopy.copyTo(temp, overwrite = true)
                    temp
                }.getOrNull() ?: return CircularSyncOutcome.CIRCULAR_UNAVAILABLE_LOCALLY
                sourceFile = staged
                deleteAfterUpload = true
            }
            !activePost.circularPdfUrl.isNullOrBlank() -> {
                val staged = runCatching {
                    container.pendingUploadCache.stageFromUrl(
                        httpClient = container.alljobsHttpClient,
                        url = activePost.circularPdfUrl
                    ).file
                }.getOrNull() ?: return CircularSyncOutcome.CIRCULAR_UPLOAD_FAILED
                sourceFile = staged
                deleteAfterUpload = true
            }
            else -> return CircularSyncOutcome.CIRCULAR_UNAVAILABLE_LOCALLY
        }

        container.pendingUploadCache.markInUse(sourceFile.absolutePath)
        return try {
            val existingInOrg = runCatching {
                container.driveApiClient.listCircularFilesInFolder(token, orgFolderId).map { it.name }
            }.getOrDefault(emptyList())
            val ext = DriveFilenameSequencer.resolveExtension(ownCircular?.fileName ?: "circular.pdf", "application/pdf")
            val finalCircularName = DriveFilenameSequencer.buildOrganizationCircularFileName(
                extension = ext,
                circularIdOrMemo = activePost.circularId ?: activePost.postPrimaryId,
                existingCircularNamesInOrg = existingInOrg
            )
            val uploaded = container.driveApiClient.uploadFile(
                accessToken = token,
                file = sourceFile,
                fileName = finalCircularName,
                mimeType = "application/pdf",
                parentFolderId = orgFolderId,
                existingFileId = null
            )
            val verified = verifyUploadedDriveFile(container, token, uploaded, sourceFile.length())
            docDao.upsert(
                DriveDocumentEntity(
                    id = ownCircular?.id ?: 0L,
                    postPrimaryId = activePost.postPrimaryId,
                    stage = DocumentStage.CIRCULAR,
                    sequenceNumber = DocumentStage.CIRCULAR.sequencePrefix,
                    fileName = finalCircularName,
                    mimeType = "application/pdf",
                    sizeBytes = verified.size?.toLongOrNull() ?: sourceFile.length(),
                    driveFileId = verified.id,
                    webViewLink = verified.webViewLink ?: "https://drive.google.com/file/d/${verified.id}/view",
                    uploadState = UploadState.UPLOADED,
                    localTempPath = null,
                    uploadedAt = System.currentTimeMillis()
                )
            )
            container.pendingUploadCache.releaseInUse(sourceFile.absolutePath)
            if (deleteAfterUpload) {
                container.pendingUploadCache.deleteFile(sourceFile.absolutePath)
            }
            CircularSyncOutcome.CIRCULAR_UPLOADED
        } catch (_: Exception) {
            container.pendingUploadCache.releaseInUse(sourceFile.absolutePath)
            if (ownTemp == null) {
                container.pendingUploadCache.deleteFile(sourceFile.absolutePath)
            }
            CircularSyncOutcome.CIRCULAR_UPLOAD_FAILED
        } finally {
            container.pendingUploadCache.releaseInUse(sourceFile.absolutePath)
        }
    }

    companion object {
        const val KEY_CIRCULAR_SYNC_OUTCOME = "circular_sync_outcome"
        const val KEY_MODE = "mode"
        const val MODE_JOB_DOC = "job_doc"
        const val MODE_INBOX_DOC = "inbox_doc"
        const val MODE_KIT_ASSET = "kit_asset"
        const val MODE_CIRCULAR_SYNC = "circular_sync"
        const val KEY_DOC_ID = "doc_id"
        const val KEY_POST_ID = "post_id"
        const val KEY_INBOX_ID = "inbox_id"
        const val KEY_KIT_IS_PHOTO = "kit_is_photo"
        const val KEY_TEMP_PATH = "temp_path"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_MIME_TYPE = "mime_type"
        const val KEY_EXISTING_FILE_ID = "existing_file_id"
        private const val MAX_RETRIES = 3
        private val circularSyncMutex = Mutex()

        fun enqueueJobDocument(context: Context, docId: Long, allowMobileData: Boolean = false) {
            val networkType = if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_MODE to MODE_JOB_DOC, KEY_DOC_ID to docId))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "drive_upload_doc_$docId",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun cancelJobDocument(context: Context, docId: Long) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork("drive_upload_doc_$docId")
        }

        fun enqueueCircularSync(context: Context, postPrimaryId: String, allowMobileData: Boolean = false) {
            val networkType = if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_MODE to MODE_CIRCULAR_SYNC, KEY_POST_ID to postPrimaryId))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "drive_sync_circular_$postPrimaryId",
                ExistingWorkPolicy.KEEP,
                request
            )
        }

        fun cancelCircularSync(context: Context, postPrimaryId: String) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork("drive_sync_circular_$postPrimaryId")
        }

        fun enqueueInboxDocument(context: Context, inboxId: Long, allowMobileData: Boolean = false) {
            val networkType = if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_MODE to MODE_INBOX_DOC, KEY_INBOX_ID to inboxId))
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "drive_upload_inbox_$inboxId",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun enqueueKitAsset(
            context: Context,
            isPhoto: Boolean,
            tempPath: String,
            fileName: String,
            mimeType: String,
            existingFileId: String?,
            allowMobileData: Boolean = false
        ) {
            val networkType = if (allowMobileData) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(
                    workDataOf(
                        KEY_MODE to MODE_KIT_ASSET,
                        KEY_KIT_IS_PHOTO to isPhoto,
                        KEY_TEMP_PATH to tempPath,
                        KEY_FILE_NAME to fileName,
                        KEY_MIME_TYPE to mimeType,
                        KEY_EXISTING_FILE_ID to existingFileId
                    )
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                if (isPhoto) "drive_upload_kit_photo" else "drive_upload_kit_signature",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
