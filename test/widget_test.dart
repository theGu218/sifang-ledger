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
}
