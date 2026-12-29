import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_accounts_page.dart';
import 'package:sifang_ledger/v2/ui/v2_backup_migration_page.dart';
import 'package:sifang_ledger/v2/ui/v2_bill_import_page.dart';
import 'package:sifang_ledger/v2/ui/v2_budgets_page.dart';
import 'package:sifang_ledger/v2/ui/v2_categories_rules_page.dart';
import 'package:sifang_ledger/v2/ui/v2_historical_correction_page.dart';
import 'package:sifang_ledger/v2/ui/v2_review_center_page.dart';

/// 管理页：集中承载全部免后台权限的主动记账、对账、导入、管理与数据安全能力（T15）。
class V2ManagePage extends StatelessWidget {
  const V2ManagePage({
    super.key,
    required this.controller,
    required this.onPickImageForOcr,
  });

  final LedgerV2Controller controller;
  final VoidCallback onPickImageForOcr;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('管理')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          _SectionTitle('免后台主动补录与核对'),
          Card(
            child: Column(
              children: [
                ListTile(
                  key: const Key('v2_manage_pick_image_tile'),
                  leading: const Icon(Icons.photo_library_outlined),
                  title: const Text('相册选图识图记一笔'),
                  subtitle: const Text('离线识别账单截图，原图不动，私有副本用完即删'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: onPickImageForOcr,
                ),
                const Divider(height: 1),
                ListTile(
                  key: const Key('v2_manage_bill_import_tile'),
                  leading: const Icon(Icons.upload_file_outlined),
                  title: const Text('官方账单导入（微信 / 支付宝）'),
                  subtitle: const Text('分组预演、展示增减额、确认前变盘复查'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2BillImportPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  key: const Key('v2_manage_review_tile'),
                  leading: const Icon(Icons.fact_check_outlined),
                  title: Text('待核对中心（${controller.openReviewCount}）'),
                  subtitle: const Text('核对缺账户、疑似重复与含糊线索'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) =>
                          V2ReviewCenterPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  key: const Key('v2_manage_correction_tile'),
                  leading: const Icon(Icons.history_edu_outlined),
                  title: const Text('历史旧账主动纠错'),
                  subtitle: const Text('将旧式退款收入或旧提现预览后改为关联退款/本人转账'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) =>
                          V2HistoricalCorrectionPage(controller: controller),
                    ),
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(height: 14),
          _SectionTitle('账本与规则管理'),
          Card(
            child: Column(
              children: [
                ListTile(
                  leading: const Icon(Icons.account_balance_wallet_outlined),
                  title: const Text('账户与余额'),
                  subtitle: const Text('已核实余额、待补账户与在途本金分列'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2AccountsPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.pie_chart_outline),
                  title: const Text('月度预算'),
                  subtitle: const Text('总预算与支出分类预算，转账本金不占预算'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2BudgetsPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.category_outlined),
                  title: const Text('分类管理'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2CategoriesPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  leading: const Icon(Icons.auto_fix_high_outlined),
                  title: const Text('私人记忆本'),
                  subtitle: const Text('手记、选图、账单导入共用同一份私人规则'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => V2PayeeRulesPage(controller: controller),
                    ),
                  ),
                ),
              ],
            ),
          ),
          const SizedBox(height: 14),
          _SectionTitle('数据安全与权限边界'),
          Card(
            child: Column(
              children: [
                ListTile(
                  key: const Key('v2_manage_backup_tile'),
                  leading: const Icon(Icons.backup_outlined),
                  title: const Text('备份与隔离恢复'),
                  subtitle: const Text('导出 v2 完整快照（不含未入账临时线索）与严苛预检恢复'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) =>
                          V2BackupMigrationPage(controller: controller),
                    ),
                  ),
                ),
                const Divider(height: 1),
                ListTile(
                  key: const Key('v2_manage_permissions_tile'),
                  leading: const Icon(Icons.shield_outlined),
                  title: const Text('后台权限状态与免权限使用说明'),
                  subtitle: const Text('关闭全部后台权限依然完整可用；下拉磁贴可直达选图'),
                  trailing: const Icon(Icons.chevron_right),
                  onTap: () => Navigator.push<void>(
                    context,
                    MaterialPageRoute<void>(
                      builder: (_) => const V2AutoCapturePermissionsPage(),
                    ),
                  ),
                ),
              ],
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
      padding: const EdgeInsets.only(left: 4, bottom: 6),
      child: Text(
        text,
        style: Theme.of(context).textTheme.labelMedium,
      ),
    );
  }
}

/// 免后台权限说明与本地阶段诊断页（M4 阶段默认保持后台自动写入关闭隔离）。
class V2AutoCapturePermissionsPage extends StatefulWidget {
  const V2AutoCapturePermissionsPage({super.key});

  @override
  State<V2AutoCapturePermissionsPage> createState() =>
      _V2AutoCapturePermissionsPageState();
}

class _V2AutoCapturePermissionsPageState
    extends State<V2AutoCapturePermissionsPage> {
  AutoCaptureStatus _status = AutoCaptureStatus.unsupported;
  List<String> _logs = const [];

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    final s = await AutoCaptureBridge.getStatus();
    final l = await AutoCaptureBridge.getDiagnosticLogs();
    if (!mounted) return;
    setState(() {
      _status = s;
      _logs = l;
    });
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('权限与隐私边界')),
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
                    '无需后台权限即可完整使用',
                    style: TextStyle(fontWeight: FontWeight.bold),
                  ),
                  const SizedBox(height: 8),
                  const Text(
                    '• 手记（支出 / 收入 / 本人转账 / 关联退款）、相册选图、系统分享截图、通知栏磁贴直达选图、官方账单导入、备份恢复均不依赖无障碍、悬浮窗或通知读取权限。\n'
                    '• 当前版本已封口旧后台直写通道，禁止未核验的后台路径绕过 Kotlin v2 账务规则。',
                  ),
                  const SizedBox(height: 10),
                  Text(
                    '当前系统授权状态：无障碍 ${_status.accessibilityEnabled ? '已开（已隔离）' : '未开'} · '
                    '悬浮窗 ${_status.overlayPermissionGranted ? '已开' : '未开'}',
                    style: Theme.of(context).textTheme.bodySmall,
                  ),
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
                  Row(
                    children: [
                      const Expanded(
                        child: Text(
                          '内存诊断阶段记录（不落盘、不含商户金额原文）',
                          style: TextStyle(fontWeight: FontWeight.bold),
                        ),
                      ),
                      TextButton(
                        onPressed: () async {
                          await AutoCaptureBridge.clearDiagnosticLogs();
                          await _load();
                        },
                        child: const Text('清空'),
                      ),
                    ],
                  ),
                  if (_logs.isEmpty)
                    const Text('暂无记录')
                  else
                    for (final line in _logs)
                      Text(line, style: Theme.of(context).textTheme.bodySmall),
                ],
              ),
            ),
          ),
        ],
      ),
    );
  }
}
