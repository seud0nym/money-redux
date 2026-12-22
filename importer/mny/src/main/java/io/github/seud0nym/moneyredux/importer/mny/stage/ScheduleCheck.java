package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Finds how Money computes a schedule's next due date and amount, from values the user reads off
 * Money's bill list into {@code private/money-schedules.csv} ({@code <schedule id>,<next
 * date>[,<amount>]}; dates as {@code 13/1/2027}, {@code 13/1} (next such date from today) or {@code
 * 2027-01-13}). For each listed schedule it evaluates several candidate rules; only which
 * candidates match is logged. Pure apart from reading the file.
 */
public final class ScheduleCheck {

  static final String FILE_NAME = "money-schedules.csv";

  /** Candidate rules for the next due date. */
  public enum DateRule {
    /** What staging produced (the staged schedule's next due date). */
    STAGED,
    /**
     * Segments: the row with the greatest iinst not above the head's next unpaid instance, advanced
     * from there.
     */
    SEGMENT_FROM_HEAD_NEXT,
    /** Latest row's dt advanced by (head iinstNextUnpaid - latest iinst). */
    LATEST_FROM_HEAD_NEXT,
    /** Latest row's dt advanced by its own (iinstNextUnpaid - iinst). */
    LATEST_FROM_OWN_NEXT,
    /** Latest row's dt, unadvanced. */
    LATEST_DT,
    /** A row whose iinst equals the head's next unpaid instance: its dt. */
    ROW_AT_NEXT_INSTANCE,
    /** Date of the most recent payment of this bill (TRN.hbillHead), advanced one period. */
    LAST_PAYMENT_PLUS_ONE,
    /** Template transaction date of the latest row. */
    LATEST_TEMPLATE_DT
  }

  /** Candidate rules for the amount. */
  public enum AmountRule {
    /** What staging produced (the staged schedule's amount). */
    STAGED,
    /** The head row's template amount. */
    HEAD_TEMPLATE,
    /** Average of the last cEstInst payments of this bill (half-even to cents). */
    AVERAGE_LAST_PAYMENTS,
    /** The most recent payment of this bill. */
    LAST_PAYMENT,
    /** Sum of the latest template's split children. */
    TEMPLATE_SPLIT_SUM,
    /** The latest template's transfer partner amount. */
    TEMPLATE_XFER_PARTNER,
    /** Template of the highest-iinst row whose template amount is not 0.00. */
    LATEST_NONZERO_ROW_TEMPLATE,
    /** Template of the segment row (greatest iinst not above the head's next unpaid instance). */
    SEGMENT_ROW_TEMPLATE,
    /** Template of the row just before the latest (by iinst). */
    PREVIOUS_ROW_TEMPLATE
  }

  /** A payment of a bill: a staged transaction whose TRN.hbillHead names the bill. */
  public record Payment(long htrn, long head, LocalDate date, long cents) {}

  public record Expected(long id, LocalDate date, Long cents) {}

  public record Outcome(
      Map<Long, Map<DateRule, LocalDate>> dates,
      Map<Long, Map<AmountRule, Long>> amounts,
      List<Expected> expected,
      List<Integer> badLines,
      Map<Long, EstimateInputs> estimates) {}

  /**
   * What the estimated-amount rule sees for one schedule: cEstInst of the latest and head rows (-1
   * when null), the number of linked payments, and whether the latest and head templates hold 0.00
   * (null when missing).
   */
  public record EstimateInputs(
      long latestEst,
      long headEst,
      int payments,
      Boolean latestTemplateZero,
      Boolean headTemplateZero,
      int rows,
      int templateChildren,
      boolean templateXfer,
      boolean latestAboveNext,
      Long ownAccount,
      Long partnerAccount) {}

  /** Which account of a schedule's template a raw column value belongs to. */
  public enum Side {
    OWN,
    PARTNER
  }

  /**
   * Whether a raw value (a number, or a decimal string) equals {@code cents} in magnitude, read as
   * currency units.
   */
  static boolean amountMatches(Object v, long cents) {
    BigDecimal d;
    try {
      if (v instanceof Number n) {
        d = new BigDecimal(n.toString());
      } else if (v instanceof String s && !s.isBlank()) {
        d = new BigDecimal(s.strip());
      } else {
        return false;
      }
    } catch (NumberFormatException e) {
      return false;
    }
    BigDecimal want = BigDecimal.valueOf(Math.abs(cents));
    return d.abs().movePointRight(2).compareTo(want) == 0;
  }

  private ScheduleCheck() {}

  /** Why a Scheduled Bills report line was not matched to a staged schedule. */
  public enum Miss {
    /** No staged schedule is next due on that date. */
    DATE,
    /** Some are due that day, but none has that frequency. */
    FREQUENCY,
    /** Date and frequency fit, but not the payee. */
    PAYEE,
    /** Date, frequency and payee fit, but not the amount. */
    AMOUNT,
    /** More than one staged schedule fits on all four; never guessed. */
    AMBIGUOUS
  }

  /** A staged schedule as the report is matched against: payee by name, amount in cents. */
  public record Staged(
      long id,
      LocalDate nextDueOn,
      String frequency,
      int intervalCount,
      String payee,
      long amountCents) {}

  /** A report line that fits several schedules on every compared column. */
  private record Tied(int line, LocalDate date, long cents) {}

  /**
   * What reading a Scheduled Bills report found: how many bill lines it held and which did not
   * match (by line number). {@code report} is false for the simple layout.
   */
  public static final class ReportMatch {
    boolean report;
    int bills;
    int paired;
    final Map<Integer, Miss> misses = new java.util.TreeMap<>();

    public boolean report() {
      return report;
    }

    public int bills() {
      return bills;
    }

    /** Matched lines that were identical bills, paired one to one with identical schedules. */
    public int paired() {
      return paired;
    }

    public Map<Integer, Miss> misses() {
      return misses;
    }

    public int matched() {
      return bills - misses.size();
    }
  }

  /** Money's frequency wording as a staging frequency, or null if not recognised. */
  static ScheduleRules.Frequency reportFrequency(String text) {
    String t = text.strip().toLowerCase(java.util.Locale.ROOT);
    switch (t) {
      case "once", "one time":
        return new ScheduleRules.Frequency("once", 1);
      case "daily":
        return new ScheduleRules.Frequency("daily", 1);
      case "weekly":
        return new ScheduleRules.Frequency("weekly", 1);
      case "monthly":
        return new ScheduleRules.Frequency("monthly", 1);
      case "twice a month":
        return new ScheduleRules.Frequency("semi_monthly", 1);
      case "twice a year":
        return new ScheduleRules.Frequency("monthly", 6);
      case "quarterly":
        return new ScheduleRules.Frequency("monthly", 3);
      case "yearly", "annually":
        return new ScheduleRules.Frequency("yearly", 1);
      default:
        break;
    }
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("every (\\S+) (day|week|month|year)s?").matcher(t);
    if (!m.matches()) {
      return null;
    }
    int n =
        switch (m.group(1)) {
          case "other" -> 2;
          case "two" -> 2;
          case "three" -> 3;
          case "four" -> 4;
          case "five" -> 5;
          case "six" -> 6;
          case "seven" -> 7;
          case "eight" -> 8;
          case "nine" -> 9;
          case "ten" -> 10;
          case "eleven" -> 11;
          case "twelve" -> 12;
          default -> m.group(1).matches("\\d{1,3}") ? Integer.parseInt(m.group(1)) : -1;
        };
    if (n < 1) {
      return null;
    }
    return new ScheduleRules.Frequency(
        switch (m.group(2)) {
          case "day" -> "daily";
          case "week" -> "weekly";
          case "month" -> "monthly";
          default -> "yearly";
        },
        n);
  }

  /** Reads the schedules input in the simple layout only (no staged schedules to match). */
  public static List<Expected> read(
      Path privateDir,
      LocalDate today,
      List<Integer> bad,
      io.github.seud0nym.moneyredux.common.log.Log log) {
    return read(privateDir, today, bad, log, List.of(), new ReportMatch());
  }

  /**
   * Reads the schedules input. Two layouts are accepted: one simple line per schedule ({@code
   * <schedule id>,<next date>[,<amount>]}), or Money's <i>Scheduled Bills</i> report (Date,
   * Frequency, Payee, Account, Category, Amount), in which each bill is matched to a staged
   * schedule by next date, frequency, payee and amount. Report lines that match none (or more than
   * one) are recorded in {@code match} by line number and reason. Returns null if there is no input
   * file, or {@code privateDir} is null.
   */
  public static List<Expected> read(
      Path privateDir,
      LocalDate today,
      List<Integer> bad,
      io.github.seud0nym.moneyredux.common.log.Log log,
      List<Staged> staged,
      ReportMatch match) {
    Path file = privateDir == null ? null : privateDir.resolve(FILE_NAME);
    List<Expected> out = new ArrayList<>();
    if (file == null || !Files.isRegularFile(file)) {
      return null;
    }
    List<String> lines = CheckInput.readLines(file, CheckInput.Which.SCHEDULES, log);
    Map<List<Long>, List<Tied>> tied = new java.util.LinkedHashMap<>();
    int header = -1;
    int dateCol = -1;
    int frqCol = -1;
    int payeeCol = -1;
    int amountCol = -1;
    for (int i = 0; i < lines.size() && header < 0; i++) {
      List<String> f = BalanceCheck.csvFields(lines.get(i).strip());
      if (f == null) {
        continue;
      }
      List<String> labels =
          f.stream().map(x -> x.strip().toLowerCase(java.util.Locale.ROOT)).toList();
      if (labels.contains("date")
          && labels.contains("frequency")
          && labels.contains("payee")
          && labels.contains("amount")) {
        header = i;
        dateCol = labels.indexOf("date");
        frqCol = labels.indexOf("frequency");
        payeeCol = labels.indexOf("payee");
        amountCol = labels.indexOf("amount");
      }
    }
    if (header >= 0) {
      match.report = true;
      int width = Math.max(Math.max(dateCol, frqCol), Math.max(payeeCol, amountCol)) + 1;
      for (int i = header + 1; i < lines.size(); i++) {
        String line = lines.get(i).strip();
        if (line.isEmpty()) {
          continue;
        }
        List<String> f = BalanceCheck.csvFields(line);
        if (f == null || f.size() < width) {
          bad.add(i + 1);
          continue;
        }
        LocalDate d;
        long cents;
        try {
          d = date(f.get(dateCol).strip(), today);
          cents =
              new BigDecimal(f.get(amountCol).strip().replace("$", "").replace(",", ""))
                  .movePointRight(2)
                  .setScale(0, RoundingMode.HALF_EVEN)
                  .longValueExact();
        } catch (RuntimeException e) {
          bad.add(i + 1);
          continue;
        }
        match.bills++;
        ScheduleRules.Frequency frq = reportFrequency(f.get(frqCol));
        String payee = f.get(payeeCol).strip();
        List<Staged> hits = new ArrayList<>(staged);
        Miss miss = null;
        hits.removeIf(s -> !d.equals(s.nextDueOn()));
        if (hits.isEmpty()) {
          miss = Miss.DATE;
        } else {
          hits.removeIf(
              s ->
                  frq == null
                      || !frq.frequency().equals(s.frequency())
                      || frq.intervalCount() != s.intervalCount());
          if (hits.isEmpty()) {
            miss = Miss.FREQUENCY;
          } else {
            // A schedule with no payee matches a bill whose Payee is blank.
            hits.removeIf(
                s -> !(s.payee() == null ? "" : s.payee().strip()).equalsIgnoreCase(payee));
            if (hits.isEmpty()) {
              miss = Miss.PAYEE;
            } else {
              hits.removeIf(s -> s.amountCents() != cents);
              if (hits.isEmpty()) {
                miss = Miss.AMOUNT;
              } else if (hits.size() > 1) {
                miss = Miss.AMBIGUOUS;
              }
            }
          }
        }
        if (miss == Miss.AMBIGUOUS) {
          List<Long> ids = hits.stream().map(Staged::id).sorted().toList();
          tied.computeIfAbsent(ids, k -> new ArrayList<>()).add(new Tied(i + 1, d, cents));
        } else if (miss != null) {
          match.misses.put(i + 1, miss);
        } else {
          out.add(new Expected(hits.get(0).id(), d, cents));
        }
      }
      // Lines that fit the same set of schedules on every compared column are interchangeable
      // (Money lists two identical bills as two identical lines). When there are exactly as many
      // such lines as schedules, pair them one to one in order: each schedule's date and amount are
      // then confirmed, and none is used twice. Otherwise the lines stay ambiguous.
      for (Map.Entry<List<Long>, List<Tied>> e : tied.entrySet()) {
        List<Long> ids = e.getKey();
        List<Tied> group = e.getValue();
        if (group.size() == ids.size()) {
          for (int k = 0; k < group.size(); k++) {
            out.add(new Expected(ids.get(k), group.get(k).date(), group.get(k).cents()));
          }
          match.paired += group.size();
        } else {
          group.forEach(t -> match.misses.put(t.line(), Miss.AMBIGUOUS));
        }
      }
      return out;
    }
    for (int i = 0; i < lines.size(); i++) {
      String line = lines.get(i).strip();
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      List<String> f = BalanceCheck.csvFields(line);
      try {
        long id = Long.parseLong(f.get(0).strip());
        LocalDate d = date(f.get(1).strip(), today);
        Long cents =
            f.size() > 2 && !f.get(2).isBlank()
                ? new BigDecimal(f.get(2).strip().replace("$", "").replace(",", ""))
                    .movePointRight(2)
                    .setScale(0, RoundingMode.HALF_EVEN)
                    .longValueExact()
                : null;
        out.add(new Expected(id, d, cents));
      } catch (RuntimeException e) {
        bad.add(i + 1);
      }
    }
    return out;
  }

  static LocalDate date(String s, LocalDate today) {
    if (s.matches("\\d{4}-\\d{2}-\\d{2}")) {
      return LocalDate.parse(s);
    }
    String[] p = s.split("/");
    int day = Integer.parseInt(p[0]);
    int month = Integer.parseInt(p[1]);
    if (p.length > 2) {
      int year = Integer.parseInt(p[2]);
      return LocalDate.of(year < 100 ? 2000 + year : year, month, day);
    }
    LocalDate d = LocalDate.of(today.getYear(), month, day);
    return d.isBefore(today) ? d.plusYears(1) : d;
  }

  /** Candidate next dates and amounts for the listed schedule ids. */
  public static Outcome evaluate(
      List<Expected> expected,
      List<BillProfile.Row> bills,
      Map<Long, Transactions.Row> trnById,
      List<Payment> payments,
      List<Integer> bad) {
    return evaluate(expected, bills, trnById, payments, List.of(), List.of(), bad);
  }

  public static Outcome evaluate(
      List<Expected> expected,
      List<BillProfile.Row> bills,
      Map<Long, Transactions.Row> trnById,
      List<Payment> payments,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      List<Integer> bad) {
    Map<Long, List<Long>> kidsOf = new HashMap<>();
    splitLinks.forEach(
        l -> kidsOf.computeIfAbsent(l.parent(), k -> new ArrayList<>()).add(l.child()));
    Map<Long, Long> partner = new HashMap<>();
    for (Transactions.XferLink x : xferLinks) {
      partner.putIfAbsent(x.from(), x.link());
      partner.putIfAbsent(x.link(), x.from());
    }
    Map<Long, List<BillProfile.Row>> byHead = new HashMap<>();
    for (BillProfile.Row b : bills) {
      if (b.hbillHead() != null) {
        byHead.computeIfAbsent(b.hbillHead(), k -> new ArrayList<>()).add(b);
      }
    }
    Map<Long, List<Payment>> paid = new HashMap<>();
    for (Payment p : payments) {
      paid.computeIfAbsent(p.head(), k -> new ArrayList<>()).add(p);
    }
    Map<Long, Map<DateRule, LocalDate>> dates = new TreeMap<>();
    Map<Long, Map<AmountRule, Long>> amounts = new TreeMap<>();
    Map<Long, EstimateInputs> estimates = new TreeMap<>();
    for (Expected e : expected) {
      List<BillProfile.Row> rows = new ArrayList<>(byHead.getOrDefault(e.id(), List.of()));
      if (rows.isEmpty()) {
        continue;
      }
      rows.sort(Comparator.comparingLong(r -> nz(r.iinst())));
      BillProfile.Row head =
          rows.stream().filter(r -> r.hbill() == e.id()).findFirst().orElse(rows.get(0));
      BillProfile.Row latest = rows.get(rows.size() - 1);
      long next = nz(head.iinstNextUnpaid());
      Map<DateRule, LocalDate> d = new EnumMap<>(DateRule.class);
      List<Payment> ps = new ArrayList<>(paid.getOrDefault(e.id(), List.of()));
      ps.sort(Comparator.comparing(Payment::date).thenComparingLong(Payment::htrn));
      ScheduleRules.Frequency lf = ScheduleRules.frequency(latest.frq(), latest.cFrqInst());
      // ScheduleRules.Frequency hf = ScheduleRules.frequency(head.frq(), head.cFrqInst());
      LocalDate headDt = MoneyValues.usableDate(head.dt());
      LocalDate latestDt = MoneyValues.usableDate(latest.dt());
      if (lf != null && headDt != null) {
        d.put(
            DateRule.STAGED,
            nz(latest.st()) == 3 && latestDt != null
                ? latestDt
                : ScheduleRules.advance(headDt, lf, (int) Math.max(0, next - nz(head.iinst()))));
      }
      BillProfile.Row seg = null;
      for (BillProfile.Row r : rows) {
        if (nz(r.iinst()) <= next) {
          seg = r;
        }
      }
      if (seg != null) {
        ScheduleRules.Frequency sf = ScheduleRules.frequency(seg.frq(), seg.cFrqInst());
        LocalDate sd = MoneyValues.usableDate(seg.dt());
        if (sf != null && sd != null) {
          d.put(
              DateRule.SEGMENT_FROM_HEAD_NEXT,
              ScheduleRules.advance(sd, sf, (int) (next - nz(seg.iinst()))));
        }
      }
      if (lf != null && latestDt != null) {
        long n1 = next - nz(latest.iinst());
        if (n1 >= 0) {
          d.put(DateRule.LATEST_FROM_HEAD_NEXT, ScheduleRules.advance(latestDt, lf, (int) n1));
        }
        long n2 = nz(latest.iinstNextUnpaid()) - nz(latest.iinst());
        if (n2 >= 0) {
          d.put(DateRule.LATEST_FROM_OWN_NEXT, ScheduleRules.advance(latestDt, lf, (int) n2));
        }
        d.put(DateRule.LATEST_DT, latestDt);
      }
      for (BillProfile.Row r : rows) {
        if (nz(r.iinst()) == next && MoneyValues.usableDate(r.dt()) != null) {
          d.put(DateRule.ROW_AT_NEXT_INSTANCE, MoneyValues.usableDate(r.dt()));
        }
      }
      if (!ps.isEmpty() && lf != null) {
        d.put(
            DateRule.LAST_PAYMENT_PLUS_ONE,
            ScheduleRules.advance(ps.get(ps.size() - 1).date(), lf, 1));
      }
      Transactions.Row lt = latest.lHtrn() == null ? null : trnById.get(latest.lHtrn());
      if (lt != null && MoneyValues.usableDate(lt.dt()) != null) {
        d.put(DateRule.LATEST_TEMPLATE_DT, MoneyValues.usableDate(lt.dt()));
      }
      dates.put(e.id(), d);

      Map<AmountRule, Long> a = new EnumMap<>(AmountRule.class);
      Tally ignore = new Tally();
      if (lt != null) {
        long tmpl = Schedules.expectedCents(lt.amt(), e.id(), ignore);
        long est = nz(latest.cEstInst()) > 0 ? nz(latest.cEstInst()) : nz(head.cEstInst());
        Long estimate = Schedules.estimatedAmount(tmpl, est, ps);
        a.put(AmountRule.STAGED, estimate != null ? estimate : tmpl);
      }
      Transactions.Row ht = head.lHtrn() == null ? null : trnById.get(head.lHtrn());
      if (ht != null) {
        a.put(AmountRule.HEAD_TEMPLATE, Schedules.expectedCents(ht.amt(), e.id(), ignore));
      }
      if (!ps.isEmpty()) {
        a.put(AmountRule.LAST_PAYMENT, ps.get(ps.size() - 1).cents());
        long n = nz(latest.cEstInst()) > 0 ? nz(latest.cEstInst()) : nz(head.cEstInst());
        if (n > 0) {
          List<Payment> last = ps.subList(Math.max(0, ps.size() - (int) n), ps.size());
          BigDecimal sum = BigDecimal.ZERO;
          for (Payment p : last) {
            sum = sum.add(BigDecimal.valueOf(p.cents()));
          }
          a.put(
              AmountRule.AVERAGE_LAST_PAYMENTS,
              sum.divide(BigDecimal.valueOf(last.size()), 0, RoundingMode.HALF_EVEN)
                  .longValueExact());
        }
      }
      List<Long> kids = lt == null ? List.of() : kidsOf.getOrDefault(lt.htrn(), List.of());
      if (!kids.isEmpty()) {
        long sum = 0;
        for (Long k : kids) {
          Transactions.Row c = trnById.get(k);
          if (c != null) {
            sum += Schedules.expectedCents(c.amt(), e.id(), ignore);
          }
        }
        a.put(AmountRule.TEMPLATE_SPLIT_SUM, sum);
      }
      Long pid = lt == null ? null : partner.get(lt.htrn());
      Transactions.Row pr = pid == null ? null : trnById.get(pid);
      if (pr != null) {
        a.put(AmountRule.TEMPLATE_XFER_PARTNER, Schedules.expectedCents(pr.amt(), e.id(), ignore));
      }
      for (BillProfile.Row r : rows) {
        Transactions.Row rt = r.lHtrn() == null ? null : trnById.get(r.lHtrn());
        if (rt != null && Schedules.expectedCents(rt.amt(), e.id(), ignore) != 0) {
          a.put(
              AmountRule.LATEST_NONZERO_ROW_TEMPLATE,
              Schedules.expectedCents(rt.amt(), e.id(), ignore));
        }
      }
      Transactions.Row st = seg == null || seg.lHtrn() == null ? null : trnById.get(seg.lHtrn());
      if (st != null) {
        a.put(AmountRule.SEGMENT_ROW_TEMPLATE, Schedules.expectedCents(st.amt(), e.id(), ignore));
      }
      if (rows.size() > 1) {
        BillProfile.Row prev = rows.get(rows.size() - 2);
        Transactions.Row pt = prev.lHtrn() == null ? null : trnById.get(prev.lHtrn());
        if (pt != null) {
          a.put(
              AmountRule.PREVIOUS_ROW_TEMPLATE, Schedules.expectedCents(pt.amt(), e.id(), ignore));
        }
      }
      amounts.put(e.id(), a);
      estimates.put(
          e.id(),
          new EstimateInputs(
              nz(latest.cEstInst()),
              nz(head.cEstInst()),
              ps.size(),
              lt == null ? null : Schedules.expectedCents(lt.amt(), e.id(), ignore) == 0,
              ht == null ? null : Schedules.expectedCents(ht.amt(), e.id(), ignore) == 0,
              rows.size(),
              kids.size(),
              pr != null,
              nz(latest.iinst()) > next,
              lt == null ? null : lt.hacct(),
              pr == null ? null : pr.hacct()));
    }
    return new Outcome(dates, amounts, expected, bad, estimates);
  }

  private static long nz(Long v) {
    return v == null ? -1 : v;
  }
}
