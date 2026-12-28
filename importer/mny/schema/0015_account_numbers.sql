-- 0015_account_numbers.sql  --  applied after 0014
--
-- The end of each account's number (issue 13). Money scrambles ACCT.mNum with one key per file; the marker account
-- _MoneyRedux, whose number is known, gives the key (see docs/money-notes.md). The marker is not staged. The full
-- number is not staged either: it stays, scrambled, in the raw archive.

-- SENSITIVE: never log or report it. The last four letters and digits of the number, fewer if it has fewer.
ALTER TABLE account ADD COLUMN account_number_last4 TEXT
  CHECK (account_number_last4 IS NULL OR length(account_number_last4) BETWEEN 1 AND 4);
-- 'none': Money has no number for the account. 'decoded': account_number_last4 has its end. 'locked': Money has one
-- that could not be read (no marker account, or a wrong number on it).
ALTER TABLE account ADD COLUMN account_number_state TEXT NOT NULL DEFAULT 'none'
  CHECK (account_number_state IN ('none', 'decoded', 'locked')
    AND (account_number_state = 'decoded') = (account_number_last4 IS NOT NULL));

PRAGMA user_version = 15;
