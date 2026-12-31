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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PassI41AcceptanceTest {

    // Exact verified structure from live https://sbc.teletalk.com.bd/sbc2026/applicantcopy.php
    private val sbcFormHtml = """
        <form id="applicantForm" class="custom-form" action="applicantcopy.php" method="post" style="margin-top:50px">
          <input type="text" name="user_id" id="user_id" maxlength="10" class="form-control textTransform" required autofocus>
          <input type="password" name="password" id="password" maxlength="10" class="form-control" required>
          <button name="submit" type="submit" id="submit" data-submit="...Sending">Login</button>
        </form>
    """.trimIndent()

    @Test
    fun sbc_endpointResolution_usesExactSubdirectory() {
        val client = TeletalkApplicantCopyClient(requireTeletalkHost = true)
        assertEquals(
            "https://sbc.teletalk.com.bd/sbc2026/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("https://sbc.teletalk.com.bd/sbc2026/")
        )
        assertEquals(
            "https://sbc.teletalk.com.bd/sbc2026/applicantcopy.php",
            client.resolveApplicantCopyEndpoint("https://sbc.teletalk.com.bd/sbc2026/index.php")
        )
        assertEquals(
            "https://sbc.teletalk.com.bd/sbc2026",
            client.resolvePortalUrlForJob("alljobs.teletalk.com.bd", "https://sbc.teletalk.com.bd/sbc2026/")
        )
    }

    @Test
    fun sbc_mockWebServer_postsExactFields_downloadsValidPdf_andRejectsErrorsSafely() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i41_sbc").toFile()
        try {
            val base = server.url("/sbc2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )

            // 1. Valid PDF download using SBC exact POST params
            server.enqueue(MockResponse(code = 200, body = sbcFormHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4\n%SBC2026_SYNTHETIC_COPY\n%%EOF\n"
                )
            )
            val dest = File(tempDir, "sbc_copy.pdf")
            val ok = client.downloadApplicantCopy(
                applicationUrl = "https://sbc.teletalk.com.bd/sbc2026/",
                userId = "sbc1234",
                password = "SYNTHPASS",
                destFile = dest
            )
            assertTrue("Expected Downloaded, got $ok", ok is ApplicantCopyDownloadState.Downloaded)
            assertTrue(dest.exists())
            assertTrue(dest.readText().startsWith("%PDF-1.4"))
            assertEquals("/sbc2026/applicantcopy.php", server.takeRequest().target)
            val postReq = server.takeRequest()
            assertEquals("POST", postReq.method)
            assertEquals("/sbc2026/applicantcopy.php", postReq.target)
            val body = postReq.body?.utf8().orEmpty()
            assertTrue(body.contains("user_id=SBC1234"))
            assertTrue(body.contains("password=SYNTHPASS"))
            assertTrue(body.contains("submit="))

            // 2. Invalid credentials HTML rejection — old valid copy remains untouched!
            val candidate = File(tempDir, "sbc_candidate.pdf")
            server.enqueue(MockResponse(code = 200, body = sbcFormHtml))
            server.enqueue(MockResponse(code = 200, body = "<html>Invalid User ID or Password!</html>"))
            val bad = client.downloadApplicantCopy(base, "BAD1", "BADPW", candidate)
            assertTrue(bad is ApplicantCopyDownloadState.LoginFailed)
            assertTrue("Existing valid PDF must remain intact", dest.exists())
            assertTrue(dest.readText().contains("SBC2026_SYNTHETIC_COPY"))

            // 3. Empty response rejected cleanly
            server.enqueue(MockResponse(code = 200, body = sbcFormHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = ""
                )
            )
            val empty = client.downloadApplicantCopy(base, "SBC1234", "SYNTHPASS", candidate)
            assertTrue(
                "Expected UnexpectedResponse or Failed, got $empty",
                empty is ApplicantCopyDownloadState.UnexpectedResponse || empty is ApplicantCopyDownloadState.Failed
            )

            // 4. Meta-refresh PDF redirect handled cleanly
            server.enqueue(MockResponse(code = 200, body = sbcFormHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """<html><meta http-equiv="refresh" content="0;url=downloads/sbc_final.pdf"></html>"""
                )
            )
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4\n%SBC_REDIRECT\n%%EOF\n"
                )
            )
            val redirFile = File(tempDir, "sbc_redir.pdf")
            val redir = client.downloadApplicantCopy(base, "SBC1234", "SYNTHPASS", redirFile)
            assertTrue(redir is ApplicantCopyDownloadState.Downloaded)
            assertTrue(redirFile.exists())
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun syntheticSms_ignoresAlljobsFooter_andMatchesSbcApplicationCorrectly() {
        val sms = "Congrats! TEST APPLICANT, payment completed for Assistant Programmer of SBC through . " +
            "User: SBC9988X and Pass: TEST1234. For more jobs, visit http://alljobs.teletalk.com.bd"

        val parsed = SmsPasswordParser.parse(sms)
        assertNotNull(parsed)
        assertEquals("SBC9988X", parsed!!.userId)
        assertEquals("TEST1234", parsed.password)
        assertEquals("SBC", parsed.orgHint)
        assertNull("Generic alljobs footer must NEVER pollute portalHost", parsed.portalHost)

        val sbcJob = JobPostEntity(
            postPrimaryId = "sbc_901",
            circularId = null,
            orgName = "Sadharan Bima Corporation",
            shortName = "SBC",
            postTitle = "Assistant Programmer",
            postTitleBn = null,
            rawVacancyText = "10",
            parsedVacancy = 10,
            applicationUrl = "https://sbc.teletalk.com.bd/sbc2026/",
            circularPdfUrl = null,
            admitCardUrl = null,
            noticeUrl = null,
            resultUrl = null,
            publishedAt = 1000L,
            deadlineAt = 2000L,
            firstSeenAt = 1000L
        )
        val otherJob = sbcJob.copy(
            postPrimaryId = "other_902",
            orgName = "Other Org",
            shortName = "OTH",
            postTitle = "Clerk",
            applicationUrl = "https://other.teletalk.com.bd/"
        )
        val matches = SmsPasswordParser.matchApplications(parsed, sms, listOf(otherJob, sbcJob), emptyMap())
        assertTrue(matches.isNotEmpty())
        assertEquals("sbc_901", matches.first().post.postPrimaryId)
    }
}
