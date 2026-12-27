package io.github.thegu218.sifang_ledger

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 迷你悬浮确认弹窗控制器：
 * 支持用户自由切换【倒计时自动保存】与【手动点击确认】双模式
 */
object PaymentOverlayController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentView: View? = null
    private var automatic = false
    private var countdownRunnable: Runnable? = null

    fun canDrawOverlays(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)
    }

    // 窗口只接收显示数据，只有真实付款入口持有账户和写账回调。
    private class OverlayContent(
        val payment: NativeParsedPayment,
        val categories: List<NativeCategoryOption>,
        val suggestedCategoryId: Long,
        val details: String,
        val save: ((categoryId: Long, remember: Boolean) -> Boolean)?,
        val stillAllowed: (() -> Boolean)? = null,
    )

    internal fun showTestOverlay(context: Context, payment: NativeParsedPayment): Boolean {
        val examples = listOf(
            NativeCategoryOption(1, "餐饮", 0),
            NativeCategoryOption(2, "零食饮品", 0),
            NativeCategoryOption(3, "其他", 0),
        )
        return present(context.applicationContext, OverlayContent(
            payment = payment,
            categories = examples,
            suggestedCategoryId = examples.first().id,
            details = "不入账，不保存分类规则",
            save = null,
        ))
    }

    fun show(context: Context, draft: NativeAutoDraft): Boolean =
        showDraft(context, draft, null)

    internal fun showDraft(
        context: Context,
        draft: NativeAutoDraft,
        stillAllowed: (() -> Boolean)?,
    ): Boolean {
        val appContext = context.applicationContext
        return present(appContext, OverlayContent(
            payment = draft.payment,
            categories = draft.categories,
            suggestedCategoryId = draft.suggestedCategoryId,
            details = "${draft.classifyReason} · ${draft.accountName}",
            stillAllowed = stillAllowed,
            save = { categoryId, remember ->
                NativeLedgerWriter.saveTransaction(appContext, draft, categoryId, remember)
            },
        ))
    }

    private fun present(appContext: Context, content: OverlayContent): Boolean {
        if (!canDrawOverlays(appContext)) {
            AutoCapturePrefs.addLog("未授予悬浮窗权限，无法弹出确认窗")
            return false
        }

        fun presentOnMainThread(): Boolean {
            if (content.stillAllowed?.invoke() == false) return false
            // 真实付款可替换演示，演示不能挤掉等待确认的付款。
            if (content.save == null && currentView != null) return false
            dismissInternal(appContext)
            return showOnMainThread(appContext, content)
        }

        if (Looper.myLooper() == Looper.getMainLooper()) return presentOnMainThread()
        return mainHandler.post { presentOnMainThread() }
    }

    fun dismiss(context: Context) {
        val appContext = context.applicationContext
        mainHandler.post { dismissInternal(appContext) }
    }

    internal fun dismissAutomatic(context: Context) {
        if (automatic) dismissInternal(context.applicationContext)
    }

    private fun dismissInternal(context: Context) {
        countdownRunnable?.let { mainHandler.removeCallbacks(it) }
        countdownRunnable = null
        val view = currentView ?: return
        currentView = null
        automatic = false
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeViewImmediate(view)
        } catch (_: Exception) {
            // 视图可能已销毁
        }
    }

    private fun showOnMainThread(context: Context, draft: OverlayContent): Boolean {
        fun dp(v: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            context.resources.displayMetrics,
        ).toInt()

        val preview = draft.save == null
        val confirmLabel = if (preview) "完成演示" else "确认记账"
        val popupMode = AutoCapturePrefs.getPopupMode(context)
        var remainingSeconds = AutoCapturePrefs.getCountdownSeconds(context)
        var countdownPaused = (popupMode == AutoCapturePrefs.MODE_MANUAL)
        var chosenCategoryId = draft.suggestedCategoryId
        var rememberRule = false

        val wrapper = LinearLayout(context).apply {
            setPadding(dp(14), 0, dp(14), 0)
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FAFCFB"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#D6E4DF"))
            }
            elevation = dp(10).toFloat()
        }

        // 顶部栏：来源徽章 + 识别方式
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badgeText = TextView(context).apply {
            text = if (preview) "${draft.payment.platformLabel}演示" else "私房记账 · ${draft.payment.platformLabel}识别"
            setTextColor(Color.parseColor("#1D5C4E"))
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E3F2EE"))
                cornerRadius = dp(10).toFloat()
            }
        }
        val reasonText = TextView(context).apply {
            text = "  ${draft.details}"
            setTextColor(Color.parseColor("#6B7280"))
            textSize = 11f
        }
        headerRow.addView(badgeText)
        headerRow.addView(reasonText)
        root.addView(headerRow)

        // 中部：金额 + 收款方
        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(8))
        }
        val payeeView = TextView(context).apply {
            text = draft.payment.payee.ifBlank { "未识别收款方" }
            setTextColor(Color.parseColor("#111827"))
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sign = if (draft.payment.typeCode == "expense") "-" else "+"
        val amountView = TextView(context).apply {
            text = "${sign}¥${PaymentTextParser.formatYuan(draft.payment.amountCents)}"
            setTextColor(
                if (draft.payment.typeCode == "expense") Color.parseColor("#D63031")
                else Color.parseColor("#2E7D6B"),
            )
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
        }
        mainRow.addView(payeeView)
        mainRow.addView(amountView)
        root.addView(mainRow)

        // 底部按钮引用提前声明，方便用户点击分类时暂停倒计时
        lateinit var confirmBtn: TextView

        fun pauseCountdownIfActive() {
            if (currentView === wrapper && !countdownPaused) {
                countdownPaused = true
                countdownRunnable?.let { mainHandler.removeCallbacks(it) }
                countdownRunnable = null
                confirmBtn.text = confirmLabel
            }
        }

        // 横向快捷分类胶囊列表
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val chipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
        }
        val chipViews = mutableMapOf<Long, TextView>()

        fun refreshChipStyles() {
            for ((catId, tv) in chipViews) {
                val selected = (catId == chosenCategoryId)
                tv.setTextColor(if (selected) Color.WHITE else Color.parseColor("#374151"))
                tv.background = GradientDrawable().apply {
                    setColor(
                        if (selected) Color.parseColor("#2E7D6B")
                        else Color.parseColor("#EEF2F1"),
                    )
                    cornerRadius = dp(14).toFloat()
                }
            }
        }

        for (cat in draft.categories) {
            val chip = TextView(context).apply {
                text = cat.name
                textSize = 12f
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(8) }
                setOnClickListener {
                    chosenCategoryId = cat.id
                    refreshChipStyles()
                    pauseCountdownIfActive()
                }
            }
            chipViews[cat.id] = chip
            chipRow.addView(chip)
        }
        refreshChipStyles()
        chipScroll.addView(chipRow)
        root.addView(chipScroll)

        // 若识别出了收款方，提供一键记住到私人记忆本的勾选框
        if (draft.payment.payee.isNotBlank()) {
            val rememberBox = CheckBox(context).apply {
                text = if (preview) "模拟记住分类" else "记住「${draft.payment.payee}」的分类"
                setTextColor(Color.parseColor("#4B5563"))
                textSize = 12f
                setOnCheckedChangeListener { _, isChecked ->
                    rememberRule = isChecked
                    pauseCountdownIfActive()
                }
            }
            root.addView(rememberBox)
        }

        // 操作按钮栏：忽略 + 确认记账
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }

        fun doConfirmSave() {
            if (currentView !== wrapper) return
            dismissInternal(context)
            if (draft.stillAllowed?.invoke() == false) {
                Toast.makeText(context, "付款窗口或授权已变化，未记账", Toast.LENGTH_SHORT).show()
                return
            }
            val saved = draft.save?.invoke(chosenCategoryId, rememberRule)
            val catName = draft.categories.firstOrNull { it.id == chosenCategoryId }?.name ?: ""
            val tip = when (saved) {
                null -> "演示结束，未记账，未保存分类规则"
                true -> "私房记账已记入：$catName ¥${PaymentTextParser.formatYuan(draft.payment.amountCents)}"
                false -> "私房记账入库失败，请先打开一次应用初始化账本"
            }
            Toast.makeText(context, tip, Toast.LENGTH_SHORT).show()
        }

        val ignoreBtn = TextView(context).apply {
            text = "忽略"
            setTextColor(Color.parseColor("#6B7280"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(9), dp(16), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F3F4F6"))
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { rightMargin = dp(10) }
            setOnClickListener {
                if (currentView !== wrapper) return@setOnClickListener
                if (!preview) AutoCapturePrefs.addLog("用户手动忽略了该笔识别")
                dismissInternal(context)
            }
        }

        confirmBtn = TextView(context).apply {
            text = if (countdownPaused) confirmLabel else "$confirmLabel (${remainingSeconds}s)"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(9), dp(18), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2E7D6B"))
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener { doConfirmSave() }
        }

        actionRow.addView(ignoreBtn)
        actionRow.addView(confirmBtn)
        root.addView(actionRow)

        val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(46)
        }

        wrapper.addView(root, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(wrapper, params)
            currentView = wrapper
            automatic = draft.stillAllowed != null
        } catch (e: Exception) {
            AutoCapturePrefs.addLog("添加悬浮窗失败")
            return false
        }

        if (!countdownPaused) {
            val tick = object : Runnable {
                override fun run() {
                    if (countdownPaused || currentView !== wrapper) return
                    remainingSeconds -= 1
                    if (remainingSeconds <= 0) {
                        doConfirmSave()
                    } else {
                        confirmBtn.text = "$confirmLabel (${remainingSeconds}s)"
                        mainHandler.postDelayed(this, 1000L)
                    }
                }
            }
            countdownRunnable = tick
            mainHandler.postDelayed(tick, 1000L)
        }
        return true
    }
}
