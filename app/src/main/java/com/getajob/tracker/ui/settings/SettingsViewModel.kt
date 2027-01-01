package com.getajob.tracker.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.getajob.tracker.data.local.CryptoManager
import com.getajob.tracker.data.prefs.FormFillKit
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.ScanSettings
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveAuthManager
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.AppSettingsBackupCodec
import com.getajob.tracker.domain.AppSettingsBackupPayload
import com.getajob.tracker.domain.BackupApplicationState
import com.getajob.tracker.domain.BackupCredentialRecord
import com.getajob.tracker.domain.BackupDecodeResult
import com.getajob.tracker.domain.BackupDocumentMetadata
import com.getajob.tracker.domain.DriveFilenameSequencer
import com.getajob.tracker.domain.EncryptedBackupCodec
import com.getajob.tracker.domain.GetAJobBackupPayload
import com.getajob.tracker.domain.SettingsBackupDecodeResult
import com.getajob.tracker.domain.UploadState
import com.getajob.tracker.ui.theme.ThemeMode
import com.getajob.tracker.worker.DriveBackupFrequency
import com.getajob.tracker.worker.DriveBackupScheduler
import com.getajob.tracker.worker.PendingUploadCache
import com.getajob.tracker.worker.ScanNotifier
import com.getajob.tracker.worker.ScanScheduler
import com.getajob.tracker.worker.StagingDiagnostics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class SettingsUiState(
    val settings: ScanSettings = ScanSettings(),
    val canScheduleExactAlarms: Boolean = false,
    val hasNotificationPermission: Boolean = false,
    val localCacheBytes: Long = 0L,
    val stagingDiagnostics: StagingDiagnostics = StagingDiagnostics(0, 0L, 0),
    val pendingUploadsCount: Int = 0,
    val failedUploadsCount: Int = 0,
    val pendingDeletionsCount: Int = 0,
    val isConnectingDrive: Boolean = false,
    val driveConnectionError: String? = null,
    val recoveryKeyConfigured: Boolean = false,
    val statusMessage: String? = null
)

class SettingsViewModel(
    private val settingsRepository: SettingsRepository,
    private val scanScheduler: ScanScheduler,
    private val scanNotifier: ScanNotifier,
    private val driveAuthManager: GoogleDriveAuthManager,
    private val pendingUploadCache: PendingUploadCache,
    private val jobRepository: JobRepository,
    private val formFillKitRepository: FormFillKitRepository,
    private val driveApiClient: GoogleDriveApiClient = GoogleDriveApiClient(),
    private val driveBackupScheduler: DriveBackupScheduler? = null,
    private val cryptoManager: CryptoManager? = null,
    private val onDriveReconnected: (() -> Unit)? = null,
    private val backupKeyRecoveryProvider: com.getajob.tracker.domain.BackupKeyRecoveryProvider =
        com.getajob.tracker.domain.UnconfiguredBackupKeyRecoveryProvider,
    private val backupRecoveryStore: com.getajob.tracker.data.prefs.BackupRecoveryStore? = null,
    private val circularRuleCache: com.getajob.tracker.data.doc.CircularRuleCache? = null
) : ViewModel() {

    private val exactPermission = MutableStateFlow(scanScheduler.canScheduleExactAlarms())
    private val notifPermission = MutableStateFlow(scanNotifier.hasNotificationPermission())
    private val stagingDiag = MutableStateFlow(pendingUploadCache.diagnostics())
    private val isConnectingDrive = MutableStateFlow(false)
    private val driveConnectionError = MutableStateFlow<String?>(null)
    private val statusMessage = MutableStateFlow<String?>(null)
    private val backupJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val recoveryConfiguredFlow = backupRecoveryStore?.isConfiguredFlow ?: MutableStateFlow(false)

    val uiState: StateFlow<SettingsUiState> = combine(
        combine(
            settingsRepository.settingsFlow,
            recoveryConfiguredFlow
        ) { s, recOk -> s to recOk },
        combine(exactPermission, notifPermission) { e, n -> e to n },
        stagingDiag,
        combine(
            jobRepository.observeAllDocuments(),
            jobRepository.observeActivePendingDeletions()
        ) { docs, pendingDel -> docs to pendingDel },
        combine(isConnectingDrive, driveConnectionError, statusMessage) { c, e, m -> Triple(c, e, m) }
    ) { (settings, recOk), (exactOk, notifOk), diag, (allDocs, pendingDel), (connecting, connErr, message) ->
        SettingsUiState(
            settings = settings,
            canScheduleExactAlarms = exactOk,
            hasNotificationPermission = notifOk,
            localCacheBytes = diag.stagingBytes,
            stagingDiagnostics = diag,
            pendingUploadsCount = allDocs.count { it.uploadState == UploadState.QUEUED || it.uploadState == UploadState.UPLOADING },
            failedUploadsCount = allDocs.count { it.uploadState == UploadState.FAILED },
            pendingDeletionsCount = pendingDel.size,
            isConnectingDrive = connecting,
            driveConnectionError = connErr,
            recoveryKeyConfigured = recOk,
            statusMessage = message
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(
            canScheduleExactAlarms = scanScheduler.canScheduleExactAlarms(),
            hasNotificationPermission = scanNotifier.hasNotificationPermission(),
            localCacheBytes = pendingUploadCache.totalSizeBytes(),
            stagingDiagnostics = pendingUploadCache.diagnostics()
        )
    )

    fun refreshPermissions() {
        val exactOk = scanScheduler.canScheduleExactAlarms()
        exactPermission.value = exactOk
        notifPermission.value = scanNotifier.hasNotificationPermission()
        stagingDiag.value = pendingUploadCache.diagnostics()
        viewModelScope.launch {
            scanScheduler.rescheduleFromSettings()
        }
    }

    fun refreshCacheSize() {
        stagingDiag.value = pendingUploadCache.diagnostics()
    }

    fun purgeLocalCache() {
        viewModelScope.launch {
            val activeDocs = runCatching { jobRepository.getActivePendingTempPaths() }.getOrDefault(emptySet())
            val activeKit = formFillKitRepository.getActiveTempPaths()
            val removed = pendingUploadCache.purgeInactive(activeDocs + activeKit)
            stagingDiag.value = pendingUploadCache.diagnostics()
            statusMessage.value = if (removed > 0) {
                "Purged $removed stale temp file(s)"
            } else {
                "Upload cache already clean"
            }
        }
    }

    fun backupVaultToDrive(passphrase: String) {
        if (passphrase.length < EncryptedBackupCodec.MIN_PASSPHRASE_LENGTH) {
            statusMessage.value = "Passphrase must be at least ${EncryptedBackupCodec.MIN_PASSPHRASE_LENGTH} characters."
            return
        }
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val payload = buildVaultBackupPayload()
                val pwChars = passphrase.toCharArray()
                val encrypted = try {
                    withContext(Dispatchers.Default) { EncryptedBackupCodec.encrypt(payload, pwChars) }
                } finally { pwChars.fill('\u0000') }
                val tmp = pendingUploadCache.newTempFile()
                try {
                    withContext(Dispatchers.IO) { tmp.writeBytes(encrypted) }
                    val rootId = ensureDriveRootFolder(auth.accessToken)
                    val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                        auth.accessToken, rootId,
                        AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                        listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                        createIfMissing = true
                    ).folder?.id ?: error("Google Drive Backups folder unavailable.")
                    val existing = driveApiClient.listCircularFilesInFolder(auth.accessToken, backupFolderId)
                        .firstOrNull { it.name == AppSettingsBackupPayload.VAULT_BACKUP_FILE_NAME }
                    driveApiClient.uploadFile(
                        accessToken = auth.accessToken,
                        file = tmp,
                        fileName = AppSettingsBackupPayload.VAULT_BACKUP_FILE_NAME,
                        mimeType = "application/octet-stream",
                        parentFolderId = backupFolderId,
                        existingFileId = existing?.id
                    )
                    settingsRepository.setLastDriveVaultBackupAt(System.currentTimeMillis())
                    statusMessage.value = "Encrypted backup uploaded to Google Drive (${payload.credentials.size} creds, ${payload.documents.size} docs)."
                } finally {
                    pendingUploadCache.deleteFile(tmp.absolutePath)
                }
            }.onFailure { err ->
                statusMessage.value = "Drive backup failed: ${err.message ?: "error"}"
            }
        }
    }

    fun restoreVaultFromDrive(passphrase: String) {
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val rootId = ensureDriveRootFolder(auth.accessToken)
                val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                    auth.accessToken, rootId,
                    AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                    listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                    createIfMissing = false
                ).folder?.id ?: error("No Google Drive backup folder found.")
                val file = driveApiClient.listCircularFilesInFolder(auth.accessToken, backupFolderId)
                    .firstOrNull { it.name == AppSettingsBackupPayload.VAULT_BACKUP_FILE_NAME }
                    ?: error("No vault backup found in Google Drive.")
                val tmp = pendingUploadCache.newTempFile()
                try {
                    driveApiClient.downloadFileTo(auth.accessToken, file.id, tmp)
                    val bytes = withContext(Dispatchers.IO) { tmp.readBytes() }
                    val pwChars = passphrase.toCharArray()
                    val decoded = try {
                        withContext(Dispatchers.Default) { EncryptedBackupCodec.decrypt(bytes, pwChars) }
                    } finally { pwChars.fill('\u0000') }
                    when (decoded) {
                        is BackupDecodeResult.Failure -> statusMessage.value = decoded.reason
                        is BackupDecodeResult.Success -> {
                            val (appsRestored, credsRestored) = jobRepository.restoreBackup(decoded.payload)
                            decoded.payload.profileJson?.let { raw ->
                                runCatching {
                                    val restoredKit = backupJson.decodeFromString(FormFillKit.serializer(), raw)
                                    formFillKitRepository.update { restoredKit }
                                }
                            }
                            statusMessage.value = "Restored from Drive: $credsRestored credential(s), $appsRestored application(s)."
                        }
                    }
                } finally {
                    pendingUploadCache.deleteFile(tmp.absolutePath)
                }
            }.onFailure { err ->
                statusMessage.value = "Drive restore failed: ${err.message ?: "error"}"
            }
        }
    }

    /** Separate non-sensitive App Settings Backup to Google Drive (Pass I Section 6.2). */
    fun backupSettingsToDrive() {
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val s = settingsRepository.getSettings()
                val payload = AppSettingsBackupPayload(
                    themeMode = s.themeMode.name,
                    scanEnabled = s.scanEnabled,
                    scanHour = s.scanHour,
                    scanMinute = s.scanMinute,
                    minVacancyThreshold = s.minVacancyThreshold,
                    includeKeywords = s.includeKeywords,
                    excludeKeywords = s.excludeKeywords,
                    hideExpiredInFeed = s.hideExpiredInFeed,
                    preloadWifiOnly = s.preloadWifiOnly,
                    markedOrgKeys = s.markedOrgKeys.sorted()
                )
                val bytes = AppSettingsBackupCodec.encode(payload)
                val tmp = pendingUploadCache.newTempFile()
                try {
                    withContext(Dispatchers.IO) { tmp.writeBytes(bytes) }
                    val rootId = ensureDriveRootFolder(auth.accessToken)
                    val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                        auth.accessToken, rootId,
                        AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                        listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                        createIfMissing = true
                    ).folder?.id ?: error("Google Drive Backups folder unavailable.")
                    val existing = driveApiClient.listCircularFilesInFolder(auth.accessToken, backupFolderId)
                        .firstOrNull { it.name == AppSettingsBackupPayload.BACKUP_FILE_NAME }
                    driveApiClient.uploadFile(
                        accessToken = auth.accessToken,
                        file = tmp,
                        fileName = AppSettingsBackupPayload.BACKUP_FILE_NAME,
                        mimeType = "application/json",
                        parentFolderId = backupFolderId,
                        existingFileId = existing?.id
                    )
                    settingsRepository.setLastDriveSettingsBackupAt(System.currentTimeMillis())
                    statusMessage.value = "App settings backed up to Google Drive (no credentials included)."
                } finally {
                    pendingUploadCache.deleteFile(tmp.absolutePath)
                }
            }.onFailure { err ->
                statusMessage.value = "Settings backup failed: ${err.message ?: "error"}"
            }
        }
    }

    fun restoreSettingsFromDrive() {
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val rootId = ensureDriveRootFolder(auth.accessToken)
                val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                    auth.accessToken, rootId,
                    AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                    listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                    createIfMissing = false
                ).folder?.id ?: error("No Google Drive backup folder found.")
                val file = driveApiClient.listCircularFilesInFolder(auth.accessToken, backupFolderId)
                    .firstOrNull { it.name == AppSettingsBackupPayload.BACKUP_FILE_NAME }
                    ?: error("No app settings backup found in Google Drive.")
                val tmp = pendingUploadCache.newTempFile()
                try {
                    driveApiClient.downloadFileTo(auth.accessToken, file.id, tmp)
                    val bytes = withContext(Dispatchers.IO) { tmp.readBytes() }
                    when (val decoded = AppSettingsBackupCodec.decode(bytes)) {
                        is SettingsBackupDecodeResult.Failure -> statusMessage.value = decoded.reason
                        is SettingsBackupDecodeResult.Success -> {
                            settingsRepository.restoreAppSettingsBackup(decoded.payload)
                            scanScheduler.rescheduleFromSettings()
                            statusMessage.value = "App settings restored cleanly (jobs, docs & credentials untouched)."
                        }
                    }
                } finally {
                    pendingUploadCache.deleteFile(tmp.absolutePath)
                }
            }.onFailure { err ->
                statusMessage.value = "Settings restore failed: ${err.message ?: "error"}"
            }
        }
    }

    private suspend fun ensureDriveRootFolder(token: String): String {
        val settings = settingsRepository.getSettings()
        val folder = driveApiClient.resolveValidatedRootFolder(
            accessToken = token,
            cachedRootFolderId = settings.driveRootFolderId
        )
        if (folder.id != settings.driveRootFolderId) {
            settingsRepository.setDriveFolderIds(folder.id, null, null)
        }
        // Idempotent in-place migration of legacy app-owned folders under `Get a Job` (never deletes/merges).
        runCatching {
            val backups = driveApiClient.resolveOrMigrateAppFolder(
                accessToken = token,
                parentId = folder.id,
                targetName = AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                legacyNames = listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                createIfMissing = false
            )
            val profile = driveApiClient.resolveOrMigrateAppFolder(
                accessToken = token,
                parentId = folder.id,
                targetName = DriveFilenameSequencer.KIT_FOLDER_NAME,
                legacyNames = listOf(DriveFilenameSequencer.LEGACY_KIT_FOLDER_NAME_UNDERSCORE),
                createIfMissing = false
            )
            android.util.Log.i(
                "DriveFolderMigrate",
                "rootId=${folder.id} backups=[status=${backups.status} id=${backups.folder?.id} prevId=${backups.previousId} name=${backups.folder?.name}] " +
                    "profile=[status=${profile.status} id=${profile.folder?.id} prevId=${profile.previousId} name=${profile.folder?.name}]"
            )
        }.onFailure { err ->
            android.util.Log.w("DriveFolderMigrate", "migration check skipped: ${err.javaClass.simpleName}")
        }
        return folder.id
    }

    private suspend fun buildVaultBackupPayload(): GetAJobBackupPayload {
        val creds = jobRepository.getAllCredentialsSnapshot().map {
            BackupCredentialRecord(
                postPrimaryId = it.postPrimaryId,
                teletalkSubdomain = it.teletalkSubdomain,
                userId = it.userId,
                password = it.password,
                paymentRef = it.paymentRef,
                updatedAt = it.updatedAt
            )
        }
        val apps = jobRepository.getAllJobsSnapshot()
            .filter { it.status != com.getajob.tracker.domain.ApplicationStatus.DISCOVERED || !it.notes.isNullOrBlank() || it.examDateAt != null }
            .map {
                BackupApplicationState(
                    postPrimaryId = it.postPrimaryId,
                    status = it.status.name,
                    examDateAt = it.examDateAt,
                    rollNumber = it.rollNumber,
                    examVenue = it.examVenue,
                    reportingTimeText = it.reportingTimeText,
                    examInstructions = it.examInstructions,
                    notes = it.notes,
                    driveFolderId = it.driveFolderId
                )
            }
        val docMeta = jobRepository.getAllDocumentsSnapshot().map {
            BackupDocumentMetadata(
                postPrimaryId = it.postPrimaryId,
                stage = it.stage.name,
                sequenceNumber = it.sequenceNumber,
                fileName = it.fileName,
                mimeType = it.mimeType,
                sizeBytes = it.sizeBytes,
                driveFileId = it.driveFileId,
                webViewLink = it.webViewLink,
                uploadedAt = it.uploadedAt
            )
        }
        val profile = formFillKitRepository.kitFlow.first()
        val profileJson = backupJson.encodeToString(FormFillKit.serializer(), profile)
        return GetAJobBackupPayload(
            credentials = creds,
            applicationStates = apps,
            documents = docMeta,
            profileJson = profileJson
        )
    }

    fun exportEncryptedBackup(context: Context, destUri: Uri, passphrase: String) {
        if (passphrase.length < EncryptedBackupCodec.MIN_PASSPHRASE_LENGTH) {
            statusMessage.value = "Passphrase must be at least ${EncryptedBackupCodec.MIN_PASSPHRASE_LENGTH} characters."
            return
        }
        viewModelScope.launch {
            runCatching {
                val creds = jobRepository.getAllCredentialsSnapshot().map {
                    BackupCredentialRecord(
                        postPrimaryId = it.postPrimaryId,
                        teletalkSubdomain = it.teletalkSubdomain,
                        userId = it.userId,
                        password = it.password,
                        paymentRef = it.paymentRef,
                        updatedAt = it.updatedAt
                    )
                }
                val apps = jobRepository.getAllJobsSnapshot()
                    .filter { it.status != com.getajob.tracker.domain.ApplicationStatus.DISCOVERED || !it.notes.isNullOrBlank() || it.examDateAt != null }
                    .map {
                        BackupApplicationState(
                            postPrimaryId = it.postPrimaryId,
                            status = it.status.name,
                            examDateAt = it.examDateAt,
                            rollNumber = it.rollNumber,
                            examVenue = it.examVenue,
                            reportingTimeText = it.reportingTimeText,
                            examInstructions = it.examInstructions,
                            notes = it.notes,
                            driveFolderId = it.driveFolderId
                        )
                    }
                val docMeta = jobRepository.getAllDocumentsSnapshot().map {
                    BackupDocumentMetadata(
                        postPrimaryId = it.postPrimaryId,
                        stage = it.stage.name,
                        sequenceNumber = it.sequenceNumber,
                        fileName = it.fileName,
                        mimeType = it.mimeType,
                        sizeBytes = it.sizeBytes,
                        driveFileId = it.driveFileId,
                        webViewLink = it.webViewLink,
                        uploadedAt = it.uploadedAt
                    )
                }
                val profile = formFillKitRepository.kitFlow.first()
                val profileJson = backupJson.encodeToString(FormFillKit.serializer(), profile)
                val payload = GetAJobBackupPayload(
                    credentials = creds,
                    applicationStates = apps,
                    documents = docMeta,
                    profileJson = profileJson
                )
                val pwChars = passphrase.toCharArray()
                val encrypted = try {
                    withContext(Dispatchers.Default) {
                        EncryptedBackupCodec.encrypt(payload, pwChars)
                    }
                } finally {
                    pwChars.fill('\u0000')
                }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        out.write(encrypted)
                    } ?: error("Cannot open destination file")
                }
                statusMessage.value = "Encrypted backup exported (${creds.size} credential(s), ${apps.size} application(s))."
            }.onFailure { err ->
                statusMessage.value = "Backup export failed: ${err.message ?: "error"}"
            }
        }
    }

    fun restoreEncryptedBackup(context: Context, sourceUri: Uri, passphrase: String) {
        viewModelScope.launch {
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                        ?: error("Cannot open backup file")
                }
                val pwChars = passphrase.toCharArray()
                val decoded = try {
                    withContext(Dispatchers.Default) {
                        EncryptedBackupCodec.decrypt(bytes, pwChars)
                    }
                } finally {
                    pwChars.fill('\u0000')
                }
                when (decoded) {
                    is BackupDecodeResult.Failure -> {
                        statusMessage.value = decoded.reason
                    }
                    is BackupDecodeResult.Success -> {
                        // Validate optional profile JSON BEFORE touching Room so a corrupt profile
                        // cannot leave the database half-restored.
                        val parsedKit = decoded.payload.profileJson?.let { raw ->
                            try {
                                backupJson.decodeFromString(FormFillKit.serializer(), raw)
                            } catch (_: Exception) {
                                statusMessage.value = "Backup profile data is corrupted. Nothing was changed."
                                return@launch
                            }
                        }
                        val (appsRestored, credsRestored) = jobRepository.restoreBackup(decoded.payload)
                        if (parsedKit != null) {
                            formFillKitRepository.update { parsedKit }
                        }
                        statusMessage.value = "Restored $credsRestored credential(s), $appsRestored application(s), and profile."
                    }
                }
            }.onFailure { err ->
                statusMessage.value = "Restore failed: ${err.message ?: "error"}"
            }
        }
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setAutoBackupEnabled(enabled)
            driveBackupScheduler?.rescheduleFromSettings()
            statusMessage.value = if (enabled) "Automatic backup enabled" else "Automatic backup paused"
        }
    }

    fun setAllowUploadsOverMobileData(allowed: Boolean) {
        viewModelScope.launch {
            settingsRepository.setAllowUploadsOverMobileData(allowed)
            statusMessage.value = if (allowed) {
                "Document uploads over mobile data enabled."
            } else {
                "Document uploads restricted to unmetered Wi-Fi."
            }
        }
    }

    fun setAllowBackupsOverMobileData(allowed: Boolean) {
        viewModelScope.launch {
            settingsRepository.setAllowBackupsOverMobileData(allowed)
            driveBackupScheduler?.rescheduleFromSettings()
            statusMessage.value = if (allowed) {
                "Backups over mobile data enabled. May use carrier data."
            } else {
                "Backups restricted to unmetered Wi-Fi."
            }
        }
    }

    fun estimateVaultBackupBytes(): Long {
        val docsBytes = uiState.value.settings.let { 48L * 1024L }
        return docsBytes
    }

    fun setAutoBackupFrequency(frequency: DriveBackupFrequency) {
        viewModelScope.launch {
            settingsRepository.setAutoBackupFrequency(frequency)
            driveBackupScheduler?.rescheduleFromSettings()
            statusMessage.value = "Backup frequency: ${frequency.label}"
        }
    }

    /**
     * Manual Google Drive Complete Backup (`GAJP4` — private folder `Get a Job Backups`,
     * `drive.file` scope ONLY, zero Recovery Key, zero hidden encryption key, NOT app-layer encrypted).
     * Relies on Google's account access controls and encryption in transit/at rest.
     */
    fun backupStandardToDrive(
        bypassMeteredCheck: Boolean = false,
        onResolution: ((android.app.PendingIntent) -> Unit)? = null
    ) {
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization(includeAppDataScope = false)
                when (auth) {
                    is DriveAuthOutcome.ResolutionRequired -> {
                        if (onResolution != null) onResolution(auth.pendingIntent)
                        else statusMessage.value = "Reconnect Google Drive to back up."
                        return@launch
                    }
                    is DriveAuthOutcome.AccountPickerRequired -> {
                        statusMessage.value = "Connect Google Drive first."
                        return@launch
                    }
                    is DriveAuthOutcome.Failed -> error(auth.message)
                    is DriveAuthOutcome.Authorized -> Unit
                }
                val authorized = auth as DriveAuthOutcome.Authorized
            // Idempotent in-place migration check for `Backups` and `My_Profile` under `Get a Job`.
            runCatching { ensureDriveRootFolder(authorized.accessToken) }
                val accountEmail = authorized.accountEmail?.takeIf { it.isNotBlank() }
                    ?: settingsRepository.getSettings().driveAccountEmail?.takeIf { it.isNotBlank() }
                    ?: error("Google account email unavailable.")
                val payload = com.getajob.tracker.data.remote.CompleteBackupService.buildCompletePayload(
                    jobRepository = jobRepository,
                    formFillKitRepository = formFillKitRepository,
                    settingsRepository = settingsRepository,
                    circularRuleCache = circularRuleCache
                )
                val s = settingsRepository.getSettings()
                val outcome = com.getajob.tracker.data.remote.CompleteBackupService.uploadPrivateV4BackupToDrive(
                    accessToken = authorized.accessToken,
                    accountEmail = accountEmail,
                    driveApiClient = driveApiClient,
                    pendingUploadCache = pendingUploadCache,
                    cachedBackupFolderId = s.driveBackupsRootFolderId,
                    documentRootFolderId = s.driveRootFolderId,
                    payload = payload,
                    lastUploadedContentSha256 = s.lastFullBackupContentSha256,
                    lastUploadedFormat = s.lastFullBackupFormat,
                    skipIfUnchanged = false
                )
                val now = System.currentTimeMillis()
                when (outcome) {
                    is com.getajob.tracker.data.remote.DriveFullBackupUploadOutcome.Uploaded -> {
                        outcome.backupFolderId?.let { settingsRepository.setDriveBackupsRootFolderId(it) }
                        settingsRepository.setLastDriveVaultBackupAt(now)
                        val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                        settingsRepository.setLastFullBackupMeta(
                            contentSha256 = outcome.contentSha256,
                            format = "GAJP4",
                            summary = com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                        )
                        settingsRepository.setLastBackupStatus(outcome.cleanupWarning ?: "Success")
                        val warnSuffix = outcome.cleanupWarning?.let { " ($it)" }.orEmpty()
                        statusMessage.value = summary.formatCompactUploadMessage("Backup uploaded") + warnSuffix
                    }
                    is com.getajob.tracker.data.remote.DriveFullBackupUploadOutcome.SkippedUnchanged -> {
                        if (s.lastBackupSummary == null) {
                            val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                            settingsRepository.setLastBackupSummary(
                                com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                            )
                        }
                        settingsRepository.setLastBackupStatus("Up to date (no changes)")
                        statusMessage.value = "Backup is already up to date."
                    }
                }
            }.onFailure { err ->
                settingsRepository.setLastBackupStatus("Failed: ${err.message ?: "error"}")
                statusMessage.value = "Backup failed: ${err.message ?: "error"}"
            }
        }
    }

    /**
     * Exports a complete, unencrypted, passwordless portable backup file (`GAJF5`, `.gajbackup`).
     * Requires NO Google account, NO OAuth/drive.appdata access, NO encryption key, and NO network.
     * Anyone with access to the exported file can read its contents.
     */
    fun exportPortablePlainBackupToFile(
        context: Context,
        destUri: Uri
    ) {
        viewModelScope.launch {
            runCatching {
                val payload = com.getajob.tracker.data.remote.CompleteBackupService.buildCompletePayload(
                    jobRepository = jobRepository,
                    formFillKitRepository = formFillKitRepository,
                    settingsRepository = settingsRepository,
                    circularRuleCache = circularRuleCache
                )
                com.getajob.tracker.data.repository.CompleteRestoreCoordinator.validatePayload(payload).getOrThrow()
                val archive = withContext(Dispatchers.Default) {
                    com.getajob.tracker.domain.CompleteBackupCodec.encodePortablePlainV5(
                        payload = payload,
                        appVersionName = com.getajob.tracker.BuildConfig.VERSION_NAME,
                        appVersionCode = com.getajob.tracker.BuildConfig.VERSION_CODE.toLong()
                    )
                }
                if (archive.isEmpty()) error("Generated backup file was empty.")
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        out.write(archive)
                        out.flush()
                    } ?: error("Cannot open destination file.")
                }
                val writtenSize = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(destUri)?.use { input ->
                            val buf = ByteArray(16 * 1024)
                            var total = 0L
                            while (true) {
                                val r = input.read(buf)
                                if (r < 0) break
                                total += r.toLong()
                            }
                            total
                        } ?: -1L
                    }.getOrDefault(-1L)
                }
                if (writtenSize == 0L || (writtenSize > 0L && writtenSize != archive.size.toLong())) {
                    error("Backup file could not be verified after writing.")
                }
                val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                statusMessage.value = summary.formatCompactUploadMessage("Unencrypted backup saved")
            }.onFailure { err ->
                statusMessage.value = "Backup export failed: ${err.message ?: "error"}"
            }
        }
    }

    suspend fun decryptAccountBackupFile(
        context: Context,
        sourceUri: Uri,
        onResolution: ((android.app.PendingIntent) -> Unit)? = null
    ): com.getajob.tracker.domain.CompleteBackupDecodeResult? {
        return try {
            val auth = driveAuthManager.requestAuthorization(includeAppDataScope = true)
            when (auth) {
                is DriveAuthOutcome.ResolutionRequired -> {
                    if (onResolution != null) onResolution(auth.pendingIntent)
                    else statusMessage.value = "Reconnect Google Drive to restore this older account-encrypted backup."
                    return null
                }
                is DriveAuthOutcome.AccountPickerRequired -> {
                    return com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure(
                        "This is an older account-encrypted backup (GAJA3). Connect the Google account used to create it, or export a new unencrypted Backup File."
                    )
                }
                is DriveAuthOutcome.Failed -> {
                    return com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure(auth.message)
                }
                is DriveAuthOutcome.Authorized -> Unit
            }
            val authorized = auth as DriveAuthOutcome.Authorized
            // Idempotent in-place migration check for `Backups` and `My_Profile` under `Get a Job`.
            runCatching { ensureDriveRootFolder(authorized.accessToken) }
            val accountEmail = authorized.accountEmail?.takeIf { it.isNotBlank() }
                ?: settingsRepository.getSettings().driveAccountEmail?.takeIf { it.isNotBlank() }
                ?: return com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure("Google account email unavailable.")
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                    ?: error("Cannot open backup file.")
            }
            val header = com.getajob.tracker.domain.CompleteBackupCodec.readAccountHeader(bytes)
                ?: return com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure("Backup file is invalid or truncated.")
            val key = com.getajob.tracker.data.remote.GoogleDriveKeyVault.getKeyForRestore(
                accessToken = authorized.accessToken,
                accountEmail = accountEmail,
                keyId = header.keyId,
                keyVersion = header.keyVersion,
                driveApiClient = driveApiClient
            )
            try {
                withContext(Dispatchers.Default) {
                    com.getajob.tracker.domain.CompleteBackupCodec.decryptWithAccountKey(
                        archiveBytes = bytes,
                        expectedAccountEmail = accountEmail,
                        keyId = key.keyId,
                        keyVersion = key.keyVersion,
                        keyBytes = key.keyBytes
                    )
                }
            } finally {
                key.zeroize()
            }
        } catch (e: Exception) {
            com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure(e.message ?: "Unable to restore backup file.")
        }
    }

    fun generateRecoveryKeyCandidate(): String =
        com.getajob.tracker.domain.CompleteBackupCodec.generateRecoveryKey()

    fun saveRecoverySecret(secret: String, onSaved: (() -> Unit)? = null) {
        val store = backupRecoveryStore ?: run {
            statusMessage.value = "Recovery storage unavailable."
            return
        }
        if (!com.getajob.tracker.domain.CompleteBackupCodec.isSecretStrongEnough(secret)) {
            statusMessage.value = "Recovery key or passphrase must be at least ${com.getajob.tracker.domain.CompleteBackupCodec.MIN_SECRET_LENGTH} characters."
            return
        }
        viewModelScope.launch {
            runCatching {
                store.saveSecret(secret)
                statusMessage.value = "Recovery key saved securely on this device. Keep a copy off this phone."
                onSaved?.invoke()
            }.onFailure { err ->
                statusMessage.value = "Unable to save recovery key: ${err.message ?: "error"}"
            }
        }
    }

    fun clearRecoverySecret() {
        val store = backupRecoveryStore ?: return
        viewModelScope.launch {
            store.clear()
            statusMessage.value = "Recovery key removed. Automatic full backups paused until configured again."
        }
    }

    fun exportCompleteEncryptedBackupToFile(context: Context, destUri: Uri, secretOverride: String? = null) {
        viewModelScope.launch {
            val secret = secretOverride?.trim()?.takeIf { it.isNotEmpty() }
                ?: backupRecoveryStore?.getSecretOrNull()
            if (secret.isNullOrBlank() || !com.getajob.tracker.domain.CompleteBackupCodec.isSecretStrongEnough(secret)) {
                statusMessage.value = "A Recovery Key or passphrase (12+ characters) is required."
                return@launch
            }
            runCatching {
                val payload = com.getajob.tracker.data.remote.CompleteBackupService.buildCompletePayload(
                    jobRepository = jobRepository,
                    formFillKitRepository = formFillKitRepository,
                    settingsRepository = settingsRepository,
                    circularRuleCache = circularRuleCache
                )
                val chars = secret.toCharArray()
                val encrypted = try {
                    withContext(Dispatchers.Default) {
                        com.getajob.tracker.domain.CompleteBackupCodec.encrypt(
                            payload = payload,
                            secret = chars,
                            appVersionName = com.getajob.tracker.BuildConfig.VERSION_NAME,
                            appVersionCode = com.getajob.tracker.BuildConfig.VERSION_CODE.toLong()
                        )
                    }
                } finally {
                    chars.fill('\u0000')
                }
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        out.write(encrypted)
                        out.flush()
                    } ?: error("Cannot open destination file.")
                }
                val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                statusMessage.value = summary.formatCompactUploadMessage("Encrypted backup saved")
            }.onFailure { err ->
                statusMessage.value = "Encrypted backup export failed: ${err.message ?: "error"}"
            }
        }
    }

    suspend fun decryptCompleteBackupFile(
        context: Context,
        sourceUri: Uri,
        secret: String
    ): com.getajob.tracker.domain.CompleteBackupDecodeResult {
        return try {
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                    ?: error("Cannot open backup file.")
            }
            val chars = secret.trim().toCharArray()
            try {
                withContext(Dispatchers.Default) {
                    com.getajob.tracker.domain.CompleteBackupCodec.decrypt(bytes, chars)
                }
            } finally {
                chars.fill('\u0000')
            }
        } catch (e: Exception) {
            com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure(e.message ?: "Unable to read backup file.")
        }
    }

    fun exportRecoveryKeyToUri(context: Context, destUri: Uri, secret: String) {
        val normalized = com.getajob.tracker.domain.CompleteBackupCodec.normalizeSecret(secret)
        if (!com.getajob.tracker.domain.CompleteBackupCodec.isSecretStrongEnough(normalized)) {
            statusMessage.value = "Recovery key or passphrase must be at least ${com.getajob.tracker.domain.CompleteBackupCodec.MIN_SECRET_LENGTH} characters."
            return
        }
        viewModelScope.launch {
            runCatching {
                val body = buildString {
                    appendLine("Get a Job - Backup Recovery Key")
                    appendLine("Keep this file safe and private. It is required to decrypt your backups on another device.")
                    appendLine()
                    appendLine(normalized)
                }.toByteArray(Charsets.UTF_8)
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(destUri)?.use { out ->
                            out.write(body)
                            out.flush()
                        } ?: error("Cannot open destination file.")
                    }
                } finally {
                    body.fill(0)
                }
                statusMessage.value = "Recovery key exported to selected file. Store it securely."
            }.onFailure { err ->
                statusMessage.value = "Recovery key export failed: ${err.message ?: "error"}"
            }
        }
    }

    fun applyCompleteBackupRestore(
        payload: com.getajob.tracker.domain.CompleteBackupPayload,
        mode: com.getajob.tracker.domain.RestoreMode
    ) {
        viewModelScope.launch {
            val adapter = object : com.getajob.tracker.data.repository.CompleteRestoreStoreAdapter<JobRepository.DatabaseSnapshot> {
                override suspend fun captureDatabaseSnapshot() = jobRepository.captureDatabaseSnapshot()
                override suspend fun restoreDatabase(
                    payload: com.getajob.tracker.domain.CompleteBackupPayload,
                    mode: com.getajob.tracker.domain.RestoreMode
                ) = jobRepository.restoreCompleteBackup(payload, mode)
                override suspend fun restoreDatabaseSnapshot(snapshot: JobRepository.DatabaseSnapshot) {
                    jobRepository.restoreDatabaseSnapshot(snapshot)
                }
                override suspend fun captureProfileSnapshot(): FormFillKit = formFillKitRepository.getCurrentOrThrow()
                override suspend fun restoreProfile(kit: FormFillKit) {
                    formFillKitRepository.update { kit }
                }
                override suspend fun captureSettingsSnapshot() = settingsRepository.captureCompleteSettingsSnapshot()
                override suspend fun restoreSettings(settings: com.getajob.tracker.domain.CompleteSettingsBackupPayload) {
                    settingsRepository.restoreCompleteSettingsBackup(settings)
                }
                override suspend fun captureRuleReportsSnapshot() = circularRuleCache?.snapshotAll().orEmpty()
                override suspend fun restoreRuleReports(
                    reports: Map<String, com.getajob.tracker.domain.CircularRuleDetectionReport>,
                    replaceExisting: Boolean
                ): Int = circularRuleCache?.restoreAll(reports, replaceExisting) ?: 0
                override suspend fun validateAfterRestore(
                    payload: com.getajob.tracker.domain.CompleteBackupPayload,
                    mode: com.getajob.tracker.domain.RestoreMode,
                    report: com.getajob.tracker.domain.CompleteRestoreReport,
                    parsedKit: FormFillKit?
                ) {
                    if (mode == com.getajob.tracker.domain.RestoreMode.REPLACE) {
                        val actualJobs = jobRepository.getAllJobsSnapshot().size
                        val expectedJobs = payload.jobPosts.distinctBy { it.postPrimaryId }.size
                        if (actualJobs != expectedJobs) {
                            error("Job count verification mismatch ($actualJobs vs $expectedJobs)")
                        }
                    }
                    if (parsedKit != null) {
                        val readBack = formFillKitRepository.getCurrentOrThrow()
                        if (readBack.fullName != parsedKit.fullName || readBack.nid != parsedKit.nid) {
                            error("Profile read-back verification failed")
                        }
                    }
                    payload.settings?.let { expected ->
                        val actual = settingsRepository.getSettings()
                        if (actual.scanHour != expected.scanHour ||
                            actual.scanMinute != expected.scanMinute ||
                            actual.minVacancyThreshold != expected.minVacancyThreshold
                        ) {
                            error("Settings read-back verification failed")
                        }
                    }
                }
                override suspend fun rescheduleBackgroundWork() {
                    scanScheduler.rescheduleFromSettings()
                    driveBackupScheduler?.rescheduleFromSettings()
                }
            }
            when (val res = com.getajob.tracker.data.repository.CompleteRestoreCoordinator.execute(payload, mode, adapter)) {
                is com.getajob.tracker.data.repository.CompleteRestoreExecutionResult.Success -> {
                    val r = res.report
                    val reviewPendingCount = jobRepository.getActivePendingDeletionsSnapshot()
                        .count { it.status == com.getajob.tracker.data.local.PendingDeletionEntity.STATUS_RESTORED_REVIEW }
                    val driveCheckSuffix = runCatching {
                        val s = settingsRepository.getSettings()
                        if (!s.driveConnected || s.driveNeedsReconnect) return@runCatching ""
                        val auth = driveAuthManager.requestAuthorization(includeAppDataScope = false)
                        if (auth !is DriveAuthOutcome.Authorized) return@runCatching ""
                        val summary = com.getajob.tracker.data.remote.CompleteBackupService.validateDriveReferences(
                            accessToken = auth.accessToken,
                            driveApiClient = driveApiClient,
                            jobRepository = jobRepository,
                            formFillKitRepository = formFillKitRepository
                        )
                        val docCheck = com.getajob.tracker.ui.settings.PersistedDriveDocCheck(
                            accessibleCount = summary.accessibleCount,
                            totalReferenced = summary.totalReferenced,
                            missingCount = summary.missingCount,
                            errorCount = summary.errorCount,
                            checkedAtEpochMillis = System.currentTimeMillis()
                        )
                        if (summary.totalReferenced == 0) {
                            settingsRepository.setLastDriveValidationResult("No Drive document references found.", docCheck)
                            ""
                        } else {
                            val checkMsg = "Drive check: ${summary.accessibleCount}/${summary.totalReferenced} accessible" +
                                (if (summary.missingCount > 0) ", ${summary.missingCount} missing" else "") +
                                (if (summary.errorCount > 0) ", ${summary.errorCount} error(s)" else "")
                            settingsRepository.setLastDriveValidationResult("$checkMsg.", docCheck)
                            " · $checkMsg"
                        }
                    }.getOrDefault("")
                    val reviewNote = if (reviewPendingCount > 0) {
                        " · $reviewPendingCount pending deletion(s) require review in Documents"
                    } else ""
                    val restoredSummary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(payload)
                    val jobParts = buildList {
                        if (restoredSummary.savedJobsCount > 0) add("${restoredSummary.savedJobsCount} saved")
                        if (restoredSummary.appliedJobsCount > 0) add("${restoredSummary.appliedJobsCount} applied")
                        if (restoredSummary.savedAndAppliedOverlapCount > 0) add("${restoredSummary.savedAndAppliedOverlapCount} overlap")
                    }
                    val jobsDetail = if (jobParts.isEmpty()) "" else " (${jobParts.joinToString(", ")})"
                    statusMessage.value = "Restored (${mode.name.lowercase()}): ${r.jobsRestored} job(s)$jobsDetail, " +
                        "${r.credentialsRestored} login(s), ${r.documentsRestored + r.inboxDocumentsRestored} doc ref(s), " +
                        "${res.rulesRestored} rule report(s)$driveCheckSuffix$reviewNote."
                }
                is com.getajob.tracker.data.repository.CompleteRestoreExecutionResult.RolledBack -> {
                    statusMessage.value = "Restore failed during ${res.stage.label}; prior state restored: ${res.reason}"
                }
                is com.getajob.tracker.data.repository.CompleteRestoreExecutionResult.RollbackIncomplete -> {
                    statusMessage.value = "Restore failed during ${res.stage.label}; rollback incomplete for: ${res.failedRollbackStores.joinToString(", ")}. ${res.reason}"
                }
            }
        }
    }

    sealed class DriveRestorePreview {
        data class PrivateV4Ready(
            val info: com.getajob.tracker.domain.PrivateV4BackupInfo,
            val payload: com.getajob.tracker.domain.CompleteBackupPayload
        ) : DriveRestorePreview()
        data object LegacyFormatFound : DriveRestorePreview()
        data object LegacyV2PassphraseFound : DriveRestorePreview()
        data class Error(val message: String) : DriveRestorePreview()
    }

    /**
     * Checks `Get a Job Backups` for `GAJP4` first (using `drive.file` ONLY — zero `drive.appdata`!)
     * and returns its creation date & summary counts for user preview before choosing Merge/Replace.
     */
    suspend fun inspectDriveBackupForRestore(
        onResolution: ((android.app.PendingIntent) -> Unit)? = null
    ): DriveRestorePreview? {
        return try {
            val auth = driveAuthManager.requestAuthorization(includeAppDataScope = false)
            when (auth) {
                is DriveAuthOutcome.ResolutionRequired -> {
                    if (onResolution != null) onResolution(auth.pendingIntent)
                    else statusMessage.value = "Reconnect Google Drive to restore your backup."
                    return null
                }
                is DriveAuthOutcome.AccountPickerRequired -> return DriveRestorePreview.Error("Connect Google Drive first.")
                is DriveAuthOutcome.Failed -> return DriveRestorePreview.Error(auth.message)
                is DriveAuthOutcome.Authorized -> Unit
            }
            val authorized = auth as DriveAuthOutcome.Authorized
            // Idempotent in-place migration check for `Backups` and `My_Profile` under `Get a Job`.
            runCatching { ensureDriveRootFolder(authorized.accessToken) }
            val accountEmail = authorized.accountEmail?.takeIf { it.isNotBlank() }
                ?: settingsRepository.getSettings().driveAccountEmail?.takeIf { it.isNotBlank() }
                ?: return DriveRestorePreview.Error("Google account email unavailable.")
            val settings = settingsRepository.getSettings()
            val backupFolderId = runCatching {
                val cached = settings.driveBackupsRootFolderId
                if (!cached.isNullOrBlank()) {
                    val meta = driveApiClient.getFileMetadata(authorized.accessToken, cached)
                    if (meta.trashed != true &&
                        meta.name == com.getajob.tracker.domain.DriveEnvironmentConfig.backupRootFolderName
                    ) return@runCatching meta.id
                }
                driveApiClient.findFoldersByName(
                    authorized.accessToken,
                    com.getajob.tracker.domain.DriveEnvironmentConfig.backupRootFolderName
                ).firstOrNull { settings.driveRootFolderId.isNullOrBlank() || !it.parents.orEmpty().contains(settings.driveRootFolderId) }?.id
            }.getOrNull()
            if (!backupFolderId.isNullOrBlank()) {
                if (backupFolderId != settings.driveBackupsRootFolderId) {
                    settingsRepository.setDriveBackupsRootFolderId(backupFolderId)
                }
                val v4 = com.getajob.tracker.data.remote.CompleteBackupService.downloadAndValidatePrivateV4FromDrive(
                    accessToken = authorized.accessToken,
                    accountEmail = accountEmail,
                    driveApiClient = driveApiClient,
                    pendingUploadCache = pendingUploadCache,
                    backupFolderId = backupFolderId
                )
                if (v4 != null) {
                    if (!v4.info.usedPrevFallback &&
                        (settings.lastBackupSummary == null || v4.info.createdAtEpochMillis >= (settings.lastDriveVaultBackupAt ?: 0L))
                    ) {
                        val summary = com.getajob.tracker.domain.CompleteBackupCodec.summarizePayload(v4.payload)
                        settingsRepository.setLastBackupSummary(
                            com.getajob.tracker.ui.settings.PersistedBackupSummary.fromCategorySummary(summary)
                        )
                    }
                    return DriveRestorePreview.PrivateV4Ready(v4.info, v4.payload)
                }
            }
            // Fall back cleanly to checking legacy `Get a Job/Backups/` (or `_Backups/`) without creating anything.
            val rootId = ensureDriveRootFolder(authorized.accessToken)
            val legacyFolderId = driveApiClient.resolveOrMigrateAppFolder(
                authorized.accessToken, rootId,
                AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                createIfMissing = false
            ).folder?.id ?: return DriveRestorePreview.Error("No Google Drive backup found yet.")
            val files = driveApiClient.listCircularFilesInFolder(authorized.accessToken, legacyFolderId)
            when {
                files.any {
                    it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_FILE ||
                        it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_PREV_FILE
                } -> DriveRestorePreview.LegacyFormatFound
                files.any {
                    it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_FULL_BACKUP_FILE ||
                        it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_FULL_BACKUP_PREV_FILE
                } -> DriveRestorePreview.LegacyV2PassphraseFound
                files.any {
                    it.name == com.getajob.tracker.domain.UnifiedBackupCodec.UNIFIED_BACKUP_FILE_NAME ||
                        it.name == CryptoManager.STANDARD_DRIVE_BACKUP_FILE ||
                        it.name == AppSettingsBackupPayload.VAULT_BACKUP_FILE_NAME
                } -> DriveRestorePreview.LegacyFormatFound
                else -> DriveRestorePreview.Error("No backup found in Google Drive yet.")
            }
        } catch (e: Exception) {
            DriveRestorePreview.Error(e.message ?: "Unable to inspect Google Drive backup.")
        }
    }

    /**
     * Restore precedence (never deletes/modifies existing backups or keys):
     * 1. GAJP4 (`Get a Job Backups/getajob_backup_v4.gajbak`, fallback `.prev`) — `drive.file` ONLY
     * 2. GAJA3 (`Get a Job/Backups/getajob_backup_v3.gajbak`, or legacy `_Backups/`, fallback `.prev`) — `drive.appdata` ON-DEMAND only
     * 3. GAJB2 (`Get a Job/Backups/getajob_backup_v2.gajbak`, or legacy `_Backups/`, fallback `.prev`) — legacy Recovery Key
     * 4. GAJU / GAJS1 / GAJB1 — existing legacy fallback handler
     */
    fun restoreCompleteFromDrive(
        mode: com.getajob.tracker.domain.RestoreMode,
        onResolution: ((android.app.PendingIntent) -> Unit)? = null,
        onLegacyV2PassphraseRequired: (() -> Unit)? = null,
        onLegacyFallback: (String) -> Unit = {}
    ) {
        viewModelScope.launch {
            runCatching {
                val authV4 = driveAuthManager.requestAuthorization(includeAppDataScope = false)
                when (authV4) {
                    is DriveAuthOutcome.ResolutionRequired -> {
                        if (onResolution != null) onResolution(authV4.pendingIntent)
                        else statusMessage.value = "Reconnect Google Drive to restore your backup."
                        return@launch
                    }
                    is DriveAuthOutcome.AccountPickerRequired -> error("Connect Google Drive first.")
                    is DriveAuthOutcome.Failed -> error(authV4.message)
                    is DriveAuthOutcome.Authorized -> Unit
                }
                val authorizedV4 = authV4 as DriveAuthOutcome.Authorized
                val accountEmail = authorizedV4.accountEmail?.takeIf { it.isNotBlank() }
                    ?: settingsRepository.getSettings().driveAccountEmail?.takeIf { it.isNotBlank() }
                    ?: error("Google account email unavailable.")
                val settings = settingsRepository.getSettings()
                val backupFolderId = runCatching {
                    val cached = settings.driveBackupsRootFolderId
                    if (!cached.isNullOrBlank()) {
                        val meta = driveApiClient.getFileMetadata(authorizedV4.accessToken, cached)
                        if (meta.trashed != true &&
                            meta.name == com.getajob.tracker.domain.DriveEnvironmentConfig.backupRootFolderName
                        ) return@runCatching meta.id
                    }
                    driveApiClient.findFoldersByName(
                        authorizedV4.accessToken,
                        com.getajob.tracker.domain.DriveEnvironmentConfig.backupRootFolderName
                    ).firstOrNull { settings.driveRootFolderId.isNullOrBlank() || !it.parents.orEmpty().contains(settings.driveRootFolderId) }?.id
                }.getOrNull()
                if (!backupFolderId.isNullOrBlank()) {
                    val v4 = com.getajob.tracker.data.remote.CompleteBackupService.downloadAndValidatePrivateV4FromDrive(
                        accessToken = authorizedV4.accessToken,
                        accountEmail = accountEmail,
                        driveApiClient = driveApiClient,
                        pendingUploadCache = pendingUploadCache,
                        backupFolderId = backupFolderId
                    )
                    if (v4 != null) {
                        applyCompleteBackupRestore(v4.payload, mode)
                        return@launch
                    }
                }

                // Legacy fallback: check `Get a Job/Backups/` (or `_Backups/`, only request `drive.appdata` if GAJA3 exists!).
                val rootId = ensureDriveRootFolder(authorizedV4.accessToken)
                val backupFolderLegacyId = driveApiClient.resolveOrMigrateAppFolder(
                    authorizedV4.accessToken, rootId,
                    AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                    listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                    createIfMissing = false
                ).folder?.id ?: error("No Google Drive backup found yet.")
                val files = driveApiClient.listCircularFilesInFolder(authorizedV4.accessToken, backupFolderLegacyId)
                val accountTarget = files.firstOrNull { it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_FILE }
                    ?: files.firstOrNull { it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_ACCOUNT_BACKUP_PREV_FILE }
                if (accountTarget != null) {
                    val authAppData = driveAuthManager.requestAuthorization(includeAppDataScope = true)
                    when (authAppData) {
                        is DriveAuthOutcome.ResolutionRequired -> {
                            if (onResolution != null) onResolution(authAppData.pendingIntent)
                            else statusMessage.value = "Approve legacy backup access to restore this GAJA3 backup."
                            return@launch
                        }
                        is DriveAuthOutcome.AccountPickerRequired -> error("Connect Google Drive first.")
                        is DriveAuthOutcome.Failed -> error(authAppData.message)
                        is DriveAuthOutcome.Authorized -> Unit
                    }
                    val authorized = authAppData as DriveAuthOutcome.Authorized
                    val tmp = pendingUploadCache.newTempFile()
                    try {
                        driveApiClient.downloadFileTo(authorized.accessToken, accountTarget.id, tmp)
                        val bytes = withContext(Dispatchers.IO) { tmp.readBytes() }
                        val header = com.getajob.tracker.domain.CompleteBackupCodec.readAccountHeader(bytes)
                            ?: error("Legacy GAJA3 backup is invalid or truncated.")
                        val key = com.getajob.tracker.data.remote.GoogleDriveKeyVault.getKeyForRestore(
                            accessToken = authorized.accessToken,
                            accountEmail = accountEmail,
                            keyId = header.keyId,
                            keyVersion = header.keyVersion,
                            driveApiClient = driveApiClient
                        )
                        val decoded = try {
                            withContext(Dispatchers.Default) {
                                com.getajob.tracker.domain.CompleteBackupCodec.decryptWithAccountKey(
                                    archiveBytes = bytes,
                                    expectedAccountEmail = accountEmail,
                                    keyId = key.keyId,
                                    keyVersion = key.keyVersion,
                                    keyBytes = key.keyBytes
                                )
                            }
                        } finally {
                            key.zeroize()
                        }
                        when (decoded) {
                            is com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure ->
                                statusMessage.value = decoded.reason
                            is com.getajob.tracker.domain.CompleteBackupDecodeResult.Success ->
                                applyCompleteBackupRestore(decoded.payload, mode)
                        }
                        return@launch
                    } finally {
                        pendingUploadCache.deleteFile(tmp.absolutePath)
                    }
                }
                val legacyV2 = files.firstOrNull { it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_FULL_BACKUP_FILE }
                    ?: files.firstOrNull { it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_FULL_BACKUP_PREV_FILE }
                if (legacyV2 != null && onLegacyV2PassphraseRequired != null) {
                    onLegacyV2PassphraseRequired()
                    return@launch
                }
                val hasLegacy = files.any {
                    it.name == com.getajob.tracker.domain.UnifiedBackupCodec.UNIFIED_BACKUP_FILE_NAME ||
                        it.name == CryptoManager.STANDARD_DRIVE_BACKUP_FILE ||
                        it.name == AppSettingsBackupPayload.VAULT_BACKUP_FILE_NAME
                }
                if (hasLegacy) {
                    onLegacyFallback("Only legacy backups were found in Google Drive.")
                    return@launch
                }
                error("No backup found in Google Drive yet.")
            }.onFailure { err ->
                statusMessage.value = "Drive restore failed: ${err.message ?: "error"}"
            }
        }
    }

    fun restoreLegacyV2FromDrive(
        secret: String,
        mode: com.getajob.tracker.domain.RestoreMode
    ) {
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val rootId = ensureDriveRootFolder(auth.accessToken)
                val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                    auth.accessToken, rootId,
                    AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                    listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                    createIfMissing = false
                ).folder?.id ?: error("No Google Drive backup found yet.")
                val files = driveApiClient.listCircularFilesInFolder(auth.accessToken, backupFolderId)
                val target = files.firstOrNull { it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_FULL_BACKUP_FILE }
                    ?: files.firstOrNull { it.name == com.getajob.tracker.domain.CompleteBackupCodec.DRIVE_FULL_BACKUP_PREV_FILE }
                    ?: error("No legacy v2 backup found in Google Drive.")
                val tmp = pendingUploadCache.newTempFile()
                try {
                    driveApiClient.downloadFileTo(auth.accessToken, target.id, tmp)
                    val bytes = withContext(Dispatchers.IO) { tmp.readBytes() }
                    val chars = secret.trim().toCharArray()
                    val decoded = try {
                        withContext(Dispatchers.Default) {
                            com.getajob.tracker.domain.CompleteBackupCodec.decrypt(bytes, chars)
                        }
                    } finally {
                        chars.fill('\u0000')
                    }
                    when (decoded) {
                        is com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure ->
                            statusMessage.value = decoded.reason
                        is com.getajob.tracker.domain.CompleteBackupDecodeResult.Success ->
                            applyCompleteBackupRestore(decoded.payload, mode)
                    }
                } finally {
                    pendingUploadCache.deleteFile(tmp.absolutePath)
                }
            }.onFailure { err ->
                statusMessage.value = "Drive restore failed: ${err.message ?: "error"}"
            }
        }
    }

    fun validateRestoredDriveReferences() {
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val summary = com.getajob.tracker.data.remote.CompleteBackupService.validateDriveReferences(
                    accessToken = auth.accessToken,
                    driveApiClient = driveApiClient,
                    jobRepository = jobRepository,
                    formFillKitRepository = formFillKitRepository
                )
                val msg = if (summary.totalReferenced == 0) {
                    "No Drive document references found."
                } else {
                    "Drive check: ${summary.accessibleCount}/${summary.totalReferenced} accessible, " +
                        "${summary.missingCount} missing" +
                        if (summary.errorCount > 0) ", ${summary.errorCount} error(s)." else "."
                }
                val docCheck = com.getajob.tracker.ui.settings.PersistedDriveDocCheck(
                    accessibleCount = summary.accessibleCount,
                    totalReferenced = summary.totalReferenced,
                    missingCount = summary.missingCount,
                    errorCount = summary.errorCount,
                    checkedAtEpochMillis = System.currentTimeMillis()
                )
                settingsRepository.setLastDriveValidationResult(msg, docCheck)
                statusMessage.value = msg
            }.onFailure { err ->
                statusMessage.value = "Drive verification failed: ${err.message ?: "error"}"
            }
        }
    }

    // --- Independent File-Based Portable Backup (legacy v1 reader + new GAJB2 encrypted support) ---

    sealed class FileRestoreInspection {
        data class ReadyPortablePlainV5(val payload: com.getajob.tracker.domain.CompleteBackupPayload) : FileRestoreInspection()
        data class ReadyPrivateV4(val uri: Uri) : FileRestoreInspection()
        data class ReadyAccountManaged(val uri: Uri) : FileRestoreInspection()
        data class NeedsCompleteRecoveryKey(val uri: Uri) : FileRestoreInspection()
        data class ReadyPortable(val bundle: com.getajob.tracker.domain.PortableFileBackupBundle) : FileRestoreInspection()
        data class NeedsLegacyPassphrase(val uri: Uri) : FileRestoreInspection()
        data class ReadyLegacyDeviceKey(val payload: GetAJobBackupPayload) : FileRestoreInspection()
        data class Rejected(val reason: String) : FileRestoreInspection()
    }

    fun exportPortableFileBackup(context: Context, destUri: Uri) {
        viewModelScope.launch {
            runCatching {
                val payload = buildVaultBackupPayload()
                val s = settingsRepository.getSettings()
                val settingsPayload = AppSettingsBackupPayload(
                    themeMode = s.themeMode.name,
                    scanEnabled = s.scanEnabled,
                    scanHour = s.scanHour,
                    scanMinute = s.scanMinute,
                    minVacancyThreshold = s.minVacancyThreshold,
                    includeKeywords = s.includeKeywords,
                    excludeKeywords = s.excludeKeywords,
                    hideExpiredInFeed = s.hideExpiredInFeed,
                    preloadWifiOnly = s.preloadWifiOnly,
                    markedOrgKeys = s.markedOrgKeys.sorted()
                )
                val archive = withContext(Dispatchers.Default) {
                    com.getajob.tracker.domain.PortableFileBackupCodec.encode(
                        payload = payload,
                        settings = settingsPayload,
                        appVersionName = com.getajob.tracker.BuildConfig.VERSION_NAME,
                        appVersionCode = com.getajob.tracker.BuildConfig.VERSION_CODE.toLong()
                    )
                }
                if (archive.isEmpty()) error("Generated backup file was empty.")
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(destUri)?.use { out ->
                        out.write(archive)
                        out.flush()
                    } ?: error("Cannot open destination file.")
                }
                // Verify the written document is readable & non-empty when the provider supports it.
                val writtenSize = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openInputStream(destUri)?.use { it.readBytes().size } ?: -1
                    }.getOrDefault(-1)
                }
                if (writtenSize == 0) error("Backup file could not be verified after writing.")
                statusMessage.value = "Backup file saved (${payload.applicationStates.size} app(s), ${payload.credentials.size} credential(s))."
            }.onFailure { err ->
                statusMessage.value = "File backup failed: ${err.message ?: "error"}"
            }
        }
    }

    suspend fun inspectSelectedBackupFile(context: Context, sourceUri: Uri): FileRestoreInspection {
        return try {
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(sourceUri)?.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val r = input.read(buf)
                        if (r < 0) break
                        if (r == 0) continue
                        total += r.toLong()
                        if (total > com.getajob.tracker.domain.PortableFileBackupCodec.MAX_TOTAL_UNCOMPRESSED_BYTES) {
                            error("Backup file exceeds maximum supported size.")
                        }
                        out.write(buf, 0, r)
                    }
                    out.toByteArray()
                } ?: error("Cannot open selected backup file.")
            }
            when (com.getajob.tracker.domain.CompleteBackupCodec.detectFormat(bytes)) {
                com.getajob.tracker.domain.CompleteBackupFormat.PORTABLE_PLAIN_GAJF5 -> {
                    when (val decoded = withContext(Dispatchers.Default) {
                        com.getajob.tracker.domain.CompleteBackupCodec.decodePortablePlainV5(bytes)
                    }) {
                        is com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure ->
                            FileRestoreInspection.Rejected(decoded.reason)
                        is com.getajob.tracker.domain.CompleteBackupDecodeResult.Success -> {
                            val validation = com.getajob.tracker.data.repository.CompleteRestoreCoordinator
                                .validatePayload(decoded.payload)
                            validation.fold(
                                onSuccess = { FileRestoreInspection.ReadyPortablePlainV5(decoded.payload) },
                                onFailure = { err ->
                                    FileRestoreInspection.Rejected(
                                        err.message ?: "Backup data is invalid or corrupted. Nothing was changed."
                                    )
                                }
                            )
                        }
                    }
                }
                com.getajob.tracker.domain.CompleteBackupFormat.GOOGLE_ACCOUNT_PRIVATE_GAJP4 ->
                    FileRestoreInspection.ReadyPrivateV4(sourceUri)
                com.getajob.tracker.domain.CompleteBackupFormat.GOOGLE_ACCOUNT_GAJA3 ->
                    FileRestoreInspection.ReadyAccountManaged(sourceUri)
                com.getajob.tracker.domain.CompleteBackupFormat.PORTABLE_ENCRYPTED_GAJB2 ->
                    FileRestoreInspection.NeedsCompleteRecoveryKey(sourceUri)
                com.getajob.tracker.domain.CompleteBackupFormat.LEGACY_PORTABLE_ZIP_V1 -> {
                    when (val decoded = withContext(Dispatchers.Default) {
                        com.getajob.tracker.domain.PortableFileBackupCodec.decode(bytes)
                    }) {
                        is com.getajob.tracker.domain.PortableFileDecodeResult.Failure ->
                            FileRestoreInspection.Rejected(decoded.reason)
                        is com.getajob.tracker.domain.PortableFileDecodeResult.Success -> {
                            decoded.bundle.payload.profileJson?.let { raw ->
                                runCatching { backupJson.decodeFromString(FormFillKit.serializer(), raw) }
                                    .onFailure {
                                        return FileRestoreInspection.Rejected("Backup profile data is corrupted. Nothing was changed.")
                                    }
                            }
                            FileRestoreInspection.ReadyPortable(decoded.bundle)
                        }
                    }
                }
                com.getajob.tracker.domain.CompleteBackupFormat.LEGACY_PASSPHRASE_GAJB1 ->
                    FileRestoreInspection.NeedsLegacyPassphrase(sourceUri)
                com.getajob.tracker.domain.CompleteBackupFormat.LEGACY_DEVICE_KEY_GAJS1 -> {
                    val cm = cryptoManager
                        ?: return FileRestoreInspection.Rejected(
                            "This older device-locked backup (GAJS1) cannot be restored on another device because it is encrypted with the original device's hardware key."
                        )
                    runCatching {
                        val plaintext = withContext(Dispatchers.Default) { cm.decryptStandardDriveBackup(bytes) }
                        val payload = backupJson.decodeFromString(GetAJobBackupPayload.serializer(), plaintext.decodeToString())
                        payload.profileJson?.let { raw ->
                            backupJson.decodeFromString(FormFillKit.serializer(), raw)
                        }
                        FileRestoreInspection.ReadyLegacyDeviceKey(payload)
                    }.getOrElse {
                        FileRestoreInspection.Rejected(
                            "This older device-locked backup (GAJS1) cannot be restored on another device because it is encrypted with the original device's hardware key."
                        )
                    }
                }
                com.getajob.tracker.domain.CompleteBackupFormat.LEGACY_UNIFIED_GAJU ->
                    FileRestoreInspection.Rejected(
                        "This legacy encrypted backup format (GAJU) is not supported because its cloud key service is unavailable."
                    )
                com.getajob.tracker.domain.CompleteBackupFormat.UNKNOWN ->
                    FileRestoreInspection.Rejected(
                        "Unrecognized backup file format. Select a Get a Job backup file (.gajbackup or .gajbak)."
                    )
            }
        } catch (e: Exception) {
            FileRestoreInspection.Rejected(e.message ?: "Unable to read backup file.")
        }
    }

    fun applyPortableFileRestore(bundle: com.getajob.tracker.domain.PortableFileBackupBundle) {
        viewModelScope.launch {
            runCatching {
                val parsedKit = bundle.payload.profileJson?.let { raw ->
                    backupJson.decodeFromString(FormFillKit.serializer(), raw)
                }
                val (appsRestored, credsRestored) = jobRepository.restoreBackup(bundle.payload)
                if (parsedKit != null) {
                    formFillKitRepository.update { parsedKit }
                }
                bundle.settings?.let { s ->
                    settingsRepository.restoreAppSettingsBackup(s)
                    scanScheduler.rescheduleFromSettings()
                }
                statusMessage.value = "Restored from file ($credsRestored credential(s), $appsRestored app(s))."
            }.onFailure { err ->
                statusMessage.value = "File restore failed: ${err.message ?: "error"}"
            }
        }
    }

    fun applyLegacyDeviceKeyPayloadRestore(payload: GetAJobBackupPayload) {
        viewModelScope.launch {
            runCatching {
                val parsedKit = payload.profileJson?.let { raw ->
                    backupJson.decodeFromString(FormFillKit.serializer(), raw)
                }
                val (appsRestored, credsRestored) = jobRepository.restoreBackup(payload)
                if (parsedKit != null) {
                    formFillKitRepository.update { parsedKit }
                }
                statusMessage.value = "Restored legacy backup ($credsRestored credential(s), $appsRestored app(s))."
            }.onFailure { err ->
                statusMessage.value = "Restore failed: ${err.message ?: "error"}"
            }
        }
    }

    /** Triggers an immediate scheduled settings backup honoring the mobile-data backup preference. */
    fun triggerAutoBackupNow(allowOneTimeMobileData: Boolean = false) {
        viewModelScope.launch {
            val s = settingsRepository.getSettings()
            if (!s.driveConnected || s.driveNeedsReconnect) {
                statusMessage.value = "Connect Google Drive first."
                return@launch
            }
            driveBackupScheduler?.enqueueManualBackupNow(
                allowMobileData = allowOneTimeMobileData || s.allowBackupsOverMobileData
            )
            settingsRepository.setLastBackupStatus(
                if (allowOneTimeMobileData || s.allowBackupsOverMobileData) "Queued for backup"
                else "Waiting for unmetered Wi-Fi"
            )
            statusMessage.value = if (allowOneTimeMobileData || s.allowBackupsOverMobileData) {
                "Settings backup queued."
            } else {
                "Waiting for unmetered Wi-Fi (mobile data disabled)."
            }
        }
    }

    /**
     * Restores standard passphrase-free Drive backup (`getajob_standard_backup.gajstd`).
     * Calls [onLegacyPassphraseRequired] only when no standard backup exists and a legacy
     * password-protected `.gajbak` backup is present in Drive.
     */
    fun restoreStandardFromDrive(onLegacyPassphraseRequired: () -> Unit) {
        val cm = cryptoManager ?: run {
            statusMessage.value = "Restore engine unavailable."
            return
        }
        viewModelScope.launch {
            runCatching {
                val auth = driveAuthManager.requestAuthorization()
                if (auth !is DriveAuthOutcome.Authorized) error("Connect Google Drive first.")
                val rootId = ensureDriveRootFolder(auth.accessToken)
                val backupFolderId = driveApiClient.resolveOrMigrateAppFolder(
                    auth.accessToken, rootId,
                    AppSettingsBackupPayload.BACKUPS_FOLDER_NAME,
                    listOf(AppSettingsBackupPayload.LEGACY_BACKUPS_FOLDER_NAME),
                    createIfMissing = false
                ).folder?.id ?: error("No Google Drive backup found yet.")
                val files = driveApiClient.listCircularFilesInFolder(auth.accessToken, backupFolderId)

                // 1. Unified v2 (`GAJU`) account-key-recovered backup (cross-device when backend configured).
                val unified = files.firstOrNull { it.name == com.getajob.tracker.domain.UnifiedBackupCodec.UNIFIED_BACKUP_FILE_NAME }
                if (unified != null) {
                    val accountEmail = auth.accountEmail ?: settingsRepository.getSettings().driveAccountEmail
                        ?: error("Google account email unavailable.")
                    val tmp = pendingUploadCache.newTempFile()
                    try {
                        driveApiClient.downloadFileTo(auth.accessToken, unified.id, tmp)
                        val bytes = withContext(Dispatchers.IO) { tmp.readBytes() }
                        val header = com.getajob.tracker.domain.UnifiedBackupCodec.readHeader(bytes)
                            ?: error("Unified backup archive is invalid or corrupted.")
                        when (val keyRes = backupKeyRecoveryProvider.recoverKeyForRestore(accountEmail, header.keyId, header.keyVersion)) {
                            is com.getajob.tracker.domain.BackupKeyRecoveryResult.Success -> {
                                try {
                                    when (val decoded = com.getajob.tracker.domain.UnifiedBackupCodec.decrypt(bytes, accountEmail, keyRes.key)) {
                                        is com.getajob.tracker.domain.UnifiedBackupDecodeResult.Failure ->
                                            statusMessage.value = decoded.reason
                                        is com.getajob.tracker.domain.UnifiedBackupDecodeResult.Success -> {
                                            val (appsRestored, credsRestored) = jobRepository.restoreBackup(decoded.payload)
                                            decoded.payload.profileJson?.let { raw ->
                                                runCatching {
                                                    val restoredKit = backupJson.decodeFromString(FormFillKit.serializer(), raw)
                                                    formFillKitRepository.update { restoredKit }
                                                }
                                            }
                                            statusMessage.value = "Restored from Google Drive ($credsRestored credential(s), $appsRestored app(s))."
                                        }
                                    }
                                } finally {
                                    keyRes.key.zeroize()
                                }
                            }
                            is com.getajob.tracker.domain.BackupKeyRecoveryResult.UnauthorizedAccount ->
                                statusMessage.value = keyRes.reason
                            is com.getajob.tracker.domain.BackupKeyRecoveryResult.BackendUnavailable ->
                                statusMessage.value = keyRes.reason
                            is com.getajob.tracker.domain.BackupKeyRecoveryResult.Failed ->
                                statusMessage.value = keyRes.reason
                        }
                        return@launch
                    } finally {
                        pendingUploadCache.deleteFile(tmp.absolutePath)
                    }
                }

                // 2. Legacy same-device hardware-key backup (`GAJS1`).
                val standard = files.firstOrNull { it.name == CryptoManager.STANDARD_DRIVE_BACKUP_FILE }
                if (standard == null) {
                    // 3. Legacy password-protected `.gajbak` backup.
                    val legacy = files.firstOrNull { it.name == AppSettingsBackupPayload.VAULT_BACKUP_FILE_NAME }
                    if (legacy != null) {
                        onLegacyPassphraseRequired()
                        return@launch
                    }
                    error("No backup found in Google Drive.")
                }
                val tmp = pendingUploadCache.newTempFile()
                try {
                    driveApiClient.downloadFileTo(auth.accessToken, standard.id, tmp)
                    val envelope = withContext(Dispatchers.IO) { tmp.readBytes() }
                    val plaintext = withContext(Dispatchers.Default) { cm.decryptStandardDriveBackup(envelope) }
                    val payload = backupJson.decodeFromString(GetAJobBackupPayload.serializer(), plaintext.decodeToString())
                    val (appsRestored, credsRestored) = jobRepository.restoreBackup(payload)
                    payload.profileJson?.let { raw ->
                        runCatching {
                            val restoredKit = backupJson.decodeFromString(FormFillKit.serializer(), raw)
                            formFillKitRepository.update { restoredKit }
                        }
                    }
                    statusMessage.value = "Restored from Google Drive ($credsRestored credential(s), $appsRestored app(s))."
                } finally {
                    pendingUploadCache.deleteFile(tmp.absolutePath)
                }
            }.onFailure { err ->
                statusMessage.value = "Restore failed: ${err.message ?: "error"}"
            }
        }
    }

    suspend fun decodePrivateV4BackupFile(
        context: Context,
        sourceUri: Uri
    ): com.getajob.tracker.domain.CompleteBackupDecodeResult {
        return try {
            val accountEmail = settingsRepository.getSettings().driveAccountEmail?.takeIf { it.isNotBlank() }
                ?: return com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure(
                    "Connect the Google account used for this backup first."
                )
            val bytes = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                    ?: error("Cannot open backup file.")
            }
            com.getajob.tracker.domain.CompleteBackupCodec.decodePrivateV4(bytes, accountEmail)
        } catch (e: Exception) {
            com.getajob.tracker.domain.CompleteBackupDecodeResult.Failure(e.message ?: "Unable to read backup file.")
        }
    }

    /**
     * Primary foreground Google Drive connect/switch flow matching Keepwise:
     * invokes Play Services `AuthorizationClient.authorize` (`drive.file` scope only) directly
     * on the hosting Activity so Google displays its unified account chooser + consent sheet.
     */
    fun startInteractiveDriveConnect(
        activity: android.app.Activity,
        isExplicitAccountChange: Boolean = false,
        onResolution: (android.app.PendingIntent) -> Unit
    ) {
        viewModelScope.launch {
            isConnectingDrive.value = true
            driveConnectionError.value = null
            when (
                val outcome = driveAuthManager.requestInteractiveAuthorization(
                    activity = activity,
                    isExplicitAccountChange = isExplicitAccountChange
                )
            ) {
                is DriveAuthOutcome.Authorized -> {
                    isConnectingDrive.value = false
                    driveBackupScheduler?.rescheduleFromSettings()
                    onDriveReconnected?.invoke()
                    val label = outcome.accountEmail?.let { " as $it" }.orEmpty()
                    statusMessage.value = "Verified & connected$label"
                }
                is DriveAuthOutcome.ResolutionRequired -> {
                    onResolution(outcome.pendingIntent)
                }
                is DriveAuthOutcome.AccountPickerRequired -> {
                    isConnectingDrive.value = false
                    statusMessage.value = "Google Play Services did not show an account chooser."
                }
                is DriveAuthOutcome.Failed -> {
                    isConnectingDrive.value = false
                    when (outcome.message) {
                        GoogleDriveAuthManager.CANCELLED_MESSAGE -> {
                            statusMessage.value = "Account selection cancelled. Existing connection kept."
                        }
                        GoogleDriveAuthManager.CANCELLED_AFTER_REVOKE_MESSAGE -> {
                            statusMessage.value = outcome.message
                        }
                        else -> {
                            driveConnectionError.value = outcome.message
                            statusMessage.value = "Drive connect failed: ${outcome.message}"
                        }
                    }
                }
            }
        }
    }

    fun startExplicitDriveAccountPicker(onLaunchPicker: (Intent) -> Unit) {
        onLaunchPicker(driveAuthManager.createAccountPickerIntent())
    }

    fun handleDriveAccountPicked(
        data: Intent?,
        onResolution: (android.app.PendingIntent) -> Unit
    ) {
        val email = driveAuthManager.extractSelectedAccountEmail(data)
        if (email == null) {
            isConnectingDrive.value = false
            // Non-destructive: preserve existing connected account untouched!
            statusMessage.value = "Account selection cancelled."
            return
        }
        viewModelScope.launch {
            isConnectingDrive.value = true
            driveConnectionError.value = null
            // Do NOT overwrite persisted driveConnected/driveAccountEmail before Drive verifies the token!
            when (val outcome = driveAuthManager.requestAuthorization(explicitAccountEmail = email, includeAppDataScope = false)) {
                is DriveAuthOutcome.Authorized -> {
                    isConnectingDrive.value = false
                    driveBackupScheduler?.rescheduleFromSettings()
                    onDriveReconnected?.invoke()
                    statusMessage.value = "Verified & connected as ${outcome.accountEmail ?: email}"
                }
                is DriveAuthOutcome.ResolutionRequired -> {
                    onResolution(outcome.pendingIntent)
                }
                is DriveAuthOutcome.AccountPickerRequired -> {
                    isConnectingDrive.value = false
                }
                is DriveAuthOutcome.Failed -> {
                    isConnectingDrive.value = false
                    driveConnectionError.value = outcome.message
                    statusMessage.value = "Drive connect failed: ${outcome.message}"
                }
            }
        }
    }

    fun handleDriveAccountPickerCancelled() {
        isConnectingDrive.value = false
        statusMessage.value = "Account selection cancelled. Existing connection kept."
    }

    fun connectDrive(onResolution: (android.app.PendingIntent) -> Unit) {
        viewModelScope.launch {
            isConnectingDrive.value = true
            driveConnectionError.value = null
            when (val outcome = driveAuthManager.requestAuthorization(promptAccountPickerIfMissing = true, includeAppDataScope = false)) {
                is DriveAuthOutcome.Authorized -> {
                    isConnectingDrive.value = false
                    driveBackupScheduler?.rescheduleFromSettings()
                    onDriveReconnected?.invoke()
                    runCatching { ensureDriveRootFolder(outcome.accessToken) }
                    statusMessage.value = "Google Drive connected"
                }
                is DriveAuthOutcome.ResolutionRequired -> onResolution(outcome.pendingIntent)
                is DriveAuthOutcome.AccountPickerRequired -> isConnectingDrive.value = false
                is DriveAuthOutcome.Failed -> {
                    isConnectingDrive.value = false
                    driveConnectionError.value = outcome.message
                    statusMessage.value = "Drive connect failed: ${outcome.message}"
                }
            }
        }
    }

    fun handleDriveResolution(data: Intent?) {
        viewModelScope.launch {
            when (val outcome = driveAuthManager.handleResolutionResult(data)) {
                is DriveAuthOutcome.Authorized -> {
                    isConnectingDrive.value = false
                    driveConnectionError.value = null
                    driveBackupScheduler?.rescheduleFromSettings()
                    onDriveReconnected?.invoke()
                    runCatching { ensureDriveRootFolder(outcome.accessToken) }
                    val label = outcome.accountEmail?.let { " as $it" }.orEmpty()
                    statusMessage.value = "Verified & connected$label"
                }
                is DriveAuthOutcome.Failed -> {
                    isConnectingDrive.value = false
                    when (outcome.message) {
                        GoogleDriveAuthManager.CANCELLED_MESSAGE -> {
                            statusMessage.value = "Account selection cancelled. Existing connection kept."
                        }
                        GoogleDriveAuthManager.CANCELLED_AFTER_REVOKE_MESSAGE -> {
                            statusMessage.value = outcome.message
                        }
                        else -> {
                            driveConnectionError.value = outcome.message
                            statusMessage.value = "Drive auth: ${outcome.message}"
                        }
                    }
                }
                is DriveAuthOutcome.ResolutionRequired -> Unit
                is DriveAuthOutcome.AccountPickerRequired -> isConnectingDrive.value = false
            }
        }
    }

    fun disconnectDrive(activity: android.app.Activity? = null) {
        viewModelScope.launch {
            isConnectingDrive.value = false
            driveConnectionError.value = null
            driveAuthManager.disconnect(activity)
            driveBackupScheduler?.rescheduleFromSettings()
            statusMessage.value = "Google Drive disconnected"
        }
    }

    fun setScanEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setScanEnabled(enabled)
            scanScheduler.rescheduleFromSettings(
                forceReplace = true,
                preservePendingOverdue = false,
                triggerReason = "user_toggle_enabled"
            )
            statusMessage.value = if (enabled) "Daily scan enabled" else "Daily scan paused"
        }
    }

    fun setScanTime(hour: Int, minute: Int) {
        viewModelScope.launch {
            settingsRepository.setScanTime(hour, minute)
            scanScheduler.rescheduleFromSettings(
                forceReplace = true,
                preservePendingOverdue = false,
                triggerReason = "user_time_change"
            )
            statusMessage.value = "Daily scan time updated"
        }
    }

    fun setScanSchedule(
        mode: com.getajob.tracker.domain.ScanScheduleMode,
        slots: List<com.getajob.tracker.domain.ScanTimeSlot>
    ) {
        viewModelScope.launch {
            settingsRepository.setScanSchedule(mode, slots)
            scanScheduler.rescheduleFromSettings(
                forceReplace = true,
                preservePendingOverdue = false,
                triggerReason = "user_schedule_change"
            )
            statusMessage.value = "Scan schedule updated (${mode.label})"
        }
    }

    fun setNotificationPreferences(
        notifyNewPosts: Boolean? = null,
        notifyDeadlineExtensions: Boolean? = null,
        notifySavedReminders: Boolean? = null,
        notifyExamReminders: Boolean? = null
    ) {
        viewModelScope.launch {
            settingsRepository.setNotificationPreferences(
                notifyNewPosts = notifyNewPosts,
                notifyDeadlineExtensions = notifyDeadlineExtensions,
                notifySavedReminders = notifySavedReminders,
                notifyExamReminders = notifyExamReminders
            )
        }
    }

    fun setExactAlarmPreferred(preferred: Boolean) {
        viewModelScope.launch {
            settingsRepository.setExactAlarmPreferred(preferred)
            scanScheduler.rescheduleFromSettings(
                forceReplace = true,
                preservePendingOverdue = false,
                triggerReason = "user_exact_alarm_toggle"
            )
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun setHideExpiredInFeed(hide: Boolean) {
        viewModelScope.launch { settingsRepository.setHideExpiredInFeed(hide) }
    }

    fun saveFilterConfig(thresholdText: String, includeKeywords: String, excludeKeywords: String) {
        val parsed = thresholdText.trim().toIntOrNull()
        if (parsed == null || parsed < 1) {
            statusMessage.value = "Minimum vacancy must be a positive number"
            return
        }
        viewModelScope.launch {
            settingsRepository.setMinVacancyThreshold(parsed)
            settingsRepository.setKeywords(includeKeywords, excludeKeywords)
            statusMessage.value = "Filter settings saved"
        }
    }

    fun clearMessage() {
        statusMessage.value = null
    }

    fun reportMessage(text: String) {
        statusMessage.value = text
    }

    companion object {
        fun factory(
            settingsRepository: SettingsRepository,
            scanScheduler: ScanScheduler,
            scanNotifier: ScanNotifier,
            driveAuthManager: GoogleDriveAuthManager,
            pendingUploadCache: PendingUploadCache,
            jobRepository: JobRepository,
            formFillKitRepository: FormFillKitRepository,
            driveApiClient: GoogleDriveApiClient = GoogleDriveApiClient(),
            driveBackupScheduler: DriveBackupScheduler? = null,
            cryptoManager: CryptoManager? = null,
            backupRecoveryStore: com.getajob.tracker.data.prefs.BackupRecoveryStore? = null,
            circularRuleCache: com.getajob.tracker.data.doc.CircularRuleCache? = null,
            onDriveReconnected: (() -> Unit)? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SettingsViewModel(
                    settingsRepository,
                    scanScheduler,
                    scanNotifier,
                    driveAuthManager,
                    pendingUploadCache,
                    jobRepository,
                    formFillKitRepository,
                    driveApiClient,
                    driveBackupScheduler,
                    cryptoManager,
                    onDriveReconnected,
                    backupRecoveryStore = backupRecoveryStore,
                    circularRuleCache = circularRuleCache
                ) as T
            }
        }
    }
}
