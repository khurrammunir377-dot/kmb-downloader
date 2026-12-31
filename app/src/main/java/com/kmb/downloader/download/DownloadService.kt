package com.kmb.downloader.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.kmb.downloader.KmbApp
import com.kmb.downloader.MainActivity
import com.kmb.downloader.R
import com.kmb.downloader.data.AppDatabase
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class DownloadService : Service() {

    private var serviceJob = SupervisorJob()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught coroutine error in DownloadService", throwable)
    }
    private var serviceScope = CoroutineScope(Dispatchers.IO + serviceJob + exceptionHandler)

    private lateinit var db: AppDatabase
    private val activeTasks = ConcurrentHashMap<Long, String>()
    private val activeJobsCount = AtomicInteger(0)
    private var isForegroundActive = false

    override fun onCreate() {
        super.onCreate()
        try {
            db = AppDatabase.getDatabase(this)
            createNotificationChannel()
            resetServiceScope()
        } catch (e: Throwable) {
            Log.e(TAG, "Error initializing DownloadService", e)
        }
    }

    private fun resetServiceScope() {
        if (serviceJob.isCancelled || serviceJob.isCompleted) {
            serviceJob = SupervisorJob()
            serviceScope = CoroutineScope(Dispatchers.IO + serviceJob + exceptionHandler)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val itemId = intent?.getLongExtra(EXTRA_ITEM_ID, -1L) ?: -1L
        val notifId = if (itemId > 0) (itemId % 10000 + 2000).toInt() else 2001

        // Immediate startForeground call using a dedicated service notif ID so completion notifications survive stopForeground
        startForegroundSafely(FOREGROUND_NOTIF_ID, buildNotification(FOREGROUND_NOTIF_ID, -1L, "KMB Downloader running…", 0, indeterminate = true))

        if (intent == null) {
            checkAndStopIfIdle()
            return START_NOT_STICKY
        }

        val action = intent.action
        if (action == ACTION_CANCEL && itemId > 0) {
            val processId = activeTasks[itemId]
            if (processId != null) {
                DownloadHelper.cancelDownload(processId)
            }
            resetServiceScope()
            serviceScope.launch {
                try {
                    db.downloadDao().getDownloadById(itemId)?.let {
                        db.downloadDao().updateDownload(it.copy(status = "Cancelled", progress = 0f))
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed to update cancel status: ${t.message}")
                }
            }
            checkAndStopIfIdle()
            return START_NOT_STICKY
        }

        val url = intent.getStringExtra(EXTRA_URL)
        if (url.isNullOrBlank()) {
            checkAndStopIfIdle()
            return START_NOT_STICKY
        }

        val quality = intent.getStringExtra(EXTRA_QUALITY) ?: "Best"
        val timeRange = intent.getStringExtra(EXTRA_TIME_RANGE)
        activeJobsCount.incrementAndGet()
        resetServiceScope()

        val processId = "kmb_${itemId}_${System.currentTimeMillis()}"
        if (itemId > 0) {
            activeTasks[itemId] = processId
        }

        serviceScope.launch {
            val logRingBuffer = java.util.ArrayDeque<String>(40)
            val internalOutputDir = DownloadHelper.getDownloadDir(this@DownloadService)
            var targetUrl: String = url
            try {
                // Wait up to 60s for engine initialization if not ready yet
                val engineReady = withTimeoutOrNull(60_000L) {
                    KmbApp.initState.first { it != null }
                } ?: false

                if (!engineReady) {
                    Log.e(TAG, "Engine not ready, cannot proceed with download")
                    updateDbItem(itemId) { it.copy(status = "Failed", fileSize = "Engine not ready", progress = 0f) }
                    updateNotification(notifId, itemId, "Engine not ready — restart app", 0, isOngoing = false)
                    return@launch
                }

                // Initial DB state: Downloading (only written ONCE at start)
                updateDbItem(itemId) { it.copy(status = "Downloading", progress = 0f) }
                DownloadTracker.updateProgress(itemId, 0f, "Connecting…")
                updateNotification(notifId, itemId, "Connecting to server…", 0, indeterminate = true)

                targetUrl = DownloadHelper.resolveDirectStreamIfSpecial(url)
                val existingFiles = internalOutputDir.listFiles()?.map { it.absolutePath }?.toSet() ?: emptySet()

                var lastProgressTime = 0L
                var lastNotifTime = 0L
                var lastStatusNotifTime = 0L
                var locallyTrimmedNeeded = false

                suspend fun runYtDlpWithRange(rangeArg: String?, ytClientOverride: String? = null) {
                    val req = DownloadHelper.buildRequest(targetUrl, quality, internalOutputDir, rangeArg, ytClientOverride, this@DownloadService)
                    YoutubeDL.getInstance().execute(req, processId) { progress, _, line ->
                    // Maintain bounded log ring buffer
                    synchronized(logRingBuffer) {
                        if (logRingBuffer.size >= 40) logRingBuffer.removeFirst()
                        logRingBuffer.addLast(line)
                    }

                    if (progress >= 0f) {
                        val validProg = progress.coerceIn(0f, 100f)
                        val now = System.currentTimeMillis()

                        // Fast in-memory UI state update (every 250ms) - ZERO disk I/O!
                        if (now - lastProgressTime > 250 || validProg >= 100f) {
                            lastProgressTime = now
                            DownloadTracker.updateProgress(itemId, validProg, "Downloading… ${validProg.toInt()}%")
                        }

                        // Strictly throttled notification updates (at most once every 1500ms) dispatched asynchronously
                        if (now - lastNotifTime > 1500 || validProg >= 100f) {
                            lastNotifTime = now
                            serviceScope.launch {
                                updateNotification(
                                    notifId,
                                    itemId,
                                    "Downloading… ${validProg.toInt()}%",
                                    validProg.toInt(),
                                    indeterminate = false
                                )
                            }
                        }
                    } else {
                        // Negative progress = status message like extracting URL / connecting
                        val now = System.currentTimeMillis()
                        if (now - lastStatusNotifTime > 2500) {
                            lastStatusNotifTime = now
                            val cleanStatus = if (line.contains("]")) line.substringAfter("]").trim() else line.trim()
                            if (cleanStatus.isNotBlank() && cleanStatus.length < 35 && !cleanStatus.startsWith("ETA")) {
                                DownloadTracker.updateStatus(itemId, cleanStatus)
                                serviceScope.launch {
                                    updateNotification(notifId, itemId, cleanStatus, 0, indeterminate = true)
                                }
                            }
                        }
                    }
                }
                }

                try {
                    runYtDlpWithRange(timeRange)
                } catch (ytEx: Throwable) {
                    val isBotOr403 = DownloadHelper.isYouTubeLink(url) && (
                        ytEx.message?.contains("bot", ignoreCase = true) == true ||
                        ytEx.message?.contains("Sign in", ignoreCase = true) == true ||
                        ytEx.message?.contains("403", ignoreCase = true) == true ||
                        synchronized(logRingBuffer) {
                            logRingBuffer.any { it.contains("bot", ignoreCase = true) || it.contains("Sign in", ignoreCase = true) || it.contains("403", ignoreCase = true) }
                        }
                    )
                    if (isBotOr403) {
                        var recovered = false
                        // Try updating yt-dlp first in case bundled version is stale
                        try {
                            updateNotification(notifId, itemId, "Updating download engine…", 0, indeterminate = true)
                            DownloadTracker.updateStatus(itemId, "Updating engine…")
                            YoutubeDL.getInstance().updateYoutubeDL(this@DownloadService, YoutubeDL.UpdateChannel._STABLE)
                            runYtDlpWithRange(timeRange)
                            recovered = true
                        } catch (upEx: Throwable) {
                            Log.w(TAG, "YouTube retry after update failed: ${upEx.message}")
                        }
                        if (!recovered) {
                            for (altClient in listOf("tv_embedded,ios,mweb", "mediaconnect,android_testsuite")) {
                                try {
                                    Log.w(TAG, "YouTube bot/403 check detected, retrying with player_client=$altClient")
                                    updateNotification(notifId, itemId, "Retrying YouTube stream…", 0, indeterminate = true)
                                    DownloadTracker.updateStatus(itemId, "Retrying stream…")
                                    runYtDlpWithRange(timeRange, altClient)
                                    recovered = true
                                    break
                                } catch (retryEx: Throwable) {
                                    Log.w(TAG, "YouTube retry ($altClient) failed: ${retryEx.message}")
                                }
                            }
                        }
                        if (!recovered) {
                            throw Exception("YouTube bot check — tap ⋮ Menu -> YouTube Sign-In")
                        }
                    } else if (!timeRange.isNullOrBlank()) {
                        Log.w(TAG, "Section download failed (${ytEx.message}), retrying full download + local FFmpeg trim")
                        updateNotification(notifId, itemId, "Downloading full media to trim locally…", 0, indeterminate = true)
                        DownloadTracker.updateStatus(itemId, "Downloading to trim…")
                        locallyTrimmedNeeded = true
                        runYtDlpWithRange(null)
                    } else {
                        throw ytEx
                    }
                }

                // Identify the downloaded file
                val currentFiles = internalOutputDir.listFiles() ?: emptyArray()
                val newFile = currentFiles
                    .filter { !existingFiles.contains(it.absolutePath) && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    .maxByOrNull { it.lastModified() }
                    ?: currentFiles.maxByOrNull { it.lastModified() }

                var finalPath: String? = null
                var finalTitle: String? = null
                var sizeString: String? = null

                if (newFile != null && newFile.exists() && newFile.length() > 0) {
                    var fileToSave: File = newFile
                    if (locallyTrimmedNeeded && !timeRange.isNullOrBlank()) {
                        val parts = timeRange.split("-")
                        if (parts.size == 2) {
                            updateNotification(notifId, itemId, "Trimming video section…", 95, indeterminate = true)
                            DownloadTracker.updateProgress(itemId, 95f, "Trimming ($timeRange)…")
                            val trimmedRes = com.kmb.downloader.tools.VideoTrimmerHelper.trimMedia(
                                this@DownloadService,
                                newFile.absolutePath,
                                parts[0],
                                parts[1],
                                isAudioOnly = (quality == "Audio Only")
                            )
                            val trimmedFile = trimmedRes.getOrNull()
                            if (trimmedFile != null && trimmedFile.exists() && trimmedFile.length() > 0L) {
                                try { newFile.delete() } catch (_: Throwable) {}
                                fileToSave = trimmedFile
                            }
                        }
                    }

                    finalTitle = fileToSave.nameWithoutExtension
                    sizeString = "${String.format("%.1f", fileToSave.length() / 1048576.0)} MB"

                    // Save to user public Downloads via MediaStore (Android 10+) or public dir
                    finalPath = DownloadHelper.saveToPublicStorage(
                        this@DownloadService,
                        fileToSave,
                        quality == "Audio Only"
                    ) ?: fileToSave.absolutePath

                    Log.i(TAG, "Download saved successfully at: $finalPath")
                } else {
                    finalPath = newFile?.absolutePath
                }

                val finalResolvedPath = finalPath
                val finalResolvedTitle = finalTitle
                val finalResolvedSize = sizeString

                val cleanTitle = if (finalResolvedTitle != null) {
                    MetadataFetcherHelper.cleanFilenameToTitle(finalResolvedTitle)
                } else null

                // Single final DB update upon completion
                updateDbItem(itemId) { prev ->
                    val chosenTitle = cleanTitle?.takeIf { it.isNotBlank() } ?: prev.title
                    prev.copy(
                        title = chosenTitle,
                        description = prev.description ?: chosenTitle,
                        status = "Completed",
                        progress = 100f,
                        filePath = finalResolvedPath ?: prev.filePath,
                        fileSize = finalResolvedSize ?: prev.fileSize
                    )
                }

                DownloadTracker.remove(itemId)
                updateNotification(notifId, itemId, "✓ Download complete", 100, isOngoing = false, indeterminate = false)
                Log.i(TAG, "Download finished successfully: $finalResolvedPath")

            } catch (e: Throwable) {
                Log.e(TAG, "Download error for item $itemId: ${e.message}", e)

                var fallbackHandled = false
                try {
                    val fallbackDirectUrl = if (targetUrl.startsWith("http") && (targetUrl.contains("licdn.com") || targetUrl.contains(".mp4") || targetUrl.contains(".m3u8"))) {
                        targetUrl
                    } else if (url.contains("linkedin.com") || url.contains("lnkd.in") || url.contains("licdn.com")) {
                        DownloadHelper.resolveLinkedInVideoStream(url)
                    } else if (DownloadHelper.isYouTubeLink(url)) {
                        DownloadHelper.resolveYouTubeStreamFallback(url)
                    } else null

                    if (!fallbackDirectUrl.isNullOrBlank() && fallbackDirectUrl.startsWith("http")) {
                        Log.i(TAG, "Attempting direct HTTP stream fallback for item $itemId: $fallbackDirectUrl")
                        updateNotification(notifId, itemId, "Direct downloading from CDN…", 0, indeterminate = true)
                        DownloadTracker.updateProgress(itemId, 5f, "Downloading directly…")
                        var fallbackFile = File(internalOutputDir, "media_${itemId}_${System.currentTimeMillis()}.mp4")
                        val ok = if (fallbackDirectUrl.contains(".m3u8", ignoreCase = true)) {
                            val ffRes = com.kmb.downloader.tools.VideoWatermarkHelper.runFFmpegCommand(
                                this@DownloadService,
                                listOf("-y", "-i", fallbackDirectUrl, "-c", "copy", "-bsf:a", "aac_adtstoasc", fallbackFile.absolutePath)
                            )
                            ffRes.isSuccess && fallbackFile.exists() && fallbackFile.length() > 0L
                        } else {
                            DownloadHelper.downloadDirectHttp(fallbackDirectUrl, fallbackFile) { prog ->
                                DownloadTracker.updateProgress(itemId, prog, "Downloading… ${prog.toInt()}%")
                                updateNotification(notifId, itemId, "Downloading… ${prog.toInt()}%", prog.toInt(), isOngoing = true, indeterminate = false)
                            }
                        }
                        if (ok && fallbackFile.exists() && fallbackFile.length() > 0L) {
                            if (!timeRange.isNullOrBlank()) {
                                val parts = timeRange.split("-")
                                if (parts.size == 2) {
                                    val trimmed = com.kmb.downloader.tools.VideoTrimmerHelper.trimMedia(
                                        this@DownloadService,
                                        fallbackFile.absolutePath,
                                        parts[0],
                                        parts[1],
                                        isAudioOnly = (quality == "Audio Only")
                                    ).getOrNull()
                                    if (trimmed != null && trimmed.exists() && trimmed.length() > 0L) {
                                        try { fallbackFile.delete() } catch (_: Throwable) {}
                                        fallbackFile = trimmed
                                    }
                                }
                            }
                            val savedPath = DownloadHelper.saveToPublicStorage(this@DownloadService, fallbackFile, quality == "Audio Only") ?: fallbackFile.absolutePath
                            val sizeStr = "%.1f MB".format(fallbackFile.length() / (1024f * 1024f))
                            updateDbItem(itemId) { prev ->
                                val chosenTitle = if (prev.title.isNotBlank() && prev.title != "Downloading…") prev.title else "LinkedIn Video"
                                prev.copy(
                                    title = chosenTitle,
                                    status = "Completed",
                                    progress = 100f,
                                    filePath = savedPath,
                                    fileSize = sizeStr
                                )
                            }
                            DownloadTracker.remove(itemId)
                            updateNotification(notifId, itemId, "✓ Download complete", 100, isOngoing = false, indeterminate = false)
                            Log.i(TAG, "Direct HTTP fallback succeeded: $savedPath")
                            fallbackHandled = true
                        }
                    }
                } catch (fallbackEx: Throwable) {
                    Log.e(TAG, "Direct HTTP fallback error: ${fallbackEx.message}", fallbackEx)
                }

                if (!fallbackHandled) {
                    // Extract human-readable error from logs
                    val errorLine = synchronized(logRingBuffer) {
                        logRingBuffer.filter { it.contains("ERROR:", ignoreCase = true) }
                            .lastOrNull()
                            ?.substringAfter("ERROR:")
                            ?.trim()
                            ?.take(80)
                    }

                    val displayError = errorLine ?: (e.message ?: "Download failed").take(60)

                    updateDbItem(itemId) { it.copy(status = "Failed", fileSize = displayError, progress = 0f) }
                    DownloadTracker.remove(itemId)
                    updateNotification(notifId, itemId, "Failed: $displayError", 0, isOngoing = false, indeterminate = false)
                }
            } finally {
                if (itemId > 0) activeTasks.remove(itemId)
                activeJobsCount.decrementAndGet()
                checkAndStopIfIdle()
            }
        }

        return START_NOT_STICKY
    }

    private suspend fun updateDbItem(itemId: Long, transform: (com.kmb.downloader.data.DownloadItem) -> com.kmb.downloader.data.DownloadItem) {
        if (itemId <= 0) return
        try {
            val item = db.downloadDao().getDownloadById(itemId) ?: return
            db.downloadDao().updateDownload(transform(item))
        } catch (e: Throwable) {
            Log.w(TAG, "DB update error: ${e.message}")
        }
    }

    private fun checkAndStopIfIdle() {
        if (activeJobsCount.get() <= 0) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
                isForegroundActive = false
            } catch (_: Throwable) {}
            stopSelf()
        }
    }

    private fun startForegroundSafely(notifId: Int, notification: Notification) {
        if (isForegroundActive) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(notifId, notification)
            }
            isForegroundActive = true
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground error", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceJob.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "KMB Downloader download progress"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        notifId: Int,
        itemId: Long,
        text: String,
        progress: Int,
        isOngoing: Boolean = true,
        indeterminate: Boolean = false
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cleanProgress = progress.coerceIn(0, 100)

        // Use valid monochrome vector drawable (never an adaptive-icon XML)
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("KMB Downloader")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openAppIntent)
            .setOngoing(isOngoing)
            .setProgress(100, cleanProgress, indeterminate)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (isOngoing && itemId > 0) {
            val cancelIntent = PendingIntent.getService(
                this,
                notifId,
                Intent(this, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_ITEM_ID, itemId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
        }

        return builder.build()
    }

    private fun updateNotification(
        notifId: Int,
        itemId: Long,
        text: String,
        progress: Int,
        isOngoing: Boolean = true,
        indeterminate: Boolean = false
    ) {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(notifId, buildNotification(notifId, itemId, text, progress, isOngoing, indeterminate))
        } catch (e: Throwable) {
            Log.w(TAG, "updateNotification failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val FOREGROUND_NOTIF_ID = 1001
        const val CHANNEL_ID = "kmb_downloads"
        const val ACTION_CANCEL = "com.kmb.downloader.CANCEL"
        const val EXTRA_URL = "url"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_TIME_RANGE = "time_range"
    }
}
