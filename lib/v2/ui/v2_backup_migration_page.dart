import 'dart:convert';

import 'package:file_picker/file_picker.dart';
import 'package:material_ui/material_ui.dart';
import 'package:share_plus/share_plus.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';

/// 备份导出、严苛预检与隔离恢复页（T11 / R07）。
class V2BackupMigrationPage extends StatefulWidget {
  const V2BackupMigrationPage({
    super.key,
    required this.controller,
    this.backupJsonLoader,
    this.onExportedJson,
  });

  final LedgerV2Controller controller;

  /// 测试注入用备份文件读取器；生产环境默认调用 `FilePicker`。
  final Future<String?> Function()? backupJsonLoader;

  /// 测试回调：导出成功后接收导出结果（不弹系统分享框）。
  final void Function(V2BackupExportResult result)? onExportedJson;

  @override
  State<V2BackupMigrationPage> createState() => _V2BackupMigrationPageState();
}

class _V2BackupMigrationPageState extends State<V2BackupMigrationPage> {
  V2BackupExportResult? _lastExport;
  V2BackupPrecheckReport? _precheck;
  V2RestoreStagingPreview? _restorePreview;
  String? _message;
  String? _errorText;
  bool _busy = false;

  Future<void> _exportBackup() async {
    setState(() {
      _busy = true;
      _errorText = null;
      _message = null;
    });
    try {
      final result = await widget.controller.client.exportActiveLedgerJson();
      widget.onExportedJson?.call(result);
      if (widget.onExportedJson == null) {
        final ts = DateTime.now().millisecondsSinceEpoch;
        final file = await TempFileCleaner.prepareExportFile(
          fileName: '私房记账备份_v2_$ts.json',
        );
        await file.writeAsString(result.jsonContent, flush: true);
        final shareResult = await SharePlus.instance.share(
          ShareParams(
            files: [XFile(file.path)],
            subject: '私房记账 v2 完整备份',
          ),
        );
        if (shareResult.status == ShareResultStatus.dismissed) {
          await TempFileCleaner.cleanupDismissedShareExport(file);
        }
      }
      if (!mounted) return;
      setState(() {
        _lastExport = result;
        _busy = false;
        _message = result.excludedOpenReviewCount > 0
            ? '备份已导出（提示：${result.excludedOpenReviewCount} 条未入账待核对临时线索未外带）'
            : 'v2 完整备份已导出（共 ${result.overview.transactionCount} 笔交易）';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _exportCsvForViewing() async {
    setState(() {
      _busy = true;
      _errorText = null;
      _message = null;
    });
    try {
      final page = await widget.controller.client.queryTransactions(
        filter: const V2TransactionQueryFilter(includeVoided: false),
      );
      final buf = StringBuffer(
        '日期,类型,状态,金额(元),已退(元),净额(元),分类,商家,关联原单,来源,备注\n',
      );
      String esc(String v) => '"${v.replaceAll('"', '""')}"';
      for (final item in page.data.items) {
        final tx = item.transaction;
        buf.writeln(
          [
            tx.bizDate,
            tx.kind.label,
            tx.status.label,
            V2Money.formatCents(tx.amountCents, withSymbol: false),
            V2Money.formatCents(item.linkedRefundTotalCents, withSymbol: false),
            V2Money.formatCents(item.netAmountCents, withSymbol: false),
            esc(item.categoryName ?? '待分类'),
            esc(tx.payee),
            tx.relatedTxId ?? '',
            tx.source,
            esc(tx.note),
          ].join(','),
        );
      }
      final ts = DateTime.now().millisecondsSinceEpoch;
      final file = await TempFileCleaner.prepareExportFile(
        fileName: '私房记账_v2明细_$ts.csv',
      );
      await file.writeAsBytes(
        [0xEF, 0xBB, 0xBF, ...utf8.encode(buf.toString())],
        flush: true,
      );
      final shareResult = await SharePlus.instance.share(
        ShareParams(
          files: [XFile(file.path)],
          subject: '私房记账 CSV 明细（仅供查看，不可替代整库备份）',
        ),
      );
      if (shareResult.status == ShareResultStatus.dismissed) {
        await TempFileCleaner.cleanupDismissedShareExport(file);
      }
      if (!mounted) return;
      setState(() {
        _busy = false;
        _message = 'CSV 查看明细已生成（提示：CSV 仅供表格查看，不能替代 JSON 整库恢复）';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _pickAndStageRestore() async {
    setState(() {
      _busy = true;
      _errorText = null;
      _message = null;
      _precheck = null;
      _restorePreview = null;
    });
    try {
      String? jsonText;
      if (widget.backupJsonLoader != null) {
        jsonText = await widget.backupJsonLoader!();
      } else {
        try {
          final files = await FilePicker.pickFiles(
            type: FileType.custom,
            allowedExtensions: const ['json'],
          );
          if (files.isNotEmpty) {
            final rawBytes = await files.first.readAsBytes();
            if (rawBytes.isNotEmpty) {
              jsonText = utf8.decode(rawBytes, allowMalformed: false);
            }
          }
        } finally {
          await TempFileCleaner.clearFilePickerTemporaryFiles();
        }
      }
      if (jsonText == null) {
        if (mounted) setState(() => _busy = false);
        return;
      }

      final precheck =
          await widget.controller.client.precheckBackupJson(jsonText: jsonText);
      if (!precheck.valid) {
        if (!mounted) return;
        setState(() {
          _precheck = precheck;
          _busy = false;
          _errorText = '备份预检未通过，当前账本未被改动。';
        });
        return;
      }

      final preview = await widget.controller.client.stageRestorePreview(
        jsonText: jsonText,
      );
      if (!mounted) return;
      setState(() {
        _precheck = precheck;
        _restorePreview = preview;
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

  Future<void> _commitRestore() async {
    final preview = _restorePreview;
    if (preview == null || _busy) return;
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      await widget.controller.client.commitRestore(
        candidateLedgerId: preview.candidateLedgerId,
      );
      await widget.controller.initialize();
      if (!mounted) return;
      setState(() {
        _restorePreview = null;
        _busy = false;
        _message = '隔离恢复已确认切换生效，当前账本已刷新。';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _cancelRestore() async {
    final preview = _restorePreview;
    if (preview == null || _busy) return;
    setState(() => _busy = true);
    try {
      await widget.controller.client.cancelRestore(
        candidateLedgerId: preview.candidateLedgerId,
      );
    } finally {
      if (mounted) {
        setState(() {
          _restorePreview = null;
          _busy = false;
          _message = '已取消恢复并丢弃隔离候选账本，现账原样保留。';
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final preview = _restorePreview;
    return Scaffold(
      appBar: AppBar(title: const Text('备份与隔离恢复')),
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
                    '整库备份导出（JSON v2）',
                    style: TextStyle(fontWeight: FontWeight.bold),
                  ),
                  const SizedBox(height: 6),
                  const Text(
                    '导出同一快照内的正式账户、分类、预算、私人规则、交易、分录与防重来源。'
                    '未入账待核对临时线索绝不外带。',
                  ),
                  const SizedBox(height: 12),
                  Wrap(
                    spacing: 8,
                    runSpacing: 8,
                    children: [
                      FilledButton.icon(
                        key: const Key('v2_export_json_btn'),
                        onPressed: _busy ? null : _exportBackup,
                        icon: const Icon(Icons.backup_outlined),
                        label: const Text('导出 JSON 备份'),
                      ),
                      OutlinedButton.icon(
                        onPressed: _busy ? null : _exportCsvForViewing,
                        icon: const Icon(Icons.table_view_outlined),
                        label: const Text('导出 CSV（仅供查看）'),
                      ),
                    ],
                  ),
                  if (_lastExport != null &&
                      _lastExport!.excludedOpenReviewCount > 0) ...[
                    const SizedBox(height: 8),
                    Text(
                      '注意：有 ${_lastExport!.excludedOpenReviewCount} 条未入账待核对线索未写入备份。',
                      key: const Key('v2_export_excluded_warning'),
                    ),
                  ],
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Text(
                    '严苛预检与隔离恢复（兼容 v1 / v2）',
                    style: TextStyle(fontWeight: FontWeight.bold),
                  ),
                  const SizedBox(height: 6),
                  const Text(
                    '先纯内存预检，再在隔离候选账本重建并并排对比余额、笔数与差异；'
                    '确认切换前若现账发生新写入，将自动拦停并要求重新预览。',
                  ),
                  const SizedBox(height: 12),
                  FilledButton.tonalIcon(
                    key: const Key('v2_pick_restore_btn'),
                    onPressed: _busy ? null : _pickAndStageRestore,
                    icon: const Icon(Icons.restore_page_outlined),
                    label: const Text('选择备份文件并预检'),
                  ),
                ],
              ),
            ),
          ),
          if (_message != null) ...[
            const SizedBox(height: 12),
            Card(
              color: Theme.of(context).colorScheme.primaryContainer,
              child: Padding(
                padding: const EdgeInsets.all(12),
                child: Text(_message!, key: const Key('v2_backup_message')),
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
                    Text(_errorText!, key: const Key('v2_backup_error')),
                    if (_precheck != null && _precheck!.errors.isNotEmpty) ...[
                      const SizedBox(height: 6),
                      for (final d in _precheck!.errors)
                        Text('• [${d.section}] ${d.message}'),
                    ],
                  ],
                ),
              ),
            ),
          ],
          if (preview != null) ...[
            const SizedBox(height: 12),
            Card(
              key: const Key('v2_restore_preview_card'),
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    const Text(
                      '隔离恢复并排对比预览',
                      style: TextStyle(fontWeight: FontWeight.bold),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      '备份侧（v${preview.sourceSchemaVersion}）：'
                      '${preview.backupOverview.transactionCount} 笔交易 · '
                      '总余额 ${V2Money.formatCents(preview.backupOverview.verifiedTotalBalanceCents)}',
                    ),
                    if (preview.currentOverview != null)
                      Text(
                        '现账侧：'
                        '${preview.currentOverview!.transactionCount} 笔交易 · '
                        '总余额 ${V2Money.formatCents(preview.currentOverview!.verifiedTotalBalanceCents)} · '
                        '待核对 ${preview.currentOverview!.openReviewCount} 条',
                      ),
                    Text(
                      '余额差额（备份 - 现账）：'
                      '${V2Money.formatCents(preview.balanceDiffCents, showPlus: true)}',
                    ),
                    for (final w in preview.warnings)
                      Padding(
                        padding: const EdgeInsets.only(top: 4),
                        child: Text('提醒：${w.message}'),
                      ),
                    const SizedBox(height: 12),
                    Row(
                      children: [
                        Expanded(
                          child: OutlinedButton(
                            key: const Key('v2_restore_cancel_btn'),
                            onPressed: _busy ? null : _cancelRestore,
                            child: const Text('取消并保留现账'),
                          ),
                        ),
                        const SizedBox(width: 12),
                        Expanded(
                          child: FilledButton(
                            key: const Key('v2_restore_commit_btn'),
                            onPressed: _busy ? null : _commitRestore,
                            child: const Text('确认切换恢复'),
                          ),
                        ),
                      ],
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

/// 旧库升级引导与只读恢复安全页（当 `LedgerStartupCoordinator` 暂停日常写入时展示）。
class V2StartupGatePage extends StatefulWidget {
  const V2StartupGatePage({super.key, required this.controller});

  final LedgerV2Controller controller;

  @override
  State<V2StartupGatePage> createState() => _V2StartupGatePageState();
}

class _V2StartupGatePageState extends State<V2StartupGatePage> {
  V2StagedUpgradeResult? _stagedUpgrade;
  V2PostSwitchRecoveryReport? _recoveryReport;
  String? _errorText;
  bool _busy = false;

  Future<void> _stageUpgrade() async {
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final res = await widget.controller.client.stageLegacyUpgrade();
      if (!mounted) return;
      setState(() {
        _stagedUpgrade = res;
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

  Future<void> _confirmUpgrade() async {
    final candId = _stagedUpgrade?.verificationReport?.candidateLedgerId;
    if (candId == null) return;
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      await widget.controller.client.confirmLegacyUpgrade(
        candidateLedgerId: candId,
      );
      await widget.controller.initialize();
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _busy = false;
        _errorText = e is V2BridgeException ? e.message : e.toString();
      });
    }
  }

  Future<void> _inspectRecovery() async {
    setState(() {
      _busy = true;
      _errorText = null;
    });
    try {
      final report = await widget.controller.client.inspectPostSwitchRecovery();
      if (!mounted) return;
      setState(() {
        _recoveryReport = report;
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

  @override
  Widget build(BuildContext context) {
    final decision = widget.controller.startupDecision;
    final isUpgrade = decision?.mode == V2StartupMode.upgradeRequiredPaused;
    return Scaffold(
      appBar: AppBar(
        title: Text(isUpgrade ? '旧账升级核对向导' : '只读安全恢复模式'),
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Card(
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    decision?.mode.label ?? '启动门禁已拦停写入',
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                  const SizedBox(height: 8),
                  Text(decision?.message ?? ''),
                  if (decision?.unrecoveredScopeHint != null) ...[
                    const SizedBox(height: 6),
                    Text(decision!.unrecoveredScopeHint!),
                  ],
                ],
              ),
            ),
          ),
          const SizedBox(height: 12),
          if (isUpgrade) ...[
            FilledButton(
              key: const Key('v2_stage_upgrade_btn'),
              onPressed: _busy ? null : _stageUpgrade,
              child: Text(_busy ? '正在只读核对旧账...' : '开始只读核对旧账（不改原件）'),
            ),
            if (_stagedUpgrade != null) ...[
              const SizedBox(height: 12),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(_stagedUpgrade!.message),
                      if (_stagedUpgrade!.verificationReport != null) ...[
                        const SizedBox(height: 6),
                        Text(
                          '核对结果：${_stagedUpgrade!.verificationReport!.passed ? '全部一致，可确认切换' : '发现差异，禁止切换'}',
                        ),
                      ],
                      if (_stagedUpgrade!.succeeded &&
                          _stagedUpgrade!.verificationReport?.passed ==
                              true) ...[
                        const SizedBox(height: 12),
                        FilledButton(
                          key: const Key('v2_confirm_upgrade_btn'),
                          onPressed: _busy ? null : _confirmUpgrade,
                          child: const Text('确认切换启用新版账本'),
                        ),
                      ],
                    ],
                  ),
                ),
              ),
            ],
          ] else ...[
            FilledButton(
              key: const Key('v2_inspect_recovery_btn'),
              onPressed: _busy ? null : _inspectRecovery,
              child: const Text('只读检查并保全当前新账快照'),
            ),
            if (_recoveryReport != null) ...[
              const SizedBox(height: 12),
              Card(
                child: Padding(
                  padding: const EdgeInsets.all(14),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(_recoveryReport!.message),
                      if (_recoveryReport!.unrecoveredScopeHint != null) ...[
                        const SizedBox(height: 6),
                        Text(_recoveryReport!.unrecoveredScopeHint!),
                      ],
                      const SizedBox(height: 6),
                      const Text('安全红线：禁止覆盖安装旧版 APK 或直接回退到旧库原件。'),
                    ],
                  ),
                ),
              ),
            ],
          ],
          if (_errorText != null) ...[
            const SizedBox(height: 12),
            Text(
              _errorText!,
              style: TextStyle(color: Theme.of(context).colorScheme.error),
            ),
          ],
        ],
      ),
    );
  }
}
