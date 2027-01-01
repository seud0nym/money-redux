package io.github.seud0nym.moneyredux.server.imports;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lets one import run at a time in the whole server, whatever the number of books: each needs much
 * memory. It also numbers the runs. The books' {@link ImportService}s share one.
 */
public final class ImportTurn {

  private final AtomicBoolean taken = new AtomicBoolean();

  /**
   * The last number given. Starts at the time, so that it is also higher after a restart, as the
   * book's state number is.
   */
  private final AtomicLong runNumber = new AtomicLong(System.currentTimeMillis());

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

  /** A number for {@link ImportStatus#runNumber}, higher than every one given before. */
  long nextRunNumber() {
    return runNumber.incrementAndGet();
  }
}
