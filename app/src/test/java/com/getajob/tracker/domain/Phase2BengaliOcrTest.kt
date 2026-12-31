package com.getajob.tracker.domain

import com.getajob.tracker.data.doc.DocumentTextPipeline
import com.getajob.tracker.data.doc.ExtractedTextResult
import com.getajob.tracker.data.doc.ExtractionStatus
import com.getajob.tracker.data.doc.OcrImagePreprocessor
import com.getajob.tracker.data.doc.PdfTextExtractor
import com.getajob.tracker.data.doc.PdfToUnicodeDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

class Phase2BengaliOcrTest {

    @Test
    fun bengaliTextNormalizer_normalizesSplitMatrasNuktaAndZeroWidth() {
        val messy = "\u200Bএকজন\uFEFF প্রার্থী কেবল\u200F একটি পদেই আবেদন করতে পারবেন\u0964 পাসওয়ার্ড: abc123, স্মারক নং: ১২৩৪ হ\u09AF\u09BCে\u09BEছ\u09C7\u09BE"
        val norm = BengaliTextNormalizer.normalize(messy)
        assertFalse(norm.contains("\u200B"))
        assertFalse(norm.contains("\uFEFF"))
        assertTrue(norm.contains("পাসওয়ার্ড: abc123"))
        assertTrue(norm.contains("স্মারক নং: ১২৩৪"))

        val splitMatra = "ক\u09C7\u09BEল \u0995\u09C7\u09D7শল \u09AF\u09BC"
        val fixed = BengaliTextNormalizer.normalize(splitMatra)
        assertTrue("Split e+aa should fold to o-kar (ো)", fixed.contains("ক\u09CBল"))
        assertTrue("Split e+au should fold to au-kar (ৌ)", fixed.contains("ক\u09CCশল"))
        assertTrue("Nukta should normalize consistently", BengaliTextNormalizer.normalize("নয় ড় ঢ়") == "নয় ড় ঢ়")
    }

    @Test
    fun pdfToUnicodeDecoder_parsesBfcharAndBfrangeForBengali() {
        val cmap = """
            /CIDInit /ProcSet findresource begin
            begincmap
            1 begincodespacerange <0000> <FFFF> endcodespacerange
            3 beginbfchar
            <0001> <0986>
            <0002> <09AC>
            <0003> <09C7>
            endbfchar
            1 beginbfrange
            <0010> <0012> <0995>
            endbfrange
            1 beginbfrange
            <0020> <0021> [<09A6> <09A8>]
            endbfrange
            endcmap
        """.trimIndent()

        val table = PdfToUnicodeDecoder.parseCMaps(listOf(cmap))
        assertEquals(8, table.size)
        assertEquals("আবে", table.decodeHexString("000100020003"))
        assertEquals("কখগ", table.decodeHexString("001000110012"))
        assertEquals("দন", table.decodeHexString("00200021"))
    }

    @Test
    fun pdfTextExtractor_decodesSyntheticDigitalBengaliPdfWithToUnicodeCMap() {
        val cmapStream = """
            /CIDInit /ProcSet findresource begin
            begincmap
            4 beginbfchar
            <0001> <09A809BF09AF09BC09CB0997>
            <0002> <0020>
            <0003> <09AC09BF099C09CD099E09AA09CD09A409BF>
            <0004> <00200032003000320036>
            endbfchar
            endcmap
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)

        val contentStream = "BT /F1 12 Tf <0001000200030004> Tj ET".toByteArray(Charsets.ISO_8859_1)
        val compressedCmap = deflate(cmapStream)
        val compressedContent = deflate(contentStream)

        val buf = ByteArrayOutputStream()
        buf.write("%PDF-1.4\n1 0 obj << /Length ${compressedCmap.size} /Filter /FlateDecode >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
        buf.write(compressedCmap)
        buf.write("\nendstream\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        buf.write("2 0 obj << /Length ${compressedContent.size} /Filter /FlateDecode >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
        buf.write(compressedContent)
        buf.write("\nendstream\nendobj\n%%EOF".toByteArray(Charsets.ISO_8859_1))

        val extracted = PdfTextExtractor.extractDigitalPdfText(buf.toByteArray())
        assertTrue("Expected decoded Bengali circular heading, got: '$extracted'", extracted.contains("নিয়োগ"))
        assertTrue("Expected decoded বিজ্ঞপ্তি, got: '$extracted'", extracted.contains("বিজ্ঞপ্তি"))
        assertTrue("Expected mixed year 2026, got: '$extracted'", extracted.contains("2026"))
    }

    @Test
    fun ocrImagePreprocessor_stretchesLowContrastAndBinarizesNoisyScan() {
        // Synthetic faded photocopy: dark text at gray=100, noisy paper background at gray=180..195.
        val pixels = IntArray(1000) { idx ->
            val v = if (idx < 250) 100 else (180 + (idx % 16))
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val stats = OcrImagePreprocessor.enhancePixels(pixels)
        assertTrue(stats.appliedContrastStretch)
        assertTrue(stats.appliedOtsuThreshold)
        // Dark text pixels must map cleanly to pure black (0) and paper to pure white (255).
        assertEquals(0xFF000000.toInt(), pixels[0])
        assertEquals(0xFFFFFFFF.toInt(), pixels[900])
    }

    @Test
    fun documentTextPipeline_fallbackAndSelectionDecisions() {
        val goodDigitalBengali = ExtractedTextResult(
            text = "নিয়োগ বিজ্ঞপ্তি ২০২৬ শূন্যপদ ৫০ পদের নাম সহকারী প্রকৌশলী",
            status = ExtractionStatus.SUCCESS_NATIVE,
            usedOcr = false
        )
        assertFalse(DocumentTextPipeline.shouldFallbackToBengaliOcr(goodDigitalBengali))

        val garbledLatinOcr = ExtractedTextResult(
            text = ".... ;;; @@@ ___ /// ===",
            status = ExtractionStatus.SUCCESS_OCR,
            usedOcr = true
        )
        assertTrue(DocumentTextPipeline.shouldFallbackToBengaliOcr(garbledLatinOcr))
        assertTrue(
            DocumentTextPipeline.shouldPreferBengaliResult(
                garbledLatinOcr,
                "একজন প্রার্থী কেবল একটি পদেই আবেদন করতে পারবেন।"
            )
        )

        val goodEnglishAdmit = ExtractedTextResult(
            text = "ADMIT CARD Roll No: 123456 Exam Date: 15/01/2027 Reporting Time: 09:00 AM Venue: Dhaka College",
            status = ExtractionStatus.SUCCESS_OCR,
            usedOcr = true
        )
        assertFalse(DocumentTextPipeline.shouldFallbackToBengaliOcr(goodEnglishAdmit))
        assertFalse(
            DocumentTextPipeline.shouldFallbackToBengaliOcr(
                ExtractedTextResult("", ExtractionStatus.MALFORMED_PDF, false)
            )
        )
    }

    @Test
    fun documentIntelligence_classifiesAndExtractsBilingualBengaliCircular() {
        val sample = """
            নিয়োগ বিজ্ঞপ্তি
            স্মারক নং: 27.11.0000.123.45.2026
            পদের নাম: সহকারী প্রকৌশলী
            শূন্যপদ: ৩৫
            আবেদনের শেষ তারিখ: 15/01/2027
            একজন প্রার্থী কেবলমাত্র একটি পদেই আবেদন করতে পারবেন।
        """.trimIndent()

        val info = DocumentIntelligence.analyze(sample, "scan_01.pdf")
        assertEquals(DocumentStage.CIRCULAR, info.probableStage)
        assertEquals(35, info.parsedVacancy)
        assertEquals("সহকারী প্রকৌশলী", info.postTitle)
        assertNotNull(info.applicationRef)
        assertEquals("15/01/2027", info.deadlineDateText)
        assertEquals(null, info.mobile)
    }

    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater()
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            out.write(buf, 0, n)
        }
        deflater.end()
        return out.toByteArray()
    }
}
