package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
import io.github.thegu218.sifang_ledger.storage.LedgerV2PayeeRule
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import org.json.JSONArray
import org.json.JSONObject

// ---- 公开枚举：一律携带稳定 code，严格按 code 解析，未知值绝不静默回落 ----

/**
 * 线索来源渠道。
 */
enum class ClueSourceKind(val code: String) {
    /** 用户手动录入。 */
    MANUAL("manual"),

    /** 账单文件导入。 */
    BILL_IMPORT("bill_import"),

    /** 支付通知捕获。 */
    NOTIFICATION("notification"),

    /** 窗口文本捕获。 */
    WINDOW_TEXT("window_text"),

    /** 截图 OCR 识别。 */
    OCR_IMAGE("ocr_image");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ClueSourceKind? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 来源事件类型（平台侧原始语义，区别于账内 [TxKind]）。
 */
enum class SourceEventType(val code: String) {
    /** 普通支付。 */
    PAYMENT("payment"),

    /** 退款。 */
    REFUND("refund"),

    /** 转账转出。 */
    TRANSFER_OUT("transfer_out"),

    /** 转账转入。 */
    TRANSFER_IN("transfer_in"),

    /** 手续费等附加费用。 */
    FEE("fee");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): SourceEventType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 来源关联的处置状态。
 */
enum class SourceLinkDisposition(val code: String) {
    /** 生效中（参与去重与追溯）。 */
    ACTIVE("active"),

    /** 已作废（对应交易被撤销）。 */
    VOIDED("voided"),

    /** 已忽略（人工判定无需入账）。 */
    IGNORED("ignored");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): SourceLinkDisposition? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 待核对项类型。
 */
enum class ReviewItemKind(val code: String) {
    /** 疑似重复入账。 */
    SUSPECTED_DUPLICATE("suspected_duplicate"),

    /** 已计消费但缺少扣款账户。 */
    MISSING_ACCOUNT("missing_account"),

    /** 线索含糊（金额/方向/时间不足以直接入账）。 */
    AMBIGUOUS_CLUE("ambiguous_clue"),

    /** 退款找不到原支出。 */
    REFUND_UNMATCHED("refund_unmatched"),

    /** 已作废的交易再次出现。 */
    VOIDED_REAPPEARED("voided_reappeared"),

    /** 平台状态与账内状态冲突。 */
    STATUS_CONFLICT("status_conflict");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ReviewItemKind? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 待核对项处理状态。
 */
enum class ReviewItemStatus(val code: String) {
    /** 待处理。 */
    OPEN("open"),

    /** 裁决为同一笔（合并到已有交易）。 */
    RESOLVED_SAME("resolved_same"),

    /** 裁决为独立两笔（另立新交易）。 */
    RESOLVED_SEPARATE("resolved_separate"),

    /** 已补录入账。 */
    RESOLVED_POSTED("resolved_posted"),

    /** 已忽略。 */
    RESOLVED_IGNORED("resolved_ignored"),

    /** 被后续裁决取代。 */
    SUPERSEDED("superseded");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ReviewItemStatus? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 线索摄入的最终去向。
 */
enum class IngestionOutcomeKind(val code: String) {
    /** 直接入账。 */
    POSTED("posted"),

    /** 已入账但待补扣款账户。 */
    POSTED_PENDING_ACCOUNT("posted_pending_account"),

    /** 充实了已有交易（未新建）。 */
    ENRICHED_EXISTING("enriched_existing"),

    /** 沿用先前人工裁决（幂等命中）。 */
    REUSED_PREVIOUS_DECISION("reused_previous_decision"),

    /** 转入待核对队列。 */
    QUEUED_FOR_REVIEW("queued_for_review"),

    /** 无效线索，直接忽略。 */
    IGNORED_INVALID("ignored_invalid");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): IngestionOutcomeKind? = entries.firstOrNull { it.code == code }
    }
}

// ---- 存储实体与最小线索模型 ----

/**
 * 外部来源与账内交易的关联记录（去重与追溯的最小凭据）。
 *
 * @property ledgerId 所属账本 ID
 * @property id 关联主键
 * @property transactionId 关联的交易 ID；尚未入账时为 null
 * @property sourceKind 线索来源渠道
 * @property platform 来源平台（如 wechat / alipay）
 * @property platformAccountScope 平台内账户范围标识（区分同一平台的多个账号）
 * @property eventType 来源事件类型
 * @property externalBusinessId 平台侧业务单号
 * @property fileFingerprint 账单文件指纹（导入去重依据）
 * @property rowIndex 账单文件内行号；非文件来源为 null
 * @property disposition 关联处置状态
 * @property rawStatus 平台原始状态文案
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerV2SourceLink(
    val ledgerId: String,
    val id: String,
    val transactionId: String?,
    val sourceKind: ClueSourceKind,
    val platform: String,
    val platformAccountScope: String,
    val eventType: SourceEventType,
    val externalBusinessId: String,
    val fileFingerprint: String,
    val rowIndex: Int?,
    val disposition: SourceLinkDisposition,
    val rawStatus: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 最小线索载荷：摄入与待核对共用的原始事实快照（存入 review_items.clue_json）。
 *
 * @property sourceKind 线索来源渠道
 * @property eventType 来源事件类型
 * @property txKind 建议的账内交易类型；未知为 null
 * @property amountCents 金额（分）；未知为 null
 * @property occurredAt 业务发生时间（UTC 毫秒）；未知为 null
 * @property occurredTimeEstimated 发生时间是否为估算
 * @property bizDate 归属日 "YYYY-MM-DD"；未知为 null
 * @property platform 来源平台
 * @property platformAccountScope 平台内账户范围标识
 * @property channel 支付渠道（如零钱、余额宝、银行卡）
 * @property payee 收款方/付款方原始文案
 * @property categoryId 已确定的分类 ID；未定为 null
 * @property accountId 已确定的账户 ID；未定为 null
 * @property note 备注
 * @property billCategoryHint 账单原始分类提示文案
 * @property externalBusinessId 平台侧业务单号
 * @property relatedBusinessId 关联业务单号（退款对应原单等）
 * @property fileFingerprint 账单文件指纹
 * @property rowIndex 账单文件内行号；非文件来源为 null
 * @property rawStatus 平台原始状态文案
 * @property reason 进入待核对/被忽略的原因说明
 */
data class ReviewCluePayload(
    val sourceKind: ClueSourceKind,
    val eventType: SourceEventType,
    val txKind: TxKind? = null,
    val amountCents: Long? = null,
    val occurredAt: Long? = null,
    val occurredTimeEstimated: Boolean = false,
    val bizDate: String? = null,
    val platform: String = "",
    val platformAccountScope: String = "",
    val channel: String = "",
    val payee: String = "",
    val categoryId: String? = null,
    val accountId: String? = null,
    val note: String = "",
    val billCategoryHint: String = "",
    val externalBusinessId: String = "",
    val relatedBusinessId: String = "",
    val fileFingerprint: String = "",
    val rowIndex: Int? = null,
    val rawStatus: String = "",
    val reason: String = "",
)

/**
 * 待核对项（自动捕获无法直接裁决时落库，等待人工处理）。
 *
 * @property ledgerId 所属账本 ID
 * @property id 核对项主键
 * @property kind 核对项类型
 * @property status 处理状态
 * @property primaryTxId 主关联交易 ID；无则 null
 * @property candidateTxIds 候选交易 ID 列表（疑似重复等场景）
 * @property clue 原始线索快照；无则 null
 * @property conflictSummary 冲突摘要（供界面展示）
 * @property recordVersion 记录级乐观锁版本号
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 * @property resolvedAt 裁决完成时间（UTC 毫秒）；未裁决为 null
 */
data class LedgerV2ReviewItem(
    val ledgerId: String,
    val id: String,
    val kind: ReviewItemKind,
    val status: ReviewItemStatus,
    val primaryTxId: String?,
    val candidateTxIds: List<String>,
    val clue: ReviewCluePayload?,
    val conflictSummary: String,
    val recordVersion: Long,
    val createdAt: Long,
    val updatedAt: Long,
    val resolvedAt: Long?,
)

// ---- 写入/核对命令与结果模型 ----

/** 五类入口统一摄入：自动去重、分类，直接入账或转待核对。 */
data class IngestClueCommand(
    val sourceKind: ClueSourceKind,
    val eventType: SourceEventType = SourceEventType.PAYMENT,
    val txKind: TxKind? = null,
    val amountCents: Long? = null,
    val occurredAt: Long? = null,
    val occurredTimeEstimated: Boolean = false,
    val bizDate: String? = null,
    val recordedAt: Long? = null,
    val platform: String = "",
    val platformAccountScope: String = "",
    val channel: String = "",
    val payee: String = "",
    val accountId: String? = null,
    val manualCategoryId: String? = null,
    val billCategoryHint: String = "",
    val note: String = "",
    val externalBusinessId: String = "",
    val relatedBusinessId: String = "",
    val relatedTxId: String? = null,
    val fileFingerprint: String = "",
    val rowIndex: Int? = null,
    val rawStatus: String = "",
    val txId: String? = null,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 摄入结果快照：随回执保存，供幂等重放原样返回。 */
data class IngestionResult(
    val outcome: IngestionOutcomeKind,
    val transaction: LedgerV2Transaction? = null,
    val entries: List<LedgerV2AccountEntry> = emptyList(),
    val sourceLink: LedgerV2SourceLink? = null,
    val reviewItem: LedgerV2ReviewItem? = null,
    val classification: ClassificationDecision? = null,
    val upsertedRule: LedgerV2PayeeRule? = null,
    val message: String = "",
)

/** 裁决为同一笔：并入目标交易，可顺带补账户与修正字段。 */
data class ResolveAsSameCommand(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val targetTxId: String,
    val expectedTargetTxVersion: Long,
    val assignAccountId: String? = null,
    val entryAt: Long? = null,
    val entryDate: String? = null,
    val chosenCategoryId: FieldPatch<String?> = FieldPatch.Unchanged,
    val chosenPayee: FieldPatch<String> = FieldPatch.Unchanged,
    val chosenNote: FieldPatch<String> = FieldPatch.Unchanged,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 裁决为独立两笔：按线索另立新交易。 */
data class ResolveAsSeparateCommand(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val accountId: String? = null,
    val categoryId: String? = null,
    val occurredAt: Long? = null,
    val bizDate: String? = null,
    val payee: String? = null,
    val note: String? = null,
    val txId: String? = null,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 批量配对中的单项裁决：并入已有交易或另立新交易。 */
data class GroupPairingAssignment(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val matchedExistingTxId: String?,
    val expectedExistingTxVersion: Long? = null,
    val accountIdForNewOrAssign: String? = null,
    val categoryId: String? = null,
    val newTxId: String? = null,
)

/** 批量配对裁决：一次事务处理一组待核对项。 */
data class ResolveGroupPairingCommand(val assignments: List<GroupPairingAssignment>)

/** 为待补账户的交易指定扣款账户。 */
data class ResolveMissingAccountCommand(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val expectedTxVersion: Long,
    val accountId: String,
    val entryAt: Long? = null,
    val entryDate: String? = null,
)

/** 线索含糊时由人工补齐关键事实后入账。 */
data class ResolveAmbiguousClueCommand(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val txKind: TxKind,
    val amountCents: Long,
    val accountId: String?,
    val occurredAt: Long,
    val bizDate: String? = null,
    val categoryId: String? = null,
    val payee: String? = null,
    val note: String? = null,
    val relatedTxId: String? = null,
    val txId: String? = null,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 忽略待核对项；默认同时把来源关联置为已忽略。 */
data class IgnoreReviewItemCommand(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val recordIgnoredSourceLink: Boolean = true,
)

/** 作废单重现：确认重新入账或维持作废。 */
data class ResolveVoidedReappearedCommand(
    val reviewItemId: String,
    val expectedReviewVersion: Long,
    val repostAsNewTransaction: Boolean,
    val accountId: String? = null,
    val categoryId: String? = null,
    val newTxId: String? = null,
)

/** 单项核对裁决结果快照：随回执保存，供幂等重放原样返回。 */
data class ReviewResolutionResult(
    val reviewItem: LedgerV2ReviewItem,
    val transaction: LedgerV2Transaction? = null,
    val entries: List<LedgerV2AccountEntry> = emptyList(),
    val sourceLink: LedgerV2SourceLink? = null,
    val upsertedRule: LedgerV2PayeeRule? = null,
)

/** 批量配对裁决结果：逐项快照，顺序与命令中的 assignments 对应。 */
data class GroupPairingResult(val resolutions: List<ReviewResolutionResult>)

/**
 * 核对相关结果的 JSON 编解码：供 operation_receipts 幂等重放与 review_items.clue_json 存取。
 *
 * 严格保留 null、Long、Int?、Boolean、枚举 code 与嵌套列表；
 * 反序列化遇到非法枚举一律抛 [LedgerValidationException]，绝不静默回落。
 */
internal object ReconcileReceipts {
    fun encodeClue(clue: ReviewCluePayload): String = clue.json().toString()

    fun decodeClue(json: String): ReviewCluePayload = JSONObject(json).clue()

    fun encodeStringList(items: List<String>): String =
        JSONArray().apply { items.forEach { put(it) } }.toString()

    fun decodeStringList(json: String): List<String> = with(JSONArray(json)) {
        List(length()) { getString(it) }
    }

    fun encodeIngestion(result: IngestionResult): String = JSONObject()
        .put("outcome", result.outcome.code)
        .put("transaction", result.transaction?.json() ?: JSONObject.NULL)
        .put("entries", JSONArray().apply { result.entries.forEach { put(it.json()) } })
        .put("sourceLink", result.sourceLink?.json() ?: JSONObject.NULL)
        .put("reviewItem", result.reviewItem?.json() ?: JSONObject.NULL)
        .put("classification", result.classification?.json() ?: JSONObject.NULL)
        .put("upsertedRule", result.upsertedRule?.json() ?: JSONObject.NULL)
        .put("message", result.message)
        .toString()

    fun decodeIngestion(json: String): IngestionResult = with(JSONObject(json)) {
        val entries = getJSONArray("entries")
        IngestionResult(
            outcome = IngestionOutcomeKind.fromCode(getString("outcome"))
                ?: throw LedgerValidationException("回执摄入结果类型无效"),
            transaction = optJSONObject("transaction")?.transaction(),
            entries = List(entries.length()) { entries.getJSONObject(it).entry() },
            sourceLink = optJSONObject("sourceLink")?.sourceLink(),
            reviewItem = optJSONObject("reviewItem")?.reviewItem(),
            classification = optJSONObject("classification")?.classification(),
            upsertedRule = optJSONObject("upsertedRule")?.rule(),
            message = getString("message"),
        )
    }

    fun encodeResolution(result: ReviewResolutionResult): String = result.json().toString()

    fun decodeResolution(json: String): ReviewResolutionResult = JSONObject(json).resolution()

    fun encodeGroupPairing(result: GroupPairingResult): String = JSONObject()
        .put("resolutions", JSONArray().apply { result.resolutions.forEach { put(it.json()) } })
        .toString()

    fun decodeGroupPairing(json: String): GroupPairingResult =
        with(JSONObject(json).getJSONArray("resolutions")) {
            GroupPairingResult(List(length()) { getJSONObject(it).resolution() })
        }

    // ---- 可空字段读取辅助 ----

    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

    private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else getLong(key)

    private fun JSONObject.nullableInt(key: String): Int? = if (isNull(key)) null else getInt(key)

    // ---- 线索载荷 ----

    private fun ReviewCluePayload.json() = JSONObject()
        .put("sourceKind", sourceKind.code).put("eventType", eventType.code)
        .put("txKind", txKind?.code ?: JSONObject.NULL)
        .put("amountCents", amountCents ?: JSONObject.NULL)
        .put("occurredAt", occurredAt ?: JSONObject.NULL)
        .put("occurredTimeEstimated", occurredTimeEstimated)
        .put("bizDate", bizDate ?: JSONObject.NULL)
        .put("platform", platform).put("platformAccountScope", platformAccountScope)
        .put("channel", channel).put("payee", payee)
        .put("categoryId", categoryId ?: JSONObject.NULL).put("accountId", accountId ?: JSONObject.NULL)
        .put("note", note).put("billCategoryHint", billCategoryHint)
        .put("externalBusinessId", externalBusinessId).put("relatedBusinessId", relatedBusinessId)
        .put("fileFingerprint", fileFingerprint)
        .put("rowIndex", rowIndex ?: JSONObject.NULL)
        .put("rawStatus", rawStatus).put("reason", reason)

    private fun JSONObject.clue() = ReviewCluePayload(
        sourceKind = ClueSourceKind.fromCode(getString("sourceKind"))
            ?: throw LedgerValidationException("线索来源类型无效"),
        eventType = SourceEventType.fromCode(getString("eventType"))
            ?: throw LedgerValidationException("线索事件类型无效"),
        txKind = nullableString("txKind")?.let {
            TxKind.fromCode(it) ?: throw LedgerValidationException("线索交易类型无效")
        },
        amountCents = nullableLong("amountCents"),
        occurredAt = nullableLong("occurredAt"),
        occurredTimeEstimated = getBoolean("occurredTimeEstimated"),
        bizDate = nullableString("bizDate"),
        platform = getString("platform"),
        platformAccountScope = getString("platformAccountScope"),
        channel = getString("channel"),
        payee = getString("payee"),
        categoryId = nullableString("categoryId"),
        accountId = nullableString("accountId"),
        note = getString("note"),
        billCategoryHint = getString("billCategoryHint"),
        externalBusinessId = getString("externalBusinessId"),
        relatedBusinessId = getString("relatedBusinessId"),
        fileFingerprint = getString("fileFingerprint"),
        rowIndex = nullableInt("rowIndex"),
        rawStatus = getString("rawStatus"),
        reason = getString("reason"),
    )

    // ---- 来源关联 ----

    private fun LedgerV2SourceLink.json() = JSONObject()
        .put("ledgerId", ledgerId).put("id", id)
        .put("transactionId", transactionId ?: JSONObject.NULL)
        .put("sourceKind", sourceKind.code).put("platform", platform)
        .put("platformAccountScope", platformAccountScope).put("eventType", eventType.code)
        .put("externalBusinessId", externalBusinessId).put("fileFingerprint", fileFingerprint)
        .put("rowIndex", rowIndex ?: JSONObject.NULL)
        .put("disposition", disposition.code).put("rawStatus", rawStatus)
        .put("createdAt", createdAt).put("updatedAt", updatedAt)

    private fun JSONObject.sourceLink() = LedgerV2SourceLink(
        ledgerId = getString("ledgerId"),
        id = getString("id"),
        transactionId = nullableString("transactionId"),
        sourceKind = ClueSourceKind.fromCode(getString("sourceKind"))
            ?: throw LedgerValidationException("回执来源关联渠道无效"),
        platform = getString("platform"),
        platformAccountScope = getString("platformAccountScope"),
        eventType = SourceEventType.fromCode(getString("eventType"))
            ?: throw LedgerValidationException("回执来源关联事件类型无效"),
        externalBusinessId = getString("externalBusinessId"),
        fileFingerprint = getString("fileFingerprint"),
        rowIndex = nullableInt("rowIndex"),
        disposition = SourceLinkDisposition.fromCode(getString("disposition"))
            ?: throw LedgerValidationException("回执来源关联处置状态无效"),
        rawStatus = getString("rawStatus"),
        createdAt = getLong("createdAt"),
        updatedAt = getLong("updatedAt"),
    )

    // ---- 待核对项 ----

    private fun LedgerV2ReviewItem.json() = JSONObject()
        .put("ledgerId", ledgerId).put("id", id)
        .put("kind", kind.code).put("status", status.code)
        .put("primaryTxId", primaryTxId ?: JSONObject.NULL)
        .put("candidateTxIds", JSONArray().apply { candidateTxIds.forEach { put(it) } })
        .put("clue", clue?.json() ?: JSONObject.NULL)
        .put("conflictSummary", conflictSummary).put("recordVersion", recordVersion)
        .put("createdAt", createdAt).put("updatedAt", updatedAt)
        .put("resolvedAt", resolvedAt ?: JSONObject.NULL)

    private fun JSONObject.reviewItem(): LedgerV2ReviewItem {
        val candidates = getJSONArray("candidateTxIds")
        return LedgerV2ReviewItem(
            ledgerId = getString("ledgerId"),
            id = getString("id"),
            kind = ReviewItemKind.fromCode(getString("kind"))
                ?: throw LedgerValidationException("回执核对项类型无效"),
            status = ReviewItemStatus.fromCode(getString("status"))
                ?: throw LedgerValidationException("回执核对项状态无效"),
            primaryTxId = nullableString("primaryTxId"),
            candidateTxIds = List(candidates.length()) { candidates.getString(it) },
            clue = optJSONObject("clue")?.clue(),
            conflictSummary = getString("conflictSummary"),
            recordVersion = getLong("recordVersion"),
            createdAt = getLong("createdAt"),
            updatedAt = getLong("updatedAt"),
            resolvedAt = nullableLong("resolvedAt"),
        )
    }

    // ---- 交易（与 WriteReceipts 同构，保证回执快照口径一致） ----

    private fun LedgerV2Transaction.json() = JSONObject()
        .put("ledgerId", ledgerId).put("id", id).put("kind", kind.code).put("status", status.code)
        .put("amountCents", amountCents).put("occurredAt", occurredAt)
        .put("occurredTimeEstimated", occurredTimeEstimated).put("bizDate", bizDate).put("recordedAt", recordedAt)
        .put("platform", platform).put("channel", channel).put("payee", payee)
        .put("categoryId", categoryId ?: JSONObject.NULL).put("note", note).put("source", source)
        .put("relatedTxId", relatedTxId ?: JSONObject.NULL).put("recordVersion", recordVersion)
        .put("manualOverrides", manualOverrides).put("createdAt", createdAt).put("updatedAt", updatedAt)

    private fun JSONObject.transaction() = LedgerV2Transaction(
        getString("ledgerId"), getString("id"),
        TxKind.fromCode(getString("kind")) ?: throw LedgerValidationException("回执交易类型无效"),
        TxStatus.fromCode(getString("status")) ?: throw LedgerValidationException("回执交易状态无效"),
        getLong("amountCents"), getLong("occurredAt"), getBoolean("occurredTimeEstimated"),
        getString("bizDate"), getLong("recordedAt"), getString("platform"), getString("channel"),
        getString("payee"), nullableString("categoryId"), getString("note"), getString("source"),
        nullableString("relatedTxId"), getLong("recordVersion"), getString("manualOverrides"),
        getLong("createdAt"), getLong("updatedAt"),
    )

    // ---- 账户分录 ----

    private fun LedgerV2AccountEntry.json() = JSONObject()
        .put("ledgerId", ledgerId).put("id", id).put("transactionId", transactionId).put("accountId", accountId)
        .put("role", role.code).put("deltaCents", deltaCents).put("entryAt", entryAt)
        .put("entryDate", entryDate).put("active", active).put("createdAt", createdAt)

    private fun JSONObject.entry() = LedgerV2AccountEntry(
        getString("ledgerId"), getString("id"), getString("transactionId"), getString("accountId"),
        EntryRole.fromCode(getString("role")) ?: throw LedgerValidationException("回执分录角色无效"),
        getLong("deltaCents"), getLong("entryAt"), getString("entryDate"), getBoolean("active"), getLong("createdAt"),
    )

    // ---- 收款方规则 ----

    private fun LedgerV2PayeeRule.json() = JSONObject()
        .put("ledgerId", ledgerId).put("id", id).put("direction", direction.code)
        .put("payeeKeyword", payeeKeyword).put("normalizedKeyword", normalizedKeyword)
        .put("categoryId", categoryId).put("defaultNote", defaultNote)
        .put("createdAt", createdAt).put("updatedAt", updatedAt)

    private fun JSONObject.rule() = LedgerV2PayeeRule(
        getString("ledgerId"), getString("id"),
        RuleDirection.fromCode(getString("direction")) ?: throw LedgerValidationException("回执规则方向无效"),
        getString("payeeKeyword"), getString("normalizedKeyword"), getString("categoryId"),
        getString("defaultNote"), getLong("createdAt"), getLong("updatedAt"),
    )

    // ---- 分类决策（ClassificationSource 无 code，按枚举名存取） ----

    private fun ClassificationDecision.json() = JSONObject()
        .put("categoryId", categoryId ?: JSONObject.NULL)
        .put("source", source.name)
        .put("matchedRuleId", matchedRuleId ?: JSONObject.NULL)
        .put("matchedKeyword", matchedKeyword ?: JSONObject.NULL)
        .put("suggestedDefaultNote", suggestedDefaultNote ?: JSONObject.NULL)
        .put(
            "ambiguousCandidateCategoryIds",
            JSONArray().apply { ambiguousCandidateCategoryIds.forEach { put(it) } },
        )

    private fun JSONObject.classification(): ClassificationDecision {
        val candidates = getJSONArray("ambiguousCandidateCategoryIds")
        return ClassificationDecision(
            categoryId = nullableString("categoryId"),
            source = ClassificationSource.entries.firstOrNull { it.name == getString("source") }
                ?: throw LedgerValidationException("回执分类依据无效"),
            matchedRuleId = nullableString("matchedRuleId"),
            matchedKeyword = nullableString("matchedKeyword"),
            suggestedDefaultNote = nullableString("suggestedDefaultNote"),
            ambiguousCandidateCategoryIds = List(candidates.length()) { candidates.getString(it) },
        )
    }

    // ---- 核对裁决结果 ----

    private fun ReviewResolutionResult.json() = JSONObject()
        .put("reviewItem", reviewItem.json())
        .put("transaction", transaction?.json() ?: JSONObject.NULL)
        .put("entries", JSONArray().apply { entries.forEach { put(it.json()) } })
        .put("sourceLink", sourceLink?.json() ?: JSONObject.NULL)
        .put("upsertedRule", upsertedRule?.json() ?: JSONObject.NULL)

    private fun JSONObject.resolution(): ReviewResolutionResult {
        val entries = getJSONArray("entries")
        return ReviewResolutionResult(
            reviewItem = getJSONObject("reviewItem").reviewItem(),
            transaction = optJSONObject("transaction")?.transaction(),
            entries = List(entries.length()) { entries.getJSONObject(it).entry() },
            sourceLink = optJSONObject("sourceLink")?.sourceLink(),
            upsertedRule = optJSONObject("upsertedRule")?.rule(),
        )
    }
}
