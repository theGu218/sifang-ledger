package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_BANK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_OTHER
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_SHOPPING
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_TRANSPORT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_LIVING
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import java.io.File
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T01–T05 独立手算验收夹具（一分钱不能差）。
 *
 * 覆盖：PRD 第 3 节整本示例账（T01+T02+T03 串联 + 关库重开）、T04 多笔部分退款至全退、
 * T05 室友还款与生活费提现、PRD 第 6 节「本月至今 vs 上月同期」完整算例（T13）、
 * T14 分类消费占比与分类预算使用率独立口径。
 *
 * [LedgerQueryEngine] 由下一棒实现，本文件只按约定的 4 个公开签名调用：
 * queryAccountOverview / queryMonthlySummary / queryMonthToDateComparison / queryExpenseDetailsByIds。
 * 金额一律为 Long 型分；兼容 minSdk 24，全程不使用 java.time。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerAcceptanceT01ToT05Test {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    private val file get() = File(tempFolder.root, "acceptance.db")
    private lateinit var database: LedgerV2Database
    private lateinit var writer: LedgerWriteEngine
    private lateinit var queries: LedgerQueryEngine

    @Before
    fun openLedger() {
        // 每个用例独享一个临时库文件；默认时区 Asia/Shanghai，初始代际为 1。
        database = LedgerV2Database(file)
        database.initializeActiveLedger("a", nowMs = 1L)
        writer = LedgerWriteEngine(database)
        queries = LedgerQueryEngine(database)
    }

    @After
    fun closeLedger() = database.close()

    /** 同一请求复用操作编号与载荷哈希；重放时必须携带完全相同的上下文。 */
    private fun ctx(id: String) = OperationContext("a", 1L, id, "hash-$id")

    /** 上海本地时间 -> UTC 毫秒。严格公历、默认正午，兼容 minSdk 24，不使用 java.time。 */
    private fun shanghaiMs(year: Int, month: Int, day: Int, hour: Int = 12, minute: Int = 0): Long {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("Asia/Shanghai"), Locale.ROOT)
        calendar.gregorianChange = Date(Long.MIN_VALUE)
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, 0)
        return calendar.timeInMillis
    }

    /** 从概览中取单个账户余额。 */
    private fun balanceOf(overview: AccountOverview, accountId: String): Long =
        overview.accounts.single { it.account.id == accountId }.balanceCents

    /** 一次断言微信、银行卡与已核实合计三个手算值。 */
    private fun assertBalances(overview: AccountOverview, wechat: Long, bank: Long, total: Long) {
        assertEquals(wechat, balanceOf(overview, ACC_WECHAT))
        assertEquals(bank, balanceOf(overview, ACC_BANK))
        assertEquals(total, overview.verifiedTotalBalanceCents)
    }

    /** 期初：微信 20000 分、银行卡 50000 分。 */
    private fun seedOpeningBalances() {
        writer.setAccountInitialBalance(ctx("open-wechat"), SetAccountInitialBalanceCommand(ACC_WECHAT, 20_000L))
        writer.setAccountInitialBalance(ctx("open-bank"), SetAccountInitialBalanceCommand(ACC_BANK, 50_000L))
    }

    /** 按商家批量记支出：金额与归属日一一对应，全部落在对比窗口内。 */
    private fun merchantSeries(
        prefix: String,
        month: Int,
        categoryId: String,
        payee: String,
        amounts: List<Long>,
        days: List<Int>,
    ) {
        assertEquals(amounts.size, days.size)
        amounts.forEachIndexed { index, cents ->
            writer.recordExpense(
                ctx("$prefix-$index"),
                RecordExpenseCommand(
                    cents, ACC_BANK, categoryId, shanghaiMs(2026, month, days[index]),
                    payee = payee, txId = "$prefix-$index",
                ),
            )
        }
    }

    /**
     * 验收 1（T01+T02+T03 串联）：PRD 第 3 节整本示例账。
     * 期初 -> 提现申请 -> 发起提现（另扣手续费）-> 到账 -> 待核支出 -> 补账户（幂等重放）
     * -> 购物 -> 跨月退款；最后关闭数据库并重开同一文件，快照必须完全一致。
     */
    @Test
    fun t01ToT03FullLedgerExampleSurvivesCloseAndReopen() {
        // 步骤 1：期初微信 20000、银行卡 50000；查 2026-03-01 概览合计 70000，3 月净消费 0。
        seedOpeningBalances()
        val opening = queries.queryAccountOverview("2026-03-01").data
        assertBalances(opening, 20_000L, 50_000L, 70_000L)
        assertEquals(0L, opening.pendingExpenseTotalCents)
        assertEquals(0, opening.pendingExpenseCount)
        assertEquals(0L, opening.inTransitTotalCents)
        assertEquals(0, opening.inTransitCount)
        assertEquals(0L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)

        // 步骤 2：3/5 提现申请只留回执不动账：余额不变、无在途，3 月净消费仍 0。
        writer.recordTransferApplication(
            ctx("t01-apply"),
            TransferApplicationCommand(ACC_WECHAT, ACC_BANK, 10_000L, shanghaiMs(2026, 3, 5, 9), "提现申请"),
        )
        val applied = queries.queryAccountOverview("2026-03-05").data
        assertBalances(applied, 20_000L, 50_000L, 70_000L)
        assertEquals(0L, applied.inTransitTotalCents)
        assertEquals(0, applied.inTransitCount)
        assertEquals(0L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)

        // 步骤 3：3/5 微信发起提现本金 10000、另扣手续费 10：
        // 微信 9990、银行卡 50000、已核实合计 59990、在途 10000（1 笔），3 月净消费 10。
        val initiated = writer.initiateTransfer(
            ctx("t01-withdraw"),
            InitiateTransferCommand(
                ACC_WECHAT, 10_000L, shanghaiMs(2026, 3, 5, 10), txId = "t01-transfer",
                feeSpec = TransferFeeSpec(10L, TransferFeeMode.EXTRA_FEE, categoryId = CAT_EXP_OTHER),
            ),
        )
        assertFalse(initiated.replayed)
        val inTransit = queries.queryAccountOverview("2026-03-05").data
        assertBalances(inTransit, 9_990L, 50_000L, 59_990L)
        assertEquals(10_000L, inTransit.inTransitTotalCents)
        assertEquals(1, inTransit.inTransitCount)
        assertEquals(10L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)

        // 步骤 4：3/5 提现到账银行卡：微信 9990、银行卡 60000、合计 69990、在途清零；净消费 10、普通收入 0。
        writer.completeTransfer(
            ctx("t01-arrive"),
            CompleteTransferCommand("t01-transfer", 1L, ACC_BANK, shanghaiMs(2026, 3, 5, 15)),
        )
        val arrived = queries.queryAccountOverview("2026-03-05").data
        assertBalances(arrived, 9_990L, 60_000L, 69_990L)
        assertEquals(0L, arrived.inTransitTotalCents)
        assertEquals(0, arrived.inTransitCount)
        val marchAfterArrival = queries.queryMonthlySummary("2026-03").data
        assertEquals(10L, marchAfterArrival.netExpenseCents)
        assertEquals(0L, marchAfterArrival.ordinaryIncomeCents)

        // 步骤 5：3/8 淘宝闪购点餐 2000 未选账户：余额不变、待核支出 2000（1 笔），3 月净消费 2010。
        writer.recordExpense(
            ctx("t01-food"),
            RecordExpenseCommand(
                2_000L, null, CAT_EXP_FOOD, shanghaiMs(2026, 3, 8, 12, 30),
                platform = "淘宝闪购", channel = "支付宝", txId = "t01-food",
            ),
        )
        val pending = queries.queryAccountOverview("2026-03-08").data
        assertBalances(pending, 9_990L, 60_000L, 69_990L)
        assertEquals(2_000L, pending.pendingExpenseTotalCents)
        assertEquals(1, pending.pendingExpenseCount)
        assertEquals(2_010L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)

        // 步骤 6：补选银行卡并用同一 operationId 重试一次（必须命中幂等重放）：
        // 微信 9990、银行卡 58000、合计 67990、待核清零，3 月净消费仍 2010。
        val assignCmd = AssignAccountCommand("t01-food", 1L, ACC_BANK)
        val assigned = writer.assignAccountToPendingExpense(ctx("t01-assign"), assignCmd)
        assertFalse(assigned.replayed)
        val replayed = writer.assignAccountToPendingExpense(ctx("t01-assign"), assignCmd)
        assertTrue(replayed.replayed)
        assertEquals(assigned.copy(replayed = true), replayed)
        val assignedOverview = queries.queryAccountOverview("2026-03-08").data
        assertBalances(assignedOverview, 9_990L, 58_000L, 67_990L)
        assertEquals(0L, assignedOverview.pendingExpenseTotalCents)
        assertEquals(0, assignedOverview.pendingExpenseCount)
        assertEquals(2_010L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)

        // 步骤 7：3/28 银行卡购物 10000：查 2026-03-31 概览微信 9990、银行卡 48000、合计 57990，3 月净消费 12010。
        writer.recordExpense(
            ctx("t01-shopping"),
            RecordExpenseCommand(
                10_000L, ACC_BANK, CAT_EXP_SHOPPING, shanghaiMs(2026, 3, 28, 20),
                payee = "某网店", txId = "t01-shopping",
            ),
        )
        assertBalances(queries.queryAccountOverview("2026-03-31").data, 9_990L, 48_000L, 57_990L)
        assertEquals(12_010L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)

        // 步骤 8：4/2 购物退款 3000 退回银行卡：退款按到账日归属，3 月期末余额一分不变。
        writer.recordRefund(
            ctx("t01-refund"),
            RecordRefundCommand("t01-shopping", 3_000L, ACC_BANK, shanghaiMs(2026, 4, 2, 10), txId = "t01-refund"),
        )
        val marchClosing = queries.queryAccountOverview("2026-03-31")
        assertBalances(marchClosing.data, 9_990L, 48_000L, 57_990L)
        val aprilOverview = queries.queryAccountOverview("2026-04-02")
        assertBalances(aprilOverview.data, 9_990L, 51_000L, 60_990L)

        // 步骤 9：3 月汇总（退款截止 2026-03-31）：4 月退款不计入，净消费仍 12010。
        val marchCut = queries.queryMonthlySummary("2026-03", refundAsOfDate = "2026-03-31")
        assertEquals(12_010L, marchCut.data.netExpenseCents)

        // 步骤 10：3 月汇总（不限退款截止）：毛支出 12010、冲减 3000、净消费 9010、支出 3 笔（手续费+点餐+购物）。
        val marchFull = queries.queryMonthlySummary("2026-03")
        with(marchFull.data) {
            assertEquals(12_010L, grossExpenseCents)
            assertEquals(3_000L, refundedExpenseCents)
            assertEquals(9_010L, netExpenseCents)
            assertEquals(3, expenseCount)
            // 购物那笔明细净额 7000，关联退款恰为 2026-04-02 到账的 3000 分。
            val shopping = expenseDetails.single { it.transaction.id == "t01-shopping" }
            assertEquals(10_000L, shopping.grossAmountCents)
            assertEquals(3_000L, shopping.refundedAmountCents)
            assertEquals(7_000L, shopping.netAmountCents)
            val linked = shopping.linkedRefunds.single()
            assertEquals("t01-refund", linked.refundTxId)
            assertEquals("t01-shopping", linked.originalTxId)
            assertEquals(3_000L, linked.amountCents)
            assertEquals("2026-04-02", linked.arrivalDate)
            // 分类与商家两种聚合口径都必须与净消费 9010 对账一致。
            assertEquals(9_010L, categories.sumOf { it.netExpenseCents })
            assertEquals(9_010L, merchants.sumOf { it.netExpenseCents })
        }

        // 步骤 11：4 月汇总：净消费 0、普通收入 0，仅 1 笔退款流入 3000（原单 2026-03-28、到账 2026-04-02）。
        val aprilSummary = queries.queryMonthlySummary("2026-04")
        with(aprilSummary.data) {
            assertEquals(0L, netExpenseCents)
            assertEquals(0L, ordinaryIncomeCents)
            assertEquals(3_000L, refundInflowTotalCents)
            assertEquals(1, refundInflows.size)
            val inflow = refundInflows.single()
            assertEquals("t01-refund", inflow.refundTxId)
            assertEquals("t01-shopping", inflow.originalTxId)
            assertEquals("2026-03-28", inflow.originalBizDate)
            assertEquals("2026-04-02", inflow.arrivalDate)
            assertEquals(3_000L, inflow.amountCents)
        }

        // 步骤 12：关闭数据库并重开同一文件：四个快照的 revision 与核心数据必须完全相等
        //（数据类整体相等即逐字段覆盖 revision、switchGeneration、时区与全部载荷）。
        database.close()
        database = LedgerV2Database(file)
        writer = LedgerWriteEngine(database)
        queries = LedgerQueryEngine(database)
        assertEquals(marchClosing, queries.queryAccountOverview("2026-03-31"))
        assertEquals(aprilOverview, queries.queryAccountOverview("2026-04-02"))
        val reopenedMarch = queries.queryMonthlySummary("2026-03")
        assertEquals(marchFull.revision, reopenedMarch.revision)
        assertEquals(marchFull, reopenedMarch)
        assertEquals(aprilSummary, queries.queryMonthlySummary("2026-04"))
    }

    /**
     * 验收 2（T04）：多笔部分退款至全退 + 重复退款幂等 + 超退 1 分拦截。
     * 3/10 购物 10000 -> 4/1 退 3000 -> 同操作编号重试（重放）-> 4/5 退 7000 -> 再退 1 分必须被拒绝。
     */
    @Test
    fun t04PartialRefundsToFullWithIdempotentReplayAndOverRefundRejected() {
        // 步骤 1：3/10 银行卡购物 10000。
        writer.recordExpense(
            ctx("t04-buy"),
            RecordExpenseCommand(
                10_000L, ACC_BANK, CAT_EXP_SHOPPING, shanghaiMs(2026, 3, 10),
                payee = "某网店", txId = "t04-original",
            ),
        )

        // 步骤 2：4/1 第一笔部分退款 3000。
        val firstCmd = RecordRefundCommand("t04-original", 3_000L, ACC_BANK, shanghaiMs(2026, 4, 1), txId = "t04-r1")
        val first = writer.recordRefund(ctx("t04-r1"), firstCmd)
        assertFalse(first.replayed)

        // 步骤 3：同一 operationId、同一载荷重试：命中幂等重放，不重复入账。
        val retry = writer.recordRefund(ctx("t04-r1"), firstCmd)
        assertTrue(retry.replayed)
        assertEquals(first.copy(replayed = true), retry)

        // 步骤 4：4/5 第二笔退款 7000，累计恰好等于原单金额（全退）。
        writer.recordRefund(
            ctx("t04-r2"),
            RecordRefundCommand("t04-original", 7_000L, ACC_BANK, shanghaiMs(2026, 4, 5), txId = "t04-r2"),
        )

        // 步骤 5：再退 1 分即超退，必须抛 LedgerValidationException。
        assertThrows(LedgerValidationException::class.java) {
            writer.recordRefund(
                ctx("t04-extra"),
                RecordRefundCommand("t04-original", 1L, ACC_BANK, shanghaiMs(2026, 4, 6), txId = "t04-extra"),
            )
        }

        // 步骤 6：3 月汇总：毛支出 10000、退款冲减 10000、净消费 0、支出 1 笔。
        val march = queries.queryMonthlySummary("2026-03").data
        assertEquals(10_000L, march.grossExpenseCents)
        assertEquals(10_000L, march.refundedExpenseCents)
        assertEquals(0L, march.netExpenseCents)
        assertEquals(1, march.expenseCount)

        // 步骤 7：4 月汇总：净消费 0、普通收入 0、退款流入合计 10000 共 2 笔。
        val april = queries.queryMonthlySummary("2026-04").data
        assertEquals(0L, april.netExpenseCents)
        assertEquals(0L, april.ordinaryIncomeCents)
        assertEquals(10_000L, april.refundInflowTotalCents)
        assertEquals(2, april.refundInflows.size)
    }

    /**
     * 验收 3（T05）：室友还款与生活费提现。
     * 3/12 付饭钱 6000 + 3/13 收室友转账 4000；4/1 微信收生活费 150000 + 4/2 提现 100000 到银行卡。
     */
    @Test
    fun t05RoommateRepaymentAndAllowanceWithdrawalUseCorrectBuckets() {
        // 步骤 1：3/12 付饭钱 6000（餐饮）。
        writer.recordExpense(
            ctx("t05-meal"),
            RecordExpenseCommand(6_000L, ACC_BANK, CAT_EXP_FOOD, shanghaiMs(2026, 3, 12), payee = "食堂", txId = "t05-meal"),
        )

        // 步骤 2：3/13 收室友转账 4000，按普通收入入账（不是退款，也不冲减餐饮消费）。
        writer.recordIncome(
            ctx("t05-roommate"),
            RecordIncomeCommand(4_000L, ACC_BANK, null, shanghaiMs(2026, 3, 13), payee = "室友", txId = "t05-roommate"),
        )

        // 步骤 3：3 月餐饮净消费 6000、普通收入 4000（1 笔）。
        val march = queries.queryMonthlySummary("2026-03").data
        assertEquals(6_000L, march.netExpenseCents)
        assertEquals(6_000L, march.categories.single { it.categoryId == CAT_EXP_FOOD }.netExpenseCents)
        assertEquals(4_000L, march.ordinaryIncomeCents)
        assertEquals(1, march.incomeCount)

        // 步骤 4：4/1 微信收生活费 150000。
        writer.recordIncome(
            ctx("t05-living"),
            RecordIncomeCommand(150_000L, ACC_WECHAT, CAT_INC_LIVING, shanghaiMs(2026, 4, 1), txId = "t05-living"),
        )

        // 步骤 5：4/2 提现 100000 到银行卡：转账两边已核实，不产生收入也不产生消费。
        writer.recordCompletedTransfer(
            ctx("t05-withdraw"),
            RecordCompletedTransferCommand(ACC_WECHAT, ACC_BANK, 100_000L, shanghaiMs(2026, 4, 2), txId = "t05-transfer"),
        )

        // 步骤 6：4 月普通收入仍仅 150000（1 笔）、净消费 0、无退款流入。
        val april = queries.queryMonthlySummary("2026-04").data
        assertEquals(150_000L, april.ordinaryIncomeCents)
        assertEquals(1, april.incomeCount)
        assertEquals(0L, april.netExpenseCents)
        assertEquals(0L, april.refundInflowTotalCents)
    }

    /**
     * 验收 4（T13）：PRD 第 6 节首页「本月至今 vs 上月同期」完整算例。
     * 截止 2026-04-12：本期 4/1–4/12 净消费 42000，上期 3/1–3/12 净消费 35000，差额 +7000；
     * 窗口外干扰消费（3/20 的 50000、4/15 的 99900）不得进入对比。
     */
    @Test
    fun t13MonthToDateComparisonMatchesPrdSection6Example() {
        // 步骤 1：3 月 1–12 日餐饮 18000 = 二食堂 9000（2500+2500+2000+2000）
        // + 校门口面馆 6000（1500×4）+ 早餐铺 3000（1000×3）。
        merchantSeries("t13-m3-canteen", 3, CAT_EXP_FOOD, "二食堂", listOf(2_500L, 2_500L, 2_000L, 2_000L), listOf(1, 3, 6, 9))
        merchantSeries("t13-m3-noodle", 3, CAT_EXP_FOOD, "校门口面馆", List(4) { 1_500L }, listOf(2, 5, 8, 11))
        merchantSeries("t13-m3-breakfast", 3, CAT_EXP_FOOD, "早餐铺", List(3) { 1_000L }, listOf(4, 7, 12))

        // 步骤 2：3 月交通 7000（3500×2）、购物日用 10000（1 笔）。
        merchantSeries("t13-m3-metro", 3, CAT_EXP_TRANSPORT, "地铁", List(2) { 3_500L }, listOf(5, 10))
        merchantSeries("t13-m3-market", 3, CAT_EXP_SHOPPING, "超市", listOf(10_000L), listOf(7))

        // 步骤 3：3/20 超过 12 日边界的干扰消费 50000，不得计入上期。
        writer.recordExpense(
            ctx("t13-m3-noise"),
            RecordExpenseCommand(50_000L, ACC_BANK, CAT_EXP_OTHER, shanghaiMs(2026, 3, 20), payee = "干扰大额", txId = "t13-m3-noise"),
        )

        // 步骤 4：4 月 1–12 日餐饮 27000 = 二食堂 15000（2500×6）
        // + 校门口面馆 8000（1000×8）+ 早餐铺 4000（800×5）。
        merchantSeries("t13-m4-canteen", 4, CAT_EXP_FOOD, "二食堂", List(6) { 2_500L }, listOf(1, 2, 4, 6, 8, 11))
        merchantSeries("t13-m4-noodle", 4, CAT_EXP_FOOD, "校门口面馆", List(8) { 1_000L }, listOf(1, 2, 3, 5, 6, 8, 10, 12))
        merchantSeries("t13-m4-breakfast", 4, CAT_EXP_FOOD, "早餐铺", List(5) { 800L }, listOf(2, 4, 6, 9, 12))

        // 步骤 5：4 月交通 5000（2500×2）、购物日用 10000（1 笔）。
        merchantSeries("t13-m4-metro", 4, CAT_EXP_TRANSPORT, "地铁", List(2) { 2_500L }, listOf(3, 11))
        merchantSeries("t13-m4-market", 4, CAT_EXP_SHOPPING, "超市", listOf(10_000L), listOf(8))

        // 步骤 6：4/15 未来日期的干扰消费 99900，不得计入本期。
        writer.recordExpense(
            ctx("t13-m4-noise"),
            RecordExpenseCommand(99_900L, ACC_BANK, CAT_EXP_OTHER, shanghaiMs(2026, 4, 15), payee = "干扰大额", txId = "t13-m4-noise"),
        )

        // 步骤 7：截止 2026-04-12 的月至今对比：起止日、天数、总额与差额全部手算核对。
        val comparison = queries.queryMonthToDateComparison("2026-04-12").data
        assertEquals("2026-04-12", comparison.asOfDate)
        assertEquals("2026-04-01", comparison.currentStartDate)
        assertEquals("2026-04-12", comparison.currentEndDate)
        assertEquals("2026-03-01", comparison.previousStartDate)
        assertEquals("2026-03-12", comparison.previousEndDate)
        assertFalse(comparison.daysDiffer)
        assertTrue(comparison.hasComparisonData)
        assertEquals(42_000L, comparison.currentNetExpenseCents)
        assertEquals(35_000L, comparison.previousNetExpenseCents)
        assertEquals(7_000L, comparison.deltaCents)

        // 步骤 8：分类差额：餐饮 +9000、交通 -2000、购物日用 0；分类差额合计恰为 7000。
        val food = comparison.categoryDiffs.single { it.categoryId == CAT_EXP_FOOD }
        val transport = comparison.categoryDiffs.single { it.categoryId == CAT_EXP_TRANSPORT }
        val shopping = comparison.categoryDiffs.single { it.categoryId == CAT_EXP_SHOPPING }
        assertEquals(27_000L, food.currentNetExpenseCents)
        assertEquals(18_000L, food.previousNetExpenseCents)
        assertEquals(9_000L, food.deltaCents)
        assertEquals(5_000L, transport.currentNetExpenseCents)
        assertEquals(7_000L, transport.previousNetExpenseCents)
        assertEquals(-2_000L, transport.deltaCents)
        assertEquals(10_000L, shopping.currentNetExpenseCents)
        assertEquals(10_000L, shopping.previousNetExpenseCents)
        assertEquals(0L, shopping.deltaCents)
        assertEquals(7_000L, comparison.categoryDiffs.sumOf { it.deltaCents })

        // 步骤 9：餐饮下商家差异顺序与数值精确匹配：
        // [0] 二食堂 +6000、[1] 校门口面馆 +2000、[2] 早餐铺 +1000，合计 9000。
        assertEquals(3, food.merchantDiffs.size)
        val canteen = food.merchantDiffs[0]
        assertEquals("merchant:二食堂", canteen.merchantKey)
        assertEquals("二食堂", canteen.displayName)
        assertEquals(6, canteen.currentExpenseCount)
        assertEquals(4, canteen.previousExpenseCount)
        assertEquals(15_000L, canteen.currentNetExpenseCents)
        assertEquals(9_000L, canteen.previousNetExpenseCents)
        assertEquals(6_000L, canteen.deltaCents)
        val noodle = food.merchantDiffs[1]
        assertEquals("merchant:校门口面馆", noodle.merchantKey)
        assertEquals("校门口面馆", noodle.displayName)
        assertEquals(8, noodle.currentExpenseCount)
        assertEquals(4, noodle.previousExpenseCount)
        assertEquals(8_000L, noodle.currentNetExpenseCents)
        assertEquals(6_000L, noodle.previousNetExpenseCents)
        assertEquals(2_000L, noodle.deltaCents)
        val breakfast = food.merchantDiffs[2]
        assertEquals("merchant:早餐铺", breakfast.merchantKey)
        assertEquals("早餐铺", breakfast.displayName)
        assertEquals(5, breakfast.currentExpenseCount)
        assertEquals(3, breakfast.previousExpenseCount)
        assertEquals(4_000L, breakfast.currentNetExpenseCents)
        assertEquals(3_000L, breakfast.previousNetExpenseCents)
        assertEquals(1_000L, breakfast.deltaCents)
        assertEquals(9_000L, food.merchantDiffs.sumOf { it.deltaCents })

        // 步骤 10：按二食堂本期流水 ID 下钻：返回 6 笔明细，净额合计恰为 15000。
        assertEquals(6, canteen.currentTransactionIds.size)
        val details = queries.queryExpenseDetailsByIds(canteen.currentTransactionIds).data
        assertEquals(6, details.size)
        assertEquals(15_000L, details.sumOf { it.netAmountCents })
        assertEquals(canteen.currentTransactionIds.toSet(), details.map { it.transaction.id }.toSet())
        details.forEach { assertEquals(2_500L, it.netAmountCents) }
    }

    /**
     * 验收 5（T14）：分类消费占比与分类预算使用率独立口径。
     * 5 月净消费 100000（餐饮 9000 + 其他 91000），餐饮预算 10000、月总预算 120000：
     * 占比分母是总净消费，预算使用率分母是该分类预算，两者不得混用。
     */
    @Test
    fun t14CategoryShareAndBudgetUsageUseIndependentDenominators() {
        // 步骤 1：5 月餐饮 9000、其他 91000，总净消费 100000。
        writer.recordExpense(
            ctx("t14-food"),
            RecordExpenseCommand(9_000L, ACC_BANK, CAT_EXP_FOOD, shanghaiMs(2026, 5, 10), payee = "食堂", txId = "t14-food"),
        )
        writer.recordExpense(
            ctx("t14-other"),
            RecordExpenseCommand(91_000L, ACC_BANK, CAT_EXP_OTHER, shanghaiMs(2026, 5, 12), payee = "百货店", txId = "t14-other"),
        )

        // 步骤 2：设置 5 月餐饮分类预算 10000 与月总预算 120000。
        writer.upsertBudget(ctx("t14-food-budget"), UpsertBudgetCommand("2026-05", CAT_EXP_FOOD, 10_000L))
        writer.upsertBudget(ctx("t14-total-budget"), UpsertBudgetCommand("2026-05", TOTAL_BUDGET_CATEGORY_ID, 120_000L))

        // 步骤 3：餐饮占比 = 9000/100000 = 0.09；预算使用率 = 9000/10000 = 0.90。
        val may = queries.queryMonthlySummary("2026-05").data
        assertEquals(100_000L, may.netExpenseCents)
        val food = may.categories.single { it.categoryId == CAT_EXP_FOOD }
        assertEquals(9_000L, food.netExpenseCents)
        assertNotNull(food.expenseShareRatio)
        assertEquals(0.09, food.expenseShareRatio!!, 1e-9)
        assertEquals(10_000L, food.budgetCents)
        assertNotNull(food.budgetUsageRatio)
        assertEquals(0.90, food.budgetUsageRatio!!, 1e-9)

        // 步骤 4：总预算使用率 = 100000/120000；「其他」未设预算，预算与使用率必须为 null。
        assertEquals(120_000L, may.totalBudgetCents)
        assertNotNull(may.totalBudgetUsageRatio)
        assertEquals(100_000.0 / 120_000.0, may.totalBudgetUsageRatio!!, 1e-9)
        val other = may.categories.single { it.categoryId == CAT_EXP_OTHER }
        assertEquals(91_000L, other.netExpenseCents)
        assertNull(other.budgetCents)
        assertNull(other.budgetUsageRatio)
    }
}
