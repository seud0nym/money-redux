package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server under test with its fake provider, and after each test the check that no canary was
 * logged or sent back. Synthetic data, canary strings.
 */
abstract class OidcTestBase {

  static final String SUB = "canary.oidc.sub@example.invalid";
  static final String SUB_2 = "canary.oidc.second@example.invalid";
  static final String NAME = "CanaryOidcName_81aa";
  static final String ALICE = "CanaryAlice_7f3a";
  static final String PW = "CANARY_PW_ALICE_51be";
  static final String BOOK_PW = "CANARY_BOOK_PW_90ee";
  static final String LAN = "192.168.1.20";
  static final String START = "/api/sign-in/oidc";
  static final String CALLBACK = "/api/sign-in/oidc/callback";
  static final long MINUTE = Duration.ofMinutes(1).toMillis();
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path tmp;

  final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  final HttpClient http = HttpClient.newHttpClient();

  /** Whatever does not go through the log: a library's own, or an uncaught exception's trace. */
  private final ByteArrayOutputStream console = new ByteArrayOutputStream();

  private PrintStream stdout;
  private PrintStream stderr;

  /** Must be in no log line. */
  final List<String> unlogged = new ArrayList<>(List.of(NAME, ALICE, PW));

  /** Must also be in no response body or Location. */
  final List<String> unsent = new ArrayList<>(List.of(PW));

  /** Every response's body and Location. */
  final List<String> received = new ArrayList<>();

  final List<WebSocket> sockets = new ArrayList<>();

  volatile long millis = Instant.parse("2001-12-31T23:55:00Z").toEpochMilli();
  final InstantSource clock = () -> Instant.ofEpochMilli(millis);

  FakeOidcProvider provider;
  Path data;
  Path bookFile;
  Path secretFile;
  BookHolder holder;
  WindowTracker tracker;
  io.javalin.Javalin app;
  boolean oidcOn = true;
  Set<String> allowedUsers;
  NetworkAccess access = NetworkAccess.DEFAULT;

  /** Sent with every request. */
  final Map<String, String> headers = new LinkedHashMap<>();

  record Resp(int status, String body, java.net.http.HttpHeaders headers) {
    JsonNode json() throws Exception {
      return JSON.readTree(body);
    }

    List<String> cookies(String prefix) {
      return headers.allValues("Set-Cookie").stream().filter(c -> c.startsWith(prefix)).toList();
    }

    String location() {
      return headers.firstValue("Location").orElse(null);
    }
  }

  /** A sign-in the app has started: where it sends the browser, and the browser's cookie. */
  record Flow(String url, String cookie) {}

  static final class Socket {
    final CompletableFuture<Integer> closed = new CompletableFuture<>();
    final CompletableFuture<String> firstMessage = new CompletableFuture<>();
  }

  @BeforeEach
  void setUp() throws Exception {
    stdout = System.out;
    stderr = System.err;
    PrintStream captured = new PrintStream(console, true, StandardCharsets.UTF_8);
    System.setOut(captured);
    System.setErr(captured);
    Log.silenceLibraryLogging(); // as Main does
    data = Files.createDirectories(tmp.resolve("data"));
    bookFile = data.resolve("book.sqlite");
    secretFile = tmp.resolve("canary-secret-file");
    Files.writeString(secretFile, FakeOidcProvider.CLIENT_SECRET + "\n");
    if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
      Files.setPosixFilePermissions(secretFile, PosixFilePermissions.fromString("rw-------"));
    }
    provider = new FakeOidcProvider(clock);
    unlogged.addAll(List.of(provider.issuer(), FakeOidcProvider.CLIENT_ID));
    unsent.add(secretFile.toString());
  }

  @AfterEach
  void stopAndCheckForLeaks() {
    sockets.forEach(WebSocket::abort);
    stopServer();
    provider.close();
    System.setOut(stdout);
    System.setErr(stderr);
    String logged = (logged() + console.toString(StandardCharsets.UTF_8)).toLowerCase(Locale.ROOT);
    for (List<String> secrets : List.of(unlogged, unsent, provider.secrets)) {
      for (String secret : secrets) {
        assertFalse(logged.contains(secret.toLowerCase(Locale.ROOT)), "a canary was logged");
      }
    }
    // Only the answer that begins a flow names the provider, to send the browser there.
    List<String> settings = List.of(provider.issuer(), FakeOidcProvider.CLIENT_ID);
    for (List<String> secrets : List.of(unsent, provider.secrets, settings)) {
      for (String secret : secrets) {
        for (String text : received) {
          assertFalse(text.contains(secret), "a response holds a canary");
        }
      }
    }
  }

  // ---- set-up -----------------------------------------------------------------------------------

  void stopServer() {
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

  void startServer() throws Exception {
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
    Oidc oidc =
        oidcOn
            ? Oidc.open(
                new OidcSettings(
                    provider.issuer(), FakeOidcProvider.CLIENT_ID, secretFile, allowedUsers),
                clock)
            : null;
    SignIn signIn =
        SignIn.open(
            data, log, new UnlockThrottle(() -> 0L), clock, new PasswordKey.Params(64, 1, 1), oidc);
    holder = OneBook.start(c, log, Locale.getDefault(), new UnlockThrottle(() -> 0L));
    tracker = WindowTracker.counting();
    app =
        ServerApp.create(
            c, log, tracker, null, signIn, holder, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  void startWithPlainBook() throws Exception {
    Book.create(bookFile, log).close();
    startServer();
  }

  /** Puts these {@code sub}s on the list of who may open the book, as someone sharing it does. */
  void openBookTo(String... subs) {
    for (String sub : subs) {
      holder.list().add(List.of(holder.id()), Oidc.SUBJECT_PREFIX + sub);
    }
  }

  Resp send(String method, String path, String body, String cookie) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    headers.forEach(b::header);
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    Resp resp = new Resp(r.statusCode(), r.body(), r.headers());
    // The one answer that must hold the state and nonce is read by startFlow alone.
    if (!path.equals(START)) {
      received.add(resp.body());
    }
    if (resp.location() != null) {
      received.add(resp.location());
    }
    return resp;
  }

  Resp get(String path, String cookie) throws Exception {
    return send("GET", path, null, cookie);
  }

  Resp post(String path, String body, String cookie) throws Exception {
    return send("POST", path, body, cookie);
  }

  Flow startFlow() throws Exception {
    Resp r = post(START, null, null);
    assertEquals(200, r.status(), r.body());
    for (String secret : unsent) {
      assertFalse(r.body().contains(secret), "the start answer holds a canary");
    }
    for (String secret : provider.secrets) {
      assertFalse(r.body().contains(secret), "the start answer holds a canary");
    }
    String url = r.json().get("url").asText();
    List<String> set = r.cookies("mr_oidc_");
    assertEquals(1, set.size(), "one flow cookie");
    String pair = set.get(0).split(";", 2)[0];
    Map<String, String> q = FakeOidcProvider.query(url);
    unlogged.add(pair.substring(pair.indexOf('=') + 1));
    unlogged.add(q.get("state"));
    unlogged.add(q.get("nonce"));
    return new Flow(url, pair);
  }

  /** The provider signs {@code sub} in and the browser comes back to the app. */
  Resp finish(Flow flow, String sub) throws Exception {
    return get(provider.authorize(flow.url(), sub), flow.cookie());
  }

  /** The {@code name=value} to send back, from a callback that signed in. */
  String session(Resp r) {
    assertEquals(303, r.status(), r.body());
    assertEquals("/", r.location(), "problems at the provider: " + provider.problems);
    List<String> set = r.cookies("mr_session_");
    assertEquals(1, set.size(), "one session cookie");
    String pair = set.get(0).split(";", 2)[0];
    String token = pair.substring(pair.indexOf('=') + 1);
    assertFalse(token.isEmpty());
    unsent.add(token);
    return pair;
  }

  String signInAs(String sub) throws Exception {
    unsent.add(sub);
    return session(finish(startFlow(), sub));
  }

  String localAccount() throws Exception {
    String code = Files.readString(data.resolve(SignIn.CODE_FILE)).strip();
    unsent.add(code);
    Resp r =
        post(
            "/api/sign-in/first",
            "{\"code\":\"" + code + "\",\"name\":\"" + ALICE + "\",\"password\":\"" + PW + "\"}",
            null);
    assertEquals(200, r.status(), r.body());
    String pair = r.cookies("mr_session_").get(0).split(";", 2)[0];
    unsent.add(pair.substring(pair.indexOf('=') + 1));
    return pair;
  }

  String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  /** A callback that did not sign in; {@code reason} null when the contract names none. */
  void assertFailed(Resp r, String code, String reason) {
    assertEquals(303, r.status(), r.body());
    assertEquals("/?signInError=" + code, r.location());
    assertTrue(r.cookies("mr_session_").isEmpty(), "no session cookie");
    assertTrue(logged().contains("event=sign_in.oidc_failed"), "the failure is logged");
    if (reason != null) {
      assertTrue(logged().contains("oidc_reason=" + reason), reason);
    }
  }

  void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
  }

  String sql(String query) throws Exception {
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + bookFile);
        var st = c.createStatement();
        var rs = st.executeQuery(query)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  String displayName(String sub) throws Exception {
    return sql("select display_name from app_user where subject = 'OIDC:" + sub + "'");
  }

  String oidcRows() throws Exception {
    return sql("select count(*) from app_user where subject like 'OIDC:%'");
  }

  Socket connect(String cookie) throws Exception {
    Socket s = new Socket();
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    headers.forEach(b::header);
    sockets.add(
        b.buildAsync(
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                new WebSocket.Listener() {
                  private final StringBuilder part = new StringBuilder();

                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence text, boolean last) {
                    part.append(text);
                    if (last) {
                      s.firstMessage.complete(part.toString());
                      part.setLength(0);
                    }
                    w.request(1);
                    return null;
                  }

                  @Override
                  public CompletionStage<?> onClose(WebSocket w, int status, String reason) {
                    s.closed.complete(status);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS));
    return s;
  }

  void assertUpgradeRefused(String cookie) {
    ExecutionException e = assertThrows(ExecutionException.class, () -> connect(cookie));
    WebSocketHandshakeException refused = (WebSocketHandshakeException) e.getCause();
    assertEquals(401, refused.getResponse().statusCode());
  }
}
