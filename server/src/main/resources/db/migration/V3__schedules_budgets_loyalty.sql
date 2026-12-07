-- V3: schedules, budget and loyalty programs. From docs/schema-design.md, sections 3.6 to 3.8 and decision D6, with
-- the conventions of V1 (see the header of V1__core.sql): STRICT tables, UUIDv7 uids, row times and tombstones set by
-- the triggers at the end of this file, dates as TEXT YYYY-MM-DD, flags 0/1, enums as TEXT with a CHECK.
--
-- Scales: money _cents, loyalty units _e6 (units x 10^6). No SQL here multiplies two scaled values: the monthly
-- figure of a budget line, a loan payment's principal and interest, and points earned are computed in Java.
--
-- txn.schedule_id, txn.schedule_occurrence_on and account.loyalty_program_id refer to tables made here, so they are
-- added here with ALTER TABLE ADD COLUMN (see the header of V1__core.sql).

-- 3.8 Loyalty programs (first: account.loyalty_program_id refers to them) -------------------------------------

CREATE TABLE loyalty_program (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT COLLATE NOCASE NOT NULL UNIQUE,
  -- Entered by the user, never imported (staging does not carry it). Sensitive (docs/privacy-and-logging.md): never
  -- indexed, in a view, in a predicate or logged.
  member_number TEXT,
  unit TEXT NOT NULL CHECK (unit IN ('points', 'miles', 'other')),
  -- Null: units do not expire.
  expiry_months INTEGER CHECK (expiry_months >= 1),
  website TEXT,
  notes TEXT,
  is_closed INTEGER NOT NULL DEFAULT 0 CHECK (is_closed IN (0, 1)),
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

-- Earn rate at a payee: units_e6 for every spend_cents spent. A ratio, so points are worked out in Java.
CREATE TABLE loyalty_program_payee (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  program_id INTEGER NOT NULL REFERENCES loyalty_program (id) ON DELETE CASCADE,
  payee_id INTEGER NOT NULL REFERENCES payee (id) ON DELETE CASCADE,
  units_e6 INTEGER NOT NULL CHECK (units_e6 > 0),
  spend_cents INTEGER NOT NULL CHECK (spend_cents > 0),
  notes TEXT,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  UNIQUE (program_id, payee_id)
) STRICT;

CREATE INDEX loyalty_program_payee_payee ON loyalty_program_payee (payee_id);

CREATE TABLE loyalty_award (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  program_id INTEGER NOT NULL REFERENCES loyalty_program (id) ON DELETE CASCADE,
  account_id INTEGER REFERENCES account (id) ON DELETE SET NULL,
  -- The purchase that earned it.
  txn_id INTEGER REFERENCES txn (id) ON DELETE SET NULL,
  awarded_on TEXT NOT NULL CHECK (date(awarded_on) IS awarded_on),
  -- Signed: negative for a redemption.
  units_e6 INTEGER NOT NULL,
  expires_on TEXT CHECK (date(expires_on) IS expires_on),
  -- 1: the user entered expires_on; 0: it follows the program's expiry_months.
  is_expiry_entered INTEGER NOT NULL DEFAULT 0 CHECK (is_expiry_entered IN (0, 1)),
  memo TEXT,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX loyalty_award_program ON loyalty_award (program_id, awarded_on);
CREATE INDEX loyalty_award_account ON loyalty_award (account_id);
CREATE INDEX loyalty_award_txn ON loyalty_award (txn_id);

-- The program a card earns into.
ALTER TABLE account ADD COLUMN loyalty_program_id INTEGER REFERENCES loyalty_program (id) ON DELETE SET NULL;

CREATE INDEX account_loyalty_program ON account (loyalty_program_id);

-- 3.6 Schedules ------------------------------------------------------------------------------------------------

-- Scheduled bills, deposits and transfers (decision D6). The recurrence is frequency x interval_count, with the day
-- of the month for monthly and semi-monthly rules. next_due_on is stored, not derived: Money lets users skip and
-- move it. The forecast is computed from schedules and their exceptions, never stored.
CREATE TABLE schedule (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  -- Null: a reminder with no pay-from account (Money allows it).
  account_id INTEGER REFERENCES account (id) ON DELETE CASCADE,
  payee_id INTEGER REFERENCES payee (id) ON DELETE SET NULL,
  memo TEXT,
  number TEXT COLLATE NOCASE,
  -- The next payment, signed for account_id.
  amount_cents INTEGER NOT NULL,
  -- fixed; average of the last estimate_count payments; card_spending (Money's planner spending); loan (worked out
  -- from loan and loan_rate). amount_cents holds the current figure whatever the method.
  amount_method TEXT NOT NULL CHECK (amount_method IN ('fixed', 'average', 'card_spending', 'loan')),
  estimate_count INTEGER CHECK (estimate_count >= 1),
  frequency TEXT NOT NULL
    CHECK (frequency IN ('once', 'daily', 'weekly', 'semi_monthly', 'monthly', 'yearly')),
  interval_count INTEGER NOT NULL DEFAULT 1 CHECK (interval_count >= 1),
  -- Day of the month, -1 for the last day; month_day_2 is the second day of a semi-monthly rule.
  month_day INTEGER CHECK (month_day BETWEEN 1 AND 31 OR month_day = -1),
  month_day_2 INTEGER CHECK (month_day_2 BETWEEN 1 AND 31 OR month_day_2 = -1),
  start_on TEXT NOT NULL CHECK (date(start_on) IS start_on),
  -- The next unpaid occurrence. Null once ended.
  next_due_on TEXT CHECK (date(next_due_on) IS next_due_on),
  end_on TEXT CHECK (date(end_on) IS end_on),
  max_occurrences INTEGER CHECK (max_occurrences >= 1),
  occurrences_done INTEGER NOT NULL DEFAULT 0 CHECK (occurrences_done >= 0),
  auto_enter INTEGER NOT NULL DEFAULT 0 CHECK (auto_enter IN (0, 1)),
  -- 0: ended or abandoned, kept for history.
  is_active INTEGER NOT NULL DEFAULT 1 CHECK (is_active IN (0, 1)),
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK ((amount_method = 'average') = (estimate_count IS NOT NULL)),
  CHECK (month_day_2 IS NULL OR frequency = 'semi_monthly')
) STRICT;

-- Forecast and bill list.
CREATE INDEX schedule_due ON schedule (is_active, next_due_on);
CREATE INDEX schedule_account ON schedule (account_id);
CREATE INDEX schedule_payee ON schedule (payee_id);

-- A line of a schedule, the same shape as txn_split, except that a transfer line names the other account: the other
-- side does not exist until an occurrence is entered. A loan payment's lines are marked with loan_part; their
-- amounts are recomputed for each occurrence from loan and loan_rate.
CREATE TABLE schedule_split (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  schedule_id INTEGER NOT NULL REFERENCES schedule (id) ON DELETE CASCADE,
  line_no INTEGER NOT NULL CHECK (line_no >= 0),
  -- For the next due occurrence.
  amount_cents INTEGER NOT NULL,
  category_id INTEGER REFERENCES category (id) ON DELETE SET NULL,
  transfer_account_id INTEGER REFERENCES account (id) ON DELETE RESTRICT,
  loan_part TEXT CHECK (loan_part IN ('principal', 'interest', 'extra')),
  memo TEXT,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (category_id IS NULL OR transfer_account_id IS NULL),
  UNIQUE (schedule_id, line_no)
) STRICT;

CREATE INDEX schedule_split_category ON schedule_split (category_id);
CREATE INDEX schedule_split_transfer_account ON schedule_split (transfer_account_id);

-- One occurrence skipped, moved or changed in amount, without changing the series. occurrence_on is the date the
-- rule gives. A skip carries nothing else; a change carries a new date, a new amount or both.
CREATE TABLE schedule_exception (
  schedule_id INTEGER NOT NULL REFERENCES schedule (id) ON DELETE CASCADE,
  occurrence_on TEXT NOT NULL CHECK (date(occurrence_on) IS occurrence_on),
  action TEXT NOT NULL CHECK (action IN ('skip', 'change')),
  moved_to_on TEXT CHECK (date(moved_to_on) IS moved_to_on),
  amount_cents INTEGER,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (schedule_id, occurrence_on),
  CHECK (action = 'change' OR (moved_to_on IS NULL AND amount_cents IS NULL)),
  CHECK (action = 'skip' OR moved_to_on IS NOT NULL OR amount_cents IS NOT NULL)
) STRICT, WITHOUT ROWID;

-- The schedule occurrence a transaction was entered from. A schedule_id needs its occurrence date; not the other
-- way round, so deleting the schedule (SET NULL) keeps the date. The date column comes first: the CHECK on
-- schedule_id names it.
ALTER TABLE txn ADD COLUMN schedule_occurrence_on TEXT
  CHECK (date(schedule_occurrence_on) IS schedule_occurrence_on);

ALTER TABLE txn ADD COLUMN schedule_id INTEGER
  REFERENCES schedule (id) ON DELETE SET NULL
  CHECK (schedule_id IS NULL OR schedule_occurrence_on IS NOT NULL);

CREATE INDEX txn_schedule ON txn (schedule_id, schedule_occurrence_on);

-- 3.7 Budget ---------------------------------------------------------------------------------------------------

-- One monthly budget per book; the month it starts in is book.budget_start_month. Lines can have any frequency and
-- are shown as a monthly figure, computed in Java with Money's rule (365.25-day year, half-up), never stored.
CREATE TABLE budget_group (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  kind TEXT NOT NULL CHECK (kind IN ('income', 'expense', 'debt', 'transfer_in', 'transfer_out')),
  name TEXT COLLATE NOCASE NOT NULL,
  sort_order INTEGER NOT NULL DEFAULT 0,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

-- An amount per period for a category, or a named line with no category. Not unique per category: Money's Advanced
-- budget can hold more than one line for a category. Income positive, spending negative. A custom line keeps its
-- amounts by calendar month in budget_line_month and ignores amount_cents, frequency and interval_count.
CREATE TABLE budget_line (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  -- Null: shown under "Other" (Money allows lines without a group).
  group_id INTEGER REFERENCES budget_group (id) ON DELETE SET NULL,
  category_id INTEGER REFERENCES category (id) ON DELETE RESTRICT,
  name TEXT COLLATE NOCASE,
  -- Per period: every interval_count x frequency.
  amount_cents INTEGER,
  frequency TEXT CHECK (frequency IN ('once', 'daily', 'weekly', 'semi_monthly', 'monthly', 'yearly')),
  interval_count INTEGER CHECK (interval_count >= 1),
  starts_on TEXT CHECK (date(starts_on) IS starts_on),
  is_custom INTEGER NOT NULL DEFAULT 0 CHECK (is_custom IN (0, 1)),
  alert_cents INTEGER,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  CHECK (category_id IS NOT NULL OR name IS NOT NULL),
  CHECK (is_custom = 1 OR (amount_cents IS NOT NULL AND frequency IS NOT NULL AND interval_count IS NOT NULL))
) STRICT;

CREATE INDEX budget_line_group ON budget_line (group_id);
CREATE INDEX budget_line_category ON budget_line (category_id);

-- A custom line's amount for one calendar month (1 = January, whatever month the budget starts in).
CREATE TABLE budget_line_month (
  line_id INTEGER NOT NULL REFERENCES budget_line (id) ON DELETE CASCADE,
  month INTEGER NOT NULL CHECK (month BETWEEN 1 AND 12),
  amount_cents INTEGER NOT NULL,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (line_id, month)
) STRICT, WITHOUT ROWID;

CREATE TABLE savings_goal (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  uid TEXT NOT NULL UNIQUE CHECK (length(uid) = 36 AND ltrim(uid, '0123456789abcdef-') = ''
    AND length(replace(uid, '-', '')) = 32 AND substr(uid, 9, 1) = '-' AND substr(uid, 14, 2) = '-7'
    AND substr(uid, 19, 1) = '-' AND substr(uid, 20, 1) IN ('8', '9', 'a', 'b') AND substr(uid, 24, 1) = '-'),
  name TEXT COLLATE NOCASE NOT NULL,
  -- Null: a goal with no amount (Money allows it).
  target_cents INTEGER CHECK (target_cents > 0),
  target_on TEXT CHECK (date(target_on) IS target_on),
  -- Where the money is saved.
  account_id INTEGER REFERENCES account (id) ON DELETE SET NULL,
  notes TEXT,
  mny_id INTEGER UNIQUE,
  created_at_ms INTEGER NOT NULL DEFAULT 0,
  updated_at_ms INTEGER NOT NULL DEFAULT 0
) STRICT;

CREATE INDEX savings_goal_account ON savings_goal (account_id);

-- Check views: each must return no rows. ------------------------------------------------------------------------

-- A schedule whose lines do not sum to its amount. A schedule with no lines is not checked: it is entered as one
-- uncategorised line. sum() raises an error on overflow, never a float.
CREATE VIEW v_chk_schedule_totals AS
SELECT sc.id AS schedule_id, sc.amount_cents, count(s.id) AS split_count,
  sum(s.amount_cents) AS split_total_cents
FROM schedule sc
JOIN schedule_split s ON s.schedule_id = sc.id
GROUP BY sc.id
HAVING sum(s.amount_cents) != sc.amount_cents;

-- A transfer line to the schedule's own account.
CREATE VIEW v_chk_schedule_transfers AS
SELECT s.id AS split_id, s.schedule_id, 'same_account' AS problem
FROM schedule_split s
JOIN schedule sc ON sc.id = s.schedule_id
WHERE s.transfer_account_id = sc.account_id;

-- Row times and tombstones ---------------------------------------------------------------------------------------
-- The pattern of V1. Tombstone keys: the uid; for schedule_exception ["<schedule uid>","<occurrence_on>"]; for
-- budget_line_month ["<line uid>",<month>]. A link row deleted by CASCADE with its parent leaves no tombstone of its
-- own: the parent's covers it.
CREATE TRIGGER loyalty_program_inserted AFTER INSERT ON loyalty_program
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE loyalty_program
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER loyalty_program_updated AFTER UPDATE ON loyalty_program
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE loyalty_program
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER loyalty_program_deleted AFTER DELETE ON loyalty_program
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('loyalty_program', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER loyalty_program_payee_inserted AFTER INSERT ON loyalty_program_payee
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE loyalty_program_payee
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER loyalty_program_payee_updated AFTER UPDATE ON loyalty_program_payee
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE loyalty_program_payee
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER loyalty_program_payee_deleted AFTER DELETE ON loyalty_program_payee
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('loyalty_program_payee', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER loyalty_award_inserted AFTER INSERT ON loyalty_award
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE loyalty_award
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER loyalty_award_updated AFTER UPDATE ON loyalty_award
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE loyalty_award
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER loyalty_award_deleted AFTER DELETE ON loyalty_award
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('loyalty_award', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER schedule_inserted AFTER INSERT ON schedule
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE schedule
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER schedule_updated AFTER UPDATE ON schedule
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE schedule
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER schedule_deleted AFTER DELETE ON schedule
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('schedule', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER schedule_split_inserted AFTER INSERT ON schedule_split
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE schedule_split
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER schedule_split_updated AFTER UPDATE ON schedule_split
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE schedule_split
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER schedule_split_deleted AFTER DELETE ON schedule_split
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('schedule_split', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER budget_group_inserted AFTER INSERT ON budget_group
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE budget_group
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER budget_group_updated AFTER UPDATE ON budget_group
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE budget_group
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER budget_group_deleted AFTER DELETE ON budget_group
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('budget_group', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER budget_line_inserted AFTER INSERT ON budget_line
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE budget_line
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER budget_line_updated AFTER UPDATE ON budget_line
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE budget_line
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER budget_line_deleted AFTER DELETE ON budget_line
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('budget_line', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER savings_goal_inserted AFTER INSERT ON savings_goal
WHEN NEW.created_at_ms = 0 OR NEW.updated_at_ms = 0
BEGIN
  UPDATE savings_goal
    SET created_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER),
      updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE id = NEW.id;
END;

CREATE TRIGGER savings_goal_updated AFTER UPDATE ON savings_goal
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE savings_goal
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE id = NEW.id;
END;

CREATE TRIGGER savings_goal_deleted AFTER DELETE ON savings_goal
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    VALUES ('savings_goal', OLD.uid, CAST(round(unixepoch('subsec') * 1000) AS INTEGER));
END;

CREATE TRIGGER schedule_exception_inserted AFTER INSERT ON schedule_exception
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE schedule_exception
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE schedule_id = NEW.schedule_id AND occurrence_on = NEW.occurrence_on;
END;

CREATE TRIGGER schedule_exception_updated AFTER UPDATE ON schedule_exception
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE schedule_exception
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE schedule_id = NEW.schedule_id AND occurrence_on = NEW.occurrence_on;
END;

CREATE TRIGGER schedule_exception_deleted AFTER DELETE ON schedule_exception
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'schedule_exception', json_array(s.uid, OLD.occurrence_on), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM schedule s WHERE s.id = OLD.schedule_id;
END;

CREATE TRIGGER budget_line_month_inserted AFTER INSERT ON budget_line_month
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE budget_line_month
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE line_id = NEW.line_id AND month = NEW.month;
END;

CREATE TRIGGER budget_line_month_updated AFTER UPDATE ON budget_line_month
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE budget_line_month
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE line_id = NEW.line_id AND month = NEW.month;
END;

CREATE TRIGGER budget_line_month_deleted AFTER DELETE ON budget_line_month
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'budget_line_month', json_array(l.uid, OLD.month), CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM budget_line l WHERE l.id = OLD.line_id;
END;

-- Sync keys made of a row's own columns cannot change: an UPDATE would move the row to a new key and leave no
-- tombstone for the old one. To change one, delete the row and insert it again. Both tables are WITHOUT ROWID, so
-- UPDATE OF the key columns covers every way to change them.

CREATE TRIGGER schedule_exception_key_unchanged BEFORE UPDATE OF schedule_id, occurrence_on ON schedule_exception
WHEN NEW.schedule_id IS NOT OLD.schedule_id OR NEW.occurrence_on IS NOT OLD.occurrence_on
BEGIN
  SELECT RAISE(ABORT, 'schedule exception key cannot change');
END;

CREATE TRIGGER budget_line_month_key_unchanged BEFORE UPDATE OF line_id, month ON budget_line_month
WHEN NEW.line_id IS NOT OLD.line_id OR NEW.month IS NOT OLD.month
BEGIN
  SELECT RAISE(ABORT, 'budget line month key cannot change');
END;
