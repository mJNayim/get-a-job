package com.getajob.tracker.data.doc

import com.getajob.tracker.data.local.DailyDigestEntity
import com.getajob.tracker.data.local.DriveDocumentEntity
import com.getajob.tracker.data.local.InboxDocumentEntity
import com.getajob.tracker.data.local.JobCredentialEntity
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.local.PendingDeletionEntity
import com.getajob.tracker.data.local.ScanLogEntity
import com.getajob.tracker.domain.CompleteBackupPayload
import com.getajob.tracker.worker.PendingUploadCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Verifies document zero-local invariants (Part 5), WebView/backup isolation (Part 6),
 * and PDF Viewer large-font strip contract (Part 7).
 */
class DocumentAndWebViewLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun roomEntities_containZeroBinaryBlobColumns() {
        val entities = listOf(
            JobPostEntity::class.java,
            JobCredentialEntity::class.java,
            DriveDocumentEntity::class.java,
            InboxDocumentEntity::class.java,
            ScanLogEntity::class.java,
            DailyDigestEntity::class.java,
            PendingDeletionEntity::class.java
        )
        for (entity in entities) {
            for (field in entity.declaredFields) {
                assertFalse(
                    "Entity ${entity.simpleName}.${field.name} must NOT store binary BLOB data",
                    field.type == ByteArray::class.java || field.type.name.contains("Blob")
                )
            }
        }
    }

    @Test
    fun cleanSafeTemporaries_removesEphemeralViewerAndOrphanStaging_preservesActiveAndShared() = runBlocking {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val viewerDir = File(cacheDir, "pdf_viewer_cache").apply { mkdirs() }
        val pendingDir = File(cacheDir, PendingUploadCache.DIR_NAME).apply { mkdirs() }
        val sharedDir = File(filesDir, "shared_circulars").apply { mkdirs() }

        val staleViewerPdf = File(viewerDir, "drive_stale.pdf").apply { writeText("%PDF-1.4 stale") }
        val activeViewerPdf = File(viewerDir, "drive_active.pdf").apply { writeText("%PDF-1.4 active") }
        val orphanStaging = File(pendingDir, "orphan.tmp").apply {
            writeText("%PDF-1.4 orphan")
            setLastModified(System.currentTimeMillis() - 10_000L)
        }
        val activeStaging = File(pendingDir, "active.tmp").apply {
            writeText("%PDF-1.4 active")
            setLastModified(System.currentTimeMillis() - 10_000L)
        }
        val sharedCircular = File(sharedDir, "kept.pdf").apply { writeText("%PDF-1.4 shared") }

        val cache = PendingUploadCache(pendingDir)
        val audit = StorageAuditService(
            filesDir = filesDir,
            cacheDir = cacheDir,
            pendingUploadCache = cache
        )
        audit.cleanSafeTemporaries(
            activeDbTempPaths = setOf(activeStaging.canonicalPath),
            protectedPostIds = emptySet(),
            activeViewerPaths = setOf(activeViewerPdf.canonicalPath),
            minOrphanAgeMillis = 0L
        )

        assertFalse("Unreferenced viewer PDF must be cleaned", staleViewerPdf.exists())
        assertTrue("Active open viewer PDF must be preserved", activeViewerPdf.exists())
        assertFalse("Orphan staging temp file must be deleted", orphanStaging.exists())
        assertTrue("Referenced active staging temp file must be preserved", activeStaging.exists())
        assertTrue("Shared circular PDF must be preserved", sharedCircular.exists())
    }

    @Test
    fun webViewHardening_andBackupExclusion_verified() {
        val rendererSrc = File("src/main/java/com/getajob/tracker/ui/util/HtmlToPdfRenderer.kt").readText()
        assertTrue(rendererSrc.contains("allowFileAccess = false"))
        assertTrue(rendererSrc.contains("allowContentAccess = false"))
        assertTrue(rendererSrc.contains("domStorageEnabled = false"))
        assertTrue(rendererSrc.contains("MIXED_CONTENT_NEVER_ALLOW"))
        assertTrue(rendererSrc.contains("removeSessionCookies"))
        assertTrue(rendererSrc.contains("webView.destroy()"))

        val manifestSrc = File("src/main/AndroidManifest.xml").readText()
        assertTrue("AndroidManifest must keep allowBackup=false", manifestSrc.contains("android:allowBackup=\"false\""))

        val payloadFields = CompleteBackupPayload::class.java.declaredFields.map { it.name.lowercase() }
        assertFalse(payloadFields.any { it.contains("webview") || it.contains("workdb") || it.contains("cache") })
    }

    @Test
    fun pdfViewerDetectedLabel_supportsTwoLines_withoutTruncatingAction() {
        val viewerSrc = File("src/main/java/com/getajob/tracker/ui/pdf/PdfViewerScreen.kt").readText()
            .replace("\r\n", "\n")
        val labelBlockStart = viewerSrc.indexOf("text = barLabel")
        assertTrue(labelBlockStart > 0)
        val labelBlock = viewerSrc.substring(labelBlockStart, (labelBlockStart + 500).coerceAtMost(viewerSrc.length))
        assertTrue("Detected bar label must allow 2 lines at 1.3x font scale", labelBlock.contains("maxLines = 2"))
        val actionPattern = Regex("""text\s*=\s*"Go to restriction",\s*maxLines\s*=\s*1,\s*softWrap\s*=\s*false""")
        assertTrue("Go to restriction action must remain single-line", actionPattern.containsMatchIn(viewerSrc))
    }
}
