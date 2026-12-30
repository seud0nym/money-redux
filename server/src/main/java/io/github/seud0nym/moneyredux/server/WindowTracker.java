package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.standalone.OpenWindows;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Counts the app windows connected to {@code /api/ws}. In server mode it only counts. In standalone
 * mode it runs an idle action once no window has been connected for the grace period; the first
 * window has a longer allowance to arrive, counted from when the server can take it.
 */
public final class WindowTracker implements AutoCloseable {

  private final Duration grace;
  private final Duration windowAllowance;
  private final Runnable onIdle;
  private final ScheduledExecutorService timer;

  // Guarded by this.
  private int open;
  private ScheduledFuture<?> pending;
  private long generation;

  /** {@link System#nanoTime()} until which a window announced by expectWindow may still come. */
  private long expectedUntil;

  private boolean expecting;

  /** The announced window's allowance has not started, so {@code expectedUntil} is not set. */
  private boolean unstarted;

  private boolean done;

  private WindowTracker(Duration grace, Duration windowAllowance, Runnable onIdle) {
    this.grace = grace;
    this.windowAllowance = windowAllowance;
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
    return new WindowTracker(null, null, null);
  }

  /**
   * Standalone mode: runs {@code onIdle} once, on the tracker's own thread, when no window has been
   * open for {@code grace}. Until the first window connects, the allowance is {@code firstConnect}.
   * Nothing is timed until {@link #awaitFirstWindow}, {@link #expectWindow} or a connected window.
   */
  public static WindowTracker withIdleShutdown(
      Duration grace, Duration firstConnect, Runnable onIdle) {
    if (grace == null || firstConnect == null || onIdle == null) {
      throw new IllegalArgumentException("grace, firstConnect and onIdle are required");
    }
    return new WindowTracker(grace, firstConnect, onIdle);
  }

  /**
   * Starts the first window's allowance. Call once the server can take a window: a slow start must
   * not use the allowance up. Does nothing if a window is connected or a wait is already running.
   */
  public synchronized void awaitFirstWindow() {
    if (open == 0 && pending == null) {
      arm(windowAllowance);
    }
  }

  /** A window connected: cancels any pending idle action. */
  public synchronized void opened() {
    open++;
    // Whichever window was announced has most likely just arrived.
    expecting = false;
    cancel();
  }

  /** A window disconnected: when none is left, starts the grace period. */
  public synchronized void closed() {
    if (open > 0) {
      open--;
    }
    if (open == 0 && timer != null) {
      // A window announced by expectWindow but not yet connected keeps its allowance.
      long left = expecting && !unstarted ? expectedUntil - System.nanoTime() : 0;
      arm(left > grace.toNanos() ? Duration.ofNanos(left) : grace);
    }
  }

  /**
   * The server means to open its first window but cannot take it yet: {@link #openWindows} reports
   * it as expected, and nothing is timed until {@link #expectWindow}. A slow start must not use the
   * window's allowance up.
   */
  public synchronized void announceWindow() {
    if (windowAllowance != null) {
      expecting = true;
      unstarted = true;
    }
  }

  /**
   * A window is about to open (a launch code was issued): while idle, makes sure the window has as
   * long to connect as the first one had ({@code firstConnect}), since a browser that has to start
   * can be slow, also when the last open window closes before it connects. Never shortens a longer
   * wait.
   *
   * @return false once the idle action has started (or the tracker is closed): no window can be
   *     waited for any more
   */
  public synchronized boolean expectWindow() {
    if (done) {
      return false;
    }
    if (windowAllowance != null) {
      expecting = true;
      unstarted = false;
      expectedUntil = System.nanoTime() + windowAllowance.toNanos();
    }
    if (open == 0
        && (pending == null
            || pending.getDelay(TimeUnit.NANOSECONDS) < windowAllowance.toNanos())) {
      arm(windowAllowance);
    }
    return true;
  }

  /**
   * The windows connected now, and whether one announced by {@link #announceWindow} or {@link
   * #expectWindow} is still to connect. Read together, so a window that connects meanwhile is
   * always in one or the other.
   */
  public synchronized OpenWindows openWindows() {
    boolean expected = expecting && (unstarted || expectedUntil - System.nanoTime() > 0);
    return new OpenWindows(open, expected);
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
