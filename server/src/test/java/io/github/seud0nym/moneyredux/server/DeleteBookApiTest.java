package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.imports.Extraction;
import io.github.seud0nym.moneyredux.server.imports.StagingSamples;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Deleting a book, and taking one off the list (issue #615). Synthetic books, canary names: no
 * name, id, password or path may reach a log, and a book's name is in no answer but the list's.
 */
class DeleteBookApiTest {

  private static final String BOOK = "CANARY_BOOKNAME_";
  private static final String NAME_A = BOOK + "ALPHA_615";
  private static final String NAME_B = BOOK + "BRAVO_615";
  private static final String NAME_C = BOOK + "CHARLIE_615";
  private static final String PASSWORD = "CANARY_PASSWORD_615";
  private static final String WRONG_PASSWORD = "CANARY_PASSWORD_WRONG_615";
  private static final String ALICE = "CanaryAlice_615";
  private static final String BOB = "CanaryBob_615";
  private static final String ALICE_PW = "CANARY_PW_ALICE_615";
  private static final String BOB_PW = "CANARY_PW_BOB_615";
  private static final String ID_A = "01900000-0000-7000-8000-00000000000a";
  private static final String ID_B = "01900000-0000-7000-8000-00000000000b";
  private static final String ID_C = "01900000-0000-7000-8000-00000000000c";
  private static final String ID_D = "01900000-0000-7000-8000-00000000000d";
  private static final String UNKNOWN_ID = "01900000-0000-7000-8000-0000000000ff";
  private static final String HEADER = "X-MoneyRedux-Book";
  private static final String BOUNDARY = "----CanaryBoundary615";
  private static final String STAMP = "-20261227T010203004Z";
  private static final String LATER_STAMP = "-20261231T235959999Z";
  private static final String CONTENT = "CANARY_CONTENT_615";
  private static final String NOT_A_BOOK = "CANARY_NOT_A_BOOK_615 ";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<WebSocket> sockets = new ArrayList<>();
  private final List<String> madeIds = new ArrayList<>(List.of(ID_A, ID_B, ID_C, ID_D, UNKNOWN_ID));
  private Mode mode = Mode.SERVER;

  /** Server mode with real accounts; else everyone is one signed-in person. */
  private boolean accounts;

  /** Whether {@code book-file} counts as a setting. */
  private boolean bookFileConfigured;

  private volatile CountDownLatch gate = new CountDownLatch(0);
  private Path data;
  private Path staging;
  private Guard guard;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  private record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }
  }

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectory(tmp.resolve("CANARY_DATA_DIR_615"));
    staging =
        StagingSamples.minimal(
            Files.createDirectories(tmp.resolve("staging-template")), "template.sqlite");
  }

  @AfterEach
  void stopAndCheckTheLog() throws Exception {
    gate.countDown();
    stop();
    String logged = logBuffer.toString(UTF_8).toLowerCase(Locale.ROOT);
    assertFalse(logged.contains("canary"), "a name, password or path in the log");
    assertFalse(logged.contains(tmp.getFileName().toString().toLowerCase(Locale.ROOT)));
    for (String id : madeIds) {
      assertFalse(logged.contains(id), "a book's id in the log");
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

  /** Starts the books and the server over them, stopping any already running. */
  private void serve() throws Exception {
    stop();
    Config c =
        new Config(
            mode,
            "127.0.0.1",
            0,
            data,
            true,
            tmp.resolve("logs"),
            fileA(),
            bookFileConfigured,
            Duration.ofSeconds(15),
            NetworkAccess.DEFAULT,
            true,
            false,
            false,
            null,
            false,
            null);
    books =
        Books.start(
            c,
            log,
            Locale.forLanguageTag("en-AU"),
            () -> new UnlockThrottle(() -> 0L),
            this::extract);
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    if (accounts) {
      SignIn signIn =
          SignIn.open(
              data,
              log,
              new UnlockThrottle(() -> 0L),
              Clock.systemUTC(),
              new PasswordKey.Params(64, 1, 1));
      app =
          ServerApp.create(
              c, log, tracker, null, signIn, books, Clock.systemDefaultZone(), cfg -> {});
    } else {
      app =
          SignedInServer.create(
              c, log, tracker, guard, books, Clock.systemDefaultZone(), cfg -> {});
    }
    app.start(c.host(), 0);
  }

  private Extraction extract(
      Path money, String password, boolean fullAccountNumbers, Path workDir) {
    try {
      assertTrue(gate.await(20, TimeUnit.SECONDS), "the gate never opened");
      return new Extraction(Files.copy(staging, workDir.resolve("staging.sqlite")), null);
    } catch (IOException | InterruptedException e) {
      throw new AssertionError("the staging file was not made", e);
    }
  }

  // ---- files and the list -----------------------------------------------------------------------

  private Path fileA() {
    return data.resolve("book.sqlite");
  }

  private Path folder(String id) {
    return data.resolve("books").resolve(id);
  }

  private Path file(String id) {
    return folder(id).resolve("book.sqlite");
  }

  private static Path beside(Path book, String suffix) {
    return book.resolveSibling(book.getFileName() + suffix);
  }

  private static void put(Path book, String... suffixes) throws Exception {
    for (String suffix : suffixes) {
      Files.writeString(beside(book, suffix), CONTENT);
    }
  }

  private static List<String> namesIn(Path folder) throws Exception {
    try (var files = Files.list(folder)) {
      return files.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  private void plainBook(Path file, String name) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book book = Book.create(file, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
  }

  private void encryptedBook(Path file, String name) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(file, key, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
  }

  private static ObjectNode entry(String id, String name, String place) {
    ObjectNode e = JSON.createObjectNode().put("id", id).put("place", place);
    if (name != null) {
      e.put("name", name);
    }
    return e;
  }

  private static ObjectNode entryA() {
    return entry(ID_A, NAME_A, "book.sqlite");
  }

  private static ObjectNode inFolder(String id, String name) {
    return entry(id, name, "books/" + id + "/book.sqlite");
  }

  private static ObjectNode deleting(String id, String place) {
    return JSON.createObjectNode().put("id", id).put("place", place);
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

  /** Two plain books, A at {@code book-file} and B in its folder. Not served yet. */
  private void twoBooks() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(file(ID_B), NAME_B);
    write(listOf(entryA(), inFolder(ID_B, NAME_B)));
  }

  /** A plain book, A, and an encrypted one, B. Not served yet. */
  private void plainAndEncrypted() throws Exception {
    plainBook(fileA(), NAME_A);
    encryptedBook(file(ID_B), NAME_B);
    write(listOf(entryA(), inFolder(ID_B, NAME_B)));
  }

  private JsonNode listFile() throws Exception {
    return JSON.readTree(Files.readAllBytes(data.resolve("books.json")));
  }

  private List<String> idsInFile(String property) throws Exception {
    List<String> out = new ArrayList<>();
    listFile().path(property).forEach(b -> out.add(b.required("id").asText()));
    return out;
  }

  // ---- http -------------------------------------------------------------------------------------

  private HttpRequest.Builder request(String cookie, String path, String book) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .timeout(Duration.ofSeconds(20));
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    if (book != null) {
      b.header(HEADER, book);
    }
    return b;
  }

  /** Sends, and checks that no answer holds a path, nor any but the list a book's name. */
  private Resp exchange(HttpRequest.Builder b) throws Exception {
    HttpRequest built = b.build();
    HttpResponse<String> r = http.send(built, HttpResponse.BodyHandlers.ofString());
    assertFalse(r.body().contains(tmp.getFileName().toString()), "a path in an answer");
    if (!(built.method().equals("GET") && built.uri().getPath().equals("/api/books"))) {
      assertFalse(r.body().contains(BOOK), "a book's name in an answer");
    }
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp send(String cookie, String method, String path, String book, String body)
      throws Exception {
    HttpRequest.Builder b = request(cookie, path, book);
    if (!method.equals("GET")) {
      b.header("Content-Type", "application/json");
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    return exchange(b);
  }

  private Resp get(String path, String book) throws Exception {
    return send(null, "GET", path, book, null);
  }

  private Resp post(String path, String book, String body) throws Exception {
    return send(null, "POST", path, book, body);
  }

  private static String json(String... namesAndValues) {
    ObjectNode o = JSON.createObjectNode();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      o.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return o.toString();
  }

  private static JsonNode ok(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json();
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().required("code").asText());
    assertFalse(r.body().contains("CANARY"), "a canary in an error");
    for (String id : madeIds) {
      assertFalse(r.body().contains(id), "a book's id in an error");
    }
  }

  private static void assertNoContent(Resp r) {
    assertEquals(204, r.status(), r.body());
  }

  private static String deletionBody(String name, String password) {
    return password == null ? json("name", name) : json("name", name, "password", password);
  }

  private Resp delete(String cookie, String id, String name, String password) throws Exception {
    return send(cookie, "POST", "/api/books/" + id + "/delete", null, deletionBody(name, password));
  }

  private Resp delete(String id, String name) throws Exception {
    return delete(null, id, name, null);
  }

  private Resp delete(String id, String name, String password) throws Exception {
    return delete(null, id, name, password);
  }

  private Resp deletion(String cookie, String id) throws Exception {
    return send(cookie, "GET", "/api/books/" + id + "/deletion", null, null);
  }

  private void assertDeletion(String id, boolean passwordNeeded, int setAside) throws Exception {
    JsonNode answer = ok(deletion(null, id));
    assertEquals(passwordNeeded, answer.required("passwordNeeded").asBoolean());
    assertEquals(setAside, answer.required("setAside").asInt());
    assertTrue(answer.required("secretsAllowed").asBoolean());
  }

  /** No body: a route that reads none may reset a connection that sends one. */
  private Resp forget(String id) throws Exception {
    return post("/api/books/" + id + "/forget", null, null);
  }

  private List<String> listedIds(String cookie) throws Exception {
    List<String> out = new ArrayList<>();
    ok(send(cookie, "GET", "/api/books", null, null))
        .required("books")
        .forEach(b -> out.add(b.required("id").asText()));
    return out;
  }

  /** Still in the list and in its file, with the book where it was. */
  private void assertKept(String id, Path book) throws Exception {
    assertTrue(listedIds(null).contains(id), "no longer listed");
    assertTrue(idsInFile("books").contains(id), "no longer in books.json");
    assertFalse(listFile().has("deleting"), "marked for deletion");
    assertTrue(Files.exists(book), "the book is gone");
  }

  /** Neither listed, marked, nor served. */
  private void assertOffTheList(String id) throws Exception {
    assertFalse(listedIds(null).contains(id), "still listed");
    assertFalse(idsInFile("books").contains(id), "still in books.json");
    assertError(get("/api/book/state", id), 404, "NOT_FOUND");
    assertError(get("/api/accounts", id), 404, "NOT_FOUND");
  }

  private void assertDeleted(String id) throws Exception {
    assertOffTheList(id);
    assertFalse(listFile().has("deleting"), "the mark is left");
    assertFalse(Files.exists(folder(id), LinkOption.NOFOLLOW_LINKS), "its folder is left");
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

  private String firstAccount() throws Exception {
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    return session(
        post("/api/sign-in/first", null, json("code", code, "name", ALICE, "password", ALICE_PW)));
  }

  private String addBob(String alice) throws Exception {
    ok(
        send(
            alice,
            "POST",
            "/api/users",
            null,
            json("name", BOB, "password", BOB_PW, "ownPassword", ALICE_PW)));
    return session(post("/api/sign-in", null, json("name", BOB, "password", BOB_PW)));
  }

  private String personId(String cookie, String book, String name) throws Exception {
    JsonNode answer = ok(send(cookie, "GET", "/api/books/" + book + "/people", null, null));
    for (String list : List.of("people", "others")) {
      for (JsonNode p : answer.required(list)) {
        if (p.required("name").asText().equals(name)) {
          return p.required("id").asText();
        }
      }
    }
    return fail("nobody of that name");
  }

  // ---- import, windows --------------------------------------------------------------------------

  private Resp importInto(String id) throws Exception {
    StringBuilder body = new StringBuilder();
    String[] fields = {"lastModified", "1700000000000", "baseCurrency", "AUD", "bookName", NAME_C};
    for (int i = 0; i < fields.length; i += 2) {
      body.append("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"")
          .append(fields[i] + "\"\r\n\r\n" + fields[i + 1] + "\r\n");
    }
    body.append("--" + BOUNDARY + "\r\nContent-Disposition: form-data; name=\"file\";")
        .append(" filename=\"CANARY_UPLOAD_615.mny\"\r\n")
        .append("Content-Type: application/octet-stream\r\n\r\nCANARY_MNY_615\r\n--")
        .append(BOUNDARY + "--\r\n");
    return exchange(
        request(null, "/api/import", id)
            .header("X-MoneyRedux-Request", "1")
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .POST(HttpRequest.BodyPublishers.ofString(body.toString())));
  }

  private void awaitImported(String id) throws Exception {
    await(
        "the end of the import",
        () -> {
          try {
            String s = ok(get("/api/import", id)).at("/status/state").asText();
            assertNotEquals("FAILED", s);
            return s.equals("DONE");
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
  }

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  /** A window on a book: completes with the code its socket is closed with. */
  private CompletableFuture<Integer> connect(String book) throws Exception {
    CompletableFuture<Integer> closed = new CompletableFuture<>();
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    URI uri = URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH + "?book=" + book);
    sockets.add(
        b.buildAsync(
                uri,
                new WebSocket.Listener() {
                  @Override
                  public CompletionStage<?> onClose(WebSocket w, int status, String reason) {
                    closed.complete(status);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS));
    return closed;
  }

  // ---- what is removed --------------------------------------------------------------------------

  @Test
  void aDeletedBookIsGoneFromTheListItsRoutesAndTheDiskAndStaysGone() throws Exception {
    twoBooks();
    serve();
    assertDeletion(ID_B, false, 0);

    // Whitespace around the typed name is ignored.
    assertNoContent(delete(ID_B, "  " + NAME_B + " \t"));

    assertDeleted(ID_B);
    ok(get("/api/accounts", ID_A));
    serve();
    assertDeleted(ID_B);
    assertEquals(List.of(ID_A), listedIds(null));
  }

  @Test
  void everyFileTheAppMakesForABookIsRemovedWithItsFolder() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();
    String replaced = ".replaced" + STAMP;
    put(
        file(ID_B),
        "-wal",
        "-shm",
        "-journal",
        ".keys",
        ".keys.tmp",
        ".keys.new",
        ".keys.unsaved",
        ".rekey",
        ".rekey-wal",
        ".rekey-shm",
        ".rekey-journal",
        ".rekey-ids",
        ".kept.tmp",
        replaced,
        replaced + "-wal",
        replaced + "-shm",
        replaced + "-journal",
        replaced + ".keys",
        ".replaced" + LATER_STAMP);
    Files.createFile(folder(ID_B).resolve("setup-finished"));

    assertNoContent(delete(ID_B, NAME_B));

    assertDeleted(ID_B);
  }

  @Test
  void booksSetAsideAndFilesTheAppDoesNotKnowAreKeptAndCounted() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    List<String> kept =
        List.of(
            "book.sqlite.set-aside" + STAMP,
            "book.sqlite.set-aside" + STAMP + ".keys",
            "book.sqlite.set-aside" + STAMP + "-wal",
            "book.sqlite.set-aside" + LATER_STAMP,
            "book.sqlite.keys.unused",
            "book.sqlite.backup",
            "book.sqlite.keys.old",
            "book.sqlite.replaced-old",
            "book.sqlite2",
            "CANARY_NOTES_615.txt");
    for (String name : kept) {
      Files.writeString(folder(ID_B).resolve(name), CONTENT);
    }
    serve();
    assertDeletion(ID_B, false, 2);

    assertNoContent(delete(ID_B, NAME_B));

    assertEquals(kept.stream().sorted().toList(), namesIn(folder(ID_B)));
    assertOffTheList(ID_B);
    assertFalse(listFile().has("deleting"));
    serve();
    assertOffTheList(ID_B);
    assertEquals(kept.stream().sorted().toList(), namesIn(folder(ID_B)));
  }

  @Test
  void theFilesOfAnotherListedBookInTheSameFolderAreKept() throws Exception {
    keepsAnotherBookAt(".replaced" + STAMP);
  }

  @Test
  void anotherListedBookWithTheNameOfAnUnfinishedCopyIsKept() throws Exception {
    keepsAnotherBookAt(".rekey");
  }

  @Test
  void anotherListedBookWithTheNameOfARestoresCopyIsKept() throws Exception {
    keepsAnotherBookAt(".kept.tmp");
  }

  private void keepsAnotherBookAt(String suffix) throws Exception {
    mode = Mode.STANDALONE;
    Path other = beside(file(ID_B), suffix);
    twoBooks();
    plainBook(other, NAME_C);
    write(
        listOf(
            entryA(),
            inFolder(ID_B, NAME_B),
            entry(ID_C, NAME_C, "books/" + ID_B + "/" + other.getFileName())));
    serve();
    assertError(delete(ID_B, NAME_C), 400, "BOOK_NAME_WRONG");
    assertTrue(Files.isRegularFile(other));

    assertNoContent(delete(ID_B, NAME_B));

    assertFalse(Files.exists(file(ID_B)));
    assertTrue(Files.isRegularFile(other));
    ok(post("/api/books/" + ID_C + "/open", null, null));
    ok(get("/api/accounts", ID_C));
  }

  @Test
  void aLinkWithOneOfTheAppsNamesIsNeitherRemovedNorFollowed() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();
    Path outside = Files.createDirectory(tmp.resolve("CANARY_OUTSIDE_615"));
    List<String> suffixes =
        List.of(
            "-journal",
            ".keys",
            ".keys.new",
            ".keys.tmp",
            ".keys.unsaved",
            ".rekey",
            ".kept.tmp",
            ".replaced" + STAMP);
    for (String suffix : suffixes) {
      Path target = Files.writeString(outside.resolve("target" + suffix), CONTENT);
      Files.createSymbolicLink(beside(file(ID_B), suffix), target);
    }

    assertNoContent(delete(ID_B, NAME_B));

    assertOffTheList(ID_B);
    assertFalse(Files.exists(file(ID_B)));
    for (String suffix : suffixes) {
      assertTrue(Files.isSymbolicLink(beside(file(ID_B), suffix)), suffix);
      assertEquals(CONTENT, Files.readString(outside.resolve("target" + suffix)), suffix);
    }
  }

  @Test
  void aBookWhoseFileIsALinkIsRefusedAndNothingIsRemoved() throws Exception {
    Path real = data.resolve("CANARY_REAL_615.sqlite");
    plainBook(fileA(), NAME_A);
    plainBook(real, NAME_B);
    Files.createDirectories(folder(ID_B));
    Files.createSymbolicLink(file(ID_B), real);
    write(listOf(entryA(), inFolder(ID_B, NAME_B)));
    serve();
    put(file(ID_B), ".kept.tmp");

    assertError(delete(ID_B, NAME_B), 409, "BOOK_IS_LINK");

    assertKept(ID_B, real);
    assertTrue(Files.isSymbolicLink(file(ID_B)));
    assertTrue(Files.exists(beside(file(ID_B), ".kept.tmp")));
    ok(get("/api/accounts", ID_B));
  }

  @Test
  void theLockFileOfABookWithoutAFolderForItselfStays() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();

    assertNoContent(delete(ID_A, NAME_A));

    assertFalse(Files.exists(fileA()));
    assertTrue(Files.isRegularFile(BookLock.pathFor(fileA())), "another app can have it by now");
  }

  // ---- the name and the password ----------------------------------------------------------------

  @Test
  void aNameTypedForABookThatIsReplacedMeanwhileDeletesNothing() throws Exception {
    twoBooks();
    serve();
    BookHolder holder = books.configured().holder();
    Field attempts = BookHolder.class.getDeclaredField("attempts");
    attempts.setAccessible(true);
    ReentrantLock held = (ReentrantLock) attempts.get(holder);

    // As a restore does, which holds them until the other book is in place.
    CompletableFuture<Resp> deletion =
        holder.runFor(
            null,
            () -> {
              CompletableFuture<Resp> asked =
                  CompletableFuture.supplyAsync(
                      () -> {
                        try {
                          return delete(ID_A, NAME_A);
                        } catch (Exception e) {
                          throw new AssertionError("the request failed", e);
                        }
                      });
              try {
                await("the deletion to wait", held::hasQueuedThreads);
                assertNoContent(send(null, "PUT", "/api/book/name", ID_A, json("name", NAME_C)));
              } catch (Exception e) {
                throw new AssertionError("the book was not renamed", e);
              }
              return asked;
            });

    assertError(deletion.get(20, TimeUnit.SECONDS), 400, "BOOK_NAME_WRONG");
    assertKept(ID_A, fileA());
    ok(get("/api/accounts", ID_A));
  }

  @Test
  void anUnknownBookIsNotFoundAndAWrongNameOrAnUnknownPropertyRemovesNothing() throws Exception {
    twoBooks();
    serve();

    assertError(deletion(null, UNKNOWN_ID), 404, "NOT_FOUND");
    assertError(delete(UNKNOWN_ID, NAME_B), 404, "NOT_FOUND");
    assertError(delete(ID_B, NAME_A), 400, "BOOK_NAME_WRONG");
    assertError(delete(ID_B, NAME_B + "X"), 400, "BOOK_NAME_WRONG");
    assertError(
        post("/api/books/" + ID_B + "/delete", null, json("name", NAME_B, "CANARY_EXTRA", "x")),
        400,
        "INVALID_REQUEST");

    assertKept(ID_B, file(ID_B));
    ok(get("/api/accounts", ID_B));
  }

  @Test
  void anOpenEncryptedBookNeedsItsOwnPassword() throws Exception {
    plainAndEncrypted();
    serve();
    ok(post("/api/book/unlock", ID_B, json("password", PASSWORD)));
    assertDeletion(ID_B, true, 0);

    assertError(delete(ID_B, NAME_B), 400, "BOOK_PASSWORD_NEEDED");
    assertError(delete(ID_B, NAME_B, WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    assertKept(ID_B, file(ID_B));
    assertTrue(Files.exists(KeyFile.pathFor(file(ID_B))));
    ok(get("/api/accounts", ID_B));

    assertNoContent(delete(ID_B, NAME_B, PASSWORD));
    assertDeleted(ID_B);
  }

  @Test
  void aLockedBookCanBeDeletedWithItsPassword() throws Exception {
    plainAndEncrypted();
    serve();
    assertEquals("LOCKED", ok(get("/api/book/state", ID_B)).required("state").asText());
    assertDeletion(ID_B, true, 0);

    assertNoContent(delete(ID_B, NAME_B, PASSWORD));

    assertDeleted(ID_B);
  }

  @Test
  void wrongPasswordsAreThrottledAsForAnUnlock() throws Exception {
    plainAndEncrypted();
    serve();
    for (int i = 0; i < UnlockThrottle.FREE_FAILURES; i++) {
      assertError(delete(ID_B, NAME_B, WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    }

    assertError(delete(ID_B, NAME_B, WRONG_PASSWORD), 429, "UNLOCK_THROTTLED");
    assertError(delete(ID_B, NAME_B, PASSWORD), 429, "UNLOCK_THROTTLED");

    assertKept(ID_B, file(ID_B));
  }

  @Test
  void aBookThatWasNeverOpenedHasNoListedNameToCompare() throws Exception {
    mode = Mode.STANDALONE;
    plainBook(fileA(), NAME_A);
    encryptedBook(file(ID_B), NAME_B);
    write(listOf(entryA(), inFolder(ID_B, null)));
    serve();

    assertError(delete(ID_B, "CANARY_ANY_615", WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    assertNoContent(delete(ID_B, "CANARY_ANY_615", PASSWORD));

    assertDeleted(ID_B);
  }

  @Test
  void aSignInPasswordDeletesOnlyOnceItUnlocksTheBook() throws Exception {
    accounts = true;
    plainAndEncrypted();
    serve();
    String alice = firstAccount();
    ok(send(alice, "POST", "/api/book/unlock", ID_B, json("password", PASSWORD)));
    assertError(delete(alice, ID_B, NAME_B, ALICE_PW), 401, "UNLOCK_FAILED");
    ok(
        send(
            alice,
            "POST",
            "/api/users/book-unlock",
            ID_B,
            json("ownPassword", ALICE_PW, "bookPassword", PASSWORD)));
    ok(send(alice, "POST", "/api/book/lock", ID_B, null));

    assertNoContent(delete(alice, ID_B, NAME_B, ALICE_PW));

    assertEquals(List.of(ID_A), listedIds(alice));
    assertFalse(Files.exists(folder(ID_B)));
  }

  @Test
  void anEncryptedBookWithoutItsKeyFileIsNotDeleted() throws Exception {
    plainAndEncrypted();
    Files.delete(KeyFile.pathFor(file(ID_B)));
    serve();

    assertError(delete(ID_B, NAME_B, PASSWORD), 409, "BOOK_KEY_FILE_MISSING");

    assertKept(ID_B, file(ID_B));
  }

  // ---- damaged, missing, closed, open -----------------------------------------------------------

  @Test
  void aDamagedBookAndAMissingOneCanBeDeletedWithoutAPassword() throws Exception {
    plainBook(fileA(), NAME_A);
    Files.createDirectories(folder(ID_B));
    Files.writeString(file(ID_B), NOT_A_BOOK.repeat(10));
    write(listOf(entryA(), inFolder(ID_B, NAME_B), inFolder(ID_C, NAME_C)));
    serve();
    assertEquals("DAMAGED", ok(get("/api/book/state", ID_B)).required("state").asText());
    assertDeletion(ID_B, false, 0);
    assertDeletion(ID_C, false, 0);

    assertNoContent(delete(ID_B, NAME_B));
    assertNoContent(delete(ID_C, NAME_C));

    assertDeleted(ID_B);
    assertDeleted(ID_C);
    assertEquals(List.of(ID_A), listedIds(null));
  }

  @Test
  void standaloneDeletesClosedBooksWithoutOpeningThemAndKeepsTheOpenOne() throws Exception {
    mode = Mode.STANDALONE;
    plainBook(fileA(), NAME_A);
    plainBook(file(ID_B), NAME_B);
    encryptedBook(file(ID_C), NAME_C);
    write(listOf(entryA(), inFolder(ID_B, NAME_B), inFolder(ID_C, NAME_C)));
    serve();

    assertNoContent(delete(ID_B, NAME_B));
    assertNoContent(delete(ID_C, NAME_C, PASSWORD));

    assertDeleted(ID_B);
    assertDeleted(ID_C);
    assertEquals(ID_A, ok(get("/api/books", null)).required("current").asText());
    ok(get("/api/accounts", ID_A));
  }

  @Test
  void afterTheOpenBookWasDeletedTheNextStartShowsTheList() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();
    ok(get("/api/accounts", ID_A));

    assertNoContent(delete(ID_A, NAME_A));

    assertFalse(Files.exists(fileA()));
    assertTrue(Files.exists(file(ID_B)), "another book's files stay");
    serve();
    assertEquals(List.of(ID_B), listedIds(null));
    assertTrue(ok(get("/api/books", null)).required("current").isNull());
  }

  @Test
  void everyWindowOnADeletedBookIsClosedAsForABookThatIsGone() throws Exception {
    twoBooks();
    serve();
    CompletableFuture<Integer> first = connect(ID_B);
    CompletableFuture<Integer> second = connect(ID_B);
    CompletableFuture<Integer> other = connect(ID_A);

    assertNoContent(delete(ID_B, NAME_B));

    assertEquals(4404, first.get(15, TimeUnit.SECONDS));
    assertEquals(4404, second.get(15, TimeUnit.SECONDS));
    assertFalse(other.isDone(), "a window on another book was closed");
  }

  // ---- other refusals ---------------------------------------------------------------------------

  @Test
  void aBookStillBeingMadeIsNeitherDeletedNorForgotten() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();
    Resp made = post("/api/books", null, null);
    assertEquals(201, made.status(), made.body());
    String id = made.json().required("id").asText();
    madeIds.add(id);

    assertError(deletion(null, id), 409, "NO_BOOK");
    assertError(delete(id, NAME_C), 409, "NO_BOOK");
    assertError(forget(id), 409, "NO_BOOK");
    assertError(forget(UNKNOWN_ID), 404, "NOT_FOUND");

    assertEquals("NO_BOOK", ok(get("/api/book/state", id)).required("state").asText());
  }

  @Test
  void aBookIsNeitherDeletedNorForgottenWhileAnImportRunsInIt() throws Exception {
    mode = Mode.STANDALONE;
    Book.create(fileA(), log).close();
    write(listOf(entryA()));
    serve();
    gate = new CountDownLatch(1);
    assertEquals(202, importInto(ID_A).status());

    assertError(delete(ID_A, NAME_A), 409, "BOOK_BUSY");
    assertError(forget(ID_A), 409, "BOOK_BUSY");

    assertKept(ID_A, fileA());
    gate.countDown();
    awaitImported(ID_A);
    ok(get("/api/accounts", ID_A));
  }

  @Test
  void aBookIsNotDeletedWhileItIsReKeyed() throws Exception {
    mode = Mode.STANDALONE;
    encryptedBook(fileA(), NAME_A);
    write(listOf(entryA()));
    serve();
    ok(post("/api/book/unlock", ID_A, json("password", PASSWORD)));
    List<String> answers = new CopyOnWriteArrayList<>();
    books
        .configured()
        .holder()
        .onChange(
            s -> {
              if (s.state() == BookState.REKEYING && answers.isEmpty()) {
                try {
                  Resp r = delete(ID_A, NAME_A, PASSWORD);
                  answers.add(r.status() + " " + r.json().path("code").asText());
                } catch (Exception e) {
                  answers.add(e.getClass().getSimpleName());
                }
              }
            });

    ok(
        post(
            "/api/book/decrypt",
            ID_A,
            json("password", PASSWORD).replace("}", ",\"confirmNotEncrypted\":true}")));

    assertEquals(List.of("409 BOOK_BUSY"), answers);
    assertKept(ID_A, fileA());
  }

  @Test
  void aBookAnotherAppHasOpenIsNotDeleted() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();

    try (BookLock _ = BookLock.acquire(file(ID_B), log)) {
      Resp r = delete(ID_B, NAME_B);
      assertError(r, 409, "BOOK_OPEN_FAILED");
      assertEquals("IN_USE", r.json().required("params").required("problem").asText());
      assertKept(ID_B, file(ID_B));
    }

    assertNoContent(delete(ID_B, NAME_B));
  }

  @Test
  void aSharedBookIsNotDeletedUntilTheOtherPersonIsTakenOffItsList() throws Exception {
    accounts = true;
    twoBooks();
    serve();
    String alice = firstAccount();
    String bob = addBob(alice);
    String body = json("id", personId(alice, ID_B, BOB), "ownPassword", ALICE_PW);
    // Not on the list: as a book that does not exist.
    assertError(deletion(bob, ID_B), 404, "NOT_FOUND");
    assertError(delete(bob, ID_B, NAME_B, null), 404, "NOT_FOUND");
    ok(send(alice, "POST", "/api/books/" + ID_B + "/people", null, body));

    assertError(deletion(alice, ID_B), 409, "BOOK_SHARED");
    assertError(delete(alice, ID_B, NAME_B, null), 409, "BOOK_SHARED");
    assertError(delete(bob, ID_B, NAME_B, null), 409, "BOOK_SHARED");
    assertTrue(Files.exists(file(ID_B)));
    ok(send(bob, "GET", "/api/accounts", ID_B, null));

    ok(send(alice, "POST", "/api/books/" + ID_B + "/people/remove", null, body));
    assertNoContent(delete(alice, ID_B, NAME_B, null));
    assertEquals(List.of(ID_A), listedIds(alice));
    assertFalse(Files.exists(folder(ID_B)));
  }

  @Test
  void aListThatCannotBeWrittenChangesNothing() throws Exception {
    twoBooks();
    serve();
    // A folder with something in it, where the new list is written before it takes its place.
    Path inTheWay = data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY");
    Files.createDirectories(inTheWay);
    CompletableFuture<Integer> window = connect(ID_B);

    assertError(delete(ID_B, NAME_B), 500, "INTERNAL_ERROR");

    assertKept(ID_B, file(ID_B));
    ok(get("/api/accounts", ID_B));
    assertFalse(window.isDone(), "its window was closed");
    Files.delete(inTheWay);
    Files.delete(inTheWay.getParent());
    assertNoContent(delete(ID_B, NAME_B));
    assertDeleted(ID_B);
  }

  // ---- a deletion that stops --------------------------------------------------------------------

  @Test
  void aFileThatCannotBeRemovedLeavesTheMarkForALaterStart() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();
    // A log to go back to a book set aside, which has one already: neither may be lost.
    Path inTheWay = beside(file(ID_B), ".set-aside" + STAMP + "-wal");
    put(file(ID_B), ".set-aside" + STAMP, ".set-aside" + STAMP + "-wal");
    put(file(ID_B), ".replaced" + STAMP + "-wal");

    assertError(delete(ID_B, NAME_B), 500, "BOOK_DELETE_PENDING");

    assertOffTheList(ID_B);
    JsonNode mark = listFile().required("deleting").get(0);
    assertEquals(ID_B, mark.required("id").asText());
    assertEquals("books/" + ID_B + "/book.sqlite", mark.required("place").asText());
    serve();
    assertOffTheList(ID_B);
    assertEquals(List.of(ID_B), idsInFile("deleting"));

    Files.delete(inTheWay);
    serve();
    assertOffTheList(ID_B);
    assertFalse(listFile().has("deleting"));
    assertEquals(
        List.of("book.sqlite.set-aside" + STAMP, "book.sqlite.set-aside" + STAMP + "-wal"),
        namesIn(folder(ID_B)));
  }

  @Test
  void aPlaceWhoseDeletionIsPendingIsKeptFreeUnderEveryPathToIt() throws Exception {
    Path alias = Files.createSymbolicLink(tmp.resolve("CANARY_ALIAS_615"), data);
    markedAtBookFile();
    BookList list;
    try (BookLock _ = BookLock.acquire(fileA(), log)) {
      list = BookList.read(data, log);
      list.prepare(alias.resolve("book.sqlite"), true);
    }

    assertTrue(list.isKeptOut(alias.resolve("book.sqlite")));
    assertFalse(list.isKeptOut(alias.resolve("other.sqlite")));
    assertFalse(list.isKeptOut(tmp.resolve("book.sqlite")));
  }

  @Test
  void aStartStopsIfItCannotMakeSureThatAFinishedDeletionIsForgotten() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    markedAtBookFile();
    BookList list = BookList.read(data, log);
    list.prepare(fileA(), false);
    // It can be written to, but not opened to be synced.
    Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("-wx------"));
    try {
      assumeFalse(Files.isReadable(data), "root reads it all the same");
      assertThrows(BookListException.class, list::settle);
    } finally {
      Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwx------"));
    }

    serve();
    assertNotBack();
  }

  @Test
  void aStartFinishesADeletionStoppedAtAnyStep() throws Exception {
    plainBook(fileA(), NAME_A);
    // Stopped once the book was marked: every file is there.
    plainBook(file(ID_B), NAME_B);
    put(file(ID_B), ".keys", ".replaced" + STAMP);
    // Stopped with the book gone and the rest there.
    Files.createDirectories(folder(ID_C));
    put(file(ID_C), ".keys", "-wal", ".replaced" + STAMP, ".set-aside" + STAMP);
    // Stopped with everything gone: only the mark is left.
    ObjectNode root = listOf(entryA());
    var marks = root.putArray("deleting");
    for (String id : List.of(ID_B, ID_C, ID_D)) {
      marks.add(deleting(id, "books/" + id + "/book.sqlite"));
    }
    write(root);

    serve();

    assertDeleted(ID_B);
    assertDeleted(ID_D);
    assertOffTheList(ID_C);
    assertEquals(List.of("book.sqlite.set-aside" + STAMP), namesIn(folder(ID_C)));
    assertEquals(List.of(ID_A), listedIds(null));
  }

  /** A list whose only mark is for the book at {@code book-file}'s default place. */
  private void markedAtBookFile() throws Exception {
    plainBook(file(ID_B), NAME_B);
    ObjectNode root = listOf(inFolder(ID_B, NAME_B));
    root.putArray("deleting").add(deleting(ID_A, "book.sqlite"));
    write(root);
  }

  private void assertNotBack() throws Exception {
    assertOffTheList(ID_A);
    assertFalse(listFile().has("deleting"));
    assertFalse(Files.exists(fileA()), "the book is left");
    JsonNode listed = ok(get("/api/books", null)).required("books");
    assertFalse(listed.toString().contains(NAME_A), "it is back under another id");
  }

  @Test
  void aBookAtBookFileStillThereAtAStartIsDeletedAndNotTakenInAgain() throws Exception {
    markedAtBookFile();
    plainBook(fileA(), NAME_A);

    serve();

    assertNotBack();
    serve();
    assertNotBack();
  }

  @Test
  void aMarkLeftForABookAtBookFileThatIsGoneIsDropped() throws Exception {
    markedAtBookFile();

    serve();

    assertNotBack();
  }

  @Test
  void aStartThatCannotRemoveTheFilesStillRunsAndALaterOneFinishes() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(file(ID_B), NAME_B);
    ObjectNode root = listOf(entryA());
    root.putArray("deleting").add(deleting(ID_B, "books/" + ID_B + "/book.sqlite"));
    write(root);

    try (BookLock _ = BookLock.acquire(file(ID_B), log)) {
      serve();
      assertOffTheList(ID_B);
      assertEquals(List.of(ID_B), idsInFile("deleting"));
      assertTrue(Files.exists(file(ID_B)));
      ok(get("/api/accounts", ID_A));
      stop();
    }
    serve();

    assertDeleted(ID_B);
  }

  // ---- taking a book off the list ---------------------------------------------------------------

  @Test
  void aForgottenBookIsClosedAndEveryFileStays() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    put(file(ID_B), ".replaced" + STAMP);
    serve();
    ok(post("/api/books/" + ID_B + "/open", null, null));
    ok(get("/api/accounts", ID_B));

    assertNoContent(forget(ID_B));

    assertOffTheList(ID_B);
    assertFalse(listFile().has("deleting"));
    assertTrue(Files.exists(beside(file(ID_B), ".replaced" + STAMP)));
    // Closed: nothing holds it.
    BookLock.acquire(file(ID_B), log).close();
    serve();
    assertOffTheList(ID_B);
    assertTrue(Files.isRegularFile(file(ID_B)));
  }

  @Test
  void theForgottenBookAtTheDefaultPlaceIsNotTakenInAgain() throws Exception {
    mode = Mode.STANDALONE;
    twoBooks();
    serve();

    assertNoContent(forget(ID_A));
    serve();

    assertOffTheList(ID_A);
    assertEquals(List.of(ID_B), listedIds(null));
    assertTrue(Files.isRegularFile(fileA()));
  }

  @Test
  void aForgottenBookThatBookFileIsSetToNameIsListedByTheNextStart() throws Exception {
    mode = Mode.STANDALONE;
    bookFileConfigured = true;
    twoBooks();
    serve();
    assertNoContent(forget(ID_A));
    assertEquals(List.of(ID_B), listedIds(null));

    serve();

    String books = ok(get("/api/books", null)).required("books").toString();
    assertTrue(books.contains(NAME_A), "the book that book-file names is not listed");
    assertEquals(2, listedIds(null).size());
  }

  @Test
  void aServerHasNoRouteToForgetABook() throws Exception {
    twoBooks();
    serve();

    assertEquals(404, forget(ID_B).status());

    assertKept(ID_B, file(ID_B));
    ok(get("/api/accounts", ID_B));
  }
}
