package io.github.thegu218.sifang_ledger.ledger

import android.database.sqlite.SQLiteException
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_ALIPAY
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_BANK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_CAMPUS
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_CASH
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.VersionConflictException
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

/** 专项验证原始行解析、选中行复检、整批回滚与回执重放。每个用例独享一个临时账本。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class BillImportEngineTest {
    @Rule @JvmField val folder = TemporaryFolder()
    private lateinit var database: LedgerV2Database
    private lateinit var imports: BillImportEngine
    private val db get() = database.writableDatabase()
    private val revision get() = database.getLedgerMeta("a")!!.revision

    // 东京 2026-03-01 09:00:00 即 UTC 当日零点，刻意避开默认的上海时区。
    private val at = 1_772_323_200_000L

    @Before
    fun openLedger() {
        database = LedgerV2Database(File(folder.root, "bills.db"))
        database.initializeActiveLedger("a", timezoneId = "Asia/Tokyo", nowMs = 1L)
        imports = BillImportEngine(database)
    }

    @After
    fun closeLedger() = database.close()

    private fun ctx(id: String) = OperationContext("a", 1L, id, "hash-$id")

    private fun row(index: Int, amount: String = "8.00") = RawBillRowInput(
        rowIndex = index, rawTime = "2026-03-01 09:00:00", rawDirection = "支出", rawAmount = amount,
        rawPayee = "一食堂", rawPaymentMethod = "零钱", rawOrderId = "000$index", rawStatus = "支付成功",
    )

    private fun bill(vararg rows: RawBillRowInput) =
        StageBillImportCommand(BillPlatformKind.WECHAT, "账单.csv", "file-1", rows.toList())

    private fun stage(vararg rows: RawBillRowInput) =
        imports.stageAndPreviewImport(ctx("stage"), bill(*rows)).data

    private fun StagedImportBatchPreview.command(vararg overrides: ImportRowOverride) =
        ConfirmImportBatchCommand(batchId, previewRevision, overrides.toList())

    private fun count(table: String, where: String = "1"): Int =
        db.rawQuery("SELECT COUNT(*) FROM $table WHERE $where", null).use {
            assertTrue(it.moveToFirst())
            it.getInt(0)
        }

    private fun manual(id: String, offsetMs: Long) {
        LedgerWriteEngine(database).recordExpense(
            ctx(id), RecordExpenseCommand(800L, ACC_BANK, occurredAt = at + offsetMs, txId = id),
        )
    }

    @Test
    fun rawAmountsAndTimesUseExactCentsAndStrictLedgerCalendar() {
        val preview = stage(
            row(0, "¥1,234.56").copy(rawTime = "2026-03-01 09:00:05"),
            row(1, "￥0.10").copy(rawTime = "2026/3/1 9:01"),
            row(2, "-20.00").copy(rawTime = "2026-03-01"),
            row(3, "0"), row(4, "金额未知"), row(5).copy(rawTime = "2026-02-30"),
            row(6, "+0.29元").copy(amountCents = 0L),
            row(7, "未知").copy(amountCents = 7L, rawTime = "未知", occurredAtMs = at),
        )
        val rows = preview.rows
        assertEquals(
            listOf(123_456L, 10L, 2_000L, null, null, 800L, 29L, 7L),
            rows.map { it.clue.amountCents },
        )
        assertEquals(at + 5_000L, rows[0].clue.occurredAt!!)
        assertEquals(at + 60_000L, rows[1].clue.occurredAt!!)
        assertNull(rows[5].clue.occurredAt)
        assertEquals(at, rows[7].clue.occurredAt!!)
        for (r in rows) {
            val expected = if (r.rowIndex in 3..5) ImportRowCategory.AMBIGUOUS else ImportRowCategory.NEW_EXPENSE
            assertEquals("行号 ${r.rowIndex}", expected, r.category)
        }
        assertEquals(125_502L, preview.expectedNetExpenseDeltaCents)
        assertEquals(preview, imports.getStagedBatchPreview(preview.batchId).data)
    }

    @Test
    fun accountSuggestionsRequireRecognizedMethodsAndActiveAccounts() {
        val methods = listOf("储蓄卡(1234)", "零钱", "余额宝", "校园卡", "现金", "/", "未知方式")
        val rows = methods.mapIndexed { index, method -> row(index).copy(rawPaymentMethod = method) }
        assertEquals(
            listOf(ACC_BANK, ACC_WECHAT, ACC_ALIPAY, ACC_CAMPUS, ACC_CASH, null, null),
            stage(*rows.toTypedArray()).rows.map { it.suggestedAccountId },
        )
        db.execSQL("UPDATE accounts SET archived = 1 WHERE id = ?", arrayOf<Any>(ACC_BANK))
        val archived = imports.stageAndPreviewImport(ctx("archived"), bill(rows.first())).data
        assertNull(archived.rows.single().suggestedAccountId)
    }

    @Test
    fun sameOrderWithinBatchIsPostedOnceAndDuplicateOnlyBatchDoesNotAdvanceRevision() {
        val first = row(0).copy(rawOrderId = " 00042 ")
        val preview = stage(first, first.copy(rowIndex = 1, rawOrderId = "00042"))
        assertEquals("00042", preview.rows.first().clue.externalBusinessId)
        assertEquals(ImportRowCategory.NEW_EXPENSE, preview.rows.first().category)
        assertEquals(ImportRowCategory.DUPLICATE_EXACT, preview.rows.last().category)
        assertFalse(preview.rows.last().defaultSelected)
        assertEquals(800L, preview.expectedNetExpenseDeltaCents)
        val result = imports.confirmImportBatch(ctx("confirm"), preview.command()).data
        assertEquals(1, result.postedTxIds.size)
        assertEquals(1, result.skippedCount)

        val duplicate = imports.stageAndPreviewImport(ctx("repeat"), bill(first)).data
        val noOp = imports.confirmImportBatch(ctx("skip"), duplicate.command())
        assertEquals(ImportCommitStatus.COMMITTED, noOp.data.status)
        assertEquals(1, noOp.data.skippedCount)
        assertEquals(1L, noOp.revision)
        assertEquals(1, count("transactions"))
        assertEquals(0, count("import_rows"))
    }

    @Test
    fun unrelatedRevisionChangeRequiresConfirmationOnlyUnderStrictPolicy() {
        val preview = stage(row(0))
        manual("outside", 300_001L)
        val strict = preview.command().copy(allowCommitWhenUnrelatedRevisionChanged = false)
        val refused = imports.confirmImportBatch(ctx("strict"), strict)
        assertEquals(ImportCommitStatus.REVALIDATION_REQUIRED, refused.data.status)
        assertTrue(refused.data.drifts.isEmpty())
        assertEquals(1L, refused.data.currentRevision)
        assertEquals(1L, refused.revision)
        assertEquals(preview, imports.getStagedBatchPreview(preview.batchId).data)
        val allowed = imports.confirmImportBatch(ctx("allow"), strict.copy(allowCommitWhenUnrelatedRevisionChanged = true))
        assertEquals(ImportCommitStatus.COMMITTED, allowed.data.status)
        assertEquals(1, allowed.data.postedTxIds.size)
        assertEquals(2L, allowed.revision)
    }

    @Test
    fun newCandidateAtFiveMinutesBlocksBothPoliciesBeforeAnyRowIsPosted() {
        val preview = stage(row(0, "9"), row(1))
        manual("boundary", -300_000L)
        for (allow in listOf(true, false)) {
            val cmd = preview.command().copy(allowCommitWhenUnrelatedRevisionChanged = allow)
            val result = imports.confirmImportBatch(ctx("drift-$allow"), cmd).data
            assertEquals(ImportCommitStatus.REVALIDATION_REQUIRED, result.status)
            val drift = result.drifts.single()
            assertEquals(1, drift.rowIndex)
            assertEquals(ImportRowCategory.NEW_EXPENSE, drift.previewCategory)
            assertEquals(ImportRowCategory.SUSPECTED_DUPLICATE, drift.currentCategory)
            assertEquals(preview, imports.getStagedBatchPreview(preview.batchId).data)
            assertEquals(1L, revision)
            assertEquals(1, count("transactions"))
            assertEquals(0, count("review_items"))
        }
    }

    @Test
    fun candidateSetDriftRequiresReviewEvenWhenCategoryStaysTheSame() {
        manual("first", 0L)
        val preview = stage(row(0).copy(rawOrderId = "/"))
        assertEquals(listOf("first"), preview.rows.single().candidateTxIds)
        assertEquals(0L, preview.expectedNetExpenseDeltaCents)
        manual("second", 1L)
        val result = imports.confirmImportBatch(ctx("drift"), preview.command()).data
        assertEquals(ImportCommitStatus.REVALIDATION_REQUIRED, result.status)
        val drift = result.drifts.single()
        assertEquals(ImportRowCategory.SUSPECTED_DUPLICATE, drift.previewCategory)
        assertEquals(drift.previewCategory, drift.currentCategory)
        assertEquals(0, count("review_items"))
    }

    @Test
    fun deselectingOriginalPaymentInvalidatesRefundEvenWithoutRevisionChange() {
        val preview = stage(
            row(0).copy(rawOrderId = "001"),
            row(1, "2").copy(rawDirection = "收入", relatedOrderId = " 001 "),
        )
        assertEquals(ImportRowCategory.REFUND_MATCHED, preview.rows.last().category)
        val cmd = preview.command(ImportRowOverride(0, selected = false))
        val result = imports.confirmImportBatch(ctx("skip-original"), cmd).data
        assertEquals(ImportCommitStatus.REVALIDATION_REQUIRED, result.status)
        assertEquals(ImportRowCategory.REFUND_UNMATCHED, result.drifts.single().currentCategory)
        assertEquals(0L, revision)
        assertEquals(preview, imports.getStagedBatchPreview(preview.batchId).data)
    }

    @Test
    fun failedRuleRollsBackPriorRowsAndAllowsRetryWithSameOperationId() {
        // 让前两行分别产生交易与待核项，最后一行写私人规则时再触发失败。
        val preview = stage(
            row(0), row(1, "1").copy(rawStatus = "退款成功", rawDirection = "收入", relatedOrderId = "other"),
            row(2, "12").copy(rawPayee = "小馆"),
        )
        val cmd = preview.command(
            ImportRowOverride(
                2, accountId = FieldPatch.Set(ACC_BANK), categoryId = FieldPatch.Set(CAT_EXP_FOOD),
                note = FieldPatch.Set("晚饭"), rememberRule = true,
            ),
        )
        db.execSQL(
            """
            CREATE TRIGGER fail_rule BEFORE INSERT ON payee_rules
            BEGIN SELECT RAISE(ABORT, 'rule_failed'); END
            """,
        )
        val failure = assertThrows(SQLiteException::class.java) { imports.confirmImportBatch(ctx("save"), cmd) }
        assertTrue(failure.message.orEmpty().contains("rule_failed"))
        for (table in listOf("transactions", "account_entries", "source_links", "review_items", "payee_rules")) {
            assertEquals(table, 0, count(table))
        }
        assertEquals(0, count("operation_receipts", "operation_id = 'save'"))
        assertEquals(0L, revision)
        assertEquals(1, count("import_batches", "status = 'staged'"))
        assertEquals(3, count("import_rows"))
        assertEquals(preview, imports.getStagedBatchPreview(preview.batchId).data)

        db.execSQL("DROP TRIGGER fail_rule")
        val retry = imports.confirmImportBatch(ctx("save"), cmd)
        assertFalse(retry.replayed)
        assertEquals(ImportCommitStatus.COMMITTED, retry.data.status)
        assertEquals(1L, retry.revision)
        assertEquals(2, retry.data.postedTxIds.size)
        assertEquals(1, retry.data.queuedReviewIds.size)
        assertEquals(1, retry.data.savedRuleCount)
        assertEquals(1, count("payee_rules", "direction = 'expense' AND category_id = '$CAT_EXP_FOOD'"))
        assertEquals(1, count("account_entries", "account_id = '$ACC_BANK' AND delta_cents = -1200"))
        val tx = LedgerQueryEngine(database).queryExpenseDetailsByIds(retry.data.postedTxIds)
            .data.single { it.transaction.payee == "小馆" }.transaction
        assertEquals(CAT_EXP_FOOD, tx.categoryId)
        assertTrue("category" in tx.lockedFields())
        assertEquals("晚饭", tx.note)
        assertEquals(1, count("import_batches", "status = 'committed'"))
        assertEquals(0, count("import_rows"))
    }

    @Test
    fun replayReturnsOriginalSnapshotsAndClosedBatchesRejectOtherActions() {
        val withdrawal = row(0, "100").copy(rawDirection = "不计收支", rawProduct = "零钱提现", rawRemark = "服务费¥0.10")
        val cmd = bill(withdrawal)
        val staged = imports.stageAndPreviewImport(ctx("stage"), cmd)
        assertEquals(10L, staged.data.rows.single().feeCents!!)
        assertEquals(10L, staged.data.expectedNetExpenseDeltaCents)
        val save = staged.data.command()
        val committed = imports.confirmImportBatch(ctx("save"), save)
        assertEquals(2, committed.data.postedTxIds.size)
        assertEquals(1, count("transactions", "kind = 'fee' AND amount_cents = 10 AND related_tx_id IS NOT NULL"))
        assertThrows(LedgerValidationException::class.java) {
            imports.cancelImportBatch(ctx("late-cancel"), staged.data.batchId)
        }

        val other = bill(withdrawal.copy(rawOrderId = "other", rawRemark = "手续费0.10元"), row(1))
        val pending = imports.stageAndPreviewImport(ctx("other"), other.copy(fileFingerprint = "file-2")).data
        assertEquals(10L, pending.rows.first().feeCents!!)
        val canceled = imports.cancelImportBatch(ctx("cancel"), pending.batchId)
        assertEquals(2, canceled.data.deletedStagedRows)
        assertEquals(committed.revision, canceled.revision)
        assertThrows(LedgerValidationException::class.java) {
            imports.confirmImportBatch(ctx("late-save"), pending.command())
        }

        // 暂存已清空，再推进修订号，确保重放返回原快照及原修订号。
        manual("later", 0L)
        assertEquals(staged.copy(replayed = true), imports.stageAndPreviewImport(ctx("stage"), cmd))
        assertEquals(committed.copy(replayed = true), imports.confirmImportBatch(ctx("save"), save))
        assertEquals(canceled.copy(replayed = true), imports.cancelImportBatch(ctx("cancel"), pending.batchId))
        assertEquals(2L, revision)
        assertEquals(3, count("transactions"))
        assertEquals(0, count("import_rows"))
    }

    @Test
    fun invalidRowsOverridesAndWrongPreviewVersionLeaveBatchUntouched() {
        val cmd = bill(row(0))
        val invalid = listOf(
            cmd.copy(fileName = " "), cmd.copy(fileFingerprint = ""), bill(row(-1)), bill(row(0), row(0)),
        )
        for ((index, bad) in invalid.withIndex()) {
            assertThrows(LedgerValidationException::class.java) { imports.stageAndPreviewImport(ctx("bad-$index"), bad) }
        }
        assertEquals(0, count("import_batches"))
        val preview = stage(row(0))
        assertThrows(VersionConflictException::class.java) {
            imports.confirmImportBatch(ctx("wrong-version"), preview.command().copy(expectedPreviewRevision = 1L))
        }
        val edit = ImportRowOverride(0, selected = false)
        assertThrows(LedgerValidationException::class.java) {
            imports.confirmImportBatch(ctx("repeated"), preview.command(edit, edit))
        }
        assertThrows(LedgerValidationException::class.java) {
            imports.confirmImportBatch(ctx("unknown"), preview.command(edit.copy(rowIndex = 1)))
        }
        assertEquals(preview, imports.getStagedBatchPreview(preview.batchId).data)
        assertEquals(1, count("operation_receipts"))
        assertEquals(0L, revision)
    }
}
