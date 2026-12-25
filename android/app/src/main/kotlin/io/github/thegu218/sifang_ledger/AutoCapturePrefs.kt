package io.github.thegu218.sifang_ledger

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动记账本地配置与内存级诊断日志（不写日志文件，绝不上传）
 */
object AutoCapturePrefs {
    private const val PREF_NAME = "sifang_auto_capture_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_POPUP_MODE = "popup_mode"
    private const val KEY_COUNTDOWN_SECONDS = "countdown_seconds"
    private const val KEY_DB_PATH = "db_path"

    const val MODE_COUNTDOWN = "countdown"
    const val MODE_MANUAL = "manual"

    private val logLock = Any()
    private val logs = ArrayDeque<String>(32)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun getPopupMode(context: Context): String =
        prefs(context).getString(KEY_POPUP_MODE, MODE_COUNTDOWN) ?: MODE_COUNTDOWN

    fun setPopupMode(context: Context, mode: String) {
        val safe = if (mode == MODE_MANUAL) MODE_MANUAL else MODE_COUNTDOWN
        prefs(context).edit().putString(KEY_POPUP_MODE, safe).apply()
    }

    fun getCountdownSeconds(context: Context): Int =
        prefs(context).getInt(KEY_COUNTDOWN_SECONDS, 5).coerceIn(3, 15)

    fun setCountdownSeconds(context: Context, seconds: Int) {
        prefs(context).edit().putInt(KEY_COUNTDOWN_SECONDS, seconds.coerceIn(3, 15)).apply()
    }

    fun getDbPath(context: Context): String {
        val saved = prefs(context).getString(KEY_DB_PATH, null)
        if (!saved.isNullOrBlank()) return saved
        return context.applicationContext.getDatabasePath("sifang_ledger.db").absolutePath
    }

    fun setDbPath(context: Context, path: String) {
        if (path.isNotBlank()) {
            prefs(context).edit().putString(KEY_DB_PATH, path).apply()
        }
    }

    fun addLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
        synchronized(logLock) {
            if (logs.size >= 30) {
                logs.removeFirst()
            }
            logs.addLast("[$time] $message")
        }
    }

    fun getLogs(): List<String> = synchronized(logLock) {
        logs.toList().reversed()
    }

    fun clearLogs() = synchronized(logLock) {
        logs.clear()
    }
}
