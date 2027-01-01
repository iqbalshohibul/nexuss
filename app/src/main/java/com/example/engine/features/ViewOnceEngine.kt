package com.example.engine.features

import android.content.Context
import com.example.data.local.ViewOnceRecordEntity
import com.example.data.model.WibTime
import com.example.data.repository.NexusRepository
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient
import java.io.File

/**
 * ViewOnce Management Engine.
 * Logs ViewOnce events received through the user's own linked session, downloads cached media
 * from the Go backend (`/api/v1/media/{id}` / `/api/v1/viewonce/media/{id}`) into persistent
 * local storage (`filesDir/viewonce_cache`), and coordinates automatic forwarding with WIB timestamps.
 */
class ViewOnceEngine(
    private val context: Context,
    private val repo: NexusRepository,
    private val backend: WhatsAppBackendClient
) {
    private val cacheFolder: File by lazy {
        File(context.filesDir, "viewonce_cache").apply { mkdirs() }
    }

    private val maxCacheBytes = 120L * 1024L * 1024L

    suspend fun handleViewOnceEvent(event: IncomingWaEvent): String {
        val settings = repo.getSettings()
        if (!settings.botEnabled || !settings.viewOnceEnabled) {
            return "ViewOnce manager nonaktif."
        }
        if (event.messageId.isBlank()) return "Message ID kosong."

        val existing = repo.getViewOnceById(event.messageId)
        val existingFile = existing?.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        val maxBytes = settings.viewOnceMaxSizeMb.toLong() * 1024L * 1024L
        val tooLarge = event.mediaSizeBytes > maxBytes && event.mediaSizeBytes > 0L
        val isLockedUnavailable = event.messageType.equals("VIEW_ONCE_LOCKED", ignoreCase = true)

        val resolvedMime = event.mimeType.ifBlank {
            when (event.messageType.uppercase()) {
                "VIDEO" -> "video/mp4"
                "AUDIO" -> "audio/ogg; codecs=opus"
                "STICKER" -> "image/webp"
                else -> "image/jpeg"
            }
        }

        // Reuse already-saved valid local media to avoid duplicate downloads
        var localSavedPath: String? = existingFile?.absolutePath
        var resolvedMediaId = event.mediaId.ifBlank { existing?.mediaId.orEmpty() }
        var actualSize = existingFile?.length() ?: event.mediaSizeBytes
        var downloadFailure = event.failureReason.ifBlank { event.reason }

        val shouldAttemptDownload = localSavedPath == null &&
            settings.autoPeekViewOnce &&
            settings.viewOnceSaveMedia &&
            !isLockedUnavailable &&
            !tooLarge &&
            (event.mediaId.isNotBlank() || event.mediaAvailable)

        if (shouldAttemptDownload) {
            val ext = extensionForMime(resolvedMime, event.messageType)
            val safeName = event.messageId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36)
            val destFile = File(cacheFolder, "vo_${safeName}.$ext")
            val okByMedia = if (event.mediaId.isNotBlank()) backend.downloadCachedMedia(event.mediaId, destFile) else false
            if (okByMedia && destFile.exists() && destFile.length() > 0L) {
                localSavedPath = destFile.absolutePath
                actualSize = destFile.length()
                downloadFailure = ""
            } else {
                val dl = backend.downloadViewOnceById(event.messageId, destFile)
                if (dl.ok && destFile.exists() && destFile.length() > 0L) {
                    localSavedPath = destFile.absolutePath
                    actualSize = destFile.length()
                    if (dl.mediaId.isNotBlank()) resolvedMediaId = dl.mediaId
                    downloadFailure = ""
                } else {
                    destFile.delete()
                    if (downloadFailure.isBlank()) {
                        downloadFailure = dl.error.ifBlank { "Media belum tersedia di cache backend." }
                    }
                }
            }
            pruneCacheToLimit()
        }

        // Never report SAVED/AVAILABLE unless an actual non-empty file exists locally (or backend already forwarded it).
        val status = when {
            isLockedUnavailable -> "UNAVAILABLE"
            event.alreadyForwarded && localSavedPath != null -> "FORWARDED"
            localSavedPath != null -> "SAVED"
            tooLarge -> "EXPIRED"
            !settings.autoPeekViewOnce -> "METADATA_ONLY"
            !settings.viewOnceSaveMedia -> "METADATA_ONLY"
            event.alreadyForwarded && event.mediaAvailable -> "FORWARDED"
            else -> "UNAVAILABLE"
        }
        val targetDisplay = when {
            settings.viewOnceTargetJid.equals("both", ignoreCase = true) ->
                "Owner DM & Chat Asal (${event.chatJid})"
            settings.viewOnceTargetJid.equals("chat", ignoreCase = true) ||
                settings.viewOnceTargetJid.equals("same", ignoreCase = true) -> "Chat Asal (${event.chatJid})"
            settings.viewOnceTargetJid.isBlank() || settings.viewOnceTargetJid.equals("owner", ignoreCase = true) ->
                backend.resolveSelfJid().ifBlank { "WA Tertaut (self)" }
            else -> settings.viewOnceTargetJid
        }
        val sourceLabel = event.sourceLabel.ifBlank {
            when {
                event.isStatus || event.chatJid == "status@broadcast" -> "Status WA (Story)"
                event.isGroup || event.chatJid.endsWith("@g.us") -> "Grup WhatsApp"
                else -> "Chat Pribadi"
            }
        }
        val wibTime = WibTime.formatDateTime(event.timestamp)
        val rawSender = event.senderName.ifBlank { "Pengirim" }
        val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"
        val note = when {
            isLockedUnavailable -> "[$sourceLabel • $wibTime] ${downloadFailure.ifBlank { "Payload ViewOnce tidak tersedia dari server WhatsApp." }}"
            event.alreadyForwarded && localSavedPath != null ->
                "[$sourceLabel • $wibTime] Media ViewOnce tersimpan (${actualSize / 1024} KB) & otomatis dikirim ke $targetDisplay."
            event.alreadyForwarded && event.mediaAvailable ->
                "[$sourceLabel • $wibTime] Media ViewOnce dilaporkan terkirim ke $targetDisplay."
            localSavedPath != null ->
                "[$sourceLabel • $wibTime] Media ViewOnce berhasil diunduh ke cache lokal (${actualSize / 1024} KB)."
            !settings.autoPeekViewOnce -> "[$sourceLabel • $wibTime] Auto-Peek nonaktif; hanya metadata dicatat."
            tooLarge -> "[$sourceLabel • $wibTime] Ukuran melebihi batas ${settings.viewOnceMaxSizeMb} MB."
            !settings.viewOnceSaveMedia -> "[$sourceLabel • $wibTime] Hanya metadata dicatat (penyimpanan media dinonaktifkan)."
            !event.mediaAvailable -> "[$sourceLabel • $wibTime] ${downloadFailure.ifBlank { "Konten media tidak tersedia dari protokol/pengirim." }}"
            else -> "[$sourceLabel • $wibTime] Auto-Peek aktif; metadata tercatat, namun file media belum tersedia lokal (${downloadFailure.ifBlank { "cache backend kosong" }})."
        }

        val expiresAt = System.currentTimeMillis() + settings.viewOnceRetentionDays * 86_400_000L
        repo.saveViewOnceRecord(
            ViewOnceRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderName = labeledSender,
                mediaType = event.messageType.uppercase(),
                status = status,
                sizeBytes = actualSize,
                localPath = localSavedPath,
                mediaId = resolvedMediaId,
                mimeType = resolvedMime,
                caption = event.caption.ifBlank { existing?.caption.orEmpty() },
                failureReason = if (localSavedPath != null) "" else downloadFailure,
                isProcessed = true,
                receivedAt = existing?.receivedAt?.takeIf { it > 0L } ?: System.currentTimeMillis(),
                note = note,
                timestamp = existing?.timestamp?.takeIf { it > 0L } ?: event.timestamp,
                expiresAt = expiresAt
            )
        )

        repo.log(
            if (isLockedUnavailable || status == "UNAVAILABLE") "WARN" else "INFO",
            "ViewOnce",
            "[PEEK] Event ${event.messageType} (id=${event.messageId}, status=$status, local=${localSavedPath != null}, dup=${existing != null}, reason=${downloadFailure.take(80)})."
        )

        if (existing == null && !event.alreadyForwarded && settings.autoPeekViewOnce && settings.viewOnceNotify) {
            val targets = resolveTargets(settings.viewOnceTargetJid, event.chatJid)
            if (localSavedPath != null) {
                val file = File(localSavedPath)
                if (file.exists() && file.length() > 0L) {
                    var anySent = false
                    for (target in targets) {
                        val sent = backend.sendMediaFile(
                            chatJid = target,
                            file = file,
                            mimeType = resolvedMime,
                            caption = "[VIEWONCE]\nSumber: $sourceLabel\nPengirim: $rawSender\nTipe: ${event.messageType}\nWaktu: $wibTime",
                            fileName = file.name
                        )
                        if (sent.ok) anySent = true
                    }
                    if (anySent) return note
                }
            }
            for (target in targets) {
                backend.sendTextMessage(
                    target,
                    "[VIEWONCE]\nSumber: $sourceLabel\nPengirim: $rawSender\nTipe: ${event.messageType}\nWaktu: $wibTime\nStatus: $status\n$note"
                )
            }
        }
        return note
    }

    suspend fun fetchFromBackendCache(record: ViewOnceRecordEntity): Pair<Boolean, String> {
        val ext = extensionForMime(record.mimeType, record.mediaType)
        val safeName = record.messageId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(36)
        val destFile = File(cacheFolder, "vo_${safeName}.$ext")

        var resolvedMediaId = record.mediaId
        var resolvedMime = record.mimeType.ifBlank { defaultMime(record.mediaType) }
        var downloaded = false
        var errDetail = ""

        if (record.mediaId.isNotBlank()) {
            downloaded = backend.downloadCachedMedia(record.mediaId, destFile)
        }
        if (!downloaded) {
            val dl = backend.downloadViewOnceById(record.messageId, destFile)
            downloaded = dl.ok
            errDetail = dl.error
            if (dl.mediaId.isNotBlank()) resolvedMediaId = dl.mediaId
            if (dl.mimeType.isNotBlank()) resolvedMime = dl.mimeType
        }

        if (!downloaded || !destFile.exists() || destFile.length() == 0L) {
            destFile.delete()
            val reason = errDetail.ifBlank { "Media ViewOnce belum tersedia di cache backend." }
            repo.saveViewOnceRecord(record.copy(status = "UNAVAILABLE", failureReason = reason, localPath = null))
            repo.log("WARN", "ViewOnce", "[PEEK] Ambil cache gagal (id=${record.messageId}): $reason")
            return false to reason
        }

        pruneCacheToLimit()
        val updated = record.copy(
            status = if (record.status == "FORWARDED") "FORWARDED" else "SAVED",
            sizeBytes = destFile.length(),
            localPath = destFile.absolutePath,
            mediaId = resolvedMediaId,
            mimeType = resolvedMime,
            failureReason = ""
        )
        repo.saveViewOnceRecord(updated)
        repo.log("INFO", "ViewOnce", "[PEEK] Cache ViewOnce tersimpan lokal (id=${record.messageId}, ${destFile.length()} byte).")
        return true to "Media ViewOnce diambil dari backend cache (${destFile.length() / 1024} KB)."
    }

    fun getLocalCacheStats(): Pair<Int, Long> {
        val files = cacheFolder.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }.orEmpty()
        return files.size to files.sumOf { it.length() }
    }

    private fun pruneCacheToLimit() {
        val files = cacheFolder.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= maxCacheBytes) return
        val target = maxCacheBytes * 3 / 4
        for (f in files) {
            if (total <= target) break
            val sz = f.length()
            if (f.delete()) {
                total -= sz
            }
        }
    }

    private fun resolveTargets(configuredTarget: String, originChatJid: String): List<String> {
        val self = backend.resolveSelfJid().ifBlank { "self" }
        val normalized = configuredTarget.trim()
        return when {
            normalized.equals("both", ignoreCase = true) -> {
                val list = mutableListOf(self)
                val sameAsSelf = originChatJid.isBlank() ||
                    originChatJid == self ||
                    (self.substringBefore("@").isNotBlank() && self.substringBefore("@") == originChatJid.substringBefore("@"))
                if (!sameAsSelf) list.add(originChatJid)
                list
            }
            normalized.equals("chat", ignoreCase = true) || normalized.equals("same", ignoreCase = true) ->
                listOf(originChatJid.ifBlank { self })
            normalized.isBlank() || normalized.equals("owner", ignoreCase = true) ->
                listOf(self)
            else -> listOf(normalized)
        }
    }

    private fun defaultMime(mediaType: String): String = when (mediaType.uppercase()) {
        "VIDEO" -> "video/mp4"
        "AUDIO" -> "audio/ogg; codecs=opus"
        "STICKER" -> "image/webp"
        else -> "image/jpeg"
    }

    private fun extensionForMime(mime: String, mediaType: String): String {
        val m = mime.lowercase()
        return when {
            m.contains("mp4") || mediaType.equals("VIDEO", true) -> "mp4"
            m.contains("ogg") || m.contains("opus") || mediaType.equals("AUDIO", true) -> "ogg"
            m.contains("webp") -> "webp"
            m.contains("png") -> "png"
            else -> "jpg"
        }
    }
}
