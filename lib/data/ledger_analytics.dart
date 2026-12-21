import 'package:sifang_ledger/models/ledger_models.dart';

/// 纯 Dart 月度归纳统计引擎（无平台依赖，供 SQLite 仓储与单元测试共用）
class LedgerAnalytics {
  /// 基于当月账单明细与当月预算，计算完整的“钱花哪儿了”月度汇总
  static MonthlySummary computeMonthlySummary({
    required int year,
    required int month,
    required List<TransactionDetail> details,
    required List<LedgerBudget> budgets,
    DateTime? nowOverride,
  }) {
    int? totalBudgetCents;
    final categoryBudgets = <int, int>{};
    for (final b in budgets) {
      if (b.isTotalBudget) {
        totalBudgetCents = b.amountCents;
      } else {
        categoryBudgets[b.categoryId] = b.amountCents;
      }
    }

    int totalExpenseCents = 0;
    int totalIncomeCents = 0;
    int expenseCount = 0;
    int incomeCount = 0;

    final catTotals = <int, int>{};
    final catCounts = <int, int>{};
    final catObjects = <int, LedgerCategory>{};

    final payeeTotals = <String, int>{};
    final payeeCounts = <String, int>{};
    final payeeCatFreq = <String, Map<String, int>>{};

    final daysInMonth = DateTime(year, month + 1, 0).day;
    final dailyMap = <int, int>{for (var d = 1; d <= daysInMonth; d++) d: 0};

    for (final detail in details) {
      final tx = detail.transaction;
      if (tx.occurredAt.year != year || tx.occurredAt.month != month) {
        continue;
      }

      if (tx.type == TransactionType.income) {
        totalIncomeCents += tx.amountCents;
        incomeCount++;
        continue;
      }

      totalExpenseCents += tx.amountCents;
      expenseCount++;

      // 按分类累加（花在什么上面）
      final catId = detail.category.id!;
      catObjects[catId] = detail.category;
      catTotals[catId] = (catTotals[catId] ?? 0) + tx.amountCents;
      catCounts[catId] = (catCounts[catId] ?? 0) + 1;

      // 按收款方累加（花给谁了）
      final rawPayee = tx.payee.trim();
      payeeTotals[rawPayee] = (payeeTotals[rawPayee] ?? 0) + tx.amountCents;
      payeeCounts[rawPayee] = (payeeCounts[rawPayee] ?? 0) + 1;
      final catCounter = payeeCatFreq.putIfAbsent(rawPayee, () => <String, int>{});
      catCounter[detail.category.name] =
          (catCounter[detail.category.name] ?? 0) + 1;

      // 按天累加
      final day = tx.occurredAt.day;
      dailyMap[day] = (dailyMap[day] ?? 0) + tx.amountCents;
    }

    // 计算日均支出分母
    final now = nowOverride ?? DateTime.now();
    int elapsedDays;
    if (year == now.year && month == now.month) {
      elapsedDays = now.day.clamp(1, daysInMonth);
    } else if (DateTime(year, month).isAfter(DateTime(now.year, now.month))) {
      elapsedDays = 1;
    } else {
      elapsedDays = daysInMonth;
    }
    final dailyAverageExpenseCents =
        totalExpenseCents == 0 ? 0 : (totalExpenseCents / elapsedDays).round();

    final categorySummaries = catTotals.entries.map((entry) {
      final catId = entry.key;
      final total = entry.value;
      return CategorySummary(
        category: catObjects[catId]!,
        totalCents: total,
        count: catCounts[catId] ?? 0,
        ratio: totalExpenseCents == 0 ? 0 : total / totalExpenseCents,
        budgetCents: categoryBudgets[catId],
      );
    }).toList()
      ..sort((a, b) => b.totalCents.compareTo(a.totalCents));

    final payeeSummaries = payeeTotals.entries.map((entry) {
      final rawPayee = entry.key;
      final total = entry.value;
      final freqMap = payeeCatFreq[rawPayee] ?? const <String, int>{};
      String topCategory = '其他';
      int maxFreq = -1;
      for (final f in freqMap.entries) {
        if (f.value > maxFreq) {
          maxFreq = f.value;
          topCategory = f.key;
        }
      }
      return PayeeSummary(
        payeeName: rawPayee.isEmpty ? '未填写收款方' : rawPayee,
        rawPayee: rawPayee,
        totalCents: total,
        count: payeeCounts[rawPayee] ?? 0,
        ratio: totalExpenseCents == 0 ? 0 : total / totalExpenseCents,
        topCategoryName: topCategory,
      );
    }).toList()
      ..sort((a, b) => b.totalCents.compareTo(a.totalCents));

    final dailyExpenses = [
      for (var d = 1; d <= daysInMonth; d++)
        DailyExpensePoint(day: d, expenseCents: dailyMap[d] ?? 0),
    ];

    return MonthlySummary(
      year: year,
      month: month,
      totalExpenseCents: totalExpenseCents,
      totalIncomeCents: totalIncomeCents,
      expenseCount: expenseCount,
      incomeCount: incomeCount,
      dailyAverageExpenseCents: dailyAverageExpenseCents,
      totalBudgetCents: totalBudgetCents,
      categorySummaries: categorySummaries,
      payeeSummaries: payeeSummaries,
      dailyExpenses: dailyExpenses,
    );
  }
}
