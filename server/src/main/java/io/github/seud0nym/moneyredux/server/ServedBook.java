package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BookException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import java.util.function.Predicate;

/**
 * A book that requests can name: its id, its windows and, while the app has it open (locked and
 * damaged included), the {@link BookHolder} that serves it. It outlives the holder: in standalone a
 * book is closed and opened again, with its windows still connected and its throttle still
 * counting.
 */
final class ServedBook {

  private final String id;

  /** Changes when a missing book is found again ({@link #moveTo}). */
  private volatile Path file;

  private final UnlockThrottle throttle;

  /** Null while the book is closed, or could not be opened. */
  private volatile BookHolder holder;

  /** Why it could not be opened when that was last tried; null if it could, or was not tried. */
  private volatile BookException failure;

  /** A further book whose setup was given up: whoever still names it is told that there is none. */
  private volatile boolean dropped;

  /** Set once, before the first request ({@link #connect}). */
  private volatile BookWindows windows;

  /**
   * @param file null for a book the caller opened ({@link BookHolder#of})
   */
  ServedBook(String id, Path file, UnlockThrottle throttle) {
    this.id = id;
    this.file = file;
    this.throttle = throttle;
  }

  String id() {
    return id;
  }

  Path file() {
    return file;
  }

  /** It was missing, and is at another place now. Called while it is not open. */
  void moveTo(Path now) {
    file = now;
  }

  UnlockThrottle throttle() {
    return throttle;
  }

  /**
   * @throws ApiException 423 {@code BOOK_CLOSED} if the app does not have the book open
   */
  BookHolder holder() {
    BookHolder now = holder;
    if (now == null) {
      throw new ApiException(423, ErrorCode.BOOK_CLOSED, Map.of());
    }
    return now;
  }

  /** As {@link #holder}, with null for a book that is not open. */
  BookHolder holderOrNull() {
    return holder;
  }

  BookException failure() {
    return failure;
  }

  void failed(BookException e) {
    failure = e;
  }

  /** Has the book served, and its windows told. */
  void opened(BookHolder by) {
    failure = null;
    holder = by;
    if (windows != null) {
      windows.follow(by);
    }
  }

  /** Whether this is a further book whose setup is not finished, and which is in no list. */
  boolean isUnfinished() {
    BookHolder now = holder;
    return now != null && now.isUnfinished();
  }

  boolean isDropped() {
    return dropped;
  }

  void drop() {
    dropped = true;
    holder = null;
  }

  /** Its holder is closed, and has told the windows. */
  void closed() {
    holder = null;
  }

  /**
   * Has the windows of the running app told of the book from now on.
   *
   * @param isOpenTo as {@link BookWindows}
   */
  void connect(Clock clock, Log log, Predicate<String> isOpenTo) {
    windows = new BookWindows(id, notOpen(), clock, log, isOpenTo);
    if (holder != null) {
      windows.follow(holder);
    }
  }

  BookWindows windows() {
    return windows;
  }

  BookStatus status() {
    BookHolder now = holder;
    return now == null ? windows.shown() : now.status();
  }

  /** The state of a book this app has not had open. Its number starts as a holder's does. */
  private static BookStatus notOpen() {
    return new BookStatus(
        BookState.CLOSED, false, false, 0, System.currentTimeMillis(), 0, false, false);
  }
}
