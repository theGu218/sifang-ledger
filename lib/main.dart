import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/home_shell.dart';
import 'package:sifang_ledger/v2/bridge/ledger_v2_client.dart';
import 'package:sifang_ledger/v2/state/ledger_v2_controller.dart';
import 'package:sifang_ledger/v2/ui/v2_home_shell.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(
    SifangLedgerApp.v2(
      client: MethodChannelLedgerV2Client(),
    ),
  );
}

/// 私房记账应用根组件。
///
/// 生产入口 [SifangLedgerApp.v2] 全部走 Kotlin v2 账务通道与启动门禁；
/// 保留默认旧构造供既有回归测试持续守卫。
class SifangLedgerApp extends StatefulWidget {
  const SifangLedgerApp({
    super.key,
    required ILedgerRepository this.repository,
  })  : v2Client = null,
        v2NowProvider = null;

  const SifangLedgerApp.v2({
    super.key,
    required ILedgerV2Client client,
    this.v2NowProvider,
  })  : repository = null,
        v2Client = client;

  final ILedgerRepository? repository;
  final ILedgerV2Client? v2Client;
  final DateTime Function()? v2NowProvider;

  @override
  State<SifangLedgerApp> createState() => _SifangLedgerAppState();
}

class _SifangLedgerAppState extends State<SifangLedgerApp> {
  LedgerController? _legacyController;
  LedgerV2Controller? _v2Controller;

  @override
  void initState() {
    super.initState();
    if (widget.v2Client != null) {
      _v2Controller = LedgerV2Controller(
        widget.v2Client!,
        nowProvider: widget.v2NowProvider,
      );
    } else {
      _legacyController = LedgerController(widget.repository!);
    }
  }

  @override
  void dispose() {
    _v2Controller?.dispose();
    _legacyController?.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: '私房记账',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        useMaterial3: true,
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF2E7D6B),
          brightness: Brightness.light,
        ),
      ),
      darkTheme: ThemeData(
        useMaterial3: true,
        colorScheme: ColorScheme.fromSeed(
          seedColor: const Color(0xFF2E7D6B),
          brightness: Brightness.dark,
        ),
      ),
      themeMode: ThemeMode.system,
      home: _v2Controller != null
          ? V2HomeShell(controller: _v2Controller!)
          : HomeShell(controller: _legacyController!),
    );
  }
}
