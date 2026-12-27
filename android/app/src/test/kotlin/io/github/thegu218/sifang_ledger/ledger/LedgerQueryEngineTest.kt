package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_ALIPAY
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_BANK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_CAMPUS
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_OTHER
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** 在独立临时账本中验证历史时点、统计归属及下钻边界。金额均为分。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerQueryEngineTest {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    private lateinit var database: LedgerV2Database
    private lateinit var writer: LedgerWriteEngine
    private lateinit var queries: LedgerQueryEngine
    private var operation = 0

    @Before
    fun openLedger() {
        database = LedgerV2Database(File(tempFolder.root, "queries.db"))
        database.initializeActiveLedger("a")
        writer = LedgerWriteEngine(database)
        queries = LedgerQueryEngine(database)
    }

    @After
    fun closeLedger() = database.close()

    private fun ctx(): OperationContext {
        val state = checkNotNull(database.getActiveLedgerState())
        operation++
        return OperationContext(state.activeLedgerId, state.switchGeneration, "op-$operation", "hash-$operation")
    }

    /** 显式传入业务日期，时间戳只用于区分同日的先后顺序。 */
    private fun expense(
        id: String, date: String, cents: Long, payee: String = "", category: String? = null,
        platform: String = "", account: String? = ACC_BANK, at: Long = 1L,
    ) = writer.recordExpense(
        ctx(),
        RecordExpenseCommand(
            cents, account, category, at, bizDate = date, payee = payee, platform = platform, txId = id,
        ),
    ).data.transaction

    private fun refund(id: String, original: String, date: String, cents: Long, at: Long = 2L) {
        writer.recordRefund(
            ctx(),
            RecordRefundCommand(
                original, cents, ACC_BANK, at, refundEntryDate = date, payee = "退款方", txId = id,
            ),
        )
    }

    @Test
    fun comparisonClampsOnlyMissingDaysAndHandlesYearRollover() {
        fun checkPeriod(today: String, previousMonth: String, endDay: String, shorter: Boolean) {
            with(queries.queryMonthToDateComparison(today).data) {
                assertEquals(today.take(7) + "-01", currentStartDate)
                assertEquals(today, currentEndDate)
                assertEquals("$previousMonth-01", previousStartDate)
                assertEquals("$previousMonth-$endDay", previousEndDate)
                assertEquals(shorter, daysDiffer)
            }
        }
        checkPeriod("2026-03-31", "2026-02", "28", true)
        checkPeriod("2024-03-31", "2024-02", "29", true)
        checkPeriod("2024-03-29", "2024-02", "29", false)
        checkPeriod("2024-02-29", "2024-01", "29", false)
        checkPeriod("2026-01-15", "2025-12", "15", false)
        checkPeriod("0002-01-01", "0001-12", "01", false)
        assertEquals("2000-02-29", queries.queryMonthlySummary("2000-02").data.endDate)
        assertEquals("1900-02-28", queries.queryMonthlySummary("1900-02").data.endDate)
    }

    @Test
    fun comparisonDistinguishesMissingHistoryFromFullyRefundedAndCutsOffFutureRefunds() {
        val today = "2026-04-12"
        expense("current", today, 5_000L)
        with(queries.queryMonthToDateComparison(today).data) {
            assertFalse(hasComparisonData)
            assertEquals(0L, previousNetExpenseCents)
        }
        expense("previous", "2026-03-12", 10_000L)
        refund("full", "previous", today, 10_000L)
        refund("future", "current", "2026-04-15", 2_000L)
        with(queries.queryMonthToDateComparison(today).data) {
            assertTrue(hasComparisonData)
            assertEquals(0L, previousNetExpenseCents)
            assertEquals(1, categoryDiffs.single().previousExpenseCount)
            assertEquals(5_000L, currentNetExpenseCents)
            assertEquals(5_000L, deltaCents)
        }
        assertEquals(-5_000L, queries.queryMonthToDateComparison(today, "2026-04-11").data.deltaCents)
        assertEquals(3_000L, queries.queryMonthToDateComparison(today, null).data.deltaCents)
        assertEquals(10_000L, queries.queryMonthlySummary("2026-04", today).data.refundInflowTotalCents)
        assertNull(queries.queryMonthlySummary("2026-03").data.categories.single().expenseShareRatio)
    }

    @Test
    fun movingOriginalChangesNetExpenseMonthButKeepsRefundArrival() {
        expense("order", "2026-03-28", 10_000L, "商店")
        refund("refund", "order", "2026-04-02", 3_000L)
        assertEquals(7_000L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)
        writer.editTransaction(
            ctx(), EditTransactionCommand("order", 1L, bizDate = FieldPatch.Set("2026-02-28")),
        )
        with(queries.queryMonthlySummary("2026-02").data) {
            assertEquals(10_000L, grossExpenseCents)
            assertEquals(3_000L, refundedExpenseCents)
            assertEquals(7_000L, netExpenseCents)
        }
        assertEquals(0L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)
        with(queries.queryMonthlySummary("2026-04").data) {
            assertEquals(3_000L, refundInflowTotalCents)
            val inflow = refundInflows.single()
            assertEquals("2026-02-28", inflow.originalBizDate)
            assertEquals("2026-04-02", inflow.arrivalDate)
            assertEquals("商店", inflow.payee)
        }
    }

    @Test
    fun refundDeductionUsesBusinessDateAndInflowUsesActiveEntryDateWithFallback() {
        expense("order", "2026-03-28", 1_000L)
        refund("delayed", "order", "2026-04-30", 300L)
        refund("missing", "order", "2026-04-30", 100L)
        // 写入口通常使两种日期一致。在临时库中分别模拟延迟到账和缺少有效主分录。
        val db = database.writableDatabase()
        db.execSQL(
            "UPDATE account_entries SET entry_date = '2026-05-01' WHERE ledger_id = 'a' AND transaction_id = 'delayed'",
        )
        db.execSQL("UPDATE account_entries SET active = 0 WHERE ledger_id = 'a' AND transaction_id = 'missing'")
        val march = queries.queryMonthlySummary("2026-03", "2026-04-30").data
        assertEquals(600L, march.netExpenseCents)
        val linked = march.expenseDetails.single().linkedRefunds
        assertEquals(listOf("missing", "delayed"), linked.map { it.refundTxId })
        assertEquals(listOf("2026-04-30", "2026-05-01"), linked.map { it.arrivalDate })
        assertEquals(100L, queries.queryMonthlySummary("2026-04").data.refundInflowTotalCents)
        assertEquals(0L, queries.queryMonthlySummary("2026-05", "2026-04-30").data.refundInflowTotalCents)
        val may = queries.queryMonthlySummary("2026-05", "2026-05-01").data.refundInflows.single()
        assertEquals("delayed", may.refundTxId)
        assertEquals(ACC_BANK, may.accountId)
        assertEquals(300L, may.amountCents)
    }

    @Test
    fun merchantsStayDistinctAndRefundsDoNotAddExpenseCounts() {
        expense("named", "2026-04-01", 1_000L, " 二食堂 ", CAT_EXP_FOOD, "淘宝闪购")
        expense("platform", "2026-04-02", 500L, platform = "淘宝闪购", account = null)
        expense("unknown", "2026-04-03", 400L)
        refund("r2", "named", "2026-04-05", 200L)
        refund("r1", "named", "2026-04-04", 100L)
        with(queries.queryMonthlySummary("2026-04").data) {
            assertEquals(3, expenseCount)
            assertEquals(1_600L, netExpenseCents)
            assertEquals(listOf("二食堂", "平台：淘宝闪购", "未知商家"), merchants.map { it.displayName })
            assertEquals(
                listOf(MerchantKind.NAMED_MERCHANT, MerchantKind.PLATFORM_ONLY, MerchantKind.UNKNOWN),
                merchants.map { it.kind },
            )
            val named = merchants.first()
            assertEquals(1, named.expenseCount)
            assertEquals(700L, named.netExpenseCents)
            assertEquals(listOf("named"), named.transactionIds)
            assertEquals(listOf("r1", "r2"), expenseDetails.last().linkedRefunds.map { it.refundTxId })
            val unclassified = categories.single { it.categoryId == null }
            assertEquals("待分类", unclassified.categoryName)
            assertEquals(900L, unclassified.netExpenseCents)
        }
        with(queries.queryMonthToDateComparison("2026-04-05").data) {
            assertEquals(1_600L, deltaCents)
            assertEquals(deltaCents, categoryDiffs.sumOf { it.deltaCents })
            assertEquals("待分类", categoryDiffs.single { it.categoryId == null }.categoryName)
        }
    }

    @Test
    fun merchantRankingUsesCurrentNetBeforeAbsoluteChangeAndRespectsCategoryScope() {
        // 甲店的餐饮只增加 10 分，仍应排在新增 800 分的乙店前。丙店只在上期出现。
        expense("old", "2026-03-01", 990L, "甲店", CAT_EXP_FOOD)
        expense("gone", "2026-03-02", 2_000L, "丙店", CAT_EXP_FOOD)
        expense("food", "2026-04-01", 1_000L, "甲店", CAT_EXP_FOOD)
        expense("other", "2026-04-02", 200L, "甲店", CAT_EXP_OTHER)
        expense("new", "2026-04-03", 800L, "乙店", CAT_EXP_FOOD)
        with(queries.queryMonthToDateComparison("2026-04-12").data) {
            val names = listOf("甲店", "乙店", "丙店")
            val food = categoryDiffs.single { it.categoryId == CAT_EXP_FOOD }
            assertEquals(names, food.merchantDiffs.map { it.displayName })
            assertEquals(listOf("food"), food.merchantDiffs.first().currentTransactionIds)
            assertEquals(names, allMerchantDiffs.map { it.displayName })
            assertEquals(listOf("other", "food"), allMerchantDiffs.first().currentTransactionIds)
            assertEquals(listOf("old"), allMerchantDiffs.first().previousTransactionIds)
            assertEquals(listOf(-1_190L, 200L), categoryDiffs.map { it.deltaCents })
            assertEquals(-990L, deltaCents)
            assertEquals(deltaCents, categoryDiffs.sumOf { it.deltaCents })
            assertEquals(deltaCents, allMerchantDiffs.sumOf { it.deltaCents })
            categoryDiffs.forEach { assertEquals(it.deltaCents, it.merchantDiffs.sumOf { m -> m.deltaCents }) }
        }
    }

    @Test
    fun historicalTransitEndsOnArrivalOrReturnAndRestoresBalancesWithoutIncome() {
        writer.setAccountInitialBalance(ctx(), SetAccountInitialBalanceCommand(ACC_WECHAT, 20_000L))
        writer.initiateTransfer(
            ctx(), InitiateTransferCommand(ACC_WECHAT, 10_000L, 1L, bizDate = "2026-03-05", txId = "ok"),
        )
        writer.completeTransfer(ctx(), CompleteTransferCommand("ok", 1L, ACC_BANK, 2L, "2026-03-07"))
        writer.initiateTransfer(
            ctx(), InitiateTransferCommand(ACC_WECHAT, 8_000L, 3L, bizDate = "2026-03-10", txId = "fail"),
        )
        writer.returnTransfer(ctx(), ReturnTransferCommand("fail", 1L, 4L, "2026-03-15"))

        // 全部结算后再回查，避免只按当前交易状态计算历史在途。
        fun checkDay(day: String, transit: Long, wechat: Long, bank: Long) {
            with(queries.queryAccountOverview("2026-03-$day").data) {
                assertEquals(transit, inTransitTotalCents)
                assertEquals(if (transit == 0L) 0 else 1, inTransitCount)
                assertEquals(wechat, accounts.single { it.account.id == ACC_WECHAT }.balanceCents)
                assertEquals(bank, accounts.single { it.account.id == ACC_BANK }.balanceCents)
                assertEquals(wechat + bank, verifiedTotalBalanceCents)
            }
        }
        checkDay("04", 0L, 20_000L, 0L)
        checkDay("06", 10_000L, 10_000L, 0L)
        checkDay("07", 0L, 10_000L, 10_000L)
        checkDay("12", 8_000L, 2_000L, 10_000L)
        checkDay("15", 0L, 10_000L, 10_000L)
        assertEquals(0L, queries.queryMonthlySummary("2026-03").data.ordinaryIncomeCents)
    }

    @Test
    fun archivedAccountsStayVisibleWithBalanceOrEffectiveHistory() {
        writer.setAccountInitialBalance(ctx(), SetAccountInitialBalanceCommand(ACC_WECHAT, 500L))
        expense("paid", "2026-04-01", 300L)
        refund("returned", "paid", "2026-04-02", 300L)
        expense("later", "2026-04-03", 100L, account = ACC_CAMPUS)
        // 写入口尚未提供归档命令，仅为临时库设置归档标记。
        database.writableDatabase().execSQL(
            "UPDATE accounts SET archived = 1 WHERE ledger_id = 'a' AND id != ?", arrayOf(ACC_ALIPAY),
        )
        with(queries.queryAccountOverview("2026-04-02").data) {
            assertEquals(listOf(ACC_WECHAT, ACC_ALIPAY, ACC_BANK), accounts.map { it.account.id })
            assertEquals(listOf(0, 0, 2), accounts.map { it.activeEntryCount })
            assertEquals(500L, verifiedTotalBalanceCents)
        }
    }

    @Test
    fun balancesRejectOverflowWithinOneAccountAndAcrossAccounts() {
        writer.setAccountInitialBalance(ctx(), SetAccountInitialBalanceCommand(ACC_BANK, Long.MAX_VALUE))
        writer.recordIncome(ctx(), RecordIncomeCommand(1L, ACC_BANK, occurredAt = 1L, bizDate = "2026-04-02"))
        assertEquals(Long.MAX_VALUE, queries.queryAccountOverview("2026-04-01").data.verifiedTotalBalanceCents)
        assertThrows(LedgerValidationException::class.java) { queries.queryAccountOverview("2026-04-02") }
        writer.setAccountInitialBalance(ctx(), SetAccountInitialBalanceCommand(ACC_WECHAT, 1L))
        assertThrows(LedgerValidationException::class.java) { queries.queryAccountOverview("2026-04-01") }
    }

    @Test
    fun voidedTransactionsDisappearFromAllQueries() {
        expense("paid", "2026-03-01", 500L)
        refund("credit", "paid", "2026-03-03", 200L)
        expense("pending", "2026-03-01", 800L, account = null)
        writer.recordIncome(
            ctx(), RecordIncomeCommand(100L, ACC_BANK, occurredAt = 1L, bizDate = "2026-03-01", txId = "income"),
        )
        writer.initiateTransfer(
            ctx(), InitiateTransferCommand(ACC_BANK, 500L, 2L, bizDate = "2026-03-01", txId = "out"),
        )
        writer.voidTransaction(ctx(), VoidTransactionCommand("credit", 1L))
        val original = queries.queryExpenseDetailsByIds(listOf("paid")).data.single()
        assertTrue(original.linkedRefunds.isEmpty())
        assertEquals(500L, original.netAmountCents)
        val ids = listOf("paid", "pending", "income", "out")
        ids.forEach { writer.voidTransaction(ctx(), VoidTransactionCommand(it, 1L)) }
        with(queries.queryAccountOverview("2026-03-31").data) {
            assertEquals(0L, verifiedTotalBalanceCents)
            assertTrue(accounts.all { it.activeEntryCount == 0 })
            assertEquals(0, pendingExpenseCount)
            assertEquals(0, inTransitCount)
        }
        with(queries.queryMonthlySummary("2026-03").data) {
            assertTrue(expenseDetails.isEmpty())
            assertTrue(refundInflows.isEmpty())
            assertEquals(0, incomeCount)
        }
        assertFalse(queries.queryMonthToDateComparison("2026-04-10").data.hasComparisonData)
        assertTrue(queries.queryExpenseDetailsByIds(ids).data.isEmpty())
    }

    @Test
    fun stagingAndArchivedSnapshotsIsolateIdenticalTransactionIdsAndUseCurrentGeneration() {
        expense("order", "2026-03-10", 500L, "旧店")
        refund("credit", "order", "2026-03-11", 100L)
        database.createStagingLedger("b", timezoneId = "UTC", seedDefaults = true)
        val staged = queries.queryMonthlySummary("2026-03", ledgerId = "b")
        assertEquals("b", staged.ledgerId)
        assertEquals("UTC", staged.timezoneId)
        assertEquals(0L, staged.revision)
        assertEquals(1L, staged.switchGeneration)
        assertTrue(staged.data.expenseDetails.isEmpty())
        database.switchActiveLedger("b", 1L)
        expense("order", "2026-03-01", 800L, "新店")
        refund("credit", "order", "2026-03-02", 50L)
        expense("extra", "2026-03-03", 100L)

        val archived = queries.queryMonthlySummary("2026-03", ledgerId = "a")
        assertEquals("a", archived.ledgerId)
        assertEquals("Asia/Shanghai", archived.timezoneId)
        assertEquals(2L, archived.revision)
        assertEquals(2L, archived.switchGeneration)
        assertEquals(400L, archived.data.netExpenseCents)
        assertEquals("旧店", archived.data.refundInflows.single().payee)
        assertEquals(-400L, queries.queryAccountOverview("2026-03-31", "a").data.verifiedTotalBalanceCents)
        assertEquals(400L, queries.queryMonthToDateComparison("2026-03-31", ledgerId = "a").data.deltaCents)
        val details = queries.queryExpenseDetailsByIds(listOf("extra", "order"), ledgerId = "a")
        assertEquals(archived.data.expenseDetails, details.data)
        assertEquals(850L, queries.queryMonthlySummary("2026-03").data.netExpenseCents)
        val empty = queries.queryExpenseDetailsByIds(emptyList())
        assertEquals(LedgerSnapshot("b", 3L, 2L, "UTC", emptyList<ExpenseWithRefundsItem>()), empty)
    }

    @Test
    fun drillDownDeduplicatesAcrossBatchesAndKeepsInputOrderAndRefundCutoff() {
        val day = "2026-03-01"
        val first = expense("a", day, 800L, at = 3L)
        expense("b", day, 100L, at = 3L)
        writer.initiateTransfer(
            ctx(), InitiateTransferCommand(
                ACC_BANK, 1_000L, 1L, bizDate = day, txId = "transfer",
                feeSpec = TransferFeeSpec(50L, feeTxId = "fee"),
            ),
        )
        refund("z", "a", "2026-03-02", 200L, at = 5L)
        refund("y", "a", "2026-03-02", 100L, at = 5L)
        refund("x", "a", "2026-03-02", 100L, at = 4L)
        refund("later", "a", "2026-03-03", 100L)
        val summary = queries.queryMonthlySummary("2026-03").data
        assertEquals(listOf("a", "b", "fee"), summary.expenseDetails.map { it.transaction.id })
        assertEquals(listOf("x", "y", "z", "later"), summary.refundInflows.map { it.refundTxId })
        assertTrue(summary.refundInflows.all { it.payee == "退款方" })
        val ids = listOf("fee", "transfer", "y") + List(1_005) { "missing-$it" } + listOf("b", "fee", "a")
        val details = queries.queryExpenseDetailsByIds(ids, "2026-03-02").data
        assertEquals(listOf("fee", "b", "a"), details.map { it.transaction.id })
        assertEquals(first, details.last().transaction)
        assertEquals(listOf("x", "y", "z"), details.last().linkedRefunds.map { it.refundTxId })
        assertEquals(400L, details.last().netAmountCents)
    }

    @Test
    fun malformedDatesAndImpossibleCalendarValuesAreRejectedEvenForEmptyInput() {
        val invalidDays = listOf(
            "0000-01-01", "1900-02-29", "2026-02-29", "2024-04-31", "2026-00-01", "2026-03-00",
            "2026-1-01", "2026-01-1", "2026-01-01 ", "2026/01/01", "",
        )
        for (day in invalidDays) {
            assertThrows(LedgerValidationException::class.java) { queries.queryAccountOverview(day) }
            assertThrows(LedgerValidationException::class.java) { queries.queryMonthToDateComparison(day, null) }
            assertThrows(LedgerValidationException::class.java) {
                queries.queryMonthToDateComparison("2026-04-12", day)
            }
            assertThrows(LedgerValidationException::class.java) { queries.queryMonthlySummary("2026-04", day) }
            assertThrows(LedgerValidationException::class.java) { queries.queryExpenseDetailsByIds(emptyList(), day) }
        }
        for (month in listOf("0000-01", "2026-00", "2026-13", "2026-1", "2026-01-01", " 2026-01", "")) {
            assertThrows(LedgerValidationException::class.java) { queries.queryMonthlySummary(month) }
        }
        assertThrows(LedgerValidationException::class.java) { queries.queryMonthToDateComparison("0001-01-31") }
    }
}
