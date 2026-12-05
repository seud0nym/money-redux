package io.github.seud0nym.moneyredux.common.log;

/**
 * Implemented by an exception that deliberately hides the original exception (so nothing that
 * prints exceptions can reach its message) but keeps it for its class names. {@link
 * Exceptions#classChain} follows {@link #original()}.
 */
public interface FailureWrapper {

  /** The wrapped exception, for its class names only; may be null. */
  Throwable original();
}
