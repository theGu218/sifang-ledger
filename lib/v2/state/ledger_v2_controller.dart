import 'package:flutter/foundation.dart';
import 'package:sifang_ledger/v2/bridge/ledger_v2_client.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';

/// 新保存的交易不在当前明细筛选条件下时的提示模型（T14）。
class V2SavedOutsideFilterNotice {
  const V2SavedOutsideFilterNotice({
    required this.transaction,
    required this.message,
  });

  final V2Transaction transaction;
  final String message;
}

/// 写操作执行回执，明确区分「写入成功」与「后续界面刷新是否失败」。
class V2ActionResult<T> {
  const V2ActionResult({
    required this.outcome,
    this.refreshError,
    this.savedOutsideFilter = false,
  });

  final V2WriteOutcome<T> outcome;

  /// 若写入已落库但随后的界面刷新报错，这里保存刷新错误文案，绝不触发二次写入。
  final String? refreshError;

  /// 若本次保存的交易不符合当前明细页筛选条件，标记为 true 以弹出「已保存，当前筛选下不可见」。
  final bool savedOutsideFilter;
}

/// 洞察视图周期模式：默认「本月至今」，支持切「整月」查历史。
enum V2InsightsPeriodMode {
  monthToDate('本月至今'),
  fullMonth('整月视图');

  const V2InsightsPeriodMode(this.label);
  final String label;
}

/// Flutter v2 账本状态控制器：统一管理启动门禁、代次、幂等防连点与查询防竞态。
class LedgerV2Controller extends ChangeNotifier {
  LedgerV2Controller(
    this.client, {
    DateTime Function()? nowProvider,
  }) : _nowProvider = nowProvider ?? DateTime.now {
    _selectedMonth = V2Dates.currentYearMonth(_nowProvider());
  }

  final ILedgerV2Client client;
  final DateTime Function() _nowProvider;

  DateTime get now => _nowProvider();
  String get todayYmd => V2Dates.todayYmd(now);

  // ---- 启动门禁与账本代次 ----
  V2StartupDecision? _startupDecision;
  V2StartupDecision? get startupDecision => _startupDecision;

  bool _initializing = false;
  bool get initializing => _initializing;

  String? _startupError;
  String? get startupError => _startupError;

  String get activeLedgerId =>
      _startupDecision?.activeLedgerState?.activeLedgerId ?? '';
  int get switchGeneration =>
      _startupDecision?.activeLedgerState?.switchGeneration ?? 0;
  int _revision = 0;
  int get revision => _revision;

  bool get isReady =>
      _startupDecision != null &&
      _startupDecision!.formalWriteAllowed &&
      _startupDecision!.activeLedgerState != null;

  // ---- 视图周期与筛选 ----
  late String _selectedMonth;
  String get selectedMonth => _selectedMonth;

  V2InsightsPeriodMode _insightsMode = V2InsightsPeriodMode.monthToDate;
  V2InsightsPeriodMode get insightsMode => _insightsMode;

  V2TransactionQueryFilter _txFilter = const V2TransactionQueryFilter();
  V2TransactionQueryFilter get txFilter => _txFilter;

  // ---- 独立快照与分模块加载/错误状态 ----
  List<V2Category> _categories = const [];
  List<V2Category> get categories => _categories;
  List<V2Category> get activeExpenseCategories => _categories
      .where((c) => !c.archived && c.type == V2CategoryType.expense)
      .toList();
  List<V2Category> get activeIncomeCategories => _categories
      .where((c) => !c.archived && c.type == V2CategoryType.income)
      .toList();

  List<V2Account> _accounts = const [];
  List<V2Account> get accounts => _accounts;
  List<V2Account> get activeAccounts =>
      _accounts.where((a) => !a.archived).toList();

  List<V2Budget> _budgets = const [];
  List<V2Budget> get budgets => _budgets;

  List<V2PayeeRule> _payeeRules = const [];
  List<V2PayeeRule> get payeeRules => _payeeRules;

  V2AccountOverview? _accountOverview;
  V2AccountOverview? get accountOverview => _accountOverview;

  V2MonthlySummary? _monthlySummary;
  V2MonthlySummary? get monthlySummary => _monthlySummary;

  V2MonthToDateComparison? _mtdComparison;
  V2MonthToDateComparison? get mtdComparison => _mtdComparison;

  V2TransactionQueryPage? _transactionPage;
  V2TransactionQueryPage? get transactionPage => _transactionPage;

  List<V2ReviewItem> _openReviews = const [];
  List<V2ReviewItem> get openReviews => _openReviews;
  int get openReviewCount => _openReviews.length;

  bool _loadingTransactions = false;
  bool get loadingTransactions => _loadingTransactions;
  String? _transactionsError;
  String? get transactionsError => _transactionsError;

  bool _loadingInsights = false;
  bool get loadingInsights => _loadingInsights;
  String? _insightsError;
  String? get insightsError => _insightsError;

  bool _loadingOverview = false;
  bool get loadingOverview => _loadingOverview;
  String? _overviewError;
  String? get overviewError => _overviewError;

  String? _pendingRefreshWarning;
  String? get pendingRefreshWarning => _pendingRefreshWarning;

  V2SavedOutsideFilterNotice? _savedOutsideFilterNotice;
  V2SavedOutsideFilterNotice? get savedOutsideFilterNotice =>
      _savedOutsideFilterNotice;

  // ---- 防重复提交与单调查询令牌 ----
  final Set<String> _inFlightOperationIds = <String>{};
  int _opCounter = 0;
  int _txQueryToken = 0;
  int _insightsQueryToken = 0;
  int _overviewQueryToken = 0;
  bool _disposed = false;

  void _safeNotify() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    super.dispose();
  }

  /// 生成唯一操作编号（同一表单重复点击应复用由表单生成的同一个 operationId）。
  String generateOperationId(String prefix) {
    _opCounter++;
    return '${prefix}_${now.millisecondsSinceEpoch}_$_opCounter';
  }

  bool isOperationInFlight(String operationId) =>
      _inFlightOperationIds.contains(operationId);

  V2OperationContext buildOpContext(String operationId, {String? payloadHash}) {
    if (!isReady) {
      throw const V2BridgeException(
        'STARTUP_GATE_BLOCKED',
        '账本尚未进入可写状态',
      );
    }
    return V2OperationContext(
      ledgerId: activeLedgerId,
      expectedGeneration: switchGeneration,
      operationId: operationId,
      payloadHash: payloadHash,
    );
  }

  void clearSavedOutsideFilterNotice() {
    if (_savedOutsideFilterNotice != null) {
      _savedOutsideFilterNotice = null;
      _safeNotify();
    }
  }

  void clearPendingRefreshWarning() {
    if (_pendingRefreshWarning != null) {
      _pendingRefreshWarning = null;
      _safeNotify();
    }
  }

  /// 应用启动或切回前台时重新判定门禁，并在可写时刷新全量视图。
  Future<void> initialize() async {
    _initializing = true;
    _startupError = null;
    _safeNotify();
    try {
      final decision = await client.evaluateStartup();
      _startupDecision = decision;
      if (decision.currentRevision != null) {
        _revision = decision.currentRevision!;
      }
      _initializing = false;
      _safeNotify();
      if (isReady) {
        await refreshAll();
      }
    } catch (e) {
      _initializing = false;
      _startupError = _readableError(e);
      _safeNotify();
    }
  }

  /// 刷新全部主视图快照（元表、待核对、账户总览、洞察、明细）。
  Future<void> refreshAll() async {
    if (!isReady) return;
    _pendingRefreshWarning = null;
    await Future.wait<void>([
      refreshMetadata(),
      refreshAccountOverview(),
      refreshInsights(),
      refreshTransactions(),
    ]);
  }

  /// 刷新分类、账户、预算、规则与待核对计数。
  Future<void> refreshMetadata() async {
    if (!isReady) return;
    try {
      final results = await Future.wait<Object?>([
        client.queryCategories(includeArchived: true),
        client.queryAccounts(includeArchived: true),
        client.queryBudgets(yearMonth: _selectedMonth),
        client.queryPayeeRules(),
        client.listReviewItems(status: V2ReviewItemStatus.open),
      ]);
      final cats = results[0] as V2Snapshot<List<V2Category>>;
      final accs = results[1] as V2Snapshot<List<V2Account>>;
      final buds = results[2] as V2Snapshot<List<V2Budget>>;
      final rules = results[3] as V2Snapshot<List<V2PayeeRule>>;
      final reviews = results[4] as V2Snapshot<List<V2ReviewItem>>;
      _categories = cats.data;
      _accounts = accs.data;
      _budgets = buds.data;
      _payeeRules = rules.data;
      _openReviews = reviews.data;
      _syncRevision(cats.revision);
      _safeNotify();
    } catch (e) {
      _pendingRefreshWarning = '基础信息刷新失败：${_readableError(e)}';
      _safeNotify();
      rethrow;
    }
  }

  Future<void> refreshAccountOverview({String? asOfDate}) async {
    if (!isReady) return;
    final token = ++_overviewQueryToken;
    _loadingOverview = true;
    _overviewError = null;
    _safeNotify();
    try {
      final snap = await client.queryAccountOverview(
        asOfDate: asOfDate ?? todayYmd,
      );
      if (token != _overviewQueryToken) return;
      _accountOverview = snap.data;
      _syncRevision(snap.revision);
      _loadingOverview = false;
      _safeNotify();
    } catch (e) {
      if (token != _overviewQueryToken) return;
      _loadingOverview = false;
      _overviewError = _readableError(e);
      _safeNotify();
      rethrow;
    }
  }

  Future<void> refreshInsights() async {
    if (!isReady) return;
    final token = ++_insightsQueryToken;
    final targetMonth = _selectedMonth;
    final currentYm = V2Dates.currentYearMonth(now);
    final asOf = targetMonth == currentYm
        ? todayYmd
        : V2Dates.monthEnd(targetMonth);
    _loadingInsights = true;
    _insightsError = null;
    _safeNotify();
    try {
      final summaryFuture = client.queryMonthlySummary(yearMonth: targetMonth);
      final mtdFuture = client.queryMonthToDateComparison(
        asOfDate: asOf,
        refundAsOfDate: asOf,
      );
      final summarySnap = await summaryFuture;
      final mtdSnap = await mtdFuture;
      if (token != _insightsQueryToken) return; // 丢弃过期切月响应
      _monthlySummary = summarySnap.data;
      _mtdComparison = mtdSnap.data;
      _syncRevision(summarySnap.revision);
      _loadingInsights = false;
      _safeNotify();
    } catch (e) {
      if (token != _insightsQueryToken) return;
      _loadingInsights = false;
      _insightsError = _readableError(e);
      _safeNotify();
      rethrow;
    }
  }

  Future<void> refreshTransactions() async {
    if (!isReady) return;
    final token = ++_txQueryToken;
    final effectiveFilter = _effectiveTransactionFilter();
    _loadingTransactions = true;
    _transactionsError = null;
    _safeNotify();
    try {
      final snap = await client.queryTransactions(filter: effectiveFilter);
      if (token != _txQueryToken) return; // 连续搜索/切月时丢弃过期返回
      _transactionPage = snap.data;
      _syncRevision(snap.revision);
      _loadingTransactions = false;
      _safeNotify();
    } catch (e) {
      if (token != _txQueryToken) return;
      _loadingTransactions = false;
      _transactionsError = _readableError(e);
      _safeNotify();
      rethrow;
    }
  }

  V2TransactionQueryFilter _effectiveTransactionFilter() {
    if (_txFilter.txIds != null) return _txFilter;
    return _txFilter.copyWith(
      startDate: _txFilter.startDate ?? V2Dates.monthStart(_selectedMonth),
      endDate: _txFilter.endDate ?? V2Dates.monthEnd(_selectedMonth),
    );
  }

  void _syncRevision(int nextRev) {
    if (nextRev > _revision) _revision = nextRev;
  }

  // ---- 周期切换与筛选 ----

  Future<void> setSelectedMonth(String yearMonth) async {
    if (_selectedMonth == yearMonth) return;
    _selectedMonth = yearMonth;
    // 切换非当月时自动切换到整月视图；回到当月默认本月至今。
    _insightsMode = yearMonth == V2Dates.currentYearMonth(now)
        ? V2InsightsPeriodMode.monthToDate
        : V2InsightsPeriodMode.fullMonth;
    _txFilter = _txFilter.copyWith(startDate: null, endDate: null, txIds: null);
    _savedOutsideFilterNotice = null;
    _safeNotify();
    await Future.wait<void>([
      _ignoreError(refreshMetadata),
      _ignoreError(refreshInsights),
      _ignoreError(refreshTransactions),
    ]);
  }

  void setInsightsPeriodMode(V2InsightsPeriodMode mode) {
    if (_insightsMode == mode) return;
    _insightsMode = mode;
    _safeNotify();
  }

  Future<void> updateTransactionFilter(V2TransactionQueryFilter next) async {
    _txFilter = next;
    _savedOutsideFilterNotice = null;
    _safeNotify();
    await _ignoreError(refreshTransactions);
  }

  Future<void> resetTransactionFilters({String? jumpToMonth}) async {
    if (jumpToMonth != null) {
      _selectedMonth = jumpToMonth;
    }
    _txFilter = const V2TransactionQueryFilter();
    _savedOutsideFilterNotice = null;
    _safeNotify();
    await Future.wait<void>([
      _ignoreError(refreshInsights),
      _ignoreError(refreshTransactions),
    ]);
  }

  /// 一键跳转到刚保存但不满足原筛选条件的那笔交易（T14）。
  Future<void> jumpToSavedTransaction(V2Transaction tx) async {
    final ym = V2Dates.yearMonthOf(tx.bizDate);
    _selectedMonth = ym;
    _txFilter = const V2TransactionQueryFilter();
    _savedOutsideFilterNotice = null;
    _safeNotify();
    await Future.wait<void>([
      _ignoreError(refreshInsights),
      _ignoreError(refreshTransactions),
    ]);
  }

  // ---- 统一写操作执行包装（先保提交不重复，再做可失败的界面刷新） ----

  Future<V2ActionResult<T>> runIdempotentAction<T>({
    required String operationId,
    required Future<V2WriteOutcome<T>> Function(V2OperationContext ctx) execute,
    V2Transaction? Function(T data)? extractSavedTransaction,
  }) async {
    if (_inFlightOperationIds.contains(operationId)) {
      throw const V2BridgeException('IN_FLIGHT', '正在保存中，请勿重复提交');
    }
    final ctx = buildOpContext(operationId);
    _inFlightOperationIds.add(operationId);
    _safeNotify();

    late final V2WriteOutcome<T> outcome;
    try {
      outcome = await execute(ctx);
      _syncRevision(outcome.revision);
    } finally {
      _inFlightOperationIds.remove(operationId);
      _safeNotify();
    }

    // 写入已成功落库。后续刷新失败绝不视为写入失败，也绝不触发重放写库。
    String? refreshError;
    try {
      await refreshAll();
    } catch (e) {
      refreshError = _readableError(e);
      _pendingRefreshWarning = '账目已保存，但页面刷新失败：$refreshError';
    }

    var outsideFilter = false;
    final savedTx = extractSavedTransaction?.call(outcome.data);
    if (savedTx != null &&
        savedTx.status != V2TxStatus.voided &&
        refreshError == null) {
      final visible = _transactionPage?.items
              .any((item) => item.transaction.id == savedTx.id) ??
          false;
      final isFilteredOrOtherMonth = _txFilter.hasActiveFilters ||
          V2Dates.yearMonthOf(savedTx.bizDate) != _selectedMonth;
      if (!visible && isFilteredOrOtherMonth) {
        outsideFilter = true;
        _savedOutsideFilterNotice = V2SavedOutsideFilterNotice(
          transaction: savedTx,
          message: '已保存，当前筛选下不可见',
        );
      }
    }
    _safeNotify();
    return V2ActionResult<T>(
      outcome: outcome,
      refreshError: refreshError,
      savedOutsideFilter: outsideFilter,
    );
  }

  /// 记支出（支持缺账户的 pending_account）。
  Future<V2ActionResult<V2TransactionWriteResult>> recordExpense({
    required String operationId,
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
    V2PayeeRuleUpsertDraft? rememberRule,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.recordExpense(
          ctx: ctx,
          amountCents: amountCents,
          accountId: accountId,
          categoryId: categoryId,
          occurredAt: occurredAt,
          occurredTimeEstimated: occurredTimeEstimated,
          bizDate: bizDate,
          platform: platform,
          channel: channel,
          payee: payee,
          note: note,
          source: source,
          rememberRule: rememberRule,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> recordIncome({
    required String operationId,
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
    V2PayeeRuleUpsertDraft? rememberRule,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.recordIncome(
          ctx: ctx,
          amountCents: amountCents,
          accountId: accountId,
          categoryId: categoryId,
          occurredAt: occurredAt,
          occurredTimeEstimated: occurredTimeEstimated,
          bizDate: bizDate,
          platform: platform,
          channel: channel,
          payee: payee,
          note: note,
          source: source,
          rememberRule: rememberRule,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> recordTransfer({
    required String operationId,
    required String fromAccountId,
    String? toAccountId,
    required int amountCents,
    required int occurredAt,
    int? arrivedAt,
    String? arrivalDate,
    String? bizDate,
    String note = '',
    V2TransferFeeSpec? feeSpec,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => toAccountId == null
            ? client.initiateTransfer(
                ctx: ctx,
                fromAccountId: fromAccountId,
                amountCents: amountCents,
                occurredAt: occurredAt,
                bizDate: bizDate,
                note: note,
                feeSpec: feeSpec,
              )
            : client.recordCompletedTransfer(
                ctx: ctx,
                fromAccountId: fromAccountId,
                toAccountId: toAccountId,
                amountCents: amountCents,
                occurredAt: occurredAt,
                arrivedAt: arrivedAt,
                arrivalDate: arrivalDate,
                bizDate: bizDate,
                note: note,
                feeSpec: feeSpec,
              ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> recordRefund({
    required String operationId,
    required String originalTxId,
    required int amountCents,
    required String accountId,
    required int refundedAt,
    String? refundEntryDate,
    String note = '',
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.recordRefund(
          ctx: ctx,
          originalTxId: originalTxId,
          amountCents: amountCents,
          accountId: accountId,
          refundedAt: refundedAt,
          refundEntryDate: refundEntryDate,
          note: note,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> editTransaction({
    required String operationId,
    required String transactionId,
    required int expectedRecordVersion,
    V2FieldPatch<int> amountCents = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> accountId = const V2FieldPatch.unchanged(),
    V2FieldPatch<int> occurredAt = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> bizDate = const V2FieldPatch.unchanged(),
    V2FieldPatch<String?> categoryId = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> payee = const V2FieldPatch.unchanged(),
    V2FieldPatch<String> note = const V2FieldPatch.unchanged(),
    V2PayeeRuleUpsertDraft? rememberRule,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.editTransaction(
          ctx: ctx,
          transactionId: transactionId,
          expectedRecordVersion: expectedRecordVersion,
          amountCents: amountCents,
          accountId: accountId,
          occurredAt: occurredAt,
          bizDate: bizDate,
          categoryId: categoryId,
          payee: payee,
          note: note,
          rememberRule: rememberRule,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> assignAccount({
    required String operationId,
    required String transactionId,
    required int expectedRecordVersion,
    required String accountId,
    int? entryAt,
    String? entryDate,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.assignAccountToPendingExpense(
          ctx: ctx,
          transactionId: transactionId,
          expectedRecordVersion: expectedRecordVersion,
          accountId: accountId,
          entryAt: entryAt,
          entryDate: entryDate,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> completeTransfer({
    required String operationId,
    required String transferTxId,
    required int expectedRecordVersion,
    required String toAccountId,
    required int arrivedAt,
    String? arrivalDate,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.completeTransfer(
          ctx: ctx,
          transferTxId: transferTxId,
          expectedRecordVersion: expectedRecordVersion,
          toAccountId: toAccountId,
          arrivedAt: arrivedAt,
          arrivalDate: arrivalDate,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> returnTransfer({
    required String operationId,
    required String transferTxId,
    required int expectedRecordVersion,
    required int returnedAt,
    String? returnDate,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.returnTransfer(
          ctx: ctx,
          transferTxId: transferTxId,
          expectedRecordVersion: expectedRecordVersion,
          returnedAt: returnedAt,
          returnDate: returnDate,
        ),
        extractSavedTransaction: (d) => d.transaction,
      );

  Future<V2ActionResult<V2TransactionWriteResult>> voidTransaction({
    required String operationId,
    required String transactionId,
    required int expectedRecordVersion,
    bool voidLinkedFees = false,
  }) =>
      runIdempotentAction(
        operationId: operationId,
        execute: (ctx) => client.voidTransaction(
          ctx: ctx,
          transactionId: transactionId,
          expectedRecordVersion: expectedRecordVersion,
          voidLinkedFees: voidLinkedFees,
        ),
      );

  Future<V2ClassificationDecision> classifyPreview({
    required V2RuleDirection direction,
    String payee = '',
    String note = '',
    String platform = '',
    String billCategoryHint = '',
    String? manualCategoryId,
  }) async {
    final snap = await client.classifyPreview(
      direction: direction,
      payee: payee,
      note: note,
      platform: platform,
      billCategoryHint: billCategoryHint,
      manualCategoryId: manualCategoryId,
    );
    return snap.data;
  }

  Future<void> _ignoreError(Future<void> Function() fn) async {
    try {
      await fn();
    } catch (_) {
      // 错误已记录在对应模块状态字段中，供页面展示错误卡片与重试按钮。
    }
  }

  static String _readableError(Object e) {
    if (e is V2BridgeException) return e.message;
    return e.toString().replaceFirst('Exception: ', '');
  }
}
