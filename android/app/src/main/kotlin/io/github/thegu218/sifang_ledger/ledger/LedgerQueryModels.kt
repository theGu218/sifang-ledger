package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.LedgerV2Account
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus

/**
 * 账本查询结果的通用快照包装。
 *
 * 金额一律为 Long 型「分」；时间戳一律为 UTC 毫秒 Long；
 * 日期一律为 "YYYY-MM-DD" 字符串。兼容 minSdk 24，不使用 java.time。
 */
data class LedgerSnapshot<T>(
    /** 账本 ID。 */
    val ledgerId: String,
    /** 账本数据修订号（每次写入递增）。 */
    val revision: Long,
    /** 账本切换代数（用于识别快照是否已过期）。 */
    val switchGeneration: Long,
    /** 账本时区 ID（如 "Asia/Shanghai"）。 */
    val timezoneId: String,
    /** 具体查询结果载荷。 */
    val data: T,
)

/**
 * 商家身份类别。
 */
enum class MerchantKind {
    /** 收款方（商家）名称明确。 */
    NAMED_MERCHANT,

    /** 仅有支付平台、无商家名称。 */
    PLATFORM_ONLY,

    /** 收款方与平台均缺失。 */
    UNKNOWN,
}

/**
 * 商家归一化身份（聚合键 + 展示名 + 类别）。
 */
data class MerchantIdentity(
    /** 聚合键："merchant:收款方" / "platform:平台" / "unknown"。 */
    val merchantKey: String,
    /** 展示名称（平台类为「平台：xxx」，缺失为「未知商家」）。 */
    val displayName: String,
    /** 商家身份类别。 */
    val kind: MerchantKind,
) {
    companion object {
        /**
         * 由收款方与支付平台推导商家身份（纯函数，无副作用）。
         *
         * 规则：trim 后收款方非空 -> 具名商家；否则平台非空 -> 仅平台；否则未知。
         */
        fun from(payee: String, platform: String): MerchantIdentity {
            val trimmedPayee = payee.trim()
            if (trimmedPayee.isNotEmpty()) {
                return MerchantIdentity(
                    merchantKey = "merchant:$trimmedPayee",
                    displayName = trimmedPayee,
                    kind = MerchantKind.NAMED_MERCHANT,
                )
            }
            val trimmedPlatform = platform.trim()
            if (trimmedPlatform.isNotEmpty()) {
                return MerchantIdentity(
                    merchantKey = "platform:$trimmedPlatform",
                    displayName = "平台：$trimmedPlatform",
                    kind = MerchantKind.PLATFORM_ONLY,
                )
            }
            return MerchantIdentity(
                merchantKey = "unknown",
                displayName = "未知商家",
                kind = MerchantKind.UNKNOWN,
            )
        }
    }
}

/**
 * 单账户余额条目。
 */
data class AccountBalanceItem(
    /** 账户原始记录。 */
    val account: LedgerV2Account,
    /** 当前余额（分）。 */
    val balanceCents: Long,
    /** 该账户有效（未删除/未作废）流水条数。 */
    val activeEntryCount: Int,
)

/**
 * 账户总览（截至某归属日的余额与待处理汇总）。
 */
data class AccountOverview(
    /** 截止日期 "YYYY-MM-DD"。 */
    val asOfDate: String,
    /** 各账户余额明细。 */
    val accounts: List<AccountBalanceItem>,
    /** 已核实账户的余额合计（分）。 */
    val verifiedTotalBalanceCents: Long,
    /** 待确认支出合计（分）。 */
    val pendingExpenseTotalCents: Long,
    /** 待确认支出笔数。 */
    val pendingExpenseCount: Int,
    /** 在途资金合计（分）。 */
    val inTransitTotalCents: Long,
    /** 在途资金笔数。 */
    val inTransitCount: Int,
)

/**
 * 关联退款信息（挂在原支出下的退款到账记录）。
 */
data class LinkedRefundInfo(
    /** 退款流水 ID。 */
    val refundTxId: String,
    /** 原支出流水 ID。 */
    val originalTxId: String,
    /** 退款金额（分）。 */
    val amountCents: Long,
    /** 退款到账日 "YYYY-MM-DD"。 */
    val arrivalDate: String,
    /** 退款发生时间（UTC 毫秒）。 */
    val occurredAt: Long,
    /** 退款入账账户 ID。 */
    val accountId: String,
    /** 退款备注。 */
    val note: String,
)

/**
 * 支出及其关联退款条目（毛额/已退/净额）。
 */
data class ExpenseWithRefundsItem(
    /** 原支出流水记录。 */
    val transaction: LedgerV2Transaction,
    /** 支出毛额（分）。 */
    val grossAmountCents: Long,
    /** 已退款合计（分）。 */
    val refundedAmountCents: Long,
    /** 净支出（分）= 毛额 - 已退。 */
    val netAmountCents: Long,
    /** 关联的退款明细列表。 */
    val linkedRefunds: List<LinkedRefundInfo>,
)

/**
 * 退款流入条目（按到账日归属的退款收入视角）。
 */
data class RefundInflowItem(
    /** 退款流水 ID。 */
    val refundTxId: String,
    /** 原支出流水 ID。 */
    val originalTxId: String,
    /** 原支出归属日 "YYYY-MM-DD"。 */
    val originalBizDate: String,
    /** 退款金额（分）。 */
    val amountCents: Long,
    /** 退款到账日 "YYYY-MM-DD"。 */
    val arrivalDate: String,
    /** 退款发生时间（UTC 毫秒）。 */
    val occurredAt: Long,
    /** 退款入账账户 ID。 */
    val accountId: String,
    /** 原支出收款方。 */
    val payee: String,
    /** 退款备注。 */
    val note: String,
)

/**
 * 分类支出汇总（含退款抵扣与预算占用）。
 */
data class CategoryExpenseSummary(
    /** 分类 ID；未分类为 null。 */
    val categoryId: String?,
    /** 分类展示名。 */
    val categoryName: String,
    /** 支出毛额（分）。 */
    val grossExpenseCents: Long,
    /** 已退款抵扣（分）。 */
    val refundedCents: Long,
    /** 净支出（分）= 毛额 - 已退。 */
    val netExpenseCents: Long,
    /** 支出笔数。 */
    val expenseCount: Int,
    /** 占总支出比例（0..1）；总支出为 0 时为 null。 */
    val expenseShareRatio: Double?,
    /** 该分类预算（分）；未设预算为 null。 */
    val budgetCents: Long?,
    /** 预算使用率；未设预算或预算为 0 时为 null。 */
    val budgetUsageRatio: Double?,
)

/**
 * 商家支出汇总（按归一化商家身份聚合）。
 */
data class MerchantExpenseSummary(
    /** 商家聚合键。 */
    val merchantKey: String,
    /** 商家展示名。 */
    val displayName: String,
    /** 商家身份类别。 */
    val kind: MerchantKind,
    /** 支出毛额（分）。 */
    val grossExpenseCents: Long,
    /** 已退款抵扣（分）。 */
    val refundedCents: Long,
    /** 净支出（分）= 毛额 - 已退。 */
    val netExpenseCents: Long,
    /** 支出笔数。 */
    val expenseCount: Int,
    /** 该商家名下支出流水 ID 列表。 */
    val transactionIds: List<String>,
)

/**
 * 月度汇总（支出、收入、退款流入、分类/商家聚合与明细）。
 */
data class MonthlySummary(
    /** 月份 "YYYY-MM"。 */
    val yearMonth: String,
    /** 月起日 "YYYY-MM-DD"（含）。 */
    val startDate: String,
    /** 月止日 "YYYY-MM-DD"（含）。 */
    val endDate: String,
    /** 支出毛额（分）。 */
    val grossExpenseCents: Long,
    /** 支出已退款抵扣（分）。 */
    val refundedExpenseCents: Long,
    /** 净支出（分）。 */
    val netExpenseCents: Long,
    /** 支出笔数。 */
    val expenseCount: Int,
    /** 普通收入合计（分，不含退款流入）。 */
    val ordinaryIncomeCents: Long,
    /** 普通收入笔数。 */
    val incomeCount: Int,
    /** 退款流入合计（分）。 */
    val refundInflowTotalCents: Long,
    /** 退款流入明细。 */
    val refundInflows: List<RefundInflowItem>,
    /** 总预算（分）；未设为 null。 */
    val totalBudgetCents: Long?,
    /** 总预算使用率；未设或为 0 时为 null。 */
    val totalBudgetUsageRatio: Double?,
    /** 分类支出汇总列表。 */
    val categories: List<CategoryExpenseSummary>,
    /** 商家支出汇总列表。 */
    val merchants: List<MerchantExpenseSummary>,
    /** 支出及关联退款明细列表。 */
    val expenseDetails: List<ExpenseWithRefundsItem>,
)

/**
 * 商家环比对比条目（本期 vs 上期）。
 */
data class MerchantComparisonItem(
    /** 商家聚合键。 */
    val merchantKey: String,
    /** 商家展示名。 */
    val displayName: String,
    /** 商家身份类别。 */
    val kind: MerchantKind,
    /** 本期支出笔数。 */
    val currentExpenseCount: Int,
    /** 上期支出笔数。 */
    val previousExpenseCount: Int,
    /** 本期净支出（分）。 */
    val currentNetExpenseCents: Long,
    /** 上期净支出（分）。 */
    val previousNetExpenseCents: Long,
    /** 差额（分）= 本期 - 上期。 */
    val deltaCents: Long,
    /** 本期支出流水 ID 列表。 */
    val currentTransactionIds: List<String>,
    /** 上期支出流水 ID 列表。 */
    val previousTransactionIds: List<String>,
)

/**
 * 分类环比对比条目（含分类内商家级差异）。
 */
data class CategoryComparisonItem(
    /** 分类 ID；未分类为 null。 */
    val categoryId: String?,
    /** 分类展示名。 */
    val categoryName: String,
    /** 本期支出笔数。 */
    val currentExpenseCount: Int,
    /** 上期支出笔数。 */
    val previousExpenseCount: Int,
    /** 本期净支出（分）。 */
    val currentNetExpenseCents: Long,
    /** 上期净支出（分）。 */
    val previousNetExpenseCents: Long,
    /** 差额（分）= 本期 - 上期。 */
    val deltaCents: Long,
    /** 该分类下的商家级差异列表。 */
    val merchantDiffs: List<MerchantComparisonItem>,
)

/**
 * 月初至今（MTD）环比对比结果。
 */
data class MonthToDateComparison(
    /** 截止日期 "YYYY-MM-DD"。 */
    val asOfDate: String,
    /** 本期起日 "YYYY-MM-DD"（含）。 */
    val currentStartDate: String,
    /** 本期止日 "YYYY-MM-DD"（含）。 */
    val currentEndDate: String,
    /** 上期起日 "YYYY-MM-DD"（含）。 */
    val previousStartDate: String,
    /** 上期止日 "YYYY-MM-DD"（含）。 */
    val previousEndDate: String,
    /** 本期与上期天数是否不一致（如跨月天数差异）。 */
    val daysDiffer: Boolean,
    /** 上期是否存在可对比数据。 */
    val hasComparisonData: Boolean,
    /** 本期净支出（分）。 */
    val currentNetExpenseCents: Long,
    /** 上期净支出（分）。 */
    val previousNetExpenseCents: Long,
    /** 差额（分）= 本期 - 上期。 */
    val deltaCents: Long,
    /** 分类级差异列表。 */
    val categoryDiffs: List<CategoryComparisonItem>,
    /** 全部商家级差异列表（跨分类汇总）。 */
    val allMerchantDiffs: List<MerchantComparisonItem>,
)

/** 非空条件同时生效。集合为 null 表示不限，显式空集合表示不匹配。 */
data class TransactionQueryFilter(
    val startDate: String? = null,
    val endDate: String? = null,
    val kinds: Set<TxKind>? = null,
    val statuses: Set<TxStatus>? = null,
    val includeVoided: Boolean = false,
    val categoryId: String? = null,
    val uncategorizedOnly: Boolean = false,
    val accountId: String? = null,
    val source: String? = null,
    val merchantKey: String? = null,
    val keyword: String? = null,
    val txIds: List<String>? = null,
)

/** 命中某个转账账户后，仍展示同一笔交易的全部有效分录。 */
data class TransactionListItem(
    val transaction: LedgerV2Transaction,
    val activeEntries: List<LedgerV2AccountEntry>,
    val categoryName: String?,
    val accountNames: Map<String, String>,
    val linkedRefundTotalCents: Long,
    val netAmountCents: Long,
    val sourceLinkCount: Int,
)

data class TransactionQueryPage(
    val items: List<TransactionListItem>,
    val filteredCount: Int,
    val filteredExpenseNetCents: Long,
    val filteredIncomeCents: Long,
)

data class DailyExpenseSummary(
    val date: String,
    val grossExpenseCents: Long,
    val refundedExpenseCents: Long,
    val netExpenseCents: Long,
    val expenseCount: Int,
)
