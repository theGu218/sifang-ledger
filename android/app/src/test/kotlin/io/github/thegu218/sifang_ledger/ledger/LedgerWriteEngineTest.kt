package io.github.thegu218.sifang_ledger.ledger

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.GenerationMismatchException
import io.github.thegu218.sifang_ledger.storage.IdempotencyConflictException
import io.github.thegu218.sifang_ledger.storage.LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_BANK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_OTHER
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_LIVING
import io.github.thegu218.sifang_ledger.storage.LedgerV2WriteOutcome
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import io.github.thegu218.sifang_ledger.storage.VersionConflictException
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/** 用独立文件验证实际落库结果，余额只取期初值和有效分录。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerWriteEngineTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val file get() = File(folder.root, "ledger.db")
    private lateinit var store: LedgerV2Database
    private lateinit var engine: LedgerWriteEngine
    private val db: SQLiteDatabase get() = store.writableDatabase()
    private val revision get() = store.getLedgerMeta("a")!!.revision

    // 上海当地 00:15，UTC 仍是前一天，可检出按错误时区截日的实现。
    private val march5 = 1_772_640_900_000L
    private val march6 = 1_772_727_300_000L
    private val march28 = 1_774_628_100_000L
    private val april2 = 1_775_060_100_000L
    private val fee = TransferFeeSpec(10L, categoryId = CAT_EXP_OTHER, note = "提现手续费", feeTxId = "fee")
    private val withdrawal = InitiateTransferCommand(ACC_WECHAT, 10_000L, march5, txId = "transfer", feeSpec = fee)
    private val purchase = RecordExpenseCommand(10_000L, ACC_BANK, CAT_EXP_FOOD, march28, txId = "original")
    private val refund = RecordRefundCommand("original", 3_000L, ACC_BANK, april2, txId = "refund")

    @Before
    fun openLedger() {
        store = LedgerV2Database(file)
        store.initializeActiveLedger("a", nowMs = 1L)
        engine = LedgerWriteEngine(store)
    }

    @After
    fun closeLedger() = store.close()

    private fun ctx(id: String) = OperationContext("a", 1L, id, "hash-$id")

    private fun invalid(block: () -> Unit) {
        assertThrows(LedgerValidationException::class.java) { block() }
    }

    private fun stale(block: () -> Unit) {
        assertThrows(VersionConflictException::class.java) { block() }
    }

    private fun scalar(sql: String, vararg args: String): Long = db.rawQuery(sql, args).use {
        assertTrue(sql, it.moveToFirst())
        it.getLong(0)
    }

    private fun text(sql: String, vararg args: String): String? = db.rawQuery(sql, args).use {
        assertTrue(sql, it.moveToFirst())
        it.getString(0)
    }

    private fun count(table: String, condition: String = "1") = scalar("SELECT COUNT(*) FROM $table WHERE $condition")

    private fun resultId(operationId: String) =
        text("SELECT result_tx_id FROM operation_receipts WHERE operation_id = ?", operationId)

    private fun balance(account: String, through: String = "9999-12-31") = scalar(
        """
        SELECT initial_balance_cents + COALESCE((
            SELECT SUM(delta_cents) FROM account_entries
            WHERE ledger_id = accounts.ledger_id AND account_id = accounts.id AND active = 1 AND entry_date <= ?
        ), 0) FROM accounts WHERE ledger_id = 'a' AND id = ?
        """,
        through, account,
    )

    private fun seedBalances() {
        engine.setAccountInitialBalance(ctx("wechat"), SetAccountInitialBalanceCommand(ACC_WECHAT, 20_000L))
        engine.setAccountInitialBalance(ctx("bank"), SetAccountInitialBalanceCommand(ACC_BANK, 50_000L))
    }

    @Test
    fun expenseIncomeAndRulesReplayOriginalSnapshotAndRejectConflicts() {
        val cmd = purchase.copy(
            occurredTimeEstimated = true, recordedAt = april2, platform = "微信", channel = "银行卡",
            payee = "A 店", note = "午餐\n\"原样\"", source = "capture", manualOverrides = "[\"note\"]",
            rememberRule = PayeeRuleUpsertDraft("  A   店 ", CAT_EXP_FOOD, "默认备注"),
        )
        val first = engine.recordExpense(ctx("buy"), cmd)
        assertFalse(first.replayed)
        assertEquals(1L, first.revision)
        assertEquals("original", resultId("buy"))
        assertEquals(TxKind.EXPENSE, first.data.transaction.kind)
        assertEquals("2026-03-28", first.data.transaction.bizDate)
        assertEquals("capture", text("SELECT source FROM transactions WHERE id = 'original'"))
        assertEquals(-10_000L, first.data.entries.single().deltaCents)
        assertEquals(EntryRole.PRIMARY, first.data.entries.single().role)
        val rule = first.data.upsertedRule!!
        assertEquals("a 店", rule.normalizedKeyword)
        assertEquals(RuleDirection.EXPENSE, rule.direction)
        assertEquals("默认备注", rule.defaultNote)
        val income = RecordIncomeCommand(
            500L, ACC_BANK, CAT_INC_LIVING, march28,
            rememberRule = PayeeRuleUpsertDraft("a 店", CAT_INC_LIVING),
        )
        val received = engine.recordIncome(ctx("in"), income)
        assertEquals(500L, received.data.entries.single().deltaCents)
        assertEquals(RuleDirection.INCOME, received.data.upsertedRule!!.direction)
        assertEquals(received.copy(replayed = true), engine.recordIncome(ctx("in"), income))
        val edit = EditTransactionCommand(
            "original", 1L, categoryId = FieldPatch.Set(null), note = FieldPatch.Set("已修改"),
            rememberRule = PayeeRuleUpsertDraft("a 店", CAT_EXP_OTHER),
        )
        val changed = engine.editTransaction(ctx("change"), edit)
        assertEquals("capture", changed.data.transaction.source)
        assertNull(changed.data.transaction.categoryId)
        assertEquals(first.data.entries, changed.data.entries)
        val updated = changed.data.upsertedRule!!
        assertEquals(rule.id, updated.id)
        assertEquals(rule.createdAt, updated.createdAt)
        assertEquals("默认备注", updated.defaultNote)
        assertEquals(CAT_EXP_OTHER, updated.categoryId)
        assertEquals(changed.copy(replayed = true), engine.editTransaction(ctx("change"), edit))
        val cleared = engine.editTransaction(
            ctx("clear"), edit.copy(
                expectedRecordVersion = 2L,
                rememberRule = PayeeRuleUpsertDraft("A 店", CAT_EXP_OTHER, preserveExistingDefaultNote = false),
            ),
        )
        assertEquals("", cleared.data.upsertedRule!!.defaultNote)
        assertEquals("", text("SELECT default_note FROM payee_rules WHERE direction = 'expense'"))
        assertEquals(2L, count("payee_rules"))
        assertEquals(first.copy(replayed = true), engine.recordExpense(ctx("buy"), cmd))
        assertThrows(IdempotencyConflictException::class.java) {
            engine.recordExpense(ctx("buy").copy(payloadHash = "changed"), cmd.copy(amountCents = 501L))
        }
        assertThrows(GenerationMismatchException::class.java) {
            engine.recordExpense(ctx("buy").copy(expectedGeneration = 0L), cmd)
        }
        assertEquals(-9_500L, balance(ACC_BANK))
        assertEquals(2L, count("transactions"))
        assertEquals(2L, count("account_entries"))
        assertEquals(4L, count("operation_receipts"))
        assertEquals(4L, revision)
    }

    @Test
    fun balancesAndBudgetsKeepStableIdsAndReplayExactly() {
        val initial = SetAccountInitialBalanceCommand(ACC_BANK, 9_007_199_254_740_993L)
        val saved = engine.setAccountInitialBalance(ctx("initial"), initial)
        assertEquals(initial.initialBalanceCents, balance(ACC_BANK))
        assertNull(resultId("initial"))
        engine.setAccountInitialBalance(ctx("reset"), initial.copy(initialBalanceCents = 0L))
        assertEquals(saved.copy(replayed = true), engine.setAccountInitialBalance(ctx("initial"), initial))
        assertEquals(0L, balance(ACC_BANK))
        val cmd = UpsertBudgetCommand("2026-03", TOTAL_BUDGET_CATEGORY_ID, 50_000L, "total")
        val budget = engine.upsertBudget(ctx("total"), cmd)
        val updated = engine.upsertBudget(ctx("update"), cmd.copy(amountCents = 60_000L, budgetId = null))
        assertTrue(updated.data.budget.isTotalBudget)
        assertEquals("total", updated.data.budget.id)
        assertEquals(budget.copy(replayed = true), engine.upsertBudget(ctx("total"), cmd))
        assertNull(resultId("total"))
        assertEquals(60_000L, scalar("SELECT amount_cents FROM budgets WHERE id = 'total'"))
        engine.upsertBudget(ctx("food"), cmd.copy(categoryId = CAT_EXP_FOOD, budgetId = null))
        assertEquals(2L, count("budgets"))
        listOf("2026-00", "2026-13", "2026-3", "2026-03-01", "0000-01").forEach {
            invalid { engine.upsertBudget(ctx("bad"), cmd.copy(yearMonth = it)) }
        }
        invalid { engine.upsertBudget(ctx("bad"), cmd.copy(categoryId = CAT_INC_LIVING)) }
        invalid { engine.upsertBudget(ctx("bad"), cmd.copy(amountCents = 0L)) }
        invalid { engine.setAccountInitialBalance(ctx("bad"), initial.copy(initialBalanceCents = -1L)) }
        assertEquals(5L, revision)
        assertEquals(0L, count("transactions"))
        assertEquals(0L, count("account_entries"))
    }

    @Test
    fun rejectsInvalidDatesAmountsAccountsAndDirectionsAndUsesLedgerTimeZone() {
        listOf("2026-02-30", "2026-13-01", "2026-04-31", "2026-2-01", "1900-02-29", "2024-02-00").forEach {
            invalid { engine.recordExpense(ctx("bad"), purchase.copy(bizDate = it)) }
        }
        invalid { engine.recordExpense(ctx("bad"), purchase.copy(amountCents = 0L)) }
        invalid { engine.recordExpense(ctx("bad"), purchase.copy(categoryId = CAT_INC_LIVING)) }
        invalid { engine.recordExpense(ctx("bad"), purchase.copy(accountId = "missing")) }
        invalid { engine.recordIncome(ctx("bad"), RecordIncomeCommand(1L, ACC_BANK, CAT_EXP_FOOD, march5)) }
        invalid { engine.recordIncome(ctx("bad"), RecordIncomeCommand(1L, " ", null, march5)) }
        invalid {
            engine.recordExpense(ctx("bad"), purchase.copy(rememberRule = PayeeRuleUpsertDraft("x", CAT_INC_LIVING)))
        }
        assertEmptyLedger()
        val leap = engine.recordExpense(ctx("valid"), purchase.copy(bizDate = "2000-02-29"))
        assertEquals("2000-02-29", leap.data.entries.single().entryDate)
        store.createStagingLedger("b", timezoneId = "UTC", seedDefaults = true)
        store.switchActiveLedger("b", 1L)
        assertThrows(GenerationMismatchException::class.java) { engine.recordExpense(ctx("valid"), purchase) }
        val fresh = OperationContext("b", 2L, "fresh", "fresh")
        invalid { engine.recordRefund(fresh, refund) }
        val utc = engine.recordExpense(fresh, purchase)
        assertEquals("2026-03-27", utc.data.transaction.bizDate)
        assertEquals("b", utc.data.entries.single().ledgerId)
        assertEquals(1L, utc.revision)
    }

    @Test
    fun transferApplicationIsReplayableWithoutChangingRevisionOrBalances() {
        seedBalances()
        val cmd = TransferApplicationCommand(ACC_WECHAT, null, 10_000L, march5, "申请未扣款")
        val first = engine.recordTransferApplication(ctx("apply"), cmd)
        assertFalse(first.replayed)
        assertEquals(2L, first.revision)
        assertEquals(first.copy(replayed = true), engine.recordTransferApplication(ctx("apply"), cmd))
        assertEquals("no_op", text("SELECT status FROM operation_receipts WHERE operation_id = 'apply'"))
        assertNull(resultId("apply"))
        invalid { engine.recordTransferApplication(ctx("bad"), cmd.copy(requestedAmountCents = 0L)) }
        invalid { engine.recordTransferApplication(ctx("bad"), cmd.copy(toAccountId = ACC_WECHAT)) }
        invalid { engine.recordTransferApplication(ctx("bad"), cmd.copy(fromAccountId = "missing")) }
        invalid { engine.recordTransferApplication(ctx("bad"), cmd.copy(toAccountId = "missing")) }
        assertEquals(2L, revision)
        assertEquals(3L, count("operation_receipts"))
        assertEquals(0L, count("transactions"))
        assertEquals(0L, count("account_entries"))
        assertEquals(20_000L, balance(ACC_WECHAT))
        assertEquals(50_000L, balance(ACC_BANK))
    }

    @Test
    fun extraFeeAndDelayedArrivalSettleOnlyOnceAndKeepSnapshots() {
        seedBalances()
        val start = engine.initiateTransfer(ctx("start"), withdrawal)
        assertEquals(TxStatus.IN_TRANSIT, start.data.transaction.status)
        assertEquals(-10_000L, start.data.entries.single().deltaCents)
        assertEquals(EntryRole.TRANSFER_OUT, start.data.entries.single().role)
        val linkedFee = start.data.linkedFee!!
        assertEquals(TxKind.FEE, linkedFee.kind)
        assertEquals("transfer", linkedFee.relatedTxId)
        assertEquals(-10L, start.data.linkedFeeEntry!!.deltaCents)
        assertEquals("transfer", resultId("start"))
        assertEquals(9_990L, balance(ACC_WECHAT))
        assertEquals(50_000L, balance(ACC_BANK))
        val arrival = CompleteTransferCommand("transfer", 1L, ACC_BANK, march6)
        invalid { engine.completeTransfer(ctx("bad"), arrival.copy(toAccountId = ACC_WECHAT)) }
        invalid { engine.completeTransfer(ctx("bad"), arrival.copy(arrivalDate = "2026-02-29")) }
        stale { engine.completeTransfer(ctx("bad"), arrival.copy(expectedRecordVersion = 2L)) }
        val done = engine.completeTransfer(ctx("done"), arrival)
        assertEquals(TxStatus.POSTED, done.data.transaction.status)
        assertEquals(2L, done.data.transaction.recordVersion)
        assertEquals(listOf(EntryRole.TRANSFER_OUT, EntryRole.TRANSFER_IN), done.data.entries.map { it.role })
        assertEquals(10_000L, done.data.entries.last().deltaCents)
        assertEquals("2026-03-06", done.data.entries.last().entryDate)
        assertEquals(start.copy(replayed = true), engine.initiateTransfer(ctx("start"), withdrawal))
        assertEquals(done.copy(replayed = true), engine.completeTransfer(ctx("done"), arrival))
        stale { engine.completeTransfer(ctx("again"), arrival) }
        invalid { engine.completeTransfer(ctx("again"), arrival.copy(expectedRecordVersion = 2L)) }
        invalid { engine.returnTransfer(ctx("again"), ReturnTransferCommand("transfer", 2L, march28)) }
        assertEquals(9_990L, balance(ACC_WECHAT))
        assertEquals(50_000L, balance(ACC_BANK, "2026-03-05"))
        assertEquals(60_000L, balance(ACC_BANK))
        assertEquals(10L, scalar("SELECT SUM(amount_cents) FROM transactions WHERE kind IN ('expense','fee')"))
        assertEquals(4L, revision)
    }

    @Test
    fun failureAfterDebitReturnsPrincipalOnActualDayAndRetainsFee() {
        seedBalances()
        val start = engine.initiateTransfer(ctx("start"), withdrawal)
        val cmd = ReturnTransferCommand("transfer", 1L, april2)
        stale { engine.returnTransfer(ctx("bad"), cmd.copy(expectedRecordVersion = 0L)) }
        val result = engine.returnTransfer(ctx("back"), cmd)
        assertEquals(result.copy(replayed = true), engine.returnTransfer(ctx("back"), cmd))
        assertEquals(TxStatus.RETURNED, result.data.transaction.status)
        assertEquals(2L, result.data.transaction.recordVersion)
        assertEquals(start.data.entries.single(), result.data.entries.first())
        val returned = result.data.entries.last()
        assertEquals(EntryRole.TRANSFER_RETURN, returned.role)
        assertEquals(ACC_WECHAT, returned.accountId)
        assertEquals(10_000L, returned.deltaCents)
        assertEquals(april2, returned.entryAt)
        assertEquals("2026-04-02", returned.entryDate)
        assertEquals(9_990L, balance(ACC_WECHAT, "2026-03-31"))
        assertEquals(19_990L, balance(ACC_WECHAT))
        assertEquals(0L, count("transactions", "kind = 'income'"))
        assertEquals(1L, count("transactions", "kind = 'fee' AND status = 'posted'"))
        invalid { engine.completeTransfer(ctx("late"), CompleteTransferCommand("transfer", 2L, ACC_BANK, april2)) }
        invalid { engine.returnTransfer(ctx("late"), cmd.copy(expectedRecordVersion = 2L)) }
    }

    @Test
    fun totalIncludesFeeAndIndependentFeeMustReferenceValidTransfer() {
        seedBalances()
        val cmd = RecordCompletedTransferCommand(
            ACC_WECHAT, ACC_BANK, 10_000L, march5, arrivedAt = march6, txId = "transfer",
            feeSpec = fee.copy(mode = TransferFeeMode.INCLUDED_IN_TOTAL, feeAt = march6),
        )
        invalid { engine.recordCompletedTransfer(ctx("bad"), cmd.copy(amountCents = 10L)) }
        invalid { engine.recordCompletedTransfer(ctx("bad"), cmd.copy(toAccountId = ACC_WECHAT)) }
        invalid { engine.initiateTransfer(ctx("bad"), withdrawal.copy(feeSpec = fee.copy(feeCents = 0L))) }
        invalid { engine.initiateTransfer(ctx("bad"), withdrawal.copy(amountCents = Long.MAX_VALUE)) }
        val done = engine.recordCompletedTransfer(ctx("done"), cmd)
        assertEquals(done.copy(replayed = true), engine.recordCompletedTransfer(ctx("done"), cmd))
        assertEquals(9_990L, done.data.transaction.amountCents)
        assertEquals(TxStatus.POSTED, done.data.transaction.status)
        assertEquals(listOf(-9_990L, 9_990L), done.data.entries.map { it.deltaCents })
        assertEquals("2026-03-06", done.data.linkedFeeEntry!!.entryDate)
        assertEquals(10_000L, balance(ACC_WECHAT))
        assertEquals(59_990L, balance(ACC_BANK))
        val extra = RecordTransferFeeCommand("transfer", ACC_BANK, 5L, april2, txId = "later")
        invalid { engine.recordTransferFee(ctx("bad"), extra.copy(transferTxId = "fee")) }
        invalid { engine.recordTransferFee(ctx("bad"), extra.copy(transferTxId = "missing")) }
        val result = engine.recordTransferFee(ctx("later"), extra)
        assertEquals("later", resultId("later"))
        assertEquals("transfer", result.data.transaction.relatedTxId)
        assertEquals(TxKind.FEE, result.data.transaction.kind)
        assertEquals(-5L, result.data.entries.single().deltaCents)
        assertEquals(59_985L, balance(ACC_BANK))
        assertEquals(result.copy(replayed = true), engine.recordTransferFee(ctx("later"), extra))
        // 显式指定 bizDate 且未单独给到账/手续费时刻时，两边分录与关联手续费统一继承该业务日。
        val customDate = RecordCompletedTransferCommand(
            ACC_WECHAT, ACC_BANK, 1_000L, march5, bizDate = "2026-03-04", source = "import",
            txId = "custom-day", feeSpec = TransferFeeSpec(10L, feeTxId = "custom-day-fee"),
        )
        val inherited = engine.recordCompletedTransfer(ctx("custom-day"), customDate)
        assertEquals("2026-03-04", inherited.data.transaction.bizDate)
        assertEquals("import", text("SELECT source FROM transactions WHERE id = 'custom-day'"))
        assertEquals("import", text("SELECT source FROM transactions WHERE id = 'custom-day-fee'"))
        assertEquals(listOf("2026-03-04", "2026-03-04"), inherited.data.entries.map { it.entryDate })
        assertEquals("2026-03-04", inherited.data.linkedFee!!.bizDate)
        assertEquals("2026-03-04", inherited.data.linkedFeeEntry!!.entryDate)
    }

    @Test
    fun pendingExpenseCanBeAssignedOnlyOnceAndUsesOriginalDate() {
        val pending = engine.recordExpense(ctx("pending"), purchase.copy(amountCents = 2_000L, accountId = null))
        assertEquals(TxStatus.PENDING_ACCOUNT, pending.data.transaction.status)
        assertTrue(pending.data.entries.isEmpty())
        assertEquals(0L, count("account_entries"))
        val assign = AssignAccountCommand("original", 1L, ACC_BANK)
        invalid { engine.assignAccountToPendingExpense(ctx("bad"), assign.copy(entryDate = "2026-06-31")) }
        val result = engine.assignAccountToPendingExpense(ctx("assign"), assign)
        assertEquals(TxStatus.POSTED, result.data.transaction.status)
        assertEquals(2L, result.data.transaction.recordVersion)
        val entry = result.data.entries.single()
        assertEquals(EntryRole.PRIMARY, entry.role)
        assertEquals(-2_000L, entry.deltaCents)
        assertEquals(march28, entry.entryAt)
        assertEquals("2026-03-28", entry.entryDate)
        assertEquals(result.copy(replayed = true), engine.assignAccountToPendingExpense(ctx("assign"), assign))
        stale { engine.assignAccountToPendingExpense(ctx("again"), assign) }
        invalid { engine.assignAccountToPendingExpense(ctx("again"), assign.copy(expectedRecordVersion = 2L)) }
        assertEquals(1L, count("account_entries"))
        assertEquals(-2_000L, balance(ACC_BANK))
        assertEquals(2L, revision)
    }

    @Test
    fun pendingEditsCreateNoEntriesAndExplicitDebitDatesSurviveAmountChanges() {
        engine.recordExpense(ctx("pending"), purchase.copy(accountId = null))
        val edit = EditTransactionCommand("original", 1L, amountCents = FieldPatch.Set(400L))
        invalid { engine.editTransaction(ctx("bad"), edit.copy(accountId = FieldPatch.Set(ACC_BANK))) }
        assertTrue(engine.editTransaction(ctx("edit"), edit).data.entries.isEmpty())
        assertEquals(0L, count("account_entries"))
        val assign = AssignAccountCommand("original", 2L, ACC_BANK, april2, "2026-04-02")
        engine.assignAccountToPendingExpense(ctx("assign"), assign)
        val amount = engine.editTransaction(
            ctx("amount"), edit.copy(expectedRecordVersion = 3L, amountCents = FieldPatch.Set(300L)),
        ).data.entries.single()
        assertEquals(april2, amount.entryAt)
        assertEquals("2026-04-02", amount.entryDate)
        val corrected = engine.editTransaction(
            ctx("date"), EditTransactionCommand("original", 4L, bizDate = FieldPatch.Set("2026-04-02")),
        ).data.entries.single()
        assertNotEquals(amount.id, corrected.id)
        assertEquals(2L, count("account_entries", "active = 0"))
        assertEquals(0L, balance(ACC_BANK, "2026-03-31"))
        assertEquals(-300L, balance(ACC_BANK))
    }

    @Test
    fun t01ThroughT03PreserveMarchClosingBalanceAndAprilRefundDate() {
        seedBalances()
        engine.initiateTransfer(ctx("start"), withdrawal)
        engine.completeTransfer(ctx("done"), CompleteTransferCommand("transfer", 1L, ACC_BANK, march6))
        val food = RecordExpenseCommand(2_000L, null, CAT_EXP_FOOD, march6, txId = "food")
        engine.recordExpense(ctx("food"), food)
        assertEquals(60_000L, balance(ACC_BANK))
        engine.assignAccountToPendingExpense(ctx("assign"), AssignAccountCommand("food", 1L, ACC_BANK))
        assertEquals(58_000L, balance(ACC_BANK))
        engine.recordExpense(ctx("purchase"), purchase)
        val result = engine.recordRefund(ctx("refund"), refund)
        val tx = result.data.transaction
        assertEquals(TxKind.REFUND, tx.kind)
        assertEquals("original", tx.relatedTxId)
        assertEquals(april2, tx.occurredAt)
        assertEquals("2026-04-02", tx.bizDate)
        val entry = result.data.entries.single()
        assertEquals(3_000L, entry.deltaCents)
        assertEquals(ACC_BANK, entry.accountId)
        assertEquals(april2, entry.entryAt)
        assertEquals("2026-04-02", entry.entryDate)
        assertEquals("2026-04-02", text("SELECT entry_date FROM account_entries WHERE transaction_id = 'refund'"))
        assertEquals("original", text("SELECT related_tx_id FROM transactions WHERE id = 'refund'"))
        assertEquals(57_990L, balance(ACC_WECHAT, "2026-03-31") + balance(ACC_BANK, "2026-03-31"))
        assertEquals(60_990L, balance(ACC_WECHAT) + balance(ACC_BANK))
        assertEquals(0L, count("transactions", "kind = 'income'"))
        assertEquals(
            9_010L,
            scalar(
                """
                SELECT SUM(t.amount_cents - COALESCE((
                    SELECT SUM(r.amount_cents) FROM transactions r
                    WHERE r.ledger_id = t.ledger_id AND r.related_tx_id = t.id
                    AND r.kind = 'refund' AND r.status != 'voided'
                ), 0)) FROM transactions t
                WHERE t.kind IN ('expense','fee') AND t.status != 'voided' AND t.biz_date LIKE '2026-03-%'
                """,
            ),
        )
    }

    @Test
    fun partialRefundsRespectLimitOnCreateEditAndVoid() {
        engine.recordExpense(ctx("buy"), purchase)
        val first = engine.recordRefund(ctx("r1"), refund)
        assertEquals(first.copy(replayed = true), engine.recordRefund(ctx("r1"), refund))
        assertEquals(1L, count("transactions", "kind = 'refund'"))
        val second = refund.copy(amountCents = 7_000L, txId = "r2")
        engine.recordRefund(ctx("r2"), second)
        invalid { engine.recordRefund(ctx("extra"), refund.copy(amountCents = 1L, txId = "extra")) }
        assertEquals(2L, count("transactions", "kind = 'refund'"))
        assertEquals(0L, balance(ACC_BANK))
        invalid { engine.voidTransaction(ctx("void"), VoidTransactionCommand("original", 1L)) }
        val edit = EditTransactionCommand("original", 1L, amountCents = FieldPatch.Set(9_999L))
        invalid { engine.editTransaction(ctx("bad"), edit) }
        val changeRefund = EditTransactionCommand("refund", 1L, amountCents = FieldPatch.Set(3_001L))
        invalid { engine.editTransaction(ctx("bad"), changeRefund) }
        assertEquals(3L, revision)
        val moved = EditTransactionCommand("original", 1L, bizDate = FieldPatch.Set("2026-02-28"))
        assertEquals("2026-02-28", engine.editTransaction(ctx("move"), moved).data.transaction.bizDate)
        assertEquals(2L, count("transactions", "kind = 'refund' AND related_tx_id = 'original'"))
        val reduced = changeRefund.copy(amountCents = FieldPatch.Set(2_999L))
        assertEquals(2_999L, engine.editTransaction(ctx("reduce"), reduced).data.entries.single().deltaCents)
        engine.voidTransaction(ctx("void-r1"), VoidTransactionCommand("refund", 2L))
        engine.recordRefund(ctx("r3"), refund.copy(txId = "r3"))
        assertEquals(0L, balance(ACC_BANK))
        engine.voidTransaction(ctx("void-r2"), VoidTransactionCommand("r2", 1L))
        engine.voidTransaction(ctx("void-r3"), VoidTransactionCommand("r3", 1L))
        engine.voidTransaction(ctx("void"), VoidTransactionCommand("original", 2L))
        assertEquals(0L, count("account_entries", "active = 1"))
        invalid { engine.recordRefund(ctx("late"), refund.copy(txId = "late")) }
    }

    @Test
    fun refundsAlsoSupportPendingExpensesAndRejectOverflowAndWrongOrigins() {
        engine.recordExpense(ctx("buy"), purchase.copy(amountCents = Long.MAX_VALUE, accountId = null))
        val full = refund.copy(amountCents = Long.MAX_VALUE)
        val first = engine.recordRefund(ctx("r1"), full)
        assertEquals(first.copy(replayed = true), engine.recordRefund(ctx("r1"), full))
        invalid { engine.recordRefund(ctx("extra"), refund.copy(amountCents = 1L, txId = "extra")) }
        engine.recordIncome(ctx("in"), RecordIncomeCommand(10_000L, ACC_WECHAT, null, march5, txId = "income"))
        engine.initiateTransfer(ctx("start"), withdrawal)
        listOf("income", "transfer", "refund", "missing").forEach {
            invalid { engine.recordRefund(ctx("bad"), refund.copy(originalTxId = it, txId = "bad")) }
        }
        assertEquals(1L, count("transactions", "kind = 'refund'"))
        assertEquals(Long.MAX_VALUE, balance(ACC_BANK))
    }

    @Test
    fun roommateRepaymentIsIndependentIncomeAndAllowanceWithdrawalAddsNoIncome() {
        engine.recordExpense(ctx("meal"), purchase.copy(amountCents = 6_000L, note = "饭钱"))
        engine.recordIncome(ctx("roommate"), RecordIncomeCommand(4_000L, ACC_BANK, null, march28, payee = "室友"))
        assertEquals(6_000L, scalar("SELECT amount_cents FROM transactions WHERE kind = 'expense'"))
        assertEquals(4_000L, scalar("SELECT amount_cents FROM transactions WHERE kind = 'income'"))
        assertEquals(0L, count("transactions", "related_tx_id IS NOT NULL"))
        assertEquals(-2_000L, balance(ACC_BANK))
        val allowance = RecordIncomeCommand(150_000L, ACC_WECHAT, CAT_INC_LIVING, april2)
        engine.recordIncome(ctx("living"), allowance)
        engine.recordCompletedTransfer(ctx("out"), RecordCompletedTransferCommand(ACC_WECHAT, ACC_BANK, 100_000L, april2))
        assertEquals(1L, count("transactions", "kind = 'income' AND biz_date = '2026-04-02'"))
        assertEquals(150_000L, scalar("SELECT amount_cents FROM transactions WHERE kind = 'income' AND biz_date LIKE '2026-04-%'"))
        assertEquals(50_000L, balance(ACC_WECHAT))
        assertEquals(98_000L, balance(ACC_BANK))
    }

    @Test
    fun editingAndVoidingAreVersionedAndPreserveAuditHistory() {
        val first = engine.recordExpense(ctx("buy"), purchase)
        val edit = EditTransactionCommand(
            "original", 1L, amountCents = FieldPatch.Set(600L), accountId = FieldPatch.Set(ACC_WECHAT),
            occurredAt = FieldPatch.Set(april2), occurredTimeEstimated = FieldPatch.Set(true),
            bizDate = FieldPatch.Set("2026-04-02"), categoryId = FieldPatch.Set(CAT_EXP_OTHER),
            platform = FieldPatch.Set("微信"), channel = FieldPatch.Set("零钱"), payee = FieldPatch.Set("小店"),
            note = FieldPatch.Set("改错"), manualOverrides = FieldPatch.Set("[\"amount\"]"),
        )
        val edited = engine.editTransaction(ctx("edit"), edit)
        val tx = edited.data.transaction
        assertEquals(2L, tx.recordVersion)
        assertEquals(CAT_EXP_OTHER, tx.categoryId)
        assertEquals("改错", tx.note)
        assertTrue(tx.occurredTimeEstimated)
        assertEquals("小店", tx.payee)
        assertEquals("微信", tx.platform)
        assertEquals("零钱", tx.channel)
        assertEquals("[\"amount\"]", tx.manualOverrides)
        val newEntry = edited.data.entries.single()
        assertNotEquals(first.data.entries.single().id, newEntry.id)
        assertEquals(-600L, newEntry.deltaCents)
        assertEquals(april2, newEntry.entryAt)
        assertEquals("2026-04-02", newEntry.entryDate)
        assertEquals(1L, count("account_entries", "active = 0 AND delta_cents = -10000"))
        assertEquals(1L, count("account_entries", "active = 1"))
        assertEquals(0L, balance(ACC_BANK))
        assertEquals(-600L, balance(ACC_WECHAT))
        stale { engine.editTransaction(ctx("again"), edit) }
        stale { engine.voidTransaction(ctx("stale"), VoidTransactionCommand("original", 1L)) }
        val cmd = VoidTransactionCommand("original", 2L)
        val voided = engine.voidTransaction(ctx("void"), cmd)
        assertEquals(TxStatus.VOIDED, voided.data.transaction.status)
        assertEquals(3L, voided.data.transaction.recordVersion)
        assertEquals(voided.copy(replayed = true), engine.voidTransaction(ctx("void"), cmd))
        assertEquals(edited.copy(replayed = true), engine.editTransaction(ctx("edit"), edit))
        assertEquals(2L, count("account_entries", "active = 0"))
        assertEquals(0L, balance(ACC_WECHAT))
        invalid { engine.editTransaction(ctx("late"), edit.copy(expectedRecordVersion = 3L)) }
        assertEquals(3L, revision)
    }

    @Test
    fun linkedFeesAreVoidedTogetherOnlyAfterAllFeeRefundsAreVoided() {
        engine.initiateTransfer(ctx("start"), withdrawal)
        val later = RecordTransferFeeCommand("transfer", ACC_WECHAT, 20L, march6, txId = "later")
        engine.recordTransferFee(ctx("extra"), later)
        invalid { engine.editTransaction(ctx("edit"), EditTransactionCommand("transfer", 1L)) }
        val cmd = VoidTransactionCommand("transfer", 1L)
        invalid { engine.voidTransaction(ctx("bad"), cmd) }
        engine.recordRefund(ctx("refund"), refund.copy(originalTxId = "later", amountCents = 7L))
        val cascade = cmd.copy(voidLinkedFees = true)
        invalid { engine.voidTransaction(ctx("bad"), cascade) }
        invalid { engine.voidTransaction(ctx("bad"), VoidTransactionCommand("later", 1L)) }
        invalid { engine.editTransaction(ctx("bad"), EditTransactionCommand("later", 1L, FieldPatch.Set(6L))) }
        assertEquals(0L, count("transactions", "status = 'voided'"))
        assertEquals(4L, count("account_entries", "active = 1"))
        engine.voidTransaction(ctx("unrefund"), VoidTransactionCommand("refund", 1L))
        val voided = engine.voidTransaction(ctx("void"), cascade)
        assertEquals(voided.copy(replayed = true), engine.voidTransaction(ctx("void"), cascade))
        assertEquals(4L, count("transactions", "status = 'voided' AND record_version = 2"))
        assertEquals(0L, count("account_entries", "active = 1"))
        assertEquals(0L, balance(ACC_WECHAT))
        assertEquals(5L, revision)
        invalid { engine.recordTransferFee(ctx("late"), later.copy(txId = "late")) }
    }

    private fun assertEmptyLedger() {
        for (table in listOf("transactions", "account_entries", "payee_rules", "operation_receipts")) {
            assertEquals(table, 0L, count(table))
        }
        assertEquals(0L, revision)
        assertEquals(0L, balance(ACC_BANK))
        assertEquals(0L, balance(ACC_WECHAT))
    }

    /** 触发器仅装在本用例的临时文件中。移除故障后用原操作编号重试。 */
    private fun failInsertThenRetry(
        table: String,
        condition: String,
        write: () -> LedgerV2WriteOutcome<TransactionWriteResult>,
    ) {
        db.execSQL(
            """
            CREATE TRIGGER inject_failure BEFORE INSERT ON $table WHEN $condition
            BEGIN SELECT RAISE(ABORT, 'injected_failure'); END
            """,
        )
        val error = assertThrows(SQLiteException::class.java) { write() }
        assertTrue(error.toString(), error.message.orEmpty().contains("injected_failure"))
        assertEmptyLedger()
        db.execSQL("DROP TRIGGER inject_failure")
        val success = write()
        assertFalse(success.replayed)
        assertEquals(1L, success.revision)
        assertEquals(success.copy(replayed = true), write())
        assertEquals(1L, count("operation_receipts"))
        assertEquals(1L, revision)
    }

    @Test
    fun transferInFailureRollsBackBothSidesAndAllowsRetry() {
        val cmd = RecordCompletedTransferCommand(ACC_WECHAT, ACC_BANK, 10_000L, march5, feeSpec = fee)
        failInsertThenRetry("account_entries", "NEW.role = 'transfer_in'") {
            engine.recordCompletedTransfer(ctx("both"), cmd)
        }
        assertEquals(2L, count("transactions"))
        assertEquals(1L, count("transactions", "kind = 'fee'"))
        assertEquals(3L, count("account_entries"))
        assertEquals(-10_010L, balance(ACC_WECHAT))
        assertEquals(10_000L, balance(ACC_BANK))
    }

    @Test
    fun feeFailureRollsBackTransferAndOutgoingEntry() {
        failInsertThenRetry("transactions", "NEW.kind = 'fee'") {
            engine.initiateTransfer(ctx("start"), withdrawal)
        }
        assertEquals(2L, count("transactions"))
        assertEquals(2L, count("account_entries"))
    }

    @Test
    fun ruleFailureRollsBackExpenseEntryAndReceipt() {
        val cmd = purchase.copy(rememberRule = PayeeRuleUpsertDraft("外卖", CAT_EXP_FOOD))
        failInsertThenRetry("payee_rules", "1") { engine.recordExpense(ctx("buy"), cmd) }
        assertEquals(1L, count("transactions"))
        assertEquals(1L, count("account_entries"))
        assertEquals(1L, count("payee_rules"))
    }

    /** 让八个线程一起提交同一请求，检查每个调用者拿到的业务快照。 */
    private fun concurrentWrite(
        write: () -> LedgerV2WriteOutcome<TransactionWriteResult>,
    ): LedgerV2WriteOutcome<TransactionWriteResult> {
        val pool = Executors.newFixedThreadPool(8)
        val barrier = CyclicBarrier(8)
        try {
            val futures = List(8) {
                pool.submit<LedgerV2WriteOutcome<TransactionWriteResult>> {
                    barrier.await(10, TimeUnit.SECONDS)
                    write()
                }
            }
            val results = futures.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(1, results.count { !it.replayed })
            assertEquals(7, results.count { it.replayed })
            val first = results.single { !it.replayed }
            results.forEach { assertEquals(first.copy(replayed = it.replayed), it) }
            return first
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
    }

    @Test
    fun concurrentExpenseAndRefundSurviveReopenWithOriginalReceipts() {
        val expense = concurrentWrite { engine.recordExpense(ctx("buy"), purchase.copy(txId = null)) }
        assertEquals(1L, count("transactions", "kind = 'expense'"))
        assertEquals(1L, count("account_entries"))
        assertEquals(1L, revision)
        val cmd = refund.copy(originalTxId = expense.data.transaction.id, txId = null)
        val returned = concurrentWrite { engine.recordRefund(ctx("refund"), cmd) }
        assertEquals(1L, count("transactions", "kind = 'refund'"))
        assertEquals(2L, count("account_entries"))
        assertEquals(2L, count("operation_receipts"))
        assertEquals(2L, revision)
        store.close()
        assertTrue(file.isFile)
        store = LedgerV2Database(file)
        engine = LedgerWriteEngine(store)
        assertEquals(2L, count("transactions"))
        assertEquals(2L, count("account_entries", "active = 1"))
        assertEquals(2L, count("operation_receipts"))
        assertEquals(expense.data.transaction.id, resultId("buy"))
        assertEquals(returned.data.transaction.id, resultId("refund"))
        assertEquals(expense.copy(replayed = true), engine.recordExpense(ctx("buy"), purchase.copy(txId = null)))
        assertEquals(returned.copy(replayed = true), engine.recordRefund(ctx("refund"), cmd))
        assertEquals(2L, revision)
        assertEquals(-7_000L, balance(ACC_BANK))
        assertEquals(listOf("ok"), store.runIntegrityCheck())
        assertTrue(store.runForeignKeyCheck().isEmpty())
    }
}
