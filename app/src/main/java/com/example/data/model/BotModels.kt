package com.example.data.model

enum class BotDestination(val title: String, val subtitle: String) {
    DASHBOARD("Dashboard", "Ringkasan bot & telemetri real-time"),
    CONNECTION("Koneksi WA", "Pairing nomor telepon & sesi"),
    FEATURES("Pengaturan Fitur", "Sakelar modul utama bot"),
    STICKER("Sticker Engine", "Adaptive FPS & Sticker Lab WebP"),
    ANTI_DELETE("Anti-Delete", "Ghost Mode & pemulihan pesan"),
    VIEW_ONCE("ViewOnce", "Pengelolaan metadata sekali lihat"),
    DOWNLOADER("Downloader", "Platform, batas ukuran & provider"),
    GROUPS("Manajemen Grup", "Anti-link, anti-spam & moderasi"),
    AI("AI Assistant", "Gemini & provider kompatibel"),
    COMMANDS("Daftar Command", "Katalog perintah nyata & statistik"),
    LOGS("Activity Logs", "Log ter-sanitasi & riwayat job"),
    ADVANCED("Advanced", "Worker pool, cache & backup DB"),
    ABOUT("Tentang", "Arsitektur, risiko & kebijakan")
}

enum class ConnectionStatus(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting"),
    PAIRING("Pairing"),
    CONNECTED("Connected"),
    RECONNECTING("Reconnecting"),
    ERROR("Error");

    companion object {
        fun fromRaw(raw: String): ConnectionStatus =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DISCONNECTED
    }
}

enum class BackendMode(val label: String) {
    EMBEDDED("Embedded (Tanpa Termux)"),
    EXTERNAL("External (Termux / VPS)");

    companion object {
        fun fromRaw(raw: String): BackendMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: EMBEDDED
    }
}

enum class EmbeddedProcessStatus(val label: String) {
    STOPPED("STOPPED"),
    STARTING("STARTING"),
    RUNNING("RUNNING"),
    UNAVAILABLE("BINARY MISSING"),
    ERROR("ERROR")
}

data class BotSettings(
    // Core
    val botEnabled: Boolean = true,
    val backendMode: String = "EMBEDDED", // EMBEDDED, EXTERNAL
    val companionProfile: String = "SAFARI_MACOS", // SAFARI_MACOS, CHROME_ANDROID, WINDOWS, ANDROID, CHROME
    val allowSelfChatCommands: Boolean = true,
    val prefix: String = ".",
    val ownerNumber: String = "",
    val autoReconnect: Boolean = true,
    val commandRateLimitPerMin: Int = 20,
    // Feature master toggles
    val stickerEnabled: Boolean = true,
    val autoSticker: Boolean = false,
    val antiDeleteEnabled: Boolean = true,
    val antiEditEnabled: Boolean = true,
    val viewOnceEnabled: Boolean = true,
    val autoPeekViewOnce: Boolean = true,
    val downloaderEnabled: Boolean = true,
    val groupEnabled: Boolean = true,
    val aiEnabled: Boolean = true,
    // Sticker settings (FPS-adaptive WebP approaching ~1 MB + native Ogg/Opus)
    val stickerPackName: String = "NEXUS Bot",
    val stickerAuthor: String = "NEXUS MD",
    val stickerTargetKb: Int = 950,
    val stickerMaxKb: Int = 1024,
    val stickerMaxDurationSec: Int = 120,
    val stickerMaxFps: Int = 15,
    val stickerWebpQuality: Int = 72,
    val stickerIncludeAudioOpus: Boolean = true,
    val stickerOutputMode: String = "AUTO", // AUTO, MUTE, AUDIO, MP4, SPLIT, QUALITY
    val stickerAutoRetry: Boolean = true,
    // Anti-Delete & Anti-Edit settings
    val antiDeletePrivate: Boolean = true,
    val antiDeleteGroup: Boolean = true,
    val antiDeleteSaveMedia: Boolean = true,
    val antiDeleteTargetJid: String = "",
    val antiEditPrivate: Boolean = true,
    val antiEditGroup: Boolean = true,
    val antiEditNotify: Boolean = true,
    val antiEditTargetJid: String = "",
    val antiDeleteRetentionDays: Int = 7,
    val antiDeleteMaxStorageMb: Int = 250,
    // ViewOnce settings
    val viewOnceNotify: Boolean = true,
    val viewOnceSaveMedia: Boolean = true,
    val viewOnceMaxSizeMb: Int = 15,
    val viewOnceRetentionDays: Int = 3,
    val viewOnceTargetJid: String = "",
    // Downloader settings
    val downloaderMaxSizeMb: Int = 50,
    val downloaderTimeoutSec: Int = 45,
    val downloaderEndpointUrl: String = "",
    val dlYoutube: Boolean = true,
    val dlTiktok: Boolean = true,
    val dlInstagram: Boolean = true,
    val dlFacebook: Boolean = true,
    val dlTwitter: Boolean = true,
    val dlReddit: Boolean = true,
    val dlPinterest: Boolean = true,
    val dlDirectUrl: Boolean = true,
    // AI settings
    val aiProvider: String = "FIREBASE_AI", // FIREBASE_AI, OPENAI_COMPAT
    val aiModel: String = "gemini-4-hydrogen",
    val aiCustomBaseUrl: String = "https://api.openai.com/v1",
    val aiCustomModel: String = "gpt-4o-mini",
    val aiFallbackEnabled: Boolean = true,
    val aiMemoryMessages: Int = 10,
    val aiRateLimitPerMin: Int = 10,
    val aiTimeoutSec: Int = 60,
    // Advanced settings
    val commandWorkers: Int = 4,
    val mediaWorkers: Int = 2,
    val queueCapacity: Int = 128,
    val maxRetries: Int = 1,
    val logLevel: String = "INFO",
    val darkTheme: Boolean = true
)

data class WorkerTelemetry(
    val uptimeMs: Long = 0L,
    val usedRamMb: Long = 0L,
    val maxRamMb: Long = 0L,
    val cpuPercent: Float = 0f,
    val commandQueueDepth: Int = 0,
    val mediaQueueDepth: Int = 0,
    val activeCommandWorkers: Int = 0,
    val activeMediaWorkers: Int = 0,
    val commandWorkersTotal: Int = 4,
    val mediaWorkersTotal: Int = 2,
    val messagesProcessed: Long = 0L,
    val commandsSuccess: Long = 0L,
    val commandsError: Long = 0L,
    val cacheSizeBytes: Long = 0L
)

data class CommandDefinition(
    val name: String,
    val aliases: List<String> = emptyList(),
    val category: String,
    val description: String,
    val usage: String,
    val permission: String = "Semua", // Semua, Admin Grup, Owner
    val requiresBackend: Boolean = false,
    val requiresApiKey: Boolean = false
)

object CommandCatalog {
    val all: List<CommandDefinition> = listOf(
        // Core
        CommandDefinition("menu", listOf("help"), "Core", "Menampilkan daftar command aktif bot", ".menu"),
        CommandDefinition("ping", emptyList(), "Core", "Mengukur latensi respon event dispatcher", ".ping"),
        CommandDefinition("alive", listOf("status"), "Core", "Status koneksi, RAM, worker & antrean", ".status"),
        CommandDefinition("uptime", emptyList(), "Core", "Lama bot beroperasi sejak dijalankan", ".uptime"),
        CommandDefinition("settings", emptyList(), "Core", "Ringkasan konfigurasi aktif bot", ".settings"),
        CommandDefinition("owner", emptyList(), "Core", "Informasi pemilik bot terkonfigurasi", ".owner"),
        // Sticker
        CommandDefinition("sticker", listOf("s", "stiker", "stickers"), "Sticker", "Ubah foto/video/GIF jadi sticker WebP (Sound Sticker Ogg/Opus)", ".s [mute|audio|mp4|split|quality]"),
        CommandDefinition("toimg", emptyList(), "Sticker", "Konversi sticker WebP kembali ke PNG", ".toimg (reply sticker)"),
        CommandDefinition("tovideo", listOf("tovid"), "Sticker", "Konversi animated sticker ke MP4", ".tovideo (reply sticker)"),
        CommandDefinition("take", listOf("steal"), "Sticker", "Ubah metadata pack & author sticker", ".take Pack|Author"),
        CommandDefinition("scrop", emptyList(), "Sticker", "Sticker crop 1:1 penuh tanpa margin", ".scrop"),
        CommandDefinition("circle", emptyList(), "Sticker", "Sticker bentuk lingkaran transparan", ".circle"),
        CommandDefinition("ttp", listOf("attp"), "Sticker", "Buat sticker teks tajam dengan outline", ".ttp Halo Dunia"),
        CommandDefinition("meme", emptyList(), "Sticker", "Tambahkan teks atas|bawah ke foto jadi sticker", ".meme Atas|Bawah"),
        // Privacy / Recovery
        CommandDefinition("ghost", emptyList(), "Anti-Delete", "Lihat pesan terhapus terakhir (WIB) atau atur Anti-Delete / Anti-Edit", ".ghost [on|off|edit on|off]", requiresBackend = true),
        CommandDefinition("antiedit", listOf("editlog", "lastedited"), "Anti-Edit", "Pantau revisi pesan diedit (Asli, Sebelumnya, Baru) & atur on|off", ".antiedit | .antiedit on|off", requiresBackend = true),
        CommandDefinition("peek", listOf("vv", "viewonce"), "ViewOnce", "Peek pesan/ViewOnce, pencarian cache, riwayat & kontrol auto", ".peek [help|status|id|from|search|chat|deleted|viewonce|last|auto on|off|dest owner|same|both]", requiresBackend = true),
        CommandDefinition("logging", emptyList(), "Anti-Delete", "Atur filter log Anti-Delete (semua, mati, atau hanya chat tertentu)", ".logging [on|off|only <here|jid>|ignore <here|jid>|clear]", requiresBackend = true),
        CommandDefinition("lurk", emptyList(), "Anti-Delete", "Ringkasan statistik pesan terhapus & diedit", ".lurk"),
        // Downloader
        CommandDefinition("dl", emptyList(), "Downloader", "Deteksi otomatis platform & unduh URL media", ".dl <url>"),
        CommandDefinition("play", listOf("yt", "yta"), "Downloader", "Unduh audio YouTube via provider legal", ".yta <url>", requiresBackend = true),
        CommandDefinition("ytv", emptyList(), "Downloader", "Unduh video YouTube via provider legal", ".ytv <url>", requiresBackend = true),
        CommandDefinition("tiktok", emptyList(), "Downloader", "Unduh media TikTok via provider legal", ".tiktok <url>", requiresBackend = true),
        CommandDefinition("instagram", emptyList(), "Downloader", "Unduh media Instagram publik via provider", ".instagram <url>", requiresBackend = true),
        CommandDefinition("facebook", emptyList(), "Downloader", "Unduh media Facebook publik via provider", ".facebook <url>", requiresBackend = true),
        CommandDefinition("twitter", emptyList(), "Downloader", "Unduh media X/Twitter publik via provider", ".twitter <url>", requiresBackend = true),
        CommandDefinition("reddit", emptyList(), "Downloader", "Unduh media Reddit publik via provider", ".reddit <url>", requiresBackend = true),
        CommandDefinition("pinterest", emptyList(), "Downloader", "Unduh media Pinterest publik via provider", ".pinterest <url>", requiresBackend = true),
        // AI
        CommandDefinition("ai", listOf("gemini", "chat"), "AI", "Tanya Gemini (Firebase AI Logic, tanpa API key) dengan memori", ".ai <pertanyaan>"),
        CommandDefinition("resetai", emptyList(), "AI", "Reset memori percakapan AI di chat ini", ".resetai"),
        CommandDefinition("tr", listOf("translate"), "AI", "Terjemahkan teks ke bahasa target via Gemini", ".tr id <teks>"),
        CommandDefinition("ocr", emptyList(), "AI", "Ekstraksi teks gambar (memerlukan input media/backend)", ".ocr (reply gambar)", requiresBackend = true),
        // Utility
        CommandDefinition("tts", emptyList(), "Utility", "Sintesis teks ke suara via Android/backend", ".tts <teks>", requiresBackend = true),
        CommandDefinition("pdf", emptyList(), "Utility", "Gabungkan gambar menjadi dokumen PDF", ".pdf (reply gambar)"),
        CommandDefinition("qr", emptyList(), "Utility", "Buat kode QR dari teks/tautan", ".qr <teks>"),
        CommandDefinition("barcode", emptyList(), "Utility", "Buat barcode dari angka/kode", ".barcode <kode>"),
        // Group Management
        CommandDefinition("group", emptyList(), "Group", "Info aturan aktif di grup ini", ".group", permission = "Semua", requiresBackend = true),
        CommandDefinition("tagall", emptyList(), "Group", "Mention semua anggota grup", ".tagall <pesan>", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("hidetag", emptyList(), "Group", "Kirim pengumuman ke semua anggota tersembunyi", ".hidetag <pesan>", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("welcome", emptyList(), "Group", "Aktifkan/atur pesan selamat datang", ".welcome on|off <teks>", permission = "Admin Grup"),
        CommandDefinition("goodbye", emptyList(), "Group", "Aktifkan/atur pesan perpisahan", ".goodbye on|off <teks>", permission = "Admin Grup"),
        CommandDefinition("antilink", emptyList(), "Group", "Blokir pesan tautan di grup", ".antilink on|off", permission = "Admin Grup"),
        CommandDefinition("antispam", emptyList(), "Group", "Deteksi & cegah spam pesan beruntun", ".antispam on|off", permission = "Admin Grup"),
        CommandDefinition("mute", emptyList(), "Group", "Bisukan anggota sementara", ".mute @user", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("unmute", emptyList(), "Group", "Buka bisu anggota", ".unmute @user", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("kick", emptyList(), "Group", "Keluarkan anggota dari grup", ".kick @user", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("add", emptyList(), "Group", "Tambah nomor ke dalam grup", ".add 628xxx", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("promote", emptyList(), "Group", "Jadikan anggota sebagai admin grup", ".promote @user", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("demote", emptyList(), "Group", "Turunkan jabatan admin grup", ".demote @user", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("open", emptyList(), "Group", "Buka chat grup untuk semua anggota", ".open", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("close", emptyList(), "Group", "Tutup chat grup (hanya admin)", ".close", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("setname", emptyList(), "Group", "Ubah nama grup", ".setname <nama>", permission = "Admin Grup", requiresBackend = true),
        CommandDefinition("setdesc", emptyList(), "Group", "Ubah deskripsi grup", ".setdesc <deskripsi>", permission = "Admin Grup", requiresBackend = true)
    )

    fun resolve(trigger: String): CommandDefinition? {
        val lower = trigger.lowercase()
        return all.firstOrNull { it.name == lower || lower in it.aliases }
    }
}

data class VideoMetadata(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int,
    val fps: Float,
    val bitrateBps: Long,
    val hasAudio: Boolean,
    val fileSizeBytes: Long
)

data class AdaptiveFpsPlan(
    val targetFps: Int,
    val targetWidth: Int,
    val targetHeight: Int,
    val quality: Int,
    val trimDurationMs: Long,
    val estimatedBytes: Long,
    val maxBytes: Long,
    val rationale: String
)

data class StickerJobResult(
    val success: Boolean,
    val webpPath: String? = null,
    val webpSizeBytes: Long = 0L,
    val mp4Path: String? = null,
    val mp4SizeBytes: Long = 0L,
    val audioPath: String? = null,
    val audioMimeType: String? = null,
    val audioSizeBytes: Long = 0L,
    val audioDurationSec: Int = 0,
    val soundSha256: String? = null,
    val emoji: String = "🔊",
    val isPtt: Boolean = false,
    val frameCount: Int = 0,
    val appliedFps: Int = 0,
    val appliedDimension: Int = 512,
    val appliedQuality: Int = 80,
    val durationMs: Long = 0L,
    val isAnimated: Boolean = false,
    val hasAudio: Boolean = false,
    val validWebpHeader: Boolean = false,
    val retriedWithLighterParams: Boolean = false,
    val warning: String? = null,
    val error: String? = null
)
