package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.SharedCircularStore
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PassI2AcceptanceTest {

    private val ndrFormHtml = """
        <html><body>
        <form id="applicantForm" action="applicantcopy.php" method="post">
          <input type="hidden" name="csrf_tok" value="abc123">
          <input type="text" name="user_id" id="user_id" maxlength="10" class="textTransform" required>
          <input type="password" name="password" id="password" maxlength="10" required>
          <button name="submit" type="submit">Login</button>
        </form>
        </body></html>
    """.trimIndent()

    @Test
    fun applicantCopyClient_endToEndGetPostPdf_uppercasesUserId_andForwardsHiddenFields() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i2_appcopy").toFile()
        try {
            val base = server.url("").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val pdfPayload = "%PDF-1.4\n%NDR Applicant Copy\n%%EOF\n"
            server.enqueue(MockResponse(code = 200, body = ndrFormHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = pdfPayload
                )
            )

            val dest = File(tempDir, "ndr_copy.pdf")
            val result = client.downloadApplicantCopy(
                applicationUrl = "https://ndr.teletalk.com.bd/applicantcopy.php",
                userId = "wp3b9m4l",
                password = "P356563A",
                destFile = dest
            )
            assertTrue("Expected Downloaded, got $result", result is ApplicantCopyDownloadState.Downloaded)
            assertTrue(dest.exists())
            assertTrue(dest.readText().startsWith("%PDF-1.4"))

            val getReq = server.takeRequest()
            assertEquals("GET", getReq.method)
            assertEquals("/applicantcopy.php", getReq.target)

            val postReq = server.takeRequest()
            assertEquals("POST", postReq.method)
            val body = postReq.body?.utf8().orEmpty()
            assertTrue("user_id must be uppercased", body.contains("user_id=WP3B9M4L"))
            assertTrue("password must be sent", body.contains("password=P356563A"))
            assertTrue("hidden csrf input must be forwarded", body.contains("csrf_tok=abc123"))
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun applicantCopyClient_rejectsInvalidLogin_pausesOnCaptcha_andFollowsMetaRefreshPdf() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i2_err").toFile()
        try {
            val base = server.url("").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )

            // 1. Invalid login HTML
            server.enqueue(MockResponse(code = 200, body = ndrFormHtml))
            server.enqueue(MockResponse(code = 200, body = "<html>Invalid User ID or Password!</html>"))
            val inv = client.downloadApplicantCopy(base, "BADID1", "BADPW1", File(tempDir, "inv.pdf"))
            assertTrue(inv is ApplicantCopyDownloadState.LoginFailed)

            // 2. CAPTCHA present on form page
            server.enqueue(MockResponse(code = 200, body = "<html><div class=\"g-recaptcha\"></div></html>"))
            val cap = client.downloadApplicantCopy(base, "WP3B9M4L", "P356563A", File(tempDir, "cap.pdf"))
            assertTrue(cap is ApplicantCopyDownloadState.UserActionRequired)

            // 3. Meta refresh redirect to PDF
            server.enqueue(MockResponse(code = 200, body = ndrFormHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """<html><head><meta http-equiv="refresh" content="0;url=/dl/copy.pdf"></head></html>"""
                )
            )
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4\n1 0 obj <<>> endobj\n%%EOF\n"
                )
            )
            val metaFile = File(tempDir, "meta.pdf")
            val metaRes = client.downloadApplicantCopy(base, "WP3B9M4L", "P356563A", metaFile)
            assertTrue("Expected meta-refresh download, got $metaRes", metaRes is ApplicantCopyDownloadState.Downloaded)
            assertTrue(metaFile.exists())

            // 4. Verified NDR & CCFFD allowlist patterns
            val strict = TeletalkApplicantCopyClient(requireTeletalkHost = true)
            assertEquals("https://ndr.teletalk.com.bd", strict.normalizePortalBase("https://ndr.teletalk.com.bd/applicantcopy.php"))
            assertEquals("https://ccffd.teletalk.com.bd", strict.normalizePortalBase("http://ccffd.teletalk.com.bd/"))
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun smsPasswordParser_parsesExactBengaliTeletalkPaymentSms_andVariations() {
        val exactSample =
            "JANNATUN NAYIM, এর মাধ্যমে CCFFD এর Office Assistant cum Computer Typist এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: WP3B9M4L এবং পাসওয়ার্ড: P356563A. Powered by Teletalk."

        val parsed = SmsPasswordParser.parse(exactSample)
        assertNotNull("Must parse exact Bengali Teletalk SMS", parsed)
        assertEquals("WP3B9M4L", parsed!!.userId)
        assertEquals("P356563A", parsed.password)
        assertEquals("CCFFD", parsed.orgHint)
        assertEquals("Office Assistant cum Computer Typist", parsed.postTitleHint)
        assertTrue(parsed.hasCredentialData)

        // Variable applicant/org/post/credentials + Bengali danda punctuation
        val variant =
            "TANVIR AHMED, এর মাধ্যমে NDR এর Data Entry Operator এর জন্য পেমেন্ট সম্পন্ন হয়েছে। ইউজার: NDR8821X এবং পাসওয়ার্ড: ZX90PQ12। Powered by Teletalk."
        val p2 = SmsPasswordParser.parse(variant)
        assertNotNull(p2)
        assertEquals("NDR8821X", p2!!.userId)
        assertEquals("ZX90PQ12", p2.password)
        assertEquals("NDR", p2.orgHint)
        assertEquals("Data Entry Operator", p2.postTitleHint)

        // English 16222 format still works cleanly
        val english = "CCFFD: Congrats! Payment received. User ID: AB12CD34, Password: XY56ZW78. Powered by Teletalk."
        val p3 = SmsPasswordParser.parse(english)
        assertNotNull(p3)
        assertEquals("AB12CD34", p3!!.userId)
        assertEquals("XY56ZW78", p3.password)
    }

    @Test
    fun circularRuleDetector_passI2_detectsSingleTargetRuleAndExcludesFourUnrelatedPhrases() {
        // Exact target sentence
        val exact = CircularRuleDetector.detectAcrossPages(
            listOf(2 to "বিজ্ঞপ্তির শর্তাবলী:\nএকজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।"),
            ocrAvailable = true
        )
        assertEquals(RuleDetectionStatus.DETECTED, exact.status)
        assertEquals(MultiAppPolicy.PROHIBITED, exact.multiAppPolicy)
        assertEquals(RuleMatchQuality.EXACT_MATCH, exact.primaryMultiAppWarning?.quality)
        assertEquals(CircularRuleDetectionReport.TARGET_SENTENCE, exact.primaryMultiAppWarning?.phrase)
        assertEquals(2, exact.primaryMultiAppWarning?.pageNumber)

        // Genuine semantic variations
        val variations = listOf(
            "একজন প্রার্থী শুধুমাত্র একটি পদে আবেদন করতে পারবেন।",
            "একজন প্রার্থী কেবলমাত্র একটি পদে আবেদন করতে পারবেন।",
            "একজন প্রার্থী একটির বেশি পদে আবেদন করতে পারবেন না।",
            "একাধিক পদে আবেদন করা যাবে না।"
        )
        for (v in variations) {
            val rep = CircularRuleDetector.detectAcrossPages(listOf(1 to v), ocrAvailable = true)
            assertEquals("Expected PROHIBITED for: $v", MultiAppPolicy.PROHIBITED, rep.multiAppPolicy)
        }

        // Explicitly excluded unrelated instructions — MUST NEVER trigger PROHIBITED or APPROX spam!
        val excluded = listOf(
            "অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে।",
            "আবেদন ফি অফেরতযোগ্য।",
            "অসম্পূর্ণ আবেদন গ্রহণ করা হবে না।",
            "নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়।"
        )
        val excludedReport = CircularRuleDetector.detectAcrossPages(
            excluded.mapIndexed { idx, s -> (idx + 1) to s },
            ocrAvailable = true
        )
        assertEquals(RuleDetectionStatus.NO_MATCH, excludedReport.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, excludedReport.multiAppPolicy)
        assertTrue(excludedReport.matches.isEmpty())

        // Failed OCR returns NOT_VERIFIED honestly
        val failed = CircularRuleDetector.detectAcrossPages(emptyList(), ocrAvailable = true, ocrFailed = true)
        assertEquals(RuleDetectionStatus.OCR_FAILED, failed.status)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, failed.multiAppPolicy)
    }

    @Test
    fun sharedCircularStore_deduplicatesBySha256_reusesOcr_andDeletesOnlyAtZeroRefs() {
        val dir = Files.createTempDirectory("gaj_shared_circ").toFile()
        val srcDir = Files.createTempDirectory("gaj_src_circ").toFile()
        try {
            val store = SharedCircularStore(dir)
            val pdfA = File(srcDir, "ccffd_post1.pdf").apply { writeBytes("%PDF-1.4\nSAME_CCFFD\n%%EOF".toByteArray()) }
            val pdfACopy = File(srcDir, "ccffd_post2.pdf").apply { writeBytes("%PDF-1.4\nSAME_CCFFD\n%%EOF".toByteArray()) }
            val pdfOther = File(srcDir, "ndr_post1.pdf").apply { writeBytes("%PDF-1.4\nDIFFERENT_NDR\n%%EOF".toByteArray()) }

            val e1 = store.registerOrReuse(pdfA, "post_1", "https://alljobs.teletalk.com.bd/media/ccffd.pdf")
            val e2 = store.registerOrReuse(pdfACopy, "post_2", "https://alljobs.teletalk.com.bd/media/ccffd.pdf")
            val e3 = store.registerOrReuse(pdfOther, "post_3", "https://alljobs.teletalk.com.bd/media/ndr.pdf")

            assertEquals("Identical circular content must share SHA-256", e1.sha256, e2.sha256)
            assertNotEquals("Distinct org PDFs must remain separate", e1.sha256, e3.sha256)
            assertEquals("Must store only 2 PDF files for 3 posts", 2, store.pdfFileCount())
            assertEquals(setOf("post_1", "post_2"), e2.referencingPostIds)

            // Save ONE OCR report for the shared hash -> visible to BOTH referencing posts!
            val report = CircularRuleDetector.detectAcrossPages(
                listOf(1 to "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।"),
                ocrAvailable = true
            )
            store.saveOcrReportForHash(e1.sha256, report)
            val allReports = store.allOcrReportsByPostId()
            assertEquals(MultiAppPolicy.PROHIBITED, allReports["post_1"]?.multiAppPolicy)
            assertEquals(MultiAppPolicy.PROHIBITED, allReports["post_2"]?.multiAppPolicy)
            assertNull(allReports["post_3"])

            // Remove post_1 reference -> PDF MUST remain alive because post_2 still references it!
            assertFalse(store.removeReference("post_1"))
            assertNotNull(store.getFileForPost("post_2"))
            assertEquals(2, store.pdfFileCount())

            // Remove post_2 reference -> zero references left -> PDF MUST be deleted!
            assertTrue(store.removeReference("post_2"))
            assertNull(store.getFileForPost("post_2"))
            assertEquals(1, store.pdfFileCount())
        } finally {
            dir.deleteRecursively()
            srcDir.deleteRecursively()
        }
    }

    @Test
    fun postReconciler_reconciles411StoredRecordsAgainst309LiveExactly() {
        val now = 100_000_000L
        val stored = (1..411).map { i ->
            val id = "p_$i"
            val isExpired = i in 310..380
            val isSaved = i in 381..395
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
                deadlineAt = if (isExpired) now - 86_400_000L else now + 86_400_000L * (i % 15 + 1),
                firstSeenAt = now - 86_400_000L,
                status = if (isSaved) ApplicationStatus.SAVED else ApplicationStatus.DISCOVERED
            )
        }
        val liveIds = (1..309).map { "p_$it" }.toSet()
        val report = PostReconciler.reconcile(
            storedPosts = stored,
            livePostIds = liveIds,
            postsWithDocsOrCreds = emptySet(),
            nowMillis = now
        )
        assertEquals(411, report.totalStored)
        assertEquals(309, report.availableLive)
        assertEquals(71, report.expired)
        assertEquals(15, report.retainedForHistory)
        assertEquals(16, report.removedFromSource)
        assertEquals(411, report.accountedTotal)
    }
}
