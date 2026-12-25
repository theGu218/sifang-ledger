import 'package:sifang_ledger/models/ledger_models.dart';

/// 支付渠道识别结果
enum DetectedPaymentApp {
  wechat('wechat', '微信', '微信'),
  alipay('alipay', '支付宝', '支付宝'),
  unknown('unknown', '未知渠道', '');

  const DetectedPaymentApp(this.code, this.label, this.preferredAccountName);

  final String code;
  final String label;
  final String preferredAccountName;

  static DetectedPaymentApp fromPackageOrCode(String raw) {
    final lower = raw.toLowerCase();
    if (lower.contains('tencent.mm') || lower == 'wechat' || lower == '微信') {
      return DetectedPaymentApp.wechat;
    }
    if (lower.contains('alipay') || lower == '支付宝') {
      return DetectedPaymentApp.alipay;
    }
    return DetectedPaymentApp.unknown;
  }
}

/// 从支付成功页或截图文字中提取出的结构化记账草稿
class ParsedPaymentEvent {
  const ParsedPaymentEvent({
    required this.app,
    required this.type,
    required this.amountCents,
    required this.payee,
    required this.rawText,
  });

  final DetectedPaymentApp app;
  final TransactionType type;
  final int amountCents;
  final String payee;
  final String rawText;
}

/// 支付结果页文本解析引擎（用于截屏 OCR 与无障碍文字提取，100% 本地离线）
class PaymentTextParser {
  /// 表示本次交易已完成的强信号词
  static const List<String> _successSignals = [
    '支付成功',
    '付款成功',
    '交易成功',
    '转账成功',
    '已支付',
    '缴费成功',
    '扣款成功',
  ];

  /// 表示内部资金流转或非消费画面的忽略词（避免误记提现/充值/理财转入）
  static const List<String> _ignoreScreenSignals = [
    '提现成功',
    '提现申请已提交',
    '充值成功',
    '转入余额宝',
    '余额宝转入成功',
    '转入零钱通',
    '零钱通转入成功',
    '还信用卡成功',
    '信用卡还款成功',
    '账单详情',
  ];

  /// 收款方候选行需要排除的常见系统噪声文本
  static const List<String> _payeeNoiseExact = [
    '支付成功',
    '付款成功',
    '交易成功',
    '转账成功',
    '缴费成功',
    '已完成',
    '完成',
    '关闭',
    '返回',
    '返回商家',
    '查看账单',
    '查看详情',
    '支付方式',
    '付款方式',
    '支付时间',
    '收款方',
    '收款人',
    '商品',
    '零钱',
    '零钱通',
    '花呗',
    '余额宝',
    '账户余额',
    '微信支付',
    '支付宝',
    '优惠',
    '立减',
    '随机立减',
    '积分',
    '蚂蚁积分',
    '支付有礼',
    '摇一摇',
  ];

  static const List<String> _payeeNoiseContains = [
    '支付成功',
    '付款成功',
    '交易成功',
    '转账成功',
    '已优惠',
    '立减',
    '红包抵扣',
    '商家优惠',
    '积分',
    '支付方式',
    '付款方式',
    '点击查看',
    '关注公众号',
    '领福利',
    '立即领取',
    '抽奖',
    '支付有礼',
    '蚂蚁森林',
    '能量',
    '使用',
    '余额',
    '花呗',
    '零钱',
    '储蓄卡',
    '信用卡',
    '银行(',
    '银行（',
  ];

  /// 解析屏幕/OCR 识别出的多行文字；若不是有效消费支付结果页则返回 null
  static ParsedPaymentEvent? parse(
    String rawText, {
    String packageHint = '',
    bool requireSuccessSignal = true,
  }) {
    final normalized = rawText
        .replaceAll('\r\n', '\n')
        .replaceAll('\r', '\n')
        .trim();
    if (normalized.isEmpty) return null;

    // 1. 过滤内部提现、充值、理财转入等非消费页面
    for (final ignore in _ignoreScreenSignals) {
      if (normalized.contains(ignore)) {
        return null;
      }
    }

    // 2. 校验是否包含“支付成功”类强信号（半自动手动截图识别时允许宽松识别）
    final hasSuccess = _successSignals.any(normalized.contains);
    if (requireSuccessSignal && !hasSuccess) {
      return null;
    }

    // 3. 拆分干净文本行
    final lines = normalized
        .split('\n')
        .map((e) => e.trim())
        .where((e) => e.isNotEmpty)
        .toList();
    if (lines.isEmpty) return null;

    // 4. 识别支付渠道（优先包名，其次文本关键词）
    var app = DetectedPaymentApp.fromPackageOrCode(packageHint);
    if (app == DetectedPaymentApp.unknown) {
      if (normalized.contains('支付宝') ||
          normalized.contains('花呗') ||
          normalized.contains('余额宝') ||
          normalized.contains('蚂蚁')) {
        app = DetectedPaymentApp.alipay;
      } else if (normalized.contains('微信支付') ||
          normalized.contains('零钱') ||
          normalized.contains('零钱通')) {
        app = DetectedPaymentApp.wechat;
      }
    }

    // 5. 提取主支付金额（分）
    final amountMatch = _extractMainAmount(lines);
    if (amountMatch == null) return null;

    // 6. 判断收支方向（绝大多数支付结果页为支出；如明确为“已收款”则记收入）
    final isIncome = normalized.contains('收款成功') || normalized.contains('已收款');
    final type = isIncome ? TransactionType.income : TransactionType.expense;

    // 7. 提取收款方 / 商户名
    final payee = _extractPayee(lines, amountLineIndex: amountMatch.lineIndex);

    return ParsedPaymentEvent(
      app: app,
      type: type,
      amountCents: amountMatch.cents,
      payee: payee,
      rawText: normalized,
    );
  }

  /// 提取金额并避开“优惠 ¥1.00 / 立减 0.50”等干扰金额
  static _AmountMatch? _extractMainAmount(List<String> lines) {
    // 优先匹配带货币符号的独立金额行（兼容 OCR 把 ¥ 误认成 ￥ / Y / 半角符号）
    final currencyRegex = RegExp(
      r'^[¥￥Yy]?\s*[-+]?\s*(\d{1,6}(?:,\d{3})*(?:\.\d{1,2})?)\s*元?$',
    );
    final inlineCurrencyRegex = RegExp(
      r'[¥￥]\s*(\d{1,6}(?:,\d{3})*(?:\.\d{1,2}))',
    );
    final plainDecimalRegex = RegExp(r'^(\d{1,6}\.\d{2})$');

    _AmountMatch? best;

    for (var i = 0; i < lines.length; i++) {
      final line = lines[i];
      if (_isDiscountLine(line)) continue;

      final strict = currencyRegex.firstMatch(line);
      if (strict != null) {
        final hasSymbolOrDecimal = line.contains('¥') ||
            line.contains('￥') ||
            line.contains('元') ||
            line.contains('.');
        if (hasSymbolOrDecimal) {
          final cents = MoneyFormat.parsePositiveYuanToCents(strict.group(1)!);
          if (cents != null && cents <= 50000000) {
            // 越靠上且带货币符号的独立金额行通常是主金额
            return _AmountMatch(cents: cents, lineIndex: i);
          }
        }
      }

      final plain = plainDecimalRegex.firstMatch(line);
      if (plain != null) {
        final cents = MoneyFormat.parsePositiveYuanToCents(plain.group(1)!);
        if (cents != null && cents <= 50000000) {
          best ??= _AmountMatch(cents: cents, lineIndex: i);
        }
      }

      final inline = inlineCurrencyRegex.firstMatch(line);
      if (inline != null) {
        final cents = MoneyFormat.parsePositiveYuanToCents(inline.group(1)!);
        if (cents != null && cents <= 50000000) {
          best ??= _AmountMatch(cents: cents, lineIndex: i);
        }
      }
    }

    return best;
  }

  static bool _isDiscountLine(String line) {
    return line.contains('优惠') ||
        line.contains('立减') ||
        line.contains('抵扣') ||
        line.contains('红包') ||
        line.contains('满减') ||
        line.contains('返现') ||
        line.contains('手续费');
  }

  static String _extractPayee(
    List<String> lines, {
    required int amountLineIndex,
  }) {
    // 1. 优先匹配显式标签：“收款方：XXX”、“付款给 XXX”、“已付款给XXX”
    final labeledRegex = RegExp(
      r'^(?:收款方|收款人|商户名称|商家|付款给|已付款给|转给)\s*[:：]?\s*(.+)$',
    );
    for (var i = 0; i < lines.length; i++) {
      final line = lines[i];
      final m = labeledRegex.firstMatch(line);
      if (m != null) {
        final candidate = _cleanPayee(m.group(1)!);
        if (_isValidPayee(candidate)) return candidate;
      }
      // 如果当前行就是“收款方”，下一行往往是商户名
      if ((line == '收款方' || line == '收款人' || line == '商家') &&
          i + 1 < lines.length) {
        final next = _cleanPayee(lines[i + 1]);
        if (_isValidPayee(next)) return next;
      }
    }

    // 2. 微信/支付宝经典布局：商户名紧贴在金额行的上一行或下一行
    final neighborOffsets = [-1, 1, -2, 2];
    for (final offset in neighborOffsets) {
      final idx = amountLineIndex + offset;
      if (idx < 0 || idx >= lines.length) continue;
      final candidate = _cleanPayee(lines[idx]);
      if (_isValidPayee(candidate)) return candidate;
    }

    return '';
  }

  static String _cleanPayee(String raw) {
    return raw
        .replaceAll(RegExp(r'^[>》•·\-\s]+'), '')
        .replaceAll(RegExp(r'[>》\s]+$'), '')
        .trim();
  }

  static bool _isValidPayee(String text) {
    if (text.isEmpty || text.length < 2 || text.length > 36) return false;
    if (_payeeNoiseExact.contains(text)) return false;
    for (final noise in _payeeNoiseContains) {
      if (text.contains(noise)) return false;
    }
    // 排除纯数字、纯金额、纯时间格式（如 2026-12-25 或 12:30）
    if (RegExp(r'^[¥￥Yy\d\.,:：\-\s元/]+$').hasMatch(text)) return false;
    return true;
  }
}

class _AmountMatch {
  const _AmountMatch({required this.cents, required this.lineIndex});

  final int cents;
  final int lineIndex;
}
