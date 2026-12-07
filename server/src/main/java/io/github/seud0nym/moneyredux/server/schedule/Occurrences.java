package io.github.seud0nym.moneyredux.server.schedule;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NoSuchElementException;
import java.util.function.ToLongFunction;

/**
 * A schedule's coming occurrences: rule dates from {@code next_due_on}, one-off exceptions, and
 * each occurrence's amount and split lines, with a loan payment's principal and interest worked out
 * for each payment (docs/schema-design.md, D6). Pure: the caller loads the rows. All arithmetic is
 * exact.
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
   */
  public record Line(long amountCents, Long transferAccountId, String loanPart) {}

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
   * @param balanceBefore the loan account's balance from its transactions dated before a date
   */
  public record Loan(
      long accountId,
      boolean manual,
      NavigableMap<LocalDate, Long> ratesE6,
      ToLongFunction<LocalDate> balanceBefore) {}

  /**
   * A schedule, as far as its occurrences go.
   *
   * @param nextDueOn the next unpaid rule date
   * @param endOn no rule date after it, or null
   * @param maxOccurrences occurrences in all, or null
   * @param occurrencesDone occurrences entered or skipped so far
   * @param amountCents the amount of the next payment
   * @param lines the split lines; empty: one uncategorised line of the whole amount
   * @param changes exceptions by rule date
   * @param loan the loan of a loan payment schedule, or null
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
      Loan loan) {

    public Plan {
      lines = lines.isEmpty() ? List.of(new Line(amountCents, null, null)) : List.copyOf(lines);
      changes = Map.copyOf(changes);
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
   * Where entering or skipping the next occurrence leaves the schedule.
   *
   * @param occurrence the occurrence entered or skipped; null when every remaining one is skipped
   * @param nextDueOn the next rule date not skipped, or null: the schedule has ended
   * @param datesPassed rule dates passed: the occurrence and skipped ones before and after it
   */
  public record Advance(Occurrence occurrence, LocalDate nextDueOn, long datesPassed) {}

  /**
   * The rule dates from {@code nextDueOn}, ending after {@code endOn}, at {@code maxOccurrences},
   * or after the one date of a schedule that happens once.
   */
  public static Iterator<LocalDate> ruleDates(Plan p) {
    return new Iterator<>() {
      private LocalDate current = p.nextDueOn();
      private long done = p.occurrencesDone();

      @Override
      public boolean hasNext() {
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
        LocalDate after = p.rule().next(out);
        if (after != null && !after.isAfter(out)) {
          // A rule that does not move forward would never end.
          throw new IllegalStateException("schedule rule did not advance");
        }
        current = after;
        done++;
        return out;
      }
    };
  }

  /**
   * The occurrences with a due date on or before {@code until}, in rule order; with {@code until}
   * null, the first occurrence only (none when every remaining one is skipped).
   */
  public static List<Occurrence> project(Plan p, LocalDate until) {
    // A rule date after `until` can still be moved before it, so read on to the last exception.
    LocalDate limit = until;
    if (until != null) {
      for (LocalDate d : p.changes().keySet()) {
        if (d.isAfter(limit)) {
          limit = d;
        }
      }
    }
    List<Occurrence> out = new ArrayList<>();
    Projector projector = new Projector(p);
    Iterator<LocalDate> dates = ruleDates(p);
    while (dates.hasNext()) {
      LocalDate on = dates.next();
      if (limit != null && on.isAfter(limit)) {
        break;
      }
      Occurrence o = projector.at(on);
      if (o == null) {
        continue;
      }
      if (until == null) {
        out.add(o);
        break;
      }
      if (!o.dueOn().isAfter(until)) {
        out.add(o);
      }
    }
    return out;
  }

  /** Enters or skips the first occurrence: see {@link Advance}. */
  public static Advance advance(Plan p) {
    Projector projector = new Projector(p);
    Iterator<LocalDate> dates = ruleDates(p);
    long passed = 0;
    Occurrence first = null;
    while (dates.hasNext()) {
      LocalDate on = dates.next();
      if (first == null) {
        passed++;
        first = projector.at(on);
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

  private static boolean isSkipped(Plan p, LocalDate on) {
    Change c = p.changes().get(on);
    return c != null && c.skip();
  }

  /** Works out occurrences in rule order, carrying a loan's balance from one to the next. */
  private static final class Projector {
    private final Plan p;
    private final int principal;
    private final int interest;
    private Long loanBalance;

    Projector(Plan p) {
      this.p = p;
      int pr = -1;
      int in = -1;
      if (p.loan() != null) {
        for (int i = 0; i < p.lines().size(); i++) {
          Line l = p.lines().get(i);
          if (PRINCIPAL.equals(l.loanPart())
              && Long.valueOf(p.loan().accountId()).equals(l.transferAccountId())
              && pr < 0) {
            pr = i;
          } else if (INTEREST.equals(l.loanPart()) && in < 0) {
            in = i;
          }
        }
      }
      boolean computed = pr >= 0 && in >= 0;
      this.principal = computed ? pr : -1;
      this.interest = computed ? in : -1;
    }

    /** The occurrence on a rule date; null when it is skipped. */
    Occurrence at(LocalDate on) {
      Change c = p.changes().get(on);
      if (c != null && c.skip()) {
        return null;
      }
      LocalDate due = c != null && c.movedToOn() != null ? c.movedToOn() : on;
      long amount = c != null && c.amountCents() != null ? c.amountCents() : p.amountCents();
      List<Long> amounts = new ArrayList<>(p.lines().size());
      for (Line l : p.lines()) {
        amounts.add(l.amountCents());
      }
      long delta = Math.subtractExact(amount, p.amountCents());
      if (delta != 0) {
        if (amounts.size() == 1) {
          amounts.set(0, amount);
        } else if (principal >= 0) {
          // The principal takes the difference; the interest is worked out below.
          amounts.set(principal, Math.addExact(amounts.get(principal), delta));
        }
      }
      if (principal >= 0 && !p.loan().manual()) {
        splitLoanPayment(due, amounts);
      }
      long sum = 0;
      for (long a : amounts) {
        sum = Math.addExact(sum, a);
      }
      return new Occurrence(on, due, amount, List.copyOf(amounts), sum == amount);
    }

    private void splitLoanPayment(LocalDate due, List<Long> amounts) {
      if (loanBalance == null) {
        loanBalance = p.loan().balanceBefore().applyAsLong(due);
      }
      Map.Entry<LocalDate, Long> rate = p.loan().ratesE6().floorEntry(due);
      if (rate != null) {
        Long i =
            LoanInterest.periodInterest(
                loanBalance, rate.getValue(), p.rule().frequency(), p.rule().intervalCount());
        long total = Math.addExact(amounts.get(principal), amounts.get(interest));
        if (i != null && i < Math.abs(total)) {
          long sign = total < 0 ? -1 : 1;
          amounts.set(interest, sign * i);
          amounts.set(principal, Math.subtractExact(total, sign * i));
        }
      }
      // The loan account receives the other side of every line that transfers to it.
      for (int k = 0; k < amounts.size(); k++) {
        if (Long.valueOf(p.loan().accountId()).equals(p.lines().get(k).transferAccountId())) {
          loanBalance = Math.subtractExact(loanBalance, amounts.get(k));
        }
      }
    }
  }
}
