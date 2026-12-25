-- 0013_schedule_line_transfer.sql  --  applied after 0012
--
-- The account a schedule's line transfers to (issue 101). schedule.transfer_account_id holds it for a bill that is a
-- transfer as a whole, which has no lines. A bill with lines can have a transfer among them: a loan payment's Principal
-- line, or part of a pay deposit. Found by structure on the synthetic sample (see docs/money-notes.md):
--   * The line is a split child of the bill's template transaction, and TRN_XFER pairs it with a template row in the
--     other account. All eight loan payment schedules have one such line, whose partner is in the loan account.

-- NULL: not a transfer, or its other account was not staged (counted).
ALTER TABLE schedule_split ADD COLUMN transfer_account_id INTEGER REFERENCES account (id) ON DELETE SET NULL;

-- Integrity check: a line never transfers to the schedule's own account, and a payment worked out from a loan's terms
-- has a line that transfers to a loan.
CREATE VIEW v_chk_schedule_line_transfers AS
SELECT sc.id AS schedule_id
FROM schedule sc
WHERE EXISTS (SELECT 1 FROM schedule_split s
              WHERE s.schedule_id = sc.id AND s.transfer_account_id = sc.account_id)
   OR (sc.amount_method = 'loan'
       AND NOT EXISTS (SELECT 1 FROM schedule_split s
                       JOIN loan l ON l.account_id = s.transfer_account_id
                       WHERE s.schedule_id = sc.id));

PRAGMA user_version = 13;
