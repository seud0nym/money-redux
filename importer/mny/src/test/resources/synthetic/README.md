# Synthetic Money samples

`.mny` files made by hand in Microsoft Money with made-up data, for end-to-end import tests. This is the only place a
Money file may be committed (CI fails on one anywhere else). Every file here must be listed below.

Rules:
- Made-up data only: invented names, payees, amounts and account numbers. Never a copy of real books, even edited.
- Include obvious canary text where you can (a payee `CANARY_PAYEE`, a memo `CANARY_MEMO`), so the canary test can
  prove the importer never logs it.
- Say what each file exercises, and its known values (balances, numbers), so tests can assert them.

## Money Files

| File | Contents | Known values |
|---|---|---|
| sample.mny | Fairly complete collection of budget accounts, and investments, with hand generated transactions (all made up). Covers bank, cash, credit card (paid in full and not), asset, liability, seven loans (annual, quarterly, four-monthly, monthly, twice-monthly, fortnightly and weekly payments), a mortgage with redraw, investment accounts with linked cash accounts, and 15 scheduled bills of every frequency | Current balances of all accounts, the value and holdings of the four investment accounts, and the scheduled bills: see the associated .csv files. `SyntheticSampleTest` asserts them |
| passworded.mny | Copy of sample.mny but password protected, made before the payment numbers below were typed | Password: money-redux. `SyntheticSampleTest` extracts it with `MONEY_PASSWORD` and expects the same values as sample.mny |
| sample-categories.mny | Copy of sample.mny made before the payment numbers below were typed, with two categories changed and one deleted | The category settings below. `SyntheticSampleTest` asserts them, and the same values as sample.mny |

## CSV files

Report files exported from **sample.mny**:

| File | Contents | 
|---|---|
| sample-account_balances.csv | Account balances and account numbers. The number of the `_MoneyRedux` marker account is not the one users are given (it was made first); `SampleAccountNumbersTest` uses it |
| sample-budget.csv | Annual budget by month |
| sample-credit_card_transactions.csv | Confected transactions, reconciled (except for most recent transactions) against imaginary statements with subsequent payments (in full) |
| sample-investments.csv | Investment accounts with associated securities (Quantity, Latest Price, Cost Basis, etc.). This file was exported *BEFORE* splitting the Telstra shares, and does *NOT* match the current sample.mny. |
| sample-investment_transactions.csv | Investment transactions that contribute to the totals in sample-investments.csv.  This file was exported *BEFORE* splitting the Telstra shares, and does *NOT* match the current sample.mny. |
| sample-investments (post-Telstra split).csv | Investment accounts with associated securities (Quantity, Latest Price, Cost Basis, etc.) |
| sample-investment_transactions (post-Telstra split).csv | Investment transactions that contribute to the totals in sample-investments.csv |
| sample-scheduled_bills.csv | Scheduled bills |

### Details where Reports unavailable

#### Classifications

Money allows 2 classifications. Both have been populated:

- Test Classification 
  - Top Level
      - Sub Level
- Other
  - Class
  - Not a subclass

Two transactions in `Credit Card PIF AB` have had classifications applied:
  - 11/11/2026 Uniqlo Chadstone
    - Test Classification: Sub Level
    - Other: Not a subclass
  - 04/12/2026 Grill'd Chapel St
    - Test Classification: Top Level
    - Other: Class

#### Payment numbers

Typed in Money, all shown there as below. Money numbers the loan payments itself, from 1 in each loan.

- `Bank`: `VOID` (the voided transaction) and `123456`
- `Cheque with Overdraft`: `1` to `6`
- `Credit Card Loyalty`: `X523417`
- `Savings`: `2A6`

#### Category settings

In sample-categories.mny, as Money's category pages show them ("Mark as" and "Include on Tax Reports"):

| Category | Mark as | On tax reports |
|---|---|---|
| Food : Dining Out | Discretionary | no |
| Food : Groceries | Necessary | no |
| Charitable Donations | Discretionary | yes |
| Dining : Coffee | Necessary | no |
| Pet Care | Necessary (was Discretionary) | yes (was no) |

`Bills : Newspaper`, which nothing used, was deleted in Money. In sample.mny it is still there, and `Pet Care` has its
old settings.

#### Payees 

- Payee `Employer`:
  - All contact details completed:
    - Address: 4222 Clinton Way
    - City: Bradybunchville
    - State: VIC
    - Postcode: 3999
    - Phone: 03 9999 4222
    - Account Number: 123456789
    - Abbreviation HUH
    - Comment: This is an employer
    - Website: https://employer.example.com
  - Payee Name Variations (Aliases)
    - Boss
    - Manager
    - The Boss

#### Financial Institutions

- `Big Bank` contact information completed:
  - Address: Level 780 1313 Mockingbird Lane Someplace, Somewhere, 666
  - Phone: 03 9555 5555
  - Email: unhelpful@bigbank.example.com
  - Website: https://bigbank.example.com
  - Notes: This is a big bank
- `Other Bank` contact information completed:
  - Address: 001 Cemetery Lane Addamsville, Other, 1313
  - Phone: 13131313
  - Email: help@otherbank.example.com
  - Website: https://otherbank.example.com
  - Notes: This is the other bank

## End-to-end test

`SyntheticSampleTest` (in `importer/mny/src/test/java`) runs `extract` on **sample.mny**, **passworded.mny** and
**sample-categories.mny** and checks, against the CSV reports above: cash balance of every non-investment account
(including the investment cash accounts), the value of each investment account, every holding's quantity, the 15
scheduled bills (next due date, frequency, interval, amount), and that every loan account has loan terms. The expected
values are written into the test; change them only when the sample is re-exported, and update the CSV files at the same
time.
