package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Bill payments to their schedule. Pure.
 *
 * <p>An entered bill payment is an ordinary TRN row whose {@code hbillHead} names the schedule and
 * whose {@code iinst} is the occurrence it paid (0 the first). Money keeps the number, not the
 * date; the date is the one the schedule's rule gives it ({@link Schedules#occurrenceOn}). Seen on
 * the synthetic sample (2026-12-09): every payment's occurrence date is its posted date.
 */
public final class BillLinks {

  /** A staged transaction's link: schedule (null when not staged), occurrence date, raw iinst. */
  public record Link(long txnId, Long scheduleId, LocalDate occurrenceOn, Long srcIinst) {}

  public record Result(Map<Long, Link> byTxn, Tally tally) {}

  private BillLinks() {}

  /**
   * @param billOfTxn htrn to TRN.hbillHead, for rows that have one
   * @param instOfTxn htrn to TRN.iinst (may lack keys)
   * @param scheduleIds staged schedule ids
   * @param txnDates staged transaction id to its posted date
   * @param investmentIds staged investment transaction ids
   */
  public static Result transform(
      List<BillProfile.Row> bills,
      Map<Long, Long> billOfTxn,
      Map<Long, Long> instOfTxn,
      Set<Long> scheduleIds,
      Map<Long, LocalDate> txnDates,
      Set<Long> investmentIds) {
    Map<Long, List<BillProfile.Row>> rowsByHead = new HashMap<>();
    for (BillProfile.Row b : bills) {
      if (b.hbillHead() != null) {
        rowsByHead.computeIfAbsent(b.hbillHead(), k -> new ArrayList<>()).add(b);
      }
    }
    Tally tally = new Tally();
    Map<Long, Link> out = new TreeMap<>();
    for (Map.Entry<Long, Long> e : billOfTxn.entrySet()) {
      long txn = e.getKey();
      long head = e.getValue();
      Long inst = instOfTxn.get(txn);
      LocalDate posted = txnDates.get(txn);
      if (posted == null) {
        if (investmentIds.contains(txn)) {
          tally.add(Adjustment.BILL_LINK_ON_INVESTMENT);
        }
        continue;
      }
      if (!scheduleIds.contains(head)) {
        out.put(txn, new Link(txn, null, null, inst));
        tally.add(Adjustment.BILL_LINK_SCHEDULE_NOT_STAGED);
        continue;
      }
      LocalDate on =
          inst == null
              ? null
              : Schedules.occurrenceOn(rowsByHead.getOrDefault(head, List.of()), inst);
      out.put(txn, new Link(txn, head, on, inst));
      tally.add(Adjustment.BILL_PAYMENT_LINKED);
      if (on == null) {
        tally.add(Adjustment.BILL_LINK_OCCURRENCE_UNKNOWN);
      } else if (!on.equals(posted)) {
        tally.add(Adjustment.BILL_PAYMENT_OFF_DATE);
      }
    }
    return new Result(out, tally);
  }
}
