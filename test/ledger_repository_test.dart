import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';

void main() {
  late InMemoryLedgerRepository repo;

  setUp(() {
    repo = InMemoryLedgerRepository();
  });

  test('金额格式化与解析保持分精度无浮点误差', () {
    expect(MoneyFormat.parsePositiveYuanToCents('15'), 1500);
    expect(MoneyFormat.parsePositiveYuanToCents('15.5'), 1550);
    expect(MoneyFormat.parsePositiveYuanToCents('15.05'), 1505);
    expect(MoneyFormat.parsePositiveYuanToCents('0'), isNull);
    expect(MoneyFormat.parsePositiveYuanToCents('-10'), isNull);
    expect(MoneyFormat.parsePositiveYuanToCents('12.345'), isNull);
    expect(MoneyFormat.formatCurrency(1550), '¥15.50');
    expect(MoneyFormat.formatCurrency(-305), '-¥3.05');
  });

  test('数据模型 SQLite Map 序列化与反序列化保持一致', () {
    final now = DateTime(2026, 12, 21, 12, 30);
    final tx = LedgerTransaction(
      id: 7,
      type: TransactionType.expense,
      amountCents: 1580,
      categoryId: 1,
      accountId: 2,
      payee: '二食堂麻辣烫',
      note: '加鸡蛋',
      occurredAt: now,
      source: TransactionSource.manual,
      externalId: 'ALI_20261221_001',
    );
    final restored = LedgerTransaction.fromMap(tx.toMap());
    expect(restored.id, 7);
    expect(restored.type, TransactionType.expense);
    expect(restored.amountCents, 1580);
    expect(restored.payee, '二食堂麻辣烫');
    expect(restored.note, '加鸡蛋');
    expect(restored.externalId, 'ALI_20261221_001');
    expect(restored.occurredAt, now);
  });

  test('默认种子数据包含 9 个支出分类、5 个收入分类与 5 个账户', () async {
    final expenseCats = await repo.getCategories(type: TransactionType.expense);
    final incomeCats = await repo.getCategories(type: TransactionType.income);
    final accounts = await repo.getAccounts();

    expect(expenseCats.length, 9);
    expect(expenseCats.first.name, '餐饮');
    expect(incomeCats.length, 5);
    expect(accounts.map((a) => a.name).toList(), ['微信', '支付宝', '银行卡', '校园卡', '现金']);
  });

  test('月度归纳正确统计总收支、分类排行、收款方排行与预算预警', () async {
    final expenseCats = await repo.getCategories(type: TransactionType.expense);
    final incomeCats = await repo.getCategories(type: TransactionType.income);
    final accounts = await repo.getAccounts();

    final foodCat = expenseCats.firstWhere((c) => c.name == '餐饮');
    final drinkCat = expenseCats.firstWhere((c) => c.name == '零食饮品');
    final livingCat = incomeCats.firstWhere((c) => c.name == '生活费');
    final alipay = accounts.firstWhere((a) => a.name == '支付宝');
    final wechat = accounts.firstWhere((a) => a.name == '微信');

    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1500,
        categoryId: foodCat.id!,
        accountId: alipay.id!,
        payee: '二食堂麻辣烫',
        note: '午饭',
        occurredAt: DateTime(2026, 12, 10, 12, 10),
      ),
    );
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2200,
        categoryId: foodCat.id!,
        accountId: wechat.id!,
        payee: '二食堂麻辣烫',
        note: '晚饭加肉',
        occurredAt: DateTime(2026, 12, 12, 18, 20),
      ),
    );
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1800,
        categoryId: drinkCat.id!,
        accountId: wechat.id!,
        payee: '瑞幸咖啡',
        note: '生椰拿铁',
        occurredAt: DateTime(2026, 12, 12, 14, 0),
      ),
    );
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.income,
        amountCents: 150000,
        categoryId: livingCat.id!,
        accountId: alipay.id!,
        payee: '家里转账',
        occurredAt: DateTime(2026, 12, 1, 9, 0),
      ),
    );
    // 另一月份的数据不应混入 12 月
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 9900,
        categoryId: foodCat.id!,
        accountId: alipay.id!,
        payee: '上月餐厅',
        occurredAt: DateTime(2026, 11, 20, 12, 0),
      ),
    );

    await repo.setBudget(year: 2026, month: 12, amountCents: 5000);
    await repo.setBudget(
      year: 2026,
      month: 12,
      categoryId: foodCat.id!,
      amountCents: 3000,
    );

    final summary = await repo.getMonthlySummary(
      2026,
      12,
      nowOverride: DateTime(2026, 12, 20),
    );

    expect(summary.totalExpenseCents, 5500);
    expect(summary.totalIncomeCents, 150000);
    expect(summary.balanceCents, 144500);
    expect(summary.expenseCount, 3);
    expect(summary.isOverBudget, isTrue);
    expect(summary.dailyAverageExpenseCents, 275);

    expect(summary.categorySummaries.length, 2);
    expect(summary.categorySummaries[0].category.name, '餐饮');
    expect(summary.categorySummaries[0].totalCents, 3700);
    expect(summary.categorySummaries[0].count, 2);
    expect(summary.categorySummaries[0].isOverBudget, isTrue);
    expect(summary.categorySummaries[1].category.name, '零食饮品');
    expect(summary.categorySummaries[1].totalCents, 1800);

    expect(summary.payeeSummaries.length, 2);
    expect(summary.payeeSummaries[0].payeeName, '二食堂麻辣烫');
    expect(summary.payeeSummaries[0].totalCents, 3700);
    expect(summary.payeeSummaries[0].count, 2);
    expect(summary.payeeSummaries[0].topCategoryName, '餐饮');
    expect(summary.payeeSummaries[1].payeeName, '瑞幸咖啡');
    expect(summary.payeeSummaries[1].totalCents, 1800);

    final day12 = summary.dailyExpenses.firstWhere((d) => d.day == 12);
    expect(day12.expenseCents, 4000);

    final malaList = await repo.queryTransactions(
      const TransactionFilter(year: 2026, month: 12, exactPayee: '二食堂麻辣烫'),
    );
    expect(malaList.length, 2);

    final searchList = await repo.queryTransactions(
      const TransactionFilter(year: 2026, month: 12, keyword: '拿铁'),
    );
    expect(searchList.length, 1);
    expect(searchList.first.transaction.payee, '瑞幸咖啡');
  });

  test('删除分类和账户时自动安全迁移已有账单不丢数据', () async {
    final expenseCats = await repo.getCategories(type: TransactionType.expense);
    final accounts = await repo.getAccounts();
    final drinkCat = expenseCats.firstWhere((c) => c.name == '零食饮品');
    final cashAcc = accounts.firstWhere((a) => a.name == '现金');

    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1200,
        categoryId: drinkCat.id!,
        accountId: cashAcc.id!,
        payee: '蜜雪冰城',
        occurredAt: DateTime(2026, 12, 15),
      ),
    );

    await repo.deleteCategory(drinkCat.id!);
    await repo.deleteAccount(cashAcc.id!);

    final list = await repo.queryTransactions();
    expect(list.length, 1);
    expect(list.first.category.name, '其他');
    expect(list.first.account.name, isNot('现金'));
  });
}
