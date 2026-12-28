package io.github.thegu218.sifang_ledger.storage

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 迁移诊断严重级别。
 */
enum class MigrationDiagnosticSeverity(val code: String) {
    /** 错误：阻断迁移或转正。 */
    ERROR("error"),

    /** 警告：不阻断，但需人工关注。 */
    WARNING("warning");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): MigrationDiagnosticSeverity? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 单条迁移诊断信息（定位到旧库具体行/字段）。
 *
 * @property severity 严重级别
 * @property tableName 旧库表名
 * @property legacyRowId 旧库行主键（无法定位到行时为 null）
 * @property fieldName 出问题的字段名
 * @property message 诊断说明
 */
data class MigrationDiagnostic(
    val severity: MigrationDiagnosticSeverity,
    val tableName: String,
    val legacyRowId: Long?,
    val fieldName: String,
    val message: String,
)

/**
 * 旧库 v1 各表行数统计（对账基线）。
 *
 * @property categoryCount 分类行数
 * @property accountCount 账户行数
 * @property budgetCount 预算行数
 * @property ruleCount 收款方规则行数
 * @property transactionCount 交易行数
 */
data class LegacyV1TableCounts(
    val categoryCount: Int,
    val accountCount: Int,
    val budgetCount: Int,
    val ruleCount: Int,
    val transactionCount: Int,
)

/**
 * 单个账户的余额对账摘要（旧库口径 vs 新库映射）。
 *
 * @property legacyAccountId 旧库账户主键
 * @property v2AccountId 迁移后的 v2 账户 ID
 * @property accountName 账户显示名
 * @property initialBalanceCents 期初余额（分）
 * @property finalBalanceCents 期末余额（分）
 * @property monthEndBalancesCents 各月末余额（分），键为 "YYYY-MM"
 */
data class LegacyAccountBalanceSummary(
    val legacyAccountId: Long,
    val v2AccountId: String,
    val accountName: String,
    val initialBalanceCents: Long,
    val finalBalanceCents: Long,
    val monthEndBalancesCents: Map<String, Long>,
)

/**
 * 单月收支与预算对账摘要。
 *
 * @property yearMonth 月份，格式 "YYYY-MM"
 * @property expenseCount 支出笔数
 * @property expenseCents 支出合计（分）
 * @property incomeCount 收入笔数
 * @property incomeCents 收入合计（分）
 * @property categoryExpenseCents 按分类汇总支出（分），键为分类 ID
 * @property payeeExpenseCents 按收款方汇总支出（分），键为收款方文案
 * @property totalBudgetCents 当月总预算（分）；未设置时为 null
 * @property categoryBudgetCents 按分类汇总预算（分），键为分类 ID
 */
data class LegacyMonthSummary(
    val yearMonth: String,
    val expenseCount: Int,
    val expenseCents: Long,
    val incomeCount: Int,
    val incomeCents: Long,
    val categoryExpenseCents: Map<String, Long>,
    val payeeExpenseCents: Map<String, Long>,
    val totalBudgetCents: Long?,
    val categoryBudgetCents: Map<String, Long>,
)

/**
 * 迁移对账的一侧汇总（旧库侧或候选新库侧，结构完全同构以便逐项比对）。
 *
 * @property tableCounts 各表行数统计
 * @property accountBalances 账户余额摘要列表
 * @property monthlySummaries 月度摘要列表
 * @property ruleSignatures 收款方规则签名集合（用于规则等价性比对）
 */
data class MigrationSideSummary(
    val tableCounts: LegacyV1TableCounts,
    val accountBalances: List<LegacyAccountBalanceSummary>,
    val monthlySummaries: List<LegacyMonthSummary>,
    val ruleSignatures: Set<String>,
)

/**
 * 单条对账差异。
 *
 * @property scope 差异所属范围（如 table_counts / account_balance / month_summary / rules）
 * @property key 差异定位键（如账户 ID、"YYYY-MM" 等）
 * @property legacyValue 旧库侧取值（字符串化）
 * @property candidateValue 候选新库侧取值（字符串化）
 * @property message 差异说明
 */
data class ReconciliationDiff(
    val scope: String,
    val key: String,
    val legacyValue: String,
    val candidateValue: String,
    val message: String,
)

/**
 * 旧库 Long 主键 → 新库 String 主键的迁移映射（各表独立）。
 *
 * @property categoryIds 分类 ID 映射
 * @property accountIds 账户 ID 映射
 * @property budgetIds 预算 ID 映射
 * @property ruleIds 规则 ID 映射
 * @property transactionIds 交易 ID 映射
 */
data class MigrationIdMapping(
    val categoryIds: Map<Long, String> = emptyMap(),
    val accountIds: Map<Long, String> = emptyMap(),
    val budgetIds: Map<Long, String> = emptyMap(),
    val ruleIds: Map<Long, String> = emptyMap(),
    val transactionIds: Map<Long, String> = emptyMap(),
)

/**
 * 迁移验证报告（转正前的完整体检结果）。
 *
 * @property candidateLedgerId 候选账本 ID
 * @property timezoneId 候选账本时区 ID
 * @property passed 是否全部通过（可转正）
 * @property integrityCheckResult PRAGMA integrity_check 输出
 * @property foreignKeyCheckViolations 外键检查违规项（空列表表示无违规）
 * @property diagnostics 迁移诊断列表
 * @property diffs 对账差异列表（空列表表示两侧完全一致）
 * @property legacySummary 旧库侧汇总（无法采集时为 null）
 * @property candidateSummary 候选新库侧汇总（无法采集时为 null）
 * @property idMapping 新旧主键映射
 */
data class MigrationVerificationReport(
    val candidateLedgerId: String,
    val timezoneId: String,
    val passed: Boolean,
    val integrityCheckResult: List<String>,
    val foreignKeyCheckViolations: List<String>,
    val diagnostics: List<MigrationDiagnostic>,
    val diffs: List<ReconciliationDiff>,
    val legacySummary: MigrationSideSummary?,
    val candidateSummary: MigrationSideSummary?,
    val idMapping: MigrationIdMapping,
)

/**
 * 迁移转正结果（候选账本切换为正式启用账本后的快照）。
 *
 * @property activeLedgerState 转正后的全局启用账本指针
 * @property candidateLedgerId 本次转正的候选账本 ID
 * @property report 转正依据的验证报告
 */
data class MigrationPromotionResult(
    val activeLedgerState: ActiveLedgerState,
    val candidateLedgerId: String,
    val report: MigrationVerificationReport,
)

/**
 * 单月净支出/普通收入的前后变化量（历史纠错预演口径）。
 *
 * @property yearMonth 月份，格式 "YYYY-MM"
 * @property beforeNetExpenseCents 纠错前净支出（分）
 * @property afterNetExpenseCents 纠错后净支出（分）
 * @property beforeOrdinaryIncomeCents 纠错前普通收入（分，不含退款/转账）
 * @property afterOrdinaryIncomeCents 纠错后普通收入（分）
 */
data class MonthlyNetDelta(
    val yearMonth: String,
    val beforeNetExpenseCents: Long,
    val afterNetExpenseCents: Long,
    val beforeOrdinaryIncomeCents: Long,
    val afterOrdinaryIncomeCents: Long,
)

/**
 * 历史主动纠错预演结果（仅作用于新账本，绝不改旧库）。
 *
 * @property targetLedgerId 目标新账本 ID
 * @property legacyIncomeTxId 被纠错的旧式收入交易 ID（收入转退款场景），无则 null
 * @property originalExpenseTxId 退款关联的原支出交易 ID，无则 null
 * @property transferFromTxId 转账转出方交易 ID（支出对转转账场景），无则 null
 * @property transferToTxId 转账转入方交易 ID，无则 null
 * @property monthlyDeltas 受影响月份的前后变化量列表
 * @property totalBalanceChangeCents 全部账户余额净变化（分）
 */
data class HistoricalCorrectionPreview(
    val targetLedgerId: String,
    val legacyIncomeTxId: String? = null,
    val originalExpenseTxId: String? = null,
    val transferFromTxId: String? = null,
    val transferToTxId: String? = null,
    val monthlyDeltas: List<MonthlyNetDelta>,
    val totalBalanceChangeCents: Long,
)

/**
 * 命令：把一笔旧式「收入」纠正为对原支出的退款（仅作用于新账本）。
 *
 * @property legacyIncomeTxId 待纠错的旧式收入交易 ID
 * @property expectedLegacyIncomeVersion 该交易的 recordVersion 乐观锁期望值
 * @property originalExpenseTxId 退款关联的原支出交易 ID
 * @property newRefundTxId 新退款交易 ID（调用方指定；null 表示由执行层生成）
 */
data class ConvertLegacyIncomeToRefundCommand(
    val legacyIncomeTxId: String,
    val expectedLegacyIncomeVersion: Long,
    val originalExpenseTxId: String,
    val newRefundTxId: String? = null,
)

/**
 * 命令：把「支出 + 对应收入」一对记录纠正为账户间转账（仅作用于新账本）。
 *
 * @property outgoingExpenseTxId 转出侧支出交易 ID
 * @property expectedOutgoingVersion 转出侧交易的 recordVersion 乐观锁期望值
 * @property incomingIncomeTxId 转入侧收入交易 ID（尚未入账时为 null）
 * @property expectedIncomingVersion 转入侧交易的 recordVersion 乐观锁期望值（无转入侧时为 null）
 * @property toAccountId 转入账户 ID
 * @property feeCents 转账手续费（分，非负）
 * @property newTransferTxId 新转账交易 ID（调用方指定；null 表示由执行层生成）
 */
data class ConvertLegacyExpensePairToTransferCommand(
    val outgoingExpenseTxId: String,
    val expectedOutgoingVersion: Long,
    val incomingIncomeTxId: String? = null,
    val expectedIncomingVersion: Long? = null,
    val toAccountId: String,
    val feeCents: Long = 0L,
    val newTransferTxId: String? = null,
)

/**
 * 历史主动纠错执行结果（可序列化入操作回执，供幂等重放原样返回）。
 *
 * @property preview 纠错预演快照（执行时口径）
 * @property voidedTxIds 被作废的交易 ID 列表
 * @property createdTxIds 新建的交易 ID 列表
 */
data class HistoricalCorrectionResult(
    val preview: HistoricalCorrectionPreview,
    val voidedTxIds: List<String>,
    val createdTxIds: List<String>,
)

/**
 * [HistoricalCorrectionResult] 的回执 JSON 编解码器。
 *
 * 约定：可空字段显式写入 JSON null（解码严格还原 null，绝不回落为空串）；
 * 金额与版本号一律以 Long 编解码，杜绝 Int 截断。
 */
internal object MigrationReceipts {

    /** 将纠错结果编码为回执 JSON 字符串。 */
    fun encodeCorrection(result: HistoricalCorrectionResult): String {
        val preview = result.preview
        val previewJson = JSONObject()
            .put("targetLedgerId", preview.targetLedgerId)
            .put("legacyIncomeTxId", preview.legacyIncomeTxId ?: JSONObject.NULL)
            .put("originalExpenseTxId", preview.originalExpenseTxId ?: JSONObject.NULL)
            .put("transferFromTxId", preview.transferFromTxId ?: JSONObject.NULL)
            .put("transferToTxId", preview.transferToTxId ?: JSONObject.NULL)
            .put("monthlyDeltas", JSONArray().apply {
                preview.monthlyDeltas.forEach { delta ->
                    put(JSONObject()
                        .put("yearMonth", delta.yearMonth)
                        .put("beforeNetExpenseCents", delta.beforeNetExpenseCents)
                        .put("afterNetExpenseCents", delta.afterNetExpenseCents)
                        .put("beforeOrdinaryIncomeCents", delta.beforeOrdinaryIncomeCents)
                        .put("afterOrdinaryIncomeCents", delta.afterOrdinaryIncomeCents))
                }
            })
            .put("totalBalanceChangeCents", preview.totalBalanceChangeCents)
        return JSONObject()
            .put("preview", previewJson)
            .put("voidedTxIds", JSONArray(result.voidedTxIds))
            .put("createdTxIds", JSONArray(result.createdTxIds))
            .toString()
    }

    /**
     * 从回执 JSON 字符串严格解码纠错结果。
     * 结构缺失或类型不符时抛出 [LedgerValidationException]，绝不静默回落。
     */
    fun decodeCorrection(json: String): HistoricalCorrectionResult = try {
        val root = JSONObject(json)
        val previewJson = root.getJSONObject("preview")
        val deltasJson = previewJson.getJSONArray("monthlyDeltas")
        val monthlyDeltas = ArrayList<MonthlyNetDelta>(deltasJson.length())
        for (i in 0 until deltasJson.length()) {
            val deltaJson = deltasJson.getJSONObject(i)
            monthlyDeltas += MonthlyNetDelta(
                yearMonth = deltaJson.getString("yearMonth"),
                beforeNetExpenseCents = deltaJson.getLong("beforeNetExpenseCents"),
                afterNetExpenseCents = deltaJson.getLong("afterNetExpenseCents"),
                beforeOrdinaryIncomeCents = deltaJson.getLong("beforeOrdinaryIncomeCents"),
                afterOrdinaryIncomeCents = deltaJson.getLong("afterOrdinaryIncomeCents"),
            )
        }
        val preview = HistoricalCorrectionPreview(
            targetLedgerId = previewJson.getString("targetLedgerId"),
            legacyIncomeTxId = previewJson.optStringOrNull("legacyIncomeTxId"),
            originalExpenseTxId = previewJson.optStringOrNull("originalExpenseTxId"),
            transferFromTxId = previewJson.optStringOrNull("transferFromTxId"),
            transferToTxId = previewJson.optStringOrNull("transferToTxId"),
            monthlyDeltas = monthlyDeltas,
            totalBalanceChangeCents = previewJson.getLong("totalBalanceChangeCents"),
        )
        HistoricalCorrectionResult(
            preview = preview,
            voidedTxIds = root.getJSONArray("voidedTxIds").toStringList(),
            createdTxIds = root.getJSONArray("createdTxIds").toStringList(),
        )
    } catch (e: JSONException) {
        throw LedgerValidationException("历史纠错回执 JSON 解析失败：${e.message}", e)
    }

    /** 严格读取可空字符串：JSON null 或缺失返回 null，其余按字符串还原。 */
    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else getString(key)

    /** 将 JSON 数组逐项还原为字符串列表（元素必须为字符串）。 */
    private fun JSONArray.toStringList(): List<String> =
        ArrayList<String>(length()).also { list ->
            for (i in 0 until length()) {
                list += getString(i)
            }
        }
}
