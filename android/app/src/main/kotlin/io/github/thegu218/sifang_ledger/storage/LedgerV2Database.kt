package io.github.thegu218.sifang_ledger.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class LedgerV2Database(dbFile: File) : Closeable {
    companion object {
        fun defaultFile(context: Context): File =
            context.applicationContext.getDatabasePath(LedgerV2Constants.DEFAULT_DB_FILE_NAME)
    }

    private val writeLock = ReentrantLock()
    private val db: SQLiteDatabase

    init {
        dbFile.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs() || parent.isDirectory) {
                "无法创建账本目录：$parent"
            }
        }
        db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            check(db.enableWriteAheadLogging()) { "无法开启账本 WAL" }
            // 由 Android 为连接池启用 PRAGMA foreign_keys = ON，重建连接后也会生效。
            db.setForeignKeyConstraintsEnabled(true)
            transaction {
                // 在写事务绑定的主连接上执行，必须实际读取游标才能应用 PRAGMA。
                db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
                db.rawQuery("PRAGMA foreign_keys", null).use {
                    check(it.moveToFirst() && it.getInt(0) == 1) { "账本外键约束未生效" }
                }
                LedgerV2Schema.createAll(db)
            }
        } catch (failure: Throwable) {
            db.close()
            throw failure
        }
    }

    fun initializeActiveLedger(
        ledgerId: String,
        timezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
        seedDefaults: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): ActiveLedgerState = transaction {
        if (getActiveLedgerState() != null) throw LedgerValidationException("活跃账本已经初始化")
        insertLedger(ledgerId, timezoneId, LedgerStatus.ACTIVE, seedDefaults, nowMs)
        db.execSQL(
            """
            INSERT INTO active_ledger_state (singleton_id, active_ledger_id, switch_generation, updated_at)
            VALUES (1, ?, 1, ?)
            """,
            arrayOf<Any>(ledgerId, nowMs),
        )
        ActiveLedgerState(ledgerId, 1L, nowMs)
    }

    fun createStagingLedger(
        ledgerId: String,
        timezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
        seedDefaults: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): LedgerMeta = transaction {
        insertLedger(ledgerId, timezoneId, LedgerStatus.STAGING, seedDefaults, nowMs)
    }

    private fun insertLedger(
        ledgerId: String,
        timezoneId: String,
        status: LedgerStatus,
        seedDefaults: Boolean,
        nowMs: Long,
    ): LedgerMeta {
        if (ledgerId.isBlank() || timezoneId.isBlank()) {
            throw LedgerValidationException("账本标识和时区不能为空白")
        }
        val version = LedgerV2Constants.SCHEMA_VERSION
        db.execSQL(
            """
            INSERT INTO ledgers (ledger_id, schema_version, status, revision, timezone_id, created_at, updated_at)
            VALUES (?, ?, ?, 0, ?, ?, ?)
            """,
            arrayOf<Any>(ledgerId, version, status.code, timezoneId, nowMs, nowMs),
        )
        if (seedDefaults) insertDefaults(ledgerId, nowMs)
        return LedgerMeta(ledgerId, version, status, 0L, timezoneId, nowMs, nowMs)
    }

    private fun insertDefaults(ledgerId: String, nowMs: Long) {
        for (c in LedgerV2DefaultSeed.defaultCategories(ledgerId, nowMs)) {
            db.execSQL(
                """
                INSERT INTO categories
                    (ledger_id, id, name, type, icon_name, color_value, sort_order,
                     is_default, archived, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                arrayOf<Any>(
                    c.ledgerId, c.id, c.name, c.type.code, c.iconName, c.colorValue, c.sortOrder,
                    c.isDefault, c.archived, c.createdAt, c.updatedAt,
                ),
            )
        }
        for (a in LedgerV2DefaultSeed.defaultAccounts(ledgerId, nowMs)) {
            db.execSQL(
                """
                INSERT INTO accounts
                    (ledger_id, id, name, icon_name, color_value, initial_balance_cents,
                     sort_order, is_default, archived, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                arrayOf<Any>(
                    a.ledgerId, a.id, a.name, a.iconName, a.colorValue, a.initialBalanceCents,
                    a.sortOrder, a.isDefault, a.archived, a.createdAt, a.updatedAt,
                ),
            )
        }
    }

    /** 首次启用已经核对的候选账本，保留原有数据和修订号。 */
    fun activateInitialStagingLedger(
        targetLedgerId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ActiveLedgerState = transaction {
        if (getActiveLedgerState() != null) throw LedgerValidationException("活跃账本已经初始化")
        if (requireLedger(targetLedgerId).status != LedgerStatus.STAGING) {
            throw LedgerValidationException("只能首次启用暂存账本")
        }
        db.execSQL(
            "UPDATE ledgers SET status = 'active', updated_at = ? WHERE ledger_id = ?",
            arrayOf<Any>(nowMs, targetLedgerId),
        )
        db.execSQL(
            """
            INSERT INTO active_ledger_state (singleton_id, active_ledger_id, switch_generation, updated_at)
            VALUES (1, ?, 1, ?)
            """,
            arrayOf<Any>(targetLedgerId, nowMs),
        )
        ActiveLedgerState(targetLedgerId, 1L, nowMs)
    }

    /** 迁移维护操作与日常写入共用写锁及事务边界。 */
    internal fun <T> inWriteTransaction(block: (SQLiteDatabase) -> T): T = transaction { block(db) }

    fun switchActiveLedger(
        targetLedgerId: String,
        expectedGeneration: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): ActiveLedgerState = transaction {
        val state = getActiveLedgerState() ?: throw LedgerValidationException("尚未初始化活跃账本")
        if (state.switchGeneration != expectedGeneration) {
            throw GenerationMismatchException("账本切换代次已过期")
        }
        val target = requireLedger(targetLedgerId)
        if (target.status == LedgerStatus.ARCHIVED || targetLedgerId == state.activeLedgerId) {
            throw LedgerValidationException("不能切换到已归档账本或当前账本")
        }
        val nextGeneration = Math.incrementExact(state.switchGeneration)
        db.execSQL(
            "UPDATE ledgers SET status = 'archived', updated_at = ? WHERE ledger_id = ?",
            arrayOf<Any>(nowMs, state.activeLedgerId),
        )
        db.execSQL(
            "UPDATE ledgers SET status = 'active', updated_at = ? WHERE ledger_id = ?",
            arrayOf<Any>(nowMs, targetLedgerId),
        )
        db.execSQL(
            """
            UPDATE active_ledger_state SET active_ledger_id = ?, switch_generation = ?, updated_at = ?
            WHERE singleton_id = 1
            """,
            arrayOf<Any>(targetLedgerId, nextGeneration, nowMs),
        )
        ActiveLedgerState(targetLedgerId, nextGeneration, nowMs)
    }

    fun getActiveLedgerState(): ActiveLedgerState? = db.rawQuery(
        "SELECT active_ledger_id, switch_generation, updated_at FROM active_ledger_state WHERE singleton_id = 1",
        null,
    ).use { cursor ->
        if (!cursor.moveToFirst()) null
        else ActiveLedgerState(cursor.getString(0), cursor.getLong(1), cursor.getLong(2))
    }

    fun getLedgerMeta(ledgerId: String): LedgerMeta? = db.rawQuery(
        """
        SELECT schema_version, status, revision, timezone_id, created_at, updated_at
        FROM ledgers WHERE ledger_id = ?
        """,
        arrayOf(ledgerId),
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        LedgerMeta(
            ledgerId = ledgerId,
            schemaVersion = cursor.getInt(0),
            status = LedgerStatus.fromCode(cursor.getString(1))
                ?: throw LedgerValidationException("未知的账本状态"),
            revision = cursor.getLong(2),
            timezoneId = cursor.getString(3),
            createdAt = cursor.getLong(4),
            updatedAt = cursor.getLong(5),
        )
    }

    private fun requireLedger(ledgerId: String): LedgerMeta =
        getLedgerMeta(ledgerId) ?: throw LedgerValidationException("找不到指定账本：$ledgerId")

    /** 回调只做查询，在返回前读完游标，避免将快照外的结果混入本次读取。 */
    fun <T> readSnapshot(
        ledgerId: String? = null,
        block: (db: SQLiteDatabase, meta: LedgerMeta, state: ActiveLedgerState) -> T,
    ): T = transaction(exclusive = false) {
        val state = getActiveLedgerState() ?: throw LedgerValidationException("尚未初始化活跃账本")
        block(db, requireLedger(ledgerId ?: state.activeLedgerId), state)
    }

    /** 回调和回执共用一个事务。NO_OP 也保存结果，重试时不再调用业务逻辑。 */
    fun <T> executeIdempotentWrite(
        ctx: OperationContext,
        nowMs: Long = System.currentTimeMillis(),
        deserializeResult: (String) -> T,
        serializeResult: (T) -> String,
        extractResultTxId: (T) -> String? = { null },
        block: (db: SQLiteDatabase, currentMeta: LedgerMeta) -> Pair<ReceiptStatus, T>,
    ): LedgerV2WriteOutcome<T> = transaction {
        val state = getActiveLedgerState()
        if (state == null || state.activeLedgerId != ctx.ledgerId || state.switchGeneration != ctx.expectedGeneration) {
            throw GenerationMismatchException("活跃账本或切换代次与请求不符")
        }
        db.rawQuery(
            """
            SELECT payload_hash, result_json, revision FROM operation_receipts
            WHERE ledger_id = ? AND operation_id = ?
            """,
            arrayOf(ctx.ledgerId, ctx.operationId),
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                if (cursor.getString(0) != ctx.payloadHash) {
                    throw IdempotencyConflictException("操作编号已用于不同的请求")
                }
                return@transaction LedgerV2WriteOutcome(
                    deserializeResult(cursor.getString(1)), cursor.getLong(2), replayed = true,
                )
            }
        }

        val meta = requireLedger(ctx.ledgerId)
        val (status, data) = block(db, meta)
        val revision = if (status == ReceiptStatus.APPLIED) {
            val next = Math.incrementExact(meta.revision)
            db.execSQL(
                "UPDATE ledgers SET revision = ?, updated_at = ? WHERE ledger_id = ?",
                arrayOf<Any>(next, nowMs, ctx.ledgerId),
            )
            next
        } else {
            meta.revision
        }
        db.execSQL(
            """
            INSERT INTO operation_receipts
                (ledger_id, operation_id, payload_hash, status, result_tx_id, result_json, revision, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            arrayOf<Any?>(
                ctx.ledgerId, ctx.operationId, ctx.payloadHash, status.code,
                extractResultTxId(data), serializeResult(data), revision, nowMs,
            ),
        )
        LedgerV2WriteOutcome(data, revision, replayed = false)
    }

    fun runIntegrityCheck(): List<String> = checkRows("PRAGMA integrity_check")

    fun runForeignKeyCheck(): List<String> = checkRows("PRAGMA foreign_key_check")

    private fun checkRows(sql: String): List<String> = db.rawQuery(sql, null).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add((0 until cursor.columnCount).joinToString { cursor.getString(it) ?: "NULL" })
            }
        }
    }

    /** 仅供模块内直接验证数据库约束。业务写入统一走 executeIdempotentWrite。 */
    internal fun writableDatabase(): SQLiteDatabase = db

    // API 24 的非独占事务也会占用写连接，快照与写入遵循同一加锁顺序。
    private fun <T> transaction(exclusive: Boolean = true, block: () -> T): T = writeLock.withLock {
        if (exclusive) db.beginTransaction() else db.beginTransactionNonExclusive()
        try {
            val result = block()
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = writeLock.withLock { db.close() }
}
