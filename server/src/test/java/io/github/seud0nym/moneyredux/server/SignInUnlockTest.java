package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.RecoveryKey;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A user's sign-in password as an unlock of the encrypted book in server mode (issue #506), as a
 * client sees it over HTTP and as the key file shows it. Synthetic data, canary strings.
 */
class SignInUnlockTest {

  private static final String ALICE = "CanaryAlice_7f3a";
  private static final String BOB = "CanaryBob_2c9d";
  private static final String PW = "CANARY_PW_ALICE_51be";
  private static final String BOB_PW = "CANARY_PW_BOB_a04c";
  private static final String WRONG_PW = "CANARY_PW_WRONG_6d1f";
  private static final String NEW_PW = "CANARY_PW_NEW_2b77";
  private static final String BOOK_PW = "CANARY_BOOK_PW_90ee";
  private static final String NEW_BOOK_PW = "CANARY_BOOK_PW_NEW_41ac";
  private static final String BACKUP_PW = "CANARY_BACKUP_PW_c3d8";
  private static final String BAD_HOLDER = "CANARY_NOT_A_UID_8b02";
  private static final String BOUNDARY = "moneyredux-test-boundary-506";
  private static final String UNLOCK_ROUTE = "/api/users/book-unlock";
  private static final String OFF_ROUTE = "/api/users/book-unlock/off";
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<String> secrets =
      new ArrayList<>(
          List.of(
              ALICE,
              BOB,
              PW,
              BOB_PW,
              WRONG_PW,
              NEW_PW,
              BOOK_PW,
              NEW_BOOK_PW,
              BACKUP_PW,
              BAD_HOLDER));

  private Path data;
  private Path bookFile;
  private byte[] dataKey;
  private BookHolder holder;
  private WindowTracker tracker;
  private Javalin app;
  private NetworkAccess access = NetworkAccess.DEFAULT;
  private String forwardedFor;

  private record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }
  }

  @BeforeEach
  void folders() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    data = Files.createDirectories(tmp.resolve("data"));
    bookFile = data.resolve("book.sqlite");
  }

  @AfterEach
  void stopAndCheckTheLog() {
    stopServer();
    String logged = logBuffer.toString(UTF_8).toLowerCase(Locale.ROOT);
    for (String secret : secrets) {
      assertFalse(logged.contains(secret.toLowerCase(Locale.ROOT)), "a canary was logged");
    }
  }

  // ---- set-up ----------------------------------------------------------------------------------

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

  private SignIn openSignIn() {
    return SignIn.open(
        data,
        log,
        new UnlockThrottle(() -> 0L),
        Clock.systemUTC(),
        new PasswordKey.Params(64, 1, 1));
  }

  private void restart() {
    stopServer();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            data.resolve("logs"),
            bookFile,
            Duration.ofSeconds(15),
            access,
            true,
            false,
            false,
            null);
    SignIn signIn = openSignIn();
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> 0L));
    tracker = WindowTracker.counting();
    app =
        ServerApp.create(
            c, log, tracker, null, signIn, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  private void makeEncryptedBook() {
    dataKey = BookUnlock.newDataKey();
    Book.create(bookFile, dataKey, log).close();
    KeyFile.create(dataKey, bytes(BOOK_PW)).writeFirst(bookFile, log);
    secrets.add(HexFormat.of().formatHex(dataKey));
    secretKey(new String(RecoveryKey.format(dataKey)));
  }

  private void secretKey(String recoveryKey) {
    secrets.add(recoveryKey);
    secrets.add(recoveryKey.replace("-", ""));
  }

  /** An encrypted book, served and unlocked, with Alice and Bob signed in: {alice, bob}. */
  private String[] twoUsers() throws Exception {
    makeEncryptedBook();
    restart();
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    secrets.add(code);
    String alice =
        session(
            post("/api/sign-in/first", json("code", code, "name", ALICE, "password", PW), null));
    addBob(alice);
    String bob = signIn(BOB, BOB_PW);
    unlockBook(alice);
    return new String[] {alice, bob};
  }

  // ---- requests --------------------------------------------------------------------------------

  private static byte[] bytes(String s) {
    return s.getBytes(UTF_8);
  }

  private static String json(String... namesAndValues) {
    ObjectNode o = JSON.createObjectNode();
    for (int i = 0; i < namesAndValues.length; i += 2) {
      o.put(namesAndValues[i], namesAndValues[i + 1]);
    }
    return o.toString();
  }

  private HttpRequest.Builder request(String path, String cookie) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    if (forwardedFor != null) {
      b.header("X-Forwarded-For", forwardedFor);
    }
    return b;
  }

  private Resp send(HttpRequest.Builder b) throws Exception {
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body(), r.headers());
  }

  private Resp get(String path, String cookie) throws Exception {
    return send(request(path, cookie).GET());
  }

  private Resp post(String path, String body, String cookie) throws Exception {
    HttpRequest.Builder b = request(path, cookie);
    if (body == null) {
      return send(b.POST(HttpRequest.BodyPublishers.noBody()));
    }
    return send(
        b.header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)));
  }

  private static JsonNode ok(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json();
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
    for (String secret : secrets) {
      assertFalse(r.body().contains(secret), "an error body holds a canary");
    }
  }

  private String session(Resp r) {
    assertEquals(200, r.status(), r.body());
    String pair =
        r.headers().allValues("Set-Cookie").stream()
            .filter(c -> c.startsWith("mr_session_"))
            .findFirst()
            .orElseThrow()
            .split(";", 2)[0];
    secrets.add(pair.substring(pair.indexOf('=') + 1));
    return pair;
  }

  private String signIn(String name, String password) throws Exception {
    return session(post("/api/sign-in", json("name", name, "password", password), null));
  }

  /** Bob gets an account, and may open the book. */
  private void addBob(String cookie) throws Exception {
    ok(post("/api/users", json("name", BOB, "password", BOB_PW, "ownPassword", PW), cookie));
    String people =
        "/api/books/"
            + ok(get("/api/books", cookie)).get("books").get(0).get("id").asText()
            + "/people";
    JsonNode others = ok(get(people, cookie)).get("others");
    assertEquals(1, others.size());
    ok(post(people, json("id", others.get(0).get("id").asText(), "ownPassword", PW), cookie));
  }

  private void unlockBook(String cookie) throws Exception {
    ok(post("/api/book/unlock", json("password", BOOK_PW), cookie));
  }

  private void lock(String cookie) throws Exception {
    ok(post("/api/book/lock", null, cookie));
  }

  private String state(String cookie) throws Exception {
    return ok(get("/api/book/state", cookie)).get("state").asText();
  }

  private boolean isOn(String cookie) throws Exception {
    return ok(get(UNLOCK_ROUTE, cookie)).get("on").asBoolean();
  }

  private Resp turnOn(String ownPassword, String bookPassword, String cookie) throws Exception {
    return post(
        UNLOCK_ROUTE, json("ownPassword", ownPassword, "bookPassword", bookPassword), cookie);
  }

  private void on(String ownPassword, String cookie) throws Exception {
    assertTrue(ok(turnOn(ownPassword, BOOK_PW, cookie)).get("on").asBoolean());
  }

  private Resp changePassword(String newPassword, String ownPassword, String cookie)
      throws Exception {
    return post(
        "/api/users/password", json("password", newPassword, "ownPassword", ownPassword), cookie);
  }

  private Resp remove(String name, String cookie) throws Exception {
    for (JsonNode u : ok(get("/api/users", cookie)).get("users")) {
      if (u.get("name").asText().equals(name)) {
        return post(
            "/api/users/remove", json("id", u.get("id").asText(), "ownPassword", PW), cookie);
      }
    }
    return fail("no such account");
  }

  // ---- the files --------------------------------------------------------------------------------

  private String holderOf(String name) throws Exception {
    for (JsonNode a :
        JSON.readTree(Files.readAllBytes(data.resolve(SignIn.ACCOUNTS_FILE))).get("accounts")) {
      if (a.get("name").asText().equals(name)) {
        String uid = a.get("holder").asText();
        assertTrue(Uid.isValid(uid), "the holder is a uid");
        secrets.add(uid);
        return uid;
      }
    }
    return fail("no such account");
  }

  private KeyFile keys() {
    return KeyFile.read(bookFile, log);
  }

  private void assertHolders(String... expected) {
    assertEquals(Set.of(expected), Set.copyOf(keys().holders()));
  }

  private void assertUnwraps(String wrapHolder, String password) {
    assertArrayEquals(dataKey, keys().unwrap(wrapHolder, bytes(password)));
  }

  private void assertDoesNotUnwrap(String wrapHolder, String password) {
    KeyFile keys = keys();
    assertThrows(BookKeyException.class, () -> keys.unwrap(wrapHolder, bytes(password)));
  }

  private static void blockWrites(Path at) throws Exception {
    Files.createDirectory(at);
    Files.createFile(at.resolve("x"));
  }

  // ---- turning on and off -----------------------------------------------------------------------

  @Test
  void turningOnAddsAWrapUnderTheAccountsHolderBesideTheOthersAndNoName() throws Exception {
    String[] c = twoUsers();
    JsonNode machine = ok(post("/api/book/machine-key", json("password", BOOK_PW), c[0]));
    machine.forEach(v -> secrets.add(v.asText()));
    assertFalse(isOn(c[0]));

    on(PW, c[0]);

    assertTrue(isOn(c[0]));
    assertFalse(isOn(c[1]), "for the caller only");
    String alice = holderOf(ALICE);
    assertHolders("password", "machine", alice);
    assertUnwraps(alice, PW);
    String text = Files.readString(KeyFile.pathFor(bookFile)).toLowerCase(Locale.ROOT);
    assertFalse(text.contains(ALICE.toLowerCase(Locale.ROOT)));
    assertFalse(text.contains(BOB.toLowerCase(Locale.ROOT)));
  }

  @Test
  void afterARestartOrALockOnlyAUserWithAWrapUnlocksTheBookBySigningIn() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    restart();

    assertError(
        post("/api/sign-in", json("name", ALICE, "password", WRONG_PW), null),
        401,
        "SIGN_IN_FAILED");
    String bob = signIn(BOB, BOB_PW);
    assertEquals("LOCKED", state(bob), "no wrap, and a wrong password, unlock nothing");
    unlockBook(bob);
    lock(bob);

    String alice = signIn(ALICE, PW);
    assertEquals("UNLOCKED", state(alice));
    lock(alice);
    assertEquals("LOCKED", state(alice));
    assertEquals("UNLOCKED", state(signIn(ALICE, PW)));
  }

  @Test
  void aBookThatCannotBeServedStaysLockedAndTheSignInStillSucceeds() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    lock(c[0]);
    // A file where the import folder should be: the import service cannot be made for the book.
    Path imports = data.resolve(ImportStarter.TEMP_DIR);
    try (Stream<Path> inside = Files.walk(imports)) {
      for (Path p : inside.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    }
    Files.writeString(imports, "");

    String alice = signIn(ALICE, PW);

    assertEquals("LOCKED", state(alice));
    assertTrue(logBuffer.toString(UTF_8).contains("book.sign_in_unlock_failed"));
    Files.delete(imports);
    assertEquals("UNLOCKED", state(signIn(ALICE, PW)));
  }

  @Test
  void aPlainBookSignsInAsBeforeAndRefusesTurningOn() throws Exception {
    Book.create(bookFile, log).close();
    restart();
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    secrets.add(code);
    session(post("/api/sign-in/first", json("code", code, "name", ALICE, "password", PW), null));
    String alice = signIn(ALICE, PW);
    assertEquals("UNLOCKED", state(alice));
    assertError(turnOn(PW, BOOK_PW, alice), 409, "BOOK_NOT_ENCRYPTED");
    assertFalse(Files.exists(KeyFile.pathFor(bookFile)));
  }

  @Test
  void turningOnRefusesAWrongPasswordALockedBookAndNoSession() throws Exception {
    String[] c = twoUsers();
    assertError(turnOn(WRONG_PW, BOOK_PW, c[0]), 401, "SIGN_IN_FAILED");
    assertError(turnOn(PW, WRONG_PW, c[0]), 401, "UNLOCK_FAILED");
    assertHolders("password");
    assertError(turnOn(PW, BOOK_PW, null), 401, "UNAUTHORIZED");
    assertError(get(UNLOCK_ROUTE, null), 401, "UNAUTHORIZED");
    assertError(post(OFF_ROUTE, json("ownPassword", PW), null), 401, "UNAUTHORIZED");
    lock(c[0]);
    assertError(turnOn(PW, BOOK_PW, c[0]), 423, "BOOK_LOCKED");
    assertHolders("password");
  }

  @Test
  void aLanClientWithoutHttpsCannotSendEitherPassword() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    forwardedFor = "127.0.0.1";
    restart();
    String alice = signIn(ALICE, PW);
    forwardedFor = "192.168.1.20";

    assertError(turnOn(PW, BOOK_PW, alice), 403, "SECRET_NEEDS_TLS");
    assertError(post(OFF_ROUTE, json("ownPassword", PW), alice), 403, "SECRET_NEEDS_TLS");
    assertHolders("password", holderOf(ALICE));
  }

  @Test
  void turningOffRemovesOnlyThatUsersWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);
    assertError(post(OFF_ROUTE, json("ownPassword", WRONG_PW), c[0]), 401, "SIGN_IN_FAILED");

    assertFalse(ok(post(OFF_ROUTE, json("ownPassword", PW), c[0])).get("on").asBoolean());

    assertHolders("password", holderOf(BOB));
    assertFalse(isOn(c[0]));
    assertTrue(isOn(c[1]));
  }

  @Test
  void turningOffFailsWhileTheKeyFileCannotBeRead() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    Path keyFile = KeyFile.pathFor(bookFile);
    byte[] whole = Files.readAllBytes(keyFile);
    Files.writeString(keyFile, "{");

    assertError(post(OFF_ROUTE, json("ownPassword", PW), c[0]), 500, "INTERNAL_ERROR");

    Files.write(keyFile, whole);
    assertTrue(isOn(c[0]), "it did not say it was off while the wrap was still there");
    assertFalse(ok(post(OFF_ROUTE, json("ownPassword", PW), c[0])).get("on").asBoolean());
    assertHolders("password");
  }

  @Test
  void turningOnDropsAnOrphanWrapAndKeepsOtherAccounts() throws Exception {
    String[] c = twoUsers();
    on(BOB_PW, c[1]);
    String orphan = Uid.next();
    secrets.add(orphan);
    KeyFile changed = keys().withPasswordWrap(orphan, bytes(WRONG_PW), dataKey);
    Files.delete(KeyFile.pathFor(bookFile));
    changed.writeFirst(bookFile, log);

    on(PW, c[0]);

    assertHolders("password", holderOf(ALICE), holderOf(BOB));
  }

  // ---- changes to accounts ----------------------------------------------------------------------

  @Test
  void removingAnAccountDeletesItsWrapOnlyAndANewOneWithItsNameDoesNotUnlock() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);
    String old = holderOf(BOB);

    ok(remove(BOB, c[0]));

    assertHolders("password", holderOf(ALICE));
    addBob(c[0]);
    assertNotEquals(old, holderOf(BOB));
    lock(c[0]);
    assertEquals("LOCKED", state(signIn(BOB, BOB_PW)));
  }

  @Test
  void removingAnAccountWhileTheBookIsLockedDeletesItsWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);
    lock(c[0]);

    ok(remove(BOB, c[0]));

    assertHolders("password", holderOf(ALICE));
    assertEquals("LOCKED", state(c[0]));
  }

  @Test
  void changingAPasswordWithTheBookOpenReplacesTheWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    String alice = holderOf(ALICE);

    session(changePassword(NEW_PW, PW, c[0]));

    assertDoesNotUnwrap(alice, PW);
    assertUnwraps(alice, NEW_PW);
    restart();
    assertEquals("UNLOCKED", state(signIn(ALICE, NEW_PW)));
  }

  @Test
  void changingAPasswordWithTheBookLockedReplacesTheWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    String alice = holderOf(ALICE);
    lock(c[0]);

    session(changePassword(NEW_PW, PW, c[0]));

    assertDoesNotUnwrap(alice, PW);
    assertUnwraps(alice, NEW_PW);
    restart();
    assertEquals("UNLOCKED", state(signIn(ALICE, NEW_PW)));
  }

  @Test
  void anAccountsFileThatCannotBeWrittenLeavesTheWrapsAsTheyWere() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);
    String alice = holderOf(ALICE);
    String bob = holderOf(BOB);
    blockWrites(data.resolve(SignIn.ACCOUNTS_FILE + UserAccounts.TEMP_SUFFIX));

    assertError(changePassword(NEW_PW, PW, c[0]), 500, "INTERNAL_ERROR");
    assertError(remove(BOB, c[0]), 500, "INTERNAL_ERROR");

    assertHolders("password", alice, bob);
    assertUnwraps(alice, PW);
    assertDoesNotUnwrap(alice, NEW_PW);
    assertUnwraps(bob, BOB_PW);
  }

  @Test
  void aKeyFileThatCannotBeWrittenLeavesTheAccountsAsTheyWere() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);
    byte[] before = Files.readAllBytes(KeyFile.pathFor(bookFile));
    blockWrites(KeyFile.tempPathFor(bookFile));

    assertError(changePassword(NEW_PW, PW, c[0]), 500, "INTERNAL_ERROR");
    assertError(remove(BOB, c[0]), 500, "INTERNAL_ERROR");

    assertArrayEquals(before, Files.readAllBytes(KeyFile.pathFor(bookFile)));
    signIn(ALICE, PW);
    signIn(BOB, BOB_PW);
    assertError(
        post("/api/sign-in", json("name", ALICE, "password", NEW_PW), null), 401, "SIGN_IN_FAILED");
  }

  @Test
  void aWrapThePasswordDoesNotOpenLeavesTheBookLockedAndGoesAtTheNextChange() throws Exception {
    String[] c = twoUsers();
    String alice = holderOf(ALICE);
    KeyFile stale = keys().withPasswordWrap(alice, bytes(WRONG_PW), dataKey);
    Files.delete(KeyFile.pathFor(bookFile));
    stale.writeFirst(bookFile, log);
    lock(c[0]);

    String again = signIn(ALICE, PW);
    assertEquals("LOCKED", state(again));
    session(changePassword(NEW_PW, PW, again));

    assertHolders("password");
  }

  // ---- changes to the book ----------------------------------------------------------------------

  @Test
  void changingTheBookPasswordWithTheCurrentOneKeepsUserWraps() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);

    ok(post("/api/book/password", json("password", BOOK_PW, "newPassword", NEW_BOOK_PW), c[0]));

    assertHolders("password", holderOf(ALICE));
    restart();
    assertEquals("UNLOCKED", state(signIn(ALICE, PW)));
  }

  @Test
  void changingTheBookPasswordWithTheRecoveryKeyDropsUserWraps() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    String recovery = new String(RecoveryKey.format(dataKey));

    ok(post("/api/book/password", json("recoveryKey", recovery, "newPassword", NEW_BOOK_PW), c[0]));

    assertHolders("password");
    restart();
    assertEquals("LOCKED", state(signIn(ALICE, PW)));
  }

  private JsonNode beginRotate(String cookie) throws Exception {
    JsonNode begun = ok(post("/api/book/rotate/key", json("password", BOOK_PW), cookie));
    secretKey(begun.get("recoveryKey").asText());
    return begun;
  }

  private Resp finishRotate(JsonNode begun, String cookie) throws Exception {
    String key = begun.get("recoveryKey").asText();
    String id = begun.required("issuanceId").asText();
    String group = key.substring(key.length() - 4);
    return post("/api/book/rotate", json("issuanceId", id, "lastGroup", group), cookie);
  }

  @Test
  void rotatingWarnsOfAndDropsEveryUserWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);

    JsonNode begun = beginRotate(c[0]);
    assertTrue(begun.get("signInUnlockDropped").asBoolean());
    ok(finishRotate(begun, c[0]));

    assertHolders("password");
    restart();
    assertEquals("LOCKED", state(signIn(ALICE, PW)));
  }

  @Test
  void aRotationWhoseKeyFileIsPendingReportsNoUserWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    Path keyFile = KeyFile.pathFor(bookFile);
    Path pending = Rekey.newKeyFilePathFor(bookFile);
    byte[] old = Files.readAllBytes(keyFile);
    JsonNode begun = beginRotate(c[0]);
    // Nothing can be renamed over a folder that holds something, on any system.
    Files.delete(keyFile);
    blockWrites(keyFile);
    assertError(finishRotate(begun, c[0]), 500, "BOOK_REKEY_KEY_FILE_PENDING");
    assertFalse(isOn(c[0]), "while the new key file cannot take its place");
    assertTrue(Files.exists(pending));

    Files.delete(keyFile.resolve("x"));
    Files.delete(keyFile);
    Files.write(keyFile, old);
    assertFalse(isOn(c[0]), "the old key file's wrap no longer opens the book");

    assertFalse(Files.exists(pending));
    assertHolders("password");
  }

  @Test
  void rotatingABookWithNoUserWrapDoesNotWarn() throws Exception {
    String[] c = twoUsers();
    assertFalse(beginRotate(c[0]).get("signInUnlockDropped").asBoolean());
  }

  @Test
  void turningOnBetweenTheStepsOfARotationCancelsIt() throws Exception {
    String[] c = twoUsers();
    JsonNode begun = beginRotate(c[0]);
    on(PW, c[0]);

    assertError(finishRotate(begun, c[0]), 409, "SETUP_NOT_STARTED");

    assertHolders("password", holderOf(ALICE));
  }

  @Test
  void aBackupHoldsNoUsersWrap() throws Exception {
    String[] c = twoUsers();
    on(PW, c[0]);
    on(BOB_PW, c[1]);
    HttpResponse<byte[]> backup =
        http.send(
            request("/api/book/backup", c[0])
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        json("backupPassword", BACKUP_PW, "password", BOOK_PW)))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, backup.statusCode());
    bookFile = data.resolve("restored.sqlite");
    restart();
    String alice = signIn(ALICE, PW);

    ByteArrayOutputStream body = new ByteArrayOutputStream();
    for (String[] f : new String[][] {{"backupPassword", BACKUP_PW}, {"password", BOOK_PW}}) {
      body.write(
          bytes(
              "--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\""
                  + f[0]
                  + "\"\r\n\r\n"
                  + f[1]
                  + "\r\n"));
    }
    body.write(
        bytes(
            "--"
                + BOUNDARY
                + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"b.age\""
                + "\r\nContent-Type: application/octet-stream\r\n\r\n"));
    body.write(backup.body());
    body.write(bytes("\r\n--" + BOUNDARY + "--\r\n"));
    ok(
        send(
            request("/api/book/restore", alice)
                .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
                .header("X-MoneyRedux-Request", "test")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))));

    assertEquals(List.of("password"), keys().holders());
  }

  // ---- the accounts file ------------------------------------------------------------------------

  private ObjectNode accountsFile() throws Exception {
    return (ObjectNode) JSON.readTree(Files.readAllBytes(data.resolve(SignIn.ACCOUNTS_FILE)));
  }

  private void writeAccounts(ObjectNode root) throws Exception {
    Files.write(data.resolve(SignIn.ACCOUNTS_FILE), JSON.writeValueAsBytes(root));
  }

  @Test
  void anAccountsFileWithoutHoldersStillOpensAndTurningOnSurvivesARestart() throws Exception {
    twoUsers();
    ObjectNode root = accountsFile();
    root.get("accounts").forEach(a -> ((ObjectNode) a).remove("holder"));
    stopServer();
    // From a version that had no list of books either.
    Files.delete(data.resolve(BookList.FILE));
    Files.delete(data.resolve(BookList.FOLDER));
    writeAccounts(root);
    restart();
    String alice = signIn(ALICE, PW);
    unlockBook(alice);

    on(PW, alice);

    assertHolders("password", holderOf(ALICE));
    restart();
    String again = signIn(ALICE, PW);
    assertEquals("UNLOCKED", state(again));
    assertTrue(isOn(again));
  }

  @Test
  void aDuplicateOrMalformedHolderStopsTheSignInFromOpening() throws Exception {
    twoUsers();
    stopServer();
    ObjectNode root = accountsFile();
    ((ObjectNode) root.get("accounts").get(1)).put("holder", holderOf(ALICE));
    writeAccounts(root);
    assertThrows(UserAccounts.FileException.class, this::openSignIn);

    ((ObjectNode) root.get("accounts").get(1)).put("holder", BAD_HOLDER);
    writeAccounts(root);
    assertThrows(UserAccounts.FileException.class, this::openSignIn);
  }
}
