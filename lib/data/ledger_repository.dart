import 'package:flutter/foundation.dart' show listEquals;
import 'package:sifang_ledger/data/app_database.dart';
import 'package:sifang_ledger/data/default_seed.dart';
import 'package:sifang_ledger/data/ledger_analytics.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sqflite/sqflite.dart';

part 'src/ledger_restore_point.dart';

/// 记账数据仓储抽象接口（生产环境使用 SQLite 实现，测试环境可使用内存实现）
abstract class ILedgerRepository {
  Future<List<LedgerCategory>> getCategories({TransactionType? type});
  Future<int> addCategory(LedgerCategory category);
  Future<void> updateCategory(LedgerCategory category);
  Future<void> deleteCategory(int categoryId);

  Future<List<LedgerAccount>> getAccounts();
  Future<int> addAccount(LedgerAccount account);
  Future<void> updateAccount(LedgerAccount account);
  Future<void> deleteAccount(int accountId);
  Future<List<AccountOverview>> getAccountOverviews();

  Future<int> addTransaction(LedgerTransaction tx);
  Future<void> updateTransaction(LedgerTransaction tx);
  Future<void> deleteTransaction(int id);
  Future<List<TransactionDetail>> queryTransactions([
    TransactionFilter filter = const TransactionFilter(),
  ]);
  Future<List<String>> getFrequentPayees({int limit = 12});

  Future<List<LedgerBudget>> getBudgetsForMonth(int year, int month);
  Future<List<LedgerBudget>> getAllBudgets();
  Future<void> setBudget({
    required int year,
    required int month,
    int categoryId = 0,
    required int amountCents,
  });

  Future<MonthlySummary> getMonthlySummary(
    int year,
    int month, {
    DateTime? nowOverride,
  });

  /// 私人记忆本规则 CRUD
  Future<List<PayeeRule>> getPayeeRules();
  Future<int> upsertPayeeRule(PayeeRule rule);
  Future<void> deletePayeeRule(int id);

  /// 批量入库与已导入外部单号查询（供阶段 2 账单导入去重使用）
  Future<Set<String>> getExistingExternalIds();
  Future<int> addTransactionsBatch(List<LedgerTransaction> transactions);

  /// 整库快照替换（用于本地 JSON 备份恢复）
  Future<void> replaceAllData({
    required List<LedgerCategory> categories,
    required List<LedgerAccount> accounts,
    required List<LedgerTransaction> transactions,
    required List<LedgerBudget> budgets,
    List<PayeeRule> payeeRules = const [],
  });
}

/// 基于本地 SQLite 的生产仓储实现
class LedgerRepository implements ILedgerRepository {
  LedgerRepository(this._appDatabase);

  final AppDatabase _appDatabase;

  Future<Database> get _db => _appDatabase.database;

  @override
  Future<List<LedgerCategory>> getCategories({TransactionType? type}) async {
    final db = await _db;
    final rows = await db.query(
      'categories',
      where: type != null ? 'type = ?' : null,
      whereArgs: type != null ? [type.code] : null,
      orderBy: 'sort_order ASC, id ASC',
    );
    return rows.map(LedgerCategory.fromMap).toList();
  }

  @override
  Future<int> addCategory(LedgerCategory category) async {
    final db = await _db;
    return db.insert('categories', category.toMap());
  }

  @override
  Future<void> updateCategory(LedgerCategory category) async {
    if (category.id == null) {
      throw ArgumentError('更新分类时 id 不能为空');
    }
    final db = await _db;
    await db.update(
      'categories',
      category.toMap(),
      where: 'id = ?',
      whereArgs: [category.id],
    );
  }

  @override
  Future<void> deleteCategory(int categoryId) async {
    final db = await _db;
    await db.transaction((txn) async {
      final targetRows = await txn.query(
        'categories',
        where: 'id = ?',
        whereArgs: [categoryId],
        limit: 1,
      );
      if (targetRows.isEmpty) return;
      final target = LedgerCategory.fromMap(targetRows.first);

      final siblings = await txn.query(
        'categories',
        where: 'type = ? AND id != ?',
        whereArgs: [target.type.code, categoryId],
        orderBy: 'sort_order DESC, id ASC',
      );
      if (siblings.isEmpty) {
        throw StateError('每种收支类型至少需要保留一个分类');
      }

      final fallbackRow = siblings.firstWhere(
        (r) => (r['name'] as String) == '其他',
        orElse: () => siblings.first,
      );
      final fallbackId = fallbackRow['id'] as int;

      await txn.update(
        'transactions',
        {'category_id': fallbackId},
        where: 'category_id = ?',
        whereArgs: [categoryId],
      );
      await txn.delete(
        'budgets',
        where: 'category_id = ?',
        whereArgs: [categoryId],
      );
      await txn.delete(
        'payee_rules',
        where: 'category_id = ?',
        whereArgs: [categoryId],
      );
      await txn.delete(
        'categories',
        where: 'id = ?',
        whereArgs: [categoryId],
      );
    });
  }

  @override
  Future<List<LedgerAccount>> getAccounts() async {
    final db = await _db;
    final rows = await db.query('accounts', orderBy: 'sort_order ASC, id ASC');
    return rows.map(LedgerAccount.fromMap).toList();
  }

  @override
  Future<int> addAccount(LedgerAccount account) async {
    final db = await _db;
    return db.insert('accounts', account.toMap());
  }

  @override
  Future<void> updateAccount(LedgerAccount account) async {
    if (account.id == null) {
      throw ArgumentError('更新账户时 id 不能为空');
    }
    final db = await _db;
    await db.update(
      'accounts',
      account.toMap(),
      where: 'id = ?',
      whereArgs: [account.id],
    );
  }

  @override
  Future<void> deleteAccount(int accountId) async {
    final db = await _db;
    await db.transaction((txn) async {
      final others = await txn.query(
        'accounts',
        where: 'id != ?',
        whereArgs: [accountId],
        orderBy: 'sort_order ASC, id ASC',
      );
      if (others.isEmpty) {
        throw StateError('至少需要保留一个账户');
      }
      final fallbackId = others.first['id'] as int;
      await txn.update(
        'transactions',
        {'account_id': fallbackId},
        where: 'account_id = ?',
        whereArgs: [accountId],
      );
      await txn.delete(
        'accounts',
        where: 'id = ?',
        whereArgs: [accountId],
      );
    });
  }

  @override
  Future<List<AccountOverview>> getAccountOverviews() async {
    final db = await _db;
    final accounts = await getAccounts();
    final rows = await db.rawQuery('''
      SELECT account_id, type, SUM(amount_cents) AS total_cents, COUNT(*) AS cnt
      FROM transactions
      GROUP BY account_id, type
    ''');

    final expenseMap = <int, int>{};
    final incomeMap = <int, int>{};
    final countMap = <int, int>{};

    for (final row in rows) {
      final accountId = row['account_id'] as int;
      final type = row['type'] as String;
      final total = (row['total_cents'] as int?) ?? 0;
      final cnt = (row['cnt'] as int?) ?? 0;
      countMap[accountId] = (countMap[accountId] ?? 0) + cnt;
      if (type == TransactionType.expense.code) {
        expenseMap[accountId] = total;
      } else {
        incomeMap[accountId] = total;
      }
    }

    return accounts.map((acc) {
      final id = acc.id!;
      return AccountOverview(
        account: acc,
        expenseCents: expenseMap[id] ?? 0,
        incomeCents: incomeMap[id] ?? 0,
        transactionCount: countMap[id] ?? 0,
      );
    }).toList();
  }

  @override
  Future<int> addTransaction(LedgerTransaction tx) async {
    if (tx.amountCents <= 0) {
      throw ArgumentError('记账金额必须大于 0');
    }
    final db = await _db;
    return db.insert('transactions', tx.toMap());
  }

  @override
  Future<void> updateTransaction(LedgerTransaction tx) async {
    if (tx.id == null) {
      throw ArgumentError('更新账单时 id 不能为空');
    }
    if (tx.amountCents <= 0) {
      throw ArgumentError('记账金额必须大于 0');
    }
    final db = await _db;
    await db.update(
      'transactions',
      tx.copyWith(updatedAt: DateTime.now()).toMap(),
      where: 'id = ?',
      whereArgs: [tx.id],
    );
  }

  @override
  Future<void> deleteTransaction(int id) async {
    final db = await _db;
    await db.delete('transactions', where: 'id = ?', whereArgs: [id]);
  }

  @override
  Future<List<TransactionDetail>> queryTransactions([
    TransactionFilter filter = const TransactionFilter(),
  ]) async {
    final db = await _db;
    final whereClauses = <String>[];
    final whereArgs = <Object?>[];

    if (filter.year != null && filter.month != null) {
      final startMs = DateTime(filter.year!, filter.month!, 1).millisecondsSinceEpoch;
      final endMs = DateTime(filter.year!, filter.month! + 1, 1).millisecondsSinceEpoch;
      whereClauses.add('occurred_at >= ? AND occurred_at < ?');
      whereArgs.addAll([startMs, endMs]);
    }
    if (filter.type != null) {
      whereClauses.add('type = ?');
      whereArgs.add(filter.type!.code);
    }
    if (filter.categoryId != null) {
      whereClauses.add('category_id = ?');
      whereArgs.add(filter.categoryId);
    }
    if (filter.accountId != null) {
      whereClauses.add('account_id = ?');
      whereArgs.add(filter.accountId);
    }
    if (filter.exactPayee != null) {
      whereClauses.add('payee = ?');
      whereArgs.add(filter.exactPayee);
    }
    if (filter.keyword != null && filter.keyword!.trim().isNotEmpty) {
      final kw = '%${filter.keyword!.trim()}%';
      whereClauses.add('(payee LIKE ? OR note LIKE ?)');
      whereArgs.addAll([kw, kw]);
    }

    final txRows = await db.query(
      'transactions',
      where: whereClauses.isEmpty ? null : whereClauses.join(' AND '),
      whereArgs: whereArgs.isEmpty ? null : whereArgs,
      orderBy: 'occurred_at DESC, id DESC',
    );

    if (txRows.isEmpty) return [];

    final categories = await getCategories();
    final accounts = await getAccounts();
    final categoryMap = {for (final c in categories) c.id!: c};
    final accountMap = {for (final a in accounts) a.id!: a};

    final result = <TransactionDetail>[];
    for (final row in txRows) {
      final tx = LedgerTransaction.fromMap(row);
      final category = categoryMap[tx.categoryId];
      final account = accountMap[tx.accountId];
      if (category != null && account != null) {
        result.add(
          TransactionDetail(
            transaction: tx,
            category: category,
            account: account,
          ),
        );
      }
    }
    return result;
  }

  @override
  Future<List<String>> getFrequentPayees({int limit = 12}) async {
    final db = await _db;
    final rows = await db.rawQuery('''
      SELECT payee, COUNT(*) AS cnt, MAX(occurred_at) AS last_used
      FROM transactions
      WHERE payee != ''
      GROUP BY payee
      ORDER BY cnt DESC, last_used DESC
      LIMIT ?
    ''', [limit]);
    return rows.map((r) => r['payee'] as String).toList();
  }

  @override
  Future<List<LedgerBudget>> getBudgetsForMonth(int year, int month) async {
    final db = await _db;
    final ym = MoneyFormat.yearMonthKey(year, month);
    final rows = await db.query(
      'budgets',
      where: 'year_month = ?',
      whereArgs: [ym],
    );
    return rows.map(LedgerBudget.fromMap).toList();
  }

  @override
  Future<List<LedgerBudget>> getAllBudgets() async {
    final db = await _db;
    final rows = await db.query('budgets', orderBy: 'year_month DESC, category_id ASC');
    return rows.map(LedgerBudget.fromMap).toList();
  }

  @override
  Future<void> setBudget({
    required int year,
    required int month,
    int categoryId = 0,
    required int amountCents,
  }) async {
    final db = await _db;
    final ym = MoneyFormat.yearMonthKey(year, month);
    if (amountCents <= 0) {
      await db.delete(
        'budgets',
        where: 'year_month = ? AND category_id = ?',
        whereArgs: [ym, categoryId],
      );
      return;
    }
    await db.insert(
      'budgets',
      LedgerBudget(
        yearMonth: ym,
        categoryId: categoryId,
        amountCents: amountCents,
      ).toMap(),
      conflictAlgorithm: ConflictAlgorithm.replace,
    );
  }

  @override
  Future<MonthlySummary> getMonthlySummary(
    int year,
    int month, {
    DateTime? nowOverride,
  }) async {
    final details = await queryTransactions(
      TransactionFilter(year: year, month: month),
    );
    final budgets = await getBudgetsForMonth(year, month);
    return LedgerAnalytics.computeMonthlySummary(
      year: year,
      month: month,
      details: details,
      budgets: budgets,
      nowOverride: nowOverride,
    );
  }

  @override
  Future<List<PayeeRule>> getPayeeRules() async {
    final db = await _db;
    final rows = await db.query(
      'payee_rules',
      orderBy: 'created_at DESC, id DESC',
    );
    return rows.map(PayeeRule.fromMap).toList();
  }

  @override
  Future<int> upsertPayeeRule(PayeeRule rule) async {
    final keyword = rule.payeeKeyword.trim();
    if (keyword.isEmpty) {
      throw ArgumentError('收款方关键词不能为空');
    }
    final db = await _db;
    return db.insert(
      'payee_rules',
      rule.copyWith(payeeKeyword: keyword).toMap(),
      conflictAlgorithm: ConflictAlgorithm.replace,
    );
  }

  @override
  Future<void> deletePayeeRule(int id) async {
    final db = await _db;
    await db.delete('payee_rules', where: 'id = ?', whereArgs: [id]);
  }

  @override
  Future<Set<String>> getExistingExternalIds() async {
    final db = await _db;
    final rows = await db.query(
      'transactions',
      columns: ['external_id'],
      where: 'external_id IS NOT NULL',
    );
    return rows
        .map((r) => r['external_id'] as String?)
        .whereType<String>()
        .toSet();
  }

  @override
  Future<int> addTransactionsBatch(List<LedgerTransaction> transactions) async {
    if (transactions.isEmpty) return 0;
    final db = await _db;
    var inserted = 0;
    await db.transaction((txn) async {
      for (final tx in transactions) {
        if (tx.amountCents <= 0) continue;
        final rowId = await txn.insert(
          'transactions',
          tx.toMap(),
          conflictAlgorithm: ConflictAlgorithm.ignore,
        );
        if (rowId > 0) inserted++;
      }
    });
    return inserted;
  }

  @override
  Future<void> replaceAllData({
    required List<LedgerCategory> categories,
    required List<LedgerAccount> accounts,
    required List<LedgerTransaction> transactions,
    required List<LedgerBudget> budgets,
    List<PayeeRule> payeeRules = const [],
  }) async {
    await _restore(
      categories: categories,
      accounts: accounts,
      transactions: transactions,
      budgets: budgets,
      payeeRules: payeeRules,
    );
  }

  Future<bool> _restore({
    required List<LedgerCategory> categories,
    required List<LedgerAccount> accounts,
    required List<LedgerTransaction> transactions,
    required List<LedgerBudget> budgets,
    required List<PayeeRule> payeeRules,
    _SqlRevision? expected,
  }) async {
    if (categories.isEmpty || accounts.isEmpty) {
      throw ArgumentError('备份数据缺少必要分类或账户');
    }
    final db = await _db;
    return db.transaction((txn) async {
      // 获取写锁后再校验。复查和替换之间不能插入另一笔后台写入。
      if (expected != null && expected != await _revision(db, txn)) {
        return false;
      }
      await txn.delete('transactions');
      await txn.delete('budgets');
      await txn.delete('payee_rules');
      await txn.delete('categories');
      await txn.delete('accounts');

      for (final c in categories) {
        await txn.insert('categories', c.toMap());
      }
      for (final a in accounts) {
        await txn.insert('accounts', a.toMap());
      }
      for (final b in budgets) {
        await txn.insert('budgets', b.toMap());
      }
      for (final r in payeeRules) {
        await txn.insert('payee_rules', r.toMap());
      }
      for (final t in transactions) {
        await txn.insert('transactions', t.toMap());
      }
      return true;
    });
  }
}

/// 纯内存仓储实现（零 FFI/网络依赖，用于高速单元测试与 Widget 测试）
class InMemoryLedgerRepository implements ILedgerRepository {
  InMemoryLedgerRepository() {
    var catId = 1;
    for (final c in DefaultSeed.expenseCategories) {
      _categories.add(c.copyWith(id: catId++));
    }
    for (final c in DefaultSeed.incomeCategories) {
      _categories.add(c.copyWith(id: catId++));
    }
    _nextCategoryId = catId;

    var accId = 1;
    for (final a in DefaultSeed.accounts) {
      _accounts.add(a.copyWith(id: accId++));
    }
    _nextAccountId = accId;
  }

  final List<LedgerCategory> _categories = [];
  final List<LedgerAccount> _accounts = [];
  final List<LedgerTransaction> _transactions = [];
  final List<LedgerBudget> _budgets = [];
  final List<PayeeRule> _payeeRules = [];
  int _nextCategoryId = 1;
  int _nextAccountId = 1;
  int _nextTxId = 1;
  int _nextBudgetId = 1;
  int _nextRuleId = 1;

  @override
  Future<List<LedgerCategory>> getCategories({TransactionType? type}) async {
    final list = type == null
        ? List<LedgerCategory>.from(_categories)
        : _categories.where((c) => c.type == type).toList();
    list.sort((a, b) {
      final orderCmp = a.sortOrder.compareTo(b.sortOrder);
      return orderCmp != 0 ? orderCmp : (a.id ?? 0).compareTo(b.id ?? 0);
    });
    return list;
  }

  @override
  Future<int> addCategory(LedgerCategory category) async {
    final id = _nextCategoryId++;
    _categories.add(category.copyWith(id: id));
    return id;
  }

  @override
  Future<void> updateCategory(LedgerCategory category) async {
    final idx = _categories.indexWhere((c) => c.id == category.id);
    if (idx != -1) _categories[idx] = category;
  }

  @override
  Future<void> deleteCategory(int categoryId) async {
    final targetIdx = _categories.indexWhere((c) => c.id == categoryId);
    if (targetIdx == -1) return;
    final target = _categories[targetIdx];
    final siblings =
        _categories.where((c) => c.type == target.type && c.id != categoryId).toList();
    if (siblings.isEmpty) {
      throw StateError('每种收支类型至少需要保留一个分类');
    }
    final fallback = siblings.firstWhere(
      (c) => c.name == '其他',
      orElse: () => siblings.first,
    );
    for (var i = 0; i < _transactions.length; i++) {
      if (_transactions[i].categoryId == categoryId) {
        _transactions[i] = _transactions[i].copyWith(categoryId: fallback.id!);
      }
    }
    _budgets.removeWhere((b) => b.categoryId == categoryId);
    _payeeRules.removeWhere((r) => r.categoryId == categoryId);
    _categories.removeAt(targetIdx);
  }

  @override
  Future<List<LedgerAccount>> getAccounts() async {
    final list = List<LedgerAccount>.from(_accounts);
    list.sort((a, b) {
      final orderCmp = a.sortOrder.compareTo(b.sortOrder);
      return orderCmp != 0 ? orderCmp : (a.id ?? 0).compareTo(b.id ?? 0);
    });
    return list;
  }

  @override
  Future<int> addAccount(LedgerAccount account) async {
    final id = _nextAccountId++;
    _accounts.add(account.copyWith(id: id));
    return id;
  }

  @override
  Future<void> updateAccount(LedgerAccount account) async {
    final idx = _accounts.indexWhere((a) => a.id == account.id);
    if (idx != -1) _accounts[idx] = account;
  }

  @override
  Future<void> deleteAccount(int accountId) async {
    final others = _accounts.where((a) => a.id != accountId).toList();
    if (others.isEmpty) {
      throw StateError('至少需要保留一个账户');
    }
    final fallbackId = others.first.id!;
    for (var i = 0; i < _transactions.length; i++) {
      if (_transactions[i].accountId == accountId) {
        _transactions[i] = _transactions[i].copyWith(accountId: fallbackId);
      }
    }
    _accounts.removeWhere((a) => a.id == accountId);
  }

  @override
  Future<List<AccountOverview>> getAccountOverviews() async {
    final accounts = await getAccounts();
    return accounts.map((acc) {
      final txs = _transactions.where((t) => t.accountId == acc.id).toList();
      final expense = txs
          .where((t) => t.type == TransactionType.expense)
          .fold<int>(0, (sum, t) => sum + t.amountCents);
      final income = txs
          .where((t) => t.type == TransactionType.income)
          .fold<int>(0, (sum, t) => sum + t.amountCents);
      return AccountOverview(
        account: acc,
        expenseCents: expense,
        incomeCents: income,
        transactionCount: txs.length,
      );
    }).toList();
  }

  @override
  Future<int> addTransaction(LedgerTransaction tx) async {
    if (tx.amountCents <= 0) {
      throw ArgumentError('记账金额必须大于 0');
    }
    final id = _nextTxId++;
    _transactions.add(tx.copyWith(id: id, payee: tx.payee.trim(), note: tx.note.trim()));
    return id;
  }

  @override
  Future<void> updateTransaction(LedgerTransaction tx) async {
    final idx = _transactions.indexWhere((t) => t.id == tx.id);
    if (idx != -1) {
      _transactions[idx] = tx.copyWith(
        payee: tx.payee.trim(),
        note: tx.note.trim(),
        updatedAt: DateTime.now(),
      );
    }
  }

  @override
  Future<void> deleteTransaction(int id) async {
    _transactions.removeWhere((t) => t.id == id);
  }

  @override
  Future<List<TransactionDetail>> queryTransactions([
    TransactionFilter filter = const TransactionFilter(),
  ]) async {
    final catMap = {for (final c in _categories) c.id!: c};
    final accMap = {for (final a in _accounts) a.id!: a};

    final filtered = _transactions.where((tx) {
      if (filter.year != null && filter.month != null) {
        if (tx.occurredAt.year != filter.year ||
            tx.occurredAt.month != filter.month) {
          return false;
        }
      }
      if (filter.type != null && tx.type != filter.type) return false;
      if (filter.categoryId != null && tx.categoryId != filter.categoryId) {
        return false;
      }
      if (filter.accountId != null && tx.accountId != filter.accountId) {
        return false;
      }
      if (filter.exactPayee != null && tx.payee != filter.exactPayee) {
        return false;
      }
      if (filter.keyword != null && filter.keyword!.trim().isNotEmpty) {
        final kw = filter.keyword!.trim().toLowerCase();
        if (!tx.payee.toLowerCase().contains(kw) &&
            !tx.note.toLowerCase().contains(kw)) {
          return false;
        }
      }
      return true;
    }).toList()
      ..sort((a, b) {
        final timeCmp = b.occurredAt.compareTo(a.occurredAt);
        return timeCmp != 0 ? timeCmp : (b.id ?? 0).compareTo(a.id ?? 0);
      });

    return [
      for (final tx in filtered)
        if (catMap[tx.categoryId] != null && accMap[tx.accountId] != null)
          TransactionDetail(
            transaction: tx,
            category: catMap[tx.categoryId]!,
            account: accMap[tx.accountId]!,
          ),
    ];
  }

  @override
  Future<List<String>> getFrequentPayees({int limit = 12}) async {
    final counts = <String, int>{};
    final lastUsed = <String, DateTime>{};
    for (final tx in _transactions) {
      final p = tx.payee.trim();
      if (p.isEmpty) continue;
      counts[p] = (counts[p] ?? 0) + 1;
      final prev = lastUsed[p];
      if (prev == null || tx.occurredAt.isAfter(prev)) {
        lastUsed[p] = tx.occurredAt;
      }
    }
    final list = counts.keys.toList()
      ..sort((a, b) {
        final cntCmp = counts[b]!.compareTo(counts[a]!);
        if (cntCmp != 0) return cntCmp;
        return lastUsed[b]!.compareTo(lastUsed[a]!);
      });
    return list.take(limit).toList();
  }

  @override
  Future<List<LedgerBudget>> getBudgetsForMonth(int year, int month) async {
    final ym = MoneyFormat.yearMonthKey(year, month);
    return _budgets.where((b) => b.yearMonth == ym).toList();
  }

  @override
  Future<List<LedgerBudget>> getAllBudgets() async => List.of(_budgets);

  @override
  Future<void> setBudget({
    required int year,
    required int month,
    int categoryId = 0,
    required int amountCents,
  }) async {
    final ym = MoneyFormat.yearMonthKey(year, month);
    _budgets.removeWhere(
      (b) => b.yearMonth == ym && b.categoryId == categoryId,
    );
    if (amountCents > 0) {
      _budgets.add(
        LedgerBudget(
          id: _nextBudgetId++,
          yearMonth: ym,
          categoryId: categoryId,
          amountCents: amountCents,
        ),
      );
    }
  }

  @override
  Future<MonthlySummary> getMonthlySummary(
    int year,
    int month, {
    DateTime? nowOverride,
  }) async {
    final details = await queryTransactions(
      TransactionFilter(year: year, month: month),
    );
    final budgets = await getBudgetsForMonth(year, month);
    return LedgerAnalytics.computeMonthlySummary(
      year: year,
      month: month,
      details: details,
      budgets: budgets,
      nowOverride: nowOverride,
    );
  }

  @override
  Future<List<PayeeRule>> getPayeeRules() async {
    final list = List<PayeeRule>.from(_payeeRules);
    list.sort((a, b) {
      final tA = a.createdAt ?? DateTime.fromMillisecondsSinceEpoch(0);
      final tB = b.createdAt ?? DateTime.fromMillisecondsSinceEpoch(0);
      return tB.compareTo(tA);
    });
    return list;
  }

  @override
  Future<int> upsertPayeeRule(PayeeRule rule) async {
    final keyword = rule.payeeKeyword.trim();
    if (keyword.isEmpty) {
      throw ArgumentError('收款方关键词不能为空');
    }
    _payeeRules.removeWhere((r) => r.payeeKeyword == keyword);
    final id = _nextRuleId++;
    _payeeRules.add(
      rule.copyWith(
        id: id,
        payeeKeyword: keyword,
        createdAt: rule.createdAt ?? DateTime.now(),
      ),
    );
    return id;
  }

  @override
  Future<void> deletePayeeRule(int id) async {
    _payeeRules.removeWhere((r) => r.id == id);
  }

  @override
  Future<Set<String>> getExistingExternalIds() async {
    return _transactions
        .map((t) => t.externalId)
        .whereType<String>()
        .toSet();
  }

  @override
  Future<int> addTransactionsBatch(List<LedgerTransaction> transactions) async {
    final existing = await getExistingExternalIds();
    var inserted = 0;
    for (final tx in transactions) {
      if (tx.amountCents <= 0) continue;
      if (tx.externalId != null && existing.contains(tx.externalId)) {
        continue;
      }
      await addTransaction(tx);
      if (tx.externalId != null) {
        existing.add(tx.externalId!);
      }
      inserted++;
    }
    return inserted;
  }

  @override
  Future<void> replaceAllData({
    required List<LedgerCategory> categories,
    required List<LedgerAccount> accounts,
    required List<LedgerTransaction> transactions,
    required List<LedgerBudget> budgets,
    List<PayeeRule> payeeRules = const [],
  }) async {
    if (categories.isEmpty || accounts.isEmpty) {
      throw ArgumentError('备份数据缺少必要分类或账户');
    }
    _categories
      ..clear()
      ..addAll(categories);
    _accounts
      ..clear()
      ..addAll(accounts);
    _transactions
      ..clear()
      ..addAll(transactions);
    _budgets
      ..clear()
      ..addAll(budgets);
    _payeeRules
      ..clear()
      ..addAll(payeeRules);

    // 与 SQLite 自增主键一致，恢复到另一份账本后不能重用已有编号。
    int next(int current, Iterable<int?> ids) => ids.fold<int>(
      current,
      (value, id) => id != null && id >= value ? id + 1 : value,
    );
    _nextCategoryId = next(_nextCategoryId, categories.map((c) => c.id));
    _nextAccountId = next(_nextAccountId, accounts.map((a) => a.id));
    _nextTxId = next(_nextTxId, transactions.map((t) => t.id));
    _nextBudgetId = next(_nextBudgetId, budgets.map((b) => b.id));
    _nextRuleId = next(_nextRuleId, payeeRules.map((r) => r.id));
  }
}
