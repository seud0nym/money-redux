package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.BookStatuses.assertStatus;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
import io.github.seud0nym.moneyredux.server.book.RecoveryKey;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Encrypting, removing the encryption of, re-keying and changing the password of the book over HTTP
 * (issue #274; docs/schema-design.md D18.6, D18.8). Written from the acceptance criteria before the
 * feature. Synthetic data, canary strings: no password, recovery key or key may reach a log. Not
 * covered: an import running gives 409 BOOK_BUSY, because holding an import RUNNING needs the fake
 * extractor and staging fixtures private to {@code ImportApiTest}.
 */
class BookRekeyApiTest {

  private static final String PASSWORD = "CANARY_PASSWORD_8c3d";
  private static final String NEW_PASSWORD = "CANARY_NEW_PASSWORD_41ba";
  private static final String WRONG_PASSWORD = "CANARY_WRONG_PASSWORD_e07f";
  private static final String CANARY_PAYEE = "CANARY_PAYEE_REKEY_b19e";
  private static final String CANARY_DIR = "CANARY_REKEY_API_DIR_6a2c";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(UTF_8);

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> secrets = new ArrayList<>();

  /** The issuance of the last key {@link #shown}: what its window sends back. */
  private String issuanceId = "none-issued";

  private Path bookFile;
  private BookHolder holder;
  private Javalin app;
  private WindowTracker tracker;

  private record Resp(int status, String body, HttpHeaders headers) {
    JsonNode json() throws Exception {
      return new ObjectMapper().readTree(body);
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

  private void start(Path file) {
    bookFile = file;
    restart();
  }

  private void restart() {
    stopServer();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            tmp,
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

  private String logged() {
    return logBuffer.toString(UTF_8);
  }

  // ---- fixtures ----

  /** A plain book with one canary payee. */
  private Path plainBook(String name) throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve(name);
    Files.createDirectories(file.getParent());
    try (Book b = Book.create(file, log);
        Connection c = b.connection();
        PreparedStatement ps = c.prepareStatement("insert into payee (uid, name) values (?, ?)")) {
      ps.setString(1, io.github.seud0nym.moneyredux.server.book.Uid.next());
      ps.setString(2, CANARY_PAYEE);
      ps.executeUpdate();
    }
    return file;
  }

  /** An encrypted book with one canary payee and its key file (PASSWORD); returns the data key. */
  private byte[] encryptedBook(Path file) throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Files.createDirectories(file.getParent());
    byte[] key = BookUnlock.newDataKey();
    try (Book b = Book.create(file, key, log);
        Connection c = b.connection();
        PreparedStatement ps = c.prepareStatement("insert into payee (uid, name) values (?, ?)")) {
      ps.setString(1, io.github.seud0nym.moneyredux.server.book.Uid.next());
      ps.setString(2, CANARY_PAYEE);
      ps.executeUpdate();
    }
    KeyFile.create(key, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    return key;
  }

  private static boolean startsLikePlainSqlite(Path file) throws Exception {
    try (var in = Files.newInputStream(file)) {
      return Arrays.equals(in.readNBytes(SQLITE_HEADER.length), SQLITE_HEADER);
    }
  }

  // ---- http ----

  private Resp post(String path, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    b.header("Content-Type", "application/json");
    b.POST(
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String path) throws Exception {
    HttpRequest r =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).GET().build();
    HttpResponse<String> resp = http.send(r, HttpResponse.BodyHandlers.ofString());
    return new Resp(resp.statusCode(), resp.body(), resp.headers());
  }

  private static String q(String s) {
    return "\"" + s + "\"";
  }

  private Resp unlock(String password) throws Exception {
    return post("/api/book/unlock", "{\"password\":" + q(password) + "}");
  }

  private Resp unlockWithRecoveryKey(String key) throws Exception {
    return post("/api/book/unlock", "{\"recoveryKey\":" + q(key) + "}");
  }

  private Resp beginEncrypt() throws Exception {
    return post("/api/book/encrypt/key", "{\"password\":" + q(PASSWORD) + "}");
  }

  /** Step 2 for the key last {@link #shown}. */
  private Resp finish(String path, String lastGroup) throws Exception {
    return finish(path, issuanceId, lastGroup);
  }

  private Resp finish(String path, String issuance, String lastGroup) throws Exception {
    return post(path, "{\"issuanceId\":" + q(issuance) + ",\"lastGroup\":" + q(lastGroup) + "}");
  }

  private Resp beginRotate() throws Exception {
    return post("/api/book/rotate/key", "{\"password\":" + q(PASSWORD) + "}");
  }

  private Resp decrypt(String password, String confirm) throws Exception {
    return post(
        "/api/book/decrypt",
        "{\"password\":"
            + q(password)
            + (confirm == null ? "" : ",\"confirmNotEncrypted\":" + confirm)
            + "}");
  }

  private Resp changePasswordWithPassword(String current, String next) throws Exception {
    return post(
        "/api/book/password", "{\"password\":" + q(current) + ",\"newPassword\":" + q(next) + "}");
  }

  private Resp changePasswordWithRecoveryKey(String recovery, String next) throws Exception {
    return post(
        "/api/book/password",
        "{\"recoveryKey\":" + q(recovery) + ",\"newPassword\":" + q(next) + "}");
  }

  private static String lastGroup(String recovery) {
    return recovery.substring(recovery.length() - 4);
  }

  private static String wrongGroup(String recovery) {
    String last = lastGroup(recovery);
    return (last.charAt(0) == 'A' ? 'B' : 'A') + last.substring(1);
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
    assertNoStore(r);
  }

  private void assertState(Resp r, String state, boolean encrypted) throws Exception {
    assertEquals(200, r.status(), r.body());
    assertEquals(state, r.json().get("state").asText());
    assertEquals(encrypted, r.json().get("encrypted").asBoolean());
    assertNoStore(r);
  }

  private static void assertNoStore(Resp r) {
    assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
  }

  /** A key shown by a route: remembered, as is its issuance, and both forbidden in the logs. */
  private String shown(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    assertNoStore(r);
    String recovery = r.json().get("recoveryKey").asText();
    secrets.add(recovery);
    secrets.add(recovery.replace("-", ""));
    secrets.add(HexFormat.of().formatHex(RecoveryKey.parse(recovery)));
    // Showing the recovery key again issues nothing.
    if (r.json().has("issuanceId")) {
      issuanceId = r.json().get("issuanceId").asText();
      secrets.add(issuanceId);
    }
    return recovery;
  }

  private void assertNothingLogged() {
    String all = logged();
    for (String s :
        List.of(
            PASSWORD,
            NEW_PASSWORD,
            WRONG_PASSWORD,
            CANARY_PAYEE,
            CANARY_DIR,
            "CANARY_COPY_LEFT_7e02")) {
      assertFalse(all.contains(s), "the log holds a canary of length " + s.length());
    }
    for (String s : secrets) {
      assertFalse(all.contains(s), "the log holds a key of length " + s.length());
    }
  }

  private void assertServesData() throws Exception {
    Resp payees = get("/api/payees");
    assertEquals(200, payees.status(), payees.body());
    assertTrue(payees.body().contains(CANARY_PAYEE), "the book's data is served");
    assertEquals(200, get("/api/accounts").status());
  }

  // ---- encrypt ----

  @Test
  void encryptFlowAsksForTheLastGroupThenEncryptsAndTheBookKeepsServingItsData() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = plainBook("plain.sqlite");
    start(file);
    assertState(get("/api/book/state"), "UNLOCKED", false);

    String recovery = shown(beginEncrypt());
    assertTrue(recovery.matches("([0-9A-HJKMNP-TV-Z]{4}-){13}[0-9A-HJKMNP-TV-Z]{4}"));
    assertTrue(startsLikePlainSqlite(file), "nothing changes until the key is confirmed");

    assertError(finish("/api/book/encrypt", wrongGroup(recovery)), 400, "RECOVERY_NOT_CONFIRMED");
    assertTrue(startsLikePlainSqlite(file));

    assertState(finish("/api/book/encrypt", lastGroup(recovery)), "UNLOCKED", true);
    assertFalse(startsLikePlainSqlite(file), "the book file is encrypted");
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file)));
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".rekey")));
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".keys.new")));
    assertServesData();
    assertEquals(
        -1,
        indexOf(Files.readAllBytes(file), CANARY_PAYEE.getBytes(UTF_8)),
        "no plain row text in the book");

    assertState(post("/api/book/lock", null), "LOCKED", true);
    // A book route, not one of the book's own: Cache-Control on every route is a later issue.
    Resp locked = get("/api/accounts");
    assertEquals(423, locked.status(), locked.body());
    assertEquals("BOOK_LOCKED", locked.json().get("code").asText());
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertServesData();

    restart();
    assertState(get("/api/book/state"), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void encryptAcceptsTheRightLastGroupAfterAWrongOneBecauseTheChangeStaysPending()
      throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start(plainBook("retry.sqlite"));
    String recovery = shown(beginEncrypt());
    assertError(finish("/api/book/encrypt", wrongGroup(recovery)), 400, "RECOVERY_NOT_CONFIRMED");
    assertState(
        finish("/api/book/encrypt", lastGroup(recovery).toLowerCase(Locale.ROOT)),
        "UNLOCKED",
        true);
  }

  /**
   * A plain book that does not reopen after a failed encrypt (#313): the file is moved aside once
   * the book has closed, so neither the re-key nor the reopen finds it.
   *
   * @return where the book was moved to
   */
  private Path failToReopenPlainBook(String name) throws Exception {
    start(plainBook(name));
    Path aside = bookFile.resolveSibling(name + ".aside");
    AtomicBoolean moved = new AtomicBoolean();
    holder.onChange(
        status -> {
          if (status.state() == BookState.REKEYING && moved.compareAndSet(false, true)) {
            assertDoesNotThrow(() -> Files.move(bookFile, aside));
          }
        });
    String recovery = shown(beginEncrypt());
    assertError(finish("/api/book/encrypt", lastGroup(recovery)), 500, "INTERNAL_ERROR");
    assertState(get("/api/book/state"), "LOCKED", false);
    return aside;
  }

  @Test
  void aPlainBookThatDidNotReopenIsOpenedAgainWithoutASecret() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path aside = failToReopenPlainBook("reopen.sqlite");

    // Still not there: the book stays as it was, and no file is made in its place.
    assertError(post("/api/book/reopen", null), 500, "INTERNAL_ERROR");
    assertState(get("/api/book/state"), "LOCKED", false);
    assertFalse(Files.exists(bookFile));

    Files.move(aside, bookFile);
    assertState(post("/api/book/reopen", null), "UNLOCKED", false);
    assertState(post("/api/book/reopen", null), "UNLOCKED", false);
    assertNothingLogged();
  }

  @Test
  void aPlainBookFoundDamagedOnReopenOffersARestore() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    failToReopenPlainBook("ruined.sqlite");
    Files.writeString(bookFile, "no database at all");

    assertError(post("/api/book/reopen", null), 423, "BOOK_DAMAGED");
    assertState(get("/api/book/state"), "DAMAGED", false);
    assertError(post("/api/book/reopen", null), 423, "BOOK_DAMAGED");
    assertNothingLogged();
  }

  @Test
  void anEncryptedBookIsNotReopenedWithoutItsPassword() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start(plainBook("credentials.sqlite"));
    String recovery = shown(beginEncrypt());
    assertState(finish("/api/book/encrypt", lastGroup(recovery)), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);

    assertError(post("/api/book/reopen", null), 423, "BOOK_LOCKED");
    assertState(get("/api/book/state"), "LOCKED", true);
    assertNothingLogged();
  }

  @Test
  void theHoldersListenerSeesRekeyingThenUnlockedDuringAnEncrypt() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start(plainBook("listen.sqlite"));
    List<BookStatus> seen = new CopyOnWriteArrayList<>();
    holder.onChange(seen::add);
    String recovery = shown(beginEncrypt());
    assertState(finish("/api/book/encrypt", lastGroup(recovery)), "UNLOCKED", true);

    assertEquals(2, seen.size(), "REKEYING, then UNLOCKED: " + seen);
    assertStatus(BookState.REKEYING, false, seen.get(0));
    assertStatus(BookState.UNLOCKED, true, seen.get(1));
    assertEquals(seen.get(0).stateNumber() + 1, seen.get(1).stateNumber());
  }

  @Test
  void finishWithoutBeginIs409SetupNotStarted() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = plainBook("nobegin.sqlite");
    start(file);
    assertError(finish("/api/book/encrypt", "ABCD"), 409, "SETUP_NOT_STARTED");
    assertTrue(startsLikePlainSqlite(file));

    Path enc = tmp.resolve(CANARY_DIR).resolve("nobegin-enc.sqlite");
    encryptedBook(enc);
    start(enc);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertError(finish("/api/book/rotate", "ABCD"), 409, "SETUP_NOT_STARTED");
  }

  // ---- wrong state ----

  @Test
  void encryptKeyOnAnEncryptedBookIs409BookEncrypted() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("already.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertError(beginEncrypt(), 409, "BOOK_ENCRYPTED");
  }

  @Test
  void rotateKeyDecryptAndPasswordOnAPlainBookAre409BookNotEncrypted() throws Exception {
    start(plainBook("plainstate.sqlite"));
    assertError(beginRotate(), 409, "BOOK_NOT_ENCRYPTED");
    assertError(decrypt(PASSWORD, "true"), 409, "BOOK_NOT_ENCRYPTED");
    assertError(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), 409, "BOOK_NOT_ENCRYPTED");
    assertTrue(startsLikePlainSqlite(bookFile));
  }

  @Test
  void everyRekeyRouteAnswers423BookLockedWhileTheBookIsLocked() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("locked.sqlite");
    byte[] key = encryptedBook(file);
    start(file);
    assertState(get("/api/book/state"), "LOCKED", true);
    String recovery = new String(RecoveryKey.format(key));
    secrets.add(recovery);
    assertError(beginEncrypt(), 423, "BOOK_LOCKED");
    assertError(finish("/api/book/encrypt", "ABCD"), 423, "BOOK_LOCKED");
    assertError(beginRotate(), 423, "BOOK_LOCKED");
    assertError(finish("/api/book/rotate", "ABCD"), 423, "BOOK_LOCKED");
    assertError(decrypt(PASSWORD, "true"), 423, "BOOK_LOCKED");
    assertError(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), 423, "BOOK_LOCKED");
    assertError(changePasswordWithRecoveryKey(recovery, NEW_PASSWORD), 423, "BOOK_LOCKED");
    assertState(get("/api/book/state"), "LOCKED", true);
  }

  // ---- rotate ----

  @Test
  void rotateFlowReplacesTheRecoveryKeySoTheOldOneNoLongerUnlocks() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate.sqlite");
    byte[] oldKey = encryptedBook(file);
    String oldRecovery = new String(RecoveryKey.format(oldKey));
    secrets.add(oldRecovery);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    assertError(
        post("/api/book/rotate/key", "{\"password\":" + q(WRONG_PASSWORD) + "}"),
        401,
        "UNLOCK_FAILED");
    String newRecovery = shown(beginRotate());
    assertTrue(!newRecovery.equals(oldRecovery));
    assertError(finish("/api/book/rotate", wrongGroup(newRecovery)), 400, "RECOVERY_NOT_CONFIRMED");
    assertState(finish("/api/book/rotate", lastGroup(newRecovery)), "UNLOCKED", true);
    assertServesData();
    assertTrue(Book.encryptedOnDisk(file));
    assertFalse(Book.keyOpens(file, oldKey), "the old key no longer opens the book");

    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertError(unlockWithRecoveryKey(oldRecovery), 401, "UNLOCK_FAILED");
    assertState(unlockWithRecoveryKey(newRecovery), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  /**
   * Two windows begin the same change, and their keys end in the same group: what the first window
   * then types is right for the second one's key too. It must not commit that key.
   */
  @Test
  void anEncryptIsNotFinishedWithTheIssuanceOfAnEarlierStepOne() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = plainBook("two-windows-encrypt.sqlite");
    start(file);
    shown(beginEncrypt());
    String first = issuanceId;
    String recovery = shown(beginEncrypt());
    String second = issuanceId;

    assertError(
        finish("/api/book/encrypt", first, lastGroup(recovery)), 409, "RECOVERY_KEY_SUPERSEDED");
    assertState(get("/api/book/state"), "UNLOCKED", false);
    assertTrue(startsLikePlainSqlite(file), "nothing is encrypted for the earlier key");

    // The refusal leaves the later change to be finished.
    assertState(finish("/api/book/encrypt", second, lastGroup(recovery)), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aRotationIsNotFinishedWithTheIssuanceOfAnEarlierStepOne() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("two-windows-rotate.sqlite");
    byte[] oldKey = encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    shown(beginRotate());
    String first = issuanceId;
    String recovery = shown(beginRotate());
    String second = issuanceId;

    assertError(
        finish("/api/book/rotate", first, lastGroup(recovery)), 409, "RECOVERY_KEY_SUPERSEDED");
    assertTrue(Book.keyOpens(file, oldKey), "the book keeps its key");

    assertState(finish("/api/book/rotate", second, lastGroup(recovery)), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void stepTwoWithoutAnIssuanceIsRefusedAndLeavesTheChangePending() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("no-issuance.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    String recovery = shown(beginRotate());
    String body = "{\"lastGroup\":" + q(lastGroup(recovery)) + "}";
    assertError(post("/api/book/rotate", body), 400, "INVALID_REQUEST");
    assertError(post("/api/book/encrypt", body), 400, "INVALID_REQUEST");
    assertState(finish("/api/book/rotate", lastGroup(recovery)), "UNLOCKED", true);
  }

  @Test
  void aRequestRefusedForItsPasswordLeavesAnotherWindowsPendingRotation() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-refused.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    String recovery = shown(beginRotate());
    String wrong = "{\"password\":" + q(WRONG_PASSWORD) + "}";
    assertError(post("/api/book/rotate/key", wrong), 401, "UNLOCK_FAILED");
    assertError(decrypt(WRONG_PASSWORD, "true"), 401, "UNLOCK_FAILED");
    assertError(
        changePasswordWithRecoveryKey("CANARY-NOT-A-KEY", NEW_PASSWORD),
        400,
        "RECOVERY_KEY_INVALID");
    assertState(finish("/api/book/rotate", lastGroup(recovery)), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aPasswordChangeRefusedLeavesAPendingRotationAndOneMadeDropsIt() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-password.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    String recovery = shown(beginRotate());
    assertError(changePasswordWithPassword(WRONG_PASSWORD, NEW_PASSWORD), 401, "UNLOCK_FAILED");
    // Still pending: a wrong group is told apart from a change that was dropped.
    assertError(finish("/api/book/rotate", wrongGroup(recovery)), 400, "RECOVERY_NOT_CONFIRMED");

    assertState(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), "UNLOCKED", true);
    // The pending wraps were made with the password just replaced.
    assertError(finish("/api/book/rotate", lastGroup(recovery)), 409, "SETUP_NOT_STARTED");
    assertNothingLogged();
  }

  @Test
  void aThrottledRequestLeavesAnotherWindowsPendingRotation() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-throttled.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    String recovery = shown(beginRotate());
    for (int i = 0; i < UnlockThrottle.FREE_FAILURES; i++) {
      assertError(decrypt(WRONG_PASSWORD, "true"), 401, "UNLOCK_FAILED");
    }
    // The throttle's clock is frozen: every later attempt waits, even with the right password.
    assertError(beginRotate(), 429, "UNLOCK_THROTTLED");
    assertError(decrypt(PASSWORD, "true"), 429, "UNLOCK_THROTTLED");
    assertError(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), 429, "UNLOCK_THROTTLED");
    assertState(finish("/api/book/rotate", lastGroup(recovery)), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aRemovalOfEncryptionThatFailsLeavesAPendingRotation() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-decrypt-failed.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    String recovery = shown(beginRotate());
    Path inside = blockTheCopyDuringTheNextRekey(file);
    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    Files.delete(inside);
    blockNoMore = true;

    assertState(finish("/api/book/rotate", lastGroup(recovery)), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void aRefusedMachineKeyRequestLeavesAnotherWindowsPendingRotation() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-machine-refused.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    String newRecovery = shown(beginRotate());
    String wrong = "{\"password\":" + q(WRONG_PASSWORD) + "}";
    assertError(post(BookHandler.MACHINE_KEY_PATH, wrong), 401, "UNLOCK_FAILED");
    assertError(post(BookHandler.MACHINE_KEY_REVOKE_PATH, wrong), 401, "UNLOCK_FAILED");
    // A revoke with nothing to revoke writes nothing, so it leaves the rotation too.
    Resp revoked = post(BookHandler.MACHINE_KEY_REVOKE_PATH, "{\"password\":" + q(PASSWORD) + "}");
    assertEquals(200, revoked.status(), revoked.body());
    assertState(finish("/api/book/rotate", lastGroup(newRecovery)), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aMachineKeyWhoseKeyFileCannotBeWrittenLeavesAPendingRotation() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-machine-unwritten.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    String newRecovery = shown(beginRotate());
    // A folder where the key file's temp file goes: the write fails before the rename.
    Path blocker = Files.createDirectory(file.resolveSibling(file.getFileName() + ".keys.tmp"));
    Resp made = post(BookHandler.MACHINE_KEY_PATH, "{\"password\":" + q(PASSWORD) + "}");
    assertEquals(500, made.status(), made.body());
    Files.delete(blocker);
    assertState(finish("/api/book/rotate", lastGroup(newRecovery)), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void aMachineKeyMadeDuringAPendingRotationDropsTheRotation() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("rotate-machine-made.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    String newRecovery = shown(beginRotate());
    Resp made = post(BookHandler.MACHINE_KEY_PATH, "{\"password\":" + q(PASSWORD) + "}");
    assertEquals(200, made.status(), made.body());
    String machineKey = made.json().get("machineKey").asText();
    secrets.add(machineKey);
    secrets.add(machineKey.replace("-", ""));
    // The pending wraps would not carry the new machine key, so the rotation must start again.
    assertError(finish("/api/book/rotate", lastGroup(newRecovery)), 409, "SETUP_NOT_STARTED");
    assertNothingLogged();
  }

  // ---- decrypt ----

  @Test
  void decryptNeedsConfirmNotEncryptedToBeTrue() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("unconfirmed.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertError(decrypt(PASSWORD, null), 400, "INVALID_REQUEST");
    assertError(decrypt(PASSWORD, "false"), 400, "INVALID_REQUEST");
    assertTrue(Files.exists(KeyFile.pathFor(file)));
    assertFalse(startsLikePlainSqlite(file));
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void decryptWithAWrongPasswordIs401UnlockFailedAndTheBookStaysEncrypted() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("wrongdec.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertError(decrypt(WRONG_PASSWORD, "true"), 401, "UNLOCK_FAILED");
    assertFalse(startsLikePlainSqlite(file));
    assertTrue(Files.exists(KeyFile.pathFor(file)));
    assertServesData();
  }

  @Test
  void decryptRemovesTheEncryptionAndTheKeyFileAndTheBookKeepsServingItsData() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("decrypt.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);

    assertState(decrypt(PASSWORD, "true"), "UNLOCKED", false);
    assertTrue(startsLikePlainSqlite(file), "the book file is plain");
    assertFalse(Files.exists(KeyFile.pathFor(file)), "the key file is gone");
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + ".rekey")));
    assertServesData();

    restart();
    assertState(get("/api/book/state"), "UNLOCKED", false);
    assertServesData();
    assertNothingLogged();
  }

  /**
   * Ends {@link #blockTheCopyDuringTheNextRekey}. Volatile: the listener runs on a server thread.
   */
  private volatile boolean blockNoMore;

  /**
   * From the next re-key on, something at the copy's name that cannot be deleted: a folder that
   * holds something, on any system. Put there once the book is closed, so that key change fails.
   * Returns what to delete to let the folder be deleted.
   */
  private Path blockTheCopyDuringTheNextRekey(Path file) {
    Path copy = Rekey.copyPathFor(file);
    Path inside = copy.resolve("CANARY_COPY_LEFT_7e02");
    holder.onChange(
        s -> {
          if (s.state() == BookState.REKEYING && !blockNoMore) {
            assertDoesNotThrow(
                () -> {
                  Files.createDirectory(copy);
                  Files.createFile(inside);
                });
          }
        });
    return inside;
  }

  private boolean plainCopyLeft() throws Exception {
    return get("/api/book/state").json().required("plainCopyLeft").asBoolean();
  }

  private int cleanupFailures() {
    return logged().split("book\\.cleanup_failed", -1).length - 1;
  }

  @Test
  void aFailedDecryptThatLeavesItsPlainCopySaysSoAndTheCopyIsRetriedAtLockAndTheNextChange()
      throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("copy-left.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path inside = blockTheCopyDuringTheNextRekey(file);
    Path copy = Rekey.copyPathFor(file);
    assertFalse(plainCopyLeft());

    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    assertTrue(plainCopyLeft());

    assertTrue(Files.exists(copy));
    assertState(get("/api/book/state"), "UNLOCKED", true);
    assertFalse(startsLikePlainSqlite(file), "the book is still encrypted");
    assertServesData();

    int failures = cleanupFailures();
    List<BookStatus> seen = new CopyOnWriteArrayList<>();
    holder.onChange(seen::add);
    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    assertEquals(failures + 1, cleanupFailures(), "tried again before the next change");
    String recovery = shown(beginRotate());
    assertError(finish("/api/book/rotate", lastGroup(recovery)), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    assertEquals(failures + 2, cleanupFailures());
    assertEquals(List.of(), seen, "the book is not closed for a change that cannot be made");

    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertEquals(failures + 3, cleanupFailures(), "tried again at lock");
    assertTrue(Files.exists(copy));
    assertTrue(plainCopyLeft(), "still said while locked");

    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Files.delete(inside);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertFalse(Files.exists(copy), "deleted at lock");
    assertFalse(plainCopyLeft(), "said no more once it is gone");
    assertEquals(failures + 3, cleanupFailures());
    assertFalse(logged().contains("CANARY_COPY_LEFT_7e02"));
    assertNothingLogged();
  }

  @Test
  void lockingABookThatIsAlreadyLockedRetriesTheCopyAndTellsEveryWindowOnceItIsGone()
      throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("copy-locked.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path inside = blockTheCopyDuringTheNextRekey(file);
    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    assertState(post("/api/book/lock", null), "LOCKED", true);
    List<BookStatus> seen = new CopyOnWriteArrayList<>();
    holder.onChange(seen::add);

    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertEquals(List.of(), seen, "nothing changed");
    Files.delete(inside);
    assertState(post("/api/book/lock", null), "LOCKED", true);

    assertFalse(Files.exists(Rekey.copyPathFor(file)));
    assertEquals(1, seen.size());
    assertStatus(BookState.LOCKED, true, seen.get(0));
    assertNothingLogged();
  }

  @Test
  void aPlainCopyThatCanBeDeletedAgainDoesNotStopTheNextChange() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("copy-freed.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    // As a failed removal leaves it, once whatever held it has let go.
    Files.write(Rekey.copyPathFor(file), SQLITE_HEADER);

    assertState(decrypt(PASSWORD, "true"), "UNLOCKED", false);

    assertFalse(Files.exists(Rekey.copyPathFor(file)));
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void aConfirmedNewKeyRefusedForAPlainCopyLeftCanBeUsedOnceTheCopyIsGone() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("copy-rotate.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path inside = blockTheCopyDuringTheNextRekey(file);
    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    String recovery = shown(beginRotate());
    assertError(finish("/api/book/rotate", lastGroup(recovery)), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");

    Files.delete(inside);
    Files.delete(Rekey.copyPathFor(file));
    // As the failed removal leaves it, now deletable; the next re-key is not blocked again.
    Files.write(Rekey.copyPathFor(file), SQLITE_HEADER);
    blockNoMore = true;

    assertState(finish("/api/book/rotate", lastGroup(recovery)), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void aPlainCopyLeftIsReportedEvenWhenTheBookCannotBeOpenedAgain() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("copy-unopened.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    blockTheCopyDuringTheNextRekey(file);
    Path away = file.resolveSibling("away");
    holder.onChange(
        s -> {
          if (s.state() == BookState.REKEYING) {
            assertDoesNotThrow(() -> Files.move(file, away));
          }
        });

    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");

    assertState(get("/api/book/state"), "LOCKED", true);
    Files.move(away, file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void aPlainCopyLeftByAFailedDecryptIsRetriedAtClose() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("copy-close.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path inside = blockTheCopyDuringTheNextRekey(file);
    assertError(decrypt(PASSWORD, "true"), 500, "BOOK_REKEY_PLAIN_COPY_LEFT");
    int failures = cleanupFailures();

    stopServer();
    assertEquals(failures + 1, cleanupFailures(), "tried again at close");
    assertTrue(Files.exists(Rekey.copyPathFor(file)));

    restart();
    assertTrue(Files.exists(Rekey.copyPathFor(file)), "the start could not delete it either");
    assertTrue(plainCopyLeft(), "a start says so");
    Files.delete(inside);
    stopServer();
    assertFalse(Files.exists(Rekey.copyPathFor(file)), "deleted at close, though still locked");
    assertNothingLogged();
  }

  @Test
  void aFailedEncryptThatLeavesItsCopyIsAPlainRekeyFailure() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = plainBook("copy-encrypt.sqlite");
    start(file);
    blockTheCopyDuringTheNextRekey(file);
    String recovery = shown(beginEncrypt());
    // The book itself is plain: a copy beside it gives nothing more away.
    assertError(finish("/api/book/encrypt", lastGroup(recovery)), 500, "BOOK_REKEY_FAILED");
    assertServesData();
    assertNothingLogged();
  }

  // ---- change password ----

  private int passwordChanges() throws Exception {
    return get("/api/book/state").json().required("passwordChanges").asInt();
  }

  @Test
  void changePasswordWithTheCurrentPasswordReplacesTheKeyFileAndNeverTouchesTheBook()
      throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pw.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] bookBefore = Files.readAllBytes(file);
    byte[] keysBefore = Files.readAllBytes(KeyFile.pathFor(file));

    assertError(changePasswordWithPassword(WRONG_PASSWORD, NEW_PASSWORD), 401, "UNLOCK_FAILED");
    assertArrayEquals(keysBefore, Files.readAllBytes(KeyFile.pathFor(file)));

    assertEquals(0, passwordChanges());
    assertState(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), "UNLOCKED", true);
    assertEquals(1, passwordChanges(), "other windows learn of the change");

    assertArrayEquals(bookBefore, Files.readAllBytes(file), "the book is not touched");
    assertFalse(Arrays.equals(keysBefore, Files.readAllBytes(KeyFile.pathFor(file))));
    assertFalse(Files.exists(KeyFile.tempPathFor(file)), "no .keys.tmp is left");
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertError(unlock(PASSWORD), 401, "UNLOCK_FAILED");
    assertState(unlock(NEW_PASSWORD), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  /**
   * Rotates the key of an unlocked book, then puts the old key file back and leaves the new one at
   * {@code <book>.keys.new}, as a rotation that could not rename it does. Returns the new recovery
   * key.
   */
  private String rotateLeavingTheKeyFilePending(Path file) throws Exception {
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] oldKeys = Files.readAllBytes(KeyFile.pathFor(file));
    String recovery = shown(beginRotate());
    assertState(finish("/api/book/rotate", lastGroup(recovery)), "UNLOCKED", true);
    Files.move(KeyFile.pathFor(file), Rekey.newKeyFilePathFor(file));
    Files.write(KeyFile.pathFor(file), oldKeys);
    return recovery;
  }

  @Test
  void aRotationWhoseKeyFileIsPendingSaysSoAndServesTheBookWithTheNewKey() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-rotate.sqlite");
    byte[] oldKey = encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    String recovery = shown(beginRotate());
    // Nothing can be renamed over a folder that holds something, on any system.
    Path keys = KeyFile.pathFor(file);
    Files.delete(keys);
    Files.createDirectory(keys);
    Path inside = Files.writeString(keys.resolve("CANARY_PENDING_52d1"), "");

    assertError(
        finish("/api/book/rotate", lastGroup(recovery)), 500, "BOOK_REKEY_KEY_FILE_PENDING");

    assertServesData();
    assertFalse(Book.keyOpens(file, oldKey), "the key is replaced");
    assertTrue(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    Files.delete(inside);
    Files.delete(keys);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertFalse(logged().contains("CANARY_PENDING_52d1"));
    assertNothingLogged();
  }

  @Test
  void unlockWithThePasswordFinishesAPendingKeyFileFirst() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-unlock.sqlite");
    encryptedBook(file);
    start(file);
    rotateLeavingTheKeyFilePending(file);
    assertState(post("/api/book/lock", null), "LOCKED", true);

    assertState(unlock(PASSWORD), "UNLOCKED", true);

    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertServesData();
    assertTrue(logged().contains("book.rekey_recovered"));
    assertNothingLogged();
  }

  @Test
  void showingTheRecoveryKeyFinishesAPendingKeyFileFirst() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-show.sqlite");
    encryptedBook(file);
    start(file);
    String recovery = rotateLeavingTheKeyFilePending(file);

    Resp r = post("/api/book/recovery-key", "{\"password\":" + q(PASSWORD) + "}");

    assertEquals(recovery, shown(r));
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertNothingLogged();
  }

  @Test
  void changePasswordFinishesAPendingKeyFileFirst() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-change.sqlite");
    encryptedBook(file);
    start(file);
    rotateLeavingTheKeyFilePending(file);

    assertState(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), "UNLOCKED", true);

    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlock(NEW_PASSWORD), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void aBackupFinishesAPendingKeyFileFirst() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-backup.sqlite");
    encryptedBook(file);
    start(file);
    rotateLeavingTheKeyFilePending(file);
    byte[] pending = Files.readAllBytes(Rekey.newKeyFilePathFor(file));

    Resp r =
        post(
            "/api/book/backup",
            "{\"backupPassword\":" + q(NEW_PASSWORD) + ",\"password\":" + q(PASSWORD) + "}");

    assertEquals(200, r.status(), r.body());
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertArrayEquals(pending, Files.readAllBytes(KeyFile.pathFor(file)));
    assertTrue(logged().contains("book.rekey_recovered"));
    assertNothingLogged();
  }

  @Test
  void makingAMachineKeyFinishesAPendingKeyFileFirst() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-machine.sqlite");
    encryptedBook(file);
    start(file);
    rotateLeavingTheKeyFilePending(file);

    Resp r = post("/api/book/machine-key", "{\"password\":" + q(PASSWORD) + "}");

    assertEquals(200, r.status(), r.body());
    secrets.add(r.json().get("machineKey").asText());
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertTrue(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertServesData();
    assertNothingLogged();
  }

  @Test
  void revokingAMachineKeyFinishesAPendingKeyFileFirst() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-revoke.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path keys = KeyFile.pathFor(file);
    byte[] without = Files.readAllBytes(keys);
    Resp made = post("/api/book/machine-key", "{\"password\":" + q(PASSWORD) + "}");
    assertEquals(200, made.status(), made.body());
    secrets.add(made.json().get("machineKey").asText());
    // The key file with the machine wrap is pending, and the one before it is in place.
    Files.move(keys, Rekey.newKeyFilePathFor(file));
    Files.write(keys, without);

    Resp r = post("/api/book/machine-key/revoke", "{\"password\":" + q(PASSWORD) + "}");

    assertEquals(200, r.status(), r.body());
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertFalse(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));
    assertNothingLogged();
  }

  @Test
  void aPendingKeyFileThatCannotBeFinishedFailsThePasswordButNotTheRecoveryKey() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pending-stuck.sqlite");
    byte[] key = encryptedBook(file);
    String recovery = new String(RecoveryKey.format(key));
    secrets.add(recovery);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path keys = KeyFile.pathFor(file);
    byte[] before = Files.readAllBytes(keys);
    // Nothing can be renamed over a folder that holds something, on any system.
    Path pending = Rekey.newKeyFilePathFor(file);
    Files.write(pending, before);
    Files.delete(keys);
    Files.createDirectory(keys);
    Files.writeString(keys.resolve("CANARY_PENDING_52d1"), "");

    assertError(changePasswordWithPassword(PASSWORD, NEW_PASSWORD), 500, "INTERNAL_ERROR");
    assertError(
        post("/api/book/recovery-key", "{\"password\":" + q(PASSWORD) + "}"),
        500,
        "INTERNAL_ERROR");
    assertError(
        post("/api/book/backup", "{\"backupPassword\":" + q(NEW_PASSWORD) + "}"),
        500,
        "BACKUP_FAILED");
    for (String path : List.of("/api/book/machine-key", "/api/book/machine-key/revoke")) {
      assertError(post(path, "{\"password\":" + q(PASSWORD) + "}"), 500, "INTERNAL_ERROR");
    }
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertError(unlock(PASSWORD), 500, "INTERNAL_ERROR");
    assertState(get("/api/book/state"), "LOCKED", true);
    assertArrayEquals(before, Files.readAllBytes(pending));

    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertServesData();
    assertTrue(logged().contains("book.cleanup_failed"));
    assertFalse(logged().contains("CANARY_PENDING_52d1"));
    assertNothingLogged();
  }

  @Test
  void changePasswordWithTheRecoveryKeyWorksAndTheOldPasswordStopsWorking() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pwrecovery.sqlite");
    byte[] key = encryptedBook(file);
    String recovery = new String(RecoveryKey.format(key));
    secrets.add(recovery);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    byte[] bookBefore = Files.readAllBytes(file);

    assertState(changePasswordWithRecoveryKey(recovery, NEW_PASSWORD), "UNLOCKED", true);

    assertArrayEquals(bookBefore, Files.readAllBytes(file), "the book is not touched");
    assertFalse(Files.exists(KeyFile.tempPathFor(file)));
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertError(unlock(PASSWORD), 401, "UNLOCK_FAILED");
    assertState(unlock(NEW_PASSWORD), "UNLOCKED", true);
    assertState(post("/api/book/lock", null), "LOCKED", true);
    assertState(unlockWithRecoveryKey(recovery), "UNLOCKED", true);
    assertNothingLogged();
  }

  @Test
  void changePasswordWithTheRecoveryKeyWorksWithNoKeyFileADamagedOneAndAnotherBooks()
      throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pwafresh.sqlite");
    byte[] key = encryptedBook(file);
    String recovery = new String(RecoveryKey.format(key));
    secrets.add(recovery);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    Path keys = KeyFile.pathFor(file);

    Files.delete(keys);
    assertState(changePasswordWithRecoveryKey(recovery, NEW_PASSWORD), "UNLOCKED", true);
    assertArrayEquals(key, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, utf8(NEW_PASSWORD)));

    Files.writeString(keys, "CANARY_DAMAGED_KEY_FILE_90ab");
    assertState(changePasswordWithRecoveryKey(recovery, NEW_PASSWORD), "UNLOCKED", true);
    assertArrayEquals(key, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, utf8(NEW_PASSWORD)));
    assertEquals(
        "CANARY_DAMAGED_KEY_FILE_90ab", Files.readString(Rekey.unusedKeyFilePathFor(file)));

    KeyFile.create(BookUnlock.newDataKey(), utf8(PASSWORD))
        .replace(file, KeyFile.read(file, log).fileKeyId(), log);
    assertState(changePasswordWithRecoveryKey(recovery, NEW_PASSWORD), "UNLOCKED", true);
    assertArrayEquals(key, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, utf8(NEW_PASSWORD)));

    assertFalse(logged().contains("CANARY_DAMAGED_KEY_FILE_90ab"));
    assertNothingLogged();
  }

  private static byte[] utf8(String password) {
    return PasswordKey.utf8Nfc(password);
  }

  @Test
  void changePasswordWithAMalformedRecoveryKeyIs400RecoveryKeyInvalid() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("pwbad.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    assertError(
        changePasswordWithRecoveryKey("CANARY-NOT-A-KEY", NEW_PASSWORD),
        400,
        "RECOVERY_KEY_INVALID");
    assertFalse(logged().contains("CANARY-NOT-A-KEY"));
  }

  // ---- every response, every log ----

  @Test
  void everyRekeyRouteSendsCacheControlNoStoreOnSuccessAndOnFailure() throws Exception {
    Path file = tmp.resolve(CANARY_DIR).resolve("nostore.sqlite");
    encryptedBook(file);
    start(file);
    assertState(unlock(PASSWORD), "UNLOCKED", true);
    List<Resp> responses = new ArrayList<>();
    responses.add(beginEncrypt()); // 409
    responses.add(finish("/api/book/encrypt", "ABCD")); // 409
    Resp rotateKey = beginRotate(); // 200
    String recovery = shown(rotateKey);
    responses.add(rotateKey);
    responses.add(finish("/api/book/rotate", wrongGroup(recovery))); // 400
    responses.add(finish("/api/book/rotate", lastGroup(recovery))); // 200
    responses.add(changePasswordWithPassword(WRONG_PASSWORD, NEW_PASSWORD)); // 401
    responses.add(changePasswordWithPassword(PASSWORD, NEW_PASSWORD)); // 200
    responses.add(decrypt(NEW_PASSWORD, null)); // 400
    responses.add(decrypt(NEW_PASSWORD, "true")); // 200
    for (Resp r : responses) {
      assertNoStore(r);
    }
    assertNothingLogged();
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
}
