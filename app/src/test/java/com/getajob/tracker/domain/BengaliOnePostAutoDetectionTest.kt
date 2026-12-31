package com.getajob.tracker.domain

import android.content.Context
import android.content.ContextWrapper
import androidx.work.NetworkType
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.worker.CircularOcrWorker
import com.getajob.tracker.worker.CircularPreloadManager
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive verification suite for Part 2 (Automatic Bengali One-Post Restriction Detection).
 * Covers exact phrase matching, OCR variations, insufficient-text guard, sibling dedup,
 * content fingerprint invalidation, cache-HIT OCR scheduling, retry states, and WorkManager config.
 */
class BengaliOnePostAutoDetectionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun validPdf(dir: File, name: String, tag: String): File {
        dir.mkdirs()
        return File(dir, name).apply {
            writeBytes(("%PDF-1.4\n% $tag\n" + "0".repeat(256)).toByteArray(Charsets.UTF_8))
        }
    }

    private fun buildManagerWithStore(
        store: SharedCircularStore,
        ocrAction: (String, String) -> Unit
    ): CircularPreloadManager {
        val ctx: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val f = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val settings = (f.get(null) as Unsafe).allocateInstance(SettingsRepository::class.java) as SettingsRepository
        return CircularPreloadManager(
            context = ctx,
            httpClient = OkHttpClient(),
            settingsRepository = settings,
            baseDir = tempFolder.newFolder("preload_${System.nanoTime()}"),
            wifiChecker = { true },
            sharedCircularStore = store,
            ocrEnqueueAction = ocrAction
        )
    }

    @Test
    fun exactPhrase_punctuation_lineBreak_whitespace_laterPage_allDetected() {
        val target = "একাধিক পদে আবেদন করা যাবে না"

        // 1. Exact
        val exact = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to "সতর্কতা: $target"), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.DETECTED, exact.status)
        assertEquals(MultiAppPolicy.PROHIBITED, exact.multiAppPolicy)
        assertEquals("Restriction detected.", exact.displayLabel)

        // 2. Punctuation
        val punct = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to "বিশেষ দ্রষ্টব্য: একাধিক পদে, আবেদন করা যাবে না।"), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.DETECTED, punct.status)

        // 3. Split across lines
        val split = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to "নিয়মাবলী:\nএকাধিক পদে\nআবেদন করা\nযাবে না।"), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.DETECTED, split.status)

        // 4. Extra OCR whitespace
        val ws = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to "একাধিক    পদে\tআবেদন   করা   যাবে   না"), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.DETECTED, ws.status)

        // 5. Later page
        val later = CircularRuleDetector.detectOnePostRuleStrict(
            listOf(
                1 to "সরকারি নিয়োগ বিজ্ঞপ্তি প্রকাশিত হয়েছে। পদের সংখ্যা বিশটি। আবেদন অনলাইনে জমা দিতে হবে।",
                2 to "আবেদন ফি জমা দেওয়ার নিয়মাবলী এবং প্রয়োজনীয় কাগজপত্র সংযুক্ত করতে হবে।",
                3 to "গুরুত্বপূর্ণ নির্দেশনা: $target।"
            ),
            ocrAvailable = true
        )
        assertEquals(RuleDetectionStatus.DETECTED, later.status)
        assertEquals(3, later.primaryMultiAppWarning?.pageNumber)
    }

    @Test
    fun richBengaliWithoutPhrase_isNoMatch_whileEmptyOrInsufficientOrFailedNeverBecomesNoMatch() {
        // Sufficient Bengali text, phrase absent -> NO_MATCH ("No restriction detected.")
        val richAbsent = "বাংলাদেশ সরকারি নিয়োগ বিজ্ঞপ্তি প্রকাশিত হয়েছে। সকল যোগ্য প্রার্থী অনলাইনের মাধ্যমে নির্ধারিত তারিখের মধ্যে আবেদন করতে পারবেন। বিস্তারিত তথ্য ওয়েবসাইটে পাওয়া যাবে।"
        val negative = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to richAbsent), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.NO_MATCH, negative.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, negative.multiAppPolicy)
        assertTrue(negative.isSuccessState)
        assertFalse(negative.isRetryable)
        assertEquals("No restriction detected.", negative.displayLabel)

        // Empty OCR output -> RETRY_ELIGIBLE (NEVER NO_MATCH!)
        val empty = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to "   "), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.RETRY_ELIGIBLE, empty.status)
        assertTrue(empty.isRetryable)
        assertEquals("Unable to verify.", empty.displayLabel)

        // Insufficient Bengali text -> RETRY_ELIGIBLE (NEVER NO_MATCH!)
        val insufficient = CircularRuleDetector.detectOnePostRuleStrict(listOf(1 to "12345 67890 কখগ"), ocrAvailable = true)
        assertEquals(RuleDetectionStatus.RETRY_ELIGIBLE, insufficient.status)
        assertTrue(insufficient.isRetryable)

        // OCR failure -> OCR_FAILED (NEVER NO_MATCH!)
        val failed = CircularRuleDetector.detectOnePostRuleStrict(emptyList(), ocrAvailable = true, ocrFailed = true)
        assertEquals(RuleDetectionStatus.OCR_FAILED, failed.status)
        assertTrue(failed.isRetryable)
        assertEquals("Unable to verify.", failed.displayLabel)

        // OCR unavailable -> OCR_UNAVAILABLE (NEVER NO_MATCH!)
        val unavail = CircularRuleDetector.detectOnePostRuleStrict(emptyList(), ocrAvailable = false)
        assertEquals(RuleDetectionStatus.OCR_UNAVAILABLE, unavail.status)
        assertTrue(unavail.isRetryable)
    }

    @Test
    fun cacheHitSchedulesMissingOrRetryableOcr_andSkipsCompletedValidReport() = runBlocking {
        val sharedDir = tempFolder.newFolder("shared_ocr")
        val srcDir = tempFolder.newFolder("src_ocr")
        val store = SharedCircularStore(sharedDir, freeDiskBytesProvider = { 500L * 1024L * 1024L })
        val enqueued = AtomicInteger(0)
        val manager = buildManagerWithStore(store) { _, _ -> enqueued.incrementAndGet() }

        val pdf = validPdf(srcDir, "old_cached.pdf", "OLD-UNCACHED-OCR")
        val entry = store.registerOrReuse(pdf, "p1", "https://alljobs.test/old.pdf", circularId = "adv-ocr-1")

        // 1. Older cached Circular with ocrReport == null -> cache HIT MUST schedule OCR!
        val hit1 = manager.resolveCircular("p1", "https://alljobs.test/old.pdf", "adv-ocr-1", isUserInitiated = true)
        assertNotNull(hit1)
        assertTrue(hit1!!.second)
        assertEquals(1, enqueued.get())
        assertEquals(RuleDetectionStatus.PENDING, store.getEntryForHash(entry.sha256)!!.ocrReport?.status)

        // 2. Previous failed analysis -> cache HIT MUST re-schedule OCR retry!
        store.saveOcrReportForHash(
            entry.sha256,
            CircularRuleDetectionReport(
                status = RuleDetectionStatus.OCR_FAILED,
                matches = emptyList(),
                sourceUrlOrHash = entry.sha256,
                sourceSizeBytes = entry.sizeBytes
            )
        )
        manager.getCachedCircularFileWithMetrics("p1", "https://alljobs.test/old.pdf", "adv-ocr-1")
        assertEquals(2, enqueued.get())

        // 3. Successful negative report (NO_MATCH) matching sha256 + sizeBytes + current analysisVersion -> MUST NOT repeat OCR!
        store.saveOcrReportForHash(
            entry.sha256,
            CircularRuleDetectionReport(
                status = RuleDetectionStatus.NO_MATCH,
                matches = emptyList(),
                sourceUrlOrHash = entry.sha256,
                sourceSizeBytes = entry.sizeBytes,
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
        )
        manager.getCachedCircularFileWithMetrics("p1", "https://alljobs.test/old.pdf", "adv-ocr-1")
        manager.resolveCircular("p1", "https://alljobs.test/old.pdf", "adv-ocr-1", isUserInitiated = true)
        assertEquals("Successful negative result must NOT re-trigger OCR on repeated opens", 2, enqueued.get())
    }

    @Test
    fun siblingPostsShareResultAcrossDifferentUrls_andChangedContentFingerprintInvalidates() {
        val sharedDir = tempFolder.newFolder("shared_sib")
        val srcDir = tempFolder.newFolder("src_sib")
        val store = SharedCircularStore(sharedDir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val pdf = validPdf(srcDir, "mbcmlp_1.pdf", "MBCMLP-OCR")
        val entry = store.registerOrReuse(pdf, "15883", "https://alljobs.test/adv-1.pdf", circularId = "16.01.0000.025.08.033.26.1151")
        val report = CircularRuleDetector.detectOnePostRuleStrict(
            listOf(2 to "সতর্কতা: একাধিক পদে আবেদন করা যাবে না।"),
            ocrAvailable = true,
            sourceUrlOrHash = entry.sha256,
            sourceSizeBytes = entry.sizeBytes
        )
        store.saveOcrReportForHash(entry.sha256, report)

        // Sibling post with DIFFERENT URL attaches via circularId and immediately shares the report!
        val sibFile = store.getFileForPost("15881", "https://alljobs.test/adv-2.pdf", "16.01.0000.025.08.033.26.1151")
        assertNotNull(sibFile)
        assertEquals(RuleDetectionStatus.DETECTED, store.reportsByPostId.value["15881"]?.status)
        assertEquals(RuleDetectionStatus.DETECTED, store.reportsByPostId.value["15883"]?.status)

        // Changed PDF content (different bytes -> new sha256) creates a fresh entry needing OCR!
        val updatedPdf = validPdf(srcDir, "mbcmlp_v2.pdf", "MBCMLP-OCR-UPDATED-LONGER-CONTENT")
        val entry2 = store.registerOrReuse(updatedPdf, "15883", "https://alljobs.test/adv-1.pdf", circularId = "16.01.0000.025.08.033.26.1151")
        assertTrue(entry2.sha256 != entry.sha256)
        assertTrue(store.needsOcrAnalysis(entry2, File(sharedDir, entry2.fileName)))

        // WorkManager request uses NOT_REQUIRED network (100% offline!) + exponential backoff
        val req = CircularOcrWorker.buildRequest(entry.sha256, "15883")
        assertEquals(NetworkType.NOT_REQUIRED, req.workSpec.constraints.requiredNetworkType)
        assertEquals(entry.sha256, req.workSpec.input.getString(CircularOcrWorker.KEY_SHA256))
    }

    @Test
    fun corruptPdfIsRejectedBySharedStore_andRuleSetIsExtensible() {
        val sharedDir = tempFolder.newFolder("shared_corrupt_ocr")
        val srcDir = tempFolder.newFolder("src_corrupt_ocr")
        val store = SharedCircularStore(sharedDir, freeDiskBytesProvider = { 500L * 1024L * 1024L })
        val bad = File(srcDir, "bad.pdf").apply { writeText("<html>not a pdf</html>") }
        assertFalse(SharedCircularStore.isValidPdfHeader(bad))

        val ok = validPdf(srcDir, "ok.pdf", "OK")
        val entry = store.registerOrReuse(ok, "c_1", "https://alljobs.test/c1.pdf")
        File(sharedDir, entry.fileName).writeText("corrupted bytes")
        assertEquals(null, store.getFileForHash(entry.sha256))

        // Strict rule registry currently activates strictly the 1 agreed Bengali rule
        assertEquals(1, CircularRuleDetector.ONE_POST_RULE_SET.size)
        assertEquals("একাধিক পদে আবেদন করা যাবে না", CircularRuleDetector.ONE_POST_RULE_SET.first().bengaliPhrase)
    }
}
