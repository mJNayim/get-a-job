package com.getajob.tracker.domain

import com.getajob.tracker.data.remote.ApplicantCopyDownloadState
import com.getajob.tracker.data.remote.TeletalkApplicantCopyClient
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Headers.Companion.headersOf
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PassI4AcceptanceTest {

    @Test
    fun applicantCopyEndpointResolver_handlesAllFiveVerifiedTeletalkPortals() {
        val client = TeletalkApplicantCopyClient(requireTeletalkHost = true)

        assertEquals(
            "https://acc.teletalk.com.bd/acc_2026/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("https://acc.teletalk.com.bd/acc_2026/")
        )
        assertEquals(
            "https://bepza.teletalk.com.bd/bepza202611/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("https://bepza.teletalk.com.bd/bepza202611/apply.php")
        )
        assertEquals(
            "https://hed.teletalk.com.bd/hed2026/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("https://hed.teletalk.com.bd/hed2026")
        )
        assertEquals(
            "https://ndr.teletalk.com.bd/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("https://ndr.teletalk.com.bd/")
        )
        assertEquals(
            "https://ccffd.teletalk.com.bd/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("http://ccffd.teletalk.com.bd/index.php")
        )

        // Reject unsafe / unrelated / generic alljobs endpoints
        assertNull(client.resolveApplicantCopyEndpoint("https://alljobs.teletalk.com.bd/"))
        assertNull(client.resolveApplicantCopyEndpoint("https://evil.example.com/acc_2026/"))
        assertNull(client.resolveApplicantCopyEndpoint("javascript:alert(1)"))
    }

    @Test
    fun applicantCopy_postsDirectlyInsideSubdirectoryWithoutRoot404Fallback() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i4_subdir").toFile()
        try {
            val base = server.url("/acc_2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val formHtml = """
                <form action="applicantcopy.php" method="post">
                  <input type="text" name="user_id">
                  <input type="password" name="password">
                </form>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = formHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4\n%ACC_2026_COPY\n%%EOF\n"
                )
            )

            val dest = File(tempDir, "acc_copy.pdf")
            val res = client.downloadApplicantCopy(
                applicationUrl = "https://acc.teletalk.com.bd/acc_2026/",
                userId = "ACC1234",
                password = "PASS9999",
                destFile = dest
            )
            assertTrue("Expected Downloaded directly from /acc_2026/applicantcopy.php, got $res", res is ApplicantCopyDownloadState.Downloaded)
            assertEquals("/acc_2026/applicantcopy.php", server.takeRequest().target)
            assertEquals("/acc_2026/applicantcopy.php", server.takeRequest().target)
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun circularRuleDetector_passI4_matchesExactAndHedVariant_rejectsExclusions() {
        val target = "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।"
        val hed = "(জ) একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।"

        val r1 = CircularRuleDetector.detectAcrossPages(listOf(2 to target), ocrAvailable = true)
        assertEquals(MultiAppPolicy.PROHIBITED, r1.multiAppPolicy)
        assertEquals(RuleMatchQuality.EXACT_MATCH, r1.primaryMultiAppWarning?.quality)

        val r2 = CircularRuleDetector.detectAcrossPages(listOf(2 to hed), ocrAvailable = true)
        assertEquals(MultiAppPolicy.PROHIBITED, r2.multiAppPolicy)
        assertEquals(RuleMatchQuality.EXACT_MATCH, r2.primaryMultiAppWarning?.quality)
        assertEquals(2, r2.primaryMultiAppWarning?.pageNumber)

        val neg = listOf(
            1 to "অসম্পূর্ণ আবেদন বাতিল বলে গণ্য হবে।",
            2 to "আবেদন ফি অফেরতযোগ্য।",
            3 to "নির্ধারিত তারিখের পরে আবেদন গ্রহণযোগ্য নয়।"
        )
        val rNeg = CircularRuleDetector.detectAcrossPages(neg, ocrAvailable = true)
        assertEquals(MultiAppPolicy.NOT_VERIFIED, rNeg.multiAppPolicy)
        assertTrue(rNeg.matches.isEmpty())
    }

    @Test
    fun bundledBengaliModelAssetExists_andHasExpectedSize() {
        val asset = File("src/main/assets/tessdata/ben.traineddata")
        assertTrue("Bundled offline Bengali traineddata must exist in APK assets", asset.exists())
        assertTrue("Bundled Bengali model must be non-trivial", asset.length() >= 500_000L)
        assertFalse(asset.length() > 20L * 1024L * 1024L)
    }
}
