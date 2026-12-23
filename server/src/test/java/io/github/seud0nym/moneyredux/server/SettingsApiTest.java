package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The settings endpoints over a book with its local user. Synthetic data, canary strings. */
class SettingsApiTest {

  private static final String VALID =
      "{\"locale\":\"en-AU\",\"fyStartMonth\":7,\"fyStartDay\":1,\"firstDayOfWeek\":1}";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private Book book;
  private Connection conn;
  private WindowTracker tracker;
  private Javalin app;

  @BeforeEach
  void start() throws Exception {
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    conn = book.connection();
    Users.ensure(book.dsl(), Users.LOCAL, Users.LOCAL, "en-US");
    Users.ensureSignedIn(book.dsl(), SignedInServer.SUBJECT, SignedInServer.NAME);
    tracker = WindowTracker.counting();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    app = SignedInServer.create(c, log, tracker, null, book, null);
    app.start(c.host(), c.port());
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    conn.close();
    book.close();
  }

  private JsonNode send(HttpRequest.Builder b, int expectedStatus) throws Exception {
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), r.body());
    assertFalse(r.body().contains("CANARY"), "a response must not echo a submitted value");
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY"));
    return json.readTree(r.body());
  }

  private HttpRequest.Builder req() {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/settings"));
  }

  private JsonNode get(int status) throws Exception {
    return send(req(), status);
  }

  private JsonNode put(String body, int status) throws Exception {
    return send(
        req()
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)),
        status);
  }

  private String row() throws Exception {
    try (PreparedStatement ps =
            conn.prepareStatement(
                "select user_id || '|' || updated_at_ms || '|' || locale from user_setting"
                    + " where user_id = (select id from app_user where subject = '"
                    + SignedInServer.SUBJECT
                    + "')");
        ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getString(1);
    }
  }

  private void refused(String body, String field) throws Exception {
    String before = row();
    JsonNode e = put(body, 400);
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals(field, e.get("params").get("field").asText());
    assertEquals(before, row(), "a refused change writes nothing");
  }

  private static String body(String locale, Object month, Object day, Object first) {
    return "{\"locale\":\""
        + locale
        + "\",\"fyStartMonth\":"
        + month
        + ",\"fyStartDay\":"
        + day
        + ",\"firstDayOfWeek\":"
        + first
        + "}";
  }

  @Test
  void aUserStartsWithTheHouseholdsSettings() throws Exception {
    JsonNode s = get(200);
    assertEquals("en-US", s.get("locale").asText());
    assertEquals(1, s.get("fyStartMonth").asInt());
    assertEquals(1, s.get("fyStartDay").asInt());
    assertEquals(7, s.get("firstDayOfWeek").asInt());
  }

  @Test
  void changesSettingsKeepingTheUserAndLettingTheTriggerStampTheTime() throws Exception {
    String[] before = row().split("\\|");
    Thread.sleep(5);
    JsonNode s = put(VALID, 200);
    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(7, s.get("fyStartMonth").asInt());
    assertEquals(1, s.get("firstDayOfWeek").asInt());
    assertEquals(s, get(200));
    String[] after = row().split("\\|");
    assertEquals(before[0], after[0], "user_id is kept");
    assertTrue(Long.parseLong(after[1]) > Long.parseLong(before[1]), "updated_at_ms advanced");
  }

  @Test
  void aTagIsStoredInItsCanonicalForm() throws Exception {
    assertEquals("en-AU", put(body("en-au", 7, 1, 1), 200).get("locale").asText());
    assertEquals("zh-Hant-TW", put(body("zh-hant-tw", 1, 1, 1), 200).get("locale").asText());
  }

  @Test
  void refusesAnUnknownOrMalformedLocale() throws Exception {
    refused(body("CANARY", 7, 1, 1), "locale");
    refused(body("", 7, 1, 1), "locale");
    refused(body("en-ZZ", 7, 1, 1), "locale");
    refused(body("en_AU", 7, 1, 1), "locale");
    refused(body("und", 7, 1, 1), "locale");
    refused(body("xx", 7, 1, 1), "locale");
    refused(body("zzz", 7, 1, 1), "locale");
    refused(body("en-000", 7, 1, 1), "locale");
    refused(body("en-x-" + "a".repeat(40), 7, 1, 1), "locale");
  }

  @Test
  void refusesADayThatDoesNotExistInThatMonth() throws Exception {
    refused(body("en-AU", 2, 29, 1), "fyStartDay");
    refused(body("en-AU", 4, 31, 1), "fyStartDay");
    refused(body("en-AU", 7, 0, 1), "fyStartDay");
    refused(body("en-AU", 7, 32, 1), "fyStartDay");
    assertEquals(28, put(body("en-AU", 2, 28, 1), 200).get("fyStartDay").asInt());
  }

  @Test
  void refusesAMonthOrFirstDayOutOfRange() throws Exception {
    refused(body("en-AU", 0, 1, 1), "fyStartMonth");
    refused(body("en-AU", 13, 1, 1), "fyStartMonth");
    refused(body("en-AU", 4294967297L, 1, 1), "fyStartMonth");
    refused(body("en-AU", 7, 1, 0), "firstDayOfWeek");
    refused(body("en-AU", 7, 1, 8), "firstDayOfWeek");
    refused(body("en-AU", 7, 1, 1.5), "firstDayOfWeek");
  }

  @Test
  void refusesMissingFieldsAndUnknownProperties() throws Exception {
    refused("{\"locale\":\"en-AU\"}", "fyStartMonth");
    refused(VALID.replace("}", ",\"userId\":2}"), "body");
    refused("[]", "body");
  }

  @Test
  void aWrongContentTypeIsRefused() throws Exception {
    JsonNode e =
        send(
            req()
                .header("Content-Type", "text/plain")
                .PUT(HttpRequest.BodyPublishers.ofString(VALID)),
            415);
    assertEquals("UNSUPPORTED_MEDIA_TYPE", e.get("code").asText());
  }

  @Test
  void withoutHouseholdSettingsTheUserStartsWithTheDefaults() throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("delete from app_user")) {
      ps.executeUpdate();
    }
    assertEquals("en", get(200).get("locale").asText());
    assertEquals("en-AU", put(VALID, 200).get("locale").asText());
  }

  @Test
  void theOpenApiDescriptionPublishesBothOperations() throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + app.port() + ServerApp.OPENAPI_PATH))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    JsonNode path = json.readTree(r.body()).get("paths").get("/api/settings");
    assertTrue(path.has("get") && path.has("put"), r.body());
  }
}
