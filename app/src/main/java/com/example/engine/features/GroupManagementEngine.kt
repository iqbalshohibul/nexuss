package com.example.engine.features

import com.example.data.local.GroupRuleEntity
import com.example.data.repository.NexusRepository
import com.example.engine.core.IncomingWaEvent
import com.example.engine.core.WhatsAppBackendClient
import java.util.concurrent.ConcurrentHashMap

data class ModerationDecision(
    val violated: Boolean,
    val rule: String = "",
    val action: String = "NONE",
    val reason: String = ""
)

/**
 * Group Management Engine enforcing anti-link, anti-spam, anti-flood, anti-sticker-spam,
 * welcome/goodbye templates, and strict admin/bot-admin verification before backend calls.
 */
class GroupManagementEngine(
    private val repo: NexusRepository,
    private val backend: WhatsAppBackendClient
) {
    private val linkRegex = Regex("(?i)(https?://|www\\.|chat\\.whatsapp\\.com/|wa\\.me/|t\\.me/)\\S+")
    private val messageWindows = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val stickerWindows = ConcurrentHashMap<String, ArrayDeque<Long>>()

    suspend fun evaluateMessage(event: IncomingWaEvent): ModerationDecision {
        val settings = repo.getSettings()
        if (!settings.botEnabled || !settings.groupEnabled || !event.isGroup) {
            return ModerationDecision(false)
        }
        if (event.isSenderAdmin) return ModerationDecision(false)

        val rule = repo.getGroupRule(event.chatJid) ?: return ModerationDecision(false)
        val now = event.timestamp
        val key = "${event.chatJid}|${event.senderJid}"

        if (rule.antiLink && linkRegex.containsMatchIn(event.text + " " + event.caption)) {
            repo.log("SECURITY", "GroupMod", "Anti-Link terpicu di grup (${rule.groupName}).")
            return ModerationDecision(true, "ANTI_LINK", "WARN_DELETE", "Tautan tidak diizinkan oleh aturan grup.")
        }

        if (rule.antiStickerSpam && event.messageType.equals("STICKER", ignoreCase = true)) {
            if (isOverWindow(stickerWindows, key, rule.maxStickersPerWindow, 10_000L, now)) {
                repo.log("WARN", "GroupMod", "Anti-Sticker-Spam terpicu (${rule.groupName}).")
                return ModerationDecision(true, "ANTI_STICKER_SPAM", "MUTE", "Terlalu banyak sticker dalam 10 detik.")
            }
        }

        if (rule.antiSpam || rule.antiFlood) {
            val threshold = if (rule.antiFlood) rule.maxMessagesPerWindow else rule.maxMessagesPerWindow + 2
            if (isOverWindow(messageWindows, key, threshold, 8_000L, now)) {
                repo.log("WARN", "GroupMod", "Anti-Spam/Flood terpicu (${rule.groupName}).")
                return ModerationDecision(true, "ANTI_FLOOD", "WARN", "Terlalu banyak pesan beruntun.")
            }
        }

        return ModerationDecision(false)
    }

    suspend fun executeAdminAction(
        action: String,
        groupJid: String,
        targets: List<String>,
        value: String,
        isBotAdmin: Boolean,
        isCallerAdmin: Boolean
    ): Pair<Boolean, String> {
        if (!isCallerAdmin) {
            return false to "Akses ditolak: hanya Admin Grup yang dapat menjalankan perintah ini."
        }
        if (!isBotAdmin) {
            return false to "Bot bukan Admin Grup. Jadikan bot sebagai admin terlebih dahulu."
        }
        if (groupJid.isBlank()) {
            return false to "JID grup tidak valid."
        }
        if (action in setOf("kick", "add", "promote", "demote", "mute", "unmute") && targets.isEmpty()) {
            return false to "Target anggota tidak valid atau belum ditentukan."
        }
        val res = backend.performGroupAction(action, groupJid, targets, value)
        if (!res.ok) {
            return false to "Server WhatsApp/backend menolak tindakan $action: ${res.message}"
        }
        repo.log("INFO", "GroupMod", "Tindakan grup '$action' berhasil dieksekusi.")
        return true to "Tindakan '$action' berhasil."
    }

    suspend fun upsertRule(rule: GroupRuleEntity) {
        repo.saveGroupRule(rule)
    }

    private fun isOverWindow(
        map: ConcurrentHashMap<String, ArrayDeque<Long>>,
        key: String,
        limit: Int,
        windowMs: Long,
        nowMs: Long
    ): Boolean {
        val q = map.computeIfAbsent(key) { ArrayDeque() }
        synchronized(q) {
            val cutoff = nowMs - windowMs
            while (q.isNotEmpty() && q.first() <= cutoff) q.removeFirst()
            q.addLast(nowMs)
            return q.size > limit.coerceAtLeast(2)
        }
    }
}
