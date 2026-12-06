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
| sample.mny | Fairly complete collection of budget accounts, and investments, with hand generated transactions (all made up) | See associated .csv files |
| passworded.mny | Copy of sample.mny but password protected | Password: money-redux |

## CSV files

Report files exported from **sample.mny**:

| File | Contents | 
|---|---|
| sample-account_balances.csv | Account balances and account numbers |
| sample-budget.csv | Annual budget by month |
| sample-credit_card_transactions.csv | Confected transactions, reconciled (except for most recent transactions) against imaginary statements with subsequent payments (in full) |
| sample-investments.csv | Investment accounts with associated securities (Quantity, Latest Price, Cost Basis, etc.) |
| sample-investment_transactions.csv | Investment transactions that contribute to the totals in sample-investments.csv |
| sample-scheduled_bills.csv | Scheduled bills |
