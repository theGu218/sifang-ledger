package io.github.thegu218.sifang_ledger.storage

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.ledger.LedgerQueryEngine
import java.io.File
import java.util.UUID

/** 只读迁移、双侧核对与显式启用。历史纠错只接受新库的写入上下文。 */
class LegacyV1MigrationEngine(private val targetDatabase: LedgerV2Database) {
    private val query = LedgerQueryEngine(targetDatabase)

    /** 先完整扫描旧库，再一次性建立候选账本。失败时不提交任何半成品。 */
    fun migrateAndVerifyToStaging(
        legacyDbFile: File,
        candidateLedgerId: String,
        timezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
        nowMs: Long = System.currentTimeMillis(),
    ): MigrationVerificationReport {
        val reconciler = LegacyV1Reconciler()
        val diagnostics = reconciler.diagnostics
        var legacy: MigrationSideSummary? = null
        var candidate: MigrationSideSummary? = null
        var mapping = MigrationIdMapping()
        var integrity = emptyList<String>()
        var violations = emptyList<String>()
        val diffs = mutableListOf<ReconciliationDiff>()
        var phase = "integrity_check"
        try {
            val old = reconciler.scan(legacyDbFile, timezoneId)
            if (old != null && diagnostics.none { it.severity == MigrationDiagnosticSeverity.ERROR }) {
                phase = "summary"
                val baseline = old.summarize()
                legacy = baseline
                mapping = old.mapping
                phase = "staging"
                targetDatabase.inWriteTransaction { db ->
                    validate(targetDatabase.getLedgerMeta(candidateLedgerId) == null, "候选账本编号已存在")
                    targetDatabase.createStagingLedger(candidateLedgerId, timezoneId, seedDefaults = false, nowMs = nowMs)
                    CandidateWriter(db, candidateLedgerId, diffs).copy(old, nowMs)
                    phase = "verification"
                    val actual = summarizeCandidate(db, candidateLedgerId)
                    candidate = actual
                    compareSummaries(baseline, actual, diffs)
                    integrity = targetDatabase.runIntegrityCheck()
                    violations = targetDatabase.runForeignKeyCheck()
                    validate(integrity == listOf("ok") && violations.isEmpty() && diffs.isEmpty(), "候选账本核对失败")
                }
            }
        } catch (e: RuntimeException) {
            diagnostics += MigrationDiagnostic(
                MigrationDiagnosticSeverity.ERROR, if (legacy == null) "database" else "ledgers",
                null, phase, e.message ?: "迁移检查失败",
            )
        }
        val passed = integrity == listOf("ok") && violations.isEmpty() && diffs.isEmpty() &&
            diagnostics.none { it.severity == MigrationDiagnosticSeverity.ERROR }
        return MigrationVerificationReport(
            candidateLedgerId, timezoneId, passed, integrity, violations, diagnostics.toList(),
            diffs, legacy, candidate, mapping,
        )
    }

    /** 代次校验、切换和复核处于同一个事务，复核失败时连同指针一起回滚。 */
    fun promoteVerifiedCandidate(
        report: MigrationVerificationReport,
        expectedGeneration: Long? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): MigrationPromotionResult {
        if (!report.passed) throw LedgerValidationException("迁移核对未通过，禁止启用候选账本")
        validate(
            report.integrityCheckResult == listOf("ok") && report.foreignKeyCheckViolations.isEmpty() &&
                report.diffs.isEmpty() && report.diagnostics.none { it.severity == MigrationDiagnosticSeverity.ERROR } &&
                report.legacySummary != null && report.legacySummary == report.candidateSummary,
            "迁移报告内容不一致",
        )
        val id = report.candidateLedgerId
        return targetDatabase.inWriteTransaction { db ->
            val meta = targetDatabase.getLedgerMeta(id)
            validate(meta?.status == LedgerStatus.STAGING && meta.timezoneId == report.timezoneId, "候选账本无效")
            val state = if (targetDatabase.getActiveLedgerState() == null) {
                validate(expectedGeneration == null || expectedGeneration == 0L, "首次启用代次应为零")
                targetDatabase.activateInitialStagingLedger(id, nowMs)
            } else {
                val generation = expectedGeneration ?: throw LedgerValidationException("切换必须提供当前代次")
                targetDatabase.switchActiveLedger(id, generation, nowMs)
            }
            validate(targetDatabase.getActiveLedgerState() == state, "切换后账本指针不符")
            validate(targetDatabase.runIntegrityCheck() == listOf("ok"), "切换后完整性检查失败")
            validate(targetDatabase.runForeignKeyCheck().isEmpty(), "切换后外键检查失败")
            validate(summarizeCandidate(db, id) == report.legacySummary, "候选账本与核对报告不符")
            MigrationPromotionResult(state, id, report)
        }
    }

    /** 交易月份、预算月份、账户和规则都从候选库独立取得。 */
    private fun summarizeCandidate(db: SQLiteDatabase, id: String): MigrationSideSummary {
        // readSnapshot 要求存在指针。首次迁移仅在外层独占事务内部提供第 0 代查询上下文，
        // 候选始终是 staging，提交前移除指针；任何异常都会回滚，其他连接看不到临时指针。
        val first = targetDatabase.getActiveLedgerState() == null
        if (first) {
            db.execSQL(
                "INSERT INTO active_ledger_state (singleton_id, active_ledger_id, switch_generation, updated_at) " +
                    "VALUES (1, ?, 0, 0)", arrayOf(id),
            )
        }
        val summary = CandidateReader(db, id, query).summarize()
        if (first) {
            validate(
                db.delete("active_ledger_state", "singleton_id = 1 AND switch_generation = 0", null) == 1,
                "临时核对指针异常",
            )
        }
        return summary
    }

    /** 预览关联退款对原支出月和实际收入月的影响。 */
    fun previewConvertLegacyIncomeToRefund(
        cmd: ConvertLegacyIncomeToRefundCommand,
        ledgerId: String? = null,
    ): HistoricalCorrectionPreview = targetDatabase.readSnapshot(ledgerId) { db, meta, _ ->
        Corrections(db, meta.ledgerId, query).refund(cmd).preview
    }

    /** 原收入失效与新退款入账共享一次幂等回执。 */
    fun applyConvertLegacyIncomeToRefund(
        ctx: OperationContext,
        cmd: ConvertLegacyIncomeToRefundCommand,
    ): LedgerV2WriteOutcome<HistoricalCorrectionResult> = correct(ctx) { refund(cmd) }

    /** 预览拆分本金与手续费后的消费、普通收入及余额变化。 */
    fun previewConvertLegacyExpensePairToTransfer(
        cmd: ConvertLegacyExpensePairToTransferCommand,
        ledgerId: String? = null,
    ): HistoricalCorrectionPreview = targetDatabase.readSnapshot(ledgerId) { db, meta, _ ->
        Corrections(db, meta.ledgerId, query).transfer(cmd).preview
    }

    /** 作废旧流水后按实际转出和到账日期重建分录，重试直接返回原回执。 */
    fun applyConvertLegacyExpensePairToTransfer(
        ctx: OperationContext,
        cmd: ConvertLegacyExpensePairToTransferCommand,
    ): LedgerV2WriteOutcome<HistoricalCorrectionResult> = correct(ctx) { transfer(cmd) }

    private fun correct(
        ctx: OperationContext,
        plan: Corrections.() -> CorrectionPlan,
    ): LedgerV2WriteOutcome<HistoricalCorrectionResult> {
        val now = System.currentTimeMillis()
        return targetDatabase.executeIdempotentWrite(
            ctx, now, MigrationReceipts::decodeCorrection, MigrationReceipts::encodeCorrection,
            extractResultTxId = { it.createdTxIds.first() },
        ) { db, meta ->
            val session = Corrections(db, meta.ledgerId, query)
            ReceiptStatus.APPLIED to session.applyPlan(session.plan(), now)
        }
    }
}

private fun validate(condition: Boolean, message: String) {
    if (!condition) throw LedgerValidationException(message)
}

private fun MutableList<ReconciliationDiff>.compare(scope: String, key: String, old: Any?, actual: Any?) {
    if (old != actual) add(ReconciliationDiff(scope, key, old.toString(), actual.toString(), "新旧数据不一致：$key"))
}

/** 写入后按编号回读每张表，逐字段比对，防止同月金额互相抵消掩盖单笔错误。 */
private class CandidateWriter(
    private val db: SQLiteDatabase,
    private val ledger: String,
    private val diffs: MutableList<ReconciliationDiff>,
) {
    private fun <T> copyTable(
        table: String,
        columns: String,
        rows: List<T>,
        id: (T) -> String,
        values: (T) -> List<Any>,
    ) {
        val fields = columns.split(", ")
        val marks = fields.joinToString { "?" }
        val sql = "INSERT INTO $table (ledger_id, id, $columns) VALUES (?, ?, $marks)"
        val expected = rows.associateByTo(mutableMapOf(), id)
        validate(expected.size == rows.size, "迁移编号重复：$table")
        for ((key, row) in expected) db.execSQL(sql, (listOf(ledger, key) + values(row)).toTypedArray())
        db.rawQuery("SELECT id, $columns FROM $table WHERE ledger_id = ?", arrayOf(ledger)).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                val row = expected.remove(key)
                if (row == null) {
                    diffs.compare(table, key, null, key)
                    continue
                }
                values(row).forEachIndexed { index, value ->
                    val actual = when (c.getType(index + 1)) {
                        Cursor.FIELD_TYPE_INTEGER -> c.getLong(index + 1)
                        else -> c.getString(index + 1)
                    }
                    diffs.compare(table, "$key.${fields[index]}", value, actual)
                }
            }
        }
        for (key in expected.keys) diffs.compare(table, key, key, null)
    }

    fun copy(old: LegacySnapshot, now: Long) {
        val ids = old.mapping
        copyTable(
            "categories", "name, type, icon_name, color_value, sort_order, is_default, created_at, updated_at",
            old.categories, { ids.categoryIds.getValue(it.id) },
        ) { listOf(it.name, it.type, it.icon, it.color, it.sort, it.isDefault, now, now) }
        copyTable(
            "accounts", "name, icon_name, color_value, initial_balance_cents, sort_order, is_default, created_at, updated_at",
            old.accounts, { ids.accountIds.getValue(it.id) },
        ) { listOf(it.name, it.icon, it.color, it.initial, it.sort, it.isDefault, now, now) }
        copyTable(
            "budgets", "year_month, category_id, amount_cents, updated_at", old.budgets, { ids.budgetIds.getValue(it.id) },
        ) {
            val category = if (it.categoryId == 0L) LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID
                else ids.categoryIds.getValue(it.categoryId)
            listOf(it.month, category, it.amount, it.updatedAt)
        }
        copyTable(
            "payee_rules", "direction, payee_keyword, normalized_keyword, category_id, default_note, created_at, updated_at",
            old.rules, { ids.ruleIds.getValue(it.id) },
        ) {
            listOf(it.direction, it.keyword, it.normalized, ids.categoryIds.getValue(it.categoryId),
                it.note, it.createdAt, it.createdAt)
        }
        copyTable(
            "transactions", "kind, status, amount_cents, occurred_at, biz_date, recorded_at, platform, payee, " +
                "category_id, note, source, created_at, updated_at",
            old.transactions, { ids.transactionIds.getValue(it.id) },
        ) {
            listOf(it.type, "posted", it.amount, it.occurredAt, it.bizDate, it.createdAt, platform(it.externalId),
                it.payee, ids.categoryIds.getValue(it.categoryId), it.note, it.source, it.createdAt, it.updatedAt)
        }
        copyTable(
            "account_entries", "transaction_id, account_id, role, delta_cents, entry_at, entry_date, active, created_at",
            old.transactions, { "v1_entry_${it.id}" },
        ) {
            val delta = when (it.type) {
                "expense" -> -it.amount
                "income" -> it.amount
                else -> throw LedgerValidationException("旧交易方向无效")
            }
            listOf(ids.transactionIds.getValue(it.id), ids.accountIds.getValue(it.accountId), "primary",
                delta, it.occurredAt, it.bizDate, 1L, it.createdAt)
        }
        copyTable(
            "source_links", "transaction_id, source_kind, platform, platform_account_scope, event_type, " +
                "external_business_id, disposition, created_at, updated_at",
            old.transactions.filterNot { it.externalId.isNullOrBlank() },
            { "v1_link_${it.id}" },
        ) {
            val raw = requireNotNull(it.externalId)
            val platform = platform(raw)
            // 拼接指纹仅是线索，原文留在旧库。旧单号不转数值，不猜平台账户或退款语义。
            val businessId = when {
                ":fp:" in raw -> ""
                platform.isNotEmpty() -> raw.substringAfter(':')
                else -> raw
            }
            listOf(ids.transactionIds.getValue(it.id), "bill_import", platform, "", "payment",
                businessId, "active", it.createdAt, it.updatedAt)
        }
    }

    private fun platform(raw: String?): String = when (raw?.substringBefore(':', "")) {
        "wechat" -> "wechat"
        "alipay" -> "alipay"
        else -> ""
    }
}

/** 以候选库的查询快照为准。月报没有列出的无消费分类预算另从预算表读取。 */
private class CandidateReader(
    private val db: SQLiteDatabase,
    private val ledger: String,
    private val query: LedgerQueryEngine,
) {
    private fun <T> rows(sql: String, read: (Cursor) -> T): List<T> =
        db.rawQuery(sql, arrayOf(ledger)).use { c -> buildList { while (c.moveToNext()) add(read(c)) } }

    private fun count(table: String): Int =
        rows("SELECT COUNT(*) FROM $table WHERE ledger_id = ?") { Math.toIntExact(it.getLong(0)) }.single()

    fun summarize(): MigrationSideSummary {
        val counts = LegacyV1TableCounts(
            count("categories"), count("accounts"), count("budgets"), count("payee_rules"), count("transactions"),
        )
        val txMonths = rows("SELECT DISTINCT substr(biz_date, 1, 7) FROM transactions WHERE ledger_id = ?") {
            it.getString(0)
        }.toSortedSet()
        val budgets = rows("SELECT year_month, category_id, amount_cents FROM budgets WHERE ledger_id = ?") {
            Triple(it.getString(0), it.getString(1), it.getLong(2))
        }.groupBy { it.first }
        val history = mutableMapOf<String, MutableMap<String, Long>>()
        val monthly = (txMonths + budgets.keys).sorted().map { month ->
            val summary = query.queryMonthlySummary(month, ledgerId = ledger).data
            if (month in txMonths) {
                for (item in query.queryAccountOverview(summary.endDate, ledger).data.accounts) {
                    history.getOrPut(item.account.id) { linkedMapOf() }[month] = item.balanceCents
                }
            }
            // 新版会把空商家按支付平台分组。按查询出的逐笔明细还原旧口径，保留 ""。
            val payees = summary.expenseDetails.groupingBy { it.transaction.payee.trim() }
                .fold(0L) { total, item -> Math.addExact(total, item.netAmountCents) }
            LegacyMonthSummary(
                month, summary.expenseCount, summary.netExpenseCents, summary.incomeCount, summary.ordinaryIncomeCents,
                summary.categories.associate { requireNotNull(it.categoryId) to it.netExpenseCents },
                payees, summary.totalBudgetCents,
                budgets[month].orEmpty().filter { it.second != LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID }
                    .associate { it.second to it.third },
            )
        }
        // 期末取支持范围的最后一天，不能按迁移当日截断未来流水。
        val balances = query.queryAccountOverview("9999-12-31", ledger).data.accounts.map { item ->
            val account = item.account
            LegacyAccountBalanceSummary(
                account.id.removePrefix("v1_acc_").toLong(), account.id, account.name,
                account.initialBalanceCents, item.balanceCents, history[account.id].orEmpty(),
            )
        }.sortedBy { it.legacyAccountId }
        val rules = rows(
            "SELECT direction, normalized_keyword, category_id, default_note FROM payee_rules WHERE ledger_id = ?",
        ) { c -> (0..3).joinToString("|") { c.getString(it) } }.toSet()
        return MigrationSideSummary(counts, balances, monthly, rules)
    }
}

/** 分项保留差额，账户和月份按两侧键的并集核对，缺行也要报告。 */
internal fun compareSummaries(
    old: MigrationSideSummary,
    actual: MigrationSideSummary,
    diffs: MutableList<ReconciliationDiff>,
) {
    fun <T : Any> compareByKey(
        scope: String, left: Map<String, T>, right: Map<String, T>, compare: (String, T, T) -> Unit,
    ) {
        for (key in left.keys + right.keys) {
            val before = left[key]
            val after = right[key]
            if (before == null || after == null) diffs.compare(scope, key, before, after)
            else compare(key, before, after)
        }
    }
    fun amounts(scope: String, prefix: String, left: Map<String, Long>, right: Map<String, Long>) {
        for (key in left.keys + right.keys) diffs.compare(scope, "$prefix[$key]", left[key], right[key])
    }
    val a = old.tableCounts
    val b = actual.tableCounts
    diffs.compare("table_counts", "categories", a.categoryCount, b.categoryCount)
    diffs.compare("table_counts", "accounts", a.accountCount, b.accountCount)
    diffs.compare("table_counts", "budgets", a.budgetCount, b.budgetCount)
    diffs.compare("table_counts", "payee_rules", a.ruleCount, b.ruleCount)
    diffs.compare("table_counts", "transactions", a.transactionCount, b.transactionCount)
    compareByKey(
        "account_balance", old.accountBalances.associateBy { it.v2AccountId },
        actual.accountBalances.associateBy { it.v2AccountId },
    ) { key, left, right ->
        diffs.compare("account_balance", "$key.id", left.legacyAccountId, right.legacyAccountId)
        diffs.compare("account_balance", "$key.name", left.accountName, right.accountName)
        diffs.compare("account_balance", "$key.initial", left.initialBalanceCents, right.initialBalanceCents)
        diffs.compare("account_balance", "$key.final", left.finalBalanceCents, right.finalBalanceCents)
        amounts("account_balance", key, left.monthEndBalancesCents, right.monthEndBalancesCents)
    }
    compareByKey(
        "month_summary", old.monthlySummaries.associateBy { it.yearMonth },
        actual.monthlySummaries.associateBy { it.yearMonth },
    ) { month, left, right ->
        diffs.compare("month_summary", "$month.expenseCount", left.expenseCount, right.expenseCount)
        diffs.compare("month_summary", "$month.expenseCents", left.expenseCents, right.expenseCents)
        diffs.compare("month_summary", "$month.incomeCount", left.incomeCount, right.incomeCount)
        diffs.compare("month_summary", "$month.incomeCents", left.incomeCents, right.incomeCents)
        diffs.compare("month_summary", "$month.totalBudget", left.totalBudgetCents, right.totalBudgetCents)
        amounts("month_summary", "$month.categories", left.categoryExpenseCents, right.categoryExpenseCents)
        amounts("month_summary", "$month.payees", left.payeeExpenseCents, right.payeeExpenseCents)
        amounts("month_summary", "$month.budgets", left.categoryBudgetCents, right.categoryBudgetCents)
    }
    for (rule in old.ruleSignatures + actual.ruleSignatures) {
        diffs.compare("rules", rule, rule in old.ruleSignatures, rule in actual.ruleSignatures)
    }
}

/** 主分录日期可能与交易归属日不同，纠错保留两个维度。 */
private data class PostedRow(
    val id: String, val amount: Long, val bizDate: String, val account: String,
    val entryAt: Long, val entryDate: String, val version: Long,
)

private data class CorrectionPlan(
    val preview: HistoricalCorrectionPreview,
    val primary: PostedRow,
    val incoming: PostedRow? = null,
    val destination: String? = null,
    val fee: Long = 0,
    val newId: String?,
)

/** 预览和执行使用相同的校验与计算。执行时在写事务内重新读版本和剩余可退金额。 */
private class Corrections(
    private val db: SQLiteDatabase,
    private val ledger: String,
    private val query: LedgerQueryEngine,
) {
    private fun posted(id: String, version: Long, kind: TxKind): PostedRow = db.rawQuery(
        """
        SELECT t.record_version, t.status, t.kind, t.amount_cents, t.biz_date,
               e.account_id, e.entry_at, e.entry_date, e.role, e.delta_cents
        FROM transactions t
        LEFT JOIN account_entries e ON e.ledger_id = t.ledger_id AND e.transaction_id = t.id AND e.active = 1
        WHERE t.ledger_id = ? AND t.id = ?
        """,
        arrayOf(ledger, id),
    ).use { c ->
        validate(c.moveToFirst(), "找不到交易：$id")
        if (c.getLong(0) != version) throw VersionConflictException("交易版本已变化：$id")
        validate(c.getString(1) == "posted" && c.getString(2) == kind.code, "交易状态或方向不符：$id")
        val amount = c.getLong(3)
        val delta = if (kind == TxKind.INCOME) amount else -amount
        validate(c.count == 1 && c.getString(8) == "primary" && c.getLong(9) == delta, "缺少唯一等额主分录：$id")
        PostedRow(id, amount, c.getString(4), c.getString(5), c.getLong(6), c.getString(7), version)
    }

    private fun original(id: String) = query.queryExpenseDetailsByIds(listOf(id), ledgerId = ledger)
        .data.singleOrNull()?.takeIf {
            it.transaction.status == TxStatus.POSTED || it.transaction.status == TxStatus.PENDING_ACCOUNT
        } ?: throw LedgerValidationException("找不到有效支出或手续费：$id")

    private fun checkNewId(id: String?) {
        if (id == null) return
        validate(id.isNotBlank(), "新交易编号不能为空白")
        db.rawQuery("SELECT 1 FROM transactions WHERE ledger_id = ? AND id = ?", arrayOf(ledger, id)).use {
            validate(!it.moveToFirst(), "新交易编号已存在：$id")
        }
    }

    fun refund(cmd: ConvertLegacyIncomeToRefundCommand): CorrectionPlan {
        val income = posted(cmd.legacyIncomeTxId, cmd.expectedLegacyIncomeVersion, TxKind.INCOME)
        val original = original(cmd.originalExpenseTxId)
        validate(original.netAmountCents >= income.amount, "累计退款超过原单金额")
        checkNewId(cmd.newRefundTxId)
        val preview = HistoricalCorrectionPreview(
            ledger, legacyIncomeTxId = income.id, originalExpenseTxId = original.transaction.id,
            monthlyDeltas = deltas(original.transaction.bizDate, income.amount, income),
            totalBalanceChangeCents = 0L,
        )
        return CorrectionPlan(preview, income, newId = cmd.newRefundTxId)
    }

    fun transfer(cmd: ConvertLegacyExpensePairToTransferCommand): CorrectionPlan {
        val out = posted(cmd.outgoingExpenseTxId, cmd.expectedOutgoingVersion, TxKind.EXPENSE)
        validate(original(out.id).linkedRefunds.isEmpty(), "请先处理支出关联的退款")
        validate(cmd.feeCents >= 0 && out.amount > cmd.feeCents, "手续费须非负且小于总扣款")
        validate(cmd.toAccountId != out.account && cmd.toAccountId.isNotBlank(), "转入账户无效或与转出账户相同")
        db.rawQuery(
            "SELECT 1 FROM accounts WHERE ledger_id = ? AND id = ? AND archived = 0", arrayOf(ledger, cmd.toAccountId),
        ).use { validate(it.moveToFirst(), "转入账户不存在或已停用") }
        val principal = out.amount - cmd.feeCents
        val incoming = cmd.incomingIncomeTxId?.let { id ->
            val version = cmd.expectedIncomingVersion ?: throw LedgerValidationException("缺少转入交易版本")
            posted(id, version, TxKind.INCOME).also {
                validate(it.account == cmd.toAccountId && it.amount == principal, "到账账户或本金不符")
            }
        }
        checkNewId(cmd.newTransferTxId)
        val preview = HistoricalCorrectionPreview(
            ledger, transferFromTxId = out.id, transferToTxId = incoming?.id,
            monthlyDeltas = deltas(out.bizDate, principal, incoming),
            totalBalanceChangeCents = if (incoming == null) principal else 0L,
        )
        return CorrectionPlan(preview, out, incoming, cmd.toAccountId, cmd.feeCents, cmd.newTransferTxId)
    }

    /** 同月时合并两项变化，跨月时退款只冲减原消费月，普通收入按原入账月份扣除。 */
    private fun deltas(expenseDay: String, reduction: Long, income: PostedRow?): List<MonthlyNetDelta> {
        val expenseMonth = expenseDay.take(7)
        val incomeMonth = income?.bizDate?.take(7)
        return listOfNotNull(expenseMonth, incomeMonth).distinct().sorted().map { month ->
            val before = query.queryMonthlySummary(month, ledgerId = ledger).data
            MonthlyNetDelta(
                month, before.netExpenseCents,
                Math.subtractExact(before.netExpenseCents, if (month == expenseMonth) reduction else 0L),
                before.ordinaryIncomeCents,
                Math.subtractExact(before.ordinaryIncomeCents, if (month == incomeMonth) income.amount else 0L),
            )
        }
    }

    fun applyPlan(plan: CorrectionPlan, now: Long): HistoricalCorrectionResult {
        val old = plan.primary
        val voided = listOfNotNull(old, plan.incoming)
        for (row in voided) {
            db.execSQL(
                "UPDATE transactions SET status = 'voided', record_version = ?, updated_at = ? " +
                    "WHERE ledger_id = ? AND id = ? AND record_version = ? AND status = 'posted'",
                arrayOf<Any>(Math.incrementExact(row.version), now, ledger, row.id, row.version),
            )
            db.execSQL(
                "UPDATE account_entries SET active = 0 WHERE ledger_id = ? AND transaction_id = ? AND active = 1",
                arrayOf(ledger, row.id),
            )
            db.execSQL(
                "UPDATE source_links SET disposition = 'voided', updated_at = ? " +
                    "WHERE ledger_id = ? AND transaction_id = ? AND disposition = 'active'",
                arrayOf<Any>(now, ledger, row.id),
            )
        }
        val created = mutableListOf<String>()
        fun create(id: String, kind: TxKind, amount: Long, related: String?) {
            // 保留旧商家、备注和来源。退款按实际到账日，转账与手续费按原支出归属日。
            val refund = kind == TxKind.REFUND
            val day = if (refund) old.entryDate else old.bizDate
            db.execSQL(
                """
                INSERT INTO transactions (ledger_id, id, kind, status, amount_cents, occurred_at, occurred_time_estimated,
                    biz_date, recorded_at, platform, channel, payee, note, source, related_tx_id, created_at, updated_at)
                SELECT ledger_id, ?, ?, 'posted', ?, CASE WHEN ? = 1 THEN ? ELSE occurred_at END, occurred_time_estimated,
                    ?, ?, platform, channel, payee, note, source, ?, ?, ? FROM transactions WHERE ledger_id = ? AND id = ?
                """,
                arrayOf<Any?>(id, kind.code, amount, if (refund) 1 else 0, old.entryAt, day, now, related,
                    now, now, ledger, old.id),
            )
            created += id
        }
        fun entry(tx: String, account: String, role: EntryRole, delta: Long, timing: PostedRow) {
            db.execSQL(
                """
                INSERT INTO account_entries (ledger_id, id, transaction_id, account_id, role, delta_cents,
                    entry_at, entry_date, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                arrayOf<Any>(ledger, UUID.randomUUID().toString(), tx, account, role.code, delta,
                    timing.entryAt, timing.entryDate, now),
            )
        }
        val id = plan.newId ?: UUID.randomUUID().toString()
        if (plan.destination == null) {
            create(id, TxKind.REFUND, old.amount, plan.preview.originalExpenseTxId)
            entry(id, old.account, EntryRole.PRIMARY, old.amount, old)
        } else {
            val principal = old.amount - plan.fee
            create(id, TxKind.TRANSFER, principal, null)
            entry(id, old.account, EntryRole.TRANSFER_OUT, -principal, old)
            entry(id, plan.destination, EntryRole.TRANSFER_IN, principal, plan.incoming ?: old)
            if (plan.fee > 0) {
                val feeId = UUID.randomUUID().toString()
                create(feeId, TxKind.FEE, plan.fee, id)
                entry(feeId, old.account, EntryRole.PRIMARY, -plan.fee, old)
            }
        }
        return HistoricalCorrectionResult(plan.preview, voided.map { it.id }, created)
    }
}
