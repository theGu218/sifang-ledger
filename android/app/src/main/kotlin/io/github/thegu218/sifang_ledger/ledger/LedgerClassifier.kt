package io.github.thegu218.sifang_ledger.ledger

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.storage.CategoryType
import io.github.thegu218.sifang_ledger.storage.LedgerV2Category
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_DORM
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_ENTERTAINMENT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_MEDICAL
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_SHOPPING
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_SNACK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_STUDY
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_TRANSPORT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_LIVING
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_PARTTIME
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_REFUND
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_TRANSFER
import io.github.thegu218.sifang_ledger.storage.LedgerV2PayeeRule
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.RuleDirection

/** 分类依据，私人规则区分收款方精确匹配与文本包含匹配。 */
enum class ClassificationSource {
    MANUAL_OVERRIDE,
    PERSONAL_RULE_EXACT,
    PERSONAL_RULE_CONTAINS,
    BUILTIN_KEYWORD,
    BILL_CATEGORY_HINT,
    UNCLASSIFIED,
}

/** 四种入口共用的分类线索。平台仅说明来源，不单独推断商品用途。 */
data class ClassificationRequest(
    val direction: RuleDirection,
    val payee: String = "",
    val note: String = "",
    val platform: String = "",
    val billCategoryHint: String = "",
    val manualCategoryId: String? = null,
)

/** 分类 ID 为空表示待分类。仅在内置词冲突时附上去重、排序后的候选分类。 */
data class ClassificationDecision(
    val categoryId: String?,
    val source: ClassificationSource,
    val matchedRuleId: String? = null,
    val matchedKeyword: String? = null,
    val suggestedDefaultNote: String? = null,
    val ambiguousCandidateCategoryIds: List<String> = emptyList(),
)

/** 手记、主动选图、账单预览与后台采集共用的五层分类引擎。只给建议，不写入账本。 */
object LedgerClassifier {
    /** 使用同一账本的分类和规则，依次检查人工选择、私人记忆、具体词、账单提示，最后留待分类。 */
    fun classify(
        request: ClassificationRequest,
        categories: List<LedgerV2Category>,
        personalRules: List<LedgerV2PayeeRule>,
    ): ClassificationDecision {
        val validCatIds = categories.asSequence()
            .filter { !it.archived && it.type == request.direction.categoryType }
            .map { it.id }
            .toSet()

        request.manualCategoryId?.let { id ->
            if (id !in validCatIds) throw LedgerValidationException("人工指定的分类不存在、已停用或方向不符")
            return ClassificationDecision(id, ClassificationSource.MANUAL_OVERRIDE)
        }

        val normPayee = LedgerV2DefaultSeed.normalizeRuleKeyword(request.payee)
        val normCombined = LedgerV2DefaultSeed.normalizeRuleKeyword("${request.payee} ${request.note}")
        matchPersonal(request.direction, normPayee, normCombined, validCatIds, personalRules)?.let { return it }

        // 明确冲突也属于内置词层的最终结果，禁止较弱的账单提示替用户裁决。
        matchBuiltin(normPayee, request.note.trim().lowercase(), validCatIds)?.let { return it }

        val hint = request.billCategoryHint.trim()
        val hintedId = billCategoryHints[hint]
        if (hintedId != null && hintedId in validCatIds) {
            return ClassificationDecision(hintedId, ClassificationSource.BILL_CATEGORY_HINT, matchedKeyword = hint)
        }
        return ClassificationDecision(null, ClassificationSource.UNCLASSIFIED)
    }

    /** 新指定优先。换商家时只沿用仍可用的人工选择，自动建议及其默认备注一律重新计算。 */
    fun reclassifyOnPayeeChange(
        previousDecision: ClassificationDecision,
        updatedRequest: ClassificationRequest,
        categories: List<LedgerV2Category>,
        personalRules: List<LedgerV2PayeeRule>,
    ): ClassificationDecision {
        val oldId = previousDecision.categoryId
        if (updatedRequest.manualCategoryId == null &&
            previousDecision.source == ClassificationSource.MANUAL_OVERRIDE && oldId != null &&
            categories.any { it.id == oldId && !it.archived && it.type == updatedRequest.direction.categoryType }
        ) {
            return ClassificationDecision(oldId, ClassificationSource.MANUAL_OVERRIDE)
        }
        return classify(updatedRequest, categories, personalRules)
    }

    /** 在同一次快照内读取账本、分类和规则，确保建议与返回的修订号对应。 */
    fun classifyInLedger(
        database: LedgerV2Database,
        request: ClassificationRequest,
        ledgerId: String? = null,
    ): LedgerSnapshot<ClassificationDecision> = database.readSnapshot(ledgerId) { db, meta, state ->
        LedgerSnapshot(
            ledgerId = meta.ledgerId,
            revision = meta.revision,
            switchGeneration = state.switchGeneration,
            timezoneId = meta.timezoneId,
            data = classifyInDb(db, meta.ledgerId, request),
        )
    }

    /** 在调用方已有的读写事务内查询本账本、同方向的数据，不另开事务。 */
    internal fun classifyInDb(
        db: SQLiteDatabase,
        ledgerId: String,
        request: ClassificationRequest,
    ): ClassificationDecision {
        val type = request.direction.categoryType
        val categories = db.rows(
            """
            SELECT id, name, icon_name, color_value, sort_order, is_default, archived, created_at, updated_at
            FROM categories WHERE ledger_id = ? AND type = ?
            """,
            arrayOf(ledgerId, type.code),
        ) { c ->
            LedgerV2Category(
                ledgerId, c.getString(0), c.getString(1), type, c.getString(2), c.getInt(3), c.getInt(4),
                c.getInt(5) != 0, c.getInt(6) != 0, c.getLong(7), c.getLong(8),
            )
        }
        val rules = db.rows(
            """
            SELECT id, payee_keyword, normalized_keyword, category_id, default_note, created_at, updated_at
            FROM payee_rules WHERE ledger_id = ? AND direction = ?
            """,
            arrayOf(ledgerId, request.direction.code),
        ) { c ->
            LedgerV2PayeeRule(
                ledgerId, c.getString(0), request.direction, c.getString(1), c.getString(2),
                c.getString(3), c.getString(4), c.getLong(5), c.getLong(6),
            )
        }
        return classify(request, categories, rules)
    }

    private fun <T> SQLiteDatabase.rows(sql: String, args: Array<String>, read: (Cursor) -> T): List<T> =
        rawQuery(sql, args).use { cursor ->
            buildList { while (cursor.moveToNext()) add(read(cursor)) }
        }

    private val RuleDirection.categoryType: CategoryType
        get() = when (this) {
            RuleDirection.EXPENSE -> CategoryType.EXPENSE
            RuleDirection.INCOME -> CategoryType.INCOME
        }

    private fun matchPersonal(
        direction: RuleDirection,
        normPayee: String,
        normCombined: String,
        validCatIds: Set<String>,
        rules: List<LedgerV2PayeeRule>,
    ): ClassificationDecision? {
        // 精确匹配一定命中收款方且词长相同，因此只需再比较创建时间和 ID。
        // 包含匹配也检查拼接文本，允许仅备注有线索，或关键词横跨收款方和备注。
        val winner = rules.asSequence()
            .filter { it.direction == direction && it.categoryId in validCatIds && it.normalizedKeyword.isNotBlank() }
            .filter { normPayee.contains(it.normalizedKeyword) || normCombined.contains(it.normalizedKeyword) }
            .maxWithOrNull(
                compareBy<LedgerV2PayeeRule>(
                    { it.normalizedKeyword == normPayee },
                    { it.normalizedKeyword.length },
                    { normPayee.contains(it.normalizedKeyword) },
                    { it.createdAt },
                    { it.id },
                ),
            ) ?: return null
        val source = if (winner.normalizedKeyword == normPayee) {
            ClassificationSource.PERSONAL_RULE_EXACT
        } else {
            ClassificationSource.PERSONAL_RULE_CONTAINS
        }
        return ClassificationDecision(
            categoryId = winner.categoryId,
            source = source,
            matchedRuleId = winner.id,
            matchedKeyword = winner.payeeKeyword,
            suggestedDefaultNote = winner.defaultNote.takeIf { it.isNotEmpty() },
        )
    }

    private data class BuiltinMatch(
        val categoryId: String,
        val keyword: String,
        val exact: Boolean,
        val inPayee: Boolean,
    )

    // 完整字段命中优先，其次比词长，再比是否命中收款方。不能用分类 ID 或词典顺序打破平局。
    private val specificity = compareBy<BuiltinMatch>({ it.exact }, { it.keyword.length }, { it.inPayee })
    private val taobaoQuickCommerce = Regex("淘宝\\s*闪购")

    private fun matchBuiltin(
        normPayee: String,
        normNote: String,
        validCatIds: Set<String>,
    ): ClassificationDecision? {
        // 仅在内置层屏蔽「淘宝闪购」里的「淘宝」。用空格隔开两侧，避免拼出原文没有的词。
        val payee = normPayee.replace(taobaoQuickCommerce, " ")
        val note = normNote.replace(taobaoQuickCommerce, " ")
        val matches = mutableListOf<BuiltinMatch>()
        for ((categoryId, keywords) in builtinKeywords) {
            if (categoryId !in validCatIds) continue
            for (keyword in keywords) {
                val key = keyword.lowercase()
                val inPayee = payee.contains(key)
                if (inPayee || note.contains(key)) {
                    matches.add(BuiltinMatch(categoryId, keyword, payee == key || note == key, inPayee))
                }
            }
        }
        val best = matches.maxWithOrNull(specificity) ?: return null
        val candidates = matches.filter { specificity.compare(it, best) == 0 }
            .map { it.categoryId }.distinct().sorted()
        if (candidates.size > 1) {
            return ClassificationDecision(
                categoryId = null,
                source = ClassificationSource.UNCLASSIFIED,
                ambiguousCandidateCategoryIds = candidates,
            )
        }
        return ClassificationDecision(best.categoryId, ClassificationSource.BUILTIN_KEYWORD, matchedKeyword = best.keyword)
    }

    // 词典只关联种子分类 ID，分类改名不影响匹配。平台泛词「美团」只保留明确的服务组合。
    private val builtinKeywords = mapOf(
        CAT_EXP_SNACK to listOf(
            "瑞幸", "星巴克", "蜜雪冰城", "霸王茶姬", "喜茶", "奈雪", "古茗", "茶百道", "一点点",
            "沪上阿姨", "库迪", "幸运咖", "奶茶", "咖啡", "果茶", "甜品", "蛋糕", "面包", "零食",
            "良品铺子", "三只松鼠", "来伊份", "绝味", "周黑鸭", "冰淇淋",
        ),
        CAT_EXP_FOOD to listOf(
            "食堂", "餐厅", "饭堂", "外卖", "美团外卖", "饿了么", "麻辣烫", "米线", "拉面", "牛肉面",
            "拌饭", "盖浇饭", "炒饭", "饺子", "包子", "早餐", "午餐", "晚餐", "烧烤", "火锅", "海底捞",
            "肯德基", "麦当劳", "汉堡王", "华莱士", "塔斯汀", "沙县", "黄焖鸡", "快餐", "小吃", "餐饮",
            "美食", "食堂窗口",
        ),
        CAT_EXP_TRANSPORT to listOf(
            "地铁", "公交", "轨道交通", "滴滴", "高德打车", "花小猪", "曹操出行", "T3出行", "网约车",
            "出租车", "哈啰", "青桔", "美团单车", "共享单车", "12306", "铁路", "高铁", "火车票", "航空",
            "机票", "携程", "去哪儿", "飞猪", "加油", "停车", "高速",
        ),
        CAT_EXP_STUDY to listOf(
            "打印", "复印", "文具", "书店", "新华书店", "当当", "教材", "图书", "考研", "四六级",
            "报名费", "考试", "教务", "知网", "课程", "慕课", "学堂", "网课", "题库", "学习", "自助打印",
            "打印店",
        ),
        CAT_EXP_DORM to listOf(
            "电费", "水费", "网费", "宽带", "校园网", "联通", "移动", "电信", "话费", "充值中心", "宿舍",
            "宿管", "洗衣机", "海尔洗衣", "热水", "直饮水", "房租", "物业",
        ),
        CAT_EXP_MEDICAL to listOf(
            "医院", "校医院", "诊所", "药房", "大药房", "老百姓大药房", "益丰", "漱玉平民", "药店",
            "体检", "挂号", "牙科", "口腔", "眼科", "医疗", "医保",
        ),
        CAT_EXP_ENTERTAINMENT to listOf(
            "电影", "影城", "影院", "猫眼", "淘票票", "Steam", "腾讯游戏", "网易游戏", "米哈游", "原神",
            "王者", "B站", "哔哩哔哩", "爱奇艺", "优酷", "腾讯视频", "网易云音乐", "QQ音乐", "KTV",
            "台球", "网吧", "密室", "剧本杀", "游乐", "聚餐", "礼物",
        ),
        CAT_EXP_SHOPPING to listOf(
            "淘宝", "天猫", "京东", "拼多多", "唯品会", "得物", "闲鱼", "超市", "便利店", "罗森", "全家",
            "7-11", "711", "美宜佳", "屈臣氏", "名创优品", "小卖部", "百货", "日用", "快递", "菜鸟",
            "丰巢", "理发", "美发", "服饰", "鞋服",
        ),
        CAT_INC_LIVING to listOf(
            "生活费", "爸", "妈", "家里", "家用", "月费",
        ),
        CAT_INC_PARTTIME to listOf(
            "奖学金", "助学金", "工资", "兼职", "实习", "劳务", "稿费", "补贴", "补助",
        ),
        CAT_INC_REFUND to listOf(
            "退款", "退货", "返现", "赔付", "理赔", "退票", "差价", "立减",
        ),
        CAT_INC_TRANSFER to listOf(
            "红包", "转账", "群收款", "收款", "AA",
        ),
    )

    // 仅接受有明确信息的官方提示，不用提示反查可修改的分类名称。
    private val billCategoryHints = mapOf(
        "餐饮美食" to CAT_EXP_FOOD,
        "食品酒饮" to CAT_EXP_SNACK,
        "交通出行" to CAT_EXP_TRANSPORT,
        "日用百货" to CAT_EXP_SHOPPING,
        "服饰装扮" to CAT_EXP_SHOPPING,
        "数码电器" to CAT_EXP_SHOPPING,
        "家居家装" to CAT_EXP_SHOPPING,
        "生活服务" to CAT_EXP_SHOPPING,
        "文化休闲" to CAT_EXP_ENTERTAINMENT,
        "运动户外" to CAT_EXP_ENTERTAINMENT,
        "教育培训" to CAT_EXP_STUDY,
        "充值缴费" to CAT_EXP_DORM,
        "住房物业" to CAT_EXP_DORM,
        "医疗健康" to CAT_EXP_MEDICAL,
        "退款" to CAT_INC_REFUND,
        "转账红包" to CAT_INC_TRANSFER,
    )
}
