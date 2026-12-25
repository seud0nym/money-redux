package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Paying a card after reconciling its statement (issue #537, decisions D20 and D22): {@code GET
 * /api/statements/{uid}/payment}, and entering a bill with the amount the user reviewed. Today is
 * 2025-01-10, base currency AUD. Synthetic data, canary strings.
 *
 * <p>Unless a test says otherwise the statement closed on 2025-01-05 owing 50,000 cents, and the
 * payment bills carry a stored amount of 99 cents.
 */
class CardPayOfferApiTest extends ScheduleApiTestBase {

  private static final long STORED = 99;
  private static final long OWED = 50_000;
  private static final long MINIMUM = 2_500;
  private static final String CLOSED_ON = "2025-01-05";
  private static final String DUE = "2025-01-15";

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
  private String card() throws SQLException {
    String uid = account("CANARY_CARD", "credit_card");
    txn(uid, "2024-12-10", -OWED);
    return uid;
  }

  /** A card paid its statement balance. */
  private String fullCard() throws SQLException {
    String uid = card();
    exec(
        "update account set statement_day = 5, payment_rule = 'statement_balance' where uid = ?",
        uid);
    return uid;
  }

  private String statement(String account, String on, String status, long closing, Long minimum)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status, finished_at_ms, minimum_payment_cents)"
            + " values (?, ?, ?, 0, ?, ?, ?, ?)",
        uid,
        id("account", account),
        on,
        closing,
        status,
        status.equals("done") ? 1L : null,
        minimum);
    return uid;
  }

  /** The usual finished statement of a card; minimum may be null. */
  private String done(String card, Long minimum) throws SQLException {
    return statement(card, CLOSED_ON, "done", -OWED, minimum);
  }

  /** A monthly bill of the bank account: one transfer line to the card. */
  private String payBill(String bank, String card, String nextDue) throws SQLException {
    String s = schedule(bank, -STORED, "monthly", 1, nextDue, nextDue);
    line(s, 0, -STORED, null, card, null, null);
    return s;
  }

  /** A bill of the card itself: one transfer line from the bank account. */
  private String cardBill(String card, String bank, String nextDue) throws SQLException {
    String s = schedule(card, STORED, "monthly", 1, nextDue, nextDue);
    line(s, 0, STORED, null, bank, null, null);
    return s;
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

  private JsonNode payment(String statementUid) throws Exception {
    return get("/api/statements/" + statementUid + "/payment", 200);
  }

  private void assertAmounts(String statementUid, long amount, long paid) throws Exception {
    JsonNode p = payment(statementUid);
    assertEquals(amount, p.get("amountCents").asLong(), "amountCents: " + p);
    assertEquals(paid, p.get("paidCents").asLong(), "paidCents: " + p);
  }

  /** The schedule's next bill as {@code GET /api/bills} gives it. */
  private JsonNode listed(String scheduleUid) throws Exception {
    for (JsonNode b : get("/api/bills", 200).get("bills")) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)) {
        return b;
      }
    }
    throw new AssertionError("bill not listed");
  }

  private void assertBill(String statementUid, String scheduleUid) throws Exception {
    JsonNode expected = listed(scheduleUid);
    assertEquals(expected, payment(statementUid).get("bill"));
  }

  private void assertNoBill(String statementUid) throws Exception {
    JsonNode p = payment(statementUid);
    assertEquals(true, p.has("bill"), "bill must be present: " + p);
    assertEquals(true, p.get("bill").isNull(), "bill must be null: " + p);
  }

  private void assertNotFound(String statementUid) throws Exception {
    JsonNode e = get("/api/statements/" + statementUid + "/payment", 404);
    assertEquals("NOT_FOUND", e.get("code").asText());
  }

  /** The request body of an enter or skip with extra JSON properties. */
  private String request(String scheduleUid, String extra) throws Exception {
    String bare = billBody(DUE, null, billVersion(scheduleUid));
    return bare.substring(0, bare.length() - 1) + "," + extra + "}";
  }

  private static String override(String cardUid, long cents) {
    return "\"cardAccountUid\":\"" + cardUid + "\",\"cardAmountCents\":" + cents;
  }

  /** Enters the bill paying the card the given amount; returns the new transaction's uid. */
  private String enterPaying(String scheduleUid, String cardUid, long cents) throws Exception {
    return post(
            "/api/bills/" + scheduleUid + "/enter",
            request(scheduleUid, override(cardUid, cents)),
            201)
        .get("txnUid")
        .asText();
  }

  private long amountOf(String txnUid) throws SQLException {
    return queryLong("select amount_cents from txn where uid = ?", txnUid);
  }

  private long splitAmount(String txnUid, int lineNo) throws SQLException {
    return queryLong(
        "select amount_cents from txn_split where txn_id = ? and line_no = ?",
        id("txn", txnUid),
        lineNo);
  }

  private long entered(String accountUid, String scheduleUid) throws SQLException {
    return queryLong(
        "select sum(amount_cents) from txn where account_id = ? and schedule_id = ?",
        id("account", accountUid),
        id("schedule", scheduleUid));
  }

  private void assertRefused(String scheduleUid, String extra, String field) throws Exception {
    String body = request(scheduleUid, extra);
    long txns = count("txn");
    long splits = count("txn_split");

    JsonNode e = post("/api/bills/" + scheduleUid + "/enter", body, 400);

    assertEquals("BAD_REQUEST", e.get("code").asText(), extra);
    assertEquals(field, e.get("params").get("field").asText(), extra);
    assertEquals(txns, count("txn"), extra);
    assertEquals(splits, count("txn_split"), extra);
    assertEquals(
        DUE,
        queryString("select next_due_on from schedule where uid = ?", scheduleUid),
        "schedule must not advance");
  }

  // ---- which statements ------------------------------------------------------------------------

  @Test
  void anUnfinishedStatementHasNoPaymentOffer() throws Exception {
    String card = card();
    assertAmounts(done(card, MINIMUM), MINIMUM, 0);

    assertNotFound(statement(card, "2025-01-09", "open", -OWED, MINIMUM));
  }

  @Test
  void aStatementOfAnAccountThatIsNotACardHasNoPaymentOffer() throws Exception {
    assertAmounts(done(card(), MINIMUM), MINIMUM, 0);
    String savings = account("CANARY_SAVINGS", "bank");

    assertNotFound(statement(savings, CLOSED_ON, "done", 100, null));
  }

  @Test
  void anUnknownStatementIsNotFound() throws Exception {
    assertAmounts(done(card(), MINIMUM), MINIMUM, 0);

    assertNotFound(Uid.next());
  }

  // ---- the amount of a card paid in full -------------------------------------------------------

  @Test
  void aCardPaidInFullOffersTheClosingBalanceOwed() throws Exception {
    assertAmounts(done(fullCard(), MINIMUM), OWED, 0);
  }

  @Test
  void everyCreditAfterTheStatementIsTakenOffTheClosingBalance() throws Exception {
    String card = fullCard();
    String statement = done(card, null);
    txn(card, "2025-01-06", 300);
    split(card, "2025-01-07", 200, null);
    split(card, "2025-01-08", 45, category("CANARY_BILLS", null, 0));

    assertAmounts(statement, OWED - 545, 545);
  }

  @Test
  void chargesVoidsAndCreditsUpToTheStatementDateAreNotTakenOff() throws Exception {
    String card = fullCard();
    String statement = done(card, null);
    txn(card, "2025-01-04", 11);
    txn(card, CLOSED_ON, 22);
    txn(card, "2025-01-07", -400);
    txn(card, "2025-01-07", 500, 1);

    assertAmounts(statement, OWED, 0);
  }

  @Test
  void creditsOverTheClosingBalanceLeaveNothingToPay() throws Exception {
    String card = fullCard();
    String statement = done(card, null);
    txn(card, "2025-01-06", OWED + 1);

    assertAmounts(statement, 0, OWED + 1);
  }

  @Test
  void aStatementInCreditOrAtZeroLeavesNothingToPay() throws Exception {
    String card = fullCard();

    assertAmounts(statement(card, "2024-11-05", "done", 750, null), 0, 0);
    assertAmounts(statement(card, "2024-11-06", "done", 0, null), 0, 0);
  }

  @Test
  void theAmountIsExactToTheCent() throws Exception {
    String card = fullCard();
    String statement = statement(card, CLOSED_ON, "done", -100_001, null);
    txn(card, "2025-01-06", 33);
    txn(card, "2025-01-07", 33);
    txn(card, "2025-01-08", 33);

    assertAmounts(statement, 99_902, 99);
  }

  @Test
  void aCreditOnNewYearsDayIsAfterAYearEndStatement() throws Exception {
    String card = fullCard();
    String statement = statement(card, "2024-12-31", "done", -OWED, null);
    txn(card, "2024-12-31", 11);
    txn(card, "2025-01-01", 22);

    assertAmounts(statement, OWED - 22, 22);
  }

  // ---- the amount of a card not paid in full ---------------------------------------------------

  @Test
  void aCardNotPaidInFullOffersTheStatementMinimum() throws Exception {
    assertAmounts(done(card(), MINIMUM), MINIMUM, 0);
  }

  @Test
  void onlyTransfersAndUncategorisedCreditsAreTakenOffTheMinimum() throws Exception {
    String card = card();
    String statement = done(card, MINIMUM);
    txn(card, CLOSED_ON, 600);
    txn(card, "2025-01-06", 300);
    split(card, "2025-01-07", 200, null);
    split(card, "2025-01-07", 450, category("CANARY_BILLS", null, 0));
    txn(card, "2025-01-07", -400);
    txn(card, "2025-01-07", 500, 1);

    assertAmounts(statement, MINIMUM - 500, 500);
  }

  @Test
  void paymentsOverTheMinimumLeaveNothingToPay() throws Exception {
    String card = card();
    String statement = done(card, MINIMUM);
    txn(card, "2025-01-06", MINIMUM + 1);

    assertAmounts(statement, 0, MINIMUM + 1);
  }

  @Test
  void aMinimumOfZeroLeavesNothingToPay() throws Exception {
    assertAmounts(done(card(), 0L), 0, 0);
  }

  @Test
  void withoutAMinimumTheAmountIsLeftToTheUser() throws Exception {
    String card = card();
    String statement = done(card, null);
    txn(card, "2025-01-06", 300);

    JsonNode p = payment(statement);

    assertEquals(true, p.has("amountCents"), "amountCents must be present");
    assertEquals(true, p.get("amountCents").isNull(), "amountCents must be null: " + p);
    assertEquals(0, p.get("paidCents").asLong());
  }

  // ---- the bill --------------------------------------------------------------------------------

  @Test
  void theBillThatPaysACardPaidInFullIsOfferedAsTheBillsListShowsIt() throws Exception {
    String card = fullCard();
    String statement = done(card, null);

    assertBill(statement, payBill(bank(), card, DUE));
  }

  @Test
  void aCardWithNoRuleAndNoMinimumStillOffersItsBill() throws Exception {
    String card = card();
    String statement = done(card, null);

    assertBill(statement, payBill(bank(), card, DUE));
  }

  @Test
  void aScheduleOfTheCardWithATransferFromTheBankIsOffered() throws Exception {
    String card = card();
    String statement = done(card, MINIMUM);

    assertBill(statement, cardBill(card, bank(), DUE));
  }

  @Test
  void aBillWithAFeeLineAsWellAsTheTransferIsOffered() throws Exception {
    String card = card();
    String statement = done(card, null);
    String bill = schedule(bank(), -250 - STORED, "monthly", 1, DUE, DUE);
    line(bill, 0, -250, category("CANARY_BILLS", null, 0), null, null, null);
    line(bill, 1, -STORED, null, card, null, null);

    assertBill(statement, bill);
  }

  @Test
  void theBillDueEarliestIsOfferedEvenWhenItsScheduleIsNewer() throws Exception {
    String bank = bank();
    String card = card();
    String statement = done(card, null);
    payBill(bank, card, "2025-01-20");

    assertBill(statement, payBill(bank, card, DUE));
  }

  @Test
  void aMovedOccurrenceIsOrderedByTheDateItWasMovedTo() throws Exception {
    String bank = bank();
    String card = card();
    String statement = done(card, null);
    String moved = payBill(bank, card, DUE);
    changeException(moved, DUE, "2025-01-25", null);

    assertBill(statement, payBill(bank, card, "2025-01-20"));
  }

  @Test
  void billsDueTheSameDayOfferTheOlderSchedule() throws Exception {
    String bank = bank();
    String card = card();
    String statement = done(card, null);
    String older = payBill(bank, card, DUE);
    payBill(bank, card, DUE);

    assertBill(statement, older);
  }

  @Test
  void aCardWithNoScheduleHasNoBill() throws Exception {
    assertNoBill(done(card(), MINIMUM));
  }

  @Test
  void aBillPayingAnotherCardIsNotOffered() throws Exception {
    String other = account("CANARY_OTHER", "credit_card");
    String card = card();
    payBill(bank(), other, DUE);

    assertNoBill(done(card, null));
  }

  @Test
  void anEndedScheduleIsNotOffered() throws Exception {
    String card = card();
    String bill = payBill(bank(), card, DUE);
    setSchedule(bill, "is_active", 0);

    assertNoBill(done(card, null));
  }

  @Test
  void aBillTakingMoneyOutOfTheCardIsNotOffered() throws Exception {
    String bank = bank();
    String card = card();
    String fromBank = schedule(bank, STORED, "monthly", 1, DUE, DUE);
    line(fromBank, 0, STORED, null, card, null, null);
    String fromCard = schedule(card, -STORED, "monthly", 1, DUE, DUE);
    line(fromCard, 0, -STORED, null, bank, null, null);

    assertNoBill(done(card, null));
  }

  @Test
  void aBillThatCannotBeEnteredIsNotOffered() throws Exception {
    String card = card();
    payBill(account("CANARY_USD", "bank", "USD"), card, DUE);
    String reminder = schedule(null, -STORED, "monthly", 1, DUE, DUE);
    line(reminder, 0, -STORED, null, card, null, null);

    assertNoBill(done(card, null));
  }

  @Test
  void aLoanPaymentScheduleIsNotOffered() throws Exception {
    String card = card();
    loanBill(card);

    assertNoBill(done(card, null));
  }

  /** A loan payment from the bank that also has a transfer line to the card. */
  private String loanBill(String card) throws SQLException {
    String bank = bank();
    String loanAccount = account("CANARY_LOAN", "loan");
    txn(loanAccount, "2024-12-01", -1_000_000);
    loan(loanAccount, "monthly_rate", "2024-01-01", 6_000_000);
    String s = schedule(bank, -100_000 - STORED, "monthly", 1, DUE, DUE);
    line(s, 0, -100_000, null, loanAccount, "principal", null);
    line(s, 1, 0, category("CANARY_BILLS", null, 0), null, "interest", null);
    line(s, 2, -STORED, null, card, null, null);
    return s;
  }

  // ---- entering with the reviewed amount -------------------------------------------------------

  @Test
  void enteringWithACardAmountWritesItOnBothSidesAndAdvancesTheSchedule() throws Exception {
    String card = card();
    String statement = done(card, MINIMUM);
    String bill = payBill(bank(), card, DUE);

    String txnUid = enterPaying(bill, card, 12_345);

    assertEquals(-12_345, amountOf(txnUid));
    assertEquals(-12_345, splitAmount(txnUid, 0));
    assertEquals(12_345, entered(card, bill));
    assertEquals(0, count("v_chk_transfers"));
    assertEquals("2025-02-15", queryString("select next_due_on from schedule where uid = ?", bill));
    assertEquals(-STORED, queryLong("select amount_cents from schedule where uid = ?", bill));
    assertAmounts(statement, 0, 12_345);
  }

  @Test
  void aCardAmountReplacesTheStatementBalanceOfACardPaidInFull() throws Exception {
    String card = fullCard();
    String statement = done(card, null);
    String bill = payBill(bank(), card, DUE);

    String txnUid = enterPaying(bill, card, 1);

    assertEquals(-1, amountOf(txnUid));
    assertEquals(1, entered(card, bill));
    assertAmounts(statement, OWED - 1, 1);
  }

  @Test
  void anExtraFeeLineKeepsItsAmountAndTheTotalMovesByTheDifference() throws Exception {
    String card = card();
    String bill = schedule(bank(), -250 - STORED, "monthly", 1, DUE, DUE);
    line(bill, 0, -250, category("CANARY_BILLS", null, 0), null, null, null);
    line(bill, 1, -STORED, null, card, null, null);

    String txnUid = enterPaying(bill, card, 5_000);

    assertEquals(-5_250, amountOf(txnUid));
    assertEquals(-250, splitAmount(txnUid, 0));
    assertEquals(-5_000, splitAmount(txnUid, 1));
    assertEquals(5_000, entered(card, bill));
  }

  @Test
  void aScheduleOfTheCardTakesTheCardAmountAsAPositiveTotal() throws Exception {
    String bank = bank();
    String card = card();
    String bill = cardBill(card, bank, DUE);

    String txnUid = enterPaying(bill, card, 5_000);

    assertEquals(5_000, amountOf(txnUid));
    assertEquals(5_000, splitAmount(txnUid, 0));
    assertEquals(-5_000, entered(bank, bill));
    assertEquals(0, count("v_chk_transfers"));
  }

  @Test
  void onlyTheLineOfTheNamedCardChangesOnABillForTwoCards() throws Exception {
    String other = account("CANARY_OTHER", "credit_card");
    String card = card();
    String bill = schedule(bank(), -333, "monthly", 1, DUE, DUE);
    line(bill, 0, -111, null, other, null, null);
    line(bill, 1, -222, null, card, null, null);

    String txnUid = enterPaying(bill, card, 5_000);

    assertEquals(-5_111, amountOf(txnUid));
    assertEquals(111, entered(other, bill));
    assertEquals(5_000, entered(card, bill));
  }

  @Test
  void aChangedBillIsRefusedWithACardAmountAndNothingIsWritten() throws Exception {
    String card = card();
    String bill = payBill(bank(), card, DUE);
    long reviewed = billVersion(bill);
    setSchedule(bill, "memo", "CANARY_MEMO");
    String bare = billBody(DUE, null, reviewed);
    long txns = count("txn");

    JsonNode e =
        post(
            "/api/bills/" + bill + "/enter",
            bare.substring(0, bare.length() - 1) + "," + override(card, 5_000) + "}",
            409);

    assertEquals("BILL_CHANGED", e.get("code").asText());
    assertEquals(txns, count("txn"));
  }

  @Test
  void oneCardPropertyWithoutTheOtherIsRefusedNamingTheMissingOne() throws Exception {
    String card = card();
    String bill = payBill(bank(), card, DUE);

    assertRefused(bill, "\"cardAccountUid\":\"" + card + "\"", "cardAmountCents");
    assertRefused(bill, "\"cardAmountCents\":5000", "cardAccountUid");
  }

  @Test
  void aCardAmountThatIsNotAPositiveWholeNumberOfCentsIsRefused() throws Exception {
    String card = card();
    String bill = payBill(bank(), card, DUE);

    for (String bad : List.of("0", "-1", "-5000", "12.5")) {
      assertRefused(
          bill,
          "\"cardAccountUid\":\"" + card + "\",\"cardAmountCents\":" + bad,
          "cardAmountCents");
    }
  }

  @Test
  void aCardTheBillDoesNotPayIsRefused() throws Exception {
    String bank = bank();
    String card = card();
    String other = account("CANARY_OTHER", "credit_card");
    String bill = payBill(bank, card, DUE);

    for (String uid : List.of(other, bank, Uid.next())) {
      assertRefused(bill, override(uid, 5_000), "cardAccountUid");
    }
  }

  @Test
  void aBillTakingMoneyOutOfTheCardDoesNotPayIt() throws Exception {
    String card = card();
    String bill = schedule(bank(), STORED, "monthly", 1, DUE, DUE);
    line(bill, 0, STORED, null, card, null, null);

    assertRefused(bill, override(card, 5_000), "cardAccountUid");
  }

  @Test
  void aLoanPaymentDoesNotPayACard() throws Exception {
    String card = card();

    assertRefused(loanBill(card), override(card, 5_000), "cardAccountUid");
  }

  @Test
  void skippingWithACardPropertyIsRefusedAndTheScheduleStays() throws Exception {
    String card = card();
    String bill = payBill(bank(), card, DUE);

    for (String extra :
        List.of(
            override(card, 5_000),
            "\"cardAccountUid\":\"" + card + "\"",
            "\"cardAmountCents\":5000")) {
      JsonNode e = post("/api/bills/" + bill + "/skip", request(bill, extra), 400);
      assertEquals("BAD_REQUEST", e.get("code").asText(), extra);
    }
    assertEquals(DUE, queryString("select next_due_on from schedule where uid = ?", bill));
  }
}
