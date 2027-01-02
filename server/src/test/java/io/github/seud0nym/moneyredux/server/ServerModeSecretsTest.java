package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Server mode and secrets (issue #273): which clients may send a password or key, the machine key
 * routes, and the key file errors that only loopback is told. Synthetic data, canary strings.
 */
class ServerModeSecretsTest {

  private static final String PASSWORD = "CANARY_PASSWORD_4d2e";
  private static final String WRONG_PASSWORD = "CANARY_WRONG_PASSWORD_91bc";
  private static final String CANARY_KEY_DIR = "CANARY_MACHINE_KEY_DIR_5b7e";
  private static final String LAN = "192.168.1.20";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;
  private static final Pattern GROUPED_KEY =
      Pattern.compile("([0-9A-HJKMNP-TV-Z]{4}-){13}[0-9A-HJKMNP-TV-Z]{4}");

  /** One route that carries a secret. */
  private record Route(String method, String path, String body) {}

  private static final String STEP_2_BODY = "{\"issuanceId\":\"CANARY\",\"lastGroup\":\"CANARY\"}";
  private static final String PW_BODY = "{\"password\":\"" + PASSWORD + "\"}";

  /**
   * Every route of the acceptance criteria that carries a secret, with a body a canary rides in.
   */
  private static final List<Route> SECRET_ROUTES =
      List.of(
          new Route("POST", "/api/book/unlock", PW_BODY),
          new Route("POST", "/api/book/setup/key", PW_BODY),
          new Route("POST", "/api/book/setup/encrypted", STEP_2_BODY),
          new Route("POST", "/api/book/setup/plain", "{\"confirmNotEncrypted\":true}"),
          new Route("POST", "/api/book/encrypt/key", PW_BODY),
          new Route("POST", "/api/book/encrypt", STEP_2_BODY),
          new Route(
              "POST",
              "/api/book/decrypt",
              "{\"password\":\"" + PASSWORD + "\",\"confirmNotEncrypted\":true}"),
          new Route(
              "POST",
              "/api/book/password",
              "{\"password\":\"" + PASSWORD + "\",\"newPassword\":\"CANARY_NEW_PW_77aa\"}"),
          new Route("POST", "/api/book/rotate/key", PW_BODY),
          new Route("POST", "/api/book/rotate", STEP_2_BODY),
          new Route("POST", "/api/book/recovery-key", PW_BODY),
          new Route("POST", "/api/book/recovery-key/claim", "{\"claimToken\":\"CANARY\"}"),
          new Route("POST", "/api/book/recovery-key/confirm", "{\"lastGroup\":\"CANARY\"}"),
          new Route("POST", "/api/book/machine-key", PW_BODY),
          new Route("POST", "/api/book/machine-key/revoke", PW_BODY),
          new Route("POST", "/api/book/backup", "{\"backupPassword\":\"" + PASSWORD + "\"}"),
          new Route("POST", "/api/book/export", "{\"exportPassword\":\"" + PASSWORD + "\"}"),
          // Refused before its body is read, so the kind of body does not matter.
          new Route("POST", "/api/book/restore", "{\"backupPassword\":\"" + PASSWORD + "\"}"),
          new Route("POST", "/api/book/lock", null));

  @TempDir Path tmp;
  @TempDir Path keys;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private BookHolder holder;
  private WindowTracker tracker;
  private Javalin app;
  private Path bookFile;
  private NetworkAccess access;
  private boolean allowPlainSecrets;
  private Path bookKeyFile;
  private String forwardedFor;
  private List<String> forwardedProto = List.of();

  private record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return new ObjectMapper().readTree(body);
    }

    String code() throws Exception {
      return json().get("code").asText();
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

  private static NetworkAccess lanBehindLoopbackProxy() throws Exception {
    return NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
  }

  private void start(Path file) {
    bookFile = file;
    restart();
  }

  private void restart() {
    stopServer();
    Duration grace = Duration.ofSeconds(15);
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            tmp,
            true,
            tmp.resolve("logs"),
            bookFile,
            grace,
            access == null ? NetworkAccess.DEFAULT : access,
            true,
            false,
            allowPlainSecrets,
            bookKeyFile);
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> FROZEN_NANOS));
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(c, log, tracker, null, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  private Path encryptedBook(String name) {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve(name);
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(file, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(file, log);
    return file;
  }

  private Resp send(Route r) throws Exception {
    return send(r.method(), r.path(), r.body());
  }

  private Resp send(String method, String path, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    if (forwardedFor != null) {
      b.header("X-Forwarded-For", forwardedFor);
    }
    for (String proto : forwardedProto) {
      b.header("X-Forwarded-Proto", proto);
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
    return send("GET", path, null);
  }

  private Resp post(String path, String body) throws Exception {
    return send("POST", path, body);
  }

  private void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.code());
  }

  private static String pw(String password) {
    return "{\"password\":\"" + password + "\"}";
  }

  private void asLanClient(String... proto) {
    forwardedFor = LAN;
    forwardedProto = List.of(proto);
  }

  private void asLoopback() {
    forwardedFor = "127.0.0.1";
    forwardedProto = List.of();
  }

  // ---- the secrets rule ----

  @Test
  void aLanClientWithoutHttpsIsRefusedOnEverySecretRouteWith403SecretNeedsTls() throws Exception {
    access = lanBehindLoopbackProxy();
    start(tmp.resolve("lan-plain.sqlite"));
    asLanClient();
    for (Route r : SECRET_ROUTES) {
      Resp resp = send(r);
      assertError(resp, 403, "SECRET_NEEDS_TLS");
      assertFalse(resp.body().contains(PASSWORD), "nothing of the body is echoed");
    }
    assertFalse(Files.exists(bookFile), "no refused request made a book");
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void aTrustedProxyThatReportsPlainHttpOrAnUnreadableProtoDoesNotOpenTheSecretRoutes()
      throws Exception {
    access = lanBehindLoopbackProxy();
    start(tmp.resolve("lan-proto.sqlite"));
    for (List<String> proto :
        List.of(
            List.of("http"),
            List.of("ftp"),
            List.of("https,https"),
            List.of("https", "https"),
            List.of(""))) {
      forwardedFor = LAN;
      forwardedProto = proto;
      for (Route r : SECRET_ROUTES) {
        assertError(send(r), 403, "SECRET_NEEDS_TLS");
      }
    }
  }

  @Test
  void aLanClientBehindATrustedProxyReportingHttpsPassesTheSecretsGateOnEverySecretRoute()
      throws Exception {
    access = lanBehindLoopbackProxy();
    start(tmp.resolve("lan-https.sqlite"));
    for (String proto : List.of("https", "HTTPS", " https ")) {
      asLanClient(proto);
      for (Route r : SECRET_ROUTES) {
        // An empty body is invalid on the routes that take one, so nothing is made or changed.
        Resp resp = r.body() == null ? send(r) : post(r.path(), "{}");
        assertNotEquals(
            "SECRET_NEEDS_TLS", resp.json().path("code").asText(), r.path() + " via " + proto);
        assertNotEquals(403, resp.status(), r.path() + " via " + proto);
      }
    }
  }

  @Test
  void aLanClientThroughHttpsCanUnlockAnEncryptedBookAndIsToldSecretsAreAllowed() throws Exception {
    access = lanBehindLoopbackProxy();
    start(encryptedBook("lan-https-unlock.sqlite"));
    asLanClient("https");
    Resp state = get("/api/book/state");
    assertTrue(state.json().get("secretsAllowed").asBoolean(), state.body());
    Resp unlocked = post("/api/book/unlock", pw(PASSWORD));
    assertEquals(200, unlocked.status(), unlocked.body());
    assertEquals("UNLOCKED", unlocked.json().get("state").asText());
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void aLanClientWithoutHttpsCannotUnlockAnEncryptedBookAndIsToldSecretsAreNotAllowed()
      throws Exception {
    access = lanBehindLoopbackProxy();
    start(encryptedBook("lan-plain-unlock.sqlite"));
    asLanClient();
    assertFalse(get("/api/book/state").json().get("secretsAllowed").asBoolean());
    assertError(post("/api/book/unlock", pw(PASSWORD)), 403, "SECRET_NEEDS_TLS");
    assertEquals("LOCKED", get("/api/book/state").json().get("state").asText());
  }

  @Test
  void aLoopbackClientBehindTheProxyMaySendSecretsWithoutHttps() throws Exception {
    access = lanBehindLoopbackProxy();
    start(encryptedBook("loopback-proxy.sqlite"));
    asLoopback();
    Resp unlocked = post("/api/book/unlock", pw(PASSWORD));
    assertEquals(200, unlocked.status(), unlocked.body());
  }

  @Test
  void anOperatorWhoAllowsPlainSecretsLetsALanClientSendThemWithoutHttps() throws Exception {
    access = lanBehindLoopbackProxy();
    allowPlainSecrets = true;
    start(encryptedBook("lan-allowed.sqlite"));
    asLanClient();
    assertTrue(get("/api/book/state").json().get("secretsAllowed").asBoolean());
    Resp unlocked = post("/api/book/unlock", pw(PASSWORD));
    assertEquals(200, unlocked.status(), unlocked.body());
    assertEquals(200, post("/api/book/lock", null).status());
  }

  @Test
  void withoutAllowPlainSecretsALanClientMayNotLockAnUnlockedBook() throws Exception {
    access = lanBehindLoopbackProxy();
    start(encryptedBook("lan-lock.sqlite"));
    asLoopback();
    assertEquals(200, post("/api/book/unlock", pw(PASSWORD)).status());
    asLanClient();
    assertError(post("/api/book/lock", null), 403, "SECRET_NEEDS_TLS");
    assertEquals("UNLOCKED", get("/api/book/state").json().get("state").asText());
  }

  // ---- X-Forwarded-Proto from a peer that is not a trusted proxy ----

  /** A server with only {@link ServerGuard}, answering the request's HTTPS attribute. */
  private String httpsAttribute(String trustedProxies, String... headers) throws Exception {
    NetworkAccess na = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", trustedProxies, null);
    Javalin probe =
        Javalin.create(
            cfg -> {
              new ServerGuard(na).install(cfg);
              cfg.routes.get(
                  "/probe",
                  ctx -> {
                    Object https = ctx.attribute(ServerGuard.HTTPS_ATTR);
                    ctx.result(String.valueOf(https));
                  });
            });
    probe.start("127.0.0.1", 0);
    try {
      RawRequest.Response r = RawRequest.get(probe.port(), "/probe", "127.0.0.1", headers);
      assertEquals(200, r.status(), r.body());
      return r.body().strip();
    } finally {
      probe.stop();
    }
  }

  @Test
  void xForwardedProtoIsIgnoredFromAPeerThatIsNotATrustedProxy() throws Exception {
    // The peer is 127.0.0.1; only 10.9.9.9 is trusted, so its header means nothing.
    assertEquals("false", httpsAttribute("10.9.9.9", "X-Forwarded-Proto", "https"));
    assertEquals("false", httpsAttribute(null, "X-Forwarded-Proto", "https"));
  }

  @Test
  void xForwardedProtoHttpsFromATrustedProxyMarksTheRequestHttps() throws Exception {
    String via = "X-Forwarded-For";
    assertEquals("true", httpsAttribute("127.0.0.1", via, LAN, "X-Forwarded-Proto", "https"));
    assertEquals("true", httpsAttribute("127.0.0.1", via, LAN, "X-Forwarded-Proto", "HTTPS"));
  }

  @Test
  void aTrustedProxyThatSendsNoProtoOrAnotherOneDoesNotMarkTheRequestHttps() throws Exception {
    String via = "X-Forwarded-For";
    assertEquals("false", httpsAttribute("127.0.0.1", via, LAN));
    assertEquals("false", httpsAttribute("127.0.0.1", via, LAN, "X-Forwarded-Proto", "http"));
    assertEquals(
        "false", httpsAttribute("127.0.0.1", via, LAN, "X-Forwarded-Proto", "https, https"));
    assertEquals(
        "false",
        httpsAttribute(
            "127.0.0.1", via, LAN, "X-Forwarded-Proto", "https", "X-Forwarded-Proto", "https"));
  }

  // ---- the machine key routes ----

  private Path encryptedBookUnlocked(String name) throws Exception {
    Path file = encryptedBook(name);
    start(file);
    Resp unlocked = post("/api/book/unlock", pw(PASSWORD));
    assertEquals(200, unlocked.status(), unlocked.body());
    return file;
  }

  private String makeMachineKey() throws Exception {
    Resp r = post("/api/book/machine-key", pw(PASSWORD));
    assertEquals(200, r.status(), r.body());
    return r.json().get("machineKey").asText();
  }

  /** Writes the key file as an operator would, in a folder outside the data folder. */
  private Path writeKeyFile(String content) throws Exception {
    Path dir = Files.createDirectories(keys.resolve(CANARY_KEY_DIR));
    Path file = dir.resolve("book.key");
    Files.writeString(file, content);
    setPermissions(file, "rw-------");
    return file;
  }

  private static void setPermissions(Path file, String permissions) throws Exception {
    if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
    }
  }

  @Test
  void makingAMachineKeyReturnsItOnceInGroupsWithNoStoreAndAddsItsOwnWrap() throws Exception {
    Path file = encryptedBookUnlocked("make.sqlite");
    assertFalse(get("/api/book/machine-key").json().get("present").asBoolean());

    Resp r = post("/api/book/machine-key", pw(PASSWORD));
    assertEquals(200, r.status(), r.body());
    assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(null));
    String key = r.json().get("machineKey").asText();
    assertTrue(GROUPED_KEY.matcher(key).matches(), "14 groups of four");
    assertTrue(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));

    Resp state = get("/api/book/machine-key");
    assertTrue(state.json().get("present").asBoolean(), state.body());
    assertEquals("no-store", state.headers().firstValue("Cache-Control").orElse(null));

    assertFalse(logged().contains(key), "the machine key is never logged");
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void aMachineKeyMadeHereUnlocksTheBookAtTheNextStart() throws Exception {
    encryptedBookUnlocked("unlock-at-start.sqlite");
    String key = makeMachineKey();
    bookKeyFile = writeKeyFile(key + "\n");
    restart();
    assertEquals("UNLOCKED", get("/api/book/state").json().get("state").asText());
    assertFalse(logged().contains(key));
    assertFalse(logged().contains(CANARY_KEY_DIR), "the key file's path is never logged");
  }

  @Test
  void aSecondMachineKeyReplacesTheFirstAndTheOldOneNoLongerUnlocks() throws Exception {
    encryptedBookUnlocked("replace.sqlite");
    String first = makeMachineKey();
    String second = makeMachineKey();
    assertNotEquals(first, second);

    bookKeyFile = writeKeyFile(first);
    restart();
    assertEquals("LOCKED", get("/api/book/state").json().get("state").asText());
    assertTrue(logged().contains("book.unlock_failed"));

    bookKeyFile = writeKeyFile(second);
    restart();
    assertEquals("UNLOCKED", get("/api/book/state").json().get("state").asText());
    assertFalse(logged().contains(first));
    assertFalse(logged().contains(second));
  }

  @Test
  void revokingTheMachineKeyRemovesItsWrapAndTheServerStartsLocked() throws Exception {
    Path file = encryptedBookUnlocked("revoke.sqlite");
    String key = makeMachineKey();
    Resp revoked = post("/api/book/machine-key/revoke", pw(PASSWORD));
    assertEquals(200, revoked.status(), revoked.body());
    assertEquals("{\"present\":false}", revoked.body().replace(" ", ""));
    assertFalse(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));
    assertFalse(get("/api/book/machine-key").json().get("present").asBoolean());

    bookKeyFile = writeKeyFile(key);
    restart();
    assertEquals("LOCKED", get("/api/book/state").json().get("state").asText());
    // The password still unlocks in the browser.
    assertEquals(200, post("/api/book/unlock", pw(PASSWORD)).status());
  }

  // ---- the machine key when the recovery key is replaced or the password changed (issue #311)
  // ----

  private String bookState() throws Exception {
    return get("/api/book/state").json().get("state").asText();
  }

  private boolean machineKeyPresent() throws Exception {
    return get("/api/book/machine-key").json().get("present").asBoolean();
  }

  /** Replaces the recovery key; returns whether step 1 said the machine key would stop working. */
  private boolean replaceRecoveryKey() throws Exception {
    boolean before = machineKeyPresent();
    Resp begun = post("/api/book/rotate/key", pw(PASSWORD));
    assertEquals(200, begun.status(), begun.body());
    assertEquals("no-store", begun.headers().firstValue("Cache-Control").orElse(null));
    // Said before anything changes: until step 2 the machine key is still there.
    assertEquals(before, machineKeyPresent());
    String recovery = begun.json().get("recoveryKey").asText();
    String group = recovery.substring(recovery.length() - 4);
    String issuanceId = begun.json().required("issuanceId").asText();
    Resp done =
        post(
            "/api/book/rotate",
            "{\"issuanceId\":\"" + issuanceId + "\",\"lastGroup\":\"" + group + "\"}");
    assertEquals(200, done.status(), done.body());
    assertFalse(logged().contains(recovery));
    JsonNode dropped = begun.json().get("machineKeyDropped");
    assertTrue(dropped.isBoolean(), "machineKeyDropped is always answered");
    return dropped.asBoolean();
  }

  /** The password still opens the book, and nothing secret was logged. */
  private void assertPasswordOpensAndNothingLogged(String password, String... machineKeys)
      throws Exception {
    if (!"LOCKED".equals(bookState())) {
      assertEquals(200, post("/api/book/lock", null).status());
    }
    assertEquals(200, post("/api/book/unlock", pw(password)).status());
    for (String key : machineKeys) {
      assertFalse(logged().contains(key), "the machine key is never logged");
    }
    assertFalse(logged().contains(password));
    assertFalse(logged().contains(CANARY_KEY_DIR), "the key file's path is never logged");
  }

  @Test
  void replacingTheRecoveryKeyKeepsTheMachineKeyTheServersFileHolds() throws Exception {
    encryptedBookUnlocked("rotate-kept.sqlite");
    String key = makeMachineKey();
    bookKeyFile = writeKeyFile(key + "\n");
    restart();
    assertEquals("UNLOCKED", bookState());

    assertFalse(replaceRecoveryKey(), "the machine key is kept");
    assertTrue(machineKeyPresent());

    restart();
    assertEquals("UNLOCKED", bookState(), "the same file still unlocks the book at start");
    // And once more, from the wrap the first rotation made.
    assertFalse(replaceRecoveryKey());
    restart();
    assertEquals("UNLOCKED", bookState());
    assertPasswordOpensAndNothingLogged(PASSWORD, key);
  }

  @Test
  void replacingTheRecoveryKeySaysTheMachineKeyStopsWhenTheServerHasNoKeyFile() throws Exception {
    Path file = encryptedBookUnlocked("rotate-no-file.sqlite");
    String key = makeMachineKey();

    assertTrue(replaceRecoveryKey(), "the machine key cannot be kept, and the answer says so");
    assertFalse(machineKeyPresent());
    assertEquals(List.of(KeyFile.PASSWORD), KeyFile.read(file, log).holders());

    bookKeyFile = writeKeyFile(key);
    restart();
    assertEquals("LOCKED", bookState());
    assertPasswordOpensAndNothingLogged(PASSWORD, key);
  }

  @Test
  void replacingTheRecoveryKeyDoesNotLetAnotherMachineKeyInTheFileOpenTheBook() throws Exception {
    Path file = encryptedBookUnlocked("rotate-other-key.sqlite");
    String replaced = makeMachineKey();
    String current = makeMachineKey();
    bookKeyFile = writeKeyFile(replaced);
    restart();
    assertEquals("LOCKED", bookState());
    assertEquals(200, post("/api/book/unlock", pw(PASSWORD)).status());

    assertTrue(replaceRecoveryKey());
    assertEquals(List.of(KeyFile.PASSWORD), KeyFile.read(file, log).holders());
    restart();
    assertEquals("LOCKED", bookState());
    assertPasswordOpensAndNothingLogged(PASSWORD, replaced, current);
  }

  @Test
  void replacingTheRecoveryKeySaysTheMachineKeyStopsWhenTheFileCannotBeRead() throws Exception {
    encryptedBookUnlocked("rotate-unreadable.sqlite");
    String key = makeMachineKey();
    bookKeyFile = writeKeyFile(key);
    restart();
    assertEquals("UNLOCKED", bookState());

    // Damaged while the server runs.
    Files.writeString(bookKeyFile, "CANARY_GARBAGE_MACHINE_KEY");
    assertTrue(replaceRecoveryKey());
    assertFalse(machineKeyPresent());
    assertFalse(logged().contains("CANARY_GARBAGE_MACHINE_KEY"));

    // The same when it is gone.
    String second = makeMachineKey();
    Files.delete(bookKeyFile);
    assertTrue(replaceRecoveryKey());
    assertPasswordOpensAndNothingLogged(PASSWORD, key, second);
  }

  @Test
  void replacingTheRecoveryKeyRefusesAMachineKeyFileThatOthersCanNowWriteTo() throws Exception {
    assumeTrue(tmp.getFileSystem().supportedFileAttributeViews().contains("posix"));
    encryptedBookUnlocked("rotate-shared-file.sqlite");
    String key = makeMachineKey();
    bookKeyFile = writeKeyFile(key);
    restart();
    assertEquals("UNLOCKED", bookState());

    // The checks made at start are made again: the file still holds the key, but is not private.
    setPermissions(bookKeyFile, "rw-rw-rw-");
    assertTrue(replaceRecoveryKey());
    assertFalse(machineKeyPresent());
    assertTrue(logged().contains("BOOK_KEY_FILE_NOT_PRIVATE"), logged());
    assertPasswordOpensAndNothingLogged(PASSWORD, key);
  }

  @Test
  void replacingTheRecoveryKeyWithoutAMachineKeyMakesNoneAndSaysNothingStops() throws Exception {
    Path file = encryptedBookUnlocked("rotate-none.sqlite");
    String key = makeMachineKey();
    assertEquals(200, post("/api/book/machine-key/revoke", pw(PASSWORD)).status());
    // The file holds a revoked key: replacing the recovery key must not bring it back.
    bookKeyFile = writeKeyFile(key);
    restart();
    assertEquals(200, post("/api/book/unlock", pw(PASSWORD)).status());

    assertFalse(replaceRecoveryKey(), "there was no machine key to stop working");
    assertEquals(List.of(KeyFile.PASSWORD), KeyFile.read(file, log).holders());
    restart();
    assertEquals("LOCKED", bookState());
    assertPasswordOpensAndNothingLogged(PASSWORD, key);
  }

  @Test
  void changingThePasswordKeepsTheMachineKey() throws Exception {
    encryptedBookUnlocked("password-keeps.sqlite");
    String key = makeMachineKey();
    String next = "CANARY_NEXT_PASSWORD_73bd";
    Resp changed =
        post(
            "/api/book/password",
            "{\"password\":\"" + PASSWORD + "\",\"newPassword\":\"" + next + "\"}");
    assertEquals(200, changed.status(), changed.body());
    assertTrue(machineKeyPresent());

    bookKeyFile = writeKeyFile(key);
    restart();
    assertEquals("UNLOCKED", bookState(), "the machine key still unlocks the book at start");
    assertPasswordOpensAndNothingLogged(next, key);
  }

  @Test
  void revokingWhenThereIsNoMachineKeyChangesNothing() throws Exception {
    Path file = encryptedBookUnlocked("revoke-none.sqlite");
    Resp revoked = post("/api/book/machine-key/revoke", pw(PASSWORD));
    assertEquals(200, revoked.status(), revoked.body());
    assertFalse(revoked.json().get("present").asBoolean());
    assertFalse(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));
  }

  @Test
  void makingOrRevokingAMachineKeyWithTheWrongPasswordIs401UnlockFailedAndChangesNothing()
      throws Exception {
    Path file = encryptedBookUnlocked("wrong-pw.sqlite");
    assertError(post("/api/book/machine-key", pw(WRONG_PASSWORD)), 401, "UNLOCK_FAILED");
    assertFalse(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));
    makeMachineKey();
    assertError(post("/api/book/machine-key/revoke", pw(WRONG_PASSWORD)), 401, "UNLOCK_FAILED");
    assertTrue(KeyFile.read(file, log).holders().contains(KeyFile.MACHINE));
    assertFalse(logged().contains(WRONG_PASSWORD));
  }

  @Test
  void machineKeyRoutesOnAPlainBookAre409BookNotEncrypted() throws Exception {
    Path file = tmp.resolve("plain.sqlite");
    Book.create(file, log).close();
    start(file);
    assertError(post("/api/book/machine-key", pw(PASSWORD)), 409, "BOOK_NOT_ENCRYPTED");
    assertError(post("/api/book/machine-key/revoke", pw(PASSWORD)), 409, "BOOK_NOT_ENCRYPTED");
  }

  @Test
  void machineKeyRoutesOnALockedBookAre423BookLocked() throws Exception {
    start(encryptedBook("locked.sqlite"));
    assertError(post("/api/book/machine-key", pw(PASSWORD)), 423, "BOOK_LOCKED");
    assertError(post("/api/book/machine-key/revoke", pw(PASSWORD)), 423, "BOOK_LOCKED");
    assertError(get("/api/book/machine-key"), 423, "BOOK_LOCKED");
  }

  @Test
  void machineKeyRoutesWithABadBodyAre400InvalidRequestWithNoCanaryEchoedOrLogged()
      throws Exception {
    encryptedBookUnlocked("bad-body.sqlite");
    String canary = "CANARY_BAD_BODY_c3d1";
    List<String> bodies =
        List.of(
            "[]",
            "\"" + canary + "\"",
            "42",
            "null",
            "{}",
            "{\"password\":\"\"}",
            "{\"password\":123}",
            "{\"password\":null}",
            "{\"password\":[\"" + canary + "\"]}",
            "{\"password\":\"" + canary + "\",\"extra\":1}",
            "{\"passwrd\":\"" + canary + "\"}",
            "{\"password\":\"" + canary + "\"",
            "CANARY_NOT_JSON " + canary);
    for (String path : List.of("/api/book/machine-key", "/api/book/machine-key/revoke")) {
      for (String body : bodies) {
        Resp r = post(path, body);
        assertEquals(400, r.status(), path + " " + body);
        assertEquals("INVALID_REQUEST", r.code());
        assertTrue(r.json().get("params").isEmpty(), "params exactly {}");
        assertFalse(r.body().contains(canary), "nothing of the body is echoed");
      }
    }
    assertFalse(logged().contains(canary), "nothing of the body is logged");
  }

  // ---- key file errors reach only loopback ----

  @Test
  void aMissingKeyFileIsReportedToLoopbackButMaskedAsUnlockFailedForAnyOtherClient()
      throws Exception {
    access = lanBehindLoopbackProxy();
    Path file = encryptedBook("masked-missing.sqlite");
    Files.delete(KeyFile.pathFor(file));
    start(file);

    asLoopback();
    assertError(post("/api/book/unlock", pw(PASSWORD)), 409, "BOOK_KEY_FILE_MISSING");

    asLanClient("https");
    assertError(post("/api/book/unlock", pw(PASSWORD)), 401, "UNLOCK_FAILED");
    assertFalse(logged().contains(PASSWORD));
  }

  @Test
  void anInvalidKeyFileIsReportedToLoopbackButMaskedAsUnlockFailedForAnyOtherClient()
      throws Exception {
    access = lanBehindLoopbackProxy();
    Path file = encryptedBook("masked-invalid.sqlite");
    Files.writeString(KeyFile.pathFor(file), "CANARY_NOT_A_KEY_FILE");
    start(file);

    asLoopback();
    assertError(post("/api/book/unlock", pw(PASSWORD)), 409, "BOOK_KEY_FILE_INVALID");

    asLanClient("https");
    Resp lan = post("/api/book/unlock", pw(PASSWORD));
    assertError(lan, 401, "UNLOCK_FAILED");
    assertFalse(lan.body().contains("KEY_FILE"));

    // Even a client that may send secrets only because the operator allowed it.
    allowPlainSecrets = true;
    restart();
    asLanClient();
    assertError(post("/api/book/unlock", pw(PASSWORD)), 401, "UNLOCK_FAILED");
    assertFalse(logged().contains("CANARY_NOT_A_KEY_FILE"));
  }
}
