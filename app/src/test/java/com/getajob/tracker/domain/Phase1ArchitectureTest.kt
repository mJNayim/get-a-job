package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.remote.ApplicantCopyDownloadState
import com.getajob.tracker.data.remote.PortalDocumentDownloadService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

class Phase1ArchitectureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sharedCircularStore_evictsOldestUnpinned_honorsTouchOrder() {
        val dir = tempFolder.newFolder("shared_lru")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val src1 = tempFolder.newFile("c1.pdf").apply { writeBytes("%PDF-1.4\nONE".toByteArray()) }
        val src2 = tempFolder.newFile("c2.pdf").apply { writeBytes("%PDF-1.4\nTWO".toByteArray()) }
        val src3 = tempFolder.newFile("c3.pdf").apply { writeBytes("%PDF-1.4\nTHREE".toByteArray()) }
        val src4 = tempFolder.newFile("c4.pdf").apply { writeBytes("%PDF-1.4\nFOUR".toByteArray()) }

        store.registerOrReuse(src1, "post1", nowMillis = 100_000L)
        store.registerOrReuse(src2, "post2", nowMillis = 200_000L)
        store.registerOrReuse(src3, "post3", nowMillis = 300_000L)
        store.registerOrReuse(src4, "post4", nowMillis = 400_000L)

        // Touch post1 beyond the 60s debounce so it becomes the MOST recently accessed.
        assertNotNull(store.getFileForPost("post1", nowMillis = 500_000L))

        val removed = store.evictIfOverLimits(maxEntries = 2, maxTotalBytes = 10_000L)
        assertEquals(2, removed)
        assertEquals(2, store.entryCount())
        assertNotNull(store.getFileForPost("post1", nowMillis = 510_000L))
        assertNotNull(store.getFileForPost("post4", nowMillis = 510_000L))
        assertNull(store.getFileForPost("post2", nowMillis = 510_000L))
        assertNull(store.getFileForPost("post3", nowMillis = 510_000L))
    }

    @Test
    fun sharedCircularStore_protectsPinnedEntries_andSweepsOrphanPdfs() {
        val dir = tempFolder.newFolder("shared_pinned")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val src1 = tempFolder.newFile("p1.pdf").apply { writeBytes("%PDF-1.4\nPINNED".toByteArray()) }
        val src2 = tempFolder.newFile("p2.pdf").apply { writeBytes("%PDF-1.4\nOLD_TEMP".toByteArray()) }
        val src3 = tempFolder.newFile("p3.pdf").apply { writeBytes("%PDF-1.4\nNEW_TEMP".toByteArray()) }

        store.registerOrReuse(src1, "saved-post-1", nowMillis = 100_000L)
        store.registerOrReuse(src2, "discovered-2", nowMillis = 200_000L)
        store.registerOrReuse(src3, "discovered-3", nowMillis = 300_000L)

        val orphan = File(dir, "untracked_orphan.pdf").apply { writeBytes("%PDF-1.4\nORPHAN".toByteArray()) }
        assertTrue(orphan.exists())

        store.updatePinnedPostIds(setOf("saved-post-1"))
        val removed = store.evictIfOverLimits(maxEntries = 1, maxTotalBytes = 10_000L)
        assertEquals(3, removed) // orphan + discovered-2 + discovered-3
        assertFalse(orphan.exists())
        assertEquals(1, store.entryCount())
        assertNotNull(store.getFileForPost("saved-post-1"))
    }

    @Test
    fun sharedCircularStore_enforcesByteLimit_andUpdatesReactiveReportsFlow() {
        val dir = tempFolder.newFolder("shared_bytes")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val f1 = tempFolder.newFile("b1.pdf").apply { writeBytes(ByteArray(200) { 1 }) }
        val f2 = tempFolder.newFile("b2.pdf").apply { writeBytes(ByteArray(200) { 2 }) }
        val f3 = tempFolder.newFile("b3.pdf").apply { writeBytes(ByteArray(200) { 3 }) }

        val e1 = store.registerOrReuse(f1, "p1", nowMillis = 10_000L)
        store.registerOrReuse(f2, "p2", nowMillis = 20_000L)
        val e3 = store.registerOrReuse(f3, "p3", nowMillis = 30_000L)

        val report = CircularRuleDetectionReport(
            status = RuleDetectionStatus.NO_MATCH,
            matches = emptyList(),
            multiAppPolicy = MultiAppPolicy.NOT_VERIFIED
        )
        store.saveOcrReportForHash(e3.sha256, report, nowMillis = 31_000L)
        assertEquals(report, store.reportsByPostId.value["p3"])

        store.evictIfOverLimits(maxEntries = 10, maxTotalBytes = 420L)
        assertTrue(store.totalPdfBytes() <= 420L)
        assertNull(store.getEntryForHash(e1.sha256))
        assertNotNull(store.reportsByPostId.value["p3"])

        assertTrue(store.removeReference("p3"))
        assertNull(store.reportsByPostId.value["p3"])
    }

    @Test
    fun portalDownloadService_dhakaYearMonthAndFailureMessages() {
        // 2026-12-31T20:00:00Z is 2027-01-01T02:00:00+06:00 in Asia/Dhaka!
        val instant = Instant.parse("2026-12-31T20:00:00Z").toEpochMilli()
        assertEquals(202701, PortalDocumentDownloadService.extractDhakaYearMonth(instant))
        assertNull(PortalDocumentDownloadService.extractDhakaYearMonth(null))
        assertNull(PortalDocumentDownloadService.extractDhakaYearMonth(0L))

        val states = listOf(
            ApplicantCopyDownloadState.CredentialsMissing,
            ApplicantCopyDownloadState.AmbiguousCredentials("Ambiguous"),
            ApplicantCopyDownloadState.LoginFailed("Bad login"),
            ApplicantCopyDownloadState.UserActionRequired("Verify captcha", "https://example.com"),
            ApplicantCopyDownloadState.UnsupportedPortal(browserUrl = null, message = "Unsupported"),
            ApplicantCopyDownloadState.NotAvailable("Not published"),
            ApplicantCopyDownloadState.PortalUnavailable("Down"),
            ApplicantCopyDownloadState.NetworkError("Timeout"),
            ApplicantCopyDownloadState.UnexpectedResponse("Bad HTML"),
            ApplicantCopyDownloadState.Failed("Oops")
        )
        states.forEach { st ->
            assertTrue(
                "Expected non-blank message for $st",
                PortalDocumentDownloadService.formatFailureMessage(st, "Admit Card").isNotBlank()
            )
        }
        assertTrue(
            PortalDocumentDownloadService.formatFailureMessage(
                ApplicantCopyDownloadState.CredentialsMissing,
                "Admit Card"
            ).contains("Admit Card")
        )
    }

    @Test
    fun phase1Contracts_unifiedServicesAndHygieneFixesAreWired() {
        val docsVm = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsViewModel.kt").readText()
        val detailVm = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailViewModel.kt").readText()
        val pdfVm = File("src/main/java/com/getajob/tracker/ui/pdf/PdfViewerViewModel.kt").readText()
        val docWorker = File("src/main/java/com/getajob/tracker/worker/DocumentProcessingWorker.kt").readText()
        val ocrWorker = File("src/main/java/com/getajob/tracker/worker/CircularOcrWorker.kt").readText()
        val extractor = File("src/main/java/com/getajob/tracker/data/doc/PdfTextExtractor.kt").readText()
        val docsScreen = File("src/main/java/com/getajob/tracker/ui/docs/DocumentsScreen.kt").readText()

        assertTrue(docsVm.contains("portalDownloadService.downloadAndPersist("))
        assertTrue(detailVm.contains("portalDownloadService.downloadAndPersist("))
        assertFalse(docsVm.contains("HtmlToPdfRenderer.renderToPdf("))
        assertFalse(detailVm.contains("HtmlToPdfRenderer.renderToPdf("))

        assertTrue(docsVm.contains("documentTextPipeline.extractForImport("))
        assertTrue(docWorker.contains("documentTextPipeline.extractForImport("))
        assertTrue(ocrWorker.contains("app.container.documentTextPipeline"))
        assertTrue(ocrWorker.contains("pipeline.extractBengaliCircular("))
        assertTrue(pdfVm.contains("documentTextPipeline.extractSearchablePages("))
        assertFalse("Stale OCR download string must be removed", pdfVm.contains("Downloading Bengali OCR model (~3 MB)"))

        assertFalse("OCR log must not include arbitrary exception message text", extractor.contains("msg=\${msg.take(120)}"))
        assertFalse("Stale FLAG_SECURE comment must be removed", docsScreen.contains("(masked, FLAG_SECURE)"))
    }
}
