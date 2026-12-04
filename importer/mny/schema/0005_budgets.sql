-- 0005_budgets.sql  --  applied after 0004
--
-- Money's budget (BGT, BGT_BKT, BGT_ITM) and savings goals (SAV_GOAL). Verified on synthetic samples
-- (2026-12-04): Essential and Advanced set-ups, custom monthly amounts, weekly and yearly lines, subcategory lines and
-- savings goals, against Money's budget screens. Amounts are signed as Money stores them: income positive, spending
-- negative. Money's budget screens also show lines made from scheduled bills (see schedule); those are not budget items.

-- One row per BGT row. mode: BGT.fSimple 1 = Money's Essential budget, 0 = Advanced. Money keeps one live budget; other
-- BGT rows are left over from switching between Essential and Advanced. is_live: BGT.bf has bit 2 set, the live budget
-- on all three files seen (Essential sample bf 2, Advanced sample bf 6 beside a leftover bf 1, the real file
-- bf 14, Essential, beside leftovers 12, 12 and 1). v_chk_budget_live checks there is exactly one.
CREATE TABLE budget (
  id              INTEGER PRIMARY KEY,                 -- BGT.hbgt
  mode            TEXT NOT NULL CHECK (mode IN ('essential', 'advanced')),
  is_live         INTEGER NOT NULL DEFAULT 0 CHECK (is_live IN (0, 1)),
  frequency       TEXT CHECK (frequency IN ('once', 'daily', 'weekly', 'semi_monthly', 'monthly', 'yearly')),
  interval_count  INTEGER CHECK (interval_count IS NULL OR interval_count >= 1),
  starts_on       TEXT CHECK (starts_on IS NULL OR starts_on GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]'),
  ends_on         TEXT CHECK (ends_on IS NULL OR ends_on GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]'),
  src_flags       INTEGER,                             -- BGT.bf (meaning unverified)
  src_steps       INTEGER,                             -- BGT.grfBgtStep: setup steps done (unverified)
  src_frq         INTEGER,
  src_frq_inst    REAL
) STRICT;

-- Money's budget groups ("buckets"): income, spending groups, debt, transfers.
CREATE TABLE budget_group (
  id         INTEGER PRIMARY KEY,                      -- BGT_BKT.hbgtbkt
  budget_id  INTEGER NOT NULL REFERENCES budget (id) ON DELETE CASCADE,
  kind       TEXT NOT NULL CHECK (kind IN ('income', 'expense', 'debt', 'transfer_in', 'transfer_out', 'other')),
  name       TEXT NOT NULL,
  src_type   INTEGER                                   -- BGT_BKT.bbt: 0 income, 1 expense, 4 debt, 5/6 transfers in/out
) STRICT;

-- A budget line: an amount per period for a category (or, with no category, a named line such as income).
CREATE TABLE budget_item (
  id              INTEGER PRIMARY KEY,                 -- BGT_ITM.hbgtitm
  budget_id       INTEGER NOT NULL REFERENCES budget (id) ON DELETE CASCADE,
  group_id        INTEGER REFERENCES budget_group (id) ON DELETE SET NULL,
  category_id     INTEGER REFERENCES category (id) ON DELETE SET NULL,
  name            TEXT,
  amount_cents    INTEGER,                             -- BGT_ITM.amtPerFrq: per period of frequency x interval_count;
                                                       --   ignored by Money when is_custom = 1
  is_custom       INTEGER NOT NULL DEFAULT 0 CHECK (is_custom IN (0, 1)),  -- BGT_ITM.bif bit 16: amounts by month
  monthly_cents   INTEGER,                             -- Money's monthly figure, half-up: custom = sum of months / 12;
                                                       --   for every n periods: daily x 365.25 / n / 12; weekly
                                                       --   x 365.25 / (7 n) / 12; semi-monthly x 2; monthly / n;
                                                       --   yearly / (12 n). NULL when unknown (e.g. once)
  frequency       TEXT CHECK (frequency IN ('once', 'daily', 'weekly', 'semi_monthly', 'monthly', 'yearly')),
  interval_count  INTEGER CHECK (interval_count IS NULL OR interval_count >= 1),
  starts_on       TEXT CHECK (starts_on IS NULL OR starts_on GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]'),
  alert_cents     INTEGER,                             -- BGT_ITM.amtAlert
  linked_item_id  INTEGER,                             -- BGT_ITM.hbgtitmLink (no FK: may point at an unstaged row)
  src_type        INTEGER,                             -- BGT_ITM.bif: bit 8 subcategory line, bit 16 custom
  src_flags       INTEGER,                             -- BGT_ITM.grfFlags (unverified)
  src_frq         INTEGER,
  src_frq_inst    REAL
) STRICT;

-- BGT_ITM.amt1..amt12, the amounts of a custom item by calendar month (1 = January, verified: a budget starting in
-- December still stores January in amt1). One row per month that is set.
CREATE TABLE budget_item_month (
  item_id       INTEGER NOT NULL REFERENCES budget_item (id) ON DELETE CASCADE,
  month         INTEGER NOT NULL CHECK (month BETWEEN 1 AND 12),
  amount_cents  INTEGER NOT NULL,
  PRIMARY KEY (item_id, month)
) STRICT;

CREATE TABLE savings_goal (
  id            INTEGER PRIMARY KEY,                   -- SAV_GOAL.hsavgoal
  budget_id     INTEGER REFERENCES budget (id) ON DELETE SET NULL,
  name          TEXT,
  target_on     TEXT CHECK (target_on IS NULL OR target_on GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]'),
  amount_cents  INTEGER
) STRICT;

CREATE UNIQUE INDEX budget_one_live ON budget (is_live) WHERE is_live = 1;

-- Budgets exist but none is live (BGT.bf bit 2): the live-budget rule does not hold for this file.
CREATE VIEW v_chk_budget_live AS
SELECT COUNT(*) AS budgets
FROM budget
HAVING COUNT(*) > 0 AND SUM(is_live) != 1;

PRAGMA user_version = 5;
