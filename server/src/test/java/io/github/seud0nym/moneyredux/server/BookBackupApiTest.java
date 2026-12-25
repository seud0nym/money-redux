package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import io.github.seud0nym.moneyredux.server.book.RecoveryKey;
import io.javalin.Javalin;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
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
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Full backup and restore of a book, plain or encrypted with its key file, over HTTP (issue #277;
 * docs/schema-design.md D13, D18.2, D18.3, D18.7). Written from the acceptance criteria before the
 * feature. Synthetic data, canary strings: no password, recovery key, payee, folder or file name
 * may reach a log or an error body.
 */
class BookBackupApiTest {

  private static final String PASSWORD = "CANARY_PASSWORD_2f9a";
  private static final String NEW_PASSWORD = "CANARY_NEW_PASSWORD_b603";
  private static final String WRONG_PASSWORD = "CANARY_WRONG_PASSWORD_95de";
  private static final String BACKUP_PASSWORD = "CANARY_BACKUP_PASSWORD_1c47";
  private static final String WRONG_BACKUP_PASSWORD = "CANARY_WRONG_BACKUP_PASSWORD_7a0e";
  private static final String CANARY_PAYEE = "CANARY_PAYEE_BACKUP_d52b";
  private static final String LATER_PAYEE = "CANARY_PAYEE_LATER_8e13";
  private static final String CANARY_DIR = "CANARY_BACKUP_API_DIR_4b7f";
  private static final String FRESH_DIR = "CANARY_FRESH_MACHINE_DIR_c981";
  private static final String BOOK_NAME = "CANARY_BOOK_NAME_30aa.sqlite";
  private static final String UPLOAD_NAME = "CANARY_UPLOAD_NAME_66f2.age";
  private static final String BOUNDARY = "moneyredux-test-boundary-5e1d";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(UTF_8);

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> secrets = new ArrayList<>();
  private Path dataDir;
  private Path bookFile;
  private BookHolder holder;
  private Javalin app;
  private WindowTracker tracker;

  /** As the standalone window: the open book's password is neither asked for nor sent. */
  private static final BookHolder.Retyped NOT_ASKED =
      new BookHolder.Retyped(null, false, "127.0.0.1", true);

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
    holder = BookStarter.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> FROZEN_NANOS));
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(c, log, tracker, null, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  // ---- fixtures ----

  private Path bookPath() {
    return tmp.resolve(CANARY_DIR).resolve(BOOK_NAME);
  }

  /** A path for another machine: its own folder, with no book yet. */
  private Path freshPath() {
    return tmp.resolve(FRESH_DIR).resolve(BOOK_NAME);
  }

  private static void addCanaryPayee(Book book) throws Exception {
    try (Connection c = book.connection();
        PreparedStatement ps = c.prepareStatement("insert into payee (uid, name) values (?, ?)")) {
      ps.setString(1, io.github.seud0nym.moneyredux.server.book.Uid.next());
      ps.setString(2, CANARY_PAYEE);
      ps.executeUpdate();
    }
  }

  /** A plain book with one canary payee. */
  private Path plainBook(Path file) throws Exception {
    Files.createDirectories(file.getParent());
    try (Book b = Book.create(file, log)) {
      addCanaryPayee(b);
    }
    return file;
  }

  /** An encrypted book with one canary payee and its key file (PASSWORD); returns the data key. */
  private byte[] encryptedBook(Path file) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book b = Book.create(file, key, log)) {
      addCanaryPayee(b);
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    secrets.add(recoveryOf(key));
    secrets.add(recoveryOf(key).replace("-", ""));
    secrets.add(HexFormat.of().formatHex(key));
    return key;
  }

  private static String recoveryOf(byte[] key) {
    return new String(RecoveryKey.format(key));
  }

  /** The payee names in the closed book file, read with its key (null for a plain book). */
  private List<String> payeesOnDisk(Path file, byte[] key) throws Exception {
    List<String> names = new ArrayList<>();
    try (Book b = key == null ? Book.open(file, log) : Book.open(file, key, log);
        Connection c = b.connection();
        PreparedStatement ps = c.prepareStatement("select name from payee order by name");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        names.add(rs.getString(1));
      }
    }
    return names;
  }

  private static boolean startsLikePlainSqlite(Path file) throws Exception {
    try (var in = Files.newInputStream(file)) {
      return Arrays.equals(in.readNBytes(SQLITE_HEADER.length), SQLITE_HEADER);
    }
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

  private static String q(String s) {
    return "\"" + s + "\"";
  }

  private Resp unlock(String password) throws Exception {
    return post("/api/book/unlock", "{\"password\":" + q(password) + "}");
  }

  private Resp backupRequest(String json) throws Exception {
    return post("/api/book/backup", json);
  }

  /**
   * What server mode wants for an encrypted book; for a plain one the book's password is unused.
   */
  private static String backupJson(String bookPassword) {
    return "{\"backupPassword\":" + q(BACKUP_PASSWORD) + ",\"password\":" + q(bookPassword) + "}";
  }

  /** A successful backup's bytes, with BACKUP_PASSWORD, of a book whose password is PASSWORD. */
  private byte[] backup() throws Exception {
    return backup(PASSWORD);
  }

  private byte[] backup(String bookPassword) throws Exception {
    Resp r = backupRequest(backupJson(bookPassword));
    assertEquals(200, r.status(), r.body());
    return r.bytes();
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

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
    assertNoCanary(r.body(), "an error body");
  }

  private void assertState(Resp r, String state, boolean encrypted) throws Exception {
    assertEquals(200, r.status(), r.body());
    assertEquals(state, r.json().get("state").asText());
    assertEquals(encrypted, r.json().get("encrypted").asBoolean());
  }

  private void assertRestored(Resp r, boolean encrypted) throws Exception {
    assertState(r, "UNLOCKED", encrypted);
    assertFalse(r.json().get("recoveryKeyPending").asBoolean());
  }

  private void assertNoCanary(String text, String where) {
    for (String s :
        List.of(
            PASSWORD,
            NEW_PASSWORD,
            WRONG_PASSWORD,
            BACKUP_PASSWORD,
            WRONG_BACKUP_PASSWORD,
            CANARY_PAYEE,
            LATER_PAYEE,
            CANARY_DIR,
            FRESH_DIR,
            BOOK_NAME,
            UPLOAD_NAME)) {
      assertFalse(text.contains(s), where + " holds a canary of length " + s.length());
    }
    for (String s : secrets) {
      assertFalse(text.contains(s), where + " holds a key of length " + s.length());
    }
  }

  private void assertNothingLogged() {
    assertNoCanary(logBuffer.toString(UTF_8), "the log");
  }

  private String servedPayees() throws Exception {
    Resp payees = get("/api/payees");
    assertEquals(200, payees.status(), payees.body());
    return payees.body();
  }

  private void addLaterPayee() throws Exception {
    Resp r = post("/api/payees", "{\"name\":" + q(LATER_PAYEE) + "}");
    assertEquals(201, r.status(), r.body());
  }

  private static void assertNoRekeyFiles(Path file) {
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".rekey")));
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".keys.new")));
  }

  /** Every entry under the data folder's import-tmp, relative to it. */
  private List<String> tempEntries() throws IOException {
    Path root = dataDir.resolve("import-tmp");
    if (!Files.exists(root)) {
      return List.of();
    }
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(p -> !p.equals(root))
          .map(p -> root.relativize(p).toString())
          .sorted()
          .toList();
    }
  }

  /** The server may delete an upload's spool file just after it has answered, so wait a little. */
  private void assertNoTempLeft(List<String> before) throws Exception {
    for (int i = 0; i < 100 && !tempEntries().equals(before); i++) {
      Thread.sleep(20);
    }
    assertEquals(before, tempEntries(), "a temporary file was left in import-tmp");
  }

  // ---- backup ----

  @Test
  void backupOfAnEncryptedBookIsAnAgeFileWithNothingReadableInIt() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    List<String> temp = tempEntries();

    Resp r = backupRequest(backupJson(PASSWORD));

    assertEquals(200, r.status(), r.body());
    assertEquals("application/octet-stream", r.headers().firstValue("Content-Type").orElse(""));
    assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
    String disposition = r.headers().firstValue("Content-Disposition").orElse("");
    assertTrue(disposition.startsWith("attachment"), disposition);
    assertTrue(disposition.contains("money-redux-backup.age"), disposition);
    assertFalse(disposition.contains("CANARY"), "the book's name is not used");
    String text = new String(r.bytes(), ISO_8859_1);
    assertTrue(text.startsWith("age-encryption.org/v1\n-> scrypt "), "an age v1 scrypt file");
    assertFalse(text.contains(CANARY_PAYEE), "no row text in clear");
    assertFalse(text.contains("SQLite format 3"), "no plain SQLite header");
    String keys = new String(Files.readAllBytes(KeyFile.pathFor(file)), ISO_8859_1);
    assertFalse(text.contains(keys), "the key file is not in clear");
    assertFalse(text.contains("fileKeyId"), "no key file text in clear");
    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  @Test
  void backupRefusesAMissingOrEmptyPasswordAndUnknownFields() throws Exception {
    start(plainBook(bookPath()));
    assertError(backupRequest("{}"), 400, "INVALID_REQUEST");
    assertError(backupRequest("{\"backupPassword\":\"\"}"), 400, "INVALID_REQUEST");
    assertError(
        backupRequest("{\"backupPassword\":" + q(BACKUP_PASSWORD) + ",\"extra\":true}"),
        400,
        "INVALID_REQUEST");
    assertNothingLogged();
  }

  @Test
  void aBackupTooLargeToRestoreIsRefusedAsSuch() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    List<String> temp = tempEntries();

    ApiException e =
        assertThrows(
            ApiException.class,
            () -> holder.backup(PasswordKey.utf8Nfc(BACKUP_PASSWORD), NOT_ASKED, 1024));

    assertEquals(409, e.status());
    assertEquals(ErrorCode.BACKUP_TOO_LARGE, e.code());
    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  @Test
  void backupNeedsAnOpenBook() throws Exception {
    Files.createDirectories(freshPath().getParent());
    start(freshPath());
    String json = "{\"backupPassword\":" + q(BACKUP_PASSWORD) + "}";
    assertError(backupRequest(json), 409, "NO_BOOK");

    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertError(backupRequest(json), 423, "BOOK_LOCKED");
    assertNothingLogged();
  }

  @Test
  void backupOfAnEncryptedBookWhoseKeyFileIsGoneIs409() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Files.delete(KeyFile.pathFor(file));
    List<String> temp = tempEntries();

    assertError(backupRequest(backupJson(PASSWORD)), 409, "BOOK_KEY_FILE_MISSING");
    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  // ---- restore onto a fresh machine ----

  @Test
  void anEncryptedBackupRestoresOnAFreshMachineWithTheBookPassword() throws Exception {
    Path source = bookPath();
    byte[] key = encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = freshPath();
    start(file);
    assertState(get("/api/book/state"), "NO_BOOK", false);
    List<String> temp = tempEntries();

    assertRestored(restore(backup, "backupPassword", BACKUP_PASSWORD, "password", PASSWORD), true);

    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertFalse(startsLikePlainSqlite(file), "the restored book is still encrypted");
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file)), "the key file is beside it");
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    stopServer();
    assertTrue(payeesOnDisk(file, key).contains(CANARY_PAYEE));
    restart();
    assertState(get("/api/book/state"), "LOCKED", true);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  @Test
  void anEncryptedBackupRestoresOnAFreshMachineWithTheRecoveryKey() throws Exception {
    Path source = bookPath();
    byte[] key = encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = freshPath();
    start(file);
    List<String> temp = tempEntries();

    assertRestored(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "recoveryKey", recoveryOf(key)), true);

    assertFalse(startsLikePlainSqlite(file));
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file)));
    assertNoTempLeft(temp);
    stopServer();
    assertTrue(payeesOnDisk(file, key).contains(CANARY_PAYEE));
    restart();
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aBackupMadeBeforeAPasswordChangeOpensWithTheOldPassword() throws Exception {
    Path source = bookPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    assertState(
        post(
            "/api/book/password",
            "{\"password\":" + q(PASSWORD) + ",\"newPassword\":" + q(NEW_PASSWORD) + "}"),
        "UNLOCKED",
        true);

    start(freshPath());
    assertError(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "password", NEW_PASSWORD),
        401,
        "UNLOCK_FAILED");
    assertRestored(restore(backup, "backupPassword", BACKUP_PASSWORD, "password", PASSWORD), true);

    restart();
    assertError(unlock(NEW_PASSWORD), 401, "UNLOCK_FAILED");
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aPlainBooksBackupRoundTrips() throws Exception {
    start(plainBook(bookPath()));
    List<String> sourceTemp = tempEntries();
    byte[] backup = backup();
    assertNoTempLeft(sourceTemp);
    String text = new String(backup, ISO_8859_1);
    assertTrue(text.startsWith("age-encryption.org/v1\n-> scrypt "));
    assertFalse(text.contains(CANARY_PAYEE), "the container encrypts a plain book too");

    Path file = freshPath();
    start(file);
    assertRestored(restore(backup, "backupPassword", BACKUP_PASSWORD), false);

    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertTrue(startsLikePlainSqlite(file));
    assertFalse(Files.exists(KeyFile.pathFor(file)));
    restart();
    assertState(get("/api/book/state"), "UNLOCKED", false);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  // ---- restore over an open book ----

  @Test
  void restoringOverAnOpenBookReplacesItsData() throws Exception {
    Path file = bookPath();
    byte[] key = encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();
    List<String> temp = tempEntries();

    assertRestored(
        restore(
            backup,
            "backupPassword",
            BACKUP_PASSWORD,
            "password",
            PASSWORD,
            "confirmReplace",
            "true",
            "currentPassword",
            PASSWORD),
        true);

    String payees = servedPayees();
    assertTrue(payees.contains(CANARY_PAYEE));
    assertFalse(payees.contains(LATER_PAYEE), "the row added after the backup is gone");
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    stopServer();
    assertFalse(payeesOnDisk(file, key).contains(LATER_PAYEE));
    assertNothingLogged();
  }

  @Test
  void restoringAPlainBackupOverAnEncryptedBookLeavesAPlainBookAndNoKeyFile() throws Exception {
    start(plainBook(freshPath()));
    byte[] backup = backup();

    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    addLaterPayee();

    assertRestored(
        restore(
            backup,
            "backupPassword",
            BACKUP_PASSWORD,
            "confirmReplace",
            "true",
            "currentPassword",
            PASSWORD),
        false);

    assertTrue(startsLikePlainSqlite(file));
    assertFalse(Files.exists(KeyFile.pathFor(file)), "no key file is left");
    assertNoRekeyFiles(file);
    assertFalse(servedPayees().contains(LATER_PAYEE));
    restart();
    assertState(get("/api/book/state"), "UNLOCKED", false);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  @Test
  void restoringAnEncryptedBackupOverAPlainBookLeavesAnEncryptedBookWithItsKeyFile()
      throws Exception {
    Path source = freshPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = plainBook(bookPath());
    start(file);
    addLaterPayee();

    assertRestored(
        restore(
            backup,
            "backupPassword",
            BACKUP_PASSWORD,
            "password",
            PASSWORD,
            "confirmReplace",
            "true"),
        true);

    assertFalse(startsLikePlainSqlite(file));
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file)));
    assertNoRekeyFiles(file);
    assertFalse(servedPayees().contains(LATER_PAYEE));
    restart();
    assertState(get("/api/book/state"), "LOCKED", true);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  // ---- refused and failed restores ----

  @Test
  void restoreOverAnOpenBookNeedsConfirmReplaceTrue() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));
    List<String> temp = tempEntries();

    assertError(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "password", PASSWORD),
        409,
        "BOOK_EXISTS");
    assertError(
        restore(
            backup,
            "backupPassword",
            BACKUP_PASSWORD,
            "password",
            PASSWORD,
            "confirmReplace",
            "false"),
        409,
        "BOOK_EXISTS");

    assertTrue(servedPayees().contains(LATER_PAYEE), "the live book is unchanged");
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(file)));
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    assertNothingLogged();
  }

  @Test
  void everyFailedRestoreLeavesTheLiveBookAndItsKeyFileAsTheyWere() throws Exception {
    Path file = bookPath();
    byte[] key = encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));
    List<String> temp = tempEntries();
    byte[] flipped = backup.clone();
    flipped[flipped.length / 2] ^= 0x01;
    byte[] truncated = Arrays.copyOf(backup, backup.length - 100);
    String otherRecovery = recoveryOf(BookUnlock.newDataKey());
    secrets.add(otherRecovery);

    String b = "backupPassword";
    String c = "confirmReplace";
    String o = "currentPassword";
    assertError(
        restore(backup, b, WRONG_BACKUP_PASSWORD, "password", PASSWORD, c, "true", o, PASSWORD),
        401,
        "BACKUP_PASSWORD_WRONG");
    assertError(
        restore(backup, b, BACKUP_PASSWORD, "password", WRONG_PASSWORD, c, "true", o, PASSWORD),
        401,
        "UNLOCK_FAILED");
    assertError(
        restore(backup, b, BACKUP_PASSWORD, "recoveryKey", otherRecovery, c, "true", o, PASSWORD),
        401,
        "UNLOCK_FAILED");
    assertError(
        restore(flipped, b, BACKUP_PASSWORD, "password", PASSWORD, c, "true", o, PASSWORD),
        400,
        "BACKUP_INVALID");
    assertError(
        restore(truncated, b, BACKUP_PASSWORD, "password", PASSWORD, c, "true", o, PASSWORD),
        400,
        "BACKUP_INVALID");

    assertTrue(servedPayees().contains(LATER_PAYEE), "the live book is still served");
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(file)));
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    stopServer();
    assertTrue(payeesOnDisk(file, key).contains(LATER_PAYEE));
    assertNothingLogged();
  }

  @Test
  void everyFailedRestoreWithNoBookLeavesNoBookOrKeyFile() throws Exception {
    Path source = bookPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = freshPath();
    Files.createDirectories(file.getParent());
    start(file);
    List<String> temp = tempEntries();
    byte[] flipped = backup.clone();
    flipped[flipped.length / 2] ^= 0x01;
    byte[] truncated = Arrays.copyOf(backup, backup.length / 2);
    byte[] notABackup = "CANARY_NOT_A_BACKUP_0f4c".getBytes(UTF_8);

    String b = "backupPassword";
    assertError(
        restore(backup, b, WRONG_BACKUP_PASSWORD, "password", PASSWORD),
        401,
        "BACKUP_PASSWORD_WRONG");
    assertError(
        restore(backup, b, BACKUP_PASSWORD, "password", WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    assertError(restore(backup, b, BACKUP_PASSWORD), 400, "BACKUP_BOOK_SECRET_NEEDED");
    assertError(
        restore(backup, b, BACKUP_PASSWORD, "recoveryKey", "CANARY-NOT-A-KEY"),
        400,
        "RECOVERY_KEY_INVALID");
    assertError(restore(flipped, b, BACKUP_PASSWORD, "password", PASSWORD), 400, "BACKUP_INVALID");
    assertError(
        restore(truncated, b, BACKUP_PASSWORD, "password", PASSWORD), 400, "BACKUP_INVALID");
    assertError(
        restore(notABackup, b, BACKUP_PASSWORD, "password", PASSWORD), 400, "BACKUP_INVALID");

    assertState(get("/api/book/state"), "NO_BOOK", false);
    assertFalse(Files.exists(file), "no book was made");
    assertFalse(Files.exists(KeyFile.pathFor(file)), "no key file was made");
    assertNoRekeyFiles(file);
    assertNoTempLeft(temp);
    assertFalse(logBuffer.toString(UTF_8).contains("CANARY-NOT-A-KEY"));
    assertFalse(logBuffer.toString(UTF_8).contains("CANARY_NOT_A_BACKUP_0f4c"));
    assertNothingLogged();
  }

  /** The backup is closed after it is checked and before its book takes the place. */
  @Test
  void aBookCopiedIntoTheEmptyPlaceWhileTheBackupIsCheckedIsKept() throws Exception {
    Path source = bookPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = freshPath();
    Files.createDirectories(file.getParent());
    start(file);
    byte[] other = "CANARY_ANOTHER_BOOK_0f4c".getBytes(UTF_8);
    InputStream in =
        new ByteArrayInputStream(backup) {
          @Override
          public void close() throws IOException {
            Files.write(file, other);
          }
        };

    ApiException e =
        assertThrows(
            ApiException.class,
            () ->
                holder.restore(
                    () -> in,
                    PasswordKey.utf8Nfc(BACKUP_PASSWORD),
                    PasswordKey.utf8Nfc(PASSWORD),
                    null,
                    null,
                    NOT_ASKED));

    assertEquals(ErrorCode.BOOK_EXISTS, e.code());
    assertArrayEquals(other, Files.readAllBytes(file));
    assertFalse(Files.exists(KeyFile.pathFor(file)), "no key file was made");
    assertNoRekeyFiles(file);
    assertNothingLogged();
  }

  @Test
  void anUploadThatCannotBeClosedRestoresNothing() throws Exception {
    Path source = bookPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = freshPath();
    Files.createDirectories(file.getParent());
    start(file);
    InputStream in =
        new ByteArrayInputStream(backup) {
          @Override
          public void close() throws IOException {
            throw new IOException("CANARY_CLOSE_0f4c");
          }
        };

    ApiException e =
        assertThrows(
            ApiException.class,
            () ->
                holder.restore(
                    () -> in,
                    PasswordKey.utf8Nfc(BACKUP_PASSWORD),
                    PasswordKey.utf8Nfc(PASSWORD),
                    null,
                    null,
                    NOT_ASKED));

    assertEquals(ErrorCode.RESTORE_FAILED, e.code());
    assertFalse(Files.exists(file), "no book was made");
    assertNoRekeyFiles(file);
    assertFalse(logBuffer.toString(UTF_8).contains("CANARY_CLOSE_0f4c"));
    assertNothingLogged();
  }

  @Test
  void restoreRefusesAnIncompleteRequestOrOneWithoutTheRequestHeader() throws Exception {
    Path file = freshPath();
    Files.createDirectories(file.getParent());
    start(file);
    byte[] any = "CANARY_NOT_A_BACKUP_0f4c".getBytes(UTF_8);

    assertError(
        restore(any, fields("backupPassword", BACKUP_PASSWORD), false), 400, "INVALID_REQUEST");
    assertError(restore(null, "backupPassword", BACKUP_PASSWORD), 400, "INVALID_REQUEST");
    assertError(restore(any), 400, "INVALID_REQUEST");
    assertError(restore(any, "backupPassword", ""), 400, "INVALID_REQUEST");
    assertError(
        restore(
            any,
            "backupPassword",
            BACKUP_PASSWORD,
            "password",
            PASSWORD,
            "recoveryKey",
            recoveryOf(BookUnlock.newDataKey())),
        400,
        "INVALID_REQUEST");

    assertFalse(Files.exists(file));
    assertNothingLogged();
  }

  // ---- the book that is replaced (issue #375) ----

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

  private Resp restoreOverOpen(byte[] backup) throws Exception {
    return restore(
        backup,
        "backupPassword",
        BACKUP_PASSWORD,
        "password",
        PASSWORD,
        "confirmReplace",
        "true",
        "currentPassword",
        PASSWORD);
  }

  private Resp restoreOverLocked(byte[] backup) throws Exception {
    return restore(
        backup,
        "backupPassword",
        BACKUP_PASSWORD,
        "password",
        PASSWORD,
        "confirmReplace",
        "locked");
  }

  @Test
  void oneReplacedBookIsKeptWithItsKeyFileUntilTheNextRestore() throws Exception {
    Path file = bookPath();
    byte[] key = encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));

    assertRestored(restoreOverOpen(backup), true);

    List<Path> first = kept(file, ".replaced-");
    assertEquals(1, first.size());
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(first.get(0))));
    // A copy, so that opening it leaves what is kept as it was.
    Path opened = Files.createDirectories(tmp.resolve("opened")).resolve("book.db");
    Files.copy(first.get(0), opened);
    Files.copy(KeyFile.pathFor(first.get(0)), KeyFile.pathFor(opened));
    BookUnlock.withPassword(opened, PasswordKey.utf8Nfc(PASSWORD), log).close();
    assertTrue(payeesOnDisk(opened, key).contains(LATER_PAYEE), "with all that was entered");

    // A failed restore keeps the one that is there.
    assertError(
        restore(
            backup,
            "backupPassword",
            WRONG_BACKUP_PASSWORD,
            "confirmReplace",
            "true",
            "currentPassword",
            PASSWORD),
        401,
        "BACKUP_PASSWORD_WRONG");
    assertEquals(first, kept(file, ".replaced-"));

    assertRestored(restoreOverOpen(backup), true);
    List<Path> second = kept(file, ".replaced-");
    assertEquals(1, second.size(), "only the last one is kept");
    assertFalse(first.equals(second));
    assertFalse(Files.exists(KeyFile.pathFor(first.get(0))), "its key file went with it");
    assertEquals(List.of(), kept(file, ".set-aside-"));
    assertNothingLogged();
  }

  @Test
  void aPlainReplacedBookIsKeptWithoutAKeyFile() throws Exception {
    Path file = plainBook(bookPath());
    start(file);
    byte[] backup = backup();
    addLaterPayee();

    assertRestored(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "confirmReplace", "true"), false);

    Path was = kept(file, ".replaced-").get(0);
    assertFalse(Files.exists(KeyFile.pathFor(was)));
    assertTrue(payeesOnDisk(was, null).contains(LATER_PAYEE));
  }

  @Test
  void aBackupRestoresOverALockedBookWhichIsSetAsideForGood() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();
    assertState(post("/api/book/lock", null), "LOCKED", true);
    byte[] book = Files.readAllBytes(file);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));

    assertError(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "password", PASSWORD),
        409,
        "BOOK_EXISTS");
    assertError(
        restore(backup, "backupPassword", WRONG_BACKUP_PASSWORD, "confirmReplace", "locked"),
        401,
        "BACKUP_PASSWORD_WRONG");
    assertState(get("/api/book/state"), "LOCKED", true);
    assertArrayEquals(book, Files.readAllBytes(file));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(file)));
    assertEquals(List.of(), kept(file, ".set-aside-"));

    // Its own password is not asked for: it may be what was lost.
    assertRestored(restoreOverLocked(backup), true);

    assertFalse(servedPayees().contains(LATER_PAYEE));
    assertEquals(1, replacements(), "a window that missed the lock learns of it");
    List<Path> aside = kept(file, ".set-aside-");
    assertEquals(1, aside.size());
    assertArrayEquals(book, Files.readAllBytes(aside.get(0)));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(aside.get(0))));

    // Neither a restore over an open book nor one over another locked book deletes it.
    assertRestored(restoreOverOpen(backup), true);
    assertEquals(1, kept(file, ".replaced-").size());
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertRestored(restoreOverLocked(backup), true);
    assertTrue(kept(file, ".set-aside-").containsAll(aside));

    // The locked one was replaced without its password, so what was kept before it is safe too:
    // otherwise this restore, with the password of the book just put there, would delete it.
    assertRestored(restoreOverOpen(backup), true);
    List<Path> forGood = kept(file, ".set-aside-");
    assertEquals(3, forGood.size());
    for (Path p : forGood) {
      assertTrue(Files.exists(KeyFile.pathFor(p)), "each with its key file");
    }
    assertEquals(1, kept(file, ".replaced-").size());
    assertNothingLogged();
  }

  /** Another window may have put a book there, or locked it, since the user confirmed. */
  @Test
  void aRestoreConfirmedForALockedBookIsNotMadeOverAnOpenOneNorTheOtherWayRound() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();

    assertError(restoreOverLocked(backup), 409, "BOOK_EXISTS");
    assertTrue(servedPayees().contains(LATER_PAYEE), "the open book is unchanged");
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertError(restoreOverOpen(backup), 409, "BOOK_EXISTS");
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    assertTrue(servedPayees().contains(LATER_PAYEE));
    assertEquals(List.of(), kept(file, ".replaced-"));
    assertEquals(List.of(), kept(file, ".set-aside-"));
    assertNothingLogged();
  }

  /** So another window's plain book, which has no password to ask for, is not replaced either. */
  @Test
  void aRestoreConfirmedForALockedBookIsNotMadeOverAPlainOne() throws Exception {
    Path file = plainBook(bookPath());
    start(file);
    byte[] backup = backup();
    assertError(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "confirmReplace", "locked"),
        409,
        "BOOK_EXISTS");
    assertEquals(List.of(), kept(file, ".replaced-"));
    assertNothingLogged();
  }

  @Test
  void aRefusedRestoreDoesNotOpenTheUpload() throws Exception {
    start(plainBook(bookPath()));
    AtomicBoolean opened = new AtomicBoolean();

    ApiException e =
        assertThrows(
            ApiException.class,
            () ->
                holder.restore(
                    () -> {
                      opened.set(true);
                      return InputStream.nullInputStream();
                    },
                    PasswordKey.utf8Nfc(BACKUP_PASSWORD),
                    null,
                    null,
                    null,
                    NOT_ASKED));

    assertEquals(ErrorCode.BOOK_EXISTS, e.code());
    assertFalse(opened.get());
    assertNothingLogged();
  }

  /** Its key file is known to be its own, whatever has become of the book since it was locked. */
  @Test
  void aBookDamagedWhileItIsLockedIsSetAsideWithItsKeyFile() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    assertState(post("/api/book/lock", null), "LOCKED", true);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));
    byte[] damaged = "synthetic, not a book".getBytes(UTF_8);
    Files.write(file, damaged);

    assertRestored(restoreOverLocked(backup), true);

    Path aside = kept(file, ".set-aside-").get(0);
    assertArrayEquals(damaged, Files.readAllBytes(aside));
    assertArrayEquals(keys, Files.readAllBytes(KeyFile.pathFor(aside)));
    assertNothingLogged();
  }

  /** A file that is no longer a book, but has the shape of an encrypted one, starts locked. */
  @Test
  void aBackupRestoresOverADamagedBookAndItsWriteAheadLogGoesWithIt() throws Exception {
    Path source = freshPath();
    encryptedBook(source);
    start(source);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();

    Path file = bookPath();
    Files.createDirectories(file.getParent());
    byte[] damaged = new byte[8192];
    Arrays.fill(damaged, (byte) 0x5a);
    byte[] wal = "CANARY_WAL_0f4c".getBytes(UTF_8);
    Files.write(file, damaged);
    Files.write(file.resolveSibling(BOOK_NAME + "-wal"), wal);
    Files.write(file.resolveSibling(BOOK_NAME + "-shm"), wal);
    start(file);
    assertState(get("/api/book/state"), "LOCKED", true);

    assertRestored(restoreOverLocked(backup), true);

    assertTrue(servedPayees().contains(CANARY_PAYEE));
    Path aside = kept(file, ".set-aside-").get(0);
    assertArrayEquals(damaged, Files.readAllBytes(aside));
    assertArrayEquals(wal, Files.readAllBytes(aside.resolveSibling(aside.getFileName() + "-wal")));
    restart();
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertTrue(servedPayees().contains(CANARY_PAYEE));
    assertNothingLogged();
  }

  // ---- the open book's password in server mode (issue #375) ----

  @Test
  void serverModeBacksUpAnEncryptedBookOnlyWithItsPassword() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    String without = "{\"backupPassword\":" + q(BACKUP_PASSWORD) + "}";

    assertError(backupRequest(without), 400, "BOOK_PASSWORD_NEEDED");
    assertError(backupRequest(backupJson("")), 400, "INVALID_REQUEST");
    assertError(backupRequest(backupJson(WRONG_PASSWORD)), 401, "UNLOCK_FAILED");
    assertTrue(backup().length > 0);

    // Guesses are held back as an unlock's are.
    Resp last = null;
    for (int i = 0; i < 20 && (last == null || last.status() != 429); i++) {
      last = backupRequest(backupJson(WRONG_PASSWORD));
    }
    assertError(last, 429, "UNLOCK_THROTTLED");
    assertNothingLogged();
  }

  @Test
  void serverModeBacksUpAPlainBookWithoutAPassword() throws Exception {
    start(plainBook(bookPath()));
    Resp r = backupRequest("{\"backupPassword\":" + q(BACKUP_PASSWORD) + "}");
    assertEquals(200, r.status(), r.body());
  }

  @Test
  void serverModeRestoresOverAnOpenEncryptedBookOnlyWithThatBooksPassword() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    addLaterPayee();
    String b = "backupPassword";
    String c = "confirmReplace";
    String o = "currentPassword";

    assertError(
        restore(backup, b, BACKUP_PASSWORD, "password", PASSWORD, c, "true"),
        400,
        "BOOK_PASSWORD_NEEDED");
    assertError(
        restore(backup, b, BACKUP_PASSWORD, "password", PASSWORD, c, "true", o, ""),
        400,
        "INVALID_REQUEST");
    assertError(
        restore(backup, b, BACKUP_PASSWORD, "password", PASSWORD, c, "true", o, WRONG_PASSWORD),
        401,
        "BOOK_PASSWORD_WRONG");

    assertTrue(servedPayees().contains(LATER_PAYEE), "the open book is unchanged");
    assertEquals(List.of(), kept(file, ".replaced-"));
    assertRestored(restoreOverOpen(backup), true);
    assertNothingLogged();
  }

  @Test
  void theStandaloneWindowIsNotAskedForTheOpenBooksPassword() throws Exception {
    Path file = bookPath();
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    Path made = holder.backup(PasswordKey.utf8Nfc(BACKUP_PASSWORD), NOT_ASKED);
    byte[] backup = Files.readAllBytes(made);
    holder.discardBackup(made);
    holder.restore(
        () -> new ByteArrayInputStream(backup),
        PasswordKey.utf8Nfc(BACKUP_PASSWORD),
        PasswordKey.utf8Nfc(PASSWORD),
        null,
        BookState.UNLOCKED,
        NOT_ASKED);

    assertState(get("/api/book/state"), "UNLOCKED", true);
    assertEquals(1, replacements());
  }

  @Test
  void aBookOpenedWithItsRecoveryKeyIsBackedUpOnlyOnceItsPasswordIsKnownToOpenIt()
      throws Exception {
    byte[] key = encryptedBook(bookPath());
    // Another book's key file, with the same password: nothing about it can be told without one.
    KeyFile.create(BookUnlock.newDataKey(), PasswordKey.utf8Nfc(PASSWORD))
        .replace(bookPath(), KeyFile.read(bookPath(), log).fileKeyId(), log);
    start(bookPath());
    String recovery = recoveryOf(key);
    assertState(
        post("/api/book/unlock", "{\"recoveryKey\":" + q(recovery) + "}"), "UNLOCKED", true);
    ApiException unchecked =
        assertThrows(
            ApiException.class,
            () -> holder.backup(PasswordKey.utf8Nfc(BACKUP_PASSWORD), NOT_ASKED));
    assertEquals(ErrorCode.BACKUP_PASSWORD_UNCHECKED, unchecked.code());
    // The password typed again, as server mode asks, shows that the key file is another book's.
    assertError(backupRequest(backupJson(PASSWORD)), 409, "BOOK_KEY_FILE_INVALID");

    Resp changed =
        post(
            "/api/book/password",
            "{\"recoveryKey\":" + q(recovery) + ",\"newPassword\":" + q(NEW_PASSWORD) + "}");
    assertEquals(200, changed.status());
    byte[] backup = backup(NEW_PASSWORD);
    stopServer();
    start(freshPath());
    assertRestored(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "password", NEW_PASSWORD), true);
    assertNothingLogged();
  }

  @Test
  void aRestoreWithNoBookIsNotCountedAsAReplacement() throws Exception {
    start(plainBook(bookPath()));
    byte[] backup = backup();
    assertEquals(0, replacements());
    assertRestored(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "confirmReplace", "true"), false);
    assertEquals(1, replacements());
    assertRestored(
        restore(backup, "backupPassword", BACKUP_PASSWORD, "confirmReplace", "true"), false);
    assertEquals(2, replacements());
    stopServer();
    start(freshPath());
    assertRestored(restore(backup, "backupPassword", BACKUP_PASSWORD), false);
    assertEquals(0, replacements());
  }

  private int replacements() throws Exception {
    return new ObjectMapper()
        .readTree(get("/api/book/state").bytes())
        .required("replacements")
        .intValue();
  }

  @Test
  void aKeyFileThatCannotTakeItsPlaceIsReportedWithTheRestoredBookOpen() throws Exception {
    byte[] key = encryptedBook(freshPath());
    start(freshPath());
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] backup = backup();
    stopServer();
    encryptedBook(bookPath());
    start(bookPath());
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    // Something that cannot be replaced has the name of the open book's key file.
    Files.delete(KeyFile.pathFor(bookPath()));
    Path inTheWay = Files.createDirectory(KeyFile.pathFor(bookPath()));
    Files.createFile(inTheWay.resolve("entry"));

    ApiException e =
        assertThrows(
            ApiException.class,
            () ->
                holder.restore(
                    () -> new ByteArrayInputStream(backup),
                    PasswordKey.utf8Nfc(BACKUP_PASSWORD),
                    PasswordKey.utf8Nfc(PASSWORD),
                    null,
                    BookState.UNLOCKED,
                    NOT_ASKED));
    assertEquals(ErrorCode.RESTORE_KEY_FILE_PENDING, e.code());

    assertState(get("/api/book/state"), "UNLOCKED", true);
    assertEquals(1, replacements());
    assertEquals(List.of(CANARY_PAYEE), payeesOnDisk(bookPath(), key));
    assertNothingLogged();
  }
}
