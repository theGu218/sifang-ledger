import 'package:path/path.dart' as p;
import 'package:sifang_ledger/data/default_seed.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sqflite/sqflite.dart';

/// 本地 SQLite 数据库管理类（纯本地存储，绝不上传云端）
class AppDatabase {
  AppDatabase({
    DatabaseFactory? factory,
    this.customPath,
  }) : _factory = factory ?? databaseFactory;

  static const int currentVersion = 1;
  static const String defaultDbFileName = 'sifang_ledger.db';

  final DatabaseFactory _factory;
  final String? customPath;
  Database? _db;

  /// 获取已打开的数据库实例（首次打开会自动建表并写入默认分类与账户）
  Future<Database> get database async {
    if (_db != null && _db!.isOpen) {
      return _db!;
    }
    final dbPath = customPath ?? p.join(await _factory.getDatabasesPath(), defaultDbFileName);
    _db = await _factory.openDatabase(
      dbPath,
      options: OpenDatabaseOptions(
        version: currentVersion,
        onConfigure: (db) async {
          await db.execute('PRAGMA foreign_keys = ON');
        },
        onCreate: _onCreate,
      ),
    );
    // 将实际数据库绝对路径同步给 Android 原生自动记账引擎，确保悬浮窗直写同一个库
    await AutoCaptureBridge.syncDatabasePath(dbPath);
    return _db!;
  }

  Future<void> _onCreate(Database db, int version) async {
    await db.execute('''
      CREATE TABLE categories (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        type TEXT NOT NULL,
        icon_name TEXT NOT NULL,
        color_value INTEGER NOT NULL,
        sort_order INTEGER NOT NULL DEFAULT 0,
        is_default INTEGER NOT NULL DEFAULT 0
      )
    ''');

    await db.execute('''
      CREATE TABLE accounts (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL,
        icon_name TEXT NOT NULL,
        color_value INTEGER NOT NULL,
        initial_balance_cents INTEGER NOT NULL DEFAULT 0,
        sort_order INTEGER NOT NULL DEFAULT 0,
        is_default INTEGER NOT NULL DEFAULT 0
      )
    ''');

    await db.execute('''
      CREATE TABLE transactions (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        type TEXT NOT NULL,
        amount_cents INTEGER NOT NULL,
        category_id INTEGER NOT NULL,
        account_id INTEGER NOT NULL,
        payee TEXT NOT NULL DEFAULT '',
        note TEXT NOT NULL DEFAULT '',
        occurred_at INTEGER NOT NULL,
        source TEXT NOT NULL DEFAULT 'manual',
        external_id TEXT,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL,
        FOREIGN KEY (category_id) REFERENCES categories(id),
        FOREIGN KEY (account_id) REFERENCES accounts(id)
      )
    ''');

    await db.execute(
      'CREATE INDEX idx_transactions_occurred_at ON transactions(occurred_at DESC)',
    );
    await db.execute(
      'CREATE INDEX idx_transactions_category_id ON transactions(category_id)',
    );
    await db.execute(
      'CREATE INDEX idx_transactions_payee ON transactions(payee)',
    );
    await db.execute(
      'CREATE UNIQUE INDEX idx_transactions_external_id ON transactions(external_id) WHERE external_id IS NOT NULL',
    );

    await db.execute('''
      CREATE TABLE budgets (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        year_month TEXT NOT NULL,
        category_id INTEGER NOT NULL DEFAULT 0,
        amount_cents INTEGER NOT NULL,
        updated_at INTEGER NOT NULL,
        UNIQUE(year_month, category_id)
      )
    ''');

    // 为阶段 2“私人记忆本”预留的收款方归类规则表
    await db.execute('''
      CREATE TABLE payee_rules (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        payee_keyword TEXT NOT NULL UNIQUE,
        category_id INTEGER NOT NULL,
        default_note TEXT NOT NULL DEFAULT '',
        created_at INTEGER NOT NULL,
        FOREIGN KEY (category_id) REFERENCES categories(id)
      )
    ''');

    // 写入默认分类与账户
    final batch = db.batch();
    for (final cat in DefaultSeed.expenseCategories) {
      batch.insert('categories', cat.toMap());
    }
    for (final cat in DefaultSeed.incomeCategories) {
      batch.insert('categories', cat.toMap());
    }
    for (final acc in DefaultSeed.accounts) {
      batch.insert('accounts', acc.toMap());
    }
    await batch.commit(noResult: true);
  }

  Future<void> close() async {
    if (_db != null && _db!.isOpen) {
      await _db!.close();
    }
    _db = null;
  }
}
