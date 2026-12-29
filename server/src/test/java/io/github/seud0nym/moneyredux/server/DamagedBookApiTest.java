package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A damaged book over HTTP (issue #527): the server starts, serves nothing from it, and a restore
 * sets it aside. Synthetic data, canary strings: none may reach a log or an error body.
 */
class DamagedBookApiTest {

  private static final String PASSWORD = "CANARY_PASSWORD_2f9a";
  private static final String BACKUP_PASSWORD = "CANARY_BACKUP_PASSWORD_1c47";
  private static final String WRONG_BACKUP_PASSWORD = "CANARY_WRONG_BACKUP_PASSWORD_7a0e";
  private static final String CANARY_PAYEE = "CANARY_PAYEE_BACKUP_d52b";
  private static final String CANARY_DIR = "CANARY_DAMAGED_API_DIR_4b7f";
  private static final String SOURCE_DIR = "CANARY_SOURCE_DIR_c981";
  private static final String BOOK_NAME = "CANARY_BOOK_NAME_30aa.sqlite";
  private static final String UPLOAD_NAME = "CANARY_UPLOAD_NAME_66f2.age";
  private static final String BOUNDARY = "moneyredux-test-boundary-5e1d";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final byte[] DAMAGED = "CANARY_NOT_A_BOOK_6b1d ".repeat(10).getBytes(UTF_8);
  private static final byte[] WAL = "CANARY_WAL_0f4c".getBytes(UTF_8);

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private Path dataDir;
  private Path bookFile;
  private BookHolder holder;
  private Javalin app;
  private WindowTracker tracker;

  private record Resp(int status, byte[] bytes, HttpHeaders headers) {
    String body() {
      return new String(bytes, UTF_8);
    }

    JsonNode json() throws Exception {
      return new ObjectMapper().readTree(bytes);
    }
  }

  @AfterEach
  void stop() {
    stopServer();
  }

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

  /** Serves {@code file}, with the data folder beside it. */
  private void start(Path file) {
    bookFile = file;
    dataDir = file.getParent().resolve("data");
    restart();
  }

  private void restart() {
    stopServer();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            dataDir,
            true,
            tmp.resolve("logs"),
            bookFile,
            Duration.ofSeconds(15));
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> FROZEN_NANOS));
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(c, log, tracker, null, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  // ---- fixtures ----

  private Path bookPath() {
    return tmp.resolve(CANARY_DIR).resolve(BOOK_NAME);
  }

  private Path sourcePath() {
    return tmp.resolve(SOURCE_DIR).resolve(BOOK_NAME);
  }

  private static Path sibling(Path file, String suffix) {
    return file.resolveSibling(file.getFileName() + suffix);
  }

  private static void addCanaryPayee(Book book) throws Exception {
    try (Connection c = book.connection();
        PreparedStatement ps = c.prepareStatement("insert into payee (uid, name) values (?, ?)")) {
      ps.setString(1, Uid.next());
      ps.setString(2, CANARY_PAYEE);
      ps.executeUpdate();
    }
  }

  private Path plainBook(Path file) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book b = Book.create(file, log)) {
      addCanaryPayee(b);
    }
    return file;
  }

  private Path encryptedBook(Path file) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book b = Book.create(file, key, log)) {
      addCanaryPayee(b);
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    return file;
  }

  /** A file at the book's place that is no book, served. */
  private Path startDamaged() throws Exception {
    Path file = bookPath();
    Files.createDirectories(file.getParent());
    Files.write(file, DAMAGED);
    start(file);
    return file;
  }

  /** A plain book's backup, made before the damaged book is served. */
  private byte[] plainBackup() throws Exception {
    start(plainBook(sourcePath()));
    return backup();
  }

  private byte[] backup() throws Exception {
    Resp r = post("/api/book/backup", backupJson());
    assertEquals(200, r.status(), r.body());
    return r.bytes();
  }

  private static String backupJson() {
    return "{\"backupPassword\":\"" + BACKUP_PASSWORD + "\",\"password\":\"" + PASSWORD + "\"}";
  }

  // ---- http ----

  private Resp send(HttpRequest.Builder b) throws Exception {
    HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private HttpRequest.Builder request(String path) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
  }

  private Resp post(String path, String body) throws Exception {
    return send(
        request(path)
            .header("Content-Type", "application/json")
            .POST(
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body)));
  }

  private Resp get(String path) throws Exception {
    return send(request(path).GET());
  }

  private static Map<String, String> fields(String... namesAndValues) {
    Map<String, String> m = new LinkedHashMap<>();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      m.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return m;
  }

  /** POSTs a restore; a null file omits the file part. The file goes last. */
  private Resp restore(byte[] file, Map<String, String> fields, boolean marker) throws Exception {
    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (var f : fields.entrySet()) {
      body.write(
          ("--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\""
                  + f.getKey()
                  + "\"\r\n\r\n"
                  + f.getValue()
                  + "\r\n")
              .getBytes(UTF_8));
    }
    if (file != null) {
      body.write(
          ("--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                  + UPLOAD_NAME
                  + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
              .getBytes(UTF_8));
      body.write(file);
      body.write("\r\n".getBytes(UTF_8));
    }
    body.write(("--" + BOUNDARY + "--\r\n").getBytes(UTF_8));
    HttpRequest.Builder b =
        request("/api/book/restore")
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
    if (marker) {
      b.header("X-MoneyRedux-Request", "test");
    }
    return send(b);
  }

  private Resp restore(byte[] file, String... namesAndValues) throws Exception {
    return restore(file, fields(namesAndValues), true);
  }

  private Resp restoreAs(byte[] backup, String confirmReplace) throws Exception {
    return restore(backup, "backupPassword", BACKUP_PASSWORD, "confirmReplace", confirmReplace);
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
    assertFalse(r.body().contains("CANARY"), "a canary in an error body");
  }

  private void assertState(Resp r, String state, boolean encrypted) throws Exception {
    assertEquals(200, r.status(), r.body());
    assertEquals(state, r.json().get("state").asText());
    assertEquals(encrypted, r.json().get("encrypted").asBoolean());
  }

  private void assertNothingLogged() {
    assertFalse(logBuffer.toString(UTF_8).contains("CANARY"), "a canary in the log");
  }

  private String servedPayees() throws Exception {
    Resp r = get("/api/payees");
    assertEquals(200, r.status(), r.body());
    return r.body();
  }

  private int replacements() throws Exception {
    return get("/api/book/state").json().required("replacements").intValue();
  }

  /** The books kept beside {@code file} under {@code infix}, without their key files and logs. */
  private static List<Path> kept(Path file, String infix) throws IOException {
    String prefix = file.getFileName() + infix;
    try (Stream<Path> all = Files.list(file.getParent())) {
      return all.filter(p -> p.getFileName().toString().startsWith(prefix))
          .filter(p -> !p.getFileName().toString().matches(".*(\\.keys|-wal|-shm|-journal)"))
          .sorted()
          .toList();
    }
  }

  // ---- while damaged ----

  @Test
  void theStateRouteSaysDamagedAndNotEncrypted() throws Exception {
    startDamaged();
    assertState(get("/api/book/state"), "DAMAGED", false);
    assertNothingLogged();
  }

  @Test
  void everyRouteThatNeedsTheBookAnswersBookDamaged() throws Exception {
    Path file = startDamaged();

    assertError(get("/api/accounts"), 423, "BOOK_DAMAGED");
    assertError(get("/api/payees"), 423, "BOOK_DAMAGED");
    assertError(
        post("/api/book/unlock", "{\"password\":\"" + PASSWORD + "\"}"), 423, "BOOK_DAMAGED");
    assertError(post("/api/book/lock", null), 423, "BOOK_DAMAGED");
    assertError(post("/api/book/backup", backupJson()), 423, "BOOK_DAMAGED");

    assertArrayEquals(DAMAGED, Files.readAllBytes(file));
    assertNothingLogged();
  }

  @Test
  void theApiDescriptionSaysWhichRoutesAnswerBookDamaged() throws Exception {
    startDamaged();
    int routes = 0;
    for (JsonNode path : get("/api/openapi.json").json().required("paths")) {
      for (JsonNode operation : path) {
        String id = operation.path("operationId").asText();
        String description = operation.path("description").asText();
        // A restore is what a damaged book is for, and it can be deleted.
        if ((description.contains("BOOK_LOCKED")
                && !Set.of("restoreBook", "getBookDeletion", "deleteBook").contains(id))
            || id.equals("lockBook")) {
          assertTrue(description.contains("BOOK_DAMAGED"), id);
          assertTrue(operation.required("responses").has("423"), id);
          routes++;
        }
      }
    }
    assertTrue(routes > 10, "the book's routes are described");
  }

  @Test
  void setupDoesNotMakeABookOverADamagedOne() throws Exception {
    Path file = startDamaged();
    assertError(
        post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"), 409, "BOOK_EXISTS");
    assertArrayEquals(DAMAGED, Files.readAllBytes(file));
    assertState(get("/api/book/state"), "DAMAGED", false);
    assertNothingLogged();
  }

  // ---- restore over a damaged book ----

  @Test
  void aRestoreOverADamagedBookNeedsConfirmReplaceDamaged() throws Exception {
    byte[] backup = plainBackup();
    Path file = startDamaged();

    assertError(restore(backup, "backupPassword", BACKUP_PASSWORD), 409, "BOOK_EXISTS");
    assertError(restoreAs(backup, "true"), 409, "BOOK_EXISTS");
    assertError(restoreAs(backup, "locked"), 409, "BOOK_EXISTS");

    assertArrayEquals(DAMAGED, Files.readAllBytes(file));
    assertEquals(List.of(), kept(file, ".set-aside-"));
    assertEquals(List.of(), kept(file, ".replaced-"));
    assertState(get("/api/book/state"), "DAMAGED", false);
    assertNothingLogged();
  }

  @Test
  void aRestoreSetsTheDamagedFileAndItsLogAsideAndServesTheBackup() throws Exception {
    byte[] backup = plainBackup();
    Path file = bookPath();
    Files.createDirectories(file.getParent());
    Files.write(sibling(file, "-wal"), WAL);
    Files.write(sibling(file, "-shm"), WAL);
    startDamaged();
    int before = replacements();

    assertState(restoreAs(backup, "damaged"), "UNLOCKED", false);

    assertEquals(before + 1, replacements());
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    List<Path> aside = kept(file, ".set-aside-");
    assertEquals(1, aside.size());
    assertArrayEquals(DAMAGED, Files.readAllBytes(aside.get(0)));
    assertArrayEquals(WAL, Files.readAllBytes(sibling(aside.get(0), "-wal")));
    assertFalse(Files.exists(KeyFile.pathFor(aside.get(0))), "there was no key file");
    restart();
    assertState(get("/api/book/state"), "UNLOCKED", false);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  @Test
  void theSetAsideFileIsNeverDeletedByLaterRestores() throws Exception {
    byte[] backup = plainBackup();
    Path file = startDamaged();
    assertState(restoreAs(backup, "damaged"), "UNLOCKED", false);
    List<Path> aside = kept(file, ".set-aside-");

    assertState(restoreAs(backup, "true"), "UNLOCKED", false);
    assertState(restoreAs(backup, "true"), "UNLOCKED", false);

    assertTrue(kept(file, ".set-aside-").containsAll(aside));
    assertArrayEquals(DAMAGED, Files.readAllBytes(aside.get(0)));
    assertNothingLogged();
  }

  /** Cut short by a little, and to less than the bytes that tell an encrypted file from a plain. */
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aTruncatedEncryptedBookIsSetAsideWithItsKeyFile(boolean toAFewBytes) throws Exception {
    start(encryptedBook(sourcePath()));
    assertState(post("/api/book/unlock", "{\"password\":\"" + PASSWORD + "\"}"), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = encryptedBook(bookPath());
    byte[] whole = Files.readAllBytes(file);
    byte[] truncated = Arrays.copyOf(whole, toAFewBytes ? 10 : whole.length - 100);
    Files.write(file, truncated);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));
    start(file);
    assertState(get("/api/book/state"), "DAMAGED", false);
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(file)));

    assertState(
        restore(
            backup,
            "backupPassword",
            BACKUP_PASSWORD,
            "password",
            PASSWORD,
            "confirmReplace",
            "damaged"),
        "UNLOCKED",
        true);

    Path aside = kept(file, ".set-aside-").get(0);
    assertArrayEquals(truncated, Files.readAllBytes(aside));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(aside)));
    restart();
    assertState(get("/api/book/state"), "LOCKED", true);
    assertState(post("/api/book/unlock", "{\"password\":\"" + PASSWORD + "\"}"), "UNLOCKED", true);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  @Test
  void aFailedRestoreLeavesTheBookDamagedAndTheFileAsItWas() throws Exception {
    byte[] backup = plainBackup();
    Path file = startDamaged();

    assertError(
        restore(backup, "backupPassword", WRONG_BACKUP_PASSWORD, "confirmReplace", "damaged"),
        401,
        "BACKUP_PASSWORD_WRONG");

    assertState(get("/api/book/state"), "DAMAGED", false);
    assertArrayEquals(DAMAGED, Files.readAllBytes(file));
    assertEquals(List.of(), kept(file, ".set-aside-"));
    assertNothingLogged();
  }

  @Test
  void aRestoreConfirmedForADamagedBookIsNotMadeOverAnOpenOrALockedOne() throws Exception {
    byte[] backup = plainBackup();
    Path open = plainBook(bookPath());
    start(open);
    assertError(restoreAs(backup, "damaged"), 409, "BOOK_EXISTS");
    assertEquals(List.of(), kept(open, ".set-aside-"));
    assertEquals(List.of(), kept(open, ".replaced-"));

    Path locked = encryptedBook(tmp.resolve(CANARY_DIR).resolve("locked").resolve(BOOK_NAME));
    byte[] book = Files.readAllBytes(locked);
    start(locked);
    assertError(restoreAs(backup, "damaged"), 409, "BOOK_EXISTS");
    assertState(get("/api/book/state"), "LOCKED", true);
    assertArrayEquals(book, Files.readAllBytes(locked));
    assertEquals(List.of(), kept(locked, ".set-aside-"));
    assertNothingLogged();
  }
}
