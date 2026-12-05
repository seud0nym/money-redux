-- 0002_classifications_loyalty.sql  --  applied after 0001_staging.sql
--
-- Adds what Money holds beyond Actual's needs, so staging stays a complete, target-neutral export
-- (project decision, 2026-12-01): classifications, transfers whose other side is a split line, and
-- loyalty programs. Same conventions as 0001: Money handles as ids, integer cents, x1e6 quantities,
-- ISO dates, raw codes in src_* columns.

-- ---------------------------------------------------------------------------
-- Classifications: Money's extra tags on a transaction, alongside its category.
-- ---------------------------------------------------------------------------
CREATE TABLE classification (
  id      INTEGER PRIMARY KEY,                                    -- Money CT.hct
  name    TEXT NOT NULL,                                          -- CT.szFull
  src_fld INTEGER                                                 -- raw CT.fldTrn (-1 = not in use)
) STRICT;

CREATE TABLE classification_value (
  id                INTEGER PRIMARY KEY,                          -- Money CAT.hcat of the value row
  classification_id INTEGER REFERENCES classification (id) ON DELETE SET NULL,  -- from CAT.hct, when present
  name              TEXT NOT NULL COLLATE NOCASE
) STRICT;

CREATE TABLE txn_classification (
  txn_id   INTEGER NOT NULL REFERENCES txn (id) ON DELETE CASCADE,
  slot     INTEGER NOT NULL CHECK (slot IN (1, 2)),               -- 1 = TRN.lHcls1, 2 = TRN.lHcls2
  value_id INTEGER NOT NULL REFERENCES classification_value (id) ON DELETE CASCADE,
  PRIMARY KEY (txn_id, slot)
) STRICT, WITHOUT ROWID;
CREATE INDEX ix_txn_classification_value ON txn_classification (value_id);

-- Money also classifies individual split lines (each split line is its own TRN row there).
CREATE TABLE txn_split_classification (
  txn_id   INTEGER NOT NULL,
  split_no INTEGER NOT NULL,
  slot     INTEGER NOT NULL CHECK (slot IN (1, 2)),
  value_id INTEGER NOT NULL REFERENCES classification_value (id) ON DELETE CASCADE,
  PRIMARY KEY (txn_id, split_no, slot),
  FOREIGN KEY (txn_id, split_no) REFERENCES txn_split (txn_id, split_no) ON DELETE CASCADE
) STRICT, WITHOUT ROWID;
CREATE INDEX ix_txn_split_classification_value ON txn_split_classification (value_id);

-- ---------------------------------------------------------------------------
-- A transfer whose other side is one split line of a split transaction. The txn row is an ordinary
-- transaction (transfer_txn_id stays NULL); this table records the link to the split line.
-- ---------------------------------------------------------------------------
CREATE TABLE split_transfer (
  txn_id          INTEGER NOT NULL,                               -- the split transaction (parent)
  split_no        INTEGER NOT NULL,
  transfer_txn_id INTEGER NOT NULL UNIQUE REFERENCES txn (id) ON DELETE CASCADE,
  PRIMARY KEY (txn_id, split_no),
  FOREIGN KEY (txn_id, split_no) REFERENCES txn_split (txn_id, split_no) ON DELETE CASCADE
) STRICT, WITHOUT ROWID;

-- ---------------------------------------------------------------------------
-- Loyalty programs (PGM) and their award entries (AWD).
-- ---------------------------------------------------------------------------
CREATE TABLE loyalty_program (
  id                INTEGER PRIMARY KEY,                          -- Money hpgm
  name              TEXT NOT NULL,
  is_closed         INTEGER NOT NULL DEFAULT 0 CHECK (is_closed IN (0, 1)),
  memo              TEXT,
  url               TEXT,
  src_type          INTEGER,                                      -- raw pgmt
  src_unit          INTEGER,                                      -- raw unitt
  src_period_expire REAL                                          -- raw dPeriodExpire
) STRICT;

CREATE TABLE loyalty_award (
  id             INTEGER PRIMARY KEY,                             -- Money hawd
  program_id     INTEGER NOT NULL REFERENCES loyalty_program (id) ON DELETE CASCADE,
  account_id     INTEGER REFERENCES account (id) ON DELETE SET NULL,
  awarded_on     TEXT NOT NULL CHECK (date(awarded_on) IS awarded_on),
  units_e6       INTEGER NOT NULL,                                -- dUnits x 1,000,000
  memo           TEXT,
  expires_on     TEXT CHECK (expires_on IS NULL OR date(expires_on) IS expires_on),
  expire_entered INTEGER NOT NULL DEFAULT 0 CHECK (expire_entered IN (0, 1)),
  src_type       INTEGER                                          -- raw awdt
) STRICT;
CREATE INDEX ix_loyalty_award_program ON loyalty_award (program_id, awarded_on);

-- ---------------------------------------------------------------------------
-- Integrity check: each split transfer joins two different accounts with opposite amounts, and the
-- transaction side is not also an ordinary transfer.
-- ---------------------------------------------------------------------------
CREATE VIEW v_chk_split_transfers AS
SELECT st.txn_id, st.split_no, st.transfer_txn_id
FROM split_transfer st
JOIN txn p       ON p.id = st.txn_id
JOIN txn_split s ON s.txn_id = st.txn_id AND s.split_no = st.split_no
JOIN txn o       ON o.id = st.transfer_txn_id
WHERE o.account_id = p.account_id
   OR o.amount_cents != -s.amount_cents
   OR o.transfer_txn_id IS NOT NULL;

PRAGMA user_version = 2;
