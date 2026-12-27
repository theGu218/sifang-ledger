import 'dart:convert';
import 'dart:io';

import 'package:intl/intl.dart';
import 'package:share_plus/share_plus.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/src/validated_backup.dart';
import 'package:sifang_ledger/services/temp_file_cleaner.dart';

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
  static const String backupAppTag = ValidatedBackup.appTag;
  static const int backupSchemaVersion = ValidatedBackup.schemaVersion;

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
    final backup = ValidatedBackup.parse(jsonText);
    await backup.restoreInto(repo);
    return BackupRestoreResult(
      categoryCount: backup.categoryCount,
      accountCount: backup.accountCount,
      budgetCount: backup.budgetCount,
      transactionCount: backup.transactionCount,
    );
  }

  /// 将文本保存至专属私有导出临时目录并调起系统分享面板（写入前自动清理旧导出，取消分享立即销毁副本）
  static Future<File> saveAndShareTextFile({
    required String fileName,
    required String content,
    required String mimeType,
    String? shareText,
  }) async {
    final file = await TempFileCleaner.prepareExportFile(fileName: fileName);
    await file.writeAsBytes(utf8.encode(content), flush: true);
    final result = await SharePlus.instance.share(
      ShareParams(
        files: [XFile(file.path, mimeType: mimeType, name: fileName)],
        text: shareText,
      ),
    );
    if (result.status == ShareResultStatus.dismissed) {
      await TempFileCleaner.cleanupDismissedShareExport(file);
    }
    return file;
  }
}
