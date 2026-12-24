package io.github.seud0nym.moneyredux.common.log;

import java.sql.SQLException;

/**
 * Tells exceptions apart, and describes them, by class name and error code only. Messages are never
 * read: library and SQL errors can echo values.
 */
public final class Exceptions {

  private static final int MAX_DEPTH = 8;

  /** SQLite's result code for memory it could not get. */
  private static final int SQLITE_NOMEM = 7;

  private Exceptions() {}

  /**
   * Class names of an exception and its causes, outermost first, joined by {@code >}. For a {@link
   * FailureWrapper} the wrapped original exception's chain is used.
   */
  public static String classChain(Throwable t) {
    if (t == null) {
      return "none";
    }
    StringBuilder sb = new StringBuilder();
    int depth = 0;
    Throwable c = t instanceof FailureWrapper sf && sf.original() != null ? sf.original() : t;
    for (; c != null && depth < MAX_DEPTH; depth++) {
      if (depth > 0) {
        sb.append('>');
      }
      sb.append(c.getClass().getName());
      Throwable next = inner(c);
      if (next == c) {
        break;
      }
      c = next;
    }
    return sb.toString();
  }

  /**
   * Whether an exception, or one it wraps, says that the Java heap ran out or that SQLite could get
   * no memory of its own.
   */
  public static boolean outOfMemory(Throwable t) {
    Throwable c = t;
    for (int depth = 0; c != null && depth < MAX_DEPTH; depth++) {
      if (c instanceof OutOfMemoryError
          || (c instanceof SQLException sql && sql.getErrorCode() == SQLITE_NOMEM)) {
        return true;
      }
      c = inner(c);
    }
    return false;
  }

  private static Throwable inner(Throwable t) {
    return t instanceof FailureWrapper w ? w.original() : t.getCause();
  }
}
