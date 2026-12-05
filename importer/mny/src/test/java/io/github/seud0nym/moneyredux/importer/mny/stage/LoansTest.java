package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Loan terms, Money's monthly interest rule and the transaction-price fallback. Synthetic numbers
 * only.
 */
class LoansTest {

  private static Loans.Loan loan(String rate) {
    var rows =
        List.of(new Loans.Row(21, Double.valueOf(rate), null, "-6764.8100", "0.0000", 336L, 201L));
    return Loans.transform(rows, Set.of(21L), Set.of(201L)).get(21L);
  }

  @Test
  void termsAreIntegersAndUnsigned() {
    Loans.Loan l = loan("5.9");
    assertEquals(new Loans.Loan(21, 5_900_000L, 676_481L, 0L, 336L, 201L), l);
    assertTrue(
        Loans.transform(
                List.of(new Loans.Row(99, 1.0, null, "-1.00", null, null, null)),
                Set.of(21L),
                Set.of())
            .isEmpty(),
        "loan on an unstaged account is dropped");
    assertNull(
        Loans.transform(
                List.of(new Loans.Row(21, null, 6.7, "-1.00", null, -1L, 999L)),
                Set.of(21L),
                Set.of())
            .get(21L)
            .interestCategoryId(),
        "unknown interest category");
  }

  @Test
  void amortisationReproducesAMoneyRegisterToTheCent() {
    // A 12-payment run on a synthetic loan, interest rounded half-up each month as Money does.
    Loans.Loan l = loan("5.9");
    long balance = -111_111_111L;
    long[] principal = new long[11];
    for (int i = 0; i < 11; i++) {
      long interest = Loans.monthlyInterest(l, balance);
      principal[i] = 676_481L - interest;
      balance += principal[i];
    }
    assertEquals(130_185L, principal[0]);
    assertEquals(136_729L, principal[10]);
    assertEquals(-109_643_350L, balance);
  }

  @Test
  void splitKeepsTheTotalAndSignsTheLines() {
    Loans.Loan l = loan("6.7");
    assertEquals(
        List.of(-15_050L, -7_402L),
        Loans.split(List.of(-22_452L, 0L), 0, 1, l, -1_325_792L, "monthly", 1));
    assertEquals(
        List.of(7_402L, 15_050L, 99L),
        Loans.split(List.of(0L, 22_452L, 99L), 1, 0, l, -1_325_792L, "monthly", 1));
    assertNull(
        Loans.split(List.of(-100L, 0L), 0, 1, l, -1_325_792L, "monthly", 1),
        "interest above the payment");
    assertNull(Loans.monthlyInterest(new Loans.Loan(1, null, null, null, null, null), 100L));
  }

  @Test
  void weeklyAndFortnightlyLoansUseDaysOverAYear() {
    // Synthetic weekly loan: 1,500.00 at 7.2%, payment 76.09, as a Money register works it, payment
    // by payment.
    Loans.Loan weekly =
        Loans.transform(
                List.of(new Loans.Row(28, 7.2, null, "-76.0900", null, 20L, 202L)),
                Set.of(28L),
                Set.of(202L))
            .get(28L);
    long balance = -150_000L;
    long[] interest = new long[14];
    for (int i = 0; i < 14; i++) {
      interest[i] = Loans.periodInterest(weekly, balance, "weekly", 1);
      balance += 7_609L - interest[i];
    }
    assertEquals(207L, interest[0]);
    assertEquals(197L, interest[1]);
    assertEquals(73L, interest[13]);
    assertEquals(-45_439L, balance);
    // Fortnightly (every 2 weeks): 2,500.00 at 6.9%.
    Loans.Loan fortnightly =
        Loans.transform(
                List.of(new Loans.Row(29, 6.9, null, "-128.5000", null, 20L, 202L)),
                Set.of(29L),
                Set.of(202L))
            .get(29L);
    assertEquals(662L, Loans.periodInterest(fortnightly, -250_000L, "weekly", 2));
    assertEquals(
        List.of(-12_350L, -500L),
        Loans.split(List.of(-12_850L, 0L), 0, 1, fortnightly, -188_735L, "weekly", 2));
  }

  @Test
  void monthAndYearBasedLoansUseFractionsOfAYear() {
    // Synthetic loans as on the sample, with Money's interest for each payment.
    Loans.Loan twiceMonthly = loan(30, 5.0);
    assertEquals(1_042L, Loans.periodInterest(twiceMonthly, -500_000L, "semi_monthly", 1));
    assertEquals(982L, Loans.periodInterest(twiceMonthly, -471_446L, "semi_monthly", 1));
    Loans.Loan quarterly = loan(31, 6.0);
    assertEquals(1_500L, Loans.periodInterest(quarterly, -100_000L, "monthly", 3));
    assertEquals(1_142L, Loans.periodInterest(quarterly, -76_106L, "monthly", 3));
    Loans.Loan fourMonthly = loan(32, 3.0);
    assertEquals(3_837L, Loans.periodInterest(fourMonthly, -383_655L, "monthly", 4));
    Loans.Loan annual = loan(33, 10.0);
    assertEquals(5_000L, Loans.periodInterest(annual, -50_000L, "yearly", 1));
    assertEquals(
        List.of(-23_810L, -5_000L),
        Loans.split(List.of(-28_810L, 0L), 0, 1, annual, -50_000L, "yearly", 1));
    assertNull(Loans.periodInterest(annual, -50_000L, "daily", 1), "daily: no rule");
    assertNull(Loans.periodInterest(loan(34, null), -50_000L, "monthly", 1), "no rate");
  }

  private static Loans.Loan loan(long id, Double rate) {
    return Loans.transform(
            List.of(new Loans.Row(id, rate, null, "-1.0000", null, 20L, 202L)),
            Set.of(id),
            Set.of(202L))
        .get(id);
  }

  @Test
  void securityWithoutAListPriceTakesItsTransactionPrice() {
    var invs =
        List.of(
            new Transactions.InvestmentTxn(
                1,
                1,
                LocalDate.of(2021, 6, 6),
                10L,
                1L,
                625000,
                null,
                null,
                null,
                null,
                false,
                Transactions.GRFTT_INVESTMENT));
    var r =
        Investments.transform(
            List.of(
                new Investments.SecRow(10, "CANARY Bond", null, 10L, false),
                new Investments.SecRow(11, "CANARY Listed", null, 1L, false)),
            List.of(new Investments.PriceRow(1, 11, "2021-01-01T00:00:00", 2.0)),
            List.of(new Investments.DetailRow(1, 1.0, 6000.0, null, -1L, null)),
            List.of(),
            invs,
            Set.of(1L),
            Investments.DEFAULT_SIGNS);
    assertTrue(
        r.prices().contains(new Investments.Price(10, LocalDate.of(2021, 6, 6), 1_000_000L, true)));
    assertTrue(
        r.prices()
            .contains(new Investments.Price(11, LocalDate.of(2021, 1, 1), 2_000_000L, false)));
    assertEquals(1, r.tally().get(Adjustment.PRICE_FROM_TRANSACTION));
    assertEquals(
        Map.of(1L, Map.of(10L, 6_000_000_000L)),
        Investments.holdings(r.quantities(), Investments.DEFAULT_SIGNS));
  }

  @Test
  void transactionPriceForAMissingSecurityIsNotStaged() {
    var invs =
        List.of(
            new Transactions.InvestmentTxn(
                1,
                1,
                LocalDate.of(2021, 6, 6),
                99L,
                1L,
                625000,
                null,
                null,
                null,
                null,
                false,
                Transactions.GRFTT_INVESTMENT));
    var r =
        Investments.transform(
            List.of(new Investments.SecRow(10, "CANARY Bond", null, 10L, false)),
            List.of(),
            List.of(new Investments.DetailRow(1, 1.0, 6000.0, null, -1L, null)),
            List.of(),
            invs,
            Set.of(1L),
            Investments.DEFAULT_SIGNS);
    assertTrue(r.prices().isEmpty(), "no price for security 99, which has no SEC row");
    assertEquals(0, r.tally().get(Adjustment.PRICE_FROM_TRANSACTION));
  }
}
