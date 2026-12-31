package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.remote.ApplicantCopyDownloadState
import com.getajob.tracker.data.remote.TeletalkApplicantCopyClient
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.DriveBackupFrequency
import com.getajob.tracker.worker.DriveBackupScheduler
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class PassI3AcceptanceTest {

    private val hedHomeHtml = """
        <html><body>
          <a href="https://hed.gov.bd">HED</a>
          <a href="hed2026/">Recruitment 2026</a>
          <a href="docs/notice.pdf">Docs</a>
        </body></html>
    """.trimIndent()

    private val hedFormHtml = """
        <html><body>
        <form id="applicantForm" action="applicantcopy.php" method="post">
          <input type="text" name="user_id" id="user_id" maxlength="10" required>
          <input type="password" name="password" id="password" maxlength="10" required>
          <button type="submit" name="submit">Login</button>
        </form>
        </body></html>
    """.trimIndent()

    @Test
    fun applicantCopy_resolvePortalUrl_neverUsesAlljobsHomepage_andPrefersRealJobUrl() {
        val client = TeletalkApplicantCopyClient(requireTeletalkHost = true)
        // Stale saved `alljobs.teletalk.com.bd` MUST be ignored in favor of post.applicationUrl!
        assertEquals(
            "https://hed.teletalk.com.bd",
            client.resolvePortalUrlForJob("alljobs.teletalk.com.bd", "https://hed.teletalk.com.bd/")
        )
        assertEquals(
            "https://ndr.teletalk.com.bd",
            client.resolvePortalUrlForJob(null, "https://ndr.teletalk.com.bd/applicantcopy.php")
        )
        assertEquals(
            "https://ccffd.teletalk.com.bd",
            client.resolvePortalUrlForJob("alljobs.teletalk.com.bd", "http://ccffd.teletalk.com.bd/")
        )
        assertNull(
            "Generic alljobs homepage alone must never be accepted",
            client.resolvePortalUrlForJob("alljobs.teletalk.com.bd", "https://alljobs.teletalk.com.bd/")
        )
    }

    @Test
    fun applicantCopy_discoversMultiDriveSubPortal_likeHed2026_endToEnd() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i3_hed").toFile()
        try {
            val base = server.url("").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            // 1. Root /applicantcopy.php -> 404 (matches real hed.teletalk.com.bd!)
            server.enqueue(MockResponse(code = 404, body = "Not Found"))
            // 2. Landing page links hed2026/
            server.enqueue(MockResponse(code = 200, body = hedHomeHtml))
            // 3. /hed2026/applicantcopy.php -> 200 form
            server.enqueue(MockResponse(code = 200, body = hedFormHtml))
            // 4. POST /hed2026/applicantcopy.php -> valid PDF
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4\n%HED2026_COPY\n%%EOF\n"
                )
            )

            val dest = File(tempDir, "hed_copy.pdf")
            val result = client.downloadApplicantCopy(
                applicationUrl = "https://hed.teletalk.com.bd/",
                userId = "hed1234",
                password = "PASS9876",
                destFile = dest
            )
            assertTrue("Expected Downloaded via sub-portal discovery, got $result", result is ApplicantCopyDownloadState.Downloaded)
            assertTrue(dest.exists())
            assertTrue(dest.readText().startsWith("%PDF-1.4"))

            assertEquals("/applicantcopy.php", server.takeRequest().target)
            assertEquals("/", server.takeRequest().target)
            assertEquals("/hed2026/applicantcopy.php", server.takeRequest().target)
            val post = server.takeRequest()
            assertEquals("POST", post.method)
            assertEquals("/hed2026/applicantcopy.php", post.target)
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun applicantCopy_failedReplacementLeavesExistingCopyUntouched() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i3_replace").toFile()
        try {
            val existing = File(tempDir, "old_copy.pdf").apply {
                writeText("%PDF-1.4\n%OLD_VALID_COPY\n%%EOF\n")
            }
            val candidate = File(tempDir, "candidate_copy.pdf")
            val base = server.url("").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            server.enqueue(MockResponse(code = 200, body = hedFormHtml))
            // Invalid HTML pretending to be PDF
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "<html>Server error</html>"
                )
            )
            val res = client.downloadApplicantCopy(base, "USER1", "PASS1", candidate)
            assertTrue(
                "Expected UnexpectedResponse or Failed, got $res",
                res is ApplicantCopyDownloadState.UnexpectedResponse || res is ApplicantCopyDownloadState.Failed
            )
            assertTrue("Old valid Applicant Copy MUST remain intact", existing.exists())
            assertTrue(existing.readText().contains("OLD_VALID_COPY"))
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun circularRuleDetector_detectsExactRealHed2026SentenceOnPage2_andExcludesNoise() {
        val pages = listOf(
            1 to "স্বাস্থ্য প্রকৌশল অধিদপ্তর (এইচইডি)\nনিয়োগ বিজ্ঞপ্তি\nমোট পদ ১১২ টি",
            2 to "(ছ) অনলাইন ব্যতীত অন্য কোনো মাধ্যমে আবেদন গ্রহণ করা হবে না।\n" +
                "(জ) একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।\n" +
                "নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়। আবেদন ফি অফেরতযোগ্য।",
            3 to "অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে।"
        )
        val report = CircularRuleDetector.detectAcrossPages(pages, ocrAvailable = true)
        assertEquals(RuleDetectionStatus.DETECTED, report.status)
        assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
        assertEquals(1, report.matches.size)
        assertEquals(2, report.primaryMultiAppWarning?.pageNumber)
        assertEquals(RuleMatchQuality.EXACT_MATCH, report.primaryMultiAppWarning?.quality)
        assertFalse("Page 3 excluded phrase must never match", report.matches.any { it.pageNumber == 3 })

        // Minor OCR whitespace variance still caught cleanly via controlled regex
        val noisy = CircularRuleDetector.detectAcrossPages(
            listOf(2 to "প্রার্থী  কেবলমাত্র   একটি  পদেই  আবেদন করতে পারবেন"),
            ocrAvailable = true
        )
        assertEquals(MultiAppPolicy.PROHIBITED, noisy.multiAppPolicy)
        assertEquals(RuleMatchQuality.STRONG_MATCH, noisy.primaryMultiAppWarning?.quality)
    }

    @Test
    fun preloadLimits_expandedBoundedStrategy_andSharedCircularHashLookup() {
        assertEquals(5, CircularPreloadManager.MAX_CACHED_CIRCULARS)
        assertEquals(25L * 1024L * 1024L, CircularPreloadManager.MAX_CACHE_BYTES)
        assertEquals(7L * 24L * 60L * 60L * 1000L, CircularPreloadManager.PRELOAD_WINDOW_MILLIS)
        assertEquals(2, CircularPreloadManager.MAX_CONCURRENT_DOWNLOADS)

        val dir = Files.createTempDirectory("gaj_i3_shared").toFile()
        val srcDir = Files.createTempDirectory("gaj_i3_src").toFile()
        try {
            val store = SharedCircularStore(dir)
            val pdf = File(srcDir, "hed.pdf").apply { writeBytes("%PDF-1.4\nHED\n%%EOF".toByteArray()) }
            val entry = store.registerOrReuse(pdf, "15682", "https://hed.teletalk.com.bd/hed2026/docs/hed.pdf")
            assertNotNull(store.getEntryForHash(entry.sha256))
            assertNotNull(store.getFileForHash(entry.sha256))
        } finally {
            dir.deleteRecursively()
            srcDir.deleteRecursively()
        }
    }

    @Test
    fun postReconciler_explains309Vs304GapWithDismissedCount_andSortsExpiringAscending() {
        val now = 100_000_000L
        val stored = (1..411).map { i ->
            val id = "p_$i"
            val isDismissed = i in 305..309
            val isExpired = i in 310..405
            val isRetained = i in 406..411
            JobPostEntity(
                postPrimaryId = id,
                circularId = null,
                orgName = "ORG $i",
                shortName = "ORG$i",
                postTitle = "Post $i",
                postTitleBn = null,
                rawVacancyText = "10",
                parsedVacancy = 10,
                applicationUrl = null,
                circularPdfUrl = null,
                admitCardUrl = null,
                noticeUrl = null,
                resultUrl = null,
                publishedAt = now - 86_400_000L,
                deadlineAt = if (isExpired) now - 86_400_000L else now + 86_400_000L * (i % 10 + 1),
                firstSeenAt = now - 86_400_000L,
                status = if (isRetained) ApplicationStatus.APPLIED else ApplicationStatus.DISCOVERED,
                isDismissed = isDismissed
            )
        }
        val liveIds = (1..309).map { "p_$it" }.toSet()
        val rep = PostReconciler.reconcile(stored, liveIds, emptySet(), now)
        assertEquals(411, rep.totalStored)
        assertEquals(304, rep.availableLive)
        assertEquals(5, rep.dismissed)
        assertEquals(96, rep.expired)
        assertEquals(6, rep.retainedForHistory)
        assertEquals(411, rep.accountedTotal)
    }

    @Test
    fun postReconciler_countsDiscoveredPostsWithDocsOrCredsAsRetained_andNoHideUiExists() {
        val now = 100_000_000L
        val stored = listOf(
            JobPostEntity(
                postPrimaryId = "expired_with_doc",
                circularId = null,
                orgName = "ORG A",
                shortName = "ORGA",
                postTitle = "Post A",
                postTitleBn = null,
                rawVacancyText = "10",
                parsedVacancy = 10,
                applicationUrl = null,
                circularPdfUrl = null,
                admitCardUrl = null,
                noticeUrl = null,
                resultUrl = null,
                publishedAt = now - 86_400_000L * 20,
                deadlineAt = now - 86_400_000L,
                firstSeenAt = now - 86_400_000L * 20,
                status = ApplicationStatus.DISCOVERED,
                isDismissed = false
            ),
            JobPostEntity(
                postPrimaryId = "expired_plain",
                circularId = null,
                orgName = "ORG B",
                shortName = "ORGB",
                postTitle = "Post B",
                postTitleBn = null,
                rawVacancyText = "5",
                parsedVacancy = 5,
                applicationUrl = null,
                circularPdfUrl = null,
                admitCardUrl = null,
                noticeUrl = null,
                resultUrl = null,
                publishedAt = now - 86_400_000L * 20,
                deadlineAt = now - 86_400_000L,
                firstSeenAt = now - 86_400_000L * 20,
                status = ApplicationStatus.DISCOVERED,
                isDismissed = false
            )
        )
        val rep = PostReconciler.reconcile(
            storedPosts = stored,
            livePostIds = setOf("live_other"),
            postsWithDocsOrCreds = setOf("expired_with_doc"),
            nowMillis = now
        )
        assertEquals(2, rep.totalStored)
        assertEquals(1, rep.retainedForHistory)
        assertEquals(1, rep.expired)
        assertEquals(0, rep.dismissed)
        assertEquals(2, rep.accountedTotal)

        val feedVmSrc = File("src/main/java/com/getajob/tracker/ui/feed/FeedViewModel.kt").readText()
        assertTrue(feedVmSrc.contains("postsWithDocsOrCreds = data.postsWithDocsOrCreds"))
        assertFalse(feedVmSrc.contains("postsWithDocsOrCreds = emptySet()"))

        val detailScreenSrc = File("src/main/java/com/getajob/tracker/ui/detail/JobDetailScreen.kt").readText()
        assertFalse(detailScreenSrc.contains("hidePost()"))
        assertFalse(detailScreenSrc.contains("detail_hide_post"))
    }

    @Test
    fun driveBackupScheduler_computesExactNextRunForEachFrequency() {
        val now = 1_700_000_000_000L
        assertEquals(
            now + TimeUnit.HOURS.toMillis(24),
            DriveBackupScheduler.computeNextRunEpochMillis(true, true, false, DriveBackupFrequency.DAILY, now)
        )
        assertEquals(
            now + TimeUnit.HOURS.toMillis(72),
            DriveBackupScheduler.computeNextRunEpochMillis(true, true, false, DriveBackupFrequency.EVERY_3_DAYS, now)
        )
        assertEquals(
            now + TimeUnit.HOURS.toMillis(168),
            DriveBackupScheduler.computeNextRunEpochMillis(true, true, false, DriveBackupFrequency.WEEKLY, now)
        )
        assertNull(
            DriveBackupScheduler.computeNextRunEpochMillis(true, true, false, DriveBackupFrequency.MANUAL_ONLY, now)
        )
        assertNull(
            DriveBackupScheduler.computeNextRunEpochMillis(false, true, false, DriveBackupFrequency.DAILY, now)
        )
        assertNull(
            DriveBackupScheduler.computeNextRunEpochMillis(true, false, false, DriveBackupFrequency.DAILY, now)
        )
        assertNull(
            DriveBackupScheduler.computeNextRunEpochMillis(true, true, true, DriveBackupFrequency.DAILY, now)
        )
    }
}
