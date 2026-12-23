package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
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
import java.sql.SQLException;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Create, edit, hide, close and delete securities. Synthetic data, canary strings. */
class SecuritiesWriteApiTest {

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
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    app = SignedInServer.create(c, log, tracker, null, book, null);
    app.start(c.host(), c.port());
    for (String code : new String[] {"AUD", "NZD"}) {
      exec(
          "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
              + " values (?, 2, 0, 1)",
          code);
    }
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    conn.close();
    book.close();
  }

  private void exec(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private long id(String table, String uid) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("select id from " + table + " where uid = ?")) {
      ps.setString(1, uid);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private record Reply(int status, JsonNode body) {
    String code() {
      return body.get("code").asText();
    }

    String param(String name) {
      return body.get("params").get(name).asText();
    }
  }

  private Reply send(String method, String path, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains("CANARY"), "log must not contain a canary");
    if (r.statusCode() >= 400) {
      assertFalse(r.body().contains("CANARY"), "an error must not echo a value");
    }
    return new Reply(r.statusCode(), r.body().isEmpty() ? null : json.readTree(r.body()));
  }

  private static String body(String name, String kind, String currency, String extra) {
    return "{\"name\":\""
        + name
        + "\",\"kind\":\""
        + kind
        + "\",\"currencyCode\":\""
        + currency
        + "\",\"hidden\":false,\"closed\":false,\"taxExempt\":false"
        + extra
        + "}";
  }

  private String created(String name) throws Exception {
    Reply r = send("POST", "/api/securities", body(name, "share", "AUD", ""));
    assertEquals(201, r.status(), String.valueOf(r.body()));
    return r.body().get("uid").asText();
  }

  private long version(String uid) throws Exception {
    return send("GET", "/api/securities/" + uid, "").body().get("version").asLong();
  }

  private Reply put(String uid, long version, String body) throws Exception {
    return send("PUT", "/api/securities/" + uid + "?version=" + version, body);
  }

  private Reply delete(String uid, long version) throws Exception {
    return send("DELETE", "/api/securities/" + uid + "?version=" + version, "");
  }

  private void price(String uid) throws SQLException {
    exec(
        "insert into security_price(security_id, as_of, price_e10, source)"
            + " values (?, '2024-01-01', 100, 'manual')",
        id("security", uid));
  }

  @Test
  void createMakesASecurityWithDefaultsAndListsIt() throws Exception {
    Reply r =
        send(
            "POST",
            "/api/securities",
            "{\"name\":\"  CANARY_CO  \",\"kind\":\"etf\",\"currencyCode\":\"AUD\","
                + "\"symbol\":\"CNRY\",\"exchange\":\"CANARY_X\",\"maturityOn\":\"2030-05-06\","
                + "\"notes\":\"CANARY_NOTE\"}");
    assertEquals(201, r.status());
    assertEquals("CANARY_CO", r.body().get("name").asText());
    assertEquals("etf", r.body().get("kind").asText());
    assertFalse(r.body().get("hidden").asBoolean());
    assertFalse(r.body().get("closed").asBoolean());
    assertFalse(r.body().get("currencyLocked").asBoolean());
    assertFalse(r.body().get("hasHistory").asBoolean());
    assertEquals("2030-05-06", r.body().get("maturityOn").asText());
    Reply list = send("GET", "/api/securities", "");
    assertEquals(1, list.body().get("securities").size());
    assertEquals("CANARY_NOTE", list.body().get("securities").get(0).get("notes").asText());
  }

  @Test
  void createRefusesBadInput() throws Exception {
    assertEquals(
        "BAD_REQUEST", send("POST", "/api/securities", body("", "share", "AUD", "")).code());
    assertEquals(
        "BAD_REQUEST", send("POST", "/api/securities", body("CANARY", "gold", "AUD", "")).code());
    assertEquals(
        "BAD_REQUEST",
        send("POST", "/api/securities", body("CANARY", "share", "AUD", ",\"maturityOn\":\"x\""))
            .code());
    Reply r = send("POST", "/api/securities", body("CANARY", "share", "XXX", ""));
    assertEquals(400, r.status());
    assertEquals("UNKNOWN_REFERENCE", r.code());
    assertEquals("currencyCode", r.param("field"));
  }

  @Test
  void updateReplacesFieldsAndMovesTheVersion() throws Exception {
    String uid = created("CANARY_A");
    long v = version(uid);
    Reply r =
        put(
            uid,
            v,
            body("CANARY_B", "managed_fund", "AUD", ",\"symbol\":\"CB\",\"notes\":\"CANARY_N\"")
                .replace("\"taxExempt\":false", "\"taxExempt\":true"));
    assertEquals(200, r.status(), String.valueOf(r.body()));
    assertEquals("CANARY_B", r.body().get("name").asText());
    assertTrue(r.body().get("taxExempt").asBoolean());
    assertTrue(r.body().get("version").asLong() > v);
    // A second editor holding the old version is refused.
    assertEquals("STALE", put(uid, v, body("CANARY_C", "share", "AUD", "")).code());
    // A field left out is cleared.
    Reply cleared = put(uid, version(uid), body("CANARY_B", "share", "AUD", ""));
    assertTrue(cleared.body().get("symbol").isNull());
    assertTrue(cleared.body().get("notes").isNull());
    assertEquals(404, put(Uid.next(), 1, body("CANARY", "share", "AUD", "")).status());
  }

  @Test
  void flagsLeftOutAreFalse() throws Exception {
    String uid = created("CANARY_A");
    put(
        uid,
        version(uid),
        body("CANARY_A", "share", "AUD", "").replace("\"hidden\":false", "\"hidden\":true"));
    Reply r =
        put(
            uid,
            version(uid),
            "{\"name\":\"CANARY_A\",\"kind\":\"share\",\"currencyCode\":\"AUD\"}");
    assertEquals(200, r.status(), String.valueOf(r.body()));
    assertFalse(r.body().get("hidden").asBoolean());
    assertFalse(r.body().get("closed").asBoolean());
    assertFalse(r.body().get("taxExempt").asBoolean());
  }

  @Test
  void hideAndCloseAreEdits() throws Exception {
    String uid = created("CANARY_A");
    Reply r =
        put(
            uid,
            version(uid),
            body("CANARY_A", "share", "AUD", "")
                .replace("\"hidden\":false", "\"hidden\":true")
                .replace("\"closed\":false", "\"closed\":true"));
    assertEquals(200, r.status());
    assertTrue(r.body().get("hidden").asBoolean());
    assertTrue(r.body().get("closed").asBoolean());
  }

  @Test
  void currencyChangesUntilThereIsAPrice() throws Exception {
    String uid = created("CANARY_A");
    Reply ok = put(uid, version(uid), body("CANARY_A", "share", "NZD", ""));
    assertEquals(200, ok.status());
    assertEquals("NZD", ok.body().get("currencyCode").asText());
    price(uid);
    assertTrue(send("GET", "/api/securities/" + uid, "").body().get("currencyLocked").asBoolean());
    Reply locked = put(uid, version(uid), body("CANARY_A", "share", "AUD", ""));
    assertEquals(400, locked.status());
    assertEquals("SECURITY_CURRENCY_LOCKED", locked.code());
    // The same currency still saves.
    assertEquals(200, put(uid, version(uid), body("CANARY_Z", "share", "NZD", "")).status());
  }

  @Test
  void currencyIsLockedByATransaction() throws Exception {
    String uid = created("CANARY_A");
    String acct = Uid.next();
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
            + " is_favourite, include_in_forecast, sort_order)"
            + " values (?, 'CANARY_ACC', 'investment', 'AUD', '2000-01-01', 0, 0, 0, 0)",
        acct);
    String txn = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, '2024-01-01', 'investment', 0, 'cleared', 0)",
        txn,
        id("account", acct));
    exec(
        "insert into investment_txn(txn_id, security_id, activity, quantity_e8, total_cents)"
            + " values (?, ?, 'buy', 100000000, 1000)",
        id("txn", txn),
        id("security", uid));
    Reply locked = put(uid, version(uid), body("CANARY_A", "share", "NZD", ""));
    assertEquals("SECURITY_CURRENCY_LOCKED", locked.code());
    Reply del = delete(uid, version(uid));
    assertEquals(409, del.status());
    assertEquals("SECURITY_IN_USE", del.code());
  }

  @Test
  void deleteRemovesOnlyASecurityWithNoHistory() throws Exception {
    String free = created("CANARY_FREE");
    assertEquals(409, delete(free, version(free) - 1).status());
    assertEquals(204, delete(free, version(free)).status());
    assertEquals(404, send("GET", "/api/securities/" + free, "").status());

    String priced = created("CANARY_PRICED");
    price(priced);
    Reply r = delete(priced, version(priced));
    assertEquals(409, r.status());
    assertEquals("SECURITY_IN_USE", r.code());

    String split = created("CANARY_SPLIT");
    exec(
        "insert into security_split(uid, security_id, effective_on, new_units, old_units)"
            + " values (?, ?, '2024-01-01', 2, 1)",
        Uid.next(),
        id("security", split));
    assertEquals("SECURITY_IN_USE", delete(split, version(split)).code());
    assertTrue(send("GET", "/api/securities/" + split, "").body().get("hasHistory").asBoolean());
  }

  @Test
  void aWriteWithoutAVersionIsRefused() throws Exception {
    String uid = created("CANARY_A");
    assertEquals(
        "BAD_REQUEST",
        send("PUT", "/api/securities/" + uid, body("CANARY_A", "share", "AUD", "")).code());
    assertEquals("BAD_REQUEST", send("DELETE", "/api/securities/" + uid, "").code());
  }
}
