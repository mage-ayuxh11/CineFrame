package com.cineframe.camera.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import com.cineframe.camera.storage.MediaStoreSaver
import com.cineframe.camera.storage.SavedPhoto
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class ColorGradeParams(
    val id: String,
    val name: String,
    val contrast: Float = 1.0f,
    val saturation: Float = 1.0f,
    val warmth: Float = 0.0f,
    val shadowLift: Float = 0.0f,
    val highlightRoll: Float = 0.0f,
    val shadowR: Float = 0.0f,
    val shadowG: Float = 0.0f,
    val shadowB: Float = 0.0f,
    val highR: Float = 0.0f,
    val highG: Float = 0.0f,
    val highB: Float = 0.0f,
    val vignette: Float = 0.0f,
    val isCustom: Boolean = false
) {
    fun isIdentity(): Boolean =
        abs(contrast - 1.0f) < 0.005f &&
            abs(saturation - 1.0f) < 0.005f &&
            abs(warmth) < 0.005f &&
            abs(shadowLift) < 0.005f &&
            abs(highlightRoll) < 0.005f &&
            abs(shadowR) < 0.005f && abs(shadowG) < 0.005f && abs(shadowB) < 0.005f &&
            abs(highR) < 0.005f && abs(highG) < 0.005f && abs(highB) < 0.005f &&
            abs(vignette) < 0.005f
}

object ColorGradeEngine {

    private const val PREFS_NAME = "cineframe_presets_v1"
    private const val KEY_CUSTOM_LIST = "custom_presets"

    private val threadCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    private val pool = Executors.newFixedThreadPool(threadCount) { r ->
        Thread(r, "CineGradeWorker").apply { isDaemon = true }
    }

    private val EXIF_TAGS = arrayOf(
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

    val BUILTIN_PRESETS: List<ColorGradeParams> = listOf(
        ColorGradeParams(id = "natural", name = "NATURAL"),
        ColorGradeParams(
            id = "leica", name = "LEICA",
            contrast = 1.18f, saturation = 1.08f, warmth = 0.03f,
            shadowLift = -0.025f, highlightRoll = 0.14f,
            shadowR = -0.01f, shadowG = 0.0f, shadowB = 0.02f,
            highR = 0.03f, highG = 0.01f, highB = -0.02f,
            vignette = 0.24f
        ),
        ColorGradeParams(
            id = "kodak", name = "KODAK",
            contrast = 1.08f, saturation = 1.12f, warmth = 0.11f,
            shadowLift = 0.035f, highlightRoll = 0.22f,
            shadowR = 0.02f, shadowG = 0.01f, shadowB = -0.02f,
            highR = 0.06f, highG = 0.03f, highB = -0.05f,
            vignette = 0.16f
        ),
        ColorGradeParams(
            id = "teal", name = "TEAL",
            contrast = 1.14f, saturation = 1.04f, warmth = -0.02f,
            shadowLift = 0.015f, highlightRoll = 0.18f,
            shadowR = -0.05f, shadowG = 0.02f, shadowB = 0.07f,
            highR = 0.07f, highG = 0.02f, highB = -0.04f,
            vignette = 0.26f
        ),
        ColorGradeParams(
            id = "fuji", name = "FUJI",
            contrast = 1.04f, saturation = 0.94f, warmth = -0.03f,
            shadowLift = 0.045f, highlightRoll = 0.26f,
            shadowR = -0.02f, shadowG = 0.03f, shadowB = 0.02f,
            highR = 0.03f, highG = 0.02f, highB = 0.0f,
            vignette = 0.10f
        ),
        ColorGradeParams(
            id = "noir", name = "NOIR",
            contrast = 1.28f, saturation = 0.0f, warmth = 0.0f,
            shadowLift = -0.02f, highlightRoll = 0.15f,
            vignette = 0.32f
        )
    )

    fun loadAllPresets(context: Context): List<ColorGradeParams> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_CUSTOM_LIST, "").orEmpty()
        if (raw.isBlank()) return BUILTIN_PRESETS
        val custom = raw.lines().mapNotNull { deserializePreset(it) }
        return BUILTIN_PRESETS + custom
    }

    fun saveCustomPreset(context: Context, params: ColorGradeParams): List<ColorGradeParams> {
        val existingCustom = loadAllPresets(context).filter { it.isCustom }
        val nextNum = existingCustom.size + 1
        val saved = params.copy(
            id = "custom_${System.currentTimeMillis()}",
            name = "USER $nextNum",
            isCustom = true
        )
        val updated = existingCustom + saved
        val serialized = updated.joinToString("\n") { serializePreset(it) }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_LIST, serialized)
            .apply()
        return BUILTIN_PRESETS + updated
    }

    private fun serializePreset(p: ColorGradeParams): String = listOf(
        p.id, p.name, p.contrast, p.saturation, p.warmth, p.shadowLift, p.highlightRoll,
        p.shadowR, p.shadowG, p.shadowB, p.highR, p.highG, p.highB, p.vignette
    ).joinToString("|")

    private fun deserializePreset(line: String): ColorGradeParams? {
        val t = line.split("|")
        if (t.size < 14) return null
        return try {
            ColorGradeParams(
                id = t[0], name = t[1],
                contrast = t[2].toFloat(), saturation = t[3].toFloat(), warmth = t[4].toFloat(),
                shadowLift = t[5].toFloat(), highlightRoll = t[6].toFloat(),
                shadowR = t[7].toFloat(), shadowG = t[8].toFloat(), shadowB = t[9].toFloat(),
                highR = t[10].toFloat(), highG = t[11].toFloat(), highB = t[12].toFloat(),
                vignette = t[13].toFloat(), isCustom = true
            )
        } catch (_: Exception) {
            null
        }
    }

    fun gradeAndSave(
        context: Context,
        jpegBytes: ByteArray,
        grade: ColorGradeParams,
        cubeLut: CubeLutData?,
        @Suppress("UNUSED_PARAMETER") frameStyle: FrameExportStyle = FrameExportStyle.OFF,
        jpegQuality: Int = 97
    ): SavedPhoto {
        val startMs = SystemClock.uptimeMillis()
        val needsPixelGrade = !grade.isIdentity() || cubeLut != null
        val lookLabel = cubeLut?.name ?: grade.name

        if (!needsPixelGrade && jpegQuality >= 97) {
            val saved = MediaStoreSaver.saveJpeg(context, jpegBytes, lookName = lookLabel)
            val ms = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(1L)
            return saved.copy(processingMs = ms)
        }

        val srcExif = try {
            ExifInterface(ByteArrayInputStream(jpegBytes))
        } catch (_: Exception) {
            null
        }

        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            ?: return MediaStoreSaver.saveJpeg(context, jpegBytes, lookName = lookLabel)

        if (needsPixelGrade) {
            applyGradeAndLutInPlace(bitmap, grade, cubeLut)
        }

        val tempFile = File(context.cacheDir, "cf_out_${System.nanoTime()}.jpg")
        try {
            FileOutputStream(tempFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(70, 100), fos)
                fos.flush()
            }
            bitmap.recycle()

            try {
                if (srcExif != null) {
                    val dstExif = ExifInterface(tempFile)
                    for (tag in EXIF_TAGS) {
                        srcExif.getAttribute(tag)?.let { dstExif.setAttribute(tag, it) }
                    }
                    dstExif.setAttribute(ExifInterface.TAG_SOFTWARE, "CineFrame • $lookLabel")
                    dstExif.saveAttributes()
                }
            } catch (_: Exception) {
            }

            val outBytes = tempFile.readBytes()
            val elapsedMs = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(1L)
            return MediaStoreSaver.saveJpeg(context, outBytes, lookName = lookLabel)
                .copy(processingMs = elapsedMs)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
            tempFile.delete()
        }
    }

    /**
     * Grades an already-decoded mutable ARGB_8888 Bitmap (e.g. from native burst merge),
     * writes EXIF via populateExif, encodes clean unframed JPEG, and saves to MediaStore.
     */
    fun gradeAndSaveBitmap(
        context: Context,
        bitmap: Bitmap,
        grade: ColorGradeParams,
        cubeLut: CubeLutData?,
        @Suppress("UNUSED_PARAMETER") frameStyle: FrameExportStyle = FrameExportStyle.OFF,
        jpegQuality: Int = 97,
        populateExif: ((ExifInterface) -> Unit)? = null
    ): SavedPhoto {
        val startMs = SystemClock.uptimeMillis()
        val needsPixelGrade = !grade.isIdentity() || cubeLut != null
        val lookLabel = cubeLut?.name ?: grade.name

        if (needsPixelGrade) {
            applyGradeAndLutInPlace(bitmap, grade, cubeLut)
        }

        val tempFile = File(context.cacheDir, "cf_bmp_${System.nanoTime()}.jpg")
        try {
            FileOutputStream(tempFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(70, 100), fos)
                fos.flush()
            }
            bitmap.recycle()
            try {
                val dstExif = ExifInterface(tempFile)
                populateExif?.invoke(dstExif)
                dstExif.setAttribute(ExifInterface.TAG_SOFTWARE, "CineFrame • $lookLabel")
                dstExif.saveAttributes()
            } catch (_: Exception) {
            }

            val outBytes = tempFile.readBytes()
            val elapsedMs = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(1L)
            return MediaStoreSaver.saveJpeg(context, outBytes, lookName = lookLabel)
                .copy(processingMs = elapsedMs)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
            tempFile.delete()
        }
    }

    /**
     * Exports a NEW JPEG from an existing saved photo (Original copy or InstaFrameComposer layout)
     * preserving EXIF telemetry without modifying or overwriting the original file.
     */
    fun exportFramedCopy(
        context: Context,
        sourceUri: Uri,
        style: FrameExportStyle,
        lookNameOverride: String = ""
    ): SavedPhoto {
        val startMs = SystemClock.uptimeMillis()
        val srcExif = readExif(context, sourceUri)
        val lookLabel = resolveLookLabel(srcExif, lookNameOverride)

        if (style == FrameExportStyle.OFF) {
            val rawBytes = context.contentResolver.openInputStream(sourceUri)?.use { it.readBytes() }
                ?: throw IllegalStateException("Unable to read source photo")
            val elapsedMs = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(1L)
            return MediaStoreSaver.saveJpeg(
                context = context,
                jpegBytes = rawBytes,
                suffix = "orig",
                lookName = lookLabel
            ).copy(processingMs = elapsedMs)
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val srcBitmap = context.contentResolver.openInputStream(sourceUri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: throw IllegalStateException("Unable to decode source photo")

        var composed: Bitmap? = null
        val tempFile = File(context.cacheDir, "cf_frm_${System.nanoTime()}.jpg")
        try {
            composed = InstaFrameComposer.compose(srcBitmap, srcExif, style, lookLabel)
            if (composed !== srcBitmap && !srcBitmap.isRecycled) {
                srcBitmap.recycle()
            }

            FileOutputStream(tempFile).use { fos ->
                composed.compress(Bitmap.CompressFormat.JPEG, 97, fos)
                fos.flush()
            }
            composed.recycle()

            try {
                val dstExif = ExifInterface(tempFile)
                if (srcExif != null) {
                    for (tag in EXIF_TAGS) {
                        if (tag == ExifInterface.TAG_ORIENTATION) continue
                        srcExif.getAttribute(tag)?.let { dstExif.setAttribute(tag, it) }
                    }
                }
                dstExif.setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL.toString()
                )
                dstExif.setAttribute(ExifInterface.TAG_SOFTWARE, "CineFrame • $lookLabel")
                dstExif.saveAttributes()
            } catch (_: Exception) {
            }

            val suffix = when (style) {
                FrameExportStyle.WHITE_4_5 -> "4x5w"
                FrameExportStyle.DARK_4_5 -> "4x5d"
                FrameExportStyle.STORY_9_16 -> "9x16"
                FrameExportStyle.OFF -> "orig"
            }
            val outBytes = tempFile.readBytes()
            val elapsedMs = (SystemClock.uptimeMillis() - startMs).coerceAtLeast(1L)
            return MediaStoreSaver.saveJpeg(
                context = context,
                jpegBytes = outBytes,
                suffix = suffix,
                lookName = lookLabel
            ).copy(processingMs = elapsedMs)
        } finally {
            if (composed != null && !composed.isRecycled) composed.recycle()
            if (!srcBitmap.isRecycled) srcBitmap.recycle()
            tempFile.delete()
        }
    }

    fun loadScaledBitmapAndExif(
        context: Context,
        uri: Uri,
        maxSide: Int = 1080
    ): Pair<Bitmap?, ExifInterface?> {
        val exif = readExif(context, uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        val longest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > maxSide * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
        }
        return bmp to exif
    }

    fun readExif(context: Context, uri: Uri): ExifInterface? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
        } catch (_: Exception) {
            null
        }
    }

    fun resolveLookLabel(exif: ExifInterface?, overrideLabel: String = ""): String {
        if (overrideLabel.isNotBlank()) return overrideLabel.substringBefore(" (").trim()
        val sw = exif?.getAttribute(ExifInterface.TAG_SOFTWARE).orEmpty()
        val parsed = sw.substringAfter("CineFrame • ", "").trim()
        return parsed.ifBlank { "NATURAL" }
    }

    private fun applyGradeAndLutInPlace(bitmap: Bitmap, grade: ColorGradeParams, cubeLut: CubeLutData?) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val inv255 = 1f / 255f
        val invW = 1f / max(1, w - 1).toFloat()
        val invH = 1f / max(1, h - 1).toFloat()

        val contrast = grade.contrast
        val sat = grade.saturation
        val warmR = 1f + grade.warmth * 0.45f
        val warmB = 1f - grade.warmth * 0.45f
        val lift = grade.shadowLift
        val roll = grade.highlightRoll
        val sR = grade.shadowR; val sG = grade.shadowG; val sB = grade.shadowB
        val hR = grade.highR; val hG = grade.highG; val hB = grade.highB
        val vig = grade.vignette
        val applyMathGrade = !grade.isIdentity()

        val chunks = min(threadCount, h)
        val latch = CountDownLatch(chunks)
        for (c in 0 until chunks) {
            val yStart = (h * c) / chunks
            val yEnd = (h * (c + 1)) / chunks
            pool.execute {
                val lutOut = FloatArray(3)
                try {
                    for (y in yStart until yEnd) {
                        val dy = y * invH - 0.5f
                        val dy2 = dy * dy
                        val row = y * w
                        for (x in 0 until w) {
                            val idx = row + x
                            val px = pixels[idx]
                            var r = ((px shr 16) and 0xFF) * inv255
                            var g = ((px shr 8) and 0xFF) * inv255
                            var b = (px and 0xFF) * inv255

                            if (applyMathGrade) {
                                r *= warmR
                                b *= warmB
                                r = ((r - 0.5f) * contrast + 0.5f + lift * (1f - r)).coerceIn(0f, 1f)
                                g = ((g - 0.5f) * contrast + 0.5f + lift * (1f - g)).coerceIn(0f, 1f)
                                b = ((b - 0.5f) * contrast + 0.5f + lift * (1f - b)).coerceIn(0f, 1f)
                                if (roll > 0.001f) {
                                    r -= roll * r * r * (r - 0.5f).coerceAtLeast(0f)
                                    g -= roll * g * g * (g - 0.5f).coerceAtLeast(0f)
                                    b -= roll * b * b * (b - 0.5f).coerceAtLeast(0f)
                                }
                                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                                r = luma + (r - luma) * sat
                                g = luma + (g - luma) * sat
                                b = luma + (b - luma) * sat
                                val shW = (1f - luma).pow(2)
                                val hiW = luma * luma
                                r = (r + sR * shW + hR * hiW).coerceIn(0f, 1f)
                                g = (g + sG * shW + hG * hiW).coerceIn(0f, 1f)
                                b = (b + sB * shW + hB * hiW).coerceIn(0f, 1f)
                            }

                            if (cubeLut != null) {
                                CubeLutEngine.sampleTrilinear(cubeLut, r, g, b, lutOut)
                                r = lutOut[0]
                                g = lutOut[1]
                                b = lutOut[2]
                            }

                            if (vig > 0.001f) {
                                val dx = x * invW - 0.5f
                                val vf = (1f - (dx * dx + dy2) * vig * 2.1f).coerceIn(0.45f, 1f)
                                r *= vf
                                g *= vf
                                b *= vf
                            }

                            val ri = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val gi = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
                            val bi = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                            pixels[idx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }
}
