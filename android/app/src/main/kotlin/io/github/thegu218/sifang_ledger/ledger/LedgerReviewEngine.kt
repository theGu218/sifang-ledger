package io.github.thegu218.sifang_ledger.ledger

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerV2WriteOutcome
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.ReceiptStatus
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import io.github.thegu218.sifang_ledger.storage.VersionConflictException

/** 待核对状态机。版本校验、裁决、账务变更与临时载荷清理必须同时成功。 */
class LedgerReviewEngine(private val database: LedgerV2Database) {
    /** 默认只列待核对项，传 null 可查看包括已处理决定在内的全部记录。 */
    fun listReviewItems(
        status: ReviewItemStatus? = ReviewItemStatus.OPEN,
        ledgerId: String? = null,
    ): LedgerSnapshot<List<LedgerV2ReviewItem>> = snapshot(ledgerId) { db, id ->
        val filter = if (status == null) "" else " AND status = ?"
        db.rawQuery(
            "SELECT * FROM review_items WHERE ledger_id = ?$filter ORDER BY created_at, rowid",
            listOfNotNull(id, status?.code).toTypedArray(),
        ).use { c -> buildList { while (c.moveToNext()) add(c.reviewItem()) } }
    }

    /** 在同一快照中列出交易的全部来源凭据。 */
    fun listSourceLinksForTransaction(
        transactionId: String,
        ledgerId: String? = null,
    ): LedgerSnapshot<List<LedgerV2SourceLink>> = snapshot(ledgerId) { db, id ->
        db.rawQuery(
            """
            SELECT $SOURCE_COLUMNS FROM source_links s
            WHERE s.ledger_id = ? AND s.transaction_id = ? ORDER BY s.created_at, s.rowid
            """,
            arrayOf(id, transactionId),
        ).use { c -> buildList { while (c.moveToNext()) add(c.sourceLink(id)) } }
    }

    private fun <T> snapshot(ledgerId: String?, read: (SQLiteDatabase, String) -> T): LedgerSnapshot<T> =
        database.readSnapshot(ledgerId) { db, meta, state ->
            LedgerSnapshot(meta.ledgerId, meta.revision, state.switchGeneration, meta.timezoneId, read(db, meta.ledgerId))
        }

    private fun resolve(
        ctx: OperationContext,
        action: ReconcileSession.() -> ReviewResolutionResult,
    ): LedgerV2WriteOutcome<ReviewResolutionResult> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(
            ctx, now, ReconcileReceipts::decodeResolution, ReconcileReceipts::encodeResolution, { it.transaction?.id },
        ) { db, meta ->
            ReceiptStatus.APPLIED to ReconcileSession(db, meta, now).action()
        }
    }

    /** 确认为同一笔，只绑定来源和明确选定的字段，可同时补扣款账户。 */
    fun resolveAsSame(ctx: OperationContext, cmd: ResolveAsSameCommand): LedgerV2WriteOutcome<ReviewResolutionResult> =
        resolve(ctx) { same(cmd) }

    /** 确认为两笔，保留已有交易，按线索建立另一笔。 */
    fun resolveAsSeparate(
        ctx: OperationContext,
        cmd: ResolveAsSeparateCommand,
    ): LedgerV2WriteOutcome<ReviewResolutionResult> = resolve(ctx) { separate(cmd) }

    /** 一组配对只有一个操作回执和一次修订。任一项校验失败时，前面各项的写入也会回滚。 */
    fun resolveGroupPairing(
        ctx: OperationContext,
        cmd: ResolveGroupPairingCommand,
    ): LedgerV2WriteOutcome<GroupPairingResult> {
        val now = System.currentTimeMillis()
        return database.executeIdempotentWrite(
            ctx, now, ReconcileReceipts::decodeGroupPairing, ReconcileReceipts::encodeGroupPairing,
        ) { db, meta ->
            val items = cmd.assignments
            reconcileCheck(items.isNotEmpty(), "配对列表不能为空")
            reconcileCheck(items.distinctBy { it.reviewItemId }.size == items.size, "不能重复裁决同一核对项")
            val targets = items.mapNotNull { it.matchedExistingTxId }
            reconcileCheck(targets.distinct().size == targets.size, "一条已有记录最多只能匹配一笔交易")
            val session = ReconcileSession(db, meta, now)
            val results = items.map { item ->
                if (item.matchedExistingTxId == null) {
                    session.separate(
                        ResolveAsSeparateCommand(
                            item.reviewItemId, item.expectedReviewVersion, item.accountIdForNewOrAssign,
                            item.categoryId, txId = item.newTxId,
                        ),
                    )
                } else {
                    session.same(
                        ResolveAsSameCommand(
                            item.reviewItemId, item.expectedReviewVersion, item.matchedExistingTxId,
                            item.expectedExistingTxVersion ?: throw LedgerValidationException("配对缺少目标交易版本"),
                            assignAccountId = item.accountIdForNewOrAssign,
                            chosenCategoryId = item.categoryId?.let { FieldPatch.Set(it) } ?: FieldPatch.Unchanged,
                        ),
                    )
                }
            }
            ReceiptStatus.APPLIED to GroupPairingResult(results)
        }
    }

    /** 已计支出只补实际扣款，不增加消费金额。 */
    fun resolveMissingAccount(
        ctx: OperationContext,
        cmd: ResolveMissingAccountCommand,
    ): LedgerV2WriteOutcome<ReviewResolutionResult> = resolve(ctx) {
        val item = open(cmd.reviewItemId, cmd.expectedReviewVersion, ReviewItemKind.MISSING_ACCOUNT)
        val tx = target(item.primaryTxId, cmd.expectedTxVersion)
        val saved = update(assign(tx, cmd.accountId, cmd.entryAt, cmd.entryDate, resolvingId = item.id))
        ReviewResolutionResult(finish(item, ReviewItemStatus.RESOLVED_POSTED), saved, activeEntries(tx.id))
    }

    /** 人工确认方向、金额及时间。核对期间其他入口可能已入账，须在当前事务内重新核实身份。 */
    fun resolveAmbiguousClue(
        ctx: OperationContext,
        cmd: ResolveAmbiguousClueCommand,
    ): LedgerV2WriteOutcome<ReviewResolutionResult> = resolve(ctx) {
        val item = open(
            cmd.reviewItemId, cmd.expectedReviewVersion, ReviewItemKind.AMBIGUOUS_CLUE, ReviewItemKind.REFUND_UNMATCHED,
        )
        val clue = item.requireClue()
        reconcileCheck(
            cmd.txKind == TxKind.EXPENSE || cmd.txKind == TxKind.INCOME || cmd.txKind == TxKind.REFUND,
            "请使用转账或手续费专用入口",
        )
        val corrected = clue.copy(
            txKind = cmd.txKind, amountCents = cmd.amountCents, accountId = cmd.accountId,
            eventType = when {
                cmd.txKind == TxKind.REFUND -> SourceEventType.REFUND
                clue.eventType == SourceEventType.REFUND -> SourceEventType.PAYMENT
                else -> clue.eventType
            },
            occurredAt = cmd.occurredAt, bizDate = cmd.bizDate ?: clue.bizDate.takeIf { clue.occurredAt == cmd.occurredAt },
            occurredTimeEstimated = false, categoryId = cmd.categoryId ?: clue.categoryId,
            payee = cmd.payee ?: clue.payee, note = cmd.note ?: clue.note,
        )
        requireUnbound(corrected)
        val posted = post(corrected, cmd.txId, cmd.rememberRule, cmd.relatedTxId ?: item.primaryTxId)
        finishPosted(item, ReviewItemStatus.RESOLVED_POSTED, posted)
    }

    /** 忽略只保存去重所需的来源决定，不解绑已经生效的正式交易。 */
    fun ignoreReviewItem(
        ctx: OperationContext,
        cmd: IgnoreReviewItemCommand,
    ): LedgerV2WriteOutcome<ReviewResolutionResult> = resolve(ctx) {
        val item = open(cmd.reviewItemId, cmd.expectedReviewVersion)
        val clue = item.clue
        val link = if (cmd.recordIgnoredSourceLink && clue != null) ignoredSource(clue) else null
        ReviewResolutionResult(finish(item, ReviewItemStatus.RESOLVED_IGNORED), sourceLink = link)
    }

    /** 维持作废不动旧账。明确重记时新建交易并迁移来源，旧交易与旧分录始终作废。 */
    fun resolveVoidedReappeared(
        ctx: OperationContext,
        cmd: ResolveVoidedReappearedCommand,
    ): LedgerV2WriteOutcome<ReviewResolutionResult> = resolve(ctx) {
        val item = open(cmd.reviewItemId, cmd.expectedReviewVersion, ReviewItemKind.VOIDED_REAPPEARED)
        if (!cmd.repostAsNewTransaction) {
            return@resolve ReviewResolutionResult(finish(item, ReviewItemStatus.RESOLVED_IGNORED))
        }
        val clue = item.requireClue()
        val match = byIdentity(clue) ?: throw LedgerValidationException("找不到原作废来源")
        val old = match.tx ?: throw LedgerValidationException("找不到原作废交易")
        reconcileCheck(
            old.id == item.primaryTxId && old.status == TxStatus.VOIDED &&
                match.link.disposition == SourceLinkDisposition.VOIDED && byFile(clue) == null,
            "作废来源已变化，请重新核对",
        )
        val corrected = clue.copy(
            txKind = clue.txKind ?: old.kind, amountCents = clue.amountCents ?: old.amountCents,
            occurredAt = clue.occurredAt ?: old.occurredAt,
            bizDate = clue.bizDate ?: old.bizDate.takeIf { clue.occurredAt == null },
            accountId = cmd.accountId ?: clue.accountId, categoryId = cmd.categoryId ?: clue.categoryId,
        )
        reconcileCheck(corrected.accountId != null, "重新入账需要明确账户")
        val result = post(corrected, cmd.newTxId, null, old.relatedTxId, rebind = match.link)
        finishPosted(item, ReviewItemStatus.RESOLVED_POSTED, result)
    }
}

private fun ReconcileSession.same(cmd: ResolveAsSameCommand): ReviewResolutionResult {
    val item = open(cmd.reviewItemId, cmd.expectedReviewVersion, ReviewItemKind.SUSPECTED_DUPLICATE, ReviewItemKind.STATUS_CONFLICT)
    val clue = item.requireClue()
    val tx = target(cmd.targetTxId, cmd.expectedTargetTxVersion)
    if (item.kind == ReviewItemKind.SUSPECTED_DUPLICATE) {
        reconcileCheck(tx.id in item.candidateTxIds, "目标交易不在候选列表中")
    }
    // 超额退款的主关联是原支出。不能把退款单号直接绑定到这笔支出上。
    reconcileCheck(clue.txKind != TxKind.REFUND || tx.kind == TxKind.REFUND, "退款只能与退款合并")
    val identity = byIdentity(clue)?.link
    val row = byFile(clue)?.link
    for (link in listOfNotNull(identity, row)) {
        reconcileCheck(
            link.disposition == SourceLinkDisposition.ACTIVE && link.transactionId == tx.id,
            "该来源已有其他处理结果",
        )
    }
    if (clue.externalBusinessId.isNotEmpty()) {
        // 分次核对也不能把同一条手记抵给两笔已证实不同的订单。
        val other = db.rawQuery(
            """
            SELECT 1 FROM source_links WHERE ledger_id = ? AND transaction_id = ?
              AND platform = ? AND platform_account_scope = ? AND event_type = ?
              AND external_business_id != '' AND external_business_id != ? LIMIT 1
            """,
            arrayOf(ledgerId, tx.id, clue.platform, clue.platformAccountScope, clue.eventType.code, clue.externalBusinessId),
        ).use { it.moveToFirst() }
        reconcileCheck(!other, "一条已有记录最多只能匹配一笔交易")
    }

    val locked = tx.lockedFields()
    fun <T> choose(name: String, patch: FieldPatch<T>, current: T): T = when (patch) {
        FieldPatch.Unchanged -> current
        is FieldPatch.Set -> {
            locked.add(name)
            patch.value
        }
    }
    val category = choose("category", cmd.chosenCategoryId, tx.categoryId)
    if (cmd.chosenCategoryId is FieldPatch.Set && category != null) checkCategory(tx.kind, category)
    val edited = tx.copy(
        categoryId = category,
        payee = choose("payee", cmd.chosenPayee, tx.payee),
        note = choose("note", cmd.chosenNote, tx.note),
        platform = if ("platform" in locked) tx.platform else tx.platform.ifBlank { clue.platform },
        channel = if ("channel" in locked) tx.channel else tx.channel.ifBlank { clue.channel },
        manualOverrides = if (locked.isEmpty()) tx.manualOverrides else ReconcileReceipts.encodeStringList(locked.toList()),
    )
    val saved = update(
        if (tx.status == TxStatus.PENDING_ACCOUNT && cmd.assignAccountId != null) {
            assign(edited, cmd.assignAccountId, cmd.entryAt, cmd.entryDate)
        } else edited,
    )
    // 两份线索同时待核时，原行可能先被确认。保留该行，另记后到的可靠单号。
    val link = when {
        row == null -> bind(clue, tx.id, identity)
        identity != null -> identity
        clue.externalBusinessId.isNotEmpty() -> bind(clue.copy(fileFingerprint = "", rowIndex = null), tx.id)
        else -> row
    }
    val rule = remember(tx.kind, cmd.rememberRule)
    return ReviewResolutionResult(finish(item, ReviewItemStatus.RESOLVED_SAME, tx.id), saved, activeEntries(tx.id), link, rule)
}

private fun ReconcileSession.separate(cmd: ResolveAsSeparateCommand): ReviewResolutionResult {
    val item = open(cmd.reviewItemId, cmd.expectedReviewVersion, ReviewItemKind.SUSPECTED_DUPLICATE, ReviewItemKind.STATUS_CONFLICT)
    val clue = item.requireClue()
    val identity = byIdentity(clue)
    reconcileCheck(byFile(clue) == null, "该文件行已处理")
    if (identity != null) {
        reconcileCheck(
            item.kind == ReviewItemKind.STATUS_CONFLICT && identity.link.disposition == SourceLinkDisposition.ACTIVE &&
                identity.tx != null && identity.tx.id == item.primaryTxId && identity.tx.status != TxStatus.VOIDED,
            "该单号已处理",
        )
    }
    // 同号矛盾被人工判为两笔时，可靠单号仍归原交易。新交易只绑定独立来源和原文件行。
    val corrected = clue.copy(
        externalBusinessId = if (identity == null) clue.externalBusinessId else "",
        accountId = cmd.accountId ?: clue.accountId, categoryId = cmd.categoryId ?: clue.categoryId,
        occurredAt = cmd.occurredAt ?: clue.occurredAt,
        occurredTimeEstimated = cmd.occurredAt == null && clue.occurredTimeEstimated,
        bizDate = cmd.bizDate ?: clue.bizDate.takeIf { cmd.occurredAt == null },
        payee = cmd.payee ?: clue.payee, note = cmd.note ?: clue.note,
    )
    val original = when {
        identity != null -> identity.tx?.relatedTxId
        clue.txKind == TxKind.REFUND -> item.primaryTxId
        else -> null
    }
    return finishPosted(item, ReviewItemStatus.RESOLVED_SEPARATE, post(corrected, cmd.txId, cmd.rememberRule, original))
}

private fun ReconcileSession.requireUnbound(clue: ReviewCluePayload) {
    reconcileCheck(byFile(clue) == null && byIdentity(clue) == null, "该来源已处理，请重新核对")
}

private fun ReconcileSession.ignoredSource(clue: ReviewCluePayload): LedgerV2SourceLink? {
    val hasRow = clue.fileFingerprint.isNotBlank() && clue.rowIndex != null
    if (!hasRow && clue.externalBusinessId.isBlank()) return null
    val row = byFile(clue)?.link
    if (row != null) return row
    val identity = byIdentity(clue)?.link
    // 明确忽略作废单与单次维持作废不同，前者记住单号，之后不再询问。
    if (identity == null || identity.disposition != SourceLinkDisposition.ACTIVE) return bind(clue, null, identity)
    // 对已经记账的同号冲突选择忽略，原交易及其单号仍有效，只记住本次新增的文件行。
    return if (hasRow) bind(clue.copy(externalBusinessId = ""), null) else null
}

private fun ReconcileSession.target(id: String?, expected: Long): LedgerV2Transaction {
    val tx = id?.let { transaction(it) } ?: throw LedgerValidationException("找不到目标交易")
    if (tx.recordVersion != expected) throw VersionConflictException("交易版本已变化：$id")
    reconcileCheck(tx.status != TxStatus.VOIDED, "目标交易已经作废")
    return tx
}

private fun LedgerV2ReviewItem.requireClue(): ReviewCluePayload =
    clue ?: throw LedgerValidationException("待核对项缺少必要线索")

private fun ReconcileSession.open(id: String, expected: Long, vararg allowed: ReviewItemKind): LedgerV2ReviewItem {
    val item = db.rawQuery(
        "SELECT * FROM review_items WHERE ledger_id = ? AND id = ?", arrayOf(ledgerId, id),
    ).use { c ->
        if (!c.moveToFirst()) throw LedgerValidationException("找不到待核对项")
        c.reviewItem()
    }
    if (item.recordVersion != expected) throw VersionConflictException("核对项版本已变化：$id")
    reconcileCheck(item.status == ReviewItemStatus.OPEN, "核对项已处理")
    reconcileCheck(allowed.isEmpty() || item.kind in allowed, "核对项类型与操作不符")
    return item
}

private fun Cursor.reviewItem(): LedgerV2ReviewItem {
    fun text(column: String): String = getString(getColumnIndexOrThrow(column))
    fun number(column: String) = getLong(getColumnIndexOrThrow(column))
    val resolved = getColumnIndexOrThrow("resolved_at")
    return LedgerV2ReviewItem(
        text("ledger_id"), text("id"),
        ReviewItemKind.fromCode(text("kind")) ?: throw LedgerValidationException("无效核对类型"),
        ReviewItemStatus.fromCode(text("status")) ?: throw LedgerValidationException("无效核对状态"),
        getString(getColumnIndexOrThrow("primary_tx_id")),
        ReconcileReceipts.decodeStringList(text("candidate_tx_ids_json")),
        text("clue_json").takeIf { it.isNotEmpty() }?.let(ReconcileReceipts::decodeClue),
        text("conflict_summary"), number("record_version"), number("created_at"), number("updated_at"),
        if (isNull(resolved)) null else getLong(resolved),
    )
}

private fun ReconcileSession.finishPosted(
    item: LedgerV2ReviewItem,
    status: ReviewItemStatus,
    result: IngestionResult,
): ReviewResolutionResult {
    val tx = checkNotNull(result.transaction)
    return ReviewResolutionResult(finish(item, status, tx.id), tx, result.entries, result.sourceLink, result.upsertedRule)
}

/** 结案同时清理临时载荷。回执也只序列化清理后的核对结果。 */
private fun ReconcileSession.finish(
    item: LedgerV2ReviewItem,
    status: ReviewItemStatus,
    primary: String? = item.primaryTxId,
): LedgerV2ReviewItem {
    val next = item.copy(
        status = status, primaryTxId = primary, clue = null, recordVersion = Math.incrementExact(item.recordVersion),
        updatedAt = now, resolvedAt = now,
    )
    val values = ContentValues().apply {
        put("status", status.code)
        put("primary_tx_id", primary)
        put("clue_json", "")
        put("record_version", next.recordVersion)
        put("updated_at", now)
        put("resolved_at", now)
    }
    val rows = db.update(
        "review_items", values, "ledger_id = ? AND id = ? AND status = 'open' AND record_version = ?",
        arrayOf(ledgerId, item.id, item.recordVersion.toString()),
    )
    if (rows != 1) throw VersionConflictException("核对项版本已变化：${item.id}")
    return next
}
