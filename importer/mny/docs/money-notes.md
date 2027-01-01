# Money notes

What the old C# importer (`seud0nym/MoneyRedux`, `MoneyRedux.DB/Services/MicrosoftMoneyImporterService.cs`) knows about the
Money file format, and where it is wrong. Items marked **(unverified)** are assumptions to check against the real file
using structure only (see `privacy-and-logging.md`).

## Opening the file

- The old importer copies the `.mny` to a temp file and opens it with a Jackcess port plus a Money codec provider and a
  password. In Java use `jackcess-encrypt`, whose `CryptCodecProvider` has an MSISAM handler for Money files.
- Copying a file Money currently has open is **(unverified)** as safe. Prefer to run with Money closed, or retry and
  verify the copy opens cleanly.

## Tables read

`ACCT`, `CT`, `CAT`, `PAY`, `TRN`, `TRN_SPLIT`, `TRN_XFER`, `TRN_INV`, `BILL`, `SEC`, `SP`, `FI`, `CRNC`, `CRNC_EXCHG`,
`DHD`, `PGM`, `AWD`. Staging needs the first nine or so, plus `FI` (institutions) and `PGM`, `AWD` (loyalty); currencies are archive-only.

## Accounts (`ACCT`)

- `hacct` is the id; `szFull` the name; `at` the type code (map to `account.kind`, keep the raw value in `src_type`).
- `dtOpen` can be the maximum date when unset: fall back to the account's earliest transaction date.
- `amtOpen` can be null: treat as 0.
- Related accounts come from `hacctRel`, or from a comment starting `TwiliteRelatedAccount:` followed by an account name
  (a convention from a tool some users used). Not needed for Actual; carry `related_account_id` only if cheap.
- Account numbers (`ACCT.mNum`, a MEMO column) are scrambled: each UTF-16 character is XORed with a 16-bit key value,
  so the high byte of each key value is visible directly (digits have a zero high byte). Verified on synthetic
  samples (2026-12-05):
  - **One key per file, shared by every account in it.** Two accounts numbered `1234-567-89` and one numbered
    `9876-543-21` in one file all decode with the same key.
  - **The key differs between files.** The same number in two separately made files scrambles differently. Two
    files that share the 4-byte random value at header offset 0x72 (the MSISAM salt) also share the key, so the key is
    set together with that value; how Money derives it is not known. It is not RC4 of the salt, of its MD5 or SHA-1,
    of the no-password digest, or of any of these combined, with or without a page number, and it is not stored
    verbatim in the first 40 pages.
  - **So one known plaintext unlocks the file, up to its length**: XOR a known account's `mNum` with its number to get
    the key, then XOR every other `mNum` with it. The old MoneyRedux importer did this with an account named
    `_Twilite` whose comment held its own number. Characters beyond the known number's length stay unknown.
  - **Any 16-bit value occurs in a scrambled number**, half of a surrogate pair included (seen in the synthetic
    sample's 40-character marker number). Java's UTF-16 decoder replaces such a unit and can swallow the next one, so
    the raw archive reads Money's text unit by unit, and keeps what SQLite cannot hold as text in `_raw_text`.
  - The marker account is `_MoneyRedux` (`AccountNumbers`). Verified on the synthetic sample (2026-12-28): its number
    `1234567890` four times over gives the key, and the other four numbers decode to those in Money's Account Balances
    report. **Money keeps 40 characters of an account
    number**: verified on a real file (2026-12-29), where a longer number pasted into the marker account kept 40.
  - A digit decoded with a wrong key becomes one of `0` to `9` or `:;<=>?`. When half the numbers or more show one of
    those six, or a character outside Latin-1, the marker's number is taken as wrong and none is kept; otherwise only
    the numbers that do are left out. Seen on a real file (2026-12-29): with the right marker number, at least one of
    32 numbers failed the first, stricter check (why is not known; the log now counts each kind). One wrong digit in
    the marker can go unnoticed if few numbers show it.
- **The salt as the file's identity.** Staging 8's `meta.source_identity` is the SHA-256 of the salt at 0x72, and a
  re-import is refused when it differs from the book's (design D15). **Verified on a real file (2026-12-08):** an
  extract, then a transaction added and two others marked cleared in Money, then another extract gave the same
  `source_identity`, though the file's size and time changed. A backup restored in Money also kept it. A new file made
  in Money gave a different one.
- **Money can replace the salt of a file that was only edited and closed.** Verified on the synthetic sample
  (2027-01-01): two committed versions of `sample.mny`, before and after category settings were edited, have different
  salts, though every row id and GUID of the accounts, transactions, payees and categories is the same. The later file
  is smaller, so Money probably rebuilt it when it closed (that cause is **(unverified)**). It was
  also the first time Money opened it in 2027: it added the new tax year (`Tax Worksheet 2027`, and five rows of 2027
  in `Tax Rate Custom Pool`). Whether the new year makes Money replace the salt is **(unverified)**. A real file was refused as
  another file the same day, after Money was closed. So the salt cannot be the only identity.
- **`DHD.mguidFile` is Money's own id for the file.** `DHD` has one row. The id is the same in both versions above and
  in `passworded.mny`. Staging 18's `meta.source_file_id` is its SHA-256. That a new file gets another id is
  **(unverified)**, so a re-import that relies on it also compares the transactions.
- **While Money has a file open, a table can hold more rows than its stored row count.** Seen on a real file
  (2027-01-01): three tables (`SP`, `Tax Rate Custom Pool`, `Worksheet Custom Pool`) held 1 to 6 rows more than
  declared, so the raw step stopped (`COUNT_MISMATCH`). Once Money was closed, the same number of rows agreed.
- Institutions and account details, found by structure and checked on the synthetic sample (2026-12-07) against its
  Account Balances report (`sample-account_balances.csv`, columns Bank Name and Limit):
  - `FI` is the institution list: `hfi` the id, `szFull` the name (also `fHidden`, `mComment`, `haddr` into `ADDR`,
    and online-banking URLs). `ACCT.hfi` is the account's institution: the report's Bank Name matches it on all five
    accounts that have one (two institutions); every other account has it null. `FI.fHidden`, `FI.mComment` and
    `FI.haddr` are 0 or null in the sample, so their meaning is **(unverified)**.
  - `ACCT.amtLimit` (MONEY) holds a credit card's limit **negative**: the report shows -5000.0000 as a 5,000.00
    limit, on all five cards (`at` 1, including a redraw line of credit). On other kinds the report shows it
    unchanged (bank 1000.0000 and -1000.0000, liability 0.0000); what Money calls it there is not known.
  - `ACCT.fFavorite` (BOOLEAN) is set on 5 of the 34 sample accounts (Asset, Car, Cash, Home, Employee Share Option):
    **(unverified)** against Money's favourites list.
  - `ACCT.cpm` on a credit card is 1 when the card is paid in full each period and 0 when it is not. **Verified on
    the synthetic sample** (2026-12-22, issue 261): its cards `PIF NAB` and `NPIF NAB` (paid in full, and not) have
    raw rows that differ in nothing else but id, name, limit, save time and GUID; both PIF cards have 1, the other
    three cards 0. Other kinds have 0 or -1. The codes other than 0 and 1 are not known, and staged as such.
    The Debt Reduction Planner's "Pay balance each period" fits the same code: on a real file (2026-12-22) the one
    card with planner spending, known to have that setting on (bill 975 below), has code 1. **(Unverified)** that
    turning it off gives 0: every card in that file has code 1, and the sample never used the planner (`amtSpending`
    null, `fDebtPlan` 0). `stage.card_payment` logs, per code, the number of cards and how many have planner spending.
  - Money stores **no statement closing day**: no column of `ACCT` holds one, and `STMT` is empty on the sample. What
    it has is the statement an account was last balanced against: `ACCT.dtOpenRec` and `dtEndRec` (its first and last
    day; the maximum date when never balanced), `amtOpenRec` and `amtEndRec` (its balances). Verified on the sample's
    one balanced card: 1 to 30 November 2026, the month-end statements its register was made from. Staging works the
    closing day out from them.
  - `ACCT.mComment` (MEMO) is the account comment (the old importer's `TwiliteRelatedAccount:` convention lives
    there); null on every sample account, so **(unverified)**.
- The old importer silently skipped accounts with duplicate names. Staging requires unique names: the extractor must
  de-duplicate deterministically and log how many collisions it handled.

- Accounts Money no longer shows (matured or sold investments, possibly deleted) are still ACCT rows with their full
  history. The extractor stages them like any other account.
- `ACCT` has no hidden column. **Verified on the synthetic sample (2026-12-18, issue #80):** its columns include
  `fClosed` and `fFavorite` but no `fHidden` (which `FI`, `CAT`, `PAY` and `SEC` have). `fClosed` is set on 1 of the
  34 sample accounts. `grfFlags` is 512 on one open account and 0 on the rest; its bits' meaning is **(unverified)**,
  and nothing reads it. So the app's account has no hidden flag (schema design D19): closed is the only such state.
- The extractor checks these columns exist with the expected types before transforming (`stage.column_missing`
  otherwise), and logs a count per `at` code (`stage.account_kind`) so the code mapping can be checked against Money.

## Transactions (`TRN`)

- Rows with a null `hacct` are not account transactions: skip and count.
- `amt` is a decimal; convert to integer cents exactly, never through floating point.
- `dt` is the date.
- `szId` is the cheque or reference number: a marker character, then the number. **Verified on the synthetic sample**
  (2026-12-31, issue #722) against what was typed in Money and what its loan pages show:
  - `0`: a number of digits only, padded with spaces on the left to 12 characters, 13 in all with the marker (`12` is
    stored as `0`, ten spaces, `12`). Money numbers loan payments itself in this form.
  - `1`: any other number, as typed, with no padding (`2A6` is stored as `12A6`, `VOID` as `1VOID`).
  - Null when the transaction has no number. A voided transaction keeps the number it has.
  - The importer (`TxnNumbers`) takes the marker and the padding off, so the number is as Money shows it. Any other
    form is kept as it is and counted (`TXN_NUMBER_FORM_UNKNOWN`). That includes digits only after a `1`, never seen:
    it could be a number with no marker. **(unverified)** that a real file has only the two forms, and how Money
    stores a number of digits with zeros in front, which the importer keeps.
- `lHpay` is the payee id, `-1` meaning none. `lHcls1` and `lHcls2` are classifications, `-1` meaning none.
- `grftt` is a flag bit field. The old code uses bit 8 for voided and bits 14, 17, 18, 19 and 21 together for excluded.
  Excluded rows are skipped (count them by reason); voided rows are kept with `is_void = 1`. Keep the raw value in
  `src_flags`. Seen on synthetic sample (2026-12-02): bit 14 marks a loan payment's hidden template rows
  (an account-less parent with Principal and Interest split lines, and its partner row in the loan account); bit 21
  marks bill template and bill instance rows. Bit 8 (void) confirmed: Money shows the row as `**VOID**` and leaves
  it out of the balance; staging keeps it with `is_void = 1`. Bits 17 and 18 are sub-flags of bill rows, settled
  on the real file (2026-12-03) from structure counts (`stage.flag_feature`, `stage.flag_cobit`): every one of the
  94 bit-17 rows and 75 bit-18 rows also has bit 21; 47 rows carry both. Half the bit-17 rows are the template a `BILL`
  row points at (`lHtrn`); none is a bill payment, none is future-dated, and every bit-18 transfer's partner has bit 18
  too, so no staged transfer loses its partner. Bit 21 already excludes them, so their exact meaning (bill state of
  some kind) does not affect staging; all 44 balances match with them left out. Bit 19 occurs on no row.
- Opening a file in Money enters the scheduled transactions due that day. A copy taken before Money last opened the
  file lacks them, while balances read from Money include them (seen 2026-12-01 on three accounts). Seen again on the
  real file (2026-12-10, issue 233): the copy was taken first and the reports run afterwards, and opening the file
  entered one occurrence each of two fortnightly bills (status 1, due the day before, `cDaysAutoEnter` 0). Two bank
  accounts differed by exactly those amounts. Each bill's template is an excluded bit-21 row with the same amount, so
  the balance search pointed at the template; the exclusion rule is right (the account's 7 other bit-21 templates
  have the same structure and Money leaves them out). Order: open Money, run the reports, close Money, then copy
  (README, "Check input files"). Staging now names a due schedule that explains a difference
  (`stage.schedule_candidate`).
- `cs` is the cleared state: `2` is reconciled (Money shows `R`), `1` is cleared (Money shows `C`) and `0` is not
  cleared. All three confirmed on the sample.
- `sguid` is a per-row GUID. Not needed.
- Categories referenced by transactions can be hidden. The old importer skipped hidden categories (`fHidden`) and then
  threw "Unable to map hcat" for any transaction using one. The extractor must emit hidden categories too.

- The extractor reads the memo from `mMemo`, a guess: the old importer's notes do not name the column. If it is wrong,
  `stage.column_missing` will list TRN's real columns.
- In the real file, `TRN_XFER` has 3,221 rows, an odd number, so Money does not always list both directions of a pair.
  The extractor accepts either direction or both.

- Seen in the real file (`columns` command): `lHcls1` is used on 1,906 rows with 2 distinct values; `lHcls2` and
  `lHclsKak` are always -1. `CT` has 2 rows (`hct`, `szFull`, `fldTrn`, `szFullAlt`, `ctid`, `dtSerial`, `fBiz`); one has
  `fldTrn = -1`. On the synthetic sample (below, under Categories) that is the classification and the other row is
  Money's category dimension, which fits the real file using one classification. `PGM` (1 row) and `AWD` (265 rows: `hawd`, `hpgm`,
  `lHacct`, `awdt` with 3 codes, `dt`, `dUnits` double, `mMemo`, `fExpireEntered`, `dtExpire`) hold the loyalty data.

## Transfers (`TRN_XFER`, `hacctLink`)

- `TRN_XFER(htrnFrom, htrnLink)` pairs two `TRN` rows, one per account. Rows also carry `hacctLink`.
- The old importer collapsed each pair into one row, negating the amount when positive. The new design keeps **both** rows
  with their own signs, and `v_chk_transfers` verifies the pair sums to zero. **(unverified)** that each row's sign is
  from its own account's point of view; if not, the check will say so.
- Transfers where both sides carry a security (`hsec`) are investment movements and were handled specially (the old code
  records the security and activity on the pair and does not map the pair as an ordinary transfer). Their effect on cash
  needs checking against Money's own account balances.

## Splits (`TRN_SPLIT`)

- `TRN_SPLIT(htrn, htrnParent, iSplit)`: each child is itself a `TRN` row with its own category and amount; the parent
  amount is normally their sum (not always: see below). In staging, children become `txn_split` rows of the parent and
  are **not** emitted as `txn` rows.
- Money does not enforce that the children add up. Verified on the real file (2026-12-10, issue 228): both split
  transactions whose children do not add up are loan payments, and Money's own split view
  shows the same gap, so it is in Money's data, not a misread. One is a regular payment whose total is the principal
  repaid and whose four lines are the payment less interest less two taxes; the lines come to more than the total, by
  a gap of 2 digits in cents. The other is the final payment that closes a loan: three lines (regular payment,
  interest, final payment) that come to more than the total by a gap of 3 digits in cents. No child is voided. Why Money's loan handling left them apart is
  **(unverified)**; a recalculated principal or a rounded final payment would both fit. Money keeps the total, and the
  account balance follows it, so staging keeps the total and carries the gap as one uncategorised line
  (`SPLIT_REMAINDER_ADDED`); the private report lists each one for fixing.
- A split child can itself be one side of a transfer. The old importer detects this (`toHtrn` found in the children map).
  Staging has no per-split transfer link, so these need an explicit rule once the real data shows how common they are.
- A transaction with no splits gets one split (`split_no = 0`) carrying its own category.

## Categories (`CAT`, `CT`)

- `hcat`, `hcatParent`, `nLevel` (0 to 2), `hct` (classification), `szFull` (full path), `fHidden`, `fTax`,
  `lType` (0 necessary, 1 discretionary, 2 or 3 income). Staging keeps `kind` (income or expense), the
  parent link, `is_grouping` (below) and, since staging 17, the tax flag, the hidden flag, the expense type and the raw
  `lType`.
- The tax flag, the expense type and the hidden flag, verified on the synthetic sample (2027-01-01, issue 5) against
  Money's category pages, and by changing them in Money:
  - `fTax` is "Include on Tax Reports". It is on both income and expense categories.
  - `lType` 0 is "Necessary" and 1 is "Discretionary" in "Mark as".
  - An expense category can have no type: 21 of the sample's have `lType` -1. Money's page shows such a category
    (Coffee) as "Necessary", and had written 0 to the row in a copy saved after that page was open.
    Staging makes them `necessary`, counted.
  - Deleting a category nothing uses (Newspaper) keeps its row, with `fHidden` set.
- Seen in the real file: 4 top-level rows with `lType = -1`, and `lType` 0 to 3 on every other row. Kinds are
  consistent from parent to child. Two of the four are the income and expense grouping rows. The other two have no
  children and are Money **classifications** (the user confirmed): extra tags alongside the category, referenced from
  `TRN.lHcls1` and `lHcls2`, not categories. `CT` (2 rows) probably describes them **(unverified)**. Staging keeps
  them for now (as childless top-level categories defaulting to expense) until the target is decided; see the project decisions.
- The income and expense grouping rows (INCOME and EXPENSE in English), verified on the synthetic sample (2026-12-23,
  issue 452): they are the only two rows with no parent, `hct` 0 and `lType` -1. The other rows with `lType` -1 belong
  to a classification (`hct` 1 or 2), and every other category has a parent. The real file has the same pattern (above).
  Staging marks them by that rule, never by name, as names differ by language (`category.is_grouping`).
  - Money uses a grouping row as a category itself: in the sample 53 transaction lines, all in loan accounts, name
    INCOME. They are the principal part of loan payments. None name EXPENSE.
- Classifications, verified on the synthetic sample (2026-12-07) against what its README says was entered (two
  classifications, one value with a sub-value, two classified transactions):
  - `CT` has one row per dimension. `ctid` 0 (`hct` 0, named "Category") is Money's category dimension: every category
    row has `CAT.hct = 0`. `ctid` 1 and 2 are the two classifications. `fldTrn` is not the slot: it is -1 on both
    classifications and a large negative number on the category row.
  - A classification value is a `CAT` row whose `hct` names its classification. Values used in `TRN.lHcls1` belong to
    the `CT` row with `ctid` 1, those in `lHcls2` to `ctid` 2. Staging's `classification.slot` is `ctid`.
  - Sub-values are `CAT` rows of the same classification linked by `hcatParent` (like subcategories). Before this was
    known, staging found values only as childless top-level rows with no type, so a value with sub-values and its
    sub-values were staged as categories. Staging now uses `hct` when it names a `CT` row and keeps the old shape rule
    only for rows whose `hct` is null or names no `CT` row.
  - On the real file this is **(unverified)** until the real-file checkpoint: staging's `v_chk_classification_slots`
    fails the run if a value is used in a slot other than its classification's.
- `fHidden` rows do not appear in Money's category list. the user reads them as deleted (63 in the real file). The
  three rows where `szFull` repeated the parent's name are all hidden, so that rule is unverified on visible data.
- The old importer must be called level by level (0, then 1, then 2) so parents exist first. Do the same, or insert with
  foreign keys deferred.

## Payees (`PAY`)

- `hpay` is the id and `szFull` the name. Names are not unique.
- A payee's name variations (Money's aliases, used to match downloaded text) are their own `PAY` rows: `fHidden = 1`, and
  `hpayParent` names the payee they belong to. Verified on the synthetic sample (2026-12-07): its README lists three
  name variations of payee `Employer`; they are three hidden rows whose `hpayParent` is that payee, and every other row
  has a null `hpayParent`. No transaction refers to a name variation in the sample. Staged as `payee.parent_id` and
  `is_hidden`.
- `PAY` also holds contact details (`haddr` into `ADDR`, `mWebPage`, `mAcctNum`, `szAls` and more); not staged.

## Scheduled bills (`BILL`)

Found on the real file (2026-12-01) and checked against the old importer's code (`ScheduledBill`, which reads only the
head row):
- One schedule per **head row** (`hbill == hbillHead`, always `iinst` 0). Other rows of the same head are
  per-occurrence edits; they stay in the raw archive.
- Each row's template transaction (`lHtrn`) is an excluded TRN row carrying the account, payee, amount, memo and
  category. Its TRN_SPLIT children are the schedule's splits (these are the "orphaned" split children skipped in step
  3), and its TRN_XFER partner gives the transfer account.
- Frequency: `frq` 0 once, 1 daily, 2 weekly, 3 monthly, 4 quarterly, 5 yearly; `cFrqInst` is occurrences per period
  (0.25 every 4, 0.5 every 2, 1 every period, 2 twice). Checked against the real file's bill list: every four weeks = 2/0.25,
  every other week = 2/0.5, every three months = 4/1, monthly = 3/1, twice a year = 5/2, yearly = 5/1.
- The **latest** row of a schedule (highest `iinst`) holds its current status, frequency, end markers and template;
  the head row holds the start date and the unpaid-occurrence count. (The old importer read the head row only, so an
  edited schedule kept its original frequency and template.)
- Next due (segment rule, checked against the next dates of all 33 bills in Money's list: 32 match): the row with the
  greatest `iinst` not above the head's `iinstNextUnpaid` carries the date of that occurrence. Advance from it by the
  remaining occurrences. Money records a date change as a new row starting at that occurrence. (Projecting from the
  head row's date, as before, got 24 of 33.) Ended: `cInstMax` set and reached by the **head's** `iinstNextUnpaid`, or
  `dtMax` in the past. A later row's own `iinstNextUnpaid` is out of date (1 on the sample's estimated bill, which has
  3 payments and 3 on its head row), so it never tells how many were paid.
- Deleting a whole repeating bill in Money (verified on two edited copies of the synthetic sample, 2027-01-01):
  - Never paid: its `BILL` row and its template go.
  - Paid: its rows stay, every one with `cInstMax` set to the payments made (the head's `iinstNextUnpaid`), and `st` and
    `dtMax` as they were. A row for an occurrence not yet paid goes, with its template. So it is an ended bill, like
    one whose payments have run out. Seen on a bill with one row (11 payments) and one with later rows (3).
- Active (in Money's bill list): not ended, next due not long past, and neither its account nor its transfer account
  is closed (a closed-account schedule is staged as inactive). On the real file this selects exactly the 33
  bills in Money's list, by frequency. The other schedules with status 1 are abandoned, with next due years ago.
- The old importer's filter (`next < today`) only worked because of its `OffsetDate` bug (every `AddDays` and
  `AddMonths` result is discarded, so `next` was always the start date). It therefore imported every schedule that had
  not ended, abandoned ones included, with the start date as the next date.
- A bill's amount can be an estimate (Money's average of recent payments; `cEstInst` 2, 3 or 12), stored on the
  latest row's template with fractional cents. Schedule amounts are rounded half-even to cents and counted
  (`SCHEDULE_AMOUNT_ROUNDED`); transaction amounts with fractional cents still stop the run.
- An estimated bill can also hold 0.00 in its template (bill 975 in the real file) while Money's list shows an
  amount. Staging then uses the average of the bill's last `cEstInst` payments (non-void transactions whose
  `TRN.hbillHead` is the bill), half-even, counted as `SCHEDULE_AMOUNT_ESTIMATED`. Only used when the template is
  0.00; every other bill keeps its template amount, which matches Money for the other 32 **(975: to confirm)**.
- 975 turned out not to be estimated: it is a credit card payment (TRN has an `fCCPmt` flag) whose template holds
  0.00. Money's list shows the card's Debt Reduction Planner "Estimated spending" (with "Pay balance each period"
  set). It is stored in `ACCT.amtSpending` on the card account (found by the raw column search). Staging: a transfer
  bill whose template holds 0.00 takes the planner spending of its partner account (negative: paying the card) or,
  failing that, of its own account (positive), counted as `SCHEDULE_AMOUNT_CARD_SPENDING`. Verified on 975 (the only such bill in the active list).
- Money can hold two identical bills (same date, frequency, payee, account, category and amount; real file
  2026-12-10, issue 235: two yearly bills on one account, listed as two identical report lines). Nothing in the report
  tells them apart, so the schedule check pairs identical lines one to one with as many identical staged schedules
  (`stage.schedule_report_paired`); with more or fewer of either, the lines stay `AMBIGUOUS`. The two date misses
  (lines 8 and 9) seen the same day were the copy-before-reports trap under Transactions.
- Twice-monthly (`frq` 3 with `cFrqInst` 2) does not occur in the real file. On the sample (an estimated bill on the
  1st and 16th) the segment rule gives Money's next date and the template gives its amount.
- A bill whose template has no account (Money's list shows it with a "Write Cheque" payment method and no account,
  e.g. a card payment reminder) is staged with `account_id` NULL (`SCHEDULE_NO_ACCOUNT`). On the sample, Money lists all
  four such bills, with the dates and amounts staging gives them.
- Bill payments (verified on the synthetic sample, 2026-12-09): an entered payment is an ordinary TRN row with
  `hbillHead` naming the bill's head row and `iinst` the occurrence it paid (0 the first); other rows have a null
  `hbillHead` and `iinst` -1 (429 rows). Money stores the occurrence's number, not its date. The
  segment rule above, applied to that number, gives each payment's own date for all 14 payments on the sample (11
  monthly from the 31st, landing on each month's last day, and 3 twice-monthly, one of them void and one entered from
  another account). Staged as `txn.schedule_id` and `schedule_occurrence_on`. Not yet seen: a payment entered on
  another date than its occurrence's (counted as `BILL_PAYMENT_OFF_DATE`).
- A credit card payment bill (template `TRN.fCCPmt` 1) can hold an amount of its own: on the sample four such bills
  (2026-12-09) hold -22.00, -99.00, -55.00 and -2,000.00, and Money's list shows those amounts. Only one whose template
  holds 0.00 takes the planner's spending (975 above). Staged `amount_method`: `card_spending` for that case,
  `average` for the latest row's `cEstInst` above 0 (`estimate_count`), `loan` where the loan rules above work out the split, else
  `fixed`. The sample has one `average`, eight `loan` and six `fixed` bills.
- Later rows of a schedule on the sample are an estimated bill's: one per entered occurrence (`iinst` 1, 2 and 3),
  each on the date the series gives it, holding the new estimate in its template. So a later row is not always a
  user's edit. Whether Money records an edit of one occurrence alone (moved or skipped) differently from an edit of
  the series is **(unverified)**: no sample has one. `BILL.iinstLastSkipped` is -1 on every sample row. Staging counts
  later rows (`SCHEDULE_EDIT_ON_RULE`, `SCHEDULE_EDIT_MOVED`) and schedules with `iinstLastSkipped` set
  (`SCHEDULE_SKIP_RECORDED`) instead of staging exceptions.
- `cDaysAutoEnter` is Money's "Automatically enter transaction into my register the following number of days before the
  payment date" (issue 605): -1 when that is not ticked, else the number of days, 0 for the due date itself. Money's
  own limit is 31 days (Money MVPs FAQ, article 139). Seen on the real file by counts (2026-12-10): -1 on 1,081 rows, 0
  on 324, and 1, 2, 3 or 5 on 20; a bill with 0 was entered once due (issue 233, under Transactions). All 18 rows on the
  sample hold -1, so that 1 and more are days is **(unverified)** on a sample; it rests on the form's wording and those
  counts. Money gives a transaction it enters early the bill's due date, not the day it was entered: confirmed by the
  user from Money (2026-12-26), not by a sample. Staged as `auto_enter` and `auto_enter_days`, from the latest row.

## Loans

- Loan accounts (`at` 6) hold their terms in ACCT: `rateUser` (annual rate in percent; `rateCalc` holds the same in the
  sample, `dIntRate` is null), `amtPayment`, `amtBalloon`, `iPmtMax` (payments in the term) and `hcatInterest` (the
  interest category). Staged as `loan`.
- A loan payment's bill template splits into a Principal line (a transfer to the loan account) and an Interest line of
  0.00. Money works out the split when the payment is due: interest = loan balance before the payment x rate / 100 /
  12, rounded half-up to cents; principal = payment - interest. This reproduces every payment of the sample's two
  loans to the cent (11 and 12 payments).
- Weekly loans (ACCT `frq` 2; `cFrqInst` 1 weekly, 0.5 fortnightly) count days, not months: interest = balance x
  rate / 100 x days / 365, where days is 7 per week of the payment interval (14 fortnightly), rounded half-up. This
  reproduces a weekly loan (14 payments) and a fortnightly one (5 payments) on the sample to the cent. Monthly loans
  do not use days: rate / 12 matches and actual days would not.
- Loans paid by the month, by the year or twice a month use fractions of a year, not days (2026-12-05, sample with
  eight loans): interest = balance x rate / 100 x n / 12 for a payment every n months, x n for every n years, and / 24
  twice a month, rounded half-up. This reproduces every payment of a twice-monthly (4), quarterly (4), four-monthly
  (2) and annual (1) loan to the cent, beside the monthly, weekly and fortnightly loans above. A twice-monthly loan
  does not count the days between its payments (15 or 16).
- Staging applies these rules to the next due payment of every loan schedule (`LOAN_INTEREST_COMPUTED`: 8 of 8 on the
  sample). Daily loans have no rule and keep the template (`LOAN_SPLIT_UNSUPPORTED`), as does a loan with no rate.
- A payment recorded in the loan account alone is a split there: a line for the whole payment (memo "Payment", category
  the INCOME heading), and a negative line for the interest. The parent's amount is their sum, the principal. Money's
  loan page shows the first as *Payment* and the parent's amount as *Principal*. Verified on the synthetic sample
  (2026-12-30): the 12 payments of its Car Loan are as on Money's page, and all 53 payments of its eight loans have
  their loan's regular payment (`amtPayment`) as that line.
- The rule for the whole payment, from the lines (the app's `paymentCents`, `LoanPayments`):
  - In the loan account: the sum of the positive lines. Interest and charges are negative lines, and so is the line
    staging adds when the lines come to more than the total. Verified on the sample for regular payments. For a final
    payment entered with the regular one (three lines, as in the real file, Splits above) it gives the two together
    **(unverified)**.
  - Paid from another account: the principal is a transfer line of the transaction there, which has the interest and
    charges too. The whole payment is the principal and those lines. Verified against Money's own *Principal* and
    *Payment* (2026-12-30) on a copy of the synthetic sample, not committed, with payments from a cheque account added
    to the weekly loan: a regular one (75.46 and 0.63 interest, *Payment* 76.09), an extra one, which is a plain
    transfer (80.00 for both), and a final one that leaves nothing owing (*Principal* 71.69, *Payment* 71.89).
  - That final payment was entered by hand, as Money has no option for one. Its lines are 71.69 and 0.10 interest,
    which is 0.10 less than its total, and Money kept the gap (as in Splits above). Money's *Payment* is the total, so
    the line staging adds for the gap counts as part of the payment.
- The Principal line of a loan payment's template is a split child (`TRN_SPLIT`) with no category, paired by `TRN_XFER`
  with a template row in the loan account; the template itself has no `TRN_XFER` row. Verified on the synthetic sample
  (2026-12-25) for all eight loan payment schedules, six of which have no "pay from" account. The Interest line has the
  loan's `hcatInterest` and no partner. Staged as `schedule_split.transfer_account_id` (staging 13).
- Other bills can have a transfer among their lines too, stored the same way: the sample's monthly pay deposit has one of
  0.00 to a superannuation account's contributions.

## Investments (`TRN_INV`, `SEC`, `SP`)

- Activity codes (`TRN.act`), named on the sample (2026-12-03), where every activity was entered once with its name
  in the memo. `TRN_INV.qty` is unsigned; the effect on the holding is:

  | `act` | Activity | Shares |
  |---|---|---|
  | 1 | Buy | add |
  | 2 | Sell | remove |
  | 3 | Dividend | none |
  | 4 | Interest | none |
  | 6 | Other Income | none |
  | 7 | Other Expense | none |
  | 8 | Return of Capital | none |
  | 9 | Reinvest Dividend | add |
  | 10 | Reinvest Interest | add |
  | 12 | Add Shares | add |
  | 13 | Remove Shares | remove |
  | 21 | Short Sell | short (lowers the net holding) |
  | 22 | Cover Short | short (raises it) |
  | 24 | Untaxed Cap Gains Dist | none |
  | 25 | Cap Gains with Taper Relief | none |
  | 26 | Taxed Cap Gains Dist | none |
  | 27 | Reinvest Untaxed Cap Gains | add |
  | 28 | Reinvest Tapered Cap Gains | add |
  | 29 | Reinvest Taxed Cap Gains | add |
  | 32 | Transfer In | add |
  | 33 | Transfer Out | remove |
  | 34 | Transfer In Short | short (lowers it) |
  | 35 | Transfer Out Short | short (raises it) |

  Transfers between investment accounts are a pair (32/33 or 34/35) linked by `TRN_XFER`, with `grftt` bit 20 set
  (1048592 and 1048596). Staging nets short positions into the holding, as Money's Portfolio Manager does (sample: 187
  long and 1 short shows as 186; all 5 investment account values then match). `src_act` is staged, so a target can
  keep them apart.
- On the real file, the value search found the add/remove codes it holds (1, 9, 10, 32 add; 2, 13, 33 remove): the
  sold-out accounts reach exactly zero shares and 7 of 8 investment account values match Money. Securities are valued
  per unit; per-100 (bond) pricing is not needed.
- Money shows an investment account's value including the cash of its linked cash account (`hacctRel`, either
  direction, to a non-investment account). Verified on the real file: with this, all 8 investment accounts match.
  The linked cash account still has its own balance in Money's account list.
- Money's **Account Balances** report shows an investment account as its own cash plus its holdings at the latest
  price, without the linked cash account, which has its own line. Verified on the synthetic sample (2026-12-10:
  "Investment" plus "Investment (Cash)" in Account Balances equal "Total Investment" in Portfolio Value; all four
  investment accounts with holdings match) and on the real file (issue 234: the two accounts with holdings, one
  with five securities and one with one, show the holdings' value; the six others are closed, at zero or cash only).
  The balance check compares investment accounts that way.
- The **Portfolio Value by Investment Account** report lists only accounts with holdings. A first real-file export
  (2026-12-10) was in another layout with no `Total <account>` rows (a header, ten rows and a Grand Total), so the
  value check compared nothing; it now fails when that happens instead of passing. Exported in the layout of
  `sample-investments.csv`, the real file's report gives 4 accounts, all matching.
- Real-file checkpoint (2026-12-10, issue 29, reports exported before the copy): 44 of 44 balances, 4 of 4 investment
  values and 33 of 33 scheduled bills match.
- Seen in the real file: `act` codes in use on investment (bit 4) rows are 1, 2, 3, 6, 8, 9, 10, 13, 32 and 33. Leaving
  out rows with codes 1, 2, 3, 6, 9 and 10 makes Money's cash balance match for 4 of 6 investment accounts. Code 6
  is Other Income: it moves cash, not shares.
- A security with no price-list (`SP`) entry is valued by Money at its latest transaction price (sample: a savings
  bond bought at 1.00). Staging stages that price with `source = 'transaction'` (`PRICE_FROM_TRANSACTION`).
- Money keeps no lots for some securities (sample: a cash management trust, a savings bond and an "other" security),
  so the lot check flags them even though the holding is right. On the sample these are the security types (`sct`) 3,
  4 and 10, and all six holdings of those types have none; the types that have lots are 1, 2, 5 and 7.
- **Cost Basis** in Money's Portfolio Value report (synthetic sample, issue 95):
  - For all six holdings without lots it is what was paid for them, commission included (`TRN.amt` of every Buy). None
    of them has a sale, a transfer or a return of capital on the sample, so how Money lowers their cost is
    **(unverified)**.
  - A return of capital lowers the cost of the units held at the time: the split security's cost is (purchase - return
    of capital) x 640 / 800, to the cent, after a later sale of a fifth. That one has lots.
  - Units transferred between accounts keep their cost, although the transfer's own amount is 0: the six units moved
    are shown at the original purchase's cost per unit. They have lots too.
- Real-file count of holdings whose lots do not account for the quantity (2026-12-25, issue 95, counts only, section 6
  of `importer/mny/scripts/investment-facts.sql`): 14 pairs of account and security ever held, 6 held now. Of the 6,
  the lots of 5 match, 1 has no lots, and none has lots that differ. 4 more were sold and have no lots. So one holding
  takes its cost, and five their realised gain, from the average cost (`docs/schema-design.md`, D23). On the sample:
  13 held, 6 whose lots match, 6 without lots, and 1 whose lots differ (it has an open short sale).
- **Investment transactions** beside Money's Investment Transactions report (synthetic sample, issue 631, all 53 rows):
  - Quantity, price, commission and total are as `TRN_INV` and `TRN.amt` hold them, with the total positive whatever
    the activity and the commission counted in it. Removed shares and transfers of shares have no price or total.
  - Money shows a bond's price (`sct` 5) as 100 times `TRN_INV`'s price per unit: 1,000.00 for a stored 10.00.
  - After a stock split, `TRN_INV` itself holds the quantity and price of the earlier transactions in units after it: the
    sample's sale of 20 at 5,000.00, made before its 8 for 1 split, is stored as 160 at 625.00. Whether it is so on the
    real file is **(unverified)** (issue 96).
- **Portfolio Manager, Holdings view** (synthetic sample, 2026-12-28, issue 631):
  - *%Port* is a share of the whole portfolio, linked cash counted, not of the holding's account: 400,000.00 of
    2,162,028.00 is 18.50%. All 13 holdings match.
  - *Gain* is not the Portfolio Value report's Unrealised Gain / Loss. It adds the income received: dividends, interest,
    other income less other expense, capital gains distributions, and every reinvested amount. The split security's
    -26,410.00 is -40,410.00 plus seven dividends of 2,000.00. Returned capital and gains on sales are not added.
    Checked to the cent on the holdings of its "Investment" account that have income, but for the one with a short
    sale open (issue 632): that one's 15,527.94 is 187.50 more than its market value less cost (997.44) and its income
    (14,343.00). 187.50 is the open short unit's proceeds (87.50) and its market value (100.00), so Money seems to
    count the proceeds and not take the unit's value off **(unverified)**.
  - *Last Tran.* leaves some activities out. It skips reinvested dividends (Index shows its buy, not three later ones),
    and is empty for a holding with only transfers of shares. Which others it skips is **(unverified)**.
- `TRN.amt` on an investment row is signed from the holding's side (synthetic sample, 2026-12-08, every row): positive
  for Buy, Other Expense, Add Shares and Cover Short (cash goes into the holding); negative for Sell, Dividend,
  Interest, Other Income, Return of Capital, Short Sell and every reinvest and capital-gains code (cash comes out, or
  income is booked against it); 0 for Remove Shares and the four transfer codes (Add Shares can also be 0). The app
  import keeps the absolute value as the activity's total and stops on a sign that contradicts its activity.
- Real-file counts for the app schema's investment rules (2026-12-11, issue 67, counts only, from
  `importer/mny/scripts/investment-facts.sql` on the staging database). None contradicts V2:
  - **Amount sign per activity**, as on the sample: Buy positive (102) or 0 (2); Sell (7), Dividend (130), Other
    Income (1), Return of Capital (1), Reinvest Dividend (33) and Reinvest Interest (12) all negative; Remove Shares
    (1), Transfer In (1) and Transfer Out (1) all 0. No voided investment rows. So a Buy can be 0 on the real file
    too, and no activity has both signs: V2's unsigned `total_cents` loses nothing.
  - **Security**: every row names a security that exists, Dividend and Other Income included. No null, no negative
    (Money's "none") and no dangling `hsec`. V2's rule that only income and expense activities may lack one holds.
  - **Transfers**: one pair, Transfer Out to Transfer In, linked both ways, in different accounts, with the same
    security and quantity and no cash transaction. No unlinked or one-way transfer. V2's transfer check passes.
  - **No negative** quantity, price or commission, no null activity, and no activity code outside the table above.
  - **Lot type** (`TRN_INV.lott`): -1 on 151 rows (Buy 101, Sell 4, Reinvest Dividend 32, Reinvest Interest 12,
    Remove Shares 1, Transfer In 1); 1 on 8 rows (Buy 3, Sell 3, Reinvest Dividend 1, Transfer Out 1); null on the
    132 others (Dividend 130, Other Income 1, Return of Capital 1: no `TRN_INV` detail, or no `lott` in it). On
    `LOT`, `lott` is 0 on 40 lots and 1 on 14. What -1, 0 and 1 mean is **(unverified)**; mapping them to
    `lot_method` needs a synthetic sample.
- Money keeps an open lot of quantity 0 for a short position (sample: 2, from Short Sell and Transfer In Short). It
  holds nothing; the app import skips it, counted.

- Security types (`SEC.sct`), verified on the synthetic sample (2026-12-24), whose securities are named after their
  type:

  | `sct` | Securities in the sample | Staged `kind` |
  |---|---|---|
  | 1 | Telstra | `share` |
  | 2 | Unit Trust | `managed_fund` |
  | 3 | Savings Bond | `bond` |
  | 4 | Cash Management Trust | `cash` |
  | 5 | Corporate Bond, Government Bond, Other Bond | `bond` |
  | 7 | Index, and Money's three built-in indexes | `index` |
  | 9 | `*Cash*`, a row Money makes itself | `cash` |
  | 10 | Other, CoSuper, PerSuper, Transferrable | `other` |

  6 and 8 not seen: an option and a term deposit are likely **(unverified)**. Money has no type for ETFs,
  superannuation or crypto: they carry whichever type they were given.

- `TRN_INV` rows join to `TRN` by `htrn`; `act` is the activity type, `hsec` the security. `SP` holds prices over time.
- Staging carries only today's holdings and the latest prices. The extractor computes quantities from the full history,
  including splits, and the result is checked by comparing market value with what Money displays. **(unverified)**
  `TRN_INV` columns for quantity and price; confirm by listing column names and types only.

## Budgets (`BGT`, `BGT_BKT`, `BGT_ITM`, `SAV_GOAL`)

Seen on synthetic samples (2026-12-04): one set up with the Essential budget, one with the Advanced budget, and the
Advanced one again with custom monthly amounts, weekly and yearly lines, subcategory lines and two savings goals,
checked against Money's budget screens.

- `BGT`: `fSimple` 1 = Essential, 0 = Advanced. `frq` / `cFrqInst` use the schedule codes (3 / 1.0 = monthly).
  `dtStart`, `dtEnd` hold Money's far-future placeholder (`+10000-02-28`) when unset. `szFull` is not a name (control
  characters). A file can hold more than one: the second Advanced sample has budget 1 (`bf` 6, `grfBgtStep` 191, the
  one Money shows) and budget 2 (`bf` 1, `grfBgtStep` 255, `dtStart` set, every amount 0, its own 14 groups and 36
  items). Budget 1 is the Essential budget converted in place (same `sguid` as in the Essential file; only `fSimple`,
  `bf` and `grfBgtStep` changed). Budget 2 was written in one instant (every row has the same `dtSerial`), four
  minutes before budget 1 was last saved. It is not Autobudget: re-running Autobudget on Expenses (third Advanced
  sample) added a 0.00 line for every expense category without one (67 lines) and a new "Tax" group to budget 1, the
  live budget, left existing amounts alone, and did not touch budget 2. Budget 2 holds Money's default Advanced group
  set at zero, and was written when the user switched the file to Advanced. Money keeps one
  live budget: creating a new budget warns that it will delete the existing one. So a second `BGT` row is a leftover of
  the switch, not a budget the user sees. `BGT.bf` bit 2 marks the live budget, on every file seen: Essential sample
  `bf` 2; Advanced sample 6 (live) and 1 (leftover); the real file 14 (Essential, the budget in use) beside
  12, 12 and 1. Staged as `budget.is_live`; `v_chk_budget_live` fails the run unless exactly one budget is live.
  Bits 1, 4 and 8 of `bf` are not known. `stage.code_count entity=BUDGET column=bf` logs each row's flags.
  What `bf` and `grfBgtStep` mean (Essential had `bf` 2, `grfBgtStep` 934) is unknown.
- `BGT_BKT`: groups ("buckets"). `bbt` 0 income, 1 spending group, 4 debt, 5 transfers into budget accounts,
  6 transfers out of budget accounts. 2 and 3 not seen.
- `BGT_ITM`: one line per budgeted category: `hcat`, `hbgtbkt` (group), `amtPerFrq` (signed: income positive,
  spending negative) per `frq` / `cFrqInst`, `amtAlert`, `grfFlags` (0), `hbgtitmLink` (-1 = none). `szFull` is set
  only on lines created by the Essential set-up.
- `BGT_ITM.bif`: bit 8 = the line is for a subcategory ("Wages & Salary : Bonus"); bit 16 = Custom, amounts entered by
  month. A Custom line keeps its old `amtPerFrq` (Money shows it greyed out) but Money ignores it.
- `BGT_ITM.amt1`..`amt12`: a Custom line's amounts by calendar month, 1 = January (a budget started in December still
  stores January in `amt1`). Every month is stored, zeros included. Null on non-custom lines.
- Money's monthly figure for a line, half-up, matched to the cent on the budget screen and the Annual Budget report
  (2026-12-04, every frequency Money offers): a year is 365.25 days, and for every n periods
  - daily: x 365.25 / n / 12 (5.00 daily shows 152.19);
  - weekly: x 365.25 / (7 n) / 12 (200.00 weekly 869.64; every other week 434.82; 400.00 every four weeks 434.82);
  - twice a month: x 2;
  - monthly: / n (2,000.00 every other month 1,000.00; every four months 500.00; 10,000.00 every three months
    3,333.33; 500.00 twice a year, `frq` 5 / `cFrqInst` 2, 83.33);
  - yearly: / (12 n) (5,000.00 yearly 416.67; 10,000.00 every other year 416.67);
  - Custom: sum of the 12 months / 12.
  Group totals are the sum of the rounded line figures (83.33 + 833.33 shows 916.66). The Annual Budget report's yearly
  total is the unrounded monthly figure x 12 (daily 5.00 gives 1,826.25, not 12 x 152.19). An earlier reading of
  279.38 for a 128.50 every-other-week loan line was wrong: the later screen's Debt total (7,599.56) gives 279.37, as
  the rule does.
- The Annual Budget report for 2027 shows most February figures reduced by 28 / 30.4375 (434.82 becomes 400.00), while
  2028 does not. A report quirk, not stored in the file; staging does not model it.
- Money's budget screens also show lines that come from scheduled bills and deposits (loan payments under Debt, a
  twice-a-month bill, a pay deposit under Regular income). They are not `BGT_ITM` rows; staging has them as schedules.
- `SAV_GOAL`: savings goals (`szFull` name, `dt` target date, `amt` target amount, `hbgt`). Verified against Money's
  Savings goals screen.
- Switching modes in Money keeps the same item rows; only `BGT` changes.

## Error handling in the old importer

It wrapped most steps in `Debug.Print` and carried on, so failures were silent and left partial data. The new tool stops
or reports, always with counts.
