package io.github.thegu218.sifang_ledger

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inspector.WindowInspector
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class PaymentOverlayControllerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val payment = NativeParsedPayment(
        platformCode = "alipay",
        platformLabel = "支付宝",
        preferredAccountName = "支付宝",
        typeCode = "expense",
        amountCents = 1550,
        payee = "二食堂麻辣烫",
    )
    private lateinit var db: SQLiteDatabase

    @Before
    fun setUp() {
        ShadowSettings.setCanDrawOverlays(true)
        AutoCapturePrefs.setCountdownSeconds(context, 3)
        db = context.openOrCreateDatabase("overlay-test.db", Context.MODE_PRIVATE, null)
        AutoCapturePrefs.setDbPath(context, db.path)
        // 与旧版写入器交互的最小测试账本，刻意保留同名商户的私人规则。
        db.execSQL("CREATE TABLE categories(id INTEGER PRIMARY KEY, name, type, color_value, sort_order)")
        db.execSQL("INSERT INTO categories VALUES (7, '餐饮', 'expense', 0, 1), (9, '零食', 'expense', 0, 2)")
        db.execSQL("CREATE TABLE accounts(id INTEGER PRIMARY KEY, name, initial_balance_cents, sort_order)")
        db.execSQL("INSERT INTO accounts VALUES (5, '支付宝', 20000, 1)")
        db.execSQL("""
            CREATE TABLE transactions(id INTEGER PRIMARY KEY, type, amount_cents, category_id,
                account_id, payee, note, occurred_at, source, external_id, created_at, updated_at)
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE payee_rules(id INTEGER PRIMARY KEY, payee_keyword TEXT UNIQUE,
                category_id, default_note, created_at)
        """.trimIndent())
        db.execSQL("INSERT INTO payee_rules VALUES (1, '二食堂麻辣烫', 9, '保留备注', 1)")
    }

    @After
    fun tearDown() {
        PaymentOverlayController.dismiss(context)
        main.idle()
        if (::db.isInitialized) db.close()
    }

    private data class LedgerState(val transactions: Int, val balance: Long, val rules: String)

    private fun ledger(): LedgerState = db.rawQuery(
        """
        SELECT (SELECT count(*) FROM transactions),
            initial_balance_cents - IFNULL((SELECT sum(amount_cents) FROM transactions
                WHERE account_id = accounts.id), 0),
            (SELECT group_concat(payee_keyword || '/' || category_id || '/' || default_note)
                FROM (SELECT * FROM payee_rules ORDER BY id))
        FROM accounts WHERE id = 5
        """.trimIndent(), null,
    ).use {
        check(it.moveToFirst())
        LedgerState(it.getInt(0), it.getLong(1), it.getString(2))
    }

    private fun showPreview(): View {
        assertTrue(PaymentOverlayController.showTestOverlay(context, payment))
        main.idle()
        return WindowInspector.getGlobalWindowViews().single()
    }

    private fun showPayment(payee: String = payment.payee): View {
        // 默认商户和金额与演示相同，不能靠匹配示例文案拦截真实付款。
        val draft = checkNotNull(NativeLedgerWriter.buildDraft(context, payment.copy(payee = payee)))
        assertTrue(PaymentOverlayController.show(context, draft))
        main.idle()
        return WindowInspector.getGlobalWindowViews().single()
    }

    private fun View.control(label: String): View {
        val matches = arrayListOf<View>()
        findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        return checkNotNull(matches.singleOrNull()) { "没有找到唯一的「$label」控件" }
    }

    private fun passCountdown() {
        repeat(5) { main.idleFor(1, TimeUnit.SECONDS) }
    }

    private fun withAutomaticConfirmation(
        checkWindow: (PaymentAccessibilityService, AccessibilityEvent, AccessibilityNodeInfo) -> Unit,
    ) {
        val controller = Robolectric.buildService(PaymentAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            val pkg = "com.eg.android.AlipayGphone"
            val window = AccessibilityWindowInfo()
            shadowOf(window).setId(7)
            val node = AccessibilityNodeInfo().apply {
                packageName = pkg
                text = "支付成功\n二食堂麻辣烫\n¥15.50"
            }
            shadowOf(node).setAccessibilityWindowInfo(window)
            shadowOf(service).setRootInActiveWindow(node)
            val event = AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            event.packageName = pkg
            event.className = "com.alipay.PayResultActivity"
            shadowOf(event).setWindowId(7)
            service.onAccessibilityEvent(event)
            main.idleFor(600, TimeUnit.MILLISECONDS)
            assertEquals(1, WindowInspector.getGlobalWindowViews().size)
            checkWindow(service, event, node)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun repeatedStateEventForSamePaymentDoesNotDismissConfirmation() {
        withAutomaticConfirmation { service, event, _ ->
            val overlay = WindowInspector.getGlobalWindowViews().single()
            service.onAccessibilityEvent(event)
            main.idleFor(600, TimeUnit.MILLISECONDS)
            assertTrue(overlay in WindowInspector.getGlobalWindowViews())
            passCountdown()
            assertEquals(1, ledger().transactions)
            assertEquals(18450L, ledger().balance)
        }
    }

    @Test
    fun sameWindowLosingPaymentEvidenceBeforeSaveCancelsCountdown() {
        val before = ledger()
        withAutomaticConfirmation { service, _, node ->
            node.text = "未支付成功"
            shadowOf(service).setRootInActiveWindow(node)
            passCountdown()
            assertEquals(before, ledger())
        }
    }

    @Test
    fun sameWindowShowingAnotherAmountDoesNotSaveTheOldPayment() {
        val before = ledger()
        withAutomaticConfirmation { service, _, node ->
            node.text = "支付成功\n二食堂麻辣烫\n¥20.00"
            shadowOf(service).setRootInActiveWindow(node)
            passCountdown()
            assertEquals(before, ledger())
        }
    }

    @Test
    fun rejectedInsertDoesNotLogPrivateValuesOrUpdateARule() {
        val before = ledger()
        db.execSQL("""
            CREATE TRIGGER reject_payment BEFORE INSERT ON transactions
            BEGIN SELECT RAISE(ABORT, '模拟写入失败'); END
        """.trimIndent())
        val draft = checkNotNull(NativeLedgerWriter.buildDraft(context, payment))
        assertFalse(NativeLedgerWriter.saveTransaction(context, draft, 7, true))
        assertFalse(ShadowLog.getLogs().any { payment.payee in it.msg.orEmpty() })
        assertEquals(before, ledger())
    }

    @Test
    fun leavingPaymentPageBeforeCountdownCannotWrite() {
        val before = ledger()
        var sameWindow = true
        val draft = checkNotNull(NativeLedgerWriter.buildDraft(context, payment))
        assertTrue(PaymentOverlayController.showDraft(context, draft) { sameWindow })
        sameWindow = false
        passCountdown()
        assertEquals(before, ledger())
        assertTrue(WindowInspector.getGlobalWindowViews().isEmpty())
    }

    @Test
    fun turningOffCaptureCancelsPendingConfirmationAndRememberChoice() {
        val before = ledger()
        val draft = checkNotNull(NativeLedgerWriter.buildDraft(context, payment))
        assertTrue(PaymentOverlayController.showDraft(context, draft) { AutoCapturePrefs.isEnabled(context) })
        val overlay = WindowInspector.getGlobalWindowViews().single()
        overlay.control("记住").performClick()
        AutoCapturePrefs.setEnabled(context, false)
        assertTrue(WindowInspector.getGlobalWindowViews().isEmpty())
        AutoCapturePrefs.setEnabled(context, true)
        overlay.control("确认记账").performClick()
        passCountdown()
        assertEquals(before, ledger())
    }

    @Test
    fun togglingBackgroundCaptureDoesNotInterruptExplicitManualConfirmation() {
        val overlay = showPayment()
        AutoCapturePrefs.setEnabled(context, false)
        overlay.control("确认记账").performClick()
        assertEquals(1, ledger().transactions)
    }

    @Test
    fun savingDoesNotLogPaymentDetails() {
        AutoCapturePrefs.clearLogs()
        showPayment()
        passCountdown()
        assertEquals(1, ledger().transactions)
        val logs = AutoCapturePrefs.getLogs().joinToString()
        assertFalse(logs, payment.payee in logs || "15.50" in logs || "支付宝" in logs)
    }

    @Test
    fun previewCountdownLeavesLedgerUnchanged() {
        val before = ledger()
        val preview = showPreview()
        passCountdown()
        assertEquals(before, ledger())
        assertTrue(preview !in WindowInspector.getGlobalWindowViews())
    }

    @Test
    fun selectingCategoryAndRememberingInPreviewChangesNoRuleOrBalance() {
        val before = ledger()
        val preview = showPreview()
        preview.control("其他").performClick()
        preview.control("记住").performClick()
        passCountdown()
        assertTrue(preview in WindowInspector.getGlobalWindowViews())
        preview.control("完成演示").performClick()
        assertEquals(before, ledger())
        assertTrue(preview !in WindowInspector.getGlobalWindowViews())
        assertTrue(ShadowToast.getTextOfLatestToast().contains("未记账"))
    }

    @Test
    fun previewCannotReplacePendingPayment() {
        val before = ledger()
        AutoCapturePrefs.setPopupMode(context, AutoCapturePrefs.MODE_MANUAL)
        val real = showPayment()
        val shown = PaymentOverlayController.showTestOverlay(context, payment)
        passCountdown()
        assertEquals(before, ledger())
        assertTrue(real in WindowInspector.getGlobalWindowViews())
        assertFalse(shown)
        real.control("确认记账").performClick()
        assertEquals(LedgerState(1, 18450, before.rules), ledger())
    }

    @Test
    fun latePreviewActionsCannotCancelTheNextPaymentCountdown() {
        val before = ledger()
        val preview = showPreview()
        val oldCategory = preview.control("其他")
        val oldIgnore = preview.control("忽略")
        val oldConfirm = preview.control("完成演示")
        main.idleFor(1, TimeUnit.SECONDS)
        val real = showPayment()
        assertFalse(preview in WindowInspector.getGlobalWindowViews())
        // 模拟窗口切换前已排队、切换后才执行的点击。
        oldCategory.performClick()
        oldIgnore.performClick()
        oldConfirm.performClick()
        assertTrue(real in WindowInspector.getGlobalWindowViews())
        assertEquals(before, ledger())
        passCountdown()
        assertEquals(LedgerState(1, 18450, before.rules), ledger())
    }

    @Test
    fun ignoringPreviewCancelsCountdownWithoutSaving() {
        val before = ledger()
        val preview = showPreview()
        preview.control("忽略").performClick()
        passCountdown()
        assertTrue(preview !in WindowInspector.getGlobalWindowViews())
        assertEquals(before, ledger())
    }

    @Test
    fun manualPreviewNeedsNoInitializedLedger() {
        val missing = context.getDatabasePath("not-initialized.db")
        AutoCapturePrefs.setDbPath(context, missing.absolutePath)
        AutoCapturePrefs.setPopupMode(context, AutoCapturePrefs.MODE_MANUAL)
        val preview = showPreview()
        passCountdown()
        assertTrue(preview in WindowInspector.getGlobalWindowViews())
        preview.control("完成演示").performClick()
        assertTrue(ShadowToast.getTextOfLatestToast().contains("未记账"))
        assertFalse(missing.exists())
    }

    @Test
    fun previewRespectsDeniedOverlayPermission() {
        val before = ledger()
        ShadowSettings.setCanDrawOverlays(false)
        assertFalse(PaymentOverlayController.showTestOverlay(context, payment))
        passCountdown()
        assertTrue(WindowInspector.getGlobalWindowViews().isEmpty())
        assertEquals(before, ledger())
    }

    @Test
    fun rememberingExistingPayeeUpdatesCategoryAndKeepsDefaultNote() {
        val real = showPayment()
        real.control("餐饮").performClick()
        real.control("记住").performClick()
        real.control("确认记账").performClick()
        assertEquals(LedgerState(1, 18450, "二食堂麻辣烫/7/保留备注"), ledger())
    }

    @Test
    fun rememberingOppositeDirectionDoesNotInheritPreviousDirectionNote() {
        db.execSQL("INSERT INTO categories VALUES (11, '退款返现', 'income', 0, 1)")
        val incomePayment = payment.copy(typeCode = "income")
        val draft = checkNotNull(NativeLedgerWriter.buildDraft(context, incomePayment))
        assertTrue(NativeLedgerWriter.saveTransaction(context, draft, 11, true))
        val note = db.rawQuery(
            "SELECT category_id || '/' || default_note FROM payee_rules WHERE payee_keyword = ?",
            arrayOf(payment.payee),
        ).use {
            check(it.moveToFirst())
            it.getString(0)
        }
        assertEquals("11/", note)
    }

    @Test
    fun updatedCaseVariantRuleTakesPrecedenceByLatestTimestamp() {
        db.execSQL("DELETE FROM payee_rules")
        db.execSQL("INSERT INTO payee_rules VALUES (1, 'ABC', 7, '', 100)")
        db.execSQL("INSERT INTO payee_rules VALUES (2, 'abc', 9, '', 200)")
        val draftBefore = checkNotNull(NativeLedgerWriter.buildDraft(context, payment.copy(payee = "ABC")))
        assertEquals(9L, draftBefore.suggestedCategoryId)

        // 重新记住 'ABC' 为分类 7 后，其 created_at 最新，应与 Dart 一致优先命中分类 7
        assertTrue(NativeLedgerWriter.saveTransaction(context, draftBefore, 7, true))
        val draftAfter = checkNotNull(NativeLedgerWriter.buildDraft(context, payment.copy(payee = "ABC")))
        assertEquals(7L, draftAfter.suggestedCategoryId)
    }

    @Test
    fun realConfirmationPersistsPaymentAndChosenRuleOnlyOnce() {
        val real = showPayment("三食堂")
        real.control("餐饮").performClick()
        real.control("记住").performClick()
        val confirm = real.control("确认记账")
        confirm.performClick()
        confirm.performClick()
        passCountdown()
        assertEquals(LedgerState(1, 18450, "二食堂麻辣烫/9/保留备注,三食堂/7/"), ledger())
    }
}
