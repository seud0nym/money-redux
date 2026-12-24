-- V12: what reconciling an account needs that V1's statement table lacks (docs/schema-design.md, section 3.4 and
-- decision D22; issue #530). Nothing has written a statement before V12.

-- What a card's statement asks to be paid, and when. Null except on a credit card's statement: the account's kind is in
-- another table, so the triggers below check it.
ALTER TABLE statement ADD COLUMN minimum_payment_cents INTEGER CHECK (minimum_payment_cents >= 0);

ALTER TABLE statement ADD COLUMN payment_due_on TEXT CHECK (date(payment_due_on) IS payment_due_on);

-- The transactions the statement entered itself for its fees and interest, as adjustment_txn_id is for its adjustment:
-- discarding or undoing the statement deletes them. txn.statement_id cannot say it: it is null while the transaction is
-- unticked, and does not tell one the statement entered from one it ticked.
ALTER TABLE statement ADD COLUMN fee_txn_id INTEGER REFERENCES txn (id) ON DELETE SET NULL
  CHECK (fee_txn_id != adjustment_txn_id);

ALTER TABLE statement ADD COLUMN interest_txn_id INTEGER REFERENCES txn (id) ON DELETE SET NULL
  CHECK (interest_txn_id != fee_txn_id AND interest_txn_id != adjustment_txn_id);

-- A transaction is the fees of one statement at most, and the interest of one at most.
CREATE UNIQUE INDEX statement_fee ON statement (fee_txn_id);
CREATE UNIQUE INDEX statement_interest ON statement (interest_txn_id);

-- Changing a reconciled transaction makes its statement unfinished again, also while another one is. The server still
-- refuses to start a statement while the account has an unfinished one.
DROP INDEX statement_one_open;

CREATE TRIGGER statement_check_card_insert BEFORE INSERT ON statement
WHEN (NEW.minimum_payment_cents IS NOT NULL OR NEW.payment_due_on IS NOT NULL)
  AND NOT EXISTS (SELECT 1 FROM account a WHERE a.id = NEW.account_id AND a.kind = 'credit_card')
BEGIN
  SELECT RAISE(ABORT, 'a minimum payment and its due date need a credit card');
END;

CREATE TRIGGER statement_check_card_update
BEFORE UPDATE OF account_id, minimum_payment_cents, payment_due_on ON statement
WHEN (NEW.minimum_payment_cents IS NOT NULL OR NEW.payment_due_on IS NOT NULL)
  AND NOT EXISTS (SELECT 1 FROM account a WHERE a.id = NEW.account_id AND a.kind = 'credit_card')
BEGIN
  SELECT RAISE(ABORT, 'a minimum payment and its due date need a credit card');
END;

-- Only a Money re-import changes an account's kind (D15). It clears the account's own card columns when the new kind does
-- not allow them; this does the same on its statements, so the re-import is not stopped.
CREATE TRIGGER account_clear_statement_card AFTER UPDATE OF kind ON account
WHEN OLD.kind = 'credit_card' AND NEW.kind != 'credit_card'
BEGIN
  UPDATE statement
    SET minimum_payment_cents = NULL, payment_due_on = NULL
    WHERE account_id = NEW.id AND (minimum_payment_cents IS NOT NULL OR payment_due_on IS NOT NULL);
END;

-- The transactions that were already cleared, on no statement, when a statement ticked them. The row stays when the
-- transaction is unticked and when the statement is finished, so discarding or undoing the statement can put it back to
-- cleared; every other one it ticked goes back to uncleared. Two statements can each have a row for the same
-- transaction.
--
-- The two ids are the row's sync key (deleted_row.row_key ["<statement uid>","<txn uid>"]), so they cannot be updated: a
-- change is a delete and an insert. A row deleted by CASCADE with its statement or transaction leaves no tombstone of its
-- own: the parent's covers it.
CREATE TABLE statement_cleared_before (
  statement_id INTEGER NOT NULL REFERENCES statement (id) ON DELETE CASCADE,
  txn_id INTEGER NOT NULL REFERENCES txn (id) ON DELETE CASCADE,
  updated_at_ms INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (statement_id, txn_id)
) STRICT, WITHOUT ROWID;

CREATE INDEX statement_cleared_before_txn ON statement_cleared_before (txn_id);

CREATE TRIGGER statement_cleared_before_inserted AFTER INSERT ON statement_cleared_before
WHEN NEW.updated_at_ms = 0
BEGIN
  UPDATE statement_cleared_before
    SET updated_at_ms = CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    WHERE statement_id = NEW.statement_id AND txn_id = NEW.txn_id;
END;

CREATE TRIGGER statement_cleared_before_updated AFTER UPDATE ON statement_cleared_before
WHEN NEW.updated_at_ms IS OLD.updated_at_ms
BEGIN
  UPDATE statement_cleared_before
    SET updated_at_ms = max(CAST(round(unixepoch('subsec') * 1000) AS INTEGER), OLD.updated_at_ms + 1)
    WHERE statement_id = NEW.statement_id AND txn_id = NEW.txn_id;
END;

CREATE TRIGGER statement_cleared_before_key_unchanged
BEFORE UPDATE OF statement_id, txn_id ON statement_cleared_before
WHEN NEW.statement_id IS NOT OLD.statement_id OR NEW.txn_id IS NOT OLD.txn_id
BEGIN
  SELECT RAISE(ABORT, 'statement cleared before key cannot change');
END;

CREATE TRIGGER statement_cleared_before_deleted AFTER DELETE ON statement_cleared_before
BEGIN
  INSERT OR REPLACE INTO deleted_row (table_name, row_key, deleted_at_ms)
    SELECT 'statement_cleared_before', json_array(s.uid, t.uid),
      CAST(round(unixepoch('subsec') * 1000) AS INTEGER)
    FROM statement s, txn t
    WHERE s.id = OLD.statement_id AND t.id = OLD.txn_id;
END;

-- A transaction ticked for, entered by, or noted on a statement of another account. V1's view with the last three added.
DROP VIEW v_chk_statement_links;

CREATE VIEW v_chk_statement_links AS
SELECT t.id AS txn_id, st.id AS statement_id, 'txn_account' AS problem
FROM txn t
JOIN statement st ON st.id = t.statement_id
WHERE st.account_id != t.account_id
UNION ALL
SELECT t.id AS txn_id, st.id AS statement_id, 'adjustment_account' AS problem
FROM statement st
JOIN txn t ON t.id = st.adjustment_txn_id
WHERE st.account_id != t.account_id
UNION ALL
SELECT t.id AS txn_id, st.id AS statement_id, 'fee_account' AS problem
FROM statement st
JOIN txn t ON t.id = st.fee_txn_id
WHERE st.account_id != t.account_id
UNION ALL
SELECT t.id AS txn_id, st.id AS statement_id, 'interest_account' AS problem
FROM statement st
JOIN txn t ON t.id = st.interest_txn_id
WHERE st.account_id != t.account_id
UNION ALL
SELECT t.id AS txn_id, st.id AS statement_id, 'cleared_before_account' AS problem
FROM statement_cleared_before cb
JOIN statement st ON st.id = cb.statement_id
JOIN txn t ON t.id = cb.txn_id
WHERE st.account_id != t.account_id;
