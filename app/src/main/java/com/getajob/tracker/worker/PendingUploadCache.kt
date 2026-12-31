package com.getajob.tracker.worker

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class StagingDiagnostics(
    val activeTempFiles: Int,
    val stagingBytes: Long,
    val cleanedFilesTotal: Int
)

data class StagedUploadFile(
    val file: File,
    val sizeBytes: Long,
    val displayName: String?,
    val mimeType: String
)

class UploadValidationException(message: String) : IOException(message)

/**
 * Pure content-based file validator (magic bytes & size limits) for untrusted uploads (S4).
 * Never trusts filenames or extensions alone.
 */
object UploadContentValidator {

    const val MAX_PDF_BYTES = 25L * 1024L * 1024L
    const val MAX_IMAGE_BYTES = 10L * 1024L * 1024L
    private const val HEADER_PEEK_BYTES = 16

    fun detectMimeTypeFromMagicBytes(header: ByteArray): String? {
        if (header.size >= 5 &&
            header[0] == 0x25.toByte() && // %
            header[1] == 0x50.toByte() && // P
            header[2] == 0x44.toByte() && // D
            header[3] == 0x46.toByte() && // F
            header[4] == 0x2D.toByte()    // -
        ) {
            return "application/pdf"
        }

        if (header.size >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }

        if (header.size >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
        ) {
            return "image/png"
        }

        if (header.size >= 12 &&
            header[0] == 'R'.code.toByte() &&
            header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() &&
            header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() &&
            header[11] == 'P'.code.toByte()
        ) {
            return "image/webp"
        }

        return null
    }

    fun maxAllowedBytesForMime(detectedMimeType: String): Long = when (detectedMimeType) {
        "application/pdf" -> MAX_PDF_BYTES
        "image/jpeg", "image/png", "image/webp" -> MAX_IMAGE_BYTES
        else -> throw UploadValidationException("Unsupported file type: $detectedMimeType")
    }

    fun validateAndCopyStream(
        input: InputStream,
        dest: File,
        imagesOnly: Boolean = false
    ): Pair<String, Long> {
        val header = ByteArray(HEADER_PEEK_BYTES)
        val headerRead = readFullyUpTo(input, header)
        if (headerRead <= 0) {
            throw UploadValidationException("Selected file is empty")
        }

        val detectedMime = detectMimeTypeFromMagicBytes(header.copyOf(headerRead))
            ?: throw UploadValidationException("Unsupported or malformed file content (expected PDF, JPEG, PNG, or WebP)")

        if (imagesOnly && !detectedMime.startsWith("image/")) {
            throw UploadValidationException("Expected an image file (JPEG, PNG, or WebP)")
        }

        val maxBytes = maxAllowedBytesForMime(detectedMime)
        var totalBytes = headerRead.toLong()
        if (totalBytes > maxBytes) {
            throw UploadValidationException("File exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB)")
        }

        dest.outputStream().use { output ->
            output.write(header, 0, headerRead)
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                totalBytes += read
                if (totalBytes > maxBytes) {
                    throw UploadValidationException("File exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB)")
                }
                output.write(buffer, 0, read)
            }
        }
        return detectedMime to totalBytes
    }

    private fun readFullyUpTo(input: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read == -1) break
            offset += read
        }
        return offset
    }
}

/**
 * Enforces the zero-local file invariant and S4 upload safety:
 * - All pending uploads live strictly in cacheDir/pending_uploads/<uuid>.tmp
 * - Strict size caps & magic-byte validation
 * - Explicit HTTPS requirement for remote downloads
 * - Cleanup on failure, cancellation, and post-upload confirmation
 */
class PendingUploadCache(private val baseDir: File) {

    constructor(context: Context) : this(File(context.applicationContext.cacheDir, DIR_NAME))

    private val cleanedCounter = AtomicInteger(0)
    // Canonical paths actively being read, processed (OCR), rendered, or uploaded by a live coroutine/worker.
    private val inUsePaths = ConcurrentHashMap.newKeySet<String>()

    fun markInUse(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).canonicalPath }.getOrNull()?.let { inUsePaths.add(it) }
    }

    fun releaseInUse(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).canonicalPath }.getOrNull()?.let { inUsePaths.remove(it) }
    }

    fun isInUse(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return runCatching { File(path).canonicalPath }.getOrNull()?.let { it in inUsePaths } == true
    }

    fun diagnostics(): StagingDiagnostics {
        if (!baseDir.exists()) {
            return StagingDiagnostics(activeTempFiles = 0, stagingBytes = 0L, cleanedFilesTotal = cleanedCounter.get())
        }
        val files = baseDir.listFiles()?.filter { it.isFile }.orEmpty()
        return StagingDiagnostics(
            activeTempFiles = files.size,
            stagingBytes = files.sumOf { it.length() },
            cleanedFilesTotal = cleanedCounter.get()
        )
    }

    val directory: File
        get() {
            if (!baseDir.exists()) baseDir.mkdirs()
            return baseDir
        }

    fun newTempFile(): File = File(directory, "${UUID.randomUUID()}.tmp")

    suspend fun stageFromUri(
        contentResolver: ContentResolver,
        uri: Uri,
        imagesOnly: Boolean = false
    ): StagedUploadFile = withContext(Dispatchers.IO) {
        var displayName: String? = null
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) displayName = cursor.getString(idx)
            }
        }

        val dest = newTempFile()
        try {
            val (detectedMime, sizeBytes) = contentResolver.openInputStream(uri)?.use { input ->
                UploadContentValidator.validateAndCopyStream(input, dest, imagesOnly = imagesOnly)
            } ?: throw IOException("Unable to open selected document stream")

            StagedUploadFile(
                file = dest,
                sizeBytes = sizeBytes,
                displayName = displayName,
                mimeType = detectedMime
            )
        } catch (ce: CancellationException) {
            dest.delete()
            throw ce
        } catch (e: Exception) {
            dest.delete()
            throw e
        }
    }

    suspend fun stageFromUrl(httpClient: OkHttpClient, url: String): StagedUploadFile =
        withContext(Dispatchers.IO) {
            val cleanedUrl = url.trim()
            if (!cleanedUrl.startsWith("https://", ignoreCase = true)) {
                throw UploadValidationException("Only HTTPS URLs are permitted for in-app downloads")
            }

            val dest = newTempFile()
            try {
                val request = Request.Builder().url(cleanedUrl).get().build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code} downloading circular PDF")
                    }
                    val contentLength = response.header("Content-Length")?.toLongOrNull()
                    if (contentLength != null && contentLength > UploadContentValidator.MAX_PDF_BYTES) {
                        throw UploadValidationException("Remote PDF exceeds maximum allowed size (25 MB)")
                    }
                    val (detectedMime, sizeBytes) = response.body.byteStream().use { input ->
                        UploadContentValidator.validateAndCopyStream(input, dest, imagesOnly = false)
                    }
                    val guessedName = cleanedUrl.substringAfterLast('/').substringBefore('?').takeIf { it.isNotBlank() }
                    StagedUploadFile(
                        file = dest,
                        sizeBytes = sizeBytes,
                        displayName = guessedName,
                        mimeType = detectedMime
                    )
                }
            } catch (ce: CancellationException) {
                dest.delete()
                throw ce
            } catch (e: Exception) {
                dest.delete()
                throw e
            }
        }

    fun deleteFile(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val target = File(path)
        if (isInUse(target.absolutePath)) return false
        return if (target.exists() && target.delete()) {
            cleanedCounter.incrementAndGet()
            true
        } else false
    }

    fun totalSizeBytes(): Long {
        if (!baseDir.exists()) return 0L
        return baseDir.listFiles()?.filter { it.isFile }?.sumOf { it.length() } ?: 0L
    }

    /**
     * Removes ONLY eligible staging files (`.tmp` / `.part`) that are:
     * 1. NOT referenced by any DB/Kit record ([activeTempPaths])
     * 2. NOT currently locked in use by an active worker/processor ([inUsePaths])
     * 3. Older than [maxAgeMillis] (used strictly as a safety grace period, never alone!)
     */
    fun sweepOrphans(
        activeTempPaths: Set<String>,
        maxAgeMillis: Long = ORPHAN_MAX_AGE_MILLIS,
        nowMillis: Long = System.currentTimeMillis()
    ): Int {
        if (!baseDir.exists()) return 0
        val normalizedActive = activeTempPaths.mapNotNull {
            runCatching { File(it).canonicalPath }.getOrNull()
        }.toSet()
        var deleted = 0
        baseDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val isEligibleTemp = file.name.endsWith(".tmp") || file.name.endsWith(".part")
            if (!isEligibleTemp) return@forEach
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            val age = nowMillis - file.lastModified()
            val isActive = canonical in normalizedActive || canonical in inUsePaths
            if (!isActive && age >= maxAgeMillis) {
                if (file.delete()) {
                    cleanedCounter.incrementAndGet()
                    deleted++
                }
            }
        }
        return deleted
    }

    fun purgeInactive(activeTempPaths: Set<String>): Int {
        if (!baseDir.exists()) return 0
        val normalizedActive = activeTempPaths.mapNotNull {
            runCatching { File(it).canonicalPath }.getOrNull()
        }.toSet()
        var deleted = 0
        baseDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val isEligibleTemp = file.name.endsWith(".tmp") || file.name.endsWith(".part")
            if (!isEligibleTemp) return@forEach
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return@forEach
            if (canonical !in normalizedActive && canonical !in inUsePaths) {
                if (file.delete()) {
                    cleanedCounter.incrementAndGet()
                    deleted++
                }
            }
        }
        return deleted
    }

    companion object {
        const val DIR_NAME = "pending_uploads"
        const val ORPHAN_MAX_AGE_MILLIS = 24L * 60L * 60L * 1000L
    }
}
