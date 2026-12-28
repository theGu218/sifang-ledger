package io.github.thegu218.sifang_ledger.storage

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/** 四个入口共享同一份启动判定，不以主界面先启动为前提。 */
enum class StartupEntryPoint(val code: String) {
    MAIN_UI("main_ui"),
    NOTIFICATION_SERVICE("notification_service"),
    ACCESSIBILITY_SERVICE("accessibility_service"),
    BACKGROUND_WORKER("background_worker"),
}

enum class StartupMode(val code: String) {
    FRESH_INITIALIZED("fresh_initialized"),
    ACTIVE_V2_READY("active_v2_ready"),
    UPGRADE_REQUIRED_PAUSED("upgrade_required_paused"),
    READ_ONLY_RECOVERY_REQUIRED("read_only_recovery_required"),
}

enum class UpgradeStage(val code: String) {
    FRESH_INIT("fresh_init"),
    UPGRADE_PENDING("upgrade_pending"),
    MIGRATION_STAGING("migration_staging"),
    ACTIVE_V2("active_v2"),
    RECOVERY_REQUIRED("recovery_required"),
}

/** 仅记录暂停起止时刻和固定原因，不记录被暂停的事件。 */
data class CapturePauseWindow(val startedAtMs: Long, val endedAtMs: Long?, val reason: String)

/** 标记仅保存阶段、内部编号、代次和时间。账本选择以 SQLite 已提交的指针为准。 */
data class UpgradeMarker(
    val schemaVersion: Int = 1,
    val stage: UpgradeStage,
    val activeLedgerId: String? = null,
    val switchGeneration: Long? = null,
    val pendingCandidateLedgerId: String? = null,
    val pauseWindows: List<CapturePauseWindow> = emptyList(),
    val updatedAtMs: Long,
)

/** 各入口在打开写入器前使用的权限和恢复提示。 */
data class StartupDecision(
    val entryPoint: StartupEntryPoint,
    val mode: StartupMode,
    val autoCaptureAllowed: Boolean,
    val formalWriteAllowed: Boolean,
    val legacyWriterAllowed: Boolean,
    val activeLedgerState: ActiveLedgerState?,
    val marker: UpgradeMarker?,
    val activePauseWindow: CapturePauseWindow?,
    val closedPauseWindows: List<CapturePauseWindow>,
    val message: String,
    val unrecoveredScopeHint: String? = null,
)

fun interface FreeSpaceProvider {
    /** 返回目标目录所在卷的可用字节数。 */
    fun usableBytes(directory: File): Long
}

data class SpaceCheckResult(
    val sufficient: Boolean,
    val requiredBytes: Long,
    val availableBytes: Long,
    val legacyTotalBytes: Long,
)

enum class UpgradeFailureCode(val code: String) {
    INSUFFICIENT_STORAGE("insufficient_storage"),
    LEGACY_MISSING("legacy_missing"),
    RECOVERY_BLOCKED("recovery_blocked"),
    MIGRATION_VERIFICATION_FAILED("migration_verification_failed"),
    ALREADY_ACTIVE_V2("already_active_v2"),
}

/** 故障演练抛出的异常必须原样离开协调器，不能继续执行后续步骤。 */
interface UpgradeFaultHook {
    /** 已记录候选编号，尚未构造。 */
    fun beforeStagingBuild() {}
    /** 已核对候选，尚未提交切换。 */
    fun afterStagingBeforeSwitch() {}
    /** 已提交切换，尚未更新标记。 */
    fun afterSwitchBeforeMarkerUpdate() {}
}

data class StagedUpgradeResult(
    val succeeded: Boolean,
    val failureCode: UpgradeFailureCode? = null,
    val spaceCheck: SpaceCheckResult? = null,
    val verificationReport: MigrationVerificationReport? = null,
    val message: String,
)

data class PostSwitchRecoveryReport(
    val activeV2Readable: Boolean,
    val activeLedgerState: ActiveLedgerState?,
    val currentRevision: Long?,
    val hasPostSwitchChanges: Boolean,
    val directRollbackToLegacyAllowed: Boolean,
    val backupExport: BackupExportResult?,
    val unrecoveredScopeHint: String?,
    val message: String,
)

private const val PAUSE_REASON = "upgrade_pending"
private const val UNRECOVERED = "新库无法读取，旧库原件仅包含切换前历史，切换后的新增、编辑与撤销尚未恢复"

/** 进程内串行处理启动、构造和确认。日常写入事务仍须由写入引擎再次校验代次。 */
class LedgerStartupCoordinator(
    private val legacyDbFile: File,
    private val v2DbFile: File,
    private val markerFile: File,
    private val freeSpaceProvider: FreeSpaceProvider = FreeSpaceProvider { it.usableSpace },
    private val minOverheadBytes: Long = 16L * 1024L * 1024L,
    private val spaceMultiplier: Long = 4L,
) {
    private companion object {
        // 服务和主界面可以各自持有协调器实例。
        val lock = ReentrantLock()
        val preserveOriginal = DatabaseErrorHandler { throw LedgerValidationException("新库损坏，保留原件") }
    }

    private val markerTemp = File("${markerFile.path}.tmp")
    private fun filesOf(db: File) = listOf(db, File("${db.path}-wal"), File("${db.path}-shm"))

    /** 先检查标记和磁盘痕迹。任何无法核实的状态都不能触发默认建库。 */
    fun evaluateStartup(
        entryPoint: StartupEntryPoint,
        defaultLedgerId: String = "main_v2",
        timezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
        nowMs: Long = System.currentTimeMillis(),
    ): StartupDecision = lock.withLock {
        val marker = try {
            readMarker()
        } catch (_: Exception) {
            return recovery(entryPoint, null, "升级标记损坏或版本未知，切换后的变动尚未核实")
        }
        try {
            val oldFiles = filesOf(legacyDbFile)
            val newFiles = filesOf(v2DbFile)
            val paths = oldFiles + newFiles + markerFile + markerTemp
            if (paths.map { it.canonicalFile }.toSet().size != paths.size) {
                return recovery(entryPoint, marker, "账本、日志或标记路径冲突，原账和新账尚未核实")
            }
            val legacy = oldFiles.any { it.exists() }
            val hasV2 = newFiles.any { it.exists() }
            val enabled = marker?.stage == UpgradeStage.ACTIVE_V2 || marker?.stage == UpgradeStage.FRESH_INIT
            if (v2DbFile.exists()) {
                val state = try {
                    probe()
                } catch (_: Exception) {
                    return recovery(entryPoint, marker, if (legacy && enabled) {
                        "新库损坏，旧库原件不含切换后的新增、编辑与撤销，请勿覆盖安装旧版"
                    } else {
                        "新库无法通过只读检查，账本及后续变动尚未核实"
                    })
                }
                if (state != null) {
                    val generation = marker?.switchGeneration
                    if (generation != null && (generation > state.switchGeneration ||
                            generation == state.switchGeneration && marker.activeLedgerId != state.activeLedgerId)
                    ) {
                        return recovery(entryPoint, marker, "切换代次倒退或同代账本不符，最新变动尚未核实")
                    }
                    // 切换已提交但标记尚未写回时，只补标记和暂停结束时间，绝不重做迁移。
                    val active = markActive(marker, state, nowMs)
                    return decision(entryPoint, StartupMode.ACTIVE_V2_READY, active, "新账本已启用", state)
                }
                if (enabled || !legacy) {
                    return recovery(entryPoint, marker, "新库没有有效启用指针，账本和切换后变动尚未核实")
                }
            } else if (enabled || hasV2) {
                return recovery(entryPoint, marker, if (legacy) {
                    "新库丢失，旧原件不含切换后变动，请勿覆盖安装旧版"
                } else {
                    "新库丢失或仅剩日志，切换后变动尚未恢复"
                })
            }

            if (marker?.stage == UpgradeStage.RECOVERY_REQUIRED) {
                return recovery(entryPoint, marker, "上次恢复尚未完成，最新变动尚未核实")
            }
            if (legacy) {
                val windows = marker?.pauseWindows.orEmpty()
                val pending = UpgradeMarker(
                    stage = UpgradeStage.UPGRADE_PENDING,
                    // 等待确认期间，后台入口也会判定启动。保留候选编号供确认时核对，不赋予写权限。
                    pendingCandidateLedgerId = marker?.pendingCandidateLedgerId?.takeIf { v2DbFile.isFile },
                    pauseWindows = if (windows.any { it.endedAtMs == null }) windows
                        else windows + CapturePauseWindow(nowMs, null, PAUSE_REASON),
                    updatedAtMs = nowMs,
                )
                val saved = saveIfChanged(marker, pending)
                return decision(entryPoint, StartupMode.UPGRADE_REQUIRED_PAUSED, saved, "已暂停采集，请打开应用核对旧账")
            }
            if (marker != null || markerTemp.exists()) {
                return recovery(entryPoint, marker, "只剩升级痕迹，原账和切换后变动尚未恢复")
            }

            // 先留初始化痕迹。即使首次建库中断或新库随后丢失，也不能再次静默建空账。
            writeMarker(UpgradeMarker(stage = UpgradeStage.FRESH_INIT, updatedAtMs = nowMs))
            check((oldFiles + newFiles).none { it.exists() })
            val state = LedgerV2Database(v2DbFile).use {
                it.initializeActiveLedger(defaultLedgerId, timezoneId, seedDefaults = true, nowMs = nowMs)
            }
            check(probe() == state)
            val active = markActive(null, state, nowMs)
            decision(entryPoint, StartupMode.FRESH_INITIALIZED, active, "已初始化新账本", state)
        } catch (_: Exception) {
            recovery(entryPoint, marker, "无法核实新库或保存升级标记，新增、编辑与撤销尚未核实")
        }
    }

    private fun decision(
        entry: StartupEntryPoint,
        mode: StartupMode,
        marker: UpgradeMarker?,
        message: String,
        state: ActiveLedgerState? = null,
        hint: String? = null,
    ): StartupDecision {
        val windows = marker?.pauseWindows.orEmpty()
        return StartupDecision(
            entry, mode, autoCaptureAllowed = state != null, formalWriteAllowed = state != null,
            legacyWriterAllowed = false, activeLedgerState = state, marker = marker,
            activePauseWindow = windows.firstOrNull { it.endedAtMs == null },
            closedPauseWindows = windows.filter { it.endedAtMs != null },
            message = message, unrecoveredScopeHint = hint,
        )
    }

    private fun recovery(entry: StartupEntryPoint, marker: UpgradeMarker?, hint: String) =
        decision(entry, StartupMode.READ_ONLY_RECOVERY_REQUIRED, marker, "已停止写入，请只读检查并恢复账本", hint = hint)

    /** 只读探测不得调用默认损坏处理器，也不能通过建表修复缺表。仅空库或纯候选库可返回空指针。 */
    private fun probe(): ActiveLedgerState? = SQLiteDatabase.openDatabase(
        v2DbFile.path, null, SQLiteDatabase.OPEN_READONLY, preserveOriginal,
    ).use { db ->
        db.rawQuery("PRAGMA integrity_check", null).use {
            check(it.moveToFirst() && it.getString(0) == "ok" && !it.moveToNext())
        }
        db.rawQuery("PRAGMA foreign_key_check", null).use { check(!it.moveToFirst()) }
        db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { cursor ->
            val tables = buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            check(tables.containsAll(listOf(
                "ledgers", "active_ledger_state", "categories", "accounts", "budgets", "payee_rules",
                "transactions", "account_entries", "operation_receipts", "source_links", "review_items",
                "import_batches", "import_rows",
            )))
        }
        db.rawQuery(
            """
            SELECT s.singleton_id, s.active_ledger_id, s.switch_generation, s.updated_at,
                   l.status, l.schema_version, typeof(s.switch_generation), typeof(l.revision),
                   (SELECT COUNT(*) FROM ledgers WHERE status = 'active')
            FROM active_ledger_state s LEFT JOIN ledgers l ON l.ledger_id = s.active_ledger_id
            """, null,
        ).use { c ->
            if (!c.moveToFirst()) {
                db.rawQuery("SELECT 1 FROM ledgers WHERE status <> 'staging' LIMIT 1", null).use {
                    check(!it.moveToFirst())
                }
                null
            } else {
                check(c.count == 1 && c.getLong(0) == 1L && c.getString(1).isNotBlank() && c.getLong(2) > 0)
                check(c.getString(4) == LedgerStatus.ACTIVE.code && c.getLong(5) == LedgerV2Constants.SCHEMA_VERSION.toLong())
                check(c.getString(6) == "integer" && c.getString(7) == "integer" && c.getLong(8) == 1L)
                ActiveLedgerState(c.getString(1), c.getLong(2), c.getLong(3))
            }
        }
    }

    /** 旧库和两份日志均按真实大小计入，算术溢出时停止估算。 */
    fun checkUpgradeStorageSpace(): SpaceCheckResult {
        val total = filesOf(legacyDbFile).fold(0L) { bytes, file -> Math.addExact(bytes, file.length()) }
        val required = Math.addExact(Math.multiplyExact(total, spaceMultiplier), minOverheadBytes)
        val available = freeSpaceProvider.usableBytes(requireNotNull(v2DbFile.absoluteFile.parentFile))
        return SpaceCheckResult(available >= required, required, available, total)
    }

    /** 只构造并核对候选。即使核对通过，正式写入仍需等待用户确认。 */
    fun stageLegacyUpgrade(
        candidateLedgerId: String,
        timezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
        nowMs: Long = System.currentTimeMillis(),
        faultHook: UpgradeFaultHook? = null,
    ): StagedUpgradeResult = lock.withLock {
        val startup = evaluateStartup(StartupEntryPoint.MAIN_UI, nowMs = nowMs)
        when (startup.mode) {
            StartupMode.ACTIVE_V2_READY, StartupMode.FRESH_INITIALIZED ->
                return StagedUpgradeResult(false, UpgradeFailureCode.ALREADY_ACTIVE_V2, message = "已启用新库，禁止重复迁移")
            StartupMode.READ_ONLY_RECOVERY_REQUIRED ->
                return StagedUpgradeResult(false, UpgradeFailureCode.RECOVERY_BLOCKED, message = startup.message)
            StartupMode.UPGRADE_REQUIRED_PAUSED -> Unit
        }
        if (!legacyDbFile.isFile) {
            return StagedUpgradeResult(false, UpgradeFailureCode.LEGACY_MISSING, message = "缺少旧库主文件")
        }
        val space = checkUpgradeStorageSpace()
        if (!space.sufficient) {
            return StagedUpgradeResult(false, UpgradeFailureCode.INSUFFICIENT_STORAGE, space, message = "空间不足，仍暂停采集")
        }
        if (candidateLedgerId.isBlank()) throw LedgerValidationException("候选账本编号不能为空白")
        val staging = requireNotNull(startup.marker).copy(
            stage = UpgradeStage.MIGRATION_STAGING, pendingCandidateLedgerId = candidateLedgerId, updatedAtMs = nowMs,
        )
        writeMarker(staging)
        faultHook?.beforeStagingBuild()
        if (v2DbFile.exists()) {
            if (probe() != null) throw LedgerValidationException("已有启用账本，禁止重建")
        } else if (filesOf(v2DbFile).any { it.exists() }) {
            return StagedUpgradeResult(false, UpgradeFailureCode.RECOVERY_BLOCKED, space, message = "新库只剩日志，禁止重建")
        }
        val report = LedgerV2Database(v2DbFile).use { db ->
            discardStaging(db)
            LegacyV1MigrationEngine(db).migrateAndVerifyToStaging(legacyDbFile, candidateLedgerId, timezoneId, nowMs)
        }
        if (!report.passed) {
            return StagedUpgradeResult(false, UpgradeFailureCode.MIGRATION_VERIFICATION_FAILED, space, report, "候选核对失败")
        }
        StagedUpgradeResult(true, spaceCheck = space, verificationReport = report, message = "核对通过，等待确认切换")
    }

    /** 仅首次升级可清场。复用备份引擎的外键逆序清理和指针复核，在同一事务内丢弃旧候选。 */
    private fun discardStaging(database: LedgerV2Database) = database.inWriteTransaction { db ->
        check(database.getActiveLedgerState() == null)
        val ids = db.rawQuery("SELECT ledger_id FROM ledgers WHERE status = 'staging'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        val backup = LedgerBackupEngine(database)
        for (id in ids) check(backup.cancelRestore(id).discarded)
    }

    /** 确认不调用会初始化空库的启动路径。先复查来源及候选，提交后重新只读打开，再关闭暂停窗口。 */
    fun confirmLegacyUpgrade(
        report: MigrationVerificationReport,
        nowMs: Long = System.currentTimeMillis(),
        faultHook: UpgradeFaultHook? = null,
    ): MigrationPromotionResult = lock.withLock {
        if (!report.passed) throw LedgerValidationException("核对未通过，禁止切换")
        val marker = readMarker()
        if (marker == null || marker.stage !in setOf(UpgradeStage.MIGRATION_STAGING, UpgradeStage.UPGRADE_PENDING) ||
            marker.pendingCandidateLedgerId != report.candidateLedgerId || !legacyDbFile.isFile || !v2DbFile.isFile
        ) throw LedgerValidationException("升级状态或候选编号不符，请重新核对")
        val source = LegacyV1Reconciler().scan(legacyDbFile, report.timezoneId)
        if (source == null || source.mapping != report.idMapping || source.summarize() != report.legacySummary) {
            throw LedgerValidationException("旧库已变化或不可读，请重新核对")
        }
        faultHook?.afterStagingBeforeSwitch()
        val current = try {
            probe()
        } catch (e: Exception) {
            throw LedgerValidationException("新库只读检查失败，禁止切换", e)
        }
        if (current != null) throw LedgerValidationException("已有启用账本，禁止再次切换")
        val staging = saveIfChanged(marker, marker.copy(stage = UpgradeStage.MIGRATION_STAGING, updatedAtMs = nowMs))
        val result = LedgerV2Database(v2DbFile).use { db ->
            if (db.getLedgerMeta(report.candidateLedgerId)?.revision != 0L) {
                throw LedgerValidationException("候选账本已变化或不存在，请重新核对")
            }
            LegacyV1MigrationEngine(db).promoteVerifiedCandidate(report, expectedGeneration = 0L, nowMs = nowMs)
        }
        faultHook?.afterSwitchBeforeMarkerUpdate()
        check(probe() == result.activeLedgerState) { "切换后重新打开的账本指针不符" }
        markActive(staging, result.activeLedgerState, nowMs)
        result
    }

    /** 迟到请求保留原代次，即使恢复后账本可写也不能替换为新代次重放。 */
    fun assertWriteAllowed(
        entryPoint: StartupEntryPoint,
        expectedGeneration: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): ActiveLedgerState = lock.withLock {
        val decision = evaluateStartup(entryPoint, nowMs = nowMs)
        if (!decision.formalWriteAllowed) throw LedgerValidationException("当前处于${decision.mode.code}状态，禁止正式写入")
        if (entryPoint != StartupEntryPoint.MAIN_UI && !decision.autoCaptureAllowed) {
            throw LedgerValidationException("当前已暂停自动采集")
        }
        if (decision.activeLedgerState?.switchGeneration != expectedGeneration) {
            throw GenerationMismatchException("请求携带的切换代次已过期")
        }
        decision.activeLedgerState
    }

    /** 即使标记异常也允许保全可读新账。修订号和备份取自同一快照，任何情况都不直接退回旧库。 */
    fun inspectPostSwitchRecovery(nowMs: Long = System.currentTimeMillis()): PostSwitchRecoveryReport = lock.withLock {
        try {
            check(v2DbFile.isFile && probe() != null)
            LedgerV2Database(v2DbFile).use { db ->
                db.readSnapshot { _, meta, state ->
                    val backup = LedgerBackupEngine(db).exportActiveLedgerJson(nowMs = nowMs)
                    PostSwitchRecoveryReport(
                        true, state, meta.revision, hasPostSwitchChanges = meta.revision > 0L,
                        directRollbackToLegacyAllowed = false, backupExport = backup, unrecoveredScopeHint = null,
                        message = "已导出当前账本快照，请保留并与旧原件隔离核对",
                    )
                }
            }
        } catch (_: Exception) {
            PostSwitchRecoveryReport(
                false, null, null, hasPostSwitchChanges = false, directRollbackToLegacyAllowed = false,
                backupExport = null, unrecoveredScopeHint = UNRECOVERED, message = "无法取得完整快照，请保留原文件",
            )
        }
    }

    private fun markActive(previous: UpgradeMarker?, state: ActiveLedgerState, nowMs: Long): UpgradeMarker {
        val closed = previous?.pauseWindows.orEmpty().map {
            if (it.endedAtMs == null) it.copy(endedAtMs = nowMs) else it
        }
        return saveIfChanged(previous, UpgradeMarker(
            stage = UpgradeStage.ACTIVE_V2, activeLedgerId = state.activeLedgerId,
            switchGeneration = state.switchGeneration, pauseWindows = closed, updatedAtMs = nowMs,
        ))
    }

    private fun saveIfChanged(previous: UpgradeMarker?, next: UpgradeMarker): UpgradeMarker {
        if (previous != null && previous.copy(updatedAtMs = next.updatedAtMs) == next) return previous
        writeMarker(next)
        return next
    }

    /** 仅不存在时返回空。损坏标记不能伪装成首次启动，也不自动覆盖。 */
    fun readMarker(): UpgradeMarker? = lock.withLock {
        if (!markerFile.exists()) return null
        try {
            decodeMarker(markerFile.readText())
        } catch (e: Exception) {
            throw LedgerValidationException("升级标记损坏或版本未知", e)
        }
    }

    /** 同目录先刷盘再原子替换，不先删除目标。Android 7 使用系统同卷重命名。 */
    private fun writeMarker(marker: UpgradeMarker) {
        val directory = requireNotNull(markerFile.absoluteFile.parentFile)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        FileOutputStream(markerTemp).use {
            it.write(encodeMarker(marker).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        if (Build.VERSION.SDK_INT >= 26) {
            Files.move(markerTemp.toPath(), markerFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            check(markerTemp.renameTo(markerFile)) { "无法原子更新升级标记" }
        }
    }
}

/** 独立字段白名单，禁止将核对报告、异常详情或交易内容序列化进标记。 */
private fun encodeMarker(marker: UpgradeMarker): String = JSONObject()
    .put("schemaVersion", marker.schemaVersion)
    .put("stage", marker.stage.code)
    .put("activeLedgerId", marker.activeLedgerId ?: JSONObject.NULL)
    .put("switchGeneration", marker.switchGeneration ?: JSONObject.NULL)
    .put("pendingCandidateLedgerId", marker.pendingCandidateLedgerId ?: JSONObject.NULL)
    .put("pauseWindows", JSONArray().apply {
        for (window in marker.pauseWindows) {
            put(JSONObject().put("startedAtMs", window.startedAtMs)
                .put("endedAtMs", window.endedAtMs ?: JSONObject.NULL).put("reason", window.reason))
        }
    })
    .put("updatedAtMs", marker.updatedAtMs)
    .toString()

private fun decodeMarker(text: String): UpgradeMarker {
    val json = JSONObject(text)
    require(json.get("schemaVersion") == 1)
    val stage = UpgradeStage.entries.single { it.code == json.getString("stage") }
    val active = json.opt("activeLedgerId") as? String
    val generation = if (json.isNull("switchGeneration")) null else json.getLong("switchGeneration")
    val pending = json.opt("pendingCandidateLedgerId") as? String
    if (stage == UpgradeStage.ACTIVE_V2) {
        require(!active.isNullOrBlank() && generation != null && generation > 0)
    } else {
        require(active == null && generation == null)
    }
    when (stage) {
        UpgradeStage.MIGRATION_STAGING -> require(!pending.isNullOrBlank())
        UpgradeStage.UPGRADE_PENDING -> require(pending == null || pending.isNotBlank())
        else -> require(pending == null)
    }
    val rows = json.getJSONArray("pauseWindows")
    val windows = List(rows.length()) { index ->
        val row = rows.getJSONObject(index)
        require(row.getString("reason") == PAUSE_REASON)
        CapturePauseWindow(row.getLong("startedAtMs"), if (row.isNull("endedAtMs")) null else row.getLong("endedAtMs"), PAUSE_REASON)
    }
    val marker = UpgradeMarker(
        stage = stage, activeLedgerId = active, switchGeneration = generation, pendingCandidateLedgerId = pending,
        pauseWindows = windows, updatedAtMs = json.getLong("updatedAtMs"),
    )
    // 本地私有格式只接受自身写出的规范编码，拒绝宽松 JSON 解析器容忍的重复键、类型转换和尾部垃圾。
    require(encodeMarker(marker) == text)
    return marker
}
