package io.github.thegu218.sifang_ledger.storage

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

internal data class LegacyCategory(
    val id: Long, val name: String, val type: String, val icon: String,
    val color: Long, val sort: Long, val isDefault: Long,
)

internal data class LegacyAccount(
    val id: Long, val name: String, val icon: String, val color: Long,
    val initial: Long, val sort: Long, val isDefault: Long,
)

internal data class LegacyTransaction(
    val id: Long, val type: String, val amount: Long, val categoryId: Long, val accountId: Long,
    val payee: String, val note: String, val occurredAt: Long, val source: String, val externalId: String?,
    val createdAt: Long, val updatedAt: Long, val bizDate: String,
)

internal data class LegacyBudget(
    val id: Long, val month: String, val categoryId: Long, val amount: Long, val updatedAt: Long,
)

internal data class LegacyRule(
    val id: Long, val keyword: String, val categoryId: Long, val note: String, val createdAt: Long,
    val direction: String, val normalized: String,
)

/** 一次扫描得到的原始行。只有全部检查通过才交给候选账本构造器。 */
internal data class LegacySnapshot(
    val categories: List<LegacyCategory>,
    val accounts: List<LegacyAccount>,
    val transactions: List<LegacyTransaction>,
    val budgets: List<LegacyBudget>,
    val rules: List<LegacyRule>,
) {
    val mapping = MigrationIdMapping(
        categories.associate { it.id to "v1_cat_${it.id}" },
        accounts.associate { it.id to "v1_acc_${it.id}" },
        budgets.associate { it.id to "v1_budget_${it.id}" },
        rules.associate { it.id to "v1_rule_${it.id}" },
        transactions.associate { it.id to "v1_tx_${it.id}" },
    )

    /** 按旧版收支方向和商家原文独立累计，不读取新库分录，也不使用新查询引擎。 */
    fun summarize(): MigrationSideSummary {
        val byMonth = transactions.groupBy { it.bizDate.take(7) }
        val limits = budgets.groupBy { it.month }
        val balances = accounts.associate { it.id to it.initial }.toMutableMap()
        val history = accounts.associate { it.id to linkedMapOf<String, Long>() }
        val monthly = (byMonth.keys + limits.keys).sorted().map { month ->
            var expense = 0L
            var income = 0L
            var expenseCount = 0
            var incomeCount = 0
            val byCategory = mutableMapOf<String, Long>()
            val byPayee = mutableMapOf<String, Long>()
            for (tx in byMonth[month].orEmpty()) {
                val delta = when (tx.type) {
                    "income" -> {
                        incomeCount++
                        income = Math.addExact(income, tx.amount)
                        tx.amount
                    }
                    "expense" -> {
                        expenseCount++
                        expense = Math.addExact(expense, tx.amount)
                        val category = mapping.categoryIds.getValue(tx.categoryId)
                        val payee = tx.payee.trim()
                        byCategory[category] = Math.addExact(byCategory[category] ?: 0L, tx.amount)
                        byPayee[payee] = Math.addExact(byPayee[payee] ?: 0L, tx.amount)
                        -tx.amount
                    }
                    else -> throw LedgerValidationException("旧交易方向无效：${tx.id}")
                }
                balances[tx.accountId] = Math.addExact(balances.getValue(tx.accountId), delta)
            }
            // 只有预算的月份参加月报。所有账户共用同一组交易月份，含未来月份。
            if (month in byMonth) balances.forEach { (id, value) -> history.getValue(id)[month] = value }
            val budgetsForMonth = limits[month].orEmpty()
            LegacyMonthSummary(
                month, expenseCount, expense, incomeCount, income, byCategory, byPayee,
                budgetsForMonth.singleOrNull { it.categoryId == 0L }?.amount,
                budgetsForMonth.filter { it.categoryId != 0L }.associate {
                    mapping.categoryIds.getValue(it.categoryId) to it.amount
                },
            )
        }
        return MigrationSideSummary(
            LegacyV1TableCounts(categories.size, accounts.size, budgets.size, rules.size, transactions.size),
            accounts.map {
                LegacyAccountBalanceSummary(
                    it.id, mapping.accountIds.getValue(it.id), it.name, it.initial,
                    balances.getValue(it.id), history.getValue(it.id),
                )
            },
            monthly,
            rules.mapTo(mutableSetOf()) {
                "${it.direction}|${it.normalized}|${mapping.categoryIds.getValue(it.categoryId)}|${it.note}"
            },
        )
    }
}

/** 只读检查旧库。每次迁移单独创建，错误按表、旧编号和字段收集。 */
internal class LegacyV1Reconciler {
    val diagnostics = mutableListOf<MigrationDiagnostic>()

    private fun issue(table: String, id: Long?, field: String, message: String) {
        diagnostics += MigrationDiagnostic(MigrationDiagnosticSeverity.ERROR, table, id, field, message)
    }

    fun scan(legacyFile: File, timezoneId: String): LegacySnapshot? {
        if (!legacyFile.isFile || !legacyFile.canRead()) {
            issue("database", null, "file", "旧库不存在或不可读")
            return null
        }
        val zone = TimeZone.getTimeZone(timezoneId)
        if (zone.id == "GMT" && timezoneId !in TimeZone.getAvailableIDs()) {
            issue("database", null, "timezone_id", "时区无效：$timezoneId")
            return null
        }
        val calendar = GregorianCalendar(zone, Locale.ROOT).apply {
            gregorianChange = Date(Long.MIN_VALUE)
            isLenient = false
        }
        // 即使文件损坏也禁止系统默认的删库恢复。保留原件和 WAL，交由调用方处理。
        return SQLiteDatabase.openDatabase(legacyFile.path, null, SQLiteDatabase.OPEN_READONLY) {
            throw LedgerValidationException("旧库损坏，已中止只读检查")
        }.use { db ->
            val version = db.dataVersion()
            val checks = db.rawQuery("PRAGMA integrity_check", null).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0)) }
            }
            if (checks != listOf("ok")) issue("database", null, "integrity_check", checks.joinToString())
            val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(0)) }
            }
            for (table in listOf("categories", "accounts", "transactions", "budgets", "payee_rules")) {
                if (table !in tables) issue(table, null, "table", "缺少旧表：$table")
            }
            if (diagnostics.isNotEmpty()) return@use null
            db.rawQuery("PRAGMA foreign_key_check", null).use { c ->
                while (c.moveToNext()) issue(c.getString(0), c.getLong(1), "foreign_key", "引用缺失：${c.getString(2)}")
            }
            val snapshot = readRows(db, calendar)
            // 维护期间旧写入应已停止。若分表扫描之间仍有其他连接提交，整份快照作废。
            if (version != db.dataVersion()) issue("database", null, "data_version", "扫描期间旧库发生变化")
            snapshot.takeIf { diagnostics.isEmpty() }
        }
    }

    private fun SQLiteDatabase.dataVersion(): Long = rawQuery("PRAGMA data_version", null).use {
        check(it.moveToFirst())
        it.getLong(0)
    }

    // SQLite 的 INTEGER 亲和性仍允许存入小数或文本，先看存储类型，避免 getLong 截断或补零。
    private val textColumns = setOf(
        "name", "type", "icon_name", "payee", "note", "source", "external_id",
        "year_month", "payee_keyword", "default_note",
    )

    private fun <T> SQLiteDatabase.rows(table: String, columns: String, read: (Cursor, Long) -> T): List<T> {
        val ids = mutableSetOf<Long>()
        return rawQuery("SELECT id, $columns FROM $table ORDER BY id", null).use { c ->
            val names = c.columnNames
            buildList {
                while (c.moveToNext()) {
                    val id = if (c.getType(0) == Cursor.FIELD_TYPE_INTEGER) c.getLong(0) else null
                    var valid = true
                    for ((index, name) in names.withIndex()) {
                        if (name == "external_id" && c.isNull(index)) continue
                        val expected = if (name in textColumns) Cursor.FIELD_TYPE_STRING else Cursor.FIELD_TYPE_INTEGER
                        if (c.getType(index) != expected) {
                            issue(table, id, name, "字段为空或存储类型错误")
                            valid = false
                        }
                    }
                    if (!valid || id == null) continue
                    if (id <= 0 || !ids.add(id)) issue(table, id, "id", "编号必须为正且不能重复")
                    add(read(c, id))
                }
            }
        }
    }

    private fun date(calendar: GregorianCalendar, millis: Long, id: Long): String {
        calendar.timeInMillis = millis
        val year = calendar.get(Calendar.YEAR)
        if (calendar.get(Calendar.ERA) != GregorianCalendar.AD || year !in 1..9999) {
            issue("transactions", id, "occurred_at", "交易日期超出公历支持范围")
            return ""
        }
        return String.format(
            Locale.ROOT, "%04d-%02d-%02d", year, calendar.get(Calendar.MONTH) + 1, calendar.get(Calendar.DAY_OF_MONTH),
        )
    }

    private fun readRows(db: SQLiteDatabase, calendar: GregorianCalendar): LegacySnapshot {
        fun checkNamed(table: String, id: Long, name: String, flag: Long) {
            if (name.isBlank()) issue(table, id, "name", "名称不能为空白")
            if (flag !in 0L..1L) issue(table, id, "is_default", "默认标记只能是 0 或 1")
        }

        val categories = db.rows("categories", "name, type, icon_name, color_value, sort_order, is_default") { c, id ->
            checkNamed("categories", id, c.getString(1), c.getLong(6))
            val type = c.getString(2)
            if (CategoryType.fromCode(type) == null) issue("categories", id, "type", "未知分类方向：$type")
            LegacyCategory(id, c.getString(1), type, c.getString(3), c.getLong(4), c.getLong(5), c.getLong(6))
        }
        val types = categories.associate { it.id to CategoryType.fromCode(it.type) }
        val accounts = db.rows(
            "accounts", "name, icon_name, color_value, initial_balance_cents, sort_order, is_default",
        ) { c, id ->
            checkNamed("accounts", id, c.getString(1), c.getLong(6))
            LegacyAccount(id, c.getString(1), c.getString(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getLong(6))
        }
        val accountIds = accounts.mapTo(mutableSetOf()) { it.id }
        val externalIds = mutableSetOf<String>()
        val transactions = db.rows(
            "transactions", "type, amount_cents, category_id, account_id, payee, note, occurred_at, source, " +
                "external_id, created_at, updated_at",
        ) { c, id ->
            val tx = LegacyTransaction(
                id, c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getString(5), c.getString(6),
                c.getLong(7), c.getString(8), c.getString(9), c.getLong(10), c.getLong(11), date(calendar, c.getLong(7), id),
            )
            fun invalid(field: String, message: String) = issue("transactions", id, field, message)
            if (CategoryType.fromCode(tx.type) == null) invalid("type", "未知交易方向：${tx.type}")
            if (tx.amount <= 0) invalid("amount_cents", "交易金额必须为正")
            if (types[tx.categoryId]?.code != tx.type) invalid("category_id", "分类不存在或方向不符：${tx.categoryId}")
            if (tx.accountId !in accountIds) invalid("account_id", "账户不存在：${tx.accountId}")
            if (tx.source.isBlank()) invalid("source", "交易来源不能为空白")
            if (!tx.externalId.isNullOrBlank() && !externalIds.add(tx.externalId)) invalid("external_id", "旧单号重复")
            tx
        }
        val monthPattern = Regex("[0-9]{4}-(0[1-9]|1[0-2])")
        val keys = mutableSetOf<Pair<String, Long>>()
        val budgets = db.rows("budgets", "year_month, category_id, amount_cents, updated_at") { c, id ->
            val b = LegacyBudget(id, c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4))
            if (!monthPattern.matches(b.month) || b.month.startsWith("0000")) {
                issue("budgets", id, "year_month", "预算月份无效：${b.month}")
            }
            if (b.amount <= 0) issue("budgets", id, "amount_cents", "预算金额必须为正")
            // 旧表没有预算外键，只有 0 可以不对应真实支出分类。
            if (b.categoryId != 0L && types[b.categoryId] != CategoryType.EXPENSE) {
                issue("budgets", id, "category_id", "预算未指向有效支出分类：${b.categoryId}")
            }
            if (!keys.add(b.month to b.categoryId)) issue("budgets", id, "category_id", "同月同分类预算重复")
            b
        }
        val rules = db.rows("payee_rules", "payee_keyword, category_id, default_note, created_at") { c, id ->
            val keyword = c.getString(1)
            val direction = types[c.getLong(2)]?.code
            if (keyword.isBlank()) issue("payee_rules", id, "payee_keyword", "关键词不能为空白")
            if (direction == null) issue("payee_rules", id, "category_id", "私人规则引用无效分类")
            LegacyRule(
                id, keyword, c.getLong(2), c.getString(3), c.getLong(4),
                direction.orEmpty(), LedgerV2DefaultSeed.normalizeRuleKeyword(keyword),
            )
        }
        for (group in rules.groupBy { it.direction to it.normalized }.values) {
            if (group.size < 2) continue
            val ids = group.joinToString { it.id.toString() }
            for (rule in group) {
                issue("payee_rules", rule.id, "payee_keyword", "同方向规则规范化后冲突，涉及行：$ids")
            }
        }
        return LegacySnapshot(categories, accounts, transactions, budgets, rules)
    }
}
