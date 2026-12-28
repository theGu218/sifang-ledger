package io.github.thegu218.sifang_ledger.storage

import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.ledger.LedgerQueryEngine
import java.io.File
import java.security.MessageDigest
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T10 使用临时目录中的 v1 实库，迁移、转正及纠错分别检查原件。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LegacyV1MigrationEngineTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val old get() = File(folder.root, "sifang_ledger.db")
    private val target get() = File(folder.root, LedgerV2Constants.DEFAULT_DB_FILE_NAME)
    private val ledger = "upgrade"

    private fun digest(file: File = old) = MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private fun legacy(wal: Boolean = false, fill: SQLiteDatabase.() -> Unit = {}) {
        SQLiteDatabase.openOrCreateDatabase(old, null).use { db ->
            if (wal) assertTrue(db.enableWriteAheadLogging())
            db.setForeignKeyConstraintsEnabled(true)
            schema(db)
            db.execSQL("INSERT INTO categories VALUES (1,'购物','expense','bag',4294967295,1,1)")
            db.execSQL("INSERT INTO categories VALUES (2,'退款返现','income','refund',2,2,1)")
            db.execSQL("INSERT INTO accounts VALUES (1,'微信','chat',3,0,1,1)")
            db.execSQL("INSERT INTO accounts VALUES (2,'银行卡','bank',4,0,2,1)")
            db.fill()
        }
    }

    private fun time(day: String): Long = GregorianCalendar(TimeZone.getTimeZone("Asia/Shanghai"), Locale.ROOT).run {
        clear()
        isLenient = false
        set(day.take(4).toInt(), day.substring(5, 7).toInt() - 1, day.takeLast(2).toInt(), 0, 0, 0)
        timeInMillis
    }

    private fun SQLiteDatabase.tx(
        id: Int, day: String, amount: Long, type: String = "expense",
        account: Int = if (type == "income") 2 else 1,
        category: Int = if (type == "income") 2 else 1,
        payee: String = "", external: String? = null,
    ) {
        val at = time(day)
        execSQL(
            "INSERT INTO transactions VALUES (?,?,?,?,?,?,?,?,'manual',?,?,?)",
            arrayOf<Any?>(id, type, amount, category, account, payee, "备注$id", at, external, at + 1, at + 2),
        )
    }

    private fun SQLiteDatabase.scalar(sql: String): String = rawQuery(sql, null).use {
        assertTrue(sql, it.moveToFirst())
        it.getString(0)
    }

    private fun LegacyV1MigrationEngine.verified(): MigrationVerificationReport =
        migrateAndVerifyToStaging(old, ledger, nowMs = time("2026-06-01")).also {
            assertTrue("${it.diagnostics} ${it.diffs}", it.passed)
            assertEquals(listOf("ok"), it.integrityCheckResult)
            assertTrue(it.foreignKeyCheckViolations.isEmpty())
            assertTrue(it.diffs.isEmpty())
            assertEquals(it.legacySummary, it.candidateSummary)
        }

    @Test
    fun fullCalendarHistoryAndSourceIdentitiesSurviveActivationAndReopen() {
        legacy {
            execSQL("INSERT INTO categories VALUES (3,'食堂','expense','food',5,8,0)")
            execSQL("INSERT INTO accounts VALUES (3,'饭卡','card',6,2000,3,0)")
            execSQL("UPDATE accounts SET initial_balance_cents = -10 WHERE id = 1")
            tx(1, "2025-12-31", 100, external = "wechat:000901")
            tx(2, "2026-01-01", 600, "income", external = "")
            tx(3, "2026-02-28", 400, account = 3, category = 3, payee = " 食堂 ", external = "alipay:fp:abc")
            tx(4, "2026-03-31", 10000, payee = "商场", external = "alipay:00002")
            tx(5, "2026-04-01", 3000, "income", payee = "旧退款")
            tx(6, "2026-05-01", 10010, payee = "提现", external = "other:007")
            tx(7, "2026-05-02", 10000, "income", external = "  ")
            tx(8, "2099-01-01", 81, payee = " ", external = "wechat:fp:abc")
            tx(9, "2099-01-01", 19)
            execSQL("INSERT INTO budgets VALUES (1,'2026-02',0,7000,1),(2,'2026-02',3,900,2),(3,'2026-06',1,50,3)")
            execSQL("INSERT INTO payee_rules VALUES (1,' 二食堂 ',3,'午饭',1),(2,'二食堂',2,'退饭钱',2)")
        }
        val hash = digest()
        val months = listOf("2025-12", "2026-01", "2026-02", "2026-03", "2026-04", "2026-05", "2099-01")
        val expected = listOf(
            listOf(-110L, -110L, -110L, -10110L, -10110L, -20120L, -20220L),
            listOf(0L, 600L, 600L, 600L, 3600L, 13600L, 13600L),
            listOf(2000L, 2000L, 1600L, 1600L, 1600L, 1600L, 1600L),
        )
        val state = LedgerV2Database(target).use { store ->
            val engine = LegacyV1MigrationEngine(store)
            val report = engine.verified()
            assertNull(store.getActiveLedgerState())
            assertEquals(LedgerStatus.STAGING, store.getLedgerMeta(ledger)?.status)
            assertEquals("v1_tx_9", report.idMapping.transactionIds[9L])
            val summary = requireNotNull(report.legacySummary)
            assertEquals(LegacyV1TableCounts(3, 3, 3, 2, 9), summary.tableCounts)
            assertEquals(listOf(-10L, 0L, 2000L), summary.accountBalances.map { it.initialBalanceCents })
            summary.accountBalances.forEachIndexed { index, account ->
                assertEquals(months.zip(expected[index]).toMap(), account.monthEndBalancesCents)
                assertEquals(expected[index].last(), account.finalBalanceCents)
            }
            val monthly = summary.monthlySummaries.associateBy { it.yearMonth }
            assertEquals((months + "2026-06").sorted(), monthly.keys.toList())
            assertEquals(
                LegacyMonthSummary("2026-02", 1, 400, 0, 0, mapOf("v1_cat_3" to 400L),
                    mapOf("食堂" to 400L), 7000, mapOf("v1_cat_3" to 900L)),
                monthly["2026-02"],
            )
            assertEquals(mapOf("v1_cat_1" to 50L), monthly.getValue("2026-06").categoryBudgetCents)
            assertEquals(mapOf("" to 100L), monthly.getValue("2099-01").payeeExpenseCents)
            assertEquals(3000L, monthly.getValue("2026-04").incomeCents)
            assertEquals(10010L, monthly.getValue("2026-05").expenseCents)
            assertEquals(setOf("expense|二食堂|v1_cat_3|午饭", "income|二食堂|v1_cat_2|退饭钱"), summary.ruleSignatures)
            val db = store.writableDatabase()
            assertEquals("income", db.scalar("SELECT kind FROM transactions WHERE id='v1_tx_5'"))
            assertEquals("expense", db.scalar("SELECT kind FROM transactions WHERE id='v1_tx_6'"))
            assertEquals("4294967295", db.scalar("SELECT color_value FROM categories WHERE id='v1_cat_1'"))
            assertEquals("9", db.scalar("SELECT COUNT(*) FROM transactions WHERE recorded_at=created_at " +
                "AND created_at=occurred_at+1 AND updated_at=occurred_at+2 AND status='posted'"))
            assertEquals("5", db.scalar("SELECT COUNT(*) FROM source_links"))
            assertEquals("2", db.scalar("SELECT COUNT(*) FROM source_links WHERE external_business_id=''"))
            assertEquals("wechat|000901|", db.scalar(
                "SELECT platform||'|'||external_business_id||'|'||platform_account_scope FROM source_links " +
                    "WHERE transaction_id='v1_tx_1'",
            ))
            assertEquals("other:007", db.scalar("SELECT external_business_id FROM source_links WHERE platform=''"))
            assertArrayEquals(hash, digest())
            engine.promoteVerifiedCandidate(report, 0L, 99L).activeLedgerState
        }
        assertEquals(ActiveLedgerState(ledger, 1L, 99L), state)
        LedgerV2Database(target).use { store ->
            assertEquals(state, store.getActiveLedgerState())
            assertEquals(LedgerStatus.ACTIVE, store.getLedgerMeta(ledger)?.status)
            val query = LedgerQueryEngine(store)
            months.forEachIndexed { index, month ->
                val day = query.queryMonthlySummary(month).data.endDate
                assertEquals(expected.map { it[index] }, query.queryAccountOverview(day).data.accounts.map { it.balanceCents })
            }
            assertEquals(listOf("ok"), store.runIntegrityCheck())
            assertTrue(store.runForeignKeyCheck().isEmpty())
        }
        assertArrayEquals(hash, digest())
    }

    @Test
    fun emptyHistoryHasNoSeedDuplicationAndSwitchRequiresGeneration() {
        legacy()
        LedgerV2Database(target).use { store ->
            val engine = LegacyV1MigrationEngine(store)
            val report = engine.verified()
            assertEquals(LegacyV1TableCounts(2, 2, 0, 0, 0), report.legacySummary?.tableCounts)
            assertThrows(LedgerValidationException::class.java) { engine.promoteVerifiedCandidate(report, 2) }
            assertNull(store.getActiveLedgerState())
            val state = engine.promoteVerifiedCandidate(report).activeLedgerState
            assertEquals(1L, state.switchGeneration)
            assertThrows(LedgerValidationException::class.java) { store.activateInitialStagingLedger(ledger) }
            assertFalse(engine.migrateAndVerifyToStaging(old, ledger).passed)
            val next = engine.migrateAndVerifyToStaging(old, "next")
            assertTrue(next.passed)
            assertThrows(LedgerValidationException::class.java) { engine.promoteVerifiedCandidate(next) }
            assertThrows(GenerationMismatchException::class.java) { engine.promoteVerifiedCandidate(next, 0) }
            assertEquals(state, store.getActiveLedgerState())
            assertEquals(2L, engine.promoteVerifiedCandidate(next, 1).activeLedgerState.switchGeneration)
            assertEquals(LedgerStatus.ARCHIVED, store.getLedgerMeta(ledger)?.status)
        }
    }

    @Test
    fun readsCommittedWalWhileWriterRemainsOpen() {
        legacy(wal = true) {
            val mainBefore = digest()
            tx(1, "2026-01-01", 1234)
            tx(2, "2026-01-31", 56, "income")
            val wal = File(old.path + "-wal")
            assertTrue(wal.length() > 32L)
            assertArrayEquals(mainBefore, digest())
            val walBefore = digest(wal)
            LedgerV2Database(target).use { store ->
                val report = LegacyV1MigrationEngine(store).verified()
                val month = requireNotNull(report.candidateSummary).monthlySummaries.single()
                assertEquals(1234L, month.expenseCents)
                assertEquals(56L, month.incomeCents)
            }
            assertArrayEquals(mainBefore, digest())
            assertArrayEquals(walBefore, digest(wal))
        }
    }

    private fun rejected(vararg fields: String): MigrationVerificationReport {
        val hash = digest()
        return LedgerV2Database(target).use { store ->
            val engine = LegacyV1MigrationEngine(store)
            val report = engine.migrateAndVerifyToStaging(old, ledger)
            assertFalse(report.passed)
            val errors = report.diagnostics.filter { it.severity == MigrationDiagnosticSeverity.ERROR }
            assertTrue(errors.isNotEmpty())
            fields.forEach { field -> assertTrue("$field: $errors", errors.any { it.fieldName == field }) }
            assertNull(store.getLedgerMeta(ledger))
            assertNull(store.getActiveLedgerState())
            assertThrows(LedgerValidationException::class.java) { engine.promoteVerifiedCandidate(report) }
            assertArrayEquals(hash, digest())
            report
        }
    }

    @Test
    fun unknownTypeIsNeverAnExpense() {
        legacy { tx(1, "2026-01-01", 1, type = "incomeX") }
        assertTrue(rejected("type").diagnostics.any { "incomeX" in it.message })
    }

    @Test
    fun detectsBothBrokenBudgetReferencesWithoutForeignKeys() {
        legacy { execSQL("INSERT INTO budgets VALUES (1,'2026-03',2,10,1),(2,'2026-03',999,100,1)") }
        assertEquals(listOf(1L, 2L), rejected("category_id").diagnostics.map { it.legacyRowId })
    }

    @Test
    fun normalizedCollisionIdentifiesEveryConflictingRule() {
        legacy { execSQL("INSERT INTO payee_rules VALUES (7,'二食堂',1,'',1),(9,'  二食堂  ',1,'',1)") }
        val errors = rejected("payee_keyword").diagnostics
        assertEquals(listOf(7L, 9L), errors.map { it.legacyRowId })
        assertTrue(errors.all { "7" in it.message && "9" in it.message })
    }

    @Test
    fun collectsAmountsMalformedMonthsAndInvalidReferences() {
        legacy {
            tx(1, "2026-02-01", 0)
            tx(2, "2026-02-01", -1)
            execSQL("UPDATE transactions SET amount_cents=0.1 WHERE id=2")
            execSQL("UPDATE transactions SET source='',category_id=2 WHERE id=1")
            execSQL("INSERT INTO budgets VALUES (1,'0000-01',0,-2,1),(2,'2026-13',0,3,1),(3,'2026-1',0,1,1)")
            execSQL("UPDATE accounts SET name=' ',is_default=2 WHERE id=1")
            setForeignKeyConstraintsEnabled(false)
            tx(3, "2026-02-01", -2, account = 42)
        }
        val report = rejected("amount_cents", "year_month", "source", "name", "is_default", "category_id", "account_id")
        assertEquals(3, report.diagnostics.count { it.fieldName == "year_month" })
        assertEquals(4, report.diagnostics.count { it.fieldName == "amount_cents" })
    }

    @Test
    fun missingFileAndMissingTablesPreserveOriginal() {
        LedgerV2Database(target).use { store ->
            assertFalse(LegacyV1MigrationEngine(store).migrateAndVerifyToStaging(old, ledger).passed)
            assertFalse(old.exists())
        }
        SQLiteDatabase.openOrCreateDatabase(old, null).use { it.execSQL("CREATE TABLE unrelated (id INTEGER)") }
        assertEquals(5, rejected("table").diagnostics.size)
    }

    @Test
    fun corruptFileIsNotDeletedByDefaultRecovery() {
        old.writeBytes(ByteArray(4096) { 42 })
        rejected()
    }

    @Test
    fun oneCentDifferenceRollsBackCandidateAndCannotBePromoted() {
        legacy { tx(1, "2026-03-31", 100) }
        LedgerV2Database(target).use { store ->
            val engine = LegacyV1MigrationEngine(store)
            val state = store.initializeActiveLedger("current")
            store.writableDatabase().execSQL(
                """
                CREATE TRIGGER change_one_cent AFTER INSERT ON account_entries
                BEGIN UPDATE account_entries SET delta_cents = NEW.delta_cents + 1 WHERE id = NEW.id; END
                """,
            )
            val report = engine.migrateAndVerifyToStaging(old, ledger)
            assertFalse(report.passed)
            assertTrue(report.diffs.any { it.scope == "account_balance" })
            assertTrue(report.diffs.any { it.key == "v1_entry_1.delta_cents" })
            assertNull(store.getLedgerMeta(ledger))
            assertThrows(LedgerValidationException::class.java) { engine.promoteVerifiedCandidate(report, 1) }
            assertEquals(state, store.getActiveLedgerState())
        }
    }

    @Test
    fun promotionRechecksCandidateAndRollsBackStaleReport() {
        legacy { tx(1, "2026-01-01", 50) }
        LedgerV2Database(target).use { store ->
            val engine = LegacyV1MigrationEngine(store)
            val report = engine.migrateAndVerifyToStaging(old, ledger, timezoneId = "UTC")
            assertTrue(report.passed)
            assertEquals("2025-12", report.legacySummary?.monthlySummaries?.single()?.yearMonth)
            store.writableDatabase().execSQL("UPDATE transactions SET amount_cents=51")
            assertThrows(LedgerValidationException::class.java) { engine.promoteVerifiedCandidate(report) }
            assertNull(store.getActiveLedgerState())
            assertEquals(LedgerStatus.STAGING, store.getLedgerMeta(ledger)?.status)
        }
    }

    private fun corrected(block: (LegacyV1MigrationEngine, LedgerQueryEngine, SQLiteDatabase) -> Unit) {
        val hash = digest()
        LedgerV2Database(target).use { store ->
            val engine = LegacyV1MigrationEngine(store)
            engine.promoteVerifiedCandidate(engine.verified())
            block(engine, LedgerQueryEngine(store), store.writableDatabase())
            assertTrue(store.runForeignKeyCheck().isEmpty())
            assertEquals(listOf("ok"), store.runIntegrityCheck())
        }
        assertArrayEquals(hash, digest())
    }

    @Test
    fun refundChangesOnlyOriginalConsumptionAndOrdinaryIncome() {
        legacy {
            tx(1, "2026-03-31", 10000)
            tx(2, "2026-04-02", 3000, "income")
            tx(3, "2026-05-01", 7001, "income")
        }
        corrected { engine, query, db ->
            val cmd = ConvertLegacyIncomeToRefundCommand("v1_tx_2", 1, "v1_tx_1", "refund")
            val ctx = OperationContext(ledger, 1, "refund", "r1")
            val before = query.queryAccountOverview("2026-04-30").data
            val may = query.queryMonthlySummary("2026-05").data
            assertThrows(VersionConflictException::class.java) {
                engine.previewConvertLegacyIncomeToRefund(cmd.copy(expectedLegacyIncomeVersion = 2))
            }
            val preview = engine.previewConvertLegacyIncomeToRefund(cmd)
            assertEquals(listOf(
                MonthlyNetDelta("2026-03", 10000, 7000, 0, 0),
                MonthlyNetDelta("2026-04", 0, 0, 3000, 0),
            ), preview.monthlyDeltas)
            assertEquals(0L, preview.totalBalanceChangeCents)
            val result = engine.applyConvertLegacyIncomeToRefund(ctx, cmd)
            assertEquals(preview, result.data.preview)
            assertTrue(engine.applyConvertLegacyIncomeToRefund(ctx, cmd).replayed)
            assertEquals(before, query.queryAccountOverview("2026-04-30").data)
            assertEquals(may, query.queryMonthlySummary("2026-05").data)
            assertEquals(7000L, query.queryMonthlySummary("2026-03").data.netExpenseCents)
            val april = query.queryMonthlySummary("2026-04").data
            assertEquals(0L, april.ordinaryIncomeCents)
            assertEquals(3000L, april.refundInflowTotalCents)
            assertEquals("v1_acc_2", april.refundInflows.single().accountId)
            assertEquals("2026-04-02", april.refundInflows.single().arrivalDate)
            assertEquals("v1_tx_1", april.refundInflows.single().originalTxId)
            assertEquals("voided", db.scalar("SELECT status FROM transactions WHERE id='v1_tx_2'"))
            assertThrows(LedgerValidationException::class.java) {
                engine.previewConvertLegacyIncomeToRefund(cmd.copy(legacyIncomeTxId = "v1_tx_3", newRefundTxId = null))
            }
        }
    }

    @Test
    fun transferReusesBothMovementsAndReplaysExactlyOnce() {
        legacy {
            tx(1, "2026-05-01", 10010)
            tx(2, "2026-05-02", 10000, "income")
        }
        corrected { engine, query, db ->
            val ctx = OperationContext(ledger, 1, "transfer", "t1")
            val cmd = ConvertLegacyExpensePairToTransferCommand("v1_tx_1", 1, "v1_tx_2", 1, "v1_acc_2", 10, "transfer")
            val before = query.queryAccountOverview("2026-05-31").data.accounts.map { it.balanceCents }
            assertThrows(VersionConflictException::class.java) {
                engine.previewConvertLegacyExpensePairToTransfer(cmd.copy(expectedIncomingVersion = 2))
            }
            for (bad in listOf(cmd.copy(feeCents = -1), cmd.copy(feeCents = 11), cmd.copy(toAccountId = "v1_acc_1"))) {
                assertThrows(LedgerValidationException::class.java) { engine.previewConvertLegacyExpensePairToTransfer(bad) }
            }
            val preview = engine.previewConvertLegacyExpensePairToTransfer(cmd)
            assertEquals(MonthlyNetDelta("2026-05", 10010, 10, 10000, 0), preview.monthlyDeltas.single())
            assertEquals(0L, preview.totalBalanceChangeCents)
            val result = engine.applyConvertLegacyExpensePairToTransfer(ctx, cmd)
            val replay = engine.applyConvertLegacyExpensePairToTransfer(ctx, cmd)
            assertEquals(preview, result.data.preview)
            assertFalse(result.replayed)
            assertEquals(result.copy(replayed = true), replay)
            assertEquals(2, result.data.createdTxIds.size)
            assertEquals(2, result.data.voidedTxIds.size)
            assertEquals(10L, query.queryMonthlySummary("2026-05").data.netExpenseCents)
            assertEquals(0L, query.queryMonthlySummary("2026-05").data.ordinaryIncomeCents)
            assertEquals(before, query.queryAccountOverview("2026-05-31").data.accounts.map { it.balanceCents })
            assertEquals(10000L, query.queryAccountOverview("2026-05-01").data.inTransitTotalCents)
            assertEquals("3", db.scalar("SELECT COUNT(*) FROM account_entries WHERE active=1"))
            assertEquals("10", db.scalar("SELECT amount_cents FROM transactions WHERE kind='fee' AND related_tx_id='transfer'"))
            assertEquals("1", db.scalar("SELECT COUNT(*) FROM operation_receipts"))
        }
    }

    @Test
    fun singleSidedTransferAddsOnlyMissingPrincipal() {
        legacy { tx(1, "2026-05-01", 10010) }
        corrected { engine, query, _ ->
            val cmd = ConvertLegacyExpensePairToTransferCommand("v1_tx_1", 1, toAccountId = "v1_acc_2", feeCents = 10)
            val preview = engine.previewConvertLegacyExpensePairToTransfer(cmd)
            assertEquals(10000L, preview.totalBalanceChangeCents)
            val ctx = OperationContext(ledger, 1, "single", "t2")
            assertEquals(preview, engine.applyConvertLegacyExpensePairToTransfer(ctx, cmd).data.preview)
            assertEquals(-10L, query.queryAccountOverview("2026-05-31").data.verifiedTotalBalanceCents)
        }
    }

    // 与 lib/data/app_database.dart 的五张表、唯一约束和索引保持一致。
    private fun schema(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE categories (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL,
              type TEXT NOT NULL,
              icon_name TEXT NOT NULL,
              color_value INTEGER NOT NULL,
              sort_order INTEGER NOT NULL DEFAULT 0,
              is_default INTEGER NOT NULL DEFAULT 0
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE accounts (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              name TEXT NOT NULL,
              icon_name TEXT NOT NULL,
              color_value INTEGER NOT NULL,
              initial_balance_cents INTEGER NOT NULL DEFAULT 0,
              sort_order INTEGER NOT NULL DEFAULT 0,
              is_default INTEGER NOT NULL DEFAULT 0
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE transactions (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              type TEXT NOT NULL,
              amount_cents INTEGER NOT NULL,
              category_id INTEGER NOT NULL,
              account_id INTEGER NOT NULL,
              payee TEXT NOT NULL DEFAULT '',
              note TEXT NOT NULL DEFAULT '',
              occurred_at INTEGER NOT NULL,
              source TEXT NOT NULL DEFAULT 'manual',
              external_id TEXT,
              created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL,
              FOREIGN KEY (category_id) REFERENCES categories(id),
              FOREIGN KEY (account_id) REFERENCES accounts(id)
            )
            """,
        )
        db.execSQL("CREATE INDEX idx_transactions_occurred_at ON transactions(occurred_at DESC)")
        db.execSQL("CREATE INDEX idx_transactions_category_id ON transactions(category_id)")
        db.execSQL("CREATE INDEX idx_transactions_payee ON transactions(payee)")
        db.execSQL("CREATE UNIQUE INDEX idx_transactions_external_id ON transactions(external_id) WHERE external_id IS NOT NULL")
        db.execSQL(
            """
            CREATE TABLE budgets (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              year_month TEXT NOT NULL,
              category_id INTEGER NOT NULL DEFAULT 0,
              amount_cents INTEGER NOT NULL,
              updated_at INTEGER NOT NULL,
              UNIQUE(year_month, category_id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE payee_rules (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              payee_keyword TEXT NOT NULL UNIQUE,
              category_id INTEGER NOT NULL,
              default_note TEXT NOT NULL DEFAULT '',
              created_at INTEGER NOT NULL,
              FOREIGN KEY (category_id) REFERENCES categories(id)
            )
            """,
        )
    }
}

/** 直接验证旧口径和差异定位，即使没有 Android 运行时也能核对整数分计算。 */
class LegacyV1SummaryTest {
    private fun sample(amount: Long = 5000000000L) = LegacySnapshot(
        categories = listOf(
            LegacyCategory(1, "餐饮", "expense", "food", 1, 1, 1),
            LegacyCategory(2, "收入", "income", "cash", 2, 2, 1),
        ),
        accounts = listOf(LegacyAccount(9, "钱包", "wallet", 1, -10, 1, 0)),
        transactions = listOf(
            LegacyTransaction(1, "income", 20, 2, 9, "", "", 1, "manual", null, 1, 1, "2099-01-01"),
            LegacyTransaction(2, "expense", amount, 1, 9, "  ", "", 2, "manual", null, 2, 2, "2024-02-29"),
            LegacyTransaction(3, "expense", 1, 1, 9, "", "", 3, "manual", null, 3, 3, "2024-02-28"),
        ),
        budgets = listOf(LegacyBudget(1, "2024-03", 1, 700, 1)),
        rules = listOf(LegacyRule(1, " Tea ", 1, "备注", 1, "expense", "tea")),
    )

    @Test
    fun handlesLargeAmountsUnsortedHistoryAndBudgetOnlyMonth() {
        val summary = sample().summarize()
        assertEquals(LegacyV1TableCounts(2, 1, 1, 1, 3), summary.tableCounts)
        assertEquals(
            LegacyAccountBalanceSummary(9, "v1_acc_9", "钱包", -10, -4999999991L,
                mapOf("2024-02" to -5000000011L, "2099-01" to -4999999991L)),
            summary.accountBalances.single(),
        )
        assertEquals(listOf("2024-02", "2024-03", "2099-01"), summary.monthlySummaries.map { it.yearMonth })
        assertEquals(mapOf("" to 5000000001L), summary.monthlySummaries.first().payeeExpenseCents)
        assertEquals(mapOf("v1_cat_1" to 700L), summary.monthlySummaries[1].categoryBudgetCents)
        assertEquals(setOf("expense|tea|v1_cat_1|备注"), summary.ruleSignatures)
    }

    @Test
    fun identifiesEveryCentDifferenceAndMissingBudgetOrRule() {
        val baseline = sample().summarize()
        val diffs = mutableListOf<ReconciliationDiff>()
        compareSummaries(baseline, sample().summarize(), diffs)
        assertTrue(diffs.isEmpty())
        compareSummaries(baseline, sample(5000000001L).copy(budgets = emptyList(), rules = emptyList()).summarize(), diffs)
        assertEquals(
            setOf("budgets", "payee_rules", "v1_acc_9.final", "v1_acc_9[2024-02]", "v1_acc_9[2099-01]",
                "2024-02.expenseCents", "2024-02.categories[v1_cat_1]", "2024-02.payees[]",
                "2024-03", "expense|tea|v1_cat_1|备注"),
            diffs.map { it.key }.toSet(),
        )
    }

    @Test
    fun refusesOverflowInsteadOfWrappingBalances() {
        assertThrows(ArithmeticException::class.java) { sample(Long.MAX_VALUE).summarize() }
    }
}
