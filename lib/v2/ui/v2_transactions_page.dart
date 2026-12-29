import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_record_page.dart';

/// 明细筛选与搜索页（M4 步骤 ③，覆盖 T14 / Section 6.2）。
///
/// 关键约束：
/// - 支持按来源（手记 / 账单导入 / 选图识图）、类型、状态、分类、关键词组合筛选；
/// - 当前筛选合计与全月总额严格分开标注；
/// - 新保存的记录若不在当前筛选下，展示「已保存，当前筛选下不可见」并提供一键查看；
/// - 切月与连续搜索均走控制器单调查询令牌，过期返回绝不覆盖最新查询；
/// - 查询失败立即退出加载并展示明确的重试按钮。
class V2TransactionsPage extends StatefulWidget {
  const V2TransactionsPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2TransactionsPage> createState() => _V2TransactionsPageState();
}

class _V2TransactionsPageState extends State<V2TransactionsPage> {
  late final TextEditingController _searchCtrl;

  @override
  void initState() {
    super.initState();
    _searchCtrl = TextEditingController(
      text: widget.controller.txFilter.keyword ?? '',
    );
    widget.controller.addListener(_onChanged);
  }

  @override
  void dispose() {
    widget.controller.removeListener(_onChanged);
    _searchCtrl.dispose();
    super.dispose();
  }

  void _onChanged() {
    if (!mounted) return;
    final currentKw = widget.controller.txFilter.keyword ?? '';
    if (_searchCtrl.text != currentKw && currentKw.isEmpty) {
      _searchCtrl.clear();
    }
    setState(() {});
  }

  void _applyFilter(V2TransactionQueryFilter next) {
    widget.controller.updateTransactionFilter(next);
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    final ym = c.selectedMonth;
    final filter = c.txFilter;
    final page = c.transactionPage;
    final summary = c.monthlySummary;
    final notice = c.savedOutsideFilterNotice;

    return Scaffold(
      appBar: AppBar(
        title: const Text('明细'),
        actions: [
          IconButton(
            key: const Key('v2_tx_prev_month'),
            tooltip: '上个月',
            icon: const Icon(Icons.chevron_left_rounded),
            onPressed: () => c.setSelectedMonth(V2Dates.shiftYearMonth(ym, -1)),
          ),
          Center(
            child: Text(
              ym,
              key: const Key('v2_tx_selected_month'),
              style: const TextStyle(fontWeight: FontWeight.w600),
            ),
          ),
          IconButton(
            key: const Key('v2_tx_next_month'),
            tooltip: '下个月',
            icon: const Icon(Icons.chevron_right_rounded),
            onPressed: () => c.setSelectedMonth(V2Dates.shiftYearMonth(ym, 1)),
          ),
        ],
      ),
      body: Column(
        children: [
          // 搜索栏与筛选芯片
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 4),
            child: TextField(
              key: const Key('v2_tx_search_input'),
              controller: _searchCtrl,
              decoration: InputDecoration(
                hintText: '搜索商家或备注（如：食堂、地铁）',
                prefixIcon: const Icon(Icons.search_rounded),
                suffixIcon: _searchCtrl.text.isNotEmpty
                    ? IconButton(
                        key: const Key('v2_tx_search_clear'),
                        icon: const Icon(Icons.clear_rounded),
                        onPressed: () {
                          _searchCtrl.clear();
                          _applyFilter(filter.copyWith(keyword: null));
                        },
                      )
                    : null,
                border: const OutlineInputBorder(),
                isDense: true,
              ),
              onChanged: (val) => _applyFilter(
                filter.copyWith(keyword: val.trim().isEmpty ? null : val.trim()),
              ),
            ),
          ),
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 6),
            child: Row(
              children: [
                FilterChip(
                  key: const Key('v2_filter_source_manual'),
                  label: const Text('手记'),
                  selected: filter.source == 'manual',
                  onSelected: (sel) => _applyFilter(
                    filter.copyWith(source: sel ? 'manual' : null),
                  ),
                ),
                const SizedBox(width: 6),
                FilterChip(
                  key: const Key('v2_filter_source_bill'),
                  label: const Text('账单导入'),
                  selected: filter.source == 'bill_import',
                  onSelected: (sel) => _applyFilter(
                    filter.copyWith(source: sel ? 'bill_import' : null),
                  ),
                ),
                const SizedBox(width: 6),
                FilterChip(
                  key: const Key('v2_filter_source_ocr'),
                  label: const Text('选图识图'),
                  selected: filter.source == 'ocr_image',
                  onSelected: (sel) => _applyFilter(
                    filter.copyWith(source: sel ? 'ocr_image' : null),
                  ),
                ),
                const SizedBox(width: 6),
                FilterChip(
                  key: const Key('v2_filter_pending_acc'),
                  label: const Text('账户待核对'),
                  selected:
                      filter.statuses?.contains(V2TxStatus.pendingAccount) ==
                          true,
                  onSelected: (sel) => _applyFilter(
                    filter.copyWith(
                      statuses: sel ? const {V2TxStatus.pendingAccount} : null,
                    ),
                  ),
                ),
                const SizedBox(width: 6),
                FilterChip(
                  key: const Key('v2_filter_in_transit'),
                  label: const Text('在途转账'),
                  selected:
                      filter.statuses?.contains(V2TxStatus.inTransit) == true,
                  onSelected: (sel) => _applyFilter(
                    filter.copyWith(
                      statuses: sel ? const {V2TxStatus.inTransit} : null,
                    ),
                  ),
                ),
                const SizedBox(width: 6),
                FilterChip(
                  key: const Key('v2_filter_uncategorized'),
                  label: const Text('待分类'),
                  selected: filter.uncategorizedOnly,
                  onSelected: (sel) => _applyFilter(
                    filter.copyWith(
                      uncategorizedOnly: sel,
                      categoryId: sel ? null : filter.categoryId,
                    ),
                  ),
                ),
                if (filter.hasActiveFilters) ...[
                  const SizedBox(width: 8),
                  ActionChip(
                    key: const Key('v2_filter_reset_btn'),
                    label: const Text('清除筛选'),
                    onPressed: () {
                      _searchCtrl.clear();
                      c.resetTransactionFilters();
                    },
                  ),
                ],
              ],
            ),
          ),

          // 总额分列条：全月总额 vs 当前筛选合计（T14）
          Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
            child: Card(
              margin: EdgeInsets.zero,
              child: Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '全月总额（$ym）：净支出 ${V2Money.formatCents(summary?.netExpenseCents ?? 0)} · '
                      '普通收入 ${V2Money.formatCents(summary?.ordinaryIncomeCents ?? 0)}',
                      key: const Key('v2_tx_full_month_totals'),
                      style: Theme.of(context).textTheme.bodySmall,
                    ),
                    if (filter.hasActiveFilters && page != null) ...[
                      const SizedBox(height: 4),
                      Text(
                        '当前筛选合计（${page.filteredCount} 笔）：净支出 '
                        '${V2Money.formatCents(page.filteredExpenseNetCents)} · '
                        '收入 ${V2Money.formatCents(page.filteredIncomeCents)}',
                        key: const Key('v2_tx_filtered_totals'),
                        style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                              fontWeight: FontWeight.w600,
                              color: Theme.of(context).colorScheme.primary,
                            ),
                      ),
                    ],
                  ],
                ),
              ),
            ),
          ),

          // 新保存不在当前筛选内提示（T14）
          if (notice != null)
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
              child: Card(
                key: const Key('v2_saved_outside_filter_banner'),
                color: Theme.of(context).colorScheme.tertiaryContainer,
                child: ListTile(
                  dense: true,
                  title: Text(notice.message),
                  subtitle: Text(
                    '${notice.transaction.bizDate} '
                    '${notice.transaction.payee.isNotEmpty ? notice.transaction.payee : notice.transaction.kind.label} '
                    '${V2Money.formatCents(notice.transaction.amountCents)}',
                  ),
                  trailing: FilledButton.tonal(
                    key: const Key('v2_jump_saved_tx_btn'),
                    onPressed: () => c.jumpToSavedTransaction(notice.transaction),
                    child: const Text('查看该笔'),
                  ),
                ),
              ),
            ),

          // 列表主体（含加载中、失败退出加载并可重试、空态）
          Expanded(
            child: c.loadingTransactions
                ? const Center(child: CircularProgressIndicator())
                : c.transactionsError != null
                    ? Center(
                        child: Padding(
                          padding: const EdgeInsets.all(24),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Text(
                                '查询失败：${c.transactionsError}',
                                key: const Key('v2_tx_error_text'),
                              ),
                              const SizedBox(height: 12),
                              FilledButton(
                                key: const Key('v2_tx_retry_btn'),
                                onPressed: () => c.refreshTransactions(),
                                child: const Text('重试查询'),
                              ),
                            ],
                          ),
                        ),
                      )
                    : (page == null || page.items.isEmpty)
                        ? const Center(child: Text('当前条件下暂无交易记录'))
                        : ListView.builder(
                            padding: const EdgeInsets.fromLTRB(16, 8, 16, 96),
                            itemCount: page.items.length,
                            itemBuilder: (_, idx) {
                              final item = page.items[idx];
                              return V2TransactionCard(
                                item: item,
                                onTap: () => showV2TransactionDetailSheet(
                                  context: context,
                                  controller: c,
                                  item: item,
                                ),
                              );
                            },
                          ),
          ),
        ],
      ),
    );
  }
}

/// 交易列表项卡片（明细页与下钻页共用）。
class V2TransactionCard extends StatelessWidget {
  const V2TransactionCard({
    super.key,
    required this.item,
    required this.onTap,
  });

  final V2TransactionListItem item;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final tx = item.transaction;
    final title = tx.payee.isNotEmpty
        ? tx.payee
        : (item.categoryName ?? tx.kind.label);
    final accLabel = item.accountNames.values.where((v) => v.isNotEmpty).join(' → ');
    final amountPrefix = switch (tx.kind) {
      V2TxKind.expense || V2TxKind.fee => '-',
      V2TxKind.income || V2TxKind.refund => '+',
      V2TxKind.transfer => '',
    };

    return Card(
      key: Key('v2_tx_item_${tx.id}'),
      child: ListTile(
        title: Row(
          children: [
            Expanded(
              child: Text(title, overflow: TextOverflow.ellipsis),
            ),
            if (tx.status != V2TxStatus.posted) ...[
              const SizedBox(width: 6),
              Chip(
                label: Text(tx.status.label, style: const TextStyle(fontSize: 11)),
                visualDensity: VisualDensity.compact,
              ),
            ],
          ],
        ),
        subtitle: Text(
          [
            tx.bizDate,
            item.categoryName ?? (tx.kind == V2TxKind.expense ? '待分类' : tx.kind.label),
            if (accLabel.isNotEmpty) accLabel,
            '来源:${tx.source}',
            if (item.linkedRefundTotalCents > 0)
              '已退 ${V2Money.formatCents(item.linkedRefundTotalCents)}',
          ].join(' · '),
        ),
        trailing: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          crossAxisAlignment: CrossAxisAlignment.end,
          children: [
            Text(
              '$amountPrefix${V2Money.formatCents(tx.amountCents)}',
              style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 15),
            ),
            if (item.linkedRefundTotalCents > 0)
              Text(
                '净 ${V2Money.formatCents(item.netAmountCents)}',
                style: Theme.of(context).textTheme.bodySmall,
              ),
          ],
        ),
        onTap: onTap,
      ),
    );
  }
}

/// 洞察总额 / 分类 / 商家 / 每日趋势点击后的明细下钻页（T13 / Section 6.1）。
class V2DrilldownTransactionsPage extends StatefulWidget {
  const V2DrilldownTransactionsPage({
    super.key,
    required this.controller,
    required this.title,
    this.subtitle,
    required this.txIds,
  });

  final LedgerV2Controller controller;
  final String title;
  final String? subtitle;
  final List<String> txIds;

  @override
  State<V2DrilldownTransactionsPage> createState() =>
      _V2DrilldownTransactionsPageState();
}

class _V2DrilldownTransactionsPageState
    extends State<V2DrilldownTransactionsPage> {
  V2TransactionQueryPage? _page;
  String? _error;
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final snap = await widget.controller.client.queryTransactions(
        filter: V2TransactionQueryFilter(txIds: widget.txIds),
      );
      if (!mounted) return;
      setState(() {
        _page = snap.data;
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _error = e is V2BridgeException ? e.message : e.toString();
        _loading = false;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text(widget.title)),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : _error != null
              ? Center(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text('加载失败：$_error'),
                      const SizedBox(height: 12),
                      FilledButton(onPressed: _load, child: const Text('重试')),
                    ],
                  ),
                )
              : ListView(
                  padding: const EdgeInsets.all(16),
                  children: [
                    if (widget.subtitle != null) ...[
                      Text(
                        widget.subtitle!,
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 8),
                    ],
                    if (_page != null)
                      Text(
                        '共 ${_page!.filteredCount} 笔 · 净支出合计 ${V2Money.formatCents(_page!.filteredExpenseNetCents)}',
                        style: const TextStyle(fontWeight: FontWeight.w600),
                      ),
                    const SizedBox(height: 8),
                    for (final item in _page?.items ?? const <V2TransactionListItem>[])
                      V2TransactionCard(
                        item: item,
                        onTap: () async {
                          await showV2TransactionDetailSheet(
                            context: context,
                            controller: widget.controller,
                            item: item,
                          );
                          await _load();
                        },
                      ),
                  ],
                ),
    );
  }
}
