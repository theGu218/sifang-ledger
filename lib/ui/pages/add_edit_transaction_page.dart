import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/payment_text_parser.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';

/// 快速记一笔 / 编辑已有账单页面
class AddEditTransactionPage extends StatefulWidget {
  const AddEditTransactionPage({
    super.key,
    required this.controller,
    this.initialDetail,
    this.prefillEvent,
  });

  final LedgerController controller;
  final TransactionDetail? initialDetail;

  /// 半自动离线 OCR 识图预填草稿
  final ParsedPaymentEvent? prefillEvent;

  bool get isEditing => initialDetail != null;

  @override
  State<AddEditTransactionPage> createState() => _AddEditTransactionPageState();
}

class _AddEditTransactionPageState extends State<AddEditTransactionPage> {
  late TransactionType _type;
  late TextEditingController _amountCtrl;
  late TextEditingController _payeeCtrl;
  late TextEditingController _noteCtrl;
  late DateTime _occurredAt;
  int? _selectedCategoryId;
  int? _selectedAccountId;
  bool _manualCategorySelected = false;
  bool _rememberPayeeRule = false;
  ClassificationSource? _autoClassifiedSource;
  bool _saving = false;

  @override
  void initState() {
    super.initState();
    final tx = widget.initialDetail?.transaction;
    final prefill = widget.prefillEvent;
    _type = tx?.type ?? prefill?.type ?? TransactionType.expense;
    _amountCtrl = TextEditingController(
      text: tx != null
          ? MoneyFormat.formatYuan(tx.amountCents)
          : (prefill != null ? MoneyFormat.formatYuan(prefill.amountCents) : ''),
    );
    _payeeCtrl = TextEditingController(text: tx?.payee ?? prefill?.payee ?? '');
    _noteCtrl = TextEditingController(text: tx?.note ?? '');
    _occurredAt = tx?.occurredAt ?? DateTime.now();
    _selectedCategoryId = tx?.categoryId ?? _defaultCategoryIdFor(_type);
    _selectedAccountId = tx?.accountId ?? _preferredAccountIdFor(prefill);
    _manualCategorySelected = widget.isEditing;
    if (!widget.isEditing && prefill != null && prefill.payee.isNotEmpty) {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted) _tryAutoClassify();
      });
    }
  }

  int? _preferredAccountIdFor(ParsedPaymentEvent? prefill) {
    final accounts = widget.controller.accounts;
    if (accounts.isEmpty) return null;
    if (prefill != null && prefill.app.preferredAccountName.isNotEmpty) {
      final matched = accounts.where(
        (a) => a.name == prefill.app.preferredAccountName,
      );
      if (matched.isNotEmpty) return matched.first.id;
    }
    return accounts.first.id;
  }

  void _tryAutoClassify() {
    if (_manualCategorySelected) return;
    final payee = _payeeCtrl.text.trim();
    if (payee.isEmpty) {
      if (_autoClassifiedSource != null) {
        setState(() => _autoClassifiedSource = null);
      }
      return;
    }
    final result = widget.controller.classifyPayee(
      type: _type,
      payee: payee,
      note: _noteCtrl.text.trim(),
    );
    if (result == null) return;
    if (result.source != ClassificationSource.fallback) {
      setState(() {
        _selectedCategoryId = result.category.id;
        _autoClassifiedSource = result.source;
        if (_noteCtrl.text.trim().isEmpty &&
            result.suggestedNote != null &&
            result.suggestedNote!.isNotEmpty) {
          _noteCtrl.text = result.suggestedNote!;
        }
      });
    }
  }

  @override
  void dispose() {
    _amountCtrl.dispose();
    _payeeCtrl.dispose();
    _noteCtrl.dispose();
    super.dispose();
  }

  int? _defaultCategoryIdFor(TransactionType type) {
    final list = type == TransactionType.expense
        ? widget.controller.expenseCategories
        : widget.controller.incomeCategories;
    return list.firstOrNull?.id;
  }

  List<LedgerCategory> get _currentCategories =>
      _type == TransactionType.expense
          ? widget.controller.expenseCategories
          : widget.controller.incomeCategories;

  Future<void> _pickDateTime() async {
    final pickedDate = await showDatePicker(
      context: context,
      initialDate: _occurredAt,
      firstDate: DateTime(2015),
      lastDate: DateTime(2100),
    );
    if (pickedDate == null || !mounted) return;

    final pickedTime = await showTimePicker(
      context: context,
      initialTime: TimeOfDay.fromDateTime(_occurredAt),
    );
    if (!mounted) return;

    setState(() {
      _occurredAt = DateTime(
        pickedDate.year,
        pickedDate.month,
        pickedDate.day,
        pickedTime?.hour ?? _occurredAt.hour,
        pickedTime?.minute ?? _occurredAt.minute,
      );
    });
  }

  Future<void> _save() async {
    final cents = MoneyFormat.parsePositiveYuanToCents(_amountCtrl.text);
    if (cents == null) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('请输入大于 0 的有效金额（最多两位小数）')),
      );
      return;
    }
    if (_selectedCategoryId == null || _selectedAccountId == null) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('请选择分类和账户')),
      );
      return;
    }

    setState(() => _saving = true);
    try {
      final existing = widget.initialDetail?.transaction;
      final tx = LedgerTransaction(
        id: existing?.id,
        type: _type,
        amountCents: cents,
        categoryId: _selectedCategoryId!,
        accountId: _selectedAccountId!,
        payee: _payeeCtrl.text.trim(),
        note: _noteCtrl.text.trim(),
        occurredAt: _occurredAt,
        source: existing?.source ??
            (widget.prefillEvent != null
                ? TransactionSource.autoCapture
                : TransactionSource.manual),
        externalId: existing?.externalId,
        createdAt: existing?.createdAt,
      );

      if (widget.isEditing) {
        await widget.controller.updateTransaction(tx);
      } else {
        await widget.controller.addTransaction(tx);
      }

      if (_rememberPayeeRule && _payeeCtrl.text.trim().isNotEmpty) {
        await widget.controller.repository.upsertPayeeRule(
          PayeeRule(
            payeeKeyword: _payeeCtrl.text.trim(),
            categoryId: _selectedCategoryId!,
          ),
          preserveExistingDefaultNote: true,
        );
        await widget.controller.refresh();
      }
      if (mounted) {
        Navigator.of(context).pop(true);
      }
    } finally {
      if (mounted) {
        setState(() => _saving = false);
      }
    }
  }

  Future<void> _confirmDelete() async {
    final txId = widget.initialDetail?.transaction.id;
    if (txId == null) return;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('删除这笔账单？'),
        content: const Text('删除后无法撤销，请确认是否继续。'),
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
    if (confirmed == true && mounted) {
      await widget.controller.deleteTransaction(txId);
      if (mounted) {
        Navigator.of(context).pop(true);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final categories = _currentCategories;
    final accounts = widget.controller.accounts;
    final frequentPayees = widget.controller.frequentPayees;
    final dateFmt = DateFormat('yyyy-MM-dd HH:mm');

    return Scaffold(
      appBar: AppBar(
        title: Text(widget.isEditing ? '编辑账单' : '记一笔'),
        actions: [
          if (widget.isEditing)
            IconButton(
              tooltip: '删除账单',
              icon: Icon(Icons.delete_outline_rounded, color: colorScheme.error),
              onPressed: _confirmDelete,
            ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(16, 12, 16, 28),
        children: [
          // 支出 / 收入切换
          SegmentedButton<TransactionType>(
            segments: const [
              ButtonSegment(
                value: TransactionType.expense,
                label: Text('支出'),
                icon: Icon(Icons.arrow_upward_rounded),
              ),
              ButtonSegment(
                value: TransactionType.income,
                label: Text('收入'),
                icon: Icon(Icons.arrow_downward_rounded),
              ),
            ],
            selected: {_type},
            onSelectionChanged: (selected) {
              final nextType = selected.first;
              setState(() {
                _type = nextType;
                _manualCategorySelected = false;
                _autoClassifiedSource = null;
                _selectedCategoryId = _defaultCategoryIdFor(nextType);
              });
              _tryAutoClassify();
            },
          ),
          const SizedBox(height: 16),

          // 金额输入
          TextField(
            key: const Key('tx_amount_field'),
            controller: _amountCtrl,
            keyboardType: const TextInputType.numberWithOptions(decimal: true),
            style: Theme.of(context).textTheme.headlineMedium?.copyWith(
                  fontWeight: FontWeight.bold,
                  color: _type == TransactionType.expense
                      ? colorScheme.error
                      : colorScheme.primary,
                ),
            decoration: InputDecoration(
              labelText: '金额（元）',
              prefixText: '¥ ',
              hintText: '0.00',
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(14),
              ),
            ),
            autofocus: !widget.isEditing,
          ),
          const SizedBox(height: 14),

          // 收款方 / 花给谁了
          TextField(
            key: const Key('tx_payee_field'),
            controller: _payeeCtrl,
            onChanged: (_) {
              setState(() {});
              _tryAutoClassify();
            },
            decoration: InputDecoration(
              labelText:
                  _type == TransactionType.expense ? '收款方 / 花给谁了' : '来源 / 付款方',
              hintText: _type == TransactionType.expense
                  ? '例如：二食堂麻辣烫、瑞幸咖啡、王阿姨'
                  : '例如：家里转账、兼职结算',
              prefixIcon: const Icon(Icons.storefront_rounded),
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(14),
              ),
            ),
          ),

          // 常用收款方快捷点选
          if (frequentPayees.isNotEmpty) ...[
            const SizedBox(height: 8),
            Wrap(
              spacing: 8,
              runSpacing: 4,
              children: frequentPayees.take(8).map((p) {
                return ActionChip(
                  label: Text(p),
                  onPressed: () {
                    setState(() => _payeeCtrl.text = p);
                    _tryAutoClassify();
                  },
                );
              }).toList(),
            ),
          ],
          const SizedBox(height: 18),

          // 分类选择网格
          Row(
            children: [
              Text(
                '分类',
                style: Theme.of(context).textTheme.titleSmall?.copyWith(
                      fontWeight: FontWeight.w700,
                    ),
              ),
              if (_autoClassifiedSource != null) ...[
                const SizedBox(width: 8),
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 2,
                  ),
                  decoration: BoxDecoration(
                    color: colorScheme.primaryContainer,
                    borderRadius: BorderRadius.circular(10),
                  ),
                  child: Text(
                    '已按${_autoClassifiedSource!.label}自动推荐',
                    style: Theme.of(context).textTheme.labelSmall?.copyWith(
                          color: colorScheme.onPrimaryContainer,
                        ),
                  ),
                ),
              ],
            ],
          ),
          const SizedBox(height: 10),
          GridView.builder(
            shrinkWrap: true,
            physics: const NeverScrollableScrollPhysics(),
            itemCount: categories.length,
            gridDelegate: const SliverGridDelegateWithFixedCrossAxisCount(
              crossAxisCount: 4,
              mainAxisSpacing: 10,
              crossAxisSpacing: 10,
              childAspectRatio: 0.95,
            ),
            itemBuilder: (context, index) {
              final cat = categories[index];
              final selected = cat.id == _selectedCategoryId;
              final catColor = Color(cat.colorValue);
              return InkWell(
                borderRadius: BorderRadius.circular(14),
                onTap: () => setState(() {
                  _selectedCategoryId = cat.id;
                  _manualCategorySelected = true;
                  _autoClassifiedSource = null;
                }),
                child: AnimatedContainer(
                  duration: const Duration(milliseconds: 160),
                  decoration: BoxDecoration(
                    color: selected
                        ? catColor.withValues(alpha: 0.16)
                        : colorScheme.surfaceContainerLow,
                    borderRadius: BorderRadius.circular(14),
                    border: Border.all(
                      color: selected ? catColor : Colors.transparent,
                      width: 1.8,
                    ),
                  ),
                  child: Column(
                    mainAxisAlignment: MainAxisAlignment.center,
                    children: [
                      Icon(
                        IconRegistry.resolve(cat.iconName),
                        color: catColor,
                        size: 26,
                      ),
                      const SizedBox(height: 6),
                      Text(
                        cat.name,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: Theme.of(context).textTheme.labelMedium?.copyWith(
                              fontWeight:
                                  selected ? FontWeight.w700 : FontWeight.w500,
                            ),
                      ),
                    ],
                  ),
                ),
              );
            },
          ),
          const SizedBox(height: 18),

          // 账户选择
          Text(
            '账户',
            style: Theme.of(context).textTheme.titleSmall?.copyWith(
                  fontWeight: FontWeight.w700,
                ),
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: accounts.map((acc) {
              final selected = acc.id == _selectedAccountId;
              return ChoiceChip(
                avatar: Icon(
                  IconRegistry.resolve(acc.iconName),
                  size: 18,
                  color: Color(acc.colorValue),
                ),
                label: Text(acc.name),
                selected: selected,
                onSelected: (_) => setState(() => _selectedAccountId = acc.id),
              );
            }).toList(),
          ),
          const SizedBox(height: 16),

          // 时间与备注
          ListTile(
            contentPadding: const EdgeInsets.symmetric(horizontal: 12),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(14),
              side: BorderSide(color: colorScheme.outlineVariant),
            ),
            leading: const Icon(Icons.schedule_rounded),
            title: const Text('消费时间'),
            trailing: Text(
              dateFmt.format(_occurredAt),
              style: Theme.of(context).textTheme.bodyMedium?.copyWith(
                    fontWeight: FontWeight.w600,
                  ),
            ),
            onTap: _pickDateTime,
          ),
          const SizedBox(height: 14),
          TextField(
            key: const Key('tx_note_field'),
            controller: _noteCtrl,
            maxLines: 2,
            decoration: InputDecoration(
              labelText: '备注（选填）',
              hintText: '例如：和舍友拼单、期末复习资料',
              prefixIcon: const Icon(Icons.edit_note_rounded),
              border: OutlineInputBorder(
                borderRadius: BorderRadius.circular(14),
              ),
            ),
          ),
          if (_payeeCtrl.text.trim().isNotEmpty) ...[
            const SizedBox(height: 8),
            CheckboxListTile(
              key: const Key('tx_remember_rule_checkbox'),
              contentPadding: EdgeInsets.zero,
              value: _rememberPayeeRule,
              onChanged: (v) =>
                  setState(() => _rememberPayeeRule = v ?? false),
              title: Text('记住「${_payeeCtrl.text.trim()}」的分类'),
              subtitle: const Text('写入私人记忆本，下次遇到自动归类'),
            ),
          ],
          const SizedBox(height: 16),

          FilledButton.icon(
            key: const Key('tx_save_button'),
            onPressed: _saving ? null : _save,
            icon: const Icon(Icons.check_rounded),
            label: Text(widget.isEditing ? '保存修改' : '保存这笔账单'),
            style: FilledButton.styleFrom(
              padding: const EdgeInsets.symmetric(vertical: 14),
            ),
          ),
        ],
      ),
    );
  }
}
