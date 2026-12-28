package io.github.thegu218.sifang_ledger.storage

import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.ledger.ClueSourceKind
import io.github.thegu218.sifang_ledger.ledger.EditTransactionCommand
import io.github.thegu218.sifang_ledger.ledger.FieldPatch
import io.github.thegu218.sifang_ledger.ledger.IngestClueCommand
import io.github.thegu218.sifang_ledger.ledger.IngestionOutcomeKind
import io.github.thegu218.sifang_ledger.ledger.InitiateTransferCommand
import io.github.thegu218.sifang_ledger.ledger.LedgerIngestionEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerQueryEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerWriteEngine
import io.github.thegu218.sifang_ledger.ledger.RecordExpenseCommand
import io.github.thegu218.sifang_ledger.ledger.ReviewItemKind
import io.github.thegu218.sifang_ledger.ledger.ReviewItemStatus
import io.github.thegu218.sifang_ledger.ledger.SourceEventType
import io.github.thegu218.sifang_ledger.ledger.UpsertBudgetCommand
import io.github.thegu218.sifang_ledger.ledger.VoidTransactionCommand
import java.io.File
import java.security.MessageDigest
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random
import org.json.JSONObject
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

/**
 * M3-3 第二棒：T10–T12 独立验收夹具（一分钱不能差，一个字节不能改）。
 *
 * 覆盖：T10 旧 v1 五表全量迁移对账 + 启用后旧式收入转退款历史纠错 + 坏库拒绝；
 * T11 v2 备份往返（敏感待核线索绝不外泄）+ 严格预检 + 双次恢复防重 + 并发变盘保护；
 * T12 启动闸门（后台先暂停/空间不足/切换前后崩溃/迟到代次/切换后变动/损坏只读恢复）；
 * 以及 T10→T12 全链路：升级 -> 切换后新增与撤销 -> 备份 -> 全新库恢复 -> 重导不复活 -> 关库重开完整性。
 *
 * 金额一律为 Long 型分；单号按字符串原值比对（含前导零）；
 * 兼容 minSdk 24，全程不使用 java.time；旧库原件以 SHA-256 逐字节守护。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerAcceptanceT10ToT12Test {
    @Rule @JvmField val tmp = TemporaryFolder()

    /** 上海本地时间 -> UTC 毫秒。严格公历，兼容 minSdk 24，不使用 java.time。 */
    private fun shanghaiMs(year: Int, month: Int, day: Int, hour: Int = 0, minute: Int = 0, second: Int = 0): Long {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("Asia/Shanghai"), Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            isLenient = false
        }
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, second)
        return calendar.timeInMillis
    }

    /** "YYYY-MM-DD" -> 当日上海零点 UTC 毫秒。 */
    private fun dayMs(day: String): Long =
        shanghaiMs(day.substring(0, 4).toInt(), day.substring(5, 7).toInt(), day.substring(8, 10).toInt())

    private fun sha256(file: File): ByteArray = MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    private fun SQLiteDatabase.scalar(sql: String): String = rawQuery(sql, null).use { cursor ->
        assertTrue(sql, cursor.moveToFirst())
        cursor.getString(0)
    }

    private fun SQLiteDatabase.count(table: String, where: String = "1"): Int =
        rawQuery("SELECT COUNT(*) FROM $table WHERE $where", null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private fun JSONObject.rows(section: String): List<JSONObject> {
        val array = getJSONArray(section)
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    /** 与旧 Flutter 库 lib/data/app_database.dart 的五张表、唯一约束和索引保持一致。 */
    private fun createLegacySchema(db: SQLiteDatabase) {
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

    /** 在临时目录构造真实 v1 五表旧库，返回原件 SHA-256 供全程守护。 */
    private fun buildLegacy(file: File, fill: (SQLiteDatabase) -> Unit): ByteArray {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.setForeignKeyConstraintsEnabled(true)
            createLegacySchema(db)
            fill(db)
        }
        return sha256(file)
    }

    private fun SQLiteDatabase.legacyTx(
        id: Int, at: Long, amount: Long, type: String = "expense",
        account: Int = if (type == "income") 2 else 1,
        category: Int = if (type == "income") 2 else 1,
        payee: String = "", note: String = "", external: String? = null, source: String = "manual",
    ) {
        execSQL(
            "INSERT INTO transactions VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(id, type, amount, category, account, payee, note, at, source, external, at + 1, at + 2),
        )
    }

    private fun coordinator(old: File, v2: File, marker: File) = LedgerStartupCoordinator(old, v2, marker)

    /** 模拟进程崩溃的受控异常。 */
    private class Crash : RuntimeException()

    private fun assertStopped(decision: StartupDecision, expected: StartupMode) {
        assertEquals(expected, decision.mode)
        assertFalse(decision.autoCaptureAllowed)
        assertFalse(decision.formalWriteAllowed)
        assertFalse(decision.legacyWriterAllowed)
        assertNull(decision.activeLedgerState)
    }

    private fun assertNoSensitive(marker: File, vararg secrets: String) {
        val text = marker.readText()
        for (secret in secrets) assertFalse("标记文件泄露敏感内容: $secret", secret in text)
    }

    /** 暂存升级并核验报告：两头独立对账零差异、完整性与外键全部通过。 */
    private fun stageUpgrade(old: File, v2: File, marker: File, candidate: String, nowMs: Long): MigrationVerificationReport {
        val result = coordinator(old, v2, marker).stageLegacyUpgrade(candidate, nowMs = nowMs)
        assertTrue(result.verificationReport?.diagnostics.toString(), result.succeeded)
        return requireNotNull(result.verificationReport).also { report ->
            assertTrue(report.passed)
            assertTrue(report.diffs.isEmpty())
            assertEquals(listOf("ok"), report.integrityCheckResult)
            assertTrue(report.foreignKeyCheckViolations.isEmpty())
            assertEquals(report.legacySummary, report.candidateSummary)
        }
    }

    /** 构造一份最小合法 v1（schemaVersion=1）备份 JSON，供预检突变使用。 */
    private fun v1BackupJson(): JSONObject = JSONObject(
        """
        {
          "app":"sifang_ledger","schemaVersion":1,"exportedAt":"2026-03-31T09:00:00",
          "categories":[
            {"id":1,"name":"餐饮","type":"expense","icon_name":"food","color_value":1,"sort_order":0,"is_default":1}
          ],
          "accounts":[
            {"id":7,"name":"微信","icon_name":"pay","color_value":3,"initial_balance_cents":1000,"sort_order":0,"is_default":1}
          ],
          "budgets":[{"id":3,"category_id":0,"year_month":"1970-01","amount_cents":1500,"updated_at":45}],
          "transactions":[
            {"id":9,"type":"expense","category_id":1,"account_id":7,"amount_cents":303,"payee":"小店","note":"晚饭",
             "source":"import","external_id":"wechat:0000123","occurred_at":57600000,"created_at":57600001,"updated_at":57600002}
          ],
          "payeeRules":[{"id":1,"payee_keyword":"小店","category_id":1,"default_note":"晚饭","created_at":12}]
        }
        """.trimIndent(),
    )

    /**
     * 验收 1（T10）：真实 v1 五表旧库全量迁移，两头独立对账零差异；
     * 旧退款保留 INCOME、:fp: 不伪造官方单号、前导零原样保留；
     * 启用后先预演再应用「旧式收入转退款」，3 月净消费 10000 -> 7000、4 月普通收入 3000 -> 0、总余额不变；
     * 含非法类型 incomeX 的坏旧库被拒绝且不可启用；旧库 SHA-256 全程不变。
     */
    @Test
    fun t10_legacyV1FullMigrationReconciliationAndActiveHistoricalCorrection() {
        val old = File(tmp.root, "t10-v1.db")
        val v2 = File(tmp.root, "t10-v2.db")
        val marker = File(tmp.root, "t10-upgrade.json")
        // 步骤 1：构造真实 v1 旧库：默认/自定义分类账户、非零期初、跨年交易、月末百元消费、
        // 4 月旧式退款记收入、空商家、空 external_id、:fp: 指纹、前导零单号、月总预算与分类预算、分方向规则。
        val sha = buildLegacy(old) { db ->
            db.execSQL("INSERT INTO categories VALUES (1,'购物','expense','bag',4294967295,1,1)")
            db.execSQL("INSERT INTO categories VALUES (2,'退款返现','income','refund',2,2,1)")
            db.execSQL("INSERT INTO categories VALUES (3,'食堂','expense','food',5,8,0)")
            db.execSQL("INSERT INTO accounts VALUES (1,'微信','chat',3,500,1,1)")
            db.execSQL("INSERT INTO accounts VALUES (2,'银行卡','bank',4,0,2,1)")
            db.execSQL("INSERT INTO accounts VALUES (3,'饭卡','card',6,2000,3,0)")
            db.legacyTx(1, dayMs("2025-12-31"), 100, external = "wechat:000901")
            db.legacyTx(2, dayMs("2026-01-01"), 600, type = "income", external = "")
            db.legacyTx(3, dayMs("2026-02-28"), 400, account = 3, category = 3, payee = " 食堂 ", external = "alipay:fp:abc")
            db.legacyTx(4, dayMs("2026-03-31"), 10000, payee = "商场", external = "alipay:000088")
            db.legacyTx(5, dayMs("2026-04-01"), 3000, type = "income", payee = "旧退款")
            db.legacyTx(6, dayMs("2026-02-15"), 200, payee = "")
            db.execSQL("INSERT INTO budgets VALUES (1,'2026-03',0,50000,1),(2,'2026-03',1,20000,2)")
            db.execSQL("INSERT INTO payee_rules VALUES (1,' 食堂 ',3,'午饭',1),(2,'旧退款',2,'退款',2)")
        }
        // 步骤 2：经启动协调器暂存升级并确认转正，报告两头对账零差异。
        val switchAt = dayMs("2026-06-01")
        val report = stageUpgrade(old, v2, marker, "upgrade", switchAt)
        assertEquals("v1_tx_4", report.idMapping.transactionIds[4L])
        val promoted = coordinator(old, v2, marker).confirmLegacyUpgrade(report, nowMs = switchAt + 1)
        assertEquals(ActiveLedgerState("upgrade", 1L, switchAt + 1), promoted.activeLedgerState)
        assertArrayEquals(sha, sha256(old))
        LedgerV2Database(v2).use { db ->
            assertEquals(LedgerStatus.ACTIVE, db.getLedgerMeta("upgrade")?.status)
            val query = LedgerQueryEngine(db)
            val sql = db.writableDatabase()
            // 步骤 3：旧退款仍保留 INCOME；:fp: 指纹不伪造官方单号；前导零原样保留；空 external_id 不造凭据；空商家保留。
            assertEquals("income", sql.scalar("SELECT kind FROM transactions WHERE id='v1_tx_5'"))
            assertEquals("", sql.scalar("SELECT external_business_id FROM source_links WHERE transaction_id='v1_tx_3'"))
            assertEquals(0, sql.count("source_links", "external_business_id LIKE '%fp:%'"))
            assertEquals(
                "alipay|000088|",
                sql.scalar(
                    "SELECT platform||'|'||external_business_id||'|'||platform_account_scope " +
                        "FROM source_links WHERE transaction_id='v1_tx_4'",
                ),
            )
            assertEquals(0, sql.count("source_links", "transaction_id='v1_tx_2'"))
            assertEquals("", sql.scalar("SELECT payee FROM transactions WHERE id='v1_tx_6'"))
            // 步骤 4：月总预算（旧 category_id=0）、分类预算与分方向规则完整落库。
            assertEquals(50000L, query.queryMonthlySummary("2026-03").data.totalBudgetCents)
            assertEquals("20000", sql.scalar("SELECT amount_cents FROM budgets WHERE year_month='2026-03' AND category_id='v1_cat_1'"))
            assertEquals("expense", sql.scalar("SELECT direction FROM payee_rules WHERE id='v1_rule_1'"))
            assertEquals("income", sql.scalar("SELECT direction FROM payee_rules WHERE id='v1_rule_2'"))
            // 步骤 5：两头独立对账——旧库 SQL 手算 vs 新库查询引擎，逐账户逐月零差异。
            val marchStart = dayMs("2026-03-01")
            val aprilStart = dayMs("2026-04-01")
            SQLiteDatabase.openDatabase(old.path, null, SQLiteDatabase.OPEN_READONLY).use { legacyDb ->
                assertEquals(
                    query.queryMonthlySummary("2026-03").data.netExpenseCents,
                    legacyDb.scalar(
                        "SELECT COALESCE(SUM(amount_cents),0) FROM transactions " +
                            "WHERE type='expense' AND occurred_at>=$marchStart AND occurred_at<$aprilStart",
                    ).toLong(),
                )
                assertEquals(
                    query.queryMonthlySummary("2026-04").data.ordinaryIncomeCents,
                    legacyDb.scalar(
                        "SELECT COALESCE(SUM(amount_cents),0) FROM transactions WHERE type='income' AND occurred_at>=$aprilStart",
                    ).toLong(),
                )
                val overview = query.queryAccountOverview("2026-06-30").data
                for (account in overview.accounts) {
                    val legacyId = account.account.id.removePrefix("v1_acc_").toInt()
                    val expected = legacyDb.scalar(
                        "SELECT a.initial_balance_cents + COALESCE(SUM(CASE t.type WHEN 'income' THEN t.amount_cents " +
                            "ELSE -t.amount_cents END),0) FROM accounts a LEFT JOIN transactions t ON t.account_id=a.id " +
                            "WHERE a.id=$legacyId",
                    ).toLong()
                    assertEquals(expected, account.balanceCents)
                }
                assertEquals(-4600L, overview.verifiedTotalBalanceCents)
            }
            assertEquals(10000L, query.queryMonthlySummary("2026-03").data.netExpenseCents)
            assertEquals(3000L, query.queryMonthlySummary("2026-04").data.ordinaryIncomeCents)
            // 步骤 6：先预演历史纠错，确认月度增量与总余额零变化后再应用。
            val engine = LegacyV1MigrationEngine(db)
            val cmd = ConvertLegacyIncomeToRefundCommand("v1_tx_5", 1L, "v1_tx_4", "refund-1")
            val preview = engine.previewConvertLegacyIncomeToRefund(cmd)
            assertEquals(
                listOf(MonthlyNetDelta("2026-03", 10000, 7000, 0, 0), MonthlyNetDelta("2026-04", 0, 0, 3000, 0)),
                preview.monthlyDeltas,
            )
            assertEquals(0L, preview.totalBalanceChangeCents)
            val balanceBefore = query.queryAccountOverview("2026-06-30").data
            val outcome = engine.applyConvertLegacyIncomeToRefund(OperationContext("upgrade", 1L, "correct-1", "hash-correct-1"), cmd)
            assertEquals(preview, outcome.data.preview)
            // 步骤 7：3 月净消费 10000 -> 7000；4 月普通收入 3000 -> 0 且退款流入 3000；总余额分毫不变。
            assertEquals(7000L, query.queryMonthlySummary("2026-03").data.netExpenseCents)
            val april = query.queryMonthlySummary("2026-04").data
            assertEquals(0L, april.ordinaryIncomeCents)
            assertEquals(3000L, april.refundInflowTotalCents)
            assertEquals(balanceBefore, query.queryAccountOverview("2026-06-30").data)
            assertEquals("voided", sql.scalar("SELECT status FROM transactions WHERE id='v1_tx_5'"))
            assertEquals("refund", sql.scalar("SELECT kind FROM transactions WHERE id='refund-1'"))
            assertEquals("v1_tx_4", sql.scalar("SELECT related_tx_id FROM transactions WHERE id='refund-1'"))
            assertEquals(listOf("ok"), db.runIntegrityCheck())
            assertTrue(db.runForeignKeyCheck().isEmpty())
        }
        // 步骤 8：纠错后旧库 SHA-256 仍不变。
        assertArrayEquals(sha, sha256(old))
        // 步骤 9：含非法类型 incomeX 的坏旧库被拒绝且不可启用，原件不受影响。
        val badOld = File(tmp.root, "t10-bad-v1.db")
        val badV2 = File(tmp.root, "t10-bad-v2.db")
        val badMarker = File(tmp.root, "t10-bad-marker.json")
        val badSha = buildLegacy(badOld) { db ->
            db.execSQL("INSERT INTO categories VALUES (1,'购物','expense','bag',1,1,1)")
            db.execSQL("INSERT INTO categories VALUES (2,'退款返现','income','refund',2,2,1)")
            db.execSQL("INSERT INTO accounts VALUES (1,'微信','chat',3,0,1,1)")
            db.execSQL("INSERT INTO accounts VALUES (2,'银行卡','bank',4,0,2,1)")
            db.legacyTx(1, dayMs("2026-01-01"), 100, type = "incomeX")
        }
        val badResult = coordinator(badOld, badV2, badMarker).stageLegacyUpgrade("bad", nowMs = switchAt)
        assertFalse(badResult.succeeded)
        assertEquals(UpgradeFailureCode.MIGRATION_VERIFICATION_FAILED, badResult.failureCode)
        val badReport = requireNotNull(badResult.verificationReport)
        assertFalse(badReport.passed)
        val errors = badReport.diagnostics.filter { it.severity == MigrationDiagnosticSeverity.ERROR }
        assertTrue(errors.toString(), errors.any { it.fieldName == "type" && "incomeX" in it.message })
        assertThrows(LedgerValidationException::class.java) { coordinator(badOld, badV2, badMarker).confirmLegacyUpgrade(badReport) }
        assertStopped(
            coordinator(badOld, badV2, badMarker).evaluateStartup(StartupEntryPoint.BACKGROUND_WORKER),
            StartupMode.UPGRADE_REQUIRED_PAUSED,
        )
        LedgerV2Database(badV2).use { db ->
            assertNull(db.getActiveLedgerState())
            assertNull(db.getLedgerMeta("bad"))
        }
        assertArrayEquals(badSha, sha256(badOld))
    }

    /**
     * 验收 2（T11）：活跃账本含官方单号支出、待补账户支出、在途提现、预算与一条真实 open 敏感线索；
     * 导出绝不含敏感线索；严格预检拒绝未知字段/非法类型/显式 null 规则且原账不变；
     * 兼容缺 payeeRules 键的 v0.1.0 旧 JSON；全新库双次恢复保真且重导同单号 ENRICHED_EXISTING；
     * 预览后现账变盘 -> commitRestore 抛版本冲突；cancelRestore 清理暂存而现账完好。
     */
    @Test
    fun t11_backupRoundTripLegacyAndV2WithStrictPrecheckAndConcurrentGuard() {
        val currentFile = File(tmp.root, "t11-current.db")
        val freshFile = File(tmp.root, "t11-fresh.db")
        val exportAt = dayMs("2026-04-01")
        LedgerV2Database(currentFile).use { db ->
            db.initializeActiveLedger("main", nowMs = 1L)
            val writer = LedgerWriteEngine(db)
            val ingestion = LedgerIngestionEngine(db)
            val query = LedgerQueryEngine(db)
            fun ctx(id: String) = OperationContext("main", 1L, id, "hash-$id")
            // 步骤 1：官方单号支出（正式 source_links）、待补账户支出（PENDING_ACCOUNT）、在途提现（IN_TRANSIT）与预算。
            val official = ingestion.ingestClue(
                ctx("official"),
                IngestClueCommand(
                    sourceKind = ClueSourceKind.BILL_IMPORT, eventType = SourceEventType.PAYMENT,
                    txKind = TxKind.EXPENSE, amountCents = 1200L,
                    occurredAt = shanghaiMs(2026, 3, 10, 12, 0), bizDate = "2026-03-10",
                    platform = "wechat", platformAccountScope = "scope", payee = "官方商家",
                    accountId = LedgerV2DefaultSeed.ACC_WECHAT, externalBusinessId = "000123",
                ),
            ).data
            assertEquals(IngestionOutcomeKind.POSTED, official.outcome)
            val officialTxId = requireNotNull(official.transaction).id
            val pending = writer.recordExpense(
                ctx("pending"),
                RecordExpenseCommand(
                    250L, null, occurredAt = shanghaiMs(2026, 3, 11, 12, 0),
                    bizDate = "2026-03-11", payee = "待补账户商家", txId = "pending-1",
                ),
            ).data
            assertEquals(TxStatus.PENDING_ACCOUNT, pending.transaction.status)
            writer.initiateTransfer(
                ctx("transit"),
                InitiateTransferCommand(
                    LedgerV2DefaultSeed.ACC_WECHAT, 1000L, occurredAt = shanghaiMs(2026, 3, 12, 12, 0),
                    bizDate = "2026-03-12", payee = "零钱提现", txId = "transit-1",
                ),
            )
            writer.upsertBudget(ctx("budget-total"), UpsertBudgetCommand("2026-03", LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID, 6000L))
            writer.upsertBudget(ctx("budget-cat"), UpsertBudgetCommand("2026-03", LedgerV2DefaultSeed.CAT_EXP_FOOD, 4000L))
            // 步骤 2：用摄入引擎真实造出一笔方向未知的 open 未入账敏感线索（QUEUED_FOR_REVIEW）。
            val clue = ingestion.ingestClue(
                ctx("clue"),
                IngestClueCommand(
                    sourceKind = ClueSourceKind.BILL_IMPORT, eventType = SourceEventType.PAYMENT,
                    txKind = null, amountCents = 8888L,
                    occurredAt = shanghaiMs(2026, 3, 13, 12, 0), bizDate = "2026-03-13",
                    platform = "wechat", payee = "敏感临时商家",
                ),
            ).data
            assertEquals(IngestionOutcomeKind.QUEUED_FOR_REVIEW, clue.outcome)
            assertEquals(ReviewItemStatus.OPEN, requireNotNull(clue.reviewItem).status)
            val overview = query.queryAccountOverview("2026-03-31").data
            assertEquals(-2200L, overview.verifiedTotalBalanceCents)
            assertEquals(250L, overview.pendingExpenseTotalCents)
            assertEquals(1000L, overview.inTransitTotalCents)
            assertEquals(1450L, query.queryMonthlySummary("2026-03").data.netExpenseCents)
            assertEquals(6000L, query.queryMonthlySummary("2026-03").data.totalBudgetCents)
            // 步骤 3：导出 v2 JSON——排除 1 条 open 线索并给出警告，敏感文本与 review_items 绝不出现。
            val engine = LedgerBackupEngine(db)
            val backup = engine.exportActiveLedgerJson(nowMs = exportAt)
            assertEquals(2, backup.schemaVersion)
            assertEquals(1, backup.excludedOpenReviewCount)
            assertTrue(backup.warnings.any { it.section == "reviewItems" })
            val text = backup.jsonContent
            for (secret in listOf("敏感临时商家", "review_items", "clue_json")) assertFalse(secret, secret in text)
            assertEquals(
                "000123",
                db.writableDatabase().scalar("SELECT external_business_id FROM source_links WHERE transaction_id='$officialTxId' AND disposition='active'"),
            )
            // 步骤 4：严格预检拒绝新版未知顶层字段、新版未知交易字段、v1 非法类型、显式 null 规则；原账全程未变。
            val stateBefore = db.getActiveLedgerState()
            fun reject(json: String) {
                val report = engine.precheckBackupJson(json)
                assertFalse(report.valid)
                assertTrue(report.errors.isNotEmpty())
                assertThrows(LedgerValidationException::class.java) { engine.stageRestorePreview(json, "bad") }
                assertEquals(0, db.writableDatabase().count("ledgers", "status='staging'"))
                assertEquals(stateBefore, db.getActiveLedgerState())
                assertEquals(backup, engine.exportActiveLedgerJson(nowMs = exportAt))
            }
            reject(JSONObject(text).put("futureSplitEngine", 1).toString())
            reject(
                JSONObject(text).apply {
                    rows("transactions").single { it.getString("id") == officialTxId }.put("installmentCount", 3)
                }.toString(),
            )
            reject(v1BackupJson().apply { getJSONArray("transactions").getJSONObject(0).put("type", "incomeX") }.toString())
            reject(v1BackupJson().put("payeeRules", JSONObject.NULL).toString())
            // 步骤 5：兼容缺 payeeRules 键的 v0.1.0 旧版 JSON：valid、includesPayeeRules=false、warnings 提示缺项。
            val earlyReport = engine.precheckBackupJson(v1BackupJson().apply { remove("payeeRules") }.toString())
            assertTrue(earlyReport.diagnostics.toString(), earlyReport.valid)
            assertFalse(earlyReport.includesPayeeRules)
            assertTrue(earlyReport.warnings.any { "规则" in it.message })
            // 步骤 6：在全新数据库上把同一份 v2 JSON 恢复两次，余额/待核/在途/正式凭据全部保留。
            LedgerV2Database(freshFile).use { fresh ->
                val restoreEngine = LedgerBackupEngine(fresh)
                for (generation in 1L..2L) {
                    val id = "restore$generation"
                    val preview = restoreEngine.stageRestorePreview(text, id, nowMs = exportAt + generation)
                    assertTrue(preview.readyToCommit)
                    assertEquals(listOf("ok"), preview.integrityCheckResult)
                    assertTrue(preview.foreignKeyCheckViolations.isEmpty())
                    assertEquals(if (generation == 1L) null else "restore1", preview.currentLedgerId)
                    assertEquals(if (generation == 1L) -2200L else 0L, preview.balanceDiffCents)
                    val committed = restoreEngine.commitRestore(preview, nowMs = exportAt + generation)
                    assertEquals(generation, committed.activeLedgerState.switchGeneration)
                    assertEquals(id, committed.restoredLedgerId)
                    val freshQuery = LedgerQueryEngine(fresh)
                    val restoredOverview = freshQuery.queryAccountOverview("2026-03-31").data
                    assertEquals(-2200L, restoredOverview.verifiedTotalBalanceCents)
                    assertEquals(250L, restoredOverview.pendingExpenseTotalCents)
                    assertEquals(1000L, restoredOverview.inTransitTotalCents)
                    assertEquals(6000L, freshQuery.queryMonthlySummary("2026-03").data.totalBudgetCents)
                    assertEquals(
                        "4000",
                        fresh.writableDatabase().scalar(
                            "SELECT amount_cents FROM budgets WHERE year_month='2026-03' AND category_id='${LedgerV2DefaultSeed.CAT_EXP_FOOD}'",
                        ),
                    )
                    assertEquals(
                        "000123",
                        fresh.writableDatabase().scalar("SELECT external_business_id FROM source_links WHERE transaction_id='$officialTxId' AND disposition='active'"),
                    )
                    // 步骤 7：重导同一官方单号命中 ENRICHED_EXISTING，绝不重复入账。
                    val again = LedgerIngestionEngine(fresh).ingestClue(
                        OperationContext(id, generation, "reimport-$generation", "hash-reimport-$generation"),
                        IngestClueCommand(
                            sourceKind = ClueSourceKind.BILL_IMPORT, txKind = TxKind.EXPENSE, amountCents = 1200L,
                            platform = "wechat", platformAccountScope = "scope", externalBusinessId = "000123",
                        ),
                    ).data
                    assertEquals(IngestionOutcomeKind.ENRICHED_EXISTING, again.outcome)
                    assertEquals(officialTxId, again.transaction?.id)
                    assertEquals(-2200L, freshQuery.queryAccountOverview("2026-03-31").data.verifiedTotalBalanceCents)
                    assertEquals(1450L, freshQuery.queryMonthlySummary("2026-03").data.netExpenseCents)
                }
                assertEquals(LedgerStatus.ARCHIVED, fresh.getLedgerMeta("restore1")?.status)
                assertEquals(listOf("ok"), fresh.runIntegrityCheck())
                assertTrue(fresh.runForeignKeyCheck().isEmpty())
            }
            // 步骤 8：预览确认后现账先新记一笔 -> commitRestore 必须抛版本冲突；取消暂存而现账完好。
            val preview = engine.stageRestorePreview(text, "candidate", nowMs = exportAt + 10)
            val expectedRevision = requireNotNull(preview.expectedCurrentRevision)
            val late = writer.recordExpense(
                ctx("late"),
                RecordExpenseCommand(
                    99L, LedgerV2DefaultSeed.ACC_WECHAT, occurredAt = shanghaiMs(2026, 3, 20, 12, 0),
                    bizDate = "2026-03-20", payee = "预览后新记", txId = "late-1",
                ),
            )
            assertEquals(expectedRevision + 1, late.revision)
            assertThrows(VersionConflictException::class.java) { engine.commitRestore(preview) }
            val afterWrite = engine.exportActiveLedgerJson(nowMs = exportAt + 20)
            assertTrue("late-1" in afterWrite.jsonContent)
            assertEquals(-2299L, afterWrite.overview.verifiedTotalBalanceCents)
            assertTrue(engine.cancelRestore("candidate").discarded)
            assertNull(db.getLedgerMeta("candidate"))
            assertEquals(afterWrite, engine.exportActiveLedgerJson(nowMs = exportAt + 20))
            assertEquals(listOf("ok"), db.runIntegrityCheck())
            assertTrue(db.runForeignKeyCheck().isEmpty())
        }
    }

    /**
     * 验收 3（T12）：后台通知服务先启动遇旧库即暂停且标记零敏感；空间不足拒绝升级不留半成品；
     * 切换前崩溃重启仍暂停、重暂存清理残留；切换后标记前崩溃重启自动补齐标记并关闭暂停窗口；
     * 旧代次 0 迟到回调被拒；切换后新增/编辑/撤销禁止直接回滚且导出最新快照；
     * v2 损坏进只读恢复，损坏字节与旧库原件逐字节保留。
     */
    @Test
    fun t12_startupGateInterruptionsLowSpaceAndPostSwitchRecovery() {
        val old = File(tmp.root, "t12-v1.db")
        val v2 = File(tmp.root, "t12-v2.db")
        val marker = File(tmp.root, "t12-upgrade.json")
        val base = 1_730_000_000_000L
        val secrets = arrayOf("隐私商户", "9876543", "私密备注", "私人分类", "私人账户", "private-order")
        // 步骤 1：构造含敏感商户、金额、备注的真实旧库。
        val sha = buildLegacy(old) { db ->
            db.execSQL("INSERT INTO categories VALUES (1,'私人分类','expense','food',1,1,1)")
            db.execSQL("INSERT INTO accounts VALUES (1,'私人账户','cash',2,10000,1,1)")
            db.execSQL("INSERT INTO budgets VALUES (1,'2024-10',0,1000000,$base)")
            db.execSQL("INSERT INTO payee_rules VALUES (1,'隐私商户',1,'私密备注',$base)")
            for (id in 1..2) {
                db.legacyTx(id, base, 9876543L, payee = "隐私商户", note = "私密备注", external = "wechat:private-order-$id", source = "import")
            }
        }
        // 步骤 2：通知服务先于主界面启动 -> 暂停，禁自动采集/正式写/旧写入，标记文件不含任何敏感内容。
        val paused = coordinator(old, v2, marker).evaluateStartup(StartupEntryPoint.NOTIFICATION_SERVICE, nowMs = base)
        assertStopped(paused, StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertEquals(CapturePauseWindow(base, null, "upgrade_pending"), paused.activePauseWindow)
        assertThrows(LedgerValidationException::class.java) {
            coordinator(old, v2, marker).assertWriteAllowed(StartupEntryPoint.NOTIFICATION_SERVICE, 0L)
        }
        assertNoSensitive(marker, *secrets)
        assertFalse(v2.exists())
        assertArrayEquals(sha, sha256(old))
        // 步骤 3：空间不足 -> INSUFFICIENT_STORAGE，不留半成品，旧库原件不变。
        val tight = LedgerStartupCoordinator(old, v2, marker, FreeSpaceProvider { 0L })
        val blocked = tight.stageLegacyUpgrade("candidate", nowMs = base + 5)
        assertFalse(blocked.succeeded)
        assertEquals(UpgradeFailureCode.INSUFFICIENT_STORAGE, blocked.failureCode)
        val space = requireNotNull(blocked.spaceCheck)
        assertEquals(4L * space.legacyTotalBytes + 16L * 1024L * 1024L, space.requiredBytes)
        assertFalse(v2.exists())
        assertArrayEquals(sha, sha256(old))
        // 步骤 4：切换前崩溃 -> 重启仍暂停；重新暂存清理残留候选并成功。
        val report = stageUpgrade(old, v2, marker, "candidate", base + 10)
        assertThrows(Crash::class.java) {
            coordinator(old, v2, marker).confirmLegacyUpgrade(
                report, nowMs = base + 20,
                faultHook = object : UpgradeFaultHook {
                    override fun afterStagingBeforeSwitch() = throw Crash()
                },
            )
        }
        val stillPaused = coordinator(old, v2, marker).evaluateStartup(StartupEntryPoint.BACKGROUND_WORKER, nowMs = base + 25)
        assertStopped(stillPaused, StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertEquals(base, stillPaused.activePauseWindow?.startedAtMs)
        LedgerV2Database(v2).use { db ->
            assertNull(db.getActiveLedgerState())
            assertEquals(LedgerStatus.STAGING, db.getLedgerMeta("candidate")?.status)
            db.createStagingLedger("orphan", seedDefaults = true)
        }
        val rebuilt = stageUpgrade(old, v2, marker, "candidate", base + 30)
        LedgerV2Database(v2).use { db ->
            assertNull(db.getLedgerMeta("orphan"))
            assertEquals(1, db.writableDatabase().count("ledgers"))
            assertEquals(2, db.writableDatabase().count("transactions"))
            assertTrue(db.runForeignKeyCheck().isEmpty())
        }
        // 步骤 5：切换提交后、更新标记前崩溃 -> 重启认出已提交 ACTIVE_V2_READY，补齐标记并关闭暂停窗口，不重复迁移。
        assertThrows(Crash::class.java) {
            coordinator(old, v2, marker).confirmLegacyUpgrade(
                rebuilt, nowMs = base + 40,
                faultHook = object : UpgradeFaultHook {
                    override fun afterSwitchBeforeMarkerUpdate() = throw Crash()
                },
            )
        }
        val stale = requireNotNull(coordinator(old, v2, marker).readMarker())
        assertEquals(UpgradeStage.MIGRATION_STAGING, stale.stage)
        assertNull(stale.pauseWindows.single().endedAtMs)
        val resumed = coordinator(old, v2, marker).evaluateStartup(StartupEntryPoint.NOTIFICATION_SERVICE, nowMs = base + 50)
        assertEquals(StartupMode.ACTIVE_V2_READY, resumed.mode)
        assertEquals(ActiveLedgerState("candidate", 1L, base + 40), resumed.activeLedgerState)
        assertEquals(UpgradeStage.ACTIVE_V2, resumed.marker?.stage)
        assertNull(resumed.marker?.pendingCandidateLedgerId)
        assertNull(resumed.activePauseWindow)
        assertEquals(listOf(CapturePauseWindow(base, base + 50, "upgrade_pending")), resumed.closedPauseWindows)
        assertEquals(UpgradeFailureCode.ALREADY_ACTIVE_V2, coordinator(old, v2, marker).stageLegacyUpgrade("duplicate").failureCode)
        assertNoSensitive(marker, *secrets)
        assertArrayEquals(sha, sha256(old))
        // 步骤 6：旧代次 0 的迟到回调必须被拒绝（闸门与写入引擎双层防线）。
        assertThrows(GenerationMismatchException::class.java) {
            coordinator(old, v2, marker).assertWriteAllowed(StartupEntryPoint.NOTIFICATION_SERVICE, 0L)
        }
        LedgerV2Database(v2).use { db ->
            assertThrows(GenerationMismatchException::class.java) {
                LedgerWriteEngine(db).recordExpense(
                    OperationContext("candidate", 0L, "late", "hash-late"),
                    RecordExpenseCommand(1L, "v1_acc_1", occurredAt = base + 100, txId = "late"),
                )
            }
        }
        // 步骤 7：切换后新增、编辑、撤销各一笔 -> 恢复报告禁止直接回滚，且导出最新快照含全部 3 笔变更。
        val state = coordinator(old, v2, marker).assertWriteAllowed(StartupEntryPoint.MAIN_UI, 1L)
        LedgerV2Database(v2).use { db ->
            val writer = LedgerWriteEngine(db)
            fun ctx(id: String) = OperationContext(state.activeLedgerId, state.switchGeneration, id, "hash-$id")
            writer.recordExpense(
                ctx("add"),
                RecordExpenseCommand(3456L, "v1_acc_1", categoryId = "v1_cat_1", occurredAt = base + 100, txId = "new"),
            )
            writer.editTransaction(ctx("edit"), EditTransactionCommand("v1_tx_1", 1L, FieldPatch.Set(8765L)))
            writer.voidTransaction(ctx("void"), VoidTransactionCommand("v1_tx_2", 1L))
        }
        val recovery = coordinator(old, v2, marker).inspectPostSwitchRecovery(base + 200)
        assertTrue(recovery.activeV2Readable)
        assertTrue(recovery.hasPostSwitchChanges)
        assertFalse(recovery.directRollbackToLegacyAllowed)
        assertEquals(3L, recovery.currentRevision)
        val backup = requireNotNull(recovery.backupExport)
        assertEquals(3L, backup.revision)
        assertEquals(1L, backup.switchGeneration)
        assertEquals(base + 200, backup.exportedAtMs)
        val byId = JSONObject(backup.jsonContent).rows("transactions").associateBy { it.getString("id") }
        assertEquals(setOf("new", "v1_tx_1", "v1_tx_2"), byId.keys)
        assertEquals(3456L, byId.getValue("new").getLong("amount_cents"))
        assertEquals(8765L, byId.getValue("v1_tx_1").getLong("amount_cents"))
        assertEquals("voided", byId.getValue("v1_tx_2").getString("status"))
        assertEquals(10000L - 3456L - 8765L, backup.overview.verifiedTotalBalanceCents)
        // 步骤 8：向 v2 写入垃圾字节模拟损坏 -> 只读恢复，明确提示切换后变动尚未恢复，损坏字节与旧库原件逐字节保留。
        val garbage = Random(42).nextBytes(8192)
        v2.writeBytes(garbage)
        val broken = coordinator(old, v2, marker).evaluateStartup(StartupEntryPoint.BACKGROUND_WORKER, nowMs = base + 300)
        assertStopped(broken, StartupMode.READ_ONLY_RECOVERY_REQUIRED)
        assertTrue(requireNotNull(broken.unrecoveredScopeHint).contains("新增、编辑与撤销"))
        assertThrows(LedgerValidationException::class.java) {
            coordinator(old, v2, marker).assertWriteAllowed(StartupEntryPoint.MAIN_UI, 1L)
        }
        assertEquals(UpgradeFailureCode.RECOVERY_BLOCKED, coordinator(old, v2, marker).stageLegacyUpgrade("retry").failureCode)
        val unreadable = coordinator(old, v2, marker).inspectPostSwitchRecovery(base + 300)
        assertFalse(unreadable.activeV2Readable)
        assertFalse(unreadable.directRollbackToLegacyAllowed)
        assertNull(unreadable.backupExport)
        assertTrue(requireNotNull(unreadable.unrecoveredScopeHint).contains("新增、编辑与撤销"))
        assertArrayEquals(garbage, v2.readBytes())
        assertArrayEquals(sha, sha256(old))
    }

    /**
     * 验收 4（T10→T12 全链路）：旧 v1（官方单号 wechat:000777）-> 后台启动暂停 -> 迁移切换 ->
     * 切换后新记一笔 + 撤销 v1_tx_1 -> 导出 v2 备份 -> 恢复至全新数据库 -> 核对余额/月报 ->
     * 重导单号 000777 绝不复活已撤销交易 -> 关库重开 integrity_check=["ok"] 且 foreign_key_check 为空。
     */
    @Test
    fun t10ToT12_endToEndUpgradeBackupRestoreAndReimportContinuity() {
        val old = File(tmp.root, "e2e-v1.db")
        val v2 = File(tmp.root, "e2e-v2.db")
        val marker = File(tmp.root, "e2e-upgrade.json")
        val restoredFile = File(tmp.root, "e2e-restored.db")
        // 步骤 1：构造旧版 v1：含官方单号 wechat:000777 的支出、一笔普通收入与月总预算。
        val sha = buildLegacy(old) { db ->
            db.execSQL("INSERT INTO categories VALUES (1,'购物','expense','bag',1,1,1)")
            db.execSQL("INSERT INTO categories VALUES (2,'退款返现','income','refund',2,2,1)")
            db.execSQL("INSERT INTO accounts VALUES (1,'微信','chat',3,10000,1,1)")
            db.execSQL("INSERT INTO accounts VALUES (2,'银行卡','bank',4,0,2,1)")
            db.legacyTx(1, shanghaiMs(2026, 3, 10, 12, 0), 2000L, payee = "某网店", external = "wechat:000777", source = "import")
            db.legacyTx(2, shanghaiMs(2026, 3, 12, 12, 0), 500L, type = "income", payee = "工资")
            db.execSQL("INSERT INTO budgets VALUES (1,'2026-03',0,8000,1)")
        }
        // 步骤 2：后台工作者先启动 -> 升级暂停。
        val startAt = dayMs("2026-04-01")
        assertStopped(
            coordinator(old, v2, marker).evaluateStartup(StartupEntryPoint.BACKGROUND_WORKER, nowMs = startAt),
            StartupMode.UPGRADE_REQUIRED_PAUSED,
        )
        // 步骤 3：迁移切换成功，旧库原件不变。
        val report = stageUpgrade(old, v2, marker, "main_v2", startAt + 10)
        val promoted = coordinator(old, v2, marker).confirmLegacyUpgrade(report, nowMs = startAt + 20)
        assertEquals(1L, promoted.activeLedgerState.switchGeneration)
        assertEquals(StartupMode.ACTIVE_V2_READY, coordinator(old, v2, marker).evaluateStartup(StartupEntryPoint.MAIN_UI).mode)
        assertArrayEquals(sha, sha256(old))
        // 步骤 4：切换后新记一笔并撤销 v1_tx_1，随后导出 v2 备份（作废凭据随快照保留）。
        val state = coordinator(old, v2, marker).assertWriteAllowed(StartupEntryPoint.MAIN_UI, 1L)
        val backupText: String
        LedgerV2Database(v2).use { db ->
            val writer = LedgerWriteEngine(db)
            fun ctx(id: String) = OperationContext(state.activeLedgerId, state.switchGeneration, id, "hash-$id")
            writer.recordExpense(
                ctx("post"),
                RecordExpenseCommand(
                    1500L, "v1_acc_1", categoryId = "v1_cat_1", occurredAt = shanghaiMs(2026, 3, 20, 12, 0),
                    bizDate = "2026-03-20", payee = "切换后商家", txId = "post-1",
                ),
            )
            writer.voidTransaction(ctx("void"), VoidTransactionCommand("v1_tx_1", 1L))
            val query = LedgerQueryEngine(db)
            assertEquals(9000L, query.queryAccountOverview("2026-03-31").data.verifiedTotalBalanceCents)
            val march = query.queryMonthlySummary("2026-03").data
            assertEquals(1500L, march.netExpenseCents)
            assertEquals(500L, march.ordinaryIncomeCents)
            assertEquals(8000L, march.totalBudgetCents)
            val export = LedgerBackupEngine(db).exportActiveLedgerJson(nowMs = dayMs("2026-04-02"))
            assertEquals(0, export.excludedOpenReviewCount)
            backupText = export.jsonContent
            assertTrue("000777" in backupText)
            val root = JSONObject(backupText)
            assertEquals("voided", root.rows("transactions").single { it.getString("id") == "v1_tx_1" }.getString("status"))
            val v1Link = root.rows("sourceLinks").single { it.getString("transaction_id") == "v1_tx_1" }
            assertEquals("000777", v1Link.getString("external_business_id"))
            assertTrue(root.rows("transactions").any { it.getString("id") == "post-1" })
        }
        // 步骤 5：恢复至全新数据库，逐账户余额与月报手算核对。
        LedgerV2Database(restoredFile).use { db ->
            val engine = LedgerBackupEngine(db)
            val preview = engine.stageRestorePreview(backupText, "restored", nowMs = dayMs("2026-04-02") + 1)
            assertTrue(preview.readyToCommit)
            val committed = engine.commitRestore(preview, nowMs = dayMs("2026-04-02") + 1)
            assertEquals("restored", committed.restoredLedgerId)
            assertEquals(1L, committed.activeLedgerState.switchGeneration)
            val query = LedgerQueryEngine(db)
            val overview = query.queryAccountOverview("2026-03-31").data
            assertEquals(9000L, overview.verifiedTotalBalanceCents)
            assertEquals(8500L, overview.accounts.single { it.account.id == "v1_acc_1" }.balanceCents)
            assertEquals(500L, overview.accounts.single { it.account.id == "v1_acc_2" }.balanceCents)
            val march = query.queryMonthlySummary("2026-03").data
            assertEquals(1500L, march.netExpenseCents)
            assertEquals(500L, march.ordinaryIncomeCents)
            assertEquals(8000L, march.totalBudgetCents)
            assertEquals("voided", db.writableDatabase().scalar("SELECT status FROM transactions WHERE id='v1_tx_1'"))
            // 步骤 6：重导已撤销的官方单号 000777 -> 只生成作废重现待核项，绝不新建或复活交易。
            val reimport = LedgerIngestionEngine(db).ingestClue(
                OperationContext("restored", 1L, "reimport", "hash-reimport"),
                IngestClueCommand(
                    sourceKind = ClueSourceKind.BILL_IMPORT, eventType = SourceEventType.PAYMENT,
                    txKind = TxKind.EXPENSE, amountCents = 2000L,
                    occurredAt = shanghaiMs(2026, 3, 10, 12, 0), bizDate = "2026-03-10",
                    platform = "wechat", payee = "某网店", externalBusinessId = "000777",
                ),
            ).data
            assertEquals(IngestionOutcomeKind.QUEUED_FOR_REVIEW, reimport.outcome)
            val item = requireNotNull(reimport.reviewItem)
            assertEquals(ReviewItemKind.VOIDED_REAPPEARED, item.kind)
            assertEquals(ReviewItemStatus.OPEN, item.status)
            assertEquals("v1_tx_1", item.primaryTxId)
            assertEquals(3, db.writableDatabase().count("transactions"))
            assertEquals(2, db.writableDatabase().count("transactions", "status='posted'"))
            assertEquals("voided", db.writableDatabase().scalar("SELECT status FROM transactions WHERE id='v1_tx_1'"))
            assertEquals(
                "voided",
                db.writableDatabase().scalar("SELECT disposition FROM source_links WHERE transaction_id='v1_tx_1'"),
            )
            assertEquals(1500L, query.queryMonthlySummary("2026-03").data.netExpenseCents)
            assertEquals(9000L, query.queryAccountOverview("2026-03-31").data.verifiedTotalBalanceCents)
        }
        // 步骤 7：关库重开恢复库与原 v2 库，完整性与外键检查全部通过，旧库原件始终未变。
        LedgerV2Database(restoredFile).use { reopened ->
            val query = LedgerQueryEngine(reopened)
            assertEquals(1500L, query.queryMonthlySummary("2026-03").data.netExpenseCents)
            assertEquals(500L, query.queryMonthlySummary("2026-03").data.ordinaryIncomeCents)
            assertEquals(9000L, query.queryAccountOverview("2026-03-31").data.verifiedTotalBalanceCents)
            assertEquals(1, reopened.writableDatabase().count("review_items", "kind='voided_reappeared' AND status='open'"))
            assertEquals(listOf("ok"), reopened.runIntegrityCheck())
            assertTrue(reopened.runForeignKeyCheck().isEmpty())
        }
        LedgerV2Database(v2).use { original ->
            assertEquals(listOf("ok"), original.runIntegrityCheck())
            assertTrue(original.runForeignKeyCheck().isEmpty())
        }
        assertArrayEquals(sha, sha256(old))
        assertEquals(UpgradeStage.ACTIVE_V2, coordinator(old, v2, marker).readMarker()?.stage)
    }
}