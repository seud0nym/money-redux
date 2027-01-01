package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.Config;
import io.github.seud0nym.moneyredux.server.ImportStarter;
import io.github.seud0nym.moneyredux.server.Mode;
import io.github.seud0nym.moneyredux.server.ServerApp;
import io.github.seud0nym.moneyredux.server.TestSocket;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class StandaloneTest {

  /** A canary in the data folder name: it must never reach a log line. */
  private static final String CANARY_DIR = "CANARY_LAUNCH_5e1d";

  private static final Standalone.Timing TIMING =
      new Standalone.Timing(Duration.ofMillis(300), Duration.ofSeconds(5));

  @TempDir Path tmp;

  private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<Standalone.Started> started = new ArrayList<>();
  private final List<WebSocket> sockets = new ArrayList<>();
  private Path dataDir;
  private Log log;

  /** Records what a launch did through its window opener and exit hook. */
  private static final class Probe {
    final List<String> urls = new CopyOnWriteArrayList<>();
    final List<Integer> exits = new CopyOnWriteArrayList<>();
    final Standalone.WindowOpener opener =
        url -> {
          urls.add(url);
          return AppWindow.Browser.CHROME;
        };
  }

  @AfterEach
  void stop() {
    for (WebSocket s : sockets) {
      s.abort();
    }
    for (Standalone.Started s : started) {
      s.shutdown();
    }
  }

  private Config config() throws IOException {
    if (dataDir == null) {
      dataDir = Files.createDirectory(tmp.resolve(CANARY_DIR));
    }
    return new Config(
        Mode.STANDALONE,
        "127.0.0.1",
        0,
        dataDir,
        true,
        dataDir.resolve("logs"),
        Duration.ofSeconds(15));
  }

  private Log log() {
    if (log == null) {
      log = Log.consoleOnly(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    }
    return log;
  }

  private Standalone.Started launchStarted(Probe p) throws Exception {
    Standalone.Launch l = Standalone.launch(config(), log(), p.opener, TIMING, p.exits::add, null);
    Standalone.Started s = assertInstanceOf(Standalone.Started.class, l);
    started.add(s);
    return s;
  }

  private static String codeOf(String url) {
    Matcher m = Pattern.compile("^http://127\\.0\\.0\\.1:(\\d+)/launch\\?code=(.+)$").matcher(url);
    assertTrue(m.matches(), "launch url shape");
    return m.group(2);
  }

  private static int portOf(String url) {
    Matcher m = Pattern.compile("^http://127\\.0\\.0\\.1:(\\d+)/launch\\?code=").matcher(url);
    assertTrue(m.find());
    return Integer.parseInt(m.group(1));
  }

  private HttpResponse<String> get(String url, String cookie) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  /** Opens the launch URL and returns the {@code name=value} cookie it sets. */
  private String openLaunchUrl(String url) throws Exception {
    HttpResponse<String> r = get(url, null);
    assertEquals(303, r.statusCode());
    return r.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
  }

  private WebSocket connect(int port, String cookie) throws Exception {
    WebSocket ws =
        TestSocket.open(
                http.newWebSocketBuilder().header("Cookie", cookie),
                URI.create("ws://127.0.0.1:" + port + ServerApp.WS_PATH))
            .ws;
    sockets.add(ws);
    return ws;
  }

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  private static boolean refusesConnections(int port) {
    try (Socket s = new Socket()) {
      s.connect(new InetSocketAddress("127.0.0.1", port), 500);
      return false;
    } catch (IOException e) {
      return true;
    }
  }

  private boolean lockFileAbsentOrEmpty() throws IOException {
    Path f = dataDir.resolve(InstanceLock.FILE_NAME);
    return !Files.exists(f) || Files.size(f) == 0;
  }

  // ---- first launch ----

  @Test
  void firstLaunchStartsAndOpensAWindowOnALaunchUrlOnLoopback() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    assertTrue(s.port() > 0);
    assertEquals(1, p.urls.size());
    assertTrue(p.urls.get(0).startsWith("http://127.0.0.1:" + s.port() + "/launch?code="));
  }

  @Test
  void openingTheLaunchUrlSetsTheTokenCookieThatOpensTheApi() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    String cookie = openLaunchUrl(p.urls.get(0));
    assertTrue(cookie.startsWith(Guard.cookieName(s.port()) + "="));
    assertEquals(200, get("http://127.0.0.1:" + s.port() + "/api/health", cookie).statusCode());
    assertEquals(401, get("http://127.0.0.1:" + s.port() + "/api/health", null).statusCode());
  }

  @Test
  void theLockFileHoldsThePortPidAndTheCookieToken() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    String cookie = openLaunchUrl(p.urls.get(0));
    InstanceLock.Instance i = InstanceLock.read(dataDir).orElseThrow();
    assertEquals(s.port(), i.port());
    assertEquals(ProcessHandle.current().pid(), i.pid());
    assertEquals(cookie.substring(cookie.indexOf('=') + 1), i.token());
  }

  // ---- the book ----

  @Test
  void aLaunchWithNoBookFileCreatesNoFileAndReportsNoBook() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    String cookie = openLaunchUrl(p.urls.get(0));
    assertFalse(Files.exists(config().bookFile()), "no book is made at launch");
    HttpResponse<String> state = get("http://127.0.0.1:" + s.port() + "/api/book/state", cookie);
    assertEquals(200, state.statusCode());
    assertTrue(state.body().contains("\"state\":\"NO_BOOK\""), state.body());
    assertTrue(state.body().contains("\"encrypted\":false"), state.body());
    assertEquals(423, get("http://127.0.0.1:" + s.port() + "/api/accounts", cookie).statusCode());
    assertFalse(Files.exists(config().bookFile()));
  }

  private static final String CANARY_PASSWORD = "CANARY_PASSWORD_4d2e";

  private void makeEncryptedBook() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(config().bookFile(), dataKey, log()).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(CANARY_PASSWORD))
        .writeFirst(config().bookFile(), log());
  }

  /** A plain book, as a setup without a password makes it: opened at launch, unlocked. */
  private void makePlainBook() throws Exception {
    Book.create(config().bookFile(), log()).close();
  }

  private HttpResponse<String> postJson(String url, String cookie, String body) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create(url))
            .header("Cookie", cookie)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void aLaunchOverAnEncryptedBookStartsLockedAndASlowUnlockDoesNotStopTheServer() throws Exception {
    makeEncryptedBook();
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    String base = "http://127.0.0.1:" + s.port();
    String cookie = openLaunchUrl(p.urls.get(0));
    HttpResponse<String> state = get(base + "/api/book/state", cookie);
    assertTrue(state.body().contains("\"state\":\"LOCKED\""), state.body());
    assertTrue(state.body().contains("\"encrypted\":true"), state.body());
    assertEquals(423, get(base + "/api/accounts", cookie).statusCode());

    // The window connects while the book is locked and stays open past the grace period (300 ms):
    // a slow unlock must not let the idle shutdown stop the server.
    connect(s.port(), cookie);
    Thread.sleep(1000);
    assertFalse(refusesConnections(s.port()), "the server is still up");
    assertTrue(p.exits.isEmpty());

    HttpResponse<String> unlocked =
        postJson(base + "/api/book/unlock", cookie, "{\"password\":\"" + CANARY_PASSWORD + "\"}");
    assertEquals(200, unlocked.statusCode(), unlocked.body());
    assertEquals(200, get(base + "/api/accounts", cookie).statusCode());
    assertFalse(buffer.toString(StandardCharsets.UTF_8).contains(CANARY_PASSWORD));
  }

  @Test
  void aSecondLaunchWhileLockedOpensAWindowWhoseCookieSeesStateLocked() throws Exception {
    makeEncryptedBook();
    Probe first = new Probe();
    Standalone.Started s = launchStarted(first);
    Probe second = new Probe();
    Standalone.Launch l =
        Standalone.launch(config(), log(), second.opener, TIMING, second.exits::add, null);
    assertInstanceOf(Standalone.Reused.class, l);
    assertEquals(1, second.urls.size());
    String cookie = openLaunchUrl(second.urls.get(0));
    HttpResponse<String> state = get("http://127.0.0.1:" + s.port() + "/api/book/state", cookie);
    assertEquals(200, state.statusCode());
    assertTrue(state.body().contains("\"state\":\"LOCKED\""), state.body());
  }

  private String landingOf(String launchUrl) throws Exception {
    return get(launchUrl, null).headers().firstValue("location").orElseThrow();
  }

  private String launchAgain() throws Exception {
    Probe p = new Probe();
    Standalone.launch(config(), log(), p.opener, TIMING, p.exits::add, null);
    return p.urls.get(0);
  }

  @Test
  void onlyALaunchThatFindsAnUnlockedEncryptedBookWithNoWindowSaysSo() throws Exception {
    makeEncryptedBook();
    Probe first = new Probe();
    // A grace long enough that the server outlasts the launches below.
    Standalone.Timing patient =
        new Standalone.Timing(Duration.ofSeconds(30), TIMING.firstConnect());
    Standalone.Launch started =
        Standalone.launch(config(), log(), first.opener, patient, first.exits::add, null);
    Standalone.Started s = assertInstanceOf(Standalone.Started.class, started);
    try {
      String base = "http://127.0.0.1:" + s.port();
      assertEquals("/", landingOf(first.urls.get(0)));
      String cookie = openLaunchUrl(launchAgain());
      WebSocket window = connect(s.port(), cookie);
      assertEquals("/", landingOf(launchAgain()), "locked, window open");
      HttpResponse<String> unlocked =
          postJson(base + "/api/book/unlock", cookie, "{\"password\":\"" + CANARY_PASSWORD + "\"}");
      assertEquals(200, unlocked.statusCode(), unlocked.body());
      assertEquals("/", landingOf(launchAgain()), "unlocked, window open");

      window.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
      // The server hears of the close a moment after it is sent.
      await(
          "the window to be gone",
          () -> {
            try {
              return landingOf(launchAgain()).equals(Guard.STILL_UNLOCKED_TARGET);
            } catch (Exception e) {
              throw new AssertionError(e);
            }
          });
    } finally {
      s.shutdown();
    }
  }

  @Test
  void aPlainBookWithNoWindowIsNotSaidToBeStillUnlocked() throws Exception {
    makePlainBook();
    Probe first = new Probe();
    launchStarted(first);
    assertEquals("/", landingOf(launchAgain()));
  }

  @Test
  void aLaunchRegistersTheImportRoutesAndMakesItsTempFolderUnderTheDataFolder() throws Exception {
    makePlainBook();
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    String cookie = openLaunchUrl(p.urls.get(0));
    HttpResponse<String> r = get("http://127.0.0.1:" + s.port() + "/api/import", cookie);
    assertEquals(200, r.statusCode());
    assertTrue(Files.isDirectory(dataDir.resolve(ImportStarter.TEMP_DIR)));
  }

  @Test
  void shutdownClosesTheBookSoItsLogIsCheckpointed() throws Exception {
    makePlainBook();
    Standalone.Started s = launchStarted(new Probe());
    assertTrue(s.shutdown());
    assertTrue(buffer.toString(StandardCharsets.UTF_8).contains("book.closed"));
  }

  @Test
  void aBookThatCannotBeOpenedStopsTheLaunchWithoutLeavingTheLockHeld() throws Exception {
    Files.createDirectory(config().bookFile());
    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () -> Standalone.launch(config(), log(), new Probe().opener, TIMING, c -> {}, null));
    assertEquals(StandaloneException.Reason.START_FAILED, e.reason());
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("NOT_FOUND"));
    assertFalse(logged.contains(CANARY_DIR), "no path in the log");
    assertTrue(lockFileAbsentOrEmpty());
  }

  @Test
  void aLaunchOverADamagedBookStartsWithItsWindowAndStateDamaged() throws Exception {
    Files.writeString(config().bookFile(), "not a book");
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    assertEquals(1, p.urls.size());
    String cookie = openLaunchUrl(p.urls.get(0));
    HttpResponse<String> state = get("http://127.0.0.1:" + s.port() + "/api/book/state", cookie);
    assertTrue(state.body().contains("\"state\":\"DAMAGED\""), state.body());
    assertTrue(state.body().contains("\"encrypted\":false"), state.body());
    assertEquals(423, get("http://127.0.0.1:" + s.port() + "/api/accounts", cookie).statusCode());
    assertEquals("not a book", Files.readString(config().bookFile()));
    assertFalse(buffer.toString(StandardCharsets.UTF_8).contains(CANARY_DIR), "no path in the log");
  }

  // ---- no app-mode browser (issue #60) ----

  /** An opener whose browser check passed but whose browser is gone when the window opens. */
  private static Standalone.WindowOpener noBrowser(List<String> urls) {
    return url -> {
      urls.add(url);
      throw new AppWindow.NoBrowserException();
    };
  }

  /** An opener whose browser check finds nothing; it must never be asked to open a window. */
  private static Standalone.WindowOpener noBrowserInstalled(List<String> urls) {
    return new Standalone.WindowOpener() {
      @Override
      public AppWindow.Browser open(String url) {
        urls.add(url);
        throw new AssertionError("open must not be called without a browser");
      }

      @Override
      public boolean canOpen() {
        return false;
      }
    };
  }

  @Test
  void aFirstLaunchThatCannotPrepareItsProfileStopsBeforeTheBookOpensOrTheLockFileIsPublished()
      throws Exception {
    List<String> urls = new CopyOnWriteArrayList<>();
    Standalone.WindowOpener opener =
        new Standalone.WindowOpener() {
          @Override
          public AppWindow.Browser open(String url) {
            urls.add(url);
            throw new AssertionError("open must not be called");
          }

          @Override
          public void prepare() throws java.io.IOException {
            throw new AppWindow.ProfileResetException();
          }
        };
    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () -> Standalone.launch(config(), log(), opener, TIMING, c -> {}, null));
    assertEquals(StandaloneException.Reason.PROFILE_RESET_FAILED, e.reason());
    assertTrue(urls.isEmpty(), "no window was opened");
    assertTrue(lockFileAbsentOrEmpty(), "nothing published, and the lock is let go");
    assertFalse(Files.exists(config().bookFile()), "the book was not opened");
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("PROFILE_RESET_FAILED"));
    assertFalse(logged.contains(CANARY_DIR), "no path in the log");
  }

  @Test
  void aFirstLaunchWithNoBrowserStopsBeforeTheBookOpensOrTheLockFileIsPublished() throws Exception {
    List<String> urls = new CopyOnWriteArrayList<>();
    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () ->
                Standalone.launch(
                    config(), log(), noBrowserInstalled(urls), TIMING, c -> {}, null));
    assertEquals(StandaloneException.Reason.NO_BROWSER, e.reason());
    // No launch code was made and no second launch could have been told of this instance.
    assertTrue(urls.isEmpty(), "no window was opened");
    assertTrue(lockFileAbsentOrEmpty(), "nothing published, and the lock is let go");
    assertFalse(Files.exists(config().bookFile()), "the book was not opened");
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("NO_BROWSER"));
    assertFalse(logged.contains("server.started"));
    assertFalse(logged.contains(CANARY_DIR), "no path in the log");
  }

  @Test
  void withOpenWindowFalseNoBrowserIsNeeded() throws Exception {
    List<String> urls = new CopyOnWriteArrayList<>();
    Standalone.Started s =
        assertInstanceOf(
            Standalone.Started.class,
            Standalone.launch(
                withOpenWindow(config(), false),
                log(),
                noBrowserInstalled(urls),
                TIMING,
                c -> {},
                null));
    started.add(s);
    assertTrue(s.port() > 0);
    assertTrue(urls.isEmpty());
  }

  @Test
  void aBrowserGoneByTheTimeTheFirstWindowOpensKeepsTheServerUpForASecondLaunch() throws Exception {
    List<String> urls = new CopyOnWriteArrayList<>();
    Standalone.Started s =
        assertInstanceOf(
            Standalone.Started.class,
            Standalone.launch(config(), log(), noBrowser(urls), TIMING, c -> {}, null));
    started.add(s);
    assertEquals(1, urls.size());
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("window.open_failed"));
    assertFalse(logged.contains("standalone.failed"));
    assertFalse(logged.contains(codeOf(urls.get(0))), "no launch code in the log");
    // Like any other first-window failure: the server keeps its first-window allowance, so a
    // second launch that was already given a launch code can still connect its window.
    Probe second = new Probe();
    assertInstanceOf(
        Standalone.Reused.class,
        Standalone.launch(config(), log(), second.opener, TIMING, second.exits::add, null));
    assertEquals(s.port(), portOf(second.urls.get(0)));
    assertFalse(refusesConnections(s.port()));
  }

  @Test
  void aSecondLaunchWithNoBrowserAsksForNoCodeAndLeavesTheRunningServerUp() throws Exception {
    Standalone.Started s = launchStarted(new Probe());
    List<String> urls = new CopyOnWriteArrayList<>();
    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () ->
                Standalone.launch(
                    config(), log(), noBrowserInstalled(urls), TIMING, c -> {}, null));
    assertEquals(StandaloneException.Reason.NO_BROWSER, e.reason());
    assertTrue(urls.isEmpty(), "no window was opened");
    assertFalse(refusesConnections(s.port()), "the running server is untouched");
    assertTrue(buffer.toString(StandardCharsets.UTF_8).contains("NO_BROWSER"));
  }

  @Test
  void aSecondLaunchWhoseBrowserIsGoneByTheTimeItOpensReportsNoBrowser() throws Exception {
    Standalone.Started s = launchStarted(new Probe());
    List<String> urls = new CopyOnWriteArrayList<>();
    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () -> Standalone.launch(config(), log(), noBrowser(urls), TIMING, c -> {}, null));
    assertEquals(StandaloneException.Reason.NO_BROWSER, e.reason());
    assertEquals(1, urls.size());
    assertFalse(refusesConnections(s.port()), "the running server is untouched");
  }

  @Test
  void noBrowserHasItsOwnExitCodeSoALauncherCanShowIt() {
    assertEquals(3, StandaloneException.Reason.NO_BROWSER.exitCode());
    for (StandaloneException.Reason r : StandaloneException.Reason.values()) {
      if (r != StandaloneException.Reason.NO_BROWSER) {
        assertEquals(1, r.exitCode(), r.name());
      }
    }
  }

  // ---- second launch ----

  @Test
  void withOpenWindowFalseTheServerStartsWithoutAWindowAndASecondLaunchOpensOne() throws Exception {
    Probe first = new Probe();
    Config noWindow = withOpenWindow(config(), false);
    Standalone.Started s =
        assertInstanceOf(
            Standalone.Started.class,
            Standalone.launch(noWindow, log(), first.opener, TIMING, first.exits::add, null));
    started.add(s);
    assertTrue(s.port() > 0);
    assertTrue(first.urls.isEmpty(), "no window, so no launch URL is made");

    Probe second = new Probe();
    // Even with the setting off, a launch that finds a server running opens its window.
    Standalone.Launch l =
        Standalone.launch(noWindow, log(), second.opener, TIMING, second.exits::add, null);
    assertInstanceOf(Standalone.Reused.class, l);
    assertEquals(1, second.urls.size());
    assertEquals(s.port(), portOf(second.urls.get(0)));
  }

  // ---- a browser installed while the server runs (issue #264) ----

  /** The real app window as on Linux, with a stand-in browser that can appear later. */
  private static final class LateBrowser implements Standalone.WindowOpener {
    final AtomicBoolean installed = new AtomicBoolean();
    final Path bin;
    final AppWindow window;

    LateBrowser(Path bin, Path profiles) {
      this.bin = bin;
      this.window = new AppWindow(profiles);
    }

    private Map<String, String> env() {
      return Map.of("PATH", bin.toString());
    }

    @Override
    public boolean canOpen() {
      return window.canOpen("Linux", env(), bin, p -> installed.get());
    }

    @Override
    public void prepare() throws IOException {
      window.prepare("Linux");
    }

    @Override
    public boolean isPrepared() {
      return window.isPrepared("Linux");
    }

    @Override
    public AppWindow.Browser open(String url) throws IOException {
      return window.open(url, "Linux", env(), bin, p -> installed.get());
    }
  }

  @Test
  @DisabledOnOs(OS.WINDOWS) // the stand-in browser is a shell script
  void aBrowserInstalledAfterTheFirstLaunchOpensOnAPreparedProfile() throws Exception {
    Path bin = Files.createDirectory(tmp.resolve("bin"));
    Path profiles = config().dataDir().resolve("browser");
    Path oldFile = Files.createDirectories(profiles.resolve("chrome")).resolve("old.txt");
    Files.writeString(oldFile, "CANARY_OLD");
    LateBrowser opener = new LateBrowser(bin, profiles);
    Config noWindow = withOpenWindow(config(), false);
    started.add(
        assertInstanceOf(
            Standalone.Started.class,
            Standalone.launch(noWindow, log(), opener, TIMING, c -> {}, null)));

    // The stand-in records whether the profile it was started with is marked and seeded.
    Path seen = tmp.resolve("seen.txt");
    Path script = bin.resolve("google-chrome");
    Files.writeString(
        script,
        """
        #!/bin/sh
        for a in "$@"; do case "$a" in --user-data-dir=*) p="${a#--user-data-dir=}";; esac; done
        cat "$p/%s" "$p/Default/Preferences" > "%s.tmp"
        mv "%s.tmp" "%s"
        """
            .formatted(AppWindow.SETTINGS_MARKER, seen, seen, seen));
    assertTrue(script.toFile().setExecutable(true));
    opener.installed.set(true);

    assertInstanceOf(
        Standalone.Reused.class, Standalone.launch(noWindow, log(), opener, TIMING, c -> {}, null));
    await("the stand-in browser", () -> Files.exists(seen));
    assertEquals(AppWindow.SETTINGS_VERSION + "\n" + AppWindow.PREFERENCES, Files.readString(seen));
    assertFalse(Files.exists(oldFile), "the unprepared profile was replaced by the first launch");
  }

  @Test
  void aSecondLaunchNeverOpensOrResetsAProfileOfOtherSettings() throws Exception {
    Path profiles = config().dataDir().resolve("browser");
    LateBrowser opener = new LateBrowser(tmp.resolve("bin"), profiles);
    Config noWindow = withOpenWindow(config(), false);
    Standalone.Started s =
        assertInstanceOf(
            Standalone.Started.class,
            Standalone.launch(noWindow, log(), opener, TIMING, c -> {}, null));
    started.add(s);
    // As if a server of another build were running, with its window open on the profile.
    Path marker = profiles.resolve("chrome").resolve(AppWindow.SETTINGS_MARKER);
    Files.writeString(marker, "1\n");
    Path inUse = Files.writeString(profiles.resolve("chrome").resolve("in-use.txt"), "CANARY_USE");
    opener.installed.set(true);

    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () -> Standalone.launch(noWindow, log(), opener, TIMING, c -> {}, null));
    assertEquals(StandaloneException.Reason.PROFILE_NOT_PREPARED, e.reason());
    assertEquals("CANARY_USE", Files.readString(inUse), "the profile is left as it was");
    assertEquals("1\n", Files.readString(marker));
    assertFalse(refusesConnections(s.port()), "the running server is untouched");
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("PROFILE_NOT_PREPARED"));
    assertFalse(logged.contains("window.opened"));
    assertFalse(logged.contains("CANARY"), "no path or content in the log");
  }

  @Test
  void aProfileFoundUnpreparedAsTheWindowOpensIsReportedAsThat() throws Exception {
    Standalone.Started s = launchStarted(new Probe());
    StandaloneException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            StandaloneException.class,
            () ->
                Standalone.launch(
                    config(),
                    log(),
                    url -> {
                      throw new AppWindow.ProfileNotPreparedException();
                    },
                    TIMING,
                    c -> {},
                    null));
    assertEquals(StandaloneException.Reason.PROFILE_NOT_PREPARED, e.reason());
    assertFalse(refusesConnections(s.port()), "the running server is untouched");
  }

  private static Config withOpenWindow(Config c, boolean open) {
    return new Config(
        c.mode(),
        c.host(),
        c.port(),
        c.dataDir(),
        c.dataDirConfigured(),
        c.logDir(),
        c.bookFile(),
        c.shutdownGrace(),
        c.access(),
        open);
  }

  @Test
  void aSecondLaunchOnTheSameFolderReusesTheRunningInstance() throws Exception {
    Probe first = new Probe();
    Standalone.Started s = launchStarted(first);
    Probe second = new Probe();
    Standalone.Launch l =
        Standalone.launch(config(), log(), second.opener, TIMING, second.exits::add, null);
    Standalone.Reused reused = assertInstanceOf(Standalone.Reused.class, l);
    assertEquals(s.port(), reused.port());
    assertEquals(1, second.urls.size());
    assertEquals(s.port(), portOf(second.urls.get(0)));
    assertEquals(s.port(), InstanceLock.read(dataDir).orElseThrow().port(), "no other server");
    assertTrue(second.exits.isEmpty());
  }

  /** The config of a launch that names {@code bookFile} as its book. */
  private Config naming(Path bookFile) throws IOException {
    Config c = config();
    return new Config(
        c.mode(),
        c.host(),
        c.port(),
        c.dataDir(),
        c.dataDirConfigured(),
        c.logDir(),
        bookFile,
        true,
        c.shutdownGrace(),
        c.access(),
        c.openWindow(),
        c.allowSharedDataDir(),
        c.allowPlainSecrets(),
        c.bookKeyFile(),
        c.newWindow(),
        c.oidc());
  }

  private Standalone.Launch launch(Config config, Standalone.WindowOpener opener) {
    return Standalone.launch(config, log(), opener, TIMING, _ -> {}, null);
  }

  @Test
  void aSecondLaunchNamingTheBookThatIsOpenOpensAWindow() throws Exception {
    Probe first = new Probe();
    Standalone.Started running = launchStarted(first);
    Probe second = new Probe();
    Path book = config().bookFile();

    Standalone.Launch l = launch(naming(book), second.opener);

    assertEquals(running.port(), assertInstanceOf(Standalone.Reused.class, l).port());
    assertEquals(1, second.urls.size());
  }

  @Test
  void aSecondLaunchNamingAnotherBookIsRefusedAndOpensNoWindow() throws Exception {
    Probe first = new Probe();
    Standalone.Started running = launchStarted(first);
    Probe second = new Probe();
    Path other = tmp.resolve("CANARY_OTHER_BOOK_77.sqlite");

    StandaloneException e =
        assertThrows(StandaloneException.class, () -> launch(naming(other), second.opener));

    assertEquals(StandaloneException.Reason.OTHER_BOOK, e.reason());
    assertEquals(1, e.reason().exitCode());
    assertTrue(second.urls.isEmpty());
    assertFalse(refusesConnections(running.port()), "the running instance stays up");
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("OTHER_BOOK"));
    assertFalse(logged.contains("CANARY_OTHER_BOOK_77"));
    assertFalse(logged.contains(CANARY_DIR));
  }

  @Test
  void aSecondLaunchNamingAnotherBookBringsNoWindowForward() throws Exception {
    Desktop desktop = new Desktop(() -> true);
    Standalone.Launch l = launch(config(), desktop);
    started.add(assertInstanceOf(Standalone.Started.class, l));
    String cookie = openLaunchUrl(desktop.urls.get(0));
    connect(l.port(), cookie);

    assertThrows(
        StandaloneException.class, () -> launch(naming(tmp.resolve("other.sqlite")), desktop));

    assertEquals(0, desktop.asked.get());
    assertEquals(1, desktop.urls.size());
  }

  @Test
  void theSecondLaunchUrlCodeWorksOnceAndTheFirstWindowsCodeIsSeparate() throws Exception {
    Probe first = new Probe();
    launchStarted(first);
    Probe second = new Probe();
    Standalone.launch(config(), log(), second.opener, TIMING, second.exits::add, null);
    String url = second.urls.get(0);
    assertNotEquals(codeOf(first.urls.get(0)), codeOf(url));
    assertEquals(303, get(url, null).statusCode());
    assertEquals(403, get(url, null).statusCode());
  }

  private static void assertNotEquals(String a, String b) {
    assertFalse(a.equals(b));
  }

  // ---- bringing the open window forward (issue #541) ----

  /** An opener on a system where a window can be brought forward, or refuses to be. */
  private static final class Desktop implements Standalone.WindowOpener {
    final List<String> urls = new CopyOnWriteArrayList<>();
    final AtomicInteger asked = new AtomicInteger();
    final BooleanSupplier comesForward;

    Desktop(BooleanSupplier comesForward) {
      this.comesForward = comesForward;
    }

    @Override
    public AppWindow.Browser open(String url) {
      urls.add(url);
      return AppWindow.Browser.EDGE;
    }

    @Override
    public boolean canBringForward() {
      return true;
    }

    @Override
    public boolean bringForward() {
      asked.incrementAndGet();
      return comesForward.getAsBoolean();
    }
  }

  private Standalone.Launch launchWith(Standalone.WindowOpener opener, boolean newWindow)
      throws Exception {
    Config c = config();
    Config asked =
        new Config(
            c.mode(),
            c.host(),
            c.port(),
            c.dataDir(),
            c.dataDirConfigured(),
            c.logDir(),
            c.bookFile(),
            c.bookFileConfigured(),
            c.shutdownGrace(),
            c.access(),
            c.openWindow(),
            c.allowSharedDataDir(),
            c.allowPlainSecrets(),
            c.bookKeyFile(),
            newWindow,
            null);
    return Standalone.launch(asked, log(), opener, TIMING, code -> {}, null);
  }

  /** Starts the server with one window connected. */
  private Standalone.Started startWithAWindow() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    connect(s.port(), openLaunchUrl(p.urls.get(0)));
    return s;
  }

  @Test
  void aSecondLaunchBringsTheOpenWindowForwardAndOpensNone() throws Exception {
    Standalone.Started s = startWithAWindow();
    Desktop desktop = new Desktop(() -> true);
    Standalone.Launch l = launchWith(desktop, false);
    assertEquals(s.port(), assertInstanceOf(Standalone.Reused.class, l).port());
    assertEquals(1, desktop.asked.get());
    assertTrue(desktop.urls.isEmpty(), "no window was opened");
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("window.brought_forward"));
    assertTrue(logged.contains("standalone.instance_reused"));
    assertFalse(logged.contains("CANARY"), "no path in the log");
  }

  @Test
  void aWindowThatDoesNotComeForwardIsJoinedByANewOne() throws Exception {
    startWithAWindow();
    Desktop desktop = new Desktop(() -> false);
    assertInstanceOf(Standalone.Reused.class, launchWith(desktop, false));
    assertEquals(1, desktop.asked.get());
    assertEquals(1, desktop.urls.size());
    assertTrue(buffer.toString(StandardCharsets.UTF_8).contains("window.not_brought_forward"));
  }

  @Test
  void aFailureToBringTheWindowForwardOpensANewOneAndLogsNoMessage() throws Exception {
    startWithAWindow();
    Desktop desktop =
        new Desktop(
            () -> {
              throw new IllegalStateException("CANARY_TITLE");
            });
    assertInstanceOf(Standalone.Reused.class, launchWith(desktop, false));
    assertEquals(1, desktop.urls.size());
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("window.not_brought_forward"));
    assertTrue(logged.contains("IllegalStateException"));
    assertFalse(logged.contains("CANARY"), "no message or path in the log");
  }

  @Test
  void aLaunchAskedForANewWindowOpensOneBesideTheOpenOne() throws Exception {
    startWithAWindow();
    Desktop desktop = new Desktop(() -> true);
    assertInstanceOf(Standalone.Reused.class, launchWith(desktop, true));
    assertEquals(0, desktop.asked.get());
    assertEquals(1, desktop.urls.size());
  }

  @Test
  void aLaunchInTheShutdownGraceOpensAWindowAtOnce() throws Exception {
    Probe p = new Probe();
    Standalone.Timing patient =
        new Standalone.Timing(Duration.ofSeconds(30), TIMING.firstConnect());
    Standalone.Started s =
        assertInstanceOf(
            Standalone.Started.class,
            Standalone.launch(config(), log(), p.opener, patient, p.exits::add, null));
    started.add(s);
    String cookie = openLaunchUrl(p.urls.get(0));
    WebSocket window = connect(s.port(), cookie);
    String windows = "http://127.0.0.1:" + s.port() + Guard.WINDOWS_PATH;
    window.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    await(
        "the window to be gone",
        () -> {
          try {
            return get(windows, cookie).body().contains("\"connected\":0");
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
    Desktop desktop = new Desktop(() -> true);
    long before = System.nanoTime();
    assertInstanceOf(Standalone.Reused.class, launchWith(desktop, false));
    assertTrue(Duration.ofNanos(System.nanoTime() - before).toSeconds() < 5, "it does not wait");
    assertEquals(0, desktop.asked.get(), "no window is connected");
    assertEquals(1, desktop.urls.size());
    assertEquals(s.port(), portOf(desktop.urls.get(0)));
  }

  /** What a second launch is told at the moment the first one logs {@code server.started}. */
  private String windowsAsTheServerStarts(boolean openWindow) throws Exception {
    Config c = withOpenWindow(config(), openWindow);
    AtomicReference<String> told = new AtomicReference<>();
    PrintStream console =
        new PrintStream(buffer, true, StandardCharsets.UTF_8) {
          @Override
          public void println(String line) {
            super.println(line);
            if (line.contains("server.started")) {
              InstanceLock.Instance i = InstanceLock.read(c.dataDir()).orElseThrow();
              try {
                told.set(
                    get(
                            "http://127.0.0.1:" + i.port() + Guard.WINDOWS_PATH,
                            Guard.cookieName(i.port()) + "=" + i.token())
                        .body());
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            }
          }
        };
    log = Log.consoleOnly(console);
    Standalone.Launch l = Standalone.launch(c, log, new Probe().opener, TIMING, code -> {}, null);
    started.add(assertInstanceOf(Standalone.Started.class, l));
    return told.get();
  }

  @Test
  void theFirstWindowIsAnnouncedBeforeASecondLaunchCanFindTheServer() throws Exception {
    assertEquals("{\"connected\":0,\"expected\":true}", windowsAsTheServerStarts(true));
  }

  @Test
  void aServerStartedWithoutAWindowAnnouncesNone() throws Exception {
    assertEquals("{\"connected\":0,\"expected\":false}", windowsAsTheServerStarts(false));
  }

  @Test
  void aLaunchWhileTheFirstWindowIsStillOpeningWaitsForItAndOpensNone() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    Desktop desktop = new Desktop(() -> true);
    CompletableFuture<Standalone.Launch> second =
        CompletableFuture.supplyAsync(
            () -> {
              try {
                return launchWith(desktop, false);
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            });
    Thread.sleep(700);
    assertFalse(second.isDone(), "it waits for the announced window");
    connect(s.port(), openLaunchUrl(p.urls.get(0)));
    assertInstanceOf(Standalone.Reused.class, second.get(8, TimeUnit.SECONDS));
    assertEquals(1, desktop.asked.get());
    assertTrue(desktop.urls.isEmpty());
  }

  // ---- grace shutdown ----

  @Test
  void whenTheLastWindowClosesAndNoneReturnsTheServerShutsDownCleanly() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    AtomicBoolean closed = new AtomicBoolean();
    s.onShutdown(() -> closed.set(true));
    int port = s.port();
    String cookie = openLaunchUrl(p.urls.get(0));
    WebSocket ws = connect(port, cookie);
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);

    await("exit", () -> !p.exits.isEmpty());
    assertEquals(List.of(0), p.exits);
    assertTrue(refusesConnections(port));
    assertTrue(lockFileAbsentOrEmpty());
    assertEquals(java.util.Optional.empty(), InstanceLock.read(dataDir));
    assertTrue(closed.get(), "registered resource closed");
  }

  @Test
  void aWindowReconnectingInsideTheGraceKeepsTheServerUp() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    int port = s.port();
    String cookie = openLaunchUrl(p.urls.get(0));
    WebSocket first = connect(port, cookie);
    first.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    connect(port, cookie);
    Thread.sleep(900); // three times the grace
    assertTrue(p.exits.isEmpty(), "must not exit while a window is connected");
    assertEquals(200, get("http://127.0.0.1:" + port + "/api/health", cookie).statusCode());
  }

  @Test
  void aWindowThatNeverConnectsEndsTheServerAfterTheFirstConnectAllowance() throws Exception {
    Probe p = new Probe();
    Standalone.Launch l =
        Standalone.launch(
            config(),
            log(),
            p.opener,
            new Standalone.Timing(Duration.ofSeconds(5), Duration.ofMillis(300)),
            p.exits::add,
            null);
    started.add((Standalone.Started) l);
    await("exit", () -> !p.exits.isEmpty());
    assertEquals(List.of(0), p.exits);
  }

  @Test
  void aServerSlowToStartDoesNotUseUpTheFirstConnectAllowance() throws Exception {
    // The allowance is for the window to arrive, so it cannot run out before there is a window:
    // a start slower than it (a busy CI runner) must neither stop the server nor fail the launch.
    Probe p = new Probe();
    Standalone.Launch l =
        Standalone.launch(
            config(),
            log(),
            p.opener,
            new Standalone.Timing(Duration.ofSeconds(5), Duration.ofMillis(300)),
            p.exits::add,
            cfg -> sleep(Duration.ofMillis(900)));
    started.add(assertInstanceOf(Standalone.Started.class, l));
    assertEquals(1, p.urls.size(), "the window was opened");
    await("exit", () -> !p.exits.isEmpty());
    assertEquals(List.of(0), p.exits);
  }

  @Test
  void aSlowStartAfterTheLockFileIsPublishedDoesNotUseUpTheFirstConnectAllowance()
      throws Exception {
    // server.started is logged between the lock file and the launch code (issue #584).
    PrintStream slow =
        new PrintStream(buffer, true, StandardCharsets.UTF_8) {
          @Override
          public void println(String line) {
            super.println(line);
            if (line.contains("server.started")) {
              sleep(Duration.ofMillis(900));
            }
          }
        };
    Probe p = new Probe();
    Standalone.Launch l =
        Standalone.launch(
            config(),
            Log.consoleOnly(slow),
            p.opener,
            new Standalone.Timing(Duration.ofSeconds(5), Duration.ofMillis(300)),
            p.exits::add,
            null);
    started.add(assertInstanceOf(Standalone.Started.class, l));
    assertEquals(1, p.urls.size(), "the window was opened");
    await("exit", () -> !p.exits.isEmpty());
    assertEquals(List.of(0), p.exits);
  }

  private static void sleep(Duration time) {
    try {
      Thread.sleep(time.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }

  @Test
  void theFirstWindowKeepsItsFirstConnectAllowanceAfterTheInitialLaunchCode() throws Exception {
    // The initial launch code must not cut the first window's allowance down to the grace.
    Probe p = new Probe();
    Standalone.Launch l =
        Standalone.launch(
            config(),
            log(),
            p.opener,
            new Standalone.Timing(Duration.ofMillis(200), Duration.ofSeconds(5)),
            p.exits::add,
            null);
    Standalone.Started s = (Standalone.Started) l;
    started.add(s);
    Thread.sleep(800);
    assertTrue(p.exits.isEmpty(), "server stopped before the first window's allowance");
    String cookie = openLaunchUrl(p.urls.get(0));
    WebSocket ws = connect(s.port(), cookie);
    Thread.sleep(600);
    assertTrue(p.exits.isEmpty());
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    await("exit", () -> !p.exits.isEmpty());
  }

  // ---- shutdown() ----

  @Test
  void shutdownIsIdempotentAndALaterLaunchStartsAFreshServer() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    int oldPort = s.port();
    assertTrue(s.shutdown());
    s.shutdown(); // a second call must not throw
    assertTrue(refusesConnections(oldPort));
    assertTrue(lockFileAbsentOrEmpty());

    Probe again = new Probe();
    Standalone.Started fresh = launchStarted(again);
    assertTrue(refusesConnections(oldPort) || fresh.port() == oldPort);
    assertEquals(fresh.port(), InstanceLock.read(dataDir).orElseThrow().port());
    assertEquals(1, again.urls.size());
    assertEquals(303, get(again.urls.get(0), null).statusCode());
  }

  @Test
  void shutdownClosesRegisteredResourcesNewestFirst() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    List<String> order = new ArrayList<>();
    s.onShutdown(() -> order.add("first"));
    s.onShutdown(() -> order.add("second"));
    s.shutdown();
    assertEquals(List.of("second", "first"), order);
  }

  @Test
  void aFailingResourceMakesShutdownReportFailureButTheRestStillRun() throws Exception {
    Probe p = new Probe();
    Standalone.Started s = launchStarted(p);
    AtomicBoolean laterClosed = new AtomicBoolean();
    s.onShutdown(() -> laterClosed.set(true));
    s.onShutdown(
        () -> {
          throw new IllegalStateException("CANARY_CLOSE_FAILURE_0001");
        });
    assertFalse(s.shutdown());
    assertTrue(laterClosed.get());
    assertTrue(lockFileAbsentOrEmpty());
    // The failed step is logged by class name only, never its message.
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("server.shutdown_step_failed"));
    assertFalse(logged.contains("CANARY_CLOSE_FAILURE_0001"));
  }

  // ---- privacy ----

  @Test
  void noCanaryTokenOrLaunchCodeReachesTheLogsThroughALaunchAndShutdown() throws Exception {
    Probe first = new Probe();
    Standalone.Started s = launchStarted(first);
    Probe second = new Probe();
    Standalone.launch(config(), log(), second.opener, TIMING, second.exits::add, null);
    String cookie = openLaunchUrl(first.urls.get(0));
    String token = cookie.substring(cookie.indexOf('=') + 1);
    String code1 = codeOf(first.urls.get(0));
    String code2 = codeOf(second.urls.get(0));
    WebSocket ws = connect(s.port(), cookie);
    ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    await("exit", () -> !first.exits.isEmpty());
    s.shutdown();

    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains(CANARY_DIR), "folder name leaked");
    assertFalse(logged.contains(token), "token leaked");
    assertFalse(logged.contains(code1), "launch code leaked");
    assertFalse(logged.contains(code2), "launch code leaked");
  }

  /** Where the lock file goes, in a data folder that has a canary in its name. */
  private Path lockName() throws IOException {
    return config().dataDir().resolve(InstanceLock.FILE_NAME);
  }

  private void assertLockRefused() throws IOException {
    Probe p = new Probe();
    Config config = config();
    StandaloneException e = assertThrows(StandaloneException.class, () -> launch(config, p.opener));
    assertEquals(StandaloneException.Reason.LOCK_FAILED, e.reason());
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("standalone.failed"));
    assertFalse(logged.contains("CANARY"), logged);
    assertTrue(p.urls.isEmpty());
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aLinkToAFileAtTheLockFileStopsTheLaunchAndLeavesTheTargetAlone() throws Exception {
    Path target = Files.writeString(tmp.resolve("CANARY_TARGET_75a1"), "CANARY_CONTENT_75a1");
    Set<PosixFilePermission> shared = PosixFilePermissions.fromString("rw-r--r--");
    Files.setPosixFilePermissions(target, shared);
    Files.createSymbolicLink(lockName(), target);
    assertLockRefused();
    assertEquals("CANARY_CONTENT_75a1", Files.readString(target));
    assertEquals(shared, Files.getPosixFilePermissions(target));
    assertTrue(Files.isSymbolicLink(lockName()));
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aDanglingLinkAtTheLockFileStopsTheLaunchAndMakesNoTarget() throws Exception {
    Path target = tmp.resolve("CANARY_TARGET_75a2");
    Files.createSymbolicLink(lockName(), target);
    assertLockRefused();
    assertFalse(Files.exists(target, LinkOption.NOFOLLOW_LINKS));
    assertTrue(Files.isSymbolicLink(lockName()));
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aFolderAtTheLockFileStopsTheLaunchAndIsLeftAlone() throws Exception {
    Path folder = Files.createDirectory(lockName());
    Set<PosixFilePermission> shared = PosixFilePermissions.fromString("rwxr-xr-x");
    Files.setPosixFilePermissions(folder, shared);
    assertLockRefused();
    assertEquals(shared, Files.getPosixFilePermissions(folder));
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  @Timeout(30)
  void aPipeAtTheLockFileStopsTheLaunchWithoutWaitingForAReader() throws Exception {
    assertEquals(0, new ProcessBuilder("mkfifo", lockName().toString()).start().waitFor());
    assertLockRefused();
  }
}
