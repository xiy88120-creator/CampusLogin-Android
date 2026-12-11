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

    fun append(message: String) {
        synchronized(LOCK) {
            val timestamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val entry = "[$timestamp] $message"
            val current = getLines().toMutableList()
            current.add(entry)
            val trimmed = if (current.size > MAX_LINES) current.takeLast(MAX_LINES) else current
            // 用 commit 保证写入顺序：多个组件（服务/界面/磁贴/小组件）会并发写日志，
            // apply 是异步的，容易出现后写的被先写的覆盖、日志整段消失。
            prefs.edit().putString(KEY_LOGS, trimmed.joinToString("\n")).commit()
        }
    }

    fun getLines(): List<String> = synchronized(LOCK) {
        val raw = prefs.getString(KEY_LOGS, "").orEmpty()
        if (raw.isBlank()) return@synchronized emptyList()
        raw.split("\n").filter { it.isNotBlank() }
    }

    fun getFormattedText(): String = getLines().joinToString("\n")

    fun clear() {
        synchronized(LOCK) { prefs.edit().remove(KEY_LOGS).commit() }
    }

    companion object {
        /** 进程级锁：LogStore 会被各个组件各 new 一个，实例级锁等于没有锁。 */
        private val LOCK = Any()
        private const val PREFS_NAME = "campus_login_logs"
        private const val KEY_LOGS = "recent_logs"
        private const val MAX_LINES = 80
    }
}
