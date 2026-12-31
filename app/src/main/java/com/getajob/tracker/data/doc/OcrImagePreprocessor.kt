package com.getajob.tracker.data.doc

import android.graphics.Bitmap

/**
 * Lightweight image preprocessing for scanned Bengali government circulars and phone photos.
 *
 * Pure-JVM pixel pipeline core (`enhancePixels`) allows deterministic unit testing without
 * Android Robolectric or native OpenCV bloat (~0 KB APK size overhead!).
 *
 * Pipeline:
 * 1. Luminance grayscale conversion (`0.299R + 0.587G + 0.114B`)
 * 2. Robust 1st/99th percentile contrast stretch (rescues faded gray photocopies)
 * 3. Conditional local illumination flattening (ONLY when quadrant brightness variance shows
 *    uneven lighting/shadowing — leaves clean scans completely untouched!)
 * 4. Conditional Otsu binarization ONLY when dynamic range/background grayness suggests a
 *    noisy/low-contrast scan (avoids eroding thin Bengali matras on already crisp scans!)
 */
object OcrImagePreprocessor {

    data class PreprocessingStats(
        val appliedContrastStretch: Boolean,
        val appliedIlluminationFlatten: Boolean,
        val appliedOtsuThreshold: Boolean,
        val otsuThreshold: Int,
        val contrastSpan: Int,
        val illuminationSpread: Int
    )

    /**
     * Pure-JVM enhancer mutating an ARGB pixel buffer in place.
     * Safe for unit testing and zero-allocation overhead per extra image copy.
     */
    fun enhancePixels(pixels: IntArray, width: Int = 0, height: Int = 0): PreprocessingStats {
        if (pixels.isEmpty()) {
            return PreprocessingStats(false, false, false, 128, 0, 0)
        }

        val hist = IntArray(256)
        val lum = IntArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val y = ((r * 77 + g * 150 + b * 29) ushr 8).coerceIn(0, 255)
            lum[i] = y
            hist[y]++
        }

        // Compute 1st and 99th percentile luminance values.
        val lowTarget = (pixels.size * 0.01).toInt()
        val highTarget = (pixels.size * 0.99).toInt()
        var acc = 0
        var pLow = 0
        var pHigh = 255
        var foundLow = false
        for (v in 0..255) {
            acc += hist[v]
            if (!foundLow && acc >= lowTarget) {
                pLow = v
                foundLow = true
            }
            if (acc >= highTarget) {
                pHigh = v
                break
            }
        }
        val span = (pHigh - pLow).coerceAtLeast(1)
        val needStretch = pLow > 18 || pHigh < 238

        val activeHist = if (needStretch) IntArray(256) else hist
        if (needStretch) {
            for (i in lum.indices) {
                val s = (((lum[i] - pLow) * 255) / span).coerceIn(0, 255)
                lum[i] = s
                activeHist[s]++
            }
        }

        // Detect uneven lighting/shadows using a tiny coarse background grid (zero full-res copies).
        val spread = if (width >= 64 && height >= 64 && width.toLong() * height.toLong() == pixels.size.toLong()) {
            estimateIlluminationSpread(lum, width, height)
        } else 0
        val applyFlatten = spread >= SHADOW_SPREAD_THRESHOLD && width >= 64 && height >= 64
        val finalHist = if (applyFlatten) {
            flattenIlluminationInPlace(lum, width, height)
        } else {
            activeHist
        }

        // Measure proportion of mid-gray pixels to detect noisy/shadowed photocopies.
        var midGrayCount = 0
        for (v in 75..195) midGrayCount += finalHist[v]
        val midGrayRatio = midGrayCount.toFloat() / pixels.size.toFloat()
        val applyOtsu = span < 185 || midGrayRatio > 0.28f
        val threshold = if (applyOtsu) computeOtsuThreshold(finalHist, pixels.size) else -1

        for (i in pixels.indices) {
            val out = if (applyOtsu) {
                if (lum[i] <= threshold) 0 else 255
            } else {
                lum[i]
            }
            pixels[i] = (0xFF shl 24) or (out shl 16) or (out shl 8) or out
        }

        return PreprocessingStats(
            appliedContrastStretch = needStretch,
            appliedIlluminationFlatten = applyFlatten,
            appliedOtsuThreshold = applyOtsu,
            otsuThreshold = threshold,
            contrastSpan = span,
            illuminationSpread = spread
        )
    }

    /** Estimates 90th-percentile background brightness spread across 4 quadrants (cheap subsampled pass). */
    private fun estimateIlluminationSpread(lum: IntArray, width: Int, height: Int): Int {
        val midX = width / 2
        val midY = height / 2
        val stepX = (width / 64).coerceAtLeast(1)
        val stepY = (height / 64).coerceAtLeast(1)
        val qBg = IntArray(4)
        for (q in 0..3) {
            val x0 = if (q % 2 == 0) 0 else midX
            val x1 = if (q % 2 == 0) midX else width
            val y0 = if (q < 2) 0 else midY
            val y1 = if (q < 2) midY else height
            val qHist = IntArray(256)
            var count = 0
            var y = y0
            while (y < y1) {
                val row = y * width
                var x = x0
                while (x < x1) {
                    qHist[lum[row + x]]++
                    count++
                    x += stepX
                }
                y += stepY
            }
            val target = (count * 0.90).toInt()
            var acc = 0
            var p90 = 255
            for (v in 0..255) {
                acc += qHist[v]
                if (acc >= target) {
                    p90 = v
                    break
                }
            }
            qBg[q] = p90
        }
        return (qBg.maxOrNull() ?: 255) - (qBg.minOrNull() ?: 255)
    }

    /**
     * Divides out a smooth 8x8 bilinear background illumination estimate (~256 B table) so shadowed
     * phone-photo corners stay bright without eroding thin Bengali matras or adding memory bloat.
     */
    private fun flattenIlluminationInPlace(lum: IntArray, width: Int, height: Int): IntArray {
        val grid = 8
        val bg = IntArray(grid * grid)
        val cellW = (width + grid - 1) / grid
        val cellH = (height + grid - 1) / grid
        val cellHist = IntArray(256)

        for (gy in 0 until grid) {
            val y0 = gy * cellH
            val y1 = ((gy + 1) * cellH).coerceAtMost(height)
            for (gx in 0 until grid) {
                val x0 = gx * cellW
                val x1 = ((gx + 1) * cellW).coerceAtMost(width)
                cellHist.fill(0)
                var count = 0
                val sy = ((y1 - y0) / 24).coerceAtLeast(1)
                val sx = ((x1 - x0) / 24).coerceAtLeast(1)
                var y = y0
                while (y < y1) {
                    val row = y * width
                    var x = x0
                    while (x < x1) {
                        cellHist[lum[row + x]]++
                        count++
                        x += sx
                    }
                    y += sy
                }
                val target = (count * 0.92).toInt()
                var acc = 0
                var p92 = 255
                for (v in 0..255) {
                    acc += cellHist[v]
                    if (acc >= target) {
                        p92 = v
                        break
                    }
                }
                bg[gy * grid + gx] = p92.coerceAtLeast(90)
            }
        }

        val outHist = IntArray(256)
        for (y in 0 until height) {
            val fy = ((y + 0.5f) * grid / height) - 0.5f
            val y0 = fy.toInt().coerceIn(0, grid - 1)
            val y1 = (y0 + 1).coerceIn(0, grid - 1)
            val ty = (fy - y0).coerceIn(0f, 1f)
            val row = y * width
            for (x in 0 until width) {
                val fx = ((x + 0.5f) * grid / width) - 0.5f
                val x0 = fx.toInt().coerceIn(0, grid - 1)
                val x1 = (x0 + 1).coerceIn(0, grid - 1)
                val tx = (fx - x0).coerceIn(0f, 1f)
                val top = bg[y0 * grid + x0] * (1f - tx) + bg[y0 * grid + x1] * tx
                val bot = bg[y1 * grid + x0] * (1f - tx) + bg[y1 * grid + x1] * tx
                val est = (top * (1f - ty) + bot * ty).coerceAtLeast(90f)
                val normalized = ((lum[row + x] * 245f) / est).toInt().coerceIn(0, 255)
                lum[row + x] = normalized
                outHist[normalized]++
            }
        }
        return outHist
    }

    private const val SHADOW_SPREAD_THRESHOLD = 42

    /** Computes standard Otsu global threshold maximizing inter-class variance. */
    fun computeOtsuThreshold(histogram: IntArray, totalPixels: Int): Int {
        if (totalPixels <= 0) return 128
        var sum = 0.0
        for (t in 0..255) sum += t.toDouble() * histogram[t]

        var sumB = 0.0
        var wB = 0
        var maxVar = -1.0
        var threshold = 128

        for (t in 0..255) {
            wB += histogram[t]
            if (wB == 0) continue
            val wF = totalPixels - wB
            if (wF == 0) break

            sumB += t.toDouble() * histogram[t]
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val diff = mB - mF
            val between = wB.toDouble() * wF.toDouble() * diff * diff
            if (between > maxVar) {
                maxVar = between
                threshold = t
            }
        }
        return threshold.coerceIn(60, 210)
    }

    data class PreprocessedBitmap(
        val bitmap: Bitmap,
        val stats: PreprocessingStats
    )

    /**
     * Produces a preprocessed copy or in-place enhanced ARGB bitmap for Tesseract OCR,
     * returning both the bitmap and applied enhancement stats.
     */
    fun preprocessForOcrWithStats(source: Bitmap): PreprocessedBitmap {
        val target = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }
        val w = target.width
        val h = target.height
        val total = w.toLong() * h.toLong()
        // Safety cap (~12 MP) prevents OOM on unusually huge images.
        if (total <= 0L || total > 12_000_000L) {
            return PreprocessedBitmap(target, PreprocessingStats(false, false, false, -1, 0, 0))
        }
        val pixels = IntArray(total.toInt())
        target.getPixels(pixels, 0, w, 0, 0, w, h)
        val stats = enhancePixels(pixels, w, h)
        target.setPixels(pixels, 0, w, 0, 0, w, h)
        return PreprocessedBitmap(target, stats)
    }

    /**
     * Produces a preprocessed copy or in-place enhanced ARGB bitmap for Tesseract OCR.
     * Caller owns recycling of the returned bitmap (may return a new Bitmap if input wasn't mutable).
     */
    fun preprocessForOcr(source: Bitmap): Bitmap = preprocessForOcrWithStats(source).bitmap
}
