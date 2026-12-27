package io.github.thegu218.sifang_ledger.storage

import android.database.sqlite.SQLiteDatabase

internal object LedgerV2Schema {
    fun createAll(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ledgers (
                ledger_id TEXT PRIMARY KEY NOT NULL,
                schema_version INTEGER NOT NULL,
                status TEXT NOT NULL CHECK (status IN ('active','staging','archived')),
                revision INTEGER NOT NULL DEFAULT 0 CHECK (revision >= 0),
                timezone_id TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS active_ledger_state (
                singleton_id INTEGER PRIMARY KEY CHECK (singleton_id = 1),
                active_ledger_id TEXT NOT NULL,
                switch_generation INTEGER NOT NULL CHECK (switch_generation >= 0),
                updated_at INTEGER NOT NULL,
                FOREIGN KEY (active_ledger_id) REFERENCES ledgers(ledger_id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS categories (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                name TEXT NOT NULL,
                type TEXT NOT NULL CHECK (type IN ('expense','income')),
                icon_name TEXT NOT NULL,
                color_value INTEGER NOT NULL,
                sort_order INTEGER NOT NULL DEFAULT 0,
                is_default INTEGER NOT NULL DEFAULT 0 CHECK (is_default IN (0,1)),
                archived INTEGER NOT NULL DEFAULT 0 CHECK (archived IN (0,1)),
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS accounts (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                name TEXT NOT NULL,
                icon_name TEXT NOT NULL,
                color_value INTEGER NOT NULL,
                initial_balance_cents INTEGER NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0,
                is_default INTEGER NOT NULL DEFAULT 0 CHECK (is_default IN (0,1)),
                archived INTEGER NOT NULL DEFAULT 0 CHECK (archived IN (0,1)),
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id)
            )
            """,
        )
        // 总预算使用 __total__，因此 category_id 不能直接引用真实分类表。
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS budgets (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                year_month TEXT NOT NULL,
                category_id TEXT NOT NULL,
                amount_cents INTEGER NOT NULL CHECK (amount_cents > 0),
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                UNIQUE (ledger_id, year_month, category_id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS payee_rules (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                direction TEXT NOT NULL CHECK (direction IN ('expense','income')),
                payee_keyword TEXT NOT NULL,
                normalized_keyword TEXT NOT NULL,
                category_id TEXT NOT NULL,
                default_note TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                UNIQUE (ledger_id, direction, normalized_keyword),
                FOREIGN KEY (ledger_id, category_id) REFERENCES categories(ledger_id, id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS transactions (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                kind TEXT NOT NULL CHECK (kind IN ('expense','income','transfer','refund','fee')),
                status TEXT NOT NULL CHECK (status IN ('posted','pending_account','in_transit','returned','voided')),
                amount_cents INTEGER NOT NULL CHECK (amount_cents > 0),
                occurred_at INTEGER NOT NULL,
                occurred_time_estimated INTEGER NOT NULL DEFAULT 0 CHECK (occurred_time_estimated IN (0,1)),
                biz_date TEXT NOT NULL,
                recorded_at INTEGER NOT NULL,
                platform TEXT NOT NULL DEFAULT '',
                channel TEXT NOT NULL DEFAULT '',
                payee TEXT NOT NULL DEFAULT '',
                category_id TEXT,
                note TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT 'manual',
                related_tx_id TEXT,
                record_version INTEGER NOT NULL DEFAULT 1 CHECK (record_version >= 1),
                manual_overrides TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id),
                FOREIGN KEY (ledger_id, category_id) REFERENCES categories(ledger_id, id),
                FOREIGN KEY (ledger_id, related_tx_id) REFERENCES transactions(ledger_id, id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS account_entries (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                transaction_id TEXT NOT NULL,
                account_id TEXT NOT NULL,
                role TEXT NOT NULL CHECK (role IN ('primary','transfer_out','transfer_in','transfer_return')),
                delta_cents INTEGER NOT NULL CHECK (delta_cents != 0),
                entry_at INTEGER NOT NULL,
                entry_date TEXT NOT NULL,
                active INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0,1)),
                created_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id, transaction_id) REFERENCES transactions(ledger_id, id),
                FOREIGN KEY (ledger_id, account_id) REFERENCES accounts(ledger_id, id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS operation_receipts (
                ledger_id TEXT NOT NULL,
                operation_id TEXT NOT NULL,
                payload_hash TEXT NOT NULL,
                status TEXT NOT NULL CHECK (status IN ('applied','no_op')),
                result_tx_id TEXT,
                result_json TEXT NOT NULL,
                revision INTEGER NOT NULL CHECK (revision >= 0),
                created_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, operation_id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id),
                FOREIGN KEY (ledger_id, result_tx_id) REFERENCES transactions(ledger_id, id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS idx_v2_entries_tx_role_active
            ON account_entries(ledger_id, transaction_id, role) WHERE active = 1
            """,
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_v2_entries_account_date
            ON account_entries(ledger_id, account_id, entry_date, active)
            """,
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_v2_tx_biz_date
            ON transactions(ledger_id, biz_date, kind, status)
            """,
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_v2_tx_related
            ON transactions(ledger_id, related_tx_id)
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS source_links (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                transaction_id TEXT,
                source_kind TEXT NOT NULL CHECK (source_kind IN ('manual','bill_import','notification','window_text','ocr_image')),
                platform TEXT NOT NULL DEFAULT '',
                platform_account_scope TEXT NOT NULL DEFAULT '',
                event_type TEXT NOT NULL CHECK (event_type IN ('payment','refund','transfer_out','transfer_in','fee')),
                external_business_id TEXT NOT NULL DEFAULT '',
                file_fingerprint TEXT NOT NULL DEFAULT '',
                row_index INTEGER CHECK (row_index IS NULL OR row_index >= 0),
                disposition TEXT NOT NULL CHECK (disposition IN ('active','voided','ignored')),
                raw_status TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id),
                FOREIGN KEY (ledger_id, transaction_id) REFERENCES transactions(ledger_id, id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS idx_v2_source_links_identity
            ON source_links(ledger_id, platform, platform_account_scope, event_type, external_business_id)
            WHERE external_business_id != ''
            """,
        )
        db.execSQL(
            """
            CREATE UNIQUE INDEX IF NOT EXISTS idx_v2_source_links_file_row
            ON source_links(ledger_id, file_fingerprint, row_index)
            WHERE file_fingerprint != '' AND row_index IS NOT NULL
            """,
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_v2_source_links_tx
            ON source_links(ledger_id, transaction_id)
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS review_items (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                kind TEXT NOT NULL CHECK (kind IN ('suspected_duplicate','missing_account','ambiguous_clue','refund_unmatched','voided_reappeared','status_conflict')),
                status TEXT NOT NULL CHECK (status IN ('open','resolved_same','resolved_separate','resolved_posted','resolved_ignored','superseded')),
                primary_tx_id TEXT,
                candidate_tx_ids_json TEXT NOT NULL DEFAULT '[]',
                clue_json TEXT NOT NULL DEFAULT '',
                conflict_summary TEXT NOT NULL DEFAULT '',
                record_version INTEGER NOT NULL DEFAULT 1 CHECK (record_version >= 1),
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                resolved_at INTEGER,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id),
                FOREIGN KEY (ledger_id, primary_tx_id) REFERENCES transactions(ledger_id, id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_v2_review_items_status
            ON review_items(ledger_id, status, kind, created_at)
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS import_batches (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                platform TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_fingerprint TEXT NOT NULL,
                preview_revision INTEGER NOT NULL CHECK (preview_revision >= 0),
                status TEXT NOT NULL CHECK (status IN ('staged','committed','canceled')),
                total_rows INTEGER NOT NULL DEFAULT 0 CHECK (total_rows >= 0),
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                FOREIGN KEY (ledger_id) REFERENCES ledgers(ledger_id)
            )
            """,
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS import_rows (
                ledger_id TEXT NOT NULL,
                id TEXT NOT NULL,
                batch_id TEXT NOT NULL,
                row_index INTEGER NOT NULL CHECK (row_index >= 0),
                row_category TEXT NOT NULL,
                selected INTEGER NOT NULL DEFAULT 0 CHECK (selected IN (0,1)),
                normalized_json TEXT NOT NULL,
                matched_tx_id TEXT,
                reason TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                PRIMARY KEY (ledger_id, id),
                UNIQUE (ledger_id, batch_id, row_index),
                FOREIGN KEY (ledger_id, batch_id) REFERENCES import_batches(ledger_id, id),
                FOREIGN KEY (ledger_id, matched_tx_id) REFERENCES transactions(ledger_id, id)
            )
            """,
        )
    }
}
