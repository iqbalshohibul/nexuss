package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "bot_settings")
data class BotSettingEntity(
    @PrimaryKey val key: String,
    val value: String,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "whatsapp_session")
data class WhatsAppSessionEntity(
    @PrimaryKey val id: Int = 1,
    val phoneNumber: String = "",
    val jid: String = "",
    val status: String = "DISCONNECTED",
    val backendUrl: String = "http://127.0.0.1:8765",
    val pairingCode: String = "",
    val pairingExpiresAt: Long = 0L,
    val lastConnectedAt: Long = 0L,
    val lastError: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "message_records",
    indices = [
        Index(value = ["chatJid"]),
        Index(value = ["isDeleted"]),
        Index(value = ["isEdited"]),
        Index(value = ["timestamp"])
    ]
)
data class MessageRecordEntity(
    @PrimaryKey val messageId: String,
    val chatJid: String,
    val senderJid: String,
    val senderName: String,
    val sourceLabel: String = "",
    val messageType: String, // TEXT, IMAGE, VIDEO, AUDIO, DOCUMENT, STICKER
    val textContent: String = "",
    val caption: String = "",
    val originalText: String = "",
    val previousText: String = "",
    val quotedMessageId: String = "",
    val quotedText: String = "",
    val isGroup: Boolean = false,
    val isViewOnce: Boolean = false,
    val mediaId: String = "",
    val mimeType: String = "",
    val fileName: String = "",
    val mediaPath: String? = null,
    val mediaSizeBytes: Long = 0L,
    val mediaAvailable: Boolean = false,
    val mediaStatus: String = "METADATA_ONLY",
    val failureReason: String = "",
    val isDeleted: Boolean = false,
    val deletedAt: Long? = null,
    val isEdited: Boolean = false,
    val editedText: String = "",
    val editedAt: Long? = null,
    val revisionCount: Int = 0,
    val receivedAt: Long = 0L,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "message_revisions",
    indices = [
        Index(value = ["dedupeKey"], unique = true),
        Index(value = ["messageId", "revisionNumber"]),
        Index(value = ["editTimestamp"])
    ]
)
data class MessageRevisionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val messageId: String,
    val chatJid: String,
    val senderJid: String,
    val senderName: String,
    val sourceLabel: String = "",
    val messageType: String = "TEXT",
    val revisionNumber: Int = 1,
    val originalText: String = "",
    val previousText: String = "",
    val currentText: String = "",
    val editTimestamp: Long = System.currentTimeMillis(),
    val processingStatus: String = "RECORDED",
    val dedupeKey: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "viewonce_records",
    indices = [
        Index(value = ["chatJid"]),
        Index(value = ["timestamp"])
    ]
)
data class ViewOnceRecordEntity(
    @PrimaryKey val messageId: String,
    val chatJid: String,
    val senderName: String,
    val mediaType: String, // IMAGE, VIDEO, AUDIO
    val status: String, // SAVED, FORWARDED, METADATA_ONLY, UNAVAILABLE, EXPIRED
    val sizeBytes: Long = 0L,
    val localPath: String? = null,
    val mediaId: String = "",
    val mimeType: String = "",
    val caption: String = "",
    val failureReason: String = "",
    val isProcessed: Boolean = true,
    val receivedAt: Long = 0L,
    val note: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val expiresAt: Long = 0L
)

@Entity(tableName = "command_stats")
data class CommandStatEntity(
    @PrimaryKey val command: String,
    val category: String,
    val totalCount: Long = 0L,
    val successCount: Long = 0L,
    val errorCount: Long = 0L,
    val avgLatencyMs: Long = 0L,
    val lastUsedAt: Long = 0L
)

@Entity(
    tableName = "job_history",
    indices = [
        Index(value = ["status"]),
        Index(value = ["createdAt"])
    ]
)
data class JobHistoryEntity(
    @PrimaryKey val jobId: String,
    val jobType: String, // COMMAND, STICKER, MEDIA, DOWNLOAD, ANTIDELETE, AI
    val title: String,
    val priority: Int,
    val status: String, // QUEUED, RUNNING, SUCCESS, FAILED, TIMEOUT, CANCELLED
    val durationMs: Long = 0L,
    val outputInfo: String = "",
    val errorMessage: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null
)

@Entity(
    tableName = "activity_logs",
    indices = [
        Index(value = ["level"]),
        Index(value = ["timestamp"])
    ]
)
data class ActivityLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val level: String, // INFO, WARN, ERROR, SECURITY
    val module: String,
    val message: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "chat_memory",
    indices = [Index(value = ["chatJid", "timestamp"])]
)
data class ChatMemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val chatJid: String,
    val role: String, // user, model
    val content: String,
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "group_rules")
data class GroupRuleEntity(
    @PrimaryKey val groupJid: String,
    val groupName: String,
    val welcomeEnabled: Boolean = false,
    val welcomeMessage: String = "Selamat datang @user di grup!",
    val goodbyeEnabled: Boolean = false,
    val goodbyeMessage: String = "Sampai jumpa @user.",
    val antiLink: Boolean = false,
    val antiSpam: Boolean = false,
    val antiFlood: Boolean = false,
    val antiStickerSpam: Boolean = false,
    val maxMessagesPerWindow: Int = 6,
    val maxStickersPerWindow: Int = 4,
    val isBotAdmin: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "antidelete_filters")
data class AntiDeleteFilterEntity(
    @PrimaryKey val jid: String,
    val displayName: String,
    val filterMode: String // ALLOW, IGNORE
)
