/// 总预算保留分类 ID（不对应任何真实分类）。
const String kV2TotalBudgetCategoryId = '__total__';

/// 金额格式化与严格解析工具（全程整数分，杜绝浮点误差）。
class V2Money {
  static const int maxAllowedCents = 99999999999; // 9.99 亿元上限
  static final RegExp _strictAmountPattern = RegExp(r'^(\d+)(?:\.(\d{1,2}))?$');

  /// 按整数分格式化金额，如 `1250` -> `¥12.50`，`-50` -> `-¥0.50`。
  static String formatCents(
    int cents, {
    bool withSymbol = true,
    bool showPlus = false,
  }) {
    final isNeg = cents < 0;
    final abs = cents.abs();
    final yuan = abs ~/ 100;
    final fen = (abs % 100).toString().padLeft(2, '0');
    final prefix = isNeg ? '-' : (showPlus && cents > 0 ? '+' : '');
    final symbol = withSymbol ? '¥' : '';
    return '$prefix$symbol$yuan.$fen';
  }

  /// 严格解析正金额（分）；拒绝 0、负数、3 位及以上小数与非法字符。
  static int? parsePositiveYuanToCents(String raw) {
    final cents = parseNonNegativeYuanToCents(raw, emptyAsZero: false);
    if (cents == null || cents <= 0) return null;
    return cents;
  }

  /// 严格解析非负金额（分）；可配置留空是否视为 0。
  static int? parseNonNegativeYuanToCents(
    String raw, {
    bool emptyAsZero = false,
  }) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) return emptyAsZero ? 0 : null;
    if (trimmed.startsWith('-') || trimmed.startsWith('+')) return null;
    final cleaned = trimmed
        .replaceAll('¥', '')
        .replaceAll('￥', '')
        .replaceAll('元', '')
        .replaceAll(',', '')
        .trim();
    final match = _strictAmountPattern.firstMatch(cleaned);
    if (match == null) return null;
    final yuanStr = match.group(1)!;
    final fracStr = match.group(2) ?? '';
    final yuan = int.tryParse(yuanStr);
    if (yuan == null || yuan > maxAllowedCents ~/ 100) return null;
    final fen = fracStr.isEmpty
        ? 0
        : fracStr.length == 1
            ? int.parse(fracStr) * 10
            : int.parse(fracStr);
    final total = yuan * 100 + fen;
    if (total > maxAllowedCents) return null;
    return total;
  }
}

/// 账本日期工具（使用 `YYYY-MM-DD` 与 `YYYY-MM` 字符串口径）。
class V2Dates {
  static String formatYmd(DateTime dt) {
    final y = dt.year.toString().padLeft(4, '0');
    final m = dt.month.toString().padLeft(2, '0');
    final d = dt.day.toString().padLeft(2, '0');
    return '$y-$m-$d';
  }

  static String todayYmd([DateTime? now]) => formatYmd(now ?? DateTime.now());

  static String yearMonthOf(String ymd) =>
      ymd.length >= 7 ? ymd.substring(0, 7) : ymd;

  static String currentYearMonth([DateTime? now]) =>
      yearMonthOf(todayYmd(now));

  static int daysInMonth(int year, int month) {
    if (month == 2) {
      final leap = year % 400 == 0 || (year % 4 == 0 && year % 100 != 0);
      return leap ? 29 : 28;
    }
    const thirtyDays = {4, 6, 9, 11};
    return thirtyDays.contains(month) ? 30 : 31;
  }

  static String shiftYearMonth(String yearMonth, int deltaMonths) {
    final parts = yearMonth.split('-');
    if (parts.length != 2) return yearMonth;
    final y = int.tryParse(parts[0]) ?? 2026;
    final m = int.tryParse(parts[1]) ?? 1;
    final total = (y * 12 + (m - 1)) + deltaMonths;
    final nextYear = total ~/ 12;
    final nextMonth = (total % 12) + 1;
    return '${nextYear.toString().padLeft(4, '0')}-${nextMonth.toString().padLeft(2, '0')}';
  }

  static String formatHm(int epochMs) {
    final dt = DateTime.fromMillisecondsSinceEpoch(epochMs);
    return '${dt.hour.toString().padLeft(2, '0')}:${dt.minute.toString().padLeft(2, '0')}';
  }

  static String formatShortDateTime(int epochMs) {
    final dt = DateTime.fromMillisecondsSinceEpoch(epochMs);
    final m = dt.month.toString().padLeft(2, '0');
    final d = dt.day.toString().padLeft(2, '0');
    return '$m-$d ${formatHm(epochMs)}';
  }

  static String monthStart(String yearMonth) => '$yearMonth-01';

  static String monthEnd(String yearMonth) {
    final parts = yearMonth.split('-');
    final y = int.tryParse(parts[0]) ?? 2026;
    final m = int.tryParse(parts[1]) ?? 1;
    final last = daysInMonth(y, m).toString().padLeft(2, '0');
    return '$yearMonth-$last';
  }
}

/// 桥接层结构化错误。
class V2BridgeException implements Exception {
  const V2BridgeException(this.code, this.message);

  final String code;
  final String message;

  bool get isGenerationMismatch => code == 'GENERATION_MISMATCH';
  bool get isVersionConflict => code == 'VERSION_CONFLICT';
  bool get isIdempotencyConflict => code == 'IDEMPOTENCY_CONFLICT';
  bool get isStartupGateBlocked => code == 'STARTUP_GATE_BLOCKED';
  bool get isValidationError => code == 'VALIDATION_ERROR';

  @override
  String toString() => 'V2BridgeException($code): $message';
}

/// 区分「未修改」与「显式设为某值（含 null）」的字段补丁。
class V2FieldPatch<T> {
  const V2FieldPatch.unchanged()
      : isSet = false,
        value = null;

  const V2FieldPatch.set(this.value) : isSet = true;

  final bool isSet;
  final T? value;
}

// ---- 私有解码辅助 ----

String _reqStr(Map<Object?, Object?> m, String k, [String fallback = '']) {
  final v = m[k];
  return v is String ? v : fallback;
}

String? _optStr(Map<Object?, Object?> m, String k) {
  final v = m[k];
  return v is String ? v : null;
}

int _reqInt(Map<Object?, Object?> m, String k, [int fallback = 0]) {
  final v = m[k];
  if (v is int) return v;
  if (v is num) return v.toInt();
  return fallback;
}

int? _optInt(Map<Object?, Object?> m, String k) {
  final v = m[k];
  if (v is int) return v;
  if (v is num) return v.toInt();
  return null;
}

double? _optDouble(Map<Object?, Object?> m, String k) {
  final v = m[k];
  if (v is double) return v;
  if (v is num) return v.toDouble();
  return null;
}

bool _reqBool(Map<Object?, Object?> m, String k, [bool fallback = false]) {
  final v = m[k];
  return v is bool ? v : fallback;
}

List<String> _strList(Object? raw) {
  if (raw is! List) return const [];
  return raw.whereType<String>().toList();
}

List<Map<Object?, Object?>> _mapList(Object? raw) {
  if (raw is! List) return const [];
  return raw.whereType<Map<Object?, Object?>>().toList();
}

Map<Object?, Object?>? _optMap(Map<Object?, Object?> m, String k) {
  final v = m[k];
  return v is Map<Object?, Object?> ? v : null;
}

Map<String, String> _strMap(Object? raw) {
  if (raw is! Map) return const {};
  final out = <String, String>{};
  raw.forEach((k, v) {
    if (k is String && v is String) out[k] = v;
  });
  return out;
}

Map<String, int> _intMap(Object? raw) {
  if (raw is! Map) return const {};
  final out = <String, int>{};
  raw.forEach((k, v) {
    if (k is String && v is num) out[k] = v.toInt();
  });
  return out;
}

// ---- 公开枚举 ----

enum V2StartupMode {
  freshInitialized('fresh_initialized', '全新账本已就绪'),
  activeV2Ready('active_v2_ready', '新版账本已就绪'),
  upgradeRequiredPaused('upgrade_required_paused', '待核对旧账'),
  readOnlyRecoveryRequired('read_only_recovery_required', '只读恢复模式');

  const V2StartupMode(this.code, this.label);
  final String code;
  final String label;

  static V2StartupMode fromCode(String? code) => V2StartupMode.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2StartupMode.readOnlyRecoveryRequired,
      );
}

enum V2CategoryType {
  expense('expense', '支出'),
  income('income', '收入');

  const V2CategoryType(this.code, this.label);
  final String code;
  final String label;

  static V2CategoryType fromCode(String? code) => V2CategoryType.values
      .firstWhere((e) => e.code == code, orElse: () => V2CategoryType.expense);
}

enum V2RuleDirection {
  expense('expense', '支出'),
  income('income', '收入');

  const V2RuleDirection(this.code, this.label);
  final String code;
  final String label;

  static V2RuleDirection fromCode(String? code) => V2RuleDirection.values
      .firstWhere((e) => e.code == code, orElse: () => V2RuleDirection.expense);
}

enum V2TxKind {
  expense('expense', '支出'),
  income('income', '收入'),
  transfer('transfer', '本人转账'),
  refund('refund', '退款'),
  fee('fee', '手续费');

  const V2TxKind(this.code, this.label);
  final String code;
  final String label;

  static V2TxKind fromCode(String? code) => V2TxKind.values
      .firstWhere((e) => e.code == code, orElse: () => V2TxKind.expense);
}

enum V2TxStatus {
  posted('posted', '已入账'),
  pendingAccount('pending_account', '账户待核对'),
  inTransit('in_transit', '在途'),
  returned('returned', '已退回'),
  voided('voided', '已撤销');

  const V2TxStatus(this.code, this.label);
  final String code;
  final String label;

  static V2TxStatus fromCode(String? code) => V2TxStatus.values
      .firstWhere((e) => e.code == code, orElse: () => V2TxStatus.posted);
}

enum V2EntryRole {
  primary('primary', '主变动'),
  transferOut('transfer_out', '转出'),
  transferIn('transfer_in', '到账'),
  transferReturn('transfer_return', '退回');

  const V2EntryRole(this.code, this.label);
  final String code;
  final String label;

  static V2EntryRole fromCode(String? code) => V2EntryRole.values
      .firstWhere((e) => e.code == code, orElse: () => V2EntryRole.primary);
}

enum V2TransferFeeMode {
  extraFee('extra_fee', '另扣手续费'),
  includedInTotal('included_in_total', '总扣款含手续费');

  const V2TransferFeeMode(this.code, this.label);
  final String code;
  final String label;

  static V2TransferFeeMode fromCode(String? code) =>
      V2TransferFeeMode.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2TransferFeeMode.extraFee,
      );
}

enum V2MerchantKind {
  namedMerchant('NAMED_MERCHANT', '商家'),
  platformOnly('PLATFORM_ONLY', '仅平台'),
  unknown('UNKNOWN', '未知商家');

  const V2MerchantKind(this.code, this.label);
  final String code;
  final String label;

  static V2MerchantKind fromCode(String? code) => V2MerchantKind.values
      .firstWhere((e) => e.code == code, orElse: () => V2MerchantKind.unknown);
}

enum V2ClassificationSource {
  manualOverride('MANUAL_OVERRIDE', '人工指定'),
  personalRuleExact('PERSONAL_RULE_EXACT', '私人记忆'),
  personalRuleContains('PERSONAL_RULE_CONTAINS', '私人记忆'),
  builtinKeyword('BUILTIN_KEYWORD', '内置词典'),
  billCategoryHint('BILL_CATEGORY_HINT', '账单提示'),
  unclassified('UNCLASSIFIED', '待分类');

  const V2ClassificationSource(this.code, this.label);
  final String code;
  final String label;

  static V2ClassificationSource fromCode(String? code) =>
      V2ClassificationSource.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2ClassificationSource.unclassified,
      );
}

enum V2ClueSourceKind {
  manual('manual', '手记'),
  billImport('bill_import', '账单导入'),
  notification('notification', '通知'),
  windowText('window_text', '页面'),
  ocrImage('ocr_image', '选图识图');

  const V2ClueSourceKind(this.code, this.label);
  final String code;
  final String label;

  static V2ClueSourceKind fromCode(String? code) => V2ClueSourceKind.values
      .firstWhere((e) => e.code == code, orElse: () => V2ClueSourceKind.manual);
}

enum V2SourceEventType {
  payment('payment', '支付'),
  refund('refund', '退款'),
  transferOut('transfer_out', '转出'),
  transferIn('transfer_in', '转入'),
  fee('fee', '手续费');

  const V2SourceEventType(this.code, this.label);
  final String code;
  final String label;

  static V2SourceEventType fromCode(String? code) =>
      V2SourceEventType.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2SourceEventType.payment,
      );
}

enum V2SourceLinkDisposition {
  active('active', '生效中'),
  voided('voided', '已作废'),
  ignored('ignored', '已忽略');

  const V2SourceLinkDisposition(this.code, this.label);
  final String code;
  final String label;

  static V2SourceLinkDisposition fromCode(String? code) =>
      V2SourceLinkDisposition.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2SourceLinkDisposition.active,
      );
}

enum V2ReviewItemKind {
  suspectedDuplicate('suspected_duplicate', '疑似重复'),
  missingAccount('missing_account', '账户待核对'),
  ambiguousClue('ambiguous_clue', '线索待核实'),
  refundUnmatched('refund_unmatched', '退款待配原单'),
  voidedReappeared('voided_reappeared', '已撤销再次出现'),
  statusConflict('status_conflict', '状态冲突');

  const V2ReviewItemKind(this.code, this.label);
  final String code;
  final String label;

  static V2ReviewItemKind fromCode(String? code) =>
      V2ReviewItemKind.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2ReviewItemKind.ambiguousClue,
      );
}

enum V2ReviewItemStatus {
  open('open', '待核对'),
  resolvedSame('resolved_same', '已合并为同一笔'),
  resolvedSeparate('resolved_separate', '已记为两笔'),
  resolvedPosted('resolved_posted', '已核实入账'),
  resolvedIgnored('resolved_ignored', '已忽略'),
  superseded('superseded', '已被取代');

  const V2ReviewItemStatus(this.code, this.label);
  final String code;
  final String label;

  static V2ReviewItemStatus fromCode(String? code) =>
      V2ReviewItemStatus.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2ReviewItemStatus.open,
      );
}

enum V2IngestionOutcomeKind {
  posted('posted', '已入账'),
  postedPendingAccount('posted_pending_account', '已计消费待补账户'),
  enrichedExisting('enriched_existing', '已补充原单信息'),
  reusedPreviousDecision('reused_previous_decision', '沿用已有决定'),
  queuedForReview('queued_for_review', '已加入待核对'),
  ignoredInvalid('ignored_invalid', '无效交易已忽略');

  const V2IngestionOutcomeKind(this.code, this.label);
  final String code;
  final String label;

  static V2IngestionOutcomeKind fromCode(String? code) =>
      V2IngestionOutcomeKind.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2IngestionOutcomeKind.ignoredInvalid,
      );
}

enum V2BillPlatformKind {
  wechat('wechat', '微信账单'),
  alipay('alipay', '支付宝账单');

  const V2BillPlatformKind(this.code, this.label);
  final String code;
  final String label;

  static V2BillPlatformKind fromCode(String? code) =>
      V2BillPlatformKind.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2BillPlatformKind.wechat,
      );
}

enum V2ImportRowCategory {
  newExpense('new_expense', '新支出'),
  newIncome('new_income', '新收入'),
  transferOut('transfer_out', '本人转账'),
  transferFee('transfer_fee', '手续费'),
  refundMatched('refund_matched', '已匹配退款'),
  refundUnmatched('refund_unmatched', '待配原单退款'),
  duplicateExact('duplicate_exact', '精确重复'),
  suspectedDuplicate('suspected_duplicate', '疑似重复'),
  statusChange('status_change', '状态变化'),
  ambiguous('ambiguous', '线索含糊'),
  invalidStatus('invalid_status', '无效状态');

  const V2ImportRowCategory(this.code, this.label);
  final String code;
  final String label;

  static V2ImportRowCategory fromCode(String? code) =>
      V2ImportRowCategory.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2ImportRowCategory.ambiguous,
      );
}

enum V2ImportBatchStatus {
  staged('staged', '预演中'),
  committed('committed', '已提交'),
  canceled('canceled', '已取消');

  const V2ImportBatchStatus(this.code, this.label);
  final String code;
  final String label;

  static V2ImportBatchStatus fromCode(String? code) =>
      V2ImportBatchStatus.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2ImportBatchStatus.staged,
      );
}

enum V2ImportCommitStatus {
  committed('committed', '已提交'),
  revalidationRequired('revalidation_required', '账本已变需复核');

  const V2ImportCommitStatus(this.code, this.label);
  final String code;
  final String label;

  static V2ImportCommitStatus fromCode(String? code) =>
      V2ImportCommitStatus.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2ImportCommitStatus.revalidationRequired,
      );
}

enum V2DiagnosticSeverity {
  info('info', '提示'),
  warning('warning', '注意'),
  error('error', '错误');

  const V2DiagnosticSeverity(this.code, this.label);
  final String code;
  final String label;

  static V2DiagnosticSeverity fromCode(String? code) =>
      V2DiagnosticSeverity.values.firstWhere(
        (e) => e.code == code,
        orElse: () => V2DiagnosticSeverity.error,
      );
}

// ---- 泛型快照与写回执 ----

class V2Snapshot<T> {
  const V2Snapshot({
    required this.ledgerId,
    required this.revision,
    required this.switchGeneration,
    required this.timezoneId,
    required this.data,
  });

  final String ledgerId;
  final int revision;
  final int switchGeneration;
  final String timezoneId;
  final T data;

  factory V2Snapshot.fromMap(
    Map<Object?, Object?> map,
    T Function(Object? raw) decodeData,
  ) {
    return V2Snapshot<T>(
      ledgerId: _reqStr(map, 'ledgerId'),
      revision: _reqInt(map, 'revision'),
      switchGeneration: _reqInt(map, 'switchGeneration'),
      timezoneId: _reqStr(map, 'timezoneId', 'Asia/Shanghai'),
      data: decodeData(map['data']),
    );
  }
}

class V2WriteOutcome<T> {
  const V2WriteOutcome({
    required this.revision,
    required this.replayed,
    required this.data,
  });

  final int revision;
  final bool replayed;
  final T data;

  factory V2WriteOutcome.fromMap(
    Map<Object?, Object?> map,
    T Function(Object? raw) decodeData,
  ) {
    return V2WriteOutcome<T>(
      revision: _reqInt(map, 'revision'),
      replayed: _reqBool(map, 'replayed'),
      data: decodeData(map['data']),
    );
  }
}

// ---- 启动门禁、升级与只读恢复 ----

class V2ActiveLedgerState {
  const V2ActiveLedgerState({
    required this.activeLedgerId,
    required this.switchGeneration,
    required this.updatedAt,
  });

  final String activeLedgerId;
  final int switchGeneration;
  final int updatedAt;

  factory V2ActiveLedgerState.fromMap(Map<Object?, Object?> m) =>
      V2ActiveLedgerState(
        activeLedgerId: _reqStr(m, 'activeLedgerId'),
        switchGeneration: _reqInt(m, 'switchGeneration'),
        updatedAt: _reqInt(m, 'updatedAt'),
      );
}

class V2PauseWindow {
  const V2PauseWindow({
    required this.startedAtMs,
    this.endedAtMs,
    required this.reason,
  });

  final int startedAtMs;
  final int? endedAtMs;
  final String reason;

  factory V2PauseWindow.fromMap(Map<Object?, Object?> m) => V2PauseWindow(
        startedAtMs: _reqInt(m, 'startedAtMs'),
        endedAtMs: _optInt(m, 'endedAtMs'),
        reason: _reqStr(m, 'reason'),
      );
}

class V2StartupDecision {
  const V2StartupDecision({
    required this.entryPoint,
    required this.mode,
    required this.autoCaptureAllowed,
    required this.formalWriteAllowed,
    required this.legacyWriterAllowed,
    this.activeLedgerState,
    this.currentRevision,
    this.timezoneId,
    this.activePauseWindow,
    this.closedPauseWindows = const [],
    required this.message,
    this.unrecoveredScopeHint,
  });

  final String entryPoint;
  final V2StartupMode mode;
  final bool autoCaptureAllowed;
  final bool formalWriteAllowed;
  final bool legacyWriterAllowed;
  final V2ActiveLedgerState? activeLedgerState;
  final int? currentRevision;
  final String? timezoneId;
  final V2PauseWindow? activePauseWindow;
  final List<V2PauseWindow> closedPauseWindows;
  final String message;
  final String? unrecoveredScopeHint;

  factory V2StartupDecision.fromMap(Map<Object?, Object?> m) {
    final stateMap = _optMap(m, 'activeLedgerState');
    final activePause = _optMap(m, 'activePauseWindow');
    return V2StartupDecision(
      entryPoint: _reqStr(m, 'entryPoint', 'main_ui'),
      mode: V2StartupMode.fromCode(_optStr(m, 'mode')),
      autoCaptureAllowed: _reqBool(m, 'autoCaptureAllowed'),
      formalWriteAllowed: _reqBool(m, 'formalWriteAllowed'),
      legacyWriterAllowed: _reqBool(m, 'legacyWriterAllowed'),
      activeLedgerState:
          stateMap == null ? null : V2ActiveLedgerState.fromMap(stateMap),
      currentRevision: _optInt(m, 'currentRevision'),
      timezoneId: _optStr(m, 'timezoneId'),
      activePauseWindow:
          activePause == null ? null : V2PauseWindow.fromMap(activePause),
      closedPauseWindows:
          _mapList(m['closedPauseWindows']).map(V2PauseWindow.fromMap).toList(),
      message: _reqStr(m, 'message'),
      unrecoveredScopeHint: _optStr(m, 'unrecoveredScopeHint'),
    );
  }
}

class V2SpaceCheckResult {
  const V2SpaceCheckResult({
    required this.sufficient,
    required this.requiredBytes,
    required this.availableBytes,
    required this.legacyTotalBytes,
  });

  final bool sufficient;
  final int requiredBytes;
  final int availableBytes;
  final int legacyTotalBytes;

  factory V2SpaceCheckResult.fromMap(Map<Object?, Object?> m) =>
      V2SpaceCheckResult(
        sufficient: _reqBool(m, 'sufficient'),
        requiredBytes: _reqInt(m, 'requiredBytes'),
        availableBytes: _reqInt(m, 'availableBytes'),
        legacyTotalBytes: _reqInt(m, 'legacyTotalBytes'),
      );
}

class V2MigrationDiagnostic {
  const V2MigrationDiagnostic({
    required this.severity,
    required this.tableName,
    this.legacyRowId,
    required this.fieldName,
    required this.message,
  });

  final V2DiagnosticSeverity severity;
  final String tableName;
  final int? legacyRowId;
  final String fieldName;
  final String message;

  factory V2MigrationDiagnostic.fromMap(Map<Object?, Object?> m) =>
      V2MigrationDiagnostic(
        severity: V2DiagnosticSeverity.fromCode(_optStr(m, 'severity')),
        tableName: _reqStr(m, 'tableName'),
        legacyRowId: _optInt(m, 'legacyRowId'),
        fieldName: _reqStr(m, 'fieldName'),
        message: _reqStr(m, 'message'),
      );
}

class V2ReconciliationDiff {
  const V2ReconciliationDiff({
    required this.scope,
    required this.key,
    required this.legacyValue,
    required this.candidateValue,
    required this.message,
  });

  final String scope;
  final String key;
  final String legacyValue;
  final String candidateValue;
  final String message;

  factory V2ReconciliationDiff.fromMap(Map<Object?, Object?> m) =>
      V2ReconciliationDiff(
        scope: _reqStr(m, 'scope'),
        key: _reqStr(m, 'key'),
        legacyValue: _reqStr(m, 'legacyValue'),
        candidateValue: _reqStr(m, 'candidateValue'),
        message: _reqStr(m, 'message'),
      );
}

class V2LegacyAccountBalanceSummary {
  const V2LegacyAccountBalanceSummary({
    required this.legacyAccountId,
    required this.v2AccountId,
    required this.accountName,
    required this.initialBalanceCents,
    required this.finalBalanceCents,
    this.monthEndBalancesCents = const {},
  });

  final int legacyAccountId;
  final String v2AccountId;
  final String accountName;
  final int initialBalanceCents;
  final int finalBalanceCents;
  final Map<String, int> monthEndBalancesCents;

  factory V2LegacyAccountBalanceSummary.fromMap(Map<Object?, Object?> m) =>
      V2LegacyAccountBalanceSummary(
        legacyAccountId: _reqInt(m, 'legacyAccountId'),
        v2AccountId: _reqStr(m, 'v2AccountId'),
        accountName: _reqStr(m, 'accountName'),
        initialBalanceCents: _reqInt(m, 'initialBalanceCents'),
        finalBalanceCents: _reqInt(m, 'finalBalanceCents'),
        monthEndBalancesCents: _intMap(m['monthEndBalancesCents']),
      );
}

class V2LegacyMonthSummary {
  const V2LegacyMonthSummary({
    required this.yearMonth,
    required this.expenseCount,
    required this.expenseCents,
    required this.incomeCount,
    required this.incomeCents,
    this.totalBudgetCents,
  });

  final String yearMonth;
  final int expenseCount;
  final int expenseCents;
  final int incomeCount;
  final int incomeCents;
  final int? totalBudgetCents;

  factory V2LegacyMonthSummary.fromMap(Map<Object?, Object?> m) =>
      V2LegacyMonthSummary(
        yearMonth: _reqStr(m, 'yearMonth'),
        expenseCount: _reqInt(m, 'expenseCount'),
        expenseCents: _reqInt(m, 'expenseCents'),
        incomeCount: _reqInt(m, 'incomeCount'),
        incomeCents: _reqInt(m, 'incomeCents'),
        totalBudgetCents: _optInt(m, 'totalBudgetCents'),
      );
}

class V2MigrationSideSummary {
  const V2MigrationSideSummary({
    required this.categoryCount,
    required this.accountCount,
    required this.budgetCount,
    required this.ruleCount,
    required this.transactionCount,
    this.accountBalances = const [],
    this.monthlySummaries = const [],
  });

  final int categoryCount;
  final int accountCount;
  final int budgetCount;
  final int ruleCount;
  final int transactionCount;
  final List<V2LegacyAccountBalanceSummary> accountBalances;
  final List<V2LegacyMonthSummary> monthlySummaries;

  factory V2MigrationSideSummary.fromMap(Map<Object?, Object?> m) {
    final counts = _optMap(m, 'tableCounts') ?? const {};
    return V2MigrationSideSummary(
      categoryCount: _reqInt(counts, 'categoryCount'),
      accountCount: _reqInt(counts, 'accountCount'),
      budgetCount: _reqInt(counts, 'budgetCount'),
      ruleCount: _reqInt(counts, 'ruleCount'),
      transactionCount: _reqInt(counts, 'transactionCount'),
      accountBalances: _mapList(m['accountBalances'])
          .map(V2LegacyAccountBalanceSummary.fromMap)
          .toList(),
      monthlySummaries: _mapList(m['monthlySummaries'])
          .map(V2LegacyMonthSummary.fromMap)
          .toList(),
    );
  }
}

class V2MigrationVerificationReport {
  const V2MigrationVerificationReport({
    required this.candidateLedgerId,
    required this.timezoneId,
    required this.passed,
    this.integrityCheckResult = const [],
    this.foreignKeyCheckViolations = const [],
    this.diagnostics = const [],
    this.diffs = const [],
    this.legacySummary,
    this.candidateSummary,
  });

  final String candidateLedgerId;
  final String timezoneId;
  final bool passed;
  final List<String> integrityCheckResult;
  final List<String> foreignKeyCheckViolations;
  final List<V2MigrationDiagnostic> diagnostics;
  final List<V2ReconciliationDiff> diffs;
  final V2MigrationSideSummary? legacySummary;
  final V2MigrationSideSummary? candidateSummary;

  factory V2MigrationVerificationReport.fromMap(Map<Object?, Object?> m) {
    final leg = _optMap(m, 'legacySummary');
    final cand = _optMap(m, 'candidateSummary');
    return V2MigrationVerificationReport(
      candidateLedgerId: _reqStr(m, 'candidateLedgerId'),
      timezoneId: _reqStr(m, 'timezoneId', 'Asia/Shanghai'),
      passed: _reqBool(m, 'passed'),
      integrityCheckResult: _strList(m['integrityCheckResult']),
      foreignKeyCheckViolations: _strList(m['foreignKeyCheckViolations']),
      diagnostics:
          _mapList(m['diagnostics']).map(V2MigrationDiagnostic.fromMap).toList(),
      diffs: _mapList(m['diffs']).map(V2ReconciliationDiff.fromMap).toList(),
      legacySummary:
          leg == null ? null : V2MigrationSideSummary.fromMap(leg),
      candidateSummary:
          cand == null ? null : V2MigrationSideSummary.fromMap(cand),
    );
  }
}

class V2StagedUpgradeResult {
  const V2StagedUpgradeResult({
    required this.succeeded,
    this.failureCode,
    this.spaceCheck,
    this.verificationReport,
    required this.message,
  });

  final bool succeeded;
  final String? failureCode;
  final V2SpaceCheckResult? spaceCheck;
  final V2MigrationVerificationReport? verificationReport;
  final String message;

  factory V2StagedUpgradeResult.fromMap(Map<Object?, Object?> m) {
    final space = _optMap(m, 'spaceCheck');
    final report = _optMap(m, 'verificationReport');
    return V2StagedUpgradeResult(
      succeeded: _reqBool(m, 'succeeded'),
      failureCode: _optStr(m, 'failureCode'),
      spaceCheck: space == null ? null : V2SpaceCheckResult.fromMap(space),
      verificationReport:
          report == null ? null : V2MigrationVerificationReport.fromMap(report),
      message: _reqStr(m, 'message'),
    );
  }
}

class V2MigrationPromotionResult {
  const V2MigrationPromotionResult({
    required this.activeLedgerState,
    required this.candidateLedgerId,
    required this.report,
  });

  final V2ActiveLedgerState activeLedgerState;
  final String candidateLedgerId;
  final V2MigrationVerificationReport report;

  factory V2MigrationPromotionResult.fromMap(Map<Object?, Object?> m) =>
      V2MigrationPromotionResult(
        activeLedgerState:
            V2ActiveLedgerState.fromMap(_optMap(m, 'activeLedgerState') ?? const {}),
        candidateLedgerId: _reqStr(m, 'candidateLedgerId'),
        report: V2MigrationVerificationReport.fromMap(
          _optMap(m, 'report') ?? const {},
        ),
      );
}

class V2PostSwitchRecoveryReport {
  const V2PostSwitchRecoveryReport({
    required this.activeV2Readable,
    this.activeLedgerState,
    this.currentRevision,
    required this.hasPostSwitchChanges,
    required this.directRollbackToLegacyAllowed,
    this.backupExport,
    this.unrecoveredScopeHint,
    required this.message,
  });

  final bool activeV2Readable;
  final V2ActiveLedgerState? activeLedgerState;
  final int? currentRevision;
  final bool hasPostSwitchChanges;
  final bool directRollbackToLegacyAllowed;
  final V2BackupExportResult? backupExport;
  final String? unrecoveredScopeHint;
  final String message;

  factory V2PostSwitchRecoveryReport.fromMap(Map<Object?, Object?> m) {
    final state = _optMap(m, 'activeLedgerState');
    final exp = _optMap(m, 'backupExport');
    return V2PostSwitchRecoveryReport(
      activeV2Readable: _reqBool(m, 'activeV2Readable'),
      activeLedgerState:
          state == null ? null : V2ActiveLedgerState.fromMap(state),
      currentRevision: _optInt(m, 'currentRevision'),
      hasPostSwitchChanges: _reqBool(m, 'hasPostSwitchChanges'),
      directRollbackToLegacyAllowed:
          _reqBool(m, 'directRollbackToLegacyAllowed'),
      backupExport: exp == null ? null : V2BackupExportResult.fromMap(exp),
      unrecoveredScopeHint: _optStr(m, 'unrecoveredScopeHint'),
      message: _reqStr(m, 'message'),
    );
  }
}

// ---- 核心业务实体与查询快照 ----

class V2Category {
  const V2Category({
    required this.ledgerId,
    required this.id,
    required this.name,
    required this.type,
    required this.iconName,
    required this.colorValue,
    required this.sortOrder,
    required this.isDefault,
    required this.archived,
    required this.createdAt,
    required this.updatedAt,
  });

  final String ledgerId;
  final String id;
  final String name;
  final V2CategoryType type;
  final String iconName;
  final int colorValue;
  final int sortOrder;
  final bool isDefault;
  final bool archived;
  final int createdAt;
  final int updatedAt;

  factory V2Category.fromMap(Map<Object?, Object?> m) => V2Category(
        ledgerId: _reqStr(m, 'ledgerId'),
        id: _reqStr(m, 'id'),
        name: _reqStr(m, 'name'),
        type: V2CategoryType.fromCode(_optStr(m, 'type')),
        iconName: _reqStr(m, 'iconName', 'category'),
        colorValue: _reqInt(m, 'colorValue', 0xFF636E72),
        sortOrder: _reqInt(m, 'sortOrder'),
        isDefault: _reqBool(m, 'isDefault'),
        archived: _reqBool(m, 'archived'),
        createdAt: _reqInt(m, 'createdAt'),
        updatedAt: _reqInt(m, 'updatedAt'),
      );
}

class V2Account {
  const V2Account({
    required this.ledgerId,
    required this.id,
    required this.name,
    required this.iconName,
    required this.colorValue,
    required this.initialBalanceCents,
    required this.sortOrder,
    required this.isDefault,
    required this.archived,
    required this.createdAt,
    required this.updatedAt,
  });

  final String ledgerId;
  final String id;
  final String name;
  final String iconName;
  final int colorValue;
  final int initialBalanceCents;
  final int sortOrder;
  final bool isDefault;
  final bool archived;
  final int createdAt;
  final int updatedAt;

  factory V2Account.fromMap(Map<Object?, Object?> m) => V2Account(
        ledgerId: _reqStr(m, 'ledgerId'),
        id: _reqStr(m, 'id'),
        name: _reqStr(m, 'name'),
        iconName: _reqStr(m, 'iconName', 'wallet'),
        colorValue: _reqInt(m, 'colorValue', 0xFF2E7D6B),
        initialBalanceCents: _reqInt(m, 'initialBalanceCents'),
        sortOrder: _reqInt(m, 'sortOrder'),
        isDefault: _reqBool(m, 'isDefault'),
        archived: _reqBool(m, 'archived'),
        createdAt: _reqInt(m, 'createdAt'),
        updatedAt: _reqInt(m, 'updatedAt'),
      );
}

class V2Budget {
  const V2Budget({
    required this.ledgerId,
    required this.id,
    required this.yearMonth,
    required this.categoryId,
    required this.amountCents,
    required this.updatedAt,
    required this.isTotalBudget,
  });

  final String ledgerId;
  final String id;
  final String yearMonth;
  final String categoryId;
  final int amountCents;
  final int updatedAt;
  final bool isTotalBudget;

  factory V2Budget.fromMap(Map<Object?, Object?> m) {
    final catId = _reqStr(m, 'categoryId');
    return V2Budget(
      ledgerId: _reqStr(m, 'ledgerId'),
      id: _reqStr(m, 'id'),
      yearMonth: _reqStr(m, 'yearMonth'),
      categoryId: catId,
      amountCents: _reqInt(m, 'amountCents'),
      updatedAt: _reqInt(m, 'updatedAt'),
      isTotalBudget: _reqBool(
        m,
        'isTotalBudget',
        catId == kV2TotalBudgetCategoryId,
      ),
    );
  }
}

class V2PayeeRule {
  const V2PayeeRule({
    required this.ledgerId,
    required this.id,
    required this.direction,
    required this.payeeKeyword,
    required this.normalizedKeyword,
    required this.categoryId,
    required this.defaultNote,
    required this.createdAt,
    required this.updatedAt,
  });

  final String ledgerId;
  final String id;
  final V2RuleDirection direction;
  final String payeeKeyword;
  final String normalizedKeyword;
  final String categoryId;
  final String defaultNote;
  final int createdAt;
  final int updatedAt;

  factory V2PayeeRule.fromMap(Map<Object?, Object?> m) => V2PayeeRule(
        ledgerId: _reqStr(m, 'ledgerId'),
        id: _reqStr(m, 'id'),
        direction: V2RuleDirection.fromCode(_optStr(m, 'direction')),
        payeeKeyword: _reqStr(m, 'payeeKeyword'),
        normalizedKeyword: _reqStr(m, 'normalizedKeyword'),
        categoryId: _reqStr(m, 'categoryId'),
        defaultNote: _reqStr(m, 'defaultNote'),
        createdAt: _reqInt(m, 'createdAt'),
        updatedAt: _reqInt(m, 'updatedAt'),
      );
}

class V2Transaction {
  const V2Transaction({
    required this.ledgerId,
    required this.id,
    required this.kind,
    required this.status,
    required this.amountCents,
    required this.occurredAt,
    required this.occurredTimeEstimated,
    required this.bizDate,
    required this.recordedAt,
    required this.platform,
    required this.channel,
    required this.payee,
    this.categoryId,
    required this.note,
    required this.source,
    this.relatedTxId,
    required this.recordVersion,
    required this.manualOverrides,
    required this.createdAt,
    required this.updatedAt,
  });

  final String ledgerId;
  final String id;
  final V2TxKind kind;
  final V2TxStatus status;
  final int amountCents;
  final int occurredAt;
  final bool occurredTimeEstimated;
  final String bizDate;
  final int recordedAt;
  final String platform;
  final String channel;
  final String payee;
  final String? categoryId;
  final String note;
  final String source;
  final String? relatedTxId;
  final int recordVersion;
  final String manualOverrides;
  final int createdAt;
  final int updatedAt;

  factory V2Transaction.fromMap(Map<Object?, Object?> m) => V2Transaction(
        ledgerId: _reqStr(m, 'ledgerId'),
        id: _reqStr(m, 'id'),
        kind: V2TxKind.fromCode(_optStr(m, 'kind')),
        status: V2TxStatus.fromCode(_optStr(m, 'status')),
        amountCents: _reqInt(m, 'amountCents'),
        occurredAt: _reqInt(m, 'occurredAt'),
        occurredTimeEstimated: _reqBool(m, 'occurredTimeEstimated'),
        bizDate: _reqStr(m, 'bizDate'),
        recordedAt: _reqInt(m, 'recordedAt'),
        platform: _reqStr(m, 'platform'),
        channel: _reqStr(m, 'channel'),
        payee: _reqStr(m, 'payee'),
        categoryId: _optStr(m, 'categoryId'),
        note: _reqStr(m, 'note'),
        source: _reqStr(m, 'source', 'manual'),
        relatedTxId: _optStr(m, 'relatedTxId'),
        recordVersion: _reqInt(m, 'recordVersion', 1),
        manualOverrides: _reqStr(m, 'manualOverrides'),
        createdAt: _reqInt(m, 'createdAt'),
        updatedAt: _reqInt(m, 'updatedAt'),
      );
}

class V2AccountEntry {
  const V2AccountEntry({
    required this.ledgerId,
    required this.id,
    required this.transactionId,
    required this.accountId,
    required this.role,
    required this.deltaCents,
    required this.entryAt,
    required this.entryDate,
    required this.active,
    required this.createdAt,
  });

  final String ledgerId;
  final String id;
  final String transactionId;
  final String accountId;
  final V2EntryRole role;
  final int deltaCents;
  final int entryAt;
  final String entryDate;
  final bool active;
  final int createdAt;

  factory V2AccountEntry.fromMap(Map<Object?, Object?> m) => V2AccountEntry(
        ledgerId: _reqStr(m, 'ledgerId'),
        id: _reqStr(m, 'id'),
        transactionId: _reqStr(m, 'transactionId'),
        accountId: _reqStr(m, 'accountId'),
        role: V2EntryRole.fromCode(_optStr(m, 'role')),
        deltaCents: _reqInt(m, 'deltaCents'),
        entryAt: _reqInt(m, 'entryAt'),
        entryDate: _reqStr(m, 'entryDate'),
        active: _reqBool(m, 'active', true),
        createdAt: _reqInt(m, 'createdAt'),
      );
}

class V2TransactionWriteResult {
  const V2TransactionWriteResult({
    required this.transaction,
    this.entries = const [],
    this.linkedFee,
    this.linkedFeeEntry,
    this.upsertedRule,
  });

  final V2Transaction transaction;
  final List<V2AccountEntry> entries;
  final V2Transaction? linkedFee;
  final V2AccountEntry? linkedFeeEntry;
  final V2PayeeRule? upsertedRule;

  factory V2TransactionWriteResult.fromMap(Map<Object?, Object?> m) {
    final fee = _optMap(m, 'linkedFee');
    final feeEntry = _optMap(m, 'linkedFeeEntry');
    final rule = _optMap(m, 'upsertedRule');
    return V2TransactionWriteResult(
      transaction:
          V2Transaction.fromMap(_optMap(m, 'transaction') ?? const {}),
      entries: _mapList(m['entries']).map(V2AccountEntry.fromMap).toList(),
      linkedFee: fee == null ? null : V2Transaction.fromMap(fee),
      linkedFeeEntry:
          feeEntry == null ? null : V2AccountEntry.fromMap(feeEntry),
      upsertedRule: rule == null ? null : V2PayeeRule.fromMap(rule),
    );
  }
}

class V2TransferApplicationResult {
  const V2TransferApplicationResult({
    required this.fromAccountId,
    this.toAccountId,
    required this.requestedAmountCents,
    required this.appliedAt,
    required this.note,
  });

  final String fromAccountId;
  final String? toAccountId;
  final int requestedAmountCents;
  final int appliedAt;
  final String note;

  factory V2TransferApplicationResult.fromMap(Map<Object?, Object?> m) =>
      V2TransferApplicationResult(
        fromAccountId: _reqStr(m, 'fromAccountId'),
        toAccountId: _optStr(m, 'toAccountId'),
        requestedAmountCents: _reqInt(m, 'requestedAmountCents'),
        appliedAt: _reqInt(m, 'appliedAt'),
        note: _reqStr(m, 'note'),
      );
}

class V2PayeeRuleUpsertDraft {
  const V2PayeeRuleUpsertDraft({
    required this.payeeKeyword,
    required this.categoryId,
    this.defaultNote,
    this.preserveExistingDefaultNote = true,
  });

  final String payeeKeyword;
  final String categoryId;
  final String? defaultNote;
  final bool preserveExistingDefaultNote;

  Map<String, Object?> toMap() => <String, Object?>{
        'payeeKeyword': payeeKeyword,
        'categoryId': categoryId,
        if (defaultNote != null) 'defaultNote': defaultNote,
        'preserveExistingDefaultNote': preserveExistingDefaultNote,
      };
}

class V2TransferFeeSpec {
  const V2TransferFeeSpec({
    required this.feeCents,
    this.mode = V2TransferFeeMode.extraFee,
    this.categoryId,
    this.note = '',
    this.feeTxId,
    this.feeAt,
    this.feeDate,
  });

  final int feeCents;
  final V2TransferFeeMode mode;
  final String? categoryId;
  final String note;
  final String? feeTxId;
  final int? feeAt;
  final String? feeDate;

  Map<String, Object?> toMap() => <String, Object?>{
        'feeCents': feeCents,
        'mode': mode.code,
        if (categoryId != null) 'categoryId': categoryId,
        'note': note,
        if (feeTxId != null) 'feeTxId': feeTxId,
        if (feeAt != null) 'feeAt': feeAt,
        if (feeDate != null) 'feeDate': feeDate,
      };
}

class V2AccountBalanceItem {
  const V2AccountBalanceItem({
    required this.account,
    required this.balanceCents,
    required this.activeEntryCount,
  });

  final V2Account account;
  final int balanceCents;
  final int activeEntryCount;

  factory V2AccountBalanceItem.fromMap(Map<Object?, Object?> m) =>
      V2AccountBalanceItem(
        account: V2Account.fromMap(_optMap(m, 'account') ?? const {}),
        balanceCents: _reqInt(m, 'balanceCents'),
        activeEntryCount: _reqInt(m, 'activeEntryCount'),
      );
}

class V2AccountOverview {
  const V2AccountOverview({
    required this.asOfDate,
    this.accounts = const [],
    required this.verifiedTotalBalanceCents,
    required this.pendingExpenseTotalCents,
    required this.pendingExpenseCount,
    required this.inTransitTotalCents,
    required this.inTransitCount,
  });

  final String asOfDate;
  final List<V2AccountBalanceItem> accounts;
  final int verifiedTotalBalanceCents;
  final int pendingExpenseTotalCents;
  final int pendingExpenseCount;
  final int inTransitTotalCents;
  final int inTransitCount;

  factory V2AccountOverview.fromMap(Map<Object?, Object?> m) =>
      V2AccountOverview(
        asOfDate: _reqStr(m, 'asOfDate'),
        accounts:
            _mapList(m['accounts']).map(V2AccountBalanceItem.fromMap).toList(),
        verifiedTotalBalanceCents: _reqInt(m, 'verifiedTotalBalanceCents'),
        pendingExpenseTotalCents: _reqInt(m, 'pendingExpenseTotalCents'),
        pendingExpenseCount: _reqInt(m, 'pendingExpenseCount'),
        inTransitTotalCents: _reqInt(m, 'inTransitTotalCents'),
        inTransitCount: _reqInt(m, 'inTransitCount'),
      );
}

class V2LinkedRefundInfo {
  const V2LinkedRefundInfo({
    required this.refundTxId,
    required this.originalTxId,
    required this.amountCents,
    required this.arrivalDate,
    required this.occurredAt,
    required this.accountId,
    required this.note,
  });

  final String refundTxId;
  final String originalTxId;
  final int amountCents;
  final String arrivalDate;
  final int occurredAt;
  final String accountId;
  final String note;

  factory V2LinkedRefundInfo.fromMap(Map<Object?, Object?> m) =>
      V2LinkedRefundInfo(
        refundTxId: _reqStr(m, 'refundTxId'),
        originalTxId: _reqStr(m, 'originalTxId'),
        amountCents: _reqInt(m, 'amountCents'),
        arrivalDate: _reqStr(m, 'arrivalDate'),
        occurredAt: _reqInt(m, 'occurredAt'),
        accountId: _reqStr(m, 'accountId'),
        note: _reqStr(m, 'note'),
      );
}

class V2ExpenseWithRefundsItem {
  const V2ExpenseWithRefundsItem({
    required this.transaction,
    required this.grossAmountCents,
    required this.refundedAmountCents,
    required this.netAmountCents,
    this.linkedRefunds = const [],
  });

  final V2Transaction transaction;
  final int grossAmountCents;
  final int refundedAmountCents;
  final int netAmountCents;
  final List<V2LinkedRefundInfo> linkedRefunds;

  factory V2ExpenseWithRefundsItem.fromMap(Map<Object?, Object?> m) =>
      V2ExpenseWithRefundsItem(
        transaction:
            V2Transaction.fromMap(_optMap(m, 'transaction') ?? const {}),
        grossAmountCents: _reqInt(m, 'grossAmountCents'),
        refundedAmountCents: _reqInt(m, 'refundedAmountCents'),
        netAmountCents: _reqInt(m, 'netAmountCents'),
        linkedRefunds: _mapList(m['linkedRefunds'])
            .map(V2LinkedRefundInfo.fromMap)
            .toList(),
      );
}

class V2RefundInflowItem {
  const V2RefundInflowItem({
    required this.refundTxId,
    required this.originalTxId,
    required this.originalBizDate,
    required this.amountCents,
    required this.arrivalDate,
    required this.occurredAt,
    required this.accountId,
    required this.payee,
    required this.note,
  });

  final String refundTxId;
  final String originalTxId;
  final String originalBizDate;
  final int amountCents;
  final String arrivalDate;
  final int occurredAt;
  final String accountId;
  final String payee;
  final String note;

  factory V2RefundInflowItem.fromMap(Map<Object?, Object?> m) =>
      V2RefundInflowItem(
        refundTxId: _reqStr(m, 'refundTxId'),
        originalTxId: _reqStr(m, 'originalTxId'),
        originalBizDate: _reqStr(m, 'originalBizDate'),
        amountCents: _reqInt(m, 'amountCents'),
        arrivalDate: _reqStr(m, 'arrivalDate'),
        occurredAt: _reqInt(m, 'occurredAt'),
        accountId: _reqStr(m, 'accountId'),
        payee: _reqStr(m, 'payee'),
        note: _reqStr(m, 'note'),
      );
}

class V2CategoryExpenseSummary {
  const V2CategoryExpenseSummary({
    this.categoryId,
    required this.categoryName,
    required this.grossExpenseCents,
    required this.refundedCents,
    required this.netExpenseCents,
    required this.expenseCount,
    this.expenseShareRatio,
    this.budgetCents,
    this.budgetUsageRatio,
  });

  final String? categoryId;
  final String categoryName;
  final int grossExpenseCents;
  final int refundedCents;
  final int netExpenseCents;
  final int expenseCount;
  final double? expenseShareRatio;
  final int? budgetCents;
  final double? budgetUsageRatio;

  factory V2CategoryExpenseSummary.fromMap(Map<Object?, Object?> m) =>
      V2CategoryExpenseSummary(
        categoryId: _optStr(m, 'categoryId'),
        categoryName: _reqStr(m, 'categoryName', '待分类'),
        grossExpenseCents: _reqInt(m, 'grossExpenseCents'),
        refundedCents: _reqInt(m, 'refundedCents'),
        netExpenseCents: _reqInt(m, 'netExpenseCents'),
        expenseCount: _reqInt(m, 'expenseCount'),
        expenseShareRatio: _optDouble(m, 'expenseShareRatio'),
        budgetCents: _optInt(m, 'budgetCents'),
        budgetUsageRatio: _optDouble(m, 'budgetUsageRatio'),
      );
}

class V2MerchantExpenseSummary {
  const V2MerchantExpenseSummary({
    required this.merchantKey,
    required this.displayName,
    required this.kind,
    required this.grossExpenseCents,
    required this.refundedCents,
    required this.netExpenseCents,
    required this.expenseCount,
    this.transactionIds = const [],
  });

  final String merchantKey;
  final String displayName;
  final V2MerchantKind kind;
  final int grossExpenseCents;
  final int refundedCents;
  final int netExpenseCents;
  final int expenseCount;
  final List<String> transactionIds;

  factory V2MerchantExpenseSummary.fromMap(Map<Object?, Object?> m) =>
      V2MerchantExpenseSummary(
        merchantKey: _reqStr(m, 'merchantKey'),
        displayName: _reqStr(m, 'displayName'),
        kind: V2MerchantKind.fromCode(_optStr(m, 'kind')),
        grossExpenseCents: _reqInt(m, 'grossExpenseCents'),
        refundedCents: _reqInt(m, 'refundedCents'),
        netExpenseCents: _reqInt(m, 'netExpenseCents'),
        expenseCount: _reqInt(m, 'expenseCount'),
        transactionIds: _strList(m['transactionIds']),
      );
}

class V2DailyExpenseSummary {
  const V2DailyExpenseSummary({
    required this.date,
    required this.grossExpenseCents,
    required this.refundedExpenseCents,
    required this.netExpenseCents,
    required this.expenseCount,
  });

  final String date;
  final int grossExpenseCents;
  final int refundedExpenseCents;
  final int netExpenseCents;
  final int expenseCount;

  factory V2DailyExpenseSummary.fromMap(Map<Object?, Object?> m) =>
      V2DailyExpenseSummary(
        date: _reqStr(m, 'date'),
        grossExpenseCents: _reqInt(m, 'grossExpenseCents'),
        refundedExpenseCents: _reqInt(m, 'refundedExpenseCents'),
        netExpenseCents: _reqInt(m, 'netExpenseCents'),
        expenseCount: _reqInt(m, 'expenseCount'),
      );
}

class V2MonthlySummary {
  const V2MonthlySummary({
    required this.yearMonth,
    required this.startDate,
    required this.endDate,
    required this.grossExpenseCents,
    required this.refundedExpenseCents,
    required this.netExpenseCents,
    required this.expenseCount,
    required this.ordinaryIncomeCents,
    required this.incomeCount,
    required this.refundInflowTotalCents,
    this.refundInflows = const [],
    this.totalBudgetCents,
    this.totalBudgetUsageRatio,
    this.categories = const [],
    this.merchants = const [],
    this.expenseDetails = const [],
    this.dailyExpenses = const [],
  });

  final String yearMonth;
  final String startDate;
  final String endDate;
  final int grossExpenseCents;
  final int refundedExpenseCents;
  final int netExpenseCents;
  final int expenseCount;
  final int ordinaryIncomeCents;
  final int incomeCount;
  final int refundInflowTotalCents;
  final List<V2RefundInflowItem> refundInflows;
  final int? totalBudgetCents;
  final double? totalBudgetUsageRatio;
  final List<V2CategoryExpenseSummary> categories;
  final List<V2MerchantExpenseSummary> merchants;
  final List<V2ExpenseWithRefundsItem> expenseDetails;
  final List<V2DailyExpenseSummary> dailyExpenses;

  factory V2MonthlySummary.fromMap(Map<Object?, Object?> m) =>
      V2MonthlySummary(
        yearMonth: _reqStr(m, 'yearMonth'),
        startDate: _reqStr(m, 'startDate'),
        endDate: _reqStr(m, 'endDate'),
        grossExpenseCents: _reqInt(m, 'grossExpenseCents'),
        refundedExpenseCents: _reqInt(m, 'refundedExpenseCents'),
        netExpenseCents: _reqInt(m, 'netExpenseCents'),
        expenseCount: _reqInt(m, 'expenseCount'),
        ordinaryIncomeCents: _reqInt(m, 'ordinaryIncomeCents'),
        incomeCount: _reqInt(m, 'incomeCount'),
        refundInflowTotalCents: _reqInt(m, 'refundInflowTotalCents'),
        refundInflows: _mapList(m['refundInflows'])
            .map(V2RefundInflowItem.fromMap)
            .toList(),
        totalBudgetCents: _optInt(m, 'totalBudgetCents'),
        totalBudgetUsageRatio: _optDouble(m, 'totalBudgetUsageRatio'),
        categories: _mapList(m['categories'])
            .map(V2CategoryExpenseSummary.fromMap)
            .toList(),
        merchants: _mapList(m['merchants'])
            .map(V2MerchantExpenseSummary.fromMap)
            .toList(),
        expenseDetails: _mapList(m['expenseDetails'])
            .map(V2ExpenseWithRefundsItem.fromMap)
            .toList(),
        dailyExpenses: _mapList(m['dailyExpenses'])
            .map(V2DailyExpenseSummary.fromMap)
            .toList(),
      );
}

class V2MerchantComparisonItem {
  const V2MerchantComparisonItem({
    required this.merchantKey,
    required this.displayName,
    required this.kind,
    required this.currentExpenseCount,
    required this.previousExpenseCount,
    required this.currentNetExpenseCents,
    required this.previousNetExpenseCents,
    required this.deltaCents,
    this.currentTransactionIds = const [],
    this.previousTransactionIds = const [],
  });

  final String merchantKey;
  final String displayName;
  final V2MerchantKind kind;
  final int currentExpenseCount;
  final int previousExpenseCount;
  final int currentNetExpenseCents;
  final int previousNetExpenseCents;
  final int deltaCents;
  final List<String> currentTransactionIds;
  final List<String> previousTransactionIds;

  factory V2MerchantComparisonItem.fromMap(Map<Object?, Object?> m) =>
      V2MerchantComparisonItem(
        merchantKey: _reqStr(m, 'merchantKey'),
        displayName: _reqStr(m, 'displayName'),
        kind: V2MerchantKind.fromCode(_optStr(m, 'kind')),
        currentExpenseCount: _reqInt(m, 'currentExpenseCount'),
        previousExpenseCount: _reqInt(m, 'previousExpenseCount'),
        currentNetExpenseCents: _reqInt(m, 'currentNetExpenseCents'),
        previousNetExpenseCents: _reqInt(m, 'previousNetExpenseCents'),
        deltaCents: _reqInt(m, 'deltaCents'),
        currentTransactionIds: _strList(m['currentTransactionIds']),
        previousTransactionIds: _strList(m['previousTransactionIds']),
      );
}

class V2CategoryComparisonItem {
  const V2CategoryComparisonItem({
    this.categoryId,
    required this.categoryName,
    required this.currentExpenseCount,
    required this.previousExpenseCount,
    required this.currentNetExpenseCents,
    required this.previousNetExpenseCents,
    required this.deltaCents,
    this.merchantDiffs = const [],
  });

  final String? categoryId;
  final String categoryName;
  final int currentExpenseCount;
  final int previousExpenseCount;
  final int currentNetExpenseCents;
  final int previousNetExpenseCents;
  final int deltaCents;
  final List<V2MerchantComparisonItem> merchantDiffs;

  factory V2CategoryComparisonItem.fromMap(Map<Object?, Object?> m) =>
      V2CategoryComparisonItem(
        categoryId: _optStr(m, 'categoryId'),
        categoryName: _reqStr(m, 'categoryName', '待分类'),
        currentExpenseCount: _reqInt(m, 'currentExpenseCount'),
        previousExpenseCount: _reqInt(m, 'previousExpenseCount'),
        currentNetExpenseCents: _reqInt(m, 'currentNetExpenseCents'),
        previousNetExpenseCents: _reqInt(m, 'previousNetExpenseCents'),
        deltaCents: _reqInt(m, 'deltaCents'),
        merchantDiffs: _mapList(m['merchantDiffs'])
            .map(V2MerchantComparisonItem.fromMap)
            .toList(),
      );
}

class V2MonthToDateComparison {
  const V2MonthToDateComparison({
    required this.asOfDate,
    required this.currentStartDate,
    required this.currentEndDate,
    required this.previousStartDate,
    required this.previousEndDate,
    required this.daysDiffer,
    required this.hasComparisonData,
    required this.currentNetExpenseCents,
    required this.previousNetExpenseCents,
    required this.deltaCents,
    this.categoryDiffs = const [],
    this.allMerchantDiffs = const [],
  });

  final String asOfDate;
  final String currentStartDate;
  final String currentEndDate;
  final String previousStartDate;
  final String previousEndDate;
  final bool daysDiffer;
  final bool hasComparisonData;
  final int currentNetExpenseCents;
  final int previousNetExpenseCents;
  final int deltaCents;
  final List<V2CategoryComparisonItem> categoryDiffs;
  final List<V2MerchantComparisonItem> allMerchantDiffs;

  factory V2MonthToDateComparison.fromMap(Map<Object?, Object?> m) =>
      V2MonthToDateComparison(
        asOfDate: _reqStr(m, 'asOfDate'),
        currentStartDate: _reqStr(m, 'currentStartDate'),
        currentEndDate: _reqStr(m, 'currentEndDate'),
        previousStartDate: _reqStr(m, 'previousStartDate'),
        previousEndDate: _reqStr(m, 'previousEndDate'),
        daysDiffer: _reqBool(m, 'daysDiffer'),
        hasComparisonData: _reqBool(m, 'hasComparisonData'),
        currentNetExpenseCents: _reqInt(m, 'currentNetExpenseCents'),
        previousNetExpenseCents: _reqInt(m, 'previousNetExpenseCents'),
        deltaCents: _reqInt(m, 'deltaCents'),
        categoryDiffs: _mapList(m['categoryDiffs'])
            .map(V2CategoryComparisonItem.fromMap)
            .toList(),
        allMerchantDiffs: _mapList(m['allMerchantDiffs'])
            .map(V2MerchantComparisonItem.fromMap)
            .toList(),
      );
}

const Object _sentinel = Object();

class V2TransactionQueryFilter {
  const V2TransactionQueryFilter({
    this.startDate,
    this.endDate,
    this.kinds,
    this.statuses,
    this.includeVoided = false,
    this.categoryId,
    this.uncategorizedOnly = false,
    this.accountId,
    this.source,
    this.merchantKey,
    this.keyword,
    this.txIds,
  });

  final String? startDate;
  final String? endDate;
  final Set<V2TxKind>? kinds;
  final Set<V2TxStatus>? statuses;
  final bool includeVoided;
  final String? categoryId;
  final bool uncategorizedOnly;
  final String? accountId;
  final String? source;
  final String? merchantKey;
  final String? keyword;
  final List<String>? txIds;

  /// 是否启用了除起止日期外的筛选条件。
  bool get hasActiveFilters =>
      (kinds != null && kinds!.isNotEmpty) ||
      (statuses != null && statuses!.isNotEmpty) ||
      includeVoided ||
      categoryId != null ||
      uncategorizedOnly ||
      accountId != null ||
      (source != null && source!.isNotEmpty) ||
      (merchantKey != null && merchantKey!.isNotEmpty) ||
      (keyword != null && keyword!.trim().isNotEmpty) ||
      txIds != null;

  V2TransactionQueryFilter copyWith({
    Object? startDate = _sentinel,
    Object? endDate = _sentinel,
    Object? kinds = _sentinel,
    Object? statuses = _sentinel,
    bool? includeVoided,
    Object? categoryId = _sentinel,
    bool? uncategorizedOnly,
    Object? accountId = _sentinel,
    Object? source = _sentinel,
    Object? merchantKey = _sentinel,
    Object? keyword = _sentinel,
    Object? txIds = _sentinel,
  }) {
    return V2TransactionQueryFilter(
      startDate: startDate == _sentinel ? this.startDate : startDate as String?,
      endDate: endDate == _sentinel ? this.endDate : endDate as String?,
      kinds: kinds == _sentinel ? this.kinds : kinds as Set<V2TxKind>?,
      statuses:
          statuses == _sentinel ? this.statuses : statuses as Set<V2TxStatus>?,
      includeVoided: includeVoided ?? this.includeVoided,
      categoryId:
          categoryId == _sentinel ? this.categoryId : categoryId as String?,
      uncategorizedOnly: uncategorizedOnly ?? this.uncategorizedOnly,
      accountId: accountId == _sentinel ? this.accountId : accountId as String?,
      source: source == _sentinel ? this.source : source as String?,
      merchantKey:
          merchantKey == _sentinel ? this.merchantKey : merchantKey as String?,
      keyword: keyword == _sentinel ? this.keyword : keyword as String?,
      txIds: txIds == _sentinel ? this.txIds : txIds as List<String>?,
    );
  }

  Map<String, Object?> toArgsMap() => <String, Object?>{
        if (startDate != null) 'startDate': startDate,
        if (endDate != null) 'endDate': endDate,
        if (kinds != null) 'kinds': kinds!.map((e) => e.code).toList(),
        if (statuses != null)
          'statuses': statuses!.map((e) => e.code).toList(),
        'includeVoided': includeVoided,
        if (categoryId != null) 'categoryId': categoryId,
        'uncategorizedOnly': uncategorizedOnly,
        if (accountId != null) 'accountId': accountId,
        if (source != null) 'source': source,
        if (merchantKey != null) 'merchantKey': merchantKey,
        if (keyword != null && keyword!.trim().isNotEmpty)
          'keyword': keyword!.trim(),
        if (txIds != null) 'txIds': txIds,
      };
}

class V2TransactionListItem {
  const V2TransactionListItem({
    required this.transaction,
    this.activeEntries = const [],
    this.categoryName,
    this.accountNames = const {},
    required this.linkedRefundTotalCents,
    required this.netAmountCents,
    required this.sourceLinkCount,
  });

  final V2Transaction transaction;
  final List<V2AccountEntry> activeEntries;
  final String? categoryName;
  final Map<String, String> accountNames;
  final int linkedRefundTotalCents;
  final int netAmountCents;
  final int sourceLinkCount;

  factory V2TransactionListItem.fromMap(Map<Object?, Object?> m) =>
      V2TransactionListItem(
        transaction:
            V2Transaction.fromMap(_optMap(m, 'transaction') ?? const {}),
        activeEntries: _mapList(m['activeEntries'])
            .map(V2AccountEntry.fromMap)
            .toList(),
        categoryName: _optStr(m, 'categoryName'),
        accountNames: _strMap(m['accountNames']),
        linkedRefundTotalCents: _reqInt(m, 'linkedRefundTotalCents'),
        netAmountCents: _reqInt(m, 'netAmountCents'),
        sourceLinkCount: _reqInt(m, 'sourceLinkCount'),
      );
}

class V2TransactionQueryPage {
  const V2TransactionQueryPage({
    this.items = const [],
    required this.filteredCount,
    required this.filteredExpenseNetCents,
    required this.filteredIncomeCents,
  });

  final List<V2TransactionListItem> items;
  final int filteredCount;
  final int filteredExpenseNetCents;
  final int filteredIncomeCents;

  factory V2TransactionQueryPage.fromMap(Map<Object?, Object?> m) =>
      V2TransactionQueryPage(
        items:
            _mapList(m['items']).map(V2TransactionListItem.fromMap).toList(),
        filteredCount: _reqInt(m, 'filteredCount'),
        filteredExpenseNetCents: _reqInt(m, 'filteredExpenseNetCents'),
        filteredIncomeCents: _reqInt(m, 'filteredIncomeCents'),
      );
}

class V2ClassificationDecision {
  const V2ClassificationDecision({
    this.categoryId,
    required this.source,
    this.matchedRuleId,
    this.matchedKeyword,
    this.suggestedDefaultNote,
    this.ambiguousCandidateCategoryIds = const [],
  });

  final String? categoryId;
  final V2ClassificationSource source;
  final String? matchedRuleId;
  final String? matchedKeyword;
  final String? suggestedDefaultNote;
  final List<String> ambiguousCandidateCategoryIds;

  factory V2ClassificationDecision.fromMap(Map<Object?, Object?> m) =>
      V2ClassificationDecision(
        categoryId: _optStr(m, 'categoryId'),
        source: V2ClassificationSource.fromCode(_optStr(m, 'source')),
        matchedRuleId: _optStr(m, 'matchedRuleId'),
        matchedKeyword: _optStr(m, 'matchedKeyword'),
        suggestedDefaultNote: _optStr(m, 'suggestedDefaultNote'),
        ambiguousCandidateCategoryIds:
            _strList(m['ambiguousCandidateCategoryIds']),
      );
}

// ---- 待核对、账单导入、历史纠错与备份恢复 ----

class V2SourceLink {
  const V2SourceLink({
    required this.ledgerId,
    required this.id,
    this.transactionId,
    required this.sourceKind,
    required this.platform,
    required this.platformAccountScope,
    required this.eventType,
    required this.externalBusinessId,
    required this.fileFingerprint,
    this.rowIndex,
    required this.disposition,
    required this.rawStatus,
    required this.createdAt,
    required this.updatedAt,
  });

  final String ledgerId;
  final String id;
  final String? transactionId;
  final V2ClueSourceKind sourceKind;
  final String platform;
  final String platformAccountScope;
  final V2SourceEventType eventType;
  final String externalBusinessId;
  final String fileFingerprint;
  final int? rowIndex;
  final V2SourceLinkDisposition disposition;
  final String rawStatus;
  final int createdAt;
  final int updatedAt;

  factory V2SourceLink.fromMap(Map<Object?, Object?> m) => V2SourceLink(
        ledgerId: _reqStr(m, 'ledgerId'),
        id: _reqStr(m, 'id'),
        transactionId: _optStr(m, 'transactionId'),
        sourceKind: V2ClueSourceKind.fromCode(_optStr(m, 'sourceKind')),
        platform: _reqStr(m, 'platform'),
        platformAccountScope: _reqStr(m, 'platformAccountScope'),
        eventType: V2SourceEventType.fromCode(_optStr(m, 'eventType')),
        externalBusinessId: _reqStr(m, 'externalBusinessId'),
        fileFingerprint: _reqStr(m, 'fileFingerprint'),
        rowIndex: _optInt(m, 'rowIndex'),
        disposition:
            V2SourceLinkDisposition.fromCode(_optStr(m, 'disposition')),
        rawStatus: _reqStr(m, 'rawStatus'),
        createdAt: _reqInt(m, 'createdAt'),
        updatedAt: _reqInt(m, 'updatedAt'),
      );
}

class V2ReviewCluePayload {
  const V2ReviewCluePayload({
    required this.sourceKind,
    required this.eventType,
    this.txKind,
    this.amountCents,
    this.occurredAt,
    this.occurredTimeEstimated = false,
    this.bizDate,
    this.platform = '',
    this.platformAccountScope = '',
    this.channel = '',
    this.payee = '',
    this.categoryId,
    this.accountId,
    this.note = '',
    this.billCategoryHint = '',
    this.externalBusinessId = '',
    this.relatedBusinessId = '',
    this.fileFingerprint = '',
    this.rowIndex,
    this.rawStatus = '',
    this.reason = '',
  });

  final V2ClueSourceKind sourceKind;
  final V2SourceEventType eventType;
  final V2TxKind? txKind;
  final int? amountCents;
  final int? occurredAt;
  final bool occurredTimeEstimated;
  final String? bizDate;
  final String platform;
  final String platformAccountScope;
  final String channel;
  final String payee;
  final String? categoryId;
  final String? accountId;
  final String note;
  final String billCategoryHint;
  final String externalBusinessId;
  final String relatedBusinessId;
  final String fileFingerprint;
  final int? rowIndex;
  final String rawStatus;
  final String reason;

  factory V2ReviewCluePayload.fromMap(Map<Object?, Object?> m) {
    final kindCode = _optStr(m, 'txKind');
    return V2ReviewCluePayload(
      sourceKind: V2ClueSourceKind.fromCode(_optStr(m, 'sourceKind')),
      eventType: V2SourceEventType.fromCode(_optStr(m, 'eventType')),
      txKind: kindCode == null ? null : V2TxKind.fromCode(kindCode),
      amountCents: _optInt(m, 'amountCents'),
      occurredAt: _optInt(m, 'occurredAt'),
      occurredTimeEstimated: _reqBool(m, 'occurredTimeEstimated'),
      bizDate: _optStr(m, 'bizDate'),
      platform: _reqStr(m, 'platform'),
      platformAccountScope: _reqStr(m, 'platformAccountScope'),
      channel: _reqStr(m, 'channel'),
      payee: _reqStr(m, 'payee'),
      categoryId: _optStr(m, 'categoryId'),
      accountId: _optStr(m, 'accountId'),
      note: _reqStr(m, 'note'),
      billCategoryHint: _reqStr(m, 'billCategoryHint'),
      externalBusinessId: _reqStr(m, 'externalBusinessId'),
      relatedBusinessId: _reqStr(m, 'relatedBusinessId'),
      fileFingerprint: _reqStr(m, 'fileFingerprint'),
      rowIndex: _optInt(m, 'rowIndex'),
      rawStatus: _reqStr(m, 'rawStatus'),
      reason: _reqStr(m, 'reason'),
    );
  }
}

class V2ReviewItem {
  const V2ReviewItem({
    required this.ledgerId,
    required this.id,
    required this.kind,
    required this.status,
    this.primaryTxId,
    this.candidateTxIds = const [],
    this.clue,
    required this.conflictSummary,
    required this.recordVersion,
    required this.createdAt,
    required this.updatedAt,
    this.resolvedAt,
  });

  final String ledgerId;
  final String id;
  final V2ReviewItemKind kind;
  final V2ReviewItemStatus status;
  final String? primaryTxId;
  final List<String> candidateTxIds;
  final V2ReviewCluePayload? clue;
  final String conflictSummary;
  final int recordVersion;
  final int createdAt;
  final int updatedAt;
  final int? resolvedAt;

  factory V2ReviewItem.fromMap(Map<Object?, Object?> m) {
    final clueMap = _optMap(m, 'clue');
    return V2ReviewItem(
      ledgerId: _reqStr(m, 'ledgerId'),
      id: _reqStr(m, 'id'),
      kind: V2ReviewItemKind.fromCode(_optStr(m, 'kind')),
      status: V2ReviewItemStatus.fromCode(_optStr(m, 'status')),
      primaryTxId: _optStr(m, 'primaryTxId'),
      candidateTxIds: _strList(m['candidateTxIds']),
      clue: clueMap == null ? null : V2ReviewCluePayload.fromMap(clueMap),
      conflictSummary: _reqStr(m, 'conflictSummary'),
      recordVersion: _reqInt(m, 'recordVersion', 1),
      createdAt: _reqInt(m, 'createdAt'),
      updatedAt: _reqInt(m, 'updatedAt'),
      resolvedAt: _optInt(m, 'resolvedAt'),
    );
  }
}

class V2IngestionResult {
  const V2IngestionResult({
    required this.outcome,
    this.transaction,
    this.entries = const [],
    this.sourceLink,
    this.reviewItem,
    this.classification,
    this.upsertedRule,
    this.message = '',
  });

  final V2IngestionOutcomeKind outcome;
  final V2Transaction? transaction;
  final List<V2AccountEntry> entries;
  final V2SourceLink? sourceLink;
  final V2ReviewItem? reviewItem;
  final V2ClassificationDecision? classification;
  final V2PayeeRule? upsertedRule;
  final String message;

  factory V2IngestionResult.fromMap(Map<Object?, Object?> m) {
    final tx = _optMap(m, 'transaction');
    final link = _optMap(m, 'sourceLink');
    final review = _optMap(m, 'reviewItem');
    final cls = _optMap(m, 'classification');
    final rule = _optMap(m, 'upsertedRule');
    return V2IngestionResult(
      outcome: V2IngestionOutcomeKind.fromCode(_optStr(m, 'outcome')),
      transaction: tx == null ? null : V2Transaction.fromMap(tx),
      entries: _mapList(m['entries']).map(V2AccountEntry.fromMap).toList(),
      sourceLink: link == null ? null : V2SourceLink.fromMap(link),
      reviewItem: review == null ? null : V2ReviewItem.fromMap(review),
      classification:
          cls == null ? null : V2ClassificationDecision.fromMap(cls),
      upsertedRule: rule == null ? null : V2PayeeRule.fromMap(rule),
      message: _reqStr(m, 'message'),
    );
  }
}

class V2ReviewResolutionResult {
  const V2ReviewResolutionResult({
    required this.reviewItem,
    this.transaction,
    this.entries = const [],
    this.sourceLink,
    this.upsertedRule,
  });

  final V2ReviewItem reviewItem;
  final V2Transaction? transaction;
  final List<V2AccountEntry> entries;
  final V2SourceLink? sourceLink;
  final V2PayeeRule? upsertedRule;

  factory V2ReviewResolutionResult.fromMap(Map<Object?, Object?> m) {
    final tx = _optMap(m, 'transaction');
    final link = _optMap(m, 'sourceLink');
    final rule = _optMap(m, 'upsertedRule');
    return V2ReviewResolutionResult(
      reviewItem: V2ReviewItem.fromMap(_optMap(m, 'reviewItem') ?? const {}),
      transaction: tx == null ? null : V2Transaction.fromMap(tx),
      entries: _mapList(m['entries']).map(V2AccountEntry.fromMap).toList(),
      sourceLink: link == null ? null : V2SourceLink.fromMap(link),
      upsertedRule: rule == null ? null : V2PayeeRule.fromMap(rule),
    );
  }
}

class V2GroupPairingAssignment {
  const V2GroupPairingAssignment({
    required this.reviewItemId,
    required this.expectedReviewVersion,
    this.matchedExistingTxId,
    this.expectedExistingTxVersion,
    this.accountIdForNewOrAssign,
    this.categoryId,
    this.newTxId,
  });

  final String reviewItemId;
  final int expectedReviewVersion;
  final String? matchedExistingTxId;
  final int? expectedExistingTxVersion;
  final String? accountIdForNewOrAssign;
  final String? categoryId;
  final String? newTxId;

  Map<String, Object?> toMap() => <String, Object?>{
        'reviewItemId': reviewItemId,
        'expectedReviewVersion': expectedReviewVersion,
        if (matchedExistingTxId != null)
          'matchedExistingTxId': matchedExistingTxId,
        if (expectedExistingTxVersion != null)
          'expectedExistingTxVersion': expectedExistingTxVersion,
        if (accountIdForNewOrAssign != null)
          'accountIdForNewOrAssign': accountIdForNewOrAssign,
        if (categoryId != null) 'categoryId': categoryId,
        if (newTxId != null) 'newTxId': newTxId,
      };
}

class V2GroupPairingResult {
  const V2GroupPairingResult({this.resolutions = const []});

  final List<V2ReviewResolutionResult> resolutions;

  factory V2GroupPairingResult.fromMap(Map<Object?, Object?> m) =>
      V2GroupPairingResult(
        resolutions: _mapList(m['resolutions'])
            .map(V2ReviewResolutionResult.fromMap)
            .toList(),
      );
}

class V2RawBillRowInput {
  const V2RawBillRowInput({
    required this.rowIndex,
    required this.rawTime,
    this.occurredAtMs,
    required this.rawDirection,
    required this.rawAmount,
    this.amountCents,
    this.rawPayee = '',
    this.rawProduct = '',
    this.rawCategoryHint = '',
    this.rawStatus = '',
    this.rawPaymentMethod = '',
    this.rawOrderId = '',
    this.rawMerchantOrderId = '',
    this.rawRemark = '',
    this.relatedOrderId = '',
    this.feeAmountCents,
    this.platformAccountScope = '',
  });

  final int rowIndex;
  final String rawTime;
  final int? occurredAtMs;
  final String rawDirection;
  final String rawAmount;
  final int? amountCents;
  final String rawPayee;
  final String rawProduct;
  final String rawCategoryHint;
  final String rawStatus;
  final String rawPaymentMethod;
  final String rawOrderId;
  final String rawMerchantOrderId;
  final String rawRemark;
  final String relatedOrderId;
  final int? feeAmountCents;
  final String platformAccountScope;

  Map<String, Object?> toMap() => <String, Object?>{
        'rowIndex': rowIndex,
        'rawTime': rawTime,
        if (occurredAtMs != null) 'occurredAtMs': occurredAtMs,
        'rawDirection': rawDirection,
        'rawAmount': rawAmount,
        if (amountCents != null) 'amountCents': amountCents,
        'rawPayee': rawPayee,
        'rawProduct': rawProduct,
        'rawCategoryHint': rawCategoryHint,
        'rawStatus': rawStatus,
        'rawPaymentMethod': rawPaymentMethod,
        'rawOrderId': rawOrderId,
        'rawMerchantOrderId': rawMerchantOrderId,
        'rawRemark': rawRemark,
        'relatedOrderId': relatedOrderId,
        if (feeAmountCents != null) 'feeAmountCents': feeAmountCents,
        'platformAccountScope': platformAccountScope,
      };
}

class V2StagedImportRow {
  const V2StagedImportRow({
    required this.rowId,
    required this.rowIndex,
    required this.category,
    required this.defaultSelected,
    required this.selected,
    required this.clue,
    this.suggestedCategoryId,
    this.suggestedAccountId,
    this.classification,
    this.matchedTxId,
    this.candidateTxIds = const [],
    this.feeCents,
    required this.reason,
  });

  final String rowId;
  final int rowIndex;
  final V2ImportRowCategory category;
  final bool defaultSelected;
  final bool selected;
  final V2ReviewCluePayload clue;
  final String? suggestedCategoryId;
  final String? suggestedAccountId;
  final V2ClassificationDecision? classification;
  final String? matchedTxId;
  final List<String> candidateTxIds;
  final int? feeCents;
  final String reason;

  factory V2StagedImportRow.fromMap(Map<Object?, Object?> m) {
    final cls = _optMap(m, 'classification');
    return V2StagedImportRow(
      rowId: _reqStr(m, 'rowId'),
      rowIndex: _reqInt(m, 'rowIndex'),
      category: V2ImportRowCategory.fromCode(_optStr(m, 'category')),
      defaultSelected: _reqBool(m, 'defaultSelected'),
      selected: _reqBool(m, 'selected'),
      clue: V2ReviewCluePayload.fromMap(_optMap(m, 'clue') ?? const {}),
      suggestedCategoryId: _optStr(m, 'suggestedCategoryId'),
      suggestedAccountId: _optStr(m, 'suggestedAccountId'),
      classification:
          cls == null ? null : V2ClassificationDecision.fromMap(cls),
      matchedTxId: _optStr(m, 'matchedTxId'),
      candidateTxIds: _strList(m['candidateTxIds']),
      feeCents: _optInt(m, 'feeCents'),
      reason: _reqStr(m, 'reason'),
    );
  }
}

class V2StagedImportBatchPreview {
  const V2StagedImportBatchPreview({
    required this.batchId,
    required this.platform,
    required this.fileName,
    required this.fileFingerprint,
    required this.previewRevision,
    required this.status,
    this.rows = const [],
    this.countsByCategory = const {},
    required this.expectedNetExpenseDeltaCents,
    required this.expectedOrdinaryIncomeDeltaCents,
    required this.expectedRefundInflowDeltaCents,
  });

  final String batchId;
  final V2BillPlatformKind platform;
  final String fileName;
  final String fileFingerprint;
  final int previewRevision;
  final V2ImportBatchStatus status;
  final List<V2StagedImportRow> rows;
  final Map<V2ImportRowCategory, int> countsByCategory;
  final int expectedNetExpenseDeltaCents;
  final int expectedOrdinaryIncomeDeltaCents;
  final int expectedRefundInflowDeltaCents;

  factory V2StagedImportBatchPreview.fromMap(Map<Object?, Object?> m) {
    final rawCounts = _optMap(m, 'countsByCategory') ?? const {};
    final counts = <V2ImportRowCategory, int>{};
    rawCounts.forEach((k, v) {
      if (k is String && v is num) {
        counts[V2ImportRowCategory.fromCode(k)] = v.toInt();
      }
    });
    return V2StagedImportBatchPreview(
      batchId: _reqStr(m, 'batchId'),
      platform: V2BillPlatformKind.fromCode(_optStr(m, 'platform')),
      fileName: _reqStr(m, 'fileName'),
      fileFingerprint: _reqStr(m, 'fileFingerprint'),
      previewRevision: _reqInt(m, 'previewRevision'),
      status: V2ImportBatchStatus.fromCode(_optStr(m, 'status')),
      rows: _mapList(m['rows']).map(V2StagedImportRow.fromMap).toList(),
      countsByCategory: counts,
      expectedNetExpenseDeltaCents: _reqInt(m, 'expectedNetExpenseDeltaCents'),
      expectedOrdinaryIncomeDeltaCents:
          _reqInt(m, 'expectedOrdinaryIncomeDeltaCents'),
      expectedRefundInflowDeltaCents:
          _reqInt(m, 'expectedRefundInflowDeltaCents'),
    );
  }
}

class V2ImportRowOverride {
  const V2ImportRowOverride({
    required this.rowIndex,
    this.selected,
    this.categoryId = const V2FieldPatch.unchanged(),
    this.accountId = const V2FieldPatch.unchanged(),
    this.note = const V2FieldPatch.unchanged(),
    this.rememberRule = false,
  });

  final int rowIndex;
  final bool? selected;
  final V2FieldPatch<String?> categoryId;
  final V2FieldPatch<String?> accountId;
  final V2FieldPatch<String> note;
  final bool rememberRule;

  Map<String, Object?> toMap() => <String, Object?>{
        'rowIndex': rowIndex,
        if (selected != null) 'selected': selected,
        if (categoryId.isSet) 'categoryId': categoryId.value,
        if (accountId.isSet) 'accountId': accountId.value,
        if (note.isSet) 'note': note.value,
        'rememberRule': rememberRule,
      };
}

class V2ImportRowDrift {
  const V2ImportRowDrift({
    required this.rowIndex,
    required this.previewCategory,
    required this.currentCategory,
    this.previewMatchedTxId,
    this.currentMatchedTxId,
    required this.reason,
  });

  final int rowIndex;
  final V2ImportRowCategory previewCategory;
  final V2ImportRowCategory currentCategory;
  final String? previewMatchedTxId;
  final String? currentMatchedTxId;
  final String reason;

  factory V2ImportRowDrift.fromMap(Map<Object?, Object?> m) => V2ImportRowDrift(
        rowIndex: _reqInt(m, 'rowIndex'),
        previewCategory:
            V2ImportRowCategory.fromCode(_optStr(m, 'previewCategory')),
        currentCategory:
            V2ImportRowCategory.fromCode(_optStr(m, 'currentCategory')),
        previewMatchedTxId: _optStr(m, 'previewMatchedTxId'),
        currentMatchedTxId: _optStr(m, 'currentMatchedTxId'),
        reason: _reqStr(m, 'reason'),
      );
}

class V2ImportCommitResult {
  const V2ImportCommitResult({
    required this.status,
    required this.batchId,
    required this.previewRevision,
    required this.currentRevision,
    this.postedTxIds = const [],
    this.enrichedTxIds = const [],
    this.queuedReviewIds = const [],
    this.skippedCount = 0,
    this.savedRuleCount = 0,
    this.drifts = const [],
    this.message = '',
  });

  final V2ImportCommitStatus status;
  final String batchId;
  final int previewRevision;
  final int currentRevision;
  final List<String> postedTxIds;
  final List<String> enrichedTxIds;
  final List<String> queuedReviewIds;
  final int skippedCount;
  final int savedRuleCount;
  final List<V2ImportRowDrift> drifts;
  final String message;

  factory V2ImportCommitResult.fromMap(Map<Object?, Object?> m) =>
      V2ImportCommitResult(
        status: V2ImportCommitStatus.fromCode(_optStr(m, 'status')),
        batchId: _reqStr(m, 'batchId'),
        previewRevision: _reqInt(m, 'previewRevision'),
        currentRevision: _reqInt(m, 'currentRevision'),
        postedTxIds: _strList(m['postedTxIds']),
        enrichedTxIds: _strList(m['enrichedTxIds']),
        queuedReviewIds: _strList(m['queuedReviewIds']),
        skippedCount: _reqInt(m, 'skippedCount'),
        savedRuleCount: _reqInt(m, 'savedRuleCount'),
        drifts: _mapList(m['drifts']).map(V2ImportRowDrift.fromMap).toList(),
        message: _reqStr(m, 'message'),
      );
}

class V2CancelImportBatchResult {
  const V2CancelImportBatchResult({
    required this.batchId,
    required this.deletedStagedRows,
  });

  final String batchId;
  final int deletedStagedRows;

  factory V2CancelImportBatchResult.fromMap(Map<Object?, Object?> m) =>
      V2CancelImportBatchResult(
        batchId: _reqStr(m, 'batchId'),
        deletedStagedRows: _reqInt(m, 'deletedStagedRows'),
      );
}

class V2MonthlyNetDelta {
  const V2MonthlyNetDelta({
    required this.yearMonth,
    required this.beforeNetExpenseCents,
    required this.afterNetExpenseCents,
    required this.beforeOrdinaryIncomeCents,
    required this.afterOrdinaryIncomeCents,
  });

  final String yearMonth;
  final int beforeNetExpenseCents;
  final int afterNetExpenseCents;
  final int beforeOrdinaryIncomeCents;
  final int afterOrdinaryIncomeCents;

  factory V2MonthlyNetDelta.fromMap(Map<Object?, Object?> m) =>
      V2MonthlyNetDelta(
        yearMonth: _reqStr(m, 'yearMonth'),
        beforeNetExpenseCents: _reqInt(m, 'beforeNetExpenseCents'),
        afterNetExpenseCents: _reqInt(m, 'afterNetExpenseCents'),
        beforeOrdinaryIncomeCents: _reqInt(m, 'beforeOrdinaryIncomeCents'),
        afterOrdinaryIncomeCents: _reqInt(m, 'afterOrdinaryIncomeCents'),
      );
}

class V2HistoricalCorrectionPreview {
  const V2HistoricalCorrectionPreview({
    required this.targetLedgerId,
    this.legacyIncomeTxId,
    this.originalExpenseTxId,
    this.transferFromTxId,
    this.transferToTxId,
    this.monthlyDeltas = const [],
    required this.totalBalanceChangeCents,
  });

  final String targetLedgerId;
  final String? legacyIncomeTxId;
  final String? originalExpenseTxId;
  final String? transferFromTxId;
  final String? transferToTxId;
  final List<V2MonthlyNetDelta> monthlyDeltas;
  final int totalBalanceChangeCents;

  factory V2HistoricalCorrectionPreview.fromMap(Map<Object?, Object?> m) =>
      V2HistoricalCorrectionPreview(
        targetLedgerId: _reqStr(m, 'targetLedgerId'),
        legacyIncomeTxId: _optStr(m, 'legacyIncomeTxId'),
        originalExpenseTxId: _optStr(m, 'originalExpenseTxId'),
        transferFromTxId: _optStr(m, 'transferFromTxId'),
        transferToTxId: _optStr(m, 'transferToTxId'),
        monthlyDeltas: _mapList(m['monthlyDeltas'])
            .map(V2MonthlyNetDelta.fromMap)
            .toList(),
        totalBalanceChangeCents: _reqInt(m, 'totalBalanceChangeCents'),
      );
}

class V2HistoricalCorrectionResult {
  const V2HistoricalCorrectionResult({
    required this.preview,
    this.voidedTxIds = const [],
    this.createdTxIds = const [],
  });

  final V2HistoricalCorrectionPreview preview;
  final List<String> voidedTxIds;
  final List<String> createdTxIds;

  factory V2HistoricalCorrectionResult.fromMap(Map<Object?, Object?> m) =>
      V2HistoricalCorrectionResult(
        preview: V2HistoricalCorrectionPreview.fromMap(
          _optMap(m, 'preview') ?? const {},
        ),
        voidedTxIds: _strList(m['voidedTxIds']),
        createdTxIds: _strList(m['createdTxIds']),
      );
}

class V2BackupDiagnostic {
  const V2BackupDiagnostic({
    required this.severity,
    required this.section,
    this.itemIndex,
    this.fieldName,
    required this.message,
  });

  final V2DiagnosticSeverity severity;
  final String section;
  final int? itemIndex;
  final String? fieldName;
  final String message;

  factory V2BackupDiagnostic.fromMap(Map<Object?, Object?> m) =>
      V2BackupDiagnostic(
        severity: V2DiagnosticSeverity.fromCode(_optStr(m, 'severity')),
        section: _reqStr(m, 'section'),
        itemIndex: _optInt(m, 'itemIndex'),
        fieldName: _optStr(m, 'fieldName'),
        message: _reqStr(m, 'message'),
      );
}

class V2BackupLedgerOverview {
  const V2BackupLedgerOverview({
    required this.schemaVersion,
    required this.timezoneId,
    required this.categoryCount,
    required this.accountCount,
    required this.budgetCount,
    required this.ruleCount,
    required this.transactionCount,
    required this.accountEntryCount,
    required this.sourceLinkCount,
    required this.verifiedTotalBalanceCents,
    required this.pendingAccountTxCount,
    required this.inTransitTxCount,
    required this.openReviewCount,
    this.earliestBizDate,
    this.latestBizDate,
    this.includesPayeeRules = true,
  });

  final int schemaVersion;
  final String timezoneId;
  final int categoryCount;
  final int accountCount;
  final int budgetCount;
  final int ruleCount;
  final int transactionCount;
  final int accountEntryCount;
  final int sourceLinkCount;
  final int verifiedTotalBalanceCents;
  final int pendingAccountTxCount;
  final int inTransitTxCount;
  final int openReviewCount;
  final String? earliestBizDate;
  final String? latestBizDate;
  final bool includesPayeeRules;

  factory V2BackupLedgerOverview.fromMap(Map<Object?, Object?> m) =>
      V2BackupLedgerOverview(
        schemaVersion: _reqInt(m, 'schemaVersion', 2),
        timezoneId: _reqStr(m, 'timezoneId', 'Asia/Shanghai'),
        categoryCount: _reqInt(m, 'categoryCount'),
        accountCount: _reqInt(m, 'accountCount'),
        budgetCount: _reqInt(m, 'budgetCount'),
        ruleCount: _reqInt(m, 'ruleCount'),
        transactionCount: _reqInt(m, 'transactionCount'),
        accountEntryCount: _reqInt(m, 'accountEntryCount'),
        sourceLinkCount: _reqInt(m, 'sourceLinkCount'),
        verifiedTotalBalanceCents: _reqInt(m, 'verifiedTotalBalanceCents'),
        pendingAccountTxCount: _reqInt(m, 'pendingAccountTxCount'),
        inTransitTxCount: _reqInt(m, 'inTransitTxCount'),
        openReviewCount: _reqInt(m, 'openReviewCount'),
        earliestBizDate: _optStr(m, 'earliestBizDate'),
        latestBizDate: _optStr(m, 'latestBizDate'),
        includesPayeeRules: _reqBool(m, 'includesPayeeRules', true),
      );
}

class V2BackupExportResult {
  const V2BackupExportResult({
    required this.ledgerId,
    required this.revision,
    required this.switchGeneration,
    required this.schemaVersion,
    required this.exportedAtMs,
    required this.jsonContent,
    required this.overview,
    required this.excludedOpenReviewCount,
    this.warnings = const [],
  });

  final String ledgerId;
  final int revision;
  final int switchGeneration;
  final int schemaVersion;
  final int exportedAtMs;
  final String jsonContent;
  final V2BackupLedgerOverview overview;
  final int excludedOpenReviewCount;
  final List<V2BackupDiagnostic> warnings;

  factory V2BackupExportResult.fromMap(Map<Object?, Object?> m) =>
      V2BackupExportResult(
        ledgerId: _reqStr(m, 'ledgerId'),
        revision: _reqInt(m, 'revision'),
        switchGeneration: _reqInt(m, 'switchGeneration'),
        schemaVersion: _reqInt(m, 'schemaVersion', 2),
        exportedAtMs: _reqInt(m, 'exportedAtMs'),
        jsonContent: _reqStr(m, 'jsonContent'),
        overview:
            V2BackupLedgerOverview.fromMap(_optMap(m, 'overview') ?? const {}),
        excludedOpenReviewCount: _reqInt(m, 'excludedOpenReviewCount'),
        warnings:
            _mapList(m['warnings']).map(V2BackupDiagnostic.fromMap).toList(),
      );
}

class V2BackupPrecheckReport {
  const V2BackupPrecheckReport({
    required this.valid,
    this.detectedSchemaVersion,
    this.includesPayeeRules = true,
    this.backupOverview,
    this.diagnostics = const [],
  });

  final bool valid;
  final int? detectedSchemaVersion;
  final bool includesPayeeRules;
  final V2BackupLedgerOverview? backupOverview;
  final List<V2BackupDiagnostic> diagnostics;

  List<V2BackupDiagnostic> get errors =>
      diagnostics.where((d) => d.severity == V2DiagnosticSeverity.error).toList();

  List<V2BackupDiagnostic> get warnings => diagnostics
      .where((d) => d.severity == V2DiagnosticSeverity.warning)
      .toList();

  factory V2BackupPrecheckReport.fromMap(Map<Object?, Object?> m) {
    final ov = _optMap(m, 'backupOverview');
    return V2BackupPrecheckReport(
      valid: _reqBool(m, 'valid'),
      detectedSchemaVersion: _optInt(m, 'detectedSchemaVersion'),
      includesPayeeRules: _reqBool(m, 'includesPayeeRules', true),
      backupOverview: ov == null ? null : V2BackupLedgerOverview.fromMap(ov),
      diagnostics:
          _mapList(m['diagnostics']).map(V2BackupDiagnostic.fromMap).toList(),
    );
  }
}

class V2RestoreStagingPreview {
  const V2RestoreStagingPreview({
    required this.candidateLedgerId,
    required this.sourceSchemaVersion,
    required this.precheck,
    required this.backupOverview,
    this.currentLedgerId,
    this.expectedCurrentGeneration,
    this.expectedCurrentRevision,
    this.currentOverview,
    required this.balanceDiffCents,
    this.integrityCheckResult = const [],
    this.foreignKeyCheckViolations = const [],
    this.warnings = const [],
    required this.readyToCommit,
  });

  final String candidateLedgerId;
  final int sourceSchemaVersion;
  final V2BackupPrecheckReport precheck;
  final V2BackupLedgerOverview backupOverview;
  final String? currentLedgerId;
  final int? expectedCurrentGeneration;
  final int? expectedCurrentRevision;
  final V2BackupLedgerOverview? currentOverview;
  final int balanceDiffCents;
  final List<String> integrityCheckResult;
  final List<String> foreignKeyCheckViolations;
  final List<V2BackupDiagnostic> warnings;
  final bool readyToCommit;

  factory V2RestoreStagingPreview.fromMap(Map<Object?, Object?> m) {
    final cur = _optMap(m, 'currentOverview');
    return V2RestoreStagingPreview(
      candidateLedgerId: _reqStr(m, 'candidateLedgerId'),
      sourceSchemaVersion: _reqInt(m, 'sourceSchemaVersion', 2),
      precheck:
          V2BackupPrecheckReport.fromMap(_optMap(m, 'precheck') ?? const {}),
      backupOverview: V2BackupLedgerOverview.fromMap(
        _optMap(m, 'backupOverview') ?? const {},
      ),
      currentLedgerId: _optStr(m, 'currentLedgerId'),
      expectedCurrentGeneration: _optInt(m, 'expectedCurrentGeneration'),
      expectedCurrentRevision: _optInt(m, 'expectedCurrentRevision'),
      currentOverview: cur == null ? null : V2BackupLedgerOverview.fromMap(cur),
      balanceDiffCents: _reqInt(m, 'balanceDiffCents'),
      integrityCheckResult: _strList(m['integrityCheckResult']),
      foreignKeyCheckViolations: _strList(m['foreignKeyCheckViolations']),
      warnings:
          _mapList(m['warnings']).map(V2BackupDiagnostic.fromMap).toList(),
      readyToCommit: _reqBool(m, 'readyToCommit'),
    );
  }
}

class V2RestoreCommitResult {
  const V2RestoreCommitResult({
    required this.activeLedgerState,
    required this.restoredLedgerId,
    this.previousLedgerId,
    required this.overview,
    required this.sourceSchemaVersion,
  });

  final V2ActiveLedgerState activeLedgerState;
  final String restoredLedgerId;
  final String? previousLedgerId;
  final V2BackupLedgerOverview overview;
  final int sourceSchemaVersion;

  factory V2RestoreCommitResult.fromMap(Map<Object?, Object?> m) =>
      V2RestoreCommitResult(
        activeLedgerState: V2ActiveLedgerState.fromMap(
          _optMap(m, 'activeLedgerState') ?? const {},
        ),
        restoredLedgerId: _reqStr(m, 'restoredLedgerId'),
        previousLedgerId: _optStr(m, 'previousLedgerId'),
        overview:
            V2BackupLedgerOverview.fromMap(_optMap(m, 'overview') ?? const {}),
        sourceSchemaVersion: _reqInt(m, 'sourceSchemaVersion', 2),
      );
}

class V2RestoreCancelResult {
  const V2RestoreCancelResult({
    required this.candidateLedgerId,
    required this.discarded,
    this.activeLedgerState,
  });

  final String candidateLedgerId;
  final bool discarded;
  final V2ActiveLedgerState? activeLedgerState;

  factory V2RestoreCancelResult.fromMap(Map<Object?, Object?> m) {
    final state = _optMap(m, 'activeLedgerState');
    return V2RestoreCancelResult(
      candidateLedgerId: _reqStr(m, 'candidateLedgerId'),
      discarded: _reqBool(m, 'discarded'),
      activeLedgerState:
          state == null ? null : V2ActiveLedgerState.fromMap(state),
    );
  }
}
