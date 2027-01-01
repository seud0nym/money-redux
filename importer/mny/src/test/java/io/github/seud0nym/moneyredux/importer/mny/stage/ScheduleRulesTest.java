package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class ScheduleRulesTest {

  static ScheduleRules.Frequency f(long frq, double c) {
    return ScheduleRules.frequency(frq, c);
  }

  @Test
  void stephensBillListFrequencies() {
    assertEquals(new ScheduleRules.Frequency("weekly", 4), f(2, 0.25), "every four weeks");
    assertEquals(new ScheduleRules.Frequency("weekly", 2), f(2, 0.5), "every other week");
    assertEquals(new ScheduleRules.Frequency("monthly", 3), f(4, 1.0), "every three months");
    assertEquals(new ScheduleRules.Frequency("monthly", 1), f(3, 1.0), "monthly");
    assertEquals(new ScheduleRules.Frequency("monthly", 6), f(5, 2.0), "twice a year");
    assertEquals(new ScheduleRules.Frequency("yearly", 1), f(5, 1.0), "yearly");
  }

  @Test
  void otherCodes() {
    assertEquals(new ScheduleRules.Frequency("once", 1), f(0, 1.0));
    assertEquals(new ScheduleRules.Frequency("daily", 1), f(1, 1.0));
    assertEquals(new ScheduleRules.Frequency("semi_monthly", 1), f(3, 2.0));
    assertEquals(new ScheduleRules.Frequency("monthly", 2), f(3, 0.5));
    assertNull(f(2, 2.0), "twice weekly is not representable");
    assertNull(f(9, 1.0), "unknown base frequency");
    assertNull(f(3, 0.3), "not a whole number of periods");
  }

  @Test
  void advance() {
    LocalDate d = LocalDate.of(2025, 1, 31);
    assertEquals(
        LocalDate.of(2025, 2, 28), ScheduleRules.advance(d, f(3, 1.0), 1), "month end clamps");
    assertEquals(LocalDate.of(2025, 4, 30), ScheduleRules.advance(d, f(4, 1.0), 1), "quarterly");
    assertEquals(LocalDate.of(2025, 2, 28), ScheduleRules.advance(d, f(2, 0.25), 1), "four weeks");
    assertEquals(LocalDate.of(2026, 1, 31), ScheduleRules.advance(d, f(5, 1.0), 1));
    assertEquals(LocalDate.of(2025, 7, 31), ScheduleRules.advance(d, f(5, 2.0), 1), "twice a year");
    assertEquals(d, ScheduleRules.advance(d, f(3, 1.0), 0));
    assertEquals(d, ScheduleRules.advance(d, f(0, 1.0), 5), "once never advances");
  }

  @Test
  void semiMonthlyFromThe15thLandsOnTheLastDay() {
    LocalDate d = LocalDate.of(2025, 1, 15);
    assertEquals(LocalDate.of(2025, 1, 31), ScheduleRules.advance(d, f(3, 2.0), 1));
    assertEquals(LocalDate.of(2025, 2, 15), ScheduleRules.advance(d, f(3, 2.0), 2));
    assertEquals(LocalDate.of(2025, 2, 28), ScheduleRules.advance(d, f(3, 2.0), 3));
    LocalDate d3 = LocalDate.of(2025, 1, 3);
    assertEquals(LocalDate.of(2025, 1, 18), ScheduleRules.advance(d3, f(3, 2.0), 1));
    assertEquals(LocalDate.of(2025, 2, 3), ScheduleRules.advance(d3, f(3, 2.0), 2));
  }

  @Test
  void scheduleOnAClosedAccountIsStagedButNotActive() {
    var bill =
        new BillProfile.Row(
            1, 3L, 5L, 1.0, "2099-01-15T00:00:00", 0L, null, -1L, -1L, 1L, 0L, 10L, -1L, -1L);
    var tmpl =
        new Transactions.Row(
            10, 7L, "2099-01-15T00:00:00", "-12.00", null, -1L, null, 1L << 21, 0L, -1L);
    var open =
        Schedules.transform(
            java.util.List.of(bill),
            java.util.List.of(tmpl),
            java.util.List.of(),
            java.util.List.of(),
            java.util.Set.of(7L),
            java.util.Set.of(),
            java.util.Set.of(),
            java.util.Set.of(),
            LocalDate.of(2026, 1, 1));
    assertEquals(true, open.schedules().get(0).active());
    var closed =
        Schedules.transform(
            java.util.List.of(bill),
            java.util.List.of(tmpl),
            java.util.List.of(),
            java.util.List.of(),
            java.util.Set.of(7L),
            java.util.Set.of(7L),
            java.util.Set.of(),
            java.util.Set.of(),
            LocalDate.of(2026, 1, 1));
    assertEquals(1, closed.schedules().size(), "still staged");
    assertEquals(false, closed.schedules().get(0).active());
    assertEquals(1, closed.tally().get(Adjustment.SCHEDULE_ACCOUNT_CLOSED));
  }

  /**
   * The rows of the sample's twice-monthly estimated bill, with 3 payments: only the head counts
   * them all.
   */
  private static BillProfile.Row revised(
      long hbill, long st, String dt, long nextUnpaid, long max, long iinst) {
    return new BillProfile.Row(
        hbill, st, 3L, 2.0, dt + "T00:00:00", nextUnpaid, null, max, -1L, 9L, iinst, 10L, 3L, -1L);
  }

  private static Schedules.Schedule stageRevised(java.util.List<BillProfile.Row> rows) {
    var tmpl =
        new Transactions.Row(
            10, 7L, "2026-11-01T00:00:00", "-12.00", null, -1L, null, 1L << 21, 0L, -1L);
    return Schedules.transform(
            rows,
            java.util.List.of(tmpl),
            java.util.List.of(),
            java.util.List.of(),
            java.util.Set.of(7L),
            java.util.Set.of(),
            java.util.Set.of(),
            java.util.Set.of(),
            LocalDate.of(2027, 1, 1))
        .schedules()
        .get(0);
  }

  @Test
  void deletedBillWithLaterRowsIsNotActive() {
    // As Money leaves it: the row not yet paid is gone, and the rest end at the payments made.
    var deleted =
        stageRevised(
            java.util.List.of(
                revised(9, 1, "2026-11-01", 3, 3, 0),
                revised(10, 1, "2026-11-16", 1, 3, 1),
                revised(11, 1, "2026-12-01", 1, 3, 2)));
    assertEquals(false, deleted.active());
    assertEquals(3, deleted.maxOccurrences());
    assertEquals(3, deleted.occurrencesDone());
  }

  @Test
  void billWithLaterRowsCountsThePaymentsOnItsHeadRow() {
    for (long max : new long[] {-1, 4}) {
      var live =
          stageRevised(
              java.util.List.of(
                  revised(9, 1, "2026-11-01", 3, max, 0),
                  revised(10, 1, "2026-11-16", 1, max, 1),
                  revised(11, 1, "2026-12-01", 1, max, 2),
                  revised(12, 3, "2026-12-16", 1, max, 3)));
      assertEquals(true, live.active(), "limit " + max);
      assertEquals(3, live.occurrencesDone(), "limit " + max);
      assertEquals(LocalDate.of(2026, 12, 16), live.nextDueOn(), "limit " + max);
    }
  }

  @Test
  void estimatedScheduleAmountsAreRoundedToCents() {
    var tally = new Tally();
    assertEquals(
        1234,
        Schedules.expectedCents("12.3450", 1, tally),
        "half-even: 1234.5 rounds to the even 1234");
    assertEquals(1, tally.get(Adjustment.SCHEDULE_AMOUNT_ROUNDED));
    assertEquals(-1234, Schedules.expectedCents("-12.3449", 1, tally));
    assertEquals(500, Schedules.expectedCents("5.0000", 1, tally));
    assertEquals(2, tally.get(Adjustment.SCHEDULE_AMOUNT_ROUNDED));
  }
}
