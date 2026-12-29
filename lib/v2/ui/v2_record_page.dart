import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/ui/icon_registry.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 记一笔的模式：支出、收入、本人转账、关联退款。
enum V2RecordMode {
  expense('支出'),
  income('收入'),
  transfer('本人转账'),
  refund('关联退款');

  const V2RecordMode(this.label);
  final String label;
}

/// 统一记一笔 / 编辑单笔记录页（M4 步骤 ①「记与改」）。
///
/// 具备严格防连点幂等机制：同一份提交意图复用同一个 `operationId`；
/// 写库成功后即使后续界面刷新失败，也绝不重试写库或造成二次记账。
class V2RecordPage extends StatefulWidget {
  const V2RecordPage({
    super.key,
    required this.controller,
    this.initialMode = V2RecordMode.expense,
    this.existingItem,
    this.prefillRefundOriginalTx,
    this.prefillAmountCents,
    this.prefillPayee,
    this.prefillNote,
    this.prefillPlatform,
    this.prefillSource,
    this.prefillBizDate,
  });

  final LedgerV2Controller controller;
  final V2RecordMode initialMode;
  final V2TransactionListItem? existingItem;
  final V2Transaction? prefillRefundOriginalTx;
  final int? prefillAmountCents;
  final String? prefillPayee;
  final String? prefillNote;
  final String? prefillPlatform;
  final String? prefillSource;
  final String? prefillBizDate;

  @override
  State<V2RecordPage> createState() => _V2RecordPageState();
}

class _V2RecordPageState extends State<V2RecordPage> {
  late V2RecordMode _mode;
  late final TextEditingController _amountCtrl;
  late final TextEditingController _payeeCtrl;
  late final TextEditingController _noteCtrl;
  late final TextEditingController _dateCtrl;
  late final TextEditingController _feeCtrl;
  late final TextEditingController _arrivalDateCtrl;

  String? _accountId; // 支出允许为 null（暂不确定，记为待补账户）
  String? _toAccountId; // 转账允许为 null（记为在途）
  String? _categoryId;
  bool _manualCategoryChosen = false;
  V2ClassificationDecision? _classification;
  V2TransferFeeMode _feeMode = V2TransferFeeMode.extraFee;
  bool _rememberRule = false;
  String? _refundOriginalTxId;
  List<V2ExpenseWithRefundsItem> _refundableExpenses = const [];
  bool _submitting = false;
  String? _errorText;

  /// 同一次表单提交复用的操作编号，防止连点造成二次记账。
  late String _submitOperationId;
  int _classifyToken = 0;

  bool get _isEditing => widget.existingItem != null;

  @override
  void initState() {
    super.initState();
    _submitOperationId = widget.controller.generateOperationId(
      _isEditing ? 'edit_tx' : 'record_tx',
    );
    final existing = widget.existingItem;
    if (existing != null) {
      final tx = existing.transaction;
      _mode = switch (tx.kind) {
        V2TxKind.income => V2RecordMode.income,
        V2TxKind.refund => V2RecordMode.refund,
        V2TxKind.transfer => V2RecordMode.transfer,
        _ => V2RecordMode.expense,
      };
      _amountCtrl = TextEditingController(
        text: (tx.amountCents / 100).toStringAsFixed(2),
      );
      _payeeCtrl = TextEditingController(text: tx.payee);
      _noteCtrl = TextEditingController(text: tx.note);
      _dateCtrl = TextEditingController(text: tx.bizDate);
      _feeCtrl = TextEditingController();
      _arrivalDateCtrl = TextEditingController(text: tx.bizDate);
      _accountId = existing.activeEntries.firstOrNull?.accountId;
      _categoryId = tx.categoryId;
      _manualCategoryChosen = tx.categoryId != null;
      _refundOriginalTxId = tx.relatedTxId;
    } else {
      _mode = widget.prefillRefundOriginalTx != null
          ? V2RecordMode.refund
          : widget.initialMode;
      _amountCtrl = TextEditingController(
        text: widget.prefillAmountCents != null
            ? (widget.prefillAmountCents! / 100).toStringAsFixed(2)
            : '',
      );
      _payeeCtrl = TextEditingController(text: widget.prefillPayee ?? '');
      _noteCtrl = TextEditingController(text: widget.prefillNote ?? '');
      final today = widget.prefillBizDate ?? widget.controller.todayYmd;
      _dateCtrl = TextEditingController(text: today);
      _feeCtrl = TextEditingController();
      _arrivalDateCtrl = TextEditingController(text: today);
      _accountId = widget.controller.activeAccounts.firstOrNull?.id;
      final accounts = widget.controller.activeAccounts;
      if (accounts.length >= 2) {
        _toAccountId = accounts[1].id;
      }
      _refundOriginalTxId = widget.prefillRefundOriginalTx?.id;
    }

    _payeeCtrl.addListener(_onPayeeOrNoteChanged);
    _noteCtrl.addListener(_onPayeeOrNoteChanged);
    if (_mode == V2RecordMode.refund) {
      _loadRefundableExpenses();
    } else if (!_isEditing && _payeeCtrl.text.trim().isNotEmpty) {
      _runClassifyPreview();
    }
  }

  @override
  void dispose() {
    _payeeCtrl.removeListener(_onPayeeOrNoteChanged);
    _noteCtrl.removeListener(_onPayeeOrNoteChanged);
    _amountCtrl.dispose();
    _payeeCtrl.dispose();
    _noteCtrl.dispose();
    _dateCtrl.dispose();
    _feeCtrl.dispose();
    _arrivalDateCtrl.dispose();
    super.dispose();
  }

  void _rotateOpIdIfIdle() {
    if (!_submitting) {
      _submitOperationId = widget.controller.generateOperationId(
        _isEditing ? 'edit_tx' : 'record_tx',
      );
    }
  }

  void _onPayeeOrNoteChanged() {
    if (_mode != V2RecordMode.expense && _mode != V2RecordMode.income) return;
    _runClassifyPreview();
  }

  Future<void> _runClassifyPreview() async {
    final token = ++_classifyToken;
    final dir = _mode == V2RecordMode.income
        ? V2RuleDirection.income
        : V2RuleDirection.expense;
    try {
      final decision = await widget.controller.classifyPreview(
        direction: dir,
        payee: _payeeCtrl.text.trim(),
        note: _noteCtrl.text.trim(),
        platform: widget.prefillPlatform ?? '',
        manualCategoryId: _manualCategoryChosen ? _categoryId : null,
      );
      if (!mounted || token != _classifyToken) return;
      setState(() {
        _classification = decision;
        if (!_manualCategoryChosen) {
          _categoryId = decision.categoryId;
        }
        if (decision.suggestedDefaultNote != null &&
            _noteCtrl.text.trim().isEmpty) {
          _noteCtrl.text = decision.suggestedDefaultNote!;
        }
      });
    } catch (_) {
      // 分类预演失败不阻断记账
    }
  }

  Future<void> _loadRefundableExpenses() async {
    try {
      final page = await widget.controller.client.queryTransactions(
        filter: const V2TransactionQueryFilter(
          kinds: {V2TxKind.expense, V2TxKind.fee},
        ),
      );
      final ids = page.data.items.map((e) => e.transaction.id).toList();
      final details = await widget.controller.client.queryExpenseDetailsByIds(
        txIds: ids,
      );
      if (!mounted) return;
      setState(() {
        _refundableExpenses =
            details.data.where((d) => d.netAmountCents > 0).toList();
        if (_refundOriginalTxId == null && _refundableExpenses.isNotEmpty) {
          _refundOriginalTxId = _refundableExpenses.first.transaction.id;
        }
      });
    } catch (_) {
      // 忽略加载异常
    }
  }

  int _parseDateToEpochMs(String ymd) {
    final parts = ymd.trim().split('-');
    if (parts.length == 3) {
      final y = int.tryParse(parts[0]);
      final m = int.tryParse(parts[1]);
      final d = int.tryParse(parts[2]);
      if (y != null && m != null && d != null) {
        final now = widget.controller.now;
        return DateTime(y, m, d, now.hour, now.minute, now.second)
            .millisecondsSinceEpoch;
      }
    }
    return widget.controller.now.millisecondsSinceEpoch;
  }

  Future<void> _submit() async {
    if (_submitting) return;
    final amountCents = V2Money.parsePositiveYuanToCents(_amountCtrl.text);
    if (amountCents == null) {
      setState(() => _errorText = '请输入大于 0 的有效金额（最多两位小数）');
      return;
    }
    final bizDate = _dateCtrl.text.trim();
    if (!RegExp(r'^\d{4}-\d{2}-\d{2}$').hasMatch(bizDate)) {
      setState(() => _errorText = '日期格式需为 YYYY-MM-DD');
      return;
    }

    setState(() {
      _errorText = null;
      _submitting = true;
    });

    try {
      final occurredAt = _parseDateToEpochMs(bizDate);
      final payee = _payeeCtrl.text.trim();
      final note = _noteCtrl.text.trim();
      final remember = _rememberRule && payee.isNotEmpty && _categoryId != null
          ? V2PayeeRuleUpsertDraft(
              payeeKeyword: payee,
              categoryId: _categoryId!,
              defaultNote: note.isEmpty ? null : note,
              preserveExistingDefaultNote: note.isEmpty,
            )
          : null;

      late final V2ActionResult<V2TransactionWriteResult> actionRes;

      if (_isEditing) {
        final existing = widget.existingItem!;
        final tx = existing.transaction;
        final origAcc = existing.activeEntries.firstOrNull?.accountId;
        actionRes = await widget.controller.editTransaction(
          operationId: _submitOperationId,
          transactionId: tx.id,
          expectedRecordVersion: tx.recordVersion,
          amountCents: amountCents != tx.amountCents
              ? V2FieldPatch.set(amountCents)
              : const V2FieldPatch.unchanged(),
          accountId: (_accountId != null &&
                  _accountId != origAcc &&
                  tx.status == V2TxStatus.posted)
              ? V2FieldPatch.set(_accountId!)
              : const V2FieldPatch.unchanged(),
          occurredAt: bizDate != tx.bizDate
              ? V2FieldPatch.set(occurredAt)
              : const V2FieldPatch.unchanged(),
          bizDate: bizDate != tx.bizDate
              ? V2FieldPatch.set(bizDate)
              : const V2FieldPatch.unchanged(),
          categoryId: _categoryId != tx.categoryId
              ? V2FieldPatch.set(_categoryId)
              : const V2FieldPatch.unchanged(),
          payee: payee != tx.payee
              ? V2FieldPatch.set(payee)
              : const V2FieldPatch.unchanged(),
          note: note != tx.note
              ? V2FieldPatch.set(note)
              : const V2FieldPatch.unchanged(),
          rememberRule: remember,
        );
      } else {
        switch (_mode) {
          case V2RecordMode.expense:
            actionRes = await widget.controller.recordExpense(
              operationId: _submitOperationId,
              amountCents: amountCents,
              accountId: _accountId,
              categoryId: _categoryId,
              occurredAt: occurredAt,
              bizDate: bizDate,
              platform: widget.prefillPlatform ?? '',
              payee: payee,
              note: note,
              source: widget.prefillSource ?? 'manual',
              rememberRule: remember,
            );
          case V2RecordMode.income:
            if (_accountId == null) {
              setState(() {
                _submitting = false;
                _errorText = '普通收入必须选择到账账户';
              });
              return;
            }
            actionRes = await widget.controller.recordIncome(
              operationId: _submitOperationId,
              amountCents: amountCents,
              accountId: _accountId!,
              categoryId: _categoryId,
              occurredAt: occurredAt,
              bizDate: bizDate,
              platform: widget.prefillPlatform ?? '',
              payee: payee,
              note: note,
              source: widget.prefillSource ?? 'manual',
              rememberRule: remember,
            );
          case V2RecordMode.transfer:
            if (_accountId == null) {
              setState(() {
                _submitting = false;
                _errorText = '请选择转出账户';
              });
              return;
            }
            if (_toAccountId != null && _toAccountId == _accountId) {
              setState(() {
                _submitting = false;
                _errorText = '转出和转入账户不能相同';
              });
              return;
            }
            V2TransferFeeSpec? feeSpec;
            if (_feeCtrl.text.trim().isNotEmpty) {
              final feeCents = V2Money.parsePositiveYuanToCents(_feeCtrl.text);
              if (feeCents == null) {
                setState(() {
                  _submitting = false;
                  _errorText = '手续费格式无效（须为大于 0 的金额）';
                });
                return;
              }
              feeSpec = V2TransferFeeSpec(
                feeCents: feeCents,
                mode: _feeMode,
                note: '转账手续费',
              );
            }
            final arrivalDate = _arrivalDateCtrl.text.trim();
            actionRes = await widget.controller.recordTransfer(
              operationId: _submitOperationId,
              fromAccountId: _accountId!,
              toAccountId: _toAccountId,
              amountCents: amountCents,
              occurredAt: occurredAt,
              bizDate: bizDate,
              arrivedAt: _toAccountId == null
                  ? null
                  : _parseDateToEpochMs(
                      arrivalDate.isNotEmpty ? arrivalDate : bizDate,
                    ),
              arrivalDate: _toAccountId == null
                  ? null
                  : (arrivalDate.isNotEmpty ? arrivalDate : bizDate),
              note: note,
              feeSpec: feeSpec,
            );
          case V2RecordMode.refund:
            if (_refundOriginalTxId == null) {
              setState(() {
                _submitting = false;
                _errorText = '请选择要关联的原消费记录';
              });
              return;
            }
            if (_accountId == null) {
              setState(() {
                _submitting = false;
                _errorText = '请选择退款到账账户';
              });
              return;
            }
            actionRes = await widget.controller.recordRefund(
              operationId: _submitOperationId,
              originalTxId: _refundOriginalTxId!,
              amountCents: amountCents,
              accountId: _accountId!,
              refundedAt: occurredAt,
              refundEntryDate: bizDate,
              note: note,
            );
        }
      }

      if (!mounted) return;
      final messenger = ScaffoldMessenger.of(context);
      if (actionRes.refreshError != null) {
        messenger.showSnackBar(
          const SnackBar(
            content: Text('账目已保存成功（列表刷新失败，请稍后点重试，勿重复记账）'),
          ),
        );
      } else if (actionRes.savedOutsideFilter) {
        messenger.showSnackBar(
          const SnackBar(content: Text('已保存，当前筛选下不可见')),
        );
      } else {
        messenger.showSnackBar(
          SnackBar(content: Text(_isEditing ? '修改已保存' : '记账已保存')),
        );
      }
      Navigator.pop(context, actionRes.outcome.data.transaction);
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
      // 若校验报错，用户在修正字段后会产生新的提交意图，需换新 operationId 避免与已提交载荷冲突。
      if (e is V2BridgeException && e.isValidationError) {
        _rotateOpIdIfIdle();
      }
    }
  }

  String _transferPreviewText() {
    final amt = V2Money.parsePositiveYuanToCents(_amountCtrl.text);
    if (amt == null) return '填写金额后实时预览各账户变动与手续费消费';
    final fee = _feeCtrl.text.trim().isEmpty
        ? 0
        : (V2Money.parsePositiveYuanToCents(_feeCtrl.text) ?? 0);
    if (fee <= 0) {
      final statusHint = _toAccountId == null ? '（先记在途，到账后补转入）' : '（本金不计消费）';
      return '转出 ${V2Money.formatCents(amt)} $statusHint';
    }
    if (_feeMode == V2TransferFeeMode.extraFee) {
      return '转出扣 ${V2Money.formatCents(amt + fee)}，'
          '${_toAccountId == null ? '在途本金' : '转入到账'} ${V2Money.formatCents(amt)}，'
          '手续费消费 ${V2Money.formatCents(fee)}';
    }
    if (amt <= fee) return '总扣款必须大于手续费';
    return '总扣款 ${V2Money.formatCents(amt)}，'
        '${_toAccountId == null ? '在途本金' : '转入到账'} ${V2Money.formatCents(amt - fee)}，'
        '手续费消费 ${V2Money.formatCents(fee)}';
  }

  @override
  Widget build(BuildContext context) {
    final accounts = widget.controller.activeAccounts;
    final cats = _mode == V2RecordMode.income
        ? widget.controller.activeIncomeCategories
        : widget.controller.activeExpenseCategories;

    return Scaffold(
      appBar: AppBar(
        title: Text(_isEditing ? '修改记录' : '记一笔'),
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          if (!_isEditing) ...[
            SegmentedButton<V2RecordMode>(
              key: const Key('v2_record_mode_segment'),
              segments: [
                for (final m in V2RecordMode.values)
                  ButtonSegment(value: m, label: Text(m.label)),
              ],
              selected: {_mode},
              onSelectionChanged: (s) {
                setState(() {
                  _mode = s.first;
                  _errorText = null;
                  _manualCategoryChosen = false;
                  _categoryId = null;
                  _classification = null;
                  if (_mode == V2RecordMode.income && _accountId == null) {
                    _accountId = accounts.firstOrNull?.id;
                  }
                  if (_mode == V2RecordMode.refund) {
                    _accountId ??= accounts.firstOrNull?.id;
                    _loadRefundableExpenses();
                  }
                });
                _rotateOpIdIfIdle();
              },
            ),
            const SizedBox(height: 16),
          ],

          // 金额输入
          TextField(
            key: const Key('v2_record_amount_input'),
            controller: _amountCtrl,
            keyboardType: const TextInputType.numberWithOptions(decimal: true),
            decoration: InputDecoration(
              labelText: _mode == V2RecordMode.transfer &&
                      _feeMode == V2TransferFeeMode.includedInTotal
                  ? '总扣款金额（含手续费，元）'
                  : '金额（元）',
              prefixText: '¥ ',
              border: const OutlineInputBorder(),
            ),
            onChanged: (_) => setState(() {}),
          ),
          const SizedBox(height: 14),

          // 账户选择区域
          if (_mode == V2RecordMode.expense) ...[
            DropdownButtonFormField<String?>(
              key: const Key('v2_record_account_dropdown'),
              initialValue: _accountId,
              decoration: const InputDecoration(
                labelText: '扣款账户（现金不依赖任何支付平台）',
                border: OutlineInputBorder(),
              ),
              items: [
                const DropdownMenuItem<String?>(
                  value: null,
                  child: Text('暂不确定（先计消费，账户待核对）'),
                ),
                for (final a in accounts)
                  DropdownMenuItem<String?>(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setState(() => _accountId = v),
            ),
          ] else if (_mode == V2RecordMode.income ||
              _mode == V2RecordMode.refund) ...[
            DropdownButtonFormField<String>(
              key: const Key('v2_record_account_dropdown'),
              initialValue: accounts.any((a) => a.id == _accountId)
                  ? _accountId
                  : accounts.firstOrNull?.id,
              decoration: InputDecoration(
                labelText: _mode == V2RecordMode.refund ? '退款到账账户' : '到账账户',
                border: const OutlineInputBorder(),
              ),
              items: [
                for (final a in accounts)
                  DropdownMenuItem<String>(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setState(() => _accountId = v),
            ),
          ] else if (_mode == V2RecordMode.transfer) ...[
            DropdownButtonFormField<String>(
              key: const Key('v2_transfer_from_dropdown'),
              initialValue: accounts.any((a) => a.id == _accountId)
                  ? _accountId
                  : accounts.firstOrNull?.id,
              decoration: const InputDecoration(
                labelText: '转出账户',
                border: OutlineInputBorder(),
              ),
              items: [
                for (final a in accounts)
                  DropdownMenuItem<String>(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setState(() => _accountId = v),
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String?>(
              key: const Key('v2_transfer_to_dropdown'),
              initialValue: _toAccountId,
              decoration: const InputDecoration(
                labelText: '转入账户（未到账可选在途）',
                border: OutlineInputBorder(),
              ),
              items: [
                const DropdownMenuItem<String?>(
                  value: null,
                  child: Text('尚未到账（先记在途本金）'),
                ),
                for (final a in accounts)
                  DropdownMenuItem<String?>(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setState(() => _toAccountId = v),
            ),
            const SizedBox(height: 12),
            TextField(
              key: const Key('v2_transfer_fee_input'),
              controller: _feeCtrl,
              keyboardType:
                  const TextInputType.numberWithOptions(decimal: true),
              decoration: const InputDecoration(
                labelText: '手续费（元，无手续费留空）',
                prefixText: '¥ ',
                border: OutlineInputBorder(),
              ),
              onChanged: (_) => setState(() {}),
            ),
            if (_feeCtrl.text.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              SegmentedButton<V2TransferFeeMode>(
                segments: const [
                  ButtonSegment(
                    value: V2TransferFeeMode.extraFee,
                    label: Text('另扣手续费'),
                  ),
                  ButtonSegment(
                    value: V2TransferFeeMode.includedInTotal,
                    label: Text('总扣款含手续费'),
                  ),
                ],
                selected: {_feeMode},
                onSelectionChanged: (s) => setState(() => _feeMode = s.first),
              ),
            ],
            const SizedBox(height: 8),
            Container(
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: Theme.of(context)
                    .colorScheme
                    .surfaceContainerHighest
                    .withValues(alpha: 0.5),
                borderRadius: BorderRadius.circular(8),
              ),
              child: Text(
                _transferPreviewText(),
                key: const Key('v2_transfer_preview_text'),
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ),
          ],

          // 退款原单选择
          if (_mode == V2RecordMode.refund && !_isEditing) ...[
            const SizedBox(height: 14),
            DropdownButtonFormField<String>(
              key: const Key('v2_refund_original_dropdown'),
              initialValue: _refundableExpenses
                      .any((e) => e.transaction.id == _refundOriginalTxId)
                  ? _refundOriginalTxId
                  : null,
              decoration: const InputDecoration(
                labelText: '关联原消费记录（净消费将冲减原消费月）',
                border: OutlineInputBorder(),
              ),
              items: [
                for (final e in _refundableExpenses)
                  DropdownMenuItem(
                    value: e.transaction.id,
                    child: Text(
                      '${e.transaction.bizDate} '
                      '${e.transaction.payee.isNotEmpty ? e.transaction.payee : '未填商家'} '
                      '可退 ${V2Money.formatCents(e.netAmountCents)}',
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
              ],
              onChanged: (v) => setState(() => _refundOriginalTxId = v),
            ),
          ],

          // 商家与实时分类建议（仅收支）
          if (_mode == V2RecordMode.expense || _mode == V2RecordMode.income) ...[
            const SizedBox(height: 14),
            TextField(
              key: const Key('v2_record_payee_input'),
              controller: _payeeCtrl,
              decoration: const InputDecoration(
                labelText: '商家 / 收款方（可选）',
                hintText: '例如：二食堂、美团单车、现金早餐铺',
                border: OutlineInputBorder(),
              ),
            ),
            if (_classification != null) ...[
              const SizedBox(height: 6),
              Text(
                '分类建议：${_classification!.source.label}'
                '${_classification!.matchedKeyword != null ? '（命中「${_classification!.matchedKeyword}」）' : ''}',
                key: const Key('v2_classify_hint'),
                style: Theme.of(context).textTheme.bodySmall,
              ),
            ],
            const SizedBox(height: 12),
            const Text('分类（可留待分类）', style: TextStyle(fontSize: 13)),
            const SizedBox(height: 6),
            Wrap(
              spacing: 8,
              runSpacing: 6,
              children: [
                ChoiceChip(
                  label: const Text('待分类'),
                  selected: _categoryId == null,
                  onSelected: (_) => setState(() {
                    _categoryId = null;
                    _manualCategoryChosen = true;
                  }),
                ),
                for (final cat in cats)
                  ChoiceChip(
                    avatar: Icon(
                      IconRegistry.resolve(cat.iconName),
                      size: 16,
                      color: Color(cat.colorValue),
                    ),
                    label: Text(cat.name),
                    selected: _categoryId == cat.id,
                    onSelected: (_) => setState(() {
                      _categoryId = cat.id;
                      _manualCategoryChosen = true;
                    }),
                  ),
              ],
            ),
            if (_payeeCtrl.text.trim().isNotEmpty && _categoryId != null) ...[
              const SizedBox(height: 8),
              SwitchListTile(
                key: const Key('v2_remember_rule_switch'),
                contentPadding: EdgeInsets.zero,
                title: const Text('以后遇到同商家也这样记'),
                subtitle: const Text('写入私人记忆本，手记/选图/导入统一生效'),
                value: _rememberRule,
                onChanged: (v) => setState(() => _rememberRule = v),
              ),
            ],
          ],

          const SizedBox(height: 14),
          TextField(
            key: const Key('v2_record_date_input'),
            controller: _dateCtrl,
            decoration: InputDecoration(
              labelText: _mode == V2RecordMode.refund
                  ? '实际退款到账日期（YYYY-MM-DD）'
                  : '发生日期（YYYY-MM-DD）',
              border: const OutlineInputBorder(),
            ),
          ),
          if (_mode == V2RecordMode.transfer && _toAccountId != null) ...[
            const SizedBox(height: 12),
            TextField(
              key: const Key('v2_transfer_arrival_date_input'),
              controller: _arrivalDateCtrl,
              decoration: const InputDecoration(
                labelText: '实际到账日期（YYYY-MM-DD）',
                border: OutlineInputBorder(),
              ),
            ),
          ],
          const SizedBox(height: 12),
          TextField(
            key: const Key('v2_record_note_input'),
            controller: _noteCtrl,
            decoration: const InputDecoration(
              labelText: '备注（可选）',
              border: OutlineInputBorder(),
            ),
          ),

          if (_errorText != null) ...[
            const SizedBox(height: 12),
            Text(
              _errorText!,
              key: const Key('v2_record_error_text'),
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
          ],
          const SizedBox(height: 16),
        ],
      ),
      bottomNavigationBar: SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
          child: FilledButton.icon(
            key: const Key('v2_record_submit_btn'),
            onPressed: _submitting ? null : _submit,
            icon: _submitting
                ? const SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  )
                : const Icon(Icons.check_rounded),
            label: Text(
              _submitting ? '正在保存...' : (_isEditing ? '保存修改' : '保存'),
            ),
          ),
        ),
      ),
    );
  }
}

/// 交易详情与快捷变更弹窗（补账户、在途到账/退回、关联退款、编辑、撤销）。
Future<void> showV2TransactionDetailSheet({
  required BuildContext context,
  required LedgerV2Controller controller,
  required V2TransactionListItem item,
}) async {
  final tx = item.transaction;
  await showModalBottomSheet<void>(
    context: context,
    showDragHandle: true,
    isScrollControlled: true,
    builder: (ctx) {
      return SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 4, 16, 20),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '${tx.kind.label} · ${tx.status.label}',
                style: Theme.of(ctx).textTheme.labelMedium,
              ),
              const SizedBox(height: 4),
              Text(
                '${tx.payee.isNotEmpty ? tx.payee : (item.categoryName ?? tx.kind.label)}  '
                '${V2Money.formatCents(tx.amountCents)}',
                style: Theme.of(ctx)
                    .textTheme
                    .titleLarge
                    ?.copyWith(fontWeight: FontWeight.bold),
              ),
              const SizedBox(height: 8),
              Text(
                '日期：${tx.bizDate} · 来源：${tx.source}'
                '${item.linkedRefundTotalCents > 0 ? ' · 已退 ${V2Money.formatCents(item.linkedRefundTotalCents)}（净额 ${V2Money.formatCents(item.netAmountCents)}）' : ''}',
                style: Theme.of(ctx).textTheme.bodySmall,
              ),
              if (tx.note.isNotEmpty) ...[
                const SizedBox(height: 4),
                Text('备注：${tx.note}', style: Theme.of(ctx).textTheme.bodySmall),
              ],
              if (item.activeEntries.isNotEmpty) ...[
                const SizedBox(height: 8),
                for (final e in item.activeEntries)
                  Text(
                    '账户变动：${item.accountNames[e.accountId] ?? e.accountId} '
                    '${V2Money.formatCents(e.deltaCents, showPlus: true)} '
                    '（${e.role.label} · ${e.entryDate}）',
                    style: Theme.of(ctx).textTheme.bodySmall,
                  ),
              ],
              const Divider(height: 24),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  if (tx.status == V2TxStatus.pendingAccount)
                    FilledButton.tonalIcon(
                      key: const Key('v2_detail_assign_account_btn'),
                      icon: const Icon(Icons.account_balance_wallet_outlined),
                      label: const Text('补选扣款账户'),
                      onPressed: () async {
                        Navigator.pop(ctx);
                        await _showAssignAccountDialog(
                          context: context,
                          controller: controller,
                          tx: tx,
                        );
                      },
                    ),
                  if (tx.kind == V2TxKind.transfer &&
                      tx.status == V2TxStatus.inTransit) ...[
                    FilledButton.tonalIcon(
                      key: const Key('v2_detail_complete_transfer_btn'),
                      icon: const Icon(Icons.done_all_rounded),
                      label: const Text('确认到账'),
                      onPressed: () async {
                        Navigator.pop(ctx);
                        await _showCompleteTransferDialog(
                          context: context,
                          controller: controller,
                          item: item,
                        );
                      },
                    ),
                    OutlinedButton.icon(
                      key: const Key('v2_detail_return_transfer_btn'),
                      icon: const Icon(Icons.undo_rounded),
                      label: const Text('退回原账户'),
                      onPressed: () async {
                        Navigator.pop(ctx);
                        await controller.returnTransfer(
                          operationId:
                              controller.generateOperationId('return_transfer'),
                          transferTxId: tx.id,
                          expectedRecordVersion: tx.recordVersion,
                          returnedAt: controller.now.millisecondsSinceEpoch,
                          returnDate: controller.todayYmd,
                        );
                      },
                    ),
                  ],
                  if ((tx.kind == V2TxKind.expense || tx.kind == V2TxKind.fee) &&
                      tx.status != V2TxStatus.voided &&
                      item.netAmountCents > 0)
                    OutlinedButton.icon(
                      key: const Key('v2_detail_refund_btn'),
                      icon: const Icon(Icons.replay_rounded),
                      label: const Text('记关联退款'),
                      onPressed: () {
                        Navigator.pop(ctx);
                        Navigator.push<void>(
                          context,
                          MaterialPageRoute<void>(
                            builder: (_) => V2RecordPage(
                              controller: controller,
                              initialMode: V2RecordMode.refund,
                              prefillRefundOriginalTx: tx,
                            ),
                          ),
                        );
                      },
                    ),
                  if (tx.kind != V2TxKind.transfer &&
                      tx.status != V2TxStatus.voided)
                    OutlinedButton.icon(
                      key: const Key('v2_detail_edit_btn'),
                      icon: const Icon(Icons.edit_outlined),
                      label: const Text('修改'),
                      onPressed: () {
                        Navigator.pop(ctx);
                        Navigator.push<void>(
                          context,
                          MaterialPageRoute<void>(
                            builder: (_) => V2RecordPage(
                              controller: controller,
                              existingItem: item,
                            ),
                          ),
                        );
                      },
                    ),
                  if (tx.status != V2TxStatus.voided)
                    TextButton.icon(
                      key: const Key('v2_detail_void_btn'),
                      style: TextButton.styleFrom(
                        foregroundColor: Theme.of(ctx).colorScheme.error,
                      ),
                      icon: const Icon(Icons.delete_outline),
                      label: const Text('撤销'),
                      onPressed: () async {
                        Navigator.pop(ctx);
                        await _confirmVoid(
                          context: context,
                          controller: controller,
                          tx: tx,
                        );
                      },
                    ),
                ],
              ),
            ],
          ),
        ),
      );
    },
  );
}

Future<void> _showAssignAccountDialog({
  required BuildContext context,
  required LedgerV2Controller controller,
  required V2Transaction tx,
}) async {
  var selectedAcc = controller.activeAccounts.firstOrNull?.id;
  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setLocal) => AlertDialog(
        title: const Text('补选扣款账户'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '当前已计消费 ${V2Money.formatCents(tx.amountCents)}，补选账户后仅扣减该账户余额，不重复增加消费总额。',
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String>(
              initialValue: selectedAcc,
              decoration: const InputDecoration(labelText: '实际扣款账户'),
              items: [
                for (final a in controller.activeAccounts)
                  DropdownMenuItem(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setLocal(() => selectedAcc = v),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('稍后处理'),
          ),
          FilledButton(
            onPressed: selectedAcc == null
                ? null
                : () async {
                    await controller.assignAccount(
                      operationId: controller.generateOperationId('assign_acc'),
                      transactionId: tx.id,
                      expectedRecordVersion: tx.recordVersion,
                      accountId: selectedAcc!,
                    );
                    if (ctx.mounted) Navigator.pop(ctx);
                  },
            child: const Text('确认补扣'),
          ),
        ],
      ),
    ),
  );
}

Future<void> _showCompleteTransferDialog({
  required BuildContext context,
  required LedgerV2Controller controller,
  required V2TransactionListItem item,
}) async {
  final fromAcc = item.activeEntries.firstOrNull?.accountId;
  final candidates =
      controller.activeAccounts.where((a) => a.id != fromAcc).toList();
  var toAcc = candidates.firstOrNull?.id;
  final dateCtrl = TextEditingController(text: controller.todayYmd);

  await showDialog<void>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setLocal) => AlertDialog(
        title: const Text('确认在途本金到账'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            DropdownButtonFormField<String>(
              initialValue: toAcc,
              decoration: const InputDecoration(labelText: '转入到账账户'),
              items: [
                for (final a in candidates)
                  DropdownMenuItem(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setLocal(() => toAcc = v),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: dateCtrl,
              decoration: const InputDecoration(labelText: '到账日期（YYYY-MM-DD）'),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: toAcc == null
                ? null
                : () async {
                    await controller.completeTransfer(
                      operationId:
                          controller.generateOperationId('complete_transfer'),
                      transferTxId: item.transaction.id,
                      expectedRecordVersion: item.transaction.recordVersion,
                      toAccountId: toAcc!,
                      arrivedAt: controller.now.millisecondsSinceEpoch,
                      arrivalDate: dateCtrl.text.trim(),
                    );
                    if (ctx.mounted) Navigator.pop(ctx);
                  },
            child: const Text('确认到账'),
          ),
        ],
      ),
    ),
  );
}

Future<void> _confirmVoid({
  required BuildContext context,
  required LedgerV2Controller controller,
  required V2Transaction tx,
}) async {
  var voidFees = tx.kind == V2TxKind.transfer;
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (ctx) => StatefulBuilder(
      builder: (ctx, setLocal) => AlertDialog(
        title: const Text('撤销这笔记录？'),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              '撤销后金额 ${V2Money.formatCents(tx.amountCents)} 将不再计入统计与余额，且重新导入同一账单时不会悄悄复活。',
            ),
            if (tx.kind == V2TxKind.transfer) ...[
              const SizedBox(height: 8),
              CheckboxListTile(
                contentPadding: EdgeInsets.zero,
                title: const Text('同时撤销关联转账手续费'),
                value: voidFees,
                onChanged: (v) => setLocal(() => voidFees = v ?? false),
              ),
            ],
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认撤销'),
          ),
        ],
      ),
    ),
  );
  if (confirmed != true) return;
  try {
    await controller.voidTransaction(
      operationId: controller.generateOperationId('void_tx'),
      transactionId: tx.id,
      expectedRecordVersion: tx.recordVersion,
      voidLinkedFees: voidFees,
    );
  } catch (e) {
    if (!context.mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(e is V2BridgeException ? e.message : e.toString()),
      ),
    );
  }
}
