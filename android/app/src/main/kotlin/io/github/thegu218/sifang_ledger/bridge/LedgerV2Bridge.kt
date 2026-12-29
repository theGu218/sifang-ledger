package io.github.thegu218.sifang_ledger.bridge

import android.content.Context
import io.github.thegu218.sifang_ledger.AutoCapturePrefs
import io.github.thegu218.sifang_ledger.ledger.AccountBalanceItem
import io.github.thegu218.sifang_ledger.ledger.AccountOverview
import io.github.thegu218.sifang_ledger.ledger.AccountWriteResult
import io.github.thegu218.sifang_ledger.ledger.ArchiveAccountCommand
import io.github.thegu218.sifang_ledger.ledger.ArchiveCategoryCommand
import io.github.thegu218.sifang_ledger.ledger.AssignAccountCommand
import io.github.thegu218.sifang_ledger.ledger.BillImportEngine
import io.github.thegu218.sifang_ledger.ledger.BillPlatformKind
import io.github.thegu218.sifang_ledger.ledger.BudgetDeleteResult
import io.github.thegu218.sifang_ledger.ledger.BudgetWriteResult
import io.github.thegu218.sifang_ledger.ledger.CancelImportBatchResult
import io.github.thegu218.sifang_ledger.ledger.CategoryComparisonItem
import io.github.thegu218.sifang_ledger.ledger.CategoryExpenseSummary
import io.github.thegu218.sifang_ledger.ledger.CategoryWriteResult
import io.github.thegu218.sifang_ledger.ledger.ClassificationDecision
import io.github.thegu218.sifang_ledger.ledger.ClassificationRequest
import io.github.thegu218.sifang_ledger.ledger.ClueSourceKind
import io.github.thegu218.sifang_ledger.ledger.CompleteTransferCommand
import io.github.thegu218.sifang_ledger.ledger.ConfirmImportBatchCommand
import io.github.thegu218.sifang_ledger.ledger.CreateAccountCommand
import io.github.thegu218.sifang_ledger.ledger.CreateCategoryCommand
import io.github.thegu218.sifang_ledger.ledger.DailyExpenseSummary
import io.github.thegu218.sifang_ledger.ledger.DeleteBudgetCommand
import io.github.thegu218.sifang_ledger.ledger.DeletePayeeRuleCommand
import io.github.thegu218.sifang_ledger.ledger.EditTransactionCommand
import io.github.thegu218.sifang_ledger.ledger.ExpenseWithRefundsItem
import io.github.thegu218.sifang_ledger.ledger.FieldPatch
import io.github.thegu218.sifang_ledger.ledger.GroupPairingAssignment
import io.github.thegu218.sifang_ledger.ledger.GroupPairingResult
import io.github.thegu218.sifang_ledger.ledger.IgnoreReviewItemCommand
import io.github.thegu218.sifang_ledger.ledger.ImportCommitResult
import io.github.thegu218.sifang_ledger.ledger.ImportRowDrift
import io.github.thegu218.sifang_ledger.ledger.ImportRowOverride
import io.github.thegu218.sifang_ledger.ledger.IngestClueCommand
import io.github.thegu218.sifang_ledger.ledger.IngestionResult
import io.github.thegu218.sifang_ledger.ledger.InitiateTransferCommand
import io.github.thegu218.sifang_ledger.ledger.LedgerClassifier
import io.github.thegu218.sifang_ledger.ledger.LedgerIngestionEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerQueryEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerReviewEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerSnapshot
import io.github.thegu218.sifang_ledger.ledger.LedgerV2ReviewItem
import io.github.thegu218.sifang_ledger.ledger.LedgerV2SourceLink
import io.github.thegu218.sifang_ledger.ledger.LedgerWriteEngine
import io.github.thegu218.sifang_ledger.ledger.LinkedRefundInfo
import io.github.thegu218.sifang_ledger.ledger.MerchantComparisonItem
import io.github.thegu218.sifang_ledger.ledger.MerchantExpenseSummary
import io.github.thegu218.sifang_ledger.ledger.MonthToDateComparison
import io.github.thegu218.sifang_ledger.ledger.MonthlySummary
import io.github.thegu218.sifang_ledger.ledger.PayeeRuleDeleteResult
import io.github.thegu218.sifang_ledger.ledger.PayeeRuleUpsertDraft
import io.github.thegu218.sifang_ledger.ledger.PayeeRuleWriteResult
import io.github.thegu218.sifang_ledger.ledger.RawBillRowInput
import io.github.thegu218.sifang_ledger.ledger.RecordCompletedTransferCommand
import io.github.thegu218.sifang_ledger.ledger.RecordExpenseCommand
import io.github.thegu218.sifang_ledger.ledger.RecordIncomeCommand
import io.github.thegu218.sifang_ledger.ledger.RecordRefundCommand
import io.github.thegu218.sifang_ledger.ledger.RecordTransferFeeCommand
import io.github.thegu218.sifang_ledger.ledger.RefundInflowItem
import io.github.thegu218.sifang_ledger.ledger.ResolveAmbiguousClueCommand
import io.github.thegu218.sifang_ledger.ledger.ResolveAsSameCommand
import io.github.thegu218.sifang_ledger.ledger.ResolveAsSeparateCommand
import io.github.thegu218.sifang_ledger.ledger.ResolveGroupPairingCommand
import io.github.thegu218.sifang_ledger.ledger.ResolveMissingAccountCommand
import io.github.thegu218.sifang_ledger.ledger.ResolveVoidedReappearedCommand
import io.github.thegu218.sifang_ledger.ledger.ReturnTransferCommand
import io.github.thegu218.sifang_ledger.ledger.ReviewCluePayload
import io.github.thegu218.sifang_ledger.ledger.ReviewItemStatus
import io.github.thegu218.sifang_ledger.ledger.ReviewResolutionResult
import io.github.thegu218.sifang_ledger.ledger.SetAccountInitialBalanceCommand
import io.github.thegu218.sifang_ledger.ledger.SourceEventType
import io.github.thegu218.sifang_ledger.ledger.StageBillImportCommand
import io.github.thegu218.sifang_ledger.ledger.StagedImportBatchPreview
import io.github.thegu218.sifang_ledger.ledger.StagedImportRow
import io.github.thegu218.sifang_ledger.ledger.TransactionListItem
import io.github.thegu218.sifang_ledger.ledger.TransactionQueryFilter
import io.github.thegu218.sifang_ledger.ledger.TransactionQueryPage
import io.github.thegu218.sifang_ledger.ledger.TransactionWriteResult
import io.github.thegu218.sifang_ledger.ledger.TransferApplicationCommand
import io.github.thegu218.sifang_ledger.ledger.TransferApplicationResult
import io.github.thegu218.sifang_ledger.ledger.TransferFeeMode
import io.github.thegu218.sifang_ledger.ledger.TransferFeeSpec
import io.github.thegu218.sifang_ledger.ledger.UpdateAccountCommand
import io.github.thegu218.sifang_ledger.ledger.UpdateCategoryCommand
import io.github.thegu218.sifang_ledger.ledger.UpsertBudgetCommand
import io.github.thegu218.sifang_ledger.ledger.UpsertPayeeRuleCommand
import io.github.thegu218.sifang_ledger.ledger.VoidTransactionCommand
import io.github.thegu218.sifang_ledger.ledger.buildDailyExpenses
import io.github.thegu218.sifang_ledger.storage.ActiveLedgerState
import io.github.thegu218.sifang_ledger.storage.BackupDiagnostic
import io.github.thegu218.sifang_ledger.storage.BackupExportResult
import io.github.thegu218.sifang_ledger.storage.BackupLedgerOverview
import io.github.thegu218.sifang_ledger.storage.BackupPrecheckReport
import io.github.thegu218.sifang_ledger.storage.CapturePauseWindow
import io.github.thegu218.sifang_ledger.storage.CategoryType
import io.github.thegu218.sifang_ledger.storage.ConvertLegacyExpensePairToTransferCommand
import io.github.thegu218.sifang_ledger.storage.ConvertLegacyIncomeToRefundCommand
import io.github.thegu218.sifang_ledger.storage.FreeSpaceProvider
import io.github.thegu218.sifang_ledger.storage.GenerationMismatchException
import io.github.thegu218.sifang_ledger.storage.HistoricalCorrectionPreview
import io.github.thegu218.sifang_ledger.storage.HistoricalCorrectionResult
import io.github.thegu218.sifang_ledger.storage.IdempotencyConflictException
import io.github.thegu218.sifang_ledger.storage.LedgerBackupEngine
import io.github.thegu218.sifang_ledger.storage.LedgerStartupCoordinator
import io.github.thegu218.sifang_ledger.storage.LedgerV2Account
import io.github.thegu218.sifang_ledger.storage.LedgerV2AccountEntry
import io.github.thegu218.sifang_ledger.storage.LedgerV2Budget
import io.github.thegu218.sifang_ledger.storage.LedgerV2Category
import io.github.thegu218.sifang_ledger.storage.LedgerV2Constants
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2PayeeRule
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerV2WriteOutcome
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.LegacyAccountBalanceSummary
import io.github.thegu218.sifang_ledger.storage.LegacyMonthSummary
import io.github.thegu218.sifang_ledger.storage.LegacyV1MigrationEngine
import io.github.thegu218.sifang_ledger.storage.LegacyV1TableCounts
import io.github.thegu218.sifang_ledger.storage.MigrationDiagnostic
import io.github.thegu218.sifang_ledger.storage.MigrationPromotionResult
import io.github.thegu218.sifang_ledger.storage.MigrationSideSummary
import io.github.thegu218.sifang_ledger.storage.MigrationVerificationReport
import io.github.thegu218.sifang_ledger.storage.MonthlyNetDelta
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.PostSwitchRecoveryReport
import io.github.thegu218.sifang_ledger.storage.ReconciliationDiff
import io.github.thegu218.sifang_ledger.storage.RestoreCancelResult
import io.github.thegu218.sifang_ledger.storage.RestoreCommitResult
import io.github.thegu218.sifang_ledger.storage.RestoreStagingPreview
import io.github.thegu218.sifang_ledger.storage.RuleDirection
import io.github.thegu218.sifang_ledger.storage.SpaceCheckResult
import io.github.thegu218.sifang_ledger.storage.StagedUpgradeResult
import io.github.thegu218.sifang_ledger.storage.StartupDecision
import io.github.thegu218.sifang_ledger.storage.StartupEntryPoint
import io.github.thegu218.sifang_ledger.storage.StartupMode
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import io.github.thegu218.sifang_ledger.storage.UpgradeMarker
import io.github.thegu218.sifang_ledger.storage.VersionConflictException
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 桥接层结构化错误，供 MethodChannel 映射为稳定的 Dart 异常码。 */
class BridgeCallException(
    val code: String,
    override val message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Flutter MethodChannel 与 Kotlin v2 账务引擎之间的统一桥接调度器。
 *
 * 所有日常读写均先通过 [LedgerStartupCoordinator] 启动门禁校验；
 * 所有返回值均严格由 StandardMessageCodec 原生支持的基础类型、List 和 Map 组成。
 */
class LedgerV2Bridge(
    private val legacyDbFile: File,
    private val v2DbFile: File,
    private val markerFile: File,
    freeSpaceProvider: FreeSpaceProvider = FreeSpaceProvider { it.usableSpace },
    minOverheadBytes: Long = 16L * 1024L * 1024L,
    spaceMultiplier: Long = 4L,
) : Closeable {

    companion object {
        const val CHANNEL_NAME = "io.github.thegu218.sifang_ledger/ledger_v2"
        const val DEFAULT_MARKER_FILE_NAME = "ledger_upgrade_marker.json"

        const val ERROR_VALIDATION = "VALIDATION_ERROR"
        const val ERROR_GENERATION_MISMATCH = "GENERATION_MISMATCH"
        const val ERROR_IDEMPOTENCY_CONFLICT = "IDEMPOTENCY_CONFLICT"
        const val ERROR_VERSION_CONFLICT = "VERSION_CONFLICT"
        const val ERROR_STARTUP_GATE_BLOCKED = "STARTUP_GATE_BLOCKED"
        const val ERROR_UNKNOWN_METHOD = "UNKNOWN_METHOD"
        const val ERROR_INTERNAL = "INTERNAL_ERROR"

        fun defaultMarkerFile(context: Context): File =
            File(context.applicationContext.filesDir, DEFAULT_MARKER_FILE_NAME)

        fun forContext(context: Context): LedgerV2Bridge {
            val app = context.applicationContext
            return LedgerV2Bridge(
                legacyDbFile = File(AutoCapturePrefs.getDbPath(app)),
                v2DbFile = LedgerV2Database.defaultFile(app),
                markerFile = defaultMarkerFile(app),
            )
        }
    }

    private val coordinator = LedgerStartupCoordinator(
        legacyDbFile = legacyDbFile,
        v2DbFile = v2DbFile,
        markerFile = markerFile,
        freeSpaceProvider = freeSpaceProvider,
        minOverheadBytes = minOverheadBytes,
        spaceMultiplier = spaceMultiplier,
    )

    private val lock = ReentrantLock()
    private var cachedDb: LedgerV2Database? = null
    private val stagedUpgradeReports = LinkedHashMap<String, MigrationVerificationReport>()
    private val stagedRestorePreviews = LinkedHashMap<String, RestoreStagingPreview>()

    /** 统一同步调度入口；在 MainActivity 中须由独立单线程后台执行器调用。 */
    fun dispatch(method: String, rawArgs: Map<*, *>? = null): Any? = lock.withLock {
        try {
            val args = normalizeArgMap(rawArgs)
            dispatchLocked(method, args)
        } catch (e: BridgeCallException) {
            throw e
        } catch (e: GenerationMismatchException) {
            throw BridgeCallException(ERROR_GENERATION_MISMATCH, e.message ?: "账本切换代次已过期", e)
        } catch (e: IdempotencyConflictException) {
            throw BridgeCallException(ERROR_IDEMPOTENCY_CONFLICT, e.message ?: "操作编号已用于不同请求", e)
        } catch (e: VersionConflictException) {
            throw BridgeCallException(ERROR_VERSION_CONFLICT, e.message ?: "记录版本已变化，请刷新后重试", e)
        } catch (e: LedgerValidationException) {
            throw BridgeCallException(ERROR_VALIDATION, e.message ?: "参数或业务校验未通过", e)
        } catch (e: IllegalArgumentException) {
            throw BridgeCallException(ERROR_VALIDATION, e.message ?: "请求参数无效", e)
        } catch (e: Exception) {
            // 不把潜在包含交易文本的原始底层异常详情直接透传给上层或日志。
            throw BridgeCallException(ERROR_INTERNAL, "账本服务处理失败", e)
        }
    }

    override fun close() = lock.withLock {
        closeDatabaseLocked()
        stagedUpgradeReports.clear()
        stagedRestorePreviews.clear()
    }

    private fun closeDatabaseLocked() {
        cachedDb?.let { runCatching { it.close() } }
        cachedDb = null
    }

    private fun openOrReuseDatabaseLocked(): LedgerV2Database {
        cachedDb?.let { return it }
        return LedgerV2Database(v2DbFile).also { cachedDb = it }
    }

    private fun requireReadableDatabaseLocked(
        entryPoint: StartupEntryPoint = StartupEntryPoint.MAIN_UI,
    ): LedgerV2Database {
        val decision = coordinator.evaluateStartup(entryPoint)
        if (!decision.formalWriteAllowed || decision.activeLedgerState == null) {
            throw BridgeCallException(
                ERROR_STARTUP_GATE_BLOCKED,
                decision.unrecoveredScopeHint ?: decision.message,
            )
        }
        return openOrReuseDatabaseLocked()
    }

    private fun requireWritableDatabaseLocked(
        entryPoint: StartupEntryPoint,
        expectedGeneration: Long,
    ): LedgerV2Database {
        val decision = coordinator.evaluateStartup(entryPoint)
        if (!decision.formalWriteAllowed || decision.activeLedgerState == null) {
            throw BridgeCallException(
                ERROR_STARTUP_GATE_BLOCKED,
                decision.unrecoveredScopeHint ?: decision.message,
            )
        }
        coordinator.assertWriteAllowed(entryPoint, expectedGeneration)
        return openOrReuseDatabaseLocked()
    }

    private fun dispatchLocked(method: String, args: Map<String, Any?>): Any? = when (method) {
        // ---- 启动门禁、旧库升级与只读恢复 ----
        "evaluateStartup" -> handleEvaluateStartup(args)
        "checkUpgradeStorageSpace" -> coordinator.checkUpgradeStorageSpace().toMap()
        "stageLegacyUpgrade" -> handleStageLegacyUpgrade(args)
        "confirmLegacyUpgrade" -> handleConfirmLegacyUpgrade(args)
        "inspectPostSwitchRecovery" -> handleInspectPostSwitchRecovery()

        // ---- 只读查询 ----
        "queryCategories" -> withReadDb { db ->
            LedgerQueryEngine(db).queryCategories(
                includeArchived = optBool(args, "includeArchived") ?: false,
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "queryAccounts" -> withReadDb { db ->
            LedgerQueryEngine(db).queryAccounts(
                includeArchived = optBool(args, "includeArchived") ?: false,
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "queryBudgets" -> withReadDb { db ->
            LedgerQueryEngine(db).queryBudgets(
                yearMonth = reqString(args, "yearMonth"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "queryPayeeRules" -> withReadDb { db ->
            LedgerQueryEngine(db).queryPayeeRules(
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "queryAccountOverview" -> withReadDb { db ->
            LedgerQueryEngine(db).queryAccountOverview(
                asOfDate = reqString(args, "asOfDate"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { it.toMap() }
        }
        "queryMonthlySummary" -> withReadDb { db ->
            LedgerQueryEngine(db).queryMonthlySummary(
                yearMonth = reqString(args, "yearMonth"),
                refundAsOfDate = optString(args, "refundAsOfDate"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { it.toMapWithDailyExpenses() }
        }
        "queryMonthToDateComparison" -> withReadDb { db ->
            val asOfDate = reqString(args, "asOfDate")
            val refundAsOfDate = if (args.containsKey("refundAsOfDate")) {
                optString(args, "refundAsOfDate")
            } else {
                asOfDate
            }
            LedgerQueryEngine(db).queryMonthToDateComparison(
                asOfDate = asOfDate,
                refundAsOfDate = refundAsOfDate,
                ledgerId = optString(args, "ledgerId"),
            ).toMap { it.toMap() }
        }
        "queryTransactions" -> withReadDb { db ->
            LedgerQueryEngine(db).queryTransactions(
                filter = parseTransactionFilter(args),
                refundAsOfDate = optString(args, "refundAsOfDate"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { it.toMap() }
        }
        "queryExpenseDetailsByIds" -> withReadDb { db ->
            LedgerQueryEngine(db).queryExpenseDetailsByIds(
                txIds = reqStringList(args, "txIds"),
                refundAsOfDate = optString(args, "refundAsOfDate"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "classifyPreview" -> withReadDb { db ->
            LedgerClassifier.classifyInLedger(
                database = db,
                request = ClassificationRequest(
                    direction = reqEnum(args, "direction", RuleDirection::fromCode),
                    payee = optString(args, "payee").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    platform = optString(args, "platform").orEmpty(),
                    billCategoryHint = optString(args, "billCategoryHint").orEmpty(),
                    manualCategoryId = optString(args, "manualCategoryId"),
                ),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { it.toMap() }
        }
        "listReviewItems" -> withReadDb { db ->
            val status = if (args.containsKey("status")) {
                optEnum(args, "status", ReviewItemStatus::fromCode)
            } else {
                ReviewItemStatus.OPEN
            }
            LedgerReviewEngine(db).listReviewItems(
                status = status,
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "listSourceLinksForTransaction" -> withReadDb { db ->
            LedgerReviewEngine(db).listSourceLinksForTransaction(
                transactionId = reqString(args, "transactionId"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { list -> list.map { it.toMap() } }
        }
        "getStagedBatchPreview" -> withReadDb { db ->
            BillImportEngine(db).getStagedBatchPreview(
                batchId = reqString(args, "batchId"),
                ledgerId = optString(args, "ledgerId"),
            ).toMap { it?.toMap() }
        }

        // ---- 幂等记账、编辑、撤销与管理 CRUD ----
        "recordExpense" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).recordExpense(
                ctx,
                RecordExpenseCommand(
                    amountCents = reqLong(args, "amountCents"),
                    accountId = optString(args, "accountId"),
                    categoryId = optString(args, "categoryId"),
                    occurredAt = reqLong(args, "occurredAt"),
                    occurredTimeEstimated = optBool(args, "occurredTimeEstimated") ?: false,
                    bizDate = optString(args, "bizDate"),
                    recordedAt = optLong(args, "recordedAt"),
                    platform = optString(args, "platform").orEmpty(),
                    channel = optString(args, "channel").orEmpty(),
                    payee = optString(args, "payee").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    source = optString(args, "source") ?: "manual",
                    manualOverrides = optString(args, "manualOverrides").orEmpty(),
                    txId = optString(args, "txId"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "recordIncome" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).recordIncome(
                ctx,
                RecordIncomeCommand(
                    amountCents = reqLong(args, "amountCents"),
                    accountId = reqString(args, "accountId"),
                    categoryId = optString(args, "categoryId"),
                    occurredAt = reqLong(args, "occurredAt"),
                    occurredTimeEstimated = optBool(args, "occurredTimeEstimated") ?: false,
                    bizDate = optString(args, "bizDate"),
                    recordedAt = optLong(args, "recordedAt"),
                    platform = optString(args, "platform").orEmpty(),
                    channel = optString(args, "channel").orEmpty(),
                    payee = optString(args, "payee").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    source = optString(args, "source") ?: "manual",
                    manualOverrides = optString(args, "manualOverrides").orEmpty(),
                    txId = optString(args, "txId"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "assignAccountToPendingExpense" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).assignAccountToPendingExpense(
                ctx,
                AssignAccountCommand(
                    transactionId = reqString(args, "transactionId"),
                    expectedRecordVersion = reqLong(args, "expectedRecordVersion"),
                    accountId = reqString(args, "accountId"),
                    entryAt = optLong(args, "entryAt"),
                    entryDate = optString(args, "entryDate"),
                ),
            ).toMap { it.toMap() }
        }
        "recordTransferApplication" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).recordTransferApplication(
                ctx,
                TransferApplicationCommand(
                    fromAccountId = reqString(args, "fromAccountId"),
                    toAccountId = optString(args, "toAccountId"),
                    requestedAmountCents = reqLong(args, "requestedAmountCents"),
                    appliedAt = reqLong(args, "appliedAt"),
                    note = optString(args, "note").orEmpty(),
                ),
            ).toMap { it.toMap() }
        }
        "initiateTransfer" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).initiateTransfer(
                ctx,
                InitiateTransferCommand(
                    fromAccountId = reqString(args, "fromAccountId"),
                    amountCents = reqLong(args, "amountCents"),
                    occurredAt = reqLong(args, "occurredAt"),
                    occurredTimeEstimated = optBool(args, "occurredTimeEstimated") ?: false,
                    bizDate = optString(args, "bizDate"),
                    recordedAt = optLong(args, "recordedAt"),
                    platform = optString(args, "platform").orEmpty(),
                    channel = optString(args, "channel").orEmpty(),
                    payee = optString(args, "payee").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    source = optString(args, "source") ?: "manual",
                    txId = optString(args, "txId"),
                    feeSpec = optMap(args, "feeSpec")?.let(::parseTransferFeeSpec),
                ),
            ).toMap { it.toMap() }
        }
        "completeTransfer" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).completeTransfer(
                ctx,
                CompleteTransferCommand(
                    transferTxId = reqString(args, "transferTxId"),
                    expectedRecordVersion = reqLong(args, "expectedRecordVersion"),
                    toAccountId = reqString(args, "toAccountId"),
                    arrivedAt = reqLong(args, "arrivedAt"),
                    arrivalDate = optString(args, "arrivalDate"),
                ),
            ).toMap { it.toMap() }
        }
        "returnTransfer" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).returnTransfer(
                ctx,
                ReturnTransferCommand(
                    transferTxId = reqString(args, "transferTxId"),
                    expectedRecordVersion = reqLong(args, "expectedRecordVersion"),
                    returnedAt = reqLong(args, "returnedAt"),
                    returnDate = optString(args, "returnDate"),
                ),
            ).toMap { it.toMap() }
        }
        "recordCompletedTransfer" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).recordCompletedTransfer(
                ctx,
                RecordCompletedTransferCommand(
                    fromAccountId = reqString(args, "fromAccountId"),
                    toAccountId = reqString(args, "toAccountId"),
                    amountCents = reqLong(args, "amountCents"),
                    occurredAt = reqLong(args, "occurredAt"),
                    arrivedAt = optLong(args, "arrivedAt"),
                    arrivalDate = optString(args, "arrivalDate"),
                    occurredTimeEstimated = optBool(args, "occurredTimeEstimated") ?: false,
                    bizDate = optString(args, "bizDate"),
                    recordedAt = optLong(args, "recordedAt"),
                    platform = optString(args, "platform").orEmpty(),
                    channel = optString(args, "channel").orEmpty(),
                    payee = optString(args, "payee").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    source = optString(args, "source") ?: "manual",
                    txId = optString(args, "txId"),
                    feeSpec = optMap(args, "feeSpec")?.let(::parseTransferFeeSpec),
                ),
            ).toMap { it.toMap() }
        }
        "recordTransferFee" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).recordTransferFee(
                ctx,
                RecordTransferFeeCommand(
                    transferTxId = reqString(args, "transferTxId"),
                    accountId = reqString(args, "accountId"),
                    feeCents = reqLong(args, "feeCents"),
                    occurredAt = reqLong(args, "occurredAt"),
                    bizDate = optString(args, "bizDate"),
                    categoryId = optString(args, "categoryId"),
                    note = optString(args, "note").orEmpty(),
                    source = optString(args, "source") ?: "manual",
                    txId = optString(args, "txId"),
                ),
            ).toMap { it.toMap() }
        }
        "recordRefund" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).recordRefund(
                ctx,
                RecordRefundCommand(
                    originalTxId = reqString(args, "originalTxId"),
                    amountCents = reqLong(args, "amountCents"),
                    accountId = reqString(args, "accountId"),
                    refundedAt = reqLong(args, "refundedAt"),
                    refundEntryDate = optString(args, "refundEntryDate"),
                    recordedAt = optLong(args, "recordedAt"),
                    platform = optString(args, "platform").orEmpty(),
                    channel = optString(args, "channel").orEmpty(),
                    payee = optString(args, "payee").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    source = optString(args, "source") ?: "manual",
                    txId = optString(args, "txId"),
                ),
            ).toMap { it.toMap() }
        }
        "editTransaction" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).editTransaction(
                ctx,
                EditTransactionCommand(
                    transactionId = reqString(args, "transactionId"),
                    expectedRecordVersion = reqLong(args, "expectedRecordVersion"),
                    amountCents = patchLong(args, "amountCents"),
                    accountId = patchString(args, "accountId"),
                    occurredAt = patchLong(args, "occurredAt"),
                    occurredTimeEstimated = patchBool(args, "occurredTimeEstimated"),
                    bizDate = patchString(args, "bizDate"),
                    categoryId = patchNullableString(args, "categoryId"),
                    platform = patchString(args, "platform"),
                    channel = patchString(args, "channel"),
                    payee = patchString(args, "payee"),
                    note = patchString(args, "note"),
                    manualOverrides = patchString(args, "manualOverrides"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "voidTransaction" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).voidTransaction(
                ctx,
                VoidTransactionCommand(
                    transactionId = reqString(args, "transactionId"),
                    expectedRecordVersion = reqLong(args, "expectedRecordVersion"),
                    voidLinkedFees = optBool(args, "voidLinkedFees") ?: false,
                ),
            ).toMap { it.toMap() }
        }
        "createAccount" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).createAccount(
                ctx,
                CreateAccountCommand(
                    name = reqString(args, "name"),
                    iconName = optString(args, "iconName") ?: "wallet",
                    colorValue = optInt(args, "colorValue") ?: 0xFF2E7D6B.toInt(),
                    initialBalanceCents = optLong(args, "initialBalanceCents") ?: 0L,
                    sortOrder = optInt(args, "sortOrder") ?: 0,
                    accountId = optString(args, "accountId"),
                ),
            ).toMap { it.toMap() }
        }
        "updateAccount" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).updateAccount(
                ctx,
                UpdateAccountCommand(
                    accountId = reqString(args, "accountId"),
                    name = reqString(args, "name"),
                    iconName = reqString(args, "iconName"),
                    colorValue = reqInt(args, "colorValue"),
                    initialBalanceCents = reqLong(args, "initialBalanceCents"),
                    sortOrder = reqInt(args, "sortOrder"),
                ),
            ).toMap { it.toMap() }
        }
        "archiveAccount" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).archiveAccount(
                ctx,
                ArchiveAccountCommand(
                    accountId = reqString(args, "accountId"),
                    archived = optBool(args, "archived") ?: true,
                ),
            ).toMap { it.toMap() }
        }
        "setAccountInitialBalance" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).setAccountInitialBalance(
                ctx,
                SetAccountInitialBalanceCommand(
                    accountId = reqString(args, "accountId"),
                    initialBalanceCents = reqLong(args, "initialBalanceCents"),
                ),
            ).toMap { it.toMap() }
        }
        "createCategory" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).createCategory(
                ctx,
                CreateCategoryCommand(
                    name = reqString(args, "name"),
                    type = reqEnum(args, "type", CategoryType::fromCode),
                    iconName = optString(args, "iconName") ?: "category",
                    colorValue = optInt(args, "colorValue") ?: 0xFF2E7D6B.toInt(),
                    sortOrder = optInt(args, "sortOrder") ?: 0,
                    categoryId = optString(args, "categoryId"),
                ),
            ).toMap { it.toMap() }
        }
        "updateCategory" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).updateCategory(
                ctx,
                UpdateCategoryCommand(
                    categoryId = reqString(args, "categoryId"),
                    name = reqString(args, "name"),
                    iconName = reqString(args, "iconName"),
                    colorValue = reqInt(args, "colorValue"),
                    sortOrder = reqInt(args, "sortOrder"),
                ),
            ).toMap { it.toMap() }
        }
        "archiveCategory" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).archiveCategory(
                ctx,
                ArchiveCategoryCommand(
                    categoryId = reqString(args, "categoryId"),
                    archived = optBool(args, "archived") ?: true,
                ),
            ).toMap { it.toMap() }
        }
        "upsertBudget" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).upsertBudget(
                ctx,
                UpsertBudgetCommand(
                    yearMonth = reqString(args, "yearMonth"),
                    categoryId = reqString(args, "categoryId"),
                    amountCents = reqLong(args, "amountCents"),
                    budgetId = optString(args, "budgetId"),
                ),
            ).toMap { it.toMap() }
        }
        "deleteBudget" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).deleteBudget(
                ctx,
                DeleteBudgetCommand(
                    yearMonth = reqString(args, "yearMonth"),
                    categoryId = reqString(args, "categoryId"),
                ),
            ).toMap { it.toMap() }
        }
        "upsertPayeeRule" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).upsertPayeeRule(
                ctx,
                UpsertPayeeRuleCommand(
                    direction = reqEnum(args, "direction", RuleDirection::fromCode),
                    payeeKeyword = reqString(args, "payeeKeyword"),
                    categoryId = reqString(args, "categoryId"),
                    defaultNote = optString(args, "defaultNote").orEmpty(),
                    preserveExistingDefaultNote = optBool(args, "preserveExistingDefaultNote") ?: false,
                    ruleId = optString(args, "ruleId"),
                ),
            ).toMap { it.toMap() }
        }
        "deletePayeeRule" -> withWriteDb(method, args) { db, ctx ->
            LedgerWriteEngine(db).deletePayeeRule(
                ctx,
                DeletePayeeRuleCommand(ruleId = reqString(args, "ruleId")),
            ).toMap { it.toMap() }
        }

        // ---- 统一摄入、待核对状态机与账单分批预演导入 ----
        "ingestClue" -> withWriteDb(method, args) { db, ctx ->
            LedgerIngestionEngine(db).ingestClue(
                ctx,
                IngestClueCommand(
                    sourceKind = reqEnum(args, "sourceKind", ClueSourceKind::fromCode),
                    eventType = optEnum(args, "eventType", SourceEventType::fromCode) ?: SourceEventType.PAYMENT,
                    txKind = optEnum(args, "txKind", TxKind::fromCode),
                    amountCents = optLong(args, "amountCents"),
                    occurredAt = optLong(args, "occurredAt"),
                    occurredTimeEstimated = optBool(args, "occurredTimeEstimated") ?: false,
                    bizDate = optString(args, "bizDate"),
                    recordedAt = optLong(args, "recordedAt"),
                    platform = optString(args, "platform").orEmpty(),
                    platformAccountScope = optString(args, "platformAccountScope").orEmpty(),
                    channel = optString(args, "channel").orEmpty(),
                    payee = optString(args, "payee").orEmpty(),
                    accountId = optString(args, "accountId"),
                    manualCategoryId = optString(args, "manualCategoryId"),
                    billCategoryHint = optString(args, "billCategoryHint").orEmpty(),
                    note = optString(args, "note").orEmpty(),
                    externalBusinessId = optString(args, "externalBusinessId").orEmpty(),
                    relatedBusinessId = optString(args, "relatedBusinessId").orEmpty(),
                    relatedTxId = optString(args, "relatedTxId"),
                    fileFingerprint = optString(args, "fileFingerprint").orEmpty(),
                    rowIndex = optInt(args, "rowIndex"),
                    rawStatus = optString(args, "rawStatus").orEmpty(),
                    txId = optString(args, "txId"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "resolveAsSame" -> withWriteDb(method, args) { db, ctx ->
            LedgerReviewEngine(db).resolveAsSame(
                ctx,
                ResolveAsSameCommand(
                    reviewItemId = reqString(args, "reviewItemId"),
                    expectedReviewVersion = reqLong(args, "expectedReviewVersion"),
                    targetTxId = reqString(args, "targetTxId"),
                    expectedTargetTxVersion = reqLong(args, "expectedTargetTxVersion"),
                    assignAccountId = optString(args, "assignAccountId"),
                    entryAt = optLong(args, "entryAt"),
                    entryDate = optString(args, "entryDate"),
                    chosenCategoryId = patchNullableString(args, "chosenCategoryId"),
                    chosenPayee = patchString(args, "chosenPayee"),
                    chosenNote = patchString(args, "chosenNote"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "resolveAsSeparate" -> withWriteDb(method, args) { db, ctx ->
            LedgerReviewEngine(db).resolveAsSeparate(
                ctx,
                ResolveAsSeparateCommand(
                    reviewItemId = reqString(args, "reviewItemId"),
                    expectedReviewVersion = reqLong(args, "expectedReviewVersion"),
                    accountId = optString(args, "accountId"),
                    categoryId = optString(args, "categoryId"),
                    occurredAt = optLong(args, "occurredAt"),
                    bizDate = optString(args, "bizDate"),
                    payee = optString(args, "payee"),
                    note = optString(args, "note"),
                    txId = optString(args, "txId"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "resolveGroupPairing" -> withWriteDb(method, args) { db, ctx ->
            val rawAssignments = reqList(args, "assignments")
            val assignments = rawAssignments.map { item ->
                val map = requireMapItem(item, "assignments")
                GroupPairingAssignment(
                    reviewItemId = reqString(map, "reviewItemId"),
                    expectedReviewVersion = reqLong(map, "expectedReviewVersion"),
                    matchedExistingTxId = optString(map, "matchedExistingTxId"),
                    expectedExistingTxVersion = optLong(map, "expectedExistingTxVersion"),
                    accountIdForNewOrAssign = optString(map, "accountIdForNewOrAssign"),
                    categoryId = optString(map, "categoryId"),
                    newTxId = optString(map, "newTxId"),
                )
            }
            LedgerReviewEngine(db).resolveGroupPairing(
                ctx,
                ResolveGroupPairingCommand(assignments),
            ).toMap { it.toMap() }
        }
        "resolveMissingAccount" -> withWriteDb(method, args) { db, ctx ->
            LedgerReviewEngine(db).resolveMissingAccount(
                ctx,
                ResolveMissingAccountCommand(
                    reviewItemId = reqString(args, "reviewItemId"),
                    expectedReviewVersion = reqLong(args, "expectedReviewVersion"),
                    expectedTxVersion = reqLong(args, "expectedTxVersion"),
                    accountId = reqString(args, "accountId"),
                    entryAt = optLong(args, "entryAt"),
                    entryDate = optString(args, "entryDate"),
                ),
            ).toMap { it.toMap() }
        }
        "resolveAmbiguousClue" -> withWriteDb(method, args) { db, ctx ->
            LedgerReviewEngine(db).resolveAmbiguousClue(
                ctx,
                ResolveAmbiguousClueCommand(
                    reviewItemId = reqString(args, "reviewItemId"),
                    expectedReviewVersion = reqLong(args, "expectedReviewVersion"),
                    txKind = reqEnum(args, "txKind", TxKind::fromCode),
                    amountCents = reqLong(args, "amountCents"),
                    accountId = optString(args, "accountId"),
                    occurredAt = reqLong(args, "occurredAt"),
                    bizDate = optString(args, "bizDate"),
                    categoryId = optString(args, "categoryId"),
                    payee = optString(args, "payee"),
                    note = optString(args, "note"),
                    relatedTxId = optString(args, "relatedTxId"),
                    txId = optString(args, "txId"),
                    rememberRule = optMap(args, "rememberRule")?.let(::parsePayeeRuleDraft),
                ),
            ).toMap { it.toMap() }
        }
        "ignoreReviewItem" -> withWriteDb(method, args) { db, ctx ->
            LedgerReviewEngine(db).ignoreReviewItem(
                ctx,
                IgnoreReviewItemCommand(
                    reviewItemId = reqString(args, "reviewItemId"),
                    expectedReviewVersion = reqLong(args, "expectedReviewVersion"),
                    recordIgnoredSourceLink = optBool(args, "recordIgnoredSourceLink") ?: true,
                ),
            ).toMap { it.toMap() }
        }
        "resolveVoidedReappeared" -> withWriteDb(method, args) { db, ctx ->
            LedgerReviewEngine(db).resolveVoidedReappeared(
                ctx,
                ResolveVoidedReappearedCommand(
                    reviewItemId = reqString(args, "reviewItemId"),
                    expectedReviewVersion = reqLong(args, "expectedReviewVersion"),
                    repostAsNewTransaction = reqBool(args, "repostAsNewTransaction"),
                    accountId = optString(args, "accountId"),
                    categoryId = optString(args, "categoryId"),
                    newTxId = optString(args, "newTxId"),
                ),
            ).toMap { it.toMap() }
        }
        "stageAndPreviewImport" -> withWriteDb(method, args) { db, ctx ->
            val rawRows = reqList(args, "rows").map { item ->
                val map = requireMapItem(item, "rows")
                RawBillRowInput(
                    rowIndex = reqInt(map, "rowIndex"),
                    rawTime = optString(map, "rawTime").orEmpty(),
                    occurredAtMs = optLong(map, "occurredAtMs"),
                    rawDirection = optString(map, "rawDirection").orEmpty(),
                    rawAmount = optString(map, "rawAmount").orEmpty(),
                    amountCents = optLong(map, "amountCents"),
                    rawPayee = optString(map, "rawPayee").orEmpty(),
                    rawProduct = optString(map, "rawProduct").orEmpty(),
                    rawCategoryHint = optString(map, "rawCategoryHint").orEmpty(),
                    rawStatus = optString(map, "rawStatus").orEmpty(),
                    rawPaymentMethod = optString(map, "rawPaymentMethod").orEmpty(),
                    rawOrderId = optString(map, "rawOrderId").orEmpty(),
                    rawMerchantOrderId = optString(map, "rawMerchantOrderId").orEmpty(),
                    rawRemark = optString(map, "rawRemark").orEmpty(),
                    relatedOrderId = optString(map, "relatedOrderId").orEmpty(),
                    feeAmountCents = optLong(map, "feeAmountCents"),
                    platformAccountScope = optString(map, "platformAccountScope").orEmpty(),
                )
            }
            BillImportEngine(db).stageAndPreviewImport(
                ctx,
                StageBillImportCommand(
                    platform = reqEnum(args, "platform", BillPlatformKind::fromCode),
                    fileName = reqString(args, "fileName"),
                    fileFingerprint = reqString(args, "fileFingerprint"),
                    rows = rawRows,
                    batchId = optString(args, "batchId"),
                    platformAccountScope = optString(args, "platformAccountScope").orEmpty(),
                ),
            ).toMap { it.toMap() }
        }
        "confirmImportBatch" -> withWriteDb(method, args) { db, ctx ->
            val overrides = optList(args, "overrides").orEmpty().map { item ->
                val map = requireMapItem(item, "overrides")
                ImportRowOverride(
                    rowIndex = reqInt(map, "rowIndex"),
                    selected = optBool(map, "selected"),
                    categoryId = patchNullableString(map, "categoryId"),
                    accountId = patchNullableString(map, "accountId"),
                    note = patchString(map, "note"),
                    rememberRule = optBool(map, "rememberRule") ?: false,
                )
            }
            BillImportEngine(db).confirmImportBatch(
                ctx,
                ConfirmImportBatchCommand(
                    batchId = reqString(args, "batchId"),
                    expectedPreviewRevision = reqLong(args, "expectedPreviewRevision"),
                    overrides = overrides,
                    allowCommitWhenUnrelatedRevisionChanged =
                        optBool(args, "allowCommitWhenUnrelatedRevisionChanged") ?: true,
                ),
            ).toMap { it.toMap() }
        }
        "cancelImportBatch" -> withWriteDb(method, args) { db, ctx ->
            BillImportEngine(db).cancelImportBatch(ctx, reqString(args, "batchId")).toMap { it.toMap() }
        }

        // ---- 历史主动纠错 ----
        "previewConvertLegacyIncomeToRefund" -> withReadDb { db ->
            LegacyV1MigrationEngine(db).previewConvertLegacyIncomeToRefund(
                ConvertLegacyIncomeToRefundCommand(
                    legacyIncomeTxId = reqString(args, "legacyIncomeTxId"),
                    expectedLegacyIncomeVersion = reqLong(args, "expectedLegacyIncomeVersion"),
                    originalExpenseTxId = reqString(args, "originalExpenseTxId"),
                    newRefundTxId = optString(args, "newRefundTxId"),
                ),
                ledgerId = optString(args, "ledgerId"),
            ).toMap()
        }
        "applyConvertLegacyIncomeToRefund" -> withWriteDb(method, args) { db, ctx ->
            LegacyV1MigrationEngine(db).applyConvertLegacyIncomeToRefund(
                ctx,
                ConvertLegacyIncomeToRefundCommand(
                    legacyIncomeTxId = reqString(args, "legacyIncomeTxId"),
                    expectedLegacyIncomeVersion = reqLong(args, "expectedLegacyIncomeVersion"),
                    originalExpenseTxId = reqString(args, "originalExpenseTxId"),
                    newRefundTxId = optString(args, "newRefundTxId"),
                ),
            ).toMap { it.toMap() }
        }
        "previewConvertLegacyExpensePairToTransfer" -> withReadDb { db ->
            LegacyV1MigrationEngine(db).previewConvertLegacyExpensePairToTransfer(
                ConvertLegacyExpensePairToTransferCommand(
                    outgoingExpenseTxId = reqString(args, "outgoingExpenseTxId"),
                    expectedOutgoingVersion = reqLong(args, "expectedOutgoingVersion"),
                    incomingIncomeTxId = optString(args, "incomingIncomeTxId"),
                    expectedIncomingVersion = optLong(args, "expectedIncomingVersion"),
                    toAccountId = reqString(args, "toAccountId"),
                    feeCents = optLong(args, "feeCents") ?: 0L,
                    newTransferTxId = optString(args, "newTransferTxId"),
                ),
                ledgerId = optString(args, "ledgerId"),
            ).toMap()
        }
        "applyConvertLegacyExpensePairToTransfer" -> withWriteDb(method, args) { db, ctx ->
            LegacyV1MigrationEngine(db).applyConvertLegacyExpensePairToTransfer(
                ctx,
                ConvertLegacyExpensePairToTransferCommand(
                    outgoingExpenseTxId = reqString(args, "outgoingExpenseTxId"),
                    expectedOutgoingVersion = reqLong(args, "expectedOutgoingVersion"),
                    incomingIncomeTxId = optString(args, "incomingIncomeTxId"),
                    expectedIncomingVersion = optLong(args, "expectedIncomingVersion"),
                    toAccountId = reqString(args, "toAccountId"),
                    feeCents = optLong(args, "feeCents") ?: 0L,
                    newTransferTxId = optString(args, "newTransferTxId"),
                ),
            ).toMap { it.toMap() }
        }

        // ---- 备份导出、预检与隔离恢复 ----
        "exportActiveLedgerJson" -> withReadDb { db ->
            LedgerBackupEngine(db).exportActiveLedgerJson(
                ledgerId = optString(args, "ledgerId"),
            ).toMap()
        }
        "precheckBackupJson" -> {
            // 纯内存校验，不要求先有打开的活跃账本。
            val db = cachedDb
            if (db != null) {
                LedgerBackupEngine(db).precheckBackupJson(
                    jsonText = reqString(args, "jsonText"),
                    defaultTimezoneId = optString(args, "defaultTimezoneId") ?: LedgerV2Constants.DEFAULT_TIMEZONE_ID,
                ).toMap()
            } else {
                // 避免在恢复阻断或升级暂停状态下触碰 v2DbFile，按需用只读上下文或已有库处理。
                precheckBackupWithoutOpeningV2(
                    jsonText = reqString(args, "jsonText"),
                    defaultTimezoneId = optString(args, "defaultTimezoneId") ?: LedgerV2Constants.DEFAULT_TIMEZONE_ID,
                ).toMap()
            }
        }
        "stageRestorePreview" -> withReadDb { db ->
            val candidateLedgerId = optString(args, "candidateLedgerId")
                ?.takeIf { it.isNotBlank() }
                ?: "restore_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val preview = LedgerBackupEngine(db).stageRestorePreview(
                jsonText = reqString(args, "jsonText"),
                candidateLedgerId = candidateLedgerId,
                defaultTimezoneId = optString(args, "defaultTimezoneId") ?: LedgerV2Constants.DEFAULT_TIMEZONE_ID,
            )
            stagedRestorePreviews[preview.candidateLedgerId] = preview
            preview.toMap()
        }
        "commitRestore" -> withReadDb { db ->
            val candidateId = reqString(args, "candidateLedgerId")
            val preview = stagedRestorePreviews[candidateId]
                ?: throw LedgerValidationException("找不到对应的恢复预览，请重新预检并预览")
            val commit = LedgerBackupEngine(db).commitRestore(preview)
            stagedRestorePreviews.remove(candidateId)
            // 先关闭当前连接触发 WAL checkpoint，再立即同步升级标记。
            closeDatabaseLocked()
            coordinator.evaluateStartup(StartupEntryPoint.MAIN_UI)
            commit.toMap()
        }
        "cancelRestore" -> withReadDb { db ->
            val candidateId = reqString(args, "candidateLedgerId")
            stagedRestorePreviews.remove(candidateId)
            LedgerBackupEngine(db).cancelRestore(candidateId).toMap()
        }

        else -> throw BridgeCallException(ERROR_UNKNOWN_METHOD, "不支持的账本方法：$method")
    }

    private fun handleEvaluateStartup(args: Map<String, Any?>): Map<String, Any?> {
        val entryPoint = optEnum(args, "entryPoint") { code ->
            StartupEntryPoint.entries.firstOrNull { it.code == code }
        } ?: StartupEntryPoint.MAIN_UI
        val defaultLedgerId = optString(args, "defaultLedgerId") ?: "main_v2"
        val timezoneId = optString(args, "timezoneId") ?: LedgerV2Constants.DEFAULT_TIMEZONE_ID
        val decision = coordinator.evaluateStartup(entryPoint, defaultLedgerId, timezoneId)
        var currentRevision: Long? = null
        var activeTimezoneId: String? = null
        if (decision.formalWriteAllowed && decision.activeLedgerState != null) {
            val db = openOrReuseDatabaseLocked()
            db.readSnapshot { _, meta, _ ->
                currentRevision = meta.revision
                activeTimezoneId = meta.timezoneId
            }
        } else {
            closeDatabaseLocked()
        }
        return decision.toMap(currentRevision, activeTimezoneId)
    }

    private fun handleStageLegacyUpgrade(args: Map<String, Any?>): Map<String, Any?> {
        closeDatabaseLocked()
        stagedUpgradeReports.clear()
        val candidateLedgerId = optString(args, "candidateLedgerId")
            ?.takeIf { it.isNotBlank() }
            ?: "migrated_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val timezoneId = optString(args, "timezoneId") ?: LedgerV2Constants.DEFAULT_TIMEZONE_ID
        val result = coordinator.stageLegacyUpgrade(candidateLedgerId, timezoneId)
        if (result.succeeded && result.verificationReport != null) {
            stagedUpgradeReports[candidateLedgerId] = result.verificationReport
        }
        return result.toMap()
    }

    private fun handleConfirmLegacyUpgrade(args: Map<String, Any?>): Map<String, Any?> {
        val candidateLedgerId = reqString(args, "candidateLedgerId")
        val report = stagedUpgradeReports[candidateLedgerId]
            ?: throw LedgerValidationException("找不到对应的升级核对报告，请重新预演核对")
        closeDatabaseLocked()
        val promotion = coordinator.confirmLegacyUpgrade(report)
        stagedUpgradeReports.remove(candidateLedgerId)
        return promotion.toMap()
    }

    private fun handleInspectPostSwitchRecovery(): Map<String, Any?> {
        closeDatabaseLocked()
        return coordinator.inspectPostSwitchRecovery().toMap()
    }

    private fun precheckBackupWithoutOpeningV2(jsonText: String, defaultTimezoneId: String): BackupPrecheckReport {
        val dir = requireNotNull(markerFile.absoluteFile.parentFile)
        if (!dir.exists()) dir.mkdirs()
        val tempFile = File.createTempFile("sifang_precheck_", ".db", dir)
        return try {
            LedgerV2Database(tempFile).use { tempDb ->
                LedgerBackupEngine(tempDb).precheckBackupJson(jsonText, defaultTimezoneId)
            }
        } finally {
            runCatching { tempFile.delete() }
            runCatching { File("${tempFile.path}-wal").delete() }
            runCatching { File("${tempFile.path}-shm").delete() }
        }
    }

    private fun <T> withReadDb(block: (LedgerV2Database) -> T): T {
        val db = requireReadableDatabaseLocked()
        return block(db)
    }

    private fun <T> withWriteDb(
        method: String,
        args: Map<String, Any?>,
        block: (LedgerV2Database, OperationContext) -> T,
    ): T {
        val ctx = parseOperationContext(method, args)
        val entryPoint = optEnum(args, "entryPoint") { code ->
            StartupEntryPoint.entries.firstOrNull { it.code == code }
        } ?: StartupEntryPoint.MAIN_UI
        val db = requireWritableDatabaseLocked(entryPoint, ctx.expectedGeneration)
        return block(db, ctx)
    }

    // ---- 参数解析辅助 ----

    private fun normalizeArgMap(rawArgs: Map<*, *>?): Map<String, Any?> {
        if (rawArgs == null) return emptyMap()
        val map = LinkedHashMap<String, Any?>(rawArgs.size)
        for ((key, value) in rawArgs) {
            if (key !is String) throw LedgerValidationException("参数键必须为字符串")
            map[key] = value
        }
        return map
    }

    private fun parseOperationContext(method: String, args: Map<String, Any?>): OperationContext {
        val ledgerId = reqString(args, "ledgerId")
        val expectedGeneration = reqLong(args, "expectedGeneration")
        val operationId = reqString(args, "operationId")
        val payloadHash = optString(args, "payloadHash")?.takeIf { it.isNotBlank() }
            ?: canonicalPayloadHash(method, args)
        return OperationContext(ledgerId, expectedGeneration, operationId, payloadHash)
    }

    private fun canonicalPayloadHash(method: String, args: Map<String, Any?>): String {
        val builder = StringBuilder(method).append('|')
        fun appendValue(value: Any?) {
            when (value) {
                null -> builder.append("null")
                is Map<*, *> -> {
                    builder.append('{')
                    value.entries.sortedBy { it.key.toString() }.forEach { (k, v) ->
                        builder.append(k).append('=')
                        appendValue(v)
                        builder.append(';')
                    }
                    builder.append('}')
                }
                is Iterable<*> -> {
                    builder.append('[')
                    value.forEach {
                        appendValue(it)
                        builder.append(',')
                    }
                    builder.append(']')
                }
                else -> builder.append(value.javaClass.simpleName).append(':').append(value)
            }
        }
        args.entries
            .filter { it.key != "operationId" && it.key != "payloadHash" }
            .sortedBy { it.key }
            .forEach { (k, v) ->
                builder.append(k).append('=')
                appendValue(v)
                builder.append(';')
            }
        val digest = MessageDigest.getInstance("SHA-256").digest(builder.toString().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun parseTransactionFilter(args: Map<String, Any?>): TransactionQueryFilter = TransactionQueryFilter(
        startDate = optString(args, "startDate"),
        endDate = optString(args, "endDate"),
        kinds = optStringList(args, "kinds")?.map {
            TxKind.fromCode(it) ?: throw LedgerValidationException("筛选交易类型无效：$it")
        }?.toSet(),
        statuses = optStringList(args, "statuses")?.map {
            TxStatus.fromCode(it) ?: throw LedgerValidationException("筛选交易状态无效：$it")
        }?.toSet(),
        includeVoided = optBool(args, "includeVoided") ?: false,
        categoryId = optString(args, "categoryId"),
        uncategorizedOnly = optBool(args, "uncategorizedOnly") ?: false,
        accountId = optString(args, "accountId"),
        source = optString(args, "source"),
        merchantKey = optString(args, "merchantKey"),
        keyword = optString(args, "keyword"),
        txIds = optStringList(args, "txIds"),
    )

    private fun parsePayeeRuleDraft(map: Map<String, Any?>): PayeeRuleUpsertDraft = PayeeRuleUpsertDraft(
        payeeKeyword = reqString(map, "payeeKeyword"),
        categoryId = reqString(map, "categoryId"),
        defaultNote = optString(map, "defaultNote"),
        preserveExistingDefaultNote = optBool(map, "preserveExistingDefaultNote") ?: true,
    )

    private fun parseTransferFeeSpec(map: Map<String, Any?>): TransferFeeSpec {
        val mode = when (val raw = optString(map, "mode")) {
            null, "extra_fee", "EXTRA_FEE" -> TransferFeeMode.EXTRA_FEE
            "included_in_total", "INCLUDED_IN_TOTAL" -> TransferFeeMode.INCLUDED_IN_TOTAL
            else -> throw LedgerValidationException("手续费模式无效：$raw")
        }
        return TransferFeeSpec(
            feeCents = reqLong(map, "feeCents"),
            mode = mode,
            categoryId = optString(map, "categoryId"),
            note = optString(map, "note").orEmpty(),
            feeTxId = optString(map, "feeTxId"),
            feeAt = optLong(map, "feeAt"),
            feeDate = optString(map, "feeDate"),
        )
    }

    private fun reqString(args: Map<String, Any?>, key: String): String =
        optString(args, key) ?: throw LedgerValidationException("缺少必填字符串参数：$key")

    private fun optString(args: Map<String, Any?>, key: String): String? {
        val value = args[key] ?: return null
        return value as? String ?: throw LedgerValidationException("参数 $key 必须为字符串")
    }

    private fun reqLong(args: Map<String, Any?>, key: String): Long =
        optLong(args, key) ?: throw LedgerValidationException("缺少必填整数参数：$key")

    private fun optLong(args: Map<String, Any?>, key: String): Long? {
        val value = args[key] ?: return null
        return when (value) {
            is Byte, is Short, is Int, is Long -> (value as Number).toLong()
            else -> throw LedgerValidationException("参数 $key 必须为整数")
        }
    }

    private fun reqInt(args: Map<String, Any?>, key: String): Int =
        optInt(args, key) ?: throw LedgerValidationException("缺少必填整数参数：$key")

    private fun optInt(args: Map<String, Any?>, key: String): Int? {
        val longVal = optLong(args, key) ?: return null
        if (longVal !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw LedgerValidationException("参数 $key 超出 32 位整数范围")
        }
        return longVal.toInt()
    }

    private fun reqBool(args: Map<String, Any?>, key: String): Boolean =
        optBool(args, key) ?: throw LedgerValidationException("缺少必填布尔参数：$key")

    private fun optBool(args: Map<String, Any?>, key: String): Boolean? {
        val value = args[key] ?: return null
        return value as? Boolean ?: throw LedgerValidationException("参数 $key 必须为布尔值")
    }

    private fun optMap(args: Map<String, Any?>, key: String): Map<String, Any?>? {
        val value = args[key] ?: return null
        val raw = value as? Map<*, *> ?: throw LedgerValidationException("参数 $key 必须为对象")
        return normalizeArgMap(raw)
    }

    private fun reqList(args: Map<String, Any?>, key: String): List<Any?> =
        optList(args, key) ?: throw LedgerValidationException("缺少必填列表参数：$key")

    private fun optList(args: Map<String, Any?>, key: String): List<Any?>? {
        val value = args[key] ?: return null
        return value as? List<*> ?: throw LedgerValidationException("参数 $key 必须为列表")
    }

    private fun reqStringList(args: Map<String, Any?>, key: String): List<String> =
        optStringList(args, key) ?: throw LedgerValidationException("缺少必填字符串列表参数：$key")

    private fun optStringList(args: Map<String, Any?>, key: String): List<String>? {
        val list = optList(args, key) ?: return null
        return list.map { it as? String ?: throw LedgerValidationException("参数 $key 列表元素必须为字符串") }
    }

    private fun requireMapItem(item: Any?, listKey: String): Map<String, Any?> {
        val raw = item as? Map<*, *> ?: throw LedgerValidationException("参数 $listKey 列表元素必须为对象")
        return normalizeArgMap(raw)
    }

    private fun <E> reqEnum(args: Map<String, Any?>, key: String, parser: (String) -> E?): E =
        optEnum(args, key, parser) ?: throw LedgerValidationException("缺少必填枚举参数：$key")

    private fun <E> optEnum(args: Map<String, Any?>, key: String, parser: (String) -> E?): E? {
        val raw = optString(args, key) ?: return null
        return parser(raw) ?: throw LedgerValidationException("参数 $key 枚举取值无效：$raw")
    }

    private fun patchLong(args: Map<String, Any?>, key: String): FieldPatch<Long> =
        if (!args.containsKey(key)) FieldPatch.Unchanged else FieldPatch.Set(reqLong(args, key))

    private fun patchBool(args: Map<String, Any?>, key: String): FieldPatch<Boolean> =
        if (!args.containsKey(key)) FieldPatch.Unchanged else FieldPatch.Set(reqBool(args, key))

    private fun patchString(args: Map<String, Any?>, key: String): FieldPatch<String> =
        if (!args.containsKey(key)) FieldPatch.Unchanged else FieldPatch.Set(reqString(args, key))

    private fun patchNullableString(args: Map<String, Any?>, key: String): FieldPatch<String?> =
        if (!args.containsKey(key)) FieldPatch.Unchanged else FieldPatch.Set(optString(args, key))
}

// ---- StandardMessageCodec 安全的 Map 序列化扩展 ----

private fun <T> LedgerSnapshot<T>.toMap(encodeData: (T) -> Any?): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "revision" to revision,
    "switchGeneration" to switchGeneration,
    "timezoneId" to timezoneId,
    "data" to encodeData(data),
)

private fun <T> LedgerV2WriteOutcome<T>.toMap(encodeData: (T) -> Any?): Map<String, Any?> = mapOf(
    "revision" to revision,
    "replayed" to replayed,
    "data" to encodeData(data),
)

private fun ActiveLedgerState.toMap(): Map<String, Any?> = mapOf(
    "activeLedgerId" to activeLedgerId,
    "switchGeneration" to switchGeneration,
    "updatedAt" to updatedAt,
)

private fun CapturePauseWindow.toMap(): Map<String, Any?> = mapOf(
    "startedAtMs" to startedAtMs,
    "endedAtMs" to endedAtMs,
    "reason" to reason,
)

private fun UpgradeMarker.toMap(): Map<String, Any?> = mapOf(
    "schemaVersion" to schemaVersion,
    "stage" to stage.code,
    "activeLedgerId" to activeLedgerId,
    "switchGeneration" to switchGeneration,
    "pendingCandidateLedgerId" to pendingCandidateLedgerId,
    "pauseWindows" to pauseWindows.map { it.toMap() },
    "updatedAtMs" to updatedAtMs,
)

private fun StartupDecision.toMap(currentRevision: Long?, timezoneId: String?): Map<String, Any?> = mapOf(
    "entryPoint" to entryPoint.code,
    "mode" to mode.code,
    "autoCaptureAllowed" to autoCaptureAllowed,
    "formalWriteAllowed" to formalWriteAllowed,
    "legacyWriterAllowed" to legacyWriterAllowed,
    "activeLedgerState" to activeLedgerState?.toMap(),
    "currentRevision" to currentRevision,
    "timezoneId" to timezoneId,
    "marker" to marker?.toMap(),
    "activePauseWindow" to activePauseWindow?.toMap(),
    "closedPauseWindows" to closedPauseWindows.map { it.toMap() },
    "message" to message,
    "unrecoveredScopeHint" to unrecoveredScopeHint,
)

private fun SpaceCheckResult.toMap(): Map<String, Any?> = mapOf(
    "sufficient" to sufficient,
    "requiredBytes" to requiredBytes,
    "availableBytes" to availableBytes,
    "legacyTotalBytes" to legacyTotalBytes,
)

private fun MigrationDiagnostic.toMap(): Map<String, Any?> = mapOf(
    "severity" to severity.code,
    "tableName" to tableName,
    "legacyRowId" to legacyRowId,
    "fieldName" to fieldName,
    "message" to message,
)

private fun ReconciliationDiff.toMap(): Map<String, Any?> = mapOf(
    "scope" to scope,
    "key" to key,
    "legacyValue" to legacyValue,
    "candidateValue" to candidateValue,
    "message" to message,
)

private fun LegacyV1TableCounts.toMap(): Map<String, Any?> = mapOf(
    "categoryCount" to categoryCount,
    "accountCount" to accountCount,
    "budgetCount" to budgetCount,
    "ruleCount" to ruleCount,
    "transactionCount" to transactionCount,
)

private fun LegacyAccountBalanceSummary.toMap(): Map<String, Any?> = mapOf(
    "legacyAccountId" to legacyAccountId,
    "v2AccountId" to v2AccountId,
    "accountName" to accountName,
    "initialBalanceCents" to initialBalanceCents,
    "finalBalanceCents" to finalBalanceCents,
    "monthEndBalancesCents" to monthEndBalancesCents,
)

private fun LegacyMonthSummary.toMap(): Map<String, Any?> = mapOf(
    "yearMonth" to yearMonth,
    "expenseCount" to expenseCount,
    "expenseCents" to expenseCents,
    "incomeCount" to incomeCount,
    "incomeCents" to incomeCents,
    "categoryExpenseCents" to categoryExpenseCents,
    "payeeExpenseCents" to payeeExpenseCents,
    "totalBudgetCents" to totalBudgetCents,
    "categoryBudgetCents" to categoryBudgetCents,
)

private fun MigrationSideSummary.toMap(): Map<String, Any?> = mapOf(
    "tableCounts" to tableCounts.toMap(),
    "accountBalances" to accountBalances.map { it.toMap() },
    "monthlySummaries" to monthlySummaries.map { it.toMap() },
    "ruleCount" to ruleSignatures.size,
)

private fun MigrationVerificationReport.toMap(): Map<String, Any?> = mapOf(
    "candidateLedgerId" to candidateLedgerId,
    "timezoneId" to timezoneId,
    "passed" to passed,
    "integrityCheckResult" to integrityCheckResult,
    "foreignKeyCheckViolations" to foreignKeyCheckViolations,
    "diagnostics" to diagnostics.map { it.toMap() },
    "diffs" to diffs.map { it.toMap() },
    "legacySummary" to legacySummary?.toMap(),
    "candidateSummary" to candidateSummary?.toMap(),
)

private fun StagedUpgradeResult.toMap(): Map<String, Any?> = mapOf(
    "succeeded" to succeeded,
    "failureCode" to failureCode?.code,
    "spaceCheck" to spaceCheck?.toMap(),
    "verificationReport" to verificationReport?.toMap(),
    "message" to message,
)

private fun MigrationPromotionResult.toMap(): Map<String, Any?> = mapOf(
    "activeLedgerState" to activeLedgerState.toMap(),
    "candidateLedgerId" to candidateLedgerId,
    "report" to report.toMap(),
)

private fun PostSwitchRecoveryReport.toMap(): Map<String, Any?> = mapOf(
    "activeV2Readable" to activeV2Readable,
    "activeLedgerState" to activeLedgerState?.toMap(),
    "currentRevision" to currentRevision,
    "hasPostSwitchChanges" to hasPostSwitchChanges,
    "directRollbackToLegacyAllowed" to directRollbackToLegacyAllowed,
    "backupExport" to backupExport?.toMap(),
    "unrecoveredScopeHint" to unrecoveredScopeHint,
    "message" to message,
)

private fun LedgerV2Category.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "name" to name,
    "type" to type.code,
    "iconName" to iconName,
    "colorValue" to colorValue,
    "sortOrder" to sortOrder,
    "isDefault" to isDefault,
    "archived" to archived,
    "createdAt" to createdAt,
    "updatedAt" to updatedAt,
)

private fun LedgerV2Account.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "name" to name,
    "iconName" to iconName,
    "colorValue" to colorValue,
    "initialBalanceCents" to initialBalanceCents,
    "sortOrder" to sortOrder,
    "isDefault" to isDefault,
    "archived" to archived,
    "createdAt" to createdAt,
    "updatedAt" to updatedAt,
)

private fun LedgerV2Budget.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "yearMonth" to yearMonth,
    "categoryId" to categoryId,
    "amountCents" to amountCents,
    "updatedAt" to updatedAt,
    "isTotalBudget" to isTotalBudget,
)

private fun LedgerV2PayeeRule.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "direction" to direction.code,
    "payeeKeyword" to payeeKeyword,
    "normalizedKeyword" to normalizedKeyword,
    "categoryId" to categoryId,
    "defaultNote" to defaultNote,
    "createdAt" to createdAt,
    "updatedAt" to updatedAt,
)

private fun LedgerV2Transaction.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "kind" to kind.code,
    "status" to status.code,
    "amountCents" to amountCents,
    "occurredAt" to occurredAt,
    "occurredTimeEstimated" to occurredTimeEstimated,
    "bizDate" to bizDate,
    "recordedAt" to recordedAt,
    "platform" to platform,
    "channel" to channel,
    "payee" to payee,
    "categoryId" to categoryId,
    "note" to note,
    "source" to source,
    "relatedTxId" to relatedTxId,
    "recordVersion" to recordVersion,
    "manualOverrides" to manualOverrides,
    "createdAt" to createdAt,
    "updatedAt" to updatedAt,
)

private fun LedgerV2AccountEntry.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "transactionId" to transactionId,
    "accountId" to accountId,
    "role" to role.code,
    "deltaCents" to deltaCents,
    "entryAt" to entryAt,
    "entryDate" to entryDate,
    "active" to active,
    "createdAt" to createdAt,
)

private fun TransactionWriteResult.toMap(): Map<String, Any?> = mapOf(
    "transaction" to transaction.toMap(),
    "entries" to entries.map { it.toMap() },
    "linkedFee" to linkedFee?.toMap(),
    "linkedFeeEntry" to linkedFeeEntry?.toMap(),
    "upsertedRule" to upsertedRule?.toMap(),
)

private fun TransferApplicationResult.toMap(): Map<String, Any?> = mapOf(
    "fromAccountId" to fromAccountId,
    "toAccountId" to toAccountId,
    "requestedAmountCents" to requestedAmountCents,
    "appliedAt" to appliedAt,
    "note" to note,
)

private fun AccountWriteResult.toMap(): Map<String, Any?> = mapOf("account" to account.toMap())
private fun BudgetWriteResult.toMap(): Map<String, Any?> = mapOf("budget" to budget.toMap())
private fun CategoryWriteResult.toMap(): Map<String, Any?> = mapOf("category" to category.toMap())
private fun BudgetDeleteResult.toMap(): Map<String, Any?> = mapOf(
    "yearMonth" to yearMonth,
    "categoryId" to categoryId,
    "deleted" to deleted,
)
private fun PayeeRuleWriteResult.toMap(): Map<String, Any?> = mapOf("rule" to rule.toMap())
private fun PayeeRuleDeleteResult.toMap(): Map<String, Any?> = mapOf(
    "ruleId" to ruleId,
    "deleted" to deleted,
)

private fun AccountBalanceItem.toMap(): Map<String, Any?> = mapOf(
    "account" to account.toMap(),
    "balanceCents" to balanceCents,
    "activeEntryCount" to activeEntryCount,
)

private fun AccountOverview.toMap(): Map<String, Any?> = mapOf(
    "asOfDate" to asOfDate,
    "accounts" to accounts.map { it.toMap() },
    "verifiedTotalBalanceCents" to verifiedTotalBalanceCents,
    "pendingExpenseTotalCents" to pendingExpenseTotalCents,
    "pendingExpenseCount" to pendingExpenseCount,
    "inTransitTotalCents" to inTransitTotalCents,
    "inTransitCount" to inTransitCount,
)

private fun LinkedRefundInfo.toMap(): Map<String, Any?> = mapOf(
    "refundTxId" to refundTxId,
    "originalTxId" to originalTxId,
    "amountCents" to amountCents,
    "arrivalDate" to arrivalDate,
    "occurredAt" to occurredAt,
    "accountId" to accountId,
    "note" to note,
)

private fun ExpenseWithRefundsItem.toMap(): Map<String, Any?> = mapOf(
    "transaction" to transaction.toMap(),
    "grossAmountCents" to grossAmountCents,
    "refundedAmountCents" to refundedAmountCents,
    "netAmountCents" to netAmountCents,
    "linkedRefunds" to linkedRefunds.map { it.toMap() },
)

private fun RefundInflowItem.toMap(): Map<String, Any?> = mapOf(
    "refundTxId" to refundTxId,
    "originalTxId" to originalTxId,
    "originalBizDate" to originalBizDate,
    "amountCents" to amountCents,
    "arrivalDate" to arrivalDate,
    "occurredAt" to occurredAt,
    "accountId" to accountId,
    "payee" to payee,
    "note" to note,
)

private fun CategoryExpenseSummary.toMap(): Map<String, Any?> = mapOf(
    "categoryId" to categoryId,
    "categoryName" to categoryName,
    "grossExpenseCents" to grossExpenseCents,
    "refundedCents" to refundedCents,
    "netExpenseCents" to netExpenseCents,
    "expenseCount" to expenseCount,
    "expenseShareRatio" to expenseShareRatio,
    "budgetCents" to budgetCents,
    "budgetUsageRatio" to budgetUsageRatio,
)

private fun MerchantExpenseSummary.toMap(): Map<String, Any?> = mapOf(
    "merchantKey" to merchantKey,
    "displayName" to displayName,
    "kind" to kind.name,
    "grossExpenseCents" to grossExpenseCents,
    "refundedCents" to refundedCents,
    "netExpenseCents" to netExpenseCents,
    "expenseCount" to expenseCount,
    "transactionIds" to transactionIds,
)

private fun DailyExpenseSummary.toMap(): Map<String, Any?> = mapOf(
    "date" to date,
    "grossExpenseCents" to grossExpenseCents,
    "refundedExpenseCents" to refundedExpenseCents,
    "netExpenseCents" to netExpenseCents,
    "expenseCount" to expenseCount,
)

private fun MonthlySummary.toMapWithDailyExpenses(): Map<String, Any?> = mapOf(
    "yearMonth" to yearMonth,
    "startDate" to startDate,
    "endDate" to endDate,
    "grossExpenseCents" to grossExpenseCents,
    "refundedExpenseCents" to refundedExpenseCents,
    "netExpenseCents" to netExpenseCents,
    "expenseCount" to expenseCount,
    "ordinaryIncomeCents" to ordinaryIncomeCents,
    "incomeCount" to incomeCount,
    "refundInflowTotalCents" to refundInflowTotalCents,
    "refundInflows" to refundInflows.map { it.toMap() },
    "totalBudgetCents" to totalBudgetCents,
    "totalBudgetUsageRatio" to totalBudgetUsageRatio,
    "categories" to categories.map { it.toMap() },
    "merchants" to merchants.map { it.toMap() },
    "expenseDetails" to expenseDetails.map { it.toMap() },
    "dailyExpenses" to buildDailyExpenses(expenseDetails).map { it.toMap() },
)

private fun MerchantComparisonItem.toMap(): Map<String, Any?> = mapOf(
    "merchantKey" to merchantKey,
    "displayName" to displayName,
    "kind" to kind.name,
    "currentExpenseCount" to currentExpenseCount,
    "previousExpenseCount" to previousExpenseCount,
    "currentNetExpenseCents" to currentNetExpenseCents,
    "previousNetExpenseCents" to previousNetExpenseCents,
    "deltaCents" to deltaCents,
    "currentTransactionIds" to currentTransactionIds,
    "previousTransactionIds" to previousTransactionIds,
)

private fun CategoryComparisonItem.toMap(): Map<String, Any?> = mapOf(
    "categoryId" to categoryId,
    "categoryName" to categoryName,
    "currentExpenseCount" to currentExpenseCount,
    "previousExpenseCount" to previousExpenseCount,
    "currentNetExpenseCents" to currentNetExpenseCents,
    "previousNetExpenseCents" to previousNetExpenseCents,
    "deltaCents" to deltaCents,
    "merchantDiffs" to merchantDiffs.map { it.toMap() },
)

private fun MonthToDateComparison.toMap(): Map<String, Any?> = mapOf(
    "asOfDate" to asOfDate,
    "currentStartDate" to currentStartDate,
    "currentEndDate" to currentEndDate,
    "previousStartDate" to previousStartDate,
    "previousEndDate" to previousEndDate,
    "daysDiffer" to daysDiffer,
    "hasComparisonData" to hasComparisonData,
    "currentNetExpenseCents" to currentNetExpenseCents,
    "previousNetExpenseCents" to previousNetExpenseCents,
    "deltaCents" to deltaCents,
    "categoryDiffs" to categoryDiffs.map { it.toMap() },
    "allMerchantDiffs" to allMerchantDiffs.map { it.toMap() },
)

private fun TransactionListItem.toMap(): Map<String, Any?> = mapOf(
    "transaction" to transaction.toMap(),
    "activeEntries" to activeEntries.map { it.toMap() },
    "categoryName" to categoryName,
    "accountNames" to accountNames,
    "linkedRefundTotalCents" to linkedRefundTotalCents,
    "netAmountCents" to netAmountCents,
    "sourceLinkCount" to sourceLinkCount,
)

private fun TransactionQueryPage.toMap(): Map<String, Any?> = mapOf(
    "items" to items.map { it.toMap() },
    "filteredCount" to filteredCount,
    "filteredExpenseNetCents" to filteredExpenseNetCents,
    "filteredIncomeCents" to filteredIncomeCents,
)

private fun ClassificationDecision.toMap(): Map<String, Any?> = mapOf(
    "categoryId" to categoryId,
    "source" to source.name,
    "matchedRuleId" to matchedRuleId,
    "matchedKeyword" to matchedKeyword,
    "suggestedDefaultNote" to suggestedDefaultNote,
    "ambiguousCandidateCategoryIds" to ambiguousCandidateCategoryIds,
)

private fun LedgerV2SourceLink.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "transactionId" to transactionId,
    "sourceKind" to sourceKind.code,
    "platform" to platform,
    "platformAccountScope" to platformAccountScope,
    "eventType" to eventType.code,
    "externalBusinessId" to externalBusinessId,
    "fileFingerprint" to fileFingerprint,
    "rowIndex" to rowIndex,
    "disposition" to disposition.code,
    "rawStatus" to rawStatus,
    "createdAt" to createdAt,
    "updatedAt" to updatedAt,
)

private fun ReviewCluePayload.toMap(): Map<String, Any?> = mapOf(
    "sourceKind" to sourceKind.code,
    "eventType" to eventType.code,
    "txKind" to txKind?.code,
    "amountCents" to amountCents,
    "occurredAt" to occurredAt,
    "occurredTimeEstimated" to occurredTimeEstimated,
    "bizDate" to bizDate,
    "platform" to platform,
    "platformAccountScope" to platformAccountScope,
    "channel" to channel,
    "payee" to payee,
    "categoryId" to categoryId,
    "accountId" to accountId,
    "note" to note,
    "billCategoryHint" to billCategoryHint,
    "externalBusinessId" to externalBusinessId,
    "relatedBusinessId" to relatedBusinessId,
    "fileFingerprint" to fileFingerprint,
    "rowIndex" to rowIndex,
    "rawStatus" to rawStatus,
    "reason" to reason,
)

private fun LedgerV2ReviewItem.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "id" to id,
    "kind" to kind.code,
    "status" to status.code,
    "primaryTxId" to primaryTxId,
    "candidateTxIds" to candidateTxIds,
    "clue" to clue?.toMap(),
    "conflictSummary" to conflictSummary,
    "recordVersion" to recordVersion,
    "createdAt" to createdAt,
    "updatedAt" to updatedAt,
    "resolvedAt" to resolvedAt,
)

private fun IngestionResult.toMap(): Map<String, Any?> = mapOf(
    "outcome" to outcome.code,
    "transaction" to transaction?.toMap(),
    "entries" to entries.map { it.toMap() },
    "sourceLink" to sourceLink?.toMap(),
    "reviewItem" to reviewItem?.toMap(),
    "classification" to classification?.toMap(),
    "upsertedRule" to upsertedRule?.toMap(),
    "message" to message,
)

private fun ReviewResolutionResult.toMap(): Map<String, Any?> = mapOf(
    "reviewItem" to reviewItem.toMap(),
    "transaction" to transaction?.toMap(),
    "entries" to entries.map { it.toMap() },
    "sourceLink" to sourceLink?.toMap(),
    "upsertedRule" to upsertedRule?.toMap(),
)

private fun GroupPairingResult.toMap(): Map<String, Any?> = mapOf(
    "resolutions" to resolutions.map { it.toMap() },
)

private fun StagedImportRow.toMap(): Map<String, Any?> = mapOf(
    "rowId" to rowId,
    "rowIndex" to rowIndex,
    "category" to category.code,
    "defaultSelected" to defaultSelected,
    "selected" to selected,
    "clue" to clue.toMap(),
    "suggestedCategoryId" to suggestedCategoryId,
    "suggestedAccountId" to suggestedAccountId,
    "classification" to classification?.toMap(),
    "matchedTxId" to matchedTxId,
    "candidateTxIds" to candidateTxIds,
    "feeCents" to feeCents,
    "reason" to reason,
)

private fun StagedImportBatchPreview.toMap(): Map<String, Any?> = mapOf(
    "batchId" to batchId,
    "platform" to platform.code,
    "fileName" to fileName,
    "fileFingerprint" to fileFingerprint,
    "previewRevision" to previewRevision,
    "status" to status.code,
    "rows" to rows.map { it.toMap() },
    "countsByCategory" to countsByCategory.entries.associate { (k, v) -> k.code to v },
    "expectedNetExpenseDeltaCents" to expectedNetExpenseDeltaCents,
    "expectedOrdinaryIncomeDeltaCents" to expectedOrdinaryIncomeDeltaCents,
    "expectedRefundInflowDeltaCents" to expectedRefundInflowDeltaCents,
)

private fun ImportRowDrift.toMap(): Map<String, Any?> = mapOf(
    "rowIndex" to rowIndex,
    "previewCategory" to previewCategory.code,
    "currentCategory" to currentCategory.code,
    "previewMatchedTxId" to previewMatchedTxId,
    "currentMatchedTxId" to currentMatchedTxId,
    "reason" to reason,
)

private fun ImportCommitResult.toMap(): Map<String, Any?> = mapOf(
    "status" to status.code,
    "batchId" to batchId,
    "previewRevision" to previewRevision,
    "currentRevision" to currentRevision,
    "postedTxIds" to postedTxIds,
    "enrichedTxIds" to enrichedTxIds,
    "queuedReviewIds" to queuedReviewIds,
    "skippedCount" to skippedCount,
    "savedRuleCount" to savedRuleCount,
    "drifts" to drifts.map { it.toMap() },
    "message" to message,
)

private fun CancelImportBatchResult.toMap(): Map<String, Any?> = mapOf(
    "batchId" to batchId,
    "deletedStagedRows" to deletedStagedRows,
)

private fun MonthlyNetDelta.toMap(): Map<String, Any?> = mapOf(
    "yearMonth" to yearMonth,
    "beforeNetExpenseCents" to beforeNetExpenseCents,
    "afterNetExpenseCents" to afterNetExpenseCents,
    "beforeOrdinaryIncomeCents" to beforeOrdinaryIncomeCents,
    "afterOrdinaryIncomeCents" to afterOrdinaryIncomeCents,
)

private fun HistoricalCorrectionPreview.toMap(): Map<String, Any?> = mapOf(
    "targetLedgerId" to targetLedgerId,
    "legacyIncomeTxId" to legacyIncomeTxId,
    "originalExpenseTxId" to originalExpenseTxId,
    "transferFromTxId" to transferFromTxId,
    "transferToTxId" to transferToTxId,
    "monthlyDeltas" to monthlyDeltas.map { it.toMap() },
    "totalBalanceChangeCents" to totalBalanceChangeCents,
)

private fun HistoricalCorrectionResult.toMap(): Map<String, Any?> = mapOf(
    "preview" to preview.toMap(),
    "voidedTxIds" to voidedTxIds,
    "createdTxIds" to createdTxIds,
)

private fun BackupDiagnostic.toMap(): Map<String, Any?> = mapOf(
    "severity" to severity.code,
    "section" to section,
    "itemIndex" to itemIndex,
    "fieldName" to fieldName,
    "message" to message,
)

private fun BackupLedgerOverview.toMap(): Map<String, Any?> = mapOf(
    "schemaVersion" to schemaVersion,
    "timezoneId" to timezoneId,
    "categoryCount" to categoryCount,
    "accountCount" to accountCount,
    "budgetCount" to budgetCount,
    "ruleCount" to ruleCount,
    "transactionCount" to transactionCount,
    "accountEntryCount" to accountEntryCount,
    "sourceLinkCount" to sourceLinkCount,
    "verifiedTotalBalanceCents" to verifiedTotalBalanceCents,
    "pendingAccountTxCount" to pendingAccountTxCount,
    "inTransitTxCount" to inTransitTxCount,
    "openReviewCount" to openReviewCount,
    "earliestBizDate" to earliestBizDate,
    "latestBizDate" to latestBizDate,
    "includesPayeeRules" to includesPayeeRules,
)

private fun BackupExportResult.toMap(): Map<String, Any?> = mapOf(
    "ledgerId" to ledgerId,
    "revision" to revision,
    "switchGeneration" to switchGeneration,
    "schemaVersion" to schemaVersion,
    "exportedAtMs" to exportedAtMs,
    "jsonContent" to jsonContent,
    "overview" to overview.toMap(),
    "excludedOpenReviewCount" to excludedOpenReviewCount,
    "warnings" to warnings.map { it.toMap() },
)

private fun BackupPrecheckReport.toMap(): Map<String, Any?> = mapOf(
    "valid" to valid,
    "detectedSchemaVersion" to detectedSchemaVersion,
    "includesPayeeRules" to includesPayeeRules,
    "backupOverview" to backupOverview?.toMap(),
    "diagnostics" to diagnostics.map { it.toMap() },
)

private fun RestoreStagingPreview.toMap(): Map<String, Any?> = mapOf(
    "candidateLedgerId" to candidateLedgerId,
    "sourceSchemaVersion" to sourceSchemaVersion,
    "precheck" to precheck.toMap(),
    "backupOverview" to backupOverview.toMap(),
    "currentLedgerId" to currentLedgerId,
    "expectedCurrentGeneration" to expectedCurrentGeneration,
    "expectedCurrentRevision" to expectedCurrentRevision,
    "currentOverview" to currentOverview?.toMap(),
    "balanceDiffCents" to balanceDiffCents,
    "integrityCheckResult" to integrityCheckResult,
    "foreignKeyCheckViolations" to foreignKeyCheckViolations,
    "warnings" to warnings.map { it.toMap() },
    "readyToCommit" to readyToCommit,
)

private fun RestoreCommitResult.toMap(): Map<String, Any?> = mapOf(
    "activeLedgerState" to activeLedgerState.toMap(),
    "restoredLedgerId" to restoredLedgerId,
    "previousLedgerId" to previousLedgerId,
    "overview" to overview.toMap(),
    "sourceSchemaVersion" to sourceSchemaVersion,
)

private fun RestoreCancelResult.toMap(): Map<String, Any?> = mapOf(
    "candidateLedgerId" to candidateLedgerId,
    "discarded" to discarded,
    "activeLedgerState" to activeLedgerState?.toMap(),
)
