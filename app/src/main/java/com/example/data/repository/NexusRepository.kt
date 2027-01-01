package com.example.data.repository

import android.content.Context
import androidx.room.withTransaction
import com.example.data.local.*
import com.example.data.model.BotSettings
import com.example.data.model.ConnectionStatus
import com.example.security.SecureKeyStore
import com.example.security.SecurityUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Single repository coordinating Room SQLite persistence, encrypted secret storage,
 * retention cleanup, and sanitized logging.
 */
class NexusRepository(
    private val context: Context,
    private val db: NexusDatabase,
    val secureStore: SecureKeyStore
) {
    private val settingsDao = db.settingsDao()
    private val sessionDao = db.sessionDao()
    private val messageDao = db.messageRecordDao()
    private val revisionDao = db.messageRevisionDao()
    private val viewOnceDao = db.viewOnceDao()
    private val commandStatDao = db.commandStatDao()
    private val jobDao = db.jobHistoryDao()
    private val logDao = db.activityLogDao()
    private val memoryDao = db.chatMemoryDao()
    private val groupDao = db.groupRuleDao()
    private val filterDao = db.antiDeleteFilterDao()

    val settingsFlow: Flow<BotSettings> = settingsDao.observeAll().map { rows ->
        mapRowsToSettings(rows.associate { it.key to it.value })
    }

    val sessionFlow: Flow<WhatsAppSessionEntity> = sessionDao.observeSession().map {
        it ?: WhatsAppSessionEntity()
    }

    val deletedMessagesFlow: Flow<List<MessageRecordEntity>> = messageDao.observeDeleted()
    val editedMessagesFlow: Flow<List<MessageRecordEntity>> = messageDao.observeEdited()
    val totalMessagesCountFlow: Flow<Int> = messageDao.observeTotalCount()
    val deletedMessagesCountFlow: Flow<Int> = messageDao.observeDeletedCount()
    val editedMessagesCountFlow: Flow<Int> = messageDao.observeEditedCount()
    val messageRevisionsCountFlow: Flow<Int> = revisionDao.observeCount()
    val recentRevisionsFlow: Flow<List<MessageRevisionEntity>> = revisionDao.observeRecent()
    val viewOnceFlow: Flow<List<ViewOnceRecordEntity>> = viewOnceDao.observeAll()
    val commandStatsFlow: Flow<List<CommandStatEntity>> = commandStatDao.observeAll()
    val totalCommandSuccessFlow: Flow<Long> = commandStatDao.observeTotalSuccess()
    val totalCommandErrorFlow: Flow<Long> = commandStatDao.observeTotalErrors()
    val recentJobsFlow: Flow<List<JobHistoryEntity>> = jobDao.observeRecent()
    val recentLogsFlow: Flow<List<ActivityLogEntity>> = logDao.observeRecent()
    val groupRulesFlow: Flow<List<GroupRuleEntity>> = groupDao.observeAll()
    val antiDeleteFiltersFlow: Flow<List<AntiDeleteFilterEntity>> = filterDao.observeAll()

    suspend fun getSettings(): BotSettings {
        val map = settingsDao.getAll().associate { it.key to it.value }
        return mapRowsToSettings(map)
    }

    suspend fun updateSetting(key: String, value: String) {
        settingsDao.upsert(BotSettingEntity(key = key, value = value))
    }

    suspend fun saveSettings(settings: BotSettings) {
        val now = System.currentTimeMillis()
        val entries = settingsToMap(settings).map { (k, v) ->
            BotSettingEntity(key = k, value = v, updatedAt = now)
        }
        settingsDao.upsertAll(entries)
    }

    suspend fun resetSettingsToDefault() {
        settingsDao.clearAll()
        saveSettings(BotSettings())
        log("WARN", "Settings", "Semua pengaturan direset ke nilai default.")
    }

    suspend fun getSession(): WhatsAppSessionEntity = sessionDao.getSession() ?: WhatsAppSessionEntity()

    suspend fun updateSession(
        phoneNumber: String? = null,
        jid: String? = null,
        status: ConnectionStatus? = null,
        backendUrl: String? = null,
        pairingCode: String? = null,
        pairingExpiresAt: Long? = null,
        lastConnectedAt: Long? = null,
        lastError: String? = null
    ) {
        val cur = getSession()
        sessionDao.upsert(
            cur.copy(
                phoneNumber = phoneNumber ?: cur.phoneNumber,
                jid = jid ?: cur.jid,
                status = status?.name ?: cur.status,
                backendUrl = backendUrl ?: cur.backendUrl,
                pairingCode = pairingCode ?: cur.pairingCode,
                pairingExpiresAt = pairingExpiresAt ?: cur.pairingExpiresAt,
                lastConnectedAt = lastConnectedAt ?: cur.lastConnectedAt,
                lastError = lastError ?: cur.lastError,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun saveMessageRecord(record: MessageRecordEntity) {
        messageDao.upsert(record)
    }

    suspend fun getMessageById(messageId: String): MessageRecordEntity? = messageDao.getById(messageId)

    suspend fun markMessageDeleted(messageId: String, deletedAt: Long = System.currentTimeMillis()): Boolean {
        return messageDao.markDeleted(messageId, deletedAt) > 0
    }

    suspend fun markMessageEdited(messageId: String, editedText: String, editedAt: Long = System.currentTimeMillis()): Boolean {
        return messageDao.markEdited(messageId, editedText, editedAt) > 0
    }

    data class RevisionSaveResult(
        val revision: MessageRevisionEntity?,
        val isDuplicate: Boolean,
        val originalFound: Boolean,
        val previousAvailable: Boolean
    )

    /**
     * Atomically deduplicates and appends an edit revision while keeping originalText immutable.
     */
    suspend fun recordMessageEditRevision(
        messageId: String,
        chatJid: String,
        senderJid: String,
        senderName: String,
        sourceLabel: String,
        messageType: String,
        newText: String,
        fallbackOriginalText: String,
        fallbackCaption: String,
        isGroup: Boolean,
        editTimestamp: Long,
        originalTimestamp: Long,
        mediaSizeBytes: Long = 0L,
        mediaAvailable: Boolean = false
    ): RevisionSaveResult = db.withTransaction {
        val cleanNew = newText.trim()
        val dedupeKey = makeEditDedupeKey(messageId, cleanNew)
        if (revisionDao.getByDedupeKey(dedupeKey) != null) {
            return@withTransaction RevisionSaveResult(null, isDuplicate = true, originalFound = true, previousAvailable = true)
        }

        val existing = messageDao.getById(messageId)
        val latestRev = revisionDao.getLatestForMessage(messageId)

        if (latestRev != null && latestRev.currentText.trim() == cleanNew) {
            return@withTransaction RevisionSaveResult(null, isDuplicate = true, originalFound = existing != null, previousAvailable = true)
        }

        val resolvedOriginal = when {
            latestRev != null && latestRev.originalText.isNotBlank() -> latestRev.originalText.trim()
            existing != null && existing.originalText.isNotBlank() -> existing.originalText.trim()
            existing != null && existing.textContent.isNotBlank() -> existing.textContent.trim()
            existing != null && existing.caption.isNotBlank() -> existing.caption.trim()
            fallbackOriginalText.isNotBlank() -> fallbackOriginalText.trim()
            fallbackCaption.isNotBlank() -> fallbackCaption.trim()
            else -> ""
        }

        val resolvedPrevious = when {
            latestRev != null && latestRev.currentText.isNotBlank() -> latestRev.currentText.trim()
            resolvedOriginal.isNotBlank() -> resolvedOriginal
            else -> ""
        }

        // Ignore bogus edit event identical to unedited original message
        if (latestRev == null && existing != null && resolvedOriginal.isNotBlank() && resolvedOriginal == cleanNew) {
            return@withTransaction RevisionSaveResult(null, isDuplicate = true, originalFound = true, previousAvailable = true)
        }

        val nextRev = maxOf((latestRev?.revisionNumber ?: 0), (existing?.revisionCount ?: 0)) + 1
        val resolvedStatus = if (existing == null && resolvedOriginal.isBlank()) "ORIGINAL_UNAVAILABLE" else "RECORDED"
        val resolvedType = existing?.messageType?.ifBlank { null } ?: messageType.ifBlank { "TEXT" }.uppercase()
        val resolvedSender = existing?.senderName?.ifBlank { null } ?: senderName.ifBlank { "Pengirim" }
        val resolvedSenderJid = existing?.senderJid?.ifBlank { null } ?: senderJid
        val resolvedSource = existing?.sourceLabel?.ifBlank { null } ?: sourceLabel

        val rev = MessageRevisionEntity(
            messageId = messageId,
            chatJid = chatJid,
            senderJid = resolvedSenderJid,
            senderName = resolvedSender,
            sourceLabel = resolvedSource,
            messageType = resolvedType,
            revisionNumber = nextRev,
            originalText = resolvedOriginal,
            previousText = resolvedPrevious,
            currentText = cleanNew,
            editTimestamp = editTimestamp,
            processingStatus = resolvedStatus,
            dedupeKey = dedupeKey,
            createdAt = System.currentTimeMillis()
        )
        val insertedId = revisionDao.insertIgnore(rev)
        if (insertedId <= 0L) {
            return@withTransaction RevisionSaveResult(null, isDuplicate = true, originalFound = existing != null, previousAvailable = resolvedPrevious.isNotBlank())
        }

        if (existing != null) {
            messageDao.markEditedWithRevision(
                messageId = messageId,
                originalText = resolvedOriginal,
                previousText = resolvedPrevious,
                editedText = cleanNew,
                editedAt = editTimestamp,
                revisionCount = nextRev
            )
        } else {
            val origTs = if (originalTimestamp > 0L) originalTimestamp else editTimestamp
            messageDao.upsert(
                MessageRecordEntity(
                    messageId = messageId,
                    chatJid = chatJid,
                    senderJid = resolvedSenderJid,
                    senderName = resolvedSender,
                    sourceLabel = resolvedSource,
                    messageType = resolvedType,
                    textContent = fallbackOriginalText,
                    caption = fallbackCaption,
                    originalText = resolvedOriginal,
                    previousText = resolvedPrevious,
                    isGroup = isGroup,
                    mediaSizeBytes = mediaSizeBytes,
                    mediaAvailable = mediaAvailable,
                    isEdited = true,
                    editedText = cleanNew,
                    editedAt = editTimestamp,
                    revisionCount = nextRev,
                    receivedAt = System.currentTimeMillis(),
                    timestamp = origTs
                )
            )
        }

        RevisionSaveResult(
            revision = rev.copy(id = insertedId),
            isDuplicate = false,
            originalFound = existing != null || resolvedOriginal.isNotBlank(),
            previousAvailable = resolvedPrevious.isNotBlank()
        )
    }

    suspend fun getRevisionsForMessage(messageId: String): List<MessageRevisionEntity> =
        revisionDao.getByMessageId(messageId)

    suspend fun findMessagesBySender(query: String, limit: Int = 10): List<MessageRecordEntity> =
        messageDao.findBySender(query, limit)

    suspend fun findMessagesByChat(chatJid: String, limit: Int = 10): List<MessageRecordEntity> =
        messageDao.findByChat(chatJid, limit)

    suspend fun searchMessages(query: String, limit: Int = 10): List<MessageRecordEntity> =
        messageDao.searchMessages(query, limit)

    suspend fun getRecentDeletedMessages(limit: Int = 10): List<MessageRecordEntity> =
        messageDao.getRecentDeleted(limit)

    suspend fun getRecentEditedMessages(limit: Int = 10): List<MessageRecordEntity> =
        messageDao.getRecentEdited(limit)

    suspend fun getLatestMessage(): MessageRecordEntity? = messageDao.getLatestMessage()

    suspend fun getTotalMessageCount(): Int = messageDao.getTotalCount()

    suspend fun updateMessageMedia(messageId: String, path: String?, size: Long, available: Boolean) {
        messageDao.updateMedia(messageId, path, size, available)
    }

    suspend fun clearDeletedMessages() {
        messageDao.clearAll()
        revisionDao.clearAll()
    }

    suspend fun saveViewOnceRecord(record: ViewOnceRecordEntity) {
        viewOnceDao.upsert(record)
    }

    suspend fun getViewOnceById(messageId: String): ViewOnceRecordEntity? = viewOnceDao.getById(messageId)

    suspend fun getLatestViewOnce(): ViewOnceRecordEntity? = viewOnceDao.getLatest()

    suspend fun getAllViewOnce(limit: Int = 20): List<ViewOnceRecordEntity> = viewOnceDao.getAll(limit)

    suspend fun searchViewOnce(query: String, limit: Int = 10): List<ViewOnceRecordEntity> =
        viewOnceDao.searchViewOnce(query, limit)

    suspend fun clearViewOnceRecords() {
        viewOnceDao.clearAll()
    }

    suspend fun recordCommandStat(command: String, category: String, success: Boolean, latencyMs: Long) {
        commandStatDao.recordExecution(command, category, success, latencyMs)
    }

    suspend fun recordJob(job: JobHistoryEntity) {
        jobDao.upsert(job)
    }

    suspend fun clearJobs() {
        jobDao.clearAll()
    }

    suspend fun log(level: String, module: String, rawMessage: String) {
        val sanitized = SecurityUtils.sanitizeLog(rawMessage)
        logDao.insert(
            ActivityLogEntity(
                level = level.uppercase(),
                module = module,
                message = sanitized
            )
        )
    }

    suspend fun clearLogs() {
        logDao.clearAll()
    }

    suspend fun getChatMemory(chatJid: String, limit: Int): List<ChatMemoryEntity> {
        return memoryDao.getRecent(chatJid, limit).reversed()
    }

    suspend fun appendChatMemory(chatJid: String, role: String, content: String) {
        memoryDao.insert(ChatMemoryEntity(chatJid = chatJid, role = role, content = content))
    }

    suspend fun resetChatMemory(chatJid: String) {
        memoryDao.clearChat(chatJid)
    }

    suspend fun clearAllChatMemory() {
        memoryDao.clearAll()
    }

    suspend fun saveGroupRule(rule: GroupRuleEntity) {
        groupDao.upsert(rule.copy(updatedAt = System.currentTimeMillis()))
    }

    suspend fun getGroupRule(groupJid: String): GroupRuleEntity? = groupDao.getByJid(groupJid)

    suspend fun deleteGroupRule(groupJid: String) {
        groupDao.delete(groupJid)
    }

    suspend fun saveAntiDeleteFilter(filter: AntiDeleteFilterEntity) {
        filterDao.upsert(filter)
    }

    suspend fun deleteAntiDeleteFilter(jid: String) {
        filterDao.delete(jid)
    }

    /**
     * Purges expired messages, view-once entries, jobs, and logs per retention settings.
     */
    suspend fun runRetentionCleanup(): Int = withContext(Dispatchers.IO) {
        val s = getSettings()
        val now = System.currentTimeMillis()
        val antiDeleteCutoff = now - s.antiDeleteRetentionDays * 86_400_000L
        val viewOnceCutoff = now - s.viewOnceRetentionDays * 86_400_000L
        val logCutoff = now - 14L * 86_400_000L
        var removed = 0
        removed += messageDao.deleteOlderThan(antiDeleteCutoff)
        removed += revisionDao.deleteOlderThan(antiDeleteCutoff)
        removed += viewOnceDao.purgeExpired(viewOnceCutoff, now)
        removed += jobDao.pruneOlderThan(logCutoff)
        removed += logDao.pruneOlderThan(logCutoff)
        removed
    }

    /**
     * Exports non-secret bot configuration and group rules as a backup JSON file inside filesDir/exports/.
     */
    suspend fun exportConfigBackup(): File = withContext(Dispatchers.IO) {
        val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
        val file = File(exportDir, "nexus_backup_${System.currentTimeMillis()}.json")
        val settingsObj = JSONObject()
        settingsToMap(getSettings()).forEach { (k, v) -> settingsObj.put(k, v) }
        val root = JSONObject().apply {
            put("app", "NEXUS WhatsApp Bot")
            put("schemaVersion", 1)
            put("exportedAt", System.currentTimeMillis())
            put("settings", settingsObj)
            put("sessionPhoneMasked", SecurityUtils.sanitizeLog(getSession().phoneNumber))
            put("note", "API keys and authentication tokens are intentionally excluded for security.")
            put("stats", JSONArray())
        }
        file.writeText(root.toString(2))
        log("INFO", "Backup", "Backup konfigurasi dibuat: ${file.name}")
        file
    }

    private fun mapRowsToSettings(m: Map<String, String>): BotSettings {
        fun b(k: String, d: Boolean) = m[k]?.toBooleanStrictOrNull() ?: d
        fun i(k: String, d: Int) = m[k]?.toIntOrNull() ?: d
        fun s(k: String, d: String) = m[k] ?: d
        return BotSettings(
            botEnabled = b("botEnabled", true),
            backendMode = s("backendMode", "EMBEDDED").let { if (it == "EXTERNAL") "EXTERNAL" else "EMBEDDED" },
            companionProfile = normalizeCompanionProfile(s("companionProfile", "SAFARI_MACOS")),
            allowSelfChatCommands = b("allowSelfChatCommands", true),
            prefix = s("prefix", ".").ifBlank { "." },
            ownerNumber = s("ownerNumber", ""),
            autoReconnect = b("autoReconnect", true),
            commandRateLimitPerMin = i("commandRateLimitPerMin", 20).coerceIn(1, 200),
            stickerEnabled = b("stickerEnabled", true),
            autoSticker = b("autoSticker", false),
            antiDeleteEnabled = b("antiDeleteEnabled", true),
            antiEditEnabled = b("antiEditEnabled", true),
            viewOnceEnabled = b("viewOnceEnabled", true),
            autoPeekViewOnce = b("autoPeekViewOnce", true),
            downloaderEnabled = b("downloaderEnabled", true),
            groupEnabled = b("groupEnabled", true),
            aiEnabled = b("aiEnabled", true),
            stickerPackName = s("stickerPackName", "NEXUS Bot"),
            stickerAuthor = s("stickerAuthor", "NEXUS MD"),
            stickerTargetKb = i("stickerTargetKb", 950).coerceIn(200, 4096),
            stickerMaxKb = i("stickerMaxKb", 1024).coerceIn(300, 5120),
            stickerMaxDurationSec = i("stickerMaxDurationSec", 120).coerceIn(2, 120),
            stickerMaxFps = i("stickerMaxFps", 15).coerceIn(1, 30),
            stickerWebpQuality = i("stickerWebpQuality", 72).coerceIn(20, 100),
            stickerIncludeAudioOpus = b("stickerIncludeAudioOpus", true),
            stickerOutputMode = s("stickerOutputMode", "AUTO"),
            stickerAutoRetry = b("stickerAutoRetry", true),
            antiDeletePrivate = b("antiDeletePrivate", true),
            antiDeleteGroup = b("antiDeleteGroup", true),
            antiDeleteSaveMedia = b("antiDeleteSaveMedia", true),
            antiDeleteTargetJid = s("antiDeleteTargetJid", ""),
            antiEditPrivate = b("antiEditPrivate", true),
            antiEditGroup = b("antiEditGroup", true),
            antiEditNotify = b("antiEditNotify", true),
            antiEditTargetJid = s("antiEditTargetJid", ""),
            antiDeleteRetentionDays = i("antiDeleteRetentionDays", 7).coerceIn(1, 90),
            antiDeleteMaxStorageMb = i("antiDeleteMaxStorageMb", 250).coerceIn(20, 2000),
            viewOnceNotify = b("viewOnceNotify", true),
            viewOnceSaveMedia = b("viewOnceSaveMedia", true),
            viewOnceMaxSizeMb = i("viewOnceMaxSizeMb", 15).coerceIn(1, 100),
            viewOnceRetentionDays = i("viewOnceRetentionDays", 3).coerceIn(1, 30),
            viewOnceTargetJid = s("viewOnceTargetJid", ""),
            downloaderMaxSizeMb = i("downloaderMaxSizeMb", 50).coerceIn(5, 250),
            downloaderTimeoutSec = i("downloaderTimeoutSec", 45).coerceIn(10, 180),
            downloaderEndpointUrl = s("downloaderEndpointUrl", ""),
            dlYoutube = b("dlYoutube", true),
            dlTiktok = b("dlTiktok", true),
            dlInstagram = b("dlInstagram", true),
            dlFacebook = b("dlFacebook", true),
            dlTwitter = b("dlTwitter", true),
            dlReddit = b("dlReddit", true),
            dlPinterest = b("dlPinterest", true),
            dlDirectUrl = b("dlDirectUrl", true),
            aiProvider = s("aiProvider", "FIREBASE_AI"),
            aiModel = s("aiModel", "gemini-4-hydrogen"),
            aiCustomBaseUrl = s("aiCustomBaseUrl", "https://api.openai.com/v1"),
            aiCustomModel = s("aiCustomModel", "gpt-4o-mini"),
            aiFallbackEnabled = b("aiFallbackEnabled", true),
            aiMemoryMessages = i("aiMemoryMessages", 10).coerceIn(0, 40),
            aiRateLimitPerMin = i("aiRateLimitPerMin", 10).coerceIn(1, 60),
            aiTimeoutSec = i("aiTimeoutSec", 60).coerceIn(5, 90),
            commandWorkers = i("commandWorkers", 4).coerceIn(1, 12),
            mediaWorkers = i("mediaWorkers", 2).coerceIn(1, 6),
            queueCapacity = i("queueCapacity", 128).coerceIn(16, 1024),
            maxRetries = i("maxRetries", 1).coerceIn(0, 3),
            logLevel = s("logLevel", "INFO"),
            darkTheme = b("darkTheme", true)
        )
    }

    private fun settingsToMap(st: BotSettings): Map<String, String> = mapOf(
        "botEnabled" to st.botEnabled.toString(),
        "backendMode" to st.backendMode,
        "companionProfile" to st.companionProfile,
        "allowSelfChatCommands" to st.allowSelfChatCommands.toString(),
        "prefix" to st.prefix,
        "ownerNumber" to st.ownerNumber,
        "autoReconnect" to st.autoReconnect.toString(),
        "commandRateLimitPerMin" to st.commandRateLimitPerMin.toString(),
        "stickerEnabled" to st.stickerEnabled.toString(),
        "autoSticker" to st.autoSticker.toString(),
        "antiDeleteEnabled" to st.antiDeleteEnabled.toString(),
        "antiEditEnabled" to st.antiEditEnabled.toString(),
        "viewOnceEnabled" to st.viewOnceEnabled.toString(),
        "autoPeekViewOnce" to st.autoPeekViewOnce.toString(),
        "downloaderEnabled" to st.downloaderEnabled.toString(),
        "groupEnabled" to st.groupEnabled.toString(),
        "aiEnabled" to st.aiEnabled.toString(),
        "stickerPackName" to st.stickerPackName,
        "stickerAuthor" to st.stickerAuthor,
        "stickerTargetKb" to st.stickerTargetKb.toString(),
        "stickerMaxKb" to st.stickerMaxKb.toString(),
        "stickerMaxDurationSec" to st.stickerMaxDurationSec.toString(),
        "stickerMaxFps" to st.stickerMaxFps.toString(),
        "stickerWebpQuality" to st.stickerWebpQuality.toString(),
        "stickerIncludeAudioOpus" to st.stickerIncludeAudioOpus.toString(),
        "stickerOutputMode" to st.stickerOutputMode,
        "stickerAutoRetry" to st.stickerAutoRetry.toString(),
        "antiDeletePrivate" to st.antiDeletePrivate.toString(),
        "antiDeleteGroup" to st.antiDeleteGroup.toString(),
        "antiDeleteSaveMedia" to st.antiDeleteSaveMedia.toString(),
        "antiDeleteTargetJid" to st.antiDeleteTargetJid,
        "antiEditPrivate" to st.antiEditPrivate.toString(),
        "antiEditGroup" to st.antiEditGroup.toString(),
        "antiEditNotify" to st.antiEditNotify.toString(),
        "antiEditTargetJid" to st.antiEditTargetJid,
        "antiDeleteRetentionDays" to st.antiDeleteRetentionDays.toString(),
        "antiDeleteMaxStorageMb" to st.antiDeleteMaxStorageMb.toString(),
        "viewOnceNotify" to st.viewOnceNotify.toString(),
        "viewOnceSaveMedia" to st.viewOnceSaveMedia.toString(),
        "viewOnceMaxSizeMb" to st.viewOnceMaxSizeMb.toString(),
        "viewOnceRetentionDays" to st.viewOnceRetentionDays.toString(),
        "viewOnceTargetJid" to st.viewOnceTargetJid,
        "downloaderMaxSizeMb" to st.downloaderMaxSizeMb.toString(),
        "downloaderTimeoutSec" to st.downloaderTimeoutSec.toString(),
        "downloaderEndpointUrl" to st.downloaderEndpointUrl,
        "dlYoutube" to st.dlYoutube.toString(),
        "dlTiktok" to st.dlTiktok.toString(),
        "dlInstagram" to st.dlInstagram.toString(),
        "dlFacebook" to st.dlFacebook.toString(),
        "dlTwitter" to st.dlTwitter.toString(),
        "dlReddit" to st.dlReddit.toString(),
        "dlPinterest" to st.dlPinterest.toString(),
        "dlDirectUrl" to st.dlDirectUrl.toString(),
        "aiProvider" to st.aiProvider,
        "aiModel" to st.aiModel,
        "aiCustomBaseUrl" to st.aiCustomBaseUrl,
        "aiCustomModel" to st.aiCustomModel,
        "aiFallbackEnabled" to st.aiFallbackEnabled.toString(),
        "aiMemoryMessages" to st.aiMemoryMessages.toString(),
        "aiRateLimitPerMin" to st.aiRateLimitPerMin.toString(),
        "aiTimeoutSec" to st.aiTimeoutSec.toString(),
        "commandWorkers" to st.commandWorkers.toString(),
        "mediaWorkers" to st.mediaWorkers.toString(),
        "queueCapacity" to st.queueCapacity.toString(),
        "maxRetries" to st.maxRetries.toString(),
        "logLevel" to st.logLevel,
        "darkTheme" to st.darkTheme.toString()
    )

    companion object {
        fun makeEditDedupeKey(messageId: String, content: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(content.trim().toByteArray(Charsets.UTF_8))
            val hex = digest.take(8).joinToString("") { "%02x".format(it) }
            return "$messageId:$hex"
        }

        fun normalizeCompanionProfile(raw: String): String = when (raw.trim().uppercase()) {
            "SAFARI_MACOS", "SAFARI", "MACOS" -> "SAFARI_MACOS"
            "CHROME_ANDROID" -> "CHROME_ANDROID"
            "WINDOWS", "WINDOWS_DESKTOP", "DESKTOP" -> "WINDOWS"
            "ANDROID" -> "ANDROID"
            "CHROME", "CHROME_LINUX" -> "CHROME"
            else -> "SAFARI_MACOS"
        }
    }
}
