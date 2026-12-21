import 'package:material_ui/material_ui.dart';

/// 分类与账户图标及配色注册表
class IconRegistry {
  static const Map<String, IconData> icons = {
    'restaurant': Icons.restaurant_rounded,
    'local_cafe': Icons.local_cafe_rounded,
    'shopping_bag': Icons.shopping_bag_rounded,
    'directions_transit': Icons.directions_transit_rounded,
    'menu_book': Icons.menu_book_rounded,
    'sports_esports': Icons.sports_esports_rounded,
    'home': Icons.home_rounded,
    'local_hospital': Icons.local_hospital_rounded,
    'category': Icons.category_rounded,
    'savings': Icons.savings_rounded,
    'school': Icons.school_rounded,
    'replay': Icons.replay_rounded,
    'redeem': Icons.redeem_rounded,
    'chat_bubble': Icons.chat_bubble_rounded,
    'account_balance_wallet': Icons.account_balance_wallet_rounded,
    'credit_card': Icons.credit_card_rounded,
    'badge': Icons.badge_rounded,
    'payments': Icons.payments_rounded,
    'flight': Icons.flight_rounded,
    'pets': Icons.pets_rounded,
    'fitness_center': Icons.fitness_center_rounded,
    'phone_android': Icons.phone_android_rounded,
    'checkroom': Icons.checkroom_rounded,
    'card_giftcard': Icons.card_giftcard_rounded,
  };

  static const List<int> palette = [
    0xFF2E7D6B,
    0xFFE67E22,
    0xFFE84393,
    0xFF3498DB,
    0xFF00A896,
    0xFF6C5CE7,
    0xFF0984E3,
    0xFFD63031,
    0xFF2ECC71,
    0xFF5C6BC0,
    0xFFFF9800,
    0xFF795548,
    0xFF636E72,
  ];

  static IconData resolve(String name) {
    return icons[name] ?? Icons.label_rounded;
  }
}
