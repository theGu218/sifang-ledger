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
    final saved = await showDialog<bool>(
      context: context,
      builder: (ctx) => _CategoryEditDialog(
        controller: widget.controller,
        type: _type,
        editing: editing,
      ),
    );
    if (saved == true && mounted) {
      setState(() {});
    }
  }

  Future<void> _confirmDelete(LedgerCategory cat) async {
    final CategoryDeleteImpact? impact;
    try {
      impact =
          await widget.controller.repository.previewDeleteCategory(cat.id!);
    } catch (_) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('读取分类删除影响失败，未删除任何数据，请稍后重试')),
        );
      }
      return;
    }
    if (impact == null || !mounted) {
      if (mounted && impact == null) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('每种收支类型至少需要保留一个分类')),
        );
      }
      return;
    }
    final preview = impact;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) {
        final errorColor = Theme.of(ctx).colorScheme.error;
        final hasLoss =
            preview.deletedBudgetCount > 0 || preview.deletedRuleCount > 0;
        return AlertDialog(
          title: Text('删除分类「${cat.name}」？'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '该分类下已有的账单不会丢失，将自动安全归入同类型的'
                  '「${preview.fallbackCategory.name}」分类。',
                ),
                const SizedBox(height: 12),
                Text('待迁移账单：${preview.migratedTransactionCount} 笔'),
                const SizedBox(height: 4),
                Text(
                  '将被删除的分类预算：${preview.deletedBudgetCount} 项',
                  style: preview.deletedBudgetCount > 0
                      ? TextStyle(
                          color: errorColor,
                          fontWeight: FontWeight.w600,
                        )
                      : null,
                ),
                const SizedBox(height: 4),
                Text(
                  '将被删除的私人记忆规则：${preview.deletedRuleCount} 条',
                  style: preview.deletedRuleCount > 0
                      ? TextStyle(
                          color: errorColor,
                          fontWeight: FontWeight.w600,
                        )
                      : null,
                ),
                if (hasLoss) ...[
                  const SizedBox(height: 8),
                  Text(
                    '注意：上述关联预算或私人记忆规则将随分类一并删除，无法恢复。',
                    style: TextStyle(
                      color: errorColor,
                      fontWeight: FontWeight.w600,
                    ),
                  ),
                ],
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
                backgroundColor: errorColor,
              ),
              onPressed: () => Navigator.of(ctx).pop(true),
              child: const Text('确认删除'),
            ),
          ],
        );
      },
    );
    if (confirmed != true || !mounted) return;
    try {
      final deleted =
          await widget.controller.repository.deleteCategoryIfMatches(preview);
      if (deleted && widget.controller.filterCategoryId == cat.id) {
        await widget.controller.setFilters(clearCategory: true);
      } else {
        await widget.controller.refresh();
      }
      if (!deleted && mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('确认期间账本数据已变化，已取消删除，请重新查看影响后再确认')),
        );
      } else if (mounted) {
        setState(() {});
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

/// 独立的分类编辑弹窗组件，确保退场动画彻底结束后才安全释放输入框控制器。
class _CategoryEditDialog extends StatefulWidget {
  const _CategoryEditDialog({
    required this.controller,
    required this.type,
    this.editing,
  });

  final LedgerController controller;
  final TransactionType type;
  final LedgerCategory? editing;

  @override
  State<_CategoryEditDialog> createState() => _CategoryEditDialogState();
}

class _CategoryEditDialogState extends State<_CategoryEditDialog> {
  late final TextEditingController _nameCtrl;
  late String _selectedIcon;
  late int _selectedColor;
  String? _nameError;

  @override
  void initState() {
    super.initState();
    final editing = widget.editing;
    _nameCtrl = TextEditingController(text: editing?.name ?? '');
    _selectedIcon = editing?.iconName ?? IconRegistry.icons.keys.first;
    _selectedColor = editing?.colorValue ?? IconRegistry.palette.first;
  }

  @override
  void dispose() {
    _nameCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    final name = _nameCtrl.text.trim();
    if (name.isEmpty) {
      setState(() => _nameError = '请输入分类名称');
      return;
    }
    final editing = widget.editing;
    if (editing == null) {
      await widget.controller.addCategory(
        LedgerCategory(
          name: name,
          type: widget.type,
          iconName: _selectedIcon,
          colorValue: _selectedColor,
          sortOrder: 50,
        ),
      );
    } else {
      await widget.controller.updateCategory(
        editing.copyWith(
          name: name,
          iconName: _selectedIcon,
          colorValue: _selectedColor,
        ),
      );
    }
    if (mounted) Navigator.of(context).pop(true);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.editing == null ? '新增${widget.type.label}分类' : '编辑分类'),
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
                labelText: '分类名称',
                hintText: '例如：咖啡、运动健身、数码',
                errorText: _nameError,
              ),
            ),
            const SizedBox(height: 14),
            const Text('选择颜色', style: TextStyle(fontWeight: FontWeight.w600)),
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
            const SizedBox(height: 14),
            const Text('选择图标', style: TextStyle(fontWeight: FontWeight.w600)),
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: IconRegistry.icons.entries.map((entry) {
                final active = entry.key == _selectedIcon;
                return InkWell(
                  borderRadius: BorderRadius.circular(10),
                  onTap: () => setState(() => _selectedIcon = entry.key),
                  child: Container(
                    padding: const EdgeInsets.all(8),
                    decoration: BoxDecoration(
                      color: active
                          ? Color(_selectedColor).withValues(alpha: 0.2)
                          : Colors.transparent,
                      borderRadius: BorderRadius.circular(10),
                      border: Border.all(
                        color: active
                            ? Color(_selectedColor)
                            : Theme.of(context).colorScheme.outlineVariant,
                      ),
                    ),
                    child: Icon(
                      entry.value,
                      size: 20,
                      color: Color(_selectedColor),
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
          onPressed: () => Navigator.of(context).pop(false),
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
