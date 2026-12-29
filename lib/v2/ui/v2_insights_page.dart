import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_accounts_page.dart';
import 'package:sifang_ledger/v2/ui/v2_budgets_page.dart';
import 'package:sifang_ledger/v2/ui/v2_review_center_page.dart';
import 'package:sifang_ledger/v2/ui/v2_transactions_page.dart';

/// 首页「钱花哪儿了」洞察页（M4 步骤 ③，覆盖 T13 / T14 / R06）。
///
/// 信息顺序严格对齐设计方案第 6.1 节：
/// 1. 本月至今总额与上月同期对比（含短月边界与无可比数据说明）；
/// 2. 分类变化与分类占比 / 预算已用（严格分开标注，绝不混淆）；
/// 3. 商家排行（按本期净消费排序，平台与未知商家独立标记，全部可下钻）；
/// 4. 每日趋势与快捷入口（待核对 / 账户 / 预算）。
class V2InsightsPage extends StatefulWidget {
  const V2InsightsPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2InsightsPage> createState() => _V2InsightsPageState();
}

class _V2InsightsPageState extends State<V2InsightsPage> {
  String? _selectedCategoryIdForMerchants;
  bool _filterUncategorizedMerchants = false;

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

  void _openDrilldown({
    required String title,
    required List<String> txIds,
    String? subtitle,
  }) {
    Navigator.push<void>(
      context,
      MaterialPageRoute<void>(
        builder: (_) => V2DrilldownTransactionsPage(
          controller: widget.controller,
          title: title,
          subtitle: subtitle,
          txIds: txIds,
        ),
      ),
    );
  }

  String _formatDeltaPhrase(int deltaCents) {
    if (deltaCents == 0) return '与上月同期持平';
    final verb = deltaCents > 0 ? '多' : '少';
    return '比上月同期$verb ${V2Money.formatCents(deltaCents.abs())}';
  }

  String _formatPercent(double ratio) {
    final pct = ratio * 100;
    if ((pct - pct.roundToDouble()).abs() < 0.05) {
      return '${pct.round()}%';
    }
    return '${pct.toStringAsFixed(1)}%';
  }

  String? _buildFactualExplanation(V2MonthToDateComparison mtd) {
    if (!mtd.hasComparisonData || mtd.categoryDiffs.isEmpty) return null;
    final movers = mtd.categoryDiffs.where((c) => c.deltaCents != 0).take(3).toList();
    if (movers.isEmpty) return '各分类合计与上月同期持平。';
    final parts = movers.map((c) {
      final sign = c.deltaCents > 0 ? '+' : '-';
      return '${c.categoryName} $sign${V2Money.formatCents(c.deltaCents.abs())}';
    }).join('，');

    // 仅引用账本可核对的事实：指出最大变动分类里的头号商家贡献（不重复累加）。
    final topCat = movers.first;
    final topMerch = topCat.merchantDiffs
        .where((m) =>
            (topCat.deltaCents > 0 && m.deltaCents > 0) ||
            (topCat.deltaCents < 0 && m.deltaCents < 0))
        .toList()
      ..sort((a, b) => b.deltaCents.abs().compareTo(a.deltaCents.abs()));
    if (topMerch.isNotEmpty) {
      final m = topMerch.first;
      final dirWord = m.deltaCents > 0 ? '增加' : '减少';
      return '$parts。${topCat.categoryName}$dirWord的 '
          '${V2Money.formatCents(topCat.deltaCents.abs())} 里，'
          '${V2Money.formatCents(m.deltaCents.abs())} 来自${m.displayName}（已含在该分类内）。';
    }
    return '$parts。';
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final summary = c.monthlySummary;
    final mtd = c.mtdComparison;
    final mode = c.insightsMode;
    final ym = c.selectedMonth;
    final isMtd = mode == V2InsightsPeriodMode.monthToDate;

    return Scaffold(
      appBar: AppBar(
        title: const Text('私房记账'),
        actions: [
          IconButton(
            key: const Key('v2_insights_prev_month'),
            tooltip: '上个月',
            icon: const Icon(Icons.chevron_left_rounded),
            onPressed: () {
              _selectedCategoryIdForMerchants = null;
              _filterUncategorizedMerchants = false;
              c.setSelectedMonth(V2Dates.shiftYearMonth(ym, -1));
            },
          ),
          Center(
            child: Text(
              ym,
              key: const Key('v2_insights_selected_month'),
              style: const TextStyle(fontWeight: FontWeight.w600),
            ),
          ),
          IconButton(
            key: const Key('v2_insights_next_month'),
            tooltip: '下个月',
            icon: const Icon(Icons.chevron_right_rounded),
            onPressed: () {
              _selectedCategoryIdForMerchants = null;
              _filterUncategorizedMerchants = false;
              c.setSelectedMonth(V2Dates.shiftYearMonth(ym, 1));
            },
          ),
        ],
      ),
      body: RefreshIndicator(
        onRefresh: () => c.refreshAll(),
        child: ListView(
          padding: const EdgeInsets.fromLTRB(16, 12, 16, 96),
          children: [
            // 本月至今 / 整月视图切换
            SegmentedButton<V2InsightsPeriodMode>(
              key: const Key('v2_insights_period_segment'),
              segments: const [
                ButtonSegment(
                  value: V2InsightsPeriodMode.monthToDate,
                  label: Text('本月至今'),
                ),
                ButtonSegment(
                  value: V2InsightsPeriodMode.fullMonth,
                  label: Text('整月视图'),
                ),
              ],
              selected: {mode},
              onSelectionChanged: (s) => c.setInsightsPeriodMode(s.first),
            ),
            const SizedBox(height: 12),

            if (c.loadingInsights && summary == null)
              const Padding(
                padding: EdgeInsets.all(32),
                child: Center(child: CircularProgressIndicator()),
              )
            else if (c.insightsError != null)
              Card(
                color: Theme.of(context).colorScheme.errorContainer,
                child: ListTile(
                  title: Text('洞察加载失败：${c.insightsError}'),
                  trailing: FilledButton.tonal(
                    key: const Key('v2_insights_retry_btn'),
                    onPressed: () => c.refreshInsights(),
                    child: const Text('重试'),
                  ),
                ),
              )
            else ...[
              // 1. 头部核心消费与对比卡片
              if (isMtd && mtd != null)
                _buildMtdHeroCard(context, mtd)
              else if (summary != null)
                _buildFullMonthHeroCard(context, summary),

              const SizedBox(height: 12),

              // 快捷入口行（待核对 / 账户 / 预算）
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  ActionChip(
                    key: const Key('v2_home_review_chip'),
                    avatar: const Icon(Icons.fact_check_outlined, size: 18),
                    label: Text('待核对（${c.openReviewCount}）'),
                    onPressed: () => Navigator.push<void>(
                      context,
                      MaterialPageRoute<void>(
                        builder: (_) => V2ReviewCenterPage(controller: c),
                      ),
                    ),
                  ),
                  ActionChip(
                    key: const Key('v2_home_accounts_chip'),
                    avatar: const Icon(Icons.account_balance_wallet_outlined, size: 18),
                    label: Text(
                      '账户 ${V2Money.formatCents(c.accountOverview?.verifiedTotalBalanceCents ?? 0)}',
                    ),
                    onPressed: () => Navigator.push<void>(
                      context,
                      MaterialPageRoute<void>(
                        builder: (_) => V2AccountsPage(controller: c),
                      ),
                    ),
                  ),
                  ActionChip(
                    key: const Key('v2_home_budgets_chip'),
                    avatar: const Icon(Icons.track_changes_outlined, size: 18),
                    label: Text(
                      summary?.totalBudgetCents == null
                          ? '设置预算'
                          : '预算已用 ${_formatPercent(summary!.totalBudgetUsageRatio ?? 0)}',
                    ),
                    onPressed: () => Navigator.push<void>(
                      context,
                      MaterialPageRoute<void>(
                        builder: (_) => V2BudgetsPage(controller: c),
                      ),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 14),

              // 2. 分类明细（MTD 显示环比差额；整月显示占比与预算已用分开标注）
              if (isMtd && mtd != null) ...[
                _buildMtdCategoriesCard(context, mtd, summary),
              ] else if (summary != null) ...[
                _buildFullMonthCategoriesCard(context, summary),
              ],
              const SizedBox(height: 14),

              // 3. 商家排行（按本期净消费排序，平台与未知商家分开标，全部可下钻）
              if (isMtd && mtd != null)
                _buildMtdMerchantsCard(context, mtd)
              else if (summary != null)
                _buildFullMonthMerchantsCard(context, summary),

              // 4. 每日消费趋势（整月与 MTD 均可核对每日净支出并下钻）
              if (summary != null && summary.dailyExpenses.isNotEmpty) ...[
                const SizedBox(height: 14),
                _buildDailyTrendCard(context, summary),
              ],
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildMtdHeroCard(BuildContext context, V2MonthToDateComparison mtd) {
    final explanation = _buildFactualExplanation(mtd);
    final allCurrentIds =
        mtd.allMerchantDiffs.expand((m) => m.currentTransactionIds).toList();
    return Card(
      key: const Key('v2_mtd_hero_card'),
      child: InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: allCurrentIds.isEmpty
            ? null
            : () => _openDrilldown(
                  title: '本月至今全部支出',
                  subtitle: '${mtd.currentStartDate} 至 ${mtd.currentEndDate}',
                  txIds: allCurrentIds,
                ),
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '本月至今（${mtd.currentStartDate} 至 ${mtd.currentEndDate}）',
                style: Theme.of(context).textTheme.bodySmall,
              ),
              const SizedBox(height: 6),
              Text(
                '本月已花 ${V2Money.formatCents(mtd.currentNetExpenseCents)}',
                key: const Key('v2_mtd_total_text'),
                style: Theme.of(context)
                    .textTheme
                    .headlineSmall
                    ?.copyWith(fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 6),
              if (!mtd.hasComparisonData)
                Text(
                  '暂无同期数据（上月对照期：${mtd.previousStartDate} 至 ${mtd.previousEndDate}）',
                  key: const Key('v2_mtd_no_comparison_text'),
                  style: Theme.of(context).textTheme.bodyMedium,
                )
              else
                Text(
                  '${_formatDeltaPhrase(mtd.deltaCents)}（对比 ${mtd.previousStartDate} 至 ${mtd.previousEndDate}：${V2Money.formatCents(mtd.previousNetExpenseCents)}）',
                  key: const Key('v2_mtd_delta_text'),
                  style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                        fontWeight: FontWeight.w600,
                      ),
                ),
              if (mtd.daysDiffer) ...[
                const SizedBox(height: 6),
                Text(
                  '边界提示：上月较短，比较期截到 ${mtd.previousEndDate}（两期天数不同）',
                  key: const Key('v2_mtd_days_differ_text'),
                  style: Theme.of(context).textTheme.bodySmall?.copyWith(
                        color: Theme.of(context).colorScheme.primary,
                      ),
                ),
              ],
              if (explanation != null) ...[
                const SizedBox(height: 8),
                Text(
                  explanation,
                  key: const Key('v2_mtd_explanation_text'),
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildFullMonthHeroCard(BuildContext context, V2MonthlySummary s) {
    return Card(
      key: const Key('v2_full_month_hero_card'),
      child: InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: s.expenseDetails.isEmpty
            ? null
            : () => _openDrilldown(
                  title: '${s.yearMonth} 整月支出明细',
                  subtitle: '${s.startDate} 至 ${s.endDate}',
                  txIds: s.expenseDetails.map((e) => e.transaction.id).toList(),
                ),
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '整月视图（${s.startDate} 至 ${s.endDate}）',
                style: Theme.of(context).textTheme.bodySmall,
              ),
              const SizedBox(height: 6),
              Text(
                '净消费 ${V2Money.formatCents(s.netExpenseCents)}',
                key: const Key('v2_full_month_net_text'),
                style: Theme.of(context)
                    .textTheme
                    .headlineSmall
                    ?.copyWith(fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 4),
              Text(
                '毛消费 ${V2Money.formatCents(s.grossExpenseCents)} · '
                '已退抵扣 ${V2Money.formatCents(s.refundedExpenseCents)} · '
                '普通收入 ${V2Money.formatCents(s.ordinaryIncomeCents)}',
                style: Theme.of(context).textTheme.bodySmall,
              ),
              if (s.refundInflowTotalCents > 0) ...[
                const SizedBox(height: 4),
                Text(
                  '本月退款到账流入 ${V2Money.formatCents(s.refundInflowTotalCents)}（不计普通收入）',
                  style: Theme.of(context).textTheme.bodySmall,
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildMtdCategoriesCard(
    BuildContext context,
    V2MonthToDateComparison mtd,
    V2MonthlySummary? summary,
  ) {
    final summaryByCat = <String?, V2CategoryExpenseSummary>{
      for (final c in summary?.categories ?? const <V2CategoryExpenseSummary>[])
        c.categoryId: c,
    };
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              '分类消费与变化（点击下钻两期明细）',
              style: TextStyle(fontWeight: FontWeight.bold),
            ),
            const SizedBox(height: 8),
            if (mtd.categoryDiffs.isEmpty)
              const Text('本期与上月同期均暂无支出')
            else
              for (final item in mtd.categoryDiffs) ...[
                Builder(
                  builder: (_) {
                    final fullCat = summaryByCat[item.categoryId];
                    final shareRatio = mtd.currentNetExpenseCents > 0
                        ? item.currentNetExpenseCents /
                            mtd.currentNetExpenseCents
                        : null;
                    final txIds = [
                      ...item.merchantDiffs
                          .expand((m) => m.currentTransactionIds),
                      ...item.merchantDiffs
                          .expand((m) => m.previousTransactionIds),
                    ];
                    return ListTile(
                      key: Key(
                        'v2_cat_row_${item.categoryId ?? 'uncategorized'}',
                      ),
                      contentPadding: EdgeInsets.zero,
                      title: Text(item.categoryName),
                      subtitle: Text(
                        [
                          if (shareRatio != null)
                            '消费占比 ${_formatPercent(shareRatio)}',
                          if (fullCat?.budgetCents != null &&
                              fullCat?.budgetUsageRatio != null)
                            '预算已用 ${_formatPercent(fullCat!.budgetUsageRatio!)}（预算 ${V2Money.formatCents(fullCat.budgetCents!)}）',
                          if (mtd.hasComparisonData)
                            '上月同期 ${V2Money.formatCents(item.previousNetExpenseCents)}',
                        ].join(' · '),
                      ),
                      trailing: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        crossAxisAlignment: CrossAxisAlignment.end,
                        children: [
                          Text(
                            V2Money.formatCents(item.currentNetExpenseCents),
                            style: const TextStyle(fontWeight: FontWeight.w600),
                          ),
                          if (mtd.hasComparisonData)
                            Text(
                              V2Money.formatCents(
                                item.deltaCents,
                                showPlus: true,
                              ),
                              style: Theme.of(context).textTheme.bodySmall,
                            ),
                        ],
                      ),
                      onTap: () {
                        setState(() {
                          _selectedCategoryIdForMerchants = item.categoryId;
                          _filterUncategorizedMerchants =
                              item.categoryId == null;
                        });
                        if (txIds.isNotEmpty) {
                          _openDrilldown(
                            title: '${item.categoryName} · 构成明细',
                            subtitle:
                                '本期 ${V2Money.formatCents(item.currentNetExpenseCents)}',
                            txIds: txIds,
                          );
                        }
                      },
                    );
                  },
                ),
              ],
          ],
        ),
      ),
    );
  }

  Widget _buildFullMonthCategoriesCard(
    BuildContext context,
    V2MonthlySummary s,
  ) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              '整月分类汇总（占比与预算已用分开标注）',
              style: TextStyle(fontWeight: FontWeight.bold),
            ),
            const SizedBox(height: 8),
            if (s.categories.isEmpty)
              const Text('本月暂无支出')
            else
              for (final cat in s.categories)
                ListTile(
                  key: Key(
                    'v2_full_cat_row_${cat.categoryId ?? 'uncategorized'}',
                  ),
                  contentPadding: EdgeInsets.zero,
                  title: Text('${cat.categoryName}（${cat.expenseCount} 笔）'),
                  subtitle: Text(
                    [
                      if (cat.expenseShareRatio != null)
                        '消费占比 ${_formatPercent(cat.expenseShareRatio!)}',
                      if (cat.budgetCents != null &&
                          cat.budgetUsageRatio != null)
                        '预算已用 ${_formatPercent(cat.budgetUsageRatio!)}（预算 ${V2Money.formatCents(cat.budgetCents!)}）',
                    ].join(' · '),
                  ),
                  trailing: Text(
                    V2Money.formatCents(cat.netExpenseCents),
                    style: const TextStyle(fontWeight: FontWeight.w600),
                  ),
                  onTap: () {
                    final ids = s.expenseDetails
                        .where((e) => e.transaction.categoryId == cat.categoryId)
                        .map((e) => e.transaction.id)
                        .toList();
                    _openDrilldown(
                      title: '${s.yearMonth} · ${cat.categoryName}',
                      txIds: ids,
                    );
                  },
                ),
          ],
        ),
      ),
    );
  }

  Widget _buildMtdMerchantsCard(
    BuildContext context,
    V2MonthToDateComparison mtd,
  ) {
    List<V2MerchantComparisonItem> list = mtd.allMerchantDiffs;
    String scopeLabel = '全部商家';
    if (_selectedCategoryIdForMerchants != null ||
        _filterUncategorizedMerchants) {
      final matched = mtd.categoryDiffs.where(
        (c) => _filterUncategorizedMerchants
            ? c.categoryId == null
            : c.categoryId == _selectedCategoryIdForMerchants,
      );
      if (matched.isNotEmpty) {
        list = matched.first.merchantDiffs;
        scopeLabel = matched.first.categoryName;
      }
    }
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    '商家排行（$scopeLabel）',
                    style: const TextStyle(fontWeight: FontWeight.bold),
                  ),
                ),
                if (scopeLabel != '全部商家')
                  TextButton(
                    onPressed: () => setState(() {
                      _selectedCategoryIdForMerchants = null;
                      _filterUncategorizedMerchants = false;
                    }),
                    child: const Text('看全部商家'),
                  ),
              ],
            ),
            if (list.isEmpty)
              const Padding(
                padding: EdgeInsets.only(top: 6),
                child: Text('暂无商家支出'),
              )
            else
              for (final m in list)
                ListTile(
                  key: Key('v2_merchant_row_${m.merchantKey}'),
                  contentPadding: EdgeInsets.zero,
                  title: Row(
                    children: [
                      Flexible(
                        child: Text(
                          m.displayName,
                          overflow: TextOverflow.ellipsis,
                        ),
                      ),
                      if (m.kind != V2MerchantKind.namedMerchant) ...[
                        const SizedBox(width: 6),
                        Chip(
                          label: Text(
                            m.kind.label,
                            style: const TextStyle(fontSize: 11),
                          ),
                          visualDensity: VisualDensity.compact,
                        ),
                      ],
                    ],
                  ),
                  subtitle: Text(
                    '本期 ${m.currentExpenseCount} 笔'
                    '${mtd.hasComparisonData ? ' · 上月同期 ${V2Money.formatCents(m.previousNetExpenseCents)}（${m.previousExpenseCount} 笔）' : ''}',
                  ),
                  trailing: Column(
                    mainAxisAlignment: MainAxisAlignment.center,
                    crossAxisAlignment: CrossAxisAlignment.end,
                    children: [
                      Text(
                        V2Money.formatCents(m.currentNetExpenseCents),
                        style: const TextStyle(fontWeight: FontWeight.w600),
                      ),
                      if (mtd.hasComparisonData)
                        Text(
                          V2Money.formatCents(m.deltaCents, showPlus: true),
                          style: Theme.of(context).textTheme.bodySmall,
                        ),
                    ],
                  ),
                  onTap: () => _openDrilldown(
                    title: '${m.displayName} · 消费明细',
                    subtitle: '本期 ${m.currentExpenseCount} 笔',
                    txIds: [
                      ...m.currentTransactionIds,
                      ...m.previousTransactionIds,
                    ],
                  ),
                ),
          ],
        ),
      ),
    );
  }

  Widget _buildFullMonthMerchantsCard(
    BuildContext context,
    V2MonthlySummary s,
  ) {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              '整月商家排行（点击核对明细）',
              style: TextStyle(fontWeight: FontWeight.bold),
            ),
            const SizedBox(height: 6),
            if (s.merchants.isEmpty)
              const Text('本月暂无商家消费')
            else
              for (final m in s.merchants)
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  title: Row(
                    children: [
                      Flexible(child: Text(m.displayName)),
                      if (m.kind != V2MerchantKind.namedMerchant) ...[
                        const SizedBox(width: 6),
                        Chip(
                          label: Text(
                            m.kind.label,
                            style: const TextStyle(fontSize: 11),
                          ),
                          visualDensity: VisualDensity.compact,
                        ),
                      ],
                    ],
                  ),
                  subtitle: Text('${m.expenseCount} 笔'),
                  trailing: Text(
                    V2Money.formatCents(m.netExpenseCents),
                    style: const TextStyle(fontWeight: FontWeight.w600),
                  ),
                  onTap: () => _openDrilldown(
                    title: '${s.yearMonth} · ${m.displayName}',
                    txIds: m.transactionIds,
                  ),
                ),
          ],
        ),
      ),
    );
  }

  Widget _buildDailyTrendCard(BuildContext context, V2MonthlySummary s) {
    final maxDaily = s.dailyExpenses.fold<int>(
      1,
      (m, d) => d.netExpenseCents > m ? d.netExpenseCents : m,
    );
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              '每日消费趋势（点击某日下钻）',
              style: TextStyle(fontWeight: FontWeight.bold),
            ),
            const SizedBox(height: 8),
            for (final d in s.dailyExpenses)
              InkWell(
                onTap: () {
                  final ids = s.expenseDetails
                      .where((e) => e.transaction.bizDate == d.date)
                      .map((e) => e.transaction.id)
                      .toList();
                  _openDrilldown(title: '${d.date} 当日消费', txIds: ids);
                },
                child: Padding(
                  padding: const EdgeInsets.symmetric(vertical: 5),
                  child: Row(
                    children: [
                      SizedBox(
                        width: 86,
                        child: Text(
                          d.date,
                          style: Theme.of(context).textTheme.bodySmall,
                        ),
                      ),
                      Expanded(
                        child: LinearProgressIndicator(
                          value: (d.netExpenseCents / maxDaily).clamp(0.0, 1.0),
                        ),
                      ),
                      const SizedBox(width: 10),
                      Text(
                        '${V2Money.formatCents(d.netExpenseCents)} (${d.expenseCount}笔)',
                        style: Theme.of(context).textTheme.bodySmall,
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
