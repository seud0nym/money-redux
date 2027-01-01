package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE_MONTH;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN_RATE;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOT_DISPOSAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SAVINGS_GOAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SPLIT_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT_CLEARED_BEFORE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_FORECAST_ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.InvestmentEntries;
import io.github.seud0nym.moneyredux.server.ScheduleStore;
import io.github.seud0nym.moneyredux.server.Tidying;
import io.github.seud0nym.moneyredux.server.book.AccountNumberEnvelope;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.db.tables.records.CategoryRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.StatementRecord;
import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.TableField;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Re-importing the same Money file (issue #27, docs/schema-design.md D15): Money wins, and what was
 * made in the app in Money's accounts goes once confirmed (issue #394). Synthetic canary data only;
 * every test's captured log and console are checked for leaks afterwards.
 */
class ReimportTest {

  /** Every table a Money import writes. */
  private static final List<Table<?>> TABLES =
      List.of(
          INSTITUTION,
          ACCOUNT,
          CATEGORY,
          PAYEE,
          PAYEE_ALIAS,
          CLASSIFICATION,
          CLASSIFICATION_VALUE,
          SECURITY,
          SECURITY_PRICE,
          TXN,
          INVESTMENT_TXN,
          TXN_SPLIT,
          TXN_CLASSIFICATION,
          SPLIT_CLASSIFICATION,
          LOAN,
          LOAN_RATE,
          INVESTMENT_LOT,
          LOT_DISPOSAL,
          SCHEDULE,
          SCHEDULE_SPLIT,
          BUDGET_GROUP,
          BUDGET_LINE,
          BUDGET_LINE_MONTH,
          SAVINGS_GOAL,
          BOOK);

  /** What reconciling in the app writes, which a Money import does not. */
  private static final List<Table<?>> APP_TABLES = List.of(STATEMENT, STATEMENT_CLEARED_BEFORE);

  @TempDir Path tmp;

  private BookFixture bk;
  private int fixtureCount;
  private PrintStream savedOut;
  private PrintStream savedErr;
  private final ByteArrayOutputStream console = new ByteArrayOutputStream();

  @BeforeEach
  void setUp() {
    savedOut = System.out;
    savedErr = System.err;
    PrintStream capture = new PrintStream(console, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    bk = BookFixture.create(tmp, true);
  }

  @AfterEach
  void logIsClean() {
    try {
      System.setOut(savedOut);
      System.setErr(savedErr);
      String printed = console.toString(StandardCharsets.UTF_8).toUpperCase(Locale.ROOT);
      assertFalse(printed.contains("CANARY"), "no canary text on the console");
      String log = bk.logged();
      assertFalse(log.toUpperCase(Locale.ROOT).contains("CANARY"), "no canary text in the log");
      assertFalse((printed + log).contains("Q7Z9"), "no part of an account number logged");
      assertFalse((printed + log).contains("KX55"), "no part of an account number logged");
      assertFalse(log.contains(tmp.toString()), "no path in the log");
      assertFalse(log.contains(StagingFixture.IDENTITY), "no file identity in the log");
      assertFalse(log.replace("org.sqlite.", "").contains(".sqlite"), "no file name in the log");
      assertFalse(log.contains(".db"), "no file name in the log");
      for (String line : log.split("\n")) {
        if (line.isBlank()) {
          continue;
        }
        Matcher m = EVENT.matcher(line);
        assertTrue(m.find(), "every line is an event");
        assertTrue(
            m.group(1).startsWith("import.") || m.group(1).startsWith("book."),
            "only import and book events: " + m.group(1));
      }
    } finally {
      bk.close();
    }
  }

  private static final Pattern EVENT = Pattern.compile("event=(\\S+)");

  // ---- the Money file ----

  /**
   * One synthetic Money file with something in every table the import writes: an institution, a
   * bank account with an opening balance, savings, an investment and a loan account, a spare
   * account with nothing in it, a category tree, payees (one with a name variation), a
   * classification, standard, split, classified and transfer transactions, a security with a price
   * and a buy, a loan with a payment schedule, a budget and a savings goal.
   */
  private StagingFixture money() {
    return StagingFixture.create(tmp, "stg" + (fixtureCount++) + ".sqlite")
        .institution(801, "CANARY_INST", null, false)
        .account(101, "CANARY_BANK", "bank", "2024-01-01", 10_000_000)
        .set("account", 101, "institution_id", 801L)
        .account(102, "CANARY_INVEST", "investment", "2024-01-01", 0)
        .set("account", 102, "related_account_id", 101L)
        .account(103, "CANARY_LOAN", "loan", "2024-01-01", -1_000_000)
        .account(104, "CANARY_SAVINGS", "bank", "2024-01-01", 0)
        .account(105, "CANARY_SPARE", "bank", "2024-01-01", 0)
        .category(301, null, "CANARY_FOOD", "expense")
        .category(302, 301L, "CANARY_GROCERIES", "expense")
        .category(303, null, "CANARY_INTEREST", "expense")
        .category(305, null, "CANARY_SPARE_CAT", "expense")
        .payee(201, "CANARY_SHOP", null, false)
        .payee(202, "CANARY_SHOP_VARIANT", 201L, true)
        .payee(203, "CANARY_OTHER", null, false)
        .classification(1701, "CANARY_CLS", 1)
        .classificationValue(601, 1701L, null, "CANARY_CV")
        .txn(1001, 101, "2024-01-31", -2500)
        .set("txn", 1001, "payee_id", 201L)
        .split(1001, 0, 302L, -2500, "CANARY_MEMO_ONE")
        .txnClassification(1001, 1, 601)
        .txn(1002, 101, "2024-02-01", -1000)
        .split(1002, 0, 301L, -600, null)
        .split(1002, 1, 302L, -400, null)
        .splitClassification(1002, 1, 1, 601)
        .txn(1003, 101, "2024-02-02", -5000)
        .txn(1004, 104, "2024-02-02", 5000)
        .transfer(1003, 1004)
        .txn(1006, 101, "2024-02-03", -100)
        .set("txn", 1006, "payee_id", 203L)
        .split(1006, 0, 301L, -100, null)
        .security(501, "CANARY_SECURITY")
        .price(501, "2024-03-01", 5_000_000)
        .inv(2001, 102, "2024-02-01", 501L, 1, 5000, 10_000_000L, 5_000_000L)
        .set("investment_txn", 2001, "transfer_txn_id", 1005L)
        .set("investment_txn", 2001, "commission_cents", 0L)
        .txn(1005, 101, "2024-02-01", -5000)
        .split(1005, 0, null, -5000, null)
        .inv(2002, 102, "2024-02-10", 501L, 2, -2000, 4_000_000L, 5_000_000L)
        .holding(102, 501, 6_000_000)
        .lot(1, 102, 501, 4_000_000, "2024-02-01", "2024-02-10", 2001L, 2002L)
        .lot(2, 102, 501, 6_000_000, "2024-02-01", null, 2001L, null)
        .loan(103, 6_000_000L, 20_000L, 303L)
        .schedule(901, 101L, -20_000, "monthly", 1, "2024-02-15", "2024-02-15")
        .set("schedule", 901, "month_day", 15L)
        .scheduleSplit(901, 0, 301L, -20_000)
        .budget(1801, true, "2024-07-01")
        .budgetGroup(1811, 1801, "expense", "CANARY_GROUP")
        .budgetItem(1821, 1801, 1811L, 301L, -10_000L, "weekly", 1, -43_482L)
        .budgetItem(1822, 1801, null, null, null, null, null, -1_000L)
        .set("budget_item", 1822, "is_custom", 1L)
        .set("budget_item", 1822, "name", "CANARY_LINE")
        .budgetMonth(1822, 1, -6_000)
        .budgetMonth(1822, 12, -6_000)
        .goal(1831, "CANARY_GOAL", "2025-06-30", 500_000L);
  }

  private ImportResult run(StagingFixture fx) {
    return MnyImport.run(bk.book, fx.path(), bk.log);
  }

  /**
   * Imports as {@link #run} does, confirming what it is first refused for: {@code removals} rows.
   */
  private ImportResult runConfirming(long removals, StagingFixture fx) {
    assertEquals(removals, refusedRemoval(fx).total());
    return MnyImport.run(
        bk.book, fx.path(), new MnyImport.Confirmed(false, false, removals), bk.log);
  }

  /** What the user is asked to confirm. The book must be unchanged by the refusal. */
  private AppRemoval refusedRemoval(StagingFixture fx) {
    return assertStops(ImportException.Reason.APP_ENTRIES_NOT_CONFIRMED, fx).removal();
  }

  // ---- helpers ----

  /** Every row of every imported table and every statement, in key order: did anything change? */
  private Map<String, List<Map<String, Object>>> snapshot() {
    Map<String, List<Map<String, Object>>> all = new LinkedHashMap<>();
    for (Table<?> t : Stream.concat(TABLES.stream(), APP_TABLES.stream()).toList()) {
      all.put(
          t.getName(),
          bk.dsl().selectFrom(t).orderBy(t.getPrimaryKey().getFields()).fetch().intoMaps());
    }
    return all;
  }

  private long id(Table<?> t, long mnyId) {
    @SuppressWarnings("unchecked")
    TableField<?, Long> mny = (TableField<?, Long>) t.field("mny_id");
    return bk.dsl()
        .select(t.field("id", Long.class))
        .from(t)
        .where(mny.eq(mnyId))
        .fetchOne(0, Long.class);
  }

  private String uid(Table<?> t, long mnyId) {
    @SuppressWarnings("unchecked")
    TableField<?, Long> mny = (TableField<?, Long>) t.field("mny_id");
    return bk.dsl()
        .select(t.field("uid", String.class))
        .from(t)
        .where(mny.eq(mnyId))
        .fetchOne(0, String.class);
  }

  private long balance(long accountMnyId) {
    return bk.dsl()
        .select(V_ACCOUNT_BALANCE.BALANCE_CENTS)
        .from(V_ACCOUNT_BALANCE)
        .where(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(id(ACCOUNT, accountMnyId)))
        .fetchOne(V_ACCOUNT_BALANCE.BALANCE_CENTS);
  }

  private long lastFinish() {
    return bk.dsl()
        .select(IMPORT_RUN.FINISHED_AT_MS)
        .from(IMPORT_RUN)
        .orderBy(IMPORT_RUN.ID.desc())
        .limit(1)
        .fetchOne(IMPORT_RUN.FINISHED_AT_MS);
  }

  /** A transaction made in the app: no Money id, one line. */
  private long appTxn(long accountId, Long payeeId, Long categoryId, long amount) {
    long txn =
        bk.dsl()
            .insertInto(TXN)
            .set(TXN.UID, Uid.next())
            .set(TXN.ACCOUNT_ID, accountId)
            .set(TXN.POSTED_ON, "2024-03-05")
            .set(TXN.KIND, "standard")
            .set(TXN.PAYEE_ID, payeeId)
            .set(TXN.AMOUNT_CENTS, amount)
            .set(TXN.MEMO, "CANARY_APP_TXN")
            .returning(TXN.ID)
            .fetchOne(TXN.ID);
    bk.dsl()
        .insertInto(TXN_SPLIT)
        .set(TXN_SPLIT.UID, Uid.next())
        .set(TXN_SPLIT.TXN_ID, txn)
        .set(TXN_SPLIT.LINE_NO, 0L)
        .set(TXN_SPLIT.AMOUNT_CENTS, amount)
        .set(TXN_SPLIT.CATEGORY_ID, categoryId)
        .execute();
    return txn;
  }

  /** An account made in the app. */
  private long appAccount(String name, String kind) {
    return bk.dsl()
        .insertInto(ACCOUNT)
        .set(ACCOUNT.UID, Uid.next())
        .set(ACCOUNT.NAME, name)
        .set(ACCOUNT.KIND, kind)
        .set(ACCOUNT.CURRENCY_CODE, "AUD")
        .set(ACCOUNT.OPENED_ON, "2024-01-01")
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
        .returning(ACCOUNT.ID)
        .fetchOne(ACCOUNT.ID);
  }

  private long appPayee(String name) {
    return bk.dsl()
        .insertInto(PAYEE)
        .set(PAYEE.UID, Uid.next())
        .set(PAYEE.NAME, name)
        .returning(PAYEE.ID)
        .fetchOne(PAYEE.ID);
  }

  private long appValue(Long parentId, String name) {
    return bk.dsl()
        .insertInto(CLASSIFICATION_VALUE)
        .set(CLASSIFICATION_VALUE.UID, Uid.next())
        .set(CLASSIFICATION_VALUE.CLASSIFICATION_ID, id(CLASSIFICATION, 1701))
        .set(CLASSIFICATION_VALUE.PARENT_ID, parentId)
        .set(CLASSIFICATION_VALUE.NAME, name)
        .returning(CLASSIFICATION_VALUE.ID)
        .fetchOne(CLASSIFICATION_VALUE.ID);
  }

  private void tag(long txnId, long valueId) {
    bk.dsl()
        .insertInto(TXN_CLASSIFICATION)
        .set(TXN_CLASSIFICATION.TXN_ID, txnId)
        .set(TXN_CLASSIFICATION.CLASSIFICATION_ID, id(CLASSIFICATION, 1701))
        .set(TXN_CLASSIFICATION.VALUE_ID, valueId)
        .execute();
  }

  /** An expense category made in the app, under the category with this id, or at the top. */
  private long appCategory(Long parentId, String name) {
    long depth =
        parentId == null
            ? 0
            : 1
                + bk.dsl()
                    .selectFrom(CATEGORY)
                    .where(CATEGORY.ID.eq(parentId))
                    .fetchOne()
                    .getDepth();
    return bk.dsl()
        .insertInto(CATEGORY)
        .set(CATEGORY.UID, Uid.next())
        .set(CATEGORY.PARENT_ID, parentId)
        .set(CATEGORY.DEPTH, depth)
        .set(CATEGORY.KIND, "expense")
        .set(CATEGORY.NAME, name)
        .returning(CATEGORY.ID)
        .fetchOne(CATEGORY.ID);
  }

  /** A monthly bill made in the app, a transfer when {@code toAccount} is given. */
  private long appBill(long accountId, Long toAccount) {
    long bill =
        bk.dsl()
            .insertInto(SCHEDULE)
            .set(SCHEDULE.UID, Uid.next())
            .set(SCHEDULE.ACCOUNT_ID, accountId)
            .set(SCHEDULE.AMOUNT_CENTS, -700L)
            .set(SCHEDULE.AMOUNT_METHOD, "fixed")
            .set(SCHEDULE.FREQUENCY, "monthly")
            .set(SCHEDULE.INTERVAL_COUNT, 1L)
            .set(SCHEDULE.START_ON, "2024-05-01")
            .set(SCHEDULE.NEXT_DUE_ON, "2024-05-01")
            .set(SCHEDULE.MONTH_DAY, 1L)
            .returning(SCHEDULE.ID)
            .fetchOne(SCHEDULE.ID);
    bk.dsl()
        .insertInto(SCHEDULE_SPLIT)
        .set(SCHEDULE_SPLIT.UID, Uid.next())
        .set(SCHEDULE_SPLIT.SCHEDULE_ID, bill)
        .set(SCHEDULE_SPLIT.LINE_NO, 0L)
        .set(SCHEDULE_SPLIT.AMOUNT_CENTS, -700L)
        .set(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID, toAccount)
        .execute();
    return bill;
  }

  private long lineId(long txnId, long lineNo) {
    return bk.dsl()
        .select(TXN_SPLIT.ID)
        .from(TXN_SPLIT)
        .where(TXN_SPLIT.TXN_ID.eq(txnId).and(TXN_SPLIT.LINE_NO.eq(lineNo)))
        .fetchSingle(TXN_SPLIT.ID);
  }

  /** Links two lines as the sides of a transfer. */
  private void link(long lineA, long lineB) {
    bk.dsl()
        .update(TXN_SPLIT)
        .set(TXN_SPLIT.TRANSFER_SPLIT_ID, lineB)
        .where(TXN_SPLIT.ID.eq(lineA))
        .execute();
    bk.dsl()
        .update(TXN_SPLIT)
        .set(TXN_SPLIT.TRANSFER_SPLIT_ID, lineA)
        .where(TXN_SPLIT.ID.eq(lineB))
        .execute();
  }

  private int count(Table<?> t, long rowId) {
    return bk.dsl().fetchCount(t, t.field("id", Long.class).eq(rowId));
  }

  private ImportException assertStops(ImportException.Reason reason, StagingFixture fx) {
    return assertStops(reason, fx, false);
  }

  /**
   * @param ownFileConfirmed whether the user confirms the staging comes from the book's own Money
   *     file
   */
  private ImportException assertStops(
      ImportException.Reason reason, StagingFixture fx, boolean ownFileConfirmed) {
    Map<String, List<Map<String, Object>>> before = snapshot();
    long runs = bk.dsl().fetchCount(IMPORT_RUN);
    Path staging = fx.path();
    ImportException e =
        assertThrows(
            ImportException.class, () -> MnyImport.run(bk.book, staging, ownFileConfirmed, bk.log));
    assertEquals(reason, e.reason());
    assertEquals(before, snapshot(), "the book is unchanged");
    assertEquals(runs, bk.dsl().fetchCount(IMPORT_RUN), "no run is recorded");
    assertTrue(bk.logged().contains("import_reason=" + reason.name()));
    return e;
  }

  private long countsJson(long runId, String path) {
    Object v =
        bk.dsl()
            .fetchValue(
                "select json_extract(counts_json, ?) from import_run where id = ?", path, runId);
    return ((Number) v).longValue();
  }

  // ---- no changes ----

  @Test
  void theSameFileAgainChangesNothing() {
    ImportResult first = run(money());
    assertFalse(first.reimport());
    Map<String, List<Map<String, Object>>> before = snapshot();

    ImportResult again = run(money());

    assertTrue(again.reimport());
    for (SyncAction a : SyncAction.values()) {
      assertEquals(0L, again.synced(a), a + " over every table");
    }
    assertEquals(before, snapshot(), "not one row written, not even its updated time");
    assertEquals(2, bk.dsl().fetchCount(IMPORT_RUN, IMPORT_RUN.STATUS.eq("done")));
    assertEquals(0L, countsJson(again.importRunId(), "$.tables.txn.inserted"));
    assertEquals(0L, countsJson(again.importRunId(), "$.replaced_app_edits"));
    assertEquals(
        first.count(ImportCount.TXN),
        countsJson(again.importRunId(), "$.money.txn"),
        "what Money holds is recorded too");
    assertTrue(bk.logged().contains("event=import.done"));
  }

  @Test
  void everyTableTheImportWritesIsSynced() {
    run(money());
    ImportResult again = run(money());
    for (Table<?> t : TABLES) {
      if (t != BOOK) {
        assertTrue(again.synced().containsKey(t.getName()), t.getName());
        assertTrue(bk.dsl().fetchCount(t) > 0, "the fixture fills " + t.getName());
      }
    }
  }

  // ---- added, changed and deleted in Money ----

  @Test
  void rowsAddedChangedAndDeletedInMoneyAreApplied() {
    run(money());
    String bankUid = uid(ACCOUNT, 101);
    String changedUid = uid(TXN, 1001);
    long changedSplit =
        bk.dsl()
            .select(TXN_SPLIT.ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1001)))
            .fetchOne(TXN_SPLIT.ID);

    ImportResult r =
        run(
            money()
                // Added: a transaction and a category.
                .category(304, null, "CANARY_FUEL", "expense")
                .txn(1010, 101, "2024-03-01", -700)
                .split(1010, 0, 304L, -700, null)
                // Changed: an amount, a line and a payee's name.
                .set("txn", 1001, "amount_cents", -3000L)
                .exec("update txn_split set amount_cents = -3000 where txn_id = 1001")
                .set("payee", 203, "name", "CANARY_OTHER_RENAMED")
                // Deleted: a split transaction with its classified line.
                .exec("delete from txn_split_classification where txn_id = 1002")
                .exec("delete from txn_split where txn_id = 1002")
                .exec("delete from txn where id = 1002"));

    assertEquals(1L, r.synced("txn", SyncAction.INSERTED));
    assertEquals(1L, r.synced("txn", SyncAction.UPDATED));
    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(1L, r.synced("txn_split", SyncAction.INSERTED));
    assertEquals(1L, r.synced("txn_split", SyncAction.UPDATED));
    assertEquals(2L, r.synced("txn_split", SyncAction.DELETED));
    assertEquals(1L, r.synced("split_classification", SyncAction.DELETED));
    assertEquals(1L, r.synced("category", SyncAction.INSERTED));
    assertEquals(1L, r.synced("payee", SyncAction.UPDATED));
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS), "the app edited nothing");
    assertEquals(0L, r.synced("account", SyncAction.UPDATED));

    assertEquals(bankUid, uid(ACCOUNT, 101), "matched rows keep their identity");
    assertEquals(changedUid, uid(TXN, 1001));
    assertEquals(
        changedSplit,
        bk.dsl()
            .select(TXN_SPLIT.ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1001)))
            .fetchOne(TXN_SPLIT.ID),
        "a changed line is updated in place");
    assertEquals(
        -3000L, bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchOne().getAmountCents());
    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.MNY_ID.eq(1002L)));
    assertEquals(
        "CANARY_OTHER_RENAMED",
        bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(203L)).fetchOne().getName());
    // 100,000.00 - 30.00 - 50.00 (transfer) - 1.00 - 50.00 (buy) - 7.00
    assertEquals(10_000_000L - 3000 - 5000 - 100 - 5000 - 700, balance(101));
    assertEquals(3L, r.synced(SyncAction.INSERTED), "a transaction, its line and a category");
  }

  @Test
  void accountsThatSwapNamesInMoneyAreApplied() {
    run(money());
    ImportResult r =
        run(
            money()
                .set("account", 101, "name", "CANARY_SWAP")
                .set("account", 104, "name", "CANARY_BANK")
                .set("account", 101, "name", "CANARY_SAVINGS"));
    assertEquals(2L, r.synced("account", SyncAction.UPDATED));
    assertEquals(
        "CANARY_SAVINGS",
        bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(101L)).fetchOne().getName());
    assertEquals(
        "CANARY_BANK",
        bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(104L)).fetchOne().getName());
  }

  @Test
  void aTransferMovedToAnotherTransactionIsRelinked() {
    run(money());
    ImportResult r =
        run(
            money()
                // 1003 now pairs with a new 1011; 1004 stays as a deposit of its own.
                .set("txn", 1004, "transfer_txn_id", null)
                .split(1004, 0, 301L, 5000, null)
                .txn(1011, 104, "2024-02-02", 5000)
                .exec("update txn set transfer_txn_id = 1011 where id = 1003")
                .exec("update txn set transfer_txn_id = 1003 where id = 1011"));
    assertEquals(1L, r.synced("txn", SyncAction.INSERTED));
    long a = id(TXN, 1003);
    long b = id(TXN, 1011);
    Long linked =
        bk.dsl()
            .select(TXN_SPLIT.TRANSFER_SPLIT_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(a))
            .fetchOne(TXN_SPLIT.TRANSFER_SPLIT_ID);
    assertEquals(
        b,
        bk.dsl()
            .select(TXN_SPLIT.TXN_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.ID.eq(linked))
            .fetchOne(TXN_SPLIT.TXN_ID));
    assertNull(
        bk.dsl()
            .select(TXN_SPLIT.TRANSFER_SPLIT_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1004)))
            .fetchOne(TXN_SPLIT.TRANSFER_SPLIT_ID));
  }

  @Test
  void moreDaysEarlyThanTheAppAllowsAreReducedAndCounted() {
    ImportResult r =
        run(
            money()
                .set("schedule", 901, "auto_enter", 1L)
                .set("schedule", 901, "auto_enter_days", 32L));
    assertEquals(1L, r.count(ImportCount.SCHEDULE_DAYS_EARLY_REDUCED));
    assertEquals(31L, bk.dsl().selectFrom(SCHEDULE).fetchSingle().getAutoEnterDays());
  }

  @Test
  void theDaysABillIsEnteredEarlyFollowMoney() {
    run(money());
    ImportResult r =
        run(
            money()
                .set("schedule", 901, "auto_enter", 1L)
                .set("schedule", 901, "auto_enter_days", 3L));
    assertEquals(1L, r.synced("schedule", SyncAction.UPDATED));
    assertEquals(3L, bk.dsl().selectFrom(SCHEDULE).fetchSingle().getAutoEnterDays());
  }

  @Test
  void investmentsSchedulesAndBudgetsFollowMoney() {
    run(money());
    ImportResult r =
        run(
            money()
                .exec("update security_price set price_micros = 6000000")
                .price(501, "2024-04-01", 7_000_000)
                .set("schedule", 901, "amount_cents", -25_000L)
                .exec("update schedule_split set amount_cents = -25000 where schedule_id = 901")
                .set("budget_item", 1821, "name", "CANARY_RENAMED_LINE")
                .exec("update budget_item_month set amount_cents = -7200")
                .set("budget_item", 1822, "monthly_cents", -1_200L)
                .exec("update loan set payment_cents = 25000 where account_id = 103")
                .set("savings_goal", 1831, "target_on", "2026-06-30"));
    assertEquals(1L, r.synced("security_price", SyncAction.UPDATED));
    assertEquals(1L, r.synced("security_price", SyncAction.INSERTED));
    assertEquals(1L, r.synced("schedule", SyncAction.UPDATED));
    assertEquals(1L, r.synced("schedule_split", SyncAction.UPDATED));
    assertEquals(1L, r.synced("budget_line", SyncAction.UPDATED));
    assertEquals(2L, r.synced("budget_line_month", SyncAction.UPDATED));
    assertEquals(1L, r.synced("loan", SyncAction.UPDATED));
    assertEquals(1L, r.synced("savings_goal", SyncAction.UPDATED));
    assertEquals(25_000L, bk.dsl().selectFrom(LOAN).fetchSingle().getPaymentCents());
  }

  // ---- edited in the app ----

  @Test
  void newAccountsTakeTheBooksKindDefaultsAfterGroupsAreRenamedOrDeleted() {
    run(money());
    long bankGroup = bk.groups.get("bank");
    long cardGroup = bk.groups.get("credit_card");
    // Edits made in the app after the book was made (issue #55).
    bk.dsl()
        .update(ACCOUNT_GROUP)
        .set(ACCOUNT_GROUP.NAME, "CANARY_RENAMED_GROUP")
        .where(ACCOUNT_GROUP.ID.eq(bankGroup))
        .execute();
    bk.dsl().deleteFrom(ACCOUNT_GROUP).where(ACCOUNT_GROUP.ID.eq(cardGroup)).execute();

    ImportResult r =
        run(
            money()
                .account(106, "CANARY_NEW_CASH", "cash", "2024-01-01", 0)
                .account(107, "CANARY_NEW_CARD", "credit_card", "2024-01-01", 0));

    assertTrue(r.reimport());
    assertEquals(2L, r.synced("account", SyncAction.INSERTED));
    assertEquals(1L, r.count(ImportCount.ACCOUNT_WITHOUT_GROUP), "the card's kind has no default");
    assertEquals(bankGroup, groupOf(106), "a rename keeps the default");
    assertNull(groupOf(107), "a deleted group's kind has no default");
  }

  private Long groupOf(long mnyId) {
    return bk.dsl()
        .select(ACCOUNT.ACCOUNT_GROUP_ID)
        .from(ACCOUNT)
        .where(ACCOUNT.MNY_ID.eq(mnyId))
        .fetchOne(ACCOUNT.ACCOUNT_GROUP_ID);
  }

  @Test
  void anAppEditSinceTheLastImportIsReplacedAndCounted() {
    run(money());
    long after = lastFinish() + 1_000;
    // Edits made in the app after the import (updated_at_ms set explicitly: same-millisecond
    // timing would make the test flaky).
    bk.dsl()
        .update(TXN)
        .set(TXN.MEMO, "CANARY_APP_MEMO")
        .set(TXN.UPDATED_AT_MS, after)
        .where(TXN.MNY_ID.eq(1001L))
        .execute();
    // A classification the app added to an imported transaction.
    bk.dsl()
        .insertInto(TXN_CLASSIFICATION)
        .set(TXN_CLASSIFICATION.TXN_ID, id(TXN, 1006))
        .set(TXN_CLASSIFICATION.CLASSIFICATION_ID, id(CLASSIFICATION, 1701))
        .set(TXN_CLASSIFICATION.VALUE_ID, id(CLASSIFICATION_VALUE, 601))
        .set(TXN_CLASSIFICATION.UPDATED_AT_MS, after)
        .execute();
    // Columns Money does not hold are the app's: kept, and not an edit to replace.
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.NOTES, "CANARY_APP_NOTE")
        .set(PAYEE.UPDATED_AT_MS, after)
        .where(PAYEE.MNY_ID.eq(201L))
        .execute();
    long cash = bk.groups.get("cash");
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.ACCOUNT_GROUP_ID, cash)
        .set(ACCOUNT.UPDATED_AT_MS, after)
        .where(ACCOUNT.MNY_ID.eq(101L))
        .execute();

    ImportResult r = run(money());

    assertEquals(1L, r.synced("txn", SyncAction.UPDATED));
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS));
    assertEquals(1L, r.synced("txn_classification", SyncAction.DELETED));
    assertEquals(1L, r.synced("txn_classification", SyncAction.REPLACED_APP_EDITS));
    assertEquals(2L, r.synced(SyncAction.REPLACED_APP_EDITS));
    assertEquals(2L, countsJson(r.importRunId(), "$.replaced_app_edits"));
    assertNull(bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchOne().getMemo());
    assertEquals(
        "CANARY_APP_NOTE",
        bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(201L)).fetchOne().getNotes());
    assertEquals(
        cash,
        bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(101L)).fetchOne().getAccountGroupId());
    assertEquals(0L, r.synced("payee", SyncAction.UPDATED));
    assertEquals(0L, r.synced("account", SyncAction.UPDATED));
    assertTrue(bk.logged().contains("event=import.synced"));
    assertTrue(bk.logged().contains("sync_action=REPLACED_APP_EDITS"));
  }

  /**
   * Books imported before issue 722 hold Money's marker and padding in a transaction's number. A
   * re-import puts them right: Money's change, not one of the user's.
   */
  @Test
  void aNumberImportedWithMoneysMarkerIsPutRight() {
    run(
        money()
            .set("txn", 1001, "number", "0          12")
            .set("txn", 1006, "number", "0      123456"));
    // The user had put one right already: it is as Money's, so nothing is replaced.
    bk.dsl()
        .update(TXN)
        .set(TXN.NUMBER, "123456")
        .set(TXN.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(TXN.MNY_ID.eq(1006L))
        .execute();

    ImportResult r =
        run(money().set("txn", 1001, "number", "12").set("txn", 1006, "number", "123456"));

    assertEquals("12", numberOf(1001));
    assertEquals("123456", numberOf(1006));
    assertEquals(1L, r.synced("txn", SyncAction.UPDATED));
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS), "not the user's changes");
  }

  private String numberOf(long mnyId) {
    return bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(mnyId)).fetchSingle().getNumber();
  }

  @Test
  void aChangeInMoneyToARowTheAppDidNotEditIsNotCountedAsReplaced() {
    run(money());
    // Edited before the first import finished: not since the last import.
    bk.dsl()
        .update(TXN)
        .set(TXN.UPDATED_AT_MS, lastFinish() - 1)
        .where(TXN.MNY_ID.eq(1001L))
        .execute();
    ImportResult r = run(money().set("txn", 1001, "memo", "CANARY_NEW_MEMO"));
    assertEquals(1L, r.synced("txn", SyncAction.UPDATED));
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS));
  }

  // ---- investment cash accounts (issue #455) ----

  private long forecastFlag(long mnyId) {
    return bk.dsl()
        .select(ACCOUNT.INCLUDE_IN_FORECAST)
        .from(ACCOUNT)
        .where(ACCOUNT.MNY_ID.eq(mnyId))
        .fetchSingle(ACCOUNT.INCLUDE_IN_FORECAST);
  }

  private void setForecastFlag(long mnyId, long flag) {
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.INCLUDE_IN_FORECAST, flag)
        .where(ACCOUNT.MNY_ID.eq(mnyId))
        .execute();
  }

  @Test
  void aLinkedCashAccountTurnedBackOnStaysOnAfterAReimport() {
    run(money());
    assertEquals(0L, forecastFlag(101), "linked from the investment account");
    setForecastFlag(101, 1);

    run(money().set("account", 101, "name", "CANARY_BANK_RENAMED"));

    assertEquals(1L, forecastFlag(101));
  }

  @Test
  void aLinkedCashAccountLeftOutStaysOutAfterAReimport() {
    run(money());

    ImportResult r = run(money().set("account", 101, "name", "CANARY_BANK_RENAMED"));

    assertEquals(1L, r.synced("account", SyncAction.UPDATED));
    assertEquals(0L, forecastFlag(101));
  }

  @Test
  void anUnlinkedAccountTurnedOffStaysOffAfterAReimport() {
    run(money());
    setForecastFlag(105, 0);

    run(money().set("account", 105, "name", "CANARY_SPARE_RENAMED"));

    assertEquals(0L, forecastFlag(105));
  }

  @Test
  void aLinkedCashAccountMoneyAddsIsLeftOutOfTheForecast() {
    run(money());

    run(
        money()
            .account(106, "CANARY_NEW_CASH", "cash", "2024-12-31", 0)
            .account(107, "CANARY_NEW_INVEST", "investment", "2024-12-31", 0)
            .set("account", 106, "related_account_id", 107L));

    assertEquals(0L, forecastFlag(106));
  }

  @Test
  void aLinkMoneyMakesLaterDoesNotChangeTheSettingOfAnExistingAccount() {
    run(money());

    run(
        money()
            .account(106, "CANARY_NEW_INVEST", "investment", "2024-12-31", 0)
            .set("account", 106, "related_account_id", 105L));

    assertEquals(1L, forecastFlag(105));
  }

  @Test
  void theMigrationsStampOnALinkedAccountIsNotCountedAsAReplacedAppEdit() {
    run(money());
    // As an account stood before the migration: not edited since the import.
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
        .set(ACCOUNT.UPDATED_AT_MS, lastFinish() - 1_000)
        .where(ACCOUNT.MNY_ID.eq(101L))
        .execute();
    // What the migration does to it.
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 0L)
        .set(ACCOUNT.UPDATED_AT_MS, ACCOUNT.UPDATED_AT_MS.plus(1L))
        .where(ACCOUNT.MNY_ID.eq(101L))
        .execute();

    ImportResult r = run(money().set("account", 101, "name", "CANARY_BANK_RENAMED"));

    assertEquals(1L, r.synced("account", SyncAction.UPDATED));
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, forecastFlag(101));
  }

  // ---- a security's kind (issue #557) ----

  private String kind(long mnyId) {
    return bk.dsl()
        .select(SECURITY.KIND)
        .from(SECURITY)
        .where(SECURITY.MNY_ID.eq(mnyId))
        .fetchOne(SECURITY.KIND);
  }

  @Test
  void aSecurityImportedAsOtherGetsTheKindMoneyHoldsAndKeepsItsId() {
    // As a book imported before the type codes were mapped: every security is 'other'.
    run(money());
    assertEquals("other", kind(501));
    long before = id(SECURITY, 501);

    ImportResult r = run(money().set("security", 501, "kind", "share"));

    assertEquals("share", kind(501));
    assertEquals(before, id(SECURITY, 501));
    assertEquals(1L, r.synced("security", SyncAction.UPDATED));
    assertEquals(0L, r.synced("security", SyncAction.REPLACED_APP_EDITS));

    ImportResult again = run(money().set("security", 501, "kind", "share"));
    assertEquals(0L, again.synced(SyncAction.UPDATED));
  }

  @Test
  void aKindSetInTheAppGoesBackToMoneys() {
    run(money().set("security", 501, "kind", "share"));
    bk.dsl()
        .update(SECURITY)
        .set(SECURITY.KIND, "etf")
        .set(SECURITY.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(SECURITY.MNY_ID.eq(501L))
        .execute();

    ImportResult r = run(money().set("security", 501, "kind", "share"));

    assertEquals("share", kind(501));
    assertEquals(1L, r.synced("security", SyncAction.UPDATED));
    assertEquals(1L, r.synced("security", SyncAction.REPLACED_APP_EDITS));
  }

  // ---- a security's currency (issue #341) ----

  /** {@link #money()} with a second security that Money has no price or activity for. */
  private StagingFixture moneyWithUnusedSecurity() {
    return money().security(502, "CANARY_UNUSED_SECURITY");
  }

  /** Sets an imported security's currency in the app, as an edit since the last import. */
  private void appCurrency(long mnyId, String code) {
    assertEquals(
        1,
        bk.dsl()
            .update(SECURITY)
            .set(SECURITY.CURRENCY_CODE, code)
            .set(SECURITY.UPDATED_AT_MS, lastFinish() + 1_000)
            .where(SECURITY.MNY_ID.eq(mnyId))
            .execute());
  }

  private void manualPrice(long securityId, String asOf, long priceE10) {
    bk.dsl()
        .insertInto(SECURITY_PRICE)
        .set(SECURITY_PRICE.SECURITY_ID, securityId)
        .set(SECURITY_PRICE.AS_OF, asOf)
        .set(SECURITY_PRICE.PRICE_E10, priceE10)
        .set(SECURITY_PRICE.SOURCE, "manual")
        .execute();
  }

  private String currency(long mnyId) {
    return bk.dsl()
        .select(SECURITY.CURRENCY_CODE)
        .from(SECURITY)
        .where(SECURITY.MNY_ID.eq(mnyId))
        .fetchOne(SECURITY.CURRENCY_CODE);
  }

  private List<String> priceDays(long securityId) {
    return bk.dsl()
        .select(SECURITY_PRICE.AS_OF)
        .from(SECURITY_PRICE)
        .where(SECURITY_PRICE.SECURITY_ID.eq(securityId))
        .orderBy(SECURITY_PRICE.AS_OF)
        .fetch(SECURITY_PRICE.AS_OF);
  }

  @Test
  void aCurrencyChangedInTheAppGoesBackToMoneysAndThePricesTypedInItGo() {
    run(moneyWithUnusedSecurity());
    long changed = id(SECURITY, 502);
    appCurrency(502, "USD");
    manualPrice(changed, "2024-04-01", 1_000_000_000_000L);
    manualPrice(changed, "2024-04-02", 1_010_000_000_000L);
    // On a security made in the app, so it stays.
    long own =
        bk.dsl()
            .insertInto(SECURITY)
            .set(SECURITY.UID, Uid.next())
            .set(SECURITY.NAME, "CANARY_APP_SECURITY")
            .set(SECURITY.KIND, "share")
            .set(SECURITY.CURRENCY_CODE, "USD")
            .returning(SECURITY.ID)
            .fetchOne(SECURITY.ID);
    manualPrice(own, "2024-04-01", 20_000_000_000L);

    ImportResult r = runConfirming(2, moneyWithUnusedSecurity());

    assertEquals("AUD", currency(502));
    assertEquals(List.of(), priceDays(changed), "no price is left to be read in Money's currency");
    assertEquals(1L, r.synced("security", SyncAction.UPDATED));
    assertEquals(1L, r.synced("security", SyncAction.REPLACED_APP_EDITS));
    assertEquals(2L, r.synced("security_price", SyncAction.APP_REMOVED));
    assertEquals(0L, r.synced("security_price", SyncAction.DELETED));
    assertEquals(0L, r.synced("security_price", SyncAction.REPLACED_APP_EDITS));
    assertEquals(2L, countsJson(r.importRunId(), "$.tables.security_price.app_removed"));
    assertEquals(1L, countsJson(r.importRunId(), "$.replaced_app_edits"));
    assertEquals(List.of("2024-04-01"), priceDays(own));

    ImportResult again = run(moneyWithUnusedSecurity());
    assertEquals(0L, again.synced(SyncAction.UPDATED));
    assertEquals(0L, again.synced(SyncAction.DELETED));
    assertEquals(0L, again.synced(SyncAction.REPLACED_APP_EDITS));
  }

  @Test
  void aPriceMoneyAddsReplacesTheOnesTypedInAnotherCurrency() {
    run(moneyWithUnusedSecurity());
    long security = id(SECURITY, 502);
    appCurrency(502, "USD");
    manualPrice(security, "2024-04-01", 1_000_000_000_000L);
    manualPrice(security, "2024-04-02", 1_010_000_000_000L);

    // Money now has a price on one of the days.
    ImportResult r =
        runConfirming(1, moneyWithUnusedSecurity().price(502, "2024-04-01", 7_000_000));

    assertEquals("AUD", currency(502));
    var price =
        bk.dsl()
            .selectFrom(SECURITY_PRICE)
            .where(SECURITY_PRICE.SECURITY_ID.eq(security))
            .fetchSingle();
    assertEquals("2024-04-01", price.getAsOf());
    assertEquals(70_000_000_000L, price.getPriceE10());
    assertEquals("import", price.getSource());
    assertEquals(1L, r.synced("security_price", SyncAction.INSERTED));
    assertEquals(1L, r.synced("security_price", SyncAction.APP_REMOVED));
    assertEquals(1L, r.synced("security_price", SyncAction.REPLACED_APP_EDITS));
  }

  /** Enters a price as the app does: over the one already on that day, if any. */
  private void price(long securityId, String asOf, long priceE10, String source) {
    bk.dsl()
        .insertInto(SECURITY_PRICE)
        .set(SECURITY_PRICE.SECURITY_ID, securityId)
        .set(SECURITY_PRICE.AS_OF, asOf)
        .set(SECURITY_PRICE.PRICE_E10, priceE10)
        .set(SECURITY_PRICE.SOURCE, source)
        .onConflict(SECURITY_PRICE.SECURITY_ID, SECURITY_PRICE.AS_OF)
        .doUpdate()
        .set(SECURITY_PRICE.PRICE_E10, priceE10)
        .set(SECURITY_PRICE.SOURCE, source)
        .execute();
  }

  /** Every price of a security, as "day price source". */
  private List<String> prices(long securityId) {
    return bk.dsl()
        .selectFrom(SECURITY_PRICE)
        .where(SECURITY_PRICE.SECURITY_ID.eq(securityId))
        .orderBy(SECURITY_PRICE.AS_OF)
        .fetch(p -> p.getAsOf() + " " + p.getPriceE10() + " " + p.getSource());
  }

  @Test
  void pricesTypedOrDownloadedForMoneysSecuritiesGoOnceConfirmed() {
    run(money());
    long security = id(SECURITY, 501);
    List<String> moneys = prices(security);
    price(security, "2024-02-15", 40_000_000_000L, "manual");
    price(security, "2024-04-01", 90_000_000_000L, "manual");
    price(security, "2024-04-02", 91_000_000_000L, "download");

    AppRemoval asked = refusedRemoval(money());
    assertEquals(Map.of("security_price", 3L), asked.rows());
    assertEquals(4, prices(security).size(), "nothing goes before it is confirmed");

    ImportResult r = runConfirming(3, money());

    assertEquals(moneys, prices(security));
    assertEquals(3L, r.synced("security_price", SyncAction.APP_REMOVED));
    assertEquals(3L, countsJson(r.importRunId(), "$.tables.security_price.app_removed"));
    assertEquals(0L, r.synced(SyncAction.DELETED));
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, run(money()).synced(SyncAction.APP_REMOVED), "nothing is left to confirm");
  }

  @Test
  void aPriceTypedOverMoneysGoesBackToMoneysWithNothingToConfirm() {
    run(money());
    long security = id(SECURITY, 501);
    List<String> moneys = prices(security);
    price(security, "2024-03-01", 90_000_000_000L, "manual");

    ImportResult r = run(money());

    assertEquals(moneys, prices(security));
    assertEquals(1L, r.synced("security_price", SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, r.synced("security_price", SyncAction.APP_REMOVED));
  }

  @Test
  void pricesTypedForASecurityGoneFromMoneyAreCountedAndGoWithIt() {
    run(moneyWithUnusedSecurity());
    price(id(SECURITY, 502), "2024-04-01", 10_000_000_000L, "manual");

    ImportResult r = runConfirming(1, money());

    assertEquals(1L, r.synced("security_price", SyncAction.APP_REMOVED));
    assertEquals(1L, r.synced("security", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(SECURITY, SECURITY.MNY_ID.eq(502L)));
  }

  /** The unused security with one price, which Money takes from its latest transaction. */
  private StagingFixture moneyWithTransactionPrice(String asOf, long priceMicros) {
    return moneyWithUnusedSecurity()
        .price(502, asOf, priceMicros)
        .exec("update security_price set source = 'transaction' where security_id = 502");
  }

  @Test
  void aPriceTypedOverOneFromMoneysTransactionGoesBackToMoneys() {
    run(moneyWithTransactionPrice("2024-03-01", 7_000_000));
    long security = id(SECURITY, 502);
    price(security, "2024-03-01", 90_000_000_000L, "manual");

    ImportResult r = run(moneyWithTransactionPrice("2024-03-01", 7_000_000));

    assertEquals(List.of("2024-03-01 70000000000 transaction"), prices(security));
    assertEquals(1L, r.synced("security_price", SyncAction.REPLACED_APP_EDITS));
  }

  @Test
  void aPriceFromMoneysTransactionFollowsMoney() {
    run(money());
    ImportResult r = run(moneyWithTransactionPrice("2024-03-01", 7_000_000));
    long security = id(SECURITY, 502);
    assertEquals(List.of("2024-03-01 70000000000 transaction"), prices(security));
    assertEquals(1L, r.synced("security_price", SyncAction.INSERTED));

    // A later transaction in Money.
    r = run(moneyWithTransactionPrice("2024-04-01", 8_000_000));
    assertEquals(List.of("2024-04-01 80000000000 transaction"), prices(security));
    assertEquals(1L, r.synced("security_price", SyncAction.INSERTED));
    assertEquals(1L, r.synced("security_price", SyncAction.DELETED));

    // Money has a price list for it now.
    r = run(moneyWithUnusedSecurity().price(502, "2024-05-01", 9_000_000));
    assertEquals(List.of("2024-05-01 90000000000 import"), prices(security));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED));
  }

  @Test
  void aFailedReimportKeepsThePricesAndTheCurrency() {
    run(moneyWithUnusedSecurity());
    appCurrency(502, "USD");
    manualPrice(id(SECURITY, 502), "2024-04-01", 1_000_000_000_000L);
    useInAppAccount(105);

    // Money drops an account the app still uses, found only after the prices have gone.
    assertStops(
        ImportException.Reason.DELETED_ROW_IN_USE,
        moneyWithUnusedSecurity().exec("delete from account where id = 105"));
    assertEquals("USD", currency(502));
  }

  // ---- rows made in the app (issue #394) ----

  /** Makes an account from Money the cash account of an investment account made in the app. */
  private void useInAppAccount(long mnyId) {
    long account = appAccount("CANARY_APP_INVEST", "investment");
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.RELATED_ACCOUNT_ID, id(ACCOUNT, mnyId))
        .where(ACCOUNT.ID.eq(account))
        .execute();
  }

  @Test
  void entriesMadeInTheAppInMoneysAccountsGoOnceConfirmed() {
    run(money());
    long bank = balance(101);
    long payee = appPayee("CANARY_APP_PAYEE");
    long txn = appTxn(id(ACCOUNT, 101), payee, id(CATEGORY, 301), -400);
    long valuation = appTxn(id(ACCOUNT, 102), null, null, 0);
    bk.dsl().deleteFrom(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(valuation)).execute();
    bk.dsl().update(TXN).set(TXN.KIND, "valuation").where(TXN.ID.eq(valuation)).execute();
    long bill = appBill(id(ACCOUNT, 101), null);
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long billInto = appBill(own, id(ACCOUNT, 104));

    AppRemoval asked = refusedRemoval(money());

    assertEquals(Map.of("txn", 2L, "schedule", 2L, "payee", 1L), asked.rows());
    assertEquals(5L, asked.total());
    assertEquals(List.of("CANARY_APP_ACCOUNT"), asked.appAccounts());
    assertFalse(asked.toString().contains("CANARY"));

    ImportResult r = runConfirming(5, money());

    assertEquals(0, count(TXN, txn) + count(TXN, valuation));
    assertEquals(0, count(SCHEDULE, bill) + count(SCHEDULE, billInto));
    assertEquals(0, count(PAYEE, payee));
    assertEquals(1, count(ACCOUNT, own));
    assertEquals(bank, balance(101));
    assertEquals(2L, r.synced("txn", SyncAction.APP_REMOVED));
    assertEquals(2L, r.synced("schedule", SyncAction.APP_REMOVED));
    assertEquals(1L, r.synced("payee", SyncAction.APP_REMOVED));
    assertEquals(0L, r.synced(SyncAction.DELETED), "nothing is gone from Money");
    assertEquals(2L, countsJson(r.importRunId(), "$.tables.txn.app_removed"));
    assertEquals(List.of("CANARY_APP_ACCOUNT"), r.appAccounts());
    assertTrue(bk.logged().contains("sync_action=APP_REMOVED"));

    // Nothing is left to confirm.
    assertEquals(0L, run(money()).synced(SyncAction.APP_REMOVED));
  }

  @Test
  void aConfirmationIsOnlyForTheNumberShown() {
    run(money());
    appTxn(id(ACCOUNT, 101), null, null, -400);
    assertEquals(1L, refusedRemoval(money()).total());
    // Entered after the user was told of one.
    appTxn(id(ACCOUNT, 101), null, null, -500);
    Path staging = money().path();
    ImportException e =
        assertThrows(
            ImportException.class,
            () ->
                MnyImport.run(bk.book, staging, new MnyImport.Confirmed(false, false, 1L), bk.log));
    assertEquals(ImportException.Reason.APP_ENTRIES_NOT_CONFIRMED, e.reason());
    assertEquals(2L, e.removal().total());
    assertEquals(2, bk.dsl().fetchCount(TXN, TXN.MEMO.eq("CANARY_APP_TXN")));
  }

  @Test
  void theSameEntryMadeInBothIsInTheBookOnce() {
    run(money());
    long before = balance(101);
    // In the app: a new payee, and a memo of its own.
    long payee = appPayee("CANARY_CORNER STORE");
    long txn = appTxn(id(ACCOUNT, 101), payee, id(CATEGORY, 301), -1_234);

    // In Money: the same purchase, the payee and memo written a little differently.
    ImportResult r =
        runConfirming(
            2,
            money()
                .payee(204, "CANARY_CORNER SHOP", null, false)
                .txn(1010, 101, "2024-03-05", -1_234)
                .set("txn", 1010, "payee_id", 204L)
                .split(1010, 0, 301L, -1_234, "CANARY_MONEY_MEMO"));

    assertEquals(before - 1_234, balance(101));
    assertEquals(1, bk.dsl().fetchCount(TXN, TXN.AMOUNT_CENTS.eq(-1_234L)));
    assertEquals(0, count(TXN, txn));
    assertEquals(0, count(PAYEE, payee));
    assertEquals(1L, r.synced("txn", SyncAction.INSERTED));
  }

  @Test
  void anOpeningBalanceMadeInTheAppInMoneysAccountGoesAndMoneysOwnStays() {
    run(money());
    long bank = balance(101);
    long txn = appTxn(id(ACCOUNT, 105), null, null, 900);
    bk.dsl().update(TXN).set(TXN.KIND, "opening").where(TXN.ID.eq(txn)).execute();
    runConfirming(1, money());
    assertEquals(0L, balance(105));
    assertEquals(bank, balance(101), "Money's opening balance has no Money id either");
  }

  @Test
  void accountsMadeInTheAppAreLeftAloneAndAGonePayeeTheyUseIsHidden() {
    run(money());
    long payee = appPayee("CANARY_APP_PAYEE");
    long category = appCategory(id(CATEGORY, 301), "CANARY_APP_SUBCAT");
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long other = appAccount("CANARY_APP_ACCOUNT_TWO", "bank");
    long onOwnPayee = appTxn(account, payee, category, -300);
    long onMoneysPayee = appTxn(account, id(PAYEE, 203), id(CATEGORY, 301), -400);
    // A transfer and a bill between two such accounts.
    long from = appTxn(account, null, null, -500);
    long to = appTxn(other, null, null, 500);
    link(lineId(from, 0), lineId(to, 0));
    long bill = appBill(account, other);
    List<Record> before = appRows(payee, category, bill, onOwnPayee, onMoneysPayee, from, to);

    // Money drops payee 203 (and its one transaction): the app still uses it, so it is hidden.
    ImportResult r = run(moneyWithoutPayee203());

    assertEquals(1L, r.synced("payee", SyncAction.HIDDEN));
    assertEquals(0L, r.synced("payee", SyncAction.DELETED));
    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED));
    assertEquals(List.of("CANARY_APP_ACCOUNT", "CANARY_APP_ACCOUNT_TWO"), r.appAccounts());
    var hidden = bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(203L)).fetchOne();
    assertEquals(1L, hidden.getIsHidden());
    assertEquals("CANARY_OTHER", hidden.getName(), "a hidden row keeps its name");
    assertEquals(before, appRows(payee, category, bill, onOwnPayee, onMoneysPayee, from, to));

    // Again: the payee stays hidden, as it is, and nothing more is counted.
    ImportResult again = run(moneyWithoutPayee203());
    assertEquals(0L, again.synced(SyncAction.HIDDEN));
    assertEquals(0L, again.synced(SyncAction.DELETED));
    assertEquals(
        hidden,
        bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(203L)).fetchOne(),
        "not written again, not even its updated time");
  }

  private StagingFixture moneyWithoutPayee203() {
    return money()
        .exec("delete from txn_split where txn_id = 1006")
        .exec("delete from txn where id = 1006")
        .exec("delete from payee where id = 203");
  }

  private List<Record> appRows(long payee, long category, long bill, Long... txns) {
    List<Record> rows = new java.util.ArrayList<>();
    rows.add(bk.dsl().selectFrom(PAYEE).where(PAYEE.ID.eq(payee)).fetchSingle());
    rows.add(bk.dsl().selectFrom(CATEGORY).where(CATEGORY.ID.eq(category)).fetchSingle());
    rows.add(bk.dsl().selectFrom(SCHEDULE).where(SCHEDULE.ID.eq(bill)).fetchSingle());
    rows.addAll(bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.isNull()).fetch());
    rows.addAll(bk.dsl().selectFrom(TXN).where(TXN.ID.in(txns)).fetch());
    rows.addAll(bk.dsl().selectFrom(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.in(txns)).fetch());
    return rows;
  }

  @Test
  void aTransferBetweenMoneysAccountAndAnAppAccountGoesWithBothSides() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long inMoneys = appTxn(id(ACCOUNT, 104), null, null, 600);
    long inOwn = appTxn(own, null, null, -600);
    link(lineId(inMoneys, 0), lineId(inOwn, 0));
    // A shopping trip in the app's account, with cash put in savings on another line.
    long savings = appTxn(id(ACCOUNT, 104), null, null, 80);
    long shop = appTxn(own, null, id(CATEGORY, 301), -20);
    bk.dsl()
        .insertInto(TXN_SPLIT)
        .set(TXN_SPLIT.UID, Uid.next())
        .set(TXN_SPLIT.TXN_ID, shop)
        .set(TXN_SPLIT.LINE_NO, 1L)
        .set(TXN_SPLIT.AMOUNT_CENTS, -80L)
        .execute();
    bk.dsl().update(TXN).set(TXN.AMOUNT_CENTS, -100L).where(TXN.ID.eq(shop)).execute();
    link(lineId(shop, 1), lineId(savings, 0));
    long revision = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(shop)).fetchSingle().getRevision();

    ImportResult r = runConfirming(4, money());

    assertEquals(5_000L, balance(104));
    assertEquals(0, count(TXN, inMoneys) + count(TXN, inOwn) + count(TXN, savings));
    var kept = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(shop)).fetchSingle();
    assertEquals(-20L, kept.getAmountCents(), "the line that is not a transfer stays");
    assertTrue(kept.getRevision() > revision, "an editor holding it is stale");
    assertEquals(1, bk.dsl().fetchCount(TXN_SPLIT, TXN_SPLIT.TXN_ID.eq(shop)));
    assertEquals(3L, r.synced("txn", SyncAction.APP_REMOVED));
    assertEquals(1L, r.synced("txn_split", SyncAction.APP_REMOVED));
  }

  @Test
  void everyTransferLineTakenOutOfAnAppTransactionIsCounted() {
    run(money());
    long shop = appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, id(CATEGORY, 301), -20);
    for (long i = 1; i <= 2; i++) {
      long savings = appTxn(id(ACCOUNT, 104), null, null, 40);
      bk.dsl()
          .insertInto(TXN_SPLIT)
          .set(TXN_SPLIT.UID, Uid.next())
          .set(TXN_SPLIT.TXN_ID, shop)
          .set(TXN_SPLIT.LINE_NO, i)
          .set(TXN_SPLIT.AMOUNT_CENTS, -40L)
          .execute();
      link(lineId(shop, i), lineId(savings, 0));
    }
    bk.dsl().update(TXN).set(TXN.AMOUNT_CENTS, -100L).where(TXN.ID.eq(shop)).execute();

    ImportResult r = runConfirming(4, money());

    assertEquals(2L, r.synced("txn_split", SyncAction.APP_REMOVED));
    var kept = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(shop)).fetchSingle();
    assertEquals(-20L, kept.getAmountCents());
  }

  @Test
  void undoingATransferMakesAHeldVersionStaleEvenWhenTheLineIsThenMoneys() {
    // Uncategorised in Money too, so losing the link is all that changes.
    StagingFixture uncategorised =
        money().exec("update txn_split set category_id = null where txn_id = 1006");
    run(uncategorised);
    appTransferFrom1006(id(ACCOUNT, 104), 1);
    long held = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1006L)).fetchSingle().getRevision();

    runConfirming(1, uncategorised);

    var t = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1006L)).fetchSingle();
    assertTrue(t.getRevision() > held);
  }

  @Test
  void payeesAndCategoriesMadeInTheAppGoOnlyWhenNothingUsesThem() {
    run(money());
    long unused = appPayee("CANARY_UNUSED");
    bk.dsl()
        .insertInto(PAYEE_ALIAS)
        .set(PAYEE_ALIAS.UID, Uid.next())
        .set(PAYEE_ALIAS.PAYEE_ID, unused)
        .set(PAYEE_ALIAS.MATCH_TYPE, "exact")
        .set(PAYEE_ALIAS.PATTERN, "CANARY_UNUSED_ALIAS")
        .execute();
    long parent = appCategory(null, "CANARY_UNUSED_PARENT");
    long child = appCategory(parent, "CANARY_UNUSED_CHILD");
    // Kept: the default category of a payee from Money, a setting Money does not hold.
    long used = appCategory(null, "CANARY_DEFAULT");
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, used)
        .where(PAYEE.MNY_ID.eq(201L))
        .execute();
    // Used only by an imported transaction, which goes back to Money's payee.
    long swapped = appPayee("CANARY_SWAPPED");
    bk.dsl().update(TXN).set(TXN.PAYEE_ID, swapped).where(TXN.MNY_ID.eq(1001L)).execute();

    ImportResult r = runConfirming(4, money());

    assertEquals(0, count(PAYEE, unused) + count(PAYEE, swapped));
    assertEquals(0, count(CATEGORY, parent) + count(CATEGORY, child));
    assertEquals(1, count(CATEGORY, used));
    assertEquals(2L, r.synced("payee", SyncAction.APP_REMOVED));
    assertEquals(2L, r.synced("category", SyncAction.APP_REMOVED));
  }

  @Test
  void aCategoryUsedOnlyByAPayeeThatGoesFromMoneyGoesInTheSameReimport() {
    run(money());
    long category = appCategory(null, "CANARY_DEFAULT");
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, category)
        .where(PAYEE.MNY_ID.eq(203L))
        .execute();

    // Its transaction stays, on another payee, so the payee goes only once that is written.
    ImportResult r =
        runConfirming(
            1, money().set("txn", 1006, "payee_id", 201L).exec("delete from payee where id = 203"));

    assertEquals(1L, r.synced("payee", SyncAction.DELETED));
    assertEquals(0, count(CATEGORY, category));
    assertEquals(1L, r.synced("category", SyncAction.APP_REMOVED));
  }

  @Test
  void anAccountMadeInBothUnderOneNameIsMoneys() {
    run(money());
    long account = appAccount("canary_new_account", "cash");
    long group = bk.groups.get("cash");
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.ACCOUNT_GROUP_ID, group)
        .set(ACCOUNT.CURRENCY_CODE, "USD")
        .where(ACCOUNT.ID.eq(account))
        .execute();
    long txn = appTxn(account, null, null, -50);

    ImportResult r =
        runConfirming(
            1,
            money()
                .account(106, "CANARY_NEW_ACCOUNT", "bank", "2024-02-01", 0)
                .txn(1013, 106, "2024-03-05", -50)
                .split(1013, 0, 301L, -50, null));

    assertEquals(account, id(ACCOUNT, 106));
    var a = bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.ID.eq(account)).fetchSingle();
    assertEquals("CANARY_NEW_ACCOUNT", a.getName());
    assertEquals("bank", a.getKind());
    assertEquals("AUD", a.getCurrencyCode());
    assertEquals(group, a.getAccountGroupId(), "a setting Money does not hold stays");
    assertEquals(0, count(TXN, txn));
    assertEquals(-50L, balance(106));
    assertEquals(List.of(), r.appAccounts());
  }

  @Test
  void aCategoryMadeInBothUnderOneNameIsMoneysAndStaysInUse() {
    run(money());
    long top = appCategory(null, "CANARY_NEW_TOP");
    long sub = appCategory(top, "CANARY_NEW_SUB");
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long txn = appTxn(account, null, sub, -50);

    ImportResult r =
        run(
            money()
                .category(308, null, "CANARY_NEW_TOP", "expense")
                .category(309, 308L, "Canary_New_Sub", "expense")
                .category(310, 308L, "CANARY_NEW_OTHER", "expense"));

    assertEquals(top, id(CATEGORY, 308));
    assertEquals(sub, id(CATEGORY, 309));
    assertEquals(
        sub,
        bk.dsl()
            .selectFrom(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(txn))
            .fetchSingle()
            .getCategoryId());
    assertEquals(1L, r.synced("category", SyncAction.INSERTED));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED));
  }

  @Test
  void classificationValuesMadeInTheAppGoOnlyWhenNothingUsesThem() {
    run(money());
    long parent = appValue(null, "CANARY_UNUSED_PARENT");
    long child = appValue(parent, "CANARY_UNUSED_CHILD");
    long underMoneys = appValue(id(CLASSIFICATION_VALUE, 601), "CANARY_UNUSED_SUB");
    // Kept: used in an account made in the app, so is its parent.
    long usedParent = appValue(null, "CANARY_USED_PARENT");
    long used = appValue(usedParent, "CANARY_USED");
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    tag(appTxn(account, null, null, -50), used);
    // Used only by an imported transaction, which goes back to Money's value.
    long swapped = appValue(null, "CANARY_SWAPPED");
    bk.dsl()
        .update(TXN_CLASSIFICATION)
        .set(TXN_CLASSIFICATION.VALUE_ID, swapped)
        .where(TXN_CLASSIFICATION.TXN_ID.eq(id(TXN, 1001)))
        .execute();

    ImportResult r = runConfirming(4, money());

    assertEquals(
        0,
        count(CLASSIFICATION_VALUE, parent)
            + count(CLASSIFICATION_VALUE, child)
            + count(CLASSIFICATION_VALUE, underMoneys)
            + count(CLASSIFICATION_VALUE, swapped));
    assertEquals(2, count(CLASSIFICATION_VALUE, usedParent) + count(CLASSIFICATION_VALUE, used));
    assertEquals(4L, r.synced("classification_value", SyncAction.APP_REMOVED));
    assertEquals(4L, countsJson(r.importRunId(), "$.tables.classification_value.app_removed"));
  }

  @Test
  void aClassificationValueMadeInBothUnderOneNameAndParentIsMoneys() {
    run(money());
    long top = appValue(null, "CANARY_NEW_TOP");
    long sub = appValue(top, "CANARY_NEW_SUB");
    long underMoneys = appValue(id(CLASSIFICATION_VALUE, 601), "CANARY_NEW_UNDER");
    long unused = appValue(null, "CANARY_NEW_UNUSED");
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long txn = appTxn(account, null, null, -50);
    tag(txn, sub);

    ImportResult r =
        run(
            money()
                .classificationValue(602, 1701L, null, "CANARY_NEW_TOP")
                .classificationValue(603, 1701L, 602L, "Canary_New_Sub")
                .classificationValue(604, 1701L, 601L, "CANARY_NEW_UNDER")
                .classificationValue(605, 1701L, null, "CANARY_NEW_UNUSED"));

    assertEquals(top, id(CLASSIFICATION_VALUE, 602));
    assertEquals(sub, id(CLASSIFICATION_VALUE, 603));
    assertEquals(underMoneys, id(CLASSIFICATION_VALUE, 604));
    assertEquals(unused, id(CLASSIFICATION_VALUE, 605));
    assertEquals(
        sub,
        bk.dsl()
            .selectFrom(TXN_CLASSIFICATION)
            .where(TXN_CLASSIFICATION.TXN_ID.eq(txn))
            .fetchSingle()
            .getValueId());
    assertEquals(0L, r.synced("classification_value", SyncAction.INSERTED));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED));
  }

  /**
   * Under another parent it is not the same value: Money's is added and the app's, unused, goes.
   */
  @Test
  void aClassificationValueWithTheNameUnderAnotherParentIsNotMoneys() {
    run(money());
    long app = appValue(null, "CANARY_NEW_SUB");

    ImportResult r =
        runConfirming(1, money().classificationValue(602, 1701L, 601L, "CANARY_NEW_SUB"));

    assertEquals(0, count(CLASSIFICATION_VALUE, app));
    assertEquals(1L, r.synced("classification_value", SyncAction.INSERTED));
  }

  // ---- payees and categories tidied in the app (issue #364) ----

  /** Moves the last import back, so that what the app does next is later than it. */
  private void anHourSinceTheImport() {
    bk.dsl()
        .update(IMPORT_RUN)
        .set(IMPORT_RUN.STARTED_AT_MS, IMPORT_RUN.STARTED_AT_MS.minus(3_600_000L))
        .set(IMPORT_RUN.FINISHED_AT_MS, IMPORT_RUN.FINISHED_AT_MS.minus(3_600_000L))
        .execute();
  }

  private Long payeeOf(long txnId) {
    return bk.dsl().selectFrom(TXN).where(TXN.ID.eq(txnId)).fetchSingle().getPayeeId();
  }

  /** The payee's aliases, as match type and pattern. */
  private List<String> aliasesOf(long payeeId) {
    return bk.dsl()
        .selectFrom(PAYEE_ALIAS)
        .where(PAYEE_ALIAS.PAYEE_ID.eq(payeeId))
        .orderBy(PAYEE_ALIAS.PATTERN)
        .fetch(r -> r.getMatchType() + " " + r.getPattern());
  }

  private String uidOf(Table<?> t, long rowId) {
    return bk.dsl()
        .select(t.field("uid", String.class))
        .from(t)
        .where(t.field("id", Long.class).eq(rowId))
        .fetchSingle(0, String.class);
  }

  @Test
  void payeesTidiedInTheAppGoBackToMoneys() {
    run(money());
    anHourSinceTheImport();
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long own = appTxn(account, id(PAYEE, 203), null, -300);
    long shop = id(PAYEE, 201);
    Tidying tidy = new Tidying(bk.dsl());
    tidy.mergePayee(uid(PAYEE, 203), uid(PAYEE, 201));
    tidy.editPayee(uid(PAYEE, 201), "CANARY_TIDY_SHOP", true, "contains", "CANARY_ADDED");
    assertEquals(shop, payeeOf(id(TXN, 1006)));
    assertEquals(2, aliasesOf(shop).size());

    ImportResult r = run(money());

    long back = id(PAYEE, 203);
    assertEquals(back, payeeOf(id(TXN, 1006)), "Money's transaction is on Money's payee again");
    assertEquals(shop, payeeOf(own), "the app's own stays where the merge put it");
    var payee = bk.dsl().selectFrom(PAYEE).where(PAYEE.ID.eq(shop)).fetchSingle();
    assertEquals("CANARY_SHOP", payee.getName());
    assertEquals(0L, payee.getIsHidden());
    assertEquals("CANARY_APP_NOTE", payee.getNotes(), "Money has no notes: the app's stay");
    assertEquals(List.of("exact CANARY_SHOP_VARIANT"), aliasesOf(shop));
    assertEquals(1L, r.synced("payee", SyncAction.INSERTED));
    assertEquals(1L, r.synced("payee", SyncAction.REPLACED_APP_EDITS));
    assertEquals(1L, r.synced("payee_alias", SyncAction.REPLACED_APP_EDITS));
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED), "nothing to confirm");
  }

  @Test
  void categoriesTidiedInTheAppGoBackToMoneys() {
    run(money());
    anHourSinceTheImport();
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long own = appTxn(account, null, id(CATEGORY, 302), -300);
    long food = id(CATEGORY, 301);
    long interest = id(CATEGORY, 303);
    long spare = id(CATEGORY, 305);
    Tidying tidy = new Tidying(bk.dsl());
    tidy.mergeCategory(uid(CATEGORY, 302), uid(CATEGORY, 305));
    tidy.editCategory(uid(CATEGORY, 301), "CANARY_TIDY_FOOD", true);
    // The name the other one gave up.
    tidy.editCategory(uid(CATEGORY, 305), "CANARY_FOOD", false);
    tidy.moveCategory(uid(CATEGORY, 303), uid(CATEGORY, 301));
    assertEquals(spare, lineCategory(id(TXN, 1001)));

    ImportResult r = run(money());

    long back = id(CATEGORY, 302);
    assertEquals(back, lineCategory(id(TXN, 1001)), "Money's line is on Money's category again");
    assertEquals("CANARY_GROCERIES", categoryOf(back).getName());
    assertEquals(food, categoryOf(back).getParentId());
    assertEquals(spare, lineCategory(own), "the app's own stays where the merge put it");
    assertEquals("CANARY_FOOD", categoryOf(food).getName());
    assertEquals(1L, categoryOf(food).getIsHidden(), "hiding a category is the app's");
    assertEquals("CANARY_SPARE_CAT", categoryOf(spare).getName());
    assertNull(categoryOf(interest).getParentId());
    assertEquals(0L, categoryOf(interest).getDepth());
    assertEquals(1L, r.synced("category", SyncAction.INSERTED));
    assertEquals(3L, r.synced("category", SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED), "nothing to confirm");
  }

  /** A merge moves the aliases too, so Money's name variation is on a payee it does not have. */
  @Test
  void aPayeeMergedIntoOneMadeInTheAppGetsItsNameVariationBack() {
    run(money());
    anHourSinceTheImport();
    long app = appPayee("CANARY_APP_PAYEE");
    long own = appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), app, null, -300);
    Tidying tidy = new Tidying(bk.dsl());
    tidy.editPayee(uidOf(PAYEE, app), "CANARY_APP_PAYEE", false, "contains", "CANARY_OWN_ALIAS");
    tidy.mergePayee(uid(PAYEE, 201), uidOf(PAYEE, app));
    assertEquals(2, aliasesOf(app).size());

    ImportResult r = run(money());

    long back = id(PAYEE, 201);
    assertEquals(back, payeeOf(id(TXN, 1001)));
    assertEquals(app, payeeOf(own));
    assertEquals(List.of("exact CANARY_SHOP_VARIANT"), aliasesOf(back));
    assertEquals(List.of("contains CANARY_OWN_ALIAS"), aliasesOf(app));
    assertEquals(1L, r.synced("payee_alias", SyncAction.INSERTED));
    assertEquals(1L, r.synced("payee_alias", SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED), "nothing to confirm");
  }

  @Test
  void aNameVariationNewInMoneyIsTakenFromAPayeeMadeInTheApp() {
    run(money());
    long app = appPayee("CANARY_APP_PAYEE");
    appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), app, null, -300);
    new Tidying(bk.dsl())
        .editPayee(uidOf(PAYEE, app), "CANARY_APP_PAYEE", false, "exact", "canary_new_variant");

    ImportResult r = run(money().payee(204, "CANARY_NEW_VARIANT", 203L, true));

    assertEquals(List.of("exact CANARY_NEW_VARIANT"), aliasesOf(id(PAYEE, 203)));
    assertEquals(List.of(), aliasesOf(app));
    assertEquals(1L, r.synced("payee_alias", SyncAction.REPLACED_APP_EDITS));
  }

  // ---- Money renaming or moving onto a row made in the app (issue #425) ----

  @Test
  void aCategoryMoneyRenamesOntoAnUnusedAppOneTakesItsPlace() {
    run(money());
    long spare = id(CATEGORY, 305);
    long top = appCategory(null, "canary_new");
    long sub = appCategory(id(CATEGORY, 301), "CANARY_NEW_SUB");
    StagingFixture renamed =
        money()
            .set("category", 305, "name", "CANARY_NEW")
            .set("category", 302, "name", "CANARY_NEW_SUB");

    ImportResult r = runConfirming(2, renamed);

    assertEquals(0, count(CATEGORY, top) + count(CATEGORY, sub));
    assertEquals(spare, id(CATEGORY, 305));
    assertEquals("CANARY_NEW", categoryOf(spare).getName());
    assertEquals("CANARY_NEW_SUB", categoryOf(id(CATEGORY, 302)).getName());
    assertEquals(2L, r.synced("category", SyncAction.APP_REMOVED));
  }

  @Test
  void aCategoryMoneyMovesOntoAnUnusedAppOneTakesItsPlace() {
    run(money());
    long app = appCategory(id(CATEGORY, 303), "CANARY_GROCERIES");

    ImportResult r = runConfirming(1, money().set("category", 302, "parent_id", 303L));

    assertEquals(0, count(CATEGORY, app));
    assertEquals(id(CATEGORY, 303), categoryOf(id(CATEGORY, 302)).getParentId());
    assertEquals(1L, r.synced("category", SyncAction.APP_REMOVED));
  }

  /** What used the app's category is on Money's: the two are the same one (D15). */
  @Test
  void anAppCategoryInUseIsMergedIntoTheOneMoneyRenamesOntoIt() {
    run(money());
    long app = appCategory(null, "CANARY_NEW");
    // One has the name of Money's subcategory, so is that one; the other is the app's alone.
    long same = appCategory(app, "canary_groceries");
    long own = appCategory(app, "CANARY_OWN");
    long ownBelow = appCategory(own, "CANARY_OWN_BELOW");
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long txn = appTxn(account, null, app, -50);
    long onSame = appTxn(account, null, same, -60);
    long onBelow = appTxn(account, null, ownBelow, -70);
    long bill = appBill(account, null);
    bk.dsl()
        .update(SCHEDULE_SPLIT)
        .set(SCHEDULE_SPLIT.CATEGORY_ID, app)
        .where(SCHEDULE_SPLIT.SCHEDULE_ID.eq(bill))
        .execute();
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, app)
        .where(PAYEE.MNY_ID.eq(201L))
        .execute();
    long held = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(txn)).fetchSingle().getRevision();
    long food = id(CATEGORY, 301);
    long groceries = id(CATEGORY, 302);

    ImportResult r = runConfirming(2, money().set("category", 301, "name", "CANARY_NEW"));

    assertEquals(0, count(CATEGORY, app) + count(CATEGORY, same));
    assertEquals(food, lineCategory(txn));
    assertEquals(groceries, lineCategory(onSame));
    assertEquals(ownBelow, lineCategory(onBelow));
    assertEquals(food, categoryOf(own).getParentId());
    assertEquals(1L, categoryOf(own).getDepth());
    assertEquals(2L, categoryOf(ownBelow).getDepth());
    assertEquals(
        food,
        bk.dsl()
            .selectFrom(SCHEDULE_SPLIT)
            .where(SCHEDULE_SPLIT.SCHEDULE_ID.eq(bill))
            .fetchSingle()
            .getCategoryId());
    assertEquals(
        food,
        bk.dsl()
            .selectFrom(PAYEE)
            .where(PAYEE.MNY_ID.eq(201L))
            .fetchSingle()
            .getDefaultCategoryId());
    assertTrue(
        bk.dsl().selectFrom(TXN).where(TXN.ID.eq(txn)).fetchSingle().getRevision() > held,
        "an editor holding the old version is refused");
    assertEquals(2L, r.synced("category", SyncAction.APP_REMOVED));
  }

  @Test
  void aValueMoneyRenamesOntoAnUnusedAppOneTakesItsPlace() {
    run(money());
    long value = id(CLASSIFICATION_VALUE, 601);
    long app = appValue(null, "canary_new");

    ImportResult r =
        runConfirming(1, money().set("classification_value", 601, "name", "CANARY_NEW"));

    assertEquals(0, count(CLASSIFICATION_VALUE, app));
    assertEquals(value, id(CLASSIFICATION_VALUE, 601));
    assertEquals(1L, r.synced("classification_value", SyncAction.APP_REMOVED));
  }

  @Test
  void anAppValueInUseIsMergedIntoTheOneMoneyRenamesOntoIt() {
    StagingFixture first = money().classificationValue(602, 1701L, 601L, "CANARY_SUB");
    run(first);
    long app = appValue(null, "CANARY_NEW");
    long same = appValue(app, "canary_sub");
    long own = appValue(app, "CANARY_OWN");
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long txn = appTxn(account, null, null, -50);
    tag(txn, app);
    tag(appTxn(account, null, null, -70), own);
    long onSame = appTxn(account, null, null, -60);
    bk.dsl()
        .insertInto(SPLIT_CLASSIFICATION)
        .set(SPLIT_CLASSIFICATION.SPLIT_ID, lineId(onSame, 0))
        .set(SPLIT_CLASSIFICATION.CLASSIFICATION_ID, id(CLASSIFICATION, 1701))
        .set(SPLIT_CLASSIFICATION.VALUE_ID, same)
        .execute();
    long held = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(txn)).fetchSingle().getRevision();
    long value = id(CLASSIFICATION_VALUE, 601);
    long sub = id(CLASSIFICATION_VALUE, 602);

    ImportResult r =
        runConfirming(
            2,
            money()
                .classificationValue(602, 1701L, 601L, "CANARY_SUB")
                .set("classification_value", 601, "name", "CANARY_NEW"));

    assertEquals(0, count(CLASSIFICATION_VALUE, app) + count(CLASSIFICATION_VALUE, same));
    assertEquals(
        value,
        bk.dsl()
            .selectFrom(TXN_CLASSIFICATION)
            .where(TXN_CLASSIFICATION.TXN_ID.eq(txn))
            .fetchSingle()
            .getValueId());
    assertEquals(
        sub,
        bk.dsl()
            .selectFrom(SPLIT_CLASSIFICATION)
            .where(SPLIT_CLASSIFICATION.SPLIT_ID.eq(lineId(onSame, 0)))
            .fetchSingle()
            .getValueId());
    assertEquals(
        value,
        bk.dsl()
            .selectFrom(CLASSIFICATION_VALUE)
            .where(CLASSIFICATION_VALUE.ID.eq(own))
            .fetchSingle()
            .getParentId());
    assertTrue(
        bk.dsl().selectFrom(TXN).where(TXN.ID.eq(txn)).fetchSingle().getRevision() > held,
        "an editor holding the old version is refused");
    assertEquals(2L, r.synced("classification_value", SyncAction.APP_REMOVED));
  }

  /** A system role the app's category holds goes to the one that takes its place. */
  @Test
  void theRoleOfAnAppCategoryGoesToTheOneThatTakesItsPlace() {
    run(money());
    long app = appCategory(null, "CANARY_NEW");
    bk.dsl()
        .update(CATEGORY)
        .set(CATEGORY.ROLE, "canary_role")
        .where(CATEGORY.ID.eq(app))
        .execute();

    runConfirming(1, money().set("category", 305, "name", "CANARY_NEW"));

    assertEquals(0, count(CATEGORY, app));
    assertEquals("canary_role", categoryOf(id(CATEGORY, 305)).getRole());
  }

  // ---- a book that still has Money's two headings as categories (issue #452) ----

  /**
   * {@link #money} as Money keeps it: every category under a heading, one transaction line, the
   * loan and a schedule line on the heading itself.
   *
   * @param marked whether staging says which rows are the headings; false gives the book an import
   *     made before it did
   */
  private StagingFixture underHeadings(boolean marked) {
    StagingFixture fx =
        money()
            .category(390, null, "CANARY_IN", "income")
            .category(391, null, "CANARY_OUT", "expense")
            .category(306, 390L, "CANARY_WAGES", "income")
            .exec("update category set parent_id = 391 where id in (301, 303, 305)")
            .exec("update txn_split set category_id = 391 where txn_id = 1006")
            .exec("update loan set interest_category_id = 391")
            .exec("update schedule_split set category_id = 391 where schedule_id = 901");
    return marked ? fx.exec("update category set is_grouping = 1 where id in (390, 391)") : fx;
  }

  private void assertHeadingsAreGone(ImportResult r) {
    assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.MNY_ID.in(390L, 391L)));
    assertEquals(2L, r.synced("category", SyncAction.DELETED));
    for (long mny : new long[] {301, 303, 305, 306}) {
      assertNull(categoryOf(id(CATEGORY, mny)).getParentId(), "category " + mny);
      assertEquals(0L, categoryOf(id(CATEGORY, mny)).getDepth(), "category " + mny);
    }
    assertEquals(0L, run(underHeadings(true)).synced(SyncAction.UPDATED), "and it stays so");
  }

  @Test
  void aReimportTakesMoneysHeadingsOutOfABookThatHasThem() {
    run(underHeadings(false));
    assertEquals(id(CATEGORY, 391), categoryOf(id(CATEGORY, 301)).getParentId());
    long food = id(CATEGORY, 301);
    long balance = balance(101);

    ImportResult r = run(underHeadings(true));

    assertEquals(food, id(CATEGORY, 301), "the same category, moved");
    assertEquals(1L, categoryOf(id(CATEGORY, 302)).getDepth());
    assertEquals("income", categoryOf(id(CATEGORY, 306)).getKind());
    assertNull(
        bk.dsl()
            .selectFrom(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1006)))
            .fetchSingle()
            .getCategoryId());
    assertNull(bk.dsl().selectFrom(LOAN).fetchSingle().getInterestCategoryId());
    assertNull(bk.dsl().selectFrom(SCHEDULE_SPLIT).fetchSingle().getCategoryId());
    assertEquals(balance, balance(101));
    assertEquals(2L, r.count(ImportCount.CATEGORY_GROUPING));
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS));
    assertHeadingsAreGone(r);
  }

  /** What was made in the app under a heading, or names one, is kept without it. */
  @Test
  void whatTheAppHasUnderAHeadingMovesUpWithIt() {
    run(underHeadings(false));
    long heading = id(CATEGORY, 391);
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long own = appCategory(heading, "CANARY_OWN");
    long ownBelow = appCategory(own, "CANARY_OWN_BELOW");
    long underMoneys = appCategory(id(CATEGORY, 301), "CANARY_OWN_FOOD");
    long onBelow = appTxn(account, null, ownBelow, -10);
    long onFood = appTxn(account, null, underMoneys, -20);
    long onHeading = appTxn(account, null, heading, -30);
    long held = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(onHeading)).fetchSingle().getRevision();
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, heading)
        .where(PAYEE.MNY_ID.eq(201L))
        .execute();

    ImportResult r = run(underHeadings(true));

    assertNull(categoryOf(own).getParentId());
    assertEquals("CANARY_OWN", categoryOf(own).getName());
    assertEquals(own, categoryOf(ownBelow).getParentId());
    assertEquals(1L, categoryOf(ownBelow).getDepth());
    assertEquals(1L, categoryOf(underMoneys).getDepth());
    assertEquals(ownBelow, lineCategory(onBelow));
    assertEquals(underMoneys, lineCategory(onFood));
    var line = bk.dsl().selectFrom(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(onHeading)).fetchSingle();
    assertNull(line.getCategoryId());
    assertEquals(-30L, line.getAmountCents());
    assertTrue(
        bk.dsl().selectFrom(TXN).where(TXN.ID.eq(onHeading)).fetchSingle().getRevision() > held,
        "an editor holding the old version is refused");
    assertNull(
        bk.dsl()
            .selectFrom(PAYEE)
            .where(PAYEE.MNY_ID.eq(201L))
            .fetchSingle()
            .getDefaultCategoryId());
    assertEquals(1L, r.synced("txn_split", SyncAction.REPLACED_APP_EDITS));
    assertEquals(1L, r.synced("payee", SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED));
    assertHeadingsAreGone(r);
  }

  @Test
  void anAppCategoryWhoseNameIsTakenAtTheTopLevelIsMergedIntoTheOneThere() {
    run(underHeadings(false));
    long heading = id(CATEGORY, 391);
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    // One made at the top level has the name of Money's below the heading...
    long top = appCategory(null, "canary_food");
    long onTop = appTxn(account, null, top, -10);
    // ...and two others share one of the app's.
    long first = appCategory(null, "CANARY_TWICE");
    long second = appCategory(heading, "canary_twice");
    long below = appCategory(second, "CANARY_BELOW");
    long onFirst = appTxn(account, null, first, -20);
    long onSecond = appTxn(account, null, second, -30);
    long onBelow = appTxn(account, null, below, -40);

    ImportResult r = runConfirming(2, underHeadings(true));

    assertEquals(id(CATEGORY, 301), lineCategory(onTop));
    assertEquals(first, lineCategory(onFirst));
    assertEquals(first, lineCategory(onSecond));
    assertEquals(below, lineCategory(onBelow));
    assertEquals(first, categoryOf(below).getParentId());
    assertEquals(0, count(CATEGORY, top) + count(CATEGORY, second));
    assertEquals(2L, r.synced("category", SyncAction.APP_REMOVED));
    assertHeadingsAreGone(r);
  }

  /** The name is taken only until Money's own rename is applied. */
  @Test
  void anAppCategoryKeepsItsNameWhenMoneyFreesItAtTheTopLevel() {
    run(underHeadings(false));
    // Moved to the top level and renamed in the app; the re-import puts Money's name back.
    long spare = id(CATEGORY, 305);
    bk.dsl()
        .update(CATEGORY)
        .setNull(CATEGORY.PARENT_ID)
        .set(CATEGORY.DEPTH, 0L)
        .set(CATEGORY.NAME, "CANARY_OWN")
        .where(CATEGORY.ID.eq(spare))
        .execute();
    long own = appCategory(id(CATEGORY, 391), "CANARY_OWN");
    long txn = appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, own, -10);

    ImportResult r = run(underHeadings(true));

    assertEquals("CANARY_OWN", categoryOf(own).getName());
    assertEquals(own, lineCategory(txn));
    assertEquals("CANARY_SPARE_CAT", categoryOf(spare).getName());
    assertHeadingsAreGone(r);
  }

  /** The app's category under the heading is the one Money now has too. */
  @Test
  void aCategoryMadeInBothUnderAHeadingIsMoneys() {
    run(underHeadings(false));
    long own = appCategory(id(CATEGORY, 391), "CANARY_NEW");
    ImportResult r = run(underHeadings(true).category(309, 391L, "CANARY_NEW", "expense"));
    assertEquals(own, id(CATEGORY, 309));
    assertNull(categoryOf(own).getParentId());
    assertEquals(0L, r.synced("category", SyncAction.INSERTED));
    assertEquals(0L, r.synced("category", SyncAction.APP_REMOVED));
  }

  /** A category gone from Money that the app uses stays, hidden, and not under a heading. */
  @Test
  void aHiddenCategoryUnderAHeadingMovesUpWithIt() {
    run(underHeadings(false));
    long spare = id(CATEGORY, 305);
    long txn = appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, spare, -100);
    // Hidden while the book still had the headings.
    run(underHeadings(false).exec("delete from category where id = 305"));
    assertEquals(1L, categoryOf(spare).getIsHidden());
    assertEquals(id(CATEGORY, 391), categoryOf(spare).getParentId());

    run(underHeadings(true).exec("delete from category where id = 305"));

    assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.MNY_ID.in(390L, 391L)));
    assertNull(categoryOf(spare).getParentId());
    assertEquals("CANARY_SPARE_CAT", categoryOf(spare).getName());
    assertEquals(1L, categoryOf(spare).getIsHidden());
    assertEquals(spare, lineCategory(txn));
  }

  @Test
  void aCategoryGoneFromMoneyInTheSameReimportMovesUpAndIsHidden() {
    run(underHeadings(false));
    long spare = id(CATEGORY, 305);
    appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, spare, -100);
    ImportResult r = run(underHeadings(true).exec("delete from category where id = 305"));
    assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.MNY_ID.in(390L, 391L)));
    assertNull(categoryOf(spare).getParentId());
    assertEquals("CANARY_SPARE_CAT", categoryOf(spare).getName());
    assertEquals(1L, r.synced("category", SyncAction.HIDDEN));
  }

  @Test
  void aHiddenCategoryCannotMoveUpOntoTheNameOfOneOfTheApps() {
    run(underHeadings(false));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    appTxn(account, null, id(CATEGORY, 305), -100);
    appTxn(account, null, appCategory(null, "canary_spare_cat"), -200);
    // Going in this re-import, and hidden by an earlier one.
    assertEquals(
        305L,
        assertStops(
                ImportException.Reason.HIDDEN_NAME_TAKEN,
                underHeadings(true).exec("delete from category where id = 305"))
            .mnyId());
    run(underHeadings(false).exec("delete from category where id = 305"));
    assertEquals(
        305L,
        assertStops(
                ImportException.Reason.HIDDEN_NAME_TAKEN,
                underHeadings(true).exec("delete from category where id = 305"))
            .mnyId());
  }

  /** Used only by a payee that goes too, so it goes, and its name is not in the way. */
  @Test
  void aHiddenCategoryNothingUsesAnyMoreGoesInsteadOfMovingUp() {
    run(underHeadings(false));
    long spare = id(CATEGORY, 305);
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, spare)
        .where(PAYEE.MNY_ID.eq(203L))
        .execute();
    run(underHeadings(false).exec("delete from category where id = 305"));
    assertEquals(1L, categoryOf(spare).getIsHidden());
    long own = appCategory(null, "CANARY_SPARE_CAT");
    long txn = appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, own, -200);

    run(
        underHeadings(true)
            .exec("delete from category where id = 305")
            .set("txn", 1006, "payee_id", 201L)
            .exec("delete from payee where id = 203"));

    assertEquals(0, count(CATEGORY, spare));
    assertEquals(0, bk.dsl().fetchCount(PAYEE, PAYEE.MNY_ID.eq(203L)));
    assertEquals(own, lineCategory(txn));
    assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.MNY_ID.in(390L, 391L)));
  }

  @Test
  void twoCategoriesWithASystemRoleAreNotMergedAtTheTopLevel() {
    run(underHeadings(false));
    long top = appCategory(null, "CANARY_TWICE");
    long under = appCategory(id(CATEGORY, 391), "CANARY_TWICE");
    for (long category : new long[] {top, under}) {
      bk.dsl()
          .update(CATEGORY)
          .set(CATEGORY.ROLE, "canary_role_" + category)
          .where(CATEGORY.ID.eq(category))
          .execute();
    }
    assertStops(ImportException.Reason.APP_ROW_CONFLICT, underHeadings(true));
  }

  private CategoryRecord categoryOf(long id) {
    return bk.dsl().selectFrom(CATEGORY).where(CATEGORY.ID.eq(id)).fetchSingle();
  }

  private long lineCategory(long txnId) {
    return bk.dsl()
        .selectFrom(TXN_SPLIT)
        .where(TXN_SPLIT.TXN_ID.eq(txnId))
        .fetchSingle()
        .getCategoryId();
  }

  /**
   * A currency changed in the app before it was fixed (D21), then amounts entered in it: none is
   * left to be read in Money's.
   */
  @Test
  void amountsEnteredInAnotherCurrencyThanMoneysGo() {
    run(money());
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.CURRENCY_CODE, "USD")
        .where(ACCOUNT.MNY_ID.eq(105L))
        .execute();
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    appTxn(id(ACCOUNT, 105), null, null, -100);
    // A transfer of different amounts, right only while the currencies differ.
    long in = appTxn(id(ACCOUNT, 105), null, null, 65);
    long out = appTxn(own, null, null, -100);
    link(lineId(in, 0), lineId(out, 0));
    appBill(id(ACCOUNT, 105), null);

    runConfirming(4, money());

    var a = bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(105L)).fetchSingle();
    assertEquals("AUD", a.getCurrencyCode());
    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.ACCOUNT_ID.eq(a.getId())));
    assertEquals(0, bk.dsl().fetchCount(SCHEDULE, SCHEDULE.ACCOUNT_ID.eq(a.getId())));
    assertEquals(0, count(TXN, out));
  }

  @Test
  void aGonePayeeNothingUsesIsDeleted() {
    run(money());
    ImportResult r =
        run(
            money()
                .exec("delete from txn_split where txn_id = 1006")
                .exec("delete from txn where id = 1006")
                .exec("delete from payee where id = 203"));
    assertEquals(1L, r.synced("payee", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(PAYEE, PAYEE.MNY_ID.eq(203L)));
  }

  // ---- reconciling done in the app (issue #533) ----

  /** A statement of the account with this id, for transactions of {@code closing} in all. */
  private long statement(long accountId, String on, long closing, String status) {
    return bk.dsl()
        .insertInto(STATEMENT)
        .set(STATEMENT.UID, Uid.next())
        .set(STATEMENT.ACCOUNT_ID, accountId)
        .set(STATEMENT.STATEMENT_ON, on)
        .set(STATEMENT.OPENING_BALANCE_CENTS, 0L)
        .set(STATEMENT.CLOSING_BALANCE_CENTS, closing)
        .set(STATEMENT.STATUS, status)
        .set(STATEMENT.FINISHED_AT_MS, "done".equals(status) ? 1L : null)
        .returning(STATEMENT.ID)
        .fetchSingle()
        .getId();
  }

  /** Ticks a transaction for a statement, as the app does: reconciled once that is finished. */
  private void tick(long txnId, long statementId) {
    String status = statementOf(statementId).getStatus();
    bk.dsl()
        .update(TXN)
        .set(TXN.STATEMENT_ID, statementId)
        .set(TXN.CLEARED_STATE, "done".equals(status) ? "reconciled" : "cleared")
        .where(TXN.ID.eq(txnId))
        .execute();
  }

  private void noteClearedBefore(long txnId, long statementId) {
    bk.dsl()
        .insertInto(STATEMENT_CLEARED_BEFORE)
        .set(STATEMENT_CLEARED_BEFORE.STATEMENT_ID, statementId)
        .set(STATEMENT_CLEARED_BEFORE.TXN_ID, txnId)
        .execute();
  }

  private StatementRecord statementOf(long id) {
    return bk.dsl().fetchSingle(STATEMENT, STATEMENT.ID.eq(id));
  }

  /** A transaction's cleared state, and the id of the statement it is ticked for or null. */
  private List<Object> clearedOf(long txnId) {
    var t = bk.dsl().fetchSingle(TXN, TXN.ID.eq(txnId));
    return Arrays.asList(t.getClearedState(), t.getStatementId());
  }

  private void assertNothingToSync(ImportResult r) {
    for (SyncAction a : SyncAction.values()) {
      assertEquals(0L, r.synced(a), a + " over every table");
    }
  }

  @Test
  void statementsOfMoneysAccountsGoOnceConfirmedAndMoneysClearedStatesComeBack() {
    StagingSupplier file =
        () ->
            money()
                .set("txn", 1001, "cleared_state", "reconciled")
                .set("txn", 1002, "cleared_state", "cleared");
    run(file.get());
    long bank = id(ACCOUNT, 101);
    long finished = statement(bank, "2024-02-29", -3900, "done");
    tick(id(TXN, 1001), finished); // Reconciled in both: only its statement goes.
    tick(id(TXN, 1002), finished); // Cleared in Money.
    noteClearedBefore(id(TXN, 1002), finished);
    long fee = appTxn(bank, null, null, -400);
    tick(fee, finished);
    bk.dsl()
        .update(STATEMENT)
        .set(STATEMENT.FEE_TXN_ID, fee)
        .where(STATEMENT.ID.eq(finished))
        .execute();
    tick(id(TXN, 1003), statement(bank, "2024-03-31", 0, "open")); // Uncleared in Money.
    tick(id(TXN, 1004), statement(id(ACCOUNT, 104), "2024-03-31", 0, "open"));

    AppRemoval asked = refusedRemoval(file.get()); // It checks that the book is unchanged.

    assertEquals(Map.of("statement", 3L, "txn", 1L), asked.rows());
    assertEquals(4L, asked.total());
    assertEquals(0L, asked.unfinishedStatements());

    ImportResult r = runConfirming(4, file.get());

    assertEquals(0, bk.dsl().fetchCount(STATEMENT));
    assertEquals(0, bk.dsl().fetchCount(STATEMENT_CLEARED_BEFORE));
    assertEquals(0, count(TXN, fee));
    assertEquals(Arrays.asList("reconciled", null), clearedOf(id(TXN, 1001)));
    assertEquals(Arrays.asList("cleared", null), clearedOf(id(TXN, 1002)));
    assertEquals(Arrays.asList("uncleared", null), clearedOf(id(TXN, 1003)));
    assertEquals(Arrays.asList("uncleared", null), clearedOf(id(TXN, 1004)));
    assertEquals(3L, r.synced("statement", SyncAction.APP_REMOVED));
    assertEquals(0L, r.synced(SyncAction.MADE_UNFINISHED));
    assertEquals(3L, countsJson(r.importRunId(), "$.tables.statement.app_removed"));

    Map<String, List<Map<String, Object>>> after = snapshot();
    assertNothingToSync(run(file.get()));
    assertEquals(after, snapshot(), "a second re-import changes nothing");
  }

  @Test
  void aFinishedStatementOfAnAppAccountThatLosesATransferIsUnfinishedAgain() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long side = appTransferFrom1006(own, 1);
    long kept = appTxn(own, null, null, 40);
    long february = statement(own, "2024-02-29", 140, "done");
    tick(side, february);
    tick(kept, february);
    long later = appTxn(own, null, null, 70);
    long march = statement(own, "2024-03-31", 70, "done");
    tick(later, march);

    assertEquals(1L, refusedRemoval(money()).unfinishedStatements());
    ImportResult r = runConfirming(1, money());

    assertEquals(0, count(TXN, side));
    assertEquals("open", statementOf(february).getStatus());
    assertNull(statementOf(february).getFinishedAtMs());
    assertEquals(140L, statementOf(february).getClosingBalanceCents(), "its details stay");
    assertEquals(List.of("cleared", february), clearedOf(kept), "still ticked");
    assertEquals("done", statementOf(march).getStatus(), "the later one still balances");
    assertEquals(List.of("reconciled", march), clearedOf(later));
    assertEquals(0L, r.synced("statement", SyncAction.APP_REMOVED));
    assertEquals(1L, r.synced("statement", SyncAction.MADE_UNFINISHED));
    assertEquals(1L, countsJson(r.importRunId(), "$.tables.statement.made_unfinished"));

    Map<String, List<Map<String, Object>>> after = snapshot();
    assertNothingToSync(run(money()));
    assertEquals(after, snapshot(), "a second re-import changes nothing");
  }

  @Test
  void aFinishedStatementOfAnAppAccountWhoseTransactionLosesATransferLineIsUnfinishedAgain() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long side = appTransferFrom1006(own, 2);
    long statement = statement(own, "2024-02-29", 100, "done");
    tick(side, statement);

    ImportResult r = runConfirming(1, money());

    assertEquals(1L, r.synced("txn_split", SyncAction.APP_REMOVED));
    assertEquals("open", statementOf(statement).getStatus());
    assertEquals(List.of("cleared", statement), clearedOf(side));
    assertEquals(1L, r.synced("statement", SyncAction.MADE_UNFINISHED));
  }

  @Test
  void statementsOfAnAppAccountThatLoseATransferAndStillBalanceStayFinished() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long voided = appTransferFrom1006(own, 1);
    bk.dsl().update(TXN).set(TXN.IS_VOID, 1L).where(TXN.ID.eq(voided)).execute();
    long kept = appTxn(own, null, null, 40);
    long finished = statement(own, "2024-02-29", 40, "done");
    tick(voided, finished);
    tick(kept, finished);

    ImportResult r = runConfirming(1, money());

    assertEquals(0, count(TXN, voided));
    assertEquals("done", statementOf(finished).getStatus());
    assertEquals(1L, statementOf(finished).getFinishedAtMs());
    assertEquals(List.of("reconciled", finished), clearedOf(kept));
    assertEquals(0L, r.synced(SyncAction.MADE_UNFINISHED));
  }

  @Test
  void anUnfinishedStatementOfAnAppAccountStaysWithItsOtherTicks() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long side = appTransferFrom1006(own, 1);
    long kept = appTxn(own, null, null, 40);
    long open = statement(own, "2024-02-29", 140, "open");
    tick(side, open);
    tick(kept, open);
    noteClearedBefore(kept, open);

    ImportResult r = runConfirming(1, money());

    assertEquals("open", statementOf(open).getStatus());
    assertEquals(List.of("cleared", open), clearedOf(kept));
    assertEquals(1, bk.dsl().fetchCount(STATEMENT_CLEARED_BEFORE));
    assertEquals(0L, r.synced(SyncAction.MADE_UNFINISHED), "it was not finished");
  }

  // ---- moved to another account in the app (issue #635) ----

  /** What a move in the app leaves on the transaction: another account, later than the import. */
  private void moveInApp(long txnId, long accountId) {
    anHourSinceTheImport();
    bk.dsl().update(TXN).set(TXN.ACCOUNT_ID, accountId).where(TXN.ID.eq(txnId)).execute();
  }

  private long accountOf(long txnId) {
    return bk.dsl().fetchSingle(TXN, TXN.ID.eq(txnId)).getAccountId();
  }

  @Test
  void aTransactionMovedInTheAppGoesBackToMoneysAccount() {
    run(money());
    long txn = id(TXN, 1006);
    moveInApp(txn, id(ACCOUNT, 104));

    ImportResult r = run(money());

    assertEquals(id(ACCOUNT, 101), accountOf(txn));
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS));
    assertEquals(1L, countsJson(r.importRunId(), "$.replaced_app_edits"));
  }

  @Test
  void aSideOfATransferMovedInTheAppGoesBackStillPaired() {
    run(money());
    long out = id(TXN, 1003);
    long outLine = lineId(out, 0);
    long inLine = lineId(id(TXN, 1004), 0);
    moveInApp(out, id(ACCOUNT, 105));
    long heldOther = revision(1004);
    long heldElsewhere = revision(1006);

    ImportResult r = run(money());

    assertEquals(id(ACCOUNT, 101), accountOf(out));
    // It names the account the transfer was moved to: saved, it would make the transfer again
    // there.
    assertNotEquals(heldOther, revision(1004), "an editor of the other side is refused");
    assertEquals(heldElsewhere, revision(1006), "a transaction left unchanged keeps its version");
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS));
    assertEquals(
        List.of(inLine, outLine),
        Stream.of(outLine, inLine)
            .map(
                line -> bk.dsl().fetchSingle(TXN_SPLIT, TXN_SPLIT.ID.eq(line)).getTransferSplitId())
            .toList());
  }

  @Test
  void aMovedTransactionLeavesTheFinishedStatementOfTheAppAccountItWasIn() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long txn = id(TXN, 1006);
    moveInApp(txn, own);
    long kept = appTxn(own, null, null, 40);
    long finished = statement(own, "2024-02-29", -60, "done");
    tick(txn, finished);
    tick(kept, finished);
    noteClearedBefore(txn, finished);

    ImportResult r = run(money());

    assertEquals(id(ACCOUNT, 101), accountOf(txn));
    assertEquals(Arrays.asList("uncleared", null), clearedOf(txn));
    assertEquals(0, bk.dsl().fetchCount(STATEMENT_CLEARED_BEFORE));
    assertEquals("open", statementOf(finished).getStatus());
    assertEquals(List.of("cleared", finished), clearedOf(kept));
    assertEquals(1L, r.synced("statement", SyncAction.MADE_UNFINISHED));
  }

  @Test
  void aMovedTransactionLeavesTheUnfinishedStatementOfTheAppAccountItWasIn() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "cash");
    long txn = id(TXN, 1006);
    moveInApp(txn, own);
    long kept = appTxn(own, null, null, 40);
    long open = statement(own, "2024-02-29", -60, "open");
    tick(txn, open);
    tick(kept, open);

    ImportResult r = run(money());

    assertEquals(id(ACCOUNT, 101), accountOf(txn));
    assertEquals(Arrays.asList("uncleared", null), clearedOf(txn));
    assertEquals("open", statementOf(open).getStatus());
    assertEquals(List.of("cleared", open), clearedOf(kept));
    assertEquals(0L, r.synced(SyncAction.MADE_UNFINISHED));
  }

  @Test
  void aTransactionMovedIntoAnAccountSinceGoneFromMoneyComesBackAndTheAccountGoes() {
    run(money());
    long txn = id(TXN, 1006);
    moveInApp(txn, id(ACCOUNT, 105));

    ImportResult r = run(money().exec("delete from account where id = 105"));

    assertEquals(id(ACCOUNT, 101), accountOf(txn));
    assertEquals(1L, r.synced("account", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT, ACCOUNT.MNY_ID.eq(105L)));
  }

  @Test
  void anAccountMadeInTheAppThatBecomesMoneysLosesItsStatements() {
    run(money());
    long account = appAccount("canary_new_account", "credit_card");
    long txn = appTxn(account, null, null, -50);
    long finished = statement(account, "2024-03-31", -50, "done");
    tick(txn, finished);
    statement(account, "2024-04-30", 0, "open");
    bk.dsl()
        .update(STATEMENT)
        .set(STATEMENT.MINIMUM_PAYMENT_CENTS, 10L)
        .where(STATEMENT.ACCOUNT_ID.eq(account))
        .execute();
    StagingSupplier file =
        () ->
            money()
                .account(106, "CANARY_NEW_ACCOUNT", "bank", "2024-02-01", 0)
                .txn(1013, 106, "2024-03-05", -50)
                .split(1013, 0, 301L, -50, null);

    assertEquals(Map.of("statement", 2L, "txn", 1L), refusedRemoval(file.get()).rows());
    ImportResult r = runConfirming(3, file.get());

    assertEquals(account, id(ACCOUNT, 106));
    assertEquals(0, bk.dsl().fetchCount(STATEMENT));
    assertEquals(Arrays.asList("uncleared", null), clearedOf(id(TXN, 1013)));
    assertEquals(2L, r.synced("statement", SyncAction.APP_REMOVED));
    assertEquals(0L, r.synced(SyncAction.MADE_UNFINISHED));
    assertNothingToSync(run(file.get()));
  }

  @Test
  void anAccountGoneFromMoneyGoesWithItsStatements() {
    run(money());
    statement(id(ACCOUNT, 105), "2024-03-31", 0, "done");

    ImportResult r = runConfirming(1, money().exec("delete from account where id = 105"));

    assertEquals(1L, r.synced("statement", SyncAction.APP_REMOVED));
    assertEquals(1L, r.synced("account", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(STATEMENT));
  }

  @Test
  void aTransactionGoneFromMoneyGoesThoughAStatementHadIt() {
    run(money());
    long statement = statement(id(ACCOUNT, 101), "2024-02-29", -100, "done");
    tick(id(TXN, 1006), statement);
    noteClearedBefore(id(TXN, 1006), statement);

    ImportResult r =
        runConfirming(
            1,
            money()
                .exec("delete from txn_split where txn_id = 1006")
                .exec("delete from txn where id = 1006"));

    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.MNY_ID.eq(1006L)));
    assertEquals(0, bk.dsl().fetchCount(STATEMENT_CLEARED_BEFORE));
  }

  @Test
  void aGoneAccountTheAppStillUsesStopsTheReimport() {
    run(money());
    useInAppAccount(105);
    assertStops(
        ImportException.Reason.DELETED_ROW_IN_USE,
        money().exec("delete from account where id = 105"));
    assertTrue(bk.logged().contains("mny_id=105"));
  }

  @Test
  void aGoneAccountUsedOnlyByAForecastChoiceGoesWithItsChoice() {
    run(money());
    long user = Users.ensure(bk.dsl(), "CANARY_SUBJECT", "CANARY_DISPLAY", "en-AU");
    for (long mnyId : new long[] {101, 104, 105}) {
      bk.dsl()
          .insertInto(USER_FORECAST_ACCOUNT)
          .set(USER_FORECAST_ACCOUNT.USER_ID, user)
          .set(USER_FORECAST_ACCOUNT.ACCOUNT_ID, id(ACCOUNT, mnyId))
          .execute();
    }
    List<Long> kept = List.of(id(ACCOUNT, 101), id(ACCOUNT, 104));

    ImportResult r = run(money().exec("delete from account where id = 105"));

    assertEquals(1L, r.synced("account", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT, ACCOUNT.MNY_ID.eq(105L)));
    assertEquals(
        kept.stream().sorted().toList(),
        bk.dsl()
            .select(USER_FORECAST_ACCOUNT.ACCOUNT_ID)
            .from(USER_FORECAST_ACCOUNT)
            .where(USER_FORECAST_ACCOUNT.USER_ID.eq(user))
            .orderBy(USER_FORECAST_ACCOUNT.ACCOUNT_ID)
            .fetch(USER_FORECAST_ACCOUNT.ACCOUNT_ID));
  }

  @Test
  void aGoneAccountWithEntriesMadeInTheAppGoesWithThem() {
    run(money());
    appTxn(id(ACCOUNT, 105), null, null, -100);
    ImportResult r = runConfirming(1, money().exec("delete from account where id = 105"));
    assertEquals(1L, r.synced("account", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT, ACCOUNT.MNY_ID.eq(105L)));
  }

  @Test
  void aGoneCategoryTheAppStillUsesIsHidden() {
    run(money());
    appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, id(CATEGORY, 305), -100);
    ImportResult r = run(money().exec("delete from category where id = 305"));
    assertEquals(1L, r.synced("category", SyncAction.HIDDEN));
    var hidden = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(305L)).fetchOne();
    assertEquals(1L, hidden.getIsHidden());
    assertEquals("CANARY_SPARE_CAT", hidden.getName());

    ImportResult again = run(money().exec("delete from category where id = 305"));
    assertEquals(0L, again.synced(SyncAction.HIDDEN));
    assertEquals(
        hidden,
        bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(305L)).fetchOne(),
        "a category already hidden is not written again");
  }

  @Test
  void aGoneCategoryWhoseNameMoneyGaveToANewOneStops() {
    run(money());
    appTxn(appAccount("CANARY_APP_ACCOUNT", "cash"), null, id(CATEGORY, 305), -100);
    assertStops(
        ImportException.Reason.HIDDEN_NAME_TAKEN,
        money()
            .exec("delete from category where id = 305")
            .category(306, null, "CANARY_SPARE_CAT", "expense"));
    assertTrue(bk.logged().contains("mny_id=305"));
  }

  @Test
  void appSettingsMoneyDoesNotHoldAreKept() {
    run(money());
    bk.dsl()
        .update(INVESTMENT_TXN)
        .set(INVESTMENT_TXN.LOT_METHOD, "fifo")
        .where(INVESTMENT_TXN.TXN_ID.eq(id(TXN, 2001)))
        .execute();
    bk.dsl()
        .update(TXN_SPLIT)
        .set(TXN_SPLIT.IS_TAX_RELATED, 1L)
        .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1001)))
        .execute();
    ImportResult r = run(money());
    assertEquals(0L, r.synced(SyncAction.UPDATED));
    assertEquals(
        "fifo",
        bk.dsl()
            .select(INVESTMENT_TXN.LOT_METHOD)
            .from(INVESTMENT_TXN)
            .where(INVESTMENT_TXN.TXN_ID.eq(id(TXN, 2001)))
            .fetchOne(INVESTMENT_TXN.LOT_METHOD));
  }

  @Test
  void howACardIsPaidIsKeptUntilMoneySaysTheAccountIsNotACard() {
    run(money().account(107, "CANARY_CARD", "credit_card", "2024-01-01", 0));
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.STATEMENT_DAY, 20L)
        .set(ACCOUNT.PAYMENT_RULE, "statement_balance")
        .where(ACCOUNT.MNY_ID.eq(107L))
        .execute();

    run(money().account(107, "CANARY_CARD_RENAMED", "credit_card", "2024-01-01", 0));
    var card = bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(107L)).fetchOne();
    assertEquals("CANARY_CARD_RENAMED", card.getName());
    assertEquals(20L, card.getStatementDay());
    assertEquals("statement_balance", card.getPaymentRule());

    run(money().account(107, "CANARY_CARD_RENAMED", "bank", "2024-01-01", 0));
    var bank = bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(107L)).fetchOne();
    assertEquals("bank", bank.getKind());
    assertNull(bank.getStatementDay());
    assertNull(bank.getPaymentRule());
  }

  private StagingFixture moneyWithCard() {
    return money().account(107, "CANARY_CARD", "credit_card", "2024-01-01", 0);
  }

  private void assertCard(Long statementDay, String paymentRule) {
    var card = bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(107L)).fetchSingle();
    assertEquals(statementDay, card.getStatementDay());
    assertEquals(paymentRule, card.getPaymentRule());
  }

  @Test
  void aCardMoneyPaysInFullIsFilledInWhereTheBookHasNoSetting() {
    // A book imported before the setting was, or a card since set to be paid in full in Money.
    run(moneyWithCard());
    assertCard(null, null);

    ImportResult r = run(moneyWithCard().paidInFull(107, 28, "2024-02-28"));
    assertCard(28L, "statement_balance");
    assertEquals(1L, r.synced("account", SyncAction.UPDATED));

    ImportResult again = run(moneyWithCard().paidInFull(107, 28, "2024-02-28"));
    assertEquals(0L, again.synced(SyncAction.UPDATED), "nothing left to fill");
  }

  private String cardNumber() {
    return bk.dsl().fetchValue(ACCOUNT.ACCOUNT_NUMBER_LAST4, ACCOUNT.MNY_ID.eq(107L));
  }

  @Test
  void anAccountNumberReadFromMoneyIsFilledInAndReplacesTheBooks() {
    // A book imported before account numbers were read.
    run(moneyWithCard());
    assertNull(cardNumber());

    ImportResult r = run(moneyWithCard().accountNumber(107, "Q7Z9"));
    assertEquals("Q7Z9", cardNumber());
    assertEquals(1L, r.count(ImportCount.ACCOUNT_NUMBER));
    assertEquals(1L, r.synced("account", SyncAction.UPDATED));

    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.ACCOUNT_NUMBER_LAST4, "9999")
        .where(ACCOUNT.MNY_ID.eq(107L))
        .execute();
    run(moneyWithCard().accountNumber(107, "Q7Z9"));
    assertEquals("Q7Z9", cardNumber());

    ImportResult again = run(moneyWithCard().accountNumber(107, "Q7Z9"));
    assertEquals(0L, again.synced(SyncAction.UPDATED), "nothing left to write");
  }

  @Test
  void anAccountNumberMoneyDoesNotGiveKeepsTheBooks() {
    run(moneyWithCard().accountNumber(107, "Q7Z9"));
    run(moneyWithCard());
    assertEquals("Q7Z9", cardNumber(), "none in Money");

    ImportResult r = run(moneyWithCard().set("account", 107, "account_number_state", "locked"));
    assertEquals("Q7Z9", cardNumber(), "not read");
    assertEquals(1L, r.count(ImportCount.ACCOUNT_NUMBER_NOT_READ));
  }

  @Test
  void aReimportFillsWholeAccountNumbersOnceTheBookKeepsThem() {
    run(moneyWithCard().accountNumber(107, "Q7Z9", "KX55 Q7Z9"));
    assertNull(cardFullNumber(), "off unless turned on");

    bk.dsl().update(BOOK).set(BOOK.KEEP_FULL_ACCOUNT_NUMBERS, 1L).execute();
    ImportResult r = run(moneyWithCard().accountNumber(107, "Q7Z9", "KX55 Q7Z9"));
    assertEquals("KX55 Q7Z9", cardFullNumber());
    assertEquals(1L, r.synced("account", SyncAction.UPDATED));
    assertEquals(0L, r.synced("account", SyncAction.REPLACED_APP_EDITS));

    ImportResult again = run(moneyWithCard().accountNumber(107, "Q7Z9", "KX55 Q7Z9"));
    assertEquals(0L, again.synced(SyncAction.UPDATED), "nothing left to write");

    run(moneyWithCard());
    assertEquals("KX55 Q7Z9", cardFullNumber(), "none in Money keeps the book's");
    run(moneyWithCard().accountNumber(107, "Q7Z9"));
    assertEquals("KX55 Q7Z9", cardFullNumber(), "a file read without whole numbers says nothing");

    run(moneyWithCard().accountNumber(107, "Q7Z8", "KX55 Q7Z8"));
    assertEquals("KX55 Q7Z8", cardFullNumber(), "another number in Money");
    run(moneyWithCard().accountNumber(107, "Q7Z9"));
    assertNull(cardFullNumber(), "a whole number never outlives its last four");
  }

  private String cardFullNumber() {
    byte[] secret =
        bk.dsl()
            .select(ACCOUNT.ACCOUNT_NUMBER_SECRET)
            .from(ACCOUNT)
            .where(ACCOUNT.MNY_ID.eq(107L))
            .fetchSingle()
            .value1();
    return secret == null ? null : AccountNumberEnvelope.open(secret);
  }

  @Test
  void aMarkerAccountImportedBeforeItWasLeftOutIsRemoved() {
    run(moneyWithCard().account(108, "_MoneyRedux", "bank", "2024-01-01", 0));
    ImportResult r = run(moneyWithCard());
    assertEquals(1L, r.synced("account", SyncAction.DELETED));
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT, ACCOUNT.NAME.eq("_MoneyRedux")));
  }

  @Test
  void aNewCardMoneyPaysInFullArrivesWithTheSetting() {
    run(money());
    ImportResult r = run(moneyWithCard().paidInFull(107, -1, "2024-01-31"));
    assertCard(-1L, "statement_balance");
    assertEquals(1L, r.synced("account", SyncAction.INSERTED));
    assertEquals(0L, r.synced("account", SyncAction.UPDATED));
  }

  @Test
  void howTheUserSetACardIsKeptWhateverMoneySays() {
    run(moneyWithCard().paidInFull(107, 28, "2024-02-28"));
    // The user's own choice: the amount on the bill, on a card whose statement closes on the 20th.
    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.STATEMENT_DAY, 20L)
        .setNull(ACCOUNT.PAYMENT_RULE)
        .where(ACCOUNT.MNY_ID.eq(107L))
        .execute();
    run(moneyWithCard().paidInFull(107, 28, "2024-02-28"));
    assertCard(20L, null);
  }

  @Test
  void aCardWithNoClosingDayInMoneyIsCountedOnlyUntilTheUserSetsIt() {
    run(moneyWithCard().paidInFull(107, null, null));
    ImportResult unset = run(moneyWithCard().paidInFull(107, null, null));
    assertEquals(1L, unset.count(ImportCount.CARD_PAID_IN_FULL_NO_STATEMENT_DAY));

    bk.dsl()
        .update(ACCOUNT)
        .set(ACCOUNT.STATEMENT_DAY, 20L)
        .set(ACCOUNT.PAYMENT_RULE, "statement_balance")
        .where(ACCOUNT.MNY_ID.eq(107L))
        .execute();
    ImportResult set = run(moneyWithCard().paidInFull(107, null, null));
    assertEquals(0L, set.count(ImportCount.CARD_PAID_IN_FULL_NO_STATEMENT_DAY));
    assertCard(20L, "statement_balance");
  }

  @Test
  void aCardNoLongerPaidInFullInMoneyKeepsTheSetting() {
    run(moneyWithCard().paidInFull(107, 28, "2024-02-28"));
    run(moneyWithCard());
    assertCard(28L, "statement_balance");
  }

  @Test
  void aKindChangedInMoneyClearsTheAppSettingsItNoLongerAllows() {
    run(money());
    bk.dsl()
        .update(CATEGORY)
        .set(CATEGORY.EXPENSE_TYPE, "necessary")
        .where(CATEGORY.MNY_ID.eq(305L))
        .execute();
    ImportResult r = run(money().set("category", 305, "kind", "income"));
    assertEquals(1L, r.synced("category", SyncAction.UPDATED));
    var cat = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(305L)).fetchOne();
    assertEquals("income", cat.getKind());
    assertNull(cat.getExpenseType());
  }

  @Test
  void aCashLegMovedToANewTransactionInMoneyIsApplied() {
    run(money());
    ImportResult r =
        run(
            money()
                .exec("delete from txn_split where txn_id = 1005")
                .exec("delete from txn where id = 1005")
                .txn(1007, 101, "2024-02-01", -5000)
                .split(1007, 0, null, -5000, null)
                .set("investment_txn", 2001, "transfer_txn_id", 1007L));
    assertEquals(1L, r.synced("txn", SyncAction.INSERTED));
    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(
        id(TXN, 1007),
        bk.dsl()
            .select(TXN_SPLIT.TXN_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.INVESTMENT_TXN_ID.eq(id(TXN, 2001)))
            .fetchOne(TXN_SPLIT.TXN_ID),
        "the cash leg is the new line");
  }

  @Test
  void aCategoryMovedDeeperOnceMoneyDeletesItsSubcategoryIsApplied() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(308, 307L, "CANARY_LEAF", "expense"));
    ImportResult r = run(money().category(307, 302L, "CANARY_MID", "expense"));
    assertEquals(1L, r.synced("category", SyncAction.UPDATED));
    assertEquals(1L, r.synced("category", SyncAction.DELETED));
    var mid = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(307L)).fetchOne();
    assertEquals(id(CATEGORY, 302), mid.getParentId());
    assertEquals(2L, mid.getDepth());
  }

  @Test
  void categoriesThatChangePlacesInMoneyAreApplied() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(308, 307L, "CANARY_LEAF", "expense"));
    // The middle one goes a level down, its subcategory a level up: the subcategory must move
    // first.
    ImportResult r =
        run(
            money()
                .category(307, 302L, "CANARY_MID", "expense")
                .category(308, 301L, "CANARY_LEAF", "expense"));
    assertEquals(2L, r.synced("category", SyncAction.UPDATED));
    var mid = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(307L)).fetchOne();
    var leaf = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(308L)).fetchOne();
    assertEquals(2L, mid.getDepth());
    assertEquals(id(CATEGORY, 301), leaf.getParentId());
    assertEquals(1L, leaf.getDepth());
  }

  @Test
  void categoriesMovedInTheAppGoBackWhereMoneyHasThem() {
    StagingSupplier file =
        () ->
            money()
                .category(307, 301L, "CANARY_X", "expense")
                .category(310, 303L, "CANARY_B", "expense")
                .category(311, 310L, "CANARY_C", "expense");
    run(file.get());
    // In the app: X to the top level, then B and its subcategory under X. Writing X back first
    // would put C below the third level.
    moveCategory(307, null, 0);
    moveCategory(310, id(CATEGORY, 307), 1);

    run(file.get());

    var x = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(307L)).fetchOne();
    var b = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(310L)).fetchOne();
    var c = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(311L)).fetchOne();
    assertEquals(id(CATEGORY, 301), x.getParentId());
    assertEquals(1L, x.getDepth());
    assertEquals(id(CATEGORY, 303), b.getParentId());
    assertEquals(1L, b.getDepth());
    assertEquals(id(CATEGORY, 310), c.getParentId());
    assertEquals(2L, c.getDepth());
  }

  private interface StagingSupplier {
    StagingFixture get();
  }

  private void moveCategory(long mnyId, Long parentId, long depth) {
    bk.dsl()
        .update(CATEGORY)
        .set(CATEGORY.PARENT_ID, parentId)
        .set(CATEGORY.DEPTH, depth)
        .where(CATEGORY.MNY_ID.eq(mnyId))
        .execute();
  }

  @Test
  void theBudgetStartMonthFollowsMoney() {
    run(money());
    assertEquals(7L, bk.dsl().fetchValue(BOOK.BUDGET_START_MONTH));
    run(money().exec("update budget set starts_on = '2024-04-01' where id = 1801"));
    assertEquals(4L, bk.dsl().fetchValue(BOOK.BUDGET_START_MONTH));
  }

  @Test
  void anImportedRowEditedInTheAppAndDeletedInMoneyCountsAsReplaced() {
    run(money());
    bk.dsl()
        .update(TXN)
        .set(TXN.MEMO, "CANARY_APP_MEMO")
        .set(TXN.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(TXN.MNY_ID.eq(1006L))
        .execute();
    ImportResult r =
        run(
            money()
                .exec("delete from txn_split where txn_id = 1006")
                .exec("delete from txn where id = 1006"));
    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS));
    assertEquals(0L, r.synced("txn_split", SyncAction.REPLACED_APP_EDITS));
  }

  // ---- revisions (issue #147) ----

  private long revision(long txnMnyId) {
    return bk.dsl()
        .select(TXN.REVISION)
        .from(TXN)
        .where(TXN.MNY_ID.eq(txnMnyId))
        .fetchOne(TXN.REVISION);
  }

  private long updatedAt(long txnMnyId) {
    return bk.dsl()
        .select(TXN.UPDATED_AT_MS)
        .from(TXN)
        .where(TXN.MNY_ID.eq(txnMnyId))
        .fetchOne(TXN.UPDATED_AT_MS);
  }

  @Test
  void aReimportThatChangesOnlyALineMakesTheHeldVersionStale() {
    run(money());
    long held = revision(1002);
    long heldOther = revision(1006);
    long stamped = updatedAt(1002);

    ImportResult r =
        run(
            money()
                .exec(
                    "update txn_split set memo = 'CANARY_NEW_MEMO'"
                        + " where txn_id = 1002 and split_no = 1"));

    assertEquals(1L, r.synced("txn_split", SyncAction.UPDATED));
    assertEquals(0L, r.synced("txn", SyncAction.UPDATED), "the header is unchanged");
    assertNotEquals(held, revision(1002), "an editor holding the old version is refused");
    assertEquals(stamped, updatedAt(1002), "the header's data did not change");
    assertEquals(heldOther, revision(1006), "a transaction left unchanged keeps its version");
  }

  @Test
  void aReimportThatAddsOrRemovesALineMovesTheVersion() {
    run(money());
    long held = revision(1002);

    run(
        money()
            .exec("update txn_split set amount_cents = -200 where txn_id = 1002 and split_no = 1")
            .split(1002, 2, 302L, -200, null));
    long added = revision(1002);
    assertNotEquals(held, added, "a line added");

    run(money());
    assertNotEquals(added, revision(1002), "a line removed");
  }

  @Test
  void aReimportThatChangesOnlyAClassificationMakesTheHeldVersionStale() {
    run(money());
    long held = revision(1001);
    long heldByLine = revision(1002);
    long heldOther = revision(1006);
    long stamped = updatedAt(1001);

    // Money drops the value of 1001 and that of a line of 1002.
    ImportResult r =
        run(
            money()
                .exec("delete from txn_classification where txn_id = 1001")
                .exec("delete from txn_split_classification where txn_id = 1002"));

    assertEquals(1L, r.synced("txn_classification", SyncAction.DELETED));
    assertEquals(1L, r.synced("split_classification", SyncAction.DELETED));
    long dropped = revision(1001);
    long droppedFromLine = revision(1002);
    assertNotEquals(held, dropped, "the transaction's value");
    assertNotEquals(heldByLine, droppedFromLine, "the line's value");

    // And gives them back.
    r = run(money());

    assertEquals(1L, r.synced("txn_classification", SyncAction.INSERTED));
    assertEquals(1L, r.synced("split_classification", SyncAction.INSERTED));
    assertNotEquals(dropped, revision(1001), "the transaction's value back");
    assertNotEquals(droppedFromLine, revision(1002), "the line's value back");
    assertEquals(stamped, updatedAt(1001), "the header's data did not change");
    assertEquals(heldOther, revision(1006), "a transaction left unchanged keeps its version");
    assertEquals(0L, r.synced(SyncAction.REPLACED_APP_EDITS), "the app edited nothing");
  }

  @Test
  void aTransferSideMarkedChangedByAnEditOfTheOtherSideIsNotCountedAsAnAppEdit() {
    run(money());
    // What the app does on a memo edit of 1003 (TxnStore): this side's data changes and is
    // stamped; the other side's version moves without a stamp.
    bk.dsl()
        .update(TXN)
        .set(TXN.MEMO, "CANARY_APP_MEMO")
        .set(TXN.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(TXN.MNY_ID.eq(1003L))
        .execute();
    long stamped = updatedAt(1004);
    bk.dsl()
        .update(TXN)
        .set(TXN.REVISION, TXN.REVISION.plus(1L))
        .where(TXN.MNY_ID.eq(1004L))
        .execute();
    assertEquals(stamped, updatedAt(1004), "a version move alone stamps nothing");

    ImportResult r = run(money().set("txn", 1004, "memo", "CANARY_MONEY_MEMO"));

    // Money wins on both sides: 1003's memo goes back, 1004's changes.
    assertEquals(2L, r.synced("txn", SyncAction.UPDATED));
    assertEquals(
        1L,
        r.synced("txn", SyncAction.REPLACED_APP_EDITS),
        "only the side the app edited counts, not the side whose version it moved");
  }

  @Test
  void aRemovedClassificationOfATransactionMoneyDeletesCountsAsReplacedOnce() {
    run(money());
    // The app removes the value of 1001: no row is left, so the header is stamped (issue #626).
    bk.dsl()
        .deleteFrom(TXN_CLASSIFICATION)
        .where(TXN_CLASSIFICATION.TXN_ID.eq(id(TXN, 1001)))
        .execute();
    bk.dsl()
        .update(TXN)
        .set(TXN.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(TXN.MNY_ID.eq(1001L))
        .execute();

    ImportResult r =
        run(
            money()
                .exec("delete from txn_classification where txn_id = 1001")
                .exec("delete from txn_split where txn_id = 1001")
                .exec("delete from txn where id = 1001"));

    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS), "the removal, on its header");
    assertEquals(1L, r.synced(SyncAction.REPLACED_APP_EDITS), "counted once");
  }

  @Test
  void aLineOnlyEditOfATransactionMoneyDeletesCountsAsReplacedOnce() {
    run(money());
    // The app edits only a line of 1002: the line is stamped, its header is not (issue #147).
    bk.dsl()
        .update(TXN_SPLIT)
        .set(TXN_SPLIT.MEMO, "CANARY_APP_MEMO")
        .set(TXN_SPLIT.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1002)).and(TXN_SPLIT.LINE_NO.eq(0L)))
        .execute();
    bk.dsl()
        .update(TXN)
        .set(TXN.REVISION, TXN.REVISION.plus(1L))
        .where(TXN.MNY_ID.eq(1002L))
        .execute();

    ImportResult r =
        run(
            money()
                .exec("delete from txn_split_classification where txn_id = 1002")
                .exec("delete from txn_split where txn_id = 1002")
                .exec("delete from txn where id = 1002"));

    assertEquals(1L, r.synced("txn", SyncAction.DELETED));
    assertEquals(1L, r.synced("txn", SyncAction.REPLACED_APP_EDITS), "the edit, on its header");
    assertEquals(1L, r.synced(SyncAction.REPLACED_APP_EDITS), "counted once");
  }

  /**
   * Makes the imported line of 1006 a transfer to the account with this id, as the app does: a new
   * transaction there, of {@code lines} lines, the first the other side.
   */
  private long appTransferFrom1006(long accountId, int lines) {
    long line =
        bk.dsl()
            .select(TXN_SPLIT.ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1006)))
            .fetchOne(TXN_SPLIT.ID);
    long other = appTxn(accountId, null, null, 100);
    for (int i = 1; i < lines; i++) {
      bk.dsl()
          .insertInto(TXN_SPLIT)
          .set(TXN_SPLIT.UID, Uid.next())
          .set(TXN_SPLIT.TXN_ID, other)
          .set(TXN_SPLIT.LINE_NO, (long) i)
          .set(TXN_SPLIT.AMOUNT_CENTS, 0L)
          .execute();
    }
    bk.dsl()
        .update(TXN_SPLIT)
        .set(TXN_SPLIT.TRANSFER_SPLIT_ID, line)
        .where(TXN_SPLIT.TXN_ID.eq(other).and(TXN_SPLIT.LINE_NO.eq(0L)))
        .execute();
    long otherLine =
        bk.dsl()
            .select(TXN_SPLIT.ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(other).and(TXN_SPLIT.LINE_NO.eq(0L)))
            .fetchOne(TXN_SPLIT.ID);
    bk.dsl()
        .update(TXN_SPLIT)
        .setNull(TXN_SPLIT.CATEGORY_ID)
        .set(TXN_SPLIT.TRANSFER_SPLIT_ID, otherLine)
        .set(TXN_SPLIT.UPDATED_AT_MS, lastFinish() + 1_000)
        .where(TXN_SPLIT.ID.eq(line))
        .execute();
    return other;
  }

  @Test
  void aTransferTheAppMadeFromAnImportedLineIsUndoneWithItsOtherSide() {
    run(money());
    long savings = balance(104);
    long other = appTransferFrom1006(id(ACCOUNT, 104), 1);

    ImportResult r = runConfirming(1, money());

    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.ID.eq(other)), "the app's other side goes");
    var line = bk.dsl().selectFrom(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1006))).fetchOne();
    assertNull(line.getTransferSplitId());
    assertEquals(id(CATEGORY, 301), line.getCategoryId());
    assertEquals(1L, r.synced("txn_split", SyncAction.UPDATED));
    assertEquals(1L, r.synced("txn", SyncAction.APP_REMOVED), "the other side");
    assertEquals(1L, r.synced(SyncAction.REPLACED_APP_EDITS), "one edit, counted once");
    assertEquals(savings, balance(104));
  }

  @Test
  void aTransferTheAppMadeThatMoneyGivesAnotherPartnerIsRelinked() {
    run(money());
    long other = appTransferFrom1006(id(ACCOUNT, 104), 1);
    ImportResult r =
        runConfirming(
            1,
            money()
                .exec("delete from txn_split where txn_id = 1006")
                .txn(1012, 104, "2024-02-03", 100)
                .transfer(1006, 1012));
    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.ID.eq(other)), "the app's other side goes");
    Long linked =
        bk.dsl()
            .select(TXN_SPLIT.TRANSFER_SPLIT_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1006)))
            .fetchOne(TXN_SPLIT.TRANSFER_SPLIT_ID);
    assertEquals(
        id(TXN, 1012),
        bk.dsl()
            .select(TXN_SPLIT.TXN_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.ID.eq(linked))
            .fetchOne(TXN_SPLIT.TXN_ID),
        "Money's partner");
    assertEquals(1L, r.synced("txn", SyncAction.INSERTED));
  }

  @Test
  void anExpenseTypeTheCategoryCascadeClearsComesBackWhenMoneyMovesTheSubcategory() {
    run(money().category(307, 305L, "CANARY_MID", "expense"));
    bk.dsl()
        .update(CATEGORY)
        .set(CATEGORY.EXPENSE_TYPE, "necessary")
        .where(CATEGORY.MNY_ID.eq(307L))
        .execute();
    // 305 becomes income; its subcategory moves under the expense category 301.
    run(
        money()
            .set("category", 305, "kind", "income")
            .category(307, 301L, "CANARY_MID", "expense"));
    var mid = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(307L)).fetchOne();
    assertEquals(id(CATEGORY, 301), mid.getParentId());
    assertEquals("necessary", mid.getExpenseType());
  }

  @Test
  void aTransferTheAppMadeToATransactionOfMoreLinesInMoneysAccountGoesWhole() {
    run(money());
    long savings = balance(104);
    long other = appTransferFrom1006(id(ACCOUNT, 104), 2);
    runConfirming(1, money());
    assertEquals(0, count(TXN, other));
    assertEquals(savings, balance(104));
  }

  @Test
  void aTransferTheAppMadeToATransactionOfMoreLinesInAnAppAccountLosesOnlyItsLine() {
    run(money());
    long other = appTransferFrom1006(appAccount("CANARY_APP_ACCOUNT", "cash"), 2);
    ImportResult r = runConfirming(1, money());
    assertEquals(1L, r.synced("txn_split", SyncAction.APP_REMOVED));
    var kept = bk.dsl().selectFrom(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(other)).fetchSingle();
    assertEquals(1L, kept.getLineNo());
    assertNull(kept.getTransferSplitId());
    var line = bk.dsl().selectFrom(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1006))).fetchOne();
    assertNull(line.getTransferSplitId());
    assertEquals(id(CATEGORY, 301), line.getCategoryId());
  }

  @Test
  void aCategoryKindChangedInMoneyOverASubcategoryMadeInTheAppStops() {
    run(money());
    bk.dsl()
        .insertInto(CATEGORY)
        .set(CATEGORY.UID, Uid.next())
        .set(CATEGORY.PARENT_ID, id(CATEGORY, 305))
        .set(CATEGORY.DEPTH, 1L)
        .set(CATEGORY.KIND, "expense")
        .set(CATEGORY.NAME, "CANARY_APP_SUBCAT")
        .execute();
    assertStops(
        ImportException.Reason.APP_ROW_CONFLICT, money().set("category", 305, "kind", "income"));
    assertTrue(bk.logged().contains("mny_id=305"));
  }

  // ---- subcategories that no longer fit (issue 413) ----

  /**
   * An expense category made in the app under this one, used by a transaction in an app account.
   */
  private long usedAppCategory(long accountId, Long parentId, String name) {
    long category = appCategory(parentId, name);
    appTxn(accountId, null, category, -50);
    return category;
  }

  private void assertUnder(long category, Long parentId, long depth, String name) {
    var c = categoryOf(category);
    assertEquals(parentId, c.getParentId());
    assertEquals(depth, c.getDepth());
    assertEquals(name, c.getName());
  }

  @Test
  void anAppSubcategoryMoneysMoveWouldPutTooDeepMovesUpBesideItsOldParent() {
    run(money().category(307, 301L, "CANARY_MID", "expense"));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long sub = usedAppCategory(account, id(CATEGORY, 307), "CANARY_APP_SUB");

    ImportResult r = run(money().category(307, 302L, "CANARY_MID", "expense"));

    assertUnder(sub, id(CATEGORY, 302), 2L, "CANARY_APP_SUB");
    assertEquals(2L, categoryOf(id(CATEGORY, 307)).getDepth());
    assertEquals(2L, r.synced("category", SyncAction.UPDATED));
    assertEquals(0L, r.synced(SyncAction.APP_REMOVED));
  }

  @Test
  void onlyTheSubcategoriesThatNoLongerFitMoveUp() {
    run(money());
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long sub = usedAppCategory(account, id(CATEGORY, 303), "CANARY_APP_SUB");
    long leaf = usedAppCategory(account, sub, "CANARY_APP_LEAF");

    run(money().set("category", 303, "parent_id", 301L));

    assertUnder(sub, id(CATEGORY, 303), 2L, "CANARY_APP_SUB");
    assertUnder(leaf, id(CATEGORY, 303), 2L, "CANARY_APP_LEAF");
  }

  @Test
  void aWholeAppSubtreeMovesUpWhenNoneOfItFits() {
    run(money());
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long sub = usedAppCategory(account, id(CATEGORY, 303), "CANARY_APP_SUB");
    long leaf = usedAppCategory(account, sub, "CANARY_APP_LEAF");

    run(money().set("category", 303, "parent_id", 302L));

    assertUnder(sub, id(CATEGORY, 302), 2L, "CANARY_APP_SUB");
    assertUnder(leaf, id(CATEGORY, 302), 2L, "CANARY_APP_LEAF");
  }

  @Test
  void anAppSubcategoryUnderAMoneyCategoryMovedUpInTheAppStillFits() {
    StagingSupplier file = () -> money().category(307, 302L, "CANARY_MID", "expense");
    run(file.get());
    moveCategory(307, null, 0);
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long sub = usedAppCategory(account, id(CATEGORY, 307), "CANARY_APP_SUB");

    run(file.get());

    assertUnder(sub, id(CATEGORY, 302), 2L, "CANARY_APP_SUB");
    assertEquals(2L, categoryOf(id(CATEGORY, 307)).getDepth());
  }

  @Test
  void anAppSubcategoryThatMovesUpOntoTheSameNameIsMerged() {
    StagingSupplier file = () -> money().category(308, 302L, "CANARY_SAME", "expense");
    run(file.get().category(307, 301L, "CANARY_MID", "expense"));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long sub = appCategory(id(CATEGORY, 307), "Canary_Same");
    long txn = appTxn(account, null, sub, -50);
    StagingFixture moved = file.get().category(307, 302L, "CANARY_MID", "expense");
    long removals = refusedRemoval(moved).total();

    runConfirming(removals, moved);

    assertEquals(1L, removals);
    assertFalse(bk.dsl().fetchExists(CATEGORY, CATEGORY.ID.eq(sub)));
    assertEquals(id(CATEGORY, 308), lineCategory(txn));
  }

  @Test
  void namesThatDifferInTheCaseOfAnAccentedLetterAreNotMerged() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(308, 302L, "CANARY_\u00e9", "expense"));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long sub = usedAppCategory(account, id(CATEGORY, 307), "CANARY_\u00c9");

    run(
        money()
            .category(307, 302L, "CANARY_MID", "expense")
            .category(308, 302L, "CANARY_\u00e9", "expense"));

    assertUnder(sub, id(CATEGORY, 302), 2L, "CANARY_\u00c9");
  }

  @Test
  void anUnusedAppSubcategoryThatNoLongerFitsIsRemovedOnceConfirmed() {
    run(money().category(307, 301L, "CANARY_MID", "expense"));
    long sub = appCategory(id(CATEGORY, 307), "CANARY_APP_SUB");
    StagingFixture moved = money().category(307, 302L, "CANARY_MID", "expense");
    assertEquals(1L, refusedRemoval(moved).total());

    runConfirming(1, moved);

    assertFalse(bk.dsl().fetchExists(CATEGORY, CATEGORY.ID.eq(sub)));
  }

  @Test
  void aCategoryGoneFromMoneyAndStillUsedMovesUpAndIsHidden() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(308, 307L, "CANARY_LEAF", "expense"));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    long leaf = id(CATEGORY, 308);
    appTxn(account, null, leaf, -50);

    run(money().category(307, 302L, "CANARY_MID", "expense"));

    assertUnder(leaf, id(CATEGORY, 302), 2L, "CANARY_LEAF");
    assertEquals(1L, categoryOf(leaf).getIsHidden());
  }

  @Test
  void aGoneCategoryCannotMoveUpOntoTheNameOfAnother() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(308, 307L, "CANARY_LEAF", "expense"));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    appTxn(account, null, id(CATEGORY, 308), -50);

    assertStops(
        ImportException.Reason.HIDDEN_NAME_TAKEN,
        money()
            .category(307, 302L, "CANARY_MID", "expense")
            .category(309, 302L, "CANARY_LEAF", "expense"));
  }

  @Test
  void anAppSubcategoryIsMergedIntoAGoneOneOfItsNameThatStays() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(309, 302L, "CANARY_SAME", "expense"));
    long account = appAccount("CANARY_APP_ACCOUNT", "cash");
    appTxn(account, null, id(CATEGORY, 309), -50);
    long sub = appCategory(id(CATEGORY, 307), "Canary_Same");
    long txn = appTxn(account, null, sub, -50);
    StagingFixture moved = money().category(307, 302L, "CANARY_MID", "expense");

    runConfirming(1, moved);

    assertFalse(bk.dsl().fetchExists(CATEGORY, CATEGORY.ID.eq(sub)));
    assertEquals(id(CATEGORY, 309), lineCategory(txn));
    assertUnder(id(CATEGORY, 309), id(CATEGORY, 302), 2L, "CANARY_SAME");
    assertEquals(1L, categoryOf(id(CATEGORY, 309)).getIsHidden());
  }

  @Test
  void aGoneCategoryUsedOnlyByAnUnusedPayeeIsDeletedWhateverItsName() {
    run(
        money()
            .category(307, 301L, "CANARY_MID", "expense")
            .category(308, 307L, "CANARY_LEAF", "expense"));
    long leaf = id(CATEGORY, 308);
    bk.dsl()
        .update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, leaf)
        .where(PAYEE.ID.eq(appPayee("CANARY_APP_PAYEE")))
        .execute();
    bk.dsl().update(CATEGORY).set(CATEGORY.IS_HIDDEN, 1L).where(CATEGORY.ID.eq(leaf)).execute();

    runConfirming(
        1,
        money()
            .category(307, 302L, "CANARY_MID", "expense")
            .category(309, 302L, "CANARY_LEAF", "expense"));

    assertFalse(bk.dsl().fetchExists(CATEGORY, CATEGORY.ID.eq(leaf)));
  }

  // ---- bill links (staging 9) ----

  /** The Money file with txn 1001 entered from schedule 901 for its 2024-01-15 occurrence. */
  private StagingFixture moneyWithBillLink() {
    return money()
        .set("txn", 1001, "schedule_id", 901L)
        .set("txn", 1001, "schedule_occurrence_on", "2024-01-15");
  }

  @Test
  void reimportFillsALinkTheBooksTxnLacks() {
    run(moneyWithBillLink());
    // A book imported before bill links existed.
    bk.dsl()
        .update(TXN)
        .setNull(TXN.SCHEDULE_ID)
        .setNull(TXN.SCHEDULE_OCCURRENCE_ON)
        .where(TXN.MNY_ID.eq(1001L))
        .execute();

    ImportResult r = run(moneyWithBillLink());

    var t = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchSingle();
    assertEquals(id(SCHEDULE, 901), t.getScheduleId());
    assertEquals("2024-01-15", t.getScheduleOccurrenceOn());
    assertEquals(1L, r.synced("txn", SyncAction.UPDATED));
  }

  @Test
  void reimportKeepsALinkTheBookAlreadyHas() {
    run(moneyWithBillLink());
    long scheduleId = id(SCHEDULE, 901);
    bk.dsl()
        .update(TXN)
        .set(TXN.SCHEDULE_OCCURRENCE_ON, "2024-02-15")
        .where(TXN.MNY_ID.eq(1001L))
        .execute();

    ImportResult r = run(moneyWithBillLink());

    var t = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchSingle();
    assertEquals(scheduleId, t.getScheduleId());
    assertEquals("2024-02-15", t.getScheduleOccurrenceOn());
    assertEquals(0L, r.synced("txn", SyncAction.UPDATED));
  }

  @Test
  void reimportKeepsALinkTheAppMadeWhereMoneyHasNone() {
    run(money());
    bk.dsl()
        .update(TXN)
        .set(TXN.SCHEDULE_ID, id(SCHEDULE, 901))
        .set(TXN.SCHEDULE_OCCURRENCE_ON, "2024-02-03")
        .where(TXN.MNY_ID.eq(1006L))
        .execute();

    ImportResult r = run(money());

    var t = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1006L)).fetchSingle();
    assertEquals(id(SCHEDULE, 901), t.getScheduleId());
    assertEquals("2024-02-03", t.getScheduleOccurrenceOn());
    assertEquals(0L, r.synced("txn", SyncAction.UPDATED));
  }

  @Test
  void aNewLinkedPaymentInMoneyIsInsertedWithItsLink() {
    run(money());

    ImportResult r =
        run(
            money()
                .txn(1011, 101, "2024-02-15", -20_000)
                .split(1011, 0, null, -20_000, null)
                .set("txn", 1011, "schedule_id", 901L)
                .set("txn", 1011, "schedule_occurrence_on", "2024-02-15"));

    assertEquals(1L, r.synced("txn", SyncAction.INSERTED));
    var t = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1011L)).fetchSingle();
    assertEquals(id(SCHEDULE, 901), t.getScheduleId());
    assertEquals("2024-02-15", t.getScheduleOccurrenceOn());
  }

  @Test
  void scheduleGoneFromMoneyIsDeletedAndLeavesTheTxnUnlinkedButDated() {
    run(moneyWithBillLink());

    run(
        money()
            .exec("delete from schedule_split where schedule_id = 901")
            .exec("delete from schedule where id = 901"));

    assertEquals(0, bk.dsl().fetchCount(SCHEDULE, SCHEDULE.MNY_ID.eq(901L)));
    var t = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchSingle();
    assertNull(t.getScheduleId());
    assertEquals("2024-01-15", t.getScheduleOccurrenceOn());
  }

  /** The next occurrence the schedule from Money 901 offers to enter. */
  private String nextToEnter() {
    String schedule = uid(SCHEDULE, 901);
    ScheduleStore.Loaded loaded =
        ScheduleStore.active(bk.dsl()).stream()
            .filter(l -> l.uid().equals(schedule))
            .findFirst()
            .orElseThrow();
    return Occurrences.advance(loaded.plan()).occurrenceOn().toString();
  }

  /** What entering schedule 901's 2024-02-15 occurrence in the app writes, in {@code account}. */
  private long enterInApp(long account) {
    long txn = appTxn(account, null, id(CATEGORY, 301), -20_000);
    bk.dsl()
        .update(TXN)
        .set(TXN.POSTED_ON, "2024-02-15")
        .set(TXN.SCHEDULE_ID, id(SCHEDULE, 901))
        .set(TXN.SCHEDULE_OCCURRENCE_ON, "2024-02-15")
        .where(TXN.ID.eq(txn))
        .execute();
    bk.dsl()
        .update(SCHEDULE)
        .set(SCHEDULE.NEXT_DUE_ON, "2024-03-15")
        .set(SCHEDULE.OCCURRENCES_DONE, 1L)
        .where(SCHEDULE.MNY_ID.eq(901L))
        .execute();
    return txn;
  }

  private int entriesOf901(String occurrenceOn) {
    return bk.dsl()
        .fetchCount(
            TXN,
            TXN.SCHEDULE_ID.eq(id(SCHEDULE, 901)).and(TXN.SCHEDULE_OCCURRENCE_ON.eq(occurrenceOn)));
  }

  @Test
  void aBillEnteredInTheAppInMoneysAccountGoesAndItsDateComesBack() {
    run(money());
    long txn = enterInApp(id(ACCOUNT, 101));
    assertEquals("2024-03-15", nextToEnter());

    runConfirming(1, money());

    assertEquals(0, count(TXN, txn));
    assertEquals(0, entriesOf901("2024-02-15"));
    var schedule = bk.dsl().selectFrom(SCHEDULE).where(SCHEDULE.MNY_ID.eq(901L)).fetchSingle();
    assertEquals("2024-02-15", schedule.getNextDueOn());
    assertEquals("2024-02-15", nextToEnter());
  }

  @Test
  void anEntryKeptInAnAppAccountIsNotOfferedAgainWhenItsDateComesBack() {
    run(money());
    long own = appAccount("CANARY_APP_ACCOUNT", "bank");
    bk.dsl()
        .update(SCHEDULE)
        .set(SCHEDULE.ACCOUNT_ID, own)
        .where(SCHEDULE.MNY_ID.eq(901L))
        .execute();
    long txn = enterInApp(own);

    run(money());

    var schedule = bk.dsl().selectFrom(SCHEDULE).where(SCHEDULE.MNY_ID.eq(901L)).fetchSingle();
    assertEquals(id(ACCOUNT, 101), schedule.getAccountId());
    assertEquals("2024-02-15", schedule.getNextDueOn());
    var t = bk.dsl().selectFrom(TXN).where(TXN.ID.eq(txn)).fetchSingle();
    assertEquals(own, t.getAccountId());
    assertEquals(id(SCHEDULE, 901), t.getScheduleId());
    assertEquals("2024-02-15", t.getScheduleOccurrenceOn());
    assertEquals(1, entriesOf901("2024-02-15"));
    assertEquals("2024-03-15", nextToEnter());
  }

  // ---- refusals and failures ----

  @Test
  void anotherMoneyFileIsRefused() {
    run(money());
    assertStops(ImportException.Reason.DIFFERENT_FILE, otherFile());
  }

  @Test
  void aBookWithNoRecordedIdentityIsRefused() {
    run(money());
    bk.dsl().update(BOOK).setNull(BOOK.MNY_IDENTITY).setNull(BOOK.MNY_FILE_IDENTITY).execute();
    assertStops(ImportException.Reason.BOOK_IDENTITY_MISSING, money());
  }

  // ---- adopting the identity (issue #109) ----

  private String bookIdentity() {
    return bk.dsl().select(BOOK.MNY_IDENTITY).from(BOOK).fetchOne(BOOK.MNY_IDENTITY);
  }

  private ImportResult runConfirmed(StagingFixture fx) {
    return MnyImport.run(bk.book, fx.path(), true, bk.log);
  }

  @Test
  void aConfirmedOwnFileAdoptsTheIdentityThenReimportsNormally() {
    run(money());
    bk.dsl().update(BOOK).setNull(BOOK.MNY_IDENTITY).setNull(BOOK.MNY_FILE_IDENTITY).execute();

    ImportResult adopted = runConfirmed(money().set("txn", 1001, "memo", "CANARY_CHANGED"));

    assertTrue(adopted.identityAdopted());
    assertEquals(StagingFixture.IDENTITY, bookIdentity());
    assertEquals(
        "CANARY_CHANGED",
        bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchOne().getMemo());
    assertEquals(1, adopted.synced("txn", SyncAction.UPDATED));
    assertEquals(1, countsJson(adopted.importRunId(), "$.identity_adopted"));
    assertTrue(bk.logged().contains("event=import.identity_adopted"));

    // From now on the book is re-imported as any other, with no confirmation.
    ImportResult again = run(money().set("txn", 1001, "memo", "CANARY_AGAIN"));
    assertFalse(again.identityAdopted());
    assertEquals(0, countsJson(again.importRunId(), "$.identity_adopted"));
    assertEquals(1, again.synced("txn", SyncAction.UPDATED));
    assertEquals(StagingFixture.IDENTITY, bookIdentity());
  }

  @Test
  void withoutConfirmationABookWithNoIdentityIsStillRefused() {
    run(money());
    bk.dsl().update(BOOK).setNull(BOOK.MNY_IDENTITY).setNull(BOOK.MNY_FILE_IDENTITY).execute();
    assertStops(ImportException.Reason.BOOK_IDENTITY_MISSING, money(), false);
    assertNull(bookIdentity());
  }

  @Test
  void aConfirmedReimportThatFailsAdoptsNothing() {
    run(money());
    bk.dsl().update(BOOK).setNull(BOOK.MNY_IDENTITY).setNull(BOOK.MNY_FILE_IDENTITY).execute();
    // A split line that does not add up to its transaction: the fresh import's checks stop it.
    assertStops(
        ImportException.Reason.CHECK_FAILED,
        money().exec("update txn_split set amount_cents = -1 where txn_id = 1001"),
        true);
    assertNull(bookIdentity());
    assertFalse(bk.logged().contains("event=import.identity_adopted"));
  }

  @Test
  void aConfirmedReimportThatFailsInTheBookAdoptsNothing() {
    run(money());
    bk.dsl().update(BOOK).setNull(BOOK.MNY_IDENTITY).setNull(BOOK.MNY_FILE_IDENTITY).execute();
    // An account made in the app with the name Money gives an imported one: the write fails.
    bk.dsl()
        .insertInto(ACCOUNT)
        .set(ACCOUNT.UID, Uid.next())
        .set(ACCOUNT.NAME, "CANARY_LATER")
        .set(ACCOUNT.KIND, "cash")
        .set(ACCOUNT.CURRENCY_CODE, "AUD")
        .set(ACCOUNT.OPENED_ON, "2024-01-01")
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
        .execute();
    assertStops(
        ImportException.Reason.WRITE_FAILED,
        money().set("account", 105, "name", "CANARY_LATER"),
        true);
    assertNull(bookIdentity());
  }

  @Test
  void confirmationNeverReadoptsABookThatKnowsItsFile() {
    run(money());
    assertStops(ImportException.Reason.DIFFERENT_FILE, otherFile(), true);
    assertEquals(StagingFixture.IDENTITY, bookIdentity());

    // Its own file, confirmed or not, is an ordinary re-import: nothing is adopted.
    ImportResult r = runConfirmed(money());
    assertFalse(r.identityAdopted());
    assertEquals(0, countsJson(r.importRunId(), "$.identity_adopted"));
    assertFalse(bk.logged().contains("event=import.identity_adopted"));
    assertEquals(StagingFixture.IDENTITY, bookIdentity());
  }

  // ---- a salt that Money replaced ----

  private static final String OTHER = "f".repeat(64);

  /** A file with another salt and another id than the book's. */
  private StagingFixture otherFile() {
    return newSalt().setMeta("source_file_id", OTHER);
  }

  /** The book's own file after Money replaced the salt in its header. */
  private StagingFixture newSalt() {
    return money().setMeta("source_identity", OTHER);
  }

  /** Every transaction on a day that the book does not have it on. */
  private static StagingFixture otherTxns(StagingFixture fx) {
    return fx.exec("update txn set posted_on = date(posted_on, '-1 day')");
  }

  private String bookFileId() {
    return bk.dsl().select(BOOK.MNY_FILE_IDENTITY).from(BOOK).fetchOne(BOOK.MNY_FILE_IDENTITY);
  }

  /** As a book imported before Money's id for the file was recorded. */
  private void forgetFileId() {
    bk.dsl().update(BOOK).setNull(BOOK.MNY_FILE_IDENTITY).execute();
  }

  @Test
  void theFilesOwnIdIsEnoughWhenMoneyReplacedTheSalt() {
    run(money());
    assertEquals(StagingFixture.FILE_ID, bookFileId());

    ImportResult r = run(newSalt().set("txn", 1001, "memo", "CANARY_CHANGED"));

    assertFalse(r.identityAdopted());
    assertEquals(1, r.synced("txn", SyncAction.UPDATED));
    assertEquals(OTHER, bookIdentity());
    assertEquals(StagingFixture.FILE_ID, bookFileId());
  }

  @Test
  void theSameSaltRecordsTheFilesOwnId() {
    run(money());
    forgetFileId();
    assertFalse(run(money()).identityAdopted());
    assertEquals(StagingFixture.FILE_ID, bookFileId());
  }

  @Test
  void aFileWithNoIdOfItsOwnKeepsTheRecordedOne() {
    run(money());
    run(money().exec("delete from meta where key = 'source_file_id'"));
    assertEquals(StagingFixture.FILE_ID, bookFileId());
  }

  @Test
  void aReplacedSaltNeedsConfirmingInABookWithNoFileId() {
    run(money());
    forgetFileId();
    assertStops(ImportException.Reason.BOOK_IDENTITY_MISSING, newSalt());

    assertTrue(runConfirmed(newSalt()).identityAdopted());
    assertEquals(OTHER, bookIdentity());
    assertEquals(StagingFixture.FILE_ID, bookFileId());
    assertFalse(run(newSalt()).identityAdopted());
  }

  @Test
  void aReplacedSaltWithNoFileIdAnywhereIsRefused() {
    run(money());
    forgetFileId();
    assertStops(
        ImportException.Reason.DIFFERENT_FILE,
        newSalt().exec("delete from meta where key = 'source_file_id'"),
        true);
  }

  @Test
  void anotherFilesTransactionsAreRefusedEvenWhenConfirmed() {
    run(money());
    // By the file's id, should Money ever give two files the same one.
    assertStops(ImportException.Reason.DIFFERENT_FILE, otherTxns(newSalt()));
    forgetFileId();
    assertStops(ImportException.Reason.DIFFERENT_FILE, otherTxns(newSalt()), true);
    assertNull(bookFileId());
    assertEquals(StagingFixture.IDENTITY, bookIdentity());
  }

  @Test
  void investmentsAreComparedByTheirTotals() {
    // So many that they alone would be half of the book's transactions.
    run(withBuys(money(), 5000, 10_000_000L));
    assertStops(
        ImportException.Reason.DIFFERENT_FILE,
        withBuys(otherTxns(newSalt()), 10_000, 20_000_000L),
        true);
    // The same investments are enough, whatever else changed.
    assertFalse(run(withBuys(otherTxns(newSalt()), 5000, 10_000_000L)).identityAdopted());
  }

  private static StagingFixture withBuys(StagingFixture fx, long cents, long quantityE6) {
    for (long id = 2101; id <= 2120; id++) {
      fx.inv(id, 102, "2024-02-05", 501L, 1, cents, quantityE6, 5_000_000L);
    }
    return fx.exec("update holding set quantity_e6 = quantity_e6 + ?", 20 * quantityE6);
  }

  @Test
  void confirmationOnAFirstImportAdoptsNothing() {
    ImportResult r = runConfirmed(money());
    assertFalse(r.reimport());
    assertFalse(r.identityAdopted());
    assertEquals(StagingFixture.IDENTITY, bookIdentity());
    assertFalse(bk.logged().contains("event=import.identity_adopted"));
  }

  @Test
  void aStagingFileWithoutAnIdentityIsRefused() {
    run(money());
    assertStops(
        ImportException.Reason.SOURCE_IDENTITY_MISSING,
        money().exec("delete from meta where key = 'source_identity'"));
  }

  @Test
  void aReimportThatFailsPartWayChangesNothing() {
    run(money());
    // An account made in the app with the name Money later gives an imported one.
    bk.dsl()
        .insertInto(ACCOUNT)
        .set(ACCOUNT.UID, Uid.next())
        .set(ACCOUNT.NAME, "CANARY_LATER")
        .set(ACCOUNT.KIND, "cash")
        .set(ACCOUNT.CURRENCY_CODE, "AUD")
        .set(ACCOUNT.OPENED_ON, "2024-01-01")
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
        .execute();
    assertStops(
        ImportException.Reason.WRITE_FAILED,
        money()
            .set("institution", 801, "name", "CANARY_INST_RENAMED")
            .set("txn", 1001, "memo", "CANARY_CHANGED")
            .set("account", 105, "name", "CANARY_LATER"));
    assertNotEquals(
        "CANARY_CHANGED",
        bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(1001L)).fetchOne().getMemo());
  }

  /** A log that runs the import out of memory at the first line with this event. */
  private static Log outOfMemoryAt(String event) {
    return Log.consoleOnly(
        new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8) {
          @Override
          public void println(String line) {
            if (line.contains("event=" + event + " ")) {
              throw new OutOfMemoryError("CANARY_MESSAGE");
            }
          }
        });
  }

  private void assertOutOfMemory(StagingFixture fx) {
    Map<String, List<Map<String, Object>>> before = snapshot();
    Path staging = fx.path();
    ImportException e =
        assertThrows(
            ImportException.class,
            () -> MnyImport.run(bk.book, staging, outOfMemoryAt("import.check_failed")));
    assertEquals(ImportException.Reason.OUT_OF_MEMORY, e.reason());
    assertEquals(before, snapshot(), "the book is unchanged");
  }

  @Test
  void runningOutOfMemoryIsReportedAsThatAndChangesNothing() {
    // Each stops at a check, whose log line is where the memory runs out. A first import:
    StagingFixture unbalanced = money().exec("update txn_split set amount_cents = -1");
    assertOutOfMemory(unbalanced);

    // A re-import, once it has written to the book: Money drops an account the app still uses.
    run(moneyWithUnusedSecurity());
    useInAppAccount(105);
    assertOutOfMemory(moneyWithUnusedSecurity().exec("delete from account where id = 105"));
  }

  @Test
  void aReimportThatFailsMoneysOwnChecksChangesNothing() {
    run(money());
    // A split line that does not add up to its transaction: the fresh import's checks stop it.
    assertStops(
        ImportException.Reason.CHECK_FAILED,
        money().exec("update txn_split set amount_cents = -1 where txn_id = 1001"));
  }

  // ---- snapshot order (issue #110, docs/schema-design.md D15b) ----

  private static final Instant SAVED = Instant.parse(StagingFixture.SAVED_AT);
  private static final Instant EXTRACTED = Instant.parse(StagingFixture.EXTRACTED_AT);

  /** A Money file saved {@code seconds} after the fixture's default save, extracted well after. */
  private StagingFixture savedAt(long seconds) {
    return money()
        .setMeta("source_mtime", SAVED.plusSeconds(seconds).toString())
        .setMeta("extracted_at", EXTRACTED.plusSeconds(3600).toString());
  }

  private Long lastSavedMs() {
    return bk.dsl()
        .select(IMPORT_RUN.SOURCE_SAVED_AT_MS)
        .from(IMPORT_RUN)
        .orderBy(IMPORT_RUN.ID.desc())
        .limit(1)
        .fetchOne(IMPORT_RUN.SOURCE_SAVED_AT_MS);
  }

  private int doneRuns() {
    return bk.dsl().fetchCount(IMPORT_RUN, IMPORT_RUN.STATUS.eq("done"));
  }

  private void assertOlderRefused(StagingFixture fx) {
    Map<String, List<Map<String, Object>>> before = snapshot();
    int runs = doneRuns();
    Path staging = fx.path();
    ImportException e =
        assertThrows(
            ImportException.class,
            () -> MnyImport.run(bk.book, staging, MnyImport.Confirmed.NONE, bk.log));
    assertEquals(ImportException.Reason.SOURCE_OLDER, e.reason());
    assertEquals(before, snapshot(), "the book is unchanged");
    assertEquals(runs, doneRuns(), "no new done run");
  }

  @Test
  void theFirstImportRecordsTheSavedAndExtractedTimesOnTheRun() {
    run(money());
    var r = bk.dsl().selectFrom(IMPORT_RUN).orderBy(IMPORT_RUN.ID.desc()).limit(1).fetchOne();
    assertEquals(SAVED.toEpochMilli(), r.getSourceSavedAtMs());
    assertEquals(EXTRACTED.toEpochMilli(), r.getSourceExtractedAtMs());
  }

  @Test
  void aReimportOfANewerSaveIsAcceptedAndRecordsItsTimes() {
    run(money());
    run(savedAt(60));
    var r = bk.dsl().selectFrom(IMPORT_RUN).orderBy(IMPORT_RUN.ID.desc()).limit(1).fetchOne();
    assertEquals(SAVED.plusSeconds(60).toEpochMilli(), r.getSourceSavedAtMs());
    assertEquals(EXTRACTED.plusSeconds(3600).toEpochMilli(), r.getSourceExtractedAtMs());
  }

  @Test
  void aReimportOfTheSameSaveTimeIsAccepted() {
    run(money());
    assertTrue(run(money()).reimport());
    assertEquals(2, doneRuns());
  }

  @Test
  void aReimportOfAnOlderSaveIsRefusedAndChangesNothing() {
    run(money());
    assertOlderRefused(savedAt(-1));
  }

  @Test
  void aConfirmedOlderReimportIsAcceptedAndLaterReimportsAreComparedWithIt() {
    run(money());
    ImportResult r =
        MnyImport.run(
            bk.book, savedAt(-3600).path(), new MnyImport.Confirmed(false, true, null), bk.log);
    assertTrue(r.reimport());
    assertEquals(SAVED.minusSeconds(3600).toEpochMilli(), lastSavedMs(), "records its own time");

    // Between the confirmed older save and the first one: newer than the last run, so accepted.
    run(savedAt(-1800));
    assertEquals(SAVED.minusSeconds(1800).toEpochMilli(), lastSavedMs());
    // Older than the last run again: refused.
    assertOlderRefused(savedAt(-3600));
  }

  @Test
  void aLastRunWithNoSavedTimeIsNotCompared() {
    run(money());
    bk.dsl().update(IMPORT_RUN).setNull(IMPORT_RUN.SOURCE_SAVED_AT_MS).execute();
    run(savedAt(-3600));
    assertEquals(SAVED.minusSeconds(3600).toEpochMilli(), lastSavedMs());
  }

  @Test
  void aSavedTimeLaterThanTheExtractionTimeIsRefusedOnTheFirstImport() {
    assertStops(
        ImportException.Reason.SOURCE_TIME_FUTURE,
        money().setMeta("extracted_at", SAVED.minusSeconds(1).toString()));
  }

  @Test
  void aSavedTimeLaterThanTheExtractionTimeIsRefusedOnAReimportEvenIfConfirmed() {
    run(money());
    Path staging = money().setMeta("source_mtime", EXTRACTED.plusSeconds(1).toString()).path();
    ImportException e =
        assertThrows(
            ImportException.class,
            () ->
                MnyImport.run(bk.book, staging, new MnyImport.Confirmed(true, true, null), bk.log));
    assertEquals(ImportException.Reason.SOURCE_TIME_FUTURE, e.reason());
    assertEquals(1, doneRuns());
  }

  @Test
  void aStagingFileWithoutASavedTimeIsRefusedOnTheFirstImport() {
    assertStops(ImportException.Reason.SOURCE_TIME_MISSING, money().deleteMeta("source_mtime"));
  }

  @Test
  void aStagingFileWithoutAnExtractionTimeIsRefusedOnTheFirstImport() {
    assertStops(ImportException.Reason.SOURCE_TIME_MISSING, money().deleteMeta("extracted_at"));
  }

  // ---- investment transactions entered or changed in the app (D24) ----

  private String uidOf(long accountId) {
    return bk.dsl()
        .select(ACCOUNT.UID)
        .from(ACCOUNT)
        .where(ACCOUNT.ID.eq(accountId))
        .fetchSingle(ACCOUNT.UID);
  }

  private int activitiesIn(long accountId) {
    return bk.dsl().fetchCount(TXN, TXN.ACCOUNT_ID.eq(accountId).and(TXN.KIND.eq("investment")));
  }

  @Test
  void investmentTransactionsInMoneysAccountsGoWithTheirCashAndLots() {
    run(money());
    Map<String, List<Map<String, Object>>> before = snapshot();
    InvestmentEntries app = new InvestmentEntries(bk.dsl());
    String invest = uid(ACCOUNT, 102);
    String security = uid(SECURITY, 501);
    String own = uidOf(appAccount("CANARY_APP_ACCOUNT", "cash"));
    app.trade(invest, "buy", "2024-03-01", security, 4, 700, null);
    // Takes the 6 that Money has left and one of the app's.
    app.trade(invest, "sell", "2024-03-02", security, 7, 800, own);
    assertEquals(3, bk.dsl().fetchCount(LOT_DISPOSAL), "Money's, and one from each lot");

    assertEquals(Map.of("txn", 4L), refusedRemoval(money()).rows());
    ImportResult r = runConfirming(4, money());

    assertEquals(4L, r.synced("txn", SyncAction.APP_REMOVED));
    bk.dsl().deleteFrom(ACCOUNT).where(ACCOUNT.UID.eq(own)).execute();
    assertEquals(before, snapshot(), "the book is as it was");
  }

  @Test
  void aChangedOrDeletedInvestmentTransactionIsAsInMoneyAgain() {
    run(money());
    InvestmentEntries app = new InvestmentEntries(bk.dsl());
    String invest = uid(ACCOUNT, 102);
    String security = uid(SECURITY, 501);
    String own = uidOf(appAccount("CANARY_APP_ACCOUNT", "cash"));
    // The buy's cash is moved into the investment account itself, the sale's to another.
    app.change(uid(TXN, 2001), "buy", "2024-02-01", security, 12, 500, invest);
    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.MNY_ID.eq(1005L)));
    assertEquals(0, bk.dsl().fetchCount(INVESTMENT_LOT, INVESTMENT_LOT.MNY_ID.isNotNull()));
    app.change(uid(TXN, 2002), "sell", "2024-02-10", security, 4, 500, own);

    ImportResult r = runConfirming(1, money());

    assertEquals(1L, r.synced("txn", SyncAction.APP_REMOVED), "the sale's cash");
    assertMoneysInvestments();
    assertNothingToSync(run(money()));

    app.delete(uid(TXN, 2002));
    app.delete(uid(TXN, 2001));
    assertEquals(0, bk.dsl().fetchCount(INVESTMENT_LOT));
    run(money());
    assertMoneysInvestments();
    assertNothingToSync(run(money()));
  }

  private void assertMoneysInvestments() {
    assertEquals(2, activitiesIn(id(ACCOUNT, 102)));
    assertEquals(2, bk.dsl().fetchCount(INVESTMENT_LOT));
    assertEquals(0, bk.dsl().fetchCount(INVESTMENT_LOT, INVESTMENT_LOT.MNY_ID.isNull()));
    assertEquals(1, bk.dsl().fetchCount(LOT_DISPOSAL));
    assertEquals(0L, balance(102));
    assertEquals(
        List.of(id(TXN, 1005)),
        bk.dsl()
            .select(TXN_SPLIT.TXN_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.INVESTMENT_TXN_ID.isNotNull())
            .fetch(TXN_SPLIT.TXN_ID),
        "only the buy has cash in Money");
  }

  @Test
  void anAppAccountsInvestmentTransactionStaysWhenItsCashInMoneysAccountGoes() {
    run(money());
    InvestmentEntries app = new InvestmentEntries(bk.dsl());
    long invest = appAccount("CANARY_APP_INVEST", "investment");
    long cash = appAccount("CANARY_APP_ACCOUNT", "cash");
    String investUid = uidOf(invest);
    String security = uid(SECURITY, 501);
    String bought = app.trade(investUid, "buy", "2024-03-01", security, 10, 700, uid(ACCOUNT, 101));
    // Needs the units of the purchase.
    app.trade(investUid, "sell", "2024-03-03", security, 5, 800, uidOf(cash));
    var lots = bk.dsl().selectFrom(INVESTMENT_LOT).fetch();
    var disposals = bk.dsl().selectFrom(LOT_DISPOSAL).fetch();

    ImportResult r = runConfirming(1, money());

    assertEquals(1L, r.synced("txn", SyncAction.APP_REMOVED), "the cash");
    assertEquals(2, activitiesIn(invest));
    assertMoneysBalances();
    var kept = bk.dsl().selectFrom(TXN).where(TXN.UID.eq(bought)).fetchSingle();
    assertEquals(1L, kept.getRevision(), "an editor that holds it must read it again");
    assertEquals(0, bk.dsl().fetchCount(TXN_SPLIT, TXN_SPLIT.INVESTMENT_TXN_ID.eq(kept.getId())));
    assertEquals(lots, bk.dsl().selectFrom(INVESTMENT_LOT).fetch());
    assertEquals(disposals, bk.dsl().selectFrom(LOT_DISPOSAL).fetch());
    assertNothingToSync(run(money()));
  }

  @Test
  void changedFiguresOrCashOfAMoneyInvestmentTransactionMoveItsVersion() {
    run(money());
    long buy = revision(2001);
    long sale = revision(2002);
    // Only the figures differ, not the date or the account.
    run(money().set("investment_txn", 2002, "price_micros", 6_000_000L));
    assertEquals(buy, revision(2001), "left unchanged");
    assertNotEquals(sale, revision(2002), "an editor holding the old figures is refused");

    // Money has no cash for the sale, so what the app gave it goes.
    InvestmentEntries app = new InvestmentEntries(bk.dsl());
    run(money());
    String own = uidOf(appAccount("CANARY_APP_ACCOUNT", "cash"));
    app.change(uid(TXN, 2002), "sell", "2024-02-10", uid(SECURITY, 501), 4, 500, own);
    // As Money has it, but for its cash.
    bk.dsl().update(TXN).setNull(TXN.MEMO).where(TXN.MNY_ID.eq(2002L)).execute();
    long withCash = revision(2002);
    runConfirming(1, money());
    assertNotEquals(withCash, revision(2002), "an editor holding the cash is refused");
  }

  private void assertMoneysBalances() {
    assertEquals(10_000_000L - 2500 - 1000 - 5000 - 100 - 5000, balance(101));
  }

  @Test
  void manyInvestmentTransactionsGoWhereABatchPartsOneFromItsCash() {
    run(money());
    // One more, so that the transactions and their cash do not fall into batches in pairs.
    appTxn(id(ACCOUNT, 101), null, null, -400);
    InvestmentEntries app = new InvestmentEntries(bk.dsl());
    for (int i = 0; i < 260; i++) {
      app.trade(uid(ACCOUNT, 102), "buy", "2024-03-01", uid(SECURITY, 501), 1, 700, null);
    }
    runConfirming(521, money());
    assertMoneysInvestments();
    assertMoneysBalances();
  }
}
