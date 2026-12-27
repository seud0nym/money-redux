package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Each book on a server lists who may open it (issue #613). Synthetic books, canary names: no name,
 * id, password, code or path may reach a log.
 */
class BookPeopleApiTest {

  private static final String NAME_A = "CANARY_BOOK_ALPHA_613";
  private static final String NAME_B = "CANARY_BOOK_BRAVO_613";
  private static final String DATA_DIR = "CANARY_DATA_DIR_613";
  private static final String BOOK_PASSWORD = "CANARY_BOOK_PW_613";
  private static final String ALICE = "CanaryAlice_613";
  private static final String BOB = "CanaryBob_613";
  private static final String CAROL = "CanaryCarol_613";
  private static final String ALICE_PW = "CANARY_PW_ALICE_613";
  private static final String BOB_PW = "CANARY_PW_BOB_613";
  private static final String WRONG_PW = "CANARY_PW_WRONG_613";
  private static final String ID_A = "01900000-0000-7000-8000-00000000000a";
  private static final String ID_B = "01900000-0000-7000-8000-00000000000b";
  private static final String UNKNOWN_ID = "01900000-0000-7000-8000-0000000000ff";
  private static final String HEADER = "X-MoneyRedux-Book";
  private static final String CODE_FILE = "books-code.txt";
  private static final String LAN = "192.168.1.20";
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The routes that are for no book. Every other one in the description must check the list. */
  private static final Set<String> NO_BOOK_ROUTES =
      Set.of(
          "GET /api/health",
          "GET /api/about",
          "GET /api/books",
          "POST /api/books",
          "POST /api/books/code",
          "GET /api/sign-in",
          "POST /api/sign-in",
          "POST /api/sign-in/first",
          "POST /api/sign-in/oidc",
          "GET /api/sign-in/oidc/callback",
          "POST /api/sign-out",
          "GET /api/users",
          "POST /api/users",
          "POST /api/users/remove",
          "POST /api/users/password");

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();

  /** Whatever does not go through the log: a library's own, or an uncaught exception's trace. */
  private final ByteArrayOutputStream console = new ByteArrayOutputStream();

  private PrintStream stdout;
  private PrintStream stderr;
  private final List<WebSocket> sockets = new ArrayList<>();

  /** Ids and codes made during a test, which must be in no log line. */
  private final List<String> unlogged = new ArrayList<>(List.of(ID_A, ID_B, UNKNOWN_ID));

  private NetworkAccess access = NetworkAccess.DEFAULT;
  private Path data;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  private record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }
  }

  private static final class Socket {
    final CompletableFuture<Integer> closed = new CompletableFuture<>();
    final AtomicInteger messages = new AtomicInteger();
  }

  @BeforeEach
  void folders() throws Exception {
    stdout = System.out;
    stderr = System.err;
    PrintStream captured = new PrintStream(console, true, UTF_8);
    System.setOut(captured);
    System.setErr(captured);
    data = Files.createDirectory(tmp.resolve(DATA_DIR));
  }

  @AfterEach
  void stopAndCheckTheLog() throws Exception {
    try {
      stop();
    } finally {
      System.setOut(stdout);
      System.setErr(stderr);
    }
    String logged = (logBuffer.toString(UTF_8) + console.toString(UTF_8)).toLowerCase(Locale.ROOT);
    assertFalse(logged.contains("canary"), "a name, password or path in the log");
    assertFalse(logged.contains(tmp.getFileName().toString().toLowerCase(Locale.ROOT)));
    for (String secret : unlogged) {
      assertFalse(logged.contains(secret.toLowerCase(Locale.ROOT)), "an id or code in the log");
    }
  }

  // ---- the server -------------------------------------------------------------------------------

  private void stop() throws Exception {
    sockets.forEach(WebSocket::abort);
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
        Mode.SERVER,
        "127.0.0.1",
        0,
        data,
        true,
        tmp.resolve("logs"),
        fileA(),
        Duration.ofSeconds(15),
        access,
        true,
        false,
        false,
        null);
  }

  private Books startBooks() {
    return Books.start(
        config(), log, Locale.forLanguageTag("en-AU"), () -> new UnlockThrottle(() -> 0L));
  }

  /** Starts the books and the server over them, with real sign-ins; every session is new. */
  private void serve() throws Exception {
    stop();
    Config c = config();
    SignIn signIn =
        SignIn.open(
            data,
            log,
            new UnlockThrottle(() -> 0L),
            Clock.systemUTC(),
            new PasswordKey.Params(64, 1, 1));
    books = startBooks();
    tracker = WindowTracker.counting();
    app =
        ServerApp.create(
            c, log, tracker, null, signIn, books, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  // ---- books and the list -----------------------------------------------------------------------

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
    KeyFile.create(key, PasswordKey.utf8Nfc(BOOK_PASSWORD)).writeFirst(file, log);
    return key;
  }

  private static ObjectNode entryA() {
    return JSON.createObjectNode().put("id", ID_A).put("name", NAME_A).put("place", "book.sqlite");
  }

  private static ObjectNode entryB() {
    return JSON.createObjectNode()
        .put("id", ID_B)
        .put("name", NAME_B)
        .put("place", "books/" + ID_B + "/book.sqlite");
  }

  private static ObjectNode listOf(ObjectNode... entries) {
    ObjectNode root = JSON.createObjectNode().put("format", 1);
    var list = root.putArray("books");
    for (ObjectNode e : entries) {
      list.add(e);
    }
    root.putObject("lastUsed");
    return root;
  }

  private void write(ObjectNode root) throws Exception {
    Files.createDirectories(data.resolve("books"));
    Files.write(data.resolve("books.json"), JSON.writeValueAsBytes(root));
  }

  /** Two plain books in a list from before books had people: A at {@code book-file}, and B. */
  private void twoBooks() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(inBooks(ID_B), NAME_B);
    write(listOf(entryA(), entryB()));
  }

  private JsonNode listFile() throws Exception {
    return JSON.readTree(Files.readAllBytes(data.resolve("books.json")));
  }

  private List<String> peopleInFile(String id) throws Exception {
    for (JsonNode b : listFile().required("books")) {
      if (b.required("id").asText().equals(id)) {
        List<String> out = new ArrayList<>();
        b.required("people").forEach(p -> out.add(p.asText()));
        return out;
      }
    }
    return fail("no such book in the list");
  }

  /** The holder of an account's wraps, which is also how the list names a person. */
  private String holderOf(String name) throws Exception {
    for (JsonNode a :
        JSON.readTree(Files.readAllBytes(data.resolve(SignIn.ACCOUNTS_FILE)))
            .required("accounts")) {
      if (a.required("name").asText().equals(name)) {
        String holder = a.required("holder").asText();
        unlogged.add(holder);
        return holder;
      }
    }
    return fail("no such account");
  }

  private String booksCode() throws Exception {
    Path file = data.resolve(CODE_FILE);
    assertTrue(Files.isRegularFile(file), "no code for the books was written");
    String code = Files.readString(file).strip();
    unlogged.add(code);
    unlogged.add(code.replace("-", ""));
    return code;
  }

  // ---- http -------------------------------------------------------------------------------------

  private static String json(String... namesAndValues) {
    ObjectNode o = JSON.createObjectNode();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      o.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return o.toString();
  }

  private Resp send(
      String cookie, String method, String path, String book, String body, Map<String, String> more)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    if (book != null) {
      b.header(HEADER, book);
    }
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    more.forEach(b::header);
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String cookie, String path, String book) throws Exception {
    return send(cookie, "GET", path, book, null, Map.of());
  }

  private Resp post(String cookie, String path, String book, String body) throws Exception {
    return send(cookie, "POST", path, book, body, Map.of());
  }

  private static JsonNode ok(Resp r) {
    assertEquals(200, r.status(), r.body());
    try {
      return r.json();
    } catch (Exception e) {
      throw new AssertionError("not JSON", e);
    }
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().required("code").asText());
    assertFalse(r.body().contains("CANARY"), "a canary in an error");
    assertFalse(r.body().contains(tmp.getFileName().toString()), "a path in an error");
  }

  // ---- accounts ---------------------------------------------------------------------------------

  private String session(Resp r) {
    assertEquals(200, r.status(), r.body());
    return r.headers().allValues("Set-Cookie").stream()
        .filter(c -> c.startsWith("mr_session_"))
        .findFirst()
        .orElseThrow()
        .split(";", 2)[0];
  }

  private String firstAccount(String name, String password) throws Exception {
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    return session(
        post(
            null,
            "/api/sign-in/first",
            null,
            json("code", code, "name", name, "password", password)));
  }

  private String signIn(String name, String password) throws Exception {
    return session(post(null, "/api/sign-in", null, json("name", name, "password", password)));
  }

  private String addAccount(String alice, String name, String password) throws Exception {
    ok(
        post(
            alice,
            "/api/users",
            null,
            json("name", name, "password", password, "ownPassword", ALICE_PW)));
    return signIn(name, password);
  }

  private Resp removeAccount(String alice, String name) throws Exception {
    for (JsonNode u : ok(get(alice, "/api/users", null)).required("users")) {
      if (u.required("name").asText().equals(name)) {
        return post(
            alice,
            "/api/users/remove",
            null,
            json("id", u.required("id").asText(), "ownPassword", ALICE_PW));
      }
    }
    return fail("no such account");
  }

  /** Two books, with Alice (the first account) on both and Bob on neither: {alice, bob}. */
  private String[] aliceAndBob() throws Exception {
    twoBooks();
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    return new String[] {alice, addAccount(alice, BOB, BOB_PW)};
  }

  // ---- a book's people --------------------------------------------------------------------------

  private static String peoplePath(String id) {
    return "/api/books/" + id + "/people";
  }

  private JsonNode people(String cookie, String id) throws Exception {
    return ok(get(cookie, peoplePath(id), null));
  }

  private static List<String> names(JsonNode answer, String list) {
    List<String> out = new ArrayList<>();
    answer.required(list).forEach(p -> out.add(p.required("name").asText()));
    return out;
  }

  private String personId(String cookie, String book, String name) throws Exception {
    JsonNode answer = people(cookie, book);
    for (String list : List.of("people", "others")) {
      for (JsonNode p : answer.required(list)) {
        if (p.required("name").asText().equals(name)) {
          return p.required("id").asText();
        }
      }
    }
    return fail("nobody of that name");
  }

  private Resp add(String cookie, String book, String person, String password) throws Exception {
    return post(cookie, peoplePath(book), null, json("id", person, "ownPassword", password));
  }

  private Resp remove(String cookie, String book, String person, String password) throws Exception {
    return post(
        cookie, peoplePath(book) + "/remove", null, json("id", person, "ownPassword", password));
  }

  private void share(String alice, String book, String name) throws Exception {
    ok(add(alice, book, personId(alice, book, name), ALICE_PW));
  }

  private void unshare(String alice, String book, String name) throws Exception {
    ok(remove(alice, book, personId(alice, book, name), ALICE_PW));
  }

  private List<String> listedIds(String cookie) throws Exception {
    List<String> out = new ArrayList<>();
    ok(get(cookie, "/api/books", null))
        .required("books")
        .forEach(b -> out.add(b.required("id").asText()));
    return out;
  }

  private boolean codeNeeded(String cookie) throws Exception {
    return ok(get(cookie, "/api/books", null)).required("codeNeeded").asBoolean();
  }

  private Resp typeCode(String cookie, String code) throws Exception {
    return post(cookie, "/api/books/code", null, json("code", code));
  }

  // ---- sockets ----------------------------------------------------------------------------------

  private URI socketUri(String book) {
    String query = book == null ? "" : "?book=" + book;
    return URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH + query);
  }

  private Socket connect(String cookie, String book) throws Exception {
    Socket s = new Socket();
    sockets.add(
        http.newWebSocketBuilder()
            .header("Cookie", cookie)
            .buildAsync(
                socketUri(book),
                new WebSocket.Listener() {
                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence text, boolean last) {
                    s.messages.incrementAndGet();
                    w.request(1);
                    return null;
                  }

                  @Override
                  public CompletionStage<?> onClose(WebSocket w, int status, String reason) {
                    s.closed.complete(status);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS));
    return s;
  }

  private void assertUpgradeNotFound(String cookie, String book, int status) {
    ExecutionException e =
        assertThrows(ExecutionException.class, () -> connect(cookie, book).messages.get());
    assertEquals(
        status,
        assertInstanceOf(WebSocketHandshakeException.class, e.getCause())
            .getResponse()
            .statusCode());
  }

  private static void assertStillOpen(Socket s) throws Exception {
    int wanted = s.messages.get() + 1;
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (s.messages.get() < wanted) {
      assertTrue(System.nanoTime() < deadline, "the socket is sent nothing more");
      Thread.sleep(20);
    }
    assertFalse(s.closed.isDone(), "the socket was closed");
  }

  // ---- who is on a list -------------------------------------------------------------------------

  @Test
  void theFirstAccountIsOnEveryBookAndANewAccountIsOnNone() throws Exception {
    String[] c = aliceAndBob();

    for (String id : List.of(ID_A, ID_B)) {
      JsonNode answer = people(c[0], id);
      assertEquals(List.of(ALICE), names(answer, "people"));
      assertEquals(List.of(BOB), names(answer, "others"));
      JsonNode self = answer.required("people").get(0);
      assertTrue(self.required("self").asBoolean());
      assertFalse(self.required("oidc").asBoolean());
      assertFalse(answer.required("others").get(0).required("self").asBoolean());
      assertEquals(List.of(holderOf(ALICE)), peopleInFile(id));
    }
    assertTrue(listFile().has("oidcPeople"));
    assertEquals(List.of(ID_A, ID_B), listedIds(c[0]));
    assertFalse(codeNeeded(c[0]));
    assertEquals(List.of(), listedIds(c[1]));
    assertTrue(ok(get(c[1], "/api/books", null)).required("current").isNull());
  }

  @Test
  void aPersonsIdIsNeitherTheirNameNorTheirHolder() throws Exception {
    String[] c = aliceAndBob();

    String alice = personId(c[0], ID_A, ALICE);
    String bob = personId(c[0], ID_A, BOB);
    unlogged.add(alice);
    unlogged.add(bob);

    assertNotEquals(alice, bob);
    for (String name : List.of(ALICE, BOB)) {
      for (String id : List.of(alice, bob)) {
        assertFalse(id.toLowerCase(Locale.ROOT).contains(name.toLowerCase(Locale.ROOT)));
        assertFalse(id.contains(holderOf(name)));
      }
    }
    String answer = get(c[0], peoplePath(ID_A), null).body();
    for (String name : List.of(ALICE, BOB)) {
      assertFalse(answer.contains(holderOf(name)));
    }
  }

  @Test
  void aRemovalThatCannotBeSavedChangesNothing() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_A, BOB);
    Socket bobs = connect(c[1], ID_A);
    String body = json("id", personId(c[0], ID_A, BOB), "ownPassword", ALICE_PW);
    // A folder with something in it, where the new list is written before it takes its place.
    Path inTheWay = data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY");
    Files.createDirectories(inTheWay);

    assertError(post(c[0], peoplePath(ID_A) + "/remove", null, body), 500, "INTERNAL_ERROR");

    assertStillOpen(bobs);
    ok(get(c[1], "/api/accounts", ID_A));
    assertTrue(peopleInFile(ID_A).contains(holderOf(BOB)));
    Files.delete(inTheWay);
    ok(post(c[0], peoplePath(ID_A) + "/remove", null, body));
    assertFalse(peopleInFile(ID_A).contains(holderOf(BOB)));
  }

  @Test
  void someoneOnNoListMustNameABookEvenWhenThereIsOnlyOne() throws Exception {
    plainBook(fileA(), NAME_A);
    write(listOf(entryA()));
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    String bob = addAccount(alice, BOB, BOB_PW);

    assertError(get(bob, "/api/accounts", null), 400, "BOOK_NOT_NAMED");
    assertError(get(bob, "/api/book/state", null), 400, "BOOK_NOT_NAMED");
    assertUpgradeNotFound(bob, null, 400);
    assertEquals(List.of(), listedIds(bob));
    ok(get(alice, "/api/accounts", null));
  }

  @Test
  void aRequestThatNamesNoBookIsForTheOnlyBookTheCallerMayOpen() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_B, BOB);

    assertEquals(ID_B, ok(get(c[1], "/api/book/state", null)).required("id").asText());
    ok(get(c[1], "/api/accounts", null));
    assertError(get(c[0], "/api/accounts", null), 400, "BOOK_NOT_NAMED");
  }

  @Test
  void aBookTheCallerMayNotOpenIsAnsweredAsOneThatDoesNotExist() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_B, BOB);

    for (String id : List.of(ID_A, UNKNOWN_ID)) {
      assertError(get(c[1], "/api/accounts", id), 404, "NOT_FOUND");
      assertError(get(c[1], "/api/book/state", id), 404, "NOT_FOUND");
      assertUpgradeNotFound(c[1], id, 404);
      assertTrue(ok(get(c[1], "/api/about", id)).required("schemaVersion").isNull(), "about");
    }
    assertEquals(List.of(ID_B), listedIds(c[1]));
    ok(get(c[1], "/api/accounts", ID_B));
    assertFalse(ok(get(c[1], "/api/about", ID_B)).required("schemaVersion").isNull());
  }

  @Test
  void everyBookRouteAnswersSomeoneNotOnTheListAsForAnUnknownBook() throws Exception {
    String[] c = aliceAndBob();
    String body = json("id", personId(c[0], ID_A, ALICE), "ownPassword", BOB_PW);
    JsonNode paths = ok(get(c[0], "/api/openapi.json", null)).required("paths");
    assertTrue(paths.has("/api/books/{id}/people"), "the people routes are described");
    assertTrue(paths.has("/api/books/{id}/people/remove"), "the remove route is described");

    int tried = 0;
    for (var path : paths.properties()) {
      for (var operation : path.getValue().properties()) {
        String method = operation.getKey().toUpperCase(Locale.ROOT);
        String route = method + " " + path.getKey();
        if (NO_BOOK_ROUTES.contains(route)) {
          continue;
        }
        String sent = path.getKey().contains("/people") ? body : "{}";
        Resp listed = callFor(c[1], method, path.getKey(), ID_A, sent);
        Resp unknown = callFor(c[1], method, path.getKey(), UNKNOWN_ID, sent);
        assertEquals(unknown.status(), listed.status(), route);
        assertEquals(unknown.body(), listed.body(), route);
        if (listed.status() == 404) {
          assertEquals("NOT_FOUND", listed.json().required("code").asText(), route);
        } else {
          assertTrue(Set.of(400, 415).contains(listed.status()), route + " " + listed.status());
        }
        tried++;
      }
    }
    assertTrue(tried > 50, "the description lists the book routes");
  }

  private Resp callFor(String cookie, String method, String path, String book, String body)
      throws Exception {
    String target =
        path.replace("{id}", book)
            .replace("{uid}", "01900000-0000-7000-8000-0000000000cc")
            .replace("{occurrenceOn}", "2026-12-31");
    return send(cookie, method, target, book, method.equals("GET") ? null : body, Map.of());
  }

  // ---- adding and removing ----------------------------------------------------------------------

  @Test
  void addingAndRemovingSomeoneChangesWhoMayOpenTheBookAndRepeatingChangesNothing()
      throws Exception {
    String[] c = aliceAndBob();
    String bob = personId(c[0], ID_A, BOB);

    for (int i = 0; i < 2; i++) {
      JsonNode added = ok(add(c[0], ID_A, bob, ALICE_PW));
      assertEquals(Set.of(ALICE, BOB), Set.copyOf(names(added, "people")));
      assertEquals(List.of(), names(added, "others"));
      assertEquals(Set.of(holderOf(ALICE), holderOf(BOB)), Set.copyOf(peopleInFile(ID_A)));
    }
    ok(get(c[1], "/api/accounts", ID_A));
    for (int i = 0; i < 2; i++) {
      JsonNode removed = ok(remove(c[0], ID_A, bob, ALICE_PW));
      assertEquals(List.of(ALICE), names(removed, "people"));
      assertEquals(List.of(BOB), names(removed, "others"));
      assertEquals(List.of(holderOf(ALICE)), peopleInFile(ID_A));
    }
    assertError(get(c[1], "/api/accounts", ID_A), 404, "NOT_FOUND");
  }

  @Test
  void changingABooksPeopleNeedsTheCallersOwnPassword() throws Exception {
    String[] c = aliceAndBob();
    String alice = personId(c[0], ID_A, ALICE);
    String bob = personId(c[0], ID_A, BOB);

    assertError(add(c[0], ID_A, bob, WRONG_PW), 401, "SIGN_IN_FAILED");
    assertError(remove(c[0], ID_A, alice, WRONG_PW), 401, "SIGN_IN_FAILED");
    assertError(post(c[0], peoplePath(ID_A), null, json("id", bob)), 400, "INVALID_REQUEST");
    assertError(
        post(c[0], peoplePath(ID_A) + "/remove", null, json("id", alice)), 400, "INVALID_REQUEST");

    assertEquals(List.of(ALICE), names(people(c[0], ID_A), "people"));
  }

  @Test
  void aPasswordFromAnotherMachineNeedsTls() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    plainBook(fileA(), NAME_A);
    write(listOf(entryA()));
    serve();
    Map<String, String> https = Map.of("X-Forwarded-For", LAN, "X-Forwarded-Proto", "https");
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    String alice =
        session(
            send(
                null,
                "POST",
                "/api/sign-in/first",
                null,
                json("code", code, "name", ALICE, "password", ALICE_PW),
                https));
    String self =
        ok(send(alice, "GET", peoplePath(ID_A), null, null, https))
            .required("people")
            .get(0)
            .required("id")
            .asText();

    for (String path : List.of(peoplePath(ID_A), peoplePath(ID_A) + "/remove")) {
      assertError(
          send(
              alice,
              "POST",
              path,
              null,
              json("id", self, "ownPassword", ALICE_PW),
              Map.of("X-Forwarded-For", LAN)),
          403,
          "SECRET_NEEDS_TLS");
    }
  }

  @Test
  void someoneNotOnABookCanNeitherSeeNorChangeItsPeople() throws Exception {
    String[] c = aliceAndBob();
    String alice = personId(c[0], ID_A, ALICE);
    String bob = personId(c[0], ID_A, BOB);

    for (String id : List.of(ID_A, UNKNOWN_ID)) {
      assertError(get(c[1], peoplePath(id), null), 404, "NOT_FOUND");
      assertError(add(c[1], id, bob, BOB_PW), 404, "NOT_FOUND");
      assertError(remove(c[1], id, alice, BOB_PW), 404, "NOT_FOUND");
    }

    assertEquals(List.of(ALICE), names(people(c[0], ID_A), "people"));
  }

  @Test
  void addingSomeoneWhoseAccountIsGoneSaysSo() throws Exception {
    String[] c = aliceAndBob();
    String bob = personId(c[0], ID_A, BOB);
    ok(removeAccount(c[0], BOB));

    assertError(add(c[0], ID_A, bob, ALICE_PW), 409, "USER_GONE");
    assertError(add(c[0], ID_A, "CANARY_NOBODY", ALICE_PW), 409, "USER_GONE");
  }

  @Test
  void youMayRemoveYourselfButTheLastPersonCannotBeRemoved() throws Exception {
    String[] c = aliceAndBob();
    String alice = personId(c[0], ID_A, ALICE);
    assertError(remove(c[0], ID_A, alice, ALICE_PW), 409, "BOOK_LAST_PERSON");
    share(c[0], ID_A, BOB);

    ok(remove(c[0], ID_A, alice, ALICE_PW));

    assertError(get(c[0], peoplePath(ID_A), null), 404, "NOT_FOUND");
    assertEquals(List.of(ID_B), listedIds(c[0]));
    assertEquals(List.of(holderOf(BOB)), peopleInFile(ID_A));
  }

  @Test
  void theCurrentBookIsNeverOneTheCallerMayNoLongerOpen() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_B, BOB);
    ok(get(c[1], "/api/accounts", ID_B));
    assertEquals(ID_B, ok(get(c[1], "/api/books", null)).required("current").asText());

    unshare(c[0], ID_B, BOB);

    assertTrue(ok(get(c[1], "/api/books", null)).required("current").isNull());
    assertEquals(List.of(), listedIds(c[1]));
  }

  @Test
  void removingSomeoneClosesTheirSocketsOnThatBookAndNoOthers() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_A, BOB);
    share(c[0], ID_B, BOB);
    Socket bobOnA = connect(c[1], ID_A);
    Socket bobOnB = connect(c[1], ID_B);
    Socket aliceOnA = connect(c[0], ID_A);

    unshare(c[0], ID_A, BOB);

    assertEquals(4404, bobOnA.closed.get(8, TimeUnit.SECONDS));
    assertStillOpen(bobOnB);
    assertStillOpen(aliceOnA);
  }

  @Test
  void removingSomeoneRemovesTheirWrapFromThatBooksKeyFileOnly() throws Exception {
    byte[] keyA = encryptedBook(fileA(), NAME_A);
    byte[] keyB = encryptedBook(inBooks(ID_B), NAME_B);
    write(listOf(entryA(), entryB()));
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    addAccount(alice, BOB, BOB_PW);
    share(alice, ID_A, BOB);
    share(alice, ID_B, BOB);
    stop();
    addWrap(fileA(), keyA, ALICE, ALICE_PW);
    addWrap(fileA(), keyA, BOB, BOB_PW);
    addWrap(inBooks(ID_B), keyB, BOB, BOB_PW);
    serve();

    unshare(signIn(ALICE, ALICE_PW), ID_A, BOB);

    assertFalse(KeyFile.read(fileA(), log).holders().contains(holderOf(BOB)));
    assertTrue(KeyFile.read(fileA(), log).holders().contains(holderOf(ALICE)));
    assertTrue(KeyFile.read(inBooks(ID_B), log).holders().contains(holderOf(BOB)));
  }

  private void addWrap(Path file, byte[] key, String name, String password) throws Exception {
    KeyFile keys =
        KeyFile.read(file, log)
            .withPasswordWrap(holderOf(name), PasswordKey.utf8Nfc(password), key);
    Files.delete(KeyFile.pathFor(file));
    keys.writeFirst(file, log);
  }

  @Test
  void nobodyCanBeRemovedFromABookTheServerCouldNotOpen() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_B, BOB);
    stop();

    try (BookLock _ = BookLock.acquire(inBooks(ID_B), log)) {
      serve();
      String alice = signIn(ALICE, ALICE_PW);
      assertError(remove(alice, ID_B, personId(alice, ID_B, BOB), ALICE_PW), 423, "BOOK_CLOSED");
      assertEquals(Set.of(holderOf(ALICE), holderOf(BOB)), Set.copyOf(peopleInFile(ID_B)));
      stop();
    }
  }

  // ---- accounts and the lists -------------------------------------------------------------------

  @Test
  void removingAnAccountTakesItOffEveryListAndOneMadeAgainIsOnNone() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_A, BOB);
    share(c[0], ID_B, BOB);

    ok(removeAccount(c[0], BOB));

    for (String id : List.of(ID_A, ID_B)) {
      assertEquals(List.of(holderOf(ALICE)), peopleInFile(id));
    }
    assertEquals(List.of(), listedIds(addAccount(c[0], BOB, BOB_PW)));
  }

  @Test
  void anAccountThatIsTheLastOnSomeBookCannotBeRemoved() throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_A, BOB);
    share(c[0], ID_B, BOB);
    unshare(c[0], ID_B, ALICE);

    assertError(removeAccount(c[0], BOB), 409, "USER_LAST_ON_BOOK");

    assertEquals(Set.of(holderOf(ALICE), holderOf(BOB)), Set.copyOf(peopleInFile(ID_A)));
    assertEquals(List.of(holderOf(BOB)), peopleInFile(ID_B));
    signIn(BOB, BOB_PW);
    ok(get(c[1], "/api/accounts", ID_B));
  }

  @Test
  void theFirstAccountAfterTheAccountsWereDeletedIsOnEveryBookAndTheGoneAreDropped()
      throws Exception {
    String[] c = aliceAndBob();
    share(c[0], ID_B, BOB);
    unshare(c[0], ID_B, ALICE);
    stop();
    Files.delete(data.resolve(SignIn.ACCOUNTS_FILE));
    serve();

    String carol = firstAccount(CAROL, ALICE_PW);

    for (String id : List.of(ID_A, ID_B)) {
      assertEquals(List.of(holderOf(CAROL)), peopleInFile(id));
    }
    ok(
        post(
            carol,
            "/api/users",
            null,
            json("name", BOB, "password", BOB_PW, "ownPassword", ALICE_PW)));
    assertEquals(List.of(), listedIds(signIn(BOB, BOB_PW)));
  }

  @Test
  void theUpgradePutsEveryAccountOnEveryBook() throws Exception {
    aliceAndBob();
    stop();
    write(listOf(entryA(), entryB()));

    serve();

    for (String name : List.of(ALICE, BOB)) {
      String cookie = signIn(name, name.equals(ALICE) ? ALICE_PW : BOB_PW);
      assertEquals(List.of(ID_A, ID_B), listedIds(cookie));
    }
    for (String id : List.of(ID_A, ID_B)) {
      assertEquals(Set.of(holderOf(ALICE), holderOf(BOB)), Set.copyOf(peopleInFile(id)));
    }
    assertTrue(listFile().has("oidcPeople"));
  }

  // ---- a lost list and its code -----------------------------------------------------------------

  /** Alice and Bob have accounts, and books.json was then lost. */
  private void loseTheList() throws Exception {
    aliceAndBob();
    stop();
    Files.delete(data.resolve("books.json"));
    serve();
  }

  @Test
  void aListMadeAgainHasNobodyOnItAndTheStartWritesACode() throws Exception {
    loseTheList();

    assertTrue(booksCode().matches("[0-9A-HJKMNP-TV-Z]{5}(-[0-9A-HJKMNP-TV-Z]{5}){3}"));
    assertTrue(OwnerOnly.isPrivateFile(data.resolve(CODE_FILE)), "owner-only");
    for (JsonNode b : listFile().required("books")) {
      assertTrue(b.required("people").isEmpty());
      unlogged.add(b.required("id").asText());
    }
    String alice = signIn(ALICE, ALICE_PW);
    assertEquals(List.of(), listedIds(alice));
    assertTrue(codeNeeded(alice));
    assertError(get(alice, "/api/accounts", ID_B), 404, "NOT_FOUND");
    assertTrue(logBuffer.toString(UTF_8).contains("event=books.nobody"));
  }

  @Test
  void theCodeTypedWithoutHyphensInLowerCasePutsTheCallerOnEveryBookAndWorksOnce()
      throws Exception {
    loseTheList();
    String code = booksCode().replace("-", "").toLowerCase(Locale.ROOT);
    String alice = signIn(ALICE, ALICE_PW);

    JsonNode answer = ok(typeCode(alice, code));

    assertEquals(2, answer.required("books").size());
    assertFalse(answer.required("codeNeeded").asBoolean());
    for (JsonNode b : listFile().required("books")) {
      assertEquals(holderOf(ALICE), b.required("people").get(0).asText());
      assertEquals(1, b.required("people").size());
    }
    assertFalse(Files.exists(data.resolve(CODE_FILE)));
    String bob = signIn(BOB, BOB_PW);
    assertError(typeCode(bob, code), 409, "BOOKS_CODE_NOT_NEEDED");
    assertEquals(List.of(), listedIds(bob));
  }

  @Test
  void theCodeAddsNobodyToABookThatAlreadyHasSomeone() throws Exception {
    plainBook(inBooks(ID_B), NAME_B);
    write(listOf(entryB()));
    serve();
    String first = firstAccount(ALICE, ALICE_PW);
    addAccount(first, BOB, BOB_PW);
    stop();
    // A book that book-file now names, added to a list that has people already.
    plainBook(fileA(), NAME_A);
    serve();
    String bob = signIn(BOB, BOB_PW);
    assertTrue(codeNeeded(bob));

    ok(typeCode(bob, booksCode()));

    listedIds(bob).forEach(unlogged::add);

    assertEquals(1, listedIds(bob).size());
    assertFalse(listedIds(bob).contains(ID_B));
    assertEquals(List.of(holderOf(ALICE)), peopleInFile(ID_B));
  }

  @Test
  void wrongCodesAreRefusedAndThenThrottled() throws Exception {
    loseTheList();
    booksCode();
    String alice = signIn(ALICE, ALICE_PW);

    Resp r = typeCode(alice, "CANARY_WRONG_CODE");
    assertError(r, 403, "BOOKS_CODE_WRONG");
    for (int i = 0; i < 3 * UnlockThrottle.FREE_FAILURES && r.status() == 403; i++) {
      r = typeCode(alice, "CANARY_WRONG_CODE");
    }

    assertError(r, 429, "UNLOCK_THROTTLED");
    assertEquals(List.of(), listedIds(alice));
  }

  @Test
  void aCodeLeftWhenEveryBookHasSomeoneIsDeletedAtTheStart() throws Exception {
    aliceAndBob();
    stop();
    Files.writeString(data.resolve(CODE_FILE), "CANARY-STALE-CODE\n");

    serve();

    assertFalse(Files.exists(data.resolve(CODE_FILE)));
    String alice = signIn(ALICE, ALICE_PW);
    assertFalse(codeNeeded(alice));
    assertError(typeCode(alice, "CANARY-STALE-CODE"), 409, "BOOKS_CODE_NOT_NEEDED");
  }

  @Test
  void noCodeIsWrittenWhileNobodyCanSignInAndTheFirstAccountIsOnEveryBook() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(inBooks(ID_B), NAME_B);

    serve();

    assertFalse(Files.exists(data.resolve(CODE_FILE)));
    firstAccount(ALICE, ALICE_PW);
    assertEquals(2, listFile().required("books").size());
    for (JsonNode b : listFile().required("books")) {
      unlogged.add(b.required("id").asText());
      assertEquals(holderOf(ALICE), b.required("people").get(0).asText());
    }
  }

  // ---- a new book -------------------------------------------------------------------------------

  @Test
  void aBookStillToBeMadeHasNoPeople() throws Exception {
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    String id = listedIds(alice).get(0);
    unlogged.add(id);
    String body = json("id", "CANARY_ANYONE", "ownPassword", ALICE_PW);

    assertError(post(alice, peoplePath(id), null, body), 409, "NO_BOOK");
    assertError(post(alice, peoplePath(id) + "/remove", null, body), 409, "NO_BOOK");
  }

  @Test
  void onlyTheMakerIsOnANewBookAndOtherPeoplesSocketsOnItAreClosed() throws Exception {
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    String bob = addAccount(alice, BOB, BOB_PW);
    String id = listedIds(bob).get(0);
    unlogged.add(id);
    Socket bobs = connect(bob, id);
    Socket alices = connect(alice, id);

    ok(post(alice, "/api/book/setup/plain", id, "{\"confirmNotEncrypted\":true}"));

    assertEquals(4404, bobs.closed.get(8, TimeUnit.SECONDS));
    assertStillOpen(alices);
    assertEquals(List.of(holderOf(ALICE)), peopleInFile(id));
    assertEquals(List.of(), listedIds(bob));
    assertError(get(bob, "/api/accounts", id), 404, "NOT_FOUND");
  }

  @Test
  void onlyWhoeverStartedTheImportSeesTheBookItIsMaking() throws Exception {
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    String bob = addAccount(alice, BOB, BOB_PW);
    String id = listedIds(alice).get(0);
    unlogged.add(id);
    BookHolder holder = books.configured().holder();

    BookHolder.ImportedBook making = holder.runFor(holderOf(ALICE), () -> holder.beginImport(null));

    assertEquals(List.of(id), listedIds(alice));
    assertEquals(List.of(), listedIds(bob));
    assertError(get(bob, "/api/book/state", id), 404, "NOT_FOUND");
    assertUpgradeNotFound(bob, id, 404);
    making.close();
    assertEquals(List.of(id), listedIds(bob), "it made no book, so anyone may");
  }

  @Test
  void anAccountWhoseImportIsMakingTheBookCannotBeRemovedAndARemovedOneMakesNone()
      throws Exception {
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    String bob = addAccount(alice, BOB, BOB_PW);
    unlogged.add(listedIds(alice).get(0));
    String bobs = holderOf(BOB);
    BookHolder holder = books.configured().holder();
    BookHolder.ImportedBook making = holder.runFor(bobs, () -> holder.beginImport(null));

    assertError(removeAccount(alice, BOB), 409, "BOOK_BUSY");
    ok(get(bob, "/api/users", null));
    making.close();
    ok(removeAccount(alice, BOB));

    // A request of theirs that was on its way.
    ApiException refused =
        assertThrows(ApiException.class, () -> holder.runFor(bobs, holder::setupPlain));
    assertEquals(ErrorCode.NOT_FOUND, refused.code());
    ok(post(alice, "/api/book/setup/plain", null, "{\"confirmNotEncrypted\":true}"));
  }

  @Test
  void anAccountThatJustMadeTheBookIsTheLastOnIt() throws Exception {
    serve();
    String alice = firstAccount(ALICE, ALICE_PW);
    String bob = addAccount(alice, BOB, BOB_PW);
    unlogged.add(listedIds(bob).get(0));
    ok(post(bob, "/api/book/setup/plain", null, "{\"confirmNotEncrypted\":true}"));

    assertError(removeAccount(alice, BOB), 409, "USER_LAST_ON_BOOK");
  }

  // ---- the file ---------------------------------------------------------------------------------

  @Test
  void aListWhosePeopleAreNotWholeStopsTheStart() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(inBooks(ID_B), NAME_B);
    String sub = "OIDC:canary.sub.613";
    ObjectNode good = listOf(withPeople(entryA(), sub), withPeople(entryB()));
    good.putObject("oidcPeople").put(sub, "CanaryOidc_613");
    write(good);
    books = startBooks();
    stop();

    ObjectNode noNames = listOf(withPeople(entryA()), withPeople(entryB()));
    ObjectNode oneWithout = listOf(withPeople(entryA()), entryB());
    oneWithout.putObject("oidcPeople");
    ObjectNode twice = listOf(withPeople(entryA(), sub, sub), withPeople(entryB()));
    twice.putObject("oidcPeople").put(sub, "CanaryOidc_613");
    ObjectNode unnamed = listOf(withPeople(entryA(), sub), withPeople(entryB()));
    unnamed.putObject("oidcPeople");
    for (ObjectNode bad : List.of(noNames, oneWithout, twice, unnamed)) {
      write(bad);
      BookListException e =
          assertThrows(BookListException.class, () -> books = startBooks(), bad.toString());
      assertEquals(BookListException.Reason.INVALID, e.reason());
    }
  }

  private static ObjectNode withPeople(ObjectNode entry, String... people) {
    var list = entry.putArray("people");
    for (String p : people) {
      list.add(p);
    }
    return entry;
  }
}
