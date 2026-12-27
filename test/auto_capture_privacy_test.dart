import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/main.dart';

void main() {
  for (final sdk in [33, 34]) {
    testWidgets('API $sdk 的后台截屏默认关闭，只能单独授权可限定的窗口', (tester) async {
      const channel = MethodChannel(
        'io.github.thegu218.sifang_ledger/auto_capture',
      );
      final messenger = tester.binding.defaultBinaryMessenger;
      final status = <String, Object>{
        'androidSdkInt': sdk,
        'enabled': true,
        'accessibilityEnabled': true,
        'overlayPermissionGranted': true,
      };
      final updates = <Object?>[];
      messenger.setMockMethodCallHandler(channel, (call) async {
        if (call.method == 'getStatus') return status;
        if (call.method == 'getDiagnosticLogs') return [];
        if (call.method == 'updateSettings') {
          updates.add(call.arguments);
          status.addAll(Map<String, Object>.from(call.arguments as Map));
        }
        return null;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      await tester.pumpWidget(
        SifangLedgerApp(repository: InMemoryLedgerRepository()),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('管理'));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('manage_auto_capture_tile')));
      await tester.pumpAndSettle();
      final tile = find.widgetWithText(SwitchListTile, '后台截屏识别');
      expect(tile, findsOneWidget);
      SwitchListTile setting() => tester.widget<SwitchListTile>(tile);
      expect(setting().value, isFalse);
      expect(updates, isEmpty);
      if (sdk < 34) {
        expect(setting().onChanged, isNull);
        return;
      }
      await tester.tap(tile);
      await tester.pumpAndSettle();
      expect(updates.single, {'windowCapture': true});
      expect(setting().value, isTrue);
      await tester.tap(find.text('开启支付成功自动记账'));
      await tester.pumpAndSettle();
      expect(setting().onChanged, isNull);
      expect(setting().value, isFalse);
    });
  }
}
