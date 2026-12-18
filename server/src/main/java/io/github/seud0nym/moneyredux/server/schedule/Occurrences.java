package io.github.seud0nym.moneyredux.server.schedule;

import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * The coming occurrences of a book's schedules: rule dates from {@code next_due_on}, one-off
 * exceptions, and each occurrence's amount and split lines, with a loan payment's principal and
 * interest worked out for each payment (docs/schema-design.md, D6). Pure: the caller loads the rows
 * and gives the booked loan balances. All arithmetic is exact.
 *
 * <p>Loan balance policy: in a projection, a payment due on day D uses the loan account's booked
 * balance before D plus every projected movement into the loan before D, from any schedule, taken
 * in due-date order. Movements on D itself are not counted. Entering a payment uses the booked
 * balance before D alone: a movement that is only projected has not happened, and may yet be
 * skipped. So the entry gives the split the preview showed unless an earlier movement into the loan
 * is still to be entered.
 */
public final class Occurrences {

  /** {@code loan_part} values. */
  public static final String PRINCIPAL = "principal";

  public static final String INTEREST = "interest";

  private Occurrences() {}

  /**
   * One split line of the schedule, as stored for the next due occurrence.
   *
   * @param transferAccountId the account on the other side of a transfer line, or null
   * @param loanPart {@code principal}, {@code interest}, {@code extra} or null
   * @param movesMoney a transfer that can be entered (from an account, in the other account's
   *     currency): only these change a projected loan balance
   */
  public record Line(
      long amountCents, Long transferAccountId, String loanPart, boolean movesMoney) {}

  /**
   * A {@code schedule_exception}: {@code skip}, or a change of date, amount or both.
   *
   * @param movedToOn the date it is due instead, or null
   * @param amountCents the amount instead, or null
   */
  public record Change(boolean skip, LocalDate movedToOn, Long amountCents) {}

  /**
   * A loan payment schedule's loan.
   *
   * @param accountId the loan account, which the principal line transfers to
   * @param manual the user enters the split ({@code interest_rule = 'manual'}): lines kept as
   *     stored
   * @param ratesE6 annual rates by effective date; the rate for a payment is the latest on or
   *     before its date
   */
  public record Loan(long accountId, boolean manual, NavigableMap<LocalDate, Long> ratesE6) {}

  /** A loan account's booked balance: the sum of its non-void transactions dated before a day. */
  @FunctionalInterface
  public interface BookedBalance {
    long before(long accountId, LocalDate on);
  }

  /**
   * A schedule, as far as its occurrences go.
   *
   * @param nextDueOn the next unpaid rule date; null: no occurrences
   * @param endOn no rule date after it, or null
   * @param maxOccurrences occurrences in all, or null
   * @param occurrencesDone occurrences entered or skipped so far
   * @param amountCents the amount of the next payment
   * @param lines the split lines; empty: one uncategorised line of the whole amount
   * @param changes exceptions by rule date
   * @param loan the loan of a loan payment schedule, or null
   * @param enteredDates rule dates already linked to transactions
   */
  public record Plan(
      Recurrence rule,
      LocalDate nextDueOn,
      LocalDate endOn,
      Long maxOccurrences,
      long occurrencesDone,
      long amountCents,
      List<Line> lines,
      Map<LocalDate, Change> changes,
      Loan loan,
      Set<LocalDate> enteredDates) {

    public Plan(
        Recurrence rule,
        LocalDate nextDueOn,
        LocalDate endOn,
        Long maxOccurrences,
        long occurrencesDone,
        long amountCents,
        List<Line> lines,
        Map<LocalDate, Change> changes,
        Loan loan) {
      this(
          rule,
          nextDueOn,
          endOn,
          maxOccurrences,
          occurrencesDone,
          amountCents,
          lines,
          changes,
          loan,
          Set.of());
    }

    public Plan {
      lines =
          lines.isEmpty() ? List.of(new Line(amountCents, null, null, false)) : List.copyOf(lines);
      changes = Map.copyOf(changes);
      enteredDates = Set.copyOf(enteredDates);
    }
  }

  /**
   * One occurrence.
   *
   * @param occurrenceOn the date the rule gives
   * @param dueOn the date it is due: the rule date, or the date it was moved to
   * @param lineAmounts each line's amount, in the order of {@link Plan#lines()}
   * @param linesMatch the line amounts add up to {@code amountCents}; false only when a changed
   *     amount has no single line, and no loan principal, to take the difference
   */
  public record Occurrence(
      LocalDate occurrenceOn,
      LocalDate dueOn,
      long amountCents,
      List<Long> lineAmounts,
      boolean linesMatch) {}

  /**
   * Where entering or skipping a schedule's next occurrence leaves it.
   *
   * @param occurrenceOn the rule date of the occurrence entered or skipped; null when every
   *     remaining one is skipped
   * @param nextDueOn the next rule date not skipped, or null: the schedule has ended
   * @param datesPassed rule dates passed: the occurrence and skipped ones before and after it
   */
  public record Advance(LocalDate occurrenceOn, LocalDate nextDueOn, long datesPassed) {}

  /**
   * The rule dates from {@code nextDueOn}, ending after {@code endOn}, at {@code maxOccurrences},
   * or after the one date of a schedule that happens once. Import checks use the stored rule
   * without filtering dates already linked to transactions.
   */
  public static Iterator<LocalDate> ruleDates(Plan p) {
    return ruleDates(p, Set.of());
  }

  /**
   * The occurrences still to come: the rule dates as {@link #ruleDates(Plan)}, passing over the
   * plan's dates already linked to transactions, which use no occurrence. Bills, the forecast and
   * the schedule editor all count by these.
   */
  public static Iterator<LocalDate> comingDates(Plan p) {
    return ruleDates(p, p.enteredDates());
  }

  private static Iterator<LocalDate> ruleDates(Plan p, Set<LocalDate> enteredDates) {
    return new Iterator<>() {
      private LocalDate current = p.nextDueOn();
      private long done = p.occurrencesDone();

      @Override
      public boolean hasNext() {
        // An override can rewind the rule; already entered dates do not use another occurrence.
        while (current != null && enteredDates.contains(current)) {
          current = following(current);
        }
        if (current == null) {
          return false;
        }
        if (p.endOn() != null && current.isAfter(p.endOn())) {
          return false;
        }
        return p.maxOccurrences() == null || done < p.maxOccurrences();
      }

      @Override
      public LocalDate next() {
        if (!hasNext()) {
          throw new NoSuchElementException();
        }
        LocalDate out = current;
        current = following(out);
        done++;
        return out;
      }

      private LocalDate following(LocalDate on) {
        LocalDate after = p.rule().next(on);
        if (after != null && !after.isAfter(on)) {
          // A rule that does not move forward would never end.
          throw new IllegalStateException("schedule rule did not advance");
        }
        return after;
      }
    };
  }

  /**
   * The occurrences of each plan, in rule order, in the order of {@code plans}: those due on or
   * before {@code until}; with {@code until} null, each plan's first occurrence only (none when
   * every remaining one is skipped).
   */
  public static List<List<Occurrence>> project(
      List<Plan> plans, LocalDate until, BookedBalance booked) {
    List<List<Work>> work = new ArrayList<>(plans.size());
    if (until != null) {
      for (int i = 0; i < plans.size(); i++) {
        work.add(upTo(plans.get(i), i, until));
      }
    } else {
      // Each plan's first occurrence. A loan payment's first split counts movements into its loan
      // before it, so plans that move money into such a loan are read up to the latest of those
      // first payments.
      List<Work> firsts = new ArrayList<>(plans.size());
      LocalDate horizon = null;
      Set<Long> computedLoans = new HashSet<>();
      for (int i = 0; i < plans.size(); i++) {
        Work f = first(plans.get(i), i);
        firsts.add(f);
        if (f != null && isComputed(plans.get(i))) {
          computedLoans.add(plans.get(i).loan().accountId());
          if (horizon == null || f.due.isAfter(horizon)) {
            horizon = f.due;
          }
        }
      }
      for (int i = 0; i < plans.size(); i++) {
        Work f = firsts.get(i);
        List<Work> w = new ArrayList<>();
        if (f != null && horizon != null && movesInto(plans.get(i), computedLoans)) {
          w.addAll(upTo(plans.get(i), i, horizon));
          if (w.stream().noneMatch(x -> x.on.equals(f.on))) {
            w.add(f);
          }
        } else if (f != null) {
          w.add(f);
        }
        work.add(w);
      }
      splitLoans(plans, work, booked);
      List<List<Occurrence>> out = new ArrayList<>(plans.size());
      for (int i = 0; i < plans.size(); i++) {
        Work f = firsts.get(i);
        out.add(
            f == null
                ? List.of()
                : work.get(i).stream().filter(x -> x.on.equals(f.on)).map(Work::done).toList());
      }
      return out;
    }
    splitLoans(plans, work, booked);
    List<List<Occurrence>> out = new ArrayList<>(plans.size());
    for (List<Work> w : work) {
      out.add(w.stream().map(Work::done).toList());
    }
    return out;
  }

  /**
   * Where entering or skipping the plan's first occurrence leaves it: see {@link Advance}. Dates
   * only, no amounts, so nothing about the amounts can stop a skip.
   */
  public static Advance advance(Plan p) {
    Iterator<LocalDate> dates = comingDates(p);
    long passed = 0;
    LocalDate first = null;
    while (dates.hasNext()) {
      LocalDate on = dates.next();
      if (first == null) {
        passed++;
        if (!isSkipped(p, on)) {
          first = on;
        }
        continue;
      }
      if (isSkipped(p, on)) {
        passed++;
        continue;
      }
      return new Advance(first, on, passed);
    }
    return new Advance(first, null, passed);
  }

  /**
   * The occurrence on a rule date as it is entered: a computed loan payment is split from the
   * booked balance before its due date alone, without projected movements. Null when the date is
   * skipped.
   */
  public static Occurrence entry(Plan p, LocalDate occurrenceOn, BookedBalance booked) {
    Work w = at(p, 0, occurrenceOn);
    if (w == null) {
      return null;
    }
    if (isComputed(p)) {
      splitPayment(p, w, BigInteger.valueOf(booked.before(p.loan().accountId(), w.due)));
    }
    return w.done();
  }

  // ---- occurrences before loan splits ---------------------------------------------------------

  /** An occurrence being worked out: its line amounts change when a loan split is applied. */
  private static final class Work {
    final int plan;
    final LocalDate on;
    final LocalDate due;
    final long amount;
    final long[] amounts;

    Work(int plan, LocalDate on, LocalDate due, long amount, long[] amounts) {
      this.plan = plan;
      this.on = on;
      this.due = due;
      this.amount = amount;
      this.amounts = amounts;
    }

    /**
     * The lines add up to the amount. Summed exactly: lines whose sum is beyond the long range do
     * not match, and do not throw.
     */
    boolean matches() {
      BigInteger sum = BigInteger.ZERO;
      for (long a : amounts) {
        sum = sum.add(BigInteger.valueOf(a));
      }
      return sum.equals(BigInteger.valueOf(amount));
    }

    Occurrence done() {
      List<Long> list = new ArrayList<>(amounts.length);
      for (long a : amounts) {
        list.add(a);
      }
      return new Occurrence(on, due, amount, List.copyOf(list), matches());
    }
  }

  /** A plan's occurrences due on or before {@code until}, in rule order. */
  private static List<Work> upTo(Plan p, int index, LocalDate until) {
    // A rule date after `until` is read only when an exception moves it to `until` or earlier.
    LocalDate limit = until;
    for (Map.Entry<LocalDate, Change> e : p.changes().entrySet()) {
      Change c = e.getValue();
      if (!c.skip()
          && c.movedToOn() != null
          && !c.movedToOn().isAfter(until)
          && e.getKey().isAfter(limit)) {
        limit = e.getKey();
      }
    }
    List<Work> out = new ArrayList<>();
    Iterator<LocalDate> dates = comingDates(p);
    while (dates.hasNext()) {
      LocalDate on = dates.next();
      if (on.isAfter(limit)) {
        break;
      }
      // Skips and due dates first: an occurrence outside the range is never worked out.
      if (!isSkipped(p, on) && !dueOn(p, on).isAfter(until)) {
        out.add(at(p, index, on));
      }
    }
    return out;
  }

  /** A plan's first occurrence, or null when every remaining one is skipped. */
  private static Work first(Plan p, int index) {
    Iterator<LocalDate> dates = comingDates(p);
    while (dates.hasNext()) {
      Work w = at(p, index, dates.next());
      if (w != null) {
        return w;
      }
    }
    return null;
  }

  /** The occurrence on a rule date, before any loan split; null when it is skipped. */
  private static Work at(Plan p, int index, LocalDate on) {
    Change c = p.changes().get(on);
    if (c != null && c.skip()) {
      return null;
    }
    long amount = c != null && c.amountCents() != null ? c.amountCents() : p.amountCents();
    long[] amounts = new long[p.lines().size()];
    for (int i = 0; i < amounts.length; i++) {
      amounts[i] = p.lines().get(i).amountCents();
    }
    if (amount != p.amountCents()) {
      int principal = principalLine(p);
      if (amounts.length == 1) {
        amounts[0] = amount;
      } else if (principal >= 0 && interestLine(p) >= 0) {
        // The principal takes the difference; the interest is worked out from the balance. A
        // principal beyond the long range is not taken: the stored lines stay, and do not match.
        BigInteger moved =
            BigInteger.valueOf(amounts[principal])
                .add(BigInteger.valueOf(amount))
                .subtract(BigInteger.valueOf(p.amountCents()));
        if (fitsLong(moved)) {
          amounts[principal] = moved.longValue();
        }
      }
    }
    return new Work(index, on, dueOn(p, on), amount, amounts);
  }

  /** The date the occurrence on a rule date is due: the rule date, or the date it was moved to. */
  private static LocalDate dueOn(Plan p, LocalDate on) {
    Change c = p.changes().get(on);
    return c != null && c.movedToOn() != null ? c.movedToOn() : on;
  }

  private static boolean fitsLong(BigInteger v) {
    return v.bitLength() < Long.SIZE;
  }

  private static boolean isSkipped(Plan p, LocalDate on) {
    Change c = p.changes().get(on);
    return c != null && c.skip();
  }

  // ---- loan splits ----------------------------------------------------------------------------

  /** The line that pays the plan's loan principal, or -1. */
  private static int principalLine(Plan p) {
    if (p.loan() == null) {
      return -1;
    }
    for (int i = 0; i < p.lines().size(); i++) {
      Line l = p.lines().get(i);
      if (PRINCIPAL.equals(l.loanPart())
          && Long.valueOf(p.loan().accountId()).equals(l.transferAccountId())) {
        return i;
      }
    }
    return -1;
  }

  /** The plan's interest line, or -1. */
  private static int interestLine(Plan p) {
    if (p.loan() == null) {
      return -1;
    }
    for (int i = 0; i < p.lines().size(); i++) {
      if (INTEREST.equals(p.lines().get(i).loanPart())) {
        return i;
      }
    }
    return -1;
  }

  /** The plan's principal and interest are worked out for each payment. */
  private static boolean isComputed(Plan p) {
    return p.loan() != null && !p.loan().manual() && principalLine(p) >= 0 && interestLine(p) >= 0;
  }

  private static boolean movesInto(Plan p, Set<Long> accounts) {
    for (Line l : p.lines()) {
      if (l.transferAccountId() != null && accounts.contains(l.transferAccountId())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Works out loan payments in due-date order. Each uses the booked balance before its due date
   * plus the projected movements into its loan before that date; every occurrence that can be
   * entered and transfers into a loan account then adds its movement there.
   */
  private static void splitLoans(List<Plan> plans, List<List<Work>> work, BookedBalance booked) {
    Set<Long> loanAccounts = new HashSet<>();
    for (Plan p : plans) {
      if (p.loan() != null) {
        loanAccounts.add(p.loan().accountId());
      }
    }
    if (loanAccounts.isEmpty()) {
      return;
    }
    List<Work> all = new ArrayList<>();
    work.forEach(all::addAll);
    all.sort(
        Comparator.comparing((Work w) -> w.due)
            .thenComparingInt(w -> w.plan)
            .thenComparing(w -> w.on));
    Movements movements = new Movements();
    Map<Long, Map<LocalDate, Long>> bookedCache = new HashMap<>();
    for (Work w : all) {
      Plan p = plans.get(w.plan);
      if (isComputed(p)) {
        long account = p.loan().accountId();
        long bookedBefore =
            bookedCache
                .computeIfAbsent(account, k -> new HashMap<>())
                .computeIfAbsent(w.due, d -> booked.before(account, d));
        splitPayment(p, w, BigInteger.valueOf(bookedBefore).add(movements.before(account, w.due)));
      }
      if (!w.matches()) {
        // Entry refuses an occurrence whose lines do not add up, so it moves no money.
        continue;
      }
      for (int k = 0; k < w.amounts.length; k++) {
        Line line = p.lines().get(k);
        Long to = line.transferAccountId();
        if (line.movesMoney() && to != null && loanAccounts.contains(to)) {
          // The loan side receives the other side of the line.
          movements.add(to, w.due, BigInteger.valueOf(w.amounts[k]).negate());
        }
      }
    }
  }

  /**
   * Projected movements into each loan account: a running total of the days before the day being
   * worked out, and that day's own movements apart, so a payment never counts its own day. Days
   * must be visited in order. Exact: the total need not fit in a long.
   */
  private static final class Movements {
    private final Map<Long, BigInteger> before = new HashMap<>();
    private final Map<Long, LocalDate> day = new HashMap<>();
    private final Map<Long, BigInteger> onDay = new HashMap<>();

    /** The movements into the account on days before {@code on}. */
    BigInteger before(long account, LocalDate on) {
      roll(account, on);
      return before.getOrDefault(account, BigInteger.ZERO);
    }

    void add(long account, LocalDate on, BigInteger amount) {
      roll(account, on);
      day.put(account, on);
      onDay.merge(account, amount, BigInteger::add);
    }

    /** Moves the account's movements of an earlier day into its running total. */
    private void roll(long account, LocalDate on) {
      LocalDate d = day.get(account);
      if (d != null && d.isBefore(on)) {
        before.merge(account, onDay.remove(account), BigInteger::add);
        day.remove(account);
      }
    }
  }

  /**
   * Splits one payment's principal and interest lines from the loan balance before it. The stored
   * lines stay when the interest is at least the payment, or when the split would not fit in a long
   * (the lines are then checked as they are).
   */
  private static void splitPayment(Plan p, Work w, BigInteger balance) {
    Map.Entry<LocalDate, Long> rate = p.loan().ratesE6().floorEntry(w.due);
    if (rate == null) {
      return;
    }
    int principal = principalLine(p);
    int interest = interestLine(p);
    Long i =
        LoanInterest.periodInterest(
            balance, rate.getValue(), p.rule().frequency(), p.rule().intervalCount());
    if (i == null) {
      return;
    }
    BigInteger total =
        BigInteger.valueOf(w.amounts[principal]).add(BigInteger.valueOf(w.amounts[interest]));
    BigInteger magnitude = BigInteger.valueOf(i);
    if (magnitude.compareTo(total.abs()) >= 0) {
      return;
    }
    BigInteger signed = total.signum() < 0 ? magnitude.negate() : magnitude;
    BigInteger rest = total.subtract(signed);
    if (!fitsLong(rest)) {
      return;
    }
    w.amounts[interest] = signed.longValueExact();
    w.amounts[principal] = rest.longValueExact();
  }
}
