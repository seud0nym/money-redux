package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SPLIT_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.server.book.AccountNumberEnvelope;
import io.github.seud0nym.moneyredux.server.book.Seed;
import io.github.seud0nym.moneyredux.server.db.tables.records.AccountRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnSplitRecord;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jooq.Table;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Staging to app import, core ledger (issue #25). Synthetic canary data only; every test's captured
 * log is checked for leaks afterwards.
 */
class MnyImportTest {

  @TempDir Path tmp;

  private BookFixture bk;
  private int fixtureCount;
  private PrintStream savedOut;
  private PrintStream savedErr;
  private final ByteArrayOutputStream console = new ByteArrayOutputStream();

  @BeforeEach
  void setUp() {
    // Anything printed to the process console is captured and checked too.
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
      // An exception is logged by class name, and the driver's package is org.sqlite.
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

  // ---- helpers ----

  private StagingFixture staging() {
    return StagingFixture.create(tmp, "stg" + (fixtureCount++) + ".sqlite");
  }

  /** The smallest valid staging: one bank account, one category, one payee, one transaction. */
  private StagingFixture valid() {
    return staging()
        .account(101, "CANARY_ACCT_ONE", "bank", "2024-01-01", 5000)
        .category(301, null, "CANARY_CAT_ONE", "expense")
        .payee(201, "CANARY_PAYEE_ONE", null, false)
        .txn(1001, 101, "2024-01-31", -2500)
        .split(1001, 0, 301L, -2500, "CANARY_MEMO_ONE");
  }

  private ImportResult run(StagingFixture fx) {
    return MnyImport.run(bk.book, fx.path(), bk.log);
  }

  private String logged() {
    return bk.logged();
  }

  private void assertBookUnchanged() {
    for (Table<?> t :
        List.<Table<?>>of(
            IMPORT_RUN,
            INSTITUTION,
            ACCOUNT,
            PAYEE,
            PAYEE_ALIAS,
            CATEGORY,
            CLASSIFICATION,
            CLASSIFICATION_VALUE,
            TXN,
            TXN_SPLIT,
            TXN_CLASSIFICATION,
            SPLIT_CLASSIFICATION)) {
      assertEquals(0, bk.dsl().fetchCount(t), "table " + t.getName() + " is empty");
    }
  }

  /** The import stops with the reason, rolls everything back and logs import.failed. */
  private void assertStops(ImportException.Reason reason, StagingFixture fx) {
    Path staging = fx.path();
    assertStops(reason, staging);
  }

  private void assertStops(ImportException.Reason reason, Path staging) {
    ImportException e =
        assertThrows(ImportException.class, () -> MnyImport.run(bk.book, staging, bk.log));
    assertEquals(reason, e.reason());
    assertFalse(String.valueOf(e.getMessage()).contains("CANARY"));
    assertBookUnchanged();
    assertTrue(logged().contains("event=import.failed"));
    assertTrue(logged().contains("import_reason=" + reason.name()));
  }

  private long accountId(long mnyId) {
    return bk.dsl()
        .select(ACCOUNT.ID)
        .from(ACCOUNT)
        .where(ACCOUNT.MNY_ID.eq(mnyId))
        .fetchOne()
        .value1();
  }

  private long institutionId(long mnyId) {
    return bk.dsl()
        .select(INSTITUTION.ID)
        .from(INSTITUTION)
        .where(INSTITUTION.MNY_ID.eq(mnyId))
        .fetchOne()
        .value1();
  }

  private long payeeId(long mnyId) {
    return bk.dsl().select(PAYEE.ID).from(PAYEE).where(PAYEE.MNY_ID.eq(mnyId)).fetchOne().value1();
  }

  private long categoryId(long mnyId) {
    return bk.dsl()
        .select(CATEGORY.ID)
        .from(CATEGORY)
        .where(CATEGORY.MNY_ID.eq(mnyId))
        .fetchOne()
        .value1();
  }

  private long classificationId(long mnyId) {
    return bk.dsl()
        .select(CLASSIFICATION.ID)
        .from(CLASSIFICATION)
        .where(CLASSIFICATION.MNY_ID.eq(mnyId))
        .fetchOne()
        .value1();
  }

  private long valueId(long mnyId) {
    return bk.dsl()
        .select(CLASSIFICATION_VALUE.ID)
        .from(CLASSIFICATION_VALUE)
        .where(CLASSIFICATION_VALUE.MNY_ID.eq(mnyId))
        .fetchOne()
        .value1();
  }

  private TxnRecord txn(long mnyId) {
    return bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(mnyId)).fetchOne();
  }

  private List<TxnSplitRecord> splits(long txnId) {
    return bk.dsl()
        .selectFrom(TXN_SPLIT)
        .where(TXN_SPLIT.TXN_ID.eq(txnId))
        .orderBy(TXN_SPLIT.LINE_NO)
        .fetch();
  }

  private TxnSplitRecord split(long txnMnyId, int line) {
    return splits(txn(txnMnyId).getId()).get(line);
  }

  private AccountRecord account(long mnyId) {
    return bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(mnyId)).fetchOne();
  }

  // ---- the happy-path fixture ----

  /**
   * Two institutions (one hidden); a bank, a credit card with a limit, an investment account
   * related to a bank with a higher id, an asset with a non-zero src limit; two opening balances;
   * payees with hidden children; three category levels; classifications; and every kind of
   * transaction.
   */
  private StagingFixture happy() {
    StagingFixture fx = staging();
    fx.institution(501, "CANARY_INST_A", "CANARY_NOTE_INST", false)
        .institution(502, "CANARY_INST_B", null, true);

    fx.account(101, "CANARY_ACCT_BANK", "bank", "2020-01-31", 1234500)
        .set("account", 101, "institution_id", 501L)
        .set("account", 101, "is_favourite", 1)
        .set("account", 101, "notes", "CANARY_NOTE_ACCT");
    fx.account(102, "CANARY_ACCT_CARD", "credit_card", "2021-12-31", 0)
        .set("account", 102, "institution_id", 502L)
        .set("account", 102, "credit_limit_cents", 500000);
    fx.account(103, "CANARY_ACCT_INVEST", "investment", "2022-02-28", 0)
        .set("account", 103, "related_account_id", 104L);
    fx.account(104, "CANARY_ACCT_CASH2", "bank", "2022-02-28", -777700);
    fx.account(105, "CANARY_ACCT_ASSET", "asset", "2019-03-01", 0)
        .set("account", 105, "closed_on", "2023-12-31")
        .set("account", 105, "src_limit_cents", 4200000);
    fx.account(106, "CANARY_ACCT_CASH", "cash", "2020-02-29", 0);

    fx.payee(201, "CANARY_PAYEE_Shop", null, false)
        .payee(202, "CANARY_PAYEE_Employer", null, false)
        .payee(203, "CANARY_PAYEE_Boss", 202L, true)
        .payee(204, "canary_payee_employer", 202L, true)
        .payee(205, "CANARY_PAYEE_Hidden", null, true);

    fx.category(301, null, "CANARY_CAT_Food", "expense")
        .category(302, 301L, "CANARY_CAT_Groceries", "expense")
        .category(303, 302L, "CANARY_CAT_Organic", "expense")
        .category(304, null, "CANARY_CAT_Salary", "income")
        .category(305, 304L, "CANARY_CAT_Bonus", "expense")
        // Also a classification value id: skipped.
        .category(601, null, "CANARY_CV_Top", "expense");

    fx.classification(700, "CANARY_CLS_Category", null)
        .classification(701, "CANARY_CLS_One", 1)
        .classification(702, "CANARY_CLS_Two", 2)
        .classificationValue(601, 701L, null, "CANARY_CV_Top")
        .classificationValue(602, 701L, 601L, "CANARY_CV_Sub")
        .classificationValue(603, 702L, null, "CANARY_CV_ClassA")
        .classificationValue(604, null, null, "CANARY_CV_NoClass");

    // Plain, in Money id order but dated out of order.
    fx.txn(1001, 101, "2024-01-31", -2500)
        .set("txn", 1001, "number", "CANARY_NUM_1")
        .set("txn", 1001, "payee_id", 201L)
        .set("txn", 1001, "memo", "CANARY_MEMO_plain")
        .set("txn", 1001, "cleared_state", "cleared")
        .split(1001, 0, 303L, -2500, "CANARY_MEMO_split0");
    fx.txn(1002, 101, "2024-02-29", 9876543)
        .set("txn", 1002, "payee_id", 202L)
        .set("txn", 1002, "cleared_state", "reconciled")
        .split(1002, 0, 304L, 9876543, null);
    // A split transaction of three lines.
    fx.txn(1003, 101, "2024-03-01", -6000)
        .split(1003, 0, 302L, -1000, "CANARY_MEMO_line0")
        .split(1003, 1, 301L, -2000, null)
        .split(1003, 2, null, -3000, null);
    // A void transaction.
    fx.txn(1004, 102, "2024-03-15", -1111)
        .set("txn", 1004, "is_void", 1)
        .split(1004, 0, 301L, -1111, null);
    // A transfer pair, no splits in staging.
    fx.txn(1005, 101, "2024-04-30", -50000)
        .txn(1006, 102, "2024-04-30", 50000)
        .transfer(1005, 1006);
    // A split transfer: line 1 of 1007 is the other side of 1008.
    fx.txn(1007, 101, "2024-05-15", -30000)
        .split(1007, 0, 301L, -10000, null)
        .split(1007, 1, null, -20000, null)
        .txn(1008, 106, "2024-05-15", 20000)
        .split(1008, 0, null, 20000, null)
        .splitTransfer(1007, 1, 1008);
    // Earlier date, higher Money id than 1001: id order still follows Money id order.
    fx.txn(1010, 104, "2023-12-31", -4500).split(1010, 0, null, -4500, null);
    // A zero amount at a year end.
    fx.txn(1011, 104, "2024-12-31", 0).split(1011, 0, null, 0, null);

    fx.txnClassification(1001, 1, 601)
        .txnClassification(1001, 2, 604)
        .txnClassification(1002, 2, 603)
        .splitClassification(1003, 1, 1, 602)
        .splitClassification(1003, 0, 2, 603);
    return fx;
  }

  private Map<ImportCount, Long> happyCounts() {
    Map<ImportCount, Long> m = new EnumMap<>(ImportCount.class);
    for (ImportCount c : ImportCount.values()) {
      m.put(c, 0L);
    }
    m.put(ImportCount.INSTITUTION, 2L);
    m.put(ImportCount.INSTITUTION_HIDDEN_NOT_STORED, 1L);
    m.put(ImportCount.ACCOUNT, 6L);
    m.put(ImportCount.ACCOUNT_LIMIT_DROPPED, 1L);
    m.put(ImportCount.ACCOUNT_WITHOUT_GROUP, 1L);
    m.put(ImportCount.OPENING_TXN, 2L);
    m.put(ImportCount.PAYEE, 3L);
    m.put(ImportCount.PAYEE_ALIAS, 1L);
    m.put(ImportCount.PAYEE_ALIAS_SAME_AS_NAME, 1L);
    m.put(ImportCount.CATEGORY, 5L);
    m.put(ImportCount.CATEGORY_SKIPPED_CLASSIFICATION, 1L);
    m.put(ImportCount.CATEGORY_KIND_FROM_PARENT, 1L);
    m.put(ImportCount.CLASSIFICATION, 2L);
    m.put(ImportCount.CLASSIFICATION_WITHOUT_SLOT, 1L);
    m.put(ImportCount.CLASSIFICATION_VALUE, 4L);
    m.put(ImportCount.CLASSIFICATION_VALUE_FROM_SLOT, 1L);
    m.put(ImportCount.TXN, 10L);
    m.put(ImportCount.TXN_SPLIT, 13L);
    m.put(ImportCount.TRANSFER_SPLIT_SYNTHESISED, 2L);
    m.put(ImportCount.TRANSFER_PAIR, 1L);
    m.put(ImportCount.SPLIT_TRANSFER_PAIR, 1L);
    m.put(ImportCount.TXN_CLASSIFICATION, 3L);
    m.put(ImportCount.SPLIT_CLASSIFICATION, 2L);
    return m;
  }

  /** Runs the happy import in a book whose "asset" kind has no group. */
  private ImportResult importHappy() {
    bk.removeDefault("asset");
    return run(happy());
  }

  // ---- cards paid in full (issue 261) ----

  private AccountRecord card(long mnyId) {
    return bk.dsl().selectFrom(ACCOUNT).where(ACCOUNT.MNY_ID.eq(mnyId)).fetchSingle();
  }

  @Test
  void aCardPaidInFullPaysItsStatementBalanceOnceItsClosingDayIsKnown() {
    StagingFixture fx =
        staging()
            .account(101, "CANARY_CARD_A", "credit_card", "2024-01-01", 0)
            .account(102, "CANARY_CARD_B", "credit_card", "2024-01-01", 0)
            .account(103, "CANARY_CARD_C", "credit_card", "2024-01-01", 0)
            .account(104, "CANARY_CARD_D", "credit_card", "2024-01-01", 0)
            .paidInFull(101, 20, "2024-02-20")
            .paidInFull(102, null, null)
            .paidInFull(103, null, null)
            .set("account", 103, "closed_on", "2024-03-01")
            .paidInFull(104, 15, "2024-02-15")
            .set("account", 104, "is_paid_in_full", 0);
    ImportResult r = run(fx);

    assertEquals("statement_balance", card(101).getPaymentRule());
    assertEquals(20L, card(101).getStatementDay());
    for (long id : List.of(102L, 103L, 104L)) {
      assertNull(card(id).getPaymentRule());
      assertNull(card(id).getStatementDay());
    }
    assertEquals(1L, r.count(ImportCount.CARD_PAID_IN_FULL));
    assertEquals(
        1L, r.count(ImportCount.CARD_PAID_IN_FULL_NO_STATEMENT_DAY), "a closed card is no concern");
  }

  @Test
  void theEndOfAnAccountNumberIsImported() {
    ImportResult r =
        run(
            staging()
                .account(101, "CANARY_CARD_A", "credit_card", "2024-01-01", 0)
                .account(102, "CANARY_CARD_B", "credit_card", "2024-01-01", 0)
                .account(103, "CANARY_CARD_C", "credit_card", "2024-01-01", 0)
                .accountNumber(101, "Q7Z9")
                .set("account", 102, "account_number_state", "locked"));
    assertEquals("Q7Z9", card(101).getAccountNumberLast4());
    assertNull(card(102).getAccountNumberLast4());
    assertNull(card(103).getAccountNumberLast4());
    assertEquals(1L, r.count(ImportCount.ACCOUNT_NUMBER));
    assertEquals(1L, r.count(ImportCount.ACCOUNT_NUMBER_NOT_READ));
  }

  @Test
  void aWholeAccountNumberIsKeptOnlyInABookThatKeepsThem() {
    run(
        staging()
            .account(101, "CANARY_CARD_A", "credit_card", "2024-01-01", 0)
            .accountNumber(101, "Q7Z9", "KX55 Q7Z9"));
    assertEquals("Q7Z9", card(101).getAccountNumberLast4());
    assertNull(card(101).getAccountNumberSecret(), "off unless turned on");
  }

  @Test
  void aBookThatKeepsWholeAccountNumbersGetsThem() {
    bk.dsl().update(BOOK).set(BOOK.KEEP_FULL_ACCOUNT_NUMBERS, 1L).execute();
    run(
        staging()
            .account(101, "CANARY_CARD_A", "credit_card", "2024-01-01", 0)
            .account(102, "CANARY_CARD_B", "credit_card", "2024-01-01", 0)
            .accountNumber(101, "Q7Z9", "KX55 Q7Z9"));
    assertEquals("Q7Z9", card(101).getAccountNumberLast4());
    assertEquals("KX55 Q7Z9", AccountNumberEnvelope.open(card(101).getAccountNumberSecret()));
    assertNull(card(102).getAccountNumberSecret());
  }

  @Test
  void aBillThatPaysACardInFullIsCheckedAgainstMoneysAmountAndKeepsIt() {
    // The card owes 300.00 and its bill says 55.00: once the rule is on, the app works out 300.00,
    // which must not be taken for an import error.
    StagingFixture fx =
        staging()
            .account(101, "CANARY_BANK", "bank", "2024-01-01", 100000)
            .account(102, "CANARY_CARD", "credit_card", "2024-01-01", -30000)
            .paidInFull(102, -1, "2024-01-31")
            .schedule(901, 101L, -5500, "monthly", 1, "2024-02-15", "2024-02-15")
            .set("schedule", 901, "transfer_account_id", 102L);
    run(fx);
    assertEquals("statement_balance", card(102).getPaymentRule());
    var bill = bk.dsl().selectFrom(SCHEDULE).fetchSingle();
    assertEquals(-5500L, bill.getAmountCents());
    assertEquals("fixed", bill.getAmountMethod());
  }

  // ---- import_run, counts, log ----

  @Test
  void resultHasEveryImportCountWithTheFixturesValues() {
    ImportResult r = importHappy();
    assertEquals(happyCounts(), r.counts());
  }

  @Test
  void importRunRowRecordsSourceVersionStatusTimesAndCountsJson() {
    ImportResult r = importHappy();
    assertEquals(1, bk.dsl().fetchCount(IMPORT_RUN));
    var run = bk.dsl().selectFrom(IMPORT_RUN).fetchOne();
    assertEquals(r.importRunId(), run.getId());
    assertEquals("mny", run.getSource());
    assertEquals(
        "staging " + MnyImport.STAGING_VERSION + "; extractor test", run.getSourceVersion());
    assertEquals("done", run.getStatus());
    assertNotNull(run.getStartedAtMs());
    assertNotNull(run.getFinishedAtMs());
    assertTrue(run.getFinishedAtMs() >= run.getStartedAtMs());
    assertEquals(
        ImportCount.values().length,
        ((Number) bk.dsl().fetchValue("select count(*) from import_run, json_each(counts_json)"))
            .intValue(),
        "counts_json has a key per ImportCount");
    for (ImportCount c : ImportCount.values()) {
      Object v =
          bk.dsl()
              .fetchValue("select json_extract(counts_json, ?) from import_run", "$." + c.key());
      assertNotNull(v, c.key());
      assertEquals(happyCounts().get(c), ((Number) v).longValue(), c.key());
    }
  }

  @Test
  void countKeyIsTheLowerCaseName() {
    assertEquals("txn_split", ImportCount.TXN_SPLIT.key());
    assertEquals("payee_alias_same_as_name", ImportCount.PAYEE_ALIAS_SAME_AS_NAME.key());
  }

  @Test
  void everyCountIsLoggedOnceAsAnImportCountedEventWithStartedAndDone() {
    ImportResult r = importHappy();
    String log = logged();
    assertTrue(log.contains("event=import.started"));
    List<String> counted =
        log.lines().filter(l -> l.contains("event=import.counted")).collect(Collectors.toList());
    assertEquals(ImportCount.values().length, counted.size());
    for (ImportCount c : ImportCount.values()) {
      List<String> mine =
          counted.stream()
              .filter(
                  l ->
                      l.contains("import_count=" + c.name() + " ")
                          || l.endsWith("import_count=" + c.name()))
              .toList();
      assertEquals(1, mine.size(), c.name());
      assertTrue(
          Pattern.compile("(^| )count=" + r.counts().get(c) + "( |$)").matcher(mine.get(0)).find(),
          c.name());
    }
    String done =
        log.lines().filter(l -> l.contains("event=import.done")).findFirst().orElseThrow();
    assertTrue(done.contains("import_run=" + r.importRunId()));
    assertTrue(Pattern.compile("(^| )ms=\\d+").matcher(done).find());
    assertFalse(log.contains("event=import.failed"));
  }

  // ---- institutions and accounts ----

  @Test
  void institutionsKeepNameNotesAndMnyIdAndTheHiddenOneIsImported() {
    importHappy();
    assertEquals(2, bk.dsl().fetchCount(INSTITUTION));
    var a = bk.dsl().selectFrom(INSTITUTION).where(INSTITUTION.MNY_ID.eq(501L)).fetchOne();
    assertEquals("CANARY_INST_A", a.getName());
    assertEquals("CANARY_NOTE_INST", a.getNotes());
    var b = bk.dsl().selectFrom(INSTITUTION).where(INSTITUTION.MNY_ID.eq(502L)).fetchOne();
    assertEquals("CANARY_INST_B", b.getName());
    assertNull(b.getNotes());
  }

  @Test
  void bankAccountKeepsFieldsLinksGroupAndForecastFlag() {
    importHappy();
    AccountRecord a = account(101);
    assertEquals("CANARY_ACCT_BANK", a.getName());
    assertEquals("bank", a.getKind());
    assertEquals("2020-01-31", a.getOpenedOn());
    assertNull(a.getClosedOn());
    assertEquals(1L, a.getIsFavourite());
    assertEquals("CANARY_NOTE_ACCT", a.getNotes());
    assertEquals(institutionId(501), a.getInstitutionId());
    assertEquals("AUD", a.getCurrencyCode());
    assertEquals(bk.groups.get("bank"), a.getAccountGroupId());
    assertEquals(1L, a.getIncludeInForecast());
    assertNull(a.getCreditLimitCents());
  }

  @Test
  void creditCardKeepsItsLimitAndIsInTheForecast() {
    importHappy();
    AccountRecord a = account(102);
    assertEquals("credit_card", a.getKind());
    assertEquals(500000L, a.getCreditLimitCents());
    assertEquals(institutionId(502), a.getInstitutionId());
    assertEquals(bk.groups.get("credit_card"), a.getAccountGroupId());
    assertEquals(1L, a.getIncludeInForecast());
    assertEquals("2021-12-31", a.getOpenedOn());
  }

  @Test
  void investmentAccountIsRelatedToALaterBankAccountAndNotInTheForecast() {
    importHappy();
    AccountRecord inv = account(103);
    assertEquals("investment", inv.getKind());
    assertEquals(accountId(104), inv.getRelatedAccountId());
    assertEquals(0L, inv.getIncludeInForecast());
    assertEquals(bk.groups.get("investment"), inv.getAccountGroupId());
    assertNull(account(104).getRelatedAccountId());
  }

  @Test
  void assetWithNoGroupInTheMapHasNullGroupDroppedLimitAndClosedDate() {
    importHappy();
    AccountRecord a = account(105);
    assertEquals("asset", a.getKind());
    assertNull(a.getAccountGroupId());
    assertNull(a.getCreditLimitCents());
    assertEquals("2023-12-31", a.getClosedOn());
    assertEquals(0L, a.getIncludeInForecast());
  }

  @Test
  void cashAccountOnALeapDayIsInTheForecastAndFiledUnderItsKindsGroup() {
    importHappy();
    AccountRecord a = account(106);
    assertEquals("2020-02-29", a.getOpenedOn());
    assertEquals(1L, a.getIncludeInForecast());
    assertEquals(bk.groups.get("cash"), a.getAccountGroupId());
  }

  @Test
  void loanAndLiabilityAccountsAreNotInTheForecast() {
    run(
        staging()
            .account(101, "CANARY_ACCT_LOAN", "loan", "2024-01-01", 0)
            .account(102, "CANARY_ACCT_LIAB", "liability", "2024-01-01", 0));
    assertEquals(0L, account(101).getIncludeInForecast());
    assertEquals(0L, account(102).getIncludeInForecast());
  }

  // ---- investment cash accounts (issue 455) ----

  private long forecastFlag(long mnyId) {
    return account(mnyId).getIncludeInForecast();
  }

  @Test
  void aBankAccountTheInvestmentAccountLinksToIsLeftOutOfTheForecast() {
    importHappy();
    assertEquals(accountId(104), account(103).getRelatedAccountId());
    assertEquals(0L, forecastFlag(104));
    assertEquals(1L, forecastFlag(101), "an unlinked bank account stays in");
  }

  @Test
  void aBankAccountThatLinksToAnInvestmentAccountIsLeftOutOfTheForecast() {
    run(
        staging()
            .account(101, "CANARY_ACCT_CASH_LOW", "bank", "2023-12-31", 0)
            .account(102, "CANARY_ACCT_INVEST", "investment", "2024-01-01", 0)
            .account(103, "CANARY_ACCT_CASH_HIGH", "bank", "2024-12-31", -999999)
            .set("account", 101, "related_account_id", 102L)
            .set("account", 103, "related_account_id", 102L));

    assertEquals(0L, forecastFlag(101));
    assertEquals(0L, forecastFlag(103));
  }

  @Test
  void aCashKindAccountLinkedEitherWayIsLeftOutOfTheForecast() {
    run(
        staging()
            .account(101, "CANARY_ACCT_WALLET_A", "cash", "2024-01-01", 0)
            .account(102, "CANARY_ACCT_INVEST_A", "investment", "2024-01-01", 0)
            .account(103, "CANARY_ACCT_WALLET_B", "cash", "2024-01-01", 0)
            .account(104, "CANARY_ACCT_INVEST_B", "investment", "2024-01-01", 0)
            .set("account", 102, "related_account_id", 101L)
            .set("account", 103, "related_account_id", 104L));

    assertEquals(0L, forecastFlag(101));
    assertEquals(0L, forecastFlag(103));
  }

  @Test
  void aCreditCardLinkedToAnInvestmentAccountStaysInTheForecast() {
    run(
        staging()
            .account(101, "CANARY_ACCT_CARD_A", "credit_card", "2024-01-01", 0)
            .account(102, "CANARY_ACCT_INVEST_A", "investment", "2024-01-01", 0)
            .account(103, "CANARY_ACCT_CARD_B", "credit_card", "2024-01-01", 0)
            .account(104, "CANARY_ACCT_INVEST_B", "investment", "2024-01-01", 0)
            .set("account", 102, "related_account_id", 101L)
            .set("account", 103, "related_account_id", 104L));

    assertEquals(1L, forecastFlag(101));
    assertEquals(1L, forecastFlag(103));
  }

  @Test
  void aBankAccountLinkedToAnotherBankAccountStaysInTheForecast() {
    run(
        staging()
            .account(101, "CANARY_ACCT_BANK_A", "bank", "2024-01-01", 0)
            .account(102, "CANARY_ACCT_BANK_B", "bank", "2024-01-01", 0)
            .set("account", 101, "related_account_id", 102L));

    assertEquals(1L, forecastFlag(101));
    assertEquals(1L, forecastFlag(102));
  }

  // ---- opening balances ----

  @Test
  void nonZeroOpeningBalanceBecomesAReconciledOpeningTxnWithOneUncategorisedSplit() {
    importHappy();
    for (long[] c : new long[][] {{101, 1234500}, {104, -777700}}) {
      List<TxnRecord> opening =
          bk.dsl()
              .selectFrom(TXN)
              .where(TXN.ACCOUNT_ID.eq(accountId(c[0])), TXN.KIND.eq("opening"))
              .fetch();
      assertEquals(1, opening.size());
      TxnRecord t = opening.get(0);
      assertEquals(c[1], t.getAmountCents());
      assertEquals(account(c[0]).getOpenedOn(), t.getPostedOn());
      assertEquals("reconciled", t.getClearedState());
      assertNull(t.getMnyId());
      assertNotNull(t.getImportRunId());
      List<TxnSplitRecord> s = splits(t.getId());
      assertEquals(1, s.size());
      assertEquals(0, s.get(0).getLineNo());
      assertEquals(c[1], s.get(0).getAmountCents());
      assertNull(s.get(0).getCategoryId());
      assertNull(s.get(0).getTransferSplitId());
    }
  }

  @Test
  void zeroOpeningBalanceGetsNoOpeningTxn() {
    importHappy();
    assertEquals(2, bk.dsl().fetchCount(TXN, TXN.KIND.eq("opening")));
    for (long mny : new long[] {102, 103, 105, 106}) {
      assertEquals(
          0, bk.dsl().fetchCount(TXN, TXN.ACCOUNT_ID.eq(accountId(mny)), TXN.KIND.eq("opening")));
    }
  }

  @Test
  void openingTxnsAreInsertedBeforeAllStandardTxns() {
    importHappy();
    long maxOpening =
        bk.dsl()
            .select(org.jooq.impl.DSL.max(TXN.ID))
            .from(TXN)
            .where(TXN.KIND.eq("opening"))
            .fetchOne()
            .value1();
    long minStandard =
        bk.dsl()
            .select(org.jooq.impl.DSL.min(TXN.ID))
            .from(TXN)
            .where(TXN.KIND.eq("standard"))
            .fetchOne()
            .value1();
    assertTrue(maxOpening < minStandard);
  }

  // ---- payees ----

  @Test
  void payeesKeepNameHiddenFlagAndMnyIdAndChildrenAreNotPayees() {
    importHappy();
    assertEquals(3, bk.dsl().fetchCount(PAYEE));
    assertEquals(
        "CANARY_PAYEE_Shop",
        bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(201L)).fetchOne().getName());
    assertEquals(
        0L, bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(201L)).fetchOne().getIsHidden());
    assertEquals(
        1L, bk.dsl().selectFrom(PAYEE).where(PAYEE.MNY_ID.eq(205L)).fetchOne().getIsHidden());
    assertEquals(0, bk.dsl().fetchCount(PAYEE, PAYEE.MNY_ID.in(203L, 204L)));
    assertEquals(0, bk.dsl().fetchCount(PAYEE, PAYEE.NAME.eq("CANARY_PAYEE_Boss")));
  }

  @Test
  void hiddenChildPayeeBecomesAnExactAliasOfTheParentWithPriorityZero() {
    importHappy();
    assertEquals(1, bk.dsl().fetchCount(PAYEE_ALIAS));
    var alias = bk.dsl().selectFrom(PAYEE_ALIAS).fetchOne();
    assertEquals(payeeId(202), alias.getPayeeId());
    assertEquals("exact", alias.getMatchType());
    assertEquals("CANARY_PAYEE_Boss", alias.getPattern());
    assertEquals(0L, alias.getPriority());
  }

  @Test
  void childNamedLikeItsParentInAnotherCaseGetsNoAlias() {
    ImportResult r = importHappy();
    assertEquals(
        0,
        bk.dsl()
            .fetchCount(PAYEE_ALIAS, PAYEE_ALIAS.PATTERN.equalIgnoreCase("canary_payee_employer")));
    assertEquals(1L, r.counts().get(ImportCount.PAYEE_ALIAS_SAME_AS_NAME));
  }

  @Test
  void repeatedAliasOfTheSamePayeeIgnoringCaseIsSkippedAndCounted() {
    ImportResult r =
        run(
            valid()
                .payee(211, "CANARY_PAYEE_Parent", null, false)
                .payee(212, "CANARY_ALIAS_X", 211L, true)
                .payee(213, "canary_alias_x", 211L, true));
    assertEquals(1L, r.counts().get(ImportCount.PAYEE_ALIAS));
    assertEquals(1L, r.counts().get(ImportCount.PAYEE_ALIAS_REPEATED));
    assertEquals(1, bk.dsl().fetchCount(PAYEE_ALIAS));
  }

  @Test
  void aliasStopsWhenTheChildIsNotHidden() {
    assertStops(
        ImportException.Reason.PAYEE_ALIAS_NOT_HIDDEN,
        valid().payee(211, "CANARY_P", null, false).payee(212, "CANARY_C", 211L, false));
  }

  @Test
  void aliasStopsWhenTheParentHasAParent() {
    assertStops(
        ImportException.Reason.PAYEE_ALIAS_NESTED,
        valid()
            .payee(211, "CANARY_P", null, false)
            .payee(212, "CANARY_C", 211L, true)
            .payee(213, "CANARY_G", 212L, true));
  }

  @Test
  void aliasStopsWhenATransactionNamesTheChild() {
    assertStops(
        ImportException.Reason.PAYEE_ALIAS_IN_USE,
        valid()
            .payee(211, "CANARY_P", null, false)
            .payee(212, "CANARY_C", 211L, true)
            .set("txn", 1001, "payee_id", 212L));
  }

  @Test
  void aliasStopsWhenTheSamePatternIsAnAliasOfAnotherPayee() {
    assertStops(
        ImportException.Reason.PAYEE_ALIAS_DUPLICATE,
        valid()
            .payee(211, "CANARY_PA", null, false)
            .payee(212, "CANARY_PB", null, false)
            .payee(213, "CANARY_ALIAS_X", 211L, true)
            .payee(214, "canary_alias_x", 212L, true));
  }

  @Test
  void aliasStopsWhenAPayeesOwnNameIsAnAliasOfAnother() {
    // CANARY_PA's own-name variation adds nothing, but the same text under CANARY_PB conflicts.
    assertStops(
        ImportException.Reason.PAYEE_ALIAS_DUPLICATE,
        valid()
            .payee(211, "CANARY_PA", null, false)
            .payee(212, "CANARY_PB", null, false)
            .payee(213, "canary_pa", 211L, true)
            .payee(214, "CANARY_PA", 212L, true));
  }

  @Test
  void bookWithStarterCategoriesIsRefused() {
    int seeded = Seed.categories(bk.dsl(), "en");
    assertTrue(seeded > 0);
    ImportException e = assertThrows(ImportException.class, () -> run(valid()));
    assertEquals(ImportException.Reason.BOOK_NOT_EMPTY, e.reason());
    assertEquals(0, bk.dsl().fetchCount(IMPORT_RUN));
    assertEquals(seeded, bk.dsl().fetchCount(CATEGORY));
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT));
    assertTrue(logged().contains("import_reason=BOOK_NOT_EMPTY"));
  }

  // ---- categories ----

  @Test
  void categoriesKeepParentDepthNameAndMnyId() {
    importHappy();
    assertEquals(5, bk.dsl().fetchCount(CATEGORY));
    var c301 = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(301L)).fetchOne();
    var c302 = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(302L)).fetchOne();
    var c303 = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(303L)).fetchOne();
    assertNull(c301.getParentId());
    assertEquals(0, c301.getDepth());
    assertEquals(c301.getId(), c302.getParentId());
    assertEquals(1, c302.getDepth());
    assertEquals(c302.getId(), c303.getParentId());
    assertEquals(2, c303.getDepth());
    assertEquals("CANARY_CAT_Organic", c303.getName());
    assertEquals("expense", c303.getKind());
  }

  @Test
  void childCategoryTakesTheParentsKindWhenTheStagedKindDiffers() {
    ImportResult r = importHappy();
    var bonus = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(305L)).fetchOne();
    assertEquals("income", bonus.getKind());
    assertEquals(1L, r.counts().get(ImportCount.CATEGORY_KIND_FROM_PARENT));
  }

  @Test
  void categoryThatIsAlsoAClassificationValueIsSkipped() {
    importHappy();
    assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.MNY_ID.eq(601L)));
  }

  @Test
  void categoryDeeperThanThreeLevelsStops() {
    assertStops(
        ImportException.Reason.CATEGORY_TOO_DEEP,
        valid()
            .category(401, null, "CANARY_L0", "expense")
            .category(402, 401L, "CANARY_L1", "expense")
            .category(403, 402L, "CANARY_L2", "expense")
            .category(404, 403L, "CANARY_L3", "expense"));
  }

  @Test
  void moneysHeadingsAreNotCategoriesAndTheOnesUnderThemAreTopLevel() {
    ImportResult r =
        run(
            valid()
                .grouping(401, "CANARY_IN", "expense")
                .grouping(402, "CANARY_OUT", "expense")
                .category(411, 401L, "CANARY_SAME", "income")
                .category(412, 402L, "CANARY_SAME", "expense")
                .category(413, 412L, "CANARY_L1", "expense")
                .category(414, 413L, "CANARY_L2", "expense")
                .txn(1002, 101, "2024-02-01", 700)
                .split(1002, 0, 401L, 300, "CANARY_MEMO_TWO")
                .split(1002, 1, 411L, 400, null)
                .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
                .txn(1003, 101, "2024-02-02", -100)
                .split(1003, 0, 402L, -100, null)
                .txn(1004, 102, "2024-02-02", 100)
                .split(1004, 0, 401L, 100, null)
                .splitTransfer(1003, 0, 1004));

    assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.MNY_ID.in(401L, 402L)));
    var in = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(411L)).fetchSingle();
    assertNull(in.getParentId());
    assertEquals(0L, in.getDepth());
    assertEquals("income", in.getKind(), "its own kind, not the one staging gave the heading");
    var out = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(412L)).fetchSingle();
    assertNull(out.getParentId());
    assertEquals("expense", out.getKind());
    var deepest = bk.dsl().selectFrom(CATEGORY).where(CATEGORY.MNY_ID.eq(414L)).fetchSingle();
    assertEquals(2L, deepest.getDepth(), "three real levels");
    assertNull(split(1002, 0).getCategoryId());
    assertEquals(in.getId(), split(1002, 1).getCategoryId());
    assertEquals(split(1004, 0).getId(), split(1003, 0).getTransferSplitId());
    assertEquals(2L, r.count(ImportCount.CATEGORY_GROUPING));
    assertEquals(5L, r.count(ImportCount.CATEGORY));
    assertEquals(3L, r.count(ImportCount.TXN_SPLIT_CATEGORY_GROUPING));
    assertEquals(0L, r.count(ImportCount.CATEGORY_KIND_FROM_PARENT));
  }

  @Test
  void skippedClassificationCategoryUsedByASplitStops() {
    assertStops(
        ImportException.Reason.CATEGORY_SKIPPED_IN_USE,
        valid()
            .classification(701, "CANARY_CLS_One", 1)
            .classificationValue(601, 701L, null, "CANARY_CV_Top")
            .category(601, null, "CANARY_CV_Top", "expense")
            .txn(1002, 101, "2024-02-01", -100)
            .split(1002, 0, 601L, -100, null));
  }

  // ---- classifications ----

  @Test
  void slottedClassificationsAreImportedAndTheSlotlessOneIsNot() {
    importHappy();
    assertEquals(2, bk.dsl().fetchCount(CLASSIFICATION));
    var one = bk.dsl().selectFrom(CLASSIFICATION).where(CLASSIFICATION.MNY_ID.eq(701L)).fetchOne();
    assertEquals("CANARY_CLS_One", one.getName());
    assertEquals(1L, one.getMnySlot());
    assertEquals(1L, one.getSortOrder());
    var two = bk.dsl().selectFrom(CLASSIFICATION).where(CLASSIFICATION.MNY_ID.eq(702L)).fetchOne();
    assertEquals(2L, two.getMnySlot());
    assertEquals(2L, two.getSortOrder());
    assertEquals(0, bk.dsl().fetchCount(CLASSIFICATION, CLASSIFICATION.MNY_ID.eq(700L)));
  }

  @Test
  void classificationValuesKeepNameParentAndClassification() {
    importHappy();
    assertEquals(4, bk.dsl().fetchCount(CLASSIFICATION_VALUE));
    var top =
        bk.dsl()
            .selectFrom(CLASSIFICATION_VALUE)
            .where(CLASSIFICATION_VALUE.MNY_ID.eq(601L))
            .fetchOne();
    var sub =
        bk.dsl()
            .selectFrom(CLASSIFICATION_VALUE)
            .where(CLASSIFICATION_VALUE.MNY_ID.eq(602L))
            .fetchOne();
    assertEquals("CANARY_CV_Top", top.getName());
    assertEquals(classificationId(701), top.getClassificationId());
    assertNull(top.getParentId());
    assertEquals(top.getId(), sub.getParentId());
    assertEquals(classificationId(701), sub.getClassificationId());
  }

  @Test
  void valueWithNoClassificationTakesTheClassificationOfTheSlotItIsUsedIn() {
    ImportResult r = importHappy();
    var v =
        bk.dsl()
            .selectFrom(CLASSIFICATION_VALUE)
            .where(CLASSIFICATION_VALUE.MNY_ID.eq(604L))
            .fetchOne();
    assertEquals(classificationId(702), v.getClassificationId());
    assertEquals(1L, r.counts().get(ImportCount.CLASSIFICATION_VALUE_FROM_SLOT));
  }

  @Test
  void valueOfTheSlotlessClassificationStops() {
    assertStops(
        ImportException.Reason.CLASSIFICATION_NO_SLOT,
        valid()
            .classification(700, "CANARY_CLS_Category", null)
            .classificationValue(601, 700L, null, "CANARY_CV"));
  }

  @Test
  void valueWithNoClassificationUsedInBothSlotsStops() {
    assertStops(
        ImportException.Reason.CLASSIFICATION_VALUE_UNRESOLVED,
        valid()
            .classification(701, "CANARY_CLS_One", 1)
            .classification(702, "CANARY_CLS_Two", 2)
            .classificationValue(601, null, null, "CANARY_CV")
            .txnClassification(1001, 1, 601)
            .txnClassification(1001, 2, 601));
  }

  @Test
  void valueWithNoClassificationUsedInNoSlotStops() {
    assertStops(
        ImportException.Reason.CLASSIFICATION_VALUE_UNRESOLVED,
        valid()
            .classification(701, "CANARY_CLS_One", 1)
            .classificationValue(601, null, null, "CANARY_CV"));
  }

  @Test
  void valueWithNoClassificationWhoseSlotHasNoClassificationStops() {
    assertStops(
        ImportException.Reason.CLASSIFICATION_VALUE_UNRESOLVED,
        valid()
            .classification(701, "CANARY_CLS_One", 1)
            .classificationValue(601, null, null, "CANARY_CV")
            .txnClassification(1001, 2, 601));
  }

  @Test
  void valueUsedOnlyOnASplitLineResolvesFromThatSlot() {
    ImportResult r =
        run(
            valid()
                .classification(702, "CANARY_CLS_Two", 2)
                .classificationValue(601, null, null, "CANARY_CV")
                .splitClassification(1001, 0, 2, 601));
    assertEquals(1L, r.counts().get(ImportCount.CLASSIFICATION_VALUE_FROM_SLOT));
    assertEquals(
        classificationId(702),
        bk.dsl().selectFrom(CLASSIFICATION_VALUE).fetchOne().getClassificationId());
  }

  // ---- transactions ----

  @Test
  void standardTxnsKeepFieldsAndTheImportRun() {
    ImportResult r = importHappy();
    TxnRecord t = txn(1001);
    assertEquals("standard", t.getKind());
    assertEquals(accountId(101), t.getAccountId());
    assertEquals("2024-01-31", t.getPostedOn());
    assertEquals("CANARY_NUM_1", t.getNumber());
    assertEquals(payeeId(201), t.getPayeeId());
    assertEquals("CANARY_MEMO_plain", t.getMemo());
    assertEquals(-2500L, t.getAmountCents());
    assertEquals("cleared", t.getClearedState());
    assertEquals(0L, t.getIsVoid());
    assertEquals(r.importRunId(), t.getImportRunId());
    assertEquals(9876543L, txn(1002).getAmountCents());
    assertEquals("reconciled", txn(1002).getClearedState());
    assertEquals(0L, txn(1011).getAmountCents());
    assertEquals("2024-12-31", txn(1011).getPostedOn());
    assertEquals(
        0, bk.dsl().fetchCount(TXN, TXN.IMPORT_RUN_ID.isNull()), "import_run_id on every txn");
    assertEquals(0, bk.dsl().fetchCount(TXN, TXN.IMPORT_RUN_ID.ne(r.importRunId())));
  }

  @Test
  void appTxnIdOrderFollowsMoneyIdOrderNotDateOrder() {
    importHappy();
    List<Long> mnyByAppId =
        bk.dsl()
            .select(TXN.MNY_ID)
            .from(TXN)
            .where(TXN.KIND.eq("standard"))
            .orderBy(TXN.ID)
            .fetch(TXN.MNY_ID);
    assertEquals(
        List.of(1001L, 1002L, 1003L, 1004L, 1005L, 1006L, 1007L, 1008L, 1010L, 1011L), mnyByAppId);
  }

  @Test
  void splitTxnKeepsItsThreeLinesInOrderAndTheyCarryTheParentsTotal() {
    importHappy();
    List<TxnSplitRecord> s = splits(txn(1003).getId());
    assertEquals(3, s.size());
    assertEquals(List.of(0L, 1L, 2L), s.stream().map(TxnSplitRecord::getLineNo).toList());
    assertEquals(categoryId(302), s.get(0).getCategoryId());
    assertEquals(categoryId(301), s.get(1).getCategoryId());
    assertNull(s.get(2).getCategoryId());
    assertEquals("CANARY_MEMO_line0", s.get(0).getMemo());
    assertEquals(-6000L, s.stream().mapToLong(TxnSplitRecord::getAmountCents).sum());
    assertEquals(categoryId(303), split(1001, 0).getCategoryId());
    assertEquals("CANARY_MEMO_split0", split(1001, 0).getMemo());
  }

  @Test
  void voidTxnIsImportedAsVoidAndLeftOutOfBalances() {
    importHappy();
    assertEquals(1L, txn(1004).getIsVoid());
    assertEquals(-1111L, txn(1004).getAmountCents());
    long balance =
        bk.dsl()
            .select(V_ACCOUNT_BALANCE.BALANCE_CENTS)
            .from(V_ACCOUNT_BALANCE)
            .where(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(accountId(102)))
            .fetchOne()
            .value1();
    assertEquals(50000L, balance, "the void -1111 does not count");
  }

  @Test
  void transferPairGetsOneSynthesisedUncategorisedSplitPerSidePointingAtEachOther() {
    importHappy();
    TxnSplitRecord a = split(1005, 0);
    TxnSplitRecord b = split(1006, 0);
    assertEquals(1, splits(txn(1005).getId()).size());
    assertEquals(1, splits(txn(1006).getId()).size());
    assertEquals(-50000L, a.getAmountCents());
    assertEquals(50000L, b.getAmountCents());
    assertNull(a.getCategoryId());
    assertNull(b.getCategoryId());
    assertEquals(b.getId(), a.getTransferSplitId());
    assertEquals(a.getId(), b.getTransferSplitId());
    assertEquals(0, a.getLineNo());
  }

  @Test
  void voidTransferPairIsLinkedAndCountedToo() {
    ImportResult r =
        run(
            valid()
                .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
                .txn(1002, 101, "2024-02-01", -700)
                .set("txn", 1002, "is_void", 1)
                .txn(1003, 102, "2024-02-01", 700)
                .set("txn", 1003, "is_void", 1)
                .transfer(1002, 1003));
    assertEquals(1L, r.counts().get(ImportCount.TRANSFER_PAIR));
    assertEquals(2L, r.counts().get(ImportCount.TRANSFER_SPLIT_SYNTHESISED));
    assertEquals(split(1003, 0).getId(), split(1002, 0).getTransferSplitId());
    assertEquals(split(1002, 0).getId(), split(1003, 0).getTransferSplitId());
  }

  @Test
  void transferWithStagedSplitsStops() {
    assertStops(
        ImportException.Reason.TRANSFER_HAS_SPLITS,
        valid()
            .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
            .txn(1002, 101, "2024-02-01", -100)
            .txn(1003, 102, "2024-02-01", 100)
            .transfer(1002, 1003)
            .split(1002, 0, null, -100, null));
  }

  @Test
  void splitTransferLinksTheSplitLineAndTheOtherTxnsOnlySplit() {
    importHappy();
    TxnSplitRecord line = split(1007, 1);
    TxnSplitRecord other = split(1008, 0);
    assertEquals(other.getId(), line.getTransferSplitId());
    assertEquals(line.getId(), other.getTransferSplitId());
    assertNull(line.getCategoryId());
    assertNull(other.getCategoryId());
    assertNull(split(1007, 0).getTransferSplitId());
    assertEquals(1, splits(txn(1008).getId()).size());
  }

  @Test
  void reciprocalSplitTransfersMakeOnePairCountedOnce() {
    ImportResult r =
        run(
            valid()
                .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
                .txn(1002, 101, "2024-02-01", -100)
                .split(1002, 0, null, -100, null)
                .txn(1003, 102, "2024-02-01", 100)
                .split(1003, 0, null, 100, null)
                .splitTransfer(1002, 0, 1003)
                .splitTransfer(1003, 0, 1002));
    assertEquals(1L, r.counts().get(ImportCount.SPLIT_TRANSFER_PAIR));
    assertEquals(split(1003, 0).getId(), split(1002, 0).getTransferSplitId());
    assertEquals(split(1002, 0).getId(), split(1003, 0).getTransferSplitId());
  }

  @Test
  void splitTransferLineWithACategoryStops() {
    assertStops(
        ImportException.Reason.SPLIT_TRANSFER_CATEGORISED,
        valid()
            .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
            .txn(1002, 101, "2024-02-01", -100)
            .split(1002, 0, 301L, -100, null)
            .txn(1003, 102, "2024-02-01", 100)
            .split(1003, 0, null, 100, null)
            .splitTransfer(1002, 0, 1003));
  }

  @Test
  void splitTransferTargetWithTwoSplitsStops() {
    assertStops(
        ImportException.Reason.SPLIT_TRANSFER_TARGET,
        valid()
            .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
            .txn(1002, 101, "2024-02-01", -100)
            .split(1002, 0, null, -100, null)
            .txn(1003, 102, "2024-02-01", 100)
            .split(1003, 0, null, 60, null)
            .split(1003, 1, null, 40, null)
            .splitTransfer(1002, 0, 1003));
  }

  @Test
  void splitTransferTargetWithACategorisedSplitStops() {
    assertStops(
        ImportException.Reason.SPLIT_TRANSFER_TARGET,
        valid()
            .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
            .txn(1002, 101, "2024-02-01", -100)
            .split(1002, 0, null, -100, null)
            .txn(1003, 102, "2024-02-01", 100)
            .split(1003, 0, 301L, 100, null)
            .splitTransfer(1002, 0, 1003));
  }

  @Test
  void splitTransferTargetSplitNotEqualToItsAmountStops() {
    assertStops(
        ImportException.Reason.SPLIT_TRANSFER_TARGET,
        valid()
            .account(102, "CANARY_ACCT_TWO", "bank", "2024-01-01", 0)
            .txn(1002, 101, "2024-02-01", -100)
            .split(1002, 0, null, -100, null)
            .txn(1003, 102, "2024-02-01", 100)
            .split(1003, 0, null, 90, null)
            .splitTransfer(1002, 0, 1003));
  }

  @Test
  void txnAndSplitClassificationsCarryTheirClassificationAndValue() {
    importHappy();
    long t1001 = txn(1001).getId();
    var rows =
        bk.dsl()
            .selectFrom(TXN_CLASSIFICATION)
            .orderBy(TXN_CLASSIFICATION.TXN_ID, TXN_CLASSIFICATION.CLASSIFICATION_ID)
            .fetch();
    assertEquals(3, rows.size());
    assertEquals(
        1,
        bk.dsl()
            .fetchCount(
                TXN_CLASSIFICATION,
                TXN_CLASSIFICATION.TXN_ID.eq(t1001),
                TXN_CLASSIFICATION.CLASSIFICATION_ID.eq(classificationId(701)),
                TXN_CLASSIFICATION.VALUE_ID.eq(valueId(601))));
    assertEquals(
        1,
        bk.dsl()
            .fetchCount(
                TXN_CLASSIFICATION,
                TXN_CLASSIFICATION.TXN_ID.eq(t1001),
                TXN_CLASSIFICATION.CLASSIFICATION_ID.eq(classificationId(702)),
                TXN_CLASSIFICATION.VALUE_ID.eq(valueId(604))));
    assertEquals(
        1,
        bk.dsl()
            .fetchCount(
                TXN_CLASSIFICATION,
                TXN_CLASSIFICATION.TXN_ID.eq(txn(1002).getId()),
                TXN_CLASSIFICATION.CLASSIFICATION_ID.eq(classificationId(702)),
                TXN_CLASSIFICATION.VALUE_ID.eq(valueId(603))));
    assertEquals(2, bk.dsl().fetchCount(SPLIT_CLASSIFICATION));
    assertEquals(
        1,
        bk.dsl()
            .fetchCount(
                SPLIT_CLASSIFICATION,
                SPLIT_CLASSIFICATION.SPLIT_ID.eq(split(1003, 1).getId()),
                SPLIT_CLASSIFICATION.CLASSIFICATION_ID.eq(classificationId(701)),
                SPLIT_CLASSIFICATION.VALUE_ID.eq(valueId(602))));
    assertEquals(
        1,
        bk.dsl()
            .fetchCount(
                SPLIT_CLASSIFICATION,
                SPLIT_CLASSIFICATION.SPLIT_ID.eq(split(1003, 0).getId()),
                SPLIT_CLASSIFICATION.CLASSIFICATION_ID.eq(classificationId(702)),
                SPLIT_CLASSIFICATION.VALUE_ID.eq(valueId(603))));
  }

  // ---- checks ----

  @Test
  void everyAppCheckViewIsEmptyAfterTheImport() {
    importHappy();
    List<String> views =
        bk.dsl()
            .fetch(
                "select name from sqlite_master where type = 'view' and name like 'v\\_chk\\_%' escape '\\'")
            .getValues(0, String.class);
    assertFalse(views.isEmpty());
    for (String v : views) {
      assertEquals(0, bk.dsl().fetchCount(org.jooq.impl.DSL.table(org.jooq.impl.DSL.name(v))), v);
    }
  }

  @Test
  void appBalancesEqualStagingBalancesForEveryAccount() throws Exception {
    Path staging = happy().path();
    bk.removeDefault("asset");
    MnyImport.run(bk.book, staging, bk.log);
    int compared = 0;
    try (var c = io.github.seud0nym.moneyredux.server.book.ReadOnlyFile.connect(staging);
        var st = c.createStatement();
        var rs = st.executeQuery("select account_id, balance_cents from v_account_balance")) {
      while (rs.next()) {
        long app =
            bk.dsl()
                .select(V_ACCOUNT_BALANCE.BALANCE_CENTS)
                .from(V_ACCOUNT_BALANCE)
                .where(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(accountId(rs.getLong(1))))
                .fetchOne()
                .value1();
        assertEquals(rs.getLong(2), app);
        compared++;
      }
    }
    assertEquals(6, compared);
    assertEquals(
        1234500L + 9876543L - 2500 - 6000 - 50000 - 30000,
        bk.dsl()
            .select(V_ACCOUNT_BALANCE.BALANCE_CENTS)
            .from(V_ACCOUNT_BALANCE)
            .where(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(accountId(101)))
            .fetchOne()
            .value1());
  }

  @Test
  void splitsNotSummingToTheirTxnFailTheAppCheckAndRollBack() {
    assertStops(
        ImportException.Reason.CHECK_FAILED,
        valid().txn(1002, 101, "2024-02-01", -3000).split(1002, 0, null, -2000, null));
    assertTrue(logged().contains("event=import.check_failed"));
  }

  @Test
  void aWriteRejectedByTheAppSchemaRollsEverythingBack() {
    // Two top-level values of one classification with the same name: the app forbids it.
    assertStops(
        ImportException.Reason.WRITE_FAILED,
        valid()
            .classification(701, "CANARY_CLS_One", 1)
            .classificationValue(601, 701L, null, "CANARY_CV_Dup")
            .classificationValue(602, 701L, null, "CANARY_CV_Dup"));
  }

  // ---- edges and preconditions ----

  @Test
  void emptyStagingImportsAnEmptyRunWithEveryCountZero() {
    ImportResult r = run(staging());
    assertEquals(ImportCount.values().length, r.counts().size());
    assertTrue(r.counts().values().stream().allMatch(v -> v == 0L));
    assertEquals(1, bk.dsl().fetchCount(IMPORT_RUN));
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT));
    assertEquals(0, bk.dsl().fetchCount(TXN));
  }

  @Test
  void secondImportIntoTheSameBookIsAReimportAndTheFirstIsKept() {
    ImportResult first = run(valid());
    assertFalse(first.reimport());
    ImportResult again = run(valid());
    assertTrue(again.reimport(), "the same file again is a re-import (ReimportTest)");
    assertEquals(2, bk.dsl().fetchCount(IMPORT_RUN));
    assertEquals(1, bk.dsl().fetchCount(ACCOUNT));
    assertEquals(1, bk.dsl().fetchCount(PAYEE));
  }

  @Test
  void firstImportRecordsTheMoneyFileIdentity() {
    run(valid());
    assertEquals(
        StagingFixture.IDENTITY,
        bk.dsl().select(BOOK.MNY_IDENTITY).from(BOOK).fetchOne(BOOK.MNY_IDENTITY));
  }

  @Test
  void stagingWithoutTheMoneyFileIdentityStops() {
    assertStops(
        ImportException.Reason.SOURCE_IDENTITY_MISSING,
        valid().exec("delete from meta where key = 'source_identity'"));
  }

  @Test
  void importIntoABookWithoutItsBookRowStops() {
    bk.dsl().deleteFrom(BOOK).execute();
    assertStops(ImportException.Reason.NO_BOOK, valid());
  }

  @Test
  void stagingSchemaVersionInMetaOtherThanEightStops() {
    assertStops(ImportException.Reason.STAGING_VERSION, valid().setMeta("schema_version", "6"));
  }

  @Test
  void stagingUserVersionOtherThanEightStops() {
    assertStops(ImportException.Reason.STAGING_VERSION, valid().setUserVersion(6));
  }

  @Test
  void missingStagingFileStops() {
    assertStops(ImportException.Reason.STAGING_NOT_FOUND, tmp.resolve("CANARY_missing.sqlite"));
    assertFalse(Files.exists(tmp.resolve("CANARY_missing.sqlite")), "not created by the import");
  }

  @Test
  void stagingFileOfRandomBytesIsUnreadable() throws Exception {
    byte[] junk = new byte[4096];
    new Random(25).nextBytes(junk);
    Path file = tmp.resolve("stg-junk.sqlite");
    Files.write(file, junk);
    assertStops(ImportException.Reason.STAGING_UNREADABLE, file);
    assertArrayEquals(junk, Files.readAllBytes(file));
  }

  @Test
  void sqliteFileWithoutTheStagingTablesIsUnreadable() throws Exception {
    Path file = tmp.resolve("stg-empty.sqlite");
    try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
        var st = c.createStatement()) {
      st.execute("create table unrelated (x integer)");
    }
    assertStops(ImportException.Reason.STAGING_UNREADABLE, file);
  }

  @Test
  void stagingFileIsNotWrittenByTheImport() throws Exception {
    Path staging = happy().path();
    bk.removeDefault("asset");
    byte[] before = Files.readAllBytes(staging);
    long mtime = Files.getLastModifiedTime(staging).toMillis();
    Set<String> names = names(tmp);
    MnyImport.run(bk.book, staging, bk.log);
    assertArrayEquals(before, Files.readAllBytes(staging));
    assertEquals(mtime, Files.getLastModifiedTime(staging).toMillis());
    Set<String> after = names(tmp);
    after.removeIf(n -> n.startsWith("book.db"));
    names.removeIf(n -> n.startsWith("book.db"));
    assertEquals(names, after, "no journal or other file appears beside staging");
  }

  private static Set<String> names(Path dir) throws Exception {
    try (Stream<Path> s = Files.list(dir)) {
      return s.map(p -> p.getFileName().toString()).collect(Collectors.toSet());
    }
  }

  @Test
  void failedImportLeavesNoRowsFromTheRunEvenAfterManyWrites() {
    // Everything valid up to the final check: all tables are written, then the check rolls back.
    StagingFixture fx = happy();
    fx.txn(1099, 101, "2024-06-01", -3000).split(1099, 0, null, -2000, null);
    bk.removeDefault("asset");
    assertStops(ImportException.Reason.CHECK_FAILED, fx);
  }
}
