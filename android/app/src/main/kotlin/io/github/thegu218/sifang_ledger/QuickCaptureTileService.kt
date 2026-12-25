package io.github.thegu218.sifang_ledger

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * 下拉通知栏快捷磁贴：
 * - 若无障碍已开启且为 Android 11+：收起下拉栏后直接内存截屏离线识图并弹悬浮窗
 * - 若未开启无障碍：直接拉起私房记账主界面
 */
class QuickCaptureTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (PaymentAccessibilityService.isRunning()) {
                Tile.STATE_ACTIVE
            } else {
                Tile.STATE_INACTIVE
            }
            label = "私房识图记账"
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val service = PaymentAccessibilityService.getInstance()
        if (service != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            PaymentOverlayController.canDrawOverlays(this)
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                try {
                    @Suppress("DEPRECATION")
                    sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
                } catch (_: Exception) {
                    // 忽略权限限制
                }
            }
            Toast.makeText(this, "正在识别当前屏幕...", Toast.LENGTH_SHORT).show()
            Handler(Looper.getMainLooper()).postDelayed({
                service.triggerManualScreenOcr()
            }, 600L)
            return
        }

        // 未开无障碍时直接打开私房记账主界面
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launchIntent)
        }
    }
}
