-- 0012_category_grouping.sql  --  applied after 0011
--
-- Money's two category headings, INCOME and EXPENSE, marked (issue 452). Money keeps every category under one of them;
-- they say no more than category.kind does. Found by structure, not by name (names differ by language), on the
-- synthetic sample, with the same pattern on the real file (see docs/money-notes.md):
--   * a CAT row of Money's category dimension with no parent and lType -1. Every other category has a parent and an
--     lType of 0 to 3; the other top-level rows with lType -1 are classification values.

-- 1: one of Money's headings. Transactions, budgets and loans can still name it, as they can in Money.
ALTER TABLE category ADD COLUMN is_grouping INTEGER NOT NULL DEFAULT 0
  CHECK (is_grouping = 0 OR (is_grouping = 1 AND parent_id IS NULL));

PRAGMA user_version = 12;
