-- 0001_staging.sql  --  staging schema for the money-redux Microsoft Money importer
--
-- This database is the CONTRACT between the importer (Java: Money -> staging) and whatever consumes it:
-- the money-redux app's import step, or any other target. It is disposable: the importer rebuilds it from a
-- copy of the Money file on every run. Anything a consumer must remember between runs lives in that
-- consumer's own store, never here.
--
-- Conventions
--   * SQLite >= 3.37 (STRICT tables). Every connection runs `PRAGMA foreign_keys = ON`.
--   * Primary keys of entity tables ARE Money's own handles (account.id = hacct, txn.id = htrn,
--     payee.id = hpay, category.id = hcat, security.id = hsec, schedule.id = hbill). They are
--     stable across runs, so no separate id-mapping table is needed on this side.
--   * Money amounts are INTEGER cents, signed from the owning account's point of view:
--     positive = into the account, negative = out of it.
--   * Quantities are INTEGER units x 1,000,000 (`*_e6`); prices are INTEGER dollars x 1,000,000
--     (`*_micros`).
--   * Dates are ISO-8601 text 'YYYY-MM-DD'. Single currency (AUD).
--   * `src_*` columns keep a RAW Money value (flag bits, type codes) purely so mapping problems can
--     be diagnosed from structure alone, without reading anyone's data.
--   * No triggers. No application/UI concerns: this schema exists to feed Actual and to verify it.

-- ---------------------------------------------------------------------------
-- Run metadata (written by the extractor; contains no financial data)
-- ---------------------------------------------------------------------------
CREATE TABLE meta (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
) STRICT, WITHOUT ROWID;
-- Expected keys: schema_version, extractor_version, extracted_at (UTC ISO), source_size_bytes,
-- source_mtime (UTC ISO). Never the source file name or path.

-- ---------------------------------------------------------------------------
-- Accounts, categories, payees
-- ---------------------------------------------------------------------------
CREATE TABLE account (
  id                    INTEGER PRIMARY KEY,                      -- Money hacct
  name                  TEXT NOT NULL COLLATE NOCASE UNIQUE,      -- extractor de-duplicates and counts collisions
  kind                  TEXT NOT NULL CHECK (kind IN
                          ('bank', 'credit_card', 'cash', 'asset', 'liability', 'loan', 'investment')),
  opened_on             TEXT NOT NULL CHECK (date(opened_on) IS opened_on),  -- falls back to earliest txn date when Money has none
  closed_on             TEXT CHECK (closed_on IS NULL OR (date(closed_on) IS closed_on AND closed_on >= opened_on)),
  opening_balance_cents INTEGER NOT NULL DEFAULT 0,
  related_account_id    INTEGER REFERENCES account (id) ON DELETE SET NULL,  -- e.g. cash account paired with an investment account
  src_type              INTEGER                                   -- raw Money `at`, to diagnose kind mapping
) STRICT;
CREATE INDEX ix_account_related ON account (related_account_id);

CREATE TABLE category (
  id        INTEGER PRIMARY KEY,                                  -- Money hcat
  parent_id INTEGER REFERENCES category (id) ON DELETE RESTRICT,
  name      TEXT NOT NULL COLLATE NOCASE,                         -- leaf name, not Money's full path
  kind      TEXT NOT NULL CHECK (kind IN ('income', 'expense'))
) STRICT;
CREATE UNIQUE INDEX uq_category_name ON category (COALESCE(parent_id, 0), name);
CREATE INDEX ix_category_parent ON category (parent_id);

CREATE TABLE payee (
  id   INTEGER PRIMARY KEY,                                       -- Money hpay
  name TEXT NOT NULL COLLATE NOCASE
) STRICT;
CREATE INDEX ix_payee_name ON payee (name);

-- ---------------------------------------------------------------------------
-- Transactions. One row = one account's side. A transfer is TWO rows, linked both ways through
-- transfer_txn_id, with amounts that sum to zero. Rows Money marks as excluded are not emitted
-- (the extractor counts them by reason); voided rows are emitted with is_void = 1.
-- ---------------------------------------------------------------------------
CREATE TABLE txn (
  id              INTEGER PRIMARY KEY,                            -- Money htrn
  account_id      INTEGER NOT NULL REFERENCES account (id) ON DELETE RESTRICT,
  posted_on       TEXT NOT NULL CHECK (date(posted_on) IS posted_on),
  number          TEXT,
  payee_id        INTEGER REFERENCES payee (id) ON DELETE SET NULL,
  memo            TEXT,
  amount_cents    INTEGER NOT NULL,
  transfer_txn_id INTEGER REFERENCES txn (id) ON DELETE SET NULL,
  cleared_state   TEXT NOT NULL DEFAULT 'uncleared' CHECK (cleared_state IN ('uncleared', 'cleared', 'reconciled')),
  is_void         INTEGER NOT NULL DEFAULT 0 CHECK (is_void IN (0, 1)),
  src_flags       INTEGER NOT NULL DEFAULT 0,                     -- raw Money grftt bit field
  CHECK (transfer_txn_id IS NULL OR transfer_txn_id != id)
) STRICT;
CREATE INDEX ix_txn_account_date ON txn (account_id, posted_on, id);
CREATE INDEX ix_txn_payee        ON txn (payee_id);
CREATE INDEX ix_txn_transfer     ON txn (transfer_txn_id);

-- Category breakdown. Every non-void, non-transfer transaction has at least one split; a
-- transaction with no Money splits gets a single split carrying its own category.
CREATE TABLE txn_split (
  txn_id       INTEGER NOT NULL REFERENCES txn (id) ON DELETE CASCADE,
  split_no     INTEGER NOT NULL CHECK (split_no >= 0),            -- Money iSplit order (0 for the implicit single split)
  category_id  INTEGER REFERENCES category (id) ON DELETE SET NULL,  -- NULL = uncategorised
  amount_cents INTEGER NOT NULL,
  memo         TEXT,
  PRIMARY KEY (txn_id, split_no)
) STRICT, WITHOUT ROWID;
CREATE INDEX ix_txn_split_category ON txn_split (category_id);

-- ---------------------------------------------------------------------------
-- Investments: current value only. The extractor computes today's holdings from Money's
-- investment history (including splits); the full history stays in the raw archive.
-- ---------------------------------------------------------------------------
CREATE TABLE security (
  id        INTEGER PRIMARY KEY,                                  -- Money hsec
  name      TEXT NOT NULL COLLATE NOCASE,
  symbol    TEXT COLLATE NOCASE,
  kind      TEXT NOT NULL DEFAULT 'other' CHECK (kind IN
              ('share', 'etf', 'managed_fund', 'term_deposit', 'bond', 'option', 'index', 'cash', 'super', 'other')),
  is_closed INTEGER NOT NULL DEFAULT 0 CHECK (is_closed IN (0, 1))
) STRICT;

CREATE TABLE security_price (
  security_id  INTEGER NOT NULL REFERENCES security (id) ON DELETE CASCADE,
  as_of        TEXT NOT NULL CHECK (date(as_of) IS as_of),
  price_micros INTEGER NOT NULL CHECK (price_micros >= 0),
  PRIMARY KEY (security_id, as_of)
) STRICT, WITHOUT ROWID;

CREATE TABLE holding (
  account_id  INTEGER NOT NULL REFERENCES account (id) ON DELETE CASCADE,
  security_id INTEGER NOT NULL REFERENCES security (id) ON DELETE RESTRICT,
  quantity_e6 INTEGER NOT NULL CHECK (quantity_e6 > 0),           -- zero positions are not emitted
  PRIMARY KEY (account_id, security_id)
) STRICT, WITHOUT ROWID;

-- ---------------------------------------------------------------------------
-- Schedules (bills, recurring income, scheduled transfers)
-- ---------------------------------------------------------------------------
CREATE TABLE schedule (
  id                  INTEGER PRIMARY KEY,                        -- Money hbill
  account_id          INTEGER REFERENCES account (id) ON DELETE CASCADE,  -- NULL: Money bill with no "pay from" account
  transfer_account_id INTEGER REFERENCES account (id) ON DELETE CASCADE,   -- set for scheduled transfers
  payee_id            INTEGER REFERENCES payee (id) ON DELETE SET NULL,
  memo                TEXT,
  amount_cents        INTEGER NOT NULL,                           -- from account_id's point of view
  frequency           TEXT NOT NULL CHECK (frequency IN
                        ('once', 'daily', 'weekly', 'monthly', 'semi_monthly', 'yearly')),
  interval_count      INTEGER NOT NULL DEFAULT 1 CHECK (interval_count >= 1),   -- fortnightly = weekly x2, quarterly = monthly x3
  month_day           INTEGER CHECK (month_day IS NULL OR month_day BETWEEN 1 AND 31 OR month_day = -1),     -- -1 = last day
  month_day_2         INTEGER CHECK (month_day_2 IS NULL OR month_day_2 BETWEEN 1 AND 31 OR month_day_2 = -1), -- semi_monthly only
  start_on            TEXT NOT NULL CHECK (date(start_on) IS start_on),
  next_due_on         TEXT NOT NULL CHECK (date(next_due_on) IS next_due_on),
  end_on              TEXT CHECK (end_on IS NULL OR date(end_on) IS end_on),
  max_occurrences     INTEGER CHECK (max_occurrences IS NULL OR max_occurrences >= 1),
  occurrences_done    INTEGER NOT NULL DEFAULT 0,
  auto_enter          INTEGER NOT NULL DEFAULT 0 CHECK (auto_enter IN (0, 1)),
  is_active           INTEGER NOT NULL DEFAULT 1 CHECK (is_active IN (0, 1)),
  src_frq             INTEGER,                                    -- raw Money BILL frequency code
  src_frq_inst        REAL,                                       -- raw Money frequency modifier (cFrqInst)
  CHECK (transfer_account_id IS NULL OR transfer_account_id != account_id)
) STRICT;
CREATE INDEX ix_schedule_next ON schedule (is_active, next_due_on);

CREATE TABLE schedule_split (
  schedule_id  INTEGER NOT NULL REFERENCES schedule (id) ON DELETE CASCADE,
  split_no     INTEGER NOT NULL CHECK (split_no >= 0),
  category_id  INTEGER REFERENCES category (id) ON DELETE SET NULL,
  amount_cents INTEGER NOT NULL,
  memo         TEXT,
  PRIMARY KEY (schedule_id, split_no)
) STRICT, WITHOUT ROWID;

-- ---------------------------------------------------------------------------
-- Views
-- ---------------------------------------------------------------------------
-- Register with running balance (voided rows contribute nothing).
CREATE VIEW v_txn_register AS
SELECT t.id, t.account_id, t.posted_on, t.number, t.payee_id, t.memo, t.amount_cents,
       t.cleared_state, t.is_void, t.transfer_txn_id,
       a.opening_balance_cents
         + SUM(CASE WHEN t.is_void = 0 THEN t.amount_cents ELSE 0 END)
             OVER (PARTITION BY t.account_id ORDER BY t.posted_on, t.id
                   ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS balance_cents
FROM txn t
JOIN account a ON a.id = t.account_id;

-- Cash balance per account, for comparing with Money's own account balances.
CREATE VIEW v_account_balance AS
SELECT a.id AS account_id,
       a.opening_balance_cents
         + COALESCE(SUM(CASE WHEN t.is_void = 0 THEN t.amount_cents ELSE 0 END), 0) AS balance_cents
FROM account a
LEFT JOIN txn t ON t.account_id = a.id
GROUP BY a.id;

-- Market value per holding using the latest known price. value_cents is NULL when a security has
-- no price. quantity_e6 * price_micros can exceed 64-bit integer range for very large positions,
-- so the multiplication is done in floating point and rounded to a whole cent.
CREATE VIEW v_holding_value AS
SELECT h.account_id, h.security_id, h.quantity_e6, p.as_of AS price_as_of, p.price_micros,
       CASE WHEN p.price_micros IS NULL THEN NULL
            ELSE CAST(ROUND(h.quantity_e6 * 1.0 * p.price_micros / 1e10) AS INTEGER) END AS value_cents
FROM holding h
LEFT JOIN security_price p
       ON p.security_id = h.security_id
      AND p.as_of = (SELECT MAX(as_of) FROM security_price WHERE security_id = h.security_id);

-- ---------------------------------------------------------------------------
-- Integrity checks: each should return ZERO rows. The extractor runs them after every extract and
-- logs only the COUNT of offending rows per check, plus their Money ids (never amounts or text).
-- ---------------------------------------------------------------------------
CREATE VIEW v_chk_transfers AS
SELECT t.id AS txn_id, t.transfer_txn_id
FROM txn t
LEFT JOIN txn p ON p.id = t.transfer_txn_id
WHERE t.transfer_txn_id IS NOT NULL
  AND (p.id IS NULL
       OR p.transfer_txn_id IS NOT t.id
       OR p.account_id = t.account_id
       OR p.amount_cents != -t.amount_cents);

CREATE VIEW v_chk_split_totals AS
SELECT t.id AS txn_id
FROM txn t
LEFT JOIN txn_split s ON s.txn_id = t.id
WHERE t.transfer_txn_id IS NULL
  AND t.is_void = 0
GROUP BY t.id
HAVING t.amount_cents != COALESCE(SUM(s.amount_cents), 0);

CREATE VIEW v_chk_schedule_totals AS
SELECT sc.id AS schedule_id
FROM schedule sc
JOIN schedule_split s ON s.schedule_id = sc.id
GROUP BY sc.id
HAVING sc.amount_cents != SUM(s.amount_cents);

PRAGMA user_version = 1;
