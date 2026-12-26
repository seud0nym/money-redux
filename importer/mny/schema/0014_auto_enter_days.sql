-- 0014_auto_enter_days.sql  --  applied after 0013
--
-- How many days before its due date Money enters an automatic bill (issue 605). BILL.cDaysAutoEnter holds it in the
-- bill's latest row: -1 when the bill is not entered automatically, else the number of days, 0 for the due date itself
-- (see docs/money-notes.md).

-- 0 also when the bill is not entered automatically.
ALTER TABLE schedule ADD COLUMN auto_enter_days INTEGER NOT NULL DEFAULT 0
  CHECK (auto_enter_days >= 0 AND (auto_enter = 1 OR auto_enter_days = 0));

PRAGMA user_version = 14;
