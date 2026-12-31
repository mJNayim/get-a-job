package com.getajob.tracker.domain

import com.getajob.tracker.data.remote.ApplicantCopyDownloadState
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveException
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

class PassI42AcceptanceTest {

    private val customActionFormHtml = """
        <form action="do_copy.php" method="post">
          <input type="hidden" name="csrf_token" value="SYNTH_CSRF_42">
          <input type="text" name="user_id" required>
          <input type="password" name="password" required>
          <button name="submit" type="submit" value="Download">Login</button>
        </form>
    """.trimIndent()

    @Test
    fun applicantCopy_customAction_csrf_cookies_andOctetStreamPdf() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i42_ok").toFile()
        try {
            val base = server.url("/drive2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val validPdf = "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n"
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Set-Cookie", "PHPSESSID=SYNTHSESS42; Path=/"),
                    body = customActionFormHtml
                )
            )
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/octet-stream"),
                    body = validPdf
                )
            )

            val dest = File(tempDir, "applicant_copy.pdf")
            val res = client.downloadApplicantCopy(base, "syn1234", "SYNTHPW", dest)
            assertTrue("Expected Downloaded, got $res", res is ApplicantCopyDownloadState.Downloaded)
            assertTrue(dest.exists())

            server.takeRequest() // GET
            val postReq = server.takeRequest()
            assertEquals("POST", postReq.method)
            assertEquals("/drive2026/do_copy.php", postReq.target)
            assertEquals("PHPSESSID=SYNTHSESS42", postReq.headers["Cookie"])
            val body = postReq.body?.utf8().orEmpty()
            assertTrue(body.contains("csrf_token=SYNTH_CSRF_42"))
            assertTrue(body.contains("user_id=SYN1234"))
            assertTrue(body.contains("password=SYNTHPW"))
            assertTrue(body.contains("submit=Download"))
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun applicantCopy_rejectsHtmlMasqueradingAsPdf_truncatedPdf_crossOriginAction_and503() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i42_err").toFile()
        try {
            val base = server.url("/sbc2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val stdForm = """
                <form action="applicantcopy.php" method="post">
                  <input type="text" name="user_id"><input type="password" name="password">
                  <button name="submit" type="submit">Login</button>
                </form>
            """.trimIndent()

            // 1. HTML claiming to be application/pdf
            val htmlFake = File(tempDir, "fake.pdf")
            server.enqueue(MockResponse(code = 200, body = stdForm))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "<html><body>Server error</body></html>"
                )
            )
            val fakeRes = client.downloadApplicantCopy(base, "U1", "P1", htmlFake)
            assertTrue(fakeRes is ApplicantCopyDownloadState.UnexpectedResponse)
            assertFalse("Must never save HTML as .pdf", htmlFake.exists())

            // 2. Truncated PDF (< min bytes)
            val trunc = File(tempDir, "trunc.pdf")
            server.enqueue(MockResponse(code = 200, body = stdForm))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4"
                )
            )
            assertTrue(client.downloadApplicantCopy(base, "U1", "P1", trunc) is ApplicantCopyDownloadState.UnexpectedResponse)

            // 3. Cross-origin form action rejected strictly
            val evilForm = """
                <form action="https://evil.example.com/steal.php" method="post">
                  <input type="text" name="user_id"><input type="password" name="password">
                </form>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = evilForm))
            assertTrue(client.downloadApplicantCopy(base, "U1", "P1", trunc) is ApplicantCopyDownloadState.UnexpectedResponse)

            // 4. HTTP 503 -> PortalUnavailable
            server.enqueue(MockResponse(code = 503, body = "Unavailable"))
            assertTrue(client.downloadApplicantCopy(base, "U1", "P1", trunc) is ApplicantCopyDownloadState.PortalUnavailable)

            // 5. Generic HTML containing "not found" does NOT falsely classify as LoginFailed
            assertFalse(client.looksLikeInvalidLogin("<!-- icon not found --><p>Please try again</p>"))
            assertTrue(client.looksLikeInvalidLogin("<div class='alert'>Error! Invalid User!</div>"))
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun applicantCopy_followsSameOriginJsRedirect_andRejectsCrossOriginRedirect() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i42_redir").toFile()
        try {
            val base = server.url("/hed2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val stdForm = """
                <form action="applicantcopy.php" method="post">
                  <input type="text" name="user_id"><input type="password" name="password">
                </form>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = stdForm))
            server.enqueue(MockResponse(code = 200, body = """<script>window.location='downloads/copy.pdf';</script>"""))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = "%PDF-1.4\n1 0 obj <<>> endobj\n%%EOF\n"
                )
            )
            val okFile = File(tempDir, "js_copy.pdf")
            assertTrue(client.downloadApplicantCopy(base, "U1", "P1", okFile) is ApplicantCopyDownloadState.Downloaded)
            assertTrue(okFile.exists())

            // Cross-origin redirect link rejected cleanly
            assertEquals(
                null,
                client.extractPdfDownloadLink("""<a href="https://other.example.com/copy.pdf">PDF</a>""", base, base)
            )
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun portalAdapterRegistry_selectsTeletalkOnlyForRecruitmentSubdomains() {
        assertTrue(PortalAdapterRegistry.resolve("https://sbc.teletalk.com.bd/sbc2026/", DocumentStage.APPLICANT_COPY) is TeletalkApplicantCopyAdapter)
        assertTrue(PortalAdapterRegistry.resolve("https://sbc.teletalk.com.bd/sbc2026/", DocumentStage.ADMIT_CARD) is TeletalkApplicantCopyAdapter)
        assertTrue(PortalAdapterRegistry.resolve("https://alljobs.teletalk.com.bd/", DocumentStage.APPLICANT_COPY) is AlljobsPublicPortalAdapter)
        assertTrue(PortalAdapterRegistry.resolve("https://alljobs.teletalk.com.bd/", DocumentStage.ADMIT_CARD) is AlljobsPublicPortalAdapter)
        assertTrue(PortalAdapterRegistry.resolve("https://sbc.teletalk.com.bd/sbc2026/", DocumentStage.CIRCULAR) is AlljobsPublicPortalAdapter)
    }

    @Test
    fun universalDocumentSearch_matchesSafeMetadata_andNeverMatchesPasswordsOrUserIds() {
        assertTrue(
            UniversalDocumentSearchHelper.matches(
                query = "sbc typist",
                orgName = "Sadharan Bima Corporation",
                shortName = "SBC",
                postTitle = "Office Assistant Cum-Computer Typist",
                docTypeLabel = "User ID and Password",
                fileName = "User ID and Password"
            )
        )
        assertTrue(
            UniversalDocumentSearchHelper.matches(
                query = "applicant pdf",
                orgName = "BEPZA",
                shortName = "BEPZA",
                postTitle = "Office Sohayok",
                docTypeLabel = "Applicant Copy",
                fileName = "Applicant_Copy.pdf"
            )
        )
        // Security invariant: sensitive values are never passed/indexed, so searching them MUST NOT match!
        assertFalse(
            UniversalDocumentSearchHelper.matches(
                query = "SECRETPW99",
                orgName = "BEPZA",
                shortName = "BEPZA",
                postTitle = "Office Sohayok",
                docTypeLabel = "User ID and Password",
                fileName = "User ID and Password"
            )
        )
        assertTrue(
            UniversalDocumentSearchHelper.matches(
                query = "",
                orgName = "BEPZA",
                shortName = "BEPZA",
                postTitle = "Office Sohayok",
                docTypeLabel = "Circular",
                fileName = "Circular.pdf"
            )
        )
    }

    @Test
    fun pipelineSearch_filtersTabAndQuery_andRestoresFullOrderWhenCleared() {
        data class Item(val status: ApplicationStatus, val text: String)
        val items = listOf(
            Item(ApplicationStatus.SAVED, "SBC Assistant Programmer"),
            Item(ApplicationStatus.SAVED, "LGED Upper Division Assistant"),
            Item(ApplicationStatus.APPLIED, "CCFFD Office Support Staff")
        )
        val savedMatch = PipelineFilterHelper.filterByTabAndQuery(items, { it.status }, ApplicationsTab.SAVED, "lged") { it.text }
        assertEquals(1, savedMatch.size)
        assertEquals("LGED Upper Division Assistant", savedMatch.first().text)

        val restored = PipelineFilterHelper.filterByTabAndQuery(items, { it.status }, ApplicationsTab.SAVED, "") { it.text }
        assertEquals(2, restored.size)
        assertEquals("SBC Assistant Programmer", restored.first().text)

        val activeStatusMatch = PipelineFilterHelper.filterByTabAndQuery(items, { it.status }, ApplicationsTab.ACTIVE, "applied ccffd") { it.text }
        assertEquals(1, activeStatusMatch.size)
    }

    @Test
    fun googleDriveAccountIdentity_parsesVerifiedUserAndRejects401() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val api = GoogleDriveApiClient(
                apiBaseUrl = server.url("/drive/v3").toString().trimEnd('/'),
                uploadBaseUrl = server.url("/upload/drive/v3").toString().trimEnd('/'),
                requireHttpsSessionUrl = false
            )
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/json"),
                    body = """{"user":{"emailAddress":"synth@example.com","displayName":"Synth User"}}"""
                )
            )
            val user = api.getAccountIdentity("SYNTH_TOKEN")
            assertEquals("synth@example.com", user.emailAddress)
            assertEquals("Synth User", user.displayName)
            val req = server.takeRequest()
            assertEquals("/drive/v3/about?fields=user%28emailAddress%2CdisplayName%29", req.target)

            server.enqueue(MockResponse(code = 401, body = "{}"))
            var gotAuthExpired = false
            try {
                api.getAccountIdentity("EXPIRED")
            } catch (_: GoogleDriveException.AuthExpired) {
                gotAuthExpired = true
            }
            assertTrue(gotAuthExpired)
        } finally {
            server.close()
        }
    }
}
