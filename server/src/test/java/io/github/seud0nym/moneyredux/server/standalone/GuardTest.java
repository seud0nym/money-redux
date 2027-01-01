package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.Config;
import io.github.seud0nym.moneyredux.server.Mode;
import io.github.seud0nym.moneyredux.server.ServerApp;
import io.github.seud0nym.moneyredux.server.SignedInServer;
import io.github.seud0nym.moneyredux.server.TestSocket;
import io.github.seud0nym.moneyredux.server.WindowTracker;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GuardTest {

  private static final String UNAUTHORIZED = "{\"code\":\"UNAUTHORIZED\",\"params\":{}}";
  private static final String HOST_NOT_ALLOWED = "{\"code\":\"HOST_NOT_ALLOWED\",\"params\":{}}";
  private static final String LAUNCH_CODE_INVALID =
      "{\"code\":\"LAUNCH_CODE_INVALID\",\"params\":{}}";

  private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final AtomicInteger codesIssued = new AtomicInteger();
  private Javalin app;
  private Guard guard;
  private WindowTracker tracker;
  private WebSocket socket;
  private int port;

  @AfterEach
  void stop() {
    if (socket != null) {
      socket.abort();
    }
    if (app != null) {
      app.stop();
    }
    if (tracker != null) {
      tracker.close();
    }
  }

  private void start(Mode mode) {
    Config c =
        new Config(
            mode,
            "127.0.0.1",
            0,
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    Log log = Log.consoleOnly(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(codesIssued::incrementAndGet) : null;
    app = SignedInServer.create(c, log, tracker, guard, null);
    app.start(c.host(), c.port());
    port = app.port();
  }

  private String goodCookie() {
    return Guard.cookieName(port) + "=" + guard.token();
  }

  private RawHttp.Response raw(String method, String path, String host, String cookie)
      throws Exception {
    return RawHttp.send(port, method, path, host, cookie);
  }

  private HttpResponse<String> httpGet(String path, String cookie) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    return http.send(b.GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String compact(String s) {
    return s.replaceAll("\\s", "");
  }

  // ---- cookie token ----

  @Test
  void cookieNameIncludesThePort() {
    assertEquals("mr_token_4321", Guard.cookieName(4321));
  }

  @Test
  void tokenIsRandomPerGuardAndNotEmpty() {
    Guard a = Guard.create(() -> {});
    Guard b = Guard.create(() -> {});
    assertFalse(a.token().isBlank());
    assertNotEquals(a.token(), b.token());
  }

  @Test
  void apiCallWithoutTheCookieIsUnauthorized() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/api/health", null);
    assertEquals(401, r.statusCode());
    assertEquals(UNAUTHORIZED, compact(r.body()));
  }

  @Test
  void sessionCheckNeedsTheTokenToo() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(204, httpGet("/api/session", goodCookie()).statusCode());
    HttpResponse<String> r =
        httpGet("/api/session", Guard.cookieName(port) + "=CANARY_WRONG_TOKEN_0001");
    assertEquals(401, r.statusCode());
    assertEquals(UNAUTHORIZED, compact(r.body()));
  }

  @Test
  void apiCallWithTheRightCookieIsAllowed() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/api/health", goodCookie());
    assertEquals(200, r.statusCode());
  }

  @Test
  void apiCallWithAWrongTokenValueIsUnauthorized() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r =
        httpGet("/api/health", Guard.cookieName(port) + "=CANARY_WRONG_TOKEN_0001");
    assertEquals(401, r.statusCode());
    assertEquals(UNAUTHORIZED, compact(r.body()));
  }

  @Test
  void apiCallWithTheCookieOfAnotherPortIsUnauthorized() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r =
        httpGet("/api/health", Guard.cookieName(port + 1) + "=" + guard.token());
    assertEquals(401, r.statusCode());
    assertEquals(UNAUTHORIZED, compact(r.body()));
  }

  @Test
  void unknownApiPathWithoutTheCookieIsUnauthorizedNotNotFound() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/api/does-not-exist", null);
    assertEquals(401, r.statusCode());
  }

  @Test
  void theStaticUiNeedsNoCookie() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/", null);
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("SPA_MARKER_INDEX_91bc"));
  }

  // ---- Host header ----

  @Test
  void hostsOfLoopbackWithThePortAreAccepted() throws Exception {
    start(Mode.STANDALONE);
    for (String host : List.of("127.0.0.1:" + port, "localhost:" + port, "[::1]:" + port)) {
      assertEquals(200, raw("GET", "/api/health", host, goodCookie()).status(), host);
      assertEquals(200, raw("GET", "/", host, null).status(), host);
    }
  }

  @Test
  void aBadHostIsForbiddenOnApiPathsEvenWithAValidCookie() throws Exception {
    start(Mode.STANDALONE);
    List<String> bad =
        List.of("evil.example:" + port, "127.0.0.1:" + (port + 1), "localhost", "127.0.0.1");
    for (String host : bad) {
      RawHttp.Response r = raw("GET", "/api/health", host, goodCookie());
      assertEquals(403, r.status(), host);
      assertEquals(HOST_NOT_ALLOWED, r.compactBody(), host);
    }
  }

  @Test
  void aBadHostIsForbiddenOnTheStaticUiToo() throws Exception {
    start(Mode.STANDALONE);
    for (String host : List.of("evil.example:" + port, "127.0.0.1:" + (port + 1), "localhost")) {
      RawHttp.Response r = raw("GET", "/", host, goodCookie());
      assertEquals(403, r.status(), host);
      assertEquals(HOST_NOT_ALLOWED, r.compactBody(), host);
    }
  }

  @Test
  void aMissingHostIsForbiddenOnApiAndRoot() throws Exception {
    start(Mode.STANDALONE);
    RawHttp.Response api = raw("GET", "/api/health", null, goodCookie());
    assertEquals(403, api.status());
    assertEquals(HOST_NOT_ALLOWED, api.compactBody());
    RawHttp.Response root = raw("GET", "/", null, goodCookie());
    assertEquals(403, root.status());
    assertEquals(HOST_NOT_ALLOWED, root.compactBody());
  }

  @Test
  void aBadHostIsForbiddenOnTheLaunchUrlAndNeverSpendsTheCode() throws Exception {
    start(Mode.STANDALONE);
    String code = guard.newLaunchCode();
    RawHttp.Response bad = raw("GET", "/launch?code=" + code, "evil.example:" + port, null);
    assertEquals(403, bad.status());
    assertEquals(HOST_NOT_ALLOWED, bad.compactBody());
    RawHttp.Response good = raw("GET", "/launch?code=" + code, "127.0.0.1:" + port, null);
    assertEquals(303, good.status());
  }

  // ---- launch URL ----

  @Test
  void launchWithAValidCodeRedirectsAndSetsTheTokenCookie() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/launch?code=" + guard.newLaunchCode(), null);
    assertEquals(303, r.statusCode());
    assertTrue(r.headers().firstValue("location").orElse("").endsWith("/"));
    String setCookie = r.headers().firstValue("set-cookie").orElseThrow();
    assertTrue(setCookie.startsWith(Guard.cookieName(port) + "=" + guard.token()), setCookie);
    String lower = setCookie.toLowerCase(Locale.ROOT);
    assertTrue(lower.contains("httponly"), setCookie);
    assertTrue(lower.contains("samesite=strict"), setCookie);
    assertTrue(lower.contains("path=/"), setCookie);
  }

  @Test
  void theCookieFromLaunchOpensTheApi() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> launch = httpGet("/launch?code=" + guard.newLaunchCode(), null);
    String pair = launch.headers().firstValue("set-cookie").orElseThrow().split(";")[0];
    assertEquals(200, httpGet("/api/health", pair).statusCode());
  }

  @Test
  void aLaunchCodeWorksOnlyOnce() throws Exception {
    start(Mode.STANDALONE);
    String code = guard.newLaunchCode();
    assertEquals(303, httpGet("/launch?code=" + code, null).statusCode());
    HttpResponse<String> again = httpGet("/launch?code=" + code, null);
    assertEquals(403, again.statusCode());
    assertEquals(LAUNCH_CODE_INVALID, compact(again.body()));
    assertTrue(again.headers().firstValue("set-cookie").isEmpty());
  }

  @Test
  void anUnknownLaunchCodeIsRejected() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/launch?code=CANARY_NOT_A_CODE_0002", null);
    assertEquals(403, r.statusCode());
    assertEquals(LAUNCH_CODE_INVALID, compact(r.body()));
    assertTrue(r.headers().firstValue("set-cookie").isEmpty());
  }

  @Test
  void aMissingLaunchCodeIsRejected() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = httpGet("/launch", null);
    assertEquals(403, r.statusCode());
    assertEquals(LAUNCH_CODE_INVALID, compact(r.body()));
  }

  @Test
  void newLaunchCodesAreDistinct() {
    Guard g = Guard.create(() -> {});
    assertNotEquals(g.newLaunchCode(), g.newLaunchCode());
  }

  @Test
  void theCallbackRunsOncePerIssuedLaunchCode() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(0, codesIssued.get());
    guard.newLaunchCode();
    assertEquals(1, codesIssued.get());
    guard.newLaunchCode();
    assertEquals(2, codesIssued.get());
    httpGet("/launch?code=CANARY_NOT_A_CODE_0003", null);
    assertEquals(2, codesIssued.get(), "spending or failing a code issues nothing");
  }

  // ---- launch-codes endpoint ----

  @Test
  void postingLaunchCodesWithTheCookieReturnsACodeThatWorksOnce() throws Exception {
    start(Mode.STANDALONE);
    RawHttp.Response r = raw("POST", "/api/launch-codes", "127.0.0.1:" + port, goodCookie());
    assertEquals(200, r.status());
    Matcher m = Pattern.compile("^\\{\"code\":\"([^\"]+)\"\\}$").matcher(r.compactBody());
    assertTrue(m.matches(), r.body());
    assertEquals(1, codesIssued.get());
    String code = m.group(1);
    assertEquals(303, httpGet("/launch?code=" + code, null).statusCode());
    assertEquals(403, httpGet("/launch?code=" + code, null).statusCode());
  }

  @Test
  void postingLaunchCodesWithoutTheCookieIsUnauthorized() throws Exception {
    start(Mode.STANDALONE);
    RawHttp.Response r = raw("POST", "/api/launch-codes", "127.0.0.1:" + port, null);
    assertEquals(401, r.status());
    assertEquals(UNAUTHORIZED, r.compactBody());
    assertEquals(0, codesIssued.get());
  }

  // ---- windows endpoint ----

  @Test
  void theWindowsOpenNeedTheCookieAndIssueNothing() throws Exception {
    start(Mode.STANDALONE);
    String host = "127.0.0.1:" + port;
    assertEquals(401, raw("GET", Guard.WINDOWS_PATH, host, null).status());
    RawHttp.Response r = raw("GET", Guard.WINDOWS_PATH, host, goodCookie());
    assertEquals(200, r.status());
    assertEquals("{\"connected\":0,\"expected\":false}", r.compactBody());
    assertEquals(0, codesIssued.get());
  }

  // ---- WebSocket ----

  /**
   * Opens the WebSocket.
   *
   * @param headers extra headers as name, value pairs; the JDK client sends no Origin of its own
   */
  private WebSocket connect(String cookie, String... headers) throws Exception {
    WebSocket.Builder b = http.newWebSocketBuilder();
    if (cookie != null) {
      b.header("Cookie", cookie);
    }
    for (int i = 0; i + 1 < headers.length; i += 2) {
      b.header(headers[i], headers[i + 1]);
    }
    return TestSocket.open(b, URI.create("ws://127.0.0.1:" + port + ServerApp.WS_PATH)).ws;
  }

  /** The status the server refused the WebSocket with. */
  private int refusedStatus(String cookie, String... headers) {
    ExecutionException e =
        assertThrows(ExecutionException.class, () -> connect(cookie, headers).abort());
    return assertInstanceOf(WebSocketHandshakeException.class, e.getCause())
        .getResponse()
        .statusCode();
  }

  private void awaitOpen(int expected) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (tracker.open() != expected && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(expected, tracker.open());
  }

  @Test
  void theWebSocketIsRefusedWithoutTheCookie() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(401, refusedStatus(null));
    assertEquals(0, tracker.open());
  }

  @Test
  void theWebSocketIsRefusedWithAWrongToken() throws Exception {
    start(Mode.STANDALONE);
    assertThrows(
        ExecutionException.class,
        () -> connect(Guard.cookieName(port) + "=CANARY_WRONG_TOKEN_0004"));
  }

  @Test
  void theWebSocketIsAcceptedWithTheCookieAndCounted() throws Exception {
    start(Mode.STANDALONE);
    socket = connect(goodCookie());
    awaitOpen(1);
    socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, TimeUnit.SECONDS);
    awaitOpen(0);
  }

  @Test
  void theWebSocketIsAcceptedFromTheWindowsOwnOrigin() throws Exception {
    start(Mode.STANDALONE);
    socket = connect(goodCookie(), "Origin", "http://127.0.0.1:" + port);
    awaitOpen(1);
  }

  @Test
  void theWebSocketIsRefusedFromAnotherSiteEvenWithTheCookie() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(403, refusedStatus(goodCookie(), "Origin", "http://canary-origin.example"));
    assertEquals(0, tracker.open());
  }

  /** Ports are not part of a site, so SameSite=Strict sends the cookie from such a page. */
  @Test
  void theWebSocketIsRefusedFromAnotherPortOfLoopbackEvenWithTheCookie() throws Exception {
    start(Mode.STANDALONE);
    for (String origin :
        List.of(
            "http://127.0.0.1:" + (port + 1),
            "http://127.0.0.1",
            "https://127.0.0.1:" + port,
            "http://localhost:" + port)) {
      assertEquals(403, refusedStatus(goodCookie(), "Origin", origin), origin);
    }
    assertEquals(0, tracker.open());
  }

  @Test
  void theWebSocketWithANullOriginNeedsSameOriginFetchMetadata() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(403, refusedStatus(goodCookie(), "Origin", "null"));
    socket = connect(goodCookie(), "Origin", "null", "Sec-Fetch-Site", "same-origin");
    awaitOpen(1);
  }

  /** No Origin is a client that is not a browser: accepted, but only with the token. */
  @Test
  void theWebSocketWithNoOriginNeedsTheCookieAndNoCrossSiteFetchMetadata() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(401, refusedStatus(null));
    assertEquals(403, refusedStatus(goodCookie(), "Sec-Fetch-Site", "same-site"));
    assertEquals(403, refusedStatus(goodCookie(), "Sec-Fetch-Site", "cross-site"));
    socket = connect(goodCookie());
    awaitOpen(1);
  }

  @Test
  void anOwnOriginDoesNotReplaceTheCookie() throws Exception {
    start(Mode.STANDALONE);
    assertEquals(401, refusedStatus(null, "Origin", "http://127.0.0.1:" + port));
  }

  @Test
  void aRefusedOriginIsNeitherLoggedNorEchoed() throws Exception {
    start(Mode.STANDALONE);
    String origin = "http://canary-origin.example";
    RawHttp.Response r =
        RawHttp.send(
            port,
            "GET",
            ServerApp.WS_PATH,
            "127.0.0.1:" + port,
            goodCookie(),
            "Origin",
            origin,
            "Sec-Fetch-Site",
            "canary-origin-fetch-site",
            "Upgrade",
            "websocket",
            "Sec-WebSocket-Key",
            "dGhlIHNhbXBsZSBub25jZQ==",
            "Sec-WebSocket-Version",
            "13");
    assertEquals(403, r.status());
    // Javalin sends a refused upgrade's status only; a browser hides the body from the page anyway.
    assertFalse(r.body().contains("canary-origin"), r.body());
    for (String[] h : r.headers()) {
      assertFalse(h[1].contains("canary-origin"), h[0]);
    }
    assertFalse(buffer.toString(StandardCharsets.UTF_8).contains("canary-origin"));
  }

  // ---- server mode ----

  @Test
  void serverModeNeedsNoTokenAndHasItsOwnHostCheck() throws Exception {
    start(Mode.SERVER);
    RawHttp.Response r = raw("GET", "/api/health", "nas", null);
    assertEquals(200, r.status());
    assertEquals(200, raw("GET", "/", "nas:1", null).status());
    // Server mode's own checks (ServerGuardTest): a public name is not one of its hosts.
    assertEquals(403, raw("GET", "/api/health", "evil.example", null).status());
    assertEquals(403, raw("GET", "/api/health", null, null).status());
  }

  @Test
  void serverModeHasNoLaunchRoutes() throws Exception {
    start(Mode.SERVER);
    // Not an API path: the single-page app's fallback serves its index, and no cookie is set.
    HttpResponse<String> launch = httpGet("/launch?code=CANARY_CODE_0005", null);
    assertEquals(200, launch.statusCode());
    assertTrue(launch.body().contains("SPA_MARKER_INDEX_91bc"));
    assertTrue(launch.headers().firstValue("set-cookie").isEmpty());
    RawHttp.Response r = raw("POST", "/api/launch-codes", "127.0.0.1:" + port, null);
    assertEquals(404, r.status());
  }

  @Test
  void serverModeWebSocketNeedsNoTokenAndIsCounted() throws Exception {
    start(Mode.SERVER);
    socket = connect(null);
    awaitOpen(1);
  }
}
