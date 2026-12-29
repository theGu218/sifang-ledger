import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:path/path.dart' as p;
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/v2/bridge/in_memory_ledger_v2_client.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/services/v2_bill_table_decoder.dart';
import 'package:sifang_ledger/v2/services/v2_image_capture_service.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_backup_migration_page.dart';
import 'package:sifang_ledger/v2/ui/v2_bill_import_page.dart';
import 'package:sifang_ledger/v2/ui/v2_historical_correction_page.dart';
import 'package:sifang_ledger/v2/ui/v2_home_shell.dart';
import 'package:sifang_ledger/v2/ui/v2_review_center_page.dart';

void main() {
  test('选图/分享截图 OCR 结束后立即删除私有临时副本，原图与失败路径也绝不残留（T15 / R07）', () async {
    final tempDir = await Directory.systemTemp.createTemp('sifang_v2_ocr_test_');
    try {
      final originalGalleryPhoto = File(p.join(tempDir.path, 'gallery_origin.jpg'));
      await originalGalleryPhoto.writeAsBytes(const [1, 2, 3, 4]);

      final privateCopy = File(p.join(tempDir.path, 'shared_capture_1001.img'));
      await originalGalleryPhoto.copy(privateCopy.path);

      final draft = await V2ImageCaptureService.recognizePrivateTempImageAndClean(
        tempImagePath: privateCopy.path,
        ocrRunner: (_) async => const OcrRecognitionResult(
          rawText: '微信支付\n支付成功\n二食堂麻辣烫\n¥18.50',
          elapsedMs: 42,
        ),
      );

      expect(draft, isNotNull);
      expect(draft!.amountCents, 1850);
      expect(draft.payee, '二食堂麻辣烫');
      expect(draft.platform, 'wechat');
      expect(privateCopy.existsSync(), isFalse, reason: '私有临时副本必须在识图完成后即刻删除');
      expect(originalGalleryPhoto.existsSync(), isTrue, reason: '用户相册原图绝不能被触碰');

      // 即使 OCR 抛错，私有临时副本也必须在 finally 中删除。
      final failCopy = File(p.join(tempDir.path, 'ocr_pick_1002.img'));
      await failCopy.writeAsBytes(const [9, 8, 7]);
      await expectLater(
        () => V2ImageCaptureService.recognizePrivateTempImageAndClean(
          tempImagePath: failCopy.path,
          ocrRunner: (_) async => throw Exception('模拟 OCR 失败'),
        ),
        throwsException,
      );
      expect(failCopy.existsSync(), isFalse);
    } finally {
      await tempDir.delete(recursive: true);
    }
  });

  testWidgets('待核对卡先明示现在算了多少，退出保留未决，核实后清除临时线索（T06 / R07 / R08）',
      (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 10, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 10, 12, 0),
    );
    await controller.initialize();

    // 先手记一笔 20 元，再摄入一条疑似重复的 20 元无单号线索。
    await controller.recordExpense(
      operationId: 'manual_20',
      amountCents: 2000,
      accountId: 'acc_alipay',
      categoryId: 'cat_exp_food',
      occurredAt: DateTime(2026, 3, 10, 12, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-10',
      payee: '外卖小店',
    );
    await controller.runIdempotentAction(
      operationId: 'dup_clue_20',
      execute: (ctx) => client.ingestClue(
        ctx: ctx,
        sourceKind: V2ClueSourceKind.billImport,
        txKind: V2TxKind.expense,
        amountCents: 2000,
        occurredAt: DateTime(2026, 3, 10, 12, 2).millisecondsSinceEpoch,
        bizDate: '2026-03-10',
        platform: 'alipay',
        payee: '不同名称商家',
      ),
    );
    expect(controller.openReviewCount, 1);
    final reviewId = controller.openReviews.first.id;

    await tester.pumpWidget(
      MaterialApp(home: V2ReviewCenterPage(controller: controller)),
    );
    await tester.pumpAndSettle();

    // 先明示「现在算了多少」
    expect(find.textContaining('现在算了多少：两条记录，目前只计了 ¥20.00'), findsOneWidget);

    // 点「稍后处理」或退出页不自动审批，疑点仍在。
    await tester.tap(find.text('稍后处理'));
    await tester.pumpAndSettle();
    expect(controller.openReviewCount, 1);

    // 确认是「同一笔」：总消费仍为 20.00，未决归 0，且历史记录的 clue 已清空。
    await tester.tap(find.byKey(Key('v2_review_same_btn_$reviewId')));
    await tester.pumpAndSettle();
    expect(find.textContaining('消费仍只计 ¥20.00'), findsOneWidget);
    await tester.tap(find.byKey(const Key('v2_review_confirm_btn')));
    await tester.pumpAndSettle();

    expect(controller.openReviewCount, 0);
    expect(controller.monthlySummary?.netExpenseCents, 2000);
    final allReviews = (await client.listReviewItems(includeAllStatuses: true)).data;
    expect(allReviews.single.clue, isNull);
    controller.dispose();
  });

  testWidgets('官方账单分组预演、确认前变盘拦截并允许重新预演后提交（M4-②）', (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 20, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 20, 12, 0),
    );
    await controller.initialize();

    const csv = '微信支付账单明细\n'
        '交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n'
        '2026-03-20 12:00:00,商户消费,一食堂,午餐,支出,¥18.00,零钱,支付成功,WX001,M001,食堂\n'
        '2026-03-20 13:00:00,商户消费,奶茶店,关闭单,支出,¥15.00,零钱,交易关闭,WX002,M002,\n';
    final csvBytes = Uint8List.fromList(utf8.encode(csv));

    // 先单独验证解码器保留原始字符串与 SHA-256 指纹
    final decoded = V2BillTableDecoder.decode(
      bytes: csvBytes,
      fileName: 'wechat_202603.csv',
    );
    expect(decoded.platform, V2BillPlatformKind.wechat);
    expect(decoded.rows.length, 2);
    expect(decoded.fileFingerprint.length, 64);

    await tester.pumpWidget(
      MaterialApp(
        home: V2BillImportPage(
          controller: controller,
          fileBytesLoader: () async =>
              (bytes: csvBytes, fileName: 'wechat_202603.csv'),
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('v2_pick_bill_btn')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_import_delta_summary')), findsOneWidget);
    expect(find.textContaining('新支出 1'), findsOneWidget);
    expect(find.textContaining('无效状态 1'), findsOneWidget);

    // 模拟预演期间账本发生了同金额同日的新记账（变盘！）
    await controller.recordExpense(
      operationId: 'concurrent_exp',
      amountCents: 1800,
      accountId: 'acc_wechat',
      categoryId: 'cat_exp_food',
      occurredAt: DateTime(2026, 3, 20, 12, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-20',
      payee: '一食堂',
    );

    // 点击确认导入 -> 必须被变盘复查拦停并展示「重新预演核对」按钮，不重复记账！
    await tester.tap(find.byKey(const Key('v2_import_confirm_btn')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_import_error_text')), findsOneWidget);
    expect(find.byKey(const Key('v2_import_restage_btn')), findsOneWidget);
    expect(controller.transactionPage?.filteredCount, 1);

    // 点击重新预演核对 -> 该行自动变为「疑似重复」且默认取消勾选
    await tester.tap(find.byKey(const Key('v2_import_restage_btn')));
    await tester.pumpAndSettle();
    expect(find.textContaining('疑似重复 1'), findsOneWidget);
    controller.dispose();
  });

  testWidgets('历史旧退款主动纠错先预览月度差额再应用（T10）', (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 4, 5, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 4, 5, 12, 0),
    );
    await controller.initialize();

    await controller.recordExpense(
      operationId: 'legacy_exp',
      amountCents: 10000,
      accountId: 'acc_bank',
      categoryId: 'cat_exp_shopping',
      occurredAt: DateTime(2026, 3, 28, 10, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-28',
      payee: '网购旧单',
    );
    await controller.recordIncome(
      operationId: 'legacy_inc_refund',
      amountCents: 3000,
      accountId: 'acc_bank',
      categoryId: 'cat_inc_refund',
      occurredAt: DateTime(2026, 4, 2, 10, 0).millisecondsSinceEpoch,
      bizDate: '2026-04-02',
      payee: '网购旧单退款',
    );

    await tester.pumpWidget(
      MaterialApp(home: V2HistoricalCorrectionPage(controller: controller)),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('v2_corr_preview_btn')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_corr_preview_card')), findsOneWidget);
    expect(find.textContaining('2026-03：净消费 ¥100.00 → ¥70.00'), findsOneWidget);

    await tester.tap(find.byKey(const Key('v2_corr_apply_btn')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_corr_success_text')), findsOneWidget);

    final mar = (await client.queryMonthlySummary(yearMonth: '2026-03')).data;
    expect(mar.netExpenseCents, 7000);
    controller.dispose();
  });

  testWidgets('备份导出排除未入账线索，非法备份被预检拦停，启动门禁可完成旧账核对切换（T11 / T12）',
      (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 20, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 20, 12, 0),
    );
    await controller.initialize();

    // 制造一条未入账的含糊待核对线索
    await controller.runIdempotentAction(
      operationId: 'amb_clue',
      execute: (ctx) => client.ingestClue(
        ctx: ctx,
        sourceKind: V2ClueSourceKind.ocrImage,
        payee: '模糊截图',
      ),
    );
    expect(controller.openReviewCount, 1);

    V2BackupExportResult? exported;
    var nextBackupJson = '{not valid json';

    await tester.pumpWidget(
      MaterialApp(
        home: V2BackupMigrationPage(
          controller: controller,
          onExportedJson: (r) => exported = r,
          backupJsonLoader: () async => nextBackupJson,
        ),
      ),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('v2_export_json_btn')));
    await tester.pumpAndSettle();
    expect(exported, isNotNull);
    expect(exported!.excludedOpenReviewCount, 1);
    expect(exported!.overview.openReviewCount, 0);
    expect(find.byKey(const Key('v2_export_excluded_warning')), findsOneWidget);

    // 选择损坏 JSON：严苛预检拦截，现账不改动。
    await tester.tap(find.byKey(const Key('v2_pick_restore_btn')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_backup_error')), findsOneWidget);

    // 选择刚才合法导出的备份：先展示对比预览，确认后代次升至 2。
    nextBackupJson = exported!.jsonContent;
    await tester.tap(find.byKey(const Key('v2_pick_restore_btn')));
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_restore_preview_card')), findsOneWidget);

    await tester.tap(find.byKey(const Key('v2_restore_commit_btn')));
    await tester.pumpAndSettle();
    expect(controller.switchGeneration, 2);

    // 测试启动门禁待升级模式 -> 核对 -> 确认切换
    final upgradeClient = InMemoryLedgerV2Client(
      initialStartupMode: V2StartupMode.upgradeRequiredPaused,
    );
    final upgradeController = LedgerV2Controller(upgradeClient);
    await tester.pumpWidget(
      MaterialApp(
        home: V2HomeShell(
          controller: upgradeController,
          upgradeRecoveryBuilder: (_, c) => V2StartupGatePage(controller: c),
        ),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.byKey(const Key('v2_stage_upgrade_btn')), findsOneWidget);

    await tester.tap(find.byKey(const Key('v2_stage_upgrade_btn')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const Key('v2_confirm_upgrade_btn')));
    await tester.pumpAndSettle();
    expect(upgradeController.isReady, isTrue);

    controller.dispose();
    upgradeController.dispose();
  });
}
