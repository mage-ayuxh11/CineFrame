package com.cineframe.camera.storage

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedPhoto(
    val uri: Uri,
    val fileName: String,
    val sizeKb: Long,
    val processingMs: Long = 0L
)

object MediaStoreSaver {

    fun saveJpeg(context: Context, jpegBytes: ByteArray): SavedPhoto {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val fileName = "CF_$timestamp.jpg"
        val sizeKb = (jpegBytes.size / 1024L).coerceAtLeast(1L)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/CineFrame")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")

            resolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
                out.flush()
            } ?: throw IllegalStateException("Failed to open MediaStore output stream")

            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            return SavedPhoto(uri = uri, fileName = fileName, sizeKb = sizeKb)
        } else {
            @Suppress("DEPRECATION")
            val dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
            val appDir = File(dcimDir, "CineFrame").apply { if (!exists()) mkdirs() }
            val outFile = File(appDir, fileName)
            FileOutputStream(outFile).use { out ->
                out.write(jpegBytes)
                out.flush()
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
            return SavedPhoto(uri = Uri.fromFile(outFile), fileName = fileName, sizeKb = sizeKb)
        }
    }
}
