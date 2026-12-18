package io.github.seud0nym.moneyredux.server.schedule;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * One schedule's rule (docs/schema-design.md, D6): a base frequency every {@code intervalCount}
 * periods, with the day of the month for month-based rules. Pure.
 *
 * <p>Month-based rules resolve an anchor day in each target month, so a rule on the 31st gives Jan
 * 31, Feb 28, Mar 31 and never drifts to the 28th. Day -1 is the last day of the month; a day past
 * the month's end is its last day.
 *
 * @param intervalCount {@code >= 1}: every n days, weeks, months or years; for {@link
 *     Frequency#SEMI_MONTHLY}, the pair of days every n months
 * @param monthDay the day for monthly rules, the first day for semi-monthly ones; null: from {@code
 *     startOn}
 * @param monthDay2 the second day of a semi-monthly rule; null: 15 days after the first
 * @param startOn the schedule's first date, the anchor when the days are not given
 */
public record Recurrence(
    Frequency frequency,
    long intervalCount,
    Integer monthDay,
    Integer monthDay2,
    LocalDate startOn) {

  /** The last day of the month. */
  public static final int LAST_DAY = -1;

  public Recurrence {
    if (frequency == null || startOn == null) {
      throw new IllegalArgumentException("frequency and start are required");
    }
    if (intervalCount < 1) {
      throw new IllegalArgumentException("interval must be at least 1");
    }
  }

  /** The last date a book holds: its date checks accept years 0000 to 9999. */
  public static final LocalDate LAST_DATE = LocalDate.of(9999, 12, 31);

  /**
   * The rule date after the occurrence {@code on}; null for a schedule that happens once, and when
   * the next date would be after {@link #LAST_DATE}: there is no further occurrence.
   */
  public LocalDate next(LocalDate on) {
    LocalDate after;
    try {
      after = step(on);
    } catch (DateTimeException | ArithmeticException e) {
      // Past the last date a LocalDate holds, so past LAST_DATE too.
      return null;
    }
    return after == null || after.isAfter(LAST_DATE) ? null : after;
  }

  private LocalDate step(LocalDate on) {
    long n = intervalCount;
    return switch (frequency) {
      case ONCE -> null;
      case DAILY -> on.plusDays(n);
      case WEEKLY -> on.plusWeeks(n);
      case MONTHLY -> {
        int anchor = monthDay != null ? monthDay : startOn.getDayOfMonth();
        yield day(YearMonth.from(on).plusMonths(n), anchor);
      }
      case YEARLY -> {
        int anchor;
        if (monthDay != null) {
          anchor = monthDay;
        } else if (on.getMonth() == startOn.getMonth()) {
          // Back to the start's day, so 29 February comes round again in a leap year.
          anchor = startOn.getDayOfMonth();
        } else {
          anchor = on.getDayOfMonth();
        }
        yield day(YearMonth.from(on).plusYears(n), anchor);
      }
      case SEMI_MONTHLY -> semiMonthly(on, n);
    };
  }

  private LocalDate semiMonthly(LocalDate on, long n) {
    int[] days = semiMonthlyDays();
    int d1 = days[0];
    int d2 = days[1];
    YearMonth month = YearMonth.from(on);
    LocalDate a = day(month, d1);
    LocalDate b = day(month, d2);
    LocalDate early = a.isAfter(b) ? b : a;
    LocalDate late = a.isAfter(b) ? a : b;
    if (early.isAfter(on)) {
      return early;
    }
    if (late.isAfter(on)) {
      return late;
    }
    YearMonth later = month.plusMonths(n);
    LocalDate c = day(later, d1);
    LocalDate d = day(later, d2);
    return c.isAfter(d) ? d : c;
  }

  /** Whether a semi-monthly rule selects the same day twice, before calendar clamping. */
  public boolean hasDuplicateSemiMonthlyDays() {
    if (frequency != Frequency.SEMI_MONTHLY) {
      return false;
    }
    int[] days = semiMonthlyDays();
    return days[0] == days[1];
  }

  /** The two days of a semi-monthly rule, as stored or derived from the start. */
  private int[] semiMonthlyDays() {
    int d1;
    int d2;
    if (monthDay == null) {
      // As the importer derives them from the start (ScheduleRules, Schedules); a stored second
      // day is kept.
      int day = startOn.getDayOfMonth();
      d1 = day <= 15 ? day : day - 15;
      if (monthDay2 != null) {
        d2 = monthDay2;
      } else {
        d2 = d1 == 15 ? LAST_DAY : d1 + 15;
      }
    } else {
      d1 = monthDay;
      if (monthDay2 != null) {
        d2 = monthDay2;
      } else {
        d2 = d1 >= 15 || d1 == LAST_DAY ? LAST_DAY : d1 + 15;
      }
    }
    return new int[] {d1, d2};
  }

  /**
   * The first date the rule gives on or after {@code from}, counted from {@code startOn}: the
   * rule's days in the start's period and in every {@code intervalCount}-th period after it, never
   * before {@code startOn}. A one-off schedule's only date is {@code startOn}. Null when there is
   * no such date by {@link #LAST_DATE}. Used when a schedule's rule changes, to find its next date.
   */
  public LocalDate firstOnOrAfter(LocalDate from) {
    LocalDate floor = from.isBefore(startOn) ? startOn : from;
    LocalDate out;
    try {
      out = firstFrom(floor);
    } catch (DateTimeException | ArithmeticException e) {
      return null;
    }
    return out == null || out.isAfter(LAST_DATE) ? null : out;
  }

  private LocalDate firstFrom(LocalDate floor) {
    long n = intervalCount;
    switch (frequency) {
      case ONCE -> {
        return startOn.isBefore(floor) ? null : startOn;
      }
      case DAILY, WEEKLY -> {
        // A step too long for a long has only its first date: the start.
        long step = frequency == Frequency.DAILY ? n : saturatingMultiply(n, 7);
        long days = ChronoUnit.DAYS.between(startOn, floor);
        long periods = Math.ceilDiv(days, step);
        // The start needs no arithmetic; a later date past the long range throws, so none.
        return periods == 0 ? startOn : startOn.plusDays(Math.multiplyExact(periods, step));
      }
      default -> {
        YearMonth first = YearMonth.from(startOn);
        // The start's period is read before any later one, so an interval past the long range
        // still gives the dates in it.
        long monthsPerPeriod = frequency == Frequency.YEARLY ? saturatingMultiply(n, 12) : n;
        long k = ChronoUnit.MONTHS.between(first, YearMonth.from(floor)) / monthsPerPeriod;
        // The period holding the floor, or the one after it (its days may all be before it).
        for (long i = k; i <= k + 1; i++) {
          YearMonth month = first.plusMonths(Math.multiplyExact(i, monthsPerPeriod));
          for (LocalDate d : daysIn(month)) {
            if (!d.isBefore(floor)) {
              return d;
            }
          }
        }
        throw new IllegalStateException("no rule date in two periods");
      }
    }
  }

  private static long saturatingMultiply(long a, long b) {
    return a > Long.MAX_VALUE / b ? Long.MAX_VALUE : a * b;
  }

  /** The rule's dates in one month of a month-based rule, earliest first. */
  private List<LocalDate> daysIn(YearMonth month) {
    return switch (frequency) {
      case MONTHLY -> List.of(day(month, monthDay != null ? monthDay : startOn.getDayOfMonth()));
      case YEARLY -> List.of(day(month, monthDay != null ? monthDay : startOn.getDayOfMonth()));
      case SEMI_MONTHLY -> {
        int[] days = semiMonthlyDays();
        LocalDate a = day(month, days[0]);
        LocalDate b = day(month, days[1]);
        yield a.isAfter(b) ? List.of(b, a) : List.of(a, b);
      }
      default -> throw new IllegalStateException("not a month-based rule");
    };
  }

  /** The anchor day in a month: -1, or a day past the month's end, is the last day. */
  static LocalDate day(YearMonth month, int anchor) {
    if (anchor == LAST_DAY || anchor > month.lengthOfMonth()) {
      return month.atEndOfMonth();
    }
    if (anchor < 1) {
      throw new IllegalArgumentException("day of month out of range");
    }
    return month.atDay(anchor);
  }
}
