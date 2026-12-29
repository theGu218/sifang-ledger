package io.github.thegu218.sifang_ledger.bridge

import android.content.ComponentName
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.AutoCapturePrefs
import io.github.thegu218.sifang_ledger.MainActivity
import io.github.thegu218.sifang_ledger.NativeAutoDraft
import io.github.thegu218.sifang_ledger.NativeCategoryOption
import io.github.thegu218.sifang_ledger.NativeLedgerWriter
import io.github.thegu218.sifang_ledger.NativeParsedPayment
import io.github.thegu218.sifang_ledger.QuickCaptureTileService
import io.github.thegu218.sifang_ledger.ledger.LedgerReviewEngine
import io.github.thegu218.sifang_ledger.ledger.ReviewItemKind
import io.github.thegu218.sifang_ledger.ledger.ReviewItemStatus
import io.github.thegu218.sifang_ledger.ledger.SourceLinkDisposition
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * M4-0 桥接与封口验收。
 *
 * 所有样本账本只存在于 TemporaryFolder 临时目录，绝不触碰真实数据库路径；
 * 涉及全局偏好（v2 门禁）的用例在 finally 中还原，避免污染同进程其他测试类。
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerV2BridgeTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val legacy get() = File(folder.root, "old.db")
    private val v2 get() = File(folder.root, "v2.db")
    private val marker get() = File(folder.root, "marker.json")

    /** 2026-03-05 00:15（账本默认时区 Asia/Shanghai），用于构造稳定的样本业务日期。 */
    private val at = 1_772_640_900_000L

    private fun newBridge() = LedgerV2Bridge(legacy, v2, marker)

    @Suppress("UNCHECKED_CAST")
    private fun asMap(value: Any?): Map<String, Any?> = value as Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun asItems(value: Any?): List<Map<String, Any?>> = value as List<Map<String, Any?>>

    /** 断言桥接抛出携带指定错误码的结构化异常。 */
    private fun assertBridgeError(code: String, block: () -> Unit) {
        val error = assertThrows(BridgeCallException::class.java) { block() }
        assertEquals(code, error.code)
    }

    /** 场景 1：撤销待补账户支出后，来源凭据与待核对项必须立即封口并清空临时线索。 */
    @Test
    fun voidImmediatelyClosesMissingAccountAndSource() {
        newBridge().use { bridge ->
            val startup = asMap(bridge.dispatch("evaluateStartup"))
            assertEquals("fresh_initialized", startup["mode"])
            val ledgerId = asMap(startup["activeLedgerState"])["activeLedgerId"] as String

            // 摄入一条缺少扣款账户的账单支出：先挂待补账户，并开出 missing_account 待核对项。
            val ingest = asMap(
                bridge.dispatch(
                    "ingestClue",
                    mapOf(
                        "ledgerId" to ledgerId,
                        "expectedGeneration" to 1L,
                        "operationId" to "ingest-pending",
                        "sourceKind" to "bill_import",
                        "txKind" to "expense",
                        "amountCents" to 100L,
                        "occurredAt" to at,
                        "platform" to "wechat",
                        "externalBusinessId" to "00042",
                        "txId" to "pending",
                    ),
                ),
            )
            val ingestData = asMap(ingest["data"])
            assertEquals("posted_pending_account", ingestData["outcome"])
            assertEquals("pending", asMap(ingestData["transaction"])["id"])
            val reviewItem = asMap(ingestData["reviewItem"])
            assertEquals("missing_account", reviewItem["kind"])
            assertEquals("open", reviewItem["status"])
            val linksBefore = asItems(
                asMap(bridge.dispatch("listSourceLinksForTransaction", mapOf("transactionId" to "pending")))["data"],
            )
            assertEquals("active", linksBefore.single()["disposition"])

            // 撤销这笔待补账户支出。
            val voided = asMap(
                bridge.dispatch(
                    "voidTransaction",
                    mapOf(
                        "ledgerId" to ledgerId,
                        "expectedGeneration" to 1L,
                        "operationId" to "void-pending",
                        "transactionId" to "pending",
                        "expectedRecordVersion" to 1L,
                    ),
                ),
            )
            val voidedTx = asMap(asMap(voided["data"])["transaction"])
            assertEquals("voided", voidedTx["status"])
            assertEquals(2L, voidedTx["recordVersion"])
        }

        // 桥接关闭后直接核对落库结果：来源作废、待核对项被取代且临时线索清空。
        LedgerV2Database(v2).use { db ->
            val review = LedgerReviewEngine(db)
            assertEquals(
                SourceLinkDisposition.VOIDED,
                review.listSourceLinksForTransaction("pending").data.single().disposition,
            )
            assertTrue("撤销后不应再有待处理项", review.listReviewItems().data.isEmpty())
            val item = review.listReviewItems(status = null).data.single()
            assertEquals(ReviewItemKind.MISSING_ACCOUNT, item.kind)
            assertEquals(ReviewItemStatus.SUPERSEDED, item.status)
            assertNull("临时线索必须清空，反序列化后 clue 为 null", item.clue)
            assertEquals(2L, item.recordVersion)
            assertNotNull("裁决完成时间必须已写入", item.resolvedAt)
            db.readSnapshot { sql, _, _ ->
                sql.rawQuery("SELECT status, clue_json, record_version, resolved_at FROM review_items", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("superseded", c.getString(0))
                    assertEquals("", c.getString(1))
                    assertEquals(2L, c.getLong(2))
                    assertFalse(c.isNull(3))
                }
            }
        }
    }

    /** 场景 2：旧库待升级时启动门禁暂停，读写一律拦截，纯内存预检仍可用且不创建 v2 库。 */
    @Test
    fun startupGateBlocksReadAndWriteWhenUpgradePending() {
        // 构造一个真实的最小旧库文件，触发升级暂停门禁。
        SQLiteDatabase.openOrCreateDatabase(legacy, null).use { db ->
            db.execSQL("CREATE TABLE transactions(id INTEGER PRIMARY KEY, type TEXT, amount_cents INTEGER)")
        }
        newBridge().use { bridge ->
            val startup = asMap(bridge.dispatch("evaluateStartup"))
            assertEquals("upgrade_required_paused", startup["mode"])
            assertEquals(false, startup["formalWriteAllowed"])
            assertNull(startup["activeLedgerState"])
            assertEquals("upgrade_pending", asMap(startup["marker"])["stage"])

            // 升级暂停期间，只读查询与正式写入一律被门禁拦截。
            assertBridgeError(LedgerV2Bridge.ERROR_STARTUP_GATE_BLOCKED) {
                bridge.dispatch("queryAccounts")
            }
            assertBridgeError(LedgerV2Bridge.ERROR_STARTUP_GATE_BLOCKED) {
                bridge.dispatch(
                    "recordExpense",
                    mapOf(
                        "ledgerId" to "main_v2",
                        "expectedGeneration" to 1L,
                        "operationId" to "blocked-write",
                        "amountCents" to 100L,
                        "occurredAt" to at,
                    ),
                )
            }

            // 备份预检是纯内存校验：可以正常给出 valid=false，且绝不创建 v2 库。
            val report = asMap(bridge.dispatch("precheckBackupJson", mapOf("jsonText" to "这不是合法的备份 JSON")))
            assertEquals(false, report["valid"])
            assertTrue(asItems(report["diagnostics"]).isNotEmpty())
            assertFalse("升级暂停期间不得创建 v2.db", v2.exists())
        }
    }

    /** 场景 3：全新初始化后，管理 CRUD、幂等记账、编辑与只读查询全部经由桥接完成。 */
    @Test
    fun idempotentWritesManagementCrudAndQueriesThroughBridge() {
        newBridge().use { bridge ->
            val startup = asMap(bridge.dispatch("evaluateStartup"))
            assertEquals("fresh_initialized", startup["mode"])
            val state = asMap(startup["activeLedgerState"])
            val ledgerId = state["activeLedgerId"] as String
            val generation = state["switchGeneration"] as Long
            assertEquals(1L, generation)

            // 写操作统一携带账本、代次与操作编号；extra 中的同名键可覆盖默认值。
            fun write(method: String, operationId: String, vararg extra: Pair<String, Any?>): Map<String, Any?> {
                val args = linkedMapOf<String, Any?>(
                    "ledgerId" to ledgerId,
                    "expectedGeneration" to generation,
                    "operationId" to operationId,
                )
                for ((key, value) in extra) args[key] = value
                return asMap(bridge.dispatch(method, args))
            }

            fun read(method: String, vararg extra: Pair<String, Any?>): Map<String, Any?> =
                asMap(bridge.dispatch(method, mapOf(*extra)))

            fun accountOf(outcome: Map<String, Any?>): Map<String, Any?> = asMap(asMap(outcome["data"])["account"])
            fun categoryOf(outcome: Map<String, Any?>): Map<String, Any?> = asMap(asMap(outcome["data"])["category"])
            fun budgetOf(outcome: Map<String, Any?>): Map<String, Any?> = asMap(asMap(outcome["data"])["budget"])
            fun ruleOf(outcome: Map<String, Any?>): Map<String, Any?> = asMap(asMap(outcome["data"])["rule"])
            fun txOf(outcome: Map<String, Any?>): Map<String, Any?> = asMap(asMap(outcome["data"])["transaction"])

            // ---- 账户 CRUD 与保底校验 ----
            val created = write(
                "createAccount", "acc-create",
                "name" to "测试账户", "accountId" to "acc_test", "initialBalanceCents" to 5000L,
            )
            assertEquals(false, created["replayed"])
            val account = accountOf(created)
            assertEquals("acc_test", account["id"])
            assertEquals("测试账户", account["name"])
            assertEquals(5000L, account["initialBalanceCents"])
            assertEquals(false, account["archived"])

            val updated = accountOf(
                write(
                    "updateAccount", "acc-update",
                    "accountId" to "acc_test", "name" to "改名账户", "iconName" to "credit_card",
                    "colorValue" to 0xFF123456.toInt(), "initialBalanceCents" to 6000L, "sortOrder" to 9,
                ),
            )
            assertEquals("改名账户", updated["name"])
            assertEquals(6000L, updated["initialBalanceCents"])

            val balanced = accountOf(
                write("setAccountInitialBalance", "acc-balance", "accountId" to "acc_test", "initialBalanceCents" to 7000L),
            )
            assertEquals(7000L, balanced["initialBalanceCents"])

            // 负数期初余额一律拒绝。
            assertBridgeError(LedgerV2Bridge.ERROR_VALIDATION) {
                write("setAccountInitialBalance", "acc-negative", "accountId" to "acc_test", "initialBalanceCents" to -1L)
            }
            assertBridgeError(LedgerV2Bridge.ERROR_VALIDATION) {
                write("createAccount", "acc-create-negative", "name" to "负余额账户", "initialBalanceCents" to -100L)
            }

            // 停用后可恢复；随后清零期初余额，避免停用账户继续计入总余额。
            assertEquals(true, accountOf(write("archiveAccount", "acc-archive", "accountId" to "acc_test"))["archived"])
            assertEquals(
                false,
                accountOf(write("archiveAccount", "acc-restore", "accountId" to "acc_test", "archived" to false))["archived"],
            )
            write("setAccountInitialBalance", "acc-balance-zero", "accountId" to "acc_test", "initialBalanceCents" to 0L)

            // 停用其余账户后，最后一个可用账户不允许停用。
            for ((index, id) in listOf("acc_alipay", "acc_bank", "acc_campus", "acc_cash").withIndex()) {
                write("archiveAccount", "acc-archive-$index", "accountId" to id)
            }
            write("archiveAccount", "acc-archive-test", "accountId" to "acc_test")
            assertBridgeError(LedgerV2Bridge.ERROR_VALIDATION) {
                write("archiveAccount", "acc-archive-last", "accountId" to "acc_wechat")
            }
            val activeAccounts = asItems(read("queryAccounts")["data"])
            assertEquals(listOf("acc_wechat"), activeAccounts.map { it["id"] })
            assertEquals(6, asItems(read("queryAccounts", "includeArchived" to true)["data"]).size)

            // ---- 分类 CRUD 与同方向保底校验 ----
            val category = categoryOf(
                write("createCategory", "cat-create", "name" to "测试分类", "type" to "expense", "categoryId" to "cat_test"),
            )
            assertEquals("cat_test", category["id"])
            assertEquals("expense", category["type"])
            assertEquals(false, category["archived"])
            val renamedCategory = categoryOf(
                write(
                    "updateCategory", "cat-update",
                    "categoryId" to "cat_test", "name" to "改名分类", "iconName" to "category",
                    "colorValue" to 0xFF654321.toInt(), "sortOrder" to 50,
                ),
            )
            assertEquals("改名分类", renamedCategory["name"])
            assertEquals(true, categoryOf(write("archiveCategory", "cat-archive", "categoryId" to "cat_test"))["archived"])
            assertEquals(
                false,
                categoryOf(write("archiveCategory", "cat-restore", "categoryId" to "cat_test", "archived" to false))["archived"],
            )

            // 停用同方向其余分类后，最后一个支出分类不允许停用。
            val otherExpenseCategories = listOf(
                "cat_exp_snack", "cat_exp_shopping", "cat_exp_transport", "cat_exp_study",
                "cat_exp_entertainment", "cat_exp_dorm", "cat_exp_medical", "cat_exp_other",
            )
            for ((index, id) in otherExpenseCategories.withIndex()) {
                write("archiveCategory", "cat-archive-$index", "categoryId" to id)
            }
            write("archiveCategory", "cat-archive-test", "categoryId" to "cat_test")
            assertBridgeError(LedgerV2Bridge.ERROR_VALIDATION) {
                write("archiveCategory", "cat-archive-last", "categoryId" to "cat_exp_food")
            }
            val activeCategories = asItems(read("queryCategories")["data"])
            assertEquals(6, activeCategories.size)
            assertEquals(listOf("cat_exp_food"), activeCategories.filter { it["type"] == "expense" }.map { it["id"] })
            assertEquals(15, asItems(read("queryCategories", "includeArchived" to true)["data"]).size)

            // ---- 预算新增、查询、覆盖与删除 ----
            val budget = budgetOf(
                write(
                    "upsertBudget", "budget-create",
                    "yearMonth" to "2026-03", "categoryId" to "cat_exp_food",
                    "amountCents" to 100000L, "budgetId" to "budget-food",
                ),
            )
            assertEquals("budget-food", budget["id"])
            assertEquals(100000L, budget["amountCents"])
            assertEquals(false, budget["isTotalBudget"])
            assertEquals(100000L, asItems(read("queryBudgets", "yearMonth" to "2026-03")["data"]).single()["amountCents"])
            val budgetUpserted = budgetOf(
                write("upsertBudget", "budget-upsert", "yearMonth" to "2026-03", "categoryId" to "cat_exp_food", "amountCents" to 200000L),
            )
            assertEquals("budget-food", budgetUpserted["id"])
            assertEquals(200000L, budgetUpserted["amountCents"])
            val budgetDeleted = asMap(
                write("deleteBudget", "budget-delete", "yearMonth" to "2026-03", "categoryId" to "cat_exp_food")["data"],
            )
            assertEquals(true, budgetDeleted["deleted"])
            assertTrue(asItems(read("queryBudgets", "yearMonth" to "2026-03")["data"]).isEmpty())

            // ---- 私人规则新增、分类预览命中与删除 ----
            val rule = ruleOf(
                write(
                    "upsertPayeeRule", "rule-create",
                    "direction" to "expense", "payeeKeyword" to "测试咖啡店",
                    "categoryId" to "cat_exp_food", "defaultNote" to "常去的店",
                ),
            )
            val ruleId = rule["id"] as String
            assertEquals("expense", rule["direction"])
            assertEquals("测试咖啡店", rule["normalizedKeyword"])
            val preview = asMap(read("classifyPreview", "direction" to "expense", "payee" to "测试咖啡店")["data"])
            assertEquals("cat_exp_food", preview["categoryId"])
            assertEquals("PERSONAL_RULE_EXACT", preview["source"])
            assertEquals(ruleId, preview["matchedRuleId"])
            assertEquals("测试咖啡店", preview["matchedKeyword"])
            assertEquals("常去的店", preview["suggestedDefaultNote"])
            assertEquals(true, asMap(write("deletePayeeRule", "rule-delete", "ruleId" to ruleId)["data"])["deleted"])
            assertTrue(asItems(read("queryPayeeRules")["data"]).isEmpty())

            // ---- 记支出：幂等重放、载荷冲突与代次过期 ----
            val expenseArgs = arrayOf<Pair<String, Any?>>(
                "amountCents" to 1200L,
                "accountId" to "acc_wechat",
                "categoryId" to "cat_exp_food",
                "occurredAt" to at,
                "bizDate" to "2026-03-05",
                "payee" to "一食堂",
                "note" to "午餐",
                "txId" to "tx-lunch",
            )
            val lunch = write("recordExpense", "op-lunch", *expenseArgs)
            assertEquals(false, lunch["replayed"])
            val lunchRevision = lunch["revision"] as Long
            val lunchTx = txOf(lunch)
            assertEquals("tx-lunch", lunchTx["id"])
            assertEquals("posted", lunchTx["status"])
            assertEquals(1L, lunchTx["recordVersion"])
            assertEquals(-1200L, asItems(asMap(lunch["data"])["entries"]).single()["deltaCents"])

            // 同操作编号同载荷：命中回执，重放不提升修订号。
            val replay = write("recordExpense", "op-lunch", *expenseArgs)
            assertEquals(true, replay["replayed"])
            assertEquals(lunchRevision, replay["revision"])
            assertEquals(lunchTx, txOf(replay))

            // 同操作编号不同载荷：幂等冲突。
            assertBridgeError(LedgerV2Bridge.ERROR_IDEMPOTENCY_CONFLICT) {
                write(
                    "recordExpense", "op-lunch",
                    "amountCents" to 1300L, "accountId" to "acc_wechat", "occurredAt" to at,
                )
            }
            // 过期代次：拒绝写入。
            assertBridgeError(LedgerV2Bridge.ERROR_GENERATION_MISMATCH) {
                bridge.dispatch(
                    "recordExpense",
                    mapOf(
                        "ledgerId" to ledgerId,
                        "expectedGeneration" to generation + 1,
                        "operationId" to "op-stale-generation",
                        "amountCents" to 100L,
                        "occurredAt" to at,
                    ),
                )
            }

            // ---- 编辑交易：缺失键保留原值，显式 null 清空分类，过期版本冲突 ----
            val edited = txOf(
                write(
                    "editTransaction", "op-edit-note",
                    "transactionId" to "tx-lunch", "expectedRecordVersion" to 1L, "note" to "改装备注",
                ),
            )
            assertEquals("改装备注", edited["note"])
            assertEquals("一食堂", edited["payee"])
            assertEquals(1200L, edited["amountCents"])
            assertEquals("cat_exp_food", edited["categoryId"])
            assertEquals("2026-03-05", edited["bizDate"])
            assertEquals(2L, edited["recordVersion"])

            val cleared = txOf(
                write(
                    "editTransaction", "op-clear-category",
                    "transactionId" to "tx-lunch", "expectedRecordVersion" to 2L, "categoryId" to null,
                ),
            )
            assertNull("显式传入 null 必须清空分类", cleared["categoryId"])
            assertEquals("改装备注", cleared["note"])
            assertEquals("一食堂", cleared["payee"])
            assertEquals(3L, cleared["recordVersion"])

            assertBridgeError(LedgerV2Bridge.ERROR_VERSION_CONFLICT) {
                write(
                    "editTransaction", "op-stale-version",
                    "transactionId" to "tx-lunch", "expectedRecordVersion" to 1L, "note" to "过期编辑",
                )
            }

            // 第二笔支出用于多条件筛选与汇总核对。
            write(
                "recordExpense", "op-dinner",
                "amountCents" to 800L, "accountId" to "acc_wechat", "categoryId" to "cat_exp_food",
                "occurredAt" to at + 86_400_000L, "bizDate" to "2026-03-06", "payee" to "二食堂", "txId" to "tx-dinner",
            )

            // ---- 只读查询：多条件筛选、月报、同期对比与账户总览 ----
            val page = read(
                "queryTransactions",
                "kinds" to listOf("expense"),
                "startDate" to "2026-03-01",
                "endDate" to "2026-03-31",
                "accountId" to "acc_wechat",
            )
            assertEquals(ledgerId, page["ledgerId"])
            assertEquals(1L, page["switchGeneration"])
            assertEquals("Asia/Shanghai", page["timezoneId"])
            val pageData = asMap(page["data"])
            assertEquals(2, pageData["filteredCount"])
            assertEquals(2000L, pageData["filteredExpenseNetCents"])
            assertEquals(0L, pageData["filteredIncomeCents"])
            assertEquals(
                setOf("tx-lunch", "tx-dinner"),
                asItems(pageData["items"]).map { asMap(it["transaction"])["id"] }.toSet(),
            )

            val byKeyword = asMap(read("queryTransactions", "keyword" to "一食堂")["data"])
            assertEquals(1, byKeyword["filteredCount"])
            assertEquals("tx-lunch", asMap(asItems(byKeyword["items"]).single()["transaction"])["id"])

            val uncategorized = asMap(read("queryTransactions", "uncategorizedOnly" to true)["data"])
            assertEquals(1, uncategorized["filteredCount"])
            assertEquals("tx-lunch", asMap(asItems(uncategorized["items"]).single()["transaction"])["id"])

            val byCategory = asMap(read("queryTransactions", "categoryId" to "cat_exp_food")["data"])
            assertEquals(listOf("tx-dinner"), asItems(byCategory["items"]).map { asMap(it["transaction"])["id"] })

            val byIds = asMap(read("queryTransactions", "txIds" to listOf("tx-dinner"))["data"])
            assertEquals(1, byIds["filteredCount"])

            val summary = asMap(read("queryMonthlySummary", "yearMonth" to "2026-03")["data"])
            assertEquals(2000L, summary["grossExpenseCents"])
            assertEquals(2000L, summary["netExpenseCents"])
            assertEquals(0L, summary["ordinaryIncomeCents"])
            assertEquals(2, summary["expenseCount"])
            assertEquals(2, asItems(summary["expenseDetails"]).size)
            assertFalse(asItems(summary["categories"]).isEmpty())
            assertFalse(asItems(summary["merchants"]).isEmpty())
            val daily = asItems(summary["dailyExpenses"])
            assertEquals(listOf("2026-03-05", "2026-03-06"), daily.map { it["date"] })
            assertEquals(1200L, daily[0]["grossExpenseCents"])
            assertEquals(0L, daily[0]["refundedExpenseCents"])
            assertEquals(1200L, daily[0]["netExpenseCents"])
            assertEquals(1, daily[0]["expenseCount"])
            assertEquals(800L, daily[1]["netExpenseCents"])
            assertEquals(1, daily[1]["expenseCount"])

            val comparison = asMap(read("queryMonthToDateComparison", "asOfDate" to "2026-03-06")["data"])
            assertEquals(2000L, comparison["currentNetExpenseCents"])
            assertEquals(0L, comparison["previousNetExpenseCents"])
            assertEquals(2000L, comparison["deltaCents"])
            assertEquals(false, comparison["daysDiffer"])
            assertEquals(false, comparison["hasComparisonData"])

            val overview = asMap(read("queryAccountOverview", "asOfDate" to "2026-03-31")["data"])
            val wechat = asItems(overview["accounts"]).single()
            assertEquals("acc_wechat", asMap(wechat["account"])["id"])
            assertEquals(-2000L, wechat["balanceCents"])
            assertEquals(-2000L, overview["verifiedTotalBalanceCents"])
            assertEquals(0L, overview["pendingExpenseTotalCents"])
            assertEquals(0, overview["pendingExpenseCount"])
            assertEquals(0L, overview["inTransitTotalCents"])
            assertEquals(0, overview["inTransitCount"])
        }
    }

    /** 场景 4：导出后新增再恢复，代次升至 2，标记同步，重开桥接只见导出时的一笔。 */
    @Test
    fun backupExportStageAndCommitSyncsMarkerAndGeneration() {
        val exportedJson = newBridge().use { bridge ->
            val startup = asMap(bridge.dispatch("evaluateStartup"))
            assertEquals("fresh_initialized", startup["mode"])
            val state = asMap(startup["activeLedgerState"])
            val ledgerId = state["activeLedgerId"] as String
            assertEquals(1L, state["switchGeneration"])

            fun write(method: String, operationId: String, vararg extra: Pair<String, Any?>): Map<String, Any?> {
                val args = linkedMapOf<String, Any?>(
                    "ledgerId" to ledgerId,
                    "expectedGeneration" to 1L,
                    "operationId" to operationId,
                )
                for ((key, value) in extra) args[key] = value
                return asMap(bridge.dispatch(method, args))
            }

            // 先记一笔并导出，作为恢复基线。
            write(
                "recordExpense", "op-export",
                "amountCents" to 1200L, "accountId" to "acc_wechat", "categoryId" to "cat_exp_food",
                "occurredAt" to at, "payee" to "导出样本", "txId" to "tx-export",
            )
            val export = asMap(bridge.dispatch("exportActiveLedgerJson"))
            assertEquals(ledgerId, export["ledgerId"])
            assertEquals(1L, export["switchGeneration"])
            assertEquals(1, asMap(export["overview"])["transactionCount"])
            val json = export["jsonContent"] as String

            // 导出后再记一笔：恢复预览必须看到现账与备份的差异。
            write(
                "recordExpense", "op-after",
                "amountCents" to 300L, "accountId" to "acc_wechat", "categoryId" to "cat_exp_food",
                "occurredAt" to at + 60_000L, "payee" to "导出后新增", "txId" to "tx-after",
            )
            val preview = asMap(
                bridge.dispatch("stageRestorePreview", mapOf("jsonText" to json, "candidateLedgerId" to "restore_candidate")),
            )
            assertEquals("restore_candidate", preview["candidateLedgerId"])
            assertEquals(true, preview["readyToCommit"])
            assertEquals(1, asMap(preview["backupOverview"])["transactionCount"])
            assertEquals(2, asMap(preview["currentOverview"])["transactionCount"])
            // 备份余额 -1200，现账余额 -1500，差值 = 备份 - 现账 = 300。
            assertEquals(300L, preview["balanceDiffCents"])

            val commit = asMap(bridge.dispatch("commitRestore", mapOf("candidateLedgerId" to "restore_candidate")))
            assertEquals(2L, asMap(commit["activeLedgerState"])["switchGeneration"])
            assertEquals("restore_candidate", commit["restoredLedgerId"])
            assertEquals(ledgerId, commit["previousLedgerId"])
            assertEquals(1, asMap(commit["overview"])["transactionCount"])

            // 再预演一次并取消，验证隔离候选可以被安全丢弃。
            val cancelPreview = asMap(
                bridge.dispatch("stageRestorePreview", mapOf("jsonText" to json, "candidateLedgerId" to "restore_cancel")),
            )
            assertEquals(true, cancelPreview["readyToCommit"])
            val cancel = asMap(bridge.dispatch("cancelRestore", mapOf("candidateLedgerId" to "restore_cancel")))
            assertEquals(true, cancel["discarded"])
            json
        }

        // 重开全新桥接：标记与代次已同步，交易恢复为导出时的一笔。
        newBridge().use { reopened ->
            val startup = asMap(reopened.dispatch("evaluateStartup"))
            assertEquals("active_v2_ready", startup["mode"])
            val state = asMap(startup["activeLedgerState"])
            assertEquals("restore_candidate", state["activeLedgerId"])
            assertEquals(2L, state["switchGeneration"])
            assertEquals(2L, asMap(startup["marker"])["switchGeneration"])
            // 重开后再次导出：账本指针、代次与交易笔数都应为恢复后的状态。
            val reExport = asMap(reopened.dispatch("exportActiveLedgerJson"))
            assertEquals("restore_candidate", reExport["ledgerId"])
            assertEquals(2L, reExport["switchGeneration"])
            assertEquals(1, asMap(reExport["overview"])["transactionCount"])
            // 恢复后的交易明细必须与导出基线完全一致（导出时刻不同，只比对交易段）。
            assertEquals(
                JSONObject(exportedJson).getJSONArray("transactions").toString(),
                JSONObject(reExport["jsonContent"] as String).getJSONArray("transactions").toString(),
            )
            val page = asMap(asMap(reopened.dispatch("queryTransactions"))["data"])
            assertEquals(1, page["filteredCount"])
            assertEquals("tx-export", asMap(asItems(page["items"]).single()["transaction"])["id"])
        }
    }

    /** 场景 5：v2 门禁接管后，即使旧库存在，旧直写通道也在触碰数据库前就被封口。 */
    @Test
    fun legacyWriterBlockedWhenV2GateActive() {
        // 测试类路径未引入 androidx.test:core，用 Robolectric 应用上下文等效替代 ApplicationProvider。
        val ctx: Context = RuntimeEnvironment.getApplication()
        val prevDbPath = AutoCapturePrefs.getDbPath(ctx)
        SQLiteDatabase.openOrCreateDatabase(legacy, null).use { db ->
            db.execSQL("CREATE TABLE categories(id INTEGER PRIMARY KEY, name TEXT, type TEXT, color_value INTEGER, sort_order INTEGER)")
            db.execSQL("CREATE TABLE accounts(id INTEGER PRIMARY KEY, name TEXT, sort_order INTEGER)")
            db.execSQL("CREATE TABLE payee_rules(id INTEGER PRIMARY KEY, payee_keyword TEXT, category_id INTEGER, default_note TEXT, created_at INTEGER)")
            db.execSQL("CREATE TABLE transactions(id INTEGER PRIMARY KEY, type TEXT, amount_cents INTEGER, category_id INTEGER, account_id INTEGER, payee TEXT, note TEXT, occurred_at INTEGER, source TEXT, external_id TEXT, created_at INTEGER, updated_at INTEGER)")
            db.execSQL("INSERT INTO categories VALUES(1, '餐饮', 'expense', -1671742, 1)")
            db.execSQL("INSERT INTO accounts VALUES(1, '微信', 1)")
        }
        val payment = NativeParsedPayment(
            platformCode = "wechat",
            platformLabel = "微信",
            preferredAccountName = "微信",
            typeCode = "expense",
            amountCents = 1200L,
            payee = "测试商户",
        )
        val draft = NativeAutoDraft(
            payment = payment,
            categories = listOf(NativeCategoryOption(1L, "餐饮", 0xFFE67E22.toInt())),
            suggestedCategoryId = 1L,
            classifyReason = "内置词典",
            accountId = 1L,
            accountName = "微信",
        )
        try {
            AutoCapturePrefs.setDbPath(ctx, legacy.absolutePath)
            // 先确认门禁关闭时旧草稿构建可读通，证明后续拦截确由 v2 门禁触发。
            AutoCapturePrefs.setV2GateActive(ctx, false)
            assertNotNull(NativeLedgerWriter.buildDraft(ctx, payment))

            AutoCapturePrefs.setV2GateActive(ctx, true)
            assertTrue(AutoCapturePrefs.isV2GateActive(ctx))
            assertTrue(AutoCapturePrefs.isLegacyWriterBlocked(ctx))
            // 门禁接管后，草稿构建与直写保存都必须拒绝。
            assertNull(NativeLedgerWriter.buildDraft(ctx, payment))
            assertFalse(NativeLedgerWriter.saveTransaction(ctx, draft, 1L, false))
        } finally {
            // 无论断言成败都还原门禁与数据库路径，避免污染同进程其他测试类。
            AutoCapturePrefs.setV2GateActive(ctx, false)
            AutoCapturePrefs.setDbPath(ctx, prevDbPath)
        }
        assertFalse(AutoCapturePrefs.isV2GateActive(ctx))
    }

    /** 场景 6：磁贴 Intent 必须直达 MainActivity 的相册选图识图入口。 */
    @Test
    fun quickCaptureTileIntentTargetsQuickPickImage() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val intent = QuickCaptureTileService.buildQuickPickIntent(ctx)
        assertEquals(MainActivity.ACTION_QUICK_PICK_IMAGE, intent.action)
        assertTrue(intent.getBooleanExtra(MainActivity.EXTRA_QUICK_PICK_IMAGE, false))
        assertEquals(ComponentName(ctx, MainActivity::class.java), intent.component)
    }

    /** 场景 7：未知方法必须抛出结构化 UNKNOWN_METHOD 错误。 */
    @Test
    fun unknownMethodReturnsStructuredError() {
        newBridge().use { bridge ->
            assertBridgeError(LedgerV2Bridge.ERROR_UNKNOWN_METHOD) {
                bridge.dispatch("不存在的桥接方法")
            }
        }
    }
}