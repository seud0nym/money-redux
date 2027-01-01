package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Server mode's sign-in with local accounts (issue #437), as a client sees it over HTTP and the
 * WebSocket. Synthetic data, canary strings.
 */
class ServerSignInTest {

  private static final String ALICE = "CanaryAlice_7f3a";
  private static final String BOB = "CanaryBob_2c9d";
  private static final String PW = "CANARY_PW_ALICE_51be";
  private static final String BOB_PW = "CANARY_PW_BOB_a04c";
  private static final String WRONG_PW = "CANARY_PW_WRONG_6d1f";
  private static final String BOOK_PW = "CANARY_BOOK_PW_90ee";
  private static final String NEW_PW = "CANARY_PW_NEW_2b77";
  private static final String WRONG_CODE = "CANARY-WRONG-CODE";
  private static final String LAN = "192.168.1.20";
  private static final long HOUR = Duration.ofHours(1).toMillis();
  private static final long SECOND_NANOS = 1_000_000_000L;
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> secrets =
      new ArrayList<>(List.of(ALICE, BOB, PW, BOB_PW, WRONG_PW, NEW_PW));
  private final List<TestSocket> sockets = new ArrayList<>();

  private volatile long millis = Instant.parse("2001-02-03T04:05:06Z").toEpochMilli();
  private volatile long nanos = 1_000 * SECOND_NANOS;
  private final InstantSource clock = () -> Instant.ofEpochMilli(millis);

  private Path data;
  private Path bookFile;
  private BookHolder holder;
  private WindowTracker tracker;
  private Javalin app;
  private NetworkAccess access = NetworkAccess.DEFAULT;
  private String forwardedFor;
  private String forwardedProto;

  /** The sign-in the window that sends the requests shows; null for a client that names none. */
  private String shown;

  /** Makes the data folder's sync fail, as a failing disk would. */
  private volatile boolean syncFails;

  /** How many of the next syncs fail, whatever {@link #syncFails} says. */
  private final AtomicInteger failingSyncs = new AtomicInteger();

  private record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }

    /** The one session cookie's Set-Cookie header. */
    String setCookie() {
      List<String> all =
          headers.allValues("Set-Cookie").stream()
              .filter(c -> c.startsWith("mr_session_"))
              .toList();
      assertEquals(1, all.size(), "one session cookie set, status " + status);
      return all.get(0);
    }
  }

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectories(tmp.resolve("data"));
    bookFile = data.resolve("book.sqlite");
  }

  @AfterEach
  void stopAndCheckTheLog() {
    sockets.forEach(s -> s.ws.abort());
    stopServer();
    String logged = logBuffer.toString(StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
    for (String secret : secrets) {
      assertFalse(logged.contains(secret.toLowerCase(Locale.ROOT)), "a canary was logged");
    }
  }

  // ---- set-up ----------------------------------------------------------------------------------

  private void stopServer() {
    if (app != null) {
      app.stop();
      app = null;
    }
    if (tracker != null) {
      tracker.close();
      tracker = null;
    }
    if (holder != null) {
      holder.close();
      holder = null;
    }
  }

  private Config config(Mode mode) {
    return new Config(
        mode,
        "127.0.0.1",
        0,
        data,
        true,
        data.resolve("logs"),
        bookFile,
        Duration.ofSeconds(15),
        access,
        true,
        false,
        false,
        null);
  }

  private SignIn openSignIn() {
    return SignIn.open(
        data,
        log,
        new UnlockThrottle(() -> nanos),
        clock,
        new PasswordKey.Params(64, 1, 1),
        null,
        file -> {
          if (failingSyncs.getAndDecrement() > 0 || syncFails) {
            throw new IOException();
          }
          KeyFile.syncFolder(file);
        });
  }

  private void startServer() {
    stopServer();
    Config c = config(Mode.SERVER);
    SignIn signIn = openSignIn();
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> 0L));
    tracker = WindowTracker.counting();
    app =
        ServerApp.create(
            c, log, tracker, null, signIn, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  private void startWithPlainBook() {
    Book.create(bookFile, log).close();
    startServer();
  }

  private String code() throws Exception {
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    assertFalse(code.isEmpty());
    secrets.add(code);
    return code;
  }

  private static String creds(String name, String password) {
    return "{\"name\":\"" + name + "\",\"password\":\"" + password + "\"}";
  }

  private static String first(String code, String name, String password) {
    return "{\"code\":\"" + code + "\"," + creds(name, password).substring(1);
  }

  private static String newUser(String name, String password, String ownPassword) {
    return creds(name, password).replace("}", ",\"ownPassword\":\"" + ownPassword + "\"}");
  }

  /** The id the list shows for this account. */
  private String userId(String name, String cookie) throws Exception {
    for (JsonNode u : get("/api/users", cookie).json().get("users")) {
      if (u.get("name").asText().equals(name)) {
        return u.get("id").asText();
      }
    }
    return fail("no such account");
  }

  private static String removal(String id, String ownPassword) {
    return "{\"id\":\"" + id + "\",\"ownPassword\":\"" + ownPassword + "\"}";
  }

  private static String passwordChange(String password, String ownPassword) {
    return "{\"password\":\"" + password + "\",\"ownPassword\":\"" + ownPassword + "\"}";
  }

  /** The {@code name=value} to send back, from a response that signed in. */
  private String session(Resp r) {
    assertEquals(200, r.status(), r.body());
    String pair = r.setCookie().split(";", 2)[0];
    String token = pair.substring(pair.indexOf('=') + 1);
    assertFalse(token.isEmpty());
    secrets.add(token);
    return pair;
  }

  private String firstAccount() throws Exception {
    return session(post("/api/sign-in/first", first(code(), ALICE, PW), null));
  }

  private String signIn(String name, String password) throws Exception {
    return session(post("/api/sign-in", creds(name, password), null));
  }

  /** Bob gets an account, and may open the book if there is one. */
  private String addBob(String aliceCookie) throws Exception {
    Resp r = post("/api/users", newUser(BOB, BOB_PW, PW), aliceCookie);
    assertEquals(200, r.status(), r.body());
    for (JsonNode book : get("/api/books", aliceCookie).json().get("books")) {
      if (!book.get("state").asText().equals("NOT_MADE")) {
        String people = "/api/books/" + book.get("id").asText() + "/people";
        String id = get(people, aliceCookie).json().get("others").get(0).get("id").asText();
        Resp shared = post(people, removal(id, PW), aliceCookie);
        assertEquals(200, shared.status(), shared.body());
      }
    }
    return signIn(BOB, BOB_PW);
  }

  private Resp send(String method, String path, String body, String cookie) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    if (forwardedFor != null) {
      b.header("X-Forwarded-For", forwardedFor);
    }
    if (forwardedProto != null) {
      b.header("X-Forwarded-Proto", forwardedProto);
    }
    if (shown != null) {
      b.header(SignIn.SESSION_HEADER, shown);
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String path, String cookie) throws Exception {
    return send("GET", path, null, cookie);
  }

  private Resp post(String path, String body, String cookie) throws Exception {
    return send("POST", path, body, cookie);
  }

  private int status(String cookie) throws Exception {
    return get("/api/users", cookie).status();
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
    for (String secret : secrets) {
      assertFalse(r.body().contains(secret), "an error body holds a canary");
    }
  }

  private static List<String> users(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    List<String> out = new ArrayList<>();
    r.json().get("users").forEach(u -> out.add(u.get("name").asText() + ":" + u.get("self")));
    return out.stream().sorted().toList();
  }

  private TestSocket connect(String cookie) throws Exception {
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    TestSocket s =
        TestSocket.open(b, URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH));
    sockets.add(s);
    return s;
  }

  private void assertUpgradeRefused(String cookie) {
    ExecutionException e = assertThrows(ExecutionException.class, () -> connect(cookie));
    WebSocketHandshakeException refused = (WebSocketHandshakeException) e.getCause();
    assertEquals(401, refused.getResponse().statusCode());
  }

  private static void await(BooleanSupplier done) throws Exception {
    long deadline = System.nanoTime() + 8 * SECOND_NANOS;
    while (!done.getAsBoolean()) {
      if (System.nanoTime() - deadline > 0) {
        fail("timed out");
      }
      Thread.sleep(20);
    }
  }

  private static void assertClosedForSessionEnd(TestSocket s) throws Exception {
    assertEquals(4401, s.closed.get(8, TimeUnit.SECONDS));
  }

  private String sql(String query) throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + bookFile);
        var st = c.createStatement();
        var rs = st.executeQuery(query)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private String settingsOf(String subject) throws Exception {
    return sql(
        "select locale || '|' || fy_start_month || '|' || fy_start_day || '|' || first_day_of_week"
            + " from user_setting join app_user on app_user.id = user_id where subject = '"
            + subject
            + "'");
  }

  private Resp saveSettings(String locale, int fyMonth, String cookie) throws Exception {
    long version = get("/api/settings", cookie).json().get("version").asLong();
    return send("PUT", "/api/settings", settings(locale, fyMonth, version), cookie);
  }

  private static String settings(String locale, int fyMonth, long version) {
    return "{\"locale\":\""
        + locale
        + "\",\"fyStartMonth\":"
        + fyMonth
        + ",\"fyStartDay\":1,\"firstDayOfWeek\":1,\"version\":"
        + version
        + "}";
  }

  private static void assertOwnerOnly(Path file) throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
  }

  // ---- a change that might not reach the disk --------------------------------------------------

  private int logged(String code) {
    return logBuffer.toString(StandardCharsets.UTF_8).split(code, -1).length - 1;
  }

  private static boolean unsynced(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json().get("unsynced").asBoolean();
  }

  @Test
  void theFirstAccountSaysThatItMightNotSurviveAPowerCut() throws Exception {
    startWithPlainBook();
    syncFails = true;
    Resp made = post("/api/sign-in/first", first(code(), ALICE, PW), null);
    assertTrue(unsynced(made));
    String alice = session(made);
    assertTrue(unsynced(get("/api/users", alice)));
    assertTrue(unsynced(get("/api/sign-in", alice)));
    // Not for someone who is not signed in.
    assertFalse(unsynced(get("/api/sign-in", null)));
    assertEquals(1, logged("sign_in.file_not_synced"));
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains(data.toString()));
  }

  @Test
  void anAdditionAndARemovalSayThatTheyMightNotSurviveAPowerCut() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    assertFalse(unsynced(get("/api/users", alice)));

    syncFails = true;
    Resp added = post("/api/users", newUser(BOB, BOB_PW, PW), alice);
    assertTrue(unsynced(added));
    assertEquals(List.of(ALICE + ":true", BOB + ":false"), users(added));

    // Tried again by the next change, which syncs: nothing is at risk any more.
    syncFails = false;
    Resp removed = post("/api/users/remove", removal(userId(BOB, alice), PW), alice);
    assertFalse(unsynced(removed));
    assertEquals(1, logged("sign_in.file_synced"));

    assertEquals(200, post("/api/users", newUser(BOB, BOB_PW, PW), alice).status());
    syncFails = true;
    removed = post("/api/users/remove", removal(userId(BOB, alice), PW), alice);
    assertTrue(unsynced(removed));
    assertEquals(List.of(ALICE + ":true"), users(removed));
  }

  @Test
  void aRecoveryByTheNextChangesOwnSyncIsLoggedToo() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    syncFails = true;
    assertTrue(unsynced(post("/api/users", newUser(BOB, BOB_PW, PW), alice)));
    syncFails = false;
    // The retry before the next write fails, and the sync after it succeeds.
    failingSyncs.set(1);
    assertFalse(unsynced(post("/api/users/remove", removal(userId(BOB, alice), PW), alice)));
    assertEquals(1, logged("sign_in.file_synced"));
  }

  @Test
  void aCleanStopTriesTheSyncAgain() throws Exception {
    startWithPlainBook();
    syncFails = true;
    session(post("/api/sign-in/first", first(code(), ALICE, PW), null));
    syncFails = false;
    stopServer();
    assertEquals(1, logged("sign_in.file_synced"));
  }

  @Test
  void aCleanStopSaysWhenTheSyncStillFails() throws Exception {
    startWithPlainBook();
    syncFails = true;
    session(post("/api/sign-in/first", first(code(), ALICE, PW), null));
    stopServer();
    assertEquals(2, logged("sign_in.file_not_synced"));
    assertEquals(0, logged("sign_in.file_synced"));
  }

  // ---- the first account -----------------------------------------------------------------------

  @Test
  void withNoAccountAnOwnerOnlySetupCodeIsWrittenAndRenewedAtEachOpen() throws Exception {
    openSignIn();
    String one = code();
    assertEquals(one + "\n", Files.readString(data.resolve(SignIn.CODE_FILE)));
    openSignIn();
    assertNotEquals(one, code());
    assertOwnerOnly(data.resolve(SignIn.CODE_FILE));
  }

  @Test
  void signInStateSaysWhetherAFirstAccountIsNeededAndNeverNamesAnAccount() throws Exception {
    startWithPlainBook();
    Resp before = get("/api/sign-in", null);
    assertEquals(200, before.status(), before.body());
    assertFalse(before.json().get("signedIn").asBoolean());
    assertTrue(before.json().get("firstAccountNeeded").asBoolean());
    assertTrue(before.json().get("secretsAllowed").asBoolean());
    assertFalse(before.body().contains(code()));

    String cookie = firstAccount();
    Resp mine = get("/api/sign-in", cookie);
    assertTrue(mine.json().get("signedIn").asBoolean(), mine.body());
    assertFalse(mine.json().get("firstAccountNeeded").asBoolean());
    assertFalse(mine.body().contains(ALICE));
    Resp other = get("/api/sign-in", null);
    assertFalse(other.json().get("signedIn").asBoolean(), other.body());
    assertFalse(other.body().contains(ALICE));
  }

  @Test
  void theRightCodeMakesTheFirstAccountSignsInAndDeletesTheCodeFile() throws Exception {
    startWithPlainBook();
    String cookie = firstAccount();
    assertEquals(List.of(ALICE + ":true"), users(get("/api/users", cookie)));
    assertFalse(Files.exists(data.resolve(SignIn.CODE_FILE)));
    String accounts = Files.readString(data.resolve(SignIn.ACCOUNTS_FILE));
    assertFalse(accounts.contains(PW), "the password is never stored");
    assertOwnerOnly(data.resolve(SignIn.ACCOUNTS_FILE));
  }

  @Test
  void theCodeIsAcceptedWithoutHyphensAndInLowerCase() throws Exception {
    startWithPlainBook();
    String typed = code().replace("-", "").toLowerCase(Locale.ROOT);
    secrets.add(typed);
    session(post("/api/sign-in/first", first(typed, ALICE, PW), null));
  }

  @Test
  void aWrongCodeIs403AndASecondFirstAccountIs409() throws Exception {
    startWithPlainBook();
    String code = code();
    assertError(
        post("/api/sign-in/first", first(WRONG_CODE, ALICE, PW), null), 403, "SIGN_IN_CODE_WRONG");
    assertTrue(get("/api/sign-in", null).json().get("firstAccountNeeded").asBoolean());
    session(post("/api/sign-in/first", first(code, ALICE, PW), null));
    assertError(
        post("/api/sign-in/first", first(code, BOB, BOB_PW), null), 409, "SIGN_IN_ACCOUNT_EXISTS");
  }

  @Test
  void wrongSetupCodesAreThrottled() throws Exception {
    startWithPlainBook();
    String code = code();
    for (int i = 0; i < 5; i++) {
      assertError(
          post("/api/sign-in/first", first(WRONG_CODE, ALICE, PW), null),
          403,
          "SIGN_IN_CODE_WRONG");
    }
    assertError(post("/api/sign-in/first", first(code, ALICE, PW), null), 429, "UNLOCK_THROTTLED");
    nanos += 2 * SECOND_NANOS;
    session(post("/api/sign-in/first", first(code, ALICE, PW), null));
  }

  // ---- signing in and out ----------------------------------------------------------------------

  @Test
  void anUnknownNameAndAWrongPasswordGetTheSameRefusalAndTheNameIgnoresCase() throws Exception {
    startWithPlainBook();
    assertError(post("/api/sign-in", creds(ALICE, PW), null), 401, "SIGN_IN_FAILED");
    firstAccount();
    Resp wrong = post("/api/sign-in", creds(ALICE, WRONG_PW), null);
    Resp unknown = post("/api/sign-in", creds(BOB, PW), null);
    assertError(wrong, 401, "SIGN_IN_FAILED");
    assertError(unknown, 401, "SIGN_IN_FAILED");
    assertEquals(wrong.body(), unknown.body());
    assertTrue(wrong.headers().allValues("Set-Cookie").isEmpty());
    signIn(ALICE.toUpperCase(Locale.ROOT), PW);
  }

  @Test
  void afterFiveFailuresTheRightPasswordWaitsUntilTheThrottleFreesIt() throws Exception {
    startWithPlainBook();
    firstAccount();
    for (int i = 0; i < 5; i++) {
      assertError(post("/api/sign-in", creds(ALICE, WRONG_PW), null), 401, "SIGN_IN_FAILED");
    }
    Resp held = post("/api/sign-in", creds(ALICE, PW), null);
    assertError(held, 429, "UNLOCK_THROTTLED");
    assertTrue(held.json().get("params").get("retryAfterSeconds").asInt() >= 1, held.body());
    nanos += 2 * SECOND_NANOS;
    signIn(ALICE, PW);
  }

  @Test
  void signingInAsYourselfDoesNotClearTheCountOfGuessesAtSomeoneElse() throws Exception {
    startWithPlainBook();
    addBob(firstAccount());
    for (int i = 0; i < 5; i++) {
      assertError(post("/api/sign-in", creds(ALICE, WRONG_PW), null), 401, "SIGN_IN_FAILED");
      signIn(BOB, BOB_PW);
    }
    assertError(post("/api/sign-in", creds(ALICE, PW), null), 429, "UNLOCK_THROTTLED");
    String upper = ALICE.toUpperCase(Locale.ROOT);
    assertError(post("/api/sign-in", creds(upper, PW), null), 429, "UNLOCK_THROTTLED");
  }

  @Test
  void theSessionCookieIsHttpOnlyStrictPerPortAndSecureOnlyBehindHttps() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    forwardedFor = "127.0.0.1";
    startWithPlainBook();
    Resp plain = post("/api/sign-in/first", first(code(), ALICE, PW), null);
    session(plain);
    String cookie = plain.setCookie();
    assertTrue(cookie.startsWith("mr_session_" + app.port() + "="), "named for the port");
    String lower = cookie.toLowerCase(Locale.ROOT);
    assertTrue(lower.contains("httponly"));
    assertTrue(lower.contains("samesite=strict"));
    assertTrue(lower.matches(".*;\\s*path=/\\s*(;.*)?"), "Path=/");
    assertFalse(lower.matches(".*;\\s*secure\\b.*"), "not Secure over plain http");

    forwardedFor = LAN;
    forwardedProto = "https";
    Resp tls = post("/api/sign-in", creds(ALICE, PW), null);
    session(tls);
    assertTrue(tls.setCookie().toLowerCase(Locale.ROOT).matches(".*;\\s*secure\\b.*"));
  }

  @Test
  void signingOutEndsTheSessionOnTheServerAndExpiresTheCookie() throws Exception {
    startWithPlainBook();
    String cookie = firstAccount();
    String second = signIn(ALICE, PW);
    Resp out = post("/api/sign-out", null, cookie);
    assertEquals(200, out.status(), out.body());
    assertFalse(out.json().get("signedIn").asBoolean());
    String expired = out.setCookie().toLowerCase(Locale.ROOT);
    assertTrue(expired.contains("max-age=0") || expired.contains("1970"), "cookie expired");
    assertError(get("/api/users", cookie), 401, "UNAUTHORIZED");
    assertEquals(200, status(second), "only that session ends");
    assertError(post("/api/sign-out", null, null), 401, "UNAUTHORIZED");
  }

  @Test
  void everyOtherApiRequestNeedsASessionAndTheStaticUiDoesNot() throws Exception {
    startWithPlainBook();
    firstAccount();
    String forged = "mr_session_" + app.port() + "=CANARY_FORGED_TOKEN";
    for (String cookie : new String[] {null, forged}) {
      for (String path :
          List.of(
              "/api/session",
              "/api/about",
              "/api/openapi.json",
              "/api/settings",
              "/api/users",
              "/api/accounts",
              "/api/book/state",
              "/api/no-such-route")) {
        assertError(get(path, cookie), 401, "UNAUTHORIZED");
      }
      assertError(post("/api/users", newUser(BOB, BOB_PW, PW), cookie), 401, "UNAUTHORIZED");
      assertError(post("/api/users/remove", removal(ALICE, PW), cookie), 401, "UNAUTHORIZED");
      assertError(post("/api/book/lock", null, cookie), 401, "UNAUTHORIZED");
    }
    assertEquals(200, get("/", null).status());
    assertEquals(200, get("/register", null).status());
  }

  @Test
  void healthAnswersAnyoneTheSameWithoutASession() throws Exception {
    startWithPlainBook();
    String ended = firstAccount();
    assertEquals(200, post("/api/sign-out", null, ended).status());
    String expired = signIn(ALICE, PW);
    millis += 13 * HOUR;
    String live = signIn(ALICE, PW);
    String forged = "mr_session_" + app.port() + "=CANARY_FORGED_TOKEN";
    for (String cookie : new String[] {null, forged, ended, expired, live}) {
      Resp r = get("/api/health", cookie);
      assertEquals(200, r.status(), r.body());
      assertEquals(
          Set.of("status", "mode"),
          r.json().properties().stream().map(Map.Entry::getKey).collect(Collectors.toSet()));
      assertEquals("ok", r.json().get("status").asText());
      assertEquals("server", r.json().get("mode").asText());
      assertEquals(Optional.empty(), r.headers().firstValue("set-cookie"));
      assertEquals(Optional.empty(), r.headers().firstValue(SignIn.SESSION_HEADER));
    }
    for (String cookie : new String[] {null, forged, ended, expired}) {
      assertError(get("/api/session", cookie), 401, "UNAUTHORIZED");
    }
    assertEquals(204, get("/api/session", live).status());
  }

  @Test
  void healthKeepsTheHostAndOriginRules() throws Exception {
    startWithPlainBook();
    String self = "127.0.0.1:" + app.port();
    assertEquals(200, RawRequest.get(app.port(), "/api/health", self).status());
    assertEquals(403, RawRequest.get(app.port(), "/api/health", "evil.example").status());
    // The Origin rule is for what can change something, and the open path lets none of it by.
    assertEquals(
        403,
        RawRequest.send(
                app.port(),
                "POST",
                "/api/health",
                self,
                null,
                null,
                "Origin",
                "http://evil.example")
            .status());
  }

  // ---- users -----------------------------------------------------------------------------------

  @Test
  void aSignedInUserAddsAnotherWithTheirOwnPasswordAndBothAreListed() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    Resp added = post("/api/users", newUser(BOB, BOB_PW, PW), alice);
    assertEquals(List.of(ALICE + ":true", BOB + ":false"), users(added));
    String bob = signIn(BOB, BOB_PW);
    assertEquals(List.of(ALICE + ":false", BOB + ":true"), users(get("/api/users", bob)));
    assertFalse(Files.readString(data.resolve(SignIn.ACCOUNTS_FILE)).contains(BOB_PW));
  }

  /** Its name is not always the one typed, so whoever added it could not find it by that. */
  @Test
  void addingAUserAnswersWithTheNewAccountsId() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    assertTrue(get("/api/users", alice).json().get("added").isNull());
    // Only the ordinary space is taken off: a no-break space is part of the name.
    Resp added = post("/api/users", newUser(" CANARY_Cafe\u0301\u00a0 ", BOB_PW, PW), alice);
    assertEquals(200, added.status());
    assertEquals(userId("CANARY_Caf\u00e9\u00a0", alice), added.json().get("added").asText());
  }

  @Test
  void addingAUserRefusesATakenOrInvalidName() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    assertError(
        post("/api/users", newUser(ALICE.toUpperCase(Locale.ROOT), BOB_PW, PW), alice),
        409,
        "USER_EXISTS");
    for (String name : List.of("", "   ", "a".repeat(65), "CANARY\\u0007x", "local", "LoCaL")) {
      Resp r = post("/api/users", newUser(name, BOB_PW, PW), alice);
      assertError(r, 400, "USER_NAME_INVALID");
    }
    assertEquals(200, post("/api/users", newUser("b".repeat(64), BOB_PW, PW), alice).status());
  }

  @Test
  void addingOrRemovingAUserWithAWrongOwnPasswordIsRefusedAndThrottled() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    addBob(alice);
    String bobId = userId(BOB, alice);
    assertError(post("/api/users/remove", removal(bobId, WRONG_PW), alice), 401, "SIGN_IN_FAILED");
    for (int i = 0; i < 4; i++) {
      assertError(
          post("/api/users", newUser("CanaryCarol", BOB_PW, WRONG_PW), alice),
          401,
          "SIGN_IN_FAILED");
    }
    assertError(
        post("/api/users", newUser("CanaryCarol", BOB_PW, PW), alice), 429, "UNLOCK_THROTTLED");
    assertEquals(2, users(get("/api/users", alice)).size());
  }

  @Test
  void aFloodOfWrongSignInsDoesNotStopAUserFromBeingRemoved() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    forwardedFor = LAN;
    forwardedProto = "https";
    startWithPlainBook();
    String alice = firstAccount();
    addBob(alice);
    for (int i = 0; i < UnlockThrottle.CEILING; i++) {
      assertError(
          post("/api/sign-in", creds("CanaryGuess" + i, WRONG_PW), null), 401, "SIGN_IN_FAILED");
    }
    assertError(post("/api/sign-in", creds(ALICE, PW), null), 429, "UNLOCK_THROTTLED");
    Resp removed = post("/api/users/remove", removal(userId(BOB, alice), PW), alice);
    assertEquals(List.of(ALICE + ":true"), users(removed));
  }

  @Test
  void removingAUserEndsTheirSessionsAndTheLastAccountCannotBeRemoved() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String bob = addBob(alice);
    String bobAgain = signIn(BOB, BOB_PW);
    assertError(post("/api/users/remove", removal(BOB, PW), alice), 409, "USER_GONE");
    Resp removed = post("/api/users/remove", removal(userId(BOB, alice), PW), alice);
    assertEquals(List.of(ALICE + ":true"), users(removed));
    assertEquals(401, status(bob));
    assertEquals(401, status(bobAgain));
    assertError(post("/api/sign-in", creds(BOB, BOB_PW), null), 401, "SIGN_IN_FAILED");
    assertError(
        post("/api/users/remove", removal(userId(ALICE, alice), PW), alice), 409, "LAST_USER");
    assertEquals(200, status(alice));
  }

  @Test
  void aRemovalConfirmedAfterTheAccountWasReplacedRemovesNobody() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    addBob(alice);
    String shown = removal(userId(BOB, alice), PW);
    // Someone else replaces a forgotten password while the confirmation is open.
    assertEquals(200, post("/api/users/remove", shown, alice).status());
    String newBob = addBob(alice);

    assertError(post("/api/users/remove", shown, alice), 409, "USER_GONE");
    assertEquals(List.of(ALICE + ":true", BOB + ":false"), users(get("/api/users", alice)));
    assertEquals(200, status(newBob));
  }

  @Test
  void anAccountKeepsItsIdWhenItsPasswordChanges() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String bob = addBob(alice);
    String shown = removal(userId(BOB, alice), PW);
    assertEquals(200, post("/api/users/password", passwordChange(NEW_PW, BOB_PW), bob).status());
    assertEquals(List.of(ALICE + ":true"), users(post("/api/users/remove", shown, alice)));
  }

  @Test
  void aLanClientWithoutHttpsCannotSendAPasswordOrCodeOnAnyRoute() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    forwardedFor = LAN;
    startWithPlainBook();
    String code = code();
    assertError(post("/api/sign-in/first", first(code, ALICE, PW), null), 403, "SECRET_NEEDS_TLS");
    assertFalse(get("/api/sign-in", null).json().get("secretsAllowed").asBoolean());
    forwardedProto = "https";
    String alice = session(post("/api/sign-in/first", first(code, ALICE, PW), null));
    forwardedProto = null;
    assertError(post("/api/sign-in", creds(ALICE, PW), null), 403, "SECRET_NEEDS_TLS");
    assertError(post("/api/users", newUser(BOB, BOB_PW, PW), alice), 403, "SECRET_NEEDS_TLS");
    assertError(post("/api/users/remove", removal(BOB, PW), alice), 403, "SECRET_NEEDS_TLS");
    assertError(
        post("/api/users/password", passwordChange(NEW_PW, PW), alice), 403, "SECRET_NEEDS_TLS");
  }

  // ---- changing one's own password -------------------------------------------------------------

  @Test
  void changingYourPasswordEndsYourOtherSessionsAndKeepsThisOne() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String bob = addBob(alice);
    String aliceAgain = signIn(ALICE, PW);
    TestSocket here = connect(alice);
    TestSocket elsewhere = connect(aliceAgain);
    TestSocket bobs = connect(bob);

    Resp changed = post("/api/users/password", passwordChange(NEW_PW, PW), alice);
    assertEquals(200, changed.status(), changed.body());
    assertTrue(changed.json().get("signedIn").asBoolean());
    String renewed = session(changed);
    assertClosedForSessionEnd(elsewhere);
    assertEquals(401, status(aliceAgain));
    // A window's poll, sent before the new cookie reached the browser, is not refused.
    assertEquals(204, get("/api/session", alice).status());
    // Soon a copy of the cookie from before the change is of no more use.
    millis += Sessions.RENEWED_GRACE.toMillis();
    assertEquals(401, status(alice));
    assertEquals(200, status(renewed));
    assertEquals(200, status(bob));
    assertFalse(here.closed.isDone(), "the session that made the change stays");
    assertFalse(bobs.closed.isDone(), "another user's socket stays open");

    assertError(post("/api/sign-in", creds(ALICE, PW), null), 401, "SIGN_IN_FAILED");
    signIn(ALICE, NEW_PW);
    signIn(BOB, BOB_PW);
    assertEquals(List.of(ALICE + ":true", BOB + ":false"), users(get("/api/users", renewed)));

    assertEquals(200, post("/api/sign-out", null, renewed).status());
    assertClosedForSessionEnd(here);

    stopServer();
    startServer();
    signIn(ALICE, NEW_PW);
  }

  @Test
  void signingOutEndsTheSessionForTheReplacedCookieToo() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String renewed = session(post("/api/users/password", passwordChange(NEW_PW, PW), alice));
    assertEquals(200, post("/api/sign-out", null, renewed).status());
    assertEquals(401, status(alice));
    assertEquals(401, status(renewed));
  }

  @Test
  void theOnlyAccountCanChangeItsPassword() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    assertEquals(200, post("/api/users/password", passwordChange(NEW_PW, PW), alice).status());
    signIn(ALICE, NEW_PW);
  }

  @Test
  void aWrongCurrentPasswordIsRefusedAndThrottledAndChangesNothing() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String aliceAgain = signIn(ALICE, PW);
    for (int i = 0; i < 5; i++) {
      assertError(
          post("/api/users/password", passwordChange(NEW_PW, WRONG_PW), alice),
          401,
          "SIGN_IN_FAILED");
    }
    assertError(
        post("/api/users/password", passwordChange(NEW_PW, PW), alice), 429, "UNLOCK_THROTTLED");
    assertEquals(200, status(aliceAgain));
    signIn(ALICE, PW);
  }

  @Test
  void changingAPasswordNeedsASessionAndBothPasswords() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    assertError(post("/api/users/password", passwordChange(NEW_PW, PW), null), 401, "UNAUTHORIZED");
    assertError(post("/api/users/password", passwordChange("", PW), alice), 400, "INVALID_REQUEST");
    assertError(
        post("/api/users/password", "{\"password\":\"" + NEW_PW + "\"}", alice),
        400,
        "INVALID_REQUEST");
    signIn(ALICE, PW);
  }

  @Test
  void aPasswordThatCannotBeWrittenLeavesTheOldOneWorking() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String aliceAgain = signIn(ALICE, PW);
    // A folder with something in it, where the new file would be written, cannot be replaced.
    Path inTheWay = data.resolve(SignIn.ACCOUNTS_FILE + UserAccounts.TEMP_SUFFIX);
    Files.createDirectory(inTheWay);
    Files.createFile(inTheWay.resolve("x"));
    assertError(
        post("/api/users/password", passwordChange(NEW_PW, PW), alice), 500, "INTERNAL_ERROR");
    assertEquals(200, status(aliceAgain));
    assertError(post("/api/sign-in", creds(ALICE, NEW_PW), null), 401, "SIGN_IN_FAILED");
    signIn(ALICE, PW);
  }

  // ---- session expiry --------------------------------------------------------------------------

  @Test
  void aSessionIdleFor12HoursEndsAndEachRequestRenewsIt() throws Exception {
    startWithPlainBook();
    String cookie = firstAccount();
    for (int i = 0; i < 3; i++) {
      millis += 11 * HOUR;
      assertEquals(200, status(cookie));
    }
    millis += 12 * HOUR + 1000;
    assertError(get("/api/users", cookie), 401, "UNAUTHORIZED");
  }

  @Test
  void sessionChecksHealthChecksAndWebSocketUpgradesDoNotRenewASession() throws Exception {
    startWithPlainBook();
    String polled = firstAccount();
    String upgraded = signIn(ALICE, PW);
    millis += 11 * HOUR;
    assertEquals(204, get("/api/session", polled).status());
    assertEquals(200, get("/api/health", polled).status());
    connect(upgraded).ws.abort();
    millis += HOUR + 1000;
    assertError(get("/api/users", polled), 401, "UNAUTHORIZED");
    assertError(get("/api/users", upgraded), 401, "UNAUTHORIZED");
  }

  @Test
  void aSessionEnds30DaysAfterSignInHoweverOftenItIsUsed() throws Exception {
    startWithPlainBook();
    String cookie = firstAccount();
    long start = millis;
    while (millis + 11 * HOUR < start + 30 * 24 * HOUR) {
      millis += 11 * HOUR;
      assertEquals(200, status(cookie));
    }
    millis = start + 30 * 24 * HOUR + 1000;
    assertError(get("/api/users", cookie), 401, "UNAUTHORIZED");
  }

  // ---- the WebSocket ---------------------------------------------------------------------------

  @Test
  void theWebSocketNeedsASessionAndSendsTheBookState() throws Exception {
    startWithPlainBook();
    assertUpgradeRefused(null);
    String cookie = firstAccount();
    assertUpgradeRefused(null);
    assertUpgradeRefused("mr_session_" + app.port() + "=CANARY_FORGED_TOKEN");
    TestSocket s = connect(cookie);
    await(() -> !s.messages.isEmpty());
    assertTrue(s.messages.get(0).contains("UNLOCKED"), "the book state comes first");
  }

  @Test
  void signingOutOrBeingRemovedClosesThatSocketOnlyAndNothingMoreIsSentToIt() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String bob = addBob(alice);
    String aliceAgain = signIn(ALICE, PW);
    TestSocket leaving = connect(aliceAgain);
    TestSocket staying = connect(alice);
    TestSocket removed = connect(bob);

    assertEquals(200, post("/api/sign-out", null, aliceAgain).status());
    Resp payee = post("/api/payees", "{\"name\":\"CANARY_PAYEE\"}", alice);
    assertTrue(payee.status() < 300, payee.body());
    String change =
        "{\"name\":\"CANARY_PAYEE_2\",\"hidden\":false,\"defaultCategoryUid\":null,"
            + "\"notes\":null,\"aliases\":[]}";
    String path = "/api/payees/" + payee.json().get("uid").asText();
    String version = send("GET", path, null, alice).json().get("version").asText();
    Resp changed = send("PUT", path + "?version=" + version, change, alice);
    assertEquals(200, changed.status(), changed.body());
    assertClosedForSessionEnd(leaving);
    await(() -> staying.messages.stream().anyMatch(m -> m.contains("\"change\"")));
    assertFalse(leaving.messages.stream().anyMatch(m -> m.contains("\"change\"")));

    assertEquals(200, post("/api/users/remove", removal(userId(BOB, alice), PW), alice).status());
    assertClosedForSessionEnd(removed);
    assertFalse(staying.closed.isDone(), "another user's socket stays open");
  }

  @Test
  void anExpiredSessionsSocketIsClosedWithoutAnyRequest() throws Exception {
    startWithPlainBook();
    String cookie = firstAccount();
    TestSocket s = connect(cookie);
    millis += 12 * HOUR + 1000;
    assertClosedForSessionEnd(s);
    assertUpgradeRefused(cookie);
  }

  // ---- each user's settings --------------------------------------------------------------------

  @Test
  void eachUserStartsWithACopyOfTheHouseholdSettingsAndChangesOnlyTheirOwn() throws Exception {
    startWithPlainBook();
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + bookFile);
        var st = c.createStatement()) {
      st.executeUpdate(
          "update user_setting set locale = 'nl-NL', fy_start_month = 4, fy_start_day = 6,"
              + " first_day_of_week = 3 where user_id ="
              + " (select id from app_user where subject = 'local')");
    }
    String subject = ALICE.toLowerCase(Locale.ROOT);
    String alice = firstAccount();
    assertEquals("nl-NL|4|6|3", settingsOf(subject));
    assertEquals(ALICE, sql("select display_name from app_user where subject = '" + subject + "'"));

    assertEquals(200, saveSettings("en-AU", 7, alice).status());
    String bob = addBob(alice);
    assertEquals("nl-NL|4|6|3", settingsOf(BOB.toLowerCase(Locale.ROOT)));
    assertEquals(200, saveSettings("de-DE", 2, bob).status());

    assertEquals("en-AU", get("/api/settings", alice).json().get("locale").asText());
    assertEquals("de-DE", get("/api/settings", bob).json().get("locale").asText());
    assertEquals("nl-NL|4|6|3", settingsOf("local"));
  }

  @Test
  void aUserWhoSignsInBeforeThereIsABookGetsTheirRowAtTheFirstSettingsRequest() throws Exception {
    startServer();
    String alice = firstAccount();
    Resp made = post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}", alice);
    assertEquals(200, made.status(), made.body());
    Resp mine = get("/api/settings", alice);
    assertEquals(200, mine.status(), mine.body());
    assertEquals(
        ALICE,
        sql(
            "select display_name from app_user where subject = '"
                + ALICE.toLowerCase(Locale.ROOT)
                + "'"));
    assertEquals(settingsOf("local"), settingsOf(ALICE.toLowerCase(Locale.ROOT)));
  }

  @Test
  void aUserWhoSignsInWhileTheBookIsLockedGetsTheirOwnSettingsOnceItIsUnlocked() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    secrets.add(BOOK_PW);
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(bookFile, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(BOOK_PW)).writeFirst(bookFile, log);
    startServer();
    String alice = firstAccount();
    String bob = addBob(alice);
    Resp unlocked = post("/api/book/unlock", "{\"password\":\"" + BOOK_PW + "\"}", alice);
    assertEquals(200, unlocked.status(), unlocked.body());
    assertEquals(200, saveSettings("de-DE", 2, bob).status());
    assertNotEquals("de-DE", get("/api/settings", alice).json().get("locale").asText());
  }

  // ---- a window of an earlier sign-in ----------------------------------------------------------

  /** Names the sign-in a window shows, as the answers to its requests do. */
  private static String signInOf(Resp r) {
    return r.headers().firstValue(SignIn.SESSION_HEADER).orElseThrow();
  }

  @Test
  void aWindowOfAnEarlierSignInChangesNobodysSettings() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    addBob(alice);
    Resp form = get("/api/settings", alice);
    // Another tab signs in as Bob: both tabs send his cookie from now on.
    String bob = session(post("/api/sign-in", creds(BOB, BOB_PW), alice));
    Resp bobs = get("/api/settings", bob);
    String before = settingsOf(BOB.toLowerCase(Locale.ROOT));
    String alices = settingsOf(ALICE.toLowerCase(Locale.ROOT));

    shown = signInOf(form);
    // Even with the version that Bob's settings have, and for the choice that has none.
    long version = bobs.json().get("version").asLong();
    assertError(
        send("PUT", "/api/settings", settings("de-DE", 2, version), bob), 401, "UNAUTHORIZED");
    assertError(
        send("PUT", "/api/settings", "{\"forecastAccountUids\":[]}", bob), 401, "UNAUTHORIZED");
    assertError(get("/api/settings", bob), 401, "UNAUTHORIZED");
    assertEquals(before, settingsOf(BOB.toLowerCase(Locale.ROOT)));
    assertEquals(alices, settingsOf(ALICE.toLowerCase(Locale.ROOT)));

    shown = signInOf(bobs);
    assertEquals(200, saveSettings("de-DE", 2, bob).status());
    shown = null;
    assertEquals(200, saveSettings("fr-FR", 3, bob).status(), "a script names no sign-in");
  }

  @Test
  void aWindowOfAnEarlierSignInChangesNoPasswordEvenIfItIsTheSame() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    assertEquals(200, post("/api/users", newUser(BOB, PW, PW), alice).status());
    shown = signInOf(get("/api/users", alice));
    String bob = session(post("/api/sign-in", creds(BOB, PW), alice));
    assertError(post("/api/users/password", passwordChange(NEW_PW, PW), bob), 401, "UNAUTHORIZED");
    signIn(BOB, PW);
  }

  @Test
  void aWindowOfAnEarlierSignInCanStillSignTheBrowserOut() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    addBob(alice);
    shown = signInOf(get("/api/users", alice));
    String bob = session(post("/api/sign-in", creds(BOB, BOB_PW), alice));
    assertEquals(200, post("/api/sign-out", null, bob).status());
    shown = null;
    assertEquals(401, status(bob));
  }

  @Test
  void aSignInIsNamedOnlyToWhoeverIsSignedInAndKeepsItsNameWhenItsCookieChanges() throws Exception {
    startWithPlainBook();
    String alice = firstAccount();
    String named = signInOf(get("/api/users", alice));
    // Not the token, which would sign in whoever reads it.
    assertFalse(alice.contains(named));
    for (Resp r :
        List.of(
            get("/api/sign-in", null),
            get("/api/users", null),
            get("/api/users", "mr_session_1=x"))) {
      assertTrue(r.headers().firstValue(SignIn.SESSION_HEADER).isEmpty());
      assertFalse(r.body().contains(named));
    }
    String renewed = session(post("/api/users/password", passwordChange(NEW_PW, PW), alice));
    assertEquals(named, signInOf(get("/api/users", renewed)));
    assertNotEquals(named, signInOf(get("/api/users", signIn(ALICE, NEW_PW))));
  }

  // ---- restarts and modes ----------------------------------------------------------------------

  @Test
  void accountsSurviveARestartButSessionsAndSetupCodesDoNot() throws Exception {
    startWithPlainBook();
    String old = firstAccount();
    startServer();
    assertFalse(Files.exists(data.resolve(SignIn.CODE_FILE)));
    assertFalse(get("/api/sign-in", null).json().get("firstAccountNeeded").asBoolean());
    // The new port renames the cookie, so send the old token under the new name.
    String renamed = "mr_session_" + app.port() + old.substring(old.indexOf('='));
    assertError(get("/api/users", renamed), 401, "UNAUTHORIZED");
    signIn(ALICE, PW);
  }

  @Test
  void aDamagedAccountsFileStopsTheSignInFromOpeningAndMakesNoNewCode() throws Exception {
    startWithPlainBook();
    firstAccount();
    stopServer();
    Files.writeString(data.resolve(SignIn.ACCOUNTS_FILE), "{CANARY_DAMAGED");
    secrets.add("CANARY_DAMAGED");
    secrets.add(tmp.toString());
    assertThrows(RuntimeException.class, this::openSignIn);
    assertFalse(Files.exists(data.resolve(SignIn.CODE_FILE)));
  }

  @Test
  void anAccountsFileThatAsksForMoreMemoryThanTheHeapHasIsRefusedWhenRead() throws Exception {
    startWithPlainBook();
    firstAccount();
    Path file = data.resolve(SignIn.ACCOUNTS_FILE);
    long smallestHeap = 128L << 20;
    UserAccounts.read(file, smallestHeap);
    String json = Files.readString(file);
    String greedy = json.replaceFirst("\"memoryKib\"\\s*:\\s*64\\b", "\"memoryKib\":655360");
    assertFalse(greedy.equals(json));
    Files.writeString(file, greedy);
    assertThrows(UserAccounts.FileException.class, () -> UserAccounts.read(file, smallestHeap));
  }

  @Test
  void serverModeNeedsASignInAndStandaloneRefusesOne() {
    tracker = WindowTracker.counting();
    Clock day = Clock.systemDefaultZone();
    Books none = null;
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ServerApp.create(config(Mode.SERVER), log, tracker, null, null, none, day, cfg -> {}));
    Guard guard = Guard.create(() -> {});
    SignIn signIn = openSignIn();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ServerApp.create(
                config(Mode.STANDALONE), log, tracker, guard, signIn, none, day, cfg -> {}));
  }

  @Test
  void standaloneServesItsWindowWithoutAnySignIn() throws Exception {
    Book.create(bookFile, log).close();
    Config c = config(Mode.STANDALONE);
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> 0L));
    tracker = WindowTracker.counting();
    Guard guard = Guard.create(() -> {});
    app =
        ServerApp.create(
            c, log, tracker, guard, null, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
    String cookie = Guard.cookieName(app.port()) + "=" + guard.token();
    assertEquals(200, get("/api/health", cookie).status());
    assertEquals(200, get("/api/settings", cookie).status());
  }
}
