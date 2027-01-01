package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface SettingsDao {
    @Query("SELECT * FROM bot_settings")
    fun observeAll(): Flow<List<BotSettingEntity>>

    @Query("SELECT * FROM bot_settings")
    suspend fun getAll(): List<BotSettingEntity>

    @Query("SELECT value FROM bot_settings WHERE `key` = :key LIMIT 1")
    suspend fun getValue(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(setting: BotSettingEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(settings: List<BotSettingEntity>)

    @Query("DELETE FROM bot_settings")
    suspend fun clearAll()
}

@Dao
interface SessionDao {
    @Query("SELECT * FROM whatsapp_session WHERE id = 1 LIMIT 1")
    fun observeSession(): Flow<WhatsAppSessionEntity?>

    @Query("SELECT * FROM whatsapp_session WHERE id = 1 LIMIT 1")
    suspend fun getSession(): WhatsAppSessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: WhatsAppSessionEntity)
}

@Dao
interface MessageRecordDao {
    @Query("SELECT * FROM message_records WHERE isDeleted = 1 ORDER BY deletedAt DESC LIMIT :limit")
    fun observeDeleted(limit: Int = 100): Flow<List<MessageRecordEntity>>

    @Query("SELECT * FROM message_records WHERE isEdited = 1 ORDER BY editedAt DESC LIMIT :limit")
    fun observeEdited(limit: Int = 100): Flow<List<MessageRecordEntity>>

    @Query("SELECT COUNT(*) FROM message_records")
    fun observeTotalCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM message_records WHERE isDeleted = 1")
    fun observeDeletedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM message_records WHERE isEdited = 1")
    fun observeEditedCount(): Flow<Int>

    @Query("SELECT * FROM message_records WHERE messageId = :messageId LIMIT 1")
    suspend fun getById(messageId: String): MessageRecordEntity?

    @Query("SELECT * FROM message_records WHERE LOWER(senderName) LIKE '%' || LOWER(:query) || '%' OR LOWER(senderJid) LIKE '%' || LOWER(:query) || '%' ORDER BY timestamp DESC LIMIT :limit")
    suspend fun findBySender(query: String, limit: Int = 10): List<MessageRecordEntity>

    @Query("SELECT * FROM message_records WHERE chatJid = :chatJid ORDER BY timestamp DESC LIMIT :limit")
    suspend fun findByChat(chatJid: String, limit: Int = 10): List<MessageRecordEntity>

    @Query("SELECT * FROM message_records WHERE LOWER(textContent) LIKE '%' || LOWER(:query) || '%' OR LOWER(caption) LIKE '%' || LOWER(:query) || '%' OR LOWER(originalText) LIKE '%' || LOWER(:query) || '%' OR LOWER(fileName) LIKE '%' || LOWER(:query) || '%' ORDER BY timestamp DESC LIMIT :limit")
    suspend fun searchMessages(query: String, limit: Int = 10): List<MessageRecordEntity>

    @Query("SELECT * FROM message_records WHERE isDeleted = 1 ORDER BY deletedAt DESC LIMIT :limit")
    suspend fun getRecentDeleted(limit: Int = 10): List<MessageRecordEntity>

    @Query("SELECT * FROM message_records WHERE isEdited = 1 ORDER BY editedAt DESC LIMIT :limit")
    suspend fun getRecentEdited(limit: Int = 10): List<MessageRecordEntity>

    @Query("SELECT * FROM message_records ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestMessage(): MessageRecordEntity?

    @Query("SELECT COUNT(*) FROM message_records")
    suspend fun getTotalCount(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: MessageRecordEntity)

    @Query("UPDATE message_records SET isDeleted = 1, deletedAt = :deletedAt WHERE messageId = :messageId")
    suspend fun markDeleted(messageId: String, deletedAt: Long): Int

    @Query("UPDATE message_records SET isEdited = 1, editedText = :editedText, editedAt = :editedAt WHERE messageId = :messageId")
    suspend fun markEdited(messageId: String, editedText: String, editedAt: Long): Int

    @Query("UPDATE message_records SET isEdited = 1, originalText = :originalText, previousText = :previousText, editedText = :editedText, editedAt = :editedAt, revisionCount = :revisionCount WHERE messageId = :messageId")
    suspend fun markEditedWithRevision(
        messageId: String,
        originalText: String,
        previousText: String,
        editedText: String,
        editedAt: Long,
        revisionCount: Int
    ): Int

    @Query("UPDATE message_records SET mediaPath = :path, mediaSizeBytes = :size, mediaAvailable = :available WHERE messageId = :messageId")
    suspend fun updateMedia(messageId: String, path: String?, size: Long, available: Boolean)

    @Query("DELETE FROM message_records WHERE timestamp < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM message_records")
    suspend fun clearAll()
}

@Dao
interface MessageRevisionDao {
    @Query("SELECT * FROM message_revisions WHERE messageId = :messageId ORDER BY revisionNumber ASC")
    suspend fun getByMessageId(messageId: String): List<MessageRevisionEntity>

    @Query("SELECT * FROM message_revisions WHERE messageId = :messageId ORDER BY revisionNumber DESC LIMIT 1")
    suspend fun getLatestForMessage(messageId: String): MessageRevisionEntity?

    @Query("SELECT * FROM message_revisions WHERE dedupeKey = :dedupeKey LIMIT 1")
    suspend fun getByDedupeKey(dedupeKey: String): MessageRevisionEntity?

    @Query("SELECT * FROM message_revisions ORDER BY editTimestamp DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<MessageRevisionEntity>>

    @Query("SELECT COUNT(*) FROM message_revisions")
    fun observeCount(): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(revision: MessageRevisionEntity): Long

    @Query("DELETE FROM message_revisions WHERE editTimestamp < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM message_revisions")
    suspend fun clearAll()
}

@Dao
interface ViewOnceDao {
    @Query("SELECT * FROM viewonce_records ORDER BY timestamp DESC LIMIT :limit")
    fun observeAll(limit: Int = 100): Flow<List<ViewOnceRecordEntity>>

    @Query("SELECT * FROM viewonce_records ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getAll(limit: Int = 20): List<ViewOnceRecordEntity>

    @Query("SELECT * FROM viewonce_records WHERE messageId = :messageId LIMIT 1")
    suspend fun getById(messageId: String): ViewOnceRecordEntity?

    @Query("SELECT * FROM viewonce_records ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatest(): ViewOnceRecordEntity?

    @Query("SELECT * FROM viewonce_records WHERE LOWER(senderName) LIKE '%' || LOWER(:query) || '%' OR LOWER(caption) LIKE '%' || LOWER(:query) || '%' OR LOWER(note) LIKE '%' || LOWER(:query) || '%' ORDER BY timestamp DESC LIMIT :limit")
    suspend fun searchViewOnce(query: String, limit: Int = 10): List<ViewOnceRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: ViewOnceRecordEntity)

    @Query("DELETE FROM viewonce_records WHERE timestamp < :cutoffMs OR (expiresAt > 0 AND expiresAt < :nowMs)")
    suspend fun purgeExpired(cutoffMs: Long, nowMs: Long): Int

    @Query("DELETE FROM viewonce_records")
    suspend fun clearAll()
}

@Dao
interface CommandStatDao {
    @Query("SELECT * FROM command_stats ORDER BY totalCount DESC, command ASC")
    fun observeAll(): Flow<List<CommandStatEntity>>

    @Query("SELECT * FROM command_stats WHERE command = :command LIMIT 1")
    suspend fun get(command: String): CommandStatEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(stat: CommandStatEntity)

    @Transaction
    suspend fun recordExecution(command: String, category: String, success: Boolean, latencyMs: Long) {
        val current = get(command)
        val total = (current?.totalCount ?: 0L) + 1L
        val ok = (current?.successCount ?: 0L) + if (success) 1L else 0L
        val err = (current?.errorCount ?: 0L) + if (success) 0L else 1L
        val prevAvg = current?.avgLatencyMs ?: latencyMs
        val nextAvg = ((prevAvg * (total - 1L)) + latencyMs) / total
        upsert(
            CommandStatEntity(
                command = command,
                category = category,
                totalCount = total,
                successCount = ok,
                errorCount = err,
                avgLatencyMs = nextAvg,
                lastUsedAt = System.currentTimeMillis()
            )
        )
    }

    @Query("SELECT COALESCE(SUM(successCount), 0) FROM command_stats")
    fun observeTotalSuccess(): Flow<Long>

    @Query("SELECT COALESCE(SUM(errorCount), 0) FROM command_stats")
    fun observeTotalErrors(): Flow<Long>
}

@Dao
interface JobHistoryDao {
    @Query("SELECT * FROM job_history ORDER BY createdAt DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<JobHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(job: JobHistoryEntity)

    @Query("DELETE FROM job_history WHERE createdAt < :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM job_history")
    suspend fun clearAll()
}

@Dao
interface ActivityLogDao {
    @Query("SELECT * FROM activity_logs ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecent(limit: Int = 250): Flow<List<ActivityLogEntity>>

    @Query("SELECT * FROM activity_logs WHERE level = :level ORDER BY timestamp DESC LIMIT :limit")
    fun observeByLevel(level: String, limit: Int = 250): Flow<List<ActivityLogEntity>>

    @Insert
    suspend fun insert(log: ActivityLogEntity)

    @Query("DELETE FROM activity_logs WHERE timestamp < :cutoffMs")
    suspend fun pruneOlderThan(cutoffMs: Long): Int

    @Query("DELETE FROM activity_logs")
    suspend fun clearAll()
}

@Dao
interface ChatMemoryDao {
    @Query("SELECT * FROM chat_memory WHERE chatJid = :chatJid ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(chatJid: String, limit: Int = 12): List<ChatMemoryEntity>

    @Insert
    suspend fun insert(entry: ChatMemoryEntity)

    @Query("DELETE FROM chat_memory WHERE chatJid = :chatJid")
    suspend fun clearChat(chatJid: String)

    @Query("DELETE FROM chat_memory")
    suspend fun clearAll()
}

@Dao
interface GroupRuleDao {
    @Query("SELECT * FROM group_rules ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<GroupRuleEntity>>

    @Query("SELECT * FROM group_rules WHERE groupJid = :groupJid LIMIT 1")
    suspend fun getByJid(groupJid: String): GroupRuleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(rule: GroupRuleEntity)

    @Query("DELETE FROM group_rules WHERE groupJid = :groupJid")
    suspend fun delete(groupJid: String)
}

@Dao
interface AntiDeleteFilterDao {
    @Query("SELECT * FROM antidelete_filters ORDER BY displayName ASC")
    fun observeAll(): Flow<List<AntiDeleteFilterEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(filter: AntiDeleteFilterEntity)

    @Query("DELETE FROM antidelete_filters WHERE jid = :jid")
    suspend fun delete(jid: String)
}
