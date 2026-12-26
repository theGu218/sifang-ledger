import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:path/path.dart' as p;
import 'package:sifang_ledger/data/app_database.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/export_backup_service.dart';
import 'package:sifang_ledger/services/src/validated_backup.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  late AppDatabase db;
  late LedgerRepository repo;
  late ValidatedBackup empty;
  late Database other;

  setUp(() async {
    final dir = await Directory.systemTemp.createTemp('sifang-restore-');
    final path = p.join(dir.path, 'isolated.db');
    db = AppDatabase(factory: databaseFactoryFfi, customPath: path);
    repo = LedgerRepository(db);
    empty = ValidatedBackup.parse(
      await ExportBackupService.buildBackupJson(repo),
    );
    other = await databaseFactoryFfi.openDatabase(
      path,
      options: OpenDatabaseOptions(singleInstance: false),
    );
    addTearDown(() async {
      await other.close();
      await db.close();
      await databaseFactoryFfi.deleteDatabase(path);
      await dir.delete();
    });
  });

  test('合法备份往返逐表保留时间、单号、备注、预算和规则，正常编辑仍更新时间', () async {
    const originalTime = 1720000000000;
    await other.insert('transactions', {
      'type': 'expense',
      'amount_cents': 2000,
      'category_id': 1,
      'account_id': 1,
      'payee': '食堂',
      'note': '保留备注',
      'occurred_at': originalTime - 20,
      'source': 'import',
      'external_id': 'wx:00001',
      'created_at': originalTime - 10,
      'updated_at': originalTime,
    });
    await other.insert('budgets', {
      'year_month': '2026-03',
      'category_id': 0,
      'amount_cents': 30000,
      'updated_at': originalTime,
    });
    await other.insert('payee_rules', {
      'payee_keyword': '食堂',
      'category_id': 1,
      'default_note': '工作餐',
      'created_at': originalTime,
    });
    Future<Map<String, Object>> snapshot() async => {
      for (final table in [
        'transactions',
        'budgets',
        'payee_rules',
        'accounts',
        'categories',
      ])
        table: await other.query(table, orderBy: 'id'),
    };

    final original = await snapshot();
    final file = await ExportBackupService.buildBackupJson(repo);
    await ExportBackupService.restoreFromBackupJson(repo, '\uFEFF$file');
    expect(await snapshot(), original);
    final tx = (await repo.queryTransactions()).single.transaction;
    await repo.updateTransaction(tx.copyWith(note: '新备注'));
    final edited = (await other.query('transactions')).single;
    expect(edited['updated_at'] as int, greaterThan(originalTime));
    expect(edited['created_at'], originalTime - 10);
  });

  test('同一连接只改备注时，仍拒绝按旧预览恢复', () async {
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2000,
        categoryId: (await repo.getCategories(type: TransactionType.expense))
            .first
            .id!,
        accountId: (await repo.getAccounts()).first.id!,
        occurredAt: DateTime(2026, 3, 8),
      ),
    );
    final preview = await LedgerRestorePoint.capture(repo);
    final tx = (await repo.queryTransactions()).single.transaction;
    await repo.updateTransaction(tx.copyWith(note: '手改'));
    expect(await empty.restoreInto(repo, preview: preview), isFalse);
    expect((await repo.queryTransactions()).single.transaction.note, '手改');
  });

  test('另一条 SQLite 连接提交后，旧确认不能覆盖后台写入', () async {
    final preview = await LedgerRestorePoint.capture(repo);
    await other.rawInsert(
      'INSERT INTO transactions(type, amount_cents, category_id, account_id, '
      'occurred_at, source, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
      ['expense', 2000, 1, 1, 1, 'auto', 1, 1],
    );
    expect(await empty.restoreInto(repo, preview: preview), isFalse);
    expect(
      (await repo.queryTransactions()).single.transaction.amountCents,
      2000,
    );
  });

  test('替换到最后一张表才失败时，回滚整个操作并保留原账', () async {
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2000,
        categoryId: 1,
        accountId: 1,
        occurredAt: DateTime(2026, 3, 8),
      ),
    );
    final file = await ExportBackupService.buildBackupJson(repo);
    await repo.setBudget(year: 2026, month: 3, amountCents: 50000);
    await repo.upsertPayeeRule(
      const PayeeRule(payeeKeyword: '食堂', categoryId: 1, defaultNote: '保留'),
    );
    await other.execute('''
      CREATE TRIGGER reject_restore BEFORE INSERT ON transactions
      BEGIN SELECT RAISE(ABORT, '模拟写入失败'); END
    ''');
    final preview = await LedgerRestorePoint.capture(repo);
    await expectLater(
      ValidatedBackup.parse(file).restoreInto(repo, preview: preview),
      throwsA(isA<DatabaseException>()),
    );
    expect((await repo.getAllBudgets()).single.amountCents, 50000);
    expect((await repo.getPayeeRules()).single.defaultNote, '保留');
    expect(
      (await repo.queryTransactions()).single.transaction.amountCents,
      2000,
    );
  });

  test('没有发生修改时，可以通过预览并提交一次替换', () async {
    await repo.setBudget(year: 2026, month: 3, amountCents: 50000);
    final preview = await LedgerRestorePoint.capture(repo);
    expect(await empty.restoreInto(repo, preview: preview), isTrue);
    expect(await repo.getAllBudgets(), isEmpty);
    expect(await empty.restoreInto(repo, preview: preview), isFalse);
  });
}
