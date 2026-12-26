import 'dart:convert';

import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';

/// 用户看到的预览和最终写入共用同一份校验结果，不再读取源文件。
final class ValidatedBackup {
  ValidatedBackup._(
    this._categories,
    this._accounts,
    this._budgets,
    this._transactions,
    this._rules,
    this.includesRules,
  );

  static const appTag = 'sifang_ledger';
  static const schemaVersion = 1;

  final List<LedgerCategory> _categories;
  final List<LedgerAccount> _accounts;
  final List<LedgerBudget> _budgets;
  final List<LedgerTransaction> _transactions;
  final List<PayeeRule> _rules;
  final bool includesRules;

  int get categoryCount => _categories.length;
  int get accountCount => _accounts.length;
  int get budgetCount => _budgets.length;
  int get transactionCount => _transactions.length;
  int get ruleCount => _rules.length;
  int get balanceCents {
    var total = 0;
    for (final a in _accounts) {
      total += a.initialBalanceCents;
    }
    for (final tx in _transactions) {
      total += tx.type == TransactionType.income
          ? tx.amountCents
          : -tx.amountCents;
    }
    return total;
  }

  factory ValidatedBackup.parse(String text) {
    final Object? decoded;
    try {
      decoded = jsonDecode(
        text.startsWith('\uFEFF') ? text.substring(1) : text,
      );
    } on FormatException {
      throw const FormatException('文件不是有效的 JSON 格式');
    }
    if (decoded is! Map<String, dynamic> || decoded['app'] != appTag) {
      throw const FormatException('该文件不是「私房记账」导出的备份文件');
    }
    final data = decoded;
    final version = data['schemaVersion'];
    if (version is! int || version != schemaVersion) {
      throw const FormatException('不支持的备份文件版本');
    }

    List<T> rows<T>(
      String key,
      String label,
      T Function(Map<String, Object?>) parseRow,
    ) {
      final items = data[key];
      if (items is! List) throw FormatException('备份中的$label表缺失或损坏');
      final ids = <int>{};
      final result = <T>[];
      for (final (index, row) in items.indexed) {
        final location = '$label第${index + 1}条';
        if (row is! Map<String, Object?>) {
          throw FormatException('$location 格式错误');
        }
        final id = row['id'];
        if (id is! int || id <= 0 || !ids.add(id)) {
          throw FormatException('$location 编号无效或重复');
        }
        try {
          result.add(parseRow(row));
        } on FormatException catch (e) {
          throw FormatException('$location ${e.message}');
        } on TypeError {
          throw FormatException('$location 缺少字段或字段类型错误');
        } on ArgumentError {
          throw FormatException('$location 时间超出范围');
        }
      }
      return result;
    }

    // 模型允许缺省值，备份不能把未知收支方向、来源或期初余额静默改写。
    void checkType(Map<String, Object?> row) {
      if (!TransactionType.values.any((t) => t.code == row['type'])) {
        throw const FormatException('收支类型无效');
      }
    }

    void checkName(Map<String, Object?> row) {
      final name = row['name'];
      final flag = row['is_default'];
      if (row['sort_order'] is! int) {
        throw const FormatException('排序编号无效');
      }
      if (name is! String ||
          name.trim().isEmpty ||
          flag is! int ||
          (flag != 0 && flag != 1)) {
        throw const FormatException('名称或默认标记无效');
      }
    }

    final categories = rows('categories', '分类', (row) {
      checkName(row);
      checkType(row);
      return LedgerCategory.fromMap(row);
    });
    final accounts = rows('accounts', '账户', (row) {
      checkName(row);
      if (row['initial_balance_cents'] is! int) {
        throw const FormatException('期初余额无效');
      }
      return LedgerAccount.fromMap(row);
    });
    if (categories.isEmpty || accounts.isEmpty) {
      throw const FormatException('备份文件中的分类或账户为空');
    }
    final types = {for (final c in categories) c.id!: c.type};
    final accountIds = accounts.map((a) => a.id!).toSet();
    final externalIds = <String>{};
    final transactions = rows('transactions', '流水', (row) {
      checkType(row);
      if (!TransactionSource.values.any((s) => s.code == row['source'])) {
        throw const FormatException('来源无效');
      }
      if (!row.containsKey('external_id') ||
          row['payee'] is! String ||
          row['note'] is! String ||
          row['created_at'] is! int ||
          row['updated_at'] is! int) {
        throw const FormatException('单号、商家、备注或时间字段不完整');
      }
      final tx = LedgerTransaction.fromMap(row);
      if (tx.amountCents <= 0) throw const FormatException('金额必须为正整数分');
      if (types[tx.categoryId] != tx.type ||
          !accountIds.contains(tx.accountId)) {
        throw const FormatException('账户、分类或收支方向不匹配');
      }
      final key = tx.externalId;
      if (key != null && !externalIds.add(key)) {
        throw const FormatException('外部单号重复');
      }
      return tx;
    });

    final month = RegExp(r'^\d{4}-(0[1-9]|1[0-2])$');
    final budgetKeys = <(String, int)>{};
    final budgets = rows('budgets', '预算', (row) {
      DateTime.fromMillisecondsSinceEpoch(row['updated_at'] as int);
      final b = LedgerBudget.fromMap(row);
      if (!month.hasMatch(b.yearMonth) || b.amountCents <= 0) {
        throw const FormatException('月份或金额无效');
      }
      if (!b.isTotalBudget && types[b.categoryId] != TransactionType.expense) {
        throw const FormatException('支出分类不存在');
      }
      if (!budgetKeys.add((b.yearMonth, b.categoryId))) {
        throw const FormatException('同月预算重复');
      }
      return b;
    });

    // v0.1.0 也用第 1 版格式，但尚未导出私人规则。显式 null 不属于这种情况。
    final includesRules = data.containsKey('payeeRules');
    final keywords = <String>{};
    final rules = includesRules
        ? rows('payeeRules', '私人规则', (row) {
            if (row['default_note'] is! String || row['created_at'] is! int) {
              throw const FormatException('备注或创建时间不完整');
            }
            final rule = PayeeRule.fromMap(row);
            final keyword = rule.payeeKeyword.trim();
            if (!types.containsKey(rule.categoryId)) {
              throw const FormatException('引用的分类不存在');
            }
            if (keyword.isEmpty || !keywords.add(keyword)) {
              throw const FormatException('关键词为空或重复');
            }
            return rule;
          })
        : const <PayeeRule>[];
    return ValidatedBackup._(
      categories,
      accounts,
      budgets,
      transactions,
      rules,
      includesRules,
    );
  }

  Future<bool> restoreInto(
    ILedgerRepository repo, {
    LedgerRestorePoint? preview,
  }) async {
    if (preview != null) {
      return preview.replaceIfCurrent(
        repo,
        categories: _categories,
        accounts: _accounts,
        budgets: _budgets,
        transactions: _transactions,
        payeeRules: _rules,
      );
    }
    await repo.replaceAllData(
      categories: _categories,
      accounts: _accounts,
      budgets: _budgets,
      transactions: _transactions,
      payeeRules: _rules,
    );
    return true;
  }
}
