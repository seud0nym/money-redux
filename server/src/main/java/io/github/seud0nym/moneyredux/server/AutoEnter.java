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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jooq.DSLContext;

/**
 * Enters the bills marked to be entered automatically ({@code schedule.auto_enter}) once they fall
 * due, as Money does when it opens a file.
 *
 * <p>It runs ahead of a book request, not on a timer: nobody sees the book but through a request,
 * so the first one after the book opens, after an import, on a new day or after a change to a
 * schedule or an account finds the bills already entered. The requests that arrive meanwhile wait
 * for it.
 */
final class AutoEnter {

  /** What a pass covered: the same book, day and number of asks need no other. */
  private record Pass(WeakReference<Book> book, LocalDate day, long asked) {}

  /** An occurrence due, the earliest first, then the older schedule. */
  private record Due(LocalDate on, long scheduleId, String uid) {}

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
      if (isDone(book)
          || (imports != null && ImportStatus.RUNNING.equals(imports.status().state()))) {
        return;
      }
      // Read first, so that a change made during the pass asks for another.
      Pass pass = new Pass(new WeakReference<>(book), LocalDate.now(clock), asks.get());
      try {
        enterDue(book.dsl(), pass.day());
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

  private void enterDue(DSLContext dsl, LocalDate today) {
    // The usual case, without reading every schedule: nothing is due. A moved occurrence can be due
    // before its rule date, so an automatic bill with any change is read too.
    if (!mayBeDue(dsl, today)) {
      return;
    }
    Set<Long> closed = new HashSet<>(closedAccounts(dsl));
    PriorityQueue<Due> queue =
        new PriorityQueue<>(Comparator.comparing(Due::on).thenComparingLong(Due::scheduleId));
    for (ScheduleStore.Loaded s : ScheduleStore.active(dsl)) {
      // With no account it is a reminder only. Money must not move in a closed account unseen.
      if (s.autoEnter() && s.accountId() != null && !uses(s, closed)) {
        add(queue, s.id(), s.uid(), nextDue(s.plan()), today);
      }
    }
    int entered = 0;
    Set<String> changed = new LinkedHashSet<>();
    // By due date over all the bills, not bill by bill: what a loan or card payment comes to
    // depends on what was booked before it.
    while (!queue.isEmpty()) {
      Due due = queue.poll();
      try {
        LocalDate next =
            dsl.transactionResult(
                tx -> {
                  BillsHandler.enterNext(tx.dsl(), due.uid(), today);
                  return nextDue(ScheduleStore.byUid(tx.dsl(), due.uid()).plan());
                });
        entered++;
        changed.add(due.uid());
        add(queue, due.scheduleId(), due.uid(), next, today);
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
  }

  private static void add(
      PriorityQueue<Due> queue, long scheduleId, String uid, LocalDate due, LocalDate today) {
    if (due != null && !due.isAfter(today)) {
      queue.add(new Due(due, scheduleId, uid));
    }
  }

  /** When the plan's next occurrence is due; null when it has none. */
  private static LocalDate nextDue(Occurrences.Plan p) {
    LocalDate on = p.nextDueOn() == null ? null : Occurrences.advance(p).occurrenceOn();
    return on == null ? null : Occurrences.dueOn(p, on);
  }

  private static boolean mayBeDue(DSLContext dsl, LocalDate today) {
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
                    .le(today.toString())
                    .or(
                        SCHEDULE.ID.in(
                            dsl.select(SCHEDULE_EXCEPTION.SCHEDULE_ID)
                                .from(SCHEDULE_EXCEPTION)
                                .where(SCHEDULE_EXCEPTION.MOVED_TO_ON.le(today.toString()))))));
  }

  private static List<Long> closedAccounts(DSLContext dsl) {
    return dsl.select(ACCOUNT.ID)
        .from(ACCOUNT)
        .where(ACCOUNT.CLOSED_ON.isNotNull())
        .fetch(ACCOUNT.ID);
  }

  private static boolean uses(ScheduleStore.Loaded s, Set<Long> accounts) {
    return accounts.contains(s.accountId())
        || s.lines().stream()
            .map(ScheduleStore.LineInfo::transferAccountId)
            .filter(Objects::nonNull)
            .anyMatch(accounts::contains);
  }
}
