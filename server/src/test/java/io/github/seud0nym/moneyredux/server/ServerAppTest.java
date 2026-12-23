package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ServerAppTest {

  private static final String CANARY = "CANARY_MESSAGE_7f3a";

  private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private Javalin app;
  private Guard guard;
  private WindowTracker tracker;

  @AfterEach
  void stop() {
    if (app != null) {
      app.stop();
    }
    if (tracker != null) {
      tracker.close();
    }
  }

  private Config config(Mode mode) {
    return new Config(
        mode,
        "127.0.0.1",
        0,
        Path.of("canary-data-dir"),
        true,
        Path.of("canary-data-dir").resolve("logs"),
        Duration.ofSeconds(15));
  }

  private void start(Mode mode) {
    Config c = config(mode);
    Log log = Log.consoleOnly(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    tracker = WindowTracker.counting();
    guard = mode == Mode.STANDALONE ? Guard.create(() -> {}) : null;
    app =
        SignedInServer.create(
            c,
            log,
            tracker,
            guard,
            cfg -> {
              cfg.routes.get(
                  "/api/test/api-exception",
                  ctx -> {
                    throw new ApiException(
                        400, ErrorCode.BAD_REQUEST, Map.of("field", "canary_field"));
                  });
              cfg.routes.get(
                  "/api/test/boom",
                  ctx -> {
                    throw new IllegalStateException(CANARY);
                  });
            });
    app.start(c.host(), c.port());
  }

  /** In standalone mode every request carries the token cookie, as the app window's would. */
  private HttpRequest.Builder request(String path) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (guard != null) {
      b.header("Cookie", Guard.cookieName(app.port()) + "=" + guard.token());
    }
    return b;
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String contentType(HttpResponse<?> r) {
    return r.headers().firstValue("content-type").orElse("");
  }

  @Test
  void healthReturnsOkAndStandaloneMode() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/health");
    assertEquals(200, r.statusCode());
    assertTrue(contentType(r).startsWith("application/json"));
    assertEquals("{\"status\":\"ok\",\"mode\":\"standalone\"}", r.body().replaceAll("\\s", ""));
  }

  @Test
  void healthReportsServerModeInLowercase() throws Exception {
    start(Mode.SERVER);
    HttpResponse<String> r = get("/api/health");
    assertEquals(200, r.statusCode());
    assertEquals("{\"status\":\"ok\",\"mode\":\"server\"}", r.body().replaceAll("\\s", ""));
  }

  @Test
  void openApiDescriptionIsJsonWithOpenapiFieldAndHealthPath() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/openapi.json");
    assertEquals(200, r.statusCode());
    assertTrue(contentType(r).startsWith("application/json"));
    assertTrue(r.body().contains("\"openapi\""));
    assertTrue(r.body().contains("\"paths\""));
    assertTrue(r.body().contains("\"/api/health\""));
  }

  @Test
  void unknownApiPathReturnsJsonNotFoundNotHtml() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/does-not-exist");
    assertEquals(404, r.statusCode());
    assertTrue(contentType(r).startsWith("application/json"));
    assertEquals("{\"code\":\"NOT_FOUND\",\"params\":{}}", r.body().replaceAll("\\s", ""));
    assertFalse(r.body().contains("SPA_MARKER"));
  }

  @Test
  void wrongMethodOnAnApiPathReturnsTheSharedNotFoundBody() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r =
        http.send(
            request("/api/health").POST(HttpRequest.BodyPublishers.noBody()).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(404, r.statusCode());
    assertEquals("{\"code\":\"NOT_FOUND\",\"params\":{}}", r.body().replaceAll("\\s", ""));
  }

  @Test
  void unknownNestedApiPathAlsoReturnsJsonNotFound() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/accounts/123/nothing");
    assertEquals(404, r.statusCode());
    assertEquals("{\"code\":\"NOT_FOUND\",\"params\":{}}", r.body().replaceAll("\\s", ""));
  }

  @Test
  void apiExceptionMapsToItsStatusAndCodeAndParams() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/test/api-exception");
    assertEquals(400, r.statusCode());
    assertTrue(contentType(r).startsWith("application/json"));
    assertEquals(
        "{\"code\":\"BAD_REQUEST\",\"params\":{\"field\":\"canary_field\"}}",
        r.body().replaceAll("\\s", ""));
  }

  @Test
  void unexpectedExceptionReturns500InternalErrorWithoutMessage() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/test/boom");
    assertEquals(500, r.statusCode());
    assertTrue(contentType(r).startsWith("application/json"));
    assertEquals("{\"code\":\"INTERNAL_ERROR\",\"params\":{}}", r.body().replaceAll("\\s", ""));
    assertFalse(r.body().contains(CANARY));
  }

  @Test
  void unexpectedExceptionMessageIsNeverLogged() throws Exception {
    start(Mode.STANDALONE);
    get("/api/test/boom");
    app.stop();
    app = null;
    String console = buffer.toString(StandardCharsets.UTF_8);
    assertFalse(console.contains(CANARY), "canary leaked into log output");
  }

  @Test
  void rootServesSpaIndexAsHtml() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/");
    assertEquals(200, r.statusCode());
    assertTrue(contentType(r).startsWith("text/html"));
    assertTrue(r.body().contains("SPA_MARKER_INDEX_91bc"));
  }

  @Test
  void unknownNonApiPathFallsBackToSpaIndex() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/accounts/123");
    assertEquals(200, r.statusCode());
    assertTrue(contentType(r).startsWith("text/html"));
    assertTrue(r.body().contains("SPA_MARKER_INDEX_91bc"));
  }

  @Test
  void staticAssetIsServedFromWebFolder() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/assets/app.js");
    assertEquals(200, r.statusCode());
    assertTrue(r.body().contains("SPA_MARKER_JS_91bc"));
    assertFalse(r.body().contains("SPA_MARKER_INDEX_91bc"));
  }

  @Test
  void healthIsNotShadowedBySpaFallback() throws Exception {
    start(Mode.STANDALONE);
    HttpResponse<String> r = get("/api/health");
    assertFalse(r.body().contains("SPA_MARKER"));
  }

  @Test
  void standaloneModeWithoutAGuardIsRefused() {
    Config c = config(Mode.STANDALONE);
    Log log = Log.consoleOnly(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    assertThrows(
        IllegalArgumentException.class,
        () -> ServerApp.create(c, log, WindowTracker.counting(), null, null));
  }

  @Test
  void serverModeWithAGuardIsRefused() {
    Config c = config(Mode.SERVER);
    Log log = Log.consoleOnly(new PrintStream(buffer, true, StandardCharsets.UTF_8));
    assertThrows(
        IllegalArgumentException.class,
        () -> ServerApp.create(c, log, WindowTracker.counting(), Guard.create(() -> {}), null));
  }
}
