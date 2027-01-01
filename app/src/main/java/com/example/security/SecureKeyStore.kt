package com.example.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts sensitive runtime secrets (AI API keys, backend Bearer tokens, session tokens)
 * using Android Keystore backed AES-256-GCM. Secrets are never persisted in plaintext.
 */
class SecureKeyStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val memoryFallback = mutableMapOf<String, String>()

    @Synchronized
    fun putSecret(key: String, value: String) {
        if (value.isEmpty()) {
            removeSecret(key)
            return
        }
        val secretKey = getOrCreateKey()
        if (secretKey == null) {
            // Robolectric / non-Keystore JVM test fallback stays strictly in memory.
            memoryFallback[key] = value
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
        prefs.edit().putString(key, encoded).apply()
    }

    @Synchronized
    fun getSecret(key: String): String {
        val secretKey = getOrCreateKey() ?: return memoryFallback[key].orEmpty()
        val encoded = prefs.getString(key, null) ?: return ""
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= IV_LENGTH) return ""
            val iv = combined.copyOfRange(0, IV_LENGTH)
            val ciphertext = combined.copyOfRange(IV_LENGTH, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    @Synchronized
    fun removeSecret(key: String) {
        memoryFallback.remove(key)
        prefs.edit().remove(key).apply()
    }

    fun hasSecret(key: String): Boolean = getSecret(key).isNotBlank()

    /**
     * Returns the stored backend Bearer token, or generates and persists a cryptographically
     * strong 32-byte URL-safe token on first run for authenticating the embedded local server.
     */
    @Synchronized
    fun getOrCreateBackendAuthToken(): String {
        val existing = getSecret(KEY_BACKEND_TOKEN)
        if (existing.isNotBlank()) return existing
        val randomBytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(randomBytes)
        val generated = Base64.encodeToString(randomBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        putSecret(KEY_BACKEND_TOKEN, generated)
        return generated
    }

    private fun getOrCreateKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGenerator.init(spec)
            keyGenerator.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val PREFS_NAME = "nexus_secure_vault"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "nexus_bot_master_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_LENGTH_BITS = 128

        const val KEY_GEMINI_API = "gemini_api_key"
        const val KEY_CUSTOM_AI_API = "custom_ai_api_key"
        const val KEY_BACKEND_TOKEN = "backend_bearer_token"
        const val KEY_WHATSAPP_SESSION_TOKEN = "wa_session_token"
    }
}
