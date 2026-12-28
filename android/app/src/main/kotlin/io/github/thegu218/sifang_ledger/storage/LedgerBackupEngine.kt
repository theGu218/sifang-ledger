package io.github.thegu218.sifang_ledger.storage

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.thegu218.sifang_ledger.ledger.ClueSourceKind
import io.github.thegu218.sifang_ledger.ledger.SourceEventType
import io.github.thegu218.sifang_ledger.ledger.SourceLinkDisposition
import io.github.thegu218.sifang_ledger.storage.BackupDiagnosticSeverity.ERROR
import io.github.thegu218.sifang_ledger.storage.BackupDiagnosticSeverity.WARNING
import io.github.thegu218.sifang_ledger.storage.LedgerBackupConstants.APP_TAG
import io.github.thegu218.sifang_ledger.storage.LedgerBackupConstants.MAX_BACKUP_BYTES
import io.github.thegu218.sifang_ledger.storage.LedgerBackupConstants.SCHEMA_VERSION_V1
import io.github.thegu218.sifang_ledger.storage.LedgerBackupConstants.SCHEMA_VERSION_V2
import io.github.thegu218.sifang_ledger.storage.LedgerV2Constants.TOTAL_BUDGET_CATEGORY_ID
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** 正式账本备份。预检只读文件内容，预览只写隔离账本，确认时才更换全局指针。 */
class LedgerBackupEngine(private val database: LedgerV2Database) {
    /** 在同一读取快照内导出正式记录，未决线索只计数，不读取原文。 */
    fun exportActiveLedgerJson(
        ledgerId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): BackupExportResult = database.readSnapshot(ledgerId) { db, meta, state ->
        val root = JSONObject().put("app", APP_TAG).put("schemaVersion", SCHEMA_VERSION_V2)
            .put("exportedAtMs", nowMs).put("timezoneId", meta.timezoneId)
        for (table in BackupTable.entries) {
            val rows = JSONArray()
            val sql = "SELECT ${table.columns.joinToString()} FROM ${table.sqlName} WHERE ledger_id = ? ORDER BY id"
            db.rawQuery(sql, arrayOf(meta.ledgerId)).use { c ->
                while (c.moveToNext()) {
                    val row = JSONObject()
                    table.columns.forEachIndexed { index, column ->
                        val value = when (c.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                            Cursor.FIELD_TYPE_INTEGER -> c.getLong(index)
                            Cursor.FIELD_TYPE_STRING -> c.getString(index)
                            else -> invalid("无法导出字段 ${table.sqlName}.$column，存储类型错误")
                        }
                        row.put(column, value)
                    }
                    rows.put(row)
                }
            }
            root.put(table.section, rows)
        }
        val overview = db.overview(meta)
        val count = overview.openReviewCount
        val warnings = if (count == 0) emptyList() else listOf(
            BackupDiagnostic(WARNING, "reviewItems", message = "有 $count 条未入账待核对线索未写入备份，建议先核对。"),
        )
        BackupExportResult(
            meta.ledgerId, meta.revision, state.switchGeneration, SCHEMA_VERSION_V2, nowMs,
            root.toString(), overview.copy(openReviewCount = 0), count, warnings,
        )
    }

    /** 纯内存预检，不依赖数据库是否打开。 */
    fun precheckBackupJson(
        jsonText: String,
        defaultTimezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
    ): BackupPrecheckReport = precheckBackupJson(jsonText, defaultTimezoneId, 0L) { }

    // 预览复用同一次预检的已验证行，不重复解析，也不把用户数据缓存到引擎实例。
    private fun precheckBackupJson(
        jsonText: String,
        defaultTimezoneId: String,
        nowMs: Long,
        accept: (BackupRows) -> Unit,
    ): BackupPrecheckReport = BackupReader().read(jsonText, defaultTimezoneId, nowMs, accept)

    /** 预检通过后，在一个写事务里重建并核对候选账本，保留确认所需的代次和修订号。 */
    fun stageRestorePreview(
        jsonText: String,
        candidateLedgerId: String,
        defaultTimezoneId: String = LedgerV2Constants.DEFAULT_TIMEZONE_ID,
        nowMs: Long = System.currentTimeMillis(),
    ): RestoreStagingPreview {
        lateinit var rows: BackupRows
        val report = precheckBackupJson(jsonText, defaultTimezoneId, nowMs) { rows = it }
        if (!report.valid) invalid(report.errors.first().message)
        val backup = report.backupOverview ?: invalid("缺少备份摘要")
        return database.inWriteTransaction { db ->
            if (candidateLedgerId.isBlank() || database.getLedgerMeta(candidateLedgerId) != null) {
                invalid("候选账本编号为空或已存在")
            }
            val state = database.getActiveLedgerState()
            val current = state?.let { requireMeta(it.activeLedgerId) }
            val existing = current?.let { db.overview(it) }
            database.createStagingLedger(candidateLedgerId, backup.timezoneId, seedDefaults = false, nowMs = nowMs)
            for ((table, records) in rows) {
                val placeholders = table.columns.joinToString { "?" }
                val sql = "INSERT INTO ${table.sqlName} (ledger_id, ${table.columns.joinToString()}) " +
                    "VALUES (?, $placeholders)"
                db.compileStatement(sql).use { statement ->
                    statement.bindString(1, candidateLedgerId)
                    for (row in records) {
                        table.columns.forEachIndexed { i, key ->
                            val value = row.json.opt(key)
                            when {
                                value === JSONObject.NULL -> statement.bindNull(i + 2)
                                value is String -> statement.bindString(i + 2, value)
                                value is Int -> statement.bindLong(i + 2, value.toLong())
                                value is Long -> statement.bindLong(i + 2, value)
                                else -> invalid("预检后字段异常：$key")
                            }
                        }
                        statement.executeInsert()
                    }
                }
            }
            val staged = db.verifyCandidate(requireMeta(candidateLedgerId), backup)
            val (integrity, violations) = verifyDatabase()
            val warnings = report.warnings.toMutableList()
            if (existing != null) {
                warnings += BackupDiagnostic(WARNING, "database", message = "确认后将替换当前账本，建议先备份现账。")
                if (existing.openReviewCount > 0) {
                    warnings += BackupDiagnostic(
                        WARNING, "reviewItems", message = "现账有 ${existing.openReviewCount} 条待核对线索不会转入新账，建议先核对。",
                    )
                }
            }
            RestoreStagingPreview(
                candidateLedgerId, backup.schemaVersion, report, staged, current?.ledgerId,
                state?.switchGeneration, current?.revision, existing,
                Math.subtractExact(staged.verifiedTotalBalanceCents, existing?.verifiedTotalBalanceCents ?: 0L),
                integrity, violations, warnings, readyToCommit = true,
            )
        }
    }

    /** 确认时在写锁内重新比对现账和候选，任一复查失败均回滚整次切换。 */
    fun commitRestore(
        preview: RestoreStagingPreview,
        nowMs: Long = System.currentTimeMillis(),
    ): RestoreCommitResult = database.inWriteTransaction { db ->
        if (!preview.readyToCommit || !preview.precheck.valid || preview.precheck.errors.isNotEmpty() ||
            preview.backupOverview != preview.precheck.backupOverview ||
            preview.sourceSchemaVersion != preview.backupOverview.schemaVersion
        ) invalid("恢复预览无效，请重新预览")
        val id = preview.candidateLedgerId
        val meta = requireMeta(id)
        if (meta.status != LedgerStatus.STAGING) invalid("只能启用暂存账本")
        val state = database.getActiveLedgerState()
        if (preview.currentLedgerId == null) {
            if (state != null) throw GenerationMismatchException("预览后账本已初始化，请重新预览")
        } else {
            if (state == null || state.activeLedgerId != preview.currentLedgerId ||
                state.switchGeneration != preview.expectedCurrentGeneration
            ) throw GenerationMismatchException("活跃账本已切换，请重新预览")
            if (database.getLedgerMeta(state.activeLedgerId)?.revision != preview.expectedCurrentRevision) {
                throw VersionConflictException("恢复确认期间当前账本发生了新写入，请重新预览对比")
            }
        }
        val overview = db.verifyCandidate(meta, preview.backupOverview)
        val next = if (state == null) database.activateInitialStagingLedger(id, nowMs)
            else database.switchActiveLedger(id, state.switchGeneration, nowMs)
        verifyDatabase()
        if (database.getActiveLedgerState() != next) invalid("切换后启用账本指针校验失败")
        RestoreCommitResult(next, id, state?.activeLedgerId, overview, preview.sourceSchemaVersion)
    }

    /** 仅丢弃指定暂存账本。按外键依赖逆序清理，交易自引用在同一条删除语句内解除。 */
    fun cancelRestore(candidateLedgerId: String): RestoreCancelResult = database.inWriteTransaction { db ->
        val state = database.getActiveLedgerState()
        val meta = database.getLedgerMeta(candidateLedgerId)
            ?: return@inWriteTransaction RestoreCancelResult(candidateLedgerId, false, state)
        if (meta.status != LedgerStatus.STAGING || state?.activeLedgerId == candidateLedgerId) {
            invalid("仅允许清理未启用的暂存账本")
        }
        val tables = listOf("import_rows", "import_batches", "review_items", "operation_receipts") +
            BackupTable.entries.reversed().map { it.sqlName } + "ledgers"
        for (name in tables) db.delete(name, "ledger_id = ?", arrayOf(candidateLedgerId))
        if (database.getLedgerMeta(candidateLedgerId) != null || database.runForeignKeyCheck().isNotEmpty() ||
            database.getActiveLedgerState() != state
        ) invalid("取消恢复后校验失败")
        RestoreCancelResult(candidateLedgerId, true, state)
    }

    private fun requireMeta(id: String) = database.getLedgerMeta(id) ?: invalid("账本不存在")

    private fun verifyDatabase(): Pair<List<String>, List<String>> {
        val integrity = database.runIntegrityCheck()
        val violations = database.runForeignKeyCheck()
        if (integrity != listOf("ok") || violations.isNotEmpty()) invalid("账本完整性或外键检查失败")
        return integrity to violations
    }

    private fun SQLiteDatabase.verifyCandidate(meta: LedgerMeta, backup: BackupLedgerOverview): BackupLedgerOverview {
        // 来源版本和旧文件是否提供规则是文件属性，不能由新库的建表版本或规则数推断。
        val actual = overview(meta).copy(schemaVersion = backup.schemaVersion, includesPayeeRules = backup.includesPayeeRules)
        if (actual != backup) invalid("暂存账本与预检摘要不一致，请重新预览")
        return actual
    }

    /** 从真实表独立统计，包含现账尚未处理的线索，余额仅累加生效分录。 */
    private fun SQLiteDatabase.overview(meta: LedgerMeta): BackupLedgerOverview {
        fun scalar(sql: String) = rawQuery(sql, arrayOf(meta.ledgerId)).use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        fun count(table: String, condition: String = "") =
            scalar("SELECT COUNT(*) FROM $table WHERE ledger_id = ? $condition").toInt()
        val initial = scalar("SELECT COALESCE(SUM(initial_balance_cents), 0) FROM accounts WHERE ledger_id = ?")
        val delta = scalar("SELECT COALESCE(SUM(delta_cents), 0) FROM account_entries WHERE ledger_id = ? AND active = 1")
        val dates = rawQuery(
            "SELECT MIN(biz_date), MAX(biz_date) FROM transactions WHERE ledger_id = ?", arrayOf(meta.ledgerId),
        ).use {
            check(it.moveToFirst())
            it.getString(0) to it.getString(1)
        }
        return BackupLedgerOverview(
            SCHEMA_VERSION_V2, meta.timezoneId, count("categories"), count("accounts"), count("budgets"),
            count("payee_rules"), count("transactions"), count("account_entries"), count("source_links"),
            Math.addExact(initial, delta), count("transactions", "AND status = 'pending_account'"),
            count("transactions", "AND status = 'in_transit'"), count("review_items", "AND status = 'open'"),
            dates.first, dates.second,
        )
    }

    private fun invalid(message: String): Nothing = throw LedgerValidationException(message)
}


/** 唯一的表和列白名单。行内不携带 ledger_id，落库时一律绑定到候选账本。 */
private enum class BackupTable(
    val section: String,
    val sqlName: String,
    fields: String,
    legacyFields: String? = null,
) {
    CATEGORIES(
        "categories", "categories",
        "id name type icon_name color_value sort_order is_default archived created_at updated_at",
        "id name type icon_name color_value sort_order is_default",
    ),
    ACCOUNTS(
        "accounts", "accounts",
        "id name icon_name color_value initial_balance_cents sort_order is_default archived created_at updated_at",
        "id name icon_name color_value initial_balance_cents sort_order is_default",
    ),
    BUDGETS(
        "budgets", "budgets", "id year_month category_id amount_cents updated_at",
        "id year_month category_id amount_cents updated_at",
    ),
    RULES(
        "payeeRules", "payee_rules",
        "id direction payee_keyword normalized_keyword category_id default_note created_at updated_at",
        "id payee_keyword category_id default_note created_at",
    ),
    TRANSACTIONS(
        "transactions", "transactions",
        "id kind status amount_cents occurred_at occurred_time_estimated biz_date recorded_at platform channel " +
            "payee category_id note source related_tx_id record_version manual_overrides created_at updated_at",
        "id type amount_cents category_id account_id payee note occurred_at source external_id created_at updated_at",
    ),
    ENTRIES(
        "accountEntries", "account_entries",
        "id transaction_id account_id role delta_cents entry_at entry_date active created_at",
    ),
    LINKS(
        "sourceLinks", "source_links",
        "id transaction_id source_kind platform platform_account_scope event_type external_business_id " +
            "file_fingerprint row_index disposition raw_status created_at updated_at",
    );

    val columns = fields.split(' ')
    val legacyColumns = legacyFields?.split(' ')
}

private typealias BackupRows = Map<BackupTable, List<BackupRow>>

private class BadBackup(val diagnostic: BackupDiagnostic) : RuntimeException()

private fun reject(section: String, field: String?, message: String, index: Int? = null): Nothing =
    throw BadBackup(BackupDiagnostic(ERROR, section, index, field, message))

private val numericFields = setOf(
    "color_value", "sort_order", "is_default", "archived", "created_at", "updated_at", "initial_balance_cents",
    "amount_cents", "occurred_at", "occurred_time_estimated", "recorded_at", "record_version", "delta_cents",
    "entry_at", "active", "row_index",
)
private val legacyIds = setOf("id", "category_id", "account_id")
private val flags = setOf("is_default", "archived", "occurred_time_estimated", "active")

/** 行号从 1 开始。先按原始类型检查，再允许读取，避免 org.json 自动转换数字、布尔和文本。 */
private class BackupRow(val table: BackupTable, val index: Int, val json: JSONObject) {
    fun fail(key: String, reason: String): Nothing = reject(table.section, key, "$key：$reason", index)

    fun validateShape(legacy: Boolean) {
        val columns = if (legacy) requireNotNull(table.legacyColumns) else table.columns
        for (key in json.keys()) if (key !in columns) fail(key, "未知字段")
        for (key in columns) {
            val value = json.opt(key) ?: fail(key, "缺少字段")
            if (value === JSONObject.NULL) {
                val optional = when (table) {
                    BackupTable.TRANSACTIONS -> if (legacy) key == "external_id"
                        else key == "category_id" || key == "related_tx_id"
                    BackupTable.LINKS -> key == "transaction_id" || key == "row_index"
                    else -> false
                }
                if (!optional) fail(key, "不能为 null")
            } else if (key in numericFields || legacy && key in legacyIds) {
                if (value !is Int && value !is Long) fail(key, "必须是整数")
                if (key in flags && number(key) !in 0L..1L) fail(key, "只能为 0 或 1")
                if (key == "amount_cents" && number(key) <= 0) fail(key, "金额必须为正整数分")
            } else if (value !is String) fail(key, "必须是字符串")
        }
        if (legacy) {
            if (number("id") <= 0) fail("id", "旧编号必须为正整数")
        } else nonBlank("id")
    }

    val id get() = text("id")
    fun number(key: String) = (json.opt(key) as Number).toLong()
    fun text(key: String) = json.opt(key) as String
    fun nullable(key: String) = json.opt(key) as? String
    fun nonBlank(key: String) = text(key).also { if (it.isBlank()) fail(key, "不能为空白") }
}

/** 一次预检独享所有中间状态。旧版先检查原始五表，再转换为七表共用账务校验。 */
private class BackupReader {
    private val rows = BackupTable.entries.associateWith { mutableListOf<BackupRow>() }
    private val categories = rows.getValue(BackupTable.CATEGORIES)
    private val accounts = rows.getValue(BackupTable.ACCOUNTS)
    private val budgets = rows.getValue(BackupTable.BUDGETS)
    private val rules = rows.getValue(BackupTable.RULES)
    private val transactions = rows.getValue(BackupTable.TRANSACTIONS)
    private val entries = rows.getValue(BackupTable.ENTRIES)
    private val links = rows.getValue(BackupTable.LINKS)
    private val diagnostics = mutableListOf<BackupDiagnostic>()
    private var version: Int? = null
    private var includesRules = false
    private val monthPattern = Regex("[0-9]{4}-(0[1-9]|1[0-2])")
    private val datePattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    fun read(text: String, defaultZone: String, now: Long, accept: (BackupRows) -> Unit): BackupPrecheckReport {
        val overview = try {
            if (exceedsByteLimit(text)) {
                reject("envelope", null, "备份超过 50 MiB 大小限制")
            }
            val root = parseRoot(text.removePrefix("\uFEFF"))
            val rawVersion = root.opt("schemaVersion")
            version = when {
                rawVersion is Int -> rawVersion
                rawVersion is Long -> rawVersion.toInt().takeIf { it.toLong() == rawVersion }
                else -> null
            }
            includesRules = root.has("payeeRules")
            if (root.opt("app") != APP_TAG) reject("envelope", "app", "应用标识不匹配")
            val legacy = when (version) {
                SCHEMA_VERSION_V1 -> true
                SCHEMA_VERSION_V2 -> false
                else -> reject("envelope", "schemaVersion", "不支持的备份版本或版本类型错误")
            }
            val zone = envelope(root, legacy, defaultZone)
            if (legacy) convertLegacy(zone, now)
            validateLedger(zone)
        } catch (failure: BadBackup) {
            diagnostics += failure.diagnostic
            null
        } catch (_: JSONException) {
            diagnostics += BackupDiagnostic(ERROR, "envelope", message = "备份 JSON 格式损坏")
            null
        } catch (_: ArithmeticException) {
            diagnostics += BackupDiagnostic(ERROR, "accounts", message = "汇总金额超出整数范围")
            null
        }
        if (overview != null) accept(rows)
        return BackupPrecheckReport(overview != null, version, includesRules, overview, diagnostics.toList())
    }

    /** 超限即停，避免为了检查大小再给大文件分配一整份 UTF-8 字节数组。 */
    private fun exceedsByteLimit(text: String): Boolean {
        if (text.length > MAX_BACKUP_BYTES) return true
        if (text.length * 3L <= MAX_BACKUP_BYTES) return false
        var bytes = 0L
        var i = 0
        while (i < text.length) {
            val point = text.codePointAt(i)
            i += Character.charCount(point)
            bytes += when {
                point < 0x80 -> 1
                point < 0x800 -> 2
                point < 0x10000 -> 3
                else -> 4
            }
            if (bytes > MAX_BACKUP_BYTES) return true
        }
        return false
    }

    private fun parseRoot(text: String): JSONObject {
        if (text.startsWith('\uFEFF')) reject("envelope", null, "备份含有重复 BOM")
        checkTokens(text)
        val parser = JSONTokener(text)
        val root = parser.nextValue() as? JSONObject ?: reject("envelope", null, "备份根节点必须是对象")
        while (parser.more()) {
            if (parser.next() !in " \t\r\n") reject("envelope", null, "备份末尾有多余内容")
        }
        return root
    }

    /**
     * Android 的 JSONTokener 兼容裸文本、注释和八进制，并会覆盖同名键。
     * 先限制词法及嵌套深度，再由 JSONTokener 解析对象、数组及原始数值类型。
     */
    private fun checkTokens(text: String) {
        val keys = mutableListOf<MutableSet<String>>()
        val literal = Regex("""null|true|false|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
        fun malformed(): Nothing = reject("envelope", null, "备份不是规范 JSON")
        var i = 0
        while (i < text.length) {
            val start = i
            when (text[i++]) {
                ' ', '\t', '\n', '\r', ':', ',' -> Unit
                '{', '[' -> {
                    if (keys.size >= 32) reject("envelope", null, "备份嵌套过深")
                    keys.add(mutableSetOf())
                }
                '}', ']' -> if (keys.isEmpty()) malformed() else keys.removeAt(keys.lastIndex)
                '"' -> {
                    while (i < text.length && text[i] != '"') {
                        val c = text[i++]
                        if (c < ' ') malformed()
                        if (c == '\\') {
                            if (i == text.length || text[i++] !in "\"\\/bfnrtu") malformed()
                            if (text[i - 1] == 'u') {
                                repeat(4) {
                                    if (i == text.length || text[i++] !in "0123456789abcdefABCDEF") malformed()
                                }
                            }
                        }
                    }
                    if (i == text.length) malformed()
                    val end = ++i
                    while (i < text.length && text[i] in " \t\r\n") i++
                    if (i < text.length && text[i] == ':') {
                        val key = JSONTokener(text.substring(start, end)).nextValue() as? String ?: malformed()
                        if (keys.isEmpty()) malformed()
                        if (!keys.last().add(key)) reject("envelope", key, "重复字段：$key")
                    }
                }
                else -> {
                    while (i < text.length && text[i] !in " \t\r\n,]}") i++
                    if (!literal.matches(text.substring(start, i))) malformed()
                }
            }
        }
        if (keys.isNotEmpty()) malformed()
    }

    private fun envelope(root: JSONObject, legacy: Boolean, defaultZone: String): String {
        val tables = BackupTable.entries.filter { !legacy || it.legacyColumns != null }
        val allowed = tables.map { it.section } + listOf("app", "schemaVersion") +
            if (legacy) listOf("exportedAt") else listOf("exportedAtMs", "timezoneId")
        for (key in root.keys()) if (key !in allowed) reject("envelope", key, "未知顶层字段：$key")
        val zone = if (legacy) {
            if (root.has("exportedAt") && root.opt("exportedAt") !is String) {
                reject("envelope", "exportedAt", "导出时间必须是字符串")
            }
            defaultZone
        } else {
            val time = root.opt("exportedAtMs")
            if (time !is Long && time !is Int) reject("envelope", "exportedAtMs", "导出时间必须是整数")
            root.opt("timezoneId") as? String ?: reject("envelope", "timezoneId", "缺少有效时区")
        }
        if (zone !in TimeZone.getAvailableIDs()) reject("envelope", "timezoneId", "账本时区无效")
        for (table in tables) {
            val section = table.section
            if (legacy && table == BackupTable.RULES && !includesRules) {
                diagnostics += BackupDiagnostic(
                    WARNING, section, message = "旧版备份缺少私人规则（payeeRules），恢复后新账本没有私人规则，现账规则不会带入。",
                )
                continue
            }
            val array = root.opt(section) as? JSONArray ?: reject(section, section, "$section 缺失或不是数组")
            val ids = mutableSetOf<Any>()
            for (i in 0 until array.length()) {
                val obj = array.opt(i) as? JSONObject ?: reject(section, null, "表内记录必须是对象", i + 1)
                val row = BackupRow(table, i + 1, obj)
                row.validateShape(legacy)
                if (!ids.add(if (legacy) row.number("id") else row.id)) row.fail("id", "编号重复")
                rows.getValue(table) += row
            }
        }
        if (categories.isEmpty()) reject("categories", null, "分类不能为空")
        if (accounts.isEmpty()) reject("accounts", null, "账户不能为空")
        return zone
    }

    private fun convertLegacy(zone: String, now: Long) {
        val calendar = GregorianCalendar(TimeZone.getTimeZone(zone), Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            isLenient = false
        }
        fun BackupRow.readTime(key: String) {
            calendar.timeInMillis = number(key)
            if (calendar.get(Calendar.ERA) != GregorianCalendar.AD || calendar.get(Calendar.YEAR) !in 1..9999) {
                fail(key, "时间超出公历范围")
            }
        }
        for (row in categories + accounts) {
            val prefix = if (row.table == BackupTable.CATEGORIES) "v1_cat_" else "v1_acc_"
            row.json.put("id", prefix + row.number("id")).put("archived", 0)
                .put("created_at", now).put("updated_at", now)
        }
        val directions = categories.associate { it.id to it.text("type") }
        for (row in budgets) {
            val category = row.number("category_id")
            row.readTime("updated_at")
            row.json.put("id", "v1_budget_${row.number("id")}")
                .put("category_id", if (category == 0L) TOTAL_BUDGET_CATEGORY_ID else "v1_cat_$category")
        }
        for (row in rules) {
            val category = "v1_cat_${row.number("category_id")}"
            val direction = directions[category] ?: row.fail("category_id", "私人规则分类不存在")
            row.json.put("id", "v1_rule_${row.number("id")}").put("category_id", category)
                .put("direction", direction).put("updated_at", row.number("created_at"))
                .put("normalized_keyword", LedgerV2DefaultSeed.normalizeRuleKeyword(row.text("payee_keyword")))
        }
        val externalIds = mutableSetOf<String>()
        for (row in transactions) {
            val id = row.number("id")
            val type = CategoryType.fromCode(row.text("type")) ?: row.fail("type", "未知交易方向")
            if (row.text("source") !in listOf("manual", "import", "auto")) row.fail("source", "未知旧版来源")
            row.readTime("created_at")
            row.readTime("updated_at")
            row.readTime("occurred_at")
            val date = String.format(
                Locale.ROOT, "%04d-%02d-%02d", calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH) + 1,
                calendar.get(Calendar.DAY_OF_MONTH),
            )
            val raw = row.nullable("external_id").orEmpty()
            val platform = when (val prefix = raw.substringBefore(':', "")) {
                "wechat", "alipay" -> prefix
                else -> ""
            }
            val created = row.number("created_at")
            val amount = row.number("amount_cents")
            val txId = "v1_tx_$id"
            val entry = JSONObject().put("id", "v1_entry_$id").put("transaction_id", txId)
                .put("account_id", "v1_acc_${row.number("account_id")}").put("role", EntryRole.PRIMARY.code)
                .put("delta_cents", if (type == CategoryType.EXPENSE) -amount else amount)
                .put("entry_at", row.number("occurred_at")).put("entry_date", date).put("active", 1).put("created_at", created)
            entries += BackupRow(BackupTable.ENTRIES, row.index, entry)
            if (raw.isNotEmpty() && !externalIds.add(raw)) row.fail("external_id", "旧单号重复")
            if (raw.isNotBlank()) {
                // 旧指纹仅作线索，不能当作官方单号。保留单号前导零，不推测平台账号。
                val business = when {
                    ":fp:" in raw -> ""
                    platform.isNotEmpty() -> raw.substringAfter(':')
                    else -> raw
                }
                val link = JSONObject().put("id", "v1_link_$id").put("transaction_id", txId)
                    .put("source_kind", "bill_import").put("platform", platform).put("platform_account_scope", "")
                    .put("event_type", "payment").put("external_business_id", business).put("file_fingerprint", "")
                    .put("row_index", JSONObject.NULL).put("disposition", "active").put("raw_status", "")
                    .put("created_at", created).put("updated_at", row.number("updated_at"))
                links += BackupRow(BackupTable.LINKS, row.index, link)
            }
            row.json.put("id", txId).put("kind", type.code).put("status", "posted").put("occurred_time_estimated", 0)
                .put("biz_date", date).put("recorded_at", created).put("platform", platform).put("channel", "")
                .put("category_id", "v1_cat_${row.number("category_id")}").put("related_tx_id", JSONObject.NULL)
                .put("record_version", 1).put("manual_overrides", "")
            for (key in listOf("type", "external_id", "account_id")) row.json.remove(key)
        }
    }


    private fun validateLedger(zone: String): BackupLedgerOverview {
        val directions = categories.associate { row ->
            row.nonBlank("name")
            if (row.id == TOTAL_BUDGET_CATEGORY_ID) row.fail("id", "总预算保留编号不能用作分类")
            row.id to (CategoryType.fromCode(row.text("type")) ?: row.fail("type", "未知分类方向"))
        }
        val balances = accounts.associate { row ->
            row.nonBlank("name")
            row.id to row.number("initial_balance_cents")
        }.toMutableMap()
        val budgetKeys = mutableSetOf<Pair<String, String>>()
        for (row in budgets) {
            val month = row.text("year_month")
            if (!monthPattern.matches(month) || month.startsWith("0000")) row.fail("year_month", "月份无效")
            val category = row.text("category_id")
            if (category != TOTAL_BUDGET_CATEGORY_ID && directions[category] != CategoryType.EXPENSE) {
                row.fail("category_id", "预算分类不是有效支出分类")
            }
            if (!budgetKeys.add(month to category)) row.fail("category_id", "同月同分类预算重复")
        }
        val ruleKeys = mutableSetOf<Pair<RuleDirection, String>>()
        for (row in rules) {
            val direction = RuleDirection.fromCode(row.text("direction")) ?: row.fail("direction", "未知规则方向")
            val normalized = LedgerV2DefaultSeed.normalizeRuleKeyword(row.nonBlank("payee_keyword"))
            if (normalized != row.text("normalized_keyword")) row.fail("normalized_keyword", "与原关键词不符")
            if (directions[row.text("category_id")]?.code != direction.code) row.fail("category_id", "分类不存在或方向不符")
            if (!ruleKeys.add(direction to normalized)) row.fail("payee_keyword", "同方向关键词归一化后重复")
        }
        val txById = transactions.associateBy { it.id }
        validateTransactions(txById, directions)
        validateEntries(txById, balances)
        validateLinks(txById)
        return BackupLedgerOverview(
            requireNotNull(version), zone, categories.size, accounts.size, budgets.size, rules.size,
            transactions.size, entries.size, links.size, balances.values.fold(0L, Math::addExact),
            transactions.count { it.text("status") == TxStatus.PENDING_ACCOUNT.code },
            transactions.count { it.text("status") == TxStatus.IN_TRANSIT.code }, 0,
            transactions.minOfOrNull { it.text("biz_date") }, transactions.maxOfOrNull { it.text("biz_date") },
            includesRules,
        )
    }

    /** 纯公历日期不受本地夏令时跳变影响，世纪年须能被 400 整除才是闰年。 */
    private fun BackupRow.checkDate(key: String) {
        val date = text(key)
        if (!datePattern.matches(date)) fail(key, "日期格式应为 YYYY-MM-DD")
        val year = date.substring(0, 4).toInt()
        val last = when (date.substring(5, 7).toInt()) {
            2 -> if (year % 400 == 0 || year % 4 == 0 && year % 100 != 0) 29 else 28
            4, 6, 9, 11 -> 30
            1, 3, 5, 7, 8, 10, 12 -> 31
            else -> fail(key, "月份无效")
        }
        if (year == 0 || date.substring(8).toInt() !in 1..last) fail(key, "公历日期无效")
    }

    private fun validateTransactions(byId: Map<String, BackupRow>, categories: Map<String, CategoryType>) {
        val remaining = mutableMapOf<String, Long>()
        val children = mutableMapOf<String, MutableList<BackupRow>>()
        val ordered = ArrayList<BackupRow>(transactions.size)
        for (tx in transactions) {
            val kind = TxKind.fromCode(tx.text("kind")) ?: tx.fail("kind", "未知交易类型")
            val status = TxStatus.fromCode(tx.text("status")) ?: tx.fail("status", "未知交易状态")
            tx.checkDate("biz_date")
            tx.nonBlank("source")
            if (tx.number("record_version") < 1) tx.fail("record_version", "记录版本必须为正")
            if (status == TxStatus.PENDING_ACCOUNT && kind != TxKind.EXPENSE) tx.fail("status", "仅支出可待补账户")
            if ((status == TxStatus.IN_TRANSIT || status == TxStatus.RETURNED) && kind != TxKind.TRANSFER) {
                tx.fail("status", "只有转账可在途或已退回")
            }
            tx.nullable("category_id")?.let { id ->
                val expected = when (kind) {
                    TxKind.EXPENSE, TxKind.FEE -> CategoryType.EXPENSE
                    TxKind.INCOME -> CategoryType.INCOME
                    TxKind.TRANSFER, TxKind.REFUND -> tx.fail("category_id", "转账和退款不能指定分类")
                }
                if (categories[id] != expected) tx.fail("category_id", "分类不存在或方向错误")
            }
            val related = tx.nullable("related_tx_id")
            if (related == null) {
                if (kind == TxKind.REFUND) tx.fail("related_tx_id", "退款缺少原单")
                ordered += tx
                continue
            }
            val original = byId[related] ?: tx.fail("related_tx_id", "关联交易不存在")
            val originalKind = TxKind.fromCode(original.text("kind"))
            if (kind == TxKind.FEE && originalKind != TxKind.TRANSFER) tx.fail("related_tx_id", "手续费须关联转账")
            if (kind == TxKind.REFUND) {
                if (originalKind != TxKind.EXPENSE && originalKind != TxKind.FEE) {
                    tx.fail("related_tx_id", "退款须关联支出或手续费")
                }
                // 从可退余额逐笔扣减，避免累加多笔极大退款时溢出。
                if (status != TxStatus.VOIDED) {
                    if (original.text("status") == TxStatus.VOIDED.code) {
                        tx.fail("related_tx_id", "有效退款不能关联已作废原单")
                    }
                    val left = remaining[related] ?: original.number("amount_cents")
                    val amount = tx.number("amount_cents")
                    if (amount > left) tx.fail("amount_cents", "累计退款超过原单金额")
                    remaining[related] = left - amount
                }
            }
            children.getOrPut(related) { mutableListOf() } += tx
        }
        // 原单先于关联单落库，包括转账 → 手续费 → 退款。迭代处理，避免深链递归。
        var index = 0
        while (index < ordered.size) children.remove(ordered[index++].id)?.let { ordered.addAll(it) }
        if (children.isNotEmpty()) children.values.first().first().fail("related_tx_id", "交易存在循环引用")
        transactions.clear()
        transactions.addAll(ordered)
    }

    private fun validateEntries(byId: Map<String, BackupRow>, balances: MutableMap<String, Long>) {
        val active = mutableMapOf<String, MutableMap<EntryRole, BackupRow>>()
        for (entry in entries) {
            val tx = entry.text("transaction_id")
            val account = entry.text("account_id")
            if (tx !in byId) entry.fail("transaction_id", "分录交易不存在")
            val balance = balances[account] ?: entry.fail("account_id", "分录账户不存在")
            val role = EntryRole.fromCode(entry.text("role")) ?: entry.fail("role", "未知分录角色")
            entry.checkDate("entry_date")
            val delta = entry.number("delta_cents")
            if (delta == 0L) entry.fail("delta_cents", "分录金额不能为零")
            // 历史分录可能保留修改前的金额，不能按当前交易金额重算或计入余额。
            if (entry.number("active") == 0L) continue
            if (active.getOrPut(tx) { mutableMapOf() }.put(role, entry) != null) entry.fail("role", "生效分录角色重复")
            balances[account] = Math.addExact(balance, delta)
        }
        for (tx in transactions) {
            val actual = active[tx.id].orEmpty()
            val amount = tx.number("amount_cents")
            val kind = requireNotNull(TxKind.fromCode(tx.text("kind")))
            val expected = when (requireNotNull(TxStatus.fromCode(tx.text("status")))) {
                TxStatus.VOIDED, TxStatus.PENDING_ACCOUNT -> emptyMap()
                TxStatus.IN_TRANSIT -> mapOf(EntryRole.TRANSFER_OUT to -amount)
                TxStatus.RETURNED -> mapOf(EntryRole.TRANSFER_OUT to -amount, EntryRole.TRANSFER_RETURN to amount)
                TxStatus.POSTED -> when (kind) {
                    TxKind.TRANSFER -> mapOf(EntryRole.TRANSFER_OUT to -amount, EntryRole.TRANSFER_IN to amount)
                    TxKind.EXPENSE, TxKind.FEE -> mapOf(EntryRole.PRIMARY to -amount)
                    TxKind.INCOME, TxKind.REFUND -> mapOf(EntryRole.PRIMARY to amount)
                }
            }
            if (expected.keys != actual.keys) tx.fail("status", "生效分录的角色或笔数与交易状态不符")
            for ((role, delta) in expected) {
                val entry = actual.getValue(role)
                if (entry.number("delta_cents") != delta) entry.fail("delta_cents", "分录方向或金额与交易不符")
            }
        }
    }

    private fun validateLinks(byId: Map<String, BackupRow>) {
        val identities = mutableSetOf<List<String>>()
        val files = mutableSetOf<Pair<String, Long>>()
        for (row in links) {
            if (ClueSourceKind.fromCode(row.text("source_kind")) == null) row.fail("source_kind", "未知线索来源")
            if (SourceLinkDisposition.fromCode(row.text("disposition")) == null) row.fail("disposition", "未知来源处置")
            if (SourceEventType.fromCode(row.text("event_type")) == null) row.fail("event_type", "未知来源事件")
            row.nullable("transaction_id")?.let { if (it !in byId) row.fail("transaction_id", "来源关联的交易不存在") }
            // 两个部分唯一索引都保留已作废、已忽略的决定，不能只检查 active。
            val business = row.text("external_business_id")
            if (business.isNotEmpty()) {
                val key = listOf(row.text("platform"), row.text("platform_account_scope"), row.text("event_type"), business)
                if (!identities.add(key)) row.fail("external_business_id", "同一平台账户和事件的业务单号重复")
            }
            if (row.json.opt("row_index") !== JSONObject.NULL) {
                val index = row.number("row_index")
                if (index !in 0L..Int.MAX_VALUE.toLong()) row.fail("row_index", "来源行号超出范围")
                val file = row.text("file_fingerprint")
                if (file.isNotEmpty() && !files.add(file to index)) row.fail("row_index", "同一文件行重复")
            }
        }
    }
}
