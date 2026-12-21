import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/main.dart';

void main() {
  testWidgets('私房记账基础首页正常渲染', (WidgetTester tester) async {
    await tester.pumpWidget(const SifangLedgerApp());

    expect(find.text('私房记账'), findsWidgets);
    expect(find.text('纯本地 · 零联网 · 你的每一笔花销都清清楚楚'), findsOneWidget);
    expect(find.textContaining('v0.0.1'), findsOneWidget);
  });
}
