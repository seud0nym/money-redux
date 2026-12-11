-- 0010_holding_values.sql  --  applied after 0009
--
-- Each holding's value, worked out exactly by the extractor (issue 237). 0001's v_holding_value multiplied the scaled
-- quantity and price in floating point, which can be a cent out: 179.811243 units at 95.920893 is exactly
-- 1724765.4999999999 cents, so 1724765, but the float product gave 1724766. Its comment ("the multiplication is done
-- in floating point") is superseded by this file. The extractor now multiplies in Java with exact arithmetic and
-- stores the result here; the views only read and sum integers.

-- The date of the price the holding is valued at: its security's latest price (security_price, from either source).
-- NULL when the security has no price.
ALTER TABLE holding ADD COLUMN price_as_of TEXT CHECK (price_as_of IS NULL OR date(price_as_of) IS price_as_of);
-- quantity_e6 x the price at price_as_of, in cents: exact, rounded half away from zero to the cent. NULL when the
-- security has no price, or when the value does not fit in 64-bit cents (then price_as_of is still set). Either way
-- the holding has no usable value, and v_account_value counts it in `unpriced` and gives the account no value.
ALTER TABLE holding ADD COLUMN value_cents INTEGER
  CHECK (value_cents IS NULL OR (value_cents >= 0 AND price_as_of IS NOT NULL));

-- Same columns as before. v_account_value (0003) is unchanged and now sums these stored integers. Beyond 64-bit cents
-- its SUM stops with an integer overflow error and its cash-plus-holdings `+` turns into a float, so the extractor's
-- checks add up in Java instead.
DROP VIEW v_holding_value;
CREATE VIEW v_holding_value AS
SELECT h.account_id, h.security_id, h.quantity_e6, h.price_as_of, p.price_micros, h.value_cents
FROM holding h
LEFT JOIN security_price p ON p.security_id = h.security_id AND p.as_of = h.price_as_of;

-- Integrity check: a holding is valued at its security's latest price (none when the security has no price).
CREATE VIEW v_chk_holding_value AS
SELECT h.account_id, h.security_id
FROM holding h
WHERE h.price_as_of IS NOT (SELECT MAX(as_of) FROM security_price WHERE security_id = h.security_id);

PRAGMA user_version = 10;
