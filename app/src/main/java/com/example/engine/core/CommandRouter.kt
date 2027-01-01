package com.example.engine.core

import com.example.data.model.CommandCatalog
import com.example.data.model.WibTime
import com.example.data.repository.NexusRepository
import com.example.engine.features.*
import com.example.engine.media.MediaProcessingEngine
import com.example.engine.media.StickerEngine
import com.example.security.SlidingWindowRateLimiter
import kotlinx.coroutines.flow.first
import java.io.File

data class CommandExecutionResult(
    val handled: Boolean,
    val success: Boolean,
    val command: String,
    val replyText: String,
    val latencyMs: Long = 0L
)

/**
 * Modular Command Router executing real handlers including live WhatsApp WebP sticker
 * conversion & sending, Anti-Delete recovery, ViewOnce forwarding status, Downloader,
 * Group Moderation, and Gemini AI replies.
 */
class CommandRouter(
    private val repo: NexusRepository,
    private val dispatcher: EventDispatcher,
    private val backend: WhatsAppBackendClient,
    private val antiDelete: AntiDeleteEngine,
    private val viewOnce: ViewOnceEngine,
    private val stickerEngine: StickerEngine,
    private val mediaEngine: MediaProcessingEngine,
    private val downloader: DownloaderEngine,
    private val groupEngine: GroupManagementEngine,
    private val aiEngine: AiEngine
) {
    private var rateLimiter = SlidingWindowRateLimiter(20, 60_000L)
    private var cachedRateLimit = 20

    suspend fun handleIncomingEvent(event: IncomingWaEvent): CommandExecutionResult? {
        dispatcher.recordMessageProcessed()

        when (event.type) {
            "revoke" -> {
                val res = antiDelete.handleRevokeEvent(event)
                return CommandExecutionResult(true, true, "revoke", res)
            }
            "edit" -> {
                val res = antiDelete.handleEditEvent(event)
                return CommandExecutionResult(true, true, "edit", res)
            }
            "view_once" -> {
                val res = viewOnce.handleViewOnceEvent(event)
                return CommandExecutionResult(true, true, "view_once", res)
            }
            "message" -> {
                val settings = repo.getSettings()
                if (event.isViewOnce) {
                    val res = viewOnce.handleViewOnceEvent(event)
                    return CommandExecutionResult(true, true, "view_once", res)
                }

                // Record Anti-Delete metadata FIRST so revoke never wins the race
                if (!event.isFromMe) {
                    antiDelete.captureMessageMetadata(event)
                }

                // Check group moderation rules on non-owner messages
                if (!event.isFromMe) {
                    val mod = groupEngine.evaluateMessage(event)
                    if (mod.violated && event.chatJid.isNotBlank()) {
                        backend.sendTextMessage(event.chatJid, "[MODERATION] ${mod.reason}", event.messageId)
                    }
                }

                val content = event.text.ifBlank { event.caption }.trim()
                if (!settings.botEnabled) {
                    return null
                }

                // Honor self-chat / owner command setting and avoid replying to bot's own formatted responses
                if (event.isFromMe) {
                    if (!settings.allowSelfChatCommands) return null
                    if (looksLikeBotReply(content)) return null
                }

                if (!content.startsWith(settings.prefix)) {
                    // Contextual quick-reply shortcuts when replying to a bot ghost/peek status message (Al-Jin router.js parity)
                    if (!looksLikeBotReply(content) && event.quotedText.isNotBlank()) {
                        val shortcutCmd = resolveQuickReplyShortcut(content, event.quotedText, settings.prefix)
                        if (shortcutCmd != null) {
                            return routeCommand(event, shortcutCmd)
                        }
                    }
                    // Auto-sticker trigger for incoming media when enabled
                    if (settings.stickerEnabled && settings.autoSticker && !event.isFromMe &&
                        event.messageType in setOf("IMAGE", "VIDEO") && event.mediaId.isNotBlank()
                    ) {
                        val (ok, reply) = handleMediaStickerCommand("sticker", "", event, settings, alreadySentReply = true)
                        return CommandExecutionResult(true, ok, "auto_sticker", reply)
                    }
                    return null
                }
                return routeCommand(event, content)
            }
            else -> return null
        }
    }

    private fun resolveQuickReplyShortcut(replyText: String, quotedText: String, prefix: String): String? {
        val clean = replyText.trim().lowercase().replace(Regex("\\s+"), " ")
        val quotedLower = quotedText.lowercase()
        val isGhostContext = quotedLower.contains("ghost") ||
            quotedLower.contains("anti-edit") ||
            quotedLower.contains("anti edit") ||
            quotedLower.contains("antiedit")
        val isPeekContext = quotedLower.contains("peek") || quotedLower.contains("viewonce")

        if (isGhostContext) {
            return when (clean) {
                "on", "off" -> "${prefix}ghost $clean"
                "edit on", "edit off" -> "${prefix}ghost $clean"
                else -> null
            }
        }
        if (isPeekContext) {
            return when (clean) {
                "auto on", "auto off" -> "${prefix}peek $clean"
                "watch on", "watch off" -> "${prefix}peek $clean"
                "dest owner", "dest same", "dest chat", "dest both" -> "${prefix}peek $clean"
                else -> null
            }
        }
        return null
    }

    private fun looksLikeBotReply(text: String): Boolean {
        val prefixes = listOf(
            "[ANTI-DELETE]", "[ANTI-EDIT]", "ANTI EDIT DETECTED", "[PEEK]", "[PEEK QUOTED]", "[VIEWONCE]", "[PEEK VIEWONCE]", "[MODERATION]",
            "*NEXUS WHATSAPP BOT*", "Pong! Latensi", "Status WA:",
            "Auto-Sticker", "Uptime bot:", "Bot: ON", "Bot: OFF",
            "Sticker dikirim", "Gagal membuat stiker", "Kirim foto/video dengan caption"
        )
        return prefixes.any { text.startsWith(it) }
    }

    suspend fun routeCommand(event: IncomingWaEvent, rawText: String): CommandExecutionResult {
        val start = System.currentTimeMillis()
        val settings = repo.getSettings()
        val withoutPrefix = rawText.removePrefix(settings.prefix).trim()
        val parts = withoutPrefix.split(Regex("\\s+"), limit = 2)
        val trigger = parts.firstOrNull().orEmpty().lowercase()
        val args = parts.getOrElse(1) { "" }.trim()

        val def = CommandCatalog.resolve(trigger)
            ?: return CommandExecutionResult(false, false, trigger, "Command '$trigger' tidak ditemukan. Ketik ${settings.prefix}menu.")

        if (cachedRateLimit != settings.commandRateLimitPerMin) {
            cachedRateLimit = settings.commandRateLimitPerMin
            rateLimiter = SlidingWindowRateLimiter(settings.commandRateLimitPerMin, 60_000L)
        }
        val senderKey = event.senderJid.ifBlank { "local_console" }
        if (!rateLimiter.allow(senderKey)) {
            return recordAndReturn(def.name, def.category, false, start, "Rate limit tercapai (${settings.commandRateLimitPerMin}/menit). Coba lagi sebentar.")
        }

        // Enforce module toggles persisted in SQLite (allow explicit toggle/status subcommands)
        val lowerArgs = args.trim().lowercase().replace(Regex("\\s+"), " ")
        val isAntiEditToggle = def.name == "antiedit" && lowerArgs in setOf("on", "off")
        val isGhostToggle = def.name == "ghost" && lowerArgs in setOf("on", "off", "edit on", "edit off")
        val isLoggingCmd = def.name == "logging"
        val isPeekMetaCmd = def.name == "peek" && (
            lowerArgs.startsWith("auto ") ||
                lowerArgs.startsWith("dest ") ||
                lowerArgs.startsWith("watch ") ||
                lowerArgs in setOf("help", "status")
            )
        val moduleDisabledMsg = when (def.category) {
            "Sticker" -> if (!settings.stickerEnabled) "Fitur Sticker sedang nonaktif di Pengaturan Fitur." else null
            "Anti-Delete" -> if (!settings.antiDeleteEnabled && !isGhostToggle && !isLoggingCmd) "Fitur Anti-Delete sedang nonaktif." else null
            "Anti-Edit" -> if (!settings.antiEditEnabled && !isAntiEditToggle) "Fitur Anti-Edit sedang nonaktif. Ketik ${settings.prefix}antiedit on untuk mengaktifkan." else null
            "ViewOnce" -> if (!settings.viewOnceEnabled && !isPeekMetaCmd) "Fitur ViewOnce sedang nonaktif." else null
            "Downloader" -> if (!settings.downloaderEnabled) "Fitur Downloader sedang nonaktif." else null
            "Group" -> if (!settings.groupEnabled) "Fitur Manajemen Grup sedang nonaktif." else null
            "AI" -> if (!settings.aiEnabled) "Fitur AI Assistant sedang nonaktif." else null
            else -> null
        }
        if (moduleDisabledMsg != null) {
            return recordAndReturn(def.name, def.category, false, start, moduleDisabledMsg)
        }

        val isLiveWa = event.chatJid.isNotBlank() && event.chatJid != "local_console" && event.messageId.isNotBlank()
        val reactSender = if (event.isFromMe) "" else event.senderJid

        if (isLiveWa) {
            backend.reactToMessage(event.chatJid, reactSender, event.messageId, "⏳", typing = true)
        }

        var mediaAlreadySent = false
        val (ok, reply) = try {
            val res = executeHandler(def.name, args, event, settings)
            mediaAlreadySent = res.third
            res.first to res.second
        } catch (e: Exception) {
            repo.log("ERROR", "CommandRouter", "Error command .${def.name}: ${e.message}")
            false to "Gagal menjalankan .${def.name}: ${e.message}"
        }

        if (!mediaAlreadySent && event.chatJid.isNotBlank() && event.chatJid != "local_console") {
            backend.sendTextMessage(event.chatJid, reply, event.messageId)
        }
        if (isLiveWa) {
            backend.reactToMessage(event.chatJid, reactSender, event.messageId, if (ok) "✅" else "❌", typing = false)
        }
        return recordAndReturn(def.name, def.category, ok, start, reply)
    }

    // Triple<success, replyText, alreadySentToWhatsApp>
    private suspend fun executeHandler(
        name: String,
        args: String,
        event: IncomingWaEvent,
        settings: com.example.data.model.BotSettings
    ): Triple<Boolean, String, Boolean> {
        return when (name) {
            "menu", "help" -> {
                val grouped = CommandCatalog.all.groupBy { it.category }
                val text = buildString {
                    append("*NEXUS WHATSAPP BOT*\n")
                    append("Prefix: `${settings.prefix}` | Total: ${CommandCatalog.all.size} command\n\n")
                    grouped.forEach { (cat, cmds) ->
                        append("[$cat]\n")
                        append(cmds.joinToString(", ") { "${settings.prefix}${it.name}" })
                        append("\n\n")
                    }
                }.trim()
                Triple(true, text, false)
            }
            "ping" -> {
                val ms = (System.currentTimeMillis() - event.timestamp).coerceAtLeast(1L)
                Triple(true, "Pong! Latensi dispatcher: ${ms}ms", false)
            }
            "alive", "status" -> {
                val t = dispatcher.telemetry.value
                val st = backend.status.value.label
                val text = buildString {
                    append("Status WA: $st\n")
                    append("Waktu: ${WibTime.formatDateTime()}\n")
                    append("Uptime: ${formatDuration(t.uptimeMs)}\n")
                    append("RAM: ${t.usedRamMb}/${t.maxRamMb} MB\n")
                    append("Worker CMD: ${t.activeCommandWorkers}/${t.commandWorkersTotal} (Q:${t.commandQueueDepth})\n")
                    append("Worker Media: ${t.activeMediaWorkers}/${t.mediaWorkersTotal} (Q:${t.mediaQueueDepth})\n")
                    append("Pesan diproses: ${t.messagesProcessed}")
                }
                Triple(true, text, false)
            }
            "uptime" -> Triple(true, "Uptime bot: ${formatDuration(dispatcher.telemetry.value.uptimeMs)} (${WibTime.formatTime()})", false)
            "settings" -> Triple(true, buildString {
                append("Bot: ${if (settings.botEnabled) "ON" else "OFF"} | Prefix: ${settings.prefix}\n")
                append("Sticker: ${onOff(settings.stickerEnabled)} (target ${settings.stickerTargetKb}KB)\n")
                append("Anti-Delete: ${onOff(settings.antiDeleteEnabled)} | Anti-Edit: ${onOff(settings.antiEditEnabled)}\n")
                append("ViewOnce: ${onOff(settings.viewOnceEnabled)}\n")
                append("Downloader: ${onOff(settings.downloaderEnabled)}\n")
                append("Group Mod: ${onOff(settings.groupEnabled)}\n")
                append("AI: ${onOff(settings.aiEnabled)} (${settings.aiProvider})")
            }, false)
            "owner" -> {
                val owner = settings.ownerNumber.ifBlank { "Belum diatur di Pengaturan Fitur" }
                Triple(true, "Owner NEXUS Bot: $owner", false)
            }
            "lurk" -> {
                val delCount = repo.deletedMessagesCountFlow.first()
                val editCount = repo.editedMessagesCountFlow.first()
                val latest = repo.deletedMessagesFlow.first().firstOrNull()
                if (latest == null) {
                    Triple(true, "Belum ada pesan terhapus (Total terhapus: $delCount | Diedit: $editCount).", false)
                } else {
                    val waktu = WibTime.formatDateTime(latest.deletedAt ?: latest.timestamp)
                    Triple(true, "Total terhapus: $delCount | Diedit: $editCount\nTerakhir ($waktu): [${latest.messageType}] ${latest.senderName} - ${latest.textContent.ifBlank { latest.caption.ifBlank { "(media)" } }}", false)
                }
            }
            "ghost" -> {
                val norm = args.trim().lowercase().replace(Regex("\\s+"), " ")
                when (norm) {
                    "on", "off" -> {
                        val enable = norm == "on"
                        repo.updateSetting("antiDeleteEnabled", enable.toString())
                        backend.syncConfigToBackend()
                        Triple(true, "Ghost (Anti-Delete) diatur ke ${onOff(enable)}.", false)
                    }
                    "edit on", "edit off" -> {
                        val enable = norm == "edit on"
                        repo.updateSetting("antiEditEnabled", enable.toString())
                        backend.syncConfigToBackend()
                        Triple(true, "Ghost Anti-Edit diatur ke ${onOff(enable)}.", false)
                    }
                    else -> {
                        val delCount = repo.deletedMessagesCountFlow.first()
                        val editCount = repo.editedMessagesCountFlow.first()
                        val latest = repo.deletedMessagesFlow.first().firstOrNull()
                        if (latest == null) {
                            Triple(
                                true,
                                "Ghost Status: Anti-Delete ${onOff(settings.antiDeleteEnabled)} | Anti-Edit ${onOff(settings.antiEditEnabled)}\nBelum ada pesan terhapus (Total terhapus: $delCount | Diedit: $editCount).",
                                false
                            )
                        } else {
                            val waktu = WibTime.formatDateTime(latest.deletedAt ?: latest.timestamp)
                            Triple(
                                true,
                                "Ghost Status: Anti-Delete ${onOff(settings.antiDeleteEnabled)} | Anti-Edit ${onOff(settings.antiEditEnabled)}\nTotal terhapus: $delCount | Diedit: $editCount\nTerakhir ($waktu): [${latest.messageType}] ${latest.senderName} - ${latest.textContent.ifBlank { latest.caption.ifBlank { "(media)" } }}",
                                false
                            )
                        }
                    }
                }
            }
            "logging" -> handleLoggingCommand(args, event, settings)
            "antiedit" -> {
                val sub = args.trim().lowercase()
                when (sub) {
                    "on", "off" -> {
                        val enable = sub == "on"
                        repo.updateSetting("antiEditEnabled", enable.toString())
                        backend.syncConfigToBackend()
                        Triple(true, "Anti-Edit diatur ke ${onOff(enable)}.", false)
                    }
                    else -> {
                        val count = repo.editedMessagesCountFlow.first()
                        val revCount = repo.messageRevisionsCountFlow.first()
                        val latest = repo.editedMessagesFlow.first().firstOrNull()
                        if (latest == null) {
                            Triple(
                                true,
                                "Anti-Edit: ${onOff(settings.antiEditEnabled)} (Grup: ${onOff(settings.antiEditGroup)}, Pribadi: ${onOff(settings.antiEditPrivate)}) | Belum ada pesan diedit tercatat.",
                                false
                            )
                        } else {
                            val waktu = WibTime.formatDateTime(latest.editedAt ?: latest.timestamp)
                            val orig = latest.originalText.ifBlank { latest.textContent.ifBlank { latest.caption } }.ifBlank { "(tidak tersedia)" }
                            val prev = latest.previousText.ifBlank { orig }
                            val edited = latest.editedText.ifBlank { "(kosong)" }
                            Triple(
                                true,
                                buildString {
                                    append("ANTI EDIT DETECTED\n")
                                    append("Status: ${onOff(settings.antiEditEnabled)} | Pesan diedit: $count | Total revisi: $revCount\n")
                                    append("Pengirim: ${latest.senderName}\n")
                                    append("Chat: ${latest.sourceLabel.ifBlank { latest.chatJid }}\n")
                                    append("Asli: $orig\n")
                                    append("Sebelumnya: $prev\n")
                                    append("Terbaru: $edited\n")
                                    append("Revisi: ${latest.revisionCount.coerceAtLeast(1)}\n")
                                    append("Waktu edit: $waktu")
                                },
                                false
                            )
                        }
                    }
                }
            }
            "peek" -> {
                handlePeekCommand(args, event, settings)
            }
            "ttp", "attp" -> {
                if (args.isBlank()) return Triple(false, "Gunakan: ${settings.prefix}ttp <teks>", false)
                val res = stickerEngine.createTextSticker(args)
                if (!res.success || res.webpPath == null) {
                    return Triple(false, res.error ?: "Gagal membuat sticker teks.", false)
                }
                if (event.chatJid.isNotBlank() && event.chatJid != "local_console") {
                    val sent = backend.sendStickerFile(event.chatJid, File(res.webpPath), isAnimated = false, quotedId = event.messageId)
                    if (sent.ok) {
                        return Triple(true, "Sticker teks dikirim (${res.webpSizeBytes / 1024} KB WebP).", true)
                    }
                    return Triple(false, "Sticker dibuat, gagal kirim ke WA: ${sent.message}", false)
                }
                Triple(true, "Sticker teks dibuat (${res.webpSizeBytes / 1024} KB, ${res.appliedDimension}x${res.appliedDimension} WebP).", false)
            }
            "sticker", "scrop", "circle", "meme", "toimg" -> {
                val (ok, msg) = handleMediaStickerCommand(name, args, event, settings, alreadySentReply = false)
                Triple(ok, msg, ok && event.chatJid != "local_console")
            }
            "tovideo", "take" -> {
                Triple(false, "Untuk .$name, gunakan Sticker Lab di aplikasi Android NEXUS untuk hasil optimal.", false)
            }
            "dl", "play", "ytv", "tiktok", "instagram", "facebook", "twitter", "reddit", "pinterest" -> {
                if (args.isBlank()) return Triple(false, "Gunakan: ${settings.prefix}$name <url>", false)
                val outcome = downloader.download(args, audioOnly = name == "play")
                Triple(outcome.success, outcome.message, false)
            }
            "ai", "gemini", "chat", "tr" -> {
                val prompt = if (name == "tr") "Terjemahkan teks berikut secara natural: $args" else args
                val res = aiEngine.ask(event.chatJid.ifBlank { "local_console" }, prompt, forceProvider = if (name == "gemini") "GEMINI" else null)
                Triple(res.success, res.text, false)
            }
            "resetai" -> {
                aiEngine.resetMemory(event.chatJid.ifBlank { "local_console" })
                Triple(true, "Memori percakapan AI di chat ini telah direset.", false)
            }
            "ocr", "tts", "pdf", "qr", "barcode" -> {
                Triple(false, "Perintah .$name diproses melalui aplikasi Android NEXUS.", false)
            }
            "group" -> {
                val rule = repo.getGroupRule(event.chatJid)
                if (rule == null) {
                    Triple(true, "Belum ada aturan khusus tersimpan untuk grup ini.", false)
                } else {
                    Triple(true, "Grup: ${rule.groupName}\nAnti-Link: ${onOff(rule.antiLink)}\nAnti-Spam: ${onOff(rule.antiSpam)}\nWelcome: ${onOff(rule.welcomeEnabled)}", false)
                }
            }
            "welcome", "goodbye", "antilink", "antispam" -> {
                if (!event.isGroup) return Triple(false, "Perintah ini hanya berlaku di dalam grup.", false)
                if (!event.isSenderAdmin) return Triple(false, "Hanya Admin Grup yang dapat mengubah aturan grup.", false)
                val enable = args.lowercase().startsWith("on")
                val existing = repo.getGroupRule(event.chatJid) ?: com.example.data.local.GroupRuleEntity(event.chatJid, "Grup WhatsApp")
                val updated = when (name) {
                    "welcome" -> existing.copy(welcomeEnabled = enable)
                    "goodbye" -> existing.copy(goodbyeEnabled = enable)
                    "antilink" -> existing.copy(antiLink = enable)
                    else -> existing.copy(antiSpam = enable)
                }
                groupEngine.upsertRule(updated)
                Triple(true, "Aturan $name diatur ke ${onOff(enable)}.", false)
            }
            "tagall", "hidetag", "mute", "unmute", "kick", "add", "promote", "demote", "open", "close", "setname", "setdesc" -> {
                val targets = if (args.isNotBlank() && name in setOf("kick", "add", "promote", "demote", "mute", "unmute")) {
                    args.split(Regex("\\s+")).filter { it.isNotBlank() }
                } else emptyList()
                val (ok, msg) = groupEngine.executeAdminAction(
                    action = name,
                    groupJid = event.chatJid,
                    targets = targets,
                    value = args,
                    isBotAdmin = event.isFromBotAdmin,
                    isCallerAdmin = event.isSenderAdmin
                )
                Triple(ok, msg, false)
            }
            else -> Triple(false, "Handler untuk .$name belum dikonfigurasi.", false)
        }
    }

    private suspend fun handleMediaStickerCommand(
        cmd: String,
        args: String,
        event: IncomingWaEvent,
        settings: com.example.data.model.BotSettings,
        alreadySentReply: Boolean
    ): Pair<Boolean, String> {
        if (event.chatJid == "local_console") {
            return false to "Perintah .$cmd memerlukan gambar/video di WhatsApp (atau gunakan Sticker Lab di aplikasi)."
        }

        // Prefer directly attached media; otherwise use quoted message media (with Go messageId cache fallback)
        val mediaId = event.mediaId.ifBlank { event.quotedMediaId }
        var mediaType = if (event.mediaId.isNotBlank()) event.messageType else event.quotedMessageType
        var mime = if (event.mediaId.isNotBlank()) event.mimeType else event.quotedMimeType

        if (mediaId.isBlank() && event.quotedMessageId.isBlank()) {
            val detail = if (event.reason.isNotBlank()) "\nDetail: ${event.reason}" else ""
            return false to "Kirim foto/video dengan caption ${settings.prefix}$cmd, atau reply foto/video/stiker lalu ketik ${settings.prefix}$cmd.$detail"
        }

        val initialExt = when {
            mime.contains("webp", true) || mediaType == "STICKER" -> "webp"
            mime.contains("video", true) || mime.contains("mp4", true) || mediaType == "VIDEO" -> "mp4"
            mime.contains("png", true) -> "png"
            else -> "jpg"
        }

        val inputFile = mediaEngine.createTempFile("wa_in", initialExt)
        var outWebp: File? = null
        var outPng: File? = null
        var outAudio: File? = null
        var outMp4: File? = null
        try {
            var okDownload = if (mediaId.isNotBlank()) backend.downloadCachedMedia(mediaId, inputFile) else false
            if (!okDownload && event.quotedMessageId.isNotBlank()) {
                val dl = backend.downloadViewOnceById(event.quotedMessageId, inputFile)
                okDownload = dl.ok
                if (dl.ok && dl.mimeType.isNotBlank()) {
                    mime = dl.mimeType
                    if (dl.mimeType.contains("video", true)) mediaType = "VIDEO"
                    else if (dl.mimeType.contains("webp", true)) mediaType = "STICKER"
                }
            }
            if (!okDownload || !inputFile.exists() || inputFile.length() == 0L) {
                val detail = if (event.quotedMessageId.isNotBlank() && event.reason.isNotBlank()) "\nDetail: ${event.reason}" else ""
                return false to "Gagal mengambil media dari backend cache. Kirim ulang media lalu coba lagi.$detail"
            }
            val ext = when {
                mime.contains("webp", true) || mediaType == "STICKER" -> "webp"
                mime.contains("video", true) || mime.contains("mp4", true) || mediaType == "VIDEO" -> "mp4"
                mime.contains("png", true) -> "png"
                else -> initialExt
            }

            if (cmd == "toimg") {
                if (mediaType != "STICKER" && !mime.contains("webp", true)) {
                    return false to "Reply stiker WebP untuk menggunakan ${settings.prefix}toimg."
                }
                val png = stickerEngine.convertStickerToPng(inputFile)
                outPng = png
                val sent = backend.sendMediaFile(
                    chatJid = event.chatJid,
                    file = png,
                    mimeType = "image/png",
                    caption = "Konversi stiker ke gambar.",
                    fileName = "sticker.png",
                    quotedId = event.messageId
                )
                return if (sent.ok) {
                    true to "PNG dikirim."
                } else {
                    false to "Gagal mengirim PNG: ${sent.message}"
                }
            }

            val requestedMode = args.uppercase().takeIf { it in setOf("AUTO", "MUTE", "AUDIO", "MP4", "SPLIT", "QUALITY") }
                ?: settings.stickerOutputMode

            val result = when {
                mediaType == "VIDEO" || mime.contains("video", true) || ext == "mp4" -> {
                    stickerEngine.createAnimatedStickerFromVideo(inputFile, mode = requestedMode)
                }
                cmd == "meme" -> {
                    val parts = args.split("|", limit = 2)
                    val top = parts.getOrElse(0) { "" }
                    val bottom = parts.getOrElse(1) { "" }
                    stickerEngine.createMemeSticker(inputFile, top, bottom)
                }
                cmd == "circle" -> stickerEngine.createStaticSticker(inputFile, circleCrop = true, centerCrop = true)
                cmd == "scrop" -> stickerEngine.createStaticSticker(inputFile, circleCrop = false, centerCrop = true)
                else -> stickerEngine.createStaticSticker(inputFile, circleCrop = false, centerCrop = true)
            }

            if (!result.success) {
                return false to "Gagal membuat stiker: ${result.error ?: "Encoding error"}"
            }

            var sentStickerOk = false
            var sentSoundSticker = false
            val outAudioFile = result.audioPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
            outAudio = outAudioFile

            val sendNativeSoundSticker =
                outAudioFile != null &&
                    requestedMode != "MUTE" &&
                    requestedMode != "SPLIT" &&
                    (result.audioMimeType?.contains("ogg", ignoreCase = true) == true)

            if (result.webpPath != null) {
                outWebp = File(result.webpPath)
                val sent = if (sendNativeSoundSticker) {
                    backend.sendStickerFile(
                        chatJid = event.chatJid,
                        webpFile = outWebp,
                        isAnimated = result.isAnimated,
                        quotedId = event.messageId,
                        audioFile = outAudioFile,
                        audioSeconds = result.audioDurationSec.coerceIn(1, 120),
                        emoji = result.emoji
                    )
                } else {
                    backend.sendStickerFile(
                        chatJid = event.chatJid,
                        webpFile = outWebp,
                        isAnimated = result.isAnimated,
                        quotedId = event.messageId
                    )
                }
                if (!sent.ok) {
                    return false to "Stiker selesai dibuat, tetapi gagal kirim ke WA: ${sent.message}"
                }
                sentStickerOk = true
                sentSoundSticker = sendNativeSoundSticker
            }

            // Fallback separate audio Voice Note if device couldn't encode Opus OGG or SPLIT mode was chosen
            if (!sentSoundSticker && outAudioFile != null && requestedMode != "MUTE") {
                val audioMime = result.audioMimeType ?: if (outAudioFile.extension == "ogg") "audio/ogg; codecs=opus" else "audio/mp4"
                backend.sendMediaFile(
                    chatJid = event.chatJid,
                    file = outAudioFile,
                    mimeType = audioMime,
                    caption = "",
                    fileName = "sticker_audio.${outAudioFile.extension}",
                    quotedId = event.messageId,
                    isPtt = result.isPtt
                )
            }

            // Send MP4 only when explicitly requested (MP4 / SPLIT mode)
            if (result.mp4Path != null && requestedMode in setOf("MP4", "SPLIT")) {
                val mp4File = File(result.mp4Path)
                outMp4 = mp4File
                if (mp4File.exists() && mp4File.length() > 0L && !alreadySentReply) {
                    backend.sendMediaFile(
                        chatJid = event.chatJid,
                        file = mp4File,
                        mimeType = "video/mp4",
                        caption = "Video MP4 bersuara",
                        fileName = "sticker_audio.mp4",
                        quotedId = event.messageId
                    )
                }
            } else if (result.mp4Path != null) {
                outMp4 = File(result.mp4Path)
            }

            val combinedKb = (result.webpSizeBytes + if (requestedMode != "MUTE") result.audioSizeBytes else 0L) / 1024
            val sizeInfo = if (sentStickerOk) "${result.webpSizeBytes / 1024}KB WebP" else "MP4"
            val audioInfo = if (result.audioPath != null && requestedMode != "MUTE") " + OGG ${result.audioSizeBytes / 1024}KB (total ${combinedKb}KB)" else ""
            repo.log("INFO", "StickerEngine", "Stiker .$cmd dikirim ($sizeInfo$audioInfo, ${result.frameCount}f @ ${result.appliedFps}fps, ${result.durationMs / 1000}s).")
            return true to "Sticker dikirim ($sizeInfo$audioInfo)."
        } finally {
            inputFile.delete()
            outWebp?.delete()
            outPng?.delete()
            outAudio?.delete()
            outMp4?.delete()
        }
    }

    private suspend fun handlePeekCommand(
        args: String,
        event: IncomingWaEvent,
        settings: com.example.data.model.BotSettings
    ): Triple<Boolean, String, Boolean> {
        val rawTokens = args.trim().split(Regex("\\s+"), limit = 2).filter { it.isNotBlank() }
        val sub = rawTokens.getOrNull(0).orEmpty().lowercase()
        val rest = rawTokens.getOrNull(1).orEmpty().trim()
        val valArg = rest.lowercase().split(Regex("\\s+")).firstOrNull().orEmpty()
        val p = settings.prefix

        when (sub) {
            "help" -> {
                val help = buildString {
                    append("*[PEEK] BANTUAN PERINTAH*\n")
                    append("${p}peek — Status atau reply pesan ViewOnce\n")
                    append("${p}peek help — Daftar perintah peek\n")
                    append("${p}peek status — Statistik cache & status Auto-Peek\n")
                    append("${p}peek id <messageId> — Cari detail pesan/revisi via ID\n")
                    append("${p}peek from <nama/nomor> — Pesan terbaru dari pengirim\n")
                    append("${p}peek search <kata> — Cari teks/caption/nama file\n")
                    append("${p}peek chat [chatJid] — Pesan terbaru pada chat ini/target\n")
                    append("${p}peek deleted — Daftar pesan terhapus terbaru\n")
                    append("${p}peek viewonce — Daftar event ViewOnce terbaru\n")
                    append("${p}peek last — Ambil ViewOnce/media terakhir dari cache\n")
                    append("${p}peek auto on|off — Aktif/nonaktifkan Auto-Peek\n")
                    append("${p}peek dest owner|same|both — Atur tujuan kirim ViewOnce\n")
                    append("${p}peek watch on|off — Aktif/nonaktifkan cache media ViewOnce\n")
                    append("Alias: ${p}vv, ${p}viewonce")
                }
                return Triple(true, help, false)
            }
            "status" -> {
                val totalMsg = repo.getTotalMessageCount()
                val delCount = repo.deletedMessagesCountFlow.first()
                val editCount = repo.editedMessagesCountFlow.first()
                val revCount = repo.messageRevisionsCountFlow.first()
                val voRecords = repo.viewOnceFlow.first()
                val (localFiles, localBytes) = viewOnce.getLocalCacheStats()
                val statusMsg = buildString {
                    append("*[PEEK] STATUS CACHE & MODUL*\n")
                    append("Waktu: ${WibTime.formatDateTime()}\n")
                    append("Auto-Peek: ${onOff(settings.autoPeekViewOnce)} | Watch Cache: ${onOff(settings.viewOnceSaveMedia)}\n")
                    append("Anti-Edit: ${onOff(settings.antiEditEnabled)} (Grup: ${onOff(settings.antiEditGroup)}, Pribadi: ${onOff(settings.antiEditPrivate)})\n")
                    append("Pesan tercatat: $totalMsg | Terhapus: $delCount | Diedit: $editCount ($revCount revisi)\n")
                    append("ViewOnce: ${voRecords.size} event | Cache lokal: $localFiles file (${localBytes / 1024} KB)")
                }
                return Triple(true, statusMsg, false)
            }
            "id" -> {
                if (rest.isBlank()) return Triple(false, "Gunakan: ${p}peek id <messageId>", false)
                val msg = repo.getMessageById(rest)
                val vo = repo.getViewOnceById(rest)
                val revs = repo.getRevisionsForMessage(rest)
                if (msg == null && vo == null) {
                    return Triple(false, "[PEEK] Pesan dengan ID '$rest' tidak ditemukan di cache lokal.", false)
                }
                val text = buildString {
                    append("*[PEEK] HASIL ID: $rest*\n")
                    if (msg != null) {
                        append("Pengirim: ${msg.senderName}\n")
                        append("Chat: ${msg.sourceLabel.ifBlank { msg.chatJid }}\n")
                        append("Tipe: ${msg.messageType} | Waktu: ${WibTime.formatDateTime(msg.timestamp)}\n")
                        if (msg.isDeleted) append("Status: TERHAPUS (${msg.deletedAt?.let { WibTime.formatDateTime(it) }.orEmpty()})\n")
                        if (msg.textContent.isNotBlank()) append("Teks: ${msg.textContent}\n")
                        if (msg.caption.isNotBlank()) append("Caption: ${msg.caption}\n")
                        if (msg.quotedText.isNotBlank()) append("Kutipan: ${msg.quotedText}\n")
                        append("Media: ${if (msg.mediaAvailable) "TERSEDIA (${msg.mediaSizeBytes / 1024} KB)" else msg.mediaStatus.ifBlank { "TIDAK TERSEDIA" }}")
                        if (msg.failureReason.isNotBlank()) append(" (${msg.failureReason})")
                        append("\n")
                    }
                    if (vo != null) {
                        append("ViewOnce: ${vo.mediaType} | Status: ${vo.status}\n")
                        if (vo.caption.isNotBlank()) append("VO Caption: ${vo.caption}\n")
                        if (vo.failureReason.isNotBlank()) append("Alasan: ${vo.failureReason}\n")
                    }
                    if (revs.isNotEmpty()) {
                        append("Revisi Edit (${revs.size}):\n")
                        revs.forEach { r ->
                            append("#${r.revisionNumber} [${WibTime.formatTime(r.editTimestamp)}]: ${r.currentText}\n")
                        }
                    }
                }.trim()
                return Triple(true, text, false)
            }
            "from" -> {
                if (rest.isBlank()) return Triple(false, "Gunakan: ${p}peek from <nama/nomor>", false)
                val matches = repo.findMessagesBySender(rest, limit = 8)
                if (matches.isEmpty()) return Triple(false, "[PEEK] Tidak ada pesan ditemukan dari '$rest'.", false)
                val text = buildString {
                    append("*[PEEK] PESAN DARI '$rest' (${matches.size})*\n")
                    matches.forEachIndexed { idx, m ->
                        val preview = m.textContent.ifBlank { m.caption.ifBlank { "(${m.messageType})" } }.take(70)
                        append("${idx + 1}. [${WibTime.formatTime(m.timestamp)}] ${m.senderName}: $preview (id: ${m.messageId})\n")
                    }
                }.trim()
                return Triple(true, text, false)
            }
            "search" -> {
                if (rest.isBlank()) return Triple(false, "Gunakan: ${p}peek search <kata>", false)
                val matches = repo.searchMessages(rest, limit = 8)
                val voMatches = repo.searchViewOnce(rest, limit = 4)
                if (matches.isEmpty() && voMatches.isEmpty()) {
                    return Triple(false, "[PEEK] Tidak ada hasil untuk pencarian '$rest'.", false)
                }
                val text = buildString {
                    append("*[PEEK] PENCARIAN '$rest'*\n")
                    matches.forEachIndexed { idx, m ->
                        val preview = m.textContent.ifBlank { m.caption.ifBlank { m.fileName.ifBlank { m.messageType } } }.take(70)
                        append("${idx + 1}. [${WibTime.formatTime(m.timestamp)}] ${m.senderName}: $preview (id: ${m.messageId})\n")
                    }
                    if (voMatches.isNotEmpty()) {
                        append("\nViewOnce:\n")
                        voMatches.forEach { v ->
                            append("- [${v.status}] ${v.senderName} (${v.mediaType}) id=${v.messageId}\n")
                        }
                    }
                }.trim()
                return Triple(true, text, false)
            }
            "chat" -> {
                val targetChat = rest.ifBlank { event.chatJid }
                if (targetChat.isBlank()) return Triple(false, "Gunakan: ${p}peek chat <chatJid>", false)
                val matches = repo.findMessagesByChat(targetChat, limit = 8)
                if (matches.isEmpty()) return Triple(false, "[PEEK] Belum ada pesan tersimpan untuk chat '$targetChat'.", false)
                val text = buildString {
                    append("*[PEEK] CHAT TERBARU (${matches.size})*\n")
                    matches.forEachIndexed { idx, m ->
                        val preview = m.textContent.ifBlank { m.caption.ifBlank { "(${m.messageType})" } }.take(70)
                        append("${idx + 1}. [${WibTime.formatTime(m.timestamp)}] ${m.senderName}: $preview\n")
                    }
                }.trim()
                return Triple(true, text, false)
            }
            "deleted" -> {
                val items = repo.getRecentDeletedMessages(limit = 8)
                if (items.isEmpty()) return Triple(true, "[PEEK] Belum ada pesan terhapus yang tercatat.", false)
                val text = buildString {
                    append("*[PEEK] PESAN TERHAPUS (${items.size})*\n")
                    items.forEachIndexed { idx, m ->
                        val preview = m.textContent.ifBlank { m.caption.ifBlank { "(${m.messageType})" } }.take(70)
                        append("${idx + 1}. [${WibTime.formatTime(m.deletedAt ?: m.timestamp)}] ${m.senderName}: $preview\n")
                    }
                }.trim()
                return Triple(true, text, false)
            }
            "viewonce" -> {
                val items = repo.getAllViewOnce(limit = 8)
                if (items.isEmpty()) return Triple(true, "[PEEK] Belum ada event ViewOnce yang tercatat.", false)
                val text = buildString {
                    append("*[PEEK] RIWAYAT VIEWONCE (${items.size})*\n")
                    items.forEachIndexed { idx, v ->
                        val hasFile = v.localPath?.let { File(it).exists() } == true
                        val mediaTag = if (hasFile) "cache ${v.sizeBytes / 1024}KB" else v.status
                        append("${idx + 1}. [${WibTime.formatTime(v.timestamp)}] ${v.senderName} • ${v.mediaType} ($mediaTag) id=${v.messageId}\n")
                    }
                }.trim()
                return Triple(true, text, false)
            }
            "auto" -> {
                if (valArg !in setOf("on", "off")) {
                    return Triple(false, "Gunakan: ${p}peek auto on | off", false)
                }
                val enable = valArg == "on"
                repo.updateSetting("autoPeekViewOnce", enable.toString())
                backend.syncConfigToBackend()
                return Triple(true, "Auto-Peek ViewOnce diatur ke ${onOff(enable)}.", false)
            }
            "dest" -> {
                val destVal = when (valArg) {
                    "owner", "self", "dm" -> ""
                    "chat", "same", "here" -> "chat"
                    "both", "keduanya" -> "both"
                    else -> return Triple(false, "Gunakan: ${p}peek dest owner | same | both", false)
                }
                repo.updateSetting("viewOnceTargetJid", destVal)
                backend.syncConfigToBackend()
                val label = when (destVal) {
                    "chat" -> "Chat Asal (Same)"
                    "both" -> "Keduanya (Owner DM & Chat Asal)"
                    else -> "Nomor WA Tertaut (Owner DM)"
                }
                return Triple(true, "Tujuan ViewOnce diatur ke: $label.", false)
            }
            "watch" -> {
                if (valArg !in setOf("on", "off")) {
                    return Triple(false, "Gunakan: ${p}peek watch on | off", false)
                }
                val enable = valArg == "on"
                repo.updateSetting("viewOnceSaveMedia", enable.toString())
                backend.syncConfigToBackend()
                val extra = if (enable && event.quotedMessageId.isNotBlank()) {
                    if (event.quotedMediaId.isNotBlank()) {
                        "\nMedia kutipan berhasil ditemukan di cache. Balas ${p}peek untuk mengirimnya."
                    } else {
                        "\nCatatan: untuk pesan yang sudah lewat/dibuka sebelumnya, WhatsApp tidak lagi mengirim media ke perangkat tertaut; watch berlaku untuk ViewOnce berikutnya."
                    }
                } else {
                    ""
                }
                return Triple(true, "Watch & cache media ViewOnce diatur ke ${onOff(enable)}.$extra", false)
            }
            "last", "ambil", "cache", "latest" -> {
                if (event.chatJid == "local_console") {
                    val latestVo = repo.getLatestViewOnce()
                    val latestMsg = repo.getLatestMessage()
                    if (latestVo != null) {
                        val hasFile = latestVo.localPath?.let { File(it).let { f -> f.exists() && f.length() > 0L } } == true
                        return Triple(
                            true,
                            "[PEEK] ViewOnce terakhir: ${latestVo.senderName} • ${latestVo.mediaType} (${if (hasFile) "SAVED ${latestVo.sizeBytes / 1024}KB" else latestVo.status})\n${latestVo.note}",
                            false
                        )
                    }
                    if (latestMsg != null) {
                        return Triple(
                            true,
                            "[PEEK] Pesan terakhir: ${latestMsg.senderName} • ${latestMsg.textContent.ifBlank { latestMsg.caption.ifBlank { "(${latestMsg.messageType})" } }}",
                            false
                        )
                    }
                    return Triple(false, "[PEEK] Cache masih kosong.", false)
                }
                val latestRes = backend.fetchLatestViewOnceMetadata()
                val json = latestRes.data
                if (!latestRes.ok || json == null) {
                    val localVo = repo.getLatestViewOnce()
                    if (localVo != null) {
                        return Triple(
                            false,
                            "[PEEK] Media ViewOnce terakhir belum tersedia di cache backend (${latestRes.message}). Metadata lokal: ${localVo.senderName} • ${localVo.mediaType} (${localVo.status}).",
                            false
                        )
                    }
                    return Triple(false, "[PEEK] Belum ada media ViewOnce tersimpan di cache backend (${latestRes.message}).", false)
                }
                val cachedMediaId = json.optString("mediaId")
                val cachedMsgId = json.optString("messageId")
                val cachedType = json.optString("mediaType", json.optString("messageType", "IMAGE"))
                var mime = json.optString("mimeType").ifBlank {
                    when (cachedType.uppercase()) {
                        "VIDEO" -> "video/mp4"
                        "AUDIO" -> "audio/ogg; codecs=opus"
                        "STICKER" -> "image/webp"
                        else -> "image/jpeg"
                    }
                }
                val senderName = json.optString("senderName").ifBlank { json.optString("chatJid") }
                val captionText = json.optString("caption")
                val ts = json.optLong("timestamp", System.currentTimeMillis())
                val ext = when {
                    mime.contains("mp4", true) || cachedType.equals("VIDEO", true) -> "mp4"
                    mime.contains("ogg", true) || mime.contains("opus", true) -> "ogg"
                    mime.contains("webp", true) -> "webp"
                    mime.contains("png", true) -> "png"
                    else -> "jpg"
                }
                val tmpFile = mediaEngine.createTempFile("peek_last", ext)
                try {
                    var ok = if (cachedMediaId.isNotBlank()) backend.downloadCachedMedia(cachedMediaId, tmpFile) else false
                    if (!ok && cachedMsgId.isNotBlank()) {
                        val dl = backend.downloadViewOnceById(cachedMsgId, tmpFile)
                        ok = dl.ok
                        if (dl.ok && dl.mimeType.isNotBlank()) mime = dl.mimeType
                    }
                    if (!ok || !tmpFile.exists() || tmpFile.length() == 0L) {
                        return Triple(false, "Gagal mengunduh media ViewOnce terakhir dari cache backend.", false)
                    }
                    val targets = resolvePeekTargets(settings.viewOnceTargetJid, event.chatJid)
                    val wibTime = WibTime.formatDateTime(ts)
                    val caption = buildString {
                        append("[PEEK VIEWONCE • CACHE]\n")
                        append("Pengirim: $senderName\n")
                        append("Tipe: $cachedType\n")
                        append("Waktu: $wibTime")
                        if (captionText.isNotBlank()) append("\nCaption: $captionText")
                    }
                    var sentAny = false
                    var sentToOrigin = false
                    var lastErr = ""
                    for (target in targets) {
                        val sameChat = isSameChat(target, event.chatJid)
                        val res = backend.sendMediaFile(
                            chatJid = target,
                            file = tmpFile,
                            mimeType = mime,
                            caption = caption,
                            fileName = "peek_viewonce.$ext",
                            quotedId = if (sameChat) event.messageId else null
                        )
                        if (res.ok) {
                            sentAny = true
                            if (sameChat) sentToOrigin = true
                        } else {
                            lastErr = res.message
                        }
                    }
                    return if (sentAny) {
                        val destDesc = formatPeekDestSummary(settings.viewOnceTargetJid)
                        Triple(true, "Media ViewOnce cache ($wibTime) berhasil diambil & dikirim ke $destDesc.", sentToOrigin)
                    } else {
                        Triple(false, "Gagal mengirim media cache ViewOnce: $lastErr", false)
                    }
                } finally {
                    tmpFile.delete()
                }
            }
        }

        // Manual Reply Recovery (Al-Jin peek.js + Go cache lookup fallback by quotedMessageId)
        if ((event.quotedMediaId.isNotBlank() || event.quotedMessageId.isNotBlank()) && event.chatJid != "local_console") {
            var mime = event.quotedMimeType.ifBlank {
                when (event.quotedMessageType) {
                    "VIDEO" -> "video/mp4"
                    "AUDIO" -> "audio/ogg; codecs=opus"
                    "STICKER" -> "image/webp"
                    else -> "image/jpeg"
                }
            }
            var ext = when {
                mime.contains("mp4", true) -> "mp4"
                mime.contains("ogg", true) || mime.contains("opus", true) -> "ogg"
                mime.contains("webp", true) -> "webp"
                mime.contains("png", true) -> "png"
                else -> "jpg"
            }
            val tmpFile = mediaEngine.createTempFile("peek_vo", ext)
            try {
                var downloaded = if (event.quotedMediaId.isNotBlank()) {
                    backend.downloadCachedMedia(event.quotedMediaId, tmpFile)
                } else {
                    false
                }
                var dlError = ""
                if (!downloaded && event.quotedMessageId.isNotBlank()) {
                    val dl = backend.downloadViewOnceById(event.quotedMessageId, tmpFile)
                    downloaded = dl.ok
                    dlError = dl.error
                    if (dl.ok && dl.mimeType.isNotBlank()) {
                        mime = dl.mimeType
                        ext = when {
                            mime.contains("mp4", true) -> "mp4"
                            mime.contains("ogg", true) || mime.contains("opus", true) -> "ogg"
                            mime.contains("webp", true) -> "webp"
                            mime.contains("png", true) -> "png"
                            else -> "jpg"
                        }
                    }
                }
                if (!downloaded || !tmpFile.exists() || tmpFile.length() == 0L) {
                    val reasonParts = listOf(event.reason.trim(), dlError.trim()).filter { it.isNotBlank() }.distinct()
                    val detail = if (reasonParts.isNotEmpty()) {
                        "${reasonParts.joinToString(" | ")}\nCatatan: Jika ViewOnce sudah berstatus Dibuka di HP utama, server WA tidak lagi menyediakan media penuh maupun PDO resend ke sesi tertaut."
                    } else {
                        "Media ViewOnce belum tersedia di cache backend karena server WA mengirim <unavailable type='view_once'/> pada sesi tertaut dan tidak menyertakan mediaKey/payload. Coba saat ViewOnce belum dibuka dan HP utama online (PDO resend), atau reply pesan ViewOnce dari HP utama agar quotedMessage ikut membawa media."
                    }
                    return Triple(false, detail, false)
                }
                val isPreviewThumb = event.reason.equals("PREVIEW_THUMBNAIL", ignoreCase = true)
                val targets = resolvePeekTargets(settings.viewOnceTargetJid, event.chatJid)
                val wibTime = WibTime.formatDateTime(event.timestamp)
                val caption = buildString {
                    if (isPreviewThumb) {
                        append("[PEEK VIEWONCE • PREVIEW THUMBNAIL]\n")
                    } else {
                        append("[PEEK VIEWONCE]\n")
                    }
                    append("Chat: ${event.sourceLabel.ifBlank { event.chatJid }}\n")
                    append("Tipe: ${event.quotedMessageType.ifBlank { "MEDIA" }}\n")
                    append("Waktu: $wibTime")
                    if (isPreviewThumb) {
                        append("\nCatatan: Media penuh tidak tersedia dari WhatsApp (sudah dibuka/dibatasi di perangkat tertaut). Ini hanya thumbnail pratinjau resolusi rendah dari kutipan.")
                    }
                    if (event.quotedText.isNotBlank()) append("\nCaption: ${event.quotedText}")
                }
                var sentAny = false
                var sentToOrigin = false
                var lastErr = ""
                for (target in targets) {
                    val sameChat = isSameChat(target, event.chatJid)
                    val res = backend.sendMediaFile(
                        chatJid = target,
                        file = tmpFile,
                        mimeType = mime,
                        caption = caption,
                        fileName = if (isPreviewThumb) "peek_preview.$ext" else "peek_viewonce.$ext",
                        quotedId = if (sameChat) event.messageId else null
                    )
                    if (res.ok) {
                        sentAny = true
                        if (sameChat) sentToOrigin = true
                    } else {
                        lastErr = res.message
                    }
                }
                return if (sentAny) {
                    val destDesc = formatPeekDestSummary(settings.viewOnceTargetJid)
                    val label = if (isPreviewThumb) "Thumbnail pratinjau ViewOnce" else "Media ViewOnce"
                    Triple(true, "$label berhasil di-peek ($wibTime) dan dikirim ke $destDesc.", sentToOrigin)
                } else {
                    Triple(false, "Gagal mengirim hasil peek: $lastErr", false)
                }
            } finally {
                tmpFile.delete()
            }
        }

        val records = repo.viewOnceFlow.first()
        val latest = records.firstOrNull()
        val destLabel = formatPeekDestSummary(settings.viewOnceTargetJid)
        val msg = buildString {
            append("*PEEK / VIEWONCE STATUS*\n")
            append("Waktu: ${WibTime.formatDateTime()}\n")
            append("Auto-Peek: ${onOff(settings.autoPeekViewOnce)} | Watch Cache: ${onOff(settings.viewOnceSaveMedia)}\n")
            append("Destinasi: $destLabel\n")
            append("Tercatat: ${records.size} event\n")
            if (latest != null) {
                val cacheTag = if (!latest.localPath.isNullOrBlank()) " • Cache OK" else ""
                append("Terakhir (${WibTime.formatDateTime(latest.timestamp)}): [${latest.mediaType}] ${latest.senderName} (${latest.status}$cacheTag)\n${latest.note}\n")
            }
            append("\nPerintah: ${settings.prefix}peek help | status | id <id> | from <nama> | search <kata> | chat | deleted | viewonce | last | auto on|off | dest owner|same|both | watch on|off")
        }
        return Triple(true, msg, false)
    }

    private fun resolvePeekTargets(configured: String, originChatJid: String): List<String> {
        val self = backend.resolveSelfJid().ifBlank { "self" }
        val normalized = configured.trim()
        return when {
            normalized.equals("both", ignoreCase = true) -> {
                val list = mutableListOf(self)
                if (originChatJid.isNotBlank() && !isSameChat(self, originChatJid)) {
                    list.add(originChatJid)
                }
                list
            }
            normalized.equals("chat", ignoreCase = true) || normalized.equals("same", ignoreCase = true) ->
                listOf(originChatJid.ifBlank { self })
            normalized.isBlank() || normalized.equals("owner", ignoreCase = true) ->
                listOf(self)
            else -> listOf(normalized)
        }
    }

    private fun isSameChat(a: String, b: String): Boolean {
        if (a == b) return true
        val userA = a.substringBefore("@")
        val userB = b.substringBefore("@")
        return userA.isNotBlank() && userA == userB
    }

    private fun formatPeekDestSummary(configured: String): String = when {
        configured.equals("both", ignoreCase = true) -> "Keduanya (Owner DM & Chat Asal)"
        configured.equals("chat", ignoreCase = true) || configured.equals("same", ignoreCase = true) -> "Chat Asal (Same)"
        configured.isBlank() || configured.equals("owner", ignoreCase = true) -> "Owner DM (Self)"
        else -> configured
    }

    private suspend fun handleLoggingCommand(
        args: String,
        event: IncomingWaEvent,
        settings: com.example.data.model.BotSettings
    ): Triple<Boolean, String, Boolean> {
        val tokens = args.trim().split(Regex("\\s+"), limit = 2).filter { it.isNotBlank() }
        val sub = tokens.getOrNull(0).orEmpty().lowercase()
        val targetArg = tokens.getOrNull(1).orEmpty().trim()
        val p = settings.prefix

        return when (sub) {
            "on" -> {
                repo.updateSetting("antiDeleteEnabled", "true")
                backend.syncConfigToBackend()
                Triple(true, "Logging Anti-Delete diaktifkan (ON).", false)
            }
            "off" -> {
                repo.updateSetting("antiDeleteEnabled", "false")
                backend.syncConfigToBackend()
                Triple(true, "Logging Anti-Delete dinonaktifkan (OFF).", false)
            }
            "only" -> {
                val targetJid = if (targetArg.isBlank() || targetArg.equals("here", true)) event.chatJid else targetArg
                if (targetJid.isBlank() || targetJid == "local_console") {
                    return Triple(false, "Gunakan: ${p}logging only <chatJid>", false)
                }
                repo.updateSetting("antiDeleteEnabled", "true")
                repo.saveAntiDeleteFilter(
                    com.example.data.local.AntiDeleteFilterEntity(
                        jid = targetJid,
                        displayName = if (targetJid == event.chatJid) event.sourceLabel.ifBlank { targetJid } else targetJid,
                        filterMode = "ALLOW"
                    )
                )
                backend.syncConfigToBackend()
                Triple(true, "Logging diatur ke mode ONLY: $targetJid ditambahkan ke daftar ALLOW.", false)
            }
            "ignore" -> {
                val targetJid = if (targetArg.isBlank() || targetArg.equals("here", true)) event.chatJid else targetArg
                if (targetJid.isBlank() || targetJid == "local_console") {
                    return Triple(false, "Gunakan: ${p}logging ignore <chatJid>", false)
                }
                repo.saveAntiDeleteFilter(
                    com.example.data.local.AntiDeleteFilterEntity(
                        jid = targetJid,
                        displayName = if (targetJid == event.chatJid) event.sourceLabel.ifBlank { targetJid } else targetJid,
                        filterMode = "IGNORE"
                    )
                )
                Triple(true, "Chat $targetJid ditambahkan ke daftar IGNORE logging.", false)
            }
            "clear" -> {
                val filters = repo.antiDeleteFiltersFlow.first()
                filters.forEach { repo.deleteAntiDeleteFilter(it.jid) }
                Triple(true, "Semua filter logging dibersihkan (${filters.size} aturan dihapus). Mode kembali ke ALL.", false)
            }
            else -> {
                val filters = repo.antiDeleteFiltersFlow.first()
                val allowCount = filters.count { it.filterMode == "ALLOW" }
                val ignoreCount = filters.count { it.filterMode == "IGNORE" }
                val modeLabel = when {
                    !settings.antiDeleteEnabled -> "OFF"
                    allowCount > 0 -> "ONLY ($allowCount ALLOW)"
                    else -> "ALL"
                }
                Triple(
                    true,
                    buildString {
                        append("*[LOGGING] STATUS FILTER*\n")
                        append("Mode: $modeLabel | Ignore: $ignoreCount chat\n")
                        if (filters.isNotEmpty()) {
                            filters.take(8).forEach { f ->
                                append("• [${f.filterMode}] ${f.displayName} (${f.jid})\n")
                            }
                        }
                        append("Perintah: ${p}logging on|off|only <here|jid>|ignore <here|jid>|clear")
                    }.trim(),
                    false
                )
            }
        }
    }

    private suspend fun recordAndReturn(
        command: String,
        category: String,
        success: Boolean,
        startMs: Long,
        reply: String
    ): CommandExecutionResult {
        val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        repo.recordCommandStat(command, category, success, latency)
        return CommandExecutionResult(true, success, command, reply, latency)
    }

    private fun onOff(v: Boolean) = if (v) "ON" else "OFF"

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) "${h}j ${m}m ${s}d" else "${m}m ${s}d"
    }
}
