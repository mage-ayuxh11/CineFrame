package com.cineframe.camera.processing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

enum class FrameExportStyle(val shortLabel: String, val fullLabel: String) {
    OFF("FRM", "OFF"),
    WHITE_4_5("4:5 W", "GALLERY WHITE 4:5"),
    DARK_4_5("4:5 B", "CINEMA DARK 4:5"),
    STORY_9_16("9:16", "STORY CARD 9:16")
}

object InstaFrameComposer {

    fun compose(
        source: Bitmap,
        exif: ExifInterface?,
        style: FrameExportStyle,
        lookName: String
    ): Bitmap {
        if (style == FrameExportStyle.OFF) return source

        // Rotate bitmap upright using EXIF orientation so borders and EXIF text are always upright
        val upright = applyExifOrientation(source, exif)
        val outW: Int
        val outH: Int
        val bgColor: Int
        val primaryTextColor: Int
        val secondaryTextColor: Int
        val accentColor: Int
        val borderStrokeColor: Int

        when (style) {
            FrameExportStyle.WHITE_4_5 -> {
                outW = 2160
                outH = 2700
                bgColor = Color.rgb(248, 248, 246)
                primaryTextColor = Color.rgb(20, 20, 24)
                secondaryTextColor = Color.rgb(98, 98, 108)
                accentColor = Color.rgb(214, 138, 0)
                borderStrokeColor = Color.argb(30, 0, 0, 0)
            }
            FrameExportStyle.DARK_4_5 -> {
                outW = 2160
                outH = 2700
                bgColor = Color.rgb(13, 13, 16)
                primaryTextColor = Color.rgb(245, 245, 248)
                secondaryTextColor = Color.rgb(156, 156, 168)
                accentColor = Color.rgb(255, 179, 0)
                borderStrokeColor = Color.argb(48, 255, 255, 255)
            }
            FrameExportStyle.STORY_9_16 -> {
                outW = 1620
                outH = 2880
                bgColor = Color.rgb(11, 11, 14)
                primaryTextColor = Color.rgb(245, 245, 248)
                secondaryTextColor = Color.rgb(156, 156, 168)
                accentColor = Color.rgb(255, 179, 0)
                borderStrokeColor = Color.argb(54, 255, 255, 255)
            }
            FrameExportStyle.OFF -> return upright
        }

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(bgColor)

        val sidePad = (outW * 0.055f)
        val topPad = if (style == FrameExportStyle.STORY_9_16) outH * 0.11f else outW * 0.055f
        val footerH = if (style == FrameExportStyle.STORY_9_16) outH * 0.14f else outH * 0.115f

        val availW = outW - sidePad * 2f
        val availH = outH - topPad - footerH - sidePad * 0.5f

        val scale = min(availW / upright.width.toFloat(), availH / upright.height.toFloat())
        val drawW = upright.width * scale
        val drawH = upright.height * scale
        val left = (outW - drawW) * 0.5f
        val top = topPad + (availH - drawH) * 0.5f
        val dstRect = RectF(left, top, left + drawW, top + drawH)

        val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(upright, null, dstRect, bitmapPaint)

        // Crisp hairline frame around photo
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = borderStrokeColor
            this.style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        canvas.drawRect(dstRect, strokePaint)

        // Read real EXIF telemetry for the gallery footer
        val deviceModel = (exif?.getAttribute(ExifInterface.TAG_MODEL)?.takeIf { it.isNotBlank() }
            ?: Build.MODEL).uppercase(Locale.US)
        val telemetry = buildExifTelemetry(exif)

        val baseY = if (style == FrameExportStyle.STORY_9_16) {
            dstRect.bottom + (outH * 0.048f)
        } else {
            outH - (footerH * 0.56f)
        }

        val brandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = primaryTextColor
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = outW * 0.022f
            letterSpacing = 0.08f
        }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = outW * 0.017f
            letterSpacing = 0.10f
        }
        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = secondaryTextColor
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            textSize = outW * 0.0185f
            letterSpacing = 0.04f
        }

        // Left block: Device model + CineFrame look tag
        canvas.drawText(deviceModel, left, baseY, brandPaint)
        canvas.drawText("CINEFRAME  •  ${lookName.uppercase(Locale.US)}", left, baseY + outW * 0.029f, accentPaint)

        // Right block: Real optical/exposure telemetry (mm • f/stop • shutter • ISO)
        if (telemetry.isNotEmpty()) {
            val textW = metaPaint.measureText(telemetry)
            val tx = (dstRect.right - textW).coerceAtLeast(left)
            val ty = if (style == FrameExportStyle.STORY_9_16) baseY + outW * 0.062f else baseY + outW * 0.012f
            canvas.drawText(telemetry, tx, ty, metaPaint)
        }

        if (upright !== source && !upright.isRecycled) {
            upright.recycle()
        }
        return out
    }

    private fun buildExifTelemetry(exif: ExifInterface?): String {
        if (exif == null) return ""
        val parts = mutableListOf<String>()

        val fl35 = exif.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0)
        if (fl35 > 0) {
            parts.add("${fl35}mm")
        } else {
            val fl = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
            if (fl > 0.0) parts.add(String.format(Locale.US, "%.1fmm", fl))
        }

        val fNum = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
        if (fNum > 0.0) {
            parts.add(String.format(Locale.US, "f/%.1f", fNum))
        }

        val exp = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        if (exp > 0.0) {
            val expStr = if (exp < 0.5) {
                "1/${(1.0 / exp).roundToInt()}s"
            } else {
                String.format(Locale.US, "%.1fs", exp)
            }
            parts.add(expStr)
        }

        val iso = exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)
        if (!iso.isNullOrBlank()) {
            parts.add("ISO $iso")
        }

        return parts.joinToString("  ")
    }

    private fun applyExifOrientation(src: Bitmap, exif: ExifInterface?): Bitmap {
        val orientation = exif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    }
}
