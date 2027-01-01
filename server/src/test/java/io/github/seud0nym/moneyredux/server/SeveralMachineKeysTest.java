package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.MachineKey;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A machine key file with a key for each book (issue #616): {@code book-key-file} may hold several
 * keys, one on each line. Two encrypted synthetic books, A and B, each with a machine key of its
 * own; canary names, and no name, id, path, key or line of the file may reach a log.
 */
class SeveralMachineKeysTest {

  private static final String PASSWORD = "CANARY_PASSWORD_616";
  private static final String NAME_A = "CANARY_BOOK_ALPHA_616";
  private static final String NAME_B = "CANARY_BOOK_BRAVO_616";
  private static final String ID_A = "01900000-0000-7000-8000-00000000000a";
  private static final String ID_B = "01900000-0000-7000-8000-00000000000b";
  private static final String KEY_DIR = "CANARY_KEY_DIR_616";
  private static final String BAD_LINE = "CANARY_NOT_A_MACHINE_KEY_616";
  private static final String INVALID_LINES = "event=server.book_key_file_lines_invalid ";
  private static final String UNLOCK_FAILED = "event=book.unlock_failed ";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;
  @TempDir Path keys;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();

  /** Every machine key made, as the API would show it. */
  private final List<String> made = new ArrayList<>();

  private Path data;
  private Path keyFile;
  private String keyA;
  private String keyB;
  private Books books;
  private WindowTracker tracker;
  private Javalin app;

  @BeforeEach
  void twoEncryptedBooks() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    data = Files.createDirectory(tmp.resolve("CANARY_DATA_DIR_616"));
    keyA = encryptedBook(fileA(), NAME_A);
    keyB = encryptedBook(fileB(), NAME_B);
    writeList();
    logBuffer.reset();
  }

  @AfterEach
  void stopAndCheckTheLog() {
    stop();
    String logged = logged().toLowerCase(Locale.ROOT);
    assertFalse(logged.contains("canary"), "a name, password, path or line of the file in the log");
    assertFalse(logged.contains(ID_A) || logged.contains(ID_B), "a book's id in the log");
    for (String key : made) {
      String lower = key.toLowerCase(Locale.ROOT);
      assertFalse(logged.contains(lower), "a machine key in the log");
      assertFalse(logged.contains(lower.replace("-", "")), "a machine key in the log");
    }
  }

  // ---- books and the key file ----

  private Path fileA() {
    return data.resolve("book.sqlite");
  }

  private Path fileB() {
    return data.resolve("books").resolve(ID_B).resolve("book.sqlite");
  }

  /** An encrypted book with a password and a machine wrap; returns its machine key. */
  private String encryptedBook(Path file, String name) throws Exception {
    Files.createDirectories(file.getParent());
    byte[] dataKey = BookUnlock.newDataKey();
    try (Book book = Book.create(file, dataKey, log)) {
      BookSetup.create(book.dsl(), name, "AUD", "en-AU");
    }
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    byte[] machineKey = MachineKey.create();
    KeyFile keyFileOfBook = KeyFile.read(file, log);
    keyFileOfBook
        .withMachineWrap(machineKey, dataKey)
        .replace(file, keyFileOfBook.fileKeyId(), log);
    return newKeyText(machineKey);
  }

  private String newKeyText(byte[] machineKey) {
    String key = new String(MachineKey.format(machineKey));
    made.add(key);
    return key;
  }

  /** A key that opens no book. */
  private String strayKey() {
    return newKeyText(MachineKey.create());
  }

  private void writeList() throws Exception {
    ObjectNode root = JSON.createObjectNode().put("format", 1);
    var list = root.putArray("books");
    list.addObject().put("id", ID_A).put("name", NAME_A).put("place", "book.sqlite");
    list.addObject()
        .put("id", ID_B)
        .put("name", NAME_B)
        .put("place", "books/" + ID_B + "/book.sqlite");
    root.putObject("lastUsed");
    Files.write(data.resolve("books.json"), JSON.writeValueAsBytes(root));
  }

  /** Writes the key file as an operator would, in a folder outside the data folder. */
  private void writeKeyFile(String content) throws Exception {
    Path dir = Files.createDirectories(keys.resolve(KEY_DIR));
    keyFile = Files.writeString(dir.resolve("book.key"), content);
    if (keyFile.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
    }
  }

  /** Both books' keys, one a line. */
  private String bothKeys(boolean aFirst) {
    return aFirst ? keyA + "\n" + keyB + "\n" : keyB + "\n" + keyA + "\n";
  }

  // ---- starting and serving ----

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
        NetworkAccess.DEFAULT,
        true,
        false,
        false,
        keyFile);
  }

  private void start() {
    stop();
    books =
        Books.start(
            config(),
            log,
            Locale.forLanguageTag("en-AU"),
            () -> new UnlockThrottle(() -> FROZEN_NANOS));
  }

  private void serve() {
    start();
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(
            config(), log, tracker, null, books, Clock.systemDefaultZone(), cfg -> {});
    app.start("127.0.0.1", 0);
  }

  private void stop() {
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

  private BookState state(String id) {
    return books.served(id).status().state();
  }

  private void assertStates(BookState a, BookState b) {
    assertEquals(a, state(ID_A), "book A");
    assertEquals(b, state(ID_B), "book B");
  }

  private void assertPasswordUnlocks(String id) {
    BookStatus s =
        books.served(id).holder().unlock(PasswordKey.utf8Nfc(PASSWORD), null, "192.0.2.1", true);
    assertEquals(BookState.UNLOCKED, s.state());
  }

  // ---- the log ----

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  private List<String> events(String event) {
    return logged().lines().filter(line -> (line + " ").contains(event)).toList();
  }

  private void assertInvalidLinesReported(int count) {
    List<String> reported = events(INVALID_LINES);
    assertEquals(1, reported.size(), logged());
    List<String> fields = List.of(reported.get(0).split(" "));
    assertEquals(1, fields.stream().filter(f -> f.endsWith("=MACHINE_KEY_INVALID")).count());
    assertEquals(
        List.of("count=" + count),
        fields.stream().filter(f -> f.startsWith("count=")).toList(),
        reported.get(0));
  }

  // ---- http ----

  private JsonNode send(String method, String path, String id, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header(Books.HEADER, id);
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode(), r.body());
    return JSON.readTree(r.body());
  }

  /** Replaces a book's recovery key; returns whether its machine key was said to stop working. */
  private boolean replaceRecoveryKey(String id) throws Exception {
    JsonNode begun =
        send("POST", "/api/book/rotate/key", id, "{\"password\":\"" + PASSWORD + "\"}");
    String recovery = begun.required("recoveryKey").asText();
    String group = recovery.substring(recovery.length() - 4);
    String issuanceId = begun.required("issuanceId").asText();
    send(
        "POST",
        "/api/book/rotate",
        id,
        "{\"issuanceId\":\"" + issuanceId + "\",\"lastGroup\":\"" + group + "\"}");
    assertFalse(logged().contains(recovery), "the recovery key in the log");
    return begun.required("machineKeyDropped").booleanValue();
  }

  private boolean machineKeyPresent(String id) throws Exception {
    return send("GET", "/api/book/machine-key", id, null).required("present").asBoolean();
  }

  // ---- at start ----

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aFileWithBothBooksKeysUnlocksBothAtStartInEitherOrder(boolean aFirst) throws Exception {
    writeKeyFile(bothKeys(aFirst));
    start();

    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);
    assertEquals(List.of(), events(INVALID_LINES));
  }

  @Test
  void aBookThatNoKeyOpensStartsLockedAndStillUnlocksWithItsPassword() throws Exception {
    writeKeyFile(keyB + "\n");
    start();

    assertStates(BookState.LOCKED, BookState.UNLOCKED);
    assertPasswordUnlocks(ID_A);
  }

  @Test
  void aKeyBrokenOverSeveralLinesWithSpacesAndBlankLinesStillUnlocksItsBook() throws Exception {
    String[] groups = keyB.split("-");
    StringBuilder broken = new StringBuilder("\r\n");
    for (int i = 0, size = 1; i < groups.length; i += size, size = 3 - size) {
      broken.append("  ").append(groups[i]);
      if (size == 2 && i + 1 < groups.length) {
        broken.append(' ').append(groups[i + 1]);
      }
      broken.append("  \r\n\r\n");
    }
    writeKeyFile(broken.toString());
    start();

    assertStates(BookState.LOCKED, BookState.UNLOCKED);
    assertEquals(List.of(), events(INVALID_LINES));
  }

  @Test
  void aLineThatIsNotAKeyIsReportedByCountAndTheOtherKeysStillWork() throws Exception {
    writeKeyFile(keyA + "\n" + BAD_LINE + "\n\n" + keyB + "\n");
    start();

    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);
    assertInvalidLinesReported(1);
    assertEquals(List.of(), events(UNLOCK_FAILED));
  }

  /** The stray key with its last, check, character changed. */
  private String mistypedKey() {
    String key = strayKey();
    String broken = key.substring(0, key.length() - 1) + (key.endsWith("A") ? 'B' : 'A');
    made.add(broken);
    return broken;
  }

  @Test
  void aKeyWithAWrongLastCharacterIsReportedByCountAndTheOtherKeysStillWork() throws Exception {
    writeKeyFile(keyA + "\n" + mistypedKey() + "\n" + keyB + "\n");
    start();

    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);
    assertInvalidLinesReported(1);
    assertEquals(List.of(), events(UNLOCK_FAILED));
  }

  @Test
  void everyNonBlankLineThatIsNotAKeyIsCountedInOneEvent() throws Exception {
    writeKeyFile(BAD_LINE + "\r\n" + keyA + "\r\n   \r\n" + keyB + "\r\n" + mistypedKey() + "\r\n");
    start();

    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);
    assertInvalidLinesReported(2);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void tryingAnotherBooksKeyFirstIsNotLoggedAsAFailedUnlock(boolean aFirst) throws Exception {
    writeKeyFile(bothKeys(aFirst));
    start();

    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);
    assertEquals(List.of(), events(UNLOCK_FAILED));
  }

  @Test
  void aBookThatNoKeyInTheFileOpensLogsOneFailedUnlock() throws Exception {
    writeKeyFile(strayKey() + "\n" + keyB + "\n");
    start();

    assertStates(BookState.LOCKED, BookState.UNLOCKED);
    assertEquals(1, events(UNLOCK_FAILED).size(), logged());
  }

  // ---- replacing a recovery key ----

  @ParameterizedTest
  @ValueSource(strings = {ID_A, ID_B})
  void replacingABooksRecoveryKeyKeepsItsOwnMachineKeyFromTheFile(String id) throws Exception {
    writeKeyFile(bothKeys(true));
    serve();
    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);

    assertFalse(replaceRecoveryKey(id), "the machine key is kept");
    assertTrue(machineKeyPresent(id));

    start();
    assertStates(BookState.UNLOCKED, BookState.UNLOCKED);
  }

  @Test
  void replacingTheRecoveryKeyOfABookWhoseKeyIsNotInTheFileDropsItsMachineKey() throws Exception {
    writeKeyFile(strayKey() + "\n" + keyB + "\n");
    serve();
    assertStates(BookState.LOCKED, BookState.UNLOCKED);
    send("POST", "/api/book/unlock", ID_A, "{\"password\":\"" + PASSWORD + "\"}");

    assertTrue(replaceRecoveryKey(ID_A), "the answer says the machine key stops working");
    assertFalse(machineKeyPresent(ID_A));

    start();
    assertStates(BookState.LOCKED, BookState.UNLOCKED);
  }
}
