# Staging schema

`staging.sqlite` is the extractor's output and its contract with any consumer: a loader for a budgeting app, a
report, an export. This page explains what each table means, the units and signs it uses, and what can be null. The
DDL in `schema/0001_staging.sql` to `schema/0018_source_file_id.sql` is the authority. Where this page and the DDL disagree,
the DDL wins and this page is wrong.

Staging is target-neutral. It drops nothing Money holds that the extractor understands. A consumer filters what it
cannot use; the extractor never filters for a target.

## The file

- **Built fresh on every run** from a copy of the Money file. Staging is disposable: anything a consumer must
  remember between runs (row hashes, its own id map) belongs in the consumer's own state, not here.
- **Only published when it passes.** The extractor builds staging in a temp file and moves it into place only when
  every count reconciles with the raw archive and every integrity check passes. A failed run leaves the previous file
  untouched, so a `staging.sqlite` that exists has passed.
- **Version.** `PRAGMA user_version` and `meta.schema_version` are both `18`. The schema files are applied in order,
  and each later file only adds tables and columns. A consumer should check the version and refuse one it does not
  know.
- **SQLite 3.37 or later.** All tables are `STRICT`. Open the file read-only, with `PRAGMA foreign_keys = ON` if you
  want the references checked. The `ON DELETE` rules in the DDL only matter to someone who edits the file, and nobody
  should.
- **Where the rest lives.** Everything Money holds, including the rows staging leaves out, is in the raw archive
  (`raw.sqlite`), every Money table copied untouched.

## Conventions

| What | Rule |
|---|---|
| Ids | Money's own handles: `account.id` is `hacct`, `txn.id` is `htrn`, and so on (each table says which). Stable across runs of the same file, so a consumer can key its state on them. |
| Money | `INTEGER` cents (`*_cents`). Never floating point. |
| Sign | From the owning account's point of view: positive into the account, negative out of it. Budget amounts follow Money: income positive, spending negative. |
| Quantities | `INTEGER` units × 1,000,000 (`*_e6`). |
| Prices | `INTEGER` dollars × 1,000,000 (`*_micros`). |
| Rates | `INTEGER` percent × 1,000,000 (`annual_rate_e6`: 6.5% is 6,500,000). |
| Dates | `TEXT` `YYYY-MM-DD`. No times. |
| Currency | Single currency. The file holds no currency column. |
| Flags | `INTEGER` 0 or 1 (`is_*`). |
| `src_*` columns | A raw Money code or bit field, kept as stored, so a consumer can re-derive what staging decided. Staging never relies on a `src_*` column's meaning unless this page says the meaning is verified. |
| Text | Names are trimmed. Names that Money left empty get a stand-in such as `Account 12`, and duplicates that must be unique get a suffix such as ` (2)`. The extractor counts each such change. |

"Verified" below means checked against Money's own screens or reports, on the real file or on synthetic samples (see
`docs/money-notes.md`). "Unverified" means taken from Money's schema as other tools document it; the extractor logs
counts so it can be checked.

## Run metadata

### `meta`

Key and value pairs about the run. It holds no financial data and never the source file's name or path.

| Key | Value |
|---|---|
| `schema_version` | `18` |
| `extractor_version` | the extractor's version |
| `extracted_at` | when the raw archive was made, UTC ISO-8601 |
| `source_size_bytes` | size of the Money file |
| `source_mtime` | the Money file's modification time, UTC ISO-8601 |
| `source_identity` | the file's identity (version 8): SHA-256, lowercase hex, of the 4-byte MSISAM salt at header offset 0x72. The salt differs between files. Money often keeps it when it saves the file or restores a backup of it, but can replace it (see `money-notes.md`), so another value does not prove another file: compare `source_file_id` then. It is a guard against a mistake, not a unique id: two files share it if their salts happen to match (about 1 in 2^32), and a re-import would then accept the other file. Never the file's name; but the hash does not hide the salt (2^32 values), so a consumer must not log it |
| `source_file_id` | Money's own id for the file (version 18): SHA-256, lowercase hex, of `DHD.mguidFile` as text in upper case. It stayed the same when Money replaced the salt. That another file has another id is not verified, so a consumer should check the contents too. Absent when the file has none. Never log it |

## Accounts

### `account`

One row per Money account (`ACCT`), open or closed. The `_MoneyRedux` marker account and the old
`_Twilite` row, which hold a key, are left out.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hacct` |
| `name` | no | Unique, ignoring case |
| `kind` | no | `bank`, `credit_card`, `cash`, `asset`, `liability`, `investment` or `loan`, from `ACCT.at` 0 to 6 in that order (mapping unverified; counted per code) |
| `opened_on` | no | Money's open date. If Money has none, or it is after the first transaction, the first transaction's date is used. |
| `closed_on` | yes | For a closed account, its last transaction's date (or `opened_on` if it has none). Null while open. |
| `opening_balance_cents` | no | Money's opening balance |
| `related_account_id` | yes | Money's linked account: for example, the cash account paired with an investment account |
| `src_type` | yes | raw `ACCT.at` |
| `institution_id` | yes | the institution the account is held at (`ACCT.hfi`; verified on the sample). Null when Money has none; an id that names no institution is dropped and counted |
| `is_favourite` | no | Money's favourite-account flag (`ACCT.fFavorite`; found on the sample, not yet checked against Money's favourites list) |
| `credit_limit_cents` | yes | a credit card's limit, unsigned (`ACCT.amtLimit` negated: Money stores it negative; verified on the sample's cards). 0 when Money stores 0. Null on other kinds, and on a card whose `amtLimit` is null or positive (counted) |
| `src_limit_cents` | yes | raw `ACCT.amtLimit` in cents, as Money stores it, on every kind. On other kinds its meaning is not known: the sample's report shows it unchanged as the "Limit" of bank and liability accounts. A non-zero value on a non-card account is counted |
| `notes` | yes | the account's comment (`ACCT.mComment`), as stored (unverified: empty on every sample account) |
| `is_paid_in_full` | yes | Version 11. 1 when a credit card is paid in full each period, 0 when not (`ACCT.cpm` 1 and 0; verified on the sample's cards). Null on other kinds, and on a card with no code or one not seen yet (counted) |
| `statement_day` | yes | Version 11. The day of the month a credit card's statement closes, 1 to 31 (a shorter month closes on its last day) or -1 for the last day of every month. Money has no such setting: it is worked out from the statement the card was last balanced against, so it is null for a card never balanced (counted when the card is paid in full) and on other kinds |
| `last_statement_on` | yes | Version 11. The end date of that statement (`ACCT.dtEndRec`). Null exactly when `statement_day` is |
| `src_cpm` | yes | Version 11. Raw `ACCT.cpm`, on every kind; null when the file has no such column |
| `account_number_state` | no | Version 15. `none`: Money has no number for the account. `decoded`: `account_number_last4` has its end. `locked`: Money has one that could not be read, as the file has no `_MoneyRedux` account, that account has the wrong number, or this number is unusual (a character outside Latin-1, or one of `:;<=>?`) |
| `account_number_last4` | yes | Version 15. **Sensitive: never log or report it.** The last four letters and digits of the account number (`ACCT.mNum`), fewer if it has fewer. Set exactly when the state is `decoded` |
| `account_number_full` | yes | Version 16. **Sensitive: never log or report it.** The whole account number as Money shows it, without control characters, at most 40 characters. Null on every account unless the run was given `--full-account-numbers`; then set when the state is `decoded` |

The cash balance of an account is `opening_balance_cents` plus every non-void `txn.amount_cents`
(`v_account_balance`). This matched Money's balance on every account of the real file.

### `institution`

One row per financial institution (`FI`), whether an account uses it or not.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hfi` |
| `name` | no | Unique, ignoring case |
| `notes` | yes | `FI.mComment`, as stored (unverified: empty in the sample) |
| `is_hidden` | no | `FI.fHidden` (unverified: 0 in the sample) |

### `loan`

Loan terms, one row per `loan` account.

| Column | Null | Meaning |
|---|---|---|
| `account_id` | no | the loan account |
| `annual_rate_e6` | yes | annual interest rate, percent × 1,000,000 |
| `payment_cents` | yes | the regular payment, unsigned |
| `balloon_cents` | yes | the final balloon payment, unsigned |
| `payment_count` | yes | payments in the term |
| `interest_category_id` | yes | the category Money uses for the interest |

Money's interest on a payment (verified on every payment of eight sample loans) is the balance before the payment ×
rate ÷ 100 × a fraction of a year, rounded half-up to cents:

| Payments | Fraction of a year |
|---|---|
| every n weeks | 7n ÷ 365 |
| twice a month | 1 ÷ 24 |
| every n months (monthly, quarterly, every four months) | n ÷ 12 |
| every n years | n |

Daily payments have no known rule.

## Categories and payees

### `category`

Money's category tree, up to three levels, hidden categories included (transactions can use them).

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hcat` |
| `parent_id` | yes | null for a top-level category |
| `name` | no | The leaf name only ("Groceries", not "Food : Groceries"). Unique under its parent, ignoring case. |
| `kind` | no | `income` or `expense`, from `CAT.lType` (0, 1 expense; 2, 3 income; unverified). A category with no type takes its parent's kind, or its children's if they agree, else `expense`. |
| `is_grouping` | no | Version 12. 1 for Money's two headings, INCOME and EXPENSE, which every other category is under: a row with no parent and `CAT.lType` -1 that is not a classification value (verified on the sample). They are told by that and not by name, which differs by language. They say what `kind` says, so a consumer can leave them out and take the categories under them, each with its own `kind`, as the top level: names there are unique for each kind, ignoring case. A heading's own `kind` comes from its children, so it is `expense` when they disagree. Money can use a heading like any category: transaction and schedule lines, budget lines and loans may name one |
| `is_tax_related` | no | Version 17. `CAT.fTax`: "Include on Tax Reports" in Money (verified on the sample) |
| `is_hidden` | no | Version 17. `CAT.fHidden`: Money keeps the row of a category the user deletes, hidden (verified on the sample for one nothing used). Transactions can name a hidden category (seen in the real file) |
| `expense_type` | yes | Version 17. `necessary` or `discretionary`, from `CAT.lType` 0 or 1 (verified on the sample). An expense category with no type stored (`lType` -1) is `necessary`, as Money shows it. Null for income, for the two headings, and for an expense with an unknown code |
| `src_ltype` | yes | Version 17. Raw `CAT.lType`. -1 on the headings, and on categories Money stores no type for |

Money keeps classification values in the same table as categories. Those rows are staged in `classification_value`,
not here.

### `payee`

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hpay` |
| `name` | no | Not unique: Money allows two payees with the same name |
| `parent_id` | yes | the payee this row is a name variation of (`PAY.hpayParent`; verified on the sample). Null for an ordinary payee; one that names no payee, or the row itself, is dropped and counted |
| `is_hidden` | no | `PAY.fHidden`. Money's name variations are hidden rows with a `parent_id`; a hidden row with no parent is **(unverified)** |

## Transactions

### `txn`

One row per side of a cash transaction (Money `TRN`). These rows are left out, and counted by reason:
- split lines (they become `txn_split` rows);
- investment transactions (they go to `investment_txn`);
- bill templates and Money's other internal rows (`grftt` bits 14, 17, 18, 19 or 21);
- rows with no account, or no usable date.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `htrn` |
| `account_id` | no | |
| `posted_on` | no | |
| `number` | yes | cheque or reference number, as Money shows it (without the marker and padding of `TRN.szId`) |
| `payee_id` | yes | |
| `memo` | yes | |
| `amount_cents` | no | signed for this account |
| `transfer_txn_id` | yes | The other side of a transfer. Both sides point at each other, are in different accounts and sum to zero. |
| `cleared_state` | no | `uncleared`, `cleared` or `reconciled` |
| `is_void` | no | 1 for a voided transaction. It is kept, but counts nowhere: not in balances, splits or checks. |
| `src_flags` | no | raw `grftt` (bit 8 void; others in `docs/money-notes.md`) |
| `schedule_id` | yes | Version 9. The schedule a bill payment was entered from (`TRN.hbillHead`). Null for any other row, and for a payment whose schedule was not staged (counted). A void payment keeps its link. |
| `schedule_occurrence_on` | yes | Version 9. The date the schedule's rule gives the occurrence paid. Money keeps the occurrence's number (`TRN.iinst`), not its date; staging works the date out with the rule `next_due_on` uses. It is usually, but need not be, `posted_on` (an early or late payment; counted). Null when it cannot be worked out (counted). |
| `src_bill_iinst` | yes | Version 9. Raw `TRN.iinst` of a bill payment: the occurrence paid, 0 the first (a negative value is kept, with no occurrence date) |

A transfer between two accounts is two rows. A transfer whose other side is one line of a split transaction is an
ordinary row here, linked through `split_transfer`.

### `txn_split`

The category breakdown of a transaction. Every non-void transaction that is not a transfer has at least one split,
and its splits sum to its amount. A transaction with no Money split lines gets one split, `split_no` 0, carrying its
own category. If Money's split lines do not add up, an uncategorised split carries the difference (Money shows it as
unassigned).

| Column | Null | Meaning |
|---|---|---|
| `txn_id`, `split_no` | no | key; `split_no` 0, 1, 2 … in Money's order |
| `category_id` | yes | null: uncategorised |
| `amount_cents` | no | signed as the transaction |
| `memo` | yes | the split line's memo |

### `split_transfer`

A transfer from one split line to a transaction in another account.

| Column | Null | Meaning |
|---|---|---|
| `txn_id`, `split_no` | no | the split line |
| `transfer_txn_id` | no | the transaction on the other side: in a different account, with the opposite amount |

### Classifications

Money's two optional tags on a transaction or split line, beside its category.

- **`classification`**: `id` (`CT.hct`), `name`, `slot` (1 or 2: the slot whose values it holds; `CT.ctid`, verified on
  the sample), raw `src_fld` (`CT.fldTrn`, not the slot) and raw `src_ctid`. Money's category dimension (`ctid` 0) is a
  row too, with no slot.
- **`classification_value`**: `id` (the `CAT.hcat` of the value), `classification_id` (null if unknown), `name`, and
  `parent_id` (the value it is a sub-value of, in the same classification; null for a top-level value). A `CAT` row is
  a value when its `hct` names a classification with a slot; a row whose `hct` is null or names no `CT` row is a value
  when it is top level, has no income/expense type and no children (how values were found before `hct` was read).
- **`txn_classification`**: `txn_id`, `slot` (1 or 2, Money's two classification slots) and `value_id`.
- **`txn_split_classification`**: the same per split line, keyed by `txn_id`, `split_no` and `slot`.

Classifications on investment transactions are not staged yet. They are counted, and the values are in the raw
archive.

## Investments

### `investment_txn`

Money's investment transactions (`grftt` bit 4): buys, sells, dividends, share adds and removes. The amount is not
cash in the account. When cash moves, Money records it as a separate transaction (usually in the linked cash
account), and `transfer_txn_id` points at it. These rows are not in `v_account_balance`.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `htrn` |
| `account_id` | no | the investment account |
| `posted_on` | no | |
| `src_security_id` | yes | raw `hsec`; join to `security.id` |
| `src_act` | yes | Money's activity code (table in `docs/money-notes.md`) |
| `amount_cents` | no | Money's amount, exact, as stored |
| `payee_id`, `memo` | yes | |
| `transfer_txn_id` | yes | the cash-side transaction |
| `transfer_investment_id` | yes | the other side of a transfer between investment accounts |
| `is_void` | no | |
| `src_flags` | no | raw `grftt` |
| `quantity_e6` | yes | units, unsigned as Money stores them (the activity code gives the direction) |
| `price_micros` | yes | price per unit |
| `commission_cents`, `interest_cents` | yes | |
| `src_lot_type` | yes | raw `TRN_INV.lott` |

### `security`

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hsec` |
| `name` | no | |
| `symbol` | yes | |
| `kind` | no | From Money's type code: 1 `share`, 2 `managed_fund`, 3 and 5 `bond`, 4 and 9 `cash`, 7 `index`, 10 `other`. `other` too for no code or one not seen yet (counted as `SECURITY_TYPE_UNKNOWN`) |
| `is_closed` | no | Always 0 for now |
| `src_type` | yes | raw `SEC.sct` |
| `is_hidden` | no | hidden in Money |

### `security_price`

One price per security per day: the latest entered wins.

| Column | Null | Meaning |
|---|---|---|
| `security_id`, `as_of` | no | key |
| `price_micros` | no | not negative |
| `source` | no | `list` from Money's price list. `transaction` for a security with no price-list entry: its latest transaction price, which Money shows as its last price. |

### `holding`

Today's holdings, computed from the whole investment history: add codes raise the quantity, remove codes lower it,
and shorts are netted in, as Money's Portfolio Manager does (verified). Only positive positions appear; a computed
negative position is left out and counted.

| Column | Null | Meaning |
|---|---|---|
| `account_id`, `security_id` | no | key |
| `quantity_e6` | no | more than 0 |
| `price_as_of` | yes | the date of the security's latest price, the one the holding is valued at (version 10). Null when the security has no price. |
| `value_cents` | yes | `quantity_e6` times that price, in cents: exact, rounded half away from zero to the cent (version 10). The extractor works it out in Java; no view multiplies. Null when the security has no price, or when the value does not fit in 64-bit cents (then `price_as_of` is set). Either way the holding has no usable value. |

### `investment_lot`

Money's tax lots (`LOT`). `id` is `hlot`; `account_id`, `security_id` and `quantity_e6`; `opened_on` and `closed_on`
(null while open); and raw `src_open_htrn`, `src_close_htrn`, `src_open_lot_id` and `src_type`.

## Schedules

### `schedule`

Money's scheduled bills, deposits and transfers, as they stand now (Money keeps a row per edit; staging keeps the
current state). Account, payee, amount, memo and categories come from the bill's template transaction.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hbill` of the bill's head row |
| `account_id` | yes | null: a bill with no "pay from" account |
| `transfer_account_id` | yes | Set for a bill that is a transfer as a whole, which has no `schedule_split` lines. A transfer among a bill's lines is on the line. |
| `payee_id`, `memo` | yes | |
| `amount_cents` | no | The next payment, signed for `account_id`. An estimated bill uses Money's estimate. |
| `frequency`, `interval_count` | no | Every `interval_count` × `frequency`: fortnightly is `weekly` 2, quarterly `monthly` 3, twice a year `monthly` 6. `semi_monthly` is twice a month. |
| `month_day`, `month_day_2` | yes | day of the month (-1 = last day); the second for `semi_monthly` |
| `start_on` | no | first occurrence |
| `next_due_on` | no | next unpaid occurrence, as Money shows it (verified on 32 of the real file's 33 bills) |
| `end_on` | yes | |
| `max_occurrences`, `occurrences_done` | | a bill with a fixed number of payments |
| `auto_enter` | no | Money enters it automatically |
| `auto_enter_days` | no | Version 14. How many days before the due date Money enters it; 0 is the due date itself, and always the value when `auto_enter` is 0 |
| `is_active` | no | 0 once ended, abandoned (long overdue), or on or transferring as a whole to a closed account. A line that transfers to one does not end the schedule. |
| `src_frq`, `src_frq_inst` | yes | raw `frq` and `cFrqInst` |
| `amount_method` | no | Version 9. How the amount is worked out: `fixed` (as Money holds it); `average` (Money's average of the last `estimate_count` payments; `amount_cents` is the current figure); `card_spending` (a credit card payment taking the card planner's estimated spending); `loan` (principal and interest worked out from the loan's terms for each payment; `schedule_split` holds the next one). A card payment with an amount of its own is `fixed`. |
| `estimate_count` | yes | Version 9. Payments averaged, for `average` only |
| `src_est_inst` | yes | Version 9. Raw `BILL.cEstInst` (-1: not estimated) |
| `src_cc_pmt` | yes | Version 9. Raw `TRN.fCCPmt` of the template: 1 for a credit card payment; null when the file has no such column |

Schedules whose frequency staging cannot represent are left out and counted.

Money keeps a row per edit of a schedule, from the occurrence edited on. An edit of one occurrence alone (moved or
skipped) cannot yet be told apart from an edit of the series, so staging has no per-occurrence exceptions: it counts
each later row (on the series' date, or moved) and each schedule with a skip recorded, and the raw archive keeps
them. `next_due_on` already allows for them.

### `schedule_split`

The schedule's lines, summing to `amount_cents`: `schedule_id`, `split_no` (from 0), `category_id`, `amount_cents`,
`memo` and `transfer_account_id` (version 13), the account a transfer line's other side is in, null for any other line.
A transfer line to an account that was not staged has none, and is counted.

For a loan payment, the principal line transfers to the loan account, which ties the schedule to its loan. The
principal and interest lines are worked out for the next due date from the loan's terms and the rule under `loan`; the
schedule's `amount_method` is then `loan`. A loan with no rate, or paid daily, keeps Money's template lines.

## Budgets

Money's budget, Essential or Advanced, and its savings goals.

### `budget`

One row per Money budget (`BGT`). A file has one live budget. Other rows are left over from switching between
Essential and Advanced and hold nothing a user sees.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hbgt` |
| `mode` | no | `essential` or `advanced` |
| `is_live` | no | 1 for the budget Money uses (`BGT.bf` bit 2); exactly one when any budget exists |
| `frequency`, `interval_count` | yes | the budget's period |
| `starts_on`, `ends_on` | yes | |
| `src_flags`, `src_steps`, `src_frq`, `src_frq_inst` | yes | raw `bf`, `grfBgtStep`, `frq`, `cFrqInst` |

### `budget_group`

Money's budget groups, such as Regular income, Food or Debt.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hbgtbkt` |
| `budget_id` | no | |
| `kind` | no | `income`, `expense`, `debt`, `transfer_in`, `transfer_out`, or `other` for a code not seen yet |
| `name` | no | |
| `src_type` | yes | raw `bbt` |

### `budget_item`

A budget line: an amount per period for a category, or a named line with no category.

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hbgtitm` |
| `budget_id` | no | |
| `group_id`, `category_id` | yes | |
| `name` | yes | Money's name for the line, when it stores one (often null on subcategory lines) |
| `amount_cents` | yes | Amount per period (every `interval_count` × `frequency`). Ignored when `is_custom` is 1. |
| `is_custom` | no | 1: amounts set month by month, in `budget_item_month` |
| `monthly_cents` | yes | Money's monthly figure (verified, below). Null when not known, such as for `once`. |
| `frequency`, `interval_count` | yes | as for `schedule` |
| `starts_on` | yes | |
| `alert_cents` | yes | Money's alert amount |
| `linked_item_id` | yes | Money's linked line; not a foreign key |
| `src_type`, `src_flags`, `src_frq`, `src_frq_inst` | yes | raw `bif`, `grfFlags`, `frq`, `cFrqInst` |

Money's monthly figure is rounded half-up, with a year of 365.25 days, for a line every n periods:

| Frequency | Monthly figure |
|---|---|
| `daily` | amount × 365.25 ÷ n ÷ 12 |
| `weekly` | amount × 365.25 ÷ (7n) ÷ 12 |
| `semi_monthly` | amount × 2 |
| `monthly` | amount ÷ n |
| `yearly` | amount ÷ (12n) |
| custom | sum of the 12 months ÷ 12 |

A group's monthly total on Money's budget screen is the sum of its lines' rounded figures. The budget screens also
show lines made from scheduled bills (loan payments under Debt, for example). Those are `schedule` rows, not budget
items.

### `budget_item_month`

The amounts of a custom line by calendar month: `item_id`, `month` (1 = January, whatever month the budget starts)
and `amount_cents`.

### `savings_goal`

| Column | Null | Meaning |
|---|---|---|
| `id` | no | `hsavgoal` |
| `budget_id` | yes | |
| `name` | yes | |
| `target_on` | yes | the date to reach the goal by |
| `amount_cents` | yes | the target amount |

## Loyalty programs

- **`loyalty_program`**:
  - `id` (`hpgm`), `name`, `is_closed`, `memo`, `url`;
  - raw `src_type`, `src_unit` and `src_period_expire`.
  - Membership numbers are not staged.
- **`loyalty_award`**:
  - `id` (`hawd`), `program_id`, `account_id` (null if none);
  - `awarded_on`, `units_e6` (points or miles × 1,000,000), `memo`;
  - `expires_on`, `expire_entered`, and raw `src_type`.

## Views

| View | Gives |
|---|---|
| `v_txn_register` | each transaction with its account's running balance, in date then id order |
| `v_account_balance` | cash balance per account |
| `v_holding_value` | each holding with its latest price: `holding`'s `price_as_of` and `value_cents`, and that price's `price_micros`. No arithmetic (version 10; before it, the view multiplied in floating point and could be a cent out). |
| `v_account_value` | the value per account as Money shows it: cash, plus holdings, plus, for an investment account, its linked cash account's balance (verified on all of the real file's investment accounts). It sums the stored `holding.value_cents`. Null when a holding has no usable value (no price, or too large); `unpriced` counts those holdings. Beyond 64-bit cents, SQLite stops its holdings sum with an integer overflow error and turns its final addition into a float; the extractor's own checks add up in Java. |

## Integrity checks

Each `v_chk_*` view must return no rows. The extractor runs every one at the end of each run and does not publish
staging if any returns rows. A consumer can rerun them.

| View | Checks |
|---|---|
| `v_chk_transfers` | both sides of a transfer point at each other, are in different accounts and sum to zero |
| `v_chk_split_totals` | a non-void, non-transfer transaction's splits sum to its amount |
| `v_chk_schedule_totals` | a schedule's splits sum to its amount |
| `v_chk_split_transfers` | a split transfer joins two accounts with opposite amounts |
| `v_chk_budget_live` | exactly one live budget when any budget exists |
| `v_chk_classification_slots` | a value of a known classification is used only in that classification's slot; a sub-value is in its parent's classification |
| `v_chk_schedule_amount_method` | a schedule has `estimate_count` exactly when its `amount_method` is `average` |
| `v_chk_txn_schedule` | a transaction with an occurrence date has a schedule |
| `v_chk_schedule_line_transfers` | a schedule's line does not transfer to the schedule's own account, and a schedule whose `amount_method` is `loan` has a line that transfers to a loan |
| `v_chk_holding_value` | a holding's `price_as_of` is its security's latest price date (null when it has none) |

The run also checks that every staged table's row count reconciles with the raw archive, counting the rows left out
by reason. It logs only counts and pass or fail, and exits 1 if verification fails.

## Not in staging

These stay in the raw archive:
- bill templates and Money's other internal transaction rows;
- the history of edits to a schedule, including edits of one occurrence (counted);
- membership numbers;
- classifications on investment transactions;
- any Money table staging does not model.

Each row staging leaves out or changes is counted in the run's log by reason, so a consumer can tell "Money had none"
from "staging left it out".
