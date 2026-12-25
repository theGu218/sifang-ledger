import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/payment_text_parser.dart';

void main() {
  test('准确解析微信支付成功页（商户名在金额上方，忽略优惠金额）', () {
    const sample = '''
支付成功
二食堂麻辣烫
¥15.50
商家优惠 已优惠¥1.50
支付方式 零钱
完成
''';
    final result = PaymentTextParser.parse(
      sample,
      packageHint: 'com.tencent.mm',
    );
    expect(result, isNotNull);
    expect(result!.app, DetectedPaymentApp.wechat);
    expect(result.type, TransactionType.expense);
    expect(result.amountCents, 1550);
    expect(result.payee, '二食堂麻辣烫');
  });

  test('准确解析支付宝扫码支付成功页（含显式收款方标签与花呗噪声过滤）', () {
    const sample = '''
支付宝
支付成功
18.00元
收款方：瑞幸咖啡(大学城店)
付款方式：花呗
蚂蚁积分 +18
完成
''';
    final result = PaymentTextParser.parse(
      sample,
      packageHint: 'com.eg.android.AlipayGphone',
    );
    expect(result, isNotNull);
    expect(result!.app, DetectedPaymentApp.alipay);
    expect(result.type, TransactionType.expense);
    expect(result.amountCents, 1800);
    expect(result.payee, '瑞幸咖啡(大学城店)');
  });

  test('兼容离线 OCR 把 ¥ 识别成 Y 且识别个人收款码', () {
    const ocrSample = '''
付款成功
Y 12.00
王阿姨
零钱支付
返回商家
''';
    final result = PaymentTextParser.parse(ocrSample);
    expect(result, isNotNull);
    expect(result!.app, DetectedPaymentApp.wechat);
    expect(result.amountCents, 1200);
    expect(result.payee, '王阿姨');
  });

  test('自动忽略提现、余额宝转入、充值等内部资金流转画面', () {
    const withdrawSample = '''
支付宝
提现成功
¥500.00
工商银行(尾号1234)
''';
    expect(
      PaymentTextParser.parse(
        withdrawSample,
        packageHint: 'com.eg.android.AlipayGphone',
      ),
      isNull,
    );

    const yebSample = '''
余额宝转入成功
¥200.00
完成
''';
    expect(PaymentTextParser.parse(yebSample), isNull);
  });

  test('没有支付成功强信号时，全自动模式不误触发，但半自动手动识图模式允许解析', () {
    const chatSample = '''
瑞幸咖啡
¥18.00
''';
    expect(
      PaymentTextParser.parse(chatSample, requireSuccessSignal: true),
      isNull,
    );

    final manualRes = PaymentTextParser.parse(
      chatSample,
      requireSuccessSignal: false,
    );
    expect(manualRes, isNotNull);
    expect(manualRes!.amountCents, 1800);
    expect(manualRes.payee, '瑞幸咖啡');
  });
}
