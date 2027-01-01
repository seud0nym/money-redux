package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.BookStatuses.assertStatus;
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
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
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
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The book state, unlock, lock and setup routes (issue #272). Synthetic data, canary strings: no
 * password, recovery key or key may reach a log, and a bad request echoes nothing of its body.
 */
class BookApiTest {

  /** An issuance id that no first step answered. */
  private static final String NO_ISSUANCE = "none-issued";

  private static final String PASSWORD = "CANARY_PASSWORD_4d2e";
  private static final String WRONG_PASSWORD = "CANARY_WRONG_PASSWORD_91bc";
  private static final String CANARY_DIR = "CANARY_BOOK_API_DIR_3a9f";
  private static final String CANARY_BODY = "CANARY_PASSWORD_4d2e";
  private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.UTF_8);
  private static final Pattern RECOVERY_KEY =
      Pattern.compile("([0-9A-HJKMNP-TV-Z]{4}-){13}[0-9A-HJKMNP-TV-Z]{4}");
  private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
  private static final long FROZEN_NANOS = 1_000_000_000_000L;

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<WebSocket> sockets = new ArrayList<>();
  private Mode mode;
  private Path bookFile;
  private Guard guard;
  private WindowTracker tracker;
  private BookHolder holder;
  private Javalin app;

  /** What one HTTP call returned. */
  private record Resp(int status, String body, HttpHeaders headers) {
    JsonNode json() throws Exception {
      return new ObjectMapper().readTree(body);
    }
  }

  @AfterEach
  void stop() {
    for (WebSocket s : sockets) {
      s.abort();
    }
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

  /** Network rules for server mode; null for the defaults. */
  private NetworkAccess access;

  /** Sent as {@code X-Forwarded-For} when set: a LAN client behind a trusted proxy. */
  private String forwardedFor;

  private Config config() {
    Path logs = tmp.resolve("logs");
    Duration grace = Duration.ofSeconds(15);
    return access == null
        ? new Config(mode, "127.0.0.1", 0, tmp, true, logs, bookFile, grace)
        : new Config(mode, "127.0.0.1", 0, tmp, true, logs, bookFile, grace, access);
  }

  /** Starts the server over {@code file} (which may not exist), in the given mode. */
  private void start(Mode m, Path file) {
    mode = m;
    bookFile = file;
    restart();
  }

  /** Stops the server and the book, and starts both again over the same file. */
  private void restart() {
    stopServer();
    Config c = config();
    // A clock that does not move: a slow test run cannot outwait a throttle it means to meet.
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> FROZEN_NANOS));
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    app =
        SignedInServer.create(c, log, tracker, guard, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  // ---- fixtures ----

  private Path plainBook(String name) {
    Path file = tmp.resolve(name);
    Book.create(file, log).close();
    return file;
  }

  /** An encrypted book with its key file, opened by {@link #PASSWORD}; returns the data key. */
  private byte[] encryptedBook(Path file) {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(file, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    return dataKey;
  }

  private static boolean startsLikePlainSqlite(Path file) throws Exception {
    try (var in = Files.newInputStream(file)) {
      return Arrays.equals(in.readNBytes(SQLITE_HEADER.length), SQLITE_HEADER);
    }
  }

  // ---- http ----

  private Resp send(String method, String path, String contentType, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    if (contentType != null) {
      b.header("Content-Type", contentType);
    }
    if (forwardedFor != null) {
      b.header("X-Forwarded-For", forwardedFor);
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String path) throws Exception {
    return send("GET", path, null, null);
  }

  private Resp post(String path, String body) throws Exception {
    return send("POST", path, "application/json", body);
  }

  private static String quote(String s) {
    return "\"" + s + "\"";
  }

  private Resp unlock(String password) throws Exception {
    return post("/api/book/unlock", "{\"password\":" + quote(password) + "}");
  }

  private Resp unlockWithRecoveryKey(String key) throws Exception {
    return post("/api/book/unlock", "{\"recoveryKey\":" + quote(key) + "}");
  }

  private Resp setupKey() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    return post("/api/book/setup/key", "{\"password\":" + quote(PASSWORD) + "}");
  }

  /** Setup's second step, for the key that {@code key} (its first step) answered. */
  private Resp confirmSetup(Resp key, String lastGroup) throws Exception {
    return confirmSetup(key.json().required("issuanceId").asText(), lastGroup);
  }

  private Resp confirmSetup(String issuanceId, String lastGroup) throws Exception {
    return post(
        "/api/book/setup/encrypted",
        "{\"issuanceId\":" + quote(issuanceId) + ",\"lastGroup\":" + quote(lastGroup) + "}");
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
  }

  private void assertState(Resp r, String state, boolean encrypted) throws Exception {
    assertEquals(200, r.status(), r.body());
    assertEquals(state, r.json().get("state").asText());
    assertEquals(encrypted, r.json().get("encrypted").asBoolean());
  }

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  private void connect(List<String> messages) throws Exception {
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    sockets.add(
        TestSocket.open(b, URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH), messages)
            .ws);
  }

  private static boolean hasBookMessage(List<String> messages, String state, boolean encrypted) {
    String exact =
        "{\"type\":\"book\",\"id\":\"ID\",\"state\":\""
            + state
            + "\",\"encrypted\":"
            + encrypted
            + ",\"recoveryKeyPending\":false,\"replacements\":0,\"stateNumber\":N"
            + ",\"passwordChanges\":0,\"newBook\":"
            // The books made here have no book row.
            + state.equals("UNLOCKED")
            + ",\"plainCopyLeft\":false}";
    return messages.stream()
        .map(
            m ->
                m.replaceAll("\\s", "")
                    .replaceAll("\"stateNumber\":\\d+", "\"stateNumber\":N")
                    .replaceAll("\"id\":\"[0-9a-f-]{36}\"", "\"id\":\"ID\""))
        .anyMatch(exact::equals);
  }

  private static String noStore(Resp r) {
    return r.headers().firstValue("Cache-Control").orElse("");
  }

  // ---- state ----

  @Test
  void stateIsNoBookWhenThereIsNoBookFileAndNothingIsCreated() throws Exception {
    start(Mode.SERVER, tmp.resolve(CANARY_DIR).resolve("book.sqlite"));
    assertState(get("/api/book/state"), "NO_BOOK", false);
    assertFalse(Files.exists(tmp.resolve(CANARY_DIR)), "no file and no folder is made");
  }

  @Test
  void stateIsUnlockedAndNotEncryptedForAPlainBook() throws Exception {
    start(Mode.SERVER, plainBook("plain.sqlite"));
    assertState(get("/api/book/state"), "UNLOCKED", false);
  }

  @Test
  void stateIsLockedAndEncryptedForAnEncryptedBookAndItIsNotOpened() throws Exception {
    Path file = tmp.resolve("enc.sqlite");
    encryptedBook(file);
    logBuffer.reset();
    start(Mode.SERVER, file);
    assertState(get("/api/book/state"), "LOCKED", true);
    assertFalse(logged().contains("book.opened"), "a locked book is not opened");
  }

  @Test
  void everyBookRouteAnswers423BookLockedWhileThereIsNoBook() throws Exception {
    start(Mode.SERVER, tmp.resolve("none.sqlite"));
    // Not /api/import, which can make the book (D18.10).
    for (String path : List.of("/api/accounts", "/api/settings", "/api/payees")) {
      assertError(get(path), 423, "BOOK_LOCKED");
    }
    assertEquals(200, get("/api/health").status());
    assertEquals(200, get("/api/book/state").status());
  }

  @Test
  void everyBookRouteAnswers423BookLockedWhileTheBookIsLocked() throws Exception {
    Path file = tmp.resolve("locked.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    for (String path : List.of("/api/accounts", "/api/settings", "/api/import", "/api/payees")) {
      assertError(get(path), 423, "BOOK_LOCKED");
    }
    assertEquals(200, get("/api/health").status());
  }

  @Test
  void bookRouteResponsesCarryCacheControlNoStore() throws Exception {
    start(Mode.SERVER, tmp.resolve("nostore.sqlite"));
    assertEquals("no-store", noStore(get("/api/book/state")));
    Resp err = unlock(PASSWORD);
    assertError(err, 409, "NO_BOOK");
    assertEquals("no-store", noStore(err));
    Resp key = setupKey();
    assertEquals(200, key.status());
    assertEquals("no-store", noStore(key));
  }

  // ---- setup ----

  @Test
  void setupEncryptedMakesAnEncryptedBookWithItsKeyFileThatSurvivesARestart() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("book.sqlite");
    start(Mode.SERVER, file);
    Resp key = setupKey();
    assertEquals(200, key.status(), key.body());
    String recovery = key.json().get("recoveryKey").asText();
    assertTrue(RECOVERY_KEY.matcher(recovery).matches(), "14 groups of 4");
    assertFalse(Files.exists(file), "nothing is made until the key is confirmed");

    String lastGroup = recovery.substring(recovery.length() - 4);
    String wrongGroup = (lastGroup.charAt(0) == 'A' ? 'B' : 'A') + lastGroup.substring(1);
    assertError(confirmSetup(key, wrongGroup), 400, "RECOVERY_NOT_CONFIRMED");
    assertFalse(Files.exists(file));
    assertState(get("/api/book/state"), "NO_BOOK", false);

    Resp done = confirmSetup(key, lastGroup.toLowerCase(Locale.ROOT));
    assertState(done, "UNLOCKED", true);
    assertTrue(Files.isRegularFile(file));
    assertFalse(startsLikePlainSqlite(file), "the book file is encrypted");
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file)));
    assertEquals(200, get("/api/accounts").status());

    restart();
    assertState(get("/api/book/state"), "LOCKED", true);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    restart();
    assertState(get("/api/book/state"), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertEquals(200, get("/api/accounts").status());

    String all = logged();
    assertFalse(all.contains(PASSWORD));
    assertFalse(all.contains(recovery));
    assertFalse(all.contains(key.json().required("issuanceId").asText()));
    assertFalse(all.contains(CANARY_DIR));
  }

  @Test
  void setupEncryptedAcceptsTheRightLastGroupAfterAWrongOneBecauseSetupStaysPending()
      throws Exception {
    start(Mode.SERVER, tmp.resolve("retry.sqlite"));
    Resp key = setupKey();
    String recovery = key.json().get("recoveryKey").asText();
    String lastGroup = recovery.substring(recovery.length() - 4);
    String wrong = (lastGroup.charAt(0) == 'A' ? 'B' : 'A') + lastGroup.substring(1);
    assertError(confirmSetup(key, wrong), 400, "RECOVERY_NOT_CONFIRMED");
    assertState(confirmSetup(key, lastGroup), "UNLOCKED", true);
  }

  /**
   * Two windows begin a setup, and their keys end in the same group: what the first window then
   * types is right for the second one's key too.
   */
  @Test
  void setupEncryptedRefusesTheKeyOfAnEarlierStepOneEvenWithTheLatestKeysLastGroup()
      throws Exception {
    Path file = tmp.resolve("two-windows.sqlite");
    start(Mode.SERVER, file);
    Resp first = setupKey();
    Resp second = setupKey();
    String recovery = second.json().get("recoveryKey").asText();
    String group = recovery.substring(recovery.length() - 4);

    assertError(confirmSetup(first, group), 409, "RECOVERY_KEY_SUPERSEDED");
    assertFalse(Files.exists(file), "nothing is made for the earlier key");

    // The refusal leaves the later setup to be finished.
    assertState(confirmSetup(second, group), "UNLOCKED", true);
    restart();
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
  }

  @Test
  void setupEncryptedSetsAsideAKeyFileLeftWithoutItsBookAndNeverReplacesIt() throws Exception {
    Path file = tmp.resolve("stray-keys.sqlite");
    Files.writeString(KeyFile.pathFor(file), "CANARY_UNRELATED_FILE_c41e");
    start(Mode.SERVER, file);
    Resp key = setupKey();
    String recovery = key.json().get("recoveryKey").asText();
    String lastGroup = recovery.substring(recovery.length() - 4);

    assertState(confirmSetup(key, lastGroup), "UNLOCKED", true);

    assertEquals("CANARY_UNRELATED_FILE_c41e", Files.readString(Rekey.unusedKeyFilePathFor(file)));
    restart();
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertFalse(logged().contains("CANARY_UNRELATED_FILE_c41e"));
    assertFalse(logged().contains("stray-keys"));
  }

  @Test
  void setupEncryptedWithoutSetupKeyFirstIs409SetupNotStarted() throws Exception {
    Path file = tmp.resolve("nokey.sqlite");
    start(Mode.SERVER, file);
    assertError(confirmSetup(NO_ISSUANCE, "ABCD"), 409, "SETUP_NOT_STARTED");
    assertFalse(Files.exists(file));
  }

  @Test
  void setupPlainMakesAPlainBookWithNoKeyFile() throws Exception {
    Path file = tmp.resolve("plainsetup.sqlite");
    start(Mode.SERVER, file);
    assertState(post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"), "UNLOCKED", false);
    assertTrue(startsLikePlainSqlite(file), "a plain SQLite file");
    assertFalse(Files.exists(KeyFile.pathFor(file)));
    assertEquals(200, get("/api/accounts").status());
    assertEquals(200, get("/api/settings").status());
  }

  @Test
  void setupPlainNeedsConfirmNotEncryptedToBeTrue() throws Exception {
    Path file = tmp.resolve("unconfirmed.sqlite");
    start(Mode.SERVER, file);
    for (String body :
        List.of("{}", "{\"confirmNotEncrypted\":false}", "{\"confirmNotEncrypted\":\"true\"}")) {
      assertError(post("/api/book/setup/plain", body), 400, "INVALID_REQUEST");
    }
    assertFalse(Files.exists(file));
    assertState(get("/api/book/state"), "NO_BOOK", false);
  }

  @Test
  void setupRoutesAnswer409BookExistsWhenAPlainBookIsThere() throws Exception {
    start(Mode.SERVER, plainBook("exists.sqlite"));
    assertError(setupKey(), 409, "BOOK_EXISTS");
    assertError(confirmSetup(NO_ISSUANCE, "ABCD"), 409, "BOOK_EXISTS");
    assertError(
        post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"), 409, "BOOK_EXISTS");
  }

  @Test
  void setupRoutesAnswer409BookExistsWhenALockedBookIsThere() throws Exception {
    Path file = tmp.resolve("lockedexists.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    assertError(
        post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"), 409, "BOOK_EXISTS");
  }

  @Test
  void aPasswordSetAtSetupIsInNeitherTheBookNorTheKeyFileInTheClear() throws Exception {
    Path file = tmp.resolve("clear.sqlite");
    start(Mode.SERVER, file);
    Resp key = setupKey();
    String recovery = key.json().get("recoveryKey").asText();
    assertState(confirmSetup(key, recovery.substring(recovery.length() - 4)), "UNLOCKED", true);
    byte[] needle = PASSWORD.getBytes(StandardCharsets.UTF_8);
    for (Path f : new Path[] {file, KeyFile.pathFor(file)}) {
      assertEquals(-1, indexOf(Files.readAllBytes(f), needle));
    }
  }

  private static int indexOf(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  // ---- unlock ----

  @Test
  void unlockWithThePasswordOpensTheBookAndSettingsAnswer200AtOnce() throws Exception {
    Path file = tmp.resolve("unlock.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    assertError(get("/api/settings"), 423, "BOOK_LOCKED");
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertState(get("/api/book/state"), "UNLOCKED", true);
    assertEquals(200, get("/api/settings").status(), "migrated and its user made");
    assertTrue(logged().contains("book.unlocked"));
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void unlockWithTheRecoveryKeyOpensTheBook() throws Exception {
    Path file = tmp.resolve("recover.sqlite");
    byte[] dataKey = encryptedBook(file);
    start(Mode.SERVER, file);
    String recovery = new String(RecoveryKey.format(dataKey));
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertEquals(200, get("/api/accounts").status());
    assertFalse(logged().contains(recovery));
  }

  @Test
  void unlockWithAWrongPasswordIs401UnlockFailedAndTheBookStaysLocked() throws Exception {
    Path file = tmp.resolve("wrong.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    Resp r = unlock(WRONG_PASSWORD);
    assertError(r, 401, "UNLOCK_FAILED");
    assertFalse(r.body().contains(WRONG_PASSWORD));
    assertState(get("/api/book/state"), "LOCKED", true);
    assertFalse(logged().contains(WRONG_PASSWORD));
  }

  @Test
  void unlockWithAWellFormedButWrongRecoveryKeyIs401UnlockFailed() throws Exception {
    Path file = tmp.resolve("wrongrk.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    String other = new String(RecoveryKey.format(BookUnlock.newDataKey()));
    assertError(unlockWithRecoveryKey(other), 401, "UNLOCK_FAILED");
    assertFalse(logged().contains(other));
  }

  @Test
  void unlockWithARecoveryKeyThatFailsItsChecksumIs400RecoveryKeyInvalid() throws Exception {
    Path file = tmp.resolve("badrk.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    String valid = new String(RecoveryKey.format(BookUnlock.newDataKey()));
    char last = valid.charAt(valid.length() - 1);
    String broken = valid.substring(0, valid.length() - 1) + (last == 'A' ? 'B' : 'A');
    assertError(unlockWithRecoveryKey(broken), 400, "RECOVERY_KEY_INVALID");
    assertError(unlockWithRecoveryKey("CANARY-RK-AAAA-BBBB"), 400, "RECOVERY_KEY_INVALID");
    assertFalse(logged().contains("CANARY-RK"));
  }

  @Test
  void unlockWithNoKeyFileIs409BookKeyFileMissing() throws Exception {
    Path file = tmp.resolve("nokeyfile.sqlite");
    encryptedBook(file);
    Files.delete(KeyFile.pathFor(file));
    start(Mode.SERVER, file);
    assertError(unlock(PASSWORD), 409, "BOOK_KEY_FILE_MISSING");
  }

  @Test
  void unlockWithAnUnreadableKeyFileIs409BookKeyFileInvalid() throws Exception {
    Path file = tmp.resolve("badkeyfile.sqlite");
    encryptedBook(file);
    Files.writeString(KeyFile.pathFor(file), "CANARY_NOT_A_KEY_FILE");
    start(Mode.SERVER, file);
    assertError(unlock(PASSWORD), 409, "BOOK_KEY_FILE_INVALID");
    assertFalse(logged().contains("CANARY_NOT_A_KEY_FILE"));
  }

  @Test
  void unlockWithTheKeyFileOfAnotherBookIs409BookKeyFileInvalid() throws Exception {
    Path file = tmp.resolve("otherkeys.sqlite");
    encryptedBook(file);
    // The same password opens this key file, but it holds another book's data key.
    KeyFile.create(BookUnlock.newDataKey(), PasswordKey.utf8Nfc(PASSWORD))
        .replace(file, KeyFile.read(file, log).fileKeyId(), log);
    start(Mode.SERVER, file);
    assertError(unlock(PASSWORD), 409, "BOOK_KEY_FILE_INVALID");
  }

  @Test
  void unlockWithNoBookIs409NoBook() throws Exception {
    start(Mode.SERVER, tmp.resolve("nobook.sqlite"));
    assertError(unlock(PASSWORD), 409, "NO_BOOK");
  }

  @Test
  void unlockOfAnAlreadyUnlockedBookAnswersItsStatusAndChecksNothing() throws Exception {
    start(Mode.SERVER, plainBook("already.sqlite"));
    assertState(unlock(WRONG_PASSWORD), "UNLOCKED", false);
  }

  @Test
  void aWrongPasswordAfterFiveFailuresFromLoopbackInStandaloneIsThrottledWithRetryAfter()
      throws Exception {
    Path file = tmp.resolve("throttle.sqlite");
    encryptedBook(file);
    start(Mode.STANDALONE, file);
    // The first five failures cost nothing.
    for (int i = 0; i < 5; i++) {
      assertError(unlock(WRONG_PASSWORD), 401, "UNLOCK_FAILED");
    }
    // The fifth failure costs one second: the sixth attempt, straight after, must wait.
    Resp sixth = unlock(WRONG_PASSWORD);
    assertError(sixth, 429, "UNLOCK_THROTTLED");
    assertEquals("1", sixth.json().get("params").get("retryAfterSeconds").asText());
    assertEquals(1, sixth.json().get("params").size());
    assertFalse(sixth.body().contains(WRONG_PASSWORD));
    assertFalse(logged().contains(WRONG_PASSWORD));
  }

  // ---- lock ----

  @Test
  void lockClosesAnEncryptedBookBroadcastsItAndBookRoutesAnswer423Again() throws Exception {
    Path file = tmp.resolve("lock.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    await("the state sent on connect", () -> hasBookMessage(messages, "LOCKED", true));
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    await("the unlocked broadcast", () -> hasBookMessage(messages, "UNLOCKED", true));
    messages.clear();

    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertError(get("/api/accounts"), 423, "BOOK_LOCKED");
    assertState(get("/api/book/state"), "LOCKED", true);
    await("the locked broadcast", () -> hasBookMessage(messages, "LOCKED", true));
    assertTrue(logged().contains("book.locked"));

    // Already locked: nothing to do. The password still unlocks it.
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertEquals(200, get("/api/accounts").status());
  }

  // ---- the state's number ----

  private static long stateNumber(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json().required("stateNumber").asLong();
  }

  /** The number a window that connects now is sent first. */
  private long firstMessageNumber() throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    await("the state sent on connect", () -> !messages.isEmpty());
    var first = new ObjectMapper().readTree(messages.get(0));
    assertEquals("book", first.required("type").asText());
    return first.required("stateNumber").asLong();
  }

  @Test
  void theStateNumberIncreasesOnEachLockAndUnlockAndOnNothingElse() throws Exception {
    Path file = tmp.resolve("number.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    long locked = stateNumber(get("/api/book/state"));
    assertEquals(locked, firstMessageNumber());

    long unlocked = stateNumber(unlock(PASSWORD));
    assertEquals(locked + 1, unlocked);
    // Already unlocked: the state did not change.
    assertEquals(unlocked, stateNumber(unlock(PASSWORD)));
    assertEquals(unlocked, stateNumber(get("/api/book/state")));
    assertEquals(unlocked, firstMessageNumber());

    assertEquals(unlocked + 1, stateNumber(post("/api/book/lock", null)));
    assertEquals(unlocked + 1, stateNumber(post("/api/book/lock", null)));
    // A window that was away meanwhile is told of an open book, under another number.
    assertEquals(unlocked + 2, stateNumber(unlock(PASSWORD)));
    assertEquals(unlocked + 2, firstMessageNumber());
  }

  @Test
  void everyWindowIsToldThatTheServerIsThereWhateverTheBooksState() throws Exception {
    Path file = tmp.resolve("alive.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    // With nothing else in it.
    BooleanSupplier told = () -> messages.contains("{\"type\":\"alive\"}");
    await("a message while locked", told);
    assertTrue(messages.get(0).contains("\"LOCKED\""), "the state comes first");
    unlock(PASSWORD);
    messages.clear();
    await("a message while unlocked", told);
  }

  @Test
  void theStateNumberIncreasesOnSetup() throws Exception {
    start(Mode.SERVER, tmp.resolve("numbersetup.sqlite"));
    long none = stateNumber(get("/api/book/state"));
    assertEquals(
        none + 1, stateNumber(post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}")));
    assertEquals(none + 1, firstMessageNumber());
  }

  @Test
  void aRestartedServerGivesNoStateNumberAWindowAlreadyKnows() throws Exception {
    Path file = tmp.resolve("numberrestart.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    long before = stateNumber(unlock(PASSWORD));
    restart();
    // Else a window that missed the restart would see the open book it knew.
    assertTrue(stateNumber(get("/api/book/state")) > before);
    assertTrue(stateNumber(unlock(PASSWORD)) > before);
  }

  @Test
  void lockOfAPlainBookIs409BookNotEncrypted() throws Exception {
    start(Mode.SERVER, plainBook("lockplain.sqlite"));
    assertError(post("/api/book/lock", null), 409, "BOOK_NOT_ENCRYPTED");
    assertState(get("/api/book/state"), "UNLOCKED", false);
  }

  @Test
  void lockWithNoBookIs409NoBook() throws Exception {
    start(Mode.SERVER, tmp.resolve("locknone.sqlite"));
    assertError(post("/api/book/lock", null), 409, "NO_BOOK");
  }

  @Test
  void aWebSocketConnectedToAPlainBookIsSentItsStatusOnConnect() throws Exception {
    start(Mode.SERVER, plainBook("wsplain.sqlite"));
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    await("the state sent on connect", () -> hasBookMessage(messages, "UNLOCKED", false));
  }

  @Test
  void aWebSocketConnectedToAStandaloneServerWhileLockedIsSentItsStatus() throws Exception {
    Path file = tmp.resolve("wslocked.sqlite");
    encryptedBook(file);
    start(Mode.STANDALONE, file);
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    await("the state sent on connect", () -> hasBookMessage(messages, "LOCKED", true));
  }

  // ---- recovery key ----

  @Test
  void recoveryKeyShowsTheBase32AndHexFormsOfTheDataKeyForTheRightPassword() throws Exception {
    Path file = tmp.resolve("show.sqlite");
    byte[] dataKey = encryptedBook(file);
    start(Mode.SERVER, file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Resp r = post("/api/book/recovery-key", "{\"password\":" + quote(PASSWORD) + "}");
    assertEquals(200, r.status(), r.body());
    String base32 = r.json().get("recoveryKey").asText();
    String hex = r.json().get("hex").asText();
    assertEquals(new String(RecoveryKey.format(dataKey)), base32);
    assertEquals(new String(RecoveryKey.hex(dataKey)), hex);
    assertTrue(HEX64.matcher(hex).matches());
    assertEquals("no-store", noStore(r));
    assertFalse(logged().contains(base32));
    assertFalse(logged().contains(hex));
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void recoveryKeyWithAWrongPasswordIs401UnlockFailedAndShowsNoKey() throws Exception {
    Path file = tmp.resolve("showwrong.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Resp r = post("/api/book/recovery-key", "{\"password\":" + quote(WRONG_PASSWORD) + "}");
    assertError(r, 401, "UNLOCK_FAILED");
    assertFalse(r.body().contains("hex"));
    assertFalse(r.body().contains("recoveryKey"));
  }

  @Test
  void recoveryKeyOfAPlainBookIs409BookNotEncrypted() throws Exception {
    start(Mode.SERVER, plainBook("showplain.sqlite"));
    assertError(
        post("/api/book/recovery-key", "{\"password\":" + quote(PASSWORD) + "}"),
        409,
        "BOOK_NOT_ENCRYPTED");
  }

  @Test
  void recoveryKeyOfALockedBookIs423BookLocked() throws Exception {
    Path file = tmp.resolve("showlocked.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    assertError(
        post("/api/book/recovery-key", "{\"password\":" + quote(PASSWORD) + "}"),
        423,
        "BOOK_LOCKED");
  }

  // ---- bad bodies on the secret routes ----

  /** Each body gets 400 INVALID_REQUEST with params exactly {} and no echo of it anywhere. */
  private void assertInvalidRequests(
      String path, String contentType, List<String> bodies, String... canaries) throws Exception {
    for (String body : bodies) {
      Resp r = send("POST", path, contentType, body);
      assertEquals(400, r.status(), path + " " + contentType + " " + body);
      JsonNode j = r.json();
      assertEquals("INVALID_REQUEST", j.get("code").asText(), body);
      assertTrue(j.get("params").isObject() && j.get("params").isEmpty(), "params exactly {}");
      for (String c : canaries) {
        assertFalse(r.body().contains(c), "nothing of the body in the response");
      }
    }
    for (String c : canaries) {
      assertFalse(logged().contains(c), "nothing of the body in the log");
    }
  }

  private static List<String> passwordBodies() {
    return List.of(
        "[]",
        "\"" + CANARY_BODY + "\"",
        "42",
        "null",
        "{}",
        "{\"password\":\"\"}",
        "{\"password\":123}",
        "{\"password\":null}",
        "{\"password\":[\"" + CANARY_BODY + "\"]}",
        "{\"password\":\"" + CANARY_BODY + "\",\"extra\":1}",
        "{\"passwrd\":\"" + CANARY_BODY + "\"}",
        "{\"password\":\"" + CANARY_BODY + "\"",
        "CANARY_NOT_JSON " + CANARY_BODY);
  }

  private static List<String> validPasswordBody() {
    return List.of("{\"password\":\"" + CANARY_BODY + "\"}");
  }

  @Test
  void unlockWithABadBodyIs400InvalidRequestWithEmptyParamsAndNoCanary() throws Exception {
    Path file = tmp.resolve("badunlock.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    List<String> bodies = new ArrayList<>(passwordBodies());
    bodies.add("{\"password\":\"" + CANARY_BODY + "\",\"recoveryKey\":\"CANARY_RK_BODY\"}");
    bodies.add("{\"recoveryKey\":\"\"}");
    bodies.add("{\"recoveryKey\":5}");
    assertInvalidRequests(
        "/api/book/unlock", "application/json", bodies, CANARY_BODY, "CANARY_RK_BODY");
    assertInvalidRequests("/api/book/unlock", "text/plain", validPasswordBody(), CANARY_BODY);
    assertInvalidRequests("/api/book/unlock", null, validPasswordBody(), CANARY_BODY);
    assertInvalidRequests("/api/book/unlock", "application/json", List.of(""));
    assertState(get("/api/book/state"), "LOCKED", true);
  }

  @Test
  void setupKeyWithABadBodyIs400InvalidRequestWithEmptyParamsAndNoCanary() throws Exception {
    start(Mode.SERVER, tmp.resolve("badsetupkey.sqlite"));
    assertInvalidRequests("/api/book/setup/key", "application/json", passwordBodies(), CANARY_BODY);
    assertInvalidRequests("/api/book/setup/key", "text/plain", validPasswordBody(), CANARY_BODY);
  }

  @Test
  void setupEncryptedWithABadBodyIs400InvalidRequestWithEmptyParamsAndNoCanary() throws Exception {
    start(Mode.SERVER, tmp.resolve("badsetupenc.sqlite"));
    assertInvalidRequests(
        "/api/book/setup/encrypted",
        "application/json",
        List.of(
            "[]",
            "{}",
            "{\"issuanceId\":\"x\"}",
            "{\"lastGroup\":\"CANARY_GROUP_BODY\"}",
            "{\"issuanceId\":\"\",\"lastGroup\":\"CANARY_GROUP_BODY\"}",
            "{\"issuanceId\":\"x\",\"lastGroup\":\"\"}",
            "{\"issuanceId\":\"x\",\"lastGroup\":5}",
            "{\"issuanceId\":\"x\",\"lastGroup\":\"CANARY_GROUP_BODY\",\"extra\":1}",
            "{\"group\":\"CANARY_GROUP_BODY\"}",
            "{\"issuanceId\":\"x\",\"lastGroup\":\"CANARY_GROUP_BODY\"",
            "CANARY_GROUP_BODY"),
        "CANARY_GROUP_BODY");
    assertInvalidRequests(
        "/api/book/setup/encrypted",
        "text/plain",
        List.of("{\"issuanceId\":\"x\",\"lastGroup\":\"CANARY_GROUP_BODY\"}"),
        "CANARY_GROUP_BODY");
  }

  @Test
  void setupPlainWithABadBodyIs400InvalidRequestWithEmptyParamsAndNoCanary() throws Exception {
    start(Mode.SERVER, tmp.resolve("badsetupplain.sqlite"));
    assertInvalidRequests(
        "/api/book/setup/plain",
        "application/json",
        List.of(
            "[]",
            "{}",
            "{\"confirmNotEncrypted\":false}",
            "{\"confirmNotEncrypted\":\"CANARY_PLAIN_BODY\"}",
            "{\"confirmNotEncrypted\":true,\"extra\":\"CANARY_PLAIN_BODY\"}",
            "{\"confirmNotEncrypted\":true",
            "CANARY_PLAIN_BODY"),
        "CANARY_PLAIN_BODY");
    assertInvalidRequests(
        "/api/book/setup/plain", "text/plain", List.of("{\"confirmNotEncrypted\":true}"));
    assertState(get("/api/book/state"), "NO_BOOK", false);
  }

  @Test
  void recoveryKeyWithABadBodyIs400InvalidRequestWithEmptyParamsAndNoCanary() throws Exception {
    Path file = tmp.resolve("badshow.sqlite");
    encryptedBook(file);
    start(Mode.SERVER, file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertInvalidRequests(
        "/api/book/recovery-key", "application/json", passwordBodies(), CANARY_BODY);
    assertInvalidRequests("/api/book/recovery-key", "text/plain", validPasswordBody(), CANARY_BODY);
  }

  // ---- review fixes ----

  @Test
  void aLanClientInServerModeIsToldBeforeItSendsASecretThatItMayNot() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    start(Mode.SERVER, tmp.resolve("lan.sqlite"));

    forwardedFor = "192.168.1.20";
    Resp lan = get("/api/book/state");
    assertState(lan, "NO_BOOK", false);
    assertFalse(lan.json().get("secretsAllowed").asBoolean(), lan.body());
    assertError(
        post("/api/book/setup/key", "{\"password\":" + quote(PASSWORD) + "}"),
        403,
        "SECRET_NEEDS_TLS");
    // Choosing a book without a password is the operator's decision too, not a LAN client's.
    assertError(
        post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"), 403, "SECRET_NEEDS_TLS");
    assertFalse(Files.exists(bookFile), "no book was made");
  }

  @Test
  void aLanClientInServerModeMayNotLockABookItCouldNotUnlock() throws Exception {
    Path file = tmp.resolve("lan-lock.sqlite");
    encryptedBook(file);
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    start(Mode.SERVER, file);
    forwardedFor = "127.0.0.1";
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    forwardedFor = "192.168.1.20";
    assertError(post("/api/book/lock", null), 403, "SECRET_NEEDS_TLS");
    assertState(get("/api/book/state"), "UNLOCKED", true);

    // The server itself still may.
    forwardedFor = "127.0.0.1";
    assertState(post("/api/book/lock", null), "LOCKED", true);
  }

  @Test
  void aLoopbackClientInServerModeMaySendSecrets() throws Exception {
    start(Mode.SERVER, tmp.resolve("loopback-secrets.sqlite"));
    Resp r = get("/api/book/state");
    assertTrue(r.json().get("secretsAllowed").asBoolean(), r.body());
  }

  @Test
  void theStandaloneWindowMaySendSecrets() throws Exception {
    start(Mode.STANDALONE, tmp.resolve("standalone-secrets.sqlite"));
    Resp r = get("/api/book/state");
    assertTrue(r.json().get("secretsAllowed").asBoolean(), r.body());
  }

  @Test
  void aSetupWhoseBookWasMadeButDidNotOpenLeavesItLockedWithItsKeysAndRefusesAnotherSetup() {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve("made-not-opened.sqlite");
    List<String> heard = new CopyOnWriteArrayList<>();
    try (BookHolder h =
        new BookHolder(
            file,
            log,
            Locale.ROOT,
            b -> {
              if (b == null) {
                return null;
              }
              throw new IllegalStateException("synthetic failure after the book was made");
            },
            null,
            new UnlockThrottle(),
            BookState.NO_BOOK,
            false,
            null)) {
      h.onChange(s -> heard.add(s.state().name()));
      BookHolder.Issued issued = h.beginEncryptedSetup(PasswordKey.utf8Nfc(PASSWORD));
      char[] key = issued.recoveryKey();
      char[] last = Arrays.copyOfRange(key, key.length - 4, key.length);
      assertThrows(
          IllegalStateException.class, () -> h.finishEncryptedSetup(issued.issuanceId(), last));

      assertStatus(BookState.LOCKED, true, h.status());
      assertEquals(List.of("LOCKED"), heard, "every window is told to show the unlock screen");
      ApiException again =
          assertThrows(ApiException.class, () -> h.beginEncryptedSetup(PasswordKey.utf8Nfc("x")));
      assertEquals(ErrorCode.BOOK_EXISTS, again.code());
      assertTrue(Files.exists(KeyFile.pathFor(file)), "the book's wraps are kept");
      byte[] dataKey =
          KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, PasswordKey.utf8Nfc(PASSWORD));
      assertEquals(32, dataKey.length, "the password still opens the book that was made");
    }
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void anUnlockCredentialGivenAsABooleanIsInvalidNotAbsent() throws Exception {
    start(Mode.SERVER, plainBook("bool-credential.sqlite"));
    for (String body :
        List.of(
            "{\"password\":\"CANARY_BOOL_PW_1f4a\",\"recoveryKey\":true}",
            "{\"password\":false,\"recoveryKey\":\"CANARY_BOOL_PW_1f4a\"}")) {
      Resp r = post("/api/book/unlock", body);
      assertError(r, 400, "INVALID_REQUEST");
      assertFalse(r.body().contains("CANARY_BOOL_PW"));
    }
  }

  @Test
  void showRecoveryKeyRefusesAKeyFileOfAnotherBookThatHasTheSamePassword() throws Exception {
    Path file = tmp.resolve("paired-wrongly.sqlite");
    byte[] dataKey = encryptedBook(file);
    // A restore paired this book with another book's key file, made with the same password.
    KeyFile.create(BookUnlock.newDataKey(), PasswordKey.utf8Nfc(PASSWORD))
        .replace(file, KeyFile.read(file, log).fileKeyId(), log);
    start(Mode.SERVER, file);
    assertState(unlockWithRecoveryKey(new String(RecoveryKey.format(dataKey))), "UNLOCKED", true);

    Resp shown = post("/api/book/recovery-key", "{\"password\":" + quote(PASSWORD) + "}");
    assertError(shown, 409, "BOOK_KEY_FILE_INVALID");
    assertFalse(RECOVERY_KEY.matcher(shown.body()).find(), "no key is shown");
    assertFalse(HEX64.matcher(shown.body()).find(), "no key is shown");
  }

  @Test
  void aPlainSetupWhoseBookDidNotOpenCanBeRetriedWithoutMakingAnother() {
    Path file = tmp.resolve("plain-retry.sqlite");
    AtomicBoolean failNext = new AtomicBoolean(true);
    try (BookHolder h =
        new BookHolder(
            file,
            log,
            Locale.ROOT,
            b -> {
              if (b != null && failNext.getAndSet(false)) {
                throw new IllegalStateException("synthetic failure after the book was made");
              }
              return null;
            },
            null,
            new UnlockThrottle(),
            BookState.NO_BOOK,
            false,
            null)) {
      assertThrows(IllegalStateException.class, h::setupPlain);
      assertTrue(Files.exists(file));
      assertStatus(BookState.NO_BOOK, false, h.status());
      // An encrypted setup may not take its place now.
      ApiException refused =
          assertThrows(ApiException.class, () -> h.beginEncryptedSetup(new byte[] {1}));
      assertEquals(ErrorCode.BOOK_EXISTS, refused.code());

      assertStatus(BookState.UNLOCKED, false, h.setupPlain());
    }
  }
}
