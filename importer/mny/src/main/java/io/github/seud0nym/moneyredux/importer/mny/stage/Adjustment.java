package io.github.seud0nym.moneyredux.importer.mny.stage;

/**
 * Something the transform changed or decided about a row, counted per entity and logged as counts.
 * None of these stop a run; failures are {@link
 * io.github.seud0nym.moneyredux.importer.mny.Reason}s.
 */
public enum Adjustment {
  /** Name was null or blank; replaced by "Account 12" style text. */
  NAME_MISSING,
  /** Name had leading or trailing whitespace. */
  NAME_TRIMMED,
  /** Name clashed (ignoring case) with an earlier row's; a " (2)" style suffix was added. */
  NAME_DUPLICATE_RENAMED,
  /** Special non-account row in ACCT (a key holder: _MoneyRedux or _Twilite); skipped. */
  SKIPPED_SPECIAL_ROW,
  /** No usable open date; the account's first transaction date was used. */
  OPEN_DATE_FROM_FIRST_TXN,
  /** No usable open date and no transactions; the file's first transaction date was used. */
  OPEN_DATE_FROM_FILE_START,
  /** No usable open date, no transactions anywhere; the run date was used. */
  OPEN_DATE_FROM_RUN_DATE,
  /** Open date was after the account's first transaction; moved back to it. */
  OPEN_DATE_MOVED_TO_FIRST_TXN,
  /** Opening balance was null; 0 used. */
  OPENING_BALANCE_NULL,
  /**
   * Account is closed; closed_on is its last transaction date (or its open date if it has none).
   */
  CLOSED_ON_FROM_LAST_TXN,
  /** Related account id pointed at no staged account, or at itself; dropped. */
  RELATED_DANGLING,
  /** Account's institution (ACCT.hfi) pointed at no FI row; dropped. */
  INSTITUTION_DANGLING,
  /**
   * Credit card whose ACCT.amtLimit is positive (Money stores a card's limit negative); no credit
   * limit staged, the raw value kept.
   */
  CREDIT_LIMIT_POSITIVE_IN_MONEY,
  /**
   * ACCT.amtLimit set (non-zero) on an account that is not a credit card; not a credit limit, the
   * raw value kept.
   */
  LIMIT_NOT_CREDIT_CARD,
  /**
   * Parent id pointed at no row of the same entity (or, for a classification value, at a value of
   * another classification), or at the row itself; dropped, so the row is top-level.
   */
  PARENT_DANGLING,
  /** Parent links formed a cycle; the lowest id in the cycle was made top-level. */
  PARENT_CYCLE,
  /** Money's name held the parent's name as a prefix; only the leaf was kept. */
  LEAF_FROM_PATH,
  /** Category type code unknown or null; kind taken from the parent. */
  KIND_FROM_PARENT,
  /**
   * Top-level CAT row with no income/expense type and no children: a Money classification value.
   * Staged in classification_value instead of category.
   */
  MOVED_TO_CLASSIFICATION_VALUE,
  /**
   * Classification value whose CAT.hct names no CT row (or CAT has no hct column); classification
   * unknown.
   */
  CLASSIFICATION_UNKNOWN,
  /** Transaction classification pointing at no classification value; dropped. */
  CLASSIFICATION_DANGLING,
  /**
   * Split lines did not add up to the transaction (Money shows the gap as unassigned); one
   * uncategorised split carrying the difference was added. The transaction total, and so the
   * balance, is Money's.
   */
  SPLIT_REMAINDER_ADDED,
  /**
   * Transfer whose other side is a split line; linked through split_transfer. Counted per
   * transaction side.
   */
  TRANSFER_TO_SPLIT_LINKED,
  /**
   * Investment transaction (grftt bit 4): not cash in its own account; staged in investment_txn.
   */
  MOVED_TO_INVESTMENT,
  /** Schedule frequency (frq, cFrqInst) has no staging equivalent. Skipped. */
  SCHEDULE_FREQUENCY_UNSUPPORTED,
  /** Schedule's template transaction (lHtrn) is not in TRN. Skipped. */
  SCHEDULE_TEMPLATE_MISSING,
  /**
   * Otherwise active schedule on a closed account, or transferring to one; staged as not active.
   */
  SCHEDULE_ACCOUNT_CLOSED,
  /**
   * Estimated bill whose template holds no amount: the average of its last cEstInst payments was
   * used.
   */
  SCHEDULE_AMOUNT_ESTIMATED,
  /**
   * Transfer bill whose template holds 0.00: the card account's planner estimated spending
   * (ACCT.amtSpending).
   */
  SCHEDULE_AMOUNT_CARD_SPENDING,
  /** Credit card whose payment code (ACCT.cpm) is neither 0 nor 1; staged as not known. */
  CARD_PAYMENT_CODE_UNKNOWN,
  /**
   * Credit card paid in full that was never balanced against a statement in Money, so its closing
   * day is not known.
   */
  CARD_STATEMENT_DAY_UNKNOWN,
  /** Schedule amount (an estimate in Money) had fractional cents; rounded half-even. */
  SCHEDULE_AMOUNT_ROUNDED,
  /** Schedule's template transaction has no account. Skipped. */
  SCHEDULE_TEMPLATE_NO_ACCOUNT,
  /**
   * Schedule template has no account (Money shows the bill with no "pay from" account); staged with
   * none.
   */
  SCHEDULE_NO_ACCOUNT,
  /**
   * Loan payment schedule: principal and interest worked out for the next due date from the loan's
   * rate.
   */
  LOAN_INTEREST_COMPUTED,
  /**
   * Loan payment schedule whose split could not be worked out (daily, no rate); template lines
   * kept.
   */
  LOAN_SPLIT_UNSUPPORTED,
  /**
   * Security type (SEC.sct) missing or not seen before; staged as kind 'other' with the code kept.
   * {@code stage.code_count entity=SECURITY column=sct} gives the count per code (-1 for none).
   */
  SECURITY_TYPE_UNKNOWN,
  /**
   * Security with no price-list entry: its latest transaction price was staged as its price
   * (Money's last price).
   */
  PRICE_FROM_TRANSACTION,
  /**
   * Budget or budget item frequency (frq, cFrqInst) not representable; staged with no frequency.
   */
  BUDGET_FREQUENCY_UNKNOWN,
  /** Budget group or item whose budget (hbgt) is not in BGT. Skipped. */
  BUDGET_ORPHAN,
  /** Budget group type (BGT_BKT.bbt) not seen before; staged as kind 'other' with the code kept. */
  BUDGET_GROUP_TYPE_UNKNOWN,
  /** Budget item category not staged; staged with no category. */
  BUDGET_CATEGORY_MISSING,
  /** Budget item group not staged; staged with no group. */
  BUDGET_GROUP_MISSING,
  /**
   * Budget item with custom amounts by month (BGT_ITM.bif bit 16); its monthly figure is the
   * months' average.
   */
  BUDGET_CUSTOM,
  /**
   * Budget item whose frequency has no known monthly figure (once, unknown); monthly_cents left
   * empty.
   */
  BUDGET_MONTHLY_UNKNOWN,
  /** Scheduled transfer: the template's TRN_XFER partner gives the transfer account. */
  SCHEDULE_TRANSFER,
  /**
   * Schedule line that is a transfer (a loan payment's principal): its TRN_XFER partner gives the
   * line's transfer account.
   */
  SCHEDULE_LINE_TRANSFER,
  /** Schedule end date (dtMax) before its start; ignored. */
  SCHEDULE_END_BEFORE_START,
  /**
   * Later BILL row of a staged schedule (an edit from that occurrence on, or of that occurrence
   * alone: not told apart) on the date the series gives it. Not staged as an exception.
   */
  SCHEDULE_EDIT_ON_RULE,
  /**
   * Later BILL row of a staged schedule on another date than the series gives it (a moved series or
   * one moved occurrence: not told apart). Not staged as an exception; next due follows it.
   */
  SCHEDULE_EDIT_MOVED,
  /** Staged schedule with a skipped occurrence recorded (BILL.iinstLastSkipped). Not staged. */
  SCHEDULE_SKIP_RECORDED,
  /** Bill payment (TRN.hbillHead) linked to its staged schedule. */
  BILL_PAYMENT_LINKED,
  /** Linked bill payment posted on another date than its occurrence's. */
  BILL_PAYMENT_OFF_DATE,
  /** Linked bill payment whose occurrence date could not be worked out (TRN.iinst); left empty. */
  BILL_LINK_OCCURRENCE_UNKNOWN,
  /** Bill payment whose schedule was not staged; left unlinked. */
  BILL_LINK_SCHEDULE_NOT_STAGED,
  /** Bill payment that is an investment transaction; the link is not carried. */
  BILL_LINK_ON_INVESTMENT,
  /** Price row for a security not in SEC. Skipped. */
  PRICE_SECURITY_MISSING,
  /** Price row without a usable date or with no or a negative price. Skipped. */
  PRICE_UNUSABLE,
  /** Two prices for one security on one day; the latest entered (highest hsp) was kept. */
  PRICE_SAME_DAY_DUPLICATE,
  /**
   * TRN_INV row whose transaction is not a staged investment transaction (e.g. excluded). Skipped.
   */
  DETAIL_WITHOUT_INVESTMENT_TXN,
  /**
   * TRN_INV quantity stored as negative in Money (the default rule assumes unsigned quantities).
   */
  QUANTITY_NEGATIVE_IN_MONEY,
  /** Investment transaction with a quantity but no known security; left out of holdings. */
  QUANTITY_SECURITY_MISSING,
  /** Computed holding below zero; not staged (holdings must be positive). Logged by id. */
  HOLDING_NEGATIVE,
  /** LOT row for an account or security that is not staged, or without a quantity. Skipped. */
  LOT_UNUSABLE,
  /**
   * Investment transaction with a classification; investment_txn has no classification column yet.
   */
  CLASSIFICATION_ON_INVESTMENT,
  /**
   * Cash-side transaction linked to an investment transaction (recorded on investment_txn). Counted
   * per cash side.
   */
  TRANSFER_TO_INVESTMENT_LINKED,
  /** Investment transaction linked to another investment transaction. Counted per side. */
  TRANSFER_BETWEEN_INVESTMENTS,
  /** TRN_XFER row linking two split children; staging has no place for it. */
  TRANSFER_BETWEEN_SPLIT_CHILDREN,
  /** Split child named as the parent of another split child. */
  SPLIT_PARENT_IS_CHILD,
  /** Split child whose parent htrn is not in TRN. */
  SPLIT_PARENT_MISSING,
  /** Loyalty award for a program that does not exist. Skipped. */
  SKIPPED_PROGRAM_MISSING,
  /** Account id pointed at no staged account; dropped. */
  ACCOUNT_DANGLING,
  /** Loyalty units had more than six decimal places; rounded half-even to x1e6. */
  UNITS_ROUNDED,
  /**
   * Top-level category with an unknown or null type code; all its typed children agree, so their
   * kind is used.
   */
  KIND_FROM_CHILDREN,
  /**
   * Top-level category with an unknown or null type code and no agreeing children; expense assumed.
   */
  KIND_DEFAULT_EXPENSE,
  /** Expense category with the type code -1; staged as necessary, which is what Money shows. */
  EXPENSE_TYPE_DEFAULT_NECESSARY,
  /** One of Money's two category headings (INCOME and EXPENSE), staged marked as such. */
  CATEGORY_GROUPING,
  /** Category's own type disagrees with its parent's kind; its own was kept. */
  KIND_DIFFERS_FROM_PARENT,
  /** Category or payee is hidden in Money; emitted anyway (transactions can use it). */
  HIDDEN_KEPT,
  /**
   * Two CT rows have the same ctid (the classification slot); the later row is staged with no slot.
   */
  CLASSIFICATION_SLOT_DUPLICATE,

  // Transactions (TRN, TRN_SPLIT, TRN_XFER).
  /**
   * Excluded by grftt bits (see MoneyValues.GRFTT_EXCLUDED); not a register transaction. Skipped.
   */
  SKIPPED_EXCLUDED,
  /** No account (null or -1 hacct). Skipped. */
  SKIPPED_NO_ACCOUNT,
  /**
   * Account exists in TRN but was not staged (e.g. the special _Twilite row, or an unknown hacct).
   * Skipped.
   */
  SKIPPED_ACCOUNT_NOT_STAGED,
  /** No usable date. Skipped. */
  SKIPPED_DATE_UNUSABLE,
  /** Split child whose parent was not staged. Skipped. */
  SKIPPED_SPLIT_ORPHAN,
  /** TRN row that is a split child; staged as a txn_split row of its parent. */
  TXN_MOVED_TO_SPLIT,
  /** TRN_SPLIT row naming a child that is not in TRN. */
  SPLIT_LINK_DANGLING,
  /** A child listed twice in TRN_SPLIT; the first link was used. */
  SPLIT_LINK_CONFLICT,
  /** Split numbers were not 0, 1, 2, ... in Money; renumbered in iSplit order. */
  SPLIT_RENUMBERED,
  /** Transaction without children; one split with its own category was added. */
  IMPLICIT_SPLIT,
  /** Voided transaction; kept with is_void = 1 (it does not count in balances). */
  VOID_KEPT,
  /** Amount was null; 0 used. */
  AMOUNT_NULL,
  /** Payee id pointed at no payee; dropped. */
  PAYEE_DANGLING,
  /** Category id pointed at no category; the split is uncategorised. */
  CATEGORY_DANGLING,
  /** Transaction number (TRN.szId) in a form not understood; kept as Money stores it. */
  TXN_NUMBER_FORM_UNKNOWN,
  /** Cleared state code unknown; uncleared used. */
  CLEARED_STATE_UNKNOWN,
  /**
   * Transfer side linked to more than one transaction (or to itself); left unlinked. Counted per
   * side.
   */
  TRANSFER_CONFLICT,
  /** Transfer partner was not staged; left unlinked. Counted per side. */
  TRANSFER_SIDE_NOT_STAGED
}
