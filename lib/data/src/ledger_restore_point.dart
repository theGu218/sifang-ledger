part of '../ledger_repository.dart';

typedef _SqlRevision = (Database, int, int);

// 两次必须使用同一数据库的写连接。data_version 观察其他连接提交，
// total_changes() 观察当前连接写入。关闭重开后旧预览也会失效。
Future<_SqlRevision> _revision(Database db, Transaction txn) async {
  final external = await txn.rawQuery('PRAGMA data_version');
  final local = await txn.rawQuery('SELECT total_changes()');
  return (
    db,
    external.single.values.single as int,
    local.single.values.single as int,
  );
}

/// 只在恢复确认窗口存在期间有效，不在数据库中增加表或修改原账。
final class LedgerRestorePoint {
  LedgerRestorePoint._(this._repo, this._sql, this._rows);

  final ILedgerRepository _repo;
  final _SqlRevision? _sql;
  final List<Object>? _rows;

  static Future<LedgerRestorePoint> capture(ILedgerRepository repo) async {
    if (repo is LedgerRepository) {
      final db = await repo._db;
      final stamp = await db.transaction((txn) => _revision(db, txn));
      return LedgerRestorePoint._(repo, stamp, null);
    }
    if (repo is InMemoryLedgerRepository) {
      return LedgerRestorePoint._(repo, null, _snapshot(repo));
    }
    throw UnsupportedError('当前账本无法验证恢复期间的改动');
  }

  // 内存仓储的行对象不可变，更新会生成新对象。
  static List<Object> _snapshot(InMemoryLedgerRepository repo) => [
    ...repo._categories,
    ...repo._accounts,
    ...repo._transactions,
    ...repo._budgets,
    ...repo._payeeRules,
  ];

  Future<bool> replaceIfCurrent(
    ILedgerRepository repo, {
    required List<LedgerCategory> categories,
    required List<LedgerAccount> accounts,
    required List<LedgerTransaction> transactions,
    required List<LedgerBudget> budgets,
    required List<PayeeRule> payeeRules,
  }) async {
    if (!identical(_repo, repo)) return false;
    if (repo is LedgerRepository) {
      return repo._restore(
        categories: categories,
        accounts: accounts,
        transactions: transactions,
        budgets: budgets,
        payeeRules: payeeRules,
        expected: _sql!,
      );
    }
    if (repo is! InMemoryLedgerRepository ||
        !listEquals(_rows, _snapshot(repo))) {
      return false;
    }
    await repo.replaceAllData(
      categories: categories,
      accounts: accounts,
      transactions: transactions,
      budgets: budgets,
      payeeRules: payeeRules,
    );
    return true;
  }
}
