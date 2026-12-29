import 'package:flutter/services.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';

/// 幂等写操作上下文，供 Kotlin v2 引擎做代次与回执校验。
class V2OperationContext {
  const V2OperationContext({
    required this.ledgerId,
    required this.expectedGeneration,
    required this.operationId,
    this.payloadHash,
  });

  final String ledgerId;
  final int expectedGeneration;
  final String operationId;
  final String? payloadHash;

  Map<String, Object?> toArgsMap() => <String, Object?>{
        'ledgerId': ledgerId,
        'expectedGeneration': expectedGeneration,
        'operationId': operationId,
        if (payloadHash != null && payloadHash!.isNotEmpty)
          'payloadHash': payloadHash,
      };
}

/// Flutter 侧访问 Kotlin v2 账本引擎的统一抽象客户端。
///
/// 生产环境由 [MethodChannelLedgerV2Client] 实现，Widget / 集成验收测试可注入
/// `InMemoryLedgerV2Client` 以精确模拟刷新失败、重试、乱序返回与代次切换。
abstract class ILedgerV2Client {
  // ---- 启动门禁、旧库升级与只读恢复 ----
  Future<V2StartupDecision> evaluateStartup({
    String entryPoint = 'main_ui',
    String defaultLedgerId = 'main_v2',
    String timezoneId = 'Asia/Shanghai',
  });

  Future<V2SpaceCheckResult> checkUpgradeStorageSpace();

  Future<V2StagedUpgradeResult> stageLegacyUpgrade({
    String? candidateLedgerId,
    String timezoneId = 'Asia/Shanghai',
  });

  Future<V2MigrationPromotionResult> confirmLegacyUpgrade({
    required String candidateLedgerId,
  });

  Future<V2PostSwitchRecoveryReport> inspectPostSwitchRecovery();

  // ---- 只读查询 ----
  Future<V2Snapshot<List<V2Category>>> queryCategories({
    bool includeArchived = false,
    String? ledgerId,
  });

  Future<V2Snapshot<List<V2Account>>> queryAccounts({
    bool includeArchived = false,
    String? ledgerId,
  });

  Future<V2Snapshot<List<V2Budget>>> queryBudgets({
    required String yearMonth,
    String? ledgerId,
  });

  Future<V2Snapshot<List<V2PayeeRule>>> queryPayeeRules({String? ledgerId});

  Future<V2Snapshot<V2AccountOverview>> queryAccountOverview({
    required String asOfDate,
    String? ledgerId,
  });

  Future<V2Snapshot<V2MonthlySummary>> queryMonthlySummary({
    required String yearMonth,
    String? refundAsOfDate,
    String? ledgerId,
  });

  Future<V2Snapshot<V2MonthToDateComparison>> queryMonthToDateComparison({
    required String asOfDate,
    String? refundAsOfDate,
    String? ledgerId,
  });

  Future<V2Snapshot<V2TransactionQueryPage>> queryTransactions({
    V2TransactionQueryFilter filter = const V2TransactionQueryFilter(),
    String? refundAsOfDate,
    String? ledgerId,
  });

  Future<V2Snapshot<List<V2ExpenseWithRefundsItem>>> queryExpenseDetailsByIds({
    required List<String> txIds,
    String? refundAsOfDate,
    String? ledgerId,
  });

  Future<V2Snapshot<V2ClassificationDecision>> classifyPreview({
    required V2RuleDirection direction,
    String payee = '',
    String note = '',
    String platform = '',
    String billCategoryHint = '',
    String? manualCategoryId,
    String? ledgerId,
  });

  Future<V2Snapshot<List<V2ReviewItem>>> listReviewItems({
    V2ReviewItemStatus? status = V2ReviewItemStatus.open,
    bool includeAllStatuses = false,
    String? ledgerId,
  });

  Future<V2Snapshot<List<V2SourceLink>>> listSourceLinksForTransaction({
    required String transactionId,
    String? ledgerId,
  });

  Future<V2Snapshot<V2StagedImportBatchPreview?>> getStagedBatchPreview({
    required String batchId,
    String? ledgerId,
  });

  // ---- 幂等记账、编辑、撤销与管理 CRUD ----
  Future<V2WriteOutcome<V2TransactionWriteResult>> recordExpense({
    required V2OperationContext ctx,
    required int amountCents,
    String? accountId,
    String? categoryId,
    required int occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String manualOverrides = '',
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> recordIncome({
    required V2OperationContext ctx,
    required int amountCents,
    required String accountId,
    String? categoryId,
    required int occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String manualOverrides = '',
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> assignAccountToPendingExpense({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    required String accountId,
    int? entryAt,
    String? entryDate,
  });

  Future<V2WriteOutcome<V2TransferApplicationResult>> recordTransferApplication({
    required V2OperationContext ctx,
    required String fromAccountId,
    String? toAccountId,
    required int requestedAmountCents,
    required int appliedAt,
    String note = '',
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> initiateTransfer({
    required V2OperationContext ctx,
    required String fromAccountId,
    required int amountCents,
    required int occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String? txId,
    V2TransferFeeSpec? feeSpec,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> completeTransfer({
    required V2OperationContext ctx,
    required String transferTxId,
    required int expectedRecordVersion,
    required String toAccountId,
    required int arrivedAt,
    String? arrivalDate,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> returnTransfer({
    required V2OperationContext ctx,
    required String transferTxId,
    required int expectedRecordVersion,
    required int returnedAt,
    String? returnDate,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> recordCompletedTransfer({
    required V2OperationContext ctx,
    required String fromAccountId,
    required String toAccountId,
    required int amountCents,
    required int occurredAt,
    int? arrivedAt,
    String? arrivalDate,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String? txId,
    V2TransferFeeSpec? feeSpec,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> recordTransferFee({
    required V2OperationContext ctx,
    required String transferTxId,
    required String accountId,
    required int feeCents,
    required int occurredAt,
    String? bizDate,
    String? categoryId,
    String note = '',
    String source = 'manual',
    String? txId,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> recordRefund({
    required V2OperationContext ctx,
    required String originalTxId,
    required int amountCents,
    required String accountId,
    required int refundedAt,
    String? refundEntryDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String? txId,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> editTransaction({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    V2FieldPatch<int> amountCents = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> accountId = const V2FieldPatch.unchanged(),
    V2FieldPatch<int> occurredAt = const V2FieldPatch.unchanged(),
    V2FieldPatch<bool> occurredTimeEstimated = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> bizDate = const V2FieldPatch.unchanged(),
    V2FieldPatch<String?> categoryId = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> platform = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> channel = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> payee = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> note = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> manualOverrides = const V2FieldPatch.unchanged(),
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2TransactionWriteResult>> voidTransaction({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    bool voidLinkedFees = false,
  });

  Future<V2WriteOutcome<V2Account>> createAccount({
    required V2OperationContext ctx,
    required String name,
    String iconName = 'wallet',
    int colorValue = 0xFF2E7D6B,
    int initialBalanceCents = 0,
    int sortOrder = 0,
    String? accountId,
  });

  Future<V2WriteOutcome<V2Account>> updateAccount({
    required V2OperationContext ctx,
    required String accountId,
    required String name,
    required String iconName,
    required int colorValue,
    required int initialBalanceCents,
    required int sortOrder,
  });

  Future<V2WriteOutcome<V2Account>> archiveAccount({
    required V2OperationContext ctx,
    required String accountId,
    bool archived = true,
  });

  Future<V2WriteOutcome<V2Account>> setAccountInitialBalance({
    required V2OperationContext ctx,
    required String accountId,
    required int initialBalanceCents,
  });

  Future<V2WriteOutcome<V2Category>> createCategory({
    required V2OperationContext ctx,
    required String name,
    required V2CategoryType type,
    String iconName = 'category',
    int colorValue = 0xFF2E7D6B,
    int sortOrder = 0,
    String? categoryId,
  });

  Future<V2WriteOutcome<V2Category>> updateCategory({
    required V2OperationContext ctx,
    required String categoryId,
    required String name,
    required String iconName,
    required int colorValue,
    required int sortOrder,
  });

  Future<V2WriteOutcome<V2Category>> archiveCategory({
    required V2OperationContext ctx,
    required String categoryId,
    bool archived = true,
  });

  Future<V2WriteOutcome<V2Budget>> upsertBudget({
    required V2OperationContext ctx,
    required String yearMonth,
    required String categoryId,
    required int amountCents,
    String? budgetId,
  });

  Future<V2WriteOutcome<bool>> deleteBudget({
    required V2OperationContext ctx,
    required String yearMonth,
    required String categoryId,
  });

  Future<V2WriteOutcome<V2PayeeRule>> upsertPayeeRule({
    required V2OperationContext ctx,
    required V2RuleDirection direction,
    required String payeeKeyword,
    required String categoryId,
    String defaultNote = '',
    bool preserveExistingDefaultNote = false,
    String? ruleId,
  });

  Future<V2WriteOutcome<bool>> deletePayeeRule({
    required V2OperationContext ctx,
    required String ruleId,
  });

  // ---- 统一摄入、待核对裁决与账单分批预演导入 ----
  Future<V2WriteOutcome<V2IngestionResult>> ingestClue({
    required V2OperationContext ctx,
    required V2ClueSourceKind sourceKind,
    V2SourceEventType eventType = V2SourceEventType.payment,
    V2TxKind? txKind,
    int? amountCents,
    int? occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String platformAccountScope = '',
    String channel = '',
    String payee = '',
    String? accountId,
    String? manualCategoryId,
    String billCategoryHint = '',
    String note = '',
    String externalBusinessId = '',
    String relatedBusinessId = '',
    String? relatedTxId,
    String fileFingerprint = '',
    int? rowIndex,
    String rawStatus = '',
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveAsSame({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required String targetTxId,
    required int expectedTargetTxVersion,
    String? assignAccountId,
    int? entryAt,
    String? entryDate,
    V2FieldPatch<String?> chosenCategoryId = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> chosenPayee = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> chosenNote = const V2FieldPatch.unchanged(),
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveAsSeparate({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    String? accountId,
    String? categoryId,
    int? occurredAt,
    String? bizDate,
    String? payee,
    String? note,
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2GroupPairingResult>> resolveGroupPairing({
    required V2OperationContext ctx,
    required List<V2GroupPairingAssignment> assignments,
  });

  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveMissingAccount({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required int expectedTxVersion,
    required String accountId,
    int? entryAt,
    String? entryDate,
  });

  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveAmbiguousClue({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required V2TxKind txKind,
    required int amountCents,
    String? accountId,
    required int occurredAt,
    String? bizDate,
    String? categoryId,
    String? payee,
    String? note,
    String? relatedTxId,
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  });

  Future<V2WriteOutcome<V2ReviewResolutionResult>> ignoreReviewItem({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    bool recordIgnoredSourceLink = true,
  });

  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveVoidedReappeared({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required bool repostAsNewTransaction,
    String? accountId,
    String? categoryId,
    String? newTxId,
  });

  Future<V2WriteOutcome<V2StagedImportBatchPreview>> stageAndPreviewImport({
    required V2OperationContext ctx,
    required V2BillPlatformKind platform,
    required String fileName,
    required String fileFingerprint,
    required List<V2RawBillRowInput> rows,
    String? batchId,
    String platformAccountScope = '',
  });

  Future<V2WriteOutcome<V2ImportCommitResult>> confirmImportBatch({
    required V2OperationContext ctx,
    required String batchId,
    required int expectedPreviewRevision,
    List<V2ImportRowOverride> overrides = const [],
    bool allowCommitWhenUnrelatedRevisionChanged = true,
  });

  Future<V2WriteOutcome<V2CancelImportBatchResult>> cancelImportBatch({
    required V2OperationContext ctx,
    required String batchId,
  });

  // ---- 历史主动纠错 ----
  Future<V2HistoricalCorrectionPreview> previewConvertLegacyIncomeToRefund({
    required String legacyIncomeTxId,
    required int expectedLegacyIncomeVersion,
    required String originalExpenseTxId,
    String? newRefundTxId,
    String? ledgerId,
  });

  Future<V2WriteOutcome<V2HistoricalCorrectionResult>>
      applyConvertLegacyIncomeToRefund({
    required V2OperationContext ctx,
    required String legacyIncomeTxId,
    required int expectedLegacyIncomeVersion,
    required String originalExpenseTxId,
    String? newRefundTxId,
  });

  Future<V2HistoricalCorrectionPreview>
      previewConvertLegacyExpensePairToTransfer({
    required String outgoingExpenseTxId,
    required int expectedOutgoingVersion,
    String? incomingIncomeTxId,
    int? expectedIncomingVersion,
    required String toAccountId,
    int feeCents = 0,
    String? newTransferTxId,
    String? ledgerId,
  });

  Future<V2WriteOutcome<V2HistoricalCorrectionResult>>
      applyConvertLegacyExpensePairToTransfer({
    required V2OperationContext ctx,
    required String outgoingExpenseTxId,
    required int expectedOutgoingVersion,
    String? incomingIncomeTxId,
    int? expectedIncomingVersion,
    required String toAccountId,
    int feeCents = 0,
    String? newTransferTxId,
  });

  // ---- 备份导出、预检与隔离恢复 ----
  Future<V2BackupExportResult> exportActiveLedgerJson({String? ledgerId});

  Future<V2BackupPrecheckReport> precheckBackupJson({
    required String jsonText,
    String defaultTimezoneId = 'Asia/Shanghai',
  });

  Future<V2RestoreStagingPreview> stageRestorePreview({
    required String jsonText,
    String? candidateLedgerId,
    String defaultTimezoneId = 'Asia/Shanghai',
  });

  Future<V2RestoreCommitResult> commitRestore({
    required String candidateLedgerId,
  });

  Future<V2RestoreCancelResult> cancelRestore({
    required String candidateLedgerId,
  });
}

/// 生产环境 Android MethodChannel 客户端实现。
class MethodChannelLedgerV2Client implements ILedgerV2Client {
  MethodChannelLedgerV2Client({
    MethodChannel? channel,
  }) : _channel = channel ?? const MethodChannel(channelName);

  static const String channelName = 'io.github.thegu218.sifang_ledger/ledger_v2';

  final MethodChannel _channel;

  Future<Map<Object?, Object?>> _invokeMap(
    String method, [
    Map<String, Object?>? args,
  ]) async {
    try {
      final raw = await _channel.invokeMethod<Object?>(method, args);
      if (raw is Map<Object?, Object?>) return raw;
      throw V2BridgeException('PROTOCOL_ERROR', '账本通道返回格式异常：$method');
    } on PlatformException catch (e) {
      throw V2BridgeException(
        e.code,
        e.message?.trim().isNotEmpty == true ? e.message! : '账本操作失败',
      );
    } on MissingPluginException {
      throw const V2BridgeException('CHANNEL_UNAVAILABLE', '当前环境未挂载原生账本通道');
    }
  }

  static List<Map<Object?, Object?>> _asMapList(Object? raw) {
    if (raw is! List) return const [];
    return raw.whereType<Map<Object?, Object?>>().toList();
  }

  static Map<Object?, Object?> _asMap(Object? raw) {
    if (raw is Map<Object?, Object?>) return raw;
    throw const V2BridgeException('PROTOCOL_ERROR', '回包数据不是对象');
  }

  static void _putPatch<T>(
    Map<String, Object?> args,
    String key,
    V2FieldPatch<T> patch,
  ) {
    if (patch.isSet) {
      args[key] = patch.value;
    }
  }

  @override
  Future<V2StartupDecision> evaluateStartup({
    String entryPoint = 'main_ui',
    String defaultLedgerId = 'main_v2',
    String timezoneId = 'Asia/Shanghai',
  }) async {
    final map = await _invokeMap('evaluateStartup', <String, Object?>{
      'entryPoint': entryPoint,
      'defaultLedgerId': defaultLedgerId,
      'timezoneId': timezoneId,
    });
    return V2StartupDecision.fromMap(map);
  }

  @override
  Future<V2SpaceCheckResult> checkUpgradeStorageSpace() async {
    return V2SpaceCheckResult.fromMap(
      await _invokeMap('checkUpgradeStorageSpace'),
    );
  }

  @override
  Future<V2StagedUpgradeResult> stageLegacyUpgrade({
    String? candidateLedgerId,
    String timezoneId = 'Asia/Shanghai',
  }) async {
    return V2StagedUpgradeResult.fromMap(
      await _invokeMap('stageLegacyUpgrade', <String, Object?>{
        'candidateLedgerId': ?candidateLedgerId,
        'timezoneId': timezoneId,
      }),
    );
  }

  @override
  Future<V2MigrationPromotionResult> confirmLegacyUpgrade({
    required String candidateLedgerId,
  }) async {
    return V2MigrationPromotionResult.fromMap(
      await _invokeMap('confirmLegacyUpgrade', <String, Object?>{
        'candidateLedgerId': candidateLedgerId,
      }),
    );
  }

  @override
  Future<V2PostSwitchRecoveryReport> inspectPostSwitchRecovery() async {
    return V2PostSwitchRecoveryReport.fromMap(
      await _invokeMap('inspectPostSwitchRecovery'),
    );
  }

  @override
  Future<V2Snapshot<List<V2Category>>> queryCategories({
    bool includeArchived = false,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryCategories', <String, Object?>{
      'includeArchived': includeArchived,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2Category.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<List<V2Account>>> queryAccounts({
    bool includeArchived = false,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryAccounts', <String, Object?>{
      'includeArchived': includeArchived,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2Account.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<List<V2Budget>>> queryBudgets({
    required String yearMonth,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryBudgets', <String, Object?>{
      'yearMonth': yearMonth,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2Budget.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<List<V2PayeeRule>>> queryPayeeRules({
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryPayeeRules', <String, Object?>{
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2PayeeRule.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<V2AccountOverview>> queryAccountOverview({
    required String asOfDate,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryAccountOverview', <String, Object?>{
      'asOfDate': asOfDate,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => V2AccountOverview.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2Snapshot<V2MonthlySummary>> queryMonthlySummary({
    required String yearMonth,
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryMonthlySummary', <String, Object?>{
      'yearMonth': yearMonth,
      'refundAsOfDate': ?refundAsOfDate,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => V2MonthlySummary.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2Snapshot<V2MonthToDateComparison>> queryMonthToDateComparison({
    required String asOfDate,
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    final map = await _invokeMap(
      'queryMonthToDateComparison',
      <String, Object?>{
        'asOfDate': asOfDate,
        'refundAsOfDate': ?refundAsOfDate,
        'ledgerId': ?ledgerId,
      },
    );
    return V2Snapshot.fromMap(
      map,
      (raw) => V2MonthToDateComparison.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2Snapshot<V2TransactionQueryPage>> queryTransactions({
    V2TransactionQueryFilter filter = const V2TransactionQueryFilter(),
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    final args = <String, Object?>{
      ...filter.toArgsMap(),
      'refundAsOfDate': ?refundAsOfDate,
      'ledgerId': ?ledgerId,
    };
    final map = await _invokeMap('queryTransactions', args);
    return V2Snapshot.fromMap(
      map,
      (raw) => V2TransactionQueryPage.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2Snapshot<List<V2ExpenseWithRefundsItem>>> queryExpenseDetailsByIds({
    required List<String> txIds,
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('queryExpenseDetailsByIds', <String, Object?>{
      'txIds': txIds,
      'refundAsOfDate': ?refundAsOfDate,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2ExpenseWithRefundsItem.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<V2ClassificationDecision>> classifyPreview({
    required V2RuleDirection direction,
    String payee = '',
    String note = '',
    String platform = '',
    String billCategoryHint = '',
    String? manualCategoryId,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('classifyPreview', <String, Object?>{
      'direction': direction.code,
      'payee': payee,
      'note': note,
      'platform': platform,
      'billCategoryHint': billCategoryHint,
      'manualCategoryId': ?manualCategoryId,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => V2ClassificationDecision.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2Snapshot<List<V2ReviewItem>>> listReviewItems({
    V2ReviewItemStatus? status = V2ReviewItemStatus.open,
    bool includeAllStatuses = false,
    String? ledgerId,
  }) async {
    final args = <String, Object?>{
      'ledgerId': ?ledgerId,
    };
    if (includeAllStatuses) {
      args['status'] = null;
    } else if (status != null) {
      args['status'] = status.code;
    }
    final map = await _invokeMap('listReviewItems', args);
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2ReviewItem.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<List<V2SourceLink>>> listSourceLinksForTransaction({
    required String transactionId,
    String? ledgerId,
  }) async {
    final map = await _invokeMap(
      'listSourceLinksForTransaction',
      <String, Object?>{
        'transactionId': transactionId,
        'ledgerId': ?ledgerId,
      },
    );
    return V2Snapshot.fromMap(
      map,
      (raw) => _asMapList(raw).map(V2SourceLink.fromMap).toList(),
    );
  }

  @override
  Future<V2Snapshot<V2StagedImportBatchPreview?>> getStagedBatchPreview({
    required String batchId,
    String? ledgerId,
  }) async {
    final map = await _invokeMap('getStagedBatchPreview', <String, Object?>{
      'batchId': batchId,
      'ledgerId': ?ledgerId,
    });
    return V2Snapshot.fromMap(
      map,
      (raw) => raw == null
          ? null
          : V2StagedImportBatchPreview.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> recordExpense({
    required V2OperationContext ctx,
    required int amountCents,
    String? accountId,
    String? categoryId,
    required int occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String manualOverrides = '',
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final map = await _invokeMap('recordExpense', <String, Object?>{
      ...ctx.toArgsMap(),
      'amountCents': amountCents,
      'accountId': accountId,
      'categoryId': categoryId,
      'occurredAt': occurredAt,
      'occurredTimeEstimated': occurredTimeEstimated,
      'bizDate': ?bizDate,
      'platform': platform,
      'channel': channel,
      'payee': payee,
      'note': note,
      'source': source,
      'manualOverrides': manualOverrides,
      'txId': ?txId,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> recordIncome({
    required V2OperationContext ctx,
    required int amountCents,
    required String accountId,
    String? categoryId,
    required int occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String manualOverrides = '',
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final map = await _invokeMap('recordIncome', <String, Object?>{
      ...ctx.toArgsMap(),
      'amountCents': amountCents,
      'accountId': accountId,
      'categoryId': categoryId,
      'occurredAt': occurredAt,
      'occurredTimeEstimated': occurredTimeEstimated,
      'bizDate': ?bizDate,
      'platform': platform,
      'channel': channel,
      'payee': payee,
      'note': note,
      'source': source,
      'manualOverrides': manualOverrides,
      'txId': ?txId,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> assignAccountToPendingExpense({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    required String accountId,
    int? entryAt,
    String? entryDate,
  }) async {
    final map = await _invokeMap(
      'assignAccountToPendingExpense',
      <String, Object?>{
        ...ctx.toArgsMap(),
        'transactionId': transactionId,
        'expectedRecordVersion': expectedRecordVersion,
        'accountId': accountId,
        'entryAt': ?entryAt,
        'entryDate': ?entryDate,
      },
    );
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransferApplicationResult>> recordTransferApplication({
    required V2OperationContext ctx,
    required String fromAccountId,
    String? toAccountId,
    required int requestedAmountCents,
    required int appliedAt,
    String note = '',
  }) async {
    final map = await _invokeMap(
      'recordTransferApplication',
      <String, Object?>{
        ...ctx.toArgsMap(),
        'fromAccountId': fromAccountId,
        'toAccountId': ?toAccountId,
        'requestedAmountCents': requestedAmountCents,
        'appliedAt': appliedAt,
        'note': note,
      },
    );
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransferApplicationResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> initiateTransfer({
    required V2OperationContext ctx,
    required String fromAccountId,
    required int amountCents,
    required int occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String? txId,
    V2TransferFeeSpec? feeSpec,
  }) async {
    final map = await _invokeMap('initiateTransfer', <String, Object?>{
      ...ctx.toArgsMap(),
      'fromAccountId': fromAccountId,
      'amountCents': amountCents,
      'occurredAt': occurredAt,
      'occurredTimeEstimated': occurredTimeEstimated,
      'bizDate': ?bizDate,
      'platform': platform,
      'channel': channel,
      'payee': payee,
      'note': note,
      'source': source,
      'txId': ?txId,
      if (feeSpec != null) 'feeSpec': feeSpec.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> completeTransfer({
    required V2OperationContext ctx,
    required String transferTxId,
    required int expectedRecordVersion,
    required String toAccountId,
    required int arrivedAt,
    String? arrivalDate,
  }) async {
    final map = await _invokeMap('completeTransfer', <String, Object?>{
      ...ctx.toArgsMap(),
      'transferTxId': transferTxId,
      'expectedRecordVersion': expectedRecordVersion,
      'toAccountId': toAccountId,
      'arrivedAt': arrivedAt,
      'arrivalDate': ?arrivalDate,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> returnTransfer({
    required V2OperationContext ctx,
    required String transferTxId,
    required int expectedRecordVersion,
    required int returnedAt,
    String? returnDate,
  }) async {
    final map = await _invokeMap('returnTransfer', <String, Object?>{
      ...ctx.toArgsMap(),
      'transferTxId': transferTxId,
      'expectedRecordVersion': expectedRecordVersion,
      'returnedAt': returnedAt,
      'returnDate': ?returnDate,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> recordCompletedTransfer({
    required V2OperationContext ctx,
    required String fromAccountId,
    required String toAccountId,
    required int amountCents,
    required int occurredAt,
    int? arrivedAt,
    String? arrivalDate,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String? txId,
    V2TransferFeeSpec? feeSpec,
  }) async {
    final map = await _invokeMap('recordCompletedTransfer', <String, Object?>{
      ...ctx.toArgsMap(),
      'fromAccountId': fromAccountId,
      'toAccountId': toAccountId,
      'amountCents': amountCents,
      'occurredAt': occurredAt,
      'arrivedAt': ?arrivedAt,
      'arrivalDate': ?arrivalDate,
      'occurredTimeEstimated': occurredTimeEstimated,
      'bizDate': ?bizDate,
      'platform': platform,
      'channel': channel,
      'payee': payee,
      'note': note,
      'source': source,
      'txId': ?txId,
      if (feeSpec != null) 'feeSpec': feeSpec.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> recordTransferFee({
    required V2OperationContext ctx,
    required String transferTxId,
    required String accountId,
    required int feeCents,
    required int occurredAt,
    String? bizDate,
    String? categoryId,
    String note = '',
    String source = 'manual',
    String? txId,
  }) async {
    final map = await _invokeMap('recordTransferFee', <String, Object?>{
      ...ctx.toArgsMap(),
      'transferTxId': transferTxId,
      'accountId': accountId,
      'feeCents': feeCents,
      'occurredAt': occurredAt,
      'bizDate': ?bizDate,
      'categoryId': ?categoryId,
      'note': note,
      'source': source,
      'txId': ?txId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> recordRefund({
    required V2OperationContext ctx,
    required String originalTxId,
    required int amountCents,
    required String accountId,
    required int refundedAt,
    String? refundEntryDate,
    String platform = '',
    String channel = '',
    String payee = '',
    String note = '',
    String source = 'manual',
    String? txId,
  }) async {
    final map = await _invokeMap('recordRefund', <String, Object?>{
      ...ctx.toArgsMap(),
      'originalTxId': originalTxId,
      'amountCents': amountCents,
      'accountId': accountId,
      'refundedAt': refundedAt,
      'refundEntryDate': ?refundEntryDate,
      'platform': platform,
      'channel': channel,
      'payee': payee,
      'note': note,
      'source': source,
      'txId': ?txId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> editTransaction({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    V2FieldPatch<int> amountCents = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> accountId = const V2FieldPatch.unchanged(),
    V2FieldPatch<int> occurredAt = const V2FieldPatch.unchanged(),
    V2FieldPatch<bool> occurredTimeEstimated = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> bizDate = const V2FieldPatch.unchanged(),
    V2FieldPatch<String?> categoryId = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> platform = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> channel = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> payee = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> note = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> manualOverrides = const V2FieldPatch.unchanged(),
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final args = <String, Object?>{
      ...ctx.toArgsMap(),
      'transactionId': transactionId,
      'expectedRecordVersion': expectedRecordVersion,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    };
    _putPatch(args, 'amountCents', amountCents);
    _putPatch(args, 'accountId', accountId);
    _putPatch(args, 'occurredAt', occurredAt);
    _putPatch(args, 'occurredTimeEstimated', occurredTimeEstimated);
    _putPatch(args, 'bizDate', bizDate);
    _putPatch(args, 'categoryId', categoryId);
    _putPatch(args, 'platform', platform);
    _putPatch(args, 'channel', channel);
    _putPatch(args, 'payee', payee);
    _putPatch(args, 'note', note);
    _putPatch(args, 'manualOverrides', manualOverrides);
    final map = await _invokeMap('editTransaction', args);
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> voidTransaction({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    bool voidLinkedFees = false,
  }) async {
    final map = await _invokeMap('voidTransaction', <String, Object?>{
      ...ctx.toArgsMap(),
      'transactionId': transactionId,
      'expectedRecordVersion': expectedRecordVersion,
      'voidLinkedFees': voidLinkedFees,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2TransactionWriteResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2Account>> createAccount({
    required V2OperationContext ctx,
    required String name,
    String iconName = 'wallet',
    int colorValue = 0xFF2E7D6B,
    int initialBalanceCents = 0,
    int sortOrder = 0,
    String? accountId,
  }) async {
    final map = await _invokeMap('createAccount', <String, Object?>{
      ...ctx.toArgsMap(),
      'name': name,
      'iconName': iconName,
      'colorValue': colorValue,
      'initialBalanceCents': initialBalanceCents,
      'sortOrder': sortOrder,
      'accountId': ?accountId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Account.fromMap(_asMap(_asMap(raw)['account'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Account>> updateAccount({
    required V2OperationContext ctx,
    required String accountId,
    required String name,
    required String iconName,
    required int colorValue,
    required int initialBalanceCents,
    required int sortOrder,
  }) async {
    final map = await _invokeMap('updateAccount', <String, Object?>{
      ...ctx.toArgsMap(),
      'accountId': accountId,
      'name': name,
      'iconName': iconName,
      'colorValue': colorValue,
      'initialBalanceCents': initialBalanceCents,
      'sortOrder': sortOrder,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Account.fromMap(_asMap(_asMap(raw)['account'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Account>> archiveAccount({
    required V2OperationContext ctx,
    required String accountId,
    bool archived = true,
  }) async {
    final map = await _invokeMap('archiveAccount', <String, Object?>{
      ...ctx.toArgsMap(),
      'accountId': accountId,
      'archived': archived,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Account.fromMap(_asMap(_asMap(raw)['account'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Account>> setAccountInitialBalance({
    required V2OperationContext ctx,
    required String accountId,
    required int initialBalanceCents,
  }) async {
    final map = await _invokeMap('setAccountInitialBalance', <String, Object?>{
      ...ctx.toArgsMap(),
      'accountId': accountId,
      'initialBalanceCents': initialBalanceCents,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Account.fromMap(_asMap(_asMap(raw)['account'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Category>> createCategory({
    required V2OperationContext ctx,
    required String name,
    required V2CategoryType type,
    String iconName = 'category',
    int colorValue = 0xFF2E7D6B,
    int sortOrder = 0,
    String? categoryId,
  }) async {
    final map = await _invokeMap('createCategory', <String, Object?>{
      ...ctx.toArgsMap(),
      'name': name,
      'type': type.code,
      'iconName': iconName,
      'colorValue': colorValue,
      'sortOrder': sortOrder,
      'categoryId': ?categoryId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Category.fromMap(_asMap(_asMap(raw)['category'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Category>> updateCategory({
    required V2OperationContext ctx,
    required String categoryId,
    required String name,
    required String iconName,
    required int colorValue,
    required int sortOrder,
  }) async {
    final map = await _invokeMap('updateCategory', <String, Object?>{
      ...ctx.toArgsMap(),
      'categoryId': categoryId,
      'name': name,
      'iconName': iconName,
      'colorValue': colorValue,
      'sortOrder': sortOrder,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Category.fromMap(_asMap(_asMap(raw)['category'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Category>> archiveCategory({
    required V2OperationContext ctx,
    required String categoryId,
    bool archived = true,
  }) async {
    final map = await _invokeMap('archiveCategory', <String, Object?>{
      ...ctx.toArgsMap(),
      'categoryId': categoryId,
      'archived': archived,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Category.fromMap(_asMap(_asMap(raw)['category'])),
    );
  }

  @override
  Future<V2WriteOutcome<V2Budget>> upsertBudget({
    required V2OperationContext ctx,
    required String yearMonth,
    required String categoryId,
    required int amountCents,
    String? budgetId,
  }) async {
    final map = await _invokeMap('upsertBudget', <String, Object?>{
      ...ctx.toArgsMap(),
      'yearMonth': yearMonth,
      'categoryId': categoryId,
      'amountCents': amountCents,
      'budgetId': ?budgetId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2Budget.fromMap(_asMap(_asMap(raw)['budget'])),
    );
  }

  @override
  Future<V2WriteOutcome<bool>> deleteBudget({
    required V2OperationContext ctx,
    required String yearMonth,
    required String categoryId,
  }) async {
    final map = await _invokeMap('deleteBudget', <String, Object?>{
      ...ctx.toArgsMap(),
      'yearMonth': yearMonth,
      'categoryId': categoryId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => _asMap(raw)['deleted'] == true,
    );
  }

  @override
  Future<V2WriteOutcome<V2PayeeRule>> upsertPayeeRule({
    required V2OperationContext ctx,
    required V2RuleDirection direction,
    required String payeeKeyword,
    required String categoryId,
    String defaultNote = '',
    bool preserveExistingDefaultNote = false,
    String? ruleId,
  }) async {
    final map = await _invokeMap('upsertPayeeRule', <String, Object?>{
      ...ctx.toArgsMap(),
      'direction': direction.code,
      'payeeKeyword': payeeKeyword,
      'categoryId': categoryId,
      'defaultNote': defaultNote,
      'preserveExistingDefaultNote': preserveExistingDefaultNote,
      'ruleId': ?ruleId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2PayeeRule.fromMap(_asMap(_asMap(raw)['rule'])),
    );
  }

  @override
  Future<V2WriteOutcome<bool>> deletePayeeRule({
    required V2OperationContext ctx,
    required String ruleId,
  }) async {
    final map = await _invokeMap('deletePayeeRule', <String, Object?>{
      ...ctx.toArgsMap(),
      'ruleId': ruleId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => _asMap(raw)['deleted'] == true,
    );
  }

  @override
  Future<V2WriteOutcome<V2IngestionResult>> ingestClue({
    required V2OperationContext ctx,
    required V2ClueSourceKind sourceKind,
    V2SourceEventType eventType = V2SourceEventType.payment,
    V2TxKind? txKind,
    int? amountCents,
    int? occurredAt,
    bool occurredTimeEstimated = false,
    String? bizDate,
    String platform = '',
    String platformAccountScope = '',
    String channel = '',
    String payee = '',
    String? accountId,
    String? manualCategoryId,
    String billCategoryHint = '',
    String note = '',
    String externalBusinessId = '',
    String relatedBusinessId = '',
    String? relatedTxId,
    String fileFingerprint = '',
    int? rowIndex,
    String rawStatus = '',
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final map = await _invokeMap('ingestClue', <String, Object?>{
      ...ctx.toArgsMap(),
      'sourceKind': sourceKind.code,
      'eventType': eventType.code,
      if (txKind != null) 'txKind': txKind.code,
      'amountCents': ?amountCents,
      'occurredAt': ?occurredAt,
      'occurredTimeEstimated': occurredTimeEstimated,
      'bizDate': ?bizDate,
      'platform': platform,
      'platformAccountScope': platformAccountScope,
      'channel': channel,
      'payee': payee,
      'accountId': ?accountId,
      'manualCategoryId': ?manualCategoryId,
      'billCategoryHint': billCategoryHint,
      'note': note,
      'externalBusinessId': externalBusinessId,
      'relatedBusinessId': relatedBusinessId,
      'relatedTxId': ?relatedTxId,
      'fileFingerprint': fileFingerprint,
      'rowIndex': ?rowIndex,
      'rawStatus': rawStatus,
      'txId': ?txId,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2IngestionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveAsSame({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required String targetTxId,
    required int expectedTargetTxVersion,
    String? assignAccountId,
    int? entryAt,
    String? entryDate,
    V2FieldPatch<String?> chosenCategoryId = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> chosenPayee = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> chosenNote = const V2FieldPatch.unchanged(),
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final args = <String, Object?>{
      ...ctx.toArgsMap(),
      'reviewItemId': reviewItemId,
      'expectedReviewVersion': expectedReviewVersion,
      'targetTxId': targetTxId,
      'expectedTargetTxVersion': expectedTargetTxVersion,
      'assignAccountId': ?assignAccountId,
      'entryAt': ?entryAt,
      'entryDate': ?entryDate,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    };
    _putPatch(args, 'chosenCategoryId', chosenCategoryId);
    _putPatch(args, 'chosenPayee', chosenPayee);
    _putPatch(args, 'chosenNote', chosenNote);
    final map = await _invokeMap('resolveAsSame', args);
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ReviewResolutionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveAsSeparate({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    String? accountId,
    String? categoryId,
    int? occurredAt,
    String? bizDate,
    String? payee,
    String? note,
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final map = await _invokeMap('resolveAsSeparate', <String, Object?>{
      ...ctx.toArgsMap(),
      'reviewItemId': reviewItemId,
      'expectedReviewVersion': expectedReviewVersion,
      'accountId': ?accountId,
      'categoryId': ?categoryId,
      'occurredAt': ?occurredAt,
      'bizDate': ?bizDate,
      'payee': ?payee,
      'note': ?note,
      'txId': ?txId,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ReviewResolutionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2GroupPairingResult>> resolveGroupPairing({
    required V2OperationContext ctx,
    required List<V2GroupPairingAssignment> assignments,
  }) async {
    final map = await _invokeMap('resolveGroupPairing', <String, Object?>{
      ...ctx.toArgsMap(),
      'assignments': assignments.map((e) => e.toMap()).toList(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2GroupPairingResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveMissingAccount({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required int expectedTxVersion,
    required String accountId,
    int? entryAt,
    String? entryDate,
  }) async {
    final map = await _invokeMap('resolveMissingAccount', <String, Object?>{
      ...ctx.toArgsMap(),
      'reviewItemId': reviewItemId,
      'expectedReviewVersion': expectedReviewVersion,
      'expectedTxVersion': expectedTxVersion,
      'accountId': accountId,
      'entryAt': ?entryAt,
      'entryDate': ?entryDate,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ReviewResolutionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveAmbiguousClue({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required V2TxKind txKind,
    required int amountCents,
    String? accountId,
    required int occurredAt,
    String? bizDate,
    String? categoryId,
    String? payee,
    String? note,
    String? relatedTxId,
    String? txId,
    V2PayeeRuleUpsertDraft? rememberRule,
  }) async {
    final map = await _invokeMap('resolveAmbiguousClue', <String, Object?>{
      ...ctx.toArgsMap(),
      'reviewItemId': reviewItemId,
      'expectedReviewVersion': expectedReviewVersion,
      'txKind': txKind.code,
      'amountCents': amountCents,
      'accountId': accountId,
      'occurredAt': occurredAt,
      'bizDate': ?bizDate,
      'categoryId': ?categoryId,
      'payee': ?payee,
      'note': ?note,
      'relatedTxId': ?relatedTxId,
      'txId': ?txId,
      if (rememberRule != null) 'rememberRule': rememberRule.toMap(),
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ReviewResolutionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> ignoreReviewItem({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    bool recordIgnoredSourceLink = true,
  }) async {
    final map = await _invokeMap('ignoreReviewItem', <String, Object?>{
      ...ctx.toArgsMap(),
      'reviewItemId': reviewItemId,
      'expectedReviewVersion': expectedReviewVersion,
      'recordIgnoredSourceLink': recordIgnoredSourceLink,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ReviewResolutionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> resolveVoidedReappeared({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    required bool repostAsNewTransaction,
    String? accountId,
    String? categoryId,
    String? newTxId,
  }) async {
    final map = await _invokeMap('resolveVoidedReappeared', <String, Object?>{
      ...ctx.toArgsMap(),
      'reviewItemId': reviewItemId,
      'expectedReviewVersion': expectedReviewVersion,
      'repostAsNewTransaction': repostAsNewTransaction,
      'accountId': ?accountId,
      'categoryId': ?categoryId,
      'newTxId': ?newTxId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ReviewResolutionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2StagedImportBatchPreview>> stageAndPreviewImport({
    required V2OperationContext ctx,
    required V2BillPlatformKind platform,
    required String fileName,
    required String fileFingerprint,
    required List<V2RawBillRowInput> rows,
    String? batchId,
    String platformAccountScope = '',
  }) async {
    final map = await _invokeMap('stageAndPreviewImport', <String, Object?>{
      ...ctx.toArgsMap(),
      'platform': platform.code,
      'fileName': fileName,
      'fileFingerprint': fileFingerprint,
      'rows': rows.map((e) => e.toMap()).toList(),
      'batchId': ?batchId,
      'platformAccountScope': platformAccountScope,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2StagedImportBatchPreview.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2ImportCommitResult>> confirmImportBatch({
    required V2OperationContext ctx,
    required String batchId,
    required int expectedPreviewRevision,
    List<V2ImportRowOverride> overrides = const [],
    bool allowCommitWhenUnrelatedRevisionChanged = true,
  }) async {
    final map = await _invokeMap('confirmImportBatch', <String, Object?>{
      ...ctx.toArgsMap(),
      'batchId': batchId,
      'expectedPreviewRevision': expectedPreviewRevision,
      'overrides': overrides.map((e) => e.toMap()).toList(),
      'allowCommitWhenUnrelatedRevisionChanged':
          allowCommitWhenUnrelatedRevisionChanged,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2ImportCommitResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2WriteOutcome<V2CancelImportBatchResult>> cancelImportBatch({
    required V2OperationContext ctx,
    required String batchId,
  }) async {
    final map = await _invokeMap('cancelImportBatch', <String, Object?>{
      ...ctx.toArgsMap(),
      'batchId': batchId,
    });
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2CancelImportBatchResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2HistoricalCorrectionPreview> previewConvertLegacyIncomeToRefund({
    required String legacyIncomeTxId,
    required int expectedLegacyIncomeVersion,
    required String originalExpenseTxId,
    String? newRefundTxId,
    String? ledgerId,
  }) async {
    final map = await _invokeMap(
      'previewConvertLegacyIncomeToRefund',
      <String, Object?>{
        'legacyIncomeTxId': legacyIncomeTxId,
        'expectedLegacyIncomeVersion': expectedLegacyIncomeVersion,
        'originalExpenseTxId': originalExpenseTxId,
        'newRefundTxId': ?newRefundTxId,
        'ledgerId': ?ledgerId,
      },
    );
    return V2HistoricalCorrectionPreview.fromMap(map);
  }

  @override
  Future<V2WriteOutcome<V2HistoricalCorrectionResult>>
      applyConvertLegacyIncomeToRefund({
    required V2OperationContext ctx,
    required String legacyIncomeTxId,
    required int expectedLegacyIncomeVersion,
    required String originalExpenseTxId,
    String? newRefundTxId,
  }) async {
    final map = await _invokeMap(
      'applyConvertLegacyIncomeToRefund',
      <String, Object?>{
        ...ctx.toArgsMap(),
        'legacyIncomeTxId': legacyIncomeTxId,
        'expectedLegacyIncomeVersion': expectedLegacyIncomeVersion,
        'originalExpenseTxId': originalExpenseTxId,
        'newRefundTxId': ?newRefundTxId,
      },
    );
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2HistoricalCorrectionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2HistoricalCorrectionPreview>
      previewConvertLegacyExpensePairToTransfer({
    required String outgoingExpenseTxId,
    required int expectedOutgoingVersion,
    String? incomingIncomeTxId,
    int? expectedIncomingVersion,
    required String toAccountId,
    int feeCents = 0,
    String? newTransferTxId,
    String? ledgerId,
  }) async {
    final map = await _invokeMap(
      'previewConvertLegacyExpensePairToTransfer',
      <String, Object?>{
        'outgoingExpenseTxId': outgoingExpenseTxId,
        'expectedOutgoingVersion': expectedOutgoingVersion,
        'incomingIncomeTxId': ?incomingIncomeTxId,
        'expectedIncomingVersion': ?expectedIncomingVersion,
        'toAccountId': toAccountId,
        'feeCents': feeCents,
        'newTransferTxId': ?newTransferTxId,
        'ledgerId': ?ledgerId,
      },
    );
    return V2HistoricalCorrectionPreview.fromMap(map);
  }

  @override
  Future<V2WriteOutcome<V2HistoricalCorrectionResult>>
      applyConvertLegacyExpensePairToTransfer({
    required V2OperationContext ctx,
    required String outgoingExpenseTxId,
    required int expectedOutgoingVersion,
    String? incomingIncomeTxId,
    int? expectedIncomingVersion,
    required String toAccountId,
    int feeCents = 0,
    String? newTransferTxId,
  }) async {
    final map = await _invokeMap(
      'applyConvertLegacyExpensePairToTransfer',
      <String, Object?>{
        ...ctx.toArgsMap(),
        'outgoingExpenseTxId': outgoingExpenseTxId,
        'expectedOutgoingVersion': expectedOutgoingVersion,
        'incomingIncomeTxId': ?incomingIncomeTxId,
        'expectedIncomingVersion': ?expectedIncomingVersion,
        'toAccountId': toAccountId,
        'feeCents': feeCents,
        'newTransferTxId': ?newTransferTxId,
      },
    );
    return V2WriteOutcome.fromMap(
      map,
      (raw) => V2HistoricalCorrectionResult.fromMap(_asMap(raw)),
    );
  }

  @override
  Future<V2BackupExportResult> exportActiveLedgerJson({
    String? ledgerId,
  }) async {
    final map = await _invokeMap('exportActiveLedgerJson', <String, Object?>{
      'ledgerId': ?ledgerId,
    });
    return V2BackupExportResult.fromMap(map);
  }

  @override
  Future<V2BackupPrecheckReport> precheckBackupJson({
    required String jsonText,
    String defaultTimezoneId = 'Asia/Shanghai',
  }) async {
    final map = await _invokeMap('precheckBackupJson', <String, Object?>{
      'jsonText': jsonText,
      'defaultTimezoneId': defaultTimezoneId,
    });
    return V2BackupPrecheckReport.fromMap(map);
  }

  @override
  Future<V2RestoreStagingPreview> stageRestorePreview({
    required String jsonText,
    String? candidateLedgerId,
    String defaultTimezoneId = 'Asia/Shanghai',
  }) async {
    final map = await _invokeMap('stageRestorePreview', <String, Object?>{
      'jsonText': jsonText,
      'candidateLedgerId': ?candidateLedgerId,
      'defaultTimezoneId': defaultTimezoneId,
    });
    return V2RestoreStagingPreview.fromMap(map);
  }

  @override
  Future<V2RestoreCommitResult> commitRestore({
    required String candidateLedgerId,
  }) async {
    final map = await _invokeMap('commitRestore', <String, Object?>{
      'candidateLedgerId': candidateLedgerId,
    });
    return V2RestoreCommitResult.fromMap(map);
  }

  @override
  Future<V2RestoreCancelResult> cancelRestore({
    required String candidateLedgerId,
  }) async {
    final map = await _invokeMap('cancelRestore', <String, Object?>{
      'candidateLedgerId': candidateLedgerId,
    });
    return V2RestoreCancelResult.fromMap(map);
  }
}
