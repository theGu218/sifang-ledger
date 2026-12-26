import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/export_backup_service.dart';

Future<InMemoryLedgerRepository> _ledgerWithIncome() async {
  final repo = InMemoryLedgerRepository();
  final category = (await repo.getCategories(type: TransactionType.income))
      .first;
  final account = (await repo.getAccounts()).first;
  await repo.addTransaction(
    LedgerTransaction(
      type: TransactionType.income,
      amountCents: 10000,
      categoryId: category.id!,
      accountId: account.id!,
      payee: '生活费',
      occurredAt: DateTime(2026, 3, 1),
    ),
  );
  await repo.upsertPayeeRule(
    PayeeRule(payeeKeyword: '生活费', categoryId: category.id!, defaultNote: '保留'),
  );
  await repo.setBudget(year: 2026, month: 3, amountCents: 80000);
  return repo;
}

void main() {
  test('损坏的收入类型不能把 100 元收入变成支出，也不能覆盖私人规则', () async {
    final repo = await _ledgerWithIncome();
    final data = jsonDecode(await ExportBackupService.buildBackupJson(repo));
    data['transactions'][0]['type'] = 'incomeX';
    data['payeeRules'] = [];
    await expectLater(
      ExportBackupService.restoreFromBackupJson(repo, jsonEncode(data)),
      throwsFormatException,
    );
    expect((await repo.getAccountOverviews()).first.currentBalanceCents, 10000);
    expect(
      (await repo.queryTransactions()).single.transaction.type,
      TransactionType.income,
    );
    expect((await repo.getPayeeRules()).single.defaultNote, '保留');
  });

  final corruptions = <String, void Function(Map<String, dynamic>)>{
    '无效版本': (d) => d['schemaVersion'] = 0,
    '分类方向未知': (d) => d['categories'][0]['type'] = 'wrong',
    '缺少分类顺序': (d) => d['categories'][0].remove('sort_order'),
    '缺少账户编号': (d) => d['accounts'][0].remove('id'),
    '账户编号重复': (d) => d['accounts'].add(d['accounts'][0]),
    '缺少期初余额': (d) => d['accounts'][0].remove('initial_balance_cents'),
    '交易行不是对象': (d) => d['transactions'][0] = 1,
    '收入关联支出分类': (d) => d['transactions'][0]['category_id'] = d['categories']
        .firstWhere((c) => c['type'] == 'expense')['id'],
    '未定义来源': (d) => d['transactions'][0]['source'] = 'other',
    '缺少单号字段': (d) => d['transactions'][0].remove('external_id'),
    '缺少商家': (d) => d['transactions'][0].remove('payee'),
    '缺少备注': (d) => d['transactions'][0].remove('note'),
    '缺少创建时间': (d) => d['transactions'][0].remove('created_at'),
    '缺少修改时间': (d) => d['transactions'][0]['updated_at'] = null,
    '金额非整数分': (d) => d['transactions'][0]['amount_cents'] = 1.5,
    '交易金额为零': (d) => d['transactions'][0]['amount_cents'] = 0,
    '流水重复': (d) => d['transactions'].add(d['transactions'][0]),
    '引用不存在的账户': (d) => d['transactions'][0]['account_id'] = 9999,
    '时间非法': (d) => d['transactions'][0]['occurred_at'] = 9000000000000000,
    '外部单号重复': (d) {
      final tx = d['transactions'][0] as Map<String, dynamic>;
      tx['external_id'] = 'wx:1';
      d['transactions'].add({...tx, 'id': 99});
    },
    '预算月份非法': (d) => d['budgets'][0]['year_month'] = '2026-13',
    '预算时间缺失': (d) => d['budgets'][0].remove('updated_at'),
    '预算金额为负数': (d) => d['budgets'][0]['amount_cents'] = -100,
    '预算引用错误': (d) => d['budgets'][0]['category_id'] = 9999,
    '预算重复': (d) => d['budgets'].add({...d['budgets'][0] as Map, 'id': 99}),
    '规则表损坏': (d) => d['payeeRules'] = null,
    '缺少规则时间': (d) => d['payeeRules'][0].remove('created_at'),
    '缺少规则备注': (d) => d['payeeRules'][0].remove('default_note'),
    '规则引用错误': (d) => d['payeeRules'][0]['category_id'] = 9999,
    '规则关键词为空': (d) => d['payeeRules'][0]['payee_keyword'] = ' ',
    '私人规则重复': (d) =>
        d['payeeRules'].add({...d['payeeRules'][0] as Map, 'id': 99}),
  };
  for (final entry in corruptions.entries) {
    test('拒绝损坏的备份并保留现账 · ${entry.key}', () async {
      final repo = await _ledgerWithIncome();
      final data = jsonDecode(
        await ExportBackupService.buildBackupJson(repo),
      ) as Map<String, dynamic>;
      data['transactions'][0]['amount_cents'] = 999;
      entry.value(data);
      await expectLater(
        ExportBackupService.restoreFromBackupJson(repo, jsonEncode(data)),
        throwsFormatException,
      );
      expect(
        (await repo.getAccountOverviews()).first.currentBalanceCents,
        10000,
      );
      expect((await repo.getPayeeRules()).single.defaultNote, '保留');
      expect((await repo.getAllBudgets()).single.amountCents, 80000);
    });
  }

  test('恢复后继续记账，新增记录不与原编号冲突，仍可再次备份和恢复', () async {
    final original = await _ledgerWithIncome();
    final restored = InMemoryLedgerRepository();
    await ExportBackupService.restoreFromBackupJson(
      restored,
      await ExportBackupService.buildBackupJson(original),
    );
    final tx = (await restored.queryTransactions()).single.transaction;
    final newId = await restored.addTransaction(tx.copyWith(amountCents: 600));
    expect(newId, isNot(tx.id));
    await restored.setBudget(year: 2026, month: 4, amountCents: 60000);
    await restored.upsertPayeeRule(
      PayeeRule(payeeKeyword: '工资', categoryId: tx.categoryId),
    );
    final copy = InMemoryLedgerRepository();
    await ExportBackupService.restoreFromBackupJson(
      copy,
      await ExportBackupService.buildBackupJson(restored),
    );
    expect((await copy.getAccountOverviews()).first.currentBalanceCents, 10600);
    expect(await copy.getPayeeRules(), hasLength(2));
    expect(await copy.getAllBudgets(), hasLength(2));
  });

  test('CSV 导出包含 UTF-8 BOM 并正确转义逗号、引号与公式字符', () async {
    final repo = InMemoryLedgerRepository();
    final foodCat = (await repo.getCategories(type: TransactionType.expense))
        .firstWhere((c) => c.name == '餐饮');
    final alipay = (await repo.getAccounts()).firstWhere(
      (a) => a.name == '支付宝',
    );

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
    final foodCat = (await sourceRepo.getCategories(
      type: TransactionType.expense,
    )).firstWhere((c) => c.name == '餐饮');
    final wechat = (await sourceRepo.getAccounts()).firstWhere(
      (a) => a.name == '微信',
    );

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
    final restoreResult = await ExportBackupService.restoreFromBackupJson(
      targetRepo,
      backupJson,
    );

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
    final foodCat = (await repo.getCategories(type: TransactionType.expense))
        .first;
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
