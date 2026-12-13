package com.cineframe.camera.storage

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SavedPhoto(
    val uri: Uri,
    val fileName: String,
    val sizeKb: Long,
    val processingMs: Long = 0L,
    val lookName: String = ""
)

object MediaStoreSaver {

    fun saveJpeg(
        context: Context,
        jpegBytes: ByteArray,
        suffix: String = "",
        lookName: String = ""
    ): SavedPhoto {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val safeSuffix = if (suffix.isBlank()) "" else "_$suffix"
        val fileName = "CF_${timestamp}${safeSuffix}.jpg"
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

            return SavedPhoto(uri = uri, fileName = fileName, sizeKb = sizeKb, lookName = lookName)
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
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            return SavedPhoto(uri = contentUri, fileName = fileName, sizeKb = sizeKb, lookName = lookName)
        }
    }

    /**
     * Ensures a URI uses content:// (FileProvider on file:// inputs) so ACTION_SEND / ACTION_VIEW never crash.
     */
    fun toSafeShareUri(context: Context, uri: Uri): Uri {
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) return uri
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val path = uri.path
            if (!path.isNullOrBlank()) {
                return FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    File(path)
                )
            }
        }
        return uri
    }

    fun queryRecentPhotos(context: Context, limit: Int = 16): List<SavedPhoto> {
        val photos = mutableListOf<SavedPhoto>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.RELATIVE_PATH
            )
            val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%DCIM/CineFrame%")
            val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            try {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    sort
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                    while (cursor.moveToNext() && photos.size < limit) {
                        val id = cursor.getLong(idCol)
                        val name = cursor.getString(nameCol) ?: "CF.jpg"
                        val sizeKb = (cursor.getLong(sizeCol) / 1024L).coerceAtLeast(1L)
                        val uri = ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            id
                        )
                        photos.add(SavedPhoto(uri = uri, fileName = name, sizeKb = sizeKb))
                    }
                }
            } catch (_: Exception) {
            }
        } else {
            @Suppress("DEPRECATION")
            val dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
            val appDir = File(dcimDir, "CineFrame")
            val files = appDir.listFiles { f ->
                f.isFile && (f.name.endsWith(".jpg", true) || f.name.endsWith(".jpeg", true))
            }?.sortedByDescending { it.lastModified() }?.take(limit).orEmpty()
            for (f in files) {
                try {
                    val uri = FileProvider.getUriForFile(
                        context,
                        "${context.packageName}.fileprovider",
                        f
                    )
                    photos.add(
                        SavedPhoto(
                            uri = uri,
                            fileName = f.name,
                            sizeKb = (f.length() / 1024L).coerceAtLeast(1L)
                        )
                    )
                } catch (_: Exception) {
                }
            }
        }
        return photos
    }
}
