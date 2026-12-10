package com.cineframe.camera.processing

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.min

data class CubeLutData(
    val id: String,
    val name: String,
    val size: Int,
    val rgbData: FloatArray
) {
    fun toRgbaStripBuffer(): ByteBuffer {
        val n = size
        val stripW = n * n
        val buf = ByteBuffer.allocateDirect(stripW * n * 4).order(ByteOrder.nativeOrder())
        val bytes = ByteArray(stripW * n * 4)

        for (b in 0 until n) {
            for (g in 0 until n) {
                val dstRow = g * stripW + b * n
                val srcBase = (b * n * n + g * n) * 3
                for (r in 0 until n) {
                    val sIdx = srcBase + r * 3
                    val dIdx = (dstRow + r) * 4
                    bytes[dIdx] = (rgbData[sIdx].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[dIdx + 1] = (rgbData[sIdx + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[dIdx + 2] = (rgbData[sIdx + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[dIdx + 3] = 0xFF.toByte()
                }
            }
        }
        buf.put(bytes)
        buf.position(0)
        return buf
    }
}

object CubeLutEngine {

    private const val LUT_DIR = "cube_luts"

    fun loadSavedLuts(context: Context): List<CubeLutData> {
        val dir = File(context.filesDir, LUT_DIR)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".cube", ignoreCase = true) }
            ?.sortedBy { it.lastModified() }
            ?.mapNotNull { file ->
                try {
                    parseCubeText(
                        id = "cube_${file.name}",
                        fallbackName = cleanDisplayName(file.name),
                        text = file.readText()
                    )
                } catch (_: Exception) {
                    null
                }
            }
            ?: emptyList()
    }

    fun importCubeFromUri(context: Context, uri: Uri): CubeLutData? {
        val rawText = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: return null

        val rawFileName = resolveDisplayName(context, uri) ?: "LUT_${System.currentTimeMillis()}.cube"
        val safeName = rawFileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val finalName = if (safeName.endsWith(".cube", ignoreCase = true)) safeName else "$safeName.cube"

        val parsed = parseCubeText(
            id = "cube_$finalName",
            fallbackName = cleanDisplayName(finalName),
            text = rawText
        ) ?: return null

        val dir = File(context.filesDir, LUT_DIR).apply { if (!exists()) mkdirs() }
        File(dir, finalName).writeText(rawText)
        return parsed
    }

    fun sampleTrilinear(lut: CubeLutData, rIn: Float, gIn: Float, bIn: Float, outRgb: FloatArray) {
        val n = lut.size
        val maxIdx = (n - 1).toFloat()
        val rf = rIn.coerceIn(0f, 1f) * maxIdx
        val gf = gIn.coerceIn(0f, 1f) * maxIdx
        val bf = bIn.coerceIn(0f, 1f) * maxIdx

        val r0 = floor(rf).toInt().coerceIn(0, n - 1)
        val g0 = floor(gf).toInt().coerceIn(0, n - 1)
        val b0 = floor(bf).toInt().coerceIn(0, n - 1)
        val r1 = min(r0 + 1, n - 1)
        val g1 = min(g0 + 1, n - 1)
        val b1 = min(b0 + 1, n - 1)

        val dr = rf - r0
        val dg = gf - g0
        val db = bf - b0

        val data = lut.rgbData
        val n2 = n * n

        val i000 = (b0 * n2 + g0 * n + r0) * 3
        val i100 = (b0 * n2 + g0 * n + r1) * 3
        val i010 = (b0 * n2 + g1 * n + r0) * 3
        val i110 = (b0 * n2 + g1 * n + r1) * 3
        val i001 = (b1 * n2 + g0 * n + r0) * 3
        val i101 = (b1 * n2 + g0 * n + r1) * 3
        val i011 = (b1 * n2 + g1 * n + r0) * 3
        val i111 = (b1 * n2 + g1 * n + r1) * 3

        for (ch in 0..2) {
            val c00 = data[i000 + ch] + (data[i100 + ch] - data[i000 + ch]) * dr
            val c10 = data[i010 + ch] + (data[i110 + ch] - data[i010 + ch]) * dr
            val c01 = data[i001 + ch] + (data[i101 + ch] - data[i001 + ch]) * dr
            val c11 = data[i011 + ch] + (data[i111 + ch] - data[i011 + ch]) * dr
            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg
            outRgb[ch] = (c0 + (c1 - c0) * db).coerceIn(0f, 1f)
        }
    }

    private fun parseCubeText(id: String, fallbackName: String, text: String): CubeLutData? {
        var lutSize = 0
        var title = fallbackName
        val values = ArrayList<Float>(33 * 33 * 33 * 3)

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            when {
                line.startsWith("TITLE", ignoreCase = true) -> {
                    val quoted = line.substringAfter("TITLE", "").trim().removeSurrounding("\"")
                    if (quoted.isNotEmpty()) title = quoted.take(12).uppercase()
                }
                line.startsWith("LUT_3D_SIZE", ignoreCase = true) -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 2) lutSize = parts[1].toIntOrNull() ?: 0
                }
                line.startsWith("DOMAIN_", ignoreCase = true) ||
                    line.startsWith("LUT_1D_SIZE", ignoreCase = true) -> {
                    // Metadata line
                }
                else -> {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3) {
                        val r = parts[0].toFloatOrNull()
                        val g = parts[1].toFloatOrNull()
                        val b = parts[2].toFloatOrNull()
                        if (r != null && g != null && b != null) {
                            values.add(r.coerceIn(0f, 1f))
                            values.add(g.coerceIn(0f, 1f))
                            values.add(b.coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }

        if (lutSize !in 2..65) return null
        val expected = lutSize * lutSize * lutSize * 3
        if (values.size < expected) return null

        val rawArr = FloatArray(expected) { values[it] }
        val rawLut = CubeLutData(id = id, name = title, size = lutSize, rgbData = rawArr)
        return if (lutSize > 33) downsampleTo33(rawLut) else rawLut
    }

    private fun downsampleTo33(src: CubeLutData): CubeLutData {
        val target = 33
        val dst = FloatArray(target * target * target * 3)
        val tmp = FloatArray(3)
        val inv = 1f / (target - 1).toFloat()
        var idx = 0
        for (b in 0 until target) {
            val bf = b * inv
            for (g in 0 until target) {
                val gf = g * inv
                for (r in 0 until target) {
                    sampleTrilinear(src, r * inv, gf, bf, tmp)
                    dst[idx++] = tmp[0]
                    dst[idx++] = tmp[1]
                    dst[idx++] = tmp[2]
                }
            }
        }
        return src.copy(size = target, rgbData = dst)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun cleanDisplayName(name: String): String =
        name.substringBeforeLast(".").replace("_", " ").trim().take(12).uppercase().ifEmpty { "LUT" }
}
