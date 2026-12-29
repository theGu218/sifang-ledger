package io.github.thegu218.sifang_ledger

import android.content.Context
import android.os.Build
import io.github.thegu218.sifang_ledger.bridge.LedgerV2Bridge
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动记账本地配置与内存级诊断日志（不写日志文件，绝不上传）
 */
object AutoCapturePrefs {
    private const val PREF_NAME = "sifang_auto_capture_prefs"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_WINDOW_CAPTURE = "window_capture"
    private const val KEY_V2_GATE_ACTIVE = "v2_gate_active"
    // 关闭再打开也不能让之前排队的识别恢复执行。所有入口都在主线程。
    internal var approvalVersion = 0L
        private set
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
        if (isEnabled(context) == enabled) return
        val edit = prefs(context).edit().putBoolean(KEY_ENABLED, enabled)
        if (!enabled) edit.remove(KEY_WINDOW_CAPTURE)
        edit.apply()
        approvalVersion++
        PaymentOverlayController.dismissAutomatic(context)
    }

    internal fun canCaptureWindow(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 34 && isEnabled(context) &&
            prefs(context).getBoolean(KEY_WINDOW_CAPTURE, false)

    internal fun setWindowCapture(context: Context, enabled: Boolean) {
        val allowed = enabled && Build.VERSION.SDK_INT >= 34 && isEnabled(context)
        if (canCaptureWindow(context) == allowed) return
        prefs(context).edit().putBoolean(KEY_WINDOW_CAPTURE, allowed).apply()
        approvalVersion++
        PaymentOverlayController.dismissAutomatic(context)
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

    /** 标记新账本 v2 门禁已接管；启用后禁止旧直写通道绕过 v2 规则写入旧库。 */
    fun isV2GateActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_V2_GATE_ACTIVE, false)

    fun setV2GateActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_V2_GATE_ACTIVE, active).apply()
    }

    /** 只要 v2 门禁已启用，或磁盘上已存在 v2 账本/升级标记，就一律封口旧直写通道。 */
    fun isLegacyWriterBlocked(context: Context): Boolean {
        val app = context.applicationContext
        return isV2GateActive(app) ||
            LedgerV2Database.defaultFile(app).exists() ||
            LedgerV2Bridge.defaultMarkerFile(app).exists()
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
