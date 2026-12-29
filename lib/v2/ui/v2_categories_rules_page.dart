import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 分类管理页（支出与收入分方向管理，各自保护最后一个可用分类）。
class V2CategoriesPage extends StatefulWidget {
  const V2CategoriesPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2CategoriesPage> createState() => _V2CategoriesPageState();
}

class _V2CategoriesPageState extends State<V2CategoriesPage> {
  V2CategoryType _type = V2CategoryType.expense;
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

  Future<void> _openEditor({V2Category? existing}) async {
    final nameCtrl = TextEditingController(text: existing?.name ?? '');
    var iconName = existing?.iconName ?? 'category';
    var colorVal = existing?.colorValue ?? IconRegistry.palette.first;
    String? err;
    var saving = false;
    final opId = widget.controller.generateOperationId(
      existing == null ? 'create_cat' : 'update_cat',
    );

    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          title: Text(existing == null ? '新增${_type.label}分类' : '编辑分类'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                TextField(
                  key: const Key('v2_category_name_input'),
                  controller: nameCtrl,
                  decoration: const InputDecoration(labelText: '分类名称'),
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    for (final key in [
                      'restaurant',
                      'local_cafe',
                      'shopping_bag',
                      'directions_transit',
                      'menu_book',
                      'sports_esports',
                      'home',
                      'local_hospital',
                      'savings',
                      'category',
                    ])
                      ChoiceChip(
                        label: Icon(IconRegistry.resolve(key), size: 18),
                        selected: iconName == key,
                        onSelected: (_) => setLocal(() => iconName = key),
                      ),
                  ],
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    for (final c in IconRegistry.palette.take(8))
                      GestureDetector(
                        onTap: () => setLocal(() => colorVal = c),
                        child: CircleAvatar(
                          radius: 13,
                          backgroundColor: Color(c),
                          child: colorVal == c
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
                if (err != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    err!,
                    style: TextStyle(color: Theme.of(ctx).colorScheme.error),
                  ),
                ],
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: saving ? null : () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              key: const Key('v2_category_save_btn'),
              onPressed: saving
                  ? null
                  : () async {
                      final name = nameCtrl.text.trim();
                      if (name.isEmpty) {
                        setLocal(() => err = '请输入分类名称');
                        return;
                      }
                      setLocal(() {
                        err = null;
                        saving = true;
                      });
                      try {
                        await widget.controller.runIdempotentAction(
                          operationId: opId,
                          execute: (c) => existing == null
                              ? widget.controller.client.createCategory(
                                  ctx: c,
                                  name: name,
                                  type: _type,
                                  iconName: iconName,
                                  colorValue: colorVal,
                                  sortOrder: 50,
                                )
                              : widget.controller.client.updateCategory(
                                  ctx: c,
                                  categoryId: existing.id,
                                  name: name,
                                  iconName: iconName,
                                  colorValue: colorVal,
                                  sortOrder: existing.sortOrder,
                                ),
                        );
                        if (ctx.mounted) Navigator.pop(ctx);
                      } catch (e) {
                        setLocal(() {
                          saving = false;
                          err =
                              e is V2BridgeException ? e.message : e.toString();
                        });
                      }
                    },
              child: Text(saving ? '保存中...' : '保存'),
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _toggleArchive(V2Category cat) async {
    try {
      await widget.controller.runIdempotentAction(
        operationId: widget.controller.generateOperationId('arch_cat'),
        execute: (c) => widget.controller.client.archiveCategory(
          ctx: c,
          categoryId: cat.id,
          archived: !cat.archived,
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
    final items = widget.controller.categories
        .where((c) => c.type == _type && (_showArchived || !c.archived))
        .toList();
    return Scaffold(
      appBar: AppBar(
        title: const Text('分类管理'),
        actions: [
          IconButton(
            tooltip: _showArchived ? '隐藏已停用' : '显示已停用',
            icon: Icon(
              _showArchived
                  ? Icons.visibility_off_outlined
                  : Icons.visibility_outlined,
            ),
            onPressed: () => setState(() => _showArchived = !_showArchived),
          ),
          IconButton(
            key: const Key('v2_add_category_btn'),
            icon: const Icon(Icons.add_rounded),
            onPressed: () => _openEditor(),
          ),
        ],
      ),
      body: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 8),
            child: SegmentedButton<V2CategoryType>(
              segments: const [
                ButtonSegment(
                  value: V2CategoryType.expense,
                  label: Text('支出分类'),
                ),
                ButtonSegment(
                  value: V2CategoryType.income,
                  label: Text('收入分类'),
                ),
              ],
              selected: {_type},
              onSelectionChanged: (s) => setState(() => _type = s.first),
            ),
          ),
          Expanded(
            child: ListView.builder(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
              itemCount: items.length,
              itemBuilder: (_, i) {
                final cat = items[i];
                return Card(
                  child: ListTile(
                    leading: CircleAvatar(
                      backgroundColor:
                          Color(cat.colorValue).withValues(alpha: 0.16),
                      foregroundColor: Color(cat.colorValue),
                      child: Icon(IconRegistry.resolve(cat.iconName)),
                    ),
                    title: Row(
                      children: [
                        Text(cat.name),
                        if (cat.archived) ...[
                          const SizedBox(width: 8),
                          const Chip(
                            label: Text('已停用', style: TextStyle(fontSize: 11)),
                            visualDensity: VisualDensity.compact,
                          ),
                        ],
                      ],
                    ),
                    trailing: PopupMenuButton<String>(
                      onSelected: (v) {
                        if (v == 'edit') _openEditor(existing: cat);
                        if (v == 'archive') _toggleArchive(cat);
                      },
                      itemBuilder: (_) => [
                        const PopupMenuItem(value: 'edit', child: Text('编辑')),
                        PopupMenuItem(
                          value: 'archive',
                          child: Text(cat.archived ? '重新启用' : '停用分类'),
                        ),
                      ],
                    ),
                    onTap: () => _openEditor(existing: cat),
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

/// 私人记忆本（收款方自动分类规则）管理页：按支出/收入分方向独立维护。
class V2PayeeRulesPage extends StatefulWidget {
  const V2PayeeRulesPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2PayeeRulesPage> createState() => _V2PayeeRulesPageState();
}

class _V2PayeeRulesPageState extends State<V2PayeeRulesPage> {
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

  Future<void> _openEditor({V2PayeeRule? existing}) async {
    var direction = existing?.direction ?? V2RuleDirection.expense;
    final kwCtrl = TextEditingController(text: existing?.payeeKeyword ?? '');
    final noteCtrl = TextEditingController(text: existing?.defaultNote ?? '');
    String? selectedCatId = existing?.categoryId;
    String? err;
    var saving = false;
    final opId = widget.controller.generateOperationId('upsert_rule');

    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) {
          final cats = direction == V2RuleDirection.expense
              ? widget.controller.activeExpenseCategories
              : widget.controller.activeIncomeCategories;
          if (selectedCatId == null || !cats.any((c) => c.id == selectedCatId)) {
            selectedCatId = cats.firstOrNull?.id;
          }
          return AlertDialog(
            title: Text(existing == null ? '新增私人规则' : '编辑私人规则'),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  SegmentedButton<V2RuleDirection>(
                    segments: const [
                      ButtonSegment(
                        value: V2RuleDirection.expense,
                        label: Text('支出规则'),
                      ),
                      ButtonSegment(
                        value: V2RuleDirection.income,
                        label: Text('收入规则'),
                      ),
                    ],
                    selected: {direction},
                    onSelectionChanged: (s) => setLocal(() {
                      direction = s.first;
                      selectedCatId = null;
                    }),
                  ),
                  const SizedBox(height: 12),
                  TextField(
                    key: const Key('v2_rule_keyword_input'),
                    controller: kwCtrl,
                    decoration: const InputDecoration(
                      labelText: '商家 / 收款方关键词',
                      hintText: '例如：二食堂、校门口面馆',
                    ),
                  ),
                  const SizedBox(height: 12),
                  DropdownButtonFormField<String>(
                    initialValue: selectedCatId,
                    decoration: const InputDecoration(labelText: '归类到'),
                    items: [
                      for (final c in cats)
                        DropdownMenuItem(value: c.id, child: Text(c.name)),
                    ],
                    onChanged: (v) => setLocal(() => selectedCatId = v),
                  ),
                  const SizedBox(height: 12),
                  TextField(
                    key: const Key('v2_rule_note_input'),
                    controller: noteCtrl,
                    decoration: const InputDecoration(
                      labelText: '默认备注（可选）',
                    ),
                  ),
                  if (err != null) ...[
                    const SizedBox(height: 8),
                    Text(
                      err!,
                      style: TextStyle(color: Theme.of(ctx).colorScheme.error),
                    ),
                  ],
                ],
              ),
            ),
            actions: [
              TextButton(
                onPressed: saving ? null : () => Navigator.pop(ctx),
                child: const Text('取消'),
              ),
              FilledButton(
                key: const Key('v2_rule_save_btn'),
                onPressed: saving
                    ? null
                    : () async {
                        final kw = kwCtrl.text.trim();
                        if (kw.isEmpty || selectedCatId == null) {
                          setLocal(() => err = '请填写关键词并选择分类');
                          return;
                        }
                        setLocal(() {
                          err = null;
                          saving = true;
                        });
                        try {
                          await widget.controller.runIdempotentAction(
                            operationId: opId,
                            execute: (c) =>
                                widget.controller.client.upsertPayeeRule(
                              ctx: c,
                              direction: direction,
                              payeeKeyword: kw,
                              categoryId: selectedCatId!,
                              defaultNote: noteCtrl.text.trim(),
                              preserveExistingDefaultNote: false,
                              ruleId: existing?.id,
                            ),
                          );
                          if (ctx.mounted) Navigator.pop(ctx);
                        } catch (e) {
                          setLocal(() {
                            saving = false;
                            err = e is V2BridgeException
                                ? e.message
                                : e.toString();
                          });
                        }
                      },
                child: Text(saving ? '保存中...' : '保存'),
              ),
            ],
          );
        },
      ),
    );
  }

  Future<void> _deleteRule(V2PayeeRule rule) async {
    await widget.controller.runIdempotentAction(
      operationId: widget.controller.generateOperationId('del_rule'),
      execute: (c) => widget.controller.client.deletePayeeRule(
        ctx: c,
        ruleId: rule.id,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final catNames = <String, String>{
      for (final c in widget.controller.categories) c.id: c.name,
    };
    final rules = widget.controller.payeeRules;
    return Scaffold(
      appBar: AppBar(
        title: const Text('私人记忆本'),
        actions: [
          IconButton(
            key: const Key('v2_add_rule_btn'),
            icon: const Icon(Icons.add_rounded),
            onPressed: () => _openEditor(),
          ),
        ],
      ),
      body: rules.isEmpty
          ? const Center(
              child: Padding(
                padding: EdgeInsets.all(24),
                child: Text('还没有私人归类规则。\n手记或改错时勾选「以后也这样记」，或点右上角添加。'),
              ),
            )
          : ListView.builder(
              padding: const EdgeInsets.all(16),
              itemCount: rules.length,
              itemBuilder: (_, i) {
                final r = rules[i];
                final catName = catNames[r.categoryId] ?? '未知分类';
                return Card(
                  child: ListTile(
                    title: Text('${r.payeeKeyword}  →  $catName'),
                    subtitle: Text(
                      '${r.direction.label}规则'
                      '${r.defaultNote.isNotEmpty ? ' · 默认备注：${r.defaultNote}' : ''}',
                    ),
                    trailing: IconButton(
                      tooltip: '删除规则',
                      icon: const Icon(Icons.delete_outline),
                      onPressed: () => _deleteRule(r),
                    ),
                    onTap: () => _openEditor(existing: r),
                  ),
                );
              },
            ),
    );
  }
}
