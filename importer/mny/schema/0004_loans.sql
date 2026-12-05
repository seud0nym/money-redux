-- 0004_loans.sql  --  applied after 0003
--
-- Loan terms and price provenance. Verified on synthetic sample file (2026-12-02).

-- Loan terms from ACCT (account kind 'loan'). Money splits a loan payment into principal and interest when it is due:
-- interest = balance before the payment x annual rate / 100 x a fraction of a year, rounded half-up to cents: n / 12 for
-- every n months, n for every n years, 1 / 24 twice a month, 7n / 365 for every n weeks (matched every payment of eight
-- sample loans to the cent; see docs/money-notes.md). The extractor applies that rule to the next due payment of a loan
-- schedule (schedule_split); a loader can apply it to later payments from these terms.
CREATE TABLE loan (
  account_id            INTEGER PRIMARY KEY REFERENCES account (id) ON DELETE CASCADE,
  annual_rate_e6        INTEGER CHECK (annual_rate_e6 IS NULL OR annual_rate_e6 >= 0),  -- percent x 1,000,000 (ACCT.rateUser, else rateCalc)
  payment_cents         INTEGER CHECK (payment_cents IS NULL OR payment_cents >= 0),    -- ACCT.amtPayment, unsigned
  balloon_cents         INTEGER CHECK (balloon_cents IS NULL OR balloon_cents >= 0),    -- ACCT.amtBalloon, unsigned
  payment_count         INTEGER CHECK (payment_count IS NULL OR payment_count >= 0),    -- ACCT.iPmtMax: payments in the term
  interest_category_id  INTEGER REFERENCES category (id) ON DELETE SET NULL             -- ACCT.hcatInterest
) STRICT;

-- Where a price came from: Money's price list (SP), or, for a security with no price-list entry, its latest
-- transaction price, which is what Money shows as the last price and values the holding at.
ALTER TABLE security_price ADD COLUMN source TEXT NOT NULL DEFAULT 'list' CHECK (source IN ('list', 'transaction'));

PRAGMA user_version = 4;
