import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/ui/pages/add_edit_transaction_page.dart';

/// 下钻明细页：查看某个月在特定分类或特定收款方下的全部消费记录
class FilteredTransactionsPage extends StatefulWidget {
  const FilteredTransactionsPage({
    super.key,
    required this.controller,
    required this.title,
    required this.subtitle,
    required this.filter,
  });

  final LedgerController controller;
  final String title;
  final String subtitle;
  final TransactionFilter filter;

  @override
  State<FilteredTransactionsPage> createState() =>
      _FilteredTransactionsPageState();
}

class _FilteredTransactionsPageState extends State<FilteredTransactionsPage> {
  List<TransactionDetail> _items = const [];
  bool _loading = true;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() => _loading = true);
    final list = await widget.controller.repository.queryTransactions(
      widget.filter,
    );
    if (!mounted) return;
    setState(() {
      _items = list;
      _loading = false;
    });
  }

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final totalCents = _items.fold<int>(
      0,
      (sum, item) => sum + item.transaction.amountCents,
    );
    final avgCents =
        _items.isEmpty ? 0 : (totalCents / _items.length).round();
    final dateFmt = DateFormat('MM-dd HH:mm');

    return Scaffold(
      appBar: AppBar(
        title: Text(widget.title),
      ),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : ListView(
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
              children: [
                Card(
                  elevation: 0,
                  color: colorScheme.secondaryContainer.withValues(alpha: 0.55),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(18),
                  ),
                  child: Padding(
                    padding: const EdgeInsets.all(16),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          widget.subtitle,
                          style: Theme.of(context)
                              .textTheme
                              .labelLarge
                              ?.copyWith(color: colorScheme.onSecondaryContainer),
                        ),
                        const SizedBox(height: 6),
                        Text(
                          MoneyFormat.formatCurrency(totalCents),
                          style: Theme.of(context)
                              .textTheme
                              .headlineSmall
                              ?.copyWith(
                                fontWeight: FontWeight.w800,
                                color: colorScheme.onSecondaryContainer,
                              ),
                        ),
                        const SizedBox(height: 8),
                        Text(
                          '共 ${_items.length} 笔 · 笔均 ${MoneyFormat.formatCurrency(avgCents)}',
                          style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colorScheme.onSurfaceVariant,
                              ),
                        ),
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 14),
                if (_items.isEmpty)
                  Padding(
                    padding: const EdgeInsets.symmetric(vertical: 40),
                    child: Center(
                      child: Text(
                        '暂无符合条件的记录',
                        style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                              color: colorScheme.outline,
                            ),
                      ),
                    ),
                  )
                else
                  Card(
                    elevation: 0,
                    color: colorScheme.surfaceContainerLow,
                    shape: RoundedRectangleBorder(
                      borderRadius: BorderRadius.circular(16),
                    ),
                    child: Column(
                      children: [
                        for (var i = 0; i < _items.length; i++) ...[
                          if (i > 0) const Divider(height: 1, indent: 64),
                          Builder(
                            builder: (context) {
                              final detail = _items[i];
                              final tx = detail.transaction;
                              final catColor = Color(detail.category.colorValue);
                              final titleText = tx.payee.isNotEmpty
                                  ? tx.payee
                                  : detail.category.name;
                              final subParts = <String>[
                                detail.category.name,
                                detail.account.name,
                                dateFmt.format(tx.occurredAt),
                                if (tx.note.isNotEmpty) tx.note,
                              ];
                              return ListTile(
                                onTap: () async {
                                  final changed = await Navigator.of(context)
                                      .push<bool>(
                                    MaterialPageRoute<bool>(
                                      builder: (_) => AddEditTransactionPage(
                                        controller: widget.controller,
                                        initialDetail: detail,
                                      ),
                                    ),
                                  );
                                  if (changed == true) {
                                    await _load();
                                  }
                                },
                                leading: CircleAvatar(
                                  backgroundColor:
                                      catColor.withValues(alpha: 0.16),
                                  child: Icon(
                                    IconRegistry.resolve(
                                      detail.category.iconName,
                                    ),
                                    color: catColor,
                                    size: 20,
                                  ),
                                ),
                                title: Text(
                                  titleText,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(
                                    fontWeight: FontWeight.w600,
                                  ),
                                ),
                                subtitle: Text(
                                  subParts.join(' · '),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                ),
                                trailing: Text(
                                  MoneyFormat.formatCurrency(tx.amountCents),
                                  style: Theme.of(context)
                                      .textTheme
                                      .titleMedium
                                      ?.copyWith(fontWeight: FontWeight.w700),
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
