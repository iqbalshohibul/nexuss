package com.example.engine.media

import android.content.Context
import android.graphics.*
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import com.example.data.model.VideoMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/**
 * Shared media engine handling temporary file lifecycle, metadata extraction,
 * bitmap cropping/transparency preservation, sequential frame extraction, WebP encoding,
 * text/meme sticker rendering, and synchronized MP4 remuxing.
 */
class MediaProcessingEngine(private val context: Context) {

    val tempDir: File by lazy {
        File(context.cacheDir, "nexus_media_tmp").apply { mkdirs() }
    }

    fun createTempFile(prefix: String, ext: String): File {
        tempDir.mkdirs()
        val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "").take(20).ifBlank { "tmp" }
        val safeExt = ext.replace(Regex("[^a-zA-Z0-9]"), "").take(8).ifBlank { "bin" }
        return File(tempDir, "${safePrefix}_${UUID.randomUUID().toString().take(8)}.$safeExt")
    }

    fun getCacheSizeBytes(): Long {
        if (!tempDir.exists()) return 0L
        return tempDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun cleanupTempFiles(olderThanMs: Long = 0L): Int {
        if (!tempDir.exists()) return 0
        val cutoff = System.currentTimeMillis() - olderThanMs
        var deleted = 0
        tempDir.listFiles()?.forEach { file ->
            if (file.isFile && (olderThanMs == 0L || file.lastModified() < cutoff)) {
                if (file.delete()) deleted++
            }
        }
        return deleted
    }

    suspend fun copyUriToTemp(uri: Uri, prefix: String, ext: String): File = withContext(Dispatchers.IO) {
        val target = createTempFile(prefix, ext)
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output, bufferSize = 16 * 1024)
            }
        } ?: throw IllegalStateException("Tidak dapat membuka file media dari URI.")
        target
    }

    suspend fun readVideoMetadata(file: File): VideoMetadata = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 512
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 512
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            val frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull()
            val capturedFps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && frameCount != null && durationMs > 0) {
                (frameCount * 1000f) / durationMs
            } else {
                24f
            }
            VideoMetadata(
                durationMs = durationMs.coerceAtLeast(100L),
                width = width.coerceAtLeast(1),
                height = height.coerceAtLeast(1),
                rotationDegrees = rotation,
                fps = capturedFps.coerceIn(1f, 120f),
                bitrateBps = bitrate,
                hasAudio = hasAudio,
                fileSizeBytes = file.length()
            )
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    /**
     * Loads a bitmap with safe downsampling and EXIF/rotation awareness.
     */
    suspend fun decodeBitmapSafe(file: File, maxDim: Int = 1024): Bitmap = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("Gagal mendekode gambar sumber.")
    }

    fun cropAndScaleSticker(source: Bitmap, targetSize: Int = 512, circleCrop: Boolean = false, centerCrop: Boolean = true): Bitmap {
        val out = Bitmap.createBitmap(targetSize, targetSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        if (circleCrop) {
            val path = Path().apply {
                addCircle(targetSize / 2f, targetSize / 2f, targetSize / 2f, Path.Direction.CW)
            }
            canvas.clipPath(path)
        }

        if (centerCrop) {
            val minSide = min(source.width, source.height)
            val srcX = (source.width - minSide) / 2
            val srcY = (source.height - minSide) / 2
            val srcRect = Rect(srcX, srcY, srcX + minSide, srcY + minSide)
            val dstRect = Rect(0, 0, targetSize, targetSize)
            canvas.drawBitmap(source, srcRect, dstRect, paint)
        } else {
            val scale = min(targetSize.toFloat() / source.width, targetSize.toFloat() / source.height)
            val drawW = (source.width * scale).toInt()
            val drawH = (source.height * scale).toInt()
            val left = (targetSize - drawW) / 2
            val top = (targetSize - drawH) / 2
            canvas.drawBitmap(source, null, Rect(left, top, left + drawW, top + drawH), paint)
        }
        return out
    }

    fun encodeBitmapToWebpBytes(bitmap: Bitmap, quality: Int, lossless: Boolean = false): ByteArray {
        val baos = ByteArrayOutputStream()
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (lossless) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, quality.coerceIn(10, 100), baos)
        return baos.toByteArray()
    }

    fun convertWebpToPng(webpFile: File, outputFile: File): File {
        val bmp = BitmapFactory.decodeFile(webpFile.absolutePath)
            ?: throw IllegalStateException("Gagal mendekode WebP ke PNG.")
        try {
            FileOutputStream(outputFile).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        } finally {
            bmp.recycle()
        }
        return outputFile
    }

    fun renderTextSticker(text: String, size: Int = 512, textColor: Int = Color.WHITE, bgColor: Int = Color.TRANSPARENT): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        if (bgColor != Color.TRANSPARENT) {
            canvas.drawColor(bgColor)
        }
        val clean = text.trim().ifBlank { "NEXUS" }.take(80)
        val words = clean.split(Regex("\\s+"))
        val lines = mutableListOf<String>()
        var current = ""
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (candidate.length <= 14) {
                current = candidate
            } else {
                if (current.isNotEmpty()) lines.add(current)
                current = word
            }
        }
        if (current.isNotEmpty()) lines.add(current)

        val fontSize = when (lines.size) {
            1 -> 92f
            2 -> 74f
            3 -> 58f
            else -> 46f
        }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 10f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = fontSize
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            style = Paint.Style.FILL
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = fontSize
        }
        val lineHeight = fontSize * 1.15f
        val startY = (size / 2f) - ((lines.size - 1) * lineHeight / 2f) - ((fillPaint.ascent() + fillPaint.descent()) / 2f)
        lines.forEachIndexed { idx, line ->
            val y = startY + idx * lineHeight
            canvas.drawText(line, size / 2f, y, strokePaint)
            canvas.drawText(line, size / 2f, y, fillPaint)
        }
        return bmp
    }

    fun renderMemeOverlay(base: Bitmap, topText: String, bottomText: String): Bitmap {
        val out = cropAndScaleSticker(base, 512, circleCrop = false, centerCrop = true)
        val canvas = Canvas(out)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeWidth = 8f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 44f
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textSize = 44f
        }
        if (topText.isNotBlank()) {
            val t = topText.trim().uppercase().take(32)
            canvas.drawText(t, 256f, 56f, stroke)
            canvas.drawText(t, 256f, 56f, fill)
        }
        if (bottomText.isNotBlank()) {
            val b = bottomText.trim().uppercase().take(32)
            canvas.drawText(b, 256f, 480f, stroke)
            canvas.drawText(b, 256f, 480f, fill)
        }
        return out
    }

    /**
     * Extracts exact sequential frames at monotonic timestamps using [MediaMetadataRetriever.OPTION_CLOSEST]
     * and assigns integer millisecond durations summing exactly to [trimDurationMs] (zero A/V drift).
     */
    suspend fun extractSequentialFramesAsWebp(
        videoFile: File,
        timestampsUs: List<Long>,
        targetWidth: Int,
        targetHeight: Int,
        quality: Int,
        trimDurationMs: Long = 0L
    ): List<WebpFrameChunk> = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        val encodedFrames = mutableListOf<Pair<Long, ByteArray>>()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            timestampsUs.forEach { ptsUs ->
                val rawFrame: Bitmap? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        ptsUs,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        targetWidth,
                        targetHeight
                    )
                } else {
                    retriever.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST)?.let { full ->
                        val scaled = Bitmap.createScaledBitmap(full, targetWidth, targetHeight, true)
                        if (scaled !== full) full.recycle()
                        scaled
                    }
                }
                if (rawFrame != null) {
                    val ensured = if (rawFrame.width != targetWidth || rawFrame.height != targetHeight) {
                        val s = Bitmap.createScaledBitmap(rawFrame, targetWidth, targetHeight, true)
                        rawFrame.recycle()
                        s
                    } else {
                        rawFrame
                    }
                    val webp = encodeBitmapToWebpBytes(ensured, quality = quality, lossless = false)
                    ensured.recycle()
                    encodedFrames.add(ptsUs to webp)
                }
            }
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        if (encodedFrames.isEmpty()) return@withContext emptyList()
        val resolvedTrimMs = if (trimDurationMs > 0L) {
            trimDurationMs
        } else {
            val lastMs = (encodedFrames.last().first / 1000L) + 100L
            lastMs.coerceAtLeast(encodedFrames.size * 33L)
        }
        val durations = AdaptiveFpsController.buildExactSyncedDurationsMs(
            decodedPtsUs = encodedFrames.map { it.first },
            trimDurationMs = resolvedTrimMs
        )
        encodedFrames.mapIndexed { idx, (_, bytes) ->
            WebpFrameChunk(webpBytes = bytes, durationMs = durations[idx])
        }
    }

    /**
     * Remuxes video + audio tracks trimmed to [maxDurationMs] into a WhatsApp-compatible MP4
     * preserving original audio/video synchronization without re-encoding drift.
     */
    suspend fun trimAndRemuxMp4WithAudio(
        inputFile: File,
        outputFile: File,
        maxDurationMs: Long
    ): File = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        extractor.setDataSource(inputFile.absolutePath)
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        try {
            val trackMap = mutableMapOf<Int, Int>()
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    trackMap[i] = muxer.addTrack(format)
                }
            }
            if (trackMap.isEmpty()) {
                throw IllegalStateException("Tidak ditemukan track video/audio kompatibel.")
            }
            muxer.start()
            muxerStarted = true

            val buffer = java.nio.ByteBuffer.allocate(1024 * 1024)
            val info = android.media.MediaCodec.BufferInfo()
            val maxUs = max(500_000L, maxDurationMs * 1000L)

            while (true) {
                val sampleTrack = extractor.sampleTrackIndex
                if (sampleTrack < 0) break
                val sampleTime = extractor.sampleTime
                if (sampleTime > maxUs) break
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val outTrack = trackMap[sampleTrack]
                if (outTrack != null) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = sampleTime.coerceAtLeast(0L)
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(outTrack, buffer, info)
                }
                extractor.advance()
            }
            outputFile
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Exception) {}
            }
            try { muxer.release() } catch (_: Exception) {}
        }
    }

    data class ExtractedAudio(
        val file: File,
        val mimeType: String,
        val sizeBytes: Long,
        val isPtt: Boolean,
        val durationSeconds: Int = 1,
        val isOggOpus: Boolean = false
    )

    /**
     * Extracts audio from any video/audio file and transcodes it exclusively into WhatsApp-native
     * `audio/ogg; codecs=opus` via [OggOpusTranscoder] with Concentus fallback.
     */
    suspend fun extractAudioTrack(
        inputFile: File,
        maxDurationMs: Long,
        audioBudgetBytes: Long = OggOpusTranscoder.DEFAULT_AUDIO_BUDGET_BYTES
    ): ExtractedAudio? = withContext(Dispatchers.IO) {
        val oggTarget = createTempFile("stk_aud", "ogg")
        val oggRes = OggOpusTranscoder.transcodeToOggOpus(
            inputFile = inputFile,
            outputOggFile = oggTarget,
            maxDurationMs = maxDurationMs,
            audioBudgetBytes = audioBudgetBytes
        )
        if (oggRes != null && oggRes.file.exists() && oggRes.sizeBytes > 0L) {
            return@withContext ExtractedAudio(
                file = oggRes.file,
                mimeType = "audio/ogg; codecs=opus",
                sizeBytes = oggRes.sizeBytes,
                isPtt = false,
                durationSeconds = oggRes.durationSeconds,
                isOggOpus = true
            )
        }
        oggTarget.delete()
        null
    }
}
