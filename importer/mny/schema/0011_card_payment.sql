-- 0011_card_payment.sql  --  applied after 0010
--
-- How a credit card is paid, and the day its statement closes (issue 261). Found by structure on the synthetic sample
-- (see docs/money-notes.md):
--   * ACCT.cpm on a card is 1 when the user pays it in full each period, 0 when not.
--   * Money has no closing-day column. ACCT.dtOpenRec and dtEndRec are the start and end dates of the statement the
--     account was last balanced against, so the day comes from those, and only a card that was balanced has one.

-- 1: the card is paid in full each period; 0: it is not. NULL on other kinds, and for a card whose code is absent or
-- not known (counted).
ALTER TABLE account ADD COLUMN is_paid_in_full INTEGER
  CHECK (is_paid_in_full IS NULL OR (kind = 'credit_card' AND is_paid_in_full IN (0, 1)));
-- The day of the month a card's statement closes: 1 to 31 (a shorter month closes on its last day), or -1 for the last
-- day of every month. NULL on other kinds, and for a card never balanced in Money.
ALTER TABLE account ADD COLUMN statement_day INTEGER
  CHECK (statement_day IS NULL
    OR (kind = 'credit_card' AND (statement_day BETWEEN 1 AND 31 OR statement_day = -1)));
-- The end date of the statement a card was last balanced against (ACCT.dtEndRec), which statement_day comes from.
ALTER TABLE account ADD COLUMN last_statement_on TEXT
  CHECK (last_statement_on IS NULL
    OR (kind = 'credit_card' AND date(last_statement_on) IS last_statement_on));
ALTER TABLE account ADD COLUMN src_cpm INTEGER;                     -- raw ACCT.cpm, on every kind

-- Integrity check: a statement day and the date it comes from are both there or both absent.
CREATE VIEW v_chk_card_statement_day AS
SELECT id AS account_id
FROM account
WHERE (statement_day IS NULL) != (last_statement_on IS NULL);

PRAGMA user_version = 11;
