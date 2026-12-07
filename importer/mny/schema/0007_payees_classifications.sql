-- 0007_payees_classifications.sql  --  applied after 0006
--
-- Payee name variations, classification slots and classification sub-values. Found by structure on the synthetic
-- sample (2026-12-07; see docs/money-notes.md), all verified against what the sample's README says was entered:
--   * Money keeps a payee's other names ("name variations") as their own PAY rows: hidden (PAY.fHidden), with
--     PAY.hpayParent naming the payee they belong to. Other rows have a null hpayParent.
--   * CT row ctid 0 is Money's category dimension (every category's CAT.hct names it). ctid 1 and 2 are the two
--     classifications: the values used in TRN.lHcls1 belong to the CT row with ctid 1, those in lHcls2 to ctid 2.
--     CT.fldTrn is not the slot (it is -1 on both classifications).
--   * A classification value can have sub-values: CAT rows of the same classification, linked by hcatParent.

ALTER TABLE payee ADD COLUMN parent_id INTEGER REFERENCES payee (id) ON DELETE SET NULL
  CHECK (parent_id IS NULL OR parent_id != id);                     -- PAY.hpayParent; one that names no payee is dropped
ALTER TABLE payee ADD COLUMN is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1));  -- PAY.fHidden
CREATE INDEX ix_payee_parent ON payee (parent_id);

-- The slot (1 = TRN.lHcls1, 2 = TRN.lHcls2) is CT.ctid. NULL for Money's category dimension (ctid 0) and any other
-- CT row that is not a classification slot.
ALTER TABLE classification ADD COLUMN slot INTEGER CHECK (slot IS NULL OR slot IN (1, 2));
CREATE UNIQUE INDEX uq_classification_slot ON classification (slot) WHERE slot IS NOT NULL;
ALTER TABLE classification ADD COLUMN src_ctid INTEGER;             -- raw CT.ctid

-- A sub-value's parent value (CAT.hcatParent), in the same classification; one that is not is dropped and counted.
ALTER TABLE classification_value ADD COLUMN parent_id INTEGER REFERENCES classification_value (id) ON DELETE SET NULL
  CHECK (parent_id IS NULL OR parent_id != id);
CREATE INDEX ix_classification_value_parent ON classification_value (parent_id);

-- Integrity check: a value whose classification is known is used only in that classification's slot (a value whose
-- classification is unknown may be used in either), and a sub-value is in its parent's classification.
CREATE VIEW v_chk_classification_slots AS
SELECT 'txn' AS level, tc.txn_id, NULL AS split_no, tc.slot, tc.value_id
FROM txn_classification tc
JOIN classification_value v ON v.id = tc.value_id
JOIN classification c ON c.id = v.classification_id
WHERE c.slot IS NOT tc.slot
UNION ALL
SELECT 'split' AS level, sc.txn_id, sc.split_no, sc.slot, sc.value_id
FROM txn_split_classification sc
JOIN classification_value v ON v.id = sc.value_id
JOIN classification c ON c.id = v.classification_id
WHERE c.slot IS NOT sc.slot
UNION ALL
SELECT 'parent' AS level, NULL, NULL, NULL, v.id
FROM classification_value v
JOIN classification_value p ON p.id = v.parent_id
WHERE p.classification_id IS NOT v.classification_id;

PRAGMA user_version = 7;
