package com.kmb.downloader.ui.screens.studio

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.kmb.downloader.tools.*
import com.kmb.downloader.ui.theme.KmbPrimary
import com.kmb.downloader.ui.theme.KmbSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

enum class StudioTool {
    BG_REMOVER,
    PHOTO_OCR,
    VIDEO_TO_TEXT,
    VIDEO_CLIPPER,
    VIDEO_DELOGO,
    VIDEO_TEXT_REMOVER,
    MEDIA_ENHANCER,
    TEXT_ERASER,
    AUDIO_STUDIO,
    MEDIA_TRIMMER,
    SHORTS_REFRAME,
    SCREEN_RECORDER,
    VOICE_RECORDER
}

data class StudioItem(
    val tool: StudioTool,
    val title: String,
    val tag: String,
    val desc: String,
    val icon: ImageVector,
    val gradient: List<Color>
)

suspend fun loadBitmapFromUri(context: Context, uri: Uri, maxDim: Int = 2048): Bitmap? = withContext(Dispatchers.IO) {
    try {
        var rotationDegrees = 0f
        try {
            context.contentResolver.openInputStream(uri)?.use { exifStream ->
                val exif = android.media.ExifInterface(exifStream)
                rotationDegrees = when (
                    exif.getAttributeInt(
                        android.media.ExifInterface.TAG_ORIENTATION,
                        android.media.ExifInterface.ORIENTATION_NORMAL
                    )
                ) {
                    android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            }
        } catch (_: Throwable) {}

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { boundsStream ->
            BitmapFactory.decodeStream(boundsStream, null, boundsOpts)
        }
        val origW = boundsOpts.outWidth
        val origH = boundsOpts.outHeight
        if (origW <= 0 || origH <= 0) return@withContext null

        var inSampleSize = 1
        while (origW / inSampleSize > maxDim || origH / inSampleSize > maxDim) {
            inSampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            this.inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return@withContext null

        if (rotationDegrees != 0f) {
            val matrix = android.graphics.Matrix().apply { postRotate(rotationDegrees) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (rotated != decoded) decoded.recycle()
            rotated
        } else {
            decoded
        }
    } catch (_: Throwable) {
        null
    }
}

fun getPathFromUri(context: Context, uri: Uri): String? {
    if (uri.scheme == "file") return uri.path
    val proj = arrayOf(android.provider.MediaStore.MediaColumns.DATA)
    try {
        context.contentResolver.query(uri, proj, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(android.provider.MediaStore.MediaColumns.DATA)
                if (idx != -1) {
                    val path = cursor.getString(idx)
                    if (!path.isNullOrBlank()) {
                        val f = File(path)
                        if (f.exists() && f.canRead() && f.length() > 0L) return path
                    }
                }
            }
        }
    } catch (_: Throwable) {}

    return try {
        val temp = File(context.cacheDir, "temp_media_${System.currentTimeMillis()}.mp4")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(temp).use { output ->
                input.copyTo(output)
            }
        }
        temp.absolutePath
    } catch (_: Throwable) {
        null
    }
}

data class RecentRecordingItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String
)

suspend fun loadRecentRecordings(
    context: Context,
    isVideo: Boolean,
    namePrefix: String
): List<RecentRecordingItem> = withContext(Dispatchers.IO) {
    val results = mutableListOf<RecentRecordingItem>()
    val mime = if (isVideo) "video/mp4" else "audio/mp4"
    try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            val collection = if (isVideo) {
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
            val proj = arrayOf(
                android.provider.MediaStore.MediaColumns._ID,
                android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                android.provider.MediaStore.MediaColumns.SIZE
            )
            val sel = "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("$namePrefix%")
            val sort = "${android.provider.MediaStore.MediaColumns.DATE_ADDED} DESC"
            context.contentResolver.query(collection, proj, sel, args, sort)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(android.provider.MediaStore.MediaColumns.SIZE)
                while (cursor.moveToNext() && results.size < 10) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: continue
                    val size = cursor.getLong(sizeCol)
                    val itemUri = android.content.ContentUris.withAppendedId(collection, id)
                    results.add(RecentRecordingItem(itemUri, name, size, mime))
                }
            }
        } else {
            val dir = File(
                android.os.Environment.getExternalStoragePublicDirectory(
                    if (isVideo) android.os.Environment.DIRECTORY_MOVIES else android.os.Environment.DIRECTORY_MUSIC
                ),
                "KMB Downloader"
            )
            dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(namePrefix) }
                ?.sortedByDescending { it.lastModified() }
                ?.take(10)
                ?.forEach { file ->
                    results.add(RecentRecordingItem(Uri.fromFile(file), file.name, file.length(), mime))
                }
        }
    } catch (_: Throwable) {}
    results
}

private fun toShareableUri(context: Context, uri: Uri): Uri {
    if (uri.scheme == "file") {
        val f = File(uri.path ?: return uri)
        return androidx.core.content.FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            f
        )
    }
    return uri
}

fun playRecording(context: Context, item: RecentRecordingItem) {
    try {
        val viewUri = toShareableUri(context, item.uri)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(viewUri, item.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Play Recording"))
    } catch (_: Throwable) {
        Toast.makeText(context, "No player found for this file", Toast.LENGTH_SHORT).show()
    }
}

fun shareRecording(context: Context, item: RecentRecordingItem) {
    try {
        val shareUri = toShareableUri(context, item.uri)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = item.mimeType
            putExtra(Intent.EXTRA_STREAM, shareUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share Recording"))
    } catch (_: Throwable) {
        Toast.makeText(context, "Unable to share recording", Toast.LENGTH_SHORT).show()
    }
}

@Composable
fun RecentRecordingsCard(
    title: String,
    items: List<RecentRecordingItem>,
    onRefresh: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0E223D).copy(alpha = 0.7f)),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                IconButton(onClick = onRefresh, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = KmbPrimary, modifier = Modifier.size(18.dp))
                }
            }
            if (items.isEmpty()) {
                Text(
                    "No recordings yet. Your saved clips will appear here.",
                    fontSize = 12.sp,
                    color = Color.White.copy(alpha = 0.6f)
                )
            } else {
                items.forEach { rec ->
                    val sizeMb = String.format(java.util.Locale.US, "%.1f MB", rec.sizeBytes / (1024f * 1024f))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF071426))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rec.name, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(sizeMb, fontSize = 11.sp, color = KmbSecondary)
                        }
                        IconButton(onClick = { playRecording(context, rec) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Play", tint = KmbPrimary, modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { shareRecording(context, rec) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Default.Share, contentDescription = "Share", tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}
