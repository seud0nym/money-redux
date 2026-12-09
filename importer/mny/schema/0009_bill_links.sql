-- 0009_bill_links.sql  --  applied after 0008
--
-- Bill payments linked to their schedule, and how a schedule's amount is worked out. Found by structure on the
-- synthetic sample (2026-12-09; see docs/money-notes.md):
--   * An entered bill payment is an ordinary TRN row whose TRN.hbillHead names the schedule (BILL head row) and whose
--     TRN.iinst is the occurrence it paid (0 the first). Money stores the number, not the date: the date is the one the
--     schedule's rule gives that occurrence (the segment rule used for next_due_on). On the sample every payment's
--     occurrence date is its posted date.
--   * A schedule's amount is fixed, Money's average of the last BILL.cEstInst payments, the credit card planner's
--     estimated spending (a card payment, TRN.fCCPmt on the template, whose template holds 0.00), or a loan payment
--     worked out from the loan's terms (0004).
--   * Later BILL rows of a schedule (iinst > 0) record an edit from that occurrence on. Money's edits of one occurrence
--     (moved or skipped) cannot yet be told apart from edits of the series, so they are not staged as exceptions: the
--     extractor counts them, and the raw archive keeps them.

-- The schedule a payment was entered from (TRN.hbillHead). NULL for any other row, and for a payment whose schedule
-- was not staged (counted).
ALTER TABLE txn ADD COLUMN schedule_id INTEGER REFERENCES schedule (id) ON DELETE SET NULL;
-- The date the schedule's rule gives the occurrence paid (from TRN.iinst). NULL when not worked out (counted).
ALTER TABLE txn ADD COLUMN schedule_occurrence_on TEXT
  CHECK (schedule_occurrence_on IS NULL OR date(schedule_occurrence_on) IS schedule_occurrence_on);
ALTER TABLE txn ADD COLUMN src_bill_iinst INTEGER;                  -- raw TRN.iinst of a bill payment
CREATE INDEX ix_txn_schedule ON txn (schedule_id);

-- fixed: amount_cents as Money holds it; average: Money's average of the last estimate_count payments (amount_cents is
-- the current figure); card_spending: the card planner's estimated spending; loan: principal and interest worked out
-- from the loan's terms for each payment (schedule_split holds the next one).
ALTER TABLE schedule ADD COLUMN amount_method TEXT NOT NULL DEFAULT 'fixed'
  CHECK (amount_method IN ('fixed', 'average', 'card_spending', 'loan'));
ALTER TABLE schedule ADD COLUMN estimate_count INTEGER CHECK (estimate_count IS NULL OR estimate_count >= 1);  -- for 'average'
ALTER TABLE schedule ADD COLUMN src_est_inst INTEGER;               -- raw BILL.cEstInst of the latest row
ALTER TABLE schedule ADD COLUMN src_cc_pmt INTEGER;                 -- raw TRN.fCCPmt of the template (1: card payment)

-- Integrity checks.
CREATE VIEW v_chk_schedule_amount_method AS
SELECT id AS schedule_id
FROM schedule
WHERE (amount_method = 'average') != (estimate_count IS NOT NULL);

CREATE VIEW v_chk_txn_schedule AS
SELECT id AS txn_id
FROM txn
WHERE schedule_occurrence_on IS NOT NULL AND schedule_id IS NULL;

PRAGMA user_version = 9;
