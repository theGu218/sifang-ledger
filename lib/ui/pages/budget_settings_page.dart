import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';

/// 月度总预算与分类预算设置页
class BudgetSettingsPage extends StatefulWidget {
  const BudgetSettingsPage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<BudgetSettingsPage> createState() => _BudgetSettingsPageState();
}

class _BudgetSettingsPageState extends State<BudgetSettingsPage> {
  Map<int, int> _budgetMap = {};
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final ctrl = widget.controller;
    final budgets = await ctrl.repository.getBudgetsForMonth(
      ctrl.selectedYear,
      ctrl.selectedMonth,
    );
    if (!mounted) return;
    setState(() {
      _budgetMap = {for (final b in budgets) b.categoryId: b.amountCents};
      _loading = false;
    });
  }

  Future<void> _editBudget({
    required int categoryId,
    required String title,
  }) async {
    final currentCents = _budgetMap[categoryId];
    final textCtrl = TextEditingController(
      text: currentCents != null ? MoneyFormat.formatYuan(currentCents) : '',
    );

    final result = await showDialog<int?>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('设置$title'),
        content: TextField(
          controller: textCtrl,
          autofocus: true,
          keyboardType: const TextInputType.numberWithOptions(decimal: true),
          decoration: const InputDecoration(
            labelText: '预算金额（元）',
            prefixText: '¥ ',
            hintText: '留空或填 0 代表取消预算',
          ),
        ),
        actions: [
          if (currentCents != null)
            TextButton(
              onPressed: () => Navigator.of(ctx).pop(0),
              child: const Text('清除预算'),
            ),
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(null),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () {
              final raw = textCtrl.text.trim();
              if (raw.isEmpty || raw == '0' || raw == '0.0' || raw == '0.00') {
                Navigator.of(ctx).pop(0);
                return;
              }
              final cents = MoneyFormat.parsePositiveYuanToCents(raw);
              if (cents == null) {
                ScaffoldMessenger.of(ctx).showSnackBar(
                  const SnackBar(content: Text('请输入合法的金额（最多两位小数）')),
                );
                return;
              }
              Navigator.of(ctx).pop(cents);
            },
            child: const Text('保存'),
          ),
        ],
      ),
    );

    textCtrl.dispose();
    if (result == null) return;
    await widget.controller.setBudget(
      categoryId: categoryId,
      amountCents: result,
    );
    await _load();
  }

  @override
  Widget build(BuildContext context) {
    final ctrl = widget.controller;
    final totalBudget = _budgetMap[0];
    final expenseCats = ctrl.expenseCategories;
    final ymLabel = '${ctrl.selectedYear}年${ctrl.selectedMonth}月';

    return Scaffold(
      appBar: AppBar(title: Text('$ymLabel预算设置')),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : ListView(
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
              children: [
                Card(
                  elevation: 0,
                  color: Theme.of(context)
                      .colorScheme
                      .primaryContainer
                      .withValues(alpha: 0.5),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: ListTile(
                    leading: const Icon(Icons.flag_rounded),
                    title: const Text(
                      '月度总预算',
                      style: TextStyle(fontWeight: FontWeight.w700),
                    ),
                    subtitle: Text(
                      totalBudget != null
                          ? '当前设定：${MoneyFormat.formatCurrency(totalBudget)}'
                          : '未设置（点击设定后首页将显示进度预警）',
                    ),
                    trailing: const Icon(Icons.edit_rounded),
                    onTap: () => _editBudget(categoryId: 0, title: '月度总预算'),
                  ),
                ),
                const SizedBox(height: 18),
                Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 4),
                  child: Text(
                    '分类独立预算（选填）',
                    style: Theme.of(context).textTheme.titleSmall?.copyWith(
                          fontWeight: FontWeight.w700,
                        ),
                  ),
                ),
                const SizedBox(height: 8),
                Card(
                  elevation: 0,
                  color: Theme.of(context).colorScheme.surfaceContainerLow,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: Column(
                    children: [
                      for (var i = 0; i < expenseCats.length; i++) ...[
                        if (i > 0) const Divider(height: 1, indent: 60),
                        Builder(
                          builder: (context) {
                            final cat = expenseCats[i];
                            final cents = _budgetMap[cat.id];
                            final color = Color(cat.colorValue);
                            return ListTile(
                              leading: CircleAvatar(
                                backgroundColor: color.withValues(alpha: 0.16),
                                child: Icon(
                                  IconRegistry.resolve(cat.iconName),
                                  color: color,
                                  size: 20,
                                ),
                              ),
                              title: Text(cat.name),
                              trailing: Text(
                                cents != null
                                    ? MoneyFormat.formatCurrency(cents)
                                    : '未设置',
                                style: TextStyle(
                                  fontWeight: cents != null
                                      ? FontWeight.w700
                                      : FontWeight.normal,
                                  color: cents != null
                                      ? Theme.of(context).colorScheme.primary
                                      : Theme.of(context).colorScheme.outline,
                                ),
                              ),
                              onTap: () => _editBudget(
                                categoryId: cat.id!,
                                title: '「${cat.name}」预算',
                              ),
                            );
                          },
                        ),
                      ],
                    ],
                  ),
                ),
              ],
            ),
    );
  }
}
