package com.getajob.tracker.data.doc

import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

enum class StorageRetentionClass {
    PERMANENT_APP_DATA,
    EXPLICITLY_SAVED_OFFLINE,
    SHARED_PRELOAD_CIRCULAR,
    TEMPORARY_PRELOAD,
    UPLOAD_STAGING,
    OCR_MODEL_ASSET,
    DERIVED_CACHE,
    WEBVIEW_DATA,
    WEBVIEW_CACHE,
    CODE_CACHE,
    KEYSTORE_OR_NO_BACKUP
}

data class DirectoryStorageStats(
    val logicalName: String,
    val retentionClass: StorageRetentionClass,
    val bytes: Long,
    val fileCount: Int,
    val largestFileBytes: Long
)

data class DatabaseStorageStats(
    val mainDbBytes: Long,
    val walBytes: Long,
    val shmBytes: Long,
    val journalBytes: Long,
    val pageCount: Long = 0L,
    val pageSize: Long = 0L,
    val freePages: Long = 0L
) {
    val totalBytes: Long get() = mainDbBytes + walBytes + shmBytes + journalBytes
}

data class StorageAuditSnapshot(
    val directories: List<DirectoryStorageStats>,
    val database: DatabaseStorageStats,
    val totalFilesDirBytes: Long,
    val totalCacheDirBytes: Long,
    val totalNoBackupDirBytes: Long,
    val totalCodeCacheDirBytes: Long
)

data class StorageCleanupReport(
    val removedTempFiles: Int,
    val removedBytes: Long,
    val preloadEvictedCount: Int,
    val sharedCircularEvictedCount: Int,
    val staleRuleFilesRemoved: Int,
    val staleModelTmpRemoved: Int
)

/**
 * Centralized, privacy-safe storage audit & allowlisted temporary cleanup service.
 *
 * Strict invariants:
 * - Never deletes `databases/`, `shared_prefs/`, `filesDir/datastore/`, `noBackupFilesDir/`,
 *   `ben.traineddata`, credentials, explicitly saved offline documents, or Drive/SAF originals.
 * - Never logs personal filenames, credentials, SMS content, emails, or document text —
 *   strictly logical directory names, byte counts, file counts, and retention classifications.
 * - Never uses file age alone to justify deletion: staging cleanup checks BOTH DB references
 *   AND in-process active worker locks.
 * - Safe, mutex-guarded, and idempotent.
 */
class StorageAuditService(
    private val filesDir: File,
    private val cacheDir: File,
    private val noBackupFilesDir: File? = null,
    private val codeCacheDir: File? = null,
    private val databasesDir: File? = null,
    private val sharedPrefsDir: File? = null,
    private val webViewDataDir: File? = null,
    private val dbName: String = "get_a_job_encrypted.db",
    private val pendingUploadCache: PendingUploadCache? = null,
    private val circularPreloadManager: CircularPreloadManager? = null,
    private val sharedCircularStore: SharedCircularStore? = null
) {
    private val cleanupMutex = Mutex()

    fun audit(dbStatsOverride: DatabaseStorageStats? = null): StorageAuditSnapshot {
        val dbStats = dbStatsOverride ?: measureDatabaseFiles()
        val entries = buildList {
            // Enumerate all top-level subdirectories in filesDir, cacheDir, and noBackupFilesDir
            // (strictly directory names + aggregate bytes/counts — never personal filenames!).
            filesDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { sub ->
                val cls = when (sub.name) {
                    "shared_circulars" -> StorageRetentionClass.SHARED_PRELOAD_CIRCULAR
                    "tesseract" -> StorageRetentionClass.OCR_MODEL_ASSET
                    "circular_rules" -> StorageRetentionClass.DERIVED_CACHE
                    "datastore" -> StorageRetentionClass.PERMANENT_APP_DATA
                    else -> StorageRetentionClass.PERMANENT_APP_DATA
                }
                add(measureDir("files/${sub.name}", sub, cls))
            }
            val filesRootLoose = filesDir.listFiles()?.filter { it.isFile }.orEmpty()
            if (filesRootLoose.isNotEmpty()) {
                add(
                    DirectoryStorageStats(
                        logicalName = "files/(root_files)",
                        retentionClass = StorageRetentionClass.PERMANENT_APP_DATA,
                        bytes = filesRootLoose.sumOf { it.length() },
                        fileCount = filesRootLoose.size,
                        largestFileBytes = filesRootLoose.maxOfOrNull { it.length() } ?: 0L
                    )
                )
            }
            cacheDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { sub ->
                val cls = when (sub.name) {
                    CircularPreloadManager.CACHE_DIR_NAME -> StorageRetentionClass.TEMPORARY_PRELOAD
                    PendingUploadCache.DIR_NAME -> StorageRetentionClass.UPLOAD_STAGING
                    "WebView" -> StorageRetentionClass.WEBVIEW_CACHE
                    com.getajob.tracker.ui.pdf.PdfViewerViewModel.VIEWER_CACHE_DIR -> StorageRetentionClass.DERIVED_CACHE
                    else -> StorageRetentionClass.DERIVED_CACHE
                }
                add(measureDir("cache/${sub.name}", sub, cls))
            }
            val cacheRootLoose = cacheDir.listFiles()?.filter { it.isFile }.orEmpty()
            if (cacheRootLoose.isNotEmpty()) {
                add(
                    DirectoryStorageStats(
                        logicalName = "cache/(root_files)",
                        retentionClass = StorageRetentionClass.DERIVED_CACHE,
                        bytes = cacheRootLoose.sumOf { it.length() },
                        fileCount = cacheRootLoose.size,
                        largestFileBytes = cacheRootLoose.maxOfOrNull { it.length() } ?: 0L
                    )
                )
            }
            webViewDataDir?.let { add(measureDir("app_webview", it, StorageRetentionClass.WEBVIEW_DATA)) }
            sharedPrefsDir?.let { add(measureDir("shared_prefs", it, StorageRetentionClass.PERMANENT_APP_DATA)) }
            noBackupFilesDir?.let { nb ->
                add(measureDir("no_backup", nb, StorageRetentionClass.KEYSTORE_OR_NO_BACKUP))
                nb.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { sub ->
                    add(measureDir("no_backup/${sub.name}", sub, StorageRetentionClass.KEYSTORE_OR_NO_BACKUP))
                }
            }
            codeCacheDir?.let { add(measureDir("code_cache", it, StorageRetentionClass.CODE_CACHE)) }
        }
        return StorageAuditSnapshot(
            directories = entries,
            database = dbStats,
            totalFilesDirBytes = sumRecursiveBytes(filesDir),
            totalCacheDirBytes = sumRecursiveBytes(cacheDir),
            totalNoBackupDirBytes = noBackupFilesDir?.let(::sumRecursiveBytes) ?: 0L,
            totalCodeCacheDirBytes = codeCacheDir?.let(::sumRecursiveBytes) ?: 0L
        )
    }

    /**
     * Runs allowlisted, idempotent cleanup across eligible temporary locations ONLY.
     *
     * @param activeDbTempPaths staging paths currently referenced by Room (`drive_documents`, `inbox_documents`) or `FormFillKit`
     * @param protectedPostIds posts whose cached Circular PDFs must NEVER be evicted (non-DISCOVERED + document-linked posts)
     * @param existingPostIds current DB post IDs used to prune orphaned `circular_rules/<postId>.json` when non-null and non-empty
     * @param minOrphanAgeMillis optional grace window for inactive staging files (`0L` deletes inactive `.tmp`/`.part` immediately once unreferenced and not in use)
     */
    suspend fun cleanSafeTemporaries(
        activeDbTempPaths: Set<String>,
        protectedPostIds: Set<String>,
        existingPostIds: Set<String>? = null,
        activeViewerPaths: Set<String> = com.getajob.tracker.ui.pdf.PdfViewerViewModel.activeViewerCanonicalPaths(),
        minOrphanAgeMillis: Long = DEFAULT_INACTIVE_GRACE_MILLIS
    ): StorageCleanupReport = cleanupMutex.withLock {
        var removedTempFiles = 0
        var removedBytes = 0L

        // 0. Clean ephemeral `cache/pdf_viewer_cache` files that are NOT currently open in PdfViewerViewModel.
        //    (Zero DB rows, zero saved offline documents, zero Drive originals — pure display cache!)
        val viewerCacheDir = File(cacheDir, com.getajob.tracker.ui.pdf.PdfViewerViewModel.VIEWER_CACHE_DIR)
        if (viewerCacheDir.exists() && viewerCacheDir.isDirectory) {
            viewerCacheDir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val isViewerTemp = f.name.endsWith(".pdf") || f.name.endsWith(".part")
                if (!isViewerTemp) return@forEach
                val canonical = runCatching { f.canonicalPath }.getOrNull() ?: return@forEach
                if (canonical !in activeViewerPaths) {
                    val sz = f.length()
                    if (f.delete()) {
                        removedTempFiles++
                        removedBytes += sz
                    }
                }
            }
        }

        // 1. Clean ONLY inactive upload staging files (.tmp / .part) not referenced by DB and not actively in use.
        pendingUploadCache?.let { cache ->
            val before = measureDir("pending", cache.directory, StorageRetentionClass.UPLOAD_STAGING)
            removedTempFiles += cache.sweepOrphans(
                activeTempPaths = activeDbTempPaths,
                maxAgeMillis = minOrphanAgeMillis
            )
            val afterBytes = cache.totalSizeBytes()
            removedBytes += (before.bytes - afterBytes).coerceAtLeast(0L)
        }

        // 2. Enforce strict preload limits (<= 5 PDFs, <= 25 MB) and clean abandoned .part / empty dirs.
        val preloadBefore = sumRecursiveBytes(File(cacheDir, CircularPreloadManager.CACHE_DIR_NAME))
        val preloadEvicted = circularPreloadManager?.evictIfOverLimits() ?: 0
        val preloadAfter = sumRecursiveBytes(File(cacheDir, CircularPreloadManager.CACHE_DIR_NAME))
        removedBytes += (preloadBefore - preloadAfter).coerceAtLeast(0L)

        // 3. Enforce strict shared circular limits (<= 5 PDFs, <= 25 MB) protecting saved/applied/doc-linked posts.
        val sharedBefore = sumRecursiveBytes(File(filesDir, "shared_circulars"))
        val sharedEvicted = sharedCircularStore?.evictIfOverLimits(
            maxEntries = SharedCircularStore.MAX_ENTRIES,
            maxTotalBytes = SharedCircularStore.MAX_TOTAL_BYTES,
            protectedPostIds = protectedPostIds
        ) ?: 0
        val sharedAfter = sumRecursiveBytes(File(filesDir, "shared_circulars"))
        removedBytes += (sharedBefore - sharedAfter).coerceAtLeast(0L)

        // 4. Remove abandoned `ben.traineddata.tmp` ONLY when `ben.traineddata` itself is complete & valid.
        var staleModelTmpRemoved = 0
        val tessDataDir = File(filesDir, "tesseract/tessdata")
        val modelFile = File(tessDataDir, "ben.traineddata")
        val modelTmp = File(tessDataDir, "ben.traineddata.tmp")
        if (modelTmp.exists() && modelTmp.isFile && modelFile.exists() && modelFile.length() >= 400_000L) {
            val sz = modelTmp.length()
            if (modelTmp.delete()) {
                staleModelTmpRemoved++
                removedTempFiles++
                removedBytes += sz
            }
        }

        // 5. Remove orphaned `circular_rules/<postId>.json` ONLY when `existingPostIds` is explicitly supplied & non-empty.
        var staleRuleFilesRemoved = 0
        if (!existingPostIds.isNullOrEmpty()) {
            val rulesDir = File(filesDir, "circular_rules")
            val safeExisting = existingPostIds.map {
                it.replace(Regex("""[^A-Za-z0-9_\-]"""), "_").take(48).ifEmpty { "post" }
            }.toSet()
            rulesDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".json")) {
                    val key = f.name.removeSuffix(".json")
                    if (key !in safeExisting) {
                        val sz = f.length()
                        if (f.delete()) {
                            staleRuleFilesRemoved++
                            removedTempFiles++
                            removedBytes += sz
                        }
                    }
                }
            }
        }

        StorageCleanupReport(
            removedTempFiles = removedTempFiles,
            removedBytes = removedBytes,
            preloadEvictedCount = preloadEvicted,
            sharedCircularEvictedCount = sharedEvicted,
            staleRuleFilesRemoved = staleRuleFilesRemoved,
            staleModelTmpRemoved = staleModelTmpRemoved
        )
    }

    /** Formats a privacy-safe single-line log summary containing strictly aggregate numbers. */
    fun formatAnonymizedLogSummary(label: String, snapshot: StorageAuditSnapshot): String {
        val parts = snapshot.directories.joinToString(", ") {
            "${it.logicalName}=${it.bytes}B(${it.fileCount})"
        }
        val db = snapshot.database
        return "[$label] files=${snapshot.totalFilesDirBytes}B cache=${snapshot.totalCacheDirBytes}B " +
            "noBackup=${snapshot.totalNoBackupDirBytes}B codeCache=${snapshot.totalCodeCacheDirBytes}B " +
            "db=${db.mainDbBytes}B wal=${db.walBytes}B shm=${db.shmBytes}B journal=${db.journalBytes}B " +
            "pages=${db.pageCount} freePages=${db.freePages} pageSize=${db.pageSize} | $parts"
    }

    fun measureDatabaseFiles(): DatabaseStorageStats {
        val dir = databasesDir ?: return DatabaseStorageStats(0L, 0L, 0L, 0L)
        return DatabaseStorageStats(
            mainDbBytes = File(dir, dbName).takeIf { it.isFile }?.length() ?: 0L,
            walBytes = File(dir, "$dbName-wal").takeIf { it.isFile }?.length() ?: 0L,
            shmBytes = File(dir, "$dbName-shm").takeIf { it.isFile }?.length() ?: 0L,
            journalBytes = File(dir, "$dbName-journal").takeIf { it.isFile }?.length() ?: 0L
        )
    }

    private fun measureDir(
        logicalName: String,
        dir: File,
        retentionClass: StorageRetentionClass
    ): DirectoryStorageStats {
        if (!dir.exists()) {
            return DirectoryStorageStats(logicalName, retentionClass, 0L, 0, 0L)
        }
        var total = 0L
        var count = 0
        var largest = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) {
                val len = f.length()
                total += len
                count++
                if (len > largest) largest = len
            }
        }
        return DirectoryStorageStats(logicalName, retentionClass, total, count, largest)
    }

    private fun sumRecursiveBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) total += f.length()
        }
        return total
    }

    companion object {
        const val DEFAULT_INACTIVE_GRACE_MILLIS = 60L * 60L * 1000L // 1 hour safety margin for unreferenced non-active temp files
        const val WAL_PASSIVE_CHECKPOINT_THRESHOLD_BYTES = 2L * 1024L * 1024L // 2 MB
    }
}
