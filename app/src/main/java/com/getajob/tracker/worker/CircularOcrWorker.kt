package com.getajob.tracker.worker

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.getajob.tracker.GetAJobApp
import com.getajob.tracker.data.doc.PdfTextExtractor
import com.getajob.tracker.data.doc.SharedCircularStore
import com.getajob.tracker.domain.BengaliTextNormalizer
import com.getajob.tracker.domain.CircularRuleDetectionReport
import com.getajob.tracker.domain.CircularRuleDetector
import com.getajob.tracker.domain.MultiAppPolicy
import com.getajob.tracker.domain.RuleDetectionStatus
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Automatic background Bengali/English OCR analyzer for shared circular PDFs.
 *
 * Guarantees:
 * - Reuses cached PDFs in [SharedCircularStore] without re-downloading.
 * - Deduplicates via unique WorkManager work keyed by PDF SHA-256 (`circular_ocr_<sha256>`).
 * - Never repeats completed valid analysis when content fingerprint AND `analysisVersion` match.
 * - Validates `%PDF-` magic bytes & actual SHA-256 fingerprint before scanning.
 * - Uses digital PDF text layer ONLY when ALL pages contain readable digital text (mixed
 *   digital+scanned circulars always fall through to full offline Tesseract OCR!).
 * - Never maps OCR failure, incomplete page coverage, conflicts, or empty output to `NO_MATCH`.
 * - Retries recoverable failures with bounded exponential backoff (`MAX_RETRIES = 3`).
 */
class CircularOcrWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? GetAJobApp ?: return Result.success()
        val sha256 = inputData.getString(KEY_SHA256)?.takeIf { it.isNotBlank() } ?: return Result.success()
        val primaryPostId = inputData.getString(KEY_PRIMARY_POST_ID)
        val forceRetry = inputData.getBoolean(KEY_FORCE_RETRY, false)

        val store = app.container.sharedCircularStore
        val pipeline = app.container.documentTextPipeline
        val ruleCache = app.container.circularRuleCache

        val entry = store.getEntryForHash(sha256) ?: return Result.success()
        val pdfFile = store.getFileForHash(sha256)
            ?: File(entry.fileName).takeIf { SharedCircularStore.isValidPdfHeader(it) }
            ?: run {
                store.saveOcrReportForHash(
                    sha256,
                    CircularRuleDetectionReport(
                        status = RuleDetectionStatus.OCR_FAILED,
                        matches = emptyList(),
                        multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                        note = "Cached circular PDF is missing or invalid.",
                        verificationReason = "The cached circular file could not be opened.",
                        sourceUrlOrHash = sha256,
                        sourceSizeBytes = entry.sizeBytes,
                        analyzedAtEpochMillis = System.currentTimeMillis(),
                        analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
                    ),
                    allowOverwriteNewer = forceRetry
                )
                return Result.success()
            }

        // Verify content fingerprint matches entry SHA-256 before trusting any cached OCR report.
        val actualSha = runCatching { store.sha256Hex(pdfFile) }.getOrNull()
        if (actualSha != null && actualSha != sha256) {
            Log.w(TAG, "sha_mismatch expected=${sha256.take(8)} actual=${actualSha.take(8)}")
            store.saveOcrReportForHash(
                sha256,
                CircularRuleDetectionReport(
                    status = RuleDetectionStatus.RETRY_ELIGIBLE,
                    matches = emptyList(),
                    multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                    note = "Circular PDF changed; re-analysis required.",
                    verificationReason = "Document content changed since the last analysis.",
                    sourceUrlOrHash = actualSha,
                    sourceSizeBytes = pdfFile.length(),
                    analyzedAtEpochMillis = System.currentTimeMillis(),
                    analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
                ),
                allowOverwriteNewer = true
            )
            return Result.success()
        }

        // Skip redundant work if a fresh valid report already exists for this exact PDF fingerprint & version.
        if (!forceRetry && !store.needsOcrAnalysis(entry, pdfFile)) {
            Log.i(TAG, "skip_fresh sha=${sha256.take(8)} v=${entry.ocrReport?.analysisVersion} status=${entry.ocrReport?.status}")
            return Result.success()
        }

        // Mark PENDING while analysis runs so UI displays "Checking…".
        store.markOcrPendingForHash(sha256, force = forceRetry)

        val structuralPageCount = runCatching {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { it.pageCount }
            }
        }.getOrDefault(0)

        if (structuralPageCount <= 0) {
            val failed = CircularRuleDetectionReport(
                status = RuleDetectionStatus.OCR_FAILED,
                matches = emptyList(),
                multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                note = "Unable to open this circular PDF. It may be corrupted or password-protected.",
                verificationReason = "PDF contains no readable pages or failed to open.",
                sourceUrlOrHash = sha256,
                sourceSizeBytes = pdfFile.length(),
                analyzedAtEpochMillis = System.currentTimeMillis(),
                analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
            )
            store.saveOcrReportForHash(sha256, failed, allowOverwriteNewer = forceRetry)
            return Result.success()
        }

        // 1. Fast path ONLY for pure digital PDFs where ALL pages contain readable text.
        //    Mixed digital+scanned PDFs MUST fall through to full offline Bengali OCR!
        val digitalReport: CircularRuleDetectionReport? = runCatching {
            val digitalPages = PdfTextExtractor.extractDigitalPdfPages(pdfFile.readBytes())
            // Require exact 1:1 stream-to-page match so multi-stream/mixed scanned PDFs fall
            // through to full offline Bengali OCR with exact PdfRenderer page numbers.
            val allPagesReadable = digitalPages.size == structuralPageCount &&
                digitalPages.all { (_, txt) ->
                    BengaliTextNormalizer.countBengaliChars(txt) >= MIN_DIGITAL_PAGE_BENGALI_CHARS ||
                        txt.count { it in 'a'..'z' || it in 'A'..'Z' } >= MIN_DIGITAL_PAGE_LATIN_CHARS
                }
            if (allPagesReadable) {
                CircularRuleDetector.detectAcrossPages(
                    pages = digitalPages,
                    ocrAvailable = true,
                    ocrFailed = false,
                    sourceUrlOrHash = sha256,
                    sourceSizeBytes = pdfFile.length(),
                    minBengaliCharsForNegative = CircularRuleDetector.MIN_BENGALI_CHARS_FOR_VERIFIED_NEGATIVE,
                    totalPages = structuralPageCount,
                    engineSummary = "Digital PDF text"
                )
            } else null
        }.getOrNull()

        val report = if (digitalReport != null && digitalReport.isSuccessState) {
            Log.i(TAG, "digital_ok sha=${sha256.take(8)} pages=${digitalReport.pagesProcessed}/${digitalReport.totalPages} status=${digitalReport.status}")
            digitalReport
        } else {
            // 2. Offline bundled Bengali Tesseract OCR for scanned-photo and mixed PDFs!
            if (!pipeline.isBengaliModelReady()) {
                val extracted = pipeline.ensureBengaliModelReady()
                if (extracted.isFailure) {
                    Log.w(TAG, "model_unavailable sha=${sha256.take(8)} err=${extracted.exceptionOrNull()?.javaClass?.simpleName}")
                    store.saveOcrReportForHash(
                        sha256,
                        CircularRuleDetectionReport(
                            status = RuleDetectionStatus.OCR_UNAVAILABLE,
                            matches = emptyList(),
                            multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                            note = "Bengali OCR model could not be prepared.",
                            verificationReason = "Offline OCR model could not be initialized.",
                            sourceUrlOrHash = sha256,
                            sourceSizeBytes = pdfFile.length(),
                            analyzedAtEpochMillis = System.currentTimeMillis(),
                            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                            totalPages = structuralPageCount
                        ),
                        allowOverwriteNewer = false
                    )
                    return if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
                }
            }

            val (_, ocrReport) = runCatching {
                pipeline.extractBengaliCircular(
                    pdfFile = pdfFile,
                    sourceUrlOrHash = sha256
                )
            }.getOrElse { err ->
                Log.w(TAG, "ocr_exception sha=${sha256.take(8)} err=${err.javaClass.simpleName} attempt=$runAttemptCount")
                emptyList<com.getajob.tracker.data.doc.BengaliPageText>() to CircularRuleDetectionReport(
                    status = if (runAttemptCount < MAX_RETRIES) RuleDetectionStatus.RETRY_ELIGIBLE else RuleDetectionStatus.OCR_FAILED,
                    matches = emptyList(),
                    multiAppPolicy = MultiAppPolicy.NOT_VERIFIED,
                    note = "Analysis failed on this circular. Please verify in the original circular.",
                    verificationReason = "Unexpected OCR failure (${err.javaClass.simpleName}).",
                    sourceUrlOrHash = sha256,
                    sourceSizeBytes = pdfFile.length(),
                    analyzedAtEpochMillis = System.currentTimeMillis(),
                    analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION,
                    totalPages = structuralPageCount
                )
            }
            ocrReport
        }

        val finalReport = report.copy(
            sourceUrlOrHash = sha256,
            sourceSizeBytes = pdfFile.length(),
            analysisVersion = CircularRuleDetectionReport.CURRENT_ANALYSIS_VERSION
        )

        store.saveOcrReportForHash(
            sha256,
            finalReport,
            allowOverwriteNewer = forceRetry && finalReport.isSuccessState
        )
        val allRefs = if (!primaryPostId.isNullOrBlank()) {
            entry.referencingPostIds + primaryPostId
        } else {
            entry.referencingPostIds
        }
        for (pid in allRefs) {
            val prev = ruleCache.get(pid)
            val preserveExistingSuccess = !finalReport.isSuccessState &&
                prev?.isSuccessState == true &&
                prev.analysisVersion <= finalReport.analysisVersion &&
                prev.sourceSizeBytes == finalReport.sourceSizeBytes
            if (!preserveExistingSuccess) {
                ruleCache.save(pid, finalReport)
            }
        }

        Log.i(
            TAG,
            "done sha=${sha256.take(8)} v=${finalReport.analysisVersion} status=${finalReport.status} pages=${finalReport.pagesProcessed}/${finalReport.totalPages} complete=${finalReport.coverageComplete} refs=${allRefs.size} attempt=$runAttemptCount"
        )

        // Retry only recoverable transient/insufficient-text errors — never loop endlessly on
        // CONFLICTING, OCR_FAILED (after cap), or UNABLE_TO_VERIFY with unreadable pages.
        val shouldRetry = (finalReport.status == RuleDetectionStatus.RETRY_ELIGIBLE ||
            finalReport.status == RuleDetectionStatus.OCR_UNAVAILABLE) &&
            runAttemptCount < MAX_RETRIES
        return if (shouldRetry) Result.retry() else Result.success()
    }

    companion object {
        private const val TAG = "CircularOcrWorker"
        const val KEY_SHA256 = "sha256"
        const val KEY_PRIMARY_POST_ID = "primary_post_id"
        const val KEY_FORCE_RETRY = "force_retry"
        const val MAX_RETRIES = 3
        private const val MIN_DIGITAL_PAGE_BENGALI_CHARS = 30
        private const val MIN_DIGITAL_PAGE_LATIN_CHARS = 60

        fun buildRequest(
            sha256: String,
            primaryPostId: String? = null,
            forceRetry: Boolean = false
        ) = OneTimeWorkRequestBuilder<CircularOcrWorker>()
            .setInputData(
                workDataOf(
                    KEY_SHA256 to sha256,
                    KEY_PRIMARY_POST_ID to primaryPostId.orEmpty(),
                    KEY_FORCE_RETRY to forceRetry
                )
            )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .build()
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        fun enqueueForSha256(
            context: Context,
            sha256: String,
            primaryPostId: String? = null,
            policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP,
            forceRetry: Boolean = false
        ) {
            if (sha256.isBlank()) return
            val workName = "circular_ocr_${sha256.take(24)}"
            val request = buildRequest(sha256, primaryPostId, forceRetry)
            runCatching {
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(workName, policy, request)
            }
        }
    }
}
