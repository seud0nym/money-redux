package io.github.seud0nym.moneyredux.server.imports;

import java.util.Locale;

/** What a Money import counts: logged, returned and stored in {@code import_run.counts_json}. */
public enum ImportCount {
  INSTITUTION,
  /** Hidden in Money; imported, but the app has no hidden flag for institutions. */
  INSTITUTION_HIDDEN_NOT_STORED,
  ACCOUNT,
  /** A Money limit on an account that is not a credit card: its meaning is not known. */
  ACCOUNT_LIMIT_DROPPED,
  /** An account given the last four characters of its number (D11a). */
  ACCOUNT_NUMBER,
  /** An account whose number in Money could not be read: no marker account, or a wrong one. */
  ACCOUNT_NUMBER_NOT_READ,
  /** A credit card Money pays in full, set to pay its statement balance (D20). */
  CARD_PAID_IN_FULL,
  /**
   * An open credit card Money pays in full but never balanced against a statement, so its closing
   * day is not known and it is not set to pay its statement balance (D20).
   */
  CARD_PAID_IN_FULL_NO_STATEMENT_DAY,
  /** An account whose kind has no account group in the map given. */
  ACCOUNT_WITHOUT_GROUP,
  /** An opening-balance transaction (D8), one per account with a non-zero opening balance. */
  OPENING_TXN,
  PAYEE,
  /** A hidden Money name variation, imported as an exact alias of its payee. */
  PAYEE_ALIAS,
  /** A name variation with its payee's own name (ignoring case): nothing to add. */
  PAYEE_ALIAS_SAME_AS_NAME,
  /** A name variation repeated under the same payee: added once. */
  PAYEE_ALIAS_REPEATED,
  CATEGORY,
  /** A staged category whose id is also a classification value. */
  CATEGORY_SKIPPED_CLASSIFICATION,
  /**
   * One of Money's two category headings, INCOME and EXPENSE: not a category here (D4). What names
   * one directly has no category, and is counted by the {@code *_CATEGORY_GROUPING} counts.
   */
  CATEGORY_GROUPING,
  /** A sub-category whose staged kind differs from its parent's: it takes the parent's. */
  CATEGORY_KIND_FROM_PARENT,
  CLASSIFICATION,
  /** A staged classification with no slot (Money's category dimension): not a classification. */
  CLASSIFICATION_WITHOUT_SLOT,
  CLASSIFICATION_VALUE,
  /** A value with no staged classification, given the classification of the slot it is used in. */
  CLASSIFICATION_VALUE_FROM_SLOT,
  TXN,
  /** Split lines, synthesised transfer lines included, opening lines not. */
  TXN_SPLIT,
  /** A line whose category in Money is one of its headings: imported with none. */
  TXN_SPLIT_CATEGORY_GROUPING,
  /** The one line given to each side of a transfer, which staging stores without lines. */
  TRANSFER_SPLIT_SYNTHESISED,
  TRANSFER_PAIR,
  /** A transfer between a split line and a whole transaction. */
  SPLIT_TRANSFER_PAIR,
  TXN_CLASSIFICATION,
  SPLIT_CLASSIFICATION,
  SECURITY,
  SECURITY_PRICE,
  /** An investment activity: a {@code txn} of kind investment with its {@code investment_txn}. */
  INVESTMENT_TXN,
  /** The cash transaction's split linked to its investment activity. */
  INVESTMENT_CASH_LEG,
  /** A transfer of shares between two investment accounts. */
  INVESTMENT_TRANSFER_PAIR,
  /** Money's lot type on an activity: its codes are not known, so no lot method is stored. */
  INVESTMENT_LOT_TYPE_DROPPED,
  INVESTMENT_LOT,
  /** A lot of no units (Money keeps one for a short sale): nothing to import. */
  INVESTMENT_LOT_EMPTY,
  /** A lot with no opening activity in the import: none in Money, or one not staged. */
  INVESTMENT_LOT_WITHOUT_OPEN_TXN,
  /** A lot that is part of its opening activity: its cost is that share of the activity's total. */
  INVESTMENT_LOT_COST_SHARED,
  /** Money's link from a lot to the lot it was split from: not stored. */
  INVESTMENT_LOT_CHAIN_DROPPED,
  /** A closed lot, imported as one disposal of the whole lot. */
  LOT_DISPOSAL,
  /** A disposal whose closing activity is not in the import. */
  LOT_DISPOSAL_WITHOUT_CLOSE_TXN,
  LOAN,
  LOAN_RATE,
  /** A loan whose interest category in Money is one of its headings: imported with none. */
  LOAN_CATEGORY_GROUPING,
  /**
   * A loan whose payments are not worked out: not monthly or weekly, no rate, not exactly one
   * active schedule paying it, a payment staging could not split, or one due by the day the loan
   * was opened.
   */
  LOAN_INTEREST_MANUAL,
  SCHEDULE,
  /** Schedule lines, synthesised transfer lines included. */
  SCHEDULE_SPLIT,
  /** A schedule line whose category in Money is one of its headings: imported with none. */
  SCHEDULE_SPLIT_CATEGORY_GROUPING,
  /** The line given to a scheduled transfer that staging stores without lines. */
  SCHEDULE_TRANSFER_SPLIT_SYNTHESISED,
  /** A loan payment schedule whose principal and interest are worked out for each payment. */
  SCHEDULE_LOAN_PAYMENT,
  /**
   * A schedule staged as active whose next date is past its end date, or whose occurrences are all
   * done: it has ended, so it has no next bill to check.
   */
  SCHEDULE_ENDED,
  /**
   * A schedule staged with the {@code loan} amount method whose loan has the {@code manual}
   * interest rule: imported as {@code fixed}, keeping staging's lines.
   */
  SCHEDULE_LOAN_METHOD_FIXED,
  /** A schedule entered automatically more days early than the app allows, given the most. */
  SCHEDULE_DAYS_EARLY_REDUCED,
  /** An entered bill payment linked to the schedule and occurrence it paid. */
  SCHEDULE_LINK,
  /** A bill payment whose occurrence staging could not tell: imported without its link. */
  SCHEDULE_LINK_NO_OCCURRENCE,
  /** A bill payment of a schedule the import did not write: imported without its link. */
  SCHEDULE_LINK_SCHEDULE_SKIPPED,
  /** The live budget's mode, frequency, end date and raw codes: not stored. */
  BUDGET_SETTINGS_DROPPED,
  /** A budget left over from switching between Essential and Advanced: dropped. */
  BUDGET_LEFTOVER,
  BUDGET_LEFTOVER_GROUP,
  BUDGET_LEFTOVER_ITEM,
  BUDGET_GROUP,
  BUDGET_LINE,
  /**
   * A budget line whose category in Money is one of its headings: imported with none, so by its
   * name or a stand-in.
   */
  BUDGET_LINE_CATEGORY_GROUPING,
  /** A budget line with neither category nor name, named by its Money id. */
  BUDGET_LINE_NAME_STAND_IN,
  /** Money's link from a budget line to another: not stored. */
  BUDGET_LINE_LINK_DROPPED,
  BUDGET_LINE_MONTH,
  SAVINGS_GOAL,
  /** A savings goal with no name, named by its Money id. */
  SAVINGS_GOAL_NAME_STAND_IN,
  /** A savings goal amount of 0 or less: stored as no amount. */
  SAVINGS_GOAL_TARGET_DROPPED;

  /** The key in {@code counts_json} and in the log. */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }
}
