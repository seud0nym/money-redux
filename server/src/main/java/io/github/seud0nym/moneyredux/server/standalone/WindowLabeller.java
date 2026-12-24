package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.time.Duration;

/**
 * Keeps the app's windows under the app's own taskbar icon ({@link
 * Standalone.WindowOpener#labelWindows}) while a new one may be appearing. Edge gives a window an
 * identity of its own when it makes it, and again a little later when a new profile's icon is
 * ready, so one look is not enough: it looks every {@link #PAUSE} for {@link #WATCH} after each
 * announced window. The running server does this, for a window that a second launch opens too, as
 * that launch exits at once.
 */
final class WindowLabeller {

  static final Duration WATCH = Duration.ofSeconds(60);
  static final Duration PAUSE = Duration.ofMillis(200);

  private final Log log;
  private final Standalone.WindowOpener opener;

  // Guarded by this.
  private long until;
  private boolean watching;
  private boolean closed;

  WindowLabeller(Log log, Standalone.WindowOpener opener) {
    this.log = log;
    this.opener = opener;
  }

  /** A window is about to open: watches for it, from now. */
  synchronized void expectWindow() {
    if (closed || !opener.labelsWindows()) {
      return;
    }
    until = System.nanoTime() + WATCH.toNanos();
    if (!watching) {
      watching = true;
      // A platform thread: the Windows calls keep state per operating system thread.
      Thread.ofPlatform().daemon().name("window-labeller").start(this::watch);
    }
  }

  /** Stops watching. */
  synchronized void close() {
    closed = true;
  }

  private synchronized boolean goesOn() {
    watching = !closed && System.nanoTime() - until < 0;
    return watching;
  }

  private void watch() {
    try {
      while (goesOn()) {
        opener.labelWindows();
        Thread.sleep(PAUSE);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      close();
    } catch (IOException | RuntimeException | LinkageError e) {
      // The window works under an icon of its own. Trying again would fail the same way.
      close();
      log.event(Code.WINDOW_LABEL_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }
}
