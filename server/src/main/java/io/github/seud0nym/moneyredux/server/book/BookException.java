package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * A book file could not be created or opened. Carries a reason and, for logging, the class names of
 * the underlying library exception, never a message or a file path: both can hold personal data.
 */
public final class BookException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** {@code open} on a file that does not exist. */
    NOT_FOUND,
    /** {@code create} on a file that already exists. */
    ALREADY_EXISTS,
    /** The file exists but has no migration history, so it is not one of our books. */
    NOT_A_BOOK,
    /**
     * The path cannot be opened exactly as given (it contains {@code ?}), or a copy's target is
     * named like a new book's temporary file.
     */
    INVALID_PATH,
    OPEN_FAILED,
    MIGRATION_FAILED,
    /** The write-ahead log could not be copied into the main file. */
    CHECKPOINT_FAILED,
    /** A book in memory, or a pooled connection of a book, could not be closed. */
    CLOSE_FAILED,
    /** The book's file could not be copied ({@link Book#copyTo}); no copy was left. */
    COPY_FAILED,
    /** The new book's name is blank. */
    INVALID_NAME,
    /** The base currency is not a known, current currency. */
    INVALID_BASE_CURRENCY,
    /** The book already has its {@code book} row. */
    ALREADY_SET_UP,
    /** A database error while filling a new book; nothing was kept. */
    SETUP_FAILED,
    /** A database error while making a user or its settings; nothing was kept. */
    USER_SETUP_FAILED,
    /** Another running app holds the book ({@link BookLock}). */
    IN_USE,
    /** The book's lock file could not be opened or locked ({@link BookLock}). */
    LOCK_FAILED
  }

  private final Reason reason;
  private final transient Throwable original;

  public BookException(Reason reason, Throwable original) {
    super(null, null, false, false);
    this.reason = reason;
    this.original = original;
  }

  public Reason reason() {
    return reason;
  }

  @Override
  public Throwable original() {
    return original;
  }
}
