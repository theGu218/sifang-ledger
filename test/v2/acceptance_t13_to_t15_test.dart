import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:path/path.dart' as p;
import 'package:sifang_ledger/main.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/v2/bridge/in_memory_ledger_v2_client.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/services/v2_image_capture_service.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_accounts_page.dart';
import 'package:sifang_ledger/v2/ui/v2_backup_migration_page.dart';
import 'package:sifang_ledger/v2/ui/v2_bill_import_page.dart';
import 'package:sifang_ledger/v2/ui/v2_home_shell.dart';
import 'package:sifang_ledger/v2/ui/v2_insights_page.dart';
import 'package:sifang_ledger/v2/ui/v2_transactions_page.dart';

void main() {
  group('T13 · R06 消费洞察、上月同期对比与短月/空期/未来日期边界', () {
    testWidgets('4月1-12日 420元 对比 3月同期 350元：差70，餐饮+90、交通-20，二食堂+60含在餐饮内且可下钻',
        (tester) async {
      final today = DateTime(2026, 4, 12, 18, 0);
      final client = InMemoryLedgerV2Client(clock: () => today);
      final controller = LedgerV2Controller(client, nowProvider: () => today);
      await controller.initialize();

      Future<void> addExp(
        String id,
        String date,
        int cents,
        String catId,
        String payee, {
        String platform = '',
      }) async {
        final parts = date.split('-').map(int.parse).toList();
        await controller.recordExpense(
          operationId: 'op_$id',
          amountCents: cents,
          accountId: 'acc_wechat',
          categoryId: catId,
          occurredAt:
              DateTime(parts[0], parts[1], parts[2], 12, 0).millisecondsSinceEpoch,
          bizDate: date,
          payee: payee,
          platform: platform,
        );
      }

      // 上月同期（3月1-12日）合计 350 元：餐饮 180（二食堂 90 + 面馆 90）、交通 70、购物 100
      await addExp('m1', '2026-03-03', 9000, 'cat_exp_food', '二食堂');
      await addExp('m2', '2026-03-06', 9000, 'cat_exp_food', '校门口面馆');
      await addExp('m3', '2026-03-08', 7000, 'cat_exp_transport', '地铁');
      await addExp('m4', '2026-03-10', 10000, 'cat_exp_shopping', '超市');

      // 本月至今（4月1-12日）合计 420 元：餐饮 270（二食堂 150 + 面馆 120）、交通 50、购物 100
      await addExp('a1', '2026-04-02', 15000, 'cat_exp_food', '二食堂');
      await addExp('a2', '2026-04-05', 12000, 'cat_exp_food', '校门口面馆');
      await addExp('a3', '2026-04-07', 5000, 'cat_exp_transport', '地铁');
      await addExp('a4', '2026-04-09', 10000, 'cat_exp_shopping', '超市');
      // 未来日期（4月20日）绝不计入截至 4月12日 的本月至今！
      await addExp('future', '2026-04-20', 9900, 'cat_exp_food', '未来测试');

      await tester.pumpWidget(
        MaterialApp(home: V2InsightsPage(controller: controller)),
      );
      await tester.pumpAndSettle();

      expect(find.text('本月已花 ¥420.00'), findsOneWidget);
      expect(find.textContaining('比上月同期多 ¥70.00'), findsOneWidget);
      expect(find.textContaining('餐饮 +¥90.00'), findsOneWidget);
      expect(find.textContaining('交通出行 -¥20.00'), findsOneWidget);
      expect(find.textContaining('¥60.00 来自二食堂（已含在该分类内）'), findsOneWidget);

      // 点开「二食堂」商家行下钻，核对两期流水均可追溯
      final canteenTile = find.byKey(const Key('v2_merchant_row_merchant:二食堂'));
      await tester.scrollUntilVisible(canteenTile, 200);
      await tester.tap(canteenTile);
      await tester.pumpAndSettle();
      expect(find.text('二食堂 · 消费明细'), findsOneWidget);
      expect(find.textContaining('共 2 笔'), findsOneWidget);
      controller.dispose();
    });

    testWidgets('短月（3月31日与闰年）、跨年、同期为空不写0、平台与未知商家分开标', (tester) async {
      // 1. 非闰年 2026-03-31 对比 2026-02-01..2026-02-28（daysDiffer = true），且上月为空 -> 显示「暂无同期数据」
      final mar31 = DateTime(2026, 3, 31, 12, 0);
      final client = InMemoryLedgerV2Client(clock: () => mar31);
      final controller = LedgerV2Controller(client, nowProvider: () => mar31);
      await controller.initialize();

      // 仅平台（无商家名）与未知商家（两者皆空）
      await controller.recordExpense(
        operationId: 'plat_only',
        amountCents: 2000,
        accountId: 'acc_alipay',
        categoryId: 'cat_exp_food',
        occurredAt: mar31.millisecondsSinceEpoch,
        bizDate: '2026-03-31',
        platform: '支付宝',
      );
      await controller.recordExpense(
        operationId: 'unknown_m',
        amountCents: 1000,
        accountId: 'acc_cash',
        categoryId: 'cat_exp_food',
        occurredAt: mar31.millisecondsSinceEpoch,
        bizDate: '2026-03-31',
      );

      await tester.pumpWidget(
        MaterialApp(home: V2InsightsPage(controller: controller)),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('v2_mtd_no_comparison_text')), findsOneWidget);
      expect(find.textContaining('暂无同期数据'), findsOneWidget);
      expect(find.byKey(const Key('v2_mtd_days_differ_text')), findsOneWidget);
      final differText = tester.widget<Text>(
        find.byKey(const Key('v2_mtd_days_differ_text')),
      );
      expect(differText.data, contains('2026-02-28'));
      // 平台与未知商家必须分开标记展示
      await tester.scrollUntilVisible(
        find.byKey(const Key('v2_merchant_row_platform:支付宝')),
        200,
      );
      expect(find.text('平台：支付宝'), findsOneWidget);
      expect(find.text('仅平台'), findsOneWidget);
      await tester.scrollUntilVisible(
        find.byKey(const Key('v2_merchant_row_unknown')),
        200,
      );
      expect(find.text('未知商家'), findsWidgets);

      // 2. 闰年 2024-03-31 截到 2024-02-29，跨年 2026-01-10 对比 2025-12-01..2025-12-10
      final leapCmp = (await client.queryMonthToDateComparison(
        asOfDate: '2024-03-31',
      ))
          .data;
      expect(leapCmp.previousEndDate, '2024-02-29');
      expect(leapCmp.daysDiffer, isTrue);

      final crossYear = (await client.queryMonthToDateComparison(
        asOfDate: '2026-01-10',
      ))
          .data;
      expect(crossYear.previousStartDate, '2025-12-01');
      expect(crossYear.previousEndDate, '2025-12-10');
      expect(crossYear.daysDiffer, isFalse);

      controller.dispose();
    });
  });

  group('T14 · R06 占比与预算分开标、筛选后记账提示、乱序丢弃与失败重试', () {
    testWidgets('月支出1000、餐饮90预算100 -> 分别标 9% 与 90%；筛选食堂后记地铁提示不可见并可一键跳转',
        (tester) async {
      final today = DateTime(2026, 4, 15, 12, 0);
      final client = InMemoryLedgerV2Client(clock: () => today);
      final controller = LedgerV2Controller(client, nowProvider: () => today);
      await controller.initialize();

      // 餐饮 90 元（预算 100 元 -> 预算已用 90%），购物 910 元 -> 总支出 1000 元（餐饮消费占比 9%）
      await controller.recordExpense(
        operationId: 'food_90',
        amountCents: 9000,
        accountId: 'acc_wechat',
        categoryId: 'cat_exp_food',
        occurredAt: DateTime(2026, 4, 10, 12, 0).millisecondsSinceEpoch,
        bizDate: '2026-04-10',
        payee: '二食堂',
      );
      await controller.recordExpense(
        operationId: 'shop_910',
        amountCents: 91000,
        accountId: 'acc_bank',
        categoryId: 'cat_exp_shopping',
        occurredAt: DateTime(2026, 4, 11, 12, 0).millisecondsSinceEpoch,
        bizDate: '2026-04-11',
        payee: '商场数码',
      );
      await controller.runIdempotentAction(
        operationId: 'bud_food_100',
        execute: (ctx) => client.upsertBudget(
          ctx: ctx,
          yearMonth: '2026-04',
          categoryId: 'cat_exp_food',
          amountCents: 10000,
        ),
      );

      // 在洞察页整月视图验证「消费占比 9%」与「预算已用 90%」分开标注
      controller.setInsightsPeriodMode(V2InsightsPeriodMode.fullMonth);
      await tester.pumpWidget(
        MaterialApp(home: V2InsightsPage(controller: controller)),
      );
      await tester.pumpAndSettle();

      expect(find.textContaining('消费占比 9%'), findsOneWidget);
      expect(find.textContaining('预算已用 90%'), findsOneWidget);

      // 切到明细页，筛选「食堂」：全月总额（¥1000.00）与当前筛选合计（¥90.00）分清
      await tester.pumpWidget(
        MaterialApp(home: V2TransactionsPage(controller: controller)),
      );
      await tester.pumpAndSettle();

      await tester.enterText(find.byKey(const Key('v2_tx_search_input')), '食堂');
      await tester.pumpAndSettle();
      expect(find.textContaining('全月总额（2026-04）：净支出 ¥1000.00'), findsOneWidget);
      expect(find.textContaining('当前筛选合计（1 笔）：净支出 ¥90.00'), findsOneWidget);

      // 在筛选「食堂」状态下新记一笔「地铁」支出 5 元 -> 提示「已保存，当前筛选下不可见」并可一键查看
      await controller.recordExpense(
        operationId: 'metro_5',
        amountCents: 500,
        accountId: 'acc_alipay',
        categoryId: 'cat_exp_transport',
        occurredAt: DateTime(2026, 4, 15, 9, 0).millisecondsSinceEpoch,
        bizDate: '2026-04-15',
        payee: '地铁',
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('v2_saved_outside_filter_banner')), findsOneWidget);
      expect(find.text('已保存，当前筛选下不可见'), findsOneWidget);

      // 点击「查看该笔」后自动清除筛选并露出「地铁」
      await tester.tap(find.byKey(const Key('v2_jump_saved_tx_btn')));
      await tester.pumpAndSettle();
      expect(find.text('地铁'), findsOneWidget);
      controller.dispose();
    });

    testWidgets('连续搜索与切月乱序返回不覆盖最新查询，查询失败退出加载并可重试', (tester) async {
      final slowFirstSearch = Completer<void>();
      var failNextQuery = false;
      final today = DateTime(2026, 4, 15, 12, 0);

      final client = InMemoryLedgerV2Client(
        clock: () => today,
        onBeforeCall: (method, args) async {
          if (method == 'queryTransactions') {
            if (failNextQuery) {
              failNextQuery = false;
              throw const V2BridgeException('INTERNAL_ERROR', '模拟查询失败');
            }
            if (args['keyword'] == '食堂') {
              await slowFirstSearch.future;
            }
          }
        },
      );
      final controller = LedgerV2Controller(client, nowProvider: () => today);
      await controller.initialize();

      await controller.recordExpense(
        operationId: 'q1',
        amountCents: 1200,
        accountId: 'acc_wechat',
        categoryId: 'cat_exp_food',
        occurredAt: today.millisecondsSinceEpoch,
        bizDate: '2026-04-15',
        payee: '二食堂',
      );
      await controller.recordExpense(
        operationId: 'q2',
        amountCents: 500,
        accountId: 'acc_alipay',
        categoryId: 'cat_exp_transport',
        occurredAt: today.millisecondsSinceEpoch,
        bizDate: '2026-04-15',
        payee: '地铁',
      );

      await tester.pumpWidget(
        MaterialApp(home: V2TransactionsPage(controller: controller)),
      );
      await tester.pumpAndSettle();

      // 先搜「食堂」（挂起慢响应），紧接着搜「地铁」（立即返回）
      final firstFuture = controller.updateTransactionFilter(
        const V2TransactionQueryFilter(keyword: '食堂'),
      );
      await controller.updateTransactionFilter(
        const V2TransactionQueryFilter(keyword: '地铁'),
      );
      await tester.pumpAndSettle();
      expect(controller.transactionPage?.items.single.transaction.payee, '地铁');

      // 此时让过期的「食堂」慢响应返回 -> 必须被丢弃，绝不覆盖「地铁」！
      slowFirstSearch.complete();
      await firstFuture;
      await tester.pumpAndSettle();
      expect(controller.transactionPage?.items.single.transaction.payee, '地铁');

      // 模拟查询失败 -> 立即退出加载态、展示失败文案与重试按钮；点重试后恢复正常列表
      failNextQuery = true;
      await controller.updateTransactionFilter(const V2TransactionQueryFilter());
      await tester.pumpAndSettle();
      expect(controller.loadingTransactions, isFalse);
      expect(find.byKey(const Key('v2_tx_error_text')), findsOneWidget);
      expect(find.byKey(const Key('v2_tx_retry_btn')), findsOneWidget);

      await tester.tap(find.byKey(const Key('v2_tx_retry_btn')));
      await tester.pumpAndSettle();
      expect(controller.transactionsError, isNull);
      expect(controller.transactionPage?.filteredCount, 2);
      controller.dispose();
    });
  });

  group('T15 · R07 后台权限全关下完整可用（手记、磁贴选图、分享清理、导入、管理、备份）', () {
    testWidgets('SifangLedgerApp.v2 零后台权限完成全流程：磁贴直达选图、手记、导入、非法期初拦停与备份导出',
        (tester) async {
      // 模拟通知栏磁贴在未开无障碍时冷启动拉起直达选图标记
      const autoChannel = MethodChannel(
        'io.github.thegu218.sifang_ledger/auto_capture',
      );
      var pendingQuickPick = true;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(autoChannel, (call) async {
        if (call.method == 'consumePendingQuickPickImage') {
          final v = pendingQuickPick;
          pendingQuickPick = false;
          return v;
        }
        if (call.method == 'consumePendingSharedImage') return null;
        if (call.method == 'getStatus') {
          return <String, Object?>{
            'supported': true,
            'enabled': false,
            'accessibilityEnabled': false,
            'overlayPermissionGranted': false,
            'ignoringBatteryOptimizations': false,
            'popupMode': 'manual',
            'countdownSeconds': 5,
            'androidSdkInt': 34,
          };
        }
        return null;
      });
      addTearDown(() {
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(autoChannel, null);
      });

      final today = DateTime(2026, 4, 15, 12, 0);
      final client = InMemoryLedgerV2Client(clock: () => today);
      final controller = LedgerV2Controller(client, nowProvider: () => today);

      var tileTriggeredPickerCount = 0;
      final tempDir = Directory.systemTemp.createTempSync('sifang_t15_');
      addTearDown(() {
        if (tempDir.existsSync()) {
          tempDir.deleteSync(recursive: true);
        }
      });
      final originPhoto = File(p.join(tempDir.path, 'user_photo.jpg'))
        ..writeAsBytesSync(const [1, 2, 3]);
      final privateTemp = File(p.join(tempDir.path, 'ocr_pick_t15.img'))
        ..writeAsBytesSync(const [1, 2, 3]);

      await tester.pumpWidget(
        MaterialApp(
          home: V2HomeShell(
            controller: controller,
            pickImageDraftOverride: () async {
              tileTriggeredPickerCount++;
              return V2ImageCaptureService.recognizePrivateTempImageAndClean(
                tempImagePath: privateTemp.path,
                ocrRunner: (_) async => const OcrRecognitionResult(
                  rawText: '支付宝\n支付成功\n咖啡馆\n¥24.00',
                  elapsedMs: 30,
                ),
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      // 1. 磁贴冷启动自动触发选图识图：原图不动、私有临时副本即刻删除、自动打开预填记账页！
      expect(tileTriggeredPickerCount, 1);
      expect(originPhoto.existsSync(), isTrue);
      expect(privateTemp.existsSync(), isFalse);
      expect(find.text('24.00'), findsOneWidget);
      expect(find.text('咖啡馆'), findsOneWidget);

      await tester.tap(find.byKey(const Key('v2_record_submit_btn')));
      await tester.pumpAndSettle();
      expect(controller.monthlySummary?.netExpenseCents, 2400);

      // 2. 官方账单导入（免后台权限）
      const csv = '微信支付账单明细\n'
          '交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n'
          '2026-04-15 10:00:00,商户消费,早餐铺,包子,支出,¥6.00,零钱,支付成功,T15WX01,M01,早餐\n';
      await tester.pumpWidget(
        MaterialApp(
          home: V2BillImportPage(
            controller: controller,
            fileBytesLoader: () async => (
              bytes: Uint8List.fromList(utf8.encode(csv)),
              fileName: 't15_wechat.csv',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('v2_pick_bill_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('v2_import_confirm_btn')));
      await tester.pumpAndSettle();
      expect(controller.monthlySummary?.netExpenseCents, 3000);

      // 3. 账户管理错误期初余额被拒，不静默破坏旧账
      await tester.pumpWidget(
        MaterialApp(home: V2AccountsPage(controller: controller)),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('v2_add_account_btn')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('v2_account_name_input')), '非法测试');
      await tester.enterText(
        find.byKey(const Key('v2_account_initial_balance_input')),
        '-99.9',
      );
      await tester.tap(find.byKey(const Key('v2_account_save_btn')));
      await tester.pumpAndSettle();
      expect(find.textContaining('期初余额格式无效'), findsOneWidget);
      await tester.tap(find.text('取消'));
      await tester.pumpAndSettle();

      // 4. 备份导出（含刚才记入的 2 笔交易）
      V2BackupExportResult? exported;
      await tester.pumpWidget(
        MaterialApp(
          key: const ValueKey('t15_backup_app'),
          home: V2BackupMigrationPage(
            controller: controller,
            onExportedJson: (r) => exported = r,
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('v2_export_json_btn')));
      await tester.pumpAndSettle();
      expect(exported?.overview.transactionCount, 2);

      // 5. 验证根组件 SifangLedgerApp.v2 可直接无报错启动
      final rootClient = InMemoryLedgerV2Client(clock: () => today);
      await tester.pumpWidget(
        SifangLedgerApp.v2(client: rootClient, v2NowProvider: () => today),
      );
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('v2_bottom_nav')), findsOneWidget);

      controller.dispose();
    });
  });
}
