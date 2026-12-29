import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 账户总览与管理页：严格分列「已核实余额」「待补账户支出」「在途本金」。
class V2AccountsPage extends StatefulWidget {
  const V2AccountsPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2AccountsPage> createState() => _V2AccountsPageState();
}

class _V2AccountsPageState extends State<V2AccountsPage> {
  bool _showArchived = false;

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

  Future<void> _openEditor({V2Account? existing}) async {
    final nameCtrl = TextEditingController(text: existing?.name ?? '');
    final balCtrl = TextEditingController(
      text: existing == null
          ? ''
          : (existing.initialBalanceCents / 100).toStringAsFixed(2),
    );
    var selectedIcon = existing?.iconName ?? 'account_balance_wallet';
    var selectedColor = existing?.colorValue ?? IconRegistry.palette.first;
    String? errorText;
    var submitting = false;
    final opId = widget.controller.generateOperationId(
      existing == null ? 'create_acc' : 'update_acc',
    );

    await showDialog<void>(
      context: context,
      builder: (ctx) {
        return StatefulBuilder(
          builder: (ctx, setLocal) {
            return AlertDialog(
              title: Text(existing == null ? '新增账户' : '编辑账户'),
              content: SingleChildScrollView(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    TextField(
                      key: const Key('v2_account_name_input'),
                      controller: nameCtrl,
                      decoration: const InputDecoration(
                        labelText: '账户名称',
                        hintText: '例如：招商储蓄卡、现金',
                      ),
                    ),
                    const SizedBox(height: 12),
                    TextField(
                      key: const Key('v2_account_initial_balance_input'),
                      controller: balCtrl,
                      keyboardType: const TextInputType.numberWithOptions(
                        decimal: true,
                      ),
                      decoration: const InputDecoration(
                        labelText: '期初余额（元，留空按 0.00）',
                        hintText: '0.00（仅支持非负且最多两位小数）',
                      ),
                    ),
                    const SizedBox(height: 12),
                    const Text('选择图标', style: TextStyle(fontSize: 12)),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 6,
                      runSpacing: 6,
                      children: [
                        for (final entry in [
                          'chat_bubble',
                          'account_balance_wallet',
                          'credit_card',
                          'badge',
                          'payments',
                          'savings',
                        ])
                          ChoiceChip(
                            label: Icon(IconRegistry.resolve(entry), size: 18),
                            selected: selectedIcon == entry,
                            onSelected: (_) =>
                                setLocal(() => selectedIcon = entry),
                          ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    const Text('选择颜色', style: TextStyle(fontSize: 12)),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      children: [
                        for (final colorVal in IconRegistry.palette.take(8))
                          GestureDetector(
                            onTap: () =>
                                setLocal(() => selectedColor = colorVal),
                            child: CircleAvatar(
                              radius: 13,
                              backgroundColor: Color(colorVal),
                              child: selectedColor == colorVal
                                  ? const Icon(
                                      Icons.check,
                                      size: 14,
                                      color: Colors.white,
                                    )
                                  : null,
                            ),
                          ),
                      ],
                    ),
                    if (errorText != null) ...[
                      const SizedBox(height: 10),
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
              ),
              actions: [
                TextButton(
                  onPressed: submitting ? null : () => Navigator.pop(ctx),
                  child: const Text('取消'),
                ),
                FilledButton(
                  key: const Key('v2_account_save_btn'),
                  onPressed: submitting
                      ? null
                      : () async {
                          final trimmedName = nameCtrl.text.trim();
                          if (trimmedName.isEmpty) {
                            setLocal(() => errorText = '请输入账户名称');
                            return;
                          }
                          final parsedCents =
                              V2Money.parseNonNegativeYuanToCents(
                            balCtrl.text,
                            emptyAsZero: true,
                          );
                          if (parsedCents == null) {
                            setLocal(
                              () => errorText = '期初余额格式无效：请填写非负金额且最多保留两位小数',
                            );
                            return;
                          }
                          setLocal(() {
                            errorText = null;
                            submitting = true;
                          });
                          try {
                            await widget.controller.runIdempotentAction(
                              operationId: opId,
                              execute: (c) => existing == null
                                  ? widget.controller.client.createAccount(
                                      ctx: c,
                                      name: trimmedName,
                                      iconName: selectedIcon,
                                      colorValue: selectedColor,
                                      initialBalanceCents: parsedCents,
                                      sortOrder:
                                          widget.controller.accounts.length + 1,
                                    )
                                  : widget.controller.client.updateAccount(
                                      ctx: c,
                                      accountId: existing.id,
                                      name: trimmedName,
                                      iconName: selectedIcon,
                                      colorValue: selectedColor,
                                      initialBalanceCents: parsedCents,
                                      sortOrder: existing.sortOrder,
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
                  child: Text(submitting ? '保存中...' : '保存'),
                ),
              ],
            );
          },
        );
      },
    );
  }

  Future<void> _toggleArchive(V2Account account) async {
    final opId = widget.controller.generateOperationId('arch_acc');
    try {
      await widget.controller.runIdempotentAction(
        operationId: opId,
        execute: (c) => widget.controller.client.archiveAccount(
          ctx: c,
          accountId: account.id,
          archived: !account.archived,
        ),
      );
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            account.archived
                ? '已重新启用「${account.name}」'
                : '已停用「${account.name}」（历史流水原样保留）',
          ),
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(e is V2BridgeException ? e.message : e.toString()),
        ),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final overview = widget.controller.accountOverview;
    final balanceMap = <String, V2AccountBalanceItem>{
      for (final item in overview?.accounts ?? const <V2AccountBalanceItem>[])
        item.account.id: item,
    };
    final visibleAccounts = widget.controller.accounts
        .where((a) => _showArchived || !a.archived)
        .toList();

    return Scaffold(
      appBar: AppBar(
        title: const Text('账户与余额'),
        actions: [
          IconButton(
            tooltip: _showArchived ? '隐藏已停用' : '显示已停用',
            icon: Icon(
              _showArchived ? Icons.visibility_off_outlined : Icons.visibility_outlined,
            ),
            onPressed: () => setState(() => _showArchived = !_showArchived),
          ),
          IconButton(
            key: const Key('v2_add_account_btn'),
            tooltip: '新增账户',
            icon: const Icon(Icons.add_rounded),
            onPressed: () => _openEditor(),
          ),
        ],
      ),
      body: RefreshIndicator(
        onRefresh: () => widget.controller.refreshAll(),
        child: ListView(
          padding: const EdgeInsets.all(16),
          children: [
            if (widget.controller.overviewError != null)
              Card(
                color: Theme.of(context).colorScheme.errorContainer,
                child: ListTile(
                  title: Text('余额加载失败：${widget.controller.overviewError}'),
                  trailing: TextButton(
                    onPressed: () => widget.controller.refreshAccountOverview(),
                    child: const Text('重试'),
                  ),
                ),
              ),
            if (overview != null) ...[
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(16),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        '截至 ${overview.asOfDate} 已核实余额合计',
                        style: Theme.of(context).textTheme.bodySmall,
                      ),
                      const SizedBox(height: 6),
                      Text(
                        V2Money.formatCents(overview.verifiedTotalBalanceCents),
                        key: const Key('v2_verified_total_balance'),
                        style: Theme.of(context).textTheme.headlineMedium?.copyWith(
                              fontWeight: FontWeight.bold,
                            ),
                      ),
                      const Divider(height: 24),
                      Row(
                        children: [
                          Expanded(
                            child: _StatusBucket(
                              key: const Key('v2_pending_expense_bucket'),
                              title: '待补账户支出',
                              amountCents: overview.pendingExpenseTotalCents,
                              subtitle:
                                  '${overview.pendingExpenseCount} 笔已计消费、暂未扣卡',
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: _StatusBucket(
                              key: const Key('v2_in_transit_bucket'),
                              title: '在途转账本金',
                              amountCents: overview.inTransitTotalCents,
                              subtitle: '${overview.inTransitCount} 笔已转出待确认到账',
                            ),
                          ),
                        ],
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 12),
            ],
            for (final acc in visibleAccounts)
              Card(
                child: ListTile(
                  leading: CircleAvatar(
                    backgroundColor: Color(acc.colorValue).withValues(alpha: 0.16),
                    foregroundColor: Color(acc.colorValue),
                    child: Icon(IconRegistry.resolve(acc.iconName)),
                  ),
                  title: Row(
                    children: [
                      Text(acc.name),
                      if (acc.archived) ...[
                        const SizedBox(width: 8),
                        const Chip(
                          label: Text('已停用', style: TextStyle(fontSize: 11)),
                          visualDensity: VisualDensity.compact,
                        ),
                      ],
                    ],
                  ),
                  subtitle: Text(
                    '期初 ${V2Money.formatCents(acc.initialBalanceCents)} · '
                    '有效变动 ${balanceMap[acc.id]?.activeEntryCount ?? 0} 笔',
                  ),
                  trailing: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        V2Money.formatCents(
                          balanceMap[acc.id]?.balanceCents ??
                              acc.initialBalanceCents,
                        ),
                        style: const TextStyle(
                          fontWeight: FontWeight.w600,
                          fontSize: 15,
                        ),
                      ),
                      PopupMenuButton<String>(
                        onSelected: (v) {
                          if (v == 'edit') _openEditor(existing: acc);
                          if (v == 'archive') _toggleArchive(acc);
                        },
                        itemBuilder: (_) => [
                          const PopupMenuItem(value: 'edit', child: Text('编辑')),
                          PopupMenuItem(
                            value: 'archive',
                            child: Text(acc.archived ? '重新启用' : '停用账户'),
                          ),
                        ],
                      ),
                    ],
                  ),
                  onTap: () => _openEditor(existing: acc),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

class _StatusBucket extends StatelessWidget {
  const _StatusBucket({
    super.key,
    required this.title,
    required this.amountCents,
    required this.subtitle,
  });

  final String title;
  final int amountCents;
  final String subtitle;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: Theme.of(context).colorScheme.surfaceContainerHighest.withValues(
              alpha: 0.45,
            ),
        borderRadius: BorderRadius.circular(10),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(title, style: Theme.of(context).textTheme.labelMedium),
          const SizedBox(height: 4),
          Text(
            V2Money.formatCents(amountCents),
            style: const TextStyle(fontWeight: FontWeight.bold, fontSize: 16),
          ),
          const SizedBox(height: 2),
          Text(subtitle, style: Theme.of(context).textTheme.bodySmall),
        ],
      ),
    );
  }
}
