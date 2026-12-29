import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 历史主动纠错页（T10）：仅作用于新版账本，绝不改旧库；必须先预览月度差额再确认应用。
class V2HistoricalCorrectionPage extends StatefulWidget {
  const V2HistoricalCorrectionPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2HistoricalCorrectionPage> createState() =>
      _V2HistoricalCorrectionPageState();
}

class _V2HistoricalCorrectionPageState
    extends State<V2HistoricalCorrectionPage> {
  int _modeIndex = 0; // 0: 旧退款收入转关联退款; 1: 旧提现/转账对转本人转账
  List<V2TransactionListItem> _expenses = const [];
  List<V2TransactionListItem> _incomes = const [];

  String? _selectedLegacyIncomeId;
  String? _selectedOriginalExpenseId;
  String? _selectedOutgoingExpenseId;
  String? _selectedIncomingIncomeId;
  String? _toAccountId;
  final TextEditingController _feeCtrl = TextEditingController();

  V2HistoricalCorrectionPreview? _preview;
  String? _errorText;
  String? _successText;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _toAccountId = widget.controller.activeAccounts.firstOrNull?.id;
    _loadCandidates();
  }

  @override
  void dispose() {
    _feeCtrl.dispose();
    super.dispose();
  }

  Future<void> _loadCandidates() async {
    try {
      final expSnap = await widget.controller.client.queryTransactions(
        filter: const V2TransactionQueryFilter(kinds: {V2TxKind.expense}),
      );
      final incSnap = await widget.controller.client.queryTransactions(
        filter: const V2TransactionQueryFilter(kinds: {V2TxKind.income}),
      );
      if (!mounted) return;
      setState(() {
        _expenses = expSnap.data.items;
        _incomes = incSnap.data.items;
        _selectedOriginalExpenseId ??= _expenses.firstOrNull?.transaction.id;
        _selectedOutgoingExpenseId ??= _expenses.firstOrNull?.transaction.id;
        _selectedLegacyIncomeId ??= _incomes.firstOrNull?.transaction.id;
      });
    } catch (_) {
      // 忽略初始拉取异常
    }
  }

  Future<void> _runPreview() async {
    setState(() {
      _busy = true;
      _errorText = null;
      _successText = null;
      _preview = null;
    });
    try {
      late final V2HistoricalCorrectionPreview preview;
      if (_modeIndex == 0) {
        final inc = _incomes.firstWhere(
          (i) => i.transaction.id == _selectedLegacyIncomeId,
        );
        final exp = _expenses.firstWhere(
          (e) => e.transaction.id == _selectedOriginalExpenseId,
        );
        preview =
            await widget.controller.client.previewConvertLegacyIncomeToRefund(
          legacyIncomeTxId: inc.transaction.id,
          expectedLegacyIncomeVersion: inc.transaction.recordVersion,
          originalExpenseTxId: exp.transaction.id,
        );
      } else {
        final out = _expenses.firstWhere(
          (e) => e.transaction.id == _selectedOutgoingExpenseId,
        );
        final inc = _selectedIncomingIncomeId == null
            ? null
            : _incomes.firstWhere(
                (i) => i.transaction.id == _selectedIncomingIncomeId,
              );
        final feeCents = _feeCtrl.text.trim().isEmpty
            ? 0
            : (V2Money.parseNonNegativeYuanToCents(_feeCtrl.text) ?? -1);
        if (feeCents < 0 || _toAccountId == null) {
          throw const V2BridgeException('VALIDATION_ERROR', '请填写有效手续费并选择转入账户');
        }
        preview = await widget.controller.client
            .previewConvertLegacyExpensePairToTransfer(
          outgoingExpenseTxId: out.transaction.id,
          expectedOutgoingVersion: out.transaction.recordVersion,
          incomingIncomeTxId: inc?.transaction.id,
          expectedIncomingVersion: inc?.transaction.recordVersion,
          toAccountId: _toAccountId!,
          feeCents: feeCents,
        );
      }
      if (!mounted) return;
      setState(() {
        _preview = preview;
        _busy = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _applyCorrection() async {
    if (_preview == null || _busy) return;
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      if (_modeIndex == 0) {
        final inc = _incomes.firstWhere(
          (i) => i.transaction.id == _selectedLegacyIncomeId,
        );
        await widget.controller.runIdempotentAction(
          operationId: widget.controller.generateOperationId('corr_refund'),
          execute: (ctx) =>
              widget.controller.client.applyConvertLegacyIncomeToRefund(
            ctx: ctx,
            legacyIncomeTxId: inc.transaction.id,
            expectedLegacyIncomeVersion: inc.transaction.recordVersion,
            originalExpenseTxId: _selectedOriginalExpenseId!,
          ),
        );
      } else {
        final out = _expenses.firstWhere(
          (e) => e.transaction.id == _selectedOutgoingExpenseId,
        );
        final inc = _selectedIncomingIncomeId == null
            ? null
            : _incomes.firstWhere(
                (i) => i.transaction.id == _selectedIncomingIncomeId,
              );
        final feeCents = _feeCtrl.text.trim().isEmpty
            ? 0
            : (V2Money.parseNonNegativeYuanToCents(_feeCtrl.text) ?? 0);
        await widget.controller.runIdempotentAction(
          operationId: widget.controller.generateOperationId('corr_transfer'),
          execute: (ctx) =>
              widget.controller.client.applyConvertLegacyExpensePairToTransfer(
            ctx: ctx,
            outgoingExpenseTxId: out.transaction.id,
            expectedOutgoingVersion: out.transaction.recordVersion,
            incomingIncomeTxId: inc?.transaction.id,
            expectedIncomingVersion: inc?.transaction.recordVersion,
            toAccountId: _toAccountId!,
            feeCents: feeCents,
          ),
        );
      }
      await _loadCandidates();
      if (!mounted) return;
      setState(() {
        _preview = null;
        _busy = false;
        _successText = '历史纠错已完成，仅预览范围内的月份与记录发生变化，旧库原件未被改动。';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('历史旧账主动纠错')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          SegmentedButton<int>(
            segments: const [
              ButtonSegment(value: 0, label: Text('旧退款收入→关联退款')),
              ButtonSegment(value: 1, label: Text('旧提现记录→本人转账')),
            ],
            selected: {_modeIndex},
            onSelectionChanged: (s) => setState(() {
              _modeIndex = s.first;
              _preview = null;
              _errorText = null;
            }),
          ),
          const SizedBox(height: 16),
          if (_modeIndex == 0) ...[
            DropdownButtonFormField<String>(
              key: const Key('v2_corr_legacy_income_dropdown'),
              initialValue: _incomes
                      .any((i) => i.transaction.id == _selectedLegacyIncomeId)
                  ? _selectedLegacyIncomeId
                  : null,
              decoration: const InputDecoration(
                labelText: '选择旧式「收入」退款记录',
                border: OutlineInputBorder(),
              ),
              items: [
                for (final i in _incomes)
                  DropdownMenuItem(
                    value: i.transaction.id,
                    child: Text(
                      '${i.transaction.bizDate} ${i.transaction.payee} '
                      '${V2Money.formatCents(i.transaction.amountCents)}',
                    ),
                  ),
              ],
              onChanged: (v) => setState(() {
                _selectedLegacyIncomeId = v;
                _preview = null;
              }),
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String>(
              key: const Key('v2_corr_original_expense_dropdown'),
              initialValue: _expenses
                      .any((e) => e.transaction.id == _selectedOriginalExpenseId)
                  ? _selectedOriginalExpenseId
                  : null,
              decoration: const InputDecoration(
                labelText: '选择对应的原支出记录',
                border: OutlineInputBorder(),
              ),
              items: [
                for (final e in _expenses)
                  DropdownMenuItem(
                    value: e.transaction.id,
                    child: Text(
                      '${e.transaction.bizDate} ${e.transaction.payee} '
                      '${V2Money.formatCents(e.transaction.amountCents)}',
                    ),
                  ),
              ],
              onChanged: (v) => setState(() {
                _selectedOriginalExpenseId = v;
                _preview = null;
              }),
            ),
          ] else ...[
            DropdownButtonFormField<String>(
              initialValue: _expenses
                      .any((e) => e.transaction.id == _selectedOutgoingExpenseId)
                  ? _selectedOutgoingExpenseId
                  : null,
              decoration: const InputDecoration(
                labelText: '选择原转出支出记录',
                border: OutlineInputBorder(),
              ),
              items: [
                for (final e in _expenses)
                  DropdownMenuItem(
                    value: e.transaction.id,
                    child: Text(
                      '${e.transaction.bizDate} ${e.transaction.payee} '
                      '${V2Money.formatCents(e.transaction.amountCents)}',
                    ),
                  ),
              ],
              onChanged: (v) => setState(() {
                _selectedOutgoingExpenseId = v;
                _preview = null;
              }),
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String?>(
              initialValue: _selectedIncomingIncomeId,
              decoration: const InputDecoration(
                labelText: '对应转入收入记录（可选）',
                border: OutlineInputBorder(),
              ),
              items: [
                const DropdownMenuItem<String?>(
                  value: null,
                  child: Text('无对应旧收入记录'),
                ),
                for (final i in _incomes)
                  DropdownMenuItem<String?>(
                    value: i.transaction.id,
                    child: Text(
                      '${i.transaction.bizDate} ${i.transaction.payee} '
                      '${V2Money.formatCents(i.transaction.amountCents)}',
                    ),
                  ),
              ],
              onChanged: (v) => setState(() {
                _selectedIncomingIncomeId = v;
                _preview = null;
              }),
            ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String>(
              initialValue: _toAccountId,
              decoration: const InputDecoration(
                labelText: '转入账户',
                border: OutlineInputBorder(),
              ),
              items: [
                for (final a in widget.controller.activeAccounts)
                  DropdownMenuItem(value: a.id, child: Text(a.name)),
              ],
              onChanged: (v) => setState(() {
                _toAccountId = v;
                _preview = null;
              }),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: _feeCtrl,
              keyboardType:
                  const TextInputType.numberWithOptions(decimal: true),
              decoration: const InputDecoration(
                labelText: '其中手续费（元，默认 0）',
                border: OutlineInputBorder(),
              ),
            ),
          ],
          const SizedBox(height: 14),
          FilledButton.tonal(
            key: const Key('v2_corr_preview_btn'),
            onPressed: _busy ? null : _runPreview,
            child: const Text('预览受影响月份差额'),
          ),
          if (_errorText != null) ...[
            const SizedBox(height: 12),
            Text(
              _errorText!,
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
          ],
          if (_successText != null) ...[
            const SizedBox(height: 12),
            Card(
              color: Theme.of(context).colorScheme.primaryContainer,
              child: Padding(
                padding: const EdgeInsets.all(12),
                child: Text(
                  _successText!,
                  key: const Key('v2_corr_success_text'),
                ),
              ),
            ),
          ],
          if (_preview != null) ...[
            const SizedBox(height: 14),
            Card(
              key: const Key('v2_corr_preview_card'),
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text(
                      '预览变化（仅影响下列月份）',
                      style: TextStyle(fontWeight: FontWeight.bold),
                    ),
                    const SizedBox(height: 6),
                    for (final d in _preview!.monthlyDeltas)
                      Text(
                        '• ${d.yearMonth}：净消费 ${V2Money.formatCents(d.beforeNetExpenseCents)} → '
                        '${V2Money.formatCents(d.afterNetExpenseCents)}；'
                        '普通收入 ${V2Money.formatCents(d.beforeOrdinaryIncomeCents)} → '
                        '${V2Money.formatCents(d.afterOrdinaryIncomeCents)}',
                      ),
                    const SizedBox(height: 6),
                    Text(
                      '全部账户总余额净变化：${V2Money.formatCents(_preview!.totalBalanceChangeCents, showPlus: true)}',
                    ),
                    const SizedBox(height: 12),
                    FilledButton(
                      key: const Key('v2_corr_apply_btn'),
                      onPressed: _busy ? null : _applyCorrection,
                      child: Text(_busy ? '正在应用...' : '确认应用纠错'),
                    ),
                  ],
                ),
              ),
            ),
          ],
        ],
      ),
    );
  }
}
