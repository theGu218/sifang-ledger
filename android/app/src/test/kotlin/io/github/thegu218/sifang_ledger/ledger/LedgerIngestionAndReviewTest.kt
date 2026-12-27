package io.github.thegu218.sifang_ledger.ledger

import android.database.sqlite.SQLiteException
import io.github.thegu218.sifang_ledger.storage.EntryRole
import io.github.thegu218.sifang_ledger.storage.LedgerV2Database
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_BANK
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.ACC_WECHAT
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_FOOD
import io.github.thegu218.sifang_ledger.storage.LedgerV2DefaultSeed.CAT_EXP_OTHER
import io.github.thegu218.sifang_ledger.storage.LedgerV2Transaction
import io.github.thegu218.sifang_ledger.storage.LedgerV2WriteOutcome
import io.github.thegu218.sifang_ledger.storage.LedgerValidationException
import io.github.thegu218.sifang_ledger.storage.OperationContext
import io.github.thegu218.sifang_ledger.storage.TxKind
import io.github.thegu218.sifang_ledger.storage.TxStatus
import io.github.thegu218.sifang_ledger.storage.VersionConflictException
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 用独立的 SQLite 文件交叉核对摄入回执、正式账、分录与核对状态。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerIngestionAndReviewTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val file get() = File(folder.root, "reconcile.db")
    private lateinit var store: LedgerV2Database
    private val db get() = store.writableDatabase()
    private val review get() = LedgerReviewEngine(store)
    private val ingestion get() = LedgerIngestionEngine(store)
    private val revision get() = store.getLedgerMeta("a")!!.revision
    private val month get() = LedgerQueryEngine(store).queryMonthlySummary("2026-03").data
    private val openItems get() = review.listReviewItems().data
    private val at = 1_772_640_900_000L // 上海时间 3 月 5 日 00:15
    private val manual = IngestClueCommand(
        ClueSourceKind.MANUAL, txKind = TxKind.EXPENSE, amountCents = 2_000L, occurredAt = at,
        accountId = ACC_BANK, payee = "校门口的外卖",
    )
    private val bill = manual.copy(
        sourceKind = ClueSourceKind.BILL_IMPORT, platform = "wechat", platformAccountScope = "user-a",
        occurredAt = at + 60_000L, payee = "甲餐饮有限公司", fileFingerprint = "march", rowIndex = 5,
    )
    private val lunch = manual.copy(amountCents = 800L, payee = "一食堂")
    private val first = bill.copy(
        amountCents = 800L, payee = "一食堂", externalBusinessId = "000801", fileFingerprint = "", rowIndex = null,
    )
    private val second = first.copy(externalBusinessId = "000802", occurredAt = at + 90_000L)

    @Before
    fun openLedger() {
        store = LedgerV2Database(file)
        store.initializeActiveLedger("a")
    }

    /** 每条终态都直接查库，防止读接口隐藏了仍存于磁盘的载荷。 */
    @After
    fun checkPrivacyAndClose() {
        try {
            db.rawQuery("SELECT clue_json, resolved_at, record_version FROM review_items WHERE status != 'open'", null)
                .use { rows ->
                    while (rows.moveToNext()) {
                        assertEquals("", rows.getString(0))
                        assertTrue(rows.getLong(1) > 0L)
                        assertEquals(2L, rows.getLong(2))
                    }
                }
            assertEquals(listOf("ok"), store.runIntegrityCheck())
            assertTrue(store.runForeignKeyCheck().isEmpty())
        } finally {
            store.close()
        }
    }

    private fun reopen() {
        store.close()
        store = LedgerV2Database(file)
    }

    private fun ctx(id: String) = OperationContext("a", 1L, id, "hash-$id")
    private fun ingest(id: String, cmd: IngestClueCommand) = ingestion.ingestClue(ctx(id), cmd).data
    private fun count(table: String, where: String = "1") =
        db.rawQuery("SELECT COUNT(*) FROM $table WHERE $where", null).use {
            assertTrue(it.moveToFirst())
            it.getInt(0)
        }

    private fun queued(id: String, cmd: IngestClueCommand, kind: ReviewItemKind): LedgerV2ReviewItem {
        val result = ingest(id, cmd)
        assertEquals(IngestionOutcomeKind.QUEUED_FOR_REVIEW, result.outcome)
        val replay = ingestion.ingestClue(ctx(id), cmd)
        assertTrue(replay.replayed)
        assertEquals(result, replay.data)
        val item = openItems.single { it.id == result.reviewItem!!.id }
        assertEquals(result.reviewItem, item)
        assertEquals(kind, item.kind)
        assertEquals(ReviewItemStatus.OPEN, item.status)
        assertEquals(1L, item.recordVersion)
        assertNull(item.resolvedAt)
        return item
    }

    private fun assertBank(delta: Long, entries: Int) {
        val overview = LedgerQueryEngine(store).queryAccountOverview("2026-03-31").data
        val bank = overview.accounts.single { it.account.id == ACC_BANK }
        assertEquals(delta, bank.balanceCents)
        assertEquals(entries, bank.activeEntryCount)
        assertEquals(entries, count("account_entries", "active = 1"))
    }

    private fun assertReimport(txId: String, total: Long) {
        val before = revision
        val result = ingest("reimport", bill)
        assertEquals(IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, result.outcome)
        assertEquals(txId, result.transaction!!.id)
        assertEquals(txId, result.sourceLink!!.transactionId)
        assertEquals(before, revision)
        val receipt = "operation_id = 'reimport' AND status = 'no_op' AND result_tx_id IS NULL"
        assertEquals(1, count("operation_receipts", receipt))
        assertEquals(total, month.netExpenseCents)
        assertTrue(openItems.isEmpty())
    }

    @Test
    fun t06SameAfterReopenAssignsOriginalDebitOnlyOnce() {
        val pending = ingest("manual", manual.copy(accountId = null))
        assertEquals(IngestionOutcomeKind.POSTED_PENDING_ACCOUNT, pending.outcome)
        val tx = pending.transaction!!
        val item = queued("bill", bill, ReviewItemKind.SUSPECTED_DUPLICATE)
        assertEquals(2_000L, month.netExpenseCents)
        assertBank(0L, 0)
        assertEquals(listOf(tx.id), item.candidateTxIds)
        assertEquals(tx.id, item.primaryTxId)
        assertEquals(1, openItems.count { it.kind == ReviewItemKind.SUSPECTED_DUPLICATE })
        reopen()
        val restored = openItems.single { it.id == item.id }
        assertEquals(item, restored)
        val clue = restored.clue!!
        assertEquals(bill.payee, clue.payee)
        assertEquals(bill.amountCents, clue.amountCents)
        assertEquals(bill.occurredAt, clue.occurredAt)
        assertEquals(bill.fileFingerprint, clue.fileFingerprint)
        assertEquals(bill.rowIndex, clue.rowIndex)

        val cmd = ResolveAsSameCommand(
            item.id, item.recordVersion, tx.id, tx.recordVersion, assignAccountId = ACC_BANK,
            chosenCategoryId = FieldPatch.Set(CAT_EXP_OTHER), chosenPayee = FieldPatch.Set("小店"),
            chosenNote = FieldPatch.Set("已核实"), rememberRule = PayeeRuleUpsertDraft("小店", CAT_EXP_OTHER),
        )
        assertThrows(VersionConflictException::class.java) {
            review.resolveAsSame(ctx("stale"), cmd.copy(expectedTargetTxVersion = tx.recordVersion + 1))
        }
        assertEquals(item, openItems.single { it.id == item.id })
        assertBank(0L, 0)
        val saved = review.resolveAsSame(ctx("same"), cmd)
        val merged = saved.data.transaction!!
        assertEquals(TxStatus.POSTED, merged.status)
        assertEquals(tx.recordVersion + 1, merged.recordVersion)
        assertEquals(CAT_EXP_OTHER, merged.categoryId)
        assertEquals("小店", merged.payee)
        assertEquals("已核实", merged.note)
        assertEquals("wechat", merged.platform)
        assertTrue(listOf("category", "payee", "note").all { it in merged.manualOverrides })
        assertEquals(1, count("payee_rules"))
        assertEquals(ReviewItemStatus.RESOLVED_SAME, saved.data.reviewItem.status)
        assertEquals(tx.id, review.listReviewItems(ReviewItemStatus.SUPERSEDED).data.single().primaryTxId)
        assertEquals(saved.copy(replayed = true), review.resolveAsSame(ctx("same"), cmd))
        assertReimport(tx.id, 2_000L)
        assertBank(-2_000L, 1)
        assertEquals(1, count("account_entries", "entry_at = $at AND entry_date = '2026-03-05'"))
    }

    @Test
    fun t06SecondOpenClueForSameFileCanStillBindItsBusinessId() {
        val tx = ingest("manual", manual).transaction!!
        val withoutId = queued("bill", bill, ReviewItemKind.SUSPECTED_DUPLICATE)
        val numbered = bill.copy(externalBusinessId = "000801")
        val withId = queued("numbered", numbered, ReviewItemKind.SUSPECTED_DUPLICATE)
        same(withoutId, tx)
        val current = month.expenseDetails.single().transaction
        review.resolveAsSame(ctx("sameAgain"), ResolveAsSameCommand(withId.id, 1L, tx.id, current.recordVersion))
        val notification = numbered.copy(
            sourceKind = ClueSourceKind.NOTIFICATION, fileFingerprint = "", rowIndex = null, occurredAt = at + 600_000L,
        )
        assertEquals(tx.id, ingest("notice", notification).transaction!!.id)
        assertReimport(tx.id, 2_000L)
        assertBank(-2_000L, 1)
    }

    @Test
    fun t06SeparatePostsSecondExpenseAndRemembersTheRow() {
        ingest("manual", manual)
        val item = queued("bill", bill, ReviewItemKind.SUSPECTED_DUPLICATE)
        assertEquals(2_000L, month.netExpenseCents)
        assertBank(-2_000L, 1)
        val result = review.resolveAsSeparate(
            ctx("separate"), ResolveAsSeparateCommand(item.id, item.recordVersion, payee = "乙店", txId = "extra"),
        ).data
        assertEquals(ReviewItemStatus.RESOLVED_SEPARATE, result.reviewItem.status)
        assertEquals("extra", result.reviewItem.primaryTxId)
        assertEquals("乙店", result.transaction!!.payee)
        assertReimport("extra", 4_000L)
        assertBank(-4_000L, 2)
    }

    private fun same(item: LedgerV2ReviewItem, tx: LedgerV2Transaction) {
        review.resolveAsSame(
            ctx("same"), ResolveAsSameCommand(item.id, item.recordVersion, tx.id, tx.recordVersion),
        )
    }

    private fun assertTwoLunches() {
        assertEquals(2, month.expenseCount)
        assertEquals(1_600L, month.netExpenseCents)
        assertBank(-1_600L, 2)
        assertTrue(openItems.isEmpty())
        val numbers = month.expenseDetails.map { detail ->
            review.listSourceLinksForTransaction(detail.transaction.id).data
                .single { it.externalBusinessId.isNotEmpty() }.externalBusinessId
        }
        assertEquals(listOf("000801", "000802"), numbers.sorted())
    }

    @Test
    fun t07ManualFirstRejectsDoubleMatchAndRollsBackOnStaleSecondItem() {
        val tx = ingest("manual", lunch).transaction!!
        val a = queued("first", first, ReviewItemKind.SUSPECTED_DUPLICATE)
        val b = queued("second", second, ReviewItemKind.SUSPECTED_DUPLICATE)
        val match = GroupPairingAssignment(a.id, a.recordVersion, tx.id, tx.recordVersion)
        val separate = GroupPairingAssignment(b.id, b.recordVersion, null)
        val before = review.listReviewItems()
        assertThrows(LedgerValidationException::class.java) {
            review.resolveGroupPairing(ctx("empty"), ResolveGroupPairingCommand(emptyList()))
        }
        assertThrows(LedgerValidationException::class.java) {
            review.resolveGroupPairing(ctx("duplicate"), ResolveGroupPairingCommand(listOf(separate, separate)))
        }
        val doubleMatch = ResolveGroupPairingCommand(listOf(match, match.copy(reviewItemId = b.id)))
        val error = assertThrows(LedgerValidationException::class.java) {
            review.resolveGroupPairing(ctx("double"), doubleMatch)
        }
        assertEquals("一条已有记录最多只能匹配一笔交易", error.message)
        assertThrows(VersionConflictException::class.java) {
            review.resolveGroupPairing(
                ctx("stale"), ResolveGroupPairingCommand(listOf(match, separate.copy(expectedReviewVersion = 2L))),
            )
        }
        assertEquals(before, review.listReviewItems())
        assertEquals(tx, month.expenseDetails.single().transaction)
        assertEquals(1, count("source_links"))
        assertEquals(3, count("operation_receipts"))
        val command = ResolveGroupPairingCommand(listOf(match, separate))
        val saved = review.resolveGroupPairing(ctx("group"), command)
        assertEquals(before.revision + 1, saved.revision)
        assertEquals(
            listOf(ReviewItemStatus.RESOLVED_SAME, ReviewItemStatus.RESOLVED_SEPARATE),
            saved.data.resolutions.map { it.reviewItem.status },
        )
        assertEquals(saved.copy(replayed = true), review.resolveGroupPairing(ctx("group"), command))
        assertTwoLunches()
    }

    @Test
    fun t07SeparateConfirmationsCannotBindTwoOrdersToOneManualEntry() {
        val tx = ingest("manual", lunch).transaction!!
        val a = queued("first", first, ReviewItemKind.SUSPECTED_DUPLICATE)
        val b = queued("second", second, ReviewItemKind.SUSPECTED_DUPLICATE)
        same(a, tx)
        val current = month.expenseDetails.single().transaction
        assertThrows(LedgerValidationException::class.java) {
            review.resolveAsSame(ctx("again"), ResolveAsSameCommand(b.id, 1L, tx.id, current.recordVersion))
        }
        assertEquals(b, openItems.single())
        review.resolveAsSeparate(ctx("other"), ResolveAsSeparateCommand(b.id, b.recordVersion))
        assertTwoLunches()
    }

    @Test
    fun t07BillsFirstOfferTwoCandidatesAndOnlyMergeWithChosenOne() {
        val a = ingest("first", first.copy(externalBusinessId = " 000801 ")).transaction!!
        val b = ingest("second", second).transaction!!
        val item = queued("manual", lunch, ReviewItemKind.SUSPECTED_DUPLICATE)
        assertEquals(setOf(a.id, b.id), item.candidateTxIds.toSet())
        assertEquals(item.candidateTxIds.first(), item.primaryTxId)
        same(item, b)
        assertEquals(2, review.listSourceLinksForTransaction(b.id).data.size)
        assertTwoLunches()
    }

    @Test
    fun t07InterleavedDifferentOrderNumbersRemainSeparate() {
        val a = ingest("first", first).transaction!!
        val item = queued("manual", lunch, ReviewItemKind.SUSPECTED_DUPLICATE)
        assertEquals(IngestionOutcomeKind.POSTED, ingest("second", second).outcome)
        same(item, a)
        assertTwoLunches()
    }

    @Test
    fun t07SameNumberAcrossPlatformsOrScopesDoesNotAutoMerge() {
        val original = ingest("wechat", first).transaction!!
        val other = queued("alipay", first.copy(platform = "alipay"), ReviewItemKind.SUSPECTED_DUPLICATE)
        val anotherUser = queued(
            "otherUser", first.copy(platformAccountScope = "user-b"), ReviewItemKind.SUSPECTED_DUPLICATE,
        )
        assertEquals(original, month.expenseDetails.single().transaction)
        for (item in listOf(other, anotherUser)) {
            review.resolveAsSeparate(ctx(item.id), ResolveAsSeparateCommand(item.id, item.recordVersion))
        }
        assertEquals(3, count("source_links", "external_business_id = '000801'"))
        assertBank(-2_400L, 3)
    }

    @Test
    fun t07AmountOrDirectionConflictLeavesOriginalUntouched() {
        val tx = ingest("first", first).transaction!!
        val amount = queued("different", first.copy(amountCents = 801L), ReviewItemKind.STATUS_CONFLICT)
        val direction = queued("direction", first.copy(txKind = TxKind.INCOME), ReviewItemKind.STATUS_CONFLICT)
        assertEquals(tx.id, amount.primaryTxId)
        assertEquals(tx.id, direction.primaryTxId)
        assertEquals(tx, month.expenseDetails.single().transaction)
        assertBank(-800L, 1)
        same(amount, tx)
        assertEquals(800L, month.netExpenseCents)
        assertEquals(1, count("source_links", "disposition = 'active'"))
    }

    @Test
    fun t07SeparateConflictDoesNotMoveOriginalIdentityAndFileReusesNewDecision() {
        val tx = ingest("first", first).transaction!!
        val different = first.copy(amountCents = 801L, fileFingerprint = "changed", rowIndex = 1)
        val item = queued("different", different, ReviewItemKind.STATUS_CONFLICT)
        val newTx = review.resolveAsSeparate(ctx("other"), ResolveAsSeparateCommand(item.id, 1L)).data.transaction!!
        assertNotEquals(tx.id, newTx.id)
        assertEquals(newTx.id, ingest("fileAgain", different).transaction!!.id)
        assertEquals(tx.id, ingest("notification", first).transaction!!.id)
        assertEquals(1, count("source_links", "external_business_id = '000801'"))
        assertEquals(1_601L, month.netExpenseCents)
        assertBank(-1_601L, 2)
    }

    @Test
    fun t08EightConcurrentSavesAndRetryAfterReopenShareOneReceipt() {
        val barrier = CyclicBarrier(8)
        val pool = Executors.newFixedThreadPool(8)
        val shared = ingestion
        val cmd = first.copy(rememberRule = PayeeRuleUpsertDraft("一食堂", CAT_EXP_FOOD))
        val results = try {
            List(8) {
                pool.submit<LedgerV2WriteOutcome<IngestionResult>> {
                    barrier.await(10, TimeUnit.SECONDS)
                    shared.ingestClue(ctx("save"), cmd)
                }
            }.map { it.get(20, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        }
        val original = results.single { !it.replayed }
        results.forEach { assertEquals(original.copy(replayed = it.replayed), it) }
        reopen()
        assertEquals(original.copy(replayed = true), ingestion.ingestClue(ctx("save"), cmd))
        assertEquals(1L, revision)
        for (table in listOf("transactions", "source_links", "account_entries", "operation_receipts", "payee_rules")) {
            assertEquals(table, 1, count(table))
        }
        assertTrue(openItems.isEmpty())
    }

    @Test
    fun t08RuleFailureRollsBackPostedAndPendingWritesIncludingReceipts() {
        db.execSQL(
            """
            CREATE TRIGGER fail_rule BEFORE INSERT ON payee_rules
            BEGIN SELECT RAISE(ABORT, 'rule_failed'); END
            """,
        )
        val cmd = first.copy(rememberRule = PayeeRuleUpsertDraft("一食堂", CAT_EXP_FOOD))
        for (clue in listOf(cmd, cmd.copy(accountId = null))) {
            val error = assertThrows(SQLiteException::class.java) { ingest("save", clue) }
            assertTrue(error.message.orEmpty().contains("rule_failed"))
            for (table in listOf(
                "transactions", "account_entries", "source_links", "review_items", "payee_rules", "operation_receipts",
            )) {
                assertEquals(table, 0, count(table))
            }
            assertEquals(0L, revision)
        }
        db.execSQL("DROP TRIGGER fail_rule")
        assertEquals(IngestionOutcomeKind.POSTED, ingest("save", cmd).outcome)
        assertEquals(1L, revision)
        assertEquals(1, count("payee_rules"))
    }

    @Test
    fun t08FailedReviewRuleRollsBackAssignmentAndBothReviewTransitions() {
        val pending = ingest("manual", manual.copy(accountId = null)).transaction!!
        val item = queued("bill", bill, ReviewItemKind.SUSPECTED_DUPLICATE)
        val before = review.listReviewItems()
        db.execSQL(
            """
            CREATE TRIGGER fail_review_rule BEFORE INSERT ON payee_rules
            BEGIN SELECT RAISE(ABORT, 'rule_failed'); END
            """,
        )
        val cmd = ResolveAsSameCommand(
            item.id, 1L, pending.id, pending.recordVersion, assignAccountId = ACC_BANK,
            rememberRule = PayeeRuleUpsertDraft("小店", CAT_EXP_FOOD),
        )
        assertThrows(SQLiteException::class.java) { review.resolveAsSame(ctx("same"), cmd) }
        assertEquals(before, review.listReviewItems())
        assertEquals(pending, month.expenseDetails.single().transaction)
        assertEquals(1, count("source_links"))
        assertEquals(0, count("operation_receipts", "operation_id = 'same'"))
        assertBank(0L, 0)
        db.execSQL("DROP TRIGGER fail_review_rule")
        review.resolveAsSame(ctx("same"), cmd)
        assertTrue(openItems.isEmpty())
        assertBank(-2_000L, 1)
    }

    @Test
    fun t08VoidedOrderStaysVoidedUntilExplicitlyRepostedUnderNewId() {
        val saved = ingest("first", first)
        val tx = saved.transaction!!
        LedgerWriteEngine(store).voidTransaction(ctx("void"), VoidTransactionCommand(tx.id, tx.recordVersion))
        val item = queued("again", first, ReviewItemKind.VOIDED_REAPPEARED)
        assertEquals(tx.id, item.primaryTxId)
        val oldLink = review.listSourceLinksForTransaction(tx.id).data.single()
        assertEquals(SourceLinkDisposition.VOIDED, oldLink.disposition)
        val kept = review.resolveVoidedReappeared(
            ctx("keep"), ResolveVoidedReappearedCommand(item.id, item.recordVersion, false),
        ).data
        assertEquals(ReviewItemStatus.RESOLVED_IGNORED, kept.reviewItem.status)
        assertEquals(0L, month.netExpenseCents)
        assertBank(0L, 0)

        val next = queued("again2", first, ReviewItemKind.VOIDED_REAPPEARED)
        val reposted = review.resolveVoidedReappeared(
            ctx("repost"), ResolveVoidedReappearedCommand(next.id, next.recordVersion, true, accountId = ACC_BANK),
        ).data
        val newId = reposted.transaction!!.id
        assertNotEquals(tx.id, newId)
        assertEquals(ReviewItemStatus.RESOLVED_POSTED, reposted.reviewItem.status)
        val link = review.listSourceLinksForTransaction(newId).data.single()
        assertEquals(saved.sourceLink!!.id, link.id)
        assertEquals(SourceLinkDisposition.ACTIVE, link.disposition)
        assertTrue(review.listSourceLinksForTransaction(tx.id).data.isEmpty())
        assertEquals(1, count("transactions", "status = 'voided'"))
        assertEquals(800L, month.netExpenseCents)
        assertBank(-800L, 1)
    }

    @Test
    fun explicitIgnoreOfVoidedOrderIsRememberedWithoutReposting() {
        val original = ingest("first", first).transaction!!
        LedgerWriteEngine(store).voidTransaction(ctx("void"), VoidTransactionCommand(original.id, original.recordVersion))
        val item = queued("again", first, ReviewItemKind.VOIDED_REAPPEARED)
        val decision = review.ignoreReviewItem(ctx("ignore"), IgnoreReviewItemCommand(item.id, item.recordVersion))
        assertEquals(SourceLinkDisposition.IGNORED, decision.data.sourceLink!!.disposition)
        assertNull(decision.data.sourceLink.transactionId)
        assertEquals(IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, ingest("ignored", first).outcome)
        assertEquals(1, count("transactions", "status = 'voided'"))
        assertTrue(openItems.isEmpty())
        assertBank(0L, 0)
    }

    @Test
    fun t08ReappearanceRetiresMissingAccountForVoidedExpense() {
        val pending = ingest("first", first.copy(accountId = null)).transaction!!
        LedgerWriteEngine(store).voidTransaction(ctx("void"), VoidTransactionCommand(pending.id, pending.recordVersion))
        val item = queued("again", first, ReviewItemKind.VOIDED_REAPPEARED)
        assertEquals(listOf(item), openItems)
        assertEquals(pending.id, review.listReviewItems(ReviewItemStatus.SUPERSEDED).data.single().primaryTxId)
        assertBank(0L, 0)
    }

    @Test
    fun t08RepostKeepsAllFileRowsOfTheSameOrderOnTheNewTransaction() {
        val tx = ingest("notification", first).transaction!!
        val files = listOf("one", "two").map { first.copy(fileFingerprint = it, rowIndex = 1) }
        files.forEach { ingest(it.fileFingerprint, it) }
        val version = month.expenseDetails.single().transaction.recordVersion
        LedgerWriteEngine(store).voidTransaction(ctx("void"), VoidTransactionCommand(tx.id, version))
        val item = queued("again", first, ReviewItemKind.VOIDED_REAPPEARED)
        val posted = review.resolveVoidedReappeared(
            ctx("post"), ResolveVoidedReappearedCommand(item.id, item.recordVersion, true),
        ).data
        for (file in files) {
            val repeated = ingest("repeat-" + file.fileFingerprint, file)
            assertEquals(IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, repeated.outcome)
            assertEquals(posted.transaction, repeated.transaction)
        }
        assertBank(-800L, 1)
    }

    @Test
    fun r04SeparateWithoutAccountAndAssignWithVersionChecks() {
        ingest("manual", manual)
        val duplicate = queued("bill", bill.copy(accountId = null), ReviewItemKind.SUSPECTED_DUPLICATE)
        val result = review.resolveAsSeparate(
            ctx("separate"), ResolveAsSeparateCommand(duplicate.id, duplicate.recordVersion),
        ).data
        val tx = result.transaction!!
        assertEquals(TxStatus.PENDING_ACCOUNT, tx.status)
        val missing = openItems.single()
        assertEquals(ReviewItemKind.MISSING_ACCOUNT, missing.kind)
        assertEquals(tx.id, missing.primaryTxId)
        assertEquals(4_000L, month.netExpenseCents)
        assertBank(-2_000L, 1)
        val cmd = ResolveMissingAccountCommand(missing.id, missing.recordVersion, tx.recordVersion, ACC_BANK)
        assertThrows(VersionConflictException::class.java) {
            review.resolveMissingAccount(ctx("badVersion"), cmd.copy(expectedTxVersion = 99L))
        }
        val saved = review.resolveMissingAccount(ctx("assign"), cmd)
        assertEquals(ReviewItemStatus.RESOLVED_POSTED, saved.data.reviewItem.status)
        val entry = saved.data.entries.single()
        assertEquals(EntryRole.PRIMARY, entry.role)
        assertEquals(tx.occurredAt, entry.entryAt)
        assertEquals(tx.bizDate, entry.entryDate)
        assertEquals(-2_000L, entry.deltaCents)
        assertEquals(saved.copy(replayed = true), review.resolveMissingAccount(ctx("assign"), cmd))
        assertBank(-4_000L, 2)
        assertTrue(openItems.isEmpty())
    }

    @Test
    fun r04SameOrderCompletesPendingDebitButRespectsUserEditsAndVerifiedAccount() {
        val incomplete = first.copy(sourceKind = ClueSourceKind.NOTIFICATION, accountId = null)
        val tx = ingest("notification", incomplete).transaction!!
        val edit = EditTransactionCommand(
            tx.id, tx.recordVersion, categoryId = FieldPatch.Set(CAT_EXP_OTHER), note = FieldPatch.Set("我改的"),
            manualOverrides = FieldPatch.Set("[\"category\",\"note\"]"),
        )
        val edited = LedgerWriteEngine(store).editTransaction(ctx("edit"), edit).data.transaction
        val result = ingest("bill", first.copy(channel = "储蓄卡", note = "账单备注", occurredAt = at + 600_000L))
        assertEquals(IngestionOutcomeKind.ENRICHED_EXISTING, result.outcome)
        val merged = result.transaction!!
        assertEquals(edited.recordVersion + 1, merged.recordVersion)
        assertEquals(TxStatus.POSTED, merged.status)
        assertEquals("储蓄卡", merged.channel)
        assertEquals(CAT_EXP_OTHER, merged.categoryId)
        assertEquals("我改的", merged.note)
        assertEquals(tx.id, review.listReviewItems(ReviewItemStatus.SUPERSEDED).data.single().primaryTxId)
        assertTrue(openItems.isEmpty())
        ingest("later", first.copy(accountId = ACC_WECHAT))
        assertEquals(1, count("account_entries", "entry_at = ${tx.occurredAt} AND entry_date = '${tx.bizDate}'"))
        assertBank(-800L, 1)
    }

    @Test
    fun r04ExplicitlyClearedCategoryAndNoteStayEmptyDuringEnrichment() {
        val tx = ingest("first", first.copy(manualCategoryId = CAT_EXP_OTHER)).transaction!!
        assertEquals(CAT_EXP_OTHER, tx.categoryId)
        assertTrue("category" in tx.manualOverrides)
        val item = queued("manual", lunch, ReviewItemKind.SUSPECTED_DUPLICATE)
        review.resolveAsSame(
            ctx("clear"),
            ResolveAsSameCommand(
                item.id, 1L, tx.id, tx.recordVersion, chosenCategoryId = FieldPatch.Set(null), chosenNote = FieldPatch.Set(""),
            ),
        )
        val enriched = ingest("later", first.copy(note = "新备注", manualCategoryId = CAT_EXP_FOOD)).transaction!!
        assertNull(enriched.categoryId)
        assertEquals("", enriched.note)
        assertBank(-800L, 1)
    }

    @Test
    fun invalidPaymentsDoNotReachMatchingOrCreateReviews() {
        val statuses = listOf(
            "交易关闭", "已关闭", "等待付款", "未付款", "支付失败", "扣款失败", "交易失败", "已取消",
            "等待买家付款", "待买家付款", "交易取消", "扣款未成功",
        )
        statuses.forEach { status ->
            val ignored = ingest(status, first.copy(rawStatus = "平台：$status"))
            assertEquals(IngestionOutcomeKind.IGNORED_INVALID, ignored.outcome)
        }
        assertEquals(statuses.size, count("operation_receipts", "status = 'no_op'"))
        assertEquals(0L, revision)
        for (table in listOf("transactions", "account_entries", "source_links", "review_items")) {
            assertEquals(table, 0, count(table))
        }
    }

    @Test
    fun r07UnknownDirectionNeedsConfirmationOrRememberedIgnore() {
        val clue = first.copy(sourceKind = ClueSourceKind.WINDOW_TEXT, txKind = null, rawStatus = "对方已收款")
        val item = queued("unknown", clue, ReviewItemKind.AMBIGUOUS_CLUE)
        val other = clue.copy(externalBusinessId = "000802", note = "只用于这次核对")
        val ignored = queued("other", other, ReviewItemKind.AMBIGUOUS_CLUE)
        assertEquals(0, count("transactions"))
        assertEquals(0, count("account_entries"))
        val saved = review.resolveAmbiguousClue(
            ctx("post"), ResolveAmbiguousClueCommand(item.id, item.recordVersion, TxKind.INCOME, 800L, ACC_BANK, at),
        ).data
        assertEquals(ReviewItemStatus.RESOLVED_POSTED, saved.reviewItem.status)
        assertEquals(800L, month.ordinaryIncomeCents)
        val choice = review.ignoreReviewItem(ctx("ignore"), IgnoreReviewItemCommand(ignored.id, ignored.recordVersion))
        assertEquals(ReviewItemStatus.RESOLVED_IGNORED, choice.data.reviewItem.status)
        val repeated = ingest("repeat", other)
        assertEquals(IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, repeated.outcome)
        val link = repeated.sourceLink!!
        assertEquals(SourceLinkDisposition.IGNORED, link.disposition)
        assertNull(link.transactionId)
        assertEquals(0, count("operation_receipts", "result_json LIKE '%只用于这次核对%'"))
        assertTrue(openItems.isEmpty())
        assertBank(800L, 1)
    }

    @Test
    fun incompleteFactsAndIncomeWithoutAccountWaitForConfirmation() {
        val incomplete = listOf(
            manual.copy(amountCents = null), manual.copy(amountCents = 0L), manual.copy(amountCents = -1L),
            manual.copy(occurredAt = null), manual.copy(txKind = TxKind.INCOME, accountId = null),
        )
        val items = incomplete.mapIndexed { index, clue ->
            queued("unknown$index", clue, ReviewItemKind.AMBIGUOUS_CLUE)
        }
        assertEquals(0, count("transactions"))
        assertBank(0L, 0)
        val item = items.first()
        val result = review.resolveAmbiguousClue(
            ctx("confirm"), ResolveAmbiguousClueCommand(item.id, 1L, TxKind.EXPENSE, 2000L, null, at),
        ).data
        assertEquals(TxStatus.PENDING_ACCOUNT, result.transaction!!.status)
        assertEquals(result.transaction.id, openItems.single { it.kind == ReviewItemKind.MISSING_ACCOUNT }.primaryTxId)
        assertEquals(2000L, month.netExpenseCents)
        assertBank(0L, 0)
    }

    @Test
    fun ignoredFileRowReusesDecisionUnlessTheUserOptsOut() {
        val clue = bill.copy(txKind = null)
        val item = queued("unknown", clue, ReviewItemKind.AMBIGUOUS_CLUE)
        review.ignoreReviewItem(ctx("once"), IgnoreReviewItemCommand(item.id, 1L, recordIgnoredSourceLink = false))
        assertEquals(0, count("source_links"))
        val again = queued("again", clue, ReviewItemKind.AMBIGUOUS_CLUE)
        review.ignoreReviewItem(ctx("remember"), IgnoreReviewItemCommand(again.id, 1L))
        val reused = ingest("repeat", bill)
        assertEquals(IngestionOutcomeKind.REUSED_PREVIOUS_DECISION, reused.outcome)
        assertNull(reused.transaction)
        assertEquals(SourceLinkDisposition.IGNORED, reused.sourceLink!!.disposition)
        assertTrue(openItems.isEmpty())
        assertBank(0L, 0)
    }

    @Test
    fun ambiguousResolutionRechecksOrderNumberAndFileRowInsideTransaction() {
        for ((i, cmd) in listOf(first, bill).withIndex()) {
            val item = queued("unknown$i", cmd.copy(txKind = null), ReviewItemKind.AMBIGUOUS_CLUE)
            ingest("known$i", cmd)
            val before = revision
            assertThrows(LedgerValidationException::class.java) {
                review.resolveAmbiguousClue(
                    ctx("post$i"),
                    ResolveAmbiguousClueCommand(
                        item.id, item.recordVersion, TxKind.EXPENSE, cmd.amountCents!!, ACC_BANK, at,
                    ),
                )
            }
            assertEquals(before, revision)
            assertTrue(item in openItems)
        }
        assertBank(-2_800L, 2)
    }

    @Test
    fun refundHasItsOwnIdentityAndBothPostingPathsEnforceRemainingAmount() {
        val original = ingest("payment", first).transaction!!
        val refund = first.copy(
            eventType = SourceEventType.REFUND, txKind = TxKind.REFUND, amountCents = 300L,
            relatedBusinessId = first.externalBusinessId,
        )
        val posted = ingest("refund", refund)
        assertEquals(IngestionOutcomeKind.POSTED, posted.outcome)
        assertEquals(original.id, posted.transaction!!.relatedTxId)
        assertEquals(300L, posted.entries.single().deltaCents)
        assertEquals(500L, month.netExpenseCents)
        val excess = refund.copy(externalBusinessId = "000803", amountCents = 501L)
        val conflict = queued("excess", excess, ReviewItemKind.STATUS_CONFLICT)
        assertEquals(original.id, conflict.primaryTxId)
        assertThrows(LedgerValidationException::class.java) { same(conflict, original) }
        assertThrows(LedgerValidationException::class.java) {
            review.resolveAsSeparate(ctx("extra"), ResolveAsSeparateCommand(conflict.id, conflict.recordVersion))
        }
        val missing = queued(
            "missing", excess.copy(externalBusinessId = "000804", relatedBusinessId = "unknown"),
            ReviewItemKind.REFUND_UNMATCHED,
        )
        val cmd = ResolveAmbiguousClueCommand(
            missing.id, missing.recordVersion, TxKind.REFUND, 501L, ACC_BANK, at, relatedTxId = original.id,
        )
        assertThrows(LedgerValidationException::class.java) { review.resolveAmbiguousClue(ctx("tooMuch"), cmd) }
        assertBank(-500L, 2)
        review.resolveAmbiguousClue(ctx("remaining"), cmd.copy(amountCents = 500L))
        assertEquals(0L, month.netExpenseCents)
        assertBank(0L, 3)
    }

    @Test
    fun transferOutStaysInTransitAndOnlyLinkedFeeCountsAsExpense() {
        val outgoing = first.copy(txKind = TxKind.TRANSFER, eventType = SourceEventType.TRANSFER_OUT)
        val transfer = ingest("out", outgoing)
        assertEquals(TxStatus.IN_TRANSIT, transfer.transaction!!.status)
        assertEquals(EntryRole.TRANSFER_OUT, transfer.entries.single().role)
        val fee = first.copy(txKind = TxKind.FEE, eventType = SourceEventType.FEE, amountCents = 10L)
        queued("feeAlone", fee, ReviewItemKind.AMBIGUOUS_CLUE)
        queued("in", outgoing.copy(eventType = SourceEventType.TRANSFER_IN), ReviewItemKind.AMBIGUOUS_CLUE)
        val posted = ingest("fee", fee.copy(relatedTxId = transfer.transaction.id))
        assertEquals(transfer.transaction.id, posted.transaction!!.relatedTxId)
        assertEquals(-10L, posted.entries.single().deltaCents)
        assertEquals(10L, month.netExpenseCents)
        assertBank(-810L, 2)
    }

    @Test
    fun similarityUsesInclusiveFiveMinutesOrSameBusinessDayForEstimatedTimes() {
        val original = ingest("manual", manual).transaction!!
        val edge = queued("edge", manual.copy(occurredAt = at - 300_000L), ReviewItemKind.SUSPECTED_DUPLICATE)
        assertEquals(listOf(original.id), edge.candidateTxIds)
        val later = ingest("later", manual.copy(occurredAt = at + 300_001L)).transaction!!
        val estimated = manual.copy(occurredTimeEstimated = true, occurredAt = at + 3_600_000L)
        val item = queued("estimated", estimated, ReviewItemKind.SUSPECTED_DUPLICATE)
        assertEquals(setOf(original.id, later.id), item.candidateTxIds.toSet())
        assertEquals(IngestionOutcomeKind.POSTED, ingest("next", estimated.copy(bizDate = "2026-03-06")).outcome)
    }
}
