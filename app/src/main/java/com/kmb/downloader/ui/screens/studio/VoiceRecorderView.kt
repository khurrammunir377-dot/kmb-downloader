package com.kmb.downloader.ui.screens.studio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.kmb.downloader.tools.ScreenRecorderService
import com.kmb.downloader.tools.VoiceRecorderManager
import com.kmb.downloader.tools.VoiceRecorderService
import com.kmb.downloader.ui.theme.KmbPrimary
import com.kmb.downloader.ui.theme.KmbSecondary
import kotlinx.coroutines.launch

@Composable
fun VoiceRecorderView(snackbarHostState: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by VoiceRecorderManager.state.collectAsState()
    var recentRecordings by remember { mutableStateOf<List<RecentRecordingItem>>(emptyList()) }

    LaunchedEffect(uiState.lastSavedPath, uiState.isRecording) {
        if (!uiState.isRecording) {
            recentRecordings = loadRecentRecordings(context, isVideo = false, namePrefix = "KMB_Voice_")
        }
    }

    LaunchedEffect(uiState.error) {
        uiState.error?.let {
            snackbarHostState.showSnackbar(it)
            VoiceRecorderManager.clearError()
        }
    }

    fun startServiceNow() {
        val intent = Intent(context, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
        Toast.makeText(context, "Voice recording started! Safe to lock phone.", Toast.LENGTH_SHORT).show()
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startServiceNow()
        } else {
            Toast.makeText(context, "Microphone permission is required to record voice.", Toast.LENGTH_SHORT).show()
        }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            startServiceNow()
        }
    }

    fun startFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startServiceNow()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        1.dp,
                        if (uiState.isRecording) Color(0xFF10B981).copy(alpha = 0.7f) else KmbPrimary.copy(alpha = 0.35f),
                        RoundedCornerShape(18.dp)
                    ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A192F).copy(alpha = 0.85f)),
                shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier.padding(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    if (uiState.isRecording) listOf(Color(0xFF10B981), Color(0xFF06B6D4))
                                    else listOf(KmbPrimary, KmbSecondary)
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(36.dp)
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = if (uiState.isRecording) ScreenRecorderService.formatDuration(uiState.elapsedSeconds)
                        else uiState.statusText,
                        fontSize = if (uiState.isRecording) 32.sp else 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(16.dp))

                    if (uiState.isRecording) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    context.startService(
                                        Intent(context, VoiceRecorderService::class.java).apply {
                                            action = VoiceRecorderService.ACTION_PAUSE_RESUME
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
                                        Intent(context, VoiceRecorderService::class.java).apply {
                                            action = VoiceRecorderService.ACTION_STOP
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
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = KmbPrimary),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Mic, null, tint = Color(0xFF030A16))
                            Spacer(Modifier.width(6.dp))
                            Text("Start Voice Recording", fontWeight = FontWeight.Bold, color = Color(0xFF030A16))
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0E223D).copy(alpha = 0.7f)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Lock, null, tint = KmbPrimary, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Lock-Screen & Background Ready", fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = Color.White)
                    }
                    Text(
                        "• Continues recording cleanly even when you switch apps or lock your phone screen.\n" +
                        "• Pause, Resume, or Stop directly from your lock-screen notification.\n" +
                        "• Saves crisp AAC (.m4a) audio to Music/KMB Downloader.",
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.75f),
                        lineHeight = 18.sp
                    )
                }
            }
        }

        item {
            RecentRecordingsCard(
                title = "Recent Voice Recordings",
                items = recentRecordings,
                onRefresh = {
                    scope.launch {
                        recentRecordings = loadRecentRecordings(context, isVideo = false, namePrefix = "KMB_Voice_")
                    }
                }
            )
        }
    }
}
