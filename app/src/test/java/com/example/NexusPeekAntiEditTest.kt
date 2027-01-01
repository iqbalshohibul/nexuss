package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.MessageRecordEntity
import com.example.data.local.NexusDatabase
import com.example.data.repository.NexusRepository
import com.example.engine.core.CommandRouter
import com.example.engine.core.EventDispatcher
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient
import com.example.engine.features.AiEngine
import com.example.engine.features.AntiDeleteEngine
import com.example.engine.features.DownloaderEngine
import com.example.engine.features.GroupManagementEngine
import com.example.engine.features.ViewOnceEngine
import com.example.engine.media.MediaProcessingEngine
import com.example.engine.media.StickerEngine
import com.example.security.SecureKeyStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NexusPeekAntiEditTest {

    private lateinit var context: Context
    private lateinit var db: NexusDatabase
    private lateinit var repo: NexusRepository
    private lateinit var backend: WhatsAppBackendClient
    private lateinit var dispatcher: EventDispatcher
    private lateinit var antiDelete: AntiDeleteEngine
    private lateinit var viewOnce: ViewOnceEngine
    private lateinit var router: CommandRouter

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, NexusDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NexusRepository(context, db, SecureKeyStore(context))
        val media = MediaProcessingEngine(context)
        val sticker = StickerEngine(media, repo)
        backend = WhatsAppBackendClient(repo)
        dispatcher = EventDispatcher(repo) { 0L }
        dispatcher.start(commandWorkers = 2, mediaWorkers = 1, queueCapacity = 128)
        antiDelete = AntiDeleteEngine(repo, backend)
        viewOnce = ViewOnceEngine(context, repo, backend)
        router = CommandRouter(
            repo = repo,
            dispatcher = dispatcher,
            backend = backend,
            antiDelete = antiDelete,
            viewOnce = viewOnce,
            stickerEngine = sticker,
            mediaEngine = media,
            downloader = DownloaderEngine(repo, media, backend),
            groupEngine = GroupManagementEngine(repo, backend),
            aiEngine = AiEngine(repo)
        )
    }

    @After
    fun tearDown() = runTest {
        dispatcher.shutdown()
        backend.shutdown()
        db.close()
    }

    @Test
    fun antiEdit_worksIndependentlyWhenAntiDeleteDisabled() = runTest {
        repo.updateSetting("antiDeleteEnabled", "false")
        repo.updateSetting("antiDeleteGroup", "false")
        repo.updateSetting("antiDeletePrivate", "false")
        repo.updateSetting("antiEditEnabled", "true")
        repo.updateSetting("antiEditPrivate", "true")
        repo.updateSetting("antiEditGroup", "true")
        repo.updateSetting("antiEditNotify", "false")

        val msg = IncomingWaEvent(
            type = "message",
            messageId = "IND_1",
            chatJid = "628111@s.whatsapp.net",
            senderJid = "628222@s.whatsapp.net",
            senderName = "Rina",
            messageType = "TEXT",
            text = "teks awal"
        )
        assertTrue(antiDelete.captureMessageMetadata(msg))

        val reply = antiDelete.handleEditEvent(
            IncomingWaEvent(
                type = "edit",
                messageId = "IND_1",
                chatJid = "628111@s.whatsapp.net",
                senderJid = "628222@s.whatsapp.net",
                senderName = "Rina",
                newText = "teks revisi"
            )
        )
        assertTrue(reply.contains("ANTI EDIT DETECTED"))
        assertTrue(reply.contains("Pesan sebelumnya: teks awal"))
        assertTrue(reply.contains("Pesan terbaru: teks revisi"))
        assertTrue(reply.contains("Revisi: 1"))

        val cmd = router.routeCommand(
            IncomingWaEvent(type = "message", chatJid = "local_console", senderJid = "owner"),
            ".antiedit"
        )
        assertTrue(cmd.success)
        assertTrue(cmd.replyText.contains("teks revisi"))
    }

    @Test
    fun antiEdit_honorsIndependentGroupAndPrivateToggles() = runTest {
        repo.updateSetting("antiDeleteEnabled", "false")
        repo.updateSetting("antiEditEnabled", "true")
        repo.updateSetting("antiEditPrivate", "false")
        repo.updateSetting("antiEditGroup", "true")
        repo.updateSetting("antiEditNotify", "false")

        val privateBlocked = antiDelete.handleEditEvent(
            IncomingWaEvent(
                type = "edit",
                messageId = "PRIV_1",
                chatJid = "628111@s.whatsapp.net",
                isGroup = false,
                newText = "should ignore"
            )
        )
        assertTrue(privateBlocked.contains("nonaktif", ignoreCase = true))

        val groupAllowed = antiDelete.handleEditEvent(
            IncomingWaEvent(
                type = "edit",
                messageId = "GRP_1",
                chatJid = "1203630001@g.us",
                senderName = "Dina",
                isGroup = true,
                newText = "edit grup tercatat"
            )
        )
        assertTrue(groupAllowed.contains("ANTI EDIT DETECTED"))
        assertTrue(groupAllowed.contains("edit grup tercatat"))
    }

    @Test
    fun antiEdit_tracksMultipleRevisionsAndDeduplicates() = runTest {
        repo.updateSetting("antiEditNotify", "false")
        val orig = IncomingWaEvent(
            type = "message",
            messageId = "MULTI_1",
            chatJid = "628111@s.whatsapp.net",
            senderJid = "628222@s.whatsapp.net",
            senderName = "Budi",
            messageType = "TEXT",
            text = "original"
        )
        assertTrue(antiDelete.captureMessageMetadata(orig))

        // Identical to original must be ignored
        val noop = antiDelete.handleEditEvent(
            IncomingWaEvent(type = "edit", messageId = "MULTI_1", chatJid = "628111@s.whatsapp.net", newText = "original")
        )
        assertTrue(noop.contains("duplikat", ignoreCase = true))

        // Rev 1 -> 2 -> 3
        val r1 = antiDelete.handleEditEvent(
            IncomingWaEvent(type = "edit", messageId = "MULTI_1", chatJid = "628111@s.whatsapp.net", newText = "rev one")
        )
        assertTrue(r1.contains("Revisi: 1"))

        // Duplicate rev 1
        val dup = antiDelete.handleEditEvent(
            IncomingWaEvent(type = "edit", messageId = "MULTI_1", chatJid = "628111@s.whatsapp.net", newText = "rev one")
        )
        assertTrue(dup.contains("duplikat", ignoreCase = true))

        val r2 = antiDelete.handleEditEvent(
            IncomingWaEvent(type = "edit", messageId = "MULTI_1", chatJid = "628111@s.whatsapp.net", newText = "rev two")
        )
        assertTrue(r2.contains("Pesan sebelumnya: rev one"))
        assertTrue(r2.contains("Pesan terbaru: rev two"))
        assertTrue(r2.contains("Revisi: 2"))

        val r3 = antiDelete.handleEditEvent(
            IncomingWaEvent(type = "edit", messageId = "MULTI_1", chatJid = "628111@s.whatsapp.net", newText = "rev three")
        )
        assertTrue(r3.contains("Pesan sebelumnya: rev two"))
        assertTrue(r3.contains("Pesan terbaru: rev three"))
        assertTrue(r3.contains("Revisi: 3"))

        val revs = repo.getRevisionsForMessage("MULTI_1")
        assertEquals(3, revs.size)
        assertEquals("original", revs[0].originalText)
        assertEquals("original", revs[1].originalText)
        assertEquals("original", revs[2].originalText)
        assertEquals("rev one", revs[1].previousText)
        assertEquals("rev two", revs[2].previousText)
    }

    @Test
    fun antiEdit_handlesCaptionEditAndMissingOriginal() = runTest {
        repo.updateSetting("antiEditNotify", "false")
        antiDelete.captureMessageMetadata(
            IncomingWaEvent(
                type = "message",
                messageId = "CAP_1",
                chatJid = "628333@s.whatsapp.net",
                senderName = "Siti",
                messageType = "IMAGE",
                caption = "caption lama"
            )
        )
        val capEdit = antiDelete.handleEditEvent(
            IncomingWaEvent(
                type = "edit",
                messageId = "CAP_1",
                chatJid = "628333@s.whatsapp.net",
                newText = "caption baru"
            )
        )
        assertTrue(capEdit.contains("Pesan sebelumnya: caption lama"))
        assertTrue(capEdit.contains("Pesan terbaru: caption baru"))

        val missing = antiDelete.handleEditEvent(
            IncomingWaEvent(
                type = "edit",
                messageId = "NO_ORIG_1",
                chatJid = "628444@s.whatsapp.net",
                senderName = "Andi",
                newText = "teks tanpa asli"
            )
        )
        assertTrue(missing.contains("ANTI EDIT DETECTED"))
        val revs = repo.getRevisionsForMessage("NO_ORIG_1")
        assertEquals(1, revs.size)
        assertEquals("ORIGINAL_UNAVAILABLE", revs.first().processingStatus)

        val encFail = antiDelete.handleEditEvent(
            IncomingWaEvent(
                type = "edit",
                messageId = "ENC_FAIL_1",
                chatJid = "628444@s.whatsapp.net",
                senderName = "Andi",
                newText = "(konten edit terenkripsi)",
                processingStatus = "ENCRYPTED_UNAVAILABLE",
                failureReason = "missing message secret"
            )
        )
        assertTrue(encFail.contains("missing message secret"))
        assertTrue(repo.getRevisionsForMessage("ENC_FAIL_1").isEmpty())
    }

    @Test
    fun peekCommands_coverHelpStatusSearchIdFromChatDeletedViewOnceLastAndAuto() = runTest {
        val consoleEvent = IncomingWaEvent(type = "message", chatJid = "local_console", senderJid = "owner")

        // Empty cache check
        val emptyLast = router.routeCommand(consoleEvent, ".peek last")
        assertFalse(emptyLast.success)
        assertTrue(emptyLast.replyText.contains("kosong", ignoreCase = true))

        // Help & status
        val help = router.routeCommand(consoleEvent, ".peek help")
        assertTrue(help.success)
        listOf("status", "id", "from", "search", "chat", "deleted", "viewonce", "last", "auto on|off").forEach {
            assertTrue("help missing $it", help.replyText.contains(it))
        }

        // Seed message, deleted message, quoted message, and unavailable viewonce
        repo.saveMessageRecord(
            MessageRecordEntity(
                messageId = "PK_1",
                chatJid = "120363999@g.us",
                senderJid = "628777@s.whatsapp.net",
                senderName = "Tono",
                sourceLabel = "Grup Test",
                messageType = "TEXT",
                textContent = "dokumen rahasia project",
                quotedMessageId = "Q_99",
                quotedText = "pesan yang dikutip",
                isGroup = true,
                isDeleted = true,
                deletedAt = System.currentTimeMillis()
            )
        )
        viewOnce.handleViewOnceEvent(
            IncomingWaEvent(
                type = "view_once",
                messageId = "VO_UNAVAIL_1",
                chatJid = "628777@s.whatsapp.net",
                senderName = "Tono",
                messageType = "VIEW_ONCE_LOCKED",
                isViewOnce = true,
                mediaAvailable = false,
                reason = "payload unavailable"
            )
        )
        // Duplicate ViewOnce event should remain 1 row
        viewOnce.handleViewOnceEvent(
            IncomingWaEvent(
                type = "view_once",
                messageId = "VO_UNAVAIL_1",
                chatJid = "628777@s.whatsapp.net",
                senderName = "Tono",
                messageType = "VIEW_ONCE_LOCKED",
                isViewOnce = true,
                mediaAvailable = false,
                reason = "payload unavailable"
            )
        )
        val voRecord = repo.getViewOnceById("VO_UNAVAIL_1")
        assertNotNull(voRecord)
        assertEquals("UNAVAILABLE", voRecord!!.status)
        assertEquals("payload unavailable", voRecord.failureReason)
        assertEquals(1, repo.getAllViewOnce().size)

        // Subcommands
        assertTrue(router.routeCommand(consoleEvent, ".peek status").success)
        assertTrue(router.routeCommand(consoleEvent, ".peek id PK_1").replyText.contains("dokumen rahasia"))
        assertFalse(router.routeCommand(consoleEvent, ".peek id MISSING_999").success)
        assertTrue(router.routeCommand(consoleEvent, ".peek from Tono").replyText.contains("PK_1"))
        assertTrue(router.routeCommand(consoleEvent, ".peek search rahasia").replyText.contains("PK_1"))
        assertTrue(router.routeCommand(consoleEvent, ".peek chat 120363999@g.us").replyText.contains("Tono"))
        assertTrue(router.routeCommand(consoleEvent, ".peek deleted").replyText.contains("dokumen rahasia"))
        assertTrue(router.routeCommand(consoleEvent, ".peek viewonce").replyText.contains("VO_UNAVAIL_1"))
        assertTrue(router.routeCommand(consoleEvent, ".peek last").replyText.contains("UNAVAILABLE"))

        // Auto-Peek ON/OFF persists and works even if viewOnceEnabled is false
        repo.updateSetting("viewOnceEnabled", "false")
        val autoOff = router.routeCommand(consoleEvent, ".peek auto off")
        assertTrue(autoOff.success)
        assertFalse(repo.getSettings().autoPeekViewOnce)
        val autoOn = router.routeCommand(consoleEvent, ".peek auto on")
        assertTrue(autoOn.success)
        assertTrue(repo.getSettings().autoPeekViewOnce)

        // .antiedit on|off works even if antiEditEnabled is false
        repo.updateSetting("antiEditEnabled", "false")
        val aeOn = router.routeCommand(consoleEvent, ".antiedit on")
        assertTrue(aeOn.success)
        assertTrue(repo.getSettings().antiEditEnabled)
    }

    @Test
    fun databaseMigration3To4_preservesExistingDataAndCreatesRevisionsTable() {
        val dbName = "test_mig_3_4_${System.currentTimeMillis()}.db"
        val factory = FrameworkSQLiteOpenHelperFactory()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(3) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `message_records` (
                            `messageId` TEXT NOT NULL PRIMARY KEY,
                            `chatJid` TEXT NOT NULL,
                            `senderJid` TEXT NOT NULL,
                            `senderName` TEXT NOT NULL,
                            `sourceLabel` TEXT NOT NULL,
                            `messageType` TEXT NOT NULL,
                            `textContent` TEXT NOT NULL,
                            `caption` TEXT NOT NULL,
                            `quotedText` TEXT NOT NULL,
                            `isGroup` INTEGER NOT NULL,
                            `isViewOnce` INTEGER NOT NULL,
                            `mediaPath` TEXT,
                            `mediaSizeBytes` INTEGER NOT NULL,
                            `mediaAvailable` INTEGER NOT NULL,
                            `isDeleted` INTEGER NOT NULL,
                            `deletedAt` INTEGER,
                            `isEdited` INTEGER NOT NULL,
                            `editedText` TEXT NOT NULL,
                            `editedAt` INTEGER,
                            `timestamp` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        """
                        CREATE TABLE IF NOT EXISTS `viewonce_records` (
                            `messageId` TEXT NOT NULL PRIMARY KEY,
                            `chatJid` TEXT NOT NULL,
                            `senderName` TEXT NOT NULL,
                            `mediaType` TEXT NOT NULL,
                            `status` TEXT NOT NULL,
                            `sizeBytes` INTEGER NOT NULL,
                            `localPath` TEXT,
                            `mediaId` TEXT NOT NULL,
                            `mimeType` TEXT NOT NULL,
                            `note` TEXT NOT NULL,
                            `timestamp` INTEGER NOT NULL,
                            `expiresAt` INTEGER NOT NULL
                        )
                        """.trimIndent()
                    )
                    db.execSQL(
                        "INSERT INTO `message_records` VALUES ('OLD_1','c','s','Budi','Chat','TEXT','halo','','',0,0,NULL,0,0,0,NULL,0,'',NULL,1000)"
                    )
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val helper = factory.create(config)
        val sqlite = helper.writableDatabase
        NexusDatabase.MIGRATION_3_4.migrate(sqlite)

        sqlite.query("SELECT messageId, textContent, revisionCount, mediaStatus FROM message_records WHERE messageId = 'OLD_1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("OLD_1", c.getString(0))
            assertEquals("halo", c.getString(1))
            assertEquals(0, c.getInt(2))
            assertEquals("METADATA_ONLY", c.getString(3))
        }
        sqlite.query("SELECT name FROM sqlite_master WHERE type='table' AND name='message_revisions'").use { c ->
            assertTrue(c.moveToFirst())
        }
        helper.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun aljinParityCommands_coverDestBothAliasesGhostEditLoggingAndQuickReplies() = runTest {
        val consoleEvent = IncomingWaEvent(type = "message", chatJid = "local_console", senderJid = "owner")

        // .peek dest both / same / owner
        val destBoth = router.routeCommand(consoleEvent, ".peek dest both")
        assertTrue(destBoth.success)
        assertEquals("both", repo.getSettings().viewOnceTargetJid)
        val destSame = router.routeCommand(consoleEvent, ".peek dest same")
        assertTrue(destSame.success)
        assertEquals("chat", repo.getSettings().viewOnceTargetJid)
        val destOwner = router.routeCommand(consoleEvent, ".peek dest owner")
        assertTrue(destOwner.success)
        assertEquals("", repo.getSettings().viewOnceTargetJid)

        // .vv & .viewonce aliases route to peek
        val vvStatus = router.routeCommand(consoleEvent, ".vv status")
        assertTrue(vvStatus.success)
        assertTrue(vvStatus.replyText.contains("[PEEK]"))
        val voHelp = router.routeCommand(consoleEvent, ".viewonce help")
        assertTrue(voHelp.success)
        assertTrue(voHelp.replyText.contains("dest owner|same|both"))

        // .ghost on|off & .ghost edit on|off
        val ghostOff = router.routeCommand(consoleEvent, ".ghost off")
        assertTrue(ghostOff.success)
        assertFalse(repo.getSettings().antiDeleteEnabled)
        val ghostEditOff = router.routeCommand(consoleEvent, ".ghost edit off")
        assertTrue(ghostEditOff.success)
        assertFalse(repo.getSettings().antiEditEnabled)
        val ghostEditOn = router.routeCommand(consoleEvent, ".ghost edit on")
        assertTrue(ghostEditOn.success)
        assertTrue(repo.getSettings().antiEditEnabled)
        val ghostOn = router.routeCommand(consoleEvent, ".ghost on")
        assertTrue(ghostOn.success)
        assertTrue(repo.getSettings().antiDeleteEnabled)

        // .logging on|off|only|ignore|clear
        val logOnly = router.routeCommand(consoleEvent, ".logging only 120363001@g.us")
        assertTrue(logOnly.success)
        assertTrue(repo.antiDeleteFiltersFlow.first().any { it.jid == "120363001@g.us" && it.filterMode == "ALLOW" })
        val logIgnore = router.routeCommand(consoleEvent, ".logging ignore 120363002@g.us")
        assertTrue(logIgnore.success)
        assertTrue(repo.antiDeleteFiltersFlow.first().any { it.jid == "120363002@g.us" && it.filterMode == "IGNORE" })
        val logStatus = router.routeCommand(consoleEvent, ".logging")
        assertTrue(logStatus.success)
        assertTrue(logStatus.replyText.contains("ONLY"))
        val logClear = router.routeCommand(consoleEvent, ".logging clear")
        assertTrue(logClear.success)
        assertTrue(repo.antiDeleteFiltersFlow.first().isEmpty())
        val logOff = router.routeCommand(consoleEvent, ".logging off")
        assertTrue(logOff.success)
        assertFalse(repo.getSettings().antiDeleteEnabled)
        val logOn = router.routeCommand(consoleEvent, ".logging on")
        assertTrue(logOn.success)
        assertTrue(repo.getSettings().antiDeleteEnabled)

        // Contextual quick-reply shortcuts
        val ghostReply = router.handleIncomingEvent(
            IncomingWaEvent(
                type = "message",
                messageId = "QR_1",
                chatJid = "628111@s.whatsapp.net",
                senderJid = "owner",
                text = "edit off",
                quotedText = "Ghost Status: Anti-Delete ON | Anti-Edit ON"
            )
        )
        assertNotNull(ghostReply)
        assertTrue(ghostReply!!.success)
        assertFalse(repo.getSettings().antiEditEnabled)

        val peekReply = router.handleIncomingEvent(
            IncomingWaEvent(
                type = "message",
                messageId = "QR_2",
                chatJid = "628111@s.whatsapp.net",
                senderJid = "owner",
                text = "dest both",
                quotedText = "*PEEK / VIEWONCE STATUS*\nAuto-Peek: ON"
            )
        )
        assertNotNull(peekReply)
        assertTrue(peekReply!!.success)
        assertEquals("both", repo.getSettings().viewOnceTargetJid)
    }
}
