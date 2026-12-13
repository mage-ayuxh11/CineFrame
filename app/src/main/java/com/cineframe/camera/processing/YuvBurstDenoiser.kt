package com.cineframe.camera.processing

import android.graphics.Bitmap
import java.nio.ByteBuffer

data class BurstMergeResult(
    val bitmap: Bitmap,
    val refIndex: Int,
    val meanTileWeight: Double,
    val rejectedTileFraction: Double
)

object YuvBurstDenoiser {
    init {
        System.loadLibrary("cineframe_native")
    }

    /** Minimal JNI round-trip check verifying native C++17 library load and execution. */
    external fun nativeSelfTest(a: Int, b: Int): Int

    private external fun nativeMergeBurst(
        yPlanes: Array<ByteBuffer>,
        uPlanes: Array<ByteBuffer>,
        vPlanes: Array<ByteBuffer>,
        width: Int,
        height: Int,
        iso: Int,
        shadowLiftStrength: Float,
        evOffset: Float,
        outBitmap: Bitmap,
        outMetrics: DoubleArray?
    ): Int

    /**
     * Merges tightly-packed direct I420 frames in pure C++17 and writes RGBA_8888 into a new Bitmap.
     * Returns null on error so caller can fall back without losing a photo.
     */
    fun mergeBurst(
        yPlanes: Array<ByteBuffer>,
        uPlanes: Array<ByteBuffer>,
        vPlanes: Array<ByteBuffer>,
        width: Int,
        height: Int,
        iso: Int,
        shadowLiftStrength: Float = 0.25f,
        evOffset: Float = 0f
    ): BurstMergeResult? {
        if (yPlanes.isEmpty() || width < 8 || height < 8) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val metrics = DoubleArray(2)
        return try {
            val refIdx = nativeMergeBurst(
                yPlanes = yPlanes,
                uPlanes = uPlanes,
                vPlanes = vPlanes,
                width = width,
                height = height,
                iso = iso,
                shadowLiftStrength = shadowLiftStrength,
                evOffset = evOffset,
                outBitmap = bitmap,
                outMetrics = metrics
            )
            if (refIdx < 0) {
                bitmap.recycle()
                null
            } else {
                BurstMergeResult(
                    bitmap = bitmap,
                    refIndex = refIdx,
                    meanTileWeight = metrics[0],
                    rejectedTileFraction = metrics[1]
                )
            }
        } catch (t: Throwable) {
            if (!bitmap.isRecycled) bitmap.recycle()
            null
        }
    }
}
