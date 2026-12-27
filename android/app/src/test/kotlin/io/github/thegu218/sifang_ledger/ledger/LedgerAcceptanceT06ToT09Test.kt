package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_ALIPAY
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_BANK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_TRANSPORT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_INC_TRANSFER
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import java.io.File
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * T06–T09 账单导入端到端独立验收夹具（一分钱不能差）。
 *
 * 覆盖：T06 预演不动账 + 同一笔/是两笔 + 同文件重导精确去重、
 * T07 食堂双单号三种到达顺序排列不变性与跨平台同单号、
 * T08 提交前变盘复检（M2）+ 撤销不复活 + 取消预演零副作用、
 * T09 手记/导入/后台采集统一分类与私人规则方向隔离、
 * R01/R02 退款/提现/手续费/无效行混合批次 + 关库重开完整性。
 *
 * [BillImportEngine] 由下一棒实现，本文件只按约定的 4 个公开签名调用：
 * stageAndPreviewImport / getStagedBatchPreview / confirmImportBatch / cancelImportBatch。
 * 金额一律为 Long 型分；单号按字符串原值比对（含前导零）；
 * 兼容 minSdk 24，全程不使用 java.time；不断言引擎中文提示文案字面量。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerAcceptanceT06ToT09Test {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    /** 一套引擎绑定一个独立临时库文件；多库排列用例各自独享一份。 */
    private class Fixture(val file: File, val database: LedgerV2Database, val ledgerId: String) {
        val writer = LedgerWriteEngine(database)
        val queries = LedgerQueryEngine(database)
        val ingestion = LedgerIngestionEngine(database)
        val review = LedgerReviewEngine(database)
        val imports = BillImportEngine(database)

        fun ctx(id: String) = OperationContext(ledgerId, 1L, id, "hash-$id")
        fun close() = database.close()
    }

    private lateinit var fx: Fixture

    @Before
    fun openLedger() {
        // 每个用例独享一个临时库文件；默认时区 Asia/Shanghai，初始代际为 1。
        fx = newFixture("acceptance-t06-t09.db")
    }

    @After
    fun closeLedger() = fx.close()

    private fun newFixture(name: String, ledgerId: String = "a"): Fixture {
        val file = File(tempFolder.root, name)
        val database = LedgerV2Database(file)
        database.initializeActiveLedger(ledgerId, nowMs = 1L)
        return Fixture(file, database, ledgerId)
    }

    private fun ctx(id: String) = fx.ctx(id)

    /** 上海本地时间 -> UTC 毫秒。严格公历，兼容 minSdk 24，不使用 java.time。 */
    private fun shanghaiMs(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("Asia/Shanghai"), Locale.ROOT)
        calendar.gregorianChange = Date(Long.MIN_VALUE)
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, second)
        return calendar.timeInMillis
    }

    /** UTC 毫秒 -> 上海本地时间文案，供账单行 rawTime 与 occurredAtMs 保持一致。 */
    private fun shanghaiRawTime(at: Long): String {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("Asia/Shanghai"), Locale.ROOT)
        calendar.gregorianChange = Date(Long.MIN_VALUE)
        calendar.timeInMillis = at
        return String.format(
            Locale.ROOT, "%04d-%02d-%02d %02d:%02d:%02d",
            calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
            calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND),
        )
    }

    /** 分 -> 平台金额文案（如 2000 -> "20.00"）。 */
    private fun centsText(cents: Long): String = String.format(Locale.ROOT, "%d.%02d", cents / 100, cents % 100)

    /** 构造一行原始账单：解析值与原文案同时给出，单号默认空（无单号行）。 */
    private fun billRow(
        rowIndex: Int,
        at: Long,
        cents: Long,
        payee: String,
        direction: String = "支出",
        orderId: String = "",
        method: String = "零钱",
        status: String = "支付成功",
        relatedOrderId: String = "",
        fee: Long? = null,
    ): RawBillRowInput = RawBillRowInput(
        rowIndex = rowIndex,
        rawTime = shanghaiRawTime(at),
        occurredAtMs = at,
        rawDirection = direction,
        rawAmount = centsText(cents),
        amountCents = cents,
        rawPayee = payee,
        rawStatus = status,
        rawPaymentMethod = method,
        rawOrderId = orderId,
        relatedOrderId = relatedOrderId,
        feeAmountCents = fee,
    )

    /** 预演一个新批次：必须首次执行且处于暂存态。 */
    private fun stage(
        f: Fixture,
        opId: String,
        platform: BillPlatformKind,
        fingerprint: String,
        rows: List<RawBillRowInput>,
    ): StagedImportBatchPreview {
        val outcome = f.imports.stageAndPreviewImport(
            f.ctx(opId),
            StageBillImportCommand(
                platform = platform, fileName = "$fingerprint.csv", fileFingerprint = fingerprint, rows = rows,
            ),
        )
        assertFalse(outcome.replayed)
        assertEquals(ImportBatchStatus.STAGED, outcome.data.status)
        return outcome.data
    }

    /** 按预演修订号确认提交：必须首次执行。 */
    private fun confirm(
        f: Fixture,
        opId: String,
        preview: StagedImportBatchPreview,
        overrides: List<ImportRowOverride> = emptyList(),
    ): ImportCommitResult {
        val outcome = f.imports.confirmImportBatch(
            f.ctx(opId),
            ConfirmImportBatchCommand(
                batchId = preview.batchId, expectedPreviewRevision = preview.previewRevision, overrides = overrides,
            ),
        )
        assertFalse(outcome.replayed)
        return outcome.data
    }

    /** 确认时显式指定某行的入账账户，避免依赖支付方式推断。 */
    private fun accountOverride(rowIndex: Int, accountId: String) =
        ImportRowOverride(rowIndex, accountId = FieldPatch.Set(accountId))

    private fun month(f: Fixture = fx) = f.queries.queryMonthlySummary("2026-03").data
    private fun overview(f: Fixture = fx, asOf: String = "2026-03-31") = f.queries.queryAccountOverview(asOf).data
    private fun openItems(f: Fixture = fx) = f.review.listReviewItems().data
    private fun revision(f: Fixture = fx) = f.database.getLedgerMeta(f.ledgerId)!!.revision

    private fun balanceOf(overview: AccountOverview, accountId: String): Long =
        overview.accounts.single { it.account.id == accountId }.balanceCents

    private fun count(f: Fixture = fx, table: String, where: String = "1"): Int =
        f.database.writableDatabase().rawQuery("SELECT COUNT(*) FROM $table WHERE $where", null).use { c ->
            assertTrue(c.moveToFirst())
            c.getInt(0)
        }

    private fun scalarText(sql: String, f: Fixture = fx): String? =
        f.database.writableDatabase().rawQuery(sql, null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    /** 收集 3 月每笔支出名下非空单号原值（前导零必须原样保留）。 */
    private fun orderNumbers(f: Fixture): List<String> = month(f).expenseDetails.flatMap { detail ->
        f.review.listSourceLinksForTransaction(detail.transaction.id).data
            .filter { it.externalBusinessId.isNotEmpty() }
            .map { it.externalBusinessId }
    }.sorted()

    /** T07 三种到达顺序的共同终态：1600 分、2 笔、两个单号原值、无遗留待核。 */
    private fun assertCanteenFinal(f: Fixture) {
        assertEquals(1_600L, month(f).netExpenseCents)
        assertEquals(2, month(f).expenseCount)
        assertTrue(openItems(f).isEmpty())
        assertEquals(listOf("000801", "000802"), orderNumbers(f))
    }

    /**
     * 验收 1（T06）：预演不动正式账本；「同一笔」合并补账户后同文件重导精确去重；
     * 「是两笔」在独立账本另立一笔，合计 4000 分、2 笔交易。
     */
    @Test
    fun t06BillImportPreviewAndReimportWithSameAndSeparateBranches() {
        // ---- 分支 A：选「同一笔」+ 同文件重导 ----
        // 步骤 1：手记支出 2000 分，无单号、待核账户；净消费 2000、银行卡余额 0、待核支出 1 笔。
        val manualAt = shanghaiMs(2026, 3, 8, 12, 30)
        val manual = fx.ingestion.ingestClue(
            ctx("t06-manual"),
            IngestClueCommand(
                sourceKind = ClueSourceKind.MANUAL, txKind = TxKind.EXPENSE, amountCents = 2_000L,
                occurredAt = manualAt, accountId = null, payee = "淘宝闪购外卖", txId = "t06-manual",
            ),
        ).data
        assertEquals(IngestionOutcomeKind.POSTED_PENDING_ACCOUNT, manual.outcome)
        val manualTx = manual.transaction!!
        assertEquals(TxStatus.PENDING_ACCOUNT, manualTx.status)
        assertEquals(2_000L, month().netExpenseCents)
        assertEquals(0L, balanceOf(overview(), ACC_BANK))
        assertEquals(2_000L, overview().pendingExpenseTotalCents)
        assertEquals(1, overview().pendingExpenseCount)

        // 步骤 2：预演支付宝账单行（无单号、时间差 1 分钟）：归类疑似重复且候选含原手记，正式账本零变化。
        val alipayRow = billRow(
            rowIndex = 1, at = shanghaiMs(2026, 3, 8, 12, 31), cents = 2_000L,
            payee = "某快餐店", method = "银行卡",
        )
        val preview = stage(fx, "t06-stage", BillPlatformKind.ALIPAY, "alipay-march-01", listOf(alipayRow))
        assertEquals(revision(), preview.previewRevision)
        assertEquals(1, count(table = "transactions"))
        assertEquals(2_000L, month().netExpenseCents)
        assertEquals(0L, balanceOf(overview(), ACC_BANK))
        val row = preview.rows.single()
        assertEquals(ImportRowCategory.SUSPECTED_DUPLICATE, row.category)
        assertTrue(manualTx.id in row.candidateTxIds)
        // 暂存快照可原样读回。
        assertEquals(preview, fx.imports.getStagedBatchPreview(preview.batchId).data)

        // 步骤 3：确认提交 -> 未双记：净消费仍 2000，只生成 1 条疑似重复核对项。
        val commit = confirm(fx, "t06-confirm", preview)
        assertEquals(ImportCommitStatus.COMMITTED, commit.status)
        assertTrue(commit.postedTxIds.isEmpty())
        assertEquals(1, commit.queuedReviewIds.size)
        assertEquals(2_000L, month().netExpenseCents)
        assertEquals(1, month().expenseCount)
        assertEquals(0L, balanceOf(overview(), ACC_BANK))
        val item = openItems().single { it.kind == ReviewItemKind.SUSPECTED_DUPLICATE }
        assertEquals(ReviewItemStatus.OPEN, item.status)
        assertTrue(manualTx.id in item.candidateTxIds)

        // 步骤 4：裁决同一笔并补选银行卡 -> 净消费仍 2000、银行卡 -2000、待核清零。
        val currentVersion = fx.queries.queryExpenseDetailsByIds(listOf(manualTx.id))
            .data.single().transaction.recordVersion
        val same = fx.review.resolveAsSame(
            ctx("t06-same"),
            ResolveAsSameCommand(
                item.id, item.recordVersion, manualTx.id, currentVersion, assignAccountId = ACC_BANK,
            ),
        ).data
        assertEquals(ReviewItemStatus.RESOLVED_SAME, same.reviewItem.status)
        assertEquals(TxStatus.POSTED, same.transaction!!.status)
        assertEquals(2_000L, month().netExpenseCents)
        assertEquals(-2_000L, balanceOf(overview(), ACC_BANK))
        assertEquals(0L, overview().pendingExpenseTotalCents)
        assertEquals(0, overview().pendingExpenseCount)
        assertTrue(openItems().isEmpty())
        assertEquals(manualTx.id, fx.review.listReviewItems(ReviewItemStatus.SUPERSEDED).data.single().primaryTxId)

        // 步骤 5：同指纹同行重导 -> 精确重复默认不勾选；提交后零增账、零新待核。
        val again = stage(fx, "t06-reimport", BillPlatformKind.ALIPAY, "alipay-march-01", listOf(alipayRow))
        val dup = again.rows.single()
        assertEquals(ImportRowCategory.DUPLICATE_EXACT, dup.category)
        assertFalse(dup.defaultSelected)
        assertFalse(dup.selected)
        val dupCommit = confirm(fx, "t06-reimport-confirm", again)
        assertEquals(ImportCommitStatus.COMMITTED, dupCommit.status)
        assertTrue(dupCommit.postedTxIds.isEmpty())
        assertTrue(dupCommit.queuedReviewIds.isEmpty())
        assertEquals(1, dupCommit.skippedCount)
        assertEquals(2_000L, month().netExpenseCents)
        assertEquals(1, month().expenseCount)
        assertEquals(-2_000L, balanceOf(overview(), ACC_BANK))
        assertTrue(openItems().isEmpty())

        // ---- 分支 B：选「是两笔」（独立账本复现同样手记 + 账单）----
        val b = newFixture("acceptance-t06-branch-b.db", ledgerId = "b")
        try {
            val manualB = b.ingestion.ingestClue(
                b.ctx("t06b-manual"),
                IngestClueCommand(
                    sourceKind = ClueSourceKind.MANUAL, txKind = TxKind.EXPENSE, amountCents = 2_000L,
                    occurredAt = manualAt, accountId = ACC_BANK, payee = "淘宝闪购外卖", txId = "t06b-manual",
                ),
            ).data
            assertEquals(IngestionOutcomeKind.POSTED, manualB.outcome)
            val previewB = stage(b, "t06b-stage", BillPlatformKind.ALIPAY, "alipay-march-01", listOf(alipayRow))
            assertEquals(ImportRowCategory.SUSPECTED_DUPLICATE, previewB.rows.single().category)
            val commitB = confirm(b, "t06b-confirm", previewB)
            assertEquals(1, commitB.queuedReviewIds.size)
            val itemB = openItems(b).single()
            assertEquals(ReviewItemKind.SUSPECTED_DUPLICATE, itemB.kind)
            val separate = b.review.resolveAsSeparate(
                b.ctx("t06b-separate"),
                ResolveAsSeparateCommand(itemB.id, itemB.recordVersion, accountId = ACC_BANK, txId = "t06b-extra"),
            ).data
            assertEquals(ReviewItemStatus.RESOLVED_SEPARATE, separate.reviewItem.status)
            assertEquals(4_000L, month(b).netExpenseCents)
            assertEquals(2, month(b).expenseCount)
            assertEquals(-4_000L, balanceOf(overview(b), ACC_BANK))
            assertTrue(openItems(b).isEmpty())
        } finally {
            b.close()
        }
    }

    /**
     * 验收 2（T07）：食堂两笔 8 元单号账单 + 一笔无单号手记，三种到达顺序终态完全一致；
     * 跨平台同单号绝不判精确重复，裁决独立后共 3 笔 2400 分。
     */
    @Test
    fun t07CanteenTwoEightYuanOrdersAcrossPermutationsAndCrossPlatform() {
        val firstAt = shanghaiMs(2026, 3, 5, 12, 0, 0)
        val secondAt = shanghaiMs(2026, 3, 5, 12, 0, 30)
        val manualAt = shanghaiMs(2026, 3, 5, 12, 0, 15)
        val rowA = billRow(rowIndex = 0, at = firstAt, cents = 800L, payee = "一食堂", orderId = "000801")
        val rowB = billRow(rowIndex = 1, at = secondAt, cents = 800L, payee = "一食堂", orderId = "000802")
        val manualCmd = IngestClueCommand(
            sourceKind = ClueSourceKind.MANUAL, txKind = TxKind.EXPENSE, amountCents = 800L,
            occurredAt = manualAt, accountId = ACC_BANK, payee = "一食堂", txId = "t07-manual",
        )
        val wechatAccounts = listOf(accountOverride(0, ACC_WECHAT), accountOverride(1, ACC_WECHAT))

        // ---- 顺序 1：手记先入 -> 两笔单号账单均疑似重复 -> 批量配对一对一 + 另立 ----
        val f1 = newFixture("t07-order-1.db")
        try {
            val manualTx = f1.ingestion.ingestClue(f1.ctx("manual"), manualCmd).data.transaction!!
            val preview = stage(f1, "stage", BillPlatformKind.WECHAT, "wechat-march-1", listOf(rowA, rowB))
            preview.rows.forEach { r ->
                assertEquals(ImportRowCategory.SUSPECTED_DUPLICATE, r.category)
                assertEquals(listOf(manualTx.id), r.candidateTxIds)
            }
            val commit = confirm(f1, "confirm", preview, wechatAccounts)
            assertEquals(ImportCommitStatus.COMMITTED, commit.status)
            assertTrue(commit.postedTxIds.isEmpty())
            assertEquals(2, commit.queuedReviewIds.size)
            assertEquals(800L, month(f1).netExpenseCents)
            val items = openItems(f1)
            assertEquals(2, items.size)
            items.forEach { assertEquals(ReviewItemKind.SUSPECTED_DUPLICATE, it.kind) }
            val itemA = items.single { it.clue!!.externalBusinessId == "000801" }
            val itemB = items.single { it.clue!!.externalBusinessId == "000802" }
            val pairing = f1.review.resolveGroupPairing(
                f1.ctx("pair"),
                ResolveGroupPairingCommand(
                    listOf(
                        GroupPairingAssignment(itemA.id, itemA.recordVersion, manualTx.id, manualTx.recordVersion),
                        GroupPairingAssignment(
                            itemB.id, itemB.recordVersion, null,
                            accountIdForNewOrAssign = ACC_WECHAT, newTxId = "t07-o1-extra",
                        ),
                    ),
                ),
            ).data
            assertEquals(
                listOf(ReviewItemStatus.RESOLVED_SAME, ReviewItemStatus.RESOLVED_SEPARATE),
                pairing.resolutions.map { it.reviewItem.status },
            )
            assertCanteenFinal(f1)
        } finally {
            f1.close()
        }

        // ---- 顺序 2：账单先入均直接落库 -> 手记后到产生双候选 -> 并入其一 ----
        val f2 = newFixture("t07-order-2.db")
        try {
            val preview = stage(f2, "stage", BillPlatformKind.WECHAT, "wechat-march-2", listOf(rowA, rowB))
            preview.rows.forEach { assertEquals(ImportRowCategory.NEW_EXPENSE, it.category) }
            val commit = confirm(f2, "confirm", preview, wechatAccounts)
            assertEquals(ImportCommitStatus.COMMITTED, commit.status)
            assertEquals(2, commit.postedTxIds.size)
            assertEquals(1_600L, month(f2).netExpenseCents)
            assertEquals(2, month(f2).expenseCount)
            assertTrue(openItems(f2).isEmpty())

            val manual = f2.ingestion.ingestClue(f2.ctx("manual"), manualCmd).data
            assertEquals(IngestionOutcomeKind.QUEUED_FOR_REVIEW, manual.outcome)
            val item = manual.reviewItem!!
            assertEquals(ReviewItemKind.SUSPECTED_DUPLICATE, item.kind)
            assertEquals(2, item.candidateTxIds.size)
            val txB = month(f2).expenseDetails.map { it.transaction }.single { tx ->
                f2.review.listSourceLinksForTransaction(tx.id).data.any { it.externalBusinessId == "000802" }
            }
            assertTrue(txB.id in item.candidateTxIds)
            val same = f2.review.resolveAsSame(
                f2.ctx("same"),
                ResolveAsSameCommand(item.id, item.recordVersion, txB.id, txB.recordVersion),
            ).data
            assertEquals(ReviewItemStatus.RESOLVED_SAME, same.reviewItem.status)
            assertEquals(2, f2.review.listSourceLinksForTransaction(txB.id).data.size)
            assertCanteenFinal(f2)
        } finally {
            f2.close()
        }

        // ---- 顺序 3：分批导入，第 2 批重含旧单号 + 新增单号；随后跨平台同单号 ----
        val f3 = newFixture("t07-order-3.db")
        try {
            val p1 = stage(f3, "stage-1", BillPlatformKind.WECHAT, "wechat-march-3a", listOf(rowA))
            assertEquals(ImportRowCategory.NEW_EXPENSE, p1.rows.single().category)
            val c1 = confirm(f3, "confirm-1", p1, listOf(accountOverride(0, ACC_WECHAT)))
            assertEquals(1, c1.postedTxIds.size)
            assertEquals(800L, month(f3).netExpenseCents)

            val p2 = stage(f3, "stage-2", BillPlatformKind.WECHAT, "wechat-march-3b", listOf(rowA, rowB))
            val repeat = p2.rows.single { it.rowIndex == 0 }
            val fresh = p2.rows.single { it.rowIndex == 1 }
            assertEquals(ImportRowCategory.DUPLICATE_EXACT, repeat.category)
            assertFalse(repeat.defaultSelected)
            assertEquals(ImportRowCategory.NEW_EXPENSE, fresh.category)
            val c2 = confirm(f3, "confirm-2", p2, wechatAccounts)
            assertEquals(ImportCommitStatus.COMMITTED, c2.status)
            assertEquals(1, c2.postedTxIds.size)
            assertEquals(1, c2.skippedCount)
            assertTrue(c2.queuedReviewIds.isEmpty())
            assertCanteenFinal(f3)

            // 跨平台同单号：支付宝出现 "000801" 绝不判精确重复，保持待核；裁决独立后 3 笔 2400。
            val txA = month(f3).expenseDetails.map { it.transaction }.single { tx ->
                f3.review.listSourceLinksForTransaction(tx.id).data.any { it.externalBusinessId == "000801" }
            }
            val cross = stage(
                f3, "stage-cross", BillPlatformKind.ALIPAY, "alipay-march-3",
                listOf(billRow(rowIndex = 0, at = firstAt, cents = 800L, payee = "一食堂", orderId = "000801", method = "余额宝")),
            )
            val crossRow = cross.rows.single()
            assertNotEquals(ImportRowCategory.DUPLICATE_EXACT, crossRow.category)
            assertEquals(ImportRowCategory.SUSPECTED_DUPLICATE, crossRow.category)
            assertTrue(txA.id in crossRow.candidateTxIds)
            val crossCommit = confirm(f3, "confirm-cross", cross)
            assertEquals(1, crossCommit.queuedReviewIds.size)
            val crossItem = openItems(f3).single()
            assertEquals(ReviewItemKind.SUSPECTED_DUPLICATE, crossItem.kind)
            val separate = f3.review.resolveAsSeparate(
                f3.ctx("cross-separate"),
                ResolveAsSeparateCommand(crossItem.id, crossItem.recordVersion, accountId = ACC_ALIPAY, txId = "t07-cross"),
            ).data
            assertEquals(ReviewItemStatus.RESOLVED_SEPARATE, separate.reviewItem.status)
            assertEquals(800L, separate.transaction!!.amountCents)
            assertEquals(2_400L, month(f3).netExpenseCents)
            assertEquals(3, month(f3).expenseCount)
            assertTrue(openItems(f3).isEmpty())
            // 同一单号在两个平台各留一条凭据，互不吞并。
            assertEquals(2, count(f3, "source_links", "external_business_id = '000801'"))
        } finally {
            f3.close()
        }
    }

    /**
     * 验收 3（T08 + M2）：提交前后台先入账同单号 -> 变盘复检拒绝提交且不动正式账；
     * 取消预演零副作用；撤销后换新文件重导绝不复活，只生成作废重现核对项。
     */
    @Test
    fun t08DriftRevalidationBeforeCommitAndVoidNeverResurrects() {
        // 步骤 1：预演一笔 20 元新支出（单号 009901），记下预演修订号。
        val row = billRow(rowIndex = 0, at = shanghaiMs(2026, 3, 9, 12, 0), cents = 2_000L, payee = "某快餐店", orderId = "009901")
        val preview = stage(fx, "t08-stage", BillPlatformKind.WECHAT, "wechat-t08-a", listOf(row))
        assertEquals(ImportRowCategory.NEW_EXPENSE, preview.rows.single().category)
        val previewRevision = preview.previewRevision
        assertEquals(revision(), previewRevision)

        // 步骤 2：确认之前，后台采集先记入同单号、同金额、相近时间的一笔。
        val bg = fx.ingestion.ingestClue(
            ctx("t08-bg"),
            IngestClueCommand(
                sourceKind = ClueSourceKind.NOTIFICATION, txKind = TxKind.EXPENSE, amountCents = 2_000L,
                occurredAt = shanghaiMs(2026, 3, 9, 12, 1), accountId = ACC_WECHAT, payee = "某快餐店",
                platform = "wechat", externalBusinessId = "009901", txId = "t08-bg",
            ),
        ).data
        assertEquals(IngestionOutcomeKind.POSTED, bg.outcome)
        val revisionAfterBg = revision()
        assertEquals(2_000L, month().netExpenseCents)

        // 步骤 3：携带旧预演修订号提交 -> 必须复检拒绝：行级漂移非空，正式账本未被该批次改动。
        val staleOutcome = fx.imports.confirmImportBatch(
            ctx("t08-stale-confirm"),
            ConfirmImportBatchCommand(batchId = preview.batchId, expectedPreviewRevision = previewRevision),
        )
        assertFalse(staleOutcome.replayed)
        val stale = staleOutcome.data
        assertEquals(ImportCommitStatus.REVALIDATION_REQUIRED, stale.status)
        assertTrue(stale.drifts.isNotEmpty())
        val drift = stale.drifts.single()
        assertEquals(0, drift.rowIndex)
        assertEquals(ImportRowCategory.NEW_EXPENSE, drift.previewCategory)
        assertEquals(ImportRowCategory.DUPLICATE_EXACT, drift.currentCategory)
        assertTrue(stale.postedTxIds.isEmpty())
        assertEquals(revisionAfterBg, staleOutcome.revision)
        assertEquals(revisionAfterBg, revision())
        assertEquals(1, count(table = "transactions"))
        assertEquals(2_000L, month().netExpenseCents)
        assertEquals(ImportBatchStatus.STAGED, fx.imports.getStagedBatchPreview(preview.batchId).data!!.status)

        // 步骤 4：取消预演 -> 暂存行清空，正式账本修订号与交易数零变化。
        val beforeCancel = revision()
        val txCount = count(table = "transactions")
        val cancelOutcome = fx.imports.cancelImportBatch(ctx("t08-cancel"), preview.batchId)
        assertFalse(cancelOutcome.replayed)
        assertEquals(preview.batchId, cancelOutcome.data.batchId)
        assertEquals(1, cancelOutcome.data.deletedStagedRows)
        assertEquals(beforeCancel, cancelOutcome.revision)
        assertEquals(beforeCancel, revision())
        assertEquals(txCount, count(table = "transactions"))
        assertEquals(0, count(table = "import_rows", where = "batch_id = '${preview.batchId}'"))
        val afterCancel = fx.imports.getStagedBatchPreview(preview.batchId).data
        assertTrue(afterCancel == null || afterCancel.rows.isEmpty())

        // 步骤 5：撤销已导入单号的交易 -> 净消费归零。
        val voided = fx.writer.voidTransaction(ctx("t08-void"), VoidTransactionCommand("t08-bg", 1L)).data
        assertEquals(TxStatus.VOIDED, voided.transaction.status)
        assertEquals(0L, month().netExpenseCents)
        assertEquals(0, month().expenseCount)

        // 步骤 6：换新文件重导同一单号 -> 预演归入状态变化；提交绝不复活，只生成作废重现核对项。
        val reimport = stage(fx, "t08-reimport", BillPlatformKind.WECHAT, "wechat-t08-b", listOf(row))
        assertEquals(ImportRowCategory.STATUS_CHANGE, reimport.rows.single().category)
        val reCommit = confirm(fx, "t08-reimport-confirm", reimport)
        assertEquals(ImportCommitStatus.COMMITTED, reCommit.status)
        assertTrue(reCommit.postedTxIds.isEmpty())
        assertEquals(1, reCommit.queuedReviewIds.size)
        val item = openItems().single()
        assertEquals(ReviewItemKind.VOIDED_REAPPEARED, item.kind)
        assertEquals(ReviewItemStatus.OPEN, item.status)
        assertEquals("t08-bg", item.primaryTxId)
        assertEquals(0L, month().netExpenseCents)
        assertEquals(0, count(table = "transactions", where = "status = 'posted'"))
        assertEquals(0L, balanceOf(overview(), ACC_WECHAT))
    }

    /**
     * 验收 4（T09）：手记规则、账单预演与后台采集共用同一分类引擎；
     * 同名收款方的支出/收入规则绝不串台；确认时记忆的新规则对后续手记与采集立即生效。
     */
    @Test
    fun t09UnifiedClassificationAcrossManualImportAndCapture() {
        // 步骤 1：先记两笔带私人规则的手记（2 月，避免与 3 月账单行相似去重）。
        val seedExpense = fx.ingestion.ingestClue(
            ctx("t09-rule-expense"),
            IngestClueCommand(
                sourceKind = ClueSourceKind.MANUAL, txKind = TxKind.EXPENSE, amountCents = 1_800L,
                occurredAt = shanghaiMs(2026, 2, 1, 12, 0), accountId = ACC_BANK, payee = "老王小馆",
                manualCategoryId = CAT_EXP_FOOD, txId = "t09-seed-expense",
                rememberRule = PayeeRuleUpsertDraft("老王小馆", CAT_EXP_FOOD, defaultNote = "午饭"),
            ),
        ).data
        assertEquals(IngestionOutcomeKind.POSTED, seedExpense.outcome)
        val seedIncome = fx.ingestion.ingestClue(
            ctx("t09-rule-income"),
            IngestClueCommand(
                sourceKind = ClueSourceKind.MANUAL, txKind = TxKind.INCOME, amountCents = 1_200L,
                occurredAt = shanghaiMs(2026, 2, 2, 12, 0), accountId = ACC_BANK, payee = "老王小馆",
                manualCategoryId = CAT_INC_TRANSFER, txId = "t09-seed-income",
                rememberRule = PayeeRuleUpsertDraft("老王小馆", CAT_INC_TRANSFER, defaultNote = "AA收款"),
            ),
        ).data
        assertEquals(IngestionOutcomeKind.POSTED, seedIncome.outcome)

        // 步骤 2：预演 5 行官方账单，逐行核对推荐分类与默认备注。
        val rows = listOf(
            billRow(rowIndex = 0, at = shanghaiMs(2026, 3, 10, 8, 0), cents = 250L, payee = "美团单车", orderId = "T09001"),
            billRow(rowIndex = 1, at = shanghaiMs(2026, 3, 10, 9, 0), cents = 2_000L, payee = "淘宝闪购", orderId = "T09002"),
            billRow(rowIndex = 2, at = shanghaiMs(2026, 3, 10, 12, 0), cents = 1_800L, payee = "老王小馆", orderId = "T09003"),
            billRow(
                rowIndex = 3, at = shanghaiMs(2026, 3, 10, 12, 30), cents = 1_200L, payee = "老王小馆",
                direction = "收入", orderId = "T09004",
            ),
            billRow(rowIndex = 4, at = shanghaiMs(2026, 3, 10, 18, 0), cents = 1_500L, payee = "新面馆", orderId = "T09005"),
        )
        val preview = stage(fx, "t09-stage", BillPlatformKind.WECHAT, "wechat-t09", rows)
        assertEquals(5, preview.rows.size)
        val byIndex = preview.rows.associateBy { it.rowIndex }
        // 1) 美团单车 -> 内置词推荐交通。
        assertEquals(ImportRowCategory.NEW_EXPENSE, byIndex.getValue(0).category)
        assertEquals(CAT_EXP_TRANSPORT, byIndex.getValue(0).suggestedCategoryId)
        assertEquals(ClassificationSource.BUILTIN_KEYWORD, byIndex.getValue(0).classification!!.source)
        // 2) 淘宝闪购无商品与有效提示 -> 待分类。
        assertNull(byIndex.getValue(1).suggestedCategoryId)
        assertEquals(ClassificationSource.UNCLASSIFIED, byIndex.getValue(1).classification!!.source)
        // 3) 老王小馆支出 -> 私人规则餐饮 + 默认备注「午饭」。
        assertEquals(CAT_EXP_FOOD, byIndex.getValue(2).suggestedCategoryId)
        assertEquals(ClassificationSource.PERSONAL_RULE_EXACT, byIndex.getValue(2).classification!!.source)
        assertEquals("午饭", byIndex.getValue(2).classification!!.suggestedDefaultNote)
        // 4) 老王小馆收入 -> 私人规则转账 + 默认备注「AA收款」，绝不串台。
        assertEquals(ImportRowCategory.NEW_INCOME, byIndex.getValue(3).category)
        assertEquals(CAT_INC_TRANSFER, byIndex.getValue(3).suggestedCategoryId)
        assertEquals(ClassificationSource.PERSONAL_RULE_EXACT, byIndex.getValue(3).classification!!.source)
        assertEquals("AA收款", byIndex.getValue(3).classification!!.suggestedDefaultNote)
        // 5) 新面馆预演时仍待分类，提交时人工覆盖并记忆规则。
        assertNull(byIndex.getValue(4).suggestedCategoryId)
        assertEquals(4, preview.countsByCategory.getValue(ImportRowCategory.NEW_EXPENSE))
        assertEquals(1, preview.countsByCategory.getValue(ImportRowCategory.NEW_INCOME))

        // 步骤 3：确认提交：全部指定银行卡；第 5 行覆盖分类并记忆规则。
        val overrides = listOf(
            accountOverride(0, ACC_BANK),
            accountOverride(1, ACC_BANK),
            accountOverride(2, ACC_BANK),
            accountOverride(3, ACC_BANK),
            ImportRowOverride(
                rowIndex = 4, accountId = FieldPatch.Set(ACC_BANK),
                categoryId = FieldPatch.Set(CAT_EXP_FOOD), rememberRule = true,
            ),
        )
        val commit = confirm(fx, "t09-confirm", preview, overrides)
        assertEquals(ImportCommitStatus.COMMITTED, commit.status)
        assertEquals(5, commit.postedTxIds.size)
        assertEquals(1, commit.savedRuleCount)

        // 步骤 4：提交后模拟手记与后台采集查「新面馆」，均命中刚记忆的餐饮规则。
        val manualDecision = LedgerClassifier.classifyInLedger(
            fx.database, ClassificationRequest(direction = RuleDirection.EXPENSE, payee = "新面馆"),
        ).data
        assertEquals(CAT_EXP_FOOD, manualDecision.categoryId)
        assertEquals(ClassificationSource.PERSONAL_RULE_EXACT, manualDecision.source)
        val captureDecision = LedgerClassifier.classifyInLedger(
            fx.database,
            ClassificationRequest(direction = RuleDirection.EXPENSE, payee = "新面馆", platform = "wechat"),
        ).data
        assertEquals(CAT_EXP_FOOD, captureDecision.categoryId)

        // 步骤 5：落库分类与预演推荐一致：支出行不串收入规则，待分类行保持空分类。
        val details = fx.queries.queryExpenseDetailsByIds(commit.postedTxIds).data
        assertEquals(CAT_EXP_TRANSPORT, details.single { it.transaction.payee == "美团单车" }.transaction.categoryId)
        assertNull(details.single { it.transaction.payee == "淘宝闪购" }.transaction.categoryId)
        assertEquals(CAT_EXP_FOOD, details.single { it.transaction.payee == "老王小馆" }.transaction.categoryId)
        assertEquals(CAT_EXP_FOOD, details.single { it.transaction.payee == "新面馆" }.transaction.categoryId)
        assertEquals(
            CAT_INC_TRANSFER,
            scalarText(
                "SELECT category_id FROM transactions WHERE kind = 'income' AND payee = '老王小馆' AND biz_date = '2026-03-10'",
            ),
        )
    }

    /**
     * 验收 5（R01/R02 综合）：混合批次绝不预先丢弃退款、提现、手续费；
     * 无效状态行默认不选绝不入账；找不到原单的退款转待核不计普通收入；
     * 关库重开后金额、完整性与外键约束全部手算核对。
     */
    @Test
    fun billImportHandlesRefundsTransfersFeesAndInvalidRowsWithReopen() {
        // 步骤 1：同一批微信账单放入 5 类行并预演，逐行核对归类与预计增量。
        val rows = listOf(
            billRow(rowIndex = 0, at = shanghaiMs(2026, 3, 10, 10, 0), cents = 10_000L, payee = "某网店", orderId = "WX001"),
            billRow(
                rowIndex = 1, at = shanghaiMs(2026, 3, 12, 10, 0), cents = 3_000L, payee = "某网店",
                direction = "收入", orderId = "WXR001", status = "退款成功", relatedOrderId = "WX001",
            ),
            billRow(
                rowIndex = 2, at = shanghaiMs(2026, 3, 15, 10, 0), cents = 5_000L, payee = "微信零钱提现",
                orderId = "WXW001", status = "提现已到账", fee = 10L,
            ),
            billRow(
                rowIndex = 3, at = shanghaiMs(2026, 3, 16, 10, 0), cents = 99_900L, payee = "某网店",
                orderId = "WXC001", status = "交易关闭",
            ),
            billRow(
                rowIndex = 4, at = shanghaiMs(2026, 3, 18, 10, 0), cents = 1_500L, payee = "某网店",
                direction = "收入", orderId = "WXR002", status = "退款成功", relatedOrderId = "UNKNOWN999",
            ),
        )
        val preview = stage(fx, "r01-stage", BillPlatformKind.WECHAT, "wechat-mixed-r01", rows)
        val byIndex = preview.rows.associateBy { it.rowIndex }
        assertEquals(ImportRowCategory.NEW_EXPENSE, byIndex.getValue(0).category)
        assertEquals(ImportRowCategory.REFUND_MATCHED, byIndex.getValue(1).category)
        assertEquals(ImportRowCategory.TRANSFER_OUT, byIndex.getValue(2).category)
        assertEquals(10L, byIndex.getValue(2).feeCents!!)
        assertEquals(ImportRowCategory.INVALID_STATUS, byIndex.getValue(3).category)
        assertFalse(byIndex.getValue(3).defaultSelected)
        assertFalse(byIndex.getValue(3).selected)
        assertEquals(ImportRowCategory.REFUND_UNMATCHED, byIndex.getValue(4).category)
        // 预计增量：消费 10000 - 退款 3000 + 手续费 10 = 7010；提现本金与普通收入无关。
        assertEquals(7_010L, preview.expectedNetExpenseDeltaCents)
        assertEquals(0L, preview.expectedOrdinaryIncomeDeltaCents)
        assertEquals(3_000L, preview.expectedRefundInflowDeltaCents)

        // 步骤 2：确认提交（显式指定微信账户）：4 笔落库、1 行跳过、1 条退款待核。
        val commit = confirm(
            fx, "r01-confirm", preview,
            listOf(
                accountOverride(0, ACC_WECHAT), accountOverride(1, ACC_WECHAT),
                accountOverride(2, ACC_WECHAT), accountOverride(4, ACC_WECHAT),
            ),
        )
        assertEquals(ImportCommitStatus.COMMITTED, commit.status)
        assertEquals(4, commit.postedTxIds.size)
        assertEquals(1, commit.skippedCount)
        assertEquals(1, commit.queuedReviewIds.size)

        // 步骤 3：3 月汇总手算核对：毛 10010、冲减 3000、净 7010、支出 2 笔；普通收入 0；退款流入 3000。
        val march = month()
        assertEquals(10_010L, march.grossExpenseCents)
        assertEquals(3_000L, march.refundedExpenseCents)
        assertEquals(7_010L, march.netExpenseCents)
        assertEquals(2, march.expenseCount)
        assertEquals(0L, march.ordinaryIncomeCents)
        assertEquals(0, march.incomeCount)
        assertEquals(3_000L, march.refundInflowTotalCents)
        assertEquals(1, march.refundInflows.size)
        val shopping = march.expenseDetails.single { it.grossAmountCents == 10_000L }
        assertEquals(3_000L, shopping.refundedAmountCents)
        assertEquals(7_000L, shopping.netAmountCents)
        assertEquals(3_000L, shopping.linkedRefunds.single().amountCents)
        assertEquals("2026-03-12", shopping.linkedRefunds.single().arrivalDate)

        // 步骤 4：余额与在途：微信 -10000 + 3000 - 5000 - 10 = -12010；提现本金 5000 在途，不计消费。
        val overviewNow = overview()
        assertEquals(-12_010L, balanceOf(overviewNow, ACC_WECHAT))
        assertEquals(5_000L, overviewNow.inTransitTotalCents)
        assertEquals(1, overviewNow.inTransitCount)
        assertEquals(0L, overviewNow.pendingExpenseTotalCents)

        // 步骤 5：未匹配退款只进待核队列；关闭订单绝不入账；单号原值留凭据。
        val item = openItems().single()
        assertEquals(ReviewItemKind.REFUND_UNMATCHED, item.kind)
        assertEquals(ReviewItemStatus.OPEN, item.status)
        assertEquals(1_500L, item.clue!!.amountCents!!)
        assertEquals("UNKNOWN999", item.clue!!.relatedBusinessId)
        assertEquals("WXR002", item.clue!!.externalBusinessId)
        assertEquals(0, count(table = "transactions", where = "amount_cents = 99900"))
        assertEquals(1, count(table = "source_links", where = "external_business_id = 'WX001'"))
        assertEquals(1, count(table = "source_links", where = "external_business_id = 'WXR001'"))
        assertEquals(1, count(table = "source_links", where = "external_business_id = 'WXW001'"))

        // 步骤 6：关闭数据库并重开同一文件：快照逐字段相等，完整性与外键检查通过。
        val marchSnapshot = fx.queries.queryMonthlySummary("2026-03")
        val overviewSnapshot = fx.queries.queryAccountOverview("2026-03-31")
        val file = fx.file
        fx.close()
        fx = Fixture(file, LedgerV2Database(file), "a")
        assertEquals(marchSnapshot, fx.queries.queryMonthlySummary("2026-03"))
        assertEquals(overviewSnapshot, fx.queries.queryAccountOverview("2026-03-31"))
        assertEquals(7_010L, month().netExpenseCents)
        assertEquals(0L, month().ordinaryIncomeCents)
        assertEquals(3_000L, month().refundInflowTotalCents)
        assertEquals(listOf("ok"), fx.database.runIntegrityCheck())
        assertTrue(fx.database.runForeignKeyCheck().isEmpty())
    }
}
