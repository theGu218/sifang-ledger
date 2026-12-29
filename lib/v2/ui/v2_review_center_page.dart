import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 待核对卡中心（M4 步骤 ②「补与核」）。
///
/// 每张卡片严格先明示「现在算了多少」，再说明「确认后会变什么」；
/// 退出页面始终保留未决项，核实或忽略结案时由 Kotlin 同事务清理临时线索（R07）。
class V2ReviewCenterPage extends StatefulWidget {
  const V2ReviewCenterPage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2ReviewCenterPage> createState() => _V2ReviewCenterPageState();
}

class _V2ReviewCenterPageState extends State<V2ReviewCenterPage> {
  final Map<String, V2TransactionListItem> _txCache =
      <String, V2TransactionListItem>{};
  bool _loadingDetails = false;

  @override
  void initState() {
    super.initState();
    widget.controller.addListener(_onChanged);
    _loadReferencedTransactions();
  }

  @override
  void dispose() {
    widget.controller.removeListener(_onChanged);
    super.dispose();
  }

  void _onChanged() {
    if (mounted) {
      setState(() {});
      _loadReferencedTransactions();
    }
  }

  Future<void> _loadReferencedTransactions() async {
    final ids = <String>{};
    for (final item in widget.controller.openReviews) {
      if (item.primaryTxId != null) ids.add(item.primaryTxId!);
      ids.addAll(item.candidateTxIds);
    }
    if (ids.isEmpty) return;
    setState(() => _loadingDetails = true);
    try {
      final snap = await widget.controller.client.queryTransactions(
        filter: V2TransactionQueryFilter(
          txIds: ids.toList(),
          includeVoided: true,
        ),
      );
      if (!mounted) return;
      setState(() {
        _txCache
          ..clear()
          ..addEntries(
            snap.data.items.map((e) => MapEntry(e.transaction.id, e)),
          );
        _loadingDetails = false;
      });
    } catch (_) {
      if (mounted) setState(() => _loadingDetails = false);
    }
  }

  String _currentCountedBanner(V2ReviewItem item) {
    final primary = item.primaryTxId == null ? null : _txCache[item.primaryTxId!];
    final clueAmt = item.clue?.amountCents;
    switch (item.kind) {
      case V2ReviewItemKind.missingAccount:
        final amt = primary?.transaction.amountCents ?? clueAmt ?? 0;
        return '现在算了多少：已计消费 ${V2Money.formatCents(amt)}，还没扣具体账户';
      case V2ReviewItemKind.suspectedDuplicate:
      case V2ReviewItemKind.statusConflict:
        final amt = primary?.transaction.amountCents ?? clueAmt ?? 0;
        return '现在算了多少：两条记录，目前只计了 ${V2Money.formatCents(amt)}（未发生第二次扣款）';
      case V2ReviewItemKind.ambiguousClue:
        return '现在算了多少：有付款线索，目前算作 ¥0.00（尚未计入账本）';
      case V2ReviewItemKind.refundUnmatched:
        return '现在算了多少：退款到账线索，目前算作 ¥0.00（原消费待确认）';
      case V2ReviewItemKind.voidedReappeared:
        return '现在算了多少：原记录已撤销，目前算作 ¥0.00';
    }
  }

  Future<void> _handleResolveMissingAccount(V2ReviewItem item) async {
    final primary = item.primaryTxId == null ? null : _txCache[item.primaryTxId!];
    if (primary == null) return;
    var accId = widget.controller.activeAccounts.firstOrNull?.id;
    final opId = widget.controller.generateOperationId('rev_miss_acc');
    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          title: const Text('补选实际扣款账户'),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '确认后变化：从所选账户补扣 ${V2Money.formatCents(primary.transaction.amountCents)}，'
                '本月消费总额不变，并清理临时核对线索。',
              ),
              const SizedBox(height: 12),
              DropdownButtonFormField<String>(
                key: const Key('v2_review_account_dropdown'),
                initialValue: accId,
                decoration: const InputDecoration(labelText: '扣款账户'),
                items: [
                  for (final a in widget.controller.activeAccounts)
                    DropdownMenuItem(value: a.id, child: Text(a.name)),
                ],
                onChanged: (v) => setLocal(() => accId = v),
              ),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('稍后处理'),
            ),
            FilledButton(
              key: const Key('v2_review_confirm_btn'),
              onPressed: accId == null
                  ? null
                  : () async {
                      await widget.controller.runIdempotentAction(
                        operationId: opId,
                        execute: (c) =>
                            widget.controller.client.resolveMissingAccount(
                          ctx: c,
                          reviewItemId: item.id,
                          expectedReviewVersion: item.recordVersion,
                          expectedTxVersion: primary.transaction.recordVersion,
                          accountId: accId!,
                        ),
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

  Future<void> _handleResolveSame(V2ReviewItem item) async {
    final targetId = item.candidateTxIds.firstOrNull ?? item.primaryTxId;
    final target = targetId == null ? null : _txCache[targetId];
    if (target == null) return;
    String? assignAccId;
    if (target.transaction.status == V2TxStatus.pendingAccount) {
      assignAccId =
          item.clue?.accountId ?? widget.controller.activeAccounts.firstOrNull?.id;
    }
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          title: const Text('确认合并为同一笔？'),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '确认后变化：消费仍只计 ${V2Money.formatCents(target.transaction.amountCents)}（不增加第二笔），'
                '绑定可靠来源防重复，并清除本条临时线索。',
              ),
              if (target.transaction.status == V2TxStatus.pendingAccount) ...[
                const SizedBox(height: 12),
                DropdownButtonFormField<String?>(
                  initialValue: assignAccId,
                  decoration: const InputDecoration(labelText: '顺带补齐扣款账户（可选）'),
                  items: [
                    const DropdownMenuItem<String?>(
                      value: null,
                      child: Text('暂不补账户'),
                    ),
                    for (final a in widget.controller.activeAccounts)
                      DropdownMenuItem<String?>(value: a.id, child: Text(a.name)),
                  ],
                  onChanged: (v) => setLocal(() => assignAccId = v),
                ),
              ],
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('稍后处理'),
            ),
            FilledButton(
              key: const Key('v2_review_confirm_btn'),
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('确认是同一笔'),
            ),
          ],
        ),
      ),
    );
    if (confirmed != true) return;
    await widget.controller.runIdempotentAction(
      operationId: widget.controller.generateOperationId('rev_same'),
      execute: (c) => widget.controller.client.resolveAsSame(
        ctx: c,
        reviewItemId: item.id,
        expectedReviewVersion: item.recordVersion,
        targetTxId: target.transaction.id,
        expectedTargetTxVersion: target.transaction.recordVersion,
        assignAccountId: assignAccId,
      ),
    );
  }

  Future<void> _handleResolveSeparate(V2ReviewItem item) async {
    final clue = item.clue;
    var accId =
        clue?.accountId ?? widget.controller.activeAccounts.firstOrNull?.id;
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          title: const Text('确认为独立两笔？'),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                '确认后变化：保留已有记录，同时新增一笔 '
                '${V2Money.formatCents(clue?.amountCents ?? 0)} 记录并扣减对应账户，随后清除临时线索。',
              ),
              const SizedBox(height: 12),
              DropdownButtonFormField<String?>(
                initialValue: accId,
                decoration: const InputDecoration(labelText: '新记录账户'),
                items: [
                  for (final a in widget.controller.activeAccounts)
                    DropdownMenuItem<String?>(value: a.id, child: Text(a.name)),
                ],
                onChanged: (v) => setLocal(() => accId = v),
              ),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('稍后处理'),
            ),
            FilledButton(
              key: const Key('v2_review_confirm_btn'),
              onPressed: () => Navigator.pop(ctx, true),
              child: const Text('确认记为两笔'),
            ),
          ],
        ),
      ),
    );
    if (confirmed != true) return;
    await widget.controller.runIdempotentAction(
      operationId: widget.controller.generateOperationId('rev_sep'),
      execute: (c) => widget.controller.client.resolveAsSeparate(
        ctx: c,
        reviewItemId: item.id,
        expectedReviewVersion: item.recordVersion,
        accountId: accId,
      ),
    );
  }

  Future<void> _handleResolveAmbiguous(V2ReviewItem item) async {
    final clue = item.clue;
    var txKind = item.kind == V2ReviewItemKind.refundUnmatched
        ? V2TxKind.refund
        : (clue?.txKind ?? V2TxKind.expense);
    final amtCtrl = TextEditingController(
      text: clue?.amountCents != null
          ? (clue!.amountCents! / 100).toStringAsFixed(2)
          : '',
    );
    final payeeCtrl = TextEditingController(text: clue?.payee ?? '');
    final dateCtrl = TextEditingController(
      text: clue?.bizDate ?? widget.controller.todayYmd,
    );
    var accId =
        clue?.accountId ?? widget.controller.activeAccounts.firstOrNull?.id;
    String? err;

    await showDialog<void>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setLocal) => AlertDialog(
          title: const Text('补齐信息并入账'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                DropdownButtonFormField<V2TxKind>(
                  initialValue: txKind,
                  decoration: const InputDecoration(labelText: '记录类型'),
                  items: const [
                    DropdownMenuItem(value: V2TxKind.expense, child: Text('支出')),
                    DropdownMenuItem(value: V2TxKind.income, child: Text('收入')),
                    DropdownMenuItem(value: V2TxKind.refund, child: Text('退款')),
                  ],
                  onChanged: (v) => setLocal(() => txKind = v ?? V2TxKind.expense),
                ),
                TextField(
                  controller: amtCtrl,
                  keyboardType:
                      const TextInputType.numberWithOptions(decimal: true),
                  decoration: const InputDecoration(labelText: '实付金额（元）'),
                ),
                TextField(
                  controller: payeeCtrl,
                  decoration: const InputDecoration(labelText: '商家 / 收款方'),
                ),
                TextField(
                  controller: dateCtrl,
                  decoration: const InputDecoration(labelText: '日期（YYYY-MM-DD）'),
                ),
                DropdownButtonFormField<String?>(
                  initialValue: accId,
                  decoration: const InputDecoration(labelText: '账户'),
                  items: [
                    for (final a in widget.controller.activeAccounts)
                      DropdownMenuItem<String?>(value: a.id, child: Text(a.name)),
                  ],
                  onChanged: (v) => setLocal(() => accId = v),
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
              onPressed: () => Navigator.pop(ctx),
              child: const Text('稍后处理'),
            ),
            FilledButton(
              key: const Key('v2_review_confirm_btn'),
              onPressed: () async {
                final cents = V2Money.parsePositiveYuanToCents(amtCtrl.text);
                if (cents == null) {
                  setLocal(() => err = '请输入有效金额');
                  return;
                }
                await widget.controller.runIdempotentAction(
                  operationId: widget.controller.generateOperationId('rev_amb'),
                  execute: (c) => widget.controller.client.resolveAmbiguousClue(
                    ctx: c,
                    reviewItemId: item.id,
                    expectedReviewVersion: item.recordVersion,
                    txKind: txKind,
                    amountCents: cents,
                    accountId: accId,
                    occurredAt:
                        clue?.occurredAt ?? widget.controller.now.millisecondsSinceEpoch,
                    bizDate: dateCtrl.text.trim(),
                    payee: payeeCtrl.text.trim(),
                  ),
                );
                if (ctx.mounted) Navigator.pop(ctx);
              },
              child: const Text('确认入账'),
            ),
          ],
        ),
      ),
    );
  }

  Future<void> _handleIgnore(V2ReviewItem item) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('忽略此核对项？'),
        content: const Text('确认后变化：不改变任何账户余额与消费总额，并立即清除该条临时线索。'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('稍后处理'),
          ),
          FilledButton(
            key: const Key('v2_review_confirm_btn'),
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认忽略'),
          ),
        ],
      ),
    );
    if (confirmed != true) return;
    await widget.controller.runIdempotentAction(
      operationId: widget.controller.generateOperationId('rev_ignore'),
      execute: (c) => widget.controller.client.ignoreReviewItem(
        ctx: c,
        reviewItemId: item.id,
        expectedReviewVersion: item.recordVersion,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final reviews = widget.controller.openReviews;
    return Scaffold(
      appBar: AppBar(
        title: Text('待核对（${reviews.length}）'),
      ),
      body: reviews.isEmpty
          ? const Center(
              child: Padding(
                padding: EdgeInsets.all(24),
                child: Text(
                  '当前没有待核对项。\n提示：待核对为零不代表没有漏记，仍可通过官方账单或手记核对补齐。',
                  textAlign: TextAlign.center,
                ),
              ),
            )
          : ListView.builder(
              padding: const EdgeInsets.all(16),
              itemCount: reviews.length,
              itemBuilder: (_, idx) {
                final item = reviews[idx];
                final primary =
                    item.primaryTxId == null ? null : _txCache[item.primaryTxId!];
                final clue = item.clue;
                return Card(
                  key: Key('v2_review_card_${item.id}'),
                  margin: const EdgeInsets.only(bottom: 12),
                  child: Padding(
                    padding: const EdgeInsets.all(14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Chip(
                              label: Text(item.kind.label),
                              visualDensity: VisualDensity.compact,
                            ),
                            const SizedBox(width: 8),
                            if (_loadingDetails)
                              const SizedBox(
                                width: 14,
                                height: 14,
                                child: CircularProgressIndicator(strokeWidth: 2),
                              ),
                          ],
                        ),
                        const SizedBox(height: 6),
                        Container(
                          width: double.infinity,
                          padding: const EdgeInsets.all(10),
                          decoration: BoxDecoration(
                            color: Theme.of(context)
                                .colorScheme
                                .secondaryContainer
                                .withValues(alpha: 0.5),
                            borderRadius: BorderRadius.circular(8),
                          ),
                          child: Text(
                            _currentCountedBanner(item),
                            style: const TextStyle(fontWeight: FontWeight.w600),
                          ),
                        ),
                        const SizedBox(height: 8),
                        Text(item.conflictSummary),
                        if (primary != null || clue != null) ...[
                          const SizedBox(height: 8),
                          Row(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              if (primary != null)
                                Expanded(
                                  child: _SideDetailBox(
                                    title: '账本已有记录',
                                    lines: [
                                      '日期：${primary.transaction.bizDate}',
                                      '金额：${V2Money.formatCents(primary.transaction.amountCents)}',
                                      '商家：${primary.transaction.payee.isEmpty ? '未填' : primary.transaction.payee}',
                                      '来源：${primary.transaction.source}',
                                    ],
                                  ),
                                ),
                              if (primary != null && clue != null)
                                const SizedBox(width: 8),
                              if (clue != null)
                                Expanded(
                                  child: _SideDetailBox(
                                    title: '新到线索（待核）',
                                    lines: [
                                      '日期：${clue.bizDate ?? '未知'}',
                                      '金额：${clue.amountCents == null ? '未知' : V2Money.formatCents(clue.amountCents!)}',
                                      '商家：${clue.payee.isEmpty ? '未填' : clue.payee}',
                                      '来源：${clue.sourceKind.label}${clue.platform.isNotEmpty ? '（${clue.platform}）' : ''}',
                                    ],
                                  ),
                                ),
                            ],
                          ),
                        ],
                        const SizedBox(height: 12),
                        Wrap(
                          spacing: 8,
                          runSpacing: 8,
                          children: [
                            if (item.kind == V2ReviewItemKind.missingAccount)
                              FilledButton(
                                key: Key('v2_review_assign_btn_${item.id}'),
                                onPressed: () =>
                                    _handleResolveMissingAccount(item),
                                child: const Text('补选扣款账户'),
                              ),
                            if (item.kind ==
                                    V2ReviewItemKind.suspectedDuplicate ||
                                item.kind == V2ReviewItemKind.statusConflict) ...[
                              FilledButton(
                                key: Key('v2_review_same_btn_${item.id}'),
                                onPressed: () => _handleResolveSame(item),
                                child: const Text('同一笔'),
                              ),
                              OutlinedButton(
                                key: Key('v2_review_separate_btn_${item.id}'),
                                onPressed: () => _handleResolveSeparate(item),
                                child: const Text('是两笔'),
                              ),
                            ],
                            if (item.kind == V2ReviewItemKind.ambiguousClue ||
                                item.kind == V2ReviewItemKind.refundUnmatched)
                              FilledButton(
                                key: Key('v2_review_post_btn_${item.id}'),
                                onPressed: () => _handleResolveAmbiguous(item),
                                child: const Text('核实并入账'),
                              ),
                            if (item.kind == V2ReviewItemKind.voidedReappeared)
                              FilledButton(
                                onPressed: () =>
                                    widget.controller.runIdempotentAction(
                                  operationId: widget.controller
                                      .generateOperationId('rev_void_keep'),
                                  execute: (c) => widget.controller.client
                                      .resolveVoidedReappeared(
                                    ctx: c,
                                    reviewItemId: item.id,
                                    expectedReviewVersion: item.recordVersion,
                                    repostAsNewTransaction: false,
                                  ),
                                ),
                                child: const Text('维持作废'),
                              ),
                            TextButton(
                              key: Key('v2_review_ignore_btn_${item.id}'),
                              onPressed: () => _handleIgnore(item),
                              child: const Text('忽略'),
                            ),
                            TextButton(
                              onPressed: () => Navigator.maybePop(context),
                              child: const Text('稍后处理'),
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
  }
}

class _SideDetailBox extends StatelessWidget {
  const _SideDetailBox({required this.title, required this.lines});

  final String title;
  final List<String> lines;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(8),
      decoration: BoxDecoration(
        border: Border.all(color: Theme.of(context).dividerColor),
        borderRadius: BorderRadius.circular(8),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            title,
            style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 12),
          ),
          const SizedBox(height: 4),
          for (final l in lines)
            Text(l, style: Theme.of(context).textTheme.bodySmall),
        ],
      ),
    );
  }
}
