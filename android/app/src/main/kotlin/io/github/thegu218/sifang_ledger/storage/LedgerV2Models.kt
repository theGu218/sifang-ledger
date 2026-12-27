package io.github.thegu218.sifang_ledger.storage

import java.util.Locale

/**
 * 独立新库 sifang_ledger_v2.db 的全局常量。
 *
 * 约定：金额一律为 Long 型「分」；主键一律为 String；
 * 时间戳一律为 UTC 毫秒 Long；归属日/变动日为 "YYYY-MM-DD" 字符串。
 */
object LedgerV2Constants {
    /** 当前 v2 库结构版本号。 */
    const val SCHEMA_VERSION = 1

    /** 独立新库的默认文件名（与旧库 sifang_ledger.db 完全隔离）。 */
    const val DEFAULT_DB_FILE_NAME = "sifang_ledger_v2.db"

    /** 默认账本时区（归属日按此时区切分）。 */
    const val DEFAULT_TIMEZONE_ID = "Asia/Shanghai"

    /** 总预算的保留分类 ID（不对应任何真实分类）。 */
    const val TOTAL_BUDGET_CATEGORY_ID = "__total__"
}

/**
 * 账本生命周期状态。
 */
enum class LedgerStatus(val code: String) {
    /** 正式启用中的账本。 */
    ACTIVE("active"),

    /** 预演/暂存中的账本（尚未转正）。 */
    STAGING("staging"),

    /** 已归档的账本（只读保留）。 */
    ARCHIVED("archived");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): LedgerStatus? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 分类收支方向。
 */
enum class CategoryType(val code: String) {
    /** 支出分类。 */
    EXPENSE("expense"),

    /** 收入分类。 */
    INCOME("income");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): CategoryType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 收款方规则适用的收支方向。
 */
enum class RuleDirection(val code: String) {
    /** 支出规则。 */
    EXPENSE("expense"),

    /** 收入规则。 */
    INCOME("income");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): RuleDirection? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 交易类型。
 */
enum class TxKind(val code: String) {
    /** 支出。 */
    EXPENSE("expense"),

    /** 收入。 */
    INCOME("income"),

    /** 账户间转账。 */
    TRANSFER("transfer"),

    /** 退款（冲减原支出）。 */
    REFUND("refund"),

    /** 手续费等附加费用。 */
    FEE("fee");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): TxKind? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 交易状态机。
 */
enum class TxStatus(val code: String) {
    /** 已入账（正常完成）。 */
    POSTED("posted"),

    /** 待确认账户（自动捕获尚未指定账户）。 */
    PENDING_ACCOUNT("pending_account"),

    /** 转账在途（转出已记、转入未确认）。 */
    IN_TRANSIT("in_transit"),

    /** 转账已退回。 */
    RETURNED("returned"),

    /** 已作废。 */
    VOIDED("voided");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): TxStatus? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 账户分录在交易中的角色。
 */
enum class EntryRole(val code: String) {
    /** 普通收支的主分录。 */
    PRIMARY("primary"),

    /** 转账的转出方分录。 */
    TRANSFER_OUT("transfer_out"),

    /** 转账的转入方分录。 */
    TRANSFER_IN("transfer_in"),

    /** 转账退回分录。 */
    TRANSFER_RETURN("transfer_return");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): EntryRole? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 操作回执状态（幂等重放结果）。
 */
enum class ReceiptStatus(val code: String) {
    /** 操作已实际执行并生效。 */
    APPLIED("applied"),

    /** 幂等命中，未产生新副作用。 */
    NO_OP("no_op");

    companion object {
        /** 严格按 code 解析；未知字符串返回 null，绝不静默回落。 */
        fun fromCode(code: String): ReceiptStatus? = entries.firstOrNull { it.code == code }
    }
}

/**
 * 账本元信息（每个账本一行）。
 *
 * @property ledgerId 账本主键
 * @property schemaVersion 建库时的结构版本号
 * @property status 账本生命周期状态
 * @property revision 单调递增的写修订号（乐观并发与回执对账依据）
 * @property timezoneId 账本时区 ID（如 Asia/Shanghai）
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerMeta(
    val ledgerId: String,
    val schemaVersion: Int,
    val status: LedgerStatus,
    val revision: Long,
    val timezoneId: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 全局当前启用账本指针（单行表）。
 *
 * @property activeLedgerId 当前启用的账本 ID
 * @property switchGeneration 切换代际号：每次切换账本单调递增，用于拒绝过期写入
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class ActiveLedgerState(
    val activeLedgerId: String,
    val switchGeneration: Long,
    val updatedAt: Long,
)

/**
 * v2 账本分类。
 *
 * @property ledgerId 所属账本 ID
 * @property id 分类主键（内置分类使用稳定 ID，见 [LedgerV2DefaultSeed]）
 * @property name 分类显示名
 * @property type 收支方向
 * @property iconName Material 图标名
 * @property colorValue ARGB 色值（Int，含 alpha 通道）
 * @property sortOrder 排序值（越小越靠前，「其他」固定 99 垫底）
 * @property isDefault 是否为内置默认分类
 * @property archived 是否已归档（软删除，不参与日常选择）
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerV2Category(
    val ledgerId: String,
    val id: String,
    val name: String,
    val type: CategoryType,
    val iconName: String,
    val colorValue: Int,
    val sortOrder: Int,
    val isDefault: Boolean,
    val archived: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * v2 账户。
 *
 * @property ledgerId 所属账本 ID
 * @property id 账户主键（内置账户使用稳定 ID，见 [LedgerV2DefaultSeed]）
 * @property name 账户显示名
 * @property iconName Material 图标名
 * @property colorValue ARGB 色值（Int，含 alpha 通道）
 * @property initialBalanceCents 期初余额（分）
 * @property sortOrder 排序值（越小越靠前）
 * @property isDefault 是否为内置默认账户
 * @property archived 是否已归档（软删除）
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerV2Account(
    val ledgerId: String,
    val id: String,
    val name: String,
    val iconName: String,
    val colorValue: Int,
    val initialBalanceCents: Long,
    val sortOrder: Int,
    val isDefault: Boolean,
    val archived: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * v2 月度预算（按「年月 + 分类」唯一）。
 *
 * @property ledgerId 所属账本 ID
 * @property id 预算主键
 * @property yearMonth 预算月份，格式 "YYYY-MM"
 * @property categoryId 分类 ID；总预算使用保留值 [LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID]
 * @property amountCents 预算金额（分）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerV2Budget(
    val ledgerId: String,
    val id: String,
    val yearMonth: String,
    val categoryId: String,
    val amountCents: Long,
    val updatedAt: Long,
) {
    /** 是否为总预算（而非某个具体分类的预算）。 */
    val isTotalBudget: Boolean get() = categoryId == LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID
}

/**
 * 收款方关键词自动归类规则。
 *
 * @property ledgerId 所属账本 ID
 * @property id 规则主键
 * @property direction 规则适用的收支方向
 * @property payeeKeyword 用户输入的原始关键词（保留展示原样）
 * @property normalizedKeyword 归一化后的匹配关键词（见 [LedgerV2DefaultSeed.normalizeRuleKeyword]）
 * @property categoryId 命中后建议的分类 ID
 * @property defaultNote 命中后预填的备注
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerV2PayeeRule(
    val ledgerId: String,
    val id: String,
    val direction: RuleDirection,
    val payeeKeyword: String,
    val normalizedKeyword: String,
    val categoryId: String,
    val defaultNote: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * v2 交易主记录。
 *
 * @property ledgerId 所属账本 ID
 * @property id 交易主键
 * @property kind 交易类型
 * @property status 交易状态
 * @property amountCents 金额（分，恒为非负；方向由 kind 与分录符号表达）
 * @property occurredAt 业务发生时间（UTC 毫秒）
 * @property occurredTimeEstimated 发生时间是否为估算（如仅知日期、时刻取默认值）
 * @property bizDate 归属日 "YYYY-MM-DD"（按账本时区切分，统计口径以此为准）
 * @property recordedAt 录入时间（UTC 毫秒）
 * @property platform 来源平台（如 wechat / alipay / manual）
 * @property channel 支付渠道（如零钱、余额宝、银行卡）
 * @property payee 收款方/付款方原始文案
 * @property categoryId 分类 ID；转账等无分类场景为 null
 * @property note 备注
 * @property source 记录来源标识（手动 / 自动捕获 / 导入等）
 * @property relatedTxId 关联交易 ID（退款关联原支出、转账配对等），无则 null
 * @property recordVersion 记录级乐观锁版本号
 * @property manualOverrides 人工修正字段集合的 JSON 序列化（自动捕获后哪些字段被人工改过）
 * @property createdAt 创建时间（UTC 毫秒）
 * @property updatedAt 最近更新时间（UTC 毫秒）
 */
data class LedgerV2Transaction(
    val ledgerId: String,
    val id: String,
    val kind: TxKind,
    val status: TxStatus,
    val amountCents: Long,
    val occurredAt: Long,
    val occurredTimeEstimated: Boolean,
    val bizDate: String,
    val recordedAt: Long,
    val platform: String,
    val channel: String,
    val payee: String,
    val categoryId: String?,
    val note: String,
    val source: String,
    val relatedTxId: String?,
    val recordVersion: Long,
    val manualOverrides: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 账户分录（余额变动的最小事实单元，一笔交易可含多条分录）。
 *
 * @property ledgerId 所属账本 ID
 * @property id 分录主键
 * @property transactionId 所属交易 ID
 * @property accountId 变动账户 ID
 * @property role 分录角色
 * @property deltaCents 余额变动（分，带符号：入账为正、出账为负）
 * @property entryAt 分录生效时间（UTC 毫秒）
 * @property entryDate 变动日 "YYYY-MM-DD"（按账本时区切分）
 * @property active 是否生效（作废/冲正时置 false，保留审计痕迹）
 * @property createdAt 创建时间（UTC 毫秒）
 */
data class LedgerV2AccountEntry(
    val ledgerId: String,
    val id: String,
    val transactionId: String,
    val accountId: String,
    val role: EntryRole,
    val deltaCents: Long,
    val entryAt: Long,
    val entryDate: String,
    val active: Boolean,
    val createdAt: Long,
)

/**
 * 操作回执（幂等与崩溃恢复的对账凭据，按 operationId 唯一）。
 *
 * @property ledgerId 所属账本 ID
 * @property operationId 客户端生成的全局唯一操作 ID
 * @property payloadHash 操作载荷哈希（同一 operationId 不同载荷即幂等冲突）
 * @property status 回执状态（实际执行 / 幂等空操作）
 * @property resultTxId 操作产生的交易 ID（无交易产物则 null）
 * @property resultJson 操作结果的 JSON 序列化（供重放时原样返回）
 * @property revision 操作落地时的账本修订号
 * @property createdAt 创建时间（UTC 毫秒）
 */
data class LedgerV2OperationReceipt(
    val ledgerId: String,
    val operationId: String,
    val payloadHash: String,
    val status: ReceiptStatus,
    val resultTxId: String?,
    val resultJson: String,
    val revision: Long,
    val createdAt: Long,
)

/**
 * 一次写操作的上下文凭据：写入前必须同时通过代际校验与幂等校验。
 *
 * @property ledgerId 目标账本 ID（不得为空白）
 * @property expectedGeneration 客户端持有的切换代际号（不得为负；与当前代际不符即拒绝写入）
 * @property operationId 全局唯一操作 ID（不得为空白）
 * @property payloadHash 操作载荷哈希（不得为空白）
 */
data class OperationContext(
    val ledgerId: String,
    val expectedGeneration: Long,
    val operationId: String,
    val payloadHash: String,
) {
    init {
        require(ledgerId.isNotBlank()) { "ledgerId 不能为空白" }
        require(expectedGeneration >= 0L) { "expectedGeneration 不能为负数：$expectedGeneration" }
        require(operationId.isNotBlank()) { "operationId 不能为空白" }
        require(payloadHash.isNotBlank()) { "payloadHash 不能为空白" }
    }
}

/**
 * 写操作统一返回结果。
 *
 * @param T 业务数据类型
 * @property data 业务数据（重放时为回执中保存的原结果）
 * @property revision 本次写入后的账本修订号
 * @property replayed 是否为幂等重放命中（true 表示未产生新副作用）
 */
data class LedgerV2WriteOutcome<T>(
    val data: T,
    val revision: Long,
    val replayed: Boolean,
)

/**
 * v2 存储层强类型异常族基类。
 * 调用方可按子类精确区分失败原因，禁止用裸 RuntimeException 混淆语义。
 */
sealed class LedgerV2Exception(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * 代际不匹配：客户端持有的 switchGeneration 已过期（期间发生过账本切换），写入被拒绝。
 */
class GenerationMismatchException(message: String, cause: Throwable? = null) : LedgerV2Exception(message, cause)

/**
 * 幂等冲突：同一 operationId 携带了不同的 payloadHash，语义上属于非法重放。
 */
class IdempotencyConflictException(message: String, cause: Throwable? = null) : LedgerV2Exception(message, cause)

/**
 * 版本冲突：记录级 recordVersion 乐观锁校验失败（记录已被其他写入更新）。
 */
class VersionConflictException(message: String, cause: Throwable? = null) : LedgerV2Exception(message, cause)

/**
 * 数据校验失败：字段取值/引用完整性/业务约束不合法。
 */
class LedgerValidationException(message: String, cause: Throwable? = null) : LedgerV2Exception(message, cause)

/**
 * v2 库默认种子数据与辅助工具。
 *
 * 内置分类/账户的名称、图标、色值、排序与 Flutter 侧 `lib/data/default_seed.dart` 保持 100% 一致；
 * ID 采用稳定内置常量，保证跨端引用与迁移映射可靠。
 */
object LedgerV2DefaultSeed {
    // ---- 支出分类稳定 ID（9 个） ----
    const val CAT_EXP_FOOD = "cat_exp_food"
    const val CAT_EXP_SNACK = "cat_exp_snack"
    const val CAT_EXP_SHOPPING = "cat_exp_shopping"
    const val CAT_EXP_TRANSPORT = "cat_exp_transport"
    const val CAT_EXP_STUDY = "cat_exp_study"
    const val CAT_EXP_ENTERTAINMENT = "cat_exp_entertainment"
    const val CAT_EXP_DORM = "cat_exp_dorm"
    const val CAT_EXP_MEDICAL = "cat_exp_medical"
    const val CAT_EXP_OTHER = "cat_exp_other"

    // ---- 收入分类稳定 ID（5 个） ----
    const val CAT_INC_LIVING = "cat_inc_living"
    const val CAT_INC_PARTTIME = "cat_inc_parttime"
    const val CAT_INC_REFUND = "cat_inc_refund"
    const val CAT_INC_TRANSFER = "cat_inc_transfer"
    const val CAT_INC_OTHER = "cat_inc_other"

    // ---- 账户稳定 ID（5 个） ----
    const val ACC_WECHAT = "acc_wechat"
    const val ACC_ALIPAY = "acc_alipay"
    const val ACC_BANK = "acc_bank"
    const val ACC_CAMPUS = "acc_campus"
    const val ACC_CASH = "acc_cash"

    /**
     * 生成默认分类种子（支出 9 个 + 收入 5 个），
     * 名称、iconName、colorValue、sortOrder、isDefault 与 `lib/data/default_seed.dart` 完全一致。
     *
     * @param ledgerId 目标账本 ID
     * @param nowMs 统一的创建/更新时间（UTC 毫秒）
     */
    fun defaultCategories(ledgerId: String, nowMs: Long): List<LedgerV2Category> = listOf(
        // ---- 支出分类（顺序与 sortOrder 对齐 Dart 侧 expenseCategories） ----
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_FOOD, name = "餐饮", type = CategoryType.EXPENSE,
            iconName = "restaurant", colorValue = 0xFFE67E22.toInt(), sortOrder = 1,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_SNACK, name = "零食饮品", type = CategoryType.EXPENSE,
            iconName = "local_cafe", colorValue = 0xFFE84393.toInt(), sortOrder = 2,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_SHOPPING, name = "购物日用", type = CategoryType.EXPENSE,
            iconName = "shopping_bag", colorValue = 0xFF3498DB.toInt(), sortOrder = 3,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_TRANSPORT, name = "交通出行", type = CategoryType.EXPENSE,
            iconName = "directions_transit", colorValue = 0xFF00A896.toInt(), sortOrder = 4,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_STUDY, name = "学习资料", type = CategoryType.EXPENSE,
            iconName = "menu_book", colorValue = 0xFF6C5CE7.toInt(), sortOrder = 5,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_ENTERTAINMENT, name = "娱乐社交", type = CategoryType.EXPENSE,
            iconName = "sports_esports", colorValue = 0xFFFD79A8.toInt(), sortOrder = 6,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_DORM, name = "水电宿舍", type = CategoryType.EXPENSE,
            iconName = "home", colorValue = 0xFF0984E3.toInt(), sortOrder = 7,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_MEDICAL, name = "医疗健康", type = CategoryType.EXPENSE,
            iconName = "local_hospital", colorValue = 0xFFD63031.toInt(), sortOrder = 8,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_EXP_OTHER, name = "其他", type = CategoryType.EXPENSE,
            iconName = "category", colorValue = 0xFF636E72.toInt(), sortOrder = 99,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        // ---- 收入分类（顺序与 sortOrder 对齐 Dart 侧 incomeCategories） ----
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_INC_LIVING, name = "生活费", type = CategoryType.INCOME,
            iconName = "savings", colorValue = 0xFF2ECC71.toInt(), sortOrder = 1,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_INC_PARTTIME, name = "兼职/奖学金", type = CategoryType.INCOME,
            iconName = "school", colorValue = 0xFF1ABC9C.toInt(), sortOrder = 2,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_INC_REFUND, name = "退款返现", type = CategoryType.INCOME,
            iconName = "replay", colorValue = 0xFF3498DB.toInt(), sortOrder = 3,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_INC_TRANSFER, name = "红包转账", type = CategoryType.INCOME,
            iconName = "redeem", colorValue = 0xFFE74C3C.toInt(), sortOrder = 4,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Category(
            ledgerId = ledgerId, id = CAT_INC_OTHER, name = "其他", type = CategoryType.INCOME,
            iconName = "category", colorValue = 0xFF636E72.toInt(), sortOrder = 99,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
    )

    /**
     * 生成默认账户种子（5 个），
     * 名称、iconName、colorValue、sortOrder、isDefault 与 `lib/data/default_seed.dart` 完全一致；
     * 期初余额统一为 0 分。
     *
     * @param ledgerId 目标账本 ID
     * @param nowMs 统一的创建/更新时间（UTC 毫秒）
     */
    fun defaultAccounts(ledgerId: String, nowMs: Long): List<LedgerV2Account> = listOf(
        LedgerV2Account(
            ledgerId = ledgerId, id = ACC_WECHAT, name = "微信",
            iconName = "chat_bubble", colorValue = 0xFF07C160.toInt(),
            initialBalanceCents = 0L, sortOrder = 1,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Account(
            ledgerId = ledgerId, id = ACC_ALIPAY, name = "支付宝",
            iconName = "account_balance_wallet", colorValue = 0xFF1677FF.toInt(),
            initialBalanceCents = 0L, sortOrder = 2,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Account(
            ledgerId = ledgerId, id = ACC_BANK, name = "银行卡",
            iconName = "credit_card", colorValue = 0xFF5C6BC0.toInt(),
            initialBalanceCents = 0L, sortOrder = 3,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Account(
            ledgerId = ledgerId, id = ACC_CAMPUS, name = "校园卡",
            iconName = "badge", colorValue = 0xFFFF9800.toInt(),
            initialBalanceCents = 0L, sortOrder = 4,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
        LedgerV2Account(
            ledgerId = ledgerId, id = ACC_CASH, name = "现金",
            iconName = "payments", colorValue = 0xFF795548.toInt(),
            initialBalanceCents = 0L, sortOrder = 5,
            isDefault = true, archived = false, createdAt = nowMs, updatedAt = nowMs,
        ),
    )

    /**
     * 收款方规则关键词归一化：
     * 去首尾空白 → 折叠中间连续空白为单个空格 → 以 [Locale.ROOT] 转小写。
     * 规则写入与匹配两侧必须使用同一归一化结果。
     */
    fun normalizeRuleKeyword(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
}
