package com.campus.autologin.data

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量日志缓存（最多保留最近 80 条），主界面与下拉快捷磁贴共享记录。
 */
class LogStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun append(message: String) {
        val timestamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = "[$timestamp] $message"
        val current = getLines().toMutableList()
        current.add(entry)
        val trimmed = if (current.size > MAX_LINES) {
            current.takeLast(MAX_LINES)
        } else {
            current
        }
        prefs.edit().putString(KEY_LOGS, trimmed.joinToString("\n")).apply()
    }

    @Synchronized
    fun getLines(): List<String> {
        val raw = prefs.getString(KEY_LOGS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").filter { it.isNotBlank() }
    }

    @Synchronized
    fun getFormattedText(): String = getLines().joinToString("\n")

    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_LOGS).apply()
    }

    companion object {
        private const val PREFS_NAME = "campus_login_logs"
        private const val KEY_LOGS = "recent_logs"
        private const val MAX_LINES = 80
    }
}
