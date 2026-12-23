import 'dart:convert';
import 'dart:typed_data';

import 'package:archive/archive.dart';
import 'package:charset/charset.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/bill_import_service.dart';

void main() {
  late InMemoryLedgerRepository repo;

  setUp(() {
    repo = InMemoryLedgerRepository();
  });

  test('能正确解码 GBK 编码的支付宝 CSV 账单，自动过滤不计收支与交易关闭并防重复导入', () async {
    final expenseCats = await repo.getCategories(type: TransactionType.expense);
    final foodCat = expenseCats.firstWhere((c) => c.name == '餐饮');

    // 先在私人记忆本记住个人收款码“王阿姨”
    await repo.upsertPayeeRule(
      PayeeRule(payeeKeyword: '王阿姨', categoryId: foodCat.id!),
    );

    const alipayCsv = '''
------------------------------------------------------------------------------------
支付宝交易记录明细查询
账号:[138****0000]
起始日期:[2026-12-01 00:00:00] 终止日期:[2026-12-31 23:59:59]
------------------------------------------------------------------------------------
交易时间,交易分类,交易对方,对方账号,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注
2026-12-20 12:15:00,其他,王阿姨,139****1111,收钱码付款,支出,14.50,花呗,交易成功,202612200001\t,M001,
2026-12-20 14:30:00,日用百货,瑞幸咖啡,luckin@alipay,生椰拿铁,支出,18.00,余额宝,交易成功,202612200002\t,M002,
2026-12-20 16:00:00,投资理财,余额宝,yeb@alipay,转入余额宝,不计收支,500.00,银行卡,交易成功,202612200003\t,M003,
2026-12-20 17:00:00,餐饮美食,某外卖店,wm@alipay,取消订单,支出,32.00,支付宝,交易关闭,202612200004\t,M004,
2026-12-21 09:00:00,退款,淘宝退款,tb@alipay,教材退货退款,收入,25.00,余额,交易成功,202612210005\t,M005,
''';

    // 模拟支付宝经典的 GBK 编码字节流
    final gbkBytes = Uint8List.fromList(gbk.encode(alipayCsv));
    final preview = await BillImportService.parseAndPreview(
      bytes: gbkBytes,
      fileName: 'alipay_record_202612.csv',
      repository: repo,
    );

    expect(preview.platform, BillPlatform.alipay);
    expect(preview.candidates.length, 3);
    expect(preview.skippedNeutralCount, 1);
    expect(preview.skippedInvalidStatusCount, 1);

    // 验证私人记忆本命中“王阿姨” -> 餐饮
    final c0 = preview.candidates[0];
    expect(c0.payee, '王阿姨');
    expect(c0.amountCents, 1450);
    expect(c0.classificationSource, ClassificationSource.personalMemory);
    expect(c0.selectedCategoryId, foodCat.id);

    // 验证内置词典命中“瑞幸咖啡” -> 零食饮品（优于账单自带的日用百货）
    final drinkCat = expenseCats.firstWhere((c) => c.name == '零食饮品');
    expect(preview.candidates[1].selectedCategoryId, drinkCat.id);

    // 验证收入退款识别
    expect(preview.candidates[2].type, TransactionType.income);
    expect(preview.candidates[2].amountCents, 2500);

    // 首次提交导入
    final firstResult = await BillImportService.commitImport(
      candidates: preview.candidates,
      repository: repo,
    );
    expect(firstResult.importedCount, 3);

    // 重复解析同一份文件：应全部标记为 exactDuplicate 且默认不勾选
    final secondPreview = await BillImportService.parseAndPreview(
      bytes: gbkBytes,
      fileName: 'alipay_record_202612.csv',
      repository: repo,
    );
    expect(secondPreview.exactDuplicateCount, 3);
    expect(secondPreview.selectedCount, 0);
  });

  test('能解析微信 UTF-8 CSV 账单并软去重识别已手动记过的同金额账单', () async {
    final foodCat = (await repo.getCategories(type: TransactionType.expense))
        .firstWhere((c) => c.name == '餐饮');
    final wechatAcc =
        (await repo.getAccounts()).firstWhere((a) => a.name == '微信');

    // 假设用户 1 分钟前手动记了一笔“二食堂麻辣烫 ¥15.00”
    await repo.addTransaction(
      LedgerTransaction(
        type: TransactionType.expense,
        amountCents: 1500,
        categoryId: foodCat.id!,
        accountId: wechatAcc.id!,
        payee: '二食堂麻辣烫',
        occurredAt: DateTime(2026, 12, 22, 12, 11, 0),
      ),
    );

    const wechatCsv = '''
微信支付账单明细
微信昵称：[测试用户]
起始时间：[2026-12-01 00:00:00] 终止时间：[2026-12-31 23:59:59]
----------------------微信支付账单明细列表--------------------
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2026-12-22 12:10:20,商户消费,二食堂麻辣烫,午饭,支出,¥15.00,零钱,支付成功,42000001\t,S001,"/"
2026-12-22 18:20:00,商户消费,校门口奶茶店,"芋泥波波,少冰",支出,¥13.50,零钱,支付成功,42000002\t,S002,"/"
2026-12-22 19:00:00,零钱通,零钱通,转入,/,¥200.00,零钱,支付成功,42000003\t,S003,"/"
2026-12-22 20:00:00,商户消费,某网店,商品,支出,¥99.00,零钱,已全额退款,42000004\t,S004,"/"
''';

    final bytes = Uint8List.fromList(utf8.encode('\uFEFF$wechatCsv'));
    final preview = await BillImportService.parseAndPreview(
      bytes: bytes,
      fileName: '微信支付账单.csv',
      repository: repo,
    );

    expect(preview.platform, BillPlatform.wechat);
    expect(preview.candidates.length, 2);
    expect(preview.skippedNeutralCount, 1);
    expect(preview.skippedInvalidStatusCount, 1);

    // 第一笔命中软去重（疑似与用户手动记过的重复），默认取消勾选
    expect(
      preview.candidates[0].duplicateStatus,
      ImportDuplicateStatus.suspectedManualDuplicate,
    );
    expect(preview.candidates[0].selected, isFalse);

    // 第二笔正常勾选，并勾选“记住规则”
    expect(preview.candidates[1].selected, isTrue);
    expect(preview.candidates[1].note, '芋泥波波,少冰');
    preview.candidates[1].rememberRule = true;

    final result = await BillImportService.commitImport(
      candidates: preview.candidates,
      repository: repo,
    );
    expect(result.importedCount, 1);
    expect(result.savedRuleCount, 1);

    final rules = await repo.getPayeeRules();
    expect(rules.any((r) => r.payeeKeyword == '校门口奶茶店'), isTrue);
  });

  test('能解析微信新版 .xlsx Excel 账单文件', () async {
    final xlsxBytes = _buildMinimalWechatXlsx([
      ['微信支付账单明细'],
      ['交易时间', '交易类型', '交易对方', '商品', '收/支', '金额(元)', '支付方式', '当前状态', '交易单号', '商户单号', '备注'],
      ['2026-12-23 08:30:00', '商户消费', '学校一食堂早餐', '豆浆油条', '支出', '¥6.50', '零钱', '支付成功', 'WX_XLSX_001', 'M1', '/'],
    ]);

    final preview = await BillImportService.parseAndPreview(
      bytes: xlsxBytes,
      fileName: '微信支付账单(202612).xlsx',
      repository: repo,
    );

    expect(preview.platform, BillPlatform.wechat);
    expect(preview.candidates.length, 1);
    expect(preview.candidates.first.payee, '学校一食堂早餐');
    expect(preview.candidates.first.amountCents, 650);
    expect(preview.candidates.first.note, '豆浆油条');
  });
}

/// 构造一个符合 OOXML 规范的最小 .xlsx 内存字节流用于自动化测试
Uint8List _buildMinimalWechatXlsx(List<List<String>> rows) {
  final archive = Archive();

  void addXml(String path, String xml) {
    final data = utf8.encode(xml);
    archive.addFile(ArchiveFile(path, data.length, data));
  }

  addXml(
    '[Content_Types].xml',
    '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
</Types>''',
  );

  addXml(
    '_rels/.rels',
    '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>''',
  );

  addXml(
    'xl/workbook.xml',
    '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
    <sheet name="Sheet1" sheetId="1" r:id="rId1"/>
  </sheets>
</workbook>''',
  );

  addXml(
    'xl/_rels/workbook.xml.rels',
    '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
</Relationships>''',
  );

  final sheetBuf = StringBuffer(
    '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
    '<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>',
  );
  for (var r = 0; r < rows.length; r++) {
    sheetBuf.write('<row r="${r + 1}">');
    for (var c = 0; c < rows[r].length; c++) {
      final colLetter = String.fromCharCode('A'.codeUnitAt(0) + c);
      final escaped = rows[r][c]
          .replaceAll('&', '&amp;')
          .replaceAll('<', '&lt;')
          .replaceAll('>', '&gt;');
      sheetBuf.write(
        '<c r="$colLetter${r + 1}" t="inlineStr"><is><t>$escaped</t></is></c>',
      );
    }
    sheetBuf.write('</row>');
  }
  sheetBuf.write('</sheetData></worksheet>');
  addXml('xl/worksheets/sheet1.xml', sheetBuf.toString());

  return Uint8List.fromList(ZipEncoder().encode(archive)!);
}
