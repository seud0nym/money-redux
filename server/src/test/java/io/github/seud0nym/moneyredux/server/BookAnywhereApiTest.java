package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import io.github.seud0nym.moneyredux.server.standalone.FileDialog;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Making a book in a chosen folder and opening one from anywhere on the PC (issue #617). Synthetic
 * books, canary names: no name, id, password, folder or file name may reach a log or an error.
 */
class BookAnywhereApiTest {

  private static final String BOOK = "CANARY_BOOKNAME_";
  private static final String NAME_A = BOOK + "ALPHA_617";
  private static final String NAME_B = BOOK + "BRAVO_617";
  private static final String NAME_NEW = BOOK + "NEW_617";
  private static final String PASSWORD = "CANARY_PASSWORD_617";
  private static final String ID_A = "01900000-0000-7000-8000-00000000000a";
  private static final String ID_B = "01900000-0000-7000-8000-00000000000b";
  private static final String UNKNOWN_ID = "01900000-0000-7000-8000-0000000000ff";
  private static final String HEADER = "X-MoneyRedux-Book";
  private static final String MARKER = "setup-unfinished";
  private static final String FINISHED = "setup-finished";
  private static final String MADE = "Money Redux";
  private static final String FILE_NAME = "CANARY_FILE_617.sqlite";
  private static final String NOT_A_BOOK = "CANARY_NOT_A_BOOK_617 ";
  private static final String KEPT = "CANARY_KEPT_617.txt";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> madeIds = new ArrayList<>(List.of(ID_A, ID_B, UNKNOWN_ID));
  private final FakeDialog dialog = new FakeDialog();
  private Mode mode = Mode.STANDALONE;

  /** Whether the books are given the fake dialog. */
  private boolean withDialog = true;

  private Path data;
  private Path elsewhere;
  private Guard guard;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  private record Resp(int status, String body) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }
  }

  /** The system's file dialog: answers what the test sets, once it is let. */
  private static final class FakeDialog implements FileDialog {
    private volatile Path answer;
    private volatile boolean fails;
    private volatile CountDownLatch hold = new CountDownLatch(0);
    private volatile Kind asked;
    private volatile Runnable beforeWindow = () -> {};
    private volatile boolean window;
    private final AtomicInteger shown = new AtomicInteger();

    @Override
    public Path ask(Kind kind) throws IOException {
      asked = kind;
      shown.incrementAndGet();
      beforeWindow.run();
      window = true;
      try {
        if (!hold.await(20, TimeUnit.SECONDS)) {
          throw new IOException("the dialog was never answered");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return null;
      }
      if (fails) {
        // A message such as a real one could be: it must reach no log.
        throw new IOException("CANARY_DIALOG_FAILURE_617 " + answer);
      }
      return answer;
    }

    @Override
    public void dismiss() {
      if (window) {
        hold.countDown();
      }
    }
  }

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectory(tmp.resolve("CANARY_DATA_DIR_617"));
    elsewhere = Files.createDirectory(tmp.resolve("CANARY_ELSEWHERE_617"));
  }

  @AfterEach
  void stopAndCheckTheLog() throws Exception {
    stop();
    String logged = logBuffer.toString(UTF_8).toLowerCase(Locale.ROOT);
    assertFalse(logged.contains("canary"), "a name, password or path in the log");
    assertFalse(logged.contains(tmp.getFileName().toString().toLowerCase(Locale.ROOT)));
    for (String id : madeIds) {
      assertFalse(logged.contains(id), "a book's or choice's id in the log");
    }
  }

  // ---- the server -------------------------------------------------------------------------------

  private void stop() throws Exception {
    dialog.hold.countDown();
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
    books = Books.start(c, log, Locale.forLanguageTag("en-AU"), () -> new UnlockThrottle(() -> 0L));
    if (withDialog) {
      books.askWith(dialog);
    }
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    app =
        SignedInServer.create(c, log, tracker, guard, books, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  // ---- files and the list -----------------------------------------------------------------------

  private Path fileA() {
    return data.resolve("book.sqlite");
  }

  private Path fileB() {
    return data.resolve("books").resolve(ID_B).resolve("book.sqlite");
  }

  private void plainBook(Path file, String name) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book book = Book.create(file, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
  }

  private void encryptedBook(Path file, String name, boolean withKeyFile) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(file, key, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
    if (withKeyFile) {
      KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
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

  private String listText() throws Exception {
    return Files.readString(data.resolve("books.json"));
  }

  private JsonNode listFile() throws Exception {
    return JSON.readTree(listText());
  }

  /** The place books.json has for a book; null if it does not list it. */
  private Path placeOf(String id) throws Exception {
    for (JsonNode b : listFile().required("books")) {
      if (b.required("id").asText().equals(id)) {
        return Path.of(b.required("place").asText());
      }
    }
    return null;
  }

  private static void assertSame(Path expected, Path actual) throws Exception {
    assertTrue(actual.isAbsolute(), "not an absolute path");
    assertTrue(Files.isSameFile(expected, actual), "another file or folder");
  }

  private static List<String> namesIn(Path folder) throws Exception {
    try (var files = Files.list(folder)) {
      return files.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  // ---- http -------------------------------------------------------------------------------------

  private Resp send(String method, String path, String book, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .timeout(Duration.ofSeconds(20));
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    if (book != null) {
      b.header(HEADER, book);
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
    boolean list = method.equals("GET") && path.equals("/api/books");
    // Only the list, and what became of a choice, may show a folder.
    if (!list && !(method.equals("GET") && path.startsWith("/api/file-choices/"))) {
      assertFalse(r.body().contains(tmp.getFileName().toString()), "a path in an answer");
    }
    if (!list) {
      assertFalse(r.body().contains(BOOK), "a book's name in an answer");
    }
    return new Resp(r.statusCode(), r.body());
  }

  private Resp get(String path, String book) throws Exception {
    return send("GET", path, book, null);
  }

  private Resp post(String path, String book, String body) throws Exception {
    return send("POST", path, book, body);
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
      assertFalse(r.body().contains(id), "an id in an error");
    }
  }

  private JsonNode listed() throws Exception {
    return ok(get("/api/books", null));
  }

  private JsonNode listedBook(String id) throws Exception {
    for (JsonNode b : listed().required("books")) {
      if (b.required("id").asText().equals(id)) {
        return b;
      }
    }
    return null;
  }

  private List<String> listedIds() throws Exception {
    List<String> out = new ArrayList<>();
    listed().required("books").forEach(b -> out.add(b.required("id").asText()));
    return out;
  }

  private String state(String id) throws Exception {
    return ok(get("/api/book/state", id)).required("state").asText();
  }

  // ---- choosing ---------------------------------------------------------------------------------

  private Resp ask(String kind) throws Exception {
    return post("/api/file-choices", null, JSON.createObjectNode().put("kind", kind).toString());
  }

  private String begin(String kind) throws Exception {
    Resp r = ask(kind);
    assertEquals(201, r.status(), r.body());
    String id = r.json().required("id").asText();
    if (id.length() >= 16) {
      madeIds.add(id);
    }
    return id;
  }

  private JsonNode answered(String choice) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (true) {
      JsonNode now = ok(get("/api/file-choices/" + choice, null));
      assertEquals(choice, now.required("id").asText());
      if (!now.required("state").asText().equals("ASKING")) {
        return now;
      }
      assertTrue(System.nanoTime() < deadline, "timed out waiting for the dialog");
      Thread.sleep(20);
    }
  }

  /** The id of a choice of this file or folder. */
  private String choose(String kind, Path answer) throws Exception {
    dialog.answer = answer;
    String id = begin(kind);
    assertEquals("CHOSEN", answered(id).required("state").asText());
    return id;
  }

  private static String choiceBody(String choice) {
    return JSON.createObjectNode().put("choice", choice).toString();
  }

  private Resp fromFile(String choice) throws Exception {
    return post("/api/books/from-file", null, choiceBody(choice));
  }

  private Resp fromFileWithoutKeyFile(String choice, boolean without) throws Exception {
    return post(
        "/api/books/from-file",
        null,
        JSON.createObjectNode().put("choice", choice).put("withoutKeyFile", without).toString());
  }

  private Resp inFolder(String choice) throws Exception {
    return post("/api/books/in-folder", null, choiceBody(choice));
  }

  private Resp found(String id, String choice) throws Exception {
    return post("/api/books/" + id + "/found", null, choiceBody(choice));
  }

  private String opened(Resp r) throws Exception {
    String id = ok(r).required("id").asText();
    madeIds.add(id);
    return id;
  }

  /** Refused, with the open book, the list and the chosen file as they were. */
  private String assertRefused(Path file, String code) throws Exception {
    byte[] before = Files.readAllBytes(file);
    String list = listText();
    String choice = choose("BOOK", file);

    assertError(fromFile(choice), 409, code);

    assertArrayEquals(before, Files.readAllBytes(file), "the chosen file changed");
    assertEquals(list, listText(), "the list changed");
    assertEquals("UNLOCKED", state(ID_A));
    return choice;
  }

  private void assertNotABook(Path file) throws Exception {
    assertRefused(file, "BOOK_FILE_NOT_A_BOOK");
    assertFalse(Files.exists(BookLock.pathFor(file)), "a lock file beside what is no book");
  }

  // ---- making a book in a chosen folder ---------------------------------------------------------

  private String placeIn(Path folder) throws Exception {
    Resp r = inFolder(choose("FOLDER", folder));
    assertEquals(201, r.status(), r.body());
    String id = r.json().required("id").asText();
    madeIds.add(id);
    return id;
  }

  private void setupPlain(String id) throws Exception {
    ok(post("/api/book/setup/plain", id, "{\"confirmNotEncrypted\":true}"));
  }

  private void name(String id) throws Exception {
    ok(
        post(
            "/api/book/new",
            id,
            JSON.createObjectNode().put("name", NAME_NEW).put("baseCurrency", "AUD").toString()));
  }

  // ---- the dialog -------------------------------------------------------------------------------

  @Test
  void aChosenBookFileAnswersItsFolderAndNeverItsName() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);
    dialog.answer = file;

    String id = begin("BOOK");
    JsonNode choice = answered(id);

    assertEquals(FileDialog.Kind.BOOK, dialog.asked);
    assertEquals("CHOSEN", choice.required("state").asText());
    assertSame(elsewhere, Path.of(choice.required("folder").asText()));
    assertTrue(choice.required("risk").isNull());
    assertFalse(choice.toString().contains(FILE_NAME), "the file's name in an answer");
  }

  @Test
  void aCancelledOrFailedDialogGivesNoFolderAndItsChoiceOpensNothing() throws Exception {
    oneBook();
    dialog.answer = null;
    String cancelled = begin("FOLDER");
    JsonNode answer = answered(cancelled);
    assertEquals(FileDialog.Kind.FOLDER, dialog.asked);
    assertEquals("CANCELLED", answer.required("state").asText());
    assertTrue(answer.required("folder").isNull());
    assertError(inFolder(cancelled), 409, "FILE_CHOICE_GONE");

    dialog.answer = elsewhere;
    dialog.fails = true;
    String failed = begin("FOLDER");
    answer = answered(failed);
    assertEquals("FAILED", answer.required("state").asText());
    assertTrue(answer.required("folder").isNull());
    assertError(inFolder(failed), 409, "FILE_CHOICE_GONE");
    assertEquals("UNLOCKED", state(ID_A));
  }

  @Test
  void withoutADialogAskingEndsInFailed() throws Exception {
    withDialog = false;
    oneBook();

    assertEquals("FAILED", answered(begin("BOOK")).required("state").asText());
    assertEquals(0, dialog.shown.get());
  }

  @Test
  void onlyOneDialogIsOpenAtATime() throws Exception {
    oneBook();
    dialog.hold = new CountDownLatch(1);
    dialog.answer = elsewhere;
    String first = begin("FOLDER");
    assertEquals("ASKING", ok(get("/api/file-choices/" + first, null)).required("state").asText());

    assertError(ask("BOOK"), 409, "FILE_DIALOG_OPEN");
    assertError(inFolder(first), 409, "FILE_CHOICE_GONE");

    dialog.hold.countDown();
    assertEquals("CHOSEN", answered(first).required("state").asText());
    assertEquals(1, dialog.shown.get());
    String second = begin("FOLDER");
    assertEquals("CHOSEN", answered(second).required("state").asText());
    assertNotEquals(first, second);
    assertError(get("/api/file-choices/" + first, null), 404, "NOT_FOUND");
  }

  @Test
  void aDialogThatIsStillOpenCanBeClosedFromTheApp() throws Exception {
    oneBook();
    dialog.hold = new CountDownLatch(1);
    dialog.answer = null;
    String id = begin("BOOK");

    assertEquals(204, post("/api/file-choices/" + id + "/cancel", null, null).status());

    assertEquals("CANCELLED", answered(id).required("state").asText());
    assertEquals(204, post("/api/file-choices/" + id + "/cancel", null, null).status());
    assertError(post("/api/file-choices/" + UNKNOWN_ID + "/cancel", null, null), 404, "NOT_FOUND");
  }

  @Test
  void aDialogThatIsOnlyOnItsWayIsClosedToo() throws Exception {
    oneBook();
    dialog.hold = new CountDownLatch(1);
    dialog.answer = elsewhere;
    CountDownLatch begun = new CountDownLatch(1);
    dialog.beforeWindow =
        () -> {
          begun.countDown();
          LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(500));
        };
    String id = begin("FOLDER");
    assertTrue(begun.await(10, TimeUnit.SECONDS));

    assertEquals(204, post("/api/file-choices/" + id + "/cancel", null, null).status());

    JsonNode answer = answered(id);
    assertEquals("CANCELLED", answer.required("state").asText());
    assertTrue(answer.required("folder").isNull());
  }

  @Test
  void oneChoiceBeginsOneBookWhenItIsUsedTwiceAtOnce() throws Exception {
    oneBook();
    String choice = choose("FOLDER", elsewhere);
    List<Resp> answers;
    try (var threads = Executors.newFixedThreadPool(4)) {
      Callable<Resp> use = () -> inFolder(choice);
      answers =
          threads.invokeAll(Collections.nCopies(4, use)).stream().map(Future::resultNow).toList();
    }

    assertEquals(List.of(201, 409, 409, 409), answers.stream().map(Resp::status).sorted().toList());
    for (Resp r : answers) {
      if (r.status() == 201) {
        assertEquals("NO_BOOK", state(r.json().required("id").asText()));
      } else {
        assertError(r, 409, "FILE_CHOICE_GONE");
      }
    }
  }

  @Test
  void anUnknownKindOrChoiceIsRefused() throws Exception {
    oneBook();

    assertError(ask("DRIVE"), 400, "BAD_REQUEST");
    assertError(get("/api/file-choices/" + UNKNOWN_ID, null), 404, "NOT_FOUND");
    assertError(fromFile(UNKNOWN_ID), 409, "FILE_CHOICE_GONE");
    assertError(inFolder(UNKNOWN_ID), 409, "FILE_CHOICE_GONE");
    assertEquals(0, dialog.shown.get());
  }

  @Test
  void aFolderThatACloudServiceSyncsIsWarnedOf() throws Exception {
    oneBook();
    for (String service :
        List.of("Dropbox", "OneDrive", "OneDrive - CANARY_ORG_617", "Google Drive", "Nextcloud")) {
      Path folder = Files.createDirectories(elsewhere.resolve(service).resolve("CANARY_SUB_617"));
      JsonNode choice = answered(choose("FOLDER", folder));
      assertEquals("SYNCED", choice.required("risk").asText(), "a synced folder");
      assertSame(folder, Path.of(choice.required("folder").asText()));
    }
    assertTrue(answered(choose("FOLDER", elsewhere)).required("risk").isNull());
  }

  @Test
  void aServerShowsNoDialogAndHasNoneOfTheRoutes() throws Exception {
    mode = Mode.SERVER;
    oneBook();

    assertError(ask("BOOK"), 404, "NOT_FOUND");
    assertError(ask("FOLDER"), 404, "NOT_FOUND");
    assertError(get("/api/file-choices/" + UNKNOWN_ID, null), 404, "NOT_FOUND");
    assertError(fromFile(UNKNOWN_ID), 404, "NOT_FOUND");
    assertError(inFolder(UNKNOWN_ID), 404, "NOT_FOUND");
    assertError(found(ID_A, UNKNOWN_ID), 404, "NOT_FOUND");

    assertEquals(0, dialog.shown.get());
    assertTrue(listedBook(ID_A).required("folder").isNull());
    assertTrue(listed().required("newBookFolder").isNull());
  }

  // ---- opening a book from anywhere -------------------------------------------------------------

  @Test
  void aBookFromAnotherFolderIsListedOpenedAndKeptOverARestart() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);
    assertTrue(listedBook(ID_A).required("folder").isNull());
    String choice = choose("BOOK", file);

    String id = opened(fromFile(choice));

    assertNotEquals(ID_A, id);
    assertEquals("UNLOCKED", state(id));
    assertEquals("OPEN", listedBook(id).required("state").asText());
    assertEquals(NAME_B, listedBook(id).required("name").asText());
    assertSame(elsewhere, Path.of(listedBook(id).required("folder").asText()));
    assertEquals("CLOSED", listedBook(ID_A).required("state").asText());
    assertSame(file, placeOf(id));
    ok(get("/api/accounts", id));
    assertError(fromFile(choice), 409, "FILE_CHOICE_GONE");
    serve();
    assertEquals(List.of(ID_A, id), listedIds());
    assertEquals("UNLOCKED", state(id));
  }

  @Test
  void choosingABookThatIsListedOpensItWithoutASecondEntry() throws Exception {
    plainBook(fileA(), NAME_A);
    plainBook(fileB(), NAME_B);
    writeList(
        entry(ID_A, NAME_A, "book.sqlite"), entry(ID_B, NAME_B, "books/" + ID_B + "/book.sqlite"));
    serve();

    assertEquals(ID_B, opened(fromFile(choose("BOOK", fileB()))));
    assertEquals("UNLOCKED", state(ID_B));
    assertEquals(ID_B, opened(fromFile(choose("BOOK", fileB()))));
    assertEquals(ID_A, opened(fromFile(choose("BOOK", fileA()))));

    assertEquals("UNLOCKED", state(ID_A));
    assertEquals(List.of(ID_A, ID_B), listedIds());
    assertEquals(2, listFile().required("books").size());
  }

  @Test
  void theDefaultBookTakenOffTheListCanBeOpenedAgain() throws Exception {
    oneBook();
    assertEquals(204, post("/api/books/" + ID_A + "/forget", null, null).status());
    assertFalse(listedIds().contains(ID_A));

    String id = opened(fromFile(choose("BOOK", fileA())));

    assertEquals("UNLOCKED", state(id));
    serve();
    assertEquals(List.of(id), listedIds());
    assertTrue(listedBook(id).required("folder").isNull());
  }

  @Test
  void aTextFileIsRefusedAndNotChanged() throws Exception {
    oneBook();
    Path file = Files.writeString(elsewhere.resolve(FILE_NAME), NOT_A_BOOK.repeat(10));

    assertNotABook(file);
  }

  @Test
  void anotherAppsDatabaseIsRefusedAndNotChanged() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
        Statement s = c.createStatement()) {
      s.execute("create table canary_other_app (canary_value text)");
      s.execute("insert into canary_other_app values ('CANARY_OTHER_APP_617')");
    }

    assertNotABook(file);
  }

  @Test
  void aDamagedFileIsRefusedAndNotChanged() throws Exception {
    oneBook();
    byte[] bytes = new byte[4096];
    Arrays.fill(bytes, (byte) 0x5a);
    byte[] header = "SQLite format 3\0".getBytes(UTF_8);
    System.arraycopy(header, 0, bytes, 0, header.length);
    Path file = Files.write(elsewhere.resolve(FILE_NAME), bytes);

    assertNotABook(file);
  }

  /** SQLite deletes a log as it closes the book, and its size can be that of an encrypted book. */
  @ParameterizedTest
  @ValueSource(strings = {"-wal", "-shm", "-journal", ".keys", ".keys.new", ".in-use"})
  void aFileThatGoesWithABookIsNotOpenedAsOne(String suffix) throws Exception {
    oneBook();
    byte[] random = new byte[4096];
    new Random(617).nextBytes(random);
    Path file = Files.write(elsewhere.resolve(FILE_NAME + suffix), random);

    String choice = assertRefused(file, "PLACE_RESERVED");
    assertError(fromFileWithoutKeyFile(choice, true), 409, "PLACE_RESERVED");
  }

  /** It can have the size of an encrypted book, and is never to be written to. */
  @ParameterizedTest
  @CsvSource({
    "CANARY_MONEY_617.mny,MSISAM Database",
    "CANARY_MONEY_617.sqlite,MSISAM Database",
    "CANARY_MONEY_617.sqlite,Standard Jet DB",
    "CANARY_MONEY_617.MBF,CANARY_OTHER_617",
  })
  void aMoneyFileIsRefusedAlsoWithoutAKeyFile(String name, String header) throws Exception {
    oneBook();
    byte[] bytes = Arrays.copyOf(("\0\1\0\0" + header).getBytes(ISO_8859_1), 4096);
    Path file = Files.write(elsewhere.resolve(name), bytes);

    assertNotABook(file);
    assertError(fromFileWithoutKeyFile(choose("BOOK", file), true), 409, "BOOK_FILE_NOT_A_BOOK");
    assertArrayEquals(bytes, Files.readAllBytes(file));
  }

  @Test
  void aRefusedChoiceCanBeUsedAgain() throws Exception {
    oneBook();
    Path file = Files.writeString(elsewhere.resolve(FILE_NAME), NOT_A_BOOK);
    String choice = assertRefused(file, "BOOK_FILE_NOT_A_BOOK");
    Files.delete(file);
    plainBook(file, NAME_B);

    String id = opened(fromFile(choice));

    assertEquals("UNLOCKED", state(id));
  }

  @Test
  void anEncryptedBookWithItsKeyFileIsOpenedLocked() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    encryptedBook(file, NAME_B, true);

    String id = opened(fromFile(choose("BOOK", file)));

    assertEquals("LOCKED", state(id));
    ok(post("/api/book/unlock", id, JSON.createObjectNode().put("password", PASSWORD).toString()));
    assertEquals("UNLOCKED", state(id));
  }

  @Test
  void aBookWithoutItsKeyFileIsOpenedOnlyWhenAskedFor() throws Exception {
    oneBook();
    byte[] random = new byte[4096];
    new Random(617).nextBytes(random);
    Path file = Files.write(elsewhere.resolve(FILE_NAME), random);
    String choice = assertRefused(file, "BOOK_FILE_NO_KEYS");
    assertError(fromFileWithoutKeyFile(choice, false), 409, "BOOK_FILE_NO_KEYS");

    String id = opened(fromFileWithoutKeyFile(choice, true));

    assertEquals("LOCKED", state(id));
    assertArrayEquals(random, Files.readAllBytes(file));
    assertFalse(Files.exists(KeyFile.pathFor(file)));
  }

  @Test
  void aBookAnotherAppHasOpenIsRefusedUntilItIsClosed() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);
    String choice;
    try (BookLock _ = BookLock.acquire(file, log)) {
      choice = assertRefused(file, "BOOK_FILE_IN_USE");
    }

    String id = opened(fromFile(choice));

    assertEquals("UNLOCKED", state(id));
  }

  @Test
  void aFileThatMayNotBeReadIsRefused() throws Exception {
    assumeTrue(data.getFileSystem().supportedFileAttributeViews().contains("posix"));
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);
    String list = listText();
    String choice = choose("BOOK", file);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
    try {
      assumeTrue(!Files.isReadable(file), "run as a user who may read anything");

      assertError(fromFile(choice), 409, "BOOK_FILE_UNREADABLE");

      assertEquals(list, listText());
      assertEquals("UNLOCKED", state(ID_A));
    } finally {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
  }

  @Test
  void aChoiceOfTheWrongKindIsGone() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);

    assertError(fromFile(choose("FOLDER", elsewhere)), 409, "FILE_CHOICE_GONE");
    assertError(inFolder(choose("BOOK", file)), 409, "FILE_CHOICE_GONE");

    assertEquals(List.of(ID_A), listedIds());
    assertEquals("UNLOCKED", state(ID_A));
  }

  @Test
  void aFileTheAppItselfMayDeleteIsNotOpenedAsABook() throws Exception {
    oneBook();
    Path source = elsewhere.resolve(FILE_NAME);
    plainBook(source, NAME_B);
    Path replaced = elsewhere.resolve("book.sqlite.replaced-20260101T000000000Z");
    Files.copy(source, replaced);
    Path unfinished = Files.createDirectory(elsewhere.resolve("CANARY_UNFINISHED_617"));
    Files.createFile(unfinished.resolve(MARKER));
    Files.copy(source, unfinished.resolve(FILE_NAME));
    Path temp = Files.createDirectories(data.resolve("import-tmp"));
    Files.copy(source, temp.resolve(FILE_NAME));

    assertRefused(replaced, "PLACE_RESERVED");
    assertRefused(unfinished.resolve(FILE_NAME), "PLACE_RESERVED");
    assertRefused(temp.resolve(FILE_NAME), "PLACE_RESERVED");
    for (Path file : List.of(replaced, unfinished.resolve(FILE_NAME), temp.resolve(FILE_NAME))) {
      Path link = elsewhere.resolve("CANARY_LINK_617.sqlite");
      Files.deleteIfExists(link);
      if (canLink(link, file)) {
        assertRefused(link, "PLACE_RESERVED");
      }
    }
  }

  /** Windows lets only some accounts make one. */
  private static boolean canLink(Path link, Path file) {
    try {
      Files.createSymbolicLink(link, file);
      return true;
    } catch (IOException | UnsupportedOperationException e) {
      return false;
    }
  }

  // ---- a new book in a chosen folder ------------------------------------------------------------

  @Test
  void aNewBookIsMadeInItsOwnFolderInTheChosenOne() throws Exception {
    oneBook();
    Files.writeString(elsewhere.resolve(KEPT), "CANARY_CONTENT_617");

    String id = placeIn(elsewhere);

    assertEquals("NO_BOOK", state(id));
    assertEquals(List.of(KEPT), namesIn(elsewhere), "made before setup");
    Path newFolder = Path.of(listed().required("newBookFolder").asText());
    assertEquals(MADE, newFolder.getFileName().toString());
    assertSame(elsewhere, newFolder.getParent());

    setupPlain(id);
    Path made = elsewhere.resolve(MADE);
    assertTrue(Files.isRegularFile(made.resolve("book.sqlite")));
    assertTrue(Files.exists(made.resolve(MARKER)));
    assertEquals(1, listFile().required("making").size());
    JsonNode making = listFile().required("making").get(0);
    assertEquals(id, making.required("id").asText());
    assertSame(made.resolve("book.sqlite"), Path.of(making.required("place").asText()));
    assertNull(placeOf(id), "listed before it has its name");

    name(id);

    assertFalse(listFile().has("making"));
    assertSame(made.resolve("book.sqlite"), placeOf(id));
    assertSame(made, Path.of(listedBook(id).required("folder").asText()));
    assertTrue(listed().required("newBookFolder").isNull());
    assertFalse(Files.exists(made.resolve(MARKER)));
    assertFalse(Files.exists(made.resolve(FINISHED)));
    serve();
    assertEquals(List.of(ID_A, id), listedIds());
    ok(get("/api/accounts", id));
  }

  @Test
  void aTakenFolderNameGetsANumberAndItsContentsStay() throws Exception {
    oneBook();
    Path first = Files.createDirectory(elsewhere.resolve(MADE));
    Files.writeString(first.resolve(KEPT), "CANARY_CONTENT_617");
    Files.writeString(elsewhere.resolve(MADE + " 2"), "CANARY_CONTENT_617");

    String id = placeIn(elsewhere);
    setupPlain(id);
    name(id);

    assertSame(elsewhere.resolve(MADE + " 3").resolve("book.sqlite"), placeOf(id));
    assertEquals(List.of(KEPT), namesIn(first));
    assertEquals("CANARY_CONTENT_617", Files.readString(elsewhere.resolve(MADE + " 2")));
  }

  @Test
  void cancellingDeletesTheMadeFolderAndLeavesTheChosenOne() throws Exception {
    oneBook();
    Files.writeString(elsewhere.resolve(KEPT), "CANARY_CONTENT_617");
    String id = placeIn(elsewhere);
    setupPlain(id);

    Resp r = post("/api/books/" + id + "/cancel", null, null);

    assertEquals(204, r.status(), r.body());
    assertEquals(List.of(KEPT), namesIn(elsewhere));
    assertFalse(listFile().has("making"));
    assertEquals(List.of(ID_A), listedIds());
    assertError(get("/api/book/state", id), 404, "NOT_FOUND");
  }

  @Test
  void aRestartRemovesAnUnfinishedBookFromTheChosenFolder() throws Exception {
    oneBook();
    Files.writeString(elsewhere.resolve(KEPT), "CANARY_CONTENT_617");
    String id = placeIn(elsewhere);
    setupPlain(id);
    Path made = elsewhere.resolve(MADE);
    // As after a crash, which no stop tidied: the files and the list are put back as they were.
    byte[] list = Files.readAllBytes(data.resolve("books.json"));
    Path copy = Files.createDirectory(tmp.resolve("crashed"));
    try (var files = Files.newDirectoryStream(made)) {
      for (Path f : files) {
        // An open book's lock file cannot be read on Windows, and holds nothing.
        if (!f.equals(BookLock.pathFor(made.resolve("book.sqlite")))) {
          Files.copy(f, copy.resolve(f.getFileName()));
        }
      }
    }
    stop();
    assertFalse(Files.exists(made), "a stop deletes it too");
    Files.move(copy, made);
    Files.write(data.resolve("books.json"), list);

    serve();

    assertEquals(List.of(KEPT), namesIn(elsewhere));
    assertFalse(listFile().has("making"));
    assertEquals(List.of(ID_A), listedIds());
  }

  @Test
  void aRestartListsAFinishedBookThatTheListLacks() throws Exception {
    oneBook();
    String id = placeIn(elsewhere);
    setupPlain(id);
    byte[] unfinishedList = Files.readAllBytes(data.resolve("books.json"));
    name(id);
    stop();
    Path made = elsewhere.resolve(MADE);
    Files.writeString(made.resolve(FINISHED), id);
    Files.write(data.resolve("books.json"), unfinishedList);

    serve();

    assertTrue(listedIds().contains(id));
    assertSame(made.resolve("book.sqlite"), placeOf(id));
    assertFalse(listFile().has("making"));
    assertFalse(Files.exists(made.resolve(FINISHED)));
  }

  @Test
  void aFolderInTheDataFolderIsReserved() throws Exception {
    oneBook();
    Path inside = Files.createDirectory(data.resolve("CANARY_INSIDE_617"));
    String list = listText();

    assertError(inFolder(choose("FOLDER", inside)), 409, "PLACE_RESERVED");
    assertError(inFolder(choose("FOLDER", data)), 409, "PLACE_RESERVED");

    assertEquals(list, listText());
    assertEquals(List.of(), namesIn(inside));
    assertEquals("UNLOCKED", state(ID_A));
  }

  @Test
  void aFolderThatCannotBeWrittenIsRefused() throws Exception {
    assumeTrue(data.getFileSystem().supportedFileAttributeViews().contains("posix"));
    oneBook();
    Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("r-x------"));
    try {
      assumeTrue(!Files.isWritable(elsewhere), "run as a user who may write anywhere");

      assertError(inFolder(choose("FOLDER", elsewhere)), 409, "FOLDER_NOT_WRITABLE");

      assertEquals("UNLOCKED", state(ID_A));
    } finally {
      Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void atTheFirstStartABookCanBeMadeElsewhereOrOpenedInPlaceOfTheFirst() throws Exception {
    serve();
    String first = listed().required("current").asText();
    madeIds.add(first);
    assertEquals("NOT_MADE", listedBook(first).required("state").asText());

    String made = placeIn(elsewhere);
    assertEquals(204, post("/api/books/" + made + "/cancel", null, null).status());
    assertEquals(List.of(first), listedIds(), "there is still a place for the first book");

    made = placeIn(elsewhere);
    setupPlain(made);
    name(made);
    assertEquals(List.of(made), listedIds(), "the place never used is not offered any more");
    serve();
    assertEquals(List.of(made), listedIds());
    assertEquals("UNLOCKED", state(made));
    assertFalse(Files.exists(fileA()));
  }

  /**
   * The app still knows the place where it would have made the first book, but offers it no more.
   */
  private String madeElsewhereAtTheFirstStart() throws Exception {
    serve();
    madeIds.add(listed().required("current").asText());
    String made = placeIn(elsewhere);
    setupPlain(made);
    name(made);
    return made;
  }

  @Test
  void aBookPutWhereTheFirstWouldHaveBeenCanBeOpened() throws Exception {
    String made = madeElsewhereAtTheFirstStart();
    plainBook(fileA(), NAME_A);

    String id = opened(fromFile(choose("BOOK", fileA())));

    assertEquals("UNLOCKED", state(id));
    assertEquals(List.of(made, id), listedIds());
  }

  @Test
  void aMissingBookIsFoundWhereTheFirstWouldHaveBeen() throws Exception {
    String made = madeElsewhereAtTheFirstStart();
    ok(post("/api/books/" + made + "/close", null, null));
    Files.move(elsewhere.resolve(MADE).resolve("book.sqlite"), fileA());

    ok(found(made, choose("BOOK", fileA())));

    assertEquals("UNLOCKED", state(made));
    assertEquals(List.of(made), listedIds());
    serve();
    assertEquals(List.of(made), listedIds());
    assertEquals("UNLOCKED", state(made));
  }

  @Test
  void anUnfinishedBookThatCannotBeLookedAtIsNotForgotten() throws Exception {
    assumeTrue(data.getFileSystem().supportedFileAttributeViews().contains("posix"));
    oneBook();
    String id = placeIn(elsewhere);
    setupPlain(id);
    byte[] list = Files.readAllBytes(data.resolve("books.json"));
    stop();
    Files.write(data.resolve("books.json"), list);
    Path made = Files.createDirectories(elsewhere.resolve(MADE));
    Path marker = Files.writeString(made.resolve(MARKER), id);
    Files.setPosixFilePermissions(made, PosixFilePermissions.fromString("---------"));
    try {
      assumeTrue(!Files.isReadable(made), "run as a user who may read anywhere");

      serve();
      assertEquals(id, listFile().required("making").get(0).required("id").asText());
    } finally {
      Files.setPosixFilePermissions(made, PosixFilePermissions.fromString("rwx------"));
    }
    serve();
    assertFalse(Files.exists(marker));
    assertFalse(listFile().has("making"));
  }

  @Test
  void anUnfinishedBookOnADriveThatIsNotThereIsNotForgotten() throws Exception {
    oneBook();
    Path drive = Files.createDirectory(elsewhere.resolve("CANARY_DRIVE_617"));
    String id = placeIn(drive);
    setupPlain(id);
    byte[] list = Files.readAllBytes(data.resolve("books.json"));
    stop();
    Files.write(data.resolve("books.json"), list);

    Files.delete(drive);
    serve();
    assertEquals(id, listFile().required("making").get(0).required("id").asText());

    // The folder it is mounted on stays behind: another one than the note says.
    Files.createDirectories(drive);
    ObjectNode other = (ObjectNode) listFile();
    ((ObjectNode) other.required("making").get(0)).put("chosen", "CANARY_OTHER_617");
    JSON.writeValue(data.resolve("books.json").toFile(), other);
    serve();
    assertEquals(id, listFile().required("making").get(0).required("id").asText());

    Files.createDirectories(drive.resolve(MADE));
    Files.writeString(drive.resolve(MADE).resolve(MARKER), id);
    serve();
    assertEquals(List.of(), namesIn(drive));
    assertFalse(listFile().has("making"));
  }

  @Test
  void aNoteOfAnUnfinishedBookThatIsGoneIsDropped() throws Exception {
    oneBook();
    String id = placeIn(elsewhere);
    setupPlain(id);
    byte[] list = Files.readAllBytes(data.resolve("books.json"));
    stop();
    assertEquals(List.of(), namesIn(elsewhere));
    // As after a start that deleted the folder, and stopped before it wrote the list.
    Files.write(data.resolve("books.json"), list);

    serve();

    assertFalse(listFile().has("making"));
    assertEquals(List.of(ID_A), listedIds());
  }

  @Test
  void whatAnotherSetupMadeAtThePlaceOfAnUnfinishedBookIsLeftAlone() throws Exception {
    oneBook();
    Path made = elsewhere.resolve(MADE);
    for (String marker : List.of(MARKER, FINISHED)) {
      for (String held : List.of(ID_B, "")) {
        String id = placeIn(elsewhere);
        setupPlain(id);
        byte[] list = Files.readAllBytes(data.resolve("books.json"));
        stop();
        Files.write(data.resolve("books.json"), list);
        plainBook(made.resolve("book.sqlite"), NAME_B);
        Files.writeString(made.resolve(marker), held);
        List<String> names = namesIn(made);

        serve();

        assertEquals(names, namesIn(made));
        assertEquals(List.of(ID_A), listedIds());
        assertFalse(listFile().has("making"));
        for (String name : names) {
          Files.delete(made.resolve(name));
        }
        Files.delete(made);
      }
    }
  }

  @Test
  void whatAnotherSetupMadeIsLeftAloneWhenABookIsGivenUp() throws Exception {
    oneBook();
    String id = placeIn(elsewhere);
    setupPlain(id);
    Path made = elsewhere.resolve(MADE);
    Files.writeString(made.resolve(MARKER), ID_B);

    assertEquals(204, post("/api/books/" + id + "/cancel", null, null).status());

    assertTrue(Files.exists(made.resolve(MARKER)));
    assertTrue(Files.exists(made.resolve("book.sqlite")));
    serve();
    assertTrue(Files.exists(made.resolve("book.sqlite")));
    assertFalse(listFile().has("making"));
  }

  @Test
  void aFinishedBookBesideAMarkerPutBackFromACopyIsListed() throws Exception {
    oneBook();
    String id = placeIn(elsewhere);
    setupPlain(id);
    byte[] list = Files.readAllBytes(data.resolve("books.json"));
    name(id);
    stop();
    Path made = elsewhere.resolve(MADE);
    Files.writeString(made.resolve(MARKER), id);
    Files.write(data.resolve("books.json"), list);

    serve();

    assertTrue(listedIds().contains(id));
    assertTrue(Files.exists(made.resolve("book.sqlite")));
    assertFalse(Files.exists(made.resolve(MARKER)));
    assertFalse(listFile().has("making"));
  }

  // ---- a list that cannot be written ------------------------------------------------------------

  /** Until the returned folder is deleted. */
  private Path listCannotBeWritten() throws Exception {
    return Files.createDirectories(data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY"));
  }

  private void listCanBeWritten(Path inTheWay) throws Exception {
    Files.delete(inTheWay);
    Files.delete(inTheWay.getParent());
  }

  @Test
  void aBookIsNotOpenedIfTheListCannotSayWhereItIs() throws Exception {
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);
    String choice = choose("BOOK", file);
    Path inTheWay = listCannotBeWritten();

    assertError(fromFile(choice), 500, "INTERNAL_ERROR");

    assertEquals(List.of(ID_A), listedIds());
    assertEquals("UNLOCKED", state(ID_A));
    listCanBeWritten(inTheWay);
    String id = opened(fromFile(choice));
    assertEquals("UNLOCKED", state(id));
    assertSame(file, placeOf(id));
  }

  @Test
  void aMissingBookIsNotFoundIfTheListCannotSayWhereItIs() throws Exception {
    Path now = movedBook();
    Path was = placeOf(ID_B);
    String choice = choose("BOOK", now);
    Path inTheWay = listCannotBeWritten();

    assertError(found(ID_B, choice), 500, "INTERNAL_ERROR");

    assertEquals("MISSING", listedBook(ID_B).required("state").asText());
    assertEquals("UNLOCKED", state(ID_A));
    listCanBeWritten(inTheWay);
    assertEquals(was, placeOf(ID_B));
    ok(found(ID_B, choice));
    assertEquals("UNLOCKED", state(ID_B));
    assertSame(now, placeOf(ID_B));
  }

  @Test
  void aBookIsNotBegunInAChosenFolderIfThatCannotBeNoted() throws Exception {
    oneBook();
    String id = placeIn(elsewhere);
    Path inTheWay = listCannotBeWritten();

    assertError(
        post("/api/book/setup/plain", id, "{\"confirmNotEncrypted\":true}"), 500, "INTERNAL_ERROR");

    assertEquals(List.of(), namesIn(elsewhere));
    listCanBeWritten(inTheWay);
    setupPlain(id);
    assertTrue(Files.exists(elsewhere.resolve(MADE).resolve(MARKER)));
  }

  @Test
  void aChangeToTheListThatAPowerCutCouldUndoIsNotGoneOnWith() throws Exception {
    assumeTrue(data.getFileSystem().supportedFileAttributeViews().contains("posix"));
    oneBook();
    Path file = elsewhere.resolve(FILE_NAME);
    plainBook(file, NAME_B);
    String making = placeIn(Files.createDirectory(elsewhere.resolve("CANARY_CHOSEN_617")));
    String choice = choose("BOOK", file);
    // Files in it can be replaced, but the folder not be synced.
    Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("-wx------"));
    try {
      assumeTrue(!Files.isReadable(data), "run as a user who may read anywhere");

      assertError(
          post("/api/book/setup/plain", making, "{\"confirmNotEncrypted\":true}"),
          500,
          "INTERNAL_ERROR");
      assertEquals(List.of(), namesIn(elsewhere.resolve("CANARY_CHOSEN_617")));
      assertError(fromFile(choice), 500, "INTERNAL_ERROR");
      assertEquals(List.of(ID_A), listedIds());
      assertFalse(listFile().has("making"));
    } finally {
      Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwx------"));
    }
    assertEquals("UNLOCKED", state(opened(fromFile(choice))));
  }

  // ---- a missing book ---------------------------------------------------------------------------

  /** A, and B listed outside the data folder where there is no file; its file is returned. */
  private Path movedBook() throws Exception {
    Path was = elsewhere.resolve("CANARY_WAS_617").resolve(FILE_NAME);
    Path now = elsewhere.resolve("CANARY_NOW_617").resolve(FILE_NAME);
    plainBook(fileA(), NAME_A);
    plainBook(was, NAME_B);
    Files.createDirectories(now.getParent());
    Files.move(was, now);
    writeList(entry(ID_A, NAME_A, "book.sqlite"), entry(ID_B, NAME_B, was.toString()));
    serve();
    return now;
  }

  @Test
  void aMissingBookIsShownAsMissingAndFoundAgainUnderItsId() throws Exception {
    Path now = movedBook();
    assertEquals("MISSING", listedBook(ID_B).required("state").asText());
    assertEquals(
        elsewhere.resolve("CANARY_WAS_617").getFileName(),
        Path.of(listedBook(ID_B).required("folder").asText()).getFileName());

    assertEquals(ID_B, ok(found(ID_B, choose("BOOK", now))).required("id").asText());

    assertEquals("UNLOCKED", state(ID_B));
    assertSame(now, placeOf(ID_B));
    assertSame(now.getParent(), Path.of(listedBook(ID_B).required("folder").asText()));
    serve();
    assertEquals(List.of(ID_A, ID_B), listedIds());
    assertEquals("UNLOCKED", state(ID_B));
  }

  @Test
  void lookingForABookIsRefusedForTheWrongBookOrFile() throws Exception {
    Path now = movedBook();
    Path text = Files.writeString(elsewhere.resolve(FILE_NAME), NOT_A_BOOK);
    String list = listText();

    String choice = choose("BOOK", now);
    assertError(found(ID_A, choice), 409, "BOOK_EXISTS");
    assertError(found(UNKNOWN_ID, choice), 404, "NOT_FOUND");
    assertError(found(ID_B, choose("BOOK", fileA())), 409, "BOOK_FILE_LISTED");
    assertError(found(ID_B, choose("BOOK", text)), 409, "BOOK_FILE_NOT_A_BOOK");
    assertError(found(ID_B, choose("FOLDER", elsewhere)), 409, "FILE_CHOICE_GONE");

    assertEquals(list, listText());
    assertEquals(NOT_A_BOOK, Files.readString(text));
    assertEquals("UNLOCKED", state(ID_A));
  }

  @Test
  void aMissingBookCanBeTakenOffTheList() throws Exception {
    Path now = movedBook();
    byte[] before = Files.readAllBytes(now);

    assertEquals(204, post("/api/books/" + ID_B + "/forget", null, null).status());

    assertEquals(List.of(ID_A), listedIds());
    assertArrayEquals(before, Files.readAllBytes(now));
  }
}
