package com.kmb.downloader.ui.screens.studio

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import kotlinx.coroutines.launch
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.kmb.downloader.tools.CropRect
import com.kmb.downloader.tools.ScreenAudioMode
import com.kmb.downloader.tools.ScreenRecorderManager
import com.kmb.downloader.tools.ScreenRecorderService
import com.kmb.downloader.ui.theme.KmbPrimary
import com.kmb.downloader.ui.theme.KmbSecondary
import kotlin.math.roundToInt

@Composable
fun ScreenRecorderView(snackbarHostState: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by ScreenRecorderManager.state.collectAsState()
    var recentRecordings by remember { mutableStateOf<List<RecentRecordingItem>>(emptyList()) }

    LaunchedEffect(uiState.lastSavedPath, uiState.isProcessing) {
        if (!uiState.isProcessing) {
            recentRecordings = loadRecentRecordings(context, isVideo = true, namePrefix = "KMB_Screen_")
        }
    }

    var isFullScreen by remember { mutableStateOf(true) }
    var audioMode by remember { mutableStateOf(ScreenAudioMode.MICROPHONE) }
    var quality by remember { mutableStateOf("720p") }
    var showFloating by remember { mutableStateOf(true) }

    // Normalized crop box [0..1]
    var cropLeft by remember { mutableFloatStateOf(0.10f) }
    var cropTop by remember { mutableFloatStateOf(0.20f) }
    var cropRight by remember { mutableFloatStateOf(0.90f) }
    var cropBottom by remember { mutableFloatStateOf(0.75f) }

    LaunchedEffect(uiState.error) {
        uiState.error?.let {
            snackbarHostState.showSnackbar(it)
            ScreenRecorderManager.clearError()
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val crop = if (isFullScreen) CropRect() else CropRect(cropLeft, cropTop, cropRight, cropBottom)
            val svcIntent = Intent(context, ScreenRecorderService::class.java).apply {
                action = ScreenRecorderService.ACTION_START
                putExtra(ScreenRecorderService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(ScreenRecorderService.EXTRA_RESULT_DATA, res.data)
                putExtra(ScreenRecorderService.EXTRA_AUDIO_MODE, audioMode.name)
                putExtra(ScreenRecorderService.EXTRA_QUALITY, quality)
                putExtra(ScreenRecorderService.EXTRA_SHOW_FLOATING, showFloating)
                putExtra(ScreenRecorderService.EXTRA_CROP_LEFT, crop.leftFrac)
                putExtra(ScreenRecorderService.EXTRA_CROP_TOP, crop.topFrac)
                putExtra(ScreenRecorderService.EXTRA_CROP_RIGHT, crop.rightFrac)
                putExtra(ScreenRecorderService.EXTRA_CROP_BOTTOM, crop.bottomFrac)
            }
            ContextCompat.startForegroundService(context, svcIntent)
            Toast.makeText(context, "Screen recording started!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(context, "Screen capture permission cancelled", Toast.LENGTH_SHORT).show()
        }
    }

    fun launchCaptureConsent() {
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCaptureConsent()
        } else {
            Toast.makeText(context, "Microphone permission denied. Switched to No Audio.", Toast.LENGTH_SHORT).show()
            audioMode = ScreenAudioMode.NONE
            launchCaptureConsent()
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        val needsMic = audioMode == ScreenAudioMode.MICROPHONE || audioMode == ScreenAudioMode.INTERNAL_AND_MIC
        if (needsMic && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchCaptureConsent()
        }
    }

    fun startFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val needsMic = audioMode == ScreenAudioMode.MICROPHONE || audioMode == ScreenAudioMode.INTERNAL_AND_MIC
        if (needsMic && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        launchCaptureConsent()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Status / Control Card
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        if (uiState.isRecording) Color(0xFFF43F5E).copy(alpha = 0.7f) else KmbPrimary.copy(alpha = 0.35f),
                        RoundedCornerShape(18.dp)
                    ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A192F).copy(alpha = 0.85f)),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    if (uiState.isRecording) listOf(Color(0xFFF43F5E), Color(0xFFFB7185))
                                    else listOf(KmbPrimary, KmbSecondary)
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (uiState.isRecording) Icons.Default.FiberManualRecord else Icons.Default.Videocam,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = if (uiState.isRecording) ScreenRecorderService.formatDuration(uiState.elapsedSeconds)
                        else uiState.statusText,
                        fontSize = if (uiState.isRecording) 28.sp else 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )
                    if (uiState.isProcessing) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = KmbPrimary)
                    }
                    Spacer(Modifier.height(14.dp))

                    if (uiState.isRecording) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    context.startService(
                                        Intent(context, ScreenRecorderService::class.java).apply {
                                            action = ScreenRecorderService.ACTION_PAUSE_RESUME
                                        }
                                    )
                                },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(if (uiState.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause, null)
                                Spacer(Modifier.width(6.dp))
                                Text(if (uiState.isPaused) "Resume" else "Pause")
                            }
                            Button(
                                onClick = {
                                    context.startService(
                                        Intent(context, ScreenRecorderService::class.java).apply {
                                            action = ScreenRecorderService.ACTION_STOP
                                        }
                                    )
                                },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF43F5E)),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.Stop, null)
                                Spacer(Modifier.width(6.dp))
                                Text("Stop & Save", fontWeight = FontWeight.Bold)
                            }
                        }
                    } else {
                        Button(
                            onClick = { startFlow() },
                            enabled = !uiState.isProcessing,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = KmbPrimary),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.PlayArrow, null, tint = Color(0xFF030A16))
                            Spacer(Modifier.width(6.dp))
                            Text("Start Screen Recording", fontWeight = FontWeight.Bold, color = Color(0xFF030A16))
                        }
                    }
                }
            }
        }

        // Capture Mode: Full Screen vs Select Area Only
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0E223D).copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Capture Area", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = isFullScreen,
                            onClick = { isFullScreen = true },
                            label = { Text("Full Screen") },
                            leadingIcon = { Icon(Icons.Default.Fullscreen, null, modifier = Modifier.size(18.dp)) },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = !isFullScreen,
                            onClick = { isFullScreen = false },
                            label = { Text("Select Area") },
                            leadingIcon = { Icon(Icons.Default.CropFree, null, modifier = Modifier.size(18.dp)) },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (!isFullScreen) {
                        Text(
                            "Drag the cyan frame or corner handle below to select the exact screen area to record:",
                            fontSize = 11.5.sp,
                            color = Color.White.copy(alpha = 0.7f)
                        )

                        ScreenAreaPreviewSelector(
                            left = cropLeft,
                            top = cropTop,
                            right = cropRight,
                            bottom = cropBottom,
                            onChanged = { l, t, r, b ->
                                cropLeft = l; cropTop = t; cropRight = r; cropBottom = b
                            }
                        )

                        OutlinedButton(
                            onClick = {
                                if (!Settings.canDrawOverlays(context)) {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    context.startActivity(intent)
                                    Toast.makeText(context, "Allow 'Display over other apps' to pick area on top of any app", Toast.LENGTH_LONG).show()
                                } else {
                                    showOnScreenAreaPicker(context, cropLeft, cropTop, cropRight, cropBottom) { l, t, r, b ->
                                        cropLeft = l; cropTop = t; cropRight = r; cropBottom = b
                                        Toast.makeText(context, "Screen area updated!", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.OpenInNew, null, modifier = Modifier.size(16.dp), tint = KmbPrimary)
                            Spacer(Modifier.width(6.dp))
                            Text("Pick Area Over Other Apps", color = KmbPrimary, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Audio Options
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0E223D).copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Audio Source", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                    ScreenAudioMode.entries.forEach { mode ->
                        val supported = (mode != ScreenAudioMode.INTERNAL && mode != ScreenAudioMode.INTERNAL_AND_MIC) ||
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable(enabled = supported) { audioMode = mode }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = audioMode == mode,
                                onClick = if (supported) ({ audioMode = mode }) else null,
                                enabled = supported
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (supported) mode.label else "${mode.label} (Requires Android 10+)",
                                fontSize = 13.sp,
                                color = if (supported) Color.White else Color.Gray
                            )
                        }
                    }
                }
            }
        }

        // Video Quality & Floating Controls
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0E223D).copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Resolution & Controls", fontWeight = FontWeight.Bold, fontSize = 14.sp, color = Color.White)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = quality == "720p",
                            onClick = { quality = "720p" },
                            label = { Text("720p HD (Fast)") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = quality == "1080p",
                            onClick = { quality = "1080p" },
                            label = { Text("1080p Full HD") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Floating Stop / Pause Bubble", fontSize = 13.sp, color = Color.White, fontWeight = FontWeight.Medium)
                            Text("Requires 'Display over other apps'", fontSize = 11.sp, color = Color.White.copy(alpha = 0.6f))
                        }
                        Switch(
                            checked = showFloating,
                            onCheckedChange = { enabled ->
                                if (enabled && !Settings.canDrawOverlays(context)) {
                                    context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                                    )
                                }
                                showFloating = enabled
                            }
                        )
                    }
                }
            }
        }

        item {
            RecentRecordingsCard(
                title = "Recent Screen Recordings",
                items = recentRecordings,
                onRefresh = {
                    scope.launch {
                        recentRecordings = loadRecentRecordings(context, isVideo = true, namePrefix = "KMB_Screen_")
                    }
                }
            )
        }
    }
}

@Composable
private fun ScreenAreaPreviewSelector(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    onChanged: (Float, Float, Float, Float) -> Unit
) {
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    val currentLeft by rememberUpdatedState(left)
    val currentTop by rememberUpdatedState(top)
    val currentRight by rememberUpdatedState(right)
    val currentBottom by rememberUpdatedState(bottom)

    Box(
        modifier = Modifier
            .width(180.dp)
            .height(300.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF040B16))
            .border(1.5.dp, Color.White.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
            .onSizeChanged { boxSize = it }
    ) {
        Text(
            "Phone Screen Preview",
            fontSize = 10.sp,
            color = Color.White.copy(alpha = 0.35f),
            modifier = Modifier.align(Alignment.Center)
        )

        val lPx = (left * boxSize.width).roundToInt()
        val tPx = (top * boxSize.height).roundToInt()
        val wPx = ((right - left) * boxSize.width).roundToInt().coerceAtLeast(40)
        val hPx = ((bottom - top) * boxSize.height).roundToInt().coerceAtLeast(40)

        Box(
            modifier = Modifier
                .offset { IntOffset(lPx, tPx) }
                .size(
                    width = with(androidx.compose.ui.platform.LocalDensity.current) { wPx.toDp() },
                    height = with(androidx.compose.ui.platform.LocalDensity.current) { hPx.toDp() }
                )
                .background(KmbPrimary.copy(alpha = 0.18f))
                .border(2.dp, KmbPrimary)
                .pointerInput(boxSize) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val dx = dragAmount.x / boxSize.width.coerceAtLeast(1)
                        val dy = dragAmount.y / boxSize.height.coerceAtLeast(1)
                        val w = currentRight - currentLeft
                        val h = currentBottom - currentTop
                        val nl = (currentLeft + dx).coerceIn(0f, 1f - w)
                        val nt = (currentTop + dy).coerceIn(0f, 1f - h)
                        onChanged(nl, nt, nl + w, nt + h)
                    }
                }
        ) {
            Text(
                "${((right - left) * 100).toInt()}% × ${((bottom - top) * 100).toInt()}%",
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                modifier = Modifier.align(Alignment.Center)
            )
            // Bottom-right resize handle
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(22.dp)
                    .background(KmbPrimary, RoundedCornerShape(topStart = 6.dp))
                    .pointerInput(boxSize) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            val dx = dragAmount.x / boxSize.width.coerceAtLeast(1)
                            val dy = dragAmount.y / boxSize.height.coerceAtLeast(1)
                            val nr = (currentRight + dx).coerceIn(currentLeft + 0.18f, 1f)
                            val nb = (currentBottom + dy).coerceIn(currentTop + 0.15f, 1f)
                            onChanged(currentLeft, currentTop, nr, nb)
                        }
                    }
            )
        }
    }
}

@SuppressLint("ClickableViewAccessibility")
private fun showOnScreenAreaPicker(
    context: Context,
    initLeft: Float,
    initTop: Float,
    initRight: Float,
    initBottom: Float,
    onConfirmed: (Float, Float, Float, Float) -> Unit
) {
    val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val dm = context.resources.displayMetrics
    val screenW = dm.widthPixels.toFloat().coerceAtLeast(1f)
    val screenH = dm.heightPixels.toFloat().coerceAtLeast(1f)

    val root = FrameLayout(context).apply {
        setBackgroundColor(android.graphics.Color.argb(110, 0, 0, 0))
    }

    var boxL = (initLeft * screenW).toInt()
    var boxT = (initTop * screenH).toInt()
    var boxW = ((initRight - initLeft) * screenW).toInt().coerceAtLeast(180)
    var boxH = ((initBottom - initTop) * screenH).toInt().coerceAtLeast(180)

    val selectionBox = FrameLayout(context).apply {
        background = GradientDrawable().apply {
            setColor(android.graphics.Color.argb(40, 0, 212, 255))
            setStroke((3 * dm.density).toInt(), android.graphics.Color.rgb(0, 212, 255))
        }
    }
    val boxParams = FrameLayout.LayoutParams(boxW, boxH).apply {
        leftMargin = boxL
        topMargin = boxT
    }

    var startRawX = 0f; var startRawY = 0f
    var origL = 0; var origT = 0
    selectionBox.setOnTouchListener { _, ev ->
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                startRawX = ev.rawX; startRawY = ev.rawY
                origL = boxL; origT = boxT
                true
            }
            MotionEvent.ACTION_MOVE -> {
                boxL = (origL + (ev.rawX - startRawX).toInt()).coerceIn(0, (screenW - boxW).toInt().coerceAtLeast(0))
                boxT = (origT + (ev.rawY - startRawY).toInt()).coerceIn(0, (screenH - boxH).toInt().coerceAtLeast(0))
                boxParams.leftMargin = boxL
                boxParams.topMargin = boxT
                selectionBox.layoutParams = boxParams
                true
            }
            else -> false
        }
    }

    val resizeHandle = View(context).apply {
        setBackgroundColor(android.graphics.Color.rgb(0, 212, 255))
    }
    val handleSize = (28 * dm.density).toInt()
    val handleParams = FrameLayout.LayoutParams(handleSize, handleSize, Gravity.BOTTOM or Gravity.END)
    var rStartX = 0f; var rStartY = 0f; var rOrigW = 0; var rOrigH = 0
    resizeHandle.setOnTouchListener { _, ev ->
        when (ev.action) {
            MotionEvent.ACTION_DOWN -> {
                rStartX = ev.rawX; rStartY = ev.rawY
                rOrigW = boxW; rOrigH = boxH
                true
            }
            MotionEvent.ACTION_MOVE -> {
                boxW = (rOrigW + (ev.rawX - rStartX).toInt()).coerceIn(160, (screenW - boxL).toInt().coerceAtLeast(160))
                boxH = (rOrigH + (ev.rawY - rStartY).toInt()).coerceIn(160, (screenH - boxT).toInt().coerceAtLeast(160))
                boxParams.width = boxW
                boxParams.height = boxH
                selectionBox.layoutParams = boxParams
                true
            }
            else -> false
        }
    }
    selectionBox.addView(resizeHandle, handleParams)
    root.addView(selectionBox, boxParams)

    val bar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(24, 16, 24, 16)
        background = GradientDrawable().apply {
            setColor(android.graphics.Color.argb(235, 10, 25, 47))
            cornerRadius = 24 * dm.density
        }
    }
    val confirmBtn = TextView(context).apply {
        text = "✓ Set Area"
        setTextColor(android.graphics.Color.rgb(0, 212, 255))
        textSize = 15f
        setPadding(24, 10, 24, 10)
        setOnClickListener {
            try { wm.removeView(root) } catch (_: Throwable) {}
            onConfirmed(
                (boxL / screenW).coerceIn(0f, 0.9f),
                (boxT / screenH).coerceIn(0f, 0.9f),
                ((boxL + boxW) / screenW).coerceIn(0.1f, 1f),
                ((boxT + boxH) / screenH).coerceIn(0.1f, 1f)
            )
        }
    }
    val cancelBtn = TextView(context).apply {
        text = "✕ Cancel"
        setTextColor(android.graphics.Color.WHITE)
        textSize = 15f
        setPadding(24, 10, 24, 10)
        setOnClickListener {
            try { wm.removeView(root) } catch (_: Throwable) {}
        }
    }
    bar.addView(confirmBtn)
    bar.addView(cancelBtn)
    root.addView(
        bar,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = (48 * dm.density).toInt() }
    )

    val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    } else {
        @Suppress("DEPRECATION")
        WindowManager.LayoutParams.TYPE_PHONE
    }
    val wmParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        type,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    )
    wm.addView(root, wmParams)
}
