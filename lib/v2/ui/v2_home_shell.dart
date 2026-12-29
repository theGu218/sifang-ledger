import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_accounts_page.dart';
import 'package:sifang_ledger/v2/ui/v2_budgets_page.dart';
import 'package:sifang_ledger/v2/ui/v2_categories_rules_page.dart';
import 'package:sifang_ledger/v2/ui/v2_record_page.dart';

/// 新版账本主框架：三标签「首页｜明细｜管理」，先过启动门禁再进入日常视图。
class V2HomeShell extends StatefulWidget {
  const V2HomeShell({
    super.key,
    required this.controller,
    this.homeBuilder,
    this.transactionsBuilder,
    this.manageBuilder,
    this.upgradeRecoveryBuilder,
  });

  final LedgerV2Controller controller;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      homeBuilder;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      transactionsBuilder;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      manageBuilder;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      upgradeRecoveryBuilder;

  @override
  State<V2HomeShell> createState() => _V2HomeShellState();
}

class _V2HomeShellState extends State<V2HomeShell> with WidgetsBindingObserver {
  int _tabIndex = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.controller.addListener(_onChanged);
    widget.controller.initialize();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    widget.controller.removeListener(_onChanged);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && widget.controller.isReady) {
      // 切回前台仅刷新快照，绝不重放任何历史表单提交。
      widget.controller.refreshAll();
    }
  }

  void _onChanged() {
    if (mounted) setState(() {});
  }

  Future<void> _openRecord() async {
    await Navigator.push<void>(
      context,
      MaterialPageRoute<void>(
        builder: (_) => V2RecordPage(controller: widget.controller),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    if (c.initializing && c.startupDecision == null) {
      return const Scaffold(
        body: Center(child: CircularProgressIndicator()),
      );
    }
    if (c.startupError != null && c.startupDecision == null) {
      return Scaffold(
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(24),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Text('账本启动检查失败：${c.startupError}'),
                const SizedBox(height: 12),
                FilledButton(
                  onPressed: () => c.initialize(),
                  child: const Text('重试'),
                ),
              ],
            ),
          ),
        ),
      );
    }
    if (!c.isReady) {
      if (widget.upgradeRecoveryBuilder != null) {
        return widget.upgradeRecoveryBuilder!(context, c);
      }
      return _DefaultStartupGateView(controller: c);
    }

    final pages = <Widget>[
      widget.homeBuilder?.call(context, c) ??
          _Step1OverviewHome(controller: c, onRecord: _openRecord),
      widget.transactionsBuilder?.call(context, c) ??
          _Step1TransactionsList(controller: c, onRecord: _openRecord),
      widget.manageBuilder?.call(context, c) ?? _Step1ManagePage(controller: c),
    ];

    return Scaffold(
      body: Column(
        children: [
          if (c.pendingRefreshWarning != null)
            MaterialBanner(
              content: Text(c.pendingRefreshWarning!),
              actions: [
                TextButton(
                  onPressed: () => c.refreshAll(),
                  child: const Text('重新刷新'),
                ),
                TextButton(
                  onPressed: c.clearPendingRefreshWarning,
                  child: const Text('知道了'),
                ),
              ],
            ),
          Expanded(child: IndexedStack(index: _tabIndex, children: pages)),
        ],
      ),
      floatingActionButton: _tabIndex < 2
          ? FloatingActionButton.extended(
              key: const Key('v2_fab_record'),
              onPressed: _openRecord,
              icon: const Icon(Icons.add_rounded),
              label: const Text('记一笔'),
            )
          : null,
      bottomNavigationBar: NavigationBar(
        selectedIndex: _tabIndex,
        onDestinationSelected: (idx) => setState(() => _tabIndex = idx),
        destinations: const [
          NavigationDestination(
            icon: Icon(Icons.pie_chart_outline_rounded),
            selectedIcon: Icon(Icons.pie_chart_rounded),
            label: '首页',
          ),
          NavigationDestination(
            icon: Icon(Icons.receipt_long_outlined),
            selectedIcon: Icon(Icons.receipt_long_rounded),
            label: '明细',
          ),
          NavigationDestination(
            icon: Icon(Icons.tune_rounded),
            selectedIcon: Icon(Icons.tune_rounded),
            label: '管理',
          ),
        ],
      ),
    );
  }
}

class _DefaultStartupGateView extends StatelessWidget {
  const _DefaultStartupGateView({required this.controller});
  final LedgerV2Controller controller;

  @override
  Widget build(BuildContext context) {
    final decision = controller.startupDecision;
    return Scaffold(
      appBar: AppBar(title: const Text('私房记账 · 安全门禁')),
      body: Padding(
        padding: const EdgeInsets.all(20),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              decision?.mode.label ?? '待处理',
              style: Theme.of(context).textTheme.titleLarge,
            ),
            const SizedBox(height: 8),
            Text(decision?.message ?? ''),
            if (decision?.unrecoveredScopeHint != null) ...[
              const SizedBox(height: 8),
              Text(decision!.unrecoveredScopeHint!),
            ],
            const SizedBox(height: 16),
            FilledButton(
              onPressed: () => controller.initialize(),
              child: const Text('重新检查'),
            ),
          ],
        ),
      ),
    );
  }
}

class _Step1OverviewHome extends StatelessWidget {
  const _Step1OverviewHome({required this.controller, required this.onRecord});
  final LedgerV2Controller controller;
  final VoidCallback onRecord;

  @override
  Widget build(BuildContext context) {
    final summary = controller.monthlySummary;
    final overview = controller.accountOverview;
    return Scaffold(
      appBar: AppBar(title: Text('首页 · ${controller.selectedMonth}')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Text('本月净消费'),
                  const SizedBox(height: 4),
                  Text(
                    V2Money.formatCents(summary?.netExpenseCents ?? 0),
                    style: Theme.of(context).textTheme.headlineMedium,
                  ),
                  const SizedBox(height: 6),
                  Text(
                    '已核实账户余额 ${V2Money.formatCents(overview?.verifiedTotalBalanceCents ?? 0)}',
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              ActionChip(
                label: const Text('账户与余额'),
                onPressed: () => Navigator.push<void>(
                  context,
                  MaterialPageRoute<void>(
                    builder: (_) => V2AccountsPage(controller: controller),
                  ),
                ),
              ),
              ActionChip(
                label: const Text('月度预算'),
                onPressed: () => Navigator.push<void>(
                  context,
                  MaterialPageRoute<void>(
                    builder: (_) => V2BudgetsPage(controller: controller),
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _Step1TransactionsList extends StatelessWidget {
  const _Step1TransactionsList({
    required this.controller,
    required this.onRecord,
  });
  final LedgerV2Controller controller;
  final VoidCallback onRecord;

  @override
  Widget build(BuildContext context) {
    final page = controller.transactionPage;
    return Scaffold(
      appBar: AppBar(title: Text('明细 · ${controller.selectedMonth}')),
      body: page == null || page.items.isEmpty
          ? const Center(child: Text('本月暂无记录，点击右下角「记一笔」开始'))
          : ListView.builder(
              padding: const EdgeInsets.all(12),
              itemCount: page.items.length,
              itemBuilder: (_, i) {
                final item = page.items[i];
                final tx = item.transaction;
                return Card(
                  child: ListTile(
                    title: Text(
                      tx.payee.isNotEmpty
                          ? tx.payee
                          : (item.categoryName ?? tx.kind.label),
                    ),
                    subtitle: Text(
                      '${tx.bizDate} · ${tx.kind.label} · ${tx.status.label}',
                    ),
                    trailing: Text(V2Money.formatCents(tx.amountCents)),
                    onTap: () => showV2TransactionDetailSheet(
                      context: context,
                      controller: controller,
                      item: item,
                    ),
                  ),
                );
              },
            ),
    );
  }
}

class _Step1ManagePage extends StatelessWidget {
  const _Step1ManagePage({required this.controller});
  final LedgerV2Controller controller;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('管理')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Card(
            child: Column(
              children: [
                ListTile(
                  leading: const Icon(Icons.account_balance_wallet_outlined),
                  title: const Text('账户与余额'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2AccountsPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.pie_chart_outline),
                  title: const Text('月度预算'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2BudgetsPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.category_outlined),
                  title: const Text('分类管理'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2CategoriesPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.auto_fix_high_outlined),
                  title: const Text('私人记忆本'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2PayeeRulesPage(controller: controller),
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}
