import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/ui/pages/add_edit_transaction_page.dart';
import 'package:sifang_ledger/ui/pages/auto_capture_settings_page.dart';
import 'package:sifang_ledger/ui/widgets/month_switcher.dart';

/// 流水明细首页：月度收支概览 + 预算预警 + 搜索筛选 + 按天分组账单
class TransactionsPage extends StatefulWidget {
  const TransactionsPage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<TransactionsPage> createState() => _TransactionsPageState();
}

class _TransactionsPageState extends State<TransactionsPage> {
  final TextEditingController _searchCtrl = TextEditingController();

  @override
  void dispose() {
    _searchCtrl.dispose();
    super.dispose();
  }

  Future<void> _openFilterSheet() async {
    final ctrl = widget.controller;
    TransactionType? tempType = ctrl.filterType;
    int? tempCatId = ctrl.filterCategoryId;
    int? tempAccId = ctrl.filterAccountId;

    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      builder: (ctx) {
        return StatefulBuilder(
          builder: (ctx, setModalState) {
            final cats = tempType == null
                ? ctrl.allCategories
                : (tempType == TransactionType.expense
                    ? ctrl.expenseCategories
                    : ctrl.incomeCategories);
            return SafeArea(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 16, 16, 20),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    Row(
                      mainAxisAlignment: MainAxisAlignment.spaceBetween,
                      children: [
                        Text(
                          '筛选明细',
                          style: Theme.of(ctx).textTheme.titleMedium?.copyWith(
                                fontWeight: FontWeight.bold,
                              ),
                        ),
                        TextButton(
                          onPressed: () {
                            setModalState(() {
                              tempType = null;
                              tempCatId = null;
                              tempAccId = null;
                            });
                          },
                          child: const Text('重置'),
                        ),
                      ],
                    ),
                    const SizedBox(height: 10),
                    const Text('收支类型', style: TextStyle(fontWeight: FontWeight.w600)),
                    const SizedBox(height: 8),
                    Wrap(
                      spacing: 8,
                      children: [
                        ChoiceChip(
                          label: const Text('全部'),
                          selected: tempType == null,
                          onSelected: (_) => setModalState(() {
                            tempType = null;
                            tempCatId = null;
                          }),
                        ),
                        ChoiceChip(
                          label: const Text('支出'),
                          selected: tempType == TransactionType.expense,
                          onSelected: (_) => setModalState(() {
                            tempType = TransactionType.expense;
                            tempCatId = null;
                          }),
                        ),
                        ChoiceChip(
                          label: const Text('收入'),
                          selected: tempType == TransactionType.income,
                          onSelected: (_) => setModalState(() {
                            tempType = TransactionType.income;
                            tempCatId = null;
                          }),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    const Text('分类', style: TextStyle(fontWeight: FontWeight.w600)),
                    const SizedBox(height: 8),
                    ConstrainedBox(
                      constraints: const BoxConstraints(maxHeight: 150),
                      child: SingleChildScrollView(
                        child: Wrap(
                          spacing: 8,
                          runSpacing: 6,
                          children: [
                            ChoiceChip(
                              label: const Text('全部分类'),
                              selected: tempCatId == null,
                              onSelected: (_) =>
                                  setModalState(() => tempCatId = null),
                            ),
                            ...cats.map(
                              (c) => ChoiceChip(
                                label: Text(c.name),
                                selected: tempCatId == c.id,
                                onSelected: (_) =>
                                    setModalState(() => tempCatId = c.id),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                    const SizedBox(height: 12),
                    const Text('账户', style: TextStyle(fontWeight: FontWeight.w600)),
                    const SizedBox(height: 8),
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: [
                        ChoiceChip(
                          label: const Text('全部账户'),
                          selected: tempAccId == null,
                          onSelected: (_) =>
                              setModalState(() => tempAccId = null),
                        ),
                        ...ctrl.accounts.map(
                          (a) => ChoiceChip(
                            label: Text(a.name),
                            selected: tempAccId == a.id,
                            onSelected: (_) =>
                                setModalState(() => tempAccId = a.id),
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 18),
                    FilledButton(
                      onPressed: () {
                        Navigator.of(ctx).pop();
                        ctrl.setFilters(
                          type: tempType,
                          categoryId: tempCatId,
                          accountId: tempAccId,
                          clearType: tempType == null,
                          clearCategory: tempCatId == null,
                          clearAccount: tempAccId == null,
                        );
                      },
                      child: const Text('应用筛选'),
                    ),
                  ],
                ),
              ),
            );
          },
        );
      },
    );
  }

  @override
  Widget build(BuildContext context) {
    final ctrl = widget.controller;
    final summary = ctrl.monthlySummary;
    final colorScheme = Theme.of(context).colorScheme;

    // 按日期分组（yyyy-MM-dd）
    final grouped = <String, List<TransactionDetail>>{};
    final dayKeyFmt = DateFormat('yyyy-MM-dd');
    for (final detail in ctrl.transactions) {
      final key = dayKeyFmt.format(detail.transaction.occurredAt);
      grouped.putIfAbsent(key, () => []).add(detail);
    }
    final dayKeys = grouped.keys.toList();

    return Scaffold(
      appBar: AppBar(
        title: MonthSwitcher(
          year: ctrl.selectedYear,
          month: ctrl.selectedMonth,
          onPrevious: () => ctrl.shiftMonth(-1),
          onNext: () => ctrl.shiftMonth(1),
          onJumpToCurrent: ctrl.jumpToCurrentMonth,
        ),
        centerTitle: true,
        actions: [
          IconButton(
            tooltip: '截屏一键识图记账',
            icon: const Icon(Icons.document_scanner_outlined),
            onPressed: () =>
                ScreenshotCaptureHelper.pickImageAndRecognize(context, ctrl),
          ),
        ],
      ),
      body: RefreshIndicator(
        onRefresh: ctrl.refresh,
        child: ListView(
          padding: const EdgeInsets.fromLTRB(16, 4, 16, 96),
          children: [
            if (summary != null) _MonthlyOverviewCard(summary: summary),
            const SizedBox(height: 12),

            // 搜索框与筛选按钮
            Row(
              children: [
                Expanded(
                  child: TextField(
                    controller: _searchCtrl,
                    decoration: InputDecoration(
                      hintText: '搜收款方或备注（如：食堂、奶茶）',
                      prefixIcon: const Icon(Icons.search_rounded),
                      suffixIcon: _searchCtrl.text.isNotEmpty
                          ? IconButton(
                              icon: const Icon(Icons.close_rounded),
                              onPressed: () {
                                _searchCtrl.clear();
                                ctrl.setSearchKeyword('');
                              },
                            )
                          : null,
                      isDense: true,
                      border: OutlineInputBorder(
                        borderRadius: BorderRadius.circular(24),
                      ),
                    ),
                    onChanged: (v) {
                      setState(() {});
                      ctrl.setSearchKeyword(v);
                    },
                  ),
                ),
                const SizedBox(width: 8),
                IconButton.filledTonal(
                  tooltip: '多条件筛选',
                  onPressed: _openFilterSheet,
                  icon: Badge(
                    isLabelVisible: ctrl.filterType != null ||
                        ctrl.filterCategoryId != null ||
                        ctrl.filterAccountId != null,
                    child: const Icon(Icons.tune_rounded),
                  ),
                ),
              ],
            ),

            if (ctrl.hasActiveFilters) ...[
              const SizedBox(height: 8),
              Row(
                children: [
                  Text(
                    '当前已启用筛选（共 ${ctrl.transactions.length} 笔）',
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: colorScheme.primary,
                        ),
                  ),
                  const Spacer(),
                  TextButton(
                    onPressed: () {
                      _searchCtrl.clear();
                      ctrl.clearAllFilters();
                    },
                    child: const Text('清空筛选'),
                  ),
                ],
              ),
            ],
            const SizedBox(height: 12),

            if (ctrl.loading)
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 48),
                child: Center(child: CircularProgressIndicator()),
              )
            else if (dayKeys.isEmpty)
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 56),
                child: Column(
                  children: [
                    Icon(
                      Icons.receipt_long_rounded,
                      size: 56,
                      color: colorScheme.outline,
                    ),
                    const SizedBox(height: 12),
                    Text(
                      ctrl.hasActiveFilters ? '没有符合筛选条件的账单' : '本月还没有记账记录',
                      style: Theme.of(context).textTheme.titleMedium?.copyWith(
                            color: colorScheme.onSurfaceVariant,
                          ),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      '点右下角「记一笔」，马上开始记录你的花销',
                      style: Theme.of(context).textTheme.bodySmall?.copyWith(
                            color: colorScheme.outline,
                          ),
                    ),
                  ],
                ),
              )
            else
              for (final dayKey in dayKeys)
                _DayTransactionGroup(
                  dayItems: grouped[dayKey]!,
                  onTapItem: (detail) async {
                    await Navigator.of(context).push(
                      MaterialPageRoute<bool>(
                        builder: (_) => AddEditTransactionPage(
                          controller: ctrl,
                          initialDetail: detail,
                        ),
                      ),
                    );
                  },
                ),
          ],
        ),
      ),
    );
  }
}

class _MonthlyOverviewCard extends StatelessWidget {
  const _MonthlyOverviewCard({required this.summary});

  final MonthlySummary summary;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final budgetRatio = summary.budgetUsageRatio;

    Color budgetColor = colorScheme.primary;
    String? budgetHint;
    if (budgetRatio != null && summary.totalBudgetCents != null) {
      final remaining = summary.totalBudgetCents! - summary.totalExpenseCents;
      if (summary.isOverBudget) {
        budgetColor = colorScheme.error;
        budgetHint = '已超支 ${MoneyFormat.formatCurrency(remaining.abs())}';
      } else if (budgetRatio >= 0.8) {
        budgetColor = Colors.orange.shade700;
        budgetHint = '预算偏紧 · 剩余 ${MoneyFormat.formatCurrency(remaining)}';
      } else {
        budgetHint = '剩余预算 ${MoneyFormat.formatCurrency(remaining)}';
      }
    }

    return Card(
      elevation: 0,
      color: colorScheme.primaryContainer.withValues(alpha: 0.55),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(20)),
      child: Padding(
        padding: const EdgeInsets.all(18),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '本月支出',
              style: Theme.of(context).textTheme.labelLarge?.copyWith(
                    color: colorScheme.onPrimaryContainer,
                  ),
            ),
            const SizedBox(height: 4),
            Text(
              MoneyFormat.formatCurrency(summary.totalExpenseCents),
              style: Theme.of(context).textTheme.headlineMedium?.copyWith(
                    fontWeight: FontWeight.w800,
                    color: colorScheme.onPrimaryContainer,
                  ),
            ),
            const SizedBox(height: 12),
            Row(
              children: [
                Expanded(
                  child: _MiniStat(
                    label: '本月收入',
                    value: MoneyFormat.formatCurrency(summary.totalIncomeCents),
                  ),
                ),
                Expanded(
                  child: _MiniStat(
                    label: '本月结余',
                    value: MoneyFormat.formatCurrency(summary.balanceCents),
                  ),
                ),
                Expanded(
                  child: _MiniStat(
                    label: '日均支出',
                    value: MoneyFormat.formatCurrency(
                      summary.dailyAverageExpenseCents,
                    ),
                  ),
                ),
              ],
            ),
            if (budgetRatio != null && summary.totalBudgetCents != null) ...[
              const SizedBox(height: 14),
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(
                    '月度预算 ${MoneyFormat.formatCurrency(summary.totalBudgetCents!)}',
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
                  Text(
                    budgetHint!,
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: budgetColor,
                          fontWeight: FontWeight.w700,
                        ),
                  ),
                ],
              ),
              const SizedBox(height: 6),
              ClipRRect(
                borderRadius: BorderRadius.circular(6),
                child: LinearProgressIndicator(
                  value: budgetRatio.clamp(0.0, 1.0),
                  minHeight: 7,
                  color: budgetColor,
                  backgroundColor: colorScheme.surface.withValues(alpha: 0.7),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _MiniStat extends StatelessWidget {
  const _MiniStat({required this.label, required this.value});

  final String label;
  final String value;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          label,
          style: Theme.of(context).textTheme.labelSmall?.copyWith(
                color: Theme.of(context).colorScheme.onSurfaceVariant,
              ),
        ),
        const SizedBox(height: 2),
        Text(
          value,
          style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                fontWeight: FontWeight.w700,
              ),
        ),
      ],
    );
  }
}

class _DayTransactionGroup extends StatelessWidget {
  const _DayTransactionGroup({
    required this.dayItems,
    required this.onTapItem,
  });

  final List<TransactionDetail> dayItems;
  final ValueChanged<TransactionDetail> onTapItem;

  static const _weekdays = ['一', '二', '三', '四', '五', '六', '日'];

  @override
  Widget build(BuildContext context) {
    final firstDate = dayItems.first.transaction.occurredAt;
    final weekday = _weekdays[firstDate.weekday - 1];
    final dayExpense = dayItems
        .where((e) => e.transaction.type == TransactionType.expense)
        .fold<int>(0, (sum, e) => sum + e.transaction.amountCents);
    final dayIncome = dayItems
        .where((e) => e.transaction.type == TransactionType.income)
        .fold<int>(0, (sum, e) => sum + e.transaction.amountCents);
    final timeFmt = DateFormat('HH:mm');
    final colorScheme = Theme.of(context).colorScheme;

    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Card(
        elevation: 0,
        color: colorScheme.surfaceContainerLow,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
        child: Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(14, 10, 14, 8),
              child: Row(
                children: [
                  Text(
                    '${firstDate.month}月${firstDate.day}日 周$weekday',
                    style: Theme.of(context).textTheme.labelLarge?.copyWith(
                          fontWeight: FontWeight.w700,
                        ),
                  ),
                  const Spacer(),
                  if (dayExpense > 0)
                    Text(
                      '支 ${MoneyFormat.formatYuan(dayExpense)}',
                      style: Theme.of(context).textTheme.labelMedium?.copyWith(
                            color: colorScheme.onSurfaceVariant,
                          ),
                    ),
                  if (dayExpense > 0 && dayIncome > 0) const SizedBox(width: 10),
                  if (dayIncome > 0)
                    Text(
                      '收 ${MoneyFormat.formatYuan(dayIncome)}',
                      style: Theme.of(context).textTheme.labelMedium?.copyWith(
                            color: colorScheme.primary,
                          ),
                    ),
                ],
              ),
            ),
            const Divider(height: 1),
            for (var i = 0; i < dayItems.length; i++) ...[
              if (i > 0) const Divider(height: 1, indent: 64),
              Builder(
                builder: (context) {
                  final detail = dayItems[i];
                  final tx = detail.transaction;
                  final catColor = Color(detail.category.colorValue);
                  final titleText = tx.payee.isNotEmpty
                      ? tx.payee
                      : detail.category.name;
                  final subtitleParts = <String>[
                    if (tx.payee.isNotEmpty) detail.category.name,
                    detail.account.name,
                    timeFmt.format(tx.occurredAt),
                    if (tx.note.isNotEmpty) tx.note,
                  ];
                  final isExpense = tx.type == TransactionType.expense;

                  return ListTile(
                    onTap: () => onTapItem(detail),
                    leading: CircleAvatar(
                      backgroundColor: catColor.withValues(alpha: 0.16),
                      child: Icon(
                        IconRegistry.resolve(detail.category.iconName),
                        color: catColor,
                        size: 20,
                      ),
                    ),
                    title: Text(
                      titleText,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontWeight: FontWeight.w600),
                    ),
                    subtitle: Text(
                      subtitleParts.join(' · '),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                    trailing: Text(
                      '${isExpense ? '-' : '+'}${MoneyFormat.formatYuan(tx.amountCents)}',
                      style: Theme.of(context).textTheme.titleMedium?.copyWith(
                            fontWeight: FontWeight.w700,
                            color: isExpense
                                ? colorScheme.onSurface
                                : colorScheme.primary,
                          ),
                    ),
                  );
                },
              ),
            ],
          ],
        ),
      ),
    );
  }
}
