package io.github.seud0nym.moneyredux.server.imports;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lets one import run at a time in the whole server, whatever the number of books: each needs much
 * memory. The books' {@link ImportService}s share one.
 */
public final class ImportTurn {

  private final AtomicBoolean taken = new AtomicBoolean();

  /**
   * @return false if another import has it
   */
  boolean take() {
    return taken.compareAndSet(false, true);
  }

  /** Called once by whoever took it. */
  void release() {
    taken.set(false);
  }
}
