import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';

/// 多账户管理页：查看各账户收支与结余，支持增删改
class AccountManagePage extends StatefulWidget {
  const AccountManagePage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<AccountManagePage> createState() => _AccountManagePageState();
}

class _AccountManagePageState extends State<AccountManagePage> {
  Future<void> _showAddOrEditDialog([LedgerAccount? editing]) async {
    final nameCtrl = TextEditingController(text: editing?.name ?? '');
    final initBalCtrl = TextEditingController(
      text: editing != null && editing.initialBalanceCents != 0
          ? MoneyFormat.formatYuan(editing.initialBalanceCents)
          : '',
    );
    var selectedColor = editing?.colorValue ?? IconRegistry.palette[3];

    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setModalState) => AlertDialog(
          title: Text(editing == null ? '新增账户' : '编辑账户'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                TextField(
                  controller: nameCtrl,
                  autofocus: true,
                  decoration: const InputDecoration(
                    labelText: '账户名称',
                    hintText: '例如：招商储蓄卡、花呗、饭卡',
                  ),
                ),
                const SizedBox(height: 12),
                TextField(
                  controller: initBalCtrl,
                  keyboardType:
                      const TextInputType.numberWithOptions(decimal: true),
                  decoration: const InputDecoration(
                    labelText: '初始余额（元，选填）',
                    prefixText: '¥ ',
                    hintText: '0.00',
                  ),
                ),
                const SizedBox(height: 14),
                const Text('账户配色', style: TextStyle(fontWeight: FontWeight.w600)),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: IconRegistry.palette.map((c) {
                    final active = c == selectedColor;
                    return InkWell(
                      borderRadius: BorderRadius.circular(16),
                      onTap: () => setModalState(() => selectedColor = c),
                      child: CircleAvatar(
                        radius: 14,
                        backgroundColor: Color(c),
                        child: active
                            ? const Icon(
                                Icons.check,
                                size: 16,
                                color: Colors.white,
                              )
                            : null,
                      ),
                    );
                  }).toList(),
                ),
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(ctx).pop(),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () async {
                final name = nameCtrl.text.trim();
                if (name.isEmpty) return;
                final rawBal = initBalCtrl.text.trim();
                final initCents = rawBal.isEmpty
                    ? 0
                    : (MoneyFormat.parsePositiveYuanToCents(rawBal) ?? 0);

                if (editing == null) {
                  await widget.controller.addAccount(
                    LedgerAccount(
                      name: name,
                      iconName: 'account_balance_wallet',
                      colorValue: selectedColor,
                      initialBalanceCents: initCents,
                      sortOrder: 50,
                    ),
                  );
                } else {
                  await widget.controller.updateAccount(
                    editing.copyWith(
                      name: name,
                      colorValue: selectedColor,
                      initialBalanceCents: initCents,
                    ),
                  );
                }
                if (ctx.mounted) Navigator.of(ctx).pop();
              },
              child: const Text('保存'),
            ),
          ],
        ),
      ),
    );

    nameCtrl.dispose();
    initBalCtrl.dispose();
  }

  Future<void> _confirmDelete(LedgerAccount acc) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('删除账户「${acc.name}」？'),
        content: const Text('该账户下已有的账单不会丢失，将自动安全迁移到其他保留账户。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            style: FilledButton.styleFrom(
              backgroundColor: Theme.of(ctx).colorScheme.error,
            ),
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('确认删除'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    try {
      await widget.controller.deleteAccount(acc.id!);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('$e')),
        );
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.controller,
      builder: (context, _) {
        final overviews = widget.controller.accountOverviews;

        return Scaffold(
          appBar: AppBar(title: const Text('多账户管理')),
          floatingActionButton: FloatingActionButton.extended(
            onPressed: () => _showAddOrEditDialog(),
            icon: const Icon(Icons.add_rounded),
            label: const Text('新增账户'),
          ),
          body: ListView.separated(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 88),
            itemCount: overviews.length,
            separatorBuilder: (_, _) => const SizedBox(height: 10),
            itemBuilder: (context, index) {
              final item = overviews[index];
              final acc = item.account;
              final color = Color(acc.colorValue);
              return Card(
                elevation: 0,
                color: Theme.of(context).colorScheme.surfaceContainerLow,
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(16),
                ),
                child: Padding(
                  padding: const EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          CircleAvatar(
                            backgroundColor: color.withValues(alpha: 0.16),
                            child: Icon(
                              IconRegistry.resolve(acc.iconName),
                              color: color,
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Text(
                                  acc.name,
                                  style: Theme.of(context)
                                      .textTheme
                                      .titleMedium
                                      ?.copyWith(fontWeight: FontWeight.w700),
                                ),
                                Text(
                                  '共 ${item.transactionCount} 笔记录',
                                  style: Theme.of(context).textTheme.bodySmall,
                                ),
                              ],
                            ),
                          ),
                          IconButton(
                            tooltip: '编辑账户',
                            icon: const Icon(Icons.edit_outlined, size: 20),
                            onPressed: () => _showAddOrEditDialog(acc),
                          ),
                          if (overviews.length > 1)
                            IconButton(
                              tooltip: '删除账户',
                              icon: Icon(
                                Icons.delete_outline_rounded,
                                size: 20,
                                color: Theme.of(context).colorScheme.error,
                              ),
                              onPressed: () => _confirmDelete(acc),
                            ),
                        ],
                      ),
                      const Divider(height: 18),
                      Row(
                        mainAxisAlignment: MainAxisAlignment.spaceBetween,
                        children: [
                          Text(
                            '累计支出 ${MoneyFormat.formatCurrency(item.expenseCents)}',
                            style: Theme.of(context).textTheme.bodySmall,
                          ),
                          Text(
                            '累计收入 ${MoneyFormat.formatCurrency(item.incomeCents)}',
                            style: Theme.of(context).textTheme.bodySmall,
                          ),
                          Text(
                            '结余 ${MoneyFormat.formatCurrency(item.currentBalanceCents)}',
                            style: Theme.of(context)
                                .textTheme
                                .bodySmall
                                ?.copyWith(fontWeight: FontWeight.w700),
                          ),
                        ],
                      ),
                    ],
                  ),
                ),
              );
            },
          ),
        );
      },
    );
  }
}
