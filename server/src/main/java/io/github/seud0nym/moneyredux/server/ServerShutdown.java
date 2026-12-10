package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.util.List;

/**
 * Server mode's shutdown steps and the exit status they give (issue #166). The main thread owns the
 * shutdown: a stop signal ({@link StopSignals}) wakes it, it runs these steps, then it calls {@code
 * System.exit} with {@link #run()}'s status, so the JVM's other shutdown hooks (such as the
 * importer's, which deletes its copy of a Money file) still run. A shutdown hook cannot set the
 * status: {@code System.exit} from a hook blocks, and {@code Runtime.halt} skips the other hooks.
 */
final class ServerShutdown {

  /** One shutdown step. */
  @FunctionalInterface
  interface Step {
    void run() throws Exception;
  }

  /** The exit status when every step succeeded. */
  static final int CLEAN = 0;

  /** The exit status when a step failed. */
  static final int FAILED = 1;

  private final Log log;
  private final List<Step> steps;
  private Integer status;

  ServerShutdown(Log log, List<Step> steps) {
    this.log = log;
    this.steps = List.copyOf(steps);
  }

  /**
   * Runs every step in order, once. A step that throws is logged ({@code
   * server.shutdown_step_failed}, by exception class only) and the rest still run. Later calls,
   * such as the fallback shutdown hook's, run nothing and return the same status.
   *
   * @return {@link #CLEAN}, or {@link #FAILED} if a step threw
   */
  synchronized int run() {
    if (status != null) {
      return status;
    }
    boolean ok = true;
    for (Step step : steps) {
      try {
        step.run();
      } catch (Exception e) {
        ok = false;
        log.event(Code.SHUTDOWN_STEP_FAILED).with(Field.EXCEPTION, e).emit();
      }
    }
    log.event(Code.SERVER_STOPPED).emit();
    status = ok ? CLEAN : FAILED;
    return status;
  }
}
