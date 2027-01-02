package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.DataFolder;
import io.github.seud0nym.moneyredux.server.standalone.FailureNotice;
import io.github.seud0nym.moneyredux.server.standalone.InstanceLock;
import io.github.seud0nym.moneyredux.server.standalone.Standalone;
import io.github.seud0nym.moneyredux.server.standalone.StandaloneException;
import io.javalin.Javalin;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Starts the server in standalone or server mode. Flags, environment and defaults:
 * docs/architecture.md, Configuration.
 */
public final class Main {

  private Main() {}

  public static void main(String[] args) {
    Log.silenceLibraryLogging();
    logUncaught(Log.consoleOnly(System.err)); // lint-allow-console

    if (args.length == 1 && args[0].equals("--version")) {
      BuildInfo build;
      try {
        build = BuildInfo.current();
      } catch (RuntimeException e) {
        Log early = Log.consoleOnly(System.err); // lint-allow-console
        early.event(Code.VERSION_FAILED).with(Field.EXCEPTION, e).emit();
        System.exit(1); // lint-allow-console
        return;
      }
      System.out.println( // lint-allow-console
          "money-redux "
              + build.version()
              + " ("
              + build.commitShort()
              + ", "
              + build.commitTime()
              + ")");
      return;
    }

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
      // Before anything of the app's in the folder is written.
      BookFileCheck.check(config);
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

    logUncaught(log);

    try {
      DataFolder.prepareCrashFolder(config.dataDir());
    } catch (IOException | RuntimeException e) {
      // The app works without it, but a crash file may then land where others can read it.
      log.event(Code.SERVER_CRASH_DIR_UNUSABLE).with(Field.EXCEPTION, e).emit();
    }

    if (config.mode() == Mode.SERVER) {
      runServer(config, log);
    } else {
      runStandalone(
          config,
          log,
          new AppWindow(config.dataDir().resolve(AppWindow.PROFILES_DIR), config.bookFlags()));
    }
  }

  /** Else Java prints what ends a thread, with its message, which can hold the user's data. */
  static void logUncaught(Log log) {
    Thread.setDefaultUncaughtExceptionHandler(
        (_, e) -> log.event(Code.SERVER_THREAD_FAILED).with(Field.EXCEPTION, e).emit());
  }

  /**
   * Server mode: no token or window. One app at a time uses a data folder, in either mode ({@link
   * InstanceLock}): the accounts and an import's working files are its own. {@link ServerApp}
   * refuses clients outside the configured networks, and everyone else has to sign in ({@link
   * SignIn}). The WebSocket only counts windows.
   */
  private static void runServer(Config config, Log log) {
    if (config.allowSharedDataDir()) {
      // Before the book is opened from the folder.
      log.event(Code.SERVER_DATA_DIR_SHARED).emit();
    }
    if (config.allowPlainSecrets()) {
      log.event(Code.SERVER_PLAIN_SECRETS_ALLOWED).emit();
    }
    Oidc oidc;
    try {
      // Before anything in the data folder is written, even its lock file, which the setting could
      // name. The list of books is looked at below, once no other app can change it.
      MachineKeyFile.checkPlace(config, List.of());
      // Reads the client secret; the provider is asked for nothing until someone signs in.
      oidc = config.oidc() == null ? null : Oidc.open(config.oidc(), InstantSource.system());
    } catch (ConfigException e) {
      refuse(e, log);
      return;
    } catch (RuntimeException e) {
      // Such as a trust store of the operator's that Java cannot read, for the provider's TLS.
      log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      System.exit(1); // lint-allow-console
      return;
    }
    // Read before the book opens and the listener starts, so that unreadable metadata stops the
    // start with nothing to close (issue #337).
    BuildInfo build;
    try {
      build = BuildInfo.current();
    } catch (RuntimeException e) {
      log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      System.exit(1); // lint-allow-console
      return;
    }
    // Before anything there is touched: starting empties the import folder and makes a new code for
    // the first account, and an app that runs on this folder with another book still needs both.
    InstanceLock lock;
    try {
      lock = InstanceLock.tryAcquire(config.dataDir()).orElse(null);
    } catch (IOException | RuntimeException e) {
      log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      System.exit(1); // lint-allow-console
      return;
    }
    if (lock == null) {
      log.event(Code.SERVER_DATA_DIR_IN_USE).emit();
      System.exit(1); // lint-allow-console
      return;
    }
    // Before the books start, which reads the file if one is encrypted, and changes the list.
    try {
      if (config.bookKeyFile() != null) {
        MachineKeyFile.check(config, BookList.read(config.dataDir(), log).files(), log);
      }
    } catch (ConfigException e) {
      refuse(e, log);
      return;
    } catch (BookListException e) {
      // Logged with its reason.
      System.exit(1); // lint-allow-console
      return;
    }
    // No book: the first window sets one up. Encrypted: it starts locked, and a window unlocks it
    // (D18.4, D18.5). Plain: opened now. One that cannot be opened is listed with its problem.
    Books books;
    try {
      books = Books.start(config, log);
    } catch (RuntimeException e) {
      // A failure of the book or of the list of books is already logged with its reason.
      if (!(e instanceof BookException || e instanceof BookListException)) {
        log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      }
      System.exit(1); // lint-allow-console
      return;
    }
    ServerShutdown shutdown;
    CountDownLatch stop;
    try {
      SignIn signIn = SignIn.open(config.dataDir(), log, oidc);
      WindowTracker windows = WindowTracker.counting();
      Javalin app =
          ServerApp.create(
              config, log, windows, null, signIn, books, Clock.systemDefaultZone(), null);
      app.start(config.host(), config.port());
      // In this order: no new requests, then no windows or imports, then the books'
      // checkpoints.
      // The data folder is let go only once the books are closed. If that fails, an import may
      // still
      // be at work there, and the process keeps the lock until it ends.
      ServerShutdown.Step closeBooks =
          () -> {
            books.close();
            lock.close();
          };
      shutdown = new ServerShutdown(log, List.of(app::stop, windows::close, closeBooks));
      // Before announcing the start: a stop from then on must run the shutdown.
      stop = takeStopSignals(shutdown::run, log);
      log.event(Code.SERVER_STARTED)
          .with(Field.MODE, config.mode())
          .with(Field.PORT, app.port())
          .with(Field.VERSION, Ident.of(build.version(), 1))
          .with(Field.COMMIT_SHORT, Ident.of(build.commitShort(), 2))
          .emit();
      if (signIn.firstAccountNeeded() && oidc == null) {
        log.event(Code.SERVER_FIRST_ACCOUNT_NEEDED).emit();
      }
    } catch (RuntimeException e) {
      // A failure of the sign-in's files is already logged.
      if (!(e instanceof UserAccounts.FileException)) {
        log.event(Code.SERVER_START_FAILED).with(Field.EXCEPTION, e).emit();
      }
      try {
        books.close();
      } catch (RuntimeException ignored) {
        // Logged by the book or the import service.
      }
      System.exit(1); // lint-allow-console
      return;
    }
    awaitStopThenExit(stop, shutdown::run);
  }

  private static void refuse(ConfigException e, Log log) {
    log.event(Code.CONFIG_INVALID)
        .with(Field.CONFIG_REASON, e.reason())
        .with(Field.CONFIG_KEY, e.key())
        .emit();
    System.exit(2); // lint-allow-console
  }

  /**
   * The lifetime of both modes (issues #166 and #225): SIGINT or SIGTERM counts down the returned
   * latch, and the main thread then runs the shutdown ({@link #awaitStopThenExit}). Any other way
   * the JVM shuts down (SIGHUP, or a signal the JVM would not hand over) runs the same steps in a
   * shutdown hook, where the exit status is the JVM's own. The shutdown must run its steps once
   * only: the hook and the main thread may both call it.
   */
  private static CountDownLatch takeStopSignals(IntSupplier shutdown, Log log) {
    return takeStopSignals(shutdown, log, () -> false);
  }

  /**
   * As above, but a stop signal that arrives while {@code starting} is true exits with {@link
   * ServerShutdown#FAILED} straight away, from the signal thread, instead of waking the main
   * thread.
   */
  private static CountDownLatch takeStopSignals(
      IntSupplier shutdown, Log log, BooleanSupplier starting) {
    Runtime.getRuntime().addShutdownHook(new Thread(shutdown::getAsInt, "server-shutdown"));
    CountDownLatch stop = new CountDownLatch(1);
    try {
      StopSignals.install(
          () -> {
            if (starting.getAsBoolean()) {
              System.exit(ServerShutdown.FAILED); // lint-allow-console
            }
            stop.countDown();
          });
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
  static void runStandalone(Config config, Log log, Standalone.WindowOpener opener) {
    // Until the launch has the book open there is nothing to shut down, and getting there can be
    // slow (a migration, or waiting for another instance), so a stop in that time ends the start at
    // once, as the JVM would. From then on, which is before server.started is logged, a stop runs
    // the shutdown once the launch has returned (issue #242).
    AtomicReference<Standalone.Started> running = new AtomicReference<>();
    IntSupplier shutdown =
        () -> {
          Standalone.Started started = running.get();
          return started == null || started.shutdown()
              ? ServerShutdown.CLEAN
              : ServerShutdown.FAILED;
        };
    CountDownLatch stop = takeStopSignals(shutdown, log, () -> running.get() == null);
    Standalone.Launch launch;
    try {
      launch =
          Standalone.launch(
              config,
              log,
              opener,
              Standalone.Timing.of(config.shutdownGrace()),
              code -> System.exit(code), // lint-allow-console
              null,
              running::set);
    } catch (StandaloneException e) {
      // Already logged with its reason, and anything started is shut down again. With nothing left
      // to shut down, a stop while the message is up ends the process at once.
      running.set(null);
      FailureNotice.show(config.openWindow(), e.reason(), log);
      System.exit(e.reason().exitCode()); // lint-allow-console
      return;
    }
    if (launch instanceof Standalone.Started) {
      // Ctrl+C or logout: the same shutdown as an idle one (it runs once), with the same exit
      // status. The idle shutdown exits from its own thread, whatever this one is waiting for.
      awaitStopThenExit(stop, shutdown);
    } else {
      System.exit(0); // lint-allow-console
    }
  }
}
