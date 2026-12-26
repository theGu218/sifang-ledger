import 'dart:convert';
import 'dart:typed_data';

import 'package:file_picker/file_picker.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:material_ui/material_ui.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/main.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/export_backup_service.dart';

final class _MemoryFile extends PlatformFile {
  _MemoryFile(String text) : bytes = utf8.encode(text);

  final Uint8List bytes;

  @override
  String get name => 'backup.json';

  @override
  Uri get uri => Uri.parse('memory://backup.json');

  @override
  Future<Uint8List> readAsBytes() async => bytes;

  @override
  int lengthSync() => bytes.length;

  @override
  Future<int> length() async => bytes.length;

  @override
  Stream<Uint8List> readAsByteStream() => Stream.value(bytes);

  @override
  Never get xFile => throw UnsupportedError('内存样本不访问系统文件');
}

class _Picker extends FilePickerPlatform {
  _Picker(this.text);
  final String text;

  @override
  Future<List<PlatformFile>> pickFiles({
    String? dialogTitle,
    String? initialDirectory,
    FileType type = FileType.any,
    List<String>? allowedExtensions,
    Function(FilePickerStatus)? onFileLoading,
    int compressionQuality = 0,
    AndroidOptions androidOptions = const AndroidOptions(),
    DarwinOptions darwinOptions = const DarwinOptions(),
    WindowsOptions windowsOptions = const WindowsOptions(),
    LinuxOptions linuxOptions = const LinuxOptions(),
    WebOptions webOptions = const WebOptions(),
  }) async => [_MemoryFile(text)];
}

Future<void> _openRestore(
  WidgetTester tester,
  ILedgerRepository repo,
  String file,
) async {
  final original = FilePickerPlatform.instance;
  addTearDown(() => FilePickerPlatform.instance = original);
  FilePickerPlatform.instance = _Picker(file);
  await tester.pumpWidget(SifangLedgerApp(repository: repo));
  await tester.pumpAndSettle();
  await tester.tap(find.text('管理'));
  await tester.pumpAndSettle();
  final restore = find.text('从本地备份文件恢复');
  await tester.scrollUntilVisible(
    restore,
    300,
    scrollable: find.byType(Scrollable).last,
  );
  await tester.pumpAndSettle();
  await tester.tap(restore);
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('先展示备份与现账的余额和规则差异，确认后才真正写入', (tester) async {
    final source = InMemoryLedgerRepository();
    final category = (await source.getCategories(type: TransactionType.expense))
        .first;
    await source.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2000,
        categoryId: category.id!,
        accountId: (await source.getAccounts()).first.id!,
        occurredAt: DateTime(2026, 3, 8),
      ),
    );
    await source.upsertPayeeRule(
      PayeeRule(payeeKeyword: '食堂', categoryId: category.id!),
    );
    final repo = InMemoryLedgerRepository();
    final file = await ExportBackupService.buildBackupJson(source);
    await _openRestore(tester, repo, '\uFEFF$file');
    expect(find.textContaining('¥0.00 → -¥20.00'), findsOneWidget);
    expect(find.textContaining('0 条 → 1 条'), findsOneWidget);
    expect(await repo.queryTransactions(), isEmpty);
    await tester.tap(find.text('确认替换'));
    await tester.pumpAndSettle();
    expect(find.textContaining('已恢复 1 笔账单和 1 条私人规则'), findsOneWidget);
    expect(
      (await repo.queryTransactions()).single.transaction.amountCents,
      2000,
    );
    expect((await repo.getPayeeRules()).single.payeeKeyword, '食堂');
  });

  testWidgets('预览期间只改了备注，笔数和余额不变也应取消替换', (tester) async {
    final repo = InMemoryLedgerRepository();
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 100,
        categoryId: (await repo.getCategories(type: TransactionType.expense))
            .first
            .id!,
        accountId: (await repo.getAccounts()).first.id!,
        occurredAt: DateTime(2026, 3, 8),
      ),
    );
    final file = await ExportBackupService.buildBackupJson(repo);
    await _openRestore(tester, repo, file);
    final tx = (await repo.queryTransactions()).single.transaction;
    await repo.updateTransaction(tx.copyWith(note: '核实后的备注'));
    await tester.tap(find.text('确认替换'));
    await tester.pumpAndSettle();
    expect((await repo.queryTransactions()).single.transaction.note, '核实后的备注');
    expect(find.textContaining('当前账本已变化'), findsOneWidget);
  });

  testWidgets('预览期间出现新付款时，旧确认不能覆盖这笔付款', (tester) async {
    final repo = InMemoryLedgerRepository();
    final empty = await ExportBackupService.buildBackupJson(repo);
    await _openRestore(tester, repo, empty);
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 2000,
        categoryId: (await repo.getCategories(type: TransactionType.expense))
            .first
            .id!,
        accountId: (await repo.getAccounts()).first.id!,
        occurredAt: DateTime(2026, 3, 8),
        source: TransactionSource.autoCapture,
      ),
    );
    await tester.tap(find.text('确认替换'));
    await tester.pumpAndSettle();
    expect((await repo.queryTransactions()).length, 1);
    expect(find.textContaining('当前账本已变化'), findsOneWidget);
  });

  testWidgets('选择无规则的旧备份后先提示影响，取消不改变现账', (tester) async {
    final repo = InMemoryLedgerRepository();
    await repo.upsertPayeeRule(
      PayeeRule(
        payeeKeyword: '食堂',
        categoryId: (await repo.getCategories()).first.id!,
      ),
    );
    final old = jsonDecode(
      await ExportBackupService.buildBackupJson(repo),
    ) as Map<String, dynamic>;
    old.remove('payeeRules');

    await _openRestore(tester, repo, jsonEncode(old));
    expect(find.text('确认替换当前账本？'), findsOneWidget);
    expect(find.textContaining('旧备份未包含私人规则'), findsOneWidget);
    expect(find.textContaining('现有 1 条规则将被清空'), findsOneWidget);
    expect((await repo.getPayeeRules()).single.payeeKeyword, '食堂');
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect((await repo.getPayeeRules()).single.payeeKeyword, '食堂');
  });
}
