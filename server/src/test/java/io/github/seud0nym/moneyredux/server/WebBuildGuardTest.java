package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A write from a web app of another build is refused before it changes anything (issue #358), so
 * that a tab open since before an upgrade cannot clear fields it does not know. Synthetic data,
 * canary strings.
 */
class WebBuildGuardTest {

  private static final String JSON = "application/json";
  private static final String BUILD = BuildInfo.current().commit();
  private static final String REFUSED = "{\"code\":\"WEB_APP_OUTDATED\",\"params\":{}}";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final ObjectMapper json = new ObjectMapper();
  private Book book;
  private WindowTracker tracker;
  private Javalin app;
  private String card;

  @BeforeEach
  void start() throws Exception {
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    try (Connection conn = book.connection();
        Statement st = conn.createStatement()) {
      st.execute(
          "insert into currency(code, minor_units, is_historic, is_enabled)"
              + " values ('AUD', 2, 0, 1)");
    }
    tracker = WindowTracker.counting();
    Path data = Path.of("canary-data-dir");
    Config c =
        new Config(
            Mode.SERVER, "127.0.0.1", 0, data, true, data.resolve("logs"), Duration.ofSeconds(15));
    app = SignedInServer.create(c, log, tracker, null, book, null);
    app.start(c.host(), c.port());
    RawRequest.Response made =
        send("POST", "/api/accounts", body(",\"statementDay\":15"), WebBuildGuard.HEADER, BUILD);
    assertEquals(201, made.status(), made.body());
    card = "/api/accounts/" + json.readTree(made.body()).get("uid").asText();
  }

  @AfterEach
  void stop() {
    app.stop();
    tracker.close();
    book.close();
  }

  private static String body(String extra) {
    return "{\"name\":\"CANARY_CARD\",\"kind\":\"credit_card\",\"currencyCode\":\"AUD\","
        + "\"openedOn\":\"2020-01-01\",\"favourite\":false,\"includeInForecast\":true,"
        + "\"sortOrder\":0"
        + extra
        + "}";
  }

  private RawRequest.Response send(String method, String path, String body, String... headers)
      throws Exception {
    byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
    String host = "127.0.0.1:" + app.port();
    return RawRequest.send(
        app.port(), method, path, host, body == null ? null : JSON, bytes, headers);
  }

  private JsonNode read() throws Exception {
    RawRequest.Response r = send("GET", card, null);
    assertEquals(200, r.status(), r.body());
    return json.readTree(r.body());
  }

  /** What a web app from before the statement day existed sends to change the notes. */
  private RawRequest.Response saveNotes(String... headers) throws Exception {
    return send(
        "PUT",
        card + "?version=" + read().get("version").asLong(),
        body(",\"notes\":\"CANARY_NOTES\""),
        headers);
  }

  private String own() {
    return "http://127.0.0.1:" + app.port();
  }

  private void assertRefusedUnchanged(String... headers) throws Exception {
    JsonNode before = read();
    RawRequest.Response r = saveNotes(headers);
    assertEquals(409, r.status(), r.body());
    assertEquals(REFUSED, r.compactBody());
    assertEquals(before, read());
    assertEquals(15, before.get("statementDay").asInt());
  }

  private void assertSaved(String... headers) throws Exception {
    RawRequest.Response r = saveNotes(headers);
    assertEquals(200, r.status(), r.body());
    assertEquals("CANARY_NOTES", read().get("notes").asText());
  }

  @Test
  void theSameBuildSaves() throws Exception {
    assertSaved("Origin", own(), WebBuildGuard.HEADER, BUILD);
  }

  @Test
  void anotherBuildIsRefusedAndChangesNothing() throws Exception {
    for (String other : List.of("0123456789012345678901234567890123456789", "canary-build", "")) {
      assertRefusedUnchanged("Origin", own(), WebBuildGuard.HEADER, other);
      assertRefusedUnchanged(WebBuildGuard.HEADER, other);
    }
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.toLowerCase(Locale.ROOT).contains("canary"), "log must hold no canary");
  }

  @Test
  void aPageThatSendsNoBuildIsRefused() throws Exception {
    assertRefusedUnchanged("Origin", own());
    assertRefusedUnchanged("Sec-Fetch-Site", "same-origin");
  }

  @Test
  void aScriptThatSendsNoBuildSaves() throws Exception {
    assertSaved();
  }

  @Test
  void theDevServersWebAppSaves() throws Exception {
    assertSaved("Origin", own(), WebBuildGuard.HEADER, WebBuildGuard.DEV);
  }

  @Test
  void everyWriteIsCheckedBeforeItsRouteAndNoRead() throws Exception {
    for (String method : List.of("POST", "PUT", "PATCH", "DELETE")) {
      for (String path : List.of("/api/payees", "/api/import", "/api/does-not-exist")) {
        RawRequest.Response r = send(method, path, "{}", WebBuildGuard.HEADER, "canary-build");
        assertEquals(409, r.status(), method + " " + path);
        assertEquals(REFUSED, r.compactBody(), method + " " + path);
      }
    }
    assertEquals(200, send("GET", card, null, WebBuildGuard.HEADER, "canary-build").status());
  }

  @Test
  void lockNowIsNotRefusedForTheBuild() throws Exception {
    RawRequest.Response r =
        send("POST", BookHandler.LOCK_PATH, null, WebBuildGuard.HEADER, "canary-build");
    // This book is plain, so the route itself refuses: it was reached.
    assertEquals("{\"code\":\"BOOK_NOT_ENCRYPTED\",\"params\":{}}", r.compactBody());
  }
}
