import 'dart:convert';

import 'package:file_picker/file_picker.dart';
import 'package:intl/intl.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/export_backup_service.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/pages/account_manage_page.dart';
import 'package:sifang_ledger/ui/pages/auto_capture_settings_page.dart';
import 'package:sifang_ledger/ui/pages/bill_import_page.dart';
import 'package:sifang_ledger/ui/pages/budget_settings_page.dart';
import 'package:sifang_ledger/ui/pages/category_manage_page.dart';
import 'package:sifang_ledger/ui/pages/payee_rules_page.dart';

/// 「管理」页面：预算设置、账户与分类管理、CSV 表格导出、本地整库备份与恢复
class ManagePage extends StatefulWidget {
  const ManagePage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<ManagePage> createState() => _ManagePageState();
}

class _ManagePageState extends State<ManagePage> {
  bool _busy = false;

  Future<void> _exportCsv({required bool currentMonthOnly}) async {
    setState(() => _busy = true);
    try {
      final ctrl = widget.controller;
      final filter = currentMonthOnly
          ? TransactionFilter(year: ctrl.selectedYear, month: ctrl.selectedMonth)
          : const TransactionFilter();
      final items = await ctrl.repository.queryTransactions(filter);
      if (items.isEmpty) {
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(currentMonthOnly ? '当前月份暂无账单可导出' : '暂无账单可导出'),
            ),
          );
        }
        return;
      }

      final csv = ExportBackupService.buildCsv(items);
      final stamp = currentMonthOnly
          ? MoneyFormat.yearMonthKey(ctrl.selectedYear, ctrl.selectedMonth)
          : DateFormat('yyyyMMdd_HHmm').format(DateTime.now());
      final fileName = '私房记账_$stamp.csv';
      await ExportBackupService.saveAndShareTextFile(
        fileName: fileName,
        content: csv,
        mimeType: 'text/csv',
        shareText: '私房记账 CSV 账单表格（UTF-8 BOM 编码，Excel 直接打开不乱码）',
      );
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('导出 CSV 失败：$e')),
        );
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _exportBackup() async {
    setState(() => _busy = true);
    try {
      final jsonText = await ExportBackupService.buildBackupJson(
        widget.controller.repository,
      );
      final stamp = DateFormat('yyyyMMdd_HHmm').format(DateTime.now());
      final fileName = '私房记账备份_$stamp.json';
      await ExportBackupService.saveAndShareTextFile(
        fileName: fileName,
        content: jsonText,
        mimeType: 'application/json',
        shareText: '私房记账本地完整备份文件',
      );
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('生成备份失败：$e')),
        );
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _restoreBackup() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('从备份文件恢复账本？'),
        content: const Text(
          '恢复成功后将用备份文件中的账单、分类、账户与预算替换当前数据。建议先导出一次当前备份以防万一。',
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(ctx).pop(true),
            child: const Text('选择备份文件'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;

    setState(() => _busy = true);
    try {
      final files = await FilePicker.pickFiles(
        dialogTitle: '选择私房记账 JSON 备份文件',
        type: FileType.custom,
        allowedExtensions: ['json'],
      );
      if (files.isEmpty || !mounted) return;

      final bytes = await files.first.readAsBytes();
      final jsonText = utf8.decode(bytes);
      final result = await ExportBackupService.restoreFromBackupJson(
        widget.controller.repository,
        jsonText,
      );
      await widget.controller.refresh();
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              '恢复成功：共还原 ${result.transactionCount} 笔账单、${result.categoryCount} 个分类、${result.accountCount} 个账户',
            ),
          ),
        );
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('恢复失败：$e')),
        );
      }
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final ctrl = widget.controller;
    final summary = ctrl.monthlySummary;
    final colorScheme = Theme.of(context).colorScheme;
    final ymLabel = '${ctrl.selectedYear}年${ctrl.selectedMonth}月';

    return Scaffold(
      appBar: AppBar(
        title: const Text('账户与管理'),
        centerTitle: true,
      ),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(16, 8, 16, 36),
        children: [
          // 隐私承诺卡
          Card(
            elevation: 0,
            color: colorScheme.primaryContainer.withValues(alpha: 0.45),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(18),
            ),
            child: Padding(
              padding: const EdgeInsets.all(16),
              child: Row(
                children: [
                  Icon(
                    Icons.verified_user_rounded,
                    color: colorScheme.primary,
                    size: 30,
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '纯本地 · 零联网隐私保护',
                          style: Theme.of(context)
                              .textTheme
                              .titleSmall
                              ?.copyWith(fontWeight: FontWeight.w700),
                        ),
                        const SizedBox(height: 3),
                        Text(
                          '你的所有账单仅保存在本机数据库，不上传任何云端服务器。',
                          style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colorScheme.onSurfaceVariant,
                              ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 16),

          _SectionTitle('自动与快捷记账'),
          Card(
            elevation: 0,
            color: colorScheme.surfaceContainerLow,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
            ),
            child: Column(
              children: [
                ListTile(
                  key: const Key('manage_auto_capture_tile'),
                  leading: Icon(
                    Icons.bolt_rounded,
                    color: colorScheme.primary,
                  ),
                  title: const Text(
                    '自动记账与权限体检',
                    style: TextStyle(fontWeight: FontWeight.w600),
                  ),
                  subtitle: const Text('支付宝/微信离线识别 · 双模式悬浮窗 · OriginOS 保活引导'),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) =>
                            AutoCaptureSettingsPage(controller: ctrl),
                      ),
                    );
                  },
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  leading: const Icon(Icons.document_scanner_outlined),
                  title: const Text('截屏一键识图记账（半自动）'),
                  subtitle: const Text('免无障碍权限 · 选一张支付截图离线秒填账单'),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () => ScreenshotCaptureHelper.pickImageAndRecognize(
                    context,
                    ctrl,
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(height: 16),

          _SectionTitle('账本配置'),
          Card(
            elevation: 0,
            color: colorScheme.surfaceContainerLow,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
            ),
            child: Column(
              children: [
                ListTile(
                  leading: const Icon(Icons.flag_outlined),
                  title: Text('$ymLabel预算设置'),
                  subtitle: Text(
                    summary?.totalBudgetCents != null
                        ? '总预算 ${MoneyFormat.formatCurrency(summary!.totalBudgetCents!)}'
                        : '暂未设置月度总预算',
                  ),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => BudgetSettingsPage(controller: ctrl),
                      ),
                    );
                  },
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  leading: const Icon(Icons.account_balance_wallet_outlined),
                  title: const Text('多账户管理'),
                  subtitle: Text('当前共 ${ctrl.accounts.length} 个账户'),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => AccountManagePage(controller: ctrl),
                      ),
                    );
                  },
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  leading: const Icon(Icons.category_outlined),
                  title: const Text('收支分类管理'),
                  subtitle: Text(
                    '${ctrl.expenseCategories.length} 个支出分类 · ${ctrl.incomeCategories.length} 个收入分类',
                  ),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => CategoryManagePage(controller: ctrl),
                      ),
                    );
                  },
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  leading: const Icon(Icons.auto_awesome_outlined),
                  title: const Text('私人记忆本（自动归类规则）'),
                  subtitle: Text('已记住 ${ctrl.payeeRules.length} 条收款方归类规则'),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => PayeeRulesPage(controller: ctrl),
                      ),
                    );
                  },
                ),
              ],
            ),
          ),
          const SizedBox(height: 16),

          _SectionTitle('账单导入与数据备份'),
          Card(
            elevation: 0,
            color: colorScheme.surfaceContainerLow,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
            ),
            child: Column(
              children: [
                ListTile(
                  enabled: !_busy,
                  leading: const Icon(Icons.file_upload_outlined),
                  title: const Text('导入微信 / 支付宝官方账单'),
                  subtitle: const Text('支持 .csv 与 .xlsx，自动智能归类与重复跳过'),
                  trailing: const Icon(Icons.chevron_right_rounded),
                  onTap: () {
                    Navigator.of(context).push(
                      MaterialPageRoute<void>(
                        builder: (_) => BillImportPage(controller: ctrl),
                      ),
                    );
                  },
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  enabled: !_busy,
                  leading: const Icon(Icons.table_view_rounded),
                  title: Text('导出$ymLabel账单（CSV 表格）'),
                  subtitle: const Text('电脑 Excel 直接打开不乱码'),
                  trailing: const Icon(Icons.ios_share_rounded, size: 20),
                  onTap: () => _exportCsv(currentMonthOnly: true),
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  enabled: !_busy,
                  leading: const Icon(Icons.download_for_offline_outlined),
                  title: const Text('导出全部历史账单（CSV 表格）'),
                  subtitle: const Text('导出有史以来的所有收支明细'),
                  trailing: const Icon(Icons.ios_share_rounded, size: 20),
                  onTap: () => _exportCsv(currentMonthOnly: false),
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  enabled: !_busy,
                  leading: const Icon(Icons.backup_outlined),
                  title: const Text('生成本地整库备份（JSON）'),
                  subtitle: const Text('含账单、分类、账户和预算，换手机前存一份'),
                  trailing: const Icon(Icons.ios_share_rounded, size: 20),
                  onTap: _exportBackup,
                ),
                const Divider(height: 1, indent: 56),
                ListTile(
                  enabled: !_busy,
                  leading: const Icon(Icons.restore_rounded),
                  title: const Text('从本地备份文件恢复'),
                  subtitle: const Text('自动校验文件合法性，防止误导入损坏文件'),
                  trailing: const Icon(Icons.folder_open_rounded, size: 20),
                  onTap: _restoreBackup,
                ),
              ],
            ),
          ),
          const SizedBox(height: 24),
          Center(
            child: Text(
              '私房记账 v0.3.0 · 本地离线开源版',
              style: Theme.of(context).textTheme.bodySmall?.copyWith(
                    color: colorScheme.outline,
                  ),
            ),
          ),
        ],
      ),
    );
  }
}

class _SectionTitle extends StatelessWidget {
  const _SectionTitle(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
      child: Text(
        text,
        style: Theme.of(context).textTheme.titleSmall?.copyWith(
              fontWeight: FontWeight.w700,
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
      ),
    );
  }
}
