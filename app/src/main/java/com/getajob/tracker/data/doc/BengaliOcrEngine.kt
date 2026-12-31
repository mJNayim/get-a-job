package com.getajob.tracker.data.doc

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Log
import com.getajob.tracker.domain.BengaliTextNormalizer
import com.getajob.tracker.domain.CircularLineBox
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CircularRuleDetector
import com.getajob.tracker.domain.NormalizedRect
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File

enum class BengaliOcrModelState {
    NOT_DOWNLOADED,
    DOWNLOADING,
    READY,
    FAILED
}

data class BengaliPageText(
    val pageNumber: Int,
    val text: String
)

data class BengaliOcrMetrics(
    val coldInitMs: Long = 0L,
    val totalRenderMs: Long = 0L,
    val totalOcrMs: Long = 0L,
    val totalElapsedMs: Long = 0L,
    val pagesProcessed: Int = 0,
    val peakHeapMb: Long = 0L,
    /** Real Tesseract mean confidence (`0..100`) averaged across processed pages; `null` if unavailable. */
    val meanConfidence: Int? = null
)

/**
 * Fully local, 100% OFFLINE Bengali OCR engine (Pass I.4 Section 2).
 *
 * - Bundles `tessdata_fast/ben.traineddata` (`855,841` bytes) directly inside APK assets
 *   (`assets/tessdata/ben.traineddata`).
 * - Extracts assets once into `filesDir/tesseract/tessdata/ben.traineddata` in <30 ms.
 * - ZERO network calls, ZERO GitHub downloads, ZERO Play Services model downloads.
 * - Works immediately after install with Wi-Fi and mobile data completely disabled.
 */
class BengaliOcrEngine(
    context: Context,
    @Suppress("UNUSED_PARAMETER") private val httpClient: OkHttpClient
) {
    private val appContext = context.applicationContext
    private val tessRootDir = File(appContext.filesDir, TESS_ROOT_DIR)
    private val tessDataDir = File(tessRootDir, "tessdata")
    private val modelFile = File(tessDataDir, "ben.traineddata")

    private val _modelState = MutableStateFlow(BengaliOcrModelState.READY)
    val modelState: StateFlow<BengaliOcrModelState> = _modelState.asStateFlow()

    @Volatile
    private var lastMetrics: BengaliOcrMetrics = BengaliOcrMetrics()
    fun getLastMetrics(): BengaliOcrMetrics = lastMetrics

    /** Ensures bundled `ben.traineddata` is extracted from APK assets into local storage (offline). */
    fun ensureBundledModelExtracted(): Result<File> = runCatching {
        if (isModelReady()) {
            _modelState.value = BengaliOcrModelState.READY
            return@runCatching modelFile
        }
        tessDataDir.mkdirs()
        val tmp = File(tessDataDir, "ben.traineddata.tmp")
        appContext.assets.open(BUNDLED_ASSET_PATH).use { input ->
            tmp.outputStream().use { output ->
                input.copyTo(output, bufferSize = 32 * 1024)
            }
        }
        if (tmp.length() < MIN_MODEL_BYTES) {
            tmp.delete()
            error("Bundled Bengali OCR model is incomplete (${tmp.length()} bytes)")
        }
        if (modelFile.exists()) modelFile.delete()
        if (!tmp.renameTo(modelFile)) {
            tmp.copyTo(modelFile, overwrite = true)
            tmp.delete()
        }
        _modelState.value = BengaliOcrModelState.READY
        modelFile
    }.onFailure { err ->
        Log.w(TAG, "Failed extracting bundled Bengali model: ${err.javaClass.simpleName}")
        _modelState.value = BengaliOcrModelState.FAILED
    }

    fun isModelReady(): Boolean = modelFile.exists() && modelFile.length() >= MIN_MODEL_BYTES

    fun modelSizeBytes(): Long = if (modelFile.exists()) modelFile.length() else BUNDLED_EXPECTED_BYTES

    /** Kept as an instant offline asset check so existing callers require zero network traffic. */
    suspend fun downloadModelIfNeeded(): Result<File> = withContext(Dispatchers.IO) {
        ensureBundledModelExtracted()
    }

    suspend fun recognizePdfAndDetectRules(
        pdfFile: File,
        sourceUrlOrHash: String? = null,
        maxPages: Int = MAX_SCAN_PAGES,
        onProgress: (currentPage: Int, totalPages: Int) -> Unit = { _, _ -> }
    ): Pair<List<BengaliPageText>, CircularRuleDetectionReport> = withContext(Dispatchers.IO) {
        val totalStart = System.currentTimeMillis()
        val ensure = ensureBundledModelExtracted()
        if (ensure.isFailure) {
            return@withContext emptyList<BengaliPageText>() to CircularRuleDetector.detectAcrossPages(
                pages = emptyList(),
                ocrAvailable = false
            )
        }

        val initStart = System.currentTimeMillis()
        val tess = TessBaseAPI()
        val pagesOut = mutableListOf<BengaliPageText>()
        val pageConfidences = mutableListOf<Int>()
        val lowConfidencePages = mutableListOf<Int>()
        val lineBoxesByPage = LinkedHashMap<Int, List<CircularLineBox>>()
        val unreadablePages = mutableListOf<Int>()
        val failedPages = mutableListOf<Int>()
        var totalPdfPages = 0
        var totalRenderMs = 0L
        var totalOcrMs = 0L
        var peakHeapBytes = 0L
        var flattenedPages = 0
        var psmRetries = 0

        try {
            val ok = tess.init(tessRootDir.absolutePath, "ben", TessBaseAPI.OEM_LSTM_ONLY)
            val initMs = System.currentTimeMillis() - initStart
            if (!ok) {
                return@withContext emptyList<BengaliPageText>() to CircularRuleDetector.detectAcrossPages(
                    pages = emptyList(),
                    ocrAvailable = true,
                    ocrFailed = true,
                    sourceUrlOrHash = sourceUrlOrHash,
                    sourceSizeBytes = pdfFile.length(),
                    engineSummary = "Tesseract (ben)"
                )
            }
            // Fast & crisp page segmentation suited to Bengali gazette circulars with columns/lists.
            tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)

            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    totalPdfPages = renderer.pageCount
                    val count = minOf(renderer.pageCount, maxPages)
                    for (idx in 0 until count) {
                        val pageNumber = idx + 1
                        onProgress(pageNumber, count)
                        try {
                            renderer.openPage(idx).use { page ->
                                val rStart = System.currentTimeMillis()
                                val maxEdge = maxOf(page.width, page.height).coerceAtLeast(1)
                                val targetEdge = adaptiveMaxRenderEdgePx()
                                val scale = (targetEdge.toFloat() / maxEdge.toFloat()).coerceIn(1f, 3.0f)
                                val w = (page.width * scale).toInt().coerceAtLeast(1)
                                val h = (page.height * scale).toInt().coerceAtLeast(1)
                                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                var processed: Bitmap? = null
                                try {
                                    bitmap.eraseColor(Color.WHITE)
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val preResult = OcrImagePreprocessor.preprocessForOcrWithStats(bitmap)
                                    processed = preResult.bitmap
                                    if (preResult.stats.appliedIlluminationFlatten) flattenedPages++
                                    totalRenderMs += System.currentTimeMillis() - rStart

                                    val oStart = System.currentTimeMillis()
                                    tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                                    tess.setImage(processed)
                                    var recognized = BengaliTextNormalizer.normalize(tess.utF8Text.orEmpty())
                                    var conf = runCatching { tess.meanConfidence() }.getOrDefault(0)
                                    var winningPsm = TessBaseAPI.PageSegMode.PSM_AUTO
                                    var currentPsm = TessBaseAPI.PageSegMode.PSM_AUTO
                                    val bnChars = BengaliTextNormalizer.countBengaliChars(recognized)

                                    // Selective segmentation retries (zero cost on already crisp pages!):
                                    // 1) Sparse/unusual layout -> PSM_SPARSE_TEXT
                                    // 2) Dense/table low-confidence Bengali page -> PSM_SINGLE_BLOCK
                                    val candidatePsm = when {
                                        recognized.length < 25 || (bnChars < 10 && conf < 45) ->
                                            TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                                        conf in 1..54 && bnChars >= 10 ->
                                            TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
                                        else -> null
                                    }
                                    if (candidatePsm != null) {
                                        psmRetries++
                                        currentPsm = candidatePsm
                                        tess.setPageSegMode(candidatePsm)
                                        tess.setImage(processed)
                                        val alt = BengaliTextNormalizer.normalize(tess.utF8Text.orEmpty())
                                        val altConf = runCatching { tess.meanConfidence() }.getOrDefault(0)
                                        val origScore = ocrReadabilityScore(recognized, conf)
                                        val altScore = ocrReadabilityScore(alt, altConf)
                                        if (altScore > origScore + 2.0f) {
                                            recognized = alt
                                            conf = altConf
                                            winningPsm = candidatePsm
                                        }
                                    }
                                    // Ensure Tesseract's internal layout/boxes match the winning pass text.
                                    if (currentPsm != winningPsm) {
                                        tess.setPageSegMode(winningPsm)
                                        tess.setImage(processed)
                                        tess.utF8Text // refresh layout iterator for winning PSM
                                    }
                                    tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)

                                    val finalBnChars = BengaliTextNormalizer.countBengaliChars(recognized)
                                    val readableSignal = BengaliTextNormalizer.readableSignalScore(recognized)
                                    if (recognized.isNotBlank() && conf > 0) {
                                        pageConfidences.add(conf.coerceIn(0, 100))
                                    }
                                    if (recognized.isBlank() || readableSignal < 0.25f) {
                                        unreadablePages.add(pageNumber)
                                    } else if (conf in 1..29 || (conf in 1..39 && finalBnChars < 40)) {
                                        lowConfidencePages.add(pageNumber)
                                    }
                                    // Retain normalized RIL_TEXTLINE bounding boxes so PdfViewer can highlight exact lines!
                                    val lines = extractNormalizedLineBoxes(tess, processed.width, processed.height)
                                    if (lines.isNotEmpty()) {
                                        lineBoxesByPage[pageNumber] = lines
                                    }
                                    totalOcrMs += System.currentTimeMillis() - oStart

                                    val rt = Runtime.getRuntime()
                                    val used = rt.totalMemory() - rt.freeMemory()
                                    if (used > peakHeapBytes) peakHeapBytes = used

                                    pagesOut.add(BengaliPageText(pageNumber = pageNumber, text = recognized))
                                } finally {
                                    if (processed != null && processed !== bitmap) {
                                        processed.recycle()
                                    }
                                    bitmap.recycle()
                                }
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (pageErr: Throwable) {
                            Log.w(TAG, "Page $pageNumber OCR failed: ${pageErr.javaClass.simpleName}")
                            failedPages.add(pageNumber)
                        }
                    }
                }
            }

            val totalElapsed = System.currentTimeMillis() - totalStart
            val avgConf = if (pageConfidences.isNotEmpty()) pageConfidences.average().toInt() else null
            lastMetrics = BengaliOcrMetrics(
                coldInitMs = initMs,
                totalRenderMs = totalRenderMs,
                totalOcrMs = totalOcrMs,
                totalElapsedMs = totalElapsed,
                pagesProcessed = pagesOut.size,
                peakHeapMb = peakHeapBytes / (1024L * 1024L),
                meanConfidence = avgConf
            )
            Log.i(
                TAG,
                "Offline BEN OCR done: pages=${pagesOut.size}/$totalPdfPages unreadable=${unreadablePages.size} lowConf=${lowConfidencePages.size} failed=${failedPages.size} flatten=$flattenedPages psmRetries=$psmRetries conf=${avgConf ?: "n/a"} init=${initMs}ms render=${totalRenderMs}ms ocr=${totalOcrMs}ms total=${totalElapsed}ms heap=${lastMetrics.peakHeapMb}MB"
            )

            val report = CircularRuleDetector.detectAcrossPagesWithLines(
                pages = pagesOut.map { it.pageNumber to it.text },
                lineBoxesByPage = lineBoxesByPage,
                ocrAvailable = true,
                ocrFailed = false,
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = pdfFile.length(),
                minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
                totalPages = totalPdfPages,
                unreadablePages = unreadablePages.toList(),
                failedPages = failedPages.toList(),
                lowConfidencePages = lowConfidencePages.toList(),
                meanOcrConfidence = avgConf,
                engineSummary = "Offline Tesseract (ben)"
            )
            pagesOut to report
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Bengali OCR error: ${t.javaClass.simpleName}")
            pagesOut to CircularRuleDetector.detectAcrossPages(
                pages = emptyList(),
                ocrAvailable = true,
                ocrFailed = true,
                sourceUrlOrHash = sourceUrlOrHash,
                sourceSizeBytes = pdfFile.length(),
                totalPages = totalPdfPages,
                failedPages = failedPages.toList(),
                engineSummary = "Offline Tesseract (ben)"
            )
        } finally {
            runCatching { tess.recycle() }
        }
    }

    /**
     * Recognizes Bengali text from a single image file (JPEG/PNG/WebP) with EXIF rotation
     * and adaptive grayscale/contrast/Otsu preprocessing — 100% offline.
     */
    suspend fun recognizeImage(imageFile: File): String = withContext(Dispatchers.IO) {
        if (!imageFile.exists() || imageFile.length() <= 0L) return@withContext ""
        if (ensureBundledModelExtracted().isFailure) return@withContext ""

        val targetEdge = adaptiveMaxRenderEdgePx()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext ""

        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > targetEdge) {
            sample *= 2
        }
        val raw = BitmapFactory.decodeFile(
            imageFile.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return@withContext ""

        val rotated = PdfTextExtractor.applyExifRotationIfNeeded(imageFile, raw)
        var processed: Bitmap? = null
        val tess = TessBaseAPI()
        return@withContext try {
            if (!tess.init(tessRootDir.absolutePath, "ben", TessBaseAPI.OEM_LSTM_ONLY)) {
                ""
            } else {
                tess.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO)
                processed = OcrImagePreprocessor.preprocessForOcr(rotated)
                tess.setImage(processed)
                BengaliTextNormalizer.normalize(tess.utF8Text.orEmpty())
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Bengali image OCR error: ${t.javaClass.simpleName}")
            ""
        } finally {
            runCatching { tess.recycle() }
            if (processed != null && processed !== rotated) processed.recycle()
            rotated.recycle()
        }
    }

    private fun extractNormalizedLineBoxes(
        tess: TessBaseAPI,
        bitmapWidth: Int,
        bitmapHeight: Int
    ): List<CircularLineBox> {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return emptyList()
        return runCatching {
            val iterator = tess.resultIterator ?: return@runCatching emptyList()
            val level = TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
            val out = ArrayList<CircularLineBox>()
            iterator.begin()
            var count = 0
            do {
                val text = iterator.getUTF8Text(level)?.let { BengaliTextNormalizer.normalize(it) }.orEmpty()
                if (text.isNotBlank()) {
                    val box = iterator.getBoundingRect(level)
                    val normRect = if (box != null && box.width() > 0 && box.height() > 0) {
                        NormalizedRect(
                            left = (box.left.toFloat() / bitmapWidth).coerceIn(0f, 1f),
                            top = (box.top.toFloat() / bitmapHeight).coerceIn(0f, 1f),
                            right = (box.right.toFloat() / bitmapWidth).coerceIn(0f, 1f),
                            bottom = (box.bottom.toFloat() / bitmapHeight).coerceIn(0f, 1f)
                        )
                    } else null
                    out.add(CircularLineBox(text = text, rect = normRect))
                    count++
                }
            } while (count < 250 && iterator.next(level))
            iterator.delete()
            out
        }.getOrDefault(emptyList())
    }

    private fun ocrReadabilityScore(text: String, confidence: Int): Float {
        if (text.isBlank()) return 0f
        val bnChars = BengaliTextNormalizer.countBengaliChars(text).coerceAtMost(400)
        val signal = BengaliTextNormalizer.readableSignalScore(text)
        return (confidence.coerceIn(0, 100) * 0.65f) + (signal * 20f) + (bnChars / 40f)
    }

    private fun adaptiveMaxRenderEdgePx(): Int {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        return when {
            maxHeapMb >= 384L -> HIGH_RENDER_EDGE_PX
            maxHeapMb >= 224L -> DEFAULT_RENDER_EDGE_PX
            else -> LOW_HEAP_RENDER_EDGE_PX
        }
    }

    fun deleteModel(): Boolean {
        // Bundled asset model can always be re-extracted offline immediately.
        val ok = if (modelFile.exists()) modelFile.delete() else true
        _modelState.value = BengaliOcrModelState.READY
        return ok
    }

    companion object {
        private const val TAG = "BengaliOcrEngine"
        private const val TESS_ROOT_DIR = "tesseract"
        private const val BUNDLED_ASSET_PATH = "tessdata/ben.traineddata"
        const val MAX_SCAN_PAGES = 16
        private const val HIGH_RENDER_EDGE_PX = 2600
        private const val DEFAULT_RENDER_EDGE_PX = 2200
        private const val LOW_HEAP_RENDER_EDGE_PX = 1800
        private const val MIN_MODEL_BYTES = 500_000L
        private const val BUNDLED_EXPECTED_BYTES = 855_841L
    }
}
