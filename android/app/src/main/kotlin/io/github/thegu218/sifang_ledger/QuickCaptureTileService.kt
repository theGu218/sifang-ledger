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
 * - 若未开启无障碍或新账本门禁已接管：直接拉起私房记账并直达相册选图识图（免后台权限）
 * - 若旧模式且无障碍已开启、Android 11+：收起下拉栏后内存截屏离线识图
 */
class QuickCaptureTileService : TileService() {

    companion object {
        /** 构造直达相册选图识图页的启动 Intent，供磁贴点击与单测复用。 */
        internal fun buildQuickPickIntent(context: android.content.Context): Intent =
            Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_QUICK_PICK_IMAGE
                putExtra(MainActivity.EXTRA_QUICK_PICK_IMAGE, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
    }

    override fun onStartListening() {
        super.onStartListening()
        qsTile?.apply {
            state = if (PaymentAccessibilityService.isRunning() && !AutoCapturePrefs.isLegacyWriterBlocked(this@QuickCaptureTileService)) {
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
            PaymentOverlayController.canDrawOverlays(this) &&
            !AutoCapturePrefs.isLegacyWriterBlocked(this)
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

        // 未开无障碍（或 v2 门禁接管阶段）时直达私房记账相册选图识图入口
        val launchIntent = buildQuickPickIntent(this)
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
