package com.cineframe.camera.ui

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.exifinterface.media.ExifInterface
import com.cineframe.camera.processing.ColorGradeEngine
import com.cineframe.camera.processing.FrameExportStyle
import com.cineframe.camera.processing.InstaFrameComposer
import com.cineframe.camera.storage.MediaStoreSaver
import com.cineframe.camera.storage.SavedPhoto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun PostCapturePreviewPill(
    photo: SavedPhoto,
    onOpenSheet: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var thumbBitmap by remember(photo.uri) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(photo.uri) {
        val loaded = withContext(Dispatchers.IO) {
            val (raw, exif) = ColorGradeEngine.loadScaledBitmapAndExif(context, photo.uri, maxSide = 160)
            if (raw != null) applyPreviewExifOrientation(raw, exif) else null
        }
        thumbBitmap = loaded
    }

    DisposableEffect(photo.uri) {
        onDispose {
            thumbBitmap?.takeIf { !it.isRecycled }?.recycle()
            thumbBitmap = null
        }
    }

    Surface(
        color = Color(0xDD111217),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
            .border(1.dp, Color(0x88FFB300), RoundedCornerShape(16.dp))
            .clickable(onClick = onOpenSheet)
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .padding(start = 6.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF1F2028)),
                contentAlignment = Alignment.Center
            ) {
                val bmp = thumbBitmap
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Captured photo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = "IMG",
                        color = Color(0xFFFFB300),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 9.sp
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(modifier = Modifier.padding(end = 6.dp)) {
                Text(
                    text = "FRAME & SHARE",
                    color = Color(0xFFFFB300),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp
                )
                Text(
                    text = "${photo.sizeKb} KB",
                    color = Color(0xFFD0D0DA),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.sp
                )
            }

            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "✕",
                    color = Color(0xFF9C9CA8),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
fun PostCaptureFrameSheet(
    initialPhoto: SavedPhoto?,
    initialStyle: FrameExportStyle = FrameExportStyle.OFF,
    onExported: (SavedPhoto) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var recentPhotos by remember {
        mutableStateOf(listOfNotNull(initialPhoto))
    }
    var selectedPhoto by remember(initialPhoto?.uri) {
        mutableStateOf(initialPhoto)
    }
    var selectedStyle by remember(initialPhoto?.uri) {
        mutableStateOf(initialStyle)
    }

    var basePreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var activeExif by remember { mutableStateOf<ExifInterface?>(null) }
    var composedPreviewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var resolvedLookName by remember { mutableStateOf("NATURAL") }
    var exifSummary by remember { mutableStateOf("") }
    var isRenderingPreview by remember { mutableStateOf(false) }
    var isExporting by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }

    val exportedByStyle = remember(selectedPhoto?.uri) {
        mutableStateMapOf<FrameExportStyle, SavedPhoto>()
    }

    BackHandler(enabled = !isExporting) { onClose() }

    // Load recent DCIM/CineFrame photos (supports opening sheet directly from Gallery button)
    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            MediaStoreSaver.queryRecentPhotos(context, limit = 16)
        }
        val merged = buildList {
            if (initialPhoto != null) add(initialPhoto)
            for (p in loaded) {
                if (none { it.uri == p.uri }) add(p)
            }
        }
        recentPhotos = merged
        if (selectedPhoto == null && merged.isNotEmpty()) {
            selectedPhoto = merged.first()
        }
    }

    // Load base scaled preview & EXIF for currently picked photo
    LaunchedEffect(selectedPhoto?.uri) {
        val target = selectedPhoto ?: return@LaunchedEffect
        isRenderingPreview = true
        statusText = null

        val oldComposed = composedPreviewBitmap
        val oldBase = basePreviewBitmap
        composedPreviewBitmap = null
        basePreviewBitmap = null
        if (oldComposed != null && oldComposed !== oldBase && !oldComposed.isRecycled) {
            oldComposed.recycle()
        }
        if (oldBase != null && !oldBase.isRecycled) {
            oldBase.recycle()
        }

        val (bmp, exif) = withContext(Dispatchers.IO) {
            ColorGradeEngine.loadScaledBitmapAndExif(context, target.uri, maxSide = 1080)
        }
        val look = ColorGradeEngine.resolveLookLabel(exif, target.lookName)
        basePreviewBitmap = bmp
        activeExif = exif
        resolvedLookName = look
        exifSummary = InstaFrameComposer.buildExifTelemetry(exif)
        isRenderingPreview = false
    }

    // Recompose live preview when style or base image changes (never crops photo)
    LaunchedEffect(basePreviewBitmap, activeExif, selectedStyle, resolvedLookName) {
        val base = basePreviewBitmap ?: return@LaunchedEffect
        if (base.isRecycled) return@LaunchedEffect

        isRenderingPreview = true
        val previous = composedPreviewBitmap
        val nextPreview = withContext(Dispatchers.IO) {
            if (selectedStyle == FrameExportStyle.OFF) {
                applyPreviewExifOrientation(base, activeExif, recycleSource = false)
            } else {
                InstaFrameComposer.compose(base, activeExif, selectedStyle, resolvedLookName)
            }
        }
        composedPreviewBitmap = nextPreview
        if (previous != null && previous !== base && previous !== nextPreview && !previous.isRecycled) {
            previous.recycle()
        }
        isRenderingPreview = false
    }

    DisposableEffect(Unit) {
        onDispose {
            val comp = composedPreviewBitmap
            val base = basePreviewBitmap
            if (comp != null && comp !== base && !comp.isRecycled) comp.recycle()
            if (base != null && !base.isRecycled) base.recycle()
            composedPreviewBitmap = null
            basePreviewBitmap = null
        }
    }

    fun exportSelectedStyle(onReady: ((SavedPhoto) -> Unit)? = null) {
        val target = selectedPhoto ?: return
        if (isExporting) return
        scope.launch {
            isExporting = true
            statusText = "Exporting ${selectedStyleLabel(selectedStyle)}..."
            try {
                val exported = withContext(Dispatchers.IO) {
                    ColorGradeEngine.exportFramedCopy(
                        context = context,
                        sourceUri = target.uri,
                        style = selectedStyle,
                        lookNameOverride = resolvedLookName
                    )
                }
                exportedByStyle[selectedStyle] = exported
                statusText = "Saved NEW copy: ${exported.fileName} (${exported.sizeKb} KB)"
                onExported(exported)
                onReady?.invoke(exported)
            } catch (e: Exception) {
                statusText = "Export failed: ${e.message}"
                Toast.makeText(context, statusText, Toast.LENGTH_SHORT).show()
            } finally {
                isExporting = false
            }
        }
    }

    fun launchSafeShare(photoUri: Uri) {
        val safeUri = MediaStoreSaver.toSafeShareUri(context, photoUri)
        if (safeUri.scheme != ContentResolver.SCHEME_CONTENT) {
            Toast.makeText(context, "Unsafe URI scheme blocked", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "image/jpeg"
            putExtra(Intent.EXTRA_STREAM, safeUri)
            clipData = ClipData.newRawUri("CineFrame", safeUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(Intent.createChooser(intent, "Share CineFrame Photo"))
        } catch (_: Exception) {
            Toast.makeText(context, "No share target available", Toast.LENGTH_SHORT).show()
        }
    }

    fun openExternalViewer(photoUri: Uri) {
        val safeUri = MediaStoreSaver.toSafeShareUri(context, photoUri)
        if (safeUri.scheme != ContentResolver.SCHEME_CONTENT) {
            Toast.makeText(context, "Unsafe URI scheme blocked", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(safeUri, "image/jpeg")
            clipData = ClipData.newRawUri("CineFrame", safeUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(context, "Saved in DCIM/CineFrame", Toast.LENGTH_SHORT).show()
        }
    }

    Surface(
        color = Color(0xF50B0B0F),
        modifier = Modifier
            .fillMaxSize()
            .clickable(enabled = false) {}
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            // Top bar: Title + View Gallery + Close (48dp touch targets)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "FRAME & EXPORT",
                        color = Color.White,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Text(
                        text = selectedPhoto?.fileName ?: "DCIM/CineFrame",
                        color = Color(0xFF9C9CA8),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val activeUri = exportedByStyle[selectedStyle]?.uri ?: selectedPhoto?.uri
                    Surface(
                        color = Color(0xFF1C1C24),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .border(1.dp, Color(0x44FFFFFF), RoundedCornerShape(12.dp))
                            .clickable(enabled = activeUri != null && !isExporting) {
                                activeUri?.let { openExternalViewer(it) }
                            }
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "GALLERY",
                                color = Color(0xFFFFB300),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Surface(
                        color = Color(0xFF23232C),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clickable(enabled = !isExporting, onClick = onClose)
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "DONE",
                                color = Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }

            // Recent DCIM/CineFrame selector strip when browsing multiple shots
            if (recentPhotos.size > 1) {
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(recentPhotos, key = { it.uri.toString() }) { item ->
                        val picked = selectedPhoto?.uri == item.uri
                        Surface(
                            color = if (picked) Color(0xFFFFB300) else Color(0xFF181820),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .border(
                                    1.dp,
                                    if (picked) Color(0xFFFFB300) else Color(0x33FFFFFF),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable(enabled = !isExporting) {
                                    selectedPhoto = item
                                }
                        ) {
                            Box(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = item.fileName.removePrefix("CF_").removeSuffix(".jpg"),
                                    color = if (picked) Color.Black else Color(0xFFD0D0DA),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }
            }

            // Full-fit Preview Area (never surprises with a crop)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 10.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF060608))
                    .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                val preview = composedPreviewBitmap
                if (preview != null && !preview.isRecycled) {
                    Image(
                        bitmap = preview.asImageBitmap(),
                        contentDescription = "Frame preview",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp)
                    )
                } else if (selectedPhoto == null) {
                    Text(
                        text = "No photos in DCIM/CineFrame yet",
                        color = Color(0xFF9C9CA8),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }

                if (isRenderingPreview || isExporting) {
                    Surface(
                        color = Color(0xCC0D0D12),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(14.dp)
                                .size(28.dp),
                            color = Color(0xFFFFB300),
                            strokeWidth = 2.5.dp
                        )
                    }
                }
            }

            // EXIF & Export Status
            val metaLine = buildString {
                append("LOOK: ${resolvedLookName.uppercase(Locale.US)}")
                if (exifSummary.isNotEmpty()) append("  •  $exifSummary")
            }
            Text(
                text = metaLine,
                color = Color(0xFFB0B0BC),
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            if (statusText != null) {
                Text(
                    text = statusText!!,
                    color = Color(0xFF4ADE80),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 6.dp)
                )
            }

            // Four Frame Style Options: Original, White 4:5, Dark 4:5, 9:16 Story (48dp+ touch targets)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val options = listOf(
                    FrameExportStyle.OFF to "ORIGINAL",
                    FrameExportStyle.WHITE_4_5 to "WHITE 4:5",
                    FrameExportStyle.DARK_4_5 to "DARK 4:5",
                    FrameExportStyle.STORY_9_16 to "9:16 STORY"
                )
                for ((style, label) in options) {
                    val active = selectedStyle == style
                    Surface(
                        color = if (active) Color(0xFFFFB300) else Color(0xFF1A1A22),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .border(
                                1.dp,
                                if (active) Color(0xFFFFB300) else Color(0x33FFFFFF),
                                RoundedCornerShape(12.dp)
                            )
                            .clickable(enabled = !isExporting) {
                                selectedStyle = style
                            }
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = label,
                                color = if (active) Color.Black else Color.White,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }

            // Export New File + Safe content:// Share Actions (48dp+ touch targets)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { exportSelectedStyle() },
                    enabled = selectedPhoto != null && !isExporting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = if (selectedStyle == FrameExportStyle.OFF) "SAVE COPY" else "EXPORT NEW",
                        color = Color(0xFFFFB300),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }

                Button(
                    onClick = {
                        val target = selectedPhoto ?: return@Button
                        val existing = exportedByStyle[selectedStyle]
                        if (selectedStyle == FrameExportStyle.OFF) {
                            launchSafeShare(existing?.uri ?: target.uri)
                        } else if (existing != null) {
                            launchSafeShare(existing.uri)
                        } else {
                            exportSelectedStyle { newlyExported ->
                                launchSafeShare(newlyExported.uri)
                            }
                        }
                    },
                    enabled = selectedPhoto != null && !isExporting,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF4ADE80),
                        contentColor = Color.Black
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "SHARE",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
        }
    }
}

private fun selectedStyleLabel(style: FrameExportStyle): String = when (style) {
    FrameExportStyle.OFF -> "Original"
    FrameExportStyle.WHITE_4_5 -> "White 4:5"
    FrameExportStyle.DARK_4_5 -> "Dark 4:5"
    FrameExportStyle.STORY_9_16 -> "9:16 Story"
}

private fun applyPreviewExifOrientation(
    src: Bitmap,
    exif: ExifInterface?,
    recycleSource: Boolean = true
): Bitmap {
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
    val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
    if (recycleSource && rotated !== src && !src.isRecycled) {
        src.recycle()
    }
    return rotated
}
