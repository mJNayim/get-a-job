package com.getajob.tracker.ui.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.getajob.tracker.data.doc.BengaliOcrEngine
import com.getajob.tracker.data.doc.BengaliOcrModelState
import com.getajob.tracker.data.doc.CircularRuleCache
import com.getajob.tracker.data.doc.DocumentTextPipeline
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.data.remote.DriveAuthOutcome
import com.getajob.tracker.data.remote.GoogleDriveApiClient
import com.getajob.tracker.data.remote.GoogleDriveAuthManager
import com.getajob.tracker.data.repository.JobRepository
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CircularRuleDetector
import com.getajob.tracker.worker.CircularPreloadManager
import com.getajob.tracker.worker.UploadContentValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class PdfViewerUiState(
    val isLoading: Boolean = true,
    val loadingLabel: String = "Opening PDF…",
    val error: String? = null,
    val pdfFile: File? = null,
    val pageCount: Int = 0,
    val usedCachedCopy: Boolean = false,
    val searchQuery: String = "",
    val matchingPages: List<Int> = emptyList(),
    val isSearching: Boolean = false,
    val searchNote: String? = null,
    val isScanningRules: Boolean = false,
    val ruleScanProgress: String? = null,
    val ruleReport: CircularRuleDetectionReport? = null,
    val bengaliModelState: BengaliOcrModelState = BengaliOcrModelState.NOT_DOWNLOADED,
    val statusMessage: String? = null
)

class PdfViewerViewModel(
    private val appContext: Context,
    private val postPrimaryId: String?,
    private val remoteUrl: String?,
    private val driveFileId: String?,
    private val localFilePath: String?,
    private val isCircular: Boolean,
    private val httpClient: OkHttpClient,
    private val preloadManager: CircularPreloadManager,
    private val driveApiClient: GoogleDriveApiClient,
    private val driveAuthManager: GoogleDriveAuthManager,
    private val jobRepository: JobRepository,
    private val bengaliOcrEngine: BengaliOcrEngine,
    private val circularRuleCache: CircularRuleCache? = null,
    private val sharedCircularStore: SharedCircularStore? = null,
    private val documentTextPipeline: DocumentTextPipeline = DocumentTextPipeline(bengaliOcrEngine)
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        PdfViewerUiState(bengaliModelState = bengaliOcrEngine.modelState.value)
    )
    val uiState: StateFlow<PdfViewerUiState> = _uiState.asStateFlow()

    private var fileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private val renderMutex = Mutex()
    private var cachedExtractedTextByPage: List<Pair<Int, String>>? = null
    private var ownedTempFile: File? = null
    private var activeSharedFile: File? = null

    // Bounded bitmap memory cache (~20 MB max) so large PDFs never OOM on mobile devices.
    private val bitmapCache = object : LruCache<Int, Bitmap>(20 * 1024 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int = value.byteCount
    }

    init {
        viewModelScope.launch {
            bengaliOcrEngine.modelState.collect { st ->
                _uiState.value = _uiState.value.copy(bengaliModelState = st)
            }
        }
        // Reactively display background CircularOcrWorker results as soon as they finish!
        if (isCircular && !postPrimaryId.isNullOrBlank() && sharedCircularStore != null) {
            viewModelScope.launch {
                sharedCircularStore.reportsByPostId.collect { map ->
                    val updated = map[postPrimaryId]
                    if (updated != null) {
                        _uiState.value = _uiState.value.copy(ruleReport = updated)
                    }
                }
            }
        }
        loadPdf()
    }

    fun retry() = loadPdf()

    private fun loadPdf() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isLoading = true,
                loadingLabel = "Opening PDF…",
                error = null
            )
            closeRenderer()

            try {
                val (file, fromCache) = resolvePdfFile()
                openRenderer(file)
                val count = renderer?.pageCount ?: 0
                if (count <= 0) error("PDF contains no readable pages.")

                val cachedSharedReport = if (isCircular && !postPrimaryId.isNullOrBlank()) {
                    preloadManager.ensureOcrScheduledIfNeeded(postPrimaryId, file, "viewer_open")
                    sharedCircularStore?.getEntryForPost(postPrimaryId)?.ocrReport
                } else null
                val cachedLocalReport = if (isCircular && !postPrimaryId.isNullOrBlank()) {
                    circularRuleCache?.get(postPrimaryId)?.takeIf {
                        circularRuleCache.isFreshFor(postPrimaryId, remoteUrl, file.length())
                    }
                } else null
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    pdfFile = file,
                    pageCount = count,
                    usedCachedCopy = fromCache,
                    ruleReport = cachedSharedReport ?: cachedLocalReport,
                    error = null
                )
            } catch (se: SecurityException) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = "This PDF is password-protected or cannot be opened."
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    error = e.message ?: "Unable to load PDF."
                )
            }
        }
    }

    private suspend fun resolvePdfFile(): Pair<File, Boolean> = withContext(Dispatchers.IO) {
        // 1. Explicit valid local file path.
        if (!localFilePath.isNullOrBlank()) {
            val f = File(localFilePath)
            if (SharedCircularStore.isValidPdfHeader(f)) return@withContext f to true
        }

        // 2. Shared cache-first lookup BEFORE any network/public-details call!
        val dbPostInitial = if (isCircular && !postPrimaryId.isNullOrBlank()) {
            jobRepository.getAllJobsSnapshot().firstOrNull { it.postPrimaryId == postPrimaryId }
        } else null
        var knownCircularId = dbPostInitial?.circularId
        if (isCircular && !postPrimaryId.isNullOrBlank()) {
            preloadManager.getCachedCircularFileWithMetrics(postPrimaryId, remoteUrl ?: dbPostInitial?.circularPdfUrl, knownCircularId)?.let { cached ->
                activeSharedFile = cached
                sharedCircularStore?.markFileInUse(cached)
                return@withContext cached to true
            }
        }

        // 3. Google Drive file ID via authenticated REST v3 alt=media.
        if (!driveFileId.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(loadingLabel = "Loading from Google Drive…")
            val auth = driveAuthManager.requestAuthorization()
            if (auth !is DriveAuthOutcome.Authorized) {
                error("Google Drive sign-in required to open this document.")
            }
            val viewerDir = File(appContext.cacheDir, VIEWER_CACHE_DIR).apply { mkdirs() }
            val dest = File(viewerDir, "drive_${driveFileId.take(24)}.pdf")
            if (dest.exists() && SharedCircularStore.isValidPdfHeader(dest)) {
                ownedTempFile = dest
                markViewerActive(dest)
                return@withContext dest to true
            } else if (dest.exists()) {
                dest.delete()
            }
            markViewerActive(dest)
            try {
                driveApiClient.downloadFileTo(auth.accessToken, driveFileId, dest)
                ownedTempFile = dest
                validatePdfHeader(dest)
                return@withContext dest to false
            } catch (e: Exception) {
                releaseViewerActive(dest)
                dest.delete()
                throw e
            }
        }

        // 4. Resolve circular URL & advertisement_no lazily if needed, then re-check SharedCircularStore!
        var targetUrl = remoteUrl?.trim()?.takeIf { it.isNotEmpty() } ?: dbPostInitial?.circularPdfUrl
        if ((targetUrl == null || knownCircularId == null) && isCircular && !postPrimaryId.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(loadingLabel = "Fetching circular link…")
            runCatching { jobRepository.fetchAndPersistPublicDetails(postPrimaryId, forceRefresh = false) }
            val refreshed = jobRepository.getAllJobsSnapshot().firstOrNull { it.postPrimaryId == postPrimaryId }
            targetUrl = targetUrl ?: refreshed?.circularPdfUrl
            knownCircularId = knownCircularId ?: refreshed?.circularId
        }
        if (targetUrl == null) {
            error("No PDF URL or file reference is available for this item.")
        }
        if (!targetUrl.startsWith("https://", ignoreCase = true)) {
            error("Only HTTPS PDF links can be loaded in-app.")
        }

        // Unified cache-first + coalesced download path for ALL Circular openings (Jobs, Applied, Job Detail)!
        if (isCircular && !postPrimaryId.isNullOrBlank()) {
            _uiState.value = _uiState.value.copy(loadingLabel = "Opening Circular…")
            val resolved = preloadManager.resolveCircular(
                postPrimaryId = postPrimaryId,
                pdfUrl = targetUrl,
                circularId = knownCircularId,
                isUserInitiated = true
            ) ?: error("Unable to load Circular PDF. Check your internet connection and try again.")
            activeSharedFile = resolved.first
            sharedCircularStore?.markFileInUse(resolved.first)
            return@withContext resolved
        }

        _uiState.value = _uiState.value.copy(loadingLabel = "Downloading PDF…")
        val viewerDir = File(appContext.cacheDir, VIEWER_CACHE_DIR).apply { mkdirs() }
        val dest = File(viewerDir, "remote_${targetUrl.hashCode().toUInt()}.pdf")
        val part = File(viewerDir, "${dest.name}.part")
        markViewerActive(dest)
        try {
            val req = Request.Builder().url(targetUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} downloading PDF")
                val (mime, _) = resp.body.byteStream().use { input ->
                    UploadContentValidator.validateAndCopyStream(input, part, imagesOnly = false)
                }
                if (mime != "application/pdf") error("Server did not return a valid PDF document.")
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            ownedTempFile = dest
            dest to false
        } catch (e: Exception) {
            releaseViewerActive(dest)
            part.delete()
            throw e
        }
    }

    private fun validatePdfHeader(file: File) {
        val header = ByteArray(8)
        val read = file.inputStream().use { it.read(header) }
        val mime = UploadContentValidator.detectMimeTypeFromMagicBytes(header.copyOf(read.coerceAtLeast(0)))
        if (mime != "application/pdf") {
            file.delete()
            error("Downloaded file is not a valid PDF document.")
        }
    }

    private suspend fun openRenderer(file: File) = withContext(Dispatchers.IO) {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            val r = PdfRenderer(pfd)
            fileDescriptor = pfd
            renderer = r
        } catch (e: Exception) {
            runCatching { pfd.close() }
            throw e
        }
    }

    suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Bitmap? {
        bitmapCache.get(pageIndex)?.takeIf { !it.isRecycled }?.let { return it }
        return renderMutex.withLock {
            bitmapCache.get(pageIndex)?.takeIf { !it.isRecycled }?.let { return@withLock it }
            withContext(Dispatchers.IO) {
                val r = renderer ?: return@withContext null
                if (pageIndex !in 0 until r.pageCount) return@withContext null
                r.openPage(pageIndex).use { page ->
                    val clampedWidth = targetWidthPx.coerceIn(480, 1440)
                    val scale = clampedWidth.toFloat() / page.width.coerceAtLeast(1).toFloat()
                    val h = (page.height * scale).toInt().coerceIn(320, 2600)
                    val bmp = Bitmap.createBitmap(clampedWidth, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmapCache.put(pageIndex, bmp)
                    bmp
                }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
        if (query.isBlank()) {
            _uiState.value = _uiState.value.copy(matchingPages = emptyList(), searchNote = null)
        }
    }

    fun runSearch() {
        val query = _uiState.value.searchQuery.trim()
        val file = _uiState.value.pdfFile ?: return
        if (query.isEmpty()) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isSearching = true, searchNote = null)
            val pages = ensurePageTexts(file)
            val lower = query.lowercase()
            val hits = pages.filter { (_, text) -> text.lowercase().contains(lower) }.map { it.first }
            _uiState.value = _uiState.value.copy(
                isSearching = false,
                matchingPages = hits,
                searchNote = if (hits.isEmpty()) {
                    if (pages.all { it.second.isBlank() }) {
                        "No searchable text detected in this scanned PDF."
                    } else {
                        "No matches found for \"$query\"."
                    }
                } else {
                    "Found on page(s): ${hits.joinToString(", ")}"
                }
            )
        }
    }

    fun downloadBengaliModelAndScanRules() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isScanningRules = true,
                ruleScanProgress = "Preparing offline Bengali OCR…"
            )
            val res = documentTextPipeline.ensureBengaliModelReady()
            if (res.isFailure) {
                _uiState.value = _uiState.value.copy(
                    isScanningRules = false,
                    ruleScanProgress = null,
                    statusMessage = "Failed to prepare offline Bengali OCR: ${res.exceptionOrNull()?.javaClass?.simpleName ?: "error"}"
                )
                return@launch
            }
            scanBengaliCircularRules()
        }
    }

    fun scanBengaliCircularRules() {
        if (_uiState.value.isScanningRules) return
        val file = _uiState.value.pdfFile ?: return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isScanningRules = true,
                ruleScanProgress = "Preparing Bengali OCR…"
            )
            val (pages, report) = documentTextPipeline.extractBengaliCircular(
                pdfFile = file,
                sourceUrlOrHash = remoteUrl ?: driveFileId,
                onProgress = { cur, total ->
                    _uiState.value = _uiState.value.copy(
                        ruleScanProgress = "Scanning page $cur of $total…"
                    )
                }
            )
            var finalReport = report.copy(
                sourceSizeBytes = file.length(),
                analysisVersion = com.getajob.tracker.domain.CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
            var preservedExistingReport: com.getajob.tracker.domain.CircularRuleDetectionReport? = null
            if (isCircular && !postPrimaryId.isNullOrBlank()) {
                sharedCircularStore?.let { store ->
                    runCatching {
                        val entry = store.getEntryForPost(postPrimaryId)
                            ?: store.registerOrReuse(file, postPrimaryId, remoteUrl)
                        finalReport = finalReport.copy(sourceUrlOrHash = entry.sha256)
                        val existing = entry.ocrReport
                        if (!finalReport.isSuccessState &&
                            existing?.isSuccessState == true &&
                            existing.analysisVersion <= finalReport.analysisVersion &&
                            existing.sourceSizeBytes == finalReport.sourceSizeBytes
                        ) {
                            preservedExistingReport = existing
                        }
                        store.saveOcrReportForHash(
                            entry.sha256,
                            finalReport,
                            allowOverwriteNewer = finalReport.isSuccessState
                        )
                    }
                }
                if (preservedExistingReport == null) {
                    circularRuleCache?.save(postPrimaryId, finalReport)
                }
            }
            if (pages.isNotEmpty()) {
                cachedExtractedTextByPage = pages.map { it.pageNumber to it.text }
            }
            _uiState.value = _uiState.value.copy(
                isScanningRules = false,
                ruleScanProgress = null,
                ruleReport = preservedExistingReport ?: finalReport,
                statusMessage = if (preservedExistingReport != null) {
                    "Re-scan did not complete; keeping the previous verified result."
                } else null
            )
        }
    }

    fun saveCopyToUri(destUri: Uri) {
        val src = _uiState.value.pdfFile ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                appContext.contentResolver.openOutputStream(destUri)?.use { out ->
                    src.inputStream().use { input -> input.copyTo(out) }
                } ?: error("Could not open destination file")
                _uiState.value = _uiState.value.copy(statusMessage = "PDF saved successfully.")
            }.onFailure { err ->
                _uiState.value = _uiState.value.copy(
                    statusMessage = "Failed to save PDF: ${err.message ?: "error"}"
                )
            }
        }
    }

    fun clearMessage() {
        _uiState.value = _uiState.value.copy(statusMessage = null)
    }

    private suspend fun ensurePageTexts(file: File): List<Pair<Int, String>> = withContext(Dispatchers.IO) {
        cachedExtractedTextByPage?.let { return@withContext it }
        val combined = documentTextPipeline.extractSearchablePages(appContext, file)
        if (combined.isNotEmpty()) cachedExtractedTextByPage = combined
        combined
    }

    private fun closeRenderer() {
        bitmapCache.evictAll()
        runCatching { renderer?.close() }
        runCatching { fileDescriptor?.close() }
        renderer = null
        fileDescriptor = null
    }

    override fun onCleared() {
        closeRenderer()
        activeSharedFile?.let {
            sharedCircularStore?.releaseFileInUse(it)
            activeSharedFile = null
        }
        ownedTempFile?.takeIf {
            it.parentFile?.name == VIEWER_CACHE_DIR
        }?.let {
            releaseViewerActive(it)
            runCatching { it.delete() }
        }
        super.onCleared()
    }

    companion object {
        const val VIEWER_CACHE_DIR = "pdf_viewer_cache"
        private val activeViewerPaths = ConcurrentHashMap.newKeySet<String>()

        fun markViewerActive(file: File?) {
            if (file == null) return
            runCatching { file.canonicalPath }.getOrNull()?.let { activeViewerPaths.add(it) }
        }

        fun releaseViewerActive(file: File?) {
            if (file == null) return
            runCatching { file.canonicalPath }.getOrNull()?.let { activeViewerPaths.remove(it) }
        }

        fun activeViewerCanonicalPaths(): Set<String> = activeViewerPaths.toSet()

        /**
         * Validates that an OCR bounding box lies strictly within normalized `[0..1]` page space
         * and is neither degenerate nor a misleading full-page box.
         */
        fun isValidNormalizedRect(rect: com.getajob.tracker.domain.NormalizedRect?): Boolean {
            if (rect == null) return false
            if (!rect.left.isFinite() || !rect.top.isFinite() || !rect.right.isFinite() || !rect.bottom.isFinite()) {
                return false
            }
            if (rect.left < 0f || rect.top < 0f || rect.right > 1f || rect.bottom > 1f) return false
            val w = rect.right - rect.left
            val h = rect.bottom - rect.top
            if (w <= 0.005f || h <= 0.003f) return false
            // Reject implausibly huge full-page boxes rather than drawing a misleading highlight.
            return (w * h) < 0.85f
        }

        fun factory(
            appContext: Context,
            postPrimaryId: String?,
            remoteUrl: String?,
            driveFileId: String?,
            localFilePath: String?,
            isCircular: Boolean,
            httpClient: OkHttpClient,
            preloadManager: CircularPreloadManager,
            driveApiClient: GoogleDriveApiClient,
            driveAuthManager: GoogleDriveAuthManager,
            jobRepository: JobRepository,
            bengaliOcrEngine: BengaliOcrEngine,
            circularRuleCache: CircularRuleCache? = null,
            sharedCircularStore: SharedCircularStore? = null,
            documentTextPipeline: DocumentTextPipeline = DocumentTextPipeline(bengaliOcrEngine)
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return PdfViewerViewModel(
                    appContext = appContext.applicationContext,
                    postPrimaryId = postPrimaryId,
                    remoteUrl = remoteUrl,
                    driveFileId = driveFileId,
                    localFilePath = localFilePath,
                    isCircular = isCircular,
                    httpClient = httpClient,
                    preloadManager = preloadManager,
                    driveApiClient = driveApiClient,
                    driveAuthManager = driveAuthManager,
                    jobRepository = jobRepository,
                    bengaliOcrEngine = bengaliOcrEngine,
                    circularRuleCache = circularRuleCache,
                    sharedCircularStore = sharedCircularStore,
                    documentTextPipeline = documentTextPipeline
                ) as T
            }
        }
    }
}
