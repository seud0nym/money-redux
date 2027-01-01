package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.websocket.WsContext;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The windows that show one book, by their WebSockets, and all that is pushed to them: the book's
 * state, its import's progress and the changes to its data. No other book's windows are here, so
 * none gets news of it, nor does a window of someone who may no longer open the book, or who had it
 * open to make it when someone else did: each is closed before anything is sent.
 */
final class BookWindows {

  /** The WebSocket's close code when whoever opened it may not open the book (any more). */
  static final int SOCKET_BOOK_GONE = 4404;

  private final String id;
  private final Log log;
  private final Clock clock;
  private final AutoEnter autoEnter;
  private final Predicate<String> isOpenTo;
  private final Set<WsContext> sockets = ConcurrentHashMap.newKeySet();
  private final Object messages = new Object();

  /**
   * Under {@code messages}: counts the changes to the book's data ({@link ChangeNumberMessage}).
   */
  private long changeNumber;

  /**
   * Under {@code messages}: the requests that are changing the book now. No window is told the
   * number while there are any: one that connects after such a request has committed, and before it
   * ends, would be given the old number and never learn that it missed the change.
   */
  private int writing;

  /**
   * The state last sent, under {@code messages}: what a new window is sent first, and whether an
   * import's news may go out. Those two read it here, never from the holder: an import's news comes
   * from its worker, which a lock waits for while it holds the book's write lock.
   */
  private BookStatus shown;

  /** Under {@code messages}: the holder whose news the windows are told. */
  private BookHolder followed;

  /**
   * @param id the book's
   * @param shown its state before {@link #follow}
   * @param isOpenTo whether a person ({@link UserAccounts.User#person}; null in standalone) may
   *     open the book; asked under this class's lock, so it must not wait for the book
   */
  BookWindows(String id, BookStatus shown, Clock clock, Log log, Predicate<String> isOpenTo) {
    this.isOpenTo = isOpenTo;
    this.id = id;
    this.shown = shown;
    this.log = log;
    // Null only where a test builds the app and makes no request.
    this.clock = Objects.requireNonNullElseGet(clock, Clock::systemDefaultZone);
    this.autoEnter = new AutoEnter(clock, log, this::tell);
    this.changeNumber = System.currentTimeMillis();
  }

  /**
   * Tells the windows of the book's state now, and of what happens to it from now on. Nothing more
   * is heard of the holder followed before: a request may still be about to tell of its change to
   * it, which by now would say that the book is closed.
   */
  void follow(BookHolder holder) {
    synchronized (messages) {
      followed = holder;
    }
    // Each book message is the state as it is when sent, under one monitor with a new window's
    // first message: whichever order they race in, the last a window gets is the current state.
    holder.onChange(_ -> sendState(holder));
    if (holder.importsEnabled()) {
      holder.onImportChange(status -> importChanged(holder, status));
    }
    sendState(holder);
  }

  private void sendState(BookHolder holder) {
    synchronized (messages) {
      if (holder != followed) {
        return;
      }
      shown = holder.status();
      send(BookHandler.BookMessage.of(id, shown), Code.IMPORT_PROGRESS_FAILED);
      sendNumber();
    }
  }

  private void importChanged(BookHolder holder, ImportStatus status) {
    boolean done = ImportStatus.DONE.equals(status.state());
    if (done) {
      // The import brought Money's bills. Before the windows are told, as they then read again.
      autoEnter.askAgain();
    }
    // Only while the book is open, or while an import is making it (its news is then states and
    // codes only): news of an import that ends as the book locks would put book data in windows
    // that show the unlock screen.
    synchronized (messages) {
      if (done) {
        changeNumber++;
      }
      if (holder != followed
          || (shown.state() != BookState.UNLOCKED && shown.state() != BookState.NO_BOOK)) {
        return;
      }
      send(ImportHandler.ImportMessage.of(status), Code.IMPORT_PROGRESS_FAILED);
      if (shown.newBook() && done) {
        // The import made the book row. Not from the holder: see above.
        shown = shown.named();
        send(BookHandler.BookMessage.of(id, shown), Code.IMPORT_PROGRESS_FAILED);
      }
      if (done) {
        sendNumber();
      }
    }
  }

  /**
   * Runs a request that may change the book's data, and then counts it as a change, also when it
   * was refused: a window that reads again for nothing does no harm.
   */
  void writing(Write write) throws Exception {
    synchronized (messages) {
      writing++;
    }
    try {
      write.run();
    } finally {
      synchronized (messages) {
        writing--;
        changeNumber++;
        sendNumber();
      }
    }
  }

  /** What {@link #writing} runs. */
  interface Write {
    void run() throws Exception;
  }

  /** Under {@code messages}. */
  private ChangeNumberMessage numberMessage() {
    return ChangeNumberMessage.of(changeNumber, LocalDate.now(clock));
  }

  /** Under {@code messages}. */
  private void sendNumber() {
    if (writing == 0 && shown.state() == BookState.UNLOCKED) {
      send(numberMessage(), Code.CHANGE_BROADCAST_FAILED);
    }
  }

  /** A request changed the book's data, and has committed it. */
  void changed(ChangeMessage message) {
    // A bill made automatic or due, or an account opened again, may now be entered.
    if (ChangeMessage.SCHEDULE.equals(message.entity())
        || ChangeMessage.ACCOUNT.equals(message.entity())) {
      autoEnter.askAgain();
    }
    tell(message);
  }

  /**
   * A data change goes out only while the book is open, as an import's news does: a window that
   * shows the unlock screen holds no book data to refresh.
   */
  private void tell(ChangeMessage message) {
    synchronized (messages) {
      changeNumber++;
      if (shown.state() == BookState.UNLOCKED) {
        send(message, Code.CHANGE_BROADCAST_FAILED);
        sendNumber();
      }
    }
  }

  /** Before a book route runs, with the book held open: enters the automatic bills that are due. */
  void beforeRequest(Book book, ImportService imports) {
    autoEnter.beforeRequest(book, imports);
  }

  /** The state the windows were last told. */
  BookStatus shown() {
    synchronized (messages) {
      return shown;
    }
  }

  void add(WsContext ctx) {
    synchronized (messages) {
      if (!isOpenTo.test(SignIn.person(ctx))) {
        // Taken off the book's list since the upgrade was let through.
        closeGone(ctx);
        return;
      }
      // The state only: while locked, no book data goes over the socket. Before the window is one
      // of those told anything else, so it comes first.
      try {
        ctx.send(BookHandler.BookMessage.of(id, shown));
        // While a request is writing, the number follows when it ends.
        if (writing == 0 && shown.state() == BookState.UNLOCKED) {
          ctx.send(numberMessage());
        }
      } catch (RuntimeException e) {
        log.event(Code.IMPORT_PROGRESS_FAILED).with(Field.EXCEPTION, e).emit();
      }
      sockets.add(ctx);
    }
  }

  void remove(WsContext ctx) {
    sockets.remove(ctx);
  }

  /** Closes the windows of whoever may not open the book any more. */
  void closeOthers() {
    // Under the monitor of add, so that no window that passed its check a moment ago is missed.
    synchronized (messages) {
      for (WsContext ctx : sockets) {
        if (!isOpenTo.test(SignIn.person(ctx))) {
          sockets.remove(ctx);
          closeGone(ctx);
        }
      }
    }
  }

  private void closeGone(WsContext ctx) {
    try {
      ctx.closeSession(SOCKET_BOOK_GONE, "");
    } catch (RuntimeException e) {
      log.event(Code.BOOKS_SOCKET_CLOSE_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** Under {@code messages}: to every window of someone who may still open the book. */
  private void send(Object message, Code failed) {
    closeOthers();
    broadcast(sockets, message, log, failed);
  }

  /**
   * Sends {@code message} to every one of {@code sockets}; one that cannot be reached is dropped,
   * and logged under {@code failed}.
   */
  static void broadcast(Set<WsContext> sockets, Object message, Log log, Code failed) {
    for (WsContext ctx : sockets) {
      try {
        ctx.send(message);
      } catch (RuntimeException e) {
        sockets.remove(ctx);
        log.event(failed).with(Field.EXCEPTION, e).emit();
      }
    }
  }
}
