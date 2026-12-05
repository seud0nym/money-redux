-- 0003_investments.sql  --  applied after 0002
--
-- Investment transactions (Money TRN rows with grftt bit 4: buy, sell, dividend, add/remove shares, ...).
-- Their amount is not cash in their own account: in Money, when cash moves, it is a separate transaction (typically
-- in a cash or bank account) linked to the investment row. So these rows live here, outside the cash register `txn`,
-- and do not count in v_account_balance. Seen to hold for investment accounts without cash (2026-12-01); for an
-- investment account that holds cash it is (unverified), and the balance check will flag it if wrong.
-- Securities, prices, lots and holdings (step 5) are filled from SEC, SP, LOT and this history.

CREATE TABLE investment_txn (
  id                     INTEGER PRIMARY KEY,                     -- Money htrn
  account_id             INTEGER NOT NULL REFERENCES account (id) ON DELETE RESTRICT,
  posted_on              TEXT NOT NULL CHECK (date(posted_on) IS posted_on),
  src_security_id        INTEGER,                                 -- raw TRN.hsec (security rows arrive in step 5)
  src_act                INTEGER,                                 -- raw TRN.act (activity code)
  amount_cents           INTEGER NOT NULL,                        -- raw TRN.amt, exact; not cash in this account
  payee_id               INTEGER REFERENCES payee (id) ON DELETE SET NULL,
  memo                   TEXT,
  transfer_txn_id        INTEGER REFERENCES txn (id) ON DELETE SET NULL,            -- linked cash-side transaction
  transfer_investment_id INTEGER REFERENCES investment_txn (id) ON DELETE SET NULL, -- linked investment row
  is_void                INTEGER NOT NULL DEFAULT 0 CHECK (is_void IN (0, 1)),
  src_flags              INTEGER NOT NULL DEFAULT 0,              -- raw grftt
  -- From TRN_INV, when Money has a detail row for this transaction (buys, sells, share adds/removes, ...):
  quantity_e6            INTEGER,                                 -- TRN_INV.qty x 1,000,000, as stored (unsigned)
  price_micros           INTEGER,                                 -- TRN_INV.dPrice x 1,000,000
  commission_cents       INTEGER,                                 -- TRN_INV.amtCmn
  interest_cents         INTEGER,                                 -- TRN_INV.amtInt
  src_lot_type           INTEGER                                  -- raw TRN_INV.lott
  CHECK (transfer_investment_id IS NULL OR transfer_investment_id != id)
) STRICT;
CREATE INDEX ix_investment_txn_account ON investment_txn (account_id, posted_on, id);
CREATE INDEX ix_investment_txn_security ON investment_txn (src_security_id);

-- Securities (0001 `security`) gain Money's raw type code and hidden flag.
ALTER TABLE security ADD COLUMN src_type INTEGER;                 -- raw SEC.sct
ALTER TABLE security ADD COLUMN is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1));  -- SEC.fHidden

-- Tax lots (LOT). Open lots have no close transaction.
CREATE TABLE investment_lot (
  id               INTEGER PRIMARY KEY,                           -- Money hlot
  account_id       INTEGER NOT NULL REFERENCES account (id) ON DELETE CASCADE,
  security_id      INTEGER NOT NULL REFERENCES security (id) ON DELETE RESTRICT,
  quantity_e6      INTEGER NOT NULL,
  opened_on        TEXT CHECK (opened_on IS NULL OR date(opened_on) IS opened_on),
  closed_on        TEXT CHECK (closed_on IS NULL OR date(closed_on) IS closed_on),
  src_open_htrn    INTEGER,                                       -- raw LOT.htrnOpen
  src_close_htrn   INTEGER,                                       -- raw LOT.htrnClose (NULL while open)
  src_open_lot_id  INTEGER,                                       -- raw LOT.hlotOpen
  src_type         INTEGER                                        -- raw LOT.lott
) STRICT;
CREATE INDEX ix_investment_lot_holding ON investment_lot (account_id, security_id);

-- Value per account, as Money displays it: own cash (v_account_balance), plus holdings at their latest price, plus,
-- for an investment account, the cash of its linked cash account (account.related_account_id, either direction, to
-- a non-investment account). Verified on the real file (2026-12-01): all 8 investment accounts match Money exactly.
-- The linked cash account still shows its own balance as an account in its own right. value_cents is NULL when any
-- holding in the account has no price.
CREATE VIEW v_account_value AS
SELECT b.account_id,
       b.balance_cents AS cash_cents,
       hv.holdings_cents,
       hv.unpriced,
       rc.related_cash_cents,
       CASE WHEN COALESCE(hv.unpriced, 0) > 0 THEN NULL
            ELSE b.balance_cents + COALESCE(hv.holdings_cents, 0) + COALESCE(rc.related_cash_cents, 0)
       END AS value_cents
FROM v_account_balance b
LEFT JOIN (SELECT account_id, SUM(value_cents) AS holdings_cents,
                  SUM(CASE WHEN value_cents IS NULL THEN 1 ELSE 0 END) AS unpriced
           FROM v_holding_value GROUP BY account_id) hv ON hv.account_id = b.account_id
LEFT JOIN (SELECT i.id AS account_id, SUM(rb.balance_cents) AS related_cash_cents
           FROM account i
           JOIN account r ON (r.id = i.related_account_id OR r.related_account_id = i.id) AND r.kind != 'investment'
           JOIN v_account_balance rb ON rb.account_id = r.id
           WHERE i.kind = 'investment'
           GROUP BY i.id) rc ON rc.account_id = b.account_id;

PRAGMA user_version = 3;
