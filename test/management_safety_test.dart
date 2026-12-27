import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/main.dart';
import 'package:sifang_ledger/models/ledger_models.dart';

void main() {
  testWidgets('编辑账户期初余额拒绝非法小数与负数，不静默归零原余额，留空可显式清零',
      (tester) async {
    final repo = InMemoryLedgerRepository();
    final accounts = await repo.getAccounts();
    final wechat = accounts.firstWhere((a) => a.name == '微信');
    await repo.updateAccount(wechat.copyWith(initialBalanceCents: 10000));

    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    await tester.tap(find.text('管理'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('多账户管理'));
    await tester.pumpAndSettle();

    // 打开第一个账户（微信）的编辑弹窗
    await tester.tap(find.byTooltip('编辑账户').first);
    await tester.pumpAndSettle();
    expect(find.text('编辑账户'), findsOneWidget);

    final balanceField = find.widgetWithText(TextField, '初始余额（元，选填）');

    // 1) 三位小数 12.345 -> 拒绝保存，原期初余额保持 100.00 元
    await tester.enterText(balanceField, '12.345');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(find.text('请输入非负金额，最多两位小数'), findsOneWidget);
    expect(find.text('编辑账户'), findsOneWidget);
    expect(
      (await repo.getAccounts()).firstWhere((a) => a.id == wechat.id).initialBalanceCents,
      10000,
    );

    // 2) 负数 -50 -> 拒绝保存，原期初余额不变
    await tester.enterText(balanceField, '-50');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(find.text('请输入非负金额，最多两位小数'), findsOneWidget);
    expect(
      (await repo.getAccounts()).firstWhere((a) => a.id == wechat.id).initialBalanceCents,
      10000,
    );

    // 3) 显式留空 -> 允许清零为 0
    await tester.enterText(balanceField, '');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(find.text('编辑账户'), findsNothing);
    expect(
      (await repo.getAccounts()).firstWhere((a) => a.id == wechat.id).initialBalanceCents,
      0,
    );
  });

  testWidgets('删除含期初余额与流水的账户前展示目标账户与余额影响，取消不变、确认后安全迁移',
      (tester) async {
    final repo = InMemoryLedgerRepository();
    final accounts = await repo.getAccounts();
    final wechat = accounts.firstWhere((a) => a.name == '微信');
    final alipay = accounts.firstWhere((a) => a.name == '支付宝');
    final food = (await repo.getCategories(type: TransactionType.expense)).first;

    await repo.updateAccount(alipay.copyWith(initialBalanceCents: 10000));
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2000,
        categoryId: food.id!,
        accountId: alipay.id!,
        payee: '测试餐饮',
        occurredAt: DateTime(2026, 12, 10),
      ),
    );

    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    await tester.tap(find.text('管理'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('多账户管理'));
    await tester.pumpAndSettle();

    // 删除第二个账户（支付宝）
    await tester.tap(find.byTooltip('删除账户').at(1));
    await tester.pumpAndSettle();

    expect(find.text('删除账户「支付宝」？'), findsOneWidget);
    expect(find.textContaining('「微信」'), findsOneWidget);
    expect(find.textContaining('待迁移账单：1 笔'), findsOneWidget);
    expect(find.textContaining('¥100.00'), findsOneWidget);

    // 点取消不删除
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect((await repo.getAccounts()).any((a) => a.id == alipay.id), isTrue);

    // 再次确认删除
    await tester.tap(find.byTooltip('删除账户').at(1));
    await tester.pumpAndSettle();
    await tester.tap(find.text('确认删除'));
    await tester.pumpAndSettle();

    expect((await repo.getAccounts()).any((a) => a.id == alipay.id), isFalse);
    final txs = await repo.queryTransactions();
    expect(txs.single.account.id, wechat.id);
  });

  testWidgets('删除分类前展示真实兜底分类（含其他改名场景）及将删预算与规则条数',
      (tester) async {
    final repo = InMemoryLedgerRepository();
    final expenses = await repo.getCategories(type: TransactionType.expense);
    final food = expenses.firstWhere((c) => c.name == '餐饮');
    final other = expenses.firstWhere((c) => c.name == '其他');
    // 将默认「其他」改名为「杂项」，且它 sortOrder=99 仍是最高兜底项
    await repo.updateCategory(other.copyWith(name: '杂项'));
    final acc = (await repo.getAccounts()).first;

    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1500,
        categoryId: food.id!,
        accountId: acc.id!,
        payee: '二食堂',
        occurredAt: DateTime(2026, 12, 10),
      ),
    );
    await repo.setBudget(
      year: 2026,
      month: 12,
      categoryId: food.id!,
      amountCents: 30000,
    );
    await repo.upsertPayeeRule(
      PayeeRule(payeeKeyword: '二食堂', categoryId: food.id!, defaultNote: '午饭'),
    );

    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    await tester.tap(find.text('管理'));
    await tester.pumpAndSettle();
    final catTile = find.text('收支分类管理');
    await tester.scrollUntilVisible(
      catTile,
      200,
      scrollable: find.byType(Scrollable).last,
    );
    await tester.pumpAndSettle();
    await tester.tap(catTile);
    await tester.pumpAndSettle();

    // 删除第一个支出分类（餐饮）
    await tester.tap(find.byTooltip('删除').first);
    await tester.pumpAndSettle();

    expect(find.text('删除分类「餐饮」？'), findsOneWidget);
    expect(find.textContaining('「杂项」'), findsOneWidget);
    expect(find.textContaining('待迁移账单：1 笔'), findsOneWidget);
    expect(find.textContaining('将被删除的分类预算：1 项'), findsOneWidget);
    expect(find.textContaining('将被删除的私人记忆规则：1 条'), findsOneWidget);

    await tester.tap(find.text('确认删除'));
    await tester.pumpAndSettle();

    expect((await repo.queryTransactions()).single.category.name, '杂项');
    expect(await repo.getAllBudgets(), isEmpty);
    expect(await repo.getPayeeRules(), isEmpty);
  });

  testWidgets('手记页勾选记住分类更新已有规则时保留原默认备注', (tester) async {
    final repo = InMemoryLedgerRepository();
    final expenses = await repo.getCategories(type: TransactionType.expense);
    final drink = expenses.firstWhere((c) => c.name == '零食饮品');
    final food = expenses.firstWhere((c) => c.name == '餐饮');

    await repo.upsertPayeeRule(
      PayeeRule(
        payeeKeyword: '王阿姨',
        categoryId: drink.id!,
        defaultNote: '校门口早餐摊',
      ),
    );

    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('fab_add_tx')));
    await tester.pumpAndSettle();

    await tester.enterText(find.byKey(const Key('tx_amount_field')), '9.50');
    await tester.enterText(find.byKey(const Key('tx_payee_field')), '王阿姨');
    await tester.pumpAndSettle();

    // 手动改选为「餐饮」并勾选记住规则
    await tester.tap(find.text('餐饮'));
    await tester.pumpAndSettle();

    final outerScrollable = find.byType(Scrollable).first;
    final rememberBox = find.byKey(const Key('tx_remember_rule_checkbox'));
    await tester.scrollUntilVisible(
      rememberBox,
      200,
      scrollable: outerScrollable,
    );
    await tester.ensureVisible(rememberBox);
    await tester.pumpAndSettle();
    await tester.tap(rememberBox);
    await tester.pumpAndSettle();

    final saveBtn = find.byKey(const Key('tx_save_button'));
    await tester.scrollUntilVisible(
      saveBtn,
      200,
      scrollable: outerScrollable,
    );
    await tester.ensureVisible(saveBtn);
    await tester.pumpAndSettle();
    await tester.tap(saveBtn);
    await tester.pumpAndSettle();

    final rule = (await repo.getPayeeRules()).single;
    expect(rule.payeeKeyword, '王阿姨');
    expect(rule.categoryId, food.id);
    expect(rule.defaultNote, '校门口早餐摊');
  });

  testWidgets('删除确认期间后台新增数据后点确认删除，取消删除并提示重新预览', (tester) async {
    final repo = InMemoryLedgerRepository();
    final alipay = (await repo.getAccounts()).firstWhere((a) => a.name == '支付宝');
    final food = (await repo.getCategories(type: TransactionType.expense)).first;

    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    await tester.tap(find.text('管理'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('多账户管理'));
    await tester.pumpAndSettle();

    // 打开支付宝删除确认框（此时待迁移 0 笔）
    await tester.tap(find.byTooltip('删除账户').at(1));
    await tester.pumpAndSettle();
    expect(find.textContaining('待迁移账单：0 笔'), findsOneWidget);

    // 模拟用户在看确认框期间，后台自动记账向支付宝写入了 1 笔新支出
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1800,
        categoryId: food.id!,
        accountId: alipay.id!,
        payee: '后台新账',
        occurredAt: DateTime(2026, 12, 11),
        source: TransactionSource.autoCapture,
      ),
    );

    await tester.tap(find.text('确认删除'));
    await tester.pumpAndSettle();

    expect(find.textContaining('确认期间账本数据已变化'), findsOneWidget);
    expect((await repo.getAccounts()).any((a) => a.id == alipay.id), isTrue);
    expect((await repo.queryTransactions()).single.account.id, alipay.id);
  });
}
