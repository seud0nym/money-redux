package io.github.seud0nym.moneyredux.server;

import java.time.Duration;

/**
 * Counts the app windows connected to {@code /api/ws}. In server mode it only counts. In standalone
 * mode it runs an idle action once no window has been connected for the grace period; the first
 * window has a longer allowance to arrive.
 */
public final class WindowTracker implements AutoCloseable {

  /** Server mode: counts windows and never runs an idle action. STUB. */
  public static WindowTracker counting() {
    throw new UnsupportedOperationException("stub");
  }

  /**
   * Standalone mode: runs {@code onIdle} once, on the tracker's own thread, when no window has been
   * open for {@code grace}. Until the first window connects, the allowance is {@code firstConnect}.
   * STUB.
   */
  public static WindowTracker withIdleShutdown(
      Duration grace, Duration firstConnect, Runnable onIdle) {
    throw new UnsupportedOperationException("stub");
  }

  /** A window connected: cancels any pending idle action. STUB. */
  public void opened() {
    throw new UnsupportedOperationException("stub");
  }

  /** A window disconnected: when none is left, starts the grace period. STUB. */
  public void closed() {
    throw new UnsupportedOperationException("stub");
  }

  /** A window is about to open (a launch code was issued): restarts the grace period if idle. */
  public void expectWindow() {
    throw new UnsupportedOperationException("stub");
  }

  /** Windows connected now. STUB. */
  public int open() {
    throw new UnsupportedOperationException("stub");
  }

  /** Cancels any pending idle action and stops the timer thread. STUB. */
  @Override
  public void close() {
    throw new UnsupportedOperationException("stub");
  }
}
