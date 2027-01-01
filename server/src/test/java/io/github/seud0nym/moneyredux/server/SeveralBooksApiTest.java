package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.imports.Extraction;
import io.github.seud0nym.moneyredux.server.imports.StagingSamples;
import io.github.seud0nym.moneyredux.server.standalone.FileDialog;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Several books (issue #612): every request and socket says which book it is for, and no book sees
 * another's data or news. Synthetic books, canary names: no name, id or path may reach a log.
 */
class SeveralBooksApiTest {

  private static final String NAME_A = "CANARY_BOOK_ALPHA_612";
  private static final String NAME_B = "CANARY_BOOK_BRAVO_612";
  private static final String NAME_C = "CANARY_BOOK_CHARLIE_612";
  private static final String NAME_D = "CANARY_BOOK_DELTA_612";
  private static final String DATA_DIR = "CANARY_DATA_DIR_612";
  private static final String PASSWORD = "CANARY_PASSWORD_612";
  private static final String WRONG_PASSWORD = "CANARY_WRONG_PASSWORD_612";
  private static final String USER = "CanaryAlice_612";
  private static final String USER_PASSWORD = "CANARY_PW_ALICE_612";
  private static final String NEW_PASSWORD = "CANARY_NEW_PW_ALICE_612";
  private static final String OTHER_USER = "CanaryBob_612";
  private static final String OTHER_PASSWORD = "CANARY_PW_BOB_612";
  private static final String ID_A = "01900000-0000-7000-8000-00000000000a";
  private static final String ID_B = "01900000-0000-7000-8000-00000000000b";
  private static final String ID_C = "01900000-0000-7000-8000-00000000000c";
  private static final String ID_D = "01900000-0000-7000-8000-00000000000d";
  private static final String UNKNOWN_ID = "01900000-0000-7000-8000-0000000000ff";
  private static final String HEADER = "X-MoneyRedux-Book";
  private static final String NOT_A_BOOK = "CANARY_NOT_A_BOOK_612 ";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<WebSocket> sockets = new ArrayList<>();
  private Mode mode = Mode.SERVER;
  private Path data;
  private Guard guard;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  /** What one HTTP call returned. */
  private record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }
  }

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectory(tmp.resolve(DATA_DIR));
  }

  @AfterEach
  void stopAndCheckTheLog() throws Exception {
    if (gate != null) {
      gate.countDown();
    }
    stop();
    String logged = logBuffer.toString(StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
    assertFalse(logged.contains("canary"), "a name, password or path in the log");
    assertFalse(logged.contains(tmp.getFileName().toString().toLowerCase(Locale.ROOT)));
    for (String id : List.of(ID_A, ID_B, ID_C, ID_D, UNKNOWN_ID)) {
      assertFalse(logged.contains(id), "a book's id in the log");
    }
  }

  private void stop() throws Exception {
    for (WebSocket s : sockets) {
      s.abort();
    }
    sockets.clear();
    if (app != null) {
      app.stop();
      app = null;
    }
    if (tracker != null) {
      tracker.close();
      tracker = null;
    }
    if (books != null) {
      books.close();
      books = null;
    }
  }

  private Config config() {
    return new Config(
        mode,
        "127.0.0.1",
        0,
        data,
        true,
        tmp.resolve("logs"),
        data.resolve("book.sqlite"),
        Duration.ofSeconds(15));
  }

  private Books startBooks(Config c) {
    // A clock that does not move: a slow run cannot outwait a throttle it means to meet.
    return Books.start(
        c,
        log,
        Locale.forLanguageTag("en-AU"),
        () -> new UnlockThrottle(() -> FROZEN_NANOS),
        this::extract);
  }

  /** Starts the books and the server over them, stopping any already running. */
  private void serve() throws Exception {
    serve(config());
  }

  private void serve(Config c) throws Exception {
    stop();
    books = startBooks(c);
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    app =
        SignedInServer.create(c, log, tracker, guard, books, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  // ---- books ----

  private Path fileA() {
    return data.resolve("book.sqlite");
  }

  private Path inBooks(String id) {
    return data.resolve("books").resolve(id).resolve("book.sqlite");
  }

  private void plainBook(Path file, String name) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book book = Book.create(file, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
  }

  private byte[] encryptedBook(Path file, String name) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(file, key, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    return key;
  }

  private static void damagedFile(Path file) throws Exception {
    Files.createDirectories(file.getParent());
    Files.writeString(file, NOT_A_BOOK.repeat(10));
  }

  private static ObjectNode entry(String id, String name, String place) {
    return JSON.createObjectNode().put("id", id).put("name", name).put("place", place);
  }

  private static ObjectNode entryA() {
    return entry(ID_A, NAME_A, "book.sqlite");
  }

  private static ObjectNode inFolder(String id, String name) {
    return entry(id, name, "books/" + id + "/book.sqlite");
  }

  /** Writes {@code books.json}; each pair of {@code lastUsed} is a subject and an id or null. */
  private void writeList(Map<String, String> lastUsed, ObjectNode... entries) throws Exception {
    ObjectNode root = JSON.createObjectNode().put("format", 1);
    var list = root.putArray("books");
    for (ObjectNode e : entries) {
      list.add(e);
    }
    var used = root.putObject("lastUsed");
    lastUsed.forEach(used::put);
    Files.createDirectories(data.resolve("books"));
    Files.write(data.resolve("books.json"), JSON.writeValueAsBytes(root));
  }

  private static Map<String, String> localUsed(String id) {
    Map<String, String> used = new LinkedHashMap<>();
    used.put("local", id);
    return used;
  }

  private JsonNode lastUsed() throws Exception {
    return JSON.readTree(Files.readAllBytes(data.resolve("books.json"))).required("lastUsed");
  }

  /** Two plain books, A where {@code book-file} names it and B in a folder of its own. */
  private void twoPlainBooks(Map<String, String> lastUsed) throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(inBooks(ID_B), NAME_B);
    writeList(lastUsed, entryA(), inFolder(ID_B, NAME_B));
  }

  private void twoEncryptedBooks() throws Exception {
    encryptedBook(fileA(), NAME_A);
    encryptedBook(inBooks(ID_B), NAME_B);
    writeList(Map.of(), entryA(), inFolder(ID_B, NAME_B));
  }

  // ---- http ----

  private HttpRequest.Builder request(String path) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    return b;
  }

  /** One request for the book {@code id}; with null, one that names none. */
  private Resp send(String method, String path, String id, String body) throws Exception {
    HttpRequest.Builder b = request(path);
    if (id != null) {
      b.header(HEADER, id);
    }
    if (!method.equals("GET")) {
      b.header("Content-Type", "application/json");
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String path, String id) throws Exception {
    return send("GET", path, id, null);
  }

  private Resp post(String path, String id, String body) throws Exception {
    return send("POST", path, id, body);
  }

  private static JsonNode ok(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json();
  }

  private static JsonNode created(Resp r) throws Exception {
    assertEquals(201, r.status(), r.body());
    return r.json();
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().required("code").asText());
    assertFalse(r.body().contains("CANARY"), "a canary in an error");
    assertFalse(r.body().contains(tmp.getFileName().toString()), "a path in an error");
    for (String id : List.of(ID_A, ID_B, ID_C, ID_D, UNKNOWN_ID)) {
      assertFalse(r.body().contains(id), "a book's id in an error");
    }
  }

  private String state(String id) throws Exception {
    JsonNode state = ok(get("/api/book/state", id));
    assertEquals(id, state.required("id").asText());
    return state.required("state").asText();
  }

  private JsonNode apiBooks() throws Exception {
    Resp r = get("/api/books", null);
    assertFalse(r.body().contains(tmp.getFileName().toString()), "a path in the list");
    return ok(r);
  }

  private String listed(String id) throws Exception {
    for (JsonNode b : apiBooks().required("books")) {
      if (b.required("id").asText().equals(id)) {
        return b.required("state").asText();
      }
    }
    throw new AssertionError("the book is not listed");
  }

  private String current() throws Exception {
    JsonNode current = apiBooks().required("current");
    return current.isNull() ? null : current.asText();
  }

  private String newAccount(String id, String name) throws Exception {
    return created(
            post(
                "/api/accounts",
                id,
                "{\"name\":\""
                    + name
                    + "\",\"kind\":\"bank\",\"currencyCode\":\"AUD\","
                    + "\"openedOn\":\"2026-01-31\"}"))
        .required("uid")
        .asText();
  }

  private static String transaction(long first, long second) {
    return "{\"postedOn\":\"2026-12-31\",\"amountCents\":"
        + (first + second)
        + ",\"currencyCode\":\"AUD\",\"splits\":[{\"amountCents\":"
        + first
        + "},{\"amountCents\":"
        + second
        + "}]}";
  }

  private Resp unlock(String id, String password) throws Exception {
    return post("/api/book/unlock", id, "{\"password\":\"" + password + "\"}");
  }

  // ---- sockets ----

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  private WebSocket.Builder socket() {
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    return b;
  }

  private URI socketUri(String id) {
    String query = id == null ? "" : "?book=" + id;
    return URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH + query);
  }

  /** A window's socket; returns what it is sent, as it arrives. */
  private List<String> connect(String id) throws Exception {
    TestSocket s = TestSocket.open(socket(), socketUri(id));
    sockets.add(s.ws);
    return s.messages;
  }

  private void assertHandshakeRefused(String id, int status) {
    ExecutionException e =
        assertThrows(
            ExecutionException.class,
            () ->
                socket()
                    .buildAsync(socketUri(id), new WebSocket.Listener() {})
                    .get(5, TimeUnit.SECONDS));
    assertEquals(
        status,
        assertInstanceOf(WebSocketHandshakeException.class, e.getCause())
            .getResponse()
            .statusCode());
  }

  private static List<JsonNode> ofType(List<String> messages, String type) {
    List<JsonNode> out = new ArrayList<>();
    for (String m : messages) {
      try {
        JsonNode node = JSON.readTree(m);
        if (node.required("type").asText().equals(type)) {
          out.add(node);
        }
      } catch (java.io.IOException e) {
        throw new AssertionError("a message that is not JSON", e);
      }
    }
    return out;
  }

  /** The uids of the changes a window was told of, in order. */
  private static List<String> changes(List<String> messages) {
    return ofType(messages, "change").stream().map(m -> m.required("uid").asText()).toList();
  }

  private static boolean toldState(List<String> messages, String id, String state) {
    return ofType(messages, "book").stream()
        .anyMatch(
            m ->
                m.required("id").asText().equals(id) && m.required("state").asText().equals(state));
  }

  private static void awaitFirstState(List<String> messages, String id, String state)
      throws Exception {
    await("the state sent on connect", () -> !messages.isEmpty());
    JsonNode first = JSON.readTree(messages.get(0));
    assertEquals("book", first.required("type").asText());
    assertEquals(id, first.required("id").asText());
    assertEquals(state, first.required("state").asText());
  }

  // ---- naming the book ----

  @Test
  void aRequestThatNamesNoBookIsServedWhileThereIsOnlyOne() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(Map.of(), entryA());
    serve();

    ok(get("/api/accounts", null));
    JsonNode state = ok(get("/api/book/state", null));
    assertEquals(ID_A, state.required("id").asText());
    assertEquals("UNLOCKED", state.required("state").asText());
    awaitFirstState(connect(null), ID_A, "UNLOCKED");
  }

  @Test
  void aRequestThatNamesNoBookIsRefusedWhileThereAreTwo() throws Exception {
    twoPlainBooks(Map.of());
    serve();

    assertError(get("/api/accounts", null), 400, "BOOK_NOT_NAMED");
    assertError(get("/api/book/state", null), 400, "BOOK_NOT_NAMED");
    assertError(
        post("/api/payees", null, "{\"name\":\"CANARY_PAYEE_NOWHERE\"}"), 400, "BOOK_NOT_NAMED");
    assertHandshakeRefused(null, 400);
    for (String id : List.of(ID_A, ID_B)) {
      assertFalse(ok(get("/api/payees", id)).toString().contains("CANARY_PAYEE_NOWHERE"));
    }
  }

  @Test
  void anUnknownBookIsNotFoundByRequestOrBySocket() throws Exception {
    twoPlainBooks(Map.of());
    serve();

    for (String id : List.of(UNKNOWN_ID, "CANARY_NOT_AN_ID")) {
      assertError(get("/api/accounts", id), 404, "NOT_FOUND");
      assertError(get("/api/book/state", id), 404, "NOT_FOUND");
      assertError(post("/api/payees", id, "{\"name\":\"CANARY_PAYEE\"}"), 404, "NOT_FOUND");
      assertHandshakeRefused(id, 404);
    }
  }

  @Test
  void routesThatAreForNoBookIgnoreTheHeader() throws Exception {
    twoPlainBooks(Map.of());
    serve();

    for (String path : List.of("/api/books", "/api/health", "/api/about")) {
      ok(get(path, null));
      ok(get(path, UNKNOWN_ID));
    }
    assertEquals(204, get("/api/session", UNKNOWN_ID).status());
    JsonNode list = apiBooks();
    assertFalse(list.required("oneAtATime").asBoolean());
    assertEquals(2, list.required("books").size());
    assertEquals("OPEN", listed(ID_A));
    assertEquals("OPEN", listed(ID_B));
  }

  // ---- two books apart ----

  @Test
  void twoBooksNeverShowEachOthersAccountsPayeesSettingsOrTransactions() throws Exception {
    twoPlainBooks(Map.of());
    serve();
    String settingsBefore = ok(get("/api/settings", ID_B)).toString();

    String accountA = newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    String accountB = newAccount(ID_B, "CANARY_ACCOUNT_BRAVO");
    created(post("/api/payees", ID_A, "{\"name\":\"CANARY_PAYEE_ALPHA\"}"));
    created(post("/api/payees", ID_B, "{\"name\":\"CANARY_PAYEE_BRAVO\"}"));
    created(
        post("/api/accounts/" + accountA + "/transactions", ID_A, transaction(-100_000, -23_457)));
    created(
        post("/api/accounts/" + accountB + "/transactions", ID_B, transaction(-700_000, -65_431)));
    long version = ok(get("/api/settings", ID_A)).required("version").asLong();
    ok(
        send(
            "PUT",
            "/api/settings",
            ID_A,
            "{\"locale\":\"en-NZ\",\"fyStartMonth\":4,\"fyStartDay\":1,\"firstDayOfWeek\":1,"
                + "\"version\":"
                + version
                + "}"));

    for (String path : List.of("/api/accounts", "/api/payees")) {
      String a = ok(get(path, ID_A)).toString();
      String b = ok(get(path, ID_B)).toString();
      assertTrue(a.contains("ALPHA") && !a.contains("BRAVO"), path);
      assertTrue(b.contains("BRAVO") && !b.contains("ALPHA"), path);
    }
    String registerA = ok(get("/api/accounts/" + accountA + "/register", ID_A)).toString();
    String registerB = ok(get("/api/accounts/" + accountB + "/register", ID_B)).toString();
    assertTrue(registerA.contains("-123457") && !registerA.contains("-765431"));
    assertTrue(registerB.contains("-765431") && !registerB.contains("-123457"));

    assertEquals("en-NZ", ok(get("/api/settings", ID_A)).required("locale").asText());
    assertEquals(settingsBefore, ok(get("/api/settings", ID_B)).toString());

    // One book's account is nothing in the other.
    assertError(get("/api/accounts/" + accountA, ID_B), 404, "NOT_FOUND");
    assertError(get("/api/accounts/" + accountA + "/register", ID_B), 404, "NOT_FOUND");
    assertError(
        post("/api/accounts/" + accountA + "/transactions", ID_B, transaction(-1, -2)),
        404,
        "NOT_FOUND");
    assertEquals(registerA, ok(get("/api/accounts/" + accountA + "/register", ID_A)).toString());
  }

  @Test
  void aChangeReachesTheWindowsOfItsOwnBookOnly() throws Exception {
    twoPlainBooks(Map.of());
    serve();
    List<String> windowA = connect(ID_A);
    List<String> windowB = connect(ID_B);
    awaitFirstState(windowA, ID_A, "UNLOCKED");
    awaitFirstState(windowB, ID_B, "UNLOCKED");

    String first = newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    await("A's change", () -> !changes(windowA).isEmpty());
    String second = newAccount(ID_B, "CANARY_ACCOUNT_BRAVO");
    await("B's change", () -> !changes(windowB).isEmpty());
    assertEquals(List.of(second), changes(windowB), "B's first change is its own");
    String third = newAccount(ID_A, "CANARY_ACCOUNT_ALPHA_TWO");
    await("A's second change", () -> changes(windowA).size() >= 2);
    assertEquals(List.of(first, third), changes(windowA));
    assertEquals(List.of(second), changes(windowB));
    assertFalse(toldState(windowA, ID_B, "UNLOCKED"));
    assertFalse(toldState(windowB, ID_A, "UNLOCKED"));
  }

  @Test
  void aWindowThatShowsTheListIsOnlyToldThatTheServerIsThere() throws Exception {
    twoPlainBooks(Map.of());
    serve();
    List<String> window = connect("none");
    await("a first message", () -> !window.isEmpty());

    newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    newAccount(ID_B, "CANARY_ACCOUNT_BRAVO");
    int before = window.size();
    await("two more messages", () -> window.size() >= before + 2);

    for (String message : window) {
      assertEquals("{\"type\":\"alive\"}", message);
    }
  }

  @Test
  void lockingOneBookLeavesTheOtherOpenAndItsWindowsUntold() throws Exception {
    twoEncryptedBooks();
    serve();
    ok(unlock(ID_A, PASSWORD));
    assertEquals("LOCKED", state(ID_B));
    ok(unlock(ID_B, PASSWORD));
    List<String> windowA = connect(ID_A);
    List<String> windowB = connect(ID_B);
    awaitFirstState(windowA, ID_A, "UNLOCKED");
    awaitFirstState(windowB, ID_B, "UNLOCKED");

    ok(post("/api/book/lock", ID_A, null));
    await("A's lock", () -> toldState(windowA, ID_A, "LOCKED"));
    String change = newAccount(ID_B, "CANARY_ACCOUNT_BRAVO");
    await("B's change", () -> !changes(windowB).isEmpty());

    assertEquals(List.of(change), changes(windowB));
    assertEquals(1, ofType(windowB, "book").size(), "only what it was sent on connect");
    assertEquals("UNLOCKED", state(ID_B));
    assertError(get("/api/accounts", ID_A), 423, "BOOK_LOCKED");
    assertEquals("LOCKED", listed(ID_A));
    assertEquals("OPEN", listed(ID_B));
  }

  @Test
  void wrongPasswordsForOneBookDoNotDelayTheOther() throws Exception {
    twoEncryptedBooks();
    serve();
    for (int i = 0; i < UnlockThrottle.FREE_FAILURES; i++) {
      assertError(unlock(ID_A, WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    }
    assertError(unlock(ID_A, WRONG_PASSWORD), 429, "UNLOCK_THROTTLED");

    assertError(unlock(ID_B, WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    ok(unlock(ID_B, PASSWORD));
    assertError(unlock(ID_A, PASSWORD), 429, "UNLOCK_THROTTLED");
  }

  @Test
  void unlockingOneBookLeavesAnothersWorkingFilesAlone() throws Exception {
    plainBook(fileA(), NAME_A);
    encryptedBook(inBooks(ID_B), NAME_B);
    writeList(Map.of(), entryA(), inFolder(ID_B, NAME_B));
    serve();
    Path folder = data.resolve("import-tmp").resolve(ID_A);
    assertTrue(Files.isDirectory(folder), "an open book has a folder of its own");
    Path working = Files.writeString(folder.resolve("CANARY_WORKING"), "CANARY_WORKING");

    ok(unlock(ID_B, PASSWORD));
    assertTrue(Files.exists(working));
    assertTrue(Files.isDirectory(data.resolve("import-tmp").resolve(ID_B)));
    ok(post("/api/book/lock", ID_B, null));
    assertTrue(Files.exists(working));
  }

  // ---- server mode ----

  @Test
  void aServerStartsWithBooksThatCannotBeOpenedAndListsEachWithItsProblem() throws Exception {
    plainBook(fileA(), NAME_A);
    damagedFile(inBooks(ID_B));
    plainBook(inBooks(ID_D), NAME_D);
    writeList(
        Map.of(), entryA(), inFolder(ID_B, NAME_B), inFolder(ID_C, NAME_C), inFolder(ID_D, NAME_D));

    try (BookLock _ = BookLock.acquire(inBooks(ID_D), log)) {
      serve();
      assertEquals("OPEN", listed(ID_A));
      assertEquals("DAMAGED", listed(ID_B));
      assertEquals("MISSING", listed(ID_C));
      assertEquals("IN_USE", listed(ID_D));
      ok(get("/api/accounts", ID_A));
      assertError(get("/api/accounts", ID_B), 423, "BOOK_DAMAGED");
      stop();
    }
  }

  @Test
  void aServerDoesNotServeABookOutsideItsDataFolder() throws Exception {
    plainBook(fileA(), NAME_A);
    Path outside = tmp.resolve("CANARY_OUTSIDE_612").resolve("book.sqlite");
    plainBook(outside, NAME_B);
    writeList(Map.of(), entryA(), entry(ID_B, NAME_B, outside.toString()));
    serve();

    assertEquals("NOT_SERVED", listed(ID_B));
    assertError(get("/api/accounts", ID_B), 404, "NOT_FOUND");
    assertError(get("/api/book/state", ID_B), 404, "NOT_FOUND");
    assertHandshakeRefused(ID_B, 404);
    assertFalse(apiBooks().toString().contains("CANARY_OUTSIDE_612"), "a path in the answer");
  }

  @Test
  void aListedBookThatIsGoneFromWhereTheBookFileNamesItCanBeMadeAgain() throws Exception {
    plainBook(inBooks(ID_B), NAME_B);
    writeList(Map.of(), entryA(), inFolder(ID_B, NAME_B));
    serve();
    assertEquals("MISSING", listed(ID_A));
    assertEquals("NO_BOOK", state(ID_A));

    ok(post("/api/book/setup/plain", ID_A, "{\"confirmNotEncrypted\":true}"));

    assertEquals("OPEN", listed(ID_A));
    assertEquals("OPEN", listed(ID_B));
    assertTrue(Files.isRegularFile(fileA()));
  }

  @Test
  void theCurrentBookOnAServerIsTheOneThePersonUsedLast() throws Exception {
    twoPlainBooks(Map.of());
    serve();
    assertNull(current());

    ok(get("/api/accounts", ID_B));
    assertEquals(ID_B, current());
    ok(get("/api/accounts", ID_A));
    assertEquals(ID_A, current());
    assertEquals(ID_A, lastUsed().required(SignedInServer.SUBJECT).asText());

    serve();
    assertEquals(ID_A, current());
  }

  @Test
  void aServerHasNoRouteToOpenABook() throws Exception {
    twoPlainBooks(Map.of());
    serve();

    assertEquals(404, post("/api/books/" + ID_B + "/open", null, null).status());
    assertEquals("OPEN", listed(ID_B));
  }

  @Test
  void closingOnAServerLeavesTheBookOpenAndANewWindowShowsTheList() throws Exception {
    twoPlainBooks(Map.of());
    serve();
    ok(get("/api/accounts", ID_B));
    List<String> window = connect(ID_B);
    awaitFirstState(window, ID_B, "UNLOCKED");

    // Not the one used last: the other is still in use.
    ok(post("/api/books/" + ID_A + "/close", null, null));
    assertEquals(ID_B, current());

    assertEquals(
        "UNLOCKED",
        ok(post("/api/books/" + ID_B + "/close", null, null)).required("state").asText());
    assertNull(current());
    assertEquals("OPEN", listed(ID_B));
    assertFalse(toldState(window, ID_B, "CLOSED"));
    serve();
    assertNull(current());

    ok(get("/api/accounts", ID_B));
    assertEquals(ID_B, current());
  }

  @Test
  void theOnlyBookOnAServerIsNotShownToANewWindowOnceItWasClosed() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(Map.of(), entryA());
    serve();
    ok(get("/api/book/state", null));
    ok(get("/api/accounts", null));
    ok(post("/api/books/" + ID_A + "/close", null, null));

    assertError(get("/api/book/state", null), 400, "BOOK_NOT_NAMED");
    assertHandshakeRefused(null, 400);
    ok(get("/api/book/state", ID_A));

    // A script that names no book goes on working, and that is a use of the book.
    ok(get("/api/accounts", null));
    ok(get("/api/book/state", null));
  }

  @Test
  void closingAnUnknownBookOnAServerIsNotFound() throws Exception {
    twoPlainBooks(Map.of());
    serve();
    assertError(post("/api/books/" + UNKNOWN_ID + "/close", null, null), 404, "NOT_FOUND");
  }

  // ---- standalone ----

  @Test
  void standaloneOpensOneBookAtATimeAndTellsEveryWindowOfTheOneClosed() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();
    assertTrue(apiBooks().required("oneAtATime").asBoolean());
    assertEquals(ID_A, current());
    assertEquals("OPEN", listed(ID_A));
    assertEquals("CLOSED", listed(ID_B));
    assertEquals("CLOSED", state(ID_B));
    assertError(get("/api/accounts", ID_B), 423, "BOOK_CLOSED");
    assertError(get("/api/accounts", null), 400, "BOOK_NOT_NAMED");
    List<String> windowA = connect(ID_A);
    List<String> windowB = connect(ID_B);
    awaitFirstState(windowA, ID_A, "UNLOCKED");
    awaitFirstState(windowB, ID_B, "CLOSED");

    assertEquals(
        "UNLOCKED",
        ok(post("/api/books/" + ID_B + "/open", null, null)).required("state").asText());

    await("A's close", () -> toldState(windowA, ID_A, "CLOSED"));
    await("B's opening", () -> toldState(windowB, ID_B, "UNLOCKED"));
    assertEquals(ID_B, current());
    assertEquals(ID_B, lastUsed().required("local").asText());
    assertEquals("CLOSED", listed(ID_A));
    assertEquals("OPEN", listed(ID_B));
    assertError(get("/api/accounts", ID_A), 423, "BOOK_CLOSED");
    ok(get("/api/accounts", ID_B));

    // Neither changes anything.
    ok(post("/api/books/" + ID_B + "/open", null, null));
    ok(post("/api/books/" + ID_A + "/close", null, null));
    assertEquals("OPEN", listed(ID_B));
    assertEquals(ID_B, lastUsed().required("local").asText());

    assertEquals(
        "CLOSED", ok(post("/api/books/" + ID_B + "/close", null, null)).required("state").asText());
    await("B's close", () -> toldState(windowB, ID_B, "CLOSED"));
    assertNull(current());
    assertEquals("CLOSED", listed(ID_B));
    assertError(get("/api/accounts", ID_B), 423, "BOOK_CLOSED");
  }

  @Test
  void aLaunchNamingABookIsComparedWithTheOneOpenNow() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();
    assertFalse(books.isShowingOtherThan(fileA()));
    assertTrue(books.isShowingOtherThan(inBooks(ID_B)));

    ok(post("/api/books/" + ID_B + "/open", null, null));

    assertTrue(books.isShowingOtherThan(fileA()));
    assertFalse(books.isShowingOtherThan(inBooks(ID_B)));

    ok(post("/api/books/" + ID_B + "/close", null, null));

    assertFalse(books.isShowingOtherThan(fileA()));
    assertFalse(books.isShowingOtherThan(inBooks(ID_B)));
  }

  @Test
  void openingOrClosingAnUnknownBookIsNotFoundAndChangesNothing() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();

    assertError(post("/api/books/" + UNKNOWN_ID + "/open", null, null), 404, "NOT_FOUND");
    assertError(post("/api/books/" + UNKNOWN_ID + "/close", null, null), 404, "NOT_FOUND");
    assertEquals(ID_A, current());
  }

  @Test
  void standaloneStartsWithTheBookUsedLastOrTheListAfterAClose() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_B));
    serve();
    assertEquals(ID_B, current());
    assertEquals("CLOSED", listed(ID_A));

    ok(post("/api/books/" + ID_B + "/close", null, null));
    assertTrue(lastUsed().has("local"));
    assertTrue(lastUsed().required("local").isNull());
    serve();
    assertNull(current());
    assertEquals("CLOSED", listed(ID_A));
    assertEquals("CLOSED", listed(ID_B));

    ok(post("/api/books/" + ID_A + "/open", null, null));
    assertEquals(ID_A, lastUsed().required("local").asText());
    serve();
    assertEquals(ID_A, current());
    assertEquals("OPEN", listed(ID_A));
    assertEquals("CLOSED", listed(ID_B));
  }

  @Test
  void standaloneStartsWithTheBookFileThatWasGivenEvenAtTheDefaultPlace() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_B));
    Config c = config();
    serve(
        new Config(
            c.mode(),
            c.host(),
            c.port(),
            c.dataDir(),
            c.dataDirConfigured(),
            c.logDir(),
            c.bookFile(),
            true,
            c.shutdownGrace(),
            c.access(),
            c.openWindow(),
            c.allowSharedDataDir(),
            c.allowPlainSecrets(),
            c.bookKeyFile(),
            c.newWindow(),
            c.oidc()));
    assertEquals(ID_A, current());
    assertEquals("CLOSED", listed(ID_B));
  }

  @Test
  void lateNewsOfABookAsItWasBeforeItWasOpenedAgainIsNotTold() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();
    BookHolder before = books.configured().holder();
    ok(post("/api/books/" + ID_A + "/close", null, null));
    ok(post("/api/books/" + ID_A + "/open", null, null));
    List<String> window = connect(ID_A);
    awaitFirstState(window, ID_A, "UNLOCKED");

    // As from a request that made its change before the close, and tells of it only now.
    Method tell = BookHolder.class.getDeclaredMethod("notifyListeners", BookStatus.class);
    tell.setAccessible(true);
    tell.invoke(before, before.status());

    assertEquals(BookState.UNLOCKED, books.configured().windows().shown().state());
    String change = newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    await("the change", () -> !changes(window).isEmpty());
    assertEquals(List.of(change), changes(window));
    assertFalse(toldState(window, ID_A, "CLOSED"));
  }

  @Test
  void theListShowsWhyABookCouldNotBeOpenedUntilItIsOpened() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_B));
    try (BookLock _ = BookLock.acquire(inBooks(ID_B), log)) {
      serve();
      assertNull(current());
      assertEquals("IN_USE", listed(ID_B));
      ok(post("/api/books/" + ID_A + "/open", null, null));
      assertError(post("/api/books/" + ID_B + "/open", null, null), 409, "BOOK_OPEN_FAILED");
      assertEquals("IN_USE", listed(ID_B));
    }

    ok(post("/api/books/" + ID_B + "/open", null, null));
    assertEquals("OPEN", listed(ID_B));
    ok(post("/api/books/" + ID_B + "/close", null, null));
    assertEquals("CLOSED", listed(ID_B));
  }

  @Test
  void aBookThatCannotBeOpenedLeavesTheOpenBookOpen() throws Exception {
    mode = Mode.STANDALONE;
    plainBook(fileA(), NAME_A);
    damagedFile(inBooks(ID_B));
    plainBook(inBooks(ID_D), NAME_D);
    writeList(
        localUsed(ID_A),
        entryA(),
        inFolder(ID_B, NAME_B),
        inFolder(ID_C, NAME_C),
        inFolder(ID_D, NAME_D));
    serve();
    List<String> window = connect(ID_A);
    awaitFirstState(window, ID_A, "UNLOCKED");

    try (BookLock _ = BookLock.acquire(inBooks(ID_D), log)) {
      for (var failure : Map.of(ID_C, "MISSING", ID_D, "IN_USE").entrySet()) {
        Resp r = post("/api/books/" + failure.getKey() + "/open", null, null);
        assertError(r, 409, "BOOK_OPEN_FAILED");
        assertEquals(failure.getValue(), r.json().required("params").required("problem").asText());
      }
    }

    assertEquals(ID_A, current());
    assertEquals(ID_A, lastUsed().required("local").asText());
    ok(get("/api/accounts", ID_A));
    String change = newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    await("the change", () -> !changes(window).isEmpty());
    assertEquals(List.of(change), changes(window));
    assertFalse(toldState(window, ID_A, "CLOSED"));

    // A damaged one does open, as at a start: a backup can then be restored over it.
    assertEquals(
        "DAMAGED", ok(post("/api/books/" + ID_B + "/open", null, null)).required("state").asText());
    assertEquals("CLOSED", state(ID_A));
  }

  @Test
  void aClosedEncryptedBookAsksForItsPasswordWhenOpenedAgain() throws Exception {
    mode = Mode.STANDALONE;
    encryptedBook(fileA(), NAME_A);
    plainBook(inBooks(ID_B), NAME_B);
    writeList(localUsed(ID_A), entryA(), inFolder(ID_B, NAME_B));
    serve();
    assertEquals("LOCKED", state(ID_A));
    ok(unlock(ID_A, PASSWORD));

    ok(post("/api/books/" + ID_A + "/close", null, null));
    assertError(get("/api/accounts", ID_A), 423, "BOOK_CLOSED");
    assertEquals(
        "LOCKED", ok(post("/api/books/" + ID_A + "/open", null, null)).required("state").asText());
    assertError(get("/api/accounts", ID_A), 423, "BOOK_LOCKED");
    ok(unlock(ID_A, PASSWORD));
    ok(get("/api/accounts", ID_A));
  }

  @Test
  void openingAnotherBookLeavesTheFirstOnesWorkingFilesAlone() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();
    Path folder = data.resolve("import-tmp").resolve(ID_A);
    assertTrue(Files.isDirectory(folder), "an open book has a folder of its own");
    Path working = Files.writeString(folder.resolve("CANARY_WORKING"), "CANARY_WORKING");

    ok(post("/api/books/" + ID_B + "/open", null, null));

    assertTrue(Files.exists(working));
  }

  // ---- imports ----

  /** What the reader of Money files copies: a staging file with nothing private in it. */
  private Path staging;

  /** Holds each import back until it is opened. */
  private volatile CountDownLatch gate;

  /** In place of the reader of Money files. */
  private Extraction extract(
      Path money, String password, boolean fullAccountNumbers, Path workDir) {
    try {
      assertTrue(gate.await(20, TimeUnit.SECONDS), "the gate never opened");
      return new Extraction(Files.copy(staging, workDir.resolve("staging.sqlite")), null);
    } catch (IOException | InterruptedException e) {
      throw new AssertionError("the staging file was not made", e);
    }
  }

  /** Two books with nothing in them, which an import can fill. */
  private void twoEmptyBooks() throws Exception {
    staging =
        StagingSamples.minimal(
            Files.createDirectories(tmp.resolve("staging-template")), "template.sqlite");
    gate = new CountDownLatch(1);
    Book.create(fileA(), log).close();
    Files.createDirectories(inBooks(ID_B).getParent());
    Book.create(inBooks(ID_B), log).close();
    writeList(localUsed(ID_A), entryA(), inFolder(ID_B, NAME_B));
  }

  private Resp upload(String id, String name) throws Exception {
    String boundary = "----CanaryBoundary612";
    StringBuilder body = new StringBuilder();
    Map<String, String> fields = new LinkedHashMap<>();
    fields.put("lastModified", "1700000000000");
    fields.put("baseCurrency", "AUD");
    fields.put("bookName", name);
    fields.forEach(
        (field, value) ->
            body.append("--" + boundary + "\r\nContent-Disposition: form-data; name=\"")
                .append(field + "\"\r\n\r\n" + value + "\r\n"));
    body.append("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\";")
        .append(" filename=\"CANARY_UPLOAD_612.mny\"\r\n")
        .append("Content-Type: application/octet-stream\r\n\r\nCANARY_FILE_CONTENT_612\r\n--")
        .append(boundary + "--\r\n");
    HttpResponse<String> r =
        http.send(
            request("/api/import")
                .header(HEADER, id)
                .header("X-MoneyRedux-Request", "1")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private void awaitImported(List<String> window) throws Exception {
    await(
        "the end of the import",
        () ->
            ofType(window, "import").stream()
                .anyMatch(m -> m.at("/status/state").asText().equals("DONE")));
  }

  @Test
  void oneImportRunsAtATimeAndOnlyItsOwnBooksWindowsHearOfIt() throws Exception {
    twoEmptyBooks();
    serve();
    List<String> windowA = connect(ID_A);
    List<String> windowB = connect(ID_B);
    awaitFirstState(windowA, ID_A, "UNLOCKED");
    awaitFirstState(windowB, ID_B, "UNLOCKED");

    assertEquals(202, upload(ID_A, NAME_A).status());
    assertError(upload(ID_B, NAME_B), 409, "IMPORT_ELSEWHERE");
    assertError(upload(ID_A, NAME_A), 409, "CONFLICT");
    assertEquals("IDLE", ok(get("/api/import", ID_B)).at("/status/state").asText());
    gate.countDown();
    awaitImported(windowA);

    assertEquals(NAME_A, nameOf(ID_A));
    assertEquals("IDLE", ok(get("/api/import", ID_B)).at("/status/state").asText());
    // The next import may start as soon as the last one's end is told.
    assertEquals(202, upload(ID_B, NAME_B).status());
    awaitImported(windowB);
    assertEquals(NAME_B, nameOf(ID_B));
    assertTrue(
        ofType(windowB, "import").stream().noneMatch(m -> m.toString().contains("ALPHA")),
        "nothing of A's");
    int heardByA = ofType(windowA, "import").size();
    newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    await("A's change", () -> !changes(windowA).isEmpty());
    assertEquals(heardByA, ofType(windowA, "import").size(), "nothing of B's import");
  }

  private String nameOf(String id) throws Exception {
    for (JsonNode b : apiBooks().required("books")) {
      if (b.required("id").asText().equals(id)) {
        return b.required("name").asText();
      }
    }
    throw new AssertionError("the book is not listed");
  }

  @Test
  void aBookListThatCannotBeWrittenStopsNoBookAndSaysNothingOfThem() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();
    Files.createDirectories(data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY"));

    ok(post("/api/books/" + ID_B + "/open", null, null));
    ok(get("/api/accounts", ID_B));
    ok(post("/api/books/" + ID_B + "/close", null, null));

    assertNull(current());
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("event=books.file_failed"));
    assertTrue(logged.contains("WRITE_FAILED"));
  }

  @Test
  void aBookIsNotClosedWhileAnImportRunsInIt() throws Exception {
    mode = Mode.STANDALONE;
    twoEmptyBooks();
    serve();
    List<String> window = connect(ID_A);
    assertEquals(202, upload(ID_A, NAME_A).status());

    assertError(post("/api/books/" + ID_A + "/close", null, null), 409, "BOOK_BUSY");
    assertError(post("/api/books/" + ID_B + "/open", null, null), 409, "BOOK_BUSY");

    assertEquals(ID_A, current());
    assertEquals(ID_A, lastUsed().required("local").asText());
    // The one that was to take its place is let go again.
    BookLock.acquire(inBooks(ID_B), log).close();
    // Nor is one that the user chose from elsewhere opened, which could change it.
    Path chosen =
        Files.createDirectory(data.resolveSibling("CANARY_CHOSEN")).resolve("book.sqlite");
    Book.create(chosen, log).close();
    byte[] before = Files.readAllBytes(chosen);
    books.askWith(_ -> chosen);
    String choice = books.choices().ask(FileDialog.Kind.BOOK).id();
    await("the choice", () -> books.choices().view(choice).state() == FileChoiceState.CHOSEN);
    assertError(
        post("/api/books/from-file", null, "{\"choice\": \"" + choice + "\"}"), 409, "BOOK_BUSY");
    assertArrayEquals(before, Files.readAllBytes(chosen));
    assertFalse(Files.exists(BookLock.pathFor(chosen)), "the chosen book was opened");
    gate.countDown();
    awaitImported(window);
    assertFalse(toldState(window, ID_A, "CLOSED"));
    await(
        "the import to be over",
        () -> {
          try {
            return post("/api/books/" + ID_B + "/open", null, null).status() == 200;
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
    assertEquals(ID_B, current());
  }

  @Test
  void aBookWhoseLogCannotBeEmptiedClosesAndOpensAgain() throws Exception {
    mode = Mode.STANDALONE;
    twoPlainBooks(localUsed(ID_A));
    serve();
    String made = newAccount(ID_A, "CANARY_ACCOUNT_ALPHA");
    try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + fileA());
        Statement st = reader.createStatement()) {
      // An open read transaction on the log keeps the book's close from emptying it.
      st.execute("begin");
      st.executeQuery("select count(*) from account").close();

      ok(post("/api/books/" + ID_B + "/open", null, null));
      assertTrue(logBuffer.toString(StandardCharsets.UTF_8).contains("CHECKPOINT_FAILED"));
      assertEquals("CLOSED", listed(ID_A));
      assertEquals(ID_B, current());

      ok(post("/api/books/" + ID_A + "/open", null, null));
      assertEquals(ID_A, current());
      assertTrue(ok(get("/api/accounts", ID_A)).toString().contains(made), "kept in the log");
    }
  }

  @Test
  void aBookIsNotClosedWhileItIsReKeyed() throws Exception {
    mode = Mode.STANDALONE;
    encryptedBook(fileA(), NAME_A);
    plainBook(inBooks(ID_B), NAME_B);
    writeList(localUsed(ID_A), entryA(), inFolder(ID_B, NAME_B));
    serve();
    ok(unlock(ID_A, PASSWORD));
    List<ErrorCode> refused = new CopyOnWriteArrayList<>();
    books
        .configured()
        .holder()
        .onChange(
            s -> {
              if (s.state() == BookState.REKEYING) {
                refused.add(assertThrows(ApiException.class, () -> books.close(ID_A)).code());
                refused.add(assertThrows(ApiException.class, () -> books.open(ID_B)).code());
              }
            });

    ok(
        post(
            "/api/book/decrypt",
            ID_A,
            "{\"password\":\"" + PASSWORD + "\",\"confirmNotEncrypted\":true}"));

    assertEquals(List.of(ErrorCode.BOOK_BUSY, ErrorCode.BOOK_BUSY), refused);
    assertEquals("UNLOCKED", state(ID_A));
    assertEquals("CLOSED", state(ID_B));
  }

  @Test
  void aClosedBooksDataKeyIsGone() throws Exception {
    mode = Mode.STANDALONE;
    encryptedBook(fileA(), NAME_A);
    writeList(localUsed(ID_A), entryA());
    serve();
    ok(unlock(ID_A, PASSWORD));
    Field field = BookHolder.class.getDeclaredField("book");
    field.setAccessible(true);
    Book open = (Book) field.get(books.configured().holder());
    open.connection().close();

    ok(post("/api/books/" + ID_A + "/close", null, null));

    assertThrows(SQLException.class, open::connection, "no connection without the key");
    BookLock.acquire(fileA(), log).close();
  }

  // ---- signing in ----

  private SignIn openSignIn() {
    return SignIn.open(
        data,
        log,
        new UnlockThrottle(() -> 0L),
        Clock.systemUTC(),
        new PasswordKey.Params(64, 1, 1));
  }

  /** As {@link #serve}, with real sign-ins. */
  private void serveWithSignIn() throws Exception {
    stop();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            tmp.resolve("logs"),
            fileA(),
            Duration.ofSeconds(15),
            NetworkAccess.DEFAULT,
            true,
            false,
            false,
            null);
    SignIn signIn = openSignIn();
    books = startBooks(c);
    tracker = WindowTracker.counting();
    guard = null;
    app =
        ServerApp.create(
            c, log, tracker, null, signIn, books, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  private static String credentials(String code) {
    ObjectNode body = JSON.createObjectNode().put("name", USER).put("password", USER_PASSWORD);
    if (code != null) {
      body.put("code", code);
    }
    return body.toString();
  }

  /** Signs in and returns the session's cookie. */
  private String session(String path, String body) throws Exception {
    Resp r = post(path, null, body);
    assertEquals(200, r.status(), r.body());
    return r.headers().allValues("Set-Cookie").stream()
        .filter(c -> c.startsWith("mr_session_"))
        .findFirst()
        .orElseThrow()
        .split(";", 2)[0];
  }

  private String stateAs(String cookie, String id) throws Exception {
    HttpResponse<String> r =
        http.send(
            request("/api/book/state").header("Cookie", cookie).header(HEADER, id).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode(), r.body());
    return JSON.readTree(r.body()).required("state").asText();
  }

  /** Makes the account, then gives each of these books a wrap for its password. */
  private void accountThatUnlocks(Map<Path, byte[]> dataKeys) throws Exception {
    serveWithSignIn();
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    session("/api/sign-in/first", credentials(code));
    stop();
    String holder =
        JSON.readTree(Files.readAllBytes(data.resolve(SignIn.ACCOUNTS_FILE)))
            .required("accounts")
            .get(0)
            .required("holder")
            .asText();
    addWraps(dataKeys, holder, USER_PASSWORD);
  }

  private void addWraps(Map<Path, byte[]> dataKeys, String holder, String password)
      throws Exception {
    for (var book : dataKeys.entrySet()) {
      Path file = book.getKey();
      KeyFile keys =
          KeyFile.read(file, log)
              .withPasswordWrap(holder, PasswordKey.utf8Nfc(password), book.getValue());
      Files.delete(KeyFile.pathFor(file));
      keys.writeFirst(file, log);
    }
  }

  /** The holder of the account's wraps in every book. */
  private String holderOf(String name) throws Exception {
    for (JsonNode a :
        JSON.readTree(Files.readAllBytes(data.resolve(SignIn.ACCOUNTS_FILE)))
            .required("accounts")) {
      if (a.required("name").asText().equals(name)) {
        return a.required("holder").asText();
      }
    }
    return fail("no such account");
  }

  private Resp postAs(String cookie, String path, ObjectNode body) throws Exception {
    HttpResponse<String> r =
        http.send(
            request(path)
                .header("Cookie", cookie)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp changePassword(String cookie) throws Exception {
    return postAs(
        cookie,
        "/api/users/password",
        JSON.createObjectNode().put("password", NEW_PASSWORD).put("ownPassword", USER_PASSWORD));
  }

  private Resp removeOther(String cookie) throws Exception {
    HttpResponse<String> users =
        http.send(
            request("/api/users").header("Cookie", cookie).build(),
            HttpResponse.BodyHandlers.ofString());
    for (JsonNode u : JSON.readTree(users.body()).required("users")) {
      if (u.required("name").asText().equals(OTHER_USER)) {
        return postAs(
            cookie,
            "/api/users/remove",
            JSON.createObjectNode()
                .put("id", u.required("id").asText())
                .put("ownPassword", USER_PASSWORD));
      }
    }
    return fail("no such account");
  }

  private void assertUnwraps(Path file, String holder, String password, byte[] dataKey)
      throws Exception {
    assertArrayEquals(
        dataKey, KeyFile.read(file, log).unwrap(holder, PasswordKey.utf8Nfc(password)));
  }

  private void assertDoesNotUnwrap(Path file, String holder, String password) {
    KeyFile keys = KeyFile.read(file, log);
    assertThrows(BookKeyException.class, () -> keys.unwrap(holder, PasswordKey.utf8Nfc(password)));
  }

  /** Two people, whose passwords both unlock both books, and the first of them signed in. */
  private String twoPeopleWhoUnlock(Map<Path, byte[]> keys) throws Exception {
    keys.put(fileA(), encryptedBook(fileA(), NAME_A));
    keys.put(inBooks(ID_B), encryptedBook(inBooks(ID_B), NAME_B));
    writeList(Map.of(), entryA(), inFolder(ID_B, NAME_B));
    accountThatUnlocks(keys);
    serveWithSignIn();
    ok(
        postAs(
            session("/api/sign-in", credentials(null)),
            "/api/users",
            JSON.createObjectNode()
                .put("name", OTHER_USER)
                .put("password", OTHER_PASSWORD)
                .put("ownPassword", USER_PASSWORD)));
    stop();
    addWraps(keys, holderOf(OTHER_USER), OTHER_PASSWORD);
    serveWithSignIn();
    return session("/api/sign-in", credentials(null));
  }

  @Test
  void aChangeToAnAccountReachesItsWrapInEveryOpenBook() throws Exception {
    Map<Path, byte[]> keys = new LinkedHashMap<>();
    String cookie = twoPeopleWhoUnlock(keys);
    String user = holderOf(USER);
    String other = holderOf(OTHER_USER);

    ok(removeOther(cookie));
    ok(changePassword(cookie));

    for (var book : keys.entrySet()) {
      assertFalse(KeyFile.read(book.getKey(), log).holders().contains(other));
      assertUnwraps(book.getKey(), user, NEW_PASSWORD, book.getValue());
      assertDoesNotUnwrap(book.getKey(), user, USER_PASSWORD);
    }
  }

  @Test
  void aChangeToAnAccountThatFailsInOneBookIsUndoneInTheOther() throws Exception {
    Map<Path, byte[]> keys = new LinkedHashMap<>();
    String cookie = twoPeopleWhoUnlock(keys);
    String user = holderOf(USER);
    String other = holderOf(OTHER_USER);

    // Each in turn, as one of them is the first to be changed.
    for (Path blocked : keys.keySet()) {
      Path at = Files.createDirectory(KeyFile.tempPathFor(blocked));
      Path in = Files.createFile(at.resolve("x"));
      assertError(changePassword(cookie), 500, "INTERNAL_ERROR");
      assertError(removeOther(cookie), 500, "INTERNAL_ERROR");
      Files.delete(in);
      Files.delete(at);
    }

    for (var book : keys.entrySet()) {
      assertUnwraps(book.getKey(), user, USER_PASSWORD, book.getValue());
      assertDoesNotUnwrap(book.getKey(), user, NEW_PASSWORD);
      assertUnwraps(book.getKey(), other, OTHER_PASSWORD, book.getValue());
    }
    session("/api/sign-in", credentials(null));
    ok(
        postAs(
            cookie,
            "/api/sign-in",
            JSON.createObjectNode().put("name", OTHER_USER).put("password", OTHER_PASSWORD)));
  }

  @Test
  void aSignInUnlocksOnlyTheLockedBookThatPersonUsedLast() throws Exception {
    Map<Path, byte[]> keys = new LinkedHashMap<>();
    keys.put(fileA(), encryptedBook(fileA(), NAME_A));
    keys.put(inBooks(ID_B), encryptedBook(inBooks(ID_B), NAME_B));
    writeList(Map.of(), entryA(), inFolder(ID_B, NAME_B));
    accountThatUnlocks(keys);
    writeList(Map.of(UserAccounts.subjectOf(USER), ID_B), entryA(), inFolder(ID_B, NAME_B));
    serveWithSignIn();

    String cookie = session("/api/sign-in", credentials(null));

    assertEquals("UNLOCKED", stateAs(cookie, ID_B));
    assertEquals("LOCKED", stateAs(cookie, ID_A));
  }

  @Test
  void aSignInTriesNoOtherBookWhenTheOneUsedLastDoesNotTakeThePassword() throws Exception {
    byte[] keyA = encryptedBook(fileA(), NAME_A);
    encryptedBook(inBooks(ID_B), NAME_B);
    writeList(Map.of(), entryA(), inFolder(ID_B, NAME_B));
    accountThatUnlocks(Map.of(fileA(), keyA));
    writeList(Map.of(UserAccounts.subjectOf(USER), ID_B), entryA(), inFolder(ID_B, NAME_B));
    serveWithSignIn();

    String cookie = session("/api/sign-in", credentials(null));

    assertEquals("LOCKED", stateAs(cookie, ID_A));
    assertEquals("LOCKED", stateAs(cookie, ID_B));
  }
}
