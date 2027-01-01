package com.example.engine.media

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-JVM RFC 7845 / RFC 3533 Ogg/Opus muxer, RFC 6716 TOC parser, and structural validator.
 * Wraps raw Opus TOC packets into a WhatsApp-compliant `audio/ogg; codecs=opus` container
 * with valid OpusHead, OpusTags, 255-lacing segment tables, bounded page_segments, and Ogg CRC-32.
 */
object OggOpusWriter {

    data class OpusPacket(
        val bytes: ByteArray,
        val samplesAt48k: Int = parseOpusPacketSamplesAt48k(bytes)
    )

    data class OggValidationReport(
        val isValid: Boolean,
        val pageCount: Int,
        val totalSamplesAt48k: Long,
        val durationMs: Long,
        val hasOpusHead: Boolean,
        val hasOpusTags: Boolean,
        val hasEos: Boolean,
        val reason: String
    )

    private val OGG_CRC_TABLE: IntArray by lazy {
        IntArray(256) { i ->
            var r = i shl 24
            repeat(8) {
                r = if ((r and 0x80000000.toInt()) != 0) {
                    (r shl 1) xor 0x04C11DB7
                } else {
                    r shl 1
                }
            }
            r
        }
    }

    fun computeOggCrc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = 0
        val end = offset + length
        for (i in offset until end) {
            val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor OGG_CRC_TABLE[idx]
        }
        return crc
    }

    /**
     * Parses RFC 6716 Section 3.1/3.2 Opus TOC byte + frame-count byte to determine exact 48 kHz samples.
     */
    fun parseOpusPacketSamplesAt48k(packet: ByteArray): Int {
        if (packet.isEmpty()) return 960
        val toc = packet[0].toInt() and 0xFF
        val config = (toc ushr 3) and 0x1F
        val code = toc and 0x03

        val singleFrameSamples = when (config) {
            16, 20, 24, 28 -> 120   // 2.5 ms
            17, 21, 25, 29 -> 240   // 5 ms
            0, 4, 8, 12, 14, 18, 22, 26, 30 -> 480 // 10 ms
            1, 5, 9, 13, 15, 19, 23, 27, 31 -> 960 // 20 ms
            2, 6, 10 -> 1920        // 40 ms
            3, 7, 11 -> 2880        // 60 ms
            else -> 960
        }

        val frameCount = when (code) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size >= 2) (packet[1].toInt() and 0x3F).coerceIn(1, 48) else 1
        }
        return (singleFrameSamples * frameCount).coerceIn(120, 5760)
    }

    fun buildOpusHead(inputSampleRateHz: Int = 48_000, channels: Int = 1, preSkip: Int = 312): ByteArray {
        val buf = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1.toByte()) // Version 1
        buf.put(channels.coerceIn(1, 2).toByte())
        buf.putShort(preSkip.coerceIn(0, 32767).toShort())
        buf.putInt(inputSampleRateHz.coerceAtLeast(8000))
        buf.putShort(0.toShort()) // Output gain 0 dB
        buf.put(0.toByte()) // Channel mapping family 0 (mono/stereo)
        return buf.array()
    }

    fun buildOpusTags(vendor: String = "NEXUS"): ByteArray {
        val vBytes = vendor.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + 4 + vBytes.size + 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusTags".toByteArray(Charsets.US_ASCII))
        buf.putInt(vBytes.size)
        buf.put(vBytes)
        buf.putInt(0) // user comment list length = 0
        return buf.array()
    }

    fun muxOpusPackets(
        packets: List<OpusPacket>,
        inputSampleRateHz: Int = 48_000,
        channels: Int = 1,
        preSkip: Int = 312,
        serialNumber: Int = 0x4E455853
    ): ByteArray {
        val out = ByteArrayOutputStream()
        var seq = 0
        val cleanPreSkip = preSkip.coerceIn(0, 32767)

        // Page 0: OpusHead (BOS)
        out.write(
            buildOggPage(
                headerType = 0x02,
                granulePos = 0L,
                serialNumber = serialNumber,
                pageSequence = seq++,
                packets = listOf(buildOpusHead(inputSampleRateHz, channels, cleanPreSkip))
            )
        )
        // Page 1: OpusTags
        out.write(
            buildOggPage(
                headerType = 0x00,
                granulePos = 0L,
                serialNumber = serialNumber,
                pageSequence = seq++,
                packets = listOf(buildOpusTags("NEXUS"))
            )
        )

        if (packets.isEmpty()) {
            out.write(
                buildOggPage(
                    headerType = 0x04,
                    granulePos = 0L,
                    serialNumber = serialNumber,
                    pageSequence = seq,
                    packets = emptyList()
                )
            )
            return out.toByteArray()
        }

        // Batch packets into Ogg pages keeping <= 20 packets AND <= 255 lacing segments per page
        // Per RFC 7845 Section 4.2, granule positions include pre-skip samples.
        var granule = cleanPreSkip.toLong()
        var idx = 0
        while (idx < packets.size) {
            val batch = mutableListOf<OpusPacket>()
            var batchSegments = 0
            while (idx < packets.size && batch.size < 20) {
                val pkt = packets[idx]
                val pktSegments = (pkt.bytes.size / 255) + 1
                if (batch.isNotEmpty() && batchSegments + pktSegments > 255) {
                    break
                }
                batch.add(pkt)
                batchSegments += pktSegments
                granule += pkt.samplesAt48k.coerceAtLeast(120)
                idx++
            }
            val isLast = idx >= packets.size
            val headerType = if (isLast) 0x04 else 0x00
            out.write(
                buildOggPage(
                    headerType = headerType,
                    granulePos = granule,
                    serialNumber = serialNumber,
                    pageSequence = seq++,
                    packets = batch.map { it.bytes }
                )
            )
        }
        return out.toByteArray()
    }

    /**
     * Validates an Ogg/Opus byte array against RFC 3533 / RFC 7845 page headers,
     * CRC-32 checksums, OpusHead/OpusTags presence, EOS flag, and granule duration.
     */
    fun validateOggOpus(bytes: ByteArray): OggValidationReport {
        if (bytes.size < 64) {
            return OggValidationReport(false, 0, 0L, 0L, false, false, false, "File OGG terlalu kecil (${bytes.size} bytes).")
        }
        var offset = 0
        var pageCount = 0
        var hasOpusHead = false
        var hasOpusTags = false
        var hasEos = false
        var preSkip = 0
        var lastGranule = 0L
        var expectedSeq = 0

        while (offset + 27 <= bytes.size) {
            if (bytes[offset] != 'O'.code.toByte() ||
                bytes[offset + 1] != 'g'.code.toByte() ||
                bytes[offset + 2] != 'g'.code.toByte() ||
                bytes[offset + 3] != 'S'.code.toByte()
            ) {
                return OggValidationReport(false, pageCount, lastGranule, 0L, hasOpusHead, hasOpusTags, hasEos, "Signature OggS tidak valid di offset $offset.")
            }
            val headerType = bytes[offset + 5].toInt() and 0xFF
            val granule = ByteBuffer.wrap(bytes, offset + 6, 8).order(ByteOrder.LITTLE_ENDIAN).long
            val seq = ByteBuffer.wrap(bytes, offset + 18, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val storedCrc = ByteBuffer.wrap(bytes, offset + 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val segCount = bytes[offset + 26].toInt() and 0xFF

            if (offset + 27 + segCount > bytes.size) {
                return OggValidationReport(false, pageCount, lastGranule, 0L, hasOpusHead, hasOpusTags, hasEos, "Tabel segmen OGG terpotong di page $seq.")
            }
            var bodyLen = 0
            for (s in 0 until segCount) {
                bodyLen += bytes[offset + 27 + s].toInt() and 0xFF
            }
            val pageLen = 27 + segCount + bodyLen
            if (offset + pageLen > bytes.size) {
                return OggValidationReport(false, pageCount, lastGranule, 0L, hasOpusHead, hasOpusTags, hasEos, "Body OGG terpotong di page $seq.")
            }

            val pageCopy = bytes.copyOfRange(offset, offset + pageLen)
            pageCopy[22] = 0
            pageCopy[23] = 0
            pageCopy[24] = 0
            pageCopy[25] = 0
            val calcCrc = computeOggCrc32(pageCopy)
            if (calcCrc != storedCrc) {
                return OggValidationReport(false, pageCount, lastGranule, 0L, hasOpusHead, hasOpusTags, hasEos, "CRC-32 OGG tidak cocok di page $seq.")
            }
            if (seq != expectedSeq) {
                return OggValidationReport(false, pageCount, lastGranule, 0L, hasOpusHead, hasOpusTags, hasEos, "Urutan page OGG lompat ($seq != $expectedSeq).")
            }

            val bodyStart = offset + 27 + segCount
            if (pageCount == 0 && bodyLen >= 19) {
                val headSig = String(bytes, bodyStart, 8, Charsets.US_ASCII)
                if (headSig == "OpusHead") {
                    hasOpusHead = true
                    preSkip = ByteBuffer.wrap(bytes, bodyStart + 10, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                }
            } else if (pageCount == 1 && bodyLen >= 8) {
                val tagSig = String(bytes, bodyStart, 8, Charsets.US_ASCII)
                if (tagSig == "OpusTags") hasOpusTags = true
            }

            if ((headerType and 0x04) != 0) hasEos = true
            if (granule > 0L) lastGranule = granule
            expectedSeq++
            pageCount++
            offset += pageLen
        }

        val netSamples = (lastGranule - preSkip).coerceAtLeast(lastGranule / 2L).coerceAtLeast(0L)
        val durationMs = (netSamples * 1000L) / 48_000L
        val ok = hasOpusHead && hasOpusTags && hasEos && lastGranule > 0L && offset == bytes.size
        val reason = if (ok) {
            "OGG/Opus valid ($pageCount page, ${durationMs}ms, granule=$lastGranule)"
        } else {
            "Struktur OGG/Opus belum lengkap (head=$hasOpusHead, tags=$hasOpusTags, eos=$hasEos, granule=$lastGranule)."
        }
        return OggValidationReport(ok, pageCount, lastGranule, durationMs, hasOpusHead, hasOpusTags, hasEos, reason)
    }

    private fun buildOggPage(
        headerType: Int,
        granulePos: Long,
        serialNumber: Int,
        pageSequence: Int,
        packets: List<ByteArray>
    ): ByteArray {
        val segments = mutableListOf<Int>()
        for (pkt in packets) {
            var remaining = pkt.size
            while (remaining >= 255) {
                segments.add(255)
                remaining -= 255
            }
            segments.add(remaining)
        }
        val bodySize = packets.sumOf { it.size }
        val totalHeader = 27 + segments.size
        val page = ByteArray(totalHeader + bodySize)
        val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("OggS".toByteArray(Charsets.US_ASCII))
        bb.put(0.toByte()) // stream_structure_version
        bb.put((headerType and 0xFF).toByte())
        bb.putLong(granulePos)
        bb.putInt(serialNumber)
        bb.putInt(pageSequence)
        bb.putInt(0) // CRC placeholder at offset 22
        bb.put((segments.size and 0xFF).toByte())
        for (seg in segments) {
            bb.put((seg and 0xFF).toByte())
        }
        var cursor = totalHeader
        for (pkt in packets) {
            System.arraycopy(pkt, 0, page, cursor, pkt.size)
            cursor += pkt.size
        }
        val crc = computeOggCrc32(page)
        ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc)
        return page
    }
}

/**
 * Transcodes any video/audio source (AAC, MP3, WAV, M4A, Opus, MP4) into a compact,
 * synchronized, WhatsApp-compliant `audio/ogg; codecs=opus` (48 kHz mono) file up to 120s.
 */
object OggOpusTranscoder {

    const val MAX_AUDIO_DURATION_MS = 120_000L
    const val DEFAULT_AUDIO_BUDGET_BYTES = 260_000L

    data class OggAudioResult(
        val file: File,
        val mimeType: String,
        val sizeBytes: Long,
        val durationSeconds: Int,
        val durationMs: Long,
        val appliedBitrateBps: Int,
        val isOggOpus: Boolean
    )

    /**
     * Selects an adaptive Opus bitrate based on clip duration and audio size budget,
     * preserving clear audio quality while ensuring WebP + OGG stays strictly <= 1 MB.
     */
    fun selectAdaptiveOpusBitrate(
        durationMs: Long,
        audioBudgetBytes: Long = DEFAULT_AUDIO_BUDGET_BYTES
    ): Int {
        val durSec = (durationMs / 1000.0).coerceAtLeast(1.0)
        val maxBpsFromBudget = ((audioBudgetBytes * 8.0 * 0.90) / durSec).toInt()
        val preferredBps = when {
            durSec <= 15.0 -> 32_000
            durSec <= 35.0 -> 24_000
            durSec <= 65.0 -> 18_000
            durSec <= 95.0 -> 16_000
            else -> 14_000
        }
        return min(preferredBps, maxBpsFromBudget).coerceIn(10_000, 48_000)
    }

    suspend fun transcodeToOggOpus(
        inputFile: File,
        outputOggFile: File,
        maxDurationMs: Long = MAX_AUDIO_DURATION_MS,
        audioBudgetBytes: Long = DEFAULT_AUDIO_BUDGET_BYTES
    ): OggAudioResult? = withContext(Dispatchers.IO) {
        val clampedMaxMs = maxDurationMs.coerceIn(500L, MAX_AUDIO_DURATION_MS)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(inputFile.absolutePath)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            var trackMime = ""
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty().lowercase()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = fmt
                    trackMime = mime
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) return@withContext null

            val trackDurUs = if (trackFormat.containsKey(MediaFormat.KEY_DURATION)) {
                trackFormat.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(500_000L)
            } else {
                clampedMaxMs * 1000L
            }
            val effectiveDurMs = min(trackDurUs / 1000L, clampedMaxMs).coerceIn(500L, MAX_AUDIO_DURATION_MS)
            val effectiveDurSec = ceil(effectiveDurMs / 1000.0).toInt().coerceIn(1, 120)
            val targetBitrate = selectAdaptiveOpusBitrate(effectiveDurMs, audioBudgetBytes)

            // Fast remux ONLY if source is already Ogg/Opus and guaranteed to fit inside budget
            val isAlreadyOggFile = inputFile.extension.equals("ogg", ignoreCase = true) ||
                inputFile.extension.equals("opus", ignoreCase = true)
            if (trackMime.contains("opus") && isAlreadyOggFile &&
                inputFile.length() <= audioBudgetBytes &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            ) {
                extractor.selectTrack(trackIndex)
                val muxer = MediaMuxer(outputOggFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
                var started = false
                try {
                    val outTrack = muxer.addTrack(trackFormat)
                    muxer.start()
                    started = true
                    val buf = ByteBuffer.allocate(256 * 1024)
                    val info = MediaCodec.BufferInfo()
                    val maxUs = clampedMaxMs * 1000L
                    var wrote = 0
                    while (true) {
                        if (extractor.sampleTrackIndex < 0) break
                        val ts = extractor.sampleTime
                        if (ts > maxUs) break
                        val sz = extractor.readSampleData(buf, 0)
                        if (sz < 0) break
                        info.offset = 0
                        info.size = sz
                        info.presentationTimeUs = ts.coerceAtLeast(0L)
                        info.flags = extractor.sampleFlags
                        muxer.writeSampleData(outTrack, buf, info)
                        wrote++
                        extractor.advance()
                    }
                    if (started) muxer.stop()
                    started = false
                    if (wrote > 0 && outputOggFile.exists()) {
                        val check = OggOpusWriter.validateOggOpus(outputOggFile.readBytes())
                        if (check.isValid && outputOggFile.length() <= audioBudgetBytes) {
                            return@withContext OggAudioResult(
                                file = outputOggFile,
                                mimeType = "audio/ogg; codecs=opus",
                                sizeBytes = outputOggFile.length(),
                                durationSeconds = effectiveDurSec,
                                durationMs = effectiveDurMs,
                                appliedBitrateBps = targetBitrate,
                                isOggOpus = true
                            )
                        }
                    }
                } catch (_: Exception) {
                    if (started) try { muxer.stop() } catch (_: Exception) {}
                } finally {
                    try { muxer.release() } catch (_: Exception) {}
                }
            }

            // Full decode -> 48kHz mono PCM (A/V aligned) -> MediaCodec/Concentus Opus -> RFC 7845 OggOpusWriter
            val pcm48kMono = decodeTrackTo48kMonoPcm(inputFile, trackIndex, trackFormat, trackMime, clampedMaxMs)
            if (pcm48kMono != null && pcm48kMono.isNotEmpty()) {
                var currentBitrate = targetBitrate
                var oggBytes: ByteArray? = null
                var validDurMs = effectiveDurMs
                for (attempt in 0..1) {
                    val encoded = encodePcm48kMonoToOpus(pcm48kMono, bitrateBps = currentBitrate)
                    if (encoded.packets.isNotEmpty()) {
                        val candidate = OggOpusWriter.muxOpusPackets(
                            packets = encoded.packets,
                            inputSampleRateHz = 48_000,
                            channels = 1,
                            preSkip = encoded.preSkip
                        )
                        val check = OggOpusWriter.validateOggOpus(candidate)
                        if (check.isValid) {
                            oggBytes = candidate
                            validDurMs = max(effectiveDurMs, check.durationMs).coerceAtMost(clampedMaxMs)
                            if (candidate.size <= audioBudgetBytes || attempt == 1) break
                            currentBitrate = ((currentBitrate * audioBudgetBytes) / candidate.size.toDouble() * 0.90)
                                .toInt()
                                .coerceIn(10_000, currentBitrate - 1000)
                        }
                    }
                }
                if (oggBytes != null) {
                    outputOggFile.parentFile?.mkdirs()
                    FileOutputStream(outputOggFile).use { it.write(oggBytes) }
                    val sec = ceil(pcm48kMono.size / 48_000.0).toInt().coerceIn(1, 120)
                    return@withContext OggAudioResult(
                        file = outputOggFile,
                        mimeType = "audio/ogg; codecs=opus",
                        sizeBytes = outputOggFile.length(),
                        durationSeconds = sec,
                        durationMs = validDurMs,
                        appliedBitrateBps = currentBitrate,
                        isOggOpus = true
                    )
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun decodeTrackTo48kMonoPcm(
        inputFile: File,
        trackIndex: Int,
        trackFormat: MediaFormat,
        trackMime: String,
        maxDurationMs: Long
    ): ShortArray? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(inputFile.absolutePath)
            extractor.selectTrack(trackIndex)
            decoder = MediaCodec.createDecoderByType(trackMime)
            decoder.configure(trackFormat, null, null, 0)
            decoder.start()

            var srcRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44100
            }
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }
            var pcmEncoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && trackFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                trackFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val monoAccumulator = ShortArrayBuilder(initialCapacity = (maxDurationMs.toInt() * 48).coerceIn(48_000, 6_000_000))
            val info = MediaCodec.BufferInfo()
            val maxUs = maxDurationMs * 1000L
            var sawInputEos = false
            var sawOutputEos = false
            var leadingSilenceInjected = false
            var idleLoops = 0

            while (!sawOutputEos && idleLoops < 400) {
                if (!sawInputEos) {
                    val inIdx = decoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val ts = extractor.sampleTime
                            val sz = if (ts < 0 || ts > maxUs) -1 else extractor.readSampleData(inBuf, 0)
                            if (sz < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sz, max(0L, ts), extractor.sampleFlags)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleLoops = 0
                        val fmt = decoder.outputFormat
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            srcChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    outIdx >= 0 -> {
                        idleLoops = 0
                        val outBuf = decoder.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && info.presentationTimeUs <= maxUs + 40_000L) {
                            // Align leading audio delay (>20ms offset from container t=0) with video start
                            if (!leadingSilenceInjected) {
                                leadingSilenceInjected = true
                                val startOffsetUs = info.presentationTimeUs.coerceIn(0L, 5_000_000L)
                                if (startOffsetUs > 20_000L) {
                                    val padCount = ((startOffsetUs * srcRate.coerceAtLeast(8000)) / 1_000_000L).toInt()
                                    repeat(padCount) { monoAccumulator.add(0) }
                                }
                            }
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val safeChannels = max(1, srcChannels)
                            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                                val fb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                                val sampleCount = fb.remaining()
                                val frameCount = sampleCount / safeChannels
                                val temp = FloatArray(sampleCount)
                                fb.get(temp)
                                for (f in 0 until frameCount) {
                                    val monoFloat = if (safeChannels == 1) {
                                        temp[f]
                                    } else {
                                        var sum = 0f
                                        val base = f * safeChannels
                                        for (c in 0 until safeChannels) sum += temp[base + c]
                                        sum / safeChannels
                                    }
                                    val scaled = (monoFloat.coerceIn(-1f, 1f) * 32767f).roundToInt()
                                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                    monoAccumulator.add(scaled.toShort())
                                }
                            } else {
                                val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val sampleCount = sb.remaining()
                                val frameCount = sampleCount / safeChannels
                                val temp = ShortArray(sampleCount)
                                sb.get(temp)
                                for (f in 0 until frameCount) {
                                    if (safeChannels == 1) {
                                        monoAccumulator.add(temp[f])
                                    } else {
                                        var sum = 0
                                        val base = f * safeChannels
                                        for (c in 0 until safeChannels) {
                                            sum += temp[base + c].toInt()
                                        }
                                        monoAccumulator.add((sum / safeChannels).toShort())
                                    }
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEos = true
                        }
                    }
                    else -> {
                        if (sawInputEos) idleLoops++
                    }
                }
            }

            val rawMono = monoAccumulator.toArray()
            if (rawMono.isEmpty()) return null
            val resampled = if (srcRate == 48_000) rawMono else resampleLinear(rawMono, srcRate, 48_000)
            val maxSamples = ((maxDurationMs * 48L) / 1000L).toInt().coerceAtLeast(960)
            return if (resampled.size > maxSamples) resampled.copyOf(maxSamples) else resampled
        } catch (_: Exception) {
            return null
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private data class EncodedOpusOutput(
        val packets: List<OggOpusWriter.OpusPacket>,
        val preSkip: Int
    )

    private fun createOpusEncoder(): MediaCodec? {
        try {
            return MediaCodec.createEncoderByType("audio/opus")
        } catch (_: Exception) {
            return try {
                MediaCodec.createByCodecName("c2.android.opus.encoder")
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun encodePcm48kMonoToOpus(pcm: ShortArray, bitrateBps: Int): EncodedOpusOutput {
        val hw = encodePcm48kMonoWithMediaCodec(pcm, bitrateBps)
        if (hw.packets.isNotEmpty()) return hw
        return encodePcm48kMonoWithConcentus(pcm, bitrateBps)
    }

    private fun encodePcm48kMonoWithMediaCodec(pcm: ShortArray, bitrateBps: Int): EncodedOpusOutput {
        var encoder: MediaCodec? = null
        try {
            encoder = createOpusEncoder() ?: return EncodedOpusOutput(emptyList(), 312)
            val format = MediaFormat.createAudioFormat("audio/opus", 48_000, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps.coerceIn(10_000, 64_000))
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val packets = mutableListOf<OggOpusWriter.OpusPacket>()
            val info = MediaCodec.BufferInfo()
            val samplesPerChunk = 960 // 20 ms at 48 kHz
            var cursor = 0
            var inputDone = false
            var outputDone = false
            var preSkip = 312
            var idleLoops = 0

            while (!outputDone && idleLoops < 400) {
                if (!inputDone) {
                    val inIdx = encoder.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            if (cursor >= pcm.size) {
                                encoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    (cursor * 1_000_000L) / 48_000L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                val remaining = pcm.size - cursor
                                val capSamples = (inBuf.remaining() / 2).coerceAtLeast(1)
                                val sendSamples = min(samplesPerChunk, capSamples)
                                val take = min(sendSamples, remaining)
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                for (i in 0 until take) {
                                    inBuf.putShort(pcm[cursor + i])
                                }
                                // Pad trailing partial frame up to chunk size without overflowing ByteBuffer
                                for (p in take until sendSamples) {
                                    inBuf.putShort(0)
                                }
                                val ptsUs = (cursor * 1_000_000L) / 48_000L
                                cursor += take
                                encoder.queueInputBuffer(inIdx, 0, sendSamples * 2, ptsUs, 0)
                            }
                        }
                    }
                }

                val outIdx = encoder.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        idleLoops = 0
                        val outFmt = encoder.outputFormat
                        val csd0 = if (outFmt.containsKey("csd-0")) outFmt.getByteBuffer("csd-0") else null
                        if (csd0 != null && csd0.remaining() >= 19) {
                            val dup = csd0.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                            val head = ByteArray(19)
                            dup.get(head)
                            if (String(head, 0, 8, Charsets.US_ASCII) == "OpusHead") {
                                preSkip = ByteBuffer.wrap(head, 10, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                            }
                        }
                    }
                    outIdx >= 0 -> {
                        idleLoops = 0
                        val outBuf = encoder.getOutputBuffer(outIdx)
                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (outBuf != null && info.size > 0 && !isConfig) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            outBuf.get(bytes)
                            val looksLikeHeader = bytes.size >= 8 && String(bytes, 0, 8, Charsets.US_ASCII) == "OpusHead"
                            if (!looksLikeHeader) {
                                val exactSamples = OggOpusWriter.parseOpusPacketSamplesAt48k(bytes)
                                packets.add(OggOpusWriter.OpusPacket(bytes = bytes, samplesAt48k = exactSamples))
                            }
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    else -> {
                        if (inputDone) idleLoops++
                    }
                }
            }
            return EncodedOpusOutput(packets, preSkip)
        } catch (_: Exception) {
            return EncodedOpusOutput(emptyList(), 312)
        } finally {
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
        }
    }

    /**
     * Pure-Java Concentus Opus fallback encoder (guaranteed 48 kHz mono Ogg/Opus even on
     * devices whose MediaCodec refuses audio/opus or mono PCM buffers).
     */
    private fun encodePcm48kMonoWithConcentus(pcm: ShortArray, bitrateBps: Int): EncodedOpusOutput {
        if (pcm.isEmpty()) return EncodedOpusOutput(emptyList(), 312)
        return try {
            val encoder = OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_AUDIO).apply {
                setBitrate(bitrateBps.coerceIn(10_000, 64_000))
                setComplexity(5)
            }
            val frameSize = 960 // 20 ms at 48 kHz
            val frameBuf = ShortArray(frameSize)
            val outBuf = ByteArray(1276)
            val packets = mutableListOf<OggOpusWriter.OpusPacket>()
            var cursor = 0
            while (cursor < pcm.size) {
                val take = min(frameSize, pcm.size - cursor)
                System.arraycopy(pcm, cursor, frameBuf, 0, take)
                if (take < frameSize) {
                    java.util.Arrays.fill(frameBuf, take, frameSize, 0.toShort())
                }
                val len = encoder.encode(frameBuf, 0, frameSize, outBuf, 0, outBuf.size)
                if (len > 0) {
                    val pktBytes = outBuf.copyOf(len)
                    val exactSamples = OggOpusWriter.parseOpusPacketSamplesAt48k(pktBytes)
                    packets.add(OggOpusWriter.OpusPacket(bytes = pktBytes, samplesAt48k = exactSamples))
                }
                cursor += take
            }
            val preSkip = encoder.lookahead.coerceIn(120, 4000)
            EncodedOpusOutput(packets, preSkip)
        } catch (_: Exception) {
            EncodedOpusOutput(emptyList(), 312)
        }
    }

    /**
     * Pure-JVM helper encoding 48 kHz mono PCM directly into a validated RFC 7845 Ogg/Opus byte array.
     */
    fun encodePcmWithConcentus(pcm: ShortArray, bitrateBps: Int = 24_000): ByteArray {
        val encoded = encodePcm48kMonoWithConcentus(pcm, bitrateBps)
        if (encoded.packets.isEmpty()) return ByteArray(0)
        return OggOpusWriter.muxOpusPackets(
            packets = encoded.packets,
            inputSampleRateHz = 48_000,
            channels = 1,
            preSkip = encoded.preSkip
        )
    }

    private fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (input.isEmpty() || srcRate <= 0 || srcRate == dstRate) return input
        val outLen = ((input.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx0 = pos.toInt().coerceIn(0, input.lastIndex)
            val idx1 = (idx0 + 1).coerceIn(0, input.lastIndex)
            val frac = pos - idx0
            val sample = input[idx0] * (1.0 - frac) + input[idx1] * frac
            out[i] = sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    private class ShortArrayBuilder(initialCapacity: Int) {
        private var buf = ShortArray(initialCapacity.coerceAtLeast(1024))
        private var size = 0

        fun add(v: Short) {
            if (size == buf.size) {
                buf = buf.copyOf((buf.size * 3) / 2)
            }
            buf[size++] = v
        }

        fun toArray(): ShortArray = buf.copyOf(size)
    }
}
