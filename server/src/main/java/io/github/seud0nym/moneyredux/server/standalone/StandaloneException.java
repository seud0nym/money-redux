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
    /** A second launch could not open its window on the running instance. */
    WINDOW_FAILED,
    /** The server could not start. */
    START_FAILED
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
