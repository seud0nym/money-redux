package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;

/**
 * Money's schedule frequency, as found on the real file (2026-12-01, matched against the real file's bill list): base
 * frequency {@code frq} (0 once, 1 daily, 2 weekly, 3 monthly, 4 quarterly, 5 yearly) and {@code cFrqInst},
 * occurrences per base period (0.25 every 4 periods, 0.5 every 2, 1 every period, 2 twice per period).
 * Pure.
 */
public final class ScheduleRules {

    /** A staging frequency: one of the schema's frequencies and an interval count. */
    public record Frequency(String frequency, int intervalCount) { }

    private ScheduleRules() {
    }

    /** The staging frequency for Money's codes, or null if not representable. */
    public static Frequency frequency(Long frq, Double cFrqInst) {
        if (frq == null) {
            return null;
        }
        double c = cFrqInst == null ? 1.0 : cFrqInst;
        switch (frq.intValue()) {
            case 0:
                return new Frequency("once", 1);
            case 1:
                return everyN("daily", c, 1);
            case 2:
                return everyN("weekly", c, 1);
            case 3:
                if (c == 2.0) {
                    return new Frequency("semi_monthly", 1);
                }
                return everyN("monthly", c, 1);
            case 4:
                return everyN("monthly", c, 3);
            case 5:
                if (c == 2.0) {
                    return new Frequency("monthly", 6);
                }
                return everyN("yearly", c, 1);
            default:
                return null;
        }
    }

    private static Frequency everyN(String base, double c, int multiplier) {
        if (c <= 0 || c > 1) {
            return null;
        }
        double n = 1.0 / c;
        long rounded = Math.round(n);
        if (Math.abs(n - rounded) > 1e-9) {
            return null;
        }
        return new Frequency(base, (int) rounded * multiplier);
    }

    /** The date {@code n} occurrences after {@code start} (n may be 0). Month-based steps keep the start's day. */
    public static LocalDate advance(LocalDate start, Frequency f, int n) {
        if (n <= 0 || f.frequency().equals("once")) {
            return start;
        }
        long k = (long) f.intervalCount() * n;
        return switch (f.frequency()) {
            case "daily" -> start.plusDays(k);
            case "weekly" -> start.plusWeeks(k);
            case "monthly" -> start.plusMonths(k);
            case "yearly" -> start.plusYears(k);
            case "semi_monthly" -> semiMonthly(start, n);
            default -> start;
        };
    }

    /**
     * Twice a month, on day pair (d, d + 15); a pair starting on the 15th uses the 15th and the last day of the month
     * (from the old importer's notes; not seen in the real file, so <b>(unverified)</b>).
     */
    static LocalDate semiMonthly(LocalDate start, int n) {
        int first = start.getDayOfMonth() <= 15 ? start.getDayOfMonth() : start.getDayOfMonth() - 15;
        boolean onSecond = start.getDayOfMonth() > 15;
        LocalDate month = start.withDayOfMonth(1);
        for (int i = 0; i < n; i++) {
            if (onSecond) {
                month = month.plusMonths(1);
            }
            onSecond = !onSecond;
        }
        if (!onSecond) {
            return month.withDayOfMonth(Math.min(first, month.lengthOfMonth()));
        }
        int second = first == 15 ? month.lengthOfMonth() : Math.min(first + 15, month.lengthOfMonth());
        return month.withDayOfMonth(second);
    }
}
