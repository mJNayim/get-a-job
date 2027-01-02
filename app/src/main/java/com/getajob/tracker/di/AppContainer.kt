package com.getajob.tracker.di

import android.content.Context
import kotlinx.coroutines.flow.first
import com.getajob.tracker.data.local.AppDatabase
import com.getajob.tracker.data.local.CryptoManager
import com.getajob.tracker.data.prefs.FormFillKitRepository
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.data.remote.AlljobsApiClient
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveAuthManager
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.data.doc.BengaliOcrEngine
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.DocumentTextPipeline
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.doc.StorageAuditService
import com.getajob.tracker.data.doc.UploadFailureStore
import com.getajob.tracker.data.remote.DocumentUploadService
import com.getajob.tracker.data.remote.PortalDocumentDownloadService
import com.getajob.tracker.data.remote.RecruitmentDeletionService
import com.getajob.tracker.data.remote.TeletalkApplicantCopyClient
import com.getajob.tracker.worker.ApplicationAlertScheduler
import com.getajob.tracker.worker.ApplicationNotifier
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.DriveBackupScheduler
import com.getajob.tracker.worker.PendingUploadCache
import com.getajob.tracker.worker.ScanNotifier
import com.getajob.tracker.worker.ScanScheduler

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val cryptoManager: CryptoManager = CryptoManager(appContext)
    val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    val formFillKitRepository: FormFillKitRepository = FormFillKitRepository(cryptoManager)
    val backupRecoveryStore: com.getajob.tracker.data.prefs.BackupRecoveryStore =
        com.getajob.tracker.data.prefs.BackupRecoveryStore(cryptoManager)
    val alljobsHttpClient: okhttp3.OkHttpClient = AlljobsApiClient.defaultOkHttpClient()
    val apiClient: AlljobsApiClient = AlljobsApiClient(httpClient = alljobsHttpClient)
    val driveApiClient: GoogleDriveApiClient = GoogleDriveApiClient()
    val driveAuthManager: GoogleDriveAuthManager = GoogleDriveAuthManager(appContext, settingsRepository, driveApiClient)
    val pendingUploadCache: PendingUploadCache = PendingUploadCache(appContext)
    val uploadFailureStore: UploadFailureStore = UploadFailureStore(
        java.io.File(appContext.filesDir, UploadFailureStore.FILE_NAME)
    )
    val sharedCircularStore: SharedCircularStore = SharedCircularStore(
        java.io.File(appContext.filesDir, "shared_circulars")
    )
    val circularPreloadManager: CircularPreloadManager by lazy {
        CircularPreloadManager(
            context = appContext,
            httpClient = alljobsHttpClient,
            settingsRepository = settingsRepository,
            sharedCircularStore = sharedCircularStore,
            detailsResolver = com.getajob.tracker.worker.CircularDetailsResolver { postPrimaryId ->
                val res = jobRepository.fetchAndPersistPublicDetails(postPrimaryId, forceRefresh = false)
                if (res.isSuccess) {
                    val updated = jobRepository.getVisibleJobById(postPrimaryId)
                    val pdfUrl = updated?.circularPdfUrl?.trim()?.takeIf { it.isNotEmpty() }
                    if (pdfUrl != null && pdfUrl.startsWith("https://", ignoreCase = true)) {
                        com.getajob.tracker.worker.CircularDetailsResult.Found(
                            com.getajob.tracker.worker.ResolvedCircularDetails(
                                circularPdfUrl = pdfUrl,
                                circularId = updated.circularId
                            )
                        )
                    } else {
                        com.getajob.tracker.worker.CircularDetailsResult.NotAvailable
                    }
                } else {
                    val err = res.exceptionOrNull()
                    when (err) {
                        is IllegalArgumentException,
                        is IllegalStateException -> com.getajob.tracker.worker.CircularDetailsResult.NotAvailable
                        is com.getajob.tracker.data.remote.AlljobsApiException.HttpError -> {
                            if (err.code in 400..499 && err.code != 408 && err.code != 429) {
                                com.getajob.tracker.worker.CircularDetailsResult.NotAvailable
                            } else {
                                com.getajob.tracker.worker.CircularDetailsResult.TransientFailure("http_${err.code}")
                            }
                        }
                        else -> com.getajob.tracker.worker.CircularDetailsResult.TransientFailure(
                            err?.javaClass?.simpleName ?: "error"
                        )
                    }
                }
            }
        )
    }
    val bengaliOcrEngine: BengaliOcrEngine = BengaliOcrEngine(appContext, alljobsHttpClient)
    val documentTextPipeline: DocumentTextPipeline = DocumentTextPipeline(bengaliOcrEngine)
    val circularRuleCache: CircularRuleCache = CircularRuleCache(appContext)
    val teletalkApplicantCopyClient: TeletalkApplicantCopyClient = TeletalkApplicantCopyClient()
    val scanNotifier: ScanNotifier = ScanNotifier(appContext)
    val scanScheduler: ScanScheduler = ScanScheduler(appContext, settingsRepository)
    val driveBackupScheduler: DriveBackupScheduler = DriveBackupScheduler(appContext, settingsRepository)
    val backupProgressNotifier: com.getajob.tracker.worker.BackupProgressNotifier =
        com.getajob.tracker.worker.BackupProgressNotifier(appContext)
    val applicationNotifier: ApplicationNotifier = ApplicationNotifier(appContext)
    val updateNotifier: com.getajob.tracker.worker.UpdateNotifier = com.getajob.tracker.worker.UpdateNotifier(appContext)
    val updateNotificationCoordinator: com.getajob.tracker.worker.UpdateNotificationCoordinator =
        com.getajob.tracker.worker.UpdateNotificationCoordinator(settingsRepository, updateNotifier)
    val applicationAlertScheduler: ApplicationAlertScheduler = ApplicationAlertScheduler(appContext)
    val gitHubUpdateManager: com.getajob.tracker.data.update.GitHubUpdateManager =
        com.getajob.tracker.data.update.GitHubUpdateManager(appContext)
    val appUpdateController: com.getajob.tracker.data.update.AppUpdateController =
        com.getajob.tracker.data.update.AppUpdateController.create(
            context = appContext,
            updateManager = gitHubUpdateManager,
            updateNotifier = updateNotifier,
            persistDismissedVersion = { ver -> settingsRepository.setDismissedUpdateVersion(ver) },
            lastCheckEpochProvider = { settingsRepository.getSettings().lastBackgroundUpdateCheckAt },
            recordCheckEpoch = { ts -> settingsRepository.setLastBackgroundUpdateCheckAt(ts) },
            isNetworkAvailableProvider = {
                com.getajob.tracker.data.prefs.NetworkPolicyHelper.inspectCurrentNetwork(appContext).isConnected
            },
            onNewReleaseDetected = { release ->
                updateNotificationCoordinator.notifyIfNewerAndAllowed(release, source = "foreground")
            }
        )

    val databaseProvider: suspend () -> AppDatabase = {
        AppDatabase.getInstance(appContext, cryptoManager)
    }

    val jobRepository: JobRepository = JobRepository(
        databaseProvider = databaseProvider,
        apiClient = apiClient,
        settingsRepository = settingsRepository,
        alertScheduler = applicationAlertScheduler
    )

    val portalDocumentDownloadService: PortalDocumentDownloadService = PortalDocumentDownloadService(
        jobRepository = jobRepository,
        applicantCopyClient = teletalkApplicantCopyClient,
        pendingUploadCache = pendingUploadCache
    )

    val documentUploadService: DocumentUploadService = DocumentUploadService(
        jobRepository = jobRepository,
        enqueueUploadWithPolicy = { ctx, docId, allowMobileData ->
            com.getajob.tracker.worker.DriveUploadWorker.enqueueJobDocument(ctx, docId, allowMobileData)
        },
        uploadFailureStore = uploadFailureStore,
        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
    )

    val recruitmentDeletionService: RecruitmentDeletionService = RecruitmentDeletionService(
        jobRepository = jobRepository,
        settingsRepository = settingsRepository,
        sharedCircularStore = sharedCircularStore,
        circularRuleCache = circularRuleCache,
        deleteTempFile = { path -> pendingUploadCache.deleteFile(path) }
    )

    val storageAuditService: StorageAuditService = StorageAuditService(
        filesDir = appContext.filesDir,
        cacheDir = appContext.cacheDir,
        noBackupFilesDir = appContext.noBackupFilesDir,
        codeCacheDir = appContext.codeCacheDir,
        databasesDir = appContext.getDatabasePath("get_a_job_encrypted.db").parentFile,
        sharedPrefsDir = java.io.File(appContext.applicationInfo.dataDir, "shared_prefs"),
        webViewDataDir = java.io.File(appContext.applicationInfo.dataDir, "app_webview"),
        pendingUploadCache = pendingUploadCache,
        circularPreloadManager = circularPreloadManager,
        sharedCircularStore = sharedCircularStore
    )

    /**
     * Resumes eligible pending Drive operations after successful Google Drive reconnection:
     * 1. Active `PENDING` / `PARTIAL` recruitment folder deletions (serialized via per-post lock).
     * 2. Failed job & inbox uploads that were blocked specifically by `DRIVE_DISCONNECTED` or
     *    `AUTH_EXPIRED` and still have a preserved local copy or source URI (never duplicating
     *    already-`UPLOADED` documents with a `driveFileId`).
     */
    suspend fun resumePendingDriveWorkAfterReconnect(context: Context = appContext) {
        val db = databaseProvider()
        val pendingDeletions = db.pendingDeletionDao().getActivePendingSnapshot()
            .filter { com.getajob.tracker.data.local.PendingDeletionEntity.isAutoExecutablePending(it.status) }
        for (entry in pendingDeletions) {
            val needsNet = !entry.driveFolderId.isNullOrBlank() || entry.remainingDriveFileIdsJson != "[]"
            com.getajob.tracker.worker.RecruitmentDeletionWorker.enqueue(
                context = context,
                postPrimaryId = entry.postPrimaryId,
                requiresNetwork = needsNet,
                replaceExisting = false,
                initialDelaySeconds = 15L
            )
            val outcome = com.getajob.tracker.worker.RecruitmentDeletionWorker.runCleanupForPost(
                container = this,
                postPrimaryId = entry.postPrimaryId
            )
            if (outcome == com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.COMPLETED ||
                outcome == com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
            ) {
                com.getajob.tracker.worker.RecruitmentDeletionWorker.cancel(context, entry.postPrimaryId)
            }
        }

        val allowUploadsMobile = settingsRepository.getSettings().allowUploadsOverMobileData
        val docDao = db.driveDocumentDao()
        val failedJobIds = uploadFailureStore.eligibleReconnectKeys(UploadFailureStore.JOB_PREFIX).toSet()
        val allDocs = docDao.getAllSnapshot()
        for (doc in allDocs) {
            if (doc.uploadState != com.getajob.tracker.domain.UploadState.FAILED) continue
            if (!doc.driveFileId.isNullOrBlank()) continue
            val hasSource = !doc.localTempPath.isNullOrBlank() || !doc.sourceUri.isNullOrBlank()
            if (!hasSource) continue
            val failure = uploadFailureStore.get(UploadFailureStore.jobKey(doc.id))
            if (doc.id in failedJobIds || failure == null) {
                uploadFailureStore.clear(UploadFailureStore.jobKey(doc.id))
                docDao.upsert(doc.copy(uploadState = com.getajob.tracker.domain.UploadState.QUEUED))
                com.getajob.tracker.worker.DriveUploadWorker.enqueueJobDocument(context, doc.id, allowMobileData = allowUploadsMobile)
            }
        }

        val inboxDao = db.inboxDocumentDao()
        val failedInboxIds = uploadFailureStore.eligibleReconnectKeys(UploadFailureStore.INBOX_PREFIX).toSet()
        val allInbox = inboxDao.observeAll().first()
        for (doc in allInbox) {
            if (doc.uploadState != com.getajob.tracker.domain.UploadState.FAILED) continue
            if (!doc.driveFileId.isNullOrBlank()) continue
            val hasSource = !doc.localTempPath.isNullOrBlank() || !doc.sourceUri.isNullOrBlank()
            if (!hasSource) continue
            val failure = uploadFailureStore.get(UploadFailureStore.inboxKey(doc.id))
            if (doc.id in failedInboxIds || failure == null) {
                uploadFailureStore.clear(UploadFailureStore.inboxKey(doc.id))
                inboxDao.upsert(doc.copy(uploadState = com.getajob.tracker.domain.UploadState.QUEUED))
                com.getajob.tracker.worker.DriveUploadWorker.enqueueInboxDocument(context, doc.id, allowMobileData = allowUploadsMobile)
            }
        }
    }
}
