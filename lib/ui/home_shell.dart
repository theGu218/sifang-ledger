import 'dart:async';

import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/services/auto_capture_bridge.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/pages/add_edit_transaction_page.dart';
import 'package:sifang_ledger/ui/pages/auto_capture_settings_page.dart';
import 'package:sifang_ledger/ui/pages/insights_page.dart';
import 'package:sifang_ledger/ui/pages/manage_page.dart';
import 'package:sifang_ledger/ui/pages/transactions_page.dart';

/// 主界面底部导航容器（含后台自动记账返回刷新与系统分享截图接收）
class HomeShell extends StatefulWidget {
  const HomeShell({
    super.key,
    required this.controller,
  });

  final LedgerController controller;

  @override
  State<HomeShell> createState() => _HomeShellState();
}

class _HomeShellState extends State<HomeShell> with WidgetsBindingObserver {
  int _tabIndex = 0;
  StreamSubscription<String>? _sharedImageSub;
  late final DateTime _launchTime;

  @override
  void initState() {
    super.initState();
    _launchTime = DateTime.now();
    WidgetsBinding.instance.addObserver(this);
    widget.controller.refresh();
    _initSharedImageHandling();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _sharedImageSub?.cancel();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // 从支付宝/微信悬浮窗记账切回主界面时，自动刷新最新本地数据
    if (state == AppLifecycleState.resumed) {
      widget.controller.refresh();
    }
  }

  void _initSharedImageHandling() {
    _sharedImageSub = AutoCaptureBridge.onSharedImagePath.listen((imagePath) {
      // 同步登记活跃截图，防止启动清理并发删除刚抵达的分享图片
      TempFileCleaner.trackActiveImage(imagePath);
      if (!mounted) {
        TempFileCleaner.untrackActiveImage(imagePath);
        return;
      }
      ScreenshotCaptureHelper.recognizePathAndOpenEntry(
        context: context,
        controller: widget.controller,
        imagePath: imagePath,
        deleteAfterUse: true,
      );
    });

    WidgetsBinding.instance.addPostFrameCallback((_) async {
      final pendingPath = await AutoCaptureBridge.consumePendingSharedImage();
      if (pendingPath != null) {
        TempFileCleaner.trackActiveImage(pendingPath);
      }
      // 清理上次启动前遗留的旧截图、选图插件残留与过期导出副本，保护本次刚到达的分享图
      unawaited(
        TempFileCleaner.cleanupStaleTempFiles(
          excludePaths: pendingPath != null ? {pendingPath} : const {},
          imageModifiedBefore: _launchTime,
        ).catchError(
          (_) => const TempCleanupReport(
            deletedImageCount: 0,
            deletedExportCount: 0,
          ),
        ),
      );
      if (pendingPath != null) {
        if (!mounted) {
          TempFileCleaner.untrackActiveImage(pendingPath);
          return;
        }
        await ScreenshotCaptureHelper.recognizePathAndOpenEntry(
          context: context,
          controller: widget.controller,
          imagePath: pendingPath,
          deleteAfterUse: true,
        );
      }
    });
  }

  Future<void> _openAddTransaction() async {
    await Navigator.of(context).push(
      MaterialPageRoute<bool>(
        builder: (_) => AddEditTransactionPage(controller: widget.controller),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: widget.controller,
      builder: (context, _) {
        final pages = [
          TransactionsPage(controller: widget.controller),
          InsightsPage(controller: widget.controller),
          ManagePage(controller: widget.controller),
        ];

        return Scaffold(
          body: IndexedStack(index: _tabIndex, children: pages),
          floatingActionButton: _tabIndex == 0
              ? FloatingActionButton.extended(
                  key: const Key('fab_add_tx'),
                  onPressed: _openAddTransaction,
                  icon: const Icon(Icons.add_rounded),
                  label: const Text('记一笔'),
                )
              : null,
          bottomNavigationBar: NavigationBar(
            selectedIndex: _tabIndex,
            onDestinationSelected: (idx) => setState(() => _tabIndex = idx),
            destinations: const [
              NavigationDestination(
                icon: Icon(Icons.receipt_long_outlined),
                selectedIcon: Icon(Icons.receipt_long_rounded),
                label: '明细',
              ),
              NavigationDestination(
                icon: Icon(Icons.pie_chart_outline_rounded),
                selectedIcon: Icon(Icons.pie_chart_rounded),
                label: '钱花哪儿了',
              ),
              NavigationDestination(
                icon: Icon(Icons.settings_outlined),
                selectedIcon: Icon(Icons.settings_rounded),
                label: '管理',
              ),
            ],
          ),
        );
      },
    );
  }
}
