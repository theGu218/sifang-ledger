package io.github.thegu218.sifang_ledger

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File

data class NativeCategoryOption(
    val id: Long,
    val name: String,
    val colorValue: Int,
)

data class NativeAccountOption(
    val id: Long,
    val name: String,
)

data class NativeAutoDraft(
    val payment: NativeParsedPayment,
    val categories: List<NativeCategoryOption>,
    val suggestedCategoryId: Long,
    val classifyReason: String,
    val accountId: Long,
    val accountName: String,
)

/**
 * 原生 SQLite 直写模块：
 * 即使「私房记账」Flutter 主界面未在后台运行，迷你悬浮窗确认记账时也能直接安全写入同一个 sifang_ledger.db
 */
object NativeLedgerWriter {
    private val builtinExpenseKeywords: Map<String, List<String>> = mapOf(
        "零食饮品" to listOf("瑞幸", "星巴克", "蜜雪冰城", "霸王茶姬", "喜茶", "奈雪", "古茗", "茶百道", "一点点", "沪上阿姨", "库迪", "奶茶", "咖啡", "甜品", "蛋糕", "面包", "零食"),
        "餐饮" to listOf("食堂", "餐厅", "饭堂", "外卖", "美团", "饿了么", "麻辣烫", "米线", "拉面", "牛肉面", "拌饭", "盖浇饭", "炒饭", "饺子", "包子", "早餐", "午餐", "晚餐", "烧烤", "火锅", "肯德基", "麦当劳", "汉堡", "塔斯汀", "沙县", "黄焖鸡", "快餐", "小吃", "餐饮", "美食"),
        "交通出行" to listOf("地铁", "公交", "滴滴", "高德打车", "花小猪", "网约车", "出租车", "哈啰", "青桔", "共享单车", "12306", "铁路", "高铁", "火车票", "航空", "机票", "携程", "停车", "加油"),
        "学习资料" to listOf("打印", "复印", "文具", "书店", "教材", "图书", "考研", "考试", "报名费", "课程", "网课", "学习"),
        "水电宿舍" to listOf("电费", "水费", "网费", "宽带", "校园网", "联通", "移动", "电信", "话费", "宿舍", "洗衣机", "热水", "房租"),
        "医疗健康" to listOf("医院", "诊所", "药房", "药店", "体检", "挂号", "口腔", "牙科", "医疗"),
        "娱乐社交" to listOf("电影", "影城", "猫眼", "淘票票", "Steam", "游戏", "B站", "哔哩哔哩", "网易云", "QQ音乐", "KTV", "台球", "网吧", "剧本杀"),
        "购物日用" to listOf("淘宝", "天猫", "京东", "拼多多", "得物", "闲鱼", "超市", "便利店", "罗森", "全家", "7-11", "美宜佳", "小卖部", "百货", "快递", "菜鸟", "丰巢", "理发"),
    )

    private val builtinIncomeKeywords: Map<String, List<String>> = mapOf(
        "生活费" to listOf("生活费", "爸", "妈", "家里"),
        "兼职/奖学金" to listOf("奖学金", "助学金", "工资", "兼职", "实习", "补贴"),
        "退款返现" to listOf("退款", "退货", "返现", "赔付"),
        "红包转账" to listOf("红包", "转账", "收款"),
    )

    fun buildDraft(context: Context, payment: NativeParsedPayment): NativeAutoDraft? {
        if (AutoCapturePrefs.isLegacyWriterBlocked(context)) {
            AutoCapturePrefs.addLog("新账本门禁已接管，旧直写通道已停用")
            return null
        }
        val dbFile = File(AutoCapturePrefs.getDbPath(context))
        if (!dbFile.exists()) {
            AutoCapturePrefs.addLog("数据库尚未初始化，请先打开一次私房记账")
            return null
        }

        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )

            val categories = mutableListOf<NativeCategoryOption>()
            db.rawQuery(
                "SELECT id, name, color_value FROM categories WHERE type = ? ORDER BY sort_order ASC, id ASC",
                arrayOf(payment.typeCode),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    categories.add(
                        NativeCategoryOption(
                            id = cursor.getLong(0),
                            name = cursor.getString(1),
                            colorValue = cursor.getInt(2),
                        ),
                    )
                }
            }
            if (categories.isEmpty()) return null

            val accounts = mutableListOf<NativeAccountOption>()
            db.rawQuery(
                "SELECT id, name FROM accounts ORDER BY sort_order ASC, id ASC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    accounts.add(NativeAccountOption(cursor.getLong(0), cursor.getString(1)))
                }
            }
            if (accounts.isEmpty()) return null

            val account = accounts.firstOrNull { it.name == payment.preferredAccountName }
                ?: accounts.first()

            // 读取私人记忆本规则：与 Dart 端保持一致，按最近更新（created_at DESC, id DESC）优先
            val rules = mutableListOf<Pair<String, Long>>()
            db.rawQuery(
                "SELECT payee_keyword, category_id FROM payee_rules ORDER BY created_at DESC, id DESC",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    rules.add(cursor.getString(0) to cursor.getLong(1))
                }
            }

            val catById = categories.associateBy { it.id }
            val catByName = categories.associateBy { it.name }
            val normPayee = payment.payee.trim().lowercase()

            var suggestedId: Long? = null
            var reason = "默认归类"

            // 1. 私人记忆本优先（精准匹配按最新优先 -> 包含匹配按关键词长度降序、同长度按最新优先）
            if (normPayee.isNotEmpty()) {
                for ((kw, catId) in rules) {
                    if (catById.containsKey(catId) && kw.trim().lowercase() == normPayee) {
                        suggestedId = catId
                        reason = "私人记忆本"
                        break
                    }
                }
                if (suggestedId == null) {
                    val sortedByLen = rules.sortedByDescending { it.first.length }
                    for ((kw, catId) in sortedByLen) {
                        val lkw = kw.trim().lowercase()
                        if (lkw.isNotEmpty() && catById.containsKey(catId) && normPayee.contains(lkw)) {
                            suggestedId = catId
                            reason = "私人记忆本"
                            break
                        }
                    }
                }
            }

            // 2. 内置中文词典
            if (suggestedId == null && normPayee.isNotEmpty()) {
                val dict = if (payment.typeCode == "expense") builtinExpenseKeywords else builtinIncomeKeywords
                outer@ for ((catName, keywords) in dict) {
                    val target = catByName[catName] ?: continue
                    for (kw in keywords) {
                        if (normPayee.contains(kw.lowercase())) {
                            suggestedId = target.id
                            reason = "内置词典"
                            break@outer
                        }
                    }
                }
            }

            // 3. 兜底归入“其他”
            val finalCatId = suggestedId
                ?: (catByName["其他"]?.id ?: categories.first().id)

            return NativeAutoDraft(
                payment = payment,
                categories = categories,
                suggestedCategoryId = finalCatId,
                classifyReason = reason,
                accountId = account.id,
                accountName = account.name,
            )
        } catch (e: Exception) {
            AutoCapturePrefs.addLog("读取本地数据库失败")
            return null
        } finally {
            db?.close()
        }
    }

    fun saveTransaction(
        context: Context,
        draft: NativeAutoDraft,
        chosenCategoryId: Long,
        rememberPayeeRule: Boolean,
    ): Boolean {
        if (AutoCapturePrefs.isLegacyWriterBlocked(context)) {
            AutoCapturePrefs.addLog("新账本门禁已接管，旧直写通道已停用")
            return false
        }
        val dbFile = File(AutoCapturePrefs.getDbPath(context))
        if (!dbFile.exists()) return false

        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            db.rawQuery("PRAGMA busy_timeout = 3000", null).close()
            val now = System.currentTimeMillis()
            val payee = draft.payment.payee.trim()
            db.beginTransaction()
            try {
                val values = ContentValues().apply {
                    put("type", draft.payment.typeCode)
                    put("amount_cents", draft.payment.amountCents)
                    put("category_id", chosenCategoryId)
                    put("account_id", draft.accountId)
                    put("payee", payee)
                    put("note", "")
                    put("occurred_at", now)
                    put("source", "auto")
                    putNull("external_id")
                    put("created_at", now)
                    put("updated_at", now)
                }
                // insert 失败可能将整行字段输出到系统日志。让异常交给外层统一处理。
                val rowId = db.insertOrThrow("transactions", null, values)
                if (rowId <= 0) return false

                if (rememberPayeeRule && payee.isNotEmpty()) {
                    val ruleValues = ContentValues().apply {
                        put("category_id", chosenCategoryId)
                        put("created_at", now)
                    }
                    // 仅在同收支方向下保留原私人备注；在同一事务内先查后写，兼容 Android 7。
                    val args = arrayOf(payee)
                    var exists = false
                    var existingType: String? = null
                    db.rawQuery(
                        """
                        SELECT c.type
                        FROM payee_rules r
                        LEFT JOIN categories c ON c.id = r.category_id
                        WHERE r.payee_keyword = ?
                        """.trimIndent(),
                        args,
                    ).use { cursor ->
                        if (cursor.moveToFirst()) {
                            exists = true
                            existingType = if (cursor.isNull(0)) null else cursor.getString(0)
                        }
                    }
                    if (exists) {
                        if (existingType != draft.payment.typeCode) {
                            ruleValues.put("default_note", "")
                        }
                        db.update("payee_rules", ruleValues, "payee_keyword = ?", args)
                    } else {
                        ruleValues.put("payee_keyword", payee)
                        ruleValues.put("default_note", "")
                        db.insertOrThrow("payee_rules", null, ruleValues)
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            AutoCapturePrefs.addLog("账单已写入")
            return true
        } catch (e: Exception) {
            AutoCapturePrefs.addLog("写入本地账单失败")
            return false
        } finally {
            db?.close()
        }
    }
}
