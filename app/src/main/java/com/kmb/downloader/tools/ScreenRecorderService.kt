package com.kmb.downloader.tools

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcelable
import android.provider.MediaStore
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kmb.downloader.MainActivity
import com.kmb.downloader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.math.max
import kotlin.math.min

enum class ScreenAudioMode(val label: String) {
    NONE("No Audio (Silent)"),
    MICROPHONE("Microphone"),
    INTERNAL("Internal Audio (Android 10+)"),
    INTERNAL_AND_MIC("Internal + Mic (Android 10+)")
}

data class CropRect(
    val leftFrac: Float = 0f,
    val topFrac: Float = 0f,
    val rightFrac: Float = 1f,
    val bottomFrac: Float = 1f
) {
    val isFullScreen: Boolean
        get() = leftFrac <= 0.01f && topFrac <= 0.01f && rightFrac >= 0.99f && bottomFrac >= 0.99f
}

data class ScreenRecorderUiState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val isProcessing: Boolean = false,
    val elapsedSeconds: Long = 0L,
    val statusText: String = "Ready to record",
    val lastSavedPath: String? = null,
    val error: String? = null
)

object ScreenRecorderManager {
    private val _state = MutableStateFlow(ScreenRecorderUiState())
    val state: StateFlow<ScreenRecorderUiState> = _state.asStateFlow()

    internal fun update(transform: (ScreenRecorderUiState) -> ScreenRecorderUiState) {
        _state.value = transform(_state.value)
    }

    fun clearError() {
        update { it.copy(error = null) }
    }
}

class ScreenRecorderService : Service() {

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null

    private var internalAudioRecord: AudioRecord? = null
    private var micAudioRecord: AudioRecord? = null
    private var audioCaptureJob: Job? = null
    private var timerJob: Job? = null

    private var rawVideoFile: File? = null
    private var rawWavFile: File? = null

    private var videoWidth = 720
    private var videoHeight = 1280
    private var audioMode = ScreenAudioMode.MICROPHONE
    private var cropRect = CropRect()
    private var isPausedFlag = false
    private var elapsedSeconds = 0L

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var floatingTimerText: TextView? = null
    private var floatingPauseBtn: TextView? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            super.onStop()
            mainHandler.post { stopRecordingAndFinalize() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    ScreenRecorderManager.update { it.copy(error = "Screen capture permission was denied.") }
                    stopSelf()
                    return START_NOT_STICKY
                }

                val audioName = intent.getStringExtra(EXTRA_AUDIO_MODE) ?: ScreenAudioMode.MICROPHONE.name
                audioMode = runCatching { ScreenAudioMode.valueOf(audioName) }.getOrDefault(ScreenAudioMode.MICROPHONE)
                val quality = intent.getStringExtra(EXTRA_QUALITY) ?: "720p"
                val showFloating = intent.getBooleanExtra(EXTRA_SHOW_FLOATING, true)
                cropRect = CropRect(
                    leftFrac = intent.getFloatExtra(EXTRA_CROP_LEFT, 0f).coerceIn(0f, 0.9f),
                    topFrac = intent.getFloatExtra(EXTRA_CROP_TOP, 0f).coerceIn(0f, 0.9f),
                    rightFrac = intent.getFloatExtra(EXTRA_CROP_RIGHT, 1f).coerceIn(0.1f, 1f),
                    bottomFrac = intent.getFloatExtra(EXTRA_CROP_BOTTOM, 1f).coerceIn(0.1f, 1f)
                )

                startForegroundForCapture(buildNotification("Recording screen… 00:00", isPaused = false))
                startRecording(resultCode, resultData, quality, showFloating)
            }
            ACTION_PAUSE_RESUME -> togglePauseResume()
            ACTION_STOP -> stopRecordingAndFinalize()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundForCapture(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            val needsMic = audioMode == ScreenAudioMode.MICROPHONE || audioMode == ScreenAudioMode.INTERNAL_AND_MIC
            val hasMicPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (needsMic || audioMode == ScreenAudioMode.INTERNAL) && hasMicPerm) {
                fgType = fgType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIF_ID, notification, fgType)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecording(resultCode: Int, resultData: Intent, quality: String, showFloating: Boolean) {
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mgr.getMediaProjection(resultCode, resultData)?.apply {
                registerCallback(projectionCallback, mainHandler)
            } ?: throw IllegalStateException("Unable to obtain MediaProjection")

            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)

            val screenW = metrics.widthPixels.coerceAtLeast(480)
            val screenH = metrics.heightPixels.coerceAtLeast(640)
            val targetShortSide = if (quality == "1080p") 1080 else 720
            val scale = min(1f, targetShortSide.toFloat() / min(screenW, screenH).toFloat())

            // Ensure even dimensions required by H.264 hardware encoders
            videoWidth = ((screenW * scale).toInt() and 1.inv()).coerceAtLeast(480)
            videoHeight = ((screenH * scale).toInt() and 1.inv()).coerceAtLeast(640)

            val outDir = File(cacheDir, "screen_rec").apply { mkdirs() }
            rawVideoFile = File(outDir, "raw_screen_${System.currentTimeMillis()}.mp4")

            val useDirectMicInRecorder = audioMode == ScreenAudioMode.MICROPHONE
            val useInternalCapture = (audioMode == ScreenAudioMode.INTERNAL || audioMode == ScreenAudioMode.INTERNAL_AND_MIC) &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }

            recorder.apply {
                if (useDirectMicInRecorder) {
                    setAudioSource(MediaRecorder.AudioSource.MIC)
                }
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(rawVideoFile!!.absolutePath)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoSize(videoWidth, videoHeight)
                setVideoFrameRate(30)
                setVideoEncodingBitRate(if (quality == "1080p") 8_000_000 else 4_500_000)
                if (useDirectMicInRecorder) {
                    setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                    setAudioSamplingRate(44100)
                    setAudioEncodingBitRate(128_000)
                }
                prepare()
            }
            mediaRecorder = recorder

            virtualDisplay = mediaProjection!!.createVirtualDisplay(
                "KmbScreenCapture",
                videoWidth,
                videoHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.surface,
                null,
                null
            )

            recorder.start()

            if (useInternalCapture) {
                rawWavFile = File(outDir, "raw_audio_${System.currentTimeMillis()}.wav")
                startInternalAudioCapture(rawWavFile!!, includeMic = (audioMode == ScreenAudioMode.INTERNAL_AND_MIC))
            }

            elapsedSeconds = 0L
            isPausedFlag = false
            ScreenRecorderManager.update {
                it.copy(
                    isRecording = true,
                    isPaused = false,
                    isProcessing = false,
                    elapsedSeconds = 0L,
                    statusText = "Recording…",
                    error = null
                )
            }

            if (showFloating && Settings.canDrawOverlays(this)) {
                mainHandler.post { showFloatingControls() }
            }

            startTimerLoop()
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to start screen recording: ${e.message}", e)
            cleanupHardware()
            ScreenRecorderManager.update {
                it.copy(
                    isRecording = false,
                    isPaused = false,
                    isProcessing = false,
                    error = "Screen recording failed: ${e.message}"
                )
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startInternalAudioCapture(wavFile: File, includeMic: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val proj = mediaProjection ?: return

        val sampleRate = 44100
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding).coerceAtLeast(4096)

        val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .build()

        val internalRec = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuf * 2)
            .setAudioPlaybackCaptureConfig(playbackConfig)
            .build()

        var micRec: AudioRecord? = null
        if (includeMic && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            micRec = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig, encoding, minBuf * 2)
        }

        internalAudioRecord = internalRec
        micAudioRecord = micRec

        internalRec.startRecording()
        micRec?.startRecording()

        audioCaptureJob = scope.launch {
            val intBuf = ShortArray(minBuf / 2)
            val micBuf = ShortArray(minBuf / 2)
            val outBytes = ByteArray(minBuf)
            var totalAudioBytes = 0L

            FileOutputStream(wavFile).use { fos ->
                // Write 44-byte placeholder WAV header
                fos.write(ByteArray(44))

                while (isActive) {
                    val readInt = internalRec.read(intBuf, 0, intBuf.size)
                    val readMic = if (micRec != null) micRec.read(micBuf, 0, micBuf.size) else 0
                    if (isPausedFlag) {
                        // Drain buffers while paused so audio stays in sync after resume
                        continue
                    }
                    val count = max(readInt, 0)
                    if (count > 0) {
                        for (i in 0 until count) {
                            val sInt = intBuf[i].toInt()
                            val sMic = if (i < readMic) micBuf[i].toInt() else 0
                            val mixed = (sInt + sMic).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            outBytes[i * 2] = (mixed and 0xFF).toByte()
                            outBytes[i * 2 + 1] = ((mixed ushr 8) and 0xFF).toByte()
                        }
                        fos.write(outBytes, 0, count * 2)
                        totalAudioBytes += count * 2
                    }
                }
            }
            writeWavHeader(wavFile, totalAudioBytes, sampleRate, 1, 16)
        }
    }

    private fun writeWavHeader(file: File, totalAudioLen: Long, sampleRate: Int, channels: Int, bitsPerSample: Int) {
        try {
            val totalDataLen = totalAudioLen + 36
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val header = ByteArray(44)
            header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
            header[4] = (totalDataLen and 0xff).toByte()
            header[5] = ((totalDataLen shr 8) and 0xff).toByte()
            header[6] = ((totalDataLen shr 16) and 0xff).toByte()
            header[7] = ((totalDataLen shr 24) and 0xff).toByte()
            header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
            header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
            header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
            header[20] = 1; header[21] = 0
            header[22] = channels.toByte(); header[23] = 0
            header[24] = (sampleRate and 0xff).toByte()
            header[25] = ((sampleRate shr 8) and 0xff).toByte()
            header[26] = ((sampleRate shr 16) and 0xff).toByte()
            header[27] = ((sampleRate shr 24) and 0xff).toByte()
            header[28] = (byteRate and 0xff).toByte()
            header[29] = ((byteRate shr 8) and 0xff).toByte()
            header[30] = ((byteRate shr 16) and 0xff).toByte()
            header[31] = ((byteRate shr 24) and 0xff).toByte()
            header[32] = (channels * bitsPerSample / 8).toByte(); header[33] = 0
            header[34] = bitsPerSample.toByte(); header[35] = 0
            header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
            header[40] = (totalAudioLen and 0xff).toByte()
            header[41] = ((totalAudioLen shr 8) and 0xff).toByte()
            header[42] = ((totalAudioLen shr 16) and 0xff).toByte()
            header[43] = ((totalAudioLen shr 24) and 0xff).toByte()

            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0)
                raf.write(header)
            }
        } catch (e: Exception) {
            Log.w(TAG, "WAV header write failed: ${e.message}")
        }
    }

    private fun startTimerLoop() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                delay(1000)
                if (!isPausedFlag) {
                    elapsedSeconds++
                    val formatted = formatDuration(elapsedSeconds)
                    ScreenRecorderManager.update { it.copy(elapsedSeconds = elapsedSeconds, statusText = "Recording… $formatted") }
                    updateNotification("Recording screen… $formatted", isPaused = false)
                    mainHandler.post {
                        floatingTimerText?.text = formatted
                    }
                }
            }
        }
    }

    private fun togglePauseResume() {
        try {
            if (isPausedFlag) {
                mediaRecorder?.resume()
                isPausedFlag = false
                val formatted = formatDuration(elapsedSeconds)
                ScreenRecorderManager.update { it.copy(isPaused = false, statusText = "Recording… $formatted") }
                updateNotification("Recording screen… $formatted", isPaused = false)
                mainHandler.post { floatingPauseBtn?.text = "⏸" }
            } else {
                mediaRecorder?.pause()
                isPausedFlag = true
                val formatted = formatDuration(elapsedSeconds)
                ScreenRecorderManager.update { it.copy(isPaused = true, statusText = "Paused ($formatted)") }
                updateNotification("Paused ($formatted)", isPaused = true)
                mainHandler.post { floatingPauseBtn?.text = "▶" }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Pause/resume error: ${e.message}")
        }
    }

    private fun stopRecordingAndFinalize() {
        if (!ScreenRecorderManager.state.value.isRecording && rawVideoFile == null) {
            stopSelf()
            return
        }

        timerJob?.cancel()
        removeFloatingControls()

        ScreenRecorderManager.update {
            it.copy(
                isRecording = false,
                isPaused = false,
                isProcessing = true,
                statusText = "Saving recording…"
            )
        }
        updateNotification("Finalizing & saving recording…", isPaused = false, ongoing = false)

        scope.launch {
            cleanupHardware()
            val vFile = rawVideoFile
            val wFile = rawWavFile
            rawVideoFile = null
            rawWavFile = null

            if (vFile == null || !vFile.exists() || vFile.length() == 0L) {
                ScreenRecorderManager.update { it.copy(isProcessing = false, error = "Recording produced an empty file.") }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@launch
            }

            var finalFile = vFile
            val needsCrop = !cropRect.isFullScreen
            val needsAudioMux = wFile != null && wFile.exists() && wFile.length() > 44L

            if (needsCrop || needsAudioMux) {
                val processedFile = File(vFile.parentFile, "kmb_screen_final_${System.currentTimeMillis()}.mp4")
                val args = mutableListOf("-y", "-i", vFile.absolutePath)
                if (needsAudioMux) {
                    args.addAll(listOf("-i", wFile!!.absolutePath))
                }

                if (needsCrop) {
                    val cropX = ((cropRect.leftFrac * videoWidth).toInt() and 1.inv()).coerceIn(0, videoWidth - 16)
                    val cropY = ((cropRect.topFrac * videoHeight).toInt() and 1.inv()).coerceIn(0, videoHeight - 16)
                    val cropW = (((cropRect.rightFrac - cropRect.leftFrac) * videoWidth).toInt() and 1.inv()).coerceIn(64, videoWidth - cropX)
                    val cropH = (((cropRect.bottomFrac - cropRect.topFrac) * videoHeight).toInt() and 1.inv()).coerceIn(64, videoHeight - cropY)
                    args.addAll(listOf(
                        "-vf", "crop=$cropW:$cropH:$cropX:$cropY",
                        "-c:v", "libx264", "-preset", "ultrafast", "-crf", "22"
                    ))
                } else {
                    args.addAll(listOf("-c:v", "copy"))
                }

                if (needsAudioMux) {
                    args.addAll(listOf("-c:a", "aac", "-b:a", "128k", "-shortest"))
                } else if (needsCrop && audioMode == ScreenAudioMode.MICROPHONE) {
                    args.addAll(listOf("-c:a", "copy"))
                }

                args.add(processedFile.absolutePath)

                val ffRes = VideoWatermarkHelper.runFFmpegCommand(this@ScreenRecorderService, args)
                if (ffRes.isSuccess && processedFile.exists() && processedFile.length() > 0L) {
                    try { vFile.delete() } catch (_: Throwable) {}
                    finalFile = processedFile
                }
            }

            try { wFile?.delete() } catch (_: Throwable) {}

            val savedPath = saveVideoToGallery(finalFile)
            try { finalFile.delete() } catch (_: Throwable) {}

            ScreenRecorderManager.update {
                it.copy(
                    isProcessing = false,
                    statusText = if (savedPath != null) "✓ Saved to Movies/KMB Downloader!" else "Save failed",
                    lastSavedPath = savedPath,
                    error = if (savedPath == null) "Failed to save recording to Gallery" else null
                )
            }

            stopForeground(STOP_FOREGROUND_REMOVE)
            val nm = getSystemService(NotificationManager::class.java)
            nm?.notify(
                NOTIF_DONE_ID,
                NotificationCompat.Builder(this@ScreenRecorderService, CHANNEL_ID)
                    .setContentTitle("Screen Recording Saved")
                    .setContentText("Saved to Movies/KMB Downloader")
                    .setSmallIcon(R.drawable.ic_notification)
                    .setAutoCancel(true)
                    .build()
            )
            stopSelf()
        }
    }

    private fun saveVideoToGallery(sourceFile: File): String? {
        val filename = "KMB_Screen_${System.currentTimeMillis()}.mp4"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/KMB Downloader")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                    ?: return null
                contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(sourceFile).use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
                uri.toString()
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "KMB Downloader").apply { mkdirs() }
                val dest = File(dir, filename)
                FileInputStream(sourceFile).use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
                MediaScannerConnection.scanFile(this, arrayOf(dest.absolutePath), arrayOf("video/mp4"), null)
                dest.absolutePath
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error saving screen recording: ${e.message}", e)
            null
        }
    }

    private fun cleanupHardware() {
        try { audioCaptureJob?.cancel() } catch (_: Throwable) {}
        try { internalAudioRecord?.stop(); internalAudioRecord?.release() } catch (_: Throwable) {}
        internalAudioRecord = null
        try { micAudioRecord?.stop(); micAudioRecord?.release() } catch (_: Throwable) {}
        micAudioRecord = null
        try { mediaRecorder?.stop() } catch (_: Throwable) {}
        try { mediaRecorder?.release() } catch (_: Throwable) {}
        mediaRecorder = null
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Throwable) {}
        mediaProjection = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showFloatingControls() {
        if (floatingView != null) return
        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = resources.displayMetrics.density
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = (12 * density).toInt()
                val padV = (8 * density).toInt()
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    setColor(Color.argb(230, 8, 22, 42))
                    cornerRadius = 24 * density
                    setStroke((1.5f * density).toInt(), Color.rgb(0, 212, 255))
                }
            }

            val timerTv = TextView(this).apply {
                text = "00:00"
                setTextColor(Color.WHITE)
                textSize = 13f
                setPadding(0, 0, (10 * density).toInt(), 0)
            }
            floatingTimerText = timerTv

            val pauseBtn = TextView(this).apply {
                text = "⏸"
                setTextColor(Color.rgb(0, 212, 255))
                textSize = 15f
                setPadding((8 * density).toInt(), (2 * density).toInt(), (8 * density).toInt(), (2 * density).toInt())
                setOnClickListener { togglePauseResume() }
            }
            floatingPauseBtn = pauseBtn

            val stopBtn = TextView(this).apply {
                text = "⏹"
                setTextColor(Color.rgb(244, 63, 94))
                textSize = 15f
                setPadding((8 * density).toInt(), (2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
                setOnClickListener { stopRecordingAndFinalize() }
            }

            container.addView(timerTv)
            container.addView(pauseBtn)
            container.addView(stopBtn)

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (24 * density).toInt()
                y = (160 * density).toInt()
            }

            var initX = 0; var initY = 0
            var touchX = 0f; var touchY = 0f
            container.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initX = params.x; initY = params.y
                        touchX = event.rawX; touchY = event.rawY
                        false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = initX + (event.rawX - touchX).toInt()
                        params.y = initY + (event.rawY - touchY).toInt()
                        windowManager?.updateViewLayout(container, params)
                        true
                    }
                    else -> false
                }
            }

            windowManager?.addView(container, params)
            floatingView = container
        } catch (e: Throwable) {
            Log.w(TAG, "Floating control overlay failed: ${e.message}")
        }
    }

    private fun removeFloatingControls() {
        mainHandler.post {
            try {
                floatingView?.let { windowManager?.removeView(it) }
            } catch (_: Throwable) {}
            floatingView = null
            floatingTimerText = null
            floatingPauseBtn = null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Screen Recorder", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String, isPaused: Boolean, ongoing: Boolean = true): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = PendingIntent.getService(
            this, 1, Intent(this, ScreenRecorderService::class.java).apply { action = ACTION_PAUSE_RESUME },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 2, Intent(this, ScreenRecorderService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("KMB Screen Recorder")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openIntent)
            .setOngoing(ongoing)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (ongoing) {
            builder.addAction(0, if (isPaused) "Resume" else "Pause", pauseIntent)
            builder.addAction(0, "Stop", stopIntent)
        }
        return builder.build()
    }

    private fun updateNotification(text: String, isPaused: Boolean, ongoing: Boolean = true) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text, isPaused, ongoing))
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        timerJob?.cancel()
        removeFloatingControls()
        cleanupHardware()
        if (ScreenRecorderManager.state.value.isRecording) {
            ScreenRecorderManager.update {
                it.copy(isRecording = false, isPaused = false, isProcessing = false, statusText = "Ready to record")
            }
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ScreenRecorderService"
        const val CHANNEL_ID = "kmb_screen_recorder"
        private const val NOTIF_ID = 3001
        private const val NOTIF_DONE_ID = 3002

        const val ACTION_START = "com.kmb.downloader.SCREEN_REC_START"
        const val ACTION_PAUSE_RESUME = "com.kmb.downloader.SCREEN_REC_PAUSE"
        const val ACTION_STOP = "com.kmb.downloader.SCREEN_REC_STOP"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_AUDIO_MODE = "audio_mode"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_SHOW_FLOATING = "show_floating"
        const val EXTRA_CROP_LEFT = "crop_left"
        const val EXTRA_CROP_TOP = "crop_top"
        const val EXTRA_CROP_RIGHT = "crop_right"
        const val EXTRA_CROP_BOTTOM = "crop_bottom"

        fun formatDuration(sec: Long): String {
            val m = sec / 60
            val s = sec % 60
            return String.format(java.util.Locale.US, "%02d:%02d", m, s)
        }
    }
}
