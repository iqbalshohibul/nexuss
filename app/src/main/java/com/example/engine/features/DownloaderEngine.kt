package com.example.engine.features

import com.example.data.repository.NexusRepository
import com.example.engine.core.WhatsAppBackendClient
import com.example.engine.media.MediaProcessingEngine
import com.example.security.SecurityUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.util.concurrent.TimeUnit

data class DownloadOutcome(
    val success: Boolean,
    val platform: String,
    val filePath: String? = null,
    val sizeBytes: Long = 0L,
    val message: String
)

/**
 * Modular legal Downloader Engine.
 * - Direct media URLs are fetched locally via SSRF-guarded OkHttp with size/timeout limits.
 * - Platform URLs (YouTube, TikTok, Instagram, Facebook, X, Reddit, Pinterest) are routed
 *   through the configured companion backend provider without bypassing DRM, auth, or paywalls.
 */
class DownloaderEngine(
    private val repo: NexusRepository,
    private val media: MediaProcessingEngine,
    private val backend: WhatsAppBackendClient
) {
    fun detectPlatform(rawUrl: String): String {
        val host = try {
            URI(rawUrl.trim()).host?.lowercase().orEmpty()
        } catch (_: Exception) {
            return "UNKNOWN"
        }
        return when {
            host.contains("youtube.com") || host.contains("youtu.be") -> "YOUTUBE"
            host.contains("tiktok.com") -> "TIKTOK"
            host.contains("instagram.com") -> "INSTAGRAM"
            host.contains("facebook.com") || host.contains("fb.watch") -> "FACEBOOK"
            host.contains("twitter.com") || host.contains("x.com") -> "TWITTER"
            host.contains("reddit.com") || host.contains("redd.it") -> "REDDIT"
            host.contains("pinterest.com") || host.contains("pin.it") -> "PINTEREST"
            else -> "DIRECT"
        }
    }

    suspend fun download(
        rawUrl: String,
        audioOnly: Boolean = false,
        onProgress: ((Float) -> Unit)? = null
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        val settings = repo.getSettings()
        if (!settings.downloaderEnabled) {
            return@withContext DownloadOutcome(false, "UNKNOWN", message = "Modul Downloader sedang nonaktif.")
        }
        val cleanUrl = rawUrl.trim()
        if (!SecurityUtils.isValidExternalUrl(cleanUrl)) {
            return@withContext DownloadOutcome(false, "UNKNOWN", message = "URL tidak valid atau diarahkan ke jaringan lokal/terbatas.")
        }

        val platform = detectPlatform(cleanUrl)
        val platformAllowed = when (platform) {
            "YOUTUBE" -> settings.dlYoutube
            "TIKTOK" -> settings.dlTiktok
            "INSTAGRAM" -> settings.dlInstagram
            "FACEBOOK" -> settings.dlFacebook
            "TWITTER" -> settings.dlTwitter
            "REDDIT" -> settings.dlReddit
            "PINTEREST" -> settings.dlPinterest
            "DIRECT" -> settings.dlDirectUrl
            else -> false
        }
        if (!platformAllowed) {
            return@withContext DownloadOutcome(false, platform, message = "Platform $platform dinonaktifkan di Downloader Settings.")
        }

        if (platform != "DIRECT") {
            val backendRes = backend.requestMediaDownload(platform, cleanUrl, audioOnly)
            return@withContext if (backendRes.ok) {
                DownloadOutcome(true, platform, message = "Permintaan $platform dikirim ke provider backend.")
            } else {
                DownloadOutcome(
                    false,
                    platform,
                    message = "Provider $platform belum tersedia (${backendRes.message}). Tidak melewati DRM/autentikasi."
                )
            }
        }

        // Direct media download with strict size limit, timeout, and temp file cleanup
        val timeoutSec = settings.downloaderTimeoutSec.coerceIn(10, 180).toLong()
        val maxBytes = settings.downloaderMaxSizeMb.toLong() * 1024L * 1024L
        val client = OkHttpClient.Builder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .build()

        val ext = cleanUrl.substringBefore('?').substringAfterLast('.', "bin").take(6)
        var targetFile: File? = null
        try {
            val req = Request.Builder().url(cleanUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext DownloadOutcome(false, "DIRECT", message = "Gagal mengunduh (HTTP ${resp.code}).")
                }
                val body = resp.body ?: return@withContext DownloadOutcome(false, "DIRECT", message = "Respons kosong.")
                val contentLength = body.contentLength()
                if (contentLength > maxBytes) {
                    return@withContext DownloadOutcome(
                        false,
                        "DIRECT",
                        message = "Ukuran file (${contentLength / (1024 * 1024)} MB) melebihi batas ${settings.downloaderMaxSizeMb} MB."
                    )
                }

                targetFile = media.createTempFile("dl", ext)
                var copied = 0L
                val buf = ByteArray(16 * 1024)
                body.byteStream().use { input ->
                    FileOutputStream(targetFile).use { out ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            copied += read
                            if (copied > maxBytes) {
                                throw IllegalStateException("Melebihi batas ukuran ${settings.downloaderMaxSizeMb} MB.")
                            }
                            out.write(buf, 0, read)
                            if (contentLength > 0 && onProgress != null) {
                                onProgress((copied.toFloat() / contentLength).coerceIn(0f, 1f))
                            }
                        }
                    }
                }
                repo.log("INFO", "Downloader", "Unduhan langsung selesai: ${copied / 1024} KB")
                DownloadOutcome(true, "DIRECT", targetFile?.absolutePath, copied, "Unduhan berhasil (${copied / 1024} KB).")
            }
        } catch (e: Exception) {
            targetFile?.delete()
            repo.log("ERROR", "Downloader", "Gagal download URL langsung: ${e.message}")
            DownloadOutcome(false, "DIRECT", message = "Gagal mengunduh: ${e.message}")
        }
    }
}
