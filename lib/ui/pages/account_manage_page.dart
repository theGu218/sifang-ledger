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
    await showDialog<void>(
      context: context,
      builder: (ctx) => _AccountEditDialog(
        controller: widget.controller,
        editing: editing,
      ),
    );
  }

  Future<void> _confirmDelete(LedgerAccount acc) async {
    final AccountDeleteImpact? impact;
    try {
      impact = await widget.controller.repository.previewDeleteAccount(acc.id!);
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('读取账户删除影响失败，未删除任何数据，请稍后重试')),
        );
      }
      return;
    }
    if (impact == null || !mounted) {
      if (mounted && impact == null) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('至少需要保留一个账户')),
        );
      }
      return;
    }
    final preview = impact;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('删除账户「${acc.name}」？'),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text('该账户下已有的账单不会丢失，将自动安全迁移到其他保留账户。'),
              const SizedBox(height: 12),
              Text('接收流水的目标账户：「${preview.fallbackAccount.name}」'),
              const SizedBox(height: 4),
              Text('待迁移账单：${preview.migratedTransactionCount} 笔'),
              const SizedBox(height: 8),
              if (preview.lostInitialBalanceCents > 0)
                Text(
                  '注意：期初余额 ${MoneyFormat.formatCurrency(preview.lostInitialBalanceCents)} '
                  '不会并入目标账户，所有账户总余额将减少该金额。',
                  style: TextStyle(
                    color: Theme.of(ctx).colorScheme.error,
                    fontWeight: FontWeight.w600,
                  ),
                )
              else if (preview.lostInitialBalanceCents < 0)
                Text(
                  '注意：该账户期初余额 ${MoneyFormat.formatCurrency(preview.lostInitialBalanceCents)} '
                  '不会并入目标账户，删除后所有账户总余额将增加 '
                  '${MoneyFormat.formatCurrency(-preview.lostInitialBalanceCents)}。',
                  style: TextStyle(
                    color: Theme.of(ctx).colorScheme.error,
                    fontWeight: FontWeight.w600,
                  ),
                )
              else
                const Text('期初余额为 ¥0.00，不影响总余额。'),
            ],
          ),
        ),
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
      final deleted =
          await widget.controller.repository.deleteAccountIfMatches(preview);
      if (deleted && widget.controller.filterAccountId == acc.id) {
        await widget.controller.setFilters(clearAccount: true);
      } else {
        await widget.controller.refresh();
      }
      if (!deleted && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('确认期间账本数据已变化，已取消删除，请重新查看影响后再确认')),
        );
      }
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

/// 独立的账户编辑弹窗组件，确保退场动画彻底结束后才安全释放输入框控制器。
class _AccountEditDialog extends StatefulWidget {
  const _AccountEditDialog({
    required this.controller,
    this.editing,
  });

  final LedgerController controller;
  final LedgerAccount? editing;

  @override
  State<_AccountEditDialog> createState() => _AccountEditDialogState();
}

class _AccountEditDialogState extends State<_AccountEditDialog> {
  late final TextEditingController _nameCtrl;
  late final TextEditingController _initBalCtrl;
  late int _selectedColor;
  String? _nameError;
  String? _balanceError;

  @override
  void initState() {
    super.initState();
    final editing = widget.editing;
    _nameCtrl = TextEditingController(text: editing?.name ?? '');
    _initBalCtrl = TextEditingController(
      text: editing != null && editing.initialBalanceCents != 0
          ? MoneyFormat.formatYuan(editing.initialBalanceCents)
          : '',
    );
    _selectedColor = editing?.colorValue ?? IconRegistry.palette[3];
  }

  @override
  void dispose() {
    _nameCtrl.dispose();
    _initBalCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    final name = _nameCtrl.text.trim();
    final initCents =
        MoneyFormat.parseNonNegativeYuanToCents(_initBalCtrl.text);
    if (name.isEmpty || initCents == null) {
      setState(() {
        _nameError = name.isEmpty ? '请输入账户名称' : null;
        _balanceError = initCents == null ? '请输入非负金额，最多两位小数' : null;
      });
      return;
    }

    final editing = widget.editing;
    if (editing == null) {
      await widget.controller.addAccount(
        LedgerAccount(
          name: name,
          iconName: 'account_balance_wallet',
          colorValue: _selectedColor,
          initialBalanceCents: initCents,
          sortOrder: 50,
        ),
      );
    } else {
      await widget.controller.updateAccount(
        editing.copyWith(
          name: name,
          colorValue: _selectedColor,
          initialBalanceCents: initCents,
        ),
      );
    }
    if (mounted) Navigator.of(context).pop();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.editing == null ? '新增账户' : '编辑账户'),
      content: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            TextField(
              controller: _nameCtrl,
              autofocus: true,
              onChanged: (_) {
                if (_nameError != null) {
                  setState(() => _nameError = null);
                }
              },
              decoration: InputDecoration(
                labelText: '账户名称',
                hintText: '例如：招商储蓄卡、花呗、饭卡',
                errorText: _nameError,
              ),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _initBalCtrl,
              keyboardType:
                  const TextInputType.numberWithOptions(decimal: true),
              onChanged: (_) {
                if (_balanceError != null) {
                  setState(() => _balanceError = null);
                }
              },
              decoration: InputDecoration(
                labelText: '初始余额（元，选填）',
                prefixText: '¥ ',
                hintText: '0.00',
                errorText: _balanceError,
              ),
            ),
            const SizedBox(height: 14),
            const Text('账户配色', style: TextStyle(fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: IconRegistry.palette.map((c) {
                final active = c == _selectedColor;
                return InkWell(
                  borderRadius: BorderRadius.circular(16),
                  onTap: () => setState(() => _selectedColor = c),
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
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('取消'),
        ),
        FilledButton(
          onPressed: _submit,
          child: const Text('保存'),
        ),
      ],
    );
  }
}
