package io.github.seud0nym.moneyredux.importer.mny.log;

import static io.github.seud0nym.moneyredux.importer.mny.log.Field.*;

import io.github.seud0nym.moneyredux.common.log.LogCode;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** Every event the extractor can log, with the fields it requires and the fields it may carry. */
public enum Code implements LogCode {
  RUN_START("run.start", Level.INFO, req(COMMAND, PASSWORD_SET, ENCRYPTED)),
  RUN_DONE("run.done", Level.INFO, req(RESULT, MS)),
  RUN_FAILED(
      "run.failed",
      Level.ERROR,
      req(STEP, REASON),
      EXCEPTION,
      TABLE,
      TABLE_NO,
      COLUMN,
      COLUMN_NO,
      ROW,
      ACCESS_TYPE,
      ID,
      FORMAT_VERSION,
      EXPECTED,
      CHECK_INPUT),
  CLI_USAGE("cli.usage", Level.ERROR, req(REASON)),
  CLEANUP_FAILED("cleanup.failed", Level.WARN, req(STEP, EXCEPTION)),

  SOURCE_COPIED("source.copied", Level.INFO, req(SIZE_DIGITS)),
  SOURCE_OPENED("source.opened", Level.INFO, req(FORMAT, TABLES)),

  RAW_TABLE_COPIED(
      "raw.table_copied",
      Level.INFO,
      req(
          TABLE,
          TABLE_NO,
          COLUMNS,
          COLUMNS_WRITTEN,
          ROWS_DECLARED,
          ROWS_READ,
          ROWS_WRITTEN,
          MATCH)),
  RAW_VERIFIED("raw.verified", Level.INFO, req(TABLES, ROWS, MISMATCHES, INTEGRITY_OK, RESULT)),
  RAW_PUBLISHED("raw.published", Level.INFO, req(TABLES, ROWS)),
  RAW_DISCARDED("raw.discarded", Level.ERROR, req(REASON)),

  STAGE_START("stage.start", Level.INFO, req(FORMAT_VERSION)),
  /** A column the transform needs is missing or has the wrong type. */
  STAGE_COLUMN_MISSING(
      "stage.column_missing", Level.ERROR, req(TABLE, TABLE_NO, COLUMN), ACCESS_TYPE),
  /**
   * Lists a table's real columns after a missing column, so the mapping can be fixed from
   * structure.
   */
  STAGE_COLUMN_AVAILABLE(
      "stage.column_available", Level.INFO, req(TABLE, TABLE_NO, COLUMN, COLUMN_NO, ACCESS_TYPE)),
  STAGE_COLUMN_PROFILE(
      "stage.column_profile", Level.INFO, req(TABLE, TABLE_NO, COLUMN, ROWS, NULLS)),
  STAGE_ACCOUNT_KIND("stage.account_kind", Level.INFO, req(SRC_TYPE, KIND, COUNT)),
  /**
   * Whether the account numbers were unscrambled, and how many accounts have one that was (DECODED)
   * and one that was not (LOCKED). With a key, also why not: longer than the marker's, or nonsense
   * of either kind (AccountNumbers.Unread). Never a number, nor a part of one.
   */
  STAGE_ACCOUNT_NUMBERS(
      "stage.account_numbers",
      Level.INFO,
      req(ACCOUNT_NUMBERS, DECODED, LOCKED, TOO_LONG, KEY_SYMBOLS, NOT_LATIN)),
  /**
   * Credit cards per raw ACCT.cpm code (-1 for null): how many have the planner's estimated
   * spending, and how many a statement closing day.
   */
  STAGE_CARD_PAYMENT(
      "stage.card_payment", Level.INFO, req(SRC_TYPE, COUNT, WITH_SPENDING, WITH_STATEMENT_DAY)),
  /** Categories per raw CAT.lType code at each depth (0 = top level), to check the kind mapping. */
  STAGE_CATEGORY_TYPE("stage.category_type", Level.INFO, req(DEPTH, SRC_TYPE, COUNT)),
  STAGE_UNKNOWN_ACCOUNT_TYPE("stage.unknown_account_type", Level.ERROR, req(SRC_TYPE, COUNT)),
  STAGE_ADJUSTED("stage.adjusted", Level.INFO, req(ENTITY, ADJUSTMENT, COUNT)),
  STAGE_ENTITY(
      "stage.entity", Level.INFO, req(ENTITY, ROWS_SOURCE, ROWS_STAGED, ROWS_SKIPPED, MATCH)),
  STAGE_CHECK("stage.check", Level.INFO, req(CHECK, ROWS)),
  STAGE_CHECK_ROW("stage.check_row", Level.ERROR, req(CHECK, ID)),
  /** Number of TRN rows with one grftt bit set. */
  STAGE_FLAG_BIT("stage.flag_bit", Level.INFO, req(BIT, COUNT)),
  STAGE_FLAG_FEATURE("stage.flag_feature", Level.INFO, req(BIT, FEATURE, COUNT)),
  STAGE_FLAG_COBIT("stage.flag_cobit", Level.INFO, req(BIT, OTHER_BIT, COUNT)),
  /** Number of TRN rows with one raw cs (cleared state) code; -1 for null. */
  STAGE_CLEARED_CODE("stage.cleared_code", Level.INFO, req(SRC_TYPE, COUNT)),
  /** One account's staged balance compared with the balance the user entered from Money. */
  STAGE_BALANCE("stage.balance", Level.INFO, req(ID, KIND, MATCH, DIFF_SIGN, DIFF_DIGITS)),
  /**
   * One group of TRN rows in an account whose balance differs from Money's: its row count and
   * whether removing or adding it would explain the difference. Never its sum.
   */
  STAGE_BALANCE_COMPONENT(
      "stage.balance_component", Level.INFO, req(ID, COMPONENT, COUNT, EXPLAINS), BIT),
  /** Rows per investment activity code (act) in a differing investment account. */
  STAGE_ACT_COUNT("stage.act_count", Level.INFO, req(ID, SRC_TYPE, COUNT)),
  /**
   * A candidate rule: leaving rows with these act codes out of cash explains EXPLAINED of DIFFERING
   * accounts.
   */
  STAGE_ACT_RULE("stage.act_rule", Level.INFO, req(RANK, EXPLAINED, DIFFERING)),
  STAGE_ACT_RULE_CODE("stage.act_rule_code", Level.INFO, req(RANK, SRC_TYPE)),
  STAGE_ACT_RULE_ACCOUNT("stage.act_rule_account", Level.INFO, req(RANK, ID)),
  /**
   * A single Money row whose inclusion (ADD) or exclusion (REMOVE) explains an account's difference
   * on its own.
   */
  STAGE_ROW_CANDIDATE("stage.row_candidate", Level.INFO, req(ID, TXN_ID, COMPONENT, EXPLAINS)),
  /**
   * A due schedule (see {@link #STAGE_SCHEDULES_DUE}) whose next occurrence alone explains an
   * account's difference: Money most likely entered it when the file was opened after the copy.
   */
  STAGE_SCHEDULE_CANDIDATE("stage.schedule_candidate", Level.WARN, req(ID, SCHEDULE_ID)),
  /**
   * Active schedules due on or before the run date. Opening the file in Money enters or offers
   * them, so reports read from Money after the copy was taken can include payments the copy lacks.
   */
  STAGE_SCHEDULES_DUE("stage.schedules_due", Level.WARN, req(COUNT)),
  /** One due schedule, by id (at most 20 are listed). */
  STAGE_SCHEDULE_DUE("stage.schedule_due", Level.INFO, req(ID)),
  /**
   * One account's staged value (cash plus holdings at the latest price) compared with Money's
   * value.
   */
  STAGE_VALUE("stage.value", Level.INFO, req(ID, KIND, MATCH, DIFF_SIGN, DIFF_DIGITS)),
  /**
   * An investment account left out of the balance check: COUNT of its holdings have no price, so
   * its balance (cash plus holdings) is unknown. The balance check then fails.
   */
  STAGE_BALANCE_UNPRICED("stage.balance_unpriced", Level.ERROR, req(ID, COUNT)),
  /** An account's value cannot be computed: a holding has no price. */
  STAGE_VALUE_UNPRICED("stage.value_unpriced", Level.ERROR, req(ID, COUNT)),
  STAGE_VALUE_SUMMARY(
      "stage.value_summary",
      Level.INFO,
      req(COMPARED, MISMATCHES, NOT_IN_INPUT, INPUT_UNMATCHED, RESULT)),
  STAGE_VALUE_NO_INPUT("stage.value_no_input", Level.INFO, req(COUNT)),
  /**
   * A quantity rule: activity-code effects and price source under which EXPLAINED of COMPARED
   * values match.
   */
  STAGE_QTY_RULE(
      "stage.qty_rule", Level.INFO, req(RANK, IS_DEFAULT, PRICE_SOURCE, EXPLAINED, COMPARED)),
  STAGE_QTY_RULE_CODE("stage.qty_rule_code", Level.INFO, req(RANK, SRC_TYPE, EFFECT)),
  STAGE_QTY_RULE_ACCOUNT("stage.qty_rule_account", Level.INFO, req(RANK, ID)),
  /** A security type (SEC.sct) the rule values per 100 of face value (bonds, term deposits). */
  STAGE_QTY_RULE_PER100("stage.qty_rule_per100", Level.INFO, req(RANK, SRC_TYPE)),
  /**
   * One security in an account whose value differs: its type code, the sign and integer-digit count
   * of its computed quantity (default rule), and whether it has a price.
   */
  STAGE_VALUE_SECURITY(
      "stage.value_security",
      Level.INFO,
      req(ID, SECURITY_ID, SRC_TYPE, QTY_SIGN, QTY_DIGITS, PRICED)),
  /**
   * Investment transactions with a quantity, per activity code, for one security in an account
   * whose value differs.
   */
  STAGE_VALUE_ACT("stage.value_act", Level.INFO, req(ID, SECURITY_ID, SRC_TYPE, COUNT)),
  /** A computed holding below zero (not staged). */
  STAGE_HOLDING_NEGATIVE("stage.holding_negative", Level.ERROR, req(ID, SECURITY_ID)),
  /** Open lots (LOT) compared with the computed holding for one account and security. */
  STAGE_LOT_CHECK("stage.lot_check", Level.INFO, req(ID, SECURITY_ID, MATCH)),
  /**
   * Whether one candidate next-date rule gives the date the user read from Money for one schedule.
   */
  STAGE_SCHEDULE_DATE("stage.schedule_date", Level.INFO, req(ID, DATE_RULE, MATCH)),
  STAGE_SCHEDULE_AMOUNT("stage.schedule_amount", Level.INFO, req(ID, AMOUNT_RULE, MATCH)),
  /** How many of the listed schedules one rule gets right. */
  STAGE_SCHEDULE_DATE_RULE(
      "stage.schedule_date_rule", Level.INFO, req(DATE_RULE, EXPLAINED, COMPARED)),
  STAGE_SCHEDULE_AMOUNT_RULE(
      "stage.schedule_amount_rule", Level.INFO, req(AMOUNT_RULE, EXPLAINED, COMPARED)),
  /**
   * For a listed schedule whose staged amount differs: what the estimated-amount rule saw (counts,
   * flags).
   */
  STAGE_SCHEDULE_ESTIMATE(
      "stage.schedule_estimate",
      Level.INFO,
      req(ID, EST_LATEST, EST_HEAD, COUNT, ROWS, CHILDREN, XFER, LATEST_ABOVE_NEXT),
      TEMPLATE_ZERO,
      HEAD_TEMPLATE_ZERO),
  /**
   * A raw column, on a row of the template's own or partner account, whose value equals Money's
   * schedule amount.
   */
  STAGE_SCHEDULE_AMOUNT_COLUMN(
      "stage.schedule_amount_column", Level.INFO, req(ID, TABLE, KEY_COLUMN, COLUMN, SIDE)),
  STAGE_SCHEDULE_CHECK_NO_INPUT("stage.schedule_check_no_input", Level.INFO, req(COUNT)),
  STAGE_BALANCE_SUMMARY(
      "stage.balance_summary",
      Level.INFO,
      req(COMPARED, MISMATCHES, NOT_IN_INPUT, INPUT_UNMATCHED, RESULT)),
  /** No balance input file; balances are listed in the private report only. */
  STAGE_BALANCE_NO_INPUT("stage.balance_no_input", Level.INFO, req(COUNT)),
  STAGE_BALANCE_INPUT_BAD("stage.balance_input_bad", Level.ERROR, req(LINE)),
  /**
   * A balance or value input line whose account name is not a staged account (line number only).
   */
  STAGE_BALANCE_INPUT_UNMATCHED("stage.balance_input_unmatched", Level.ERROR, req(LINE)),
  /** A balance or value input line whose account name fits more than one staged account. */
  STAGE_BALANCE_INPUT_AMBIGUOUS("stage.balance_input_ambiguous", Level.ERROR, req(LINE)),
  /** How a check input file was decoded: the encoding name only. */
  STAGE_CHECK_INPUT_ENCODING("stage.check_input_encoding", Level.INFO, req(CHECK_INPUT, ENCODING)),
  /** A Scheduled Bills report line that matched no staged schedule, and why (line number only). */
  STAGE_SCHEDULE_REPORT_LINE("stage.schedule_report_line", Level.ERROR, req(LINE, MISS)),
  /** Scheduled Bills report totals: bills read, matched to a staged schedule, and not matched. */
  STAGE_SCHEDULE_REPORT("stage.schedule_report", Level.INFO, req(COMPARED, EXPLAINED, DIFFERING)),
  /**
   * Report lines that were identical bills (same date, frequency, payee and amount), matched one to
   * one with as many identical staged schedules. Counted in {@link #STAGE_SCHEDULE_REPORT}'s
   * explained.
   */
  STAGE_SCHEDULE_REPORT_PAIRED("stage.schedule_report_paired", Level.INFO, req(COUNT)),
  /** Scheduled Bills report lines not matched, by reason. */
  STAGE_SCHEDULE_REPORT_MISS("stage.schedule_report_miss", Level.INFO, req(MISS, COUNT)),
  /**
   * A split transaction whose children do not sum to it: ids, counts, sign and digit count only.
   */
  STAGE_SPLIT_MISMATCH(
      "stage.split_mismatch",
      Level.ERROR,
      req(ID, COUNT, VOID_COUNT, DIFF_SIGN, DIFF_DIGITS, MATCH_WITHOUT_VOID)),
  /** Why the parents of orphaned split children were not staged: the parent's own skip reason. */
  STAGE_ORPHAN_PARENT("stage.orphan_parent", Level.INFO, req(ADJUSTMENT, COUNT)),
  /** Count of rows per raw code in one column of one entity. */
  STAGE_CODE_COUNT("stage.code_count", Level.INFO, req(ENTITY, COLUMN, SRC_TYPE, COUNT)),
  STAGE_VERIFIED("stage.verified", Level.INFO, req(MISMATCHES, CHECKS_FAILED, RESULT)),
  STAGE_PUBLISHED("stage.published", Level.INFO, req(ROWS)),
  STAGE_DISCARDED("stage.discarded", Level.ERROR, req(REASON)),
  /** The private report was written. Its location is never logged. */
  REPORT_WRITTEN("report.written", Level.INFO, req(ROWS, PUBLISHED)),

  /** One column of a raw table: names, type and counts only (the columns command). */
  COLUMN_INFO(
      "columns.column",
      Level.INFO,
      req(TABLE, TABLE_NO, COLUMN, COLUMN_NO, ACCESS_TYPE, ROWS, NULLS, DISTINCT),
      MINUS_ONE);

  private final String id;
  private final Level level;
  private final Set<Field> required;
  private final Set<Field> allowed;

  Code(String id, Level level, Field[] required, Field... optional) {
    this.id = id;
    this.level = level;
    EnumSet<Field> req =
        required.length == 0 ? EnumSet.noneOf(Field.class) : EnumSet.of(required[0], required);
    EnumSet<Field> all = EnumSet.copyOf(req);
    for (Field f : optional) {
      all.add(f);
    }
    this.required = Collections.unmodifiableSet(req);
    this.allowed = Collections.unmodifiableSet(all);
  }

  private static Field[] req(Field... fields) {
    return fields;
  }

  @Override
  public String id() {
    return id;
  }

  @Override
  public Level level() {
    return level;
  }

  @Override
  public Set<Field> required() {
    return required;
  }

  @Override
  public Set<Field> allowed() {
    return allowed;
  }
}
