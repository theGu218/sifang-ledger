import 'dart:io';

import 'package:file_picker/file_picker.dart';
import 'package:material_ui/material_ui.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/services/payment_text_parser.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/pages/add_edit_transaction_page.dart';

/// 半自动截屏离线 OCR 识图助手（支持从相册选图或接收系统分享截图）
class ScreenshotCaptureHelper {
  /// 让用户从手机相册选择一张支付截图并执行纯本地离线中文 OCR
  static Future<void> pickImageAndRecognize(
    BuildContext context,
    LedgerController controller,
  ) async {
    final files = await FilePicker.pickFiles(
      dialogTitle: '选择微信或支付宝支付截图',
      type: FileType.image,
    );
    if (files.isEmpty || !context.mounted) return;

    final picked = files.first;
    final tempDir = await getTemporaryDirectory();
    final tempFile = File(
      p.join(
        tempDir.path,
        'ocr_pick_${DateTime.now().millisecondsSinceEpoch}.img',
      ),
    );
    try {
      final bytes = await picked.readAsBytes();
      await tempFile.writeAsBytes(bytes, flush: true);
      if (!context.mounted) return;
      await recognizePathAndOpenEntry(
        context: context,
        controller: controller,
        imagePath: tempFile.path,
        deleteAfterUse: true,
      );
    } catch (e) {
      if (tempFile.existsSync()) {
        tempFile.deleteSync();
      }
      if (context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('读取图片失败：$e')),
        );
      }
    }
  }

  /// 对指定图片路径运行离线 OCR 并打开预填好的记一笔页面（完成后立即删除临时文件）
  static Future<void> recognizePathAndOpenEntry({
    required BuildContext context,
    required LedgerController controller,
    required String imagePath,
    bool deleteAfterUse = true,
  }) async {
    final messenger = ScaffoldMessenger.of(context);
    messenger.showSnackBar(
      const SnackBar(
        content: Text('正在本机离线识别支付截图...'),
        duration: Duration(seconds: 2),
      ),
    );

    try {
      final ocr = await AutoCaptureBridge.recognizeTextFromImageFile(imagePath);
      if (!context.mounted) return;
      messenger.hideCurrentSnackBar();

      final parsed = PaymentTextParser.parse(
        ocr.rawText,
        requireSuccessSignal: false,
      );
      if (parsed == null) {
        messenger.showSnackBar(
          const SnackBar(content: Text('未在截图中识别到有效金额，请确认图片清晰或手动记一笔')),
        );
        return;
      }

      await Navigator.of(context).push(
        MaterialPageRoute<bool>(
          builder: (_) => AddEditTransactionPage(
            controller: controller,
            prefillEvent: parsed,
          ),
        ),
      );
    } catch (e) {
      if (context.mounted) {
        messenger.hideCurrentSnackBar();
        messenger.showSnackBar(
          SnackBar(content: Text('离线识图失败：$e')),
        );
      }
    } finally {
      if (deleteAfterUse) {
        final f = File(imagePath);
        if (f.existsSync()) {
          try {
            f.deleteSync();
          } catch (_) {
            // 忽略临时文件清理失败
          }
        }
      }
    }
  }
}

/// 自动记账设置、双模式弹窗切换、OriginOS 权限体检引导与离线实测实验室
class AutoCaptureSettingsPage extends StatefulWidget {
  const AutoCaptureSettingsPage({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<AutoCaptureSettingsPage> createState() =>
      _AutoCaptureSettingsPageState();
}

class _AutoCaptureSettingsPageState extends State<AutoCaptureSettingsPage>
    with WidgetsBindingObserver {
  AutoCaptureStatus _status = AutoCaptureStatus.unsupported;
  List<String> _logs = const [];
  bool _testingOcr = false;
  String? _lastOcrReport;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _reload();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // 从系统权限设置页返回时自动重新体检状态
    if (state == AppLifecycleState.resumed) {
      _reload();
    }
  }

  Future<void> _reload() async {
    final status = await AutoCaptureBridge.getStatus();
    final logs = await AutoCaptureBridge.getDiagnosticLogs();
    if (!mounted) return;
    setState(() {
      _status = status;
      _logs = logs;
    });
  }

  Future<void> _toggleEnabled(bool value) async {
    await AutoCaptureBridge.updateSettings(enabled: value);
    await _reload();
  }

  Future<void> _changePopupMode(AutoPopupMode mode) async {
    await AutoCaptureBridge.updateSettings(popupMode: mode);
    await _reload();
  }

  Future<void> _changeCountdownSeconds(int seconds) async {
    await AutoCaptureBridge.updateSettings(countdownSeconds: seconds);
    await _reload();
  }

  Future<void> _triggerSimulatedOverlay() async {
    if (!_status.overlayPermissionGranted) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('请先授予「悬浮窗权限」，再测试悬浮确认窗')),
      );
      return;
    }
    final ok = await AutoCaptureBridge.showTestOverlay(
      platformCode: 'alipay',
      amountCents: 1550,
      payee: '二食堂麻辣烫',
    );
    if (!mounted) return;
    if (!ok) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('模拟弹窗未能拉起，请确认已授予悬浮窗权限')),
      );
    } else {
      await Future<void>.delayed(const Duration(milliseconds: 500));
      await _reload();
    }
  }

  Future<void> _runOcrLabTest() async {
    setState(() => _testingOcr = true);
    try {
      final files = await FilePicker.pickFiles(
        dialogTitle: '选择一张微信或支付宝付款成功截图',
        type: FileType.image,
      );
      if (files.isEmpty || !mounted) return;

      final tempDir = await getTemporaryDirectory();
      final tempFile = File(
        p.join(
          tempDir.path,
          'ocr_lab_${DateTime.now().millisecondsSinceEpoch}.img',
        ),
      );
      try {
        final bytes = await files.first.readAsBytes();
        await tempFile.writeAsBytes(bytes, flush: true);
        final ocr = await AutoCaptureBridge.recognizeTextFromImageFile(
          tempFile.path,
        );
        final parsed = PaymentTextParser.parse(
          ocr.rawText,
          requireSuccessSignal: false,
        );
        if (!mounted) return;

        final summary = parsed == null
            ? '耗时 ${ocr.elapsedMs}ms · 未提取到有效消费金额\n--- 离线 OCR 原文 ---\n${ocr.rawText.isEmpty ? "(空)" : ocr.rawText}'
            : '耗时 ${ocr.elapsedMs}ms · 识别成功！\n'
                '渠道：${parsed.app.label} | 金额：${MoneyFormat.formatCurrency(parsed.amountCents)} | 收款方：${parsed.payee.isEmpty ? "未识别" : parsed.payee}\n'
                '--- 离线 OCR 原文 ---\n${ocr.rawText}';
        setState(() => _lastOcrReport = summary);

        if (parsed != null && mounted) {
          ScaffoldMessenger.of(context).showSnackBar(
            SnackBar(
              content: Text(
                '识别到 ${parsed.app.label} ${MoneyFormat.formatCurrency(parsed.amountCents)} (${ocr.elapsedMs}ms)',
              ),
              action: SnackBarAction(
                label: '去记账',
                onPressed: () {
                  Navigator.of(context).push(
                    MaterialPageRoute<bool>(
                      builder: (_) => AddEditTransactionPage(
                        controller: widget.controller,
                        prefillEvent: parsed,
                      ),
                    ),
                  );
                },
              ),
            ),
          );
        }
      } finally {
        if (tempFile.existsSync()) {
          tempFile.deleteSync();
        }
      }
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(content: Text('离线 OCR 实测出错：$e')),
        );
      }
    } finally {
      if (mounted) {
        setState(() => _testingOcr = false);
        await _reload();
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final ready = _status.isReadyForAutoCapture;

    return Scaffold(
      appBar: AppBar(
        title: const Text('自动记账与权限体检'),
        actions: [
          IconButton(
            tooltip: '刷新权限状态',
            icon: const Icon(Icons.refresh_rounded),
            onPressed: _reload,
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(16, 10, 16, 36),
        children: [
                // 1. 顶部就绪状态与总开关
                Card(
                  elevation: 0,
                  color: ready
                      ? colorScheme.primaryContainer.withValues(alpha: 0.55)
                      : colorScheme.surfaceContainerHighest,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(18),
                  ),
                  child: Column(
                    children: [
                      SwitchListTile(
                        title: const Text(
                          '开启支付成功自动记账',
                          style: TextStyle(fontWeight: FontWeight.w700),
                        ),
                        subtitle: Text(
                          ready
                              ? '全部核心权限已就绪 · 支付宝/微信付款后自动弹窗'
                              : '仅监听支付宝与微信支付成功页，纯本地离线运行不联网',
                        ),
                        value: _status.enabled,
                        onChanged: _toggleEnabled,
                      ),
                      if (_status.androidSdkInt > 0)
                        Padding(
                          padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                          child: Row(
                            children: [
                              Icon(
                                _status.androidSdkInt >= 30
                                    ? Icons.check_circle_outline_rounded
                                    : Icons.info_outline_rounded,
                                size: 16,
                                color: colorScheme.primary,
                              ),
                              const SizedBox(width: 6),
                              Expanded(
                                child: Text(
                                  _status.androidSdkInt >= 30
                                      ? '当前系统 API ${_status.androidSdkInt}（支持 Android 11+ 无障碍内存截屏 + 内置离线中文 OCR）'
                                      : '当前系统 API ${_status.androidSdkInt}（低于 Android 11，仅支持节点文字读取与手动截屏识图）',
                                  style: Theme.of(context).textTheme.bodySmall,
                                ),
                              ),
                            ],
                          ),
                        ),
                    ],
                  ),
                ),
                const SizedBox(height: 16),

                // 2. 双模式弹窗确认偏好设置
                _SectionHeader('悬浮确认弹窗习惯（自由切换）'),
                Card(
                  elevation: 0,
                  color: colorScheme.surfaceContainerLow,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: Padding(
                    padding: const EdgeInsets.all(14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        SegmentedButton<AutoPopupMode>(
                          segments: const [
                            ButtonSegment(
                              value: AutoPopupMode.countdown,
                              label: Text('倒计时自动保存'),
                              icon: Icon(Icons.timer_outlined),
                            ),
                            ButtonSegment(
                              value: AutoPopupMode.manualConfirm,
                              label: Text('手动点击确认'),
                              icon: Icon(Icons.touch_app_outlined),
                            ),
                          ],
                          selected: {_status.popupMode},
                          onSelectionChanged: (s) => _changePopupMode(s.first),
                        ),
                        const SizedBox(height: 10),
                        Text(
                          _status.popupMode == AutoPopupMode.countdown
                              ? '弹窗出现后若 ${_status.countdownSeconds} 秒内未操作将自动按推荐分类入账；一旦你点了分类或勾选框，倒计时会自动暂停。'
                              : '弹窗会一直保留直到你手动点击「确认记账」或「忽略」，完全防止误记。',
                          style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                color: colorScheme.onSurfaceVariant,
                              ),
                        ),
                        if (_status.popupMode == AutoPopupMode.countdown) ...[
                          const SizedBox(height: 10),
                          Wrap(
                            spacing: 8,
                            children: [3, 5, 8, 10].map((sec) {
                              return ChoiceChip(
                                label: Text('$sec 秒'),
                                selected: _status.countdownSeconds == sec,
                                onSelected: (_) => _changeCountdownSeconds(sec),
                              );
                            }).toList(),
                          ),
                        ],
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 16),

                // 3. 权限实时体检列表
                _SectionHeader('权限实时体检（一步直达系统设置）'),
                Card(
                  elevation: 0,
                  color: colorScheme.surfaceContainerLow,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: Column(
                    children: [
                      _PermissionTile(
                        title: '1. 无障碍服务（核心）',
                        subtitle: '仅限监听支付宝/微信支付结果页，识别后即焚截图',
                        granted: _status.accessibilityEnabled,
                        actionLabel: '去开启',
                        onTap: AutoCaptureBridge.openAccessibilitySettings,
                      ),
                      const Divider(height: 1, indent: 56),
                      _PermissionTile(
                        title: '2. 悬浮窗权限（核心）',
                        subtitle: '用于在支付成功页顶部弹出迷你确认记账窗',
                        granted: _status.overlayPermissionGranted,
                        actionLabel: '去授权',
                        onTap: AutoCaptureBridge.openOverlaySettings,
                      ),
                      const Divider(height: 1, indent: 56),
                      _PermissionTile(
                        title: '3. 忽略电池优化（推荐防掉线）',
                        subtitle: '降低 OriginOS 等国产系统后台误杀无障碍的概率',
                        granted: _status.ignoringBatteryOptimizations,
                        actionLabel: '去设置',
                        onTap: AutoCaptureBridge.requestIgnoreBatteryOptimizations,
                      ),
                    ],
                  ),
                ),
                const SizedBox(height: 16),

                // 4. iQOO / OriginOS 专属保活与半自动入口引导
                _SectionHeader('iQOO / OriginOS 防杀后台与半自动快捷用法'),
                Card(
                  elevation: 0,
                  color: colorScheme.secondaryContainer.withValues(alpha: 0.4),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: const Padding(
                    padding: EdgeInsets.all(14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          'OriginOS 防掉无障碍三步建议',
                          style: TextStyle(fontWeight: FontWeight.w700),
                        ),
                        SizedBox(height: 6),
                        Text('1. 系统设置 → 应用与权限 → 应用管理 → 私房记账 → 权限管理 → 打开「自启动」；'),
                        Text('2. 同页面进入「耗电管理 / 电池」→ 选择「允许后台高耗电」；'),
                        Text('3. 打开手机最近任务卡片，把「私房记账」向下拉或点右上角「锁定」。'),
                        Divider(height: 20),
                        Text(
                          '免无障碍 / 半自动快捷记账（永不掉后台）',
                          style: TextStyle(fontWeight: FontWeight.w700),
                        ),
                        SizedBox(height: 6),
                        Text('• 方式一：付完款截个图，直接点系统「分享 → 私房记账」，离线秒认金额与收款方；'),
                        Text('• 方式二：下拉手机控制中心点编辑，把「私房识图记账」磁贴拖出来，付完款下拉点一下即可识图。'),
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 16),

                // 5. 离线实测实验室（真机调优与体验验证）
                _SectionHeader('真机离线实测实验室'),
                Card(
                  elevation: 0,
                  color: colorScheme.surfaceContainerLow,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: Padding(
                    padding: const EdgeInsets.all(14),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        FilledButton.tonalIcon(
                          onPressed: _triggerSimulatedOverlay,
                          icon: const Icon(Icons.layers_outlined),
                          label: const Text('模拟弹一次悬浮确认窗（免真实付款测试）'),
                        ),
                        const SizedBox(height: 10),
                        OutlinedButton.icon(
                          onPressed: _testingOcr ? null : _runOcrLabTest,
                          icon: const Icon(Icons.document_scanner_outlined),
                          label: Text(
                            _testingOcr
                                ? '正在本机离线识别中...'
                                : '从相册选支付截图测试离线 OCR 精度',
                          ),
                        ),
                        if (_lastOcrReport != null) ...[
                          const SizedBox(height: 12),
                          Container(
                            padding: const EdgeInsets.all(10),
                            decoration: BoxDecoration(
                              color: colorScheme.surfaceContainerHighest,
                              borderRadius: BorderRadius.circular(10),
                            ),
                            child: SelectableText(
                              _lastOcrReport!,
                              style: const TextStyle(fontSize: 12),
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                ),
                const SizedBox(height: 16),

                // 6. 内存诊断日志
                Row(
                  children: [
                    Expanded(child: _SectionHeader('最近本机识别日志（仅存内存）')),
                    if (_logs.isNotEmpty)
                      TextButton(
                        onPressed: () async {
                          await AutoCaptureBridge.clearDiagnosticLogs();
                          await _reload();
                        },
                        child: const Text('清空'),
                      ),
                  ],
                ),
                Card(
                  elevation: 0,
                  color: colorScheme.surfaceContainerLow,
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(16),
                  ),
                  child: Padding(
                    padding: const EdgeInsets.all(14),
                    child: _logs.isEmpty
                        ? Text(
                            '暂无日志。开启无障碍后或点击上方测试按钮，这里会显示每一步识别过程与耗时。',
                            style: Theme.of(context).textTheme.bodySmall?.copyWith(
                                  color: colorScheme.outline,
                                ),
                          )
                        : Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: _logs
                                .take(15)
                                .map(
                                  (line) => Padding(
                                    padding: const EdgeInsets.only(bottom: 4),
                                    child: Text(
                                      line,
                                      style: const TextStyle(fontSize: 12),
                                    ),
                                  ),
                                )
                                .toList(),
                          ),
                  ),
                ),
              ],
            ),
    );
  }
}

class _SectionHeader extends StatelessWidget {
  const _SectionHeader(this.title);

  final String title;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.fromLTRB(4, 0, 4, 8),
      child: Text(
        title,
        style: Theme.of(context).textTheme.titleSmall?.copyWith(
              fontWeight: FontWeight.w700,
              color: Theme.of(context).colorScheme.onSurfaceVariant,
            ),
      ),
    );
  }
}

class _PermissionTile extends StatelessWidget {
  const _PermissionTile({
    required this.title,
    required this.subtitle,
    required this.granted,
    required this.actionLabel,
    required this.onTap,
  });

  final String title;
  final String subtitle;
  final bool granted;
  final String actionLabel;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    return ListTile(
      leading: Icon(
        granted ? Icons.check_circle_rounded : Icons.error_outline_rounded,
        color: granted ? colorScheme.primary : Colors.orange.shade700,
      ),
      title: Text(title, style: const TextStyle(fontWeight: FontWeight.w600)),
      subtitle: Text(subtitle),
      trailing: granted
          ? Text(
              '已就绪',
              style: TextStyle(
                color: colorScheme.primary,
                fontWeight: FontWeight.w700,
              ),
            )
          : FilledButton.tonal(
              onPressed: onTap,
              child: Text(actionLabel),
            ),
      onTap: onTap,
    );
  }
}
