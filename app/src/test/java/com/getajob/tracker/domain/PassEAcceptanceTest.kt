package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.PdfTextExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

class PassEAcceptanceTest {

    // --- Apply Button / Application URL Validation ---

    @Test
    fun `valid specific application urls pass validation`() {
        val https = ApplicationUrlValidator.validate("https://biwta.teletalk.com.bd/")
        assertTrue(https is ApplicationUrlResult.Valid)
        assertTrue((https as ApplicationUrlResult.Valid).isTeletalkPortal)

        val http = ApplicationUrlValidator.validate("http://lged.teletalk.com.bd/")
        assertTrue(http is ApplicationUrlResult.Valid)
        assertEquals("http://lged.teletalk.com.bd/", (http as ApplicationUrlResult.Valid).normalizedUrl)

        val subPath = ApplicationUrlValidator.validate("https://cssylhet.teletalk.com.bd/cssylhet2026/")
        assertTrue(subPath is ApplicationUrlResult.Valid)
        assertTrue((subPath as ApplicationUrlResult.Valid).isTeletalkPortal)
    }

    @Test
    fun `missing malformed and dangerous schemes are rejected`() {
        assertTrue(ApplicationUrlValidator.validate(null) is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("   ") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("not a url") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("javascript:alert(1)") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("file:///sdcard/secret.pdf") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("content://media/external/file/1") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("data:text/html,hi") is ApplicationUrlResult.Invalid)
        assertTrue(ApplicationUrlValidator.validate("https://localhost") is ApplicationUrlResult.Invalid)
    }

    @Test
    fun `generic organization homepages are distinguished from portals`() {
        assertTrue(ApplicationUrlValidator.isLikelyGenericHomepage("https://www.biwta.gov.bd/"))
        assertTrue(ApplicationUrlValidator.isLikelyGenericHomepage("http://lged.gov.bd"))
        assertFalse(ApplicationUrlValidator.isLikelyGenericHomepage("https://biwta.teletalk.com.bd/"))
        assertFalse(ApplicationUrlValidator.isLikelyGenericHomepage("https://lged.gov.bd/recruitment/apply"))
    }

    // --- Composable Vacancy Filter Popup & Intersections ---

    private val now = 1_800_000_000_000L
    private val day = 24L * 60L * 60L * 1000L
    private val emptyCriteria = FilterCriteria(minVacancyThreshold = 10)

    private data class SampleRow(
        val id: String,
        val vacancy: Int?,
        val deadlineOffsetDays: Long?,
        val seenAt: Long?,
        val firstSeenAt: Long,
        val eligible: Boolean = false
    )

    private val dataset = listOf(
        SampleRow("v5", 5, 3, null, now - day),
        SampleRow("v9", 9, 10, null, now - day),
        SampleRow("v10_exp_unseen", 10, 4, null, now - day, eligible = true),
        SampleRow("v14_seen", 14, 15, now, now - day),
        SampleRow("v15_exp_seen", 15, 5, now, now - day),
        SampleRow("v19_unseen", 19, 20, null, now - day, eligible = true),
        SampleRow("v20_exp_unseen", 20, 2, null, now - day),
        SampleRow("v25_late", 25, 30, null, now - day),
        SampleRow("manual_null", null, 12, null, now - day)
    )

    private fun runFilter(state: HomeFilterState): List<String> = dataset.filter { row ->
        FeedFilterHelper.matches(
            post = FilterablePost(
                postTitle = "Post ${row.id}",
                postTitleBn = null,
                orgName = "ORG",
                parsedVacancy = row.vacancy,
                deadlineAt = row.deadlineOffsetDays?.let { now + it * day }
            ),
            seenAt = row.seenAt,
            firstSeenAt = row.firstSeenAt,
            status = ApplicationStatus.DISCOVERED,
            isEligible = row.eligible,
            keywordCriteria = emptyCriteria,
            filter = state,
            lastAcknowledgedEpochMillis = now - 5 * day,
            hideExpired = true,
            nowMillis = now
        )
    }.map { it.id }

    @Test
    fun `vacancy thresholds 10 15 20 custom and all filter deterministically`() {
        assertEquals(
            listOf("v10_exp_unseen", "v14_seen", "v15_exp_seen", "v19_unseen", "v20_exp_unseen", "v25_late"),
            runFilter(HomeFilterState(minVacancy = 10))
        )
        assertEquals(
            listOf("v15_exp_seen", "v19_unseen", "v20_exp_unseen", "v25_late"),
            runFilter(HomeFilterState(minVacancy = 15))
        )
        assertEquals(
            listOf("v20_exp_unseen", "v25_late"),
            runFilter(HomeFilterState(minVacancy = 20))
        )
        assertEquals(
            listOf("v19_unseen", "v20_exp_unseen", "v25_late"),
            runFilter(HomeFilterState(minVacancy = 18))
        )
        assertEquals(dataset.map { it.id }, runFilter(HomeFilterState(minVacancy = null)))
    }

    @Test
    fun `expiring unseen eligible and vacancy intersect via AND`() {
        assertEquals(
            listOf("v15_exp_seen", "v20_exp_unseen"),
            runFilter(HomeFilterState(minVacancy = 15, expiringOnly = true))
        )
        assertEquals(
            listOf("v10_exp_unseen", "v19_unseen", "v20_exp_unseen", "v25_late"),
            runFilter(HomeFilterState(minVacancy = 10, unseenOnly = true))
        )
        assertEquals(
            listOf("v20_exp_unseen"),
            runFilter(HomeFilterState(minVacancy = 20, expiringOnly = true, unseenOnly = true))
        )
        assertEquals(
            listOf("v10_exp_unseen", "v19_unseen"),
            runFilter(HomeFilterState(minVacancy = 10, eligibleOnly = true))
        )
        assertTrue(runFilter(HomeFilterState(minVacancy = 100, expiringOnly = true)).isEmpty())
    }

    @Test
    fun `manual check filter isolates null vacancy or missing deadline`() {
        assertEquals(listOf("manual_null"), runFilter(HomeFilterState(manualCheckOnly = true)))
    }

    @Test
    fun `custom vacancy parser rejects invalid and negative values`() {
        assertNull(FeedFilterHelper.parseCustomMinVacancy(""))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("0"))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("-5"))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("abc"))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("12.5"))
        assertNull(FeedFilterHelper.parseCustomMinVacancy("99999"))
        assertEquals(1, FeedFilterHelper.parseCustomMinVacancy("1"))
        assertEquals(25, FeedFilterHelper.parseCustomMinVacancy(" 25 "))
        assertEquals(5000, FeedFilterHelper.parseCustomMinVacancy("5000"))
    }

    // --- OCR / Document Intelligence Regression Guards ---

    @Test
    fun `blank extracted text never classifies solely from filename`() {
        val result = DocumentIntelligence.analyze("", fileName = "test_scanned_circular.png")
        assertEquals(DocumentStage.OTHER, result.probableStage)
        assertTrue(result.confidence <= 0.15f)
        assertTrue(result.evidence.contains("No readable text", ignoreCase = true))
    }

    @Test
    fun `digital pdf extractor parses flate streams and hex strings safely`() {
        val content = "BT (Job Circular) Tj T* (Post Name: Surveyor) Tj <41646D6974> Tj ET"
        val deflater = Deflater()
        deflater.setInput(content.toByteArray(Charsets.ISO_8859_1))
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()

        val pdf = ByteArrayOutputStream().apply {
            write("%PDF-1.4\n1 0 obj << /Filter /FlateDecode >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
            write(out.toByteArray())
            write("\nendstream\nendobj\n%%EOF".toByteArray(Charsets.ISO_8859_1))
        }.toByteArray()

        val text = PdfTextExtractor.extractDigitalPdfText(pdf)
        assertTrue(text.contains("Job Circular"))
        assertTrue(text.contains("Surveyor"))
        assertTrue(text.contains("Admit"))
    }

    @Test
    fun `malformed pdf bytes do not crash digital extractor`() {
        val text = PdfTextExtractor.extractDigitalPdfText("%PDF-1.4\nCORRUPT".toByteArray())
        assertEquals("", text)
    }

    @Test
    fun `admit card keeps reporting time separate from exam time`() {
        val text = """
            ADMIT CARD
            Post Name: Assistant Engineer
            Roll No: 445566
            Exam Date: 15/01/2027
            Reporting Time: 08:30 AM
            Exam Time: 10:00 AM
            Venue: Dhaka College
        """.trimIndent()
        val info = DocumentIntelligence.analyze(text, "admit.png")
        assertEquals(DocumentStage.ADMIT_CARD, info.probableStage)
        assertEquals("445566", info.rollNumber)
        assertEquals("08:30 AM", info.reportingTimeText)
        assertEquals("10:00 AM", info.examTimeText)
        assertEquals("Dhaka College", info.examVenue)
        assertNotNull(info.examDateEpochMillis)
    }
}
