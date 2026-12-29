package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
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
 * Making another book and renaming one (issue #614). Synthetic books, canary names: no name, id,
 * password or path may reach a log, and a book's name is in no answer but the list's.
 */
class MakeBookApiTest {

  private static final String BOOK = "CANARY_BOOKNAME_";
  private static final String NAME_A = BOOK + "ALPHA_614";
  private static final String NAME_NEW = BOOK + "NEW_614";
  private static final String NAME_OTHER = BOOK + "OTHER_614";
  private static final String PASSWORD = "CANARY_PASSWORD_614";
  private static final String BACKUP_PASSWORD = "CANARY_BACKUP_PW_614";
  private static final String ALICE = "CanaryAlice_614";
  private static final String BOB = "CanaryBob_614";
  private static final String ALICE_PW = "CANARY_PW_ALICE_614";
  private static final String BOB_PW = "CANARY_PW_BOB_614";
  private static final String ID_A = "01900000-0000-7000-8000-00000000000a";
  private static final String ID_B = "01900000-0000-7000-8000-00000000000b";
  private static final String ID_C = "01900000-0000-7000-8000-00000000000c";
  private static final String UNKNOWN_ID = "01900000-0000-7000-8000-0000000000ff";
  private static final String HEADER = "X-MoneyRedux-Book";
  private static final String MARKER = "setup-unfinished";
  private static final String FINISHED = "setup-finished";
  private static final String BOUNDARY = "----CanaryBoundary614";
  private static final String FOREIGN = "CANARY_NOT_A_BOOK_614 ";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<WebSocket> sockets = new ArrayList<>();
  private final List<String> madeIds = new ArrayList<>(List.of(ID_A, ID_B, ID_C, UNKNOWN_ID));
  private Mode mode = Mode.SERVER;

  /** Server mode with real accounts; else everyone is one signed-in person. */
  private boolean accounts;

  private volatile CountDownLatch gate = new CountDownLatch(0);
  private Path data;
  private Path staging;
  private Guard guard;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  private record Resp(int status, byte[] bytes, java.net.http.HttpHeaders headers) {
    String body() {
      return new String(bytes, UTF_8);
    }

    JsonNode json() throws Exception {
      return JSON.readTree(bytes);
    }
  }

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectory(tmp.resolve("CANARY_DATA_DIR_614"));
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
            mode, "127.0.0.1", 0, data, true, tmp.resolve("logs"), fileA(), Duration.ofSeconds(15));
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

  // ---- files ------------------------------------------------------------------------------------

  private Path fileA() {
    return data.resolve("book.sqlite");
  }

  private Path folder(String id) {
    return data.resolve("books").resolve(id);
  }

  private Path file(String id) {
    return folder(id).resolve("book.sqlite");
  }

  private void plainBook(Path file, String name) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book book = Book.create(file, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
  }

  private static ObjectNode entry(String id, String name, String place) {
    return JSON.createObjectNode().put("id", id).put("name", name).put("place", place);
  }

  private void writeList(ObjectNode... entries) throws Exception {
    ObjectNode root = JSON.createObjectNode().put("format", 1);
    var list = root.putArray("books");
    for (ObjectNode e : entries) {
      list.add(e);
    }
    root.putObject("lastUsed");
    Files.createDirectories(data.resolve("books"));
    Files.write(data.resolve("books.json"), JSON.writeValueAsBytes(root));
  }

  /** One plain book, A, at {@code book-file}, served. */
  private void oneBook() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    serve();
  }

  private String listFile() throws Exception {
    return Files.readString(data.resolve("books.json"));
  }

  // ---- http -------------------------------------------------------------------------------------

  private HttpRequest.Builder request(String cookie, String path, String book) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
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
    HttpResponse<byte[]> r = http.send(built, HttpResponse.BodyHandlers.ofByteArray());
    Resp resp = new Resp(r.statusCode(), r.body(), r.headers());
    assertFalse(resp.body().contains(tmp.getFileName().toString()), "a path in an answer");
    String path = built.uri().getPath();
    boolean list =
        (built.method().equals("GET") && path.equals("/api/books"))
            || path.equals("/api/books/code");
    if (!list) {
      assertFalse(resp.body().contains(BOOK), "a book's name in an answer");
    }
    return resp;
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

  // ---- making and finishing ---------------------------------------------------------------------

  private String makePlace(String cookie) throws Exception {
    Resp r = send(cookie, "POST", "/api/books", null, null);
    assertEquals(201, r.status(), r.body());
    String id = r.json().required("id").asText();
    assertTrue(id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"), "a uid");
    madeIds.add(id);
    return id;
  }

  private String makePlace() throws Exception {
    return makePlace(null);
  }

  private Resp setupPlain(String cookie, String id) throws Exception {
    return send(cookie, "POST", "/api/book/setup/plain", id, "{\"confirmNotEncrypted\":true}");
  }

  private void setupEncrypted(String id) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    String key =
        ok(post("/api/book/setup/key", id, json("password", PASSWORD)))
            .required("recoveryKey")
            .asText();
    ok(post("/api/book/setup/encrypted", id, json("lastGroup", key.substring(key.length() - 4))));
  }

  private void name(String cookie, String id, String name) throws Exception {
    ok(send(cookie, "POST", "/api/book/new", id, json("name", name, "baseCurrency", "AUD")));
  }

  private String finishedPlain(String name) throws Exception {
    String id = makePlace();
    ok(setupPlain(null, id));
    name(null, id, name);
    return id;
  }

  private Resp cancel(String cookie, String id) throws Exception {
    return send(cookie, "POST", "/api/books/" + id + "/cancel", null, null);
  }

  private Resp rename(String cookie, String id, String name) throws Exception {
    return send(cookie, "PUT", "/api/book/name", id, json("name", name));
  }

  private void renamed(String id, String name) throws Exception {
    Resp r = rename(null, id, name);
    assertEquals(204, r.status(), r.body());
  }

  /** The listed name of a book; null if the list does not show it. */
  private String listedName(String cookie, String id) throws Exception {
    for (JsonNode b : ok(send(cookie, "GET", "/api/books", null, null)).required("books")) {
      if (b.required("id").asText().equals(id)) {
        return b.required("name").asText();
      }
    }
    return null;
  }

  private List<String> listedIds(String cookie) throws Exception {
    List<String> out = new ArrayList<>();
    ok(send(cookie, "GET", "/api/books", null, null))
        .required("books")
        .forEach(b -> out.add(b.required("id").asText()));
    return out;
  }

  private String state(String id) throws Exception {
    return ok(get("/api/book/state", id)).required("state").asText();
  }

  private void assertFinished(String id, String name) throws Exception {
    assertEquals(name, listedName(null, id));
    assertTrue(listFile().contains(id));
    assertTrue(listFile().contains("books/" + id + "/book.sqlite"));
    assertTrue(Files.isRegularFile(file(id)));
    assertFalse(Files.exists(folder(id).resolve(MARKER)), "the marker is deleted");
    assertFalse(Files.exists(folder(id).resolve(FINISHED)), "so is the one after it");
  }

  private void assertUnlisted(String id) throws Exception {
    assertFalse(listedIds(null).contains(id), "an unfinished book in the list");
    assertFalse(listFile().contains(id), "an unfinished book in books.json");
  }

  private void assertGone(String id) throws Exception {
    assertError(get("/api/book/state", id), 404, "NOT_FOUND");
    assertFalse(Files.exists(folder(id), LinkOption.NOFOLLOW_LINKS), "its folder is removed");
  }

  // ---- import, backup, restore ------------------------------------------------------------------

  private Resp multipart(String path, String book, byte[] file, String... namesAndValues)
      throws Exception {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      body.write(
          ("--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\""
                  + namesAndValues[i]
                  + "\"\r\n\r\n"
                  + namesAndValues[i + 1]
                  + "\r\n")
              .getBytes(UTF_8));
    }
    body.write(
        ("--"
                + BOUNDARY
                + "\r\nContent-Disposition: form-data; name=\"file\";"
                + " filename=\"CANARY_UPLOAD_614.bin\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n")
            .getBytes(UTF_8));
    body.write(file);
    body.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(UTF_8));
    return exchange(
        request(null, path, book)
            .header("X-MoneyRedux-Request", "1")
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())));
  }

  private Resp importInto(String id, String... protection) throws Exception {
    List<String> fields =
        new ArrayList<>(
            List.of("lastModified", "1700000000000", "baseCurrency", "AUD", "bookName", NAME_NEW));
    fields.addAll(List.of(protection));
    return multipart(
        "/api/import", id, "CANARY_MNY_614".getBytes(UTF_8), fields.toArray(String[]::new));
  }

  private Resp importPlain(String id) throws Exception {
    return importInto(id, "protection", "none", "confirmNotEncrypted", "true");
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

  private byte[] backup(String id, String bookPassword) throws Exception {
    Resp r =
        post(
            "/api/book/backup",
            id,
            bookPassword == null
                ? json("backupPassword", BACKUP_PASSWORD)
                : json("backupPassword", BACKUP_PASSWORD, "password", bookPassword));
    assertEquals(200, r.status(), r.body());
    return r.bytes();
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

  // ---- sockets ----------------------------------------------------------------------------------

  private List<String> connect(String cookie, String book) throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    URI uri = URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH + "?book=" + book);
    sockets.add(
        b.buildAsync(
                uri,
                new WebSocket.Listener() {
                  private final StringBuilder part = new StringBuilder();

                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence text, boolean last) {
                    part.append(text);
                    if (last) {
                      messages.add(part.toString());
                      part.setLength(0);
                    }
                    w.request(1);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS));
    return messages;
  }

  // ---- making a book beside another -------------------------------------------------------------

  @Test
  void aPlaceForAnotherBookHasNoBookNoFolderAndIsNotListed() throws Exception {
    oneBook();

    String id = makePlace();

    assertNotEquals(ID_A, id);
    assertEquals("NO_BOOK", state(id));
    assertFalse(Files.exists(folder(id)), "nothing is written for a place");
    assertUnlisted(id);
    assertEquals(ID_A, ok(get("/api/book/state", null)).required("id").asText());
    ok(get("/api/accounts", null));
    // As every route that reads the book, while there is none to read.
    assertError(rename(null, id, NAME_NEW), 423, "BOOK_LOCKED");
    ok(setupPlain(null, id));
    assertError(rename(null, id, NAME_NEW), 409, "NO_BOOK");
  }

  @Test
  void aBlankPlainBookIsListedOnceItHasItsNameAndBaseCurrency() throws Exception {
    oneBook();
    String id = makePlace();

    ok(setupPlain(null, id));

    assertUnlisted(id);
    assertTrue(Files.isRegularFile(file(id)));
    assertTrue(Files.exists(folder(id).resolve(MARKER)));
    assertError(rename(null, id, NAME_OTHER), 409, "NO_BOOK");
    assertEquals(ID_A, ok(get("/api/book/state", null)).required("id").asText());
    name(null, id, NAME_NEW);
    assertFinished(id, NAME_NEW);
    assertEquals(NAME_A, listedName(null, ID_A));
    assertError(get("/api/accounts", null), 400, "BOOK_NOT_NAMED");
    serve();
    assertFinished(id, NAME_NEW);
    ok(get("/api/accounts", id));
  }

  @Test
  void aNewBooksFolderIsOwnerOnly() throws Exception {
    assumeTrue(data.getFileSystem().supportedFileAttributeViews().contains("posix"));
    oneBook();
    String id = makePlace();

    ok(setupPlain(null, id));

    assertEquals(
        "rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder(id))));
  }

  @Test
  void aBlankEncryptedBookIsMadeBesideAnotherAndItsBackupMakesAThird() throws Exception {
    oneBook();
    String id = makePlace();
    setupEncrypted(id);
    assertUnlisted(id);
    assertTrue(Files.exists(folder(id).resolve(MARKER)));
    name(null, id, NAME_NEW);
    assertFinished(id, NAME_NEW);
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file(id))));

    String third = makePlace();
    ok(
        multipart(
            "/api/book/restore",
            third,
            backup(id, PASSWORD),
            "backupPassword",
            BACKUP_PASSWORD,
            "password",
            PASSWORD));

    assertFinished(third, NAME_NEW);
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file(third))));
    ok(get("/api/accounts", ID_A));
  }

  @Test
  void aMoneyImportMakesABookBesideAnother() throws Exception {
    oneBook();
    String id = makePlace();

    Resp r = importPlain(id);
    assertEquals(202, r.status(), r.body());
    awaitImported(id);

    assertFinished(id, NAME_NEW);
    assertTrue(ok(get("/api/accounts", id)).toString().contains("CANARY_ACCT_ONE"));
    assertFalse(ok(get("/api/accounts", ID_A)).toString().contains("CANARY_ACCT_ONE"));
  }

  @Test
  void aMoneyImportMakesAProtectedBookBesideAnother() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    oneBook();
    String id = makePlace();

    Resp r = importInto(id, "protection", "other", "bookPassword", PASSWORD);
    assertEquals(202, r.status(), r.body());
    awaitImported(id);

    assertFinished(id, NAME_NEW);
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file(id))));
  }

  @Test
  void aRestoredBackupMakesABookBesideAnotherWithTheBackupsName() throws Exception {
    oneBook();
    byte[] backup = backup(ID_A, null);
    renamed(ID_A, NAME_OTHER);
    String id = makePlace();

    ok(multipart("/api/book/restore", id, backup, "backupPassword", BACKUP_PASSWORD));

    assertFinished(id, NAME_A);
    assertEquals(NAME_OTHER, listedName(null, ID_A));
  }

  // ---- abandoned setups -------------------------------------------------------------------------

  @Test
  void cancellingAnUnfinishedBookClosesItAndRemovesItsFiles() throws Exception {
    oneBook();
    String untouched = makePlace();
    assertEquals(204, cancel(null, untouched).status());
    assertGone(untouched);

    String id = makePlace();
    ok(setupPlain(null, id));
    Resp r = cancel(null, id);
    assertEquals(204, r.status(), r.body());

    assertGone(id);
    assertUnlisted(id);
    assertError(cancel(null, id), 404, "NOT_FOUND");
    ok(get("/api/accounts", null));
  }

  @Test
  void cancelRefusesAnUnknownBookAndAFinishedOneWhichStaysAsItWas() throws Exception {
    oneBook();
    String id = finishedPlain(NAME_NEW);

    assertError(cancel(null, UNKNOWN_ID), 404, "NOT_FOUND");
    assertError(cancel(null, id), 409, "BOOK_EXISTS");
    assertError(cancel(null, ID_A), 409, "BOOK_EXISTS");

    assertFinished(id, NAME_NEW);
    ok(get("/api/accounts", id));
    assertTrue(Files.isRegularFile(fileA()));
  }

  @Test
  void theFirstBooksOwnPlaceCannotBeCancelled() throws Exception {
    serve();
    List<String> ids = listedIds(null);
    assertEquals(1, ids.size());

    assertError(cancel(null, ids.get(0)), 409, "NO_BOOK");

    assertEquals("NO_BOOK", state(ids.get(0)));
  }

  @Test
  void anotherPlaceDropsTheSamePersonsUnfinishedOneWithItsFiles() throws Exception {
    oneBook();
    String first = makePlace();
    ok(setupPlain(null, first));

    String second = makePlace();

    assertNotEquals(first, second);
    assertGone(first);
    assertEquals("NO_BOOK", state(second));
  }

  @Test
  void anImportMakingABookCannotBeDroppedOrCancelled() throws Exception {
    oneBook();
    String id = makePlace();
    gate = new CountDownLatch(1);
    assertEquals(202, importPlain(id).status());

    assertError(post("/api/books", null, null), 409, "BOOK_BUSY");
    assertError(cancel(null, id), 409, "BOOK_BUSY");
    assertUnlisted(id);

    gate.countDown();
    awaitImported(id);
    assertFinished(id, NAME_NEW);
  }

  @Test
  void anImportThatEndsAsTheServerStopsKeepsItsBook() throws Exception {
    oneBook();
    String id = makePlace();
    gate = new CountDownLatch(1);
    assertEquals(202, importPlain(id).status());

    CountDownLatch opens = gate;
    Thread.ofVirtual()
        .start(
            () -> {
              // Once the stop has begun; if it has not, the book is finished before it.
              try {
                Thread.sleep(300);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              opens.countDown();
            });
    serve();

    assertFinished(id, NAME_NEW);
    ok(get("/api/accounts", id));
  }

  @Test
  void aRestoreThatIsRefusedLeavesThePlaceForAnotherTry() throws Exception {
    oneBook();
    byte[] backup = backup(ID_A, null);
    String id = makePlace();

    assertError(
        multipart("/api/book/restore", id, backup, "backupPassword", "CANARY_WRONG_614"),
        401,
        "BACKUP_PASSWORD_WRONG");
    assertEquals("NO_BOOK", state(id));
    assertUnlisted(id);

    ok(multipart("/api/book/restore", id, backup, "backupPassword", BACKUP_PASSWORD));
    assertFinished(id, NAME_A);
  }

  @Test
  void aFileAlreadyAtTheNewBooksPlaceIsNeverReplacedOrRemoved() throws Exception {
    oneBook();
    String id = makePlace();
    Files.createDirectories(folder(id));
    String foreign = FOREIGN.repeat(10);
    Files.writeString(file(id), foreign);

    assertError(setupPlain(null, id), 409, "BOOK_EXISTS");
    assertEquals(foreign, Files.readString(file(id)));
    cancel(null, id);
    assertEquals(foreign, Files.readString(file(id)));
    serve();
    assertEquals(foreign, Files.readString(file(id)));
  }

  @Test
  void aFolderThatIsAlreadyThereIsNotTakenOver() throws Exception {
    oneBook();
    String id = makePlace();
    Files.createDirectory(folder(id));

    assertError(setupPlain(null, id), 500, "INTERNAL_ERROR");
    try (var files = Files.list(folder(id))) {
      assertEquals(0, files.count());
    }
    assertTrue(logBuffer.toString(UTF_8).contains("book.failed"), "the reason is logged");
    assertEquals(204, cancel(null, id).status());
    assertTrue(Files.isDirectory(folder(id)));
  }

  // ---- interrupted setups -----------------------------------------------------------------------

  /** Starts again with the book's files as they are now, as after a crash: no stop tidied them. */
  private void crashAndServe(String id) throws Exception {
    Path copy = Files.createDirectory(tmp.resolve("crashed"));
    try (var files = Files.newDirectoryStream(folder(id))) {
      for (Path f : files) {
        // An open book's lock file cannot be read on Windows, and holds nothing.
        if (!f.equals(BookLock.pathFor(file(id)))) {
          Files.copy(f, copy.resolve(f.getFileName()));
        }
      }
    }
    stop();
    assertFalse(Files.exists(folder(id)), "a stop deletes it too");
    Files.move(copy, folder(id));
    assertTrue(Files.exists(file(id)) && Files.exists(folder(id).resolve(MARKER)));
    serve();
  }

  @Test
  void aRestartRemovesAPlainBookLeftWithoutItsName() throws Exception {
    oneBook();
    String id = makePlace();
    ok(setupPlain(null, id));

    crashAndServe(id);

    assertGone(id);
    assertUnlisted(id);
    ok(get("/api/accounts", null));
  }

  @Test
  void aRestartRemovesAnEncryptedBookLeftWithoutItsName() throws Exception {
    oneBook();
    String id = makePlace();
    setupEncrypted(id);

    crashAndServe(id);

    assertGone(id);
    assertUnlisted(id);
  }

  @Test
  void aRestartRemovesAnUnlistedFolderThatHoldsOnlyAKeyFileOrNothingButTheMarker()
      throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    Files.createDirectories(folder(ID_B));
    Files.createFile(folder(ID_B).resolve(MARKER));
    Files.writeString(KeyFile.pathFor(file(ID_B)), "CANARY_KEY_FILE_614");
    Files.createDirectories(folder(ID_C));
    Files.createFile(folder(ID_C).resolve(MARKER));

    serve();

    assertGone(ID_B);
    assertGone(ID_C);
  }

  /** A folder as a crash during its setup leaves it, with a plain book without a name. */
  private void unfinished(String id) throws Exception {
    Files.createDirectories(folder(id));
    Files.createFile(folder(id).resolve(MARKER));
    Book.create(file(id), log).close();
  }

  @Test
  void aRestartRemovesOnlyFilesWithTheNamesASetupGivesThem() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    unfinished(ID_B);
    String stamp = "-20261227T010203004Z";
    List<String> made =
        List.of(
            "book.sqlite-wal",
            "book.sqlite-shm",
            "book.sqlite-journal",
            "book.sqlite.keys",
            "book.sqlite.keys.tmp",
            "book.sqlite.keys.new",
            "book.sqlite.keys.unsaved",
            "book.sqlite.keys.unused",
            "book.sqlite.keys.unused.2",
            "book.sqlite.rekey",
            "book.sqlite.rekey-wal",
            "book.sqlite.kept.tmp",
            "book.sqlite.replaced" + stamp,
            "book.sqlite.replaced" + stamp + ".keys");
    List<String> others =
        List.of(
            "book.sqlite.backup",
            "book.sqlite-notes",
            "book.sqlite.keys.old",
            "book.sqlite.replaced-old",
            "book.sqlite.set-aside" + stamp,
            "book.sqlite2");
    for (String name : made) {
      Files.writeString(folder(ID_B).resolve(name), "CANARY_MADE_614");
    }
    for (String name : others) {
      Files.writeString(folder(ID_B).resolve(name), "CANARY_KEEP_614");
    }

    serve();

    try (var files = Files.list(folder(ID_B))) {
      assertEquals(
          others.stream().sorted().toList(),
          files.map(p -> p.getFileName().toString()).sorted().toList());
    }
  }

  @Test
  void aRestartLeavesAnUnfinishedBookThatIsInUseUntilItIsNot() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    unfinished(ID_B);

    try (BookLock _ = BookLock.acquire(file(ID_B), log)) {
      serve();
      assertTrue(Files.isRegularFile(file(ID_B)));
      assertTrue(Files.exists(folder(ID_B).resolve(MARKER)));
      assertUnlisted(ID_B);
    }
    serve();

    assertGone(ID_B);
  }

  @Test
  void aRestartLeavesAnEmptyFolderWithoutTheMarker() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    Files.createDirectories(folder(ID_B));

    serve();

    assertTrue(Files.isDirectory(folder(ID_B)));
  }

  @Test
  void aListMadeAgainTakesInNoUnfinishedBook() throws Exception {
    plainBook(fileA(), NAME_A);
    unfinished(ID_B);
    plainBook(file(ID_C), NAME_OTHER);

    serve();

    assertGone(ID_B);
    assertFalse(listFile().contains(ID_B));
    assertTrue(listFile().contains(ID_C));
    assertTrue(Files.isRegularFile(file(ID_C)));
  }

  /** Leaves the folder as a crash just as the book was to be finished does. */
  private void finishing(String id) throws Exception {
    Files.move(folder(id).resolve(MARKER), folder(id).resolve(FINISHED));
  }

  @Test
  void aCrashJustBeforeABookIsFinishedLeavesNone() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    unfinished(ID_B);
    finishing(ID_B);
    unfinished(ID_C);
    finishing(ID_C);
    // As before a restore puts its book in place.
    Files.delete(file(ID_C));

    serve();

    assertGone(ID_B);
    assertGone(ID_C);
    assertEquals(List.of(ID_A), listedIds(null));
  }

  @Test
  void anEncryptedBookThatMayBeFinishedIsKept() throws Exception {
    mode = Mode.STANDALONE;
    oneBook();
    String id = makePlace();
    setupEncrypted(id);
    Path copy = Files.createDirectory(tmp.resolve("crashed"));
    try (var files = Files.newDirectoryStream(folder(id))) {
      for (Path f : files) {
        if (!f.equals(BookLock.pathFor(file(id)))) {
          Files.copy(f, copy.resolve(f.getFileName()));
        }
      }
    }
    stop();
    Files.move(copy, folder(id));
    finishing(id);

    serve();

    assertTrue(Files.isRegularFile(file(id)));
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file(id))));
    assertTrue(listFile().contains(id));
    assertFalse(Files.exists(folder(id).resolve(FINISHED)));
  }

  /** While it is there, no book in this folder can be noted as finished. */
  private Path blockFinishing(String id) throws Exception {
    return Files.createDirectories(folder(id).resolve(FINISHED).resolve("CANARY_IN_THE_WAY"));
  }

  @Test
  void aBookThatCannotBeNotedAsFinishedIsNotFinishedUntilItCan() throws Exception {
    oneBook();
    String id = makePlace();
    ok(setupPlain(null, id));
    Path inTheWay = blockFinishing(id);

    assertError(
        post("/api/book/new", id, json("name", NAME_NEW, "baseCurrency", "AUD")),
        500,
        "INTERNAL_ERROR");
    assertTrue(Files.exists(folder(id).resolve(MARKER)));
    assertUnlisted(id);

    unblock(inTheWay);
    name(null, id, NAME_NEW);
    assertFinished(id, NAME_NEW);
  }

  private void awaitImportFailed(String id) throws Exception {
    await(
        "the import to fail",
        () -> {
          try {
            String s = ok(get("/api/import", id)).at("/status/state").asText();
            assertNotEquals("DONE", s);
            return s.equals("FAILED");
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
  }

  @Test
  void anImportThatCannotNoteItsBookAsFinishedFailsAndCanBeRunAgain() throws Exception {
    oneBook();
    String id = makePlace();
    ok(setupPlain(null, id));
    Path inTheWay = blockFinishing(id);
    assertEquals(202, importInto(id).status());
    awaitImportFailed(id);
    assertTrue(Files.exists(folder(id).resolve(MARKER)));
    assertUnlisted(id);
    unblock(inTheWay);

    assertEquals(202, importInto(id).status());

    awaitImported(id);
    assertFinished(id, NAME_NEW);
  }

  @Test
  void aRestoreThatCannotNoteItsBookAsFinishedPutsNoneInPlace() throws Exception {
    oneBook();
    byte[] backup = backup(ID_A, null);
    String id = makePlace();
    // Refused, but it has made the folder.
    assertError(
        multipart("/api/book/restore", id, backup, "backupPassword", "CANARY_WRONG_614"),
        401,
        "BACKUP_PASSWORD_WRONG");
    Path inTheWay = blockFinishing(id);

    assertError(
        multipart("/api/book/restore", id, backup, "backupPassword", BACKUP_PASSWORD),
        500,
        "RESTORE_FAILED");
    assertFalse(Files.exists(file(id)));
    assertEquals("NO_BOOK", state(id));
    // An import that is to make the file is refused in the same way, and leaves none.
    importPlain(id);
    awaitImportFailed(id);
    assertFalse(Files.exists(file(id)));
    assertUnlisted(id);
    unblock(inTheWay);

    ok(multipart("/api/book/restore", id, backup, "backupPassword", BACKUP_PASSWORD));
    assertFinished(id, NAME_A);
  }

  /** While it is there, the list of books cannot be written: a full folder has its place. */
  private Path blockTheList() throws Exception {
    return Files.createDirectories(data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY"));
  }

  private static void unblock(Path inTheWay) throws Exception {
    Files.delete(inTheWay);
    Files.delete(inTheWay.getParent());
  }

  @Test
  void aBookFinishedWhileTheListCannotBeWrittenIsListedByTheNextStart() throws Exception {
    mode = Mode.STANDALONE;
    oneBook();
    String id = makePlace();
    ok(setupPlain(null, id));
    Path inTheWay = blockTheList();
    name(null, id, NAME_NEW);
    assertEquals(NAME_NEW, listedName(null, id));
    assertFalse(listFile().contains(id));
    assertFalse(Files.exists(folder(id).resolve(MARKER)));
    assertTrue(Files.exists(folder(id).resolve(FINISHED)));

    stop();
    assertTrue(Files.isRegularFile(file(id)));
    assertFalse(listFile().contains(id));
    unblock(inTheWay);
    serve();

    assertFinished(id, NAME_NEW);
    assertTrue(listFile().contains(id));
  }

  @Test
  void onAServerSuchABookIsForNobodyUntilTheCodeIsTyped() throws Exception {
    String[] c = aliceAndBob();
    String id = makePlace(c[0]);
    ok(setupPlain(c[0], id));
    Path inTheWay = blockTheList();
    name(c[0], id, NAME_NEW);
    stop();
    unblock(inTheWay);

    serve();

    String alice = session(post("/api/sign-in", null, json("name", ALICE, "password", ALICE_PW)));
    assertTrue(listFile().contains(id));
    assertFalse(listedIds(alice).contains(id));
    String code = Files.readString(data.resolve("books-code.txt")).strip();
    ok(send(alice, "POST", "/api/books/code", null, json("code", code)));
    assertEquals(NAME_NEW, listedName(alice, id));
  }

  @Test
  void theNextChangeOfABookWritesTheListThatCouldNotBe() throws Exception {
    oneBook();
    String id = makePlace();
    ok(setupPlain(null, id));
    Path inTheWay = blockTheList();
    name(null, id, NAME_NEW);
    assertTrue(Files.exists(folder(id).resolve(FINISHED)));
    unblock(inTheWay);

    renamed(id, NAME_OTHER);

    assertFinished(id, NAME_OTHER);
    assertTrue(listFile().contains(id));
  }

  @Test
  void aRestartOnlyTakesTheMarkerFromAListedBook() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(file(ID_B), NAME_OTHER);
    Files.createFile(folder(ID_B).resolve(MARKER));
    writeList(
        entry(ID_A, NAME_A, "book.sqlite"),
        entry(ID_B, NAME_OTHER, "books/" + ID_B + "/book.sqlite"));

    serve();

    assertFinished(ID_B, NAME_OTHER);
    ok(get("/api/accounts", ID_B));
  }

  @Test
  void aRestartLeavesUnmarkedBooksUnknownFilesAndLinkedFoldersAlone() throws Exception {
    plainBook(fileA(), NAME_A);
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    plainBook(file(ID_B), NAME_OTHER);
    plainBook(file(ID_C), NAME_NEW);
    Files.createFile(folder(ID_C).resolve(MARKER));
    Path unknown = Files.writeString(folder(ID_C).resolve("CANARY_UNKNOWN_614"), "CANARY_KEEP");
    Path outside = Files.createDirectory(tmp.resolve("CANARY_OUTSIDE_614"));
    plainBook(outside.resolve("book.sqlite"), NAME_NEW);
    Files.createFile(outside.resolve(MARKER));
    Files.createSymbolicLink(folder(UNKNOWN_ID), outside);

    serve();

    assertTrue(Files.isRegularFile(file(ID_B)));
    assertEquals("CANARY_KEEP", Files.readString(unknown));
    assertTrue(Files.isRegularFile(outside.resolve("book.sqlite")));
    assertTrue(Files.isRegularFile(outside.resolve(MARKER)));
    assertTrue(Files.isSymbolicLink(folder(UNKNOWN_ID)));
    assertEquals(List.of(ID_A), listedIds(null));
  }

  // ---- standalone -------------------------------------------------------------------------------

  @Test
  void standaloneClosesTheOpenBookForANewPlaceAndOpeningAnotherDropsIt() throws Exception {
    mode = Mode.STANDALONE;
    oneBook();
    List<String> window = connect(null, ID_A);

    String id = makePlace();

    assertEquals("CLOSED", state(ID_A));
    await("A's closing", () -> window.stream().anyMatch(m -> m.contains("\"CLOSED\"")));
    assertEquals("NO_BOOK", state(id));
    assertEquals(ID_A, ok(get("/api/book/state", null)).required("id").asText());
    ok(setupPlain(null, id));
    ok(post("/api/books/" + ID_A + "/open", null, null));
    assertGone(id);
    assertUnlisted(id);
    assertEquals("UNLOCKED", state(ID_A));
  }

  @Test
  void standaloneMakesAndListsAnotherBookAndARestartAfterAnUnfinishedOneOpensTheLastUsed()
      throws Exception {
    mode = Mode.STANDALONE;
    oneBook();
    String made = finishedPlain(NAME_NEW);
    assertFinished(made, NAME_NEW);
    ok(get("/api/accounts", made));
    String unfinished = makePlace();
    assertEquals("CLOSED", state(made));
    ok(setupPlain(null, unfinished));

    serve();

    assertGone(unfinished);
    assertEquals("UNLOCKED", state(made));
    assertEquals("CLOSED", state(ID_A));
  }

  @Test
  void standaloneRefusesANewPlaceWhileAnImportRunsInTheOpenBook() throws Exception {
    mode = Mode.STANDALONE;
    Book.create(fileA(), log).close();
    writeList(entry(ID_A, NAME_A, "book.sqlite"));
    serve();
    gate = new CountDownLatch(1);
    Resp r = importInto(ID_A);
    assertEquals(202, r.status(), r.body());

    assertError(post("/api/books", null, null), 409, "BOOK_BUSY");

    assertEquals("UNLOCKED", state(ID_A));
    gate.countDown();
    awaitImported(ID_A);
  }

  // ---- a server's people ------------------------------------------------------------------------

  private String session(Resp r) {
    assertEquals(200, r.status(), r.body());
    return r.headers().allValues("Set-Cookie").stream()
        .filter(c -> c.startsWith("mr_session_"))
        .findFirst()
        .orElseThrow()
        .split(";", 2)[0];
  }

  /** Book A, with Alice (the first account) on it and Bob on no book: {alice, bob}. */
  private String[] aliceAndBob() throws Exception {
    accounts = true;
    oneBook();
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    String alice =
        session(
            post(
                "/api/sign-in/first",
                null,
                json("code", code, "name", ALICE, "password", ALICE_PW)));
    ok(
        send(
            alice,
            "POST",
            "/api/users",
            null,
            json("name", BOB, "password", BOB_PW, "ownPassword", ALICE_PW)));
    String bob = session(post("/api/sign-in", null, json("name", BOB, "password", BOB_PW)));
    return new String[] {alice, bob};
  }

  private void assertNotFoundTo(String cookie, String id) throws Exception {
    assertError(send(cookie, "GET", "/api/book/state", id, null), 404, "NOT_FOUND");
    assertError(send(cookie, "GET", "/api/accounts", id, null), 404, "NOT_FOUND");
    assertError(setupPlain(cookie, id), 404, "NOT_FOUND");
    assertError(
        send(cookie, "POST", "/api/book/new", id, json("name", NAME_OTHER, "baseCurrency", "AUD")),
        404,
        "NOT_FOUND");
    assertError(rename(cookie, id, NAME_OTHER), 404, "NOT_FOUND");
    assertError(cancel(cookie, id), 404, "NOT_FOUND");
    assertError(send(cookie, "GET", "/api/books/" + id + "/people", null, null), 404, "NOT_FOUND");
    assertThrows(ExecutionException.class, () -> connect(cookie, id));
    assertFalse(listedIds(cookie).contains(id));
  }

  @Test
  void onlyItsMakerMayUseANewBookAndIsTheOnlyPersonOnIt() throws Exception {
    String[] c = aliceAndBob();
    String id = makePlace(c[0]);
    assertNotFoundTo(c[1], id);
    ok(setupPlain(c[0], id));
    assertNotFoundTo(c[1], id);
    assertFalse(listedIds(c[0]).contains(id), "not even its maker sees it yet");

    name(c[0], id, NAME_NEW);

    assertNotFoundTo(c[1], id);
    assertEquals(NAME_NEW, listedName(c[0], id));
    JsonNode people =
        ok(send(c[0], "GET", "/api/books/" + id + "/people", null, null)).required("people");
    assertEquals(1, people.size());
    assertEquals(ALICE, people.get(0).required("name").asText());
  }

  @Test
  void theUnfinishedBookOfARemovedAccountGoesWithIt() throws Exception {
    String[] c = aliceAndBob();
    String bobs = makePlace(c[1]);
    ok(setupPlain(c[1], bobs));
    assertTrue(Files.isRegularFile(file(bobs)));
    String bobsId = null;
    for (JsonNode u : ok(send(c[0], "GET", "/api/users", null, null)).required("users")) {
      if (u.required("name").asText().equals(BOB)) {
        bobsId = u.required("id").asText();
      }
    }

    ok(send(c[0], "POST", "/api/users/remove", null, json("id", bobsId, "ownPassword", ALICE_PW)));

    assertFalse(Files.exists(folder(bobs)));
  }

  @Test
  void someoneWhoseAccountIsBeingRemovedGetsNoPlaceForABook() throws Exception {
    oneBook();
    String person = "CANARY_PERSON_614";
    String before = books.add(person);
    madeIds.add(before);
    int served = books.holders().size();

    assertEquals(served, books.bar(person).size(), "their book is among those to change");
    ApiException refused = assertThrows(ApiException.class, () -> books.add(person));
    assertEquals(404, refused.status());
    assertEquals(served - 1, books.holders().size(), "nor is the one before kept");

    books.unbar(person);
    madeIds.add(books.add(person));
    assertEquals(served, books.holders().size());
  }

  @Test
  void twoPeoplesUnfinishedBooksDoNotDisturbEachOther() throws Exception {
    String[] c = aliceAndBob();
    String alices = makePlace(c[0]);
    ok(setupPlain(c[0], alices));

    String bobs = makePlace(c[1]);
    ok(setupPlain(c[1], bobs));

    assertTrue(Files.isRegularFile(file(alices)));
    assertNotFoundTo(c[0], bobs);
    name(c[0], alices, NAME_NEW);
    name(c[1], bobs, NAME_OTHER);
    assertEquals(NAME_NEW, listedName(c[0], alices));
    assertEquals(List.of(bobs), listedIds(c[1]));
    assertEquals(NAME_OTHER, listedName(c[1], bobs));
  }

  @Test
  void anyoneOnABooksListMayRenameItAndNobodyElse() throws Exception {
    String[] c = aliceAndBob();
    assertError(rename(c[1], ID_A, NAME_OTHER), 404, "NOT_FOUND");
    assertEquals(NAME_A, listedName(c[0], ID_A));
    String bobsId = null;
    for (JsonNode p :
        ok(send(c[0], "GET", "/api/books/" + ID_A + "/people", null, null)).required("others")) {
      bobsId = p.required("id").asText();
    }
    ok(
        send(
            c[0],
            "POST",
            "/api/books/" + ID_A + "/people",
            null,
            json("id", bobsId, "ownPassword", ALICE_PW)));

    assertEquals(204, rename(c[1], ID_A, NAME_OTHER).status());

    assertEquals(NAME_OTHER, listedName(c[0], ID_A));
  }

  // ---- renaming ---------------------------------------------------------------------------------

  @Test
  void renamingABookChangesTheListTellsItsWindowsAndSurvivesARestart() throws Exception {
    oneBook();
    List<String> window = connect(null, ID_A);

    renamed(ID_A, "  " + NAME_OTHER + " \t ");

    assertEquals(NAME_OTHER, listedName(null, ID_A));
    assertTrue(listFile().contains("\"" + NAME_OTHER + "\""), "stripped, in books.json");
    assertFalse(listFile().contains(NAME_A));
    await("the window to hear of it", () -> window.stream().anyMatch(m -> isBookUpdate(m)));
    serve();
    assertEquals(NAME_OTHER, listedName(null, ID_A));
    stop();
    try (Book book = Book.open(fileA(), log)) {
      assertEquals(NAME_OTHER, book.dsl().fetchValue("select name from book"));
    }
  }

  private static boolean isBookUpdate(String message) {
    try {
      JsonNode m = JSON.readTree(message);
      return m.path("type").asText().equals("change")
          && m.path("entity").asText().equals("book")
          && m.path("action").asText().equals("updated");
    } catch (IOException e) {
      throw new AssertionError("a message that is not JSON", e);
    }
  }

  @Test
  void aNameOfAHundredCodePointsIsTakenAndABlankOrLongerOneRefused() throws Exception {
    oneBook();
    for (String bad : List.of("", " \t ", "N".repeat(101), "\uD83D\uDCD8".repeat(101))) {
      Resp r = rename(null, ID_A, bad);
      assertError(r, 400, "BAD_REQUEST");
      assertEquals("name", r.json().at("/params/field").asText());
    }
    assertEquals(NAME_A, listedName(null, ID_A));

    // Two chars each, so a hundred of them are two hundred chars long.
    String hundred = "\uD83D\uDCD8".repeat(100);
    renamed(ID_A, "  " + hundred + "  ");

    assertEquals(hundred, listedName(null, ID_A));
  }

  @Test
  void aLockedBookCannotBeRenamed() throws Exception {
    oneBook();
    String id = makePlace();
    setupEncrypted(id);
    name(null, id, NAME_NEW);
    ok(post("/api/book/lock", id, null));

    assertError(rename(null, id, NAME_OTHER), 423, "BOOK_LOCKED");

    assertEquals(NAME_NEW, listedName(null, id));
  }

  @Test
  void aRestoreOverAnOpenBookThatBringsAnotherNameChangesTheList() throws Exception {
    oneBook();
    byte[] backup = backup(ID_A, null);
    renamed(ID_A, NAME_OTHER);

    ok(
        multipart(
            "/api/book/restore",
            ID_A,
            backup,
            "backupPassword",
            BACKUP_PASSWORD,
            "confirmReplace",
            "true"));

    assertEquals(NAME_A, listedName(null, ID_A));
    assertTrue(listFile().contains(NAME_A));
    assertFalse(listFile().contains(NAME_OTHER));
  }
}
