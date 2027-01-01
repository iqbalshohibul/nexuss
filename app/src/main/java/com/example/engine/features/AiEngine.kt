package com.example.engine.features

import android.util.Log
import com.example.data.repository.NexusRepository
import com.example.security.SecureKeyStore
import com.example.security.SecurityUtils
import com.example.security.SlidingWindowRateLimiter
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AiReplyResult(
    val success: Boolean,
    val text: String,
    val providerUsed: String = "",
    val modelUsed: String = "",
    val latencyMs: Long = 0L
)

private const val TAG = "AiEngine"
private const val PRIMARY_MODEL_ID = "gemini-4-hydrogen"
private const val FALLBACK_MODEL_ID = "gemini-3.5-flash-lite"
private const val DIRECT_GEMINI_MODEL_ID = "gemini-3.5-flash-lite"
private val DIRECT_GEMINI_MODELS = listOf("gemini-3.5-flash-lite", "gemini-4-hydrogen")
private const val PRIMARY_TIMEOUT_MS = 25_000L
private const val FALLBACK_TIMEOUT_MS = 35_000L

private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
)

/**
 * AI Engine backed by keyless Firebase AI Logic (Gemini with App Check attestation)
 * as the primary provider, with automatic failover from gemini-4-hydrogen (ThinkingLevel.LOW)
 * to gemini-3.5-flash-lite (ThinkingLevel.MINIMAL), Room memory, optional user-supplied
 * Gemini API Key fallback (for sideloaded debug APKs where App Check debug token isn't registered),
 * and optional OpenAI-compatible secondary provider.
 */
class AiEngine(private val repo: NexusRepository) {

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private var rateLimiter = SlidingWindowRateLimiter(10, 60_000L)
    private var lastRateLimitConfig = 10

    private val systemPrompt = content {
        text("Anda adalah asisten NEXUS WhatsApp Bot. Jawab secara ringkas, jelas, akurat, dan ramah dalam bahasa pengguna (Indonesia atau Inggris).")
    }

    private fun createFirebaseModel(modelName: String, level: ThinkingLevel): GenerativeModel =
        Firebase.ai.generativeModel(
            modelName = modelName,
            systemInstruction = systemPrompt,
            generationConfig = generationConfig {
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )

    private val primaryModel by lazy {
        createFirebaseModel(PRIMARY_MODEL_ID, ThinkingLevel.LOW)
    }

    private val fallbackModel by lazy {
        createFirebaseModel(FALLBACK_MODEL_ID, ThinkingLevel.MINIMAL)
    }

    suspend fun ask(
        chatJid: String,
        userPrompt: String,
        forceProvider: String? = null,
        onStreamChunk: ((String) -> Unit)? = null
    ): AiReplyResult {
        val settings = repo.getSettings()
        if (!settings.aiEnabled) {
            return AiReplyResult(false, "Modul AI sedang dinonaktifkan di Pengaturan Fitur.")
        }
        val cleanPrompt = userPrompt.trim()
        if (cleanPrompt.isEmpty()) {
            return AiReplyResult(false, "Masukkan pertanyaan setelah command. Contoh: .ai Jelaskan cara kerja WebP.")
        }

        if (lastRateLimitConfig != settings.aiRateLimitPerMin) {
            lastRateLimitConfig = settings.aiRateLimitPerMin
            rateLimiter = SlidingWindowRateLimiter(settings.aiRateLimitPerMin, 60_000L)
        }
        if (!rateLimiter.allow(chatJid)) {
            return AiReplyResult(
                false,
                "Batas frekuensi AI (${settings.aiRateLimitPerMin}/menit) tercapai. Tunggu sebentar."
            )
        }

        val historyPairs = if (settings.aiMemoryMessages > 0) {
            repo.getChatMemory(chatJid, settings.aiMemoryMessages).map { it.role to it.content }
        } else {
            emptyList()
        }

        val provider = when (forceProvider) {
            "GEMINI", "FIREBASE_AI" -> "FIREBASE_AI"
            "OPENAI_COMPAT" -> "OPENAI_COMPAT"
            else -> if (settings.aiProvider == "OPENAI_COMPAT") "OPENAI_COMPAT" else "FIREBASE_AI"
        }

        val start = System.currentTimeMillis()
        val result = if (provider == "FIREBASE_AI") {
            val userGeminiKey = repo.secureStore.getSecret(SecureKeyStore.KEY_GEMINI_API)
            val firebaseReady = isFirebaseReady()

            if (!firebaseReady) {
                if (userGeminiKey.isNotBlank()) {
                    callDirectGeminiApi(userGeminiKey, settings.aiTimeoutSec, historyPairs, cleanPrompt)
                } else {
                    AiReplyResult(
                        false,
                        "Firebase belum aktif di APK ini (file app/google-services.json tidak ikut ter-bundle saat build GitHub Actions).\n\nSolusi cepat:\n1) Masukkan Gemini API Key pribadi di kolom \"Fallback Gemini API Key\" di bawah (otomatis memakai gemini-3.5-flash-lite), ATAU\n2) Pastikan app/google-services.json ada di repo GitHub lalu rebuild APK.",
                        "FIREBASE_AI",
                        DIRECT_GEMINI_MODEL_ID
                    )
                }
            } else {
                val fbRes = callFirebaseAiStreaming(historyPairs, cleanPrompt, onStreamChunk)
                if (!fbRes.success && userGeminiKey.isNotBlank()) {
                    repo.log("WARN", "AiEngine", "Firebase AI gagal (${fbRes.text.take(120)}); mencoba fallback dengan Gemini API Key pengguna.")
                    val directRes = callDirectGeminiApi(userGeminiKey, settings.aiTimeoutSec, historyPairs, cleanPrompt)
                    if (directRes.success) {
                        directRes
                    } else {
                        AiReplyResult(
                            false,
                            "${fbRes.text}\nFallback API Key juga gagal: ${directRes.text}",
                            "GEMINI_DIRECT",
                            directRes.modelUsed.ifBlank { DIRECT_GEMINI_MODEL_ID }
                        )
                    }
                } else {
                    fbRes
                }
            }
        } else {
            val customKey = repo.secureStore.getSecret(SecureKeyStore.KEY_CUSTOM_AI_API)
            val customRes = callOpenAiCompatible(
                customKey = customKey,
                customBaseUrl = settings.aiCustomBaseUrl,
                customModel = settings.aiCustomModel,
                timeoutSec = settings.aiTimeoutSec,
                history = historyPairs,
                prompt = cleanPrompt
            )
            if (!customRes.success && settings.aiFallbackEnabled) {
                repo.log("WARN", "AiEngine", "Provider sekunder gagal; fallback ke Firebase AI Logic.")
                callFirebaseAiStreaming(historyPairs, cleanPrompt, onStreamChunk)
            } else {
                customRes
            }
        }

        val elapsed = System.currentTimeMillis() - start
        if (result.success && settings.aiMemoryMessages > 0) {
            repo.appendChatMemory(chatJid, "user", cleanPrompt)
            repo.appendChatMemory(chatJid, "model", result.text)
        }
        if (!result.success) {
            repo.log("ERROR", "AiEngine", "Permintaan AI gagal [${result.providerUsed}/${result.modelUsed}]: ${result.text}")
        }
        return result.copy(latencyMs = elapsed)
    }

    private fun isFirebaseReady(): Boolean =
        runCatching { FirebaseApp.getInstance() }.isSuccess

    private fun isTransientAiFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val message = e.message.orEmpty().lowercase()
            if ("app check" in message || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(message) ||
                TRANSIENT_SERVER_ERROR_PHRASES.any { phrase -> phrase in message }
        }
        return false
    }

    private suspend fun callFirebaseAiStreaming(
        historyPairs: List<Pair<String, String>>,
        prompt: String,
        onStreamChunk: ((String) -> Unit)?
    ): AiReplyResult {
        val firebaseHistory: List<Content> = historyPairs.map { (role, text) ->
            content(if (role == "model") "model" else "user") { text(text) }
        }

        var usedModel = PRIMARY_MODEL_ID
        return try {
            val fullText = try {
                withTimeout(PRIMARY_TIMEOUT_MS) {
                    streamFromModel(primaryModel, firebaseHistory, prompt, onStreamChunk)
                }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Primary model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
                usedModel = FALLBACK_MODEL_ID
                withTimeout(FALLBACK_TIMEOUT_MS) {
                    streamFromModel(fallbackModel, firebaseHistory, prompt, onStreamChunk)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isTransientAiFailure(e)) {
                    throw e
                }
                Log.w(TAG, "Primary model hit transient error; falling back to $FALLBACK_MODEL_ID", e)
                usedModel = FALLBACK_MODEL_ID
                withTimeout(FALLBACK_TIMEOUT_MS) {
                    streamFromModel(fallbackModel, firebaseHistory, prompt, onStreamChunk)
                }
            }

            if (fullText.isNotBlank()) {
                AiReplyResult(true, fullText.trim(), "FIREBASE_AI", usedModel)
            } else {
                AiReplyResult(false, "Gemini mengembalikan respons kosong.", "FIREBASE_AI", usedModel)
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Firebase AI generation timed out after fallback", e)
            AiReplyResult(false, "Permintaan Gemini timeout. Silakan coba lagi.", "FIREBASE_AI", usedModel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI generation failed", e)
            val rawMsg = e.localizedMessage ?: e.message ?: e.javaClass.simpleName
            val lower = rawMsg.lowercase()
            val guidance = when {
                "app check" in lower || "403" in lower || "unregistered" in lower || "too many attempts" in lower ->
                    "$rawMsg\n\nSolusi: Untuk APK sideload/GitHub Actions, daftarkan Debug Token App Check (lihat di menu AI Settings) di Firebase Console, atau masukkan Gemini API Key pribadi di AI Settings."
                "not found" in lower || "404" in lower ->
                    "$rawMsg\n\nModel $usedModel belum tersedia pada proyek Firebase ini. Coba isi Gemini API Key pribadi di AI Settings."
                else -> "${e.javaClass.simpleName}: $rawMsg"
            }
            AiReplyResult(false, guidance, "FIREBASE_AI", usedModel)
        }
    }

    private suspend fun callDirectGeminiApi(
        apiKey: String,
        timeoutSec: Int,
        history: List<Pair<String, String>>,
        prompt: String
    ): AiReplyResult = withContext(Dispatchers.IO) {
        val client = OkHttpClient.Builder()
            .connectTimeout(timeoutSec.coerceIn(10, 90).toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.coerceIn(10, 90).toLong(), TimeUnit.SECONDS)
            .build()

        val contents = JSONArray()
        history.forEach { (role, text) ->
            contents.put(
                JSONObject()
                    .put("role", if (role == "model") "model" else "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
        )

        val bodyJson = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Anda adalah asisten NEXUS WhatsApp Bot. Jawab ringkas, jelas, dan ramah dalam bahasa pengguna."))))
            .put("contents", contents)

        var lastError = "Tidak ada respons dari Gemini REST."
        var lastModel = DIRECT_GEMINI_MODEL_ID

        for (modelId in DIRECT_GEMINI_MODELS) {
            lastModel = modelId
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"
            val req = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey.trim())
                .post(bodyJson.toString().toRequestBody(jsonMedia))
                .build()

            try {
                client.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errMsg = extractJsonError(raw)
                        lastError = "Gemini REST HTTP ${resp.code} ($modelId): $errMsg"
                        // Retry next model only for missing model / transient overload
                        if (resp.code in setOf(404, 429, 503, 504)) {
                            Log.w(TAG, "Direct Gemini model $modelId returned ${resp.code}, trying next fallback.")
                            return@use
                        }
                        return@withContext AiReplyResult(false, lastError, "GEMINI_DIRECT", modelId)
                    }
                    val root = JSONObject(raw)
                    val text = root.optJSONArray("candidates")
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text")
                        .orEmpty()
                    return@withContext if (text.isBlank()) {
                        AiReplyResult(false, "Gemini REST ($modelId) mengembalikan respons kosong.", "GEMINI_DIRECT", modelId)
                    } else {
                        AiReplyResult(true, text.trim(), "GEMINI_DIRECT", modelId)
                    }
                }
            } catch (e: Exception) {
                lastError = "Koneksi Gemini REST gagal ($modelId): ${e.message}"
                return@withContext AiReplyResult(false, lastError, "GEMINI_DIRECT", modelId)
            }
        }
        AiReplyResult(false, lastError, "GEMINI_DIRECT", lastModel)
    }

    private suspend fun streamFromModel(
        model: GenerativeModel,
        history: List<Content>,
        prompt: String,
        onStreamChunk: ((String) -> Unit)?
    ): String {
        val chat = model.startChat(history = history)
        val buffer = StringBuilder()
        chat.sendMessageStream(prompt).collect { chunk ->
            val delta = chunk.text
            if (!delta.isNullOrEmpty()) {
                buffer.append(delta)
                onStreamChunk?.invoke(buffer.toString())
            }
        }
        return buffer.toString()
    }

    suspend fun resetMemory(chatJid: String) {
        repo.resetChatMemory(chatJid)
        repo.log("INFO", "AiEngine", "Memori percakapan AI direset.")
    }

    private suspend fun callOpenAiCompatible(
        customKey: String,
        customBaseUrl: String,
        customModel: String,
        timeoutSec: Int,
        history: List<Pair<String, String>>,
        prompt: String
    ): AiReplyResult = withContext(Dispatchers.IO) {
        if (customKey.isBlank()) {
            return@withContext AiReplyResult(false, "API Key provider OpenAI-compatible belum diatur di AI Settings.")
        }
        val base = customBaseUrl.trim().trimEnd('/')
        if (!SecurityUtils.isValidExternalUrl(base)) {
            return@withContext AiReplyResult(false, "Base URL provider AI tidak valid.")
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(timeoutSec.coerceIn(5, 90).toLong(), TimeUnit.SECONDS)
            .readTimeout(timeoutSec.coerceIn(5, 90).toLong(), TimeUnit.SECONDS)
            .build()

        val messages = JSONArray()
        history.forEach { (role, text) ->
            messages.put(JSONObject().put("role", if (role == "model") "assistant" else "user").put("content", text))
        }
        messages.put(JSONObject().put("role", "user").put("content", prompt))
        val model = customModel.trim().ifBlank { "gpt-4o-mini" }
        val bodyJson = JSONObject()
            .put("model", model)
            .put("messages", messages)
        val req = Request.Builder()
            .url("$base/chat/completions")
            .addHeader("Authorization", "Bearer $customKey")
            .post(bodyJson.toString().toRequestBody(jsonMedia))
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext AiReplyResult(false, "Provider HTTP ${resp.code}: ${extractJsonError(raw)}")
                }
                val root = JSONObject(raw)
                val text = root.optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content")
                    .orEmpty()
                if (text.isBlank()) {
                    AiReplyResult(false, "Provider AI mengembalikan respons kosong.")
                } else {
                    AiReplyResult(true, text.trim(), "OPENAI_COMPAT", model)
                }
            }
        } catch (e: Exception) {
            AiReplyResult(false, "Koneksi ke provider AI gagal: ${e.message}")
        }
    }

    private fun extractJsonError(raw: String): String {
        return try {
            val obj = JSONObject(raw)
            obj.optJSONObject("error")?.optString("message")
                ?.ifBlank { obj.optString("message") }
                ?: raw.take(180)
        } catch (_: Exception) {
            raw.take(180)
        }
    }
}
