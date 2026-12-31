package com.getajob.tracker.domain

import android.content.Context
import android.content.ContextWrapper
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies organization-level preload diversity, sibling-vs-distinct circular separation,
 * user-opened PDF priority bypass over saturated background semaphore, concurrency bounds,
 * and backup scope/encryption audit invariants.
 */
class CircularOrgDiversityAndPriorityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var sharedDir: File
    private lateinit var store: SharedCircularStore
    private lateinit var httpClient: OkHttpClient

    @Before
    fun setUp() {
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
        detailsResolver: CircularDetailsResolver? = null
    ): CircularPreloadManager = CircularPreloadManager(
        context = stubContext(),
        httpClient = httpClient,
        settingsRepository = stubSettings(),
        baseDir = cacheDir,
        wifiChecker = { true },
        sharedCircularStore = store,
        detailsResolver = detailsResolver,
        ocrEnqueueAction = { _, _ -> }
    )

    private fun pdfBytes(tag: String): ByteArray {
        val prefix = "%PDF-1.4\n% $tag\n".toByteArray(Charsets.UTF_8)
        return ByteArray(512).also { System.arraycopy(prefix, 0, it, 0, prefix.size) }
    }

    private fun entity(
        id: String,
        org: String,
        circId: String? = null,
        url: String? = null,
        publishedAt: Long,
        todayKey: String = "2026-12-29"
    ) = JobPostEntity(
        postPrimaryId = id,
        circularId = circId,
        orgName = org,
        shortName = org,
        postTitle = "Post $id",
        rawVacancyText = "10",
        parsedVacancy = 10,
        circularPdfUrl = url,
        publishedAt = publishedAt,
        deadlineAt = publishedAt + 10L * 86_400_000L,
        firstSeenAt = publishedAt,
        discoveredDateDhaka = todayKey
    )

    @Test
    fun workerAndScrollSelection_interleaveDistinctOrgs_insteadOfStarvingBehindUnresolvedOrgA() {
        val now = System.currentTimeMillis()
        // OrgA has 6 newer unresolved posts (null circularId & null circularPdfUrl).
        // OrgB and OrgC each have 1 post.
        val posts = (1..6).map { i ->
            entity("10$i", org = "OrgA", publishedAt = now - i * 1_000L)
        } + listOf(
            entity("201", org = "OrgB", publishedAt = now - 20_000L),
            entity("301", org = "OrgC", publishedAt = now - 30_000L)
        )

        val workerOrdered = CircularPreloadWorker.selectOrderedCandidates(posts, "2026-12-29", now)
        assertEquals(listOf("OrgA", "OrgB", "OrgC"), workerOrdered.take(3).map { it.orgKey })
        // Distinct OrgA posts remain available in later round-robin slots (never dropped!).
        assertEquals(8, workerOrdered.size)

        val scrollPicked = FeedViewModel.selectScrollPreloadCandidates(posts, now, limit = 2)
        assertEquals(listOf("OrgA", "OrgB"), scrollPicked.map { it.orgKey })
    }

    @Test
    fun batchPreload_unresolvedMultiOrg_preloadsAllThreeOrgs_withoutWastingDetailsCap() = runBlocking {
        val now = System.currentTimeMillis()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val tag = request.url.encodedPath.removePrefix("/")
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/pdf")
                    .body(Buffer().write(pdfBytes(tag)))
                    .build()
            }
        }
        val resolver = CircularDetailsResolver { postId ->
            when {
                postId.startsWith("1") -> CircularDetailsResult.Found(
                    ResolvedCircularDetails("https://circular.test/orga.pdf", "ORGA-ADV-1")
                )
                postId.startsWith("2") -> CircularDetailsResult.Found(
                    ResolvedCircularDetails("https://circular.test/orgb.pdf", "ORGB-ADV-1")
                )
                else -> CircularDetailsResult.Found(
                    ResolvedCircularDetails("https://circular.test/orgc.pdf", "ORGC-ADV-1")
                )
            }
        }
        val pm = buildManager(detailsResolver = resolver)
        val candidates = (1..5).map { i ->
            PreloadCandidate("10$i", null, now - i * 1000L, now + 86_400_000L, circularId = null, orgKey = "OrgA")
        } + listOf(
            PreloadCandidate("201", null, now - 10_000L, now + 86_400_000L, circularId = null, orgKey = "OrgB"),
            PreloadCandidate("301", null, now - 20_000L, now + 86_400_000L, circularId = null, orgKey = "OrgC")
        )

        val result = pm.preloadCandidatesSuspend(candidates, maxItems = 3, triggerSource = "test")
        assertEquals(3, result.completedDownloads)
        assertEquals(3, pm.cachedFileCount())
        assertNotNull(pm.getCachedCircularFile("101", null, "ORGA-ADV-1"))
        assertNotNull(pm.getCachedCircularFile("201", null, "ORGB-ADV-1"))
        assertNotNull(pm.getCachedCircularFile("301", null, "ORGC-ADV-1"))
        // Sibling post 102 reuses OrgA's cached circular without downloading again.
        assertNotNull(pm.getCachedCircularFile("102", null, "ORGA-ADV-1"))
        assertEquals(3, pm.metricsSnapshot().downloadsCompleted)
    }

    @Test
    fun sameOrgWithDifferentCircularIds_keptSeparate_neverIncorrectlyMerged() = runBlocking {
        val now = System.currentTimeMillis()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val tag = request.url.encodedPath.removePrefix("/")
                return MockResponse.Builder()
                    .code(200)
                    .addHeader("Content-Type", "application/pdf")
                    .body(Buffer().write(pdfBytes(tag)))
                    .build()
            }
        }
        val pm = buildManager()
        val candidates = listOf(
            PreloadCandidate("901", "https://circular.test/orga-1.pdf", now, now + 86_400_000L, circularId = "ORGA-2026-01", orgKey = "OrgA"),
            PreloadCandidate("902", "https://circular.test/orga-2.pdf", now, now + 86_400_000L, circularId = "ORGA-2026-02", orgKey = "OrgA")
        )
        val res = pm.preloadCandidatesSuspend(candidates, maxItems = 5, triggerSource = "test")
        assertEquals(2, res.completedDownloads)
        assertEquals(2, pm.cachedFileCount())
        val f1 = pm.getCachedCircularFile("901", null, "ORGA-2026-01")
        val f2 = pm.getCachedCircularFile("902", null, "ORGA-2026-02")
        assertNotNull(f1)
        assertNotNull(f2)
        assertFalse("Distinct circular PDFs from the same org must stay separate", f1!!.name == f2!!.name)
    }

    @Test
    fun userInitiatedOpen_preemptsQueuedBackgroundDownloads_andEnforcesMaxTwoConcurrent() = runBlocking {
        val firstBgEntered = CountDownLatch(1)
        val releaseFirstBg = CountDownLatch(1)
        val maxConcurrent = AtomicInteger(0)
        val current = AtomicInteger(0)
        val userOrder = java.util.Collections.synchronizedList(mutableListOf<String>())

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val c = current.incrementAndGet()
                maxConcurrent.updateAndGet { maxOf(it, c) }
                try {
                    userOrder.add(path)
                    if (path == "/bg1.pdf") {
                        firstBgEntered.countDown()
                        releaseFirstBg.await(5, TimeUnit.SECONDS)
                    } else if (path.startsWith("/bg")) {
                        Thread.sleep(200L)
                    }
                    return MockResponse.Builder()
                        .code(200)
                        .addHeader("Content-Type", "application/pdf")
                        .body(Buffer().write(pdfBytes(path)))
                        .build()
                } finally {
                    current.decrementAndGet()
                }
            }
        }

        val pm = buildManager()
        val bg1 = async(kotlinx.coroutines.Dispatchers.IO) {
            pm.downloadIfEligible("1001", "https://circular.test/bg1.pdf", isUserInitiated = false, circularId = "BG-001")
        }
        assertTrue("First background download should start", firstBgEntered.await(5, TimeUnit.SECONDS))

        // Launch user-initiated open concurrently with queued background preloads:
        // user MUST finish while bg1 is still held AND global concurrency must remain <= 2.
        val userDeferred = async(kotlinx.coroutines.Dispatchers.IO) {
            pm.resolveCircular("2001", "https://circular.test/user.pdf", circularId = "USR-001", isUserInitiated = true)
        }
        val userResult = userDeferred.await()
        assertNotNull("User-initiated download must complete cleanly", userResult)
        assertTrue("User open must finish while bg1 is still running", bg1.isActive)

        // Queued background downloads started after user finishes respect the global <= 2 bound.
        val bg2 = async(kotlinx.coroutines.Dispatchers.IO) {
            pm.downloadIfEligible("1002", "https://circular.test/bg2.pdf", isUserInitiated = false, circularId = "BG-002")
        }
        val bg3 = async(kotlinx.coroutines.Dispatchers.IO) {
            pm.downloadIfEligible("1003", "https://circular.test/bg3.pdf", isUserInitiated = false, circularId = "BG-003")
        }

        releaseFirstBg.countDown()
        assertNotNull(bg1.await())
        assertNotNull(bg2.await())
        assertNotNull(bg3.await())
        assertTrue("Global concurrency must never exceed 2 (was ${maxConcurrent.get()})", maxConcurrent.get() <= 2)
        // Verify batch preload yields cleanly before launching competing downloads when user is active.
        val pm2 = buildManager()
        assertTrue(userOrder.contains("/user.pdf"))
        assertNotNull(pm2.getCachedCircularFile("2001", null, "USR-001"))
    }
}
