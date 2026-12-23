import 'dart:convert';
import 'dart:io';

import 'package:intl/intl.dart';
import 'package:path/path.dart' as p;
import 'package:path_provider/path_provider.dart';
import 'package:share_plus/share_plus.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';

/// 备份恢复结果统计
class BackupRestoreResult {
  const BackupRestoreResult({
    required this.categoryCount,
    required this.accountCount,
    required this.budgetCount,
    required this.transactionCount,
  });

  final int categoryCount;
  final int accountCount;
  final int budgetCount;
  final int transactionCount;
}

/// CSV 表格导出与本地整库 JSON 备份恢复服务（纯本地离线运行）
class ExportBackupService {
  static const String backupAppTag = 'sifang_ledger';
  static const int backupSchemaVersion = 1;

  /// 将账单明细构建为带 UTF-8 BOM 的 CSV 文本（Windows Excel 双击直接打开不乱码）
  static String buildCsv(List<TransactionDetail> details) {
    final buffer = StringBuffer('\uFEFF');
    buffer.writeln('日期时间,收支类型,金额(元),分类,账户,收款方,备注,来源');

    final dateFmt = DateFormat('yyyy-MM-dd HH:mm');
    for (final item in details) {
      final tx = item.transaction;
      final fields = [
        dateFmt.format(tx.occurredAt),
        tx.type.label,
        MoneyFormat.formatYuan(tx.amountCents),
        item.category.name,
        item.account.name,
        tx.payee,
        tx.note,
        tx.source.label,
      ];
      buffer.writeln(fields.map(_escapeCsvField).join(','));
    }
    return buffer.toString();
  }

  static String _escapeCsvField(String raw) {
    var value = raw;
    // 防止电子表格软件将用户输入误当成公式执行
    if (value.isNotEmpty &&
        (value.startsWith('=') ||
            value.startsWith('+') ||
            value.startsWith('-') ||
            value.startsWith('@'))) {
      value = "'$value";
    }
    final needsQuote = value.contains(',') ||
        value.contains('"') ||
        value.contains('\n') ||
        value.contains('\r');
    if (!needsQuote) return value;
    return '"${value.replaceAll('"', '""')}"';
  }

  /// 导出整库数据为格式化 JSON 备份字符串
  static Future<String> buildBackupJson(ILedgerRepository repo) async {
    final categories = await repo.getCategories();
    final accounts = await repo.getAccounts();
    final budgets = await repo.getAllBudgets();
    final payeeRules = await repo.getPayeeRules();
    final details = await repo.queryTransactions();
    final transactions = details.map((d) => d.transaction).toList();

    final payload = <String, Object?>{
      'app': backupAppTag,
      'schemaVersion': backupSchemaVersion,
      'exportedAt': DateTime.now().toIso8601String(),
      'categories': categories.map((c) => c.toMap()).toList(),
      'accounts': accounts.map((a) => a.toMap()).toList(),
      'budgets': budgets.map((b) => b.toMap()).toList(),
      'payeeRules': payeeRules.map((r) => r.toMap()).toList(),
      'transactions': transactions.map((t) => t.toMap()).toList(),
    };
    return const JsonEncoder.withIndent('  ').convert(payload);
  }

  /// 校验并从 JSON 备份文本恢复整库数据（校验失败绝不修改现有数据）
  static Future<BackupRestoreResult> restoreFromBackupJson(
    ILedgerRepository repo,
    String jsonText,
  ) async {
    final dynamic decoded;
    try {
      // 兼容可能带 UTF-8 BOM 的文本
      final cleaned =
          jsonText.startsWith('\uFEFF') ? jsonText.substring(1) : jsonText;
      decoded = jsonDecode(cleaned);
    } catch (_) {
      throw const FormatException('文件不是有效的 JSON 格式');
    }

    if (decoded is! Map<String, dynamic>) {
      throw const FormatException('备份文件顶层结构无效');
    }
    if (decoded['app'] != backupAppTag) {
      throw const FormatException('该文件不是「私房记账」导出的备份文件');
    }
    final version = decoded['schemaVersion'];
    if (version is! int || version > backupSchemaVersion) {
      throw const FormatException('不支持的备份文件版本，请升级应用后再试');
    }

    final rawCategories = decoded['categories'];
    final rawAccounts = decoded['accounts'];
    final rawBudgets = decoded['budgets'];
    final rawTransactions = decoded['transactions'];

    if (rawCategories is! List ||
        rawAccounts is! List ||
        rawBudgets is! List ||
        rawTransactions is! List) {
      throw const FormatException('备份文件缺少必要数据表');
    }

    final categories = rawCategories
        .map((e) => LedgerCategory.fromMap(Map<String, Object?>.from(e as Map)))
        .toList();
    final accounts = rawAccounts
        .map((e) => LedgerAccount.fromMap(Map<String, Object?>.from(e as Map)))
        .toList();
    final budgets = rawBudgets
        .map((e) => LedgerBudget.fromMap(Map<String, Object?>.from(e as Map)))
        .toList();
    final transactions = rawTransactions
        .map(
          (e) => LedgerTransaction.fromMap(Map<String, Object?>.from(e as Map)),
        )
        .toList();

    if (categories.isEmpty || accounts.isEmpty) {
      throw const FormatException('备份文件中的分类或账户为空，已取消恢复');
    }

    final catIds = categories.map((c) => c.id).whereType<int>().toSet();
    final accIds = accounts.map((a) => a.id).whereType<int>().toSet();
    for (final tx in transactions) {
      if (!catIds.contains(tx.categoryId) || !accIds.contains(tx.accountId)) {
        throw const FormatException('备份文件存在损坏的分类或账户关联，已取消恢复');
      }
      if (tx.amountCents <= 0) {
        throw const FormatException('备份文件包含非法金额记录，已取消恢复');
      }
    }

    final rawPayeeRules = decoded['payeeRules'];
    final payeeRules = rawPayeeRules is List
        ? rawPayeeRules
            .map((e) => PayeeRule.fromMap(Map<String, Object?>.from(e as Map)))
            .where((r) => catIds.contains(r.categoryId))
            .toList()
        : const <PayeeRule>[];

    await repo.replaceAllData(
      categories: categories,
      accounts: accounts,
      transactions: transactions,
      budgets: budgets,
      payeeRules: payeeRules,
    );

    return BackupRestoreResult(
      categoryCount: categories.length,
      accountCount: accounts.length,
      budgetCount: budgets.length,
      transactionCount: transactions.length,
    );
  }

  /// 将文本保存为临时文件并调起系统分享面板（可存本地文件管理或发到电脑）
  static Future<File> saveAndShareTextFile({
    required String fileName,
    required String content,
    required String mimeType,
    String? shareText,
  }) async {
    final dir = await getTemporaryDirectory();
    final file = File(p.join(dir.path, fileName));
    await file.writeAsBytes(utf8.encode(content), flush: true);
    await SharePlus.instance.share(
      ShareParams(
        files: [XFile(file.path, mimeType: mimeType, name: fileName)],
        text: shareText,
      ),
    );
    return file;
  }
}
