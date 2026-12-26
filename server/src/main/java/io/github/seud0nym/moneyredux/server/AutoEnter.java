package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_EXCEPTION;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import java.lang.ref.WeakReference;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/**
 * Enters the bills marked to be entered automatically ({@code schedule.auto_enter}) once they fall
 * due, or {@code schedule.auto_enter_days} days before, as Money does when it opens a file. A bill
 * entered early is still dated its due date. One that pays a card's statement balance waits for the
 * statement to close: until then its amount is not known.
 *
 * <p>It runs ahead of a book request, not on a timer: nobody sees the book but through a request,
 * so the first one after the book opens, after an import, on a new day or after a change to a
 * schedule or an account finds the bills already entered. The requests that arrive meanwhile wait
 * for it.
 */
final class AutoEnter {

  /** What a pass covered: the same book, day and number of asks need no other. */
  private record Pass(WeakReference<Book> book, LocalDate day, long asked) {}

  /** An occurrence to enter, the one due first, then the older schedule. */
  private record Due(LocalDate on, long scheduleId, String uid) {}

  /** The bill was changed since it was queued, so nothing was entered. */
  private static final Due NOT_ENTERED = new Due(LocalDate.MIN, 0, "");

  private final Clock clock;
  private final Log log;
  private final Consumer<ChangeMessage> changes;
  private final AtomicLong asks = new AtomicLong();
  private volatile Pass last;

  /**
   * @param changes told of each schedule that had an occurrence entered
   */
  AutoEnter(Clock clock, Log log, Consumer<ChangeMessage> changes) {
    this.clock = clock;
    this.log = log;
    this.changes = changes;
  }

  /** The bills may have changed: look again before the next request. */
  void askAgain() {
    asks.incrementAndGet();
  }

  /**
   * Enters what is due, unless that has been done. While an import runs it does nothing: the import
   * replaces the bills, and asks again when it ends. Call with the book held open. It never throws
   * for a bill that cannot be entered: that one stays listed as overdue.
   */
  void beforeRequest(Book book, ImportService imports) {
    if (isDone(book)) {
      return;
    }
    synchronized (this) {
      if (isDone(book) || isRunning(imports)) {
        return;
      }
      // Read first, so that a change made during the pass asks for another.
      Pass pass = new Pass(new WeakReference<>(book), LocalDate.now(clock), asks.get());
      try {
        if (!enterDue(book.dsl(), pass.day(), imports)) {
          return;
        }
      } catch (RuntimeException e) {
        log.event(Code.BILL_AUTO_ENTER_FAILED).with(Field.EXCEPTION, e).emit();
      }
      // Also after a failure, or every request would repeat it.
      last = pass;
    }
  }

  private boolean isDone(Book book) {
    Pass p = last;
    return p != null
        && p.book().refersTo(book)
        && p.asked() == asks.get()
        && p.day().equals(LocalDate.now(clock));
  }

  private static boolean isRunning(ImportService imports) {
    return imports != null && ImportStatus.RUNNING.equals(imports.status().state());
  }

  /** Returns false when an import started meanwhile, which left bills to enter once it ends. */
  private boolean enterDue(DSLContext dsl, LocalDate today, ImportService imports) {
    // The usual case, without reading every schedule: nothing is to be entered. A moved occurrence
    // can be due before its rule date, so an automatic bill with any change is read too.
    if (!mayBeDue(dsl, today)) {
      return true;
    }
    Set<Long> closed = closedAccounts(dsl);
    PriorityQueue<Due> queue =
        new PriorityQueue<>(Comparator.comparing(Due::on).thenComparingLong(Due::scheduleId));
    for (ScheduleStore.Loaded s : ScheduleStore.active(dsl)) {
      Due next = nextDue(s, closed, today);
      if (next != null) {
        queue.add(next);
      }
    }
    int entered = 0;
    Set<String> changed = new LinkedHashSet<>();
    // By due date over all the bills, not bill by bill: what a loan or card payment comes to
    // depends on what was booked before it.
    while (!queue.isEmpty()) {
      Due due = queue.peek();
      try {
        Due next;
        // An import claims its run under its service's monitor, so none starts during an entry.
        synchronized (imports == null ? this : imports) {
          if (isRunning(imports)) {
            break;
          }
          queue.poll();
          next = dsl.transactionResult(tx -> enterIfStill(tx.dsl(), due, today));
        }
        if (!NOT_ENTERED.equals(next)) {
          entered++;
          changed.add(due.uid());
          if (next != null) {
            queue.add(next);
          }
        }
      } catch (ApiException e) {
        log.event(Code.BILL_AUTO_ENTER_REFUSED).with(Field.ERROR_CODE, e.code()).emit();
      } catch (RuntimeException e) {
        // Its own transaction was rolled back; the other bills are still entered.
        log.event(Code.BILL_AUTO_ENTER_FAILED).with(Field.EXCEPTION, e).emit();
      }
    }
    if (entered > 0) {
      log.event(Code.BILL_AUTO_ENTERED).with(Field.COUNT, entered).emit();
    }
    for (String uid : changed) {
      changes.accept(ChangeMessage.of(ChangeMessage.SCHEDULE, uid, ChangeMessage.UPDATED));
    }
    return queue.isEmpty();
  }

  /**
   * Enters the occurrence, in the transaction given, if the bill is still as it was queued: an edit
   * or an import can have changed it, or closed its account, since.
   *
   * @return the bill's next occurrence to enter, null if there is none yet, or {@link #NOT_ENTERED}
   */
  private static Due enterIfStill(DSLContext dsl, Due due, LocalDate today) {
    BillsHandler.lockForWrite(dsl);
    Set<Long> closed = closedAccounts(dsl);
    if (!due.equals(nextDue(ScheduleStore.byUid(dsl, due.uid()), closed, today))) {
      return NOT_ENTERED;
    }
    BillsHandler.enterNext(dsl, due.uid(), today);
    return nextDue(ScheduleStore.byUid(dsl, due.uid()), closed, today);
  }

  /**
   * The next occurrence, when it is to be entered automatically by today; else null. It is the next
   * by the rule, as for the Enter button, also when it was moved past the one after it.
   */
  private static Due nextDue(ScheduleStore.Loaded s, Set<Long> closed, LocalDate today) {
    // With no account it is a reminder only. Money must not move in a closed account unseen.
    if (s == null || !s.autoEnter() || s.accountId() == null || uses(s, closed)) {
      return null;
    }
    Occurrences.Plan p = s.plan();
    LocalDate on = p.nextDueOn() == null ? null : Occurrences.advance(p).occurrenceOn();
    if (on == null) {
      return null;
    }
    LocalDate due = Occurrences.dueOn(p, on);
    if (due.isAfter(today.plusDays(s.autoEnterDays()))
        || !Occurrences.statementsClosed(p, on, today)) {
      return null;
    }
    return new Due(due, s.id(), s.uid());
  }

  private static boolean mayBeDue(DSLContext dsl, LocalDate today) {
    // The last due date that the bill's days early reach.
    var reach =
        DSL.field(
            "date({0}, '+' || {1} || ' days')",
            String.class, DSL.val(today.toString()), SCHEDULE.AUTO_ENTER_DAYS);
    return dsl.fetchExists(
        SCHEDULE,
        SCHEDULE
            .AUTO_ENTER
            .eq(1L)
            .and(SCHEDULE.IS_ACTIVE.eq(1L))
            .and(SCHEDULE.ACCOUNT_ID.isNotNull())
            .and(
                SCHEDULE
                    .NEXT_DUE_ON
                    .le(reach)
                    .or(
                        DSL.exists(
                            dsl.selectOne()
                                .from(SCHEDULE_EXCEPTION)
                                .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(SCHEDULE.ID))
                                .and(SCHEDULE_EXCEPTION.MOVED_TO_ON.le(reach))))));
  }

  private static Set<Long> closedAccounts(DSLContext dsl) {
    return dsl.select(ACCOUNT.ID)
        .from(ACCOUNT)
        .where(ACCOUNT.CLOSED_ON.isNotNull())
        .fetchSet(ACCOUNT.ID);
  }

  private static boolean uses(ScheduleStore.Loaded s, Set<Long> accounts) {
    return accounts.contains(s.accountId())
        || s.lines().stream()
            .map(ScheduleStore.LineInfo::transferAccountId)
            .filter(Objects::nonNull)
            .anyMatch(accounts::contains);
  }
}
