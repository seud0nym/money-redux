package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Using a card statement's minimum payment for the next payment (issue #538): the forecast, the
 * bills list and entering a bill. Today is 2025-01-10, base currency AUD. Synthetic data, canary
 * strings.
 *
 * <p>Unless a test says otherwise the latest finished statement closed on 2025-01-05 with a minimum
 * of 2,500 cents, and the payment bills carry a stored amount of 99 cents.
 */
class CardMinimumPaymentTest extends ScheduleApiTestBase {

  private static final long STORED = 99;
  private static final long MINIMUM = 2_500;
  private static final String CLOSED_ON = "2025-01-05";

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

  /** A bank account holding 1,000,000 cents. */
  private String bank() throws SQLException {
    String uid = account("CANARY_CHEQUE", "bank");
    txn(uid, "2024-12-01", 1_000_000);
    return uid;
  }

  /** A card with no payment rule, owing 50,000 cents. */
  private String plainCard() throws SQLException {
    String uid = account("CANARY_CARD", "credit_card");
    txn(uid, "2024-12-10", -50_000);
    return uid;
  }

  /** A card with no payment rule and the usual finished statement. */
  private String card() throws SQLException {
    String uid = plainCard();
    done(uid, CLOSED_ON, MINIMUM);
    return uid;
  }

  private void rule(String card, String rule) throws SQLException {
    exec("update account set statement_day = 5, payment_rule = ? where uid = ?", rule, card);
  }

  /** A finished statement; minimum may be null. */
  private void done(String card, String on, Long minimum) throws SQLException {
    statement(card, on, "done", minimum, null);
  }

  private void statement(String card, String on, String status, Long minimum, String dueOn)
      throws SQLException {
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status, finished_at_ms, minimum_payment_cents,"
            + " payment_due_on) values (?, ?, ?, 0, -50000, ?, ?, ?, ?)",
        Uid.next(),
        id("account", card),
        on,
        status,
        status.equals("done") ? 1L : null,
        minimum,
        dueOn);
  }

  /** A bill of the bank account: one transfer line to the card. */
  private String payBill(String bank, String card, String frequency, String nextDue, long stored)
      throws SQLException {
    String s = schedule(bank, -stored, frequency, 1, nextDue, nextDue);
    line(s, 0, -stored, null, card, null, null);
    return s;
  }

  private String monthly(String bank, String card, String nextDue) throws SQLException {
    return payBill(bank, card, "monthly", nextDue, STORED);
  }

  private String weekly(String bank, String card, String nextDue) throws SQLException {
    return payBill(bank, card, "weekly", nextDue, STORED);
  }

  /** A transaction on the card with one split; categoryUid may be null. */
  private void split(String card, String on, long cents, String categoryUid) throws SQLException {
    String txnUid = txn(card, on, cents);
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, 0, ?, ?)",
        Uid.next(),
        id("txn", txnUid),
        cents,
        categoryUid == null ? null : id("category", categoryUid));
  }

  /** The schedule's bills due by {@code until}, or its next one when until is null. */
  private List<JsonNode> bills(String scheduleUid, String until) throws Exception {
    List<JsonNode> out = new ArrayList<>();
    String path = "/api/bills" + (until == null ? "" : "?until=" + until);
    for (JsonNode b : get(path, 200).get("bills")) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)) {
        out.add(b);
      }
    }
    return out;
  }

  private List<Long> amounts(String scheduleUid, String until) throws Exception {
    return bills(scheduleUid, until).stream().map(b -> b.get("amountCents").asLong()).toList();
  }

  private long endBalance(String until, String accountUid) throws Exception {
    JsonNode f = get("/api/forecast?until=" + until + "&account=" + accountUid, 200);
    return f.get("accounts").get(0).get("endBalanceCents").asLong();
  }

  private String enter(String scheduleUid, String on) throws Exception {
    return post("/api/bills/" + scheduleUid + "/enter", body(on, null), 201).get("txnUid").asText();
  }

  /** The sum of the account's transactions entered from the schedule. */
  private long entered(String accountUid, String scheduleUid) throws SQLException {
    return queryLong(
        "select sum(amount_cents) from txn where account_id = ? and schedule_id = ?",
        id("account", accountUid),
        id("schedule", scheduleUid));
  }

  // ---- which cards and which statement ---------------------------------------------------------

  @Test
  void theFirstPaymentAfterTheStatementPaysTheMinimumAndLaterOnesTheStoredAmount()
      throws Exception {
    String bank = bank();
    String pay = monthly(bank, card(), "2025-01-15");

    assertEquals(List.of(-MINIMUM, -STORED), amounts(pay, "2025-02-15"));
    assertEquals(List.of(-MINIMUM), amounts(pay, null));
  }

  @Test
  void aCardWithTheMinimumRulePaysTheStatementMinimum() throws Exception {
    String card = card();
    rule(card, "minimum");

    assertEquals(List.of(-MINIMUM), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void theLatestFinishedStatementsMinimumIsUsed() throws Exception {
    String card = plainCard();
    done(card, "2024-12-05", 7_777L);
    done(card, CLOSED_ON, MINIMUM);

    assertEquals(List.of(-MINIMUM), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void aLatestStatementWithoutAMinimumLeavesTheStoredAmount() throws Exception {
    String card = plainCard();
    done(card, "2024-12-20", MINIMUM);
    done(card, CLOSED_ON, null);

    assertEquals(List.of(-STORED), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void anUnfinishedStatementIsIgnoredAndTheFinishedOneBeforeItIsUsed() throws Exception {
    String card = card();
    statement(card, "2025-01-09", "open", 8_888L, null);

    assertEquals(List.of(-MINIMUM), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void aCardWithOnlyAnUnfinishedStatementPaysTheStoredAmount() throws Exception {
    String card = plainCard();
    statement(card, CLOSED_ON, "open", MINIMUM, null);

    assertEquals(List.of(-STORED), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void aCardPaidItsStatementBalanceIsUnchangedByAMinimum() throws Exception {
    String card = card();
    rule(card, "statement_balance");

    assertEquals(List.of(-50_000L), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void aClosedCardPaysTheStoredAmount() throws Exception {
    String card = card();
    exec("update account set closed_on = '2025-01-08' where uid = ?", card);

    assertEquals(List.of(-STORED), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void anOrdinaryAccountWithAStatementPaysTheStoredAmount() throws Exception {
    String savings = account("CANARY_SAVINGS", "bank");
    done(savings, CLOSED_ON, null);

    assertEquals(List.of(-STORED), amounts(monthly(bank(), savings, "2025-01-15"), null));
  }

  // ---- which payment ---------------------------------------------------------------------------

  @Test
  void aPaymentDueOnTheStatementDatePaysTheStoredAmountAndTheNextPaysTheMinimum() throws Exception {
    String pay = monthly(bank(), card(), CLOSED_ON);

    assertEquals(List.of(-STORED, -MINIMUM), amounts(pay, "2025-02-05"));
  }

  @Test
  void aPaymentDueThirtyOneDaysAfterTheStatementPaysTheMinimum() throws Exception {
    assertEquals(List.of(-MINIMUM), amounts(monthly(bank(), card(), "2025-02-05"), null));
  }

  @Test
  void aPaymentDueThirtyTwoDaysAfterTheStatementPaysTheStoredAmount() throws Exception {
    assertEquals(List.of(-STORED), amounts(monthly(bank(), card(), "2025-02-06"), null));
  }

  @Test
  void thirtyOneDaysAreCountedAcrossAShortMonth() throws Exception {
    String bank = bank();
    String card = plainCard();
    done(card, "2025-01-31", MINIMUM);
    String within = monthly(bank, card, "2025-03-03");
    assertEquals(List.of(-MINIMUM), amounts(within, null));

    setSchedule(within, "next_due_on", "2025-03-04");
    setSchedule(within, "start_on", "2025-03-04");
    assertEquals(List.of(-STORED), amounts(within, null));
  }

  @Test
  void aStatementAtYearEndAppliesToAPaymentInJanuary() throws Exception {
    String card = plainCard();
    done(card, "2024-12-31", MINIMUM);

    assertEquals(List.of(-MINIMUM), amounts(monthly(bank(), card, "2025-01-31"), null));
  }

  @Test
  void anOverdueFirstPaymentPaysTheMinimum() throws Exception {
    String pay = monthly(bank(), card(), "2025-01-08");

    assertEquals(List.of(-MINIMUM), amounts(pay, null));
  }

  @Test
  void theEarliestOfTwoBillsPaysTheMinimumAndTheOtherItsStoredAmount() throws Exception {
    String bank = bank();
    String card = card();
    String later = payBill(bank, card, "monthly", "2025-01-18", 777);
    String earlier = monthly(bank, card, "2025-01-15");

    assertEquals(List.of(-MINIMUM), amounts(earlier, "2025-01-31"));
    assertEquals(List.of(-777L), amounts(later, "2025-01-31"));
  }

  @Test
  void billsDueTheSameDayPayTheMinimumOnceByScheduleOrder() throws Exception {
    String bank = bank();
    String card = card();
    String first = monthly(bank, card, "2025-01-15");
    String second = payBill(bank, card, "monthly", "2025-01-15", 777);

    assertEquals(List.of(-MINIMUM), amounts(first, null));
    assertEquals(List.of(-777L), amounts(second, null));
  }

  @Test
  void aMovedPaymentIsOrderedByItsNewDate() throws Exception {
    String bank = bank();
    String card = card();
    String moved = monthly(bank, card, "2025-01-15");
    changeException(moved, "2025-01-15", "2025-01-25", null);
    String other = payBill(bank, card, "monthly", "2025-01-20", 777);

    assertEquals(List.of(-MINIMUM), amounts(other, "2025-01-31"));
    assertEquals(List.of(-STORED), amounts(moved, "2025-01-31"));
  }

  @Test
  void aSkippedOccurrenceLeavesTheMinimumToTheNextOne() throws Exception {
    String pay = weekly(bank(), card(), "2025-01-15");
    skipException(pay, "2025-01-15");

    assertEquals(List.of(-MINIMUM, -STORED), amounts(pay, "2025-01-29"));
  }

  @Test
  void aChangedAmountIsKeptAndTheNextPaymentPaysItsStoredAmount() throws Exception {
    String pay = weekly(bank(), card(), "2025-01-15");
    changeException(pay, "2025-01-15", null, -400L);

    assertEquals(List.of(-400L, -STORED), amounts(pay, "2025-01-22"));
  }

  @Test
  void theStatementsDueDateDoesNotMoveTheBill() throws Exception {
    String card = plainCard();
    statement(card, CLOSED_ON, "done", MINIMUM, "2025-01-30");

    JsonNode bill = bills(monthly(bank(), card, "2025-01-15"), null).get(0);
    assertEquals("2025-01-15", bill.get("dueOn").asText());
    assertEquals(-MINIMUM, bill.get("amountCents").asLong());
  }

  // ---- how much --------------------------------------------------------------------------------

  @Test
  void transfersAndUncategorisedCreditsSinceTheStatementAreTakenOff() throws Exception {
    String card = card();
    txn(card, "2025-01-06", 300);
    split(card, "2025-01-07", 200, null);

    assertEquals(List.of(-2_000L), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void refundsChargesVoidsAndTheStatementDaysPaymentsAreNotTakenOff() throws Exception {
    String card = card();
    split(card, "2025-01-07", 300, category("CANARY_BILLS", null, 0));
    txn(card, "2025-01-07", -400);
    txn(card, "2025-01-07", 500, 1);
    txn(card, CLOSED_ON, 600);

    assertEquals(List.of(-MINIMUM), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void paymentsAreCountedUpToThirtyOneDaysAfterTheStatement() throws Exception {
    String card = card();
    txn(card, "2025-02-05", 100);
    txn(card, "2025-02-06", 1_000);

    assertEquals(List.of(-2_400L), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  @Test
  void paymentsOverTheMinimumLeaveNothingToPay() throws Exception {
    String card = card();
    txn(card, "2025-01-08", MINIMUM + 1);

    assertEquals(List.of(0L, -STORED), amounts(monthly(bank(), card, "2025-01-15"), "2025-02-15"));
  }

  @Test
  void aMinimumOfZeroPaysNothing() throws Exception {
    String card = plainCard();
    done(card, CLOSED_ON, 0L);

    assertEquals(List.of(0L), amounts(monthly(bank(), card, "2025-01-15"), null));
  }

  // ---- shapes of the paying schedule -----------------------------------------------------------

  @Test
  void theForecastAndTheBillsListGiveTheSameAmountOnBothSides() throws Exception {
    String bank = bank();
    String card = card();
    String pay = monthly(bank, card, "2025-01-15");

    for (String until : List.of("2025-01-15", "2025-02-15")) {
      long paid = -amounts(pay, until).stream().mapToLong(Long::longValue).sum();
      assertEquals(until.equals("2025-01-15") ? MINIMUM : MINIMUM + STORED, paid);
      assertEquals(1_000_000 - paid, endBalance(until, bank));
      assertEquals(-50_000 + paid, endBalance(until, card));
    }
  }

  @Test
  void aScheduleOfTheCardWithATransferFromTheBankPaysTheMinimum() throws Exception {
    String bank = bank();
    String card = card();
    String pay = schedule(card, STORED, "monthly", 1, "2025-01-15", "2025-01-15");
    line(pay, 0, STORED, null, bank, null, null);

    JsonNode bill = bills(pay, null).get(0);
    assertEquals(MINIMUM, bill.get("amountCents").asLong());
    assertEquals(MINIMUM, bill.get("lines").get(0).get("amountCents").asLong());
    assertEquals(1_000_000 - MINIMUM, endBalance("2025-01-15", bank));
  }

  @Test
  void anExtraFeeLineKeepsItsAmountAndTheTotalFollows() throws Exception {
    String bank = bank();
    String card = card();
    String pay = schedule(bank, -250 - STORED, "monthly", 1, "2025-01-15", "2025-01-15");
    line(pay, 0, -250, category("CANARY_BILLS", null, 0), null, null, null);
    line(pay, 1, -STORED, null, card, null, null);

    JsonNode bill = bills(pay, null).get(0);
    assertEquals(-250 - MINIMUM, bill.get("amountCents").asLong());
    assertEquals(-250, bill.get("lines").get(0).get("amountCents").asLong());
    assertEquals(-MINIMUM, bill.get("lines").get(1).get("amountCents").asLong());
    assertTrue(bill.get("linesMatch").asBoolean());
  }

  @Test
  void oneBillForTwoCardsWorksOutBothLines() throws Exception {
    String bank = bank();
    String full = account("CANARY_OTHER", "credit_card");
    rule(full, "statement_balance");
    txn(full, "2024-12-10", -7_000);
    String card = card();
    String pay = schedule(bank, -2 * STORED, "monthly", 1, "2025-01-15", "2025-01-15");
    line(pay, 0, -STORED, null, full, null, null);
    line(pay, 1, -STORED, null, card, null, null);

    JsonNode bill = bills(pay, null).get(0);
    assertEquals(-7_000, bill.get("lines").get(0).get("amountCents").asLong());
    assertEquals(-MINIMUM, bill.get("lines").get(1).get("amountCents").asLong());
    assertEquals(-7_000 - MINIMUM, bill.get("amountCents").asLong());
  }

  // ---- entering --------------------------------------------------------------------------------

  @Test
  void enteringWritesTheMinimumAndTheNextPaymentPaysItsStoredAmount() throws Exception {
    String bank = bank();
    String card = card();
    String pay = weekly(bank, card, "2025-01-15");

    String txnUid = enter(pay, "2025-01-15");

    assertEquals(-MINIMUM, queryLong("select amount_cents from txn where uid = ?", txnUid));
    assertEquals(MINIMUM, entered(card, pay));
    assertEquals(0, count("v_chk_transfers"));
    assertEquals(List.of(-STORED), amounts(pay, "2025-01-22"));
    assertEquals(-50_000 + MINIMUM + STORED, endBalance("2025-01-22", card));
  }

  @Test
  void enteringTheSecondBillFirstWritesItsStoredAmountAndTheFirstPaysTheRest() throws Exception {
    String bank = bank();
    String card = card();
    String first = monthly(bank, card, "2025-01-15");
    String second = payBill(bank, card, "monthly", "2025-01-18", 777);
    assertEquals(List.of(-777L), amounts(second, null));

    enter(second, "2025-01-18");

    assertEquals(777, entered(card, second));
    assertEquals(List.of(-(MINIMUM - 777)), amounts(first, null));
    enter(first, "2025-01-15");
    assertEquals(MINIMUM - 777, entered(card, first));
  }

  @Test
  void aPaymentMadeBeforeTheStatementIsNotTheFirstPaymentAfterIt() throws Exception {
    String card = card();
    String pay = weekly(bank(), card, "2025-01-08");

    // Due after the statement, but paid before it: the statement still asks for its minimum.
    post("/api/bills/" + pay + "/enter", body("2025-01-08", "2025-01-03"), 201);

    assertEquals(List.of(-MINIMUM, -STORED), amounts(pay, "2025-01-22"));
  }

  @Test
  void anOlderBillPaidAfterTheStatementIsTakenOffTheMinimum() throws Exception {
    String card = card();
    String pay = weekly(bank(), card, "2025-01-04");

    // Due before the statement, so it is not the first payment after it, but it was paid since.
    post("/api/bills/" + pay + "/enter", body("2025-01-04", "2025-01-09"), 201);

    assertEquals(List.of(-(MINIMUM - STORED), -STORED), amounts(pay, "2025-01-18"));
  }

  @Test
  void anEnteredPaymentIsStillTheFirstAfterItsTransferLineIsReplaced() throws Exception {
    String bank = bank();
    String card = card();
    String pay = weekly(bank, card, "2025-01-15");
    String txnUid = enter(pay, "2025-01-15");

    // A line sent without a uid is a new one, so the card's side is made again, from no bill.
    long version = get("/api/transactions/" + txnUid, 200).get("version").asLong();
    String edited =
        """
        {"postedOn":"2025-01-15","amountCents":-2500,"currencyCode":"AUD",
         "splits":[{"amountCents":-2500,"transferAccountUid":"%s"}]}
        """
            .formatted(card);
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(
                    URI.create(
                        "http://127.0.0.1:"
                            + app.port()
                            + "/api/transactions/"
                            + txnUid
                            + "?version="
                            + version))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(edited))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode());
    assertEquals(
        0,
        queryLong(
            "select count(*) from txn where account_id = ? and schedule_id is not null",
            id("account", card)));

    assertEquals(List.of(-STORED), amounts(pay, null));
  }
}
