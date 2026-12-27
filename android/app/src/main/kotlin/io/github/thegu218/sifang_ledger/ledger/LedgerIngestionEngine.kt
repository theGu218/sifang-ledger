package io.github.thegu218.sifang_ledger.ledger

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.LedgerMeta
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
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

/** 统一接收手记、账单和自动采集线索。查重、记账、规则和回执使用同一次写事务。 */
class LedgerIngestionEngine(private val database: LedgerV2Database) {
    /** 同一操作先重放回执。只有新交易或充实原单才登记回执的交易编号。 */
    fun ingestClue(ctx: OperationContext, cmd: IngestClueCommand): LedgerV2WriteOutcome<IngestionResult> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(
            ctx, now,
            // R07：临时载荷只写入待核对表。重试已通过载荷哈希校验，可从同一命令还原它。
            deserializeResult = { json ->
                val saved = ReconcileReceipts.decodeIngestion(json)
                val item = saved.reviewItem
                if (item == null) saved else saved.copy(reviewItem = item.copy(clue = cmd.clue(item.conflictSummary)))
            },
            serializeResult = { result ->
                ReconcileReceipts.encodeIngestion(result.copy(reviewItem = result.reviewItem?.copy(clue = null)))
            },
            extractResultTxId = {
                when (it.outcome) {
                    IngestionOutcomeKind.POSTED, IngestionOutcomeKind.POSTED_PENDING_ACCOUNT,
                    IngestionOutcomeKind.ENRICHED_EXISTING -> it.transaction?.id
                    else -> null
                }
            },
        ) { db, meta ->
            val result = ReconcileSession(db, meta, now).ingest(cmd)
            val status = when (result.outcome) {
                IngestionOutcomeKind.IGNORED_INVALID, IngestionOutcomeKind.REUSED_PREVIOUS_DECISION -> ReceiptStatus.NO_OP
                else -> ReceiptStatus.APPLIED
            }
            status to result
        }
    }
}

private val invalidStatuses = listOf(
    "交易关闭", "已关闭", "等待付款", "待付款", "等待支付", "待支付", "未付款", "未支付",
    "支付失败", "付款失败", "扣款失败", "交易失败", "已取消", "待买家付款", "交易取消", "扣款未成功",
)

private fun IngestClueCommand.clue(reason: String = "") = ReviewCluePayload(
    sourceKind = sourceKind,
    eventType = when (txKind) {
        TxKind.REFUND -> SourceEventType.REFUND
        TxKind.FEE -> SourceEventType.FEE
        else -> eventType
    },
    txKind = txKind, amountCents = amountCents, occurredAt = occurredAt,
    occurredTimeEstimated = occurredTimeEstimated, bizDate = bizDate,
    platform = platform.trim(), platformAccountScope = platformAccountScope.trim(),
    channel = channel, payee = payee, categoryId = manualCategoryId, accountId = accountId, note = note,
    billCategoryHint = billCategoryHint, externalBusinessId = externalBusinessId.trim(),
    relatedBusinessId = relatedBusinessId.trim(), fileFingerprint = fileFingerprint.trim(),
    rowIndex = rowIndex, rawStatus = rawStatus, reason = reason,
)

internal data class SourceMatch(val link: LedgerV2SourceLink, val tx: LedgerV2Transaction?)

internal fun reconcileCheck(condition: Boolean, message: String) {
    if (!condition) throw LedgerValidationException(message)
}

internal fun LedgerV2Transaction.lockedFields(): MutableSet<String> =
    if (manualOverrides.isBlank()) mutableSetOf() else ReconcileReceipts.decodeStringList(manualOverrides).toMutableSet()

/** 只在当前账本的写回调内使用。人工裁决复用这里的来源约束、退款上限和分录规则。 */
internal class ReconcileSession(val db: SQLiteDatabase, meta: LedgerMeta, val now: Long) {
    val ledgerId = meta.ledgerId
    private val timezone = meta.timezoneId

    fun ingest(cmd: IngestClueCommand): IngestionResult {
        if (invalidStatuses.any { it in cmd.rawStatus }) return IngestionResult(IngestionOutcomeKind.IGNORED_INVALID)
        val clue = cmd.clue()
        reconcileCheck(clue.rowIndex == null || clue.rowIndex >= 0, "文件行号不能为负数")

        // 原文件原行的人工决定优先于单号，换文件后才重新判断业务身份。
        byFile(clue)?.let { return it.reused() }
        byIdentity(clue)?.let { match ->
            val (link, tx) = match
            if (link.disposition == SourceLinkDisposition.IGNORED) return match.reused()
            if (link.disposition == SourceLinkDisposition.VOIDED || tx?.status == TxStatus.VOIDED) {
                val voided = if (link.disposition == SourceLinkDisposition.VOIDED) link else {
                    db.execSQL(
                        "UPDATE source_links SET disposition = 'voided', updated_at = ? WHERE ledger_id = ? AND id = ?",
                        arrayOf<Any>(now, ledgerId, link.id),
                    )
                    link.copy(disposition = SourceLinkDisposition.VOIDED, updatedAt = now)
                }
                // 作废交易不再允许补扣款，原缺账户项也不应继续持有临时线索。
                if (tx?.status == TxStatus.VOIDED) supersedeMissingAccount(tx.id)
                return queue(clue, ReviewItemKind.VOIDED_REAPPEARED, "已作废交易再次出现", tx?.id, link = voided)
            }
            if (tx == null || (clue.amountCents != null && clue.amountCents != tx.amountCents) ||
                (clue.txKind != null && clue.txKind != tx.kind)
            ) {
                return queue(clue, ReviewItemKind.STATUS_CONFLICT, "同一单号的交易信息冲突", tx?.id, link = link)
            }
            return enrich(tx, clue, link, cmd.rememberRule)
        }
        return post(clue, cmd.txId, cmd.rememberRule, cmd.relatedTxId, recordedAt = cmd.recordedAt, confirmed = false)
    }

    private fun SourceMatch.reused() = IngestionResult(
        IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, transaction = tx, sourceLink = link,
    )

    private fun queue(
        clue: ReviewCluePayload,
        kind: ReviewItemKind,
        reason: String,
        primaryId: String? = null,
        candidates: List<String> = emptyList(),
        link: LedgerV2SourceLink? = null,
    ) = IngestionResult(
        IngestionOutcomeKind.QUEUED_FOR_REVIEW, sourceLink = link,
        reviewItem = openReview(clue, kind, reason, primaryId, candidates), message = reason,
    )

    private fun openReview(
        clue: ReviewCluePayload,
        kind: ReviewItemKind,
        reason: String,
        primaryId: String?,
        candidates: List<String> = emptyList(),
    ): LedgerV2ReviewItem {
        val payload = clue.copy(reason = reason)
        val item = LedgerV2ReviewItem(
            ledgerId, newId(), kind, ReviewItemStatus.OPEN, primaryId, candidates, payload,
            reason, 1L, now, now, null,
        )
        db.execSQL(
            """
            INSERT INTO review_items (ledger_id, id, kind, status, primary_tx_id, candidate_tx_ids_json,
                                      clue_json, conflict_summary, created_at, updated_at)
            VALUES (?, ?, ?, 'open', ?, ?, ?, ?, ?, ?)
            """,
            arrayOf<Any?>(
                ledgerId, item.id, kind.code, primaryId, ReconcileReceipts.encodeStringList(candidates),
                ReconcileReceipts.encodeClue(payload), reason, now, now,
            ),
        )
        return item
    }

    /** 自动摄入先查相似交易。人工决定另记一笔时只跳过相似提示，仍校验金额、账户、原单及退款上限。 */
    fun post(
        clue: ReviewCluePayload,
        txId: String?,
        rule: PayeeRuleUpsertDraft?,
        relatedTxId: String? = null,
        recordedAt: Long? = null,
        confirmed: Boolean = true,
        rebind: LedgerV2SourceLink? = null,
    ): IngestionResult {
        fun problem(
            reason: String,
            kind: ReviewItemKind = ReviewItemKind.AMBIGUOUS_CLUE,
            primary: String? = null,
        ): IngestionResult {
            if (confirmed) throw LedgerValidationException(reason)
            return queue(clue, kind, reason, primary)
        }

        val kind = clue.txKind ?: return problem("无法确认本人的收支方向")
        val amount = clue.amountCents?.takeIf { it > 0 } ?: return problem("缺少有效金额")
        val at = clue.occurredAt ?: return problem("缺少交易时间")
        val day = date(clue.bizDate, at)
        var related: String? = null
        when (kind) {
            TxKind.REFUND -> {
                val original = refundOriginal(clue, relatedTxId)
                if (original == null || clue.accountId == null) {
                    return problem("退款缺少有效原单或到账账户", ReviewItemKind.REFUND_UNMATCHED, original?.id)
                }
                if (!refundFits(original, amount)) {
                    return problem("累计退款超过原单金额", ReviewItemKind.STATUS_CONFLICT, original.id)
                }
                related = original.id
            }
            TxKind.TRANSFER -> {
                // 线索只有一个账户。仅明确转出时记在途本金，不能凭到账消息虚构转出方。
                if (clue.accountId == null || clue.eventType != SourceEventType.TRANSFER_OUT) {
                    return problem("转账缺少明确的转出账户或方向")
                }
            }
            TxKind.FEE -> {
                val transfer = relatedTxId?.let { transaction(it) }
                if (clue.accountId == null || transfer?.kind != TxKind.TRANSFER || transfer.status == TxStatus.VOIDED) {
                    return problem("手续费缺少扣款账户或有效转账")
                }
                related = transfer.id
            }
            TxKind.EXPENSE, TxKind.INCOME -> {
                if (kind == TxKind.INCOME && clue.accountId == null) return problem("收入缺少到账账户")
                if (!confirmed) {
                    val ids = candidates(clue, kind, amount, at, day)
                    if (ids.isNotEmpty()) {
                        return queue(clue, ReviewItemKind.SUSPECTED_DUPLICATE, "存在同方向同金额的相近交易", ids.first(), ids)
                    }
                }
            }
        }

        val decision = classify(kind, clue)
        val status = when {
            kind == TxKind.TRANSFER -> TxStatus.IN_TRANSIT
            clue.accountId == null -> TxStatus.PENDING_ACCOUNT
            else -> TxStatus.POSTED
        }
        val tx = LedgerV2Transaction(
            ledgerId, newId(txId), kind, status, amount, at, clue.occurredTimeEstimated, day, recordedAt ?: now,
            clue.platform, clue.channel, clue.payee, decision?.categoryId, clue.note, clue.sourceKind.code,
            related, 1L, if (clue.categoryId != null) "[\"category\"]" else "", now, now,
        )
        db.execSQL(
            """
            INSERT INTO transactions (ledger_id, id, kind, status, amount_cents, occurred_at, occurred_time_estimated,
                biz_date, recorded_at, platform, channel, payee, category_id, note, source, related_tx_id,
                manual_overrides, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            arrayOf<Any?>(
                ledgerId, tx.id, kind.code, status.code, amount, at, tx.occurredTimeEstimated, day, tx.recordedAt,
                tx.platform, tx.channel, tx.payee, tx.categoryId, tx.note, tx.source, related, tx.manualOverrides, now, now,
            ),
        )
        val entry = clue.accountId?.let { entry(tx, it, at, day) }
        val source = bind(clue, tx.id, rebind)
        val pending = if (status == TxStatus.PENDING_ACCOUNT) {
            openReview(clue, ReviewItemKind.MISSING_ACCOUNT, "支出待补扣款账户", tx.id)
        } else null
        return IngestionResult(
            if (pending == null) IngestionOutcomeKind.POSTED else IngestionOutcomeKind.POSTED_PENDING_ACCOUNT,
            tx, listOfNotNull(entry), source, pending, decision, remember(kind, rule),
        )
    }

    private fun refundOriginal(clue: ReviewCluePayload, id: String?): LedgerV2Transaction? {
        val tx = if (id != null) transaction(id) else {
            byIdentity(clue.copy(eventType = SourceEventType.PAYMENT, externalBusinessId = clue.relatedBusinessId))
                ?.takeIf { it.link.disposition == SourceLinkDisposition.ACTIVE }?.tx
        }
        return tx?.takeIf {
            (it.kind == TxKind.EXPENSE || it.kind == TxKind.FEE) &&
                (it.status == TxStatus.POSTED || it.status == TxStatus.PENDING_ACCOUNT)
        }
    }

    // 逐笔从可退余额中扣减，避免两笔大额退款直接相加溢出。
    private fun refundFits(original: LedgerV2Transaction, amount: Long): Boolean = db.rawQuery(
        """
        SELECT amount_cents FROM transactions
        WHERE ledger_id = ? AND related_tx_id = ? AND kind = 'refund' AND status != 'voided'
        """,
        arrayOf(ledgerId, original.id),
    ).use { c ->
        var remaining = original.amountCents
        while (c.moveToNext()) {
            remaining -= c.getLong(0)
            if (remaining < amount) return@use false
        }
        amount <= remaining
    }

    /** 估时按归属日，确切时间允许跨日相差五分钟。同平台账户已有另一可靠单号时排除该候选。 */
    private fun candidates(clue: ReviewCluePayload, kind: TxKind, amount: Long, at: Long, day: String): List<String> {
        val args = mutableListOf(ledgerId, kind.code, amount.toString(), day)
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
        return db.rawQuery(
            """
            SELECT t.id FROM transactions t
            WHERE t.ledger_id = ? AND t.kind = ? AND t.amount_cents = ? AND t.status != 'voided'
              AND $time $exclude ORDER BY t.occurred_at, t.rowid
            """,
            args.toTypedArray(),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    }

    /** 单号是文本，前导零、平台、账号范围和事件类型都参与匹配。 */
    fun byIdentity(clue: ReviewCluePayload): SourceMatch? {
        if (clue.externalBusinessId.isBlank()) return null
        return findSource(
            """s.platform = ? AND s.platform_account_scope = ? AND s.event_type = ?
               AND s.external_business_id != '' AND s.external_business_id = ?""",
            clue.platform, clue.platformAccountScope, clue.eventType.code, clue.externalBusinessId,
        )
    }

    fun byFile(clue: ReviewCluePayload): SourceMatch? {
        if (clue.fileFingerprint.isBlank() || clue.rowIndex == null) return null
        return findSource(
            "s.file_fingerprint != '' AND s.file_fingerprint = ? AND s.row_index = ?",
            clue.fileFingerprint, clue.rowIndex.toString(),
        )
    }

    private fun findSource(where: String, vararg args: String): SourceMatch? = db.rawQuery(
        """
        SELECT $SOURCE_COLUMNS, t.* FROM source_links s
        LEFT JOIN transactions t ON t.ledger_id = s.ledger_id AND t.id = s.transaction_id
        WHERE s.ledger_id = ? AND $where
        """,
        arrayOf(ledgerId, *args),
    ).use { c ->
        if (!c.moveToFirst()) return@use null
        val link = c.sourceLink(ledgerId)
        SourceMatch(link, if (link.transactionId == null) null else c.transactionRow())
    }

    /**
     * 一个单号只占一个唯一键。后续文件可补入空的原行位置，已有其他原行时为新行单独留凭据。
     * 只有作废来源可按明确裁决改绑新交易或转为忽略，不解绑有效交易。
     */
    fun bind(clue: ReviewCluePayload, txId: String?, existing: LedgerV2SourceLink? = null): LedgerV2SourceLink {
        val disposition = if (txId == null) SourceLinkDisposition.IGNORED else SourceLinkDisposition.ACTIVE
        if (existing == null) {
            val link = LedgerV2SourceLink(
                ledgerId, newId(), txId, clue.sourceKind, clue.platform, clue.platformAccountScope,
                clue.eventType, clue.externalBusinessId, clue.fileFingerprint, clue.rowIndex, disposition,
                clue.rawStatus, now, now,
            )
            db.execSQL(
                """
                INSERT INTO source_links (ledger_id, id, transaction_id, source_kind, platform, platform_account_scope,
                    event_type, external_business_id, file_fingerprint, row_index, disposition, raw_status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                arrayOf<Any?>(
                    ledgerId, link.id, txId, link.sourceKind.code, link.platform, link.platformAccountScope,
                    link.eventType.code, link.externalBusinessId, link.fileFingerprint, link.rowIndex,
                    disposition.code, link.rawStatus, now, now,
                ),
            )
            return link
        }

        reconcileCheck(
            existing.transactionId == txId || existing.disposition == SourceLinkDisposition.VOIDED,
            "不能改绑已有的有效来源",
        )
        if (existing.transactionId != txId && txId != null) {
            // 不同文件可能各自留有无单号的原行凭据。重记时一并迁移同一账户和事件下的这些行。
            db.execSQL(
                """
                UPDATE source_links SET transaction_id = ?, disposition = 'active', updated_at = ?
                WHERE ledger_id = ? AND transaction_id = ? AND platform = ? AND platform_account_scope = ?
                  AND event_type = ? AND external_business_id = '' AND file_fingerprint != '' AND row_index IS NOT NULL
                """,
                arrayOf<Any?>(
                    txId, now, ledgerId, existing.transactionId, existing.platform, existing.platformAccountScope,
                    existing.eventType.code,
                ),
            )
        }
        val hasRow = clue.fileFingerprint.isNotEmpty() && clue.rowIndex != null
        val fillRow = hasRow && (existing.fileFingerprint.isEmpty() || existing.rowIndex == null)
        if (hasRow && !fillRow && (existing.fileFingerprint != clue.fileFingerprint || existing.rowIndex != clue.rowIndex)) {
            bind(clue.copy(externalBusinessId = ""), txId)
        }
        val updated = existing.copy(
            transactionId = txId, disposition = disposition, updatedAt = now,
            rawStatus = clue.rawStatus.ifBlank { existing.rawStatus },
            fileFingerprint = if (fillRow) clue.fileFingerprint else existing.fileFingerprint,
            rowIndex = if (fillRow) clue.rowIndex else existing.rowIndex,
        )
        db.execSQL(
            """
            UPDATE source_links SET transaction_id = ?, disposition = ?, raw_status = ?, file_fingerprint = ?,
                row_index = ?, updated_at = ? WHERE ledger_id = ? AND id = ?
            """,
            arrayOf<Any?>(
                txId, disposition.code, updated.rawStatus, updated.fileFingerprint, updated.rowIndex, now, ledgerId, existing.id,
            ),
        )
        return updated
    }

    private fun enrich(
        tx: LedgerV2Transaction,
        clue: ReviewCluePayload,
        link: LedgerV2SourceLink,
        rule: PayeeRuleUpsertDraft?,
    ): IngestionResult {
        val locked = tx.lockedFields()
        fun fill(field: String, old: String, value: String) = if (old.isBlank() && field !in locked) value else old

        val payee = fill("payee", tx.payee, clue.payee)
        val note = fill("note", tx.note, clue.note)
        val decision = if (tx.categoryId == null && "category" !in locked) {
            classify(tx.kind, clue.copy(payee = payee, note = note))
        } else null
        val overrides = if (decision?.source == ClassificationSource.MANUAL_OVERRIDE) {
            ReconcileReceipts.encodeStringList((locked + "category").toList())
        } else tx.manualOverrides
        val edited = tx.copy(
            platform = fill("platform", tx.platform, clue.platform), channel = fill("channel", tx.channel, clue.channel),
            payee = payee, note = note, categoryId = tx.categoryId ?: decision?.categoryId, manualOverrides = overrides,
        )
        val assigned = if (tx.status == TxStatus.PENDING_ACCOUNT && clue.accountId != null) {
            assign(edited, clue.accountId)
        } else null
        val saved = if (assigned != null || edited != tx) update(assigned ?: edited) else tx
        return IngestionResult(
            IngestionOutcomeKind.ENRICHED_EXISTING, saved, activeEntries(tx.id), bind(clue, tx.id, link),
            classification = decision, upsertedRule = remember(tx.kind, rule),
        )
    }

    fun transaction(id: String): LedgerV2Transaction? = db.rawQuery(
        "SELECT * FROM transactions WHERE ledger_id = ? AND id = ?", arrayOf(ledgerId, id),
    ).use { if (it.moveToFirst()) it.transactionRow() else null }

    private fun Cursor.transactionRow(): LedgerV2Transaction {
        fun text(name: String): String = getString(getColumnIndexOrThrow(name))
        fun number(name: String) = getLong(getColumnIndexOrThrow(name))
        return LedgerV2Transaction(
            ledgerId, text("id"),
            TxKind.fromCode(text("kind")) ?: throw LedgerValidationException("交易类型无效"),
            TxStatus.fromCode(text("status")) ?: throw LedgerValidationException("交易状态无效"),
            number("amount_cents"), number("occurred_at"), number("occurred_time_estimated") != 0L,
            text("biz_date"), number("recorded_at"), text("platform"), text("channel"), text("payee"),
            getString(getColumnIndexOrThrow("category_id")), text("note"), text("source"),
            getString(getColumnIndexOrThrow("related_tx_id")), number("record_version"),
            text("manual_overrides"), number("created_at"), number("updated_at"),
        )
    }

    /** 核对与补充信息只写允许变更的字段。一笔交易在一次裁决内仅递增一次版本。 */
    fun update(tx: LedgerV2Transaction): LedgerV2Transaction {
        val next = tx.copy(recordVersion = Math.incrementExact(tx.recordVersion), updatedAt = now)
        val values = ContentValues().apply {
            put("status", next.status.code)
            put("platform", next.platform)
            put("channel", next.channel)
            put("payee", next.payee)
            put("category_id", next.categoryId)
            put("note", next.note)
            put("manual_overrides", next.manualOverrides)
            put("record_version", next.recordVersion)
            put("updated_at", now)
        }
        val rows = db.update(
            "transactions", values, "ledger_id = ? AND id = ? AND record_version = ?",
            arrayOf(ledgerId, tx.id, tx.recordVersion.toString()),
        )
        if (rows != 1) throw VersionConflictException("交易版本已变化：${tx.id}")
        return next
    }

    /** 补扣款时沿用原单日期。若从缺账户项本身发起，该项由调用方单独结案。 */
    fun assign(
        tx: LedgerV2Transaction,
        accountId: String,
        entryAt: Long? = null,
        entryDate: String? = null,
        resolvingId: String? = null,
    ): LedgerV2Transaction {
        reconcileCheck(tx.kind == TxKind.EXPENSE && tx.status == TxStatus.PENDING_ACCOUNT, "仅待核支出允许补账户")
        reconcileCheck(activeEntries(tx.id).isEmpty(), "待核支出已有有效分录")
        entry(tx, accountId, entryAt ?: tx.occurredAt, entryDate ?: tx.bizDate)
        supersedeMissingAccount(tx.id, resolvingId)
        return tx.copy(status = TxStatus.POSTED)
    }

    private fun supersedeMissingAccount(txId: String, resolvingId: String? = null) {
        db.execSQL(
            """
            UPDATE review_items SET status = 'superseded', clue_json = '', resolved_at = ?, updated_at = ?,
                record_version = record_version + 1
            WHERE ledger_id = ? AND primary_tx_id = ? AND kind = 'missing_account' AND status = 'open' AND id != ?
            """,
            arrayOf<Any>(now, now, ledgerId, txId, resolvingId.orEmpty()),
        )
    }

    fun activeEntries(txId: String): List<LedgerV2AccountEntry> = db.rawQuery(
        """
        SELECT id, account_id, role, delta_cents, entry_at, entry_date, created_at FROM account_entries
        WHERE ledger_id = ? AND transaction_id = ? AND active = 1 ORDER BY rowid
        """,
        arrayOf(ledgerId, txId),
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                val role = EntryRole.fromCode(c.getString(2)) ?: throw LedgerValidationException("无效分录角色")
                add(LedgerV2AccountEntry(
                    ledgerId, c.getString(0), txId, c.getString(1), role, c.getLong(3), c.getLong(4),
                    c.getString(5), true, c.getLong(6),
                ))
            }
        }
    }

    private fun entry(tx: LedgerV2Transaction, accountId: String, at: Long, day: String): LedgerV2AccountEntry {
        val valid = db.rawQuery(
            "SELECT 1 FROM accounts WHERE ledger_id = ? AND id = ? AND archived = 0",
            arrayOf(ledgerId, accountId),
        ).use { it.moveToFirst() }
        reconcileCheck(valid && accountId.isNotBlank(), "本账本中找不到有效账户")
        val role = if (tx.kind == TxKind.TRANSFER) EntryRole.TRANSFER_OUT else EntryRole.PRIMARY
        val delta = when (tx.kind) {
            TxKind.INCOME, TxKind.REFUND -> tx.amountCents
            else -> -tx.amountCents
        }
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

    private fun classify(kind: TxKind, clue: ReviewCluePayload): ClassificationDecision? {
        if (kind == TxKind.TRANSFER || kind == TxKind.REFUND) {
            reconcileCheck(clue.categoryId == null, "转账和退款不单独分类")
            return null
        }
        return LedgerClassifier.classifyInDb(
            db, ledgerId,
            ClassificationRequest(
                direction(kind), clue.payee, clue.note, clue.platform, clue.billCategoryHint, clue.categoryId,
            ),
        )
    }

    fun checkCategory(kind: TxKind, categoryId: String) {
        val valid = db.rawQuery(
            "SELECT 1 FROM categories WHERE ledger_id = ? AND id = ? AND type = ? AND archived = 0",
            arrayOf(ledgerId, categoryId, direction(kind).code),
        ).use { it.moveToFirst() }
        reconcileCheck(valid && categoryId.isNotBlank(), "分类不存在、已停用或方向错误")
    }

    /** 沿用原写入引擎的关键词归一化及备注保留规则。在独占事务里先查后写，兼容旧版 SQLite。 */
    fun remember(kind: TxKind, draft: PayeeRuleUpsertDraft?): LedgerV2PayeeRule? {
        if (draft == null) return null
        val direction = direction(kind)
        checkCategory(kind, draft.categoryId)
        val keyword = LedgerV2DefaultSeed.normalizeRuleKeyword(draft.payeeKeyword)
        reconcileCheck(keyword.isNotBlank(), "规则关键词不能为空")
        val old = db.rawQuery(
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
        val note = draft.defaultNote ?: if (draft.preserveExistingDefaultNote) old?.defaultNote.orEmpty() else ""
        if (old != null) {
            db.execSQL(
                """
                UPDATE payee_rules SET payee_keyword = ?, category_id = ?, default_note = ?, updated_at = ?
                WHERE ledger_id = ? AND id = ?
                """,
                arrayOf<Any>(draft.payeeKeyword, draft.categoryId, note, now, ledgerId, old.id),
            )
            return old.copy(defaultNote = note)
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

    private fun direction(kind: TxKind): RuleDirection = when (kind) {
        TxKind.EXPENSE, TxKind.FEE -> RuleDirection.EXPENSE
        TxKind.INCOME -> RuleDirection.INCOME
        TxKind.TRANSFER, TxKind.REFUND -> throw LedgerValidationException("转账和退款不单独设置分类或规则")
    }

    private fun newId(id: String? = null): String {
        if (id == null) return UUID.randomUUID().toString()
        reconcileCheck(id.isNotBlank(), "编号不能为空白")
        return id
    }

    /** 显式归属日可与实际时刻不同，缺省按账本时区换日。 */
    private fun date(explicit: String?, at: Long): String {
        if (explicit != null) {
            reconcileCheck(DAY_PATTERN.matches(explicit), "日期格式无效")
            val year = explicit.substring(0, 4).toInt()
            val last = when (explicit.substring(5, 7).toInt()) {
                2 -> if (year % 400 == 0 || (year % 4 == 0 && year % 100 != 0)) 29 else 28
                4, 6, 9, 11 -> 30
                else -> 31
            }
            reconcileCheck(year > 0 && explicit.substring(8).toInt() in 1..last, "日期不存在")
            return explicit
        }
        val zone = TimeZone.getTimeZone(timezone)
        reconcileCheck(zone.id != "GMT" || timezone in TimeZone.getAvailableIDs(), "账本时区无效")
        val calendar = GregorianCalendar(zone, Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            timeInMillis = at
        }
        val year = calendar.get(Calendar.YEAR)
        reconcileCheck(calendar.get(Calendar.ERA) == GregorianCalendar.AD && year in 1..9999, "时间超出支持范围")
        return String.format(
            Locale.ROOT, "%04d-%02d-%02d", year, calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
        )
    }
}

private val DAY_PATTERN = Regex("[0-9]{4}-(0[1-9]|1[0-2])-[0-9]{2}")

// 为与交易同名的列显式取别名，确保左连接读取的交易平台、编号及时间来自交易自身。
internal const val SOURCE_COLUMNS = """
    s.id AS link_id, s.transaction_id, s.source_kind, s.platform AS link_platform, s.platform_account_scope,
    s.event_type, s.external_business_id, s.file_fingerprint, s.row_index, s.disposition, s.raw_status,
    s.created_at AS link_created_at, s.updated_at AS link_updated_at
"""

internal fun Cursor.sourceLink(ledgerId: String) = LedgerV2SourceLink(
    ledgerId, getString(0), getString(1),
    ClueSourceKind.fromCode(getString(2)) ?: throw LedgerValidationException("无效的线索来源"),
    getString(3), getString(4),
    SourceEventType.fromCode(getString(5)) ?: throw LedgerValidationException("无效的来源事件"),
    getString(6), getString(7), if (isNull(8)) null else getInt(8),
    SourceLinkDisposition.fromCode(getString(9)) ?: throw LedgerValidationException("无效的来源状态"),
    getString(10), getLong(11), getLong(12),
)
