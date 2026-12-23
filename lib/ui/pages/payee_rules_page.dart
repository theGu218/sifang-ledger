import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';

/// 「私人记忆本」管理页：查看、新增、修改与删除收款方自动归类规则
class PayeeRulesPage extends StatefulWidget {
  const PayeeRulesPage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<PayeeRulesPage> createState() => _PayeeRulesPageState();
}

class _PayeeRulesPageState extends State<PayeeRulesPage> {
  Future<void> _showAddOrEditDialog([PayeeRule? editing]) async {
    final allCats = widget.controller.allCategories;
    if (allCats.isEmpty) return;

    final initialCat = editing != null
        ? allCats.firstWhere(
            (c) => c.id == editing.categoryId,
            orElse: () => allCats.first,
          )
        : allCats.first;

    var selectedType = initialCat.type;
    var selectedCategoryId = initialCat.id!;
    final keywordCtrl = TextEditingController(text: editing?.payeeKeyword ?? '');
    final noteCtrl = TextEditingController(text: editing?.defaultNote ?? '');

    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setModalState) {
          final cats = selectedType == TransactionType.expense
              ? widget.controller.expenseCategories
              : widget.controller.incomeCategories;
          if (!cats.any((c) => c.id == selectedCategoryId) && cats.isNotEmpty) {
            selectedCategoryId = cats.first.id!;
          }
          return AlertDialog(
            title: Text(editing == null ? '新增私人记忆规则' : '编辑私人记忆规则'),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  TextField(
                    controller: keywordCtrl,
                    autofocus: true,
                    decoration: const InputDecoration(
                      labelText: '收款方 / 商户关键词',
                      hintText: '例如：王阿姨、二食堂麻辣烫',
                    ),
                  ),
                  const SizedBox(height: 12),
                  SegmentedButton<TransactionType>(
                    segments: const [
                      ButtonSegment(
                        value: TransactionType.expense,
                        label: Text('支出'),
                      ),
                      ButtonSegment(
                        value: TransactionType.income,
                        label: Text('收入'),
                      ),
                    ],
                    selected: {selectedType},
                    onSelectionChanged: (s) {
                      setModalState(() {
                        selectedType = s.first;
                        final nextCats = selectedType == TransactionType.expense
                            ? widget.controller.expenseCategories
                            : widget.controller.incomeCategories;
                        if (nextCats.isNotEmpty) {
                          selectedCategoryId = nextCats.first.id!;
                        }
                      });
                    },
                  ),
                  const SizedBox(height: 12),
                  const Text(
                    '归入分类',
                    style: TextStyle(fontWeight: FontWeight.w600),
                  ),
                  const SizedBox(height: 8),
                  Wrap(
                    spacing: 8,
                    runSpacing: 6,
                    children: cats.map((cat) {
                      return ChoiceChip(
                        label: Text(cat.name),
                        selected: cat.id == selectedCategoryId,
                        onSelected: (_) =>
                            setModalState(() => selectedCategoryId = cat.id!),
                      );
                    }).toList(),
                  ),
                  const SizedBox(height: 12),
                  TextField(
                    controller: noteCtrl,
                    decoration: const InputDecoration(
                      labelText: '默认备注（选填）',
                      hintText: '例如：校门口早餐摊',
                    ),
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
                  final kw = keywordCtrl.text.trim();
                  if (kw.isEmpty) return;
                  await widget.controller.upsertPayeeRule(
                    PayeeRule(
                      id: editing?.id,
                      payeeKeyword: kw,
                      categoryId: selectedCategoryId,
                      defaultNote: noteCtrl.text.trim(),
                    ),
                  );
                  if (ctx.mounted) Navigator.of(ctx).pop();
                },
                child: const Text('保存'),
              ),
            ],
          );
        },
      ),
    );

    keywordCtrl.dispose();
    noteCtrl.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;

    return ListenableBuilder(
      listenable: widget.controller,
      builder: (context, _) {
        final rules = widget.controller.payeeRules;
        final catMap = {
          for (final c in widget.controller.allCategories) c.id!: c,
        };

        return Scaffold(
          appBar: AppBar(title: const Text('私人记忆本')),
          floatingActionButton: FloatingActionButton.extended(
            onPressed: () => _showAddOrEditDialog(),
            icon: const Icon(Icons.add_rounded),
            label: const Text('新增规则'),
          ),
          body: ListView(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 88),
            children: [
              Card(
                elevation: 0,
                color: colorScheme.secondaryContainer.withValues(alpha: 0.45),
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(16),
                ),
                child: Padding(
                  padding: const EdgeInsets.all(14),
                  child: Row(
                    children: [
                      Icon(
                        Icons.auto_awesome_rounded,
                        color: colorScheme.primary,
                      ),
                      const SizedBox(width: 12),
                      Expanded(
                        child: Text(
                          '记住常去的店铺或个人收款码（如“王阿姨 → 餐饮”），以后手动记账、导入账单和自动记账都会优先按这里自动归类。',
                          style: Theme.of(context).textTheme.bodySmall,
                        ),
                      ),
                    ],
                  ),
                ),
              ),
              const SizedBox(height: 14),
              if (rules.isEmpty)
                Padding(
                  padding: const EdgeInsets.symmetric(vertical: 48),
                  child: Column(
                    children: [
                      Icon(
                        Icons.bookmark_border_rounded,
                        size: 56,
                        color: colorScheme.outline,
                      ),
                      const SizedBox(height: 12),
                      Text(
                        '还没有记住任何收款方规则',
                        style: Theme.of(context).textTheme.titleMedium?.copyWith(
                              color: colorScheme.onSurfaceVariant,
                            ),
                      ),
                      const SizedBox(height: 6),
                      Text(
                        '记账时勾选“记住此收款方”或点右下角手动添加',
                        style: Theme.of(context).textTheme.bodySmall?.copyWith(
                              color: colorScheme.outline,
                            ),
                      ),
                    ],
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
                      for (var i = 0; i < rules.length; i++) ...[
                        if (i > 0) const Divider(height: 1, indent: 60),
                        Builder(
                          builder: (context) {
                            final rule = rules[i];
                            final cat = catMap[rule.categoryId];
                            final catColor = cat != null
                                ? Color(cat.colorValue)
                                : colorScheme.primary;
                            return ListTile(
                              onTap: () => _showAddOrEditDialog(rule),
                              leading: CircleAvatar(
                                backgroundColor:
                                    catColor.withValues(alpha: 0.16),
                                child: Icon(
                                  cat != null
                                      ? IconRegistry.resolve(cat.iconName)
                                      : Icons.label_rounded,
                                  color: catColor,
                                  size: 20,
                                ),
                              ),
                              title: Text(
                                rule.payeeKeyword,
                                style: const TextStyle(
                                  fontWeight: FontWeight.w600,
                                ),
                              ),
                              subtitle: Text(
                                [
                                  '自动归为「${cat?.name ?? '未知'}」',
                                  if (rule.defaultNote.isNotEmpty)
                                    '默认备注：${rule.defaultNote}',
                                ].join(' · '),
                              ),
                              trailing: IconButton(
                                tooltip: '删除规则',
                                icon: Icon(
                                  Icons.delete_outline_rounded,
                                  size: 20,
                                  color: colorScheme.error,
                                ),
                                onPressed: () =>
                                    widget.controller.deletePayeeRule(rule.id!),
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
      },
    );
  }
}
