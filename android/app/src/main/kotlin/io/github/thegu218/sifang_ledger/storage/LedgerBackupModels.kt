package io.github.thegu218.sifang_ledger.storage

/**
 * 备份导出 / 预检 / 隔离恢复的全局常量。
 *
 * 约定：金额一律为 Long 型「分」；时间戳一律为 UTC 毫秒 Long；
 * 归属日/变动日为 "YYYY-MM-DD" 字符串（与 [LedgerV2Constants] 口径一致）。
 */
object LedgerBackupConstants {
    /** 备份文件的应用标识（信封校验依据，拒绝非本应用的备份）。 */
    const val APP_TAG = "sifang_ledger"

    /** v0.1.0 旧版备份的结构版本号（兼容导出格式）。 */
    const val SCHEMA_VERSION_V1 = 1

    /** v2 库备份的结构版本号（当前格式）。 */
    const val SCHEMA_VERSION_V2 = 2

    /** 单个备份文件允许的最大字节数（50 MiB），超限即拒绝预检。 */
    const val MAX_BACKUP_BYTES: Long = 50L * 1024L * 1024L
}

/**
 * 备份诊断严重级别。
 */
enum class BackupDiagnosticSeverity(val code: String) {
    /** 提示：无需处理的说明性信息。 */
    INFO("info"),

    /** 警告：不阻断，但需人工关注。 */
    WARNING("warning"),

    /** 错误：阻断导出 / 预检 / 恢复。 */
    ERROR("error");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): BackupDiagnosticSeverity? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 单条备份诊断信息（定位到备份文件具体区块/条目/字段）。
 *
 * @property severity 严重级别
 * @property section 所属区块（如 "envelope" / "categories" / "accounts" / "budgets" /
 *   "payeeRules" / "transactions" / "accountEntries" / "sourceLinks" / "database"）
 * @property itemIndex 区块内条目序号（1-based，方便向用户定位第几条；无法定位时为 null）
 * @property fieldName 出问题的字段名（无法定位到字段时为 null）
 * @property message 诊断说明
 */
data class BackupDiagnostic(
    val severity: BackupDiagnosticSeverity,
    val section: String,
    val itemIndex: Int? = null,
    val fieldName: String? = null,
    val message: String,
)

/**
 * 账本并排对比摘要（备份侧与现账侧共用，结构完全同构以便逐项比对）。
 *
 * @property schemaVersion 结构版本号
 * @property timezoneId 账本时区 ID（如 Asia/Shanghai）
 * @property categoryCount 分类行数
 * @property accountCount 账户行数
 * @property budgetCount 预算行数
 * @property ruleCount 收款方规则行数
 * @property transactionCount 交易行数
 * @property accountEntryCount 账户分录行数
 * @property sourceLinkCount 来源链接行数
 * @property verifiedTotalBalanceCents 已核实总余额（分），
 *   按 accounts.initial_balance_cents + SUM(active account_entries.delta_cents) 计算
 * @property pendingAccountTxCount status == 'pending_account' 的交易笔数
 * @property inTransitTxCount status == 'in_transit' 的交易笔数
 * @property openReviewCount 未入账待核对项数量；备份文件本身严格不含未入账临时线索故为 0，
 *   现账侧为实际 open 数量
 * @property earliestBizDate 最小 biz_date（"YYYY-MM-DD"），无交易为 null
 * @property latestBizDate 最大 biz_date（"YYYY-MM-DD"），无交易为 null
 * @property includesPayeeRules 备份是否含收款方规则区块
 *   （兼容 v0.1.0 旧版 v1 备份省略 payeeRules 键的场景）
 */
data class BackupLedgerOverview(
    val schemaVersion: Int,
    val timezoneId: String,
    val categoryCount: Int,
    val accountCount: Int,
    val budgetCount: Int,
    val ruleCount: Int,
    val transactionCount: Int,
    val accountEntryCount: Int,
    val sourceLinkCount: Int,
    val verifiedTotalBalanceCents: Long,
    val pendingAccountTxCount: Int,
    val inTransitTxCount: Int,
    val openReviewCount: Int,
    val earliestBizDate: String? = null,
    val latestBizDate: String? = null,
    val includesPayeeRules: Boolean = true,
)

/**
 * 单快照导出结果。
 *
 * @property ledgerId 导出快照所属账本 ID
 * @property revision 导出时的账本修订号
 * @property switchGeneration 导出时的切换代际号
 * @property schemaVersion 备份文件的结构版本号
 * @property exportedAtMs 导出时间（UTC 毫秒）
 * @property jsonContent 备份 JSON 全文
 * @property overview 备份侧账本摘要
 * @property excludedOpenReviewCount 按已批准决定 D 排除的未入账待核对项数量
 * @property warnings 导出过程中的警告诊断列表
 */
data class BackupExportResult(
    val ledgerId: String,
    val revision: Long,
    val switchGeneration: Long,
    val schemaVersion: Int,
    val exportedAtMs: Long,
    val jsonContent: String,
    val overview: BackupLedgerOverview,
    val excludedOpenReviewCount: Int,
    val warnings: List<BackupDiagnostic> = emptyList(),
)

/**
 * 严苛预检报告（纯校验，绝不落库）。
 *
 * @property valid 是否全部通过（可进入隔离恢复）
 * @property detectedSchemaVersion 检测到的备份结构版本号（无法识别时为 null）
 * @property includesPayeeRules 备份是否含收款方规则区块
 * @property backupOverview 备份侧账本摘要（无法采集时为 null）
 * @property diagnostics 预检诊断列表
 */
data class BackupPrecheckReport(
    val valid: Boolean,
    val detectedSchemaVersion: Int?,
    val includesPayeeRules: Boolean,
    val backupOverview: BackupLedgerOverview?,
    val diagnostics: List<BackupDiagnostic> = emptyList(),
) {
    /** 阻断级诊断列表（存在任一条即不可恢复）。 */
    val errors: List<BackupDiagnostic> get() = diagnostics.filter { it.severity == BackupDiagnosticSeverity.ERROR }

    /** 警告级诊断列表（不阻断，但需向用户展示）。 */
    val warnings: List<BackupDiagnostic> get() = diagnostics.filter { it.severity == BackupDiagnosticSeverity.WARNING }
}

/**
 * 隔离恢复预览（在隔离 STAGING 账本重建并做完完整性与外键检查后的并排对比预览）。
 *
 * @property candidateLedgerId 隔离候选账本 ID（STAGING 状态，尚未转正）
 * @property sourceSchemaVersion 备份文件的结构版本号
 * @property precheck 进入恢复前依据的严苛预检报告
 * @property backupOverview 备份侧账本摘要
 * @property currentLedgerId 当前活跃账本 ID（恢复到尚未初始化的新库时为 null，
 *   替换现有活跃账本时为当前活跃账本 ID）
 * @property expectedCurrentGeneration 预览时持有的切换代际号期望值（新库时为 null）
 * @property expectedCurrentRevision 预览时持有的账本修订号期望值（新库时为 null）
 * @property currentOverview 现账侧账本摘要（尚未初始化时为 null）
 * @property balanceDiffCents 总余额差额（分），
 *   backupOverview.verifiedTotalBalanceCents - (currentOverview?.verifiedTotalBalanceCents ?: 0L)
 * @property integrityCheckResult PRAGMA integrity_check 输出
 * @property foreignKeyCheckViolations 外键检查违规项（空列表表示无违规）
 * @property warnings 恢复预演过程中的警告诊断列表
 * @property readyToCommit 是否具备用户确认后切换生效的条件
 */
data class RestoreStagingPreview(
    val candidateLedgerId: String,
    val sourceSchemaVersion: Int,
    val precheck: BackupPrecheckReport,
    val backupOverview: BackupLedgerOverview,
    val currentLedgerId: String?,
    val expectedCurrentGeneration: Long?,
    val expectedCurrentRevision: Long?,
    val currentOverview: BackupLedgerOverview?,
    val balanceDiffCents: Long,
    val integrityCheckResult: List<String>,
    val foreignKeyCheckViolations: List<String>,
    val warnings: List<BackupDiagnostic> = emptyList(),
    val readyToCommit: Boolean,
)

/**
 * 恢复提交结果（用户确认后隔离候选账本切换生效的快照）。
 *
 * @property activeLedgerState 切换后的全局启用账本指针
 * @property restoredLedgerId 本次恢复转正的账本 ID
 * @property previousLedgerId 被替换的前任活跃账本 ID（恢复到新库时为 null）
 * @property overview 恢复后账本摘要
 * @property sourceSchemaVersion 备份文件的结构版本号
 */
data class RestoreCommitResult(
    val activeLedgerState: ActiveLedgerState,
    val restoredLedgerId: String,
    val previousLedgerId: String?,
    val overview: BackupLedgerOverview,
    val sourceSchemaVersion: Int,
)

/**
 * 恢复取消结果（用户取消预览并丢弃隔离候选账本的结果）。
 *
 * @property candidateLedgerId 被丢弃的隔离候选账本 ID
 * @property discarded 隔离候选账本是否已成功丢弃
 * @property activeLedgerState 取消后的全局启用账本指针（尚未初始化时为 null）
 */
data class RestoreCancelResult(
    val candidateLedgerId: String,
    val discarded: Boolean,
    val activeLedgerState: ActiveLedgerState?,
)
