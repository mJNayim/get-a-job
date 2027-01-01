package com.getajob.tracker.data.remote

import com.getajob.tracker.BuildConfig
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.AppSettingsBackupPayload
import com.getajob.tracker.domain.BackupCredentialRecord
import com.getajob.tracker.domain.BackupDocumentMetadata
import com.getajob.tracker.domain.BackupInboxDocumentRecord
import com.getajob.tracker.domain.BackupJobPostRecord
import com.getajob.tracker.domain.BackupPendingDeletionRecord
import com.getajob.tracker.domain.CompleteBackupCodec
import com.getajob.tracker.domain.CompleteBackupDecodeResult
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.domain.DriveValidationSummary
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

sealed class DriveFullBackupUploadOutcome {
    data class Uploaded(
        val fileId: String,
        val sizeBytes: Long,
        val contentSha256: String,
        val backupFolderId: String? = null,
        val cleanupWarning: String? = null
    ) : DriveFullBackupUploadOutcome()
    data class SkippedUnchanged(val contentSha256: String) : DriveFullBackupUploadOutcome()
}

data class PrivateV4DriveDownloadResult(
    val info: com.getajob.tracker.domain.PrivateV4BackupInfo,
    val payload: CompleteBackupPayload
)

/**
 * Single authoritative builder & atomic Google Drive uploader for complete user-owned backups
 * (`GAJP4` private Drive backup and `GAJF5` unencrypted portable backup file export).
 *
 * Strictly excludes public `DISCOVERED` job listings from the website feed unless linked to
 * user status, credentials, documents, notes, exam details, or a Drive folder.
 */
object CompleteBackupService {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val privateV4UploadMutex = Mutex()

    /** Pure, testable builder scoped strictly to user-owned app state (excludes public DISCOVERED rows). */
    fun buildUserOwnedPayload(
        allJobs: List<com.getajob.tracker.data.local.JobPostEntity>,
        allCredentials: List<com.getajob.tracker.data.local.JobCredentialEntity>,
        allDocuments: List<com.getajob.tracker.data.local.DriveDocumentEntity>,
        allInboxDocuments: List<com.getajob.tracker.data.local.InboxDocumentEntity>,
        allPendingDeletions: List<com.getajob.tracker.data.local.PendingDeletionEntity>,
        profile: FormFillKit,
        settingsPayload: com.getajob.tracker.domain.CompleteSettingsBackupPayload?,
        allRuleReports: Map<String, com.getajob.tracker.domain.CircularRuleDetectionReport>,
        appVersionName: String = BuildConfig.VERSION_NAME,
        appVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): CompleteBackupPayload {
        val credentialPostIds = allCredentials.map { it.postPrimaryId }.filter { it.isNotBlank() }.toSet()
        val documentPostIds = allDocuments.map { it.postPrimaryId }.filter { it.isNotBlank() }.toSet()

        val userOwnedJobs = allJobs
            .distinctBy { it.postPrimaryId }
            .filter { p ->
                CompleteBackupCodec.isUserOwnedJobRecord(
                    status = p.status,
                    hasCredential = p.postPrimaryId in credentialPostIds,
                    hasDocument = p.postPrimaryId in documentPostIds,
                    notes = p.notes,
                    examDateAt = p.examDateAt,
                    rollNumber = p.rollNumber,
                    examVenue = p.examVenue,
                    reportingTimeText = p.reportingTimeText,
                    examInstructions = p.examInstructions,
                    driveFolderId = p.driveFolderId
                )
            }
        val userOwnedIds = userOwnedJobs.map { it.postPrimaryId }.toSet()

        val jobs = userOwnedJobs.map { p ->
            BackupJobPostRecord(
                postPrimaryId = p.postPrimaryId,
                circularId = p.circularId,
                orgName = p.orgName,
                shortName = p.shortName,
                postTitle = p.postTitle,
                postTitleBn = p.postTitleBn,
                rawVacancyText = p.rawVacancyText,
                parsedVacancy = p.parsedVacancy,
                applicationUrl = p.applicationUrl,
                circularPdfUrl = p.circularPdfUrl,
                admitCardUrl = p.admitCardUrl,
                noticeUrl = p.noticeUrl,
                resultUrl = p.resultUrl,
                publishedAt = p.publishedAt,
                deadlineAt = p.deadlineAt,
                firstSeenAt = p.firstSeenAt,
                status = p.status.name,
                formSubmittedAt = p.formSubmittedAt,
                feeDeadlineAt = p.feeDeadlineAt,
                examDateAt = p.examDateAt,
                driveFolderId = p.driveFolderId,
                isDismissed = p.isDismissed,
                seenAt = p.seenAt,
                rollNumber = p.rollNumber,
                examVenue = p.examVenue,
                notes = p.notes,
                educationReqJson = p.educationReqJson,
                reportingTimeText = p.reportingTimeText,
                examInstructions = p.examInstructions,
                openingAt = p.openingAt,
                discoveredDateDhaka = p.discoveredDateDhaka
            )
        }
        val creds = allCredentials
            .distinctBy { it.postPrimaryId }
            .filter { it.postPrimaryId in userOwnedIds }
            .map { c ->
                BackupCredentialRecord(
                    postPrimaryId = c.postPrimaryId,
                    teletalkSubdomain = c.teletalkSubdomain,
                    userId = c.userId,
                    password = c.password,
                    paymentRef = c.paymentRef,
                    updatedAt = c.updatedAt
                )
            }
        val docs = allDocuments
            .filter { it.postPrimaryId in userOwnedIds }
            .map { d ->
                BackupDocumentMetadata(
                    postPrimaryId = d.postPrimaryId,
                    stage = d.stage.name,
                    sequenceNumber = d.sequenceNumber,
                    fileName = d.fileName,
                    mimeType = d.mimeType,
                    sizeBytes = d.sizeBytes,
                    driveFileId = d.driveFileId,
                    webViewLink = d.webViewLink,
                    uploadedAt = d.uploadedAt
                )
            }
        val inboxDocs = allInboxDocuments.map { d ->
            BackupInboxDocumentRecord(
                fileName = d.fileName,
                mimeType = d.mimeType,
                sizeBytes = d.sizeBytes,
                stage = d.stage.name,
                driveFileId = d.driveFileId,
                webViewLink = d.webViewLink,
                detectedOrg = d.detectedOrg,
                detectedPost = d.detectedPost,
                extractedSummary = d.extractedSummary,
                uploadedAt = d.uploadedAt,
                createdAt = d.createdAt,
                processingState = d.processingState,
                extractedJson = d.extractedJson,
                confidence = d.confidence
            )
        }
        val tombstones = allPendingDeletions.map { it.postPrimaryId }.filter { it.isNotBlank() }.distinct()
        val pendingDeletionRecords = allPendingDeletions
            .distinctBy { it.postPrimaryId }
            .map { pd ->
                BackupPendingDeletionRecord(
                    postPrimaryId = pd.postPrimaryId,
                    orgName = pd.orgName,
                    postTitle = pd.postTitle,
                    driveFolderId = pd.driveFolderId,
                    driveRootFolderId = pd.driveRootFolderId,
                    remainingDriveFileIdsJson = pd.remainingDriveFileIdsJson,
                    status = pd.status,
                    lastError = pd.lastError,
                    retryCount = pd.retryCount,
                    requestedAt = pd.requestedAt,
                    completedAt = pd.completedAt
                )
            }
        // Scrub device-local temporary paths AND normalize stale QUEUED/UPLOADING states.
        val scrubbedProfile = CompleteBackupCodec.normalizeProfileForTransfer(profile)
        val profileJson = json.encodeToString(FormFillKit.serializer(), scrubbedProfile)
        // Keep OCR one-post rule reports strictly for backed-up user-owned posts.
        val scopedRuleReports = allRuleReports.filterKeys { it in userOwnedIds }
        return CompleteBackupCodec.withComputedManifest(
            payload = CompleteBackupPayload(
                jobPosts = jobs,
                credentials = creds,
                documents = docs,
                inboxDocuments = inboxDocs,
                pendingDeletionTombstones = tombstones,
                pendingDeletions = pendingDeletionRecords,
                profileJson = profileJson,
                settings = settingsPayload,
                ruleReports = scopedRuleReports
            ),
            appVersionName = appVersionName,
            appVersionCode = appVersionCode,
            createdAtEpochMillis = createdAtEpochMillis
        )
    }

    suspend fun buildCompletePayload(
        jobRepository: JobRepository,
        formFillKitRepository: FormFillKitRepository,
        settingsRepository: SettingsRepository,
        circularRuleCache: CircularRuleCache? = null,
        createdAtEpochMillis: Long = System.currentTimeMillis()
    ): CompleteBackupPayload = buildUserOwnedPayload(
        allJobs = jobRepository.getAllJobsSnapshot(),
        allCredentials = jobRepository.getAllCredentialsSnapshot(),
        allDocuments = jobRepository.getAllDocumentsSnapshot(),
        allInboxDocuments = jobRepository.getAllInboxDocumentsSnapshot(),
        allPendingDeletions = jobRepository.getAllPendingDeletionsSnapshot(),
        profile = formFillKitRepository.kitFlow.first(),
        settingsPayload = settingsRepository.captureCompleteSettingsSnapshot(),
        allRuleReports = circularRuleCache?.snapshotAll().orEmpty(),
        appVersionName = BuildConfig.VERSION_NAME,
        appVersionCode = BuildConfig.VERSION_CODE.toLong(),
        createdAtEpochMillis = createdAtEpochMillis
    )

    /**
     * Independent uploader for private Google Drive `GAJP4` backups inside the dedicated
     * top-level `Get a Job Backups` folder (`drive.file` scope ONLY — zero `drive.appdata`,
     * zero Recovery Key, zero hidden encryption key, zero app-layer encryption).
     *
     * Relies on Google's encryption in transit/at rest and account access controls.
     * Serialized via [privateV4UploadMutex] to avoid simultaneous uploads & first-run folder races.
     */
    suspend fun uploadPrivateV4BackupToDrive(
        accessToken: String,
        accountEmail: String,
        driveApiClient: GoogleDriveApiClient,
        pendingUploadCache: PendingUploadCache,
        cachedBackupFolderId: String?,
        documentRootFolderId: String?,
        payload: CompleteBackupPayload,
        lastUploadedContentSha256: String?,
        lastUploadedFormat: String?,
        skipIfUnchanged: Boolean,
        expectedBackupRootName: String = com.getajob.tracker.domain.DriveEnvironmentConfig.backupRootFolderName,
        forbiddenBackupRootNames: Set<String> = com.getajob.tracker.domain.DriveEnvironmentConfig.forbiddenBackupRootNames
    ): DriveFullBackupUploadOutcome = privateV4UploadMutex.withLock {
        // 1-2. Validate payload before encoding or making any Drive write.
        com.getajob.tracker.data.repository.CompleteRestoreCoordinator.validatePayload(payload).getOrThrow()

        // 3-5. Deterministic content checksum & unchanged-payload optimization.
        val finalized = CompleteBackupCodec.withComputedManifest(
            payload = payload,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE.toLong()
        )
        val digest = finalized.manifest.contentSha256
        if (skipIfUnchanged &&
            lastUploadedFormat == "GAJP4" &&
            !lastUploadedContentSha256.isNullOrBlank() &&
            lastUploadedContentSha256 == digest
        ) {
            return@withLock DriveFullBackupUploadOutcome.SkippedUnchanged(digest)
        }

        val archiveBytes = withContext(Dispatchers.Default) {
            CompleteBackupCodec.encodePrivateV4(
                payload = finalized,
                accountEmail = accountEmail,
                appVersionName = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE.toLong(),
                roomSchemaVersion = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
                migrationVersion = CompleteBackupCodec.MIGRATION_VERSION,
                createdAtEpochMillis = finalized.manifest.createdAtEpochMillis
            )
        }

        val tmpLocal = pendingUploadCache.newTempFile()
        var uploadedTmpId: String? = null
        var rotatedPrevId: String? = null
        var livePromoted = false
        try {
            withContext(Dispatchers.IO) { tmpLocal.writeBytes(archiveBytes) }
            val backupFolder = driveApiClient.resolveValidatedBackupRootFolder(
                accessToken = accessToken,
                cachedBackupRootFolderId = cachedBackupFolderId,
                documentRootFolderId = documentRootFolderId,
                expectedBackupRootName = expectedBackupRootName,
                forbiddenBackupRootNames = forbiddenBackupRootNames
            )
            val backupFolderId = backupFolder.id

            // 6. Upload strictly to `.tmp` — never overwrites the live backup mid-upload.
            val uploadedTmp = driveApiClient.uploadFile(
                accessToken = accessToken,
                file = tmpLocal,
                fileName = CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_TMP_FILE,
                mimeType = "application/octet-stream",
                parentFolderId = backupFolderId,
                existingFileId = null
            )
            uploadedTmpId = uploadedTmp.id
            if (uploadedTmp.id.isBlank()) error("Google Drive returned an empty backup file ID.")

            // 7-8. Read-back metadata verification confirming ID, non-trashed state, name, and byte size.
            val tmpMeta = driveApiClient.getFileMetadata(accessToken, uploadedTmp.id)
            if (tmpMeta.trashed == true) error("Uploaded temporary backup is unexpectedly trashed.")
            if (tmpMeta.name.isNotBlank() && tmpMeta.name != CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_TMP_FILE) {
                error("Uploaded temporary backup name mismatch.")
            }
            val tmpRemoteSize = tmpMeta.size?.toLongOrNull()
            if (tmpRemoteSize != null && tmpRemoteSize != archiveBytes.size.toLong()) {
                error("Temporary backup size mismatch (local=${archiveBytes.size}, remote=$tmpRemoteSize).")
            }

            // 9. Rotate current live backup -> `.prev` (never delete before new live is verified!).
            val folderFiles = driveApiClient.listCircularFilesInFolder(accessToken, backupFolderId)
            val existingPrev = folderFiles.filter { it.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_PREV_FILE }
            val existingLive = folderFiles.filter { it.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE }
            existingLive.firstOrNull()?.let { live ->
                driveApiClient.renameFile(accessToken, live.id, CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_PREV_FILE)
                rotatedPrevId = live.id
            }

            // 10. Promote verified `.tmp` -> live `getajob_backup_v4.gajbak`.
            val promoted = try {
                driveApiClient.renameFile(
                    accessToken,
                    uploadedTmp.id,
                    CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE
                )
            } catch (e: Exception) {
                rotatedPrevId?.let { prevId ->
                    runCatching {
                        driveApiClient.renameFile(accessToken, prevId, CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE)
                    }
                }
                throw e
            }
            livePromoted = true

            // 11. Verify final live backup metadata before cleaning superseded `.prev` copies!
            val finalMeta = try {
                driveApiClient.getFileMetadata(accessToken, promoted.id)
            } catch (e: Exception) {
                rotatedPrevId?.let { prevId ->
                    runCatching {
                        driveApiClient.renameFile(accessToken, prevId, CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE)
                    }
                }
                livePromoted = false
                throw e
            }
            if (finalMeta.trashed == true ||
                (finalMeta.size?.toLongOrNull()?.let { it != archiveBytes.size.toLong() } == true)
            ) {
                rotatedPrevId?.let { prevId ->
                    runCatching {
                        driveApiClient.renameFile(accessToken, prevId, CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE)
                    }
                }
                livePromoted = false
                error("Final live backup verification failed.")
            }
            uploadedTmpId = null // Verified live; never remove as orphan.

            // 12. Delete superseded `.prev` copies ONLY after new live backup is verified.
            // Failure to delete old `.prev` is non-fatal and reported cleanly.
            var failedCleanup = 0
            existingPrev.forEach { oldPrev ->
                if (oldPrev.id != rotatedPrevId) {
                    runCatching { driveApiClient.deleteFile(accessToken, oldPrev.id) }
                        .onFailure { failedCleanup++ }
                }
            }
            val warning = if (failedCleanup > 0) {
                "Old backup cleanup skipped ($failedCleanup copy kept safely)."
            } else null

            DriveFullBackupUploadOutcome.Uploaded(
                fileId = promoted.id,
                sizeBytes = archiveBytes.size.toLong(),
                contentSha256 = digest,
                backupFolderId = backupFolderId,
                cleanupWarning = warning
            )
        } catch (e: Exception) {
            if (!livePromoted) {
                uploadedTmpId?.let { id -> runCatching { driveApiClient.deleteFile(accessToken, id) } }
            }
            throw e
        } finally {
            pendingUploadCache.deleteFile(tmpLocal.absolutePath)
        }
    }

    /**
     * Downloads and validates the newest readable `GAJP4` backup from `Get a Job Backups`:
     * checks `getajob_backup_v4.gajbak` first, automatically falling back to
     * `getajob_backup_v4.prev.gajbak` if the live file is missing, unreadable, or fails validation.
     */
    suspend fun downloadAndValidatePrivateV4FromDrive(
        accessToken: String,
        accountEmail: String,
        driveApiClient: GoogleDriveApiClient,
        pendingUploadCache: PendingUploadCache,
        backupFolderId: String
    ): PrivateV4DriveDownloadResult? {
        val files = driveApiClient.listCircularFilesInFolder(accessToken, backupFolderId)
        val liveCandidates = files.filter { it.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_FILE }
        val prevCandidates = files.filter { it.name == CompleteBackupCodec.DRIVE_PRIVATE_BACKUP_PREV_FILE }
        if (liveCandidates.isEmpty() && prevCandidates.isEmpty()) return null

        suspend fun tryDownloadAndDecode(file: DriveFileDto, isPrev: Boolean): Pair<PrivateV4DriveDownloadResult?, String?> {
            val tmp = pendingUploadCache.newTempFile()
            return try {
                driveApiClient.downloadFileTo(accessToken, file.id, tmp)
                val bytes = withContext(Dispatchers.IO) { tmp.readBytes() }
                when (val decoded = CompleteBackupCodec.decodePrivateV4(bytes, accountEmail)) {
                    is CompleteBackupDecodeResult.Success -> {
                        val summary = CompleteBackupCodec.summarizePayload(decoded.payload)
                        val info = CompleteBackupCodec.readPrivateV4Info(
                            archiveBytes = bytes,
                            sourceFileName = file.name,
                            usedPrevFallback = isPrev
                        ) ?: com.getajob.tracker.domain.PrivateV4BackupInfo(
                            createdAtEpochMillis = decoded.payload.manifest.createdAtEpochMillis,
                            appVersionName = decoded.payload.manifest.appVersionName,
                            appVersionCode = decoded.payload.manifest.appVersionCode,
                            roomSchemaVersion = CompleteBackupCodec.ROOM_SCHEMA_VERSION,
                            migrationVersion = CompleteBackupCodec.MIGRATION_VERSION,
                            jobsCount = summary.uniqueJobsCount,
                            credentialsCount = summary.credentialsCount,
                            documentsCount = summary.totalDocumentsCount,
                            pendingDeletionsCount = summary.pendingDeletionsCount,
                            sourceFileName = file.name,
                            usedPrevFallback = isPrev,
                            savedJobsCount = summary.savedJobsCount,
                            appliedJobsCount = summary.appliedJobsCount,
                            savedAndAppliedOverlapCount = summary.savedAndAppliedOverlapCount,
                            otherUserJobsCount = summary.otherUserJobsCount,
                            publicDiscoveredCount = summary.publicDiscoveredCount,
                            inboxDocumentsCount = summary.inboxDocumentsCount,
                            hasProfile = summary.hasProfile,
                            hasSettings = summary.hasSettings
                        )
                        PrivateV4DriveDownloadResult(info = info, payload = decoded.payload) to null
                    }
                    is CompleteBackupDecodeResult.Failure -> null to decoded.reason
                }
            } catch (e: GoogleDriveException.AuthExpired) {
                throw e
            } catch (e: Exception) {
                null to (e.message ?: "Unable to read backup file.")
            } finally {
                pendingUploadCache.deleteFile(tmp.absolutePath)
            }
        }

        var lastFailure: String? = null
        // Always prefer a valid live backup first.
        for (file in liveCandidates) {
            val (res, err) = tryDownloadAndDecode(file, isPrev = false)
            if (res != null) return res
            if (err != null) lastFailure = err
        }
        // If multiple `.prev` copies remain (e.g., after a non-fatal cleanup failure), pick the newest valid one!
        val validPrevs = mutableListOf<PrivateV4DriveDownloadResult>()
        for (file in prevCandidates) {
            val (res, err) = tryDownloadAndDecode(file, isPrev = true)
            if (res != null) validPrevs.add(res)
            else if (err != null) lastFailure = err
        }
        validPrevs.maxByOrNull { it.info.createdAtEpochMillis }?.let { return it }

        error(lastFailure ?: "Backup file could not be validated.")
    }

    /**
     * Encrypts and uploads a complete `GAJA3` backup safely to Google Drive `Backups/` using
     * the per-account 256-bit key stored in hidden `appDataFolder` — zero Recovery Key or passphrase!
     * Uses the same atomic `.tmp` -> read-back verify -> `.prev` rotate -> live promote swap.
     */
    suspend fun uploadVerifiedAccountBackupToDrive(
        accessToken: String,
        accountEmail: String,
        driveApiClient: GoogleDriveApiClient,
        pendingUploadCache: PendingUploadCache,
        rootFolderId: String,
        payload: CompleteBackupPayload,
        lastUploadedContentSha256: String?,
        skipIfUnchanged: Boolean
    ): DriveFullBackupUploadOutcome {
        val digest = payload.manifest.contentSha256.ifBlank { CompleteBackupCodec.computeContentSha256(payload) }
        if (skipIfUnchanged && !lastUploadedContentSha256.isNullOrBlank() && lastUploadedContentSha256 == digest) {
            return DriveFullBackupUploadOutcome.SkippedUnchanged(digest)
        }

        val accountKey = GoogleDriveKeyVault.getOrCreateKey(accessToken, accountEmail, driveApiClient)
        val encrypted = try {
            withContext(Dispatchers.Default) {
                CompleteBackupCodec.encryptWithAccountKey(
                    payload = payload,
                    accountEmail = accountEmail,
                    keyId = accountKey.keyId,
                    keyVersion = accountKey.keyVersion,
                    keyBytes = accountKey.keyBytes,
                    appVersionName = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE.toLong()
                )
            }
        } finally {
            accountKey.zeroize()
        }

        return uploadVerifiedEncryptedArchiveAtomic(
            accessToken = accessToken,
            driveApiClient = driveApiClient,
            pendingUploadCache = pendingUploadCache,
            rootFolderId = rootFolderId,
            encrypted = encrypted,
            contentSha256 = digest,
            liveFileName = CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_FILE,
            tmpFileName = CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_TMP_FILE,
            prevFileName = CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_PREV_FILE
        )
    }

    /**
     * Encrypts and uploads a complete `GAJB2` backup safely to Google Drive `Backups/`
     * (retained for passphrase-encrypted archive compatibility & unit tests).
     */
    suspend fun uploadVerifiedFullBackupToDrive(
        accessToken: String,
        driveApiClient: GoogleDriveApiClient,
        pendingUploadCache: PendingUploadCache,
        rootFolderId: String,
        payload: CompleteBackupPayload,
        recoverySecret: String,
        lastUploadedContentSha256: String?,
        skipIfUnchanged: Boolean
    ): DriveFullBackupUploadOutcome {
        val digest = payload.manifest.contentSha256.ifBlank { CompleteBackupCodec.computeContentSha256(payload) }
        if (skipIfUnchanged && !lastUploadedContentSha256.isNullOrBlank() && lastUploadedContentSha256 == digest) {
            return DriveFullBackupUploadOutcome.SkippedUnchanged(digest)
        }

        val secretChars = recoverySecret.toCharArray()
        val encrypted = try {
            withContext(Dispatchers.Default) {
                CompleteBackupCodec.encrypt(
                    payload = payload,
                    secret = secretChars,
                    appVersionName = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE.toLong()
                )
            }
        } finally {
            secretChars.fill('\u0000')
        }

        return uploadVerifiedEncryptedArchiveAtomic(
            accessToken = accessToken,
            driveApiClient = driveApiClient,
            pendingUploadCache = pendingUploadCache,
            rootFolderId = rootFolderId,
            encrypted = encrypted,
            contentSha256 = digest,
            liveFileName = CompleteBackupCodec.DRIVE_FULL_BACKUP_FILE,
            tmpFileName = CompleteBackupCodec.DRIVE_FULL_BACKUP_TMP_FILE,
            prevFileName = CompleteBackupCodec.DRIVE_FULL_BACKUP_PREV_FILE
        )
    }

    private suspend fun uploadVerifiedEncryptedArchiveAtomic(
        accessToken: String,
        driveApiClient: GoogleDriveApiClient,
        pendingUploadCache: PendingUploadCache,
        rootFolderId: String,
        encrypted: ByteArray,
        contentSha256: String,
        liveFileName: String,
        tmpFileName: String,
        prevFileName: String
    ): DriveFullBackupUploadOutcome {
        val tmpLocal = pendingUploadCache.newTempFile()
        var uploadedTmpId: String? = null
        try {
            withContext(Dispatchers.IO) { tmpLocal.writeBytes(encrypted) }
            val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                accessToken = accessToken,
                parentId = rootFolderId,
                targetName = AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                legacyNames = listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                createIfMissing = true
            ).folder?.id ?: error("Google Drive Backups folder unavailable.")

            // 1. Upload strictly to `.tmp` so an interrupted upload NEVER damages the last good backup.
            val uploadedTmp = driveApiClient.uploadFile(
                accessToken = accessToken,
                file = tmpLocal,
                fileName = tmpFileName,
                mimeType = "application/octet-stream",
                parentFolderId = backupFolderId,
                existingFileId = null
            )
            uploadedTmpId = uploadedTmp.id
            if (uploadedTmp.id.isBlank()) {
                error("Google Drive returned an empty backup file ID.")
            }

            // 2. Read-back metadata verification confirming existence, non-trashed state, and exact byte count.
            val meta = driveApiClient.getFileMetadata(accessToken, uploadedTmp.id)
            if (meta.trashed == true) error("Uploaded backup is unexpectedly trashed.")
            val remoteSize = meta.size?.toLongOrNull()
            if (remoteSize != null && remoteSize != encrypted.size.toLong()) {
                error("Drive backup size mismatch (local=${encrypted.size}, remote=$remoteSize).")
            }

            // 3. Rotate previous live backup -> `.prev` (keeping recoverable copy if rename/delete fails).
            val folderFiles = driveApiClient.listCircularFilesInFolder(accessToken, backupFolderId)
            val existingPrev = folderFiles.filter { it.name == prevFileName }
            val existingLive = folderFiles.filter { it.name == liveFileName }
            existingLive.firstOrNull()?.let { live ->
                driveApiClient.renameFile(accessToken, live.id, prevFileName)
            }

            // 4. Promote verified `.tmp` -> live backup file.
            val promoted = driveApiClient.renameFile(accessToken, uploadedTmp.id, liveFileName)
            uploadedTmpId = null // Promoted successfully; never clean up as orphan.

            // 5. Remove superseded `.prev` copies only AFTER the new live backup is verified and promoted.
            existingPrev.forEach { oldPrev ->
                runCatching { driveApiClient.deleteFile(accessToken, oldPrev.id) }
            }

            return DriveFullBackupUploadOutcome.Uploaded(
                fileId = promoted.id,
                sizeBytes = encrypted.size.toLong(),
                contentSha256 = contentSha256
            )
        } catch (e: Exception) {
            // Best-effort cleanup of failed `.tmp` upload without ever touching live or `.prev`.
            uploadedTmpId?.let { id -> runCatching { driveApiClient.deleteFile(accessToken, id) } }
            throw e
        } finally {
            pendingUploadCache.deleteFile(tmpLocal.absolutePath)
        }
    }

    /**
     * Checks every Drive document reference (job documents, inbox documents, and Form-Fill Kit
     * photo/signature assets) against Google Drive without ever deleting metadata for missing files.
     */
    suspend fun validateDriveReferences(
        accessToken: String,
        driveApiClient: GoogleDriveApiClient,
        jobRepository: JobRepository,
        formFillKitRepository: FormFillKitRepository? = null
    ): DriveValidationSummary {
        val refs = buildList {
            jobRepository.getAllDocumentsSnapshot().forEach { d ->
                d.driveFileId?.takeIf { it.isNotBlank() }?.let { add(it to d.fileName) }
            }
            jobRepository.getAllInboxDocumentsSnapshot().forEach { d ->
                d.driveFileId?.takeIf { it.isNotBlank() }?.let { add(it to d.fileName) }
            }
            formFillKitRepository?.let { repo ->
                val kit = runCatching { repo.getCurrentOrThrow() }.getOrNull()
                kit?.photoDriveFileId?.takeIf { it.isNotBlank() }?.let { add(it to "Profile Photo") }
                kit?.signatureDriveFileId?.takeIf { it.isNotBlank() }?.let { add(it to "Signature") }
            }
        }
        var accessible = 0
        var missing = 0
        var errors = 0
        val missingNames = mutableListOf<String>()
        for ((fid, label) in refs) {
            try {
                val meta = driveApiClient.getFileMetadata(accessToken, fid)
                if (meta.trashed == true) {
                    missing++
                    missingNames.add(label)
                } else {
                    accessible++
                }
            } catch (e: GoogleDriveException.HttpError) {
                if (e.code == 404) {
                    missing++
                    missingNames.add(label)
                } else if (e.code == 401) {
                    throw e
                } else {
                    errors++
                }
            } catch (_: Exception) {
                errors++
            }
        }
        return DriveValidationSummary(
            totalReferenced = refs.size,
            accessibleCount = accessible,
            missingCount = missing,
            errorCount = errors,
            missingFileNames = missingNames
        )
    }
}
