package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The account a line of a bill's template transfers to: a loan payment's principal, or any other
 * transfer among the lines. Synthetic numbers only.
 */
class ScheduleLineTransferTest {

  static final long BANK = 7;
  static final long LOAN = 8;
  static final long SAVINGS = 9;
  static final long NOT_STAGED = 99;
  static final long INTEREST = 202;
  static final long TEMPLATE = 10;

  static final BillProfile.Row BILL =
      new BillProfile.Row(
          1,
          3L,
          3L,
          1.0,
          "2026-01-15T00:00:00",
          0L,
          null,
          -1L,
          -1L,
          1L,
          0L,
          TEMPLATE,
          -1L,
          -1L,
          -1L);

  static Transactions.Row trn(long htrn, Long acct, String amt, Long category) {
    return new Transactions.Row(
        htrn, acct, "2026-01-15T00:00:00", amt, null, -1L, null, 1L << 21, 0L, category);
  }

  /**
   * A monthly bill of -200.00 with a principal line (child 11) whose other side (row 12) is in
   * {@code principalTo}, then an interest line (child 13).
   */
  static Schedules.Result run(Long payFrom, long principalTo, String interestAmount) {
    List<Transactions.Row> trn =
        List.of(
            trn(TEMPLATE, payFrom, "-200.00", null),
            trn(11, payFrom, "-200.00", null),
            trn(12, principalTo, "200.00", null),
            trn(13, payFrom, interestAmount, INTEREST));
    return Schedules.transform(
        List.of(BILL),
        trn,
        List.of(
            new Transactions.SplitLink(11, TEMPLATE, 0),
            new Transactions.SplitLink(13, TEMPLATE, 1)),
        List.of(new Transactions.XferLink(11, 12)),
        Set.of(BANK, LOAN, SAVINGS),
        new HashSet<>(), // asked about a null account, which Set.of() refuses
        Set.of(),
        Set.of(INTEREST),
        List.of(),
        Map.of(),
        Map.of(LOAN, new Loans.Loan(LOAN, 6_000_000L, 20_000L, null, null, INTEREST)),
        (acct, on) -> -1_000_000L,
        Set.of(),
        LocalDate.of(2026, 1, 1));
  }

  @Test
  void principalLineOfALoanPaymentNamesItsLoan() {
    Schedules.Result r = run(BANK, LOAN, "0.00");
    assertEquals("loan", r.schedules().get(0).amountMethod());
    assertNull(r.schedules().get(0).transferAccountId(), "the bill is not a transfer as a whole");
    // Interest on 10,000.00 at 6% for a month: 50.00.
    assertEquals(
        List.of(
            new Schedules.Split(1, 0, null, -15_000, null, LOAN),
            new Schedules.Split(1, 1, INTEREST, -5_000, null, null)),
        r.splits());
    assertEquals(1, r.tally().get(Adjustment.SCHEDULE_LINE_TRANSFER));
    assertEquals(0, r.tally().get(Adjustment.TRANSFER_SIDE_NOT_STAGED));
  }

  @Test
  void loanPaymentFromNoAccountStillNamesItsLoan() {
    Schedules.Result r = run(null, LOAN, "0.00");
    assertNull(r.schedules().get(0).accountId());
    assertEquals("loan", r.schedules().get(0).amountMethod());
    assertEquals(LOAN, r.splits().get(0).transferAccountId());
  }

  @Test
  void loanPaymentKeepingItsTemplateLinesNamesItsLoanToo() {
    Schedules.Result r = run(BANK, LOAN, "-1.00");
    assertEquals("fixed", r.schedules().get(0).amountMethod());
    assertEquals(LOAN, r.splits().get(0).transferAccountId());
  }

  @Test
  void transferLineToAnAccountThatIsNotALoanIsStagedToo() {
    Schedules.Result r = run(BANK, SAVINGS, "0.00");
    assertEquals("fixed", r.schedules().get(0).amountMethod());
    assertEquals(SAVINGS, r.splits().get(0).transferAccountId());
    assertNull(r.splits().get(1).transferAccountId());
    assertEquals(1, r.tally().get(Adjustment.SCHEDULE_LINE_TRANSFER));
  }

  @Test
  void transferLineWhoseOtherSideIsNotStagedIsCounted() {
    Schedules.Result r = run(BANK, NOT_STAGED, "0.00");
    assertNull(r.splits().get(0).transferAccountId());
    assertEquals(0, r.tally().get(Adjustment.SCHEDULE_LINE_TRANSFER));
    assertEquals(1, r.tally().get(Adjustment.TRANSFER_SIDE_NOT_STAGED));
  }

  @Test
  void transferLineToTheBillsOwnAccountIsNotATransfer() {
    Schedules.Result r = run(LOAN, LOAN, "0.00");
    assertNull(r.splits().get(0).transferAccountId());
    assertEquals("fixed", r.schedules().get(0).amountMethod());
    assertEquals(1, r.tally().get(Adjustment.TRANSFER_SIDE_NOT_STAGED));
  }
}
