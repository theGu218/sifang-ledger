import 'dart:convert';

import 'package:sifang_ledger/v2/bridge/ledger_v2_client.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';

/// 供 Flutter Widget 与端到端验收测试使用的确定性内存 v2 账本客户端。
///
/// 完整仿真 Kotlin v2 引擎的账务口径、幂等回执、代次/版本并发控制与待核对状态机，
/// 并支持通过 [onBeforeCall] 注入延迟、乱序响应与刷新失败等故障。
class InMemoryLedgerV2Client implements ILedgerV2Client {
  InMemoryLedgerV2Client({
    V2StartupMode initialStartupMode = V2StartupMode.freshInitialized,
    String initialLedgerId = 'main_v2',
    int initialGeneration = 1,
    this._timezoneId = 'Asia/Shanghai',
    DateTime Function()? clock,
    this.onBeforeCall,
  })  : _startupMode = initialStartupMode,
        _activeLedgerId = initialLedgerId,
        _switchGeneration = initialGeneration,
        _clock = clock ?? DateTime.now {
    if (_startupMode == V2StartupMode.freshInitialized ||
        _startupMode == V2StartupMode.activeV2Ready) {
      _seedLedger(_activeLedgerId);
    }
  }

  /// 调用前钩子：可用于测试中注入异常（如刷新失败）或人为延迟（测试乱序响应丢弃）。
  Future<void> Function(String method, Map<String, Object?> args)? onBeforeCall;

  V2StartupMode _startupMode;
  String _activeLedgerId;
  int _switchGeneration;
  int _revision = 0;
  final String _timezoneId;
  final DateTime Function() _clock;
  int _seq = 1;

  /// 记录调用日志，便于测试断言写入次数与调用顺序。
  final List<String> callLog = <String>[];

  final Map<String, V2Category> _categories = <String, V2Category>{};
  final Map<String, V2Account> _accounts = <String, V2Account>{};
  final Map<String, V2Budget> _budgets = <String, V2Budget>{};
  final Map<String, V2PayeeRule> _rules = <String, V2PayeeRule>{};
  final Map<String, V2Transaction> _txs = <String, V2Transaction>{};
  final List<V2AccountEntry> _entries = <V2AccountEntry>[];
  final List<V2SourceLink> _sourceLinks = <V2SourceLink>[];
  final Map<String, V2ReviewItem> _reviews = <String, V2ReviewItem>{};
  final Map<String, V2StagedImportBatchPreview> _importBatches =
      <String, V2StagedImportBatchPreview>{};
  final Map<String, _ReceiptRecord> _receipts = <String, _ReceiptRecord>{};
  final Map<String, _RestoreDraft> _restoreDrafts = <String, _RestoreDraft>{};
  V2StagedUpgradeResult? _stagedUpgrade;
  bool _postSwitchReadable = true;

  /// 测试辅助：调整启动模式（模拟待升级或只读恢复场景）。
  void setStartupMode(V2StartupMode mode, {bool postSwitchReadable = true}) {
    _startupMode = mode;
    _postSwitchReadable = postSwitchReadable;
  }

  /// 测试辅助：直接写入一个待核对项（模拟外部线索入队）。
  void seedReviewItem(V2ReviewItem item) {
    _reviews[item.id] = item;
  }

  /// 测试辅助：强制推进一次修订号（模拟导入确认前或恢复确认前发生了新写入）。
  void bumpRevisionForTest() {
    _revision++;
  }

  int get currentRevision => _revision;
  int get currentGeneration => _switchGeneration;
  String get activeLedgerId => _activeLedgerId;

  int _nowMs() => _clock().millisecondsSinceEpoch;
  String _nextId(String prefix) => '${prefix}_${_seq++}';

  Future<void> _hook(
    String method, [
    Map<String, Object?> args = const <String, Object?>{},
  ]) async {
    callLog.add(method);
    final hook = onBeforeCall;
    if (hook != null) {
      await hook(method, args);
    }
  }

  void _requireReadable() {
    if (_startupMode != V2StartupMode.freshInitialized &&
        _startupMode != V2StartupMode.activeV2Ready) {
      throw const V2BridgeException(
        'STARTUP_GATE_BLOCKED',
        '当前处于升级或只读恢复状态，暂不可访问正式账本',
      );
    }
  }

  void _requireWritable(V2OperationContext ctx) {
    _requireReadable();
    if (ctx.ledgerId != _activeLedgerId ||
        ctx.expectedGeneration != _switchGeneration) {
      throw const V2BridgeException('GENERATION_MISMATCH', '账本切换代次已过期');
    }
    if (ctx.operationId.trim().isEmpty) {
      throw const V2BridgeException('VALIDATION_ERROR', 'operationId 不能为空');
    }
  }

  V2WriteOutcome<T> _runIdempotent<T>(
    V2OperationContext ctx,
    String payloadSignature,
    T Function() action, {
    bool bumpRevision = true,
  }) {
    _requireWritable(ctx);
    final hash = ctx.payloadHash ?? payloadSignature;
    final key = '${ctx.ledgerId}::${ctx.operationId}';
    final existing = _receipts[key];
    if (existing != null) {
      if (existing.payloadHash != hash) {
        throw const V2BridgeException(
          'IDEMPOTENCY_CONFLICT',
          '操作编号已用于不同的请求',
        );
      }
      return V2WriteOutcome<T>(
        revision: existing.revision,
        replayed: true,
        data: existing.result as T,
      );
    }
    final result = action();
    if (bumpRevision) {
      _revision++;
    }
    _receipts[key] = _ReceiptRecord(hash, _revision, result);
    return V2WriteOutcome<T>(
      revision: _revision,
      replayed: false,
      data: result,
    );
  }

  V2Snapshot<T> _snap<T>(T data) => V2Snapshot<T>(
        ledgerId: _activeLedgerId,
        revision: _revision,
        switchGeneration: _switchGeneration,
        timezoneId: _timezoneId,
        data: data,
      );

  void _seedLedger(String ledgerId) {
    _categories.clear();
    _accounts.clear();
    _budgets.clear();
    _rules.clear();
    _txs.clear();
    _entries.clear();
    _sourceLinks.clear();
    _reviews.clear();
    _importBatches.clear();
    _receipts.clear();
    final now = _nowMs();

    final expCats = <(String, String, String, int, int)>[
      ('cat_exp_food', '餐饮', 'restaurant', 0xFFE67E22, 1),
      ('cat_exp_snack', '零食饮品', 'local_cafe', 0xFFE84393, 2),
      ('cat_exp_shopping', '购物日用', 'shopping_bag', 0xFF3498DB, 3),
      ('cat_exp_transport', '交通出行', 'directions_transit', 0xFF00A896, 4),
      ('cat_exp_study', '学习资料', 'menu_book', 0xFF6C5CE7, 5),
      ('cat_exp_entertainment', '娱乐社交', 'sports_esports', 0xFFFD79A8, 6),
      ('cat_exp_dorm', '水电宿舍', 'home', 0xFF0984E3, 7),
      ('cat_exp_medical', '医疗健康', 'local_hospital', 0xFFD63031, 8),
      ('cat_exp_other', '其他', 'category', 0xFF636E72, 99),
    ];
    for (final c in expCats) {
      _categories[c.$1] = V2Category(
        ledgerId: ledgerId,
        id: c.$1,
        name: c.$2,
        type: V2CategoryType.expense,
        iconName: c.$3,
        colorValue: c.$4,
        sortOrder: c.$5,
        isDefault: true,
        archived: false,
        createdAt: now,
        updatedAt: now,
      );
    }

    final incCats = <(String, String, String, int, int)>[
      ('cat_inc_living', '生活费', 'savings', 0xFF2ECC71, 1),
      ('cat_inc_parttime', '兼职/奖学金', 'school', 0xFF1ABC9C, 2),
      ('cat_inc_refund', '退款返现', 'replay', 0xFF3498DB, 3),
      ('cat_inc_transfer', '红包转账', 'redeem', 0xFFE74C3C, 4),
      ('cat_inc_other', '其他', 'category', 0xFF636E72, 99),
    ];
    for (final c in incCats) {
      _categories[c.$1] = V2Category(
        ledgerId: ledgerId,
        id: c.$1,
        name: c.$2,
        type: V2CategoryType.income,
        iconName: c.$3,
        colorValue: c.$4,
        sortOrder: c.$5,
        isDefault: true,
        archived: false,
        createdAt: now,
        updatedAt: now,
      );
    }

    final accs = <(String, String, String, int, int)>[
      ('acc_wechat', '微信', 'chat_bubble', 0xFF07C160, 1),
      ('acc_alipay', '支付宝', 'account_balance_wallet', 0xFF1677FF, 2),
      ('acc_bank', '银行卡', 'credit_card', 0xFF5C6BC0, 3),
      ('acc_campus', '校园卡', 'badge', 0xFFFF9800, 4),
      ('acc_cash', '现金', 'payments', 0xFF795548, 5),
    ];
    for (final a in accs) {
      _accounts[a.$1] = V2Account(
        ledgerId: ledgerId,
        id: a.$1,
        name: a.$2,
        iconName: a.$3,
        colorValue: a.$4,
        initialBalanceCents: 0,
        sortOrder: a.$5,
        isDefault: true,
        archived: false,
        createdAt: now,
        updatedAt: now,
      );
    }
  }

  String _normalizeKeyword(String raw) =>
      raw.trim().replaceAll(RegExp(r'\s+'), ' ').toLowerCase();

  String _bizDateFromMs(int epochMs, String? explicit) {
    if (explicit != null && explicit.trim().isNotEmpty) return explicit.trim();
    return V2Dates.formatYmd(DateTime.fromMillisecondsSinceEpoch(epochMs));
  }

  V2Account _requireAccount(String id, {bool includeArchived = false}) {
    final acc = _accounts[id];
    if (acc == null || (!includeArchived && acc.archived)) {
      throw V2BridgeException('VALIDATION_ERROR', '找不到有效账户：$id');
    }
    return acc;
  }

  V2Category _requireCategory(String id, V2CategoryType type) {
    final cat = _categories[id];
    if (cat == null || cat.archived || cat.type != type) {
      throw V2BridgeException('VALIDATION_ERROR', '分类不存在、已停用或方向不符：$id');
    }
    return cat;
  }

  V2PayeeRule? _rememberRule(
    V2TxKind kind,
    V2PayeeRuleUpsertDraft? draft,
    int now,
  ) {
    if (draft == null) return null;
    final dir = kind == V2TxKind.income
        ? V2RuleDirection.income
        : V2RuleDirection.expense;
    _requireCategory(
      draft.categoryId,
      dir == V2RuleDirection.income
          ? V2CategoryType.income
          : V2CategoryType.expense,
    );
    final norm = _normalizeKeyword(draft.payeeKeyword);
    if (norm.isEmpty) {
      throw const V2BridgeException('VALIDATION_ERROR', '规则关键词不能为空');
    }
    V2PayeeRule? existing;
    for (final r in _rules.values) {
      if (r.direction == dir && r.normalizedKeyword == norm) {
        existing = r;
        break;
      }
    }
    final note = draft.defaultNote ??
        (draft.preserveExistingDefaultNote ? (existing?.defaultNote ?? '') : '');
    final rule = V2PayeeRule(
      ledgerId: _activeLedgerId,
      id: existing?.id ?? _nextId('rule'),
      direction: dir,
      payeeKeyword: draft.payeeKeyword.trim(),
      normalizedKeyword: norm,
      categoryId: draft.categoryId,
      defaultNote: note,
      createdAt: existing?.createdAt ?? now,
      updatedAt: now,
    );
    _rules[rule.id] = rule;
    return rule;
  }

  V2AccountEntry _addEntry({
    required V2Transaction tx,
    required String accountId,
    required V2EntryRole role,
    required int entryAt,
    required String entryDate,
    required int now,
  }) {
    _requireAccount(accountId);
    final isDebit = role == V2EntryRole.transferOut ||
        (role == V2EntryRole.primary &&
            (tx.kind == V2TxKind.expense || tx.kind == V2TxKind.fee));
    final entry = V2AccountEntry(
      ledgerId: _activeLedgerId,
      id: _nextId('ent'),
      transactionId: tx.id,
      accountId: accountId,
      role: role,
      deltaCents: isDebit ? -tx.amountCents : tx.amountCents,
      entryAt: entryAt,
      entryDate: entryDate,
      active: true,
      createdAt: now,
    );
    _entries.add(entry);
    return entry;
  }

  List<V2AccountEntry> _activeEntriesFor(String txId) =>
      _entries.where((e) => e.transactionId == txId && e.active).toList();

  void _deactivateEntriesFor(String txId) {
    for (var i = 0; i < _entries.length; i++) {
      final e = _entries[i];
      if (e.transactionId == txId && e.active) {
        _entries[i] = V2AccountEntry(
          ledgerId: e.ledgerId,
          id: e.id,
          transactionId: e.transactionId,
          accountId: e.accountId,
          role: e.role,
          deltaCents: e.deltaCents,
          entryAt: e.entryAt,
          entryDate: e.entryDate,
          active: false,
          createdAt: e.createdAt,
        );
      }
    }
  }

  int _refundedFor(String originalTxId, {String? excludeTxId, String? cutoff}) {
    var sum = 0;
    for (final tx in _txs.values) {
      if (tx.kind == V2TxKind.refund &&
          tx.status != V2TxStatus.voided &&
          tx.relatedTxId == originalTxId &&
          tx.id != excludeTxId) {
        if (cutoff == null || tx.bizDate.compareTo(cutoff) <= 0) {
          sum += tx.amountCents;
        }
      }
    }
    return sum;
  }

  (String key, String display, V2MerchantKind kind) _merchantIdentity(
    String payee,
    String platform,
  ) {
    final p = payee.trim();
    if (p.isNotEmpty) {
      return ('merchant:$p', p, V2MerchantKind.namedMerchant);
    }
    final plat = platform.trim();
    if (plat.isNotEmpty) {
      return ('platform:$plat', '平台：$plat', V2MerchantKind.platformOnly);
    }
    return ('unknown', '未知商家', V2MerchantKind.unknown);
  }

  bool _isExpenseCounted(V2Transaction tx) =>
      (tx.kind == V2TxKind.expense || tx.kind == V2TxKind.fee) &&
      (tx.status == V2TxStatus.posted ||
          tx.status == V2TxStatus.pendingAccount);

  List<V2ExpenseWithRefundsItem> _expensesBetween(
    String startDate,
    String endDate,
    String? refundAsOfDate,
  ) {
    final list = _txs.values
        .where(
          (tx) =>
              _isExpenseCounted(tx) &&
              tx.bizDate.compareTo(startDate) >= 0 &&
              tx.bizDate.compareTo(endDate) <= 0,
        )
        .toList()
      ..sort((a, b) {
        final d = b.bizDate.compareTo(a.bizDate);
        if (d != 0) return d;
        return b.occurredAt.compareTo(a.occurredAt);
      });
    return list.map((tx) => _wrapExpense(tx, refundAsOfDate)).toList();
  }

  V2ExpenseWithRefundsItem _wrapExpense(
    V2Transaction tx,
    String? refundAsOfDate,
  ) {
    final refunds = _txs.values
        .where(
          (r) =>
              r.kind == V2TxKind.refund &&
              r.status != V2TxStatus.voided &&
              r.relatedTxId == tx.id &&
              (refundAsOfDate == null ||
                  r.bizDate.compareTo(refundAsOfDate) <= 0),
        )
        .map((r) {
          final entry = _activeEntriesFor(r.id).firstOrNull;
          return V2LinkedRefundInfo(
            refundTxId: r.id,
            originalTxId: tx.id,
            amountCents: r.amountCents,
            arrivalDate: entry?.entryDate ?? r.bizDate,
            occurredAt: r.occurredAt,
            accountId: entry?.accountId ?? '',
            note: r.note,
          );
        })
        .toList();
    final refunded = refunds.fold<int>(0, (s, r) => s + r.amountCents);
    return V2ExpenseWithRefundsItem(
      transaction: tx,
      grossAmountCents: tx.amountCents,
      refundedAmountCents: refunded,
      netAmountCents: tx.amountCents - refunded,
      linkedRefunds: refunds,
    );
  }

  // ---- 启动门禁、升级与恢复 ----

  @override
  Future<V2StartupDecision> evaluateStartup({
    String entryPoint = 'main_ui',
    String defaultLedgerId = 'main_v2',
    String timezoneId = 'Asia/Shanghai',
  }) async {
    await _hook('evaluateStartup');
    final ready = _startupMode == V2StartupMode.freshInitialized ||
        _startupMode == V2StartupMode.activeV2Ready;
    return V2StartupDecision(
      entryPoint: entryPoint,
      mode: _startupMode,
      autoCaptureAllowed: ready,
      formalWriteAllowed: ready,
      legacyWriterAllowed: false,
      activeLedgerState: ready
          ? V2ActiveLedgerState(
              activeLedgerId: _activeLedgerId,
              switchGeneration: _switchGeneration,
              updatedAt: _nowMs(),
            )
          : null,
      currentRevision: ready ? _revision : null,
      timezoneId: ready ? _timezoneId : null,
      message: _startupMode.label,
      unrecoveredScopeHint: _startupMode == V2StartupMode.readOnlyRecoveryRequired
          ? '新库待只读检查，旧库不含切换后的新增、编辑与撤销'
          : null,
    );
  }

  @override
  Future<V2SpaceCheckResult> checkUpgradeStorageSpace() async {
    await _hook('checkUpgradeStorageSpace');
    return const V2SpaceCheckResult(
      sufficient: true,
      requiredBytes: 20 * 1024 * 1024,
      availableBytes: 512 * 1024 * 1024,
      legacyTotalBytes: 1024 * 1024,
    );
  }

  @override
  Future<V2StagedUpgradeResult> stageLegacyUpgrade({
    String? candidateLedgerId,
    String timezoneId = 'Asia/Shanghai',
  }) async {
    await _hook('stageLegacyUpgrade');
    final id = candidateLedgerId ?? _nextId('migrated');
    final summary = const V2MigrationSideSummary(
      categoryCount: 14,
      accountCount: 5,
      budgetCount: 1,
      ruleCount: 1,
      transactionCount: 3,
    );
    final report = V2MigrationVerificationReport(
      candidateLedgerId: id,
      timezoneId: timezoneId,
      passed: true,
      integrityCheckResult: const ['ok'],
      legacySummary: summary,
      candidateSummary: summary,
    );
    _stagedUpgrade = V2StagedUpgradeResult(
      succeeded: true,
      spaceCheck: await checkUpgradeStorageSpace(),
      verificationReport: report,
      message: '旧账核对通过，等待确认切换',
    );
    return _stagedUpgrade!;
  }

  @override
  Future<V2MigrationPromotionResult> confirmLegacyUpgrade({
    required String candidateLedgerId,
  }) async {
    await _hook('confirmLegacyUpgrade');
    final report = _stagedUpgrade?.verificationReport;
    if (report == null || report.candidateLedgerId != candidateLedgerId) {
      throw const V2BridgeException('VALIDATION_ERROR', '找不到对应的升级核对报告');
    }
    _activeLedgerId = candidateLedgerId;
    _switchGeneration++;
    _startupMode = V2StartupMode.activeV2Ready;
    _seedLedger(_activeLedgerId);
    _stagedUpgrade = null;
    return V2MigrationPromotionResult(
      activeLedgerState: V2ActiveLedgerState(
        activeLedgerId: _activeLedgerId,
        switchGeneration: _switchGeneration,
        updatedAt: _nowMs(),
      ),
      candidateLedgerId: candidateLedgerId,
      report: report,
    );
  }

  @override
  Future<V2PostSwitchRecoveryReport> inspectPostSwitchRecovery() async {
    await _hook('inspectPostSwitchRecovery');
    if (!_postSwitchReadable) {
      return const V2PostSwitchRecoveryReport(
        activeV2Readable: false,
        hasPostSwitchChanges: false,
        directRollbackToLegacyAllowed: false,
        unrecoveredScopeHint: '新库无法读取，旧库原件仅包含切换前历史，切换后的新增、编辑与撤销尚未恢复',
        message: '无法取得完整快照，请保留原文件',
      );
    }
    final exported = _buildExport();
    return V2PostSwitchRecoveryReport(
      activeV2Readable: true,
      activeLedgerState: V2ActiveLedgerState(
        activeLedgerId: _activeLedgerId,
        switchGeneration: _switchGeneration,
        updatedAt: _nowMs(),
      ),
      currentRevision: _revision,
      hasPostSwitchChanges: _revision > 0,
      directRollbackToLegacyAllowed: false,
      backupExport: exported,
      message: '已导出当前账本快照，请保留并与旧原件隔离核对',
    );
  }

  // ---- 只读查询 ----

  @override
  Future<V2Snapshot<List<V2Category>>> queryCategories({
    bool includeArchived = false,
    String? ledgerId,
  }) async {
    await _hook('queryCategories');
    _requireReadable();
    final list = _categories.values
        .where((c) => includeArchived || !c.archived)
        .toList()
      ..sort((a, b) {
        final t = a.type.code.compareTo(b.type.code);
        if (t != 0) return t;
        final s = a.sortOrder.compareTo(b.sortOrder);
        return s != 0 ? s : a.id.compareTo(b.id);
      });
    return _snap(list);
  }

  @override
  Future<V2Snapshot<List<V2Account>>> queryAccounts({
    bool includeArchived = false,
    String? ledgerId,
  }) async {
    await _hook('queryAccounts');
    _requireReadable();
    final list = _accounts.values
        .where((a) => includeArchived || !a.archived)
        .toList()
      ..sort((a, b) {
        final s = a.sortOrder.compareTo(b.sortOrder);
        return s != 0 ? s : a.id.compareTo(b.id);
      });
    return _snap(list);
  }

  @override
  Future<V2Snapshot<List<V2Budget>>> queryBudgets({
    required String yearMonth,
    String? ledgerId,
  }) async {
    await _hook('queryBudgets', {'yearMonth': yearMonth});
    _requireReadable();
    final list = _budgets.values
        .where((b) => b.yearMonth == yearMonth)
        .toList()
      ..sort((a, b) => a.categoryId.compareTo(b.categoryId));
    return _snap(list);
  }

  @override
  Future<V2Snapshot<List<V2PayeeRule>>> queryPayeeRules({
    String? ledgerId,
  }) async {
    await _hook('queryPayeeRules');
    _requireReadable();
    final list = _rules.values.toList()
      ..sort((a, b) {
        final d = a.direction.code.compareTo(b.direction.code);
        return d != 0 ? d : a.normalizedKeyword.compareTo(b.normalizedKeyword);
      });
    return _snap(list);
  }

  @override
  Future<V2Snapshot<V2AccountOverview>> queryAccountOverview({
    required String asOfDate,
    String? ledgerId,
  }) async {
    await _hook('queryAccountOverview', {'asOfDate': asOfDate});
    _requireReadable();
    final items = <V2AccountBalanceItem>[];
    final sortedAccounts = _accounts.values.toList()
      ..sort((a, b) => a.sortOrder.compareTo(b.sortOrder));
    var verifiedTotal = 0;
    for (final acc in sortedAccounts) {
      final matching = _entries
          .where(
            (e) =>
                e.accountId == acc.id &&
                e.active &&
                e.entryDate.compareTo(asOfDate) <= 0,
          )
          .toList();
      final delta = matching.fold<int>(0, (s, e) => s + e.deltaCents);
      final bal = acc.initialBalanceCents + delta;
      if (!acc.archived || bal != 0 || matching.isNotEmpty) {
        items.add(
          V2AccountBalanceItem(
            account: acc,
            balanceCents: bal,
            activeEntryCount: matching.length,
          ),
        );
        verifiedTotal += bal;
      }
    }
    var pendingTotal = 0;
    var pendingCount = 0;
    var inTransitTotal = 0;
    var inTransitCount = 0;
    for (final tx in _txs.values) {
      if (tx.kind == V2TxKind.expense &&
          tx.status == V2TxStatus.pendingAccount &&
          tx.bizDate.compareTo(asOfDate) <= 0) {
        pendingTotal += tx.amountCents;
        pendingCount++;
      }
      if (tx.kind == V2TxKind.transfer && tx.status != V2TxStatus.voided) {
        final active = _activeEntriesFor(tx.id);
        final hasOut = active.any(
          (e) =>
              e.role == V2EntryRole.transferOut &&
              e.entryDate.compareTo(asOfDate) <= 0,
        );
        final hasSettle = active.any(
          (e) =>
              (e.role == V2EntryRole.transferIn ||
                  e.role == V2EntryRole.transferReturn) &&
              e.entryDate.compareTo(asOfDate) <= 0,
        );
        if (hasOut && !hasSettle) {
          inTransitTotal += tx.amountCents;
          inTransitCount++;
        }
      }
    }
    return _snap(
      V2AccountOverview(
        asOfDate: asOfDate,
        accounts: items,
        verifiedTotalBalanceCents: verifiedTotal,
        pendingExpenseTotalCents: pendingTotal,
        pendingExpenseCount: pendingCount,
        inTransitTotalCents: inTransitTotal,
        inTransitCount: inTransitCount,
      ),
    );
  }

  @override
  Future<V2Snapshot<V2MonthlySummary>> queryMonthlySummary({
    required String yearMonth,
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    await _hook('queryMonthlySummary', {'yearMonth': yearMonth});
    _requireReadable();
    final start = V2Dates.monthStart(yearMonth);
    final end = V2Dates.monthEnd(yearMonth);
    final expenses = _expensesBetween(start, end, refundAsOfDate);
    final gross = expenses.fold<int>(0, (s, e) => s + e.grossAmountCents);
    final refunded = expenses.fold<int>(0, (s, e) => s + e.refundedAmountCents);
    final net = gross - refunded;

    var incomeCents = 0;
    var incomeCount = 0;
    for (final tx in _txs.values) {
      if (tx.kind == V2TxKind.income &&
          tx.status == V2TxStatus.posted &&
          tx.bizDate.compareTo(start) >= 0 &&
          tx.bizDate.compareTo(end) <= 0) {
        incomeCents += tx.amountCents;
        incomeCount++;
      }
    }

    final inflowEnd =
        refundAsOfDate != null && refundAsOfDate.compareTo(end) < 0
            ? refundAsOfDate
            : end;
    final inflows = <V2RefundInflowItem>[];
    for (final r in _txs.values) {
      if (r.kind != V2TxKind.refund || r.status == V2TxStatus.voided) continue;
      final orig = r.relatedTxId == null ? null : _txs[r.relatedTxId!];
      if (orig == null) continue;
      final entry = _activeEntriesFor(r.id).firstOrNull;
      final arrival = entry?.entryDate ?? r.bizDate;
      if (arrival.compareTo(start) >= 0 && arrival.compareTo(inflowEnd) <= 0) {
        inflows.add(
          V2RefundInflowItem(
            refundTxId: r.id,
            originalTxId: orig.id,
            originalBizDate: orig.bizDate,
            amountCents: r.amountCents,
            arrivalDate: arrival,
            occurredAt: r.occurredAt,
            accountId: entry?.accountId ?? '',
            payee: orig.payee.isNotEmpty ? orig.payee : r.payee,
            note: r.note,
          ),
        );
      }
    }

    final monthBudgets = <String, int>{};
    for (final b in _budgets.values) {
      if (b.yearMonth == yearMonth) {
        monthBudgets[b.categoryId] = b.amountCents;
      }
    }
    final totalBudget = monthBudgets[kV2TotalBudgetCategoryId];

    // 分类汇总
    final catMap = <String?, List<V2ExpenseWithRefundsItem>>{};
    for (final item in expenses) {
      catMap.putIfAbsent(item.transaction.categoryId, () => []).add(item);
    }
    final catSummaries = catMap.entries.map((e) {
      final g = e.value.fold<int>(0, (s, x) => s + x.grossAmountCents);
      final rf = e.value.fold<int>(0, (s, x) => s + x.refundedAmountCents);
      final n = g - rf;
      final b = e.key == null ? null : monthBudgets[e.key!];
      return V2CategoryExpenseSummary(
        categoryId: e.key,
        categoryName:
            e.key == null ? '待分类' : (_categories[e.key!]?.name ?? '待分类'),
        grossExpenseCents: g,
        refundedCents: rf,
        netExpenseCents: n,
        expenseCount: e.value.length,
        expenseShareRatio: net > 0 ? n / net : null,
        budgetCents: b,
        budgetUsageRatio: b != null && b > 0 ? n / b : null,
      );
    }).toList()
      ..sort((a, b) => b.netExpenseCents.compareTo(a.netExpenseCents));

    // 商家汇总
    final merchMap =
        <String, (String display, V2MerchantKind kind, List<V2ExpenseWithRefundsItem> items)>{};
    for (final item in expenses) {
      final (key, disp, kind) =
          _merchantIdentity(item.transaction.payee, item.transaction.platform);
      merchMap
          .putIfAbsent(key, () => (disp, kind, <V2ExpenseWithRefundsItem>[]))
          .$3
          .add(item);
    }
    final merchants = merchMap.entries.map((e) {
      final list = e.value.$3;
      final g = list.fold<int>(0, (s, x) => s + x.grossAmountCents);
      final rf = list.fold<int>(0, (s, x) => s + x.refundedAmountCents);
      return V2MerchantExpenseSummary(
        merchantKey: e.key,
        displayName: e.value.$1,
        kind: e.value.$2,
        grossExpenseCents: g,
        refundedCents: rf,
        netExpenseCents: g - rf,
        expenseCount: list.length,
        transactionIds: list.map((x) => x.transaction.id).toList(),
      );
    }).toList()
      ..sort((a, b) => b.netExpenseCents.compareTo(a.netExpenseCents));

    // 每日汇总
    final dayMap = <String, List<V2ExpenseWithRefundsItem>>{};
    for (final item in expenses) {
      dayMap.putIfAbsent(item.transaction.bizDate, () => []).add(item);
    }
    final dayKeys = dayMap.keys.toList()..sort();
    final daily = dayKeys.map((d) {
      final list = dayMap[d]!;
      final g = list.fold<int>(0, (s, x) => s + x.grossAmountCents);
      final rf = list.fold<int>(0, (s, x) => s + x.refundedAmountCents);
      return V2DailyExpenseSummary(
        date: d,
        grossExpenseCents: g,
        refundedExpenseCents: rf,
        netExpenseCents: g - rf,
        expenseCount: list.length,
      );
    }).toList();

    return _snap(
      V2MonthlySummary(
        yearMonth: yearMonth,
        startDate: start,
        endDate: end,
        grossExpenseCents: gross,
        refundedExpenseCents: refunded,
        netExpenseCents: net,
        expenseCount: expenses.length,
        ordinaryIncomeCents: incomeCents,
        incomeCount: incomeCount,
        refundInflowTotalCents:
            inflows.fold<int>(0, (s, x) => s + x.amountCents),
        refundInflows: inflows,
        totalBudgetCents: totalBudget,
        totalBudgetUsageRatio:
            totalBudget != null && totalBudget > 0 ? net / totalBudget : null,
        categories: catSummaries,
        merchants: merchants,
        expenseDetails: expenses,
        dailyExpenses: daily,
      ),
    );
  }

  @override
  Future<V2Snapshot<V2MonthToDateComparison>> queryMonthToDateComparison({
    required String asOfDate,
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    await _hook('queryMonthToDateComparison', {'asOfDate': asOfDate});
    _requireReadable();
    final effectiveCutoff = refundAsOfDate ?? asOfDate;
    final parts = asOfDate.split('-');
    final y = int.parse(parts[0]);
    final m = int.parse(parts[1]);
    final d = int.parse(parts[2]);
    final prevMonthYm = V2Dates.shiftYearMonth(V2Dates.yearMonthOf(asOfDate), -1);
    final prevParts = prevMonthYm.split('-');
    final py = int.parse(prevParts[0]);
    final pm = int.parse(prevParts[1]);
    final prevLastDay = V2Dates.daysInMonth(py, pm);
    final clampedDay = d > prevLastDay ? prevLastDay : d;

    final curStart = '${y.toString().padLeft(4, '0')}-${m.toString().padLeft(2, '0')}-01';
    final prevStart = '$prevMonthYm-01';
    final prevEnd = '$prevMonthYm-${clampedDay.toString().padLeft(2, '0')}';

    final curExpenses = _expensesBetween(curStart, asOfDate, effectiveCutoff);
    final prevExpenses = _expensesBetween(prevStart, prevEnd, effectiveCutoff);

    List<V2MerchantComparisonItem> buildMerchantDiffs(
      List<V2ExpenseWithRefundsItem> cur,
      List<V2ExpenseWithRefundsItem> prev,
    ) {
      final map = <String, (String, V2MerchantKind, List<V2ExpenseWithRefundsItem>, List<V2ExpenseWithRefundsItem>)>{};
      for (final item in cur) {
        final (k, disp, kind) =
            _merchantIdentity(item.transaction.payee, item.transaction.platform);
        map
            .putIfAbsent(k, () => (disp, kind, [], []))
            .$3
            .add(item);
      }
      for (final item in prev) {
        final (k, disp, kind) =
            _merchantIdentity(item.transaction.payee, item.transaction.platform);
        map
            .putIfAbsent(k, () => (disp, kind, [], []))
            .$4
            .add(item);
      }
      return map.entries.map((e) {
        final cNet = e.value.$3.fold<int>(0, (s, x) => s + x.netAmountCents);
        final pNet = e.value.$4.fold<int>(0, (s, x) => s + x.netAmountCents);
        return V2MerchantComparisonItem(
          merchantKey: e.key,
          displayName: e.value.$1,
          kind: e.value.$2,
          currentExpenseCount: e.value.$3.length,
          previousExpenseCount: e.value.$4.length,
          currentNetExpenseCents: cNet,
          previousNetExpenseCents: pNet,
          deltaCents: cNet - pNet,
          currentTransactionIds:
              e.value.$3.map((x) => x.transaction.id).toList(),
          previousTransactionIds:
              e.value.$4.map((x) => x.transaction.id).toList(),
        );
      }).toList()
        ..sort((a, b) {
          final netCmp =
              b.currentNetExpenseCents.compareTo(a.currentNetExpenseCents);
          if (netCmp != 0) return netCmp;
          return b.deltaCents.abs().compareTo(a.deltaCents.abs());
        });
    }

    final catKeys = <String?>{
      ...curExpenses.map((e) => e.transaction.categoryId),
      ...prevExpenses.map((e) => e.transaction.categoryId),
    };
    final catDiffs = catKeys.map((catId) {
      final cur =
          curExpenses.where((e) => e.transaction.categoryId == catId).toList();
      final prev =
          prevExpenses.where((e) => e.transaction.categoryId == catId).toList();
      final cNet = cur.fold<int>(0, (s, x) => s + x.netAmountCents);
      final pNet = prev.fold<int>(0, (s, x) => s + x.netAmountCents);
      return V2CategoryComparisonItem(
        categoryId: catId,
        categoryName:
            catId == null ? '待分类' : (_categories[catId]?.name ?? '待分类'),
        currentExpenseCount: cur.length,
        previousExpenseCount: prev.length,
        currentNetExpenseCents: cNet,
        previousNetExpenseCents: pNet,
        deltaCents: cNet - pNet,
        merchantDiffs: buildMerchantDiffs(cur, prev),
      );
    }).toList()
      ..sort((a, b) => b.deltaCents.abs().compareTo(a.deltaCents.abs()));

    final curNet = curExpenses.fold<int>(0, (s, x) => s + x.netAmountCents);
    final prevNet = prevExpenses.fold<int>(0, (s, x) => s + x.netAmountCents);

    return _snap(
      V2MonthToDateComparison(
        asOfDate: asOfDate,
        currentStartDate: curStart,
        currentEndDate: asOfDate,
        previousStartDate: prevStart,
        previousEndDate: prevEnd,
        daysDiffer: d > prevLastDay,
        hasComparisonData: prevExpenses.isNotEmpty,
        currentNetExpenseCents: curNet,
        previousNetExpenseCents: prevNet,
        deltaCents: curNet - prevNet,
        categoryDiffs: catDiffs,
        allMerchantDiffs: buildMerchantDiffs(curExpenses, prevExpenses),
      ),
    );
  }

  @override
  Future<V2Snapshot<V2TransactionQueryPage>> queryTransactions({
    V2TransactionQueryFilter filter = const V2TransactionQueryFilter(),
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    await _hook('queryTransactions', filter.toArgsMap());
    _requireReadable();
    final kw = filter.keyword?.trim().toLowerCase() ?? '';
    final idSet = filter.txIds?.toSet();

    final matches = _txs.values.where((tx) {
      if (filter.startDate != null &&
          tx.bizDate.compareTo(filter.startDate!) < 0) {
        return false;
      }
      if (filter.endDate != null && tx.bizDate.compareTo(filter.endDate!) > 0) {
        return false;
      }
      if (filter.kinds != null && !filter.kinds!.contains(tx.kind)) {
        return false;
      }
      if (filter.statuses != null) {
        if (!filter.statuses!.contains(tx.status)) return false;
      } else if (!filter.includeVoided && tx.status == V2TxStatus.voided) {
        return false;
      }
      if (filter.source != null && tx.source != filter.source) return false;
      if (filter.categoryId != null && tx.categoryId != filter.categoryId) {
        return false;
      }
      if (filter.uncategorizedOnly && tx.categoryId != null) return false;
      if (filter.accountId != null) {
        final hasAcc = _activeEntriesFor(tx.id)
            .any((e) => e.accountId == filter.accountId);
        if (!hasAcc) return false;
      }
      if (idSet != null && !idSet.contains(tx.id)) return false;
      if (filter.merchantKey != null) {
        final (key, _, _) = _merchantIdentity(tx.payee, tx.platform);
        if (key != filter.merchantKey) return false;
      }
      if (kw.isNotEmpty) {
        final pHit = tx.payee.toLowerCase().contains(kw);
        final nHit = tx.note.toLowerCase().contains(kw);
        if (!pHit && !nHit) return false;
      }
      return true;
    }).toList()
      ..sort((a, b) {
        final d = b.bizDate.compareTo(a.bizDate);
        if (d != 0) return d;
        final o = b.occurredAt.compareTo(a.occurredAt);
        return o != 0 ? o : b.id.compareTo(a.id);
      });

    final items = matches.map((tx) {
      final active = _activeEntriesFor(tx.id);
      final refunded = _isExpenseCounted(tx)
          ? _refundedFor(tx.id, cutoff: refundAsOfDate)
          : 0;
      final accNames = <String, String>{
        for (final e in active) e.accountId: _accounts[e.accountId]?.name ?? '',
      };
      final linkCount =
          _sourceLinks.where((s) => s.transactionId == tx.id).length;
      return V2TransactionListItem(
        transaction: tx,
        activeEntries: active,
        categoryName:
            tx.categoryId == null ? null : _categories[tx.categoryId!]?.name,
        accountNames: accNames,
        linkedRefundTotalCents: refunded,
        netAmountCents: tx.amountCents - refunded,
        sourceLinkCount: linkCount,
      );
    }).toList();

    final expNet = items.fold<int>(
      0,
      (s, i) => s + (_isExpenseCounted(i.transaction) ? i.netAmountCents : 0),
    );
    final incNet = items.fold<int>(
      0,
      (s, i) =>
          s +
          (i.transaction.kind == V2TxKind.income &&
                  i.transaction.status == V2TxStatus.posted
              ? i.transaction.amountCents
              : 0),
    );

    return _snap(
      V2TransactionQueryPage(
        items: items,
        filteredCount: items.length,
        filteredExpenseNetCents: expNet,
        filteredIncomeCents: incNet,
      ),
    );
  }

  @override
  Future<V2Snapshot<List<V2ExpenseWithRefundsItem>>> queryExpenseDetailsByIds({
    required List<String> txIds,
    String? refundAsOfDate,
    String? ledgerId,
  }) async {
    await _hook('queryExpenseDetailsByIds');
    _requireReadable();
    final out = <V2ExpenseWithRefundsItem>[];
    final seen = <String>{};
    for (final id in txIds) {
      if (!seen.add(id)) continue;
      final tx = _txs[id];
      if (tx != null && tx.status != V2TxStatus.voided) {
        out.add(_wrapExpense(tx, refundAsOfDate));
      }
    }
    return _snap(out);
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
    await _hook('classifyPreview', {'payee': payee});
    _requireReadable();
    final catType = direction == V2RuleDirection.income
        ? V2CategoryType.income
        : V2CategoryType.expense;
    if (manualCategoryId != null) {
      _requireCategory(manualCategoryId, catType);
      return _snap(
        V2ClassificationDecision(
          categoryId: manualCategoryId,
          source: V2ClassificationSource.manualOverride,
        ),
      );
    }
    final normPayee = _normalizeKeyword(payee);
    final normCombined = _normalizeKeyword('$payee $note');
    final dirRules = _rules.values
        .where((r) =>
            r.direction == direction &&
            (_categories[r.categoryId]?.archived == false))
        .toList();

    for (final r in dirRules) {
      if (normPayee.isNotEmpty && r.normalizedKeyword == normPayee) {
        return _snap(
          V2ClassificationDecision(
            categoryId: r.categoryId,
            source: V2ClassificationSource.personalRuleExact,
            matchedRuleId: r.id,
            matchedKeyword: r.payeeKeyword,
            suggestedDefaultNote:
                r.defaultNote.isNotEmpty ? r.defaultNote : null,
          ),
        );
      }
    }
    dirRules.sort(
      (a, b) => b.normalizedKeyword.length.compareTo(a.normalizedKeyword.length),
    );
    for (final r in dirRules) {
      if (r.normalizedKeyword.isNotEmpty &&
          normCombined.contains(r.normalizedKeyword)) {
        return _snap(
          V2ClassificationDecision(
            categoryId: r.categoryId,
            source: V2ClassificationSource.personalRuleContains,
            matchedRuleId: r.id,
            matchedKeyword: r.payeeKeyword,
            suggestedDefaultNote:
                r.defaultNote.isNotEmpty ? r.defaultNote : null,
          ),
        );
      }
    }

    // 内置关键词简化映射（严格屏蔽「淘宝闪购」泛词）
    final cleaned = normCombined.replaceAll(RegExp(r'淘宝\s*闪购'), ' ');
    const builtins = <String, List<String>>{
      'cat_exp_transport': ['美团单车', '地铁', '公交', '滴滴', '高铁', '共享单车'],
      'cat_exp_snack': ['瑞幸', '星巴克', '蜜雪冰城', '奶茶', '咖啡'],
      'cat_exp_food': ['食堂', '二食堂', '餐厅', '外卖', '面馆', '麻辣烫'],
      'cat_exp_shopping': ['淘宝', '京东', '超市', '便利店', '快递'],
      'cat_exp_study': ['打印', '书店', '教材'],
      'cat_inc_living': ['生活费'],
      'cat_inc_parttime': ['奖学金', '工资', '兼职'],
    };
    for (final entry in builtins.entries) {
      final cat = _categories[entry.key];
      if (cat == null || cat.archived || cat.type != catType) continue;
      for (final kw in entry.value) {
        if (cleaned.contains(kw.toLowerCase())) {
          return _snap(
            V2ClassificationDecision(
              categoryId: cat.id,
              source: V2ClassificationSource.builtinKeyword,
              matchedKeyword: kw,
            ),
          );
        }
      }
    }

    return _snap(
      const V2ClassificationDecision(
        categoryId: null,
        source: V2ClassificationSource.unclassified,
      ),
    );
  }

  @override
  Future<V2Snapshot<List<V2ReviewItem>>> listReviewItems({
    V2ReviewItemStatus? status = V2ReviewItemStatus.open,
    bool includeAllStatuses = false,
    String? ledgerId,
  }) async {
    await _hook('listReviewItems');
    _requireReadable();
    final list = _reviews.values
        .where((r) => includeAllStatuses || status == null || r.status == status)
        .toList()
      ..sort((a, b) => a.createdAt.compareTo(b.createdAt));
    return _snap(list);
  }

  @override
  Future<V2Snapshot<List<V2SourceLink>>> listSourceLinksForTransaction({
    required String transactionId,
    String? ledgerId,
  }) async {
    await _hook('listSourceLinksForTransaction');
    _requireReadable();
    return _snap(
      _sourceLinks.where((l) => l.transactionId == transactionId).toList(),
    );
  }

  @override
  Future<V2Snapshot<V2StagedImportBatchPreview?>> getStagedBatchPreview({
    required String batchId,
    String? ledgerId,
  }) async {
    await _hook('getStagedBatchPreview');
    _requireReadable();
    return _snap(_importBatches[batchId]);
  }

  // ---- 幂等写操作 ----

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
    await _hook('recordExpense', {'amountCents': amountCents, 'payee': payee});
    return _runIdempotent(ctx, 'exp:$amountCents:$accountId:$categoryId:$occurredAt:$payee:$note', () {
      if (amountCents <= 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '金额必须大于零');
      }
      if (categoryId != null) _requireCategory(categoryId, V2CategoryType.expense);
      final now = _nowMs();
      final id = txId ?? _nextId('tx');
      final date = _bizDateFromMs(occurredAt, bizDate);
      final tx = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: V2TxKind.expense,
        status: accountId == null
            ? V2TxStatus.pendingAccount
            : V2TxStatus.posted,
        amountCents: amountCents,
        occurredAt: occurredAt,
        occurredTimeEstimated: occurredTimeEstimated,
        bizDate: date,
        recordedAt: now,
        platform: platform,
        channel: channel,
        payee: payee,
        categoryId: categoryId,
        note: note,
        source: source,
        recordVersion: 1,
        manualOverrides: manualOverrides,
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = tx;
      final entries = <V2AccountEntry>[];
      if (accountId != null) {
        entries.add(
          _addEntry(
            tx: tx,
            accountId: accountId,
            role: V2EntryRole.primary,
            entryAt: occurredAt,
            entryDate: date,
            now: now,
          ),
        );
      } else {
        final revId = _nextId('rev');
        _reviews[revId] = V2ReviewItem(
          ledgerId: _activeLedgerId,
          id: revId,
          kind: V2ReviewItemKind.missingAccount,
          status: V2ReviewItemStatus.open,
          primaryTxId: id,
          conflictSummary: '已计消费 ${V2Money.formatCents(amountCents)}，扣款账户待核对',
          recordVersion: 1,
          createdAt: now,
          updatedAt: now,
        );
      }
      final rule = _rememberRule(V2TxKind.expense, rememberRule, now);
      return V2TransactionWriteResult(
        transaction: tx,
        entries: entries,
        upsertedRule: rule,
      );
    });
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
    await _hook('recordIncome', {'amountCents': amountCents, 'payee': payee});
    return _runIdempotent(ctx, 'inc:$amountCents:$accountId:$categoryId:$occurredAt:$payee:$note', () {
      if (amountCents <= 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '金额必须大于零');
      }
      if (categoryId != null) _requireCategory(categoryId, V2CategoryType.income);
      final now = _nowMs();
      final id = txId ?? _nextId('tx');
      final date = _bizDateFromMs(occurredAt, bizDate);
      final tx = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: V2TxKind.income,
        status: V2TxStatus.posted,
        amountCents: amountCents,
        occurredAt: occurredAt,
        occurredTimeEstimated: occurredTimeEstimated,
        bizDate: date,
        recordedAt: now,
        platform: platform,
        channel: channel,
        payee: payee,
        categoryId: categoryId,
        note: note,
        source: source,
        recordVersion: 1,
        manualOverrides: manualOverrides,
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = tx;
      final entry = _addEntry(
        tx: tx,
        accountId: accountId,
        role: V2EntryRole.primary,
        entryAt: occurredAt,
        entryDate: date,
        now: now,
      );
      final rule = _rememberRule(V2TxKind.income, rememberRule, now);
      return V2TransactionWriteResult(
        transaction: tx,
        entries: [entry],
        upsertedRule: rule,
      );
    });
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
    await _hook('assignAccountToPendingExpense', {'txId': transactionId});
    return _runIdempotent(ctx, 'assign:$transactionId:$expectedRecordVersion:$accountId', () {
      final tx = _txs[transactionId];
      if (tx == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '找不到交易');
      }
      if (tx.recordVersion != expectedRecordVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '交易版本已变化');
      }
      if (tx.kind != V2TxKind.expense || tx.status != V2TxStatus.pendingAccount) {
        throw const V2BridgeException('VALIDATION_ERROR', '仅待核支出允许补账户');
      }
      final now = _nowMs();
      final entry = _addEntry(
        tx: tx,
        accountId: accountId,
        role: V2EntryRole.primary,
        entryAt: entryAt ?? tx.occurredAt,
        entryDate: entryDate ?? tx.bizDate,
        now: now,
      );
      final updated = V2Transaction(
        ledgerId: tx.ledgerId,
        id: tx.id,
        kind: tx.kind,
        status: V2TxStatus.posted,
        amountCents: tx.amountCents,
        occurredAt: tx.occurredAt,
        occurredTimeEstimated: tx.occurredTimeEstimated,
        bizDate: tx.bizDate,
        recordedAt: tx.recordedAt,
        platform: tx.platform,
        channel: tx.channel,
        payee: tx.payee,
        categoryId: tx.categoryId,
        note: tx.note,
        source: tx.source,
        relatedTxId: tx.relatedTxId,
        recordVersion: tx.recordVersion + 1,
        manualOverrides: tx.manualOverrides,
        createdAt: tx.createdAt,
        updatedAt: now,
      );
      _txs[tx.id] = updated;
      for (final r in _reviews.values.toList()) {
        if (r.primaryTxId == tx.id &&
            r.kind == V2ReviewItemKind.missingAccount &&
            r.status == V2ReviewItemStatus.open) {
          _reviews[r.id] = V2ReviewItem(
            ledgerId: r.ledgerId,
            id: r.id,
            kind: r.kind,
            status: V2ReviewItemStatus.superseded,
            primaryTxId: r.primaryTxId,
            conflictSummary: r.conflictSummary,
            recordVersion: r.recordVersion + 1,
            createdAt: r.createdAt,
            updatedAt: now,
            resolvedAt: now,
          );
        }
      }
      return V2TransactionWriteResult(transaction: updated, entries: [entry]);
    });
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
    await _hook('recordTransferApplication');
    return _runIdempotent(
      ctx,
      'app:$fromAccountId:$toAccountId:$requestedAmountCents:$appliedAt',
      () {
        if (requestedAmountCents <= 0) {
          throw const V2BridgeException('VALIDATION_ERROR', '金额必须大于零');
        }
        _requireAccount(fromAccountId);
        if (toAccountId != null) {
          if (toAccountId == fromAccountId) {
            throw const V2BridgeException('VALIDATION_ERROR', '转出和转入账户不能相同');
          }
          _requireAccount(toAccountId);
        }
        return V2TransferApplicationResult(
          fromAccountId: fromAccountId,
          toAccountId: toAccountId,
          requestedAmountCents: requestedAmountCents,
          appliedAt: appliedAt,
          note: note,
        );
      },
      bumpRevision: false,
    );
  }

  V2TransactionWriteResult _doTransfer({
    required String fromAccountId,
    String? toAccountId,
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
  }) {
    if (amountCents <= 0) {
      throw const V2BridgeException('VALIDATION_ERROR', '金额必须大于零');
    }
    _requireAccount(fromAccountId);
    if (toAccountId != null) {
      if (toAccountId == fromAccountId) {
        throw const V2BridgeException('VALIDATION_ERROR', '转出和转入账户不能相同');
      }
      _requireAccount(toAccountId);
    }
    var principal = amountCents;
    if (feeSpec != null) {
      if (feeSpec.feeCents <= 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '手续费必须大于零');
      }
      if (feeSpec.mode == V2TransferFeeMode.includedInTotal) {
        if (amountCents <= feeSpec.feeCents) {
          throw const V2BridgeException('VALIDATION_ERROR', '总扣款必须大于手续费');
        }
        principal = amountCents - feeSpec.feeCents;
      }
    }
    final now = _nowMs();
    final id = txId ?? _nextId('tx');
    final date = _bizDateFromMs(occurredAt, bizDate);
    final tx = V2Transaction(
      ledgerId: _activeLedgerId,
      id: id,
      kind: V2TxKind.transfer,
      status: toAccountId == null ? V2TxStatus.inTransit : V2TxStatus.posted,
      amountCents: principal,
      occurredAt: occurredAt,
      occurredTimeEstimated: occurredTimeEstimated,
      bizDate: date,
      recordedAt: now,
      platform: platform,
      channel: channel,
      payee: payee,
      note: note,
      source: source,
      recordVersion: 1,
      manualOverrides: '',
      createdAt: now,
      updatedAt: now,
    );
    _txs[id] = tx;
    final outEntry = _addEntry(
      tx: tx,
      accountId: fromAccountId,
      role: V2EntryRole.transferOut,
      entryAt: occurredAt,
      entryDate: date,
      now: now,
    );
    final entries = <V2AccountEntry>[outEntry];
    if (toAccountId != null) {
      final arrAt = arrivedAt ?? occurredAt;
      final arrDate = arrivalDate ?? _bizDateFromMs(arrAt, null);
      entries.add(
        _addEntry(
          tx: tx,
          accountId: toAccountId,
          role: V2EntryRole.transferIn,
          entryAt: arrAt,
          entryDate: arrDate,
          now: now,
        ),
      );
    }
    V2Transaction? feeTx;
    V2AccountEntry? feeEntry;
    if (feeSpec != null) {
      final feeId = feeSpec.feeTxId ?? _nextId('fee');
      final fAt = feeSpec.feeAt ?? occurredAt;
      final fDate = feeSpec.feeDate ?? date;
      feeTx = V2Transaction(
        ledgerId: _activeLedgerId,
        id: feeId,
        kind: V2TxKind.fee,
        status: V2TxStatus.posted,
        amountCents: feeSpec.feeCents,
        occurredAt: fAt,
        occurredTimeEstimated: occurredTimeEstimated,
        bizDate: fDate,
        recordedAt: now,
        platform: platform,
        channel: channel,
        payee: payee,
        categoryId: feeSpec.categoryId,
        note: feeSpec.note.isNotEmpty ? feeSpec.note : '转账手续费',
        source: source,
        relatedTxId: id,
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[feeId] = feeTx;
      feeEntry = _addEntry(
        tx: feeTx,
        accountId: fromAccountId,
        role: V2EntryRole.primary,
        entryAt: fAt,
        entryDate: fDate,
        now: now,
      );
    }
    return V2TransactionWriteResult(
      transaction: tx,
      entries: entries,
      linkedFee: feeTx,
      linkedFeeEntry: feeEntry,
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
    await _hook('initiateTransfer');
    return _runIdempotent(ctx, 'initTr:$fromAccountId:$amountCents:$occurredAt', () {
      return _doTransfer(
        fromAccountId: fromAccountId,
        amountCents: amountCents,
        occurredAt: occurredAt,
        occurredTimeEstimated: occurredTimeEstimated,
        bizDate: bizDate,
        platform: platform,
        channel: channel,
        payee: payee,
        note: note,
        source: source,
        txId: txId,
        feeSpec: feeSpec,
      );
    });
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
    await _hook('completeTransfer');
    return _runIdempotent(ctx, 'compTr:$transferTxId:$toAccountId:$arrivedAt', () {
      final tx = _txs[transferTxId];
      if (tx == null ||
          tx.kind != V2TxKind.transfer ||
          tx.status != V2TxStatus.inTransit) {
        throw const V2BridgeException('VALIDATION_ERROR', '仅在途转账允许确认到账');
      }
      if (tx.recordVersion != expectedRecordVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '转账版本已变化');
      }
      final out = _activeEntriesFor(tx.id).first;
      if (out.accountId == toAccountId) {
        throw const V2BridgeException('VALIDATION_ERROR', '转出和转入账户不能相同');
      }
      final now = _nowMs();
      final inEntry = _addEntry(
        tx: tx,
        accountId: toAccountId,
        role: V2EntryRole.transferIn,
        entryAt: arrivedAt,
        entryDate: _bizDateFromMs(arrivedAt, arrivalDate),
        now: now,
      );
      final updated = V2Transaction(
        ledgerId: tx.ledgerId,
        id: tx.id,
        kind: tx.kind,
        status: V2TxStatus.posted,
        amountCents: tx.amountCents,
        occurredAt: tx.occurredAt,
        occurredTimeEstimated: tx.occurredTimeEstimated,
        bizDate: tx.bizDate,
        recordedAt: tx.recordedAt,
        platform: tx.platform,
        channel: tx.channel,
        payee: tx.payee,
        categoryId: tx.categoryId,
        note: tx.note,
        source: tx.source,
        relatedTxId: tx.relatedTxId,
        recordVersion: tx.recordVersion + 1,
        manualOverrides: tx.manualOverrides,
        createdAt: tx.createdAt,
        updatedAt: now,
      );
      _txs[tx.id] = updated;
      return V2TransactionWriteResult(
        transaction: updated,
        entries: [out, inEntry],
      );
    });
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> returnTransfer({
    required V2OperationContext ctx,
    required String transferTxId,
    required int expectedRecordVersion,
    required int returnedAt,
    String? returnDate,
  }) async {
    await _hook('returnTransfer');
    return _runIdempotent(ctx, 'retTr:$transferTxId:$returnedAt', () {
      final tx = _txs[transferTxId];
      if (tx == null ||
          tx.kind != V2TxKind.transfer ||
          tx.status != V2TxStatus.inTransit) {
        throw const V2BridgeException('VALIDATION_ERROR', '仅在途转账允许退回');
      }
      if (tx.recordVersion != expectedRecordVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '转账版本已变化');
      }
      final out = _activeEntriesFor(tx.id).first;
      final now = _nowMs();
      final retEntry = _addEntry(
        tx: tx,
        accountId: out.accountId,
        role: V2EntryRole.transferReturn,
        entryAt: returnedAt,
        entryDate: _bizDateFromMs(returnedAt, returnDate),
        now: now,
      );
      final updated = V2Transaction(
        ledgerId: tx.ledgerId,
        id: tx.id,
        kind: tx.kind,
        status: V2TxStatus.returned,
        amountCents: tx.amountCents,
        occurredAt: tx.occurredAt,
        occurredTimeEstimated: tx.occurredTimeEstimated,
        bizDate: tx.bizDate,
        recordedAt: tx.recordedAt,
        platform: tx.platform,
        channel: tx.channel,
        payee: tx.payee,
        categoryId: tx.categoryId,
        note: tx.note,
        source: tx.source,
        relatedTxId: tx.relatedTxId,
        recordVersion: tx.recordVersion + 1,
        manualOverrides: tx.manualOverrides,
        createdAt: tx.createdAt,
        updatedAt: now,
      );
      _txs[tx.id] = updated;
      return V2TransactionWriteResult(
        transaction: updated,
        entries: [out, retEntry],
      );
    });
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
    await _hook('recordCompletedTransfer');
    return _runIdempotent(
      ctx,
      'comp:$fromAccountId:$toAccountId:$amountCents:$occurredAt:${feeSpec?.feeCents}',
      () => _doTransfer(
        fromAccountId: fromAccountId,
        toAccountId: toAccountId,
        amountCents: amountCents,
        occurredAt: occurredAt,
        arrivedAt: arrivedAt,
        arrivalDate: arrivalDate,
        occurredTimeEstimated: occurredTimeEstimated,
        bizDate: bizDate,
        platform: platform,
        channel: channel,
        payee: payee,
        note: note,
        source: source,
        txId: txId,
        feeSpec: feeSpec,
      ),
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
    await _hook('recordTransferFee');
    return _runIdempotent(ctx, 'fee:$transferTxId:$feeCents:$occurredAt', () {
      final transfer = _txs[transferTxId];
      if (transfer == null ||
          transfer.kind != V2TxKind.transfer ||
          transfer.status == V2TxStatus.voided) {
        throw const V2BridgeException('VALIDATION_ERROR', '手续费须关联有效转账');
      }
      final now = _nowMs();
      final id = txId ?? _nextId('fee');
      final date = _bizDateFromMs(occurredAt, bizDate);
      final fee = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: V2TxKind.fee,
        status: V2TxStatus.posted,
        amountCents: feeCents,
        occurredAt: occurredAt,
        occurredTimeEstimated: false,
        bizDate: date,
        recordedAt: now,
        platform: '',
        channel: '',
        payee: '',
        categoryId: categoryId,
        note: note,
        source: source,
        relatedTxId: transferTxId,
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = fee;
      final entry = _addEntry(
        tx: fee,
        accountId: accountId,
        role: V2EntryRole.primary,
        entryAt: occurredAt,
        entryDate: date,
        now: now,
      );
      return V2TransactionWriteResult(transaction: fee, entries: [entry]);
    });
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
    await _hook('recordRefund', {'originalTxId': originalTxId});
    return _runIdempotent(ctx, 'ref:$originalTxId:$amountCents:$accountId:$refundedAt', () {
      if (amountCents <= 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '金额必须大于零');
      }
      final orig = _txs[originalTxId];
      if (orig == null ||
          (orig.kind != V2TxKind.expense && orig.kind != V2TxKind.fee) ||
          orig.status == V2TxStatus.voided) {
        throw const V2BridgeException('VALIDATION_ERROR', '退款原单无效');
      }
      if (_refundedFor(originalTxId) + amountCents > orig.amountCents) {
        throw const V2BridgeException('VALIDATION_ERROR', '累计退款超过原单金额');
      }
      final now = _nowMs();
      final id = txId ?? _nextId('ref');
      final date = _bizDateFromMs(refundedAt, refundEntryDate);
      final refund = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: V2TxKind.refund,
        status: V2TxStatus.posted,
        amountCents: amountCents,
        occurredAt: refundedAt,
        occurredTimeEstimated: false,
        bizDate: date,
        recordedAt: now,
        platform: platform,
        channel: channel,
        payee: payee.isNotEmpty ? payee : orig.payee,
        note: note,
        source: source,
        relatedTxId: originalTxId,
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = refund;
      final entry = _addEntry(
        tx: refund,
        accountId: accountId,
        role: V2EntryRole.primary,
        entryAt: refundedAt,
        entryDate: date,
        now: now,
      );
      return V2TransactionWriteResult(transaction: refund, entries: [entry]);
    });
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
    await _hook('editTransaction', {'txId': transactionId});
    return _runIdempotent(
      ctx,
      'edit:$transactionId:$expectedRecordVersion:${amountCents.value}:${payee.value}:${note.value}:${categoryId.isSet}:${categoryId.value}',
      () {
        final old = _txs[transactionId];
        if (old == null) {
          throw const V2BridgeException('VALIDATION_ERROR', '找不到交易');
        }
        if (old.recordVersion != expectedRecordVersion) {
          throw const V2BridgeException('VERSION_CONFLICT', '交易版本已变化');
        }
        if (old.status == V2TxStatus.voided) {
          throw const V2BridgeException('VALIDATION_ERROR', '不能编辑已撤销交易');
        }
        if (old.kind == V2TxKind.transfer) {
          throw const V2BridgeException('VALIDATION_ERROR', '不能单边修改转账');
        }
        final nextAmount = amountCents.isSet ? amountCents.value! : old.amountCents;
        if (nextAmount <= 0) {
          throw const V2BridgeException('VALIDATION_ERROR', '金额必须大于零');
        }
        if ((old.kind == V2TxKind.expense || old.kind == V2TxKind.fee) &&
            nextAmount < _refundedFor(old.id)) {
          throw const V2BridgeException('VALIDATION_ERROR', '原单金额不能低于累计有效退款');
        }
        final nextCat = categoryId.isSet ? categoryId.value : old.categoryId;
        if (nextCat != null) {
          _requireCategory(
            nextCat,
            old.kind == V2TxKind.income
                ? V2CategoryType.income
                : V2CategoryType.expense,
          );
        }
        final now = _nowMs();
        final updated = V2Transaction(
          ledgerId: old.ledgerId,
          id: old.id,
          kind: old.kind,
          status: old.status,
          amountCents: nextAmount,
          occurredAt: occurredAt.isSet ? occurredAt.value! : old.occurredAt,
          occurredTimeEstimated: occurredTimeEstimated.isSet
              ? occurredTimeEstimated.value!
              : old.occurredTimeEstimated,
          bizDate: bizDate.isSet ? bizDate.value! : old.bizDate,
          recordedAt: old.recordedAt,
          platform: platform.isSet ? platform.value! : old.platform,
          channel: channel.isSet ? channel.value! : old.channel,
          payee: payee.isSet ? payee.value! : old.payee,
          categoryId: nextCat,
          note: note.isSet ? note.value! : old.note,
          source: old.source,
          relatedTxId: old.relatedTxId,
          recordVersion: old.recordVersion + 1,
          manualOverrides: manualOverrides.isSet
              ? manualOverrides.value!
              : old.manualOverrides,
          createdAt: old.createdAt,
          updatedAt: now,
        );
        _txs[old.id] = updated;
        var entries = _activeEntriesFor(old.id);
        if (old.status == V2TxStatus.posted && entries.isNotEmpty) {
          final orig = entries.first;
          final nextAcc = accountId.isSet ? accountId.value! : orig.accountId;
          if (nextAmount != old.amountCents ||
              nextAcc != orig.accountId ||
              updated.bizDate != old.bizDate ||
              updated.occurredAt != old.occurredAt) {
            _deactivateEntriesFor(old.id);
            entries = [
              _addEntry(
                tx: updated,
                accountId: nextAcc,
                role: V2EntryRole.primary,
                entryAt: updated.occurredAt == old.occurredAt
                    ? orig.entryAt
                    : updated.occurredAt,
                entryDate: updated.bizDate == old.bizDate
                    ? orig.entryDate
                    : updated.bizDate,
                now: now,
              ),
            ];
          }
        }
        final rule = _rememberRule(updated.kind, rememberRule, now);
        return V2TransactionWriteResult(
          transaction: updated,
          entries: entries,
          upsertedRule: rule,
        );
      },
    );
  }

  @override
  Future<V2WriteOutcome<V2TransactionWriteResult>> voidTransaction({
    required V2OperationContext ctx,
    required String transactionId,
    required int expectedRecordVersion,
    bool voidLinkedFees = false,
  }) async {
    await _hook('voidTransaction', {'txId': transactionId});
    return _runIdempotent(ctx, 'void:$transactionId:$expectedRecordVersion:$voidLinkedFees', () {
      final tx = _txs[transactionId];
      if (tx == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '找不到交易');
      }
      if (tx.recordVersion != expectedRecordVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '交易版本已变化');
      }
      if (tx.status == V2TxStatus.voided) {
        throw const V2BridgeException('VALIDATION_ERROR', '交易已经撤销');
      }
      if ((tx.kind == V2TxKind.expense || tx.kind == V2TxKind.fee) &&
          _refundedFor(tx.id) > 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '请先撤销关联退款');
      }
      final now = _nowMs();
      if (tx.kind == V2TxKind.transfer) {
        final fees = _txs.values
            .where((f) =>
                f.relatedTxId == tx.id &&
                f.kind == V2TxKind.fee &&
                f.status != V2TxStatus.voided)
            .toList();
        if (fees.isNotEmpty && !voidLinkedFees) {
          throw const V2BridgeException('VALIDATION_ERROR', '请确认同时撤销关联手续费');
        }
        for (final f in fees) {
          _voidSingle(f, now);
        }
      }
      final voided = _voidSingle(tx, now);
      return V2TransactionWriteResult(transaction: voided);
    });
  }

  V2Transaction _voidSingle(V2Transaction tx, int now) {
    _deactivateEntriesFor(tx.id);
    for (var i = 0; i < _sourceLinks.length; i++) {
      final l = _sourceLinks[i];
      if (l.transactionId == tx.id &&
          l.disposition == V2SourceLinkDisposition.active) {
        _sourceLinks[i] = V2SourceLink(
          ledgerId: l.ledgerId,
          id: l.id,
          transactionId: l.transactionId,
          sourceKind: l.sourceKind,
          platform: l.platform,
          platformAccountScope: l.platformAccountScope,
          eventType: l.eventType,
          externalBusinessId: l.externalBusinessId,
          fileFingerprint: l.fileFingerprint,
          rowIndex: l.rowIndex,
          disposition: V2SourceLinkDisposition.voided,
          rawStatus: l.rawStatus,
          createdAt: l.createdAt,
          updatedAt: now,
        );
      }
    }
    for (final r in _reviews.values.toList()) {
      if (r.primaryTxId == tx.id &&
          r.kind == V2ReviewItemKind.missingAccount &&
          r.status == V2ReviewItemStatus.open) {
        _reviews[r.id] = V2ReviewItem(
          ledgerId: r.ledgerId,
          id: r.id,
          kind: r.kind,
          status: V2ReviewItemStatus.superseded,
          primaryTxId: r.primaryTxId,
          conflictSummary: r.conflictSummary,
          recordVersion: r.recordVersion + 1,
          createdAt: r.createdAt,
          updatedAt: now,
          resolvedAt: now,
        );
      }
    }
    final next = V2Transaction(
      ledgerId: tx.ledgerId,
      id: tx.id,
      kind: tx.kind,
      status: V2TxStatus.voided,
      amountCents: tx.amountCents,
      occurredAt: tx.occurredAt,
      occurredTimeEstimated: tx.occurredTimeEstimated,
      bizDate: tx.bizDate,
      recordedAt: tx.recordedAt,
      platform: tx.platform,
      channel: tx.channel,
      payee: tx.payee,
      categoryId: tx.categoryId,
      note: tx.note,
      source: tx.source,
      relatedTxId: tx.relatedTxId,
      recordVersion: tx.recordVersion + 1,
      manualOverrides: tx.manualOverrides,
      createdAt: tx.createdAt,
      updatedAt: now,
    );
    _txs[tx.id] = next;
    return next;
  }

  // ---- 账户 / 分类 / 预算 / 规则管理 ----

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
    await _hook('createAccount');
    return _runIdempotent(ctx, 'cAcc:$name:$initialBalanceCents', () {
      if (name.trim().isEmpty) {
        throw const V2BridgeException('VALIDATION_ERROR', '账户名称不能为空');
      }
      if (initialBalanceCents < 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '期初余额不能为负数');
      }
      final now = _nowMs();
      final id = accountId ?? _nextId('acc');
      final acc = V2Account(
        ledgerId: _activeLedgerId,
        id: id,
        name: name.trim(),
        iconName: iconName,
        colorValue: colorValue,
        initialBalanceCents: initialBalanceCents,
        sortOrder: sortOrder,
        isDefault: false,
        archived: false,
        createdAt: now,
        updatedAt: now,
      );
      _accounts[id] = acc;
      return acc;
    });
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
    await _hook('updateAccount');
    return _runIdempotent(ctx, 'uAcc:$accountId:$name:$initialBalanceCents', () {
      final old = _requireAccount(accountId, includeArchived: true);
      if (name.trim().isEmpty) {
        throw const V2BridgeException('VALIDATION_ERROR', '账户名称不能为空');
      }
      if (initialBalanceCents < 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '期初余额不能为负数');
      }
      final next = V2Account(
        ledgerId: old.ledgerId,
        id: old.id,
        name: name.trim(),
        iconName: iconName,
        colorValue: colorValue,
        initialBalanceCents: initialBalanceCents,
        sortOrder: sortOrder,
        isDefault: old.isDefault,
        archived: old.archived,
        createdAt: old.createdAt,
        updatedAt: _nowMs(),
      );
      _accounts[old.id] = next;
      return next;
    });
  }

  @override
  Future<V2WriteOutcome<V2Account>> archiveAccount({
    required V2OperationContext ctx,
    required String accountId,
    bool archived = true,
  }) async {
    await _hook('archiveAccount');
    return _runIdempotent(ctx, 'archAcc:$accountId:$archived', () {
      final old = _requireAccount(accountId, includeArchived: true);
      if (archived) {
        final others = _accounts.values
            .where((a) => !a.archived && a.id != accountId)
            .length;
        if (others == 0) {
          throw const V2BridgeException('VALIDATION_ERROR', '至少保留一个可用账户');
        }
      }
      final next = V2Account(
        ledgerId: old.ledgerId,
        id: old.id,
        name: old.name,
        iconName: old.iconName,
        colorValue: old.colorValue,
        initialBalanceCents: old.initialBalanceCents,
        sortOrder: old.sortOrder,
        isDefault: old.isDefault,
        archived: archived,
        createdAt: old.createdAt,
        updatedAt: _nowMs(),
      );
      _accounts[old.id] = next;
      return next;
    });
  }

  @override
  Future<V2WriteOutcome<V2Account>> setAccountInitialBalance({
    required V2OperationContext ctx,
    required String accountId,
    required int initialBalanceCents,
  }) async {
    await _hook('setAccountInitialBalance');
    return _runIdempotent(ctx, 'bal:$accountId:$initialBalanceCents', () {
      if (initialBalanceCents < 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '期初余额不能为负数');
      }
      final old = _requireAccount(accountId);
      final next = V2Account(
        ledgerId: old.ledgerId,
        id: old.id,
        name: old.name,
        iconName: old.iconName,
        colorValue: old.colorValue,
        initialBalanceCents: initialBalanceCents,
        sortOrder: old.sortOrder,
        isDefault: old.isDefault,
        archived: old.archived,
        createdAt: old.createdAt,
        updatedAt: _nowMs(),
      );
      _accounts[old.id] = next;
      return next;
    });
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
    await _hook('createCategory');
    return _runIdempotent(ctx, 'cCat:$name:${type.code}', () {
      if (name.trim().isEmpty) {
        throw const V2BridgeException('VALIDATION_ERROR', '分类名称不能为空');
      }
      final now = _nowMs();
      final id = categoryId ?? _nextId('cat');
      final cat = V2Category(
        ledgerId: _activeLedgerId,
        id: id,
        name: name.trim(),
        type: type,
        iconName: iconName,
        colorValue: colorValue,
        sortOrder: sortOrder,
        isDefault: false,
        archived: false,
        createdAt: now,
        updatedAt: now,
      );
      _categories[id] = cat;
      return cat;
    });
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
    await _hook('updateCategory');
    return _runIdempotent(ctx, 'uCat:$categoryId:$name', () {
      final old = _categories[categoryId];
      if (old == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '分类不存在');
      }
      if (name.trim().isEmpty) {
        throw const V2BridgeException('VALIDATION_ERROR', '分类名称不能为空');
      }
      final next = V2Category(
        ledgerId: old.ledgerId,
        id: old.id,
        name: name.trim(),
        type: old.type,
        iconName: iconName,
        colorValue: colorValue,
        sortOrder: sortOrder,
        isDefault: old.isDefault,
        archived: old.archived,
        createdAt: old.createdAt,
        updatedAt: _nowMs(),
      );
      _categories[old.id] = next;
      return next;
    });
  }

  @override
  Future<V2WriteOutcome<V2Category>> archiveCategory({
    required V2OperationContext ctx,
    required String categoryId,
    bool archived = true,
  }) async {
    await _hook('archiveCategory');
    return _runIdempotent(ctx, 'archCat:$categoryId:$archived', () {
      final old = _categories[categoryId];
      if (old == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '分类不存在');
      }
      if (archived) {
        final others = _categories.values
            .where((c) => !c.archived && c.type == old.type && c.id != categoryId)
            .length;
        if (others == 0) {
          throw const V2BridgeException('VALIDATION_ERROR', '同方向至少保留一个可用分类');
        }
      }
      final next = V2Category(
        ledgerId: old.ledgerId,
        id: old.id,
        name: old.name,
        type: old.type,
        iconName: old.iconName,
        colorValue: old.colorValue,
        sortOrder: old.sortOrder,
        isDefault: old.isDefault,
        archived: archived,
        createdAt: old.createdAt,
        updatedAt: _nowMs(),
      );
      _categories[old.id] = next;
      return next;
    });
  }

  @override
  Future<V2WriteOutcome<V2Budget>> upsertBudget({
    required V2OperationContext ctx,
    required String yearMonth,
    required String categoryId,
    required int amountCents,
    String? budgetId,
  }) async {
    await _hook('upsertBudget');
    return _runIdempotent(ctx, 'bud:$yearMonth:$categoryId:$amountCents', () {
      if (amountCents <= 0) {
        throw const V2BridgeException('VALIDATION_ERROR', '预算金额必须大于零');
      }
      if (categoryId != kV2TotalBudgetCategoryId) {
        _requireCategory(categoryId, V2CategoryType.expense);
      }
      final key = '$yearMonth::$categoryId';
      final existing = _budgets[key];
      final b = V2Budget(
        ledgerId: _activeLedgerId,
        id: existing?.id ?? budgetId ?? _nextId('bud'),
        yearMonth: yearMonth,
        categoryId: categoryId,
        amountCents: amountCents,
        updatedAt: _nowMs(),
        isTotalBudget: categoryId == kV2TotalBudgetCategoryId,
      );
      _budgets[key] = b;
      return b;
    });
  }

  @override
  Future<V2WriteOutcome<bool>> deleteBudget({
    required V2OperationContext ctx,
    required String yearMonth,
    required String categoryId,
  }) async {
    await _hook('deleteBudget');
    return _runIdempotent(ctx, 'delBud:$yearMonth:$categoryId', () {
      return _budgets.remove('$yearMonth::$categoryId') != null;
    });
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
    await _hook('upsertPayeeRule');
    return _runIdempotent(
      ctx,
      'rule:${direction.code}:$payeeKeyword:$categoryId:$defaultNote:$ruleId',
      () {
        final now = _nowMs();
        final kind = direction == V2RuleDirection.income
            ? V2TxKind.income
            : V2TxKind.expense;
        if (ruleId != null && _rules.containsKey(ruleId)) {
          final old = _rules[ruleId]!;
          final norm = _normalizeKeyword(payeeKeyword);
          if (norm.isEmpty) {
            throw const V2BridgeException('VALIDATION_ERROR', '规则关键词不能为空');
          }
          _rules.removeWhere(
            (k, v) =>
                k != ruleId &&
                v.direction == direction &&
                v.normalizedKeyword == norm,
          );
          final next = V2PayeeRule(
            ledgerId: _activeLedgerId,
            id: ruleId,
            direction: direction,
            payeeKeyword: payeeKeyword.trim(),
            normalizedKeyword: norm,
            categoryId: categoryId,
            defaultNote:
                preserveExistingDefaultNote && defaultNote.isEmpty
                    ? old.defaultNote
                    : defaultNote,
            createdAt: old.createdAt,
            updatedAt: now,
          );
          _rules[ruleId] = next;
          return next;
        }
        return _rememberRule(
          kind,
          V2PayeeRuleUpsertDraft(
            payeeKeyword: payeeKeyword,
            categoryId: categoryId,
            defaultNote:
                preserveExistingDefaultNote && defaultNote.isEmpty
                    ? null
                    : defaultNote,
            preserveExistingDefaultNote: preserveExistingDefaultNote,
          ),
          now,
        )!;
      },
    );
  }

  @override
  Future<V2WriteOutcome<bool>> deletePayeeRule({
    required V2OperationContext ctx,
    required String ruleId,
  }) async {
    await _hook('deletePayeeRule');
    return _runIdempotent(ctx, 'delRule:$ruleId', () {
      return _rules.remove(ruleId) != null;
    });
  }

  // ---- 摄入、待核对裁决与导入 ----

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
    await _hook('ingestClue', {'sourceKind': sourceKind.code, 'payee': payee});
    return _runIdempotent(
      ctx,
      'ingest:${sourceKind.code}:$amountCents:$occurredAt:$payee:$externalBusinessId',
      () {
        final now = _nowMs();
        final clue = V2ReviewCluePayload(
          sourceKind: sourceKind,
          eventType: eventType,
          txKind: txKind,
          amountCents: amountCents,
          occurredAt: occurredAt,
          occurredTimeEstimated: occurredTimeEstimated,
          bizDate: bizDate,
          platform: platform,
          platformAccountScope: platformAccountScope,
          channel: channel,
          payee: payee,
          categoryId: manualCategoryId,
          accountId: accountId,
          note: note,
          billCategoryHint: billCategoryHint,
          externalBusinessId: externalBusinessId,
          relatedBusinessId: relatedBusinessId,
          fileFingerprint: fileFingerprint,
          rowIndex: rowIndex,
          rawStatus: rawStatus,
        );
        if (amountCents == null ||
            amountCents <= 0 ||
            txKind == null ||
            occurredAt == null) {
          final revId = _nextId('rev');
          final item = V2ReviewItem(
            ledgerId: _activeLedgerId,
            id: revId,
            kind: V2ReviewItemKind.ambiguousClue,
            status: V2ReviewItemStatus.open,
            clue: clue,
            conflictSummary: '线索信息不完整，请核实后入账',
            recordVersion: 1,
            createdAt: now,
            updatedAt: now,
          );
          _reviews[revId] = item;
          return V2IngestionResult(
            outcome: V2IngestionOutcomeKind.queuedForReview,
            reviewItem: item,
            message: '已加入待核对',
          );
        }
        final date = _bizDateFromMs(occurredAt, bizDate);
        // 相似重复检测（无单号且同金额同日）
        final candidates = _txs.values
            .where((t) =>
                t.status != V2TxStatus.voided &&
                t.kind == txKind &&
                t.amountCents == amountCents &&
                t.bizDate == date)
            .map((t) => t.id)
            .toList();
        if (candidates.isNotEmpty && externalBusinessId.isEmpty) {
          final revId = _nextId('rev');
          final item = V2ReviewItem(
            ledgerId: _activeLedgerId,
            id: revId,
            kind: V2ReviewItemKind.suspectedDuplicate,
            status: V2ReviewItemStatus.open,
            primaryTxId: candidates.first,
            candidateTxIds: candidates,
            clue: clue,
            conflictSummary:
                '发现疑似重复记录（${V2Money.formatCents(amountCents)}），目前仅计 1 笔',
            recordVersion: 1,
            createdAt: now,
            updatedAt: now,
          );
          _reviews[revId] = item;
          return V2IngestionResult(
            outcome: V2IngestionOutcomeKind.queuedForReview,
            reviewItem: item,
            message: '疑似重复，已转待核对',
          );
        }
        final id = txId ?? _nextId('tx');
        final status = txKind == V2TxKind.expense && accountId == null
            ? V2TxStatus.pendingAccount
            : V2TxStatus.posted;
        final tx = V2Transaction(
          ledgerId: _activeLedgerId,
          id: id,
          kind: txKind,
          status: status,
          amountCents: amountCents,
          occurredAt: occurredAt,
          occurredTimeEstimated: occurredTimeEstimated,
          bizDate: date,
          recordedAt: now,
          platform: platform,
          channel: channel,
          payee: payee,
          categoryId: manualCategoryId,
          note: note,
          source: sourceKind.code,
          relatedTxId: relatedTxId,
          recordVersion: 1,
          manualOverrides: '',
          createdAt: now,
          updatedAt: now,
        );
        _txs[id] = tx;
        final entries = <V2AccountEntry>[];
        if (accountId != null) {
          entries.add(
            _addEntry(
              tx: tx,
              accountId: accountId,
              role: V2EntryRole.primary,
              entryAt: occurredAt,
              entryDate: date,
              now: now,
            ),
          );
        }
        V2ReviewItem? missingAccReview;
        if (status == V2TxStatus.pendingAccount) {
          final revId = _nextId('rev');
          missingAccReview = V2ReviewItem(
            ledgerId: _activeLedgerId,
            id: revId,
            kind: V2ReviewItemKind.missingAccount,
            status: V2ReviewItemStatus.open,
            primaryTxId: id,
            clue: clue,
            conflictSummary: '已计消费 ${V2Money.formatCents(amountCents)}，还没扣账户',
            recordVersion: 1,
            createdAt: now,
            updatedAt: now,
          );
          _reviews[revId] = missingAccReview;
        }
        final link = V2SourceLink(
          ledgerId: _activeLedgerId,
          id: _nextId('lnk'),
          transactionId: id,
          sourceKind: sourceKind,
          platform: platform,
          platformAccountScope: platformAccountScope,
          eventType: eventType,
          externalBusinessId: externalBusinessId,
          fileFingerprint: fileFingerprint,
          rowIndex: rowIndex,
          disposition: V2SourceLinkDisposition.active,
          rawStatus: rawStatus,
          createdAt: now,
          updatedAt: now,
        );
        _sourceLinks.add(link);
        return V2IngestionResult(
          outcome: status == V2TxStatus.pendingAccount
              ? V2IngestionOutcomeKind.postedPendingAccount
              : V2IngestionOutcomeKind.posted,
          transaction: tx,
          entries: entries,
          sourceLink: link,
          reviewItem: missingAccReview,
          message: status == V2TxStatus.pendingAccount ? '已计消费，账户待核对' : '已入账',
        );
      },
    );
  }

  V2ReviewItem _closeReview(
    V2ReviewItem item,
    V2ReviewItemStatus status,
    String? primaryTxId,
    int now,
  ) {
    final closed = V2ReviewItem(
      ledgerId: item.ledgerId,
      id: item.id,
      kind: item.kind,
      status: status,
      primaryTxId: primaryTxId ?? item.primaryTxId,
      candidateTxIds: item.candidateTxIds,
      clue: null, // 核对结案立即清空临时线索（R07）
      conflictSummary: item.conflictSummary,
      recordVersion: item.recordVersion + 1,
      createdAt: item.createdAt,
      updatedAt: now,
      resolvedAt: now,
    );
    _reviews[item.id] = closed;
    return closed;
  }

  V2ReviewItem _requireOpenReview(String id, int expectedVersion) {
    final item = _reviews[id];
    if (item == null || item.status != V2ReviewItemStatus.open) {
      throw const V2BridgeException('VALIDATION_ERROR', '待核对项不存在或已处理');
    }
    if (item.recordVersion != expectedVersion) {
      throw const V2BridgeException('VERSION_CONFLICT', '待核对项版本已变化');
    }
    return item;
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
    await _hook('resolveAsSame');
    return _runIdempotent(ctx, 'same:$reviewItemId:$targetTxId', () {
      final item = _requireOpenReview(reviewItemId, expectedReviewVersion);
      final target = _txs[targetTxId];
      if (target == null || target.recordVersion != expectedTargetTxVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '目标交易不存在或版本变化');
      }
      final now = _nowMs();
      var entries = _activeEntriesFor(target.id);
      var status = target.status;
      if (target.status == V2TxStatus.pendingAccount &&
          assignAccountId != null) {
        entries = [
          _addEntry(
            tx: target,
            accountId: assignAccountId,
            role: V2EntryRole.primary,
            entryAt: entryAt ?? target.occurredAt,
            entryDate: entryDate ?? target.bizDate,
            now: now,
          ),
        ];
        status = V2TxStatus.posted;
      }
      final updated = V2Transaction(
        ledgerId: target.ledgerId,
        id: target.id,
        kind: target.kind,
        status: status,
        amountCents: target.amountCents,
        occurredAt: target.occurredAt,
        occurredTimeEstimated: target.occurredTimeEstimated,
        bizDate: target.bizDate,
        recordedAt: target.recordedAt,
        platform: target.platform,
        channel: target.channel,
        payee: chosenPayee.isSet ? chosenPayee.value! : target.payee,
        categoryId:
            chosenCategoryId.isSet ? chosenCategoryId.value : target.categoryId,
        note: chosenNote.isSet ? chosenNote.value! : target.note,
        source: target.source,
        relatedTxId: target.relatedTxId,
        recordVersion: target.recordVersion + 1,
        manualOverrides: target.manualOverrides,
        createdAt: target.createdAt,
        updatedAt: now,
      );
      _txs[target.id] = updated;
      final closed =
          _closeReview(item, V2ReviewItemStatus.resolvedSame, updated.id, now);
      return V2ReviewResolutionResult(
        reviewItem: closed,
        transaction: updated,
        entries: entries,
      );
    });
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
    await _hook('resolveAsSeparate');
    return _runIdempotent(ctx, 'sep:$reviewItemId:$accountId', () {
      final item = _requireOpenReview(reviewItemId, expectedReviewVersion);
      final clue = item.clue;
      if (clue == null || clue.amountCents == null || clue.txKind == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '缺少线索金额或方向');
      }
      final now = _nowMs();
      final id = txId ?? _nextId('tx');
      final at = occurredAt ?? clue.occurredAt ?? now;
      final date = _bizDateFromMs(at, bizDate ?? clue.bizDate);
      final acc = accountId ?? clue.accountId;
      final tx = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: clue.txKind!,
        status: acc == null && clue.txKind == V2TxKind.expense
            ? V2TxStatus.pendingAccount
            : V2TxStatus.posted,
        amountCents: clue.amountCents!,
        occurredAt: at,
        occurredTimeEstimated: clue.occurredTimeEstimated,
        bizDate: date,
        recordedAt: now,
        platform: clue.platform,
        channel: clue.channel,
        payee: payee ?? clue.payee,
        categoryId: categoryId ?? clue.categoryId,
        note: note ?? clue.note,
        source: clue.sourceKind.code,
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = tx;
      final entries = acc == null
          ? <V2AccountEntry>[]
          : [
              _addEntry(
                tx: tx,
                accountId: acc,
                role: V2EntryRole.primary,
                entryAt: at,
                entryDate: date,
                now: now,
              ),
            ];
      final closed =
          _closeReview(item, V2ReviewItemStatus.resolvedSeparate, id, now);
      return V2ReviewResolutionResult(
        reviewItem: closed,
        transaction: tx,
        entries: entries,
      );
    });
  }

  @override
  Future<V2WriteOutcome<V2GroupPairingResult>> resolveGroupPairing({
    required V2OperationContext ctx,
    required List<V2GroupPairingAssignment> assignments,
  }) async {
    await _hook('resolveGroupPairing');
    final results = <V2ReviewResolutionResult>[];
    for (var i = 0; i < assignments.length; i++) {
      final a = assignments[i];
      final subCtx = V2OperationContext(
        ledgerId: ctx.ledgerId,
        expectedGeneration: ctx.expectedGeneration,
        operationId: '${ctx.operationId}#$i',
      );
      if (a.matchedExistingTxId != null) {
        final res = await resolveAsSame(
          ctx: subCtx,
          reviewItemId: a.reviewItemId,
          expectedReviewVersion: a.expectedReviewVersion,
          targetTxId: a.matchedExistingTxId!,
          expectedTargetTxVersion: a.expectedExistingTxVersion ?? 1,
          assignAccountId: a.accountIdForNewOrAssign,
        );
        results.add(res.data);
      } else {
        final res = await resolveAsSeparate(
          ctx: subCtx,
          reviewItemId: a.reviewItemId,
          expectedReviewVersion: a.expectedReviewVersion,
          accountId: a.accountIdForNewOrAssign,
          categoryId: a.categoryId,
          txId: a.newTxId,
        );
        results.add(res.data);
      }
    }
    return V2WriteOutcome<V2GroupPairingResult>(
      revision: _revision,
      replayed: false,
      data: V2GroupPairingResult(resolutions: results),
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
    await _hook('resolveMissingAccount');
    return _runIdempotent(ctx, 'missAcc:$reviewItemId:$accountId', () {
      final item = _requireOpenReview(reviewItemId, expectedReviewVersion);
      final txId = item.primaryTxId;
      if (txId == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '缺少关联交易');
      }
      final tx = _txs[txId];
      if (tx == null || tx.recordVersion != expectedTxVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '交易版本已变化');
      }
      final now = _nowMs();
      final entry = _addEntry(
        tx: tx,
        accountId: accountId,
        role: V2EntryRole.primary,
        entryAt: entryAt ?? tx.occurredAt,
        entryDate: entryDate ?? tx.bizDate,
        now: now,
      );
      final updated = V2Transaction(
        ledgerId: tx.ledgerId,
        id: tx.id,
        kind: tx.kind,
        status: V2TxStatus.posted,
        amountCents: tx.amountCents,
        occurredAt: tx.occurredAt,
        occurredTimeEstimated: tx.occurredTimeEstimated,
        bizDate: tx.bizDate,
        recordedAt: tx.recordedAt,
        platform: tx.platform,
        channel: tx.channel,
        payee: tx.payee,
        categoryId: tx.categoryId,
        note: tx.note,
        source: tx.source,
        relatedTxId: tx.relatedTxId,
        recordVersion: tx.recordVersion + 1,
        manualOverrides: tx.manualOverrides,
        createdAt: tx.createdAt,
        updatedAt: now,
      );
      _txs[tx.id] = updated;
      final closed =
          _closeReview(item, V2ReviewItemStatus.resolvedPosted, tx.id, now);
      return V2ReviewResolutionResult(
        reviewItem: closed,
        transaction: updated,
        entries: [entry],
      );
    });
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
    await _hook('resolveAmbiguousClue');
    return _runIdempotent(ctx, 'amb:$reviewItemId:${txKind.code}:$amountCents', () {
      final item = _requireOpenReview(reviewItemId, expectedReviewVersion);
      final now = _nowMs();
      final id = txId ?? _nextId('tx');
      final date = _bizDateFromMs(occurredAt, bizDate);
      final tx = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: txKind,
        status: txKind == V2TxKind.expense && accountId == null
            ? V2TxStatus.pendingAccount
            : V2TxStatus.posted,
        amountCents: amountCents,
        occurredAt: occurredAt,
        occurredTimeEstimated: false,
        bizDate: date,
        recordedAt: now,
        platform: item.clue?.platform ?? '',
        channel: item.clue?.channel ?? '',
        payee: payee ?? item.clue?.payee ?? '',
        categoryId: categoryId,
        note: note ?? item.clue?.note ?? '',
        source: item.clue?.sourceKind.code ?? 'manual',
        relatedTxId: relatedTxId,
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = tx;
      final entries = accountId == null
          ? <V2AccountEntry>[]
          : [
              _addEntry(
                tx: tx,
                accountId: accountId,
                role: V2EntryRole.primary,
                entryAt: occurredAt,
                entryDate: date,
                now: now,
              ),
            ];
      final closed =
          _closeReview(item, V2ReviewItemStatus.resolvedPosted, id, now);
      return V2ReviewResolutionResult(
        reviewItem: closed,
        transaction: tx,
        entries: entries,
      );
    });
  }

  @override
  Future<V2WriteOutcome<V2ReviewResolutionResult>> ignoreReviewItem({
    required V2OperationContext ctx,
    required String reviewItemId,
    required int expectedReviewVersion,
    bool recordIgnoredSourceLink = true,
  }) async {
    await _hook('ignoreReviewItem');
    return _runIdempotent(ctx, 'ign:$reviewItemId', () {
      final item = _requireOpenReview(reviewItemId, expectedReviewVersion);
      final now = _nowMs();
      final closed =
          _closeReview(item, V2ReviewItemStatus.resolvedIgnored, null, now);
      return V2ReviewResolutionResult(reviewItem: closed);
    });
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
    await _hook('resolveVoidedReappeared');
    return _runIdempotent(ctx, 'vre:$reviewItemId:$repostAsNewTransaction', () {
      final item = _requireOpenReview(reviewItemId, expectedReviewVersion);
      final now = _nowMs();
      if (!repostAsNewTransaction) {
        final closed =
            _closeReview(item, V2ReviewItemStatus.resolvedIgnored, null, now);
        return V2ReviewResolutionResult(reviewItem: closed);
      }
      if (accountId == null) {
        throw const V2BridgeException('VALIDATION_ERROR', '重新入账需要明确账户');
      }
      final clue = item.clue;
      final id = newTxId ?? _nextId('tx');
      final at = clue?.occurredAt ?? now;
      final date = _bizDateFromMs(at, clue?.bizDate);
      final tx = V2Transaction(
        ledgerId: _activeLedgerId,
        id: id,
        kind: clue?.txKind ?? V2TxKind.expense,
        status: V2TxStatus.posted,
        amountCents: clue?.amountCents ?? 100,
        occurredAt: at,
        occurredTimeEstimated: false,
        bizDate: date,
        recordedAt: now,
        platform: clue?.platform ?? '',
        channel: clue?.channel ?? '',
        payee: clue?.payee ?? '',
        categoryId: categoryId,
        note: clue?.note ?? '',
        source: clue?.sourceKind.code ?? 'bill_import',
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[id] = tx;
      final entry = _addEntry(
        tx: tx,
        accountId: accountId,
        role: V2EntryRole.primary,
        entryAt: at,
        entryDate: date,
        now: now,
      );
      final closed =
          _closeReview(item, V2ReviewItemStatus.resolvedPosted, id, now);
      return V2ReviewResolutionResult(
        reviewItem: closed,
        transaction: tx,
        entries: [entry],
      );
    });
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
    await _hook('stageAndPreviewImport', {'fileName': fileName});
    return _runIdempotent(
      ctx,
      'stageImp:$fileName:$fileFingerprint:${rows.length}',
      () {
        final id = batchId ?? _nextId('batch');
        final staged = <V2StagedImportRow>[];
        final counts = <V2ImportRowCategory, int>{};
        var expDelta = 0;
        var incDelta = 0;
        var refDelta = 0;
        final defaultAcc = platform == V2BillPlatformKind.wechat
            ? 'acc_wechat'
            : 'acc_alipay';

        for (final r in rows) {
          final cents = r.amountCents ??
              V2Money.parsePositiveYuanToCents(r.rawAmount);
          final isInvalid = r.rawStatus.contains('关闭') ||
              r.rawStatus.contains('失败') ||
              r.rawStatus.contains('未支付');
          final isIncome = r.rawDirection.contains('收入');
          final isExpense = r.rawDirection.contains('支出');
          final at = r.occurredAtMs ?? _nowMs();
          final date = _bizDateFromMs(at, null);

          V2ImportRowCategory cat;
          bool selected;
          String reason;
          String? matched;

          if (isInvalid) {
            cat = V2ImportRowCategory.invalidStatus;
            selected = false;
            reason = '平台状态无效（${r.rawStatus}）';
          } else if (cents == null || cents <= 0) {
            cat = V2ImportRowCategory.ambiguous;
            selected = false;
            reason = '金额无法解析';
          } else {
            final exactDup = _sourceLinks.any(
              (l) =>
                  (r.rawOrderId.isNotEmpty &&
                      l.externalBusinessId == r.rawOrderId) ||
                  (l.fileFingerprint == fileFingerprint &&
                      l.rowIndex == r.rowIndex),
            );
            final suspected = _txs.values.firstWhere(
              (t) =>
                  t.status != V2TxStatus.voided &&
                  t.amountCents == cents &&
                  t.bizDate == date,
              orElse: () => const V2Transaction(
                ledgerId: '',
                id: '',
                kind: V2TxKind.expense,
                status: V2TxStatus.voided,
                amountCents: 0,
                occurredAt: 0,
                occurredTimeEstimated: false,
                bizDate: '',
                recordedAt: 0,
                platform: '',
                channel: '',
                payee: '',
                note: '',
                source: '',
                recordVersion: 1,
                manualOverrides: '',
                createdAt: 0,
                updatedAt: 0,
              ),
            );
            if (exactDup) {
              cat = V2ImportRowCategory.duplicateExact;
              selected = false;
              reason = '同单号或同文件行已处理';
            } else if (suspected.id.isNotEmpty) {
              cat = V2ImportRowCategory.suspectedDuplicate;
              selected = false;
              matched = suspected.id;
              reason = '与已有记录金额和日期相同，疑似重复';
            } else if (isIncome) {
              cat = V2ImportRowCategory.newIncome;
              selected = true;
              reason = '新增收入';
              incDelta += cents;
            } else if (isExpense) {
              cat = V2ImportRowCategory.newExpense;
              selected = true;
              reason = '新增支出';
              expDelta += cents;
            } else {
              cat = V2ImportRowCategory.ambiguous;
              selected = false;
              reason = '方向不明确';
            }
          }

          counts[cat] = (counts[cat] ?? 0) + 1;
          staged.add(
            V2StagedImportRow(
              rowId: _nextId('row'),
              rowIndex: r.rowIndex,
              category: cat,
              defaultSelected: selected,
              selected: selected,
              clue: V2ReviewCluePayload(
                sourceKind: V2ClueSourceKind.billImport,
                eventType: V2SourceEventType.payment,
                txKind: isIncome ? V2TxKind.income : V2TxKind.expense,
                amountCents: cents,
                occurredAt: at,
                bizDate: date,
                platform: platform.code,
                payee: r.rawPayee,
                accountId: defaultAcc,
                note: r.rawRemark.isNotEmpty ? r.rawRemark : r.rawProduct,
                externalBusinessId: r.rawOrderId,
                fileFingerprint: fileFingerprint,
                rowIndex: r.rowIndex,
                rawStatus: r.rawStatus,
              ),
              suggestedAccountId: defaultAcc,
              matchedTxId: matched,
              candidateTxIds: matched == null ? const [] : [matched],
              reason: reason,
            ),
          );
        }

        final preview = V2StagedImportBatchPreview(
          batchId: id,
          platform: platform,
          fileName: fileName,
          fileFingerprint: fileFingerprint,
          previewRevision: _revision,
          status: V2ImportBatchStatus.staged,
          rows: staged,
          countsByCategory: counts,
          expectedNetExpenseDeltaCents: expDelta - refDelta,
          expectedOrdinaryIncomeDeltaCents: incDelta,
          expectedRefundInflowDeltaCents: refDelta,
        );
        _importBatches[id] = preview;
        return preview;
      },
      bumpRevision: false,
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
    await _hook('confirmImportBatch', {'batchId': batchId});
    return _runIdempotent(ctx, 'confImp:$batchId:$expectedPreviewRevision', () {
      final batch = _importBatches[batchId];
      if (batch == null || batch.status != V2ImportBatchStatus.staged) {
        throw const V2BridgeException('VALIDATION_ERROR', '导入批次不存在或已结束');
      }
      if (batch.previewRevision != expectedPreviewRevision) {
        throw const V2BridgeException('VERSION_CONFLICT', '导入批次预演修订号不符');
      }
      final overrideMap = {for (final o in overrides) o.rowIndex: o};
      final drifts = <V2ImportRowDrift>[];
      for (final row in batch.rows) {
        final ov = overrideMap[row.rowIndex];
        final sel = ov?.selected ?? row.selected;
        if (!sel) continue;
        // 变盘复查：检查预演期间是否有同金额同日或同单号新记录落库
        final amt = row.clue.amountCents;
        final date = row.clue.bizDate;
        final extId = row.clue.externalBusinessId;
        final nowDup = _txs.values.any(
          (t) =>
              t.status != V2TxStatus.voided &&
              ((amt != null && t.amountCents == amt && t.bizDate == date) ||
                  (extId.isNotEmpty &&
                      _sourceLinks.any((l) => l.externalBusinessId == extId))),
        );
        if (nowDup &&
            (row.category == V2ImportRowCategory.newExpense ||
                row.category == V2ImportRowCategory.newIncome)) {
          drifts.add(
            V2ImportRowDrift(
              rowIndex: row.rowIndex,
              previewCategory: row.category,
              currentCategory: V2ImportRowCategory.suspectedDuplicate,
              reason: '确认前账本中已出现相同金额/单号的记录，请重新预演',
            ),
          );
        }
      }
      if (drifts.isNotEmpty ||
          (!allowCommitWhenUnrelatedRevisionChanged &&
              _revision != batch.previewRevision)) {
        return V2ImportCommitResult(
          status: V2ImportCommitStatus.revalidationRequired,
          batchId: batchId,
          previewRevision: batch.previewRevision,
          currentRevision: _revision,
          drifts: drifts,
          message: '确认前账本已变化，请重新预演后再提交',
        );
      }

      final posted = <String>[];
      var skipped = 0;
      final now = _nowMs();
      for (final row in batch.rows) {
        final ov = overrideMap[row.rowIndex];
        final sel = ov?.selected ?? row.selected;
        if (!sel) {
          skipped++;
          continue;
        }
        final txId = _nextId('tx');
        final accId =
            ov?.accountId.isSet == true ? ov!.accountId.value : row.suggestedAccountId;
        final catId =
            ov?.categoryId.isSet == true ? ov!.categoryId.value : row.suggestedCategoryId;
        final tx = V2Transaction(
          ledgerId: _activeLedgerId,
          id: txId,
          kind: row.clue.txKind ?? V2TxKind.expense,
          status: accId == null && row.clue.txKind == V2TxKind.expense
              ? V2TxStatus.pendingAccount
              : V2TxStatus.posted,
          amountCents: row.clue.amountCents ?? 1,
          occurredAt: row.clue.occurredAt ?? now,
          occurredTimeEstimated: false,
          bizDate: row.clue.bizDate ?? V2Dates.todayYmd(_clock()),
          recordedAt: now,
          platform: row.clue.platform,
          channel: row.clue.channel,
          payee: row.clue.payee,
          categoryId: catId,
          note: ov?.note.isSet == true ? (ov!.note.value ?? '') : row.clue.note,
          source: 'bill_import',
          recordVersion: 1,
          manualOverrides: '',
          createdAt: now,
          updatedAt: now,
        );
        _txs[txId] = tx;
        if (accId != null) {
          _addEntry(
            tx: tx,
            accountId: accId,
            role: V2EntryRole.primary,
            entryAt: tx.occurredAt,
            entryDate: tx.bizDate,
            now: now,
          );
        }
        _sourceLinks.add(
          V2SourceLink(
            ledgerId: _activeLedgerId,
            id: _nextId('lnk'),
            transactionId: txId,
            sourceKind: V2ClueSourceKind.billImport,
            platform: row.clue.platform,
            platformAccountScope: '',
            eventType: V2SourceEventType.payment,
            externalBusinessId: row.clue.externalBusinessId,
            fileFingerprint: batch.fileFingerprint,
            rowIndex: row.rowIndex,
            disposition: V2SourceLinkDisposition.active,
            rawStatus: row.clue.rawStatus,
            createdAt: now,
            updatedAt: now,
          ),
        );
        posted.add(txId);
      }
      _importBatches[batchId] = V2StagedImportBatchPreview(
        batchId: batch.batchId,
        platform: batch.platform,
        fileName: batch.fileName,
        fileFingerprint: batch.fileFingerprint,
        previewRevision: batch.previewRevision,
        status: V2ImportBatchStatus.committed,
        expectedNetExpenseDeltaCents: batch.expectedNetExpenseDeltaCents,
        expectedOrdinaryIncomeDeltaCents:
            batch.expectedOrdinaryIncomeDeltaCents,
        expectedRefundInflowDeltaCents: batch.expectedRefundInflowDeltaCents,
      );
      return V2ImportCommitResult(
        status: V2ImportCommitStatus.committed,
        batchId: batchId,
        previewRevision: batch.previewRevision,
        currentRevision: _revision + 1,
        postedTxIds: posted,
        skippedCount: skipped,
        message: '已成功导入 ${posted.length} 笔',
      );
    });
  }

  @override
  Future<V2WriteOutcome<V2CancelImportBatchResult>> cancelImportBatch({
    required V2OperationContext ctx,
    required String batchId,
  }) async {
    await _hook('cancelImportBatch');
    return _runIdempotent(ctx, 'canImp:$batchId', () {
      final batch = _importBatches.remove(batchId);
      return V2CancelImportBatchResult(
        batchId: batchId,
        deletedStagedRows: batch?.rows.length ?? 0,
      );
    }, bumpRevision: false);
  }

  // ---- 历史主动纠错 ----

  @override
  Future<V2HistoricalCorrectionPreview> previewConvertLegacyIncomeToRefund({
    required String legacyIncomeTxId,
    required int expectedLegacyIncomeVersion,
    required String originalExpenseTxId,
    String? newRefundTxId,
    String? ledgerId,
  }) async {
    await _hook('previewConvertLegacyIncomeToRefund');
    _requireReadable();
    final inc = _txs[legacyIncomeTxId];
    final exp = _txs[originalExpenseTxId];
    if (inc == null ||
        exp == null ||
        inc.kind != V2TxKind.income ||
        exp.kind != V2TxKind.expense) {
      throw const V2BridgeException('VALIDATION_ERROR', '所选旧收入或原支出无效');
    }
    final incYm = V2Dates.yearMonthOf(inc.bizDate);
    final expYm = V2Dates.yearMonthOf(exp.bizDate);
    final months = <String>{expYm, incYm}.toList()..sort();
    final deltas = months.map((ym) {
      return V2MonthlyNetDelta(
        yearMonth: ym,
        beforeNetExpenseCents: ym == expYm ? exp.amountCents : 0,
        afterNetExpenseCents:
            ym == expYm ? (exp.amountCents - inc.amountCents) : 0,
        beforeOrdinaryIncomeCents: ym == incYm ? inc.amountCents : 0,
        afterOrdinaryIncomeCents: 0,
      );
    }).toList();
    return V2HistoricalCorrectionPreview(
      targetLedgerId: _activeLedgerId,
      legacyIncomeTxId: legacyIncomeTxId,
      originalExpenseTxId: originalExpenseTxId,
      monthlyDeltas: deltas,
      totalBalanceChangeCents: 0,
    );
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
    await _hook('applyConvertLegacyIncomeToRefund');
    final preview = await previewConvertLegacyIncomeToRefund(
      legacyIncomeTxId: legacyIncomeTxId,
      expectedLegacyIncomeVersion: expectedLegacyIncomeVersion,
      originalExpenseTxId: originalExpenseTxId,
      newRefundTxId: newRefundTxId,
    );
    return _runIdempotent(ctx, 'corrRef:$legacyIncomeTxId:$originalExpenseTxId', () {
      final inc = _txs[legacyIncomeTxId]!;
      if (inc.recordVersion != expectedLegacyIncomeVersion) {
        throw const V2BridgeException('VERSION_CONFLICT', '旧收入版本已变化');
      }
      final entry = _activeEntriesFor(inc.id).first;
      final now = _nowMs();
      _voidSingle(inc, now);
      final refId = newRefundTxId ?? _nextId('ref');
      final ref = V2Transaction(
        ledgerId: _activeLedgerId,
        id: refId,
        kind: V2TxKind.refund,
        status: V2TxStatus.posted,
        amountCents: inc.amountCents,
        occurredAt: inc.occurredAt,
        occurredTimeEstimated: inc.occurredTimeEstimated,
        bizDate: inc.bizDate,
        recordedAt: now,
        platform: inc.platform,
        channel: inc.channel,
        payee: inc.payee,
        note: inc.note,
        source: inc.source,
        relatedTxId: originalExpenseTxId,
        recordVersion: 1,
        manualOverrides: '',
        createdAt: now,
        updatedAt: now,
      );
      _txs[refId] = ref;
      _addEntry(
        tx: ref,
        accountId: entry.accountId,
        role: V2EntryRole.primary,
        entryAt: entry.entryAt,
        entryDate: entry.entryDate,
        now: now,
      );
      return V2HistoricalCorrectionResult(
        preview: preview,
        voidedTxIds: [legacyIncomeTxId],
        createdTxIds: [refId],
      );
    });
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
    await _hook('previewConvertLegacyExpensePairToTransfer');
    _requireReadable();
    final out = _txs[outgoingExpenseTxId];
    if (out == null || out.kind != V2TxKind.expense) {
      throw const V2BridgeException('VALIDATION_ERROR', '转出原记录无效');
    }
    final ym = V2Dates.yearMonthOf(out.bizDate);
    return V2HistoricalCorrectionPreview(
      targetLedgerId: _activeLedgerId,
      transferFromTxId: outgoingExpenseTxId,
      transferToTxId: incomingIncomeTxId,
      monthlyDeltas: [
        V2MonthlyNetDelta(
          yearMonth: ym,
          beforeNetExpenseCents: out.amountCents,
          afterNetExpenseCents: feeCents,
          beforeOrdinaryIncomeCents:
              incomingIncomeTxId == null ? 0 : (_txs[incomingIncomeTxId]?.amountCents ?? 0),
          afterOrdinaryIncomeCents: 0,
        ),
      ],
      totalBalanceChangeCents: incomingIncomeTxId == null ? (out.amountCents - feeCents) : 0,
    );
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
    await _hook('applyConvertLegacyExpensePairToTransfer');
    final preview = await previewConvertLegacyExpensePairToTransfer(
      outgoingExpenseTxId: outgoingExpenseTxId,
      expectedOutgoingVersion: expectedOutgoingVersion,
      incomingIncomeTxId: incomingIncomeTxId,
      expectedIncomingVersion: expectedIncomingVersion,
      toAccountId: toAccountId,
      feeCents: feeCents,
      newTransferTxId: newTransferTxId,
    );
    return _runIdempotent(ctx, 'corrTr:$outgoingExpenseTxId:$toAccountId:$feeCents', () {
      final out = _txs[outgoingExpenseTxId]!;
      final outEntry = _activeEntriesFor(out.id).first;
      final now = _nowMs();
      final voided = <String>[out.id];
      _voidSingle(out, now);
      if (incomingIncomeTxId != null && _txs[incomingIncomeTxId] != null) {
        _voidSingle(_txs[incomingIncomeTxId]!, now);
        voided.add(incomingIncomeTxId);
      }
      final res = _doTransfer(
        fromAccountId: outEntry.accountId,
        toAccountId: toAccountId,
        amountCents: out.amountCents,
        occurredAt: out.occurredAt,
        bizDate: out.bizDate,
        note: out.note,
        txId: newTransferTxId,
        feeSpec: feeCents > 0
            ? V2TransferFeeSpec(
                feeCents: feeCents,
                mode: V2TransferFeeMode.includedInTotal,
              )
            : null,
      );
      return V2HistoricalCorrectionResult(
        preview: preview,
        voidedTxIds: voided,
        createdTxIds: [
          res.transaction.id,
          if (res.linkedFee != null) res.linkedFee!.id,
        ],
      );
    });
  }

  // ---- 备份导出、预检与隔离恢复 ----

  V2BackupLedgerOverview _currentOverview({required bool includeOpenReviews}) {
    var totalBal = 0;
    for (final a in _accounts.values) {
      totalBal += a.initialBalanceCents;
    }
    for (final e in _entries) {
      if (e.active) totalBal += e.deltaCents;
    }
    final dates = _txs.values.map((t) => t.bizDate).toList()..sort();
    final openRev = _reviews.values
        .where((r) => r.status == V2ReviewItemStatus.open)
        .length;
    return V2BackupLedgerOverview(
      schemaVersion: 2,
      timezoneId: _timezoneId,
      categoryCount: _categories.length,
      accountCount: _accounts.length,
      budgetCount: _budgets.length,
      ruleCount: _rules.length,
      transactionCount: _txs.length,
      accountEntryCount: _entries.length,
      sourceLinkCount: _sourceLinks.length,
      verifiedTotalBalanceCents: totalBal,
      pendingAccountTxCount: _txs.values
          .where((t) => t.status == V2TxStatus.pendingAccount)
          .length,
      inTransitTxCount:
          _txs.values.where((t) => t.status == V2TxStatus.inTransit).length,
      openReviewCount: includeOpenReviews ? openRev : 0,
      earliestBizDate: dates.isEmpty ? null : dates.first,
      latestBizDate: dates.isEmpty ? null : dates.last,
    );
  }

  V2BackupExportResult _buildExport() {
    final openReviews = _reviews.values
        .where((r) => r.status == V2ReviewItemStatus.open)
        .length;
    final overview = _currentOverview(includeOpenReviews: false);
    final payload = <String, Object?>{
      'app': 'sifang_ledger',
      'schemaVersion': 2,
      'exportedAtMs': _nowMs(),
      'timezoneId': _timezoneId,
      'transactionCount': _txs.length,
      'verifiedTotalBalanceCents': overview.verifiedTotalBalanceCents,
    };
    return V2BackupExportResult(
      ledgerId: _activeLedgerId,
      revision: _revision,
      switchGeneration: _switchGeneration,
      schemaVersion: 2,
      exportedAtMs: _nowMs(),
      jsonContent: jsonEncode(payload),
      overview: overview,
      excludedOpenReviewCount: openReviews,
      warnings: openReviews > 0
          ? [
              V2BackupDiagnostic(
                severity: V2DiagnosticSeverity.warning,
                section: 'reviewItems',
                message: '有 $openReviews 条未入账待核对线索未写入备份，建议先核对。',
              ),
            ]
          : const [],
    );
  }

  @override
  Future<V2BackupExportResult> exportActiveLedgerJson({
    String? ledgerId,
  }) async {
    await _hook('exportActiveLedgerJson');
    _requireReadable();
    return _buildExport();
  }

  @override
  Future<V2BackupPrecheckReport> precheckBackupJson({
    required String jsonText,
    String defaultTimezoneId = 'Asia/Shanghai',
  }) async {
    await _hook('precheckBackupJson');
    try {
      final decoded = jsonDecode(jsonText);
      if (decoded is! Map || decoded['app'] != 'sifang_ledger') {
        return const V2BackupPrecheckReport(
          valid: false,
          diagnostics: [
            V2BackupDiagnostic(
              severity: V2DiagnosticSeverity.error,
              section: 'envelope',
              message: '不是有效的私房记账备份文件',
            ),
          ],
        );
      }
      final ver = (decoded['schemaVersion'] as num?)?.toInt();
      if (ver != 1 && ver != 2) {
        return V2BackupPrecheckReport(
          valid: false,
          detectedSchemaVersion: ver,
          diagnostics: const [
            V2BackupDiagnostic(
              severity: V2DiagnosticSeverity.error,
              section: 'envelope',
              message: '不支持的备份结构版本',
            ),
          ],
        );
      }
      final overview = V2BackupLedgerOverview(
        schemaVersion: ver!,
        timezoneId: (decoded['timezoneId'] as String?) ?? defaultTimezoneId,
        categoryCount: _categories.length,
        accountCount: _accounts.length,
        budgetCount: _budgets.length,
        ruleCount: _rules.length,
        transactionCount: (decoded['transactionCount'] as num?)?.toInt() ?? 0,
        accountEntryCount: 0,
        sourceLinkCount: 0,
        verifiedTotalBalanceCents:
            (decoded['verifiedTotalBalanceCents'] as num?)?.toInt() ?? 0,
        pendingAccountTxCount: 0,
        inTransitTxCount: 0,
        openReviewCount: 0,
      );
      return V2BackupPrecheckReport(
        valid: true,
        detectedSchemaVersion: ver,
        backupOverview: overview,
      );
    } catch (_) {
      return const V2BackupPrecheckReport(
        valid: false,
        diagnostics: [
          V2BackupDiagnostic(
            severity: V2DiagnosticSeverity.error,
            section: 'envelope',
            message: 'JSON 格式损坏，无法解析',
          ),
        ],
      );
    }
  }

  @override
  Future<V2RestoreStagingPreview> stageRestorePreview({
    required String jsonText,
    String? candidateLedgerId,
    String defaultTimezoneId = 'Asia/Shanghai',
  }) async {
    await _hook('stageRestorePreview');
    _requireReadable();
    final precheck = await precheckBackupJson(
      jsonText: jsonText,
      defaultTimezoneId: defaultTimezoneId,
    );
    if (!precheck.valid || precheck.backupOverview == null) {
      throw V2BridgeException(
        'VALIDATION_ERROR',
        precheck.errors.firstOrNull?.message ?? '备份预检未通过',
      );
    }
    final id = candidateLedgerId ?? _nextId('restore');
    final cur = _currentOverview(includeOpenReviews: true);
    final preview = V2RestoreStagingPreview(
      candidateLedgerId: id,
      sourceSchemaVersion: precheck.detectedSchemaVersion ?? 2,
      precheck: precheck,
      backupOverview: precheck.backupOverview!,
      currentLedgerId: _activeLedgerId,
      expectedCurrentGeneration: _switchGeneration,
      expectedCurrentRevision: _revision,
      currentOverview: cur,
      balanceDiffCents: precheck.backupOverview!.verifiedTotalBalanceCents -
          cur.verifiedTotalBalanceCents,
      integrityCheckResult: const ['ok'],
      readyToCommit: true,
    );
    _restoreDrafts[id] = _RestoreDraft(preview);
    return preview;
  }

  @override
  Future<V2RestoreCommitResult> commitRestore({
    required String candidateLedgerId,
  }) async {
    await _hook('commitRestore');
    _requireReadable();
    final draft = _restoreDrafts[candidateLedgerId];
    if (draft == null) {
      throw const V2BridgeException('VALIDATION_ERROR', '找不到对应的恢复预览');
    }
    if (draft.preview.expectedCurrentRevision != _revision) {
      throw const V2BridgeException(
        'VERSION_CONFLICT',
        '恢复确认期间当前账本发生了新写入，请重新预览对比',
      );
    }
    final prev = _activeLedgerId;
    _activeLedgerId = candidateLedgerId;
    _switchGeneration++;
    _revision = 0;
    _restoreDrafts.remove(candidateLedgerId);
    return V2RestoreCommitResult(
      activeLedgerState: V2ActiveLedgerState(
        activeLedgerId: _activeLedgerId,
        switchGeneration: _switchGeneration,
        updatedAt: _nowMs(),
      ),
      restoredLedgerId: candidateLedgerId,
      previousLedgerId: prev,
      overview: draft.preview.backupOverview,
      sourceSchemaVersion: draft.preview.sourceSchemaVersion,
    );
  }

  @override
  Future<V2RestoreCancelResult> cancelRestore({
    required String candidateLedgerId,
  }) async {
    await _hook('cancelRestore');
    final removed = _restoreDrafts.remove(candidateLedgerId) != null;
    return V2RestoreCancelResult(
      candidateLedgerId: candidateLedgerId,
      discarded: removed,
      activeLedgerState: V2ActiveLedgerState(
        activeLedgerId: _activeLedgerId,
        switchGeneration: _switchGeneration,
        updatedAt: _nowMs(),
      ),
    );
  }
}

class _ReceiptRecord {
  const _ReceiptRecord(this.payloadHash, this.revision, this.result);
  final String payloadHash;
  final int revision;
  final Object? result;
}

class _RestoreDraft {
  const _RestoreDraft(this.preview);
  final V2RestoreStagingPreview preview;
}
