package io.github.seud0nym.moneyredux.server.schedule;

import java.math.BigInteger;

/**
 * Money's interest rule for one loan payment, as the importer applies it ({@code
 * importer/mny/docs/money-notes.md}, Loans; {@code Loans.periodInterest}), matched there to the
 * cent on every payment of the sample's loans. Pure; exact integer arithmetic, rounded half-up.
 *
 * <ul>
 *   <li>every n months: balance x rate / 100 x n / 12;
 *   <li>every n years: balance x rate / 100 x n;
 *   <li>twice a month: balance x rate / 100 / 24 (not the days between payments);
 *   <li>every n weeks: balance x rate / 100 x 7n / 365.
 * </ul>
 *
 * Daily and one-off payments have no rule.
 */
public final class LoanInterest {

  private LoanInterest() {}

  /**
   * Interest in cents ({@code >= 0}) for one payment.
   *
   * @param balanceCents the loan balance before the payment; its sign is ignored
   * @param annualRateE6 the annual rate in percent x 1,000,000 (6.5% = 6,500,000)
   * @return null when the frequency has no rule; {@link Long#MAX_VALUE} when the interest is larger
   *     (a huge stored interval), which is more than any payment, so the stored split is kept
   */
  public static Long periodInterest(
      long balanceCents, long annualRateE6, Frequency frequency, long intervalCount) {
    return periodInterest(BigInteger.valueOf(balanceCents), annualRateE6, frequency, intervalCount);
  }

  /**
   * As {@link #periodInterest(long, long, Frequency, long)}, for a projected balance that need not
   * fit in a long.
   */
  public static Long periodInterest(
      BigInteger balanceCents, long annualRateE6, Frequency frequency, long intervalCount) {
    if (intervalCount < 1 || annualRateE6 < 0) {
      return null;
    }
    BigInteger n = BigInteger.valueOf(intervalCount);
    // interest = |balance| x rateE6 x numerator / denominator, where rateE6 / 100,000,000 is the
    // annual fraction.
    BigInteger numerator;
    long denominator;
    switch (frequency) {
      case WEEKLY -> {
        numerator = n.multiply(BigInteger.valueOf(7));
        denominator = 36_500_000_000L;
      }
      case SEMI_MONTHLY -> {
        if (intervalCount != 1) {
          return null;
        }
        numerator = BigInteger.ONE;
        denominator = 2_400_000_000L;
      }
      case MONTHLY -> {
        numerator = n;
        denominator = 1_200_000_000L;
      }
      case YEARLY -> {
        numerator = n;
        denominator = 100_000_000L;
      }
      default -> {
        return null;
      }
    }
    BigInteger product =
        balanceCents.abs().multiply(BigInteger.valueOf(annualRateE6)).multiply(numerator);
    BigInteger d = BigInteger.valueOf(denominator);
    // Half-up for a value >= 0: floor((2p + d) / 2d).
    BigInteger interest = product.shiftLeft(1).add(d).divide(d.shiftLeft(1));
    return interest.min(BigInteger.valueOf(Long.MAX_VALUE)).longValueExact();
  }
}
