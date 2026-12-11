package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.DataFolder;
import io.github.seud0nym.moneyredux.server.standalone.Standalone;
import io.github.seud0nym.moneyredux.server.standalone.StandaloneException;
import io.javalin.Javalin;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

/**
 * Starts the server in standalone or server mode. Flags, environment and defaults:
 * docs/architecture.md, Configuration.
 */
public final class Main {

  private Main() {}

  public static void main(String[] args) {
    Log.silenceLibraryLogging();

    Config config;
    try {
      config =
          Config.load(
              args,
              System.getenv(),
              Path.of("").toAbsolutePath(),
              System.getProperty("os.name"),
              Path.of(System.getProperty("user.home")));
      // In both modes, before the log folder, which defaults to inside it, is created.
      DataFolder.prepare(config);
    } catch (ConfigException e) {
      Log early = Log.consoleOnly(System.err); // lint-allow-console
      Log.Event event = early.event(Code.CONFIG_INVALID).with(Field.CONFIG_REASON, e.reason());
      if (e.key() != null) {
        event.with(Field.CONFIG_KEY, e.key());
      }
      event.emit();
      System.exit(2); // lint-allow-console
      return;
    }

    Log log;
    try {
      log = Log.toConsoleAndDir(System.out, config.logDir(), "server"); // lint-allow-console
    } catch (IOException e) {
      log = Log.consoleOnly(System.out); // lint-allow-console
      log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      System.exit(1); // lint-allow-console
      return;
    }

    if (config.mode() == Mode.SERVER) {
      runServer(config, log);
    } else {
      runStandalone(config, log);
    }
  }

  /**
   * Server mode: no token, lock file or window, and no login; {@link ServerApp} refuses clients
   * outside the configured networks. The WebSocket only counts windows.
   */
  private static void runServer(Config config, Log log) {
    if (config.allowSharedDataDir()) {
      // Before the book is opened from the folder.
      log.event(Code.SERVER_DATA_DIR_SHARED).emit();
    }
    Book book;
    try {
      book = BookStarter.openConfigured(config, log);
    } catch (BookException e) {
      // Already logged with its reason.
      System.exit(1); // lint-allow-console
      return;
    }
    ImportService imports = null;
    ServerShutdown shutdown;
    CountDownLatch stop;
    try {
      WindowTracker windows = WindowTracker.counting();
      imports = ImportStarter.open(config, book, log);
      Javalin app =
          ServerApp.create(
              config, log, windows, null, book, Clock.systemDefaultZone(), imports, null);
      app.start(config.host(), config.port());
      ImportService service = imports;
      // In this order: no new requests, then no windows or imports, then the book's checkpoint.
      shutdown =
          new ServerShutdown(log, List.of(app::stop, windows::close, service::close, book::close));
      // Before announcing the start: a stop from then on must run the shutdown.
      stop = takeStopSignals(shutdown::run, log);
      log.event(Code.SERVER_STARTED)
          .with(Field.MODE, config.mode())
          .with(Field.PORT, app.port())
          .emit();
      log.event(Code.SERVER_NO_LOGIN).emit();
    } catch (RuntimeException e) {
      log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      if (imports != null) {
        imports.close();
      }
      try {
        book.close();
      } catch (BookException ignored) {
        // Logged by Book.
      }
      System.exit(1); // lint-allow-console
      return;
    }
    awaitStopThenExit(stop, shutdown::run);
  }

  /**
   * The lifetime of both modes (issues #166 and #225): SIGINT or SIGTERM counts down the returned
   * latch, and the main thread then runs the shutdown ({@link #awaitStopThenExit}). Any other way
   * the JVM shuts down (SIGHUP, or a signal the JVM would not hand over) runs the same steps in a
   * shutdown hook, where the exit status is the JVM's own. The shutdown must run its steps once
   * only: the hook and the main thread may both call it.
   */
  private static CountDownLatch takeStopSignals(IntSupplier shutdown, Log log) {
    Runtime.getRuntime().addShutdownHook(new Thread(shutdown::getAsInt, "server-shutdown"));
    CountDownLatch stop = new CountDownLatch(1);
    try {
      StopSignals.install(stop::countDown);
    } catch (ReflectiveOperationException | RuntimeException e) {
      log.event(Code.SERVER_STOP_SIGNALS_UNHANDLED).with(Field.EXCEPTION, e).emit();
    }
    return stop;
  }

  /**
   * Waits for a stop signal, runs the shutdown and exits with its status: 0, or 1 if a step such as
   * the book's checkpoint failed.
   */
  private static void awaitStopThenExit(CountDownLatch stop, IntSupplier shutdown) {
    boolean interrupted = false;
    while (true) {
      try {
        stop.await();
        break;
      } catch (InterruptedException e) {
        interrupted = true;
      }
    }
    int status = ServerShutdown.FAILED;
    try {
      status = shutdown.getAsInt();
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
      System.exit(status); // lint-allow-console
    }
  }

  /** Standalone: start the server and open a window, or open a window on the running one. */
  private static void runStandalone(Config config, Log log) {
    // Before the launch, which logs server.started: a stop from then on must run the shutdown. One
    // that arrives while the launch is still running is acted on as soon as it returns.
    AtomicReference<Standalone.Started> running = new AtomicReference<>();
    IntSupplier shutdown =
        () -> {
          Standalone.Started started = running.get();
          return started == null || started.shutdown()
              ? ServerShutdown.CLEAN
              : ServerShutdown.FAILED;
        };
    CountDownLatch stop = takeStopSignals(shutdown, log);
    Standalone.Launch launch;
    try {
      launch =
          Standalone.launch(
              config,
              log,
              new AppWindow(config.dataDir().resolve("browser")),
              Standalone.Timing.of(config.shutdownGrace()),
              code -> System.exit(code), // lint-allow-console
              null);
    } catch (StandaloneException e) {
      // Already logged with its reason.
      System.exit(e.reason().exitCode()); // lint-allow-console
      return;
    }
    if (launch instanceof Standalone.Started started) {
      // Ctrl+C or logout: the same shutdown as an idle one (it runs once), with the same exit
      // status. The idle shutdown exits from its own thread, whatever this one is waiting for.
      running.set(started);
      awaitStopThenExit(stop, shutdown);
    } else {
      System.exit(0); // lint-allow-console
    }
  }
}
