import 'package:sifang_ledger/models/ledger_models.dart';

/// 纯本地三层智能归类引擎（零联网、越用越准）：
/// 1. 私人记忆本（用户自定义的收款方 -> 分类规则，最高优先级）
/// 2. 内置中文消费关键词词典 + 账单原分类提示
/// 3. 同类型兜底分类（优先「其他」）
class CategoryClassifier {
  /// 支出类内置关键词字典（按场景覆盖高校日常与常见消费）
  static const Map<String, List<String>> builtinExpenseKeywords = {
    '零食饮品': [
      '瑞幸',
      '星巴克',
      '蜜雪冰城',
      '霸王茶姬',
      '喜茶',
      '奈雪',
      '古茗',
      '茶百道',
      '一点点',
      '沪上阿姨',
      '库迪',
      '幸运咖',
      '奶茶',
      '咖啡',
      '果茶',
      '甜品',
      '蛋糕',
      '面包',
      '零食',
      '良品铺子',
      '三只松鼠',
      '来伊份',
      '绝味',
      '周黑鸭',
      '冰淇淋',
    ],
    '餐饮': [
      '食堂',
      '餐厅',
      '饭堂',
      '外卖',
      '美团',
      '饿了么',
      '麻辣烫',
      '米线',
      '拉面',
      '牛肉面',
      '拌饭',
      '盖浇饭',
      '炒饭',
      '饺子',
      '包子',
      '早餐',
      '午餐',
      '晚餐',
      '烧烤',
      '火锅',
      '海底捞',
      '肯德基',
      '麦当劳',
      '汉堡王',
      '华莱士',
      '塔斯汀',
      '沙县',
      '黄焖鸡',
      '快餐',
      '小吃',
      '餐饮',
      '美食',
      '食堂窗口',
    ],
    '交通出行': [
      '地铁',
      '公交',
      '轨道交通',
      '滴滴',
      '高德打车',
      '花小猪',
      '曹操出行',
      'T3出行',
      '网约车',
      '出租车',
      '哈啰',
      '青桔',
      '美团单车',
      '共享单车',
      '12306',
      '铁路',
      '高铁',
      '火车票',
      '航空',
      '机票',
      '携程',
      '去哪儿',
      '飞猪',
      '加油',
      '停车',
      '高速',
    ],
    '学习资料': [
      '打印',
      '复印',
      '文具',
      '书店',
      '新华书店',
      '当当',
      '教材',
      '图书',
      '考研',
      '四六级',
      '报名费',
      '考试',
      '教务',
      '知网',
      '课程',
      '慕课',
      '学堂',
      '网课',
      '题库',
      '学习',
    ],
    '水电宿舍': [
      '电费',
      '水费',
      '网费',
      '宽带',
      '校园网',
      '联通',
      '移动',
      '电信',
      '话费',
      '充值中心',
      '宿舍',
      '宿管',
      '洗衣机',
      '海尔洗衣',
      '热水',
      '直饮水',
      '房租',
      '物业',
    ],
    '医疗健康': [
      '医院',
      '校医院',
      '诊所',
      '药房',
      '大药房',
      '老百姓大药房',
      '益丰',
      '漱玉平民',
      '药店',
      '体检',
      '挂号',
      '牙科',
      '口腔',
      '眼科',
      '医疗',
      '医保',
    ],
    '娱乐社交': [
      '电影',
      '影城',
      '影院',
      '猫眼',
      '淘票票',
      'Steam',
      '腾讯游戏',
      '网易游戏',
      '米哈游',
      '原神',
      '王者',
      'B站',
      '哔哩哔哩',
      '爱奇艺',
      '优酷',
      '腾讯视频',
      '网易云音乐',
      'QQ音乐',
      'KTV',
      '台球',
      '网吧',
      '密室',
      '剧本杀',
      '游乐',
      '聚餐',
      '礼物',
    ],
    '购物日用': [
      '淘宝',
      '天猫',
      '京东',
      '拼多多',
      '唯品会',
      '得物',
      '闲鱼',
      '超市',
      '便利店',
      '罗森',
      '全家',
      '7-11',
      '711',
      '美宜佳',
      '屈臣氏',
      '名创优品',
      '小卖部',
      '百货',
      '日用',
      '快递',
      '菜鸟',
      '丰巢',
      '理发',
      '美发',
      '服饰',
      '鞋服',
    ],
  };

  /// 收入类内置关键词字典
  static const Map<String, List<String>> builtinIncomeKeywords = {
    '生活费': ['生活费', '爸', '妈', '家里', '家用', '月费'],
    '兼职/奖学金': ['奖学金', '助学金', '工资', '兼职', '实习', '劳务', '稿费', '补贴', '补助'],
    '退款返现': ['退款', '退货', '返现', '赔付', '理赔', '退票', '差价', '立减'],
    '红包转账': ['红包', '转账', '群收款', '收款', 'AA'],
  };

  /// 微信/支付宝官方账单自带的“交易分类”提示映射
  static const Map<String, String> billCategoryHints = {
    '餐饮美食': '餐饮',
    '食品酒饮': '零食饮品',
    '交通出行': '交通出行',
    '日用百货': '购物日用',
    '服饰装扮': '购物日用',
    '数码电器': '购物日用',
    '家居家装': '购物日用',
    '生活服务': '购物日用',
    '文化休闲': '娱乐社交',
    '运动户外': '娱乐社交',
    '教育培训': '学习资料',
    '充值缴费': '水电宿舍',
    '住房物业': '水电宿舍',
    '医疗健康': '医疗健康',
    '退款': '退款返现',
    '转账红包': '红包转账',
  };

  /// 根据收款方、备注、账单原分类与私人记忆本，推断最佳归属分类
  static ClassificationResult classify({
    required TransactionType type,
    required String payee,
    String note = '',
    String billCategoryHint = '',
    required List<LedgerCategory> categories,
    required List<PayeeRule> personalRules,
  }) {
    final sameTypeCats = categories.where((c) => c.type == type).toList();
    if (sameTypeCats.isEmpty) {
      throw StateError('缺少 ${type.label} 类型的可用分类');
    }

    final catById = {for (final c in sameTypeCats) c.id!: c};
    final catByName = {for (final c in sameTypeCats) c.name: c};
    final normalizedPayee = payee.trim().toLowerCase();
    final combinedText = '${payee.trim()} ${note.trim()}'.toLowerCase();

    // 第一层：私人记忆本（精确匹配优先 -> 长关键词包含匹配优先）
    if (normalizedPayee.isNotEmpty && personalRules.isNotEmpty) {
      // 1a. 精确命中收款方
      for (final rule in personalRules) {
        final targetCat = catById[rule.categoryId];
        if (targetCat == null) continue;
        if (rule.payeeKeyword.trim().toLowerCase() == normalizedPayee) {
          return ClassificationResult(
            category: targetCat,
            source: ClassificationSource.personalMemory,
            matchedKeyword: rule.payeeKeyword,
            suggestedNote:
                rule.defaultNote.isNotEmpty ? rule.defaultNote : null,
          );
        }
      }

      // 1b. 关键词包含命中（按关键词长度降序，更具体的词优先）
      final sortedRules = List<PayeeRule>.from(personalRules)
        ..sort((a, b) => b.payeeKeyword.length.compareTo(a.payeeKeyword.length));
      for (final rule in sortedRules) {
        final targetCat = catById[rule.categoryId];
        final kw = rule.payeeKeyword.trim().toLowerCase();
        if (targetCat == null || kw.isEmpty) continue;
        if (normalizedPayee.contains(kw) || combinedText.contains(kw)) {
          return ClassificationResult(
            category: targetCat,
            source: ClassificationSource.personalMemory,
            matchedKeyword: rule.payeeKeyword,
            suggestedNote:
                rule.defaultNote.isNotEmpty ? rule.defaultNote : null,
          );
        }
      }
    }

    // 第二层 A：内置关键词词典匹配
    final dict = type == TransactionType.expense
        ? builtinExpenseKeywords
        : builtinIncomeKeywords;

    if (combinedText.trim().isNotEmpty) {
      for (final entry in dict.entries) {
        final targetCat = catByName[entry.key];
        if (targetCat == null) continue;
        for (final kw in entry.value) {
          if (combinedText.contains(kw.toLowerCase())) {
            return ClassificationResult(
              category: targetCat,
              source: ClassificationSource.builtinKeyword,
              matchedKeyword: kw,
            );
          }
        }
      }
    }

    // 第二层 B：账单自带的“交易分类”字段辅助提示
    final trimmedHint = billCategoryHint.trim();
    if (trimmedHint.isNotEmpty) {
      final mappedName = billCategoryHints[trimmedHint] ?? trimmedHint;
      final hintCat = catByName[mappedName];
      if (hintCat != null) {
        return ClassificationResult(
          category: hintCat,
          source: ClassificationSource.billHint,
          matchedKeyword: trimmedHint,
        );
      }
    }

    // 第三层：兜底归入「其他」或该类型最后一个分类
    final fallback = sameTypeCats.firstWhere(
      (c) => c.name == '其他',
      orElse: () => sameTypeCats.last,
    );
    return ClassificationResult(
      category: fallback,
      source: ClassificationSource.fallback,
    );
  }
}
