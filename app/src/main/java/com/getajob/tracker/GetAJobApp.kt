package com.getajob.tracker

import android.app.Application
import com.getajob.tracker.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class GetAJobApp : Application() {

    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.scanNotifier.ensureChannel()
        container.applicationNotifier.ensureChannel()
        container.updateNotifier.ensureChannel()
        container.backupProgressNotifier.ensureChannel()
        com.getajob.tracker.worker.AppUpdateWorker.schedulePeriodicCheck(this)
        appScope.launch {
            // Ensure fresh installs and overdue devices check for updates promptly instead of waiting 6+ hours.
            runCatching {
                com.getajob.tracker.worker.AppUpdateWorker.enqueueOneTimeCheckIfDue(
                    context = this@GetAJobApp,
                    settingsRepository = container.settingsRepository
                )
            }
            // Pass H Part 8.1: avoid duplicate rescheduling on every cold launch.
            container.scanScheduler.ensureScheduledIfMissing()
            runCatching {
                container.circularPreloadManager.onAppStarted()
            }
            runCatching {
                val db = container.databaseProvider()
                val unhidCount = db.jobPostDao().clearAllDismissed()
                if (unhidCount > 0) {
                    android.util.Log.i("JobPosts", "cleared_hidden_posts=$unhidCount")
                }
                val allPosts = db.jobPostDao().getAllSnapshot()
                allPosts.forEach { post ->
                    container.applicationAlertScheduler.cancelLegacyExam3hAlert(post.postPrimaryId)
                }
                // Resume any incomplete durable Google Drive recruitment deletions immediately on cold start,
                // keeping WorkManager queued only if retryable (zero JobScheduler delay!).
                // Resume only ordinary non-restored pending Drive deletions; RESTORED_REVIEW requires explicit user confirmation!
                val pendingDeletions = db.pendingDeletionDao().getActivePendingSnapshot()
                    .filter { com.getajob.tracker.data.local.PendingDeletionEntity.isAutoExecutablePending(it.status) }
                pendingDeletions.forEach { entry ->
                    val needsNet = !entry.driveFolderId.isNullOrBlank() || entry.remainingDriveFileIdsJson != "[]"
                    com.getajob.tracker.worker.RecruitmentDeletionWorker.enqueue(
                        context = this@GetAJobApp,
                        postPrimaryId = entry.postPrimaryId,
                        requiresNetwork = needsNet,
                        replaceExisting = false,
                        initialDelaySeconds = 15L
                    )
                    appScope.launch {
                        val outcome = com.getajob.tracker.worker.RecruitmentDeletionWorker.runCleanupForPost(
                            container = container,
                            postPrimaryId = entry.postPrimaryId
                        )
                        if (outcome == com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.COMPLETED ||
                            outcome == com.getajob.tracker.worker.RecruitmentDeletionExecutor.Outcome.BLOCKED_FAILURE
                        ) {
                            com.getajob.tracker.worker.RecruitmentDeletionWorker.cancel(
                                this@GetAJobApp,
                                entry.postPrimaryId
                            )
                        }
                    }
                }
                val allDocs = db.driveDocumentDao().getAllSnapshot()
                val docPostIds = allDocs.map { it.postPrimaryId }.toSet()
                val existingPostIds = allPosts.map { it.postPrimaryId }.toSet()
                val activePostIds = allPosts
                    .filter { it.status != com.getajob.tracker.domain.ApplicationStatus.DISCOVERED }
                    .map { it.postPrimaryId }
                    .toSet() + docPostIds
                container.sharedCircularStore.updatePinnedPostIds(activePostIds)

                val docPaths = db.driveDocumentDao().getActiveTempPaths().toSet()
                val inboxPaths = db.inboxDocumentDao().getActiveTempPaths().toSet()
                val kitPaths = container.formFillKitRepository.getActiveTempPaths()
                val activeTempPaths = docPaths + inboxPaths + kitPaths

                // Read-only privacy-safe DB integrity & shared_circulars registry verification.
                val integrityOk = runCatching {
                    db.openHelper.readableDatabase.query("PRAGMA integrity_check").use { c ->
                        if (c.moveToFirst()) c.getString(0) else "empty"
                    }
                }.getOrElse { "error:${it.javaClass.simpleName}" }
                val sharedRows = container.sharedCircularStore.describeRegistryAnonymized(
                    existingPostIds = existingPostIds,
                    protectedPostIds = activePostIds
                )
                android.util.Log.i(
                    "StorageAudit",
                    "integrity=$integrityOk sharedEntries=${sharedRows.size} " +
                        sharedRows.joinToString("; ") { r ->
                            "id=${r.anonymizedId} disk=${r.diskBytes}B reg=${r.registryBytes}B " +
                                "pdfOk=${r.validPdfHeader} refs=${r.referenceCount} orphans=${r.orphanReferenceCount} " +
                                "protected=${r.isProtected}"
                        }
                )

                // Read-only privacy-safe storage audit BEFORE allowlisted cleanup.
                val readOnlyDbStats = readSqliteStorageStats(db)
                val beforeSnap = container.storageAuditService.audit(readOnlyDbStats)
                android.util.Log.i(
                    "StorageAudit",
                    container.storageAuditService.formatAnonymizedLogSummary("BEFORE", beforeSnap)
                )

                val report = container.storageAuditService.cleanSafeTemporaries(
                    activeDbTempPaths = activeTempPaths,
                    protectedPostIds = activePostIds,
                    existingPostIds = existingPostIds
                )

                // Non-destructive WAL checkpoint ONLY when WAL exceeds 2 MB; inspect busy/log/checkpointed explicitly.
                if (readOnlyDbStats.walBytes > com.getajob.tracker.data.doc.StorageAuditService.WAL_PASSIVE_CHECKPOINT_THRESHOLD_BYTES) {
                    runCatching {
                        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c ->
                            if (c.moveToFirst()) {
                                val busy = c.getInt(0)
                                val logFrames = c.getInt(1)
                                val checkpointed = c.getInt(2)
                                android.util.Log.i(
                                    "StorageAudit",
                                    "wal_checkpoint(TRUNCATE) ok=${busy == 0} busy=$busy log=$logFrames checkpointed=$checkpointed"
                                )
                            }
                        }
                    }.onFailure { err ->
                        android.util.Log.w("StorageAudit", "wal_checkpoint failed: ${err.javaClass.simpleName}")
                    }
                }

                val afterSnap = container.storageAuditService.audit(readSqliteStorageStats(db))
                android.util.Log.i(
                    "StorageAudit",
                    container.storageAuditService.formatAnonymizedLogSummary("AFTER", afterSnap) +
                        " | cleanedTemp=${report.removedTempFiles} freedBytes=${report.removedBytes} " +
                        "preloadEvicted=${report.preloadEvictedCount} sharedEvicted=${report.sharedCircularEvictedCount} " +
                        "rulesRemoved=${report.staleRuleFilesRemoved} modelTmpRemoved=${report.staleModelTmpRemoved}"
                )
                // If empty cache slots exist on cold launch, ask WorkManager to fill them on unmetered Wi-Fi.
                if (!container.circularPreloadManager.isCacheFull()) {
                    com.getajob.tracker.worker.CircularPreloadWorker.enqueue(
                        context = this@GetAJobApp,
                        triggerSource = com.getajob.tracker.worker.CircularPreloadWorker.SOURCE_APP_START
                    )
                }
            }
        }
    }

    private fun readSqliteStorageStats(
        db: com.getajob.tracker.data.local.AppDatabase
    ): com.getajob.tracker.data.doc.DatabaseStorageStats {
        val base = container.storageAuditService.measureDatabaseFiles()
        return runCatching {
            val sqlDb = db.openHelper.readableDatabase
            val pageCount = sqlDb.query("PRAGMA page_count").use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val pageSize = sqlDb.query("PRAGMA page_size").use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val freePages = sqlDb.query("PRAGMA freelist_count").use { if (it.moveToFirst()) it.getLong(0) else 0L }
            base.copy(pageCount = pageCount, pageSize = pageSize, freePages = freePages)
        }.getOrDefault(base)
    }
}
