package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ScheduleCheckTest {

  static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

  static BillProfile.Row row(
      long hbill, long head, long iinst, String dt, long next, long est, long tmpl) {
    return new BillProfile.Row(
        hbill, 1L, 3L, 1.0, dt + "T00:00:00", next, null, -1L, -1L, head, iinst, tmpl, est, -1L);
  }

  @Test
  void datesAreReadInSeveralForms() {
    assertEquals(LocalDate.of(2027, 1, 13), ScheduleCheck.date("13/1/2027", TODAY));
    assertEquals(
        LocalDate.of(2027, 1, 13), ScheduleCheck.date("13/1", TODAY), "next 13 Jan from today");
    assertEquals(LocalDate.of(2026, 12, 29), ScheduleCheck.date("29/12", TODAY));
    assertEquals(LocalDate.of(2027, 1, 13), ScheduleCheck.date("2027-01-13", TODAY));
    assertEquals(LocalDate.of(2027, 1, 13), ScheduleCheck.date("13/01/27", TODAY));
  }

  @Test
  void segmentRuleUsesTheLatestEditBeforeTheNextInstance() {
    // Monthly bill started 15 Jan 2026; from instance 6 it was moved to the 20th. Next unpaid is
    // instance 11.
    var rows =
        List.of(row(1, 1, 0, "2026-01-15", 11, -1, 100), row(2, 1, 6, "2026-07-20", 11, -1, 101));
    var out =
        ScheduleCheck.evaluate(
            List.of(new ScheduleCheck.Expected(1, LocalDate.of(2026, 12, 20), null)),
            rows,
            Map.of(),
            List.of(),
            List.of());
    var d = out.dates().get(1L);
    assertEquals(
        LocalDate.of(2026, 12, 15), d.get(ScheduleCheck.DateRule.STAGED), "head-based: wrong day");
    assertEquals(LocalDate.of(2026, 12, 20), d.get(ScheduleCheck.DateRule.SEGMENT_FROM_HEAD_NEXT));
  }

  @Test
  void estimatedAmountIsTheAverageOfTheLastPayments() {
    var rows = List.of(row(1, 1, 0, "2026-01-15", 11, 3, 100));
    var payments =
        List.of(
            new ScheduleCheck.Payment(10, 1, LocalDate.of(2026, 8, 15), -10000),
            new ScheduleCheck.Payment(11, 1, LocalDate.of(2026, 9, 15), -11000),
            new ScheduleCheck.Payment(12, 1, LocalDate.of(2026, 10, 15), -11000),
            new ScheduleCheck.Payment(13, 1, LocalDate.of(2026, 11, 15), -11000));
    var out =
        ScheduleCheck.evaluate(
            List.of(new ScheduleCheck.Expected(1, LocalDate.of(2026, 12, 15), 11000L)),
            rows,
            Map.of(),
            payments,
            List.of());
    assertEquals(
        -11000L, out.amounts().get(1L).get(ScheduleCheck.AmountRule.AVERAGE_LAST_PAYMENTS));
    assertEquals(-11000L, out.amounts().get(1L).get(ScheduleCheck.AmountRule.LAST_PAYMENT));
    assertEquals(
        LocalDate.of(2026, 12, 15),
        out.dates().get(1L).get(ScheduleCheck.DateRule.LAST_PAYMENT_PLUS_ONE));
  }

  @Test
  void estimatedAmountOnlyWhenTheTemplateHoldsNone() {
    var ps =
        List.of(
            new ScheduleCheck.Payment(10, 1, LocalDate.of(2026, 9, 1), -10000),
            new ScheduleCheck.Payment(11, 1, LocalDate.of(2026, 10, 1), -12000),
            new ScheduleCheck.Payment(12, 1, LocalDate.of(2026, 11, 1), -11000));
    assertEquals(-11500L, Schedules.estimatedAmount(0, 2, ps), "average of the last two");
    assertEquals(null, Schedules.estimatedAmount(-9900, 2, ps), "template amount wins");
    assertEquals(null, Schedules.estimatedAmount(0, -1, ps), "not an estimated bill");
    assertEquals(null, Schedules.estimatedAmount(0, 3, List.of()), "no payments");
  }

  @Test
  void rawAmountMatchesInCurrencyUnits() {
    assertTrue(ScheduleCheck.amountMatches(110.0, -11000));
    assertTrue(ScheduleCheck.amountMatches("110.0000", 11000));
    assertTrue(ScheduleCheck.amountMatches(110L, 11000));
    assertFalse(ScheduleCheck.amountMatches(11000L, 11000));
    assertFalse(ScheduleCheck.amountMatches("CANARY-not-a-number", 11000));
    assertFalse(ScheduleCheck.amountMatches(null, 11000));
  }

  @Test
  void cardPaymentAmountFromPlannerSpending() {
    var spend = java.util.Map.of(20L, 11000L);
    assertEquals(-11000L, Schedules.cardAmount(spend, 10L, 20L), "paying the card from the bank");
    assertEquals(11000L, Schedules.cardAmount(spend, 20L, 10L), "template on the card side");
    assertEquals(
        null, Schedules.cardAmount(spend, 10L, 30L), "no planner spending on either account");
    assertEquals(null, Schedules.cardAmount(spend, null, null));
  }
}
