package com.getajob.tracker.domain

import android.content.Context
import android.content.ContextWrapper
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.PreloadCandidate
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end JVM verification suite exercising the REAL [CircularPreloadManager],
 * [SharedCircularStore], [OkHttpClient], and [MockWebServer] over localhost TCP.
 *
 * Uses a test-only OkHttp [Interceptor] to rewrite `https://circular.test/...`
 * to `http://127.0.0.1:<mockPort>/...` so production HTTPS-only validation stays intact.
 */
class CircularPreloadVerificationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var sharedDir: File
    private lateinit var store: SharedCircularStore
    private lateinit var manager: CircularPreloadManager
    private lateinit var httpClient: OkHttpClient

    private val requestCount = AtomicInteger(0)
    private val activeRequests = AtomicInteger(0)
    private val peakConcurrentRequests = AtomicInteger(0)

    @Before
    fun setUp() {
        requestCount.set(0)
        activeRequests.set(0)
        peakConcurrentRequests.set(0)

        server = MockWebServer()
        server.start()

        cacheDir = tempFolder.newFolder("circular_preload")
        sharedDir = tempFolder.newFolder("shared_circulars")
        store = SharedCircularStore(sharedDir, freeDiskBytesProvider = { 500L * 1024L * 1024L })

        val redirectToMock = Interceptor { chain ->
            val orig = chain.request()
            if (orig.url.host == "circular.test") {
                val rewritten = orig.url.newBuilder()
                    .scheme("http")
                    .host(server.hostName)
                    .port(server.port)
                    .build()
                chain.proceed(orig.newBuilder().url(rewritten).build())
            } else {
                chain.proceed(orig)
            }
        }
        httpClient = OkHttpClient.Builder()
            .addInterceptor(redirectToMock)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()

        manager = createManager(wifiAvailable = true)
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun createManager(wifiAvailable: Boolean): CircularPreloadManager {
        val dummyContext: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        // Allocate uninitialized SettingsRepository so getSettings() safely falls back to default
        // preloadWifiOnly = true inside CircularPreloadManager's runCatching without needing DataStore.
        val unsafeField = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as Unsafe
        val stubSettings = unsafe.allocateInstance(SettingsRepository::class.java) as SettingsRepository

        return CircularPreloadManager(
            context = dummyContext,
            httpClient = httpClient,
            settingsRepository = stubSettings,
            baseDir = cacheDir,
            wifiChecker = { wifiAvailable },
            sharedCircularStore = store
        )
    }

    private fun pdfBytes(tag: String, totalMinBytes: Int = 512): ByteArray {
        val prefix = "%PDF-1.4\n% $tag\n".toByteArray(Charsets.UTF_8)
        val out = ByteArray(maxOf(prefix.size, totalMinBytes))
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        return out
    }

    private suspend fun awaitCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            delay(25L)
        }
    }

    private fun setDispatcher(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                val cur = activeRequests.incrementAndGet()
                peakConcurrentRequests.updateAndGet { maxOf(it, cur) }
                try {
                    return handler(request)
                } finally {
                    activeRequests.decrementAndGet()
                }
            }
        }
    }

    @Test
    fun testA_coldCacheDownload_fetchesOnce_validatesPdf_andRegistersWithCircularId() = runBlocking {
        val payload = pdfBytes("COLD-A")
        setDispatcher {
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .addHeader("ETag", "\"cold-v1\"")
                .body(Buffer().write(payload))
                .build()
        }

        val res = manager.resolveCircular(
            postPrimaryId = "post_a1",
            pdfUrl = "https://circular.test/media/cold_a.pdf",
            circularId = " 16.01.0000.025.08.033.26.9001",
            isUserInitiated = true
        )

        assertNotNull(res)
        val (file, fromCache) = res!!
        assertFalse(fromCache)
        assertTrue(SharedCircularStore.isValidPdfHeader(file))
        assertEquals(1, requestCount.get())
        assertEquals(1, store.entryCount())
        val entry = store.getEntryForPost("post_a1")
        assertNotNull(entry)
        assertEquals("16.01.0000.025.08.033.26.9001", entry!!.circularId)
        assertEquals("\"cold-v1\"", entry.etag)
        assertEquals(1, manager.metricsSnapshot().downloadsCompleted)
    }

    @Test
    fun testB_preloadThenViewerOpen_hitsCacheWithZeroAdditionalDownloads() = runBlocking {
        val payload = pdfBytes("PRELOAD-THEN-VIEW")
        setDispatcher {
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .body(Buffer().write(payload))
                .build()
        }

        val now = System.currentTimeMillis()
        val url = "https://circular.test/media/preload_1.pdf"
        manager.preloadCandidates(
            candidates = listOf(
                PreloadCandidate(
                    postPrimaryId = "preload_p1",
                    circularPdfUrl = url,
                    publishedAt = now,
                    deadlineAt = now + 86_400_000L,
                    circularId = "adv-preload-01"
                )
            ),
            maxItems = CircularPreloadManager.MAX_CACHED_CIRCULARS
        )

        awaitCondition { store.entryCount() == 1 && manager.metricsSnapshot().downloadsCompleted == 1 }
        assertEquals("Background preload must download once", 1, requestCount.get())
        assertEquals(1, store.entryCount())

        // Viewer now opens the preloaded Circular -> MUST hit cache with 0 additional HTTP requests!
        val opened = manager.resolveCircular(
            postPrimaryId = "preload_p1",
            pdfUrl = url,
            circularId = "adv-preload-01",
            isUserInitiated = true
        )
        assertNotNull(opened)
        assertTrue("Viewer must serve preloaded copy from cache", opened!!.second)
        assertEquals("Viewer must trigger ZERO extra downloads after preload", 1, requestCount.get())
        assertTrue(manager.metricsSnapshot().hits >= 1)
    }

    @Test
    fun testC_mbcmlpSiblingPosts_differentUrlsSameCircularId_shareOneDownload() = runBlocking {
        val payload = pdfBytes("MBCMLP-REAL")
        setDispatcher {
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .body(Buffer().write(payload))
                .build()
        }

        val advNo = " 16.01.0000.025.08.033.26.1151"
        val r1 = manager.resolveCircular("15883", "https://circular.test/advertisement-1798362726913.pdf", advNo)
        val r2 = manager.resolveCircular("15882", "https://circular.test/advertisement-1798362653633.pdf", advNo)
        val r3 = manager.resolveCircular("15881", "https://circular.test/advertisement-1798362578643.pdf", advNo)
        val r4 = manager.resolveCircular("15880", "https://circular.test/advertisement-1798362510595.pdf", advNo)

        assertNotNull(r1); assertFalse(r1!!.second)
        assertNotNull(r2); assertTrue(r2!!.second)
        assertNotNull(r3); assertTrue(r3!!.second)
        assertNotNull(r4); assertTrue(r4!!.second)

        assertEquals(r1.first.canonicalPath, r2.first.canonicalPath)
        assertEquals(r2.first.canonicalPath, r3.first.canonicalPath)
        assertEquals(r3.first.canonicalPath, r4.first.canonicalPath)
        assertEquals("Primary downloaded Circular must live in shared_circulars/, not preload dir", sharedDir.canonicalPath, r1.first.parentFile!!.canonicalPath)
        assertEquals("Authoritative cachedFileCount() must report 1 valid shared PDF", 1, manager.cachedFileCount())
        val leftoverPdfs = cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".pdf") }.toList()
        assertTrue("Zero duplicate PDFs must remain in circular_preload/: $leftoverPdfs", leftoverPdfs.isEmpty())
        assertEquals(1, requestCount.get())
        assertEquals(1, store.entryCount())
        assertEquals(setOf("15883", "15882", "15881", "15880"), store.getEntryForPost("15880")!!.referencingPostIds)
    }

    @Test
    fun testD_preloadSkippedWhenWifiUnavailable() = runBlocking {
        val noWifiManager = createManager(wifiAvailable = false)
        setDispatcher {
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .body(Buffer().write(pdfBytes("NO-WIFI")))
                .build()
        }

        val now = System.currentTimeMillis()
        noWifiManager.preloadCandidates(
            listOf(PreloadCandidate("nw_1", "https://circular.test/nw1.pdf", now, now + 86_400_000L, "adv-nw-1")),
            maxItems = 5
        )
        delay(250L)
        assertEquals(0, requestCount.get())
        assertEquals(0, store.entryCount())
    }

    @Test
    fun testE_fullCache_preloadDoesNotEvictExistingCachedPdfs() = runBlocking {
        val src = tempFolder.newFolder("seed_full")
        val base = 1_700_000_000_000L
        for (i in 1..CircularPreloadManager.MAX_CACHED_CIRCULARS) {
            val f = File(src, "seed_$i.pdf").apply { writeBytes(pdfBytes("SEED-$i")) }
            store.registerOrReuse(f, "seed_$i", "https://circular.test/seed_$i.pdf", nowMillis = base + i * 1_000L, circularId = "adv-seed-$i")
        }
        assertEquals(5, store.entryCount())

        setDispatcher {
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .body(Buffer().write(pdfBytes("NEW-EXTRA")))
                .build()
        }

        val now = System.currentTimeMillis()
        manager.preloadCandidates(
            listOf(
                PreloadCandidate("extra_1", "https://circular.test/extra_1.pdf", now, now + 86_400_000L, "adv-extra-1"),
                PreloadCandidate("extra_2", "https://circular.test/extra_2.pdf", now, now + 86_400_000L, "adv-extra-2")
            ),
            maxItems = 5
        )
        delay(250L)

        assertEquals("Preload must NOT download when cache is already 5/5 full", 0, requestCount.get())
        assertEquals(5, store.entryCount())
        for (i in 1..5) {
            assertNotNull("Existing entry seed_$i must remain cached", store.getFileForPost("seed_$i"))
        }
    }

    @Test
    fun testF_byteCapEnforcedBeforeCountLimit_andOversizedSinglePdfRejected() = runBlocking {
        // 3 files x 10 MB = 30 MB > 25 MB cap (count 3 <= 5) -> oldest MUST be evicted down to 20 MB!
        val bigDir = tempFolder.newFolder("big_shared")
        val bigSrc = tempFolder.newFolder("big_src")
        val bigStore = SharedCircularStore(bigDir, freeDiskBytesProvider = { 1024L * 1024L * 1024L })
        val tenMb = 10 * 1024 * 1024
        val base = 1_700_000_000_000L
        for (i in 1..3) {
            val f = File(bigSrc, "big_$i.pdf").apply { writeBytes(pdfBytes("BIG-$i", tenMb)) }
            bigStore.registerOrReuse(f, "big_$i", nowMillis = base + i * 1_000L)
        }
        assertEquals(3, bigStore.entryCount())
        val removed = bigStore.evictIfOverLimits(
            maxEntries = CircularPreloadManager.MAX_CACHED_CIRCULARS,
            maxTotalBytes = CircularPreloadManager.MAX_CACHE_BYTES
        )
        assertEquals(1, removed)
        assertEquals(2, bigStore.entryCount())
        assertNull("Oldest 10 MB file must be evicted to stay <= 25 MB", bigStore.getFileForPost("big_1"))
        assertNotNull(bigStore.getFileForPost("big_2"))
        assertNotNull(bigStore.getFileForPost("big_3"))

        // Single PDF claiming Content-Length > 25 MB must be skipped safely before body buffering.
        val oversizedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val body = with(okhttp3.ResponseBody.Companion) {
                    pdfBytes("TINY").toResponseBody(null)
                }
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "application/pdf")
                    .header("Content-Length", (CircularPreloadManager.MAX_SINGLE_FILE_BYTES + 1024L).toString())
                    .body(body)
                    .build()
            }
            .build()
        val oversizedManager = CircularPreloadManager(
            context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            },
            httpClient = oversizedClient,
            settingsRepository = run {
                val unsafeField = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
                val unsafe = unsafeField.get(null) as Unsafe
                unsafe.allocateInstance(SettingsRepository::class.java) as SettingsRepository
            },
            baseDir = cacheDir,
            wifiChecker = { true },
            sharedCircularStore = store
        )
        val skipped = oversizedManager.resolveCircular("oversized_1", "https://circular.test/huge.pdf", "adv-huge-1")
        assertNull(skipped)
        assertEquals(0, store.entryCount())
        assertEquals(0, oversizedManager.cachedFileCount())
    }

    @Test
    fun testG_maxTwoConcurrentDownloads_andCoalescedSiblingRequests() = runBlocking {
        // Part 1: 5 distinct URLs launched simultaneously -> peak concurrent HTTP calls MUST be <= 2!
        setDispatcher { req ->
            Thread.sleep(150L)
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .body(Buffer().write(pdfBytes("CONC-${req.target}")))
                .build()
        }
        val distinctResults = (1..5).map { i ->
            async {
                manager.downloadIfEligible(
                    postPrimaryId = "conc_$i",
                    pdfUrl = "https://circular.test/conc_$i.pdf",
                    ignoreWindow = true,
                    isUserInitiated = true,
                    circularId = "adv-conc-$i"
                )
            }
        }.awaitAll()
        assertTrue(distinctResults.all { it != null && SharedCircularStore.isValidPdfHeader(it) })
        assertEquals(5, requestCount.get())
        assertTrue(
            "Peak concurrent requests must not exceed Semaphore(2), was ${peakConcurrentRequests.get()}",
            peakConcurrentRequests.get() in 1..2
        )

        // Part 2: 4 concurrent requests for SAME circularId with 4 different URLs -> coalesced into 1 download!
        requestCount.set(0)
        val beforeInflight = manager.metricsSnapshot().inflightReused
        val sharedPayload = pdfBytes("COALESCED-MBCMLP")
        setDispatcher {
            Thread.sleep(200L)
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/pdf")
                .body(Buffer().write(sharedPayload))
                .build()
        }
        val advNo = "16.01.0000.025.08.033.26.7777"
        val siblingResults = (1..4).map { i ->
            async {
                manager.resolveCircular(
                    postPrimaryId = "sib_$i",
                    pdfUrl = "https://circular.test/advertisement-coal-$i.pdf",
                    circularId = advNo,
                    isUserInitiated = true
                )
            }
        }.awaitAll()
        assertTrue(siblingResults.all { it != null && SharedCircularStore.isValidPdfHeader(it.first) })
        val uniquePaths = siblingResults.map { it!!.first.canonicalPath }.toSet()
        assertEquals("All 4 coalesced sibling calls must resolve to one file", 1, uniquePaths.size)
        assertEquals("All 4 coalesced sibling calls must trigger exactly 1 HTTP request", 1, requestCount.get())
        assertEquals(3, manager.metricsSnapshot().inflightReused - beforeInflight)
    }

    @Test
    fun testH_failureModes_http500_html200_corruptFile_noNegativeCache_stalePartCleanup_offlineReuse() = runBlocking {
        val attempt = AtomicInteger(0)
        val valid = pdfBytes("RECOVERY-OK")
        setDispatcher {
            when (attempt.incrementAndGet()) {
                1 -> MockResponse.Builder().code(500).body("Server Error").build()
                2 -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "text/html")
                    .body("<html>404 Not Found!</html>")
                    .build()
                else -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/pdf")
                    .body(Buffer().write(valid))
                    .build()
            }
        }

        val url = "https://circular.test/recovery.pdf"
        val adv = "adv-recovery-1"

        // 1. HTTP 500 -> null, nothing cached
        assertNull(manager.resolveCircular("rec_1", url, adv))
        assertEquals(0, store.entryCount())

        // 2. HTTP 200 HTML -> rejected safely, nothing cached
        assertNull(manager.resolveCircular("rec_1", url, adv))
        assertEquals(0, store.entryCount())

        // 3. Valid PDF -> succeeds (no permanent negative cache!)
        val ok = manager.resolveCircular("rec_1", url, adv)
        assertNotNull(ok)
        assertFalse(ok!!.second)
        assertTrue(SharedCircularStore.isValidPdfHeader(ok.first))

        // 4. Corrupt cached PDF on disk -> detected, pruned, and recovered via fresh download!
        ok.first.writeText("<html>corrupted on disk</html>")
        assertFalse(SharedCircularStore.isValidPdfHeader(ok.first))
        val recovered = manager.resolveCircular("rec_1", url, adv)
        assertNotNull(recovered)
        assertFalse(recovered!!.second)
        assertTrue(SharedCircularStore.isValidPdfHeader(recovered.first))
        assertEquals(4, requestCount.get())

        // 5. Interrupted .part file cleaned by evictIfOverLimits()
        val staleDir = File(cacheDir, "stale_post").apply { mkdirs() }
        val stalePart = File(staleDir, "${CircularPreloadManager.CIRCULAR_FILE_NAME}.part").apply {
            writeBytes(pdfBytes("PARTIAL"))
        }
        assertTrue(stalePart.exists())
        val cleaned = manager.evictIfOverLimits()
        assertTrue(cleaned >= 1)
        assertFalse(stalePart.exists())
        assertFalse(staleDir.exists())

        // 6. Offline reuse: server shut down -> cached PDF still resolves cleanly from cache!
        server.close()
        val offlineHit = manager.resolveCircular("rec_1", url, adv)
        assertNotNull(offlineHit)
        assertTrue(offlineHit!!.second)
        assertTrue(SharedCircularStore.isValidPdfHeader(offlineHit.first))
    }

    @Test
    fun testI_verifyPreloadFixesAndNoRemoteFallbackContracts() {
        val preloadSrc = File("src/main/java/com/getajob/tracker/worker/CircularPreloadManager.kt").readText()
        // Defect #5 FIXED: preloadPriority accepts circularId
        assertTrue(
            "preloadPriority must accept circularId parameter",
            preloadSrc.contains(Regex("""fun preloadPriority\([^)]*circularId"""))
        )
        // Defect #2 FIXED: CircularPreloadCleanupWorker removed; CircularPreloadWorker scheduled by DailyScanWorker & MainScreen
        assertFalse(preloadSrc.contains("class CircularPreloadCleanupWorker"))
        val workerSrc = File("src/main/java/com/getajob/tracker/worker/CircularPreloadWorker.kt").readText()
        assertTrue(workerSrc.contains("NetworkType.UNMETERED"))
        assertTrue(workerSrc.contains("isUnmeteredWifi"))
        val scanSrc = File("src/main/java/com/getajob/tracker/worker/DailyScanWorker.kt").readText()
        assertTrue(scanSrc.contains("CircularPreloadWorker.enqueue("))

        // Confirm PdfViewerViewModel routes Circulars through resolveCircular (never remote_*.pdf fallback)
        val viewerSrc = File("src/main/java/com/getajob/tracker/ui/pdf/PdfViewerViewModel.kt").readText()
        val circularBlockIdx = viewerSrc.indexOf("if (isCircular && !postPrimaryId.isNullOrBlank()) {\n            _uiState.value = _uiState.value.copy(loadingLabel = \"Opening Circular…\")")
        val remoteFallbackIdx = viewerSrc.indexOf("remote_\${targetUrl.hashCode().toUInt()}.pdf")
        assertTrue(circularBlockIdx > 0 && remoteFallbackIdx > circularBlockIdx)
        val blockSlice = viewerSrc.substring(circularBlockIdx, remoteFallbackIdx)
        assertTrue("Circular branch must always return before remote fallback", blockSlice.contains("return@withContext resolved"))
    }
}
