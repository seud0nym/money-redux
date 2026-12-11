# App schema design

Status: **confirmed 2026-12-05.** Migrations follow this document. Any later departure updates this document in the
same PR as the migration.

Sources: `CLAUDE.md`, `docs/architecture.md`, `importer/mny/docs/staging-schema.md` and `schema/*.sql` (staging
version 5), `importer/mny/docs/money-notes.md`, and the original MoneyRedux schema (`MoneyRedux.DB/Resources/Schema`).
Worked only from schemas, docs and synthetic examples.

Contents: 1 conventions · 2 diagrams · 3 tables · 4 decisions (D11–D13: security) · 5 MoneyRedux review · 6 staging mapping · 7 seed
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
| Deletes | Hard delete, recorded in `deleted_row` by trigger. "Hidden" and "closed" are states, not deletes (D7). Anything history refers to (payee, category, classification value, security, account) is `RESTRICT`: hide it, or merge it into another first |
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

Enums used in several tables:

| Enum | Values |
|---|---|
| `frequency` | `once`, `daily`, `weekly`, `semi_monthly`, `monthly`, `yearly` (with `interval_count`: fortnightly = `weekly` 2, quarterly = `monthly` 3) |
| `cleared_state` | `uncleared`, `cleared`, `reconciled` |
| `category_kind` | `income`, `expense` |
| `expense_type` | `necessary`, `discretionary` (Money's `CAT.lType` 0 and 1) |

## 2. Diagrams

### 2.1 Whole schema (relationships only)

```mermaid
erDiagram
  book ||--|| currency : "base currency"
  app_user ||--|| user_setting : has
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
| `mny_identity` | TEXT | yes | the Money file the book was imported from (D15): staging's `meta.source_identity`, a SHA-256 in lowercase hex of the file's MSISAM salt, never its name; set by the first import, null before. Sensitive: the hash does not hide the salt, so never logged or returned (docs/privacy-and-logging.md) |
| `created_at_ms`, `updated_at_ms` | INTEGER | no | |

#### `app_user`

People who use this book. Credentials and OIDC configuration are not stored here (open question 4).
Standalone mode has one row. Made on first use, not with the book (D17): in v0.1, which has no login, the server
ensures the `local` user whenever it opens the book.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `subject` | TEXT UNIQUE | no | `local` in standalone; local account name or OIDC `sub` in server mode |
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
| `currency_code` | FK `currency` RESTRICT | no | |
| `opened_on` | TEXT date | no | |
| `closed_on` | TEXT date | yes | `>= opened_on`; closed accounts keep history and drop out of pickers |
| `related_account_id` | FK `account` SET NULL | yes | an investment account's linked cash account. `CHECK (related_account_id != id)` |
| `is_value_only` | INTEGER | no | value kept by valuation adjustments (D5), for asset and investment accounts |
| `is_favourite` | INTEGER | no | |
| `include_in_forecast` | INTEGER | no | no column default: the data layer sets it from the kind (1 for bank, cash, credit card) |
| `sort_order` | INTEGER | no | |
| `account_number_last4` | TEXT | yes | last four characters as the institution shows them; for display and download matching (D11). `CHECK (length(account_number_last4) <= 4)` |
| `account_number_secret` | BLOB | yes | the full number, only if the user opts in, as a versioned envelope (D11). Never indexed, never logged, never in a query predicate |
| `credit_limit_cents` | INTEGER | yes | credit card, `>= 0` |
| `minimum_payment_cents` | INTEGER | yes | credit card, `>= 0` |
| `payment_due_day` | INTEGER | yes | 1–31 or -1 (last day) |
| `annual_rate_e6` | INTEGER | yes | informational rate for bank or card accounts; may be negative. Loans use `loan_rate` |
| `loyalty_program_id` | FK `loyalty_program` SET NULL | yes | the program this card earns into |
| `notes` | TEXT | yes | |
| `mny_id` | INTEGER UNIQUE | yes | `hacct` |

`CHECK`: `credit_limit_cents`, `minimum_payment_cents` and `payment_due_day` are null unless `kind = 'credit_card'`; `annual_rate_e6` is null for `loan` and `investment`; `is_value_only` is 0 unless `kind` is `asset` or `investment`.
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
`updated_at_ms`). A writer that changes only the transaction's lines, or the other side of one of its transfers,
moves it itself with `SET revision = revision + 1`, which stamps nothing: `updated_at_ms` means only that the row's
own data changed, which is what a re-import compares to find edits made in the app.

Indexes: `(account_id, posted_on, id)` (register, balances), `(payee_id)`, `(statement_id)`, `(schedule_id,
schedule_occurrence_on)`, unique `(account_id, external_id) WHERE external_id IS NOT NULL`, unique `(account_id)
WHERE kind = 'opening'`.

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

A reconciliation against one bank or card statement.

| Column | Type | Null | Notes |
|---|---|---|---|
| std | | | |
| `account_id` | FK `account` CASCADE | no | |
| `statement_on` | TEXT date | no | statement ending date |
| `opening_balance_cents` | INTEGER | no | as printed on the statement |
| `closing_balance_cents` | INTEGER | no | as printed |
| `status` | TEXT enum | no | `open` (in progress), `done` |
| `finished_at_ms` | INTEGER | yes | |
| `adjustment_txn_id` | FK `txn` SET NULL | yes | balancing adjustment, if the user accepted one |
| `notes` | TEXT | yes | |

Unique `(account_id, statement_on)`; unique `(account_id) WHERE status = 'open'`.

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

The effect table lives in code (an enum), not in the database. Holdings are derived (`v_holding`), not stored.

#### `investment_lot`, `lot_disposal`

Tax lots. A lot opens on an add activity; disposals close all or part of it.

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
| `amount_cents` | INTEGER | no | next payment, signed for `account_id` |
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
| Estimated amounts | `amount_method` + `estimate_count`; `amount_cents` holds the current figure | Recompute only: the forecast needs a stored figure |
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
  | Forgotten password | Unlock with the recovery key: a random key shown once when encryption is turned on, for the user to print or put in a password manager, with its own wrap row. Then set a new password. With neither, the full numbers are lost; last four digits and everything else are unaffected |
  | Several users (server mode) | Each user allowed to reveal numbers gets their own wrap of the same data key; removing a user deletes their wrap. Who may reveal is open question 13 |
  | Suspected key exposure (rotation) | A new data key is made; envelopes are re-encrypted under it in one transaction, and the old key is deleted. `key_id` in each envelope says which key it uses, so a rotation interrupted part-way still decrypts |
  | Earlier exports | Each export carries the wraps that existed when it was made (D13), so it opens with the password in use then. The app says so when the password is changed |

  The same KDF and wrap format protects encrypted exports (D13), so one password scheme covers both.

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
- Backups use the driver's online backup or `VACUUM INTO`, which keep the source's encryption. Never copy the
  file while it is open.

JDBC driver:

| Option | For | Against |
|---|---|---|
| **`org.xerial:sqlite-jdbc`** | The standard, actively developed; jOOQ and Flyway are tested with it; SQLite security fixes arrive first | No encryption |
| `io.github.willena:sqlite-jdbc` (sqlite-jdbc-crypt) | A fork of xerial with the same API and `org.sqlite.JDBC` class, on SQLite3 Multiple Ciphers, which can read and write SQLCipher 4 files | One maintainer; maintained (it follows SQLite versions) but not actively developed: releases come in bursts with gaps of months, so SQLite security fixes can wait; its native binaries come from one person's build |
| Zetetic's SQLCipher for Java | Official SQLCipher; follows xerial releases | Commercial licence; awkward for an MIT project |

**Recommendation: xerial now; choose the encryption driver when encryption is built.** What keeps the option open
is the schema and code discipline above, not the driver: the SQLite floor, built-in functions only, and `org.sqlite`
classes used only inside the connection factory. Swapping to a fork with the same API is then a dependency change.
A non-blocking CI job runs the test suite against sqlite-jdbc-crypt (opening one keyed file, and one written by
SQLCipher's own CLI with `cipher = sqlcipher`, `legacy = 4`), so drift shows up early. When encryption ships, the
choice is made again on the state of both forks at that time.

Related, outside the schema: the importer's `raw.sqlite` and `staging.sqlite` are unencrypted copies of the Money
data. When the book is encrypted, the import writes them to a temporary folder and deletes them afterwards
(open question 17).

### D13. Encrypted exports and backups

The architecture's portable export is a versioned zip of JSON. Every export and backup is encrypted with a
password the user chooses.

| Need | Design |
|---|---|
| Container | The zip is encrypted as a stream inside an outer container. Not zip's own AES (WinZip AE-2), which leaves entry names and sizes in clear. **Recommended:** the `age` v1 format with a passphrase (scrypt) recipient: an open specification, streamed in 64 KiB authenticated chunks (exports of any size, no full copy in memory), and readable with the `age` CLI without the app. Java implementation: `jagged`. Alternative: a custom header (magic, version, Argon2id parameters, salt) + AES-256-GCM in chunks; this matches D11's KDF but has to be specified and reviewed by us |
| Inside the zip | `manifest.json`: export format version, app schema version, book `uid`, created time, and each file's name, row count and SHA-256. One JSON file per table, rows keyed by `uid`, references by `uid` (integer ids are local). Attachments later under `attachments/<uid>`, never under the user's file name |
| Left out | `deleted_row`, `import_run.counts_json`, user credentials |
| Secrets | `account_number_secret` is exported as stored (an envelope). An encrypted envelope stays encrypted, and its wrapped key goes in the export (`book_key`), so restoring needs the book password as well as the export password |
| Full backup | `VACUUM INTO` a temporary file, then the same container. A SQLCipher book is backed up with its own key and encrypted again for transport |
| Wrong password, damage, tampering | Detected by the container's authentication before any row is read. Restore checks the manifest hashes and the `v_chk_*` views, and only then replaces the live book |

### D15. Re-importing a Money file (confirmed 2026-12-05)

While a user still keeps their books in Money, they re-import the same file to bring the app up to date. Money is
the source of truth for everything that came from it:

| Row | On re-import |
|---|---|
| In Money, not in the app (new `mny_id`) | Inserted |
| In both, different in Money | Updated to Money's values |
| In both, edited in the app since the last import | Replaced by Money's values; counted and reported (`replaced_app_edits`) |
| In the app, gone from Money | Deleted, or hidden when app-created rows still refer to it (a payee or category); counted |
| Created in the app (`mny_id` is null) | Never touched |

- Rows are matched only by table and `mny_id`. A re-import of a different Money file (another file's ids) is refused:
  `book` records the source file's identity (the MSISAM salt at header offset 0x72 hashed, never the file name).
- "Edited in the app since the last import" = `updated_at_ms` later than the previous `import_run`'s finish time.
- Each re-import is one `import_run` with counts per table and action in `counts_json`; it runs in one transaction,
  so a failure changes nothing.
- Reconciliation states come from Money while it is the source; the app's own reconciliation (deferred past v0.1)
  only applies to app-created rows until the user stops importing.

How it is done (`server/.../imports/Reimport`, issue #27):

- The staging file is imported in full into a book in memory, by the first import's code and with all its checks.
  That copy is what Money holds now; it is held in memory only (temporary storage too), never in a file. The book is then made to match it.
- Keys: an imported row's `mny_id`; an account's opening balance transaction (D8, no `mny_id`) by its account; a row
  of a child table by its parent's key and its place in the parent: `txn_split` and `schedule_split` by line number,
  `txn_classification` and `split_classification` by classification, `payee_alias` by match type and pattern,
  `loan_rate` by date, `security_price` by date (only rows with `source = 'import'`), `budget_line_month` by month,
  `lot_disposal` by order within its lot, `investment_txn` and `loan` one per parent. A child row belongs to its
  parent: one the app added to an imported row is replaced like any other edit. A price from elsewhere on a day
  Money also has a price is replaced by Money's (counted as a replaced app edit).
- Every column of an imported row is Money's (references compared by the referred row's key) except the columns
  Money does not hold, which stay the app's: `institution` website, phone and contact; `account` group, forecast
  flag, sort order, value-only flag, account number (`account_number_last4` and `account_number_secret`), minimum
  payment, due day, rate and loyalty program; `category` expense type, tax flag, hidden flag, role and sort order;
  `payee` default category and notes; `classification_value.is_hidden`; `security` exchange, tax-exempt flag,
  maturity and notes; `txn` external id and schedule link (`schedule_id`, `schedule_occurrence_on`; see below);
  `investment_txn.lot_method` (Money's lot type is not imported); `txn_split` tax flag and expense type;
  `savings_goal.notes`. Where Money changes a kind the schema ties them to (an account that is no longer a credit
  card, a category no longer an expense), the app's values it no longer allows are cleared. Everything else the
  import writes, schedule and loan settings included, is Money's and is reset to Money's value.
- Schedule links (issue #106): a transaction's link to the schedule occurrence it paid is the app's, but Money's
  link fills one the book's imported transaction lacks (`schedule_id` null), once the schedules are written: a book
  imported before links were imported gets them, and a new Money payment arrives linked. A link the book has is
  kept, whether the app set it or an earlier import did, even where Money's differs or Money has none. A link
  cleared in the app is not remembered: the next re-import fills it again from Money's. A fill on a row not otherwise
  written counts as an update. A schedule gone from Money goes even while transactions link to
  it: their `schedule_id` is cleared and `schedule_occurrence_on` kept (`ON DELETE SET NULL`). A schedule's
  `amount_method` and `estimate_count` are Money's, like the rest of the schedule.
- "Hidden instead of deleted" applies to payees, categories, securities and classification values (the tables with
  `is_hidden`). A row of any other table gone from Money that rows made in the app still use stops the re-import
  (`DELETED_ROW_IN_USE`, with its Money id), and nothing changes.
- An app row in the way of Money's (an account made in the app with the name of a new Money account) stops the
  re-import (`WRITE_FAILED`). So does a row to hide whose name a row Money added has taken (`HIDDEN_NAME_TAKEN`).
- Rows made in the app are not changed by a Money change either. A category whose kind Money changes takes its
  subcategories with it (the schema's cascade), so one with a subcategory made in the app stops the re-import
  (`APP_ROW_CONFLICT`, with the category's Money id). A transfer the app made from an imported line added a
  one-line transaction in the other account; when Money's line no longer points to it, that transaction goes with
  the edit, as when the app removes a transfer, before any link is written (counted as a deleted transaction; the
  line's update counts the replaced edit). If that transaction has more lines, the re-import stops
  (`APP_ROW_CONFLICT`). An expense type the schema's cascade clears from an imported subcategory (its parent became
  income) comes back when Money moves it under an expense category.
- A book whose first import recorded no identity (one imported before `book.mny_identity` existed) cannot be
  re-imported (`BOOK_IDENTITY_MISSING`), unless the user confirms in the request that the staging file comes from
  the book's own Money file. The staging file's identity is then recorded in the re-import's transaction, so a
  failed re-import records nothing, and the run's `counts_json` says so (`identity_adopted`); later re-imports
  check it as usual. A book that has an identity never takes another, confirmed or not (`DIFFERENT_FILE`).
- Order: rows gone from Money that nothing uses are deleted before any write (a category moved deeper must not
  still hold a subcategory Money deleted); rows are written in the fresh copy's order, shallower categories first;
  unique values (names, an investment activity's cash leg) are given up before they move. A row already hidden by an earlier re-import, whose name nothing needs, is left as it is. The
  budget's start month (`book.budget_start_month`) is Money's and is set and checked with the rows.
- The identity guards against importing the wrong Money file by mistake; it is not proof of origin. A staging file
  is trusted as the importer's own output from a file the user chose (four salt bytes can also repeat between
  files).
- Money keeps the salt at 0x72 when it edits and saves a file, and when it restores a backup (verified on a real
  file, `importer/mny/docs/money-notes.md`); a new file gets a different one.
- `counts_json`: `{"replaced_app_edits": n, "identity_adopted": 0 or 1, "tables": {"<table>": {"inserted", "updated", "deleted", "hidden",
  "replaced_app_edits"}}, "money": {<the first import's counts for this file>}}`.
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
if either is missing, in one transaction, and never changes existing rows. In v0.1 there is no login in either mode,
so the server ensures the user with subject `local` (display name `local`) every time it opens a book, standalone or
server, with the machine's default locale; the household shares that user until login exists. With login, a user
is ensured at their first sign-in with their subject. `BookSetup.create` makes no user.

Settings defaults for a new user come from the locale, reduced to language, script and region (`en` when it names
no language):

| Setting | Default |
|---|---|
| `locale` | the reduced tag, e.g. `en-AU` |
| `first_day_of_week` | the locale's CLDR week data (`WeekFields`), e.g. 1 for `en-AU`, 7 for `en-US` |
| `fy_start_month`, `fy_start_day` | by region: AU 1 July, NZ 1 April, GB 6 April; any other region, or none, 1 January |

The user changes any of them in the app; later starts with another machine locale do not overwrite them.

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

Staging version 10. The importer creates one `import_run`, maps each staging row and keeps the Money id in `mny_id`.
"Counted" means the import logs a count by reason, as the extractor does. The core ledger (institutions to
classifications on transactions) is `server/.../imports/MnyImport`; its counts are the `ImportCount` constants and its
stops the `ImportException.Reason` constants. Into a book that already has a Money import it re-imports instead (D15). A first import refuses a book that already has a ledger
(accounts, categories, payees, institutions, classifications or transactions): it makes the whole ledger, so it runs
before any starter categories are seeded (section 7). Staging holds every amount in hundredths, so it also refuses a
book whose base currency has other than two decimal places.

### 6.1 Entity by entity

| Staging | App | Notes |
|---|---|---|
| `meta` | `import_run.source_version`, `counts_json`; `source_identity` to `book.mny_identity`; `source_mtime` to `import_run.source_saved_at_ms`, `extracted_at` to `import_run.source_extracted_at_ms` | refuse a `schema_version` or `user_version` other than 10; a file without `source_identity`, `source_mtime` or `extracted_at`; and a `source_mtime` later than `extracted_at` (D15b) |
| `institution` | `institution` | `name`, `notes` as is; `is_hidden` not stored (counted when set) |
| `account` | `account` | `kind` as is; `closed_on` as is; `related_account_id`, `institution_id`, `is_favourite`, `credit_limit_cents`, `notes` as is; `src_limit_cents` dropped (counted when set on a non-card account); `currency_code` = the book's base currency (open question 5); `account_group_id` from the kind's `account_kind_default` (counted when there is none); `include_in_forecast` 1 for bank, cash and credit card |
| `account.opening_balance_cents` | `txn` `kind = 'opening'` + one split | skipped when 0; `posted_on` = `opened_on`, `reconciled`, one uncategorised line; inserted before the standard transactions |
| `loan` | `loan` + `loan_rate` | one `loan_rate` effective `opened_on` (none when the rate is null); `interest_rule` from the payment schedule, the one active schedule that transfers to the loan and has a line in the loan's interest category: monthly x 1 → `monthly_rate`, weekly x n → `daily_365`, else `manual`. No rate, or not exactly one such schedule: `manual`, counted. Staging 7's schedule lines carry no transfer account, so on Money files every loan is `manual` today and its payment schedule keeps its staged lines. An interest category the import skipped: stop |
| `category` | `category` | `depth` = the staging row's level (0 for no parent; deeper than 2: stop); `kind` as staged, except a sub-category whose staged kind differs from its parent's takes the parent's (the app's triggers require it; counted). A staging category row whose id is also a `classification_value` id is skipped and counted (money-notes says staging may still carry Money's classification headers as childless top-level categories) |
| `payee` | `payee` | top-level rows (`parent_id` null) only; `is_hidden` as is |
| `payee` with `parent_id` (staging 7) | `payee_alias` on the parent's payee, `exact`, priority 0 | Money's hidden name variations (verified on the synthetic sample). A variation with its payee's own name (ignoring case) adds nothing, counted; one repeated under the same payee is added once, counted. Stop on: a variation that is not hidden, a variation of a variation, a transaction whose payee is a variation, or the same variation under two payees |
| `txn` | `txn` `kind = 'standard'` | `cleared_state`, `is_void`, `number`, `memo`, `payee_id` as is; inserted in staging `id` order |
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
| `security` | `security` | `is_hidden`, `is_closed`, `kind` as is (staging leaves `kind` `other` until it maps `SEC.sct`); currency = base |
| `security_price` | `security_price` | `price_micros` x 10,000 → `price_e10`; `source` `list` → `import`, `transaction` → `transaction` |
| `holding` | not stored | used as an import check: each account and security's net quantity from the imported non-void activities (`Holdings.ADDS` less `REMOVES`) must equal `quantity_e6` x 100; staging leaves out holdings of 0 or less, so a holding it lacks must not be positive. Its `price_as_of` and `value_cents` (staging version 10, the extractor's exact value) are not stored either: they reach the check through `v_account_value` |
| `investment_lot` | `investment_lot` (+ `lot_disposal` when `closed_on` or `src_close_htrn` is set) | `quantity_e6` x 100; `opened_on` as is, else the opening activity's date (neither: stop); `src_open_htrn` → `open_txn_id` (a lot without one counted); `cost_cents` null (from the opening transaction), except when the lot holds part of the opening activity's quantity: its share of the total, rounded half-up (counted). A lot of quantity 0 (Money keeps them for short sales, verified on the synthetic sample) is skipped and counted; a negative one stops. A closed lot gets one disposal of its whole quantity on `closed_on`, else the closing activity's date (neither: stop), with `src_close_htrn` as its closing transaction (counted when null). `src_open_lot_id` (Money's lot chains, unverified) dropped and counted |
| `schedule` | `schedule` | `amount_method` (staging 9): `fixed` and `card_spending` as is, `average` with its `estimate_count`; `amount_cents` is the current figure for every method, and the next-bill check (6.2) uses it. `loan` for a loan's payment schedule (the `loan` row above) whose rule is not `manual`; staging's `loan` on any other schedule becomes `fixed` with staging's lines, counted (every Money loan is `manual` until staging carries the principal line's transfer, #101). This settles open question 6 for the schedule fields; per-occurrence exceptions are still not staged (6.3); dates, counts, `auto_enter`, `is_active` as is; a negative `occurrences_done`, or a payee that is a variation: stop and report counts |
| `schedule.transfer_account_id` | `schedule_split.transfer_account_id` on the one uncategorised line; a schedule with no staged lines gets a synthesised one carrying the whole amount (counted); lines but not exactly one uncategorised: stop | for a loan payment, the transfer line gets `loan_part = 'principal'` and the line in the loan's interest category `interest` |
| `schedule_split` | `schedule_split` | |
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
| `account_number_last4`, `account_number_secret` | `ACCT.mNum`, scrambled with one key per file (D11a) | empty until the importer unlocks account numbers (D11a, #13); then last four always, the full number only on opt-in |
| `category.is_tax_related`, `expense_type`, `is_hidden` | `CAT.fTax`, `lType`, `fHidden` | not tax-related, no expense type, hidden categories shown |
| `txn.schedule_id`, `schedule_occurrence_on` where staging has no occurrence date | `TRN.iinst` (negative, or no date the rule gives) | that payment not linked (counted); imported since staging 9 (#6, #106) otherwise |
| loan payment `schedule_split.transfer_account_id` | `BILL` → `TRN_XFER` for the principal line | every loan imports with `interest_rule` `manual`; its payment schedule keeps Money's lines |
| `schedule_exception` | per-occurrence `BILL` rows: not yet told apart from series edits; staging 9 counts them (#6) | none (Money's next date is still right) |
| `investment_txn.category_id`, classifications on investment rows | `TRN` | default role categories |
| `security.kind` | `SEC.sct` | `other` |
| `security_split` | Money's split records (table not yet identified) | holdings still right (staging nets them); split history absent |
| `loyalty_award.txn_id`, `member_number` | `AWD`, `PGM` | empty (member numbers deliberately not staged) |
| `statement` | — | none: Money keeps no statement history; reconciled flags are kept |

## 7. Seed data

Loaded by the app when it creates a new book, not by Flyway, so migrations stay data-free and seed files can be
localised. A Money import creates the book with currencies and account groups only; categories come from Money, plus
any `role` categories it lacks.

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
| Whole-file encryption | SQLite 3.46 floor, built-ins only, `org.sqlite` confined to the connection factory (D12) | none: a key at connection open, and a one-time `sqlcipher_export` re-key |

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
| 17 | Importer's plain-text files when the book is encrypted | written to a temporary folder and deleted after import |
| 18 | JDBC driver | xerial now; CI job against sqlite-jdbc-crypt; choose again when encryption is built (D12) |
| 19 | Export container | `age` with a passphrase (D13) |
| 20 | Opt-in full account numbers before encryption exists | yes, with a warning (D11) |

All open questions are answered.
