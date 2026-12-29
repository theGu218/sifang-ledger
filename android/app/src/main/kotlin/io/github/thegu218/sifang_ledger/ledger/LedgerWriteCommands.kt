package io.github.thegu218.sifang_ledger.ledger

import io.github.thegu218.sifang_ledger.storage.CategoryType
import io.github.thegu218.sifang_ledger.storage.LedgerV2Category
import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.LedgerV2Account
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
import io.github.thegu218.sifang_ledger.storage.LedgerV2Budget
import io.github.thegu218.sifang_ledger.storage.LedgerV2PayeeRule
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import org.json.JSONArray
import org.json.JSONObject

/** 编辑时区分保留原值和显式赋值。可空字段允许用 Set(null) 清空。 */
sealed class FieldPatch<out T> {
    data object Unchanged : FieldPatch<Nothing>()
    data class Set<T>(val value: T) : FieldPatch<T>()
}

/** 所有金额均为 Long 型分，时间为 UTC 毫秒，日期按账本时区表示为 YYYY-MM-DD。 */
data class CreateAccountCommand(
    val name: String,
    val iconName: String = "wallet",
    val colorValue: Int = 0xFF2E7D6B.toInt(),
    val initialBalanceCents: Long = 0L,
    val sortOrder: Int = 0,
    val accountId: String? = null,
)

data class UpdateAccountCommand(
    val accountId: String,
    val name: String,
    val iconName: String,
    val colorValue: Int,
    val initialBalanceCents: Long,
    val sortOrder: Int,
)

data class ArchiveAccountCommand(val accountId: String, val archived: Boolean = true)

data class CreateCategoryCommand(
    val name: String,
    val type: CategoryType,
    val iconName: String = "category",
    val colorValue: Int = 0xFF2E7D6B.toInt(),
    val sortOrder: Int = 0,
    val categoryId: String? = null,
)

data class UpdateCategoryCommand(
    val categoryId: String,
    val name: String,
    val iconName: String,
    val colorValue: Int,
    val sortOrder: Int,
)

data class ArchiveCategoryCommand(val categoryId: String, val archived: Boolean = true)
data class DeleteBudgetCommand(val yearMonth: String, val categoryId: String)

data class UpsertPayeeRuleCommand(
    val direction: RuleDirection,
    val payeeKeyword: String,
    val categoryId: String,
    val defaultNote: String = "",
    val preserveExistingDefaultNote: Boolean = false,
    val ruleId: String? = null,
)

data class DeletePayeeRuleCommand(val ruleId: String)
data class CategoryWriteResult(val category: LedgerV2Category)
data class BudgetDeleteResult(val yearMonth: String, val categoryId: String, val deleted: Boolean)
data class PayeeRuleWriteResult(val rule: LedgerV2PayeeRule)
data class PayeeRuleDeleteResult(val ruleId: String, val deleted: Boolean)

data class SetAccountInitialBalanceCommand(val accountId: String, val initialBalanceCents: Long)

/** 同一个月、同一分类只有一条预算，budgetId 用于新建时指定编号。 */
data class UpsertBudgetCommand(
    val yearMonth: String,
    val categoryId: String,
    val amountCents: Long,
    val budgetId: String? = null,
)

/** 方向由本次交易决定。缺省保留同方向、同归一化关键词的旧备注。 */
data class PayeeRuleUpsertDraft(
    val payeeKeyword: String,
    val categoryId: String,
    val defaultNote: String? = null,
    val preserveExistingDefaultNote: Boolean = true,
)

/** 付款已确认但账户未知时传 null，先计消费，后补扣款。 */
data class RecordExpenseCommand(
    val amountCents: Long,
    val accountId: String?,
    val categoryId: String? = null,
    val occurredAt: Long,
    val occurredTimeEstimated: Boolean = false,
    val bizDate: String? = null,
    val recordedAt: Long? = null,
    val platform: String = "",
    val channel: String = "",
    val payee: String = "",
    val note: String = "",
    val source: String = "manual",
    val manualOverrides: String = "",
    val txId: String? = null,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 普通收入必须指定实际到账账户。 */
data class RecordIncomeCommand(
    val amountCents: Long,
    val accountId: String,
    val categoryId: String? = null,
    val occurredAt: Long,
    val occurredTimeEstimated: Boolean = false,
    val bizDate: String? = null,
    val recordedAt: Long? = null,
    val platform: String = "",
    val channel: String = "",
    val payee: String = "",
    val note: String = "",
    val source: String = "manual",
    val manualOverrides: String = "",
    val txId: String? = null,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 扣款时刻、日期各自缺省沿用原单。 */
data class AssignAccountCommand(
    val transactionId: String,
    val expectedRecordVersion: Long,
    val accountId: String,
    val entryAt: Long? = null,
    val entryDate: String? = null,
)

/** 另扣时传入本金，已含手续费时传入总扣款。 */
enum class TransferFeeMode { EXTRA_FEE, INCLUDED_IN_TOTAL }

/** 有手续费凭据时才传入，与转账本金在同一事务记账。 */
data class TransferFeeSpec(
    val feeCents: Long,
    val mode: TransferFeeMode = TransferFeeMode.EXTRA_FEE,
    val categoryId: String? = null,
    val note: String = "",
    val feeTxId: String? = null,
    val feeAt: Long? = null,
    val feeDate: String? = null,
)

/** 仅收到申请或确认未扣款，保存回执即可。 */
data class TransferApplicationCommand(
    val fromAccountId: String,
    val toAccountId: String? = null,
    val requestedAmountCents: Long,
    val appliedAt: Long,
    val note: String = "",
)

/** 已扣款，尚未确认到账。 */
data class InitiateTransferCommand(
    val fromAccountId: String,
    val amountCents: Long,
    val occurredAt: Long,
    val occurredTimeEstimated: Boolean = false,
    val bizDate: String? = null,
    val recordedAt: Long? = null,
    val platform: String = "",
    val channel: String = "",
    val payee: String = "",
    val note: String = "",
    val source: String = "manual",
    val txId: String? = null,
    val feeSpec: TransferFeeSpec? = null,
)

/** 为在途本金补记到账。 */
data class CompleteTransferCommand(
    val transferTxId: String,
    val expectedRecordVersion: Long,
    val toAccountId: String,
    val arrivedAt: Long,
    val arrivalDate: String? = null,
)

/** 本金实际退回原转出账户。 */
data class ReturnTransferCommand(
    val transferTxId: String,
    val expectedRecordVersion: Long,
    val returnedAt: Long,
    val returnDate: String? = null,
)

/** 两边均已核实，一次写完转出、到账和可选手续费。 */
data class RecordCompletedTransferCommand(
    val fromAccountId: String,
    val toAccountId: String,
    val amountCents: Long,
    val occurredAt: Long,
    val arrivedAt: Long? = null,
    val arrivalDate: String? = null,
    val occurredTimeEstimated: Boolean = false,
    val bizDate: String? = null,
    val recordedAt: Long? = null,
    val platform: String = "",
    val channel: String = "",
    val payee: String = "",
    val note: String = "",
    val source: String = "manual",
    val txId: String? = null,
    val feeSpec: TransferFeeSpec? = null,
)

/** 事后确认的独立手续费，关联到已有转账。 */
data class RecordTransferFeeCommand(
    val transferTxId: String,
    val accountId: String,
    val feeCents: Long,
    val occurredAt: Long,
    val bizDate: String? = null,
    val categoryId: String? = null,
    val note: String = "",
    val source: String = "manual",
    val txId: String? = null,
)

/** 记录实际退款到账时间，净消费通过原单编号追溯到原消费月。 */
data class RecordRefundCommand(
    val originalTxId: String,
    val amountCents: Long,
    val accountId: String,
    val refundedAt: Long,
    val refundEntryDate: String? = null,
    val recordedAt: Long? = null,
    val platform: String = "",
    val channel: String = "",
    val payee: String = "",
    val note: String = "",
    val source: String = "manual",
    val txId: String? = null,
)

/** 仅修改明确提供的字段，待核支出的补账户另走 AssignAccountCommand。 */
data class EditTransactionCommand(
    val transactionId: String,
    val expectedRecordVersion: Long,
    val amountCents: FieldPatch<Long> = FieldPatch.Unchanged,
    val accountId: FieldPatch<String> = FieldPatch.Unchanged,
    val occurredAt: FieldPatch<Long> = FieldPatch.Unchanged,
    val occurredTimeEstimated: FieldPatch<Boolean> = FieldPatch.Unchanged,
    val bizDate: FieldPatch<String> = FieldPatch.Unchanged,
    val categoryId: FieldPatch<String?> = FieldPatch.Unchanged,
    val platform: FieldPatch<String> = FieldPatch.Unchanged,
    val channel: FieldPatch<String> = FieldPatch.Unchanged,
    val payee: FieldPatch<String> = FieldPatch.Unchanged,
    val note: FieldPatch<String> = FieldPatch.Unchanged,
    val manualOverrides: FieldPatch<String> = FieldPatch.Unchanged,
    val rememberRule: PayeeRuleUpsertDraft? = null,
)

/** 撤销有手续费的转账须明确同意联动撤销。 */
data class VoidTransactionCommand(
    val transactionId: String,
    val expectedRecordVersion: Long,
    val voidLinkedFees: Boolean = false,
)

/** 本次写入后的主交易和有效分录快照。随转账新记的手续费单独返回。 */
data class TransactionWriteResult(
    val transaction: LedgerV2Transaction,
    val entries: List<LedgerV2AccountEntry>,
    val linkedFee: LedgerV2Transaction? = null,
    val linkedFeeEntry: LedgerV2AccountEntry? = null,
    val upsertedRule: LedgerV2PayeeRule? = null,
)

/** 未动账的申请回执。 */
data class TransferApplicationResult(
    val fromAccountId: String,
    val toAccountId: String?,
    val requestedAmountCents: Long,
    val appliedAt: Long,
    val note: String,
)

data class AccountWriteResult(val account: LedgerV2Account)
data class BudgetWriteResult(val budget: LedgerV2Budget)

/** 回执保存首次提交的完整快照。重放时不回查可能已被编辑或撤销的业务行。 */
internal object WriteReceipts {
    fun encode(result: TransactionWriteResult): String = JSONObject()
        .put("transaction", result.transaction.json())
        .put("entries", JSONArray().apply { result.entries.forEach { put(it.json()) } })
        .put("linkedFee", result.linkedFee?.json() ?: JSONObject.NULL)
        .put("linkedFeeEntry", result.linkedFeeEntry?.json() ?: JSONObject.NULL)
        .put("upsertedRule", result.upsertedRule?.json() ?: JSONObject.NULL)
        .toString()

    fun transaction(json: String): TransactionWriteResult = with(JSONObject(json)) {
        val entries = getJSONArray("entries")
        TransactionWriteResult(
            getJSONObject("transaction").transaction(),
            List(entries.length()) { entries.getJSONObject(it).entry() },
            optJSONObject("linkedFee")?.transaction(),
            optJSONObject("linkedFeeEntry")?.entry(),
            optJSONObject("upsertedRule")?.rule(),
        )
    }

    fun encode(result: TransferApplicationResult): String = with(result) {
        JSONObject().put("fromAccountId", fromAccountId).put("toAccountId", toAccountId ?: JSONObject.NULL)
            .put("requestedAmountCents", requestedAmountCents).put("appliedAt", appliedAt)
            .put("note", note).toString()
    }

    fun application(json: String): TransferApplicationResult = with(JSONObject(json)) {
        TransferApplicationResult(
            getString("fromAccountId"), nullableString("toAccountId"), getLong("requestedAmountCents"),
            getLong("appliedAt"), getString("note"),
        )
    }

    fun encode(result: AccountWriteResult): String = with(result.account) {
        val account = JSONObject().put("ledgerId", ledgerId).put("id", id).put("name", name)
            .put("iconName", iconName).put("colorValue", colorValue)
            .put("initialBalanceCents", initialBalanceCents).put("sortOrder", sortOrder)
            .put("isDefault", isDefault).put("archived", archived)
            .put("createdAt", createdAt).put("updatedAt", updatedAt)
        JSONObject().put("account", account).toString()
    }

    fun account(json: String): AccountWriteResult = with(JSONObject(json).getJSONObject("account")) {
        AccountWriteResult(
            LedgerV2Account(
                getString("ledgerId"), getString("id"), getString("name"), getString("iconName"),
                getInt("colorValue"), getLong("initialBalanceCents"), getInt("sortOrder"),
                getBoolean("isDefault"), getBoolean("archived"), getLong("createdAt"), getLong("updatedAt"),
            ),
        )
    }

    fun encode(result: BudgetWriteResult): String = with(result.budget) {
        val budget = JSONObject().put("ledgerId", ledgerId).put("id", id).put("yearMonth", yearMonth)
            .put("categoryId", categoryId).put("amountCents", amountCents).put("updatedAt", updatedAt)
        JSONObject().put("budget", budget).toString()
    }

    fun budget(json: String): BudgetWriteResult = with(JSONObject(json).getJSONObject("budget")) {
        BudgetWriteResult(
            LedgerV2Budget(
                getString("ledgerId"), getString("id"), getString("yearMonth"),
                getString("categoryId"), getLong("amountCents"), getLong("updatedAt"),
            ),
        )
    }

    fun encode(result: CategoryWriteResult): String = with(result.category) {
        val category = JSONObject().put("ledgerId", ledgerId).put("id", id).put("name", name)
            .put("type", type.code).put("iconName", iconName).put("colorValue", colorValue)
            .put("sortOrder", sortOrder).put("isDefault", isDefault).put("archived", archived)
            .put("createdAt", createdAt).put("updatedAt", updatedAt)
        JSONObject().put("category", category).toString()
    }

    fun category(json: String): CategoryWriteResult = with(JSONObject(json).getJSONObject("category")) {
        CategoryWriteResult(LedgerV2Category(
            getString("ledgerId"), getString("id"), getString("name"),
            CategoryType.fromCode(getString("type")) ?: throw LedgerValidationException("回执分类方向无效"),
            getString("iconName"), getInt("colorValue"), getInt("sortOrder"), getBoolean("isDefault"),
            getBoolean("archived"), getLong("createdAt"), getLong("updatedAt"),
        ))
    }

    fun encode(result: BudgetDeleteResult): String = with(result) {
        JSONObject().put("yearMonth", yearMonth).put("categoryId", categoryId).put("deleted", deleted).toString()
    }

    fun budgetDelete(json: String): BudgetDeleteResult = with(JSONObject(json)) {
        BudgetDeleteResult(getString("yearMonth"), getString("categoryId"), getBoolean("deleted"))
    }

    fun encode(result: PayeeRuleWriteResult): String = JSONObject().put("rule", result.rule.json()).toString()

    fun payeeRule(json: String) = PayeeRuleWriteResult(JSONObject(json).getJSONObject("rule").rule())

    fun encode(result: PayeeRuleDeleteResult): String = with(result) {
        JSONObject().put("ruleId", ruleId).put("deleted", deleted).toString()
    }

    fun ruleDelete(json: String): PayeeRuleDeleteResult = with(JSONObject(json)) {
        PayeeRuleDeleteResult(getString("ruleId"), getBoolean("deleted"))
    }

    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else getString(key)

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

    private fun LedgerV2AccountEntry.json() = JSONObject()
        .put("ledgerId", ledgerId).put("id", id).put("transactionId", transactionId).put("accountId", accountId)
        .put("role", role.code).put("deltaCents", deltaCents).put("entryAt", entryAt)
        .put("entryDate", entryDate).put("active", active).put("createdAt", createdAt)

    private fun JSONObject.entry() = LedgerV2AccountEntry(
        getString("ledgerId"), getString("id"), getString("transactionId"), getString("accountId"),
        EntryRole.fromCode(getString("role")) ?: throw LedgerValidationException("回执分录角色无效"),
        getLong("deltaCents"), getLong("entryAt"), getString("entryDate"), getBoolean("active"), getLong("createdAt"),
    )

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
}
