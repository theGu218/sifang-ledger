import 'package:flutter/foundation.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/category_classifier.dart';

/// 全局记账状态控制器：统一管理月份切换、筛选条件与数据刷新
class LedgerController extends ChangeNotifier {
  LedgerController(this.repository, {DateTime? initialMonth}) {
    final now = initialMonth ?? DateTime.now();
    _selectedYear = now.year;
    _selectedMonth = now.month;
  }

  final ILedgerRepository repository;

  late int _selectedYear;
  late int _selectedMonth;

  bool _loading = true;
  String _searchKeyword = '';
  TransactionType? _filterType;
  int? _filterCategoryId;
  int? _filterAccountId;

  List<LedgerCategory> _expenseCategories = const [];
  List<LedgerCategory> _incomeCategories = const [];
  List<LedgerAccount> _accounts = const [];
  List<AccountOverview> _accountOverviews = const [];
  List<TransactionDetail> _transactions = const [];
  List<String> _frequentPayees = const [];
  List<PayeeRule> _payeeRules = const [];
  MonthlySummary? _monthlySummary;

  int get selectedYear => _selectedYear;
  int get selectedMonth => _selectedMonth;
  bool get loading => _loading;
  String get searchKeyword => _searchKeyword;
  TransactionType? get filterType => _filterType;
  int? get filterCategoryId => _filterCategoryId;
  int? get filterAccountId => _filterAccountId;

  bool get hasActiveFilters =>
      _searchKeyword.trim().isNotEmpty ||
      _filterType != null ||
      _filterCategoryId != null ||
      _filterAccountId != null;

  List<LedgerCategory> get expenseCategories => _expenseCategories;
  List<LedgerCategory> get incomeCategories => _incomeCategories;
  List<LedgerCategory> get allCategories => [
        ..._expenseCategories,
        ..._incomeCategories,
      ];
  List<LedgerAccount> get accounts => _accounts;
  List<AccountOverview> get accountOverviews => _accountOverviews;
  List<TransactionDetail> get transactions => _transactions;
  List<String> get frequentPayees => _frequentPayees;
  List<PayeeRule> get payeeRules => _payeeRules;
  MonthlySummary? get monthlySummary => _monthlySummary;

  /// 重新拉取当前月份的全部数据
  Future<void> refresh() async {
    _loading = true;
    notifyListeners();

    final results = await Future.wait([
      repository.getCategories(type: TransactionType.expense),
      repository.getCategories(type: TransactionType.income),
      repository.getAccounts(),
      repository.getAccountOverviews(),
      repository.queryTransactions(
        TransactionFilter(
          year: _selectedYear,
          month: _selectedMonth,
          type: _filterType,
          categoryId: _filterCategoryId,
          accountId: _filterAccountId,
          keyword: _searchKeyword.trim().isEmpty ? null : _searchKeyword.trim(),
        ),
      ),
      repository.getMonthlySummary(_selectedYear, _selectedMonth),
      repository.getFrequentPayees(),
      repository.getPayeeRules(),
    ]);

    _expenseCategories = results[0] as List<LedgerCategory>;
    _incomeCategories = results[1] as List<LedgerCategory>;
    _accounts = results[2] as List<LedgerAccount>;
    _accountOverviews = results[3] as List<AccountOverview>;
    _transactions = results[4] as List<TransactionDetail>;
    _monthlySummary = results[5] as MonthlySummary;
    _frequentPayees = results[6] as List<String>;
    _payeeRules = results[7] as List<PayeeRule>;
    _loading = false;
    notifyListeners();
  }

  Future<void> shiftMonth(int deltaMonths) async {
    final next = DateTime(_selectedYear, _selectedMonth + deltaMonths, 1);
    _selectedYear = next.year;
    _selectedMonth = next.month;
    await refresh();
  }

  Future<void> jumpToCurrentMonth() async {
    final now = DateTime.now();
    _selectedYear = now.year;
    _selectedMonth = now.month;
    await refresh();
  }

  Future<void> setSearchKeyword(String keyword) async {
    _searchKeyword = keyword;
    await refresh();
  }

  Future<void> setFilters({
    TransactionType? type,
    int? categoryId,
    int? accountId,
    bool clearType = false,
    bool clearCategory = false,
    bool clearAccount = false,
  }) async {
    if (clearType) {
      _filterType = null;
    } else if (type != null) {
      _filterType = type;
    }
    if (clearCategory) {
      _filterCategoryId = null;
    } else if (categoryId != null) {
      _filterCategoryId = categoryId;
    }
    if (clearAccount) {
      _filterAccountId = null;
    } else if (accountId != null) {
      _filterAccountId = accountId;
    }
    await refresh();
  }

  Future<void> clearAllFilters() async {
    _searchKeyword = '';
    _filterType = null;
    _filterCategoryId = null;
    _filterAccountId = null;
    await refresh();
  }

  Future<void> addTransaction(LedgerTransaction tx) async {
    await repository.addTransaction(tx);
    // 如果记账时间落在其他月份，切过去方便用户立刻看到刚记的账
    _selectedYear = tx.occurredAt.year;
    _selectedMonth = tx.occurredAt.month;
    await refresh();
  }

  Future<void> updateTransaction(LedgerTransaction tx) async {
    await repository.updateTransaction(tx);
    await refresh();
  }

  Future<void> deleteTransaction(int id) async {
    await repository.deleteTransaction(id);
    await refresh();
  }

  Future<void> setBudget({
    int categoryId = 0,
    required int amountCents,
  }) async {
    await repository.setBudget(
      year: _selectedYear,
      month: _selectedMonth,
      categoryId: categoryId,
      amountCents: amountCents,
    );
    await refresh();
  }

  Future<void> addCategory(LedgerCategory category) async {
    await repository.addCategory(category);
    await refresh();
  }

  Future<void> updateCategory(LedgerCategory category) async {
    await repository.updateCategory(category);
    await refresh();
  }

  Future<void> deleteCategory(int id) async {
    await repository.deleteCategory(id);
    if (_filterCategoryId == id) _filterCategoryId = null;
    await refresh();
  }

  Future<void> addAccount(LedgerAccount account) async {
    await repository.addAccount(account);
    await refresh();
  }

  Future<void> updateAccount(LedgerAccount account) async {
    await repository.updateAccount(account);
    await refresh();
  }

  Future<void> deleteAccount(int id) async {
    await repository.deleteAccount(id);
    if (_filterAccountId == id) _filterAccountId = null;
    await refresh();
  }

  Future<void> upsertPayeeRule(PayeeRule rule) async {
    await repository.upsertPayeeRule(rule);
    await refresh();
  }

  Future<void> deletePayeeRule(int id) async {
    await repository.deletePayeeRule(id);
    await refresh();
  }

  /// 调用纯本地三层引擎，根据收款方与备注实时推荐分类
  ClassificationResult? classifyPayee({
    required TransactionType type,
    required String payee,
    String note = '',
  }) {
    if (allCategories.isEmpty) return null;
    final sameType =
        type == TransactionType.expense ? _expenseCategories : _incomeCategories;
    if (sameType.isEmpty) return null;
    return CategoryClassifier.classify(
      type: type,
      payee: payee,
      note: note,
      categories: allCategories,
      personalRules: _payeeRules,
    );
  }
}
