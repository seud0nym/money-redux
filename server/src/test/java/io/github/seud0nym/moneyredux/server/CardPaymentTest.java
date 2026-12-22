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
 * Paying a credit card's statement balance (issue #260, decision D20): the forecast, the bills list
 * and entering a bill. Today is 2025-01-10, base currency AUD. Synthetic data, canary strings.
 *
 * <p>"Debt" below is what the card owes. A payment pays the debt at the end of the latest closing
 * date before its due date, less what was credited to the card after that date, never below zero.
 * The payment bills carry a stored amount of 99 cents, which must never be the amount paid.
 */
class CardPaymentTest extends ScheduleApiTestBase {

  private static final long STORED = 99;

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

  /** A card paid in full whose statement closes on {@code statementDay}. */
  private String card(int statementDay) throws SQLException {
    String uid = account("CANARY_CARD", "credit_card");
    exec(
        "update account set statement_day = ?, payment_rule = 'statement_balance' where uid = ?",
        statementDay,
        uid);
    return uid;
  }

  /** A monthly bill of the bank account: one transfer line to the card. */
  private String payBill(String bank, String card, String nextDue) throws SQLException {
    String s = schedule(bank, -STORED, "monthly", 1, nextDue, nextDue);
    line(s, 0, -STORED, null, card, null, null);
    return s;
  }

  private JsonNode forecast(String until, String... accounts) throws Exception {
    StringBuilder q = new StringBuilder("/api/forecast?until=" + until);
    for (String a : accounts) {
      q.append("&account=").append(a);
    }
    return get(q.toString(), 200);
  }

  private static JsonNode lineOf(JsonNode f, String accountUid) {
    for (JsonNode a : f.get("accounts")) {
      if (a.get("accountUid").asText().equals(accountUid)) {
        return a;
      }
    }
    throw new AssertionError("no account line " + accountUid);
  }

  private static long balanceOn(JsonNode f, String accountUid, String on) {
    for (JsonNode d : lineOf(f, accountUid).get("days")) {
      if (d.get("on").asText().equals(on)) {
        return d.get("balanceCents").asLong();
      }
    }
    throw new AssertionError("no day " + on);
  }

  private static long end(JsonNode f, String accountUid) {
    return lineOf(f, accountUid).get("endBalanceCents").asLong();
  }

  private static boolean missing(JsonNode f, String accountUid) {
    JsonNode flag = lineOf(f, accountUid).get("paymentMissing");
    assertTrue(flag != null && flag.isBoolean(), "paymentMissing must be a boolean");
    return flag.asBoolean();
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

  // ---- several periods -------------------------------------------------------------------------

  /**
   * Closes on the 20th, paid on the 15th. Booked: 50,000 on 10 Dec, 7,000 on 5 Jan. The card is
   * charged 3,000 on the 25th of each month.
   */
  private String[] severalPeriods() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    txn(card, "2025-01-05", -7_000);
    schedule(card, -3_000, "monthly", 1, "2025-01-25", "2025-01-25");
    return new String[] {bank, card, payBill(bank, card, "2025-01-15")};
  }

  @Test
  void eachPaymentReturnsTheCardToItsPostClosingChargesAndTheBankFallsByTheSame() throws Exception {
    String[] s = severalPeriods();

    JsonNode f = forecast("2025-04-15", s[0], s[1]);

    // 15 Jan: closing 20 Dec owed 50,000; the 7,000 came after. -57,000 + 50,000 = -7,000.
    assertEquals(-7_000, balanceOn(f, s[1], "2025-01-15"));
    assertEquals(950_000, balanceOn(f, s[0], "2025-01-15"));
    // 15 Feb: closing 20 Jan owed 7,000; the 25 Jan charge of 3,000 is left.
    assertEquals(-10_000, balanceOn(f, s[1], "2025-01-25"));
    assertEquals(-3_000, balanceOn(f, s[1], "2025-02-15"));
    assertEquals(943_000, balanceOn(f, s[0], "2025-02-15"));
    // 15 Mar and 15 Apr: each pays the 3,000 of the 25th before the last closing.
    assertEquals(-3_000, balanceOn(f, s[1], "2025-03-15"));
    assertEquals(940_000, balanceOn(f, s[0], "2025-03-15"));
    assertEquals(-3_000, balanceOn(f, s[1], "2025-04-15"));
    assertEquals(937_000, balanceOn(f, s[0], "2025-04-15"));
    assertEquals(false, missing(f, s[1]));
    assertEquals(false, missing(f, s[0]));
  }

  @Test
  void theAmountIsTheSameWhenOnlyOneSideOfTheTransferIsForecast() throws Exception {
    String[] s = severalPeriods();

    assertEquals(937_000, end(forecast("2025-04-15", s[0]), s[0]));
    assertEquals(-3_000, end(forecast("2025-04-15", s[1]), s[1]));
  }

  @Test
  void theBillsListShowsTheForecastAmountsOnTheTotalAndTheLine() throws Exception {
    String[] s = severalPeriods();

    assertEquals(List.of(-50_000L, -7_000L, -3_000L, -3_000L), amounts(s[2], "2025-04-15"));
    for (JsonNode b : bills(s[2], "2025-04-15")) {
      assertEquals(
          b.get("amountCents").asLong(), b.get("lines").get(0).get("amountCents").asLong());
      assertTrue(b.get("linesMatch").asBoolean());
    }
    assertEquals(List.of(-50_000L), amounts(s[2], null));
  }

  // ---- statement dates -------------------------------------------------------------------------

  @Test
  void chargesAfterTheClosingDateWaitForTheNextPaymentIncludingFutureDatedOnes() throws Exception {
    String bank = bank();
    String card = card(5);
    txn(card, "2025-01-05", -20_000);
    txn(card, "2025-01-06", -1_111);
    txn(card, "2025-01-15", -2_222);
    String pay = payBill(bank, card, "2025-01-25");

    // 25 Jan pays the 20,000 of closing day 5 Jan; 25 Feb pays 1,111 + 2,222 = 3,333.
    assertEquals(List.of(-20_000L, -3_333L), amounts(pay, "2025-02-25"));
    JsonNode f = forecast("2025-02-25", bank, card);
    assertEquals(-3_333, balanceOn(f, card, "2025-01-25"));
    assertEquals(0, end(f, card));
    assertEquals(976_667, end(f, bank));
  }

  @Test
  void closingDayThirtyOneClosesOnTheLastDayOfShortMonths() throws Exception {
    assertMonthEndClosing(31);
  }

  @Test
  void closingDayMinusOneClosesOnTheLastDayOfEveryMonth() throws Exception {
    assertMonthEndClosing(-1);
  }

  private void assertMonthEndClosing(int statementDay) throws Exception {
    String bank = bank();
    String card = card(statementDay);
    // Charges on the last day of a month and the first of the next.
    txn(card, "2024-12-31", -1_000);
    txn(card, "2025-01-31", -200);
    txn(card, "2025-02-01", -30);
    txn(card, "2025-02-28", -4_000);
    txn(card, "2025-03-01", -500);
    txn(card, "2025-03-31", -60);
    txn(card, "2025-04-01", -7);
    txn(card, "2025-04-30", -800_000);
    txn(card, "2025-05-01", -9);
    String pay = payBill(bank, card, "2025-01-15");

    // 31 Dec: 1,000. 31 Jan: 200. 28 Feb: 30 + 4,000. 31 Mar: 500 + 60. 30 Apr: 7 + 800,000.
    assertEquals(List.of(-1_000L, -200L, -4_030L, -560L, -800_007L), amounts(pay, "2025-05-15"));
    JsonNode f = forecast("2025-05-15", bank, card);
    assertEquals(-9, end(f, card));
    assertEquals(194_203, end(f, bank));
  }

  @Test
  void aPaymentDueOnAClosingDayPaysTheStatementBefore() throws Exception {
    String bank = bank();
    String card = card(15);
    txn(card, "2024-12-15", -10_000);
    txn(card, "2024-12-16", -500);
    txn(card, "2025-02-15", -77);
    String pay = payBill(bank, card, "2025-01-15");

    // 15 Jan pays closing 15 Dec (10,000); 15 Feb pays closing 15 Jan (500), not the 77.
    assertEquals(List.of(-10_000L, -500L), amounts(pay, "2025-02-15"));
    assertEquals(-77, end(forecast("2025-02-15", card), card));
  }

  // ---- no rule, and no payment -----------------------------------------------------------------

  @Test
  void aCardWithoutTheRulePaysTheBillsOwnAmount() throws Exception {
    String bank = bank();
    String card = account("CANARY_CARD", "credit_card");
    exec("update account set statement_day = 20 where uid = ?", card);
    txn(card, "2024-12-10", -50_000);
    String pay = payBill(bank, card, "2025-01-15");

    assertEquals(List.of(-STORED, -STORED), amounts(pay, "2025-02-15"));
    JsonNode f = forecast("2025-02-15", bank, card);
    assertEquals(-50_000 + 2 * STORED, end(f, card));
    assertEquals(1_000_000 - 2 * STORED, end(f, bank));
    assertEquals(false, missing(f, card));
    assertEquals(false, missing(f, bank));
  }

  /** The card owes 50,000, nothing pays it, and the forecast says so. */
  private void assertUnpaidAndFlagged(String card) throws Exception {
    JsonNode f = forecast("2025-03-31", card);
    assertEquals(true, missing(f, card));
    assertEquals(-50_000, end(f, card));
    for (JsonNode d : lineOf(f, card).get("days")) {
      assertEquals(0, d.get("items").size(), "no made-up payment on " + d.get("on").asText());
    }
  }

  private String owingCard() throws SQLException {
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    return card;
  }

  @Test
  void aCardWithTheRuleAndNoBillIsFlagged() throws Exception {
    assertUnpaidAndFlagged(owingCard());
  }

  @Test
  void aCardWhoseOnlyBillIsInactiveOrFinishedIsFlagged() throws Exception {
    String bank = bank();
    String card = owingCard();
    setSchedule(payBill(bank, card, "2025-01-15"), "is_active", 0);
    String finished = schedule(bank, -STORED, "once", 1, "2024-12-15", null);
    line(finished, 0, -STORED, null, card, null, null);

    assertUnpaidAndFlagged(card);
  }

  @Test
  void aCardWhoseOnlyPaymentIsSkippedIsFlagged() throws Exception {
    String bank = bank();
    String card = owingCard();
    String once = schedule(bank, -STORED, "once", 1, "2025-01-15", "2025-01-15");
    line(once, 0, -STORED, null, card, null, null);
    skipException(once, "2025-01-15");

    assertUnpaidAndFlagged(card);
  }

  @Test
  void aCardWhoseOnlyPaymentIsChangedToTakeMoneyOutIsFlagged() throws Exception {
    String bank = bank();
    String card = owingCard();
    String once = schedule(bank, -STORED, "once", 1, "2025-01-15", "2025-01-15");
    line(once, 0, -STORED, null, card, null, null);
    changeException(once, "2025-01-15", null, STORED);
    assertTrue(missing(forecast("2025-02-28", card), card));

    changeException(payBill(bank, card, "2025-01-15"), "2025-01-15", null, STORED);
    // The second bill's later payments are worked out.
    assertFalse(missing(forecast("2025-02-28", card), card));
  }

  @Test
  void aCardWhoseBillHasNoAccountIsFlagged() throws Exception {
    String card = owingCard();
    String reminder = payBill(bank(), card, "2025-01-15");
    setSchedule(reminder, "account_id", null);

    assertUnpaidAndFlagged(card);
    assertEquals(List.of(-STORED), amounts(reminder, null));
  }

  @Test
  void aCardWhoseBillIsFromAnotherCurrencyIsFlagged() throws Exception {
    String usd = account("CANARY_USD", "bank", "USD");
    String card = owingCard();
    String pay = payBill(usd, card, "2025-01-15");

    assertUnpaidAndFlagged(card);
    assertEquals(List.of(-STORED), amounts(pay, null));
  }

  @Test
  void aClosedCardIsNotFlagged() throws Exception {
    String card = card(20);
    exec("update account set closed_on = '2024-12-31' where uid = ?", card);

    assertEquals(false, missing(forecast("2025-01-31", card), card));
  }

  @Test
  void cashAdvancesAreChargesNotPayments() throws Exception {
    String bank = bank();
    String card = card(20);
    // From the bank's side: 8,000 comes out of the card. From the card's side: 6,000 goes out.
    String fromBank = schedule(bank, 8_000, "once", 1, "2025-01-12", "2025-01-12");
    line(fromBank, 0, 8_000, null, card, null, null);
    String fromCard = schedule(card, -6_000, "once", 1, "2025-01-13", "2025-01-13");
    line(fromCard, 0, -6_000, null, bank, null, null);

    JsonNode unpaid = forecast("2025-01-31", bank, card);
    assertEquals(true, missing(unpaid, card));
    assertEquals(-14_000, end(unpaid, card));
    assertEquals(1_014_000, end(unpaid, bank));
    assertEquals(List.of(8_000L), amounts(fromBank, null));
    assertEquals(List.of(-6_000L), amounts(fromCard, null));

    String pay = payBill(bank, card, "2025-02-15");
    // Closing 20 Jan owes both advances: 8,000 + 6,000.
    assertEquals(List.of(-14_000L), amounts(pay, null));
    JsonNode paid = forecast("2025-02-15", bank, card);
    assertEquals(false, missing(paid, card));
    assertEquals(0, end(paid, card));
    assertEquals(1_000_000, end(paid, bank));
  }

  // ---- how much --------------------------------------------------------------------------------

  @Test
  void aCardInCreditAtClosingIsPaidNothing() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", 5_000);
    txn(card, "2025-01-05", -1_000);
    String pay = payBill(bank, card, "2025-01-15");

    // Closing 20 Dec: 5,000 in credit. Closing 20 Jan: still 4,000 in credit.
    assertEquals(List.of(0L, 0L), amounts(pay, "2025-02-15"));
    JsonNode f = forecast("2025-02-15", bank, card);
    assertEquals(4_000, end(f, card));
    assertEquals(1_000_000, end(f, bank));
    assertEquals(false, missing(f, card));
  }

  @Test
  void bookedPaymentsAndRefundsAfterClosingReduceThePayment() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    txn(card, "2025-01-02", 10_000);
    txn(card, "2025-01-12", 2_500);
    String pay = payBill(bank, card, "2025-01-15");

    // 50,000 - 10,000 - 2,500 (dated after today, before the due date) = 37,500.
    assertEquals(List.of(-37_500L), amounts(pay, null));
    JsonNode f = forecast("2025-01-15", bank, card);
    assertEquals(0, end(f, card));
    assertEquals(962_500, end(f, bank));
  }

  @Test
  void aSecondBillLaterInThePeriodDoesNotPayAgain() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -40_000);
    String first = payBill(bank, card, "2025-01-15");
    String second = payBill(bank, card, "2025-01-18");

    assertEquals(List.of(-40_000L), amounts(first, "2025-01-31"));
    assertEquals(List.of(0L), amounts(second, "2025-01-31"));
    JsonNode f = forecast("2025-01-31", bank, card);
    assertEquals(0, end(f, card));
    assertEquals(960_000, end(f, bank));
  }

  @Test
  void twoBillsOnTheSameDayPayTheStatementOnce() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -40_000);
    String one = payBill(bank, card, "2025-01-15");
    String two = payBill(bank, card, "2025-01-15");

    assertEquals(-40_000, amounts(one, null).get(0) + amounts(two, null).get(0));
    JsonNode f = forecast("2025-01-15", bank, card);
    assertEquals(0, end(f, card));
    assertEquals(960_000, end(f, bank));
  }

  // ---- exceptions and overdue ------------------------------------------------------------------

  @Test
  void aChangedAmountIsKeptAndTheNextPaymentTakesTheRest() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    String pay = payBill(bank, card, "2025-01-15");
    changeException(pay, "2025-01-15", null, -20_000L);

    // 20,000 as set by the user; closing 20 Jan then owes 30,000.
    assertEquals(List.of(-20_000L, -30_000L), amounts(pay, "2025-02-15"));
    assertEquals(0, end(forecast("2025-02-15", card), card));
  }

  @Test
  void aSkippedPaymentRollsIntoTheNextOne() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    txn(card, "2025-01-05", -1_000);
    String pay = payBill(bank, card, "2025-01-15");
    skipException(pay, "2025-01-15");

    assertEquals(List.of(-51_000L), amounts(pay, "2025-02-15"));
    JsonNode f = forecast("2025-02-15", bank, card);
    assertEquals(0, end(f, card));
    assertEquals(949_000, end(f, bank));
  }

  @Test
  void aMovedPaymentUsesTheStatementBeforeItsNewDate() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    txn(card, "2025-01-18", -1_000);
    String pay = payBill(bank, card, "2025-01-15");
    changeException(pay, "2025-01-15", "2025-01-22", null);

    // Moved past closing 20 Jan, which owes 51,000; 15 Feb then has nothing left to pay.
    assertEquals(List.of(-51_000L, 0L), amounts(pay, "2025-02-15"));
    JsonNode f = forecast("2025-02-15", bank, card);
    assertEquals(-51_000, balanceOn(f, card, "2025-01-21"));
    assertEquals(0, balanceOn(f, card, "2025-01-22"));
  }

  @Test
  void anOverduePaymentIsReducedByWhatWasCreditedUpToToday() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    txn(card, "2025-01-08", 10_000);
    String pay = payBill(bank, card, "2025-01-05");

    // Closing 20 Dec owed 50,000; 10,000 paid since. 5 Feb: nothing is left.
    assertEquals(List.of(-40_000L, 0L), amounts(pay, "2025-02-05"));
    JsonNode f = forecast("2025-02-05", bank, card);
    assertEquals(0, balanceOn(f, card, TODAY));
    assertEquals(960_000, balanceOn(f, bank, TODAY));
    assertEquals(0, end(f, card));
  }

  @Test
  void anOverduePaymentCountsAnUnenteredRefundDueAfterIt() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    schedule(card, 10_000, "once", 1, "2025-01-08", "2025-01-08");
    String pay = payBill(bank, card, "2025-01-05");

    // Both count today: 50,000 less the 10,000 refund due on the 8th, however the bills are asked
    // for.
    assertEquals(List.of(-40_000L), amounts(pay, null));
    assertEquals(List.of(-40_000L), amounts(pay, "2025-01-06"));
    assertEquals(List.of(-40_000L), amounts(pay, "2025-01-31"));
    JsonNode f = forecast("2025-01-31", bank, card);
    assertEquals(0, balanceOn(f, card, TODAY));
    assertEquals(960_000, balanceOn(f, bank, TODAY));
  }

  @Test
  void anOverduePaymentCountsFixedCreditsOfABillThatAlsoPaysAnotherCard() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    String other = account("CANARY_OTHER_CARD", "credit_card");
    exec(
        "update account set statement_day = 20, payment_rule = 'statement_balance' where uid = ?",
        other);
    txn(other, "2024-12-11", -2_000);
    String pay = payBill(bank, card, "2025-01-05");
    // Two lines to one card are fixed; the line to the other card is worked out.
    String mixed = schedule(bank, -10_099, "once", 1, "2025-01-08", "2025-01-08");
    line(mixed, 0, -5_000, null, card, null, null);
    line(mixed, 1, -5_000, null, card, null, null);
    line(mixed, 2, -STORED, null, other, null, null);

    assertEquals(List.of(-40_000L), amounts(pay, "2025-01-31"));
    assertEquals(List.of(-12_000L), amounts(mixed, "2025-01-31"));
    JsonNode f = forecast("2025-01-31", card, other);
    assertEquals(0, end(f, card));
    assertEquals(0, end(f, other));
  }

  // ---- shapes of the paying schedule -----------------------------------------------------------

  @Test
  void aScheduleOfTheCardWithATransferFromTheBankPaysIt() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    String pay = schedule(card, STORED, "monthly", 1, "2025-01-15", "2025-01-15");
    line(pay, 0, STORED, null, bank, null, null);

    JsonNode bill = bills(pay, null).get(0);
    assertEquals(50_000, bill.get("amountCents").asLong());
    assertEquals(50_000, bill.get("lines").get(0).get("amountCents").asLong());
    JsonNode f = forecast("2025-01-15", bank, card);
    assertEquals(0, end(f, card));
    assertEquals(950_000, end(f, bank));
    assertEquals(false, missing(f, card));
  }

  /** A 250 cent fee line and the transfer to the card; the card owes 50,000. */
  private String[] feeBill() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    String pay = schedule(bank, -250 - STORED, "monthly", 1, "2025-01-15", "2025-01-15");
    line(pay, 0, -250, category("CANARY_BILLS", null, 0), null, null, null);
    line(pay, 1, -STORED, null, card, null, null);
    return new String[] {bank, card, pay};
  }

  @Test
  void anExtraFeeLineKeepsItsAmountAndTheTotalFollows() throws Exception {
    String[] s = feeBill();

    JsonNode bill = bills(s[2], null).get(0);
    assertEquals(-50_250, bill.get("amountCents").asLong());
    assertEquals(-250, bill.get("lines").get(0).get("amountCents").asLong());
    assertEquals(-50_000, bill.get("lines").get(1).get("amountCents").asLong());
    assertTrue(bill.get("linesMatch").asBoolean());
    JsonNode f = forecast("2025-01-15", s[0], s[1]);
    assertEquals(0, end(f, s[1]));
    assertEquals(949_750, end(f, s[0]));
  }

  // ---- entering --------------------------------------------------------------------------------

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

  @Test
  void enteringWritesBothSidesFromBookedTransactionsAlone() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    txn(card, "2025-01-02", 1_000);
    // Overdue and not entered: in the projection, but not booked.
    schedule(card, -3_000, "once", 1, "2024-12-18", "2024-12-18");
    String pay = payBill(bank, card, "2025-01-15");
    assertEquals(List.of(-52_000L), amounts(pay, null));

    // The seeded transactions have no splits; entering must add none of its own to the check.
    long seededWithoutSplits = count("v_chk_split_totals");
    String txnUid = enter(pay, "2025-01-15");

    assertEquals(-49_000, queryLong("select amount_cents from txn where uid = ?", txnUid));
    assertEquals(
        -49_000,
        queryLong("select amount_cents from txn_split where txn_id = ?", id("txn", txnUid)));
    assertEquals(-49_000, entered(bank, pay));
    assertEquals(49_000, entered(card, pay));
    assertEquals(seededWithoutSplits, count("v_chk_split_totals"));
    assertEquals(0, count("v_chk_transfers"));
    // Closing 20 Jan: booked debt is nil, the unentered charge of 3,000 is still projected.
    assertEquals(List.of(-3_000L), amounts(pay, null));
  }

  @Test
  void enteringTheLaterOfTwoBillsFirstPaysTheStatementOnce() throws Exception {
    String bank = bank();
    String card = card(20);
    txn(card, "2024-12-10", -50_000);
    String early = payBill(bank, card, "2025-01-12");
    String late = payBill(bank, card, "2025-01-15");

    enter(late, "2025-01-15");
    assertEquals(50_000, entered(card, late));

    // Booked on the 15th, after the early bill is due, but for the same statement.
    assertEquals(List.of(0L), amounts(early, null));
    enter(early, "2025-01-12");
    assertEquals(0, entered(card, early));
    assertEquals(0, end(forecast("2025-01-31", card), card));
  }

  @Test
  void enteringAPaymentWithAFeeWritesTheFeeAndTheStatementBalance() throws Exception {
    String[] s = feeBill();

    // The seeded transactions have no splits; entering must add none of its own to the check.
    long seededWithoutSplits = count("v_chk_split_totals");
    String txnUid = enter(s[2], "2025-01-15");

    assertEquals(-50_250, queryLong("select amount_cents from txn where uid = ?", txnUid));
    assertEquals(50_000, entered(s[1], s[2]));
    assertEquals(seededWithoutSplits, count("v_chk_split_totals"));
    assertEquals(0, count("v_chk_transfers"));
  }
}
