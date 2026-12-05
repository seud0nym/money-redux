package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/** Conversions from raw archive values (see RawArchiver's mapping) to staging values. */
public final class MoneyValues {

    /** Dates outside this range are treated as unset (Money uses sentinels such as 1899-12-30 or far-future dates). */
    public static final LocalDate MIN_DATE = LocalDate.of(1900, 1, 1);
    public static final LocalDate MAX_DATE = LocalDate.of(2100, 12, 31);

    /** TRN.grftt bit 8: voided. <b>(unverified)</b>, from the old importer. */
    public static final long GRFTT_VOID = 1L << 8;
    /** TRN.grftt bits 14, 17, 18, 19, 21: excluded from registers. <b>(unverified)</b>, from the old importer. */
    public static final long GRFTT_EXCLUDED = (1L << 14) | (1L << 17) | (1L << 18) | (1L << 19) | (1L << 21);

    private MoneyValues() {
    }

    /**
     * An exact decimal string to integer cents.
     *
     * @throws ArithmeticException if the value has fractional cents or does not fit in a long
     * @throws NumberFormatException if it is not a decimal
     */
    public static long cents(String decimal) {
        return new BigDecimal(decimal).movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact();
    }

    /** The date part of an ISO local date-time, or null if absent, unparseable or outside the usable range. */
    public static LocalDate usableDate(String isoDateTime) {
        if (isoDateTime == null || isoDateTime.length() < 10) {
            return null;
        }
        try {
            LocalDate d = LocalDate.parse(isoDateTime.substring(0, 10));
            return d.isBefore(MIN_DATE) || d.isAfter(MAX_DATE) ? null : d;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Trimmed text, or null if null or blank. */
    public static String clean(String s) {
        if (s == null) {
            return null;
        }
        String t = s.strip();
        return t.isEmpty() ? null : t;
    }
}
