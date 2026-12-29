package io.github.thegu218.sifang_ledger.ledger

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.storage.CategoryType
import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.LedgerMeta
import io.github.thegu218.sifang_ledger.storage.LedgerV2Account
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
import io.github.thegu218.sifang_ledger.storage.LedgerV2Budget
import io.github.thegu218.sifang_ledger.storage.LedgerV2Constants
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed
import io.github.thegu218.sifang_ledger.storage.LedgerV2PayeeRule
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerV2WriteOutcome
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.ReceiptStatus
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import io.github.thegu218.sifang_ledger.storage.VersionConflictException
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 统一账务写入口。调用方为同一请求复用操作编号和载荷哈希。
 * 业务检查也放在存储层回调内，让重试优先命中旧回执，不受当前版本、状态影响。
 */
class LedgerWriteEngine(private val database: LedgerV2Database) {
    private fun <T> write(
        ctx: OperationContext,
        decode: (String) -> T,
        encode: (T) -> String,
        status: ReceiptStatus = ReceiptStatus.APPLIED,
        resultTxId: (T) -> String? = { null },
        action: WriteSession.() -> T,
    ): LedgerV2WriteOutcome<T> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(ctx, now, decode, encode, resultTxId) { db, meta ->
            val session = WriteSession(db, meta, now)
            val result = session.action()
            (if (session.unchanged) ReceiptStatus.NO_OP else status) to result
        }
    }

    private fun writeTransaction(
        ctx: OperationContext,
        action: WriteSession.() -> TransactionWriteResult,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = write(
        ctx, WriteReceipts::transaction, WriteReceipts::encode,
        resultTxId = { it.transaction.id }, action = action,
    )

    /** 新增账户，期初余额不生成分录。 */
    fun createAccount(ctx: OperationContext, cmd: CreateAccountCommand): LedgerV2WriteOutcome<AccountWriteResult> =
        write(ctx, WriteReceipts::account, WriteReceipts::encode) { createAccount(cmd) }

    /** 更新账户资料，保留归档状态和历史分录。 */
    fun updateAccount(ctx: OperationContext, cmd: UpdateAccountCommand): LedgerV2WriteOutcome<AccountWriteResult> =
        write(ctx, WriteReceipts::account, WriteReceipts::encode) { updateAccount(cmd) }

    /** 停用或重新启用账户，保留至少一个可用账户。 */
    fun archiveAccount(ctx: OperationContext, cmd: ArchiveAccountCommand): LedgerV2WriteOutcome<AccountWriteResult> =
        write(ctx, WriteReceipts::account, WriteReceipts::encode) { archiveAccount(cmd) }

    /** 新增指定收支方向的分类。 */
    fun createCategory(ctx: OperationContext, cmd: CreateCategoryCommand): LedgerV2WriteOutcome<CategoryWriteResult> =
        write(ctx, WriteReceipts::category, WriteReceipts::encode) { createCategory(cmd) }

    /** 更新分类展示资料，不改变历史收支方向。 */
    fun updateCategory(ctx: OperationContext, cmd: UpdateCategoryCommand): LedgerV2WriteOutcome<CategoryWriteResult> =
        write(ctx, WriteReceipts::category, WriteReceipts::encode) { updateCategory(cmd) }

    /** 停用或恢复分类，各方向独立检查。 */
    fun archiveCategory(ctx: OperationContext, cmd: ArchiveCategoryCommand): LedgerV2WriteOutcome<CategoryWriteResult> =
        write(ctx, WriteReceipts::category, WriteReceipts::encode) { archiveCategory(cmd) }

    /** 删除指定预算，未命中时仅保存回执。 */
    fun deleteBudget(ctx: OperationContext, cmd: DeleteBudgetCommand): LedgerV2WriteOutcome<BudgetDeleteResult> =
        write(ctx, WriteReceipts::budgetDelete, WriteReceipts::encode) { deleteBudget(cmd) }

    /** 按方向和归一化关键词保存私人规则。 */
    fun upsertPayeeRule(ctx: OperationContext, cmd: UpsertPayeeRuleCommand): LedgerV2WriteOutcome<PayeeRuleWriteResult> =
        write(ctx, WriteReceipts::payeeRule, WriteReceipts::encode) { upsertPayeeRule(cmd) }

    /** 按编号删除私人规则，未命中时仅保存回执。 */
    fun deletePayeeRule(ctx: OperationContext, cmd: DeletePayeeRuleCommand): LedgerV2WriteOutcome<PayeeRuleDeleteResult> =
        write(ctx, WriteReceipts::ruleDelete, WriteReceipts::encode) { deletePayeeRule(cmd) }

    /** 期初余额独立于日常收支，设置时不产生分录。 */
    fun setAccountInitialBalance(
        ctx: OperationContext,
        cmd: SetAccountInitialBalanceCommand,
    ): LedgerV2WriteOutcome<AccountWriteResult> = write(ctx, WriteReceipts::account, WriteReceipts::encode) {
        setBalance(cmd)
    }

    /** 按账本、年月和分类查找预算，更新保留原编号。 */
    fun upsertBudget(ctx: OperationContext, cmd: UpsertBudgetCommand): LedgerV2WriteOutcome<BudgetWriteResult> =
        write(ctx, WriteReceipts::budget, WriteReceipts::encode) { saveBudget(cmd) }

    /** 支出缺扣款账户时先保存消费，暂不生成余额变动。 */
    fun recordExpense(ctx: OperationContext, cmd: RecordExpenseCommand): LedgerV2WriteOutcome<TransactionWriteResult> =
        writeTransaction(ctx) {
            val tx = createTransaction(
                TxKind.EXPENSE, cmd.amountCents, cmd.occurredAt, cmd.bizDate, cmd.txId,
                status = if (cmd.accountId == null) TxStatus.PENDING_ACCOUNT else TxStatus.POSTED,
                categoryId = cmd.categoryId, estimated = cmd.occurredTimeEstimated, recordedAt = cmd.recordedAt,
                platform = cmd.platform, channel = cmd.channel, payee = cmd.payee, note = cmd.note,
                source = cmd.source, manualOverrides = cmd.manualOverrides,
            )
            val entry = cmd.accountId?.let { primary(tx, it) }
            TransactionWriteResult(tx, listOfNotNull(entry), upsertedRule = remember(tx.kind, cmd.rememberRule))
        }

    /** 普通收入产生一条正分录。 */
    fun recordIncome(ctx: OperationContext, cmd: RecordIncomeCommand): LedgerV2WriteOutcome<TransactionWriteResult> =
        writeTransaction(ctx) {
            val tx = createTransaction(
                TxKind.INCOME, cmd.amountCents, cmd.occurredAt, cmd.bizDate, cmd.txId,
                categoryId = cmd.categoryId, estimated = cmd.occurredTimeEstimated, recordedAt = cmd.recordedAt,
                platform = cmd.platform, channel = cmd.channel, payee = cmd.payee, note = cmd.note,
                source = cmd.source, manualOverrides = cmd.manualOverrides,
            )
            TransactionWriteResult(
                tx, listOf(primary(tx, cmd.accountId)), upsertedRule = remember(tx.kind, cmd.rememberRule),
            )
        }

    /** 仅补一次实际扣款。时刻和日期缺省沿用原单，避免把补录日计作扣款日。 */
    fun assignAccountToPendingExpense(
        ctx: OperationContext,
        cmd: AssignAccountCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) {
        val tx = transaction(cmd.transactionId, cmd.expectedRecordVersion)
        validate(tx.kind == TxKind.EXPENSE && tx.status == TxStatus.PENDING_ACCOUNT, "仅待核支出允许补账户")
        validate(activeEntries(tx.id).isEmpty(), "待核支出已有有效分录")
        val entry = primary(tx, cmd.accountId, cmd.entryAt ?: tx.occurredAt, cmd.entryDate ?: tx.bizDate)
        TransactionWriteResult(update(tx.copy(status = TxStatus.POSTED)), listOf(entry))
    }

    /** 申请或未扣款失败只留回执，不产生交易，也不提高修订号。 */
    fun recordTransferApplication(
        ctx: OperationContext,
        cmd: TransferApplicationCommand,
    ): LedgerV2WriteOutcome<TransferApplicationResult> =
        write(ctx, WriteReceipts::application, WriteReceipts::encode, ReceiptStatus.NO_OP) {
            positive(cmd.requestedAmountCents)
            account(cmd.fromAccountId)
            cmd.toAccountId?.let {
                differentAccounts(cmd.fromAccountId, it)
                account(it)
            }
            TransferApplicationResult(
                cmd.fromAccountId, cmd.toAccountId, cmd.requestedAmountCents, cmd.appliedAt, cmd.note,
            )
        }

    /** 已扣未到，先记转出本金和实际发生的手续费。 */
    fun initiateTransfer(
        ctx: OperationContext,
        cmd: InitiateTransferCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) { transfer(cmd) }

    /** 在途本金实际到账，补记另一边。 */
    fun completeTransfer(
        ctx: OperationContext,
        cmd: CompleteTransferCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) {
        finishTransfer(cmd.transferTxId, cmd.expectedRecordVersion, cmd.toAccountId, cmd.arrivedAt, cmd.arrivalDate)
    }

    /** 退回保留原转出及已扣手续费，按真实退回日冲回本金。 */
    fun returnTransfer(
        ctx: OperationContext,
        cmd: ReturnTransferCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) {
        finishTransfer(cmd.transferTxId, cmd.expectedRecordVersion, null, cmd.returnedAt, cmd.returnDate)
    }

    /** 一次核实两边时与分步转账共用同一套本金拆分规则。 */
    fun recordCompletedTransfer(
        ctx: OperationContext,
        cmd: RecordCompletedTransferCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) {
        transfer(
            InitiateTransferCommand(
                cmd.fromAccountId, cmd.amountCents, cmd.occurredAt, cmd.occurredTimeEstimated, cmd.bizDate,
                cmd.recordedAt, cmd.platform, cmd.channel, cmd.payee, cmd.note, cmd.source, cmd.txId, cmd.feeSpec,
            ),
            cmd.toAccountId, cmd.arrivedAt, cmd.arrivalDate,
        )
    }

    /** 独立补记手续费时，回执主交易为新建的费用。 */
    fun recordTransferFee(
        ctx: OperationContext,
        cmd: RecordTransferFeeCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) {
        val transfer = transaction(cmd.transferTxId)
        validate(transfer.kind == TxKind.TRANSFER && transfer.status != TxStatus.VOIDED, "手续费须关联有效转账")
        val fee = createTransaction(
            TxKind.FEE, cmd.feeCents, cmd.occurredAt, cmd.bizDate, cmd.txId, categoryId = cmd.categoryId,
            note = cmd.note, source = cmd.source, relatedTxId = transfer.id,
        )
        TransactionWriteResult(fee, listOf(primary(fee, cmd.accountId)))
    }

    /** 退款交易和分录均按实际到账日保存，净消费归属由原单决定。 */
    fun recordRefund(ctx: OperationContext, cmd: RecordRefundCommand): LedgerV2WriteOutcome<TransactionWriteResult> =
        writeTransaction(ctx) {
            checkRefund(cmd.originalTxId, cmd.amountCents)
            val refund = createTransaction(
                TxKind.REFUND, cmd.amountCents, cmd.refundedAt, cmd.refundEntryDate, cmd.txId,
                recordedAt = cmd.recordedAt, platform = cmd.platform, channel = cmd.channel, payee = cmd.payee,
                note = cmd.note, source = cmd.source, relatedTxId = cmd.originalTxId,
            )
            TransactionWriteResult(refund, listOf(primary(refund, cmd.accountId)))
        }

    /** 按版本修改单笔交易。涉及余额时保留旧分录供审计。 */
    fun editTransaction(
        ctx: OperationContext,
        cmd: EditTransactionCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) { edit(cmd) }

    /** 撤销前先检查原单和关联费用的退款，随后一并失效交易及其分录。 */
    fun voidTransaction(
        ctx: OperationContext,
        cmd: VoidTransactionCommand,
    ): LedgerV2WriteOutcome<TransactionWriteResult> = writeTransaction(ctx) { void(cmd) }
}

/** 每次首次执行独占一个会话，所有查询和变更都限定在这一账本、这一个写事务内。 */
private class WriteSession(
    private val db: SQLiteDatabase,
    private val meta: LedgerMeta,
    private val now: Long,
) {
    private val ledgerId = meta.ledgerId

    var unchanged = false
        private set

    private fun fields(name: String, icon: String, color: Int, order: Int) = ContentValues().apply {
        validate(name.isNotBlank(), "名称不能为空")
        put("name", name.trim())
        put("icon_name", icon)
        put("color_value", color)
        put("sort_order", order)
        put("updated_at", now)
    }

    private fun ContentValues.balance(cents: Long) = apply {
        validate(cents >= 0L, "期初余额不能为负数")
        put("initial_balance_cents", cents)
    }

    private fun insert(table: String, id: String, values: ContentValues) {
        validate(!exists(table, "id = ?", id), "编号已存在：$id")
        db.insertOrThrow(table, null, values.apply {
            put("ledger_id", ledgerId)
            put("id", id)
            put("created_at", now)
        })
    }

    private fun exists(table: String, where: String, vararg args: String) =
        db.rawQuery("SELECT 1 FROM $table WHERE ledger_id = ? AND $where LIMIT 1", arrayOf(ledgerId, *args))
            .use { it.moveToFirst() }

    private fun modify(table: String, id: String, values: ContentValues) {
        val count = db.update(table, values, "ledger_id = ? AND id = ?", arrayOf(ledgerId, id))
        validate(count == 1, "找不到指定记录：$id")
    }

    private fun archive(table: String, id: String, archived: Boolean) =
        modify(table, id, ContentValues().apply {
            put("archived", archived)
            put("updated_at", now)
        })

    fun createAccount(cmd: CreateAccountCommand): AccountWriteResult = with(cmd) {
        val id = newId(accountId)
        insert("accounts", id, fields(name, iconName, colorValue, sortOrder).balance(initialBalanceCents))
        AccountWriteResult(account(id))
    }

    fun updateAccount(cmd: UpdateAccountCommand): AccountWriteResult = with(cmd) {
        modify("accounts", accountId, fields(name, iconName, colorValue, sortOrder).balance(initialBalanceCents))
        AccountWriteResult(account(accountId, includeArchived = true))
    }

    fun archiveAccount(cmd: ArchiveAccountCommand): AccountWriteResult = with(cmd) {
        val old = account(accountId, includeArchived = true)
        if (archived) {
            validate(exists("accounts", "archived = 0 AND id <> ?", accountId), "至少保留一个可用账户")
        }
        unchanged = old.archived == archived
        if (!unchanged) archive("accounts", accountId, archived)
        AccountWriteResult(if (unchanged) old else old.copy(archived = archived, updatedAt = now))
    }

    private fun storedCategory(id: String) = db.rawQuery(
        "SELECT * FROM categories WHERE ledger_id = ? AND id = ?", arrayOf(ledgerId, id),
    ).use {
        validate(it.moveToFirst(), "分类不存在：$id")
        it.ledgerCategory()
    }

    fun createCategory(cmd: CreateCategoryCommand): CategoryWriteResult = with(cmd) {
        val id = newId(categoryId)
        validate(id != LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID, "分类编号不能使用总预算标识")
        insert("categories", id, fields(name, iconName, colorValue, sortOrder).apply { put("type", type.code) })
        CategoryWriteResult(storedCategory(id))
    }

    fun updateCategory(cmd: UpdateCategoryCommand): CategoryWriteResult = with(cmd) {
        modify("categories", categoryId, fields(name, iconName, colorValue, sortOrder))
        CategoryWriteResult(storedCategory(categoryId))
    }

    fun archiveCategory(cmd: ArchiveCategoryCommand): CategoryWriteResult = with(cmd) {
        val old = storedCategory(categoryId)
        if (archived) {
            validate(exists("categories", "archived = 0 AND type = ? AND id <> ?", old.type.code, categoryId),
                "同方向至少保留一个可用分类")
        }
        unchanged = old.archived == archived
        if (!unchanged) archive("categories", categoryId, archived)
        CategoryWriteResult(if (unchanged) old else old.copy(archived = archived, updatedAt = now))
    }

    fun deleteBudget(cmd: DeleteBudgetCommand): BudgetDeleteResult = with(cmd) {
        validate(monthPattern.matches(yearMonth) && !yearMonth.startsWith("0000"), "预算年月无效")
        unchanged = db.delete("budgets", "ledger_id = ? AND year_month = ? AND category_id = ?",
            arrayOf(ledgerId, yearMonth, categoryId)) == 0
        BudgetDeleteResult(yearMonth, categoryId, !unchanged)
    }

    fun deletePayeeRule(cmd: DeletePayeeRuleCommand): PayeeRuleDeleteResult {
        unchanged = db.delete("payee_rules", "ledger_id = ? AND id = ?", arrayOf(ledgerId, cmd.ruleId)) == 0
        return PayeeRuleDeleteResult(cmd.ruleId, !unchanged)
    }

    fun upsertPayeeRule(cmd: UpsertPayeeRuleCommand): PayeeRuleWriteResult = with(cmd) {
        val kind = if (direction == RuleDirection.INCOME) TxKind.INCOME else TxKind.EXPENSE
        val note = defaultNote.takeUnless { preserveExistingDefaultNote && it.isEmpty() }
        if (ruleId == null) {
            val draft = PayeeRuleUpsertDraft(payeeKeyword, categoryId, note, preserveExistingDefaultNote)
            return PayeeRuleWriteResult(checkNotNull(remember(kind, draft)))
        }
        category(categoryId, categoryType(kind))
        val keyword = LedgerV2DefaultSeed.normalizeRuleKeyword(payeeKeyword)
        validate(keyword.isNotBlank(), "规则关键词不能为空")
        val old = db.rawQuery(
            "SELECT default_note, created_at FROM payee_rules WHERE ledger_id = ? AND id = ?",
            arrayOf(ledgerId, ruleId),
        ).use {
            validate(it.moveToFirst(), "规则不存在：$ruleId")
            LedgerV2PayeeRule(ledgerId, ruleId, direction, payeeKeyword, keyword, categoryId,
                note ?: it.getString(0), it.getLong(1), now)
        }
        // 只清除目标方向的撞词行，随后原位更新。任一步失败都会随整个写事务回滚。
        db.delete("payee_rules", "ledger_id = ? AND direction = ? AND normalized_keyword = ? AND id <> ?",
            arrayOf(ledgerId, direction.code, keyword, ruleId))
        modify("payee_rules", ruleId, ContentValues().apply {
            put("direction", direction.code)
            put("payee_keyword", payeeKeyword)
            put("normalized_keyword", keyword)
            put("category_id", categoryId)
            put("default_note", old.defaultNote)
            put("updated_at", now)
        })
        PayeeRuleWriteResult(old)
    }

    fun account(id: String, includeArchived: Boolean = false): LedgerV2Account {
        validate(id.isNotBlank(), "账户编号不能为空")
        return db.rawQuery(
            """
            SELECT name, icon_name, color_value, initial_balance_cents, sort_order, is_default, created_at, updated_at, archived
            FROM accounts WHERE ledger_id = ? AND id = ?
            """,
            arrayOf(ledgerId, id),
        ).use { c ->
            validate(c.moveToFirst() && (includeArchived || c.getInt(8) == 0), "本账本中找不到有效账户：$id")
            LedgerV2Account(
                ledgerId, id, c.getString(0), c.getString(1), c.getInt(2), c.getLong(3),
                c.getInt(4), c.getInt(5) != 0, c.getInt(8) != 0, c.getLong(6), c.getLong(7),
            )
        }
    }

    private fun category(id: String, type: CategoryType) {
        val valid = db.rawQuery(
            "SELECT 1 FROM categories WHERE ledger_id = ? AND id = ? AND type = ? AND archived = 0",
            arrayOf(ledgerId, id, type.code),
        ).use { it.moveToFirst() }
        validate(id.isNotBlank() && valid, "分类不存在、已停用或方向错误：$id")
    }

    fun setBalance(cmd: SetAccountInitialBalanceCommand): AccountWriteResult {
        validate(cmd.initialBalanceCents >= 0L, "期初余额不能为负数")
        val account = account(cmd.accountId)
        db.execSQL(
            "UPDATE accounts SET initial_balance_cents = ?, updated_at = ? WHERE ledger_id = ? AND id = ?",
            arrayOf<Any>(cmd.initialBalanceCents, now, ledgerId, account.id),
        )
        return AccountWriteResult(account.copy(initialBalanceCents = cmd.initialBalanceCents, updatedAt = now))
    }

    fun saveBudget(cmd: UpsertBudgetCommand): BudgetWriteResult {
        positive(cmd.amountCents)
        validate(monthPattern.matches(cmd.yearMonth) && !cmd.yearMonth.startsWith("0000"), "预算年月无效")
        if (cmd.categoryId != LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID) {
            category(cmd.categoryId, CategoryType.EXPENSE)
        }
        val existing = db.rawQuery(
            "SELECT id FROM budgets WHERE ledger_id = ? AND year_month = ? AND category_id = ?",
            arrayOf(ledgerId, cmd.yearMonth, cmd.categoryId),
        ).use { if (it.moveToFirst()) it.getString(0) else null }
        val id = existing ?: newId(cmd.budgetId)
        if (existing == null) {
            db.execSQL(
                """
                INSERT INTO budgets (ledger_id, id, year_month, category_id, amount_cents, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                arrayOf<Any>(ledgerId, id, cmd.yearMonth, cmd.categoryId, cmd.amountCents, now),
            )
        } else {
            db.execSQL(
                "UPDATE budgets SET amount_cents = ?, updated_at = ? WHERE ledger_id = ? AND id = ?",
                arrayOf<Any>(cmd.amountCents, now, ledgerId, id),
            )
        }
        return BudgetWriteResult(LedgerV2Budget(ledgerId, id, cmd.yearMonth, cmd.categoryId, cmd.amountCents, now))
    }

    /** 用方向和归一化关键词定位旧规则，保留原编号、创建时间及未明确覆盖的备注。 */
    fun remember(kind: TxKind, draft: PayeeRuleUpsertDraft?): LedgerV2PayeeRule? {
        if (draft == null) return null
        val type = categoryType(kind)
        val direction = if (type == CategoryType.INCOME) RuleDirection.INCOME else RuleDirection.EXPENSE
        category(draft.categoryId, type)
        val keyword = LedgerV2DefaultSeed.normalizeRuleKeyword(draft.payeeKeyword)
        validate(keyword.isNotBlank(), "规则关键词不能为空")
        val existing = db.rawQuery(
            """
            SELECT id, default_note, created_at FROM payee_rules
            WHERE ledger_id = ? AND direction = ? AND normalized_keyword = ?
            """,
            arrayOf(ledgerId, direction.code, keyword),
        ).use { c ->
            if (!c.moveToFirst()) null else LedgerV2PayeeRule(
                ledgerId, c.getString(0), direction, draft.payeeKeyword, keyword, draft.categoryId,
                c.getString(1), c.getLong(2), now,
            )
        }
        val note = draft.defaultNote ?: if (draft.preserveExistingDefaultNote) existing?.defaultNote.orEmpty() else ""
        if (existing != null) {
            db.execSQL(
                """
                UPDATE payee_rules SET payee_keyword = ?, category_id = ?, default_note = ?, updated_at = ?
                WHERE ledger_id = ? AND id = ?
                """,
                arrayOf<Any>(draft.payeeKeyword, draft.categoryId, note, now, ledgerId, existing.id),
            )
            return existing.copy(defaultNote = note)
        }
        val id = newId()
        db.execSQL(
            """
            INSERT INTO payee_rules (ledger_id, id, direction, payee_keyword, normalized_keyword,
                                     category_id, default_note, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            arrayOf<Any>(ledgerId, id, direction.code, draft.payeeKeyword, keyword, draft.categoryId, note, now, now),
        )
        return LedgerV2PayeeRule(ledgerId, id, direction, draft.payeeKeyword, keyword, draft.categoryId, note, now, now)
    }

    /** 同一份可编辑字段映射用于插入和更新。关联、来源和创建时间在编辑时保持不变。 */
    private fun values(tx: LedgerV2Transaction) = ContentValues().apply {
        put("status", tx.status.code)
        put("amount_cents", tx.amountCents)
        put("occurred_at", tx.occurredAt)
        put("occurred_time_estimated", tx.occurredTimeEstimated)
        put("biz_date", tx.bizDate)
        put("platform", tx.platform)
        put("channel", tx.channel)
        put("payee", tx.payee)
        put("category_id", tx.categoryId)
        put("note", tx.note)
        put("manual_overrides", tx.manualOverrides)
        put("record_version", tx.recordVersion)
        put("updated_at", tx.updatedAt)
    }

    fun createTransaction(
        kind: TxKind,
        amount: Long,
        occurredAt: Long,
        bizDate: String?,
        txId: String?,
        status: TxStatus = TxStatus.POSTED,
        categoryId: String? = null,
        estimated: Boolean = false,
        recordedAt: Long? = null,
        platform: String = "",
        channel: String = "",
        payee: String = "",
        note: String = "",
        source: String = "manual",
        manualOverrides: String = "",
        relatedTxId: String? = null,
    ): LedgerV2Transaction {
        positive(amount)
        categoryId?.let { category(it, categoryType(kind)) }
        val tx = LedgerV2Transaction(
            ledgerId, newId(txId), kind, status, amount, occurredAt, estimated,
            date(bizDate, occurredAt), recordedAt ?: now, platform, channel, payee, categoryId, note,
            source, relatedTxId, 1L, manualOverrides, now, now,
        )
        db.insertOrThrow("transactions", null, values(tx).apply {
            put("ledger_id", ledgerId)
            put("id", tx.id)
            put("kind", kind.code)
            put("recorded_at", tx.recordedAt)
            put("source", tx.source)
            put("related_tx_id", relatedTxId)
            put("created_at", now)
        })
        return tx
    }

    fun transaction(id: String, expectedVersion: Long? = null): LedgerV2Transaction {
        val tx = db.rawQuery(
            "SELECT * FROM transactions WHERE ledger_id = ? AND id = ?",
            arrayOf(ledgerId, id),
        ).use { c ->
            validate(c.moveToFirst(), "本账本中找不到交易：$id")
            c.readTransaction()
        }
        if (expectedVersion != null && tx.recordVersion != expectedVersion) {
            throw VersionConflictException("交易版本已变化：$id")
        }
        return tx
    }

    private fun Cursor.readTransaction() = LedgerV2Transaction(
        ledgerId, text("id"),
        TxKind.fromCode(text("kind")) ?: throw LedgerValidationException("交易类型无效"),
        TxStatus.fromCode(text("status")) ?: throw LedgerValidationException("交易状态无效"),
        number("amount_cents"), number("occurred_at"), number("occurred_time_estimated") != 0L,
        text("biz_date"), number("recorded_at"), text("platform"), text("channel"), text("payee"),
        getString(getColumnIndexOrThrow("category_id")), text("note"), text("source"),
        getString(getColumnIndexOrThrow("related_tx_id")), number("record_version"),
        text("manual_overrides"), number("created_at"), number("updated_at"),
    )

    fun update(tx: LedgerV2Transaction): LedgerV2Transaction {
        val next = tx.copy(recordVersion = Math.incrementExact(tx.recordVersion), updatedAt = now)
        val rows = db.update(
            "transactions", values(next), "ledger_id = ? AND id = ? AND record_version = ?",
            arrayOf(ledgerId, tx.id, tx.recordVersion.toString()),
        )
        if (rows != 1) throw VersionConflictException("交易版本已变化：${tx.id}")
        return next
    }

    fun activeEntries(txId: String): List<LedgerV2AccountEntry> = db.rawQuery(
        """
        SELECT id, account_id, role, delta_cents, entry_at, entry_date, created_at
        FROM account_entries WHERE ledger_id = ? AND transaction_id = ? AND active = 1 ORDER BY rowid
        """,
        arrayOf(ledgerId, txId),
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val role = EntryRole.fromCode(c.getString(2)) ?: throw LedgerValidationException("分录角色无效")
                add(
                    LedgerV2AccountEntry(
                        ledgerId, c.getString(0), txId, c.getString(1), role, c.getLong(3),
                        c.getLong(4), c.getString(5), true, c.getLong(6),
                    ),
                )
            }
        }
    }

    private fun deactivate(txId: String) {
        db.execSQL(
            "UPDATE account_entries SET active = 0 WHERE ledger_id = ? AND transaction_id = ? AND active = 1",
            arrayOf(ledgerId, txId),
        )
    }

    fun primary(
        tx: LedgerV2Transaction,
        accountId: String,
        at: Long = tx.occurredAt,
        day: String = tx.bizDate,
    ): LedgerV2AccountEntry = entry(tx, accountId, EntryRole.PRIMARY, at, day)

    /** 每条分录都只使用所属交易的金额。转出、支出、手续费为负，其余为正。 */
    private fun entry(
        tx: LedgerV2Transaction,
        accountId: String,
        role: EntryRole,
        at: Long,
        day: String?,
    ): LedgerV2AccountEntry {
        account(accountId)
        val debit = when (role) {
            EntryRole.PRIMARY -> tx.kind == TxKind.EXPENSE || tx.kind == TxKind.FEE
            EntryRole.TRANSFER_OUT -> true
            EntryRole.TRANSFER_IN, EntryRole.TRANSFER_RETURN -> false
        }
        val delta = if (debit) -tx.amountCents else tx.amountCents
        val id = newId()
        val entryDate = date(day, at)
        db.execSQL(
            """
            INSERT INTO account_entries (ledger_id, id, transaction_id, account_id, role, delta_cents,
                                         entry_at, entry_date, active, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
            """,
            arrayOf<Any>(ledgerId, id, tx.id, accountId, role.code, delta, at, entryDate, now),
        )
        return LedgerV2AccountEntry(ledgerId, id, tx.id, accountId, role, delta, at, entryDate, true, now)
    }

    fun transfer(
        cmd: InitiateTransferCommand,
        toAccountId: String? = null,
        arrivedAt: Long? = null,
        arrivalDate: String? = null,
    ): TransactionWriteResult {
        if (toAccountId != null) differentAccounts(cmd.fromAccountId, toAccountId)
        val spec = cmd.feeSpec
        val principal = principal(cmd.amountCents, spec)
        val tx = createTransaction(
            TxKind.TRANSFER, principal, cmd.occurredAt, cmd.bizDate, cmd.txId,
            status = if (toAccountId == null) TxStatus.IN_TRANSIT else TxStatus.POSTED,
            estimated = cmd.occurredTimeEstimated, recordedAt = cmd.recordedAt,
            platform = cmd.platform, channel = cmd.channel, payee = cmd.payee, note = cmd.note, source = cmd.source,
        )
        val out = entry(tx, cmd.fromAccountId, EntryRole.TRANSFER_OUT, tx.occurredAt, tx.bizDate)
        val incomingDate = arrivalDate ?: if (arrivedAt == null) tx.bizDate else null
        val incoming = toAccountId?.let {
            entry(tx, it, EntryRole.TRANSFER_IN, arrivedAt ?: tx.occurredAt, incomingDate)
        }
        val fee = spec?.let {
            val feeDate = it.feeDate ?: if (it.feeAt == null) tx.bizDate else null
            createTransaction(
                TxKind.FEE, it.feeCents, it.feeAt ?: tx.occurredAt, feeDate, it.feeTxId,
                categoryId = it.categoryId, estimated = it.feeAt == null && tx.occurredTimeEstimated,
                recordedAt = tx.recordedAt, platform = tx.platform, channel = tx.channel,
                payee = tx.payee, note = it.note, source = tx.source, relatedTxId = tx.id,
            )
        }
        return TransactionWriteResult(
            tx, listOfNotNull(out, incoming), fee, fee?.let { primary(it, cmd.fromAccountId) },
        )
    }

    /** 到账和退回互斥。只有仍恰好保留一条等额转出的在途交易才能结算。 */
    fun finishTransfer(
        id: String,
        version: Long,
        toAccountId: String?,
        at: Long,
        day: String?,
    ): TransactionWriteResult {
        val tx = transaction(id, version)
        validate(tx.kind == TxKind.TRANSFER && tx.status == TxStatus.IN_TRANSIT, "仅在途转账允许到账或退回")
        val out = activeEntries(id).singleOrNull()
            ?: throw LedgerValidationException("转账缺少唯一转出分录或已经结算")
        validate(out.role == EntryRole.TRANSFER_OUT && out.deltaCents == -tx.amountCents, "转出分录与本金不符")
        val incoming = if (toAccountId == null) {
            entry(tx, out.accountId, EntryRole.TRANSFER_RETURN, at, day)
        } else {
            differentAccounts(out.accountId, toAccountId)
            entry(tx, toAccountId, EntryRole.TRANSFER_IN, at, day)
        }
        val status = if (toAccountId == null) TxStatus.RETURNED else TxStatus.POSTED
        return TransactionWriteResult(update(tx.copy(status = status)), listOf(out, incoming))
    }

    /** 逐笔精确累加，在编辑退款时跳过待替换的旧金额。 */
    private fun refunded(originalId: String, excludeId: String? = null): Long {
        val exclude = if (excludeId == null) "" else " AND id != ?"
        val args = listOfNotNull(ledgerId, originalId, excludeId).toTypedArray()
        return db.rawQuery(
            """
            SELECT amount_cents FROM transactions
            WHERE ledger_id = ? AND related_tx_id = ? AND kind = 'refund' AND status != 'voided'
            """ + exclude,
            args,
        ).use { c ->
            var sum = 0L
            while (c.moveToNext()) sum = addCents(sum, c.getLong(0))
            sum
        }
    }

    fun checkRefund(originalId: String, amount: Long, excludeId: String? = null) {
        positive(amount)
        val original = transaction(originalId)
        validate(original.kind == TxKind.EXPENSE || original.kind == TxKind.FEE, "退款只允许关联支出或手续费")
        validate(original.status == TxStatus.POSTED || original.status == TxStatus.PENDING_ACCOUNT, "退款原单无效")
        val total = addCents(refunded(originalId, excludeId), amount)
        validate(total <= original.amountCents, "累计退款超过原单金额")
    }

    fun edit(cmd: EditTransactionCommand): TransactionWriteResult {
        val old = transaction(cmd.transactionId, cmd.expectedRecordVersion)
        validate(old.status != TxStatus.VOIDED, "不能编辑已撤销交易")
        validate(old.kind != TxKind.TRANSFER, "不能单边修改转账")
        val edited = old.copy(
            amountCents = cmd.amountCents.orOriginal(old.amountCents),
            occurredAt = cmd.occurredAt.orOriginal(old.occurredAt),
            occurredTimeEstimated = cmd.occurredTimeEstimated.orOriginal(old.occurredTimeEstimated),
            bizDate = cmd.bizDate.orOriginal(old.bizDate),
            categoryId = cmd.categoryId.orOriginal(old.categoryId),
            platform = cmd.platform.orOriginal(old.platform),
            channel = cmd.channel.orOriginal(old.channel),
            payee = cmd.payee.orOriginal(old.payee),
            note = cmd.note.orOriginal(old.note),
            manualOverrides = cmd.manualOverrides.orOriginal(old.manualOverrides),
        )
        positive(edited.amountCents)
        validateDate(edited.bizDate)
        edited.categoryId?.let { category(it, categoryType(edited.kind)) }
        when (edited.kind) {
            TxKind.EXPENSE, TxKind.FEE ->
                validate(edited.amountCents >= refunded(old.id), "原单金额不能低于累计有效退款")
            TxKind.REFUND -> checkRefund(
                old.relatedTxId ?: throw LedgerValidationException("退款缺少原单"), edited.amountCents, old.id,
            )
            else -> Unit
        }
        val entries = editEntries(old, edited, cmd.accountId)
        return TransactionWriteResult(update(edited), entries, upsertedRule = remember(edited.kind, cmd.rememberRule))
    }

    private fun editEntries(
        old: LedgerV2Transaction,
        edited: LedgerV2Transaction,
        accountPatch: FieldPatch<String>,
    ): List<LedgerV2AccountEntry> {
        if (old.status == TxStatus.PENDING_ACCOUNT) {
            validate(accountPatch == FieldPatch.Unchanged, "待核支出请使用补账户操作")
            return emptyList()
        }
        validate(old.status == TxStatus.POSTED, "交易状态不允许编辑")
        val original = activeEntries(old.id).singleOrNull()?.takeIf { it.role == EntryRole.PRIMARY }
            ?: throw LedgerValidationException("已入账交易缺少唯一主分录")
        val account = accountPatch.orOriginal(original.accountId)
        // 按交易修改前后的值判断是否留审计记录，即使新日期恰好等于另行核实的扣款日。
        if (edited.amountCents == old.amountCents && account == original.accountId &&
            edited.occurredAt == old.occurredAt && edited.bizDate == old.bizDate
        ) {
            return listOf(original)
        }
        // 补账户时可能单独核实过扣款时间。仅改金额或账户时不能抹掉这份信息。
        val at = if (edited.occurredAt == old.occurredAt) original.entryAt else edited.occurredAt
        val day = if (edited.bizDate == old.bizDate) original.entryDate else edited.bizDate
        deactivate(old.id)
        return listOf(primary(edited, account, at, day))
    }

    fun void(cmd: VoidTransactionCommand): TransactionWriteResult {
        val tx = transaction(cmd.transactionId, cmd.expectedRecordVersion)
        validate(tx.status != TxStatus.VOIDED, "交易已经撤销")
        if (tx.kind == TxKind.EXPENSE || tx.kind == TxKind.FEE) {
            validate(refunded(tx.id) == 0L, "请先撤销关联退款")
        }
        if (tx.kind == TxKind.TRANSFER) {
            val fees = db.rawQuery(
                """
                SELECT * FROM transactions
                WHERE ledger_id = ? AND related_tx_id = ? AND kind = 'fee' AND status != 'voided'
                """,
                arrayOf(ledgerId, tx.id),
            ).use { c -> buildList { while (c.moveToNext()) add(c.readTransaction()) } }
            validate(fees.isEmpty() || cmd.voidLinkedFees, "请确认同时撤销关联手续费")
            validate(fees.all { refunded(it.id) == 0L }, "请先撤销手续费的关联退款")
            fees.forEach { voidOne(it) }
        }
        return TransactionWriteResult(voidOne(tx), emptyList())
    }

    private fun voidOne(tx: LedgerV2Transaction): LedgerV2Transaction {
        deactivate(tx.id)
        db.execSQL(
            """
            UPDATE source_links SET disposition = 'voided', updated_at = ?
            WHERE ledger_id = ? AND transaction_id = ? AND disposition = 'active'
            """,
            arrayOf<Any>(now, ledgerId, tx.id),
        )
        // 撤销后不再需要补账户，立即清理临时线索，保留核对状态与版本。
        db.execSQL(
            """
            UPDATE review_items SET status = 'superseded', clue_json = '',
                record_version = record_version + 1, updated_at = ?, resolved_at = ?
            WHERE ledger_id = ? AND primary_tx_id = ? AND kind = 'missing_account' AND status = 'open'
            """,
            arrayOf<Any>(now, now, ledgerId, tx.id),
        )
        return update(tx.copy(status = TxStatus.VOIDED))
    }

    /** 显式业务日可以与时间戳不同。缺省时按账本时区换算，拒绝未知时区静默回落到 GMT。 */
    private fun date(explicit: String?, at: Long): String {
        if (explicit != null) {
            validateDate(explicit)
            return explicit
        }
        val zone = TimeZone.getTimeZone(meta.timezoneId)
        validate(zone.id != "GMT" || meta.timezoneId in TimeZone.getAvailableIDs(), "账本时区无效")
        val calendar = GregorianCalendar(zone, Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            timeInMillis = at
        }
        val year = calendar.get(Calendar.YEAR)
        validate(calendar.get(Calendar.ERA) == GregorianCalendar.AD && year in 1..9999, "时间超出支持范围")
        return String.format(
            Locale.ROOT, "%04d-%02d-%02d", year, calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
        )
    }
}

private val monthPattern = Regex("[0-9]{4}-(0[1-9]|1[0-2])")
private val datePattern = Regex("[0-9]{4}-(0[1-9]|1[0-2])-[0-9]{2}")

/** 严格使用公历闰年规则，不允许自动把二月三十日滚动到三月。 */
private fun validateDate(day: String) {
    validate(datePattern.matches(day), "日期格式无效：$day")
    val year = day.substring(0, 4).toInt()
    val lastDay = when (day.substring(5, 7).toInt()) {
        2 -> if (year % 400 == 0 || (year % 4 == 0 && year % 100 != 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }
    validate(year != 0 && day.substring(8).toInt() in 1..lastDay, "日期不存在：$day")
}

/** 总扣款含费时先拆本金，避免在总扣款上重复扣费。另扣时也检查总额可用 Long 表示。 */
private fun principal(amount: Long, fee: TransferFeeSpec?): Long {
    positive(amount)
    if (fee == null) return amount
    positive(fee.feeCents)
    return when (fee.mode) {
        TransferFeeMode.INCLUDED_IN_TOTAL -> {
            validate(amount > fee.feeCents, "总扣款必须大于手续费")
            amount - fee.feeCents
        }
        TransferFeeMode.EXTRA_FEE -> {
            addCents(amount, fee.feeCents)
            amount
        }
    }
}

private fun addCents(left: Long, right: Long): Long = try {
    Math.addExact(left, right)
} catch (e: ArithmeticException) {
    throw LedgerValidationException("金额相加超出范围", e)
}

private fun categoryType(kind: TxKind): CategoryType = when (kind) {
    TxKind.EXPENSE, TxKind.FEE -> CategoryType.EXPENSE
    TxKind.INCOME -> CategoryType.INCOME
    TxKind.TRANSFER, TxKind.REFUND -> throw LedgerValidationException("转账和退款不单独设置收支分类或规则")
}

private fun differentAccounts(from: String, to: String) = validate(from != to, "转出和转入账户不能相同")

private fun positive(cents: Long) = validate(cents > 0L, "金额必须大于零")

private fun validate(condition: Boolean, message: String) {
    if (!condition) throw LedgerValidationException(message)
}

private fun newId(id: String? = null): String {
    if (id == null) return UUID.randomUUID().toString()
    validate(id.isNotBlank(), "编号不能为空白")
    return id
}

private fun <T> FieldPatch<T>.orOriginal(original: T): T = when (this) {
    FieldPatch.Unchanged -> original
    is FieldPatch.Set -> value
}

private fun Cursor.text(column: String): String = getString(getColumnIndexOrThrow(column))
private fun Cursor.number(column: String): Long = getLong(getColumnIndexOrThrow(column))
