import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';

/// 自定义收支分类管理页
class CategoryManagePage extends StatefulWidget {
  const CategoryManagePage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<CategoryManagePage> createState() => _CategoryManagePageState();
}

class _CategoryManagePageState extends State<CategoryManagePage> {
  TransactionType _type = TransactionType.expense;

  Future<void> _showAddOrEditDialog([LedgerCategory? editing]) async {
    final nameCtrl = TextEditingController(text: editing?.name ?? '');
    var selectedIcon = editing?.iconName ?? IconRegistry.icons.keys.first;
    var selectedColor = editing?.colorValue ?? IconRegistry.palette.first;

    final saved = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setModalState) => AlertDialog(
          title: Text(editing == null ? '新增${_type.label}分类' : '编辑分类'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                TextField(
                  controller: nameCtrl,
                  autofocus: true,
                  decoration: const InputDecoration(
                    labelText: '分类名称',
                    hintText: '例如：咖啡、运动健身、数码',
                  ),
                ),
                const SizedBox(height: 14),
                const Text('选择颜色', style: TextStyle(fontWeight: FontWeight.w600)),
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
                const SizedBox(height: 14),
                const Text('选择图标', style: TextStyle(fontWeight: FontWeight.w600)),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: IconRegistry.icons.entries.map((entry) {
                    final active = entry.key == selectedIcon;
                    return InkWell(
                      borderRadius: BorderRadius.circular(10),
                      onTap: () => setModalState(() => selectedIcon = entry.key),
                      child: Container(
                        padding: const EdgeInsets.all(8),
                        decoration: BoxDecoration(
                          color: active
                              ? Color(selectedColor).withValues(alpha: 0.2)
                              : Colors.transparent,
                          borderRadius: BorderRadius.circular(10),
                          border: Border.all(
                            color: active
                                ? Color(selectedColor)
                                : Theme.of(ctx).colorScheme.outlineVariant,
                          ),
                        ),
                        child: Icon(
                          entry.value,
                          size: 20,
                          color: Color(selectedColor),
                        ),
                      ),
                    );
                  }).toList(),
                ),
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.of(ctx).pop(false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () async {
                final name = nameCtrl.text.trim();
                if (name.isEmpty) return;
                if (editing == null) {
                  await widget.controller.addCategory(
                    LedgerCategory(
                      name: name,
                      type: _type,
                      iconName: selectedIcon,
                      colorValue: selectedColor,
                      sortOrder: 50,
                    ),
                  );
                } else {
                  await widget.controller.updateCategory(
                    editing.copyWith(
                      name: name,
                      iconName: selectedIcon,
                      colorValue: selectedColor,
                    ),
                  );
                }
                if (ctx.mounted) Navigator.of(ctx).pop(true);
              },
              child: const Text('保存'),
            ),
          ],
        ),
      ),
    );

    nameCtrl.dispose();
    if (saved == true && mounted) {
      setState(() {});
    }
  }

  Future<void> _confirmDelete(LedgerCategory cat) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('删除分类「${cat.name}」？'),
        content: const Text('该分类下已有的账单不会丢失，将自动安全归入同类型的「其他」分类。'),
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
      await widget.controller.deleteCategory(cat.id!);
      if (mounted) setState(() {});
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
        final cats = _type == TransactionType.expense
            ? widget.controller.expenseCategories
            : widget.controller.incomeCategories;

        return Scaffold(
          appBar: AppBar(title: const Text('分类管理')),
          floatingActionButton: FloatingActionButton.extended(
            onPressed: () => _showAddOrEditDialog(),
            icon: const Icon(Icons.add_rounded),
            label: const Text('新增分类'),
          ),
          body: ListView(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 88),
            children: [
              SegmentedButton<TransactionType>(
                segments: const [
                  ButtonSegment(
                    value: TransactionType.expense,
                    label: Text('支出分类'),
                  ),
                  ButtonSegment(
                    value: TransactionType.income,
                    label: Text('收入分类'),
                  ),
                ],
                selected: {_type},
                onSelectionChanged: (s) => setState(() => _type = s.first),
              ),
              const SizedBox(height: 14),
              Card(
                elevation: 0,
                color: Theme.of(context).colorScheme.surfaceContainerLow,
                shape: RoundedRectangleBorder(
                  borderRadius: BorderRadius.circular(16),
                ),
                child: Column(
                  children: [
                    for (var i = 0; i < cats.length; i++) ...[
                      if (i > 0) const Divider(height: 1, indent: 60),
                      Builder(
                        builder: (context) {
                          final cat = cats[i];
                          final color = Color(cat.colorValue);
                          final canDelete = cats.length > 1 && cat.name != '其他';
                          return ListTile(
                            leading: CircleAvatar(
                              backgroundColor: color.withValues(alpha: 0.16),
                              child: Icon(
                                IconRegistry.resolve(cat.iconName),
                                color: color,
                                size: 20,
                              ),
                            ),
                            title: Text(cat.name),
                            trailing: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                IconButton(
                                  tooltip: '编辑',
                                  icon: const Icon(Icons.edit_outlined, size: 20),
                                  onPressed: () => _showAddOrEditDialog(cat),
                                ),
                                if (canDelete)
                                  IconButton(
                                    tooltip: '删除',
                                    icon: Icon(
                                      Icons.delete_outline_rounded,
                                      size: 20,
                                      color: Theme.of(context).colorScheme.error,
                                    ),
                                    onPressed: () => _confirmDelete(cat),
                                  ),
                              ],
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
