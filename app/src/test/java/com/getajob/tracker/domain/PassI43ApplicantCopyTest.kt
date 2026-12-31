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

class PassI43ApplicantCopyTest {

    private val sbcLoginFormHtml = """
        <form id="applicantForm" action="applicantcopy.php" method="post">
          <input type="text" name="user_id" required>
          <input type="password" name="password" required>
          <button name="submit" type="submit" id="submit">Login</button>
        </form>
    """.trimIndent()

    private val sbcJsRedirectHtml = """
        <html><body><script>window.location='appcopy.php?data=SYNTH_DATA&info=SYNTH_INFO';</script></body></html>
    """.trimIndent()

    private val sbcViewerPageHtml = """
        <html><body>
          <table><tr><td>Synthetic Applicant Copy</td></tr></table>
          <form method="POST" action="download.php">
            <input type="hidden" name="domHtml" value="&lt;table&gt;&lt;tr&gt;&lt;td&gt;Applicant &amp; Copy&lt;/td&gt;&lt;/tr&gt;&lt;/table&gt;">
            <input type="hidden" name="user_id" value="SYNTH123">
            <button id="download" type="submit">Download</button>
          </form>
          <button type="submit" onclick="download()">Download2</button>
        </body></html>
    """.trimIndent()

    @Test
    fun threeStageSbcFlow_followsAppCopyPhp_preservesPhpSessId_unescapesDomHtml_andSavesValidPdf() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i43_3stage").toFile()
        try {
            val base = server.url("/sbc2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val validPdf = "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\n%%EOF\n"

            // 1. GET form
            server.enqueue(MockResponse(code = 200, body = sbcLoginFormHtml))
            // 2. POST login -> 200 HTML with JS redirect to appcopy.php?data=...&info=...
            server.enqueue(MockResponse(code = 200, body = sbcJsRedirectHtml))
            // 3. GET appcopy.php -> sets PHPSESSID, returns HTML viewer with download.php POST form
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Set-Cookie", "PHPSESSID=SYNTH_PHPSESS_43; Path=/"),
                    body = sbcViewerPageHtml
                )
            )
            // 4. POST download.php -> returns binary PDF
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Content-Type", "application/pdf"),
                    body = validPdf
                )
            )

            val dest = File(tempDir, "sbc_3stage.pdf")
            val res = client.downloadApplicantCopy(base, "synth123", "SYNTHPW", dest, preferredOrgHint = "SBC")
            assertTrue("Expected Downloaded, got $res", res is ApplicantCopyDownloadState.Downloaded)
            assertTrue(dest.exists())
            assertTrue(dest.readText().startsWith("%PDF-1.4"))

            val req1 = server.takeRequest()
            assertEquals("GET", req1.method)
            assertEquals("/sbc2026/applicantcopy.php", req1.target)

            val req2 = server.takeRequest()
            assertEquals("POST", req2.method)
            assertEquals("/sbc2026/applicantcopy.php", req2.target)

            val req3 = server.takeRequest()
            assertEquals("GET", req3.method)
            assertEquals("/sbc2026/appcopy.php?data=SYNTH_DATA&info=SYNTH_INFO", req3.target)

            val req4 = server.takeRequest()
            assertEquals("POST", req4.method)
            assertEquals("/sbc2026/download.php", req4.target)
            assertEquals("PHPSESSID=SYNTH_PHPSESS_43", req4.headers["Cookie"])
            assertTrue(req4.headers["Referer"].orEmpty().contains("/sbc2026/appcopy.php"))
            val dlBody = java.net.URLDecoder.decode(req4.body?.utf8().orEmpty(), "UTF-8")
            assertTrue("domHtml must be HTML-unescaped: $dlBody", dlBody.contains("domHtml=<table><tr><td>Applicant & Copy</td></tr></table>"))
            assertTrue(dlBody.contains("user_id=SYNTH123"))
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun threeStageFlow_rejectsNonPdfHtmlFromDownloadPhp_andCrossOriginFormAction() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_i43_err").toFile()
        try {
            val base = server.url("/sbc2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val dest = File(tempDir, "should_not_exist.pdf")

            // 1. download.php returns HTTP 404 (SBC2026 real behavior!) -> ViewerHtmlReady with HTML & cookies, never saves HTML as .pdf!
            server.enqueue(MockResponse(code = 200, body = sbcLoginFormHtml))
            server.enqueue(MockResponse(code = 200, body = sbcJsRedirectHtml))
            server.enqueue(
                MockResponse(
                    code = 200,
                    headers = headersOf("Set-Cookie", "PHPSESSID=SYNTH_404_FALLBACK; Path=/"),
                    body = sbcViewerPageHtml
                )
            )
            server.enqueue(MockResponse(code = 404, body = "Not Found"))
            val res404 = client.downloadApplicantCopy(base, "U1", "P1", dest)
            assertTrue("Expected ViewerHtmlReady on download.php 404, got $res404", res404 is ApplicantCopyDownloadState.ViewerHtmlReady)
            val ready = res404 as ApplicantCopyDownloadState.ViewerHtmlReady
            assertTrue(ready.viewerUrl.contains("/sbc2026/appcopy.php"))
            assertTrue(ready.sessionCookies.any { it.startsWith("PHPSESSID=") })
            assertFalse("Must never save HTML as .pdf", dest.exists())

            // 2. download.php returns HTML instead of PDF -> ViewerHtmlReady for native PDF rendering!
            server.enqueue(MockResponse(code = 200, body = sbcLoginFormHtml))
            server.enqueue(MockResponse(code = 200, body = sbcJsRedirectHtml))
            server.enqueue(MockResponse(code = 200, body = sbcViewerPageHtml))
            server.enqueue(MockResponse(code = 200, body = "<html>Error generating PDF</html>"))
            val htmlRes = client.downloadApplicantCopy(base, "U1", "P1", dest)
            assertTrue("Expected ViewerHtmlReady, got $htmlRes", htmlRes is ApplicantCopyDownloadState.ViewerHtmlReady)
            assertFalse("Must never save HTML as .pdf", dest.exists())

            // 2. Cross-origin download.php form action rejected strictly
            val evilViewer = """
                <html><body>
                  <form method="POST" action="https://evil.example.com/download.php">
                    <input type="hidden" name="domHtml" value="x">
                  </form>
                </body></html>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = sbcLoginFormHtml))
            server.enqueue(MockResponse(code = 200, body = sbcJsRedirectHtml))
            server.enqueue(MockResponse(code = 200, body = evilViewer))
            val evilRes = client.downloadApplicantCopy(base, "U1", "P1", dest)
            assertTrue("Expected UnexpectedResponse, got $evilRes", evilRes is ApplicantCopyDownloadState.UnexpectedResponse)
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun jsRedirectFilter_ignoresNavPages_andRanksMultiDriveSubPortalsByOrgHint() {
        val client = TeletalkApplicantCopyClient(requireTeletalkHost = false)
        assertNull(client.extractPdfDownloadLink("<script>window.location='index.php';</script>", "https://x.test/sbc2026"))
        assertNull(client.extractPdfDownloadLink("<script>window.location='payment.php';</script>", "https://x.test/sbc2026"))
        assertNull(client.extractPdfDownloadLink("<script>window.location='applicantcopy.php';</script>", "https://x.test/sbc2026"))
        assertEquals(
            "https://x.test/sbc2026/appcopy.php?data=1&info=2",
            client.extractPdfDownloadLink("<script>window.location='appcopy.php?data=1&info=2';</script>", "https://x.test/sbc2026")
        )

        val sbcHome = """<a href="msw2026/">MSW</a><a href="sbc2026/">SBC</a><a href="msw2024/">Old</a>"""
        assertEquals("sbc2026", client.discoverSubPortalPaths(sbcHome, preferredOrgHint = "SBC").first())

        val hedHome = """<a href="msw2026/">MSW</a><a href="hed2026/">HED</a>"""
        assertEquals("hed2026", client.discoverSubPortalPaths(hedHome, preferredOrgHint = "HED").first())

        val bepzaHome = """<a href="epz_jashore/">EPZ</a><a href="bepza202604/">Old</a><a href="bepza202611/">New</a>"""
        assertEquals("bepza202611", client.discoverSubPortalPaths(bepzaHome, preferredOrgHint = "BEPZA").first())
        // Matches circular year-month when multiple drives exist in the same year!
        assertEquals(
            "bepza202604",
            client.discoverSubPortalPaths(bepzaHome, preferredOrgHint = "BEPZA", preferredYearMonth = 202604).first()
        )

        // Year-agnostic rollover for 2027+ including slash-less, `./`, `/`, absolute same-host, and 2-digit suffixes!
        val futureHome = """
            <a href="hed2026/">2026</a>
            <a href="./hed2027">2027</a>
            <a href="/hed202701/">Jan 2027</a>
            <a href="https://hed.teletalk.com.bd/msw2028/">Other Org</a>
            <a href="https://evil.example.com/hed2099/">Cross Origin</a>
        """.trimIndent()
        val futureList = client.discoverSubPortalPaths(futureHome, preferredOrgHint = "HED", portalHost = "hed.teletalk.com.bd")
        assertEquals("hed202701", futureList.first())
        assertFalse("Must ignore cross-origin sub-portal links", futureList.contains("hed2099"))

        val twoDigitHome = """<a href="bepza25/">Old</a><a href="bepza27/">New</a>"""
        assertEquals("bepza27", client.discoverSubPortalPaths(twoDigitHome, preferredOrgHint = "BEPZA").first())

        // Prefers more specific same-host sub-portal path stored on credential over bare root post URL!
        val resolvedClient = TeletalkApplicantCopyClient(requireTeletalkHost = true)
        assertEquals(
            "https://hed.teletalk.com.bd/hed2026",
            resolvedClient.resolvePortalUrlForJob(
                credentialSubdomain = "hed.teletalk.com.bd/hed2026",
                postApplicationUrl = "https://hed.teletalk.com.bd"
            )
        )
    }

    @Test
    fun admitCard_handlesUnpublished_extraFields_andPublishedThreeStageFlow() = runTest {
        val server = MockWebServer()
        server.start()
        val tempDir = Files.createTempDirectory("gaj_admit_dynamic").toFile()
        try {
            val base = server.url("/sbc2026").toString().trimEnd('/')
            val client = TeletalkApplicantCopyClient(
                baseHttpClient = OkHttpClient(),
                requireTeletalkHost = false,
                endpointBaseOverride = base
            )
            val dest = File(tempDir, "admit.pdf")

            // 1. Unpublished: exact live HED/SBC/BEPZA pattern (`admitcard/` returns HTTP 200 with no form!)
            server.enqueue(MockResponse(code = 200, body = "<html><body><h1>Admit Card has not been published yet!</h1></body></html>"))
            val unpublishedRes = client.downloadAdmitCard(base, "U1", "P1", dest)
            assertTrue("Expected NotAvailable, got $unpublishedRes", unpublishedRes is ApplicantCopyDownloadState.NotAvailable)
            val firstReq = server.takeRequest()
            assertEquals("GET", firstReq.method)
            assertEquals("/sbc2026/admitcard/", firstReq.target)
            assertFalse(dest.exists())

            // 1b. Legacy portal fallback: `admitcard/` 404 -> falls back to `admitcard.php`
            server.enqueue(MockResponse(code = 404, body = "Not Found"))
            server.enqueue(MockResponse(code = 200, body = "<html><body><p>Admit Card is not published yet.</p></body></html>"))
            val fallbackUnpubRes = client.downloadAdmitCard(base, "U1", "P1", dest)
            assertTrue("Expected NotAvailable, got $fallbackUnpubRes", fallbackUnpubRes is ApplicantCopyDownloadState.NotAvailable)
            assertEquals("/sbc2026/admitcard/", server.takeRequest().target)
            assertEquals("/sbc2026/admitcard.php", server.takeRequest().target)

            // 2. Unpublished: disabled credential inputs -> NotAvailable (no POST sent!)
            val disabledForm = """
                <form action="admitcard.php" method="post">
                  <input type="text" name="user_id" disabled>
                  <input type="password" name="password" disabled="disabled">
                  <button type="submit" name="submit">Download</button>
                </form>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = disabledForm))
            val disabledRes = client.downloadAdmitCard(base, "U1", "P1", dest)
            assertTrue("Expected NotAvailable for disabled inputs, got $disabledRes", disabledRes is ApplicantCopyDownloadState.NotAvailable)
            assertEquals("GET", server.takeRequest().method)

            // 3. Published with extra required field (post selector) -> UserActionRequired naming field (no incomplete POST!)
            val extraFieldForm = """
                <form action="admitcard.php" method="post">
                  <select name="post_code"><option value="1">Post A</option></select>
                  <input type="text" name="user_id" required>
                  <input type="password" name="password" required>
                  <button type="submit" name="submit">Download</button>
                </form>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = extraFieldForm))
            val extraRes = client.downloadAdmitCard(base, "U1", "P1", dest)
            assertTrue("Expected UserActionRequired, got $extraRes", extraRes is ApplicantCopyDownloadState.UserActionRequired)
            assertTrue((extraRes as ApplicantCopyDownloadState.UserActionRequired).reason.contains("post_code"))
            assertEquals("GET", server.takeRequest().method)

            // 4. Published standard 3-stage flow (even when footer mentions "will be available until...") -> ViewerHtmlReady on download.php 404!
            val publishedForm = """
                <html><body>
                  <form action="admitcard.php" method="post">
                    <input type="text" name="user_id" required>
                    <input type="password" name="password" required>
                    <button type="submit" name="submit">Login</button>
                  </form>
                  <p>Admit Card will be available until exam date.</p>
                </body></html>
            """.trimIndent()
            val admitRedirect = """<html><body><script>window.location='admit.php?data=SYNTH&info=OK';</script></body></html>"""
            val admitViewer = """
                <html><body>
                  <div id="contentToPrint"><table><tr><td>Admit Card · Roll 12345 · Exam Center</td></tr></table></div>
                  <form method="POST" action="download.php">
                    <input type="hidden" name="domHtml" value="&lt;table&gt;&lt;/table&gt;">
                  </form>
                </body></html>
            """.trimIndent()
            server.enqueue(MockResponse(code = 200, body = publishedForm))
            server.enqueue(MockResponse(code = 200, body = admitRedirect))
            server.enqueue(MockResponse(code = 200, body = admitViewer))
            server.enqueue(MockResponse(code = 404, body = "Not Found"))
            val viewerRes = client.downloadAdmitCard(base, "U1", "P1", dest)
            assertTrue("Expected ViewerHtmlReady for Admit Card, got $viewerRes", viewerRes is ApplicantCopyDownloadState.ViewerHtmlReady)
            assertEquals("GET", server.takeRequest().method)
            assertEquals("POST", server.takeRequest().method)
            assertEquals("GET", server.takeRequest().method)
            assertEquals("POST", server.takeRequest().method)
        } finally {
            tempDir.deleteRecursively()
            server.close()
        }
    }

    @Test
    fun networkSecurityConfig_keepsBaseAndAlljobsHttpsOnly_andAllowsTeletalkSubdomains() {
        val xml = File("src/main/res/xml/network_security_config.xml").readText()
        assertTrue(xml.contains("""<base-config cleartextTrafficPermitted="false" />"""))
        assertTrue(xml.contains("""<domain includeSubdomains="true">teletalk.com.bd</domain>"""))
        assertTrue(xml.contains("""<domain-config cleartextTrafficPermitted="false">"""))
        assertTrue(xml.contains("""<domain includeSubdomains="false">alljobs.teletalk.com.bd</domain>"""))
    }
}
