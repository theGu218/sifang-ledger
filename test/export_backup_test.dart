import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/export_backup_service.dart';

void main() {
  test('CSV 导出包含 UTF-8 BOM 并正确转义逗号、引号与公式字符', () async {
    final repo = InMemoryLedgerRepository();
    final foodCat = (await repo.getCategories(type: TransactionType.expense))
        .firstWhere((c) => c.name == '餐饮');
    final alipay =
        (await repo.getAccounts()).firstWhere((a) => a.name == '支付宝');

    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1550,
        categoryId: foodCat.id!,
        accountId: alipay.id!,
        payee: '二食堂,麻辣烫"一楼"',
        note: '=SUM(A1:A2)',
        occurredAt: DateTime(2026, 12, 22, 12, 5),
      ),
    );

    final details = await repo.queryTransactions();
    final csv = ExportBackupService.buildCsv(details);

    expect(csv.startsWith('\uFEFF日期时间,收支类型,金额(元),分类,账户,收款方,备注,来源'), isTrue);
    expect(csv, contains('2026-12-22 12:05,支出,15.50,餐饮,支付宝'));
    expect(csv, contains('"二食堂,麻辣烫""一楼"""'));
    expect(csv, contains("'=SUM(A1:A2)"));
  });

  test('本地 JSON 备份与恢复能够完整无损还原账本数据', () async {
    final sourceRepo = InMemoryLedgerRepository();
    final foodCat = (await sourceRepo.getCategories(type: TransactionType.expense))
        .firstWhere((c) => c.name == '餐饮');
    final wechat =
        (await sourceRepo.getAccounts()).firstWhere((a) => a.name == '微信');

    await sourceRepo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2800,
        categoryId: foodCat.id!,
        accountId: wechat.id!,
        payee: '校园超市',
        note: '买日用品',
        occurredAt: DateTime(2026, 12, 22, 10, 0),
      ),
    );
    await sourceRepo.setBudget(year: 2026, month: 12, amountCents: 150000);

    final backupJson = await ExportBackupService.buildBackupJson(sourceRepo);

    // 恢复到一个全新的空目标仓库
    final targetRepo = InMemoryLedgerRepository();
    final restoreResult =
        await ExportBackupService.restoreFromBackupJson(targetRepo, backupJson);

    expect(restoreResult.transactionCount, 1);
    expect(restoreResult.budgetCount, 1);

    final restoredTxs = await targetRepo.queryTransactions();
    expect(restoredTxs.length, 1);
    expect(restoredTxs.first.transaction.payee, '校园超市');
    expect(restoredTxs.first.transaction.amountCents, 2800);

    final restoredBudgets = await targetRepo.getBudgetsForMonth(2026, 12);
    expect(restoredBudgets.first.amountCents, 150000);
  });

  test('恢复非法或非本软件 JSON 时报错且不破坏原账本', () async {
    final repo = InMemoryLedgerRepository();
    final foodCat = (await repo.getCategories(type: TransactionType.expense)).first;
    final acc = (await repo.getAccounts()).first;
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1000,
        categoryId: foodCat.id!,
        accountId: acc.id!,
        payee: '原记录',
        occurredAt: DateTime(2026, 12, 22),
      ),
    );

    await expectLater(
      ExportBackupService.restoreFromBackupJson(repo, '{"app":"other_app"}'),
      throwsFormatException,
    );

    final list = await repo.queryTransactions();
    expect(list.length, 1);
    expect(list.first.transaction.payee, '原记录');
  });
}
