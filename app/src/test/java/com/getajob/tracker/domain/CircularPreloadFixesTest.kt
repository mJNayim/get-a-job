package com.getajob.tracker.domain

import android.content.Context
import android.content.ContextWrapper
import androidx.work.NetworkType
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.prefs.SettingsRepository
import com.getajob.tracker.ui.feed.FeedViewModel
import com.getajob.tracker.worker.CircularDetailsResolver
import com.getajob.tracker.worker.CircularDetailsResult
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.CircularPreloadWorker
import com.getajob.tracker.worker.PreloadCandidate
import com.getajob.tracker.worker.ResolvedCircularDetails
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Targeted regression suite covering ALL 7 defects identified in the
 * Circular Cache & Preloading End-to-End Verification Report.
 */
class CircularPreloadFixesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var sharedDir: File
    private lateinit var store: SharedCircularStore
    private lateinit var httpClient: OkHttpClient
    private val httpRequests = AtomicInteger(0)

    @Before
    fun setUp() {
        httpRequests.set(0)
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("circular_preload")
        sharedDir = tempFolder.newFolder("shared_circulars")
        store = SharedCircularStore(sharedDir, freeDiskBytesProvider = { 500L * 1024L * 1024L })
        val rewriteToMock = Interceptor { chain ->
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
            .addInterceptor(rewriteToMock)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    private fun stubContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }

    private fun stubSettings(): SettingsRepository {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        return (f.get(null) as Unsafe).allocateInstance(SettingsRepository::class.java) as SettingsRepository
    }

    private fun buildManager(
        wifiChecker: () -> Boolean = { true },
        detailsResolver: CircularDetailsResolver? = null,
        ocrEnqueueAction: (String, String) -> Unit = { _, _ -> }
    ): CircularPreloadManager = CircularPreloadManager(
        context = stubContext(),
        httpClient = httpClient,
        settingsRepository = stubSettings(),
        baseDir = cacheDir,
        wifiChecker = wifiChecker,
        sharedCircularStore = store,
        detailsResolver = detailsResolver,
        ocrEnqueueAction = ocrEnqueueAction
    )

    private fun pdfBytes(tag: String, size: Int = 512): ByteArray {
        val prefix = "%PDF-1.4\n% $tag\n".toByteArray(Charsets.UTF_8)
        return ByteArray(maxOf(prefix.size, size)).also {
            System.arraycopy(prefix, 0, it, 0, prefix.size)
        }
    }

    private fun postEntity(
        id: String,
        url: String? = null,
        circularId: String? = null,
        org: String = "MBCMLP",
        publishedAt: Long = System.currentTimeMillis(),
        deadlineAt: Long = System.currentTimeMillis() + 86_400_000L,
        discoveredDateDhaka: String = "2026-12-27"
    ): JobPostEntity = JobPostEntity(
        postPrimaryId = id,
        orgName = org,
        shortName = org,
        postTitle = "Post $id",
        postTitleBn = null,
        rawVacancyText = "10",
        parsedVacancy = 10,
        applicationUrl = "https://example.test/$id",
        publishedAt = publishedAt,
        deadlineAt = deadlineAt,
        firstSeenAt = publishedAt,
        circularPdfUrl = url,
        circularId = circularId,
        discoveredDateDhaka = discoveredDateDhaka
    )

    private fun servePdf(tagPrefix: String = "PDF") {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                httpRequests.incrementAndGet()
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/pdf")
                    .body(Buffer().write(pdfBytes("$tagPrefix-${request.target}")))
                    .build()
            }
        }
    }

    // --- Defect #1: Lazy public-details URL resolution + coalescing + no permanent error blacklist ---

    @Test
    fun defect1_freshPostWithoutPdfUrl_resolvesDownloadsAndViewerHitsCacheWithZeroExtraCalls() = runBlocking {
        servePdf("FRESH")
        val detailsCalls = AtomicInteger(0)
        val manager = buildManager(
            detailsResolver = CircularDetailsResolver { postId ->
                detailsCalls.incrementAndGet()
                if (postId == "20001") {
                    CircularDetailsResult.Found(
                        ResolvedCircularDetails(
                            circularPdfUrl = "https://circular.test/fresh_20001.pdf",
                            circularId = " 16.01.0000.025.08.033.26.2001 "
                        )
                    )
                } else {
                    CircularDetailsResult.NotAvailable
                }
            }
        )

        val now = System.currentTimeMillis()
        val result = manager.preloadCandidatesSuspend(
            candidates = listOf(
                PreloadCandidate("20001", circularPdfUrl = null, publishedAt = now, deadlineAt = now + 86_400_000L, orgKey = "NEWORG")
            ),
            maxItems = 5,
            triggerSource = "worker:scan"
        )

        assertEquals(1, detailsCalls.get())
        assertEquals(1, result.resolvedUrls)
        assertEquals(1, result.completedDownloads)
        assertEquals(1, httpRequests.get())
        assertEquals(1, manager.cachedFileCount())

        // First viewer open MUST be a cache HIT with ZERO additional HTTP downloads!
        val opened = manager.resolveCircular("20001", "https://circular.test/fresh_20001.pdf", "16.01.0000.025.08.033.26.2001")
        assertNotNull(opened)
        assertTrue(opened!!.second)
        assertEquals(1, httpRequests.get())
    }

    @Test
    fun defect1_transientFailureDoesNotBlacklist_confirmedNotAvailableSkipsRepeat_alreadyCachedSkipsDetails() = runBlocking {
        servePdf("RETRY")
        val calls = AtomicInteger(0)
        val shouldFailTransient = AtomicBoolean(true)
        val manager = buildManager(
            detailsResolver = CircularDetailsResolver { postId ->
                calls.incrementAndGet()
                when (postId) {
                    "30001" -> if (shouldFailTransient.get()) {
                        CircularDetailsResult.TransientFailure("timeout")
                    } else {
                        CircularDetailsResult.Found(ResolvedCircularDetails("https://circular.test/30001.pdf", "adv-30001"))
                    }
                    "30002" -> CircularDetailsResult.NotAvailable
                    else -> CircularDetailsResult.NotAvailable
                }
            }
        )
        val now = System.currentTimeMillis()
        val cTransient = PreloadCandidate("30001", null, now, now + 86_400_000L)
        val cNoPdf = PreloadCandidate("30002", null, now, now + 86_400_000L)

        // First run: 30001 fails transiently, 30002 confirmed NotAvailable
        val r1 = manager.preloadCandidatesSuspend(listOf(cTransient, cNoPdf), maxItems = 5)
        assertEquals(1, r1.transientFailures)
        assertEquals(1, r1.permanentSkips)
        assertEquals(2, calls.get())

        // Second run: 30001 MUST retry and succeed; 30002 MUST be skipped without extra details call!
        shouldFailTransient.set(false)
        val r2 = manager.preloadCandidatesSuspend(listOf(cTransient, cNoPdf), maxItems = 5)
        assertEquals(1, r2.completedDownloads)
        assertEquals(3, calls.get())

        // Third run: already-cached 30001 MUST skip details lookup completely!
        val r3 = manager.preloadCandidatesSuspend(listOf(cTransient), maxItems = 5)
        assertEquals(1, r3.skippedCached)
        assertEquals(3, calls.get())
    }

    @Test
    fun defect1_concurrentDetailsLookupsCoalescedToSingleCall() = runBlocking {
        val calls = AtomicInteger(0)
        val manager = buildManager(
            detailsResolver = CircularDetailsResolver {
                calls.incrementAndGet()
                delay(150L)
                CircularDetailsResult.Found(ResolvedCircularDetails("https://circular.test/coal.pdf", "adv-coal"))
            }
        )
        val results = (1..4).map {
            async { manager.resolveDetailsCoalesced("40001", null, "test") }
        }.awaitAll()

        assertEquals(1, calls.get())
        assertTrue(results.all { it is CircularDetailsResult.Found })
        assertEquals(3, manager.metricsSnapshot().detailsCoalesced)
    }

    @Test
    fun defect1_siblingPostsResolvingToSameCircularId_downloadOnlyOnce() = runBlocking {
        servePdf("SIB")
        val manager = buildManager(
            detailsResolver = CircularDetailsResolver { id ->
                CircularDetailsResult.Found(
                    ResolvedCircularDetails(
                        circularPdfUrl = "https://circular.test/adv-$id.pdf",
                        circularId = " 16.01.0000.025.08.033.26.1151"
                    )
                )
            }
        )
        val now = System.currentTimeMillis()
        val batch = manager.preloadCandidatesSuspend(
            candidates = listOf(
                PreloadCandidate("15883", null, now, now + 86_400_000L),
                PreloadCandidate("15882", null, now, now + 86_400_000L),
                PreloadCandidate("15881", null, now, now + 86_400_000L)
            ),
            maxItems = 5
        )
        assertEquals(1, batch.completedDownloads)
        assertEquals(1, httpRequests.get())
        assertEquals(1, manager.cachedFileCount())
    }

    // --- Defect #2: WorkManager constraints, ordering & follow-up flag ---

    @Test
    fun defect2_workerRequestConstraintsAndPrioritizedOrderingAndFollowUpFlag() {
        val req = CircularPreloadWorker.buildRequest("scan_scheduled")
        assertEquals(NetworkType.UNMETERED, req.workSpec.constraints.requiredNetworkType)
        assertEquals("scan_scheduled", req.workSpec.input.getString(CircularPreloadWorker.KEY_TRIGGER_SOURCE))

        val now = 1_800_000_000_000L
        val posts = listOf(
            postEntity("old_big", "https://circular.test/old.pdf", "adv-old", publishedAt = now - 2_000L, deadlineAt = now + 86_400_000L, discoveredDateDhaka = "2026-12-26"),
            postEntity("today_1", null, "adv-shared", publishedAt = now - 5_000L, deadlineAt = now + 86_400_000L, discoveredDateDhaka = "2026-12-27"),
            postEntity("today_2_dup", "https://circular.test/other.pdf", " adv-shared ", publishedAt = now - 1_000L, deadlineAt = now + 86_400_000L, discoveredDateDhaka = "2026-12-27"),
            postEntity("today_3", null, null, publishedAt = now - 3_000L, deadlineAt = now + 86_400_000L, discoveredDateDhaka = "2026-12-27"),
            postEntity("expired", null, "adv-exp", publishedAt = now - 1_000L, deadlineAt = now - 10L, discoveredDateDhaka = "2026-12-27")
        )
        val ordered = CircularPreloadWorker.selectOrderedCandidates(posts, todayDhaka = "2026-12-27", nowMillis = now)
        assertEquals(listOf("today_2_dup", "today_3", "old_big"), ordered.map { it.postPrimaryId })

        val manager = buildManager()
        manager.markFollowUpPreloadRequested()
        assertTrue(manager.consumeFollowUpPreloadRequested())
        assertFalse(manager.consumeFollowUpPreloadRequested())
    }

    // --- Defect #3: Deduplicate before .take(2) on scroll ---

    @Test
    fun defect3_scrollSelectionDeduplicatesByCircularIdBeforeTakeTwo() {
        val now = 1_800_000_000_000L
        val posts = listOf(
            postEntity("15883", "https://circular.test/a1.pdf", " 16.01.0000.025.08.033.26.1151", publishedAt = now, deadlineAt = now + 86_400_000L),
            postEntity("15882", "https://circular.test/a2.pdf", "16.01.0000.025.08.033.26.1151", publishedAt = now - 10, deadlineAt = now + 86_400_000L),
            postEntity("15881", "https://circular.test/a3.pdf", "16.01.0000.025.08.033.26.1151", publishedAt = now - 20, deadlineAt = now + 86_400_000L),
            postEntity("15880", "https://circular.test/a4.pdf", "16.01.0000.025.08.033.26.1151", publishedAt = now - 30, deadlineAt = now + 86_400_000L),
            postEntity("90001", "https://circular.test/b1.pdf", "16.01.0000.025.08.033.26.9001", publishedAt = now - 40, deadlineAt = now + 86_400_000L),
            postEntity("90002", "https://circular.test/c1.pdf", "16.01.0000.025.08.033.26.9002", publishedAt = now - 50, deadlineAt = now + 86_400_000L)
        )
        val picked = FeedViewModel.selectScrollPreloadCandidates(posts, nowMillis = now, limit = 2)
        assertEquals(listOf("15883", "90001"), picked.map { it.postPrimaryId })
    }

    // --- Defect #4: Wi-Fi rechecked before every download in batch ---

    @Test
    fun defect4_wifiDropsMidBatch_stopsImmediatelyWithoutStartingNextDownload() = runBlocking {
        servePdf("WIFI")
        val wifiUp = AtomicBoolean(true)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                httpRequests.incrementAndGet()
                // Drop Wi-Fi right as the first download finishes!
                wifiUp.set(false)
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/pdf")
                    .body(Buffer().write(pdfBytes("WIFI-${request.target}")))
                    .build()
            }
        }
        val manager = buildManager(wifiChecker = { wifiUp.get() })
        val now = System.currentTimeMillis()
        val batch = manager.preloadCandidatesSuspend(
            candidates = listOf(
                PreloadCandidate("w1", "https://circular.test/w1.pdf", now, now + 86_400_000L, "adv-w1"),
                PreloadCandidate("w2", "https://circular.test/w2.pdf", now, now + 86_400_000L, "adv-w2"),
                PreloadCandidate("w3", "https://circular.test/w3.pdf", now, now + 86_400_000L, "adv-w3")
            ),
            maxItems = 5
        )
        assertTrue(batch.deferredNoWifi)
        assertEquals(1, batch.completedDownloads)
        assertEquals("Only candidate w1 may download before Wi-Fi dropped", 1, httpRequests.get())
        assertEquals(1, manager.cachedFileCount())
    }

    // --- Defect #5: circularId passed & honored in preloadPriority ---

    @Test
    fun defect5_preloadPriorityHonorsCircularIdForSiblingWithDifferentUrl() = runBlocking {
        servePdf("PRIO")
        val manager = buildManager()
        val advNo = "16.01.0000.025.08.033.26.5555"
        val first = manager.resolveCircular("55501", "https://circular.test/first.pdf", advNo)
        assertNotNull(first)
        assertEquals(1, httpRequests.get())

        val hit = manager.preloadPrioritySuspend(
            postPrimaryId = "55502",
            pdfUrl = "https://circular.test/completely_different_url.pdf",
            circularId = " $advNo "
        )
        assertNotNull(hit)
        assertEquals(first!!.first.canonicalPath, hit!!.canonicalPath)
        assertEquals("Sibling priority preload must trigger ZERO extra downloads", 1, httpRequests.get())
    }

    // --- Defect #6: OCR enqueue failure isolated from cache registration ---

    @Test
    fun defect6_ocrEnqueueFailure_preservesSharedCacheRegistrationAndLeavesZeroStagingDuplicates() = runBlocking {
        servePdf("OCRFAIL")
        val manager = buildManager(
            ocrEnqueueAction = { _, _ -> throw IllegalStateException("WorkManager unavailable") }
        )

        val res = manager.resolveCircular("60001", "https://circular.test/ocr_fail.pdf", "adv-60001", isUserInitiated = true)
        assertNotNull(res)
        assertFalse(res!!.second)
        assertEquals("Shared cache entry must stay registered in shared_circulars/", sharedDir.canonicalPath, res.first.parentFile!!.canonicalPath)
        assertEquals(1, store.validPdfCount())
        assertEquals(1, manager.cachedFileCount())
        assertEquals(1, manager.metricsSnapshot().ocrEnqueueFailures)
        // Zero leftover PDF files inside cacheDir/circular_preload/!
        val leftoverPdfs = cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".pdf") }.toList()
        assertTrue("No duplicate PDFs may remain in staging dir: $leftoverPdfs", leftoverPdfs.isEmpty())

        // Subsequent viewer open MUST hit cache with ZERO extra HTTP requests!
        val second = manager.resolveCircular("60001", "https://circular.test/ocr_fail.pdf", "adv-60001", isUserInitiated = true)
        assertNotNull(second)
        assertTrue(second!!.second)
        assertEquals(1, httpRequests.get())
    }

    // --- Defect #7: Authoritative diagnostic counters from SharedCircularStore ---

    @Test
    fun defect7_countersReflectOnlyValidRegisteredSharedPdfs_excludingRegistryCorruptAndPartFiles() {
        val manager = buildManager()
        val src = tempFolder.newFolder("counter_src")
        val base = 1_700_000_000_000L
        var expectedBytes = 0L
        for (i in 1..5) {
            val f = File(src, "c_$i.pdf").apply { writeBytes(pdfBytes("COUNT-$i", 600 + i * 100)) }
            expectedBytes += f.length()
            store.registerOrReuse(f, "cp_$i", nowMillis = base + i * 1_000L)
        }
        // Empty staging dir + stale .part file must NOT affect authoritative counters
        File(cacheDir, "stale").apply { mkdirs() }.let { File(it, "circular.pdf.part").writeBytes(ByteArray(9999)) }

        assertEquals(5, manager.cachedFileCount())
        assertEquals(expectedBytes, manager.totalCacheBytes())

        // Corrupt 1 registered PDF -> count drops to 4, bytes exclude corrupt file & registry.json!
        val corruptTarget = store.getFileForPost("cp_1")!!
        val lostBytes = corruptTarget.length()
        corruptTarget.writeText("<html>corrupt</html>")

        assertEquals(4, manager.cachedFileCount())
        assertEquals(expectedBytes - lostBytes, manager.totalCacheBytes())
    }
}
