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

/** 自动识别仅处理指定付款窗口，磁贴是用户主动发起的单次操作。 */
class PaymentAccessibilityService : AccessibilityService() {

    companion object {
        private const val PKG_ALIPAY = "com.eg.android.AlipayGphone"
        private const val PKG_WECHAT = "com.tencent.mm"

        // 无法匹配的版本停止自动识别，后续按真机回放结果维护。
        private val ALIPAY_PAGES = setOf("payresultactivity", "paysuccessactivity")
        private val WECHAT_PAGES = setOf("walletorderinfoui", "walletorderinfo_newui",
            "walletorderinfonewui", "paidorderui", "payresultui", "paysuccessui")

        @Volatile
        private var serviceRef: WeakReference<PaymentAccessibilityService>? = null

        fun isRunning(): Boolean = serviceRef?.get() != null

        fun getInstance(): PaymentAccessibilityService? = serviceRef?.get()
    }

    private data class PaymentWindow(val pkg: String, val id: Int, val name: String, val approval: Long)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var target: PaymentWindow? = null
    private var stopped = false
    private var interruption = 0L
    private var lastSignature: String? = null
    private val clearSignature = Runnable { lastSignature = null }
    private var lastOcrElapsedMs: Long? = null
    private var ocrInFlight = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        stopped = false
        serviceRef = WeakReference(this)
        AutoCapturePrefs.addLog("无障碍自动记账服务已启动")
    }

    private fun cancelPage() {
        pending?.let { mainHandler.removeCallbacks(it) }
        pending = null
        target = null
        PaymentOverlayController.dismissAutomatic(this)
    }

    override fun onInterrupt() {
        interruption++
        cancelPage()
        mainHandler.removeCallbacks(clearSignature)
        lastSignature = null
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    private fun disconnect() {
        if (stopped) return
        stopped = true
        onInterrupt()
        if (serviceRef?.get() === this) serviceRef = null
        AutoCapturePrefs.addLog("无障碍自动记账服务已停止")
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    // 只接受窗口状态事件中的支付结果页特征。普通聊天即使有相同文字也不读取。
    private fun isPaymentPage(pkg: String, name: String): Boolean {
        val page = name.substringAfterLast('.').lowercase()
        return when (pkg) {
            PKG_WECHAT -> page in WECHAT_PAGES
            PKG_ALIPAY -> page in ALIPAY_PAGES
            else -> false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || stopped) return
        val pkg = event.packageName?.toString().orEmpty()
        val id = event.windowId
        if (id < 0 || !AutoCapturePrefs.isEnabled(this) ||
            (pkg != PKG_ALIPAY && pkg != PKG_WECHAT)
        ) {
            cancelPage()
            return
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val name = event.className?.toString().orEmpty()
                if (!isPaymentPage(pkg, name)) return cancelPage()
                val next = PaymentWindow(pkg, id, name, AutoCapturePrefs.approvalVersion)
                // 同一窗口可能连续通报状态，保留原来的确认窗和回调身份。
                if (target != next) {
                    cancelPage()
                    target = next
                }
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                val current = target ?: return
                if (current.pkg != pkg || current.id != id ||
                    current.approval != AutoCapturePrefs.approvalVersion
                ) {
                    cancelPage()
                    return
                }
            }
            else -> return
        }
        val page = target ?: return
        // 同一窗口连续刷新不反复推迟首次读取。
        if (pending != null) return
        val task = Runnable {
            pending = null
            inspectCurrentWindow(page)
        }
        pending = task
        mainHandler.postDelayed(task, 420L)
    }

    private fun verifiedRoot(page: PaymentWindow): AccessibilityNodeInfo? {
        if (stopped || target !== page || page.approval != AutoCapturePrefs.approvalVersion ||
            !AutoCapturePrefs.isEnabled(this) || !PaymentOverlayController.canDrawOverlays(this)
        ) return null
        val root = rootInActiveWindow ?: return null
        if (root.windowId != page.id || root.packageName?.toString() != page.pkg) return null
        return root
    }

    private fun verifiedText(page: PaymentWindow): String? {
        val root = verifiedRoot(page) ?: return null
        val collected = StringBuilder()
        if (!collectNodeText(root, page, collected, depth = 0)) return null
        return collected.toString().trim()
    }

    private fun inspectCurrentWindow(page: PaymentWindow) {
        val text = verifiedText(page) ?: return cancelPage()
        if (!PaymentTextParser.isAutomaticResult(text)) return
        val payment = PaymentTextParser.parse(text, page.pkg, requireSuccessSignal = true)
        if (payment != null) {
            handleParsedPayment(payment, page, fromOcr = false)
        } else if (AutoCapturePrefs.canCaptureWindow(this)) {
            captureViaMemoryOcr(page)
        }
    }

    // 仅由用户点击磁贴发起的这一次操作可以使用整屏。后台只准截指定窗口。
    fun triggerManualScreenOcr() {
        if (!stopped) captureViaMemoryOcr(null)
    }

    private fun captureViaMemoryOcr(page: PaymentWindow?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || ocrInFlight) return
        val start = interruption
        fun allowed(): Boolean {
            if (stopped || interruption != start) return false
            if (page == null) return true
            if (!AutoCapturePrefs.canCaptureWindow(this)) return false
            return PaymentTextParser.isAutomaticResult(verifiedText(page) ?: return false)
        }
        if (!allowed()) return
        val now = SystemClock.elapsedRealtime()
        if (page != null && lastOcrElapsedMs?.let { now - it < 2500L } == true) return

        ocrInFlight = true
        lastOcrElapsedMs = now
        val callback = object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val buffer = screenshot.hardwareBuffer
                val bitmap = try {
                    if (!allowed()) null else {
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        try {
                            hardware?.copy(Bitmap.Config.ARGB_8888, false)
                        } finally {
                            hardware?.recycle()
                        }
                    }
                } catch (_: Exception) {
                    AutoCapturePrefs.addLog("截屏转换失败")
                    null
                } finally {
                    buffer.close()
                }
                if (bitmap == null) {
                    ocrInFlight = false
                    return
                }
                try {
                    OfflineOcrHelper.recognizeBitmapAndRecycle(
                        bitmap = bitmap,
                        onComplete = done@{ text, elapsedMs ->
                            ocrInFlight = false
                            if (!allowed()) return@done
                            AutoCapturePrefs.addLog("离线 OCR 完成 (${elapsedMs}ms)")
                            if (page != null && !PaymentTextParser.isAutomaticResult(text)) return@done
                            val parsed = PaymentTextParser.parse(
                                rawText = text,
                                packageHint = page?.pkg.orEmpty(),
                                requireSuccessSignal = page != null,
                            )
                            if (parsed != null) handleParsedPayment(parsed, page, fromOcr = true)
                        },
                        onError = {
                            ocrInFlight = false
                            AutoCapturePrefs.addLog("离线 OCR 失败")
                        },
                    )
                } catch (_: Exception) {
                    bitmap.recycle()
                    ocrInFlight = false
                    AutoCapturePrefs.addLog("无法启动离线 OCR")
                }
            }

            override fun onFailure(errorCode: Int) {
                ocrInFlight = false
                AutoCapturePrefs.addLog("系统拒绝截屏 (code=$errorCode)")
            }
        }
        try {
            if (page == null) {
                AutoCapturePrefs.addLog("主动识别当前屏幕")
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, callback)
            } else if (Build.VERSION.SDK_INT >= 34) {
                AutoCapturePrefs.addLog("识别指定付款窗口")
                takeScreenshotOfWindow(page.id, mainExecutor, callback)
            } else {
                ocrInFlight = false
            }
        } catch (_: Exception) {
            ocrInFlight = false
            AutoCapturePrefs.addLog("无法截取指定画面")
        }
    }

    private fun stillMatches(page: PaymentWindow, payment: NativeParsedPayment, fromOcr: Boolean): Boolean {
        // 窗口编号不变时内容也可能已切换。复核只用可见文字，绝不为确认再次截屏。
        val text = verifiedText(page) ?: return false
        if (!PaymentTextParser.isAutomaticResult(text)) return false
        val current = PaymentTextParser.parse(text, page.pkg, requireSuccessSignal = true)
        if (current == null) return fromOcr && AutoCapturePrefs.canCaptureWindow(this)
        return current.amountCents == payment.amountCents && current.typeCode == payment.typeCode &&
            (current.payee == payment.payee || (fromOcr && current.payee.isBlank()))
    }

    private fun handleParsedPayment(payment: NativeParsedPayment, page: PaymentWindow?, fromOcr: Boolean) {
        if (page != null && verifiedRoot(page) == null) return
        val signature = "${payment.platformCode}:${payment.typeCode}:${payment.amountCents}:${payment.payee}"
        if (signature == lastSignature) return
        AutoCapturePrefs.addLog(if (fromOcr) "离线 OCR 识别到付款结果" else "节点直读识别到付款结果")
        val draft = NativeLedgerWriter.buildDraft(this, payment) ?: return
        val guard = page?.let { current -> { stillMatches(current, payment, fromOcr) } }
        if (!PaymentOverlayController.showDraft(this, draft, guard)) return
        lastSignature = signature
        mainHandler.removeCallbacks(clearSignature)
        mainHandler.postDelayed(clearSignature, 15_000L)
    }

    // 遇到输入框或窗口归属不清时，整次放弃，避免截屏把跳过的敏感区域重新带入。
    private fun collectNodeText(
        node: AccessibilityNodeInfo,
        page: PaymentWindow,
        out: StringBuilder,
        depth: Int,
    ): Boolean {
        if (depth > 18 || out.length >= 4000 || node.windowId != page.id ||
            node.packageName?.toString() != page.pkg || node.isPassword || node.isEditable
        ) return false
        val text = node.text?.toString()?.trim().orEmpty()
        val value = text.ifEmpty { node.contentDescription?.toString()?.trim().orEmpty() }
        if (value.isNotEmpty() && value.length <= 256) out.append(value).append('\n')
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: return false
            if (!collectNodeText(child, page, out, depth + 1)) return false
        }
        return true
    }
}
