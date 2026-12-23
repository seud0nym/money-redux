package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Every response under {@code /api/} is sent {@code Cache-Control: no-store}, so no browser writes
 * transactions or balances to its disk cache (docs/schema-design.md D18). Synthetic data.
 */
class ApiCacheControlTest {

  @TempDir Path tmp;

  private final HttpClient http = HttpClient.newHttpClient();
  private Javalin app;
  private Guard guard;
  private WindowTracker tracker;
  private Book book;

  @AfterEach
  void stop() throws Exception {
    if (app != null) {
      app.stop();
    }
    if (tracker != null) {
      tracker.close();
    }
    if (book != null) {
      book.close();
    }
  }

  private void start(Mode mode) throws Exception {
    Path data = Path.of("canary-data-dir");
    Config c =
        new Config(mode, "127.0.0.1", 0, data, true, data.resolve("logs"), Duration.ofSeconds(15));
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    book = Book.create(tmp.resolve("synthetic-book.sqlite"), log);
    app =
        SignedInServer.create(
            c,
            log,
            tracker,
            guard,
            book,
            cfg ->
                cfg.routes.get(
                    "/api/test/boom",
                    ctx -> {
                      throw new IllegalStateException("CANARY-BOOM");
                    }));
    app.start(c.host(), c.port());
  }

  private HttpRequest.Builder request(String path) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    return b;
  }

  private HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void assertNoStore(int status, HttpResponse<String> r) {
    assertEquals(status, r.statusCode(), r.body());
    assertEquals(List.of("no-store"), r.headers().allValues("cache-control"), r.uri().getPath());
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void readWriteAndErrorResponsesAreNotStored(Mode mode) throws Exception {
    start(mode);
    assertNoStore(200, send(request("/api/accounts")));
    assertNoStore(
        201,
        send(
            request("/api/payees")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"CANARY-PAYEE\"}"))));
    // An ApiException, an unknown route and an unexpected failure.
    assertNoStore(404, send(request("/api/accounts/canary-no-such-uid")));
    assertNoStore(404, send(request("/api/does-not-exist")));
    assertNoStore(500, send(request("/api/test/boom")));
    // Routes that also set the header themselves still send it once.
    assertNoStore(200, send(request(BookHandler.STATE_PATH)));
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void aRequestTheGuardRefusesIsNotStored(Mode mode) throws Exception {
    start(mode);
    if (mode == Mode.STANDALONE) {
      // No token cookie.
      HttpRequest.Builder bare =
          HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/accounts"));
      assertNoStore(401, send(bare));
    } else {
      // A write from another origin.
      assertNoStore(
          403,
          send(
              request("/api/payees")
                  .header("Origin", "http://canary-attacker.example")
                  .POST(HttpRequest.BodyPublishers.noBody())));
    }
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void aRefusedWebSocketUpgradeIsNotStored(Mode mode) throws Exception {
    start(mode);
    // Standalone: no token cookie. Server: another site's page.
    WebSocket.Builder ws = http.newWebSocketBuilder();
    if (mode == Mode.SERVER) {
      ws.header("Origin", "http://canary-attacker.example");
    }
    URI uri = URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH);
    ExecutionException e =
        assertThrows(
            ExecutionException.class,
            () -> ws.buildAsync(uri, new WebSocket.Listener() {}).get(5, TimeUnit.SECONDS));
    HttpResponse<?> r = ((WebSocketHandshakeException) e.getCause()).getResponse();
    assertEquals(mode == Mode.STANDALONE ? 401 : 403, r.statusCode());
    assertEquals(List.of("no-store"), r.headers().allValues("cache-control"));
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void theStaticUiIsLeftAsItWas(Mode mode) throws Exception {
    start(mode);
    for (String path : new String[] {"/", "/assets/app.js", "/accounts/canary"}) {
      HttpResponse<String> r = send(request(path));
      assertEquals(200, r.statusCode(), path);
      assertFalse(r.headers().allValues("cache-control").contains("no-store"), path);
    }
  }
}
