package com.cineframe.camera.processing

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

object CineFrameISP {

    private val threadCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val pool = Executors.newFixedThreadPool(threadCount) { r ->
        Thread(r, "CineISPWorker").apply { isDaemon = true }
    }

    // Subtle crisp S-curve without crushing midtone texture
    private val TONE_LUT = IntArray(256) { i ->
        val yn = i / 255f
        val sCurve = yn + 0.045f * yn * (1f - yn) * (2f * yn - 1f)
        var v = (sCurve * 255f).coerceIn(0f, 255f)
        if (v < 22f) {
            val t = v / 22f
            v *= (0.90f + 0.10f * t)
        }
        v.toInt().coerceIn(0, 255)
    }

    /**
     * Texture-First 4-Core Integer ISP:
     * 1. RGB -> YCbCr
     * 2. Edge-gated CHROMA-ONLY denoise (wipes color blotches; 0% luma blur on multi-frame stacks)
     * 3. Dual-scale micro-texture & edge recovery (3x3 fine + 5x5 local clarity) with shadow noise protection
     */
    fun enhanceStrip(
        src: IntArray,
        width: Int,
        paddedHeight: Int,
        padTop: Int,
        validHeight: Int,
        zoomRatio: Float,
        isUltraWide: Boolean,
        usedFrames: Int
    ): IntArray {
        val total = width * paddedHeight
        val yArr = ByteArray(total)
        val cbArr = ByteArray(total)
        val crArr = ByteArray(total)

        // Pass 0: Parallel RGB -> YCbCr
        runRowsParallel(0, paddedHeight) { rowStart, rowEnd ->
            val startIdx = rowStart * width
            val endIdx = rowEnd * width
            for (i in startIdx until endIdx) {
                val px = src[i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val y = (77 * r + 150 * g + 29 * b) shr 8
                val cb = ((-43 * r - 85 * g + 128 * b) shr 8).coerceIn(-128, 127)
                val cr = ((128 * r - 107 * g - 21 * b) shr 8).coerceIn(-128, 127)
                yArr[i] = y.toByte()
                cbArr[i] = cb.toByte()
                crArr[i] = cr.toByte()
            }
        }

        val cleanCb = ByteArray(total)
        val cleanCr = ByteArray(total)
        // When 2+ frames stacked temporally, keep Y 100% untouched (zero spatial blur -> full micro-detail!)
        val workY = if (usedFrames >= 2) yArr else ByteArray(total)

        val chromaGate = if (zoomRatio >= 1.8f || isUltraWide) 32 else 26
        val maxX = width - 1
        val maxY = paddedHeight - 1

        // Pass 1: Parallel Chroma-Only Denoise (plus ultra-light single-frame noise guard only if usedFrames == 1)
        val p1Start = if (usedFrames >= 2) padTop else 0
        val p1End = if (usedFrames >= 2) (padTop + validHeight) else paddedHeight

        runRowsParallel(p1Start, p1End) { rowStart, rowEnd ->
            for (y in rowStart until rowEnd) {
                val row = y * width
                val ym1 = max(0, y - 1) * width
                val yp1 = min(maxY, y + 1) * width
                val ym2 = max(0, y - 2) * width
                val yp2 = min(maxY, y + 2) * width

                for (x in 0 until width) {
                    val idx = row + x
                    val yc = yArr[idx].toInt() and 0xFF
                    val cbc = cbArr[idx].toInt()
                    val crc = crArr[idx].toInt()

                    val xm1 = max(0, x - 1)
                    val xp1 = min(maxX, x + 1)
                    val xm2 = max(0, x - 2)
                    val xp2 = min(maxX, x + 2)

                    var cSumCb = cbc * chromaGate
                    var cSumCr = crc * chromaGate
                    var cW = chromaGate

                    val iN = ym1 + x; val iS = yp1 + x; val iW = row + xm1; val iE = row + xp1
                    val yN = yArr[iN].toInt() and 0xFF
                    val yS = yArr[iS].toInt() and 0xFF
                    val yW = yArr[iW].toInt() and 0xFF
                    val yE = yArr[iE].toInt() and 0xFF

                    var d = abs(yN - yc); if (d < chromaGate) { val w = chromaGate - d; cSumCb += cbArr[iN].toInt() * w; cSumCr += crArr[iN].toInt() * w; cW += w }
                    d = abs(yS - yc); if (d < chromaGate) { val w = chromaGate - d; cSumCb += cbArr[iS].toInt() * w; cSumCr += crArr[iS].toInt() * w; cW += w }
                    d = abs(yW - yc); if (d < chromaGate) { val w = chromaGate - d; cSumCb += cbArr[iW].toInt() * w; cSumCr += crArr[iW].toInt() * w; cW += w }
                    d = abs(yE - yc); if (d < chromaGate) { val w = chromaGate - d; cSumCb += cbArr[iE].toInt() * w; cSumCr += crArr[iE].toInt() * w; cW += w }

                    // 2px cardinal taps for clean color noise removal without bleeding across edges
                    val iN2 = ym2 + x; val iS2 = yp2 + x; val iW2 = row + xm2; val iE2 = row + xp2
                    d = abs((yArr[iN2].toInt() and 0xFF) - yc); if (d < chromaGate) { val w = (chromaGate - d) shr 1; cSumCb += cbArr[iN2].toInt() * w; cSumCr += crArr[iN2].toInt() * w; cW += w }
                    d = abs((yArr[iS2].toInt() and 0xFF) - yc); if (d < chromaGate) { val w = (chromaGate - d) shr 1; cSumCb += cbArr[iS2].toInt() * w; cSumCr += crArr[iS2].toInt() * w; cW += w }
                    d = abs((yArr[iW2].toInt() and 0xFF) - yc); if (d < chromaGate) { val w = (chromaGate - d) shr 1; cSumCb += cbArr[iW2].toInt() * w; cSumCr += crArr[iW2].toInt() * w; cW += w }
                    d = abs((yArr[iE2].toInt() and 0xFF) - yc); if (d < chromaGate) { val w = (chromaGate - d) shr 1; cSumCb += cbArr[iE2].toInt() * w; cSumCr += crArr[iE2].toInt() * w; cW += w }

                    cleanCb[idx] = (cSumCb / cW).coerceIn(-128, 127).toByte()
                    cleanCr[idx] = (cSumCr / cW).coerceIn(-128, 127).toByte()

                    // Single-frame fallback only: whisper-light dark flat smoothing (never touches real texture)
                    if (usedFrames < 2) {
                        var minY = yc; var maxYLocal = yc
                        if (yN < minY) minY = yN else if (yN > maxYLocal) maxYLocal = yN
                        if (yS < minY) minY = yS else if (yS > maxYLocal) maxYLocal = yS
                        if (yW < minY) minY = yW else if (yW > maxYLocal) maxYLocal = yW
                        if (yE < minY) minY = yE else if (yE > maxYLocal) maxYLocal = yE
                        val range = maxYLocal - minY
                        workY[idx] = if (range <= 9 && yc < 50) {
                            val avg = (yc * 4 + yN + yS + yW + yE + 4) shr 3
                            avg.toByte()
                        } else {
                            yc.toByte()
                        }
                    }
                }
            }
        }

        // Pass 2: Dual-Scale Micro-Texture & Crisp Edge Recovery (3x3 fine + 5x5 local clarity)
        val out = IntArray(width * validHeight)
        val fineGain256 = when {
            isUltraWide -> 340
            zoomRatio >= 3.0f -> 330
            zoomRatio >= 1.7f -> 300
            else -> 270
        }
        val clarityGain256 = when {
            isUltraWide -> 92
            zoomRatio >= 1.7f -> 84
            else -> 72
        }

        runRowsParallel(0, validHeight) { rowStart, rowEnd ->
            for (vy in rowStart until rowEnd) {
                val y = padTop + vy
                val row = y * width
                val ym1 = max(0, y - 1) * width
                val yp1 = min(maxY, y + 1) * width
                val ym2 = max(0, y - 2) * width
                val yp2 = min(maxY, y + 2) * width
                val outRow = vy * width

                for (x in 0 until width) {
                    val idx = row + x
                    val xm1 = max(0, x - 1)
                    val xp1 = min(maxX, x + 1)
                    val xm2 = max(0, x - 2)
                    val xp2 = min(maxX, x + 2)

                    val yc = workY[idx].toInt() and 0xFF
                    val yN = workY[ym1 + x].toInt() and 0xFF
                    val yS = workY[yp1 + x].toInt() and 0xFF
                    val yW = workY[row + xm1].toInt() and 0xFF
                    val yE = workY[row + xp1].toInt() and 0xFF
                    val yNW = workY[ym1 + xm1].toInt() and 0xFF
                    val yNE = workY[ym1 + xp1].toInt() and 0xFF
                    val ySW = workY[yp1 + xm1].toInt() and 0xFF
                    val ySE = workY[yp1 + xp1].toInt() and 0xFF

                    // True isotropic 3x3 Gaussian detail (recovers wood grain, wall plaster, fabric, text)
                    val blur3 = (yc * 4 + (yN + yS + yW + yE) * 2 + (yNW + yNE + ySW + ySE) + 8) shr 4
                    val fineDetail = yc - blur3
                    val absFine = abs(fineDetail)

                    // 5x5 local clarity detail (restores mid-scale texture punch & trims soft optical glow)
                    val yN2 = workY[ym2 + x].toInt() and 0xFF
                    val yS2 = workY[yp2 + x].toInt() and 0xFF
                    val yW2 = workY[row + xm2].toInt() and 0xFF
                    val yE2 = workY[row + xp2].toInt() and 0xFF
                    val blur5 = (yN2 + yS2 + yW2 + yE2 + yNW + yNE + ySW + ySE + 4) shr 3
                    val medDetail = yc - blur5
                    val absMed = abs(medDetail)

                    // Shadow protection: full micro-detail recovery in lit areas (Y >= 38), gentle in pitch-black shadows
                    val lumaScale = when {
                        yc >= 38 -> 256
                        yc <= 12 -> 72
                        else -> 72 + ((yc - 12) * 184) / 26
                    }

                    var sharpY = yc
                    if (absFine >= 2 || absMed >= 4) {
                        val fineBoost = if (absFine >= 2) {
                            val coring = if (fineDetail > 0) fineDetail - 1 else fineDetail + 1
                            val w = (fineGain256 * lumaScale) shr 8
                            (coring * w) shr 8
                        } else {
                            0
                        }
                        val medBoost = if (absMed >= 4) {
                            val coring = if (medDetail > 0) medDetail - 2 else medDetail + 2
                            val w = (clarityGain256 * lumaScale) shr 8
                            ((coring * w) shr 8).coerceIn(-16, 14)
                        } else {
                            0
                        }

                        var nMin = yc
                        var nMax = yc
                        if (yN < nMin) nMin = yN else if (yN > nMax) nMax = yN
                        if (yS < nMin) nMin = yS else if (yS > nMax) nMax = yS
                        if (yW < nMin) nMin = yW else if (yW > nMax) nMax = yW
                        if (yE < nMin) nMin = yE else if (yE > nMax) nMax = yE
                        if (yNW < nMin) nMin = yNW else if (yNW > nMax) nMax = yNW
                        if (yNE < nMin) nMin = yNE else if (yNE > nMax) nMax = yNE
                        if (ySW < nMin) nMin = ySW else if (ySW > nMax) nMax = ySW
                        if (ySE < nMin) nMin = ySE else if (ySE > nMax) nMax = ySE

                        sharpY = (yc + fineBoost + medBoost).coerceIn(max(0, nMin - 11), min(255, nMax + 9))
                    }

                    val finalY = TONE_LUT[sharpY]
                    val cb = (cleanCb[idx].toInt() * 264) shr 8
                    val cr = (cleanCr[idx].toInt() * 264) shr 8

                    val r = (finalY + ((359 * cr) shr 8)).coerceIn(0, 255)
                    val g = (finalY - ((88 * cb + 183 * cr) shr 8)).coerceIn(0, 255)
                    val b = (finalY + ((454 * cb) shr 8)).coerceIn(0, 255)

                    out[outRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    private fun runRowsParallel(startRow: Int, endRow: Int, block: (Int, Int) -> Unit) {
        val totalRows = endRow - startRow
        if (totalRows <= 24 || threadCount <= 1) {
            block(startRow, endRow)
            return
        }
        val chunks = min(threadCount, totalRows)
        val latch = CountDownLatch(chunks)
        for (c in 0 until chunks) {
            val s = startRow + (totalRows * c) / chunks
            val e = startRow + (totalRows * (c + 1)) / chunks
            pool.execute {
                try {
                    block(s, e)
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
    }
}
