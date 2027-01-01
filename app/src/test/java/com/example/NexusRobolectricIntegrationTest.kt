package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.NexusDatabase
import com.example.data.repository.NexusRepository
import com.example.engine.core.*
import com.example.engine.features.*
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
class NexusRobolectricIntegrationTest {

    private lateinit var context: Context
    private lateinit var db: NexusDatabase
    private lateinit var repo: NexusRepository
    private lateinit var backend: WhatsAppBackendClient
    private lateinit var dispatcher: EventDispatcher
    private lateinit var antiDelete: AntiDeleteEngine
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
        router = CommandRouter(
            repo = repo,
            dispatcher = dispatcher,
            backend = backend,
            antiDelete = antiDelete,
            viewOnce = ViewOnceEngine(context, repo, backend),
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
    fun appName_isNexusBot() {
        assertEquals("NEXUS Bot", context.getString(R.string.app_name))
    }

    @Test
    fun antiDelete_capturesMetadataAndMatchesImmediateRevoke() = runTest {
        val msg = IncomingWaEvent(
            type = "message",
            messageId = "MSG_001",
            chatJid = "628111@s.whatsapp.net",
            senderJid = "628222@s.whatsapp.net",
            senderName = "Budi",
            messageType = "TEXT",
            text = "Pesan rahasia sebelum dihapus"
        )
        assertTrue(antiDelete.captureMessageMetadata(msg))
        val summary = antiDelete.handleRevokeEvent(
            IncomingWaEvent(type = "revoke", messageId = "MSG_001", chatJid = "628111@s.whatsapp.net")
        )
        assertTrue(summary.contains("Pesan rahasia sebelum dihapus"))
        val deleted = repo.deletedMessagesFlow.first()
        assertEquals(1, deleted.size)
        assertEquals("MSG_001", deleted.first().messageId)
        assertTrue(deleted.first().isDeleted)
    }

    @Test
    fun commandRouter_handles100SequentialMessagesAnd20Commands() = runTest {
        repo.updateSetting("commandRateLimitPerMin", "100")
        for (i in 1..100) {
            router.handleIncomingEvent(
                IncomingWaEvent(
                    type = "message",
                    messageId = "TXT_$i",
                    chatJid = "local_console",
                    senderJid = "sender_$i",
                    text = "Halo ke-$i"
                )
            )
        }
        var okCommands = 0
        for (i in 1..20) {
            val res = router.handleIncomingEvent(
                IncomingWaEvent(
                    type = "message",
                    messageId = "CMD_$i",
                    chatJid = "local_console",
                    senderJid = "owner_tester",
                    text = if (i % 2 == 0) ".ping" else ".status"
                )
            )
            if (res?.success == true) okCommands++
        }
        assertEquals(20, okCommands)
        assertEquals(20L, repo.totalCommandSuccessFlow.first())
    }

    @Test
    fun aiCommand_validatesEmptyPrompt() = runTest {
        val res = router.routeCommand(
            IncomingWaEvent(type = "message", chatJid = "local_console", senderJid = "u1"),
            ".ai"
        )
        assertFalse(res.success)
        assertTrue(res.replyText.contains("pertanyaan", ignoreCase = true))
    }

    @Test
    fun commandRouter_honorsAllowSelfChatCommandsToggle() = runTest {
        val selfMsg = IncomingWaEvent(
            type = "message",
            messageId = "SELF_1",
            chatJid = "local_console",
            senderJid = "owner_self",
            text = ".ping",
            isFromMe = true
        )
        repo.updateSetting("allowSelfChatCommands", "true")
        val allowed = router.handleIncomingEvent(selfMsg)
        assertNotNull(allowed)
        assertTrue(allowed!!.success)

        repo.updateSetting("allowSelfChatCommands", "false")
        val blocked = router.handleIncomingEvent(selfMsg.copy(messageId = "SELF_2"))
        assertNull(blocked)
    }

    @Test
    fun viewOnceEngine_honorsAutoPeekToggle() = runTest {
        val engine = ViewOnceEngine(context, repo, backend)
        val voEvent = IncomingWaEvent(
            type = "view_once",
            messageId = "VO_1",
            chatJid = "628111@s.whatsapp.net",
            senderName = "Siti",
            messageType = "IMAGE",
            isViewOnce = true,
            mediaAvailable = true,
            mediaSizeBytes = 128_000L
        )
        repo.updateSetting("viewOnceEnabled", "true")
        repo.updateSetting("autoPeekViewOnce", "false")
        val metaOnly = engine.handleViewOnceEvent(voEvent)
        assertTrue(metaOnly.contains("Auto-Peek nonaktif", ignoreCase = true))

        repo.updateSetting("autoPeekViewOnce", "true")
        val activeNote = engine.handleViewOnceEvent(voEvent.copy(messageId = "VO_2"))
        assertTrue(activeNote.contains("Auto-Peek aktif", ignoreCase = true))
    }

    @Test
    fun embeddedBackendManager_reportsUnavailableWhenBinaryMissing() {
        val manager = EmbeddedBackendManager(context, repo)
        assertFalse(manager.isBinaryBundled())
        manager.start()
        assertEquals(com.example.data.model.EmbeddedProcessStatus.UNAVAILABLE, manager.status.value)
        assertNotNull(manager.lastError.value)
        manager.shutdown()
    }
}
