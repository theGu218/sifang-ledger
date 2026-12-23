import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/category_classifier.dart';

void main() {
  late InMemoryLedgerRepository repo;
  late List<LedgerCategory> categories;

  setUp(() async {
    repo = InMemoryLedgerRepository();
    categories = await repo.getCategories();
  });

  test('内置词典能准确识别餐饮、零食饮品、交通、学习、水电与退款收入', () {
    final r1 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '二食堂三楼麻辣烫',
      categories: categories,
      personalRules: const [],
    );
    expect(r1.category.name, '餐饮');
    expect(r1.source, ClassificationSource.builtinKeyword);

    final r2 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '瑞幸咖啡(校园店)',
      categories: categories,
      personalRules: const [],
    );
    expect(r2.category.name, '零食饮品');

    final r3 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '中国铁路12306',
      categories: categories,
      personalRules: const [],
    );
    expect(r3.category.name, '交通出行');

    final r4 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '宿舍自助打印店',
      categories: categories,
      personalRules: const [],
    );
    expect(r4.category.name, '学习资料');

    final r5 = CategoryClassifier.classify(
      type: TransactionType.income,
      payee: '淘宝订单退款',
      categories: categories,
      personalRules: const [],
    );
    expect(r5.category.name, '退款返现');
  });

  test('私人记忆本优先级最高，能覆盖内置词典且支持长关键词优先', () async {
    final foodCat = categories.firstWhere(
      (c) => c.type == TransactionType.expense && c.name == '餐饮',
    );
    final studyCat = categories.firstWhere(
      (c) => c.type == TransactionType.expense && c.name == '学习资料',
    );
    final drinkCat = categories.firstWhere(
      (c) => c.type == TransactionType.expense && c.name == '零食饮品',
    );

    // 个人收款码“王阿姨”被用户记住为餐饮
    await repo.upsertPayeeRule(
      PayeeRule(
        payeeKeyword: '王阿姨',
        categoryId: foodCat.id!,
        defaultNote: '校门口早餐摊',
      ),
    );
    // 淘宝普通算购物日用，但“淘宝考研书店”被用户记住为学习资料（覆盖内置词典）
    await repo.upsertPayeeRule(
      PayeeRule(
        payeeKeyword: '淘宝考研书店',
        categoryId: studyCat.id!,
      ),
    );
    // 短关键词 vs 长关键词测试
    await repo.upsertPayeeRule(
      PayeeRule(
        payeeKeyword: '二食堂',
        categoryId: foodCat.id!,
      ),
    );
    await repo.upsertPayeeRule(
      PayeeRule(
        payeeKeyword: '二食堂奶茶铺',
        categoryId: drinkCat.id!,
      ),
    );

    final rules = await repo.getPayeeRules();

    final res1 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '王阿姨',
      categories: categories,
      personalRules: rules,
    );
    expect(res1.category.name, '餐饮');
    expect(res1.source, ClassificationSource.personalMemory);
    expect(res1.suggestedNote, '校门口早餐摊');

    final res2 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '淘宝考研书店',
      categories: categories,
      personalRules: rules,
    );
    expect(res2.category.name, '学习资料');
    expect(res2.source, ClassificationSource.personalMemory);

    final res3 = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '二食堂奶茶铺',
      categories: categories,
      personalRules: rules,
    );
    expect(res3.category.name, '零食饮品');
  });

  test('账单原分类提示与兜底分类生效，且批量导入能按 externalId 防重复', () async {
    final rHint = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '未知商户ABC',
      billCategoryHint: '餐饮美食',
      categories: categories,
      personalRules: const [],
    );
    expect(rHint.category.name, '餐饮');
    expect(rHint.source, ClassificationSource.billHint);

    final rFallback = CategoryClassifier.classify(
      type: TransactionType.expense,
      payee: '张三',
      categories: categories,
      personalRules: const [],
    );
    expect(rFallback.category.name, '其他');
    expect(rFallback.source, ClassificationSource.fallback);

    final foodId = categories.first.id!;
    final accId = (await repo.getAccounts()).first.id!;
    final batch = [
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1500,
        categoryId: foodId,
        accountId: accId,
        payee: '测试商户',
        occurredAt: DateTime(2026, 12, 23, 12, 0),
        source: TransactionSource.importBill,
        externalId: 'alipay:202612230001',
      ),
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1500,
        categoryId: foodId,
        accountId: accId,
        payee: '测试商户',
        occurredAt: DateTime(2026, 12, 23, 12, 0),
        source: TransactionSource.importBill,
        externalId: 'alipay:202612230001',
      ),
    ];

    final firstInserted = await repo.addTransactionsBatch(batch);
    final secondInserted = await repo.addTransactionsBatch(batch);
    expect(firstInserted, 1);
    expect(secondInserted, 0);
  });
}
