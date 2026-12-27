package io.github.thegu218.sifang_ledger

import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class PaymentAccessibilityServiceTest {
    private val app = "com.tencent.mm"
    private val payment = "支付成功\n测试小店\n¥18.00"
    private val main = shadowOf(Looper.getMainLooper())
    private val controller = Robolectric.buildService(PaymentAccessibilityService::class.java)
    private val service = controller.create().get()

    @Before
    fun setup() {
        ShadowSettings.setCanDrawOverlays(true)
        AutoCapturePrefs.setEnabled(service, true)
        AutoCapturePrefs.clearLogs()
        window()
    }

    @After
    fun stop() {
        controller.destroy()
        main.idle()
    }

    private fun window(
        pkg: String = app,
        id: Int = 7,
        content: String = payment,
        password: Boolean = false,
        withInput: Boolean = false,
    ) {
        val window = AccessibilityWindowInfo()
        shadowOf(window).setId(id)
        val node = AccessibilityNodeInfo()
        node.packageName = pkg
        node.text = content
        node.isPassword = password
        shadowOf(node).setAccessibilityWindowInfo(window)
        if (withInput) {
            val input = AccessibilityNodeInfo()
            input.packageName = pkg
            input.isEditable = true
            shadowOf(input).setAccessibilityWindowInfo(window)
            shadowOf(node).addChild(input)
        }
        assertEquals(id, node.windowId)
        shadowOf(service).setRootInActiveWindow(node)
    }

    private fun event(
        cls: String = "com.tencent.mm.wallet.PayResultUI",
        type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
        pkg: String = app,
    ) {
        val event = AccessibilityEvent(type)
        event.packageName = pkg
        event.className = cls
        shadowOf(event).setWindowId(7)
        assertEquals(7, event.windowId)
        service.onAccessibilityEvent(event)
    }

    private fun waitForPage() = main.idleFor(600, TimeUnit.MILLISECONDS)

    private fun noRecognition() {
        waitForPage()
        val logs = AutoCapturePrefs.getLogs()
        assertTrue(logs.toString(), logs.isEmpty())
    }

    @Test
    fun paymentPageReachesDraftWithoutLoggingAmountOrPayee() {
        event()
        waitForPage()
        val logs = AutoCapturePrefs.getLogs().joinToString()
        assertTrue(logs, logs.contains("数据库尚未初始化"))
        assertFalse(logs, "测试小店" in logs || "18.00" in logs)
    }

    @Test
    fun alipayContentRefreshInSameWindowIsAccepted() {
        val pkg = "com.eg.android.AlipayGphone"
        window(pkg = pkg)
        event("com.example.PayResultActivity", pkg = pkg)
        event("android.widget.TextView", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, pkg)
        waitForPage()
        assertTrue(AutoCapturePrefs.getLogs().any { "数据库尚未初始化" in it })
    }

    @Test
    fun deniedOverlayPermissionDoesNotReadPayment() {
        event()
        ShadowSettings.setCanDrawOverlays(false)
        noRecognition()
    }

    @Test
    fun passwordFieldsAreSkipped() {
        window(password = true)
        event()
        noRecognition()
    }

    @Test
    fun optInOnlyAttemptsTargetedWindowAndIsResetOnDisable() {
        AutoCapturePrefs.setWindowCapture(service, true)
        window(content = "支付成功\n完成")
        event()
        waitForPage()
        val logs = AutoCapturePrefs.getLogs()
        assertTrue(logs.toString(), logs.any { "识别指定付款窗口" in it })
        assertFalse(logs.any { "识别当前屏幕" in it })
        AutoCapturePrefs.setEnabled(service, false)
        AutoCapturePrefs.setEnabled(service, true)
        assertFalse(AutoCapturePrefs.canCaptureWindow(service))
    }

    @Test
    fun pageWithAnUnknownClassNeverCapturesEvenWithOptIn() {
        AutoCapturePrefs.setWindowCapture(service, true)
        window(content = "支付成功\n完成")
        event("com.tencent.mm.ui.chatting.ChattingUI")
        noRecognition()
    }

    @Test
    fun switchingAppsDuringDelayStopsRecognition() {
        event()
        window(pkg = "com.example.other")
        noRecognition()
    }

    @Test
    fun differentWindowInSameAppIsRejected() {
        event()
        window(id = 8)
        noRecognition()
    }

    @Test
    fun chatCannotImpersonatePayment() {
        event("com.tencent.mm.ui.chatting.ChattingUI")
        noRecognition()
    }

    @Test
    fun losingPageIdentityCancelsOldPayment() {
        event()
        event("com.tencent.mm.ui.chatting.ChattingUI")
        event("android.widget.TextView", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        noRecognition()
    }

    @Test
    fun contentWithoutPaymentWindowIsNotEnough() {
        event("android.widget.TextView", AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        noRecognition()
    }

    @Test
    fun disablingThenEnablingCannotReviveOldTask() {
        event()
        AutoCapturePrefs.setEnabled(service, false)
        AutoCapturePrefs.setEnabled(service, true)
        noRecognition()
    }

    @Test
    fun interruptCancelsQueuedTask() {
        event()
        service.onInterrupt()
        noRecognition()
    }

    @Test
    fun editableFieldElsewhereInWindowBlocksAutomaticCapture() {
        AutoCapturePrefs.setWindowCapture(service, true)
        window(content = "支付成功", withInput = true)
        event()
        noRecognition()
    }

    @Test
    fun misleadingSuccessTextIsNotAPaymentEvenInAResultWindow() {
        window(content = "未支付成功\n测试小店\n¥18.00")
        event()
        noRecognition()
    }

    @Test
    fun promotionalTextDoesNotTriggerAnAutomaticScreenshot() {
        AutoCapturePrefs.setWindowCapture(service, true)
        window(content = "支付成功后可领取优惠券")
        event()
        noRecognition()
    }

    @Test
    fun excludedBillDetailsNeverFallBackToScreenshots() {
        AutoCapturePrefs.setWindowCapture(service, true)
        window(content = "账单详情\n支付成功\n¥18.00")
        event()
        noRecognition()
    }

    @Test
    fun hiddenAmountDoesNotStartAutomaticScreenshotByDefault() {
        main.idleFor(3, TimeUnit.SECONDS)
        window(content = "支付成功\n完成")
        event()
        noRecognition()
    }
}
