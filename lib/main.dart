import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/data/app_database.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/state/ledger_controller.dart';
import 'package:sifang_ledger/ui/home_shell.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  final repository = LedgerRepository(AppDatabase());
  runApp(SifangLedgerApp(repository: repository));
}

/// 私房记账应用根组件
class SifangLedgerApp extends StatefulWidget {
  const SifangLedgerApp({
    super.key,
    required this.repository,
  });

  final ILedgerRepository repository;

  @override
  State<SifangLedgerApp> createState() => _SifangLedgerAppState();
}

class _SifangLedgerAppState extends State<SifangLedgerApp> {
  late final LedgerController _controller;

  @override
  void initState() {
    super.initState();
    _controller = LedgerController(widget.repository);
  }

  @override
  void dispose() {
    _controller.dispose();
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
      home: HomeShell(controller: _controller),
    );
  }
}
