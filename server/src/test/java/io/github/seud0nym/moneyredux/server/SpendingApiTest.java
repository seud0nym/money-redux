package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Spending by top-level category (GET /api/spending?from=&amp;to=) over a seeded book with a fixed
 * today of 2025-01-10 and an AUD base currency. Synthetic data, canary strings.
 */
class SpendingApiTest extends ScheduleApiTestBase {

  private String bank;

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    bank = account("CANARY_CHEQUE", "bank");
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private JsonNode spending(String query) throws Exception {
    JsonNode s = get("/api/spending" + query, 200);
    assertNoCanaryLogged();
    return s;
  }

  private void assertNoCanaryLogged() {
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY_"), "canary in log");
  }

  /** The entries as "name:cents" strings, in response order; the uncategorised one is "null". */
  private static List<String> entries(JsonNode s) {
    List<String> out = new ArrayList<>();
    for (JsonNode c : s.get("categories")) {
      out.add(c.get("name").asText() + ":" + c.get("spentCents").asLong());
    }
    return out;
  }

  private List<String> entriesNow() throws Exception {
    return entries(spending(""));
  }

  private void assertBadRequest(String query, String field) throws Exception {
    JsonNode e = get("/api/spending" + query, 400);
    assertEquals("BAD_REQUEST", e.get("code").asText(), query);
    assertEquals(field, e.get("params").get("field").asText(), query);
    assertNoCanaryLogged();
  }

  private String expense(String name) throws SQLException {
    return category(name, null, 0);
  }

  /** A line of a transaction; categoryUid may be null (uncategorised). Returns the line's uid. */
  private String split(String txnUid, int lineNo, long cents, String categoryUid)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id, memo)"
            + " values (?, ?, ?, ?, ?, 'CANARY_LINE')",
        uid,
        id("txn", txnUid),
        lineNo,
        cents,
        categoryUid == null ? null : id("category", categoryUid));
    return uid;
  }

  /** A one-line standard transaction. */
  private String spend(String accountUid, String date, long cents, String categoryUid)
      throws SQLException {
    String t = txn(accountUid, date, cents);
    split(t, 0, cents, categoryUid);
    return t;
  }

  private void spend(long cents, String categoryUid) throws SQLException {
    spend(bank, "2025-01-05", cents, categoryUid);
  }

  /** Both sides of a transfer of cents out of fromTxn's account into toAccount. */
  private void transfer(String fromTxn, int lineNo, long cents, String toAccount)
      throws SQLException {
    String toTxn = txn(toAccount, "2025-01-05", cents);
    String from = split(fromTxn, lineNo, -cents, null);
    String to = split(toTxn, 0, cents, null);
    exec("update txn_split set transfer_split_id = ? where uid = ?", id("txn_split", to), from);
    exec("update txn_split set transfer_split_id = ? where uid = ?", id("txn_split", from), to);
  }

  /** An investment transaction header and detail; returns the txn uid. */
  private String investment(
      String accountUid, String activity, long amountCents, String categoryUid)
      throws SQLException {
    String uid = txn(accountUid, "2025-01-05", amountCents);
    exec("update txn set kind = 'investment' where uid = ?", uid);
    Long securityId = null;
    if (activity.equals("buy")) {
      String security = Uid.next();
      exec(
          "insert into security(uid, name, kind, currency_code)"
              + " values (?, 'CANARY_SECURITY', 'share', 'AUD')",
          security);
      securityId = id("security", security);
    }
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        id("txn", uid),
        securityId,
        activity,
        Math.abs(amountCents),
        categoryUid == null ? null : id("category", categoryUid));
    return uid;
  }

  /** A cash leg line on cashTxn pointing at the investment transaction. */
  private void cashLeg(String cashTxn, long cents, String investmentTxn) throws SQLException {
    String line = split(cashTxn, 0, cents, null);
    exec(
        "update txn_split set investment_txn_id = ? where uid = ?", id("txn", investmentTxn), line);
  }

  /** An activity in a new investment account, its cash leg in the bank account. */
  private void activityWithCash(String activity, long cents, String categoryUid)
      throws SQLException {
    String shares = account("CANARY_SHARES_" + Uid.next(), "investment");
    String inv = investment(shares, activity, 0, categoryUid);
    cashLeg(txn(bank, "2025-01-05", cents), cents, inv);
  }

  private void setRole(String categoryUid, String role) throws SQLException {
    exec("update category set role = ? where uid = ?", role, categoryUid);
  }

  // ---- response and dates ----------------------------------------------------------------------

  @Test
  void aBookWithNoBaseCurrencySaysSo() throws Exception {
    exec("delete from book");

    assertEquals("NO_BASE_CURRENCY", get("/api/spending", 409).get("code").asText());
  }

  @Test
  void emptyBookReturnsBaseCurrencyDefaultDatesAndNoCategories() throws Exception {
    JsonNode s = spending("");
    assertEquals("AUD", s.get("currency").asText());
    assertEquals("2024-12-12", s.get("fromOn").asText());
    assertEquals("2025-01-10", s.get("toOn").asText());
    assertEquals(0, s.get("categories").size());
    assertEquals(0, s.get("omittedAccounts").asLong());
  }

  @Test
  void entryCarriesTopCategoryUidNameAndPositiveSpentCents() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(-1234, food);
    JsonNode c = spending("").get("categories").get(0);
    assertEquals(food, c.get("uid").asText());
    assertEquals("CANARY_FOOD", c.get("name").asText());
    assertEquals(1234, c.get("spentCents").asLong());
  }

  @Test
  void defaultPeriodIsThirtyDaysEndingTodayBothInclusive() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(bank, "2024-12-11", -1, food);
    spend(bank, "2024-12-12", -20, food);
    spend(bank, "2025-01-10", -300, food);
    spend(bank, "2025-01-11", -4000, food);
    assertEquals(List.of("CANARY_FOOD:320"), entriesNow());
  }

  @Test
  void explicitPeriodIncludesBothEndsAcrossYearEnd() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(bank, "2023-12-30", -1, food);
    spend(bank, "2023-12-31", -20, food);
    spend(bank, "2024-01-01", -300, food);
    spend(bank, "2024-01-02", -4000, food);
    JsonNode s = spending("?from=2023-12-31&to=2024-01-01");
    assertEquals("2023-12-31", s.get("fromOn").asText());
    assertEquals("2024-01-01", s.get("toOn").asText());
    assertEquals(List.of("CANARY_FOOD:320"), entries(s));
    assertEquals(List.of("CANARY_FOOD:20"), entries(spending("?from=2023-12-31&to=2023-12-31")));
  }

  @Test
  void missingFromIsTwentyNineDaysBeforeToIncludingLeapDay() throws Exception {
    JsonNode s = spending("?to=2024-03-01");
    assertEquals("2024-02-01", s.get("fromOn").asText());
    assertEquals("2024-03-01", s.get("toOn").asText());
  }

  @Test
  void missingToIsToday() throws Exception {
    JsonNode s = spending("?from=2024-06-30");
    assertEquals("2024-06-30", s.get("fromOn").asText());
    assertEquals("2025-01-10", s.get("toOn").asText());
  }

  @Test
  void badDatesAndReversedPeriodAreRefusedNamingTheField() throws Exception {
    assertBadRequest("?from=CANARY_MEMO", "from");
    assertBadRequest("?from=2025-02-30", "from");
    assertBadRequest("?from=2025-1-1", "from");
    assertBadRequest("?to=2025-13-01", "to");
    assertBadRequest("?from=2025-01-01&to=CANARY_MEMO", "to");
    assertBadRequest("?from=2025-01-02&to=2025-01-01", "from");
    assertBadRequest("?from=2025-01-11", "from");
  }

  // ---- categories and ordering -----------------------------------------------------------------

  @Test
  void subcategoriesAtBothDepthsAreAddedIntoTheirTopCategory() throws Exception {
    String top = expense("CANARY_TOP");
    String sub = category("CANARY_SUB", top, 1);
    String subSub = category("CANARY_SUBSUB", sub, 2);
    spend(-1, top);
    spend(-20, sub);
    spend(-300, subSub);
    assertEquals(List.of("CANARY_TOP:321"), entriesNow());
  }

  @Test
  void splitTransactionCountsEachLineUnderItsOwnCategory() throws Exception {
    String food = expense("CANARY_FOOD");
    String fuel = expense("CANARY_FUEL");
    String t = txn(bank, "2025-01-05", -1001);
    split(t, 0, -667, food);
    split(t, 1, -334, fuel);
    assertEquals(List.of("CANARY_FOOD:667", "CANARY_FUEL:334"), entriesNow());
  }

  @Test
  void entriesAreLargestFirstWithTiesByNameIgnoringCase() throws Exception {
    spend(-100, expense("CANARY_B"));
    spend(-100, expense("CANARY_a"));
    spend(-900, expense("CANARY_z"));
    spend(50, expense("CANARY_REFUNDED"));
    assertEquals(
        List.of("CANARY_z:900", "CANARY_a:100", "CANARY_B:100", "CANARY_REFUNDED:-50"),
        entriesNow());
  }

  @Test
  void refundsLowerACategoryAndAZeroNetHasNoEntry() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(-1000, food);
    spend(1, food);
    String zero = expense("CANARY_ZERO");
    spend(-500, zero);
    spend(500, category("CANARY_SUB", zero, 1));
    assertEquals(List.of("CANARY_FOOD:999"), entriesNow());
  }

  @Test
  void incomeCategoriesAreNotCounted() throws Exception {
    String income = Uid.next();
    exec(
        "insert into category(uid, depth, kind, name) values (?, 0, 'income', 'CANARY_INCOME')",
        income);
    spend(5000, income);
    spend(-70, income);
    assertEquals(List.of(), entriesNow());
  }

  @Test
  void uncategorisedMoneyOutIsOneEntryWithoutUidAndMoneyInDoesNotNetAgainstIt() throws Exception {
    spend(-100, null);
    spend(-23, null);
    spend(9999, null);
    JsonNode s = spending("");
    assertEquals(1, s.get("categories").size());
    JsonNode c = s.get("categories").get(0);
    assertTrue(c.has("uid") && c.get("uid").isNull());
    assertTrue(c.has("name") && c.get("name").isNull());
    assertEquals(123, c.get("spentCents").asLong());
  }

  // ---- what is counted -------------------------------------------------------------------------

  @Test
  void voidTransactionsAreNotCounted() throws Exception {
    String t = txn(bank, "2025-01-05", -500, 1);
    split(t, 0, -500, expense("CANARY_FOOD"));
    split(t, 1, -5, null);
    assertEquals(List.of(), entriesNow());
  }

  @Test
  void closedAccountsAreCounted() throws Exception {
    String closed = account("CANARY_CLOSED", "bank");
    exec("update account set closed_on = '2025-01-06' where uid = ?", closed);
    spend(closed, "2025-01-05", -42, expense("CANARY_FOOD"));
    assertEquals(List.of("CANARY_FOOD:42"), entriesNow());
  }

  @Test
  void openingBalancesAndValuationsAreNotCounted() throws Exception {
    String food = expense("CANARY_FOOD");
    String opening = spend(bank, "2025-01-05", -100, null);
    exec("update txn set kind = 'opening' where uid = ?", opening);
    String asset = account("CANARY_OTHER", "asset");
    String valuation = spend(asset, "2025-01-05", -200, food);
    exec("update txn set kind = 'valuation' where uid = ?", valuation);
    assertEquals(List.of(), entriesNow());
  }

  @Test
  void transfersAreNotCountedOnEitherSide() throws Exception {
    String savings = account("CANARY_SAVINGS", "bank");
    transfer(txn(bank, "2025-01-05", -700), 0, 700, savings);
    assertEquals(List.of(), entriesNow());
  }

  @Test
  void loanPaymentCountsInterestButNotPrincipal() throws Exception {
    String loan = account("CANARY_LOAN", "loan");
    String payment = txn(bank, "2025-01-05", -1000);
    split(payment, 0, -150, expense("CANARY_INTEREST"));
    transfer(payment, 1, 850, loan);
    assertEquals(List.of("CANARY_INTEREST:150"), entriesNow());
  }

  // ---- investment cash legs --------------------------------------------------------------------

  @Test
  void otherExpenseCashLegCountsUnderTheActivitysCategoryRolledUp() throws Exception {
    String fees = expense("CANARY_FEES");
    setRole(expense("CANARY_ROLE"), "investment_other_expense");
    activityWithCash("other_expense", -250, category("CANARY_SUB", fees, 1));
    assertEquals(List.of("CANARY_FEES:250"), entriesNow());
  }

  @Test
  void otherExpenseWithoutCategoryCountsUnderTheRoleCategory() throws Exception {
    String top = expense("CANARY_TOP");
    setRole(category("CANARY_ROLE", top, 1), "investment_other_expense");
    activityWithCash("other_expense", -250, null);
    assertEquals(List.of("CANARY_TOP:250"), entriesNow());
  }

  @Test
  void otherExpenseWithNoCategoryOrRoleCategoryIsUncategorised() throws Exception {
    activityWithCash("other_expense", -250, null);
    spend(-5, null);
    assertEquals(List.of("null:255"), entriesNow());
  }

  @Test
  void otherExpenseCashLegOnTheInvestmentTransactionItselfIsCounted() throws Exception {
    String shares = account("CANARY_SHARES", "investment");
    String inv = investment(shares, "other_expense", -80, expense("CANARY_FEES"));
    cashLeg(inv, -80, inv);
    assertEquals(List.of("CANARY_FEES:80"), entriesNow());
  }

  @Test
  void otherInvestmentCashLegsAreNotCounted() throws Exception {
    setRole(expense("CANARY_ROLE"), "investment_other_expense");
    activityWithCash("buy", -5000, null);
    activityWithCash("dividend", 300, null);
    assertEquals(List.of(), entriesNow());
  }

  // ---- currencies ------------------------------------------------------------------------------

  @Test
  void otherCurrencyAccountsAreLeftOutAndThoseWithCountedLinesAreNumbered() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(-10, food);
    String usd = account("CANARY_USD", "bank", "USD");
    spend(usd, "2025-01-05", -1000, food);
    spend(usd, "2025-01-06", -2000, null);
    spend(account("CANARY_USD_REFUND", "bank", "USD"), "2025-01-05", 30, food);
    spend(account("CANARY_USD_UNCAT", "bank", "USD"), "2025-01-05", -40, null);
    // None of these has a counted line in the period.
    spend(account("CANARY_USD_OLD", "bank", "USD"), "2024-12-11", -50, food);
    spend(account("CANARY_USD_IN", "bank", "USD"), "2025-01-05", 60, null);
    String voided = txn(account("CANARY_USD_VOID", "bank", "USD"), "2025-01-05", -70, 1);
    split(voided, 0, -70, food);
    JsonNode s = spending("");
    assertEquals(List.of("CANARY_FOOD:10"), entries(s));
    assertEquals(3, s.get("omittedAccounts").asLong());
  }

  // ---- exactness -------------------------------------------------------------------------------

  @Test
  void sumsBeyondDoublePrecisionAreExact() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(-9_007_199_254_740_993L, food);
    spend(-2, category("CANARY_SUB", food, 1));
    assertEquals(List.of("CANARY_FOOD:9007199254740995"), entriesNow());
  }

  private void assertOverflowIsInternalError() throws Exception {
    JsonNode e = get("/api/spending", 500);
    assertEquals("INTERNAL_ERROR", e.get("code").asText());
    assertNoCanaryLogged();
  }

  @Test
  void overflowWithinACategoryIsAnError() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(-Long.MAX_VALUE, food);
    spend(-Long.MAX_VALUE, food);
    assertOverflowIsInternalError();
  }

  @Test
  void overflowWhenRollingSubcategoriesUpIsAnError() throws Exception {
    String food = expense("CANARY_FOOD");
    spend(-Long.MAX_VALUE, food);
    spend(-Long.MAX_VALUE, category("CANARY_SUB", food, 1));
    assertOverflowIsInternalError();
  }

  @Test
  void spentAmountThatCannotBeNegatedIsAnError() throws Exception {
    spend(Long.MIN_VALUE, expense("CANARY_FOOD"));
    assertOverflowIsInternalError();
  }

  // ---- OpenAPI ---------------------------------------------------------------------------------

  @Test
  void openApiDescriptionHasTheSpendingPath() throws Exception {
    assertTrue(get("/api/openapi.json", 200).get("paths").has("/api/spending"));
  }

  @Test
  void ordinaryLinesAreReadByAccountAndDateNotByScanningTheBook() throws Exception {
    String sql =
        SpendingHandler.linesQuery(
                org.jooq.impl.DSL.using(org.jooq.SQLDialect.SQLITE), "2024-12-12", TODAY)
            .getSQL(org.jooq.conf.ParamType.INLINED);
    StringBuilder plan = new StringBuilder();
    try (var st = conn.createStatement();
        var rs = st.executeQuery("explain query plan " + sql)) {
      while (rs.next()) {
        plan.append(rs.getString("detail")).append('\n');
      }
    }
    assertTrue(
        plan.toString().contains("txn_register (account_id=? AND posted_on>?"), plan::toString);
    assertTrue(plan.toString().contains("(txn_id=?)"), plan::toString);
  }
}
