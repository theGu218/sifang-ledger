package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.ledger.ClassificationSource.BILL_CATEGORY_HINT
import io.github.thegu218.sifang_ledger.ledger.ClassificationSource.BUILTIN_KEYWORD
import io.github.thegu218.sifang_ledger.ledger.ClassificationSource.MANUAL_OVERRIDE
import io.github.thegu218.sifang_ledger.ledger.ClassificationSource.PERSONAL_RULE_CONTAINS
import io.github.thegu218.sifang_ledger.ledger.ClassificationSource.PERSONAL_RULE_EXACT
import io.github.thegu218.sifang_ledger.ledger.ClassificationSource.UNCLASSIFIED
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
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
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.RuleDirection.EXPENSE
import io.github.thegu218.sifang_ledger.storage.RuleDirection.INCOME
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T09：各入口共用分类优先级，真实读写仅使用临时账本。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerClassifierTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val categories = LedgerV2DefaultSeed.defaultCategories("a", 1L)
    private val expense = ClassificationRequest(EXPENSE)
    private val income = ClassificationRequest(INCOME)
    private val pending = ClassificationDecision(null, UNCLASSIFIED)

    private fun classify(request: ClassificationRequest, vararg rules: LedgerV2PayeeRule) =
        LedgerClassifier.classify(request, categories, rules.toList())

    private fun rule(
        id: String,
        keyword: String,
        categoryId: String = CAT_EXP_FOOD,
        note: String = "",
        createdAt: Long = 1L,
    ) = LedgerV2PayeeRule(
        "a", id, EXPENSE, keyword, LedgerV2DefaultSeed.normalizeRuleKeyword(keyword),
        categoryId, note, createdAt, createdAt,
    )

    @Test
    fun t09SpecificServicesAndProductsWinButPlatformsAloneStayUnclassified() {
        for (platform in listOf("淘宝闪购", "美团", "微信", "微信支付", "支付宝", "抖音", "快手")) {
            assertEquals(platform, pending, classify(expense.copy(platform = platform)))
            assertEquals(platform, pending, classify(expense.copy(payee = platform)))
            assertEquals(platform, pending, classify(expense.copy(note = "订单-$platform")))
        }
        val cases = listOf(
            Triple(expense.copy(payee = "美团单车"), CAT_EXP_TRANSPORT, "美团单车"),
            Triple(expense.copy(payee = "美团外卖"), CAT_EXP_FOOD, "美团外卖"),
            Triple(expense.copy(payee = "淘宝闪购", note = "黄焖鸡米饭"), CAT_EXP_FOOD, "黄焖鸡"),
            Triple(expense.copy(payee = "淘宝闪购-火锅"), CAT_EXP_FOOD, "火锅"),
        )
        for ((request, categoryId, keyword) in cases) {
            assertEquals(
                ClassificationDecision(categoryId, BUILTIN_KEYWORD, matchedKeyword = keyword),
                classify(request),
            )
        }
    }

    @Test
    fun historicalKeywordsCoverCampusExpensesAndIncome() {
        for ((text, categoryId) in mapOf(
            "二食堂三楼麻辣烫" to CAT_EXP_FOOD, "海底捞" to CAT_EXP_FOOD, "瑞幸咖啡" to CAT_EXP_SNACK,
            "中国铁路12306" to CAT_EXP_TRANSPORT, "t3出行" to CAT_EXP_TRANSPORT,
            "宿舍自助打印店" to CAT_EXP_STUDY, "校园网" to CAT_EXP_DORM, "校医院" to CAT_EXP_MEDICAL,
            "steam" to CAT_EXP_ENTERTAINMENT, "便利店" to CAT_EXP_SHOPPING,
        )) {
            assertEquals(text, categoryId, classify(expense.copy(payee = text)).categoryId)
        }
        for ((text, categoryId) in mapOf(
            "家里生活费" to CAT_INC_LIVING, "奖学金" to CAT_INC_PARTTIME,
            "淘宝订单退款" to CAT_INC_REFUND, "aa" to CAT_INC_TRANSFER,
        )) {
            assertEquals(text, categoryId, classify(income.copy(payee = text)).categoryId)
        }
    }

    @Test
    fun samePayeeNeverSharesCategoryOrNoteAcrossDirections() {
        val lunch = rule("out", "老王", CAT_EXP_FOOD, "午饭")
        val split = rule("in", "老王", CAT_INC_TRANSFER, "AA收款").copy(direction = INCOME)
        val pay = expense.copy(payee = "老王")
        val receive = income.copy(payee = "老王")
        assertEquals(
            ClassificationDecision(CAT_EXP_FOOD, PERSONAL_RULE_EXACT, "out", "老王", "午饭"),
            classify(pay, split, lunch),
        )
        assertEquals(
            ClassificationDecision(CAT_INC_TRANSFER, PERSONAL_RULE_EXACT, "in", "老王", "AA收款"),
            classify(receive, lunch, split),
        )
        // 分别验证规则方向和目标分类方向，任一不符都不能继承备注。
        assertEquals(pending, classify(pay, split.copy(categoryId = CAT_EXP_FOOD), split.copy(direction = EXPENSE)))
        assertEquals(pending, classify(receive, lunch))
        assertEquals(pending, classify(expense.copy(payee = "甲 乙"), rule("blank", " ").copy(normalizedKeyword = " ")))
    }

    @Test
    fun personalExactUsesNormalizedPayeeThenCreationTimeAndIdBeforeLongerContains() {
        val request = expense.copy(payee = "  A\t 店 ", note = "校园分店")
        val newest = rule("b", "a  店", CAT_EXP_STUDY, createdAt = 2L)
        val rules = listOf(
            newest.copy(id = "z", createdAt = 1L, updatedAt = 50L),
            newest.copy(id = "a"), newest, rule("long", "A 店 校园分店", createdAt = 3L),
        )
        val expected = ClassificationDecision(CAT_EXP_STUDY, PERSONAL_RULE_EXACT, "b", "a  店")
        assertEquals(expected, LedgerClassifier.classify(request, categories, rules))
        assertEquals(expected, LedgerClassifier.classify(request, categories, rules.reversed()))
    }

    @Test
    fun containsPrefersLengthThenPayeeThenCreationTimeAndIdAndOverridesBuiltins() {
        val request = expense.copy(payee = "瑞幸咖啡店", note = "校内聚餐")
        val coffee = rule("a", "瑞幸", CAT_EXP_ENTERTAINMENT, "社团")
        val dinner = rule("z", "聚餐", createdAt = 9L)
        assertEquals(
            ClassificationDecision(CAT_EXP_ENTERTAINMENT, PERSONAL_RULE_CONTAINS, "a", "瑞幸", "社团"),
            classify(request, dinner, coffee),
        )
        val longer = rule("long", "校内聚餐")
        assertEquals("long", classify(request, coffee, longer).matchedRuleId)
        assertEquals("long", classify(request.copy(payee = ""), longer).matchedRuleId)
        assertEquals("both", classify(request, coffee, rule("both", "咖啡店 校内")).matchedRuleId)
        val newer = rule("b", "咖啡", createdAt = 2L)
        val older = coffee.copy(id = "z", updatedAt = 99L)
        assertEquals("b", classify(request, older, newer).matchedRuleId)
        assertEquals("z", classify(request, newer, older.copy(createdAt = 2L)).matchedRuleId)
        assertEquals(PERSONAL_RULE_EXACT, classify(expense.copy(payee = "瑞幸"), coffee).source)
    }

    @Test
    fun stableIdsSurviveRenamingAndArchivedCategoriesCannotBeRecommended() {
        val renamed = categories.map { if (it.id == CAT_EXP_FOOD) it.copy(name = "干饭") else it }
        val archived = renamed.map { if (it.id == CAT_EXP_FOOD) it.copy(archived = true) else it }
        val request = expense.copy(payee = "二食堂")
        assertEquals(
            ClassificationDecision(CAT_EXP_FOOD, BUILTIN_KEYWORD, matchedKeyword = "食堂"),
            LedgerClassifier.classify(request, renamed, emptyList()),
        )
        val allLayers = request.copy(billCategoryHint = "餐饮美食")
        val rules = listOf(rule("lunch", "二食堂", note = "午饭"))
        assertEquals(pending, LedgerClassifier.classify(allLayers, archived, rules))
        assertEquals(pending, LedgerClassifier.classify(allLayers, emptyList(), rules))
        assertEquals(
            CAT_EXP_SNACK,
            LedgerClassifier.classify(expense.copy(payee = "咖啡 火锅"), archived, rules).categoryId,
        )
    }

    @Test
    fun manualOverrideWinsAndNewInvalidSelectionAlwaysThrows() {
        val request = expense.copy(payee = "瑞幸", billCategoryHint = "教育培训", manualCategoryId = CAT_EXP_DORM)
        val rules = listOf(rule("coffee", "瑞幸", note = "午饭"))
        val manual = LedgerClassifier.classify(request, categories, rules)
        assertEquals(ClassificationDecision(CAT_EXP_DORM, MANUAL_OVERRIDE), manual)
        val archived = categories.map { if (it.id == CAT_EXP_FOOD) it.copy(archived = true) else it }
        for (invalid in listOf("missing", "", CAT_INC_TRANSFER, CAT_EXP_FOOD)) {
            val updated = request.copy(manualCategoryId = invalid)
            val error = assertThrows(LedgerValidationException::class.java) {
                LedgerClassifier.classify(updated, archived, rules)
            }
            assertEquals("人工指定的分类不存在、已停用或方向不符", error.message)
            assertThrows(LedgerValidationException::class.java) {
                LedgerClassifier.reclassifyOnPayeeChange(manual, updated, archived, rules)
            }
        }
    }

    @Test
    fun changingPayeeDropsOldSuggestionsAndOnlyKeepsValidManualChoices() {
        val rules = listOf(rule("lunch", "老王", note = "午饭"))
        val old = LedgerClassifier.classify(expense.copy(payee = "老王"), categories, rules)
        val next = expense.copy(payee = "地铁")
        val manual = classify(expense.copy(manualCategoryId = CAT_EXP_FOOD))
        fun change(previous: ClassificationDecision, updated: ClassificationRequest) =
            LedgerClassifier.reclassifyOnPayeeChange(previous, updated, categories, rules)

        assertEquals(pending, change(old, expense.copy(payee = "美团")))
        assertEquals(classify(next), change(old, next))
        assertEquals(manual, change(manual, next))
        assertEquals(
            ClassificationDecision(CAT_EXP_STUDY, MANUAL_OVERRIDE),
            change(manual, next.copy(manualCategoryId = CAT_EXP_STUDY)),
        )
        val refund = income.copy(payee = "退款")
        assertEquals(classify(refund), change(manual, refund))
        val archived = categories.map { if (it.id == CAT_EXP_FOOD) it.copy(archived = true) else it }
        assertEquals(classify(next), LedgerClassifier.reclassifyOnPayeeChange(manual, next, archived, rules))
    }

    @Test
    fun tiedBuiltinCategoriesStayPendingEvenWithAnOfficialHint() {
        for ((text, ids) in mapOf(
            "咖啡 火锅" to listOf(CAT_EXP_FOOD, CAT_EXP_SNACK),
            "书店 超市" to listOf(CAT_EXP_SHOPPING, CAT_EXP_STUDY),
            "奶茶 咖啡 火锅 超市" to listOf(CAT_EXP_FOOD, CAT_EXP_SHOPPING, CAT_EXP_SNACK),
        )) {
            assertEquals(
                ClassificationDecision(null, UNCLASSIFIED, ambiguousCandidateCategoryIds = ids),
                classify(expense.copy(payee = text, billCategoryHint = "交通出行")),
            )
        }
    }

    @Test
    fun builtinSpecificityUsesExactThenLengthThenPayee() {
        assertEquals(CAT_EXP_FOOD, classify(expense.copy(payee = "火锅", note = "路过老百姓大药房")).categoryId)
        assertEquals(CAT_EXP_MEDICAL, classify(expense.copy(payee = "超市 老百姓大药房")).categoryId)
        assertEquals(CAT_EXP_MEDICAL, classify(expense.copy(payee = "小超市", note = "老百姓大药房购药")).categoryId)
        assertEquals(CAT_EXP_STUDY, classify(expense.copy(payee = "小书店", note = "路过超市")).categoryId)
        assertEquals(CAT_EXP_SNACK, classify(expense.copy(payee = "咖啡 奶茶")).categoryId)
    }

    @Test
    fun onlyMappedHintsOfTheRightDirectionApplyAndOnlyAfterKeywords() {
        for ((hint, id) in mapOf(
            "餐饮美食" to CAT_EXP_FOOD, "食品酒饮" to CAT_EXP_SNACK, "交通出行" to CAT_EXP_TRANSPORT,
            "日用百货" to CAT_EXP_SHOPPING, "服饰装扮" to CAT_EXP_SHOPPING, "数码电器" to CAT_EXP_SHOPPING,
            "家居家装" to CAT_EXP_SHOPPING, "生活服务" to CAT_EXP_SHOPPING, "文化休闲" to CAT_EXP_ENTERTAINMENT,
            "运动户外" to CAT_EXP_ENTERTAINMENT, "教育培训" to CAT_EXP_STUDY, "充值缴费" to CAT_EXP_DORM,
            "住房物业" to CAT_EXP_DORM, "医疗健康" to CAT_EXP_MEDICAL,
            "退款" to CAT_INC_REFUND, "转账红包" to CAT_INC_TRANSFER,
        )) {
            val request = if (id == CAT_INC_REFUND || id == CAT_INC_TRANSFER) income else expense
            assertEquals(
                ClassificationDecision(id, BILL_CATEGORY_HINT, matchedKeyword = hint),
                classify(request.copy(payee = "美团", billCategoryHint = " $hint ")),
            )
        }
        for (hint in listOf("商户消费", "扫二维码付款", "其他", "其它", "/", "-", " ", "退款", "未知提示")) {
            assertEquals(hint, pending, classify(expense.copy(billCategoryHint = hint)))
        }
        assertEquals(pending, classify(income.copy(billCategoryHint = "交通出行")))
        assertEquals(CAT_EXP_FOOD, classify(expense.copy(payee = "食堂", billCategoryHint = "交通出行")).categoryId)
    }

    @Test
    fun rememberedRuleHasIdenticalSnapshotsAcrossFourInputsAndReopen() {
        val file = folder.newFile("t09.db")
        val manual = expense.copy(payee = "老王")
        val requests = listOf(
            manual, // 手记
            manual.copy(platform = "支付宝", note = "火锅"), // 主动选图预填
            manual.copy(platform = "微信支付", billCategoryHint = "交通出行"), // 官方账单预览
            manual.copy(platform = "微信", note = "扫码付款"), // 后台采集
        )
        val expected = LedgerV2Database(file).use { database ->
            val state = database.initializeActiveLedger("a")
            database.createStagingLedger("b", seedDefaults = true)
            val result = LedgerWriteEngine(database).recordExpense(
                OperationContext("a", state.switchGeneration, "lunch", "lunch-hash"),
                RecordExpenseCommand(
                    amountCents = 1500L, accountId = ACC_WECHAT, occurredAt = 1_774_628_100_000L,
                    payee = "老王", categoryId = CAT_EXP_FOOD,
                    rememberRule = PayeeRuleUpsertDraft("老王", CAT_EXP_FOOD, "午饭"),
                ),
            )
            val ruleId = checkNotNull(result.data.upsertedRule).id
            val snapshot = LedgerClassifier.classifyInLedger(database, manual)
            assertEquals("a", snapshot.ledgerId)
            assertEquals(result.revision, snapshot.revision)
            assertEquals(state.switchGeneration, snapshot.switchGeneration)
            assertEquals(
                ClassificationDecision(CAT_EXP_FOOD, PERSONAL_RULE_EXACT, ruleId, "老王", "午饭"),
                snapshot.data,
            )
            for (request in requests) {
                assertEquals(snapshot, LedgerClassifier.classifyInLedger(database, request, "a"))
            }
            val other = LedgerClassifier.classifyInLedger(database, manual, "b")
            assertEquals("b", other.ledgerId)
            assertEquals(0L, other.revision)
            assertEquals(pending, other.data)
            snapshot
        }
        LedgerV2Database(file).use { reopened ->
            for (request in requests) {
                assertEquals(expected, LedgerClassifier.classifyInLedger(reopened, request))
            }
        }
    }
}
