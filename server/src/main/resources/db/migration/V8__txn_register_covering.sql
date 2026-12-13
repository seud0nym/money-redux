-- V8: txn_register covers the balance columns (docs/schema-design.md, section 3.4 and decision D18.11; issue #280).
--
-- v_account_balance, the sidebar's balances, sums every non-void row of each account. It found the rows by
-- txn_register (account_id, posted_on, id) but then read each one from the table for is_void, cleared_state and
-- amount_cents: a random page read per transaction, and on an encrypted book a decryption per page. With those three
-- columns at the end of the index, the balance is read from the index alone. The register's balance before a page
-- (account, not void, posted before a date) and its row counts are covered the same way. The leading columns are
-- unchanged, so the register's order and its range searches use the index as before.
--
-- The index keeps its name, so nothing that names it changes.

DROP INDEX txn_register;

CREATE INDEX txn_register ON txn (account_id, posted_on, id, is_void, cleared_state, amount_cents);
