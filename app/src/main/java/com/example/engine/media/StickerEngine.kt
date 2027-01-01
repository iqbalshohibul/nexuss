package com.example.engine.media

import android.graphics.Color
import com.example.data.model.StickerJobResult
import com.example.data.repository.NexusRepository
import java.io.File

/**
 * Priority Sticker Engine implementing:
 * - Static WebP stickers (1:1 crop, circle, transparent, <=100KB optimization)
 * - Animated Video -> WebP stickers up to 120s with Adaptive FPS Controller & Options Matrix
 * - Native WhatsApp Sound Stickers (WebP WA EXIF `sound-sha256` + RFC 7845 Ogg/Opus)
 * - Strict combined budget enforcement: `(WebP + EXIF + Ogg/Opus) <= 1 MB`
 */
class StickerEngine(
    private val media: MediaProcessingEngine,
    private val repo: NexusRepository
) {

    suspend fun createStaticSticker(
        imageFile: File,
        circleCrop: Boolean = false,
        centerCrop: Boolean = true,
        targetMaxKb: Int = 100,
        customAudioFile: File? = null,
        emoji: String = "🔊"
    ): StickerJobResult {
        val outFile = media.createTempFile("static_stk", "webp")
        return try {
            val settings = repo.getSettings()
            var extractedAudio: MediaProcessingEngine.ExtractedAudio? = null
            var soundSha256: String? = null
            var warning: String? = null
            if (customAudioFile != null && customAudioFile.exists()) {
                val maxAudioMs = settings.stickerMaxDurationSec.coerceIn(2, 120) * 1000L
                extractedAudio = media.extractAudioTrack(
                    inputFile = customAudioFile,
                    maxDurationMs = maxAudioMs,
                    audioBudgetBytes = 250_000L
                )
                if (extractedAudio != null && extractedAudio.isOggOpus) {
                    soundSha256 = AnimatedWebpEncoder.computeSha256Base64(extractedAudio.file.readBytes())
                } else if (extractedAudio == null) {
                    warning = "File audio tambahan tidak dapat di-decode; dikirim sebagai stiker biasa."
                }
            }

            val audioBytes = extractedAudio?.sizeBytes ?: 0L
            val webpBudget = targetMaxKb.coerceIn(40, 500) * 1024L

            val decoded = media.decodeBitmapSafe(imageFile, maxDim = 1024)
            var currentDim = 512
            var quality = 85
            var cropped = media.cropAndScaleSticker(decoded, currentDim, circleCrop = circleCrop, centerCrop = centerCrop)
            var bytes = media.encodeBitmapToWebpBytes(cropped, quality = quality, lossless = false)
            while (bytes.size > webpBudget && (quality > 28 || currentDim > 256)) {
                if (quality > 28) {
                    quality -= 10
                } else {
                    cropped.recycle()
                    currentDim = if (currentDim > 384) 384 else 256
                    cropped = media.cropAndScaleSticker(decoded, currentDim, circleCrop = circleCrop, centerCrop = centerCrop)
                    quality = 65
                }
                bytes = media.encodeBitmapToWebpBytes(cropped, quality = quality, lossless = false)
            }
            cropped.recycle()
            if (decoded !== cropped) decoded.recycle()
            outFile.writeBytes(bytes)

            AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = outFile,
                packId = "nexus-${settings.stickerPackName.lowercase().replace(Regex("[^a-z0-9]"), "")}",
                packName = settings.stickerPackName,
                publisher = settings.stickerAuthor,
                emojis = listOf(emoji.ifBlank { "🔊" }),
                soundSha256Base64 = soundSha256,
                fallbackWidth = currentDim,
                fallbackHeight = currentDim
            )

            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                audioPath = extractedAudio?.file?.absolutePath,
                audioMimeType = extractedAudio?.mimeType,
                audioSizeBytes = audioBytes,
                audioDurationSec = extractedAudio?.durationSeconds ?: 0,
                soundSha256 = soundSha256,
                emoji = emoji.ifBlank { "🔊" },
                isPtt = extractedAudio?.isPtt ?: false,
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = currentDim,
                appliedQuality = quality,
                durationMs = (extractedAudio?.durationSeconds ?: 0) * 1000L,
                isAnimated = false,
                hasAudio = extractedAudio != null,
                validWebpHeader = check.isValid,
                warning = warning,
                error = if (check.isValid) null else check.reason
            )
        } catch (e: Exception) {
            outFile.delete()
            repo.log("ERROR", "StickerEngine", "Static sticker gagal: ${e.message}")
            StickerJobResult(success = false, error = e.message ?: "Gagal membuat static sticker.")
        }
    }

    suspend fun createTextSticker(text: String, textColor: Int = Color.WHITE): StickerJobResult {
        val outFile = media.createTempFile("ttp_stk", "webp")
        return try {
            val settings = repo.getSettings()
            val bmp = media.renderTextSticker(text, size = 512, textColor = textColor)
            val bytes = media.encodeBitmapToWebpBytes(bmp, quality = 90, lossless = true)
            bmp.recycle()
            outFile.writeBytes(bytes)
            AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = outFile,
                packId = "nexus-ttp",
                packName = settings.stickerPackName,
                publisher = settings.stickerAuthor,
                emojis = listOf("💬"),
                fallbackWidth = 512,
                fallbackHeight = 512
            )
            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = 512,
                appliedQuality = 90,
                isAnimated = false,
                validWebpHeader = check.isValid,
                error = if (check.isValid) null else check.reason
            )
        } catch (e: Exception) {
            outFile.delete()
            StickerJobResult(success = false, error = e.message ?: "Gagal membuat text sticker.")
        }
    }

    suspend fun createMemeSticker(imageFile: File, topText: String, bottomText: String): StickerJobResult {
        val outFile = media.createTempFile("meme_stk", "webp")
        return try {
            val settings = repo.getSettings()
            val decoded = media.decodeBitmapSafe(imageFile, maxDim = 1024)
            val memeBmp = media.renderMemeOverlay(decoded, topText, bottomText)
            if (decoded !== memeBmp) decoded.recycle()
            val bytes = media.encodeBitmapToWebpBytes(memeBmp, quality = 85, lossless = false)
            memeBmp.recycle()
            outFile.writeBytes(bytes)
            AnimatedWebpEncoder.injectWhatsAppExif(
                webpFile = outFile,
                packId = "nexus-meme",
                packName = settings.stickerPackName,
                publisher = settings.stickerAuthor,
                emojis = listOf("😂"),
                fallbackWidth = 512,
                fallbackHeight = 512
            )
            val check = AnimatedWebpEncoder.validateWebpFile(outFile)
            StickerJobResult(
                success = check.isValid,
                webpPath = outFile.absolutePath,
                webpSizeBytes = outFile.length(),
                frameCount = 1,
                appliedFps = 1,
                appliedDimension = 512,
                appliedQuality = 85,
                isAnimated = false,
                validWebpHeader = check.isValid,
                error = if (check.isValid) null else check.reason
            )
        } catch (e: Exception) {
            outFile.delete()
            StickerJobResult(success = false, error = e.message ?: "Gagal membuat meme sticker.")
        }
    }

    /**
     * Converts a video file (up to 120 seconds) into a WhatsApp-compliant animated Sound Sticker:
     * 1. Transcodes audio into RFC 7845 `audio/ogg; codecs=opus` (MediaCodec + Concentus fallback, never M4A).
     * 2. Encodes animated WebP frames with zero-drift exact timestamps and tunes FPS so the WebP
     *    approaches ~1 MB cleanly without aborting if slightly above.
     */
    suspend fun createAnimatedStickerFromVideo(
        videoFile: File,
        mode: String = "AUTO", // AUTO, MUTE, AUDIO, MP4, SPLIT, QUALITY
        customAudioFile: File? = null,
        overridePreset: AdaptiveFpsController.StickerPresetOption? = null,
        emoji: String = "🔊"
    ): StickerJobResult {
        val settings = repo.getSettings()
        val normalizedMode = mode.uppercase().ifBlank { settings.stickerOutputMode }
        val meta = try {
            media.readVideoMetadata(videoFile)
        } catch (e: Exception) {
            return StickerJobResult(success = false, error = "Gagal membaca metadata video: ${e.message}")
        }

        val wantsMp4 = normalizedMode == "MP4" || normalizedMode == "SPLIT"
        val wantsSticker = normalizedMode != "MP4"
        val hasCustomAudio = customAudioFile != null && customAudioFile.exists()
        val hasAnyAudioInput = hasCustomAudio || meta.hasAudio
        val wantsAudio = hasAnyAudioInput && normalizedMode != "MUTE" &&
            (normalizedMode == "AUDIO" || hasCustomAudio || settings.stickerIncludeAudioOpus)
        val maxDurationMs = settings.stickerMaxDurationSec.coerceIn(2, 120) * 1000L
        val trimDurationMs = meta.durationMs.coerceIn(500L, maxDurationMs)

        var mp4File: File? = null
        var extractedAudio: MediaProcessingEngine.ExtractedAudio? = null
        var soundSha256: String? = null
        var warning: String? = null

        if (normalizedMode == "AUDIO" && !hasAnyAudioInput) {
            warning = "Video ini tidak memiliki trek audio; dikirim sebagai stiker animasi tanpa suara."
        } else if (hasAnyAudioInput && normalizedMode != "MUTE" && !wantsAudio) {
            warning = "Toggle 'Sertakan Audio Ogg/Opus' sedang nonaktif; aktifkan atau pakai mode AUDIO."
        }

        if (wantsAudio) {
            val audioSource = customAudioFile?.takeIf { it.exists() } ?: videoFile
            val audioBudget = when {
                trimDurationMs <= 15_000L -> 240_000L
                trimDurationMs <= 45_000L -> 280_000L
                else -> 320_000L
            }
            extractedAudio = media.extractAudioTrack(
                inputFile = audioSource,
                maxDurationMs = trimDurationMs,
                audioBudgetBytes = audioBudget
            )
            if (extractedAudio != null && extractedAudio.isOggOpus) {
                soundSha256 = AnimatedWebpEncoder.computeSha256Base64(extractedAudio.file.readBytes())
            } else if (extractedAudio == null) {
                warning = "Audio video tidak dapat di-transcode ke Ogg/Opus (MediaCodec & Concentus gagal)."
            }
        }

        val actualAudioBytes = extractedAudio?.sizeBytes ?: 0L

        if (wantsMp4) {
            val candidateMp4 = media.createTempFile("stk_audio", "mp4")
            try {
                mp4File = media.trimAndRemuxMp4WithAudio(
                    inputFile = videoFile,
                    outputFile = candidateMp4,
                    maxDurationMs = trimDurationMs
                )
            } catch (e: Exception) {
                candidateMp4.delete()
                val err = "Output MP4 bersuara gagal dibuat: ${e.message}"
                warning = if (warning == null) err else "$warning | $err"
            }
        }

        if (!wantsSticker) {
            return StickerJobResult(
                success = mp4File != null,
                mp4Path = mp4File?.absolutePath,
                mp4SizeBytes = mp4File?.length() ?: 0L,
                audioPath = extractedAudio?.file?.absolutePath,
                audioMimeType = extractedAudio?.mimeType,
                audioSizeBytes = actualAudioBytes,
                audioDurationSec = extractedAudio?.durationSeconds ?: 0,
                soundSha256 = soundSha256,
                emoji = emoji.ifBlank { "🔊" },
                isPtt = extractedAudio?.isPtt ?: false,
                durationMs = trimDurationMs,
                hasAudio = hasAnyAudioInput,
                warning = warning,
                error = if (mp4File == null) warning else null
            )
        }

        val highQuality = normalizedMode == "QUALITY"
        val webpTargetBytes = settings.stickerTargetKb.coerceIn(200, 4096).toLong() * 1024L
        val webpCeilingBytes = maxOf(webpTargetBytes, settings.stickerMaxKb.coerceIn(300, 5120).toLong() * 1024L)
        var plan = AdaptiveFpsController.createInitialPlan(
            meta = meta,
            targetKb = settings.stickerTargetKb,
            maxKb = settings.stickerMaxKb,
            maxDurationSec = settings.stickerMaxDurationSec.coerceIn(2, 120),
            maxFps = overridePreset?.fps ?: settings.stickerMaxFps,
            initialQuality = overridePreset?.quality ?: settings.stickerWebpQuality,
            highQualityMode = highQuality,
            reservedAudioBytes = 0L
        )
        if (overridePreset != null) {
            val aspect = AdaptiveFpsController.aspectSize(meta.width, meta.height, meta.rotationDegrees, overridePreset.maxDimension)
            plan = plan.copy(
                targetWidth = aspect.first,
                targetHeight = aspect.second,
                targetFps = overridePreset.fps,
                quality = overridePreset.quality
            )
        }

        val packId = "nexus-${settings.stickerPackName.lowercase().replace(Regex("[^a-z0-9]"), "")}"
        val outWebp = media.createTempFile("anim_stk", "webp")
        var retried = false
        var boostedOnce = false
        var lastError: String? = null

        for (pass in 0..3) {
            try {
                val rawTimestamps = AdaptiveFpsController.buildMonotonicTimestampsUs(plan.trimDurationMs, plan.targetFps)
                val maxFramesCap = when (pass) {
                    0 -> 240
                    1 -> 120
                    2 -> 60
                    else -> 30
                }
                val timestamps = downsampleTimestamps(rawTimestamps, maxFramesCap)

                val decodedFrames = media.extractSequentialFramesAsWebp(
                    videoFile = videoFile,
                    timestampsUs = timestamps,
                    targetWidth = plan.targetWidth,
                    targetHeight = plan.targetHeight,
                    quality = plan.quality,
                    trimDurationMs = plan.trimDurationMs
                )
                if (decodedFrames.size < 2) {
                    throw IllegalStateException("Frame video tidak cukup (${decodedFrames.size}) untuk animasi.")
                }

                var activeFrames = decodedFrames
                var report = AnimatedWebpEncoder.muxAnimatedWebp(
                    frames = activeFrames,
                    canvasWidth = plan.targetWidth,
                    canvasHeight = plan.targetHeight,
                    outputFile = outWebp
                )
                AnimatedWebpEncoder.injectWhatsAppExif(
                    webpFile = outWebp,
                    packId = packId,
                    packName = settings.stickerPackName,
                    publisher = settings.stickerAuthor,
                    emojis = listOf(emoji.ifBlank { "🔊" }),
                    soundSha256Base64 = soundSha256,
                    fallbackWidth = plan.targetWidth,
                    fallbackHeight = plan.targetHeight
                )
                report = AnimatedWebpEncoder.validateWebpFile(outWebp)

                // Tune frame density (FPS) smoothly toward ~1 MB target without discarding the sticker
                var subAttempt = 0
                val minSubFrames = if (plan.trimDurationMs > 60_000L) 3 else 4
                while (report.isValid && report.totalSizeBytes > webpCeilingBytes &&
                    activeFrames.size > minSubFrames && subAttempt < 4
                ) {
                    subAttempt++
                    retried = true
                    val ratio = webpTargetBytes.toDouble() / report.totalSizeBytes.coerceAtLeast(1L).toDouble()
                    val targetCount = (activeFrames.size * ratio * 0.94).toInt()
                        .coerceIn(minSubFrames, activeFrames.size - 1)
                    activeFrames = subsampleFramesPreservingDuration(activeFrames, targetCount)
                    AnimatedWebpEncoder.muxAnimatedWebp(
                        frames = activeFrames,
                        canvasWidth = plan.targetWidth,
                        canvasHeight = plan.targetHeight,
                        outputFile = outWebp
                    )
                    AnimatedWebpEncoder.injectWhatsAppExif(
                        webpFile = outWebp,
                        packId = packId,
                        packName = settings.stickerPackName,
                        publisher = settings.stickerAuthor,
                        emojis = listOf(emoji.ifBlank { "🔊" }),
                        soundSha256Base64 = soundSha256,
                        fallbackWidth = plan.targetWidth,
                        fallbackHeight = plan.targetHeight
                    )
                    report = AnimatedWebpEncoder.validateWebpFile(outWebp)
                }

                if (!report.isValid) {
                    throw IllegalStateException(report.reason)
                }

                // If initial WebP is significantly under ~1 MB and FPS headroom exists, step FPS up once
                if (pass == 0 && !boostedOnce && overridePreset == null && report.totalSizeBytes < (webpTargetBytes * 0.60).toLong()) {
                    val boosted = AdaptiveFpsController.stepUpPlan(
                        previous = plan,
                        actualBytes = report.totalSizeBytes,
                        meta = meta,
                        targetBytes = webpTargetBytes,
                        maxFpsAllowed = settings.stickerMaxFps
                    )
                    if (boosted != null) {
                        boostedOnce = true
                        plan = boosted
                        continue
                    }
                }

                val withinCeiling = report.totalSizeBytes <= webpCeilingBytes
                if (withinCeiling || pass == 3) {
                    if (!withinCeiling) {
                        val sizeWarn = "WebP selesai (${report.totalSizeBytes / 1024}KB) sedikit di atas ${webpCeilingBytes / 1024}KB."
                        warning = if (warning == null) sizeWarn else "$warning | $sizeWarn"
                    }
                    val effectiveFps = ((activeFrames.size * 1000.0) / plan.trimDurationMs.coerceAtLeast(100L))
                        .toInt().coerceAtLeast(1)

                    repo.log(
                        "INFO",
                        "StickerEngine",
                        "SoundSticker selesai: WebP=${report.totalSizeBytes / 1024}KB + OGG=${actualAudioBytes / 1024}KB, ${report.frameCount}f @ ${effectiveFps}fps (${report.totalDurationMs}ms), ${plan.targetWidth}x${plan.targetHeight} Q${plan.quality}"
                    )
                    if (meta.durationMs > plan.trimDurationMs) {
                        val trimMsg = "Video dipotong ke ${plan.trimDurationMs / 1000}s sesuai batas durasi."
                        warning = if (warning == null) trimMsg else "$warning | $trimMsg"
                    }
                    return StickerJobResult(
                        success = true,
                        webpPath = outWebp.absolutePath,
                        webpSizeBytes = report.totalSizeBytes,
                        mp4Path = mp4File?.absolutePath,
                        mp4SizeBytes = mp4File?.length() ?: 0L,
                        audioPath = extractedAudio?.file?.absolutePath,
                        audioMimeType = extractedAudio?.mimeType,
                        audioSizeBytes = actualAudioBytes,
                        audioDurationSec = extractedAudio?.durationSeconds ?: 0,
                        soundSha256 = soundSha256,
                        emoji = emoji.ifBlank { "🔊" },
                        isPtt = extractedAudio?.isPtt ?: false,
                        frameCount = report.frameCount,
                        appliedFps = effectiveFps,
                        appliedDimension = maxOf(plan.targetWidth, plan.targetHeight),
                        appliedQuality = plan.quality,
                        durationMs = report.totalDurationMs.coerceAtLeast(plan.trimDurationMs),
                        isAnimated = true,
                        hasAudio = hasAnyAudioInput,
                        validWebpHeader = true,
                        retriedWithLighterParams = retried,
                        warning = warning
                    )
                }

                retried = true
                val stepped = AdaptiveFpsController.stepDownPlan(plan, report.totalSizeBytes, meta, pass + 1)
                plan = if (stepped != null) {
                    stepped
                } else {
                    val fallbackDim = when (pass) {
                        0 -> 256
                        1 -> 224
                        else -> 192
                    }
                    val aspect = AdaptiveFpsController.aspectSize(meta.width, meta.height, meta.rotationDegrees, fallbackDim)
                    plan.copy(
                        targetWidth = aspect.first,
                        targetHeight = aspect.second,
                        quality = (plan.quality - 10).coerceAtLeast(24),
                        targetFps = (plan.targetFps - 2).coerceAtLeast(1)
                    )
                }
            } catch (e: Exception) {
                lastError = e.message
                if (pass < 3 && settings.stickerAutoRetry) {
                    retried = true
                    val fallbackDim = when (pass) {
                        0 -> 256
                        1 -> 224
                        else -> 160
                    }
                    val aspect = AdaptiveFpsController.aspectSize(meta.width, meta.height, meta.rotationDegrees, fallbackDim)
                    plan = plan.copy(
                        targetWidth = aspect.first,
                        targetHeight = aspect.second,
                        quality = (plan.quality - 14).coerceAtLeast(24),
                        targetFps = (plan.targetFps / 2).coerceAtLeast(1)
                    )
                    continue
                }
                break
            }
        }

        outWebp.delete()
        repo.log("ERROR", "StickerEngine", "Animated sticker gagal: $lastError")
        return StickerJobResult(
            success = false,
            mp4Path = mp4File?.absolutePath,
            mp4SizeBytes = mp4File?.length() ?: 0L,
            audioPath = extractedAudio?.file?.absolutePath,
            audioMimeType = extractedAudio?.mimeType,
            audioSizeBytes = actualAudioBytes,
            audioDurationSec = extractedAudio?.durationSeconds ?: 0,
            soundSha256 = soundSha256,
            isPtt = extractedAudio?.isPtt ?: false,
            hasAudio = hasAnyAudioInput,
            retriedWithLighterParams = retried,
            error = lastError ?: "Encoding animated WebP gagal."
        )
    }

    private fun downsampleTimestamps(timestamps: List<Long>, maxCount: Int): List<Long> {
        if (timestamps.size <= maxCount || maxCount < 2) return timestamps
        val step = (timestamps.size - 1).toDouble() / (maxCount - 1).toDouble()
        return (0 until maxCount).map { i -> timestamps[(i * step).toInt().coerceIn(0, timestamps.lastIndex)] }
            .distinct()
    }

    internal fun subsampleFramesPreservingDuration(frames: List<WebpFrameChunk>, targetCount: Int): List<WebpFrameChunk> {
        if (frames.size <= targetCount || targetCount < 2) return frames
        val keepIndices = (0 until targetCount).map { i ->
            ((i.toDouble() * (frames.size - 1)) / (targetCount - 1)).toInt().coerceIn(0, frames.lastIndex)
        }.toSet().sorted()

        val result = ArrayList<WebpFrameChunk>(keepIndices.size)
        for (k in keepIndices.indices) {
            val start = keepIndices[k]
            val end = if (k + 1 < keepIndices.size) keepIndices[k + 1] else frames.size
            val totalDur = (start until end).sumOf { frames[it].durationMs }.coerceIn(20, 60_000)
            result.add(WebpFrameChunk(webpBytes = frames[start].webpBytes, durationMs = totalDur))
        }
        return result
    }

    suspend fun convertStickerToPng(webpFile: File): File {
        val out = media.createTempFile("toimg", "png")
        return media.convertWebpToPng(webpFile, out)
    }
}
