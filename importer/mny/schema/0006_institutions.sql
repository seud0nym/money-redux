-- 0006_institutions.sql  --  applied after 0005
--
-- Financial institutions ("held at") and the account details the app keeps. Columns found by structure on the synthetic
-- sample (2026-12-07; see docs/money-notes.md): the institution of each account, its name and a card's limit (stored
-- negative) are verified against the sample's report; the favourite flag, comments and FI.fHidden are unverified.
-- Account numbers are not staged here.

-- One row per FI row, used by an account or not.
CREATE TABLE institution (
  id        INTEGER PRIMARY KEY,                                    -- Money FI.hfi
  name      TEXT NOT NULL COLLATE NOCASE UNIQUE,                    -- FI.szFull, trimmed; extractor de-duplicates and counts
  notes     TEXT,                                                   -- FI.mComment, as stored
  is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1))  -- FI.fHidden
) STRICT;

ALTER TABLE account ADD COLUMN institution_id INTEGER REFERENCES institution (id) ON DELETE SET NULL;  -- ACCT.hfi
ALTER TABLE account ADD COLUMN is_favourite INTEGER NOT NULL DEFAULT 0 CHECK (is_favourite IN (0, 1));  -- ACCT.fFavorite
-- A card's credit limit, unsigned. Money stores it negative in ACCT.amtLimit (-5000.0000 is a 5,000.00 limit).
ALTER TABLE account ADD COLUMN credit_limit_cents INTEGER
  CHECK (credit_limit_cents IS NULL OR (credit_limit_cents >= 0 AND kind = 'credit_card'));
-- ACCT.amtLimit as Money stores it, for every kind. On other kinds its meaning is not known (the sample's report shows
-- it unchanged as "Limit" on bank and liability accounts), so it only stays here.
ALTER TABLE account ADD COLUMN src_limit_cents INTEGER;
ALTER TABLE account ADD COLUMN notes TEXT;  -- ACCT.mComment, as stored
CREATE INDEX ix_account_institution ON account (institution_id);

PRAGMA user_version = 6;
