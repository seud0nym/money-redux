# importer/mny: Microsoft Money importer (Java)

Maven module of the money-redux build (Java 25, set in the parent `pom.xml`). Dependencies: `jackcess` 5.0.4, `jackcess-encrypt` 5.0.2 (which brings in Bouncy Castle
`bcprov-jdk18on`) and `sqlite-jdbc-crypt` (`io.github.willena:sqlite-jdbc`), the server's driver.

Output contract: `schema/0001_staging.sql`. The importer must not depend on `server/` or `web/`.

## Build

```
mvn -B verify -pl importer/mny -am   # from the repo root: runs the tests, builds importer/mny/target/importer-mny.jar
```

## `raw`: archive every Money table

```
java -jar importer/mny/target/importer-mny.jar raw --money <file.mny> --out <dir> [--work <dir>] [--logs <dir>]
```

1. Copies the Money file into a private directory of its own, checks the copy is the same size, and marks it
   read-only. The directory is made in the system temp folder, or in the folder given with `--work <dir>`. Give a
   local folder that is not shared or synced, outside the repo: on Windows the copy takes that folder's permissions,
   and a run that is killed leaves the copy (`mb-extract-*`) there for you to delete.
2. Opens the copy read-only with jackcess-encrypt (the password, if any, comes from `MONEY_PASSWORD`).
3. Copies every table into `<dir>/raw.sqlite.tmp`, unchanged.
4. Checks, table by table: the declared row count, the rows read, the rows written and `COUNT(*)` in SQLite must all
   be equal, the column counts must match, and SQLite's `integrity_check` must pass.
5. Only then renames the file over `<dir>/raw.sqlite` (file mode `rw-------`, or on Windows an ACL for its owner
   alone). If anything fails, the previous `raw.sqlite` stays as it was and the temp file is deleted.
6. Deletes the Money copy.

If the drive of `--out` cannot keep a file to its owner (FAT or exFAT, such as many USB sticks, and some network
shares), nothing is written and the run stops with `reason=OUTPUT_FILE_PERMISSIONS`: use a folder on another drive. This
goes for `staging.sqlite` and the private report too (`docs/architecture.md`, Importer output files).

Run it with Money closed, from the repo root so logs go to the git-ignored `logs/`. Keep `--out` outside the repo
or under the ignored `data/`.

```
read -rs -p "Money password: " MONEY_PASSWORD; echo; export MONEY_PASSWORD
java -jar importer/mny/target/importer-mny.jar raw --money ~/money-private/file.mny --out ~/money-private
unset MONEY_PASSWORD
```

Exit codes: 0 pass, 1 verification failed (nothing published), 2 usage, 3 failure, 4 out of memory.

### Archive format

Each Money table becomes a SQLite table with the same name and columns, holding its rows in Jackcess read order.

| Access type | SQLite | Stored as |
|---|---|---|
| BOOLEAN | INTEGER | 0 or 1 |
| BYTE | INTEGER | 0 to 255 (Access bytes are unsigned) |
| INT, LONG, BIG_INT | INTEGER | as is |
| MONEY, NUMERIC | TEXT | the exact decimal, e.g. `12.3400`. Never a float |
| FLOAT, DOUBLE | REAL | as is (a float widens to a double exactly) |
| TEXT, MEMO, GUID | TEXT | as is |
| SHORT_DATE_TIME | TEXT | ISO local date-time, e.g. `2001-02-03T00:00:00` |
| anything else | BLOB | the bytes; any other value type stops the run |

Four extra tables record the source schema:
- `_raw_meta`: `format_version`, `source_format`.
- `_raw_table`: number, name, column count, declared and read row counts.
- `_raw_column`: Access type, SQLite type, length, and precision and scale for NUMERIC columns.

`_raw_text` (archive format 3) holds the exact UTF-16LE units of each text that is not valid UTF-16 or has a NUL, by
table number, rowid and column number. Money's scrambled account numbers can be such text. The table's own column has
the text with U+FFFD in place of each unit SQLite cannot hold.

## `stage`: build staging from the raw archive

```
java -jar importer/mny/target/importer-mny.jar stage   --out <dir> [--raw <file>] [--private <dir> | --no-report] [--full-account-numbers] [--logs <dir>]
java -jar importer/mny/target/importer-mny.jar extract --money <file.mny> --out <dir> [--work <dir>] [--private <dir> | --no-report] [--full-account-numbers] [--logs <dir>]
```

`stage` reads `<dir>/raw.sqlite` (or `--raw`) read-only and builds `<dir>/staging.sqlite` to the contract in
`schema/0001_staging.sql`. `extract` runs `raw` and then `stage`. Step 2 covers accounts, categories and payees.

1. **Column check.** Every Money column the transform reads must exist with an expected Access type. If one is
   missing, the run logs each missing column, then every real column of that table (name and type only), and stops
   with `MISSING_COLUMN`. One run is enough to fix a wrong column name.
2. **Profile.** Logs the row count and null count of each column it reads.
3. **Transform** (pure functions in `stage/Accounts`, `Categories`, `Payees`). Every decision is counted as an
   `Adjustment` and logged as `stage.adjusted entity=... adjustment=... count=N`. Each account's count of rows per Money
   type code is logged as `stage.account_kind src_type=N kind=... count=N`. An unknown type code stops the run.
4. **Write and check.** Builds `staging.sqlite.tmp` with foreign keys on and checks the following:
   - for each entity, source rows equal staged rows plus skipped rows;
   - `foreign_key_check` and `integrity_check` pass;
   - every `v_chk_*` view is empty (when one is not, the first 20 offending Money ids are logged).
   Only if all of these pass is the file renamed over `staging.sqlite`.
5. **Private report.** Writes `<private>/report.txt` (default `private/`, git-ignored and denied to Claude Code;
   directory `rwx------`, file `rw-------`, or on Windows an ACL for their owner alone). It holds the account list, sorted by name with kind, Money type code,
   dates, opening balance, related account and notes, plus the category tree with hidden categories marked. It is the
   only output with names and amounts, and its location is never logged. With `--no-report` there is no report, and
   the private directory is not used at all: the check input files below are not read either. The server uses this.

### Plain or encrypted files

Run by hand, `raw.sqlite` and `staging.sqlite` are plain SQLite files. The server passes a 32-byte key in-process
(`Main.run(args, env, console, fileKey)`), and then every SQLite file of the run is written and read in the format of an
encrypted book: SQLCipher 4 with a raw key (`docs/schema-design.md` D18.1, D18.7). There is no option or environment
variable for a key, since other programs can read both. `run.start` logs `encrypted=true` or `false`. Every connection
keeps SQLite's temporary storage in memory (`SqliteFiles`).

### Mapping rules (step 2)

Assumptions marked **(unverified)** in `docs/money-notes.md` are checked by the logged counts and by the user's
comparison with Money.

| Staging | Rule |
|---|---|
| `account.kind` | `ACCT.at`: 0 bank, 1 credit_card, 2 cash, 3 asset, 4 liability, 5 investment, 6 loan **(unverified)**. Anything else stops the run. |
| `account.name` | Trimmed. Blank becomes `Account <hacct>`. Duplicates, ignoring case, get ` (2)`, ` (3)` in `hacct` order. The `_Twilite` and `_MoneyRedux` rows are skipped. |
| `account.opened_on` | `dtOpen` if it falls between 1900 and 2100. Otherwise the account's first transaction date, then the file's first transaction date, then the run date. If `dtOpen` is after the first transaction, it is moved back to that date. Transactions with excluded `grftt` bits are ignored for this. |
| `account.closed_on` | If `fClosed`: the last transaction date, or `opened_on` if the account has none. |
| `account.opening_balance_cents` | `amtOpen`, exact. Null becomes 0. Fractional cents stop the run. |
| `account.related_account_id` | `hacctRel` if it names another staged account; -1 or null means none; anything else is dropped and counted. |
| `institution` | One row per `FI` row (schema `0006_institutions.sql`): `hfi`, `szFull` (trimmed; blank becomes `Institution <hfi>`; duplicates ignoring case get ` (2)`), `mComment`, `fHidden`. |
| `account.institution_id` | `hfi` if it names an `FI` row; -1 or null means none; anything else is dropped and counted (`INSTITUTION_DANGLING`). |
| `account.is_favourite`, `notes` | `fFavorite`; `mComment` as stored. |
| `account.credit_limit_cents` | Credit cards only: `amtLimit` negated (Money stores a card's limit negative), exact. A positive `amtLimit` on a card gives none (`CREDIT_LIMIT_POSITIVE_IN_MONEY`). Fractional cents stop the run. |
| `account.src_limit_cents` | `amtLimit` as stored, on every kind. Non-zero on an account that is not a card: counted (`LIMIT_NOT_CREDIT_CARD`). |
| `category` | One row per `CAT` row, hidden ones included. The parent comes from `hcatParent`: dangling parents are made top level, and a cycle is broken at its lowest id. The name is the leaf: if `szFull` starts with the parent's name followed by `:` or spaces, the prefix is removed. Sibling duplicates get ` (2)`, and so do duplicates of one kind among the categories at the top level and directly under Money's headings. |
| `category.is_grouping` | Schema `0012_category_grouping.sql`: 1 for Money's two headings, INCOME and EXPENSE: no parent and `lType` -1, and not a classification value. Counted (`CATEGORY_GROUPING`, 2 on a Money file). |
| `category.kind` | `lType` 0 or 1 is expense, 2 or 3 is income **(unverified)**. Otherwise the parent's kind is used; at top level, the kind all its typed children agree on, else expense. A count per code and depth is logged as `stage.category_type`. |
| `category` settings | Schema `0017_category_flags.sql`: `is_tax_related` from `fTax`, `is_hidden` from `fHidden` (counted, `HIDDEN_KEPT`), `expense_type` from the category's own `lType` (0 `necessary`, 1 `discretionary`; -1 on an expense is `necessary`, counted as `EXPENSE_TYPE_DEFAULT_NECESSARY`; anything else none) and the raw code in `src_ltype`. |
| `payee` | One row per `PAY` row. The name is trimmed; blank becomes `Payee <hpay>`. Duplicate names are kept. |
| `meta` | `schema_version`, `extractor_version`, `extracted_at`, `source_size_bytes`, `source_mtime`, `source_identity` (from `_raw_meta`), and `source_file_id` (the hash of `DHD.mguidFile`, schema `0018_source_file_id.sql`; left out when the file has none). |

### Transactions, transfers, splits (step 3)

| Staging | Rule |
|---|---|
| `txn` | One row per `TRN` row that is not a split child. Skipped and counted: excluded `grftt` bits, no account (null or -1 `hacct`), an account that was not staged, no usable date. Voided rows (`grftt` bit 8) are kept with `is_void = 1`. `number` is `szId` as Money shows it, without its marker character and padding; a form not understood is kept as it is and counted (`TXN_NUMBER_FORM_UNKNOWN`; the forms are in `docs/money-notes.md`). `payee_id` is `lHpay` (-1 means none; dangling ids are dropped). `cleared_state` is `cs`: 0 uncleared, 1 cleared, 2 reconciled **(unverified)**; other codes become uncleared. `src_flags` is the raw `grftt`. |
| `txn_split` | Split children (`TRN_SPLIT.htrn`) become splits of their parent, numbered 0, 1, ... in `iSplit` order, with their own category, amount and memo. A child whose parent was not staged is skipped. A non-transfer transaction without children gets one split with its own `hcat` (-1 means uncategorised). Transfers get no split. If the children do not add up to the transaction (Money shows the gap as unassigned), one more uncategorised split carries the difference: the total and the balance stay Money's. These are counted (`SPLIT_REMAINDER_ADDED`), described by structure in `stage.split_mismatch`, and listed in the private report so they can be fixed in Money. The real file has two, both loan payments whose lines Money itself shows not adding up (`docs/money-notes.md`, Splits). |
| `transfer_txn_id` | From `TRN_XFER(htrnFrom, htrnLink)`, whichever direction(s) Money lists, linked both ways when both sides are staged transactions and neither is linked elsewhere. Anything else is left unlinked and counted per side (`TRANSFER_CONFLICT`, `TRANSFER_TO_SPLIT_CHILD`, `TRANSFER_SIDE_NOT_STAGED`). |

Also logged: a count of `TRN` rows per `grftt` bit (`stage.flag_bit`) and per `cs` code (`stage.cleared_code`), to check
the unverified flag and cleared-state meanings from structure.

### Investment transactions (schema `0003_investments.sql`)

TRN rows with `grftt` bit 4 (investment transactions: buy, sell, dividend, add or remove shares, ...) go to
`investment_txn`, not `txn`. Each keeps its raw security (`hsec`), activity code (`act`), amount, payee and memo, plus
its link to the cash-side transaction (`transfer_txn_id`) or to another investment row (`transfer_investment_id`). They
do not count in `v_account_balance`: in Money, an investment row's amount is not cash in its own account, and when cash
moves it is a separate, linked transaction. Seen on the real file for investment accounts without cash. For an
investment account that holds cash this is **(unverified)**; if Money does count some activities as cash there, the
balance check fails and `stage.act_rule` names the activity codes that would have to count. Every other transaction in
an investment account stays in `txn`, so an investment account's own cash is still kept.

### Securities, prices, holdings, lots (step 5a, schema 0003)

| Staging | Rule |
|---|---|
| `security` | One row per `SEC` row: `szFull`, `szSymbol`, raw type code `sct` (`src_type`), `fHidden` (`is_hidden`). `kind` comes from `sct` (codes in `docs/money-notes.md`). No code, or one not in that table, stages as `other` and is counted as `SECURITY_TYPE_UNKNOWN`; `stage.code_count entity=SECURITY column=sct src_type=N count=N` gives the count per code (-1 for none). |
| `security_price` | `SP` prices as micros (half-even from Money's doubles), one per security and day; on a same-day tie the latest entered (highest `hsp`) wins. Prices for unknown securities or without a usable date are skipped and counted. |
| `investment_txn` detail | `TRN_INV` adds quantity (x1e6, unsigned as stored), price, commission and interest to its investment transaction. |
| `holding` | Per account and security: the sum over non-void investment transactions of `effect(act) x qty`. Effects found on the real file by the value search: 1, 9, 10 and 32 add; 2, 13 and 33 remove; others none (6, assumed to add, does not occur and is **(unverified)**). Holdings below zero are not staged: they are logged by id and listed in the report. |
| `investment_lot` | One row per `LOT` row (open lots have no close transaction). |
| `holding` value | Schema `0010_holding_values.sql`: each holding's `price_as_of` (its security's latest price date) and `value_cents` (quantity times that price, exact in Java, rounded half away from zero to the cent; NULL with no price or when too large for 64-bit cents). `v_chk_holding_value` checks the date is the latest. |
| `account` number | Schema `0015_account_numbers.sql`: `account_number_state`, and `account_number_last4` from `ACCT.mNum`, unscrambled with the `_MoneyRedux` account's number (`AccountNumbers`). Logged as `stage.account_numbers account_numbers=UNLOCKED decoded=N locked=N too_long=N key_symbols=N not_latin=N` (the last three say why a number was not read); other outcomes are `NO_MARKER`, `MARKER_WITHOUT_NUMBER` and `MARKER_NUMBER_WRONG`. With `--full-account-numbers`, schema `0016_full_account_numbers.sql` also has the whole number (`account_number_full`): on the command line staging is a plain file, so anyone who can read it can read them. |
| `account` card payment | Schema `0011_card_payment.sql`: `is_paid_in_full` (`ACCT.cpm`), and `statement_day` from the statement the card was last balanced against (`dtOpenRec`, `dtEndRec`). Logged per code as `stage.card_payment src_type=N count=N with_spending=N with_statement_day=N`. |
| `v_account_value` | As Money shows it: own cash plus the stored holding values, plus, for an investment account, the cash of its linked cash account (`related_account_id`, either direction). NULL when a holding has no usable value. |

Checks:
- `stage.lot_check`: per account and security, the open lots' quantity against the computed holding.
- `stage.value`: per account, against `private/money-values.csv`: Money's Portfolio Value by Investment Account export,
  or the simple `money-balances.csv` layout holding the value Money shows for each account (see "Check input files").
  Only accounts with holdings appear in that report. A file from which no account could be compared fails
  (`stage.value_summary compared=0 ... result=FAIL`), for instance an export without `Total <account>` rows. So does
  any account with a holding that has no price (`stage.value_unpriced`), whether or not the file names it: that
  account was not checked. Holdings are the stored `holding.value_cents`, summed exactly in Java, and cash (own cash
  plus linked cash as `v_account_value` defines it) is worked out in Java, not read from `v_account_value`, whose
  sums can overflow in SQL. A
  holding, or an account total, too large for 64-bit cents counts as a holding without a usable value, like one with
  no price: the account is logged and not compared, the check fails, and staging still completes.
- `stage.qty_rule`: tries every add/remove/no-effect assignment of the activity codes, with prices from the price list
  alone or the price list plus transaction prices, and logs the default rule's match count followed by the best rules
  found. Codes, account ids and counts only.

### Schedules (step 5b)

One `schedule` per BILL head row, with account, payee, amount, memo and category from its template transaction, splits
from the template's split children, and the transfer account from the template's TRN_XFER partner. Frequency,
next due date, end date, maximum count, auto-enter and `is_active` follow the rules in `docs/money-notes.md`
("Scheduled bills"). Logged: count per adjustment and active schedules per frequency (`stage.code_count
column=active.<frequency>x<interval>`). The private report lists each active schedule's due dates for the next three
months, to compare with Money's bill list.

To find the rule behind wrong next dates or amounts, put Money's Scheduled Bills export in `private/money-schedules.csv`
(see "Check input files"), or list schedules one per line:
`<schedule id>,<next date from Money>[,<amount from Money>]`, with dates as `13/1/2027`, `13/1` or `2027-01-13`. Each
candidate rule (`ScheduleCheck.DateRule`, `AmountRule`) is logged as matching or not per id, with a summary per rule;
the report's "SCHEDULE CHECK" section shows every candidate's date and amount.

Schema `0009_bill_links.sql`: each schedule's `amount_method` (`fixed`, `average` with `estimate_count`, `card_spending`,
`loan`) and each entered bill payment's `txn.schedule_id` and occurrence date (from `TRN.hbillHead` and `TRN.iinst`).
Logged under `entity=TXN`: `BILL_PAYMENT_LINKED`, `BILL_PAYMENT_OFF_DATE` (posted on another date than its
occurrence), `BILL_LINK_OCCURRENCE_UNKNOWN`, `BILL_LINK_SCHEDULE_NOT_STAGED`, `BILL_LINK_ON_INVESTMENT`; under
`entity=SCHEDULE`: `SCHEDULE_EDIT_ON_RULE` and `SCHEDULE_EDIT_MOVED` (later BILL rows, not staged as exceptions) and
`SCHEDULE_SKIP_RECORDED`.

Schema `0013_schedule_line_transfer.sql`: `schedule_split.transfer_account_id`, the account a line of a bill transfers
to, from the `TRN_XFER` partner of the template's split child. It ties a loan payment to its loan. Counted under
`entity=SCHEDULE`: `SCHEDULE_LINE_TRANSFER` per line, and `TRANSFER_SIDE_NOT_STAGED` for one whose other account is not
staged or is the bill's own.

Schema `0014_auto_enter_days.sql`: `schedule.auto_enter_days`, how many days before its due date Money enters an
automatic bill (`BILL.cDaysAutoEnter`; -1 there is a bill that is not automatic).

### Classifications, split transfers, loyalty (step 3b, schema `0002_classifications_loyalty.sql`)

| Staging | Rule |
|---|---|
| `classification` | One row per `CT` row: `hct`, `szFull`, raw `fldTrn`. |
| `classification_value` | `CAT` rows that are top level, have no income or expense `lType` and no children: these are classification values, not categories (in the real file, the two rows the user identified). They move here from `category`. `classification_id` is `CAT.hct` when that column exists and names a `CT` row. |
| `txn_classification` | `TRN.lHcls1` and `lHcls2` (slots 1 and 2) of staged transactions. -1 means none; dangling ids are dropped and counted. |
| `txn_split_classification` | The same, for split children, on their split line. |
| `split_transfer` | A transfer whose other side is a split child, linked to that split line (`v_chk_split_transfers` checks accounts and amounts). The transaction's own `transfer_txn_id` stays null. |
| `loyalty_program` | One row per `PGM` row. The membership number (`mNum`) is not staged; it stays in the raw archive. |
| `loyalty_award` | One row per `AWD` row; `dUnits` as x1e6 integers (half-even rounding, counted). Awards for a missing program or without a usable date are skipped and counted. |

Diagnostics: `stage.split_mismatch` (for each split transaction whose children do not add up: child count, voided
children, sign and digit count of the difference, and whether it adds up without the voided children; a remainder line
is then added) and
`stage.orphan_parent` (why the parents of orphaned split children were not staged).

### Check input files

The stage checks compare staging with files you put in the `private/` directory. Each accepts Money's own exported
report, saved as CSV, so you only drop the export in and rename it; a simple hand-made layout still works.

The reports and the copy must show the same state of the file. Opening a file in Money enters the scheduled bills
that are due, so reports run after the copy was taken can include payments the copy lacks (this has caught us
twice). Always work in this order:

1. Open the file in Money and let it enter whatever is due.
2. Run and export the reports below (Account Balances, Portfolio Value by Investment Account, Scheduled Bills).
3. Close Money.
4. Copy the file, then run `extract` and `stage` on the copy, the same day.

If a balance still differs by one bill, `stage.schedule_candidate` (see "Balance check") names it.

| File in `private/` | Export from Money | Simple layout |
|---|---|---|
| `money-balances.csv` | **Account Balances** report (with details, as in `src/test/resources/synthetic/sample-account_balances.csv`). The *Current Balance* column is used (not *Opening*); accounts are matched by name. | `<id or account name>,<balance>` per line, e.g. `12,-1234.56`; `#` starts a comment |
| `money-values.csv` | **Portfolio Value by Investment Account** report. Each `Total <account>` row's *Value* is used, matched by account name. (The by-investment-type report has no account totals and will not match.) | same as `money-balances.csv` |
| `money-schedules.csv` | **Scheduled Bills** report (Date, Frequency, Payee, Account, Category, Amount). Each bill is matched to a staged schedule by next date, frequency, payee and amount. | `<schedule id>,<next date>[,<amount>]`, dates as `13/1/2027`, `13/1` or `2027-01-13` |

Title lines, blank lines, header rows and trailing NUL characters in an export are skipped. A name that fits more than
one staged account (names can repeat or differ only in case; an exact match wins over a case-insensitive one) is
reported as ambiguous, never guessed. So is a simple-layout key that is one account's id (leading zeros allowed) and
another account's name.

Accepted encodings: UTF-8, UTF-8 with a byte-order mark (the mark is ignored), or Windows-1252 (used when the file is
not valid UTF-8, as files saved on Windows often are). The encoding used is logged as `stage.check_input_encoding`
(`check_input=BALANCES|VALUES|SCHEDULES`, `encoding=UTF_8|UTF_8_BOM|WINDOWS_1252`), never the file name or content.
A file that exists but cannot be read stops the run with `reason=CHECK_INPUT_UNREADABLE` and `check_input=<which>`.

Lines that could not be used are logged by line number only: `stage.balance_input_bad` (not a valid line),
`stage.balance_input_unmatched` (no staged account of that name), `stage.balance_input_ambiguous`. For the schedules
report, `stage.schedule_report` gives the bills read, matched and not matched; `stage.schedule_report_miss` counts the
unmatched by reason (`DATE`, `FREQUENCY`, `PAYEE`, `AMOUNT`, `AMBIGUOUS`: the first criterion that no staged schedule
satisfied), and `stage.schedule_report_line` gives each unmatched line number with its reason. Identical bills
(Money can list two identical lines) are paired one to one with as many identical staged schedules and counted by
`stage.schedule_report_paired`; only when the counts differ are they `AMBIGUOUS`.

### Balance check

`private/report.txt` lists every account's staged balance (opening balance plus all non-void transactions, any date),
with its Money id. To compare automatically, put the Account Balances export (above) in `private/money-balances.csv`,
or create it with one line per account: `<id or account name>,<balance>`, for example `12,-1234.56`. Standard CSV
quoting works, as a spreadsheet writes it: `"Savings, joint","1,234.56"`. The next
`stage` run logs, per account, only the id, kind, match, the sign of the difference and its number of digits, plus a
summary. The exact differences appear in the private report only. An investment account is compared as Money's
Account Balances report shows it: its own cash plus its holdings at the latest price. Its linked cash account (the
"(Cash)" account) is listed and compared as an account of its own. An investment account with a holding that has no
price (or a value too large for 64-bit cents) has no known balance: it is left out, logged as
`stage.balance_unpriced` (id, holdings without a usable value). With a balances file the check fails
(`stage.balance_summary ... result=FAIL`); without one, the event is still logged, alongside `stage.balance_no_input`,
and no check result is emitted. The private report lists it with an unknown balance, marked as not compared
(likewise under ACCOUNT VALUES). The Portfolio Value report's total for the account includes that linked cash; the
value check (`stage.value`) compares that.

For each account that differs, `stage.balance_component` lists groups of that account's Money rows:
- included in the balance: staged rows by flag bit, future-dated rows, transfers to split lines;
- left out of it: voided rows, excluded rows (overall and by flag bit), rows with an unusable date, orphaned split
  lines, split lines posted to a different account from their parent.
Each line gives the group's row count and whether removing it (`explains=REMOVE`) or adding it (`explains=ADD`) would
make the balances equal. It never gives the group's total; the totals are in the report's "WHY BALANCES DIFFER" section.

Two searches follow; both log ids and codes only, and give details in the private report:
- `stage.act_rule`: it tries every combination of Money activity codes (`TRN.act`) and finds the set whose investment
  rows, if counted as cash in their own account, would make the most differing accounts match. A set is only accepted
  if every account that already matches still does. It also logs rows per code (`stage.act_count`).
- `stage.row_candidate`: for each differing account, single Money rows (by Money id) whose inclusion (`ADD`) or
  exclusion (`REMOVE`) alone would make the balances equal.

Every `stage` run logs `stage.schedules_due` (WARN, a count) and `stage.schedule_due` (each schedule id, at most 20)
for active schedules due on or before the run date: Money enters or offers these when the file is opened. On its own
the warning is expected (an overdue bill that Money lists but has not entered); it matters only with a differing
balance. In the
balance check, `stage.schedule_candidate` (WARN) names a differing account and a due schedule whose next occurrence
alone explains the difference (in the schedule's account, or in its transfer account). That means Money's report was
read after the file was opened and the bill entered: redo the run in the order under "Check input files". The bill
template is an excluded row with the same amount, so `stage.row_candidate` lists it too; it is not the cause. The
private report lists the schedule, its next date and amount.

## `columns`: describe raw tables

```
java -jar importer/mny/target/importer-mny.jar columns --raw <raw.sqlite> --tables CT,PGM,AWD
```

For each column it logs the name, the Access type, and counts only: rows, nulls, distinct values, and for integer
columns how many are -1. It never logs values, so the output is safe to paste. Use it to plan new mappings.

## Logging

Everything goes through `io.github.seud0nym.moneyredux.importer.mny.log.Log`, the typed event API from `../../docs/privacy-and-logging.md`.
It writes each line to the console and to `logs/extract-<utc>.log`:

```
ts=... level=INFO event=raw.table_copied table=TRN table_no=60 columns=60 columns_written=60 rows_declared=... match=true
ts=... level=ERROR event=run.failed step=READ_TABLE reason=EXCEPTION exception=java.io.IOException table=TRN table_no=60 row=1234
```

- `Code` lists every event and the fields it requires or allows. `Field` gives each field a kind: number, boolean, a
  declared enum, an `Ident` (a schema name), or an exception, which is logged as its class names only. There is no
  free-text field.
- `Ident` logs a table or column name as it is if it contains only letters, digits, spaces and `_ . -`, at most 64
  characters (quoted if it contains a space). Any other name is logged by position, as `#n`.
- `StepFailure` is the only exception that crosses module boundaries. It carries a step, a reason and ids. It keeps the
  original exception for its class names only and never sets it as the cause, so nothing can print its message.
- `java.util.logging` (used by Jackcess and sqlite-jdbc) is switched off.

Tests:
- `CanaryTest` runs the CLI on success, on every usage error and bad path, and with a fault injected at every step as
  three exception types, each carrying canary messages. No canary may reach the console, stray output, the log files or
  exception text.
- `LintTest` fails the build on `System.out`, `System.err`, `printStackTrace` or `.getMessage(` in `src/main`, except on
  lines marked `lint-allow-console`.

## Step 0 spike (done)

The step 0 spike proved that Jackcess with jackcess-encrypt reads the real file (MSISAM, 93 tables, every row). The
`raw` command replaced it; its result is recorded in the earlier money-bridge project.
