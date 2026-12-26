package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN_RATE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.ScheduleStore;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.imports.StagedPlanning.Schedule;
import io.github.seud0nym.moneyredux.server.imports.StagedPlanning.ScheduleSplit;
import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Loans and their rates, then schedules and their lines, then the links from entered bill payments
 * to the schedule occurrence they paid (docs/schema-design.md, 3.2, 3.4, 3.6 and 6.1), then the
 * schedule checks of 6.2: the next bill of every active schedule, as the bills page works it out
 * ({@link ScheduleStore}, {@link Occurrences}), has staging's date, amount and lines; for a loan
 * payment that is the principal and interest staging computed.
 */
final class PlanWriter {

  private final Ctx c;
  private final Staged s;
  private final StagedPlanning p;
  private final Map<Long, Long> accounts;
  private final Map<Long, Long> payees;
  private final Map<Long, Long> categories;
  private final Map<Long, Long> txns;

  /** The loan each worked-out payment schedule pays, by staged schedule id. */
  private final Map<Long, StagedPlanning.Loan> loanPayments = new HashMap<>();

  private final Map<Long, Long> schedules = new HashMap<>();
  private long loanRates;

  PlanWriter(
      Ctx c,
      Staged s,
      Map<Long, Long> accounts,
      Map<Long, Long> payees,
      Map<Long, Long> categories,
      Map<Long, Long> txns) {
    this.c = c;
    this.s = s;
    this.p = s.planning();
    this.accounts = accounts;
    this.payees = payees;
    this.categories = categories;
    this.txns = txns;
  }

  void write() {
    loans();
    schedules();
    links();
  }

  // Loans ----------------------------------------------------------------------------------------

  /**
   * One loan row per staged loan, and one rate from the account's opening date. The interest rule
   * comes from the loan's payment schedule: the one active schedule with a line that transfers to
   * the loan and a line in its interest category. Monthly x 1 is {@code monthly_rate}, weekly x n
   * {@code daily_365}; anything else, no such schedule, more than one, or no rate is {@code
   * manual}, and the schedule's lines are kept as staged. So is a payment that staging did not work
   * out itself (its amount method is not {@code loan}): its lines are Money's own, which the app's
   * figures would not match. And so is a loan whose next payment is due by the day it was opened:
   * staging counts the opening debt in the balance before that day, and the app does not.
   */
  private void loans() {
    Map<Long, List<ScheduleSplit>> lines = linesBySchedule();
    Map<Long, String> openedOn = new HashMap<>();
    for (Staged.Account a : s.accounts()) {
      openedOn.put(a.id(), a.openedOn());
    }
    Set<Long> loanAccounts = new HashSet<>();
    p.loans().forEach(l -> loanAccounts.add(l.accountId()));
    for (StagedPlanning.Loan loan : p.loans()) {
      List<Schedule> payments = new ArrayList<>();
      for (Schedule sc : p.schedules()) {
        if (sc.active() && pays(lines.getOrDefault(sc.id(), List.of()), loan, loanAccounts)) {
          payments.add(sc);
        }
      }
      String rule = "manual";
      if (payments.size() == 1
          && loan.annualRateE6() != null
          && "loan".equals(payments.get(0).amountMethod())
          && payments.get(0).nextDueOn().compareTo(openedOn.get(loan.accountId())) > 0) {
        Schedule sc = payments.get(0);
        if ("monthly".equals(sc.frequency()) && sc.intervalCount() == 1) {
          rule = "monthly_rate";
        } else if ("weekly".equals(sc.frequency())) {
          rule = "daily_365";
        }
        if (!"manual".equals(rule)) {
          loanPayments.put(sc.id(), loan);
        }
      }
      if ("manual".equals(rule)) {
        c.add(ImportCount.LOAN_INTEREST_MANUAL);
      }
      long account = accounts.get(loan.accountId());
      c.db
          .insertInto(LOAN)
          .set(LOAN.ACCOUNT_ID, account)
          .set(LOAN.PAYMENT_CENTS, loan.paymentCents())
          .set(LOAN.PAYMENT_COUNT, loan.paymentCount())
          .set(LOAN.BALLOON_CENTS, loan.balloonCents())
          .set(LOAN.INTEREST_RULE, rule)
          .set(LOAN.INTEREST_CATEGORY_ID, category(loan.interestCategoryId(), loan.accountId()))
          .execute();
      c.add(ImportCount.LOAN);
      if (loan.annualRateE6() != null) {
        c.db
            .insertInto(LOAN_RATE)
            .set(LOAN_RATE.ACCOUNT_ID, account)
            .set(LOAN_RATE.EFFECTIVE_ON, openedOn.get(loan.accountId()))
            .set(LOAN_RATE.ANNUAL_RATE_E6, loan.annualRateE6())
            .execute();
        loanRates++;
        c.add(ImportCount.LOAN_RATE);
      }
    }
  }

  /**
   * The lines are a payment of the loan: they transfer to it and to no other loan, and exactly one
   * is in its interest category (with two, which one holds the interest is not known).
   */
  private static boolean pays(
      List<ScheduleSplit> lines, StagedPlanning.Loan loan, Set<Long> loanAccounts) {
    Set<Long> paid = new HashSet<>();
    long interest = 0;
    for (ScheduleSplit l : lines) {
      if (l.transferAccountId() != null && loanAccounts.contains(l.transferAccountId())) {
        paid.add(l.transferAccountId());
      }
      if (l.categoryId() != null && l.categoryId().equals(loan.interestCategoryId())) {
        interest++;
      }
    }
    return paid.equals(Set.of(loan.accountId())) && interest == 1;
  }

  /** The app category of a staged one; a staged category that was not imported stops. */
  private Long category(Long stagedId, long mnyId) {
    if (stagedId == null) {
      return null;
    }
    Long id = categories.get(stagedId);
    if (id == null) {
      throw Ctx.stop(Reason.CATEGORY_SKIPPED_IN_USE, mnyId);
    }
    return id;
  }

  // Schedules ------------------------------------------------------------------------------------

  private Map<Long, List<ScheduleSplit>> linesBySchedule() {
    Map<Long, List<ScheduleSplit>> lines = new HashMap<>();
    for (ScheduleSplit line : p.scheduleSplits()) {
      lines.computeIfAbsent(line.scheduleId(), k -> new ArrayList<>()).add(line);
    }
    return lines;
  }

  private void schedules() {
    Map<Long, List<ScheduleSplit>> lines = linesBySchedule();
    for (Schedule sc : p.schedules()) {
      if (sc.occurrencesDone() < 0) {
        throw Ctx.stop(Reason.SCHEDULE_OCCURRENCES_NEGATIVE, sc.id());
      }
      Long payee = null;
      if (sc.payeeId() != null) {
        payee = payees.get(sc.payeeId());
        if (payee == null) {
          // Only a name variation is not a payee of its own.
          throw Ctx.stop(Reason.PAYEE_ALIAS_IN_USE, sc.id());
        }
      }
      StagedPlanning.Loan loan = loanPayments.get(sc.id());
      String method = amountMethod(sc, loan != null);
      long id =
          c.db
              .insertInto(SCHEDULE)
              .set(SCHEDULE.UID, Uid.next())
              .set(
                  SCHEDULE.ACCOUNT_ID, sc.accountId() == null ? null : accounts.get(sc.accountId()))
              .set(SCHEDULE.PAYEE_ID, payee)
              .set(SCHEDULE.MEMO, sc.memo())
              .set(SCHEDULE.AMOUNT_CENTS, sc.amountCents())
              .set(SCHEDULE.AMOUNT_METHOD, method)
              .set(SCHEDULE.ESTIMATE_COUNT, "average".equals(method) ? sc.estimateCount() : null)
              .set(SCHEDULE.FREQUENCY, sc.frequency())
              .set(SCHEDULE.INTERVAL_COUNT, sc.intervalCount())
              .set(SCHEDULE.MONTH_DAY, sc.monthDay())
              .set(SCHEDULE.MONTH_DAY_2, sc.monthDay2())
              .set(SCHEDULE.START_ON, sc.startOn())
              .set(SCHEDULE.NEXT_DUE_ON, sc.nextDueOn())
              .set(SCHEDULE.END_ON, sc.endOn())
              .set(SCHEDULE.MAX_OCCURRENCES, sc.maxOccurrences())
              .set(SCHEDULE.OCCURRENCES_DONE, sc.occurrencesDone())
              .set(SCHEDULE.AUTO_ENTER, sc.autoEnter() ? 1L : 0L)
              .set(
                  SCHEDULE.AUTO_ENTER_DAYS,
                  Math.min(sc.autoEnterDays(), ScheduleStore.MAX_AUTO_ENTER_DAYS))
              .set(SCHEDULE.IS_ACTIVE, sc.active() ? 1L : 0L)
              .set(SCHEDULE.MNY_ID, sc.id())
              .returning(SCHEDULE.ID)
              .fetchOne(SCHEDULE.ID);
      schedules.put(sc.id(), id);
      c.add(ImportCount.SCHEDULE);
      if (sc.autoEnterDays() > ScheduleStore.MAX_AUTO_ENTER_DAYS) {
        c.add(ImportCount.SCHEDULE_DAYS_EARLY_REDUCED);
      }
      if (loan != null) {
        c.add(ImportCount.SCHEDULE_LOAN_PAYMENT);
      }
      scheduleLines(sc, id, lines.getOrDefault(sc.id(), List.of()), loan);
    }
  }

  /**
   * Staging's amount method, except for loans: a payment the app works out (its loan's rule is not
   * {@code manual}) is {@code loan}; one staging worked out but whose loan the app leaves {@code
   * manual} is {@code fixed}, keeping staging's lines, counted. The app's current figure for {@code
   * average} and {@code card_spending} is {@code amount_cents}, as staged.
   */
  private String amountMethod(Schedule sc, boolean loanPayment) {
    if (loanPayment) {
      return "loan";
    }
    if ("loan".equals(sc.amountMethod())) {
      c.add(ImportCount.SCHEDULE_LOAN_METHOD_FIXED);
      return "fixed";
    }
    return sc.amountMethod();
  }

  /**
   * The schedule and occurrence each entered bill payment paid. A link without an occurrence date
   * (Money's occurrence number gave none) or to a schedule not imported is dropped, counted: the
   * app needs both, and the posted date is not necessarily the occurrence paid.
   */
  private void links() {
    for (Staged.Txn t : s.txns()) {
      if (t.scheduleId() == null) {
        continue;
      }
      Long schedule = schedules.get(t.scheduleId());
      if (schedule == null) {
        c.add(ImportCount.SCHEDULE_LINK_SCHEDULE_SKIPPED);
        continue;
      }
      if (t.scheduleOccurrenceOn() == null) {
        c.add(ImportCount.SCHEDULE_LINK_NO_OCCURRENCE);
        continue;
      }
      c.db
          .update(TXN)
          .set(TXN.SCHEDULE_OCCURRENCE_ON, t.scheduleOccurrenceOn())
          .set(TXN.SCHEDULE_ID, schedule)
          .where(TXN.ID.eq(txns.get(t.id())))
          .execute();
      c.add(ImportCount.SCHEDULE_LINK);
    }
  }

  /**
   * The staged lines, each with the account it transfers to. The other account of a schedule that
   * is a transfer as a whole goes on its one uncategorised line, or on a line synthesised for the
   * whole amount when there are none.
   *
   * @param loan the loan the schedule is the worked-out payment of, or null: the first line that
   *     transfers to it is the principal, and the line in its interest category the interest
   */
  private void scheduleLines(
      Schedule sc, long scheduleId, List<ScheduleSplit> staged, StagedPlanning.Loan loan) {
    Long transferTo = sc.transferAccountId() == null ? null : accounts.get(sc.transferAccountId());
    Long transferLine = null;
    if (transferTo != null) {
      List<ScheduleSplit> open =
          staged.stream()
              .filter(l -> l.categoryId() == null && l.transferAccountId() == null)
              .toList();
      if (staged.isEmpty()) {
        insertLine(scheduleId, 0, sc.amountCents(), null, transferTo, null, null);
        c.add(ImportCount.SCHEDULE_TRANSFER_SPLIT_SYNTHESISED);
        c.add(ImportCount.SCHEDULE_SPLIT);
        return;
      }
      if (open.size() != 1) {
        throw Ctx.stop(Reason.SCHEDULE_TRANSFER_LINE, sc.id());
      }
      transferLine = open.get(0).splitNo();
    }
    boolean principal = false;
    for (ScheduleSplit line : staged) {
      if (line.transferAccountId() != null && line.categoryId() != null) {
        throw Ctx.stop(Reason.SCHEDULE_TRANSFER_LINE, sc.id());
      }
      Long to = line.transferAccountId() == null ? null : accounts.get(line.transferAccountId());
      if (transferLine != null && transferLine == line.splitNo()) {
        to = transferTo;
      }
      String part = null;
      if (loan != null
          && !principal
          && Objects.equals(line.transferAccountId(), loan.accountId())) {
        part = "principal";
        principal = true;
      } else if (loan != null && Objects.equals(line.categoryId(), loan.interestCategoryId())) {
        part = "interest";
      }
      insertLine(
          scheduleId,
          line.splitNo(),
          line.amountCents(),
          category(line.categoryId(), sc.id()),
          to,
          part,
          line.memo());
      c.add(ImportCount.SCHEDULE_SPLIT);
    }
  }

  private void insertLine(
      long scheduleId,
      long lineNo,
      long amount,
      Long categoryId,
      Long transferAccountId,
      String loanPart,
      String memo) {
    c.db
        .insertInto(SCHEDULE_SPLIT)
        .set(SCHEDULE_SPLIT.UID, Uid.next())
        .set(SCHEDULE_SPLIT.SCHEDULE_ID, scheduleId)
        .set(SCHEDULE_SPLIT.LINE_NO, lineNo)
        .set(SCHEDULE_SPLIT.AMOUNT_CENTS, amount)
        .set(SCHEDULE_SPLIT.CATEGORY_ID, categoryId)
        .set(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID, transferAccountId)
        .set(SCHEDULE_SPLIT.LOAN_PART, loanPart)
        .set(SCHEDULE_SPLIT.MEMO, memo)
        .execute();
  }

  // Checks (design 6.2) --------------------------------------------------------------------------

  boolean counts() {
    return c.same(
            LOAN,
            p.loans().size(),
            c.db.fetchCount(
                LOAN.join(ACCOUNT).on(ACCOUNT.ID.eq(LOAN.ACCOUNT_ID)), ACCOUNT.MNY_ID.isNotNull()))
        & c.same(
            LOAN_RATE,
            loanRates,
            c.db.fetchCount(
                LOAN_RATE.join(ACCOUNT).on(ACCOUNT.ID.eq(LOAN_RATE.ACCOUNT_ID)),
                ACCOUNT.MNY_ID.isNotNull()))
        & c.same(
            SCHEDULE, p.schedules().size(), c.db.fetchCount(SCHEDULE, SCHEDULE.MNY_ID.isNotNull()))
        & c.same(
            SCHEDULE_SPLIT,
            p.scheduleSplits().size() + c.count(ImportCount.SCHEDULE_TRANSFER_SPLIT_SYNTHESISED),
            c.db.fetchCount(
                SCHEDULE_SPLIT.join(SCHEDULE).on(SCHEDULE.ID.eq(SCHEDULE_SPLIT.SCHEDULE_ID)),
                SCHEDULE.MNY_ID.isNotNull()))
        & c.same(
            TXN,
            s.txns().stream().filter(t -> t.scheduleId() != null).count()
                - c.count(ImportCount.SCHEDULE_LINK_SCHEDULE_SKIPPED)
                - c.count(ImportCount.SCHEDULE_LINK_NO_OCCURRENCE),
            c.db.fetchCount(TXN, TXN.IMPORT_RUN_ID.eq(c.runId).and(TXN.SCHEDULE_ID.isNotNull())));
  }

  /**
   * The next bill of every active schedule, read back and worked out as the bills page does it, is
   * staging's: due on {@code next_due_on}, for {@code amount_cents}, with staging's line amounts
   * (one line of the whole amount when staging has none). For a loan payment the lines are worked
   * out from the loan's booked balance before the due date, as staging computed them. For an {@code
   * average} or {@code card_spending} schedule the app's figure is the stored {@code amount_cents}.
   */
  void checkNextBills() {
    Map<Long, Schedule> byAppId = new HashMap<>();
    for (Schedule sc : p.schedules()) {
      byAppId.put(schedules.get(sc.id()), sc);
    }
    Map<Long, List<Long>> stagedLines = new HashMap<>();
    for (ScheduleSplit line : p.scheduleSplits()) {
      stagedLines
          .computeIfAbsent(line.scheduleId(), k -> new ArrayList<>())
          .add(line.amountCents());
    }
    List<ScheduleStore.Loaded> loaded = ScheduleStore.active(c.db);
    Occurrences.BookedBalance booked = ScheduleStore.booked(c.db);
    long wrong = 0;
    Long first = null;
    long checked = 0;
    for (ScheduleStore.Loaded l : loaded) {
      Schedule sc = byAppId.get(l.id());
      if (sc == null) {
        continue;
      }
      checked++;
      List<Long> lines = stagedLines.getOrDefault(sc.id(), List.of(sc.amountCents()));
      Iterator<LocalDate> dates = Occurrences.ruleDates(l.plan());
      LocalDate next = dates.hasNext() ? dates.next() : null;
      Occurrences.Occurrence o =
          next == null ? null : Occurrences.entry(l.plan(), next, booked, LocalDate.MIN);
      if (o == null && ended(sc)) {
        // Staging marks a schedule ended only once its end date is past; the app ends it sooner.
        c.add(ImportCount.SCHEDULE_ENDED);
        continue;
      }
      boolean ok =
          o != null
              && o.dueOn().toString().equals(sc.nextDueOn())
              && o.amountCents() == sc.amountCents()
              && o.linesMatch()
              && o.lineAmounts().equals(lines);
      if (!ok) {
        wrong++;
        first = first == null ? sc.id() : first;
      }
    }
    long active = p.schedules().stream().filter(Schedule::active).count();
    if (checked != active) {
      wrong += Math.abs(active - checked);
    }
    if (wrong > 0) {
      throw c.checkFailed("schedule", wrong, first, Reason.SCHEDULE_MISMATCH);
    }
  }

  /** Its next date is past its end date, or all its occurrences are done. */
  private static boolean ended(Schedule sc) {
    return (sc.endOn() != null
            && sc.nextDueOn() != null
            && sc.nextDueOn().compareTo(sc.endOn()) > 0)
        || (sc.maxOccurrences() != null && sc.occurrencesDone() >= sc.maxOccurrences());
  }
}
