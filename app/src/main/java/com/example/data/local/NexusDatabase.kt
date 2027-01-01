package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        BotSettingEntity::class,
        WhatsAppSessionEntity::class,
        MessageRecordEntity::class,
        MessageRevisionEntity::class,
        ViewOnceRecordEntity::class,
        CommandStatEntity::class,
        JobHistoryEntity::class,
        ActivityLogEntity::class,
        ChatMemoryEntity::class,
        GroupRuleEntity::class,
        AntiDeleteFilterEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class NexusDatabase : RoomDatabase() {
    abstract fun settingsDao(): SettingsDao
    abstract fun sessionDao(): SessionDao
    abstract fun messageRecordDao(): MessageRecordDao
    abstract fun messageRevisionDao(): MessageRevisionDao
    abstract fun viewOnceDao(): ViewOnceDao
    abstract fun commandStatDao(): CommandStatDao
    abstract fun jobHistoryDao(): JobHistoryDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun chatMemoryDao(): ChatMemoryDao
    abstract fun groupRuleDao(): GroupRuleDao
    abstract fun antiDeleteFilterDao(): AntiDeleteFilterDao

    companion object {
        private const val DB_NAME = "nexus_whatsapp_bot.db"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE message_records ADD COLUMN sourceLabel TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN isEdited INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE message_records ADD COLUMN editedText TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN editedAt INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_records_isEdited` ON `message_records` (`isEdited`)")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN mediaId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN mimeType TEXT NOT NULL DEFAULT ''")
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE message_records ADD COLUMN originalText TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN previousText TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN quotedMessageId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN mediaId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN mimeType TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN fileName TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN mediaStatus TEXT NOT NULL DEFAULT 'METADATA_ONLY'")
                db.execSQL("ALTER TABLE message_records ADD COLUMN failureReason TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN revisionCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE message_records ADD COLUMN receivedAt INTEGER NOT NULL DEFAULT 0")

                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN caption TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN failureReason TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN isProcessed INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN receivedAt INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `message_revisions` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `messageId` TEXT NOT NULL,
                        `chatJid` TEXT NOT NULL,
                        `senderJid` TEXT NOT NULL,
                        `senderName` TEXT NOT NULL,
                        `sourceLabel` TEXT NOT NULL,
                        `messageType` TEXT NOT NULL,
                        `revisionNumber` INTEGER NOT NULL,
                        `originalText` TEXT NOT NULL,
                        `previousText` TEXT NOT NULL,
                        `currentText` TEXT NOT NULL,
                        `editTimestamp` INTEGER NOT NULL,
                        `processingStatus` TEXT NOT NULL,
                        `dedupeKey` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_message_revisions_dedupeKey` ON `message_revisions` (`dedupeKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_revisions_messageId_revisionNumber` ON `message_revisions` (`messageId`, `revisionNumber`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_revisions_editTimestamp` ON `message_revisions` (`editTimestamp`)")
            }
        }

        @Volatile
        private var INSTANCE: NexusDatabase? = null

        fun getInstance(context: Context): NexusDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    NexusDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
