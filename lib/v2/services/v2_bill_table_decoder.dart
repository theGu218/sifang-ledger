import 'dart:convert';
import 'dart:typed_data';

import 'package:charset/charset.dart';
import 'package:sifang_ledger/v2/models/v2_models.dart';
import 'package:spreadsheet_decoder/spreadsheet_decoder.dart';

/// 纯表格解码结果：只保留账单原始字符串与文件 SHA-256 指纹，不擅自做账务裁决。
class DecodedBillTable {
  const DecodedBillTable({
    required this.platform,
    required this.fileName,
    required this.fileFingerprint,
    required this.rows,
  });

  final V2BillPlatformKind platform;
  final String fileName;
  final String fileFingerprint;
  final List<V2RawBillRowInput> rows;
}

/// 微信（CSV / XLSX）与支付宝（CSV，自动兼容 GBK / UTF-8）纯表格解码器。
///
/// 职责边界：只负责字符集解码、定位表头、逐行按原样提取字符串列和计算文件指纹；
/// 分类、去重、转账/手续费/退款匹配与账务校验全部交给 Kotlin `BillImportEngine`。
class V2BillTableDecoder {
  /// 从官方账单文件字节流解码为原始行列表。
  static DecodedBillTable decode({
    required Uint8List bytes,
    required String fileName,
  }) {
    if (bytes.isEmpty) {
      throw const FormatException('所选账单文件为空');
    }
    final fingerprint = computeSha256Hex(bytes);
    final rawTable = _extractRawRows(bytes, fileName);
    if (rawTable.isEmpty) {
      throw const FormatException('账单文件中没有读取到有效数据行');
    }

    final headerIdx = _findHeaderRowIndex(rawTable);
    if (headerIdx < 0) {
      throw const FormatException('未识别到微信或支付宝官方账单表头，请确认文件未被修改');
    }

    final headers = rawTable[headerIdx].map(_cleanHeader).toList();
    final platform = _detectPlatform(headers, rawTable.take(headerIdx));
    final col = _HeaderIndex(headers);

    final out = <V2RawBillRowInput>[];
    for (var i = headerIdx + 1; i < rawTable.length; i++) {
      final row = rawTable[i];
      if (row.every((cell) => cell.trim().isEmpty)) continue;
      final rawTime = col.cell(row, const ['交易时间', '交易创建时间', '付款时间']);
      final rawAmount = col.cell(row, const ['金额(元)', '金额（元）', '金额']);
      if (rawTime.isEmpty && rawAmount.isEmpty) continue;

      out.add(
        V2RawBillRowInput(
          rowIndex: i,
          rawTime: rawTime,
          rawDirection: col.cell(row, const ['收/支', '收/付款方式']),
          rawAmount: rawAmount,
          rawPayee: col.cell(row, const ['交易对方', '对方账号']),
          rawProduct: col.cell(row, const ['商品', '商品说明', '商品名称']),
          rawCategoryHint: col.cell(row, const ['交易分类', '交易类型']),
          rawStatus: col.cell(row, const ['当前状态', '交易状态', '资金状态']),
          rawPaymentMethod: col.cell(row, const ['支付方式', '收/付款方式']),
          rawOrderId: col.cell(row, const ['交易单号', '交易订单号']),
          rawMerchantOrderId: col.cell(row, const ['商户单号', '商家订单号']),
          rawRemark: col.cell(row, const ['备注']),
        ),
      );
    }

    if (out.isEmpty) {
      throw const FormatException('表头下方没有可导入的数据行');
    }

    return DecodedBillTable(
      platform: platform,
      fileName: fileName,
      fileFingerprint: fingerprint,
      rows: out,
    );
  }

  static List<List<String>> _extractRawRows(Uint8List bytes, String fileName) {
    final lower = fileName.toLowerCase();
    if (lower.endsWith('.xlsx')) {
      final decoder = SpreadsheetDecoder.decodeBytes(bytes, update: false);
      if (decoder.tables.isEmpty) return const [];
      final firstSheet = decoder.tables.values.first;
      return firstSheet.rows
          .map(
            (r) => r.map((cell) => cell == null ? '' : cell.toString().trim()).toList(),
          )
          .toList();
    }
    final text = _decodeCsvText(bytes);
    return _parseCsvRows(text);
  }

  static String _decodeCsvText(Uint8List bytes) {
    // 优先检测 UTF-8 BOM 或严格 UTF-8；失败则回落到 GBK（支付宝/部分微信账单）。
    if (bytes.length >= 3 &&
        bytes[0] == 0xEF &&
        bytes[1] == 0xBB &&
        bytes[2] == 0xBF) {
      return utf8.decode(bytes.sublist(3), allowMalformed: true);
    }
    try {
      return utf8.decode(bytes, allowMalformed: false);
    } catch (_) {
      return gbk.decode(bytes);
    }
  }

  static List<List<String>> _parseCsvRows(String text) {
    final rows = <List<String>>[];
    final currentRow = <String>[];
    final buf = StringBuffer();
    var inQuotes = false;

    for (var i = 0; i < text.length; i++) {
      final ch = text[i];
      if (inQuotes) {
        if (ch == '"') {
          if (i + 1 < text.length && text[i + 1] == '"') {
            buf.write('"');
            i++;
          } else {
            inQuotes = false;
          }
        } else {
          buf.write(ch);
        }
      } else {
        if (ch == '"') {
          inQuotes = true;
        } else if (ch == ',') {
          currentRow.add(buf.toString().trim());
          buf.clear();
        } else if (ch == '\r' || ch == '\n') {
          if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
            i++;
          }
          currentRow.add(buf.toString().trim());
          buf.clear();
          rows.add(List<String>.of(currentRow));
          currentRow.clear();
        } else {
          buf.write(ch);
        }
      }
    }
    if (buf.isNotEmpty || currentRow.isNotEmpty) {
      currentRow.add(buf.toString().trim());
      rows.add(List<String>.of(currentRow));
    }
    return rows;
  }

  static String _cleanHeader(String raw) =>
      raw.replaceAll('\uFEFF', '').replaceAll('\t', '').trim();

  static int _findHeaderRowIndex(List<List<String>> rows) {
    for (var i = 0; i < rows.length && i < 40; i++) {
      final cleaned = rows[i].map(_cleanHeader).toList();
      final hasTime = cleaned.any((c) => c == '交易时间' || c == '交易创建时间');
      final hasCounterparty = cleaned.contains('交易对方');
      final hasAmount =
          cleaned.any((c) => c == '金额(元)' || c == '金额（元）' || c == '金额');
      if (hasTime && hasCounterparty && hasAmount) {
        return i;
      }
    }
    return -1;
  }

  static V2BillPlatformKind _detectPlatform(
    List<String> headers,
    Iterable<List<String>> preamble,
  ) {
    final preText = preamble.expand((r) => r).join(' ');
    if (preText.contains('支付宝') || headers.contains('交易订单号')) {
      return V2BillPlatformKind.alipay;
    }
    if (preText.contains('微信') || headers.contains('当前状态')) {
      return V2BillPlatformKind.wechat;
    }
    return headers.contains('商品说明')
        ? V2BillPlatformKind.alipay
        : V2BillPlatformKind.wechat;
  }

  /// 纯 Dart 标准 SHA-256（无额外第三方依赖），用于生成稳定的账单文件指纹。
  static String computeSha256Hex(Uint8List data) {
    const k = <int>[
      0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1,
      0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
      0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786,
      0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
      0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147,
      0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
      0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
      0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
      0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a,
      0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
      0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];
    int rotr(int x, int n) => ((x & 0xffffffff) >>> n) | ((x << (32 - n)) & 0xffffffff);

    final bitLen = data.length * 8;
    final padLen = ((56 - (data.length + 1) % 64) + 64) % 64;
    final totalLen = data.length + 1 + padLen + 8;
    final msg = Uint8List(totalLen);
    msg.setRange(0, data.length, data);
    msg[data.length] = 0x80;
    final bd = ByteData.sublistView(msg);
    bd.setUint32(totalLen - 8, (bitLen ~/ 0x100000000) & 0xffffffff);
    bd.setUint32(totalLen - 4, bitLen & 0xffffffff);

    var h0 = 0x6a09e667;
    var h1 = 0xbb67ae85;
    var h2 = 0x3c6ef372;
    var h3 = 0xa54ff53a;
    var h4 = 0x510e527f;
    var h5 = 0x9b05688c;
    var h6 = 0x1f83d9ab;
    var h7 = 0x5be0cd19;

    final w = List<int>.filled(64, 0);
    for (var offset = 0; offset < totalLen; offset += 64) {
      for (var i = 0; i < 16; i++) {
        w[i] = bd.getUint32(offset + i * 4);
      }
      for (var i = 16; i < 64; i++) {
        final s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >>> 3);
        final s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >>> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) & 0xffffffff;
      }
      var a = h0;
      var b = h1;
      var c = h2;
      var d = h3;
      var e = h4;
      var f = h5;
      var g = h6;
      var h = h7;
      for (var i = 0; i < 64; i++) {
        final s1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
        final ch = (e & f) ^ ((~e & 0xffffffff) & g);
        final temp1 = (h + s1 + ch + k[i] + w[i]) & 0xffffffff;
        final s0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
        final maj = (a & b) ^ (a & c) ^ (b & c);
        final temp2 = (s0 + maj) & 0xffffffff;
        h = g;
        g = f;
        f = e;
        e = (d + temp1) & 0xffffffff;
        d = c;
        c = b;
        b = a;
        a = (temp1 + temp2) & 0xffffffff;
      }
      h0 = (h0 + a) & 0xffffffff;
      h1 = (h1 + b) & 0xffffffff;
      h2 = (h2 + c) & 0xffffffff;
      h3 = (h3 + d) & 0xffffffff;
      h4 = (h4 + e) & 0xffffffff;
      h5 = (h5 + f) & 0xffffffff;
      h6 = (h6 + g) & 0xffffffff;
      h7 = (h7 + h) & 0xffffffff;
    }

    final words = [h0, h1, h2, h3, h4, h5, h6, h7];
    return words.map((x) => x.toRadixString(16).padLeft(8, '0')).join();
  }
}

class _HeaderIndex {
  _HeaderIndex(List<String> headers) {
    for (var i = 0; i < headers.length; i++) {
      _map.putIfAbsent(headers[i], () => i);
    }
  }

  final Map<String, int> _map = <String, int>{};

  String cell(List<String> row, List<String> aliases) {
    for (final alias in aliases) {
      final idx = _map[alias];
      if (idx != null && idx < row.length) {
        return row[idx].replaceAll('\t', '').trim();
      }
    }
    return '';
  }
}
