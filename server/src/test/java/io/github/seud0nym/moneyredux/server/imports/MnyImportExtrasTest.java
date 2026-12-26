package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE_MONTH;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN_RATE;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOT_DISPOSAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SAVINGS_GOAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.records.InvestmentLotRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.InvestmentTxnRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.ScheduleRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.ScheduleSplitRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnRecord;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import org.jooq.Table;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Staging to app import of investments, loans, schedules, budgets and savings goals (issue #26):
 * docs/schema-design.md, 3.5 to 3.7 and 6. Synthetic canary data only; every test's log and console
 * are checked for leaks afterwards.
 */
class MnyImportExtrasTest {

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
      assertFalse(log.contains(tmp.toString()), "no path in the log");
    } finally {
      bk.close();
    }
  }

  // ---- helpers ----

  private StagingFixture staging() {
    return StagingFixture.create(tmp, "stg" + (fixtureCount++) + ".sqlite");
  }

  /**
   * A bank account 101 (opening 100,000.00) linked to investment account 102, security 501 priced
   * 5.00 on 2024-03-01, and a buy of 10 units for 50.00 in 102 whose cash leg is txn 1001 in 101.
   */
  private StagingFixture withBuy() {
    return staging()
        .account(101, "CANARY_BANK", "bank", "2024-01-01", 10_000_000)
        .account(102, "CANARY_INVEST", "investment", "2024-01-01", 0)
        .set("account", 102, "related_account_id", 101L)
        .security(501, "CANARY_SECURITY")
        .set("security", 501, "kind", "managed_fund")
        .price(501, "2024-03-01", 5_000_000)
        .inv(2001, 102, "2024-02-01", 501L, 1, 5000, 10_000_000L, 5_000_000L)
        .set("investment_txn", 2001, "transfer_txn_id", 1001L)
        .set("investment_txn", 2001, "commission_cents", 0L)
        .set("investment_txn", 2001, "src_lot_type", 1L)
        .txn(1001, 101, "2024-02-01", -5000)
        .split(1001, 0, null, -5000, null)
        .holding(102, 501, 10_000_000);
  }

  private ImportResult run(StagingFixture fx) {
    return MnyImport.run(bk.book, fx.path(), bk.log);
  }

  private void assertStops(ImportException.Reason reason, StagingFixture fx) {
    Path staging = fx.path();
    ImportException e =
        assertThrows(ImportException.class, () -> MnyImport.run(bk.book, staging, bk.log));
    assertEquals(reason, e.reason());
    for (Table<?> t :
        List.<Table<?>>of(
            IMPORT_RUN,
            ACCOUNT,
            TXN,
            SECURITY,
            INVESTMENT_TXN,
            INVESTMENT_LOT,
            LOAN,
            SCHEDULE,
            BUDGET_GROUP,
            BUDGET_LINE,
            SAVINGS_GOAL)) {
      assertEquals(0, bk.dsl().fetchCount(t), "table " + t.getName() + " is empty");
    }
    assertTrue(bk.logged().contains("import_reason=" + reason.name()));
  }

  private long id(Table<?> table, long mnyId) {
    return bk.dsl()
        .select(table.field("id", Long.class))
        .from(table)
        .where(table.field("mny_id", Long.class).eq(mnyId))
        .fetchSingle()
        .value1();
  }

  private InvestmentTxnRecord detail(long mnyId) {
    return bk.dsl()
        .selectFrom(INVESTMENT_TXN)
        .where(INVESTMENT_TXN.TXN_ID.eq(id(TXN, mnyId)))
        .fetchSingle();
  }

  private ScheduleRecord schedule(long mnyId) {
    return bk.dsl().selectFrom(SCHEDULE).where(SCHEDULE.MNY_ID.eq(mnyId)).fetchSingle();
  }

  private List<ScheduleSplitRecord> lines(long scheduleMnyId) {
    return bk.dsl()
        .selectFrom(SCHEDULE_SPLIT)
        .where(SCHEDULE_SPLIT.SCHEDULE_ID.eq(id(SCHEDULE, scheduleMnyId)))
        .orderBy(SCHEDULE_SPLIT.LINE_NO)
        .fetch();
  }

  // ---- investments ----

  @Test
  void buyBecomesAnInvestmentTxnWithItsDetailAndCashLeg() {
    ImportResult r = run(withBuy());

    TxnRecord head = bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(2001L)).fetchSingle();
    assertEquals("investment", head.getKind());
    assertEquals(0L, head.getAmountCents());
    assertEquals("uncleared", head.getClearedState());
    assertEquals(id(ACCOUNT, 102), head.getAccountId());
    assertEquals(0, bk.dsl().fetchCount(TXN_SPLIT, TXN_SPLIT.TXN_ID.eq(head.getId())));

    InvestmentTxnRecord d = detail(2001);
    assertEquals("buy", d.getActivity());
    assertEquals(id(SECURITY, 501), d.getSecurityId());
    assertEquals(1_000_000_000L, d.getQuantityE8(), "10 units x 10^8");
    assertEquals(50_000_000_000L, d.getPriceE10(), "5.00 x 10^10");
    assertEquals(5000L, d.getTotalCents());
    assertEquals(0L, d.getCommissionCents());
    assertNull(d.getLotMethod(), "Money's lot type codes are not known");

    long cashSplit =
        bk.dsl()
            .select(TXN_SPLIT.ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(id(TXN, 1001)))
            .fetchSingle()
            .value1();
    assertEquals(
        head.getId(),
        bk.dsl()
            .select(TXN_SPLIT.INVESTMENT_TXN_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.ID.eq(cashSplit))
            .fetchSingle()
            .value1());

    var sec = bk.dsl().selectFrom(SECURITY).where(SECURITY.MNY_ID.eq(501L)).fetchSingle();
    assertEquals("CANARY_SECURITY", sec.getName());
    assertEquals("managed_fund", sec.getKind(), "as staged");
    assertEquals("AUD", sec.getCurrencyCode());
    var price = bk.dsl().selectFrom(SECURITY_PRICE).fetchSingle();
    assertEquals(50_000_000_000L, price.getPriceE10());
    assertEquals("import", price.getSource());

    assertEquals(1L, r.count(ImportCount.SECURITY));
    assertEquals(1L, r.count(ImportCount.SECURITY_PRICE));
    assertEquals(1L, r.count(ImportCount.INVESTMENT_TXN));
    assertEquals(1L, r.count(ImportCount.INVESTMENT_CASH_LEG));
    assertEquals(1L, r.count(ImportCount.INVESTMENT_LOT_TYPE_DROPPED));
    assertEquals(1L, r.count(ImportCount.TXN), "the investment txn counts as INVESTMENT_TXN only");
  }

  @Test
  void quantityAboveTwoToTheThirtyOneMicrosIsReadWhole() {
    // 3,000 units: 3 x 10^9 in staging's x 10^6, past a 32-bit int.
    run(
        withBuy()
            .set("investment_txn", 2001, "quantity_e6", 3_000_000_000L)
            .exec("update holding set quantity_e6 = 3000000000"));
    assertEquals(300_000_000_000L, detail(2001).getQuantityE8());
  }

  @Test
  void sellAndDividendAmountsAreStoredBySizeAndDividendNeedsNoSecurity() {
    run(
        withBuy()
            .inv(2002, 102, "2024-02-10", 501L, 2, -2000, 4_000_000L, 5_000_000L)
            .inv(2003, 102, "2024-02-11", null, 3, -300, null, null)
            .exec("update holding set quantity_e6 = 6000000"));
    assertEquals("sell", detail(2002).getActivity());
    assertEquals(2000L, detail(2002).getTotalCents());
    assertEquals("dividend", detail(2003).getActivity());
    assertNull(detail(2003).getSecurityId());
    assertEquals(300L, detail(2003).getTotalCents());
  }

  @Test
  void transferPairPointsBothWays() {
    ImportResult r =
        run(
            withBuy()
                .account(103, "CANARY_INVEST_TWO", "investment", "2024-01-01", 0)
                .inv(2010, 102, "2024-02-20", 501L, 33, 0, 4_000_000L, null)
                .inv(2011, 103, "2024-02-20", 501L, 32, 0, 4_000_000L, null)
                .set("investment_txn", 2010, "transfer_investment_id", 2011L)
                .set("investment_txn", 2011, "transfer_investment_id", 2010L)
                .exec("update holding set quantity_e6 = 6000000")
                .holding(103, 501, 4_000_000));
    assertEquals(id(TXN, 2011), detail(2010).getTransferTxnId());
    assertEquals(id(TXN, 2010), detail(2011).getTransferTxnId());
    assertEquals(1L, r.count(ImportCount.INVESTMENT_TRANSFER_PAIR));
  }

  @Test
  void transferThatDoesNotPointBackStops() {
    assertStops(
        ImportException.Reason.INVESTMENT_TRANSFER_UNPAIRED,
        withBuy()
            .account(103, "CANARY_INVEST_TWO", "investment", "2024-01-01", 0)
            .inv(2010, 102, "2024-02-20", 501L, 33, 0, 4_000_000L, null)
            .inv(2011, 103, "2024-02-20", 501L, 32, 0, 4_000_000L, null)
            .set("investment_txn", 2010, "transfer_investment_id", 2011L));
  }

  @Test
  void unknownActivityCodeStops() {
    assertStops(
        ImportException.Reason.INVESTMENT_ACTIVITY_UNKNOWN,
        withBuy().set("investment_txn", 2001, "src_act", 99L));
  }

  @Test
  void buyWithoutASecurityStops() {
    assertStops(
        ImportException.Reason.SECURITY_MISSING,
        withBuy().set("investment_txn", 2001, "src_security_id", null));
  }

  @Test
  void securityThatIsNotStagedStops() {
    assertStops(
        ImportException.Reason.SECURITY_MISSING,
        withBuy().set("investment_txn", 2001, "src_security_id", 999L));
  }

  @Test
  void sellWithAPositiveAmountStops() {
    assertStops(
        ImportException.Reason.INVESTMENT_AMOUNT_SIGN,
        withBuy().inv(2002, 102, "2024-02-10", 501L, 2, 2000, 1_000_000L, 5_000_000L));
  }

  @Test
  void negativeQuantityStops() {
    assertStops(
        ImportException.Reason.INVESTMENT_NEGATIVE,
        withBuy().set("investment_txn", 2001, "quantity_e6", -1L));
  }

  @Test
  void categorisedCashLegStops() {
    assertStops(
        ImportException.Reason.INVESTMENT_CASH_LEG,
        withBuy()
            .category(301, null, "CANARY_CAT", "expense")
            .exec("update txn_split set category_id = 301 where txn_id = 1001"));
  }

  @Test
  void cashTxnUsedByTwoActivitiesStops() {
    assertStops(
        ImportException.Reason.INVESTMENT_CASH_LEG,
        withBuy()
            .inv(2003, 102, "2024-02-11", null, 3, -300, null, null)
            .set("investment_txn", 2003, "transfer_txn_id", 1001L));
  }

  @Test
  void lotsKeepTheirOpenAndCloseAndALotPartOfItsBuyGetsItsShareOfTheCost() {
    ImportResult r =
        run(
            withBuy()
                .inv(2002, 102, "2024-02-10", 501L, 2, -2000, 4_000_000L, 5_000_000L)
                .exec("update holding set quantity_e6 = 6000000")
                // Money splits the buy's lot on the sale: 4 units closed, 6 still open.
                .lot(1, 102, 501, 4_000_000, "2024-02-01", "2024-02-10", 2001L, 2002L)
                .lot(2, 102, 501, 6_000_000, "2024-02-01", null, 2001L, null)
                .set("investment_lot", 1, "src_open_lot_id", 2L)
                // An empty lot (Money keeps one for a short sale) and one with no opening txn.
                .lot(3, 102, 501, 0, "2024-02-01", null, 2001L, null)
                .lot(4, 102, 501, 1_000_000, "2024-01-15", null, null, null));
    InvestmentLotRecord closed =
        bk.dsl().selectFrom(INVESTMENT_LOT).where(INVESTMENT_LOT.MNY_ID.eq(1L)).fetchSingle();
    assertEquals(400_000_000L, closed.getQuantityE8());
    assertEquals(id(TXN, 2001), closed.getOpenTxnId());
    assertEquals(2000L, closed.getCostCents(), "4 of the buy's 10 units: 40% of 50.00");
    var disposal = bk.dsl().selectFrom(LOT_DISPOSAL).fetchSingle();
    assertEquals(closed.getId(), disposal.getLotId());
    assertEquals(id(TXN, 2002), disposal.getCloseTxnId());
    assertEquals("2024-02-10", disposal.getClosedOn());
    assertEquals(400_000_000L, disposal.getQuantityE8());

    InvestmentLotRecord open =
        bk.dsl().selectFrom(INVESTMENT_LOT).where(INVESTMENT_LOT.MNY_ID.eq(2L)).fetchSingle();
    assertEquals(3000L, open.getCostCents());
    InvestmentLotRecord orphan =
        bk.dsl().selectFrom(INVESTMENT_LOT).where(INVESTMENT_LOT.MNY_ID.eq(4L)).fetchSingle();
    assertNull(orphan.getOpenTxnId());
    assertNull(orphan.getCostCents());
    assertEquals("2024-01-15", orphan.getOpenedOn());

    assertEquals(3L, r.count(ImportCount.INVESTMENT_LOT));
    assertEquals(1L, r.count(ImportCount.INVESTMENT_LOT_EMPTY));
    assertEquals(1L, r.count(ImportCount.INVESTMENT_LOT_WITHOUT_OPEN_TXN));
    assertEquals(2L, r.count(ImportCount.INVESTMENT_LOT_COST_SHARED));
    assertEquals(1L, r.count(ImportCount.INVESTMENT_LOT_CHAIN_DROPPED));
    assertEquals(1L, r.count(ImportCount.LOT_DISPOSAL));
  }

  @Test
  void lotWithNoDateStops() {
    assertStops(
        ImportException.Reason.LOT_UNUSABLE,
        withBuy().lot(1, 102, 501, 1_000_000, null, null, null, null));
  }

  @Test
  void holdingThatDiffersFromStagingStops() {
    assertStops(
        ImportException.Reason.HOLDING_MISMATCH,
        withBuy().exec("update holding set quantity_e6 = 9000000"));
  }

  @Test
  void voidActivityIsImportedButLeftOutOfTheHolding() {
    run(
        withBuy()
            .inv(2002, 102, "2024-02-10", 501L, 1, 1000, 2_000_000L, 5_000_000L)
            .set("investment_txn", 2002, "is_void", 1L));
    assertEquals(
        1L, bk.dsl().select(TXN.IS_VOID).from(TXN).where(TXN.MNY_ID.eq(2002L)).fetchOne().value1());
  }

  @Test
  void accountValueThatDiffersFromStagingStops() {
    // Staging's view is the reference; one that disagrees with the app's figures stops the import.
    assertStops(
        ImportException.Reason.ACCOUNT_VALUE_MISMATCH,
        withBuy()
            .exec("drop view v_account_value")
            .exec(
                "create view v_account_value as select account_id, balance_cents + 1 as value_cents"
                    + " from v_account_balance"));
  }

  /**
   * Issue 237: 179.811243 units at 95.920893 is exactly 1724765.4999999999 cents. Staging stores
   * the exact value (1724765), so the import's own check agrees instead of stopping with
   * ACCOUNT_VALUE_MISMATCH.
   */
  @Test
  void holdingOnTheRoundingEdgeImportsAndStagingValueIsExact() throws Exception {
    Path staged =
        staging()
            .account(101, "CANARY_BANK", "bank", "2024-01-01", 10_000_000)
            .account(102, "CANARY_INVEST", "investment", "2024-01-01", 0)
            .set("account", 102, "related_account_id", 101L)
            .security(501, "CANARY_SECURITY")
            .price(501, "2024-03-01", 95_920_893)
            .inv(2001, 102, "2024-02-01", 501L, 1, 1_724_765, 179_811_243L, 95_920_893L)
            .set("investment_txn", 2001, "transfer_txn_id", 1001L)
            .set("investment_txn", 2001, "commission_cents", 0L)
            .set("investment_txn", 2001, "src_lot_type", 1L)
            .txn(1001, 101, "2024-02-01", -1_724_765)
            .split(1001, 0, null, -1_724_765, null)
            .holding(102, 501, 179_811_243)
            .path();

    ImportResult r = MnyImport.run(bk.book, staged, bk.log);
    assertEquals(1L, r.count(ImportCount.INVESTMENT_TXN));

    try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + staged);
        java.sql.Statement st = c.createStatement();
        java.sql.ResultSet rs =
            st.executeQuery(
                "SELECT cash_cents, related_cash_cents, holdings_cents, value_cents"
                    + " FROM v_account_value WHERE account_id = 102")) {
      assertTrue(rs.next());
      long cash = rs.getLong(1) + rs.getLong(2);
      assertEquals(1_724_765L, rs.getLong(3), "the exact value, not 1724766");
      assertEquals(cash + 1_724_765L, rs.getLong(4));
    }
  }

  @Test
  void unpricedHoldingMakesBothValuesUnknownAndTheImportPasses() {
    ImportResult r = run(withBuy().exec("delete from security_price"));
    assertEquals(0L, r.count(ImportCount.SECURITY_PRICE));
  }

  @Test
  void bookWithASecurityIsRefused() {
    bk.dsl()
        .insertInto(SECURITY)
        .set(SECURITY.UID, Uid.next())
        .set(SECURITY.NAME, "CANARY_EXISTING")
        .set(SECURITY.KIND, "share")
        .set(SECURITY.CURRENCY_CODE, "AUD")
        .execute();
    StagingFixture fx = withBuy();
    Path staging = fx.path();
    ImportException e =
        assertThrows(ImportException.class, () -> MnyImport.run(bk.book, staging, bk.log));
    assertEquals(ImportException.Reason.BOOK_NOT_EMPTY, e.reason());
  }

  @Test
  void bookWhoseBaseCurrencyHasNoCentsIsRefused() {
    // Staging holds amounts in hundredths; a yen book would store them 100 times too large.
    bk.dsl().update(BOOK).set(BOOK.BASE_CURRENCY_CODE, "JPY").execute();
    assertStops(ImportException.Reason.BASE_CURRENCY_NOT_CENTS, withBuy());
  }

  // ---- loans and schedules ----

  /**
   * Bank 101, loan 103 opened 2024-01-01 owing 10,000.00 at 6%, interest category 302, and schedule
   * 601 paying 200.00 a month from 101 on the 15th.
   */
  private StagingFixture withLoan() {
    return staging()
        .account(101, "CANARY_BANK", "bank", "2024-01-01", 10_000_000)
        .account(103, "CANARY_LOAN", "loan", "2024-01-01", -1_000_000)
        .category(302, null, "CANARY_INTEREST", "expense")
        .loan(103, 6_000_000L, 20_000L, 302L)
        .schedule(601, 101L, -20_000, "monthly", 1, "2024-02-15", "2024-02-15")
        .set("schedule", 601, "month_day", 15L);
  }

  /**
   * As {@link #withLoan}, the schedule's lines worked out from the loan's terms by staging; the
   * test adds them.
   */
  private StagingFixture withLoanPayment() {
    return withLoan().set("schedule", 601, "amount_method", "loan");
  }

  @Test
  void loanWithoutALinkedPaymentScheduleIsManualAndKeepsStagingsLines() {
    ImportResult r =
        run(withLoan().scheduleSplit(601, 0, null, -15_000).scheduleSplit(601, 1, 302L, -5_000));
    var loan = bk.dsl().selectFrom(LOAN).fetchSingle();
    assertEquals(id(ACCOUNT, 103), loan.getAccountId());
    assertEquals("manual", loan.getInterestRule());
    assertEquals(20_000L, loan.getPaymentCents());
    assertEquals(id(CATEGORY, 302), loan.getInterestCategoryId());
    var rate = bk.dsl().selectFrom(LOAN_RATE).fetchSingle();
    assertEquals("2024-01-01", rate.getEffectiveOn());
    assertEquals(6_000_000L, rate.getAnnualRateE6());
    ScheduleRecord sc = schedule(601);
    assertEquals("fixed", sc.getAmountMethod());
    List<ScheduleSplitRecord> lines = lines(601);
    assertEquals(2, lines.size());
    assertNull(lines.get(0).getLoanPart());
    assertNull(lines.get(0).getTransferAccountId());
    assertEquals(1L, r.count(ImportCount.LOAN));
    assertEquals(1L, r.count(ImportCount.LOAN_RATE));
    assertEquals(1L, r.count(ImportCount.LOAN_INTEREST_MANUAL));
  }

  @Test
  void oneOfMoneysHeadingsAsTheCategoryOfALoanOrScheduleLineIsNone() {
    ImportResult r =
        run(
            withLoan()
                .grouping(401, "CANARY_OUT", "expense")
                .exec("update loan set interest_category_id = 401")
                .scheduleSplit(601, 0, 401L, -15_000)
                .scheduleSplit(601, 1, 302L, -5_000));
    assertNull(bk.dsl().selectFrom(LOAN).fetchSingle().getInterestCategoryId());
    assertNull(lines(601).get(0).getCategoryId());
    assertEquals(id(CATEGORY, 302), lines(601).get(1).getCategoryId());
    assertEquals(1L, r.count(ImportCount.LOAN_CATEGORY_GROUPING));
    assertEquals(1L, r.count(ImportCount.SCHEDULE_SPLIT_CATEGORY_GROUPING));
  }

  @Test
  void monthlyLoanPaymentIsWorkedOutAndMatchesStaging() {
    // Interest on 10,000.00 at 6% for a month: 50.00; principal 150.00.
    ImportResult r =
        run(
            withLoanPayment()
                .scheduleTransferLine(601, 0, 103, -15_000)
                .scheduleSplit(601, 1, 302L, -5_000));
    assertEquals("monthly_rate", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
    assertEquals("loan", schedule(601).getAmountMethod());
    List<ScheduleSplitRecord> lines = lines(601);
    assertEquals("principal", lines.get(0).getLoanPart());
    assertEquals(id(ACCOUNT, 103), lines.get(0).getTransferAccountId());
    assertEquals("interest", lines.get(1).getLoanPart());
    assertEquals(id(CATEGORY, 302), lines.get(1).getCategoryId());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_LOAN_PAYMENT));
    assertEquals(0L, r.count(ImportCount.LOAN_INTEREST_MANUAL));
  }

  @Test
  void loanPaymentWhoseStagedSplitTheAppWorksOutDifferentlyStops() {
    assertStops(
        ImportException.Reason.SCHEDULE_MISMATCH,
        withLoanPayment()
            .scheduleTransferLine(601, 0, 103, -14_000)
            .scheduleSplit(601, 1, 302L, -6_000));
  }

  @Test
  void weeklyLoanPaymentIsDaily365() {
    // Weekly interest on 10,000.00 at 6%: 10,000 x 6% x 7 / 365 = 11.51.
    run(
        withLoanPayment()
            .exec("update schedule set frequency = 'weekly', month_day = null where id = 601")
            .scheduleTransferLine(601, 0, 103, -18_849)
            .scheduleSplit(601, 1, 302L, -1_151));
    assertEquals("daily_365", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
  }

  @Test
  void quarterlyLoanPaymentIsManualAndKeepsItsLines() {
    run(
        withLoanPayment()
            .set("schedule", 601, "interval_count", 3)
            .scheduleTransferLine(601, 0, 103, -5_000)
            .scheduleSplit(601, 1, 302L, -15_000));
    assertEquals("manual", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
    assertEquals("fixed", schedule(601).getAmountMethod());
    ScheduleSplitRecord principal = lines(601).get(0);
    assertEquals(-5_000L, principal.getAmountCents());
    assertEquals(id(ACCOUNT, 103), principal.getTransferAccountId());
    assertNull(principal.getLoanPart());
  }

  @Test
  void loanPaymentStagingCouldNotWorkOutIsManualAndKeepsItsLines() {
    // Money's own template lines: a rule for the loan would give other figures and stop the import.
    ImportResult r =
        run(withLoan().scheduleTransferLine(601, 0, 103, -20_000).scheduleSplit(601, 1, 302L, 0));
    assertEquals("manual", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
    assertEquals("fixed", schedule(601).getAmountMethod());
    assertEquals(id(ACCOUNT, 103), lines(601).get(0).getTransferAccountId());
    assertEquals(1L, r.count(ImportCount.LOAN_INTEREST_MANUAL));
  }

  @Test
  void loanWhoseNextPaymentIsDueOnTheDayItOpenedIsManualAndKeepsItsLines() {
    // Staging counts the opening debt before that day; the app's balance before it is nothing.
    ImportResult r =
        run(
            withLoanPayment()
                .set("account", 103, "opened_on", "2024-02-15")
                .scheduleTransferLine(601, 0, 103, -15_000)
                .scheduleSplit(601, 1, 302L, -5_000));
    assertEquals("manual", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
    assertEquals("fixed", schedule(601).getAmountMethod());
    assertEquals(-5_000L, lines(601).get(1).getAmountCents());
    assertEquals(1L, r.count(ImportCount.LOAN_INTEREST_MANUAL));
  }

  @Test
  void loanWhoseNextPaymentIsDueTheDayAfterItOpenedIsWorkedOut() {
    run(
        withLoanPayment()
            .set("account", 103, "opened_on", "2024-02-14")
            .scheduleTransferLine(601, 0, 103, -15_000)
            .scheduleSplit(601, 1, 302L, -5_000));
    assertEquals("monthly_rate", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
  }

  @Test
  void twoLoansWithTheSameInterestCategoryEachHaveTheirOwnPaymentSchedule() {
    ImportResult r =
        run(
            withLoanPayment()
                .scheduleTransferLine(601, 0, 103, -15_000)
                .scheduleSplit(601, 1, 302L, -5_000)
                .account(104, "CANARY_LOAN_2", "loan", "2024-01-01", -500_000)
                .loan(104, 12_000_000L, 10_000L, 302L)
                .schedule(602, 101L, -10_000, "monthly", 1, "2024-02-20", "2024-02-20")
                .set("schedule", 602, "month_day", 20L)
                .set("schedule", 602, "amount_method", "loan")
                .scheduleTransferLine(602, 0, 104, -5_000)
                .scheduleSplit(602, 1, 302L, -5_000));
    assertEquals(2, bk.dsl().fetchCount(LOAN, LOAN.INTEREST_RULE.eq("monthly_rate")));
    assertEquals(id(ACCOUNT, 103), lines(601).get(0).getTransferAccountId());
    assertEquals(id(ACCOUNT, 104), lines(602).get(0).getTransferAccountId());
    assertEquals(2L, r.count(ImportCount.SCHEDULE_LOAN_PAYMENT));
  }

  @Test
  void scheduleThatPaysTwoLoansIsThePaymentOfNeither() {
    run(
        withLoanPayment()
            .account(104, "CANARY_LOAN_2", "loan", "2024-01-01", -500_000)
            .loan(104, 12_000_000L, 10_000L, 302L)
            .scheduleTransferLine(601, 0, 103, -10_000)
            .scheduleSplit(601, 1, 302L, -5_000)
            .scheduleTransferLine(601, 2, 104, -5_000));
    assertEquals(2, bk.dsl().fetchCount(LOAN, LOAN.INTEREST_RULE.eq("manual")));
    assertEquals("fixed", schedule(601).getAmountMethod());
    assertEquals(id(ACCOUNT, 104), lines(601).get(2).getTransferAccountId());
  }

  @Test
  void transferAmongTheLinesOfAnyScheduleKeepsItsAccount() {
    run(
        withLoan()
            .account(104, "CANARY_SAVINGS", "bank", "2024-01-01", 0)
            .scheduleTransferLine(601, 0, 104, -5_000)
            .scheduleSplit(601, 1, 302L, -15_000));
    List<ScheduleSplitRecord> lines = lines(601);
    assertEquals(id(ACCOUNT, 104), lines.get(0).getTransferAccountId());
    assertNull(lines.get(0).getLoanPart());
    assertNull(lines.get(1).getTransferAccountId());
  }

  @Test
  void transferLineWithACategoryStops() {
    assertStops(
        ImportException.Reason.SCHEDULE_TRANSFER_LINE,
        withLoanPayment()
            .scheduleTransferLine(601, 0, 103, -20_000)
            .exec("update schedule_split set category_id = 302"));
  }

  @Test
  void scheduleKeepsItsFields() {
    ImportResult r =
        run(
            withLoan()
                .payee(201, "CANARY_PAYEE", null, false)
                .set("schedule", 601, "payee_id", 201L)
                .set("schedule", 601, "memo", "CANARY_MEMO")
                .set("schedule", 601, "end_on", "2025-12-15")
                .set("schedule", 601, "max_occurrences", 30L)
                .set("schedule", 601, "occurrences_done", 2L)
                .set("schedule", 601, "auto_enter", 1L)
                .set("schedule", 601, "auto_enter_days", 3L)
                .schedule(602, null, -1_000, "semi_monthly", 1, "2024-01-01", "2024-03-01")
                .exec("update schedule set month_day = 1, month_day_2 = 16 where id = 602")
                .set("schedule", 602, "is_active", 0L));
    ScheduleRecord sc = schedule(601);
    assertEquals(id(ACCOUNT, 101), sc.getAccountId());
    assertEquals(id(PAYEE, 201), sc.getPayeeId());
    assertEquals("CANARY_MEMO", sc.getMemo());
    assertEquals(-20_000L, sc.getAmountCents());
    assertEquals("monthly", sc.getFrequency());
    assertEquals(15L, sc.getMonthDay());
    assertEquals("2024-02-15", sc.getStartOn());
    assertEquals("2024-02-15", sc.getNextDueOn());
    assertEquals("2025-12-15", sc.getEndOn());
    assertEquals(30L, sc.getMaxOccurrences());
    assertEquals(2L, sc.getOccurrencesDone());
    assertEquals(1L, sc.getAutoEnter());
    assertEquals(3L, sc.getAutoEnterDays());
    assertEquals(1L, sc.getIsActive());
    ScheduleRecord other = schedule(602);
    assertNull(other.getAccountId());
    assertEquals(16L, other.getMonthDay_2());
    assertEquals(0L, other.getAutoEnterDays());
    assertEquals(0L, other.getIsActive());
    assertEquals(2L, r.count(ImportCount.SCHEDULE));
  }

  // ---- bill links and amount methods ----

  /** Schedule 601 of {@link #withLoan} with a payment txn 1001 on 2024-01-15 linked to it. */
  private StagingFixture withLinkedPayment() {
    return withLoan()
        .txn(1001, 101, "2024-01-15", -20_000)
        .split(1001, 0, null, -20_000, null)
        .set("txn", 1001, "schedule_id", 601L)
        .set("txn", 1001, "schedule_occurrence_on", "2024-01-15");
  }

  private TxnRecord appTxn(long mnyId) {
    return bk.dsl().selectFrom(TXN).where(TXN.MNY_ID.eq(mnyId)).fetchSingle();
  }

  /** A plain monthly schedule 601 from bank 101, with no loan and no transfer account. */
  private StagingFixture withPlainSchedule() {
    return staging()
        .account(101, "CANARY_BANK", "bank", "2024-01-01", 10_000_000)
        .schedule(601, 101L, -20_000, "monthly", 1, "2024-02-15", "2024-02-15")
        .set("schedule", 601, "month_day", 15L);
  }

  @Test
  void enteredBillPaymentIsLinkedToItsScheduleAndOccurrence() {
    ImportResult r = run(withLinkedPayment());
    TxnRecord t = appTxn(1001);
    assertEquals(id(SCHEDULE, 601), t.getScheduleId());
    assertEquals("2024-01-15", t.getScheduleOccurrenceOn());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_LINK));
  }

  @Test
  void voidBillPaymentKeepsItsLink() {
    ImportResult r = run(withLinkedPayment().set("txn", 1001, "is_void", 1L));
    TxnRecord t = appTxn(1001);
    assertEquals(id(SCHEDULE, 601), t.getScheduleId());
    assertEquals("2024-01-15", t.getScheduleOccurrenceOn());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_LINK));
  }

  @Test
  void linkWithoutAnOccurrenceDateIsDroppedAndCounted() {
    ImportResult r = run(withLinkedPayment().set("txn", 1001, "schedule_occurrence_on", null));
    TxnRecord t = appTxn(1001);
    assertNull(t.getScheduleId());
    assertNull(t.getScheduleOccurrenceOn());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_LINK_NO_OCCURRENCE));
    assertEquals(0L, r.count(ImportCount.SCHEDULE_LINK));
  }

  @Test
  void linkToAScheduleTheImportDidNotWriteIsDroppedAndCounted() {
    ImportResult r = run(withLinkedPayment().set("txn", 1001, "schedule_id", 699L));
    TxnRecord t = appTxn(1001);
    assertNull(t.getScheduleId());
    assertNull(t.getScheduleOccurrenceOn());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_LINK_SCHEDULE_SKIPPED));
    assertEquals(0L, r.count(ImportCount.SCHEDULE_LINK));
  }

  @Test
  void fixedScheduleStaysFixedWithNoEstimateCount() {
    run(withPlainSchedule().set("schedule", 601, "amount_method", "fixed"));
    ScheduleRecord sc = schedule(601);
    assertEquals("fixed", sc.getAmountMethod());
    assertNull(sc.getEstimateCount());
  }

  @Test
  void cardSpendingScheduleKeepsItsMethodAndPassesTheNextBillCheck() {
    run(withPlainSchedule().set("schedule", 601, "amount_method", "card_spending"));
    ScheduleRecord sc = schedule(601);
    assertEquals("card_spending", sc.getAmountMethod());
    assertNull(sc.getEstimateCount());
    assertEquals(-20_000L, sc.getAmountCents());
  }

  @Test
  void averageScheduleKeepsItsMethodAndEstimateCountAndPassesTheNextBillCheck() {
    run(
        withPlainSchedule()
            .set("schedule", 601, "amount_method", "average")
            .set("schedule", 601, "estimate_count", 3L));
    ScheduleRecord sc = schedule(601);
    assertEquals("average", sc.getAmountMethod());
    assertEquals(3L, sc.getEstimateCount());
    assertEquals(-20_000L, sc.getAmountCents());
  }

  @Test
  void loanMethodOnAManualLoanIsImportedAsFixedAndCounted() {
    ImportResult r =
        run(
            withLoan()
                .set("schedule", 601, "amount_method", "loan")
                .scheduleSplit(601, 0, null, -15_000)
                .scheduleSplit(601, 1, 302L, -5_000));
    assertEquals("manual", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
    ScheduleRecord sc = schedule(601);
    assertEquals("fixed", sc.getAmountMethod());
    assertNull(sc.getEstimateCount());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_LOAN_METHOD_FIXED));
  }

  @Test
  void loanMethodOnAMonthlyRateLoanStaysLoan() {
    ImportResult r =
        run(
            withLoanPayment()
                .scheduleTransferLine(601, 0, 103, -15_000)
                .scheduleSplit(601, 1, 302L, -5_000));
    assertEquals("monthly_rate", bk.dsl().selectFrom(LOAN).fetchSingle().getInterestRule());
    assertEquals("loan", schedule(601).getAmountMethod());
    assertEquals(0L, r.count(ImportCount.SCHEDULE_LOAN_METHOD_FIXED));
  }

  @Test
  void scheduledTransferWithoutLinesGetsOneTransferLine() {
    ImportResult r =
        run(
            staging()
                .account(101, "CANARY_BANK", "bank", "2024-01-01", 0)
                .account(104, "CANARY_SAVINGS", "bank", "2024-01-01", 0)
                .schedule(603, 101L, -5_000, "monthly", 1, "2024-02-01", "2024-02-01")
                .set("schedule", 603, "transfer_account_id", 104L));
    List<ScheduleSplitRecord> lines = lines(603);
    assertEquals(1, lines.size());
    assertEquals(-5_000L, lines.get(0).getAmountCents());
    assertEquals(id(ACCOUNT, 104), lines.get(0).getTransferAccountId());
    assertNull(lines.get(0).getLoanPart());
    assertEquals(1L, r.count(ImportCount.SCHEDULE_TRANSFER_SPLIT_SYNTHESISED));
  }

  @Test
  void scheduledTransferWithTwoUncategorisedLinesStops() {
    assertStops(
        ImportException.Reason.SCHEDULE_TRANSFER_LINE,
        staging()
            .account(101, "CANARY_BANK", "bank", "2024-01-01", 0)
            .account(104, "CANARY_SAVINGS", "bank", "2024-01-01", 0)
            .schedule(603, 101L, -5_000, "monthly", 1, "2024-02-01", "2024-02-01")
            .set("schedule", 603, "transfer_account_id", 104L)
            .scheduleSplit(603, 0, null, -2_000)
            .scheduleSplit(603, 1, null, -3_000));
  }

  @Test
  void negativeOccurrencesDoneStops() {
    assertStops(
        ImportException.Reason.SCHEDULE_OCCURRENCES_NEGATIVE,
        withLoan().set("schedule", 601, "occurrences_done", -1L));
  }

  @Test
  void schedulePaidToANameVariationStops() {
    assertStops(
        ImportException.Reason.PAYEE_ALIAS_IN_USE,
        withLoan()
            .payee(201, "CANARY_PAYEE", null, false)
            .payee(202, "CANARY_VARIATION", 201L, true)
            .set("schedule", 601, "payee_id", 202L));
  }

  @Test
  void activeScheduleWithAllItsOccurrencesDoneIsCountedAsEnded() {
    ImportResult r =
        run(
            withLoan()
                .set("schedule", 601, "max_occurrences", 3L)
                .set("schedule", 601, "occurrences_done", 3L));
    assertEquals(1L, r.count(ImportCount.SCHEDULE_ENDED));
  }

  @Test
  void activeScheduleWhoseNextDateIsPastItsEndIsCountedAsEnded() {
    // Staging keeps it active until its end date has passed; the app already shows no bill.
    ImportResult r = run(withLoan().set("schedule", 601, "end_on", "2024-02-01"));
    assertEquals(1L, r.count(ImportCount.SCHEDULE_ENDED));
    assertEquals(1, bk.dsl().fetchCount(SCHEDULE));
  }

  // ---- budget and savings goals ----

  private StagingFixture withBudget() {
    return staging()
        .category(301, null, "CANARY_FOOD", "expense")
        .budget(701, true, "2024-07-01")
        .budget(702, false, null)
        .budgetGroup(711, 701, "expense", "CANARY_GROUP")
        .budgetGroup(712, 702, "income", "CANARY_OLD_GROUP")
        // 100.00 a week: 100 x 365.25 / 7 / 12 = 434.82 a month.
        .budgetItem(721, 701, 711L, 301L, -10_000L, "weekly", 1, -43_482L)
        .budgetItem(722, 701, null, null, null, null, null, -1_000L)
        .set("budget_item", 722, "is_custom", 1L)
        .set("budget_item", 722, "name", "CANARY_LINE")
        .budgetMonth(722, 1, -6_000)
        .budgetMonth(722, 12, -6_000)
        .budgetItem(723, 702, 712L, null, 5L, "monthly", 1, 5L)
        .set("budget_item", 723, "name", "CANARY_OLD_LINE")
        .goal(731, "CANARY_GOAL", "2025-06-30", 500_000L);
  }

  @Test
  void aBudgetLineForOneOfMoneysHeadingsIsANamedLine() {
    ImportResult r =
        run(
            withBudget()
                .grouping(401, "CANARY_OUT", "expense")
                .set("budget_item", 721, "category_id", 401L)
                .set("budget_item", 722, "category_id", 401L)
                // Not in the live budget, so dropped and not counted here.
                .set("budget_item", 723, "category_id", 401L));
    var lines = bk.dsl().selectFrom(BUDGET_LINE).orderBy(BUDGET_LINE.MNY_ID).fetch();
    assertEquals(List.of("#721", "CANARY_LINE"), lines.map(l -> l.getName()));
    assertNull(lines.get(0).getCategoryId());
    assertNull(lines.get(1).getCategoryId());
    assertEquals(2L, r.count(ImportCount.BUDGET_LINE_CATEGORY_GROUPING));
    assertEquals(1L, r.count(ImportCount.BUDGET_LINE_NAME_STAND_IN));
  }

  /**
   * A Money import never loads the budget group seed (docs/schema-design.md, section 7): the book's
   * groups are the live budget's own, each with its Money id, even when one has a starter group's
   * kind and name, and none at all when the live budget has none. "Expenses" and "Income" are the
   * starter seed's names on purpose, not canaries: they must not be mapped onto seeded groups.
   */
  @Test
  void budgetGroupsAreMoneysOwnAndNeverSeeded() {
    run(
        withBudget()
            .budgetGroup(713, 701, "expense", "Expenses")
            .budgetGroup(714, 701, "income", "Income"));
    assertEquals(3, bk.dsl().fetchCount(BUDGET_GROUP));
    assertEquals(0, bk.dsl().fetchCount(BUDGET_GROUP, BUDGET_GROUP.MNY_ID.isNull()));
    assertEquals(
        List.of(0L, 1L, 2L),
        bk.dsl()
            .select(BUDGET_GROUP.SORT_ORDER)
            .from(BUDGET_GROUP)
            .orderBy(BUDGET_GROUP.MNY_ID)
            .fetch(BUDGET_GROUP.SORT_ORDER));
  }

  @Test
  void liveBudgetWithNoGroupsLeavesTheBookWithNone() {
    ImportResult r = run(staging().budget(701, true, null));
    assertEquals(0, bk.dsl().fetchCount(BUDGET_GROUP));
    assertEquals(0L, r.count(ImportCount.BUDGET_GROUP));
  }

  @Test
  void liveBudgetIsImportedAndTheLeftoverIsDropped() {
    ImportResult r = run(withBudget());
    assertEquals(7L, bk.dsl().selectFrom(BOOK).fetchSingle().getBudgetStartMonth());
    var group = bk.dsl().selectFrom(BUDGET_GROUP).fetchSingle();
    assertEquals("expense", group.getKind());
    assertEquals("CANARY_GROUP", group.getName());
    var weekly = bk.dsl().selectFrom(BUDGET_LINE).where(BUDGET_LINE.MNY_ID.eq(721L)).fetchSingle();
    assertEquals(group.getId(), weekly.getGroupId());
    assertEquals(id(CATEGORY, 301), weekly.getCategoryId());
    assertEquals(-10_000L, weekly.getAmountCents());
    assertEquals("weekly", weekly.getFrequency());
    assertEquals(1L, weekly.getIntervalCount());
    assertEquals(0L, weekly.getIsCustom());
    var custom = bk.dsl().selectFrom(BUDGET_LINE).where(BUDGET_LINE.MNY_ID.eq(722L)).fetchSingle();
    assertEquals(1L, custom.getIsCustom());
    assertEquals("CANARY_LINE", custom.getName());
    assertNull(custom.getGroupId());
    assertEquals(
        2, bk.dsl().fetchCount(BUDGET_LINE_MONTH, BUDGET_LINE_MONTH.LINE_ID.eq(custom.getId())));
    var goal = bk.dsl().selectFrom(SAVINGS_GOAL).fetchSingle();
    assertEquals("CANARY_GOAL", goal.getName());
    assertEquals(500_000L, goal.getTargetCents());
    assertEquals("2025-06-30", goal.getTargetOn());

    assertEquals(1L, r.count(ImportCount.BUDGET_SETTINGS_DROPPED));
    assertEquals(1L, r.count(ImportCount.BUDGET_LEFTOVER));
    assertEquals(1L, r.count(ImportCount.BUDGET_LEFTOVER_GROUP));
    assertEquals(1L, r.count(ImportCount.BUDGET_LEFTOVER_ITEM));
    assertEquals(1L, r.count(ImportCount.BUDGET_GROUP));
    assertEquals(2L, r.count(ImportCount.BUDGET_LINE));
    assertEquals(2L, r.count(ImportCount.BUDGET_LINE_MONTH));
    assertEquals(1L, r.count(ImportCount.SAVINGS_GOAL));
  }

  @Test
  void unnamedLineAndGoalGetTheirMoneyIdAndANonPositiveGoalAmountIsDropped() {
    ImportResult r =
        run(
            withBudget()
                .budgetItem(724, 701, 711L, null, -100L, "monthly", 1, -100L)
                .set("budget_item", 724, "linked_item_id", 721L)
                .goal(732, null, null, 0L));
    assertEquals(
        "#724",
        bk.dsl()
            .select(BUDGET_LINE.NAME)
            .from(BUDGET_LINE)
            .where(BUDGET_LINE.MNY_ID.eq(724L))
            .fetchOne()
            .value1());
    var goal = bk.dsl().selectFrom(SAVINGS_GOAL).where(SAVINGS_GOAL.MNY_ID.eq(732L)).fetchSingle();
    assertEquals("#732", goal.getName());
    assertNull(goal.getTargetCents());
    assertEquals(1L, r.count(ImportCount.BUDGET_LINE_NAME_STAND_IN));
    assertEquals(1L, r.count(ImportCount.BUDGET_LINE_LINK_DROPPED));
    assertEquals(1L, r.count(ImportCount.SAVINGS_GOAL_NAME_STAND_IN));
    assertEquals(1L, r.count(ImportCount.SAVINGS_GOAL_TARGET_DROPPED));
  }

  @Test
  void liveLineInALeftoverBudgetsGroupStops() {
    assertStops(
        ImportException.Reason.BUDGET_LINE_GROUP_MISSING,
        withBudget().set("budget_item", 721, "group_id", 712L));
  }

  @Test
  void budgetGroupOfKindOtherStops() {
    assertStops(
        ImportException.Reason.BUDGET_GROUP_OTHER,
        withBudget().budgetGroup(713, 701, "other", "CANARY_OTHER"));
  }

  @Test
  void lineThatIsNotCustomWithoutAFrequencyStops() {
    assertStops(
        ImportException.Reason.BUDGET_LINE_INCOMPLETE,
        withBudget().set("budget_item", 721, "frequency", null));
  }

  @Test
  void lineStartingOnADateThatDoesNotExistStops() {
    assertStops(
        ImportException.Reason.BUDGET_DATE_INVALID,
        withBudget().set("budget_item", 721, "starts_on", "2024-02-30"));
  }

  @Test
  void goalOnADateThatDoesNotExistStops() {
    assertStops(
        ImportException.Reason.BUDGET_DATE_INVALID,
        withBudget().set("savings_goal", 731, "target_on", "2023-02-29"));
  }

  @Test
  void monthlyFigureThatDiffersFromStagingStops() {
    assertStops(
        ImportException.Reason.BUDGET_MONTHLY_MISMATCH,
        withBudget().set("budget_item", 721, "monthly_cents", -43_481L));
  }

  @Test
  void monthlyFigureFollowsMoneysRuleForEveryFrequency() {
    StagedPlanning.BudgetItem daily = item(-1_000L, "daily", 2L, false);
    assertEquals(-15_219L, BudgetWriter.monthlyCents(daily, List.of()), "10 x 365.25 / 2 / 12");
    assertEquals(
        -2_000L, BudgetWriter.monthlyCents(item(-1_000L, "semi_monthly", 1L, false), List.of()));
    assertEquals(-333L, BudgetWriter.monthlyCents(item(-1_000L, "monthly", 3L, false), List.of()));
    assertEquals(-42L, BudgetWriter.monthlyCents(item(-1_000L, "yearly", 2L, false), List.of()));
    assertNull(BudgetWriter.monthlyCents(item(-1_000L, "once", 1L, false), List.of()));
    assertEquals(
        -1_000L,
        BudgetWriter.monthlyCents(
            item(null, null, null, true),
            List.of(
                new StagedPlanning.BudgetMonth(1, 1, -6_000),
                new StagedPlanning.BudgetMonth(1, 2, -6_000))));
  }

  private static StagedPlanning.BudgetItem item(
      Long amount, String frequency, Long interval, boolean custom) {
    return new StagedPlanning.BudgetItem(
        1, 1, null, null, null, amount, custom, null, frequency, interval, null, null, null);
  }
}
