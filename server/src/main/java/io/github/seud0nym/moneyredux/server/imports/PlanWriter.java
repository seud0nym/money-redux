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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Loans and their rates, then schedules and their lines, then the links from entered bill payments
 * to the schedule occurrence they paid (docs/schema-design.md, 3.2, 3.4, 3.6 and 6.1), then the
 * schedule checks of 6.2: the next bill of every active schedule, as the bills page works it out
 * ({@link ScheduleStore}, {@link Occurrences}), has staging's date, amount and lines; for a loan
 * payment that is the principal and interest staging computed.
 */
final class PlanWriter {

  /**
   * A loan's interest rule and the one schedule that pays it, or null when no payment is worked
   * out.
   */
  private record LoanPlan(String rule, Long paymentScheduleId) {}

  private final Ctx c;
  private final Staged s;
  private final StagedPlanning p;
  private final Map<Long, Long> accounts;
  private final Map<Long, Long> payees;
  private final Map<Long, Long> categories;
  private final Map<Long, Long> txns;

  private final Map<Long, LoanPlan> loanPlans = new HashMap<>();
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
   * comes from the loan's payment schedule: the one active schedule that transfers into the loan
   * and has a line in its interest category. Monthly x 1 is {@code monthly_rate}, weekly x n {@code
   * daily_365}; anything else, no such schedule, more than one, or no rate is {@code manual}, and
   * the schedule's lines are kept as staged. Staging 7 does not say which loan a loan payment's
   * principal line pays (the line has no transfer account), so on its files every loan is {@code
   * manual} and keeps staging's worked-out lines.
   */
  private void loans() {
    Map<Long, List<ScheduleSplit>> lines = linesBySchedule();
    Map<Long, String> openedOn = new HashMap<>();
    for (Staged.Account a : s.accounts()) {
      openedOn.put(a.id(), a.openedOn());
    }
    for (StagedPlanning.Loan loan : p.loans()) {
      List<Schedule> payments = new ArrayList<>();
      for (Schedule sc : p.schedules()) {
        if (sc.active()
            && Objects.equals(sc.transferAccountId(), loan.accountId())
            && loan.interestCategoryId() != null
            && lines.getOrDefault(sc.id(), List.of()).stream()
                .anyMatch(l -> loan.interestCategoryId().equals(l.categoryId()))) {
          payments.add(sc);
        }
      }
      String rule = "manual";
      Long payment = null;
      if (payments.size() == 1 && loan.annualRateE6() != null) {
        Schedule sc = payments.get(0);
        if ("monthly".equals(sc.frequency()) && sc.intervalCount() == 1) {
          rule = "monthly_rate";
        } else if ("weekly".equals(sc.frequency())) {
          rule = "daily_365";
        }
        payment = "manual".equals(rule) ? null : sc.id();
      }
      if (payment == null) {
        c.add(ImportCount.LOAN_INTEREST_MANUAL);
      }
      loanPlans.put(loan.accountId(), new LoanPlan(rule, payment));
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
      LoanPlan loan = sc.transferAccountId() == null ? null : loanPlans.get(sc.transferAccountId());
      boolean loanPayment = loan != null && Objects.equals(loan.paymentScheduleId(), sc.id());
      String method = amountMethod(sc, loanPayment);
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
              .set(SCHEDULE.IS_ACTIVE, sc.active() ? 1L : 0L)
              .set(SCHEDULE.MNY_ID, sc.id())
              .returning(SCHEDULE.ID)
              .fetchOne(SCHEDULE.ID);
      schedules.put(sc.id(), id);
      c.add(ImportCount.SCHEDULE);
      if (loanPayment) {
        c.add(ImportCount.SCHEDULE_LOAN_PAYMENT);
      }
      scheduleLines(sc, id, lines.getOrDefault(sc.id(), List.of()), loanPayment);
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
   * The staged lines; a scheduled transfer's other account goes on its one uncategorised line, or
   * on a line synthesised for the whole amount when there are none. A loan payment's transfer line
   * is its principal, and its line in the loan's interest category its interest.
   */
  private void scheduleLines(
      Schedule sc, long scheduleId, List<ScheduleSplit> staged, boolean loanPayment) {
    Long transferTo = sc.transferAccountId() == null ? null : accounts.get(sc.transferAccountId());
    Long transferLine = null;
    if (transferTo != null) {
      List<ScheduleSplit> open = staged.stream().filter(l -> l.categoryId() == null).toList();
      if (staged.isEmpty()) {
        insertLine(
            scheduleId,
            0,
            sc.amountCents(),
            null,
            transferTo,
            loanPayment ? "principal" : null,
            null);
        c.add(ImportCount.SCHEDULE_TRANSFER_SPLIT_SYNTHESISED);
        c.add(ImportCount.SCHEDULE_SPLIT);
        return;
      }
      if (open.size() != 1) {
        throw Ctx.stop(Reason.SCHEDULE_TRANSFER_LINE, sc.id());
      }
      transferLine = open.get(0).splitNo();
    }
    Long interestCategory = null;
    if (loanPayment) {
      for (StagedPlanning.Loan loan : p.loans()) {
        if (loan.accountId() == sc.transferAccountId()) {
          interestCategory = loan.interestCategoryId();
        }
      }
    }
    for (ScheduleSplit line : staged) {
      boolean transfer = transferLine != null && transferLine == line.splitNo();
      String part = null;
      if (loanPayment && transfer) {
        part = "principal";
      } else if (loanPayment
          && interestCategory != null
          && interestCategory.equals(line.categoryId())) {
        part = "interest";
      }
      insertLine(
          scheduleId,
          line.splitNo(),
          line.amountCents(),
          category(line.categoryId(), sc.id()),
          transfer ? transferTo : null,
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
