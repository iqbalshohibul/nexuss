package com.example.data.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Centralized Western Indonesia Time (WIB / Asia/Jakarta, UTC+7) formatter
 * used across logs, Anti-Delete, Anti-Edit, ViewOnce alerts, and UI screens.
 */
object WibTime {
    val ZONE_WIB: TimeZone = TimeZone.getTimeZone("Asia/Jakarta")
    private val LOCALE_ID = Locale("id", "ID")

    fun formatDateTime(epochMs: Long = System.currentTimeMillis()): String {
        val ts = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        val fmt = SimpleDateFormat("dd MMM HH:mm:ss", LOCALE_ID).apply { timeZone = ZONE_WIB }
        return "${fmt.format(Date(ts))} WIB"
    }

    fun formatShortDateTime(epochMs: Long = System.currentTimeMillis()): String {
        val ts = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        val fmt = SimpleDateFormat("dd MMM HH:mm", LOCALE_ID).apply { timeZone = ZONE_WIB }
        return "${fmt.format(Date(ts))} WIB"
    }

    fun formatTime(epochMs: Long = System.currentTimeMillis()): String {
        val ts = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        val fmt = SimpleDateFormat("HH:mm:ss", LOCALE_ID).apply { timeZone = ZONE_WIB }
        return "${fmt.format(Date(ts))} WIB"
    }

    fun formatFullDateTime(epochMs: Long = System.currentTimeMillis()): String {
        val ts = if (epochMs > 0L) epochMs else System.currentTimeMillis()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", LOCALE_ID).apply { timeZone = ZONE_WIB }
        return "${fmt.format(Date(ts))} WIB"
    }
}
