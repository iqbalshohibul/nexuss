package com.example.ui

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.NexusApp
import com.example.data.local.*
import com.example.data.model.*
import com.example.engine.core.IncomingWaEvent
import com.example.security.SecureKeyStore
import com.example.security.SecurityUtils
import com.example.security.getAppCheckDebugToken
import com.example.security.getAppCheckModeSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class ActionBanner(
    val text: String,
    val isError: Boolean = false
)

class NexusViewModel(app: Application) : AndroidViewModel(app) {
    private val container = (app as NexusApp).container
    private val repo = container.repository
    private val backend = container.backendClient
    private val embedded = container.embeddedBackendManager
    private val dispatcher = container.dispatcher
    private val stickerEngine = container.stickerEngine
    private val mediaEngine = container.mediaEngine
    private val aiEngine = container.aiEngine
    private val downloaderEngine = container.downloaderEngine
    private val viewOnceEngine = container.viewOnceEngine
    private val commandRouter = container.commandRouter

    val settings: StateFlow<BotSettings> = repo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BotSettings())

    val session: StateFlow<WhatsAppSessionEntity> = repo.sessionFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), WhatsAppSessionEntity())

    val connectionStatus: StateFlow<ConnectionStatus> = backend.status
    val pairingCode: StateFlow<String> = backend.pairingCode
    val connectedJid: StateFlow<String> = backend.connectedJid
    val selfJid: StateFlow<String> = backend.selfJid
    val lastConnectionError: StateFlow<String?> = backend.lastError

    val embeddedStatus: StateFlow<EmbeddedProcessStatus> = embedded.status
    val embeddedError: StateFlow<String?> = embedded.lastError
    val embeddedRestartCount: StateFlow<Int> = embedded.restartCount
    val goMemLimitMb: StateFlow<Int> = embedded.goMemLimitMb
    fun isEmbeddedBinaryBundled(): Boolean = embedded.isBinaryBundled()

    val telemetry: StateFlow<WorkerTelemetry> = dispatcher.telemetry
    val totalMessagesCount: StateFlow<Int> = repo.totalMessagesCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val deletedMessagesCount: StateFlow<Int> = repo.deletedMessagesCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val editedMessagesCount: StateFlow<Int> = repo.editedMessagesCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)
    val totalCommandSuccess: StateFlow<Long> = repo.totalCommandSuccessFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)
    val totalCommandError: StateFlow<Long> = repo.totalCommandErrorFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val deletedMessages: StateFlow<List<MessageRecordEntity>> = repo.deletedMessagesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val editedMessages: StateFlow<List<MessageRecordEntity>> = repo.editedMessagesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val antiDeleteFilters: StateFlow<List<AntiDeleteFilterEntity>> = repo.antiDeleteFiltersFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val viewOnceRecords: StateFlow<List<ViewOnceRecordEntity>> = repo.viewOnceFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val commandStats: StateFlow<List<CommandStatEntity>> = repo.commandStatsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recentJobs: StateFlow<List<JobHistoryEntity>> = repo.recentJobsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val recentLogs: StateFlow<List<ActivityLogEntity>> = repo.recentLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val groupRules: StateFlow<List<GroupRuleEntity>> = repo.groupRulesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _banner = MutableStateFlow<ActionBanner?>(null)
    val banner: StateFlow<ActionBanner?> = _banner.asStateFlow()

    private val _isPairingLoading = MutableStateFlow(false)
    val isPairingLoading: StateFlow<Boolean> = _isPairingLoading.asStateFlow()

    private val _stickerBusy = MutableStateFlow(false)
    val stickerBusy: StateFlow<Boolean> = _stickerBusy.asStateFlow()

    private val _stickerSending = MutableStateFlow(false)
    val stickerSending: StateFlow<Boolean> = _stickerSending.asStateFlow()

    private val _stickerResult = MutableStateFlow<StickerJobResult?>(null)
    val stickerResult: StateFlow<StickerJobResult?> = _stickerResult.asStateFlow()

    private val _customAudioUri = MutableStateFlow<Uri?>(null)
    val customAudioUri: StateFlow<Uri?> = _customAudioUri.asStateFlow()

    private val _customAudioLabel = MutableStateFlow("")
    val customAudioLabel: StateFlow<String> = _customAudioLabel.asStateFlow()

    private val _selectedStickerEmoji = MutableStateFlow("🔊")
    val selectedStickerEmoji: StateFlow<String> = _selectedStickerEmoji.asStateFlow()

    private val _videoPresets = MutableStateFlow<List<com.example.engine.media.AdaptiveFpsController.StickerPresetOption>>(emptyList())
    val videoPresets: StateFlow<List<com.example.engine.media.AdaptiveFpsController.StickerPresetOption>> = _videoPresets.asStateFlow()

    private val _selectedPresetId = MutableStateFlow<String?>(null)
    val selectedPresetId: StateFlow<String?> = _selectedPresetId.asStateFlow()

    private var lastPickedVideoUri: Uri? = null

    private val _aiBusy = MutableStateFlow(false)
    val aiBusy: StateFlow<Boolean> = _aiBusy.asStateFlow()

    private val _aiResponse = MutableStateFlow<String?>(null)
    val aiResponse: StateFlow<String?> = _aiResponse.asStateFlow()

    private val _downloadBusy = MutableStateFlow(false)
    val downloadBusy: StateFlow<Boolean> = _downloadBusy.asStateFlow()

    private val _downloadProgress = MutableStateFlow(0f)
    val downloadProgress: StateFlow<Float> = _downloadProgress.asStateFlow()

    private val _downloadResult = MutableStateFlow<String?>(null)
    val downloadResult: StateFlow<String?> = _downloadResult.asStateFlow()

    private val _consoleOutput = MutableStateFlow<String?>(null)
    val consoleOutput: StateFlow<String?> = _consoleOutput.asStateFlow()

    private val _hasGeminiKey = MutableStateFlow(repo.secureStore.hasSecret(SecureKeyStore.KEY_GEMINI_API))
    val hasGeminiKey: StateFlow<Boolean> = _hasGeminiKey.asStateFlow()

    private val _hasCustomAiKey = MutableStateFlow(repo.secureStore.hasSecret(SecureKeyStore.KEY_CUSTOM_AI_API))
    val hasCustomAiKey: StateFlow<Boolean> = _hasCustomAiKey.asStateFlow()

    private val _hasBackendToken = MutableStateFlow(repo.secureStore.hasSecret(SecureKeyStore.KEY_BACKEND_TOKEN))
    val hasBackendToken: StateFlow<Boolean> = _hasBackendToken.asStateFlow()

    fun dismissBanner() {
        _banner.value = null
    }

    fun getAppCheckMode(): String = getAppCheckModeSummary(getApplication())

    fun getCurrentAppCheckDebugToken(): String? = getAppCheckDebugToken(getApplication())

    fun getDeviceHeadroomSummary(): String {
        val rt = Runtime.getRuntime()
        val maxHeapMb = rt.maxMemory() / (1024L * 1024L)
        val cores = rt.availableProcessors()
        val totalDeviceRamMb = try {
            val am = getApplication<Application>().getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            info.totalMem / (1024L * 1024L)
        } catch (_: Exception) {
            0L
        }
        return "Heap APK: ${maxHeapMb} MB (largeHeap ON) • RAM HP: ${totalDeviceRamMb} MB • CPU: $cores core • Go GOMEMLIMIT: ${goMemLimitMb.value} MiB"
    }

    fun updateSetting(key: String, value: Any) {
        viewModelScope.launch {
            repo.updateSetting(key, value.toString())
            if (backend.status.value == ConnectionStatus.CONNECTED) {
                backend.syncConfigToBackend()
            }
        }
    }

    fun setBackendMode(mode: BackendMode) {
        viewModelScope.launch {
            repo.updateSetting("backendMode", mode.name)
            if (mode == BackendMode.EMBEDDED) {
                repo.updateSession(backendUrl = embedded.getLocalBaseUrl())
                embedded.start()
                _banner.value = ActionBanner("Mode Embedded aktif (tanpa Termux).")
            } else {
                embedded.stop()
                _banner.value = ActionBanner("Mode External aktif (Termux / VPS).")
            }
        }
    }

    fun startEmbeddedBackend() {
        embedded.start()
    }

    fun stopEmbeddedBackend() {
        embedded.stop()
        _banner.value = ActionBanner("Embedded backend dihentikan.")
    }

    fun checkBackendHealth(overrideUrl: String? = null) {
        viewModelScope.launch {
            val res = backend.healthCheck(overrideUrl)
            _banner.value = ActionBanner("Health check: ${res.message}", isError = !res.ok)
        }
    }

    fun requestPairing(phone: String, backendUrl: String) {
        viewModelScope.launch {
            _isPairingLoading.value = true
            try {
                val mode = BackendMode.fromRaw(repo.getSettings().backendMode)
                if (mode == BackendMode.EMBEDDED && embedded.status.value == EmbeddedProcessStatus.STOPPED) {
                    embedded.start()
                }
                val res = backend.requestPhonePairing(phone, backendUrl)
                _banner.value = ActionBanner(res.message, isError = !res.ok)
            } finally {
                _isPairingLoading.value = false
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            val res = backend.disconnect()
            if (BackendMode.fromRaw(repo.getSettings().backendMode) == BackendMode.EMBEDDED) {
                embedded.stop()
            }
            _banner.value = ActionBanner(res.message, isError = !res.ok)
        }
    }

    fun logoutSession() {
        viewModelScope.launch {
            val res = backend.logoutSession()
            _banner.value = ActionBanner(res.message, isError = !res.ok)
        }
    }

    fun setCompanionProfile(profile: String) {
        val normalized = com.example.data.repository.NexusRepository.normalizeCompanionProfile(profile)
        viewModelScope.launch {
            repo.updateSetting("companionProfile", normalized)
            if (backend.status.value == ConnectionStatus.CONNECTED) {
                backend.syncConfigToBackend()
                _banner.value = ActionBanner("Profil diatur ke $normalized. Gunakan 'Reset Sesi' lalu pairing ulang agar efektif untuk ViewOnce.")
            } else {
                _banner.value = ActionBanner("Profil Companion diatur ke $normalized.")
            }
        }
    }

    fun reconnect() {
        viewModelScope.launch {
            if (BackendMode.fromRaw(repo.getSettings().backendMode) == BackendMode.EMBEDDED &&
                embedded.status.value != EmbeddedProcessStatus.RUNNING
            ) {
                embedded.start()
            }
            val res = backend.reconnect()
            _banner.value = ActionBanner(res.message, isError = !res.ok)
        }
    }

    fun saveBackendToken(token: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.secureStore.putSecret(SecureKeyStore.KEY_BACKEND_TOKEN, token.trim())
            _hasBackendToken.value = repo.secureStore.hasSecret(SecureKeyStore.KEY_BACKEND_TOKEN)
            repo.log("SECURITY", "Vault", "Token backend diperbarui (terenkripsi AES-256-GCM).")
            _banner.value = ActionBanner("Token backend disimpan terenkripsi.")
        }
    }

    fun saveBackendUrl(url: String) {
        viewModelScope.launch {
            repo.updateSession(backendUrl = url.trim())
            _banner.value = ActionBanner("URL backend disimpan.")
        }
    }

    fun saveGeminiKey(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.secureStore.putSecret(SecureKeyStore.KEY_GEMINI_API, key.trim())
            _hasGeminiKey.value = repo.secureStore.hasSecret(SecureKeyStore.KEY_GEMINI_API)
            repo.log("SECURITY", "Vault", if (key.isBlank()) "Gemini API Key dihapus." else "Gemini API Key disimpan terenkripsi.")
            _banner.value = ActionBanner(
                if (key.isBlank()) "Gemini API Key dihapus." else "Gemini API Key disimpan terenkripsi di Keystore."
            )
        }
    }

    fun saveCustomAiKey(key: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.secureStore.putSecret(SecureKeyStore.KEY_CUSTOM_AI_API, key.trim())
            _hasCustomAiKey.value = repo.secureStore.hasSecret(SecureKeyStore.KEY_CUSTOM_AI_API)
            repo.log("SECURITY", "Vault", "Custom AI API Key diperbarui (terenkripsi).")
            _banner.value = ActionBanner("Custom AI API Key disimpan terenkripsi di Keystore.")
        }
    }

    fun setCustomAudioUri(uri: Uri?) {
        _customAudioUri.value = uri
        if (uri == null) {
            _customAudioLabel.value = ""
            return
        }
        val name = uri.lastPathSegment?.substringAfterLast('/')?.take(36).orEmpty().ifBlank { "audio_terpilih" }
        _customAudioLabel.value = name
        _banner.value = ActionBanner("Audio tambahan dipilih: $name (Ogg/Opus saat proses stiker).")
    }

    fun setStickerEmoji(emoji: String) {
        if (emoji.isNotBlank()) _selectedStickerEmoji.value = emoji.trim()
    }

    fun reencodeVideoWithPreset(presetId: String, mode: String) {
        val uri = lastPickedVideoUri ?: return
        _selectedPresetId.value = presetId
        val preset = _videoPresets.value.firstOrNull { it.id == presetId }
        processVideoUriToSticker(uri, mode = mode, presetOverride = preset)
    }

    // Real Sticker Lab processing via Android Photo Picker + optional custom audio
    fun processImageUriToSticker(uri: Uri, circleCrop: Boolean = false) {
        viewModelScope.launch {
            _stickerBusy.value = true
            _stickerResult.value = null
            var tempInput: File? = null
            var tempAudio: File? = null
            try {
                tempInput = mediaEngine.copyUriToTemp(uri, "src_img", "jpg")
                tempAudio = _customAudioUri.value?.let { aUri ->
                    mediaEngine.copyUriToTemp(aUri, "src_aud", "bin")
                }
                val res = stickerEngine.createStaticSticker(
                    imageFile = tempInput,
                    circleCrop = circleCrop,
                    customAudioFile = tempAudio,
                    emoji = _selectedStickerEmoji.value
                )
                _stickerResult.value = res
                _banner.value = if (res.success) {
                    val audTag = if (res.soundSha256 != null) " + Sound OGG (${res.audioSizeBytes / 1024} KB)" else ""
                    ActionBanner("Static WebP siap: ${res.webpSizeBytes / 1024} KB$audTag")
                } else {
                    ActionBanner(res.error ?: "Gagal membuat sticker.", isError = true)
                }
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal memproses gambar: ${e.message}", isError = true)
            } finally {
                tempInput?.delete()
                tempAudio?.delete()
                _stickerBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun processVideoUriToSticker(
        uri: Uri,
        mode: String,
        presetOverride: com.example.engine.media.AdaptiveFpsController.StickerPresetOption? = null
    ) {
        lastPickedVideoUri = uri
        viewModelScope.launch {
            _stickerBusy.value = true
            _stickerResult.value = null
            var tempInput: File? = null
            var tempAudio: File? = null
            try {
                val s = repo.getSettings()
                tempInput = mediaEngine.copyUriToTemp(uri, "src_vid", "mp4")
                val meta = mediaEngine.readVideoMetadata(tempInput)
                val matrix = com.example.engine.media.AdaptiveFpsController.buildOptionsMatrix(
                    meta = meta,
                    maxDurationSec = s.stickerMaxDurationSec.coerceIn(2, 120),
                    initialQuality = s.stickerWebpQuality,
                    reservedAudioBytes = if (meta.hasAudio) 220_000L else 0L
                )
                _videoPresets.value = matrix
                if (presetOverride != null) {
                    _selectedPresetId.value = presetOverride.id
                }
                tempAudio = _customAudioUri.value?.let { aUri ->
                    mediaEngine.copyUriToTemp(aUri, "src_aud", "bin")
                }
                val res = stickerEngine.createAnimatedStickerFromVideo(
                    videoFile = tempInput,
                    mode = mode,
                    customAudioFile = tempAudio,
                    overridePreset = presetOverride,
                    emoji = _selectedStickerEmoji.value
                )
                _stickerResult.value = res
                _banner.value = if (res.success) {
                    val totalKb = (res.webpSizeBytes + res.audioSizeBytes) / 1024
                    val audTag = if (res.soundSha256 != null) " + OGG ${res.audioSizeBytes / 1024}KB = Total ${totalKb}KB" else ""
                    ActionBanner("Selesai: ${res.webpSizeBytes / 1024} KB$audTag (${res.durationMs / 1000}s, ${res.frameCount}f)")
                } else {
                    ActionBanner(res.error ?: "Gagal encoding animated WebP.", isError = true)
                }
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal memproses video: ${e.message}", isError = true)
            } finally {
                tempInput?.delete()
                tempAudio?.delete()
                _stickerBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun generateTextSticker(text: String) {
        viewModelScope.launch {
            _stickerBusy.value = true
            _stickerResult.value = null
            try {
                val res = stickerEngine.createTextSticker(text)
                _stickerResult.value = res
                _banner.value = if (res.success) {
                    ActionBanner("Sticker teks dibuat: ${res.webpSizeBytes / 1024} KB WebP")
                } else {
                    ActionBanner(res.error ?: "Gagal membuat sticker teks.", isError = true)
                }
            } finally {
                _stickerBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun sendStickerToWhatsApp(
        result: StickerJobResult,
        targetRaw: String,
        includeAudio: Boolean = true,
        nativeSoundSticker: Boolean = true
    ) {
        val path = result.webpPath ?: run {
            _banner.value = ActionBanner("File stiker WebP belum tersedia.", isError = true)
            return
        }
        viewModelScope.launch {
            _stickerSending.value = true
            try {
                val target = if (targetRaw.isBlank() || targetRaw.equals("self", ignoreCase = true)) {
                    backend.resolveSelfJid().ifBlank { "self" }
                } else {
                    targetRaw.trim()
                }
                val audioFile = result.audioPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
                val isOgg = result.audioMimeType?.contains("ogg", ignoreCase = true) == true
                val sendAsNativeSound = includeAudio && nativeSoundSticker && audioFile != null && isOgg

                val res = if (sendAsNativeSound) {
                    backend.sendStickerFile(
                        chatJid = target,
                        webpFile = File(path),
                        isAnimated = result.isAnimated,
                        audioFile = audioFile,
                        audioSeconds = result.audioDurationSec.coerceIn(1, 120),
                        emoji = result.emoji
                    )
                } else {
                    backend.sendStickerFile(target, File(path), isAnimated = result.isAnimated)
                }
                if (!res.ok) {
                    repo.log("ERROR", "StickerLab", "Gagal kirim stiker ke $target: ${res.message}")
                    _banner.value = ActionBanner("Gagal kirim stiker: ${res.message}", isError = true)
                    return@launch
                }

                var audioNote = if (sendAsNativeSound) " (Sound Sticker OGG ${audioFile!!.length() / 1024}KB)" else ""
                if (includeAudio && !sendAsNativeSound && audioFile != null) {
                    val mime = result.audioMimeType ?: if (audioFile.extension == "ogg") "audio/ogg; codecs=opus" else "audio/mp4"
                    val audRes = backend.sendMediaFile(
                        chatJid = target,
                        file = audioFile,
                        mimeType = mime,
                        caption = "",
                        fileName = "sticker_audio.${audioFile.extension}",
                        isPtt = result.isPtt
                    )
                    audioNote = if (audRes.ok) " + Audio (${audioFile.extension.uppercase()})" else " (audio gagal: ${audRes.message})"
                }

                repo.log("INFO", "StickerLab", "Stiker dikirim ke $target (${result.webpSizeBytes / 1024} KB$audioNote).")
                _banner.value = ActionBanner("Stiker$audioNote berhasil dikirim ke ${if (target == "self") "WA Tertaut" else target}!")
            } finally {
                _stickerSending.value = false
            }
        }
    }

    fun sendMp4ToWhatsApp(result: StickerJobResult, targetRaw: String) {
        val path = result.mp4Path ?: return
        viewModelScope.launch {
            _stickerSending.value = true
            try {
                val target = if (targetRaw.isBlank() || targetRaw.equals("self", ignoreCase = true)) {
                    backend.resolveSelfJid().ifBlank { "self" }
                } else {
                    targetRaw.trim()
                }
                val res = backend.sendMediaFile(
                    chatJid = target,
                    file = File(path),
                    mimeType = "video/mp4",
                    caption = "Video MP4 bersuara dari Sticker Lab",
                    fileName = "nexus_sticker_audio.mp4"
                )
                _banner.value = if (res.ok) {
                    ActionBanner("MP4 bersuara dikirim ke $target!")
                } else {
                    ActionBanner("Gagal kirim MP4: ${res.message}", isError = true)
                }
            } finally {
                _stickerSending.value = false
            }
        }
    }

    fun shareMediaFile(context: Context, filePath: String, mimeType: String, targetPackage: String? = null) {
        try {
            val file = File(filePath)
            if (!file.exists()) {
                _banner.value = ActionBanner("File tidak ditemukan untuk dibagikan.", isError = true)
                return
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (!targetPackage.isNullOrBlank()) {
                    setPackage(targetPackage)
                }
            }
            context.startActivity(Intent.createChooser(intent, "Bagikan / Export Stiker"))
        } catch (e: Exception) {
            _banner.value = ActionBanner("Gagal membagikan file: ${e.message}", isError = true)
        }
    }

    // Diagnostic Log Export (Download via SAF & Share via FileProvider) - WIB (UTC+7)
    private fun buildDiagnosticLogReport(errorsOnly: Boolean): String {
        val logs = recentLogs.value.let { list ->
            if (errorsOnly) list.filter { it.level == "ERROR" || it.level == "WARN" } else list
        }
        val t = telemetry.value
        return buildString {
            append("=== NEXUS WHATSAPP BOT DIAGNOSTIC LOG ===\n")
            append("Generated: ${WibTime.formatFullDateTime()}\n")
            append("Filter: ${if (errorsOnly) "ERROR & WARN" else "SEMUA LOG"}\n")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT})\n")
            append("${getDeviceHeadroomSummary()}\n")
            append("WA Status: ${connectionStatus.value.label}\n")
            append("Self JID: ${SecurityUtils.sanitizeLog(backend.resolveSelfJid())}\n")
            append("Embedded Backend: ${embeddedStatus.value.label} (restarts=${embeddedRestartCount.value})\n")
            append("RAM App: ${t.usedRamMb}/${t.maxRamMb} MB | CPU: ${"%.1f".format(t.cpuPercent)}% | Cache: ${t.cacheSizeBytes / 1024} KB\n")
            append("App Check: ${getAppCheckMode()}\n")
            append("Gemini Key Tersimpan: ${if (hasGeminiKey.value) "YA" else "TIDAK"}\n")
            append("Total Entry Log: ${logs.size}\n")
            append("-----------------------------------------\n\n")
            if (logs.isEmpty()) {
                append("(Tidak ada log yang cocok dengan filter ini)\n")
            } else {
                logs.forEach { log ->
                    append("[${WibTime.formatFullDateTime(log.timestamp)}] [${log.level}] [${log.module}] ${log.message}\n")
                }
            }
        }
    }

    fun saveLogsToUri(uri: Uri, errorsOnly: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val report = buildDiagnosticLogReport(errorsOnly)
                val app = getApplication<Application>()
                app.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(report.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("Tidak dapat membuka tujuan file.")
                _banner.value = ActionBanner(
                    if (errorsOnly) "Log error berhasil disimpan (.txt)." else "Semua log berhasil disimpan (.txt)."
                )
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal menyimpan log: ${e.message}", isError = true)
            }
        }
    }

    fun shareLogsFile(context: Context, errorsOnly: Boolean) {
        viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val dir = File(context.filesDir, "exports").apply { mkdirs() }
                    val tag = if (errorsOnly) "error_log" else "full_log"
                    val out = File(dir, "nexus_${tag}_${System.currentTimeMillis()}.txt")
                    out.writeText(buildDiagnosticLogReport(errorsOnly))
                    out
                }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "NEXUS Bot Diagnostic Log")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Kirim Log Diagnostik"))
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal membagikan log: ${e.message}", isError = true)
            }
        }
    }

    fun testAiPrompt(prompt: String) {
        viewModelScope.launch {
            _aiBusy.value = true
            _aiResponse.value = "Menghubungkan ke Gemini..."
            try {
                val res = aiEngine.ask(
                    chatJid = "local_console",
                    userPrompt = prompt,
                    onStreamChunk = { partial ->
                        _aiResponse.value = partial
                    }
                )
                _aiResponse.value = if (res.success) {
                    "[${res.providerUsed} • ${res.modelUsed} • ${res.latencyMs}ms]\n${res.text}"
                } else {
                    "Gagal: ${res.text}"
                }
            } finally {
                _aiBusy.value = false
            }
        }
    }

    fun resetAiMemory() {
        viewModelScope.launch {
            aiEngine.resetMemory("local_console")
            _aiResponse.value = null
            _banner.value = ActionBanner("Memori percakapan AI direset.")
        }
    }

    fun testDownloadUrl(url: String, audioOnly: Boolean = false) {
        viewModelScope.launch {
            _downloadBusy.value = true
            _downloadProgress.value = 0f
            try {
                val out = downloaderEngine.download(url, audioOnly = audioOnly) { progress ->
                    _downloadProgress.value = progress
                }
                _downloadResult.value = "[${out.platform}] ${out.message}"
                _banner.value = ActionBanner(out.message, isError = !out.success)
            } finally {
                _downloadBusy.value = false
                dispatcher.refreshTelemetry()
            }
        }
    }

    fun runConsoleCommand(raw: String) {
        viewModelScope.launch {
            val res = commandRouter.routeCommand(
                IncomingWaEvent(
                    type = "message",
                    messageId = "console_${System.currentTimeMillis()}",
                    chatJid = "local_console",
                    senderJid = "owner_console",
                    senderName = "Owner",
                    text = raw.trim(),
                    isSenderAdmin = true,
                    isFromBotAdmin = false
                ),
                raw.trim()
            )
            _consoleOutput.value = "[.${res.command} • ${res.latencyMs}ms • ${if (res.success) "OK" else "ERR"}]\n${res.replyText}"
        }
    }

    fun addAntiDeleteFilter(jid: String, name: String, mode: String) {
        viewModelScope.launch {
            if (jid.isBlank()) return@launch
            repo.saveAntiDeleteFilter(AntiDeleteFilterEntity(jid.trim(), name.ifBlank { jid.trim() }, mode))
            _banner.value = ActionBanner("Filter Anti-Delete ditambahkan.")
        }
    }

    fun removeAntiDeleteFilter(jid: String) {
        viewModelScope.launch { repo.deleteAntiDeleteFilter(jid) }
    }

    fun clearDeletedMessages() {
        viewModelScope.launch {
            repo.clearDeletedMessages()
            _banner.value = ActionBanner("Riwayat pesan terhapus dibersihkan.")
        }
    }

    fun fetchViewOnceFromBackendCache(record: ViewOnceRecordEntity) {
        viewModelScope.launch {
            val (ok, msg) = viewOnceEngine.fetchFromBackendCache(record)
            _banner.value = ActionBanner(msg, isError = !ok)
        }
    }

    fun sendViewOnceToWhatsApp(record: ViewOnceRecordEntity, targetRaw: String = "self") {
        viewModelScope.launch {
            var activePath = record.localPath
            var activeMime = record.mimeType
            if (activePath.isNullOrBlank() || !File(activePath).exists()) {
                val (ok, msg) = viewOnceEngine.fetchFromBackendCache(record)
                if (!ok) {
                    _banner.value = ActionBanner(msg, isError = true)
                    return@launch
                }
                val updated = viewOnceRecords.value.firstOrNull { it.messageId == record.messageId }
                activePath = updated?.localPath
                activeMime = updated?.mimeType ?: activeMime
            }
            val file = activePath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
            if (file == null) {
                _banner.value = ActionBanner("Media ViewOnce tidak ditemukan di cache lokal maupun backend.", isError = true)
                return@launch
            }
            val target = if (targetRaw.isBlank() || targetRaw.equals("self", ignoreCase = true)) {
                backend.resolveSelfJid().ifBlank { "self" }
            } else {
                targetRaw.trim()
            }
            val mime = activeMime.ifBlank {
                when (record.mediaType.uppercase()) {
                    "VIDEO" -> "video/mp4"
                    "AUDIO" -> "audio/ogg; codecs=opus"
                    "STICKER" -> "image/webp"
                    else -> "image/jpeg"
                }
            }
            val caption = "[VIEWONCE • CACHE]\nPengirim: ${record.senderName}\nTipe: ${record.mediaType}\nWaktu: ${WibTime.formatDateTime(record.timestamp)}"
            val res = backend.sendMediaFile(
                chatJid = target,
                file = file,
                mimeType = mime,
                caption = caption,
                fileName = file.name
            )
            _banner.value = if (res.ok) {
                ActionBanner("Media ViewOnce berhasil dikirim ke WA (${if (target == "self") "Tertaut" else target}).")
            } else {
                ActionBanner("Gagal mengirim ViewOnce: ${res.message}", isError = true)
            }
        }
    }

    fun clearViewOnceRecords() {
        viewModelScope.launch {
            repo.clearViewOnceRecords()
            _banner.value = ActionBanner("Log ViewOnce dibersihkan.")
        }
    }

    fun saveGroupRule(rule: GroupRuleEntity) {
        viewModelScope.launch {
            repo.saveGroupRule(rule)
            _banner.value = ActionBanner("Aturan grup '${rule.groupName}' disimpan.")
        }
    }

    fun deleteGroupRule(groupJid: String) {
        viewModelScope.launch { repo.deleteGroupRule(groupJid) }
    }

    fun clearLogs() {
        viewModelScope.launch {
            repo.clearLogs()
            _banner.value = ActionBanner("Log aktivitas dibersihkan.")
        }
    }

    fun clearJobs() {
        viewModelScope.launch {
            repo.clearJobs()
            _banner.value = ActionBanner("Riwayat pekerjaan dibersihkan.")
        }
    }

    fun cleanupTempCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val count = mediaEngine.cleanupTempFiles(0L)
            val purged = repo.runRetentionCleanup()
            dispatcher.refreshTelemetry()
            repo.log("INFO", "Maintenance", "Cleanup selesai: $count file temp, $purged record kedaluwarsa.")
            _banner.value = ActionBanner("Cleanup: $count file temp & $purged data lama dihapus.")
        }
    }

    fun exportBackup() {
        viewModelScope.launch {
            try {
                val file = repo.exportConfigBackup()
                _banner.value = ActionBanner("Backup tersimpan: ${file.name} (tanpa API key).")
            } catch (e: Exception) {
                _banner.value = ActionBanner("Gagal backup: ${e.message}", isError = true)
            }
        }
    }

    fun resetAllSettings() {
        viewModelScope.launch {
            repo.resetSettingsToDefault()
            _banner.value = ActionBanner("Semua pengaturan direset ke default.")
        }
    }
}
