package com.getajob.tracker.domain

import java.io.File
import java.io.RandomAccessFile
import java.util.Locale

enum class ImageFormat(val displayName: String, val mimeType: String, val extension: String) {
    JPEG("JPEG", "image/jpeg", "jpg"),
    PNG("PNG", "image/png", "png"),
    WEBP("WebP", "image/webp", "webp"),
    GIF("GIF", "image/gif", "gif"),
    BMP("BMP", "image/bmp", "bmp"),
    PDF("PDF", "application/pdf", "pdf"),
    UNKNOWN("Unknown", "application/octet-stream", "bin")
}

data class ImageInspectionResult(
    val format: ImageFormat,
    val sizeBytes: Long,
    val width: Int? = null,
    val height: Int? = null,
    val isDecodable: Boolean = false,
    val isTruncatedOrCorrupt: Boolean = false,
    val failureReason: String? = null
) {
    val mimeType: String get() = format.mimeType
    val isGenuineJpeg: Boolean get() = format == ImageFormat.JPEG && isDecodable && !isTruncatedOrCorrupt
    val isSupportedImage: Boolean get() = format == ImageFormat.JPEG || format == ImageFormat.PNG || format == ImageFormat.WEBP

    fun measuredSummary(): String {
        val dims = if (width != null && height != null) "${width}×${height} px" else "unknown dimensions"
        return "${format.displayName} · $dims · ${formatKb(sizeBytes)}"
    }

    companion object {
        fun formatKb(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            return String.format(Locale.US, "%.1f KB", kb)
        }
    }
}

/**
 * Pure-JVM content-based image format, dimension, and truncation inspector.
 * Never trusts filenames or extensions (handles misnamed `.bin` files accurately).
 */
object ImageFormatDetector {

    private const val MAX_SCAN_BYTES = 2 * 1024 * 1024

    fun inspectFile(file: File): ImageInspectionResult {
        if (!file.exists() || !file.isFile) {
            return ImageInspectionResult(
                format = ImageFormat.UNKNOWN,
                sizeBytes = 0L,
                isDecodable = false,
                isTruncatedOrCorrupt = true,
                failureReason = "File does not exist or is not readable."
            )
        }
        val size = file.length()
        if (size <= 0L) {
            return ImageInspectionResult(
                format = ImageFormat.UNKNOWN,
                sizeBytes = 0L,
                isDecodable = false,
                isTruncatedOrCorrupt = true,
                failureReason = "File is empty (0 bytes)."
            )
        }
        val bytesToRead = minOf(size, MAX_SCAN_BYTES.toLong()).toInt()
        val head = ByteArray(bytesToRead)
        val tail = ByteArray(minOf(size, 64L).toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.readFully(head)
            if (size > tail.size) {
                raf.seek(size - tail.size)
                raf.readFully(tail)
            } else {
                System.arraycopy(head, head.size - tail.size, tail, 0, tail.size)
            }
        }
        return inspectBytesInternal(head, tail, size)
    }

    fun inspectBytes(bytes: ByteArray): ImageInspectionResult {
        if (bytes.isEmpty()) {
            return ImageInspectionResult(
                format = ImageFormat.UNKNOWN,
                sizeBytes = 0L,
                isDecodable = false,
                isTruncatedOrCorrupt = true,
                failureReason = "Image data is empty (0 bytes)."
            )
        }
        val tailStart = (bytes.size - 64).coerceAtLeast(0)
        return inspectBytesInternal(bytes, bytes.copyOfRange(tailStart, bytes.size), bytes.size.toLong())
    }

    private fun inspectBytesInternal(head: ByteArray, tail: ByteArray, totalSize: Long): ImageInspectionResult {
        val format = detectFormat(head)
        return when (format) {
            ImageFormat.JPEG -> {
                val hasEoi = containsJpegEoi(tail)
                val dims = parseJpegDimensions(head)
                val corrupt = !hasEoi || dims == null
                val reason = when {
                    !hasEoi -> "JPEG data is truncated or missing end marker (EOI)."
                    dims == null -> "JPEG dimensions could not be parsed (corrupt header)."
                    else -> null
                }
                ImageInspectionResult(
                    format = format,
                    sizeBytes = totalSize,
                    width = dims?.first,
                    height = dims?.second,
                    isDecodable = !corrupt,
                    isTruncatedOrCorrupt = corrupt,
                    failureReason = reason
                )
            }
            ImageFormat.PNG -> {
                val dims = parsePngDimensions(head)
                val hasIend = containsPngIend(tail)
                val corrupt = dims == null || !hasIend
                val reason = when {
                    dims == null -> "PNG header (IHDR) is corrupt or missing."
                    !hasIend -> "PNG data is truncated or missing IEND marker."
                    else -> null
                }
                ImageInspectionResult(
                    format = format,
                    sizeBytes = totalSize,
                    width = dims?.first,
                    height = dims?.second,
                    isDecodable = !corrupt,
                    isTruncatedOrCorrupt = corrupt,
                    failureReason = reason
                )
            }
            ImageFormat.WEBP -> {
                val dims = parseWebpDimensions(head)
                ImageInspectionResult(
                    format = format,
                    sizeBytes = totalSize,
                    width = dims?.first,
                    height = dims?.second,
                    isDecodable = dims != null && totalSize >= 16L,
                    isTruncatedOrCorrupt = dims == null || totalSize < 16L,
                    failureReason = if (dims == null) "WebP dimensions could not be parsed." else null
                )
            }
            ImageFormat.GIF -> ImageInspectionResult(
                format = format,
                sizeBytes = totalSize,
                isDecodable = false,
                isTruncatedOrCorrupt = false,
                failureReason = "GIF images are not supported for profile upload or export."
            )
            ImageFormat.BMP -> ImageInspectionResult(
                format = format,
                sizeBytes = totalSize,
                isDecodable = false,
                isTruncatedOrCorrupt = false,
                failureReason = "BMP images are not supported for profile upload or export."
            )
            ImageFormat.PDF -> ImageInspectionResult(
                format = format,
                sizeBytes = totalSize,
                isDecodable = false,
                isTruncatedOrCorrupt = false,
                failureReason = "Selected file is a PDF document, not an image."
            )
            ImageFormat.UNKNOWN -> ImageInspectionResult(
                format = ImageFormat.UNKNOWN,
                sizeBytes = totalSize,
                isDecodable = false,
                isTruncatedOrCorrupt = true,
                failureReason = "Unrecognized or corrupt file format (expected JPEG, PNG, or WebP)."
            )
        }
    }

    fun detectFormat(header: ByteArray): ImageFormat {
        if (header.size >= 3 &&
            header[0] == 0xFF.toByte() &&
            header[1] == 0xD8.toByte() &&
            header[2] == 0xFF.toByte()
        ) return ImageFormat.JPEG

        if (header.size >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
        ) return ImageFormat.PNG

        if (header.size >= 12 &&
            header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() && header[9] == 'E'.code.toByte() &&
            header[10] == 'B'.code.toByte() && header[11] == 'P'.code.toByte()
        ) return ImageFormat.WEBP

        if (header.size >= 6 &&
            header[0] == 'G'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == '8'.code.toByte() &&
            (header[4] == '7'.code.toByte() || header[4] == '9'.code.toByte()) &&
            header[5] == 'a'.code.toByte()
        ) return ImageFormat.GIF

        if (header.size >= 2 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte()) {
            return ImageFormat.BMP
        }

        if (header.size >= 5 &&
            header[0] == '%'.code.toByte() && header[1] == 'P'.code.toByte() &&
            header[2] == 'D'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[4] == '-'.code.toByte()
        ) return ImageFormat.PDF

        return ImageFormat.UNKNOWN
    }

    private fun containsJpegEoi(tail: ByteArray): Boolean {
        for (i in tail.size - 2 downTo 0) {
            if (tail[i] == 0xFF.toByte() && tail[i + 1] == 0xD9.toByte()) return true
        }
        return false
    }

    private fun containsPngIend(tail: ByteArray): Boolean {
        val sig = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
        if (tail.size < sig.size) return false
        outer@ for (i in 0..tail.size - sig.size) {
            for (j in sig.indices) {
                if (tail[i + j] != sig[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun parsePngDimensions(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 24) return null
        if (data[12] != 'I'.code.toByte() || data[13] != 'H'.code.toByte() ||
            data[14] != 'D'.code.toByte() || data[15] != 'R'.code.toByte()
        ) return null
        val w = readIntBE(data, 16)
        val h = readIntBE(data, 20)
        return if (w > 0 && h > 0) w to h else null
    }

    private fun parseJpegDimensions(data: ByteArray): Pair<Int, Int>? {
        var i = 2
        while (i + 3 < data.size) {
            if ((data[i].toInt() and 0xFF) != 0xFF) {
                i++
                continue
            }
            while (i < data.size && (data[i].toInt() and 0xFF) == 0xFF) i++
            if (i >= data.size) break
            val marker = data[i].toInt() and 0xFF
            i++
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xD9 || marker == 0xDA) break
            if (i + 1 >= data.size) break
            val segmentLen = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            if (segmentLen < 2 || i + segmentLen > data.size) break
            val isSof = marker in listOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)
            if (isSof && segmentLen >= 7) {
                val h = ((data[i + 3].toInt() and 0xFF) shl 8) or (data[i + 4].toInt() and 0xFF)
                val w = ((data[i + 5].toInt() and 0xFF) shl 8) or (data[i + 6].toInt() and 0xFF)
                return if (w > 0 && h > 0) w to h else null
            }
            i += segmentLen
        }
        return null
    }

    private fun parseWebpDimensions(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 30) return null
        val chunk = String(data, 12, 4, Charsets.US_ASCII)
        return when (chunk) {
            "VP8X" -> {
                val w = 1 + ((data[24].toInt() and 0xFF) or
                    ((data[25].toInt() and 0xFF) shl 8) or
                    ((data[26].toInt() and 0xFF) shl 16))
                val h = 1 + ((data[27].toInt() and 0xFF) or
                    ((data[28].toInt() and 0xFF) shl 8) or
                    ((data[29].toInt() and 0xFF) shl 16))
                if (w > 0 && h > 0) w to h else null
            }
            "VP8 " -> {
                if (data[23] != 0x9D.toByte() || data[24] != 0x01.toByte() || data[25] != 0x2A.toByte()) return null
                val w = ((data[26].toInt() and 0xFF) or ((data[27].toInt() and 0xFF) shl 8)) and 0x3FFF
                val h = ((data[28].toInt() and 0xFF) or ((data[29].toInt() and 0xFF) shl 8)) and 0x3FFF
                if (w > 0 && h > 0) w to h else null
            }
            "VP8L" -> {
                if (data[20] != 0x2F.toByte()) return null
                val b0 = data[21].toInt() and 0xFF
                val b1 = data[22].toInt() and 0xFF
                val b2 = data[23].toInt() and 0xFF
                val b3 = data[24].toInt() and 0xFF
                val w = 1 + (b0 or ((b1 and 0x3F) shl 8))
                val h = 1 + (((b1 and 0xC0) shr 6) or (b2 shl 2) or ((b3 and 0x0F) shl 10))
                if (w > 0 && h > 0) w to h else null
            }
            else -> null
        }
    }

    private fun readIntBE(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
}

enum class PortalImagePreset(val displayName: String, val portalNote: String) {
    TELETALK_RECRUITMENT(
        displayName = "Teletalk Recruitment (*.teletalk.com.bd)",
        portalNote = "Strict JPEG only · Photo 300×300 px ≤100 KB · Signature 300×80 px ≤60 KB"
    ),
    ALLJOBS_PROFILE(
        displayName = "Alljobs Profile (alljobs.teletalk.com.bd)",
        portalNote = "JPEG/PNG · Photo 300×300 px ≤100 KB · Signature 300×80 px ≤50 KB"
    ),
    UNVERIFIED_OTHER(
        displayName = "Other / Unknown portal",
        portalNote = "No verified photo/signature requirements on file"
    )
}

data class PortalImageSpec(
    val preset: PortalImagePreset,
    val isPhoto: Boolean,
    val requiredWidth: Int,
    val requiredHeight: Int,
    val maxBytes: Long,
    val minBytes: Long? = null,
    val allowedFormats: Set<ImageFormat>,
    val sourceReference: String,
    val guidanceNote: String
)

enum class PortalImageValidationStatus {
    VALID,
    INVALID,
    REQUIREMENTS_UNAVAILABLE
}

data class PortalImageValidationResult(
    val status: PortalImageValidationStatus,
    val spec: PortalImageSpec?,
    val inspection: ImageInspectionResult,
    val failures: List<String> = emptyList(),
    val summaryMessage: String
) {
    val isValid: Boolean get() = status == PortalImageValidationStatus.VALID
    val canOfferJpegResize: Boolean
        get() = status == PortalImageValidationStatus.INVALID &&
            spec != null &&
            inspection.isSupportedImage &&
            inspection.isDecodable &&
            !inspection.isTruncatedOrCorrupt
}

object PortalImageSpecs {
    fun specFor(preset: PortalImagePreset, isPhoto: Boolean): PortalImageSpec? = when (preset) {
        PortalImagePreset.TELETALK_RECRUITMENT -> if (isPhoto) {
            PortalImageSpec(
                preset = preset,
                isPhoto = true,
                requiredWidth = 300,
                requiredHeight = 300,
                maxBytes = 100L * 1024L,
                minBytes = null,
                allowedFormats = setOf(ImageFormat.JPEG),
                sourceReference = "Official Teletalk recruitment portals (*.teletalk.com.bd)",
                guidanceNote = "Color photo required (grayscale/monochrome photos are rejected by Teletalk portals)."
            )
        } else {
            PortalImageSpec(
                preset = preset,
                isPhoto = false,
                requiredWidth = 300,
                requiredHeight = 80,
                maxBytes = 60L * 1024L,
                minBytes = null,
                allowedFormats = setOf(ImageFormat.JPEG),
                sourceReference = "Official Teletalk recruitment portals (*.teletalk.com.bd)",
                guidanceNote = "Dark ink signature on a plain white background."
            )
        }
        PortalImagePreset.ALLJOBS_PROFILE -> if (isPhoto) {
            PortalImageSpec(
                preset = preset,
                isPhoto = true,
                requiredWidth = 300,
                requiredHeight = 300,
                maxBytes = 100L * 1024L,
                minBytes = null,
                allowedFormats = setOf(ImageFormat.JPEG, ImageFormat.PNG),
                sourceReference = "Live inspection of alljobs.teletalk.com.bd/profile",
                guidanceNote = "Recent color photo; use JPEG to stay compatible with all Teletalk application forms."
            )
        } else {
            PortalImageSpec(
                preset = preset,
                isPhoto = false,
                requiredWidth = 300,
                requiredHeight = 80,
                maxBytes = 50L * 1024L,
                minBytes = null,
                allowedFormats = setOf(ImageFormat.JPEG, ImageFormat.PNG),
                sourceReference = "Live inspection of alljobs.teletalk.com.bd/profile",
                guidanceNote = "50 KB also satisfies Teletalk recruitment portals (60 KB max)."
            )
        }
        PortalImagePreset.UNVERIFIED_OTHER -> null
    }

    /** Resolves a verified preset from a job's portal URL, or UNVERIFIED_OTHER when unknown. */
    fun presetForPortalUrl(applicationUrl: String?): PortalImagePreset {
        val host = TeletalkUrlHelper.extractSubdomainHost(applicationUrl)
            ?: return PortalImagePreset.UNVERIFIED_OTHER
        return when {
            host == "alljobs.teletalk.com.bd" -> PortalImagePreset.ALLJOBS_PROFILE
            host.endsWith(".teletalk.com.bd") -> PortalImagePreset.TELETALK_RECRUITMENT
            else -> PortalImagePreset.UNVERIFIED_OTHER
        }
    }
}

object PortalImageValidator {
    fun validate(
        inspection: ImageInspectionResult,
        spec: PortalImageSpec?
    ): PortalImageValidationResult {
        if (!inspection.isDecodable || inspection.isTruncatedOrCorrupt || !inspection.isSupportedImage) {
            val msg = inspection.failureReason ?: "Image file is invalid or unsupported (${inspection.format.displayName})."
            return PortalImageValidationResult(
                status = PortalImageValidationStatus.INVALID,
                spec = spec,
                inspection = inspection,
                failures = listOf(msg),
                summaryMessage = msg
            )
        }

        if (spec == null) {
            return PortalImageValidationResult(
                status = PortalImageValidationStatus.REQUIREMENTS_UNAVAILABLE,
                spec = null,
                inspection = inspection,
                failures = emptyList(),
                summaryMessage = "Requirements unavailable for this portal. Full compliance cannot be verified."
            )
        }

        val failures = mutableListOf<String>()

        if (inspection.format !in spec.allowedFormats) {
            val allowedLabel = spec.allowedFormats.joinToString("/") { it.displayName }
            failures.add("Format: measured ${inspection.format.displayName}, required $allowedLabel.")
        }

        if (inspection.sizeBytes > spec.maxBytes) {
            failures.add(
                "File size: measured ${ImageInspectionResult.formatKb(inspection.sizeBytes)}, " +
                    "maximum ${ImageInspectionResult.formatKb(spec.maxBytes)}."
            )
        }

        spec.minBytes?.let { min ->
            if (inspection.sizeBytes < min) {
                failures.add(
                    "File size: measured ${ImageInspectionResult.formatKb(inspection.sizeBytes)}, " +
                        "minimum ${ImageInspectionResult.formatKb(min)}."
                )
            }
        }

        val w = inspection.width
        val h = inspection.height
        if (w == null || h == null) {
            failures.add("Dimensions: could not be read, required ${spec.requiredWidth}×${spec.requiredHeight} px.")
        } else {
            if (w != spec.requiredWidth || h != spec.requiredHeight) {
                failures.add(
                    "Dimensions: measured ${w}×${h} px, required ${spec.requiredWidth}×${spec.requiredHeight} px."
                )
            }
            val expectedRatio = spec.requiredWidth.toDouble() / spec.requiredHeight.toDouble()
            val actualRatio = w.toDouble() / h.toDouble()
            if (kotlin.math.abs(actualRatio - expectedRatio) > 0.02) {
                failures.add(
                    String.format(
                        Locale.US,
                        "Aspect ratio: measured %.2f:1, required %.2f:1.",
                        actualRatio,
                        expectedRatio
                    )
                )
            }
        }

        return if (failures.isEmpty()) {
            PortalImageValidationResult(
                status = PortalImageValidationStatus.VALID,
                spec = spec,
                inspection = inspection,
                failures = emptyList(),
                summaryMessage = "Meets ${spec.preset.displayName} requirements (${inspection.measuredSummary()})."
            )
        } else {
            PortalImageValidationResult(
                status = PortalImageValidationStatus.INVALID,
                spec = spec,
                inspection = inspection,
                failures = failures,
                summaryMessage = "${failures.size} requirement(s) failed for ${spec.preset.displayName}."
            )
        }
    }
}
