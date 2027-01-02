# App schema design

Status: **confirmed 2026-12-05.** Migrations follow this document. Any later departure updates this document in the
same PR as the migration.

Sources: `CLAUDE.md`, `docs/architecture.md`, `importer/mny/docs/staging-schema.md` and `schema/*.sql` (staging
version 5), `importer/mny/docs/money-notes.md`, and the original MoneyRedux schema (`MoneyRedux.DB/Resources/Schema`).
Worked only from schemas, docs and synthetic examples.

Contents: 1 conventions · 2 diagrams · 3 tables · 4 decisions (D11–D13, D18: security) · 5 MoneyRedux review · 6 staging mapping · 7 seed
data · 8 later features · 9 open questions.

## 1. Conventions

| Topic | Rule |
|---|---|
| Engine | SQLite 3.46+ (the base of SQLCipher 4.6.1, so the file can later be encrypted: D12), every table `STRICT`, WAL mode, `PRAGMA foreign_keys = ON` on every connection. Tables, views, triggers and checks use only built-in SQLite functions: no loadable extensions, no driver-registered functions (so no SQL `REGEXP`; alias regexes run in Java) |
| Primary key | `id INTEGER PRIMARY KEY AUTOINCREMENT`, so ids are never reused after a delete. Never a Money id (decision D10) |
| Global id | `uid TEXT NOT NULL UNIQUE`, a UUIDv7 made by the app, on every user-data table. Sync, export and undo refer to rows by `uid` |
| Row times | `created_at_ms`, `updated_at_ms`: `INTEGER` Unix epoch milliseconds, UTC. Set by triggers (D7) |
| Money | `INTEGER` minor units of the row's currency, suffix `_cents` (for JPY, `_cents` holds yen) |
| Quantities | `INTEGER` units x 10^8, suffix `_e8` (staging uses `_e6`; D14). Loyalty points stay `units_e6` |
| Prices | `INTEGER` price x 10^10, suffix `_e10` (staging uses `_micros`; D14) |
| Arithmetic | No SQL expression multiplies two scaled values (quantity x price, amount x rate). SQLite turns an overflowing integer product into a floating-point value without an error (checked: `typeof(100000000000*100000000)` is `real`). Such products are computed in Java with exact arithmetic (`Math.multiplyHigh` or `BigInteger`) and rounded half-up. Sums in SQL are safe: `sum()` raises an error on overflow |
| Rates | interest: percent x 1,000,000, `annual_rate_e6` (6.5% = 6,500,000). Exchange: `rate_e12` (D9) |
| Sign | From the owning account's point of view: positive into the account, negative out. Budgets: income positive, spending negative (as Money) |
| Dates | `TEXT` `YYYY-MM-DD`, `CHECK (date(x) IS x)`. No times on financial dates |
| Flags | `INTEGER` 0/1, `is_*`, with `CHECK (x IN (0, 1))` |
| Enums | `TEXT` with a `CHECK (x IN (...))`. Labels are i18n keys in the web app, never stored text. SQLite cannot alter a `CHECK`, so a new value means a table rebuild: values known to be coming are listed now |
| Names | `COLLATE NOCASE` on names users search or must keep unique |
| Import refs | `mny_id INTEGER UNIQUE` (nullable) on tables imported from Money: the Money handle (`hacct`, `htrn`...). Never used as a key or join in app code |
| Deletes | Hard delete, recorded in `deleted_row` by trigger. "Hidden" and "closed" are states, not deletes (D7). Anything history refers to (payee, category, classification value, security, account) is `RESTRICT`: hide it (close it, for an account: D19), or merge it into another first |
| `ON DELETE` | `RESTRICT` where history would be lost, `CASCADE` only for children owned by the deleted row (a transaction's splits), `SET NULL` for references that are not history (a default category) |

"Std" in a table below means the four standard columns: `id`, `uid`, `created_at_ms`, `updated_at_ms`. Link
tables without their own `id` carry `updated_at_ms` only and sync with their parent row.

How V1 (`V1__core.sql`, issue #22) implements these:

- `uid` has a `CHECK` that it is a lowercase UUIDv7 string. `created_at_ms` and `updated_at_ms` are `NOT NULL DEFAULT 0`;
  an `AFTER INSERT` trigger sets both to the statement's time when either was left at 0 (an insert that supplies both,
  as sync or a restore will, keeps them), and an `AFTER UPDATE` trigger moves `updated_at_ms` to `max(now, old + 1)`
  unless the `UPDATE` set it itself. The trigger's own update does not fire it again.
- Indexes beyond those listed below, on foreign keys whose parent can be deleted or is looked up:
  `exchange_rate (to_code)`, `account (account_group_id)`, `(institution_id)`, `(currency_code)`,
  `txn (import_run_id)`, `statement (adjustment_txn_id)`, `classification_value (parent_id)`; the classification
  link tables' value index is `(value_id, classification_id)`, matching their composite key.
- `deleted_row.row_key` is the `uid`; for `currency` the code; for `user_setting` `["<user uid>"]`; for the
  classification link tables `["<txn or split uid>","<classification uid>"]`. A link row deleted by `CASCADE` with its
  parent leaves no tombstone of its own: the parent's covers it (its `uid` is already gone when the child's trigger runs).
  `INSERT OR REPLACE` is never used on these tables: its implicit delete does not fire the delete trigger.
- A foreign key may not name a table a later migration makes: SQLite refuses every write to the child table until it
  exists. So `account.loyalty_program_id`, `txn.schedule_id`, `txn.schedule_occurrence_on` and
  `txn_split.investment_txn_id` are added by V2 and V3 with `ALTER TABLE ADD COLUMN`, each with its `REFERENCES` and
  column `CHECK` (for `investment_txn_id`: null unless `category_id` and `transfer_split_id` are; for
  `schedule_id`: set ⇒ `schedule_occurrence_on` set, one way only, so `ON DELETE SET NULL` still works) and a unique
  index where the table below says `UNIQUE`.

How V2 (`V2__investments_loans.sql`, issue #23) implements sections 3.2 (`loan`, `loan_rate`) and 3.5:

- `txn_split.investment_txn_id` is `ON DELETE NO ACTION`, not `RESTRICT` as in 3.4: `RESTRICT` is checked inside the
  cascade, so it refused to delete an investment transaction whose cash leg is one of its own splits even though the
  same `DELETE` removes that split (tested on SQLite 3.53). `NO ACTION` is checked at the end of the statement, so a
  cash leg left behind in another transaction still stops the delete. Its unique index is partial (`WHERE
  investment_txn_id IS NOT NULL`).
- Triggers keep `loan` on loan accounts: a `loan` row needs an account of kind `loan`, and an account with a `loan`
  row cannot change kind.
- The key columns of `loan`, `loan_rate`, `security_price` and `investment_txn` cannot be updated: their sync key is
  made of them, and an update would leave no tombstone for the old key. A change is a delete and an insert.
- `investment_txn.security_id` may be null only for `dividend`, `interest`, `other_income`, `other_expense` and the
  three `cap_gain_*` activities (`CHECK`); every activity that changes the holding or its cost names the security.
- A `transfer_*` activity with no `transfer_txn_id` is allowed (shares moved to or from an account outside the book;
  staging allows it). `v_chk_investment_transfers` checks only rows that name a partner.
- `v_split_effective` is recreated with two more columns, `investment_txn_id` and `is_investment_cash`, so reports
  can tell a cash leg from an uncategorised line (D3).
- Check views: `v_chk_investment_txns` (an `investment` txn without its detail, `missing_detail`, or a detail on
  another kind, `not_investment`), `v_chk_investment_cash` (a cash leg on an activity without cash, `unexpected`, or
  with the wrong sign, `sign`; zero is allowed), `v_chk_investment_transfers` (`not_paired`, `same_account`,
  `activity`, `security`, `quantity`) and `v_chk_lots` (`over_disposed`). `v_chk_investment_cash` repeats the cash
  direction of the activity table in 3.5, which must agree with the enum in code.
- `deleted_row.row_key`: the `uid`; for `loan` `["<account uid>"]`; for `loan_rate` `["<account uid>","<effective_on>"]`,
  written only while the loan row exists (deleting a loan leaves its account, so the condition is needed for the
  parent's tombstone to cover its rates); for `security_price` `["<security uid>","<as_of>"]`; for `investment_txn`
  `["<txn uid>"]`.
- Indexes beyond those listed below: `loan (interest_category_id)`, `security (currency_code)`,
  `security_split (security_id, effective_on)`, `investment_txn (category_id)`, `investment_lot (security_id)`,
  `(open_txn_id)`.
- `v_holding` and `v_holding_price` are not in V2: they come with the holdings work.

How V3 (`V3__schedules_budgets_loyalty.sql`, issue #24) implements sections 3.6 to 3.8:

- `account.loyalty_program_id`, `txn.schedule_occurrence_on` and `txn.schedule_id` are added with `ALTER TABLE ADD
  COLUMN`, as section 1 says. `txn.schedule_id` has `CHECK (schedule_id IS NULL OR schedule_occurrence_on IS NOT
  NULL)`; its index `(schedule_id, schedule_occurrence_on)` is not unique (both sides of an entered transfer may name
  the occurrence).
- `schedule`: `estimate_count` (`>= 1`) is set exactly when `amount_method = 'average'`; `month_day_2` only for
  `semi_monthly`; `interval_count` defaults to 1, `occurrences_done` to 0 (`>= 0`), `auto_enter` to 0, `is_active`
  to 1; `max_occurrences >= 1`. No order is enforced between `start_on`, `next_due_on` and `end_on` (staging enforces
  none, and Money lets users move the next date).
- `schedule_exception`: a `skip` has neither `moved_to_on` nor `amount_cents`; a `change` has at least one.
- `budget_line`: one `CHECK` that a line which is not custom has `amount_cents`, `frequency` and `interval_count`.
- `loyalty_program.expiry_months >= 1` (null: no expiry).
- The key columns of `schedule_exception` and `budget_line_month` cannot be updated (as V2's sync keys): a change is
  a delete and an insert. Both are `WITHOUT ROWID`, so `UPDATE OF` the key covers every way to change it.
- Check views: `v_chk_schedule_totals` (a schedule's lines do not sum to its amount; a schedule with no lines is
  not checked, as in staging) and `v_chk_schedule_transfers` (`same_account`: a transfer line to the schedule's own
  account).
- `deleted_row.row_key`: the `uid`; for `schedule_exception` `["<schedule uid>","<occurrence_on>"]`; for
  `budget_line_month` `["<line uid>",<month>]` (the month as a JSON number).
- Indexes beyond those listed below: `account (loyalty_program_id)`, `schedule (account_id)`, `(payee_id)`,
  `schedule_split (category_id)`, `(transfer_account_id)`, `budget_line (group_id)`, `(category_id)`,
  `savings_goal (account_id)`, `loyalty_program_payee (payee_id)`, `loyalty_award (account_id)`, `(txn_id)`.
- The `budget_group.csv` seed (section 7) is not in V3: migrations hold no data, and the seed loader comes with book
  creation (issue #56).

How V7 (`V7__account_kind_default.sql`, issue #55) implements `account_kind_default` (section 3.2, D16):

- The kind is the key and the sync key: `deleted_row.row_key` `["<kind>"]`, and a trigger refuses to update it. A row
  deleted by `CASCADE` with its group leaves no tombstone (the delete trigger checks the group still exists).
- Index `account_kind_default (account_group_id)`, for the cascade.

How V10 (`V10__investment_cash_forecast.sql`, issue #455) applies the default of `account.include_in_forecast`
(section 3.2) to a book made before it:

- It adds no table or column. It sets the flag to 0, once, on every bank or cash account linked to an investment account.
  The default had always been 1, so nothing says which of those a user had chosen: at most a choice to put one back is lost.
- It moves those rows' `updated_at_ms` by one, not to the time of the migration: the version changes, but a re-import
  does not take the rows for ones edited in the app (D15). Sync (D7) would not see this change by its time either, and
  need not: each copy of a book gets it by running the migration.

How V11 (`V11__user_forecast_account.sql`, issue #351) implements `user_forecast_account` (section 3.1):

- A link table, for D16's reasons against a list or JSON in a column of `user_setting`: the accounts are real
  references, so one that is deleted leaves the choice by itself.
- No row means the default set, so an emptied choice is the default set, not a forecast of nothing.
- The two ids are the key and the sync key: `deleted_row.row_key` `["<user uid>","<account uid>"]`, and a trigger refuses
  to update them. A row deleted by `CASCADE` with its user or account leaves no tombstone.
- The row is not a use of the account: a re-import deletes an account gone from Money that only a choice names (D15).
- Index `user_forecast_account (account_id)`, for the cascade.

How V12 (`V12__reconciliation.sql`, issue #530) implements what D22 adds to `statement` (section 3.4):

- `minimum_payment_cents`, `payment_due_on`, `fee_txn_id` and `interest_txn_id` are added with `ALTER TABLE ADD COLUMN`,
  each with its column `CHECK`. The account's kind is in another table, so triggers keep the first two to credit cards:
  an insert or update that sets either on another account's statement is refused, and a card that becomes another kind
  (only a re-import changes a kind) has both cleared on its statements, as `account`'s own card columns are (D15).
- `statement_one_open` is dropped (D22). Nothing in the schema stops two unfinished statements in one account; the server
  refuses to start one while another is unfinished.
- `statement_cleared_before` has the two ids as its key and sync key: `deleted_row.row_key`
  `["<statement uid>","<txn uid>"]`, and a trigger refuses to update them. A row deleted by `CASCADE` with its statement
  or transaction leaves no tombstone. It is not a use of the transaction: one gone from Money goes in a re-import, and
  its row with it (D15).
- Indexes: unique `statement (fee_txn_id)` and unique `(interest_txn_id)`, so no two statements share either;
  `statement_cleared_before (txn_id)`, for the cascade.
- `v_chk_statement_links` is recreated with three more problems: `fee_account`, `interest_account` and
  `cleared_before_account` (the transaction is in another account than the statement).

Enums used in several tables:

| Enum | Values |
|---|---|
| `frequency` | `once`, `daily`, `weekly`, `semi_monthly`, `monthly`, `yearly` (with `interval_count`: fortnightly = `weekly` 2, quarterly = `monthly` 3) |
| `cleared_state` | `uncleared`, `cleared`, `reconciled` |
| `category_kind` | `income`, `expense` |
| `expense_type` | `necessary`, `discretionary` (Money's `CAT.lType` 0 and 1) |

How V13 (`V13__user_home_panel.sql`, issue #391) implements `user_home_panel` (section 3.1):

- A row per panel rather than JSON in a column of `user_setting`, for D16's reasons: the database checks each value.
- The panel id belongs to the web page, so it has no table and no foreign key, only a pattern. The server keeps one it
  does not know; the page ignores it, and shows a panel with no row.
- `user_id` and `panel` are the key and the sync key: `deleted_row.row_key` `["<user uid>","<panel>"]`, and a trigger
  refuses to update them. A row deleted by `CASCADE` with its user leaves no tombstone.
- No foreign key to anything imported, so a re-import leaves it alone.

How V14 (`V14__schedule_auto_enter_days.sql`, issue #605) implements `schedule.auto_enter_days` (section 3.6):

- 0 is the due date itself, and 31 the most, Money's own limit. One `CHECK` holds that, and 0 unless `auto_enter` is 1.
- A bill that pays a card's statement balance (D20) is not entered before the statement has closed, however early it
  asks to be: until then what it pays is not known.
- Bills already in the book get 0, the date they were entered on until then. A re-import gives them Money's number.

How V15 (`V15__keep_full_account_numbers.sql`) implements `book.keep_full_account_numbers` (section 3.1, D11): 0, in
every book until its user turns it on, or 1. No `CHECK` ties it to `account.account_number_secret`, which is in another
table: turning it off clears that column in the same transaction.

How V16 (`V16__book_mny_file_identity.sql`) implements `book.mny_file_identity` (section 3.1, D15): null in every book until its next
Money import, which records it. The `CHECK` is the one of `mny_identity`.

## 2. Diagrams

### 2.1 Whole schema (relationships only)

```mermaid
erDiagram
  book ||--|| currency : "base currency"
  app_user ||--|| user_setting : has
  app_user ||--o{ user_forecast_account : "forecasts"
  app_user ||--o{ user_home_panel : "arranges"
  account ||--o{ user_forecast_account : "picked in"
  currency ||--o{ exchange_rate : "from / to"
  account_group ||--o{ account : groups
  account_group ||--o{ account_kind_default : "default for"
  institution ||--o{ account : "held at"
  currency ||--o{ account : "denominated in"
  account ||--o| account : "related cash account"
  account ||--o| loan : "loan terms"
  loan ||--o{ loan_rate : "rate history"
  loyalty_program ||--o{ account : "earns into"
  account ||--o{ txn : holds
  account ||--o{ statement : reconciles
  statement ||--o{ txn : "cleared by"
  statement ||--o{ statement_cleared_before : notes
  txn ||--o{ statement_cleared_before : "was cleared before"
  payee ||--o{ payee_alias : "matched by"
  payee ||--o{ txn : paid
  txn ||--|{ txn_split : "split into"
  txn_split ||--o| txn_split : "transfer pair"
  category ||--o{ category : "parent of"
  category ||--o{ txn_split : categorises
  classification ||--o{ classification_value : "has values"
  classification_value ||--o{ txn_classification : tags
  classification_value ||--o{ split_classification : tags
  txn ||--o{ txn_classification : tagged
  txn_split ||--o{ split_classification : tagged
  txn ||--o| investment_txn : "investment detail"
  investment_txn ||--o| txn_split : "cash leg"
  investment_txn ||--o| investment_txn : "transfer pair"
  security ||--o{ investment_txn : traded
  security ||--o{ security_price : priced
  security ||--o{ security_split : "stock splits"
  security ||--o{ investment_lot : "lots"
  investment_lot ||--o{ lot_disposal : "closed by"
  schedule ||--|{ schedule_split : "split into"
  schedule ||--o{ schedule_exception : exceptions
  schedule ||--o{ txn : entered
  budget_group ||--o{ budget_line : contains
  budget_line ||--o{ budget_line_month : "custom months"
  category ||--o{ budget_line : budgeted
  account ||--o{ savings_goal : "saved in"
  loyalty_program ||--o{ loyalty_program_payee : "earn rates"
  loyalty_program ||--o{ loyalty_award : awards
  payee ||--o{ loyalty_program_payee : earns
  import_run ||--o{ txn : imported
```

### 2.2 Ledger (accounts, transactions, splits, transfers, reconciliation)

```mermaid
erDiagram
  account {
    int id PK
    text uid
    text name
    text kind
    text currency_code FK
    int related_account_id FK
    int is_value_only
  }
  txn {
    int id PK
    int account_id FK
    text posted_on
    text kind
    int payee_id FK
    int amount_cents
    text cleared_state
    int statement_id FK
    int is_void
    int schedule_id FK
  }
  txn_split {
    int id PK
    int txn_id FK
    int line_no
    int amount_cents
    int category_id FK
    int transfer_split_id FK
    int investment_txn_id FK
  }
  statement {
    int id PK
    int account_id FK
    text statement_on
    int closing_balance_cents
    text status
    int fee_txn_id FK
    int interest_txn_id FK
    int adjustment_txn_id FK
  }
  statement_cleared_before {
    int statement_id PK
    int txn_id PK
  }
  category {
    int id PK
    int parent_id FK
    text kind
    int depth
  }
  account ||--o{ txn : holds
  txn ||--|{ txn_split : "split into"
  txn_split ||--o| txn_split : "transfer pair"
  category ||--o{ txn_split : categorises
  account ||--o{ statement : reconciles
  statement ||--o{ txn : "cleared by"
  statement ||--o{ statement_cleared_before : notes
  txn ||--o{ statement_cleared_before : "was cleared before"
```

### 2.3 Investments

```mermaid
erDiagram
  txn {
    int id PK
    int account_id FK
    text kind
    int amount_cents
  }
  investment_txn {
    int txn_id PK
    int security_id FK
    text activity
    int quantity_e8
    int price_e10
    int total_cents
    int transfer_txn_id FK
  }
  txn_split {
    int id PK
    int txn_id FK
    int investment_txn_id FK
  }
  security {
    int id PK
    text name
    text kind
    text currency_code FK
  }
  security_price {
    int security_id PK
    text as_of PK
    int price_e10
  }
  investment_lot {
    int id PK
    int account_id FK
    int security_id FK
    int open_txn_id FK
    int quantity_e8
  }
  lot_disposal {
    int id PK
    int lot_id FK
    int close_txn_id FK
    int quantity_e8
  }
  txn ||--o| investment_txn : "investment detail"
  investment_txn ||--o| txn_split : "cash leg (often in the linked cash account)"
  security ||--o{ investment_txn : traded
  security ||--o{ security_price : priced
  investment_lot ||--o{ lot_disposal : "closed by"
```

### 2.4 Schedules, loans and budget

```mermaid
erDiagram
  schedule {
    int id PK
    int account_id FK
    int amount_cents
    text amount_method
    text frequency
    int interval_count
    text next_due_on
  }
  schedule_split {
    int id PK
    int schedule_id FK
    int category_id FK
    int transfer_account_id FK
    text loan_part
  }
  loan {
    int account_id PK
    int payment_cents
    int payment_count
    text interest_rule
  }
  loan_rate {
    int account_id PK
    text effective_on PK
    int annual_rate_e6
  }
  budget_group {
    int id PK
    text kind
  }
  budget_line {
    int id PK
    int group_id FK
    int category_id FK
    int amount_cents
    text frequency
  }
  savings_goal {
    int id PK
    int target_cents
    text target_on
  }
  schedule ||--|{ schedule_split : "split into"
  schedule_split }o--o| loan : "principal to"
  loan ||--o{ loan_rate : "rate history"
  budget_group ||--o{ budget_line : contains
```

## 3. Tables

### 3.1 Book, users and settings

#### `book`

One row: settings of this set of books.

| Column | Type | Null | Notes |
|---|---|---|---|
| `id` | INTEGER PK | no | `CHECK (id = 1)` |
| `uid` | TEXT | no | the book's identity across devices |
| `name` | TEXT | no | |
| `base_currency_code` | TEXT FK `currency` RESTRICT | no | reports and net worth convert to this |
| `budget_start_month` | INTEGER | no | 1–12, default 1 |
| `keep_full_account_numbers` | INTEGER | no | V15: 1 when the user has chosen to keep whole account numbers (D11); 0 by default |
| `mny_identity` | TEXT | yes | the Money file the book was imported from (D15): staging's `meta.source_identity`, a SHA-256 in lowercase hex of the file's MSISAM salt, never its name; set by each import, null until one has recorded it. Sensitive: the hash does not hide the salt, so never logged or returned (docs/privacy-and-logging.md) |
| `mny_file_identity` | TEXT | yes | V16: Money's own id for that file (D15): staging's `meta.source_file_id`, a SHA-256 in lowercase hex; null before the first import with staging 18, and for a file that has none. Never logged or returned |
| `created_at_ms`, `updated_at_ms` | INTEGER | no | |

#### `app_user`

People who use this book. Credentials and OIDC configuration are not stored here (open question 4).
Standalone mode has one row. Made on first use, not with the book (D17): the server ensures the
`local` user whenever it opens the book, and in server mode each other user when they sign in. Removing an account
leaves its row and settings, so the same name added again finds them.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `subject` | TEXT UNIQUE | no | `local` in standalone; in server mode the local account's name in lower case, or `OIDC:` and the provider's `sub` exactly as sent (#438) |
| `display_name` | TEXT | no | |

#### `user_setting`

Made with its user, from the locale's defaults (D17); existing settings are never overwritten.

| Column | Type | Null | Notes |
|---|---|---|---|
| `user_id` | INTEGER PK, FK `app_user` CASCADE | no | |
| `locale` | TEXT | no | BCP 47, e.g. `en-AU` |
| `fy_start_month`, `fy_start_day` | INTEGER | no | financial-year start, e.g. 7 and 1; the day must exist in that month of a non-leap year |
| `first_day_of_week` | INTEGER | no | 1 = Monday … 7 = Sunday (ISO) |
| `updated_at_ms` | INTEGER | no | |

#### `user_forecast_account`

The accounts a user picked for the forecast (V11). A user with no row has the default set: every open account with
`include_in_forecast`. A closed account keeps its row; the API still lists it, and the forecast leaves it out until it is
reopened, so a choice whose accounts have all closed is not taken for the default set. The next pick
replaces the whole choice as the user saw it, so it drops the rows of closed accounts too.

| Column | Type | Null | Notes |
|---|---|---|---|
| `user_id` | INTEGER FK `app_user` CASCADE | no | |
| `account_id` | INTEGER FK `account` CASCADE | no | |
| `updated_at_ms` | INTEGER | no | |

PK `(user_id, account_id)`, `WITHOUT ROWID`. Index `(account_id)`.

#### `user_home_panel`

The Home page's panels as a user arranged them (V13). A user with no row has every panel open, in the page's own order.
An arrangement replaces the whole of the last one.

| Column | Type | Null | Notes |
|---|---|---|---|
| `user_id` | INTEGER FK `app_user` CASCADE | no | |
| `panel` | TEXT | no | the page's id for the panel: 1–40 of `a`–`z`, `0`–`9` and `-`, starting with a letter |
| `sort_order` | INTEGER | no | from 0, down the narrow window |
| `is_collapsed`, `is_hidden` | INTEGER | no | 0 or 1 |
| `updated_at_ms` | INTEGER | no | |

PK `(user_id, panel)`, `WITHOUT ROWID`.

#### `currency`

Reference data, seeded (section 7). Display names and symbols come from `Intl`, so are not stored.

| Column | Type | Null | Notes |
|---|---|---|---|
| `code` | TEXT NOT NULL PK | no | ISO 4217, `CHECK (length(code) = 3)` (explicit `NOT NULL`: SQLite allows NULL in a non-integer key otherwise) |
| `minor_units` | INTEGER | no | 0–4; what `_cents` means for this currency |
| `is_historic` | INTEGER | no | e.g. DEM; usable on old rows, hidden in pickers |
| `is_enabled` | INTEGER | no | shown in the user's pickers |
| `updated_at_ms` | INTEGER | no | |

Natural key: ISO codes are stable and identical on every device, so no `uid`.

#### `exchange_rate`

Dated rates. A conversion on date D uses the latest rate with `as_of <= D`.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `from_code`, `to_code` | TEXT FK `currency` RESTRICT | no | `CHECK (from_code != to_code)` |
| `as_of` | TEXT date | no | |
| `rate_e12` | INTEGER | no | units of `to` per 1 unit of `from`, x 10^12, `> 0` |
| `source` | TEXT enum | no | `manual`, `import`, `download` |

Unique `(from_code, to_code, as_of)`. Index on the same columns serves the lookup.

#### `import_run`

One row per import (Money, later QIF/OFX). Lets the user see and undo what an import added.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `source` | TEXT enum | no | `mny`, `qif`, `ofx`, `csv`, `download` (all listed now; only `mny` used in v1) |
| `source_version` | TEXT | yes | e.g. staging `schema_version` and `extractor_version` |
| `started_at_ms`, `finished_at_ms` | INTEGER | no / yes | |
| `status` | TEXT enum | no | `running`, `done`, `failed`; `done` and `failed` need `finished_at_ms` |
| `counts_json` | TEXT | yes | per-entity counts and counted exclusions; never data values |
| `source_saved_at_ms` | INTEGER | yes | when the source file was last saved (Money: the file's modification time, D15b); null before V5 and for sources that give none; `>= 0` |
| `source_extracted_at_ms` | INTEGER | yes | when the source was extracted (Money: staging's `meta.extracted_at`); null as above; `>= 0` |

#### `deleted_row`

Tombstones for sync and export. Written by an `AFTER DELETE` trigger on every user-data table.

| Column | Type | Null | Notes |
|---|---|---|---|
| `table_name` | TEXT | no | |
| `row_key` | TEXT | no | the row's `uid`; for a link table without one, its key as a JSON array of the parent `uid`s and values, e.g. `["<txn uid>","<classification uid>"]` |
| `deleted_at_ms` | INTEGER | no | |

PK `(table_name, row_key)`, `WITHOUT ROWID`.

### 3.2 Accounts

#### `account_group`

User-editable grouping for the account list, seeded per locale (Bank accounts, Credit cards…).

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `name` | TEXT UNIQUE NOCASE | no | |
| `sort_order` | INTEGER | no | |

#### `account_kind_default`

The account group each account kind defaults to (D16, issue #55; V7). Seeded from the `kinds` column of
`seed/<locale>/account_group.csv` when the book is made. A Money import, a re-import and new accounts made in the app
file an account under its kind's default; a kind with no row has no default.

| Column | Type | Null | Notes |
|---|---|---|---|
| `kind` | TEXT enum, PK | no | the `account.kind` values. One default per kind. Cannot be updated: it is the sync key (`deleted_row.row_key` `["<kind>"]`); a change is a delete and an insert |
| `account_group_id` | FK `account_group` CASCADE | no | deleting a group deletes its defaults (a row with no group would be a second way to say "no default"); renaming one keeps them |
| `updated_at_ms` | INTEGER | no | set by triggers, as for a link table (section 1) |

Index `(account_group_id)`. A row deleted by `CASCADE` with its group leaves no tombstone of its own: the group's
covers it.

#### `institution`

Financial institutions ("held at").

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `name` | TEXT UNIQUE NOCASE | no | |
| `website`, `phone`, `contact_name`, `notes` | TEXT | yes | |
| `mny_id` | INTEGER UNIQUE | yes | Money `FI` handle (staging `institution.id`) |

Download settings (OFX URL, FID) are added with that feature.

#### `account`

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `name` | TEXT UNIQUE NOCASE | no | |
| `kind` | TEXT enum | no | `bank`, `credit_card`, `cash`, `asset`, `liability`, `loan`, `investment`. Fixed: behaviour depends on it |
| `account_group_id` | FK `account_group` SET NULL | yes | null: shown under a heading for its kind (an i18n key). A new account, imported or made in the app, takes its kind's `account_kind_default` group, or null when the kind has none |
| `institution_id` | FK `institution` SET NULL | yes | |
| `currency_code` | FK `currency` RESTRICT | no | fixed on an account from Money, or once a transaction, a statement or a schedule refers to the account (D21) |
| `opened_on` | TEXT date | no | |
| `closed_on` | TEXT date | yes | `>= opened_on`; closed accounts keep history and drop out of pickers |
| `related_account_id` | FK `account` SET NULL | yes | an investment account's linked cash account. `CHECK (related_account_id != id)` |
| `is_value_only` | INTEGER | no | value kept by valuation adjustments (D5), for asset and investment accounts |
| `is_favourite` | INTEGER | no | |
| `include_in_forecast` | INTEGER | no | no column default: the data layer sets it from the kind (1 for bank, cash, credit card), except that a bank or cash account linked to an investment account (whichever names the other) holds its cash and starts at 0 (V10). Linking one to an investment account in the app sets it to 0 when the link is made. After that it is the user's |
| `sort_order` | INTEGER | no | |
| `account_number_last4` | TEXT | yes | last four characters as the institution shows them (from Money: the last four letters and digits); for display and download matching (D11). `CHECK (length(account_number_last4) <= 4)` |
| `account_number_secret` | BLOB | yes | the full number, only if the user opts in, as a versioned envelope (D11). Never indexed, never logged, never in a query predicate |
| `credit_limit_cents` | INTEGER | yes | credit card, `>= 0` |
| `minimum_payment_cents` | INTEGER | yes | credit card, `>= 0` |
| `payment_due_day` | INTEGER | yes | 1–31 or -1 (last day) |
| `statement_day` | INTEGER | yes | credit card (V9): the day its statement closes, 1–31 (a shorter month closes on its last day) or -1 (last day) |
| `payment_rule` | TEXT enum | yes | credit card (V9, D20): what a bill that pays the card pays. Null: the amount on the bill; `statement_balance`; `minimum` (reserved, refused by the API until it is built). Unless it is `statement_balance`, the first payment after a finished statement pays the statement's minimum (D20) |
| `annual_rate_e6` | INTEGER | yes | informational rate for bank or card accounts; may be negative. Loans use `loan_rate` |
| `loyalty_program_id` | FK `loyalty_program` SET NULL | yes | the program this card earns into |
| `notes` | TEXT | yes | |
| `mny_id` | INTEGER UNIQUE | yes | `hacct` |

`CHECK`: `credit_limit_cents`, `minimum_payment_cents`, `payment_due_day`, `statement_day` and `payment_rule` are null unless `kind = 'credit_card'`; `payment_rule` needs a `statement_day`; `annual_rate_e6` is null for `loan` and `investment`; `is_value_only` is 0 unless `kind` is `asset` or `investment`.
Last statement date is not stored: it is the latest `statement.statement_on` (D6). Balance is derived (section
3.4 views). Indexes: `(kind)`, `(related_account_id)`.

#### `loan`

Terms of a `loan` account. The payment schedule (the schedule whose principal line transfers to this account) owns
frequency and next date.

| Column | Type | Null | Notes |
|---|---|---|---|
| `account_id` | INTEGER PK, FK `account` CASCADE | no | `kind = 'loan'` (trigger) |
| `original_principal_cents` | INTEGER | yes | `>= 0` |
| `payment_cents` | INTEGER | yes | regular payment, unsigned |
| `payment_count` | INTEGER | yes | payments in the term |
| `balloon_cents` | INTEGER | yes | unsigned |
| `interest_rule` | TEXT enum | no | `monthly_rate`: interest_cents = balance_cents x annual_rate_e6 / (100 x 1,000,000 x 12). `daily_365`: interest_cents = balance_cents x annual_rate_e6 x days / (100 x 1,000,000 x 365), days = 7 per week of the payment interval. Both rounded half-up to cents, computed in Java (section 1, Arithmetic). `manual`: user enters the split. Rules from money-notes |
| `interest_category_id` | FK `category` SET NULL | yes | |
| `updated_at_ms` | INTEGER | no | |

#### `loan_rate`

| Column | Type | Null | Notes |
|---|---|---|---|
| `account_id` | FK `loan` CASCADE | no | |
| `effective_on` | TEXT date | no | |
| `annual_rate_e6` | INTEGER | no | `>= 0` |
| `updated_at_ms` | INTEGER | no | |

PK `(account_id, effective_on)`, `WITHOUT ROWID`. The rate for a payment is the latest with
`effective_on <= due date`.

### 3.3 Payees, categories, classifications

#### `payee`

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `name` | TEXT NOCASE | no | display name. Not unique: Money allows duplicates |
| `is_hidden` | INTEGER | no | |
| `default_category_id` | FK `category` SET NULL | yes | used to pre-fill new transactions |
| `notes` | TEXT | yes | |
| `mny_id` | INTEGER UNIQUE | yes | `hpay` |

Index: `(name)`.

#### `payee_alias`

Other names a payee goes by, for matching downloaded and imported text. The display name always matches exactly
and needs no alias row.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `payee_id` | FK `payee` CASCADE | no | |
| `match_type` | TEXT enum | no | `exact`, `starts_with`, `contains`, `ends_with`, `regex` |
| `pattern` | TEXT NOCASE | no | |
| `priority` | INTEGER | no | lower wins; ties broken by longer pattern |

Unique `(match_type, pattern)`. Index: `(payee_id)`.

#### `category`

Up to three levels. Income or expense is a column, not a top-level row (D4).

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `parent_id` | FK `category` RESTRICT | yes | null: top level |
| `depth` | INTEGER | no | 0, 1 or 2; trigger: parent's depth + 1 |
| `kind` | TEXT `category_kind` | no | trigger: same as parent |
| `name` | TEXT NOCASE | no | leaf name only |
| `expense_type` | TEXT enum | yes | `necessary`, `discretionary`; expense only |
| `is_tax_related` | INTEGER | no | default for splits |
| `is_hidden` | INTEGER | no | kept for old transactions, hidden in pickers |
| `role` | TEXT UNIQUE | yes | system meaning, e.g. `investment_dividend`, `investment_interest`, `loan_interest`. Lets code find a category whatever its name or language |
| `sort_order` | INTEGER | yes | null: alphabetical |
| `mny_id` | INTEGER UNIQUE | yes | `hcat` |

Unique `(parent_id, name)`, with a partial unique index on `(kind, name) WHERE parent_id IS NULL`: Money keeps
income and expense under separate roots, so a top-level name may be in both. Index: `(parent_id)`. Triggers refuse a
row whose depth or kind does not follow its parent, and carry a change of depth or kind down to the descendants
(clearing `expense_type` when they become income); a move deeper is refused if a descendant would pass depth 2.
`CHECK (parent_id != id)`.

#### `classification`

A tagging dimension beside the category (Money's Classification 1 and 2). Any number.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `name` | TEXT UNIQUE NOCASE | no | |
| `sort_order` | INTEGER | no | |
| `mny_slot` | INTEGER UNIQUE | yes | 1 or 2: Money's slot, for import |
| `mny_id` | INTEGER UNIQUE | yes | `CT.hct` |

#### `classification_value`

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `classification_id` | FK `classification` RESTRICT | no | |
| `parent_id` | FK `(parent_id, classification_id)` → `classification_value (id, classification_id)` RESTRICT | yes | sub-values (open question 14), in the same classification; triggers refuse a cycle, on update and on insert |
| `name` | TEXT NOCASE | no | |
| `is_hidden` | INTEGER | no | |
| `mny_id` | INTEGER UNIQUE | yes | `hcat` of the value |

Unique `(classification_id, parent_id, name)`, plus a partial unique index on `(classification_id, name) WHERE parent_id IS NULL` (SQLite treats NULL parents as distinct); unique `(id, classification_id)` (target of the composite keys
below).

#### `txn_classification`, `split_classification`

At most one value per classification on a transaction, and on a split. A split's value overrides the transaction's
for that classification.

| Column | Type | Null | Notes |
|---|---|---|---|
| `txn_id` (or `split_id`) | FK CASCADE | no | |
| `classification_id` | INTEGER | no | |
| `value_id` | INTEGER | no | FK `(value_id, classification_id)` → `classification_value (id, classification_id)` RESTRICT, so a value cannot be used under another classification |
| `updated_at_ms` | INTEGER | no | |

PK `(txn_id, classification_id)` / `(split_id, classification_id)`, `WITHOUT ROWID`. Index: `(value_id)`.

### 3.4 Transactions

#### `txn`

The header of every register row, cash or investment, in one account.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `account_id` | FK `account` RESTRICT | no | |
| `posted_on` | TEXT date | no | |
| `kind` | TEXT enum | no | `standard`, `opening` (D8), `valuation` (D5), `investment` (D3) |
| `number` | TEXT NOCASE | yes | cheque or reference number |
| `payee_id` | FK `payee` RESTRICT | yes | deleting a payee in use means merging it into another |
| `memo` | TEXT | yes | |
| `amount_cents` | INTEGER | no | cash effect on this account, signed. 0 for an investment activity whose cash is elsewhere |
| `cleared_state` | TEXT enum | no | `uncleared`, `cleared`, `reconciled` |
| `statement_id` | FK `statement` SET NULL | yes | set ⇒ `cleared_state != 'uncleared'` |
| `is_void` | INTEGER | no | kept and shown, counts nowhere |
| `schedule_id` | FK `schedule` SET NULL | yes | entered from this schedule |
| `schedule_occurrence_on` | TEXT date | yes | the occurrence it paid; set with `schedule_id` |
| `external_id` | TEXT | yes | institution's id (OFX FITID) for later downloads; unique per account |
| `import_run_id` | FK `import_run` SET NULL | yes | |
| `mny_id` | INTEGER UNIQUE | yes | `htrn` |
| `revision` | INTEGER | no | the version an editor holds (optimistic concurrency); V6, issue #147. See below |

`revision` starts at 0 (the insert trigger's own stamp does not count). Any later update of the row's data moves it by one (the `txn_updated` trigger, which also stamps
`updated_at_ms`). A writer that changes only the transaction's lines or classifications, or the other
side of one of its transfers, moves it itself with `SET revision = revision + 1`, which stamps nothing: `updated_at_ms` means only that the row's
own data changed, which is what a re-import compares to find edits made in the app.

Indexes: `(account_id, posted_on, id, is_void, cleared_state, amount_cents)` (register, balances; the last three
columns make it covering for `v_account_balance` and the register's balance and counts, V8, issue #280),
`(payee_id)`, `(statement_id)`, `(schedule_id, schedule_occurrence_on)`, unique `(account_id, external_id) WHERE
external_id IS NOT NULL`, unique `(account_id) WHERE kind = 'opening'`.

Rules (checked by the data layer and by `v_chk_*` views):
- A non-void `txn` with `kind` `standard`, `opening` or `valuation` has at least one split, and its splits sum to
  `amount_cents`. An `investment` txn has splits only if its cash moves within the same account.
- Running balance of an account = sum of non-void `amount_cents` in `(posted_on, id)` order. The importer inserts in Money id order so same-day rows keep Money's order.

#### `txn_split`

A line of a transaction. Each line is exactly one of: a category (or uncategorised), one side of a transfer, or the
cash leg of an investment activity.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `txn_id` | FK `txn` CASCADE | no | |
| `line_no` | INTEGER | no | 0, 1, 2… display order; unique per `txn_id` |
| `amount_cents` | INTEGER | no | signed as the transaction |
| `category_id` | FK `category` RESTRICT | yes | null and no other link: uncategorised |
| `transfer_split_id` | FK `txn_split` `ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED`, UNIQUE | yes | the other side of a transfer (D1). Deleting one side alone fails at commit; both sides are deleted together, or the pointer cleared first |
| `investment_txn_id` | FK `investment_txn` NO ACTION (V2 note in section 1), UNIQUE | yes | this line is the cash for that investment activity (D3) |
| `memo` | TEXT | yes | |
| `is_tax_related` | INTEGER | yes | null: the category's flag |
| `expense_type` | TEXT enum | yes | null: the category's |

`CHECK`: at most one of `category_id`, `transfer_split_id`, `investment_txn_id` is set; `transfer_split_id != id`.
Indexes: unique `(txn_id, line_no)`, `(category_id)`.

#### `statement`

A reconciliation against one bank or card statement (D22). Balances have the ledger's sign, so what is owed on a card is
negative, however the statement prints it.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `account_id` | FK `account` CASCADE | no | |
| `statement_on` | TEXT date | no | statement ending date |
| `opening_balance_cents` | INTEGER | no | |
| `closing_balance_cents` | INTEGER | no | |
| `minimum_payment_cents` | INTEGER | yes | credit card (V12): the least the statement asks to be paid, `>= 0` |
| `payment_due_on` | TEXT date | yes | credit card (V12): when it asks to be paid |
| `status` | TEXT enum | no | `open` (unfinished), `done` |
| `finished_at_ms` | INTEGER | yes | |
| `fee_txn_id` | FK `txn` SET NULL, UNIQUE | yes | the transaction it entered for the statement's fees (V12) |
| `interest_txn_id` | FK `txn` SET NULL, UNIQUE | yes | the one it entered for the interest (V12) |
| `adjustment_txn_id` | FK `txn` SET NULL | yes | balancing adjustment, if the user accepted one |
| `notes` | TEXT | yes | |

Unique `(account_id, statement_on)`. `CHECK`: `interest_txn_id` is neither `fee_txn_id` nor `adjustment_txn_id`, and
`fee_txn_id` is not `adjustment_txn_id`. `minimum_payment_cents` and `payment_due_on` are null unless the account is a
credit card (triggers). An account can have more than one unfinished statement (D22).

The transactions ticked for a statement are those whose `txn.statement_id` names it. The three it entered itself have
links of their own, as one can be unticked and is still the statement's to delete.

#### `statement_cleared_before`

The transactions that were already `cleared`, on no statement, when a statement ticked them (V12, D22). A row is written
with that tick, once, and stays when the transaction is unticked and when the statement is finished, so discarding or
undoing the statement can put it back to `cleared`.

| Column | Type | Null | Notes |
|---|---|---|---|
| `statement_id` | FK `statement` CASCADE | no | |
| `txn_id` | FK `txn` CASCADE | no | |
| `updated_at_ms` | INTEGER | no | |

PK `(statement_id, txn_id)`, `WITHOUT ROWID`. Index: `(txn_id)`.

#### Views (derived, not tables)

| View | Gives |
|---|---|
| `v_account_balance` | balance per account (sum of non-void `amount_cents`), plus cleared and reconciled balances |
| `v_register` | rows with running balance per account |
| `v_split_effective` | each split with its category, transfer flag, effective tax flag and expense type, and its investment cash leg (`investment_txn_id`, `is_investment_cash`) |
| `v_split_classification` | each split's effective classification values (its own, else the transaction's), one row per classification |
| `v_holding` | quantity per account and security from `investment_txn` (section 3.5) |
| `v_holding_price` | each holding with its latest price; the value (quantity x price) is computed in Java, not in the view (see Arithmetic in section 1). Investment account value adds the related cash account's balance, as staging does |
| `v_chk_*` | must return no rows: split totals; transfer pairs (opposite signs, or both zero: Money keeps zero transfers; equal size when the currencies match); every `investment` txn has exactly one `investment_txn` and no other kind has one; investment cash legs (sign matches the activity); statement links; category depth and kind; lot disposals not exceeding their lot |

### 3.5 Investments

#### `security`

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `name` | TEXT NOCASE | no | |
| `symbol` | TEXT NOCASE | yes | |
| `exchange` | TEXT | yes | for later price downloads |
| `kind` | TEXT enum | no | `share`, `etf`, `managed_fund`, `term_deposit`, `bond`, `option`, `index`, `cash`, `super`, `crypto`, `other` (staging's list plus `crypto`, D14) |
| `currency_code` | FK `currency` RESTRICT | no | currency of its prices |
| `is_hidden` | INTEGER | no | |
| `is_closed` | INTEGER | no | no longer held or traded |
| `is_tax_exempt` | INTEGER | no | |
| `maturity_on` | TEXT date | yes | |
| `notes` | TEXT | yes | |
| `mny_id` | INTEGER UNIQUE | yes | `hsec` |

#### `security_price`

| Column | Type | Null | Notes |
|---|---|---|---|
| `security_id` | FK `security` CASCADE | no | |
| `as_of` | TEXT date | no | |
| `price_e10` | INTEGER | no | `>= 0` |
| `source` | TEXT enum | no | `manual`, `import`, `transaction`, `download` |
| `updated_at_ms` | INTEGER | no | |

PK `(security_id, as_of)`, `WITHOUT ROWID`.

#### `security_split`

Stock splits and consolidations (open question 10).

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `security_id` | FK `security` CASCADE | no | |
| `effective_on` | TEXT date | no | |
| `new_units`, `old_units` | INTEGER | no | `> 0`; 2-for-1 is 2 and 1 |

#### `investment_txn`

Detail of a `txn` with `kind = 'investment'`, one to one.

| Column | Type | Null | Notes |
|---|---|---|---|
| `txn_id` | INTEGER PK, FK `txn` CASCADE | no | the header: account, date, payee, memo, void, cleared state |
| `security_id` | FK `security` RESTRICT | yes | null only for `dividend`, `interest`, `other_income`, `other_expense` and `cap_gain_*` (`CHECK`) |
| `activity` | TEXT enum | no | the 23 Money activities (table below) |
| `quantity_e8` | INTEGER | yes | unsigned; the activity gives the direction |
| `price_e10` | INTEGER | yes | |
| `total_cents` | INTEGER | no | Money's amount for the activity, unsigned as stored |
| `commission_cents` | INTEGER | yes | |
| `accrued_interest_cents` | INTEGER | yes | Money's `amtInt` |
| `category_id` | FK `category` RESTRICT | yes | income or expense category for income/expense activities; null: the default `role` category for the activity |
| `transfer_txn_id` | FK `investment_txn` `ON DELETE NO ACTION DEFERRABLE INITIALLY DEFERRED`, UNIQUE | yes | the other side of a transfer between investment accounts; deleted together, as for `transfer_split_id` |
| `lot_method` | TEXT enum | yes | `fifo`, `lifo`, `specific`, `average`; null: the account's default (FIFO). Money's `lott` mapping unverified |
| `updated_at_ms` | INTEGER | no | |

Index: `(security_id)`. The cash leg is the split that points here (`txn_split.investment_txn_id`).

Activities (effect on the holding; cash leg; income category role):

| `activity` | Money `act` | Shares | Cash leg | Default category role |
|---|---|---|---|---|
| `buy` | 1 | add | out | — |
| `sell` | 2 | remove | in | — (gain computed from lots) |
| `dividend` | 3 | — | in | `investment_dividend` |
| `interest` | 4 | — | in | `investment_interest` |
| `other_income` | 6 | — | in | `investment_other_income` |
| `other_expense` | 7 | — | out | `investment_other_expense` |
| `return_of_capital` | 8 | — (lowers cost) | in | — |
| `reinvest_dividend` | 9 | add | none | `investment_dividend` |
| `reinvest_interest` | 10 | add | none | `investment_interest` |
| `add_shares` | 12 | add | none | — |
| `remove_shares` | 13 | remove | none | — |
| `short_sell` | 21 | short (lowers net) | in | — |
| `cover_short` | 22 | short (raises net) | out | — |
| `cap_gain_untaxed` | 24 | — | in | `investment_cap_gain` |
| `cap_gain_tapered` | 25 | — | in | `investment_cap_gain` |
| `cap_gain_taxed` | 26 | — | in | `investment_cap_gain` |
| `reinvest_cap_gain_untaxed` | 27 | add | none | `investment_cap_gain` |
| `reinvest_cap_gain_tapered` | 28 | add | none | `investment_cap_gain` |
| `reinvest_cap_gain_taxed` | 29 | add | none | `investment_cap_gain` |
| `transfer_in` | 32 | add | none | — |
| `transfer_out` | 33 | remove | none | — |
| `transfer_in_short` | 34 | short (lowers) | none | — |
| `transfer_out_short` | 35 | short (raises) | none | — |

The effect table lives in code (an enum), not in the database. Which figures an activity entered in the app has is in D24. Holdings are derived (`v_holding`), not stored.

#### `investment_lot`, `lot_disposal`

Tax lots. A lot opens on an add activity; disposals close all or part of it. A holding whose lots are missing or do not
match its quantity is costed from its activities instead (D23). Money's lots have a `mny_id`; the app's follow from the
activities entered in it (D24).

`investment_lot`: std; `account_id` FK `account` RESTRICT; `security_id` FK `security` RESTRICT; `open_txn_id` FK
`investment_txn` RESTRICT (null for lots Money kept without an opening transaction); `opened_on` date;
`quantity_e8` (> 0); `cost_cents` (null: from the opening transaction); `mny_id` (`hlot`). Index `(account_id,
security_id)`.

`lot_disposal`: std; `lot_id` FK `investment_lot` CASCADE; `close_txn_id` FK `investment_txn` RESTRICT (nullable:
a Money lot whose closing transaction cannot be found); `closed_on` date; `quantity_e8` (> 0). The sum of
disposals per lot must not exceed the lot's quantity: a `CHECK` cannot say that, so `v_chk_lots` checks it and the
data layer enforces it. Index `(lot_id)`, `(close_txn_id)`.

### 3.6 Schedules

#### `schedule`

Scheduled bills, deposits and transfers (Money's frequency rules).

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `account_id` | FK `account` CASCADE | yes | null: a reminder with no pay-from account (Money allows it) |
| `payee_id` | FK `payee` SET NULL | yes | |
| `memo`, `number` | TEXT | yes | |
| `amount_cents` | INTEGER | no | next payment, signed for `account_id`. Not used for a card line that D20 works out: one that pays a statement balance, or a statement's minimum |
| `amount_method` | TEXT enum | no | `fixed`, `average` (of the last `estimate_count` payments), `card_spending` (Money's planner spending), `loan` (worked out from `loan`) |
| `estimate_count` | INTEGER | yes | for `average` |
| `frequency` | TEXT enum | no | |
| `interval_count` | INTEGER | no | `>= 1` |
| `month_day`, `month_day_2` | INTEGER | yes | 1–31 or -1 (last day); `month_day_2` for `semi_monthly` |
| `start_on` | TEXT date | no | |
| `next_due_on` | TEXT date | yes | next unpaid occurrence, stored (Money lets users skip and move it). Null once ended |
| `end_on` | TEXT date | yes | |
| `max_occurrences` | INTEGER | yes | |
| `occurrences_done` | INTEGER | no | |
| `auto_enter` | INTEGER | no | |
| `auto_enter_days` | INTEGER | no | V14: how many days before its due date it is entered automatically, still dated the due date. 0 when `auto_enter` is 0 |
| `is_active` | INTEGER | no | 0: ended or abandoned; kept for history |
| `mny_id` | INTEGER UNIQUE | yes | `hbill` of the head row |

Index: `(is_active, next_due_on)` (forecast, bill list).

#### `schedule_split`

Same shape as `txn_split`, but a transfer line names the account (the other side does not exist yet).

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `schedule_id` | FK `schedule` CASCADE | no | |
| `line_no` | INTEGER | no | unique per schedule |
| `amount_cents` | INTEGER | no | for the next due occurrence |
| `category_id` | FK `category` SET NULL | yes | |
| `transfer_account_id` | FK `account` RESTRICT | yes | `CHECK` not both with `category_id` |
| `loan_part` | TEXT enum | yes | `principal`, `interest`, `extra`: recomputed for each occurrence from `loan` |
| `memo` | TEXT | yes | |

#### `schedule_exception`

One changed occurrence (moved, different amount, or skipped) without changing the series.

| Column | Type | Null | Notes |
|---|---|---|---|
| `schedule_id` | FK `schedule` CASCADE | no | |
| `occurrence_on` | TEXT date | no | the date the rule gives |
| `action` | TEXT enum | no | `skip`, `change` |
| `moved_to_on` | TEXT date | yes | |
| `amount_cents` | INTEGER | yes | |
| `updated_at_ms` | INTEGER | no | |

PK `(schedule_id, occurrence_on)`, `WITHOUT ROWID`.

The cash-flow forecast is computed (balances + schedule occurrences + exceptions, for accounts with
`include_in_forecast`); it is not stored.

### 3.7 Budget

One monthly budget per book, Essential style: lines per category, any frequency, shown as a monthly figure.

#### `budget_group`

std; `kind` enum `income`, `expense`, `debt`, `transfer_in`, `transfer_out`; `name` TEXT NOCASE; `sort_order`;
`mny_id` (`hbgtbkt`).

#### `budget_line`

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `group_id` | FK `budget_group` SET NULL | yes | null: shown under "Other" (Money allows lines without a group) |
| `category_id` | FK `category` RESTRICT | yes | null: a named line with no category |
| `name` | TEXT | yes | `CHECK (category_id IS NOT NULL OR name IS NOT NULL)` |
| `amount_cents` | INTEGER | yes | per period; income positive, spending negative. `CHECK (is_custom = 1 OR amount_cents IS NOT NULL)` |
| `frequency` | TEXT `frequency` | yes | null only when `is_custom = 1` |
| `interval_count` | INTEGER | yes | `>= 1`; null only when `is_custom = 1` |
| `starts_on` | TEXT date | yes | |
| `is_custom` | INTEGER | no | 1: amounts by month in `budget_line_month`; `amount_cents` ignored |
| `alert_cents` | INTEGER | yes | |
| `mny_id` | INTEGER UNIQUE | yes | `hbgtitm` |

Not unique per category: Money's Advanced budget can hold more than one line for a category. The monthly figure is computed with Money's rule (365.25-day
year, half-up), not stored.

#### `budget_line_month`

`line_id` FK `budget_line` CASCADE; `month` 1–12 (calendar month); `amount_cents`; `updated_at_ms`. PK
`(line_id, month)`.

#### `savings_goal`

std; `name` TEXT no null; `target_cents` (> 0, nullable: Money allows a goal with no amount); `target_on` date (nullable); `account_id` FK `account` SET NULL
(nullable: where the money is saved); `notes`; `mny_id` (`hsavgoal`).

### 3.8 Loyalty programs

#### `loyalty_program`

std; `name` TEXT UNIQUE NOCASE; `member_number` TEXT (nullable; entered by the user, not imported; a sensitive column, `docs/privacy-and-logging.md`); `unit` enum
`points`, `miles`, `other`; `expiry_months` INTEGER (nullable: no expiry); `website`, `notes`; `is_closed`;
`mny_id` (`hpgm`).

#### `loyalty_program_payee`

Earn rate at a payee: std; `program_id` FK CASCADE; `payee_id` FK CASCADE; `units_e6` per `spend_cents` (both
`> 0`); `notes`. Unique `(program_id, payee_id)`.

#### `loyalty_award`

std; `program_id` FK CASCADE; `account_id` FK SET NULL; `txn_id` FK `txn` SET NULL (the purchase that earned it);
`awarded_on` date; `units_e6` (signed: negative for redemptions); `expires_on` date; `is_expiry_entered`; `memo`;
`mny_id` (`hawd`). Index `(program_id, awarded_on)`.

## 4. Decisions

### D1. Transfers

| Option | For | Against |
|---|---|---|
| A. One row with from and to accounts (MoneyRedux) | One row per transfer | Each side needs its own cleared state, statement, date and amount (different currencies); every register and balance query needs `OR to_account_id = ?`; a transfer from a split line does not fit |
| B. Two `txn` rows linked header to header (staging) | Each account owns its row | Split-line transfers need a second mechanism (staging's `split_transfer`) |
| **C. Two `txn` rows linked at the split line** | One mechanism for plain and split transfers; each side reconciles on its own; different amounts allowed across currencies | Mutual pointer must be kept consistent |

**Recommendation: C.** Each side is a `txn` in its own account; the linking split lines point at each other through
`txn_split.transfer_split_id` (unique, deferred foreign key, so both rows insert in one transaction). A plain
transfer is two one-line transactions. A transfer from a split line is one line of a split transaction pointing at a
one-line transaction in the other account. `v_chk_transfers` checks the pair: different accounts, opposite signs,
equal size when both accounts have the same currency. Deleting a transfer deletes both transactions in one database
transaction: the key is `ON DELETE NO ACTION` and deferred, so deleting only one side fails at commit instead of
leaving the other as an unlinked, uncategorised row. Tested on SQLite 3.53: deleting one side alone fails, deleting
both succeeds; the deferred self-reference and the
`UNIQUE` work as intended.

Dates: each side has its own `posted_on`. The UI enters and edits both sides with one date, as Money does; the
user can separate them, and downloaded or reconciled sides can differ (a card payment leaves the bank on the 1st and
reaches the card on the 3rd).

### D2. Splits and single-category transactions

| Option | For | Against |
|---|---|---|
| A. Category on `txn`; split rows only when split | Fewer rows | Two places to read a category; every report unions both |
| **B. Every transaction has at least one split (staging's rule)** | One place for category, tax flag, classifications, transfers; reports read splits only | One extra row per transaction |

**Recommendation: B**, with `txn.amount_cents` kept on the header as well. The header amount makes balances and the
register cheap; splits must sum to it (data layer and `v_chk_split_totals`).

### D3. Investment transactions

| Option | For | Against |
|---|---|---|
| A. Separate table, not a `txn` (staging) | Clean separation | Investment register is a union of two tables; reconciliation, classifications, attachments, sync need two code paths |
| B. Columns on `txn` | One table | Many nullable columns on the hottest table |
| **C. `txn` header + one-to-one `investment_txn` detail; cash leg is a `txn_split` pointing at it** | One register, one header for date, payee, memo, void, cleared state, statement, attachments; cash can be in the linked cash account or in the investment account itself | Reports must treat cash-leg splits as investment cash, not uncategorised (handled in `v_split_effective`) |

**Recommendation: C.** An investment activity is a `txn` (`kind = 'investment'`) in the investment account with an
`investment_txn` row. Its `amount_cents` is the cash effect on that account: 0 when the cash moves in the linked
cash account, as Money does. The cash movement is a split, usually on a `txn` in the linked cash account, whose
`investment_txn_id` names the activity. Activities with no cash (reinvest, add shares, transfers of shares) have no
cash leg. Transfers of shares between investment accounts pair two `investment_txn` rows through `transfer_txn_id`.
Income activities report under `investment_txn.category_id`, or the default role category.

### D4. Categories and classifications

| Option | For | Against |
|---|---|---|
| **Categories: adjacency list with `depth` 0–2 and `kind` per row** | Simple, small trees, recursive CTEs are enough; triggers enforce depth and kind | Path queries need a CTE |
| Categories: closure table or materialised path | Fast subtree queries | More to maintain on move and rename, for trees of a few hundred rows |
| Income/expense as top-level rows (MoneyRedux, Money) | As Money stores it | Wastes a level: Money's grouping rows become `kind`, so users get three real levels |
| Classifications: two fixed columns (MoneyRedux) | As Money | Fixed at two; the columns point at the category table |
| **Classifications: dimensions and values, link tables at transaction and split level** | Any number; a value cannot cross dimensions (composite key); lossless from Money's two slots | Two small link tables |

**Recommendation:** adjacency list with `depth` and `kind`; classifications as `classification` /
`classification_value` with `txn_classification` and `split_classification`. The split's value wins over the
transaction's.

Money's two grouping rows (INCOME and EXPENSE) are not imported: the categories under them are the top level (issue
#452; section 6.1). A re-import takes them out of a book imported while they were still kept (D15).

### D5. Value-only accounts

Valuation adjustments are `txn` rows with `kind = 'valuation'` and one uncategorised split. They change the balance
but are left out of income and expense reports (they appear as a change in value in net worth). `account.is_value_only`
switches the account's register to value updates. Alternative considered: a separate valuation table; rejected
because it would split the balance across two tables.

### D6. Schedules

| Topic | Recommendation | Alternative considered |
|---|---|---|
| Recurrence | `frequency` + `interval_count` + `month_day`/`month_day_2`, as staging. Covers every Money frequency staging accepts | RFC 5545 RRULE text: more general, but harder to validate and to query |
| Next due | Stored `next_due_on`, advanced when an occurrence is entered or skipped | Always derived from `start_on` and `occurrences_done`: cannot represent Money's moved dates (money-notes: segment rule) |
| One-off changes | `schedule_exception` | Editing the series (loses the rule) |
| Estimated amounts | `amount_method` + `estimate_count`; `amount_cents` holds the current figure (a card's payment rule or statement minimum overrides it, D20) | Recompute only: the forecast needs a stored figure |
| Loan payment split | `schedule_split.loan_part`; principal and interest recomputed for each occurrence from `loan` and `loan_rate` with `interest_rule` | Store every future split: wrong as soon as a payment or rate changes |
| Link to entered rows | `txn.schedule_id` + `schedule_occurrence_on` | — |

### D7. Row history, sync and undo

| Topic | Recommendation | Why |
|---|---|---|
| Identity | `id` INTEGER rowid for joins + `uid` UUIDv7 TEXT, made by the app | Compact keys and simple jOOQ `Long`s locally; a stable, collision-free identity for sync, export and undo. Sync translates `uid` to `id` at the edge |
| Times | `created_at_ms`, `updated_at_ms`, set by `AFTER INSERT` / `AFTER UPDATE` triggers (guarded so the trigger's own update does not loop) | Every write path, the importer included, gets them; not money, so the float in `unixepoch('subsec')` is cast to an integer at once |
| Delete | Hard delete + `deleted_row` tombstone by trigger | No `WHERE deleted_at IS NULL` in every query; sync still sees deletes. Hidden and closed are explicit states |
| Undo (later) | A `change_log` table (before and after images as JSON, grouped per user action) filled by triggers, added by a later migration | Needs nothing from the v1 tables beyond `uid`; adding it rewrites nothing |
| Sync (later) | Pull and push by `updated_at_ms` and tombstones, conflict per row by `uid`; the change log can replace timestamps then | Clock skew makes timestamps a weak cursor; the change log's sequence fixes that when sync is built |

### D8. Opening balances

| Option | For | Against |
|---|---|---|
| A. `account.opening_balance_cents` (staging, MoneyRedux) | Simple | Balance = column + transactions everywhere; no date, no cleared state, invisible in the register; partial-history imports (QIF, OFX) need it per import |
| **B. One `txn` with `kind = 'opening'` per account** | Balances are one sum; dated; reconcilable; shown in the register | One row per account; must be unique (partial unique index) |

**Recommendation: B**, dated `opened_on`, `cleared_state = 'reconciled'`, one uncategorised split. An account with
an opening balance of 0 gets no opening row.

### D9. Exchange rates

Rates are `rate_e12` (x 10^12, units of `to` per 1 of `from`), dated, history kept. Micros are too coarse for small
rates (IDR to AUD is about 0.0001: six decimals keep one significant figure); 10^12 keeps 8 or more and the rate
itself fits 64 bits up to about 9,000,000. The product amount x rate does not fit (it overflows from about 92,000.00
upwards), so conversions are done in Java (section 1, Arithmetic). A transfer between accounts in different currencies stores both amounts;
its rate is implied and not stored.

### D10. Keys and import references

App rows get their own keys. Money handles go only into `mny_id` columns (unique, nullable), used to re-run or
verify an import and never joined on by app code. Other importers add their own columns or use `external_id`
(transactions) when they come.

### D11. Account numbers

| Option | For | Against |
|---|---|---|
| A. Full number in a `TEXT` column | Simple; exact download matching | A copied database file, a backup or a support screenshot exposes it |
| B. Last four only | Nothing sensitive stored | Two accounts at one institution with the same last four cannot be told apart automatically |
| **C. Last four always; full number only on opt-in, in an envelope column ready for encryption** | Safe by default; the full number is available when the user wants it; encryption added later changes no column | One extra column and an envelope format to define now |

**Recommendation: C.**
- `account_number_last4` (TEXT) is shown in the UI and used to match downloads together with the institution.
- `account_number_secret` (BLOB) holds the full number when the user opts in, as an envelope:
  `version (1 byte) ‖ key_id (16 bytes, zero in v0) ‖ nonce ‖ payload`.
  - Version 0 (v1 of the app): the payload is the number in UTF-8. The column only exists for users who opt in.
  - Version 1 (later): AES-256-GCM, with a data key wrapped by a key derived from the user's password (Argon2id).
    That later migration re-writes version 0 values in place; nothing else changes.
- The secret column is never in an index, a view, an export in clear, a log event or an error parameter. The
  data layer returns it only from one explicit "reveal" call. `privacy-and-logging.md` gets a "sensitive columns"
  list naming both columns. The last four digits are also never logged.
- Keys (added with encryption, version 1). There are two layers, so changing a password never re-encrypts any data:

  | Table | Holds |
  |---|---|
  | `book_key` | one row per data key: `key_id` (the 16 bytes in each envelope), `purpose` (`account_number`), `status` (`active`, `retiring`), created time. Never the key itself |
  | `book_key_wrap` | the data key encrypted ("wrapped") once per way to unlock it: `key_id`, `holder` (a user, or `recovery`), KDF name and parameters (Argon2id memory, iterations, parallelism), salt, nonce, wrapped key |

  | Event | What happens |
  |---|---|
  | Unlock | Derive a key from the password with that wrap's KDF and salt, unwrap the data key, hold it in memory for the session only |
  | Password change | Unwrap with the old password, wrap again with the new one (new salt), and replace that one `book_key_wrap` row in one transaction. Envelopes are untouched. Raising the KDF parameters happens at the same moment |
  | Forgotten password | Unlock with the recovery key: a random key shown once when encryption is turned on, for the user to print or put in a password manager, with its own wrap row. Then set a new password. With neither, the full numbers are lost; last four digits and everything else are unaffected. **For an encrypted book (D18.3) the recovery key is the file's data key itself, and the account-number key is wrapped by it, so one recovery key covers both and no recovery wrap is needed** |
  | Several users (server mode) | Each user allowed to reveal numbers gets their own wrap of the same data key; removing a user deletes their wrap. Who may reveal is open question 13 |
  | Suspected key exposure (rotation) | A new data key is made; envelopes are re-encrypted under it in one transaction, and the old key is deleted. `key_id` in each envelope says which key it uses, so a rotation interrupted part-way still decrypts |
  | Earlier exports | Each export carries the wraps that existed when it was made (D13), so it opens with the password in use then. The app says so when the password is changed |

  The same KDF and wrap format protects encrypted exports (D13), so one password scheme covers both.

  **In an encrypted book (D18.2)** the password, user and recovery wraps above belong to the file's data key and live
  in the key file beside the book, not in this table. This table then holds one wrap of the account-number key, with
  holder `book`, wrapped by the data key. The rows above apply as written to a plain book.

**Built (version 0): the opt-in.** Encrypting the envelope (version 1, with `book_key` and `book_key_wrap`) is not.

- The choice is the book's (`book.keep_full_account_numbers`, V15), off by default: Settings, or `PUT
  /api/book/account-numbers`. It is not a user's, as the numbers are in the book everyone who opens it shares.
- Turning it on brings nothing in by itself: the next Money import does. The server then asks the extractor for whole
  numbers (`--full-account-numbers`); otherwise staging does not have them, and its file is encrypted on every server
  import (D18.7). A new book cannot have it on yet, so its owner turns it on and imports again.
- A version 0 envelope has no nonce: a zero byte, 16 zero bytes, and the number in UTF-8, as Money shows it.
- `GET /api/accounts/{uid}/number` is the one reveal call. It is sent `no-store` and, like a password, only over a
  connection that is safe for secrets (D18.5). The account itself says only whether there is a number
  (`fullNumberKept`). Everyone who may open the book may reveal it, until version 1 gives each user a wrap (question 13).
- Turning it off clears every number in the same transaction. As with anything deleted from a plain book, the bytes can
  stay in unused parts of the file until SQLite writes over them, and earlier backups keep the numbers. It is a write to those
  accounts, so a re-import that then changes one of their other
  fields counts a replaced app edit. Filling a whole number in again does not count as one: it replaces nothing.
- Changing the last four in the app clears the number, which is then another account's.
- In a book that is not encrypted the numbers can be read by whoever has the file; Settings says so (question 20).

### D11a. Importing account numbers (amendment, confirmed 2026-12-05, PR #12)

Money scrambles account numbers with one key per file, shared by all its accounts (`importer/mny/docs/money-notes.md`).
One known number unlocks them all, so the import can recover them instead of leaving them empty:

1. **Marker account (preferred).** The import instructions ask the user to add, in Money, an account named
   `_MoneyRedux` with an account number we give them: the longest string Money accepts, so it covers every real
   number. The importer finds it by name, derives the key, decodes every other account's number, and does not import
   the marker account. Money is still only read: the user makes the change in Money, before exporting a copy.
2. **Fallback: one known number.** The user types one real account number (their longest) at import; the key covers
   numbers up to that length, and longer numbers keep only what can be decoded.
3. **Check.** Decoded numbers must look like account numbers (digits, spaces, dashes); otherwise the import reports
   that the key is wrong and keeps none.

Built (issue #13, 2026-12-28): step 1 and the check. The check differs: a number is nonsense if it has a character
outside Latin-1 or one of `:;<=>?`, which is what a digit decoded with a wrong key becomes. None is kept if half the
numbers or more are nonsense; otherwise only those are left out, as one unusual number in a real file must not cost
the others. The last four are the last four letters and digits, without the dashes and spaces. Staging has those
(`account.account_number_last4`, with `account_number_state` for a number that could not be read), and the full number
(`account_number_full`) only when the run is asked for it. The fallback is not built. The app counts the numbers it filled in and those it could not read.

What is kept follows D11: last four always; the full number only if the user opts in. Decoded numbers never appear in
logs, error parameters or the staging verification report.

### D12. Readiness for whole-file encryption (SQLCipher)

Nothing in the schema needs a feature that SQLCipher lacks:
- SQLite 3.46 is the floor, matching SQLCipher 4.6.1 (4.6.0 was still on 3.45). `STRICT`, `WITHOUT ROWID`, partial indexes, deferred keys,
  `AUTOINCREMENT`, the JSON functions and `unixepoch('subsec')` (3.42) are all within it.
- Only built-in functions are used, and nothing relies on loadable extensions or driver-registered functions
  (neither may exist in an encrypted build). The ICU extension is not used either: `NOCASE` only folds ASCII,
  so case-insensitive search of non-ASCII names is done in Java.
- WAL mode works under SQLCipher. Each connection must set the key as its first statement. Every connection is
  opened in one connection factory, so encryption is a change in one place.
- A full backup copies the book's file byte for byte with `Book.copyTo` (issue #280, D18.11), which keeps the
  source's encryption by construction. The file is copied only that way: one connection holds the write lock (a
  write that changes nothing), a second copies the whole WAL into the main file (a passive checkpoint, which must
  copy every frame), and the main file is copied, into a new file that must be owner-only where the file system has
  POSIX permissions (a copy holds the whole book) and without following a link, before the lock is released. A
  failed copy leaves no file. Never copy the file any other way
  while it is open. `VACUUM INTO` remains the way to write a copy with another key or none (D18.1).

JDBC driver:

| Option | For | Against |
|---|---|---|
| **`org.xerial:sqlite-jdbc`** | The standard, actively developed; jOOQ and Flyway are tested with it; SQLite security fixes arrive first | No encryption |
| `io.github.willena:sqlite-jdbc` (sqlite-jdbc-crypt) | A fork of xerial with the same API and `org.sqlite.JDBC` class, on SQLite3 Multiple Ciphers, which can read and write SQLCipher 4 files | One maintainer; maintained (it follows SQLite versions) but not actively developed: releases come in bursts with gaps of months, so SQLite security fixes can wait; its native binaries come from one person's build |
| Zetetic's SQLCipher for Java | Official SQLCipher; follows xerial releases | Commercial licence; awkward for an MIT project |

**Chosen in D18.1 (2026-12-12): sqlite-jdbc-crypt once encryption is built; xerial until then.** The original recommendation, kept for its reasons: **xerial now; choose the encryption driver when encryption is built.** What keeps the option open
is the schema and code discipline above, not the driver: the SQLite floor, built-in functions only, and `org.sqlite`
classes used only inside the connection factory. Swapping to a fork with the same API is then a dependency change.
A non-blocking CI job runs the test suite against sqlite-jdbc-crypt (opening one keyed file, and one written by
SQLCipher's own CLI with `cipher = sqlcipher`, `legacy = 4`), so drift shows up early. When encryption ships, the
choice is made again on the state of both forks at that time.

Related, outside the schema: the importer's `raw.sqlite` and `staging.sqlite` are unencrypted copies of the Money
data. When the book is encrypted, the import writes them to a temporary folder and deletes them afterwards
(open question 17). D18.7 adds that they are then also encrypted with a key made for each run, since deletion
alone leaves the bytes on the disk.

### D13. Encrypted exports and backups

The architecture's portable export is a versioned zip of JSON. Every export and backup is encrypted with a
password the user chooses.

| Need | Design |
|---|---|
| Container | The zip is encrypted as a stream inside an outer container. Not zip's own AES (WinZip AE-2), which leaves entry names and sizes in clear. **Recommended:** the `age` v1 format with a passphrase (scrypt) recipient: an open specification, streamed in 64 KiB authenticated chunks (exports of any size, no full copy in memory), and readable with the `age` CLI without the app. Java implementation: `jagged`. Alternative: a custom header (magic, version, Argon2id parameters, salt) + AES-256-GCM in chunks; this matches D11's KDF but has to be specified and reviewed by us |
| Inside the zip | `manifest.json`: export format version, app schema version, book `uid`, created time, and each file's name, row count and SHA-256. One JSON file per table, rows keyed by `uid`, references by `uid` (integer ids are local). Attachments later under `attachments/<uid>`, never under the user's file name |
| Left out | `deleted_row`, `import_run.counts_json`, user credentials |
| Secrets | `account_number_secret` is exported as stored (an envelope). An encrypted envelope stays encrypted, and its wrapped key goes in the export (`book_key`), so restoring needs the book password as well as the export password. From an encrypted book (D18.2) that key is wrapped by the data key, so the export also carries the key file's wraps; restoring then needs the book password or the recovery key, as well as the export password |
| Full backup | `Book.copyTo` a temporary file (the book's file byte for byte, under the write lock: section 1), then the same container. A SQLCipher book keeps its own cipher, key and salt in the copy, and is encrypted again for transport, with its key file (D18.7). The copy is not compacted; issue #280 chose this over `VACUUM INTO`, which rebuilds the whole database and on an encrypted book costs 2.8 times plain (D18.11) |
| Wrong password, damage, tampering | Detected by the container's authentication before any row is read. Restore checks the manifest hashes and the `v_chk_*` views, and only then replaces the live book |

**Built (issue #277): the full backup and its restore.** The JSON export is below (issue #374).

- **What a backup is.** One `age` v1 file with a passphrase recipient, the backup password. Inside is a zip of, in this
  order, `manifest.json`, `book.keys` (the key file; encrypted books only) and `book.db` (`Book.copyTo`). The manifest
  holds the format version, `kind` (`full`), the time, whether the book is encrypted, its `uid`, its schema version, the
  number of rows of every `v_chk_*` view, and the size and SHA-256 of each file. It is made whole in the data folder's
  temp folder before the first byte is sent, and deleted once it is sent. One larger than a restore's upload (4 GB) is
  refused (`BACKUP_TOO_LARGE`), so no backup is handed out that the app would not take back.
- **scrypt's work factor is 16** (64 MiB), not the `age` CLI's 18 (256 MiB): what one machine makes must restore on a
  server with the smallest heap the app supports (D18.2), and the cost then equals the memory Argon2id takes. A
  container made by another tool is opened when its cost fits in a quarter of the heap, and is otherwise refused before
  anything is derived. Checked by hand against another implementation of `age`, both ways.
- **What needs which secret.** The backup password opens the container. For an encrypted book, the book password (the one
  it had when it was backed up) or its recovery key then opens the book.
- **No backup without a usable key file.** An encrypted book whose key file is missing or invalid is not backed up: its
  password could not open the backup. Changing the password with the recovery key makes a new key file. The same goes
  for a book opened with its recovery key, until the password is changed or typed: the key file beside it could be
  another book's, which only the password shows (`BACKUP_PASSWORD_UNCHECKED`).
- **Restore checks everything beside the live book first**, at `<book>.rekey`: the container to its last chunk, sizes and
  hashes, that the key opens the book, `integrity_check`, `foreign_key_check`, and that the `uid`, schema version and `v_chk_*` counts are the
  manifest's. The views are compared, not required to be empty: an import's known differences are rows in them. A newer
  schema is refused; an older one is migrated there, so a book that cannot be migrated replaces nothing. Last, every
  table and column the app reads must be there, which neither SQLite's checks nor Flyway's history shows.
- **Putting it in place is the re-key's swap** (D18.6 step 5), with the same states, busy check and crash recovery. If
  the swap fails after an encrypted book was closed, that book is unchanged but locked, since its key went when it closed.
- **A restore with no book never replaces one.** If a book was made or copied there while the backup was checked, it is
  kept and the restore answers `BOOK_EXISTS`. Instead of step 5.2's rename, `<book>.rekey` is hard-linked to the book's
  name, which refuses one that is there, and its own name is then dropped (a file system without hard links gets the
  claim that a new book gets: `Book.publishByClaim`).
- **Every window learns that it is another book.** The book's state carries `replacements`, which counts the restores
  over a book, open or not, since the server started. A window that sees it change drops its data and makes its screens
  afresh,
  even if it missed the states in between, so no form of the old book is saved into the new one.
- **When.** With no book (the setup screen), over an open book, or over a locked one (the unlock screen), once the user
  confirms that it is replaced. A key file found without its book, or beside a plain one, is set aside as
  `.keys.unused`, never replaced.

**Built (issue #374): the portable export and its restore.** The same container and the same restore; only what follows
applies to exports alone.

- **What an export is.** `manifest.json` (`kind` is `export`), `book.keys` (encrypted books only, without the users' own
  wraps, as in a backup), then `tables/<table>.json` for every table except `deleted_row` and Flyway's history. Users'
  passwords are not in the book, so they are in neither. `app_user` is in both, with people's names and, in server mode,
  their sign-in names or their ids at the OpenID Connect provider: the rows say who made them. Each entry in the manifest also has its number of rows.
- **A table is a JSON array of rows**, not an object keyed by `uid`: its order is the order of the ids, which decides
  the order of one day's transactions in the register. A row's `uid` is one of its columns, the integer `id` is left
  out, and a reference holds the `uid` of the row it refers to. A currency is referred to by its code. Every other
  value is as it is stored, amounts as integers in minor units; a BLOB is base64. A column added later is exported
  without a change here, since the tables are read from the database.
- **What protects it.** The export password alone protects the rows, also those of an encrypted book: a portable file
  cannot depend on SQLCipher. The export screen says so, and that scrypt only slows a guess. An account number under
  D11's key stays an envelope: `book_key` is exported as it is, wrapped by the data key, which the key file's wraps give.
- **What a restore needs.** The export password and, for an encrypted book, its password or its recovery key. The new
  book is encrypted with the same data key, so the key file and D11's envelopes still work. The key file could be
  another book's, and there is no encrypted page to try the key on, so the manifest holds `keyCheck`, an HMAC-SHA256
  under the data key of a fixed text. The key is random, so that value does not help anyone to guess it.
- **The JSON is never in a file in clear**, when it is made or when it is restored. The rows are otherwise only in a
  copy of the book, owner-only, encrypted if the book is. The rows are generated twice from that copy, first for the
  manifest's hashes and then into the container. A restore reads the container twice: first to check every hash and row
  count and to learn which row each `uid` is, then to store the rows. scrypt runs once.
- **The rows' ids are not held in memory.** The id of every row, by its `uid`, is kept meanwhile in a file beside the
  copy, `<book>.rekey-ids`, owner-only, encrypted with the book's key if it has one, and deleted with the copy's other
  files. SQLite is told (`max_page_count`) to let neither file take the last 64 MB of the disk, which the open book may
  need. The rows are loaded without a write-ahead log, which would hold them all a second time.
- **An export of an older version** is restored into the tables of its own schema version, then migrated like a backup.
  The rows go in with the triggers and constraints on, in one transaction, with the foreign keys checked at its end.
  Then the same checks as for a backup run, the `v_chk_*` counts among them.
- **Size and time.** A synthetic book of 300,000 transactions and 400,000 splits (175 MB) makes an export of 40 MB. On a
  cloud machine with a 128 MiB heap, making it took 15 s and checking and loading it 29 s (a full backup: 58 MB, 9 s and
  7 s). The restore had 200 MB of files at most, for a book of 175 MB.

**Decided by the user (2026-12-24, issue #375), and built:**

| Question | Decision |
|---|---|
| A restore over a locked book, or one so damaged that it stays locked | Offered by the unlock screen. The locked book is **set aside and never deleted**: `<book>.set-aside-<UTC time>`, with its key file and its write-ahead log. Its password is not asked for, since that may be what was lost; nothing of the book is lost, whoever restores |
| The open book that a restore replaces | **One is kept**: `<book>.replaced-<UTC time>`, with its key file, until the next restore over an open book is done, which keeps its own and then deletes the earlier one (if that fails, it is logged, and the restore after tries again) |
| Server mode: a backup, or a restore over the open book | **Asks for that book's password**, if it is encrypted, throttled like an unlock. A sign-in (#437) says who someone is, not that they may have the book: a backup carries the key file's wraps, which can be guessed at offline. Standalone does not ask: whoever has the window has the files |

- **How a book is kept.** Before the swap's rename (D18.6 step 5.2) the book and its key file get their second names as
  hard links, so the book's own name is never vacant and no space is needed. On a file system without hard links they
  are copied, and a crash before the rename then leaves that copy, which cannot be told from a replaced book. If the
  book cannot be kept, it is not replaced. The names are the app's own: a file the user has renamed is never deleted.
- **What the user confirms** is that the book is replaced in the state it is in, open or locked, which decides how it
  is kept. If it is in another by the time the restore is made, the restore is refused (`BOOK_EXISTS`).
- **To open a kept book**, stop the app and give it the book's place (`server/README.md`). Naming it as `book-file`
  instead only lists it beside the book in use. The names are chosen so that the key file is beside it under the name the
  app looks for.
- **A kept book is as it was.** One that was not encrypted stays readable, even once the book in use is encrypted: the
  screens for restoring and for encrypting say so.
- **What the password does not stop.** In server mode anyone who is signed in can lock the book and then restore over
  the locked one. They replace what the server shows, but can neither read the book nor destroy it. Nor can they
  destroy the one an earlier restore kept: a restore over a locked book first gives any `.replaced-` book a
  `.set-aside-` name with the same time, so that it is no longer deleted either. If the app stops halfway, the next
  start gives that book its key file.
- **A plain book too damaged to open, or a file that is no book** (issue #527): the server starts all the same, in state
  `DAMAGED`, and its only screen offers a restore. The file is set aside as a locked book is, with a key file beside it
  (an encrypted book cut short looks like no book at all; the start's recovery leaves the key file beside one too
  short to tell) and its logs. `confirmReplace` is `damaged`; every other route that needs the book answers
  `BOOK_DAMAGED`. What makes a book damaged (`Book.damaged`):
  - SQLite says so (`SQLITE_CORRUPT`, `SQLITE_NOTADB`) of a plain book, or the file has no migration history, or it is
    neither plain SQLite nor the size of an encrypted book.
  - Any other failure still stops the start, and no replacement is offered: a book in use, one that may not be read,
    a migration that fails. Nor is one offered for a book reached through a symbolic link, which a restore never
    replaces, nor when a newer SQLite than the app's changed the file (its header or its write-ahead log says),
    since SQLite reports a schema it is too old to read as damage: that book may only need a newer app.
  - Before the book is opened for writing, what opening it reads is read through a read-only connection, and every
    table if it is to be migrated. So damage is found before anything is written. Damage elsewhere does not stop the
    book from opening, since the rest of it can still be used. Damage that this reading misses (in an index, say) and
    a migration then meets leads to the same screen, but migrations before it may have been kept.
  - A plain book whose first bytes are damaged, and whose size is a whole number of pages, looks like an encrypted one.
    It starts `LOCKED`, and the unlock screen offers the restore.

### D15. Re-importing a Money file (confirmed 2026-12-05; entries made in the app, 2026-12-22; tidying, 2026-12-23)

While a user still keeps their books in Money, they re-import the same file to bring the app up to date. Money is
the source of truth for everything that came from it. Re-importing says "revert to this moment of truth": anything kept
that makes that untrue is wrong (issue #394). Otherwise the same entry made in both, with a slightly different payee or
memo, would be in the book twice, as nothing can tell the two are one.

| Row | On re-import |
|---|---|
| In Money, not in the app (new `mny_id`) | Inserted |
| In both, different in Money | Updated to Money's values |
| In both, edited in the app since the last import | Replaced by Money's values; counted and reported (`replaced_app_edits`) |
| In the app, gone from Money | Deleted, or hidden when app-created rows still refer to it (a payee or category); counted |
| Made in the app, in an account from Money: a transaction, valuation, schedule or statement | Deleted, once the user confirms how many (`app_removed`; below) |
| Made in the app: a payee, category or classification value that nothing uses | Deleted, confirmed and counted with those |
| Made in the app: an account, and what is in it; a payee, category or classification value in use | Left alone, except a transfer's side whose other side goes, and a finished statement that no longer balances without it (`made_unfinished`; below) |
| Made in the app, or downloaded by it: a price of a security from Money | Deleted, confirmed and counted with those (below) |

- Rows are matched only by table and `mny_id`. A re-import of a different Money file (another file's ids) is refused:
  `book` records the source file's identity (the MSISAM salt at header offset 0x72 and Money's own id for the file, both
  hashed, never the file name).
- "Edited in the app since the last import" = `updated_at_ms` later than the previous `import_run`'s finish time.
- Each re-import is one `import_run` with counts per table and action in `counts_json`; it runs in one transaction,
  so a failure changes nothing.
- Reconciling done in the app (D22, issue #533): a re-import returns every transaction from Money to Money's own
  cleared state, on no statement, and removes the statements made in the app for Money's accounts, finished or not. They
  are counted in the confirmation shown before anything is removed (`app_removed` under `statement`). So reconciling in
  the app lasts only once the user stops re-importing.
  - Accounts made in the app keep their statements, except one that becomes Money's (the same name, below).
  - Where a transfer's side that goes was on a finished statement of an account made in the app, and the statement no
    longer balances without it, the statement is unfinished again, as D22 says for a changed transaction: its other
    transactions are `cleared` and still ticked. These are counted apart (`made_unfinished` under `statement`), and told
    to the user with the confirmation, but are not in the number confirmed, as nothing of theirs is removed.
- A transaction from Money that was moved to another account in the app (issue #635) goes back to Money's account, like
  any other edit of it. The version of the other side of each of its transfers moves on too, as it shows that account.
  One that was moved to an account made in the app leaves that account's statements first, and a finished one that no
  longer balances without it is unfinished again and counted as above. The `external_id` that the move cleared does not
  come back, as Money has none.

How it is done (`server/.../imports/Reimport`, issue #27):

- The staging file is imported in full into a book in memory, by the first import's code and with all its checks.
  That copy is what Money holds now; it is held in memory only (temporary storage too), never in a file. The book is then made to match it.
- Memory (issue #502): a book can have hundreds of thousands of transactions, so its rows are never all held as Java
  objects. The copy stays in SQLite's own memory until the book is written. The rows of both are read one at a time;
  for each of the copy's, only its key, a digest of its values (128 bits of SHA-256) and the id of the book's row are
  held. A row of the large tables (transactions, lines, prices, lots and their classifications) is read again when it
  is to be written, and staging's rows are let go of once the copy has them. A re-import then needs about the Java
  heap of a first import.
- Keys: an imported row's `mny_id`; an account's opening balance transaction (D8, no `mny_id`) by its account; a row
  of a child table by its parent's key and its place in the parent: `txn_split` and `schedule_split` by line number,
  `txn_classification` and `split_classification` by classification, `payee_alias` by match type and pattern,
  `loan_rate` by date, `security_price` by date (only Money's own, `source` `import` or `transaction`), `budget_line_month` by month,
  `lot_disposal` by order within its lot, `investment_txn` and `loan` one per parent. A child row belongs to its
  parent: one the app added to an imported row is replaced like any other edit. A price from elsewhere on a day
  Money also has a price is replaced by Money's (counted as a replaced app edit).
- Entries made in the app (`imports/AppEntries`, issue #394, decided 2026-12-22):
  - They go whatever the account's currency, so when Money's currency replaces another none is left to be read in the
    wrong one, however that came about (D21).
  - A schedule goes when it is paid from an account from Money or has a transfer line to one.
  - A transfer goes with both its sides. In an account made in the app, a transaction whose only line is such a side
    goes; one with more lines keeps the others, and its amount becomes theirs. An imported line the app made a transfer
    of goes back to Money's in the same way.
  - An account made in the app with the name of one new in Money is the same account: it takes the Money id, its own
    entries go, and the settings Money does not hold stay. So with a category in the same place (kind and parent),
    which everything that uses it stays on, and with a classification value under the same parent in the same
    classification (issue #404). An account with another name cannot be recognised, so the names of the
    accounts made only in the app are shown to the user, with the confirmation and with the result.
  - A category or classification value Money renames or moves onto the name and place of one made in the app is
    that one too (issue #425). Money's row stays, everything that used the app's moves to it, and the app's is
    removed, counted and confirmed, used or not. Subcategories and sub-values move under Money's; one with the name
    of one already there is merged into it in the same way. A system role the app's category holds goes to Money's;
    where both have one, the re-import stops (`APP_ROW_CONFLICT`).
  - An investment transaction in an account from Money goes with its cash, wherever that is, and with the tax lots the app
    made there, which are not counted (D24). Cash that the app moved for a transaction from Money goes, and Money's own comes
    back. An investment transaction in an account made in the app stays when its cash was in an account from Money: only the
    cash goes. Its units are that account's own, and later sales may need them.
  - The user confirms the number of rows, not only that some may go. The re-import runs to its end, finds the number,
    and unless it was confirmed is undone (`APP_ENTRIES_NOT_CONFIRMED`, with the count per table). So the user is told
    exactly what goes, and an entry made after they were told is not removed unseen.
- Payees and categories tidied in the app (issue #364, decided 2026-12-23): Money wins here too. The app does not remember
  tidying of Money's payees and categories, so while the user still re-imports, it is best done in Money.
  - One merged away comes back, and Money's transactions, schedules and other rows are on it again. It is a new row, so
    the settings Money does not hold (below) are the import's defaults. What is in the accounts made in the app stays on
    the one it was merged into.
  - Renames, category moves and a payee's hidden flag go back to Money's. A category's hidden flag is the app's and stays.
  - An alias added to one of Money's payees goes. A name variation of Money's that is on a payee made in the app, by a
    merge or typed there, goes back to Money's payee; the other aliases of a payee made in the app stay.
  - All are edits of Money's rows: counted as replaced app edits where a row was changed, with nothing to confirm. The
    import page says so before a re-import.
  - Rejected: keeping only the aliases added in the app (they need a marker to tell them from Money's, and only help the
    payee search so far); remembering merges and renames and applying them again after each re-import (the book would
    then not say what Money says).
- A security's currency is Money's (issue #341, decided 2026-12-22): Money is the source of truth, so app data that
  conflicts with it is what gets fixed. One changed in the app goes back to Money's. The prices typed in the other
  currency would be misread; they go as every price made in the app does (next point). Until staging carries currencies (issues #3 and #104) Money's currency here is the book's base
  currency, which the import gives every security.
- Prices made in the app (issue #403, decided 2026-12-22): a price typed in the app for a security from Money goes, as
  the entries in Money's accounts do. A price later than Money's latest one would give an investment account another
  value than Money shows. They are among the rows the user confirms (`app_removed` under `security_price`).
  - A price typed on a day Money also has one is an edit of Money's price: Money's replaces it, counted as a replaced
    app edit, with nothing to confirm.
  - Downloaded prices (`source = 'download'`), once the app has them, are treated the same: removed, counted and
    confirmed. They can be downloaded again after the re-import.
  - Prices of a security made only in the app stay.
  - The price Money takes from a security's latest transaction (`source = 'transaction'`) is Money's like one from its
    price list, and follows Money (issue #382).
- Every column of an imported row is Money's (references compared by the referred row's key) except the columns
  Money does not hold, which stay the app's: `institution` website, phone and contact; `account` group, forecast
  flag, sort order, value-only flag, account number (`account_number_last4`, see below, and `account_number_secret`), minimum
  payment, due day, statement day, payment rule, rate and loyalty program; `category` expense type, tax flag, hidden flag, role and sort order;
  `payee` default category and notes; `classification_value.is_hidden`; `security` exchange, tax-exempt flag,
  maturity and notes; `txn` external id and schedule link (`schedule_id`, `schedule_occurrence_on`; see below);
  `investment_txn.lot_method` (Money's lot type is not imported); `txn_split` tax flag and expense type;
  `savings_goal.notes`. Where Money changes a kind the schema ties them to (an account that is no longer a credit
  card, a category no longer an expense), the app's values it no longer allows are cleared. Everything else the
  import writes, schedule and loan settings included, is Money's and is reset to Money's value.
- The forecast flag stays as it is on an account already in the book, also when Money links it to an investment account
  later. An account new in the re-import gets the import's default (3.2).
- How a card is paid (issue #261): `statement_day` and `payment_rule` are the app's, but Money's "paid in full" fills
  them in on an imported card that has neither, so a book imported before staging 11 gets the setting, and so does a
  card later set to be paid in full in Money. A card with either one set keeps both, and one no longer paid in full in
  Money keeps the rule. A user who wants a card Money pays in full to pay the amount on its bill keeps the statement
  day and clears only the rule. The count of cards paid in full with no closing day leaves out those already set in the
  book, as it asks the user to set them. A fill on a row not otherwise written counts as an update.
- Account numbers (issue #13): `account_number_last4` is Money's where the number was read (D11a), and replaces the
  app's. An account with no number in Money, or one that could not be read, keeps what the app has: Money says nothing
  that contradicts it. A change on a row not otherwise written counts as an update. The full number (D11) goes with
  it, in a book that keeps them: a whole number whose last four change in Money is replaced, or cleared when the file was
  read without whole numbers.
- Schedule links (issue #106): a transaction's link to the schedule occurrence it paid is the app's, but Money's
  link fills one the book's imported transaction lacks (`schedule_id` null), once the schedules are written: a book
  imported before links were imported gets them, and a new Money payment arrives linked. A link the book has is
  kept, whether the app set it or an earlier import did, even where Money's differs or Money has none. A link
  cleared in the app is not remembered: the next re-import fills it again from Money's. A fill on a row not otherwise
  written counts as an update. A schedule gone from Money goes even while transactions link to
  it: their `schedule_id` is cleared and `schedule_occurrence_on` kept (`ON DELETE SET NULL`). A schedule's
  `amount_method` and `estimate_count` are Money's, like the rest of the schedule.
- Bills entered in the app since the last import (issue #130): the schedule's next date goes back to Money's. An entry in
  an account from Money goes with the other entries made in the app, so its occurrence is rightly due again. One that
  stays, in an account made in the app, still names its occurrence, and the bills list, the forecast and entering pass
  over it, so no occurrence is in the book twice.
- "Hidden instead of deleted" applies to payees, categories, securities and classification values (the tables with
  `is_hidden`). A row of any other table gone from Money that rows made in the app still use stops the re-import
  (`DELETED_ROW_IN_USE`, with its Money id), and nothing changes. A user's forecast choice (`user_forecast_account`) is
  not such a use: the account goes, and leaves the choice.
- Money's INCOME and EXPENSE headings, in a book imported while they were kept as categories (issue #452): the two rows
  go, and every category under them moves to the top level (`imports/BookGroupings`).
  - A category made in the app moves up too, with its subcategories, before Money's rows are matched. Where its name is
    taken there, the rule for a rename applies once Money's rows are written: it takes its name if that is free by then,
    and otherwise is merged into the category that has it, counted and confirmed. So is one of the app's at the top
    level with the name of one of Money's that moves up.
  - A category gone from Money that the app still uses moves up and stays hidden. Where one of the app's has its name
    at the top level, the re-import stops (`HIDDEN_NAME_TAKEN`, below), until one of the two is renamed.
  - What the app has on a heading itself (a line in an account made in the app, a payee's default category) has no
    category from then on, as in the import: counted as updated and as a replaced app edit. Nothing else about it changes,
    except that a budget line with no name of its own takes the heading's, as it needs one or the other.
- An app row in the way of Money's (an account made in the app with the name Money now gives an account imported
  before) stops the re-import (`WRITE_FAILED`). So does a row to hide whose name a row Money added has taken (`HIDDEN_NAME_TAKEN`).
- Rows made in the app that stay are not changed by a Money change either. A category whose kind Money changes takes its
  subcategories with it (the schema's cascade), so one with a subcategory made in the app stops the re-import
  (`APP_ROW_CONFLICT`, with the category's Money id). An expense type the schema's cascade clears from an imported subcategory (its parent became
  income) comes back when Money moves it under an expense category.
- A category Money does not have (made in the app, or gone from Money and still used) that Money's places would put
  below the third level moves up beside its old parent, with what uses it (issue #413). One made in the app whose name
  is taken there is merged into the one that has it; one gone from Money, if still used, stops the re-import (`HIDDEN_NAME_TAKEN`).
  Unused ones are removed as usual.
- How a file is known as the book's (amended 2027-01-01: Money can replace the salt when it closes a file, which refused
  a book's own file):
  - The salt recorded, or else Money's own id for the file (`book.mny_file_identity`), is the file's: it is the book's.
  - The book has recorded no id, and either the file has one and the salt is another, or the book recorded no salt:
    `BOOK_IDENTITY_MISSING`, unless the user confirms in the request that the file is the book's own. The run's `counts_json` then says so
    (`identity_adopted`).
  - Otherwise `DIFFERENT_FILE`, confirmed or not: another id than the recorded one, or another salt and a file with no id.
  - Unless the salt is the one recorded, at least half of the book's transactions from Money must have the same date and
    amount in the file, whatever the id or the user says (`DIFFERENT_FILE`): another file's rows would replace the book's.
  - Each re-import records the file's present salt and id, in its transaction, so a failed one records nothing.
- Order: rows gone from Money that nothing uses are deleted before any write (a category moved deeper must not
  still hold a subcategory Money deleted); rows are written in the fresh copy's order, shallower categories first;
  unique values (names, an investment activity's cash leg) are given up before they move. A row already hidden by an earlier re-import, whose name nothing needs, is left as it is. The
  budget's start month (`book.budget_start_month`) is Money's and is set and checked with the rows.
- The identity guards against importing the wrong Money file by mistake; it is not proof of origin. A staging file
  is trusted as the importer's own output from a file the user chose (four salt bytes can also repeat between
  files).
- Money often keeps the salt at 0x72 when it edits and saves a file, and when it restores a backup, but not always
  (`importer/mny/docs/money-notes.md`); a new file gets a different one.
- `counts_json`: `{"replaced_app_edits": n, "identity_adopted": 0 or 1, "tables": {"<table>": {"inserted", "updated", "deleted", "hidden",
  "app_removed", "made_unfinished", "replaced_app_edits"}}, "money": {<the first import's counts for this file>}}`.
- Afterwards every imported row is compared with the copy again and the `v_chk_*` views are run; any difference
  stops the re-import (`REIMPORT_MISMATCH`, `CHECK_FAILED`).

### D15b. Snapshot order (amendment, confirmed 2026-12-09, issue #110)

The identity says which Money file a staging file came from, not which version of it. Re-importing an older
snapshot of the same file would roll the book back, so each Money import records when its source was saved and a
re-import refuses an older one.

- `import_run.source_saved_at_ms` is the Money file's modification time (staging's `meta.source_mtime`, whole
  seconds) and `source_extracted_at_ms` is staging's `meta.extracted_at`. The first import and every re-import
  record both. Runs before V5 have neither.
- The file is uploaded, and the server's copy of it would carry the time of the upload. The web page sends the
  file's own time (`File.lastModified`) with it (`lastModified`, epoch milliseconds, required), and the server sets
  its copy's modification time to that before extracting, so staging's `source_mtime` is when Money saved the file.
- A re-import whose saved time is earlier than the last done Money import's (the latest by id) is refused
  (`SOURCE_OLDER`). An equal time is allowed: the same snapshot again changes nothing. A last run with no saved time
  (one before V5) is not compared.
- A staging file whose saved time is later than its extraction time is refused, on a first import or a re-import
  (`SOURCE_TIME_FUTURE`). The server runs the extraction, so the file's time is ahead of the server's clock, and
  recording it would make every correct later save look older. A staging file without either time is refused
  (`SOURCE_TIME_MISSING`).
- The saved time comes from the clock of the PC that saved the file. It guards against a mistake (an old copy or an
  old extract chosen by accident), not proof of order, and it can be wrong: a file copied back from a backup with
  its old time kept, a clock set back when Money saved, or a time recorded while a clock was ahead (so every correct
  save since looks older). The user then confirms in the request (`confirmOlder`) that the older snapshot is to be
  imported, and the re-import goes ahead as any other. The run records its own saved time, and the next re-import
  is compared with that one, so confirming once also clears a bad time recorded earlier. `SOURCE_TIME_FUTURE` and
  `SOURCE_TIME_MISSING` cannot be confirmed past: the fix is the clock, then a new save in Money.
- Not verified on a real file: whether Money's own restore of a backup writes a file with the time of the restore.
  That is expected, as it writes the file anew; then a restore is simply newer and needs no confirmation.
- The times are not logged or returned; a refusal carries its reason code only.

### Security review of the least certain decisions

| Decision | Change? | Why |
|---|---|---|
| D1 transfers at the split line | No | No sensitive data involved |
| D3 investment detail table | No | No sensitive data involved |
| D7 keys | No, with a note | UUIDv7 embeds the creation time. That is acceptable: the export is encrypted and the file can be. Exports refer by `uid`, so integer ids never leave the book |
| D8 opening balance as a transaction | No | No sensitive data involved |

### D14. Crypto and quantity and price precision

| Option | For | Against |
|---|---|---|
| A. Crypto out of v1, scales unchanged (`_e6`, `_micros`) | No change now | Adding later means re-scaling every quantity and price column, the import mapping, the API and the web code |
| B. Crypto as currencies (accounts in BTC) | A wallet looks like a bank account | `_cents` would need 8 decimals for BTC and 18 for ETH (wei overflows 64 bits at 9.2 ETH); gains, lots and tax reports would not apply |
| **C. Crypto as securities in investment accounts; finer scales now** | Holdings, lots, gains and prices work as for shares, priced in a fiat currency; currencies stay fiat (`minor_units` 0–4) | Quantities need 8 decimals (1 satoshi); prices of small coins need more than 6 (a price of 0.000012 keeps 2 significant figures in micros). Both scales change from staging's |

**Decided: C.** Quantities are `_e8` (1 satoshi; the largest quantity is about 92 billion units), prices `_e10`
(the largest price is about 920 million per unit). `security.kind` gains `crypto`. Coins with more than 8 decimals
(ETH has 18) are rounded to 8; the dust is below any exchange's minimum. The import multiplies staging quantities
by 100 and prices by 10,000, so nothing is lost.

### D16. Default account group per kind (confirmed 2026-12-10, issue #55)

V1 did not store which group each account kind defaults to: `Seed.accountGroups` returned the seed file's mapping to
the code making the book. But every Money import needs it, not only the first: a re-import files the accounts new in
Money under their kind's group. Once the book was made there was nowhere to get the mapping (the seed method inserts
the groups, so it cannot run again), matching seed names to groups fails once a user renames one, and a mapping kept
from book creation names a deleted group's id, which fails the re-import's insert.

| Option | For | Against |
|---|---|---|
| A. Code-side only (V1) | No schema | The problems above; a re-import files new accounts differently from the first import |
| B. A kinds list column on `account_group` | One table | A list in a column; a trigger is needed so two groups cannot claim one kind |
| **C. Table `account_kind_default (kind PK, account_group_id)`** | One default per kind by the key alone; the link is by id, so a rename keeps it | One more small table |
| D. Derive it (the group most accounts of the kind are in) | No schema | A new book has groups but no accounts; a guess the user cannot see or change |
| E. A JSON setting on `book` | No table | As B, and no foreign key |

**Decided: C, `ON DELETE CASCADE`.** Deleting a group deletes its defaults, and new accounts of those kinds then
have no group (shown under the kind's heading), the meaning a null group already has. `SET NULL` (the section 1
rule for references that are not history) would give two ways to say "no default"; `RESTRICT` would make a group
that is a default impossible to delete without editing the defaults first. `Seed.accountGroups` writes the rows; the
import reads them from the book (the re-import copies them into its scratch book with the groups), so it no longer
takes the mapping as a parameter. An account-group editor and the new-account form read and write the same table.
V7 adds no rows to a book made before it: there had been no release and there were no existing books (confirmed
2026-12-10), and matching seed names to groups is unsafe once a group can be renamed.

Since #172, `BookSetup.create` no longer returns the kind-to-group map: new accounts, imported or made in the app,
take their group from `account_kind_default`, so a second copy of the mapping in memory would have no reader.

### D17. The first user and their settings (confirmed 2026-12-10, issue #172)

A book needs an `app_user` and a `user_setting` row (locale, financial-year start, first day of week) before
per-user settings can be read. The question was whether making the book (`BookSetup.create`) owns the first user, or
whether the user is made when they first use the book.

| Option | For | Against |
|---|---|---|
| A. `BookSetup.create` inserts a `local` user and settings in its transaction | One place; a book set up empty always has a user | A Money import makes its book without `BookSetup`, so it would need the same step; with login, users come from sign-in subjects that book creation does not know, so `local` would later have to be reconciled |
| **B. On first use: an idempotent ensure step** | Covers every way a book is made (empty, Money import, an existing file); the same step serves login later, at a user's first sign-in | The step must run before anything reads settings |

**Decided: B.** `Users.ensure(subject, display name, locale)` inserts the `app_user` row and its `user_setting` row
if either is missing, in one transaction, and never changes existing rows. The server ensures the user with subject `local` (display
name `local`) every time it opens a book, standalone or server, with the machine's default locale. In v0.1, which had
no login in either mode, the household shared that user. In server mode each user is now ensured with their subject at
their first sign-in, or at their first request once the book is unlocked (issue #437). Their settings then start as a
copy of the `local` user's (its forecast accounts and Home page panels included), so a household keeps what it had chosen; `local` itself stays for standalone, and nobody is
it on a server. `BookSetup.create` makes no user.

Settings defaults for a new user come from the locale, reduced to language, script and region (`en` when it names
no language):

| Setting | Default |
|---|---|
| `locale` | the reduced tag, e.g. `en-AU` |
| `first_day_of_week` | the locale's CLDR week data (`WeekFields`), e.g. 1 for `en-AU`, 7 for `en-US` |
| `fy_start_month`, `fy_start_day` | by region: AU 1 July, NZ 1 April, GB 6 April; any other region, or none, 1 January |

The user changes any of them in the app; later starts with another machine locale do not overwrite them.

### D18. Encrypting the book on disk (issue #265)

Today the book is a plain SQLite file. Owner-only permissions are its only protection, so anyone who can read the
user's files, a backup or a stolen disk can read every transaction. Importing a password-protected Money file
therefore leaves the history less protected than it was in Money. This decision adds whole-file encryption.
D12 kept the option open, and D11 already describes the key scheme.

Status: the four choices marked **Confirmed** were made by the user on 2026-12-12. The rest are recommendations
that the user confirms in review of this PR. Nothing here is built yet; the build issues are listed at the end.

**Words used here.** The *data key* is 32 random bytes that SQLite encrypts the book with. A *wrap* is the data key
encrypted under another key (D11). A key derived from a password unwraps it, so the password itself is never the
book's key. The *key file* holds the wraps.

#### D18.1 Driver (Confirmed: sqlite-jdbc-crypt)

| Option | For | Against |
|---|---|---|
| **`io.github.willena:sqlite-jdbc` (sqlite-jdbc-crypt)** | A fork of xerial with the same API and `org.sqlite` classes, so jOOQ (dialect `SQLITE`) and Flyway (`jdbc:sqlite:` URLs) work unchanged; the non-blocking CI job `sqlite-crypt` already runs the server build and tests on it, and is green. Built on SQLite3 Multiple Ciphers, which reads and writes the SQLCipher 4 format. Apache-2.0 | One maintainer, who also builds the native binaries. Releases come in bursts: the last was 3.53.4.0 on 2026-07-26, while xerial is at 3.55.0.0 (2026-12-09), so a SQLite security fix can wait months |
| Our own build of SQLCipher Community (BSD) inside a xerial build | We decide how fast fixes ship | We own native builds for Windows, macOS and Linux on x64 and ARM, permanently |
| Zetetic's SQLCipher for Java | Official; supported; prompt with fixes | Commercial licence: awkward for an MIT project that anyone may build |

How it is used:
- **One driver for every book.** Once encryption ships, the server depends on sqlite-jdbc-crypt instead of xerial,
  for both plain and encrypted books. A plain book opens without a key exactly as before. The `sqlite-crypt` CI
  job becomes the main build, and a non-blocking job keeps running the tests on xerial, so we can fall back.
- **File format: SQLCipher 4** (`cipher=sqlcipher`, `legacy=4`: AES-256-CBC, HMAC-SHA512, 4 KiB pages), not the
  library's default ChaCha20. The format is open and widely supported, so the user can open their book with
  SQLCipher's own CLI or DB Browser for SQLite, using the recovery key, without the app. A CI test proves this both
  ways.
- **A raw key.** The data key is passed as a 256-bit raw key (`x'…'`). That skips SQLCipher's slow PBKDF2
  (256,000 iterations) for the page key; only its short derivation of the HMAC key remains. Argon2id has already done
  the slow work once, at unlock. A passphrase key would cost about 0.2 s on every new connection.
- **The key never goes into a URL or into logged SQL.** It is set through the driver's config or `PRAGMA key` as
  the connection's first statement, only in `ConnectionFactory`. A driver error raised by that statement is
  reported by type only (`docs/privacy-and-logging.md`), as every error already is.
  - *Built (#270): through the driver's config.* The driver reads its config again for every connection and runs
    `select 1 from sqlite_master` before any statement of ours, so a `PRAGMA key` of our own cannot come first. Its
    config (properties `cipher=sqlcipher`, `legacy=4`, `key=x'<hex>'`) makes the driver itself run the cipher
    pragmas and then `PRAGMA key` as the first statements, on a plain JDBC `Statement`. `ConnectionFactory` holds
    the data key as bytes, builds the properties afresh for each connection and zeroes the key when the book closes,
    even when the close's checkpoint fails (the WAL, encrypted too, is replayed at the next open).
    Any error while opening an encrypted connection becomes a `KeyedOpenException` with the SQLite result code only
    (26, `SQLITE_NOTADB`, for a wrong key), no message and no cause. Each connection checks `PRAGMA cipher`, so a
    driver without the cipher (xerial's) refuses an encrypted book instead of writing it in plain form.
  - *Key text (decided by the user on 2026-12-22, issue #282): blanked once the connection is open.* The driver would
    keep the key's hex text, as a Java `String`, in each open connection's config for that connection's life. It
    reads it only while opening, so `ConnectionFactory` overwrites it, through the driver's public API, before the
    connection is used. `BookEncryptionTest` checks that no `String` the driver holds has the key. *Limit, accepted:*
    Java cannot zero a `String`, so the text made for each opening, and for a re-key's `VACUUM INTO`, and the
    driver's byte copies of those statements stay on the heap, unreferenced, until their memory is reused. Avoiding
    that would mean patching and maintaining the driver, which is not worth it while the key's 32 bytes are in
    memory anyway (D18.4).
- **Every book connection sets `PRAGMA temp_store = MEMORY`**, encrypted or not (D18.7). Every connection,
  Flyway's included, already comes from `ConnectionFactory`, so this is one place too.
- **Claims proved on this driver** (build issue 1, #270), by `BookEncryptionTest` on synthetic data, with
  sqlite-jdbc-crypt 3.53.4.0 (SQLite3 Multiple Ciphers 2.4.0) and SQLCipher's CLI 4.5.6 community:
  - **The raw-key form opens in SQLCipher's CLI, both ways.** A book the app wrote opens in `sqlcipher` with
    `PRAGMA key = "x'<64 hex digits>'"`, and a file that CLI wrote with that key opens in the app. CI's build job
    installs the CLI and requires the test; elsewhere it is skipped when the CLI is missing.
  - **WAL frames are encrypted.** A canary written while another connection holds the book open (so it stays in
    the WAL) is not in the raw bytes of the book, its `-wal` or its `-shm`. The same steps on a plain book do show it
    in the `-wal`. An encrypted file does not begin with `SQLite format 3\0`.
  - **`VACUUM INTO '<path>'` writes the copy with the main database's cipher and key**, and the copy keeps the
    **same salt** (its first 16 bytes equal the source's). The copy is in journal mode `DELETE`. A backup made this
    way therefore opens with the same key and the same key file (D18.2).
  - **`sqlcipher_export` is not offered** (no such function). **`VACUUM INTO` with URI parameters is the
    copy-with-a-new-key mechanism:** `VACUUM INTO 'file:///<percent-encoded path>?cipher=sqlcipher&legacy=4&key=x%27<hex>%27'`
    writes an encrypted copy under the new key, from an encrypted book (rotation) or a plain one (encrypting an
    existing book), and `VACUUM INTO 'file:///<path>?key='` (an empty key) writes a plain copy (removing
    encryption). The re-key works through a read-only connection to the closed book, as D18.6 step 3 makes it.
    Every copy is left in journal mode `DELETE`, with no `-wal`, which is what D18.6 step 4 wants. The path must be
    percent-encoded as a URI, and the statement holds the key, so it is never logged. `VACUUM INTO` makes the file
    with the process's default mode; SQLite also accepts an existing empty file as the target, which is how D18.6
    can make the copy owner-only first (from SQLite's documentation, not yet tested here). `ATTACH … KEY`
    also writes an encrypted attached file, but without an export function it would mean copying table by table, so
    it is not used.
  - A wrong key fails at open with `SQLITE_NOTADB` (26), as D18.2 expects for a key file that belongs to another
    book.
- **Performance** (D18.11): the numbers are in the PR of #270; `server/perf/run.sh` runs the check again.
- **If the fork falls behind on a SQLite security fix that affects us**, we build the fork ourselves from its
  Apache-2.0 sources. That decision is made when it happens; nothing outside `ConnectionFactory` changes.

#### D18.2 Keys and the key file

- **Data key:** 32 bytes from `SecureRandom`, made when the book is encrypted. It never changes, except in a
  rotation (D18.6).
- **Password key:** Argon2id (RFC 9106) over the password, as UTF-8 after NFC normalisation, so the same characters
  typed on any OS give the same key. The salt is 16 random bytes per wrap. Initial parameters: memory 64 MiB,
  3 iterations, parallelism 4 (RFC 9106's second recommended option). The build issue checks that this takes
  under about 1 s on a modest PC, lowering the memory if it does not. The parameters are stored in each wrap, so
  raising them later takes effect at the next password change. Library: Bouncy Castle's
  `Argon2BytesGenerator`: pure Java with no natives, and `bcprov-jdk18on` is already in the build through
  jackcess-encrypt.
- **Wrap:** AES-256-GCM from the JDK, with a 12-byte random nonce. The associated data is the key-file format
  version, the holder and the data key's `file_key_id` (16 random bytes, made with the data key; not D11's `key_id`,
  which names the account-number key), so a wrap cannot be
  moved to another holder or another key. A wrong password fails GCM's check before SQLite is touched. The wraps are
  bound to the data key, not to the file. A backup or a `VACUUM INTO` copy made with the same key (which may have a
  new SQLCipher salt) therefore opens with the same key file.
- **This is D11's `book_key_wrap` format** (holder, KDF name and parameters, salt, nonce, wrapped key), with the
  same KDF. The book's file key and D11's account-number key differ only in where their wraps are kept.
- **The wraps are kept outside the book**, because they are needed before the book can be opened. They go in the
  key file `<book file name>.keys`, beside the book. It is JSON: format version, `file_key_id`, and the wraps. A key
  file that belongs to another book unwraps a key that SQLite then rejects (`SQLITE_NOTADB`): that is reported as
  `BOOK_KEY_FILE_INVALID`, since the password has already passed GCM's check. A damaged book gives the same error.
  Telling the two apart is not possible without the right key, and the next step is the same either way: the
  recovery key, which then shows whether the book itself is readable. Build issue 2 tests both cases. It is written owner-only, to a temporary name,
  then fsynced and renamed over the old one, so it is never half-written.
- **Holders:** one `password` wrap in v0.2, then one for each user who turns it on in server mode (D18.5), and
  optionally one `machine` wrap (D18.5). The recovery key needs no wrap (D18.3). A user's holder is a uid of their
  account's own, an opaque string kept in `sign-in.json` (`holder`), so the key file does not say whose wrap it is. It
  is not their `app_user.uid`: the book cannot be read while it is locked, and an account made again with the same name
  keeps that row but must not match the wrap of the one before. The key file never refers to an integer id.
- *Built (#271)* in `server/.../book`: `PasswordKey` (Argon2id), `KeyFile` (the wraps and the file), `RecoveryKey`
  (D18.3's text forms) and `BookUnlock` (password, machine key or recovery key to an open `Book`). Library code
  only: the routes and screens are build issues 3 and 4.
  - **Argon2id timing, measured** with `Argon2Timing` from the server jar (`server/README.md`, Timing the
    password key), which reports the first derivation in a fresh JVM (what a person waits for at unlock), the
    median of the rest and a verdict against the 1 s bar. Bouncy Castle 1.86 runs the lanes on one thread, so
    single-core speed and memory bandwidth decide the time, not the number of cores.
    - **Modest PC:** an Intel Core i3-5010U (2015 laptop class: 2 cores, 4 threads, 2.1 GHz, no turbo) with
      6 GB of DDR3L, on Linux, Temurin 25 JRE, heap 1454 MiB. Three runs of five: first derivation 607, 550 and
      581 ms; median of the rest 379, 358 and 372 ms. Verdict `UNDER_ONE_SECOND` each time.
    - **Cloud container** (4-core Xeon at 2.3 GHz, JDK 25): first derivation 189 ms, median of the rest 122 ms.
    - **Decision:** the parameters stay at 64 MiB, t=3, p=4. The modest PC's unlock takes about 0.6 s, 40% under
      the bar.
  - **The file:** JSON, `{"format":1,"fileKeyId":…,"wraps":[…]}`, bytes in base64. A password or user wrap holds
    `holder`, `kdf` (`argon2id`), `memoryKib`, `iterations`, `parallelism`, `salt`, `nonce` and `wrappedKey` (the
    data key and GCM's 16-byte tag). The `machine` wrap has `kdf` `none`: the machine key is 32 random bytes and is
    the AES key itself, so it has no salt or parameters. The associated data is the format version (4 bytes, big
    endian) ‖ the holder (UTF-8) ‖ `file_key_id`. Reading is strict: an unknown or missing field, a duplicate
    holder, a wrong length or parameters out of range (memory up to 1 GiB, 1 to 64 passes, 1 to 16 lanes) make
    it `BOOK_KEY_FILE_INVALID`. So does a wrap whose memory is above the default's 64 MiB and over a quarter of
    the JVM's heap, checked before Argon2id allocates anything, so a damaged file cannot make unlock run out of
    memory. A cost up to the default is always derived: the app writes it, and a heap too small for it is too
    small for the app. One password key is made at a time in the whole process, whether for an unlock, a sign-in
    (#437) or a backup (`PasswordKey.MEMORY`), as that heap has room for one. The smallest supported heap is 128 MiB (`DefaultUnlockHeapTest` makes and unlocks a
    default-profile key file in a JVM with `-Xmx128m`); measured, it fits down to 80 MiB and runs out of memory
    at 72 MiB. No key file is `BOOK_KEY_FILE_NOT_FOUND` (checked without following links);
    something else at its name, such as a folder or a dangling link, is `BOOK_KEY_FILE_INVALID`. A file over 64 KiB is never read and never written.
  - **Writing:** `<book>.keys.tmp` is created new and owner-only (a file or link already there fails the write),
    written, fsynced, put in place as `<book>.keys` in one step and the folder fsynced (on POSIX; Windows cannot open
    a folder). There are two writes:
    - A **first write** (making a book) never replaces anything: the temporary file is hard-linked to the key file's
      name, which refuses one that is there (`BOOK_KEY_FILE_EXISTS`), and its own name is then dropped. A file system
      without hard links gets the claim that a new book gets (`Book.publishByClaim`). Setup and an import first set
      aside a key file found without its book, as a restore does (D13).
    - A **replacement** renames it over the old one, but only after reading the key file in place again and finding
      the `file_key_id` the change was made from. A missing, unreadable or other key file is refused
      (`BOOK_KEY_FILE_CHANGED`). A password change with the recovery key does not start from a key file: it replaces
      the readable one it finds, sets aside an unreadable one, and makes the first one if there is none.
    - Writes, a re-key's rename over the key file and the sweep below run one at a time in the process, and the
      book's lock (`BookLock`) keeps other processes out. A write publishes the temporary file only if it
      still holds the bytes it wrote, and deletes it after a failure only if it holds those or the first of them.
    - Any other failure before the new file is in place is `BOOK_KEY_FILE_WRITE_FAILED`, with the old key file
      unchanged; a failed folder fsync after it is `BOOK_KEY_FILE_SYNC_FAILED`, with the new one in place.
    - A leftover `.keys.tmp` is deleted at start (`BookStarter`) and logged as `book.key_file_leftover_deleted`, but
      only what a write could have left: a regular file, not a link, of at most 64 KiB. Anything else at that name is
      left alone and logged as `book.cleanup_failed`.
  - **Errors:** a wrong password or machine key, or no wrap for the holder, is `UNLOCK_FAILED`. A key the book
    refuses at open (SQLite 26 `SQLITE_NOTADB`, or 11 `SQLITE_CORRUPT`) is `BOOK_KEY_FILE_INVALID` when it came
    from the key file and `UNLOCK_FAILED` when it was a typed recovery key. Each is logged as
    `book.unlock_failed` with its reason only. These are `BookKeyException` reasons; build issue 3 maps them to
    the API's error codes.
  - **In memory:** the password arrives as bytes (`PasswordKey.utf8Nfc` encodes it without a `String` unless it
    needs normalising), and the password key, the unwrapped data key and the AES key object are zeroed after use.
    The JDK's `SecretKeySpec` cannot be destroyed, so the AES key is held in a class of our own that zeroes it;
    the cipher's own key schedule lasts until the cipher is collected, a limit of the JDK. Likewise, how Bouncy
    Castle's Argon2id clears its internal copies and working memory is the library's, not ours to control. A typed recovery key is read from whatever `CharSequence` the caller passes: a
    `CharBuffer` over a `char[]` it then zeroes avoids a `String`.
- **D11's account-number key** in an encrypted book is wrapped by the file's data key, inside the book, in
  `book_key_wrap` with the new holder value `book`. Unlocking the book then unlocks the numbers, and one recovery key
  covers both. D11's own password and recovery wraps of that key are used only in a plain book.
  - Encrypting a book replaces them with the one `book` wrap, inside the copy.
  - Removing encryption replaces the `book` wrap with D11's password wrap (from the password just typed) and a new
    D11 recovery wrap, inside the copy. The new recovery key for the numbers is shown once, as D11 describes.
  - Rotating the data key re-wraps the `book` row under the new data key, inside the copy, before it is verified.
  - **Schema:** `book_key_wrap.holder` gains the value `book`. This is a future migration, in the same migration as
    D11's `book_key` and `book_key_wrap` tables, whichever of D11's encryption and D18 is built first. Whole-file
    encryption alone needs no table.

#### D18.3 Recovery (Confirmed: the recovery key is the data key)

| Option | For | Against |
|---|---|---|
| **The recovery key is the data key itself** | Opens the book even when the key file is lost, for example when only the book file was copied to a new PC or restored from a backup; it can be shown again at any time while the book is unlocked | Revoking a leaked recovery key means rotating the data key: the book is re-encrypted (D18.6), which takes seconds and should be rare |
| A separate random key with its own wrap (D11 as first written) | Revoked by deleting one wrap | It lives in the key file too, so if the key file is lost the recovery key cannot help, and the book is lost |

- **Format:** the 32 bytes in Crockford base32 (no I, L, O or U), with a 4-character checksum so that a typing error
  is caught before an unlock is tried. It is shown in groups of four.
  - *Built (#271), `RecoveryKey`:* the 256 bits and 4 zero bits as 52 characters, then 4 checksum characters: 56
    characters, shown as 14 groups of four joined by `-`. The checksum is a CRC over the 260 data bits with the
    polynomial x²⁰ + x³ + 1, which catches every error within 20 consecutive bits of the 280, so every mistyped
    character and every swap of two neighbouring characters, anywhere (`RECOVERY_KEY_INVALID`); the tests try
    them all for one key. Reading accepts any case, spaces and hyphens, and reads I and L as 1 and O as 0. The hex
    form is the 64 lowercase digits.
- **When it is shown:** when the book is encrypted. Before the book is used, the user confirms they have saved it by
  typing back its last group (`RECOVERY_NOT_CONFIRMED` otherwise). The screen offers a printable page and a text
  download. The recovery key is never logged, never stored by the app and never in an error. *Settings → Show
  recovery key* shows it again, after the password is typed again, while the book is unlocked.
- **How it travels.** Only ever in the body of a `POST` response (setup, encrypt, rotate, the import's claim below,
  *Show recovery key*), sent `Cache-Control: no-store`, and only over TLS or loopback (D18.5). Never in a URL, a
  query string or a `GET`. Never kept in the `import_run` row, the import status, or anything the web polls or the
  WebSocket pushes.
- **After an import that makes the book** (D18.10), the run happens in the background, so the key cannot be in the
  import's own response. The import's `POST` returns a random *claim token*, held only by the browser that started
  it. When the run has made the book, the server keeps the recovery key in memory, and the import status says only
  `recoveryKeyPending: true`. The browser then calls `POST /api/book/recovery-key/claim` with the claim token and gets
  the key in the response body. It may claim again until the user confirms (a lost response is not fatal). The
  confirmation, *Lock now*, or the server stopping drops the key from memory and voids the claim token. After that, *Show recovery key* (password typed
  again) is the only way to see it.
  - The claim token is 32 bytes from `SecureRandom`. It is returned only in the import's `POST` body, sent
    `no-store`, and the web keeps it in component state only, under the same rule as the key below. The server
    compares it in constant time; it is good for that one book only.
  - The server holds the pending key in a byte array, which it zeroes on confirmation or at stop, never in a
    `String`. The token is dropped at the same moment.
  - Claiming and confirming apply only when the import made an encrypted book. With *No password* the book is plain,
    there is no key to claim, and the register opens at once (with the plain-book notice, D18.9).
  - *Built (#266), D18.10:* one difference. `recoveryKeyPending` is part of the book's state (`GET /api/book/state` and
    the WebSocket's book message), not of the import's status, because it outlives the run, *Lock now* and a restart.
- **Where the web keeps it.** In component state only: not in the query cache, not in
  `localStorage`, not in the service worker. The text download is made in the browser from that state (a `Blob`),
  under the fixed name `money-redux-recovery-key.txt`, never the book's name.
- **Unlocking with it:** it opens the book directly, then the user sets a new password, which writes a new key
  file. It also opens the book in SQLCipher's CLI or DB Browser for SQLite, which take the key in hex
  (`PRAGMA key = "x'<64 hex digits>'"`). *Show recovery key* also gives that hex form, under *Open the book in
  another program*, and the CI proof uses it.
- **With neither the password nor the recovery key, the book is lost.** No one can open it, the project included.
  The setup screen, the recovery-key screen and the unlock screen's "Forgot password?" all say so in those words.
- This changes D11's "Forgotten password" row for the file key; D11's table gets a note pointing here.
- *Built (#292)* in the web: after an unlock with the recovery key, the window that sent it asks for a new password
  before it shows the book, and sets it with `POST /api/book/password` and that key, which it holds in memory until
  then. *Later* skips the step and leaves a notice until the book is next locked or the password is changed in any window:
  the book's state carries `passwordChanges`, which counts the changes since the server started, and is pushed to
  every window when it moves.

#### D18.4 Standalone unlock

> **With several books** (`docs/architecture.md`, Several books; built in issue #612), everything here is per book: each has its own state, `stateNumber` and lock, and a
> window hears only of its own. Standalone has one book open at a time. *Lock now* keeps the book and asks for its password;
> closing it leaves the book and shows the list. A closed book has no data key in memory.

- **The server starts locked.** At launch it takes the instance lock, binds loopback and opens the window as today,
  but does not open the book. While locked, the server serves the static UI and only `GET /api/book/state`,
  `POST /api/book/unlock` and the setup endpoints (D18.9). Every other route answers 423
  `BOOK_LOCKED`. The standalone guard (token cookie, `Host`) applies as now.
- **A plain book that did not reopen** after a re-key or a restore is `LOCKED` with nothing to unlock it with (issue
  #313). The window offers to open it again (`POST /api/book/reopen`, which takes no secret and refuses an encrypted
  book) or to restore a backup in its place, and never asks for a password. One that then shows it is damaged becomes
  `DAMAGED`, as at a start (D13).
- **The WebSocket still connects while locked**, with the same guards, because the window tracker counts windows
  by their socket (Standalone lifetime): a user slow to type the password must not have the server stop under the
  unlock screen. While locked, the socket carries only state changes (`LOCKED`, `UNLOCKED`, `REKEYING`), never book
  data.
- **A window that misses a lock drops the book all the same** (issue #295). The book's state carries `stateNumber`,
  which the server increases on every change of state. A window that finds the book open under another number than the
  one it knew has missed it closing: it drops its data and makes its screens afresh, as when it sees the lock. The
  number starts at the time the server started, in milliseconds, so a restart moves it too. A window that has
  heard nothing for 10 seconds cannot tell whether the book was locked: it drops its data and shows no more of the book
  until the server sends the state again, so what was typed and not saved is lost, as on a lock. So that silence means
  something, the server sends every window `{"type":"alive"}` every 3 seconds, in every state (its pings do not reach a
  page's script). A window takes a socket silent for 7 seconds as dead and opens another, since a browser can report a
  lost connection minutes late.
- **The book's start-up work runs at unlock**, not at launch: Flyway's migrate, then `Users.ensure` (D17), before
  the first book route is served. A plain book does the same at launch, as today. Taking a backup before a
  migration is not part of this design.
- **The password is asked for in the app window**, on an unlock screen, before the API serves any book data. It
  travels over loopback to the server, which derives the password key, unwraps the data key, zeroes the password
  bytes and the password key, and opens the book.
- **In memory:** only the data key (32 bytes, in `ConnectionFactory`, which needs it for every new connection). It
  is held until the book closes: at shutdown (the last window closed, plus the grace period), on *Lock now*, or on
  a signal. It is then zeroed. The key's text, which the driver needs to open a connection, is dropped as soon as
  the connection is open (D18.1). The password, a typed recovery key and a typed machine key arrive as JSON strings,
  and so cannot be zeroed. None is kept past the request. The server copies each into a byte array that it does
  zero. With *Use the same password* at import (D18.10), the Money password serves both purposes within the import
  request and its run, and neither is kept after that. The book's pooled connections (up to four idle, D18.11)
  also hold what the driver derived from the key, and their page caches hold decrypted pages, up to 64 MiB each,
  in native memory. Closing the book closes the pool with the key, so both last exactly as long as the key does.
  Java cannot pin memory, so the
  key may reach swap or a hibernation file; the docs recommend full-disk encryption for that, and say so.
- **No automatic lock on idle in v0.2.** The server already stops when the windows close. *Lock now* (in the user
  menu) closes the book, drops the key and shows the unlock screen in every window. An idle timer can be a later
  setting.
- **A second launch** finds the running instance through the lock file, as today, and opens a window, which shows
  whatever state the server is in: unlocked (no password asked again: the launch code already proves it is the
  same OS user) or locked (the unlock screen). The lock file holds no key material.
- **A reopened window says why it asked for no password** (issue #451). The server stays up, with the book unlocked,
  for the grace period after the last window closes, so closing and launching again finds it open. A launch that finds
  an encrypted book unlocked and no window connected lands the window on a marked address, and the window says once
  that the book was still unlocked, with *Lock now*.
- *Built (#272)* in `server/.../server`: `BookHolder` holds the book's state and the open book, and gates every
  book route behind a read lock (a lock or an unlock takes the write lock, so a book is never closed under a
  request); `BookHandler` serves the state, unlock, lock, setup and recovery-key routes; `BookStarter` starts
  `NO_BOOK` (no directory entry at the path; a link to nothing is not vacant), `LOCKED` (the file's first 16 bytes
  are not SQLite's plain header and its size is a whole number of 512-byte pages; any other size is `NOT_A_BOOK`),
  `DAMAGED` (a plain book too damaged to open, or no book: D13) or `UNLOCKED` (a plain book, opened as before). The
  secret routes read their JSON with a streaming parser into
  `char[]` (`SecretBody`, reading at most 8 KiB from the request), so the password and a typed recovery key are not
  a `String` there and are zeroed after use. The exception is a password not already in NFC: `PasswordKey.utf8Nfc`
  normalises it through a `String`, which cannot be zeroed (D18.2). *Lock now* waits for running requests (up to
  30 s, else `BOOK_BUSY`) and refuses while an import runs (`BOOK_BUSY`); the new state reaches every window even
  if closing the book reports an error. The socket's state message is `{"type":"book","state":…,"encrypted":…}`,
  sent in order with a new window's first message. Setup never writes a key file while a book file exists, keeps
  the key file when a book file was left, and a book it made that did not open is `LOCKED` (encrypted) or opened
  again by a second plain setup. *Show recovery key* checks the unwrapped key opens this book
  (`BOOK_KEY_FILE_INVALID` otherwise). The temp folder of imports is emptied at start, whether or not a book opens.
  Server mode refuses every secret route, plain setup and *Lock now* from a client that may not send a secret
  (`SECRET_NEEDS_TLS`, D18.5): a window that could not unlock again may not lock.
  `GET /api/book/state` says so in `secretsAllowed`; the screens then show that instead of asking for a password,
  and wait until it is known. Import news goes over the socket only while the last book state sent is `UNLOCKED`,
  and a state answer that a newer pushed state overtook is not applied.

#### D18.5 Server mode unlock (Confirmed: unlock in the browser, plus an optional machine key file)

> **With several books** (`docs/architecture.md`, Several books; decided in issue #494), "everyone who signs in" becomes everyone on the book's list. A sign-in unlocks
> at most the book that person used last, and `book-key-file` may hold a machine key for each of several books (built: issues #612 and #616).

- **Browser unlock (always available).** The server starts locked, exactly as standalone. Anyone who signs in sees the unlock screen; whoever knows the password unlocks the book for the household until the server
  stops. An unlocked book is open to everyone who signs in (#437). Encryption
  protects the file at rest, not a running server.
  - **Only over TLS or loopback, for every route that carries a secret.** A password or a key must not cross the LAN
    in clear, in a request or in a response. The rule covers unlock, setup, encrypt, remove encryption, change
    password, rotate, *Show recovery key*, the recovery-key claim, the machine key, every import of a Money
    file, and signing in, the first account and adding or removing one (#437). A request from a client that is not loopback, and that did not come through a proxy listed in
    `trusted-proxies` (Server mode access in `docs/architecture.md`; none by default) reporting
    `X-Forwarded-Proto: https`, is refused with 403 `SECRET_NEEDS_TLS`. The opt-out `allow-plain-secrets=true` is taken from the flag or the environment only
    (like `allow-shared-data-dir`), and while it is set the server logs a warning at every start. From a peer that is
    not a trusted proxy, `X-Forwarded-Proto` is ignored, as it already is for the Origin check, so a LAN client cannot
    forge its way past this rule.
  - **The hop from the proxy to the app.** The app serves plain HTTP and cannot see whether that hop is protected.
    The docs for `trusted-proxies` therefore say to list only a proxy on the same host (loopback, or a container
    network on that host). A proxy on another machine must reach the app over a protected link (a VPN or TLS between
    them), which is the operator's to provide. TLS in the app itself will let such a proxy connect over
    TLS, and `allow-plain-secrets` will go: decided in issue #279, not built yet (TLS in the app in
    `docs/architecture.md`).
- **Machine key file (optional, for unattended restarts).** `book-key-file` names a file that holds a *machine
  key*: 32 random bytes in base32, with its own `machine` wrap in the key file. It is never anyone's password. The
  user makes it after unlocking (*Settings → Machine key*, shown once, like the recovery key); deleting the wrap
  revokes it. The operator mounts it as a container secret. At start the server reads it, unwraps, and opens the
  book unlocked. The checks, made before it is read:
  - It must not be inside the data folder or beside any book in the list (a backup of one would then carry both): refused
    with `config.invalid` (`BOOK_KEY_FILE_IN_DATA_DIR`, `book-key-file`), never the path.
  - Group or others can write to it: refused (`BOOK_KEY_FILE_NOT_PRIVATE`).
  - Group or others can read it: the warning `server.book_key_file_readable`, not a refusal. Docker and Kubernetes
    mount secrets as 0444 or 0644, and inside the container there is one user.
  - If it does not unwrap, the server logs `book.unlock_failed` and starts locked; browser unlock still works.
  - *One file for several books (#616).* A file whose whole text is one key, however it is spaced or broken over lines, holds that
    key. Otherwise each line that is not blank is a key of its own. Lines that are not are counted
    (`server.book_key_file_lines_invalid`, with `MACHINE_KEY_INVALID` and the count, never the line) and the others are used. At
    start the file is read once. Each encrypted book tries the keys on its machine wrap, which costs nothing as there is no KDF:
    the one that opens it is its own, and that the others do not is no failure. A book that none opens logs
    `book.unlock_failed` once and starts locked. The keys are zeroed once every book has been tried.
  - The key itself is only ever in that file, never in an environment variable or a flag. Those show up in
    `docker inspect`, in process listings and in crash reports. The file's *path* is an ordinary setting
    (flag, `MONEYREDUX_BOOK_KEY_FILE` or `money-redux.properties`) and, like every path, is never logged.
  - The server reads the file again when the recovery key is replaced, so that the machine key keeps working (D18.6).
  - The key is read into a byte array, used to unwrap the data key, and zeroed. The importer (which the server calls
    in-process, through `MnyExtractor`) is given neither the machine key nor the book password.
  - The docs say plainly what it protects: a stolen backup or book file alone, not a stolen server with the
    secret on it.
- *Built (#273)* in `server/.../server`: `ServerGuard` marks a request that came through a trusted proxy reporting
  one `X-Forwarded-Proto`, `https` (any case); `BookHandler` lets a secret route through for a loopback client, such
  a request, or with `allow-plain-secrets`, and answers every other client 403 `SECRET_NEEDS_TLS`; the same rule
  gives `secretsAllowed`. Every import and the recovery key's claim and confirmation (#266) use the
  same rule. For an import into a book that exists (#345) it does not matter whether the Money file has a password: the
  server would know only after reading the upload, when the password had already crossed the network.
  `BOOK_KEY_FILE_MISSING` and `BOOK_KEY_FILE_INVALID` from any book route reach a client that is
  not loopback as 401 `UNLOCK_FAILED`. *Settings → Security → Machine key*: `GET /api/book/machine-key`
  (`present`), `POST /api/book/machine-key` (the password typed again; the new key in the body, `no-store`, never
  kept; any earlier machine wrap replaced) and `POST /api/book/machine-key/revoke` (the password typed again), both
  throttled like an unlock and logged as `book.machine_key_made` and `book.machine_key_revoked`. The machine key's
  text is the recovery key's form (`MachineKey`, Crockford base32 with its checksum, whitespace allowed), so a
  damaged file is caught before an unlock is tried. `MachineKeyFile.check` refuses the file at start
  (`config.invalid`, exit 2) when it is missing or not a regular file (`BOOK_KEY_FILE_UNUSABLE`, a reason added
  here), inside the data folder or the folder of a book in the list, as given or with links followed
  (`BOOK_KEY_FILE_IN_DATA_DIR`), or writable by group or others (`BOOK_KEY_FILE_NOT_PRIVATE`), and warns when they
  can read it. Contents that cannot be read or do not unwrap (`MACHINE_KEY_INVALID`, `UNLOCK_FAILED`) log
  `book.unlock_failed`, and the server starts locked.
- **How this fits with sign-in (#126).** Unlocking the book and signing in are separate. #126 chose local accounts
  first, then OIDC as an option (`docs/architecture.md`, Sign-in). Each local user can get their own wrap of the data
  key, from their own password (the D11 "several users" row), so that the first sign-in after a restart also unlocks
  the book. Users who sign in with OIDC never give the app a password, so they unlock with the book password or rely
  on the machine key (built, #438; the sign-in, unlock and People screens say so). Credentials stay in
  their separate server file (open question 4); the wraps stay in the key file.
- *Built (#506): a user's own wrap.*
  - **Offered, never made by itself.** *Settings → People → Unlock the book when you sign in* takes the user's own
    password and the book's (`POST /api/users/book-unlock`; `GET` says whether it is on). Made without asking, at a
    sign-in with the book open, a wrap would let everyone with an account unlock the book although nobody gave them its
    password, and the book's file would be only as strong as the weakest sign-in password.
  - **A sign-in with a wrap unlocks a locked book**, for everyone, as any unlock does: after a restart, and after
    *Lock now* too. If the wrap does not open the book, the reason is logged (`book.unlock_failed`), the sign-in still
    succeeds and the unlock screen asks for the book's password. Without a wrap nothing is tried. A wrong sign-in
    password never reaches the key file, and is throttled as a sign-in.
  - **The wrap follows the account.** Removing the account removes it; changing the password makes it again from the new
    one, with the book open or locked, as the old password gives the data key; turning it off
    (`POST /api/users/book-unlock/off`) needs the user's own password. The key file is written first: if that fails,
    the account stays as it was (500), and if the account's file then cannot be written, the key file is put back. A
    wrap that the user's password does not open goes at the next change of password. A key file that cannot be read
    does not stop a change to an account, so that someone can still be removed; turning it off then answers 500,
    as the wrap may still be there; the log says why. While a restore or a re-key holds the book for over 10
    seconds these answer 409 `BOOK_BUSY`. Turning it on also removes the wraps of accounts that no longer exist, which
    deleting `sign-in.json` leaves behind.
  - **The book's own changes.** Changing the book's password with the current one keeps the wraps. Changing it with the
    recovery key, replacing the recovery key (D18.6) and removing encryption drop them all, and each user turns it on
    again; the screens for the first two say so first.
  - **Offline guessing.** Whoever has the book and its key file can guess at a user's sign-in password as at the book's,
    with Argon2id at the same cost, and the screen says so before it is turned on. A backup leaves the users' wraps out
    of its copy of the key file, so a restore turns it off: a backup is kept for years, and would keep the wrap of
    someone removed since, or of a password replaced since. A copy of the data folder made by other means holds them, as
    do the key files of the books a restore keeps (D13) and those set aside (`.keys.unused`). It also holds
    `sign-in.json`, whose hashes can be guessed at in the same way.
  - Logged as `book.sign_in_unlock_on` and `book.sign_in_unlock_off`, without saying whose. A sign-in never fails
    because the book cannot be opened or served: the book stays locked and the reason is logged by type
    (`book.sign_in_unlock_failed`, or the book's own event).
  - **Next (decided by the user on 2026-12-25, issue #586): one password each.** On a server the book is to have no
    password of its own: its key is wrapped only in the sign-in passwords of the people who may open it, which then need
    a minimum length, with the recovery key as the fallback. Until that is built the book keeps its own password, and
    this is how a sign-in password is added beside it.

#### D18.6 Encrypting an existing book, removing encryption, rotating the key

**Encrypt this book** (Settings, or offered at import: D18.10) is a one-time copy into a new file. It is never an
in-place change.
1. The user sets a password and confirms the recovery key (D18.3). The server makes the data key and wraps.
2. The book enters state `REKEYING`: new requests get 423 `BOOK_LOCKED`, and running work (an import) must finish
   first, else 409 `CONFLICT`. The WAL is checkpointed (`TRUNCATE`) and every connection is closed, so no `-wal`
   or `-shm` file remains. Flyway and `Users.ensure` are not re-run: the content does not change.
3. The book is copied, encrypted, into `<book>.rekey`, created owner-only, through a read-only connection to the
   old book. The mechanism, proved on the driver (D18.1, #270), is `VACUUM INTO` with the cipher and key as the
   target's URI parameters (`sqlcipher_export` is not offered); removing encryption uses an empty `key=`. Inside the
   copy, D11's account-number wraps
   are replaced as D18.2 says. That SQL text holds the key, so it is
   never logged, and its errors are reported by type only.
4. Verify: open `<book>.rekey` with the key in `journal_mode = DELETE` (so the copy never has a WAL), run
   `PRAGMA integrity_check`, and compare with the old book, which is opened read-only again for this:
   - every table's row count, and the `v_chk_*` views, must be equal, except `book_key_wrap`;
   - `book_key_wrap`, only when the old book has D11's account-number key, must hold exactly the rows the change
     is meant to produce (D18.2): one `book` row after encrypting or rotating, D11's password and recovery rows
     after removing encryption, and they must unwrap the same account-number key as before. A book without that key
     has no rows there before or after, and nothing more is checked.

   Then every connection to the copy is closed, and the swap checks that no `<book>.rekey-wal` exists. Any
   difference: delete the copy, reopen the old book unchanged, and report `BOOK_REKEY_FAILED`.
5. Swap, in this order, with an fsync of each file and of the folder after each rename:
   1. write the new wraps to `<book>.keys.new`;
   2. rename `<book>.rekey` over the book (`ATOMIC_MOVE`, same folder). A restore over a book first gives that book and
      its key file the names they are kept under (D13), and moves a locked book's `-wal` with it: left behind, SQLite
      would replay it into the new book;
   3. rename `<book>.keys.new` over `<book>.keys`. When removing encryption, delete `<book>.keys` instead (there is no
      `.keys.new`).

   **If the folder's fsync after step 5.2 fails, the swap stops before step 5.3** (#316). A power cut could otherwise
   keep the key file's change but lose the book's rename, and the old book would come back beside a key file that does
   not open it. Stopping keeps `<book>.keys` as it was and `<book>.keys.new` beside it, so a start finds either book
   with what it needs: the new book and `<book>.keys.new`, or, if the rename was lost, `<book>.rekey`, the old book and
   its own key file. The app goes on with the new book, as when step 5.3 itself fails. A swap with no key file to
   change (one plain book restored over another, or into an empty place) has nothing to stop. A restore into an
   empty place (D13) also keeps the second name, `<book>.rekey`, until the book's own name is durable; on a file system
   without hard links the copy was renamed (`Book.publishByClaim`), so there is no second name to keep.

   Only an encrypted book has a key file. When the old book is plain, or there was none, a file at `<book>.keys` is
   not its own (one copied there while the app runs, say), so it is never replaced or deleted (#429): it is set aside
   as `<book>.keys.unused`, with the same warning as at start, just before step 5.2, so that a crash after it cannot
   lose the file; and again in step 5.3 if one appeared in between, where `<book>.keys.new` takes the name only while
   it is free.

   Then reopen the book.
6. Tell the user plainly. The rename in step 5 replaced the plain book's name, but not its blocks on the disk:
   *the old unencrypted book is gone from the folder, but its contents, and those of its old journal and WAL files,
   may remain on the disk until overwritten (no app can wipe an SSD or a copy-on-write file system), and backups or
   copies made before today are still unencrypted.* The screen suggests full-disk encryption and replacing old
   backups. The app does not pretend to wipe anything.

**Crash recovery at start**, decided by the file itself (a plain SQLite file begins with `SQLite format 3\0`; an
encrypted one does not). When the app alone crashed, the book's rename may still not be durable, so recovery follows the
rule of step 5 too: it fsyncs the folder before it changes a key file or removes a second name, and if that fails it
leaves everything for the next start or unlock:
- `<book>.rekey` is the book itself, by a second hard link: the crash came while a restore with no book (D13) took the
  book's name. Remove the second name, and go on with the cases below.
- A kept book (D13) is the book itself, by a second hard link: the crash came before a restore's step 5.2. Give the book
  back a `-wal` that was moved, remove the second names, and go on with the cases below. An unlock tries this again, and
  is refused while it fails, since it would open the book without its log.
- `<book>.rekey` is still there: the crash came before step 5.2. Delete it, its `-wal` and `-shm`, and any
  `<book>.keys.new`. The old book and key file are in use, unchanged.
- No `<book>.rekey`, but `<book>.keys.new` is there and the book is encrypted: the crash came between 5.2 and 5.3.
  Finish step 5.3, over the old book's key file if there is one. A file that was not the old book's was set aside before
  5.2; one put there after 5.2 and before this start cannot be told from the old book's, and is replaced.
- No `<book>.rekey`, and the book is plain but has a key file (removing encryption, crash after 5.2), or a
  `<book>.keys.new` that should not be there: rename it to `<book>.keys.unused`, never delete it, and log the
  warning `book.key_file_unused`.
- An encrypted book with no key file: the unlock screen asks for the recovery key (`BOOK_KEY_FILE_MISSING`).

Each case is an acceptance test of build issue 5.

**Remove encryption** is allowed. It is the user's data, and they may want other tools to read it. It needs the
password typed again and a plain warning, and it uses the same steps in reverse; the key file is deleted last.
The warning says that removing encryption writes the book's contents to the disk in plain form from its first step.
If the removal fails or is interrupted before the swap (step 5.2), the encrypted book stays in use, but the abandoned
plain copy's bytes may remain on the disk, as step 6 says for the old plain book. If it is interrupted after the
swap, the plain book has already replaced the encrypted one: crash recovery keeps it and sets the leftover key file
aside, so the removal is complete.
*Recommended; confirm in review.*

**Rotate the data key** (*Settings → Replace recovery key*, for a recovery key that may have been seen) uses the same
copy, verify and replace, with a new data key. It produces a new recovery key and new wraps.

**Change password** (and adding or removing a machine key): the current password (or the recovery key) unwraps the
data key, the new password wraps it with a new salt and the current parameters, and the key file is replaced
atomically: written to `<book>.keys.tmp`, fsynced, then renamed over `<book>.keys`. It never uses `<book>.keys.new`,
which only a re-key writes. A leftover `<book>.keys.tmp` at start is deleted. The book is not touched.
Earlier exports keep the wraps they were made with (D11, D13); the app says so.

*Built (#274)* in `server/.../book/Rekey` (the copy, check, swap and crash recovery) and `BookHolder` (the state and
the routes), with Settings → Security in the web:
- **Routes.** Encrypting and replacing the recovery key take two steps, like setup: `POST /api/book/encrypt/key` (the
  new password) or `POST /api/book/rotate/key` (the password typed again) returns the new recovery key, keeping the
  new data key and its wraps in memory only; `POST /api/book/encrypt` or `POST /api/book/rotate` takes its last group
  typed back (`RECOVERY_NOT_CONFIRMED`; `SETUP_NOT_STARTED` if nothing is pending, which a lock or a restart drops)
  and runs the re-key. Each step 1 also answers a random `issuanceId`, which step 2 sends back (#314): only the
  latest key made is pending, and two keys can end in the same group, so a window whose key another window has since
  replaced gets `RECOVERY_KEY_SUPERSEDED` and the later change stays pending. The id is not secret, but it is never
  logged. A request refused for its password, or a change that fails with the encrypted book still open, leaves a
  pending rotation; a new password, once written, drops it, since its wraps were made with the old one.
  `POST /api/book/decrypt` takes the password and `confirmNotEncrypted: true`. `POST /api/book/password` takes the
  current password or the recovery key, and the new password. The routes that take the password are throttled like an
  unlock. A running import refuses a re-key with 409 `BOOK_BUSY` (the code *Lock now* already uses), and the confirmed key
  stays pending so it can be tried again.
- **The re-key.** The book's WAL is checkpointed while it is still open (a failure there changes nothing), the
  state becomes `REKEYING` and every window is told, the book is closed, and `Rekey` runs. `<book>.rekey` is made
  owner-only and empty, and `VACUUM INTO` fills it through a read-only connection (`ConnectionFactory.vacuumInto`,
  where the statement with the key is built and run, its errors reduced to the SQLite code). The check opens the copy
  in journal mode `DELETE` (`ConnectionFactory.forCheck`) and requires: the file encrypted or plain as asked (a
  driver without the cipher writes a plain copy whatever the URI says), `integrity_check` `ok`, journal mode
  `delete`, `sqlite_master` identical, every table's row count and every `v_chk_*` view's rows (as a multiset)
  equal, `book_key_wrap` empty, and no `<book>.rekey-wal` once the copy is closed. Before the swap the closed book
  must have no WAL content (a log left beside it would be replayed into the new file); an empty `-wal` and the `-shm`
  are removed, and the copy is fsynced.
- **D11's account-number key.** D11's tables are not built yet. A book with a row in `book_key` or `book_key_wrap` is
  refused before any copy is made (`ACCOUNT_KEY_UNSUPPORTED`, reported as `BOOK_REKEY_FAILED`), rather than copied
  without its wraps replaced; a book without them passes with `book_key_wrap` empty, or absent, before and after.
  Replacing the wraps inside the copy is left to D11's build.
- **Failures.** Up to the book's rename, the copy and any `.keys.new` are deleted, the old book is opened again with its
  old key, and the answer is 500 `BOOK_REKEY_FAILED`; `book.rekey_failed` logs the reason (`RekeyException.Reason`). If
  an encrypted book's change fails and a plain copy cannot be deleted, `<book>.rekey` is a readable copy of the book
  under a fixed name (#317), so the answer is 500 `BOOK_REKEY_PLAIN_COPY_LEFT` instead, and the book's state has
  `plainCopyLeft` true, in every window and after a restart, for as long as the copy is there: Settings and the unlock
  screen say so. `BookHolder` tries again to delete a leftover copy before the next change of key, at lock and at close,
  and a start does as before; each failure is logged as `book.cleanup_failed`, by type only. If the book does not open
  again either, the answer is the same, and the book is locked. While the copy cannot be deleted, no other change of key
  is started: the answer is the same, and a confirmed recovery key stays pending. If the key file's rename (or deletion)
  fails after the book's rename, or is not tried because the folder's fsync after the book's rename failed
  (`KEY_FILE_PENDING` for both), the book is opened with its new key, the answer is 500 `BOOK_REKEY_KEY_FILE_PENDING`,
  which Settings reports with what was done, and the next start finishes the key file. After removing encryption only a
  start does: it sets the old key file aside, which the plain book does not need meanwhile. A waiting `<book>.keys.new`
  is also finished by the next unlock, showing of the recovery key, password change, backup or making or revoking of a
  machine key, if it comes first: each runs the same recovery. While the key file cannot be put in place, a backup
  answers 500 `BACKUP_FAILED` and those that need the book's password answer 500 `INTERNAL_ERROR`; unlocking with the
  recovery key still works. A failed folder fsync after the key file's step is logged (`SYNC_FAILED`); the change
  stands, and the book is durable by then, so a start can finish whatever a power cut undoes.
- **Rotation makes a new key file**, whose wraps are bound to the new data key. The password's wrap is made from the
  password typed again. The machine key's (D18.5) can be made only with the machine key, which the server does not keep:
  step 1 checks and reads `book-key-file` again, and if a key in it opens the old machine wrap, the new key file gets
  one for the same machine key, and the server goes on unlocking by itself (issue #311). A leaked recovery key does not
  give away the machine key, so keeping it does not weaken the rotation. With no such file (standalone, say), or one
  that is refused (as at start: `config.invalid`), cannot be read or holds only other keys, the machine wrap goes: step 1
  answers `machineKeyDropped: true`, and the screen says before step 2 that the server will no longer unlock the book by
  itself until a new machine key is made. It then starts locked, except that a file that is still refused at the next
  start stops the start (D18.5) until it is put right or `book-key-file` is removed. Changing the password with the
  current password keeps the machine wrap. Changing it with the recovery key makes the key file afresh, with the
  password's wrap only, since the old one may be missing or another book's; the screens always say so first.
  The users' own wraps (D18.5) can be made only from their passwords, so a rotation drops them all: step 1 answers
  `signInUnlockDropped: true` if there is any, and the screen says before step 2 that sign-in passwords will no longer
  unlock the book until each user turns that on again. Turning it on between the two steps cancels the rotation, as
  making a machine key does.
- **Crash recovery** is `Rekey.recover`, the first thing `BookStarter` does, with the four cases above
  (`book.rekey_recovered` with what it did). A key file set aside goes to `<book>.keys.unused`, or
  `.keys.unused.<n>` if that name is taken. `RekeyTest` simulates a crash after each step of each change, and
  `BookStarterRekeyTest` starts the server after one.
- **The screens** say before encrypting that the old plain copy and its journal and WAL may remain on the disk until
  overwritten, that no app can wipe an SSD or a copy-on-write file system (the app does not try), and that earlier
  backups are unencrypted; and after it, the same. Removing encryption needs a checkbox and the password, under the
  warning of step 6 and the paragraph above.

#### D18.7 Everything else that holds the data

| Where | Exposure | Design |
|---|---|---|
| `-wal` | Page images | Encrypted by the cipher, with the same key as the book. The build issue checks for a canary in the raw `-wal` bytes after a write |
| `-shm` | The WAL index: page numbers, checksums and salts, no page content | Nothing to do. Removed when the last connection closes cleanly; after a crash it is rebuilt from the WAL |
| SQLite temporary files (sorts, temporary tables, statement journals) | Plain content may spill to the OS temp folder | `PRAGMA temp_store = MEMORY` on every book connection, whatever the cipher does with temporary files. Books are small enough to sort in memory. A sort over a 300,000-row register takes tens of MB of heap at most; the performance check (D18.11) measures it, and the default heap must hold it |
| Re-import scratch book | In memory (`Book.inMemory`) | Nothing to do |
| Backups (D13) | | A full backup is `Book.copyTo`, the book's encrypted file copied byte for byte (a test checks that the copy keeps the cipher and opens with the same key), then wrapped in `age` with the backup password, together with the key file (its wraps are bound to the data key, not to the file, so they open the copy: D18.2). Built in #277 (D13). An export holds the rows without the book's own encryption, so its own password alone protects them (built, #374) |
| Importer's `raw.sqlite` and `staging.sqlite` (open question 17) | The whole Money file in plain form, for the minutes an import runs; after deletion its bytes stay on an SSD, in a copy-on-write file system, or in a local snapshot (APFS Time Machine, btrfs, ZFS) | Deleting them is **not enough**. On every server import, whatever the book's state or the user's choice for a new book, the importer writes both with a random key made for that run and held only in memory, so the protection is decided before the first write, without depending on a book that may not exist yet. The server calls the importer in-process (`MnyExtractor` → the importer's `Main.run`), so the key is passed through that in-process API as a byte array, never through the process's environment, arguments or a file. The server uses it to read staging, and zeroes it when the run ends, so the bytes left on the disk are unreadable. The importer's command line, run by hand, keeps writing plain files unless given a key. *Built (#275):* the format is the book's (SQLCipher 4, raw key), so the importer uses sqlite-jdbc-crypt too. The key has no command line option. As in D18.1, the driver holds the key's text as a `String` while a connection is open. On xerial's driver, the fallback, a server import fails instead of writing plain files |
| The importer's private report (`report.txt`, exact differences and names) | When the server runs the import, the report goes into the run folder | The server never reads it. The importer has an option to write no report, `--no-report`, and the server uses it (*built, #275*) |
| Attachments (section 8, later) | Files outside the database | Not built. When attachments are built, each file is encrypted with the book's data key (AES-256-GCM, a random nonce per file) whenever the book is encrypted. That is recorded here so it is not forgotten |
| The key file and full backups | A backup carries the encrypted book and its wraps together | Only the password's strength and Argon2id protect a backup against offline guessing; the export password (D13) adds a second layer. Stated in the backup screen's text (built, #277). A backup also carries the wrap of a machine key, if the book has one, never the machine key. It leaves out the users' own wraps (D18.5). In server mode a backup needs the book's password (#375) |
| Books kept by a restore (D13) | A whole book beside the one in use, as it was: encrypted with its own key file, or plain | Owner-only like the book, whose file it is. The restore's screen says that it is kept and that a plain one stays plain, and so does the screen that encrypts a book |
| Exports the user downloads (D13), and later CSV or QIF output | Files the user takes out of the app | D13 exports are encrypted with their own password, which alone protects the rows; the export screen says so (built, #374). A plain export the user asks for (CSV, later) is their choice; its screen says it is not encrypted |
| JVM crash files (`hs_err_pid*`) and core dumps | `hs_err` files hold the arguments, environment, loaded paths and some memory; a core dump holds everything, the key included | Crash files go to an owner-only `crash/` folder in the data folder, never to the log folder: logs are made to be safe to read and share, and crash files are not. The docs say nothing in `crash/` is ever to be pasted or attached to an issue. The server's own arguments and environment hold no secret (D18.5). The Money password reaches the importer in-process, as a value in a map, never in the process's environment. The container keeps core dumps off (its entry point sets `ulimit -c 0`, since Docker often sets no limit, and Java is told not to ask for a dump), and the docs say the same for the jar. Build issue 10 (#278) set `-XX:ErrorFile` in the container, and the server makes the folder; the Windows installer sets it when it is built (#361) |
| The importer's working copies of the Money file | The upload spool and `money.mny` in the run folder, plus the importer's own copy | A protected Money file stays protected in every copy: the copies are byte-for-byte, and Money's own encryption travels with them. An unprotected one is in plain form on the user's own disk in standalone mode already. In server mode the upload is a new copy on the server, in an owner-only run folder inside the owner-only data folder, deleted after the run and swept at start (today's behaviour). The bytes deleted from the disk are the residue. Encrypting the spool would need streaming encryption of the upload ahead of Jackcess, which reads a file; that is not worth it for a copy of a file the household already keeps in plain form. *Recommended; confirm in review* |
| The browser's disk cache (the app-mode profile, a server-mode browser, the PWA) | JSON responses with transactions, written in plain form to the browser profile | Every `/api/` response is sent `Cache-Control: no-store`. The PWA's service worker never caches `/api/` |
| Heap dumps, crash files | A heap dump holds the key and data | No heap dump options are set by default; the docs say never to enable them on a real book |
| Logs | | Unchanged: typed events only. The canary test gains a canary password, recovery key and machine key, a canary in the key file's path, and an unlock request with a malformed body that carries a canary |

#### D18.8 Password change, wrong password, lockout, error codes

- **No permanent lockout.** Someone who has the file attacks it offline, where only Argon2id slows them down, so a
  lockout protects nothing and would only lock the owner out of their own history.
- **Throttling against online guessing.** Unlock attempts run one at a time per server (also capping memory to one
  64 MiB Argon2id). After 5 consecutive failures each further attempt waits 1, 2, 4, … seconds, capped at 5
  minutes, with 429 `UNLOCK_THROTTLED` and the parameter `retryAfterSeconds`. A success resets the count. The count
  is kept in memory, so a restart resets it; that is acceptable, since every attempt still costs a full Argon2id.
  The count is per client address (the client as the Server mode access rules determine it), so another household
  device's bad attempts do not hold the owner back. There is also a global ceiling, 30 failures a minute, so a
  client cannot dodge the throttle by changing its address. Loopback clients and the standalone window (which holds
  the token cookie) are exempt from the ceiling. In server mode a LAN client can still hold the ceiling for other
  LAN clients for a minute at a time; that is accepted, because anyone the network rules admit can already read an
  unlocked book. `retryAfterSeconds` is the only parameter.
- **Error codes** (the web turns them into i18n text):

  | Code | HTTP | When |
  |---|---|---|
  | `BOOK_LOCKED` | 423 | Any book route while locked or re-keying |
  | `BOOK_CLOSED` | 423 | Any book route while the app does not have the book open (`docs/architecture.md`, Several books) |
  | `BOOK_DAMAGED` | 423 | Any route that needs the book, but a restore, while it is too damaged to open (D13) |
  | `UNLOCK_FAILED` | 401 | Wrong password or wrong recovery key. One code for both, and for a wrap that fails its check |
  | `UNLOCK_THROTTLED` | 429 | `retryAfterSeconds` |
  | `SECRET_NEEDS_TLS` | 403 | Server mode, a route that carries a secret, over plain HTTP from a client that is not loopback (D18.5) |
  | `BOOK_KEY_FILE_MISSING` | 409 | Encrypted book with no key file: unlock with the recovery key |
  | `BOOK_KEY_FILE_INVALID` | 409 | Key file unreadable, or it belongs to another book (salt differs): unlock with the recovery key |
  | `RECOVERY_KEY_INVALID` | 400 | Checksum wrong: a typing error, caught before any unlock attempt |
  | `RECOVERY_NOT_CONFIRMED` | 400 | The last group typed back does not match |
  | `RECOVERY_KEY_SUPERSEDED` | 409 | Setup, encrypt or rotate, step 2: a later step 1 has replaced the key it confirms (D18.6) |
  | `BOOK_ENCRYPTED`, `BOOK_NOT_ENCRYPTED` | 409 | Encrypt, remove or change on a book in the wrong state |
  | `BOOK_REKEY_FAILED` | 500 | Encrypt, remove or rotate failed; the old book is in use, unchanged |
  | `BOOK_REKEY_PLAIN_COPY_LEFT` | 500 | As `BOOK_REKEY_FAILED`, for an encrypted book, but a plain copy of it is still beside it (D18.6) |
  | `BOOK_REKEY_KEY_FILE_PENDING` | 500 | Encrypt, remove or rotate is done and the book is open; the next start finishes the key file (D18.6) |

- **Requests that carry a secret** (unlock, setup, encrypt, change password, remove encryption, show recovery key,
  import with a book password) answer every parse or validation failure with a fixed code (`INVALID_REQUEST`) and
  no detail: a JSON parser's message can quote the input. No request-body logging applies to these routes. The
  `PRAGMA key`, `ATTACH … KEY` and re-key SQL run on a plain JDBC `Statement` inside `ConnectionFactory`. They never
  go through jOOQ or any layer that can log SQL.
- **What a locked server reveals.** `GET /api/book/state` says whether the book is encrypted and which of the
  states above it is in. That is needed to show the right screen, and it is no more than the unlock screen itself
  shows. `BOOK_KEY_FILE_MISSING` and `BOOK_KEY_FILE_INVALID` are returned in standalone mode (which is behind the
  token cookie), and to loopback clients in server mode. To any other client they read `UNLOCK_FAILED`, and the
  server logs the real reason.
- **Logging:** the typed events `book.unlocked`, `book.unlock_failed` (with the consecutive-failure count), `book.locked`,
  `book.encrypted`, `book.decrypted`, `book.password_changed`, `book.key_rotated` and `book.rekey_failed` (with its
  reason code). Never logged, returned in an error or put in an event: the password, its length, any key, salt,
  nonce, wrap, the recovery key, the machine key, or a hash of any of them.
- **Password rules:** at least 1 character. Under 12 characters, the screen shows a strength warning but does not
  refuse, because a Money password carried over (D18.10) must be accepted as it is. *Recommended; confirm in
  review.*
- *Built (#272):* `UnlockThrottle`, per client (at most 1,024 clients remembered, the oldest dropped). A malformed
  recovery key (`RECOVERY_KEY_INVALID`) and a missing or invalid key file do not count as failures. Each counted
  failure logs `book.unlock_failed` (its reason) and then `book.unlock_failures` (the consecutive count); a
  throttled attempt logs `book.unlock_throttled` (the wait in seconds). Further codes: `SETUP_NOT_STARTED` (409,
  confirming a setup that was not begun), `NO_BOOK` (409), `BOOK_BUSY` (409) and `INVALID_REQUEST` (400).
- *Built (#266):* `RECOVERY_CLAIM_INVALID` (409): the claim token is not this book's, or the key was confirmed or the
  book locked since. `SETUP_NOT_STARTED` also answers a recovery-key confirmation when the key was not shown since
  the book was opened.

#### D18.9 Default for new books (Confirmed: encrypted, with a confirmed opt-out)

> **With several books** (`docs/architecture.md`, Several books; built in issues #614 and #618), setup is also how each further book is made, in a folder of its own.
> `NO_BOOK` then means that the list is empty, or that a new book is being set up. A further book that has no name yet is
> deleted when its setup is given up, or by the next start; the first one stays, and is asked for its name.

- **The book file is made at setup, not at start.** Today `BookStarter` creates an empty file on the first start.
  An encrypted file cannot be made before there is a key, so with no book the server starts in state `NO_BOOK`
  and the first screen sets the book up.
- **Setup asks for a password**, then shows the recovery key (D18.3), then makes the book encrypted from its first
  byte, empty or by a Money import (D18.10). *Continue without a password* is a secondary action that needs a
  confirmation stating the risk.
- **A plain book shows a lasting notice** on the main screen: *This book is not encrypted. Anyone who can read your
  files, your backups or your disk can read it.* With the action *Encrypt*. It cannot be dismissed for good, only
  for the session.
- `GET /api/book/state` returns `NO_BOOK`, `LOCKED`, `DAMAGED`, `UNLOCKED` or `REKEYING`, and `encrypted` (true or
  false), so
  the web knows which screen to show.
- *Built (#272):* `POST /api/book/setup/key` takes the password and returns the recovery key, keeping the data key
  and wraps in memory only; `POST /api/book/setup/encrypted` takes the last group typed back (`RECOVERY_NOT_CONFIRMED`
  if it differs; case, spaces and the look-alikes I, L and O are forgiven) and then writes the key file and makes the
  book. The two are tied by an `issuanceId`, as for a re-key (D18.6, #314). `POST /api/book/setup/plain` needs
  `confirmNotEncrypted: true`. The web keeps the recovery key in component state only. The notice's *Encrypt* opens
  Settings → Security, where *Encrypt this book* follows D18.6 (#274).
- *Built (#485):* setup without an import ends by asking for the book's name and base currency. It is a step of its
  own, after the file is made: `POST /api/book/new` writes the `book` row and the starter data (section 7) into the open
  book, all or nothing. While an open book has no `book` row, `newBook` is true in its state and every window shows this
  step instead of the app, so a book left at it, or made before it existed, is asked the next time it is opened. A
  Money import can be chosen there instead; once the starter categories are in, a first import is refused (section 6).

#### D18.10 Import from a password-protected Money file (decided by the user: the same password by default)

- **A new book from a protected Money file.** The import form already takes the Money password. Its book-protection
  step offers *Use the same password for this book* (selected by default), *Choose another password*, or *No
  password* (with the D18.9 confirmation). The server first extracts staging, which proves the Money password
  correct, then makes the encrypted book with the chosen password, then imports into it. A plain copy of the book
  never exists on disk. The recovery key is claimed after the run (D18.3, *After an import that makes the book*) and must be
  confirmed before the register opens. If the window is closed first, the password still works, and the notice *You have not saved
  your recovery key* stays until the user confirms it (Settings shows it again).
- **A Money file with no password.** The book-protection step is the same, with an empty password field.
- **An existing encrypted book.** Its password is unchanged; the Money password is used only to read the file. A
  re-import (D15) never changes the book's password.
- **An existing plain book, imported from a protected Money file.** After the import, the app offers *Encrypt this
  book with the Money file's password*, which follows D18.6.
- The Money password opens the Money file exactly as typed, with no normalisation, because that is what Money
  checks. NFC is applied only when the same characters derive the book's key (D18.2), as for every book password.
  Whether Money itself ignores case in passwords is not verified, so the app does not guess.
- *Built (#266):* `POST /api/import` is also served with no book. `GET /api/import` then says `chooseProtection`, and the
  upload takes `protection` (`same`, `other` with `bookPassword`, or `none` with `confirmNotEncrypted=true`); a choice
  that is not complete is `INVALID_REQUEST`, and one sent for a book that exists is `BOOK_EXISTS`.
  - The data key and its wraps are made from the chosen password before the upload is answered, as at setup, so the
    run is not given the book's password. The Money password goes to the run, which needs it to read the file, and is
    referenced by nothing once the run ends (it is a `String` from the multipart form, so it cannot be zeroed).
  - The book's file and key file are made only once the staging file is there. A run that fails after that deletes
    both, so the state is still `NO_BOOK` and the user can try again. While it runs, setup and a second import get
    `BOOK_BUSY`. If the server is killed in between, the book is left empty (the import is one transaction) and
    encrypted: the next start asks for its password, and the import can be run again into it.
  - The response carries `claimToken` (null for a plain book). `POST /api/book/recovery-key/claim` returns the key, and
    `POST /api/book/recovery-key/confirm` takes its last group. After *Lock now* or a restart the key must first be
    shown again (*Show recovery key*) before it can be confirmed there.
  - That the key is not confirmed yet is kept as an empty file beside the book, `<book file>.keys.unsaved`
    (`RecoveryMark`), because closing the window stops the standalone server and the notice must outlast it. It holds
    nothing. Confirming the key, unlocking with it, replacing it or removing encryption deletes the file.
- *Built (#357):* the result of an import with a Money password into a plain book offers to encrypt it. The password
  is not kept, so the user types it again, twice. The server cannot check that it is the Money file's password.
  - The import's result says `moneyPassword`: a password was given and the book file was already there. A book the
    import made, where the user has just chosen *No password*, is not offered it.
  - Accepting is *Settings → Security → Encrypt this book*, shown on the import screen. Declining hides the offer for
    that result in that window. A window that may not send a password is not offered it.

#### D18.11 Performance check

Run once by the driver build issue, and again before release:
- **Book:** a synthetic generator (synthetic data only, canary payees) makes a large book: 30 years, 25 accounts,
  300,000 transactions, 400,000 splits, 50 securities with daily prices, 200 schedules (and, since issue #454, 5
  investment accounts with 18,000 activities).
- **Measured** in a fresh JVM each time, median and 95th percentile of 20 runs:
  - unlock: Argon2id, then the first query;
  - the register's first page, and a page deep into an account with 100,000 rows;
  - account balances for the sidebar;
  - the forecast for 1 and 5 years;
  - an import of the largest synthetic `.mny` sample;
  - a full backup (`VACUUM INTO`);
  - a WAL checkpoint.
- **Compared:** xerial plain, sqlite-jdbc-crypt plain, and sqlite-jdbc-crypt SQLCipher 4. Then also with
  `cache_size = -65536` (64 MiB), since the cipher decrypts on every page-cache miss.
- **Bar:** encrypted within 1.5 times plain, or within 10 ms of it (issue #280: below that the ratio is timer
  noise), and no screen action over 200 ms on the CI runner. A miss is reported with the numbers, and decided
  before release. It is not tuned away silently.
- **Index coverage** (issue #280): every view's joins and filters use an index, and no plan builds an automatic
  index; `ViewIndexCoverageTest` checks each view's query plan, and a new view must add its probe there. The views
  that read every row by design (the check views, balances over all accounts) scan only their driving table. The one
  gap was `v_account_balance`: it found each account's rows by `txn_register` but read every row from the table, a
  page decryption each on an encrypted book. V8 adds `is_void`, `cleared_state` and `amount_cents` to the end of
  `txn_register`, so balances are read from the index alone. `server/perf/run.sh` measured the effect (medians of
  10 fresh-JVM runs, sqlite-jdbc-crypt, default page cache, the same 4-core container for both; ms):

  | | before V8: plain | cipher | ratio | after V8: plain | cipher | ratio |
  |---|---|---|---|---|---|---|
  | sidebar balances | 514 | 1,890 | 3.7 | 367 | 395 | 1.1 |
  | register first page | 165 | 281 | 1.7 | 162 | 195 | 1.2 |
  | register page from a date | 45 | 94 | 2.1 | 38 | 51 | 1.3 |
  | register page by cursor | 37 | 89 | 2.4 | 32 | 54 | 1.7 |
  | forecast 1 year | 106 | 199 | 1.9 | 93 | 104 | 1.1 |
  | forecast 5 years | 70 | 158 | 2.3 | 59 | 69 | 1.2 |
  | WAL checkpoint | 5 | 8 | 1.6 | 5 | 8 | 1.6 |
  | full backup (`VACUUM INTO`) | 371 | 1,247 | 3.4 | 383 | 1,283 | 3.4 |

  Still over the bar after V8: the page by cursor (1.7, 22 ms more), the checkpoint (3 ms more) and the full
  backup (3.4; not a screen action, it rewrites and encrypts every page), and the sidebar balances over 200 ms on
  a plain book too.
- **Connection pool and page cache** (decided by the user, issue #280): every statement used to open its own
  connection, so each started with an empty page cache and an encrypted book decrypted again the pages the last
  statement read. A larger cache alone helped only within one statement. The book now keeps its connections open in
  a pool (`PooledDataSource`: up to four idle, the warmest handed out first, never a wait), each with
  `cache_size = -65536` (64 MiB, filled only as pages are read). A returned connection has its statements closed and
  any transaction rolled back. Closing the book, or a failed open, closes the pool with the key (D18.4). Memory: up
  to 64 MiB of page cache per pooled connection, and a book smaller than that is cached at most once per connection.

  `server/perf/run.sh 10` with the pool (sqlite-jdbc-crypt, medians in ms, the same container as above; the app's
  setting is the 64 MiB column, now for plain books too):

  | | plain, 64 MiB | cipher, 64 MiB | ratio | for comparison: cipher before V8 |
  |---|---|---|---|---|
  | sidebar balances | 394 | 391 | 0.99 | 1,890 |
  | register first page | 166 | 159 | 0.96 | 281 |
  | register page from a date | 35 | 36 | 1.03 | 94 |
  | register page by cursor | 28 | 29 | 1.04 | 89 |
  | forecast 1 year | 96 | 93 | 0.97 | 199 |
  | forecast 5 years | 54 | 53 | 0.98 | 158 |
  | WAL checkpoint | 3 | 5 | 1.7 | 8 |
  | full backup (`VACUUM INTO`) | 499 | 1,400 | 2.8 | 1,247 |
  | import of the synthetic sample | 1,324 | 1,279 | 0.97 | 1,207 |

  Every screen action is now within the bar. Still over 1.5 times plain: the checkpoint (2 ms more) and the full
  backup (2.8; not a screen action: it rewrites and encrypts every page, and gains nothing from a cache). Sidebar
  balances stay over 200 ms on both books, as the first timed request of a fresh JVM (issue #283).
- **Checkpoint and full backup** (decided by the user, issue #280): the bar gains its 10 ms floor, which the
  checkpoint (3 against 5 ms) meets. The full backup copies the book's file byte for byte with `Book.copyTo`
  (section 1) instead of `VACUUM INTO`. `server/perf/run.sh 10`, the 174 MB perf book, medians in ms:

  | | plain, 64 MiB | cipher, 64 MiB | ratio |
  |---|---|---|---|
  | full backup, `Book.copyTo` | 108 | 109 | 1.01 |
  | for comparison: `VACUUM INTO` | 467 | 1,373 | 2.9 |

  The copy is 12 times faster than `VACUUM INTO` on an encrypted book, and 4 times faster than it was on a plain
  one. Writers wait for the copy: about a tenth of a second for this book. The screen actions measured in the same
  run match the pool's run above within noise. With this, every measured action meets the bar except the
  200 ms of #283.

- **One query for a register page's totals** (issue #285): the opening balance, `firstIndex` and `totalRows` are one
  pass over `txn_register` (`RegisterHandler.totalsQuery`) instead of three. Measured by alternating `PerfCheck
  measure` between the old and new code on the same perf books, 20 runs each, medians in ms, sqlite-jdbc-crypt, in a
  4-core container (not the one of the tables above):

  | | before: plain | cipher | ratio | after: plain | cipher | ratio |
  |---|---|---|---|---|---|---|
  | page by cursor, 64 MiB | 42 | 46 | 1.10 | 43 | 45 | 1.03 |
  | page by cursor, default cache | 50 | 80 | 1.6 | 44 | 65 | 1.47 |
  | first page, 64 MiB | 235 | 224 | 0.95 | 213 | 210 | 0.98 |
  | first page, default cache | 227 | 268 | 1.18 | 220 | 230 | 1.05 |
  | page from a date, 64 MiB | 51 | 56 | 1.10 | 57 | 61 | 1.07 |
  | page from a date, default cache | 54 | 69 | 1.28 | 64 | 81 | 1.27 |

  With the app's 64 MiB cache the pool had already removed most of the cost, and the cursor page changes by no more
  than the noise. The saving shows where pages must be read again (default cache). A page from a date is a little
  slower: its balance and its row count covered separate ranges, so there was nothing to read twice, and the one
  query tests each row's date in its filters.
- **Warm-up at start** (issue #283): most of the time of the sidebar balances was not the query. On the perf book the
  balance query takes about 50 ms; the rest was the fresh JVM loading jOOQ's query classes and every generated table
  for the first request. `WarmUp` now builds and renders the sidebar's and the register's queries once, on a
  background thread, while the server starts. It runs nothing and needs no book, so it also works while the book is
  locked. No table, view or index changed. Measured by alternating `PerfCheck measure` between the old and new code on
  the same perf books, 20 runs each, 64 MiB cache, median / 95th percentile in ms, sqlite-jdbc-crypt, in a 4-core
  container (not the ones of the tables above):

  | | before: plain | cipher | after: plain | cipher |
  |---|---|---|---|---|
  | sidebar balances | 444 / 600 | 487 / 614 | 142 / 230 | 183 / 228 |
  | register first page | 163 / 192 | 158 / 179 | 119 / 146 | 113 / 133 |

  Every median is now within the 200 ms bar; the slowest sidebar runs are still a little over it. The other actions
  did not change beyond the noise.
- **Investment values in the account list** (issue #454): `GET /api/accounts` now values each investment account, so
  the perf book has 5 investment accounts more, with 18,000 activities in its 50 securities (a book generated before
  this is refused: delete `server/target/perf/books`). The activities are added up in SQL, in the groups that no
  split comes between, and the latest prices are read by one step into their key each; `GET /api/investments` shares
  both. Medians in ms of the first request in a fresh JVM, old and new code alternated on the same books, 64 MiB
  cache, sqlite-jdbc-crypt, 10 to 20 runs each in a 4-core container:

  | | before: plain | cipher | after: plain | cipher |
  |---|---|---|---|---|
  | account list, book without investment accounts | 125 | - | 133 | - |
  | account list, book with them | 132-156 | 171-174 | 202-204 | 223-256 |
  | the same, second request | 49-57 | 48-50 | 73-83 | 68-81 |
  | investments (after the account lists) | 612-709 | 801-878 | 242-285 | 335-351 |

  The first request on the encrypted book with investments is over the 200 ms bar by the figures above: about 110 ms
  of it is reading and decrypting the balances' index, as before, and about 45 ms the investments.
- **Text filter of the register** (issue #100): `GET /api/accounts/{uid}/register?q=` finds its rows in `RegisterSearch`.
  - Java decides every match, as SQLite folds only ASCII letters (D12). Payee, category and account names are matched
    first and their transactions found by id. Numbers and memos are searched in SQL, which hands Java the rows that
    match or hold other than ASCII text: reading all of them into Java took three to five times as long.
  - A line matches by its category's path or the account on its other side, whichever of a transaction's lines it is.
    The lines are read from the account's rows, never from the categories: for a common category that read the lines of
    the whole book, over 1 s.
  - A matching row keeps its balance in the full register. One query sums the rows left out between each two rows of the
    page, from `txn_register` alone, and Java adds them up. A window sum over the whole account took about five times as
    long as that query (200 against 35 ms on 100,000 rows).

  Medians in ms of nine requests for the newest 200 matches, after a first one, sqlite-jdbc-crypt, 64 MiB cache, in a
  4-core container. The 50,000-row account has a memo on every row and is nearly all of its book; the 100,000-row one
  is a third of the perf book:

  | | 50,000 rows: plain | cipher | 100,000 rows: plain | cipher |
  |---|---|---|---|---|
  | matches nothing | 31 | 28 | 56 | 55 |
  | in a few memos | 46 | 42 | 68 | 69 |
  | one category | 69 | 68 | 158 | 460 |
  | one transfer account | 98 | 74 | 187 | 379 |
  | matches every row | 185 | 190 | 503 | 623 |

  On the encrypted perf book a category or account name is over the 200 ms bar: the lines it reads are spread over the
  whole book, which is larger than the cache, so they are decrypted again each time.

#### D18.12 Build issues

Opened from this design, in the v0.2 milestone, and linked from issue #265:
1. Driver and connection factory: sqlite-jdbc-crypt as the server's driver, the key at open, `temp_store`, and the
   CI swap. Includes the proofs listed in D18.1: the hex recovery key opens the file in SQLCipher's CLI, WAL frames
   are encrypted, `VACUUM INTO` keeps the cipher and key (and what it does to the salt), and which re-key mechanism
   works. It also includes the performance check.
2. Key scheme and key file: Argon2id, the wrap format (`file_key_id`), the key file, the recovery-key encoding, the
   wrong-key-file and damaged-book cases, and canaries.
3. Locked state, unlock and setup, in standalone mode: server states and routes, the unlock and setup screens,
   *Lock now*, throttling, the book made at setup, and the plain-book notice.
4. Server mode unlock: the TLS rule and the machine key file with its checks.
5. Encrypting an existing book, removing encryption, rotating the key, and changing the password, with every
   crash-recovery case of D18.6 as an acceptance test.
6. Import password: the same password by default, a new book made encrypted, and the recovery key in the result.
7. The importer's temporary files encrypted with a key made for each run, on every server import, passed through
   the in-process API, and an option for the importer to write no private report when the server runs
   it.
8. `Cache-Control: no-store` on every API response, and the service worker kept off `/api/`.
9. Backup and restore of an encrypted book (D13 with the key file): the backup carries the key file, and a restore
   opens with the book password or the recovery key. Built in #277 (D13 says how).
10. Crash files: `-XX:ErrorFile` into an owner-only `crash/` folder in the container and the Windows installer, and the
    docs on core dumps.

D11's account-number encryption (with the `book` holder) stays with D11's own build work.

### D19. No hidden flag on accounts (issue #80)

Payees, categories, classification values and securities have `is_hidden`; `account` has only
`closed_on`. Issue #30 asked for "closed and hidden flags" in `GET /api/accounts`, so the question was whether an
account needs a hidden state of its own.

Money has none to import: its `ACCT` table has `fClosed` and `fFavorite` but no `fHidden` column, unlike `FI`, `CAT`,
`PAY` and `SEC` (money-notes, verified on the synthetic sample). An account Money no longer shows is a closed one.

| Option | For | Against |
|---|---|---|
| **A. No hidden flag: closed is the account's "out of the way" state** | One state, the one Money has; closing already keeps history and drops the account out of pickers (3.2) | An open account cannot be tucked away without closing it |
| B. App-only `account.is_hidden` | Hide an open account (a dormant one still holding a balance) without a closing date | A second state with no Money source (every import writes 0); the account list, pickers, totals and forecasts must each decide what hidden means beside closed |

**Decided: A.** An account is open or closed. Closed accounts keep their history, stay in the account list (shown or
not by the list's own filter) and drop out of pickers; they are what "hide it" means for an account in section 1's
delete rule. `AccountSummary` and `AccountDetail` carry `closed` and `closedOn`, and no `hidden`; #30's acceptance
criterion is amended to match. If hiding an open account is wanted later, it is a new migration and a new decision,
not a change to this one.

### D20. Paying a credit card's statement balance (confirmed 2026-12-22, issue #260)

A bill that pays a credit card pays the amount on the bill, so in the forecast the debt of a card the user pays in full
keeps growing. The question was where "pay in full" is set.

| Option | For | Against |
|---|---|---|
| **A. A payment rule on the card (`account.payment_rule`), with its statement day** | Set once, like Money's per-card setting; whichever bill pays the card follows it; a card with the rule and no bill can be reported; two added columns | The bill's own amount is not what is paid; the bill has to say where its amount comes from |
| B. A new `amount_method` on the payment bill | On the bill that does the paying, like `loan` | A changed `CHECK` rebuilds `schedule` and everything that refers to it; nothing says the card is meant to be paid when it has no bill |
| C. The rule and a paying account on the card, no bill | No bill needed | Repeats what the bill says; an existing bill for the card would pay it twice; nothing to enter on the Bills page |

**Decided: A.** The rule is a choice, not a yes or no flag, because a card not paid in full can be paid other ways: as the
bill says (null), the statement balance, or a minimum payment. The minimum (the larger of an amount and a percentage
of the statement balance) needs card interest in the forecast to be of use, so it is a later issue; its value is in the
`CHECK` from the start, because adding one later rebuilds the table.

How a payment is worked out, in Java and exactly, by `Occurrences`:

- **Which bills pay a card.** A schedule that can be entered (from an account, every transfer in that account's currency),
  is not a loan payment, and has exactly one transfer line to the card that does not take money out of it; the
  schedule's other lines keep their amounts, and its total follows. Or, as Money allows, a schedule of the card itself with one line, a transfer from
  the paying account. A closed card's rule is not used: its bills pay their own amounts.
- **Which statement.** The latest closing date before the date the payment is due. A payment due on a closing day
  pays the statement before it. A moved occurrence uses the date it was moved to.
- **How much.** The debt at the end of the closing date (the card's booked transactions, and every projected movement
  due by then), less everything credited to the card after the closing date, up to the later of today and the due
  date; never less than zero. A credit already booked counts up to the next closing date, so when two bills pay one
  statement and the later is entered first, the earlier does not pay it again. So after a payment the card owes only what was charged after the closing date, a second
  bill in the same period does not pay again, and an extra payment or a refund is not paid twice.
- **An occurrence with a changed amount** pays that amount: the user has said so.
- **Entering the bill** uses booked transactions alone, like a loan payment (`Occurrences`): a charge that is only
  projected has not happened. The bill's `version`, which says the user reviewed it as it is now (issue #130), is of the
  bill as listed, projected movements included, so such a difference alone does not refuse it.

**A finished statement's minimum (issue #538).** On an open card with no rule, or the `minimum` rule once it is allowed,
the statement says what the next payment will be. When the card's latest finished statement (D22) has a
`minimum_payment_cents`, `ScheduleStore` gives that amount to one occurrence:

- **Which payment.** The first one due after the statement date, over every bill that pays the card (as above); two due on
  the same day go by schedule id. A moved occurrence uses the date it was moved to. A skipped one is not a payment. One
  with a changed amount keeps it, and is still the first. Once the first has been entered, there is no other: the rest
  pay the amount on the bill, until #353 works them out.
- **For how long.** Up to 31 days after the statement date. A payment due later is for the next statement, whose minimum
  is not known, so it pays the amount on the bill. Without this limit, someone who pays by hand and skips the bill would
  see the old statement's minimum, or nothing, on every coming bill until the next statement is finished.
- **How much.** The minimum, less the payments booked on the card after the statement date and in those 31 days; never
  less than zero. A payment is a transfer or an uncategorised amount into the card. A credit with a category is a refund:
  it lowers the debt, but a card still asks for its minimum. Only booked payments count, so the bills list, the forecast
  and entering the bill always agree.
- **When.** The bill's own date. `statement.payment_due_on` is what the statement says and moves nothing.

A latest statement without a minimum changes nothing, and an earlier one's is not used in its place.

The import sets the rule on a card Money pays in full (issue #261, section 6.1); Money's setting is on the card too.

The bills list shows the same amounts as the forecast. A card with the rule and no active bill that pays it is flagged on
its line of the forecast (`paymentMissing`), and never paid silently or left unpaid silently.

### D21. When an account's currency can change (confirmed 2026-12-22, issue #335)

Amounts are stored as integers in the account's currency, so changing `account.currency_code` under them turns A$100
into US$100. #253 fixed the currency once the account had a transaction, which left three ways to do that: a re-import
restoring Money's currency under transactions entered in the app, a schedule that already refers to the account, and an
entry begun before the change and saved after it.

| Option | For | Against |
|---|---|---|
| **A. Fixed for an account from Money, and once a transaction or a schedule refers to the account; an entry names its currency** | Money stays the source of truth (D15), so a re-import has nothing to repair; a wrong choice on a new account can be corrected | Three rules instead of one |
| B. Fixed once the account exists | One rule | Accounts cannot be deleted, so one made in the wrong currency stays for good |

**Decided: A.** `PUT /api/accounts/{uid}` refuses another currency (`ACCOUNT_CURRENCY_LOCKED`) when:

- the account has a `mny_id`, even with no transaction; or
- a transaction is in it; or
- a statement is against it (D22, issue #531), as its balances are in the account's currency; or
- a schedule is paid from it or has a transfer line to it, ended schedules included. Deleting the schedule frees it.

`AccountDetail.currencyLocked` says so in advance. And every amount entered against an account names the currency it was
entered in: `currencyCode` on a transaction, a valuation and a schedule with an account, and `transferCurrencyCode`
beside a transfer line's `transferAmountCents`; `currencyCode` on a statement's details too (issue #531). When the account is now in another, the write is refused
(`ACCOUNT_CURRENCY_CHANGED`, 409) with nothing written, as a security's price already is. The check and the write are
under one write lock. A schedule's transfer line has no amount in the other account's currency, so it names none.

Until the importer reads currencies (#3, #104), every imported account has the book's base currency, right or wrong, and
the user cannot correct it. When they are read, a re-import can change the currency of an account that has transactions
entered in the app. They are gone by then: a re-import removes every entry made in the app in an account from Money (D15,
issue #394). That also covers an account whose currency was changed in the app before this decision.

### D22. Reconciling an account against a statement (confirmed 2026-12-24, issue #441)

How the user balances an account against a bank or card statement, as Money does: enter the statement's details, tick off
what is on it, finish when the difference is zero. The details of each screen and endpoint are in the build issues
(#531 to #538); this records the rules the schema and the server follow.

**Accounts.** Bank, credit card, cash, asset, liability and loan accounts. Not investment accounts (their linked cash
account can be) and not accounts kept by valuation (`is_value_only`).

**Details.**

- Statement date, opening and closing balance; fees and interest, each with an amount, date and category; on a card, the
  minimum payment and its due date.
- The opening balance offered is the account's reconciled balance, which for an account from Money is what Money had
  reconciled. Another figure is accepted, and the app says by how much it differs.
- A card's balances are typed as printed, with what is owed positive, and stored with the ledger's sign.
- Fees and interest become ordinary transactions, ticked, and are entered once only: changing them in the details changes
  the linked transaction, or deletes it when the amount is taken out, and never enters a second.
- Nothing here warns that a re-import removes the reconciliation of an account from Money: the import page says so, and
  asks for confirmation with the counts.

**Ticking.**

- The list has every transaction of the account that is neither reconciled nor void, except one ticked for another
  unfinished statement, which stays that statement's. A tick makes one `cleared` and links it to the statement; an untick
  makes it `uncleared` and on no statement.
- The running balance in the list starts from the statement's opening balance and adds each listed transaction, ticked
  or not, so it does not depend on what is reconciled elsewhere in the register.
- One voided after it was ticked is no longer listed or counted, and finishing takes it off the statement.
- One already `cleared` and dated on or before the statement date starts ticked.
- difference = closing balance - (opening balance + transactions ticked for this statement).
- A transfer's two sides are ticked separately, each in its own account.
- Auto-balance only ticks, never finishes. In turn, each only if the one before does not give the closing balance:
  everything up to the statement date; everything up to an earlier transaction, within 7 days before that date, where the
  running balance is the closing balance; everything but the fewest transactions, at most three, from those 7 days. The
  ones left out are marked. When several sets fit, the user chooses; when none does, nothing changes.
  - Its answer replaces the ticks made before, so one dated after the statement date is unticked.
  - The fees and interest the statement entered are always on it, whatever their date. Its adjustment can be left out.
  - The earlier point can be just before the first transaction of the 7 days. When several fit, the latest is taken.
  - The search is bounded. One cut short says so, and does not tick the only answer it found, as there may be others.

**Finishing, postponing, discarding, undoing.**

- Finish needs a difference of zero. The ticked transactions become `reconciled`. Otherwise the user keeps looking,
  postpones, or enters an adjustment for the difference, dated on the statement date, in a category they pick. A
  statement has one adjustment: when the difference changes later, entering it again changes the linked transaction, or
  deletes it when none is needed. The link is never moved to a second one, which would leave the first behind.
- A transaction the statement entered that has since been split or made a transfer in the register, or that another
  statement has ticked, is neither changed nor deleted from the statement's details or by entering the adjustment again: the
  request is refused, and the user changes it in the register.
- A postponed statement keeps its details and ticks. A new one cannot be started while one is unfinished.
- Discard removes an unfinished statement, and undo the account's latest finished one, after asking. Both do the same:
  - the transactions it ticked go back to `uncleared`;
  - those in `statement_cleared_before` go back to `cleared`, ticked at the time or not, unless one is on another
    statement by then;
  - the fees, interest and adjustment it entered are deleted, ticked or not, so starting again does not enter them twice,
    unless one is ticked for another statement by then: it is that statement's, and stays;
  - other transactions added or changed meanwhile stay as they are.
- There is no action to reopen a finished statement: it becomes unfinished only as the next point says.
- The account's finished statements are listed. Money keeps none, so the list starts empty.

**Changing a reconciled transaction.**

- Payee, category, memo and classifications change freely, and so do the date and number: none of them changes what the
  statement adds up to.
- Changing its amount, deleting it, voiding it or moving it to another account makes its statement unfinished again. The
  app asks first, naming the statement, and the server refuses the change without that answer. Bringing a void one back
  and making it `cleared` or `uncleared` ask too, and so does each of these when it reaches the other side of a transfer.
- The answer holds for the transactions and statements in the question only: if they have changed since, the app asks
  again.
- Only finishing a statement makes a transaction `reconciled`.
- One moved to another account leaves the statement altogether: its `statement_id`, its `statement_cleared_before` row and
  any fee, interest or adjustment link to it go with the move (`v_chk_statement_links`). It is `cleared` in its new
  account, ready to be ticked there, unless Money had reconciled it (below).
- The statement is then as if postponed: its other transactions are `cleared` and still ticked. Later finished statements
  are not touched. If another statement of the account is already unfinished, both are, and the older is opened first.
- A statement unfinished again compares its opening balance with what is reconciled apart from later finished statements.
- One that Money had reconciled is on no statement. The app still asks, nothing becomes unfinished, it stays
  `reconciled`, and the next statement's opening balance shows the difference.
- What can be moved (issue #635): a `standard` transaction that holds no investment cash, between two accounts in one
  currency that are neither investment accounts nor kept by valuation, into one that is open. Not to the account at the
  other side of one of its transfers. The other side is not changed, so one that is reconciled is not asked about.

**Paying a card.** After finishing a card's statement: pay now, or later, which does nothing. The amount is the closing balance for a card paid
in full, else the minimum payment if one was entered, else what the user types, less payments made since the statement
date. The bill used is the one D20 finds; without one, a transfer to the card is opened, already filled in. For a card not paid in full, the forecast uses the statement's minimum for the
next payment (D20).

- "Less payments since the statement date" is counted as D20 counts it: for a card paid in full, every credit (a refund
  included); for a minimum, payments only. Booked transactions of any later date count.
- A closed card's payment rule is not used (D20), so it is offered its statement's minimum, if any.
- When several bills pay the card, the one whose next occurrence is due first is offered, then the older schedule.
- Entering the bill names the card and the amount (`cardAccountUid`, `cardAmountCents`): the line that pays the card
  pays that, and the total moves with it. The bill's other lines keep their amounts.
- The transfer offered without a bill is from an open account in the card's currency, not an investment account or one
  kept by valuation.

**Re-importing from Money.** Money wins, as D15 says.

What the schema needs for this:

- **More than one unfinished statement.** V1 allowed one per account by a unique index. A change to a reconciled
  transaction can leave a second, so the index goes (V12), and only starting a statement checks for another.
- **What to delete.** Fees and interest get a link each on `statement`, beside the adjustment's. The transaction's own
  `statement_id` cannot say it: it is null while the transaction is unticked, and it does not tell a transaction the
  statement entered from one it ticked. The links also give the first screen its amounts back after a postponement.
- **What was already cleared:**

| Option | For | Against |
|---|---|---|
| **A. A link table, `statement_cleared_before`** | Kept when the transaction is unticked; two statements can each have their own row for one transaction; `txn` is not touched | One more table |
| B. A column on `txn` with the statement it was cleared before | No new table | Holds one statement at most, so the second takes the first's place; a column on the largest table that is nearly always null |
| C. A flag on `txn` that means something only with `statement_id` | Smallest | Lost when the transaction is unticked, so a discard would leave it `uncleared` |

**Decided: A.**

### D23. Cost of a holding without matching tax lots (issue #95)

Money keeps no lots for some kinds of security (cash management trusts, savings bonds, "other"), and lots can fail to
add up to the quantity held. Until now such a holding had no cost and no gain, and nor did its account.

| Option | For | Against |
|---|---|---|
| **A. Average cost over the holding's activities** | Needs nothing that Money does not record; gives Money's own Cost Basis for every holding without lots on the synthetic sample | A sale's gain differs from a first-in-first-out one |
| B. Make up lots, first in first out | One method for every holding | Lots that Money does not have, which the next import would have to tell from real ones |
| C. Stay unknown | Never wrong | One such holding hides the cost and gain of the whole account |

**Decided: A.** Nothing is stored: it is worked out on each request (`AverageCost`), and `costMethod` says `LOTS` or
`AVERAGE`. A holding whose lots match keeps its figures from the lots.

One pool of units and cost for each account and security, its activities taken in date order:

- **Adds its total to the cost:** `buy`, the five reinvest activities, `add_shares`. A total of 0 is a cost of 0.
- **Removes cost pro rata to the units:** `sell`, `remove_shares`, `transfer_out`. Only a sale realises a gain: its total
  less the cost it removes.
- **`transfer_in`** adds the cost that its `transfer_out` removed from the other account, because Money records a
  transfer's total as 0. Without the other side its own total counts, and a total of 0 means that the cost is unknown.
  So does a transfer between accounts of different currencies.
- **`return_of_capital`** lowers the cost, to 0 at most. What is returned beyond that is a realised gain.
- **Short sales** and income and expense activities do not touch the pool. A short sale's own gain is not counted, as
  with lots, and the cost is unknown while one is open.
- **On one day**, for which Money records no times: adds, returns of capital, transfers between accounts, then removals.
  A transfer out of an account that does not hold enough yet waits for the day's other transfers.
- **Splits** put every quantity in today's units first.
- **Unknown, not guessed:** an add or a removal without a quantity, or a removal of more than was held, makes the cost
  unknown until nothing is held. A sale or a return of capital made meanwhile leaves the gain unknown for good.

Money's own figures confirm the adds, and on holdings with lots that a return of capital lowers the cost and a transfer
carries it over. How Money treats a sale of a security without lots is not verified
(`importer/mny/docs/money-notes.md`).

### D24. Investment transactions entered in the app (issue #641)

An investment transaction is written with its cash and its tax lots in one database transaction
(`InvestmentTxnStore`, `LotStore`). Two of its rules had real alternatives.

**Which lots a sale closes.**

| Option | For | Against |
|---|---|---|
| **A. Stored lots, first in first out, worked out from the holding's activities in date order** | The cost and gain that the rest of the app reads from lots stay right, for new holdings and for those whose lots came from Money; a back-dated entry gives what it would have given on its day | A change can rewrite the lots of its holding |
| B. No lots for the app's entries | Nothing to keep up | One entry turns a holding with Money's lots to average cost (D23), and its past gains change with it |
| C. Let the user pick the lots | What some tax returns need | Needs a screen; `lot_method` has a place for it later |

**Decided: A.**

- An activity that adds units opens a lot of them, and its cost is the activity's total. One that removes units closes the
  oldest open lots. On one day, adds come first. Only rows that differ are written.
- **Money's lots stay as Money matched them** while only the app's own entries change; the app's sales take what is left
  of them. When a transaction from Money is changed in what it moves (activity, security, date, quantity, void) or
  deleted, or its lots leave too little for the app's sales on their dates, all the lots of the holding are worked out first in first out.
  What a void sale from Money closed is open again.
- **A holding on average cost stays on it.** Lots are kept only while they account for the units held (the test of D23),
  or from a holding's first entry. For any other no lots are written, and those it has are removed, so that they cannot come
  to match by accident. A security with a stock split recorded (`security_split`) counts as one, as its lots would be in
  units of two kinds (#685).
- Not solved here: a return of capital does not lower the cost of a holding with lots (#563), and units transferred between
  accounts keep no cost (#564).

**Selling more than is held.**

| Option | For | Against |
|---|---|---|
| **A. Refused** (`HOLDING_TOO_SMALL`) | No holding below nothing and no gain without a cost; almost always a typing mistake | Entries must be made in an order that never sells what is not there |
| B. Accepted, with a warning | Any order works | The rest is a short sale that nobody made, with an unknown gain |

**Decided: A.** The units held long at the end of each day are compared before and after the write. It is refused when a day
ends below nothing and lower than before, so deleting, voiding, lowering or moving a purchase that was sold since is refused
too. A holding from Money that is below nothing already can be put right step by step. Short sales are counted apart.

The other rules:

- **Activities.** Every one of 3.5 except short sales (`short_sell`, `cover_short`) and the four transfers of shares, which
  involve a second kind of lot or a second account (#683). Those can be read, not changed or deleted (`INVESTMENT_TXN`).
- **Figures** (unsigned). A figure the activity does not have is refused unless it is 0; one it needs is refused when
  missing.

  | Activity | Security | Quantity | Price | Commission | Total |
  |---|---|---|---|---|---|
  | `buy`, `sell`, `reinvest_*` | needed | needed | needed | may have | needed |
  | `add_shares` | needed | needed | may have | none | needed (0: they cost nothing) |
  | `remove_shares` | needed | needed | none | none | none (stored as 0) |
  | `return_of_capital` | needed | none | none | none | needed |
  | `dividend`, `interest`, `other_income`, `other_expense`, `cap_gain_*` | may have | none | none | none | needed |

- **Arithmetic.** The total is quantity x price, plus the commission, or less it for `sell`; accrued interest on a purchase or
  sale from Money counts as part of it. Of quantity, price and quantity x price, any one must be what the other two
  give, exactly calculated and rounded half-up to its own scale (10^-8, 10^-10, the currency's minor unit). So 3 units for
  100.00 at 33.3333333333 is right, and a total a cent off is not (`INVESTMENT_TOTAL_MISMATCH`). It is not checked when the security is in
  another currency than the account, as no rate is recorded, nor when a change leaves the figures as they were: Money's
  prices are rounded to six places.
- **Cash** (D3) is in the account the request names. Without one, it is in the linked account (whichever of the two names
  the other) that is open and not value-only: the one the investment account names, else the first in list order. Without any it is in the investment account itself.
  The cash account's currency must be the investment account's (`INVESTMENT_CASH_CURRENCY`), a linked one's too. The amount and
  void flag always follow the transaction. The date and memo do while they are the same as its own, so a settlement date
  from Money stays. The cash's cleared state is its own. A change that names no account leaves the cash where it is, and a
  transaction without cash (from Money, or whose cash a re-import took: D15) stays without.
- **Versions, a retried create and reconciled transactions** are as for ordinary transactions. The question of D22 is asked
  when a reconciled cash transaction would change its amount or void flag, move or go.
- **Payee, accrued interest, classifications and Money's ids** are not in the request and are kept. The income category is
  cleared when the activity changes.

## 5. MoneyRedux review

| Feature | Verdict | Why |
|---|---|---|
| Payee aliases (`PayeeName`, match types, one default) | **Change** | Kept: several names per payee and the five match types. The display name moves to `payee.name`, so "exactly one default" needs no trigger. Added `priority`; aliases are unique per match type and pattern, not globally (MoneyRedux made every name globally unique) |
| Per-split tax flag, expense type, notes | **Change** | Kept on the split, but as nullable overrides of the category's values, so changing a category's tax flag updates its transactions. Split notes are the split `memo` |
| Classifications on transactions and splits | **Change** | Kept at both levels; any number of dimensions instead of two fixed columns pointing at the category table |
| Account groups | **Keep** | `account_group`, seeded and localisable |
| Financial institutions (held at) | **Keep** | `institution`; download settings added later |
| Favourite accounts | **Keep** | `account.is_favourite` |
| `Account.AccountNumber` (plain text) | **Change** | Last four digits by default; the full number only on opt-in, in an envelope column ready for encryption (D11) |
| Credit limit, minimum payment, payment due day | **Keep** | As integer cents and a day (−1 for last day added) |
| Last statement date | **Change** | Derived from `statement`, which v1 adds; a stored copy would drift |
| Account interest rate (`DOUBLE`) | **Change** | `annual_rate_e6`; loans get dated `loan_rate` history |
| Loyalty programs linked to accounts and payees | **Keep** | `loyalty_program`, `account.loyalty_program_id`, `loyalty_program_payee` (earn rate as scaled integers), `loyalty_award` |
| Currency table with base currency | **Change** | ISO code as key, `minor_units`; prefix, suffix and separators dropped (`Intl` formats by locale); base currency on `book` rather than an `IsBaseCurrency` flag and trigger |
| Exchange rates (one per pair, `DOUBLE`) | **Change** | Dated history, `rate_e12` integer |
| Seed data separate from schema (`Values`, per culture) | **Keep** | Seed files per locale, loaded by the app when a book is created, never by migrations (section 7) |
| Sync keys and last-updated by triggers | **Change** | `uid` made by the app (UUIDv7, sortable) instead of a v4 built in SQL; timestamps in epoch ms instead of .NET ticks; triggers still maintain them; MoneyRedux's "cannot change" guards dropped (the data layer owns these columns) |
| `AccountTransaction.ToAccountID` transfers | **Drop** | Replaced by split-level transfer pairs (D1) |
| Fixed two `Classification` columns | **Drop** | D4 |
| `AccountType` rows with headings | **Drop** | Kinds are a fixed enum; headings are i18n keys |
| `InvestmentTransactionType` / `InvestmentType` rows | **Change** | Enums in code with i18n labels; the activity list grows to Money's 23 |
| `ExpenseType` with `Income`, `Investments`, `Taxes`, `Ignored` | **Change** | Only `necessary` and `discretionary` remain (Money's meaning); income is the category's `kind`; tax is the tax flag |
| `DECIMAL`/`DOUBLE` amounts | **Drop** | Integer cents; quantities `_e8`, prices `_e10`, rates `_e6`/`_e12` |
| `IsUserModifiable` on categories | **Change** | `role` marks the categories code needs; those cannot be deleted, but can be renamed |

## 6. Staging to app mapping

Staging version 18. The importer creates one `import_run`, maps each staging row and keeps the Money id in `mny_id`.
"Counted" means the import logs a count by reason, as the extractor does. The core ledger (institutions to
classifications on transactions) is `server/.../imports/MnyImport`; its counts are the `ImportCount` constants and its
stops the `ImportException.Reason` constants. Into a book that already has a Money import it re-imports instead (D15). A first import refuses a book that already has a ledger
(accounts, categories, payees, institutions, classifications or transactions): it makes the whole ledger, so it runs
before any starter categories are seeded (section 7). Staging holds every amount in hundredths, so it also refuses a
book whose base currency has other than two decimal places.

### 6.1 Entity by entity

| Staging | App | Notes |
|---|---|---|
| `meta` | `import_run.source_version`, `counts_json`; `source_identity` to `book.mny_identity`; `source_file_id` to `book.mny_file_identity`; `source_mtime` to `import_run.source_saved_at_ms`, `extracted_at` to `import_run.source_extracted_at_ms` | refuse a `schema_version` or `user_version` other than 18; a file without `source_identity`, `source_mtime` or `extracted_at`; and a `source_mtime` later than `extracted_at` (D15b) |
| `institution` | `institution` | `name`, `notes` as is; `is_hidden` not stored (counted when set) |
| `account` | `account` | `kind` as is; `closed_on` as is; `related_account_id`, `institution_id`, `is_favourite`, `credit_limit_cents`, `notes` as is; `src_limit_cents` dropped (counted when set on a non-card account); `currency_code` = the book's base currency (open question 5); `account_group_id` from the kind's `account_kind_default` (counted when there is none); `include_in_forecast` 1 for bank, cash and credit card, but 0 for a bank or cash account linked to an investment account, whichever of the two holds the link (3.2) |
| `account.is_paid_in_full`, `statement_day` (staging 11) | `account.payment_rule` `statement_balance` with `statement_day` (D20) | only for a card paid in full whose closing day is known (counted): the rule needs the day. An open card paid in full without one is counted and keeps the amount on its bill, until the user sets both the day and the rule on the card. A card not paid in full gets neither. Set after the next-bill check (6.2), which compares with Money's amounts; the bill keeps its own amount and `amount_method`. `last_statement_on`, `src_cpm` not stored |
| `account.opening_balance_cents` | `txn` `kind = 'opening'` + one split | skipped when 0; `posted_on` = `opened_on`, `reconciled`, one uncategorised line; inserted before the standard transactions |
| `loan` | `loan` + `loan_rate` | one `loan_rate` effective `opened_on` (none when the rate is null); `interest_rule` from the payment schedule, the one active schedule with a line that transfers to the loan (staging 13), and to no other loan, and one line in the loan's interest category: monthly x 1 → `monthly_rate`, weekly x n → `daily_365`, else `manual`. No rate, not exactly one such schedule, one staging did not work out (its `amount_method` is not `loan`), or one next due by the loan's `opened_on` (staging counts the opening debt before that day, the app does not): `manual`, counted, and the payment schedule keeps its staged lines. An interest category the import skipped: stop |
| `category` | `category` | `depth` = the staging row's level, not counting Money's headings (0 for no parent or a heading; deeper than 2: stop); `kind` as staged, except a sub-category whose staged kind differs from its parent's takes the parent's (the app's triggers require it; counted). A staging category row whose id is also a `classification_value` id is skipped and counted (money-notes says staging may still carry Money's classification headers as childless top-level categories) |
| `category` with `is_grouping` (staging 12) | none | Money's INCOME and EXPENSE headings (D4), counted. A category under one is top level, with its own staged `kind`. A line of a transaction or schedule, a loan's interest category or a budget line that names a heading gets no category, each counted (`*_CATEGORY_GROUPING`); a budget line is then known by its name, or the stand-in below. Staging carries no category on investment activities |
| `payee` | `payee` | top-level rows (`parent_id` null) only; `is_hidden` as is |
| `payee` with `parent_id` (staging 7) | `payee_alias` on the parent's payee, `exact`, priority 0 | Money's hidden name variations (verified on the synthetic sample). A variation with its payee's own name (ignoring case) adds nothing, counted; one repeated under the same payee is added once, counted. Stop on: a variation that is not hidden, a variation of a variation, a transaction whose payee is a variation, or the same variation under two payees |
| `txn` | `txn` `kind = 'standard'` | `cleared_state`, `is_void`, `number`, `memo`, `payee_id` as is (staging has the `number` as Money shows it since #722; a re-import puts right one imported before); inserted in staging `id` order |
| `txn.schedule_id`, `schedule_occurrence_on` (staging 9) | `txn.schedule_id` (the app schedule with that `mny_id`), `schedule_occurrence_on` as is | set once the schedules are written, a void payment included; each link counted. A link with no occurrence date (staging's `BILL_LINK_OCCURRENCE_UNKNOWN`), or to a schedule the import did not write, is dropped and counted: `posted_on` is not put in its place, as Money never said which occurrence was paid. The links, staged less dropped, are checked against the app's (`COUNT_MISMATCH`) |
| `txn.transfer_txn_id` | a synthesised one-line uncategorised split on each side (staging gives transfers no splits), the two lines linked by `transfer_split_id` | each synthesised split is counted |
| `txn_split` | `txn_split` | `split_no` → `line_no`; `memo` as is |
| `split_transfer` | `txn_split.transfer_split_id` pair: the split line ↔ the one line of `transfer_txn_id` | staging stores that transaction as an ordinary one with one uncategorised line for its whole amount, so that line is linked (no line is synthesised). A categorised split line, or another shape on the other side: stop |
| `classification` | `classification` | `mny_slot` = staging `slot` (from `CT.ctid`, verified on the synthetic sample; `fldTrn` is not the slot); `sort_order` = slot. A row with no slot (Money's category dimension) is not a classification: skipped and counted; a value of it stops the import |
| `classification_value` | `classification_value` | `parent_id` (staging 7) as is, parents first. Null `classification_id`: the classification of the one slot it is used in (counted). Used in both slots, or in none, or the slot has no classification: stop |
| `txn_classification` | `txn_classification` | `slot` → the classification with that `mny_slot`, which must be the value's own (else stop) |
| `txn_split_classification` | `split_classification` | as above |
| `investment_txn` | `txn` `kind = 'investment'`, `amount_cents` 0, no splits + `investment_txn` | header: `account_id`, `posted_on`, `payee_id`, `memo`, `is_void` as is, `cleared_state` `uncleared`. Detail: `src_security_id` → `security_id`; `src_act` → `activity` (table in 3.5); `amount_cents` → `total_cents`; `quantity_e6` x 100 → `quantity_e8`; `price_micros` x 10,000 → `price_e10`; `commission_cents` as is; `interest_cents` → `accrued_interest_cents`; `src_lot_type` → `lot_method` once its codes are known, else null and counted. Money signs `amount_cents` from the holding's side (verified on the synthetic sample), so `total_cents` is its absolute value; the sign must agree with the activity (not positive for sells, income, return of capital, reinvestments and short sells; not negative for buys, other expenses, short covers and added shares), else stop. An unknown `src_act`, a null `src_security_id` on an activity that needs a security, a negative quantity, price or commission, or a payee that is a variation: stop |
| `investment_txn.transfer_txn_id` | `txn_split.investment_txn_id` on the cash txn's split | that cash `txn` must exist, be neither a transfer nor a split transfer, have exactly one uncategorised split and be the cash leg of one activity only; otherwise stop. Each link counted |
| `investment_txn.transfer_investment_id` | `investment_txn.transfer_txn_id` | both sides must point at each other, else stop; pairs counted |
| `security` | `security` | `is_hidden`, `is_closed`, `kind` as is (staging maps it from `SEC.sct`; a code it does not know is `other`, counted there); currency = base |
| `security_price` | `security_price` | `price_micros` x 10,000 → `price_e10`; `source` `list` → `import`, `transaction` → `transaction` |
| `holding` | not stored | used as an import check: each account and security's net quantity from the imported non-void activities (`Holdings.ADDS` less `REMOVES`) must equal `quantity_e6` x 100; staging leaves out holdings of 0 or less, so a holding it lacks must not be positive. Its `price_as_of` and `value_cents` (staging version 10, the extractor's exact value) are not stored either: they reach the check through `v_account_value` |
| `investment_lot` | `investment_lot` (+ `lot_disposal` when `closed_on` or `src_close_htrn` is set) | `quantity_e6` x 100; `opened_on` as is, else the opening activity's date (neither: stop); `src_open_htrn` → `open_txn_id` (a lot without one counted); `cost_cents` null (from the opening transaction), except when the lot holds part of the opening activity's quantity: its share of the total, rounded half-up (counted). A lot of quantity 0 (Money keeps them for short sales, verified on the synthetic sample) is skipped and counted; a negative one stops. A closed lot gets one disposal of its whole quantity on `closed_on`, else the closing activity's date (neither: stop), with `src_close_htrn` as its closing transaction (counted when null). `src_open_lot_id` (Money's lot chains, unverified) dropped and counted |
| `schedule` | `schedule` | `amount_method` (staging 9): `fixed` and `card_spending` as is, `average` with its `estimate_count`; `amount_cents` is the current figure for every method, and the next-bill check (6.2) uses it. `loan` for a loan's payment schedule (the `loan` row above) whose rule is not `manual`; staging's `loan` on any other schedule becomes `fixed` with staging's lines, counted. This settles open question 6 for the schedule fields; per-occurrence exceptions are still not staged (6.3); dates, counts, `auto_enter`, `is_active` as is, and `auto_enter_days` (staging 14), more than 31 made 31, counted; a negative `occurrences_done`, or a payee that is a variation: stop and report counts |
| `schedule.transfer_account_id` | `schedule_split.transfer_account_id` on the one uncategorised line; a schedule with no staged lines gets a synthesised one carrying the whole amount (counted); lines but not exactly one uncategorised: stop | a bill that is a transfer as a whole; staging gives it no lines |
| `schedule_split` | `schedule_split` | `transfer_account_id` (staging 13) as is; a line with a category too: stop. For a loan payment the app works out (rule not `manual`), the first line that transfers to the loan gets `loan_part` `principal` and the line in the loan's interest category `interest` |
| `budget` (live row) | `book.budget_start_month` from `starts_on` | `mode`, `frequency`, `ends_on` and `src_*` dropped and counted. Leftover (not live) budgets, with their groups and items, are counted and dropped: they hold nothing a user sees |
| `budget_group` | `budget_group` | live budget's groups only; `other` kind: stop and report. The book has no seeded budget groups beside them (section 7) |
| `budget_item` | `budget_line` | live budget's items only; a group that is not one of the live budget's: stop; `monthly_cents` not stored: used as a check against the computed figure; `linked_item_id`, `src_*` dropped and counted. No category and no name: the stand-in name `#` and the Money id, counted. Not custom with a null `amount_cents`, `frequency` or `interval_count`: stop and report counts. A `starts_on` that is not a real date (staging checks only its shape): stop and report counts |
| `budget_item_month` | `budget_line_month` | |
| `savings_goal` | `savings_goal` | null `name` gets the stand-in `#` and the Money id, counted; null `amount_cents` maps to null `target_cents` (Money allows a goal with no amount), and so does an amount of 0 or less, counted. A `target_on` that is not a real date: stop and report counts |
| `loyalty_program` | `loyalty_program` | `memo` → `notes`, `url` → `website`, `is_closed` as is. `unit` from `src_unit`: unknown code → `other`, counted. `expiry_months` = `src_period_expire` rounded half-up when it is a whole number of months, else null and counted (unit of the REAL unverified); 0, or a value that rounds to 0, → null (no expiry), counted. Two programs whose names are equal ignoring case: stop and report counts (`name` is unique) |
| `loyalty_award` | `loyalty_award` | `expire_entered` → `is_expiry_entered`; `txn_id` null (not in staging); `src_type` counted |
| `v_chk_*` | app `v_chk_*` | re-run after import; any row fails the import |

### 6.2 Checks after import

Every account's balance equals staging's `v_account_balance`; every investment account's value equals
`v_account_value`; `v_holding` equals `holding`; schedule totals and split totals pass. Counts reconcile with
staging, by reason.

The core-ledger import runs, inside its transaction: every account's app `v_account_balance` against staging's
(`BALANCE_MISMATCH`); the rows of each table it writes against the staged rows less those skipped
(`COUNT_MISMATCH`); every app view named `v_chk_*` empty (`CHECK_FAILED`). A failure rolls back the whole import
and logs the check's name and a count, never a value.

The investments, loans, schedules and budget add, in the same transaction: each holding against staging's
(`HOLDING_MISMATCH`); each investment account's value, by staging's `v_account_value` rule (its own balance, plus
each positive holding at its security's latest price, plus the balances of the non-investment accounts linked to it
in either direction; no value when a held security has no price), against `v_account_value`
(`ACCOUNT_VALUE_MISMATCH`); each active schedule's next bill, from the app's occurrence rules and the booked balances
(which give a loan payment's split), against the staged `next_due_on`, amount and lines (`SCHEDULE_MISMATCH`). A
schedule staged as active whose next date is past its end date, or whose occurrences are all done, has ended in the
app and has no next bill: counted, not checked (staging marks it ended only once its end date has passed). Each
budget line's monthly figure against the staged `monthly_cents` (`BUDGET_MONTHLY_MISMATCH`).

### 6.3 What staging does not carry (and what is lost)

Nothing staging holds is lost. These v1 fields have no source in staging; each needs a staging addition (raw
archive has the data) or stays empty:

| App field | Money source (raw archive) | Without it |
|---|---|---|
| `account.currency_code`, `security.currency_code`, `exchange_rate` | `CRNC`, `CRNC_EXCHG`, `ACCT`/`SEC` currency | every account in the base currency |
| `institution.website`, `phone`, `contact_name` | `FI.haddr` into `ADDR` (unverified: empty in the sample) | empty |
| `account_number_last4`, `account_number_secret` | `ACCT.mNum`, scrambled with one key per file (D11a) | last four since staging 15, with the marker account (D11a, #13); the full number since staging 16, only on opt-in (D11) |
| `category.is_tax_related`, `expense_type`, `is_hidden` | `CAT.fTax`, `lType`, `fHidden`, in staging since 17 (#5) | the import does not use them yet (#734): not tax-related, no expense type, hidden categories shown |
| `txn.schedule_id`, `schedule_occurrence_on` where staging has no occurrence date | `TRN.iinst` (negative, or no date the rule gives) | that payment not linked (counted); imported since staging 9 (#6, #106) otherwise |
| `schedule_exception` | per-occurrence `BILL` rows: not yet told apart from series edits; staging 9 counts them (#6) | none (Money's next date is still right) |
| `investment_txn.category_id`, classifications on investment rows | `TRN` | default role categories |
| `security_split` | Money's split records (table not yet identified) | holdings still right (staging nets them); split history absent |
| `loyalty_award.txn_id`, `member_number` | `AWD`, `PGM` | empty (member numbers deliberately not staged) |
| `statement` | — | none: Money keeps no statement history; reconciled flags are kept |

## 7. Seed data

Loaded by the app when it creates a new book, not by Flyway, so migrations stay data-free and seed files can be
localised. A Money import creates the book with currencies and account groups only; categories come from Money, plus
any `role` categories it lacks.

Setup without an import loads all four files (`BookSetup.create`, D18.9). A category the user made before that, with the
kind, parent and name of a starter one, is kept and stands in for it; it takes the starter one's `role`.

Budget groups in a Money import (confirmed 2026-12-10, issue #180): the import never loads `budget_group.csv`. The
book's budget groups are the live Money budget's own, written by the importer with their Money ids, names and order,
and nothing more. There is nothing to fill in, unlike the `role` categories: nothing in the app needs a group of any
kind to exist (the budget screen, still to be built, shows a line with no group under "Other" and lets the user add
groups). Seeding as well would put empty starter groups beside Money's own. Mapping Money's groups onto the seeded ones by kind and name was rejected:
the names rarely match (Money's are its own and in Money's language, and a budget has many spending groups), a matched
row must take Money's name, order and id anyway, and unmatched starter groups would stay as empty extras. It would also
break D15: a re-import builds a fresh copy that carries over only the currencies, account groups and their kind
defaults, and matches budget groups by Money id alone.

| File | Localised | Contents |
|---|---|---|
| `seed/currency.csv` | no | ISO 4217 code, minor units, historic flag (names from `Intl`) |
| `seed/<locale>/account_group.csv` | yes | name, sort order, default for which kinds (stored as `account_kind_default` rows, D16) |
| `seed/<locale>/category.csv` | yes | key path (`expense/food/groceries`), name, kind, expense type, tax flag, role |
| `seed/<locale>/budget_group.csv` | yes | kind, name, sort order |

Path: `server/src/main/resources/seed/`. `budget_group.csv` comes after its table (V3), with book creation (issue #56). Locale lookup falls back `en-AU` → `en`. Ships with `en` in v1 (and
`en-AU` if the starter categories differ, e.g. superannuation). Account kinds and investment activities are not
seeded: they are fixed enums with i18n labels.

## 8. Later features: where they fit

| Feature | Fits by | New tables or columns |
|---|---|---|
| Downloaded transactions | `txn.external_id` (unique per account), `payee_alias` matching, `import_run` | `download_connection` (per institution), `institution` OFX fields |
| Automatic prices and rates | `security_price.source`, `exchange_rate.source = 'download'` | price source settings |
| Sync and undo | `uid`, `updated_at_ms`, `deleted_row` | `change_log`, `device` |
| Attachments | anything with a `uid` | `attachment` (owner table + uid, sha256, mime, size); files outside the database |
| QIF, OFX, other importers | `import_run`, `external_id` | per-importer reference columns if needed |
| Column encryption (account numbers) | `account_number_secret` envelope version byte (D11) | `book_key`; a migration that re-writes version 0 values |
| Whole-file encryption | SQLite 3.46 floor, built-ins only, `org.sqlite` confined to the connection factory (D12); designed in D18 | no table for the file itself: a key at connection open, the key file beside the book, and a one-time copy into an encrypted file (D18.6); `book_key_wrap.holder` gains `book` with D11's tables (D18.2) |

## 9. Open questions

Decided on 2026-12-04:

| # | Question | Decision |
|---|---|---|
| 1 | Keys | integer `id` (`AUTOINCREMENT`) + app-made UUIDv7 `uid` (D7) |
| 2 | Opening balance | a dated `kind = 'opening'` transaction (D8) |
| 3 | Financial-year start, first day of week | per user (`user_setting`) |
| 4 | Users and credentials | user list in the book file; credentials in a separate server file |
| 5 | Money files with several currencies | extend staging to read `CRNC`, `CRNC_EXCHG` and account and security currencies (staging issue) |
| 6 | Staging gaps in 6.3 | raise staging issues |
| 7 | Crypto and precision | crypto as securities; quantities `_e8`, prices `_e10` (D14) |
| 8 | Leftover Money budgets | dropped on import, counted |
| 9 | Lots | `investment_lot` + `lot_disposal` |
| 10 | Stock splits | staging reads Money's split records, from a synthetic sample with a split, before the v1 import (issue #8) |
| 11 | Advanced-mode Money budgets | lines imported as they are (frequency, custom months, groups) |
| 12 | Exchange-rate scale | `rate_e12` (D9) |
| 13 | Who may reveal full account numbers | each opted-in user has their own wrap of the data key, plus one recovery key (D11) |
| 14 | Classification values | sub-values (`classification_value.parent_id`) |
| 15 | Transfer sides' dates | may differ; the UI keeps them equal unless the user separates them (D1) |
| 16 | `_e12` and the new scales in `CLAUDE.md` | yes |
| 17 | Importer's plain-text files when the book is encrypted | written to a temporary folder and deleted after import; also encrypted with a per-run key on every server import, whatever the book's state (D18.7, built in #275) |
| 18 | JDBC driver | xerial now; CI job against sqlite-jdbc-crypt; choose again when encryption is built (D12). Chosen 2026-12-12: sqlite-jdbc-crypt, SQLCipher 4 format (D18.1) |
| 19 | Export container | `age` with a passphrase (D13) |
| 20 | Opt-in full account numbers before encryption exists | yes, with a warning (D11) |

Decided on 2026-12-12 (issue #265, D18):

| # | Question | Decision |
|---|---|---|
| 21 | Recovery key for an encrypted book | the file's data key itself, so it opens the book without the key file (D18.3) |
| 22 | Default for new books | encrypted; *Continue without a password* needs a confirmation; a plain book shows a lasting notice (D18.9) |
| 23 | Server mode unlock | in the browser, over TLS or loopback; optionally at start from a machine key file outside the data folder (D18.5) |
| 24 | Import from a password-protected Money file | the same password for the book by default; another, or none, if the user chooses (D18.10) |

All open questions are answered.
