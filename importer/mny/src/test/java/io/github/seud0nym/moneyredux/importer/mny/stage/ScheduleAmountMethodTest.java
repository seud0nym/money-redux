package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ScheduleAmountMethodTest {

  static final LocalDate TODAY = LocalDate.of(2026, 1, 1);

  /** Monthly bill row (frq 3, every 1.0), template 10. */
  static BillProfile.Row row(long hbill, long iinst, String date, long est, long skipped) {
    return new BillProfile.Row(
        hbill,
        3L,
        3L,
        1.0,
        date + "T00:00:00",
        0L,
        null,
        -1L,
        -1L,
        1L,
        iinst,
        10L,
        est,
        -1L,
        skipped);
  }

  static BillProfile.Row head(long est) {
    return row(1, 0, "2026-01-15", est, -1L);
  }

  static Transactions.Row template(String amt, long acct) {
    return new Transactions.Row(
        10, acct, "2026-01-15T00:00:00", amt, null, -1L, null, 1L << 21, 0L, -1L);
  }

  static Schedules.Result run(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.XferLink> xfers,
      Map<Long, Long> cardSpending,
      Set<Long> cardPaymentTrn) {
    return Schedules.transform(
        bills,
        trn,
        List.of(),
        xfers,
        Set.of(7L, 8L),
        Set.of(),
        Set.of(),
        Set.of(),
        List.of(),
        cardSpending,
        Map.of(),
        (acct, on) -> 0L,
        cardPaymentTrn,
        TODAY);
  }

  static Schedules.Schedule one(Schedules.Result r) {
    assertEquals(1, r.schedules().size());
    return r.schedules().get(0);
  }

  /** A bill row with the given {@code cDaysAutoEnter}. */
  static BillProfile.Row autoRow(long hbill, long iinst, String date, Long days) {
    return new BillProfile.Row(
        hbill, 3L, 3L, 1.0, date + "T00:00:00", 0L, null, -1L, -1L, 1L, iinst, 10L, -1L, days, -1L);
  }

  static Schedules.Schedule auto(BillProfile.Row... rows) {
    return one(run(List.of(rows), List.of(template("-12.00", 7L)), List.of(), Map.of(), Set.of()));
  }

  @Test
  void theDaysToEnterEarlyComeFromTheLatestRow() {
    for (Long days : new Long[] {null, -1L, -2L}) {
      Schedules.Schedule s = auto(autoRow(1, 0, "2026-01-31", days));
      assertEquals(false, s.autoEnter(), "days " + days);
      assertEquals(0, s.autoEnterDays(), "days " + days);
    }
    for (long days : new long[] {0, 3}) {
      Schedules.Schedule s = auto(autoRow(1, 0, "2026-01-31", days));
      assertEquals(true, s.autoEnter(), "days " + days);
      assertEquals((int) days, s.autoEnterDays());
    }
    BillProfile.Row first = autoRow(1, 0, "2026-01-31", 3L);
    Schedules.Schedule off = auto(first, autoRow(2, 1, "2026-02-28", -1L));
    assertEquals(false, off.autoEnter());
    assertEquals(0, off.autoEnterDays());
    assertEquals(5, auto(first, autoRow(2, 1, "2026-02-28", 5L)).autoEnterDays());
  }

  @Test
  void plainScheduleIsFixed() {
    var s =
        one(
            run(
                List.of(head(-1L)),
                List.of(template("-12.00", 7L)),
                List.of(),
                Map.of(),
                Set.of()));
    assertEquals("fixed", s.amountMethod());
    assertNull(s.estimateCount());
    assertEquals(-1L, s.srcEstInst());
    assertEquals(0L, s.srcCcPmt());
  }

  @Test
  void estimatedScheduleIsAverageWithItsCount() {
    var s =
        one(run(List.of(head(3L)), List.of(template("-12.00", 7L)), List.of(), Map.of(), Set.of()));
    assertEquals("average", s.amountMethod());
    assertEquals(3, s.estimateCount());
    assertEquals(3L, s.srcEstInst());
  }

  @Test
  void cardPaymentTemplateWithAnAmountIsFixedAndRemembersTheFlag() {
    var s =
        one(
            run(
                List.of(head(-1L)),
                List.of(template("-12.00", 7L)),
                List.of(),
                Map.of(),
                Set.of(10L)));
    assertEquals("fixed", s.amountMethod());
    assertNull(s.estimateCount());
    assertEquals(1L, s.srcCcPmt());
  }

  @Test
  void cardPaymentTemplateOfZeroWithoutAPlannerIsCardSpending() {
    var s =
        one(
            run(
                List.of(head(-1L)),
                List.of(template("0.00", 7L)),
                List.of(),
                Map.of(),
                Set.of(10L)));
    assertEquals("card_spending", s.amountMethod());
    assertEquals(1L, s.srcCcPmt());
  }

  @Test
  void zeroTemplateWithoutTheCardPaymentFlagIsFixed() {
    var s =
        one(run(List.of(head(-1L)), List.of(template("0.00", 7L)), List.of(), Map.of(), Set.of()));
    assertEquals("fixed", s.amountMethod());
  }

  @Test
  void transferTemplateOfZeroTakingPlannerSpendingIsCardSpending() {
    var partner =
        new Transactions.Row(11, 8L, "2026-01-15T00:00:00", "0.00", null, -1L, null, 0L, 0L, -1L);
    var r =
        run(
            List.of(head(-1L)),
            List.of(template("0.00", 7L), partner),
            List.of(new Transactions.XferLink(10, 11)),
            Map.of(8L, 5000L),
            Set.of());
    assertEquals(1, r.tally().get(Adjustment.SCHEDULE_AMOUNT_CARD_SPENDING));
    var s = one(r);
    assertEquals("card_spending", s.amountMethod());
    assertEquals(0L, s.srcCcPmt());
  }

  @Test
  void editOnTheSeriesRuleIsCountedSeparatelyFromAMovedOccurrence() {
    var rows =
        List.of(
            head(-1L),
            row(2, 3, "2026-04-15", -1L, -1L), // on rule: head + 3 months
            row(3, 6, "2026-07-20", -1L, -1L)); // rule from iinst 3 gives 15 Jul
    var r = run(rows, List.of(template("-12.00", 7L)), List.of(), Map.of(), Set.of());
    assertEquals(1, r.tally().get(Adjustment.SCHEDULE_EDIT_ON_RULE));
    assertEquals(1, r.tally().get(Adjustment.SCHEDULE_EDIT_MOVED));
    assertEquals(0, r.tally().get(Adjustment.SCHEDULE_SKIP_RECORDED));
  }

  @Test
  void skipIsCountedOncePerSchedule() {
    var rows = List.of(row(1, 0, "2026-01-15", -1L, 2L), row(2, 3, "2026-04-15", -1L, 2L));
    var r = run(rows, List.of(template("-12.00", 7L)), List.of(), Map.of(), Set.of());
    assertEquals(1, r.tally().get(Adjustment.SCHEDULE_SKIP_RECORDED));
  }

  @Test
  void occurrenceOnAdvancesFromTheHeadAndClampsAtMonthEnd() {
    var rows = List.of(row(1, 0, "2026-01-31", -1L, -1L));
    assertEquals(LocalDate.of(2026, 1, 31), Schedules.occurrenceOn(rows, 0));
    assertEquals(LocalDate.of(2026, 2, 28), Schedules.occurrenceOn(rows, 1));
    assertEquals(LocalDate.of(2026, 3, 31), Schedules.occurrenceOn(rows, 2));
  }

  @Test
  void occurrenceOnRestartsFromTheLatestEarlierRow() {
    var rows = List.of(row(1, 0, "2026-01-31", -1L, -1L), row(2, 3, "2026-05-10", -1L, -1L));
    assertEquals(LocalDate.of(2026, 6, 10), Schedules.occurrenceOn(rows, 4));
    assertEquals(LocalDate.of(2026, 3, 31), Schedules.occurrenceOn(rows, 2), "before the edit");
  }

  @Test
  void occurrenceOnIsNullWhenItCannotBeWorkedOut() {
    var rows = List.of(row(1, 0, "2026-01-31", -1L, -1L));
    assertNull(Schedules.occurrenceOn(rows, -1));
    assertNull(
        Schedules.occurrenceOn(List.of(row(2, 3, "2026-05-10", -1L, -1L)), 1),
        "no row at or before");
    var twiceWeekly =
        new BillProfile.Row(
            1, 3L, 2L, 2.0, "2026-01-31T00:00:00", 0L, null, -1L, -1L, 1L, 0L, 10L, -1L, -1L, -1L);
    assertNull(Schedules.occurrenceOn(List.of(twiceWeekly), 1), "unsupported frequency");
  }

  @Test
  void fileWithoutTheCardPaymentColumnHasNoRawFlag() {
    var s =
        one(run(List.of(head(-1L)), List.of(template("-12.00", 7L)), List.of(), Map.of(), null));
    assertEquals("fixed", s.amountMethod());
    assertNull(s.srcCcPmt());
  }

  @Test
  void latestRowThatIsNoLongerEstimatedIsFixed() {
    var s =
        one(
            run(
                List.of(head(3L), row(2, 1, "2026-02-15", -1L, -1L)),
                List.of(template("-12.00", 7L)),
                List.of(),
                Map.of(),
                Set.of()));
    assertEquals("fixed", s.amountMethod());
    assertNull(s.estimateCount());
    assertEquals(-1L, s.srcEstInst());
  }

  @Test
  void occurrenceTooFarFromItsSegmentIsUnknown() {
    var rows = List.of(head(-1L));
    assertNull(Schedules.occurrenceOn(rows, Schedules.MAX_ADVANCE + 1));
    assertNull(Schedules.occurrenceOn(rows, Long.MAX_VALUE));
  }

  @Test
  void zeroTemplateAveragedFromPaymentsIsAverageEvenWhenTheLatestRowIsNot() {
    var r =
        Schedules.transform(
            List.of(head(3L), row(2, 1, "2026-02-15", -1L, -1L)),
            List.of(template("0.00", 7L)),
            List.of(),
            List.of(),
            Set.of(7L, 8L),
            Set.of(),
            Set.of(),
            Set.of(),
            List.of(
                new ScheduleCheck.Payment(20, 1, LocalDate.of(2025, 11, 15), -1000),
                new ScheduleCheck.Payment(21, 1, LocalDate.of(2025, 12, 15), -2000)),
            Map.of(),
            Map.of(),
            (acct, on) -> 0L,
            Set.of(),
            TODAY);
    var s = one(r);
    assertEquals(-1500, s.amountCents(), "the amount is the average");
    assertEquals("average", s.amountMethod(), "so the method says so");
    assertEquals(3, s.estimateCount());
  }

  @Test
  void occurrenceAfterYear9999IsUnknown() {
    var yearly =
        List.of(
            new BillProfile.Row(
                1, 3L, 5L, 1.0, "2026-01-15T00:00:00", 0L, null, -1L, -1L, 1L, 0L, 10L, -1L, -1L));
    assertEquals(LocalDate.of(9999, 1, 15), Schedules.occurrenceOn(yearly, 9999 - 2026));
    assertNull(Schedules.occurrenceOn(yearly, 10000 - 2026));
  }
}
