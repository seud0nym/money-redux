package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The cash-flow forecast (GET /api/forecast?until=, with account= or group= or neither) over a
 * seeded book with a fixed today of 2025-01-10 and an AUD base currency: each account's own line
 * (the start balance, transactions dated after today, the account's own schedule occurrences,
 * transfers into it from other accounts' schedules, overdue occurrences, exceptions, a loan's
 * principal per the importer's interest rule), the choice of accounts (default set, explicit list,
 * group), the total across them (transfers inside the set net out, other currencies are left out,
 * credit cards are signed), low points, and parameter errors. Synthetic data, canary strings.
 */
class ForecastApiTest extends ScheduleApiTestBase {

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** The whole response for the given accounts (in the order given). */
  private JsonNode forecast(String until, String... accountUids) throws Exception {
    return get("/api/forecast?" + query(until, accountUids), 200);
  }

  private static String query(String until, String... accountUids) {
    StringBuilder q = new StringBuilder();
    for (String a : accountUids) {
      q.append("account=").append(a).append('&');
    }
    return q.append("until=").append(until).toString();
  }

  /**
   * One account's line, for a forecast of that single (AUD) account; also checks the total equals
   * the line.
   */
  private JsonNode one(String accountUid, String until) throws Exception {
    JsonNode f = forecast(until, accountUid);
    assertEquals(1, f.get("accounts").size());
    JsonNode line = f.get("accounts").get(0);
    assertEquals(accountUid, line.get("accountUid").asText());
    assertTrue(line.get("inTotal").asBoolean());
    assertEquals(line.get("startBalanceCents").asLong(), f.get("startBalanceCents").asLong());
    assertEquals(line.get("endBalanceCents").asLong(), f.get("endBalanceCents").asLong());
    assertEquals(line.get("omittedTransfers").asLong(), f.get("omittedTransfers").asLong());
    assertEquals(0, f.get("omittedAccounts").asLong());
    assertEquals(texts(line.get("days"), "on"), texts(f.get("days"), "on"));
    assertEquals(balances(line.get("days")), balances(f.get("days")));
    return line;
  }

  private static List<Long> balances(JsonNode days) {
    List<Long> out = new ArrayList<>();
    for (JsonNode d : days) {
      out.add(d.get("balanceCents").asLong());
    }
    return out;
  }

  private static JsonNode day(JsonNode f, String on) {
    for (JsonNode d : f.get("days")) {
      if (d.get("on").asText().equals(on)) {
        return d;
      }
    }
    throw new AssertionError("no day " + on);
  }

  private static long balanceOn(JsonNode f, String on) {
    return day(f, on).get("balanceCents").asLong();
  }

  private static JsonNode lineOf(JsonNode f, String accountUid) {
    for (JsonNode a : f.get("accounts")) {
      if (a.get("accountUid").asText().equals(accountUid)) {
        return a;
      }
    }
    throw new AssertionError("no account line " + accountUid);
  }

  private static List<String> uids(JsonNode f) {
    return texts(f.get("accounts"), "accountUid");
  }

  /** Low points as "date:cents" strings. */
  private static List<String> lows(JsonNode node) {
    List<String> out = new ArrayList<>();
    for (JsonNode p : node.get("lowPoints")) {
      out.add(p.get("on").asText() + ":" + p.get("balanceCents").asLong());
    }
    return out;
  }

  private void assertBadRequest(String query, String field) throws Exception {
    JsonNode e = get("/api/forecast" + query, 400);
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals(field, e.get("params").get("field").asText());
  }

  private String group(String name, int sortOrder) throws SQLException {
    String uid = Uid.next();
    exec("insert into account_group(uid, name, sort_order) values (?, ?, ?)", uid, name, sortOrder);
    return uid;
  }

  private void putInGroup(String accountUid, String groupUid) throws SQLException {
    exec(
        "update account set account_group_id = ? where uid = ?",
        id("account_group", groupUid),
        accountUid);
  }

  private void close(String accountUid) throws SQLException {
    exec("update account set closed_on = '2024-06-01' where uid = ?", accountUid);
  }

  private void setAccount(String accountUid, String column, Object value) throws SQLException {
    exec("update account set " + column + " = ? where uid = ?", value, accountUid);
  }

  // ---- one account: balances and transactions --------------------------------------------------

  @Test
  void startsFromTodaysBalanceAndAppliesLaterTransactionsOnTheirDay() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 100_000);
    txn(a, TODAY, -2_000);
    txn(a, "2025-01-11", -999, 1);
    String later = txn(a, "2025-01-12", -5_000);
    txn(a, "2025-01-20", -7_000);

    JsonNode f = forecast("2025-01-14", a);
    JsonNode l = one(a, "2025-01-14");

    assertEquals("AUD", f.get("currency").asText());
    assertEquals(TODAY, f.get("fromOn").asText());
    assertEquals("2025-01-14", f.get("untilOn").asText());
    assertEquals("AUD", l.get("currency").asText());
    assertEquals(98_000, l.get("startBalanceCents").asLong());
    assertEquals(
        List.of("2025-01-10", "2025-01-11", "2025-01-12", "2025-01-13", "2025-01-14"),
        texts(l.get("days"), "on"));
    assertEquals(98_000, balanceOn(l, "2025-01-10"));
    assertEquals(98_000, balanceOn(l, "2025-01-11"));
    assertEquals(93_000, balanceOn(l, "2025-01-12"));
    assertEquals(93_000, balanceOn(l, "2025-01-14"));
    assertEquals(93_000, l.get("endBalanceCents").asLong());
    assertEquals(0, l.get("omittedTransfers").asLong());

    JsonNode items = day(l, "2025-01-12").get("items");
    assertEquals(1, items.size());
    assertEquals("transaction", items.get(0).get("kind").asText());
    assertEquals(later, items.get(0).get("txnUid").asText());
    assertTrue(isNull(items.get(0), "scheduleUid"));
    assertEquals("2025-01-12", items.get(0).get("dueOn").asText());
    assertEquals(-5_000, items.get(0).get("amountCents").asLong());
    assertEquals(0, day(l, "2025-01-11").get("items").size());
  }

  @Test
  void untilTodayGivesOneDay() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 1_234);

    JsonNode l = one(a, TODAY);

    assertEquals(1, l.get("days").size());
    assertEquals(1_234, l.get("endBalanceCents").asLong());
    assertEquals(1, forecast(TODAY, a).get("days").size());
  }

  // ---- one account: schedules ------------------------------------------------------------------

  @Test
  void appliesTheAccountsOwnScheduleOccurrences() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 100_000);
    String rent = schedule(a, -10_000, "monthly", 1, "2024-01-15", "2025-01-15");
    String pay = schedule(a, 20_000, "weekly", 2, "2024-12-27", "2025-01-24");

    JsonNode l = one(a, "2025-03-20");

    JsonNode items = day(l, "2025-01-15").get("items");
    assertEquals(1, items.size());
    assertEquals("schedule", items.get(0).get("kind").asText());
    assertEquals(rent, items.get(0).get("scheduleUid").asText());
    assertEquals("2025-01-15", items.get(0).get("occurrenceOn").asText());
    assertTrue(isNull(items.get(0), "txnUid"));
    assertEquals(-10_000, items.get(0).get("amountCents").asLong());
    assertEquals(90_000, balanceOn(l, "2025-01-15"));
    assertEquals(110_000, balanceOn(l, "2025-01-24"));
    assertEquals(pay, day(l, "2025-02-07").get("items").get(0).get("scheduleUid").asText());
    // Rent on 15 Jan, Feb, Mar (-30,000); pay on 24 Jan, 7 Feb, 21 Feb, 7 Mar (+80,000).
    assertEquals(150_000, l.get("endBalanceCents").asLong());
  }

  @Test
  void anOverdueOccurrenceCountsTodayAndKeepsItsDueDate() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 50_000);
    schedule(a, -1_000, "monthly", 1, "2024-11-05", "2025-01-05");

    JsonNode l = one(a, "2025-02-10");

    JsonNode items = day(l, TODAY).get("items");
    assertEquals(1, items.size());
    assertEquals("2025-01-05", items.get(0).get("dueOn").asText());
    assertEquals(49_000, balanceOn(l, TODAY));
    assertEquals(48_000, balanceOn(l, "2025-02-05"));
  }

  @Test
  void skipAndChangeExceptionsAreApplied() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -1_000, "monthly", 1, "2025-01-15", "2025-01-15");
    skipException(s, "2025-02-15");
    changeException(s, "2025-03-15", "2025-03-18", -3_000L);

    JsonNode l = one(a, "2025-03-31");

    assertEquals(-1_000, balanceOn(l, "2025-02-28"));
    assertEquals(-1_000, balanceOn(l, "2025-03-17"));
    JsonNode moved = day(l, "2025-03-18").get("items").get(0);
    assertEquals("2025-03-15", moved.get("occurrenceOn").asText());
    assertEquals(-3_000, moved.get("amountCents").asLong());
    assertEquals(-4_000, l.get("endBalanceCents").asLong());
  }

  @Test
  void inactiveSchedulesAreLeftOut() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -1_000, "monthly", 1, "2025-01-15", "2025-01-15");
    setSchedule(s, "is_active", 0);

    assertEquals(0, one(a, "2025-03-31").get("endBalanceCents").asLong());
  }

  @Test
  void aTransferLineFromAnotherAccountsScheduleCountsWithTheOppositeSign() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String other = category("CANARY_OTHER", null, 0);
    String s = schedule(cheque, -7_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(s, 0, -5_000, null, savings, null, "CANARY_LINE");
    line(s, 1, -2_000, other, null, null, null);

    JsonNode l = one(savings, "2025-02-28");

    JsonNode item = day(l, "2025-01-20").get("items").get(0);
    assertEquals(s, item.get("scheduleUid").asText());
    assertEquals(5_000, item.get("amountCents").asLong());
    assertEquals(10_000, l.get("endBalanceCents").asLong());
    assertEquals(-14_000, one(cheque, "2025-02-28").get("endBalanceCents").asLong());
  }

  @Test
  void transfersFromAnotherCurrencyOrNoAccountAreOmittedAndCounted() throws Exception {
    String savings = account("CANARY_SAVINGS", "bank");
    String usd = account("CANARY_USD", "bank", "USD");
    String fromUsd = schedule(usd, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(fromUsd, 0, -5_000, null, savings, null, null);
    String reminder = schedule(null, -3_000, "once", 1, "2025-01-25", "2025-01-25");
    line(reminder, 0, -3_000, null, savings, null, null);

    JsonNode l = one(savings, "2025-02-28");

    assertEquals(0, l.get("endBalanceCents").asLong());
    // Two USD occurrences (20 Jan, 20 Feb) and the reminder's one.
    assertEquals(3, l.get("omittedTransfers").asLong());
  }

  @Test
  void aLoanPaymentSplitsPrincipalAndInterestPerTheImportersRule() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String loanAccount = account("CANARY_LOAN", "loan");
    txn(loanAccount, "2024-12-01", -10_000_000);
    loan(loanAccount, "monthly_rate", "2020-01-01", 6_000_000);
    String interest = category("CANARY_BILLS", null, 0);
    String s = schedule(cheque, -100_000, "monthly", 1, "2025-01-15", "2025-01-15");
    setSchedule(s, "amount_method", "loan");
    line(s, 0, -100_000, null, loanAccount, "principal", null);
    line(s, 1, 0, interest, null, "interest", null);

    JsonNode loan = one(loanAccount, "2025-02-20");

    // 10,000,000 x 6% / 12 = 50,000 interest, 50,000 principal; then 9,950,000 -> 49,750.
    assertEquals(-10_000_000, loan.get("startBalanceCents").asLong());
    assertEquals(50_000, day(loan, "2025-01-15").get("items").get(0).get("amountCents").asLong());
    assertEquals(-9_950_000, balanceOn(loan, "2025-01-15"));
    assertEquals(50_250, day(loan, "2025-02-15").get("items").get(0).get("amountCents").asLong());
    assertEquals(-9_899_750, loan.get("endBalanceCents").asLong());

    JsonNode bank = one(cheque, "2025-02-20");
    assertEquals(-200_000, bank.get("endBalanceCents").asLong());
  }

  /** The loan fixture of the test above; returns the loan account. */
  private String loanFixture(String cheque) throws Exception {
    String loanAccount = account("CANARY_LOAN", "loan");
    txn(loanAccount, "2024-12-01", -10_000_000);
    loan(loanAccount, "monthly_rate", "2020-01-01", 6_000_000);
    String s = schedule(cheque, -100_000, "monthly", 1, "2025-01-15", "2025-01-15");
    setSchedule(s, "amount_method", "loan");
    line(s, 0, -100_000, null, loanAccount, "principal", null);
    line(s, 1, 0, category("CANARY_BILLS", null, 0), null, "interest", null);
    return loanAccount;
  }

  @Test
  void aBookedPrincipalChangeBetweenPaymentsReachesTheNextSplit() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String loanAccount = loanFixture(cheque);
    txn(loanAccount, "2025-02-01", 1_000_000);

    JsonNode loan = one(loanAccount, "2025-02-20");

    // Before 15 February: -10,000,000 + 1,000,000 booked + 50,000 projected = -8,950,000,
    // interest 44,750, principal 55,250.
    assertEquals(50_000, day(loan, "2025-01-15").get("items").get(0).get("amountCents").asLong());
    JsonNode feb = day(loan, "2025-02-15").get("items").get(0);
    assertEquals(55_250, feb.get("amountCents").asLong());
    assertEquals(-8_894_750, loan.get("endBalanceCents").asLong());
  }

  @Test
  void anotherSchedulesProjectedTransferIntoTheLoanReachesTheNextSplit() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String loanAccount = loanFixture(cheque);
    String extra = schedule(cheque, -1_000_000, "once", 1, "2025-02-01", "2025-02-01");
    line(extra, 0, -1_000_000, null, loanAccount, "extra", null);

    JsonNode loan = one(loanAccount, "2025-02-20");

    assertEquals(
        1_000_000, day(loan, "2025-02-01").get("items").get(0).get("amountCents").asLong());
    assertEquals(55_250, day(loan, "2025-02-15").get("items").get(0).get("amountCents").asLong());
    assertEquals(-8_894_750, loan.get("endBalanceCents").asLong());
  }

  // ---- low points ------------------------------------------------------------------------------

  /** Cheque 100,000 with a dip and recovery; savings flat at 10,000. */
  private String[] dipFixture() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    txn(cheque, "2025-01-01", 100_000);
    txn(savings, "2025-01-01", 10_000);
    String bill = schedule(cheque, -70_000, "once", 1, "2025-01-12", "2025-01-12");
    setSchedule(bill, "memo", "CANARY_MEMO");
    txn(cheque, "2025-01-15", 90_000);
    txn(cheque, "2025-01-18", -60_000);
    txn(cheque, "2025-01-20", 10_000);
    return new String[] {cheque, savings};
  }

  @Test
  void anAccountsLowPointsAreItsDipsAndLowestDay() throws Exception {
    String[] a = dipFixture();

    JsonNode f = forecast("2025-01-20", a[0], a[1]);

    // Cheque: 100,000, 30,000 (12th), 120,000, 60,000 (18th), 70,000.
    assertEquals(List.of("2025-01-12:30000", "2025-01-18:60000"), lows(lineOf(f, a[0])));
    assertEquals(List.of(), lows(lineOf(f, a[1])));
  }

  @Test
  void theTotalHasItsOwnLowPoints() throws Exception {
    String[] a = dipFixture();

    JsonNode f = forecast("2025-01-20", a[0], a[1]);

    // Total: 110,000, 40,000 (12th), 130,000 (15th), 70,000 (18th), 80,000 (20th).
    assertEquals(11, f.get("days").size());
    assertEquals(110_000, f.get("startBalanceCents").asLong());
    assertEquals(40_000, balanceOn(f, "2025-01-12"));
    assertEquals(130_000, balanceOn(f, "2025-01-15"));
    assertEquals(80_000, f.get("endBalanceCents").asLong());
    assertEquals(List.of("2025-01-12:40000", "2025-01-18:70000"), lows(f));
  }

  @Test
  void aFlatTotalHasNoLowPoints() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 5_000);

    JsonNode f = forecast("2025-01-20", a);

    assertEquals(List.of(), lows(f));
    assertEquals(List.of(), lows(f.get("accounts").get(0)));
  }

  // ---- choosing the accounts -------------------------------------------------------------------

  @Test
  void withNoAccountOrGroupTheDefaultSetIsOpenAccountsIncludedInTheForecastInDisplayOrder()
      throws Exception {
    String savings = account("CANARY_SAVINGS", "bank");
    String wallet = account("CANARY_WALLET", "bank");
    String cheque = account("CANARY_CHEQUE", "bank");
    String closed = account("CANARY_CLOSED", "bank");
    String hidden = account("CANARY_HIDDEN", "bank");
    setAccount(savings, "sort_order", 2);
    setAccount(wallet, "sort_order", 1);
    setAccount(cheque, "sort_order", 1);
    setAccount(closed, "sort_order", 0);
    setAccount(hidden, "sort_order", 0);
    close(closed);
    setAccount(hidden, "include_in_forecast", 0);
    txn(savings, "2025-01-01", 30_000);
    txn(wallet, "2025-01-01", 2_000);
    txn(cheque, "2025-01-01", 100_000);
    txn(closed, "2024-05-01", 999_000);
    txn(hidden, "2025-01-01", 888_000);

    JsonNode f = get("/api/forecast?until=2025-01-12", 200);

    // sort_order, then name: cheque and wallet share 1.
    assertEquals(List.of(cheque, wallet, savings), uids(f));
    assertEquals(132_000, f.get("startBalanceCents").asLong());
    assertEquals(132_000, f.get("endBalanceCents").asLong());
    assertEquals(3, f.get("days").size());
    assertEquals(0, f.get("omittedAccounts").asLong());
  }

  @Test
  void transfersWithAnInvestmentCashAccountLeftOutStillCountOnTheForecastAccountsLine()
      throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String cash = account("CANARY_INVEST_CASH", "bank");
    String invest = account("CANARY_INVEST", "investment");
    setAccount(invest, "related_account_id", id("account", cash));
    setAccount(invest, "include_in_forecast", 0);
    setAccount(cash, "include_in_forecast", 0);
    txn(cheque, "2025-01-01", 100_000);
    txn(cash, "2025-01-01", 888_000);
    String out = schedule(cheque, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(out, 0, -5_000, null, cash, null, null);
    String back = schedule(cash, -2_000, "monthly", 1, "2025-01-25", "2025-01-25");
    line(back, 0, -2_000, null, cheque, null, null);

    JsonNode f = get("/api/forecast?until=2025-01-31", 200);

    assertEquals(List.of(cheque), uids(f));
    JsonNode l = lineOf(f, cheque);
    assertEquals(95_000, balanceOn(l, "2025-01-20"));
    assertEquals(97_000, balanceOn(l, "2025-01-25"));
    assertEquals(97_000, f.get("endBalanceCents").asLong());
  }

  @Test
  void aSetWithNoAccountsGivesAnEmptyForecastOfZeros() throws Exception {
    String hidden = account("CANARY_HIDDEN", "bank");
    setAccount(hidden, "include_in_forecast", 0);
    txn(hidden, "2025-01-01", 5_000);

    JsonNode f = get("/api/forecast?until=2025-01-12", 200);

    assertEquals("AUD", f.get("currency").asText());
    assertEquals(0, f.get("accounts").size());
    assertEquals(0, f.get("startBalanceCents").asLong());
    assertEquals(0, f.get("endBalanceCents").asLong());
    assertEquals(0, f.get("omittedTransfers").asLong());
    assertEquals(0, f.get("omittedAccounts").asLong());
    assertEquals(List.of(0L, 0L, 0L), balances(f.get("days")));
    assertEquals(List.of(TODAY, "2025-01-11", "2025-01-12"), texts(f.get("days"), "on"));
    assertEquals(List.of(), lows(f));
  }

  @Test
  void anExplicitListKeepsTheOrderAskedForAndDropsDuplicates() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_WALLET", "bank");
    setAccount(a, "sort_order", 1);
    setAccount(b, "sort_order", 2);
    setAccount(c, "sort_order", 3);
    txn(a, "2025-01-01", 1_000);
    txn(b, "2025-01-01", 20_000);
    txn(c, "2025-01-01", 300_000);

    JsonNode f = forecast("2025-01-12", c, a, c, a);

    assertEquals(List.of(c, a), uids(f));
    // The duplicates are counted once in the total.
    assertEquals(301_000, f.get("startBalanceCents").asLong());
  }

  @Test
  void anExplicitListIncludesAClosedAccountAndOneLeftOutOfTheForecast() throws Exception {
    String open = account("CANARY_CHEQUE", "bank");
    String closed = account("CANARY_CLOSED", "bank");
    String hidden = account("CANARY_HIDDEN", "bank");
    close(closed);
    setAccount(hidden, "include_in_forecast", 0);
    txn(open, "2025-01-01", 1_000);
    txn(closed, "2024-05-01", 20_000);
    txn(hidden, "2025-01-01", 300_000);

    JsonNode f = forecast("2025-01-12", closed, hidden, open);

    assertEquals(List.of(closed, hidden, open), uids(f));
    assertEquals(321_000, f.get("startBalanceCents").asLong());
  }

  @Test
  void aGroupGivesItsOpenAccountsInDisplayOrderWhateverTheirForecastFlag() throws Exception {
    String g = group("CANARY_GROUP", 1);
    String other = group("CANARY_OTHER", 2);
    String late = account("CANARY_SAVINGS", "bank");
    String early = account("CANARY_WALLET", "bank");
    String tied = account("CANARY_CHEQUE", "bank");
    String hidden = account("CANARY_HIDDEN", "bank");
    String closed = account("CANARY_CLOSED", "bank");
    String elsewhere = account("CANARY_CARD", "bank");
    String ungrouped = account("CANARY_USD", "bank");
    for (String a : List.of(late, early, tied, hidden, closed)) {
      putInGroup(a, g);
    }
    putInGroup(elsewhere, other);
    setAccount(late, "sort_order", 5);
    setAccount(early, "sort_order", 1);
    setAccount(tied, "sort_order", 1);
    setAccount(hidden, "sort_order", 9);
    setAccount(hidden, "include_in_forecast", 0);
    close(closed);
    txn(late, "2025-01-01", 1_000);
    txn(early, "2025-01-01", 20_000);
    txn(tied, "2025-01-01", 300_000);
    txn(hidden, "2025-01-01", 4_000_000);
    txn(closed, "2024-05-01", 50_000_000);
    txn(elsewhere, "2025-01-01", 600_000_000);
    txn(ungrouped, "2025-01-01", 7_000_000_000L);

    JsonNode f = get("/api/forecast?group=" + g + "&until=2025-01-12", 200);

    // sort_order, then name: cheque before wallet; hidden (sort 9) last.
    assertEquals(List.of(tied, early, late, hidden), uids(f));
    assertEquals(4_321_000, f.get("startBalanceCents").asLong());
  }

  // ---- the total -------------------------------------------------------------------------------

  @Test
  void aTransferBetweenTwoAccountsOfTheSetMovesTheirLinesAndLeavesTheTotalAlone() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    txn(cheque, "2025-01-01", 100_000);
    txn(savings, "2025-01-01", 20_000);
    String s = schedule(cheque, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(s, 0, -5_000, null, savings, null, "CANARY_LINE");

    JsonNode f = forecast("2025-01-31", cheque, savings);

    assertEquals(95_000, balanceOn(lineOf(f, cheque), "2025-01-20"));
    assertEquals(25_000, balanceOn(lineOf(f, savings), "2025-01-20"));
    assertEquals(100_000, balanceOn(lineOf(f, cheque), "2025-01-19"));
    assertEquals(20_000, balanceOn(lineOf(f, savings), "2025-01-19"));
    assertEquals(120_000, balanceOn(f, "2025-01-19"));
    assertEquals(120_000, balanceOn(f, "2025-01-20"));
    assertEquals(120_000, f.get("endBalanceCents").asLong());
    assertEquals(List.of(), lows(f));
  }

  @Test
  void aTransferToAnAccountOutsideTheSetChangesTheTotal() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    txn(cheque, "2025-01-01", 100_000);
    txn(savings, "2025-01-01", 20_000);
    String s = schedule(cheque, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(s, 0, -5_000, null, savings, null, "CANARY_LINE");

    JsonNode f = forecast("2025-01-31", cheque);

    assertEquals(100_000, balanceOn(f, "2025-01-19"));
    assertEquals(95_000, balanceOn(f, "2025-01-20"));
    assertEquals(95_000, f.get("endBalanceCents").asLong());
  }

  @Test
  void aTransferFromAnAccountOutsideTheSetChangesTheTotalTheOtherWay() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    txn(cheque, "2025-01-01", 100_000);
    txn(savings, "2025-01-01", 20_000);
    String s = schedule(cheque, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(s, 0, -5_000, null, savings, null, null);

    JsonNode f = forecast("2025-01-31", savings);

    assertEquals(20_000, balanceOn(f, "2025-01-19"));
    assertEquals(25_000, balanceOn(f, "2025-01-20"));
    assertEquals(25_000, f.get("endBalanceCents").asLong());
  }

  @Test
  void anAccountInAnotherCurrencyKeepsItsOwnLineButIsLeftOutOfTheTotal() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String usd = account("CANARY_USD", "bank", "USD");
    txn(cheque, "2025-01-01", 10_000);
    txn(usd, "2025-01-01", 7_000);
    schedule(usd, -1_000, "monthly", 1, "2025-01-20", "2025-01-20");

    JsonNode f = forecast("2025-01-31", cheque, usd);

    assertEquals("AUD", f.get("currency").asText());
    assertEquals(List.of(cheque, usd), uids(f));
    JsonNode chequeLine = lineOf(f, cheque);
    JsonNode usdLine = lineOf(f, usd);
    assertTrue(chequeLine.get("inTotal").asBoolean());
    assertFalse(usdLine.get("inTotal").asBoolean());
    assertEquals("USD", usdLine.get("currency").asText());
    assertEquals(7_000, usdLine.get("startBalanceCents").asLong());
    assertEquals(6_000, usdLine.get("endBalanceCents").asLong());
    assertEquals(6_000, balanceOn(usdLine, "2025-01-20"));
    assertEquals(1, f.get("omittedAccounts").asLong());
    assertEquals(10_000, f.get("startBalanceCents").asLong());
    assertEquals(10_000, f.get("endBalanceCents").asLong());
    assertEquals(10_000, balanceOn(f, "2025-01-20"));
  }

  @Test
  void theTotalsOmittedTransfersSumsTheAccountsInTheTotalOnly() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String usd = account("CANARY_USD", "bank", "USD");
    // Into cheque: two occurrences from the USD account; into savings: one from a reminder.
    String fromUsd = schedule(usd, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(fromUsd, 0, -5_000, null, cheque, null, null);
    String reminder = schedule(null, -3_000, "once", 1, "2025-01-25", "2025-01-25");
    line(reminder, 0, -3_000, null, savings, null, null);
    // Into the USD account from an AUD schedule: counted on its line, not in the total.
    String toUsd = schedule(cheque, -2_000, "once", 1, "2025-01-26", "2025-01-26");
    line(toUsd, 0, -2_000, null, usd, null, null);

    JsonNode f = forecast("2025-02-28", cheque, savings, usd);

    assertEquals(2, lineOf(f, cheque).get("omittedTransfers").asLong());
    assertEquals(1, lineOf(f, savings).get("omittedTransfers").asLong());
    assertEquals(1, lineOf(f, usd).get("omittedTransfers").asLong());
    assertEquals(3, f.get("omittedTransfers").asLong());
    assertEquals(1, f.get("omittedAccounts").asLong());
  }

  @Test
  void aCreditCardsNegativeBalanceLowersTheTotal() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String card = account("CANARY_CARD", "credit_card");
    txn(cheque, "2025-01-01", 50_000);
    txn(card, "2025-01-01", -30_000);
    txn(card, "2025-01-15", -5_000);

    JsonNode f = forecast("2025-01-20", cheque, card);

    assertTrue(lineOf(f, card).get("inTotal").asBoolean());
    assertEquals(-30_000, lineOf(f, card).get("startBalanceCents").asLong());
    assertEquals(20_000, f.get("startBalanceCents").asLong());
    assertEquals(20_000, balanceOn(f, "2025-01-14"));
    assertEquals(15_000, balanceOn(f, "2025-01-15"));
    assertEquals(15_000, f.get("endBalanceCents").asLong());
    assertEquals(0, f.get("omittedAccounts").asLong());
  }

  @Test
  void aBookWithClosedAndForeignAccountsGivesTheExpectedDefaultForecast() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String card = account("CANARY_CARD", "credit_card");
    String usd = account("CANARY_USD", "bank", "USD");
    String closed = account("CANARY_CLOSED", "bank");
    setAccount(cheque, "sort_order", 1);
    setAccount(savings, "sort_order", 2);
    setAccount(card, "sort_order", 3);
    setAccount(usd, "sort_order", 4);
    close(closed);
    txn(cheque, "2025-01-01", 80_000);
    txn(savings, "2025-01-01", 20_000);
    txn(card, "2025-01-01", -15_000);
    txn(usd, "2025-01-01", 9_000);
    txn(closed, "2024-05-01", 123_000);
    String transfer = schedule(cheque, -10_000, "monthly", 1, "2025-01-15", "2025-01-15");
    line(transfer, 0, -10_000, null, savings, null, null);
    String cardPayment = schedule(cheque, -15_000, "once", 1, "2025-01-18", "2025-01-18");
    line(cardPayment, 0, -15_000, null, card, null, null);
    String toClosed = schedule(cheque, -1_000, "once", 1, "2025-01-19", "2025-01-19");
    line(toClosed, 0, -1_000, null, closed, null, null);

    JsonNode f = get("/api/forecast?until=2025-01-31", 200);

    assertEquals(List.of(cheque, savings, card, usd), uids(f));
    assertEquals(85_000, f.get("startBalanceCents").asLong());
    assertEquals(1, f.get("omittedAccounts").asLong());
    // The savings and card transfers net out; the 1,000 to the closed account leaves the total.
    assertEquals(85_000, balanceOn(f, "2025-01-18"));
    assertEquals(84_000, f.get("endBalanceCents").asLong());
    assertEquals(0, lineOf(f, card).get("endBalanceCents").asLong());
    assertEquals(30_000, lineOf(f, savings).get("endBalanceCents").asLong());
  }

  // ---- errors and privacy ----------------------------------------------------------------------

  @Test
  void badParametersAreBadRequestsNamingTheField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    assertBadRequest("", "until");
    assertBadRequest("?until=", "until");
    assertBadRequest("?account=" + a, "until");
    assertBadRequest("?account=" + a + "&until=2025-02-30", "until");
    assertBadRequest("?account=" + a + "&until=20250201", "until");
    assertBadRequest("?account=" + a + "&until=2025-01-09", "until");
    // 3660 days after 2025-01-10 is 2035-01-18 (2028 and 2032 are leap years).
    assertBadRequest("?account=" + a + "&until=2035-01-19", "until");
    assertBadRequest("?until=2035-01-19", "until");
    assertEquals(3661, forecast("2035-01-18", a).get("days").size());
  }

  @Test
  void anEmptyAccountOrGroupValueIsBadRequestNamingThatField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    assertBadRequest("?account=&until=2025-02-01", "account");
    assertBadRequest("?account=" + a + "&account=&until=2025-02-01", "account");
    assertBadRequest("?group=&until=2025-02-01", "group");
  }

  @Test
  void namingBothAccountsAndAGroupIsBadRequestOnTheGroupField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String g = group("CANARY_GROUP", 1);
    putInGroup(a, g);

    assertBadRequest("?account=" + a + "&group=" + g + "&until=2025-02-01", "group");
  }

  @Test
  void aBookWithNoBaseCurrencySaysSo() throws Exception {
    exec("delete from book");

    JsonNode e = get("/api/forecast?until=2025-02-01", 409);
    assertEquals("NO_BASE_CURRENCY", e.get("code").asText());
  }

  @Test
  void anUnknownAccountIsNotFound() throws Exception {
    JsonNode e =
        get("/api/forecast?account=00000000-0000-7000-8000-000000000000&until=2025-02-01", 404);
    assertEquals("NOT_FOUND", e.get("code").asText());
  }

  @Test
  void oneUnknownAccountAmongKnownOnesIsNotFound() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    JsonNode e =
        get(
            "/api/forecast?account="
                + a
                + "&account=00000000-0000-7000-8000-000000000000&until=2025-02-01",
            404);
    assertEquals("NOT_FOUND", e.get("code").asText());
  }

  @Test
  void anUnknownGroupIsNotFound() throws Exception {
    JsonNode e =
        get("/api/forecast?group=00000000-0000-7000-8000-000000000000&until=2025-02-01", 404);
    assertEquals("NOT_FOUND", e.get("code").asText());
  }

  @Test
  void nothingSensitiveIsLogged() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String card = account("CANARY_CARD", "credit_card");
    String usd = account("CANARY_USD", "bank", "USD");
    String closed = account("CANARY_CLOSED", "bank");
    String g = group("CANARY_GROUP", 1);
    putInGroup(cheque, g);
    putInGroup(savings, g);
    close(closed);
    String s = schedule(cheque, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    setSchedule(s, "memo", "CANARY_MEMO");
    line(s, 0, -5_000, null, savings, null, "CANARY_LINE");
    txn(cheque, "2025-01-12", -1_000);
    txn(card, "2025-01-12", -2_000);

    forecast("2025-06-01", cheque);
    forecast("2025-06-01", savings);
    forecast("2025-06-01", cheque, savings, card, usd, closed);
    get("/api/forecast?until=2025-06-01", 200);
    get("/api/forecast?group=" + g + "&until=2025-06-01", 200);
    get("/api/forecast?account=CANARY_OTHER&until=2025-02-01", 404);
    get("/api/forecast?group=CANARY_GROUP&until=2025-02-01", 404);
    get("/api/forecast?account=" + cheque + "&group=CANARY_GROUP&until=2025-02-01", 400);

    assertLogHasNoCanary();
  }
}
