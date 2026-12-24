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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The account list and detail endpoints over a seeded book. Synthetic data, canary strings. */
class AccountsApiTest {

  private static final String SECRET_CANARY = "CANARY_FULL_NUMBER_0042";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private Book book;
  private Connection conn;
  private WindowTracker tracker;
  private Javalin app;

  /** 23:59 on 2030-12-31 at UTC+10: the last minute of a year, on the server's own calendar. */
  private final MovableClock clock = new MovableClock(Instant.parse("2030-12-31T13:59:00Z"));

  private static final class MovableClock extends Clock {
    private volatile Instant now;

    MovableClock(Instant now) {
      this.now = now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.ofHours(10);
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now, zone);
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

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
    app = SignedInServer.create(c, log, tracker, null, book, clock, null);
    app.start(c.host(), c.port());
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

  private String group(String name, int sort) throws SQLException {
    String uid = Uid.next();
    exec("insert into account_group(uid, name, sort_order) values (?, ?, ?)", uid, name, sort);
    return uid;
  }

  private String account(String name, String kind, Long groupId, String closedOn, int sort)
      throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    String uid = Uid.next();
    exec(
        "insert into account(uid, name, kind, account_group_id, currency_code, opened_on, closed_on,"
            + " is_value_only, is_favourite, include_in_forecast, sort_order)"
            + " values (?, ?, ?, ?, 'AUD', '2020-01-01', ?, 0, 0, 1, ?)",
        uid,
        name,
        kind,
        groupId,
        closedOn,
        sort);
    return uid;
  }

  private void txn(String accountUid, long cents, String cleared, int isVoid) throws SQLException {
    txnOn(accountUid, "2024-01-01", cents, cleared, isVoid);
  }

  private void txnOn(String accountUid, String date, long cents, String cleared, int isVoid)
      throws SQLException {
    long accountId = id("account", accountUid);
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, ?, 'standard', ?, ?, ?)",
        Uid.next(),
        accountId,
        date,
        cents,
        cleared,
        isVoid);
  }

  private JsonNode get(String path, int expectedStatus) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode());
    assertFalse(r.body().contains(SECRET_CANARY));
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary :
        new String[] {
          SECRET_CANARY, "CANARY_CARD", "CANARY_NOTE", "CANARY_BANK", "CANARY_CHEQUE", "CANARY_OLD"
        }) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
    return json.readTree(r.body());
  }

  @Test
  void listGivesGroupsAndAccountsWithBalancesSummedFromCents() throws Exception {
    String g = group("CANARY_GROUP_B", 2);
    group("CANARY_GROUP_A", 1);
    String cheque = account("CANARY_CHEQUE", "bank", id("account_group", g), null, 1);
    String old = account("CANARY_OLD", "bank", id("account_group", g), "2023-06-30", 2);
    String loose = account("CANARY_LOOSE", "cash", null, null, 3);
    String empty = account("CANARY_EMPTY", "bank", null, null, 4);

    // Cleared 100.05, reconciled 40.00, uncleared -25.50, void ignored.
    txn(cheque, 4_000, "reconciled", 0);
    txn(cheque, 6_005, "cleared", 0);
    txn(cheque, -2_550, "uncleared", 0);
    txn(cheque, 999_999, "reconciled", 1);
    // Larger than an int, and than a double can hold exactly when summed with the next one.
    txn(old, 9_007_199_254_740_993L, "cleared", 0);
    txn(old, 1, "cleared", 0);
    txn(loose, -700, "uncleared", 0);

    JsonNode body = get("/api/accounts", 200);

    assertEquals(2, body.get("groups").size());
    assertEquals("CANARY_GROUP_A", body.get("groups").get(0).get("name").asText());
    assertEquals(g, body.get("groups").get(1).get("uid").asText());

    JsonNode accounts = body.get("accounts");
    assertEquals(4, accounts.size());
    JsonNode a0 = accounts.get(0);
    assertEquals(cheque, a0.get("uid").asText());
    assertEquals("bank", a0.get("kind").asText());
    assertEquals(g, a0.get("groupUid").asText());
    assertEquals("AUD", a0.get("currency").asText());
    assertEquals(7_455, a0.get("balanceCents").asLong());
    assertEquals(10_005, a0.get("clearedBalanceCents").asLong());
    assertFalse(a0.get("closed").asBoolean());
    assertTrue(a0.get("closedOn").isNull());

    JsonNode a1 = accounts.get(1);
    assertEquals(old, a1.get("uid").asText());
    assertEquals(9_007_199_254_740_994L, a1.get("balanceCents").asLong());
    assertTrue(a1.get("closed").asBoolean());
    assertEquals("2023-06-30", a1.get("closedOn").asText());

    JsonNode a2 = accounts.get(2);
    assertEquals(loose, a2.get("uid").asText());
    assertTrue(a2.get("groupUid").isNull());
    assertEquals(-700, a2.get("balanceCents").asLong());
    assertEquals(0, a2.get("clearedBalanceCents").asLong());

    assertEquals(empty, accounts.get(3).get("uid").asText());
    assertEquals(0, accounts.get(3).get("balanceCents").asLong());
  }

  @Test
  void balanceIsAsAtTodayAndAvailableAddsFutureTransactionsLeavingOutVoidOnes() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank", null, null, 1);
    String later = account("CANARY_LATER", "bank", null, null, 2);
    String empty = account("CANARY_EMPTY", "bank", null, null, 3);
    txnOn(cheque, "2030-12-30", 10_001, "cleared", 0);
    txnOn(cheque, "2030-12-31", -2, "uncleared", 0); // today counts
    txnOn(cheque, "2031-01-01", -30_000, "cleared", 0); // tomorrow
    txnOn(cheque, "2999-12-31", 5, "uncleared", 0);
    txnOn(cheque, "2030-12-31", 777_777, "cleared", 1); // void
    txnOn(cheque, "2031-01-01", 888_888, "cleared", 1); // void
    txnOn(later, "2031-02-28", -1, "uncleared", 0);

    JsonNode accounts = get("/api/accounts", 200).get("accounts");

    assertFigures(accounts.get(0), 9_999, -19_996);
    assertEquals(-19_999, accounts.get(0).get("clearedBalanceCents").asLong());
    assertFigures(accounts.get(1), 0, -1);
    assertEquals(empty, accounts.get(2).get("uid").asText());
    assertFigures(accounts.get(2), 0, 0);
    for (JsonNode a : accounts) {
      assertTrue(a.has("availableValueCents") && a.get("availableValueCents").isNull());
    }
    assertFigures(get("/api/accounts/" + cheque, 200), 9_999, -19_996);
    assertFigures(get("/api/accounts/" + later, 200), 0, -1);
  }

  @Test
  void aTransactionDatedTomorrowJoinsTheBalanceAfterMidnightWithoutARestart() throws Exception {
    String cheque = account("CANARY_CHEQUE", "bank", null, null, 1);
    txnOn(cheque, "2030-12-31", 100, "cleared", 0);
    txnOn(cheque, "2031-01-01", 23, "cleared", 0);
    assertFigures(get("/api/accounts", 200).get("accounts").get(0), 100, 123);

    clock.now = Instant.parse("2030-12-31T14:00:00Z"); // midnight at UTC+10

    assertFigures(get("/api/accounts", 200).get("accounts").get(0), 123, 123);
    assertFigures(get("/api/accounts/" + cheque, 200), 123, 123);
  }

  private static void assertFigures(JsonNode account, long balance, long available) {
    assertEquals(balance, account.path("balanceCents").asLong(), "balanceCents");
    assertTrue(account.has("availableCents"), "availableCents is given");
    assertEquals(available, account.get("availableCents").asLong(), "availableCents");
  }

  @Test
  void listOfAnEmptyBookIsEmpty() throws Exception {
    JsonNode body = get("/api/accounts", 200);
    assertEquals(0, body.get("groups").size());
    assertEquals(0, body.get("accounts").size());
  }

  @Test
  void detailGivesInstitutionAndLastFourButNeverTheFullNumber() throws Exception {
    exec("insert into institution(uid, name) values (?, 'CANARY_BANK')", Uid.next());
    String uid = account("CANARY_CARD", "credit_card", null, null, 1);
    exec(
        "update account set institution_id = (select id from institution),"
            + " account_number_last4 = '0042', account_number_secret = ?,"
            + " credit_limit_cents = 500000, minimum_payment_cents = 2500, payment_due_day = -1,"
            + " notes = 'CANARY_NOTE' where uid = ?",
        SECRET_CANARY.getBytes(StandardCharsets.UTF_8),
        uid);
    txn(uid, -12_345, "reconciled", 0);
    txn(uid, -100, "cleared", 0);
    txn(uid, -5, "uncleared", 0);

    JsonNode d = get("/api/accounts/" + uid, 200);

    assertEquals(uid, d.get("uid").asText());
    assertEquals("CANARY_CARD", d.get("name").asText());
    assertEquals("credit_card", d.get("kind").asText());
    assertEquals("CANARY_BANK", d.get("institutionName").asText());
    assertFalse(d.get("institutionUid").isNull());
    assertEquals("0042", d.get("accountNumberLast4").asText());
    assertEquals(-12_450, d.get("balanceCents").asLong());
    assertEquals(-12_445, d.get("clearedBalanceCents").asLong());
    assertEquals(-12_345, d.get("reconciledBalanceCents").asLong());
    assertEquals(500_000, d.get("creditLimitCents").asLong());
    assertEquals(2_500, d.get("minimumPaymentCents").asLong());
    assertEquals(-1, d.get("paymentDueDay").asLong());
    assertEquals("2020-01-01", d.get("openedOn").asText());
    assertEquals("CANARY_NOTE", d.get("notes").asText());
    d.fieldNames()
        .forEachRemaining(n -> assertFalse(n.toLowerCase().contains("secret"), "field " + n));
  }

  @Test
  void detailOfAnAccountWithNothingOptionalHasNulls() throws Exception {
    String uid = account("CANARY_PLAIN", "bank", null, null, 1);

    JsonNode d = get("/api/accounts/" + uid, 200);

    assertTrue(d.get("institutionUid").isNull());
    assertTrue(d.get("institutionName").isNull());
    assertTrue(d.get("accountNumberLast4").isNull());
    assertTrue(d.get("creditLimitCents").isNull());
    assertEquals(0, d.get("balanceCents").asLong());
  }

  @Test
  void unknownUidIsNotFoundWithAnErrorCode() throws Exception {
    JsonNode e = get("/api/accounts/" + Uid.next(), 404);
    assertEquals("NOT_FOUND", e.get("code").asText());
    JsonNode bad = get("/api/accounts/not-a-uid", 404);
    assertEquals("NOT_FOUND", bad.get("code").asText());
  }

  @Test
  void theOpenApiDescriptionListsBothRoutes() throws Exception {
    JsonNode spec = get("/api/openapi.json", 200);
    assertTrue(spec.get("paths").has("/api/accounts"));
    assertTrue(spec.get("paths").has("/api/accounts/{uid}"));
  }
}
