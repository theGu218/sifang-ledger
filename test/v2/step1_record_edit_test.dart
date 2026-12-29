import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/v2/bridge/in_memory_ledger_v2_client.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_accounts_page.dart';
import 'package:sifang_ledger/v2/ui/v2_budgets_page.dart';
import 'package:sifang_ledger/v2/ui/v2_home_shell.dart';
import 'package:sifang_ledger/v2/ui/v2_record_page.dart';

void main() {
  testWidgets('重复点击保存与提交后刷新失败绝不造成二次记账（T08 / M4-①）', (tester) async {
    final writeGate = Completer<void>();
    var failRefreshQuery = false;
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 15, 12, 0),
      onBeforeCall: (method, _) async {
        if (method == 'recordExpense' && !writeGate.isCompleted) {
          await writeGate.future;
        }
        if (failRefreshQuery && method == 'queryTransactions') {
          throw const V2BridgeException('INTERNAL_ERROR', '模拟刷新失败');
        }
      },
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 15, 12, 0),
    );
    await controller.initialize();

    await tester.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (ctx) => Scaffold(
            body: Center(
              child: ElevatedButton(
                key: const Key('open_record'),
                onPressed: () => Navigator.push<void>(
                  ctx,
                  MaterialPageRoute<void>(
                    builder: (_) => V2RecordPage(controller: controller),
                  ),
                ),
                child: const Text('打开记账'),
              ),
            ),
          ),
        ),
      ),
    );

    // 1. 连续点击两次保存：同一份操作编号与按钮防连点保证只落库 1 次。
    await tester.tap(find.byKey(const Key('open_record')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('v2_record_amount_input')), '18.50');
    await tester.enterText(find.byKey(const Key('v2_record_payee_input')), '一食堂');
    await tester.pumpAndSettle();

    final submitBtn = find.byKey(const Key('v2_record_submit_btn'));
    await tester.ensureVisible(submitBtn);
    await tester.tap(submitBtn);
    await tester.pump();
    await tester.tap(submitBtn, warnIfMissed: false);
    await tester.pump();

    writeGate.complete();
    await tester.pumpAndSettle();

    expect(client.callLog.where((m) => m == 'recordExpense').length, 1);
    expect(controller.transactionPage?.filteredCount, 1);

    // 2. 写库成功但后续刷新失败：给出刷新提示，绝不重放二次记账。
    failRefreshQuery = true;
    await tester.tap(find.byKey(const Key('open_record')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('v2_record_amount_input')), '9.90');
    await tester.enterText(find.byKey(const Key('v2_record_payee_input')), '早餐铺');
    await tester.pumpAndSettle();

    final submitBtn2 = find.byKey(const Key('v2_record_submit_btn'));
    await tester.ensureVisible(submitBtn2);
    await tester.tap(submitBtn2);
    await tester.pumpAndSettle();

    expect(client.callLog.where((m) => m == 'recordExpense').length, 2);
    expect(controller.pendingRefreshWarning, isNotNull);

    // 恢复网络/查询后只刷新不重放：总笔数恰好为 2 笔。
    failRefreshQuery = false;
    await controller.refreshAll();
    expect(controller.transactionPage?.filteredCount, 2);
    controller.dispose();
  });

  testWidgets('现金不依赖支付平台，待补账户支出在账户总览分列且补账户不重复增消费（T02 / R04）',
      (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 15, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 15, 12, 0),
    );
    await controller.initialize();

    // 现金账户设期初 100.00，银行卡设期初 600.00
    await controller.runIdempotentAction(
      operationId: 'init_cash',
      execute: (c) => client.setAccountInitialBalance(
        ctx: c,
        accountId: 'acc_cash',
        initialBalanceCents: 10000,
      ),
    );
    await controller.runIdempotentAction(
      operationId: 'init_bank',
      execute: (c) => client.setAccountInitialBalance(
        ctx: c,
        accountId: 'acc_bank',
        initialBalanceCents: 60000,
      ),
    );

    // 现金消费 15.00（platform 为空，不依赖支付平台）
    await controller.recordExpense(
      operationId: 'exp_cash',
      amountCents: 1500,
      accountId: 'acc_cash',
      categoryId: 'cat_exp_food',
      occurredAt: DateTime(2026, 3, 15, 8, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-15',
      payee: '校门口早餐铺',
    );
    // 缺账户外卖支出 20.00
    final pendingRes = await controller.recordExpense(
      operationId: 'exp_pending',
      amountCents: 2000,
      accountId: null,
      categoryId: 'cat_exp_food',
      occurredAt: DateTime(2026, 3, 15, 12, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-15',
      payee: '淘宝闪购外卖',
    );

    await tester.pumpWidget(
      MaterialApp(home: V2AccountsPage(controller: controller)),
    );
    await tester.pumpAndSettle();

    expect(find.byKey(const Key('v2_verified_total_balance')), findsOneWidget);
    expect(find.text('¥685.00'), findsOneWidget); // 100 - 15 + 600
    expect(
      find.descendant(
        of: find.byKey(const Key('v2_pending_expense_bucket')),
        matching: find.text('¥20.00'),
      ),
      findsOneWidget,
    );
    expect(controller.monthlySummary?.netExpenseCents, 3500);

    // 补选银行卡：消费总额仍为 35.00，已核实余额降为 665.00，待补支出归 0。
    await controller.assignAccount(
      operationId: 'assign_bank',
      transactionId: pendingRes.outcome.data.transaction.id,
      expectedRecordVersion: pendingRes.outcome.data.transaction.recordVersion,
      accountId: 'acc_bank',
    );
    await tester.pumpAndSettle();

    expect(controller.monthlySummary?.netExpenseCents, 3500);
    expect(controller.accountOverview?.verifiedTotalBalanceCents, 66500);
    expect(controller.accountOverview?.pendingExpenseTotalCents, 0);
    controller.dispose();
  });

  test('本人转账含另扣手续费与在途到账，本金不占消费预算（T01 / R01）', () async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 5, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 5, 12, 0),
    );
    await controller.initialize();

    await controller.runIdempotentAction(
      operationId: 'set_wechat',
      execute: (c) => client.setAccountInitialBalance(
        ctx: c,
        accountId: 'acc_wechat',
        initialBalanceCents: 20000,
      ),
    );
    await controller.runIdempotentAction(
      operationId: 'set_bank',
      execute: (c) => client.setAccountInitialBalance(
        ctx: c,
        accountId: 'acc_bank',
        initialBalanceCents: 50000,
      ),
    );

    // 在途提现 100.00 另扣手续费 0.10
    final initRes = await controller.recordTransfer(
      operationId: 'tr_withdraw',
      fromAccountId: 'acc_wechat',
      toAccountId: null,
      amountCents: 10000,
      occurredAt: DateTime(2026, 3, 5, 10, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-05',
      feeSpec: const V2TransferFeeSpec(
        feeCents: 10,
        mode: V2TransferFeeMode.extraFee,
      ),
    );
    expect(controller.monthlySummary?.netExpenseCents, 10);
    expect(controller.accountOverview?.inTransitTotalCents, 10000);
    final wechatBalBefore = controller.accountOverview!.accounts
        .firstWhere((a) => a.account.id == 'acc_wechat')
        .balanceCents;
    final bankBalBefore = controller.accountOverview!.accounts
        .firstWhere((a) => a.account.id == 'acc_bank')
        .balanceCents;
    expect(wechatBalBefore, 9990);
    expect(bankBalBefore, 50000);

    // 确认到账银行卡：微信 99.90、卡 600.00、消费仍为 0.10、在途归 0。
    await controller.completeTransfer(
      operationId: 'tr_arrive',
      transferTxId: initRes.outcome.data.transaction.id,
      expectedRecordVersion: initRes.outcome.data.transaction.recordVersion,
      toAccountId: 'acc_bank',
      arrivedAt: DateTime(2026, 3, 5, 11, 0).millisecondsSinceEpoch,
      arrivalDate: '2026-03-05',
    );
    expect(controller.monthlySummary?.netExpenseCents, 10);
    expect(controller.accountOverview?.inTransitTotalCents, 0);
    final bankBalAfter = controller.accountOverview!.accounts
        .firstWhere((a) => a.account.id == 'acc_bank')
        .balanceCents;
    expect(bankBalAfter, 60000);
    controller.dispose();
  });

  test('跨月关联退款冲减原消费月、不计普通收入，超额退款被拒（T03 / T04 / R02）', () async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 4, 2, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 4, 2, 12, 0),
    );
    await controller.initialize();

    final expRes = await controller.recordExpense(
      operationId: 'exp_mar',
      amountCents: 10000,
      accountId: 'acc_bank',
      categoryId: 'cat_exp_shopping',
      occurredAt: DateTime(2026, 3, 28, 15, 0).millisecondsSinceEpoch,
      bizDate: '2026-03-28',
      payee: '测试网店',
    );
    await controller.recordRefund(
      operationId: 'ref_apr',
      originalTxId: expRes.outcome.data.transaction.id,
      amountCents: 3000,
      accountId: 'acc_bank',
      refundedAt: DateTime(2026, 4, 2, 10, 0).millisecondsSinceEpoch,
      refundEntryDate: '2026-04-02',
    );

    final marSummary = (await client.queryMonthlySummary(yearMonth: '2026-03')).data;
    final aprSummary = (await client.queryMonthlySummary(yearMonth: '2026-04')).data;
    expect(marSummary.netExpenseCents, 7000);
    expect(aprSummary.netExpenseCents, 0);
    expect(aprSummary.ordinaryIncomeCents, 0);
    expect(aprSummary.refundInflowTotalCents, 3000);

    // 超额退款（剩余可退 70.00，尝试退 71.00）被严格拒绝。
    await expectLater(
      () => controller.recordRefund(
        operationId: 'ref_over',
        originalTxId: expRes.outcome.data.transaction.id,
        amountCents: 7100,
        accountId: 'acc_bank',
        refundedAt: DateTime(2026, 4, 3, 10, 0).millisecondsSinceEpoch,
        refundEntryDate: '2026-04-03',
      ),
      throwsA(
        isA<V2BridgeException>().having((e) => e.isValidationError, 'validation', isTrue),
      ),
    );
    controller.dispose();
  });

  testWidgets('账户期初余额严格拒绝负数与三位小数，不静默破坏旧账（T15 / M4-①）', (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 15, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 15, 12, 0),
    );
    await controller.initialize();
    final initialAccountCount = controller.accounts.length;

    await tester.pumpWidget(
      MaterialApp(home: V2AccountsPage(controller: controller)),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('v2_add_account_btn')));
    await tester.pumpAndSettle();

    await tester.enterText(find.byKey(const Key('v2_account_name_input')), '测试储蓄卡');
    await tester.enterText(
      find.byKey(const Key('v2_account_initial_balance_input')),
      '12.345',
    );
    await tester.tap(find.byKey(const Key('v2_account_save_btn')));
    await tester.pumpAndSettle();
    expect(find.textContaining('期初余额格式无效'), findsOneWidget);
    expect(controller.accounts.length, initialAccountCount);

    await tester.enterText(
      find.byKey(const Key('v2_account_initial_balance_input')),
      '-5',
    );
    await tester.tap(find.byKey(const Key('v2_account_save_btn')));
    await tester.pumpAndSettle();
    expect(find.textContaining('期初余额格式无效'), findsOneWidget);
    expect(controller.accounts.length, initialAccountCount);

    await tester.enterText(
      find.byKey(const Key('v2_account_initial_balance_input')),
      '100.50',
    );
    await tester.tap(find.byKey(const Key('v2_account_save_btn')));
    await tester.pumpAndSettle();

    expect(controller.accounts.length, initialAccountCount + 1);
    expect(controller.accountOverview?.verifiedTotalBalanceCents, 10050);
    controller.dispose();
  });

  testWidgets('预算管理生效且主框架切回前台不触发任何额外写入', (tester) async {
    final client = InMemoryLedgerV2Client(
      clock: () => DateTime(2026, 3, 15, 12, 0),
    );
    final controller = LedgerV2Controller(
      client,
      nowProvider: () => DateTime(2026, 3, 15, 12, 0),
    );
    await controller.initialize();

    await tester.pumpWidget(
      MaterialApp(home: V2BudgetsPage(controller: controller)),
    );
    await tester.pumpAndSettle();

    await tester.tap(find.byKey(const Key('v2_total_budget_tile')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byKey(const Key('v2_budget_amount_input')), '1000.00');
    await tester.tap(find.byKey(const Key('v2_budget_save_btn')));
    await tester.pumpAndSettle();

    expect(controller.monthlySummary?.totalBudgetCents, 100000);
    expect(find.textContaining('预算 ¥1000.00'), findsOneWidget);

    // 切到主框架并模拟切回前台：只做查询刷新，绝不触发任何写操作。
    await tester.pumpWidget(
      MaterialApp(home: V2HomeShell(controller: controller)),
    );
    await tester.pumpAndSettle();
    final writesBefore =
        client.callLog.where((m) => m.startsWith('record') || m.startsWith('upsert')).length;

    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();

    final writesAfter =
        client.callLog.where((m) => m.startsWith('record') || m.startsWith('upsert')).length;
    expect(writesAfter, writesBefore);
    controller.dispose();
  });
}
