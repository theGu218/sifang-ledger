import 'package:sifang_ledger/models/ledger_models.dart';

/// 默认预置分类与账户（贴合大学生日常，且后续均可在应用内自由增删改）
class DefaultSeed {
  static const List<LedgerCategory> expenseCategories = [
    LedgerCategory(
      name: '餐饮',
      type: TransactionType.expense,
      iconName: 'restaurant',
      colorValue: 0xFFE67E22,
      sortOrder: 1,
      isDefault: true,
    ),
    LedgerCategory(
      name: '零食饮品',
      type: TransactionType.expense,
      iconName: 'local_cafe',
      colorValue: 0xFFE84393,
      sortOrder: 2,
      isDefault: true,
    ),
    LedgerCategory(
      name: '购物日用',
      type: TransactionType.expense,
      iconName: 'shopping_bag',
      colorValue: 0xFF3498DB,
      sortOrder: 3,
      isDefault: true,
    ),
    LedgerCategory(
      name: '交通出行',
      type: TransactionType.expense,
      iconName: 'directions_transit',
      colorValue: 0xFF00A896,
      sortOrder: 4,
      isDefault: true,
    ),
    LedgerCategory(
      name: '学习资料',
      type: TransactionType.expense,
      iconName: 'menu_book',
      colorValue: 0xFF6C5CE7,
      sortOrder: 5,
      isDefault: true,
    ),
    LedgerCategory(
      name: '娱乐社交',
      type: TransactionType.expense,
      iconName: 'sports_esports',
      colorValue: 0xFFFD79A8,
      sortOrder: 6,
      isDefault: true,
    ),
    LedgerCategory(
      name: '水电宿舍',
      type: TransactionType.expense,
      iconName: 'home',
      colorValue: 0xFF0984E3,
      sortOrder: 7,
      isDefault: true,
    ),
    LedgerCategory(
      name: '医疗健康',
      type: TransactionType.expense,
      iconName: 'local_hospital',
      colorValue: 0xFFD63031,
      sortOrder: 8,
      isDefault: true,
    ),
    LedgerCategory(
      name: '其他',
      type: TransactionType.expense,
      iconName: 'category',
      colorValue: 0xFF636E72,
      sortOrder: 99,
      isDefault: true,
    ),
  ];

  static const List<LedgerCategory> incomeCategories = [
    LedgerCategory(
      name: '生活费',
      type: TransactionType.income,
      iconName: 'savings',
      colorValue: 0xFF2ECC71,
      sortOrder: 1,
      isDefault: true,
    ),
    LedgerCategory(
      name: '兼职/奖学金',
      type: TransactionType.income,
      iconName: 'school',
      colorValue: 0xFF1ABC9C,
      sortOrder: 2,
      isDefault: true,
    ),
    LedgerCategory(
      name: '退款返现',
      type: TransactionType.income,
      iconName: 'replay',
      colorValue: 0xFF3498DB,
      sortOrder: 3,
      isDefault: true,
    ),
    LedgerCategory(
      name: '红包转账',
      type: TransactionType.income,
      iconName: 'redeem',
      colorValue: 0xFFE74C3C,
      sortOrder: 4,
      isDefault: true,
    ),
    LedgerCategory(
      name: '其他',
      type: TransactionType.income,
      iconName: 'category',
      colorValue: 0xFF636E72,
      sortOrder: 99,
      isDefault: true,
    ),
  ];

  static const List<LedgerAccount> accounts = [
    LedgerAccount(
      name: '微信',
      iconName: 'chat_bubble',
      colorValue: 0xFF07C160,
      sortOrder: 1,
      isDefault: true,
    ),
    LedgerAccount(
      name: '支付宝',
      iconName: 'account_balance_wallet',
      colorValue: 0xFF1677FF,
      sortOrder: 2,
      isDefault: true,
    ),
    LedgerAccount(
      name: '银行卡',
      iconName: 'credit_card',
      colorValue: 0xFF5C6BC0,
      sortOrder: 3,
      isDefault: true,
    ),
    LedgerAccount(
      name: '校园卡',
      iconName: 'badge',
      colorValue: 0xFFFF9800,
      sortOrder: 4,
      isDefault: true,
    ),
    LedgerAccount(
      name: '现金',
      iconName: 'payments',
      colorValue: 0xFF795548,
      sortOrder: 5,
      isDefault: true,
    ),
  ];
}
