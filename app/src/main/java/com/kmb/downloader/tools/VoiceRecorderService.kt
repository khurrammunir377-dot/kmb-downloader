package com.kmb.downloader.tools

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kmb.downloader.MainActivity
import com.kmb.downloader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class VoiceRecorderUiState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val elapsedSeconds: Long = 0L,
    val statusText: String = "Ready — keeps recording even when screen is locked",
    val lastSavedPath: String? = null,
    val error: String? = null
)

object VoiceRecorderManager {
    private val _state = MutableStateFlow(VoiceRecorderUiState())
    val state: StateFlow<VoiceRecorderUiState> = _state.asStateFlow()

    internal fun update(transform: (VoiceRecorderUiState) -> VoiceRecorderUiState) {
        _state.value = transform(_state.value)
    }

    fun clearError() {
        update { it.copy(error = null) }
    }
}

class VoiceRecorderService : Service() {

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var timerJob: Job? = null

    private var mediaRecorder: MediaRecorder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var outputFile: File? = null
    private var isPausedFlag = false
    private var elapsedSeconds = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    VoiceRecorderManager.update { it.copy(error = "Microphone permission is required.") }
                    stopSelf()
                    return START_NOT_STICKY
                }
                val notif = buildNotification("Recording audio… 00:00", isPaused = false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIF_ID, notif)
                }
                startRecording()
            }
            ACTION_PAUSE_RESUME -> togglePauseResume()
            ACTION_STOP -> stopRecordingAndSave()
        }
        return START_NOT_STICKY
    }

    private fun startRecording() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KmbDownloader::VoiceRecorderWakeLock").apply {
                acquire(4 * 60 * 60 * 1000L) // max 4 hours safety timeout
            }

            val dir = File(cacheDir, "voice_rec").apply { mkdirs() }
            val file = File(dir, "KMB_Voice_${System.currentTimeMillis()}.m4a")
            outputFile = file

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(44100)
                setAudioEncodingBitRate(128_000)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder

            elapsedSeconds = 0L
            isPausedFlag = false
            VoiceRecorderManager.update {
                it.copy(
                    isRecording = true,
                    isPaused = false,
                    elapsedSeconds = 0L,
                    statusText = "Recording… (safe to lock screen)",
                    error = null
                )
            }

            timerJob?.cancel()
            timerJob = scope.launch {
                while (isActive) {
                    delay(1000)
                    if (!isPausedFlag) {
                        elapsedSeconds++
                        val formatted = ScreenRecorderService.formatDuration(elapsedSeconds)
                        VoiceRecorderManager.update {
                            it.copy(elapsedSeconds = elapsedSeconds, statusText = "Recording… $formatted")
                        }
                        updateNotification("Recording audio… $formatted", isPaused = false)
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Voice recording start failed: ${e.message}", e)
            cleanup()
            VoiceRecorderManager.update {
                it.copy(isRecording = false, isPaused = false, error = "Voice recording failed: ${e.message}")
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun togglePauseResume() {
        try {
            if (isPausedFlag) {
                mediaRecorder?.resume()
                isPausedFlag = false
                val formatted = ScreenRecorderService.formatDuration(elapsedSeconds)
                VoiceRecorderManager.update { it.copy(isPaused = false, statusText = "Recording… $formatted") }
                updateNotification("Recording audio… $formatted", isPaused = false)
            } else {
                mediaRecorder?.pause()
                isPausedFlag = true
                val formatted = ScreenRecorderService.formatDuration(elapsedSeconds)
                VoiceRecorderManager.update { it.copy(isPaused = true, statusText = "Paused ($formatted)") }
                updateNotification("Paused ($formatted)", isPaused = true)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Pause/resume voice error: ${e.message}")
        }
    }

    private fun stopRecordingAndSave() {
        timerJob?.cancel()
        val file = outputFile
        outputFile = null

        scope.launch {
            cleanup()
            val savedPath = if (file != null && file.exists() && file.length() > 0L) {
                saveAudioToPublicStorage(file).also {
                    try { file.delete() } catch (_: Throwable) {}
                }
            } else null

            VoiceRecorderManager.update {
                it.copy(
                    isRecording = false,
                    isPaused = false,
                    statusText = if (savedPath != null) "✓ Saved to Music/KMB Downloader!" else "Save failed",
                    lastSavedPath = savedPath,
                    error = if (savedPath == null) "Recording could not be saved" else null
                )
            }

            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(
                NOTIF_DONE_ID,
                NotificationCompat.Builder(this@VoiceRecorderService, CHANNEL_ID)
                    .setContentTitle("Voice Recording Saved")
                    .setContentText("Saved to Music/KMB Downloader")
                    .setSmallIcon(R.drawable.ic_notification)
                    .setAutoCancel(true)
                    .build()
            )
            stopSelf()
        }
    }

    private fun saveAudioToPublicStorage(sourceFile: File): String? {
        val filename = "KMB_Voice_${System.currentTimeMillis()}.m4a"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Audio.Media.DISPLAY_NAME, filename)
                    put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                    put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/KMB Downloader")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                    ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Audio.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                uri.toString()
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "KMB Downloader").apply { mkdirs() }
                val dest = File(dir, filename)
                FileInputStream(sourceFile).use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                MediaScannerConnection.scanFile(this, arrayOf(dest.absolutePath), arrayOf("audio/mp4"), null)
                dest.absolutePath
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving voice recording: ${e.message}", e)
            null
        }
    }

    private fun cleanup() {
        try { mediaRecorder?.stop() } catch (_: Throwable) {}
        try { mediaRecorder?.release() } catch (_: Throwable) {}
        mediaRecorder = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {}
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Voice Recorder", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String, isPaused: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this, 1, Intent(this, VoiceRecorderService::class.java).apply { action = ACTION_PAUSE_RESUME },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, VoiceRecorderService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("KMB Voice Recorder")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, if (isPaused) "Resume" else "Pause", pauseIntent)
            .addAction(0, "Stop & Save", stopIntent)
            .build()
    }

    private fun updateNotification(text: String, isPaused: Boolean) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text, isPaused))
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        timerJob?.cancel()
        cleanup()
        if (VoiceRecorderManager.state.value.isRecording) {
            VoiceRecorderManager.update {
                it.copy(isRecording = false, isPaused = false, statusText = "Ready — keeps recording even when screen is locked")
            }
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "VoiceRecorderService"
        const val CHANNEL_ID = "kmb_voice_recorder"
        private const val NOTIF_ID = 3101
        private const val NOTIF_DONE_ID = 3102

        const val ACTION_START = "com.kmb.downloader.VOICE_REC_START"
        const val ACTION_PAUSE_RESUME = "com.kmb.downloader.VOICE_REC_PAUSE"
        const val ACTION_STOP = "com.kmb.downloader.VOICE_REC_STOP"
    }
}
