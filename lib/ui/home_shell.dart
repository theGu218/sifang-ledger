import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/pages/add_edit_transaction_page.dart';
import 'package:sifang_ledger/ui/pages/insights_page.dart';
import 'package:sifang_ledger/ui/pages/manage_page.dart';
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
          InsightsPage(controller: widget.controller),
          ManagePage(controller: widget.controller),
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
