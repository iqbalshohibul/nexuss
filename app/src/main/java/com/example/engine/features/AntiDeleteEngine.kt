package com.example.engine.features

import com.example.data.local.MessageRecordEntity
import com.example.data.model.WibTime
import com.example.data.repository.NexusRepository
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient
import kotlinx.coroutines.flow.first

/**
 * Ghost Mode / Anti-Delete & Anti-Edit Engine.
 * Saves incoming message metadata IMMEDIATELY before any asynchronous media retrieval
 * so rapid revoke or edit events never beat the database insert.
 * All timestamps are formatted in WIB (Asia/Jakarta, UTC+7).
 */
class AntiDeleteEngine(
    private val repo: NexusRepository,
    private val backend: WhatsAppBackendClient
) {
    /**
     * Records metadata immediately upon event arrival.
     */
    suspend fun captureMessageMetadata(event: IncomingWaEvent): Boolean {
        val settings = repo.getSettings()
        if (!settings.botEnabled) return false
        val isStatus = event.isStatus || event.chatJid == "status@broadcast"
        val allowAntiDelete = settings.antiDeleteEnabled &&
            (isStatus || (event.isGroup && settings.antiDeleteGroup) || (!event.isGroup && settings.antiDeletePrivate))
        val allowAntiEdit = settings.antiEditEnabled &&
            (isStatus || (event.isGroup && settings.antiEditGroup) || (!event.isGroup && settings.antiEditPrivate))
        if (!allowAntiDelete && !allowAntiEdit) return false
        if (isFilteredOut(event.chatJid, event.senderJid)) return false
        if (event.messageId.isBlank()) return false

        val existing = repo.getMessageById(event.messageId)
        val sourceLabel = resolveSourceLabel(event)
        val rawSender = event.senderName.ifBlank { "Pengirim" }
        val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"

        val resolvedOriginal = existing?.originalText?.ifBlank { null }
            ?: event.originalText.ifBlank { event.text.ifBlank { event.caption } }
        val resolvedStatus = when {
            event.mediaStatus.isNotBlank() -> event.mediaStatus
            event.mediaAvailable -> "SAVED"
            else -> existing?.mediaStatus ?: "METADATA_ONLY"
        }

        repo.saveMessageRecord(
            MessageRecordEntity(
                messageId = event.messageId,
                chatJid = event.chatJid,
                senderJid = event.senderJid,
                senderName = labeledSender,
                sourceLabel = sourceLabel,
                messageType = event.messageType.uppercase(),
                textContent = event.text.ifBlank { existing?.textContent.orEmpty() },
                caption = event.caption.ifBlank { existing?.caption.orEmpty() },
                originalText = resolvedOriginal,
                previousText = existing?.previousText.orEmpty(),
                quotedMessageId = event.quotedMessageId.ifBlank { existing?.quotedMessageId.orEmpty() },
                quotedText = event.quotedText.ifBlank { existing?.quotedText.orEmpty() },
                isGroup = event.isGroup,
                isViewOnce = event.isViewOnce || (existing?.isViewOnce == true),
                mediaId = event.mediaId.ifBlank { existing?.mediaId.orEmpty() },
                mimeType = event.mimeType.ifBlank { existing?.mimeType.orEmpty() },
                fileName = event.fileName.ifBlank { existing?.fileName.orEmpty() },
                mediaPath = existing?.mediaPath,
                mediaSizeBytes = if (event.mediaSizeBytes > 0L) event.mediaSizeBytes else existing?.mediaSizeBytes ?: 0L,
                mediaAvailable = (event.mediaAvailable && settings.antiDeleteSaveMedia) || (existing?.mediaAvailable == true),
                mediaStatus = resolvedStatus,
                failureReason = event.failureReason.ifBlank { existing?.failureReason.orEmpty() },
                isDeleted = existing?.isDeleted == true,
                deletedAt = existing?.deletedAt,
                isEdited = existing?.isEdited == true,
                editedText = existing?.editedText.orEmpty(),
                editedAt = existing?.editedAt,
                revisionCount = existing?.revisionCount ?: 0,
                receivedAt = existing?.receivedAt?.takeIf { it > 0L } ?: event.receivedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                timestamp = existing?.timestamp?.takeIf { it > 0L } ?: event.timestamp
            )
        )
        return true
    }

    /**
     * Handles a message revoke event and dispatches recovery info (plus media via Go backend)
     * to the configured target chat or the linked device's own WhatsApp number.
     */
    suspend fun handleRevokeEvent(event: IncomingWaEvent): String {
        val settings = repo.getSettings()
        if (!settings.antiDeleteEnabled) return "Anti-Delete nonaktif."

        val messageId = event.messageId
        val deletedAt = if (event.timestamp > 0L) event.timestamp else System.currentTimeMillis()
        val marked = repo.markMessageDeleted(messageId, deletedAt)
        var original = repo.getMessageById(messageId)
        val sourceLabel = original?.sourceLabel?.ifBlank { null } ?: resolveSourceLabel(event)

        // Fallback to enriched persistent SQLite cache payload emitted by Go backend
        if (original == null && (event.text.isNotBlank() || event.caption.isNotBlank() || event.mediaAvailable)) {
            val rawSender = event.senderName.ifBlank { "Pengirim" }
            val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"
            val origTs = if (event.originalTimestamp > 0L) event.originalTimestamp else event.timestamp
            val fallback = MessageRecordEntity(
                messageId = messageId,
                chatJid = event.chatJid,
                senderJid = event.senderJid,
                senderName = labeledSender,
                sourceLabel = sourceLabel,
                messageType = event.messageType.ifBlank { "TEXT" }.uppercase(),
                textContent = event.text,
                caption = event.caption,
                originalText = event.originalText.ifBlank { event.text.ifBlank { event.caption } },
                isGroup = event.isGroup,
                mediaSizeBytes = event.mediaSizeBytes,
                mediaAvailable = event.mediaAvailable,
                mediaStatus = if (event.mediaAvailable) "SAVED" else "METADATA_ONLY",
                isDeleted = true,
                deletedAt = deletedAt,
                receivedAt = System.currentTimeMillis(),
                timestamp = origTs
            )
            repo.saveMessageRecord(fallback)
            original = fallback
        }

        if (original == null) {
            repo.log("WARN", "AntiDelete", "Pesan revoke diterima tetapi metadata belum tercatat ($messageId, sumber=$sourceLabel).")
            return "Metadata pesan asli tidak tersedia sebelum penghapusan."
        }
        if (!marked) {
            repo.markMessageDeleted(messageId, deletedAt)
        }

        val sentStr = WibTime.formatDateTime(original.timestamp)
        val delStr = WibTime.formatTime(deletedAt)

        val summary = buildString {
            append("[ANTI-DELETE]\n")
            append("Sumber: $sourceLabel\n")
            append("Dari: ${original.senderName}\n")
            append("Tipe: ${original.messageType}\n")
            append("Dikirim: $sentStr\n")
            append("Dihapus: $delStr\n")
            if (original.textContent.isNotBlank()) {
                append("Pesan: ${original.textContent}\n")
            }
            if (original.caption.isNotBlank()) {
                append("Caption: ${original.caption}\n")
            }
            if (original.quotedText.isNotBlank()) {
                append("Kutipan: ${original.quotedText}\n")
            }
            if (original.messageType != "TEXT" && !original.mediaAvailable && !event.mediaAvailable) {
                append("Status media: Tidak tersedia / sudah tidak dapat diambil.\n")
            }
        }.trim()

        repo.log("INFO", "AntiDelete", "Pesan ${original.messageType} terhapus dicatat (${original.senderName}, sumber=$sourceLabel, waktu=$delStr, forwarded=${event.alreadyForwarded}).")

        // Avoid double-sending when the Go backend already forwarded text + cached media
        if (!event.alreadyForwarded) {
            val target = settings.antiDeleteTargetJid.ifBlank { backend.resolveSelfJid().ifBlank { "self" } }
            backend.sendTextMessage(target, summary)
        }
        return summary
    }

    /**
     * Handles an edited message event independently from Anti-Delete:
     * deduplicates repeated events, preserves full multi-revision history (original, previous, current),
     * and dispatches ANTI EDIT DETECTED notifications when configured.
     */
    suspend fun handleEditEvent(event: IncomingWaEvent): String {
        val settings = repo.getSettings()
        if (!settings.botEnabled || !settings.antiEditEnabled) return "Anti-Edit nonaktif."

        val isStatus = event.isStatus || event.chatJid == "status@broadcast"
        if (!isStatus && event.isGroup && !settings.antiEditGroup) return "Anti-Edit grup nonaktif."
        if (!isStatus && !event.isGroup && !settings.antiEditPrivate) return "Anti-Edit pribadi nonaktif."

        val messageId = event.messageId.trim()
        if (messageId.isBlank()) return "Message ID edit kosong."

        val editedAt = when {
            event.editTimestamp > 0L -> event.editTimestamp
            event.timestamp > 0L -> event.timestamp
            else -> System.currentTimeMillis()
        }
        val newContent = event.newText.ifBlank { event.quotedText }.trim()
        if (newContent.isBlank()) {
            repo.log("INFO", "AntiEdit", "[ANTI-EDIT] Edit kosong diabaikan (id=$messageId).")
            return "Edit kosong diabaikan."
        }

        val sourceLabel = resolveSourceLabel(event)
        val rawSender = event.senderName.ifBlank { "Pengirim" }
        val labeledSender = if (rawSender.contains(sourceLabel)) rawSender else "$rawSender [$sourceLabel]"

        // Handle encrypted-edit notices honestly without polluting revision history
        if (event.processingStatus.equals("ENCRYPTED_UNAVAILABLE", ignoreCase = true)) {
            val detail = event.failureReason.ifBlank { event.reason }.ifBlank { "message secret tidak tersedia pada sesi tertaut" }
            repo.log("WARN", "AntiEdit", "[ANTI-EDIT] Gagal mendekripsi edit (id=$messageId, sumber=$sourceLabel, alasan=$detail).")
            return "ANTI EDIT DETECTED\nPengirim: $labeledSender\nChat: $sourceLabel\nStatus: Edit terenkripsi gagal didekripsi ($detail)."
        }

        val fallbackOriginal = event.originalText.ifBlank { event.text }.trim()
        val fallbackCaption = event.caption.trim()

        val saveRes = repo.recordMessageEditRevision(
            messageId = messageId,
            chatJid = event.chatJid,
            senderJid = event.senderJid,
            senderName = labeledSender,
            sourceLabel = sourceLabel,
            messageType = event.messageType.ifBlank { "TEXT" }.uppercase(),
            newText = newContent,
            fallbackOriginalText = fallbackOriginal,
            fallbackCaption = fallbackCaption,
            isGroup = event.isGroup,
            editTimestamp = editedAt,
            originalTimestamp = event.originalTimestamp,
            mediaSizeBytes = event.mediaSizeBytes,
            mediaAvailable = event.mediaAvailable
        )

        if (saveRes.isDuplicate || saveRes.revision == null) {
            repo.log("INFO", "AntiEdit", "[ANTI-EDIT] Event edit duplikat diabaikan (id=$messageId).")
            return "Edit duplikat diabaikan."
        }

        val rev = saveRes.revision
        repo.log(
            "INFO",
            "AntiEdit",
            "[ANTI-EDIT] Edit event detected (id=$messageId) | originalFound=${saveRes.originalFound} | prevAvail=${saveRes.previousAvailable} | rev=${rev.revisionNumber} | status=${rev.processingStatus} | forwarded=${event.alreadyForwarded}"
        )

        val editStr = WibTime.formatDateTime(editedAt)
        val prevDisplay = rev.previousText.ifBlank { "(versi sebelumnya tidak tersedia di cache)" }
        val newDisplay = rev.currentText.ifBlank { "(kosong)" }
        val summary = buildString {
            append("ANTI EDIT DETECTED\n")
            append("Pengirim: ${rev.senderName}\n")
            append("Chat: ${rev.sourceLabel.ifBlank { sourceLabel }}\n")
            append("Pesan sebelumnya: $prevDisplay\n")
            append("Pesan terbaru: $newDisplay\n")
            append("Revisi: ${rev.revisionNumber}\n")
            append("Waktu edit: $editStr")
        }

        if (!event.alreadyForwarded && settings.antiEditNotify) {
            val target = settings.antiEditTargetJid.ifBlank { backend.resolveSelfJid().ifBlank { "self" } }
            val sent = backend.sendTextMessage(target, summary)
            if (sent.ok) {
                repo.log("INFO", "AntiEdit", "[ANTI-EDIT] Notification dispatched (id=$messageId, rev=${rev.revisionNumber}).")
            } else {
                repo.log("WARN", "AntiEdit", "[ANTI-EDIT] Notification failed (id=$messageId): ${sent.message}")
            }
        }
        return summary
    }

    private fun resolveSourceLabel(event: IncomingWaEvent): String {
        if (event.sourceLabel.isNotBlank()) return event.sourceLabel
        return when {
            event.isStatus || event.chatJid == "status@broadcast" -> "Status WA (Story)"
            event.isGroup || event.chatJid.endsWith("@g.us") -> "Grup WhatsApp"
            else -> "Chat Pribadi"
        }
    }

    private suspend fun isFilteredOut(chatJid: String, senderJid: String): Boolean {
        val filters = repo.antiDeleteFiltersFlow.first()
        if (filters.isEmpty()) return false
        val ignoreMatch = filters.any { it.filterMode == "IGNORE" && (it.jid == chatJid || it.jid == senderJid) }
        if (ignoreMatch) return true
        val allowList = filters.filter { it.filterMode == "ALLOW" }
        if (allowList.isNotEmpty()) {
            return allowList.none { it.jid == chatJid || it.jid == senderJid }
        }
        return false
    }
}
