-- investment-facts.sql: counts only, for issues 67 and 95 (section 6).
--
-- Checks, on a staging database, the investment facts that the app schema (V2) relies on. Every query returns
-- counts grouped by Money's raw codes (activity, lot type): no amounts, dates, names, memos or ids. Safe to paste back.
--
-- Run from the repo root, read-only:
--   sqlite3 -readonly <staging.sqlite> < importer/mny/scripts/investment-facts.sql
--
-- Money's activity codes (src_act) are in importer/mny/docs/money-notes.md. A security handle below 0 is how Money
-- writes "no security", so it is counted with the nulls.

.headers on
.mode column

-- 1. Sign of amount_cents per activity. V2 stores total_cents >= 0 (the import keeps the absolute value and stops on
--    a sign that contradicts its activity), so this shows which sign each activity has on the real file.
SELECT '1 amount sign' AS chk, src_act,
       count(*) AS n_rows,
       coalesce(sum(amount_cents < 0), 0) AS n_neg,
       coalesce(sum(amount_cents = 0), 0) AS n_zero,
       coalesce(sum(amount_cents > 0), 0) AS n_pos,
       coalesce(sum(is_void), 0) AS n_void
FROM investment_txn GROUP BY src_act ORDER BY src_act;

-- 2. Rows with no security, per activity. V2 requires a security except for activities 3, 4, 6, 7, 24, 25 and 26.
--    n_dangling: a security handle with no security row (V2's foreign key would refuse it).
SELECT '2 security' AS chk, src_act,
       count(*) AS n_rows,
       coalesce(sum(src_security_id IS NULL), 0) AS n_null,
       coalesce(sum(src_security_id < 0), 0) AS n_negative,
       coalesce(sum(src_security_id >= 0
           AND NOT EXISTS (SELECT 1 FROM security s WHERE s.id = src_security_id)), 0) AS n_dangling,
       CASE WHEN src_act IN (3, 4, 6, 7, 24, 25, 26) THEN 'allowed' ELSE 'required' END AS v2_rule
FROM investment_txn GROUP BY src_act ORDER BY src_act;

-- 3a. Transfer activities (32 to 35) and their pairing. V2 allows an unpaired transfer and checks only linked pairs.
SELECT '3a transfer' AS chk, i.src_act,
       count(*) AS n_rows,
       coalesce(sum(i.transfer_investment_id IS NULL), 0) AS n_unlinked,
       coalesce(sum(i.transfer_investment_id IS NOT NULL AND p.id IS NULL), 0) AS n_partner_missing,
       coalesce(sum(i.transfer_txn_id IS NOT NULL), 0) AS n_with_cash_txn
FROM investment_txn i
LEFT JOIN investment_txn p ON p.id = i.transfer_investment_id
WHERE i.src_act BETWEEN 32 AND 35
GROUP BY i.src_act ORDER BY i.src_act;

-- 3b. Linked rows, any activity, checked as V2's v_chk_investment_transfers does. All zero means V2's check passes.
--     n_not_transfer_act: a linked row whose own activity is not 32 to 35.
SELECT '3b pairs' AS chk,
       count(*) AS n_linked,
       coalesce(sum(i.src_act NOT BETWEEN 32 AND 35 OR i.src_act IS NULL), 0) AS n_not_transfer_act,
       coalesce(sum(p.transfer_investment_id IS NOT i.id), 0) AS n_not_paired,
       coalesce(sum(p.transfer_investment_id IS i.id AND i.account_id = p.account_id), 0) AS n_same_account,
       coalesce(sum(p.transfer_investment_id IS i.id AND i.account_id != p.account_id
           AND ((i.src_act = 32 AND p.src_act = 33) OR (i.src_act = 33 AND p.src_act = 32)
             OR (i.src_act = 34 AND p.src_act = 35) OR (i.src_act = 35 AND p.src_act = 34)) IS NOT TRUE), 0)
         AS n_wrong_activity,
       coalesce(sum(p.transfer_investment_id IS i.id AND i.src_security_id IS NOT p.src_security_id), 0)
         AS n_security_differs,
       coalesce(sum(p.transfer_investment_id IS i.id AND i.quantity_e6 IS NOT p.quantity_e6), 0)
         AS n_quantity_differs
FROM investment_txn i
JOIN investment_txn p ON p.id = i.transfer_investment_id;

-- 4. Lot type (TRN_INV.lott) per activity, the first step to mapping V2's lot_method. Null: no TRN_INV row or no lott.
SELECT '4 lot type' AS chk, src_lot_type, src_act, count(*) AS n_rows
FROM investment_txn GROUP BY src_lot_type, src_act ORDER BY src_lot_type, src_act;

-- 4b. Lot type on the LOT table, for comparison.
SELECT '4b lot src_type' AS chk, src_type, count(*) AS n_lots
FROM investment_lot GROUP BY src_type ORDER BY src_type;

-- 5. The other V2 column checks on this table: quantity, price and commission are never negative.
SELECT '5 negatives' AS chk,
       coalesce(sum(quantity_e6 < 0), 0) AS n_neg_quantity,
       coalesce(sum(price_micros < 0), 0) AS n_neg_price,
       coalesce(sum(commission_cents < 0), 0) AS n_neg_commission,
       coalesce(sum(src_act IS NULL), 0) AS n_null_act,
       coalesce(sum(src_act NOT IN (1, 2, 3, 4, 6, 7, 8, 9, 10, 12, 13, 21, 22, 24, 25, 26, 27, 28, 29,
                                    32, 33, 34, 35)), 0) AS n_unknown_act
FROM investment_txn;

-- 6. Holdings (an account and a security) by whether Money's open lots account for the quantity. The app takes the cost
--    from the lots of n_held_lots_match, and works out the average cost of the others (docs/schema-design.md, D23).
--    n_held_no_lots: no lot at all. n_held_lots_differ: lots that add up to another quantity.
--    n_sold_no_lots: nothing held now, sold in the past, and no lot to take the gain from.
--    Stock splits are not staged yet, so a security that has split can be counted as differing.
WITH moved AS (
  SELECT account_id, src_security_id AS security_id,
         sum(CASE WHEN src_act IN (1, 9, 10, 12, 22, 27, 28, 29, 32, 35) THEN coalesce(quantity_e6, 0)
                  WHEN src_act IN (2, 13, 21, 33, 34) THEN -coalesce(quantity_e6, 0) ELSE 0 END) AS net,
         sum(src_act = 2) AS sales
  FROM investment_txn WHERE is_void = 0 AND src_security_id >= 0
  GROUP BY account_id, src_security_id
), lots AS (
  SELECT account_id, security_id,
         sum(CASE WHEN closed_on IS NULL AND src_close_htrn IS NULL THEN quantity_e6 ELSE 0 END) AS still_open
  FROM investment_lot WHERE quantity_e6 > 0
  GROUP BY account_id, security_id
)
SELECT '6 holdings and lots' AS chk,
       count(*) AS n_ever_held,
       coalesce(sum(net != 0), 0) AS n_held,
       coalesce(sum(net != 0 AND still_open IS net), 0) AS n_held_lots_match,
       coalesce(sum(net != 0 AND still_open IS NULL), 0) AS n_held_no_lots,
       coalesce(sum(net != 0 AND still_open IS NOT NULL AND still_open != net), 0) AS n_held_lots_differ,
       coalesce(sum(net = 0 AND sales > 0 AND still_open IS NULL), 0) AS n_sold_no_lots
FROM moved LEFT JOIN lots USING (account_id, security_id);
