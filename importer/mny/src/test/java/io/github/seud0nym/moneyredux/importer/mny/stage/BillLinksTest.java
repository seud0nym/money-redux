package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BillLinksTest {

  /** Monthly head 1 dated at a month end. */
  static final List<BillProfile.Row> BILLS =
      List.of(
          new BillProfile.Row(
              1, 3L, 3L, 1.0, "2026-01-31T00:00:00", 0L, null, -1L, -1L, 1L, 0L, 10L, -1L, -1L));

  static final LocalDate FEB = LocalDate.of(2026, 2, 28);

  @Test
  void paymentIsLinkedWithItsOccurrenceDate() {
    var r =
        BillLinks.transform(
            BILLS, Map.of(100L, 1L), Map.of(100L, 1L), Set.of(1L), Map.of(100L, FEB), Set.of());
    assertEquals(new BillLinks.Link(100, 1L, FEB, 1L), r.byTxn().get(100L));
    assertEquals(1, r.tally().get(Adjustment.BILL_PAYMENT_LINKED));
    assertEquals(0, r.tally().get(Adjustment.BILL_PAYMENT_OFF_DATE));
  }

  @Test
  void monthEndOccurrenceFollowsTheCalendar() {
    var r =
        BillLinks.transform(
            BILLS,
            Map.of(100L, 1L),
            Map.of(100L, 2L),
            Set.of(1L),
            Map.of(100L, LocalDate.of(2026, 3, 31)),
            Set.of());
    assertEquals(LocalDate.of(2026, 3, 31), r.byTxn().get(100L).occurrenceOn());
  }

  @Test
  void paymentPostedOnAnotherDayIsCountedOffDate() {
    var r =
        BillLinks.transform(
            BILLS,
            Map.of(100L, 1L),
            Map.of(100L, 1L),
            Set.of(1L),
            Map.of(100L, LocalDate.of(2026, 3, 2)),
            Set.of());
    assertEquals(FEB, r.byTxn().get(100L).occurrenceOn(), "occurrence stays the scheduled date");
    assertEquals(1, r.tally().get(Adjustment.BILL_PAYMENT_OFF_DATE));
  }

  @Test
  void paymentOfAScheduleThatWasNotStagedKeepsNoScheduleAndIsCounted() {
    var r =
        BillLinks.transform(
            BILLS, Map.of(100L, 9L), Map.of(100L, 4L), Set.of(1L), Map.of(100L, FEB), Set.of());
    assertEquals(new BillLinks.Link(100, null, null, 4L), r.byTxn().get(100L));
    assertEquals(1, r.tally().get(Adjustment.BILL_LINK_SCHEDULE_NOT_STAGED));
    assertEquals(0, r.tally().get(Adjustment.BILL_PAYMENT_LINKED));
  }

  @Test
  void missingIinstGivesNoOccurrenceAndIsCounted() {
    var r =
        BillLinks.transform(
            BILLS, Map.of(100L, 1L), Map.of(), Set.of(1L), Map.of(100L, FEB), Set.of());
    var l = r.byTxn().get(100L);
    assertEquals(1L, l.scheduleId());
    assertNull(l.occurrenceOn());
    assertNull(l.srcIinst());
    assertEquals(1, r.tally().get(Adjustment.BILL_LINK_OCCURRENCE_UNKNOWN));
    assertEquals(0, r.tally().get(Adjustment.BILL_PAYMENT_OFF_DATE), "unknown is not off-date");
  }

  @Test
  void investmentPaymentIsCountedAndNotLinked() {
    var r =
        BillLinks.transform(
            BILLS, Map.of(200L, 1L), Map.of(200L, 1L), Set.of(1L), Map.of(), Set.of(200L));
    assertFalse(r.byTxn().containsKey(200L));
    assertEquals(1, r.tally().get(Adjustment.BILL_LINK_ON_INVESTMENT));
  }

  @Test
  void transactionsNeitherStagedNorInvestmentAreIgnored() {
    var r =
        BillLinks.transform(
            BILLS, Map.of(300L, 1L), Map.of(300L, 1L), Set.of(1L), Map.of(), Set.of());
    assertEquals(Map.of(), r.byTxn());
    assertEquals(0, r.tally().get(Adjustment.BILL_PAYMENT_LINKED));
  }

  @Test
  void stagedTransactionWithoutABillIsNotLinked() {
    var r = BillLinks.transform(BILLS, Map.of(), Map.of(), Set.of(1L), Map.of(100L, FEB), Set.of());
    assertEquals(Map.of(), r.byTxn());
  }

  @Test
  void negativeIinstIsKeptRawWithNoOccurrence() {
    var r =
        BillLinks.transform(
            BILLS, Map.of(100L, 1L), Map.of(100L, -1L), Set.of(1L), Map.of(100L, FEB), Set.of());
    var l = r.byTxn().get(100L);
    assertEquals(-1L, l.srcIinst());
    assertNull(l.occurrenceOn());
    assertEquals(1, r.tally().get(Adjustment.BILL_LINK_OCCURRENCE_UNKNOWN));
  }
}
