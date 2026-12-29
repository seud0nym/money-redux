-- V15: whether the book keeps whole account numbers (docs/schema-design.md, D11).
-- Off unless the user turns it on: then a Money import fills account.account_number_secret, which is null everywhere
-- while this is 0. The last four are kept either way.

ALTER TABLE book ADD COLUMN keep_full_account_numbers INTEGER NOT NULL DEFAULT 0
  CHECK (keep_full_account_numbers IN (0, 1));
