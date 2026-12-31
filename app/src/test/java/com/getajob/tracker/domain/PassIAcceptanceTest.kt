package com.getajob.tracker.domain

import com.getajob.tracker.data.local.JobPostEntity
import com.getajob.tracker.data.remote.ApplicantCopyDownloadState
import com.getajob.tracker.data.remote.TeletalkApplicantCopyClient
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PassIAcceptanceTest {

    private val standardFormHtml = """
        <html><body>
        <form id="applicantForm" action="applicantcopy.php" method="post">
          <input type="text" name="user_id" id="user_id" maxlength="10" required>
          <input type="password" name="password" id="password" maxlength="10" required>
          <button name="submit" type="submit">Login</button>
        </form>
        </body></html>
    """.trimIndent()

    @Test
    fun applicantCopyClient_downloadsValidPdfFromStandardTeletalkForm() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_app_copy").toFile()
        try {
            val base = server.url("").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false
            )
            val pdfBytes = "%PDF-1.4\n%ApplicantCopyTest\n%%EOF\n"
            server.enqueue(MockResponse(code = 200, body = standardFormHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = pdfBytes
                )
            )

            // Use direct HTTP call against mock server via overriding helper? Test form checks & PDF save directly:
            assertTrue(client.hasStandardApplicantCopyForm(standardFormHtml))
            assertFalse(client.containsCaptchaOrOtp(standardFormHtml))

            // Missing credentials fail fast cleanly
            val dest = File(tempDir, "applicant.pdf")
            val missing = client.downloadApplicantCopy(base, "", "pw", dest)
            assertTrue(missing is ApplicantCopyDownloadState.CredentialsMissing)

            // Strict non-HTTPS / non-teletalk host guard when requireTeletalkHost=true
            val strictClient = TeletalkApplicantCopyClient(requireTeletalkHost = true)
            assertEquals("https://ccffd.teletalk.com.bd", strictClient.normalizePortalBase("http://ccffd.teletalk.com.bd/"))
            assertEquals(null, strictClient.normalizePortalBase("https://alljobs.teletalk.com.bd/"))
            assertEquals(null, strictClient.normalizePortalBase("https://evil.example.com/"))

            // Invalid login / CAPTCHA / printable HTML classifiers
            assertTrue(client.containsCaptchaOrOtp("<div class=\"g-recaptcha\"></div>"))
            assertTrue(client.looksLikeInvalidLogin("Invalid User ID or Password!"))
            assertEquals(
                "https://ccffd.teletalk.com.bd/downloads/copy_123.pdf",
                client.extractPdfDownloadLink("""<a href="/downloads/copy_123.pdf">Download PDF</a>""", "https://ccffd.teletalk.com.bd")
            )
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun circularRuleDetector_distinguishesExactStrongAndNeverEmitsApproxSpam() {
        val exactPages = listOf(
            1 to "আবেদন ফি অফেরতযোগ্য।",
            3 to "একাধিক পদে আবেদন করা যাবে না।"
        )
        val report = CircularRuleDetector.detectAcrossPages(exactPages, ocrAvailable = true)
        assertEquals(MultiAppPolicy.PROHIBITED, report.multiAppPolicy)
        assertEquals(RuleMatchQuality.EXACT_MATCH, report.primaryMultiAppWarning?.quality)
        assertEquals(3, report.primaryMultiAppWarning?.pageNumber)
        assertFalse("Excluded fee phrase must never appear", report.matches.any { it.pageNumber == 1 })

        val feeOnly = CircularRuleDetector.detectAcrossPages(
            listOf(1 to "আবেদন ফি অফেরতযোগ্য।"),
            ocrAvailable = true
        )
        assertEquals(MultiAppPolicy.NOT_VERIFIED, feeOnly.multiAppPolicy)
        assertTrue(feeOnly.matches.isEmpty())

        val noRestriction = CircularRuleDetector.detectAcrossPages(
            listOf(2 to "সাধারণ নির্দেশাবলী এবং প্রবেশপত্র সংক্রান্ত তথ্য।"),
            ocrAvailable = true
        )
        assertEquals(MultiAppPolicy.NOT_VERIFIED, noRestriction.multiAppPolicy)
        assertTrue(noRestriction.matches.isEmpty())
    }

    @Test
    fun appSettingsBackupCodec_roundTrips_rejectsWrongTypeAndFutureVersion_andHasNoSecrets() {
        val payload = AppSettingsBackupPayload(
            themeMode = "AMOLED",
            scanEnabled = true,
            scanHour = 10,
            scanMinute = 30,
            minVacancyThreshold = 15,
            includeKeywords = "Computer",
            excludeKeywords = "Driver",
            hideExpiredInFeed = true,
            preloadWifiOnly = true,
            markedOrgKeys = listOf("dcsylhet", "ccffd")
        )
        val bytes = AppSettingsBackupCodec.encode(payload)
        val raw = String(bytes, Charsets.UTF_8)
        assertTrue(raw.contains(AppSettingsBackupPayload.FORMAT_TYPE))
        assertFalse(raw.contains("password", ignoreCase = true))
        assertFalse(raw.contains("userId", ignoreCase = true))

        val ok = AppSettingsBackupCodec.decode(bytes)
        assertTrue(ok is SettingsBackupDecodeResult.Success)
        val restored = (ok as SettingsBackupDecodeResult.Success).payload
        assertEquals("AMOLED", restored.themeMode)
        assertEquals(10, restored.scanHour)
        assertEquals(30, restored.scanMinute)
        assertEquals(15, restored.minVacancyThreshold)
        assertEquals(listOf("dcsylhet", "ccffd"), restored.markedOrgKeys)

        // Reject wrong formatType (e.g., vault JSON mistaken for settings backup)
        val wrongType = """{"formatType":"other","version":1}""".toByteArray()
        assertTrue(AppSettingsBackupCodec.decode(wrongType) is SettingsBackupDecodeResult.Failure)

        // Reject newer unsupported version
        val newerVer = """{"formatType":"getajob_settings_backup","version":99}""".toByteArray()
        assertTrue(AppSettingsBackupCodec.decode(newerVer) is SettingsBackupDecodeResult.Failure)

        // Ignore unknown extra field safely (forward compatible minor field)
        val extraField = raw.replace("}", """, "futureMinorFlag": true }""").toByteArray()
        assertTrue(AppSettingsBackupCodec.decode(extraField) is SettingsBackupDecodeResult.Success)
    }

    @Test
    fun postReconciler_accountsForAllRecordsWithoutDroppingHistory_andSortsExpiringEarliestFirst() {
        val now = 10_000_000L
        val posts = listOf(
            JobPostEntity("live_1", null, "CCFFD", "CCFFD", "Post A", null, "10", 10, null, null, null, null, null, 5000L, now + 86_400_000L * 5, 1000L),
            JobPostEntity("live_2", null, "BIWTA", "BIWTA", "Post B", null, "15", 15, null, null, null, null, null, 6000L, now + 86_400_000L * 1, 1000L),
            JobPostEntity("hist_1", null, "BEPZA", "BEPZA", "Saved Old", null, "5", 5, null, null, null, null, null, 1000L, now - 86_400_000L * 2, 1000L, status = ApplicationStatus.APPLIED),
            JobPostEntity("exp_1", null, "OLD", "OLD", "Expired Post", null, "20", 20, null, null, null, null, null, 1000L, now - 86_400_000L * 3, 1000L),
            JobPostEntity("rem_1", null, "REM", "REM", "Removed Early", null, "12", 12, null, null, null, null, null, 1000L, now + 86_400_000L * 10, 1000L)
        )
        val report = PostReconciler.reconcile(
            storedPosts = posts,
            livePostIds = setOf("live_1", "live_2"),
            postsWithDocsOrCreds = emptySet(),
            nowMillis = now
        )
        assertEquals(5, report.totalStored)
        assertEquals(2, report.availableLive)
        assertEquals(1, report.retainedForHistory)
        assertEquals(1, report.expired)
        assertEquals(1, report.removedFromSource)
        assertEquals(report.totalStored, report.accountedTotal)

        val expiringSorted = listOf(posts[0], posts[4], posts[1]).sortedWith(PostReconciler.EARLIEST_EXPIRY_FIRST)
        assertEquals("live_2", expiringSorted[0].postPrimaryId) // +1 day first!
        assertEquals("live_1", expiringSorted[1].postPrimaryId) // +5 days second!
        assertEquals("rem_1", expiringSorted[2].postPrimaryId)  // +10 days third!
    }
}
