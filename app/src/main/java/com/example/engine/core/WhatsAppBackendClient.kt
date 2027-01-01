package com.example.engine.core

import android.util.Base64
import com.example.data.model.ConnectionStatus
import com.example.data.repository.NexusRepository
import com.example.security.SecurityUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class IncomingWaEvent(
    val type: String, // message, revoke, view_once, group_update, connection, pair_success
    val messageId: String = "",
    val chatJid: String = "",
    val senderJid: String = "",
    val senderName: String = "",
    val sourceLabel: String = "",
    val messageType: String = "TEXT",
    val text: String = "",
    val caption: String = "",
    val quotedText: String = "",
    val quotedMessageId: String = "",
    val quotedMessageType: String = "",
    val quotedMediaId: String = "",
    val quotedMimeType: String = "",
    val mediaId: String = "",
    val mimeType: String = "",
    val isGroup: Boolean = false,
    val isStatus: Boolean = false,
    val isViewOnce: Boolean = false,
    val isFromMe: Boolean = false,
    val isFromBotAdmin: Boolean = false,
    val isSenderAdmin: Boolean = false,
    val alreadyForwarded: Boolean = false,
    val mediaSizeBytes: Long = 0L,
    val mediaAvailable: Boolean = false,
    val mediaStatus: String = "",
    val failureReason: String = "",
    val fileName: String = "",
    val receivedAt: Long = 0L,
    val originalText: String = "",
    val previousText: String = "",
    val newText: String = "",
    val revisionNumber: Int = 0,
    val editTimestamp: Long = 0L,
    val processingStatus: String = "",
    val isDuplicate: Boolean = false,
    val rawStatus: String = "",
    val pairingCode: String = "",
    val jid: String = "",
    val selfJid: String = "",
    val reason: String = "",
    val originalTimestamp: Long = 0L,
    val timestamp: Long = System.currentTimeMillis()
)

data class BackendResult(
    val ok: Boolean,
    val message: String,
    val data: JSONObject? = null
)

/**
 * Real HTTP + WebSocket bridge to the companion Go `whatsmeow` WhatsApp Multi-Device backend.
 */
class WhatsAppBackendClient(
    private val repo: NexusRepository
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(ConnectionStatus.DISCONNECTED)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _pairingCode = MutableStateFlow("")
    val pairingCode: StateFlow<String> = _pairingCode.asStateFlow()

    private val _connectedJid = MutableStateFlow("")
    val connectedJid: StateFlow<String> = _connectedJid.asStateFlow()

    private val _selfJid = MutableStateFlow("")
    val selfJid: StateFlow<String> = _selfJid.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _events = MutableSharedFlow<IncomingWaEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<IncomingWaEvent> = _events.asSharedFlow()

    private var webSocket: WebSocket? = null
    @Volatile
    private var wsActive = false
    private var reconnectJob: Job? = null
    private var reconnectAttempt = 0
    @Volatile
    private var manualDisconnect = false

    suspend fun restorePersistedState() {
        val session = repo.getSession()
        _connectedJid.value = session.jid
        _selfJid.value = stripDeviceSuffix(session.jid)
        _pairingCode.value = session.pairingCode
        // Never assume CONNECTED after process restart until socket verifies live session.
        if (session.status == ConnectionStatus.CONNECTED.name && session.backendUrl.isNotBlank()) {
            _status.value = ConnectionStatus.DISCONNECTED
            repo.updateSession(status = ConnectionStatus.DISCONNECTED)
        } else {
            _status.value = ConnectionStatus.fromRaw(session.status)
        }
    }

    /**
     * Resolves the clean non-AD WhatsApp JID of the linked device (e.g. 628xxx@s.whatsapp.net).
     */
    fun resolveSelfJid(): String {
        val s = _selfJid.value.trim()
        if (s.isNotBlank()) return s
        return stripDeviceSuffix(_connectedJid.value)
    }

    /**
     * Polls /health and automatically opens the /api/v1/events WebSocket whenever the backend
     * is running (crucial after app relaunch when Go auto-restores an existing SQLite session).
     */
    suspend fun ensureConnectedAndStreaming(): Boolean = withContext(Dispatchers.IO) {
        val baseUrl = resolveActiveBaseUrl()
        if (!SecurityUtils.isValidBackendUrl(baseUrl).first) return@withContext false
        if (!wsActive && !manualDisconnect) {
            openEventSocket(baseUrl)
        }
        val res = healthCheck(baseUrl)
        if (!res.ok) return@withContext false
        val json = res.data ?: return@withContext false
        val connected = json.optBoolean("connected", false)
        val jid = json.optString("jid").trim()
        val self = json.optString("selfJid").trim().ifBlank { stripDeviceSuffix(jid) }

        if (connected && jid.isNotBlank()) {
            _connectedJid.value = jid
            _selfJid.value = self
            _status.value = ConnectionStatus.CONNECTED
            _lastError.value = null
            repo.updateSession(
                jid = jid,
                backendUrl = baseUrl,
                status = ConnectionStatus.CONNECTED,
                lastConnectedAt = System.currentTimeMillis(),
                lastError = ""
            )
            syncConfigToBackend()
            if (!wsActive) openEventSocket(baseUrl)
            repo.log("INFO", "Connection", "Sesi aktif dipulihkan & event stream aktif ($self).")
            return@withContext true
        }
        false
    }

    /**
     * Checks backend health and requests a REAL phone-number pairing code via `POST /api/v1/pair`.
     */
    suspend fun requestPhonePairing(rawPhone: String, rawBackendUrl: String): BackendResult = withContext(Dispatchers.IO) {
        manualDisconnect = false
        val phoneCheck = SecurityUtils.validateAndNormalizePhone(rawPhone)
        if (!phoneCheck.isValid) {
            val msg = phoneCheck.errorMessage ?: "Nomor telepon tidak valid."
            _lastError.value = msg
            return@withContext BackendResult(false, msg)
        }

        val settings = repo.getSettings()
        val effectiveUrl = if (settings.backendMode == "EMBEDDED") {
            "http://127.0.0.1:${EmbeddedBackendManager.DEFAULT_PORT}"
        } else {
            rawBackendUrl.trim().trimEnd('/')
        }
        val (urlOk, urlErr) = SecurityUtils.isValidBackendUrl(effectiveUrl)
        if (!urlOk) {
            val msg = urlErr ?: "URL backend tidak valid."
            _lastError.value = msg
            return@withContext BackendResult(false, msg)
        }

        val baseUrl = effectiveUrl
        _status.value = ConnectionStatus.CONNECTING
        _lastError.value = null
        _pairingCode.value = ""
        repo.updateSession(
            phoneNumber = phoneCheck.formattedDisplay,
            backendUrl = baseUrl,
            status = ConnectionStatus.CONNECTING,
            pairingCode = "",
            lastError = ""
        )

        val payload = JSONObject().apply {
            put("phone", phoneCheck.normalizedDigits)
            put("companionProfile", settings.companionProfile)
        }

        val request = authorizedRequestBuilder("$baseUrl/api/v1/pair")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()

        try {
            httpClient.newCall(request).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = parseErrorMessage(body, "HTTP ${resp.code}")
                    _status.value = ConnectionStatus.ERROR
                    _lastError.value = detail
                    repo.updateSession(status = ConnectionStatus.ERROR, lastError = detail)
                    repo.log("ERROR", "Connection", "Gagal meminta pairing code: $detail")
                    return@withContext BackendResult(false, detail)
                }

                val json = JSONObject(body)
                val code = json.optString("pairingCode").trim()
                val alreadyConnected = json.optBoolean("connected", false)
                val jid = json.optString("jid").trim()
                val self = json.optString("selfJid").trim().ifBlank { stripDeviceSuffix(jid) }

                if (alreadyConnected && jid.isNotBlank()) {
                    _status.value = ConnectionStatus.CONNECTED
                    _connectedJid.value = jid
                    _selfJid.value = self
                    repo.updateSession(
                        jid = jid,
                        status = ConnectionStatus.CONNECTED,
                        lastConnectedAt = System.currentTimeMillis(),
                        lastError = ""
                    )
                    openEventSocket(baseUrl)
                    syncConfigToBackend()
                    repo.log("INFO", "Connection", "Sesi WhatsApp aktif dipulihkan.")
                    return@withContext BackendResult(true, "Sudah terhubung ke WhatsApp.", json)
                }

                if (code.isBlank()) {
                    val err = "Backend tidak mengembalikan kode pairing dari WhatsApp."
                    _status.value = ConnectionStatus.ERROR
                    _lastError.value = err
                    repo.updateSession(status = ConnectionStatus.ERROR, lastError = err)
                    return@withContext BackendResult(false, err)
                }

                _pairingCode.value = code
                _status.value = ConnectionStatus.PAIRING
                repo.updateSession(
                    pairingCode = code,
                    pairingExpiresAt = System.currentTimeMillis() + 180_000L,
                    status = ConnectionStatus.PAIRING
                )
                repo.log("INFO", "Connection", "Pairing code asli diterima untuk ${phoneCheck.formattedDisplay}")
                openEventSocket(baseUrl)
                BackendResult(true, "Kode pairing diterima. Masukkan di WhatsApp > Perangkat Tertaut.", json)
            }
        } catch (e: Exception) {
            val friendly = if (repo.getSettings().backendMode == "EMBEDDED") {
                "Embedded backend belum aktif di $baseUrl (${e.javaClass.simpleName}). Pastikan APK dibangun dengan libnexusbackend.so (GitHub Actions Standalone APK), atau ubah ke mode External di bawah."
            } else {
                "Backend eksternal belum dapat dijangkau di $baseUrl (${e.javaClass.simpleName}). Periksa URL, port, dan token."
            }
            _status.value = ConnectionStatus.ERROR
            _lastError.value = friendly
            repo.updateSession(status = ConnectionStatus.ERROR, lastError = friendly)
            repo.log("ERROR", "Connection", friendly)
            BackendResult(false, friendly)
        }
    }

    suspend fun reconnect(): BackendResult = withContext(Dispatchers.IO) {
        manualDisconnect = false
        val baseUrl = resolveActiveBaseUrl()
        val (urlOk, urlErr) = SecurityUtils.isValidBackendUrl(baseUrl)
        if (!urlOk) {
            val msg = urlErr ?: "URL backend belum dikonfigurasi."
            _lastError.value = msg
            return@withContext BackendResult(false, msg)
        }
        _status.value = ConnectionStatus.RECONNECTING
        repo.updateSession(status = ConnectionStatus.RECONNECTING)
        val req = authorizedRequestBuilder("$baseUrl/api/v1/reconnect")
            .post("{}".toRequestBody(jsonMedia))
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = parseErrorMessage(body, "HTTP ${resp.code}")
                    _status.value = ConnectionStatus.ERROR
                    _lastError.value = detail
                    repo.updateSession(status = ConnectionStatus.ERROR, lastError = detail)
                    return@withContext BackendResult(false, detail)
                }
                openEventSocket(baseUrl)
                val json = JSONObject(body)
                val connected = json.optBoolean("connected", false)
                if (connected) {
                    val jid = json.optString("jid")
                    val self = json.optString("selfJid").trim().ifBlank { stripDeviceSuffix(jid) }
                    _connectedJid.value = jid
                    _selfJid.value = self
                    _status.value = ConnectionStatus.CONNECTED
                    repo.updateSession(
                        jid = jid,
                        status = ConnectionStatus.CONNECTED,
                        lastConnectedAt = System.currentTimeMillis(),
                        lastError = ""
                    )
                    syncConfigToBackend()
                }
                BackendResult(true, if (connected) "Berhasil reconnect ke WhatsApp." else "Reconnect diproses, menunggu status socket.", json)
            }
        } catch (e: Exception) {
            val msg = "Gagal reconnect ke $baseUrl: ${e.message}"
            _status.value = ConnectionStatus.ERROR
            _lastError.value = msg
            repo.updateSession(status = ConnectionStatus.ERROR, lastError = msg)
            BackendResult(false, msg)
        }
    }

    suspend fun disconnect(): BackendResult = withContext(Dispatchers.IO) {
        manualDisconnect = true
        reconnectJob?.cancel()
        wsActive = false
        webSocket?.close(1000, "Manual disconnect")
        webSocket = null
        val baseUrl = resolveActiveBaseUrl()
        if (SecurityUtils.isValidBackendUrl(baseUrl).first) {
            try {
                val req = authorizedRequestBuilder("$baseUrl/api/v1/disconnect")
                    .post("{}".toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }
        _status.value = ConnectionStatus.DISCONNECTED
        _pairingCode.value = ""
        _lastError.value = null
        repo.updateSession(status = ConnectionStatus.DISCONNECTED, pairingCode = "")
        repo.log("INFO", "Connection", "Koneksi WhatsApp diputus secara manual.")
        BackendResult(true, "Koneksi diputus.")
    }

    suspend fun logoutSession(): BackendResult = withContext(Dispatchers.IO) {
        manualDisconnect = true
        reconnectJob?.cancel()
        wsActive = false
        webSocket?.close(1000, "Manual logout")
        webSocket = null
        val baseUrl = resolveActiveBaseUrl()
        var backendOk = true
        var backendMsg = "Sesi direset. Silakan pairing ulang."
        if (SecurityUtils.isValidBackendUrl(baseUrl).first) {
            try {
                val req = authorizedRequestBuilder("$baseUrl/api/v1/logout")
                    .post("{}".toRequestBody(jsonMedia))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        backendOk = false
                        backendMsg = parseErrorMessage(resp.body?.string().orEmpty(), "HTTP ${resp.code}")
                    }
                }
            } catch (e: Exception) {
                backendOk = false
                backendMsg = "Reset lokal selesai (backend tidak merespons: ${e.message})"
            }
        }
        _status.value = ConnectionStatus.DISCONNECTED
        _connectedJid.value = ""
        _selfJid.value = ""
        _pairingCode.value = ""
        _lastError.value = null
        repo.updateSession(jid = "", status = ConnectionStatus.DISCONNECTED, pairingCode = "", lastError = "")
        repo.log("INFO", "Connection", "Sesi WhatsApp di-reset (logout) untuk re-pairing.")
        BackendResult(backendOk, backendMsg)
    }

    suspend fun sendTextMessage(chatJid: String, text: String, quotedId: String? = null): BackendResult =
        postBackendJson("/api/v1/send/text", JSONObject().apply {
            put("chatJid", normalizeTargetJid(chatJid))
            put("text", text)
            if (!quotedId.isNullOrBlank()) put("quotedId", quotedId)
        })

    suspend fun reactToMessage(
        chatJid: String,
        senderJid: String,
        messageId: String,
        emoji: String,
        typing: Boolean? = null
    ): BackendResult =
        postBackendJson("/api/v1/react", JSONObject().apply {
            put("chatJid", normalizeTargetJid(chatJid))
            put("senderJid", senderJid)
            put("messageId", messageId)
            put("emoji", emoji)
            if (typing != null) put("typing", typing)
        })

    suspend fun sendStickerFile(
        chatJid: String,
        webpFile: File,
        isAnimated: Boolean = false,
        quotedId: String? = null,
        audioFile: File? = null,
        audioSeconds: Int = 0,
        emoji: String = "🔊"
    ): BackendResult = withContext(Dispatchers.IO) {
        if (!webpFile.exists() || webpFile.length() == 0L) {
            return@withContext BackendResult(false, "File stiker WebP tidak ditemukan.")
        }
        val b64 = Base64.encodeToString(webpFile.readBytes(), Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("chatJid", normalizeTargetJid(chatJid))
            put("webpBase64", b64)
            put("isAnimated", isAnimated)
            if (!quotedId.isNullOrBlank()) put("quotedId", quotedId)
            if (audioFile != null && audioFile.exists() && audioFile.length() > 0L) {
                put("audioBase64", Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP))
                put("audioMimeType", "audio/ogg; codecs=opus")
                put("audioSeconds", audioSeconds.coerceIn(1, 120))
                put("emoji", emoji.ifBlank { "🔊" })
            }
        }
        postBackendJson("/api/v1/send/sticker", payload)
    }

    suspend fun sendMediaFile(
        chatJid: String,
        file: File,
        mimeType: String,
        caption: String = "",
        fileName: String = file.name,
        quotedId: String? = null,
        isPtt: Boolean? = null
    ): BackendResult = withContext(Dispatchers.IO) {
        if (!file.exists() || file.length() == 0L) {
            return@withContext BackendResult(false, "File media tidak ditemukan.")
        }
        if (file.length() > 16L * 1024L * 1024L) {
            return@withContext BackendResult(false, "Ukuran media melebihi batas kirim 16 MB.")
        }
        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        postBackendJson("/api/v1/send/media", JSONObject().apply {
            put("chatJid", normalizeTargetJid(chatJid))
            put("mimeType", mimeType)
            put("base64", b64)
            put("caption", caption)
            put("fileName", fileName)
            if (!quotedId.isNullOrBlank()) put("quotedId", quotedId)
            if (isPtt != null) put("isPtt", isPtt)
        })
    }

    suspend fun downloadCachedMedia(mediaId: String, destFile: File): Boolean = withContext(Dispatchers.IO) {
        if (mediaId.isBlank()) return@withContext false
        val baseUrl = resolveActiveBaseUrl()
        if (!SecurityUtils.isValidBackendUrl(baseUrl).first) return@withContext false
        val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
        var lastError: String? = null
        for (attempt in 1..2) {
            val req = authorizedRequestBuilder("$baseUrl/api/v1/media/$mediaId").get().build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastError = "HTTP ${resp.code}"
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastError = "Body kosong"
                        return@use
                    }
                    val expectedLen = resp.header("X-Media-Size")?.toLongOrNull() ?: 0L
                    destFile.parentFile?.mkdirs()
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            input.copyTo(output, bufferSize = 16 * 1024)
                        }
                    }
                    if (!tmpFile.exists() || tmpFile.length() <= 0L) {
                        lastError = "File unduhan kosong (0 byte)"
                        tmpFile.delete()
                        return@use
                    }
                    if (expectedLen > 1024L && tmpFile.length() < expectedLen / 2L) {
                        lastError = "File terpotong (${tmpFile.length()}/$expectedLen byte)"
                        tmpFile.delete()
                        return@use
                    }
                    if (destFile.exists()) destFile.delete()
                    if (tmpFile.renameTo(destFile)) {
                        return@withContext destFile.exists() && destFile.length() > 0L
                    }
                    tmpFile.copyTo(destFile, overwrite = true)
                    tmpFile.delete()
                    return@withContext destFile.exists() && destFile.length() > 0L
                }
            } catch (e: Exception) {
                tmpFile.delete()
                lastError = e.message
            }
            if (attempt < 2) delay(400L)
        }
        repo.log("ERROR", "MediaBridge", "[PEEK] Gagal mengunduh media cache $mediaId: ${lastError ?: "unknown"}")
        false
    }

    data class CachedViewOnceDownload(
        val ok: Boolean,
        val mediaId: String = "",
        val mimeType: String = "",
        val error: String = ""
    )

    suspend fun downloadViewOnceById(idOrMessageId: String, destFile: File): CachedViewOnceDownload = withContext(Dispatchers.IO) {
        val clean = idOrMessageId.trim()
        if (clean.isBlank()) return@withContext CachedViewOnceDownload(false, error = "ID kosong")
        val baseUrl = resolveActiveBaseUrl()
        if (!SecurityUtils.isValidBackendUrl(baseUrl).first) {
            return@withContext CachedViewOnceDownload(false, error = "Backend URL tidak valid")
        }
        val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
        var lastError = "Gagal mengunduh ViewOnce cache"
        for (attempt in 1..2) {
            val req = authorizedRequestBuilder("$baseUrl/api/v1/viewonce/media/$clean").get().build()
            try {
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastError = parseErrorMessage(resp.body?.string().orEmpty(), "HTTP ${resp.code}")
                        if (resp.code == 404) {
                            return@withContext CachedViewOnceDownload(false, error = lastError)
                        }
                        return@use
                    }
                    val body = resp.body ?: run {
                        lastError = "Body kosong"
                        return@use
                    }
                    val mime = resp.header("Content-Type").orEmpty().substringBefore(';').trim()
                    val mediaId = resp.header("X-Media-Id").orEmpty().ifBlank { clean }
                    val expectedLen = resp.header("X-Media-Size")?.toLongOrNull() ?: 0L
                    destFile.parentFile?.mkdirs()
                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            input.copyTo(output, bufferSize = 16 * 1024)
                        }
                    }
                    if (!tmpFile.exists() || tmpFile.length() <= 0L) {
                        tmpFile.delete()
                        lastError = "File ViewOnce kosong (0 byte)"
                        return@use
                    }
                    if (expectedLen > 1024L && tmpFile.length() < expectedLen / 2L) {
                        lastError = "File ViewOnce terpotong (${tmpFile.length()}/$expectedLen byte)"
                        tmpFile.delete()
                        return@use
                    }
                    if (destFile.exists()) destFile.delete()
                    val moved = tmpFile.renameTo(destFile) || run {
                        tmpFile.copyTo(destFile, overwrite = true)
                        tmpFile.delete()
                        true
                    }
                    return@withContext CachedViewOnceDownload(
                        ok = moved && destFile.exists() && destFile.length() > 0L,
                        mediaId = mediaId,
                        mimeType = mime
                    )
                }
            } catch (e: Exception) {
                tmpFile.delete()
                lastError = e.message ?: "Error jaringan"
            }
            if (attempt < 2) delay(400L)
        }
        repo.log("ERROR", "ViewOnceCache", "[PEEK] Gagal mengunduh ViewOnce cache $clean: $lastError")
        CachedViewOnceDownload(false, error = lastError)
    }

    suspend fun fetchLatestViewOnceMetadata(): BackendResult = getBackendJson("/api/v1/viewonce/latest")

    suspend fun fetchPeekStatus(): BackendResult = getBackendJson("/api/v1/peek/status")

    suspend fun queryPeekMessages(
        id: String? = null,
        from: String? = null,
        search: String? = null,
        chatJid: String? = null,
        category: String? = null,
        limit: Int = 20
    ): BackendResult {
        val params = buildList {
            if (!id.isNullOrBlank()) add("id=${java.net.URLEncoder.encode(id.trim(), "UTF-8")}")
            if (!from.isNullOrBlank()) add("from=${java.net.URLEncoder.encode(from.trim(), "UTF-8")}")
            if (!search.isNullOrBlank()) add("q=${java.net.URLEncoder.encode(search.trim(), "UTF-8")}")
            if (!chatJid.isNullOrBlank()) add("chat=${java.net.URLEncoder.encode(chatJid.trim(), "UTF-8")}")
            if (!category.isNullOrBlank()) add("type=${java.net.URLEncoder.encode(category.trim(), "UTF-8")}")
            add("limit=${limit.coerceIn(1, 200)}")
        }.joinToString("&")
        return getBackendJson("/api/v1/peek/messages?$params")
    }

    suspend fun fetchMessageRevisions(messageId: String): BackendResult {
        val enc = java.net.URLEncoder.encode(messageId.trim(), "UTF-8")
        return getBackendJson("/api/v1/peek/revisions/$enc")
    }

    suspend fun fetchRecentEdits(limit: Int = 20): BackendResult =
        getBackendJson("/api/v1/edits/recent?limit=${limit.coerceIn(1, 200)}")

    private suspend fun getBackendJson(path: String): BackendResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveActiveBaseUrl()
        if (!SecurityUtils.isValidBackendUrl(baseUrl).first) {
            return@withContext BackendResult(false, "Backend URL belum diatur.")
        }
        val req = authorizedRequestBuilder("$baseUrl$path").get().build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext BackendResult(false, parseErrorMessage(raw, "HTTP ${resp.code}"))
                }
                val json = if (raw.startsWith("{")) JSONObject(raw) else null
                BackendResult(true, "OK", json)
            }
        } catch (e: Exception) {
            BackendResult(false, e.message ?: "Gagal menghubungi backend")
        }
    }

    suspend fun performGroupAction(action: String, groupJid: String, targets: List<String>, value: String = ""): BackendResult =
        postBackendJson("/api/v1/group/action", JSONObject().apply {
            put("action", action)
            put("groupJid", groupJid)
            put("targets", org.json.JSONArray(targets))
            put("value", value)
        })

    suspend fun requestMediaDownload(platform: String, url: String, audioOnly: Boolean): BackendResult =
        postBackendJson("/api/v1/downloader/fetch", JSONObject().apply {
            put("platform", platform)
            put("url", url)
            put("audioOnly", audioOnly)
        })

    suspend fun healthCheck(overrideBaseUrl: String? = null): BackendResult = withContext(Dispatchers.IO) {
        val baseUrl = (overrideBaseUrl ?: resolveActiveBaseUrl()).trim().trimEnd('/')
        val (urlOk, urlErr) = SecurityUtils.isValidBackendUrl(baseUrl)
        if (!urlOk) return@withContext BackendResult(false, urlErr ?: "URL backend tidak valid.")
        val req = Request.Builder().url("$baseUrl/health").get().build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext BackendResult(false, "HTTP ${resp.code}")
                }
                val json = if (raw.startsWith("{")) JSONObject(raw) else null
                val connected = json?.optBoolean("connected", false) == true
                val jid = json?.optString("jid").orEmpty()
                BackendResult(true, if (connected) "OK (Connected: $jid)" else "OK (Standby)", json)
            }
        } catch (e: Exception) {
            BackendResult(false, "Backend tidak merespons: ${e.message}")
        }
    }

    suspend fun syncConfigToBackend(): BackendResult {
        val s = repo.getSettings()
        return postBackendJson("/api/v1/config", JSONObject().apply {
            put("botEnabled", s.botEnabled)
            put("prefix", s.prefix)
            put("allowSelfChatCommands", s.allowSelfChatCommands)
            put("antiDeleteEnabled", s.antiDeleteEnabled)
            put("antiDeletePrivate", s.antiDeletePrivate)
            put("antiDeleteGroup", s.antiDeleteGroup)
            put("antiDeleteSaveMedia", s.antiDeleteSaveMedia)
            put("antiDeleteTargetJid", s.antiDeleteTargetJid)
            put("antiEditEnabled", s.antiEditEnabled)
            put("antiEditPrivate", s.antiEditPrivate)
            put("antiEditGroup", s.antiEditGroup)
            put("antiEditNotify", s.antiEditNotify)
            put("antiEditTargetJid", s.antiEditTargetJid)
            put("viewOnceEnabled", s.viewOnceEnabled)
            put("autoPeekViewOnce", s.autoPeekViewOnce)
            put("viewOnceNotify", s.viewOnceNotify)
            put("viewOnceSaveMedia", s.viewOnceSaveMedia)
            put("viewOnceMaxSizeMb", s.viewOnceMaxSizeMb)
            put("viewOnceTargetJid", s.viewOnceTargetJid)
            put("stickerEnabled", s.stickerEnabled)
            put("autoSticker", s.autoSticker)
            put("downloaderEnabled", s.downloaderEnabled)
            put("groupEnabled", s.groupEnabled)
            put("aiEnabled", s.aiEnabled)
            put("stickerMaxDurationSec", s.stickerMaxDurationSec)
            put("stickerTargetKb", s.stickerTargetKb)
            put("stickerMaxKb", s.stickerMaxKb)
            put("stickerMaxFps", s.stickerMaxFps)
            put("stickerWebpQuality", s.stickerWebpQuality)
            put("stickerIncludeAudioOpus", s.stickerIncludeAudioOpus)
            put("companionProfile", s.companionProfile)
        })
    }

    private fun normalizeTargetJid(raw: String): String {
        val t = raw.trim()
        if (t.isBlank() || t.equals("self", ignoreCase = true)) return "self"
        if (t.contains("@")) return t
        val check = SecurityUtils.validateAndNormalizePhone(t)
        return if (check.isValid) "${check.normalizedDigits}@s.whatsapp.net" else t
    }

    private fun stripDeviceSuffix(jid: String): String {
        val trimmed = jid.trim()
        if (trimmed.isBlank()) return ""
        val parts = trimmed.split("@")
        if (parts.size != 2) return trimmed
        val user = parts[0].substringBefore(":")
        return "$user@${parts[1]}"
    }

    private suspend fun resolveActiveBaseUrl(): String {
        val settings = repo.getSettings()
        return if (settings.backendMode == "EMBEDDED") {
            "http://127.0.0.1:${EmbeddedBackendManager.DEFAULT_PORT}"
        } else {
            repo.getSession().backendUrl.trim().trimEnd('/')
        }
    }

    private suspend fun postBackendJson(path: String, bodyObj: JSONObject): BackendResult = withContext(Dispatchers.IO) {
        val baseUrl = resolveActiveBaseUrl()
        val (urlOk, urlErr) = SecurityUtils.isValidBackendUrl(baseUrl)
        if (!urlOk) return@withContext BackendResult(false, urlErr ?: "Backend URL belum diatur.")

        val req = authorizedRequestBuilder("$baseUrl$path")
            .post(bodyObj.toString().toRequestBody(jsonMedia))
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext BackendResult(false, parseErrorMessage(raw, "HTTP ${resp.code}"))
                }
                BackendResult(true, "Berhasil", if (raw.startsWith("{")) JSONObject(raw) else null)
            }
        } catch (e: Exception) {
            BackendResult(false, "Backend tidak dapat dijangkau: ${e.message}")
        }
    }

    private fun openEventSocket(baseUrl: String) {
        wsActive = false
        webSocket?.close(1000, "Replacing socket")
        val wsUrl = baseUrl
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/api/v1/events"

        val req = authorizedRequestBuilder(wsUrl).build()
        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                wsActive = true
                reconnectAttempt = 0
                scope.launch { repo.log("INFO", "Connection", "WebSocket event stream aktif.") }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                parseAndEmitEvent(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                wsActive = false
                scope.launch {
                    val msg = t.message ?: "Koneksi WebSocket terputus"
                    _lastError.value = msg
                    if (!manualDisconnect && _status.value == ConnectionStatus.CONNECTED) {
                        _status.value = ConnectionStatus.RECONNECTING
                        repo.updateSession(status = ConnectionStatus.RECONNECTING, lastError = msg)
                        scheduleAutoReconnect()
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                wsActive = false
                if (!manualDisconnect && code != 1000) {
                    scope.launch { scheduleAutoReconnect() }
                }
            }
        })
    }

    private fun parseAndEmitEvent(rawJson: String) {
        scope.launch {
            try {
                val json = JSONObject(rawJson)
                val event = IncomingWaEvent(
                    type = json.optString("type"),
                    messageId = json.optString("messageId"),
                    chatJid = json.optString("chatJid"),
                    senderJid = json.optString("senderJid"),
                    senderName = json.optString("senderName"),
                    sourceLabel = json.optString("sourceLabel"),
                    messageType = json.optString("messageType", "TEXT"),
                    text = json.optString("text"),
                    caption = json.optString("caption"),
                    quotedText = json.optString("quotedText"),
                    quotedMessageId = json.optString("quotedMessageId"),
                    quotedMessageType = json.optString("quotedMessageType"),
                    quotedMediaId = json.optString("quotedMediaId"),
                    quotedMimeType = json.optString("quotedMimeType"),
                    mediaId = json.optString("mediaId"),
                    mimeType = json.optString("mimeType"),
                    isGroup = json.optBoolean("isGroup", false),
                    isStatus = json.optBoolean("isStatus", false),
                    isViewOnce = json.optBoolean("isViewOnce", false),
                    isFromMe = json.optBoolean("isFromMe", false),
                    isFromBotAdmin = json.optBoolean("isFromBotAdmin", false),
                    isSenderAdmin = json.optBoolean("isSenderAdmin", false),
                    alreadyForwarded = json.optBoolean("alreadyForwarded", false),
                    mediaSizeBytes = json.optLong("mediaSizeBytes", 0L),
                    mediaAvailable = json.optBoolean("mediaAvailable", false),
                    mediaStatus = json.optString("mediaStatus"),
                    failureReason = json.optString("failureReason"),
                    fileName = json.optString("fileName"),
                    receivedAt = json.optLong("receivedAt", 0L),
                    originalText = json.optString("originalText"),
                    previousText = json.optString("previousText"),
                    newText = json.optString("newText"),
                    revisionNumber = json.optInt("revisionNumber", 0),
                    editTimestamp = json.optLong("editTimestamp", 0L),
                    processingStatus = json.optString("processingStatus"),
                    isDuplicate = json.optBoolean("isDuplicate", false),
                    rawStatus = json.optString("status"),
                    pairingCode = json.optString("pairingCode"),
                    jid = json.optString("jid"),
                    selfJid = json.optString("selfJid"),
                    reason = json.optString("reason"),
                    originalTimestamp = json.optLong("originalTimestamp", 0L),
                    timestamp = json.optLong("timestamp", System.currentTimeMillis())
                )

                if (event.selfJid.isNotBlank()) {
                    _selfJid.value = event.selfJid
                }

                when (event.type) {
                    "pair_success", "connected" -> {
                        _status.value = ConnectionStatus.CONNECTED
                        _connectedJid.value = event.jid
                        if (event.selfJid.isNotBlank()) {
                            _selfJid.value = event.selfJid
                        } else if (event.jid.isNotBlank()) {
                            _selfJid.value = stripDeviceSuffix(event.jid)
                        }
                        _pairingCode.value = ""
                        _lastError.value = null
                        repo.updateSession(
                            jid = event.jid,
                            status = ConnectionStatus.CONNECTED,
                            pairingCode = "",
                            lastConnectedAt = System.currentTimeMillis(),
                            lastError = ""
                        )
                        syncConfigToBackend()
                        repo.log("INFO", "Connection", "WhatsApp Connected (${SecurityUtils.sanitizeLog(event.jid)})")
                    }
                    "disconnected" -> {
                        _status.value = ConnectionStatus.DISCONNECTED
                        repo.updateSession(status = ConnectionStatus.DISCONNECTED, lastError = event.reason)
                        if (!manualDisconnect && repo.getSettings().autoReconnect) {
                            scheduleAutoReconnect()
                        }
                    }
                }
                _events.emit(event)
            } catch (e: Exception) {
                repo.log("WARN", "Connection", "Event JSON tidak valid: ${e.message}")
            }
        }
    }

    private fun scheduleAutoReconnect() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            if (!repo.getSettings().autoReconnect || manualDisconnect) return@launch
            reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(6)
            val delayMs = (1_500L * (1L shl (reconnectAttempt - 1))).coerceAtMost(30_000L)
            repo.log("INFO", "Connection", "Auto-reconnect #$reconnectAttempt dalam ${delayMs / 1000}s")
            delay(delayMs)
            reconnect()
        }
    }

    private fun authorizedRequestBuilder(url: String): Request.Builder {
        val builder = Request.Builder().url(url)
        val token = repo.secureStore.getOrCreateBackendAuthToken()
        if (token.isNotBlank()) {
            builder.addHeader("Authorization", "Bearer $token")
        }
        return builder
    }

    private fun parseErrorMessage(body: String, fallback: String): String {
        return try {
            val obj = JSONObject(body)
            obj.optString("error").ifBlank { obj.optString("message", fallback) }
        } catch (_: Exception) {
            body.take(180).ifBlank { fallback }
        }
    }

    fun shutdown() {
        manualDisconnect = true
        wsActive = false
        reconnectJob?.cancel()
        webSocket?.close(1000, "App shutdown")
        scope.cancel()
    }
}
