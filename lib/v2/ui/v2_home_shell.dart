import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:sifang_ledger/v2/services/v2_image_capture_service.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_backup_migration_page.dart';
import 'package:sifang_ledger/v2/ui/v2_insights_page.dart';
import 'package:sifang_ledger/v2/ui/v2_manage_page.dart';
import 'package:sifang_ledger/v2/ui/v2_record_page.dart';
import 'package:sifang_ledger/v2/ui/v2_transactions_page.dart';

/// 新版账本主框架：三标签「首页｜明细｜管理」，先过启动门禁再进入日常视图。
///
/// 统一承接免后台权限的冷/热启动入口：系统分享截图、通知栏磁贴直达选图、
/// 启动残留临时副本清理与前后台刷新。
class V2HomeShell extends StatefulWidget {
  const V2HomeShell({
    super.key,
    required this.controller,
    this.homeBuilder,
    this.transactionsBuilder,
    this.manageBuilder,
    this.upgradeRecoveryBuilder,
    this.pickImageDraftOverride,
    this.ocrRunnerOverride,
    this.enablePlatformHooks = true,
  });

  final LedgerV2Controller controller;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      homeBuilder;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      transactionsBuilder;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      manageBuilder;
  final Widget Function(BuildContext context, LedgerV2Controller controller)?
      upgradeRecoveryBuilder;

  /// 测试注入：拦截选图识图动作（如验证磁贴直达选图或管理页选图）。
  final Future<V2CapturedImageDraft?> Function()? pickImageDraftOverride;

  /// 测试注入：自定义分享临时图离线 OCR 执行器。
  final Future<OcrRecognitionResult> Function(String path)? ocrRunnerOverride;

  /// 是否挂载原生通道监听与临时目录清理（测试中默认也可安全运行）。
  final bool enablePlatformHooks;

  @override
  State<V2HomeShell> createState() => _V2HomeShellState();
}

class _V2HomeShellState extends State<V2HomeShell> with WidgetsBindingObserver {
  int _tabIndex = 0;
  StreamSubscription<String>? _sharedImageSub;
  StreamSubscription<void>? _quickPickSub;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    widget.controller.addListener(_onChanged);
    _bootstrap();
  }

  Future<void> _bootstrap() async {
    await widget.controller.initialize();
    if (!mounted || !widget.enablePlatformHooks) return;

    // 清理异常退出可能残留的旧临时截图/导出文件（非阻塞）。
    unawaited(
      TempFileCleaner.cleanupStaleTempFiles(
        imageModifiedBefore: DateTime.now().subtract(const Duration(minutes: 5)),
      ).catchError(
        (_) => const TempCleanupReport(
          deletedImageCount: 0,
          deletedExportCount: 0,
        ),
      ),
    );

    _sharedImageSub = AutoCaptureBridge.onSharedImagePath.listen((path) {
      _handleSharedImage(path);
    });
    _quickPickSub = AutoCaptureBridge.onQuickPickImage.listen((_) {
      _handlePickImageForOcr();
    });

    final pendingShared = await AutoCaptureBridge.consumePendingSharedImage();
    if (pendingShared != null && pendingShared.isNotEmpty) {
      await _handleSharedImage(pendingShared);
      return;
    }
    final pendingQuickPick =
        await AutoCaptureBridge.consumePendingQuickPickImage();
    if (pendingQuickPick) {
      await _handlePickImageForOcr();
    }
  }

  @override
  void dispose() {
    _sharedImageSub?.cancel();
    _quickPickSub?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    widget.controller.removeListener(_onChanged);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed && widget.controller.isReady) {
      // 切回前台仅刷新快照，绝不重放任何历史表单提交。
      widget.controller.refreshAll();
    }
  }

  void _onChanged() {
    if (mounted) setState(() {});
  }

  Future<void> _openRecord({V2CapturedImageDraft? draft}) async {
    if (!mounted || !widget.controller.isReady) return;
    await Navigator.push<void>(
      context,
      MaterialPageRoute<void>(
        builder: (_) => V2RecordPage(
          controller: widget.controller,
          initialMode: draft?.kind == V2TxKind.income
              ? V2RecordMode.income
              : V2RecordMode.expense,
          prefillAmountCents: draft?.amountCents,
          prefillPayee: draft?.payee,
          prefillPlatform: draft?.platform,
          prefillSource: draft?.source,
        ),
      ),
    );
  }

  Future<void> _handleSharedImage(String tempPath) async {
    if (!mounted || !widget.controller.isReady) {
      TempFileCleaner.safeDeleteFileSync(tempPath);
      return;
    }
    try {
      final draft =
          await V2ImageCaptureService.recognizePrivateTempImageAndClean(
        tempImagePath: tempPath,
        ocrRunner: widget.ocrRunnerOverride,
      );
      if (!mounted) return;
      if (draft == null) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(content: Text('未从截图中识别到有效金额，可手动补记')),
        );
        return;
      }
      await _openRecord(draft: draft);
    } catch (_) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('离线识图失败，临时副本已清理')),
      );
    }
  }

  Future<void> _handlePickImageForOcr() async {
    if (!mounted || !widget.controller.isReady) return;
    try {
      final draft = widget.pickImageDraftOverride != null
          ? await widget.pickImageDraftOverride!()
          : await V2ImageCaptureService.pickAndRecognizeFromGallery(
              ocrRunner: widget.ocrRunnerOverride,
            );
      if (!mounted || draft == null) return;
      await _openRecord(draft: draft);
    } catch (_) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('选图识图失败，临时副本已清理')),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final c = widget.controller;
    if (c.initializing && c.startupDecision == null) {
      return const Scaffold(
        body: Center(child: CircularProgressIndicator()),
      );
    }
    if (c.startupError != null && c.startupDecision == null) {
      return Scaffold(
        body: Center(
          child: Padding(
            padding: const EdgeInsets.all(24),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Text('账本启动检查失败：${c.startupError}'),
                const SizedBox(height: 12),
                FilledButton(
                  onPressed: () => c.initialize(),
                  child: const Text('重试'),
                ),
              ],
            ),
          ),
        ),
      );
    }
    if (!c.isReady) {
      return widget.upgradeRecoveryBuilder?.call(context, c) ??
          V2StartupGatePage(controller: c);
    }

    final pages = <Widget>[
      widget.homeBuilder?.call(context, c) ?? V2InsightsPage(controller: c),
      widget.transactionsBuilder?.call(context, c) ??
          V2TransactionsPage(controller: c),
      widget.manageBuilder?.call(context, c) ??
          V2ManagePage(
            controller: c,
            onPickImageForOcr: _handlePickImageForOcr,
          ),
    ];

    return Scaffold(
      body: Column(
        children: [
          if (c.pendingRefreshWarning != null)
            MaterialBanner(
              content: Text(c.pendingRefreshWarning!),
              actions: [
                TextButton(
                  onPressed: () => c.refreshAll(),
                  child: const Text('重新刷新'),
                ),
                TextButton(
                  onPressed: c.clearPendingRefreshWarning,
                  child: const Text('知道了'),
                ),
              ],
            ),
          Expanded(child: IndexedStack(index: _tabIndex, children: pages)),
        ],
      ),
      floatingActionButton: _tabIndex < 2
          ? FloatingActionButton.extended(
              key: const Key('v2_fab_record'),
              onPressed: () => _openRecord(),
              icon: const Icon(Icons.add_rounded),
              label: const Text('记一笔'),
            )
          : null,
      bottomNavigationBar: NavigationBar(
        key: const Key('v2_bottom_nav'),
        selectedIndex: _tabIndex,
        onDestinationSelected: (idx) => setState(() => _tabIndex = idx),
        destinations: const [
          NavigationDestination(
            icon: Icon(Icons.pie_chart_outline_rounded),
            selectedIcon: Icon(Icons.pie_chart_rounded),
            label: '首页',
          ),
          NavigationDestination(
            icon: Icon(Icons.receipt_long_outlined),
            selectedIcon: Icon(Icons.receipt_long_rounded),
            label: '明细',
          ),
          NavigationDestination(
            icon: Icon(Icons.tune_rounded),
            selectedIcon: Icon(Icons.tune_rounded),
            label: '管理',
          ),
        ],
      ),
    );
  }
}
