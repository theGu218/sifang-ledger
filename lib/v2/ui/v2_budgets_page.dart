import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 月度总预算与分类预算管理页。
class V2BudgetsPage extends StatefulWidget {
  const V2BudgetsPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2BudgetsPage> createState() => _V2BudgetsPageState();
}

class _V2BudgetsPageState extends State<V2BudgetsPage> {
  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_onChanged);
  }

  @override
  void dispose() {
    widget.controller.removeListener(_onChanged);
    super.dispose();
  }

  void _onChanged() {
    if (mounted) setState(() {});
  }

  Future<void> _editBudget({
    required String categoryId,
    required String title,
    int? currentAmountCents,
  }) async {
    final ctrl = TextEditingController(
      text: currentAmountCents == null
          ? ''
          : (currentAmountCents / 100).toStringAsFixed(2),
    );
    String? errorText;
    var submitting = false;
    final opId = widget.controller.generateOperationId('upsert_budget');

    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          title: Text('设置${widget.controller.selectedMonth} · $title'),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              TextField(
                key: const Key('v2_budget_amount_input'),
                controller: ctrl,
                keyboardType:
                    const TextInputType.numberWithOptions(decimal: true),
                decoration: const InputDecoration(
                  labelText: '预算金额（元）',
                  hintText: '例如：1500.00',
                ),
              ),
              if (errorText != null) ...[
                const SizedBox(height: 8),
                Text(
                  errorText!,
                  style: TextStyle(
                    color: Theme.of(ctx).colorScheme.error,
                    fontSize: 13,
                  ),
                ),
              ],
            ],
          ),
          actions: [
            if (currentAmountCents != null)
              TextButton(
                onPressed: submitting
                    ? null
                    : () async {
                        setLocal(() => submitting = true);
                        try {
                          await widget.controller.runIdempotentAction(
                            operationId: widget.controller
                                .generateOperationId('del_budget'),
                            execute: (c) =>
                                widget.controller.client.deleteBudget(
                              ctx: c,
                              yearMonth: widget.controller.selectedMonth,
                              categoryId: categoryId,
                            ),
                          );
                          if (ctx.mounted) Navigator.pop(ctx);
                        } catch (e) {
                          setLocal(() {
                            submitting = false;
                            errorText = e is V2BridgeException
                                ? e.message
                                : e.toString();
                          });
                        }
                      },
                child: const Text('清除预算'),
              ),
            TextButton(
              onPressed: submitting ? null : () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              key: const Key('v2_budget_save_btn'),
              onPressed: submitting
                  ? null
                  : () async {
                      final cents =
                          V2Money.parsePositiveYuanToCents(ctrl.text);
                      if (cents == null) {
                        setLocal(() => errorText = '请输入大于 0 的预算金额（最多两位小数）');
                        return;
                      }
                      setLocal(() {
                        errorText = null;
                        submitting = true;
                      });
                      try {
                        await widget.controller.runIdempotentAction(
                          operationId: opId,
                          execute: (c) => widget.controller.client.upsertBudget(
                            ctx: c,
                            yearMonth: widget.controller.selectedMonth,
                            categoryId: categoryId,
                            amountCents: cents,
                          ),
                        );
                        if (ctx.mounted) Navigator.pop(ctx);
                      } catch (e) {
                        setLocal(() {
                          submitting = false;
                          errorText =
                              e is V2BridgeException ? e.message : e.toString();
                        });
                      }
                    },
              child: Text(submitting ? '保存中...' : '保存'),
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final ym = widget.controller.selectedMonth;
    final budgetMap = <String, V2Budget>{
      for (final b in widget.controller.budgets) b.categoryId: b,
    };
    final summary = widget.controller.monthlySummary;
    final spentByCat = <String, int>{
      for (final c in summary?.categories ?? const <V2CategoryExpenseSummary>[])
        if (c.categoryId != null) c.categoryId!: c.netExpenseCents,
    };
    final totalBudget = budgetMap[kV2TotalBudgetCategoryId];
    final totalNet = summary?.netExpenseCents ?? 0;

    return Scaffold(
      appBar: AppBar(
        title: const Text('月度预算'),
        actions: [
          IconButton(
            tooltip: '上个月',
            icon: const Icon(Icons.chevron_left_rounded),
            onPressed: () => widget.controller
                .setSelectedMonth(V2Dates.shiftYearMonth(ym, -1)),
          ),
          Center(
            child: Text(
              ym,
              style: const TextStyle(fontWeight: FontWeight.w600),
            ),
          ),
          IconButton(
            tooltip: '下个月',
            icon: const Icon(Icons.chevron_right_rounded),
            onPressed: () => widget.controller
                .setSelectedMonth(V2Dates.shiftYearMonth(ym, 1)),
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Card(
            child: ListTile(
              key: const Key('v2_total_budget_tile'),
              title: const Text('本月总预算'),
              subtitle: totalBudget == null
                  ? const Text('未设置总预算（点击设置）')
                  : Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const SizedBox(height: 6),
                        Text(
                          '本月净消费 ${V2Money.formatCents(totalNet)} / '
                          '预算 ${V2Money.formatCents(totalBudget.amountCents)} '
                          '（预算已用 ${((totalNet / totalBudget.amountCents) * 100).toStringAsFixed(0)}%）',
                        ),
                        const SizedBox(height: 6),
                        LinearProgressIndicator(
                          value: (totalNet / totalBudget.amountCents)
                              .clamp(0.0, 1.0),
                        ),
                      ],
                    ),
              trailing: const Icon(Icons.edit_outlined),
              onTap: () => _editBudget(
                categoryId: kV2TotalBudgetCategoryId,
                title: '本月总预算',
                currentAmountCents: totalBudget?.amountCents,
              ),
            ),
          ),
          const SizedBox(height: 12),
          Text(
            '支出分类预算（转账本金不占消费预算）',
            style: Theme.of(context).textTheme.labelMedium,
          ),
          const SizedBox(height: 8),
          for (final cat in widget.controller.activeExpenseCategories) ...[
            Builder(
              builder: (_) {
                final b = budgetMap[cat.id];
                final spent = spentByCat[cat.id] ?? 0;
                final ratio =
                    b != null && b.amountCents > 0 ? spent / b.amountCents : null;
                return Card(
                  child: ListTile(
                    leading: CircleAvatar(
                      backgroundColor:
                          Color(cat.colorValue).withValues(alpha: 0.16),
                      foregroundColor: Color(cat.colorValue),
                      child: Icon(IconRegistry.resolve(cat.iconName)),
                    ),
                    title: Text(cat.name),
                    subtitle: b == null
                        ? Text('本月净消费 ${V2Money.formatCents(spent)} · 未设预算')
                        : Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Text(
                                '已花 ${V2Money.formatCents(spent)} / '
                                '预算 ${V2Money.formatCents(b.amountCents)}'
                                '${ratio == null ? '' : '（预算已用 ${(ratio * 100).toStringAsFixed(0)}%）'}',
                              ),
                              if (ratio != null) ...[
                                const SizedBox(height: 4),
                                LinearProgressIndicator(
                                  value: ratio.clamp(0.0, 1.0),
                                ),
                              ],
                            ],
                          ),
                    trailing: const Icon(Icons.edit_outlined, size: 20),
                    onTap: () => _editBudget(
                      categoryId: cat.id,
                      title: '${cat.name}预算',
                      currentAmountCents: b?.amountCents,
                    ),
                  ),
                );
              },
            ),
          ],
        ],
      ),
    );
  }
}
