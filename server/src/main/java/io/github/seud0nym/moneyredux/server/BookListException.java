package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * The list of books ({@link BookList}) could not be read or written. Carries a reason and, for
 * logging, the class names of the underlying exception, never a message, a name or a path.
 */
public final class BookListException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** The file or the folder for books is there but could not be read. */
    UNREADABLE,
    /** The file was read, but is not a list of books this version knows. */
    INVALID,
    WRITE_FAILED
  }

  private final Reason reason;
  private final transient Throwable original;

  BookListException(Reason reason, Throwable original) {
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
