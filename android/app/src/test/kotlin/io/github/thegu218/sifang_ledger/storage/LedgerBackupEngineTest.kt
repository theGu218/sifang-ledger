package io.github.thegu218.sifang_ledger.storage

import io.github.thegu218.sifang_ledger.ledger.ClueSourceKind
import io.github.thegu218.sifang_ledger.ledger.IngestClueCommand
import io.github.thegu218.sifang_ledger.ledger.IngestionOutcomeKind
import io.github.thegu218.sifang_ledger.ledger.LedgerIngestionEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerQueryEngine
import io.github.thegu218.sifang_ledger.ledger.LedgerWriteEngine
import io.github.thegu218.sifang_ledger.ledger.RecordExpenseCommand
import java.io.File
import org.json.JSONObject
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

/** T11 使用真实 SQLite 文件，覆盖新旧格式、防重、隔离、取消和重启后的确认。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerBackupEngineTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val file get() = File(folder.root, "current.db")

    private fun LedgerV2Database.populate() {
        initializeActiveLedger("old", nowMs = 10)
        inWriteTransaction { db ->
            fun sql(statement: String, vararg args: Any?) = db.execSQL(statement, args)
            fun tx(
                id: String, kind: String, status: String, amount: Long, category: String? = null,
                related: String? = null, day: String = "2026-01-31",
            ) {
                sql(
                    """INSERT INTO transactions
                       (ledger_id,id,kind,status,amount_cents,occurred_at,occurred_time_estimated,biz_date,
                        recorded_at,platform,payee,category_id,note,source,related_tx_id,record_version,
                        manual_overrides,created_at,updated_at)
                       VALUES ('old',?,?,?,?,1769871600000,1,?,15,'wechat','商家',?,'原备注','manual',?,3,'[]',16,17)""",
                    id, kind, status, amount, day, category, related,
                )
            }
            fun entry(
                id: String, tx: String, delta: Long, role: String = "primary", account: String = "acc_wechat",
                day: String = "2026-01-31", active: Int = 1,
            ) {
                sql(
                    """INSERT INTO account_entries VALUES ('old',?,?,?,?,?,1769871600000,?,?,16)""",
                    id, tx, account, role, delta, day, active,
                )
            }
            sql("UPDATE accounts SET initial_balance_cents = 10000 WHERE id = ?", "acc_wechat")
            sql("UPDATE categories SET archived = 1 WHERE id = ?", "cat_exp_food")
            sql("UPDATE accounts SET archived = 1 WHERE id = ?", "acc_bank")
            tx("order", "expense", "posted", 1200, "cat_exp_food")
            entry("pay", "order", -1200)
            // 导出按编号排序，退款在原单之前，手续费在转账之前。
            tx("back", "refund", "posted", 300, related = "order", day = "2026-02-01")
            entry("back", "back", 300, day = "2026-02-01")
            tx("income", "income", "posted", 500, "cat_inc_living")
            entry("income", "income", 500, account = "acc_bank")
            tx("delivery", "expense", "pending_account", 250, "cat_exp_food")
            tx("withdraw", "transfer", "in_transit", 1000)
            entry("withdraw", "withdraw", -1000, "transfer_out")
            tx("returned", "transfer", "returned", 800)
            entry("out", "returned", -800, "transfer_out")
            entry("return", "returned", 800, "transfer_return")
            tx("transfer", "transfer", "posted", 200)
            entry("send", "transfer", -200, "transfer_out")
            entry("receive", "transfer", 200, "transfer_in", "acc_bank")
            tx("fee", "fee", "posted", 10, "cat_exp_food", "transfer")
            entry("fee", "fee", -10)
            tx("cancelled", "expense", "voided", 123, "cat_exp_food")
            entry("old", "cancelled", -123, active = 0)
            sql("INSERT INTO budgets VALUES ('old','total','2026-01','__total__',?,19)", 6000)
            sql("INSERT INTO budgets VALUES ('old','food','2026-01','cat_exp_food',?,20)", 4000)
            for ((kind, category) in listOf("expense" to "cat_exp_food", "income" to "cat_inc_living")) {
                sql("INSERT INTO payee_rules VALUES ('old',?,?,' Store ','store',?,'私人备注',16,20)", kind, kind, category)
            }
            for ((index, pair) in listOf("active" to "order", "voided" to "cancelled", "ignored" to null).withIndex()) {
                sql(
                    """INSERT INTO source_links VALUES
                       ('old',?,?,'bill_import','wechat','scope','payment',?,'fingerprint',?,?,'完成',16,17)""",
                    pair.first, pair.second, "000$index", index, pair.first,
                )
            }
            sql(
                """INSERT INTO review_items(ledger_id,id,kind,status,clue_json,created_at,updated_at)
                   VALUES ('old','review','ambiguous_clue','open',?,16,17)""",
                """{"payee":"敏感临时线索"}""",
            )
            sql("INSERT INTO import_batches VALUES ('old','batch','wechat',?,'file',0,'staged',1,16,17)", "私密文件名")
            sql("INSERT INTO import_rows VALUES ('old','row','batch',0,'payment',1,?,'order','',17)", "私密导入行")
            sql("INSERT INTO operation_receipts VALUES ('old','op','hash','applied','order',?,0,17)", "私密回执")
        }
    }

    private fun JSONObject.row(section: String, id: String): JSONObject {
        val array = getJSONArray(section)
        return (0 until array.length()).map { array.getJSONObject(it) }.single { it.getString("id") == id }
    }

    private fun LedgerV2Database.checkTotals() {
        val query = LedgerQueryEngine(this)
        val accounts = query.queryAccountOverview("2026-02-28").data
        assertEquals(
            mapOf("acc_wechat" to 7890L, "acc_bank" to 700L, "acc_alipay" to 0L, "acc_campus" to 0L, "acc_cash" to 0L),
            accounts.accounts.associate { it.account.id to it.balanceCents },
        )
        assertEquals(8590L, accounts.verifiedTotalBalanceCents)
        assertEquals(250L, accounts.pendingExpenseTotalCents)
        assertEquals(1000L, accounts.inTransitTotalCents)
        val jan = query.queryMonthlySummary("2026-01").data
        assertEquals(1460L, jan.grossExpenseCents)
        assertEquals(1160L, jan.netExpenseCents)
        assertEquals(500L, jan.ordinaryIncomeCents)
        assertEquals(6000L, jan.totalBudgetCents)
        val feb = query.queryMonthlySummary("2026-02").data
        assertEquals(300L, feb.refundInflowTotalCents)
        assertEquals(0L, feb.ordinaryIncomeCents)
        assertEquals(0L, feb.netExpenseCents)
    }

    @Test
    fun v2RoundTripTwiceKeepsFormalRowsAndDeduplicationWithoutPrivateClues() {
        val backup = LedgerV2Database(file).use { db ->
            db.populate()
            db.checkTotals()
            LedgerBackupEngine(db).exportActiveLedgerJson(nowMs = 100)
        }
        assertEquals(2, backup.schemaVersion)
        assertEquals(1, backup.excludedOpenReviewCount)
        assertEquals(0, backup.overview.openReviewCount)
        assertEquals("reviewItems", backup.warnings.single().section)
        assertTrue("1" in backup.warnings.single().message)
        val text = backup.jsonContent
        for (secret in listOf(
            "敏感临时线索", "私密", "clue_json", "review_items", "import_batches", "import_rows",
            "operation_receipts", "active_ledger_state", "ledger_id",
        )) assertFalse(secret, secret in text)
        val root = JSONObject(text)
        assertEquals(
            setOf("app", "schemaVersion", "exportedAtMs", "timezoneId", "categories", "accounts", "budgets",
                "payeeRules", "transactions", "accountEntries", "sourceLinks"),
            root.keys().asSequence().toSet(),
        )
        assertEquals(2, root.getInt("schemaVersion"))
        assertEquals(0, root.row("accountEntries", "old").getInt("active"))
        assertEquals(3, root.row("transactions", "order").getInt("record_version"))
        for ((id, status) in mapOf(
            "cancelled" to "voided", "delivery" to "pending_account", "withdraw" to "in_transit", "returned" to "returned",
        )) assertEquals(status, root.row("transactions", id).getString("status"))
        for (decision in listOf("active", "voided", "ignored")) {
            assertEquals(decision, root.row("sourceLinks", decision).getString("disposition"))
        }
        LedgerV2Database(File(folder.root, "fresh.db")).use { db ->
            val engine = LedgerBackupEngine(db)
            for (generation in 1L..2L) {
                val id = "restore$generation"
                val preview = engine.stageRestorePreview(text, id)
                assertEquals(backup.overview, preview.backupOverview)
                assertEquals(listOf("ok"), preview.integrityCheckResult)
                assertTrue(preview.foreignKeyCheckViolations.isEmpty())
                assertTrue(preview.readyToCommit)
                assertEquals(if (generation == 1L) null else "restore1", preview.currentLedgerId)
                assertEquals(if (generation == 1L) 8590L else 0L, preview.balanceDiffCents)
                val committed = engine.commitRestore(preview)
                assertEquals(generation, committed.activeLedgerState.switchGeneration)
                assertEquals(id, committed.restoredLedgerId)
                db.checkTotals()
                val restored = engine.exportActiveLedgerJson(nowMs = 100)
                assertEquals(text, restored.jsonContent)
                assertEquals(0, restored.excludedOpenReviewCount)
                val result = LedgerIngestionEngine(db).ingestClue(
                    OperationContext(id, generation, "reimport", "same"),
                    IngestClueCommand(
                        ClueSourceKind.BILL_IMPORT, txKind = TxKind.EXPENSE, amountCents = 1200,
                        platform = "wechat", platformAccountScope = "scope", externalBusinessId = "0000",
                    ),
                ).data
                assertEquals(IngestionOutcomeKind.ENRICHED_EXISTING, result.outcome)
                assertEquals("order", result.transaction?.id)
                val afterReimport = engine.exportActiveLedgerJson(nowMs = 100)
                assertEquals(backup.overview, afterReimport.overview)
                db.checkTotals()
            }
            assertEquals(LedgerStatus.ARCHIVED, db.getLedgerMeta("restore1")?.status)
            assertThrows(LedgerValidationException::class.java) { engine.cancelRestore("restore1") }
            assertThrows(LedgerValidationException::class.java) { engine.cancelRestore("restore2") }
        }
    }


    private fun legacy() = JSONObject(
        """
        {
          "app":"sifang_ledger","schemaVersion":1,"exportedAt":"2026-01-31T09:00:00",
          "categories":[
            {"id":1,"name":"餐饮","type":"expense","icon_name":"food","color_value":4294967295,"sort_order":0,"is_default":1},
            {"id":2,"name":"生活费","type":"income","icon_name":"cash","color_value":12,"sort_order":1,"is_default":0}
          ],
          "accounts":[
            {"id":7,"name":"微信","icon_name":"pay","color_value":3,"initial_balance_cents":1001,"sort_order":0,"is_default":1}
          ],
          "budgets":[{"id":3,"category_id":0,"year_month":"1970-01","amount_cents":1500,"updated_at":45}],
          "transactions":[
            {"id":9,"type":"expense","category_id":1,"account_id":7,"amount_cents":303,"payee":"小店","note":"晚饭",
             "source":"import","external_id":"wechat:0000123","occurred_at":57600000,"created_at":57600001,"updated_at":57600002},
            {"id":10,"type":"income","category_id":2,"account_id":7,"amount_cents":504,"payee":"收入","note":"",
             "source":"import","external_id":"alipay:fp:拼接","occurred_at":0,"created_at":1,"updated_at":2}
          ],
          "payeeRules":[
            {"id":1,"payee_keyword":" My  Shop ","category_id":1,"default_note":"晚饭","created_at":12},
            {"id":2,"payee_keyword":"my shop","category_id":2,"default_note":"收入","created_at":13}
          ]
        }
        """.trimIndent(),
    )

    @Test
    fun legacyMapsExactCentsOfficialIdsLocalDatesAndDirectionalRules() {
        LedgerV2Database(file).use { db ->
            db.populate()
            val engine = LedgerBackupEngine(db)
            val text = "\uFEFF" + legacy()
            val report = engine.precheckBackupJson(text)
            assertTrue(report.diagnostics.toString(), report.valid)
            assertTrue(report.includesPayeeRules)
            assertEquals("1970-01-01", report.backupOverview?.earliestBizDate)
            assertEquals("1970-01-02", report.backupOverview?.latestBizDate)
            assertEquals("1970-01-01", engine.precheckBackupJson(text, "UTC").backupOverview?.latestBizDate)
            val preview = engine.stageRestorePreview(text, "legacy")
            assertEquals(report.backupOverview, preview.backupOverview)
            assertEquals(1202L, preview.backupOverview.verifiedTotalBalanceCents)
            assertEquals(1, preview.currentOverview?.openReviewCount)
            assertEquals(-7388L, preview.balanceDiffCents)
            assertTrue(preview.warnings.any { "备份现账" in it.message })
            assertTrue(preview.warnings.any { "待核对" in it.message })
            db.checkTotals()
            assertEquals("old", db.getActiveLedgerState()?.activeLedgerId)
            assertEquals(1, engine.commitRestore(preview).sourceSchemaVersion)
            val query = LedgerQueryEngine(db)
            assertEquals(1202L, query.queryAccountOverview("1970-01-31").data.accounts.single().balanceCents)
            val month = query.queryMonthlySummary("1970-01").data
            assertEquals(303L, month.netExpenseCents)
            assertEquals(504L, month.ordinaryIncomeCents)
            assertEquals(1500L, month.totalBudgetCents)
            val result = JSONObject(engine.exportActiveLedgerJson().jsonContent)
            val official = result.row("sourceLinks", "v1_link_9")
            assertEquals("0000123", official.getString("external_business_id"))
            assertEquals("", official.getString("platform_account_scope"))
            assertEquals("", result.row("sourceLinks", "v1_link_10").getString("external_business_id"))
            assertEquals("v1_acc_7", result.row("accountEntries", "v1_entry_9").getString("account_id"))
            assertEquals(57600002L, result.row("transactions", "v1_tx_9").getLong("updated_at"))
            assertEquals("__total__", result.row("budgets", "v1_budget_3").getString("category_id"))
            assertEquals("expense", result.row("payeeRules", "v1_rule_1").getString("direction"))
            assertEquals("income", result.row("payeeRules", "v1_rule_2").getString("direction"))
            assertEquals(" My  Shop ", result.row("payeeRules", "v1_rule_1").getString("payee_keyword"))
            assertEquals(4294967295L, result.row("categories", "v1_cat_1").getLong("color_value"))
        }
    }

    @Test
    fun onlyAbsentLegacyRulesAreCompatibleAndPrecheckWorksWithoutOpenDatabase() {
        val old = legacy().apply { remove("payeeRules"); remove("exportedAt") }
        val engine = LedgerV2Database(file).use { db ->
            val restore = LedgerBackupEngine(db)
            val preview = restore.stageRestorePreview(old.toString(), "early")
            assertFalse(preview.precheck.includesPayeeRules)
            assertFalse(preview.backupOverview.includesPayeeRules)
            assertTrue(preview.warnings.any { "缺少私人规则" in it.message })
            assertEquals(0, restore.commitRestore(preview).overview.ruleCount)
            restore
        }
        assertTrue(engine.precheckBackupJson(old.toString()).valid)
        assertFalse(engine.precheckBackupJson(old.put("payeeRules", JSONObject.NULL).toString()).valid)
        assertFalse(engine.precheckBackupJson(legacy().toString(), "No/SuchZone").valid)
    }


    /** 每个失败样本都复查完整导出、修订号、代次、未决项和暂存数量。 */
    @Test
    fun invalidBackupsNeverTouchCurrentLedger() {
        LedgerV2Database(file).use { db ->
            db.populate()
            val engine = LedgerBackupEngine(db)
            val before = engine.exportActiveLedgerJson(nowMs = 100)
            val state = db.getActiveLedgerState()
            val meta = db.getLedgerMeta("old")
            val text = before.jsonContent
            fun reject(input: String, field: String? = null) {
                val report = engine.precheckBackupJson(input)
                assertFalse("预检应拒绝 ${input.take(110)}", report.valid)
                assertTrue(report.errors.isNotEmpty())
                if (field != null) assertTrue(report.errors.toString(), report.errors.any {
                    it.fieldName == field && field in it.message
                })
                assertThrows(LedgerValidationException::class.java) { engine.stageRestorePreview(input, "bad") }
                db.writableDatabase().rawQuery("SELECT COUNT(*) FROM ledgers WHERE status='staging'", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
                assertEquals(state, db.getActiveLedgerState())
                assertEquals(meta, db.getLedgerMeta("old"))
                assertEquals(before, engine.exportActiveLedgerJson(nowMs = 100))
            }
            fun brokenV2(section: String, id: String, key: String, value: Any, unknown: Boolean = false) {
                val root = JSONObject(text)
                root.row(section, id).put(key, value)
                reject(root.toString(), if (unknown) key else null)
            }
            fun brokenV1(section: String, key: String, value: Any) {
                val root = legacy()
                root.getJSONArray(section).getJSONObject(0).put(key, value)
                reject(root.toString())
            }

            reject("不是 JSON")
            reject("[]")
            reject(text + " true")
            reject("\uFEFF\uFEFF$text")
            reject(text.replace("\"app\":", "app:"))
            reject(text.replace("\"schemaVersion\":2", "\"schemaVersion\":02"))
            reject(text.replace("\"schemaVersion\":2", "\"schemaVersion\":3,\"schemaVersion\":2"))
            reject("[".repeat(2000) + "]".repeat(2000))
            reject(JSONObject(text).put("app", "other").toString())
            for (version in listOf(3, "2", true, JSONObject.NULL)) {
                reject(JSONObject(text).put("schemaVersion", version).toString())
            }
            reject(text.replace("\"schemaVersion\":2", "\"schemaVersion\":2.0"))
            reject(JSONObject(text).put("timezoneId", "Invalid/Zone").toString())
            reject(JSONObject(text).put("futureFeature", true).toString(), "futureFeature")
            reject(legacy().put("currencyCode", "USD").toString(), "currencyCode")
            reject(legacy().put("payeeRules", JSONObject.NULL).toString())
            reject(legacy().put("payeeRules", false).toString())
            reject(legacy().apply { getJSONArray("transactions").getJSONObject(1).remove("external_id") }.toString())
            reject(legacy().apply { getJSONArray("payeeRules").getJSONObject(1).put("category_id", 1) }.toString())
            brokenV1("transactions", "type", "incomeX")
            brokenV1("transactions", "source", "unknown")
            brokenV1("transactions", "account_id", 1234)
            brokenV1("transactions", "category_id", 2)
            brokenV1("transactions", "payee", 42)
            brokenV1("transactions", "external_id", "alipay:fp:拼接")
            brokenV1("transactions", "currencyCode", "USD")
            for (time in listOf("occurred_at", "created_at", "updated_at")) brokenV1("transactions", time, Long.MAX_VALUE)
            brokenV1("categories", "id", 2)
            brokenV1("accounts", "is_default", true)
            brokenV1("budgets", "year_month", "0000-11")
            brokenV1("budgets", "category_id", 2)
            brokenV1("payeeRules", "payee_keyword", "  ")
            brokenV1("payeeRules", "category_id", 100)
            brokenV1("payeeRules", "default_note", JSONObject.NULL)
            brokenV1("payeeRules", "created_at", "123")
            brokenV2("transactions", "order", "splitMode", "aa", unknown = true)
            brokenV2("transactions", "order", "category_id", "missing")
            brokenV2("transactions", "order", "category_id", "cat_inc_living")
            brokenV2("transactions", "back", "related_tx_id", "missing")
            brokenV2("transactions", "back", "related_tx_id", "income")
            brokenV2("transactions", "back", "related_tx_id", "cancelled")
            brokenV2("transactions", "fee", "related_tx_id", "order")
            brokenV2("transactions", "withdraw", "category_id", "cat_exp_food")
            brokenV2("transactions", "order", "status", "returned")
            brokenV2("transactions", "order", "record_version", 0)
            brokenV2("transactions", "order", "occurred_time_estimated", true)
            brokenV2("transactions", "order", "biz_date", "2026-02-30")
            brokenV2("transactions", "order", "biz_date", "1900-02-29")
            brokenV2("transactions", "order", "kind", "incomeX")
            for (amount in listOf("100", 10.5, true, 0, -10, JSONObject.NULL)) {
                brokenV2("transactions", "order", "amount_cents", amount)
            }
            brokenV2("transactions", "back", "amount_cents", 1201)
            // 每笔单看均小于原单，累计超额才应失败，分录金额与各自退款一致。
            val cumulative = JSONObject(text)
            cumulative.getJSONArray("transactions").put(
                JSONObject(cumulative.row("transactions", "back").toString()).put("id", "back2").put("amount_cents", 901),
            )
            cumulative.getJSONArray("accountEntries").put(
                JSONObject(cumulative.row("accountEntries", "back").toString()).put("id", "back2")
                    .put("transaction_id", "back2").put("delta_cents", 901),
            )
            reject(cumulative.toString())
            brokenV2("accountEntries", "pay", "account_id", "missing")
            brokenV2("accountEntries", "pay", "transaction_id", "missing")
            brokenV2("accountEntries", "pay", "delta_cents", 1200)
            brokenV2("accountEntries", "pay", "active", 0)
            brokenV2("accountEntries", "return", "role", "transfer_in")
            brokenV2("accountEntries", "receive", "entry_date", "2026-04-31")
            brokenV2("accountEntries", "old", "active", 1)
            brokenV2("accountEntries", "old", "delta_cents", 0)
            val pending = JSONObject(text)
            pending.row("accountEntries", "old").put("transaction_id", "delivery").put("active", 1).put("delta_cents", -250)
            reject(pending.toString())
            brokenV2("categories", "cat_exp_food", "archived", 2)
            brokenV2("accounts", "acc_bank", "id", "acc_wechat")
            brokenV2("budgets", "food", "category_id", "__total__")
            brokenV2("budgets", "food", "year_month", "2026-13")
            brokenV2("payeeRules", "income", "normalized_keyword", "Store")
            brokenV2("payeeRules", "expense", "category_id", "cat_inc_living")
            brokenV2("sourceLinks", "active", "source_kind", "unknown")
            brokenV2("sourceLinks", "active", "disposition", "superseded")
            brokenV2("sourceLinks", "active", "transaction_id", "missing")
            brokenV2("sourceLinks", "active", "row_index", 1)
            brokenV2("sourceLinks", "ignored", "external_business_id", "0000")
            val duplicate = JSONObject(text)
            duplicate.getJSONArray("sourceLinks").put(JSONObject(duplicate.row("sourceLinks", "active").toString())
                .put("id", "second").put("row_index", 10))
            reject(duplicate.toString())
            // 字符个数未超限，但 UTF-8 字节数已超过上限。
            val huge = "账".repeat((LedgerBackupConstants.MAX_BACKUP_BYTES / 3).toInt() + 1)
            assertTrue(engine.precheckBackupJson(huge).errors.single().message.contains("50 MiB"))
            reject(huge)
        }
    }

    @Test
    fun concurrentWriteBlocksCommitAndCancellationPreservesNewTransaction() {
        LedgerV2Database(file).use { db ->
            db.populate()
            val engine = LedgerBackupEngine(db)
            val text = engine.exportActiveLedgerJson().jsonContent
            val preview = engine.stageRestorePreview(text, "candidate")
            val outcome = LedgerWriteEngine(db).recordExpense(
                OperationContext("old", 1, "new", "payload"),
                RecordExpenseCommand(99, "acc_wechat", occurredAt = 1, bizDate = "2026-02-02", txId = "new"),
            )
            assertEquals(requireNotNull(preview.expectedCurrentRevision) + 1, outcome.revision)
            val afterWrite = engine.exportActiveLedgerJson(nowMs = 200)
            assertEquals(8491L, afterWrite.overview.verifiedTotalBalanceCents)
            assertEquals(99L, JSONObject(afterWrite.jsonContent).row("transactions", "new").getLong("amount_cents"))
            assertThrows(VersionConflictException::class.java) { engine.commitRestore(preview) }
            assertEquals(afterWrite, engine.exportActiveLedgerJson(nowMs = 200))
            assertTrue(engine.cancelRestore("candidate").discarded)
            val retry = engine.stageRestorePreview(text, "retry")
            assertEquals(99L, retry.balanceDiffCents)
            assertTrue(engine.cancelRestore(retry.candidateLedgerId).discarded)
            assertFalse(engine.cancelRestore("retry").discarded)
            assertNull(db.getLedgerMeta("retry"))
            assertEquals(afterWrite, engine.exportActiveLedgerJson(nowMs = 200))
            assertTrue(db.runForeignKeyCheck().isEmpty())
            assertEquals(listOf("ok"), db.runIntegrityCheck())
        }
    }

    @Test
    fun durablePreviewSurvivesReopenAndCompetingSwitchInvalidatesOldPreview() {
        val text = legacy().toString()
        val preview = LedgerV2Database(file).use { db ->
            val engine = LedgerBackupEngine(db)
            val first = engine.stageRestorePreview(text, "first")
            db.initializeActiveLedger("old")
            assertThrows(GenerationMismatchException::class.java) { engine.commitRestore(first) }
            assertTrue(engine.cancelRestore("first").discarded)
            assertThrows(LedgerValidationException::class.java) { engine.stageRestorePreview(text, "old") }
            assertThrows(LedgerValidationException::class.java) { engine.stageRestorePreview(text, " ") }
            engine.stageRestorePreview(text, "durable")
        }
        LedgerV2Database(file).use { db ->
            val engine = LedgerBackupEngine(db)
            val competing = engine.stageRestorePreview(text, "competing")
            assertEquals(LedgerStatus.STAGING, db.getLedgerMeta("durable")?.status)
            assertThrows(LedgerValidationException::class.java) { engine.commitRestore(preview.copy(readyToCommit = false)) }
            val committed = engine.commitRestore(preview)
            assertEquals("durable", committed.activeLedgerState.activeLedgerId)
            assertEquals("old", committed.previousLedgerId)
            assertThrows(GenerationMismatchException::class.java) { engine.commitRestore(competing) }
            assertThrows(LedgerValidationException::class.java) { engine.commitRestore(preview) }
            assertTrue(engine.cancelRestore("competing").discarded)
            assertEquals(committed.activeLedgerState, db.getActiveLedgerState())
        }
    }

    @Test
    fun changedCandidateAndPartialInsertCannotBecomeActive() {
        LedgerV2Database(file).use { db ->
            db.initializeActiveLedger("old")
            val engine = LedgerBackupEngine(db)
            val before = engine.exportActiveLedgerJson(nowMs = 42)
            val text = legacy().toString()
            val preview = engine.stageRestorePreview(text, "candidate")
            db.inWriteTransaction {
                it.execSQL("UPDATE accounts SET initial_balance_cents=0 WHERE ledger_id='candidate'")
            }
            assertThrows(LedgerValidationException::class.java) { engine.commitRestore(preview) }
            assertTrue(engine.cancelRestore("candidate").discarded)
            // 在最后一张表上模拟写入中断，验证前六表和候选元信息随外层事务一起回滚。
            db.inWriteTransaction {
                it.execSQL(
                    """CREATE TRIGGER fail_link BEFORE INSERT ON source_links
                       WHEN NEW.ledger_id='broken' BEGIN SELECT RAISE(ABORT,'interrupted'); END""",
                )
            }
            assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                engine.stageRestorePreview(text, "broken")
            }
            assertNull(db.getLedgerMeta("broken"))
            assertEquals(before, engine.exportActiveLedgerJson(nowMs = 42))
            assertTrue(db.runForeignKeyCheck().isEmpty())
        }
    }
}
