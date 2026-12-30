package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.sql.SQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The whole payment on a loan account's rows (issue #643), in the register and a statement: {@code
 * paymentCents}. Fixed today 2025-01-10. Synthetic data, canary strings.
 */
class LoanPaymentsApiTest extends ScheduleApiTestBase {

  private String loan;
  private String cheque;
  private String interest;
  private String fees;

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    loan = account("CANARY_LOAN", "loan");
    cheque = account("CANARY_CHEQUE", "bank");
    interest = category("CANARY_BILLS", null, 0);
    fees = category("CANARY_POWER", null, 0);
  }

  // ---- seeding ---------------------------------------------------------------------------------

  /** A line to seed: a category's, uncategorised, or a transfer to an account. */
  private record Line(long cents, String category, String to) {}

  private static Line cat(long cents, String category) {
    return new Line(cents, category, null);
  }

  private static Line none(long cents) {
    return new Line(cents, null, null);
  }

  private static Line to(String account, long cents) {
    return new Line(cents, null, account);
  }

  private String addLine(String txn, int no, long cents, String category) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        uid,
        id("txn", txn),
        no,
        cents,
        category == null ? null : id("category", category));
    return uid;
  }

  /**
   * A transaction with these lines, and for each transfer a transaction in the other account that
   * is its other side, for {@code rate} times as much.
   */
  private String enter(String account, int rate, Line... lines) throws SQLException {
    long total = 0;
    for (Line l : lines) {
      total += l.cents();
    }
    String txn = txn(account, "2025-01-02", total);
    for (int i = 0; i < lines.length; i++) {
      Line l = lines[i];
      String here = addLine(txn, i, l.cents(), l.category());
      if (l.to() != null) {
        long there = -l.cents() * rate;
        String other = addLine(txn(l.to(), "2025-01-02", there), 0, there, null);
        conn.setAutoCommit(false);
        String link = "update txn_split set transfer_split_id = ? where uid = ?";
        exec(link, id("txn_split", other), here);
        exec(link, id("txn_split", here), other);
        conn.commit();
        conn.setAutoCommit(true);
      }
    }
    return txn;
  }

  private JsonNode rows(String account) throws Exception {
    return get("/api/accounts/" + account + "/register", 200).get("rows");
  }

  /** A statement of the loan, begun now. */
  private JsonNode statement() throws Exception {
    return post(
        "/api/accounts/" + loan + "/statements",
        "{\"statementOn\":\"2025-01-05\",\"openingBalanceCents\":0,"
            + "\"closingBalanceCents\":0,\"currencyCode\":\"AUD\"}",
        201);
  }

  /** The loan has one row, with this principal and this whole payment (null: none). */
  private void assertRow(String loan, long principal, Long payment) throws Exception {
    JsonNode rows = rows(loan);
    assertEquals(1, rows.size());
    assertRow(rows.get(0), principal, payment);
  }

  private static void assertRow(JsonNode row, long principal, Long payment) {
    assertEquals(principal, row.get("amountCents").asLong());
    if (payment == null) {
      assertTrue(isNull(row, "paymentCents"), "no payment");
    } else {
      assertEquals(payment, row.get("paymentCents").asLong());
    }
  }

  // ---- recorded in the loan account alone, as Money does without an account to pay from --------

  @Test
  void aPaymentIsTheLineBeforeInterestIsTakenOff() throws Exception {
    enter(loan, 1, none(22_452), cat(-7_486, interest));

    assertRow(loan, 14_966, 22_452L);
  }

  @Test
  void chargesInAPaymentAreInIt() throws Exception {
    enter(loan, 1, none(22_452), cat(-7_486, interest), cat(-500, fees), cat(-300, fees));

    assertRow(loan, 14_166, 22_452L);
  }

  @Test
  void aFinalPaymentIsAddedToTheRegularOneItIsEnteredWith() throws Exception {
    enter(loan, 1, none(22_452), cat(-100, interest), none(3_000));

    assertRow(loan, 25_352, 25_452L);
  }

  /** The importer adds a line for the difference when Money's lines come to more than the total. */
  @Test
  void aLineThatTakesTheDifferenceOffDoesNotChangeThePayment() throws Exception {
    enter(loan, 1, none(22_452), cat(-7_486, interest), none(-12));

    assertRow(loan, 14_954, 22_452L);
  }

  @Test
  void aPaymentSmallerThanItsInterestIsStillAPayment() throws Exception {
    enter(loan, 1, none(5_000), cat(-7_486, interest));

    assertRow(loan, -2_486, 5_000L);
  }

  @Test
  void anExtraPaymentIsAllPrincipal() throws Exception {
    enter(loan, 1, none(50_000));

    assertRow(loan, 50_000, 50_000L);
  }

  @Test
  void aRowThatTakesNothingOffTheLoanHasNoPayment() throws Exception {
    String opening = txn(loan, "2025-01-01", -1_500_000);
    exec("update txn set kind = 'opening' where uid = ?", opening);
    addLine(opening, 0, -1_500_000, null);
    enter(loan, 1, cat(-7_486, interest));
    enter(loan, 1, to(cheque, -20_000)); // More is borrowed.
    enter(loan, 1, none(0));

    JsonNode rows = rows(loan);
    assertEquals(4, rows.size());
    for (JsonNode row : rows) {
      assertTrue(isNull(row, "paymentCents"), "no payment");
    }
  }

  @Test
  void anOpeningBalanceInCreditIsNotAPayment() throws Exception {
    String opening = txn(loan, "2025-01-01", 100);
    exec("update txn set kind = 'opening' where uid = ?", opening);
    addLine(opening, 0, 100, null);

    assertRow(loan, 100, null);
  }

  @Test
  void aVoidPaymentStillShowsWhatItWas() throws Exception {
    String t = enter(loan, 1, none(22_452), cat(-7_486, interest));
    exec("update txn set is_void = 1 where uid = ?", t);

    assertRow(loan, 14_966, 22_452L);
  }

  // ---- paid from another account ---------------------------------------------------------------

  @Test
  void aPaymentFromABankAccountHasTheInterestAndChargesRecordedThere() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest), cat(-500, fees));

    assertRow(loan, 14_966, 22_952L);
  }

  /**
   * Money's page showed Payment 71.89 for a final payment whose lines came to 0.10 less than its
   * total; the importer adds a line for the difference.
   */
  @Test
  void aDifferenceMoneyLeftInAPaymentFromABankAccountIsPartOfIt() throws Exception {
    enter(cheque, 1, to(loan, -7_169), cat(-10, interest), none(-10));

    assertRow(loan, 7_169, 7_189L);
  }

  @Test
  void aPaymentOfInterestAloneFromABankAccountIsAPayment() throws Exception {
    enter(cheque, 1, to(loan, 0), cat(-7_486, interest));

    assertRow(loan, 0, 7_486L);
  }

  /** The interest not paid is added to the loan. */
  @Test
  void aPaymentFromABankAccountSmallerThanItsInterestIsAPayment() throws Exception {
    enter(cheque, 1, to(loan, 2_486), cat(-7_486, interest));

    assertRow(loan, -2_486, 5_000L);
  }

  @Test
  void borrowingMoreWithAFeeIsNotAPayment() throws Exception {
    enter(cheque, 1, to(loan, 20_000), cat(-500, fees));

    assertRow(loan, -20_000, null);
  }

  @Test
  void aTransferToTheLoanAloneIsThePayment() throws Exception {
    enter(cheque, 1, to(loan, -50_000));

    assertRow(loan, 50_000, 50_000L);
  }

  @Test
  void anExtraPaymentMadeWithARegularOneHasNoneOfItsInterest() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest), to(loan, -10_000));

    JsonNode rows = rows(loan);
    assertEquals(2, rows.size());
    assertRow(rows.get(0), 14_966, 22_452L);
    assertRow(rows.get(1), 10_000, 10_000L);
  }

  @Test
  void aTransferElsewhereInTheSameTransactionIsNotPartOfThePayment() throws Exception {
    String savings = account("CANARY_SAVINGS", "bank");
    enter(cheque, 1, to(savings, -99_000), to(loan, -14_966), cat(-7_486, interest));

    assertRow(loan, 14_966, 22_452L);
    assertTrue(isNull(rows(savings).get(0), "paymentCents"), "not a loan");
  }

  @Test
  void aFeeRefundedInAPaymentIsTakenOffIt() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest), cat(500, fees));

    assertRow(loan, 14_966, 21_952L);
  }

  @Test
  void aRefundLargerThanTheInterestIsTakenOffThePayment() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-486, interest), cat(2_000, fees));

    assertRow(loan, 14_966, 13_452L);
  }

  @Test
  void aLoanPaymentTakenFromPayIsOnlyItsOwnLine() throws Exception {
    enter(cheque, 1, cat(300_000, fees), cat(-80_000, fees), to(loan, -14_966));

    assertRow(loan, 14_966, 14_966L);
  }

  @Test
  void aPaymentToTwoLoansWithInterestCannotBeToldApart() throws Exception {
    String second = account("CANARY_OTHER", "loan");
    enter(cheque, 1, to(loan, -14_966), to(second, -5_000), cat(-7_486, interest));

    assertRow(loan, 14_966, null);
    assertRow(second, 5_000, null);
  }

  @Test
  void aPaymentToTwoLoansWithoutInterestIsEachItsOwn() throws Exception {
    String second = account("CANARY_OTHER", "loan");
    enter(cheque, 1, to(loan, -14_966), to(second, -5_000));

    assertRow(loan, 14_966, 14_966L);
    assertRow(second, 5_000, 5_000L);
  }

  @Test
  void interestInAnotherCurrencyIsNotAddedToTheLoans() throws Exception {
    String usd = account("CANARY_USD", "bank", "USD");
    enter(usd, 2, to(loan, -10_000), cat(-5_000, interest));

    assertRow(loan, 20_000, null);
  }

  @Test
  void aLoanPaymentEnteredFromItsBillHasTheBillsAmount() throws Exception {
    addLine(txn(loan, "2024-12-01", -10_000_000), 0, -10_000_000, null);
    loan(loan, "monthly_rate", "2024-01-01", 6_000_000);
    String s = schedule(cheque, -100_000, "monthly", 1, "2025-01-15", "2025-01-15");
    line(s, 0, -100_000, null, loan, "principal", null);
    line(s, 1, 0, interest, null, "interest", null);

    post("/api/bills/" + s + "/enter", billBody("2025-01-15", null, billVersion(s)), 201);

    JsonNode rows = rows(loan);
    assertEquals(2, rows.size());
    assertRow(rows.get(1), 50_000, 100_000L);
  }

  // ---- where it is given -----------------------------------------------------------------------

  @Test
  void otherAccountsHaveNoPayment() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest));
    enter(cheque, 1, none(22_452), cat(-7_486, interest));

    for (JsonNode row : rows(cheque)) {
      assertTrue(isNull(row, "paymentCents"), "not a loan");
    }
  }

  @Test
  void aFilteredRegisterHasThePaymentToo() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest));

    JsonNode page = get("/api/accounts/" + loan + "/register?q=cheque", 200);

    assertEquals(1, page.get("rows").size());
    assertRow(page.get("rows").get(0), 14_966, 22_452L);
  }

  @Test
  void aLoansStatementHasThePaymentToo() throws Exception {
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest));

    JsonNode rows = statement().get("transactions");
    assertEquals(1, rows.size());
    assertRow(rows.get(0).get("transaction"), 14_966, 22_452L);
  }

  /** Its principal fits, so the register and a statement are read as they would be without it. */
  @Test
  void aPaymentTooLargeForTheApiIsLeftOutAndTheOtherRowsAreShown() throws Exception {
    long huge = Long.MAX_VALUE;
    enter(loan, 1, none(huge), cat(-huge, interest), none(500));
    enter(cheque, 1, to(loan, -100), cat(-huge, interest), cat(99, fees));
    enter(cheque, 1, to(loan, -14_966), cat(-7_486, interest));

    JsonNode rows = rows(loan);
    assertEquals(3, rows.size());
    assertRow(rows.get(0), 500, null);
    assertRow(rows.get(1), 100, null);
    assertRow(rows.get(2), 14_966, 22_452L);
    JsonNode listed = statement().get("transactions");
    assertEquals(3, listed.size());
    assertRow(listed.get(0).get("transaction"), 500, null);
  }

  @Test
  void theOpenApiDescriptionHasThePaymentAsNullable() throws Exception {
    JsonNode row =
        get("/api/openapi.json", 200).get("components").get("schemas").get("RegisterRow");

    JsonNode payment = row.get("properties").get("paymentCents");
    assertEquals("int64", payment.get("format").asText());
    assertTrue(payment.toString().contains("null"), "nullable: " + payment);
  }
}
