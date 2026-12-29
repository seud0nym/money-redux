package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.imports.ExtractFailed;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Standalone mode refuses requests that change data from any origin but the window's own (issue
 * #293). A page on another port of the same loopback host is same-site, so the browser sends the
 * {@code SameSite=Strict} token cookie from there too: every request here carries the right cookie
 * unless a test says otherwise. The WebSocket upgrade is covered by {@code GuardTest}. Synthetic
 * data, canary strings.
 */
class StandaloneOriginTest {

  private static final String PASSWORD = "CANARY_PASSWORD_4d2e";
  private static final String CANARY_ORIGIN = "canary-origin.example";
  private static final String CANARY_HOST = "canary-host.example";
  private static final String LOCK_PATH = "/api/book/lock";
  private static final String JSON = "application/json";
  private static final String BOUNDARY = "----CanaryBoundaryStandalone1";
  private static final String REFUSED = "{\"code\":\"ORIGIN_NOT_ALLOWED\",\"params\":{}}";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final AtomicInteger extractions = new AtomicInteger();
  private final AtomicInteger codesIssued = new AtomicInteger();
  private Javalin app;
  private Guard guard;
  private WindowTracker tracker;
  private BookHolder holder;

  /** Opened by the test itself, so the holder leaves them for the test to close. */
  private Book ownBook;

  private ImportService ownImports;
  private int port;

  @AfterEach
  void stop() {
    if (app != null) {
      app.stop();
    }
    if (tracker != null) {
      tracker.close();
    }
    if (holder != null) {
      holder.close();
    }
    if (ownImports != null) {
      ownImports.close(); // first: it waits for a run that is using the book
    }
    if (ownBook != null) {
      ownBook.close();
    }
  }

  private void start(Path bookFile, BookHolder books) {
    Config c =
        new Config(
            Mode.STANDALONE,
            "127.0.0.1",
            0,
            tmp,
            true,
            tmp.resolve("logs"),
            bookFile,
            Duration.ofSeconds(15));
    holder = books == null ? OneBook.start(c, log, Locale.ROOT, new UnlockThrottle()) : books;
    tracker = WindowTracker.counting();
    guard = Guard.create(codesIssued::incrementAndGet);
    app = ServerApp.create(c, log, tracker, guard, holder, Clock.systemUTC(), null);
    app.start(c.host(), c.port());
    port = app.port();
  }

  /** An open plain book, with an import service whose extractor only counts calls. */
  private void startWithImports() throws Exception {
    Path file = tmp.resolve("synthetic-book.sqlite");
    ownBook = Book.create(file, log);
    Extractor counting =
        (money, password, fullNumbers, workDir) -> {
          extractions.incrementAndGet();
          throw new ExtractFailed(ExtractFailed.Kind.FAILED);
        };
    ownImports = new ImportService(ownBook, counting, tmp.resolve("imp"), log);
    start(file, BookHolder.of(ownBook, ownImports));
  }

  /** An encrypted book, unlocked from the window's own origin. */
  private void startUnlocked() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve("synthetic-encrypted.sqlite");
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(file, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    start(file, null);
    RawRequest.Response r =
        post(
            "/api/book/unlock",
            JSON,
            "{\"password\":\"" + PASSWORD + "\"}",
            "Origin",
            "http://" + self());
    assertEquals(200, r.status(), r.body());
    assertBookState("UNLOCKED");
  }

  // ---- helpers ----

  private String self() {
    return "127.0.0.1:" + port;
  }

  private String[] withCookie(String... headers) {
    List<String> all =
        new ArrayList<>(List.of("Cookie", Guard.cookieName(port) + "=" + guard.token()));
    // As the web app sends it, so that a write from a browser is not refused as an old one's.
    all.addAll(List.of(WebBuildGuard.HEADER, BuildInfo.current().commit()));
    all.addAll(List.of(headers));
    return all.toArray(String[]::new);
  }

  private RawRequest.Response sendTo(
      String host, String method, String path, String contentType, String body, String... headers)
      throws Exception {
    byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
    return RawRequest.send(port, method, path, host, contentType, bytes, withCookie(headers));
  }

  private RawRequest.Response post(String path, String contentType, String body, String... headers)
      throws Exception {
    return sendTo(self(), "POST", path, contentType, body, headers);
  }

  private RawRequest.Response lock(String... headers) throws Exception {
    return post(LOCK_PATH, null, null, headers);
  }

  private RawRequest.Response get(String path, String... headers) throws Exception {
    return RawRequest.get(port, path, self(), withCookie(headers));
  }

  private static String field(String name, String value) {
    return "--"
        + BOUNDARY
        + "\r\nContent-Disposition: form-data; name=\""
        + name
        + "\"\r\n\r\n"
        + value
        + "\r\n";
  }

  private RawRequest.Response upload(String... headers) throws Exception {
    String body =
        "--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"CANARY_UPLOAD.bin\""
            + "\r\nContent-Type: application/octet-stream\r\n\r\nCANARY_FILE_CONTENT\r\n"
            + field("lastModified", "1700000000000")
            // The book is new (no book row), so the first import must say what book to make.
            + field("baseCurrency", "AUD")
            + field("bookName", "CANARY_BOOK")
            + "--"
            + BOUNDARY
            + "--\r\n";
    List<String> all = new ArrayList<>(List.of("X-MoneyRedux-Request", "1"));
    all.addAll(List.of(headers));
    return post(
        ImportHandler.PATH,
        "multipart/form-data; boundary=" + BOUNDARY,
        body,
        all.toArray(String[]::new));
  }

  private void assertBookState(String state) throws Exception {
    RawRequest.Response r = get("/api/book/state");
    assertEquals(200, r.status(), r.body());
    assertTrue(r.compactBody().contains("\"state\":\"" + state + "\""), r.body());
  }

  private static void assertRefused(RawRequest.Response r, String what) {
    assertEquals(403, r.status(), what);
    assertEquals(REFUSED, r.compactBody(), what);
  }

  private static void assertRefused(RawRequest.Response r) {
    assertRefused(r, "");
  }

  /** Origins a browser sends for pages that are not the window's own. */
  private List<String> otherOrigins() {
    return List.of(
        "http://127.0.0.1:" + (port + 1),
        "http://127.0.0.1",
        "http://localhost:" + port,
        "https://127.0.0.1:" + port,
        "http://" + CANARY_ORIGIN,
        "null");
  }

  // ---- Lock now ----

  @Test
  void lockFromAnyOtherOriginIsRefusedAndTheBookStaysOpen() throws Exception {
    startUnlocked();
    for (String origin : otherOrigins()) {
      assertRefused(lock("Origin", origin), origin);
    }
    assertBookState("UNLOCKED");
  }

  @Test
  void lockFromTheWindowsOwnOriginLocks() throws Exception {
    startUnlocked();
    RawRequest.Response r = lock("Origin", "http://" + self());
    assertEquals(200, r.status(), r.body());
    assertBookState("LOCKED");
  }

  // ---- import upload ----

  @Test
  void anUploadFromAnotherPortIsRefusedAndNoImportStarts() throws Exception {
    startWithImports();
    assertRefused(upload("Origin", "http://127.0.0.1:" + (port + 1)));
    RawRequest.Response status = get(ImportHandler.PATH);
    assertEquals(200, status.status());
    assertTrue(status.compactBody().contains("\"state\":\"IDLE\""), status.body());
    assertEquals(0, extractions.get(), "no import started");
  }

  @Test
  void anUploadFromTheWindowsOwnOriginStartsAnImport() throws Exception {
    startWithImports();
    RawRequest.Response r = upload("Origin", "http://" + self());
    assertEquals(202, r.status(), r.body());
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (extractions.get() == 0 && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(1, extractions.get());
  }

  // ---- every other data change ----

  @Test
  void everyUnsafeMethodFromAnotherPortIsRefusedBeforeAnyRoute() throws Exception {
    startWithImports();
    String other = "http://127.0.0.1:" + (port + 1);
    for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
      for (String path : List.of("/api/payees", "/api/does-not-exist", "/", "/launch")) {
        assertRefused(
            sendTo(self(), method, path, JSON, "{}", "Origin", other), method + " " + path);
      }
    }
    assertRefused(post(Guard.LAUNCH_CODES_PATH, null, null, "Origin", other));
    assertEquals(0, codesIssued.get());
  }

  /** The origin is decided before the token, so the answer does not depend on the cookie. */
  @Test
  void anotherOriginIsRefusedTheSameWayWithoutTheCookie() throws Exception {
    startWithImports();
    assertRefused(
        RawRequest.post(
            port, LOCK_PATH, self(), null, null, "Origin", "http://127.0.0.1:" + (port + 1)));
  }

  @Test
  void anOwnOriginDoesNotReplaceTheCookie() throws Exception {
    startWithImports();
    assertEquals(
        401,
        RawRequest.post(port, LOCK_PATH, self(), null, null, "Origin", "http://" + self())
            .status());
  }

  @Test
  void aDataChangeFromTheWindowsOwnOriginWorksOnEveryLoopbackName() throws Exception {
    startWithImports();
    for (String name : List.of("127.0.0.1", "localhost", "[::1]")) {
      String host = name + ":" + port;
      RawRequest.Response r =
          sendTo(
              host,
              "POST",
              "/api/payees",
              JSON,
              "{\"name\":\"CANARY_Payee " + name.replaceAll("\\W", "_") + "\"}",
              "Origin",
              "http://" + host);
      assertEquals(201, r.status(), name + " " + r.body());
    }
  }

  @Test
  void aNullOriginNeedsSameOriginFetchMetadata() throws Exception {
    startUnlocked();
    assertRefused(lock("Origin", "null", "Sec-Fetch-Site", "same-site"));
    assertBookState("UNLOCKED");
    assertEquals(200, lock("Origin", "null", "Sec-Fetch-Site", "same-origin").status());
    assertBookState("LOCKED");
  }

  /** No Origin is a client that is not a browser, such as a second launch: the token decides. */
  @Test
  void noOriginNeedsTheCookieAndNoCrossOriginFetchMetadata() throws Exception {
    startUnlocked();
    assertRefused(lock("Sec-Fetch-Site", "same-site"));
    assertRefused(lock("Sec-Fetch-Site", "cross-site"));
    assertEquals(401, RawRequest.post(port, LOCK_PATH, self(), null, null).status());
    assertBookState("UNLOCKED");
    assertEquals(200, lock().status());
    assertBookState("LOCKED");
  }

  @Test
  void readsAreNotCheckedForTheirOrigin() throws Exception {
    startWithImports();
    assertEquals(200, get("/api/payees", "Origin", "http://" + CANARY_ORIGIN).status());
  }

  // ---- privacy ----

  @Test
  void aRefusedOriginOrHostIsNeitherLoggedNorEchoed() throws Exception {
    startWithImports();
    String origin = "http://" + CANARY_ORIGIN;
    List<RawRequest.Response> refusals =
        List.of(
            lock("Origin", origin),
            upload("Origin", origin),
            sendTo(CANARY_HOST, "POST", LOCK_PATH, null, null, "Origin", origin));
    for (RawRequest.Response r : refusals) {
      assertEquals(403, r.status());
      assertFalse(r.body().toLowerCase(Locale.ROOT).contains("canary"), r.body());
    }
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains(CANARY_ORIGIN));
    assertFalse(logged.contains(CANARY_HOST));
  }
}
