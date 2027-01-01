-- 0017_category_flags.sql  --  applied after 0016
--
-- What Money keeps about a category besides its place and name (issue 5): whether it is tax-related, whether it is
-- hidden, and whether an expense is necessary or discretionary (see docs/money-notes.md).

-- CAT.fTax and CAT.fHidden. Transactions can still name a hidden category.
ALTER TABLE category ADD COLUMN is_tax_related INTEGER NOT NULL DEFAULT 0 CHECK (is_tax_related IN (0, 1));
ALTER TABLE category ADD COLUMN is_hidden INTEGER NOT NULL DEFAULT 0 CHECK (is_hidden IN (0, 1));

-- CAT.lType 0 and 1. NULL for income, and for an expense category Money gives no type (lType -1).
ALTER TABLE category ADD COLUMN expense_type TEXT
  CHECK (expense_type IS NULL OR (expense_type IN ('necessary', 'discretionary') AND kind = 'expense'));
ALTER TABLE category ADD COLUMN src_ltype INTEGER;                  -- raw CAT.lType

PRAGMA user_version = 17;
