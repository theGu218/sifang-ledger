package io.github.thegu218.sifang_ledger.ledger

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.storage.CategoryType
import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.LedgerV2Account
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
import io.github.thegu218.sifang_ledger.storage.LedgerV2Budget
import io.github.thegu218.sifang_ledger.storage.LedgerV2Category
import io.github.thegu218.sifang_ledger.storage.LedgerV2PayeeRule
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import kotlin.math.abs

/** 统一查询入口。一次调用只读取一个账本快照，金额始终按整数分计算。 */
class LedgerQueryEngine(private val database: LedgerV2Database) {
    private fun <T> snapshot(ledgerId: String?, read: QuerySession.() -> T): LedgerSnapshot<T> =
        database.readSnapshot(ledgerId) { db, meta, state ->
            val data = try {
                QuerySession(db, meta.ledgerId).read()
            } catch (e: ArithmeticException) {
                throw LedgerValidationException("汇总金额或笔数超出范围", e)
            }
            LedgerSnapshot(meta.ledgerId, meta.revision, state.switchGeneration, meta.timezoneId, data)
        }

    /** 按方向和显示顺序列出分类。 */
    fun queryCategories(includeArchived: Boolean = false, ledgerId: String? = null) =
        snapshot(ledgerId) { categories(includeArchived) }

    /** 列出账户资料，历史选择器可以包含停用账户。 */
    fun queryAccounts(includeArchived: Boolean = false, ledgerId: String? = null) =
        snapshot(ledgerId) { accounts(includeArchived) }

    /** 读取指定月的总预算和分类预算。 */
    fun queryBudgets(yearMonth: String, ledgerId: String? = null): LedgerSnapshot<List<LedgerV2Budget>> {
        checkedMonth(yearMonth)
        return snapshot(ledgerId) { budgetRows(yearMonth) }
    }

    /** 按方向与归一化关键词列出私人规则。 */
    fun queryPayeeRules(ledgerId: String? = null) = snapshot(ledgerId) { rules() }

    /** 筛选、有效分录、关联退款及合计共用一次读快照。 */
    fun queryTransactions(
        filter: TransactionQueryFilter = TransactionQueryFilter(),
        refundAsOfDate: String? = null,
        ledgerId: String? = null,
    ): LedgerSnapshot<TransactionQueryPage> {
        filter.startDate?.let(::checkedDate)
        filter.endDate?.let(::checkedDate)
        refundAsOfDate?.let(::checkedDate)
        if (filter.startDate != null && filter.endDate != null && filter.startDate > filter.endDate) {
            throw LedgerValidationException("开始日期不能晚于结束日期")
        }
        return snapshot(ledgerId) { transactions(filter, refundAsOfDate) }
    }

    /** 按实际分录日期回查余额，在途本金和未分配账户的支出分别列示。 */
    fun queryAccountOverview(asOfDate: String, ledgerId: String? = null): LedgerSnapshot<AccountOverview> {
        checkedDate(asOfDate)
        return snapshot(ledgerId) {
            val accounts = accountBalances(asOfDate)
            val pending = pendingExpenses(asOfDate)
            val transit = transfersInTransit(asOfDate)
            AccountOverview(
                asOfDate = asOfDate,
                accounts = accounts,
                verifiedTotalBalanceCents = accounts.sumCents { it.balanceCents },
                pendingExpenseTotalCents = pending.cents,
                pendingExpenseCount = pending.count,
                inTransitTotalCents = transit.cents,
                inTransitCount = transit.count,
            )
        }
    }

    /** 退款冲减原单所在月的消费，另按实际到账月列出流入，不计普通收入。 */
    fun queryMonthlySummary(
        yearMonth: String,
        refundAsOfDate: String? = null,
        ledgerId: String? = null,
    ): LedgerSnapshot<MonthlySummary> {
        val month = checkedMonth(yearMonth)
        refundAsOfDate?.let(::checkedDate)
        val start = "$yearMonth-01"
        val end = "$yearMonth-${month.lastDay}"
        return snapshot(ledgerId) {
            val expenses = expensesBetween(start, end, refundAsOfDate)
            val totals = expenses.totals()
            val income = ordinaryIncome(start, end)
            val inflows = refundInflows(start, end, refundAsOfDate)
            val budgets = budgets(yearMonth)
            val totalBudget = budgets[TOTAL_BUDGET_CATEGORY_ID]
            MonthlySummary(
                yearMonth = yearMonth,
                startDate = start,
                endDate = end,
                grossExpenseCents = totals.gross,
                refundedExpenseCents = totals.refunded,
                netExpenseCents = totals.net,
                expenseCount = expenses.size,
                ordinaryIncomeCents = income.cents,
                incomeCount = income.count,
                refundInflowTotalCents = inflows.sumCents { it.amountCents },
                refundInflows = inflows,
                totalBudgetCents = totalBudget,
                totalBudgetUsageRatio = ratio(totals.net, totalBudget),
                categories = expenses.byCategory(categoryNames(), budgets, totals.net),
                merchants = expenses.byMerchant(),
                expenseDetails = expenses,
            )
        }
    }

    /** 两期使用同一个退款截止日。上月不足同一天时截到月末，全退的原单仍算有同期数据。 */
    fun queryMonthToDateComparison(
        asOfDate: String,
        refundAsOfDate: String? = asOfDate,
        ledgerId: String? = null,
    ): LedgerSnapshot<MonthToDateComparison> {
        val month = checkedDate(asOfDate)
        refundAsOfDate?.let(::checkedDate)
        val day = asOfDate.takeLast(2).toInt()
        val previous = month.previous()
        val currentStart = month.date(1)
        val previousStart = previous.date(1)
        val previousEnd = previous.date(minOf(day, previous.lastDay))
        return snapshot(ledgerId) {
            val comparison = ExpenseComparison(
                expensesBetween(currentStart, asOfDate, refundAsOfDate),
                expensesBetween(previousStart, previousEnd, refundAsOfDate),
            )
            MonthToDateComparison(
                asOfDate = asOfDate,
                currentStartDate = currentStart,
                currentEndDate = asOfDate,
                previousStartDate = previousStart,
                previousEndDate = previousEnd,
                daysDiffer = day > previous.lastDay,
                hasComparisonData = comparison.previous.isNotEmpty(),
                currentNetExpenseCents = comparison.currentNet,
                previousNetExpenseCents = comparison.previousNet,
                deltaCents = comparison.delta,
                categoryDiffs = comparison.categoryDiffs(categoryNames()),
                allMerchantDiffs = comparison.merchantDiffs(),
            )
        }
    }

    /** 按编号首次出现的顺序返回原单和退款。空列表也读取真实快照版本。 */
    fun queryExpenseDetailsByIds(
        txIds: List<String>,
        refundAsOfDate: String? = null,
        ledgerId: String? = null,
    ): LedgerSnapshot<List<ExpenseWithRefundsItem>> {
        refundAsOfDate?.let(::checkedDate)
        return snapshot(ledgerId) { expensesByIds(txIds, refundAsOfDate) }
    }
}

/** 只使用整数公历算法。补零后可直接按字符串比较账本日期，不受系统时区和语言影响。 */
private data class QueryMonth(val year: Int, val month: Int) {
    val lastDay = when (month) {
        2 -> if (year % 400 == 0 || (year % 4 == 0 && year % 100 != 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    fun date(day: Int): String =
        "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"

    fun previous(): QueryMonth = when {
        month > 1 -> QueryMonth(year, month - 1)
        year > 1 -> QueryMonth(year - 1, 12)
        else -> throw LedgerValidationException("0001-01 没有可查询的上月")
    }
}

private val queryMonthPattern = Regex("[0-9]{4}-(0[1-9]|1[0-2])")
private val queryDatePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

private fun checkedMonth(value: String): QueryMonth {
    if (!queryMonthPattern.matches(value) || value.startsWith("0000")) {
        throw LedgerValidationException("查询年月无效：$value")
    }
    return QueryMonth(value.take(4).toInt(), value.takeLast(2).toInt())
}

private fun checkedDate(value: String): QueryMonth {
    if (!queryDatePattern.matches(value)) throw LedgerValidationException("查询日期格式无效：$value")
    val month = checkedMonth(value.take(7))
    if (value.takeLast(2).toInt() !in 1..month.lastDay) throw LedgerValidationException("日期不存在：$value")
    return month
}

private data class AmountAndCount(val cents: Long, val count: Int)

/** 为账本编号和退款截止日期留出绑定参数，兼容最多 999 个参数的 SQLite。 */
private const val ID_BATCH_SIZE = 900

/** 仅在 readSnapshot 回调内使用，所有关联都同时匹配账本编号和业务编号。 */
private class QuerySession(private val db: SQLiteDatabase, private val ledgerId: String) {
    private fun <T> rows(sql: String, args: List<String>, read: (Cursor) -> T): List<T> =
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(read(cursor)) }
        }

    fun categories(all: Boolean) = rows(
        "SELECT * FROM categories WHERE ledger_id = ?" + (if (all) "" else " AND archived = 0") +
            " ORDER BY type, sort_order, id", listOf(ledgerId),
    ) { it.ledgerCategory() }

    fun accounts(all: Boolean) = rows(
        "SELECT id, name, icon_name, color_value, initial_balance_cents, sort_order, is_default, archived, " +
            "created_at, updated_at FROM accounts WHERE ledger_id = ?" + (if (all) "" else " AND archived = 0") +
            " ORDER BY sort_order, id", listOf(ledgerId),
    ) { it.account() }

    private fun Cursor.account() = LedgerV2Account(
        ledgerId, getString(0), getString(1), getString(2), getInt(3), getLong(4),
        getInt(5), getInt(6) != 0, getInt(7) != 0, getLong(8), getLong(9),
    )

    fun budgetRows(month: String) = rows(
        "SELECT id, category_id, amount_cents, updated_at FROM budgets " +
            "WHERE ledger_id = ? AND year_month = ? ORDER BY category_id", listOf(ledgerId, month),
    ) { LedgerV2Budget(ledgerId, it.getString(0), month, it.getString(1), it.getLong(2), it.getLong(3)) }

    fun rules() = rows(
        "SELECT * FROM payee_rules WHERE ledger_id = ? ORDER BY direction, normalized_keyword", listOf(ledgerId),
    ) { c ->
        LedgerV2PayeeRule(
            ledgerId, c.text("id"),
            RuleDirection.fromCode(c.text("direction")) ?: throw LedgerValidationException("规则方向无效"),
            c.text("payee_keyword"), c.text("normalized_keyword"), c.text("category_id"), c.text("default_note"),
            c.number("created_at"), c.number("updated_at"),
        )
    }

    fun transactions(filter: TransactionQueryFilter, cutoff: String?): TransactionQueryPage {
        val where = mutableListOf("t.ledger_id = ?")
        val args = mutableListOf(ledgerId)
        fun match(condition: String, value: String?) {
            if (value != null) {
                where += condition
                args += value
            }
        }
        fun oneOf(column: String, values: List<String>?) {
            if (values == null) return
            where += if (values.isEmpty()) "0" else "$column IN (${values.joinToString { "?" }})"
            args += values
        }
        match("t.biz_date >= ?", filter.startDate)
        match("t.biz_date <= ?", filter.endDate)
        oneOf("t.kind", filter.kinds?.map { it.code })
        oneOf("t.status", filter.statuses?.map { it.code })
        if (!filter.includeVoided && filter.statuses == null) where += "t.status <> 'voided'"
        match("t.source = ?", filter.source)
        match("t.category_id = ?", filter.categoryId)
        if (filter.uncategorizedOnly) where += "t.category_id IS NULL"
        match(
            "EXISTS (SELECT 1 FROM account_entries e WHERE e.ledger_id = t.ledger_id " +
                "AND e.transaction_id = t.id AND e.active = 1 AND e.account_id = ?)", filter.accountId,
        )
        // 小集合直接绑定；大集合在游标结果上求交集，避免超出旧 SQLite 参数上限或破坏全局顺序。
        val ids = filter.txIds?.toSet()
        val largeIds = ids?.takeIf { it.size > ID_BATCH_SIZE }
        if (largeIds == null) oneOf("t.id", ids?.toList())
        val keyword = filter.keyword?.trim().orEmpty()
        val matches = rows(
            """
            SELECT t.*, c.name AS category_name,
                (SELECT COUNT(*) FROM source_links s WHERE s.ledger_id = t.ledger_id AND s.transaction_id = t.id) AS links
            FROM transactions t LEFT JOIN categories c ON c.ledger_id = t.ledger_id AND c.id = t.category_id
            WHERE ${where.joinToString(" AND ")}
            ORDER BY t.biz_date DESC, t.occurred_at DESC, t.id DESC
            """, args,
        ) { c ->
            val tx = c.transaction()
            // Kotlin 忽略大小写匹配，避免 LIKE 通配符和 SQLite 仅折叠 ASCII 的差异。
            if (largeIds != null && tx.id !in largeIds ||
                filter.merchantKey != null && MerchantIdentity.from(tx.payee, tx.platform).merchantKey != filter.merchantKey ||
                !tx.payee.contains(keyword, true) && !tx.note.contains(keyword, true)
            ) null else Triple(tx, c.getString(c.getColumnIndexOrThrow("category_name")), Math.toIntExact(c.number("links")))
        }.filterNotNull()
        val items = matches.chunked(ID_BATCH_SIZE).flatMap { batch ->
            val keys = batch.map { it.first.id }
            val entries = rows(
                """
                SELECT e.*, a.name AS account_name FROM account_entries e
                JOIN accounts a ON a.ledger_id = e.ledger_id AND a.id = e.account_id
                WHERE e.ledger_id = ? AND e.active = 1 AND e.transaction_id IN (${keys.joinToString { "?" }})
                ORDER BY e.rowid
                """, listOf(ledgerId) + keys,
            ) { c ->
                LedgerV2AccountEntry(
                    ledgerId, c.text("id"), c.text("transaction_id"), c.text("account_id"),
                    EntryRole.fromCode(c.text("role")) ?: throw LedgerValidationException("分录角色无效"),
                    c.number("delta_cents"), c.number("entry_at"), c.text("entry_date"), true, c.number("created_at"),
                ) to c.text("account_name")
            }.groupBy { it.first.transactionId }
            val linked = linkedRefunds(keys, cutoff)
            batch.map { (tx, category, count) ->
                val active = entries[tx.id].orEmpty()
                val refunded = if (tx.isExpense()) linked[tx.id].orEmpty().sumCents { it.amountCents } else 0L
                TransactionListItem(
                    tx, active.map { it.first }, category, active.associate { it.first.accountId to it.second },
                    refunded, Math.subtractExact(tx.amountCents, refunded), count,
                )
            }
        }
        return TransactionQueryPage(
            items, items.size,
            items.sumCents { if (it.transaction.isExpense()) it.netAmountCents else 0L },
            items.sumCents {
                if (it.transaction.kind == TxKind.INCOME && it.transaction.status == TxStatus.POSTED)
                    it.transaction.amountCents else 0L
            },
        )
    }

    private fun LedgerV2Transaction.isExpense() =
        (kind == TxKind.EXPENSE || kind == TxKind.FEE) && (status == TxStatus.POSTED || status == TxStatus.PENDING_ACCOUNT)

    fun accountBalances(asOf: String): List<AccountBalanceItem> = rows(
        """
        SELECT a.id, a.name, a.icon_name, a.color_value, a.initial_balance_cents, a.sort_order,
               a.is_default, a.archived, a.created_at, a.updated_at,
               COALESCE(SUM(e.delta_cents), 0), COUNT(e.id)
        FROM accounts a
        LEFT JOIN account_entries e ON e.ledger_id = a.ledger_id AND e.account_id = a.id
             AND e.active = 1 AND e.entry_date <= ?
        WHERE a.ledger_id = ?
        GROUP BY a.ledger_id, a.id
        ORDER BY a.sort_order ASC, a.id ASC
        """,
        listOf(asOf, ledgerId),
    ) { c ->
        val account = c.account()
        AccountBalanceItem(
            account,
            Math.addExact(account.initialBalanceCents, c.getLong(10)),
            Math.toIntExact(c.getLong(11)),
        )
    }.filter { !it.account.archived || it.balanceCents != 0L || it.activeEntryCount > 0 }

    private fun amountAndCount(condition: String, vararg args: String): AmountAndCount = rows(
        """
        SELECT COALESCE(SUM(t.amount_cents), 0), COUNT(*) FROM transactions t
        WHERE t.ledger_id = ? AND $condition
        """,
        listOf(ledgerId, *args),
    ) { AmountAndCount(it.getLong(0), Math.toIntExact(it.getLong(1))) }.single()

    fun pendingExpenses(asOf: String) = amountAndCount(
        "t.kind = 'expense' AND t.status = 'pending_account' AND t.biz_date <= ?", asOf,
    )

    /** 当前已到账或已退回的转账，在转出日至结算日前仍属于在途。 */
    fun transfersInTransit(asOf: String) = amountAndCount(
        """
        t.kind = 'transfer' AND t.status != 'voided'
        AND EXISTS (
            SELECT 1 FROM account_entries e
            WHERE e.ledger_id = t.ledger_id AND e.transaction_id = t.id AND e.active = 1
              AND e.role = 'transfer_out' AND e.entry_date <= ?
        )
        AND NOT EXISTS (
            SELECT 1 FROM account_entries e
            WHERE e.ledger_id = t.ledger_id AND e.transaction_id = t.id AND e.active = 1
              AND e.role IN ('transfer_in', 'transfer_return') AND e.entry_date <= ?
        )
        """,
        asOf, asOf,
    )

    fun ordinaryIncome(start: String, end: String) = amountAndCount(
        "t.kind = 'income' AND t.status = 'posted' AND t.biz_date BETWEEN ? AND ?", start, end,
    )

    fun categoryNames(): Map<String, String> = rows(
        "SELECT id, name FROM categories WHERE ledger_id = ?", listOf(ledgerId),
    ) { it.getString(0) to it.getString(1) }.toMap()

    fun budgets(yearMonth: String): Map<String, Long> = rows(
        "SELECT category_id, amount_cents FROM budgets WHERE ledger_id = ? AND year_month = ?",
        listOf(ledgerId, yearMonth),
    ) { it.getString(0) to it.getLong(1) }.toMap()

    fun expensesBetween(start: String, end: String, cutoff: String?): List<ExpenseWithRefundsItem> =
        expenses(
            """
            status IN ('posted', 'pending_account') AND biz_date BETWEEN ? AND ?
            ORDER BY biz_date DESC, occurred_at DESC, id ASC
            """,
            listOf(start, end), cutoff,
        )

    fun expensesByIds(ids: List<String>, cutoff: String?): List<ExpenseWithRefundsItem> =
        ids.distinct().chunked(ID_BATCH_SIZE).flatMap { batch ->
            val items = expenses(
                "status != 'voided' AND id IN (${batch.joinToString { "?" }})", batch, cutoff,
            ).associateBy { it.transaction.id }
            batch.mapNotNull { items[it] }
        }

    /** 先选原单，再按原单编号分批取退款。即使原单被改期，抵扣也会自动归入新日期。 */
    private fun expenses(condition: String, args: List<String>, cutoff: String?): List<ExpenseWithRefundsItem> {
        val originals = rows(
            """
            SELECT * FROM transactions
            WHERE ledger_id = ? AND kind IN ('expense', 'fee') AND $condition
            """,
            listOf(ledgerId) + args,
        ) { it.transaction() }
        return originals.chunked(ID_BATCH_SIZE).flatMap { batch ->
            val ids = batch.map { it.id }
            val linked = linkedRefunds(ids, cutoff)
            batch.map { tx ->
                val refunds = linked[tx.id].orEmpty()
                val refunded = refunds.sumCents { it.amountCents }
                ExpenseWithRefundsItem(
                    tx, tx.amountCents, refunded, Math.subtractExact(tx.amountCents, refunded), refunds,
                )
            }
        }
    }

    private fun linkedRefunds(ids: List<String>, cutoff: String?): Map<String, List<LinkedRefundInfo>> {
        val limit = if (cutoff == null) "" else " AND r.biz_date <= ?"
        return refunds(
            "r.related_tx_id IN (${ids.joinToString { "?" }})$limit", ids + listOfNotNull(cutoff),
        ).groupBy({ it.originalTxId }) {
            LinkedRefundInfo(
                it.refundTxId, it.originalTxId, it.amountCents, it.arrivalDate,
                it.occurredAt, it.accountId, it.note,
            )
        }
    }

    private fun Cursor.transaction() = LedgerV2Transaction(
        ledgerId, text("id"),
        TxKind.fromCode(text("kind")) ?: throw LedgerValidationException("交易类型无效"),
        TxStatus.fromCode(text("status")) ?: throw LedgerValidationException("交易状态无效"),
        number("amount_cents"), number("occurred_at"), number("occurred_time_estimated") != 0L,
        text("biz_date"), number("recorded_at"), text("platform"), text("channel"), text("payee"),
        getString(getColumnIndexOrThrow("category_id")), text("note"), text("source"),
        getString(getColumnIndexOrThrow("related_tx_id")), number("record_version"),
        text("manual_overrides"), number("created_at"), number("updated_at"),
    )

    private fun Cursor.text(name: String): String = getString(getColumnIndexOrThrow(name))
    private fun Cursor.number(name: String): Long = getLong(getColumnIndexOrThrow(name))

    /** 流入窗口和截止日均看实际到账日，缺少有效主分录时才回落到退款归属日。 */
    fun refundInflows(start: String, end: String, cutoff: String?): List<RefundInflowItem> = refunds(
        "COALESCE(e.entry_date, r.biz_date) BETWEEN ? AND ?", listOf(start, minOf(end, cutoff ?: end)),
    )

    private fun refunds(condition: String, args: List<String>): List<RefundInflowItem> = rows(
        """
        SELECT r.id, o.id, o.biz_date, r.amount_cents, COALESCE(e.entry_date, r.biz_date) AS arrival_date,
               r.occurred_at, e.account_id, o.payee, r.payee, r.note
        FROM transactions r
        JOIN transactions o ON o.ledger_id = r.ledger_id AND o.id = r.related_tx_id
        LEFT JOIN account_entries e ON e.ledger_id = r.ledger_id AND e.transaction_id = r.id
             AND e.active = 1 AND e.role = 'primary'
        WHERE r.ledger_id = ? AND r.kind = 'refund' AND r.status != 'voided' AND $condition
        ORDER BY arrival_date ASC, r.occurred_at ASC, r.id ASC
        """,
        listOf(ledgerId) + args,
    ) { c ->
        RefundInflowItem(
            refundTxId = c.getString(0),
            originalTxId = c.getString(1),
            originalBizDate = c.getString(2),
            amountCents = c.getLong(3),
            arrivalDate = c.getString(4),
            occurredAt = c.getLong(5),
            // 模型的账户编号不可空。缺失主分录时保留退款，使用空串表示账户未知。
            accountId = c.getString(6).orEmpty(),
            payee = c.getString(7).ifBlank { c.getString(8) },
            note = c.getString(9),
        )
    }
}

private inline fun <T> Iterable<T>.sumCents(amount: (T) -> Long): Long =
    fold(0L) { sum, item -> Math.addExact(sum, amount(item)) }

private fun ratio(cents: Long, base: Long?): Double? =
    if (base != null && base > 0L) cents.toDouble() / base.toDouble() else null

private data class ExpenseTotals(val gross: Long, val refunded: Long) {
    val net = Math.subtractExact(gross, refunded)
}

private fun List<ExpenseWithRefundsItem>.totals() =
    ExpenseTotals(sumCents { it.grossAmountCents }, sumCents { it.refundedAmountCents })

private fun ExpenseWithRefundsItem.merchant() = MerchantIdentity.from(transaction.payee, transaction.platform)

private fun List<ExpenseWithRefundsItem>.byCategory(
    names: Map<String, String>,
    budgets: Map<String, Long>,
    totalNet: Long,
): List<CategoryExpenseSummary> = groupBy { it.transaction.categoryId }.map { (id, items) ->
    val totals = items.totals()
    val budget = id?.let { budgets[it] }
    CategoryExpenseSummary(
        categoryId = id,
        categoryName = id?.let(names::getValue) ?: "待分类",
        grossExpenseCents = totals.gross,
        refundedCents = totals.refunded,
        netExpenseCents = totals.net,
        expenseCount = items.size,
        expenseShareRatio = ratio(totals.net, totalNet),
        budgetCents = budget,
        budgetUsageRatio = ratio(totals.net, budget),
    )
}.sortedWith(
    compareByDescending<CategoryExpenseSummary> { it.netExpenseCents }
        .thenByDescending { it.expenseCount }.thenBy { it.categoryName }.thenBy { it.categoryId },
)

private fun List<ExpenseWithRefundsItem>.byMerchant(): List<MerchantExpenseSummary> =
    groupBy { it.merchant() }.map { (merchant, items) ->
        val totals = items.totals()
        MerchantExpenseSummary(
            merchantKey = merchant.merchantKey,
            displayName = merchant.displayName,
            kind = merchant.kind,
            grossExpenseCents = totals.gross,
            refundedCents = totals.refunded,
            netExpenseCents = totals.net,
            expenseCount = items.size,
            transactionIds = items.map { it.transaction.id },
        )
    }.sortedWith(
        compareByDescending<MerchantExpenseSummary> { it.netExpenseCents }
            .thenByDescending { it.expenseCount }.thenBy { it.displayName }.thenBy { it.merchantKey },
    )

/** 两期各自分组后取键的并集，保留仅上期出现的分类和商家。每一层都由同一批原单计算。 */
private class ExpenseComparison(
    private val current: List<ExpenseWithRefundsItem>,
    val previous: List<ExpenseWithRefundsItem>,
) {
    val currentNet = current.sumCents { it.netAmountCents }
    val previousNet = previous.sumCents { it.netAmountCents }
    val delta = Math.subtractExact(currentNet, previousNet)

    private fun <K, T> compareGroups(
        key: (ExpenseWithRefundsItem) -> K,
        result: (K, ExpenseComparison) -> T,
    ): List<T> {
        val now = current.groupBy(key)
        val before = previous.groupBy(key)
        return (now.keys + before.keys).map { id ->
            result(id, ExpenseComparison(now[id].orEmpty(), before[id].orEmpty()))
        }
    }

    fun categoryDiffs(names: Map<String, String>): List<CategoryComparisonItem> =
        compareGroups({ it.transaction.categoryId }) { id, group ->
            CategoryComparisonItem(
                categoryId = id,
                categoryName = id?.let(names::getValue) ?: "待分类",
                currentExpenseCount = group.current.size,
                previousExpenseCount = group.previous.size,
                currentNetExpenseCents = group.currentNet,
                previousNetExpenseCents = group.previousNet,
                deltaCents = group.delta,
                merchantDiffs = group.merchantDiffs(),
            )
        }.sortedWith(
            compareByDescending<CategoryComparisonItem> { abs(it.deltaCents) }
                .thenByDescending { it.currentNetExpenseCents }.thenBy { it.categoryName }.thenBy { it.categoryId },
        )

    /** 分类内和全账本共用同一排行规则，优先展示本期实际花费最高的商家。 */
    fun merchantDiffs(): List<MerchantComparisonItem> =
        compareGroups({ it.merchant() }) { merchant, group ->
            MerchantComparisonItem(
                merchantKey = merchant.merchantKey,
                displayName = merchant.displayName,
                kind = merchant.kind,
                currentExpenseCount = group.current.size,
                previousExpenseCount = group.previous.size,
                currentNetExpenseCents = group.currentNet,
                previousNetExpenseCents = group.previousNet,
                deltaCents = group.delta,
                currentTransactionIds = group.current.map { it.transaction.id },
                previousTransactionIds = group.previous.map { it.transaction.id },
            )
        }.sortedWith(
            compareByDescending<MerchantComparisonItem> { it.currentNetExpenseCents }
                .thenByDescending { abs(it.deltaCents) }.thenByDescending { it.currentExpenseCount }
                .thenBy { it.displayName },
        )
}


/** 读写两条路径共用分类映射，包含归档与默认标志。 */
internal fun Cursor.ledgerCategory(): LedgerV2Category {
    fun text(key: String) = getString(getColumnIndexOrThrow(key))
    fun int(key: String) = getInt(getColumnIndexOrThrow(key))
    return LedgerV2Category(
        text("ledger_id"), text("id"), text("name"),
        CategoryType.fromCode(text("type")) ?: throw LedgerValidationException("分类方向无效"),
        text("icon_name"), int("color_value"), int("sort_order"), int("is_default") != 0, int("archived") != 0,
        getLong(getColumnIndexOrThrow("created_at")), getLong(getColumnIndexOrThrow("updated_at")),
    )
}

/** 沿用月报明细的退款截止日，按原单业务日期升序汇总，不再访问数据库。 */
fun buildDailyExpenses(details: List<ExpenseWithRefundsItem>): List<DailyExpenseSummary> =
    details.groupBy { it.transaction.bizDate }.toSortedMap().map { (date, items) ->
        val totals = items.totals()
        DailyExpenseSummary(date, totals.gross, totals.refunded, totals.net, items.size)
    }
