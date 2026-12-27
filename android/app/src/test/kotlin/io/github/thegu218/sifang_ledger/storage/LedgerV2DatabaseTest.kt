package io.github.thegu218.sifang_ledger.storage

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerV2DatabaseTest {
    @Rule @JvmField val tempFolder = TemporaryFolder()

    private val file get() = File(tempFolder.root, "db/sifang_ledger_v2.db")
    private val ctx = OperationContext("a", 1L, "save", "hash-1")

    @Test
    fun initializesOneActiveLedgerWithCompleteSeedsAndChecks() {
        LedgerV2Database(file).use { store ->
            assertNull(store.getActiveLedgerState())
            assertThrows(LedgerValidationException::class.java) {
                store.readSnapshot { _, _, _ -> error("不应读取未初始化的账本") }
            }
            assertThrows(GenerationMismatchException::class.java) { store.write() }
            val state = store.initializeActiveLedger("a", nowMs = 10L)
            assertEquals(ActiveLedgerState("a", 1L, 10L), state)
            assertEquals(state, store.getActiveLedgerState())
            assertEquals(
                LedgerMeta("a", LedgerV2Constants.SCHEMA_VERSION, LedgerStatus.ACTIVE, 0L, "Asia/Shanghai", 10L, 10L),
                store.getLedgerMeta("a"),
            )
            assertThrows(LedgerValidationException::class.java) { store.initializeActiveLedger("b") }
            assertNull(store.getLedgerMeta("b"))
            assertEquals(listOf("ok"), store.runIntegrityCheck())
            assertTrue(store.runForeignKeyCheck().isEmpty())
            store.readSnapshot { db, meta, current ->
                assertTrue(db.inTransaction())
                assertTrue(db.isWriteAheadLoggingEnabled)
                assertEquals(1L, db.scalar("PRAGMA foreign_keys"))
                assertEquals(5000L, db.scalar("PRAGMA busy_timeout"))
                assertEquals("a", meta.ledgerId)
                assertEquals(state, current)
                assertSeeds(db)
            }
        }
    }

    @Test
    fun enforcesAmountsLedgerBoundariesAndOneActiveEntryPerRole() {
        LedgerV2Database(file).use { store ->
            store.initializeActiveLedger("a")
            store.createStagingLedger("b")
            val db = store.writableDatabase()
            assertThrows(SQLiteConstraintException::class.java) { db.insertTx("a", amount = 0L) }
            assertThrows(SQLiteConstraintException::class.java) {
                db.insertTx("b", category = LedgerV2DefaultSeed.CAT_EXP_FOOD)
            }
            db.insertTx("b")
            assertThrows(SQLiteConstraintException::class.java) { db.insertEntry("b", "foreign-account") }

            db.insertTx("a", category = LedgerV2DefaultSeed.CAT_EXP_FOOD)
            assertThrows(SQLiteConstraintException::class.java) { db.insertEntry("a", "zero", delta = 0L) }
            db.insertEntry("a", "first")
            assertThrows(SQLiteConstraintException::class.java) { db.insertEntry("a", "duplicate") }
            db.execSQL("UPDATE account_entries SET active = 0 WHERE ledger_id = 'a' AND id = 'first'")
            db.insertEntry("a", "second")
            db.execSQL("UPDATE account_entries SET active = 0 WHERE ledger_id = 'a' AND id = 'second'")
            db.insertEntry("a", "third")
            assertEquals(2L, db.scalar("SELECT count(*) FROM account_entries WHERE active = 0"))
            assertEquals(1L, db.scalar("SELECT count(*) FROM account_entries WHERE active = 1"))
            assertTrue(store.runForeignKeyCheck().isEmpty())
        }
    }

    @Test
    fun switchingRejectsStaleGenerationAndLedgerBeforeCheckingReceipts() {
        LedgerV2Database(file).use { store ->
            val original = store.initializeActiveLedger("a")
            store.write()
            val staging = store.createStagingLedger("b", timezoneId = "UTC", nowMs = 30L)
            assertEquals(LedgerStatus.STAGING, staging.status)
            store.readSnapshot("b") { db, meta, state ->
                assertEquals(staging, meta)
                assertEquals(original, state)
                assertEquals(0L, db.scalar("SELECT count(*) FROM categories WHERE ledger_id = 'b'"))
            }
            assertThrows(LedgerValidationException::class.java) { store.switchActiveLedger("a", 1L) }
            assertThrows(LedgerValidationException::class.java) { store.switchActiveLedger("missing", 1L) }
            assertThrows(GenerationMismatchException::class.java) { store.switchActiveLedger("b", 0L) }
            assertEquals(original, store.getActiveLedgerState())
            val state = store.switchActiveLedger("b", 1L, nowMs = 40L)
            assertEquals(ActiveLedgerState("b", 2L, 40L), state)
            assertEquals(state, store.getActiveLedgerState())
            assertEquals(LedgerStatus.ARCHIVED, store.getLedgerMeta("a")?.status)
            assertEquals(staging.copy(status = LedgerStatus.ACTIVE, updatedAt = 40L), store.getLedgerMeta("b"))
            assertThrows(LedgerValidationException::class.java) { store.switchActiveLedger("a", 2L) }
            assertThrows(GenerationMismatchException::class.java) { store.write(ctx) }
            assertThrows(GenerationMismatchException::class.java) { store.write(ctx.copy(ledgerId = "b")) }
            assertThrows(GenerationMismatchException::class.java) { store.write(ctx.copy(expectedGeneration = 2L)) }
            val fresh = ctx.copy(ledgerId = "b", expectedGeneration = 2L)
            assertEquals(LedgerV2WriteOutcome("saved", 1L, false), store.write(fresh))
        }
    }

    @Test
    fun replaysOriginalRevisionRejectsChangedPayloadAndRemembersNoOp() {
        LedgerV2Database(file).use { store ->
            store.initializeActiveLedger("a", nowMs = 10L)
            val calls = AtomicInteger()
            val first = store.write { _, meta ->
                assertEquals(0L, meta.revision)
                calls.incrementAndGet()
                ReceiptStatus.APPLIED to "first"
            }
            assertEquals(LedgerV2WriteOutcome("first", 1L, false), first)
            val noOp = ctx.copy(operationId = "no-op")
            val skipped = store.write(noOp, nowMs = 30L) { _, _ -> ReceiptStatus.NO_OP to "unchanged" }
            assertEquals(LedgerV2WriteOutcome("unchanged", 1L, false), skipped)
            assertEquals(20L, store.getLedgerMeta("a")?.updatedAt)
            store.write(ctx.copy(operationId = "next"))
            val replay = store.write { _, _ ->
                calls.incrementAndGet()
                ReceiptStatus.APPLIED to "wrong"
            }
            assertEquals(first.copy(replayed = true), replay)
            assertEquals(1, calls.get())
            assertEquals(skipped.copy(replayed = true), store.write(noOp) { _, _ -> error("不应重复执行") })
            assertThrows(IdempotencyConflictException::class.java) {
                store.write(ctx.copy(payloadHash = "changed")) { _, _ -> error("冲突请求不应执行") }
            }
            assertEquals(2L, store.getLedgerMeta("a")?.revision)
            assertEquals(1L, store.writableDatabase().scalar("SELECT count(*) FROM operation_receipts WHERE status = 'no_op'"))
        }
    }

    @Test
    fun blockFailureRollsBackAndAllowsRetry() {
        LedgerV2Database(file).use { store ->
            store.initializeActiveLedger("a", nowMs = 10L)
            assertThrows(IllegalStateException::class.java) {
                store.write { db, meta ->
                    db.insertTx(meta.ledgerId)
                    error("模拟写入分录前失败")
                }
            }
            assertRolledBack(store)
            val retry = store.write { db, meta ->
                db.insertTx(meta.ledgerId)
                ReceiptStatus.APPLIED to "tx"
            }
            assertEquals(LedgerV2WriteOutcome("tx", 1L, false), retry)
            assertEquals(1L, store.writableDatabase().scalar("SELECT count(*) FROM transactions"))
            assertEquals(1L, store.writableDatabase().scalar("SELECT count(*) FROM operation_receipts"))
        }
    }

    @Test
    fun receiptForeignKeyFailureAlsoRollsBackRevisionAndRows() {
        LedgerV2Database(file).use { store ->
            store.initializeActiveLedger("a", nowMs = 10L)
            store.createStagingLedger("b")
            store.writableDatabase().insertTx("b")
            assertThrows(SQLiteConstraintException::class.java) {
                store.write(extractTx = { "tx" }) { db, _ ->
                    db.insertTx("a", id = "local")
                    ReceiptStatus.APPLIED to "result"
                }
            }
            assertRolledBack(store)
        }
    }

    @Test
    fun concurrentRetriesCommitExactlyOnce() {
        LedgerV2Database(file).use { store ->
            store.initializeActiveLedger("a")
            val workers = 8
            val pool = Executors.newFixedThreadPool(workers)
            val start = CyclicBarrier(workers)
            val calls = AtomicInteger()
            try {
                val futures = List(workers) {
                    pool.submit<LedgerV2WriteOutcome<String>> {
                        start.await(10, TimeUnit.SECONDS)
                        store.write { db, meta ->
                            calls.incrementAndGet()
                            db.insertTx(meta.ledgerId)
                            ReceiptStatus.APPLIED to "tx"
                        }
                    }
                }
                val outcomes = futures.map { it.get(20, TimeUnit.SECONDS) }
                assertEquals(1, calls.get())
                assertEquals(1, outcomes.count { !it.replayed })
                assertEquals(workers - 1, outcomes.count { it.replayed })
                assertTrue(outcomes.all { it.data == "tx" && it.revision == 1L })
                assertEquals(1L, store.getLedgerMeta("a")?.revision)
                assertEquals(1L, store.writableDatabase().scalar("SELECT count(*) FROM operation_receipts"))
            } finally {
                pool.shutdownNow()
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun reopeningFileKeepsStateSeedsAndReplayableReceipt() {
        LedgerV2Database(file).use { store ->
            store.initializeActiveLedger("a", nowMs = 10L)
            store.write(extractTx = { it }) { db, meta ->
                db.insertTx(meta.ledgerId)
                ReceiptStatus.APPLIED to "tx"
            }
        }
        assertTrue(file.isFile)
        LedgerV2Database(file).use { store ->
            assertEquals(ActiveLedgerState("a", 1L, 10L), store.getActiveLedgerState())
            assertEquals(1L, store.getLedgerMeta("a")?.revision)
            val db = store.writableDatabase()
            assertSeeds(db)
            assertEquals(
                1L,
                db.scalar(
                    """
                    SELECT count(*) FROM operation_receipts
                    WHERE ledger_id = 'a' AND operation_id = 'save' AND payload_hash = 'hash-1'
                    AND status = 'applied' AND result_tx_id = 'tx' AND result_json = '"tx"'
                    AND revision = 1 AND created_at = 20
                    """,
                ),
            )
            val replay = store.write { _, _ -> error("重开后不应重复执行") }
            assertEquals(LedgerV2WriteOutcome("tx", 1L, true), replay)
            assertTrue(store.runForeignKeyCheck().isEmpty())
        }
    }

    private fun LedgerV2Database.write(
        context: OperationContext = ctx,
        nowMs: Long = 20L,
        extractTx: (String) -> String? = { null },
        block: (SQLiteDatabase, LedgerMeta) -> Pair<ReceiptStatus, String> = { _, _ -> ReceiptStatus.APPLIED to "saved" },
    ) = executeIdempotentWrite(
        context, nowMs,
        deserializeResult = { it.removeSurrounding("\"") },
        serializeResult = { "\"$it\"" },
        extractResultTxId = extractTx,
        block = block,
    )

    private fun SQLiteDatabase.insertTx(
        ledger: String,
        id: String = "tx",
        amount: Long = 100L,
        category: String? = null,
    ) = execSQL(
        """
        INSERT INTO transactions (ledger_id, id, kind, status, amount_cents, category_id,
                                  occurred_at, biz_date, recorded_at, created_at, updated_at)
        VALUES (?, ?, 'expense', 'posted', ?, ?, 10, '1970-01-01', 10, 10, 10)
        """,
        arrayOf<Any?>(ledger, id, amount, category),
    )

    private fun SQLiteDatabase.insertEntry(ledger: String, id: String, delta: Long = -100L) = execSQL(
        """
        INSERT INTO account_entries (ledger_id, id, transaction_id, account_id, role, delta_cents,
                                     entry_at, entry_date, created_at)
        VALUES (?, ?, 'tx', ?, 'primary', ?, 10, '1970-01-01', 10)
        """,
        arrayOf<Any>(ledger, id, LedgerV2DefaultSeed.ACC_WECHAT, delta),
    )

    private fun SQLiteDatabase.scalar(sql: String): Long = rawQuery(sql, null).use {
        assertTrue(it.moveToFirst())
        it.getLong(0)
    }

    private fun assertRolledBack(store: LedgerV2Database) {
        val db = store.writableDatabase()
        assertEquals(0L, db.scalar("SELECT count(*) FROM transactions WHERE ledger_id = 'a'"))
        assertEquals(0L, db.scalar("SELECT count(*) FROM operation_receipts"))
        assertEquals(0L, store.getLedgerMeta("a")?.revision)
        assertEquals(10L, store.getLedgerMeta("a")?.updatedAt)
    }

    private fun assertSeeds(db: SQLiteDatabase) {
        val categories = mutableListOf<LedgerV2Category>()
        db.rawQuery(
            """
            SELECT ledger_id, id, name, type, icon_name, color_value, sort_order, is_default, archived,
                   created_at, updated_at FROM categories ORDER BY type, sort_order
            """,
            null,
        ).use { c ->
            while (c.moveToNext()) {
                categories += LedgerV2Category(
                    c.getString(0), c.getString(1), c.getString(2), CategoryType.fromCode(c.getString(3))!!,
                    c.getString(4), c.getInt(5), c.getInt(6), c.getInt(7) == 1, c.getInt(8) == 1,
                    c.getLong(9), c.getLong(10),
                )
            }
        }
        assertEquals(9, categories.count { it.type == CategoryType.EXPENSE })
        assertEquals(5, categories.count { it.type == CategoryType.INCOME })
        assertEquals(LedgerV2DefaultSeed.defaultCategories("a", 10L), categories)

        val accounts = mutableListOf<LedgerV2Account>()
        db.rawQuery(
            """
            SELECT ledger_id, id, name, icon_name, color_value, initial_balance_cents, sort_order,
                   is_default, archived, created_at, updated_at FROM accounts ORDER BY sort_order
            """,
            null,
        ).use { c ->
            while (c.moveToNext()) {
                accounts += LedgerV2Account(
                    c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getInt(4),
                    c.getLong(5), c.getInt(6), c.getInt(7) == 1, c.getInt(8) == 1, c.getLong(9), c.getLong(10),
                )
            }
        }
        assertEquals(5, accounts.size)
        assertEquals(LedgerV2DefaultSeed.defaultAccounts("a", 10L), accounts)
    }
}
