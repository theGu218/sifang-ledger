import 'dart:typed_data';

import 'package:file_picker/file_picker.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/services/v2_bill_table_decoder.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 官方账单分批预演导入页（微信 CSV/XLSX、支付宝 CSV）。
///
/// 全程交给 Kotlin `BillImportEngine` 分组预演与确认前变盘复查；
/// 若确认前账本已变化导致任一勾选行漂移，拦截提交并展示漂移详情供重新预演。
class V2BillImportPage extends StatefulWidget {
  const V2BillImportPage({
    super.key,
    required this.controller,
    this.fileBytesLoader,
  });

  final LedgerV2Controller controller;

  /// 测试注入用文件选择器；生产环境默认调用 `FilePicker`。
  final Future<({Uint8List bytes, String fileName})?> Function()? fileBytesLoader;

  @override
  State<V2BillImportPage> createState() => _V2BillImportPageState();
}

class _V2BillImportPageState extends State<V2BillImportPage> {
  DecodedBillTable? _decoded;
  V2StagedImportBatchPreview? _preview;
  final Map<int, bool> _selectionOverrides = <int, bool>{};
  List<V2ImportRowDrift> _drifts = const [];
  String? _statusMessage;
  String? _errorText;
  bool _busy = false;

  Future<void> _pickAndStage() async {
    setState(() {
      _busy = true;
      _errorText = null;
      _statusMessage = null;
      _drifts = const [];
    });
    try {
      Uint8List? bytes;
      String? fileName;
      if (widget.fileBytesLoader != null) {
        final loaded = await widget.fileBytesLoader!();
        if (loaded != null) {
          bytes = loaded.bytes;
          fileName = loaded.fileName;
        }
      } else {
        try {
          final files = await FilePicker.pickFiles(
            type: FileType.custom,
            allowedExtensions: const ['csv', 'xlsx'],
          );
          if (files.isNotEmpty) {
            final f = files.first;
            fileName = f.name;
            bytes = await f.readAsBytes();
          }
        } finally {
          await TempFileCleaner.clearFilePickerTemporaryFiles();
        }
      }
      if (bytes == null || fileName == null) {
        if (mounted) setState(() => _busy = false);
        return;
      }
      final decoded = V2BillTableDecoder.decode(
        bytes: bytes,
        fileName: fileName,
      );
      _decoded = decoded;
      await _stageDecoded(decoded);
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _stageDecoded(DecodedBillTable decoded) async {
    setState(() {
      _busy = true;
      _errorText = null;
      _drifts = const [];
    });
    try {
      final res = await widget.controller.runIdempotentAction(
        operationId: widget.controller.generateOperationId('stage_import'),
        execute: (ctx) => widget.controller.client.stageAndPreviewImport(
          ctx: ctx,
          platform: decoded.platform,
          fileName: decoded.fileName,
          fileFingerprint: decoded.fileFingerprint,
          rows: decoded.rows,
        ),
      );
      if (!mounted) return;
      setState(() {
        _preview = res.outcome.data;
        _selectionOverrides
          ..clear()
          ..addEntries(
            res.outcome.data.rows.map((r) => MapEntry(r.rowIndex, r.selected)),
          );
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

  Future<void> _confirmImport() async {
    final preview = _preview;
    if (preview == null || _busy) return;
    setState(() {
      _busy = true;
      _errorText = null;
      _drifts = const [];
    });
    try {
      final overrides = <V2ImportRowOverride>[
        for (final r in preview.rows)
          if (_selectionOverrides[r.rowIndex] != null &&
              _selectionOverrides[r.rowIndex] != r.selected)
            V2ImportRowOverride(
              rowIndex: r.rowIndex,
              selected: _selectionOverrides[r.rowIndex],
            ),
      ];
      final res = await widget.controller.runIdempotentAction(
        operationId: widget.controller.generateOperationId('confirm_import'),
        execute: (ctx) => widget.controller.client.confirmImportBatch(
          ctx: ctx,
          batchId: preview.batchId,
          expectedPreviewRevision: preview.previewRevision,
          overrides: overrides,
        ),
      );
      if (!mounted) return;
      final commit = res.outcome.data;
      if (commit.status == V2ImportCommitStatus.revalidationRequired) {
        setState(() {
          _busy = false;
          _drifts = commit.drifts;
          _errorText = commit.message.isNotEmpty
              ? commit.message
              : '确认前账本已变化，已拦截导入，请重新预演核对';
        });
        return;
      }
      setState(() {
        _busy = false;
        _preview = null;
        _statusMessage = '导入完成：入账 ${commit.postedTxIds.length} 笔，'
            '充实 ${commit.enrichedTxIds.length} 笔，'
            '待核对 ${commit.queuedReviewIds.length} 笔，'
            '跳过 ${commit.skippedCount} 笔。';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _cancelPreview() async {
    final preview = _preview;
    if (preview == null || _busy) return;
    setState(() => _busy = true);
    try {
      await widget.controller.runIdempotentAction(
        operationId: widget.controller.generateOperationId('cancel_import'),
        execute: (ctx) => widget.controller.client.cancelImportBatch(
          ctx: ctx,
          batchId: preview.batchId,
        ),
      );
    } finally {
      if (mounted) {
        setState(() {
          _preview = null;
          _drifts = const [];
          _busy = false;
          _statusMessage = '已取消本次预演，账本未发生任何变动。';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final preview = _preview;
    return Scaffold(
      appBar: AppBar(title: const Text('官方账单导入（预演核对）')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Text(
                    '支持微信（CSV / XLSX）与支付宝（CSV）官方账单，纯本地解析。'
                    '导入前会按结果分组预演并展示预计增减额，确认时再次核查账本是否发生变盘。',
                  ),
                  const SizedBox(height: 12),
                  FilledButton.icon(
                    key: const Key('v2_pick_bill_btn'),
                    onPressed: _busy ? null : _pickAndStage,
                    icon: const Icon(Icons.upload_file_rounded),
                    label: Text(_busy ? '正在解析预演...' : '选择官方账单文件'),
                  ),
                ],
              ),
            ),
          ),
          if (_statusMessage != null) ...[
            const SizedBox(height: 12),
            Card(
              color: Theme.of(context).colorScheme.primaryContainer,
              child: Padding(
                padding: const EdgeInsets.all(12),
                child: Text(
                  _statusMessage!,
                  key: const Key('v2_import_status_text'),
                ),
              ),
            ),
          ],
          if (_errorText != null) ...[
            const SizedBox(height: 12),
            Card(
              color: Theme.of(context).colorScheme.errorContainer,
              child: Padding(
                padding: const EdgeInsets.all(12),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      _errorText!,
                      key: const Key('v2_import_error_text'),
                    ),
                    if (_drifts.isNotEmpty) ...[
                      const SizedBox(height: 8),
                      for (final d in _drifts)
                        Text(
                          '• 第 ${d.rowIndex} 行：${d.previewCategory.label} → ${d.currentCategory.label}（${d.reason}）',
                        ),
                      const SizedBox(height: 8),
                      if (_decoded != null)
                        FilledButton.tonal(
                          key: const Key('v2_import_restage_btn'),
                          onPressed:
                              _busy ? null : () => _stageDecoded(_decoded!),
                          child: const Text('重新预演核对'),
                        ),
                    ],
                  ],
                ),
              ),
            ),
          ],
          if (preview != null) ...[
            const SizedBox(height: 12),
            Card(
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '${preview.platform.label} · ${preview.fileName}',
                      style: const TextStyle(fontWeight: FontWeight.bold),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      '预计净消费变化 ${V2Money.formatCents(preview.expectedNetExpenseDeltaCents, showPlus: true)} · '
                      '预计普通收入变化 ${V2Money.formatCents(preview.expectedOrdinaryIncomeDeltaCents, showPlus: true)} · '
                      '预计退款流入 ${V2Money.formatCents(preview.expectedRefundInflowDeltaCents, showPlus: true)}',
                      key: const Key('v2_import_delta_summary'),
                    ),
                    const SizedBox(height: 8),
                    Wrap(
                      spacing: 6,
                      runSpacing: 6,
                      children: [
                        for (final e in preview.countsByCategory.entries)
                          Chip(
                            label: Text('${e.key.label} ${e.value}'),
                            visualDensity: VisualDensity.compact,
                          ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 8),
            for (final row in preview.rows)
              Card(
                child: CheckboxListTile(
                  value: _selectionOverrides[row.rowIndex] ?? row.selected,
                  onChanged: (v) => setState(
                    () => _selectionOverrides[row.rowIndex] = v ?? false,
                  ),
                  title: Text(
                    '${row.category.label} · '
                    '${row.clue.payee.isEmpty ? '未填商家' : row.clue.payee} '
                    '${row.clue.amountCents == null ? '' : V2Money.formatCents(row.clue.amountCents!)}',
                  ),
                  subtitle: Text(
                    '第 ${row.rowIndex} 行 · ${row.clue.bizDate ?? '未知日期'} · ${row.reason}',
                  ),
                ),
              ),
          ],
        ],
      ),
      bottomNavigationBar: preview == null
          ? null
          : SafeArea(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
                child: Row(
                  children: [
                    Expanded(
                      child: OutlinedButton(
                        key: const Key('v2_import_cancel_btn'),
                        onPressed: _busy ? null : _cancelPreview,
                        child: const Text('取消预演'),
                      ),
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: FilledButton(
                        key: const Key('v2_import_confirm_btn'),
                        onPressed: _busy ? null : _confirmImport,
                        child: Text(_busy ? '提交中...' : '确认导入'),
                      ),
                    ),
                  ],
                ),
              ),
            ),
    );
  }
}
