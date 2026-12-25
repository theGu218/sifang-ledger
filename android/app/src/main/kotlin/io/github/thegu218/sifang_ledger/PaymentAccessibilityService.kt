package io.github.thegu218.sifang_ledger

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference

/**
 * 离线自动记账无障碍服务：
 * 1. 仅监听支付宝(com.eg.android.AlipayGphone)与微信(com.tencent.mm)
 * 2. 优先直接读取界面文字节点（零开销、瞬时响应）
 * 3. 若遇微信等隐藏金额控件的支付结果页，在 Android 11+ 上走无障碍内存截屏 + 内置离线中文 OCR，识图后即焚
 */
class PaymentAccessibilityService : AccessibilityService() {

    companion object {
        private const val PKG_ALIPAY = "com.eg.android.AlipayGphone"
        private const val PKG_WECHAT = "com.tencent.mm"

        @Volatile
        private var serviceRef: WeakReference<PaymentAccessibilityService>? = null

        fun isRunning(): Boolean = serviceRef?.get() != null

        fun getInstance(): PaymentAccessibilityService? = serviceRef?.get()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var debounceRunnable: Runnable? = null

    private var lastClassName: String = ""
    private var lastSignature: String = ""
    private var lastCaptureElapsedMs: Long = 0L
    private var lastOcrElapsedMs: Long = 0L
    private var ocrInFlight: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceRef = WeakReference(this)
        AutoCapturePrefs.addLog("无障碍自动记账服务已启动")
    }

    override fun onDestroy() {
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        if (serviceRef?.get() === this) {
            serviceRef = null
        }
        AutoCapturePrefs.addLog("无障碍自动记账服务已停止")
        super.onDestroy()
    }

    override fun onInterrupt() {
        // 无需额外处理
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!AutoCapturePrefs.isEnabled(this)) return

        val pkg = event.packageName?.toString() ?: return
        if (pkg != PKG_ALIPAY && pkg != PKG_WECHAT) return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString() ?: ""
            if (cls.isNotBlank()) {
                lastClassName = cls
            }
        }

        // 防抖 420ms，等待支付结果页动画渲染完毕再读取
        debounceRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable { inspectCurrentWindow(pkg) }
        debounceRunnable = task
        mainHandler.postDelayed(task, 420L)
    }

    /**
     * 供下拉快捷磁贴主动调用：立即对当前屏幕做一次离线内存截屏识图并弹窗
     */
    fun triggerManualScreenOcr() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            AutoCapturePrefs.addLog("当前安卓版本低于 11，不支持无障碍内存截屏")
            return
        }
        captureViaMemoryOcr(
            packageHint = "",
            requireSuccessSignal = false,
            bypassCooldown = true,
        )
    }

    private fun inspectCurrentWindow(pkg: String) {
        val root = rootInActiveWindow ?: return
        val collected = StringBuilder()
        collectNodeText(root, collected, depth = 0, maxDepth = 18)
        val nodeText = collected.toString().trim()

        // 通道 1：优先尝试直接从无障碍文字节点解析（支付宝通常 50ms 内秒出）
        if (nodeText.isNotEmpty()) {
            val direct = PaymentTextParser.parse(
                rawText = nodeText,
                packageHint = pkg,
                requireSuccessSignal = true,
            )
            if (direct != null) {
                handleParsedPayment(direct, via = "节点直读")
                return
            }
        }

        // 通道 2：若当前处于支付结果页特征画面（如微信隐藏金额控件），自动启用 Android 11+ 内存截屏 + 本地离线中文 OCR
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && looksLikePaymentResultScreen(pkg, lastClassName, nodeText)) {
            captureViaMemoryOcr(
                packageHint = pkg,
                requireSuccessSignal = true,
                bypassCooldown = false,
            )
        }
    }

    private fun looksLikePaymentResultScreen(pkg: String, cls: String, nodeText: String): Boolean {
        if (PaymentTextParser.hasSuccessSignal(nodeText)) return true
        val lowerCls = cls.lowercase()
        if (pkg == PKG_WECHAT) {
            return lowerCls.contains("paidorder") ||
                lowerCls.contains("remittanceresult") ||
                lowerCls.contains("payresult") ||
                lowerCls.contains("paysuccess") ||
                lowerCls.contains("walletorder")
        }
        if (pkg == PKG_ALIPAY) {
            return lowerCls.contains("payresult") ||
                lowerCls.contains("paysuccess") ||
                lowerCls.contains("cashier") && nodeText.contains("完成")
        }
        return false
    }

    private fun captureViaMemoryOcr(
        packageHint: String,
        requireSuccessSignal: Boolean,
        bypassCooldown: Boolean,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val now = SystemClock.elapsedRealtime()
        if (ocrInFlight) return
        if (!bypassCooldown && now - lastOcrElapsedMs < 2500L) return

        ocrInFlight = true
        lastOcrElapsedMs = now
        AutoCapturePrefs.addLog("触发 Android 11+ 内存截屏离线 OCR...")

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hardwareBuffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        var softwareBitmap: Bitmap? = null
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            softwareBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                        } catch (e: Exception) {
                            AutoCapturePrefs.addLog("内存截屏转换失败: ${e.message}")
                        } finally {
                            hardwareBuffer.close()
                        }

                        val bmp = softwareBitmap
                        if (bmp == null) {
                            ocrInFlight = false
                            return
                        }

                        OfflineOcrHelper.recognizeBitmapAndRecycle(
                            bitmap = bmp,
                            onComplete = { text, elapsedMs ->
                                ocrInFlight = false
                                AutoCapturePrefs.addLog("离线 OCR 完成 (${elapsedMs}ms)")
                                val parsed = PaymentTextParser.parse(
                                    rawText = text,
                                    packageHint = packageHint,
                                    requireSuccessSignal = requireSuccessSignal,
                                )
                                if (parsed != null) {
                                    handleParsedPayment(parsed, via = "离线OCR")
                                } else {
                                    AutoCapturePrefs.addLog("OCR 未命中有效消费结果页")
                                }
                            },
                            onError = { err ->
                                ocrInFlight = false
                                AutoCapturePrefs.addLog("离线 OCR 出错: $err")
                            },
                        )
                    }

                    override fun onFailure(errorCode: Int) {
                        ocrInFlight = false
                        AutoCapturePrefs.addLog("系统拒绝内存截屏 (code=$errorCode)")
                    }
                },
            )
        } catch (e: Exception) {
            ocrInFlight = false
            AutoCapturePrefs.addLog("调用截屏异常: ${e.message}")
        }
    }

    private fun handleParsedPayment(payment: NativeParsedPayment, via: String) {
        val signature = "${payment.platformCode}:${payment.typeCode}:${payment.amountCents}:${payment.payee}"
        val now = SystemClock.elapsedRealtime()
        // 15 秒内同一笔支付成功页不重复弹窗
        if (signature == lastSignature && now - lastCaptureElapsedMs < 15_000L) {
            return
        }
        lastSignature = signature
        lastCaptureElapsedMs = now

        AutoCapturePrefs.addLog(
            "[$via] 命中 ${payment.platformLabel} ¥${PaymentTextParser.formatYuan(payment.amountCents)} · ${payment.payee.ifBlank { "未知收款方" }}",
        )

        val draft = NativeLedgerWriter.buildDraft(this, payment) ?: return
        PaymentOverlayController.show(this, draft)
    }

    private fun collectNodeText(
        node: AccessibilityNodeInfo?,
        out: StringBuilder,
        depth: Int,
        maxDepth: Int,
    ) {
        if (node == null || depth > maxDepth || out.length > 4000) return
        val text = node.text?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            out.append(text).append('\n')
        } else {
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc.length <= 60) {
                out.append(desc).append('\n')
            }
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            val child = node.getChild(i)
            if (child != null) {
                collectNodeText(child, out, depth + 1, maxDepth)
            }
        }
    }
}
