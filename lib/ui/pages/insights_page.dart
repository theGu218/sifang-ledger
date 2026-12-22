import 'package:fl_chart/fl_chart.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/ui/pages/filtered_transactions_page.dart';
import 'package:sifang_ledger/ui/widgets/month_switcher.dart';

/// 「钱花哪儿了」月度归纳总结页：分类占比 + 收款方排行榜 + 每日消费趋势
class InsightsPage extends StatefulWidget {
  const InsightsPage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<InsightsPage> createState() => _InsightsPageState();
}

class _InsightsPageState extends State<InsightsPage> {
  int _touchedPieIndex = -1;
  bool _showAllPayees = false;

  void _openCategoryDetail(CategorySummary item) {
    final ctrl = widget.controller;
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => FilteredTransactionsPage(
          controller: ctrl,
          title: '${item.category.name}明细',
          subtitle: '${ctrl.selectedYear}年${ctrl.selectedMonth}月 · ${item.category.name}支出',
          filter: TransactionFilter(
            year: ctrl.selectedYear,
            month: ctrl.selectedMonth,
            type: TransactionType.expense,
            categoryId: item.category.id,
          ),
        ),
      ),
    );
  }

  void _openPayeeDetail(PayeeSummary item) {
    final ctrl = widget.controller;
    Navigator.of(context).push(
      MaterialPageRoute<void>(
        builder: (_) => FilteredTransactionsPage(
          controller: ctrl,
          title: item.payeeName,
          subtitle:
              '${ctrl.selectedYear}年${ctrl.selectedMonth}月 · 花给「${item.payeeName}」的每一笔',
          filter: TransactionFilter(
            year: ctrl.selectedYear,
            month: ctrl.selectedMonth,
            type: TransactionType.expense,
            exactPayee: item.rawPayee,
          ),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final ctrl = widget.controller;
    final summary = ctrl.monthlySummary;
    final colorScheme = Theme.of(context).colorScheme;

    return Scaffold(
      appBar: AppBar(
        title: MonthSwitcher(
          year: ctrl.selectedYear,
          month: ctrl.selectedMonth,
          onPrevious: () {
            setState(() {
              _touchedPieIndex = -1;
              _showAllPayees = false;
            });
            ctrl.shiftMonth(-1);
          },
          onNext: () {
            setState(() {
              _touchedPieIndex = -1;
              _showAllPayees = false;
            });
            ctrl.shiftMonth(1);
          },
          onJumpToCurrent: () {
            setState(() {
              _touchedPieIndex = -1;
              _showAllPayees = false;
            });
            ctrl.jumpToCurrentMonth();
          },
        ),
        centerTitle: true,
      ),
      body: RefreshIndicator(
        onRefresh: ctrl.refresh,
        child: summary == null || ctrl.loading
            ? const Center(child: CircularProgressIndicator())
            : ListView(
                padding: const EdgeInsets.fromLTRB(16, 6, 16, 36),
                children: [
                  _SummaryHeaderCard(summary: summary),
                  const SizedBox(height: 16),
                  if (summary.totalExpenseCents == 0)
                    _EmptyInsightsHint(colorScheme: colorScheme)
                  else ...[
                    _CategoryBreakdownCard(
                      summary: summary,
                      touchedIndex: _touchedPieIndex,
                      onTouchIndex: (idx) =>
                          setState(() => _touchedPieIndex = idx),
                      onTapCategory: _openCategoryDetail,
                    ),
                    const SizedBox(height: 16),
                    _PayeeRankingCard(
                      summary: summary,
                      showAll: _showAllPayees,
                      onToggleShowAll: () =>
                          setState(() => _showAllPayees = !_showAllPayees),
                      onTapPayee: _openPayeeDetail,
                    ),
                    const SizedBox(height: 16),
                    _DailyTrendCard(summary: summary),
                  ],
                ],
              ),
      ),
    );
  }
}

class _SummaryHeaderCard extends StatelessWidget {
  const _SummaryHeaderCard({required this.summary});

  final MonthlySummary summary;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final ratio = summary.budgetUsageRatio;

    Color barColor = colorScheme.primary;
    String? statusText;
    if (ratio != null && summary.totalBudgetCents != null) {
      final left = summary.totalBudgetCents! - summary.totalExpenseCents;
      if (summary.isOverBudget) {
        barColor = colorScheme.error;
        statusText = '已超支 ${MoneyFormat.formatCurrency(left.abs())}';
      } else if (ratio >= 0.8) {
        barColor = Colors.orange.shade700;
        statusText = '剩余 ${MoneyFormat.formatCurrency(left)}（已用 ${(ratio * 100).toStringAsFixed(0)}%）';
      } else {
        statusText = '剩余 ${MoneyFormat.formatCurrency(left)}';
      }
    }

    return Card(
      elevation: 0,
      color: colorScheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.insights_rounded, color: colorScheme.primary, size: 20),
                const SizedBox(width: 6),
                Text(
                  '本月消费总览',
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
                const Spacer(),
                Text(
                  '共支出 ${summary.expenseCount} 笔',
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: colorScheme.onSurfaceVariant,
                      ),
                ),
              ],
            ),
            const SizedBox(height: 14),
            Row(
              children: [
                Expanded(
                  child: _StatColumn(
                    label: '总支出',
                    value: MoneyFormat.formatCurrency(summary.totalExpenseCents),
                    highlight: true,
                  ),
                ),
                Expanded(
                  child: _StatColumn(
                    label: '总收入',
                    value: MoneyFormat.formatCurrency(summary.totalIncomeCents),
                  ),
                ),
                Expanded(
                  child: _StatColumn(
                    label: '日均花费',
                    value: MoneyFormat.formatCurrency(
                      summary.dailyAverageExpenseCents,
                    ),
                  ),
                ),
              ],
            ),
            if (ratio != null && summary.totalBudgetCents != null) ...[
              const SizedBox(height: 14),
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(
                    '月度预算 ${MoneyFormat.formatCurrency(summary.totalBudgetCents!)}',
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
                  Text(
                    statusText!,
                    style: Theme.of(context).textTheme.bodySmall?.copyWith(
                          color: barColor,
                          fontWeight: FontWeight.w700,
                        ),
                  ),
                ],
              ),
              const SizedBox(height: 6),
              ClipRRect(
                borderRadius: BorderRadius.circular(6),
                child: LinearProgressIndicator(
                  value: ratio.clamp(0.0, 1.0),
                  minHeight: 7,
                  color: barColor,
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _StatColumn extends StatelessWidget {
  const _StatColumn({
    required this.label,
    required this.value,
    this.highlight = false,
  });

  final String label;
  final String value;
  final bool highlight;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(
          label,
          style: Theme.of(context).textTheme.labelSmall?.copyWith(
                color: colorScheme.onSurfaceVariant,
              ),
        ),
        const SizedBox(height: 4),
        Text(
          value,
          style: Theme.of(context).textTheme.titleMedium?.copyWith(
                fontWeight: FontWeight.w800,
                color: highlight ? colorScheme.primary : colorScheme.onSurface,
              ),
        ),
      ],
    );
  }
}

class _EmptyInsightsHint extends StatelessWidget {
  const _EmptyInsightsHint({required this.colorScheme});

  final ColorScheme colorScheme;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 48),
      child: Column(
        children: [
          Icon(
            Icons.donut_large_rounded,
            size: 60,
            color: colorScheme.outline,
          ),
          const SizedBox(height: 12),
          Text(
            '本月还没有支出记录',
            style: Theme.of(context).textTheme.titleMedium?.copyWith(
                  color: colorScheme.onSurfaceVariant,
                ),
          ),
          const SizedBox(height: 6),
          Text(
            '记上几笔消费后，这里会自动帮你算出钱花在什么上、花给谁最多',
            textAlign: TextAlign.center,
            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                  color: colorScheme.outline,
                ),
          ),
        ],
      ),
    );
  }
}

/// 卡片 1：花在什么上面了（分类环形图 + 可点击下钻排行榜）
class _CategoryBreakdownCard extends StatelessWidget {
  const _CategoryBreakdownCard({
    required this.summary,
    required this.touchedIndex,
    required this.onTouchIndex,
    required this.onTapCategory,
  });

  final MonthlySummary summary;
  final int touchedIndex;
  final ValueChanged<int> onTouchIndex;
  final ValueChanged<CategorySummary> onTapCategory;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final items = summary.categorySummaries;
    final activeItem = (touchedIndex >= 0 && touchedIndex < items.length)
        ? items[touchedIndex]
        : null;

    return Card(
      elevation: 0,
      color: colorScheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.pie_chart_rounded, color: colorScheme.primary, size: 20),
                const SizedBox(width: 6),
                Text(
                  '花在什么上面了',
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
                const Spacer(),
                Text(
                  '点分类看明细',
                  style: Theme.of(context).textTheme.labelSmall?.copyWith(
                        color: colorScheme.outline,
                      ),
                ),
              ],
            ),
            const SizedBox(height: 12),
            SizedBox(
              height: 196,
              child: Stack(
                alignment: Alignment.center,
                children: [
                  PieChart(
                    PieChartData(
                      centerSpaceRadius: 52,
                      sectionsSpace: 2,
                      pieTouchData: PieTouchData(
                        touchCallback: (event, response) {
                          if (!event.isInterestedForInteractions ||
                              response == null ||
                              response.touchedSection == null) {
                            onTouchIndex(-1);
                            return;
                          }
                          onTouchIndex(
                            response.touchedSection!.touchedSectionIndex,
                          );
                        },
                      ),
                      sections: [
                        for (var i = 0; i < items.length; i++)
                          PieChartSectionData(
                            value: items[i].totalCents.toDouble(),
                            color: Color(items[i].category.colorValue),
                            radius: i == touchedIndex ? 38 : 30,
                            title: items[i].ratio >= 0.08
                                ? '${(items[i].ratio * 100).toStringAsFixed(0)}%'
                                : '',
                            titleStyle: const TextStyle(
                              fontSize: 11,
                              fontWeight: FontWeight.bold,
                              color: Colors.white,
                            ),
                          ),
                      ],
                    ),
                  ),
                  Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        activeItem?.category.name ?? '总支出',
                        style: Theme.of(context).textTheme.labelSmall?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                            ),
                      ),
                      const SizedBox(height: 2),
                      Text(
                        MoneyFormat.formatCurrency(
                          activeItem?.totalCents ?? summary.totalExpenseCents,
                        ),
                        style: Theme.of(context).textTheme.titleSmall?.copyWith(
                              fontWeight: FontWeight.w800,
                            ),
                      ),
                      if (activeItem != null)
                        Text(
                          '${(activeItem.ratio * 100).toStringAsFixed(1)}%',
                          style: Theme.of(context).textTheme.labelSmall?.copyWith(
                                color: colorScheme.primary,
                              ),
                        ),
                    ],
                  ),
                ],
              ),
            ),
            const SizedBox(height: 12),
            for (var i = 0; i < items.length; i++) ...[
              if (i > 0) const Divider(height: 1),
              Builder(
                builder: (context) {
                  final item = items[i];
                  final catColor = Color(item.category.colorValue);
                  final pct = (item.ratio * 100).toStringAsFixed(1);
                  return InkWell(
                    borderRadius: BorderRadius.circular(12),
                    onTap: () => onTapCategory(item),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(vertical: 10),
                      child: Row(
                        children: [
                          CircleAvatar(
                            radius: 18,
                            backgroundColor: catColor.withValues(alpha: 0.16),
                            child: Icon(
                              IconRegistry.resolve(item.category.iconName),
                              color: catColor,
                              size: 18,
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  children: [
                                    Text(
                                      item.category.name,
                                      style: const TextStyle(
                                        fontWeight: FontWeight.w600,
                                      ),
                                    ),
                                    const SizedBox(width: 6),
                                    Text(
                                      '${item.count}笔 · $pct%',
                                      style: Theme.of(context)
                                          .textTheme
                                          .labelSmall
                                          ?.copyWith(
                                            color: colorScheme.onSurfaceVariant,
                                          ),
                                    ),
                                    if (item.isOverBudget) ...[
                                      const SizedBox(width: 6),
                                      Container(
                                        padding: const EdgeInsets.symmetric(
                                          horizontal: 6,
                                          vertical: 1,
                                        ),
                                        decoration: BoxDecoration(
                                          color: colorScheme.errorContainer,
                                          borderRadius:
                                              BorderRadius.circular(6),
                                        ),
                                        child: Text(
                                          '超预算',
                                          style: Theme.of(context)
                                              .textTheme
                                              .labelSmall
                                              ?.copyWith(
                                                color: colorScheme
                                                    .onErrorContainer,
                                                fontSize: 10,
                                              ),
                                        ),
                                      ),
                                    ],
                                  ],
                                ),
                                const SizedBox(height: 6),
                                ClipRRect(
                                  borderRadius: BorderRadius.circular(4),
                                  child: LinearProgressIndicator(
                                    value: item.ratio.clamp(0.0, 1.0),
                                    minHeight: 5,
                                    color: catColor,
                                    backgroundColor:
                                        colorScheme.surfaceContainerHighest,
                                  ),
                                ),
                              ],
                            ),
                          ),
                          const SizedBox(width: 12),
                          Text(
                            MoneyFormat.formatCurrency(item.totalCents),
                            style: const TextStyle(fontWeight: FontWeight.w700),
                          ),
                          const SizedBox(width: 2),
                          Icon(
                            Icons.chevron_right_rounded,
                            size: 18,
                            color: colorScheme.outline,
                          ),
                        ],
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

/// 卡片 2：每一笔钱花给谁了（收款方 / 商户消费排行榜 Top 榜）
class _PayeeRankingCard extends StatelessWidget {
  const _PayeeRankingCard({
    required this.summary,
    required this.showAll,
    required this.onToggleShowAll,
    required this.onTapPayee,
  });

  final MonthlySummary summary;
  final bool showAll;
  final VoidCallback onToggleShowAll;
  final ValueChanged<PayeeSummary> onTapPayee;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final allPayees = summary.payeeSummaries;
    final visible = showAll ? allPayees : allPayees.take(10).toList();

    return Card(
      elevation: 0,
      color: colorScheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  Icons.storefront_rounded,
                  color: colorScheme.primary,
                  size: 20,
                ),
                const SizedBox(width: 6),
                Text(
                  '钱都花给谁了（收款方排行）',
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
              ],
            ),
            const SizedBox(height: 4),
            Text(
              '点击任意收款方，可查看这个月在它这里消费的每一笔明细',
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: colorScheme.outline,
                  ),
            ),
            const SizedBox(height: 12),
            for (var i = 0; i < visible.length; i++) ...[
              if (i > 0) const Divider(height: 1),
              Builder(
                builder: (context) {
                  final item = visible[i];
                  final rank = i + 1;
                  final badgeColor = switch (rank) {
                    1 => const Color(0xFFE6A23C),
                    2 => const Color(0xFF909399),
                    3 => const Color(0xFFC47A53),
                    _ => colorScheme.surfaceContainerHighest,
                  };
                  final badgeTextColor =
                      rank <= 3 ? Colors.white : colorScheme.onSurfaceVariant;

                  return InkWell(
                    borderRadius: BorderRadius.circular(12),
                    onTap: () => onTapPayee(item),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(vertical: 10),
                      child: Row(
                        children: [
                          Container(
                            width: 28,
                            height: 28,
                            alignment: Alignment.center,
                            decoration: BoxDecoration(
                              color: badgeColor,
                              borderRadius: BorderRadius.circular(8),
                            ),
                            child: Text(
                              '$rank',
                              style: TextStyle(
                                color: badgeTextColor,
                                fontWeight: FontWeight.w800,
                                fontSize: 13,
                              ),
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  item.payeeName,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(
                                    fontWeight: FontWeight.w600,
                                  ),
                                ),
                                const SizedBox(height: 3),
                                Text(
                                  '${item.count} 笔 · 主要是「${item.topCategoryName}」 · 占 ${(item.ratio * 100).toStringAsFixed(1)}%',
                                  style: Theme.of(context)
                                      .textTheme
                                      .labelSmall
                                      ?.copyWith(
                                        color: colorScheme.onSurfaceVariant,
                                      ),
                                ),
                              ],
                            ),
                          ),
                          const SizedBox(width: 8),
                          Text(
                            MoneyFormat.formatCurrency(item.totalCents),
                            style: const TextStyle(fontWeight: FontWeight.w700),
                          ),
                          Icon(
                            Icons.chevron_right_rounded,
                            size: 18,
                            color: colorScheme.outline,
                          ),
                        ],
                      ),
                    ),
                  );
                },
              ),
            ],
            if (allPayees.length > 10) ...[
              const SizedBox(height: 6),
              Center(
                child: TextButton(
                  onPressed: onToggleShowAll,
                  child: Text(
                    showAll ? '收起排行' : '展开全部 ${allPayees.length} 个收款方',
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// 卡片 3：按天消费趋势柱状图
class _DailyTrendCard extends StatelessWidget {
  const _DailyTrendCard({required this.summary});

  final MonthlySummary summary;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final points = summary.dailyExpenses;
    DailyExpensePoint peak = points.first;
    for (final p in points) {
      if (p.expenseCents > peak.expenseCents) {
        peak = p;
      }
    }
    final maxYuan =
        peak.expenseCents <= 0 ? 10.0 : (peak.expenseCents / 100.0) * 1.18;

    return Card(
      elevation: 0,
      color: colorScheme.surfaceContainerLow,
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  Icons.bar_chart_rounded,
                  color: colorScheme.primary,
                  size: 20,
                ),
                const SizedBox(width: 6),
                Text(
                  '每日花钱走势',
                  style: Theme.of(context).textTheme.titleMedium?.copyWith(
                        fontWeight: FontWeight.w700,
                      ),
                ),
                const Spacer(),
                if (peak.expenseCents > 0)
                  Text(
                    '峰值：${peak.day}日 ${MoneyFormat.formatCurrency(peak.expenseCents)}',
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                          color: colorScheme.primary,
                          fontWeight: FontWeight.w600,
                        ),
                  ),
              ],
            ),
            const SizedBox(height: 18),
            SizedBox(
              height: 170,
              child: BarChart(
                BarChartData(
                  maxY: maxYuan,
                  gridData: FlGridData(
                    show: true,
                    drawVerticalLine: false,
                    horizontalInterval: maxYuan / 3,
                    getDrawingHorizontalLine: (_) => FlLine(
                      color: colorScheme.outlineVariant.withValues(alpha: 0.5),
                      strokeWidth: 0.8,
                    ),
                  ),
                  borderData: FlBorderData(show: false),
                  barTouchData: BarTouchData(
                    touchTooltipData: BarTouchTooltipData(
                      getTooltipItem: (group, groupIndex, rod, rodIndex) {
                        final day = group.x;
                        final cents = (rod.toY * 100).round();
                        return BarTooltipItem(
                          '$day日\n${MoneyFormat.formatCurrency(cents)}',
                          TextStyle(
                            color: colorScheme.onInverseSurface,
                            fontWeight: FontWeight.bold,
                            fontSize: 12,
                          ),
                        );
                      },
                    ),
                  ),
                  titlesData: FlTitlesData(
                    topTitles: const AxisTitles(
                      sideTitles: SideTitles(showTitles: false),
                    ),
                    rightTitles: const AxisTitles(
                      sideTitles: SideTitles(showTitles: false),
                    ),
                    leftTitles: AxisTitles(
                      sideTitles: SideTitles(
                        showTitles: true,
                        reservedSize: 40,
                        interval: maxYuan / 3,
                        getTitlesWidget: (value, meta) {
                          if (value == 0) return const SizedBox.shrink();
                          return Text(
                            '¥${value.toStringAsFixed(0)}',
                            style: TextStyle(
                              fontSize: 10,
                              color: colorScheme.onSurfaceVariant,
                            ),
                          );
                        },
                      ),
                    ),
                    bottomTitles: AxisTitles(
                      sideTitles: SideTitles(
                        showTitles: true,
                        reservedSize: 24,
                        getTitlesWidget: (value, meta) {
                          final day = value.toInt();
                          if (day != 1 &&
                              day % 5 != 0 &&
                              day != points.length) {
                            return const SizedBox.shrink();
                          }
                          return Padding(
                            padding: const EdgeInsets.only(top: 6),
                            child: Text(
                              '$day',
                              style: TextStyle(
                                fontSize: 10,
                                color: colorScheme.onSurfaceVariant,
                              ),
                            ),
                          );
                        },
                      ),
                    ),
                  ),
                  barGroups: [
                    for (final p in points)
                      BarChartGroupData(
                        x: p.day,
                        barRods: [
                          BarChartRodData(
                            toY: p.expenseCents / 100.0,
                            width: 6,
                            borderRadius: const BorderRadius.vertical(
                              top: Radius.circular(3),
                            ),
                            color: p.day == peak.day && p.expenseCents > 0
                                ? colorScheme.error
                                : colorScheme.primary,
                          ),
                        ],
                      ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
