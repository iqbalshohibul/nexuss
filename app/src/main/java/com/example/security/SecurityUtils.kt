package com.example.security

import java.io.File
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

data class PhoneValidationResult(
    val isValid: Boolean,
    val normalizedDigits: String = "",
    val formattedDisplay: String = "",
    val errorMessage: String? = null
)

/**
 * Centralized input validation, log sanitization, path confinement, SSRF guards,
 * and sliding-window rate limiting.
 */
object SecurityUtils {

    private val NON_DIGITS = Regex("[^0-9]")
    private val API_KEY_PATTERN = Regex("(AIza[0-9A-Za-z_\\-]{16,}|sk-[0-9A-Za-z_\\-]{16,}|ghp_[0-9A-Za-z]{20,})")
    private val BEARER_PATTERN = Regex("(?i)Bearer\\s+[A-Za-z0-9._\\-+/=]+")
    private val PHONE_IN_LOG_PATTERN = Regex("\\+?\\d{10,15}")

    /**
     * Validates international phone numbers including Indonesian (+62 / 08xx) format.
     * whatsmeow PairPhone expects digits only with country code and no leading '+'.
     */
    fun validateAndNormalizePhone(rawInput: String): PhoneValidationResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return PhoneValidationResult(false, errorMessage = "Nomor telepon tidak boleh kosong.")
        }
        var digits = trimmed.replace(NON_DIGITS, "")
        // Convert local Indonesian 08xx notation to 628xx automatically
        if (digits.startsWith("08") && digits.length in 10..14) {
            digits = "62" + digits.substring(1)
        } else if (digits.startsWith("00")) {
            digits = digits.substring(2)
        }
        if (digits.length < 8 || digits.length > 15) {
            return PhoneValidationResult(
                false,
                errorMessage = "Format nomor tidak valid (8-15 digit dengan kode negara, contoh +6281234567890)."
            )
        }
        if (digits.startsWith("0")) {
            return PhoneValidationResult(
                false,
                errorMessage = "Sertakan kode negara (contoh: 62 untuk Indonesia, bukan awalan 0)."
            )
        }
        if (digits.startsWith("62") && digits.length < 10) {
            return PhoneValidationResult(
                false,
                errorMessage = "Nomor Indonesia (+62) minimal 10 digit."
            )
        }
        return PhoneValidationResult(
            isValid = true,
            normalizedDigits = digits,
            formattedDisplay = "+$digits"
        )
    }

    /**
     * Masks API keys, Bearer tokens, and full phone numbers before writing to logs.
     */
    fun sanitizeLog(message: String): String {
        var safe = API_KEY_PATTERN.replace(message, "[REDACTED_KEY]")
        safe = BEARER_PATTERN.replace(safe, "Bearer [REDACTED]")
        safe = PHONE_IN_LOG_PATTERN.replace(safe) { match ->
            val raw = match.value
            if (raw.length >= 10) {
                raw.take(4) + "***" + raw.takeLast(2)
            } else {
                raw
            }
        }
        return safe.take(1000)
    }

    /**
     * Ensures resolved file paths stay strictly inside [baseDir] to prevent path traversal.
     */
    fun resolveSafeChild(baseDir: File, relativeName: String): File {
        val cleaned = relativeName.replace("\\", "/").substringAfterLast('/')
        require(cleaned.isNotBlank() && cleaned != "." && cleaned != "..") {
            "Nama file tidak valid."
        }
        val baseCanonical = baseDir.canonicalFile
        val targetCanonical = File(baseCanonical, cleaned).canonicalFile
        val prefix = baseCanonical.path + File.separator
        if (!targetCanonical.path.startsWith(prefix)) {
            throw SecurityException("Akses path di luar direktori yang diizinkan ditolak.")
        }
        return targetCanonical
    }

    /**
     * Validates external URLs for downloader or custom AI endpoints.
     * Restricts schemes to http/https and optionally blocks loopback/private ranges (SSRF guard).
     */
    fun isValidExternalUrl(rawUrl: String, allowLoopbackForLocalBackend: Boolean = false): Boolean {
        return try {
            val uri = URI(rawUrl.trim())
            val scheme = uri.scheme?.lowercase() ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host?.lowercase() ?: return false
            if (host.isBlank()) return false
            if (allowLoopbackForLocalBackend) {
                if (host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2") {
                    return true
                }
            }
            if (host == "localhost" || host == "127.0.0.1" || host == "169.254.169.254" || host == "::1") {
                return false
            }
            val addr = try {
                InetAddress.getByName(host)
            } catch (_: Exception) {
                // Allow unresolvable DNS hostnames during offline validation; network layer will fail safely.
                return true
            }
            !(addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isAnyLocalAddress)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Validates backend server URLs (allows local Termux loopback HTTP or remote HTTPS).
     */
    fun isValidBackendUrl(rawUrl: String): Pair<Boolean, String?> {
        val trimmed = rawUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) {
            return false to "URL backend belum diatur."
        }
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase() ?: return false to "Gunakan skema http:// atau https://."
            if (scheme != "http" && scheme != "https") {
                return false to "Skema URL harus http atau https."
            }
            val host = uri.host?.lowercase() ?: return false to "Host backend tidak valid."
            val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "10.0.2.2"
            if (scheme == "http" && !isLoopback) {
                return false to "Gunakan HTTPS untuk server remote agar token tidak dikirim tanpa enkripsi."
            }
            true to null
        } catch (_: Exception) {
            false to "Format URL backend tidak valid."
        }
    }
}

/**
 * Simple thread-safe sliding-window rate limiter keyed by sender/chat JID.
 */
class SlidingWindowRateLimiter(
    private val maxRequests: Int,
    private val windowMs: Long
) {
    private val buckets = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun allow(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (maxRequests <= 0 || windowMs <= 0L) return true
        val deque = buckets.computeIfAbsent(key) { ArrayDeque() }
        synchronized(deque) {
            val cutoff = nowMs - windowMs
            while (deque.isNotEmpty() && deque.first() <= cutoff) {
                deque.removeFirst()
            }
            if (deque.size >= maxRequests) {
                return false
            }
            deque.addLast(nowMs)
            return true
        }
    }

    fun clear() {
        buckets.clear()
    }
}
