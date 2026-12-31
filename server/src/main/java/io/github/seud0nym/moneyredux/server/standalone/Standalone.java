package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.ApiException;
import io.github.seud0nym.moneyredux.server.Books;
import io.github.seud0nym.moneyredux.server.BuildInfo;
import io.github.seud0nym.moneyredux.server.Config;
import io.github.seud0nym.moneyredux.server.ErrorCode;
import io.github.seud0nym.moneyredux.server.ServerApp;
import io.github.seud0nym.moneyredux.server.WindowTracker;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Standalone lifecycle (docs/architecture.md, Standalone window and lifetime). A launch either
 * starts the server (takes the lock file, binds loopback on the configured port, publishes the lock
 * file, opens a window) or, when another instance holds the lock, brings that instance's open
 * window forward, or asks it for a launch code and opens a window on it; a launch that names a book
 * file is refused if that window would show another book. A started server shuts itself down when
 * no window has been connected for the grace period: it stops the HTTP server, closes the
 * registered resources (a book checkpoints its WAL on close), releases the lock file, then calls
 * {@code exit}.
 */
public final class Standalone {

  /** Opens a browser window on a URL. */
  public interface WindowOpener {
    AppWindow.Browser open(String url) throws IOException;

    /** Whether a browser to open a window with is installed; checked before anything starts. */
    default boolean canOpen() {
      return true;
    }

    /**
     * Gets the window's browser profile ready. Called once, while the instance lock is held and
     * before the lock file is published, so no second launch can reach the profile meanwhile. It
     * must not need a browser to be installed: {@link #open} never makes the profile ready itself.
     */
    default void prepare() throws IOException {}

    /** Whether the profile {@link #open} would use is ready; it changes nothing. */
    default boolean isPrepared() {
      return true;
    }

    /** Whether {@link #bringForward} can work on this system. */
    default boolean canBringForward() {
      return false;
    }

    /**
     * Brings the app's open window forward, restored if it was minimised. It may take a second.
     *
     * @return false if no window came forward
     */
    default boolean bringForward() {
      return false;
    }

    /** Whether {@link #labelWindows} has anything to do on this system. */
    default boolean labelsWindows() {
      return false;
    }

    /**
     * Puts the open windows under the app's own taskbar icon; again on one already there: no-op.
     */
    default void labelWindows() throws IOException {}

    /** The system's dialog for a file or a folder; one that always fails if there is none. */
    default FileDialog fileDialog() {
      return _ -> {
        throw new IOException();
      };
    }
  }

  /**
   * @param grace how long the server waits after the last window disconnects
   * @param firstConnect how long it waits for the first window after starting
   */
  public record Timing(Duration grace, Duration firstConnect) {

    /** A browser that has to start a new profile can take a while to show its first window. */
    static final Duration MIN_FIRST_CONNECT = Duration.ofSeconds(60);

    /** The production timing: the configured grace, and at least 60 s for the first window. */
    public static Timing of(Duration grace) {
      return new Timing(grace, grace.compareTo(MIN_FIRST_CONNECT) > 0 ? grace : MIN_FIRST_CONNECT);
    }
  }

  /** What a launch did. */
  public sealed interface Launch permits Started, Reused {
    int port();
  }

  /**
   * A second launch: a window of the instance already running on {@code port} was brought forward
   * or opened.
   */
  public record Reused(int port) implements Launch {}

  /** This launch started the server. */
  public static final class Started implements Launch {

    private final Log log;
    private final InstanceLock lock;
    private final IntConsumer exit;
    private final Deque<AutoCloseable> resources = new ArrayDeque<>();
    private volatile WindowTracker windows;
    private volatile WindowLabeller labeller;
    private volatile Javalin app;
    private boolean stopped;
    private boolean ok = true;

    private Started(Log log, InstanceLock lock, IntConsumer exit) {
      this.log = log;
      this.lock = lock;
      this.exit = exit;
    }

    @Override
    public int port() {
      return app.port();
    }

    /** Closes {@code resource} on shutdown, after the HTTP server stops, newest first. */
    public synchronized void onShutdown(AutoCloseable resource) {
      if (stopped) {
        throw new IllegalStateException("already shut down");
      }
      resources.push(resource);
    }

    /**
     * Shuts down (idempotent): see the class comment. Returns whether every step succeeded. A
     * failed step is logged and the rest still run, so the lock file is always released.
     */
    public synchronized boolean shutdown() {
      if (stopped) {
        return ok;
      }
      stopped = true;
      if (windows != null) {
        windows.close();
      }
      if (labeller != null) {
        labeller.close();
      }
      if (app != null) {
        try {
          app.stop();
        } catch (RuntimeException e) {
          stepFailed(e);
        }
      }
      while (!resources.isEmpty()) {
        try {
          resources.pop().close();
        } catch (Exception e) {
          stepFailed(e);
        }
      }
      lock.close();
      log.event(Code.SERVER_STOPPED).emit();
      return ok;
    }

    private void stepFailed(Exception e) {
      ok = false;
      log.event(Code.SHUTDOWN_STEP_FAILED).with(Field.EXCEPTION, e).emit();
    }

    /** On the tracker's thread. {@code exit} runs after the lock is let go: exit runs hooks. */
    private void idle() {
      log.event(Code.SERVER_IDLE).emit();
      boolean clean = shutdown();
      exit.accept(clean ? 0 : 1);
    }
  }

  /** How long a second launch waits for a running instance to answer, or to go away. */
  static final Duration REUSE_WAIT = Duration.ofSeconds(15);

  /**
   * How long a second launch waits for a window that is still opening, so that a second click while
   * the app starts opens no second window.
   */
  static final Duration OPENING_WAIT = Duration.ofSeconds(10);

  private static final Duration RETRY_PAUSE = Duration.ofMillis(200);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  private static final Pattern CODE = Pattern.compile("\"code\"\\s*:\\s*\"([A-Za-z0-9_-]+)\"");
  private static final Pattern CONNECTED = Pattern.compile("\"connected\"\\s*:\\s*(\\d{1,9})\\b");
  private static final Pattern EXPECTED = Pattern.compile("\"expected\"\\s*:\\s*true\\b");

  private static final Pattern OTHER_BOOK =
      Pattern.compile("\"otherBook\"\\s*:\\s*(true|false)\\b");

  private Standalone() {}

  /**
   * Launches. On an idle shutdown calls {@code exit} with 0, or 1 if a shutdown step failed.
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
    return launch(config, log, opener, timing, exit, extra, started -> {});
  }

  /**
   * As above. {@code opened} is called on this thread when this launch starts the server, once the
   * book is open and before {@code server.started} is logged, so the caller can shut it down from
   * then on (issue #242). Until this method returns, {@link Started#shutdown()} from another thread
   * waits for the rest of the start.
   */
  public static Launch launch(
      Config config,
      Log log,
      WindowOpener opener,
      Timing timing,
      IntConsumer exit,
      Consumer<JavalinConfig> extra,
      Consumer<Started> opened) {
    long deadline = System.nanoTime() + REUSE_WAIT.toNanos();
    long openingDeadline = System.nanoTime() + OPENING_WAIT.toNanos();
    while (true) {
      Optional<InstanceLock> lock;
      try {
        lock = InstanceLock.tryAcquire(config.dataDir());
      } catch (IOException | RuntimeException e) {
        throw fail(log, StandaloneException.Reason.LOCK_FAILED, e);
      }
      if (lock.isPresent()) {
        return start(config, log, opener, timing, exit, extra, opened, lock.get());
      }
      // Another instance holds the lock. It may still be starting, or shutting down: wait for it
      // to answer or to let go.
      Optional<InstanceLock.Instance> running = InstanceLock.read(config.dataDir());
      boolean opening = false;
      // Before any window is brought forward or opened: whoever named a book must not be left
      // editing another one (issue #163).
      if (running.isPresent() && config.bookFileConfigured()) {
        Optional<Boolean> other = requestOtherBook(config.host(), running.get(), config.bookFile());
        if (other.orElse(false)) {
          throw fail(log, StandaloneException.Reason.OTHER_BOOK, null);
        }
        if (other.isEmpty()) {
          // Not answering: wait and ask again, as for a launch code.
          running = Optional.empty();
        }
      }
      if (running.isPresent() && !config.newWindow() && opener.canBringForward()) {
        OpenWindows windows = requestOpenWindows(config.host(), running.get());
        if (windows.connected() > 0 && bringForward(log, opener)) {
          log.event(Code.INSTANCE_REUSED).emit();
          return new Reused(running.get().port());
        }
        opening =
            windows.connected() == 0
                && windows.expected()
                && System.nanoTime() - openingDeadline < 0;
      }
      if (running.isPresent() && !opening) {
        // This launch opens a window: with no browser, ask for no launch code.
        if (!opener.canOpen()) {
          throw fail(log, StandaloneException.Reason.NO_BROWSER, null);
        }
        // Nor with a profile that is not ready: a launch code restarts the running server's idle
        // allowance, so trying again would keep that server, and the profile, as they are.
        if (!opener.isPrepared()) {
          throw fail(log, StandaloneException.Reason.PROFILE_NOT_PREPARED, null);
        }
        Optional<String> code = requestLaunchCode(config.host(), running.get());
        if (code.isPresent()) {
          int port = running.get().port();
          if (!openWindow(log, opener, launchUrl(config.host(), port, code.get()), true)) {
            throw fail(log, StandaloneException.Reason.NO_BROWSER, null);
          }
          log.event(Code.INSTANCE_REUSED).emit();
          return new Reused(port);
        }
      }
      if (System.nanoTime() - deadline > 0) {
        throw fail(log, StandaloneException.Reason.INSTANCE_UNREACHABLE, null);
      }
      try {
        Thread.sleep(RETRY_PAUSE);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw fail(log, StandaloneException.Reason.INSTANCE_UNREACHABLE, e);
      }
    }
  }

  private static Started start(
      Config config,
      Log log,
      WindowOpener opener,
      Timing timing,
      IntConsumer exit,
      Consumer<JavalinConfig> extra,
      Consumer<Started> opened,
      InstanceLock lock) {
    Started started = new Started(log, lock, exit);
    // Before the lock file is published: once it is, a second launch can be given a launch code
    // and open its window on this instance, which must then not stop for want of a browser.
    if (config.openWindow() && !opener.canOpen()) {
      started.shutdown();
      throw fail(log, StandaloneException.Reason.NO_BROWSER, null);
    }
    // Also before the lock file is published, so a second launch never resets the profile at the
    // same time, and before the book opens, so a failure has nothing to close.
    // Whether or not this launch opens a window: with open-window=false a second launch opens the
    // first one, and it must find the profile ready.
    try {
      opener.prepare();
    } catch (IOException | RuntimeException e) {
      started.shutdown();
      throw fail(log, StandaloneException.Reason.PROFILE_RESET_FAILED, e);
    }
    // Read before the book opens, and so before the listener starts or the lock file is published:
    // unreadable metadata then stops the start with only the lock to release (issue #337).
    BuildInfo build;
    try {
      build = BuildInfo.current();
    } catch (RuntimeException e) {
      started.shutdown();
      throw fail(log, StandaloneException.Reason.START_FAILED, e);
    }
    // The lock is held, so only this instance opens the book. Found before the window timers
    // start: a slow open or migration of a plain book must not count against the first-window
    // allowance, or the idle shutdown could release the lock while it is still running. An
    // encrypted book starts locked and opens at unlock, under the window that asks for it; with no
    // book the window sets one up (D18.4, D18.9). The book closes (checkpoints) on shutdown, after
    // the HTTP server stops.
    Books books;
    try {
      books = Books.start(config, log);
    } catch (RuntimeException e) {
      started.shutdown();
      throw fail(log, StandaloneException.Reason.START_FAILED, e);
    }
    // Held until the start is finished, so a shutdown from another thread (the JVM's shutdown hook,
    // once the caller has been handed the instance) does not run against a half-started server.
    synchronized (started) {
      started.onShutdown(books);
      opened.accept(started);
      serve(config, log, opener, timing, extra, lock, started, books, build);
    }
    return started;
  }

  /**
   * The rest of a start, with the book open: the HTTP server, the lock file and the window. Each of
   * these is quick, unlike opening a book. A failure shuts {@code started} down and is thrown.
   */
  private static void serve(
      Config config,
      Log log,
      WindowOpener opener,
      Timing timing,
      Consumer<JavalinConfig> extra,
      InstanceLock lock,
      Started started,
      Books books,
      BuildInfo build) {
    // The window tracker counts the unlock and setup screens' windows too: their sockets connect
    // while the book is locked, so a slow password does not stop the server.
    WindowTracker windows =
        WindowTracker.withIdleShutdown(timing.grace(), timing.firstConnect(), started::idle);
    started.windows = windows;
    WindowLabeller labeller = new WindowLabeller(log, opener);
    started.labeller = labeller;
    // Once the idle shutdown has begun, a second launch must not be told this instance will take
    // its window: 503 makes it retry, and it starts a fresh server once the lock is let go.
    Guard guard =
        Guard.create(
            () -> {
              if (!windows.expectWindow()) {
                throw new ApiException(503, ErrorCode.SHUTTING_DOWN, Map.of());
              }
              labeller.expectWindow();
            },
            // A launch in the shutdown grace finds the book as the last window left it (D18.4).
            () -> windows.open() == 0 && books.isUnlockedEncrypted(),
            windows::openWindows,
            books::isShowingOtherThan);
    books.askWith(opener.fileDialog());
    try {
      Javalin app =
          ServerApp.create(config, log, windows, guard, books, Clock.systemDefaultZone(), extra);
      started.app = app;
      app.start(config.host(), config.port());
    } catch (RuntimeException e) {
      started.shutdown();
      throw fail(log, StandaloneException.Reason.START_FAILED, e);
    }
    int port = started.port();
    // Before the lock file is published: a second launch that reads it at once must find that this
    // one is about to open a window, or it would open another. Its allowance starts only with the
    // launch code below, so a slow publish cannot use it up.
    if (config.openWindow()) {
      windows.announceWindow();
    }
    try {
      lock.publish(new InstanceLock.Instance(port, ProcessHandle.current().pid(), guard.token()));
    } catch (IOException | RuntimeException e) {
      started.shutdown();
      throw fail(log, StandaloneException.Reason.LOCK_FAILED, e);
    }
    log.event(Code.SERVER_STARTED)
        .with(Field.MODE, config.mode())
        .with(Field.PORT, port)
        .with(Field.VERSION, Ident.of(build.version(), 1))
        .with(Field.COMMIT_SHORT, Ident.of(build.commitShort(), 2))
        .emit();
    // A window that fails to open is logged; with no window the server stops after firstConnect.
    // A browser removed since canOpen counts as such a failure: a second launch may already have
    // been given a launch code, and its window keeps its allowance to connect.
    // With open-window=false none is opened and no launch code is made: a developer opens one with
    // a second launch.
    if (config.openWindow()) {
      try {
        openWindow(log, opener, launchUrl(config.host(), port, guard.newLaunchCode()), false);
      } catch (StandaloneException e) {
        // Already logged by fail(); release the server, book and lock in order before it escapes.
        started.shutdown();
        throw e;
      }
    }
    // Last, so no step of the start counts against the first window's allowance. The launch code
    // above has already started it; this covers a start that opens no window.
    windows.awaitFirstWindow();
  }

  /**
   * Opens a window. A profile that is not ready always throws ({@code PROFILE_RESET_FAILED}, {@code
   * PROFILE_NOT_PREPARED}). Any other failure is logged unless {@code required}; then no app-mode
   * browser returns false, having opened nothing, and the rest throw {@code WINDOW_FAILED}.
   */
  private static boolean openWindow(Log log, WindowOpener opener, String url, boolean required) {
    try {
      AppWindow.Browser browser = opener.open(url);
      log.event(Code.WINDOW_OPENED).with(Field.BROWSER, browser).emit();
    } catch (IOException | RuntimeException e) {
      if (e instanceof AppWindow.ProfileResetException) {
        throw fail(log, StandaloneException.Reason.PROFILE_RESET_FAILED, e);
      }
      if (e instanceof AppWindow.ProfileNotPreparedException) {
        throw fail(log, StandaloneException.Reason.PROFILE_NOT_PREPARED, e);
      }
      if (required) {
        if (e instanceof AppWindow.NoBrowserException) {
          return false;
        }
        throw fail(log, StandaloneException.Reason.WINDOW_FAILED, e);
      }
      log.event(Code.WINDOW_OPEN_FAILED).with(Field.EXCEPTION, e).emit();
    }
    return true;
  }

  /** Brings the open window forward; a failure is logged, and the launch then opens a window. */
  private static boolean bringForward(Log log, WindowOpener opener) {
    try {
      if (opener.bringForward()) {
        log.event(Code.WINDOW_BROUGHT_FORWARD).emit();
        return true;
      }
      log.event(Code.WINDOW_NOT_BROUGHT_FORWARD).emit();
    } catch (RuntimeException | LinkageError e) {
      log.event(Code.WINDOW_NOT_BROUGHT_FORWARD).with(Field.EXCEPTION, e).emit();
    }
    return false;
  }

  /** Asks the running instance for a launch code; empty if it does not answer with one. */
  private static Optional<String> requestLaunchCode(String host, InstanceLock.Instance instance) {
    return request(host, instance, "POST", Guard.LAUNCH_CODES_PATH)
        .map(CODE::matcher)
        .filter(Matcher::find)
        .map(m -> m.group(1));
  }

  /** Whether a window there would show another book; empty if the instance does not say. */
  private static Optional<Boolean> requestOtherBook(
      String host, InstanceLock.Instance instance, Path bookFile) {
    return request(
            host,
            instance,
            "POST",
            Guard.BOOK_CHECK_PATH,
            HttpRequest.BodyPublishers.ofString(bookFile.toAbsolutePath().toString()))
        .map(OTHER_BOOK::matcher)
        .filter(Matcher::find)
        .map(m -> Boolean.parseBoolean(m.group(1)));
  }

  /** The running instance's windows; none if it does not say, as an older build does not. */
  private static OpenWindows requestOpenWindows(String host, InstanceLock.Instance instance) {
    Optional<String> body = request(host, instance, "GET", Guard.WINDOWS_PATH);
    if (body.isEmpty()) {
      return OpenWindows.NONE;
    }
    Matcher connected = CONNECTED.matcher(body.get());
    return new OpenWindows(
        connected.find() ? Integer.parseInt(connected.group(1)) : 0,
        EXPECTED.matcher(body.get()).find());
  }

  /** The body of the running instance's 200 answer; empty for any other, or none. */
  private static Optional<String> request(
      String host, InstanceLock.Instance instance, String method, String path) {
    return request(host, instance, method, path, HttpRequest.BodyPublishers.noBody());
  }

  private static Optional<String> request(
      String host,
      InstanceLock.Instance instance,
      String method,
      String path,
      HttpRequest.BodyPublisher body) {
    HttpClient http =
        HttpClient.newBuilder()
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(REQUEST_TIMEOUT)
            .build();
    HttpRequest request =
        HttpRequest.newBuilder(URI.create(baseUrl(host, instance.port()) + path))
            .timeout(REQUEST_TIMEOUT)
            .header("Cookie", Guard.cookieName(instance.port()) + "=" + instance.token())
            .method(method, body)
            .build();
    try {
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      return response.statusCode() == 200 ? Optional.of(response.body()) : Optional.empty();
    } catch (IOException e) {
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }

  static String launchUrl(String host, int port, String code) {
    return baseUrl(host, port) + Guard.LAUNCH_PATH + "?code=" + code;
  }

  /** The loopback name the browser uses: the one the server binds, so the Host check passes. */
  private static String baseUrl(String host, int port) {
    String h = host.toLowerCase(Locale.ROOT);
    String name =
        switch (h) {
          case "localhost" -> "localhost";
          case "::1", "[::1]" -> "[::1]";
          default -> "127.0.0.1";
        };
    return "http://" + name + ":" + port;
  }

  private static StandaloneException fail(
      Log log, StandaloneException.Reason reason, Throwable cause) {
    StandaloneException e = new StandaloneException(reason, cause);
    log.event(Code.STANDALONE_FAILED)
        .with(Field.STANDALONE_REASON, reason)
        .with(Field.EXCEPTION, e)
        .emit();
    return e;
  }
}
