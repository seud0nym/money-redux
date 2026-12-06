package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.Config;
import io.javalin.config.JavalinConfig;
import java.io.IOException;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Standalone lifecycle (docs/architecture.md, Standalone window and lifetime). A launch either
 * starts the server (takes the lock file, binds loopback on the configured port, publishes the lock
 * file, opens a window) or, when another instance holds the lock, asks that instance for a launch
 * code and opens a window on it. A started server shuts itself down when no window has been
 * connected for the grace period: it stops the HTTP server, closes the registered resources (a book
 * checkpoints its WAL on close), releases the lock file, then calls {@code exit}.
 */
public final class Standalone {

  /** Opens a browser window on a URL. */
  public interface WindowOpener {
    AppWindow.Browser open(String url) throws IOException;
  }

  /**
   * @param grace how long the server waits after the last window disconnects
   * @param firstConnect how long it waits for the first window after starting
   */
  public record Timing(Duration grace, Duration firstConnect) {
    /** The production timing: the configured grace, and at least 60 s for the first window. */
    public static Timing of(Duration grace) {
      throw new UnsupportedOperationException("stub");
    }
  }

  /** What a launch did. */
  public sealed interface Launch permits Started, Reused {
    int port();
  }

  /** A second launch: a window was opened on the instance already running on {@code port}. */
  public record Reused(int port) implements Launch {}

  /** This launch started the server. */
  public static final class Started implements Launch {

    private Started() {}

    @Override
    public int port() {
      throw new UnsupportedOperationException("stub");
    }

    /** Closes {@code resource} on shutdown, after the HTTP server stops, newest first. STUB. */
    public void onShutdown(AutoCloseable resource) {
      throw new UnsupportedOperationException("stub");
    }

    /** Shuts down (idempotent): see the class comment. Returns whether every step succeeded. */
    public boolean shutdown() {
      throw new UnsupportedOperationException("stub");
    }
  }

  private Standalone() {}

  /**
   * Launches. On an idle shutdown calls {@code exit} with 0, or 1 if a shutdown step failed. STUB.
   *
   * @param extra further app configuration (test routes); may be null
   * @throws StandaloneException when neither starting nor reusing an instance works
   */
  public static Launch launch(
      Config config,
      Log log,
      WindowOpener opener,
      Timing timing,
      IntConsumer exit,
      Consumer<JavalinConfig> extra) {
    throw new UnsupportedOperationException("stub");
  }
}
