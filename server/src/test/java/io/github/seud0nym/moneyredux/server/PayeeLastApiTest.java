package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

/**
 * GET /api/payees/{uid}/last?account=: the payee's most recent standard, non-void transaction in
 * one account, for pre-filling a new entry. Synthetic data, canary strings.
 */
class PayeeLastApiTest {

  private static final String[] CANARIES = {
    "CANARY_PAYEE",
    "CANARY_MEMO",
    "CANARY_NUMBER",
    "CANARY_CHEQUE",
    "CANARY_SAVINGS",
    "CANARY_SHARES",
    "CANARY_BILLS"
  };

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
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    conn.close();
    book.close();
  }

  // ---- seeding helpers -------------------------------------------------------------------------

  private void exec(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private long num(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "no row for: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private long id(String table, String uid) throws SQLException {
    return num("select id from " + table + " where uid = ?", uid);
  }

  private String account(String name, String kind) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    String uid = Uid.next();
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
            + " is_favourite, include_in_forecast, sort_order)"
            + " values (?, ?, ?, 'AUD', '2000-01-01', 0, 0, 1, 0)",
        uid,
        name,
        kind);
    return uid;
  }

  private String payee(String name) throws SQLException {
    String uid = Uid.next();
    exec("insert into payee(uid, name) values (?, ?)", uid, name);
    return uid;
  }

  private String category(String name) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into category(uid, parent_id, depth, kind, name) values (?, null, 0, 'expense', ?)",
        uid,
        name);
    return uid;
  }

  /** One standard transaction with a single split of the same amount; void when asked. */
  private String txn(
      String accountUid, String payeeUid, String date, String kind, long cents, boolean voided)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, payee_id, amount_cents, cleared_state,"
            + " is_void) values (?, ?, ?, ?, ?, ?, 'cleared', ?)",
        uid,
        id("account", accountUid),
        date,
        kind,
        payeeUid == null ? null : id("payee", payeeUid),
        cents,
        voided ? 1 : 0);
    return uid;
  }

  private String txn(String accountUid, String payeeUid, String date, long cents)
      throws SQLException {
    String uid = txn(accountUid, payeeUid, date, "standard", cents, false);
    split(uid, cents, null);
    return uid;
  }

  private String split(String txnUid, long cents, String categoryUid) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, 0, ?, ?)",
        uid,
        id("txn", txnUid),
        cents,
        categoryUid == null ? null : id("category", categoryUid));
    return uid;
  }

  // ---- HTTP helpers ----------------------------------------------------------------------------

  private record Resp(int status, JsonNode body) {}

  private Resp get(String path) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
    JsonNode parsed = r.body() == null || r.body().isEmpty() ? null : json.readTree(r.body());
    return new Resp(r.statusCode(), parsed);
  }

  private JsonNode last(String payeeUid, String accountUid) throws Exception {
    Resp r = get("/api/payees/" + payeeUid + "/last?account=" + accountUid);
    assertEquals(200, r.status(), String.valueOf(r.body()));
    assertNotNull(r.body().get("transaction"), "transaction key present");
    return r.body().get("transaction");
  }

  private static void assertError(Resp r, int status, String code, String field) {
    assertEquals(status, r.status(), String.valueOf(r.body()));
    assertEquals(code, r.body().get("code").asText());
    if (field != null) {
      assertEquals(field, r.body().get("params").get("field").asText());
    }
  }

  // ---- A. which transaction ---------------------------------------------------------------------

  @Test
  void answersTheLatestTransactionOfThePayeeInThatAccountInFullDetail() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String bills = category("CANARY_BILLS");
    txn(a, p, "2024-01-15", -100);
    String newest = txn(a, p, "2024-02-29", "standard", -2_500, false);
    split(newest, -2_500, bills);
    exec("update txn set memo = 'CANARY_MEMO', number = 'CANARY_NUMBER' where uid = ?", newest);

    JsonNode t = last(p, a);

    assertEquals(newest, t.get("uid").asText());
    assertEquals(a, t.get("accountUid").asText());
    assertEquals("2024-02-29", t.get("postedOn").asText());
    assertEquals("standard", t.get("kind").asText());
    assertEquals("CANARY_NUMBER", t.get("number").asText());
    assertEquals(p, t.get("payeeUid").asText());
    assertEquals("CANARY_MEMO", t.get("memo").asText());
    assertEquals(-2_500, t.get("amountCents").asLong());
    assertEquals("cleared", t.get("clearedState").asText());
    assertFalse(t.get("voided").asBoolean());
    assertFalse(t.get("imported").asBoolean());
    assertEquals(1, t.get("splits").size());
    assertEquals(bills, t.get("splits").get(0).get("categoryUid").asText());
    assertEquals(-2_500, t.get("splits").get(0).get("amountCents").asLong());
  }

  @Test
  void theSameDayTieGoesToTheTransactionEnteredLast() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    txn(a, p, "2024-03-01", -100);
    String enteredLast = txn(a, p, "2024-03-01", -200);

    assertEquals(enteredLast, last(p, a).get("uid").asText());
  }

  @Test
  void aLaterDateWinsEvenWhenItWasEnteredEarlier() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String later = txn(a, p, "2025-01-01", -100);
    txn(a, p, "2024-12-31", -200);

    assertEquals(later, last(p, a).get("uid").asText());
  }

  @Test
  void onlyTheRequestedAccountIsConsidered() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String inA = txn(a, p, "2024-01-01", -100);
    txn(b, p, "2024-06-01", -999);

    assertEquals(inA, last(p, a).get("uid").asText());
  }

  @Test
  void otherPayeesTransactionsAreIgnored() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String other = payee("CANARY_PAYEE_OTHER");
    String mine = txn(a, p, "2024-01-01", -100);
    txn(a, other, "2024-06-01", -999);

    assertEquals(mine, last(p, a).get("uid").asText());
  }

  @Test
  void voidTransactionsAreSkippedInFavourOfAnOlderOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String older = txn(a, p, "2024-01-01", -100);
    String voided = txn(a, p, "2024-06-01", "standard", 0, true);
    split(voided, 0, null);

    assertEquals(older, last(p, a).get("uid").asText());
  }

  @Test
  void nonStandardKindsAreSkipped() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String standard = txn(a, p, "2024-01-01", -100);
    for (String kind : new String[] {"opening", "valuation", "investment"}) {
      String t = txn(a, p, "2024-06-01", kind, 500, false);
      split(t, 500, null);
    }

    assertEquals(standard, last(p, a).get("uid").asText());
  }

  @Test
  void investmentCashLegsAreSkipped() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String shares = account("CANARY_SHARES", "investment");
    String p = payee("CANARY_PAYEE");
    String plain = txn(bank, p, "2024-01-01", -100);
    String invTxn = txn(shares, null, "2024-06-30", "investment", 0, false);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', 4200)",
        id("txn", invTxn));
    String cash = txn(bank, p, "2024-06-30", "standard", 4_200, false);
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, 0, 4200, ?)",
        Uid.next(),
        id("txn", cash),
        id("txn", invTxn));

    assertEquals(plain, last(p, bank).get("uid").asText());
  }

  @Test
  void transactionIsNullWhenThePayeeHasNoneAtAll() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");

    assertTrue(last(p, a).isNull());
  }

  @Test
  void transactionIsNullWhenThePayeeOnlyHasTransactionsInOtherAccounts() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    txn(b, p, "2024-01-01", -100);

    assertTrue(last(p, a).isNull());
  }

  @Test
  void transactionIsNullWhenTheOnlyOnesAreVoid() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String v = txn(a, p, "2024-01-01", "standard", -100, true);
    split(v, -100, null);

    assertTrue(last(p, a).isNull());
  }

  // ---- B and C. errors --------------------------------------------------------------------------

  @Test
  void anUnknownPayeeIsNotFound() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    assertError(get("/api/payees/" + Uid.next() + "/last?account=" + a), 404, "NOT_FOUND", null);
  }

  @Test
  void anUnknownAccountIsNotFound() throws Exception {
    String p = payee("CANARY_PAYEE");

    assertError(get("/api/payees/" + p + "/last?account=" + Uid.next()), 404, "NOT_FOUND", null);
  }

  @Test
  void aMissingOrBlankAccountParameterIsABadRequestNamingTheAccountField() throws Exception {
    String p = payee("CANARY_PAYEE");

    assertError(get("/api/payees/" + p + "/last"), 400, "BAD_REQUEST", "account");
    assertError(get("/api/payees/" + p + "/last?account="), 400, "BAD_REQUEST", "account");
    assertError(get("/api/payees/" + p + "/last?account=%20%20"), 400, "BAD_REQUEST", "account");
  }

  // ---- D. OpenAPI -------------------------------------------------------------------------------

  @Test
  void theOpenApiDescriptionListsTheRouteAndThePayeeLastSchema() throws Exception {
    JsonNode doc = get("/api/openapi.json").body();

    JsonNode route = doc.get("paths").get("/api/payees/{uid}/last");
    assertNotNull(route, "route listed");
    assertEquals("lastPayeeTransaction", route.get("get").get("operationId").asText());
    assertEquals("Payees", route.get("get").get("tags").get(0).asText());
    JsonNode schema = doc.get("components").get("schemas").get("PayeeLast");
    assertNotNull(schema, "PayeeLast schema");
    assertNotNull(schema.get("properties").get("transaction"), "transaction property");
  }
}
