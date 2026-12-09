package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Structure of Money's scheduled bills (BILL), as counts only, to design the schedule mapping
 * (roadmap step 5b) before writing it. Pure. Each count is a (pseudo-)column name, a code and a
 * number of rows.
 */
public final class BillProfile {

  public record Row(
      long hbill,
      Long st,
      Long frq,
      Double cFrqInst,
      String dt,
      Long iinstNextUnpaid,
      String dtMax,
      Long cInstMax,
      Long itrnLink,
      Long hbillHead,
      Long iinst,
      Long lHtrn,
      Long cEstInst,
      Long cDaysAutoEnter,
      Long iinstLastSkipped) {
    /** A row from a file without BILL.iinstLastSkipped. */
    public Row(
        long hbill,
        Long st,
        Long frq,
        Double cFrqInst,
        String dt,
        Long iinstNextUnpaid,
        String dtMax,
        Long cInstMax,
        Long itrnLink,
        Long hbillHead,
        Long iinst,
        Long lHtrn,
        Long cEstInst,
        Long cDaysAutoEnter) {
      this(
          hbill,
          st,
          frq,
          cFrqInst,
          dt,
          iinstNextUnpaid,
          dtMax,
          cInstMax,
          itrnLink,
          hbillHead,
          iinst,
          lHtrn,
          cEstInst,
          cDaysAutoEnter,
          null);
    }
  }

  private BillProfile() {}

  /**
   * @param stagedTxnIds htrn of staged transactions
   * @param excludedTrnIds htrn of TRN rows skipped as excluded
   * @param allTrnIds every htrn in TRN
   * @return column name to (code to row count)
   */
  public static Map<String, Map<Long, Integer>> profile(
      List<Row> rows,
      Set<Long> stagedTxnIds,
      Set<Long> excludedTrnIds,
      Set<Long> allTrnIds,
      LocalDate today) {
    return profile(rows, stagedTxnIds, excludedTrnIds, allTrnIds, Map.of(), today);
  }

  /**
   * As above; {@code trnDates} (htrn to TRN.dt) adds the template transaction's date to the
   * profile.
   */
  public static Map<String, Map<Long, Integer>> profile(
      List<Row> rows,
      Set<Long> stagedTxnIds,
      Set<Long> excludedTrnIds,
      Set<Long> allTrnIds,
      Map<Long, String> trnDates,
      LocalDate today) {
    Map<Long, Integer> futureTemplates = new HashMap<>();
    for (Row r : rows) {
      if (r.lHtrn() != null && when(trnDates.get(r.lHtrn()), today) == 2) {
        futureTemplates.merge(r.hbillHead() == null ? -1 : r.hbillHead(), 1, Integer::sum);
      }
    }
    Map<String, Map<Long, Integer>> out = new TreeMap<>();
    Map<Long, Integer> perHead = new HashMap<>();
    Map<Long, Row> headRow = new HashMap<>();
    Map<Long, Row> latest = new HashMap<>();
    for (Row r : rows) {
      long head = r.hbillHead() == null ? -1 : r.hbillHead();
      perHead.merge(head, 1, Integer::sum);
      if (r.hbillHead() != null && r.hbill() == r.hbillHead()) {
        headRow.put(head, r);
      }
      Row prev = latest.get(head);
      if (prev == null || nz(r.iinst()) > nz(prev.iinst())) {
        latest.put(head, r);
      }
      count(out, "all.st", nz(r.st()));
      count(out, "all.frq", nz(r.frq()));
      count(out, "all.cFrqInst_x1000", r.cFrqInst() == null ? -1 : Math.round(r.cFrqInst() * 1000));
      count(out, "all.is_head", r.hbillHead() != null && r.hbill() == r.hbillHead() ? 1 : 0);
      count(out, "all.iinst_zero", nz(r.iinst()) == 0 ? 1 : 0);
      count(out, "all.itrnLink", nz(r.itrnLink()));
      count(out, "all.cEstInst", nz(r.cEstInst()));
      count(out, "all.cDaysAutoEnter", nz(r.cDaysAutoEnter()));
      count(out, "all.cInstMax_set", nz(r.cInstMax()) == -1 ? 0 : 1);
      count(out, "all.dtMax_usable", MoneyValues.usableDate(r.dtMax()) == null ? 0 : 1);
      count(out, "all.dt_vs_today", when(r.dt(), today));
      Long t = r.lHtrn();
      count(
          out,
          "all.template",
          t == null || t == -1
              ? 0
              : stagedTxnIds.contains(t)
                  ? 1
                  : excludedTrnIds.contains(t) ? 2 : allTrnIds.contains(t) ? 3 : 4);
    }
    for (Map.Entry<Long, Integer> e : perHead.entrySet()) {
      int n = e.getValue();
      count(out, "head.rows", n == 1 ? 1 : n <= 5 ? 5 : n <= 20 ? 20 : n <= 100 ? 100 : 101);
      count(out, "head.has_head_row", headRow.containsKey(e.getKey()) ? 1 : 0);
    }
    // Recurring schedules (latest row, not one-off): frequency x modifier x status x ended x
    // next-due-after-today.
    for (Row r : latest.values()) {
      if (nz(r.frq()) == 0) {
        continue;
      }
      boolean ended =
          (nz(r.cInstMax()) != -1 && nz(r.iinstNextUnpaid()) >= nz(r.cInstMax()))
              || (MoneyValues.usableDate(r.dtMax()) != null
                  && MoneyValues.usableDate(r.dtMax()).isBefore(today));
      LocalDate dt = MoneyValues.usableDate(r.dt());
      ScheduleRules.Frequency f = ScheduleRules.frequency(r.frq(), r.cFrqInst());
      long next = 0; // 0 unknown, 1 on or before today, 2 after today
      if (dt != null && f != null) {
        LocalDate due =
            ScheduleRules.advance(dt, f, (int) (nz(r.iinstNextUnpaid()) - nz(r.iinst())));
        next = due.isAfter(today) ? 2 : 1;
      }
      long c = r.cFrqInst() == null ? -1 : Math.round(r.cFrqInst() * 1000);
      long combo =
          nz(r.frq()) * 100_000_000L
              + c * 10_000L
              + (nz(r.st()) + 1) * 100L
              + (ended ? 10 : 0)
              + next;
      count(out, "combo.frq_cx1000_st1_ended_next", combo);
      // Template date of the latest row (0 none, 1 on or before today, 2 after) and future
      // templates per head.
      long tmpl = r.lHtrn() == null ? 0 : when(trnDates.get(r.lHtrn()), today);
      long fut =
          Math.min(9, futureTemplates.getOrDefault(r.hbillHead() == null ? -1 : r.hbillHead(), 0));
      count(
          out,
          "combo2.frq_cx1000_st1_tmpl_futuretmpls",
          nz(r.frq()) * 100_000_000L + c * 10_000L + (nz(r.st()) + 1) * 100L + tmpl * 10 + fut);
    }
    // Next-due candidates for recurring schedules whose latest row has status 1 and has not ended.
    // Five formulas:
    // 1 latest.dt + (latest.next - latest.iinst), 2 head.dt + head.next, 3 latest.dt + latest.next,
    // 4 the latest row's own dt, 5 the most recent dt of any row of the schedule. Bucket: 1 after
    // today,
    // 2 up to 31 days before, 3 up to a year before, 4 older, 0 unknown.
    Map<Long, LocalDate> maxDt = new HashMap<>();
    for (Row r : rows) {
      LocalDate d = MoneyValues.usableDate(r.dt());
      long head = r.hbillHead() == null ? -1 : r.hbillHead();
      if (d != null && (maxDt.get(head) == null || d.isAfter(maxDt.get(head)))) {
        maxDt.put(head, d);
      }
    }
    for (Map.Entry<Long, Row> e : latest.entrySet()) {
      Row r = e.getValue();
      Row h = headRow.get(e.getKey());
      if (nz(r.frq()) == 0 || nz(r.st()) != 1 || ended(r, today)) {
        continue;
      }
      ScheduleRules.Frequency f = ScheduleRules.frequency(r.frq(), r.cFrqInst());
      long c = r.cFrqInst() == null ? -1 : Math.round(r.cFrqInst() * 1000);
      LocalDate[] cand = new LocalDate[6];
      if (f != null) {
        cand[1] = adv(r.dt(), f, nz(r.iinstNextUnpaid()) - nz(r.iinst()));
        cand[2] = h == null ? null : adv(h.dt(), f, nz(h.iinstNextUnpaid()));
        cand[3] = adv(r.dt(), f, nz(r.iinstNextUnpaid()));
      }
      cand[4] = MoneyValues.usableDate(r.dt());
      cand[5] = maxDt.get(e.getKey());
      for (int i = 1; i <= 5; i++) {
        count(
            out,
            "next.frq_cx1000_formula_bucket",
            nz(r.frq()) * 100_000_000L + c * 10_000L + i * 10L + bucket(cand[i], today));
      }
    }
    for (Row r : latest.values()) {
      count(out, "latest.st", nz(r.st()));
      count(out, "latest.frq", nz(r.frq()));
      count(
          out,
          "latest.cFrqInst_x1000",
          r.cFrqInst() == null ? -1 : Math.round(r.cFrqInst() * 1000));
      count(out, "latest.dt_vs_today", when(r.dt(), today));
      count(out, "latest.st_x10_plus_future", nz(r.st()) * 10 + (when(r.dt(), today) == 2 ? 1 : 0));
      count(
          out,
          "latest.next_unpaid_minus_iinst",
          Math.max(-5, Math.min(5, nz(r.iinstNextUnpaid()) - nz(r.iinst()))));
    }
    return out;
  }

  private static boolean ended(Row r, LocalDate today) {
    LocalDate max = MoneyValues.usableDate(r.dtMax());
    return (nz(r.cInstMax()) != -1 && nz(r.iinstNextUnpaid()) >= nz(r.cInstMax()))
        || (max != null && max.isBefore(today));
  }

  private static LocalDate adv(String dt, ScheduleRules.Frequency f, long n) {
    LocalDate d = MoneyValues.usableDate(dt);
    return d == null || n < 0 || n > 10_000 ? null : ScheduleRules.advance(d, f, (int) n);
  }

  private static long bucket(LocalDate d, LocalDate today) {
    if (d == null) {
      return 0;
    }
    if (d.isAfter(today)) {
      return 1;
    }
    if (!d.isBefore(today.minusDays(31))) {
      return 2;
    }
    return d.isBefore(today.minusYears(1)) ? 4 : 3;
  }

  /** 0 no usable date, 1 on or before today, 2 after today. */
  private static long when(String dt, LocalDate today) {
    LocalDate d = MoneyValues.usableDate(dt);
    return d == null ? 0 : d.isAfter(today) ? 2 : 1;
  }

  private static long nz(Long v) {
    return v == null ? -1 : v;
  }

  private static void count(Map<String, Map<Long, Integer>> out, String col, long code) {
    out.computeIfAbsent(col, k -> new TreeMap<>()).merge(code, 1, Integer::sum);
  }
}
