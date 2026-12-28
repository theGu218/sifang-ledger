package io.github.thegu218.sifang_ledger.storage

import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.ledger.EditTransactionCommand
import io.github.thegu218.sifang_ledger.ledger.FieldPatch
import io.github.thegu218.sifang_ledger.ledger.LedgerWriteEngine
import io.github.thegu218.sifang_ledger.ledger.RecordExpenseCommand
import io.github.thegu218.sifang_ledger.ledger.VoidTransactionCommand
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

/** T12 仅操作临时目录内的样本。每次模拟重启都重新构造协调器。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class LedgerStartupCoordinatorTest {
    @Rule @JvmField val folder = TemporaryFolder()

    private val old get() = File(folder.root, "v1.db")
    private val v2 get() = File(folder.root, "v2.db")
    private val marker get() = File(folder.root, "upgrade.json")
    private val ui = StartupEntryPoint.MAIN_UI
    private val service = StartupEntryPoint.NOTIFICATION_SERVICE
    private val worker = StartupEntryPoint.BACKGROUND_WORKER
    private val candidate = "candidate"
    private val time = 1_730_000_000_000L

    private fun coordinator() = LedgerStartupCoordinator(old, v2, marker)
    private fun digest() = MessageDigest.getInstance("SHA-256").digest(old.readBytes())

    /** 两笔历史交易分别用于编辑、撤销，另留来源、预算和规则以验证候选清理。 */
    private fun legacy(): ByteArray {
        SQLiteDatabase.openOrCreateDatabase(old, null).use { db ->
            db.execSQL("CREATE TABLE categories(id INTEGER PRIMARY KEY, name, type, icon_name, color_value, sort_order, is_default)")
            db.execSQL("CREATE TABLE accounts(id INTEGER PRIMARY KEY, name, icon_name, color_value, initial_balance_cents, sort_order, is_default)")
            db.execSQL("CREATE TABLE budgets(id INTEGER PRIMARY KEY, year_month, category_id, amount_cents, updated_at)")
            db.execSQL("CREATE TABLE payee_rules(id INTEGER PRIMARY KEY, payee_keyword, category_id, default_note, created_at)")
            db.execSQL(
                """CREATE TABLE transactions(id INTEGER PRIMARY KEY, type, amount_cents, category_id, account_id,
                    payee, note, occurred_at, source, external_id, created_at, updated_at)""",
            )
            db.execSQL("INSERT INTO categories VALUES(1,'私人分类','expense','food',1,1,1)")
            db.execSQL("INSERT INTO accounts VALUES(1,'私人账户','cash',2,10000,1,1)")
            db.execSQL("INSERT INTO budgets VALUES(1,'2024-10',0,1000000,$time)")
            db.execSQL("INSERT INTO payee_rules VALUES(1,'隐私商户',1,'私密备注',$time)")
            for (id in 1..2) {
                db.execSQL(
                    """INSERT INTO transactions VALUES($id,'expense',9876543,1,1,'隐私商户','私密备注',
                        $time,'import','wechat:private-order-$id',$time,$time)""",
                )
            }
        }
        return digest()
    }

    private fun stage(id: String = candidate): MigrationVerificationReport {
        val result = coordinator().stageLegacyUpgrade(id, nowMs = time + 10)
        assertTrue(result.verificationReport?.diagnostics.toString(), result.succeeded)
        return requireNotNull(result.verificationReport).also { assertTrue(it.passed) }
    }

    private fun promote(): ByteArray {
        val sha = legacy()
        val result = coordinator().confirmLegacyUpgrade(stage(), nowMs = time + 20)
        assertEquals(1L, result.activeLedgerState.switchGeneration)
        assertEquals(StartupMode.ACTIVE_V2_READY, coordinator().evaluateStartup(ui).mode)
        assertArrayEquals(sha, digest())
        return sha
    }

    private fun assertNoSensitiveData() {
        val text = marker.readText()
        for (value in listOf("隐私商户", "9876543", "私密备注", "私人分类", "私人账户", "private-order")) {
            assertFalse(text.contains(value))
        }
    }

    private fun assertStopped(decision: StartupDecision, expected: StartupMode) {
        assertEquals(expected, decision.mode)
        assertFalse(decision.autoCaptureAllowed)
        assertFalse(decision.formalWriteAllowed)
        assertFalse(decision.legacyWriterAllowed)
        assertNull(decision.activeLedgerState)
    }

    private fun recovery(): StartupDecision {
        val gate = coordinator()
        val decision = gate.evaluateStartup(worker)
        assertStopped(decision, StartupMode.READ_ONLY_RECOVERY_REQUIRED)
        assertFalse(decision.unrecoveredScopeHint.isNullOrBlank())
        assertThrows(LedgerValidationException::class.java) { gate.assertWriteAllowed(ui, 1L) }
        assertEquals(UpgradeFailureCode.RECOVERY_BLOCKED, gate.stageLegacyUpgrade("retry").failureCode)
        return decision
    }

    private fun assertUnreadable() {
        val report = coordinator().inspectPostSwitchRecovery()
        assertFalse(report.activeV2Readable)
        assertFalse(report.directRollbackToLegacyAllowed)
        assertNull(report.backupExport)
        assertTrue(requireNotNull(report.unrecoveredScopeHint).contains("新增、编辑与撤销"))
    }

    private fun SQLiteDatabase.count(table: String) =
        rawQuery("SELECT COUNT(*) FROM $table", null).use { check(it.moveToFirst()); it.getInt(0) }

    @Test
    fun simultaneousFirstStartsShareOneSeedAndGenerationAcrossInstances() {
        val entries = StartupEntryPoint.entries
        val pool = Executors.newFixedThreadPool(entries.size)
        val start = CountDownLatch(1)
        val decisions = try {
            val tasks = entries.map { entry ->
                pool.submit<StartupDecision> {
                    start.await()
                    coordinator().evaluateStartup(entry, nowMs = time)
                }
            }
            start.countDown()
            tasks.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, decisions.count { it.mode == StartupMode.FRESH_INITIALIZED })
        assertEquals(entries.size - 1, decisions.count { it.mode == StartupMode.ACTIVE_V2_READY })
        for ((entry, decision) in entries.zip(decisions)) {
            assertEquals(entry, decision.entryPoint)
            assertEquals(ActiveLedgerState("main_v2", 1, time), decision.activeLedgerState)
            assertTrue(decision.autoCaptureAllowed && decision.formalWriteAllowed)
            assertFalse(decision.legacyWriterAllowed)
        }
        assertEquals(StartupMode.ACTIVE_V2_READY, coordinator().evaluateStartup(ui, "other").mode)
        LedgerV2Database(v2).use {
            val sql = it.writableDatabase()
            assertEquals(1, sql.count("ledgers"))
            assertEquals(LedgerV2DefaultSeed.defaultCategories("main_v2", time).size, sql.count("categories"))
            assertEquals(LedgerV2DefaultSeed.defaultAccounts("main_v2", time).size, sql.count("accounts"))
        }
    }

    @Test
    fun servicesPauseBeforeUiWithoutCollectingOrLeakingHistory() {
        val sha = legacy()
        val entries = listOf(service, StartupEntryPoint.ACCESSIBILITY_SERVICE, worker, ui)
        for ((index, entry) in entries.withIndex()) {
            val gate = coordinator()
            val decision = gate.evaluateStartup(entry, nowMs = time + index)
            assertStopped(decision, StartupMode.UPGRADE_REQUIRED_PAUSED)
            assertEquals(CapturePauseWindow(time, null, "upgrade_pending"), decision.activePauseWindow)
            assertEquals(listOf(decision.activePauseWindow), gate.readMarker()?.pauseWindows)
            assertThrows(LedgerValidationException::class.java) { gate.assertWriteAllowed(entry, 0L) }
            assertNoSensitiveData()
        }
        assertFalse(v2.exists())
        assertArrayEquals(sha, digest())
    }

    @Test
    fun spaceIncludesBothSidecarsAndRejectsOneByteShort() {
        old.writeBytes(ByteArray(10))
        File("${old.path}-wal").writeBytes(ByteArray(20))
        File("${old.path}-shm").writeBytes(ByteArray(30))
        val gate = LedgerStartupCoordinator(old, v2, marker, FreeSpaceProvider {
            assertEquals(folder.root, it)
            316L
        }, minOverheadBytes = 17L, spaceMultiplier = 5L)
        assertEquals(SpaceCheckResult(false, 317L, 316L, 60L), gate.checkUpgradeStorageSpace())
    }

    @Test
    fun insufficientSpaceKeepsOldBytesAndCanRetryAfterExpansion() {
        val sha = legacy()
        var bytes = 0L
        val gate = LedgerStartupCoordinator(old, v2, marker, FreeSpaceProvider { bytes })
        val blocked = gate.stageLegacyUpgrade(candidate, nowMs = time)
        assertEquals(UpgradeFailureCode.INSUFFICIENT_STORAGE, blocked.failureCode)
        assertFalse(blocked.succeeded)
        val space = requireNotNull(blocked.spaceCheck)
        assertEquals(4L * space.legacyTotalBytes + 16L * 1024 * 1024, space.requiredBytes)
        assertFalse(v2.exists())
        assertEquals(UpgradeStage.UPGRADE_PENDING, gate.readMarker()?.stage)
        assertArrayEquals(sha, digest())
        bytes = space.requiredBytes
        assertTrue(gate.stageLegacyUpgrade(candidate).succeeded)
        assertEquals(time, gate.readMarker()?.pauseWindows?.single()?.startedAtMs)
        assertArrayEquals(sha, digest())
    }

    private class Crash : RuntimeException()

    @Test
    fun crashBeforeCopyAndBeforeCommitRebuildsAllCandidatesWithoutAppending() {
        val sha = legacy()
        assertThrows(Crash::class.java) {
            coordinator().stageLegacyUpgrade(candidate, nowMs = time, faultHook = object : UpgradeFaultHook {
                override fun beforeStagingBuild() = throw Crash()
            })
        }
        assertFalse(v2.exists())
        assertEquals(UpgradeStage.MIGRATION_STAGING, coordinator().readMarker()?.stage)
        assertStopped(coordinator().evaluateStartup(service), StartupMode.UPGRADE_REQUIRED_PAUSED)
        val report = stage()
        assertThrows(Crash::class.java) {
            coordinator().confirmLegacyUpgrade(report, faultHook = object : UpgradeFaultHook {
                override fun afterStagingBeforeSwitch() = throw Crash()
            })
        }
        LedgerV2Database(v2).use { db ->
            assertNull(db.getActiveLedgerState())
            assertEquals(LedgerStatus.STAGING, db.getLedgerMeta(candidate)?.status)
            db.createStagingLedger("orphan", seedDefaults = true)
        }
        val paused = coordinator().evaluateStartup(worker)
        assertStopped(paused, StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertEquals(time, paused.activePauseWindow?.startedAtMs)
        val rebuilt = stage()
        assertEquals(report.candidateSummary, rebuilt.candidateSummary)
        LedgerV2Database(v2).use { db ->
            assertNull(db.getLedgerMeta("orphan"))
            assertEquals(1, db.writableDatabase().count("ledgers"))
            for (table in listOf("transactions", "account_entries", "source_links")) {
                assertEquals(2, db.writableDatabase().count(table))
            }
            assertTrue(db.runForeignKeyCheck().isEmpty())
        }
        assertNoSensitiveData()
        coordinator().confirmLegacyUpgrade(rebuilt)
        assertArrayEquals(sha, digest())
    }

    @Test
    fun crashAfterCommitRepairsMarkerAndClosesPauseExactlyOnce() {
        val sha = legacy()
        val report = stage()
        assertThrows(Crash::class.java) {
            coordinator().confirmLegacyUpgrade(report, nowMs = time + 20, faultHook = object : UpgradeFaultHook {
                override fun afterSwitchBeforeMarkerUpdate() = throw Crash()
            })
        }
        val stale = requireNotNull(coordinator().readMarker())
        assertEquals(UpgradeStage.MIGRATION_STAGING, stale.stage)
        assertNull(stale.pauseWindows.single().endedAtMs)
        val resumed = coordinator().evaluateStartup(service, nowMs = time + 30)
        assertEquals(StartupMode.ACTIVE_V2_READY, resumed.mode)
        assertEquals(ActiveLedgerState(candidate, 1, time + 20), resumed.activeLedgerState)
        assertEquals(UpgradeStage.ACTIVE_V2, resumed.marker?.stage)
        assertNull(resumed.marker?.pendingCandidateLedgerId)
        assertNull(resumed.activePauseWindow)
        assertEquals(listOf(CapturePauseWindow(time + 10, time + 30, "upgrade_pending")), resumed.closedPauseWindows)
        assertEquals(UpgradeFailureCode.ALREADY_ACTIVE_V2, coordinator().stageLegacyUpgrade("duplicate").failureCode)
        assertEquals(resumed.marker, coordinator().readMarker())
        assertNoSensitiveData()
        assertArrayEquals(sha, digest())
    }

    @Test
    fun backgroundGateDuringConfirmationCannotInvalidateVerifiedCandidate() {
        val sha = legacy()
        val report = stage()
        assertThrows(LedgerValidationException::class.java) { coordinator().assertWriteAllowed(worker, 0L) }
        assertStopped(coordinator().evaluateStartup(service), StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertEquals(candidate, coordinator().confirmLegacyUpgrade(report).activeLedgerState.activeLedgerId)
        assertEquals(1, coordinator().readMarker()?.pauseWindows?.size)
        assertArrayEquals(sha, digest())
    }

    @Test
    fun invalidMarkerOrChangedSourceCannotPromoteAnOldReport() {
        legacy()
        val report = stage()
        val saved = marker.readText()
        marker.writeText(saved + "garbage")
        assertThrows(LedgerValidationException::class.java) { coordinator().confirmLegacyUpgrade(report) }
        recovery()
        assertEquals(saved + "garbage", marker.readText())
        marker.writeText(saved)
        SQLiteDatabase.openDatabase(old.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE transactions SET amount_cents = amount_cents + 1 WHERE id = 1")
        }
        val sha = digest()
        assertThrows(LedgerValidationException::class.java) { coordinator().confirmLegacyUpgrade(report) }
        assertStopped(coordinator().evaluateStartup(worker), StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertArrayEquals(sha, digest())
    }

    @Test
    fun invalidHistoryStaysPausedAndCannotBeConfirmed() {
        legacy()
        SQLiteDatabase.openDatabase(old.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE transactions SET amount_cents = -1 WHERE id = 1")
        }
        val sha = digest()
        val result = coordinator().stageLegacyUpgrade(candidate)
        assertEquals(UpgradeFailureCode.MIGRATION_VERIFICATION_FAILED, result.failureCode)
        val report = requireNotNull(result.verificationReport)
        assertFalse(report.passed)
        assertThrows(LedgerValidationException::class.java) { coordinator().confirmLegacyUpgrade(report) }
        assertStopped(coordinator().evaluateStartup(worker), StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertArrayEquals(sha, digest())
    }

    @Test
    fun missingV2NeverRecreatesOrFallsBackToLegacy() {
        val sha = promote()
        assertTrue(v2.delete())
        assertTrue(requireNotNull(recovery().unrecoveredScopeHint).contains("新库丢失"))
        assertUnreadable()
        assertFalse(v2.exists())
        assertArrayEquals(sha, digest())
    }

    @Test
    fun garbageV2SurvivesEveryReadOnlyProbeByteForByte() {
        val sha = promote()
        val garbage = Random(42).nextBytes(8192)
        v2.writeBytes(garbage)
        assertTrue(requireNotNull(recovery().unrecoveredScopeHint).contains("请勿覆盖安装旧版"))
        assertUnreadable()
        assertArrayEquals(garbage, v2.readBytes())
        assertArrayEquals(sha, digest())
    }

    @Test
    fun corruptOrUnknownMarkerBlocksEvenWithNoDatabase() {
        for (text in listOf("{broken", """{"schemaVersion":2}""", "[]", "")) {
            marker.writeText(text)
            recovery()
            assertEquals(text, marker.readText())
            assertFalse(v2.exists())
        }
    }

    @Test
    fun orphanSidecarsAreNotAFreshInstall() {
        val wal = File("${old.path}-wal").apply { writeText("wal") }
        assertStopped(coordinator().evaluateStartup(service), StartupMode.UPGRADE_REQUIRED_PAUSED)
        assertEquals(UpgradeFailureCode.LEGACY_MISSING, coordinator().stageLegacyUpgrade(candidate).failureCode)
        val shm = File("${v2.path}-shm").apply { writeText("shm") }
        recovery()
        assertFalse(v2.exists())
        assertEquals("wal", wal.readText())
        assertEquals("shm", shm.readText())
    }

    @Test
    fun uninitializedV2WithoutLegacyAndMissingCoreTableBlockCreation() {
        LedgerV2Database(v2).close()
        recovery()
        assertFalse(marker.exists())
        SQLiteDatabase.openDatabase(v2.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE active_ledger_state")
        }
        val damaged = v2.readBytes()
        recovery()
        assertUnreadable()
        assertArrayEquals(damaged, v2.readBytes())
    }

    @Test
    fun foreignKeyViolationStopsStartupEvenWhenIntegrityIsOk() {
        val sha = promote()
        SQLiteDatabase.openDatabase(v2.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.setForeignKeyConstraintsEnabled(false)
            it.execSQL("UPDATE account_entries SET account_id = 'unknown'")
            it.rawQuery("PRAGMA integrity_check", null).use { c -> assertTrue(c.moveToFirst() && c.getString(0) == "ok") }
            it.rawQuery("PRAGMA foreign_key_check", null).use { c -> assertTrue(c.moveToFirst()) }
        }
        val damaged = v2.readBytes()
        recovery()
        assertUnreadable()
        assertArrayEquals(damaged, v2.readBytes())
        assertArrayEquals(sha, digest())
    }

    @Test
    fun missingMarkerIsRepairedButOlderGenerationAndInvalidPointersAreBlocked() {
        val sha = promote()
        assertTrue(marker.delete())
        val ready = coordinator().evaluateStartup(worker)
        assertEquals(StartupMode.ACTIVE_V2_READY, ready.mode)
        assertEquals(1L, coordinator().readMarker()?.switchGeneration)
        val original = marker.readText()
        marker.writeText(JSONObject(original).put("switchGeneration", 2L).toString())
        assertEquals(2L, coordinator().readMarker()?.switchGeneration)
        recovery()
        assertEquals(2L, coordinator().readMarker()?.switchGeneration)
        marker.writeText(original)
        LedgerV2Database(v2).use { it.writableDatabase().execSQL("UPDATE ledgers SET status = 'staging'") }
        recovery()
        assertUnreadable()
        SQLiteDatabase.openDatabase(v2.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DELETE FROM active_ledger_state")
        }
        recovery()
        assertEquals(original, marker.readText())
        assertArrayEquals(sha, digest())
    }

    private fun expense(id: String) = RecordExpenseCommand(
        amountCents = 3456L, accountId = "v1_acc_1", categoryId = "v1_cat_1", occurredAt = time + 100, txId = id,
    )

    private fun rejectLateCallback(ledgerId: String, generation: Long) {
        assertThrows(GenerationMismatchException::class.java) { coordinator().assertWriteAllowed(service, generation) }
        LedgerV2Database(v2).use { db ->
            val ctx = OperationContext(ledgerId, generation, "late", "late-hash")
            assertThrows(GenerationMismatchException::class.java) {
                LedgerWriteEngine(db).recordExpense(ctx, expense("late"))
            }
        }
    }

    @Test
    fun recoveryExportsLatestAddEditAndVoidAndRejectsBothStaleGenerations() {
        val sha = promote()
        rejectLateCallback(candidate, 0L)
        val state = coordinator().assertWriteAllowed(ui, 1L)
        fun context(id: String) = OperationContext(state.activeLedgerId, state.switchGeneration, id, "hash-$id")
        LedgerV2Database(v2).use { db ->
            val engine = LedgerWriteEngine(db)
            engine.recordExpense(context("add"), expense("new"))
            engine.editTransaction(context("edit"), EditTransactionCommand("v1_tx_1", 1L, FieldPatch.Set(8765L)))
            engine.voidTransaction(context("void"), VoidTransactionCommand("v1_tx_2", 1L))
        }
        val report = coordinator().inspectPostSwitchRecovery(time + 200)
        assertTrue(report.activeV2Readable)
        assertEquals(state, report.activeLedgerState)
        assertTrue(report.hasPostSwitchChanges)
        assertEquals(3L, report.currentRevision)
        assertFalse(report.directRollbackToLegacyAllowed)
        val backup = requireNotNull(report.backupExport)
        assertEquals(3L, backup.revision)
        assertEquals(1L, backup.switchGeneration)
        assertEquals(time + 200, backup.exportedAtMs)
        val rows = JSONObject(backup.jsonContent).getJSONArray("transactions")
        val byId = (0 until rows.length()).map { rows.getJSONObject(it) }.associateBy { it.getString("id") }
        assertEquals(setOf("new", "v1_tx_1", "v1_tx_2"), byId.keys)
        assertEquals(3456L, byId.getValue("new").getLong("amount_cents"))
        assertEquals(8765L, byId.getValue("v1_tx_1").getLong("amount_cents"))
        assertEquals("voided", byId.getValue("v1_tx_2").getString("status"))
        assertEquals(10000L - 3456L - 8765L, backup.overview.verifiedTotalBalanceCents)

        LedgerV2Database(v2).use { db ->
            val engine = LedgerBackupEngine(db)
            val preview = engine.stageRestorePreview(backup.jsonContent, "restored")
            assertEquals(2L, engine.commitRestore(preview).activeLedgerState.switchGeneration)
        }
        rejectLateCallback("restored", 1L)
        assertEquals("restored", coordinator().assertWriteAllowed(worker, 2L).activeLedgerId)
        assertEquals(2L, coordinator().readMarker()?.switchGeneration)
        assertArrayEquals(sha, digest())
    }
}
