package com.example.engine.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class WebpFrameChunk(
    val webpBytes: ByteArray,
    val durationMs: Int
)

/**
 * Pure-Kotlin RIFF Animated WebP muxer and structural validator.
 * Wraps sequentially decoded single-frame WebP payloads (`VP8 ` / `VP8L`) into a compliant
 * `RIFF....WEBPVP8X...ANIM...ANMF...` animated WebP container with exact millisecond durations.
 */
object AnimatedWebpEncoder {

    data class ValidationReport(
        val isValid: Boolean,
        val isAnimated: Boolean,
        val width: Int,
        val height: Int,
        val frameCount: Int,
        val totalSizeBytes: Long,
        val reason: String,
        val totalDurationMs: Long = 0L
    )

    /**
     * Assembles [frames] into an animated WebP file at [outputFile].
     * Each frame must be a valid single-frame WebP byte array produced by Android Bitmap compression.
     */
    fun muxAnimatedWebp(
        frames: List<WebpFrameChunk>,
        canvasWidth: Int,
        canvasHeight: Int,
        outputFile: File,
        loopCount: Int = 0 // 0 = infinite loop for WhatsApp animated stickers
    ): ValidationReport {
        require(frames.isNotEmpty()) { "Tidak ada frame untuk di-encode menjadi animated WebP." }
        require(canvasWidth in 1..16383 && canvasHeight in 1..16383) { "Dimensi kanvas WebP tidak valid." }

        val chunkStream = ByteArrayOutputStream()

        // 1. VP8X header chunk (10 bytes payload)
        // Bit 1 (0x02): Animation flag, Bit 4 (0x10): Alpha flag
        var hasAlpha = false
        val extractedFrames = frames.map { frame ->
            val extracted = extractVp8Payload(frame.webpBytes)
            if (extracted.alphaChunk != null || extracted.isLossless) {
                hasAlpha = true
            }
            extracted to frame.durationMs.coerceIn(20, 60_000)
        }

        val vp8xFlags = 0x02 or if (hasAlpha) 0x10 else 0x00
        val vp8xPayload = ByteArray(10).apply {
            this[0] = vp8xFlags.toByte()
            writeUInt24LE(this, 4, canvasWidth - 1)
            writeUInt24LE(this, 7, canvasHeight - 1)
        }
        writeChunk(chunkStream, "VP8X", vp8xPayload)

        // 2. ANIM chunk (6 bytes: BGRA background + 16-bit loop count)
        val animPayload = ByteArray(6).apply {
            // Transparent background (0,0,0,0)
            writeUInt16LE(this, 4, loopCount.coerceIn(0, 65535))
        }
        writeChunk(chunkStream, "ANIM", animPayload)

        // 3. ANMF chunks for each frame with monotonic durations
        extractedFrames.forEach { (payload, durationMs) ->
            val anmfBody = ByteArrayOutputStream()
            val header = ByteArray(16).apply {
                // X=0, Y=0 (already scaled to canvas)
                writeUInt24LE(this, 0, 0)
                writeUInt24LE(this, 3, 0)
                writeUInt24LE(this, 6, canvasWidth - 1)
                writeUInt24LE(this, 9, canvasHeight - 1)
                writeUInt24LE(this, 12, durationMs)
                // Flags: bit 1 = blending off (do not blend over prev frame), bit 0 = dispose to bg
                // Using dispose=1, blend=1 prevents ghost artifacts across non-keyframe changes.
                this[15] = 0x03.toByte()
            }
            anmfBody.write(header)
            if (payload.alphaChunk != null) {
                writeChunk(anmfBody, "ALPH", payload.alphaChunk)
            }
            writeChunk(anmfBody, payload.fourCc, payload.frameData)
            writeChunk(chunkStream, "ANMF", anmfBody.toByteArray())
        }

        val inner = chunkStream.toByteArray()
        val riffSize = 4 + inner.size // "WEBP" + chunks

        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            out.write(intToLE(riffSize))
            out.write("WEBP".toByteArray(Charsets.US_ASCII))
            out.write(inner)
            out.flush()
        }

        return validateWebpFile(outputFile)
    }

    /**
     * Validates a static or animated WebP file by verifying RIFF/WEBP headers,
     * dimensions, animation flag, and ANMF frame count before sending.
     */
    fun validateWebpFile(file: File): ValidationReport {
        if (!file.exists() || file.length() < 20L) {
            return ValidationReport(false, false, 0, 0, 0, file.length(), "File WebP kosong atau terlalu kecil.")
        }
        val bytes = file.readBytes()
        if (String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP"
        ) {
            return ValidationReport(false, false, 0, 0, 0, file.length(), "Header RIFF/WEBP tidak valid.")
        }

        var offset = 12
        var isAnimated = false
        var width = 0
        var height = 0
        var frameCount = 0
        var hasAnimChunk = false
        var totalDurationMs = 0L

        while (offset + 8 <= bytes.size) {
            val fourCc = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = readIntLE(bytes, offset + 4)
            if (size < 0 || offset + 8 + size > bytes.size) {
                return ValidationReport(false, isAnimated, width, height, frameCount, file.length(), "Chunk $fourCc terpotong.", totalDurationMs)
            }
            when (fourCc) {
                "VP8X" -> if (size >= 10) {
                    val flags = bytes[offset + 8].toInt() and 0xFF
                    isAnimated = (flags and 0x02) != 0
                    width = readUInt24LE(bytes, offset + 12) + 1
                    height = readUInt24LE(bytes, offset + 15) + 1
                }
                "ANIM" -> hasAnimChunk = true
                "ANMF" -> {
                    frameCount++
                    if (size >= 16) {
                        totalDurationMs += readUInt24LE(bytes, offset + 8 + 12).toLong()
                    }
                }
                "VP8 ", "VP8L" -> if (frameCount == 0) frameCount = 1
            }
            offset += 8 + size + (size and 1)
        }

        val validAnim = !isAnimated || (hasAnimChunk && frameCount >= 2)
        val ok = frameCount >= 1 && validAnim
        val reason = if (ok) {
            if (isAnimated) "Animated WebP valid ($frameCount frame, ${width}x$height, ${totalDurationMs}ms)" else "Static WebP valid"
        } else {
            "Struktur animasi WebP tidak lengkap (frame=$frameCount, ANIM=$hasAnimChunk)."
        }
        return ValidationReport(ok, isAnimated, width, height, frameCount, file.length(), reason, totalDurationMs)
    }

    private data class ExtractedFrame(
        val fourCc: String,
        val frameData: ByteArray,
        val alphaChunk: ByteArray?,
        val isLossless: Boolean
    )

    private fun extractVp8Payload(webp: ByteArray): ExtractedFrame {
        require(webp.size >= 20) { "Payload frame WebP terlalu pendek." }
        require(
            String(webp, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(webp, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) { "Frame bukan format WebP valid." }

        var offset = 12
        var alphaData: ByteArray? = null
        while (offset + 8 <= webp.size) {
            val fourCc = String(webp, offset, 4, Charsets.US_ASCII)
            val size = readIntLE(webp, offset + 4)
            if (size < 0 || offset + 8 + size > webp.size) break
            val payload = webp.copyOfRange(offset + 8, offset + 8 + size)
            when (fourCc) {
                "ALPH" -> alphaData = payload
                "VP8 " -> return ExtractedFrame("VP8 ", payload, alphaData, isLossless = false)
                "VP8L" -> return ExtractedFrame("VP8L", payload, null, isLossless = true)
            }
            offset += 8 + size + (size and 1)
        }
        throw IllegalArgumentException("Chunk VP8/VP8L tidak ditemukan dalam frame WebP.")
    }

    private fun writeChunk(out: ByteArrayOutputStream, fourCc: String, data: ByteArray) {
        out.write(fourCc.toByteArray(Charsets.US_ASCII), 0, 4)
        out.write(intToLE(data.size))
        out.write(data)
        if (data.size and 1 == 1) out.write(0)
    }

    private fun intToLE(value: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()

    private fun readIntLE(bytes: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    private fun writeUInt16LE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun writeUInt24LE(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 16) and 0xFF).toByte()
    }

    private fun readUInt24LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    fun computeSha256Base64(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return encodeBase64(digest)
    }

    private fun encodeBase64(data: ByteArray): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            val chunk = (b0 shl 16) or (b1 shl 8) or b2
            out.append(alphabet[(chunk ushr 18) and 0x3F])
            out.append(alphabet[(chunk ushr 12) and 0x3F])
            out.append(if (i + 1 < data.size) alphabet[(chunk ushr 6) and 0x3F] else '=')
            out.append(if (i + 2 < data.size) alphabet[chunk and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    /**
     * Embeds a WhatsApp-compliant little-endian TIFF EXIF chunk (`tag 0x5741` / "WA") inside a static
     * or animated WebP container, carrying pack metadata and optional `sound-sha256` base64 digest.
     */
    fun injectWhatsAppExif(
        webpFile: File,
        packId: String,
        packName: String,
        publisher: String,
        emojis: List<String> = listOf("🔊"),
        soundSha256Base64: String? = null,
        fallbackWidth: Int = 512,
        fallbackHeight: Int = 512
    ): File {
        val src = webpFile.readBytes()
        require(src.size >= 20 &&
            String(src, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(src, 8, 4, Charsets.US_ASCII) == "WEBP"
        ) { "Bukan file WebP valid untuk injeksi EXIF WhatsApp." }

        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var offset = 12
        var width = fallbackWidth
        var height = fallbackHeight
        var hasAlpha = false
        var isAnimated = false
        var existingVp8xFlags = 0

        while (offset + 8 <= src.size) {
            val fourCc = String(src, offset, 4, Charsets.US_ASCII)
            val size = readIntLE(src, offset + 4)
            if (size < 0 || offset + 8 + size > src.size) break
            val payload = src.copyOfRange(offset + 8, offset + 8 + size)
            when (fourCc) {
                "EXIF" -> { /* replace */ }
                "VP8X" -> {
                    if (payload.size >= 10) {
                        existingVp8xFlags = payload[0].toInt() and 0xFF
                        isAnimated = (existingVp8xFlags and 0x02) != 0
                        hasAlpha = (existingVp8xFlags and 0x10) != 0
                        width = readUInt24LE(payload, 4) + 1
                        height = readUInt24LE(payload, 7) + 1
                    }
                }
                "ALPH" -> {
                    hasAlpha = true
                    chunks.add(fourCc to payload)
                }
                "VP8 " -> {
                    if (payload.size >= 10 &&
                        (payload[3].toInt() and 0xFF) == 0x9D &&
                        (payload[4].toInt() and 0xFF) == 0x01 &&
                        (payload[5].toInt() and 0xFF) == 0x2A
                    ) {
                        width = ((payload[6].toInt() and 0xFF) or ((payload[7].toInt() and 0xFF) shl 8)) and 0x3FFF
                        height = ((payload[8].toInt() and 0xFF) or ((payload[9].toInt() and 0xFF) shl 8)) and 0x3FFF
                    }
                    chunks.add(fourCc to payload)
                }
                "VP8L" -> {
                    hasAlpha = true
                    if (payload.size >= 5 && (payload[0].toInt() and 0xFF) == 0x2F) {
                        val b0 = payload[1].toInt() and 0xFF
                        val b1 = payload[2].toInt() and 0xFF
                        val b2 = payload[3].toInt() and 0xFF
                        val b3 = payload[4].toInt() and 0xFF
                        val packed = b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
                        width = (packed and 0x3FFF) + 1
                        height = ((packed ushr 14) and 0x3FFF) + 1
                    }
                    chunks.add(fourCc to payload)
                }
                else -> chunks.add(fourCc to payload)
            }
            offset += 8 + size + (size and 1)
        }

        val vp8xFlags = existingVp8xFlags or 0x08 or (if (hasAlpha) 0x10 else 0) or (if (isAnimated) 0x02 else 0)
        val vp8xPayload = ByteArray(10).apply {
            this[0] = (vp8xFlags and 0xFF).toByte()
            writeUInt24LE(this, 4, (width.coerceIn(1, 16383)) - 1)
            writeUInt24LE(this, 7, (height.coerceIn(1, 16383)) - 1)
        }

        val cleanEmojis = emojis.ifEmpty { listOf("🔊") }.joinToString(",") { "\"${escapeJson(it)}\"" }
        val jsonText = buildString {
            append('{')
            append("\"sticker-pack-id\":\"").append(escapeJson(packId.ifBlank { "nexus-bot-pack" })).append("\",")
            append("\"sticker-pack-name\":\"").append(escapeJson(packName.ifBlank { "NEXUS Bot" })).append("\",")
            append("\"sticker-pack-publisher\":\"").append(escapeJson(publisher.ifBlank { "NEXUS MD" })).append("\",")
            append("\"emojis\":[").append(cleanEmojis).append(']')
            if (!soundSha256Base64.isNullOrBlank()) {
                append(",\"sound-sha256\":\"").append(escapeJson(soundSha256Base64)).append('"')
            }
            append('}')
        }
        val jsonBytes = jsonText.toByteArray(Charsets.UTF_8)

        // WhatsApp Little-Endian TIFF Header (tag 0x5741 = "WA")
        val exifHeader = byteArrayOf(
            0x49, 0x49, 0x2A, 0x00, // II*\0
            0x08, 0x00, 0x00, 0x00, // IFD offset 8
            0x01, 0x00,             // 1 tag entry
            0x41, 0x57,             // Tag 0x5741 LE
            0x07, 0x00,             // Type UNDEFINED
            0x00, 0x00, 0x00, 0x00, // Count placeholder
            0x16, 0x00, 0x00, 0x00  // Value offset = 22
        )
        ByteBuffer.wrap(exifHeader, 14, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(jsonBytes.size)
        val exifPayload = ByteArray(exifHeader.size + jsonBytes.size)
        System.arraycopy(exifHeader, 0, exifPayload, 0, exifHeader.size)
        System.arraycopy(jsonBytes, 0, exifPayload, exifHeader.size, jsonBytes.size)

        val outChunks = ByteArrayOutputStream()
        writeChunk(outChunks, "VP8X", vp8xPayload)
        for ((fourCc, data) in chunks) {
            writeChunk(outChunks, fourCc, data)
        }
        writeChunk(outChunks, "EXIF", exifPayload)

        val inner = outChunks.toByteArray()
        val riffSize = 4 + inner.size
        FileOutputStream(webpFile).use { out ->
            out.write("RIFF".toByteArray(Charsets.US_ASCII))
            out.write(intToLE(riffSize))
            out.write("WEBP".toByteArray(Charsets.US_ASCII))
            out.write(inner)
            out.flush()
        }
        return webpFile
    }

    private fun escapeJson(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }
}
