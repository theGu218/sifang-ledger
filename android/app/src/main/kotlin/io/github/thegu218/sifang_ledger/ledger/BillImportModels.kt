package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import org.json.JSONArray
import org.json.JSONObject

// ---- 公开枚举：一律携带稳定 code，严格按 code 解析，未知值绝不静默回落 ----

/** 账单来源平台。 */
enum class BillPlatformKind(val code: String) {
    /** 微信支付账单。 */
    WECHAT("wechat"),

    /** 支付宝账单。 */
    ALIPAY("alipay");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): BillPlatformKind? = entries.firstOrNull { it.code == code }
    }
}

/** 预演阶段对每一行账单的归类裁决。 */
enum class ImportRowCategory(val code: String) {
    /** 新支出。 */
    NEW_EXPENSE("new_expense"),

    /** 新收入。 */
    NEW_INCOME("new_income"),

    /** 转账转出。 */
    TRANSFER_OUT("transfer_out"),

    /** 转账手续费。 */
    TRANSFER_FEE("transfer_fee"),

    /** 退款已匹配到原支出。 */
    REFUND_MATCHED("refund_matched"),

    /** 退款找不到原支出。 */
    REFUND_UNMATCHED("refund_unmatched"),

    /** 精确重复（同指纹同行已入账）。 */
    DUPLICATE_EXACT("duplicate_exact"),

    /** 疑似重复（需人工核对）。 */
    SUSPECTED_DUPLICATE("suspected_duplicate"),

    /** 平台状态变化（充实已有交易）。 */
    STATUS_CHANGE("status_change"),

    /** 线索含糊，不足以直接入账。 */
    AMBIGUOUS("ambiguous"),

    /** 平台状态无效（如已关闭、退款中等不入账状态）。 */
    INVALID_STATUS("invalid_status");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ImportRowCategory? = entries.firstOrNull { it.code == code }
    }
}

/** 导入批次生命周期状态。 */
enum class ImportBatchStatus(val code: String) {
    /** 已预演暂存，等待确认。 */
    STAGED("staged"),

    /** 已提交入账。 */
    COMMITTED("committed"),

    /** 已取消。 */
    CANCELED("canceled");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ImportBatchStatus? = entries.firstOrNull { it.code == code }
    }
}

/** 提交结果状态。 */
enum class ImportCommitStatus(val code: String) {
    /** 提交成功。 */
    COMMITTED("committed"),

    /** 账本修订号漂移，须重新预演校验后再提交。 */
    REVALIDATION_REQUIRED("revalidation_required");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ImportCommitStatus? = entries.firstOrNull { it.code == code }
    }
}

// ---- 原始账单行与预演/提交命令及结果模型 ----

/**
 * 账单文件解析后的原始行：保留平台原文，解析值未知时为 null，绝不猜测。
 *
 * @property rowIndex 文件内行号（从 0 起）
 * @property rawTime 平台原始时间文案
 * @property occurredAtMs 解析出的发生时间（UTC 毫秒）；解析失败为 null
 * @property rawDirection 平台原始收/支方向文案
 * @property rawAmount 平台原始金额文案
 * @property amountCents 解析出的金额（分）；解析失败为 null
 * @property rawPayee 收款方/付款方原文
 * @property rawProduct 商品说明原文
 * @property rawCategoryHint 平台分类提示原文
 * @property rawStatus 平台交易状态原文
 * @property rawPaymentMethod 支付方式原文
 * @property rawOrderId 平台交易单号原文
 * @property rawMerchantOrderId 商户单号原文
 * @property rawRemark 备注原文
 * @property relatedOrderId 关联单号（退款对应原单等）
 * @property feeCents 手续费金额（分）；无则 null
 * @property platformAccountScope 平台内账户范围标识（区分同一平台的多个账号）
 */
data class RawBillRowInput(
    val rowIndex: Int,
    val rawTime: String,
    val occurredAtMs: Long? = null,
    val rawDirection: String,
    val rawAmount: String,
    val amountCents: Long? = null,
    val rawPayee: String = "",
    val rawProduct: String = "",
    val rawCategoryHint: String = "",
    val rawStatus: String = "",
    val rawPaymentMethod: String = "",
    val rawOrderId: String = "",
    val rawMerchantOrderId: String = "",
    val rawRemark: String = "",
    val relatedOrderId: String = "",
    val feeAmountCents: Long? = null,
    val platformAccountScope: String = "",
)

/** 预演导入命令：只分类去重、生成暂存行，不写入账本。batchId 缺省时新建批次。 */
data class StageBillImportCommand(
    val platform: BillPlatformKind,
    val fileName: String,
    val fileFingerprint: String,
    val rows: List<RawBillRowInput>,
    val batchId: String? = null,
    val platformAccountScope: String = "",
)

/**
 * 预演暂存行：归类裁决、默认勾选与人工当前勾选分开保存。
 *
 * @property rowId 暂存行主键
 * @property rowIndex 文件内行号
 * @property category 归类裁决
 * @property defaultSelected 系统建议的默认勾选
 * @property selected 人工确认后的当前勾选
 * @property clue 原始线索快照
 * @property suggestedCategoryId 建议分类 ID；待分类为 null
 * @property suggestedAccountId 建议账户 ID；未知为 null
 * @property classification 分类决策快照；未分类为 null
 * @property matchedTxId 已匹配的交易 ID；无则 null
 * @property candidateTxIds 疑似重复的候选交易 ID 列表
 * @property feeCents 手续费金额（分）；无则 null
 * @property reason 归类原因说明
 */
data class StagedImportRow(
    val rowId: String,
    val rowIndex: Int,
    val category: ImportRowCategory,
    val defaultSelected: Boolean,
    val selected: Boolean,
    val clue: ReviewCluePayload,
    val suggestedCategoryId: String?,
    val suggestedAccountId: String?,
    val classification: ClassificationDecision?,
    val matchedTxId: String?,
    val candidateTxIds: List<String>,
    val feeCents: Long?,
    val reason: String,
)

/**
 * 预演批次快照：确认提交前供人工审阅的完整预览。
 *
 * @property previewRevision 生成预览时的账本修订号（提交时乐观锁比对）
 * @property countsByCategory 各归类行数统计
 * @property expectedNetExpenseDeltaCents 预计净消费变化（分）
 * @property expectedOrdinaryIncomeDeltaCents 预计普通收入变化（分）
 * @property expectedRefundInflowDeltaCents 预计退款流入变化（分）
 */
data class StagedImportBatchPreview(
    val batchId: String,
    val platform: BillPlatformKind,
    val fileName: String,
    val fileFingerprint: String,
    val previewRevision: Long,
    val status: ImportBatchStatus,
    val rows: List<StagedImportRow>,
    val countsByCategory: Map<ImportRowCategory, Int>,
    val expectedNetExpenseDeltaCents: Long,
    val expectedOrdinaryIncomeDeltaCents: Long,
    val expectedRefundInflowDeltaCents: Long,
)

/** 确认时对单行的人工覆盖；FieldPatch.Unchanged 表示保留预演值，Set(null) 表示显式清空。 */
data class ImportRowOverride(
    val rowIndex: Int,
    val selected: Boolean? = null,
    val categoryId: FieldPatch<String?> = FieldPatch.Unchanged,
    val accountId: FieldPatch<String?> = FieldPatch.Unchanged,
    val note: FieldPatch<String> = FieldPatch.Unchanged,
    val rememberRule: Boolean = false,
)

/** 确认提交命令：须携带预演修订号；无关修订变化默认允许提交，行级漂移另行回报。 */
data class ConfirmImportBatchCommand(
    val batchId: String,
    val expectedPreviewRevision: Long,
    val overrides: List<ImportRowOverride> = emptyList(),
    val allowCommitWhenUnrelatedRevisionChanged: Boolean = true,
)

/** 提交时发现的行级漂移：预演与当前账本状态不一致，需重新裁决。 */
data class ImportRowDrift(
    val rowIndex: Int,
    val previewCategory: ImportRowCategory,
    val currentCategory: ImportRowCategory,
    val previewMatchedTxId: String?,
    val currentMatchedTxId: String?,
    val reason: String,
)

/** 提交结果快照：随回执保存，供幂等重放原样返回。 */
data class ImportCommitResult(
    val status: ImportCommitStatus,
    val batchId: String,
    val previewRevision: Long,
    val currentRevision: Long,
    val postedTxIds: List<String> = emptyList(),
    val enrichedTxIds: List<String> = emptyList(),
    val queuedReviewIds: List<String> = emptyList(),
    val skippedCount: Int = 0,
    val savedRuleCount: Int = 0,
    val drifts: List<ImportRowDrift> = emptyList(),
    val message: String = "",
)

/** 取消批次结果：删除的暂存行数。 */
data class CancelImportBatchResult(val batchId: String, val deletedStagedRows: Int)

/**
 * 账单导入相关结果的 JSON 编解码：供 operation_receipts 幂等重放。
 *
 * 严格保留 null、Long、Int?、Boolean、枚举 code 与字符串列表；
 * 线索与字符串列表复用 [ReconcileReceipts] 的同构编解码；
 * 反序列化遇到非法枚举一律抛 [LedgerValidationException]，绝不静默回落。
 */
internal object BillImportReceipts {
    fun encodeStagedRow(row: StagedImportRow): String = row.json().toString()

    fun decodeStagedRow(json: String): StagedImportRow = JSONObject(json).stagedRow()

    fun encodePreview(preview: StagedImportBatchPreview): String = JSONObject()
        .put("batchId", preview.batchId)
        .put("platform", preview.platform.code)
        .put("fileName", preview.fileName)
        .put("fileFingerprint", preview.fileFingerprint)
        .put("previewRevision", preview.previewRevision)
        .put("status", preview.status.code)
        .put("rows", JSONArray().apply { preview.rows.forEach { put(it.json()) } })
        .put("countsByCategory", JSONObject().apply {
            preview.countsByCategory.forEach { (category, count) -> put(category.code, count) }
        })
        .put("expectedNetExpenseDeltaCents", preview.expectedNetExpenseDeltaCents)
        .put("expectedOrdinaryIncomeDeltaCents", preview.expectedOrdinaryIncomeDeltaCents)
        .put("expectedRefundInflowDeltaCents", preview.expectedRefundInflowDeltaCents)
        .toString()

    fun decodePreview(json: String): StagedImportBatchPreview = with(JSONObject(json)) {
        val rows = getJSONArray("rows")
        StagedImportBatchPreview(
            batchId = getString("batchId"),
            platform = BillPlatformKind.fromCode(getString("platform"))
                ?: throw LedgerValidationException("回执账单平台无效"),
            fileName = getString("fileName"),
            fileFingerprint = getString("fileFingerprint"),
            previewRevision = getLong("previewRevision"),
            status = ImportBatchStatus.fromCode(getString("status"))
                ?: throw LedgerValidationException("回执导入批次状态无效"),
            rows = List(rows.length()) { rows.getJSONObject(it).stagedRow() },
            countsByCategory = getJSONObject("countsByCategory").categoryCounts(),
            expectedNetExpenseDeltaCents = getLong("expectedNetExpenseDeltaCents"),
            expectedOrdinaryIncomeDeltaCents = getLong("expectedOrdinaryIncomeDeltaCents"),
            expectedRefundInflowDeltaCents = getLong("expectedRefundInflowDeltaCents"),
        )
    }

    fun encodeCommit(result: ImportCommitResult): String = JSONObject()
        .put("status", result.status.code)
        .put("batchId", result.batchId)
        .put("previewRevision", result.previewRevision)
        .put("currentRevision", result.currentRevision)
        .put("postedTxIds", JSONArray(ReconcileReceipts.encodeStringList(result.postedTxIds)))
        .put("enrichedTxIds", JSONArray(ReconcileReceipts.encodeStringList(result.enrichedTxIds)))
        .put("queuedReviewIds", JSONArray(ReconcileReceipts.encodeStringList(result.queuedReviewIds)))
        .put("skippedCount", result.skippedCount)
        .put("savedRuleCount", result.savedRuleCount)
        .put("drifts", JSONArray().apply { result.drifts.forEach { put(it.json()) } })
        .put("message", result.message)
        .toString()

    fun decodeCommit(json: String): ImportCommitResult = with(JSONObject(json)) {
        val drifts = getJSONArray("drifts")
        ImportCommitResult(
            status = ImportCommitStatus.fromCode(getString("status"))
                ?: throw LedgerValidationException("回执导入提交状态无效"),
            batchId = getString("batchId"),
            previewRevision = getLong("previewRevision"),
            currentRevision = getLong("currentRevision"),
            postedTxIds = ReconcileReceipts.decodeStringList(getJSONArray("postedTxIds").toString()),
            enrichedTxIds = ReconcileReceipts.decodeStringList(getJSONArray("enrichedTxIds").toString()),
            queuedReviewIds = ReconcileReceipts.decodeStringList(getJSONArray("queuedReviewIds").toString()),
            skippedCount = getInt("skippedCount"),
            savedRuleCount = getInt("savedRuleCount"),
            drifts = List(drifts.length()) { drifts.getJSONObject(it).drift() },
            message = getString("message"),
        )
    }

    fun encodeCancel(result: CancelImportBatchResult): String = JSONObject()
        .put("batchId", result.batchId)
        .put("deletedStagedRows", result.deletedStagedRows)
        .toString()

    fun decodeCancel(json: String): CancelImportBatchResult = with(JSONObject(json)) {
        CancelImportBatchResult(getString("batchId"), getInt("deletedStagedRows"))
    }

    // ---- 可空字段读取辅助 ----

    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

    private fun JSONObject.nullableLong(key: String): Long? = if (isNull(key)) null else getLong(key)

    // ---- 预演暂存行 ----

    private fun StagedImportRow.json() = JSONObject()
        .put("rowId", rowId).put("rowIndex", rowIndex)
        .put("category", category.code)
        .put("defaultSelected", defaultSelected).put("selected", selected)
        .put("clue", JSONObject(ReconcileReceipts.encodeClue(clue)))
        .put("suggestedCategoryId", suggestedCategoryId ?: JSONObject.NULL)
        .put("suggestedAccountId", suggestedAccountId ?: JSONObject.NULL)
        .put("classification", classification?.json() ?: JSONObject.NULL)
        .put("matchedTxId", matchedTxId ?: JSONObject.NULL)
        .put("candidateTxIds", JSONArray(ReconcileReceipts.encodeStringList(candidateTxIds)))
        .put("feeCents", feeCents ?: JSONObject.NULL)
        .put("reason", reason)

    private fun JSONObject.stagedRow(): StagedImportRow {
        val candidates = getJSONArray("candidateTxIds")
        return StagedImportRow(
            rowId = getString("rowId"),
            rowIndex = getInt("rowIndex"),
            category = ImportRowCategory.fromCode(getString("category"))
                ?: throw LedgerValidationException("回执导入行分类无效"),
            defaultSelected = getBoolean("defaultSelected"),
            selected = getBoolean("selected"),
            clue = ReconcileReceipts.decodeClue(getJSONObject("clue").toString()),
            suggestedCategoryId = nullableString("suggestedCategoryId"),
            suggestedAccountId = nullableString("suggestedAccountId"),
            classification = optJSONObject("classification")?.classification(),
            matchedTxId = nullableString("matchedTxId"),
            candidateTxIds = ReconcileReceipts.decodeStringList(candidates.toString()),
            feeCents = nullableLong("feeCents"),
            reason = getString("reason"),
        )
    }

    // ---- 归类统计（按枚举 code 作键，未知 code 一律拒绝） ----

    private fun JSONObject.categoryCounts(): Map<ImportRowCategory, Int> = buildMap {
        keys().forEach { key ->
            val category = ImportRowCategory.fromCode(key)
                ?: throw LedgerValidationException("回执导入行分类统计键无效")
            put(category, getInt(key))
        }
    }

    // ---- 行级漂移 ----

    private fun ImportRowDrift.json() = JSONObject()
        .put("rowIndex", rowIndex)
        .put("previewCategory", previewCategory.code).put("currentCategory", currentCategory.code)
        .put("previewMatchedTxId", previewMatchedTxId ?: JSONObject.NULL)
        .put("currentMatchedTxId", currentMatchedTxId ?: JSONObject.NULL)
        .put("reason", reason)

    private fun JSONObject.drift() = ImportRowDrift(
        rowIndex = getInt("rowIndex"),
        previewCategory = ImportRowCategory.fromCode(getString("previewCategory"))
            ?: throw LedgerValidationException("回执漂移预演分类无效"),
        currentCategory = ImportRowCategory.fromCode(getString("currentCategory"))
            ?: throw LedgerValidationException("回执漂移当前分类无效"),
        previewMatchedTxId = nullableString("previewMatchedTxId"),
        currentMatchedTxId = nullableString("currentMatchedTxId"),
        reason = getString("reason"),
    )

    // ---- 分类决策（与 ReconcileReceipts 同构；ClassificationSource 无 code，按枚举名存取） ----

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
}
