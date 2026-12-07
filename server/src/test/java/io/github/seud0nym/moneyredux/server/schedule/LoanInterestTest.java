package io.github.seud0nym.moneyredux.server.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/** LoanInterest.periodInterest: the importer's loan rule. Synthetic balances and rates only. */
class LoanInterestTest {

  private static final long SIX_PERCENT = 6_000_000L;

  @Test
  void monthlyIsBalanceTimesRateOverTwelve() {
    // 100,000.00 at 6% a year: 500.00 a month.
    assertEquals(
        50_000L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.MONTHLY, 1));
    assertEquals(
        49_750L, LoanInterest.periodInterest(9_950_000L, SIX_PERCENT, Frequency.MONTHLY, 1));
  }

  @Test
  void interestBeyondTheLongRangeIsCappedAtTheLargestLong() {
    assertEquals(
        Long.MAX_VALUE,
        LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.MONTHLY, Long.MAX_VALUE));
  }

  @Test
  void everyNMonthsScalesByN() {
    assertEquals(
        150_000L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.MONTHLY, 3));
    assertEquals(
        100_000L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.MONTHLY, 2));
  }

  @Test
  void yearlyIsBalanceTimesRateTimesYears() {
    assertEquals(
        600_000L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.YEARLY, 1));
    assertEquals(
        1_200_000L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.YEARLY, 2));
  }

  @Test
  void twiceAMonthIsTheRateOverTwentyFour() {
    assertEquals(
        25_000L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.SEMI_MONTHLY, 1));
  }

  @Test
  void weeklyAndFortnightlyUseA365DayYear() {
    // 10,000,000 x 6% x 7 / 365 = 11,506.85 -> 11,507.
    assertEquals(
        11_507L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.WEEKLY, 1));
    // x 14 / 365 = 23,013.70 -> 23,014.
    assertEquals(
        23_014L, LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.WEEKLY, 2));
  }

  @Test
  void frequenciesWithNoRuleGiveNull() {
    assertNull(LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.DAILY, 1));
    assertNull(LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.DAILY, 30));
    assertNull(LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.ONCE, 1));
    assertNull(LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.SEMI_MONTHLY, 2));
  }

  @Test
  void roundsHalfUpToTheCent() {
    // 100 cents at 6% a month is 0.5 cent: up to 1.
    assertEquals(1L, LoanInterest.periodInterest(100L, SIX_PERCENT, Frequency.MONTHLY, 1));
    assertEquals(0L, LoanInterest.periodInterest(99L, SIX_PERCENT, Frequency.MONTHLY, 1));
    assertEquals(1L, LoanInterest.periodInterest(101L, SIX_PERCENT, Frequency.MONTHLY, 1));
    // 1.5 and 2.5 both go up (not banker's rounding).
    assertEquals(2L, LoanInterest.periodInterest(300L, SIX_PERCENT, Frequency.MONTHLY, 1));
    assertEquals(3L, LoanInterest.periodInterest(500L, SIX_PERCENT, Frequency.MONTHLY, 1));
    // 9,899,750 x 6% / 12 = 49,498.75 -> 49,499.
    assertEquals(
        49_499L, LoanInterest.periodInterest(9_899_750L, SIX_PERCENT, Frequency.MONTHLY, 1));
  }

  @Test
  void theSignOfTheBalanceIsIgnored() {
    assertEquals(
        50_000L, LoanInterest.periodInterest(-10_000_000L, SIX_PERCENT, Frequency.MONTHLY, 1));
    assertEquals(
        LoanInterest.periodInterest(10_000_000L, SIX_PERCENT, Frequency.YEARLY, 1),
        LoanInterest.periodInterest(-10_000_000L, SIX_PERCENT, Frequency.YEARLY, 1));
  }

  @Test
  void zeroBalanceOrZeroRateGivesZeroInterestNotNull() {
    assertEquals(0L, LoanInterest.periodInterest(0L, SIX_PERCENT, Frequency.MONTHLY, 1));
    assertEquals(0L, LoanInterest.periodInterest(10_000_000L, 0L, Frequency.MONTHLY, 1));
  }

  @Test
  void aProductBeyondALongIsStillExact() {
    // 9e12 x 12,345,678 = 1.11111102e20 overflows a long; / 1.2e9 = 92,592,585,000 exactly.
    assertEquals(
        92_592_585_000L,
        LoanInterest.periodInterest(9_000_000_000_000L, 12_345_678L, Frequency.MONTHLY, 1));
  }
}
