-- 0016_full_account_numbers.sql  --  applied after 0015
--
-- The whole account number, only when the run is asked for it (docs/schema-design.md, D11): the extractor's
-- --full-account-numbers, which the server gives when the book's owner has chosen to keep full numbers. Without it
-- the column is null on every account, and staging has only the last four.

-- SENSITIVE: never log or report it. As Money shows it, with its dashes and spaces, but no control characters. Money
-- keeps 40 characters at most.
ALTER TABLE account ADD COLUMN account_number_full TEXT
  CHECK (account_number_full IS NULL
    OR (length(account_number_full) BETWEEN 1 AND 40 AND account_number_state = 'decoded'));

PRAGMA user_version = 16;
