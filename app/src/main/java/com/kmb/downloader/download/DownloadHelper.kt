package com.kmb.downloader.download

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.regex.Pattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object DownloadHelper {

    private const val TAG = "DownloadHelper"

    private val URL_PATTERN = Pattern.compile("https?://[a-zA-Z0-9\\-._~:/?#\\[\\]@!$&'()*+,;=%]+")

    fun isYouTubeLink(text: String): Boolean {
        val lower = text.lowercase().trim()
        return lower.contains("youtube.com") || lower.contains("youtu.be")
    }

    private val SOCIAL_PATTERNS = listOf(
        "youtube.com", "youtu.be", "shorts",
        "tiktok.com", "vm.tiktok.com", "vt.tiktok.com",
        "instagram.com", "reel", "reels",
        "facebook.com", "fb.watch", "fb.com",
        "twitter.com", "x.com",
        "linkedin.com", "lnkd.in", "licdn.com",
        "reddit.com",
        "vimeo.com",
        "dailymotion.com",
        "pinterest.com",
        "twitch.tv",
        "soundcloud.com",
        "bilibili.com",
        "streamable.com",
        "threads.net"
    )

    fun isSocialMediaLink(text: String): Boolean {
        val lower = text.lowercase().trim()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        return SOCIAL_PATTERNS.any { lower.contains(it) }
    }

    /**
     * Checks if a URL is a valid downloadable web link (social media, video host, or any media page).
     */
    fun isDownloadableLink(text: String): Boolean {
        val lower = text.lowercase().trim()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (!lower.contains(".")) return false
        val staticNonMedia = listOf(".png", ".jpg", ".jpeg", ".webp", ".svg", ".css", ".js", ".json", ".xml")
        val pathWithoutQuery = lower.substringBefore("?").substringBefore("#")
        if (staticNonMedia.any { pathWithoutQuery.endsWith(it) }) return false
        return true
    }

    /** Fast URL extraction with regex on bounded input to prevent UI freezes */
    fun extractUrl(text: String): String? {
        val sample = text.take(2048).trim()
        val matcher = URL_PATTERN.matcher(sample)
        var firstValid: String? = null
        while (matcher.find()) {
            val candidate = matcher.group()
            if (isSocialMediaLink(candidate)) {
                return cleanUrl(candidate)
            }
            if (firstValid == null && candidate.contains(".")) {
                firstValid = candidate
            }
        }
        return firstValid?.let { cleanUrl(it) }
    }

    /**
     * Extracts ALL valid video/media URLs from text (multi-line pastes, lists of 5+ links, etc.).
     */
    fun extractAllUrls(text: String): List<String> {
        val sample = text.take(16384).trim()
        val matcher = URL_PATTERN.matcher(sample)
        val results = mutableListOf<String>()
        val seen = mutableSetOf<String>()

        while (matcher.find()) {
            val candidate = matcher.group()
            val cleaned = cleanUrl(candidate)
            if (isSocialMediaLink(cleaned) || isSocialMediaLink(candidate) || (candidate.startsWith("http") && candidate.contains("."))) {
                if (seen.add(cleaned)) {
                    results.add(cleaned)
                }
            }
        }
        return results
    }

    /**
     * Clean and preserve critical video parameters.
     * Never destroys Facebook watch '?v=' or required query parameters.
     */
    fun cleanUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return try {
            val uri = Uri.parse(trimmed)
            when {
                trimmed.contains("youtube.com/shorts/") -> {
                    val shortId = trimmed.substringAfter("shorts/").substringBefore("?").substringBefore("/")
                    if (shortId.isNotBlank()) "https://www.youtube.com/watch?v=$shortId" else trimmed
                }
                trimmed.contains("youtu.be/") -> {
                    val id = trimmed.substringAfter("youtu.be/").substringBefore("?").substringBefore("/")
                    if (id.isNotBlank()) "https://www.youtube.com/watch?v=$id" else trimmed
                }
                trimmed.contains("youtube.com/watch") -> {
                    val v = uri.getQueryParameter("v")
                    if (!v.isNullOrBlank()) "https://www.youtube.com/watch?v=$v" else trimmed
                }
                trimmed.contains("facebook.com/watch") || trimmed.contains("fb.watch") -> {
                    val v = uri.getQueryParameter("v")
                    if (!v.isNullOrBlank()) "https://www.facebook.com/watch/?v=$v" else trimmed
                }
                trimmed.contains("linkedin.com") || trimmed.contains("lnkd.in") -> {
                    if (trimmed.contains("?")) {
                        val base = trimmed.substringBefore("?")
                        if (base.contains("/posts/") || base.contains("/feed/update/")) base else trimmed
                    } else trimmed
                }
                trimmed.contains("instagram.com/reel/") ||
                trimmed.contains("instagram.com/p/") ||
                trimmed.contains("tiktok.com") ||
                trimmed.contains("threads.net") -> {
                    // For Instagram/TikTok, strip tracking query while preserving path
                    val base = trimmed.substringBefore("?")
                    if (base.length > 20) base else trimmed
                }
                else -> trimmed
            }
        } catch (_: Exception) {
            trimmed
        }
    }

    fun detectPlatform(url: String): String {
        val lower = url.lowercase()
        return when {
            lower.contains("youtube.com/shorts") || lower.contains("/shorts/") -> "YouTube Shorts"
            lower.contains("youtube.com") || lower.contains("youtu.be") -> "YouTube"
            lower.contains("tiktok.com") -> "TikTok"
            lower.contains("instagram.com") -> "Instagram"
            lower.contains("facebook.com") || lower.contains("fb.watch") || lower.contains("fb.com") -> "Facebook"
            lower.contains("twitter.com") || lower.contains("x.com") -> "X / Twitter"
            lower.contains("linkedin.com") || lower.contains("lnkd.in") || lower.contains("licdn.com") -> "LinkedIn"
            lower.contains("threads.net") -> "Threads"
            lower.contains("reddit.com") -> "Reddit"
            lower.contains("vimeo.com") -> "Vimeo"
            lower.contains("dailymotion.com") -> "Dailymotion"
            lower.contains("pinterest.com") -> "Pinterest"
            lower.contains("twitch.tv") -> "Twitch"
            lower.contains("soundcloud.com") -> "SoundCloud"
            lower.contains("streamable.com") -> "Streamable"
            else -> "Video"
        }
    }

    /**
     * Builds a clean, highly reliable yt-dlp request.
     * Uses standard options that work across all platforms without 403 Forbidden issues.
     */
    fun getYouTubeCookiesFile(context: Context): File {
        return File(context.filesDir, "youtube_cookies.txt")
    }

    fun buildRequest(
        url: String,
        quality: String,
        outputDir: File,
        timeRange: String? = null,
        youtubeClientOverride: String? = null,
        context: Context? = null
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)

        // Standard output format template
        request.addOption("-o", "${outputDir.absolutePath}/%(title)s [%(id)s].%(ext)s")

        // Download specific time range if specified (e.g. 01:50-02:55)
        if (!timeRange.isNullOrBlank()) {
            val normalizedRange = normalizeDownloadSections(timeRange)
            if (normalizedRange != null) {
                request.addOption("--download-sections", "*$normalizedRange")
                request.addOption("--force-keyframes-at-cuts")
            }
        }

        // Select optimal format based on user choice
        val formatSelector = when (quality) {
            "Audio Only" -> "bestaudio[ext=m4a]/bestaudio/best"
            "1080p" -> "bestvideo[height<=1080]+bestaudio/best[height<=1080]/best"
            "720p" -> "bestvideo[height<=720]+bestaudio/best[height<=720]/best"
            "480p" -> "bestvideo[height<=480]+bestaudio/best[height<=480]/best"
            else -> "bestvideo*+bestaudio/best"
        }
        request.addOption("-f", formatSelector)

        // Merge to MP4 container if video + audio streams are separate
        if (quality != "Audio Only") {
            request.addOption("--merge-output-format", "mp4")
        }

        if (isYouTubeLink(url)) {
            request.addOption("-4")
            val cookieFile = context?.let { getYouTubeCookiesFile(it) }
            if (cookieFile != null && cookieFile.exists() && cookieFile.length() > 30L) {
                request.addOption("--cookies", cookieFile.absolutePath)
            } else {
                // Use VR/TV clients by default to bypass YouTube bot-check / PO-token blocks
                val ytClient = youtubeClientOverride ?: "android_vr,tv"
                request.addOption("--extractor-args", "youtube:player_client=$ytClient")
            }
        }

        // Reliability and speed options
        request.addOption("--no-playlist")
        request.addOption("--restrict-filenames")
        request.addOption("--no-mtime")
        request.addOption("--no-check-certificates")

        // VIP Pro Turbo boost: concurrent fragment downloading
        val fragments = if (com.kmb.downloader.data.ReferralManager.proState.value.isPro) "5" else "3"
        request.addOption("--concurrent-fragments", fragments)
        request.addOption("--no-warnings")
        request.addOption("--prefer-free-formats")
        request.addOption("--force-overwrites")
        request.addOption("--socket-timeout", "30")
        request.addOption("--retries", "10")
        request.addOption("--fragment-retries", "10")

        Log.d(TAG, "Request: url=$url, quality=$quality, format=$formatSelector, dir=${outputDir.absolutePath}")
        return request
    }

    /**
     * Bulletproof parsing and normalization of time ranges.
     * Handles "2.0.-4.00", "01:50-02:55", "1.50-2.55", "120-240", etc.
     */
    fun normalizeDownloadSections(rawRange: String): String? {
        val clean = rawRange.trim().removePrefix("*")
        val parts = clean.split("-")
        if (parts.size != 2) return null
        val startSec = parseTimeToSeconds(parts[0]) ?: 0
        val endSec = parseTimeToSeconds(parts[1]) ?: return null
        if (endSec <= startSec) return null
        return "${formatSeconds(startSec)}-${formatSeconds(endSec)}"
    }

    fun parseTimeToSeconds(raw: String): Int? {
        val s = raw.trim().trimEnd('.').replace(";", ":")
        val tokens = if (s.contains(":")) s.split(":") else s.split(".")
        return when (tokens.size) {
            1 -> tokens[0].trim().toIntOrNull()
            2 -> {
                val m = tokens[0].trim().toIntOrNull() ?: return null
                val sec = tokens[1].trim().toIntOrNull() ?: return null
                m * 60 + sec
            }
            3 -> {
                val h = tokens[0].trim().toIntOrNull() ?: return null
                val m = tokens[1].trim().toIntOrNull() ?: return null
                val sec = tokens[2].trim().toIntOrNull() ?: return null
                h * 3600 + m * 60 + sec
            }
            else -> null
        }
    }

    private fun formatSeconds(totalSec: Int): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%02d:%02d", m, s)
        }
    }

    /**
     * Resolves direct master stream URLs for special article pages (like BBC News articles)
     * where yt-dlp's default extractor cannot locate Next.js embedded clips.
     */
    suspend fun resolveDirectStreamIfSpecial(url: String): String = withContext(Dispatchers.IO) {
        val clean = url.trim()
        if (clean.contains("bbc.com/") && clean.contains("/articles/")) {
            try {
                val resolved = resolveBbcArticleStream(clean)
                if (!resolved.isNullOrBlank()) {
                    Log.i(TAG, "Resolved BBC article video stream: $resolved")
                    return@withContext resolved
                }
            } catch (e: Exception) {
                Log.w(TAG, "BBC resolver fallback to original url: ${e.message}")
            }
        } else if (clean.contains("linkedin.com") || clean.contains("licdn.com") || clean.contains("lnkd.in")) {
            try {
                val resolved = resolveLinkedInVideoStream(clean)
                if (!resolved.isNullOrBlank()) {
                    Log.i(TAG, "Resolved LinkedIn video stream: $resolved")
                    return@withContext resolved
                }
            } catch (e: Exception) {
                Log.w(TAG, "LinkedIn resolver fallback to original url: ${e.message}")
            }
        }
        return@withContext clean
    }

    /**
     * Resolves direct video stream URL for LinkedIn posts / feed updates / short links.
     * Extracts high-quality MP4 / HLS streams hosted on dms.licdn.com.
     */
    suspend fun resolveLinkedInVideoStream(rawUrl: String): String? = withContext(Dispatchers.IO) {
        val clean = rawUrl.trim()
        if (clean.contains("dms.licdn.com") || (clean.endsWith(".mp4") && clean.contains("licdn.com"))) {
            return@withContext clean
        }

        val userAgents = listOf(
            "LinkedInBot/1.0 (compatible; Mozilla/5.0; Apache-HttpClient +http://www.linkedin.com)",
            "WhatsApp/2.24.16.76 A",
            "facebookexternalhit/1.3 (+http://www.facebook.com/externalhit_uatext.php)",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        )

        try {
            // 1. Follow redirects safely using GET (some shorteners reject HEAD)
            var currentUrl = clean
            for (step in 0 until 6) {
                val u = java.net.URL(currentUrl)
                val redirConn = (u.openConnection() as java.net.HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8000
                    readTimeout = 8000
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", userAgents[0])
                }
                val code = redirConn.responseCode
                val loc = redirConn.getHeaderField("Location")
                redirConn.disconnect()
                if (code in 300..399 && !loc.isNullOrBlank()) {
                    currentUrl = if (loc.startsWith("http")) loc else java.net.URL(u, loc).toString()
                } else {
                    break
                }
            }

            // 2. Try multiple crawler/browser User-Agents until we extract a valid stream
            for (ua in userAgents) {
                try {
                    val conn = (java.net.URL(currentUrl).openConnection() as java.net.HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 10000
                        readTimeout = 12000
                        setRequestProperty("User-Agent", ua)
                        setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                        setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                    }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val html = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    conn.disconnect()
                    if (code !in 200..299 || html.isBlank()) continue

                    val extracted = extractLinkedInStreamFromHtml(html)
                    if (!extracted.isNullOrBlank()) {
                        return@withContext extracted
                    }
                } catch (uaEx: Exception) {
                    Log.w(TAG, "LinkedIn fetch failed with UA=$ua: ${uaEx.message}")
                }
            }
            null
        } catch (e: Exception) {
            Log.e(TAG, "Failed to resolve LinkedIn stream: ${e.message}", e)
            null
        }
    }

    private fun extractLinkedInStreamFromHtml(html: String): String? {
        val candidates = mutableListOf<String>()

        // A. data-sources JSON array
        val dsRegex = Regex("""data-sources\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in dsRegex.findAll(html)) {
            val decoded = unescapeHtmlAndJson(m.groupValues[1])
            val srcRegex = Regex("""["']src["']\s*:\s*["']([^"']+)["']""")
            for (s in srcRegex.findAll(decoded)) {
                val u = unescapeHtmlAndJson(s.groupValues[1])
                if (u.startsWith("http")) candidates.add(u)
            }
        }

        // B. OpenGraph video meta tags
        val ogRegex = Regex("""<meta\s+[^>]*property=["']og:video(?::secure_url|:url)?["'][^>]*content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in ogRegex.findAll(html)) {
            val u = unescapeHtmlAndJson(m.groupValues[1])
            if (u.startsWith("http")) candidates.add(u)
        }

        // C. JSON-LD contentUrl / embedUrl
        val jsonLdRegex = Regex("""["']contentUrl["']\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        for (m in jsonLdRegex.findAll(html)) {
            val u = unescapeHtmlAndJson(m.groupValues[1])
            if (u.startsWith("http")) candidates.add(u)
        }

        // D. Direct licdn.com video/playlist URLs in page HTML/scripts
        val licdnRegex = Regex("""(https://(?:dms|dms-uploads|media)\.licdn\.com/[^"'\s<>\]+(?:mp4|m3u8|playlist/vid)[^"'\s<>\]*)""", RegexOption.IGNORE_CASE)
        for (m in licdnRegex.findAll(html)) {
            val u = unescapeHtmlAndJson(m.groupValues[1])
            if (u.startsWith("http")) candidates.add(u)
        }

        if (candidates.isEmpty()) return null
        // Prefer direct MP4 over HLS m3u8
        return candidates.firstOrNull { it.contains(".mp4", ignoreCase = true) || it.contains("/mp4-", ignoreCase = true) }
            ?: candidates.firstOrNull { it.contains(".m3u8", ignoreCase = true) }
            ?: candidates.firstOrNull()
    }

    /**
     * Direct InnerTube API fallback for YouTube / YouTube Shorts when yt-dlp hits bot-check.
     * Queries youtubei/v1/player using ANDROID_VR / IOS clients for a direct MP4 or HLS stream.
     */
    suspend fun resolveYouTubeStreamFallback(rawUrl: String): String? = withContext(Dispatchers.IO) {
        val videoId = extractYouTubeVideoId(rawUrl) ?: return@withContext null
        val clients = listOf(
            Triple("ANDROID_VR", "1.60.19", "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"),
            Triple("IOS", "19.29.1", "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)")
        )
        for ((cName, cVer, ua) in clients) {
            try {
                val apiUrl = java.net.URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                val conn = (apiUrl.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10000
                    readTimeout = 10000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("User-Agent", ua)
                }
                val body = """{"videoId":"$videoId","context":{"client":{"clientName":"$cName","clientVersion":"$cVer","hl":"en","gl":"US"}}}"""
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode !in 200..299) {
                    conn.disconnect()
                    continue
                }
                val resp = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()
                val json = org.json.JSONObject(resp)
                val streamingData = json.optJSONObject("streamingData") ?: continue
                val hls = streamingData.optString("hlsManifestUrl")
                if (hls.isNotBlank() && hls.startsWith("http")) {
                    return@withContext hls
                }
                val formats = streamingData.optJSONArray("formats")
                if (formats != null && formats.length() > 0) {
                    // Pick highest quality progressive format with direct url
                    for (i in formats.length() - 1 downTo 0) {
                        val f = formats.optJSONObject(i) ?: continue
                        val u = f.optString("url")
                        if (u.isNotBlank() && u.startsWith("http")) {
                            return@withContext u
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "InnerTube $cName fallback failed: ${e.message}")
            }
        }
        null
    }

    private fun extractYouTubeVideoId(url: String): String? {
        return try {
            val uri = Uri.parse(url.trim())
            when {
                url.contains("youtu.be/") -> url.substringAfter("youtu.be/").substringBefore("?").substringBefore("/").takeIf { it.isNotBlank() }
                url.contains("/shorts/") -> url.substringAfter("/shorts/").substringBefore("?").substringBefore("/").takeIf { it.isNotBlank() }
                else -> uri.getQueryParameter("v")?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun unescapeHtmlAndJson(input: String): String {
        return input.replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("\\u0026", "&").replace("\\u002F", "/").replace("\\u002f", "/")
            .replace("\\/", "/")
    }

    /**
     * Direct high-speed streaming HTTP download engine.
     * Serves as reliable fallback when yt-dlp cannot parse direct CDN media streams.
     */
    fun downloadDirectHttp(
        url: String,
        outputFile: File,
        onProgress: (Float) -> Unit
    ): Boolean {
        var conn: java.net.HttpURLConnection? = null
        try {
            conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 30000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code !in 200..299) return false
            val totalLength = conn.contentLengthLong
            outputFile.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                outputFile.outputStream().use { output ->
                    val buffer = ByteArray(32768)
                    var bytesRead: Int
                    var totalRead = 0L
                    var lastProgressUpdate = 0L
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        val now = System.currentTimeMillis()
                        if (totalLength > 0 && now - lastProgressUpdate > 250) {
                            lastProgressUpdate = now
                            val prog = (totalRead * 100f / totalLength).coerceIn(0f, 99f)
                            onProgress(prog)
                        }
                    }
                }
            }
            onProgress(100f)
            return outputFile.exists() && outputFile.length() > 0L
        } catch (e: Exception) {
            Log.e(TAG, "Direct HTTP download error: ${e.message}", e)
            outputFile.delete()
            return false
        } finally {
            conn?.disconnect()
        }
    }

    private fun resolveBbcArticleStream(articleUrl: String): String? {
        val conn = java.net.URL(articleUrl).openConnection() as java.net.HttpURLConnection
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        conn.connectTimeout = 10000
        conn.readTimeout = 10000
        val html = conn.inputStream.bufferedReader().use { it.readText() }

        val versionRegex = Regex("[\"']versionId[\"']\\s*:\\s*[\"']([a-zA-Z0-9]+)[\"']")
        val vpidMatch = versionRegex.find(html) ?: Regex("[\"']vpid[\"']\\s*:\\s*[\"']([a-zA-Z0-9]+)[\"']").find(html)
        val vpid = vpidMatch?.groupValues?.get(1) ?: return null

        val mediaSelectorUrl = "https://open.live.bbc.co.uk/mediaselector/6/select/version/2.0/mediaset/pc/vpid/$vpid/format/json"
        val mConn = java.net.URL(mediaSelectorUrl).openConnection() as java.net.HttpURLConnection
        mConn.setRequestProperty("User-Agent", "Mozilla/5.0")
        mConn.connectTimeout = 10000
        mConn.readTimeout = 10000
        val jsonStr = mConn.inputStream.bufferedReader().use { it.readText() }
        val root = org.json.JSONObject(jsonStr)
        val mediaArr = root.optJSONArray("media") ?: return null
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            val connArr = m.optJSONArray("connection") ?: continue
            for (j in 0 until connArr.length()) {
                val c = connArr.getJSONObject(j)
                val href = c.optString("href")
                if (href.contains(".m3u8")) {
                    return href
                }
            }
        }
        return null
    }

    /** Internal app storage: 100% writable by Linux subprocess on all Android versions */
    fun getDownloadDir(context: Context): File {
        val internalDir = File(context.filesDir, "downloads")
        if (!internalDir.exists()) internalDir.mkdirs()
        return internalDir
    }

    private fun sanitizeFilename(name: String): String {
        return name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
    }

    /**
     * Saves downloaded media file to user-accessible public storage.
     * Uses MediaStore.Downloads on Android 10+ (API 29+) so the file shows immediately
     * in Downloads, Gallery, Videos, and Files without requiring WRITE_EXTERNAL_STORAGE.
     * Falls back to public directory on Android 9 and below.
     *
     * Returns the final file path/URI or null.
     */
    fun saveToPublicStorage(context: Context, sourceFile: File, isAudio: Boolean): String? {
        if (!sourceFile.exists() || sourceFile.length() == 0L) return null

        val cleanName = sanitizeFilename(sourceFile.name)
        val ext = sourceFile.extension.lowercase()
        val mimeType = when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "webm" -> if (isAudio) "audio/webm" else "video/webm"
            "mkv" -> "video/x-matroska"
            else -> if (isAudio) "audio/mp4" else "video/mp4"
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relPath = if (isAudio) "${Environment.DIRECTORY_MUSIC}/KMB Downloader" else "${Environment.DIRECTORY_MOVIES}/KMB Downloader"
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, cleanName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val collectionUri = if (isAudio) {
                    MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val itemUri = resolver.insert(collectionUri, contentValues)
                if (itemUri != null) {
                    resolver.openOutputStream(itemUri).use { outStream ->
                        if (outStream != null) {
                            FileInputStream(sourceFile).use { inStream ->
                                inStream.copyTo(outStream)
                            }
                        }
                    }

                    contentValues.clear()
                    contentValues.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(itemUri, contentValues, null, null)

                    Log.i(TAG, "Saved to MediaStore: $itemUri")
                    try { sourceFile.delete() } catch (_: Throwable) {}
                    return itemUri.toString()
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "MediaStore insert failed, falling back to file copy: ${e.message}")
        }

        // Fallback for Android 9 and below, or if MediaStore insertion encountered an issue:
        try {
            val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val kmbDir = File(publicDir, "KMBDownloader")
            if (!kmbDir.exists()) kmbDir.mkdirs()
            val targetFile = File(kmbDir, cleanName)

            FileInputStream(sourceFile).use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                }
            }

            scanMediaFile(context, targetFile)
            Log.i(TAG, "Saved to public directory: ${targetFile.absolutePath}")
            try { sourceFile.delete() } catch (_: Throwable) {}
            return targetFile.absolutePath
        } catch (e: Throwable) {
            Log.e(TAG, "Fallback save failed: ${e.message}")
        }

        return sourceFile.absolutePath
    }

    fun scanMediaFile(context: Context, file: File) {
        try {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(file.absolutePath),
                null, null
            )
        } catch (e: Exception) {
            Log.w(TAG, "Media scan failed: ${e.message}")
        }
    }

    suspend fun updateEngine(context: Context): Result<String> {
        return try {
            val status = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel._STABLE)
            Result.success(status?.name ?: "Updated")
        } catch (e: Exception) {
            Log.e(TAG, "Engine update failed", e)
            Result.failure(e)
        }
    }

    fun cancelDownload(processId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (e: Exception) {
            Log.w(TAG, "Cancel failed for $processId: ${e.message}")
        }
    }
}
