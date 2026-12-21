import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/pages/add_edit_transaction_page.dart';
import 'package:sifang_ledger/ui/pages/transactions_page.dart';

/// 主界面底部导航容器
class HomeShell extends StatefulWidget {
  const HomeShell({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> {
  int _tabIndex = 0;

  @override
  void initState() {
    super.initState();
    widget.controller.refresh();
  }

  Future<void> _openAddTransaction() async {
    await Navigator.of(context).push(
      MaterialPageRoute<bool>(
        builder: (_) => AddEditTransactionPage(controller: widget.controller),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.controller,
      builder: (context, _) {
        final pages = [
          TransactionsPage(controller: widget.controller),
          const _PendingModulePlaceholder(
            icon: Icons.pie_chart_rounded,
            title: '钱花哪儿了',
            description: '月度分类占比、收款方排行榜与按天趋势图正在接入中',
          ),
          const _PendingModulePlaceholder(
            icon: Icons.tune_rounded,
            title: '账户与管理',
            description: '预算设置、分类账户管理、CSV 导出与本地备份正在接入中',
          ),
        ];

        return Scaffold(
          body: IndexedStack(index: _tabIndex, children: pages),
          floatingActionButton: _tabIndex == 0
              ? FloatingActionButton.extended(
                  key: const Key('fab_add_tx'),
                  onPressed: _openAddTransaction,
                  icon: const Icon(Icons.add_rounded),
                  label: const Text('记一笔'),
                )
              : null,
          bottomNavigationBar: NavigationBar(
            selectedIndex: _tabIndex,
            onDestinationSelected: (idx) => setState(() => _tabIndex = idx),
            destinations: const [
              NavigationDestination(
                icon: Icon(Icons.receipt_long_outlined),
                selectedIcon: Icon(Icons.receipt_long_rounded),
                label: '明细',
              ),
              NavigationDestination(
                icon: Icon(Icons.pie_chart_outline_rounded),
                selectedIcon: Icon(Icons.pie_chart_rounded),
                label: '钱花哪儿了',
              ),
              NavigationDestination(
                icon: Icon(Icons.settings_outlined),
                selectedIcon: Icon(Icons.settings_rounded),
                label: '管理',
              ),
            ],
          ),
        );
      },
    );
  }
}

class _PendingModulePlaceholder extends StatelessWidget {
  const _PendingModulePlaceholder({
    required this.icon,
    required this.title,
    required this.description,
  });

  final IconData icon;
  final String title;
  final String description;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text(title), centerTitle: true),
      body: Center(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Icon(icon, size: 56, color: Theme.of(context).colorScheme.primary),
              const SizedBox(height: 12),
              Text(title, style: Theme.of(context).textTheme.titleLarge),
              const SizedBox(height: 8),
              Text(description, textAlign: TextAlign.center),
            ],
          ),
        ),
      ),
    );
  }
}
