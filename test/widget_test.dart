import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/main.dart';

void main() {
  testWidgets('端到端记一笔后明细首页立即展示收款方与月度支出', (WidgetTester tester) async {
    final repo = InMemoryLedgerRepository();
    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    // 初始为空账本
    expect(find.text('本月还没有记账记录'), findsOneWidget);

    // 点击记一笔按钮
    await tester.tap(find.byKey(const Key('fab_add_tx')));
    await tester.pumpAndSettle();

    // 填写金额与收款方
    await tester.enterText(find.byKey(const Key('tx_amount_field')), '15.50');
    await tester.enterText(find.byKey(const Key('tx_payee_field')), '二食堂麻辣烫');

    // 滚动外层列表到备注与保存按钮并提交
    final outerScrollable = find.byType(Scrollable).first;
    final noteField = find.byKey(const Key('tx_note_field'));
    await tester.scrollUntilVisible(
      noteField,
      200,
      scrollable: outerScrollable,
    );
    await tester.enterText(noteField, '加了个卤蛋');

    final saveBtn = find.byKey(const Key('tx_save_button'));
    await tester.scrollUntilVisible(
      saveBtn,
      200,
      scrollable: outerScrollable,
    );
    await tester.tap(saveBtn);
    await tester.pumpAndSettle();

    // 回到首页后验证明细与本月总支出已更新
    expect(find.text('二食堂麻辣烫'), findsOneWidget);
    expect(find.text('¥15.50'), findsWidgets);

    // 切换到“钱花哪儿了”月度归纳页，验证分类排行与收款方排行及下钻明细
    await tester.tap(find.text('钱花哪儿了'));
    await tester.pumpAndSettle();

    expect(find.text('花在什么上面了'), findsOneWidget);

    final insightsScrollable = find.byType(Scrollable).last;
    final payeeTitle = find.text('钱都花给谁了（收款方排行）');
    await tester.scrollUntilVisible(
      payeeTitle,
      250,
      scrollable: insightsScrollable,
    );
    expect(payeeTitle, findsOneWidget);

    final payeeItem = find.text('二食堂麻辣烫').last;
    await tester.scrollUntilVisible(
      payeeItem,
      200,
      scrollable: insightsScrollable,
    );
    await tester.tap(payeeItem);
    await tester.pumpAndSettle();

    expect(find.textContaining('花给「二食堂麻辣烫」的每一笔'), findsOneWidget);
    expect(find.text('共 1 笔 · 笔均 ¥15.50'), findsOneWidget);
  });

  testWidgets('记账勾选记住收款方后写入私人记忆本，下次输入同一收款方自动推荐分类',
      (WidgetTester tester) async {
    final repo = InMemoryLedgerRepository();
    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    // 第一次记账：王阿姨 -> 手动选“零食饮品”并勾选记住规则
    await tester.tap(find.byKey(const Key('fab_add_tx')));
    await tester.pumpAndSettle();

    await tester.enterText(find.byKey(const Key('tx_amount_field')), '8.00');
    await tester.enterText(find.byKey(const Key('tx_payee_field')), '王阿姨');
    await tester.pumpAndSettle();

    await tester.tap(find.text('零食饮品'));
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

    // 验证私人记忆本已记录“王阿姨”
    final rules = await repo.getPayeeRules();
    expect(rules.length, 1);
    expect(rules.first.payeeKeyword, '王阿姨');

    // 第二次再记一笔，输入“王阿姨”后自动按私人记忆本推荐分类
    await tester.tap(find.byKey(const Key('fab_add_tx')));
    await tester.pumpAndSettle();

    await tester.enterText(find.byKey(const Key('tx_payee_field')), '王阿姨');
    await tester.pumpAndSettle();

    expect(find.text('已按私人记忆本自动推荐'), findsOneWidget);
  });

  testWidgets('管理页可进入自动记账设置页并展示双模式弹窗与 OriginOS 引导',
      (WidgetTester tester) async {
    final repo = InMemoryLedgerRepository();
    await tester.pumpWidget(SifangLedgerApp(repository: repo));
    await tester.pumpAndSettle();

    await tester.tap(find.text('管理'));
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('manage_auto_capture_tile')));
    await tester.pumpAndSettle();

    expect(find.text('自动记账与权限体检'), findsOneWidget);
    expect(find.text('倒计时自动保存'), findsOneWidget);
    expect(find.text('手动点击确认'), findsOneWidget);

    final settingsScroll = find.byType(Scrollable).last;
    final originGuide = find.text('OriginOS 防掉无障碍三步建议');
    await tester.scrollUntilVisible(
      originGuide,
      250,
      scrollable: settingsScroll,
    );
    expect(originGuide, findsOneWidget);

    final preview = find.text('演示悬浮窗（不入账、不保存规则）');
    await tester.scrollUntilVisible(
      preview,
      250,
      scrollable: settingsScroll,
      maxScrolls: 6,
    );
    expect(preview, findsOneWidget);
  });
}
