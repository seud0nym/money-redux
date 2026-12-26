package io.github.seud0nym.moneyredux.server.schedule;

import java.math.BigInteger;
import java.time.LocalDate;
import java.time.YearMonth;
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
import java.util.TreeMap;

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
 *
 * <p>Card policy (docs/schema-design.md, D20): a bill that pays a card with the {@code
 * statement_balance} rule pays the debt at the end of the latest closing date before its due date,
 * less everything credited to the card since, up to the later of today and the due date (a booked
 * credit: up to the next closing date, if later, so that a payment entered ahead is not made again
 * by another bill); never less than zero. In a projection the card's movements are the booked ones
 * and every projected one, taken in due-date order as for loans; entering a payment uses the booked
 * ones alone.
 *
 * <p>The first payment of any other card after a finished statement pays what is left of the
 * statement's minimum. The caller works that amount out from booked payments alone ({@link
 * Minimum}), so it is the same in a projection and when entered.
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

  /**
   * One card a schedule pays the statement balance of.
   *
   * @param accountId the card
   * @param statementDay the day its statement closes: 1 to 31, or -1 for the last day
   * @param line the index of the transfer line that pays it
   * @param fromCard the schedule is the card's own, its line a transfer from the paying account
   */
  public record CardPayment(long accountId, int statementDay, int line, boolean fromCard) {}

  /**
   * What one occurrence pays a card because of the minimum on the card's statement, in place of the
   * line's stored amount. An occurrence whose amount the user changed keeps that amount.
   *
   * @param occurrenceOn the rule date of the occurrence
   * @param line the index of the transfer line that pays the card
   * @param amountCents the line's amount, signed for the schedule's account
   */
  public record Minimum(LocalDate occurrenceOn, int line, long amountCents) {}

  /** The booked transactions the amounts are worked out from; void ones are not counted. */
  public interface BookedBalance {
    /** The sum of an account's transactions dated before a day. */
    long before(long accountId, LocalDate on);

    /** An account's transactions dated on or after a day. */
    List<Movement> from(long accountId, LocalDate on);
  }

  /** A booked change to an account's balance. */
  public record Movement(LocalDate on, long amountCents) {}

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
   * @param accountId the schedule's own account, or null
   * @param cardPayments the cards it pays the statement balance of; empty for most schedules
   * @param minimums the occurrences that pay a card's statement minimum; empty for most schedules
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
      Set<LocalDate> enteredDates,
      Long accountId,
      List<CardPayment> cardPayments,
      List<Minimum> minimums) {

    public Plan {
      lines =
          lines.isEmpty() ? List.of(new Line(amountCents, null, null, false)) : List.copyOf(lines);
      changes = Map.copyOf(changes);
      enteredDates = Set.copyOf(enteredDates);
      cardPayments = List.copyOf(cardPayments);
      minimums = List.copyOf(minimums);
    }

    /** The same plan with other exceptions. */
    public Plan withChanges(Map<LocalDate, Change> other) {
      return new Plan(
          rule,
          nextDueOn,
          endOn,
          maxOccurrences,
          occurrencesDone,
          amountCents,
          lines,
          other,
          loan,
          enteredDates,
          accountId,
          cardPayments,
          minimums);
    }

    /** The same plan with one more occurrence that pays a statement's minimum. */
    public Plan withMinimum(Minimum more) {
      List<Minimum> all = new ArrayList<>(minimums);
      all.add(more);
      return new Plan(
          rule,
          nextDueOn,
          endOn,
          maxOccurrences,
          occurrencesDone,
          amountCents,
          lines,
          changes,
          loan,
          enteredDates,
          accountId,
          cardPayments,
          all);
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
   * every remaining one is skipped). An overdue card payment counts what was credited to the card
   * up to {@code today}.
   */
  public static List<List<Occurrence>> project(
      List<Plan> plans, LocalDate until, BookedBalance booked, LocalDate today) {
    List<List<Work>> work = new ArrayList<>(plans.size());
    if (until != null) {
      // An overdue card payment counts credits up to today, so they are read even past `until`.
      boolean paysCard = plans.stream().anyMatch(p -> !p.cardPayments().isEmpty());
      LocalDate readTo = paysCard && until.isBefore(today) ? today : until;
      for (int i = 0; i < plans.size(); i++) {
        work.add(upTo(plans.get(i), i, readTo));
      }
    } else {
      // Each plan's first occurrence. A loan payment's first split counts movements into its loan
      // before it, and a card payment the card's, so plans that move money in such an account are
      // read up to the latest of those first payments, and for a card at least to today.
      List<Work> firsts = new ArrayList<>(plans.size());
      LocalDate horizon = null;
      Set<Long> computed = new HashSet<>();
      for (int i = 0; i < plans.size(); i++) {
        Work f = first(plans.get(i), i);
        firsts.add(f);
        if (f == null) {
          continue;
        }
        Plan p = plans.get(i);
        if (isComputed(p)) {
          computed.add(p.loan().accountId());
        }
        p.cardPayments().forEach(c -> computed.add(c.accountId()));
        if (isComputed(p) || !p.cardPayments().isEmpty()) {
          if (horizon == null || f.due.isAfter(horizon)) {
            horizon = f.due;
          }
        }
        if (!p.cardPayments().isEmpty() && horizon.isBefore(today)) {
          horizon = today;
        }
      }
      for (int i = 0; i < plans.size(); i++) {
        Work f = firsts.get(i);
        List<Work> w = new ArrayList<>();
        if (f != null && horizon != null && moves(plans.get(i), computed)) {
          w.addAll(upTo(plans.get(i), i, horizon));
          if (w.stream().noneMatch(x -> x.on.equals(f.on))) {
            w.add(f);
          }
        } else if (f != null) {
          w.add(f);
        }
        work.add(w);
      }
      workOut(plans, work, booked, today);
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
    workOut(plans, work, booked, today);
    List<List<Occurrence>> out = new ArrayList<>(plans.size());
    for (List<Work> w : work) {
      out.add(w.stream().filter(x -> !x.due.isAfter(until)).map(Work::done).toList());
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
   * The occurrence on a rule date as it is entered: a computed loan payment is split, and a card's
   * statement balance worked out, from booked transactions alone, without projected movements. Null
   * when the date is skipped.
   */
  public static Occurrence entry(
      Plan p, LocalDate occurrenceOn, BookedBalance booked, LocalDate today) {
    Work w = at(p, 0, occurrenceOn);
    if (w == null) {
      return null;
    }
    if (isComputed(p)) {
      splitPayment(p, w, BigInteger.valueOf(booked.before(p.loan().accountId(), w.due)));
    }
    if (paysCards(p, w)) {
      payCards(p, w, cards(List.of(p), List.of(w), booked), today);
    }
    return w.done();
  }

  // ---- occurrences before loan splits and card payments ----------------------------------------

  /**
   * An occurrence being worked out: its amounts change when a loan split or a card payment is
   * applied.
   */
  private static final class Work {
    final int plan;
    final LocalDate on;
    final LocalDate due;
    long amount;
    final long[] amounts;

    /** The user changed this occurrence's amount: it is not worked out. */
    final boolean amountChanged;

    Work(
        int plan, LocalDate on, LocalDate due, long amount, long[] amounts, boolean amountChanged) {
      this.plan = plan;
      this.on = on;
      this.due = due;
      this.amount = amount;
      this.amounts = amounts;
      this.amountChanged = amountChanged;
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

  /**
   * The occurrence on a rule date, before any loan split or card payment; null when it is skipped.
   */
  private static Work at(Plan p, int index, LocalDate on) {
    Change c = p.changes().get(on);
    if (c != null && c.skip()) {
      return null;
    }
    boolean changed = c != null && c.amountCents() != null;
    long amount = changed ? c.amountCents() : p.amountCents();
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
    if (!changed) {
      for (Minimum m : p.minimums()) {
        if (m.occurrenceOn().equals(on)) {
          amount =
              BigInteger.valueOf(amount)
                  .subtract(BigInteger.valueOf(amounts[m.line()]))
                  .add(BigInteger.valueOf(m.amountCents()))
                  .longValueExact();
          amounts[m.line()] = m.amountCents();
        }
      }
    }
    return new Work(index, on, dueOn(p, on), amount, amounts, changed);
  }

  /** The date the occurrence on a rule date is due: the rule date, or the date it was moved to. */
  public static LocalDate dueOn(Plan p, LocalDate on) {
    Change c = p.changes().get(on);
    return c != null && c.movedToOn() != null ? c.movedToOn() : on;
  }

  /**
   * Whether every statement that the occurrence on a rule date pays the balance of has closed, so
   * that its charges are all booked by {@code today}. Always true once the occurrence is due.
   */
  public static boolean statementsClosed(Plan p, LocalDate on, LocalDate today) {
    Change c = p.changes().get(on);
    // A changed amount is paid as it is, whatever the statement comes to.
    return (c != null && c.amountCents() != null)
        || p.cardPayments().stream()
            .allMatch(pay -> closingBefore(dueOn(p, on), pay.statementDay()).isBefore(today));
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

  /** The plan's occurrences change the balance of one of the accounts. */
  private static boolean moves(Plan p, Set<Long> accounts) {
    if (p.accountId() != null && accounts.contains(p.accountId())) {
      return true;
    }
    for (Line l : p.lines()) {
      if (l.transferAccountId() != null && accounts.contains(l.transferAccountId())) {
        return true;
      }
    }
    return false;
  }

  /**
   * Works out loan and card payments in due-date order. A loan payment uses the booked balance
   * before its due date plus the projected movements into its loan before that date; every
   * occurrence that can be entered and transfers into a loan account then adds its movement there.
   * A card payment uses the card's booked and projected movements ({@link CardAccount}).
   */
  private static void workOut(
      List<Plan> plans, List<List<Work>> work, BookedBalance booked, LocalDate today) {
    Set<Long> loanAccounts = new HashSet<>();
    for (Plan p : plans) {
      if (p.loan() != null) {
        loanAccounts.add(p.loan().accountId());
      }
    }
    List<Work> all = new ArrayList<>();
    work.forEach(all::addAll);
    Map<Long, CardAccount> cards = cards(plans, all, booked);
    if (loanAccounts.isEmpty() && cards.isEmpty()) {
      return;
    }
    // Every amount already known is added to the cards first: an overdue payment counts credits due
    // after it, up to today.
    for (Work w : all) {
      moveCards(plans.get(w.plan), w, cards, false);
    }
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
      if (paysCards(p, w)) {
        payCards(p, w, cards, today);
        moveCards(p, w, cards, true);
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

  // ---- card payments --------------------------------------------------------------------------

  /**
   * The plan has an occurrence to come that pays the card: one worked out, or one whose amount the
   * user changed that still puts money into the card.
   */
  public static boolean paysCard(Plan p, long cardId) {
    for (CardPayment c : p.cardPayments()) {
      if (c.accountId() != cardId) {
        continue;
      }
      Iterator<LocalDate> dates = comingDates(p);
      while (dates.hasNext()) {
        Work w = at(p, 0, dates.next());
        if (w != null
            && (!w.amountChanged || Long.signum(w.amounts[c.line()]) == (c.fromCard() ? 1 : -1))) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The plan's first occurrence, by due date, that pays a card and is due after {@code after} and
   * on or before {@code until}; null when there is none. One whose amount the user changed to take
   * money out of the card does not pay it.
   *
   * @param line the index of the transfer line that pays the card
   * @param fromCard the schedule is the card's own
   */
  public static Occurrence firstPayment(
      Plan p, int line, boolean fromCard, LocalDate after, LocalDate until) {
    return upTo(p, 0, until).stream()
        .filter(w -> w.due.isAfter(after))
        .filter(w -> !w.amountChanged || Long.signum(w.amounts[line]) != (fromCard ? -1 : 1))
        .min(Comparator.comparing((Work w) -> w.due).thenComparing(w -> w.on))
        .map(Work::done)
        .orElse(null);
  }

  /** The occurrence's amount is worked out from the statement of a card it pays. */
  private static boolean paysCards(Plan p, Work w) {
    return !p.cardPayments().isEmpty() && !w.amountChanged;
  }

  /** The cards the occurrences pay, each read from the closing date of its first payment. */
  private static Map<Long, CardAccount> cards(
      List<Plan> plans, List<Work> work, BookedBalance booked) {
    Map<Long, LocalDate> firstClosing = new HashMap<>();
    for (Work w : work) {
      Plan p = plans.get(w.plan);
      if (paysCards(p, w)) {
        for (CardPayment c : p.cardPayments()) {
          firstClosing.merge(
              c.accountId(),
              closingBefore(w.due, c.statementDay()),
              (a, b) -> a.isBefore(b) ? a : b);
        }
      }
    }
    Map<Long, CardAccount> out = new HashMap<>();
    firstClosing.forEach(
        (account, closing) -> {
          LocalDate after = closing.plusDays(1);
          CardAccount card = new CardAccount(BigInteger.valueOf(booked.before(account, after)));
          booked
              .from(account, after)
              .forEach(m -> card.addBooked(m.on(), BigInteger.valueOf(m.amountCents())));
          out.put(account, card);
        });
    return out;
  }

  /**
   * Adds the occurrence's movements to the cards it moves, as its own account or by a transfer:
   * those a card payment works out ({@code workedOut}; its card lines, and its total), or the
   * others, known from the start. Lines that do not add up count too, as the forecast shows them on
   * the card's line.
   */
  private static void moveCards(Plan p, Work w, Map<Long, CardAccount> cards, boolean workedOut) {
    boolean pays = paysCards(p, w);
    CardAccount own = p.accountId() == null ? null : cards.get(p.accountId());
    if (own != null && pays == workedOut) {
      own.add(w.due, BigInteger.valueOf(w.amount));
    }
    for (int k = 0; k < w.amounts.length; k++) {
      int index = k;
      if ((pays && p.cardPayments().stream().anyMatch(c -> c.line() == index)) != workedOut) {
        continue;
      }
      Line line = p.lines().get(k);
      CardAccount card =
          line.movesMoney() && line.transferAccountId() != null
              ? cards.get(line.transferAccountId())
              : null;
      if (card != null) {
        // The card receives the other side of the line.
        card.add(w.due, BigInteger.valueOf(w.amounts[k]).negate());
      }
    }
  }

  /** Sets the occurrence's card lines, and with them its amount, to what each card is owed. */
  private static void payCards(Plan p, Work w, Map<Long, CardAccount> cards, LocalDate today) {
    LocalDate creditedTo = w.due.isBefore(today) ? today : w.due;
    BigInteger total = BigInteger.valueOf(w.amount);
    for (CardPayment c : p.cardPayments()) {
      LocalDate closing = closingBefore(w.due, c.statementDay());
      LocalDate nextClosing = closingIn(YearMonth.from(closing).plusMonths(1), c.statementDay());
      BigInteger owed =
          cards
              .get(c.accountId())
              .owed(
                  closing, creditedTo, nextClosing.isAfter(creditedTo) ? nextClosing : creditedTo);
      BigInteger line = c.fromCard() ? owed : owed.negate();
      total = total.add(line).subtract(BigInteger.valueOf(w.amounts[c.line()]));
      w.amounts[c.line()] = line.longValueExact();
    }
    w.amount = total.longValueExact();
  }

  /**
   * The latest date a statement closes before {@code on}. A month shorter than the closing day
   * closes on its last day, as does every month for -1.
   */
  static LocalDate closingBefore(LocalDate on, int statementDay) {
    LocalDate closing = closingIn(YearMonth.from(on), statementDay);
    return closing.isBefore(on)
        ? closing
        : closingIn(YearMonth.from(on).minusMonths(1), statementDay);
  }

  private static LocalDate closingIn(YearMonth month, int statementDay) {
    int last = month.lengthOfMonth();
    return month.atDay(statementDay == -1 ? last : Math.min(statementDay, last));
  }

  /**
   * A card's movements, booked and projected. Payments must be asked for in due-date order, so that
   * closing dates never go back. Exact: the totals need not fit in a long.
   */
  private static final class CardAccount {
    private BigInteger balance;
    private final TreeMap<LocalDate, BigInteger> toCome = new TreeMap<>();
    private final TreeMap<LocalDate, BigInteger> credits = new TreeMap<>();
    private final TreeMap<LocalDate, BigInteger> bookedCredits = new TreeMap<>();

    /**
     * @param balance the booked balance before the movements that are added
     */
    CardAccount(BigInteger balance) {
      this.balance = balance;
    }

    /** Adds a projected movement. */
    void add(LocalDate on, BigInteger amount) {
      add(on, amount, credits);
    }

    void addBooked(LocalDate on, BigInteger amount) {
      add(on, amount, bookedCredits);
    }

    private void add(LocalDate on, BigInteger amount, TreeMap<LocalDate, BigInteger> to) {
      toCome.merge(on, amount, BigInteger::add);
      if (amount.signum() > 0) {
        to.merge(on, amount, BigInteger::add);
      }
    }

    /**
     * The debt at the end of {@code closing} less the credits after it: the projected ones to
     * {@code creditedTo}, and the booked ones to {@code bookedTo}.
     */
    BigInteger owed(LocalDate closing, LocalDate creditedTo, LocalDate bookedTo) {
      while (!toCome.isEmpty() && !toCome.firstKey().isAfter(closing)) {
        balance = balance.add(toCome.pollFirstEntry().getValue());
      }
      BigInteger owed = balance.negate();
      for (BigInteger credit : credits.subMap(closing, false, creditedTo, true).values()) {
        owed = owed.subtract(credit);
      }
      for (BigInteger credit : bookedCredits.subMap(closing, false, bookedTo, true).values()) {
        owed = owed.subtract(credit);
      }
      return owed.max(BigInteger.ZERO);
    }
  }
}
