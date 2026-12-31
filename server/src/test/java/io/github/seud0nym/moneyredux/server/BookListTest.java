package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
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
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The list of books, {@code books.json} in the data folder, and {@code GET /api/books} (issue
 * #611). Synthetic books, canary names: no name, id or path may reach a log or an error.
 */
class BookListTest {

  private static final String NAME = "CANARY_BOOK_NAME_611";
  private static final String OTHER_NAME = "CANARY_OTHER_NAME_611";
  private static final String DATA_DIR = "CANARY_DATA_DIR_611";
  private static final String BOOK_DIR = "CANARY_BOOK_DIR_611";
  private static final String BOOK_FILE = "CANARY_BOOK_FILE_611.sqlite";
  private static final String PASSWORD = "CANARY_PASSWORD_611";
  private static final String BACKUP_PASSWORD = "CANARY_BACKUP_PASSWORD_611";
  private static final String ID_1 = "01900000-0000-7000-8000-000000000001";
  private static final String ID_2 = "01900000-0000-7000-8000-000000000002";
  private static final String NOT_A_BOOK = "CANARY_NOT_A_BOOK_611 ";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private Mode mode = Mode.SERVER;
  private Path data;
  private Path bookFile;
  private Guard guard;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  @BeforeEach
  void folders() throws Exception {
    data = Files.createDirectory(tmp.resolve(DATA_DIR));
    bookFile = data.resolve("book.sqlite");
  }

  @AfterEach
  void stop() {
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
        mode, "127.0.0.1", 0, data, true, tmp.resolve("logs"), bookFile, Duration.ofSeconds(15));
  }

  /** Starts the books and the server over them, stopping any already running. */
  private void serve() {
    stop();
    Config c = config();
    books = Books.start(c, log, Locale.getDefault(), () -> new UnlockThrottle(() -> 0L));
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    app =
        SignedInServer.create(c, log, tracker, guard, books, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  /** A start and a stop, with no server. */
  private void startOnce() {
    stop();
    Books.start(config(), log).close();
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  // ---- books ----

  private Path plainBook(Path file, String name) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book book = Book.create(file, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
    return file;
  }

  private Path encryptedBook(Path file, String name) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(file, key, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    return file;
  }

  private void rename(Path file, String name) {
    try (Book book = Book.open(file, log)) {
      book.dsl().update(BOOK).set(BOOK.NAME, name).execute();
    }
  }

  private static Path damagedFile(Path file) throws Exception {
    Files.createDirectories(file.getParent());
    return Files.writeString(file, NOT_A_BOOK.repeat(10));
  }

  private Path inBooks(String folder) {
    return data.resolve("books").resolve(folder).resolve("book.sqlite");
  }

  // ---- the list ----

  private Path listFile() {
    return data.resolve("books.json");
  }

  private JsonNode list() throws Exception {
    return JSON.readTree(Files.readAllBytes(listFile()));
  }

  /** The books of {@code books.json} or of the API's answer, by id. */
  private static Map<String, JsonNode> byId(JsonNode root) {
    Map<String, JsonNode> books = new TreeMap<>();
    root.required("books").forEach(b -> books.put(b.required("id").asText(), b));
    return books;
  }

  private JsonNode onlyEntry() throws Exception {
    JsonNode books = list().required("books");
    assertEquals(1, books.size());
    return books.get(0);
  }

  private String idAt(String place) throws Exception {
    for (JsonNode b : list().required("books")) {
      if (b.required("place").asText().equals(place)) {
        return b.required("id").asText();
      }
    }
    throw new AssertionError("no book at the place");
  }

  private static String entry(String id, String place) {
    return "{\"id\":\"" + id + "\",\"name\":\"" + NAME + "\",\"place\":\"" + place + "\"}";
  }

  private static String listOf(String... entries) {
    return "{\"format\":1,\"books\":[" + String.join(",", entries) + "],\"lastUsed\":{}}";
  }

  // ---- http ----

  private String send(HttpRequest.Builder b, int status) throws Exception {
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), r.body());
    return r.body();
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
  }

  private String get(String path, int status) throws Exception {
    return send(request(path).GET(), status);
  }

  private String post(String path, String body) throws Exception {
    return send(
        request(path)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)),
        200);
  }

  private void unlock() throws Exception {
    post("/api/book/unlock", "{\"password\":\"" + PASSWORD + "\"}");
  }

  /**
   * {@code GET /api/books}, which must give no path or file name, whatever the books' state, but
   * for the folder of a standalone's book outside the data folder.
   */
  private Map<String, JsonNode> apiBooks() throws Exception {
    JsonNode answer = JSON.readTree(get("/api/books", 200));
    for (JsonNode b : answer.required("books")) {
      String folder = ((ObjectNode) b).remove("folder").textValue();
      if (folder != null) {
        assertEquals(Mode.STANDALONE, mode);
        assertEquals(bookFile.getParent().toString(), folder);
      }
    }
    String body = answer.toString();
    for (String secret : List.of(DATA_DIR, BOOK_DIR, "CANARY_BOOK_FILE", ".sqlite", "place")) {
      assertFalse(body.contains(secret), "a path or file name in the answer");
    }
    assertFalse(body.contains(tmp.getFileName().toString()), "a path in the answer");
    Map<String, JsonNode> books = byId(answer);
    for (JsonNode b : books.values()) {
      List<String> fields = new ArrayList<>();
      b.fieldNames().forEachRemaining(fields::add);
      assertEquals(List.of("id", "name", "state"), fields.stream().sorted().toList());
    }
    return books;
  }

  private static void assertBook(JsonNode book, String name, String state) {
    if (name == null) {
      assertTrue(book.required("name").isNull(), "no name yet");
    } else {
      assertEquals(name, book.required("name").asText());
    }
    assertEquals(state, book.required("state").asText());
  }

  private void assertOnlyBook(String name, String state) throws Exception {
    Map<String, JsonNode> books = apiBooks();
    assertEquals(1, books.size());
    assertBook(books.values().iterator().next(), name, state);
  }

  // ---- the first start ----

  @Test
  void theFirstStartListsTheBookWhereItIsAndMakesTheBooksFolder() throws Exception {
    bookFile = plainBook(data.resolve(BOOK_DIR).resolve(BOOK_FILE), NAME);
    startOnce();

    JsonNode root = list();
    assertEquals(1, root.required("format").intValue());
    assertTrue(root.required("lastUsed").isEmpty());
    JsonNode book = onlyEntry();
    assertTrue(Uid.isValid(book.required("id").asText()));
    assertEquals(NAME, book.required("name").asText());
    assertEquals(BOOK_DIR + "/" + BOOK_FILE, book.required("place").asText());
    assertTrue(Files.isDirectory(data.resolve("books")));
    assertTrue(Files.isRegularFile(bookFile), "the book is not moved");
    assertFalse(Files.exists(data.resolve("books.json.tmp")));
    assertFalse(logged().contains("event=books."), "an upgrade warns of nothing");
  }

  @Test
  void aBookOutsideTheDataFolderIsListedByItsAbsolutePath() throws Exception {
    bookFile = plainBook(tmp.resolve(BOOK_DIR).resolve(BOOK_FILE), NAME);
    startOnce();
    assertEquals(bookFile.toString(), onlyEntry().required("place").asText());
  }

  @Test
  void theListAndTheBooksFolderAreOwnerOnly() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    plainBook(bookFile, NAME);
    startOnce();
    assertEquals(
        "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(listFile())));
    assertEquals(
        "rwx------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(data.resolve("books"))));
  }

  @Test
  void theFirstStartDoesNotChangeAnEncryptedBookAndKnowsNoNameForIt() throws Exception {
    encryptedBook(bookFile, NAME);
    byte[] book = Files.readAllBytes(bookFile);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(bookFile));
    startOnce();
    assertFalse(onlyEntry().has("name"), "left out while unknown");
    assertEquals("book.sqlite", onlyEntry().required("place").asText());
    assertArrayEquals(book, Files.readAllBytes(bookFile));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(bookFile)));
  }

  @Test
  void withNoBookTheListIsEmptyAndSetupAndNamingAddTheBook() throws Exception {
    serve();
    assertTrue(list().required("books").isEmpty());
    assertTrue(Files.isDirectory(data.resolve("books")));
    assertFalse(Files.exists(bookFile));
    assertOnlyBook(null, "NOT_MADE");

    post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}");
    assertEquals("book.sqlite", onlyEntry().required("place").asText());
    assertOnlyBook(null, "OPEN");

    post("/api/book/new", "{\"name\":\"" + NAME + "\",\"baseCurrency\":\"AUD\"}");
    assertEquals(NAME, onlyEntry().required("name").asText());
    assertOnlyBook(NAME, "OPEN");
    assertFalse(logged().contains(NAME));
  }

  // ---- later starts ----

  @Test
  void aRestartKeepsTheIdAndTakesTheBooksNewName() throws Exception {
    plainBook(bookFile, NAME);
    startOnce();
    String id = onlyEntry().required("id").asText();
    rename(bookFile, OTHER_NAME);
    startOnce();
    assertEquals(id, onlyEntry().required("id").asText());
    assertEquals(OTHER_NAME, onlyEntry().required("name").asText());
  }

  @Test
  void anotherBookFileIsAddedAndTheBookNotOpenIsClosed() throws Exception {
    mode = Mode.STANDALONE;
    plainBook(bookFile, NAME);
    startOnce();
    String first = onlyEntry().required("id").asText();
    bookFile = plainBook(tmp.resolve(BOOK_DIR).resolve(BOOK_FILE), OTHER_NAME);
    serve();

    Map<String, JsonNode> books = apiBooks();
    assertEquals(2, books.size());
    assertBook(books.get(first), NAME, "CLOSED");
    assertBook(books.get(idAt(bookFile.toString())), OTHER_NAME, "OPEN");

    serve();
    assertEquals(books.keySet(), apiBooks().keySet(), "no book is added twice");
  }

  @Test
  void aListedBookThatIsGoneIsMissingAndOneThatCannotBeReadIsUnreadable() throws Exception {
    plainBook(bookFile, NAME);
    plainBook(inBooks(ID_1), OTHER_NAME);
    plainBook(inBooks(ID_2), OTHER_NAME);
    Files.writeString(
        listFile(),
        listOf(
            entry(ID_1, "books/" + ID_1 + "/book.sqlite"),
            entry(ID_2, "books/" + ID_2 + "/book.sqlite")));
    Files.delete(inBooks(ID_1));
    Files.delete(inBooks(ID_2));
    Files.createDirectory(inBooks(ID_2));
    serve();

    Map<String, JsonNode> books = apiBooks();
    assertEquals(3, books.size(), "the book-file book is added");
    assertBook(books.get(ID_1), NAME, "MISSING");
    assertBook(books.get(ID_2), NAME, "UNREADABLE");
    assertBook(books.get(idAt("book.sqlite")), NAME, "OPEN");
  }

  // ---- a locked or damaged book ----

  @Test
  void aLockedBookHasNoNameUntilUnlockedAndKeepsItOverARestart() throws Exception {
    encryptedBook(bookFile, NAME);
    serve();
    assertOnlyBook(null, "LOCKED");

    unlock();
    assertOnlyBook(NAME, "OPEN");
    assertEquals(NAME, onlyEntry().required("name").asText());

    serve();
    assertOnlyBook(NAME, "LOCKED");
    assertFalse(logged().contains(NAME));
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void anUnlockReplacesAnOlderName() throws Exception {
    encryptedBook(bookFile, NAME);
    Files.writeString(listFile(), listOf(entry(ID_1, "book.sqlite")).replace(NAME, OTHER_NAME));
    serve();
    assertOnlyBook(OTHER_NAME, "LOCKED");
    unlock();
    assertOnlyBook(NAME, "OPEN");
    assertEquals(ID_1, onlyEntry().required("id").asText());
  }

  @Test
  void aDamagedBookIsListedAsDamaged() throws Exception {
    damagedFile(bookFile);
    serve();
    assertOnlyBook(null, "DAMAGED");
  }

  @Test
  void aRestorePutsTheRestoredBooksNameInTheList() throws Exception {
    Path current = data;
    data = Files.createDirectory(tmp.resolve("source"));
    bookFile = plainBook(data.resolve("book.sqlite"), OTHER_NAME);
    serve();
    HttpResponse<byte[]> backup =
        http.send(
            request("/api/book/backup")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"backupPassword\":\""
                            + BACKUP_PASSWORD
                            + "\",\"password\":\""
                            + PASSWORD
                            + "\"}"))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, backup.statusCode());
    stop();

    data = current;
    bookFile = plainBook(data.resolve("book.sqlite"), NAME);
    serve();
    String id = onlyEntry().required("id").asText();
    restore(backup.body());

    assertEquals(id, onlyEntry().required("id").asText());
    assertOnlyBook(OTHER_NAME, "OPEN");
    assertFalse(logged().contains(OTHER_NAME));
  }

  private void restore(byte[] backup) throws Exception {
    String boundary = "moneyredux-test-boundary-611";
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    String parts =
        "--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"backupPassword\"\r\n\r\n"
            + BACKUP_PASSWORD
            + "\r\n--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"confirmReplace\"\r\n\r\ntrue\r\n--"
            + boundary
            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"CANARY_UPLOAD.age\""
            + "\r\nContent-Type: application/octet-stream\r\n\r\n";
    body.write(parts.getBytes(StandardCharsets.UTF_8));
    body.write(backup);
    body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    send(
        request("/api/book/restore")
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .header("X-MoneyRedux-Request", "test")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())),
        200);
  }

  // ---- the book used last ----

  @ParameterizedTest
  @ValueSource(strings = {"STANDALONE", "SERVER"})
  void aServedBookRequestRecordsTheBookThePersonUsedLast(String modeName) throws Exception {
    mode = Mode.valueOf(modeName);
    String subject = mode == Mode.STANDALONE ? "local" : SignedInServer.SUBJECT;
    plainBook(bookFile, NAME);
    serve();
    apiBooks();
    assertTrue(list().required("lastUsed").isEmpty(), "the list itself is no use of a book");

    get("/api/accounts", 200);

    String id = onlyEntry().required("id").asText();
    assertEquals(Map.of(subject, id), JSON.convertValue(list().required("lastUsed"), Map.class));
    startOnce();
    assertEquals(id, list().required("lastUsed").required(subject).asText(), "kept");
  }

  @Test
  void aRequestRefusedForALockedBookRecordsNoUse() throws Exception {
    encryptedBook(bookFile, NAME);
    serve();
    get("/api/accounts", 423);
    assertTrue(list().required("lastUsed").isEmpty());
  }

  // ---- a list that was lost ----

  @Test
  void aLostListIsMadeAgainFromTheBooksFolder() throws Exception {
    plainBook(inBooks(ID_1), NAME);
    plainBook(inBooks("CANARY_FOLDER_611"), OTHER_NAME);
    damagedFile(inBooks(ID_2));
    Files.createDirectories(data.resolve("books").resolve("CANARY_EMPTY_611"));
    Files.writeString(data.resolve("books").resolve("CANARY_STRAY_611"), "CANARY_STRAY");
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Path outside = plainBook(tmp.resolve("outside").resolve("book.sqlite"), NAME);
      Files.createSymbolicLink(
          data.resolve("books").resolve("CANARY_LINK_611"), outside.getParent());
    }
    byte[] book = Files.readAllBytes(inBooks(ID_1));
    serve();

    Map<String, JsonNode> books = apiBooks();
    assertEquals(3, books.size());
    assertBook(books.get(ID_1), NAME, "OPEN");
    assertTrue(books.get(ID_2).required("name").isNull());
    String renamed = idAt("books/CANARY_FOLDER_611/book.sqlite");
    assertTrue(Uid.isValid(renamed));
    assertBook(books.get(renamed), OTHER_NAME, "OPEN");
    assertArrayEquals(book, Files.readAllBytes(inBooks(ID_1)));
    assertTrue(logged().contains("event=books.list_remade"));
    assertTrue(logged().contains("count=3"));
    // For the damaged one only.
    assertEquals(2, logged().split("event=books.name_not_read", -1).length);
    assertFalse(logged().contains("CANARY"));
    assertFalse(logged().contains(ID_1));
  }

  @Test
  void aListMadeAgainHasTheBookFilesBookAndNoNameForAnEncryptedOne() throws Exception {
    plainBook(bookFile, NAME);
    encryptedBook(inBooks(ID_1), OTHER_NAME);
    serve();

    Map<String, JsonNode> books = apiBooks();
    assertEquals(2, books.size());
    assertBook(books.get(ID_1), null, "LOCKED");
    assertBook(books.get(idAt("book.sqlite")), NAME, "OPEN");
    assertTrue(logged().contains("event=books.list_remade"));
    assertFalse(logged().contains("event=books.name_not_read"), "it is not tried");
  }

  // ---- a list that cannot be used ----

  /** Starts, expecting a refusal that says no more than its reason and leaves the book alone. */
  private void assertStartRefused(String reason) throws Exception {
    byte[] book = Files.readAllBytes(bookFile);
    logBuffer.reset();
    BookListException e =
        assertThrows(BookListException.class, () -> Books.start(config(), log).close());
    assertEquals(reason, e.reason().name());
    assertNull(e.getMessage());
    assertNull(e.getCause());
    assertTrue(logged().contains("event=books.file_failed"));
    assertTrue(logged().contains(reason));
    for (String secret : List.of("CANARY", ID_1, ID_2, tmp.toString())) {
      assertFalse(logged().contains(secret), "a name, id or path in the log");
    }
    if (!reason.equals("WRITE_FAILED")) {
      // The list is read before the book is opened, and written after.
      assertFalse(logged().contains("event=book.opened"));
      assertArrayEquals(book, Files.readAllBytes(bookFile));
    }
    BookLock.acquire(bookFile, log).close();
  }

  private static List<String> invalidLists() {
    String good = entry(ID_1, "book.sqlite");
    return List.of(
        "",
        "{\"format\":1,\"books\":[" + good,
        "CANARY_NOT_JSON",
        listOf(good).replace("\"format\":1", "\"format\":2"),
        listOf(good).replace("\"format\":1,", ""),
        listOf(good).replace("\"format\":1", "\"format\":1.5"),
        listOf(good).replace("\"format\":1", "\"format\":\"1\""),
        listOf(good.replace("\"book.sqlite\"", "7")),
        listOf(good.replace("\"" + NAME + "\"", "true")),
        listOf(good).replace("\"format\":1", "\"format\":1,\"CANARY_EXTRA\":1"),
        listOf(good.replace("}", ",\"CANARY_EXTRA\":1}")),
        listOf(good, entry(ID_1, "CANARY_SECOND.sqlite")),
        listOf(good, entry(ID_2, "book.sqlite")),
        listOf(entry("CANARY_ID", "book.sqlite")),
        listOf("{\"id\":\"" + ID_1 + "\",\"name\":\"" + NAME + "\"}"),
        listOf(good).replace("\"lastUsed\":{}", "\"lastUsed\":{\"local\":\"" + ID_2 + "\"}"));
  }

  @ParameterizedTest
  @MethodSource("invalidLists")
  void aDamagedListStopsTheStartAndIsLeftAsItIs(String content) throws Exception {
    plainBook(bookFile, NAME);
    Files.createDirectory(data.resolve("books"));
    Files.writeString(listFile(), content);
    assertStartRefused("INVALID");
    assertEquals(content, Files.readString(listFile()));
  }

  @Test
  void aListThatCannotBeReadStopsTheStart() throws Exception {
    plainBook(bookFile, NAME);
    Files.createDirectory(listFile());
    assertStartRefused("UNREADABLE");
  }

  @Test
  void aBooksFolderThatCannotBeSearchedStopsTheStartAndMakesNoShortList() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    plainBook(bookFile, NAME);
    plainBook(inBooks(ID_1), OTHER_NAME);
    Path books = data.resolve("books");
    Files.setPosixFilePermissions(books, PosixFilePermissions.fromString("r--------"));
    try {
      assumeFalse(Files.isExecutable(books), "root can search any folder");
      logBuffer.reset();
      BookListException e =
          assertThrows(BookListException.class, () -> Books.start(config(), log).close());
      assertEquals("UNREADABLE", e.reason().name());
      assertFalse(Files.exists(listFile()));
    } finally {
      Files.setPosixFilePermissions(books, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void somethingElseWhereTheBooksFolderBelongsStopsTheStartBeforeAListIsMade() throws Exception {
    plainBook(bookFile, NAME);
    Files.createFile(data.resolve("books"));
    BookListException e =
        assertThrows(BookListException.class, () -> Books.start(config(), log).close());
    assertEquals("UNREADABLE", e.reason().name());
    assertFalse(Files.exists(listFile()));
  }

  /** Lets everyone read the list, as a file put back from a copy may. */
  private void shareTheList() throws Exception {
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(listFile(), PosixFilePermissions.fromString("rw-r--r--"));
    } else {
      AclFileAttributeView view =
          Files.getFileAttributeView(listFile(), AclFileAttributeView.class);
      List<AclEntry> widened = new ArrayList<>(view.getAcl());
      widened.add(
          AclEntry.newBuilder()
              .setType(AclEntryType.ALLOW)
              .setPrincipal(
                  FileSystems.getDefault()
                      .getUserPrincipalLookupService()
                      .lookupPrincipalByName("Everyone"))
              .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA))
              .build());
      view.setAcl(widened);
    }
    assertFalse(OwnerOnly.isPrivateFile(listFile()));
  }

  @Test
  void aListOthersCanReadIsMadeOwnerOnlyAtTheStart() throws Exception {
    plainBook(bookFile, NAME);
    startOnce();
    assertTrue(OwnerOnly.isPrivateFile(listFile()));
    JsonNode before = list();
    shareTheList();
    startOnce();
    assertTrue(OwnerOnly.isPrivateFile(listFile()));
    assertEquals(before, list());
  }

  @Test
  void aListOthersCanReadThatCannotBeMadeOwnerOnlyStopsTheStart() throws Exception {
    plainBook(bookFile, NAME);
    startOnce();
    shareTheList();
    Files.createDirectories(data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY"));
    assertStartRefused("WRITE_FAILED");
  }

  @Test
  void aBookWhoseNameCannotBeReadIsListedAndKeepsTheNameItHad() throws Exception {
    plainBook(bookFile, NAME);
    execute(bookFile, "alter table book rename column name to renamed");
    startOnce();
    String id = onlyEntry().required("id").asText();
    assertFalse(onlyEntry().has("name"));
    assertTrue(logged().contains("event=books.name_not_read"));

    execute(bookFile, "alter table book rename column renamed to name");
    startOnce();
    assertEquals(NAME, onlyEntry().required("name").asText());
    execute(bookFile, "alter table book rename column name to renamed");
    startOnce();
    assertEquals(id, onlyEntry().required("id").asText());
    assertEquals(NAME, onlyEntry().required("name").asText());
    assertFalse(logged().contains("CANARY"));
  }

  private void execute(Path file, String sql) {
    try (Book book = Book.open(file, log)) {
      book.dsl().execute(sql);
    }
  }

  @Test
  void aChangeMissedWhileTheBookWasBusyIsMadeUpForBeforeTheListIsShown() throws Exception {
    plainBook(bookFile, NAME);
    serve();
    rename(bookFile, OTHER_NAME);
    Field locks = BookHolder.class.getDeclaredField("rw");
    locks.setAccessible(true);
    BookHolder holder = books.configured().holder();
    Lock write = ((ReentrantReadWriteLock) locks.get(holder)).writeLock();
    write.lock();
    try {
      // From another thread, as an import's news comes; it must not wait for the lock.
      CompletableFuture.runAsync(holder::updateList).get(30, TimeUnit.SECONDS);
    } finally {
      write.unlock();
    }
    assertEquals(NAME, onlyEntry().required("name").asText());
    assertOnlyBook(OTHER_NAME, "OPEN");
    assertEquals(OTHER_NAME, onlyEntry().required("name").asText());
  }

  @Test
  void aBookInTheDataFolderSpelledAnotherWayIsListedRelativeToIt() throws Exception {
    plainBook(bookFile, NAME);
    data = data.resolve(".");
    startOnce();
    assertEquals("book.sqlite", onlyEntry().required("place").asText());
  }

  @Test
  void aBookThatMayNotBeLookedAtAtTheStartIsUnreadableNotMissing() throws Exception {
    assertUnreadableOnceItsFolderIsShut();
  }

  @Test
  void aClosedBookThatMayNotBeLookedAtIsUnreadableNotMissing() throws Exception {
    mode = Mode.STANDALONE;
    assertUnreadableOnceItsFolderIsShut();
  }

  private void assertUnreadableOnceItsFolderIsShut() throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    plainBook(bookFile, NAME);
    Path folder = plainBook(inBooks(ID_1), OTHER_NAME).getParent();
    // Notes its name while it can still be read.
    startOnce();
    Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("---------"));
    try {
      assumeFalse(Files.isExecutable(folder), "root can search any folder");
      serve();
      assertBook(apiBooks().get(ID_1), OTHER_NAME, "UNREADABLE");
    } finally {
      Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void aDamagedBookBehindALinkIsDamaged() throws Exception {
    mode = Mode.STANDALONE;
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    plainBook(bookFile, NAME);
    Path target = damagedFile(tmp.resolve(BOOK_DIR).resolve(BOOK_FILE));
    Files.createSymbolicLink(data.resolve("linked.sqlite"), target);
    Files.createDirectory(data.resolve("books"));
    Files.writeString(listFile(), listOf(entry(ID_1, "linked.sqlite")));
    serve();
    assertBook(apiBooks().get(ID_1), NAME, "DAMAGED");
  }

  @Test
  void anEmptyBookThatIsNotTheOneOpenIsDamaged() throws Exception {
    plainBook(bookFile, NAME);
    Files.createDirectories(inBooks(ID_1).getParent());
    Files.createFile(inBooks(ID_1));
    serve();
    assertBook(apiBooks().get(ID_1), null, "DAMAGED");
  }

  @Test
  void aListThatCannotBeWrittenStopsTheStart() throws Exception {
    plainBook(bookFile, NAME);
    // A folder with something in it, where the new list is written before it takes its place.
    Files.createDirectories(data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY"));
    assertStartRefused("WRITE_FAILED");
    assertFalse(Files.exists(listFile()));
  }

  @Test
  void aLaterWriteThatFailsStopsNothingAndIsMadeUpForAtTheNextChange() throws Exception {
    serve();
    Path inTheWay = data.resolve("books.json.tmp").resolve("CANARY_IN_THE_WAY");
    Files.createDirectories(inTheWay);
    post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}");
    assertTrue(logged().contains("event=books.file_failed"));
    assertTrue(logged().contains("WRITE_FAILED"));
    assertOnlyBook(null, "OPEN");
    assertTrue(list().required("books").isEmpty());

    Files.delete(inTheWay);
    get("/api/accounts", 200);
    assertEquals(
        onlyEntry().required("id"), list().required("lastUsed").required(SignedInServer.SUBJECT));
    assertFalse(logged().contains("CANARY"), "no name or path in the log");
  }

  @Test
  void onlySoManyOidcPeopleAreRememberedAndNoneOnABooksListIsForgotten() throws Exception {
    plainBook(bookFile, NAME);
    startOnce();
    BookList list = BookList.read(data, log);
    list.keepPeople(List.of());
    list.settle();
    String id = list.books().get(0).id();
    ObjectNode root = (ObjectNode) list();
    ObjectNode names = root.putObject("oidcPeople");
    for (int i = 0; i < BookList.MAX_OIDC_PEOPLE; i++) {
      names.put("OIDC:CANARY_SUB_" + i, "CANARY_PERSON_" + i);
    }
    Files.write(listFile(), JSON.writeValueAsBytes(root));
    list = BookList.read(data, log);
    list.settle();
    list.add(List.of(id), "OIDC:CANARY_SUB_0");

    list.remember("OIDC:CANARY_SUB_NEW", "CANARY_PERSON_NEW");

    assertEquals(BookList.MAX_OIDC_PEOPLE, list.oidcPeople().size());
    assertTrue(list.oidcPeople().containsKey("OIDC:CANARY_SUB_0"));
    assertFalse(list.oidcPeople().containsKey("OIDC:CANARY_SUB_1"));
    assertTrue(list.oidcPeople().containsKey("OIDC:CANARY_SUB_NEW"));
    assertFalse(logged().contains("CANARY"));
  }

  // ---- canaries ----

  @Test
  void noNameIdOrPathIsLoggedThroughTheListsWholeLife() throws Exception {
    bookFile = plainBook(data.resolve(BOOK_DIR).resolve(BOOK_FILE), NAME);
    serve();
    get("/api/accounts", 200);
    assertOnlyBook(NAME, "OPEN");
    String first = onlyEntry().required("id").asText();
    stop();
    Files.delete(listFile());
    plainBook(inBooks(ID_1), OTHER_NAME);
    serve();
    String second = idAt(BOOK_DIR + "/" + BOOK_FILE);
    assertNotEquals(first, second, "the lost list's ids are not known");
    stop();

    for (String secret : List.of("CANARY", first, second, ID_1, tmp.toString())) {
      assertFalse(logged().contains(secret), "a name, id or path in the log");
    }
    Files.writeString(listFile(), NAME + listOf(entry(ID_1, BOOK_DIR + "/" + BOOK_FILE)));
    assertStartRefused("INVALID");
  }

  @Test
  void theFilesOfTheBooksIncludeOneBeingMadeInAChosenFolder() throws Exception {
    BookList list = BookList.read(data, log);
    Path chosen = Files.createDirectory(tmp.resolve("CANARY_CHOSEN_616"));
    Path place = list.freePlaceIn(chosen);
    list.startMaking(ID_1, place);
    assertEquals(List.of(place), BookList.read(data, log).files());
  }
}
