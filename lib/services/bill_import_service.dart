import 'dart:convert';
import 'dart:typed_data';

import 'package:charset/charset.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/category_classifier.dart';
import 'package:spreadsheet_decoder/spreadsheet_decoder.dart';

/// 识别出的官方账单平台
enum BillPlatform {
  wechat('wechat', '微信账单', '微信'),
  alipay('alipay', '支付宝账单', '支付宝');

  const BillPlatform(this.code, this.label, this.preferredAccountName);

  final String code;
  final String label;
  final String preferredAccountName;
}

/// 候选账单去重状态
enum ImportDuplicateStatus {
  none,
  exactDuplicate,
  suspectedManualDuplicate,
}

/// 单条待确认导入的候选账单
class BillImportCandidate {
  BillImportCandidate({
    required this.platform,
    required this.type,
    required this.amountCents,
    required this.occurredAt,
    required this.payee,
    required this.note,
    required this.billCategoryHint,
    required this.externalId,
    required this.selectedCategoryId,
    required this.selectedAccountId,
    required this.classificationSource,
    required this.duplicateStatus,
    this.duplicateHint,
    bool? selected,
    this.rememberRule = false,
  }) : selected = selected ?? (duplicateStatus == ImportDuplicateStatus.none);

  final BillPlatform platform;
  final TransactionType type;
  final int amountCents;
  final DateTime occurredAt;
  final String payee;
  final String note;
  final String billCategoryHint;
  final String externalId;

  int selectedCategoryId;
  int selectedAccountId;
  ClassificationSource classificationSource;
  final ImportDuplicateStatus duplicateStatus;
  final String? duplicateHint;

  /// 用户是否在预览页勾选导入
  bool selected;

  /// 用户是否勾选“记住此收款方的分类”写入私人记忆本
  bool rememberRule;

  LedgerTransaction toTransaction() {
    return LedgerTransaction(
      type: type,
      amountCents: amountCents,
      categoryId: selectedCategoryId,
      accountId: selectedAccountId,
      payee: payee,
      note: note,
      occurredAt: occurredAt,
      source: TransactionSource.importBill,
      externalId: externalId,
    );
  }
}

/// 整个账单文件的解析与预览结果
class BillImportPreview {
  const BillImportPreview({
    required this.platform,
    required this.fileName,
    required this.candidates,
    required this.skippedNeutralCount,
    required this.skippedInvalidStatusCount,
    required this.skippedMalformedCount,
  });

  final BillPlatform platform;
  final String fileName;
  final List<BillImportCandidate> candidates;
  final int skippedNeutralCount;
  final int skippedInvalidStatusCount;
  final int skippedMalformedCount;

  int get exactDuplicateCount => candidates
      .where((c) => c.duplicateStatus == ImportDuplicateStatus.exactDuplicate)
      .length;

  int get suspectedDuplicateCount => candidates
      .where(
        (c) =>
            c.duplicateStatus == ImportDuplicateStatus.suspectedManualDuplicate,
      )
      .length;

  int get selectedCount => candidates.where((c) => c.selected).length;

  int get totalSkippedNonBillCount =>
      skippedNeutralCount + skippedInvalidStatusCount + skippedMalformedCount;
}

/// 批量导入执行结果
class BillImportExecutionResult {
  const BillImportExecutionResult({
    required this.importedCount,
    required this.skippedDuplicateCount,
    required this.savedRuleCount,
  });

  final int importedCount;
  final int skippedDuplicateCount;
  final int savedRuleCount;
}

/// 微信（CSV / XLSX）与支付宝（CSV，自动兼容 GBK / UTF-8）官方账单解析与去重服务
class BillImportService {
  static const _invalidStatusKeywords = [
    '交易关闭',
    '已关闭',
    '等待付款',
    '支付失败',
    '失败',
    '已全额退款',
    '全额退款',
    '对方已退还',
    '已撤销',
  ];

  /// 解析账单文件字节流，自动识别平台、分类归类并执行双重去重检测
  static Future<BillImportPreview> parseAndPreview({
    required Uint8List bytes,
    required String fileName,
    required ILedgerRepository repository,
  }) async {
    if (bytes.isEmpty) {
      throw const FormatException('所选账单文件为空');
    }

    final rows = _extractRows(bytes, fileName);
    if (rows.isEmpty) {
      throw const FormatException('账单文件中没有读取到有效数据行');
    }

    final headerInfo = _locateHeader(rows);
    if (headerInfo == null) {
      throw const FormatException(
        '未能识别为微信或支付宝官方导出的账单格式，请确认上传的是未修改表头的原始 CSV 或 XLSX 文件',
      );
    }

    final categories = await repository.getCategories();
    final accounts = await repository.getAccounts();
    final personalRules = await repository.getPayeeRules();
    final existingExternalIds = await repository.getExistingExternalIds();
    final existingDetails = await repository.queryTransactions();

    final defaultAccount = accounts.firstWhere(
      (a) => a.name == headerInfo.platform.preferredAccountName,
      orElse: () => accounts.first,
    );

    final seenExternalIds = <String>{};
    final candidates = <BillImportCandidate>[];
    var skippedNeutral = 0;
    var skippedInvalidStatus = 0;
    var skippedMalformed = 0;

    for (var i = headerInfo.headerRowIndex + 1; i < rows.length; i++) {
      final row = rows[i];
      if (row.every((cell) => cell.trim().isEmpty)) continue;

      String cellAt(int? idx) {
        if (idx == null || idx < 0 || idx >= row.length) return '';
        return _cleanCell(row[idx]);
      }

      final timeRaw = cellAt(headerInfo.timeCol);
      final directionRaw = cellAt(headerInfo.directionCol);
      final amountRaw = cellAt(headerInfo.amountCol);

      // 跳过尾部汇总行或分隔线
      if (timeRaw.isEmpty && amountRaw.isEmpty) continue;
      if (timeRaw.startsWith('---') || timeRaw.startsWith('共')) continue;

      final occurredAt = _parseDateTime(timeRaw);
      if (occurredAt == null) {
        skippedMalformed++;
        continue;
      }

      final statusRaw = cellAt(headerInfo.statusCol);
      if (_isInvalidStatus(statusRaw)) {
        skippedInvalidStatus++;
        continue;
      }

      final type = _parseDirection(directionRaw);
      if (type == null) {
        skippedNeutral++;
        continue;
      }

      final amountCents = _parseAmountCents(amountRaw);
      if (amountCents == null || amountCents <= 0) {
        skippedMalformed++;
        continue;
      }

      final payee = _normalizeOptionalText(cellAt(headerInfo.payeeCol));
      final product = _normalizeOptionalText(cellAt(headerInfo.productCol));
      final remark = _normalizeOptionalText(cellAt(headerInfo.remarkCol));
      final billCategory =
          _normalizeOptionalText(cellAt(headerInfo.categoryCol));
      final orderId = _normalizeOptionalText(cellAt(headerInfo.orderIdCol));

      final noteParts = <String>[];
      if (product.isNotEmpty && product != payee) {
        noteParts.add(product);
      }
      if (remark.isNotEmpty && remark != product && remark != payee) {
        noteParts.add(remark);
      }
      final note = noteParts.join(' · ');

      final externalId = orderId.isNotEmpty
          ? '${headerInfo.platform.code}:$orderId'
          : '${headerInfo.platform.code}:fp:${occurredAt.millisecondsSinceEpoch}:${type.code}:$amountCents:$payee';

      // 双重去重检测
      ImportDuplicateStatus dupStatus = ImportDuplicateStatus.none;
      String? dupHint;

      if (existingExternalIds.contains(externalId) ||
          seenExternalIds.contains(externalId)) {
        dupStatus = ImportDuplicateStatus.exactDuplicate;
        dupHint = '该官方单号已导入过';
      } else {
        final manualMatch = _findSuspectedManualDuplicate(
          existingDetails: existingDetails,
          type: type,
          amountCents: amountCents,
          occurredAt: occurredAt,
          payee: payee,
        );
        if (manualMatch != null) {
          dupStatus = ImportDuplicateStatus.suspectedManualDuplicate;
          dupHint =
              '疑似与已有记录重复（${manualMatch.transaction.payee.isNotEmpty ? manualMatch.transaction.payee : manualMatch.category.name}）';
        }
      }
      seenExternalIds.add(externalId);

      // 本地三层智能归类
      final classification = CategoryClassifier.classify(
        type: type,
        payee: payee,
        note: note,
        billCategoryHint: billCategory,
        categories: categories,
        personalRules: personalRules,
      );

      final finalNote = note.isNotEmpty
          ? note
          : (classification.suggestedNote ?? '');

      candidates.add(
        BillImportCandidate(
          platform: headerInfo.platform,
          type: type,
          amountCents: amountCents,
          occurredAt: occurredAt,
          payee: payee,
          note: finalNote,
          billCategoryHint: billCategory,
          externalId: externalId,
          selectedCategoryId: classification.category.id!,
          selectedAccountId: defaultAccount.id!,
          classificationSource: classification.source,
          duplicateStatus: dupStatus,
          duplicateHint: dupHint,
        ),
      );
    }

    return BillImportPreview(
      platform: headerInfo.platform,
      fileName: fileName,
      candidates: candidates,
      skippedNeutralCount: skippedNeutral,
      skippedInvalidStatusCount: skippedInvalidStatus,
      skippedMalformedCount: skippedMalformed,
    );
  }

  /// 执行用户确认后的批量入库，并同步保存用户勾选的「私人记忆本」规则
  static Future<BillImportExecutionResult> commitImport({
    required List<BillImportCandidate> candidates,
    required ILedgerRepository repository,
  }) async {
    final chosen = candidates.where((c) => c.selected).toList();
    if (chosen.isEmpty) {
      return const BillImportExecutionResult(
        importedCount: 0,
        skippedDuplicateCount: 0,
        savedRuleCount: 0,
      );
    }

    var savedRuleCount = 0;
    final savedKeywords = <String>{};
    for (final c in chosen) {
      if (c.rememberRule && c.payee.trim().isNotEmpty) {
        final kw = c.payee.trim();
        if (savedKeywords.add(kw)) {
          await repository.upsertPayeeRule(
            PayeeRule(
              payeeKeyword: kw,
              categoryId: c.selectedCategoryId,
            ),
            preserveExistingDefaultNote: true,
          );
          savedRuleCount++;
        }
      }
    }

    final txs = chosen.map((c) => c.toTransaction()).toList();
    final inserted = await repository.addTransactionsBatch(txs);

    return BillImportExecutionResult(
      importedCount: inserted,
      skippedDuplicateCount: txs.length - inserted,
      savedRuleCount: savedRuleCount,
    );
  }

  // ==================== 底层解码与表格抽取 ====================

  static List<List<String>> _extractRows(Uint8List bytes, String fileName) {
    final lowerName = fileName.toLowerCase();
    final looksLikeZip = bytes.length >= 4 &&
        bytes[0] == 0x50 &&
        bytes[1] == 0x4B &&
        bytes[2] == 0x03 &&
        bytes[3] == 0x04;

    if (lowerName.endsWith('.xlsx') || looksLikeZip) {
      return _extractXlsxRows(bytes);
    }
    final text = _decodeTextBytes(bytes);
    return _parseCsvRows(text);
  }

  static List<List<String>> _extractXlsxRows(Uint8List bytes) {
    final SpreadsheetDecoder decoder;
    try {
      decoder = SpreadsheetDecoder.decodeBytes(bytes);
    } catch (_) {
      throw const FormatException('无法解析该 Excel (.xlsx) 文件，请确认文件未损坏且未加密');
    }
    for (final table in decoder.tables.values) {
      if (table.rows.isEmpty) continue;
      return table.rows
          .map(
            (row) => row.map((cell) => cell?.toString() ?? '').toList(),
          )
          .toList();
    }
    return const [];
  }

  /// 自动兼容 UTF-8（含 BOM）与中文 Windows/支付宝常见的 GBK 编码
  static String _decodeTextBytes(Uint8List bytes) {
    try {
      final text = utf8.decode(bytes);
      return text.startsWith('\uFEFF') ? text.substring(1) : text;
    } on FormatException {
      return gbk.decode(bytes);
    }
  }

  /// 标准 CSV 行解析器（兼容引号转义、字段内逗号、CRLF/LF）
  static List<List<String>> _parseCsvRows(String input) {
    final rows = <List<String>>[];
    var currentRow = <String>[];
    final currentCell = StringBuffer();
    var inQuotes = false;

    for (var i = 0; i < input.length; i++) {
      final ch = input[i];
      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < input.length && input[i + 1] == '"') {
            currentCell.write('"');
            i++;
          } else {
            inQuotes = false;
          }
        } else {
          currentCell.write(ch);
        }
      } else {
        if (ch == '"') {
          inQuotes = true;
        } else if (ch == ',') {
          currentRow.add(currentCell.toString());
          currentCell.clear();
        } else if (ch == '\r') {
          if (i + 1 < input.length && input[i + 1] == '\n') {
            i++;
          }
          currentRow.add(currentCell.toString());
          currentCell.clear();
          rows.add(currentRow);
          currentRow = <String>[];
        } else if (ch == '\n') {
          currentRow.add(currentCell.toString());
          currentCell.clear();
          rows.add(currentRow);
          currentRow = <String>[];
        } else {
          currentCell.write(ch);
        }
      }
    }

    if (currentCell.isNotEmpty || currentRow.isNotEmpty) {
      currentRow.add(currentCell.toString());
      rows.add(currentRow);
    }
    return rows;
  }

  static _BillHeader? _locateHeader(List<List<String>> rows) {
    final maxScan = rows.length < 45 ? rows.length : 45;
    for (var i = 0; i < maxScan; i++) {
      final headers = rows[i].map(_cleanCell).toList();
      final timeCol = _findCol(headers, ['交易时间', '交易创建时间', '付款时间']);
      final directionCol = _findCol(headers, ['收/支', '收支']);
      final payeeCol = _findCol(headers, ['交易对方', '对方账户']);
      final amountCol = _findCol(headers, ['金额(元)', '金额（元）', '金额']);

      if (timeCol == null || directionCol == null || amountCol == null) {
        continue;
      }

      // 区分微信与支付宝表头特征
      final wechatOrderCol = _findCol(headers, ['交易单号']);
      final alipayOrderCol = _findCol(headers, ['交易订单号', '交易号']);
      final hasWechatHint = wechatOrderCol != null ||
          _findCol(headers, ['支付方式']) != null ||
          _findCol(headers, ['当前状态']) != null;

      final platform = (alipayOrderCol != null && !hasWechatHint)
          ? BillPlatform.alipay
          : (hasWechatHint ? BillPlatform.wechat : BillPlatform.alipay);

      return _BillHeader(
        platform: platform,
        headerRowIndex: i,
        timeCol: timeCol,
        directionCol: directionCol,
        amountCol: amountCol,
        payeeCol: payeeCol,
        productCol: _findCol(headers, ['商品说明', '商品名称', '商品']),
        categoryCol: _findCol(headers, ['交易分类', '交易类型']),
        statusCol: _findCol(headers, ['当前状态', '交易状态']),
        orderIdCol: alipayOrderCol ?? wechatOrderCol,
        remarkCol: _findCol(headers, ['备注']),
      );
    }
    return null;
  }

  static int? _findCol(List<String> headers, List<String> candidates) {
    for (final name in candidates) {
      final idx = headers.indexWhere((h) => h == name || h.contains(name));
      if (idx != -1) return idx;
    }
    return null;
  }

  static String _cleanCell(String raw) {
    return raw.replaceAll('\uFEFF', '').replaceAll('\t', '').trim();
  }

  static String _normalizeOptionalText(String raw) {
    final cleaned = _cleanCell(raw);
    if (cleaned == '/' || cleaned == '-' || cleaned == '--') {
      return '';
    }
    return cleaned;
  }

  static bool _isInvalidStatus(String status) {
    if (status.isEmpty) return false;
    for (final kw in _invalidStatusKeywords) {
      if (status.contains(kw)) return true;
    }
    return false;
  }

  static TransactionType? _parseDirection(String raw) {
    final cleaned = raw.trim();
    if (cleaned == '支出') return TransactionType.expense;
    if (cleaned == '收入') return TransactionType.income;
    return null;
  }

  static int? _parseAmountCents(String raw) {
    final cleaned = raw
        .replaceAll('¥', '')
        .replaceAll('￥', '')
        .replaceAll('元', '')
        .replaceAll(',', '')
        .replaceAll('+', '')
        .replaceAll('-', '')
        .trim();
    return MoneyFormat.parsePositiveYuanToCents(cleaned);
  }

  static DateTime? _parseDateTime(String raw) {
    final cleaned = raw.trim();
    if (cleaned.isEmpty) return null;

    // 1. 尝试标准 ISO 或 yyyy-MM-dd HH:mm:ss
    final isoTry = DateTime.tryParse(cleaned.replaceAll('/', '-'));
    if (isoTry != null) return isoTry;

    // 2. 兼容单数字月/日/小时（如 2026/12/5 9:05:10 或 2026-12-5 9:05）
    final m = RegExp(
      r'^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})(?:[ T](\d{1,2}):(\d{1,2})(?::(\d{1,2}))?)?',
    ).firstMatch(cleaned);
    if (m != null) {
      return DateTime(
        int.parse(m.group(1)!),
        int.parse(m.group(2)!),
        int.parse(m.group(3)!),
        m.group(4) != null ? int.parse(m.group(4)!) : 0,
        m.group(5) != null ? int.parse(m.group(5)!) : 0,
        m.group(6) != null ? int.parse(m.group(6)!) : 0,
      );
    }

    // 3. 兼容 Excel 序列日期数字（自 1899-12-30 起的天数）
    final serial = double.tryParse(cleaned);
    if (serial != null && serial > 30000 && serial < 80000) {
      final base = DateTime(1899, 12, 30);
      final ms = (serial * 24 * 60 * 60 * 1000).round();
      return base.add(Duration(milliseconds: ms));
    }
    return null;
  }

  static TransactionDetail? _findSuspectedManualDuplicate({
    required List<TransactionDetail> existingDetails,
    required TransactionType type,
    required int amountCents,
    required DateTime occurredAt,
    required String payee,
  }) {
    final targetPayee = payee.trim().toLowerCase();
    for (final existing in existingDetails) {
      final tx = existing.transaction;
      if (tx.type != type || tx.amountCents != amountCents) continue;

      final diffSeconds = tx.occurredAt.difference(occurredAt).inSeconds.abs();
      if (diffSeconds > 300) continue; // 超过 5 分钟不算同一笔

      final existingPayee = tx.payee.trim().toLowerCase();
      if (targetPayee.isEmpty || existingPayee.isEmpty) {
        if (diffSeconds <= 120) return existing;
      } else if (existingPayee == targetPayee ||
          existingPayee.contains(targetPayee) ||
          targetPayee.contains(existingPayee)) {
        return existing;
      }
    }
    return null;
  }
}

class _BillHeader {
  const _BillHeader({
    required this.platform,
    required this.headerRowIndex,
    required this.timeCol,
    required this.directionCol,
    required this.amountCol,
    required this.payeeCol,
    required this.productCol,
    required this.categoryCol,
    required this.statusCol,
    required this.orderIdCol,
    required this.remarkCol,
  });

  final BillPlatform platform;
  final int headerRowIndex;
  final int timeCol;
  final int directionCol;
  final int amountCol;
  final int? payeeCol;
  final int? productCol;
  final int? categoryCol;
  final int? statusCol;
  final int? orderIdCol;
  final int? remarkCol;
}
