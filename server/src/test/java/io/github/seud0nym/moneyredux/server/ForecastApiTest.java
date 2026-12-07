package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The cash-flow forecast (GET /api/forecast?account=&until=) over a seeded book with a fixed today
 * of 2025-01-10: the start balance, transactions dated after today, the account's own schedule
 * occurrences, transfers into it from other accounts' schedules, overdue occurrences, exceptions, a
 * loan's principal per the importer's interest rule, and parameter errors. Synthetic data, canary
 * strings.
 */
class ForecastApiTest extends ScheduleApiTestBase {

  private JsonNode forecast(String accountUid, String until) throws Exception {
    return get("/api/forecast?account=" + accountUid + "&until=" + until, 200);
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

  private void assertBadRequest(String query, String field) throws Exception {
    JsonNode e = get("/api/forecast" + query, 400);
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals(field, e.get("params").get("field").asText());
  }

  // ---- balances and transactions ---------------------------------------------------------------

  @Test
  void startsFromTodaysBalanceAndAppliesLaterTransactionsOnTheirDay() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 100_000);
    txn(a, TODAY, -2_000);
    txn(a, "2025-01-11", -999, 1);
    String later = txn(a, "2025-01-12", -5_000);
    txn(a, "2025-01-20", -7_000);

    JsonNode f = forecast(a, "2025-01-14");

    assertEquals(a, f.get("accountUid").asText());
    assertEquals("AUD", f.get("currency").asText());
    assertEquals(TODAY, f.get("fromOn").asText());
    assertEquals("2025-01-14", f.get("untilOn").asText());
    assertEquals(98_000, f.get("startBalanceCents").asLong());
    assertEquals(
        List.of("2025-01-10", "2025-01-11", "2025-01-12", "2025-01-13", "2025-01-14"),
        texts(f.get("days"), "on"));
    assertEquals(98_000, balanceOn(f, "2025-01-10"));
    assertEquals(98_000, balanceOn(f, "2025-01-11"));
    assertEquals(93_000, balanceOn(f, "2025-01-12"));
    assertEquals(93_000, balanceOn(f, "2025-01-14"));
    assertEquals(93_000, f.get("endBalanceCents").asLong());
    assertEquals(0, f.get("omittedTransfers").asLong());

    JsonNode items = day(f, "2025-01-12").get("items");
    assertEquals(1, items.size());
    assertEquals("transaction", items.get(0).get("kind").asText());
    assertEquals(later, items.get(0).get("txnUid").asText());
    assertTrue(isNull(items.get(0), "scheduleUid"));
    assertEquals("2025-01-12", items.get(0).get("dueOn").asText());
    assertEquals(-5_000, items.get(0).get("amountCents").asLong());
    assertEquals(0, day(f, "2025-01-11").get("items").size());
  }

  @Test
  void untilTodayGivesOneDay() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 1_234);

    JsonNode f = forecast(a, TODAY);

    assertEquals(1, f.get("days").size());
    assertEquals(1_234, f.get("endBalanceCents").asLong());
  }

  // ---- schedules -------------------------------------------------------------------------------

  @Test
  void appliesTheAccountsOwnScheduleOccurrences() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 100_000);
    String rent = schedule(a, -10_000, "monthly", 1, "2024-01-15", "2025-01-15");
    String pay = schedule(a, 20_000, "weekly", 2, "2024-12-27", "2025-01-24");

    JsonNode f = forecast(a, "2025-03-20");

    JsonNode items = day(f, "2025-01-15").get("items");
    assertEquals(1, items.size());
    assertEquals("schedule", items.get(0).get("kind").asText());
    assertEquals(rent, items.get(0).get("scheduleUid").asText());
    assertEquals("2025-01-15", items.get(0).get("occurrenceOn").asText());
    assertTrue(isNull(items.get(0), "txnUid"));
    assertEquals(-10_000, items.get(0).get("amountCents").asLong());
    assertEquals(90_000, balanceOn(f, "2025-01-15"));
    assertEquals(110_000, balanceOn(f, "2025-01-24"));
    assertEquals(pay, day(f, "2025-02-07").get("items").get(0).get("scheduleUid").asText());
    // Rent on 15 Jan, Feb, Mar (-30,000); pay on 24 Jan, 7 Feb, 21 Feb, 7 Mar (+80,000).
    assertEquals(150_000, f.get("endBalanceCents").asLong());
  }

  @Test
  void anOverdueOccurrenceCountsTodayAndKeepsItsDueDate() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2025-01-01", 50_000);
    schedule(a, -1_000, "monthly", 1, "2024-11-05", "2025-01-05");

    JsonNode f = forecast(a, "2025-02-10");

    JsonNode items = day(f, TODAY).get("items");
    assertEquals(1, items.size());
    assertEquals("2025-01-05", items.get(0).get("dueOn").asText());
    assertEquals(49_000, balanceOn(f, TODAY));
    assertEquals(48_000, balanceOn(f, "2025-02-05"));
  }

  @Test
  void skipAndChangeExceptionsAreApplied() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -1_000, "monthly", 1, "2025-01-15", "2025-01-15");
    skipException(s, "2025-02-15");
    changeException(s, "2025-03-15", "2025-03-18", -3_000L);

    JsonNode f = forecast(a, "2025-03-31");

    assertEquals(-1_000, balanceOn(f, "2025-02-28"));
    assertEquals(-1_000, balanceOn(f, "2025-03-17"));
    JsonNode moved = day(f, "2025-03-18").get("items").get(0);
    assertEquals("2025-03-15", moved.get("occurrenceOn").asText());
    assertEquals(-3_000, moved.get("amountCents").asLong());
    assertEquals(-4_000, f.get("endBalanceCents").asLong());
  }

  @Test
  void inactiveSchedulesAreLeftOut() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -1_000, "monthly", 1, "2025-01-15", "2025-01-15");
    setSchedule(s, "is_active", 0);

    assertEquals(0, forecast(a, "2025-03-31").get("endBalanceCents").asLong());
  }

  @Test
  void aTransferLineFromAnotherAccountsScheduleCountsWithTheOppositeSign() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String other = category("CANARY_OTHER", null, 0);
    String s = schedule(cheque, -7_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(s, 0, -5_000, null, savings, null, "CANARY_LINE");
    line(s, 1, -2_000, other, null, null, null);

    JsonNode f = forecast(savings, "2025-02-28");

    JsonNode item = day(f, "2025-01-20").get("items").get(0);
    assertEquals(s, item.get("scheduleUid").asText());
    assertEquals(5_000, item.get("amountCents").asLong());
    assertEquals(10_000, f.get("endBalanceCents").asLong());
    assertEquals(-14_000, forecast(cheque, "2025-02-28").get("endBalanceCents").asLong());
  }

  @Test
  void transfersFromAnotherCurrencyOrNoAccountAreOmittedAndCounted() throws Exception {
    String savings = account("CANARY_SAVINGS", "bank");
    String usd = account("CANARY_USD", "bank", "USD");
    String fromUsd = schedule(usd, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    line(fromUsd, 0, -5_000, null, savings, null, null);
    String reminder = schedule(null, -3_000, "once", 1, "2025-01-25", "2025-01-25");
    line(reminder, 0, -3_000, null, savings, null, null);

    JsonNode f = forecast(savings, "2025-02-28");

    assertEquals(0, f.get("endBalanceCents").asLong());
    // Two USD occurrences (20 Jan, 20 Feb) and the reminder's one.
    assertEquals(3, f.get("omittedTransfers").asLong());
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

    JsonNode loan = forecast(loanAccount, "2025-02-20");

    // 10,000,000 x 6% / 12 = 50,000 interest, 50,000 principal; then 9,950,000 -> 49,750.
    assertEquals(-10_000_000, loan.get("startBalanceCents").asLong());
    assertEquals(50_000, day(loan, "2025-01-15").get("items").get(0).get("amountCents").asLong());
    assertEquals(-9_950_000, balanceOn(loan, "2025-01-15"));
    assertEquals(50_250, day(loan, "2025-02-15").get("items").get(0).get("amountCents").asLong());
    assertEquals(-9_899_750, loan.get("endBalanceCents").asLong());

    JsonNode bank = forecast(cheque, "2025-02-20");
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

    JsonNode loan = forecast(loanAccount, "2025-02-20");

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

    JsonNode loan = forecast(loanAccount, "2025-02-20");

    assertEquals(
        1_000_000, day(loan, "2025-02-01").get("items").get(0).get("amountCents").asLong());
    assertEquals(55_250, day(loan, "2025-02-15").get("items").get(0).get("amountCents").asLong());
    assertEquals(-8_894_750, loan.get("endBalanceCents").asLong());
  }

  // ---- errors and privacy ----------------------------------------------------------------------

  @Test
  void badParametersAreBadRequestsNamingTheField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    assertBadRequest("?until=2025-02-01", "account");
    assertBadRequest("?account=&until=2025-02-01", "account");
    assertBadRequest("?account=" + a, "until");
    assertBadRequest("?account=" + a + "&until=2025-02-30", "until");
    assertBadRequest("?account=" + a + "&until=20250201", "until");
    assertBadRequest("?account=" + a + "&until=2025-01-09", "until");
    // 3660 days after 2025-01-10 is 2035-01-18 (2028 and 2032 are leap years).
    assertBadRequest("?account=" + a + "&until=2035-01-19", "until");
    assertEquals(3661, forecast(a, "2035-01-18").get("days").size());
  }

  @Test
  void anUnknownAccountIsNotFound() throws Exception {
    JsonNode e =
        get("/api/forecast?account=00000000-0000-7000-8000-000000000000&until=2025-02-01", 404);
    assertEquals("NOT_FOUND", e.get("code").asText());
  }

  @Test
  void nothingSensitiveIsLogged() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String s = schedule(cheque, -5_000, "monthly", 1, "2025-01-20", "2025-01-20");
    setSchedule(s, "memo", "CANARY_MEMO");
    line(s, 0, -5_000, null, savings, null, "CANARY_LINE");
    txn(cheque, "2025-01-12", -1_000);

    forecast(cheque, "2025-06-01");
    forecast(savings, "2025-06-01");
    get("/api/forecast?account=CANARY_OTHER&until=2025-02-01", 404);

    assertLogHasNoCanary();
  }
}
