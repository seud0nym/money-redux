package io.github.seud0nym.moneyredux.server;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Counts the app windows connected to {@code /api/ws}. In server mode it only counts. In standalone
 * mode it runs an idle action once no window has been connected for the grace period; the first
 * window has a longer allowance to arrive.
 */
public final class WindowTracker implements AutoCloseable {

  private final Duration grace;
  private final Runnable onIdle;
  private final ScheduledExecutorService timer;

  // Guarded by this.
  private int open;
  private ScheduledFuture<?> pending;
  private long generation;
  private boolean done;

  private WindowTracker(Duration grace, Runnable onIdle) {
    this.grace = grace;
    this.onIdle = onIdle;
    this.timer =
        onIdle == null
            ? null
            : Executors.newSingleThreadScheduledExecutor(
                r -> {
                  Thread t = new Thread(r, "window-tracker");
                  t.setDaemon(true);
                  return t;
                });
  }

  /** Server mode: counts windows and never runs an idle action. */
  public static WindowTracker counting() {
    return new WindowTracker(null, null);
  }

  /**
   * Standalone mode: runs {@code onIdle} once, on the tracker's own thread, when no window has been
   * open for {@code grace}. Until the first window connects, the allowance is {@code firstConnect}.
   */
  public static WindowTracker withIdleShutdown(
      Duration grace, Duration firstConnect, Runnable onIdle) {
    if (grace == null || firstConnect == null || onIdle == null) {
      throw new IllegalArgumentException("grace, firstConnect and onIdle are required");
    }
    WindowTracker tracker = new WindowTracker(grace, onIdle);
    synchronized (tracker) {
      tracker.arm(firstConnect);
    }
    return tracker;
  }

  /** A window connected: cancels any pending idle action. */
  public synchronized void opened() {
    open++;
    cancel();
  }

  /** A window disconnected: when none is left, starts the grace period. */
  public synchronized void closed() {
    if (open > 0) {
      open--;
    }
    if (open == 0) {
      arm(grace);
    }
  }

  /**
   * A window is about to open (a launch code was issued): while idle, makes sure at least the grace
   * period is left. Never shortens a longer wait, such as the first window's allowance.
   *
   * @return false once the idle action has started (or the tracker is closed): no window can be
   *     waited for any more
   */
  public synchronized boolean expectWindow() {
    if (done) {
      return false;
    }
    if (open == 0
        && (pending == null || pending.getDelay(TimeUnit.NANOSECONDS) < grace.toNanos())) {
      arm(grace);
    }
    return true;
  }

  /** Windows connected now. */
  public synchronized int open() {
    return open;
  }

  /** Cancels any pending idle action and stops the timer thread. Safe to call from that thread. */
  @Override
  public void close() {
    synchronized (this) {
      done = true;
      cancel();
    }
    if (timer != null) {
      timer.shutdown();
    }
  }

  // Callers hold the lock.
  private void arm(Duration delay) {
    if (timer == null || done) {
      return;
    }
    cancel();
    long armed = generation;
    pending = timer.schedule(() -> fire(armed), delay.toNanos(), TimeUnit.NANOSECONDS);
  }

  // Callers hold the lock. A run already started sees a newer generation and does nothing.
  private void cancel() {
    generation++;
    if (pending != null) {
      pending.cancel(false);
      pending = null;
    }
  }

  private void fire(long armed) {
    synchronized (this) {
      if (done || open > 0 || armed != generation) {
        return;
      }
      done = true;
      pending = null;
    }
    onIdle.run();
  }
}
