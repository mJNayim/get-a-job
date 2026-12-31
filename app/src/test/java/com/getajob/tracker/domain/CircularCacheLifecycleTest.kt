package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.SharedCircularStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Pure-JVM regression suite for Circular caching, sibling URL reuse (e.g. MBCMLP),
 * `%PDF-` validation on cache hit, corrupt/missing file recovery, active-viewer eviction
 * protection, URL normalization, and single unified cache-first service contracts.
 */
class CircularCacheLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun validPdf(name: String, tag: String, parent: File): File {
        parent.mkdirs()
        val f = File(parent, name)
        val content = "%PDF-1.4\n% synthetic circular $tag\n" + "0".repeat(256)
        f.writeBytes(content.toByteArray())
        return f
    }

    @Test
    fun siblingPostsWithSameCircularUrl_reuseSingleCachedPdf_withoutDuplicateCopy() {
        val dir = tempFolder.newFolder("shared_siblings")
        val src = tempFolder.newFolder("src_siblings")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val pdf = validPdf("mbcmlp.pdf", "MBCMLP-2026", src)
        val baseUrl = "https://alljobs.teletalk.com.bd/media/public/uploads/governments/jobs/mbcmlp.pdf"
        store.registerOrReuse(pdf, postPrimaryId = "mbcmlp_1", sourceUrl = baseUrl, etag = "\"v1\"")

        // Second & third MBCMLP posts open with trailing slash, fragment, or tracking query param
        val hit2 = store.getFileForPost("mbcmlp_2", "$baseUrl/")
        val hit3 = store.getFileForPost("mbcmlp_3", "$baseUrl?utm_source=feed#page=1")

        assertNotNull(hit2)
        assertNotNull(hit3)
        assertEquals(hit2!!.canonicalPath, hit3!!.canonicalPath)
        assertEquals(1, store.entryCount())
        assertEquals(1, store.pdfFileCount())

        val entry = store.getEntryForPost("mbcmlp_3")
        assertNotNull(entry)
        assertEquals(setOf("mbcmlp_1", "mbcmlp_2", "mbcmlp_3"), entry!!.referencingPostIds)
        assertEquals("\"v1\"", entry.etag)
    }

    @Test
    fun realMbcmlpPattern_differentAlljobsPdfUrls_sameAdvertisementNo_reusesSingleCachedPdf() {
        val dir = tempFolder.newFolder("shared_mbcmlp_adv")
        val src = tempFolder.newFolder("src_mbcmlp_adv")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val advNo = " 16.01.0000.025.08.033.26.1151"
        val pdf = validPdf("mbcmlp_15883.pdf", "MBCMLP-REAL", src)
        store.registerOrReuse(
            sourceFile = pdf,
            postPrimaryId = "15883",
            sourceUrl = "https://alljobs.teletalk.com.bd/media/public/uploads/governments/jobs/advertisement-1798362726913.pdf",
            circularId = advNo
        )

        // Sibling posts 15882, 15881, 15880 have DIFFERENT advertisement-*.pdf URLs but IDENTICAL advertisement_no!
        val h1 = store.getFileForPost("15882", "https://alljobs.teletalk.com.bd/media/public/uploads/governments/jobs/advertisement-1798362653633.pdf", advNo)
        val h2 = store.getFileForPost("15881", "https://alljobs.teletalk.com.bd/media/public/uploads/governments/jobs/advertisement-1798362578643.pdf", advNo)
        val h3 = store.getFileForPost("15880", "https://alljobs.teletalk.com.bd/media/public/uploads/governments/jobs/advertisement-1798362510595.pdf", advNo)

        assertNotNull(h1)
        assertNotNull(h2)
        assertNotNull(h3)
        assertEquals(h1!!.canonicalPath, h2!!.canonicalPath)
        assertEquals(h2.canonicalPath, h3!!.canonicalPath)
        assertEquals(1, store.entryCount())
        assertEquals(setOf("15883", "15882", "15881", "15880"), store.getEntryForPost("15880")!!.referencingPostIds)
    }

    @Test
    fun differentUrlsAndDifferentPdfs_neverShareSameEntry() {
        val dir = tempFolder.newFolder("shared_distinct")
        val src = tempFolder.newFolder("src_distinct")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val pdfA = validPdf("a.pdf", "ORG-A", src)
        val pdfB = validPdf("b.pdf", "ORG-B", src)
        store.registerOrReuse(pdfA, "post_a", "https://alljobs.teletalk.com.bd/media/a.pdf")
        store.registerOrReuse(pdfB, "post_b", "https://alljobs.teletalk.com.bd/media/b.pdf")

        assertEquals(2, store.entryCount())
        assertEquals(2, store.pdfFileCount())
        assertTrue(store.getFileForPost("post_a")!!.name != store.getFileForPost("post_b")!!.name)
    }

    @Test
    fun corruptOrMissingCachedPdf_isRejectedAndPrunedForSafeRecovery() {
        val dir = tempFolder.newFolder("shared_corrupt")
        val src = tempFolder.newFolder("src_corrupt")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val pdf = validPdf("ok.pdf", "OK", src)
        val entry = store.registerOrReuse(pdf, "post_1", "https://alljobs.teletalk.com.bd/media/ok.pdf")
        val storedFile = File(dir, entry.fileName)
        assertTrue(SharedCircularStore.isValidPdfHeader(storedFile))

        // Corrupt the stored file on disk (e.g., HTML error page bytes)
        storedFile.writeText("<html>404 Not Found</html>")
        assertFalse(SharedCircularStore.isValidPdfHeader(storedFile))

        // Lookup must reject corrupt file & prune invalid registry entry so caller recovers cleanly
        assertNull(store.getFileForPost("post_1", "https://alljobs.teletalk.com.bd/media/ok.pdf"))
        assertEquals(0, store.entryCount())
        assertFalse(storedFile.exists())
    }

    @Test
    fun activeViewerFile_isProtectedFromLruEvictionWhileOpen() {
        val dir = tempFolder.newFolder("shared_active")
        val src = tempFolder.newFolder("src_active")
        val store = SharedCircularStore(dir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val base = 1_700_000_000_000L
        val oldestPdf = validPdf("oldest.pdf", "OLDEST", src)
        val oldestEntry = store.registerOrReuse(oldestPdf, "post_0", nowMillis = base)
        val oldestFile = File(dir, oldestEntry.fileName)
        store.markFileInUse(oldestFile)

        // Add 6 newer unpinned PDFs -> exceeds MAX_ENTRIES (5), oldest MUST stay protected while open!
        for (i in 1..6) {
            store.registerOrReuse(validPdf("p_$i.pdf", "POST-$i", src), "post_$i", nowMillis = base + i * 1_000L)
        }
        store.evictIfOverLimits()
        assertTrue("Active open Circular must survive LRU eviction", oldestFile.exists())
        assertNotNull(store.getFileForPost("post_0", nowMillis = base))

        // Once closed/released and cache overflows again, LRU eviction reclaims the oldest entry normally
        store.releaseFileInUse(oldestFile)
        store.registerOrReuse(validPdf("p_7.pdf", "POST-7", src), "post_7", nowMillis = base + 7_000L)
        store.evictIfOverLimits()
        assertNull(store.getFileForPost("post_0", nowMillis = base))
    }

    @Test
    fun normalizeSourceUrl_stripsFragmentTrackingAndTrailingSlash_preservesMeaningfulParams() {
        assertEquals(
            "https://alljobs.teletalk.com.bd/media/doc.pdf?id=42",
            SharedCircularStore.normalizeSourceUrl(
                "https://ALLJOBS.teletalk.com.bd/media/doc.pdf/?id=42&utm_source=app#page=2"
            )
        )
        assertNull(SharedCircularStore.normalizeSourceUrl("   "))
    }

    @Test
    fun architectureContracts_unifiedCacheFirstCoalescedLoader_andBoundedFeedPreload() {
        val preloadSrc = File("src/main/java/com/getajob/tracker/worker/CircularPreloadManager.kt").readText()
        assertTrue(preloadSrc.contains("CompletableDeferred<File?>"))
        assertTrue(preloadSrc.contains("INFLIGHT_REUSED"))
        assertTrue(preloadSrc.contains("resolveCircular("))
        assertTrue(preloadSrc.contains("getCachedCircularFileWithMetrics("))
        assertTrue(preloadSrc.contains("SharedCircularStore.normalizeCircularId("))
        assertTrue(preloadSrc.contains("SharedCircularStore.normalizeSourceUrl("))

        val viewerSrc = File("src/main/java/com/getajob/tracker/ui/pdf/PdfViewerViewModel.kt").readText()
        assertTrue(viewerSrc.contains("preloadManager.getCachedCircularFileWithMetrics("))
        assertTrue(viewerSrc.contains("preloadManager.resolveCircular("))
        assertTrue(viewerSrc.contains("sharedCircularStore?.markFileInUse("))
        assertTrue(viewerSrc.contains("sharedCircularStore?.releaseFileInUse("))

        val feedVmSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedViewModel.kt").readText()
        assertTrue(
            "Feed preload batch must be capped to MAX_CACHED_CIRCULARS (5)",
            feedVmSrc.contains("maxItems = CircularPreloadManager.MAX_CACHED_CIRCULARS")
        )
        assertFalse(feedVmSrc.contains("maxItems = 12"))

        val gradleSrc = File("build.gradle.kts").readText()
        assertTrue("Must preserve useLegacyPackaging = true ARM64 APK optimization", gradleSrc.contains("useLegacyPackaging = true"))
    }
}
