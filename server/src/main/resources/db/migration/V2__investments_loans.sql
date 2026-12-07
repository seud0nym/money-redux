-- V2: loans and investments. From docs/schema-design.md, sections 3.2 (loan, loan_rate) and 3.5, with the
-- conventions of V1 (see the header of V1__core.sql): STRICT tables, UUIDv7 uids, row times and tombstones set by
-- the triggers at the end of this file, dates as TEXT YYYY-MM-DD, flags 0/1, enums as TEXT with a CHECK.
--
-- Scales: money _cents, quantities _e8 (units x 10^8), prices _e10 (price x 10^10), interest rates _e6 (percent x
-- 10^6). No SQL here multiplies two scaled values: quantity x price and balance x rate are computed in Java with
-- exact arithmetic.

-- 3.2 Loans ----------------------------------------------------------------------------------------------------

-- Terms of a loan account. The payment schedule (V3) owns frequency and next date.
CREATE TABLE loan (
  account_id INTEGER NOT NULL PRIMARY KEY REFERENCES account (id) ON DELETE CASCADE,
  original_principal_cents INTEGER CHECK (original_principal_cents >= 0),
  -- Unsigned, as Money stores them.
  payment_cents INTEGER CHECK (payment_cents >= 0),
  payment_count INTEGER CHECK (payment_count >= 0),
  balloon_cents INTEGER CHECK (balloon_cents >= 0),
  -- How interest is computed, in Java (docs/schema-design.md, loan): monthly_rate, daily_365 or manual.
  interest_rule TEXT NOT NULL CHECK (interest_rule IN ('monthly_rate', 'daily_365', 'manual')),
  interest_category_id INTEGER REFERENCES category (id) ON DELETE SET NULL,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX loan_interest_category ON loan (interest_category_id);

-- Loan terms belong to a loan account, and a loan account keeps its kind while it has terms. The account cannot
-- change afterwards: see the key triggers at the end of this file.
CREATE TRIGGER loan_check_insert BEFORE INSERT ON loan
WHEN NOT EXISTS (SELECT 1 FROM account a WHERE a.id = NEW.account_id AND a.kind = 'loan')
BEGIN
  SELECT RAISE(ABORT, 'loan terms need a loan account');
END;

CREATE TRIGGER account_check_loan_kind BEFORE UPDATE OF kind ON account
WHEN OLD.kind = 'loan' AND NEW.kind IS NOT 'loan' AND EXISTS (SELECT 1 FROM loan l WHERE l.account_id = OLD.id)
BEGIN
  SELECT RAISE(ABORT, 'an account with loan terms must stay a loan account');
END;

-- Rate history. The rate for a payment is the latest with effective_on <= its due date (this key is the index).
CREATE TABLE loan_rate (
  account_id INTEGER NOT NULL REFERENCES loan (account_id) ON DELETE CASCADE,
  effective_on TEXT NOT NULL CHECK (date(effective_on) IS effective_on),
  annual_rate_e6 INTEGER NOT NULL CHECK (annual_rate_e6 >= 0),
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (account_id, effective_on)
) STRICT, WITHOUT ROWID;

-- 3.5 Investments ----------------------------------------------------------------------------------------------

CREATE TABLE security (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  -- Not unique: Money allows duplicates.
  name TEXT COLLATE NOCASE NOT NULL,
  symbol TEXT COLLATE NOCASE,
  -- For later price downloads.
  exchange TEXT,
  kind TEXT NOT NULL CHECK (kind IN ('share', 'etf', 'managed_fund', 'term_deposit', 'bond', 'option', 'index',
    'cash', 'super', 'crypto', 'other')),
  -- The currency of its prices.
  currency_code TEXT NOT NULL REFERENCES currency (code) ON DELETE RESTRICT,
  is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1)),
  -- No longer held or traded.
  is_closed INTEGER NOT NULL DEFAULT 0 CHECK (is_closed IN (0, 1)),
  is_tax_exempt INTEGER NOT NULL DEFAULT 0 CHECK (is_tax_exempt IN (0, 1)),
  maturity_on TEXT CHECK (date(maturity_on) IS maturity_on),
  notes TEXT,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX security_currency ON security (currency_code);

-- One price per security per day. The key is also the index for "the latest price with as_of <= D".
CREATE TABLE security_price (
  security_id INTEGER NOT NULL REFERENCES security (id) ON DELETE CASCADE,
  as_of TEXT NOT NULL CHECK (date(as_of) IS as_of),
  price_e10 INTEGER NOT NULL CHECK (price_e10 >= 0),
  source TEXT NOT NULL CHECK (source IN ('manual', 'import', 'transaction', 'download')),
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (security_id, as_of)
) STRICT, WITHOUT ROWID;

-- Stock splits and consolidations: a 2-for-1 split is new_units 2, old_units 1.
CREATE TABLE security_split (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  security_id INTEGER NOT NULL REFERENCES security (id) ON DELETE CASCADE,
  effective_on TEXT NOT NULL CHECK (date(effective_on) IS effective_on),
  new_units INTEGER NOT NULL CHECK (new_units > 0),
  old_units INTEGER NOT NULL CHECK (old_units > 0),
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX security_split_security ON security_split (security_id, effective_on);

-- The detail of a txn with kind 'investment', one to one (decision D3). The header (txn) carries the account, date,
-- payee, memo, void and cleared state. What each activity does to the holding and to cash is an enum in code;
-- v_chk_investment_cash below repeats the cash direction and must agree with it.
-- transfer_txn_id pairs the two sides of a transfer of shares between investment accounts. Like
-- txn_split.transfer_split_id, the key is deferred and has no delete action: both sides insert in one transaction,
-- and deleting one side alone fails at commit.
CREATE TABLE investment_txn (
  txn_id INTEGER NOT NULL PRIMARY KEY REFERENCES txn (id) ON DELETE CASCADE,
  -- Null only for income and expense activities without a security (see the CHECK below).
  security_id INTEGER REFERENCES security (id) ON DELETE RESTRICT,
  activity TEXT NOT NULL CHECK (activity IN ('buy', 'sell', 'dividend', 'interest', 'other_income',
    'other_expense', 'return_of_capital', 'reinvest_dividend', 'reinvest_interest', 'add_shares', 'remove_shares',
    'short_sell', 'cover_short', 'cap_gain_untaxed', 'cap_gain_tapered', 'cap_gain_taxed',
    'reinvest_cap_gain_untaxed', 'reinvest_cap_gain_tapered', 'reinvest_cap_gain_taxed', 'transfer_in',
    'transfer_out', 'transfer_in_short', 'transfer_out_short')),
  -- Unsigned, as Money stores them: the activity gives the direction.
  quantity_e8 INTEGER CHECK (quantity_e8 >= 0),
  price_e10 INTEGER CHECK (price_e10 >= 0),
  total_cents INTEGER NOT NULL CHECK (total_cents >= 0),
  commission_cents INTEGER CHECK (commission_cents >= 0),
  -- Money's amtInt.
  accrued_interest_cents INTEGER,
  -- Income or expense category for income and expense activities; null: the activity's default role category.
  category_id INTEGER REFERENCES category (id) ON DELETE RESTRICT,
  transfer_txn_id INTEGER UNIQUE
    REFERENCES investment_txn (txn_id) ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED,
  -- Null: the account's default (FIFO).
  lot_method TEXT CHECK (lot_method IN ('fifo', 'lifo', 'specific', 'average')),
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (transfer_txn_id != txn_id),
  -- An activity that changes the holding or its cost names the security.
  CHECK (security_id IS NOT NULL OR activity IN ('dividend', 'interest', 'other_income', 'other_expense',
    'cap_gain_untaxed', 'cap_gain_tapered', 'cap_gain_taxed'))
) STRICT;

CREATE INDEX investment_txn_security ON investment_txn (security_id);
CREATE INDEX investment_txn_category ON investment_txn (category_id);

-- The cash leg of an investment activity: the split, usually in the linked cash account, that points at it. A split
-- is exactly one of: a category (or uncategorised), one side of a transfer, or a cash leg.
-- NO ACTION rather than the design's RESTRICT: RESTRICT is checked at once, inside the cascade, so it would refuse
-- to delete an investment txn whose cash leg is one of its own splits even though the same DELETE removes that
-- split. NO ACTION is checked at the end of the statement, so a cash leg left behind in another txn still stops it.
ALTER TABLE txn_split ADD COLUMN investment_txn_id INTEGER
  REFERENCES investment_txn (txn_id) ON DELETE NO ACTION
  CHECK (investment_txn_id IS NULL OR (category_id IS NULL AND transfer_split_id IS NULL));

CREATE UNIQUE INDEX txn_split_investment ON txn_split (investment_txn_id) WHERE investment_txn_id IS NOT NULL;

-- Reports must not take a cash leg for an uncategorised line (decision D3), so v_split_effective gains the flag.
-- Its other columns are unchanged.
DROP VIEW v_split_effective;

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
  coalesce(s.expense_type, c.expense_type) AS expense_type,
  s.investment_txn_id,
  s.investment_txn_id IS NOT NULL AS is_investment_cash
FROM txn_split s
JOIN txn t ON t.id = s.txn_id
LEFT JOIN category c ON c.id = s.category_id;

-- Tax lots. A lot opens on an add activity; disposals close all or part of it. The sum of a lot's disposals must
-- not exceed its quantity: a CHECK cannot say that, so v_chk_lots checks it and the data layer enforces it.
CREATE TABLE investment_lot (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  account_id INTEGER NOT NULL REFERENCES account (id) ON DELETE RESTRICT,
  security_id INTEGER NOT NULL REFERENCES security (id) ON DELETE RESTRICT,
  -- Null for a lot Money kept without an opening transaction.
  open_txn_id INTEGER REFERENCES investment_txn (txn_id) ON DELETE RESTRICT,
  opened_on TEXT NOT NULL CHECK (date(opened_on) IS opened_on),
  quantity_e8 INTEGER NOT NULL CHECK (quantity_e8 > 0),
  -- Null: from the opening transaction.
  cost_cents INTEGER CHECK (cost_cents >= 0),
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX investment_lot_holding ON investment_lot (account_id, security_id);
CREATE INDEX investment_lot_security ON investment_lot (security_id);
CREATE INDEX investment_lot_open_txn ON investment_lot (open_txn_id);

CREATE TABLE lot_disposal (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  lot_id INTEGER NOT NULL REFERENCES investment_lot (id) ON DELETE CASCADE,
  -- Nullable: a Money lot whose closing transaction cannot be found.
  close_txn_id INTEGER REFERENCES investment_txn (txn_id) ON DELETE RESTRICT,
  closed_on TEXT NOT NULL CHECK (date(closed_on) IS closed_on),
  quantity_e8 INTEGER NOT NULL CHECK (quantity_e8 > 0),
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX lot_disposal_lot ON lot_disposal (lot_id);
CREATE INDEX lot_disposal_close_txn ON lot_disposal (close_txn_id);

-- Check views: each must return no rows. ------------------------------------------------------------------------

-- Every investment txn has its detail row, and only investment txns have one.
CREATE VIEW v_chk_investment_txns AS
SELECT t.id AS txn_id, 'missing_detail' AS problem
FROM txn t
WHERE t.kind = 'investment' AND NOT EXISTS (SELECT 1 FROM investment_txn i WHERE i.txn_id = t.id)
UNION ALL
SELECT i.txn_id, 'not_investment' AS problem
FROM investment_txn i
JOIN txn t ON t.id = i.txn_id
WHERE t.kind != 'investment';

-- Cash legs: an activity without cash has none, and the sign follows the activity (positive into the account the
-- leg is in). Zero is allowed. The activity lists must agree with the activity enum in code.
CREATE VIEW v_chk_investment_cash AS
SELECT split_id, investment_txn_id, problem
FROM (
  SELECT
    s.id AS split_id,
    s.investment_txn_id,
    CASE
      WHEN i.activity IN ('reinvest_dividend', 'reinvest_interest', 'reinvest_cap_gain_untaxed',
        'reinvest_cap_gain_tapered', 'reinvest_cap_gain_taxed', 'add_shares', 'remove_shares', 'transfer_in',
        'transfer_out', 'transfer_in_short', 'transfer_out_short') THEN 'unexpected'
      WHEN i.activity IN ('sell', 'dividend', 'interest', 'other_income', 'return_of_capital', 'short_sell',
        'cap_gain_untaxed', 'cap_gain_tapered', 'cap_gain_taxed') AND s.amount_cents < 0 THEN 'sign'
      WHEN i.activity IN ('buy', 'other_expense', 'cover_short') AND s.amount_cents > 0 THEN 'sign'
    END AS problem
  FROM txn_split s
  JOIN investment_txn i ON i.txn_id = s.investment_txn_id
)
WHERE problem IS NOT NULL;

-- Transfers of shares between investment accounts: each side points back, the sides are in different accounts,
-- the activities pair up (in with out, short with short), and both sides move the same security and quantity.
-- A transfer activity with no transfer_txn_id is allowed: shares moved to or from an account outside the book
-- (staging allows it too). Only a row that names a partner is checked.
CREATE VIEW v_chk_investment_transfers AS
SELECT txn_id, transfer_txn_id, problem
FROM (
  SELECT
    i.txn_id,
    i.transfer_txn_id,
    CASE
      WHEN p.transfer_txn_id IS NOT i.txn_id THEN 'not_paired'
      WHEN ti.account_id = tp.account_id THEN 'same_account'
      WHEN NOT ((i.activity = 'transfer_in' AND p.activity = 'transfer_out')
        OR (i.activity = 'transfer_out' AND p.activity = 'transfer_in')
        OR (i.activity = 'transfer_in_short' AND p.activity = 'transfer_out_short')
        OR (i.activity = 'transfer_out_short' AND p.activity = 'transfer_in_short')) THEN 'activity'
      WHEN i.security_id IS NOT p.security_id THEN 'security'
      WHEN i.quantity_e8 IS NOT p.quantity_e8 THEN 'quantity'
    END AS problem
  FROM investment_txn i
  JOIN txn ti ON ti.id = i.txn_id
  JOIN investment_txn p ON p.txn_id = i.transfer_txn_id
  JOIN txn tp ON tp.id = p.txn_id
)
WHERE problem IS NOT NULL;

-- A lot whose disposals add up to more than its quantity. sum() raises an error on overflow, never a float.
CREATE VIEW v_chk_lots AS
SELECT l.id AS lot_id, 'over_disposed' AS problem
FROM investment_lot l
JOIN lot_disposal d ON d.lot_id = l.id
GROUP BY l.id
HAVING sum(d.quantity_e8) > l.quantity_e8;

-- Row times and tombstones ---------------------------------------------------------------------------------------
-- The pattern of V1. Tombstone keys: the uid; for loan ["<account uid>"]; for loan_rate
-- ["<account uid>","<effective_on>"]; for security_price ["<security uid>","<as_of>"]; for investment_txn
-- ["<txn uid>"]. A row deleted by CASCADE with its parent leaves no tombstone of its own: the parent's covers it.
-- For loan_rate that needs the loan row in the condition, because deleting a loan leaves its account in place.

CREATE TRIGGER security_inserted AFTER INSERT ON security
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE security
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER security_updated AFTER UPDATE ON security
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE security
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER security_deleted AFTER DELETE ON security
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('security', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER security_split_inserted AFTER INSERT ON security_split
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE security_split
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER security_split_updated AFTER UPDATE ON security_split
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE security_split
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER security_split_deleted AFTER DELETE ON security_split
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('security_split', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER investment_lot_inserted AFTER INSERT ON investment_lot
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE investment_lot
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER investment_lot_updated AFTER UPDATE ON investment_lot
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE investment_lot
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER investment_lot_deleted AFTER DELETE ON investment_lot
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('investment_lot', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER lot_disposal_inserted AFTER INSERT ON lot_disposal
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE lot_disposal
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER lot_disposal_updated AFTER UPDATE ON lot_disposal
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE lot_disposal
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER lot_disposal_deleted AFTER DELETE ON lot_disposal
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('lot_disposal', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER loan_inserted AFTER INSERT ON loan
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE loan
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE account_id = NEW.account_id;
END;

CREATE TRIGGER loan_updated AFTER UPDATE ON loan
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE loan
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE account_id = NEW.account_id;
END;

CREATE TRIGGER loan_deleted AFTER DELETE ON loan
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'loan', json_array(a.uid), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM account a WHERE a.id = OLD.account_id;
END;

CREATE TRIGGER loan_rate_inserted AFTER INSERT ON loan_rate
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE loan_rate
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE account_id = NEW.account_id AND effective_on = NEW.effective_on;
END;

CREATE TRIGGER loan_rate_updated AFTER UPDATE ON loan_rate
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE loan_rate
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE account_id = NEW.account_id AND effective_on = NEW.effective_on;
END;

CREATE TRIGGER loan_rate_deleted AFTER DELETE ON loan_rate
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'loan_rate', json_array(a.uid, OLD.effective_on), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM account a JOIN loan l ON l.account_id = a.id
    WHERE a.id = OLD.account_id;
END;

CREATE TRIGGER security_price_inserted AFTER INSERT ON security_price
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE security_price
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE security_id = NEW.security_id AND as_of = NEW.as_of;
END;

CREATE TRIGGER security_price_updated AFTER UPDATE ON security_price
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE security_price
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE security_id = NEW.security_id AND as_of = NEW.as_of;
END;

CREATE TRIGGER security_price_deleted AFTER DELETE ON security_price
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'security_price', json_array(s.uid, OLD.as_of), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM security s WHERE s.id = OLD.security_id;
END;

CREATE TRIGGER investment_txn_inserted AFTER INSERT ON investment_txn
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE investment_txn
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE txn_id = NEW.txn_id;
END;

CREATE TRIGGER investment_txn_updated AFTER UPDATE ON investment_txn
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE investment_txn
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE txn_id = NEW.txn_id;
END;

CREATE TRIGGER investment_txn_deleted AFTER DELETE ON investment_txn
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'investment_txn', json_array(t.uid), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM txn t WHERE t.id = OLD.txn_id;
END;

-- Sync keys made of a row's own columns cannot change: an UPDATE would move the row to a new key and leave no
-- tombstone for the old one. To change one, delete the row and insert it again. loan.account_id and
-- investment_txn.txn_id are INTEGER PRIMARY KEY, so an UPDATE can also change them through rowid: their triggers
-- fire on every UPDATE, not only UPDATE OF the column.

CREATE TRIGGER loan_key_unchanged BEFORE UPDATE ON loan
WHEN NEW.account_id IS NOT OLD.account_id
BEGIN
  SELECT RAISE(ABORT, 'loan account cannot change');
END;

CREATE TRIGGER loan_rate_key_unchanged BEFORE UPDATE OF account_id, effective_on ON loan_rate
WHEN NEW.account_id IS NOT OLD.account_id OR NEW.effective_on IS NOT OLD.effective_on
BEGIN
  SELECT RAISE(ABORT, 'loan rate key cannot change');
END;

CREATE TRIGGER security_price_key_unchanged BEFORE UPDATE OF security_id, as_of ON security_price
WHEN NEW.security_id IS NOT OLD.security_id OR NEW.as_of IS NOT OLD.as_of
BEGIN
  SELECT RAISE(ABORT, 'security price key cannot change');
END;

CREATE TRIGGER investment_txn_key_unchanged BEFORE UPDATE ON investment_txn
WHEN NEW.txn_id IS NOT OLD.txn_id
BEGIN
  SELECT RAISE(ABORT, 'investment txn key cannot change');
END;
