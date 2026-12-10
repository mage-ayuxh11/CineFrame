package com.cineframe.camera.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import com.cineframe.camera.processing.CineFrameISP
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class StackResult(
    val photo: SavedPhoto,
    val usedFrames: Int,
    val totalFrames: Int
)

object BurstStacker {

    private val EXIF_TAGS_TO_COPY = arrayOf(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_APERTURE_VALUE,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_METERING_MODE,
        ExifInterface.TAG_EXPOSURE_BIAS_VALUE
    )

    fun stackAndSave(
        context: Context,
        frames: List<ByteArray>,
        zoomRatio: Float,
        isUltraWide: Boolean
    ): StackResult {
        val startMs = SystemClock.uptimeMillis()
        if (frames.isEmpty()) throw IllegalArgumentException("No frames to stack")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frames[0], 0, frames[0].size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            return StackResult(MediaStoreSaver.saveJpeg(context, frames[0]), 1, frames.size)
        }

        val decoders = frames.mapNotNull { createRegionDecoder(it) }
        if (decoders.isEmpty()) {
            return StackResult(MediaStoreSaver.saveJpeg(context, frames[0]), 1, frames.size)
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        try {
            // Step 1: Pick sharpest frame using native 1:1 center patch gradient
            val patchW = min(400, width)
            val patchH = min(400, height)
            val patchLeft = (width - patchW) / 2
            val patchTop = (height - patchH) / 2
            val centerRect = Rect(patchLeft, patchTop, patchLeft + patchW, patchTop + patchH)

            val centerPatches = ArrayList<LumaGrid?>(decoders.size)
            val sharpnessScores = DoubleArray(decoders.size)
            var refIdx = 0
            var bestSharpness = -1.0

            for (i in decoders.indices) {
                val grid = decodeRegionLuma(decoders[i], centerRect, decodeOpts)
                centerPatches.add(grid)
                val s = if (grid != null) computeSharpness(grid) else 0.0
                sharpnessScores[i] = s
                if (s > bestSharpness) {
                    bestSharpness = s
                    refIdx = i
                }
            }

            // Step 2: Coarse (1/8) -> Fine (1:1 exact 1px) alignment
            data class AlignedFrame(val index: Int, val dx: Int, val dy: Int)
            val validFrames = mutableListOf<AlignedFrame>()
            val refPatch = centerPatches[refIdx]

            if (decoders.size > 1 && refPatch != null) {
                val coarseScale = 8
                val refCoarse = decodeDownsampledLuma(frames[refIdx], coarseScale)

                for (k in decoders.indices) {
                    if (k == refIdx) continue
                    if (bestSharpness > 0.0 && sharpnessScores[k] < bestSharpness * 0.78) continue

                    var coarseDx = 0
                    var coarseDy = 0
                    if (refCoarse != null) {
                        val cmpCoarse = decodeDownsampledLuma(frames[k], coarseScale)
                        if (cmpCoarse != null && cmpCoarse.width == refCoarse.width && cmpCoarse.height == refCoarse.height) {
                            val (sx, sy) = estimateCoarseShift(refCoarse, cmpCoarse, maxShift = 7)
                            coarseDx = sx * coarseScale
                            coarseDy = sy * coarseScale
                        }
                    }

                    val fineMargin = 10
                    val cLeft = (patchLeft + coarseDx - fineMargin).coerceIn(0, width - 1)
                    val cTop = (patchTop + coarseDy - fineMargin).coerceIn(0, height - 1)
                    val cRight = (patchLeft + patchW + coarseDx + fineMargin).coerceIn(cLeft + 1, width)
                    val cBottom = (patchTop + patchH + coarseDy + fineMargin).coerceIn(cTop + 1, height)
                    val cmpFine = decodeRegionLuma(decoders[k], Rect(cLeft, cTop, cRight, cBottom), decodeOpts)
                        ?: continue

                    val (exactDx, exactDy, meanSad) = refineExactPixelShift(
                        ref = refPatch,
                        refGlobalX = patchLeft,
                        refGlobalY = patchTop,
                        cmp = cmpFine,
                        cmpGlobalX = cLeft,
                        cmpGlobalY = cTop,
                        initDx = coarseDx,
                        initDy = coarseDy,
                        radius = fineMargin
                    )

                    if (meanSad <= 24.0) {
                        validFrames.add(AlignedFrame(k, exactDx, exactDy))
                    }
                }
            }

            // Step 3: Reusable strip buffers (zero GC churn) + 4-core integer CAS ISP
            val outBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val stripHeight = 384
            val ispPad = 2
            val localRadius = 2
            val maxStripPixels = width * (stripHeight + ispPad * 2)

            val refPixels = IntArray(maxStripPixels)
            val sumR = if (validFrames.isNotEmpty()) IntArray(maxStripPixels) else IntArray(0)
            val sumG = if (validFrames.isNotEmpty()) IntArray(maxStripPixels) else IntArray(0)
            val sumB = if (validFrames.isNotEmpty()) IntArray(maxStripPixels) else IntArray(0)
            val sumW = if (validFrames.isNotEmpty()) IntArray(maxStripPixels) else IntArray(0)
            val merged = if (validFrames.isNotEmpty()) IntArray(maxStripPixels) else IntArray(0)

            try {
                var y0 = 0
                while (y0 < height) {
                    val validH = min(stripHeight, height - y0)
                    val py0 = max(0, y0 - ispPad)
                    val py1 = min(height, y0 + validH + ispPad)
                    val ph = py1 - py0
                    val padTop = y0 - py0
                    val count = width * ph

                    val refStrip = decoders[refIdx].decodeRegion(Rect(0, py0, width, py1), decodeOpts)
                        ?: break
                    refStrip.getPixels(refPixels, 0, width, 0, 0, width, ph)
                    refStrip.recycle()

                    val ispInput: IntArray
                    if (validFrames.isEmpty()) {
                        ispInput = refPixels
                    } else {
                        for (i in 0 until count) {
                            val px = refPixels[i]
                            sumR[i] = ((px shr 16) and 0xFF) shl 8
                            sumG[i] = ((px shr 8) and 0xFF) shl 8
                            sumB[i] = (px and 0xFF) shl 8
                            sumW[i] = 256
                        }

                        for (af in validFrames) {
                            val cLeft = max(0, af.dx - localRadius)
                            val cTop = max(0, py0 + af.dy - localRadius)
                            val cRight = min(width, width + af.dx + localRadius)
                            val cBottom = min(height, py1 + af.dy + localRadius)
                            if (cRight <= cLeft || cBottom <= cTop) continue

                            val cmpW = cRight - cLeft
                            val cmpH = cBottom - cTop
                            val cmpStrip = decoders[af.index].decodeRegion(
                                Rect(cLeft, cTop, cRight, cBottom),
                                decodeOpts
                            ) ?: continue
                            val cmpPixels = IntArray(cmpW * cmpH)
                            cmpStrip.getPixels(cmpPixels, 0, cmpW, 0, 0, cmpW, cmpH)
                            cmpStrip.recycle()

                            val (stripDx, stripDy) = refineStripFast(
                                refPixels = refPixels,
                                refW = width,
                                refH = ph,
                                refGlobalY = py0,
                                cmpPixels = cmpPixels,
                                cmpW = cmpW,
                                cmpH = cmpH,
                                cmpGlobalX = cLeft,
                                cmpGlobalY = cTop,
                                baseDx = af.dx,
                                baseDy = af.dy
                            )

                            val yStart = max(0, cTop - py0 - stripDy)
                            val yEnd = min(ph, cBottom - py0 - stripDy)
                            val xStart = max(0, cLeft - stripDx)
                            val xEnd = min(width, cRight - stripDx)
                            if (yEnd <= yStart || xEnd <= xStart) continue

                            val cmpXOffset = stripDx - cLeft
                            val cmpYOffset = py0 + stripDy - cTop

                            for (ry in yStart until yEnd) {
                                val refRow = ry * width
                                val cmpRow = (ry + cmpYOffset) * cmpW + cmpXOffset
                                for (rx in xStart until xEnd) {
                                    val rIdx = refRow + rx
                                    val refPx = refPixels[rIdx]
                                    val cmpPx = cmpPixels[cmpRow + rx]

                                    val r0 = (refPx shr 16) and 0xFF
                                    val g0 = (refPx shr 8) and 0xFF
                                    val b0 = refPx and 0xFF

                                    val r1 = (cmpPx shr 16) and 0xFF
                                    val g1 = (cmpPx shr 8) and 0xFF
                                    val b1 = cmpPx and 0xFF

                                    val maxDiff = max(abs(r1 - r0), max(abs(g1 - g0), abs(b1 - b0)))
                                    if (maxDiff < 26) {
                                        val w = if (maxDiff <= 9) 256 else ((26 - maxDiff) * 256) / 17
                                        sumR[rIdx] += r1 * w
                                        sumG[rIdx] += g1 * w
                                        sumB[rIdx] += b1 * w
                                        sumW[rIdx] += w
                                    }
                                }
                            }
                        }

                        for (i in 0 until count) {
                            val w = sumW[i]
                            val half = w shr 1
                            val r = (sumR[i] + half) / w
                            val g = (sumG[i] + half) / w
                            val b = (sumB[i] + half) / w
                            merged[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                        ispInput = merged
                    }

                    val enhancedStrip = CineFrameISP.enhanceStrip(
                        src = ispInput,
                        width = width,
                        paddedHeight = ph,
                        padTop = padTop,
                        validHeight = validH,
                        zoomRatio = zoomRatio,
                        isUltraWide = isUltraWide,
                        usedFrames = 1 + validFrames.size
                    )
                    outBitmap.setPixels(enhancedStrip, 0, width, 0, y0, width, validH)

                    y0 += stripHeight
                }

                val usedCount = 1 + validFrames.size
                val tempFile = File(context.cacheDir, "cf_isp_stack_${System.nanoTime()}.jpg")
                try {
                    FileOutputStream(tempFile).use { fos ->
                        outBitmap.compress(Bitmap.CompressFormat.JPEG, 97, fos)
                        fos.flush()
                    }
                    outBitmap.recycle()

                    try {
                        val srcExif = ExifInterface(ByteArrayInputStream(frames[refIdx]))
                        val dstExif = ExifInterface(tempFile)
                        for (tag in EXIF_TAGS_TO_COPY) {
                            srcExif.getAttribute(tag)?.let { dstExif.setAttribute(tag, it) }
                        }
                        dstExif.setAttribute(ExifInterface.TAG_SOFTWARE, "CineFrame ISP (${usedCount}F)")
                        dstExif.saveAttributes()
                    } catch (_: Exception) {
                    }

                    val finalBytes = tempFile.readBytes()
                    val elapsedMs = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(1L)
                    val saved = MediaStoreSaver.saveJpeg(context, finalBytes).copy(processingMs = elapsedMs)
                    return StackResult(saved, usedCount, frames.size)
                } finally {
                    tempFile.delete()
                }
            } finally {
                if (!outBitmap.isRecycled) outBitmap.recycle()
            }
        } finally {
            decoders.forEach { it.recycle() }
        }
    }

    private data class LumaGrid(val width: Int, val height: Int, val y: ByteArray)
    private data class FineShiftResult(val dx: Int, val dy: Int, val meanSad: Double)

    private fun decodeRegionLuma(
        decoder: BitmapRegionDecoder,
        rect: Rect,
        opts: BitmapFactory.Options
    ): LumaGrid? {
        val bmp = try {
            decoder.decodeRegion(rect, opts)
        } catch (_: Exception) {
            null
        } ?: return null

        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()

        val luma = ByteArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            luma[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
        return LumaGrid(w, h, luma)
    }

    private fun decodeDownsampledLuma(bytes: ByteArray, sampleSize: Int): LumaGrid? {
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()

        val luma = ByteArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            luma[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
        }
        return LumaGrid(w, h, luma)
    }

    private fun computeSharpness(grid: LumaGrid): Double {
        val w = grid.width
        val h = grid.height
        if (w < 4 || h < 4) return 0.0
        var sum = 0L
        var samples = 0
        var y = 2
        while (y < h - 2) {
            val row = y * w
            var x = 2
            while (x < w - 2) {
                val c = grid.y[row + x].toInt() and 0xFF
                val r = grid.y[row + x + 1].toInt() and 0xFF
                val d = grid.y[row + w + x].toInt() and 0xFF
                val gx = abs(r - c)
                val gy = abs(d - c)
                sum += (gx * gx + gy * gy).toLong()
                samples++
                x += 2
            }
            y += 2
        }
        return if (samples > 0) sum.toDouble() / samples else 0.0
    }

    private fun estimateCoarseShift(ref: LumaGrid, cmp: LumaGrid, maxShift: Int): Pair<Int, Int> {
        val w = ref.width
        val h = ref.height
        val marginX = max(maxShift + 2, w / 5)
        val marginY = max(maxShift + 2, h / 5)
        if (w <= marginX * 2 || h <= marginY * 2) return 0 to 0

        var bestDx = 0
        var bestDy = 0
        var bestScore = Long.MAX_VALUE

        var sy = -maxShift
        while (sy <= maxShift) {
            var sx = -maxShift
            while (sx <= maxShift) {
                val score = coarseSad(ref, cmp, marginX, marginY, sx, sy, stride = 2)
                if (score < bestScore) {
                    bestScore = score
                    bestDx = sx
                    bestDy = sy
                }
                sx += 2
            }
            sy += 2
        }

        val cx = bestDx
        val cy = bestDy
        for (dy in (cy - 1)..(cy + 1)) {
            for (dx in (cx - 1)..(cx + 1)) {
                if (abs(dx) > maxShift || abs(dy) > maxShift) continue
                val score = coarseSad(ref, cmp, marginX, marginY, dx, dy, stride = 2)
                if (score < bestScore) {
                    bestScore = score
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    private fun coarseSad(
        ref: LumaGrid,
        cmp: LumaGrid,
        marginX: Int,
        marginY: Int,
        dx: Int,
        dy: Int,
        stride: Int
    ): Long {
        val w = ref.width
        val h = ref.height
        var sum = 0L
        var y = marginY
        while (y < h - marginY) {
            val rowRef = y * w
            val rowCmp = (y + dy) * w + dx
            var x = marginX
            while (x < w - marginX) {
                sum += abs((ref.y[rowRef + x].toInt() and 0xFF) - (cmp.y[rowCmp + x].toInt() and 0xFF))
                x += stride
            }
            y += stride
        }
        return sum
    }

    private fun refineExactPixelShift(
        ref: LumaGrid,
        refGlobalX: Int,
        refGlobalY: Int,
        cmp: LumaGrid,
        cmpGlobalX: Int,
        cmpGlobalY: Int,
        initDx: Int,
        initDy: Int,
        radius: Int
    ): FineShiftResult {
        var bestDx = initDx
        var bestDy = initDy
        var bestMean = Double.MAX_VALUE

        var fy = -radius
        while (fy <= radius) {
            var fx = -radius
            while (fx <= radius) {
                val dx = initDx + fx
                val dy = initDy + fy
                val m = finePatchMeanSad(ref, refGlobalX, refGlobalY, cmp, cmpGlobalX, cmpGlobalY, dx, dy, stride = 6)
                if (m < bestMean) {
                    bestMean = m
                    bestDx = dx
                    bestDy = dy
                }
                fx += 2
            }
            fy += 2
        }

        val cx = bestDx
        val cy = bestDy
        for (dy in (cy - 2)..(cy + 2)) {
            for (dx in (cx - 2)..(cx + 2)) {
                val m = finePatchMeanSad(ref, refGlobalX, refGlobalY, cmp, cmpGlobalX, cmpGlobalY, dx, dy, stride = 3)
                if (m < bestMean) {
                    bestMean = m
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return FineShiftResult(bestDx, bestDy, bestMean)
    }

    private fun finePatchMeanSad(
        ref: LumaGrid,
        refGlobalX: Int,
        refGlobalY: Int,
        cmp: LumaGrid,
        cmpGlobalX: Int,
        cmpGlobalY: Int,
        dx: Int,
        dy: Int,
        stride: Int
    ): Double {
        val xOff = refGlobalX + dx - cmpGlobalX
        val yOff = refGlobalY + dy - cmpGlobalY
        val rxStart = max(0, -xOff)
        val rxEnd = min(ref.width, cmp.width - xOff)
        val ryStart = max(0, -yOff)
        val ryEnd = min(ref.height, cmp.height - yOff)
        if (rxEnd <= rxStart + 16 || ryEnd <= ryStart + 16) return Double.MAX_VALUE

        var sum = 0L
        var count = 0
        var ry = ryStart
        while (ry < ryEnd) {
            val refRow = ry * ref.width
            val cmpRow = (ry + yOff) * cmp.width + xOff
            var rx = rxStart
            while (rx < rxEnd) {
                sum += abs((ref.y[refRow + rx].toInt() and 0xFF) - (cmp.y[cmpRow + rx].toInt() and 0xFF))
                count++
                rx += stride
            }
            ry += stride
        }
        return if (count > 0) sum.toDouble() / count else Double.MAX_VALUE
    }

    // Fast 2-step diamond search (9 checks instead of 25) for per-strip twist correction
    private fun refineStripFast(
        refPixels: IntArray,
        refW: Int,
        refH: Int,
        refGlobalY: Int,
        cmpPixels: IntArray,
        cmpW: Int,
        cmpH: Int,
        cmpGlobalX: Int,
        cmpGlobalY: Int,
        baseDx: Int,
        baseDy: Int
    ): Pair<Int, Int> {
        var bestDx = baseDx
        var bestDy = baseDy
        var bestMean = stripSad(refPixels, refW, refH, refGlobalY, cmpPixels, cmpW, cmpH, cmpGlobalX, cmpGlobalY, baseDx, baseDy)

        val step2 = arrayOf(0 to -2, 0 to 2, -2 to 0, 2 to 0)
        for ((ox, oy) in step2) {
            val m = stripSad(refPixels, refW, refH, refGlobalY, cmpPixels, cmpW, cmpH, cmpGlobalX, cmpGlobalY, baseDx + ox, baseDy + oy)
            if (m < bestMean) {
                bestMean = m
                bestDx = baseDx + ox
                bestDy = baseDy + oy
            }
        }

        val cx = bestDx
        val cy = bestDy
        val step1 = arrayOf(0 to -1, 0 to 1, -1 to 0, 1 to 0)
        for ((ox, oy) in step1) {
            val dx = (cx + ox).coerceIn(baseDx - 2, baseDx + 2)
            val dy = (cy + oy).coerceIn(baseDy - 2, baseDy + 2)
            val m = stripSad(refPixels, refW, refH, refGlobalY, cmpPixels, cmpW, cmpH, cmpGlobalX, cmpGlobalY, dx, dy)
            if (m < bestMean) {
                bestMean = m
                bestDx = dx
                bestDy = dy
            }
        }
        return bestDx to bestDy
    }

    private fun stripSad(
        refPixels: IntArray,
        refW: Int,
        refH: Int,
        refGlobalY: Int,
        cmpPixels: IntArray,
        cmpW: Int,
        cmpH: Int,
        cmpGlobalX: Int,
        cmpGlobalY: Int,
        dx: Int,
        dy: Int
    ): Double {
        val marginX = refW / 8
        val xOff = dx - cmpGlobalX
        val yOff = refGlobalY + dy - cmpGlobalY
        val rxStart = max(marginX, -xOff)
        val rxEnd = min(refW - marginX, cmpW - xOff)
        val ryStart = max(4, -yOff)
        val ryEnd = min(refH - 4, cmpH - yOff)
        if (rxEnd <= rxStart + 32 || ryEnd <= ryStart + 8) return Double.MAX_VALUE

        var sum = 0L
        var count = 0
        var ry = ryStart
        while (ry < ryEnd) {
            val refRow = ry * refW
            val cmpRow = (ry + yOff) * cmpW + xOff
            var rx = rxStart
            while (rx < rxEnd) {
                val g0 = (refPixels[refRow + rx] shr 8) and 0xFF
                val g1 = (cmpPixels[cmpRow + rx] shr 8) and 0xFF
                sum += abs(g1 - g0)
                count++
                rx += 8
            }
            ry += 8
        }
        return if (count > 0) sum.toDouble() / count else Double.MAX_VALUE
    }

    private fun createRegionDecoder(bytes: ByteArray): BitmapRegionDecoder? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
            }
        } catch (_: Exception) {
            null
        }
    }
}
