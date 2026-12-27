import 'package:flutter_test/flutter_test.dart';
import 'package:sifang_ledger/data/app_database.dart';
import 'package:sifang_ledger/data/ledger_repository.dart';
import 'package:sifang_ledger/models/ledger_models.dart';
import 'package:sifang_ledger/services/bill_import_service.dart';
import 'package:sqflite_common_ffi/sqflite_ffi.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  sqfliteFfiInit();

  test('期初余额允许留空和零，校验千分位、小数位及整数分的上限', () {
    const cases = <String, int?>{
      '': 0,
      '  ': 0,
      '0': 0,
      '0.0': 0,
      '0.00': 0,
      '12.34': 1234,
      '1,000.5': 100050,
      ' 1,200.5 ': 120050,
      '-1': null,
      '-0': null,
      '12.345': null,
      'abc': null,
      '12,34': null,
      '92233720368547758.07': 9223372036854775807,
      '92233720368547758.08': null,
      '184467440737095516.17': null,
    };
    cases.forEach((raw, cents) {
      expect(MoneyFormat.parseNonNegativeYuanToCents(raw), cents, reason: raw);
    });
    expect(MoneyFormat.parsePositiveYuanToCents(''), isNull);
    expect(MoneyFormat.parsePositiveYuanToCents('0.00'), isNull);
  });

  for (final sqlite in [true, false]) {
    group(sqlite ? 'SQLite' : '内存', () {
      late ILedgerRepository repo;

      setUp(() {
        if (sqlite) {
          final db = AppDatabase(
            factory: databaseFactoryFfiNoIsolate,
            customPath: inMemoryDatabasePath,
          );
          addTearDown(db.close);
          repo = LedgerRepository(db);
        } else {
          repo = InMemoryLedgerRepository();
        }
      });

      Future<void> addExpense(int accountId, int categoryId) async {
        await repo.addTransaction(
          LedgerTransaction(
            type: TransactionType.expense,
            amountCents: 500,
            categoryId: categoryId,
            accountId: accountId,
            occurredAt: DateTime(2026, 12, 1),
          ),
        );
      }

      test('账户预览按排序和编号选接收账户，只迁移流水，不转入期初余额', () async {
        final accounts = await repo.getAccounts();
        final target = accounts[1].copyWith(initialBalanceCents: 2300);
        final fallback = accounts[2].copyWith(sortOrder: -1);
        await repo.updateAccount(target);
        await repo.updateAccount(fallback);
        await repo.updateAccount(accounts[3].copyWith(sortOrder: -1));
        await addExpense(target.id!, 1);
        await addExpense(target.id!, 2);
        await addExpense(accounts.first.id!, 1);

        expect(await repo.previewDeleteAccount(-1), isNull);
        final impact = (await repo.previewDeleteAccount(target.id!))!;
        expect(impact.account.id, target.id);
        expect(impact.fallbackAccount.id, fallback.id);
        expect(impact.migratedTransactionCount, 2);
        expect(impact.lostInitialBalanceCents, 2300);
        expect((await repo.getAccounts()).length, accounts.length);

        await repo.deleteAccount(target.id!);
        final remaining = await repo.getAccounts();
        expect(remaining.map((a) => a.id), isNot(contains(target.id)));
        expect(
          remaining.first.initialBalanceCents,
          fallback.initialBalanceCents,
        );
        final rows = await repo.queryTransactions();
        expect(
          rows.map((r) => r.account.id),
          unorderedEquals([fallback.id, fallback.id, accounts.first.id]),
        );
        for (final account in remaining.skip(1)) {
          await repo.deleteAccount(account.id!);
        }
        expect(await repo.previewDeleteAccount(fallback.id!), isNull);
      });

      test('分类优先迁往其他，改名后按同类排序迁移，只删除关联预算和规则', () async {
        final expenses = await repo.getCategories(
          type: TransactionType.expense,
        );
        final target = expenses.first;
        final id = target.id!;
        final other = expenses.singleWhere((c) => c.name == '其他');
        final fallback = expenses[2].copyWith(sortOrder: 120);
        await repo.updateCategory(fallback);
        await repo.updateCategory(expenses[3].copyWith(sortOrder: 120));
        expect(await repo.previewDeleteCategory(-1), isNull);
        final before = (await repo.previewDeleteCategory(id))!;
        expect(before.fallbackCategory.id, other.id);
        await repo.updateCategory(other.copyWith(name: '杂项'));

        await addExpense(1, id);
        await addExpense(2, id);
        await addExpense(1, expenses[1].id!);
        for (final (month, category) in [
          (1, id),
          (2, id),
          (1, 0),
          (1, fallback.id!),
        ]) {
          await repo.setBudget(
            year: 2026,
            month: month,
            categoryId: category,
            amountCents: 10000,
          );
        }
        await repo.upsertPayeeRule(
          PayeeRule(payeeKeyword: '食堂', categoryId: id),
        );
        await repo.upsertPayeeRule(
          PayeeRule(payeeKeyword: '书店', categoryId: fallback.id!),
        );

        final impact = (await repo.previewDeleteCategory(id))!;
        expect(impact.category.id, id);
        expect(impact.fallbackCategory.id, fallback.id);
        expect(impact.migratedTransactionCount, 2);
        expect(impact.deletedBudgetCount, 2);
        expect(impact.deletedRuleCount, 1);
        expect(await repo.getAllBudgets(), hasLength(4));
        expect(await repo.getPayeeRules(), hasLength(2));

        await repo.deleteCategory(id);
        final rows = await repo.queryTransactions();
        expect(
          rows.map((r) => r.category.id),
          unorderedEquals([fallback.id, fallback.id, expenses[1].id]),
        );
        expect(
          (await repo.getAllBudgets()).map((b) => b.categoryId),
          unorderedEquals([0, fallback.id]),
        );
        expect((await repo.getPayeeRules()).single.payeeKeyword, '书店');
        final remaining = await repo.getCategories(
          type: TransactionType.expense,
        );
        expect(remaining.map((c) => c.id), isNot(contains(id)));
        for (final category in remaining.where((c) => c.id != fallback.id)) {
          await repo.deleteCategory(category.id!);
        }
        expect(await repo.previewDeleteCategory(fallback.id!), isNull);
      });

      test('同名规则记分类时保留备注，主动编辑仍可清空', () async {
        const original = PayeeRule(
          payeeKeyword: '食堂',
          categoryId: 1,
          defaultNote: '保留备注',
        );
        final id = await repo.upsertPayeeRule(original);
        await repo.upsertPayeeRule(
          const PayeeRule(
            payeeKeyword: ' 食堂 ',
            categoryId: 2,
            defaultNote: ' ',
          ),
          preserveExistingDefaultNote: true,
        );
        final saved = (await repo.getPayeeRules()).single;
        expect(saved.id, id);
        expect(saved.categoryId, 2);
        expect(saved.defaultNote, '保留备注');
        await repo.upsertPayeeRule(saved.copyWith(defaultNote: ''));
        expect((await repo.getPayeeRules()).single.defaultNote, isEmpty);
      });

      test('导入时勾选记住只改分类，保留私人规则备注', () async {
        await repo.upsertPayeeRule(
          const PayeeRule(payeeKeyword: '食堂', categoryId: 1, defaultNote: '午餐'),
        );
        final result = await BillImportService.commitImport(
          repository: repo,
          candidates: [
            BillImportCandidate(
              platform: BillPlatform.alipay,
              type: TransactionType.expense,
              amountCents: 1550,
              occurredAt: DateTime(2026, 12, 1),
              payee: '食堂',
              note: '',
              billCategoryHint: '',
              externalId: 'alipay:01',
              selectedCategoryId: 2,
              selectedAccountId: 1,
              classificationSource: ClassificationSource.personalMemory,
              duplicateStatus: ImportDuplicateStatus.none,
              rememberRule: true,
            ),
          ],
        );
        expect(result.savedRuleCount, 1);
        final rule = (await repo.getPayeeRules()).single;
        expect(rule.categoryId, 2);
        expect(rule.defaultNote, '午餐');
      });

      test('规则改名沿用原编号，撞词时合并且不残留旧词', () async {
        const original = PayeeRule(payeeKeyword: '旧店', categoryId: 1);
        final id = await repo.upsertPayeeRule(original);
        final renamed = original.copyWith(id: id, payeeKeyword: ' 新店 ');
        expect(await repo.upsertPayeeRule(renamed), id);
        expect((await repo.getPayeeRules()).single.payeeKeyword, '新店');

        await repo.upsertPayeeRule(
          const PayeeRule(payeeKeyword: '分店', categoryId: 2),
        );
        final time = DateTime(2026, 12, 1);
        final merged = renamed.copyWith(
          payeeKeyword: '分店',
          defaultNote: '午餐',
          createdAt: time,
        );
        expect(await repo.upsertPayeeRule(merged), id);
        final unrelatedId = await repo.upsertPayeeRule(
          PayeeRule(payeeKeyword: '书店', categoryId: 2, createdAt: time),
        );
        final rules = await repo.getPayeeRules();
        expect(rules.map((r) => r.id), [unrelatedId, id]);
        expect(rules.first.payeeKeyword, '书店');
        final rule = rules.last;
        expect(rule.id, id);
        expect(rule.payeeKeyword, '分店');
        expect(rule.categoryId, 1);
        expect(rule.defaultNote, '午餐');
      });

      test('跨收支方向记住同名规则时不继承反方向备注', () async {
        final expenseCat =
            (await repo.getCategories(type: TransactionType.expense)).first;
        final incomeCat =
            (await repo.getCategories(type: TransactionType.income)).first;
        await repo.upsertPayeeRule(
          PayeeRule(
            payeeKeyword: '王阿姨',
            categoryId: expenseCat.id!,
            defaultNote: '早餐',
          ),
        );
        await repo.upsertPayeeRule(
          PayeeRule(payeeKeyword: '王阿姨', categoryId: incomeCat.id!),
          preserveExistingDefaultNote: true,
        );
        final saved = (await repo.getPayeeRules()).single;
        expect(saved.categoryId, incomeCat.id);
        expect(saved.defaultNote, isEmpty);
      });

      test('删除确认期间若账本新增流水或规则，旧预览被拒绝不误删', () async {
        final accounts = await repo.getAccounts();
        final targetAcc = accounts[1];
        final accImpact = (await repo.previewDeleteAccount(targetAcc.id!))!;
        await addExpense(targetAcc.id!, 1);
        expect(await repo.deleteAccountIfMatches(accImpact), isFalse);
        expect(
          (await repo.getAccounts()).any((a) => a.id == targetAcc.id),
          isTrue,
        );
        final refreshedAccImpact =
            (await repo.previewDeleteAccount(targetAcc.id!))!;
        expect(refreshedAccImpact.migratedTransactionCount, 1);
        expect(await repo.deleteAccountIfMatches(refreshedAccImpact), isTrue);

        final expenses = await repo.getCategories(
          type: TransactionType.expense,
        );
        final targetCat = expenses.first;
        final catImpact = (await repo.previewDeleteCategory(targetCat.id!))!;
        await repo.upsertPayeeRule(
          PayeeRule(payeeKeyword: '新增规则', categoryId: targetCat.id!),
        );
        expect(await repo.deleteCategoryIfMatches(catImpact), isFalse);
        expect(
          (await repo.getCategories(type: TransactionType.expense))
              .any((c) => c.id == targetCat.id),
          isTrue,
        );
        expect(await repo.getPayeeRules(), hasLength(1));
      });
    });
  }
}
