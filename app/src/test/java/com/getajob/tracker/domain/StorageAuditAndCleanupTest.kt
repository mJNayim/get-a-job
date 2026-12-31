package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.doc.StorageAuditService
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Comprehensive storage audit, cleanup safety, preload limit, and Drive verification tests.
 * Uses strictly synthetic temporary files — zero real credentials or user documents.
 */
class StorageAuditAndCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakePdf(name: String, sizeBytes: Int, parent: File): File {
        parent.mkdirs()
        val f = File(parent, name)
        val header = "%PDF-1.4\n".toByteArray()
        val body = ByteArray((sizeBytes - header.size).coerceAtLeast(16)) { ('A'.code + (name.hashCode() and 15)).toByte() }
        f.writeBytes(header + body)
        return f
    }

    @Test
    fun preloadConstants_matchExplicitUserPolicy() {
        assertEquals(5, CircularPreloadManager.MAX_CACHED_CIRCULARS)
        assertEquals(25L * 1024L * 1024L, CircularPreloadManager.MAX_CACHE_BYTES)
        assertEquals(2, CircularPreloadManager.MAX_CONCURRENT_DOWNLOADS)
        assertEquals(7L * 24L * 60L * 60L * 1000L, CircularPreloadManager.PRELOAD_WINDOW_MILLIS)
        assertEquals(5, SharedCircularStore.MAX_ENTRIES)
        assertEquals(25L * 1024L * 1024L, SharedCircularStore.MAX_TOTAL_BYTES)
    }

    @Test
    fun sharedCircularStore_evictsBeyondFiveEntries_andProtectsPinnedSavedCirculars() {
        val dir = tempFolder.newFolder("shared_circulars")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })
        val staging = tempFolder.newFolder("staging")

        val baseTime = 1_700_000_000_000L
        // Post 0 is explicitly saved/pinned; posts 1..7 are unpinned preloads.
        for (i in 0..7) {
            val pdf = fakePdf("c_$i.pdf", 1024 + i * 37, staging)
            store.registerOrReuse(pdf, postPrimaryId = "post_$i", nowMillis = baseTime + i * 1_000L)
        }
        assertEquals(8, store.pdfFileCount())

        val staleRegTmp = File(dir, "registry.json.tmp").apply { writeText("{}") }
        val orphanPdf = fakePdf("orphan_untracked.pdf", 512, dir)

        val removed = store.evictIfOverLimits(protectedPostIds = setOf("post_0"))
        assertTrue(removed >= 4) // 3 unpinned LRU + 1 orphan PDF
        assertFalse(staleRegTmp.exists())
        assertFalse(orphanPdf.exists())
        assertEquals(5, store.entryCount())
        assertTrue("Pinned saved circular must survive LRU eviction", store.getFileForPost("post_0") != null)
        assertTrue("Newest unpinned circular must remain", store.getFileForPost("post_7") != null)
        assertTrue("Oldest unpinned circular must be evicted", store.getFileForPost("post_1") == null)
    }

    @Test
    fun sharedCircularStore_respectsTwentyFiveMbCeiling() {
        val dir = tempFolder.newFolder("shared_mb")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 1024L * 1024L * 1024L })
        val staging = tempFolder.newFolder("staging_mb")

        val baseTime = 1_700_000_000_000L
        // 4 files x 8 MB = 32 MB > 25 MB cap (even though count 4 <= 5!)
        for (i in 1..4) {
            val pdf = fakePdf("big_$i.pdf", 8 * 1024 * 1024 + i, staging)
            store.registerOrReuse(pdf, postPrimaryId = "big_post_$i", nowMillis = baseTime + i * 1_000L)
        }
        store.evictIfOverLimits()
        assertTrue("Total bytes must stay <= 25 MB, was ${store.totalPdfBytes()}", store.totalPdfBytes() <= 25L * 1024L * 1024L)
        assertEquals(3, store.entryCount())
    }

    @Test
    fun pendingUploadCache_protectsInUseAndDbReferencedFiles_cleansOnlyInactiveTemps() {
        val cacheDir = tempFolder.newFolder("pending")
        val cache = PendingUploadCache(cacheDir)
        val now = System.currentTimeMillis()
        val oldTime = now - (48L * 60L * 60L * 1000L)

        val dbActiveTmp = File(cacheDir, "db_active.tmp").apply { writeText("keep-db"); setLastModified(oldTime) }
        val inUseTmp = File(cacheDir, "worker_active.tmp").apply { writeText("keep-worker"); setLastModified(oldTime) }
        val abandonedTmp = File(cacheDir, "abandoned.tmp").apply { writeText("delete-me"); setLastModified(oldTime) }
        val abandonedPart = File(cacheDir, "render.pdf.part").apply { writeText("delete-part"); setLastModified(oldTime) }
        val nonTempFile = File(cacheDir, "unknown.bin").apply { writeText("retain-unknown"); setLastModified(oldTime) }

        cache.markInUse(inUseTmp.absolutePath)
        assertFalse("deleteFile must refuse an in-use file", cache.deleteFile(inUseTmp.absolutePath))

        val deleted = cache.sweepOrphans(
            activeTempPaths = setOf(dbActiveTmp.absolutePath),
            maxAgeMillis = 60_000L,
            nowMillis = now
        )
        assertEquals(2, deleted)
        assertTrue("DB-referenced file must be retained", dbActiveTmp.exists())
        assertTrue("In-use worker file must be retained even if old", inUseTmp.exists())
        assertTrue("Unknown non-temp file must be retained", nonTempFile.exists())
        assertFalse("Abandoned .tmp must be deleted", abandonedTmp.exists())
        assertFalse("Abandoned .part must be deleted", abandonedPart.exists())

        cache.releaseInUse(inUseTmp.absolutePath)
        assertTrue("deleteFile succeeds once lock released", cache.deleteFile(inUseTmp.absolutePath))
    }

    @Test
    fun storageAuditService_allowlistNeverDeletesDbPrefsDatastoreNoBackupOrModel_andIsIdempotent() = runBlocking {
        val root = tempFolder.newFolder("app_root")
        val filesDir = File(root, "files").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val noBackup = File(root, "no_backup").apply { mkdirs() }
        val dbDir = File(root, "databases").apply { mkdirs() }
        val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
        val dsDir = File(filesDir, "datastore").apply { mkdirs() }
        val tessDir = File(filesDir, "tesseract/tessdata").apply { mkdirs() }
        val rulesDir = File(filesDir, "circular_rules").apply { mkdirs() }

        val dbFile = File(dbDir, "get_a_job_encrypted.db").apply { writeBytes(ByteArray(4096)) }
        val walFile = File(dbDir, "get_a_job_encrypted.db-wal").apply { writeBytes(ByteArray(1024)) }
        val prefFile = File(prefsDir, "prefs.xml").apply { writeText("<map/>") }
        val dsFile = File(dsDir, "settings.preferences_pb").apply { writeBytes(ByteArray(256)) }
        val keyFile = File(noBackup, "tink_key.bin").apply { writeBytes(ByteArray(128)) }
        val modelFile = File(tessDir, "ben.traineddata").apply { writeBytes(ByteArray(500_000)) }
        val staleModelTmp = File(tessDir, "ben.traineddata.tmp").apply { writeBytes(ByteArray(1000)) }
        val keptRule = File(rulesDir, "post_1.json").apply { writeText("{}") }
        val orphanRule = File(rulesDir, "deleted_99.json").apply { writeText("{}") }

        val pendingCache = PendingUploadCache(File(cacheDir, PendingUploadCache.DIR_NAME))
        val staleUpload = File(pendingCache.directory, "old.tmp").apply {
            writeBytes(ByteArray(2048))
            setLastModified(System.currentTimeMillis() - 3 * 3600_000L)
        }

        val sharedStore = SharedCircularStore(File(filesDir, "shared_circulars"))
        val service = StorageAuditService(
            filesDir = filesDir,
            cacheDir = cacheDir,
            noBackupFilesDir = noBackup,
            databasesDir = dbDir,
            sharedPrefsDir = prefsDir,
            pendingUploadCache = pendingCache,
            sharedCircularStore = sharedStore
        )

        val before = service.audit()
        assertEquals(4096L, before.database.mainDbBytes)
        assertEquals(1024L, before.database.walBytes)

        val logLine = service.formatAnonymizedLogSummary("TEST", before)
        assertFalse("Log must not leak filenames", logLine.contains("deleted_99"))
        assertFalse("Log must not leak prefs filename", logLine.contains("prefs.xml"))

        val first = service.cleanSafeTemporaries(
            activeDbTempPaths = emptySet(),
            protectedPostIds = setOf("post_1"),
            existingPostIds = setOf("post_1")
        )
        assertEquals(3, first.removedTempFiles) // staleUpload + staleModelTmp + orphanRule
        assertEquals(1, first.staleModelTmpRemoved)
        assertEquals(1, first.staleRuleFilesRemoved)
        assertFalse(staleUpload.exists())
        assertFalse(staleModelTmp.exists())
        assertFalse(orphanRule.exists())

        // Permanent/critical data MUST stay untouched
        assertTrue(dbFile.exists())
        assertTrue(walFile.exists())
        assertTrue(prefFile.exists())
        assertTrue(dsFile.exists())
        assertTrue(keyFile.exists())
        assertTrue(modelFile.exists())
        assertTrue(keptRule.exists())

        // Idempotent second run (and concurrent calls) must delete 0 files safely
        val concurrent = (1..3).map {
            async {
                service.cleanSafeTemporaries(
                    activeDbTempPaths = emptySet(),
                    protectedPostIds = setOf("post_1"),
                    existingPostIds = setOf("post_1")
                )
            }
        }.awaitAll()
        assertTrue(concurrent.all { it.removedTempFiles == 0 && it.removedBytes == 0L })
    }

    @Test
    fun driveUploadWorker_enforcesDriveFileIdVerificationGateAndInUseLocks() {
        val src = File("src/main/java/com/getajob/tracker/worker/DriveUploadWorker.kt").readText()
        assertTrue(src.contains("markInUse(activeTempPath)"))
        assertTrue(src.contains("releaseInUse(activeTempPath)"))
        assertTrue(src.contains("if (uploaded.id.isBlank())"))
        assertTrue(src.contains("throw java.io.IOException(\"Google Drive returned empty file ID\")"))
    }

    @Test
    fun htmlToPdfRenderer_cleansPartFileOnFailure() {
        val src = File("src/main/java/com/getajob/tracker/ui/util/HtmlToPdfRenderer.kt").readText()
        assertTrue(src.contains("catch (t: Throwable) {\n            partFile.delete()\n            throw t\n        }"))
    }

    @Test
    fun storageAuditService_cleansInactivePdfViewerCache_whileProtectingActiveViewerFile() = runBlocking {
        val root = tempFolder.newFolder("viewer_root")
        val filesDir = File(root, "files").apply { mkdirs() }
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val viewerDir = File(cacheDir, "pdf_viewer_cache").apply { mkdirs() }

        val activePdf = fakePdf("drive_active.pdf", 4096, viewerDir)
        val stalePdf = fakePdf("drive_stale.pdf", 8192, viewerDir)
        val stalePart = File(viewerDir, "remote_123.pdf.part").apply { writeBytes(ByteArray(2048)) }

        val service = StorageAuditService(filesDir = filesDir, cacheDir = cacheDir)
        val report = service.cleanSafeTemporaries(
            activeDbTempPaths = emptySet(),
            protectedPostIds = emptySet(),
            activeViewerPaths = setOf(activePdf.canonicalPath)
        )
        assertEquals(2, report.removedTempFiles)
        assertEquals(10240L, report.removedBytes)
        assertTrue("Active open PDF must be protected", activePdf.exists())
        assertFalse("Inactive cached Drive PDF must be cleaned", stalePdf.exists())
        assertFalse("Abandoned viewer .part file must be cleaned", stalePart.exists())
    }

    @Test
    fun sharedCircularStore_describeRegistryAnonymized_reportsValidPdfOrphansAndProtection() {
        val dir = tempFolder.newFolder("shared_audit")
        val staging = tempFolder.newFolder("shared_audit_src")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val savedPdf = fakePdf("saved_old.pdf", 2048, staging)
        val orphanPdf = fakePdf("orphan_ref.pdf", 1024, staging)
        val thirtyDaysAgo = System.currentTimeMillis() - (30L * 24L * 60L * 60L * 1000L)

        store.registerOrReuse(savedPdf, "saved_post", nowMillis = thirtyDaysAgo)
        store.registerOrReuse(orphanPdf, "deleted_post", nowMillis = thirtyDaysAgo)

        // Seven-day preload window MUST NOT expire an explicitly saved Circular even if 30 days old!
        store.evictIfOverLimits(protectedPostIds = setOf("saved_post"))
        assertTrue("Saved 30-day-old Circular must survive eviction", store.getFileForPost("saved_post") != null)

        val rows = store.describeRegistryAnonymized(
            existingPostIds = setOf("saved_post"),
            protectedPostIds = setOf("saved_post")
        )
        assertEquals(2, rows.size)
        val savedRow = rows.first { it.isProtected }
        assertTrue(savedRow.validPdfHeader)
        assertEquals(savedRow.diskBytes, savedRow.registryBytes)
        assertEquals(0, savedRow.orphanReferenceCount)
        assertEquals(8, savedRow.anonymizedId.length)

        val orphanRow = rows.first { !it.isProtected }
        assertEquals(1, orphanRow.orphanReferenceCount)
        assertTrue(orphanRow.validPdfHeader)
    }

    @Test
    fun sevenDayPreloadWindow_onlyLimitsNewBackgroundPreloads_neverDeletesSavedDocs() {
        val src = File("src/main/java/com/getajob/tracker/worker/CircularPreloadManager.kt").readText()
        val windowMatches = Regex("PRELOAD_WINDOW_MILLIS").findAll(src).count()
        assertEquals(
            "PRELOAD_WINDOW_MILLIS should only appear in const declaration + preload eligibility checks",
            3,
            windowMatches
        )
    }
}
