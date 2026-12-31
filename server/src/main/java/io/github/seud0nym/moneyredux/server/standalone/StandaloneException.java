package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * A standalone launch failed. Carries a reason and, for logging, the class names of the cause,
 * never a message or a path.
 */
public final class StandaloneException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** The lock file could not be created, locked or written. */
    LOCK_FAILED,
    /** Another instance holds the lock but did not answer in time. */
    INSTANCE_UNREACHABLE,
    /**
     * A second launch named a book file, and the running instance is showing another book, so no
     * window was opened on it.
     */
    OTHER_BOOK,
    /** A second launch could not open its window on the running instance. */
    WINDOW_FAILED,
    /** The server could not start. */
    START_FAILED,
    /**
     * Neither Edge nor Chrome or Chromium was found, so no app window can open (there is no
     * default-browser fallback). Checked before the server starts or a launch code is asked for.
     */
    NO_BROWSER,
    /**
     * The app window's browser profile, made by an earlier launch with other settings, could not be
     * replaced. The window is not opened.
     */
    PROFILE_RESET_FAILED,
    /**
     * The app window's browser profile was not made with this build's launch settings, and a
     * browser may be using it, so it was left as it is and no window was opened. The next launch
     * that starts the server makes it again.
     */
    PROFILE_NOT_PREPARED;

    /**
     * The process exit code: 3 for {@link #NO_BROWSER}, so a launcher can tell it apart, else 1.
     */
    public int exitCode() {
      return this == NO_BROWSER ? 3 : 1;
    }
  }

  private final Reason reason;
  private final transient Throwable original;

  public StandaloneException(Reason reason, Throwable original) {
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
