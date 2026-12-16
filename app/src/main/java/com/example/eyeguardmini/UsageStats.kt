package com.example.eyeguardmini

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ringkasan sederhana untuk orang tua: berapa kali layar diblokir per hari
 * dan berapa lama wajah berada terlalu dekat.
 */
object UsageStats {

    private const val KEY_DATE = "stats_date"
    private const val KEY_COUNT = "stats_today_count"
    private const val KEY_NEAR_MS = "stats_today_near_ms"
    private const val KEY_HISTORY = "stats_history"
    private const val MAX_HISTORY_ENTRIES = 14

    data class Today(val blocks: Int, val nearMs: Long)

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(EyeGuardPrefs.PREFS, Context.MODE_PRIVATE)

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    /** Pindahkan angka hari sebelumnya ke riwayat, lalu mulai hari baru dari nol. */
    private fun ensureCurrentDay(p: SharedPreferences) {
        val today = todayKey()
        val stored = p.getString(KEY_DATE, null)
        if (stored == today) return
        val previousCount = p.getInt(KEY_COUNT, 0)
        if (stored != null && previousCount > 0) {
            pushHistory(p, stored, previousCount)
        }
        p.edit()
            .putString(KEY_DATE, today)
            .putInt(KEY_COUNT, 0)
            .putLong(KEY_NEAR_MS, 0)
            .apply()
    }

    private fun pushHistory(p: SharedPreferences, day: String, count: Int) {
        val map = readHistory(p)
        map[day] = count
        val trimmed = map.entries
            .sortedByDescending { it.key }
            .take(MAX_HISTORY_ENTRIES)
            .joinToString(";") { "${it.key}=${it.value}" }
        p.edit().putString(KEY_HISTORY, trimmed).apply()
    }

    private fun readHistory(p: SharedPreferences): MutableMap<String, Int> {
        val raw = p.getString(KEY_HISTORY, null) ?: return mutableMapOf()
        val map = mutableMapOf<String, Int>()
        raw.split(";").forEach { entry ->
            val parts = entry.split("=")
            if (parts.size == 2) {
                val value = parts[1].toIntOrNull()
                if (value != null) map[parts[0]] = value
            }
        }
        return map
    }

    fun recordBlock(context: Context) {
        val p = prefs(context)
        ensureCurrentDay(p)
        p.edit().putInt(KEY_COUNT, p.getInt(KEY_COUNT, 0) + 1).apply()
    }

    fun addNearMillis(context: Context, millis: Long) {
        if (millis <= 0L) return
        val p = prefs(context)
        ensureCurrentDay(p)
        p.edit().putLong(KEY_NEAR_MS, p.getLong(KEY_NEAR_MS, 0L) + millis).apply()
    }

    fun today(context: Context): Today {
        val p = prefs(context)
        ensureCurrentDay(p)
        return Today(p.getInt(KEY_COUNT, 0), p.getLong(KEY_NEAR_MS, 0L))
    }

    /** Total blokir dalam 7 hari terakhir (termasuk hari ini). */
    fun lastSevenDaysTotal(context: Context): Int {
        val p = prefs(context)
        ensureCurrentDay(p)
        val today = todayKey()
        val map = readHistory(p)
        val previous = map.entries
            .filter { it.key != today }
            .sumOf { it.value }
        return previous + p.getInt(KEY_COUNT, 0)
    }

    fun formatDuration(millis: Long): String {
        val totalSeconds = millis / 1000
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return when {
            minutes <= 0 -> "$seconds detik"
            seconds == 0L -> "$minutes menit"
            else -> "$minutes mnt $seconds dtk"
        }
    }
}
