-- V9: how a credit card is paid (docs/schema-design.md, section 3.2 and decision D20; issue #260). Until V9 a bill
-- that pays a card always paid the amount on the bill, so a card the user pays in full kept a growing debt in the
-- forecast.
--
-- statement_day is the day of the month the card's statement closes, as payment_due_day: 1 to 31 (a shorter month
-- closes on its last day), or -1 for the last day.
--
-- payment_rule says what a bill that pays the card pays. Null: the amount on the bill, as before V9.
-- statement_balance: what was owed when the latest statement closed, less what has been paid since. minimum is
-- reserved for the card's minimum payment and is not accepted by the API yet; it is in the list now because adding a
-- value to a CHECK later means rebuilding the table. Both need a statement day.

ALTER TABLE account ADD COLUMN statement_day INTEGER
  CHECK (statement_day IS NULL
    OR (kind = 'credit_card' AND (statement_day BETWEEN 1 AND 31 OR statement_day = -1)));

ALTER TABLE account ADD COLUMN payment_rule TEXT
  CHECK (payment_rule IS NULL
    OR (kind = 'credit_card' AND statement_day IS NOT NULL
      AND payment_rule IN ('statement_balance', 'minimum')));
