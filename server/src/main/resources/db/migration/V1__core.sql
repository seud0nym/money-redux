-- V1: the book, users, currencies, accounts, payees, categories, classifications, transactions and statements.
-- From docs/schema-design.md, sections 1 (conventions) and 3.1 to 3.4. Seed data is not here: the app loads it
-- when it creates a book (section 7).
--
-- Conventions used throughout:
-- * Every table is STRICT. Ids are INTEGER PRIMARY KEY AUTOINCREMENT, never reused.
-- * uid: a lowercase UUIDv7 made by the app. Checks use only functions jOOQ's DDL parser reads (no GLOB, no
--   printf), so code generation sees every table's keys.
-- * created_at_ms / updated_at_ms: Unix epoch milliseconds, set by the <table>_inserted and <table>_updated
--   triggers at the end of this file. An INSERT leaves them out (default 0) and gets the current time for both;
--   one that supplies both keeps them (sync, restore). An UPDATE that sets updated_at_ms itself keeps that value;
--   any other UPDATE moves it forward by at least 1 ms.
-- * Every delete is recorded in deleted_row by the <table>_deleted triggers.
-- * Dates are TEXT YYYY-MM-DD (CHECK (date(x) IS x)), flags 0/1, enums TEXT with a CHECK.
-- * Money is INTEGER minor units (_cents); rates are scaled integers (_e6, _e12). No SQL here multiplies two
--   scaled values.
--
-- Columns that refer to tables made by later migrations (account.loyalty_program_id, txn.schedule_id,
-- txn.schedule_occurrence_on, txn_split.investment_txn_id) are added by those migrations with ALTER TABLE
-- ADD COLUMN: SQLite refuses every write to a table whose foreign key names a table that does not exist yet.

-- 3.1 Book, users and settings ---------------------------------------------------------------------------------

CREATE TABLE currency (
  code TEXT NOT NULL PRIMARY KEY CHECK (length(code) = 3 AND ltrim(code, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ') = ''),
  minor_units INTEGER NOT NULL CHECK (minor_units BETWEEN 0 AND 4),
  is_historic INTEGER NOT NULL DEFAULT 0 CHECK (is_historic IN (0, 1)),
  is_enabled INTEGER NOT NULL DEFAULT 0 CHECK (is_enabled IN (0, 1)),
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE book (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT NOT NULL,
  base_currency_code TEXT NOT NULL REFERENCES currency (code) ON DELETE RESTRICT,
  budget_start_month INTEGER NOT NULL DEFAULT 1 CHECK (budget_start_month BETWEEN 1 AND 12),
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE app_user (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  subject TEXT NOT NULL UNIQUE,
  display_name TEXT NOT NULL,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE user_setting (
  user_id INTEGER NOT NULL PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
  locale TEXT NOT NULL CHECK (length(locale) BETWEEN 2 AND 35),
  fy_start_month INTEGER NOT NULL CHECK (fy_start_month BETWEEN 1 AND 12),
  -- A real day of that month in a non-leap year.
  fy_start_day INTEGER NOT NULL CHECK (fy_start_day >= 1 AND fy_start_day <= CASE fy_start_month
    WHEN 2 THEN 28 WHEN 4 THEN 30 WHEN 6 THEN 30 WHEN 9 THEN 30 WHEN 11 THEN 30 ELSE 31 END),
  first_day_of_week INTEGER NOT NULL CHECK (first_day_of_week BETWEEN 1 AND 7),
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE exchange_rate (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  from_code TEXT NOT NULL REFERENCES currency (code) ON DELETE RESTRICT,
  to_code TEXT NOT NULL REFERENCES currency (code) ON DELETE RESTRICT,
  as_of TEXT NOT NULL CHECK (date(as_of) IS as_of),
  rate_e12 INTEGER NOT NULL CHECK (rate_e12 > 0),
  source TEXT NOT NULL CHECK (source IN ('manual', 'import', 'download')),
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (from_code != to_code),
  -- Also the index for "the latest rate with as_of <= D".
  UNIQUE (from_code, to_code, as_of)
) STRICT;

CREATE INDEX exchange_rate_to ON exchange_rate (to_code);

CREATE TABLE import_run (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  source TEXT NOT NULL CHECK (source IN ('mny', 'qif', 'ofx', 'csv', 'download')),
  source_version TEXT,
  started_at_ms INTEGER NOT NULL,
  finished_at_ms INTEGER CHECK (finished_at_ms >= started_at_ms),
  status TEXT NOT NULL CHECK (status IN ('running', 'done', 'failed')),
  -- Counts only, never data values.
  counts_json TEXT CHECK (json_valid(counts_json)),
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  -- A finished run has a finish time.
  CHECK (status = 'running' OR finished_at_ms IS NOT NULL)
) STRICT;

-- Tombstones for sync and export, written only by the <table>_deleted triggers. row_key is the row's uid; for
-- currency its code; for a link table its key as a JSON array of the parent uids.
CREATE TABLE deleted_row (
  table_name TEXT NOT NULL,
  row_key TEXT NOT NULL,
  deleted_at_ms INTEGER NOT NULL,
  PRIMARY KEY (table_name, row_key)
) STRICT, WITHOUT ROWID;

-- 3.2 Accounts -------------------------------------------------------------------------------------------------

CREATE TABLE account_group (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT COLLATE NOCASE NOT NULL UNIQUE,
  sort_order INTEGER NOT NULL DEFAULT 0,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE institution (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT COLLATE NOCASE NOT NULL UNIQUE,
  website TEXT,
  phone TEXT,
  contact_name TEXT,
  notes TEXT,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE account (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT COLLATE NOCASE NOT NULL UNIQUE,
  kind TEXT NOT NULL
    CHECK (kind IN ('bank', 'credit_card', 'cash', 'asset', 'liability', 'loan', 'investment')),
  account_group_id INTEGER REFERENCES account_group (id) ON DELETE SET NULL,
  institution_id INTEGER REFERENCES institution (id) ON DELETE SET NULL,
  currency_code TEXT NOT NULL REFERENCES currency (code) ON DELETE RESTRICT,
  opened_on TEXT NOT NULL CHECK (date(opened_on) IS opened_on),
  closed_on TEXT CHECK (date(closed_on) IS closed_on AND closed_on >= opened_on),
  -- An investment account's linked cash account.
  related_account_id INTEGER REFERENCES account (id) ON DELETE SET NULL CHECK (related_account_id != id),
  is_value_only INTEGER NOT NULL DEFAULT 0 CHECK (is_value_only IN (0, 1)),
  is_favourite INTEGER NOT NULL DEFAULT 0 CHECK (is_favourite IN (0, 1)),
  -- No default: the data layer sets it from the kind (1 for bank, cash and credit card).
  include_in_forecast INTEGER NOT NULL CHECK (include_in_forecast IN (0, 1)),
  sort_order INTEGER NOT NULL DEFAULT 0,
  account_number_last4 TEXT CHECK (length(account_number_last4) <= 4),
  -- Sensitive (D11): a versioned envelope, only on opt-in. Never indexed, in a view, in a predicate or logged.
  account_number_secret BLOB,
  credit_limit_cents INTEGER CHECK (credit_limit_cents >= 0),
  minimum_payment_cents INTEGER CHECK (minimum_payment_cents >= 0),
  payment_due_day INTEGER CHECK (payment_due_day BETWEEN 1 AND 31 OR payment_due_day = -1),
  annual_rate_e6 INTEGER,
  notes TEXT,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (kind = 'credit_card'
    OR (credit_limit_cents IS NULL AND minimum_payment_cents IS NULL AND payment_due_day IS NULL)),
  CHECK (kind NOT IN ('loan', 'investment') OR annual_rate_e6 IS NULL),
  CHECK (kind IN ('asset', 'investment') OR is_value_only = 0)
) STRICT;

CREATE INDEX account_kind ON account (kind);
CREATE INDEX account_related ON account (related_account_id);
CREATE INDEX account_group_ref ON account (account_group_id);
CREATE INDEX account_institution ON account (institution_id);
CREATE INDEX account_currency ON account (currency_code);

-- 3.3 Payees, categories, classifications ----------------------------------------------------------------------

-- Up to three levels (depth 0 to 2). depth and kind must match the parent: the category_check_* triggers refuse
-- a row that does not, and category_cascade carries a change of depth or kind down to the descendants.
CREATE TABLE category (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  parent_id INTEGER REFERENCES category (id) ON DELETE RESTRICT,
  depth INTEGER NOT NULL CHECK (depth BETWEEN 0 AND 2),
  kind TEXT NOT NULL CHECK (kind IN ('income', 'expense')),
  name TEXT COLLATE NOCASE NOT NULL,
  expense_type TEXT
    CHECK (expense_type IS NULL OR (expense_type IN ('necessary', 'discretionary') AND kind = 'expense')),
  is_tax_related INTEGER NOT NULL DEFAULT 0 CHECK (is_tax_related IN (0, 1)),
  is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1)),
  -- System meaning (investment_dividend, loan_interest...), so code finds a category whatever its name.
  role TEXT UNIQUE,
  sort_order INTEGER,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK ((parent_id IS NULL) = (depth = 0)),
  CHECK (parent_id != id),
  UNIQUE (parent_id, name)
) STRICT;

-- SQLite treats NULL parents as distinct, so top-level names need their own index. Per kind: Money keeps income
-- and expense categories under separate roots, so the same name can be in both.
CREATE UNIQUE INDEX category_top_name ON category (kind, name) WHERE parent_id IS NULL;

CREATE TRIGGER category_check_insert BEFORE INSERT ON category
WHEN NEW.parent_id IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM category p WHERE p.id = NEW.parent_id AND p.depth + 1 = NEW.depth AND p.kind = NEW.kind)
BEGIN
  SELECT RAISE(ABORT, 'category depth or kind does not match its parent');
END;

CREATE TRIGGER category_check_update BEFORE UPDATE OF parent_id, depth, kind ON category
WHEN NEW.parent_id IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM category p WHERE p.id = NEW.parent_id AND p.depth + 1 = NEW.depth AND p.kind = NEW.kind)
BEGIN
  SELECT RAISE(ABORT, 'category depth or kind does not match its parent');
END;

-- A move deeper must leave room for the whole subtree. Checked here, before category_cascade runs, so the cascade
-- never needs a descendant below depth 2 (an outer UPDATE OR IGNORE would otherwise skip that row silently).
CREATE TRIGGER category_check_subtree BEFORE UPDATE OF depth ON category
WHEN NEW.depth > OLD.depth AND (
  (NEW.depth >= 2 AND EXISTS (SELECT 1 FROM category c WHERE c.parent_id = NEW.id))
  OR (NEW.depth >= 1 AND EXISTS (
    SELECT 1 FROM category c JOIN category g ON g.parent_id = c.id WHERE c.parent_id = NEW.id)))
BEGIN
  SELECT RAISE(ABORT, 'category move would put a descendant below depth 2');
END;

-- Two explicit levels, because a trigger does not fire itself again (recursive_triggers is off). An expense
-- type does not apply to income, so it is cleared when the kind becomes income.
CREATE TRIGGER category_cascade AFTER UPDATE OF depth, kind ON category
WHEN NEW.depth IS NOT OLD.depth OR NEW.kind IS NOT OLD.kind
BEGIN
  UPDATE category
    SET depth = NEW.depth + 1, kind = NEW.kind,
      expense_type = CASE WHEN NEW.kind = 'expense' THEN expense_type END
    WHERE parent_id = NEW.id;
  UPDATE category
    SET depth = NEW.depth + 2, kind = NEW.kind,
      expense_type = CASE WHEN NEW.kind = 'expense' THEN expense_type END
    WHERE parent_id IN (SELECT id FROM category WHERE parent_id = NEW.id);
END;

CREATE TABLE payee (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  -- Not unique: Money allows duplicates.
  name TEXT COLLATE NOCASE NOT NULL,
  is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1)),
  default_category_id INTEGER REFERENCES category (id) ON DELETE SET NULL,
  notes TEXT,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX payee_name ON payee (name);
CREATE INDEX payee_default_category ON payee (default_category_id);

CREATE TABLE payee_alias (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  payee_id INTEGER NOT NULL REFERENCES payee (id) ON DELETE CASCADE,
  match_type TEXT NOT NULL CHECK (match_type IN ('exact', 'starts_with', 'contains', 'ends_with', 'regex')),
  pattern TEXT COLLATE NOCASE NOT NULL,
  -- Lower wins; ties go to the longer pattern.
  priority INTEGER NOT NULL DEFAULT 0,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  UNIQUE (match_type, pattern)
) STRICT;

CREATE INDEX payee_alias_payee ON payee_alias (payee_id);

CREATE TABLE classification (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT COLLATE NOCASE NOT NULL UNIQUE,
  sort_order INTEGER NOT NULL DEFAULT 0,
  -- Money's slot (Classification 1 or 2), for import: at most one classification per slot.
  mny_slot INTEGER UNIQUE CHECK (mny_slot IN (1, 2)),
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE TABLE classification_value (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  classification_id INTEGER NOT NULL REFERENCES classification (id) ON DELETE RESTRICT,
  -- A sub-value: the parent must be in the same classification (composite key below).
  parent_id INTEGER CHECK (parent_id != id),
  name TEXT COLLATE NOCASE NOT NULL,
  is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1)),
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  UNIQUE (classification_id, parent_id, name),
  -- Target of the composite keys that stop a value being used under another classification.
  UNIQUE (id, classification_id),
  FOREIGN KEY (parent_id, classification_id) REFERENCES classification_value (id, classification_id)
    ON DELETE RESTRICT
) STRICT;

CREATE UNIQUE INDEX classification_value_top_name ON classification_value (classification_id, name)
  WHERE parent_id IS NULL;
CREATE INDEX classification_value_parent ON classification_value (parent_id);

-- Sub-values form a tree: a value cannot be moved under itself or one of its own descendants. An insert can close a
-- cycle too, when one statement inserts rows with explicit ids that name each other as parent (foreign keys are
-- checked only at the end of the statement), so inserts are checked after each row.
CREATE TRIGGER classification_value_no_cycle_insert AFTER INSERT ON classification_value
WHEN NEW.parent_id IS NOT NULL AND NEW.id IN (
  WITH RECURSIVE up (id) AS (
    SELECT NEW.parent_id
    UNION
    SELECT v.parent_id FROM classification_value v JOIN up ON v.id = up.id WHERE v.parent_id IS NOT NULL)
  SELECT id FROM up)
BEGIN
  SELECT RAISE(ABORT, 'classification value cannot be its own ancestor');
END;

CREATE TRIGGER classification_value_no_cycle BEFORE UPDATE OF parent_id ON classification_value
WHEN NEW.parent_id IS NOT NULL AND NEW.id IN (
  WITH RECURSIVE up (id) AS (
    SELECT NEW.parent_id
    UNION
    SELECT v.parent_id FROM classification_value v JOIN up ON v.id = up.id WHERE v.parent_id IS NOT NULL)
  SELECT id FROM up)
BEGIN
  SELECT RAISE(ABORT, 'classification value cannot be moved under its own descendant');
END;

-- 3.4 Transactions ---------------------------------------------------------------------------------------------

-- The header of every register row, cash or investment, in one account.
CREATE TABLE txn (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  account_id INTEGER NOT NULL REFERENCES account (id) ON DELETE RESTRICT,
  posted_on TEXT NOT NULL CHECK (date(posted_on) IS posted_on),
  kind TEXT NOT NULL CHECK (kind IN ('standard', 'opening', 'valuation', 'investment')),
  number TEXT COLLATE NOCASE,
  payee_id INTEGER REFERENCES payee (id) ON DELETE RESTRICT,
  memo TEXT,
  -- Cash effect on this account, signed. 0 for an investment activity whose cash is elsewhere.
  amount_cents INTEGER NOT NULL,
  cleared_state TEXT NOT NULL DEFAULT 'uncleared' CHECK (cleared_state IN ('uncleared', 'cleared', 'reconciled')),
  statement_id INTEGER REFERENCES statement (id) ON DELETE SET NULL,
  is_void INTEGER NOT NULL DEFAULT 0 CHECK (is_void IN (0, 1)),
  -- The institution's id (OFX FITID), unique per account.
  external_id TEXT,
  import_run_id INTEGER REFERENCES import_run (id) ON DELETE SET NULL,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (statement_id IS NULL OR cleared_state != 'uncleared')
) STRICT;

CREATE INDEX txn_register ON txn (account_id, posted_on, id);
CREATE INDEX txn_payee ON txn (payee_id);
CREATE INDEX txn_statement ON txn (statement_id);
CREATE INDEX txn_import_run ON txn (import_run_id);
CREATE UNIQUE INDEX txn_external ON txn (account_id, external_id) WHERE external_id IS NOT NULL;
CREATE UNIQUE INDEX txn_one_opening ON txn (account_id) WHERE kind = 'opening';

-- A line of a transaction: a category (or uncategorised), or one side of a transfer. The other side of a
-- transfer points back. The key is deferred and has no delete action, so both sides insert in one transaction,
-- and deleting one side alone fails at commit.
CREATE TABLE txn_split (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  txn_id INTEGER NOT NULL REFERENCES txn (id) ON DELETE CASCADE,
  line_no INTEGER NOT NULL CHECK (line_no >= 0),
  amount_cents INTEGER NOT NULL,
  category_id INTEGER REFERENCES category (id) ON DELETE RESTRICT,
  transfer_split_id INTEGER UNIQUE
    REFERENCES txn_split (id) ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED,
  memo TEXT,
  -- Null: the category's value.
  is_tax_related INTEGER CHECK (is_tax_related IN (0, 1)),
  expense_type TEXT CHECK (expense_type IN ('necessary', 'discretionary')),
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (category_id IS NULL OR transfer_split_id IS NULL),
  CHECK (transfer_split_id != id),
  UNIQUE (txn_id, line_no)
) STRICT;

CREATE INDEX txn_split_category ON txn_split (category_id);

-- A reconciliation against one bank or card statement.
CREATE TABLE statement (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  account_id INTEGER NOT NULL REFERENCES account (id) ON DELETE CASCADE,
  statement_on TEXT NOT NULL CHECK (date(statement_on) IS statement_on),
  opening_balance_cents INTEGER NOT NULL,
  closing_balance_cents INTEGER NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('open', 'done')),
  finished_at_ms INTEGER,
  adjustment_txn_id INTEGER REFERENCES txn (id) ON DELETE SET NULL,
  notes TEXT,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  UNIQUE (account_id, statement_on)
) STRICT;

CREATE UNIQUE INDEX statement_one_open ON statement (account_id) WHERE status = 'open';
CREATE INDEX statement_adjustment ON statement (adjustment_txn_id);

-- At most one value per classification on a transaction, and on a split; the split's value wins. The composite
-- key stops a value being stored under another classification.
CREATE TABLE txn_classification (
  txn_id INTEGER NOT NULL REFERENCES txn (id) ON DELETE CASCADE,
  classification_id INTEGER NOT NULL,
  value_id INTEGER NOT NULL,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (txn_id, classification_id),
  FOREIGN KEY (value_id, classification_id) REFERENCES classification_value (id, classification_id)
    ON DELETE RESTRICT
) STRICT, WITHOUT ROWID;

CREATE INDEX txn_classification_value ON txn_classification (value_id, classification_id);

CREATE TABLE split_classification (
  split_id INTEGER NOT NULL REFERENCES txn_split (id) ON DELETE CASCADE,
  classification_id INTEGER NOT NULL,
  value_id INTEGER NOT NULL,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (split_id, classification_id),
  FOREIGN KEY (value_id, classification_id) REFERENCES classification_value (id, classification_id)
    ON DELETE RESTRICT
) STRICT, WITHOUT ROWID;

CREATE INDEX split_classification_value ON split_classification (value_id, classification_id);

-- Views ---------------------------------------------------------------------------------------------------------

-- Balance per account: all non-void rows; cleared counts cleared and reconciled rows.
CREATE VIEW v_account_balance AS
SELECT
  a.id AS account_id,
  coalesce(sum(t.amount_cents), 0) AS balance_cents,
  coalesce(sum(t.amount_cents) FILTER (WHERE t.cleared_state != 'uncleared'), 0) AS cleared_balance_cents,
  coalesce(sum(t.amount_cents) FILTER (WHERE t.cleared_state = 'reconciled'), 0) AS reconciled_balance_cents
FROM account a
LEFT JOIN txn t ON t.account_id = a.id AND t.is_void = 0
GROUP BY a.id;

-- Register rows with the running balance, in (posted_on, id) order per account. A void row leaves it unchanged.
CREATE VIEW v_register AS
SELECT
  t.id AS txn_id,
  t.account_id,
  t.posted_on,
  t.kind,
  t.number,
  t.payee_id,
  t.memo,
  t.amount_cents,
  t.cleared_state,
  t.statement_id,
  t.is_void,
  sum(CASE WHEN t.is_void = 0 THEN t.amount_cents ELSE 0 END) OVER (
    PARTITION BY t.account_id ORDER BY t.posted_on, t.id ROWS UNBOUNDED PRECEDING) AS running_balance_cents
FROM txn t;

-- Each split with its effective tax flag and expense type: the split's own value, else its category's.
CREATE VIEW v_split_effective AS
SELECT
  s.id AS split_id,
  s.txn_id,
  t.account_id,
  t.posted_on,
  t.is_void,
  s.amount_cents,
  s.category_id,
  s.transfer_split_id IS NOT NULL AS is_transfer,
  coalesce(s.is_tax_related, c.is_tax_related, 0) AS is_tax_related,
  coalesce(s.expense_type, c.expense_type) AS expense_type
FROM txn_split s
JOIN txn t ON t.id = s.txn_id
LEFT JOIN category c ON c.id = s.category_id;

-- Each split's classification values: its own, and the transaction's for classifications it does not override.
CREATE VIEW v_split_classification AS
SELECT sc.split_id, sc.classification_id, sc.value_id
FROM split_classification sc
UNION ALL
SELECT s.id AS split_id, tc.classification_id, tc.value_id
FROM txn_split s
JOIN txn_classification tc ON tc.txn_id = s.txn_id
WHERE NOT EXISTS (
  SELECT 1 FROM split_classification sc
  WHERE sc.split_id = s.id AND sc.classification_id = tc.classification_id);

-- Check views: each must return no rows.

-- A non-void transaction whose splits do not sum to its amount, or a non-investment one with no splits. An
-- investment transaction without splits has its cash elsewhere, so its own amount must be 0.
CREATE VIEW v_chk_split_totals AS
SELECT t.id AS txn_id, t.kind, t.amount_cents, count(s.id) AS split_count,
  coalesce(sum(s.amount_cents), 0) AS split_total_cents
FROM txn t
LEFT JOIN txn_split s ON s.txn_id = t.id
WHERE t.is_void = 0
GROUP BY t.id
HAVING (count(s.id) = 0 AND (t.kind != 'investment' OR t.amount_cents != 0))
  OR (count(s.id) > 0 AND sum(s.amount_cents) != t.amount_cents);

-- Transfer pairs: each side points back, the sides are in different accounts, the signs are opposite (or both
-- are zero), and the sizes are equal when both accounts have the same currency.
CREATE VIEW v_chk_transfers AS
SELECT split_id, transfer_split_id, problem
FROM (
  SELECT
    s.id AS split_id,
    s.transfer_split_id,
    CASE
      WHEN p.transfer_split_id IS NOT s.id THEN 'not_paired'
      WHEN ts.account_id = tp.account_id THEN 'same_account'
      WHEN NOT ((s.amount_cents < 0 AND p.amount_cents > 0) OR (s.amount_cents > 0 AND p.amount_cents < 0)
        OR (s.amount_cents = 0 AND p.amount_cents = 0)) THEN 'sign'
      WHEN sa.currency_code = pa.currency_code AND s.amount_cents + p.amount_cents != 0 THEN 'amount'
    END AS problem
  FROM txn_split s
  JOIN txn ts ON ts.id = s.txn_id
  JOIN account sa ON sa.id = ts.account_id
  JOIN txn_split p ON p.id = s.transfer_split_id
  JOIN txn tp ON tp.id = p.txn_id
  JOIN account pa ON pa.id = tp.account_id
)
WHERE problem IS NOT NULL;

-- A transaction cleared by, or adjusting, a statement of another account.
CREATE VIEW v_chk_statement_links AS
SELECT t.id AS txn_id, st.id AS statement_id, 'txn_account' AS problem
FROM txn t
JOIN statement st ON st.id = t.statement_id
WHERE st.account_id != t.account_id
UNION ALL
SELECT t.id AS txn_id, st.id AS statement_id, 'adjustment_account' AS problem
FROM statement st
JOIN txn t ON t.id = st.adjustment_txn_id
WHERE st.account_id != t.account_id;

-- Categories whose depth or kind does not follow the parent, or with an expense type on income.
CREATE VIEW v_chk_categories AS
SELECT c.id AS category_id,
  CASE
    WHEN c.parent_id IS NULL AND c.depth != 0 THEN 'depth'
    WHEN c.parent_id IS NOT NULL AND c.depth != p.depth + 1 THEN 'depth'
    WHEN c.parent_id IS NOT NULL AND c.kind != p.kind THEN 'kind'
    ELSE 'expense_type'
  END AS problem
FROM category c
LEFT JOIN category p ON p.id = c.parent_id
WHERE (c.parent_id IS NULL AND c.depth != 0)
  OR (c.parent_id IS NOT NULL AND (c.depth != p.depth + 1 OR c.kind != p.kind))
  OR (c.expense_type IS NOT NULL AND c.kind != 'expense');

-- Row times and tombstones ---------------------------------------------------------------------------------------
-- Generated pattern, one block per table. The time is the statement's clock in whole milliseconds (not money, so
-- the float from unixepoch('subsec') is rounded to an integer at once). <table>_inserted stamps a row that left
-- either time at its default of 0. The <table>_updated guard skips an UPDATE that set updated_at_ms itself, which
-- also stops the trigger's own UPDATE (and <table>_inserted's) from firing it again.

CREATE TRIGGER book_inserted AFTER INSERT ON book
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE book
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER book_updated AFTER UPDATE ON book
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE book
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER book_deleted AFTER DELETE ON book
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('book', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER app_user_inserted AFTER INSERT ON app_user
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE app_user
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER app_user_updated AFTER UPDATE ON app_user
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE app_user
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER app_user_deleted AFTER DELETE ON app_user
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('app_user', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER exchange_rate_inserted AFTER INSERT ON exchange_rate
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE exchange_rate
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER exchange_rate_updated AFTER UPDATE ON exchange_rate
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE exchange_rate
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER exchange_rate_deleted AFTER DELETE ON exchange_rate
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('exchange_rate', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER import_run_inserted AFTER INSERT ON import_run
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE import_run
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER import_run_updated AFTER UPDATE ON import_run
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE import_run
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER import_run_deleted AFTER DELETE ON import_run
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('import_run', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER account_group_inserted AFTER INSERT ON account_group
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE account_group
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER account_group_updated AFTER UPDATE ON account_group
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE account_group
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER account_group_deleted AFTER DELETE ON account_group
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('account_group', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER institution_inserted AFTER INSERT ON institution
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE institution
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER institution_updated AFTER UPDATE ON institution
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE institution
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER institution_deleted AFTER DELETE ON institution
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('institution', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER account_inserted AFTER INSERT ON account
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE account
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER account_updated AFTER UPDATE ON account
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE account
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER account_deleted AFTER DELETE ON account
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('account', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER payee_inserted AFTER INSERT ON payee
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE payee
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER payee_updated AFTER UPDATE ON payee
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE payee
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER payee_deleted AFTER DELETE ON payee
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('payee', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER payee_alias_inserted AFTER INSERT ON payee_alias
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE payee_alias
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER payee_alias_updated AFTER UPDATE ON payee_alias
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE payee_alias
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER payee_alias_deleted AFTER DELETE ON payee_alias
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('payee_alias', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER category_inserted AFTER INSERT ON category
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE category
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER category_updated AFTER UPDATE ON category
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE category
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER category_deleted AFTER DELETE ON category
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('category', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER classification_inserted AFTER INSERT ON classification
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE classification
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER classification_updated AFTER UPDATE ON classification
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE classification
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER classification_deleted AFTER DELETE ON classification
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('classification', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER classification_value_inserted AFTER INSERT ON classification_value
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE classification_value
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER classification_value_updated AFTER UPDATE ON classification_value
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE classification_value
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER classification_value_deleted AFTER DELETE ON classification_value
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('classification_value', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER txn_inserted AFTER INSERT ON txn
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE txn
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER txn_updated AFTER UPDATE ON txn
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE txn
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER txn_deleted AFTER DELETE ON txn
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('txn', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER txn_split_inserted AFTER INSERT ON txn_split
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE txn_split
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER txn_split_updated AFTER UPDATE ON txn_split
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE txn_split
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER txn_split_deleted AFTER DELETE ON txn_split
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('txn_split', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER statement_inserted AFTER INSERT ON statement
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE statement
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER statement_updated AFTER UPDATE ON statement
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE statement
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER statement_deleted AFTER DELETE ON statement
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('statement', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER currency_inserted AFTER INSERT ON currency
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE currency
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE code = NEW.code;
END;

CREATE TRIGGER currency_updated AFTER UPDATE ON currency
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE currency
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE code = NEW.code;
END;

CREATE TRIGGER currency_deleted AFTER DELETE ON currency
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('currency', OLD.code, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER user_setting_inserted AFTER INSERT ON user_setting
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE user_setting
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE user_id = NEW.user_id;
END;

CREATE TRIGGER user_setting_updated AFTER UPDATE ON user_setting
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE user_setting
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE user_id = NEW.user_id;
END;

CREATE TRIGGER user_setting_deleted AFTER DELETE ON user_setting
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'user_setting', json_array(u.uid), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM app_user u WHERE u.id = OLD.user_id;
END;

CREATE TRIGGER txn_classification_inserted AFTER INSERT ON txn_classification
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE txn_classification
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE txn_id = NEW.txn_id AND classification_id = NEW.classification_id;
END;

CREATE TRIGGER txn_classification_updated AFTER UPDATE ON txn_classification
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE txn_classification
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE txn_id = NEW.txn_id AND classification_id = NEW.classification_id;
END;

CREATE TRIGGER txn_classification_deleted AFTER DELETE ON txn_classification
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'txn_classification', json_array(t.uid, c.uid), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM txn t, classification c
    WHERE t.id = OLD.txn_id AND c.id = OLD.classification_id;
END;

CREATE TRIGGER split_classification_inserted AFTER INSERT ON split_classification
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE split_classification
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE split_id = NEW.split_id AND classification_id = NEW.classification_id;
END;

CREATE TRIGGER split_classification_updated AFTER UPDATE ON split_classification
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE split_classification
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE split_id = NEW.split_id AND classification_id = NEW.classification_id;
END;

CREATE TRIGGER split_classification_deleted AFTER DELETE ON split_classification
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'split_classification', json_array(s.uid, c.uid), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM txn_split s, classification c
    WHERE s.id = OLD.split_id AND c.id = OLD.classification_id;
END;
