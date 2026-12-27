/// 收支类型枚举
enum TransactionType {
  expense('expense', '支出'),
  income('income', '收入');

  const TransactionType(this.code, this.label);

  final String code;
  final String label;

  static TransactionType fromCode(String code) {
    return TransactionType.values.firstWhere(
      (e) => e.code == code,
      orElse: () => TransactionType.expense,
    );
  }
}

/// 记账来源（为阶段 2 导入与阶段 3 自动记账预留）
enum TransactionSource {
  manual('manual', '手动记账'),
  importBill('import', '账单导入'),
  autoCapture('auto', '自动记账');

  const TransactionSource(this.code, this.label);

  final String code;
  final String label;

  static TransactionSource fromCode(String code) {
    return TransactionSource.values.firstWhere(
      (e) => e.code == code,
      orElse: () => TransactionSource.manual,
    );
  }
}

/// 金额工具：全库使用整数“分”存储，杜绝浮点精度误差
class MoneyFormat {
  /// 将“分”格式化为保留两位小数的元字符串（如 1550 -> "15.50"）
  static String formatYuan(int cents) {
    final negative = cents < 0;
    final absCents = cents.abs();
    final yuan = absCents ~/ 100;
    final fen = absCents % 100;
    final fenStr = fen.toString().padLeft(2, '0');
    return '${negative ? '-' : ''}$yuan.$fenStr';
  }

  /// 将“分”格式化为带人民币符号的字符串（如 1550 -> "¥15.50"）
  static String formatCurrency(int cents) {
    if (cents < 0) {
      return '-¥${formatYuan(cents.abs())}';
    }
    return '¥${formatYuan(cents)}';
  }

  /// 将用户输入的元字符串安全解析为正整数“分”（非法或 <= 0 返回 null）
  static int? parsePositiveYuanToCents(String raw) {
    final text = raw.trim().replaceAll(',', '');
    if (text.isEmpty) return null;
    final match = RegExp(r'^(\d+)(?:\.(\d{1,2}))?$').firstMatch(text);
    if (match == null) return null;
    final yuan = int.tryParse(match.group(1)!);
    if (yuan == null) return null;
    final fracStr = (match.group(2) ?? '').padRight(2, '0');
    final fen = int.tryParse(fracStr) ?? 0;
    final total = yuan * 100 + fen;
    return total > 0 ? total : null;
  }

  /// 解析非负期初余额（元）为分。留空视为零，格式错误或溢出返回 null。
  static int? parseNonNegativeYuanToCents(String raw) {
    final text = raw.trim();
    if (text.isEmpty) return 0;
    final match = RegExp(
      r'^(\d+|\d{1,3}(?:,\d{3})+)(?:\.(\d{1,2}))?$',
    ).firstMatch(text);
    if (match == null) return null;
    final yuan = match.group(1)!.replaceAll(',', '');
    final fen = (match.group(2) ?? '').padRight(2, '0');
    // 直接解析完整的分值，避免先乘 100 产生整数回绕。
    return int.tryParse('$yuan$fen');
  }

  /// 生成年月标识（如 2026-12）
  static String yearMonthKey(int year, int month) {
    return '$year-${month.toString().padLeft(2, '0')}';
  }
}

/// 分类模型
class LedgerCategory {
  const LedgerCategory({
    this.id,
    required this.name,
    required this.type,
    required this.iconName,
    required this.colorValue,
    this.sortOrder = 0,
    this.isDefault = false,
  });

  final int? id;
  final String name;
  final TransactionType type;
  final String iconName;
  final int colorValue;
  final int sortOrder;
  final bool isDefault;

  LedgerCategory copyWith({
    int? id,
    String? name,
    TransactionType? type,
    String? iconName,
    int? colorValue,
    int? sortOrder,
    bool? isDefault,
  }) {
    return LedgerCategory(
      id: id ?? this.id,
      name: name ?? this.name,
      type: type ?? this.type,
      iconName: iconName ?? this.iconName,
      colorValue: colorValue ?? this.colorValue,
      sortOrder: sortOrder ?? this.sortOrder,
      isDefault: isDefault ?? this.isDefault,
    );
  }

  Map<String, Object?> toMap() => {
        if (id != null) 'id': id,
        'name': name,
        'type': type.code,
        'icon_name': iconName,
        'color_value': colorValue,
        'sort_order': sortOrder,
        'is_default': isDefault ? 1 : 0,
      };

  factory LedgerCategory.fromMap(Map<String, Object?> map) {
    return LedgerCategory(
      id: map['id'] as int?,
      name: map['name'] as String,
      type: TransactionType.fromCode(map['type'] as String),
      iconName: map['icon_name'] as String,
      colorValue: map['color_value'] as int,
      sortOrder: (map['sort_order'] as int?) ?? 0,
      isDefault: ((map['is_default'] as int?) ?? 0) == 1,
    );
  }
}

/// 账户模型（微信、支付宝、银行卡、校园卡、现金等）
class LedgerAccount {
  const LedgerAccount({
    this.id,
    required this.name,
    required this.iconName,
    required this.colorValue,
    this.initialBalanceCents = 0,
    this.sortOrder = 0,
    this.isDefault = false,
  });

  final int? id;
  final String name;
  final String iconName;
  final int colorValue;
  final int initialBalanceCents;
  final int sortOrder;
  final bool isDefault;

  LedgerAccount copyWith({
    int? id,
    String? name,
    String? iconName,
    int? colorValue,
    int? initialBalanceCents,
    int? sortOrder,
    bool? isDefault,
  }) {
    return LedgerAccount(
      id: id ?? this.id,
      name: name ?? this.name,
      iconName: iconName ?? this.iconName,
      colorValue: colorValue ?? this.colorValue,
      initialBalanceCents: initialBalanceCents ?? this.initialBalanceCents,
      sortOrder: sortOrder ?? this.sortOrder,
      isDefault: isDefault ?? this.isDefault,
    );
  }

  Map<String, Object?> toMap() => {
        if (id != null) 'id': id,
        'name': name,
        'icon_name': iconName,
        'color_value': colorValue,
        'initial_balance_cents': initialBalanceCents,
        'sort_order': sortOrder,
        'is_default': isDefault ? 1 : 0,
      };

  factory LedgerAccount.fromMap(Map<String, Object?> map) {
    return LedgerAccount(
      id: map['id'] as int?,
      name: map['name'] as String,
      iconName: map['icon_name'] as String,
      colorValue: map['color_value'] as int,
      initialBalanceCents: (map['initial_balance_cents'] as int?) ?? 0,
      sortOrder: (map['sort_order'] as int?) ?? 0,
      isDefault: ((map['is_default'] as int?) ?? 0) == 1,
    );
  }
}

/// 删除账户的影响。流水迁往接收账户，原期初余额不会随之转入。
class AccountDeleteImpact {
  const AccountDeleteImpact({
    required this.account,
    required this.fallbackAccount,
    required this.migratedTransactionCount,
    required this.lostInitialBalanceCents,
  });

  final LedgerAccount account;
  final LedgerAccount fallbackAccount;
  final int migratedTransactionCount;
  final int lostInitialBalanceCents;
}

/// 删除分类的影响。流水迁往同类型分类，关联的分类预算和私人规则会被删除。
class CategoryDeleteImpact {
  const CategoryDeleteImpact({
    required this.category,
    required this.fallbackCategory,
    required this.migratedTransactionCount,
    required this.deletedBudgetCount,
    required this.deletedRuleCount,
  });

  final LedgerCategory category;
  final LedgerCategory fallbackCategory;
  final int migratedTransactionCount;
  final int deletedBudgetCount;
  final int deletedRuleCount;
}

/// 账单流水模型
class LedgerTransaction {
  const LedgerTransaction({
    this.id,
    required this.type,
    required this.amountCents,
    required this.categoryId,
    required this.accountId,
    this.payee = '',
    this.note = '',
    required this.occurredAt,
    this.source = TransactionSource.manual,
    this.externalId,
    this.createdAt,
    this.updatedAt,
  });

  final int? id;
  final TransactionType type;
  final int amountCents;
  final int categoryId;
  final int accountId;

  /// 收款方 / 商户名（回答“这笔钱到底花给谁了”）
  final String payee;
  final String note;
  final DateTime occurredAt;
  final TransactionSource source;

  /// 外部交易单号或去重指纹（预留给阶段 2 官方账单导入去重）
  final String? externalId;
  final DateTime? createdAt;
  final DateTime? updatedAt;

  LedgerTransaction copyWith({
    int? id,
    TransactionType? type,
    int? amountCents,
    int? categoryId,
    int? accountId,
    String? payee,
    String? note,
    DateTime? occurredAt,
    TransactionSource? source,
    String? externalId,
    DateTime? createdAt,
    DateTime? updatedAt,
  }) {
    return LedgerTransaction(
      id: id ?? this.id,
      type: type ?? this.type,
      amountCents: amountCents ?? this.amountCents,
      categoryId: categoryId ?? this.categoryId,
      accountId: accountId ?? this.accountId,
      payee: payee ?? this.payee,
      note: note ?? this.note,
      occurredAt: occurredAt ?? this.occurredAt,
      source: source ?? this.source,
      externalId: externalId ?? this.externalId,
      createdAt: createdAt ?? this.createdAt,
      updatedAt: updatedAt ?? this.updatedAt,
    );
  }

  Map<String, Object?> toMap() {
    return {
      if (id != null) 'id': id,
      'type': type.code,
      'amount_cents': amountCents,
      'category_id': categoryId,
      'account_id': accountId,
      'payee': payee.trim(),
      'note': note.trim(),
      'occurred_at': occurredAt.millisecondsSinceEpoch,
      'source': source.code,
      'external_id': externalId,
      'created_at': (createdAt ?? occurredAt).millisecondsSinceEpoch,
      'updated_at': (updatedAt ?? DateTime.now()).millisecondsSinceEpoch,
    };
  }

  factory LedgerTransaction.fromMap(Map<String, Object?> map) {
    return LedgerTransaction(
      id: map['id'] as int?,
      type: TransactionType.fromCode(map['type'] as String),
      amountCents: map['amount_cents'] as int,
      categoryId: map['category_id'] as int,
      accountId: map['account_id'] as int,
      payee: (map['payee'] as String?) ?? '',
      note: (map['note'] as String?) ?? '',
      occurredAt: DateTime.fromMillisecondsSinceEpoch(map['occurred_at'] as int),
      source: TransactionSource.fromCode((map['source'] as String?) ?? 'manual'),
      externalId: map['external_id'] as String?,
      createdAt: map['created_at'] != null
          ? DateTime.fromMillisecondsSinceEpoch(map['created_at'] as int)
          : null,
      updatedAt: map['updated_at'] != null
          ? DateTime.fromMillisecondsSinceEpoch(map['updated_at'] as int)
          : null,
    );
  }
}

/// 附带分类与账户详情的账单视图对象（便于界面展示与导出）
class TransactionDetail {
  const TransactionDetail({
    required this.transaction,
    required this.category,
    required this.account,
  });

  final LedgerTransaction transaction;
  final LedgerCategory category;
  final LedgerAccount account;
}

/// 月度/分类预算模型（categoryId == 0 表示月度总预算）
class LedgerBudget {
  const LedgerBudget({
    this.id,
    required this.yearMonth,
    this.categoryId = 0,
    required this.amountCents,
  }) : _updatedAt = null;

  LedgerBudget.fromMap(Map<String, Object?> map)
      : id = map['id'] as int?,
        yearMonth = map['year_month'] as String,
        categoryId = map['category_id'] as int,
        amountCents = map['amount_cents'] as int,
        _updatedAt = map['updated_at'] as int?;

  final int? id;
  final String yearMonth;
  final int categoryId;
  final int amountCents;
  final int? _updatedAt;

  bool get isTotalBudget => categoryId == 0;

  Map<String, Object?> toMap() => {
        if (id != null) 'id': id,
        'year_month': yearMonth,
        'category_id': categoryId,
        'amount_cents': amountCents,
        'updated_at': _updatedAt ?? DateTime.now().millisecondsSinceEpoch,
      };
}

/// 分类汇总排行项（回答“钱花在什么上面了”）
class CategorySummary {
  const CategorySummary({
    required this.category,
    required this.totalCents,
    required this.count,
    required this.ratio,
    this.budgetCents,
  });

  final LedgerCategory category;
  final int totalCents;
  final int count;
  final double ratio;
  final int? budgetCents;

  double? get budgetUsageRatio =>
      (budgetCents != null && budgetCents! > 0) ? totalCents / budgetCents! : null;

  bool get isOverBudget =>
      budgetCents != null && budgetCents! > 0 && totalCents > budgetCents!;
}

/// 收款方/商户汇总排行项（回答“每一笔钱到底花给谁了”）
class PayeeSummary {
  const PayeeSummary({
    required this.payeeName,
    required this.rawPayee,
    required this.totalCents,
    required this.count,
    required this.ratio,
    required this.topCategoryName,
  });

  /// 展示名（若为空则显示“未填写收款方”）
  final String payeeName;

  /// 数据库原始值（用于点击后精准筛选该收款方的全部记录）
  final String rawPayee;
  final int totalCents;
  final int count;
  final double ratio;
  final String topCategoryName;
}

/// 按天支出趋势数据点
class DailyExpensePoint {
  const DailyExpensePoint({
    required this.day,
    required this.expenseCents,
  });

  final int day;
  final int expenseCents;
}

/// 月度完整归纳汇总对象
class MonthlySummary {
  const MonthlySummary({
    required this.year,
    required this.month,
    required this.totalExpenseCents,
    required this.totalIncomeCents,
    required this.expenseCount,
    required this.incomeCount,
    required this.dailyAverageExpenseCents,
    required this.totalBudgetCents,
    required this.categorySummaries,
    required this.payeeSummaries,
    required this.dailyExpenses,
  });

  final int year;
  final int month;
  final int totalExpenseCents;
  final int totalIncomeCents;
  final int expenseCount;
  final int incomeCount;
  final int dailyAverageExpenseCents;
  final int? totalBudgetCents;
  final List<CategorySummary> categorySummaries;
  final List<PayeeSummary> payeeSummaries;
  final List<DailyExpensePoint> dailyExpenses;

  int get balanceCents => totalIncomeCents - totalExpenseCents;

  double? get budgetUsageRatio =>
      (totalBudgetCents != null && totalBudgetCents! > 0)
          ? totalExpenseCents / totalBudgetCents!
          : null;

  bool get isOverBudget =>
      totalBudgetCents != null &&
      totalBudgetCents! > 0 &&
      totalExpenseCents > totalBudgetCents!;
}

/// 流水查询筛选条件
class TransactionFilter {
  const TransactionFilter({
    this.year,
    this.month,
    this.type,
    this.categoryId,
    this.accountId,
    this.keyword,
    this.exactPayee,
  });

  final int? year;
  final int? month;
  final TransactionType? type;
  final int? categoryId;
  final int? accountId;
  final String? keyword;
  final String? exactPayee;

  bool get hasExtraFilters =>
      type != null ||
      categoryId != null ||
      accountId != null ||
      (keyword != null && keyword!.trim().isNotEmpty) ||
      exactPayee != null;
}

/// 账户净额概览
class AccountOverview {
  const AccountOverview({
    required this.account,
    required this.expenseCents,
    required this.incomeCents,
    required this.transactionCount,
  });

  final LedgerAccount account;
  final int expenseCents;
  final int incomeCents;
  final int transactionCount;

  int get currentBalanceCents =>
      account.initialBalanceCents + incomeCents - expenseCents;
}

/// 私人记忆本规则模型：记住某个收款方/商户固定归入哪个分类
class PayeeRule {
  const PayeeRule({
    this.id,
    required this.payeeKeyword,
    required this.categoryId,
    this.defaultNote = '',
    this.createdAt,
  });

  final int? id;
  final String payeeKeyword;
  final int categoryId;
  final String defaultNote;
  final DateTime? createdAt;

  PayeeRule copyWith({
    int? id,
    String? payeeKeyword,
    int? categoryId,
    String? defaultNote,
    DateTime? createdAt,
  }) {
    return PayeeRule(
      id: id ?? this.id,
      payeeKeyword: payeeKeyword ?? this.payeeKeyword,
      categoryId: categoryId ?? this.categoryId,
      defaultNote: defaultNote ?? this.defaultNote,
      createdAt: createdAt ?? this.createdAt,
    );
  }

  Map<String, Object?> toMap() => {
        if (id != null) 'id': id,
        'payee_keyword': payeeKeyword.trim(),
        'category_id': categoryId,
        'default_note': defaultNote.trim(),
        'created_at': (createdAt ?? DateTime.now()).millisecondsSinceEpoch,
      };

  factory PayeeRule.fromMap(Map<String, Object?> map) {
    return PayeeRule(
      id: map['id'] as int?,
      payeeKeyword: map['payee_keyword'] as String,
      categoryId: map['category_id'] as int,
      defaultNote: (map['default_note'] as String?) ?? '',
      createdAt: map['created_at'] != null
          ? DateTime.fromMillisecondsSinceEpoch(map['created_at'] as int)
          : null,
    );
  }
}

/// 智能归类命中来源
enum ClassificationSource {
  personalMemory('私人记忆本'),
  builtinKeyword('内置词典'),
  billHint('账单原分类'),
  fallback('默认兜底');

  const ClassificationSource(this.label);

  final String label;
}

/// 智能归类结果
class ClassificationResult {
  const ClassificationResult({
    required this.category,
    required this.source,
    this.matchedKeyword,
    this.suggestedNote,
  });

  final LedgerCategory category;
  final ClassificationSource source;
  final String? matchedKeyword;
  final String? suggestedNote;
}
