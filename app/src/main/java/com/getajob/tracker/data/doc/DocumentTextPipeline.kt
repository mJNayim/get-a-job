package com.getajob.tracker.data.doc

import android.content.Context
import com.getajob.tracker.domain.BengaliTextNormalizer
import com.getajob.tracker.domain.CircularRuleDetectionReport
import java.io.File

/**
 * Unified entry point for all on-device document text extraction across Smart Import,
 * background document processing, circular rule scanning, and PDF Viewer search.
 *
 * Phase 2 upgrade:
 * - Digital PDFs decode Type0/CID `/ToUnicode` CMaps first (instant, exact Bengali + English).
 * - Scanned PDFs & images run the fast primary path first; whenever output is empty, unavailable,
 *   sparse, or low-signal (common when Latin-only OCR sees Bengali script), automatically invokes
 *   the bundled offline Bengali Tesseract engine with image preprocessing and picks whichever
 *   result yields higher readable signal.
 */
class DocumentTextPipeline(
    private val bengaliOcrEngine: BengaliOcrEngine? = null,
    private val importExtractor: suspend (Context, File, String) -> ExtractedTextResult = { ctx, file, mime ->
        PdfTextExtractor.extractText(ctx, file, mime)
    },
    private val bengaliImageRecognizer: (suspend (File) -> String)? = bengaliOcrEngine?.let { eng -> { f -> eng.recognizeImage(f) } }
) {
    suspend fun extractForImport(
        context: Context,
        file: File,
        mimeType: String
    ): ExtractedTextResult {
        val primary = importExtractor(context, file, mimeType)
        val normalizedPrimary = if (primary.text.isNotBlank()) {
            primary.copy(text = BengaliTextNormalizer.normalize(primary.text))
        } else primary

        val engineReady = bengaliOcrEngine?.let {
            it.isModelReady() || it.ensureBundledModelExtracted().isSuccess
        } == true

        if (!engineReady || !shouldFallbackToBengaliOcr(normalizedPrimary)) {
            return normalizedPrimary
        }

        val bengaliResult = runCatching {
            when {
                mimeType == "application/pdf" -> {
                    val (pages, _) = extractBengaliCircular(file, maxPages = DEFAULT_IMPORT_BENGALI_PAGES)
                    val joined = BengaliTextNormalizer.normalize(
                        pages.joinToString("\n") { it.text }
                    )
                    joined to pages.size
                }
                mimeType.startsWith("image/") -> {
                    val text = BengaliTextNormalizer.normalize(
                        bengaliImageRecognizer?.invoke(file).orEmpty()
                    )
                    text to 1
                }
                else -> "" to 0
            }
        }.getOrNull() ?: return normalizedPrimary

        val (bnText, bnPages) = bengaliResult
        return if (shouldPreferBengaliResult(normalizedPrimary, bnText)) {
            ExtractedTextResult(
                text = bnText,
                status = ExtractionStatus.SUCCESS_OCR,
                usedOcr = true,
                pageCount = bnPages.coerceAtLeast(1),
                totalPages = maxOf(normalizedPrimary.totalPages, bnPages, 1),
                truncated = normalizedPrimary.totalPages > DEFAULT_IMPORT_BENGALI_PAGES,
                ocrEngineConfidence = if (mimeType == "application/pdf") {
                    bengaliOcrEngine?.getLastMetrics()?.meanConfidence
                } else null
            )
        } else {
            normalizedPrimary
        }
    }

    fun isBengaliModelReady(): Boolean = bengaliOcrEngine?.isModelReady() == true

    suspend fun ensureBengaliModelReady(): Result<File> {
        val engine = bengaliOcrEngine
            ?: return Result.failure(IllegalStateException("Bengali OCR engine not configured"))
        return engine.ensureBundledModelExtracted()
    }

    suspend fun extractBengaliCircular(
        pdfFile: File,
        sourceUrlOrHash: String? = null,
        maxPages: Int = BengaliOcrEngine.MAX_SCAN_PAGES,
        onProgress: (currentPage: Int, totalPages: Int) -> Unit = { _, _ -> }
    ): Pair<List<BengaliPageText>, CircularRuleDetectionReport> {
        val engine = requireNotNull(bengaliOcrEngine) { "Bengali OCR engine not configured" }
        return engine.recognizePdfAndDetectRules(
            pdfFile = pdfFile,
            sourceUrlOrHash = sourceUrlOrHash,
            maxPages = maxPages,
            onProgress = onProgress
        )
    }

    suspend fun extractSearchablePages(
        context: Context,
        file: File,
        maxBengaliPages: Int = DEFAULT_SEARCH_OCR_PAGES
    ): List<Pair<Int, String>> {
        val result = importExtractor(context, file, "application/pdf")
        if (result.text.isNotBlank() && BengaliTextNormalizer.readableSignalScore(result.text) >= 0.72f) {
            return listOf(1 to BengaliTextNormalizer.normalize(result.text))
        }
        val engine = bengaliOcrEngine ?: return if (result.text.isNotBlank()) listOf(1 to result.text) else emptyList()
        if (!engine.isModelReady() && engine.ensureBundledModelExtracted().isFailure) {
            return if (result.text.isNotBlank()) listOf(1 to result.text) else emptyList()
        }
        val (bnPages, _) = engine.recognizePdfAndDetectRules(file, maxPages = maxBengaliPages)
        return bnPages.map { it.pageNumber to it.text }.ifEmpty {
            if (result.text.isNotBlank()) listOf(1 to result.text) else emptyList()
        }
    }

    companion object {
        const val DEFAULT_SEARCH_OCR_PAGES = 6
        const val DEFAULT_IMPORT_BENGALI_PAGES = 6

        /**
         * Pure decision helper determining whether Smart Import should attempt offline Bengali OCR
         * after the primary extraction path.
         */
        fun shouldFallbackToBengaliOcr(primary: ExtractedTextResult): Boolean {
            if (primary.status == ExtractionStatus.MALFORMED_PDF ||
                primary.status == ExtractionStatus.UNSUPPORTED
            ) {
                return false
            }
            if (primary.status == ExtractionStatus.EMPTY_CONTENT ||
                primary.status == ExtractionStatus.OCR_MODEL_UNAVAILABLE ||
                primary.status == ExtractionStatus.OCR_FAILED
            ) {
                return true
            }
            // Digital PDF extraction with real Bengali text does not need OCR fallback.
            if (!primary.usedOcr && BengaliTextNormalizer.countBengaliChars(primary.text) >= 12) {
                return false
            }
            // Scanned PDF/image where Latin-only OCR returned sparse or noisy/garbled output.
            if (primary.usedOcr) {
                val len = primary.text.trim().length
                val signal = BengaliTextNormalizer.readableSignalScore(primary.text)
                if (len < 60 || signal < 0.72f) return true
            }
            return false
        }

        /**
         * Pure selector choosing Bengali OCR text over primary text when Bengali yields
         * demonstrably stronger content.
         */
        fun shouldPreferBengaliResult(primary: ExtractedTextResult, bengaliText: String): Boolean {
            val cleanedBn = bengaliText.trim()
            if (cleanedBn.length < 15) return false
            if (primary.isFailure || primary.text.trim().length < 40) return true
            val bnChars = BengaliTextNormalizer.countBengaliChars(cleanedBn)
            if (bnChars >= 8) return true
            val bnScore = BengaliTextNormalizer.readableSignalScore(cleanedBn)
            val primaryScore = BengaliTextNormalizer.readableSignalScore(primary.text)
            return bnScore > primaryScore + 0.08f && cleanedBn.length >= primary.text.length / 2
        }
    }
}
