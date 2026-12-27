package io.github.thegu218.sifang_ledger.ledger

import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed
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

/** 官方账单按文件行号预演。确认时先在同一写事务内复检整批，再交给统一摄入引擎。 */
class BillImportEngine(private val database: LedgerV2Database) {
    /** 只写暂存数据和幂等回执，保留预演时的正式账本修订号。 */
    fun stageAndPreviewImport(
        ctx: OperationContext,
        cmd: StageBillImportCommand,
    ): LedgerV2WriteOutcome<StagedImportBatchPreview> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(
            ctx, now, BillImportReceipts::decodePreview, BillImportReceipts::encodePreview,
        ) { db, meta ->
            reconcileCheck(cmd.fileName.isNotBlank() && cmd.fileFingerprint.isNotBlank(), "账单文件名和指纹不能为空")
            val batchId = cmd.batchId ?: UUID.randomUUID().toString()
            reconcileCheck(batchId.isNotBlank(), "批次编号不能为空")
            val indices = mutableSetOf<Int>()
            for (row in cmd.rows) {
                reconcileCheck(row.rowIndex >= 0 && indices.add(row.rowIndex), "账单行号不能为负数或重复")
            }
            val parser = BillParser(cmd, meta.timezoneId)
            val evaluator = BatchEvaluator(ReconcileSession(db, meta, now))
            val rows = cmd.rows.sortedBy { it.rowIndex }.map { raw ->
                evaluator.evaluate(UUID.randomUUID().toString(), parser.normalize(raw), raw.fee())
            }
            val preview = previewOf(
                batchId, cmd.platform, cmd.fileName, cmd.fileFingerprint.trim(), meta.revision, ImportBatchStatus.STAGED, rows,
            )
            db.execSQL(
                """
                INSERT INTO import_batches (ledger_id, id, platform, file_name, file_fingerprint,
                    preview_revision, status, total_rows, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'staged', ?, ?, ?)
                """,
                arrayOf<Any>(
                    meta.ledgerId, batchId, cmd.platform.code, cmd.fileName, preview.fileFingerprint,
                    meta.revision, rows.size, now, now,
                ),
            )
            // 同批原单尚未入账，预分配的交易编号只存入快照。外键列仅引用已存在的正式交易。
            for (row in rows) {
                db.execSQL(
                    """
                    INSERT INTO import_rows (ledger_id, id, batch_id, row_index, row_category, selected,
                        normalized_json, matched_tx_id, reason, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, (SELECT id FROM transactions WHERE ledger_id = ? AND id = ?), ?, ?)
                    """,
                    arrayOf<Any?>(
                        meta.ledgerId, row.rowId, batchId, row.rowIndex, row.category.code, row.selected,
                        BillImportReceipts.encodeStagedRow(row), meta.ledgerId, row.matchedTxId, row.reason, now,
                    ),
                )
            }
            ReceiptStatus.NO_OP to preview
        }
    }

    /** 从同一账本快照还原预演，已结束的批次只保留批次信息。 */
    fun getStagedBatchPreview(
        batchId: String,
        ledgerId: String? = null,
    ): LedgerSnapshot<StagedImportBatchPreview?> = database.readSnapshot(ledgerId) { db, meta, state ->
        LedgerSnapshot(
            meta.ledgerId, meta.revision, state.switchGeneration, meta.timezoneId,
            db.loadBatch(meta.ledgerId, batchId),
        )
    }

    /** 复检只考虑本次勾选的行。出现实质变化时保留整批草稿，回执记录本次拒绝的原因。 */
    fun confirmImportBatch(
        ctx: OperationContext,
        cmd: ConfirmImportBatchCommand,
    ): LedgerV2WriteOutcome<ImportCommitResult> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(
            ctx, now, BillImportReceipts::decodeCommit, BillImportReceipts::encodeCommit,
        ) { db, meta ->
            val batch = db.loadBatch(meta.ledgerId, cmd.batchId)
                ?: throw LedgerValidationException("找不到导入批次")
            reconcileCheck(batch.status == ImportBatchStatus.STAGED, "导入批次已结束")
            if (batch.previewRevision != cmd.expectedPreviewRevision) {
                throw VersionConflictException("导入批次预演修订号不符")
            }
            val overrides = cmd.overrides.associateBy { it.rowIndex }
            reconcileCheck(overrides.size == cmd.overrides.size, "同一行不能重复覆盖")
            reconcileCheck(batch.rows.count { it.rowIndex in overrides } == overrides.size, "覆盖了不存在的账单行")
            val session = ReconcileSession(db, meta, now)
            val evaluator = BatchEvaluator(session)
            val selected = mutableListOf<SelectedRow>()
            val drifts = mutableListOf<ImportRowDrift>()
            for (row in batch.rows) {
                val patch = overrides[row.rowIndex] ?: ImportRowOverride(row.rowIndex)
                if (!(patch.selected ?: row.selected)) continue
                val clue = row.clue.copy(
                    accountId = patch.accountId.orDefault(evaluator.account(row.clue.channel)),
                    categoryId = patch.categoryId.orDefault(null),
                    note = patch.note.orDefault(row.clue.note),
                )
                val current = evaluator.evaluate(row.rowId, clue, row.feeCents)
                row.drift(current, patch)?.let(drifts::add)
                selected.add(SelectedRow(current, patch))
            }
            val strict = !cmd.allowCommitWhenUnrelatedRevisionChanged && meta.revision != batch.previewRevision
            if (drifts.isNotEmpty() || strict) {
                return@executeIdempotentWrite ReceiptStatus.NO_OP to ImportCommitResult(
                    ImportCommitStatus.REVALIDATION_REQUIRED, batch.batchId, batch.previewRevision, meta.revision,
                    drifts = drifts, message = "账本或所选行的匹配结果已变化，请重新预演",
                )
            }

            val result = session.commitRows(batch, selected, meta.revision)
            db.finishBatch(meta.ledgerId, batch.batchId, ImportBatchStatus.COMMITTED, now)
            val applied = result.postedTxIds.isNotEmpty() || result.enrichedTxIds.isNotEmpty() ||
                result.queuedReviewIds.isNotEmpty() || result.savedRuleCount > 0
            (if (applied) ReceiptStatus.APPLIED else ReceiptStatus.NO_OP) to result
        }
    }

    /** 取消仅清理指定账本的暂存行，重放时仍返回首次实际清理的行数。 */
    fun cancelImportBatch(ctx: OperationContext, batchId: String): LedgerV2WriteOutcome<CancelImportBatchResult> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(
            ctx, now, BillImportReceipts::decodeCancel, BillImportReceipts::encodeCancel,
        ) { db, meta ->
            val deleted = db.finishBatch(meta.ledgerId, batchId, ImportBatchStatus.CANCELED, now)
            ReceiptStatus.NO_OP to CancelImportBatchResult(batchId, deleted)
        }
    }
}

private fun SQLiteDatabase.finishBatch(ledgerId: String, batchId: String, status: ImportBatchStatus, now: Long): Int {
    val args = arrayOf(ledgerId, batchId)
    val changed = update(
        "import_batches",
        android.content.ContentValues().apply {
            put("status", status.code)
            put("updated_at", now)
        },
        "ledger_id = ? AND id = ? AND status = 'staged'", args,
    )
    reconcileCheck(changed == 1, "导入批次不存在或已结束")
    return delete("import_rows", "ledger_id = ? AND batch_id = ?", args)
}

private fun SQLiteDatabase.loadBatch(ledgerId: String, batchId: String): StagedImportBatchPreview? {
    val args = arrayOf(ledgerId, batchId)
    return rawQuery(
        """
        SELECT platform, file_name, file_fingerprint, preview_revision, status, total_rows
        FROM import_batches WHERE ledger_id = ? AND id = ?
        """, args,
    ).use { batch ->
        if (!batch.moveToFirst()) return@use null
        val platform = BillPlatformKind.fromCode(batch.getString(0)) ?: throw LedgerValidationException("账单平台无效")
        val status = ImportBatchStatus.fromCode(batch.getString(4)) ?: throw LedgerValidationException("批次状态无效")
        val rows = rawQuery(
            "SELECT normalized_json FROM import_rows WHERE ledger_id = ? AND batch_id = ? ORDER BY row_index", args,
        ).use { c -> buildList { while (c.moveToNext()) add(BillImportReceipts.decodeStagedRow(c.getString(0))) } }
        reconcileCheck(status != ImportBatchStatus.STAGED || rows.size == batch.getInt(5), "暂存账单行不完整")
        previewOf(batchId, platform, batch.getString(1), batch.getString(2), batch.getLong(3), status, rows)
    }
}

/** 预演和重读共用同一口径，疑似重复与转账本金均不计入预计消费。 */
private fun previewOf(
    batchId: String,
    platform: BillPlatformKind,
    fileName: String,
    fingerprint: String,
    revision: Long,
    status: ImportBatchStatus,
    rows: List<StagedImportRow>,
): StagedImportBatchPreview {
    var expense = 0L
    var income = 0L
    var refunds = 0L
    for (row in rows) {
        if (!row.defaultSelected) continue
        val amount = row.clue.amountCents ?: continue
        when (row.category) {
            ImportRowCategory.NEW_EXPENSE, ImportRowCategory.TRANSFER_FEE -> expense = Math.addExact(expense, amount)
            ImportRowCategory.TRANSFER_OUT -> expense = Math.addExact(expense, row.feeCents ?: 0L)
            ImportRowCategory.NEW_INCOME -> income = Math.addExact(income, amount)
            ImportRowCategory.REFUND_MATCHED -> refunds = Math.addExact(refunds, amount)
            else -> Unit
        }
    }
    return StagedImportBatchPreview(
        batchId, platform, fileName, fingerprint, revision, status, rows,
        rows.groupingBy { it.category }.eachCount(), expense - refunds, income, refunds,
    )
}

private data class SelectedRow(val row: StagedImportRow, val patch: ImportRowOverride)

private data class IdentityKey(
    val platform: String,
    val scope: String,
    val eventType: SourceEventType,
    val externalBusinessId: String,
)

private fun <T> FieldPatch<T>.orDefault(defaultValue: T): T = when (this) {
    FieldPatch.Unchanged -> defaultValue
    is FieldPatch.Set -> value
}

private val BILL_INVALID_STATUSES = listOf(
    "交易关闭", "已关闭", "等待付款", "待付款", "等待支付", "待支付", "未付款", "未支付",
    "支付失败", "付款失败", "扣款失败", "交易失败", "已取消", "待买家付款", "交易取消", "扣款未成功",
)

private val TRANSFER_KEYWORDS = listOf(
    "零钱提现", "微信零钱提现", "提现", "转入余额宝", "转出余额宝", "余额宝转入", "余额宝转出",
    "转入零钱通", "转出零钱通", "零钱通转入", "零钱通转出", "校园卡充值", "信用卡还款", "还信用卡",
)

private val FEE_REMARK_REGEX = Regex("""(?:服务费|手续费)\s*[¥￥]?\s*([0-9]+(?:,[0-9]{3})*(?:\.[0-9]{1,2})?)\s*元?""")
private val POSITIVE_AMOUNT_REGEX = Regex("""^(\d+)(?:\.(\d{1,2}))?$""")
private val DATE_TIME_REGEX = Regex("""^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})[ T](\d{1,2}):(\d{1,2})(?::(\d{1,2}))?$""")
private val DATE_ONLY_REGEX = Regex("""^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})$""")

private fun cleanOptionalCell(raw: String): String {
    val trimmed = raw.trim()
    return if (trimmed == "/" || trimmed == "-" || trimmed == "--") "" else trimmed
}

/** 精确字符串转正整数分，避免浮点乘法舍入误差。 */
private fun parsePositiveCentsStrict(raw: String): Long? {
    val cleaned = raw
        .replace("¥", "")
        .replace("￥", "")
        .replace("元", "")
        .replace(",", "")
        .replace("+", "")
        .replace("-", "")
        .trim()
    val match = POSITIVE_AMOUNT_REGEX.matchEntire(cleaned) ?: return null
    val yuan = match.groupValues[1].toLongOrNull() ?: return null
    val frac = match.groupValues[2]
    val fen = when (frac.length) {
        0 -> 0L
        1 -> (frac.toLongOrNull() ?: return null) * 10L
        2 -> frac.toLongOrNull() ?: return null
        else -> return null
    }
    return try {
        val total = Math.addExact(Math.multiplyExact(yuan, 100L), fen)
        if (total > 0L) total else null
    } catch (_: ArithmeticException) {
        null
    }
}

private fun RawBillRowInput.fee(): Long? {
    feeAmountCents?.takeIf { it > 0L }?.let { return it }
    val match = FEE_REMARK_REGEX.find(rawRemark) ?: FEE_REMARK_REGEX.find(rawProduct) ?: return null
    return parsePositiveCentsStrict(match.groupValues[1])
}

/** 将结构化原始账单行规范化为最小线索载荷（严格公历，禁用 java.time）。 */
private class BillParser(
    private val cmd: StageBillImportCommand,
    private val timezoneId: String,
) {
    private val zone: TimeZone = TimeZone.getTimeZone(timezoneId).also {
        reconcileCheck(it.id != "GMT" || timezoneId in TimeZone.getAvailableIDs(), "账本时区无效")
    }

    fun normalize(raw: RawBillRowInput): ReviewCluePayload {
        val orderId = cleanOptionalCell(raw.rawOrderId)
        val relatedOrderId = cleanOptionalCell(raw.relatedOrderId)
        val scope = cleanOptionalCell(raw.platformAccountScope).ifEmpty { cleanOptionalCell(cmd.platformAccountScope) }
        val payee = cleanOptionalCell(raw.rawPayee)
        val product = cleanOptionalCell(raw.rawProduct)
        val remark = cleanOptionalCell(raw.rawRemark)
        val categoryHint = cleanOptionalCell(raw.rawCategoryHint)
        val status = raw.rawStatus.trim()
        val method = cleanOptionalCell(raw.rawPaymentMethod)
        val directionRaw = raw.rawDirection.trim()

        val noteParts = mutableListOf<String>()
        if (product.isNotEmpty() && product != payee) noteParts.add(product)
        if (remark.isNotEmpty() && remark != product && remark != payee) noteParts.add(remark)
        val note = noteParts.joinToString(" · ")

        val amountCents = raw.amountCents?.takeIf { it > 0L } ?: parsePositiveCentsStrict(raw.rawAmount)
        val (occurredAt, bizDate, estimated) = parseTime(raw.occurredAtMs, raw.rawTime)

        val isRefund = status.contains("退款") ||
            directionRaw.contains("退款") ||
            categoryHint.contains("退款") ||
            (relatedOrderId.isNotEmpty() && directionRaw in setOf("收入", "不计收支", "/", ""))
        val isTransfer = !isRefund && TRANSFER_KEYWORDS.any { kw ->
            payee.contains(kw) || product.contains(kw) || categoryHint.contains(kw) || status.contains(kw)
        }

        val txKind: TxKind?
        val eventType: SourceEventType
        when {
            isRefund -> {
                txKind = TxKind.REFUND
                eventType = SourceEventType.REFUND
            }
            isTransfer -> {
                txKind = TxKind.TRANSFER
                eventType = SourceEventType.TRANSFER_OUT
            }
            directionRaw == "支出" -> {
                txKind = TxKind.EXPENSE
                eventType = SourceEventType.PAYMENT
            }
            directionRaw == "收入" -> {
                txKind = TxKind.INCOME
                eventType = SourceEventType.PAYMENT
            }
            else -> {
                txKind = null
                eventType = SourceEventType.PAYMENT
            }
        }

        return ReviewCluePayload(
            sourceKind = ClueSourceKind.BILL_IMPORT,
            eventType = eventType,
            txKind = txKind,
            amountCents = amountCents,
            occurredAt = occurredAt,
            occurredTimeEstimated = estimated,
            bizDate = bizDate,
            platform = cmd.platform.code,
            platformAccountScope = scope,
            channel = method,
            payee = payee,
            categoryId = null,
            accountId = null,
            note = note,
            billCategoryHint = categoryHint,
            externalBusinessId = orderId,
            relatedBusinessId = relatedOrderId,
            fileFingerprint = cmd.fileFingerprint.trim(),
            rowIndex = raw.rowIndex,
            rawStatus = status,
        )
    }

    private fun parseTime(explicitMs: Long?, rawTime: String): Triple<Long?, String?, Boolean> {
        if (explicitMs != null) {
            return Triple(explicitMs, formatDateInZone(explicitMs), false)
        }
        val text = rawTime.trim()
        if (text.isEmpty()) return Triple(null, null, false)

        DATE_TIME_REGEX.matchEntire(text)?.let { m ->
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            val h = m.groupValues[4].toInt()
            val mi = m.groupValues[5].toInt()
            val s = m.groupValues[6].ifEmpty { "0" }.toInt()
            val ms = toEpochMs(y, mo, d, h, mi, s) ?: return Triple(null, null, false)
            return Triple(ms, String.format(Locale.ROOT, "%04d-%02d-%02d", y, mo, d), false)
        }

        DATE_ONLY_REGEX.matchEntire(text)?.let { m ->
            val y = m.groupValues[1].toInt()
            val mo = m.groupValues[2].toInt()
            val d = m.groupValues[3].toInt()
            val ms = toEpochMs(y, mo, d, 0, 0, 0) ?: return Triple(null, null, false)
            return Triple(ms, String.format(Locale.ROOT, "%04d-%02d-%02d", y, mo, d), true)
        }

        return Triple(null, null, false)
    }

    private fun toEpochMs(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long? {
        if (year !in 1..9999 || month !in 1..12 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        val maxDay = when (month) {
            2 -> if (year % 400 == 0 || (year % 4 == 0 && year % 100 != 0)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }
        if (day !in 1..maxDay) return null
        val calendar = GregorianCalendar(zone, Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        return calendar.timeInMillis
    }

    private fun formatDateInZone(epochMs: Long): String {
        val calendar = GregorianCalendar(zone, Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            timeInMillis = epochMs
        }
        return String.format(
            Locale.ROOT, "%04d-%02d-%02d",
            calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
        )
    }
}

/** 预演与提交前复检共用同一套评估器，确保漂移判定口径 100% 一致。 */
private class BatchEvaluator(private val session: ReconcileSession) {
    private val activeAccountIds: Set<String> = session.db.rawQuery(
        "SELECT id FROM accounts WHERE ledger_id = ? AND archived = 0",
        arrayOf(session.ledgerId),
    ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }

    private val seenIdentities = mutableMapOf<IdentityKey, String>()
    private val seenExpenseAmounts = mutableMapOf<IdentityKey, Long>()
    private val seenRefundedOnBatchOrigin = mutableMapOf<IdentityKey, Long>()
    private val seenRefundedOnDbOrigin = mutableMapOf<String, Long>()

    fun account(paymentMethod: String): String? {
        val cleaned = cleanOptionalCell(paymentMethod)
        if (cleaned.isEmpty()) return null
        val candidate = when {
            cleaned.contains("银行") || cleaned.contains("储蓄卡") || cleaned.contains("信用卡") ->
                LedgerV2DefaultSeed.ACC_BANK
            cleaned.contains("零钱") || cleaned.contains("微信") ->
                LedgerV2DefaultSeed.ACC_WECHAT
            cleaned.contains("支付宝") || cleaned.contains("余额宝") || cleaned.contains("花呗") ->
                LedgerV2DefaultSeed.ACC_ALIPAY
            cleaned.contains("校园卡") ->
                LedgerV2DefaultSeed.ACC_CAMPUS
            cleaned.contains("现金") ->
                LedgerV2DefaultSeed.ACC_CASH
            else -> null
        }
        return candidate?.takeIf { it in activeAccountIds }
    }

    fun evaluate(rowId: String, clue: ReviewCluePayload, feeCents: Long?): StagedImportRow {
        val rowIndex = requireNotNull(clue.rowIndex) { "账单行缺少 rowIndex" }
        val suggestedAccount = clue.accountId?.takeIf { it in activeAccountIds } ?: account(clue.channel)

        // 1. 无效/关闭状态直接跳过
        if (BILL_INVALID_STATUSES.any { it in clue.rawStatus }) {
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.INVALID_STATUS, defaultSelected = false, selected = false,
                clue, null, suggestedAccount, null, null, emptyList(), feeCents, "交易未付款或已关闭，跳过导入",
            )
        }

        // 2. 原文件原行已处理 -> 精确重复
        session.byFile(clue)?.let { match ->
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.DUPLICATE_EXACT, defaultSelected = false, selected = false,
                clue, null, suggestedAccount, null, match.tx?.id, emptyList(), feeCents, "该文件行已处理过",
            )
        }

        // 3. 可靠业务单号查重（先正式库，再批内前面已选行）
        val identityKey = clue.externalBusinessId.takeIf { it.isNotEmpty() }?.let {
            IdentityKey(clue.platform, clue.platformAccountScope, clue.eventType, it)
        }
        session.byIdentity(clue)?.let { match ->
            val (link, tx) = match
            if (link.disposition == SourceLinkDisposition.IGNORED) {
                return StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.DUPLICATE_EXACT, defaultSelected = false, selected = false,
                    clue, null, suggestedAccount, null, null, emptyList(), feeCents, "该单号已被忽略",
                )
            }
            if (link.disposition == SourceLinkDisposition.VOIDED || tx?.status == TxStatus.VOIDED) {
                return StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.STATUS_CHANGE, defaultSelected = true, selected = true,
                    clue, null, suggestedAccount, null, tx?.id, emptyList(), feeCents, "已作废单号再次出现，需核对",
                )
            }
            if (tx == null || (clue.amountCents != null && clue.amountCents != tx.amountCents) ||
                (clue.txKind != null && clue.txKind != tx.kind)
            ) {
                return StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.STATUS_CHANGE, defaultSelected = true, selected = true,
                    clue, null, suggestedAccount, null, tx?.id, emptyList(), feeCents, "同单号信息冲突，需核对",
                )
            }
            if (tx.status == TxStatus.PENDING_ACCOUNT && suggestedAccount != null) {
                return StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.STATUS_CHANGE, defaultSelected = true, selected = true,
                    clue, tx.categoryId, suggestedAccount, null, tx.id, emptyList(), feeCents, "同单号可补全扣款账户",
                )
            }
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.DUPLICATE_EXACT, defaultSelected = false, selected = false,
                clue, tx.categoryId, suggestedAccount, null, tx.id, emptyList(), feeCents, "该官方单号已导入过",
            )
        }
        if (identityKey != null && identityKey in seenIdentities) {
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.DUPLICATE_EXACT, defaultSelected = false, selected = false,
                clue, null, suggestedAccount, null, seenIdentities[identityKey], emptyList(), feeCents, "同批次内单号重复",
            )
        }

        // 4. 关键事实缺失 -> 含糊待核
        val txKind = clue.txKind
        val amount = clue.amountCents?.takeIf { it > 0L }
        val occurredAt = clue.occurredAt
        if (txKind == null || amount == null || occurredAt == null) {
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.AMBIGUOUS, defaultSelected = true, selected = true,
                clue, null, suggestedAccount, null, null, emptyList(), feeCents, "缺少明确方向、金额或时间",
            )
        }

        val batchMarker = "batch:$rowIndex"
        return when (txKind) {
            TxKind.REFUND -> evaluateRefund(rowId, rowIndex, clue, amount, suggestedAccount, identityKey, batchMarker)
            TxKind.TRANSFER -> {
                if (identityKey != null) seenIdentities[identityKey] = batchMarker
                StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.TRANSFER_OUT, defaultSelected = true, selected = true,
                    clue, null, suggestedAccount, null, null, emptyList(), feeCents, "本人账户转移，本金不计消费",
                )
            }
            TxKind.FEE -> {
                if (identityKey != null) seenIdentities[identityKey] = batchMarker
                StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.TRANSFER_FEE, defaultSelected = true, selected = true,
                    clue, null, suggestedAccount, null, null, emptyList(), feeCents, "转账手续费",
                )
            }
            TxKind.EXPENSE, TxKind.INCOME -> {
                val direction = if (txKind == TxKind.INCOME) RuleDirection.INCOME else RuleDirection.EXPENSE
                val decision = LedgerClassifier.classifyInDb(
                    session.db, session.ledgerId,
                    ClassificationRequest(
                        direction = direction,
                        payee = clue.payee,
                        note = clue.note,
                        platform = clue.platform,
                        billCategoryHint = clue.billCategoryHint,
                        manualCategoryId = clue.categoryId,
                    ),
                )
                if (txKind == TxKind.INCOME && suggestedAccount == null) {
                    return StagedImportRow(
                        rowId, rowIndex, ImportRowCategory.AMBIGUOUS, defaultSelected = true, selected = true,
                        clue, decision.categoryId, null, decision, null, emptyList(), feeCents, "收入缺少明确到账账户",
                    )
                }
                val candidates = findCandidates(clue, txKind, amount, occurredAt)
                if (candidates.isNotEmpty()) {
                    return StagedImportRow(
                        rowId, rowIndex, ImportRowCategory.SUSPECTED_DUPLICATE, defaultSelected = true, selected = true,
                        clue, decision.categoryId, suggestedAccount, decision, candidates.first(), candidates,
                        feeCents, "存在同方向同金额的相近交易，提交后将进入待核对",
                    )
                }
                if (identityKey != null) {
                    seenIdentities[identityKey] = batchMarker
                    if (txKind == TxKind.EXPENSE) seenExpenseAmounts[identityKey] = amount
                }
                val rowCat = if (txKind == TxKind.INCOME) ImportRowCategory.NEW_INCOME else ImportRowCategory.NEW_EXPENSE
                StagedImportRow(
                    rowId, rowIndex, rowCat, defaultSelected = true, selected = true,
                    clue, decision.categoryId, suggestedAccount, decision, null, emptyList(), feeCents, "新增交易",
                )
            }
        }
    }

    private fun evaluateRefund(
        rowId: String,
        rowIndex: Int,
        clue: ReviewCluePayload,
        amount: Long,
        suggestedAccount: String?,
        identityKey: IdentityKey?,
        batchMarker: String,
    ): StagedImportRow {
        val relatedId = clue.relatedBusinessId
        if (relatedId.isBlank()) {
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.REFUND_UNMATCHED, defaultSelected = true, selected = true,
                clue, null, suggestedAccount, null, null, emptyList(), null, "退款缺少关联原单号，需核对",
            )
        }
        val origKey = IdentityKey(clue.platform, clue.platformAccountScope, SourceEventType.PAYMENT, relatedId)

        // 先查正式库原单
        val dbOriginal = session.byIdentity(
            clue.copy(eventType = SourceEventType.PAYMENT, externalBusinessId = relatedId),
        )?.takeIf { it.link.disposition == SourceLinkDisposition.ACTIVE }?.tx?.takeIf {
            (it.kind == TxKind.EXPENSE || it.kind == TxKind.FEE) &&
                (it.status == TxStatus.POSTED || it.status == TxStatus.PENDING_ACCOUNT)
        }
        if (dbOriginal != null) {
            val alreadyRefunded = existingRefunded(dbOriginal.id) + (seenRefundedOnDbOrigin[dbOriginal.id] ?: 0L)
            if (amount > dbOriginal.amountCents - alreadyRefunded) {
                return StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.STATUS_CHANGE, defaultSelected = true, selected = true,
                    clue, null, suggestedAccount, null, dbOriginal.id, emptyList(), null, "累计退款超过原单金额，需核对",
                )
            }
            if (identityKey != null) seenIdentities[identityKey] = batchMarker
            seenRefundedOnDbOrigin[dbOriginal.id] = (seenRefundedOnDbOrigin[dbOriginal.id] ?: 0L) + amount
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.REFUND_MATCHED, defaultSelected = true, selected = true,
                clue, null, suggestedAccount, null, dbOriginal.id, emptyList(), null, "已匹配正式库原支出",
            )
        }

        // 再查同批次前面已预演出的原支出
        val batchOriginalMarker = seenIdentities[origKey]
        val batchOriginalAmount = seenExpenseAmounts[origKey]
        if (batchOriginalMarker != null && batchOriginalAmount != null) {
            val alreadyRefunded = seenRefundedOnBatchOrigin[origKey] ?: 0L
            if (amount > batchOriginalAmount - alreadyRefunded) {
                return StagedImportRow(
                    rowId, rowIndex, ImportRowCategory.STATUS_CHANGE, defaultSelected = true, selected = true,
                    clue, null, suggestedAccount, null, batchOriginalMarker, emptyList(), null, "累计退款超过同批原单金额",
                )
            }
            if (identityKey != null) seenIdentities[identityKey] = batchMarker
            seenRefundedOnBatchOrigin[origKey] = alreadyRefunded + amount
            return StagedImportRow(
                rowId, rowIndex, ImportRowCategory.REFUND_MATCHED, defaultSelected = true, selected = true,
                clue, null, suggestedAccount, null, batchOriginalMarker, emptyList(), null, "已匹配同批次原支出",
            )
        }

        return StagedImportRow(
            rowId, rowIndex, ImportRowCategory.REFUND_UNMATCHED, defaultSelected = true, selected = true,
            clue, null, suggestedAccount, null, null, emptyList(), null, "未找到对应原支出，提交后将进入待核对",
        )
    }

    private fun existingRefunded(originalId: String): Long = session.db.rawQuery(
        """
        SELECT COALESCE(SUM(amount_cents), 0) FROM transactions
        WHERE ledger_id = ? AND related_tx_id = ? AND kind = 'refund' AND status != 'voided'
        """,
        arrayOf(session.ledgerId, originalId),
    ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    /** 与 ReconcileSession.candidates 保持完全一致的相似候选判定口径。 */
    private fun findCandidates(clue: ReviewCluePayload, kind: TxKind, amount: Long, at: Long): List<String> {
        val day = clue.bizDate ?: ""
        val args = mutableListOf(session.ledgerId, kind.code, amount.toString(), day)
        val time = if (clue.occurredTimeEstimated) "t.biz_date = ?" else {
            args.add((at.coerceAtLeast(Long.MIN_VALUE + 300_000L) - 300_000L).toString())
            args.add((at.coerceAtMost(Long.MAX_VALUE - 300_000L) + 300_000L).toString())
            """((t.occurred_time_estimated = 1 AND t.biz_date = ?) OR
                (t.occurred_time_estimated = 0 AND t.occurred_at BETWEEN ? AND ?))"""
        }
        val exclude = if (clue.externalBusinessId.isEmpty()) "" else {
            args.addAll(listOf(clue.platform, clue.platformAccountScope, clue.eventType.code, clue.externalBusinessId))
            """
            AND NOT EXISTS (
                SELECT 1 FROM source_links s WHERE s.ledger_id = t.ledger_id AND s.transaction_id = t.id
                AND s.platform = ? AND s.platform_account_scope = ? AND s.event_type = ?
                AND s.external_business_id != '' AND s.external_business_id != ?
            )
            """
        }
        return session.db.rawQuery(
            """
            SELECT t.id FROM transactions t
            WHERE t.ledger_id = ? AND t.kind = ? AND t.amount_cents = ? AND t.status != 'voided'
              AND $time $exclude ORDER BY t.occurred_at, t.rowid
            """,
            args.toTypedArray(),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }
}

/** 检测预演快照与提交前重评结果之间的实质漂移。 */
private fun StagedImportRow.drift(current: StagedImportRow, patch: ImportRowOverride): ImportRowDrift? {
    // 若用户显式补选账户把原本缺账户的含糊收入转为可入账，不算意外漂移。
    val intentionallyCompletedIncome = category == ImportRowCategory.AMBIGUOUS &&
        current.category == ImportRowCategory.NEW_INCOME &&
        patch.accountId is FieldPatch.Set
    if (!intentionallyCompletedIncome && category != current.category) {
        return ImportRowDrift(
            rowIndex, category, current.category, matchedTxId, current.matchedTxId,
            "账单行归类由 ${category.code} 变为 ${current.category.code}",
        )
    }
    if (matchedTxId != current.matchedTxId) {
        return ImportRowDrift(
            rowIndex, category, current.category, matchedTxId, current.matchedTxId,
            "账单行匹配交易已变化",
        )
    }
    if (candidateTxIds != current.candidateTxIds) {
        return ImportRowDrift(
            rowIndex, category, current.category, matchedTxId, current.matchedTxId,
            "账单行疑似重复候选集合已变化",
        )
    }
    return null
}

/** 在同一写事务内逐行提交已通过复检的选中行，统一复用 ReconcileSession。 */
private fun ReconcileSession.commitRows(
    batch: StagedImportBatchPreview,
    selected: List<SelectedRow>,
    baseRevision: Long,
): ImportCommitResult {
    val postedTxIds = mutableListOf<String>()
    val enrichedTxIds = mutableListOf<String>()
    val queuedReviewIds = mutableListOf<String>()
    var skippedCount = batch.rows.size - selected.size
    var savedRuleCount = 0

    for ((row, patch) in selected) {
        val clue = row.clue
        val effectiveAccountId = clue.accountId ?: row.suggestedAccountId
        val manualCategoryId = when (val catPatch = patch.categoryId) {
            FieldPatch.Unchanged -> null
            is FieldPatch.Set -> catPatch.value
        }
        val ruleCategoryId = manualCategoryId ?: row.suggestedCategoryId
        val ruleDraft = if (patch.rememberRule && clue.payee.isNotBlank() && ruleCategoryId != null &&
            (clue.txKind == TxKind.EXPENSE || clue.txKind == TxKind.INCOME)
        ) {
            PayeeRuleUpsertDraft(
                payeeKeyword = clue.payee,
                categoryId = ruleCategoryId,
                defaultNote = null,
                preserveExistingDefaultNote = true,
            )
        } else null

        val cmd = IngestClueCommand(
            sourceKind = ClueSourceKind.BILL_IMPORT,
            eventType = clue.eventType,
            txKind = clue.txKind,
            amountCents = clue.amountCents,
            occurredAt = clue.occurredAt,
            occurredTimeEstimated = clue.occurredTimeEstimated,
            bizDate = clue.bizDate,
            platform = clue.platform,
            platformAccountScope = clue.platformAccountScope,
            channel = clue.channel,
            payee = clue.payee,
            accountId = effectiveAccountId,
            manualCategoryId = manualCategoryId,
            billCategoryHint = clue.billCategoryHint,
            note = clue.note,
            externalBusinessId = clue.externalBusinessId,
            relatedBusinessId = clue.relatedBusinessId,
            fileFingerprint = clue.fileFingerprint,
            rowIndex = clue.rowIndex,
            rawStatus = clue.rawStatus,
            rememberRule = ruleDraft,
        )

        val result = ingest(cmd)
        when (result.outcome) {
            IngestionOutcomeKind.POSTED, IngestionOutcomeKind.POSTED_PENDING_ACCOUNT -> {
                val tx = checkNotNull(result.transaction)
                postedTxIds.add(tx.id)
                if (result.upsertedRule != null) savedRuleCount++
                // 提现附带手续费：挂载到刚生成的转账交易，不重复占用原提现单号或文件行唯一键。
                val feeCents = row.feeCents
                if (tx.kind == TxKind.TRANSFER && feeCents != null && feeCents > 0L && effectiveAccountId != null) {
                    val feeClue = ReviewCluePayload(
                        sourceKind = ClueSourceKind.BILL_IMPORT,
                        eventType = SourceEventType.FEE,
                        txKind = TxKind.FEE,
                        amountCents = feeCents,
                        occurredAt = tx.occurredAt,
                        occurredTimeEstimated = tx.occurredTimeEstimated,
                        bizDate = tx.bizDate,
                        platform = tx.platform,
                        platformAccountScope = clue.platformAccountScope,
                        channel = tx.channel,
                        payee = tx.payee,
                        categoryId = null,
                        accountId = effectiveAccountId,
                        note = "提现手续费",
                        externalBusinessId = "",
                        fileFingerprint = "",
                        rowIndex = null,
                        rawStatus = clue.rawStatus,
                    )
                    val feeResult = post(feeClue, txId = null, rule = null, relatedTxId = tx.id, confirmed = true)
                    postedTxIds.add(checkNotNull(feeResult.transaction).id)
                }
            }
            IngestionOutcomeKind.ENRICHED_EXISTING -> {
                enrichedTxIds.add(checkNotNull(result.transaction).id)
                if (result.upsertedRule != null) savedRuleCount++
            }
            IngestionOutcomeKind.QUEUED_FOR_REVIEW -> {
                queuedReviewIds.add(checkNotNull(result.reviewItem).id)
            }
            IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, IngestionOutcomeKind.IGNORED_INVALID -> {
                skippedCount++
            }
        }
    }

    val applied = postedTxIds.isNotEmpty() || enrichedTxIds.isNotEmpty() ||
        queuedReviewIds.isNotEmpty() || savedRuleCount > 0
    val nextRevision = if (applied) Math.incrementExact(baseRevision) else baseRevision
    return ImportCommitResult(
        status = ImportCommitStatus.COMMITTED,
        batchId = batch.batchId,
        previewRevision = batch.previewRevision,
        currentRevision = nextRevision,
        postedTxIds = postedTxIds,
        enrichedTxIds = enrichedTxIds,
        queuedReviewIds = queuedReviewIds,
        skippedCount = skippedCount,
        savedRuleCount = savedRuleCount,
    )
}
