package com.getajob.tracker.data.doc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.Inflater
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class ExtractionStatus {
    SUCCESS_NATIVE,
    SUCCESS_OCR,
    OCR_MODEL_UNAVAILABLE,
    OCR_FAILED,
    MALFORMED_PDF,
    EMPTY_CONTENT,
    UNSUPPORTED
}

data class ExtractedTextResult(
    val text: String,
    val status: ExtractionStatus,
    val usedOcr: Boolean,
    val pageCount: Int = 1,
    val totalPages: Int = 1,
    val truncated: Boolean = false,
    val errorDetail: String? = null,
    /** Real OCR engine mean confidence (`0..100`) when available; `null` for digital PDFs / ML Kit without word scores. */
    val ocrEngineConfidence: Int? = null
) {
    val isSuccess: Boolean
        get() = status == ExtractionStatus.SUCCESS_NATIVE || status == ExtractionStatus.SUCCESS_OCR

    val isFailure: Boolean
        get() = status == ExtractionStatus.OCR_MODEL_UNAVAILABLE ||
            status == ExtractionStatus.OCR_FAILED ||
            status == ExtractionStatus.MALFORMED_PDF ||
            status == ExtractionStatus.UNSUPPORTED

    /** Fraction of visible characters that are valid Latin/Bengali letters or digits (`0f..1f`). */
    val readableSignalScore: Float
        get() = com.getajob.tracker.domain.BengaliTextNormalizer.readableSignalScore(text)

    /** Human-readable text-quality label kept strictly separate from classification and match %. */
    fun textQualityLabel(): String = when {
        isFailure -> "Extraction failed"
        status == ExtractionStatus.EMPTY_CONTENT -> "No readable text"
        !usedOcr -> "Digital PDF text"
        ocrEngineConfidence != null && ocrEngineConfidence < 55 -> "Low OCR quality (~$ocrEngineConfidence%)"
        ocrEngineConfidence != null -> "OCR quality ~$ocrEngineConfidence%"
        readableSignalScore < 0.72f -> "Low OCR readability"
        else -> "OCR text"
    }
}

/**
 * Local-first, untrusted-input-safe document text extractor (Pass E root-cause repair):
 *
 * Key repairs:
 * 1. NEVER swallows ML Kit or PDF rendering failures — returns explicit [ExtractionStatus] +
 *    non-secret diagnostic [errorDetail] so UI surfaces real failures instead of fake "Text extracted".
 * 2. Checks / triggers Google Play Services optional OCR module install via [ModuleInstall]
 *    when the thin Latin recognizer module is not yet present.
 * 3. Safely bounds PDF inspection (decompression-bomb cap, max bytes, max streams, max pages = 10)
 *    and supports both literal `(...)` and basic `<HEX>` / `UTF-16BE` PDF text strings.
 * 4. Security invariant: logs ONLY metadata (status, mimeType, page counts, char length, error code).
 *    NEVER logs extracted document contents or credentials.
 */
object PdfTextExtractor {

    private const val TAG = "PdfTextExtractor"
    private const val MAX_PDF_READ_BYTES = 25L * 1024L * 1024L
    private const val MAX_DECOMPRESSED_STREAM_BYTES = 2 * 1024 * 1024
    private const val MAX_STREAMS_TO_INSPECT = 120
    private const val MAX_TOTAL_TEXT_CHARS = 128_000
    private const val MAX_OCR_PAGES = 10
    private const val MAX_OCR_EDGE_PX = 1800
    private const val MIN_DIGITAL_PDF_TEXT_CHARS = 40

    suspend fun extractText(context: Context, file: File, mimeType: String): ExtractedTextResult =
        withContext(Dispatchers.IO) {
            if (!file.exists() || file.length() <= 0L) {
                return@withContext ExtractedTextResult(
                    text = "",
                    status = ExtractionStatus.EMPTY_CONTENT,
                    usedOcr = false,
                    errorDetail = "Document file is missing or empty."
                )
            }

            when {
                mimeType == "application/pdf" -> extractPdf(context, file)
                mimeType.startsWith("image/") -> extractImage(context, file)
                else -> ExtractedTextResult(
                    text = "",
                    status = ExtractionStatus.UNSUPPORTED,
                    usedOcr = false,
                    errorDetail = "Unsupported MIME type: $mimeType"
                )
            }.also { result ->
                Log.i(
                    TAG,
                    "Extract done: mime=$mimeType status=${result.status} ocr=${result.usedOcr} " +
                        "pages=${result.pageCount}/${result.totalPages} truncated=${result.truncated} " +
                        "chars=${result.text.length}" +
                        if (result.errorDetail != null) " err=${result.errorDetail}" else ""
                )
            }
        }

    private suspend fun extractPdf(context: Context, file: File): ExtractedTextResult {
        if (file.length() > MAX_PDF_READ_BYTES) {
            return ExtractedTextResult(
                text = "",
                status = ExtractionStatus.MALFORMED_PDF,
                usedOcr = false,
                errorDetail = "PDF exceeds 25 MB safety limit."
            )
        }

        // First validate basic PDF structure via PdfRenderer page count (catches corrupt/truncated PDFs).
        val structuralPageCount = try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        } catch (se: SecurityException) {
            return ExtractedTextResult(
                text = "",
                status = ExtractionStatus.MALFORMED_PDF,
                usedOcr = false,
                errorDetail = "PDF is password-protected or unreadable."
            )
        } catch (ioe: IOException) {
            return ExtractedTextResult(
                text = "",
                status = ExtractionStatus.MALFORMED_PDF,
                usedOcr = false,
                errorDetail = "Invalid or corrupted PDF structure."
            )
        } catch (t: Throwable) {
            return ExtractedTextResult(
                text = "",
                status = ExtractionStatus.MALFORMED_PDF,
                usedOcr = false,
                errorDetail = "Unable to open PDF (${t.javaClass.simpleName})."
            )
        }

        if (structuralPageCount <= 0) {
            return ExtractedTextResult(
                text = "",
                status = ExtractionStatus.MALFORMED_PDF,
                usedOcr = false,
                errorDetail = "PDF contains no readable pages."
            )
        }

        // Try fast, zero-overhead native digital PDF text extraction first.
        val digital = try {
            extractDigitalPdfText(file.readBytes())
        } catch (t: Throwable) {
            Log.w(TAG, "Digital PDF parse fallback to OCR: ${t.javaClass.simpleName}")
            ""
        }

        if (digital.length >= MIN_DIGITAL_PDF_TEXT_CHARS) {
            return ExtractedTextResult(
                text = digital,
                status = ExtractionStatus.SUCCESS_NATIVE,
                usedOcr = false,
                pageCount = structuralPageCount,
                totalPages = structuralPageCount
            )
        }

        // Fall back to on-device ML Kit OCR for scanned/image-only PDFs.
        return extractScannedPdfWithOcr(context, file, digital, structuralPageCount)
    }

    private suspend fun extractImage(context: Context, file: File): ExtractedTextResult {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return ExtractedTextResult(
                text = "",
                status = ExtractionStatus.UNSUPPORTED,
                usedOcr = false,
                errorDetail = "Unable to decode image dimensions."
            )
        }

        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_OCR_EDGE_PX) {
            sample *= 2
        }
        val rawBitmap = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return ExtractedTextResult(
            text = "",
            status = ExtractionStatus.OCR_FAILED,
            usedOcr = false,
            errorDetail = "Failed to decode image bitmap."
        )
        val bitmap = applyExifRotationIfNeeded(file, rawBitmap)

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            ensureOcrModuleReady(context, recognizer)
            val text = recognizeBitmap(recognizer, bitmap).trim().take(MAX_TOTAL_TEXT_CHARS)
            if (text.isBlank()) {
                ExtractedTextResult(
                    text = "",
                    status = ExtractionStatus.EMPTY_CONTENT,
                    usedOcr = true,
                    pageCount = 1,
                    totalPages = 1,
                    errorDetail = "OCR completed, but no readable Latin text was found in this image."
                )
            } else {
                ExtractedTextResult(
                    text = text,
                    status = ExtractionStatus.SUCCESS_OCR,
                    usedOcr = true,
                    pageCount = 1,
                    totalPages = 1
                )
            }
        } catch (t: Throwable) {
            classifyOcrThrowable(t, fallbackText = "", pageCount = 0, totalPages = 1)
        } finally {
            bitmap.recycle()
            runCatching { recognizer.close() }
        }
    }

    private suspend fun extractScannedPdfWithOcr(
        context: Context,
        file: File,
        digitalFallback: String,
        structuralPageCount: Int
    ): ExtractedTextResult {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val combined = StringBuilder()
        var pagesProcessed = 0
        val count = minOf(structuralPageCount, MAX_OCR_PAGES)
        val truncated = structuralPageCount > MAX_OCR_PAGES

        return try {
            ensureOcrModuleReady(context, recognizer)
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    for (index in 0 until count) {
                        renderer.openPage(index).use { page ->
                            val maxEdge = maxOf(page.width, page.height).coerceAtLeast(1)
                            val scale = (MAX_OCR_EDGE_PX.toFloat() / maxEdge.toFloat()).coerceIn(1f, 3f)
                            val w = (page.width * scale).toInt().coerceAtLeast(1)
                            val h = (page.height * scale).toInt().coerceAtLeast(1)
                            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(android.graphics.Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                val pageText = recognizeBitmap(recognizer, bitmap).trim()
                                if (pageText.isNotBlank()) {
                                    combined.append(pageText).append('\n')
                                }
                                pagesProcessed++
                            } finally {
                                bitmap.recycle()
                            }
                        }
                    }
                }
            }
            val finalText = combined.toString().trim().take(MAX_TOTAL_TEXT_CHARS)
            if (finalText.isBlank() && digitalFallback.isBlank()) {
                ExtractedTextResult(
                    text = "",
                    status = ExtractionStatus.EMPTY_CONTENT,
                    usedOcr = true,
                    pageCount = pagesProcessed,
                    totalPages = structuralPageCount,
                    truncated = truncated,
                    errorDetail = "OCR scanned $pagesProcessed page(s) but found no readable Latin text."
                )
            } else if (finalText.isBlank()) {
                ExtractedTextResult(
                    text = digitalFallback,
                    status = ExtractionStatus.SUCCESS_NATIVE,
                    usedOcr = false,
                    pageCount = pagesProcessed,
                    totalPages = structuralPageCount,
                    truncated = truncated
                )
            } else {
                ExtractedTextResult(
                    text = finalText,
                    status = ExtractionStatus.SUCCESS_OCR,
                    usedOcr = true,
                    pageCount = pagesProcessed,
                    totalPages = structuralPageCount,
                    truncated = truncated
                )
            }
        } catch (t: Throwable) {
            classifyOcrThrowable(
                t = t,
                fallbackText = digitalFallback,
                pageCount = pagesProcessed,
                totalPages = structuralPageCount,
                truncated = truncated
            )
        } finally {
            runCatching { recognizer.close() }
        }
    }

    /**
     * Checks whether Play Services has the optional ML Kit OCR module installed,
     * requesting a download if missing. Non-fatal if ModuleInstall is unavailable;
     * real recognizer errors are still caught and surfaced explicitly.
     */
    private suspend fun ensureOcrModuleReady(
        context: Context,
        recognizer: com.google.mlkit.vision.text.TextRecognizer
    ) {
        runCatching {
            val client = ModuleInstall.getClient(context)
            val available = suspendCancellableCoroutine<Boolean> { cont ->
                client.areModulesAvailable(recognizer)
                    .addOnSuccessListener { resp -> if (cont.isActive) cont.resume(resp.areModulesAvailable()) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(true) } // Let recognizer try directly.
            }
            if (!available) {
                Log.w(TAG, "ML Kit OCR module not yet available — requesting install")
                val req = ModuleInstallRequest.newBuilder().addApi(recognizer).build()
                runCatching {
                    suspendCancellableCoroutine<Unit> { cont ->
                        client.installModules(req)
                            .addOnSuccessListener { if (cont.isActive) cont.resume(Unit) }
                            .addOnFailureListener { if (cont.isActive) cont.resume(Unit) }
                    }
                }
            }
        }
    }

    private fun classifyOcrThrowable(
        t: Throwable,
        fallbackText: String,
        pageCount: Int,
        totalPages: Int,
        truncated: Boolean = false
    ): ExtractedTextResult {
        val msg = t.message.orEmpty()
        val lower = msg.lowercase()
        val isModelMissing = (t is MlKitException && t.errorCode == MlKitException.UNAVAILABLE) ||
            lower.contains("optional module") ||
            lower.contains("waiting for the text") ||
            lower.contains("module") && lower.contains("download") ||
            lower.contains("model") && lower.contains("not available")

        val errorCode = if (t is MlKitException) t.errorCode else -1
        Log.w(TAG, "OCR error: type=${t.javaClass.simpleName} code=$errorCode modelMissing=$isModelMissing")
        return if (isModelMissing) {
            ExtractedTextResult(
                text = fallbackText,
                status = ExtractionStatus.OCR_MODEL_UNAVAILABLE,
                usedOcr = false,
                pageCount = pageCount,
                totalPages = totalPages,
                truncated = truncated,
                errorDetail = "On-device OCR model is downloading or unavailable. Connect to internet briefly and tap Retry OCR."
            )
        } else {
            ExtractedTextResult(
                text = fallbackText,
                status = ExtractionStatus.OCR_FAILED,
                usedOcr = false,
                pageCount = pageCount,
                totalPages = totalPages,
                truncated = truncated,
                errorDetail = "On-device OCR failed (${t.javaClass.simpleName}${if (msg.isNotBlank()) ": ${msg.take(90)}" else ""})."
            )
        }
    }

    /**
     * Pure-Kotlin bounded PDF stream text extractor. Safe to unit test on JVM.
     * Supports `/ToUnicode` CMap decoding (digital Bengali/Unicode Type0 fonts),
     * literal `(...)` strings, and `<HEX>` / UTF-16BE strings inside PDF content streams.
     */
    internal fun extractDigitalPdfText(pdfBytes: ByteArray): String {
        return extractDigitalPdfPages(pdfBytes)
            .joinToString("\n\n") { it.second }
            .take(MAX_TOTAL_TEXT_CHARS)
    }

    /**
     * Extracts digital PDF text grouped per content stream (1-indexed approximate page order).
     * Used by [com.getajob.tracker.worker.CircularOcrWorker] to avoid trusting a digital fast path
     * on mixed PDFs where page 1 has digital text but later pages are scanned images.
     */
    internal fun extractDigitalPdfPages(pdfBytes: ByteArray): List<Pair<Int, String>> {
        val latin = String(pdfBytes, Charsets.ISO_8859_1)
        val streams = ArrayList<Pair<Boolean, String>>()
        val cmapTexts = ArrayList<String>()
        var searchFrom = 0
        var inspected = 0

        while (inspected < MAX_STREAMS_TO_INSPECT) {
            val streamTag = latin.indexOf("stream", startIndex = searchFrom)
            if (streamTag < 0) break
            // Ensure we matched standalone "stream" token (not "endstream" or "/StreamName").
            if (streamTag > 0 && latin[streamTag - 1].isLetter()) {
                searchFrom = streamTag + 6
                continue
            }
            var dataStart = streamTag + 6
            if (dataStart < latin.length && latin[dataStart] == '\r') dataStart++
            if (dataStart < latin.length && latin[dataStart] == '\n') dataStart++

            val endTag = latin.indexOf("endstream", startIndex = dataStart)
            if (endTag < 0) break
            searchFrom = endTag + 9
            inspected++

            val dictStart = (streamTag - 400).coerceAtLeast(0)
            val dictSlice = latin.substring(dictStart, streamTag)
            // Skip image XObject streams completely (DCTDecode/JPXDecode/Image).
            if (dictSlice.contains("/Subtype /Image") || dictSlice.contains("/Subtype/Image")) continue

            val isFlate = dictSlice.contains("/FlateDecode")
            val rawSlice = pdfBytes.copyOfRange(dataStart, endTag)
            val contentBytes = if (isFlate) {
                safeInflate(rawSlice) ?: continue
            } else {
                rawSlice.take(MAX_DECOMPRESSED_STREAM_BYTES).toByteArray()
            }
            val contentText = String(contentBytes, Charsets.ISO_8859_1)
            if (PdfToUnicodeDecoder.looksLikeCMap(contentText)) {
                cmapTexts.add(contentText)
            } else {
                streams.add(isFlate to contentText)
            }
        }

        val cmapTable = PdfToUnicodeDecoder.parseCMaps(cmapTexts)
        val pages = ArrayList<Pair<Int, String>>()
        var pageIndex = 1
        var totalChars = 0
        for ((_, contentText) in streams) {
            if (totalChars >= MAX_TOTAL_TEXT_CHARS) break
            val pageOut = StringBuilder()
            appendPdfTextTokens(contentText, pageOut, cmapTable)
            val normalized = com.getajob.tracker.domain.BengaliTextNormalizer
                .normalize(pageOut.toString())
            if (normalized.isNotBlank()) {
                pages.add(pageIndex to normalized)
                totalChars += normalized.length
                pageIndex++
            }
        }
        return pages
    }

    private fun safeInflate(input: ByteArray): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            var total = 0
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                total += count
                if (total > MAX_DECOMPRESSED_STREAM_BYTES) return null
                out.write(buffer, 0, count)
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun appendPdfTextTokens(
        content: String,
        out: StringBuilder,
        cmapTable: PdfToUnicodeDecoder.CMapTable = PdfToUnicodeDecoder.CMapTable(emptyMap(), 2)
    ) {
        var i = 0
        while (i < content.length && out.length < MAX_TOTAL_TEXT_CHARS) {
            val ch = content[i]
            if (ch == '(') {
                i++
                val token = StringBuilder()
                var escaped = false
                var depth = 1
                while (i < content.length && depth > 0) {
                    val c = content[i++]
                    if (escaped) {
                        when (c) {
                            'n' -> token.append('\n')
                            'r' -> token.append('\r')
                            't' -> token.append('\t')
                            else -> token.append(c)
                        }
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '(') {
                        depth++
                        token.append(c)
                    } else if (c == ')') {
                        depth--
                        if (depth > 0) token.append(c)
                    } else {
                        token.append(c)
                    }
                }
                val cleaned = token.toString()
                if (cleaned.any { it.isLetterOrDigit() }) {
                    out.append(cleaned).append(' ')
                }
            } else if (ch == '<' && i + 1 < content.length && content[i + 1] != '<') {
                val close = content.indexOf('>', startIndex = i + 1)
                if (close > i + 1 && close - i < 2048) {
                    val hex = content.substring(i + 1, close).replace(Regex("""\s+"""), "")
                    val decoded = cmapTable.decodeHexString(hex) ?: decodePdfHexString(hex)
                    decoded?.let { text ->
                        if (text.any { it.isLetterOrDigit() || it in '\u0980'..'\u09FF' }) {
                            out.append(text).append(' ')
                        }
                    }
                    i = close + 1
                } else {
                    i++
                }
            } else if ((ch == 'T' && i + 1 < content.length && (content[i + 1] == '*' || content[i + 1] == 'D' || content[i + 1] == 'd'))) {
                if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
                i += 2
            } else {
                i++
            }
        }
        if (out.isNotEmpty() && out.last() != '\n') out.append('\n')
    }

    private fun decodePdfHexString(hex: String): String? {
        if (hex.isEmpty() || hex.any { !it.isDigit() && it.lowercaseChar() !in 'a'..'f' }) return null
        val even = if (hex.length % 2 == 0) hex else "${hex}0"
        val bytes = ByteArray(even.length / 2) { idx ->
            even.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
        val decoded = if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        } else {
            String(bytes, Charsets.ISO_8859_1)
        }
        // Filter out non-printable CID glyph indexes while accepting Bengali Unicode codepoints.
        val printableRatio = decoded.count {
            it.isLetterOrDigit() || it in '\u0980'..'\u09FF' || it.isWhitespace() || it in ".,:/-()@'।"
        }.toFloat() / decoded.length.coerceAtLeast(1)
        return decoded.takeIf { printableRatio >= 0.7f }
    }

    internal fun applyExifRotationIfNeeded(file: File, source: Bitmap): Bitmap {
        val orientation = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return source
        return runCatching {
            val matrix = Matrix().apply { postRotate(degrees) }
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated != source) source.recycle()
            rotated
        }.getOrDefault(source)
    }

    private suspend fun recognizeBitmap(
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
        bitmap: Bitmap
    ): String = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result.text.orEmpty())
            }
            .addOnFailureListener { exc ->
                if (cont.isActive) cont.resumeWithException(exc)
            }
    }
}
