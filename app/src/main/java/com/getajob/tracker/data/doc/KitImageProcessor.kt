package com.getajob.tracker.data.doc

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import com.getajob.tracker.domain.ImageFormat
import com.getajob.tracker.domain.ImageFormatDetector
import com.getajob.tracker.domain.ImageInspectionResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * Android bitmap verification and safe JPEG export/resize processor for My Profile assets.
 *
 * Guarantees:
 * - Always inspects actual file bytes (magic bytes + BitmapFactory), never filename extensions.
 * - Never blindly renames `.bin`, PNG, or WebP files to `.jpg`.
 * - Writes atomically via `.part` and re-verifies output bytes before replacing/returning.
 * - Leaves source files untouched.
 */
object KitImageProcessor {

    private val QUALITY_STEPS = listOf(95, 90, 85, 80, 72, 65, 58, 50, 42, 35)

    fun inspectFile(file: File): ImageInspectionResult {
        val base = ImageFormatDetector.inspectFile(file)
        if (!base.isSupportedImage || base.isTruncatedOrCorrupt) return base

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) {
            return base.copy(
                isDecodable = false,
                isTruncatedOrCorrupt = true,
                failureReason = "Image data could not be decoded by Android."
            )
        }
        return base.copy(
            width = w,
            height = h,
            isDecodable = true
        )
    }

    /**
     * Produces a verified genuine JPEG at [destFile] from [sourceFile].
     * When [targetWidth] and [targetHeight] are null and [maxBytes] is null (or already met),
     * a genuine decodable JPEG source is copied verbatim without re-compression.
     */
    fun exportVerifiedJpeg(
        sourceFile: File,
        destFile: File,
        targetWidth: Int? = null,
        targetHeight: Int? = null,
        maxBytes: Long? = null
    ): ImageInspectionResult {
        val inspection = inspectFile(sourceFile)
        if (!inspection.isSupportedImage || !inspection.isDecodable || inspection.isTruncatedOrCorrupt) {
            throw IOException(inspection.failureReason ?: "Source file is not a valid decodable image.")
        }

        val needsResize = targetWidth != null && targetHeight != null &&
            (inspection.width != targetWidth || inspection.height != targetHeight)
        val needsShrink = maxBytes != null && inspection.sizeBytes > maxBytes
        val canCopyVerbatim = inspection.isGenuineJpeg && !needsResize && !needsShrink

        val partFile = File(destFile.parentFile, "${destFile.name}.part")
        try {
            if (canCopyVerbatim) {
                sourceFile.copyTo(partFile, overwrite = true)
            } else {
                val decoded = BitmapFactory.decodeFile(sourceFile.absolutePath)
                    ?: throw IOException("Unable to decode image bitmap.")
                var working: Bitmap? = null
                try {
                    val prepared = if (targetWidth != null && targetHeight != null) {
                        renderExactDimensionsOnWhite(decoded, targetWidth, targetHeight)
                    } else {
                        flattenOnWhite(decoded)
                    }
                    working = prepared
                    val encodedBytes = compressToJpegBytes(prepared, maxBytes)
                    partFile.writeBytes(encodedBytes)
                } finally {
                    if (working != null && working !== decoded) working.recycle()
                    decoded.recycle()
                }
            }

            val verified = inspectFile(partFile)
            if (!verified.isGenuineJpeg) {
                throw IOException(verified.failureReason ?: "Converted file failed JPEG verification.")
            }
            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }
            return inspectFile(destFile)
        } catch (e: Exception) {
            partFile.delete()
            throw e
        }
    }

    private fun flattenOnWhite(source: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /**
     * Scales and center-crops onto an exact white canvas ([targetWidth] × [targetHeight])
     * without stretching aspect ratio.
     */
    private fun renderExactDimensionsOnWhite(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int
    ): Bitmap {
        val out = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)

        val scale = maxOf(
            targetWidth.toFloat() / source.width.toFloat(),
            targetHeight.toFloat() / source.height.toFloat()
        )
        val dx = (targetWidth - source.width * scale) / 2f
        val dy = (targetHeight - source.height * scale) / 2f
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(source, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun compressToJpegBytes(bitmap: Bitmap, maxBytes: Long?): ByteArray {
        if (maxBytes == null) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                throw IOException("JPEG encoding failed.")
            }
            return out.toByteArray()
        }
        var lastBytes = ByteArray(0)
        for (q in QUALITY_STEPS) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)) {
                throw IOException("JPEG encoding failed.")
            }
            val bytes = out.toByteArray()
            lastBytes = bytes
            if (bytes.size.toLong() <= maxBytes) {
                return bytes
            }
        }
        throw IOException(
            "Even at reduced quality, image is ${ImageInspectionResult.formatKb(lastBytes.size.toLong())}, " +
                "exceeding ${ImageInspectionResult.formatKb(maxBytes)}."
        )
    }
}
