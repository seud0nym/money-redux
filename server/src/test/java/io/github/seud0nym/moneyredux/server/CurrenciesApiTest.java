package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Seed;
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
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code GET /api/currencies} over a seeded book: the book's minor units, which for some currencies
 * differ from the digits {@code Intl} reports (issue 210). Synthetic data only.
 */
class CurrenciesApiTest {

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
    tracker = WindowTracker.counting();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            Path.of("CANARY_DATA_DIR"),
            true,
            Path.of("CANARY_DATA_DIR").resolve("logs"),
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

  private Map<String, JsonNode> currencies() throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/currencies"))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode());
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY"));
    Map<String, JsonNode> byCode = new HashMap<>();
    String previous = "";
    for (JsonNode c : json.readTree(r.body()).get("currencies")) {
      String code = c.get("code").asText();
      assertTrue(code.compareTo(previous) > 0, "sorted by code, no repeats");
      previous = code;
      byCode.put(code, c);
    }
    return byCode;
  }

  @Test
  void seededMinorUnitsAreTheBooksNotIntls() throws Exception {
    int seeded = Seed.currencies(book.dsl());
    Map<String, JsonNode> byCode = currencies();
    assertEquals(seeded, byCode.size(), "every currency, historic and disabled included");

    // ISO 4217 minor units, where Intl reports 0 for AFN and IQD.
    assertEquals(2, byCode.get("AFN").get("minorUnits").asInt());
    assertEquals(3, byCode.get("IQD").get("minorUnits").asInt());
    assertEquals(0, byCode.get("JPY").get("minorUnits").asInt());
    assertEquals(2, byCode.get("USD").get("minorUnits").asInt());
    // Historic: ISO 0, where Intl reports 2.
    JsonNode bef = byCode.get("BEF");
    assertEquals(0, bef.get("minorUnits").asInt());
    assertTrue(bef.get("historic").asBoolean());
    assertFalse(byCode.get("USD").get("historic").asBoolean());
    assertFalse(byCode.get("USD").get("enabled").asBoolean(), "the seed enables none");
  }

  @Test
  void aCurrencyOfTheBookIsListedWithItsOwnScale() throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "insert into currency(code, minor_units, is_historic, is_enabled) values (?, ?, 0, 1)")) {
      ps.setString(1, "XTS");
      ps.setInt(2, 4);
      ps.executeUpdate();
    }
    JsonNode xts = currencies().get("XTS");
    assertEquals(4, xts.get("minorUnits").asInt());
    assertTrue(xts.get("enabled").asBoolean());
  }
}
