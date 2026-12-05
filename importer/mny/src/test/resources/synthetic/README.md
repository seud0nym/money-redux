# Synthetic Money samples

`.mny` files made by hand in Microsoft Money with made-up data, for end-to-end import tests. This is the only place a
Money file may be committed (CI fails on one anywhere else). Every file here must be listed below.

Rules:
- Made-up data only: invented names, payees, amounts and account numbers. Never a copy of real books, even edited.
- Include obvious canary text where you can (a payee `CANARY_PAYEE`, a memo `CANARY_MEMO`), so the canary test can
  prove the importer never logs it.
- Say what each file exercises, and its known values (balances, numbers), so tests can assert them.

| File | Contents | Known values |
|---|---|---|
| (none yet) | | |
