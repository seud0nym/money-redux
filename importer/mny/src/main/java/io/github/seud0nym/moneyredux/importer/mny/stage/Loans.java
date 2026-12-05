package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Loan terms (ACCT loan columns) and Money's interest rule for the next loan payment. Pure.
 *
 * <p>Money stores a loan payment schedule's template with a principal line (a transfer to the loan account) and an
 * interest line of 0.00: it works the split out when the payment is due. Verified on the sample file (2026-12-02) for
 * two monthly loans, every payment to the cent: interest = loan balance before the payment x annual rate / 100 / 12,
 * rounded half-up to cents; principal = payment - interest. Weekly loans (every n weeks) use days instead of months,
 * verified (2026-12-03) on a weekly and a fortnightly loan, every payment to the cent: interest = balance x annual
 * rate / 100 x (7 x n) / 365, rounded half-up. Other frequencies are not known and are left to Money's template.
 */
public final class Loans {

    /** Raw ACCT columns for one loan account; any may be null when the column is absent. */
    public record Row(long hacct, Double rateUser, Double rateCalc, String payment, String balloon, Long paymentCount,
                      Long interestCategory) { }

    /**
     * @param rateE6 annual rate in percent x 1,000,000 (5.9% = 5,900,000)
     */
    public record Loan(long accountId, Long rateE6, Long paymentCents, Long balloonCents, Long paymentCount,
                       Long interestCategoryId) { }

    /** Loan balance in cents (as stored: negative for money owed) from all transactions dated before {@code on}. */
    public interface Balances {
        long before(long accountId, LocalDate on);
    }

    private Loans() {
    }

    public static Map<Long, Loan> transform(List<Row> rows, java.util.Set<Long> accountIds,
                                            java.util.Set<Long> categoryIds) {
        Map<Long, Loan> out = new TreeMap<>();
        for (Row r : rows) {
            if (!accountIds.contains(r.hacct())) {
                continue;
            }
            Double rate = r.rateUser() != null ? r.rateUser() : r.rateCalc();
            Long rateE6 = rate == null ? null
                    : BigDecimal.valueOf(rate).movePointRight(6).setScale(0, RoundingMode.HALF_EVEN).longValueExact();
            Long cat = r.interestCategory() != null && categoryIds.contains(r.interestCategory())
                    ? r.interestCategory() : null;
            out.put(r.hacct(), new Loan(r.hacct(), rateE6, abs(cents(r.payment())), abs(cents(r.balloon())),
                    r.paymentCount() == null || r.paymentCount() < 0 ? null : r.paymentCount(), cat));
        }
        return out;
    }

    /**
     * Interest in cents (positive) for one monthly payment on a loan whose balance is {@code balanceCents}; null when
     * the loan has no rate.
     */
    public static Long monthlyInterest(Loan loan, long balanceCents) {
        if (loan.rateE6() == null) {
            return null;
        }
        return BigDecimal.valueOf(Math.abs(balanceCents)).multiply(BigDecimal.valueOf(loan.rateE6()))
                .divide(BigDecimal.valueOf(1_200_000_000L), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /**
     * Interest in cents (positive) for one payment of a schedule with the staged {@code frequency} and
     * {@code intervalCount}, rounded half-up; null when the loan has no rate or the frequency has no known rule.
     * Money's rule, matched to the cent on every payment of the sample loans (2026-12-05): a payment every n months is
     * balance x rate / 100 x n / 12 (monthly, quarterly, every four months); every n years balance x rate / 100 x n;
     * twice a month balance x rate / 100 / 24; every n weeks balance x rate / 100 x 7n / 365. Daily has no rule.
     */
    public static Long periodInterest(Loan loan, long balanceCents, String frequency, int intervalCount) {
        if (loan.rateE6() == null || intervalCount < 1 || frequency == null) {
            return null;
        }
        long n = intervalCount;
        // Interest = |balance| x rateE6 x numerator / denominator, where rateE6 / 100,000,000 is the annual fraction.
        long numerator;
        long denominator;
        switch (frequency) {
            case "weekly" -> {
                numerator = 7 * n;
                denominator = 36_500_000_000L;
            }
            case "semi_monthly" -> {
                if (n != 1) {
                    return null;
                }
                numerator = 1;
                denominator = 2_400_000_000L;
            }
            case "monthly" -> {
                numerator = n;
                denominator = 1_200_000_000L;
            }
            case "yearly" -> {
                numerator = n;
                denominator = 100_000_000L;
            }
            default -> {
                return null;
            }
        }
        return BigDecimal.valueOf(Math.abs(balanceCents)).multiply(BigDecimal.valueOf(loan.rateE6()))
                .multiply(BigDecimal.valueOf(numerator))
                .divide(BigDecimal.valueOf(denominator), 0, RoundingMode.HALF_UP).longValueExact();
    }

    /**
     * The template's split lines with the loan's principal and interest worked out for one payment of a schedule with
     * the staged {@code frequency} and {@code intervalCount}. {@code principalLine} and {@code interestLine} index into
     * {@code lines}; the total is unchanged. Null when it cannot be done (no rate, unknown frequency rule, interest not
     * below the payment).
     */
    public static List<Long> split(List<Long> lines, int principalLine, int interestLine, Loan loan, long balanceCents,
                                   String frequency, int intervalCount) {
        Long interest = periodInterest(loan, balanceCents, frequency, intervalCount);
        long total = lines.get(principalLine) + lines.get(interestLine);
        if (interest == null || interest >= Math.abs(total)) {
            return null;
        }
        long sign = total < 0 ? -1 : 1;
        List<Long> out = new ArrayList<>(lines);
        out.set(interestLine, sign * interest);
        out.set(principalLine, total - sign * interest);
        return out;
    }

    private static Long cents(String decimal) {
        if (decimal == null) {
            return null;
        }
        return MoneyValues.cents(decimal);
    }

    private static Long abs(Long v) {
        return v == null ? null : Math.abs(v);
    }
}
