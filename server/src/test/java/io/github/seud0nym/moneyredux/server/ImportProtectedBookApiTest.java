package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ExtractFailed;
import io.github.seud0nym.moneyredux.server.imports.Extraction;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.StagingSamples;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The first import from a Money file, when there is no book yet (issue #266; design D18.3, D18.5,
 * D18.10): the import makes the book, protected with the Money password, another password or none,
 * and the recovery key is claimed and confirmed afterwards. Synthetic data, canary strings: no
 * password, recovery key or claim token may reach a log.
 */
class ImportProtectedBookApiTest {

  private static final String MONEY_PASSWORD = "CANARY_PASSWORD_MONEY_266a";
  private static final String NEW_MONEY_PASSWORD = "CANARY_PASSWORD_CHANGED_266b";
  private static final String OTHER_PASSWORD = "CANARY_OTHER_PASSWORD_266c";
  private static final String BOOK_NAME = "CANARY_BOOK_NAME_266d";
  private static final String UPLOAD_NAME = "CANARY_UPLOAD_NAME_266e.mny";
  private static final String UPLOAD_CONTENT = "CANARY_FILE_CONTENT_266f";
  private static final String BOOK_DIR = "CANARY_BOOK_DIR_266g";
  private static final String BOUNDARY = "----CanaryBoundaryProtected266";
  private static final long LAST_MODIFIED = 1_700_000_000_000L;
  private static final String LAN = "192.168.1.20";
  private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.UTF_8);
  private static final Pattern RECOVERY_KEY =
      Pattern.compile("([0-9A-HJKMNP-TV-Z]{4}-){13}[0-9A-HJKMNP-TV-Z]{4}");

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<WebSocket> sockets = new ArrayList<>();
  private final FakeExtractor extractor = new FakeExtractor();

  private Path bookFile;
  private Path tempRoot;
  private Path stagingTemplate;
  private BookHolder holder;
  private WindowTracker tracker;
  private Javalin app;

  /** Network rules; null for the defaults. */
  private NetworkAccess access;

  /** Sent as {@code X-Forwarded-For} when set: a LAN client behind a trusted proxy. */
  private String forwardedFor;

  /**
   * Sent as {@code X-Forwarded-Proto} when set: what that proxy says of the client's connection.
   */
  private String forwardedProto;

  /** What one HTTP call returned. */
  private record Resp(int status, String body, HttpHeaders headers) {
    JsonNode json() throws Exception {
      return new ObjectMapper().readTree(body);
    }
  }

  /** A fake extractor: records the password, optionally blocks, then fails or copies staging. */
  private final class FakeExtractor implements Extractor {
    final List<String> passwords = new CopyOnWriteArrayList<>();
    final CountDownLatch entered = new CountDownLatch(1);
    volatile CountDownLatch gate;
    volatile RuntimeException failure;

    @Override
    public Extraction extract(
        Path money, String password, boolean fullAccountNumbers, Path workDir) {
      passwords.add(password);
      entered.countDown();
      CountDownLatch g = gate;
      if (g != null) {
        try {
          if (!g.await(20, TimeUnit.SECONDS)) {
            throw new IllegalStateException("gate never opened");
          }
        } catch (InterruptedException e) {
          throw new IllegalStateException(e);
        }
      }
      if (failure != null) {
        throw failure;
      }
      try {
        Path staging =
            Files.copy(
                stagingTemplate,
                workDir.resolve("staging.sqlite"),
                StandardCopyOption.REPLACE_EXISTING);
        Instant saved =
            Files.getLastModifiedTime(money).toInstant().truncatedTo(ChronoUnit.SECONDS);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + staging);
            PreparedStatement ps = c.prepareStatement("update meta set value = ? where key = ?")) {
          ps.setString(1, saved.toString());
          ps.setString(2, "source_mtime");
          ps.executeUpdate();
          ps.setString(1, saved.plusSeconds(3600).toString());
          ps.setString(2, "extracted_at");
          ps.executeUpdate();
        }
        return new Extraction(staging, null);
      } catch (IOException | SQLException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @AfterEach
  void stop() {
    if (extractor.gate != null) {
      extractor.gate.countDown();
    }
    for (WebSocket s : sockets) {
      s.abort();
    }
    stopServer();
  }

  // ---- server ----------------------------------------------------------------------------------

  private Config config() {
    Path logs = tmp.resolve("logs");
    Duration grace = Duration.ofSeconds(15);
    return access == null
        ? new Config(Mode.SERVER, "127.0.0.1", 0, tmp, true, logs, bookFile, grace)
        : new Config(Mode.SERVER, "127.0.0.1", 0, tmp, true, logs, bookFile, grace, access);
  }

  /** Starts a server with no book, whose imports use the fake extractor. */
  private void start() throws Exception {
    bookFile = tmp.resolve(BOOK_DIR).resolve("books.sqlite");
    tempRoot = tmp.resolve("import-temp");
    stagingTemplate =
        StagingSamples.minimal(
            Files.createDirectories(tmp.resolve("staging-template")), "template.sqlite");
    holder =
        new BookHolder(
            bookFile,
            log,
            Locale.forLanguageTag("en-AU"),
            b -> new ImportService(b, extractor, tempRoot, log),
            ImportService.prepareRoot(tempRoot, log),
            new UnlockThrottle(),
            BookState.NO_BOOK,
            false,
            null);
    holder.listIn(BookList.read(tmp, log), Uid.next());
    serve();
  }

  private void serve() {
    Config c = config();
    tracker = WindowTracker.counting();
    app = SignedInServer.create(c, log, tracker, null, holder, Clock.systemUTC(), cfg -> {});
    app.start(c.host(), 0);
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

  /** Stops the server and the book, and starts again over the same file, as a new process would. */
  private void restart() {
    stopServer();
    holder = OneBook.start(config(), log, Locale.forLanguageTag("en-AU"));
    serve();
  }

  // ---- http ------------------------------------------------------------------------------------

  private Resp send(String method, String path, String contentType, byte[] body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("X-MoneyRedux-Request", "1");
    if (contentType != null) {
      b.header("Content-Type", contentType);
    }
    if (forwardedFor != null) {
      b.header("X-Forwarded-For", forwardedFor);
    }
    if (forwardedProto != null) {
      b.header("X-Forwarded-Proto", forwardedProto);
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    // In every test: no password comes back, whatever the request was.
    assertFalse(r.body().contains("CANARY_PASSWORD"), "a password in a response to " + path);
    assertFalse(r.body().contains("CANARY_OTHER"), "a password in a response to " + path);
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String path) throws Exception {
    return send("GET", path, null, null);
  }

  private Resp post(String path, String body) throws Exception {
    return send(
        "POST",
        path,
        "application/json",
        body == null ? null : body.getBytes(StandardCharsets.UTF_8));
  }

  private static String obj(String name, String value) {
    return "{\"" + name + "\":\"" + value + "\"}";
  }

  /** The parts of a first import with the given Money password (null for none). */
  private static Map<String, String> parts(String moneyPassword) {
    Map<String, String> p = new LinkedHashMap<>();
    if (moneyPassword != null) {
      p.put("password", moneyPassword);
    }
    p.put("lastModified", String.valueOf(LAST_MODIFIED));
    p.put("baseCurrency", "AUD");
    p.put("bookName", BOOK_NAME);
    return p;
  }

  private static Map<String, String> with(Map<String, String> parts, String... namesAndValues) {
    for (int i = 0; i + 1 < namesAndValues.length; i += 2) {
      parts.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return parts;
  }

  private static Map<String, String> same() {
    return with(parts(MONEY_PASSWORD), "protection", "same");
  }

  private static Map<String, String> none() {
    return with(parts(MONEY_PASSWORD), "protection", "none", "confirmNotEncrypted", "true");
  }

  /** The parts of a re-import: none of the new-book parts. */
  private static Map<String, String> reimport(String moneyPassword) {
    Map<String, String> p = new LinkedHashMap<>();
    p.put("password", moneyPassword);
    p.put("lastModified", String.valueOf(LAST_MODIFIED));
    return p;
  }

  /** POSTs the multipart upload; the file goes last, as the web app sends it. */
  private Resp upload(Map<String, String> fields) throws Exception {
    StringBuilder b = new StringBuilder();
    fields.forEach(
        (name, value) ->
            b.append("--")
                .append(BOUNDARY)
                .append("\r\nContent-Disposition: form-data; name=\"")
                .append(name)
                .append("\"\r\n\r\n")
                .append(value)
                .append("\r\n"));
    b.append("--")
        .append(BOUNDARY)
        .append("\r\nContent-Disposition: form-data; name=\"file\"; filename=\"")
        .append(UPLOAD_NAME)
        .append("\"\r\nContent-Type: application/octet-stream\r\n\r\n")
        .append(UPLOAD_CONTENT)
        .append("\r\n--")
        .append(BOUNDARY)
        .append("--\r\n");
    return send(
        "POST",
        "/api/import",
        "multipart/form-data; boundary=" + BOUNDARY,
        b.toString().getBytes(StandardCharsets.UTF_8));
  }

  // ---- awaiting and asserting ------------------------------------------------------------------

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  private JsonNode info() throws Exception {
    Resp r = get("/api/import");
    assertEquals(200, r.status(), r.body());
    return r.json();
  }

  private boolean importStateIs(String state) {
    try {
      return info().get("status").get("state").asText().equals(state);
    } catch (Exception | AssertionError e) {
      return false;
    }
  }

  private JsonNode awaitFinished() throws Exception {
    await("the import to finish", () -> importStateIs("DONE") || importStateIs("FAILED"));
    return info().get("status");
  }

  /** Uploads, checks it was accepted and ran to DONE, and returns the 202 body. */
  private JsonNode importDone(Map<String, String> fields) throws Exception {
    if (!"none".equals(fields.get("protection"))) {
      assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    }
    Resp r = upload(fields);
    assertEquals(202, r.status(), r.body());
    JsonNode status = awaitFinished();
    assertEquals("DONE", status.get("state").asText(), status.toString());
    return r.json();
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
  }

  private void assertState(Resp r, String state, boolean encrypted, boolean pending)
      throws Exception {
    assertEquals(200, r.status(), r.body());
    assertEquals(state, r.json().get("state").asText(), r.body());
    assertEquals(encrypted, r.json().get("encrypted").asBoolean(), r.body());
    assertEquals(pending, r.json().path("recoveryKeyPending").asBoolean(), r.body());
  }

  private Resp state() throws Exception {
    return get("/api/book/state");
  }

  private Resp unlock(String password) throws Exception {
    return post("/api/book/unlock", obj("password", password));
  }

  private void lock() throws Exception {
    Resp r = post("/api/book/lock", null);
    assertEquals(200, r.status(), r.body());
    assertEquals("LOCKED", r.json().get("state").asText());
  }

  private Resp claim(String token) throws Exception {
    return post("/api/book/recovery-key/claim", obj("claimToken", token));
  }

  private String claimedKey(String token) throws Exception {
    Resp r = claim(token);
    assertEquals(200, r.status(), r.body());
    String key = r.json().get("recoveryKey").asText();
    assertTrue(RECOVERY_KEY.matcher(key).matches(), "14 groups of four");
    return key;
  }

  private Resp confirm(String lastGroup) throws Exception {
    return post("/api/book/recovery-key/confirm", obj("lastGroup", lastGroup));
  }

  private static String lastGroup(String key) {
    return key.substring(key.length() - 4);
  }

  private static String wrongGroup(String key) {
    String right = lastGroup(key);
    return (right.charAt(0) == 'A' ? 'B' : 'A') + right.substring(1);
  }

  private static boolean startsLikePlainSqlite(Path file) throws Exception {
    try (var in = Files.newInputStream(file)) {
      return Arrays.equals(in.readNBytes(SQLITE_HEADER.length), SQLITE_HEADER);
    }
  }

  private void assertNoBookAndNoKeyFile() {
    assertFalse(Files.exists(bookFile), "no book file");
    assertFalse(Files.exists(KeyFile.pathFor(bookFile)), "no key file");
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  private void connect(List<String> messages) throws Exception {
    sockets.add(
        TestSocket.open(
                http.newWebSocketBuilder(),
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                messages)
            .ws);
  }

  // ---- GET /api/import -------------------------------------------------------------------------

  @Test
  void infoWithNoBookOffersANewBookAndItsProtectionAndMakesNoFile() throws Exception {
    start();
    JsonNode info = info();
    assertTrue(info.get("newBook").asBoolean());
    assertTrue(info.get("chooseProtection").asBoolean());
    assertEquals("AUD", info.get("defaultBaseCurrency").asText());
    List<String> codes = new ArrayList<>();
    info.get("baseCurrencies").forEach(n -> codes.add(n.asText()));
    assertTrue(codes.containsAll(List.of("AUD", "EUR", "USD")), codes.toString());
    assertEquals("IDLE", info.get("status").get("state").asText());
    assertNoBookAndNoKeyFile();
  }

  @Test
  void infoWhileTheImportedBookIsLockedIs423BookLocked() throws Exception {
    start();
    importDone(same());
    lock();
    assertError(get("/api/import"), 423, "BOOK_LOCKED");
  }

  @Test
  void anOpenBookOffersNoProtectionChoiceAndRefusesEveryProtectionPart() throws Exception {
    start();
    importDone(none());
    assertFalse(info().get("chooseProtection").asBoolean());
    int ran = extractor.passwords.size();
    for (String[] part :
        new String[][] {
          {"protection", "same"},
          {"protection", "none"},
          {"bookPassword", OTHER_PASSWORD},
          {"confirmNotEncrypted", "true"}
        }) {
      assertError(upload(with(reimport(MONEY_PASSWORD), part)), 409, "BOOK_EXISTS");
    }
    assertEquals(ran, extractor.passwords.size(), "nothing ran");
  }

  // ---- the list of books -----------------------------------------------------------------------

  private void awaitListedByName() throws Exception {
    await(
        "the book's name in the list",
        () -> {
          try {
            JsonNode books = get("/api/books").json().get("books");
            return books.size() == 1
                && books.get(0).get("name").asText().equals(BOOK_NAME)
                && books.get(0).get("state").asText().equals("OPEN");
          } catch (Exception e) {
            throw new AssertionError(e);
          }
        });
    assertFalse(logged().contains("CANARY"), "no name or path in the log");
  }

  @Test
  void aBookAnImportMakesIsListedByItsName() throws Exception {
    start();
    JsonNode before = get("/api/books").json().get("books");
    assertEquals(1, before.size());
    assertEquals("NOT_MADE", before.get(0).get("state").asText());
    importDone(same());
    awaitListedByName();
  }

  @Test
  void anImportThatFillsANewBookPutsItsNameInTheList() throws Exception {
    start();
    assertEquals(200, post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}").status());
    assertTrue(get("/api/books").json().get("books").get(0).get("name").isNull());
    importDone(parts(MONEY_PASSWORD));
    awaitListedByName();
  }

  // ---- the outcome across a lock ---------------------------------------------------------------

  @Test
  void aFinishedImportsResultIsStillReportedAfterALockAndUnlock() throws Exception {
    start();
    importDone(same());
    JsonNode before = info().get("status");
    for (int i = 0; i < 2; i++) {
      lock();
      assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
      assertEquals(before, info().get("status"));
    }
    assertFalse(logged().contains("CANARY"), "nothing of the book in the log");
  }

  @Test
  void aFailedImportsCodeIsStillReportedAfterALockAndUnlockButNotAfterARestart() throws Exception {
    start();
    importDone(same());
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(202, upload(reimport(MONEY_PASSWORD)).status());
    JsonNode before = awaitFinished();
    assertEquals("EXTRACT_FAILED", before.get("reason").asText(), before.toString());
    lock();
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
    assertEquals(before, info().get("status"));

    restart();
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
    assertEquals("IDLE", info().get("status").get("state").asText());
    assertFalse(logged().contains("CANARY"), "nothing of the book in the log");
  }

  @Test
  void theOutcomeIsForgottenOnceARestoreReplacesTheBook() throws Exception {
    start();
    importDone(same());
    String secrets =
        "{\"backupPassword\":\"CANARY_PASSWORD_BACKUP\",\"password\":\"" + MONEY_PASSWORD + "\"}";
    HttpResponse<byte[]> backup =
        http.send(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + app.port() + "/api/book/backup"))
                .header("Content-Type", "application/json")
                .header("X-MoneyRedux-Request", "1")
                .POST(HttpRequest.BodyPublishers.ofString(secrets))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, backup.statusCode());
    lock();

    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (String[] field :
        new String[][] {
          {"backupPassword", "CANARY_PASSWORD_BACKUP"},
          {"password", MONEY_PASSWORD},
          {"confirmReplace", "locked"}
        }) {
      body.write(
          ("--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\""
                  + field[0]
                  + "\"\r\n\r\n"
                  + field[1]
                  + "\r\n")
              .getBytes(StandardCharsets.UTF_8));
    }
    body.write(
        ("--"
                + BOUNDARY
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + UPLOAD_NAME
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8));
    body.write(backup.body());
    body.write(("\r\n--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
    Resp restored =
        send(
            "POST",
            "/api/book/restore",
            "multipart/form-data; boundary=" + BOUNDARY,
            body.toByteArray());
    assertEquals(200, restored.status(), restored.body());
    assertEquals("UNLOCKED", restored.json().get("state").asText());
    assertEquals("IDLE", info().get("status").get("state").asText());
    assertFalse(logged().contains("CANARY"), "nothing of the book in the log");
  }

  // ---- POST validation -------------------------------------------------------------------------

  @Test
  void badOrInconsistentProtectionPartsAre400InvalidRequestAndNothingRuns() throws Exception {
    start();
    List<Map<String, String>> bad =
        List.of(
            parts(MONEY_PASSWORD),
            with(parts(MONEY_PASSWORD), "protection", ""),
            with(parts(MONEY_PASSWORD), "protection", "CANARY_PROTECTION"),
            with(parts(null), "protection", "same"),
            with(parts(""), "protection", "same"),
            with(parts(MONEY_PASSWORD), "protection", "other"),
            with(parts(MONEY_PASSWORD), "protection", "other", "bookPassword", ""),
            with(parts(MONEY_PASSWORD), "protection", "none"),
            with(parts(MONEY_PASSWORD), "protection", "none", "confirmNotEncrypted", "false"));
    for (Map<String, String> fields : bad) {
      Resp r = upload(fields);
      assertError(r, 400, "INVALID_REQUEST");
      assertTrue(r.json().get("params").isObject() && r.json().get("params").isEmpty(), r.body());
    }
    assertEquals(List.of(), extractor.passwords, "nothing ran");
    assertNoBookAndNoKeyFile();
    assertState(state(), "NO_BOOK", false, false);
  }

  // ---- the import makes the book ---------------------------------------------------------------

  @Test
  void sameProtectionMakesAnEncryptedBookWithTheAccountAndARecoveryKeyPending() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    Resp r = upload(same());
    assertEquals(202, r.status(), r.body());
    assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
    assertEquals("RUNNING", r.json().get("state").asText());
    assertEquals("EXTRACTING", r.json().get("step").asText());
    assertTrue(r.json().get("claimToken").isTextual());
    assertFalse(r.json().get("claimToken").asText().isEmpty());

    JsonNode status = awaitFinished();
    assertEquals("DONE", status.get("state").asText(), status.toString());
    // The import made the book, protected as the user chose: nothing more to offer.
    assertFalse(status.get("result").get("moneyPassword").asBoolean());
    assertState(state(), "UNLOCKED", true, true);
    assertFalse(startsLikePlainSqlite(bookFile), "the book file is encrypted");
    assertTrue(Files.isRegularFile(KeyFile.pathFor(bookFile)));
    assertTrue(get("/api/accounts").body().contains("CANARY_ACCT_ONE"));
    assertEquals(List.of(MONEY_PASSWORD), extractor.passwords);
    lock();
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
  }

  @Test
  void otherProtectionUsesTheChosenPasswordAndNotTheMoneyPassword() throws Exception {
    start();
    JsonNode accepted =
        importDone(
            with(parts(MONEY_PASSWORD), "protection", "other", "bookPassword", OTHER_PASSWORD));
    assertFalse(accepted.get("claimToken").asText().isEmpty());
    assertEquals(List.of(MONEY_PASSWORD), extractor.passwords);
    lock();
    assertError(unlock(MONEY_PASSWORD), 401, "UNLOCK_FAILED");
    assertState(unlock(OTHER_PASSWORD), "UNLOCKED", true, true);
  }

  @Test
  void otherProtectionWorksForAMoneyFileWithNoPassword() throws Exception {
    start();
    importDone(with(parts(null), "protection", "other", "bookPassword", OTHER_PASSWORD));
    assertEquals(1, extractor.passwords.size());
    assertEquals(null, extractor.passwords.get(0));
    lock();
    assertState(unlock(OTHER_PASSWORD), "UNLOCKED", true, true);
  }

  @Test
  void theExtractorGetsThePasswordAsTypedAndTheBookKeyUsesItsNfcForm() throws Exception {
    String decomposed = "CANARY_PASSWORD_e\u0301";
    String composed = "CANARY_PASSWORD_\u00e9";
    start();
    importDone(with(parts(decomposed), "protection", "same"));
    assertEquals(List.of(decomposed), extractor.passwords);
    lock();
    assertState(unlock(composed), "UNLOCKED", true, true);
  }

  @Test
  void noBookExistsWhileExtractingAndSetupAndASecondImportAreRefused() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    extractor.gate = new CountDownLatch(1);
    assertEquals(202, upload(same()).status());
    assertTrue(extractor.entered.await(10, TimeUnit.SECONDS));

    assertNoBookAndNoKeyFile();
    assertState(state(), "NO_BOOK", false, false);
    assertEquals("RUNNING", info().get("status").get("state").asText());
    assertError(post("/api/book/setup/key", obj("password", OTHER_PASSWORD)), 409, "BOOK_BUSY");
    assertError(post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"), 409, "BOOK_BUSY");
    Resp second = upload(none());
    assertEquals(409, second.status(), second.body());
    assertTrue(
        List.of("CONFLICT", "BOOK_BUSY").contains(second.json().get("code").asText()),
        second.body());
    assertNoBookAndNoKeyFile();

    extractor.gate.countDown();
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertEquals(1, extractor.passwords.size(), "only the first import ran");
    assertState(state(), "UNLOCKED", true, true);
  }

  @Test
  void aFailedExtractionLeavesNoBookAndNoKeyFileAndARetryWorks() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(202, upload(same()).status());
    JsonNode status = awaitFinished();
    assertEquals("FAILED", status.get("state").asText(), status.toString());
    assertEquals("EXTRACT_FAILED", status.get("reason").asText());
    assertState(state(), "NO_BOOK", false, false);
    assertNoBookAndNoKeyFile();

    extractor.failure = null;
    importDone(same());
    assertState(state(), "UNLOCKED", true, true);
  }

  @Test
  void anImportThatFailsAfterExtractionLeavesNoBookAndNoKeyFileAndARetryWorks() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    Path good = Files.copy(stagingTemplate, tmp.resolve("good.sqlite"));
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + stagingTemplate);
        Statement s = c.createStatement()) {
      s.executeUpdate("delete from meta where key = 'source_identity'");
    }
    Resp r = upload(same());
    assertEquals(202, r.status(), r.body());
    JsonNode status = awaitFinished();
    assertEquals("FAILED", status.get("state").asText(), status.toString());
    assertEquals("SOURCE_IDENTITY_MISSING", status.get("reason").asText());
    assertState(state(), "NO_BOOK", false, false);
    assertNoBookAndNoKeyFile();
    assertError(claim(r.json().get("claimToken").asText()), 409, "RECOVERY_CLAIM_INVALID");

    Files.copy(good, stagingTemplate, StandardCopyOption.REPLACE_EXISTING);
    importDone(same());
    assertState(state(), "UNLOCKED", true, true);
    assertTrue(get("/api/accounts").body().contains("CANARY_ACCT_ONE"));
  }

  @Test
  void anImportSetsAsideAKeyFileLeftWithoutItsBookAndNeverReplacesOrDeletesIt() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    Files.createDirectories(bookFile.toAbsolutePath().getParent());
    Files.writeString(KeyFile.pathFor(bookFile), "CANARY_UNRELATED_FILE_c41e");
    importDone(same());
    assertState(state(), "UNLOCKED", true, true);
    assertEquals(
        "CANARY_UNRELATED_FILE_c41e", Files.readString(Rekey.unusedKeyFilePathFor(bookFile)));
    KeyFile.read(bookFile, log);
  }

  @Test
  void noProtectionMakesAPlainBookWithNoKeyFileNoTokenAndNothingPending() throws Exception {
    start();
    JsonNode accepted = importDone(none());
    assertTrue(accepted.get("claimToken").isNull(), accepted.toString());
    assertState(state(), "UNLOCKED", false, false);
    assertTrue(startsLikePlainSqlite(bookFile), "a plain SQLite file");
    assertFalse(Files.exists(KeyFile.pathFor(bookFile)));
    assertTrue(get("/api/accounts").body().contains("CANARY_ACCT_ONE"));
  }

  // ---- claim and confirm -----------------------------------------------------------------------

  @Test
  void theUnsavedKeyMarkIsEmptyAndOwnerOnly() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    importDone(same());
    Path mark = bookFile.resolveSibling(bookFile.getFileName() + ".keys.unsaved");
    assertEquals(0, Files.size(mark));
    assumeTrue(mark.getFileSystem().supportedFileAttributeViews().contains("posix"));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(mark)));
  }

  @Test
  void anUploadThatCannotBeParsedIs400InvalidRequestWithNoDetail() throws Exception {
    start();
    String cutOff =
        "--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"password\"\r\n\r\n"
            + MONEY_PASSWORD;
    Resp r =
        send(
            "POST",
            "/api/import",
            "multipart/form-data; boundary=" + BOUNDARY,
            cutOff.getBytes(StandardCharsets.UTF_8));
    assertError(r, 400, "INVALID_REQUEST");
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY"));
  }

  @Test
  void theRecoveryKeyCanBeClaimedAgainWithItsTokenAndByNoOtherToken() throws Exception {
    start();
    String token = importDone(same()).get("claimToken").asText();
    Resp first = claim(token);
    assertEquals(200, first.status(), first.body());
    assertEquals("no-store", first.headers().firstValue("Cache-Control").orElse(""));
    assertEquals(claimedKey(token), first.json().get("recoveryKey").asText());
    assertError(claim("CANARY_WRONG_TOKEN_266"), 409, "RECOVERY_CLAIM_INVALID");
    assertError(claim(token + "x"), 409, "RECOVERY_CLAIM_INVALID");
  }

  @Test
  void claimWithNothingPendingIs409AndAMalformedBodyIs400InvalidRequest() throws Exception {
    start();
    assertError(claim("CANARY_TOKEN_NONE_266"), 409, "RECOVERY_CLAIM_INVALID");
    for (String body :
        List.of(
            "[]",
            "{}",
            "{\"claimToken\":5}",
            "{\"claimToken\":\"\"}",
            "{\"claimToken\":\"CANARY_TOKEN_BODY\",\"extra\":1}",
            "{\"claimToken\":\"CANARY_TOKEN_BODY\"",
            "CANARY_TOKEN_BODY")) {
      Resp r = post("/api/book/recovery-key/claim", body);
      assertError(r, 400, "INVALID_REQUEST");
      assertFalse(r.body().contains("CANARY_TOKEN_BODY"), body);
    }
    assertFalse(logged().contains("CANARY_TOKEN"));
  }

  @Test
  void theRecoveryKeyIsInNeitherTheImportStatusTheBookStateNorAWebSocketMessage() throws Exception {
    start();
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    String token = importDone(same()).get("claimToken").asText();
    String key = claimedKey(token);
    await(
        "the unlocked state to be pushed",
        () -> messages.stream().anyMatch(m -> m.contains("\"UNLOCKED\"")));
    List<String> seen = new ArrayList<>(messages);
    seen.add(get("/api/import").body());
    seen.add(state().body());
    for (String text : seen) {
      assertFalse(text.contains(key), "the recovery key");
      assertFalse(text.contains(token), "the claim token");
      assertFalse(text.contains("CANARY_PASSWORD"), "a password");
    }
  }

  @Test
  void confirmingTheLastGroupClearsThePendingKeyAndVoidsTheToken() throws Exception {
    start();
    String token = importDone(same()).get("claimToken").asText();
    String key = claimedKey(token);
    assertError(confirm(wrongGroup(key)), 400, "RECOVERY_NOT_CONFIRMED");
    assertState(state(), "UNLOCKED", true, true);
    assertEquals(key, claimedKey(token), "still claimable after a wrong group");

    assertState(confirm(lastGroup(key)), "UNLOCKED", true, false);
    assertState(state(), "UNLOCKED", true, false);
    assertError(claim(token), 409, "RECOVERY_CLAIM_INVALID");
    lock();
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, false);
  }

  @Test
  void theClaimedRecoveryKeyUnlocksTheBook() throws Exception {
    start();
    String key = claimedKey(importDone(same()).get("claimToken").asText());
    lock();
    // Typed in full, so it was saved: nothing is left to confirm.
    assertState(post("/api/book/unlock", obj("recoveryKey", key)), "UNLOCKED", true, false);
    assertEquals(200, get("/api/accounts").status());
  }

  @Test
  void lockNowVoidsTheTokenButTheKeyStaysPendingUntilShownAgainAndConfirmed() throws Exception {
    start();
    String token = importDone(same()).get("claimToken").asText();
    String key = claimedKey(token);
    lock();
    assertError(claim(token), 409, "RECOVERY_CLAIM_INVALID");
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
    assertError(claim(token), 409, "RECOVERY_CLAIM_INVALID");

    Resp shown = post("/api/book/recovery-key", obj("password", MONEY_PASSWORD));
    assertEquals(200, shown.status(), shown.body());
    assertEquals(key, shown.json().get("recoveryKey").asText());
    assertState(confirm(lastGroup(key)), "UNLOCKED", true, false);
  }

  @Test
  void thePendingRecoveryKeyNoticeSurvivesAServerRestart() throws Exception {
    start();
    String token = importDone(same()).get("claimToken").asText();
    String key = claimedKey(token);
    restart();
    assertError(claim(token), 409, "RECOVERY_CLAIM_INVALID");
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
    // The key must be shown again first: the server keeps nothing of it to compare with.
    assertError(confirm(lastGroup(key)), 409, "SETUP_NOT_STARTED");
    assertEquals(200, post("/api/book/recovery-key", obj("password", MONEY_PASSWORD)).status());
    assertState(confirm(lastGroup(key)), "UNLOCKED", true, false);
    restart();
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, false);
  }

  // ---- re-import -------------------------------------------------------------------------------

  @Test
  void aReimportWithAChangedMoneyPasswordDoesNotChangeTheBookPassword() throws Exception {
    start();
    importDone(same());
    long firstRun = info().get("status").get("result").get("importRunId").asLong();
    assertEquals(202, upload(reimport(NEW_MONEY_PASSWORD)).status());
    await(
        "a second finished run",
        () -> {
          try {
            JsonNode s = info().get("status");
            return s.get("state").asText().equals("DONE")
                && s.get("result").get("importRunId").asLong() != firstRun;
          } catch (Exception e) {
            return false;
          }
        });
    assertTrue(info().get("status").get("result").get("reimport").asBoolean());
    assertEquals(List.of(MONEY_PASSWORD, NEW_MONEY_PASSWORD), extractor.passwords);
    lock();
    assertError(unlock(NEW_MONEY_PASSWORD), 401, "UNLOCK_FAILED");
    assertState(unlock(MONEY_PASSWORD), "UNLOCKED", true, true);
  }

  // ---- server mode -----------------------------------------------------------------------------

  @Test
  void aLanClientWithoutHttpsCannotImportANewBookClaimOrConfirm() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    start();
    forwardedFor = LAN;
    for (Map<String, String> fields :
        List.of(
            same(),
            with(parts(MONEY_PASSWORD), "protection", "other", "bookPassword", OTHER_PASSWORD),
            none())) {
      assertError(upload(fields), 403, "SECRET_NEEDS_TLS");
    }
    assertError(claim("CANARY_TOKEN_LAN_266"), 403, "SECRET_NEEDS_TLS");
    assertError(confirm("ABCD"), 403, "SECRET_NEEDS_TLS");
    assertEquals(List.of(), extractor.passwords, "nothing ran");
    assertNoBookAndNoKeyFile();
    assertFalse(logged().contains("CANARY_PASSWORD"));
  }

  @Test
  void aLanClientWithoutHttpsCannotReimportWithOrWithoutAMoneyPassword() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    start();
    forwardedFor = "127.0.0.1";
    importDone(none());
    Map<String, String> withoutPassword = reimport(NEW_MONEY_PASSWORD);
    withoutPassword.remove("password");
    forwardedFor = LAN;
    for (Map<String, String> fields : List.of(reimport(NEW_MONEY_PASSWORD), withoutPassword)) {
      assertError(upload(fields), 403, "SECRET_NEEDS_TLS");
    }
    // Refused before the upload is looked at: one that is not even a form gets the same answer.
    assertError(post("/api/import", "{}"), 403, "SECRET_NEEDS_TLS");
    assertEquals(List.of(MONEY_PASSWORD), extractor.passwords, "no refused import ran");
    assertFalse(logged().contains("CANARY_PASSWORD"));

    forwardedProto = "https";
    assertEquals(202, upload(reimport(NEW_MONEY_PASSWORD)).status());
    await("the import over HTTPS to run", () -> extractor.passwords.size() == 2);
    awaitFinished();
  }

  // ---- logging ---------------------------------------------------------------------------------

  @Test
  void noSecretNameOrPathIsLoggedOnRefusalFailureOrSuccess() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start();
    Map<String, String> other =
        with(parts(MONEY_PASSWORD), "protection", "other", "bookPassword", OTHER_PASSWORD);
    assertEquals(400, upload(with(parts(MONEY_PASSWORD), "bookPassword", OTHER_PASSWORD)).status());

    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(202, upload(other).status());
    assertEquals("FAILED", awaitFinished().get("state").asText());

    extractor.failure = new IllegalStateException("CANARY_EXCEPTION " + MONEY_PASSWORD);
    assertEquals(202, upload(other).status());
    assertEquals("FAILED", awaitFinished().get("state").asText());
    assertNoBookAndNoKeyFile();

    extractor.failure = null;
    String token = importDone(other).get("claimToken").asText();
    String key = claimedKey(token);
    assertNotEquals(token, key);
    assertEquals(400, confirm(wrongGroup(key)).status());
    assertEquals(200, confirm(lastGroup(key)).status());

    String all = logged();
    for (String canary :
        List.of(
            "CANARY_PASSWORD",
            "CANARY_OTHER",
            "CANARY_BOOK_NAME",
            "CANARY_UPLOAD_NAME",
            "CANARY_FILE_CONTENT",
            "CANARY_EXCEPTION",
            BOOK_DIR,
            key,
            token,
            tempRoot.toString(),
            tmp.toString())) {
      assertFalse(all.contains(canary), "the log must not contain " + canary);
    }
  }
}
