package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Create, read, update and delete of transactions (POST /api/accounts/{uid}/transactions, GET, PUT
 * and DELETE /api/transactions/{uid}): splits, transfers kept consistent on both sides, validation
 * codes, atomicity, imported rows and the OpenAPI description. Synthetic data, canary strings.
 */
class TransactionsApiTest {

  private static final String[] CANARIES = {
    "CANARY_PAYEE",
    "CANARY_MEMO",
    "CANARY_NUMBER",
    "CANARY_BILLS",
    "CANARY_POWER",
    "CANARY_CHEQUE",
    "CANARY_SAVINGS",
    "CANARY_CARD",
    "CANARY_USD",
    "CANARY_SHARES",
    "CANARY_CLASS",
    "CANARY_VALUE",
    "CANARY_HOME",
    "CANARY_UTILITIES"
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

  private long id(String table, String uid) throws SQLException {
    return num("select id from " + table + " where uid = ?", uid);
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

  private String str(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "no row for: " + sql);
        return rs.getString(1);
      }
    }
  }

  private long txnCount() throws SQLException {
    return num("select count(*) from txn");
  }

  private long splitCount() throws SQLException {
    return num("select count(*) from txn_split");
  }

  private boolean txnExists(String uid) throws SQLException {
    return num("select count(*) from txn where uid = ?", uid) == 1;
  }

  private String account(String name, String kind) throws SQLException {
    return accountIn(name, kind, "AUD");
  }

  private String accountIn(String name, String kind, String currency) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values (?, 2, 0, 1)",
        currency);
    String uid = Uid.next();
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
            + " is_favourite, include_in_forecast, sort_order)"
            + " values (?, ?, ?, ?, '2000-01-01', 0, 0, 1, 0)",
        uid,
        name,
        kind,
        currency);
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

  private String txn(String accountUid, String date, String kind, long cents) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, ?, ?, ?, 'cleared', 0)",
        uid,
        id("account", accountUid),
        date,
        kind,
        cents);
    return uid;
  }

  private String split(String txnUid, int lineNo, long cents, String categoryUid)
      throws SQLException {
    String uid = Uid.next();
    Long categoryId = categoryUid == null ? null : id("category", categoryUid);
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        uid,
        id("txn", txnUid),
        lineNo,
        cents,
        categoryId);
    return uid;
  }

  /** Pairs two transfer splits, both sides inside one JDBC transaction (the key is deferred). */
  private void link(String splitA, String splitB) throws SQLException {
    long a = id("txn_split", splitA);
    long b = id("txn_split", splitB);
    conn.setAutoCommit(false);
    try {
      exec("update txn_split set transfer_split_id = ? where id = ?", b, a);
      exec("update txn_split set transfer_split_id = ? where id = ?", a, b);
      conn.commit();
    } catch (SQLException | RuntimeException e) {
      conn.rollback();
      throw e;
    } finally {
      conn.setAutoCommit(true);
    }
  }

  /** A seeded plain transfer: {txnA, splitA, txnB, splitB}; A has -cents, B has +cents. */
  private String[] seedTransfer(String a, String b, String date, long cents) throws SQLException {
    String ta = txn(a, date, "standard", -cents);
    String sa = split(ta, 0, -cents, null);
    String tb = txn(b, date, "standard", cents);
    String sb = split(tb, 0, cents, null);
    link(sa, sb);
    return new String[] {ta, sa, tb, sb};
  }

  // ---- HTTP helpers ----------------------------------------------------------------------------

  private record Resp(int status, JsonNode body) {}

  private void assertLogHasNoCanary() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
    // Also the canaries a test sends only once, such as a bad value (CANARY_NOT_JSON).
    assertFalse(logged.contains("CANARY"), "log must not contain a canary");
  }

  private Resp sendRaw(String method, String path, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (body == null) {
      b.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      b.header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertLogHasNoCanary();
    if (r.statusCode() >= 400) {
      // An error answer carries a code and field names only, never a value sent or stored.
      for (String canary : CANARIES) {
        assertFalse(r.body().contains(canary), "error body must not contain " + canary);
      }
      assertFalse(r.body().contains("CANARY"), "error body must not contain a canary");
    }
    JsonNode parsed = r.body() == null || r.body().isEmpty() ? null : json.readTree(r.body());
    return new Resp(r.statusCode(), parsed);
  }

  private Resp send(String method, String path, JsonNode body) throws Exception {
    return sendRaw(method, path, body == null ? null : json.writeValueAsString(body));
  }

  private JsonNode get(String path, int expectedStatus) throws Exception {
    Resp r = send("GET", path, null);
    assertEquals(expectedStatus, r.status(), "status of " + path);
    return r.body();
  }

  private Resp post(String accountUid, JsonNode body) throws Exception {
    return send("POST", "/api/accounts/" + accountUid + "/transactions", body);
  }

  /** The transaction's current version (its revision), or -1 when there is no such row. */
  private long currentVersion(String txnUid) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("select revision from txn where uid = ?")) {
      ps.setString(1, txnUid);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1;
      }
    }
  }

  /** PUT sending the version the database holds now (the common case in the older tests). */
  private Resp put(String txnUid, JsonNode body) throws Exception {
    return put(txnUid, currentVersion(txnUid), body);
  }

  private Resp put(String txnUid, long version, JsonNode body) throws Exception {
    return send("PUT", "/api/transactions/" + txnUid + "?version=" + version, body);
  }

  /** DELETE sending the version the database holds now. */
  private Resp delete(String txnUid) throws Exception {
    return delete(txnUid, currentVersion(txnUid));
  }

  private Resp delete(String txnUid, long version) throws Exception {
    return send("DELETE", "/api/transactions/" + txnUid + "?version=" + version, null);
  }

  /** POST that must answer 201; the book must stay consistent. */
  private JsonNode create(String accountUid, JsonNode body) throws Exception {
    Resp r = post(accountUid, body);
    assertEquals(201, r.status(), String.valueOf(r.body()));
    assertConsistent();
    return r.body();
  }

  /** PUT that must answer 200; the book must stay consistent. */
  private JsonNode update(String txnUid, JsonNode body) throws Exception {
    Resp r = put(txnUid, body);
    assertEquals(200, r.status(), String.valueOf(r.body()));
    assertConsistent();
    return r.body();
  }

  private JsonNode detail(String txnUid) throws Exception {
    return get("/api/transactions/" + txnUid, 200);
  }

  private void assertConsistent() throws SQLException {
    assertEquals(0, num("select count(*) from v_chk_split_totals"), "split totals");
    assertEquals(0, num("select count(*) from v_chk_transfers"), "transfer pairs");
  }

  /** The error body has the code and, when field is not null, exactly one param: the field. */
  private static void assertError(Resp r, int status, String code, String field) {
    assertEquals(status, r.status(), String.valueOf(r.body()));
    assertEquals(code, r.body().get("code").asText());
    JsonNode params = r.body().get("params");
    if (field == null) {
      assertTrue(params == null || params.size() == 0, "no params expected: " + params);
    } else {
      assertEquals(1, params.size(), "only the field param expected: " + params);
      assertEquals(field, params.get("field").asText());
    }
  }

  private static ObjectNode line(long cents) {
    return new ObjectMapper().createObjectNode().put("amountCents", cents);
  }

  private static ObjectNode line(long cents, String categoryUid) {
    return line(cents).put("categoryUid", categoryUid);
  }

  private static ObjectNode transfer(long cents, String accountUid) {
    return line(cents).put("transferAccountUid", accountUid);
  }

  private ObjectNode body(String date, long cents, ObjectNode... lines) {
    return body("AUD", date, cents, lines);
  }

  /** Body for a transaction in an account of this currency. */
  private ObjectNode body(String currency, String date, long cents, ObjectNode... lines) {
    ObjectNode n =
        json.createObjectNode()
            .put("postedOn", date)
            .put("amountCents", cents)
            .put("currencyCode", currency);
    ArrayNode splits = n.putArray("splits");
    for (ObjectNode l : lines) {
      splits.add(l);
    }
    return n;
  }

  /** Body for a single-line transaction. */
  private ObjectNode simple(String date, long cents) {
    return body(date, cents, line(cents));
  }

  // ---- transfer targets ------------------------------------------------------------------------

  private List<String> targets(String accountUid) throws Exception {
    JsonNode body = get("/api/accounts/" + accountUid + "/transfer-targets", 200);
    List<String> uids = new ArrayList<>();
    body.get("accountUids").forEach(n -> uids.add(n.asText()));
    return uids;
  }

  @Test
  void transferTargetsAreTheAccountsMoneyWentToTheLatestFirst() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String card = account("CANARY_CARD", "credit_card");
    String usd = accountIn("CANARY_USD", "bank", "USD");
    String shares = account("CANARY_SHARES", "bank");
    seedTransfer(a, savings, "2024-01-01", 100);
    seedTransfer(a, card, "2024-02-01", 100);
    seedTransfer(a, savings, "2024-03-01", 100);
    // Money received is not a transfer to the sender, and a void one does not count.
    seedTransfer(usd, a, "2024-04-01", 100);
    String[] voided = seedTransfer(a, shares, "2024-05-01", 100);
    exec("update txn set is_void = 1 where uid in (?, ?)", voided[0], voided[2]);

    assertEquals(List.of(savings, card), targets(a));
    assertEquals(List.of(a), targets(usd));
    assertEquals(List.of(), targets(card));
  }

  @Test
  void transferTargetsOfOneDayGoByTheLaterTransactionNotALaterEnteredOlderOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String savings = account("CANARY_SAVINGS", "bank");
    String card = account("CANARY_CARD", "credit_card");
    seedTransfer(a, savings, "2024-02-01", 100);
    seedTransfer(a, card, "2024-02-01", 100);
    // Entered last, so with the highest id, but dated before both.
    seedTransfer(a, savings, "2024-01-01", 100);

    assertEquals(List.of(card, savings), targets(a));
  }

  @Test
  void transferTargetsOfAnUnknownAccountAreNotFound() throws Exception {
    Resp r = send("GET", "/api/accounts/" + Uid.next() + "/transfer-targets", null);

    assertError(r, 404, "NOT_FOUND", null);
  }

  // ---- 1. create with splits -------------------------------------------------------------------

  @Test
  void createsATransactionWithOneSplitAndReturnsItsDetail() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String bills = category("CANARY_BILLS");
    ObjectNode in = body("2024-02-29", -1_500, line(-1_500, bills).put("memo", "CANARY_MEMO_LINE"));
    in.put("payeeUid", p).put("memo", "CANARY_MEMO").put("number", "CANARY_NUMBER");

    JsonNode t = create(a, in);

    assertNotNull(t.get("uid"));
    assertEquals(a, t.get("accountUid").asText());
    assertEquals("2024-02-29", t.get("postedOn").asText());
    assertEquals("standard", t.get("kind").asText());
    assertEquals("CANARY_NUMBER", t.get("number").asText());
    assertEquals(p, t.get("payeeUid").asText());
    assertEquals("CANARY_PAYEE", t.get("payeeName").asText());
    assertEquals("CANARY_MEMO", t.get("memo").asText());
    assertEquals(-1_500, t.get("amountCents").asLong());
    assertEquals("uncleared", t.get("clearedState").asText());
    assertFalse(t.get("voided").asBoolean());
    assertFalse(t.get("imported").asBoolean());
    assertEquals(1, t.get("splits").size());
    JsonNode s = t.get("splits").get(0);
    assertNotNull(s.get("uid"));
    assertEquals(-1_500, s.get("amountCents").asLong());
    assertEquals(bills, s.get("categoryUid").asText());
    assertEquals("CANARY_MEMO_LINE", s.get("memo").asText());
    assertTrue(s.get("transferAccountUid").isNull());
    assertTrue(s.get("transferTxnUid").isNull());
    assertTrue(s.get("transferAmountCents").isNull());
    assertFalse(s.get("investmentCash").asBoolean());

    assertEquals(1, txnCount());
    assertEquals(-1_500, num("select amount_cents from txn where uid = ?", t.get("uid").asText()));
    assertEquals(1, splitCount());
    assertEquals(0, num("select line_no from txn_split"));
    assertEquals(t, detail(t.get("uid").asText()));
  }

  @Test
  void createsSeveralSplitsInTheOrderGivenWithTheirCategories() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String bills = category("CANARY_BILLS");
    String power = category("CANARY_POWER");
    ObjectNode in =
        body("2024-03-01", -600, line(-100, bills), line(-300), line(-200, power), line(0));

    JsonNode t = create(a, in);

    JsonNode lines = t.get("splits");
    assertEquals(4, lines.size());
    long[] amounts = {-100, -300, -200, 0};
    for (int i = 0; i < 4; i++) {
      assertEquals(amounts[i], lines.get(i).get("amountCents").asLong(), "line " + i);
      assertEquals(
          i, num("select line_no from txn_split where uid = ?", lines.get(i).get("uid").asText()));
    }
    assertEquals(bills, lines.get(0).get("categoryUid").asText());
    assertTrue(lines.get(1).get("categoryUid").isNull());
    assertEquals(power, lines.get(2).get("categoryUid").asText());
    assertEquals(-600, t.get("amountCents").asLong());
  }

  @Test
  void createHonoursClearedStateVoidedAndAZeroAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    ObjectNode in = simple("2024-12-31", 0).put("clearedState", "cleared").put("voided", true);

    JsonNode t = create(a, in);

    assertEquals("cleared", t.get("clearedState").asText());
    assertTrue(t.get("voided").asBoolean());
    assertEquals(0, t.get("amountCents").asLong());
    assertEquals(1, num("select is_void from txn"));
  }

  @Test
  void splitsThatDoNotSumToTheAmountAreRejectedAndNothingIsWritten() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    assertError(post(a, body("2024-03-01", -1_000, line(-999))), 400, "SPLITS_DO_NOT_SUM", null);
    assertError(
        post(a, body("2024-03-01", -1_000, line(-500), line(-400), line(-99))),
        400,
        "SPLITS_DO_NOT_SUM",
        null);
    assertEquals(0, txnCount());
    assertEquals(0, splitCount());
  }

  @Test
  void anAmountBeyondWhatJavaScriptHoldsExactlyIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    long max = (1L << 53) - 1;

    for (long amount : new long[] {max + 1, -max - 1, Long.MAX_VALUE}) {
      Resp r = post(a, body("2024-03-01", amount, line(amount)));
      assertError(r, 400, "BAD_REQUEST", "splits[0].amountCents");
      assertError(post(a, body("2024-03-01", amount, line(5))), 400, "BAD_REQUEST", "amountCents");
    }
    assertEquals(0, txnCount());
    assertEquals(max, create(a, simple("2024-03-01", max)).get("amountCents").asLong());
  }

  @Test
  void aCreatedTransactionShowsInTheRegisterWithItsRunningBalance() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    split(txn(a, "2024-01-01", "opening", 100_000), 0, 100_000, null);
    JsonNode t = create(a, simple("2024-01-02", -2_550));

    JsonNode page = get("/api/accounts/" + a + "/register", 200);

    assertEquals(2, page.get("rows").size());
    JsonNode row = page.get("rows").get(1);
    assertEquals(t.get("uid").asText(), row.get("uid").asText());
    assertEquals(-2_550, row.get("amountCents").asLong());
    assertEquals(97_450, row.get("runningBalanceCents").asLong());
  }

  // ---- 1b. update with splits ------------------------------------------------------------------

  @Test
  void putReplacesTheEditableFieldsAndKeepsKindAndAccount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String uid = create(a, simple("2024-01-31", -100)).get("uid").asText();
    ObjectNode in = simple("2024-02-01", -250);
    in.put("payeeUid", p).put("memo", "CANARY_MEMO").put("number", "CANARY_NUMBER");
    in.put("clearedState", "cleared").put("voided", true);

    JsonNode t = update(uid, in);

    assertEquals(uid, t.get("uid").asText());
    assertEquals(a, t.get("accountUid").asText());
    assertEquals("standard", t.get("kind").asText());
    assertEquals("2024-02-01", t.get("postedOn").asText());
    assertEquals(p, t.get("payeeUid").asText());
    assertEquals("CANARY_MEMO", t.get("memo").asText());
    assertEquals("CANARY_NUMBER", t.get("number").asText());
    assertEquals(-250, t.get("amountCents").asLong());
    assertEquals("cleared", t.get("clearedState").asText());
    assertTrue(t.get("voided").asBoolean());
    assertEquals(t, detail(uid));
    assertEquals(1, txnCount());
  }

  @Test
  void putKeepsSplitsNamedByUidAndDropsTheOthersAndAddsNewLines() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String bills = category("CANARY_BILLS");
    JsonNode created =
        create(a, body("2024-03-01", -600, line(-100), line(-200), line(-300, bills)));
    String uid = created.get("uid").asText();
    String keep0 = created.get("splits").get(0).get("uid").asText();
    String drop1 = created.get("splits").get(1).get("uid").asText();
    String keep2 = created.get("splits").get(2).get("uid").asText();
    long keep0Id = id("txn_split", keep0);
    long keep2Id = id("txn_split", keep2);
    // New order: the third line first, the first line second, then a brand new line.
    ObjectNode in =
        body(
            "2024-03-01",
            -450,
            line(-250, bills).put("uid", keep2),
            line(-150).put("uid", keep0),
            line(-50));

    JsonNode t = update(uid, in);

    JsonNode lines = t.get("splits");
    assertEquals(3, lines.size());
    assertEquals(keep2, lines.get(0).get("uid").asText());
    assertEquals(keep0, lines.get(1).get("uid").asText());
    assertNotEquals(drop1, lines.get(2).get("uid").asText());
    assertEquals(keep2Id, id("txn_split", keep2));
    assertEquals(keep0Id, id("txn_split", keep0));
    assertEquals(0, num("select count(*) from txn_split where uid = ?", drop1));
    assertEquals(1, num("select count(*) from deleted_row where row_key = ?", drop1));
    assertEquals(-250, num("select amount_cents from txn_split where uid = ?", keep2));
    assertEquals(0, num("select line_no from txn_split where uid = ?", keep2));
    assertEquals(1, num("select line_no from txn_split where uid = ?", keep0));
    assertEquals(3, splitCount());
  }

  @Test
  void putWithoutSplitUidsReplacesEveryLine() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100), line(-200)));
    String uid = created.get("uid").asText();
    String old0 = created.get("splits").get(0).get("uid").asText();
    String old1 = created.get("splits").get(1).get("uid").asText();

    JsonNode t = update(uid, body("2024-03-01", -300, line(-300)));

    assertEquals(1, t.get("splits").size());
    String fresh = t.get("splits").get(0).get("uid").asText();
    assertNotEquals(old0, fresh);
    assertNotEquals(old1, fresh);
    assertEquals(0, num("select count(*) from txn_split where uid in (?, ?)", old0, old1));
    assertEquals(1, splitCount());
  }

  @Test
  void putKeepsTheClassificationOfAKeptSplitAndDropsThatOfARemovedOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100), line(-200)));
    String uid = created.get("uid").asText();
    String kept = created.get("splits").get(0).get("uid").asText();
    String removed = created.get("splits").get(1).get("uid").asText();
    String cls = Uid.next();
    String val = Uid.next();
    exec("insert into classification(uid, name) values (?, 'CANARY_CLASS')", cls);
    exec(
        "insert into classification_value(uid, classification_id, name)"
            + " values (?, (select id from classification where uid = ?), 'CANARY_VALUE')",
        val,
        cls);
    for (String s : new String[] {kept, removed}) {
      exec(
          "insert into split_classification(split_id, classification_id, value_id)"
              + " select s.id, c.id, v.id from txn_split s, classification c,"
              + " classification_value v where s.uid = ? and c.uid = ? and v.uid = ?",
          s,
          cls,
          val);
    }

    update(uid, body("2024-03-01", -400, line(-400).put("uid", kept)));

    assertEquals(
        1,
        num(
            "select count(*) from split_classification sc join txn_split s on s.id = sc.split_id"
                + " where s.uid = ?",
            kept));
    assertEquals(1, num("select count(*) from split_classification"));
  }

  @Test
  void putUnclearedClearsTheStatementLink() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid =
        create(a, simple("2024-03-01", -100).put("clearedState", "cleared")).get("uid").asText();
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status) values (?, ?, '2024-03-31', 0, -100, 'done')",
        Uid.next(),
        id("account", a));
    exec("update txn set statement_id = (select id from statement) where uid = ?", uid);

    update(uid, simple("2024-03-01", -100).put("clearedState", "uncleared"));

    assertEquals(
        0, num("select count(*) from txn where uid = ? and statement_id is not null", uid));
    assertEquals("uncleared", str("select cleared_state from txn where uid = ?", uid));
  }

  @Test
  void aSplitUidOfAnotherTransactionOrUsedTwiceOrGivenOnPostIsABadRequest() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode one = create(a, simple("2024-03-01", -100));
    JsonNode two = create(a, simple("2024-03-02", -200));
    String uidOne = one.get("uid").asText();
    String foreign = two.get("splits").get(0).get("uid").asText();
    String own = one.get("splits").get(0).get("uid").asText();

    assertError(
        put(uidOne, body("2024-03-01", -100, line(-100).put("uid", foreign))),
        400,
        "BAD_REQUEST",
        "splits[0].uid");
    assertError(
        put(
            uidOne,
            body("2024-03-01", -200, line(-100).put("uid", own), line(-100).put("uid", own))),
        400,
        "BAD_REQUEST",
        "splits[1].uid");
    assertError(
        put(uidOne, body("2024-03-01", -100, line(-100).put("uid", Uid.next()))),
        400,
        "BAD_REQUEST",
        "splits[0].uid");
    assertError(
        post(a, body("2024-03-01", -100, line(-100).put("uid", own))),
        400,
        "BAD_REQUEST",
        "splits[0].uid");
    assertEquals(2, txnCount());
    assertEquals(own, detail(uidOne).get("splits").get(0).get("uid").asText());
  }

  // ---- 2. transfers: both sides ----------------------------------------------------------------

  @Test
  void aTransferLineCreatesTheOtherSideWithTheNegatedAmountAndPointersBothWays() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    ObjectNode in = body("2024-03-01", -5_000, transfer(-5_000, b));
    in.put("payeeUid", p).put("memo", "CANARY_MEMO").put("clearedState", "cleared");

    JsonNode t = create(a, in);

    assertEquals(2, txnCount());
    JsonNode s = t.get("splits").get(0);
    assertEquals(b, s.get("transferAccountUid").asText());
    assertEquals(5_000, s.get("transferAmountCents").asLong());
    String otherUid = s.get("transferTxnUid").asText();
    JsonNode other = detail(otherUid);
    assertEquals(b, other.get("accountUid").asText());
    assertEquals("standard", other.get("kind").asText());
    assertEquals("2024-03-01", other.get("postedOn").asText());
    assertEquals(p, other.get("payeeUid").asText());
    assertEquals("CANARY_MEMO", other.get("memo").asText());
    assertEquals(5_000, other.get("amountCents").asLong());
    assertEquals("uncleared", other.get("clearedState").asText());
    assertEquals(1, other.get("splits").size());
    JsonNode os = other.get("splits").get(0);
    assertEquals(a, os.get("transferAccountUid").asText());
    assertEquals(t.get("uid").asText(), os.get("transferTxnUid").asText());
    assertEquals(-5_000, os.get("transferAmountCents").asLong());
    assertEquals(
        id("txn_split", os.get("uid").asText()),
        num("select transfer_split_id from txn_split where uid = ?", s.get("uid").asText()));
    assertEquals(
        id("txn_split", s.get("uid").asText()),
        num("select transfer_split_id from txn_split where uid = ?", os.get("uid").asText()));
  }

  @Test
  void aTransferOnAVoidedTransactionVoidsTheOtherSideToo() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");

    JsonNode t = create(a, body("2024-03-01", 700, transfer(700, b)).put("voided", true));

    String other = t.get("splits").get(0).get("transferTxnUid").asText();
    assertTrue(detail(other).get("voided").asBoolean());
  }

  @Test
  void aTransferBetweenCurrenciesNeedsAnOppositeSignedTransferAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String usd = accountIn("CANARY_USD", "bank", "USD");
    String field = "splits[0].transferAmountCents";

    assertError(
        post(a, body("2024-03-01", -5_000, transfer(-5_000, usd))), 400, "TRANSFER_AMOUNT", field);
    assertError(
        post(
            a,
            body(
                "2024-03-01",
                -5_000,
                transfer(-5_000, usd)
                    .put("transferAmountCents", -3_000)
                    .put("transferCurrencyCode", "USD"))),
        400,
        "TRANSFER_AMOUNT",
        field);
    assertError(
        post(
            a,
            body(
                "2024-03-01",
                -5_000,
                transfer(-5_000, usd)
                    .put("transferAmountCents", 0)
                    .put("transferCurrencyCode", "USD"))),
        400,
        "TRANSFER_AMOUNT",
        field);
    assertEquals(0, txnCount());

    JsonNode t =
        create(
            a,
            body(
                "2024-03-01",
                -5_000,
                transfer(-5_000, usd)
                    .put("transferAmountCents", 3_300)
                    .put("transferCurrencyCode", "USD")));
    JsonNode s = t.get("splits").get(0);
    assertEquals(3_300, s.get("transferAmountCents").asLong());
    assertEquals(3_300, detail(s.get("transferTxnUid").asText()).get("amountCents").asLong());
    assertEquals(-5_000, t.get("amountCents").asLong());
  }

  @Test
  void aZeroTransferBetweenCurrenciesWithAZeroTransferAmountIsAccepted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String usd = accountIn("CANARY_USD", "bank", "USD");

    JsonNode t =
        create(
            a,
            body(
                "2024-03-01",
                0,
                transfer(0, usd).put("transferAmountCents", 0).put("transferCurrencyCode", "USD")));

    String other = t.get("splits").get(0).get("transferTxnUid").asText();
    assertEquals(0, detail(other).get("amountCents").asLong());
  }

  @Test
  void anEntryMadeInACurrencyTheAccountIsNoLongerInIsRefusedAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    accountIn("CANARY_USD", "bank", "USD");
    ObjectNode entry = simple("2024-03-01", -100).put("newPayeeName", "CANARY_PAYEE");
    ObjectNode retried = withUid(entry.deepCopy(), Uid.next());

    // Another window changes the empty account's currency between the entry's start and its save.
    exec("update account set currency_code = 'USD' where uid = ?", a);

    for (ObjectNode in : List.of(entry, retried)) {
      assertCurrencyChanged(post(a, in), "currencyCode", "USD");
    }
    assertEquals(0, txnCount());
    assertEquals(0, num("select count(*) from payee"));

    create(a, body("USD", "2024-03-01", -100, line(-100)));
  }

  @Test
  void anEditMadeInAnotherCurrencyThanTheAccountsIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    accountIn("CANARY_USD", "bank", "USD");
    JsonNode t = create(a, simple("2024-03-01", -100));
    String uid = t.get("uid").asText();

    assertCurrencyChanged(
        put(uid, body("USD", "2024-03-01", -200, line(-200))), "currencyCode", "AUD");
    assertEquals(t, detail(uid));
  }

  @Test
  void aTransferAmountMadeInACurrencyTheOtherAccountIsNoLongerInIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String usd = accountIn("CANARY_USD", "bank", "USD");
    accountIn("CANARY_OTHER", "bank", "NZD");
    ObjectNode in =
        body(
            "2024-03-01",
            -5_000,
            transfer(-5_000, usd)
                .put("transferAmountCents", 3_300)
                .put("transferCurrencyCode", "USD"));

    // To a third currency, and to the entry's own.
    for (String now : new String[] {"NZD", "AUD"}) {
      exec("update account set currency_code = ? where uid = ?", now, usd);
      assertCurrencyChanged(post(a, in), "splits[0].transferCurrencyCode", now);
    }
    assertEquals(0, txnCount());
  }

  @Test
  void aTransferAmountAndItsCurrencyComeTogether() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String usd = accountIn("CANARY_USD", "bank", "USD");
    String field = "splits[0].transferCurrencyCode";

    ObjectNode noCurrency = transfer(-5_000, usd).put("transferAmountCents", 3_300);
    assertError(post(a, body("2024-03-01", -5_000, noCurrency)), 400, "BAD_REQUEST", field);
    ObjectNode noAmount = transfer(-5_000, usd).put("transferCurrencyCode", "USD");
    assertError(post(a, body("2024-03-01", -5_000, noAmount)), 400, "BAD_REQUEST", field);
    assertEquals(0, txnCount());
  }

  private static void assertCurrencyChanged(Resp r, String field, String now) {
    assertEquals(409, r.status(), String.valueOf(r.body()));
    assertEquals("ACCOUNT_CURRENCY_CHANGED", r.body().get("code").asText());
    assertEquals(field, r.body().get("params").get("field").asText());
    assertEquals(now, r.body().get("params").get("currency").asText());
  }

  @Test
  void aTransferInOneCurrencyMayGiveTheTransferAmountOnlyIfItIsTheNegatedAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");

    assertError(
        post(
            a,
            body(
                "2024-03-01",
                -5_000,
                transfer(-5_000, b)
                    .put("transferAmountCents", 4_999)
                    .put("transferCurrencyCode", "AUD"))),
        400,
        "TRANSFER_AMOUNT",
        "splits[0].transferAmountCents");
    assertEquals(0, txnCount());

    JsonNode t =
        create(
            a,
            body(
                "2024-03-01",
                -5_000,
                transfer(-5_000, b)
                    .put("transferAmountCents", 5_000)
                    .put("transferCurrencyCode", "AUD")));
    assertEquals(5_000, t.get("splits").get(0).get("transferAmountCents").asLong());
  }

  @Test
  void aTransferToTheTransactionsOwnAccountIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    Resp r = post(a, body("2024-03-01", -100, line(-100), transfer(0, a)));

    assertError(r, 400, "TRANSFER_SAME_ACCOUNT", "splits[1].transferAccountUid");
    assertEquals(0, txnCount());
  }

  @Test
  void aLineWithBothACategoryAndATransferOrATransferAmountAloneIsABadRequest() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String bills = category("CANARY_BILLS");

    assertError(
        post(a, body("2024-03-01", -100, transfer(-100, b).put("categoryUid", bills))),
        400,
        "BAD_REQUEST",
        "splits[0]");
    assertError(
        post(a, body("2024-03-01", -100, line(-100).put("transferAmountCents", 100))),
        400,
        "BAD_REQUEST",
        "splits[0].transferAmountCents");
    assertEquals(0, txnCount());
  }

  @Test
  void editingATransferAmountMovesTheOtherSide() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    JsonNode created = create(a, body("2024-03-01", -5_000, transfer(-5_000, b)));
    String uid = created.get("uid").asText();
    String splitUid = created.get("splits").get(0).get("uid").asText();
    String other = created.get("splits").get(0).get("transferTxnUid").asText();

    JsonNode t = update(uid, body("2024-03-01", -7_500, transfer(-7_500, b).put("uid", splitUid)));

    assertEquals(other, t.get("splits").get(0).get("transferTxnUid").asText());
    assertEquals(7_500, detail(other).get("amountCents").asLong());
    assertEquals(7_500, detail(other).get("splits").get(0).get("amountCents").asLong());
    assertEquals(2, txnCount());
  }

  @Test
  void theOtherSidesDateFollowsWhenItEqualledThisOnesDateBeforeTheEdit() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    JsonNode created = create(a, body("2024-02-29", -5_000, transfer(-5_000, b)));
    String splitUid = created.get("splits").get(0).get("uid").asText();
    String other = created.get("splits").get(0).get("transferTxnUid").asText();
    exec("update txn set cleared_state = 'cleared', memo = 'CANARY_MEMO' where uid = ?", other);

    update(
        created.get("uid").asText(),
        body("2024-03-01", -5_000, transfer(-5_000, b).put("uid", splitUid)));

    JsonNode o = detail(other);
    assertEquals("2024-03-01", o.get("postedOn").asText());
    assertEquals("cleared", o.get("clearedState").asText());
    assertEquals("CANARY_MEMO", o.get("memo").asText());
  }

  @Test
  void theOtherSidesDateIsKeptWhenItHadBeenChangedByItself() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    JsonNode created = create(a, body("2024-02-29", -5_000, transfer(-5_000, b)));
    String splitUid = created.get("splits").get(0).get("uid").asText();
    String other = created.get("splits").get(0).get("transferTxnUid").asText();
    exec("update txn set posted_on = '2024-03-05' where uid = ?", other);

    update(
        created.get("uid").asText(),
        body("2024-03-01", -5_000, transfer(-5_000, b).put("uid", splitUid)));

    assertEquals("2024-03-05", detail(other).get("postedOn").asText());
  }

  @Test
  void retargetingATransferDeletesTheOldOtherSideAndCreatesANewOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_CARD", "credit_card");
    JsonNode created = create(a, body("2024-03-01", -5_000, transfer(-5_000, b)));
    String splitUid = created.get("splits").get(0).get("uid").asText();
    String oldOther = created.get("splits").get(0).get("transferTxnUid").asText();

    JsonNode t =
        update(
            created.get("uid").asText(),
            body("2024-03-01", -5_000, transfer(-5_000, c).put("uid", splitUid)));

    String newOther = t.get("splits").get(0).get("transferTxnUid").asText();
    assertNotEquals(oldOther, newOther);
    assertFalse(txnExists(oldOther));
    assertEquals(1, num("select count(*) from deleted_row where row_key = ?", oldOther));
    assertEquals(c, detail(newOther).get("accountUid").asText());
    assertEquals(5_000, detail(newOther).get("amountCents").asLong());
    assertEquals(2, txnCount());
  }

  @Test
  void turningATransferLineIntoACategoryDeletesTheOtherSide() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String bills = category("CANARY_BILLS");
    JsonNode created = create(a, body("2024-03-01", -5_000, transfer(-5_000, b)));
    String splitUid = created.get("splits").get(0).get("uid").asText();
    String other = created.get("splits").get(0).get("transferTxnUid").asText();

    JsonNode t =
        update(
            created.get("uid").asText(),
            body("2024-03-01", -5_000, line(-5_000, bills).put("uid", splitUid)));

    assertTrue(t.get("splits").get(0).get("transferTxnUid").isNull());
    assertFalse(txnExists(other));
    assertEquals(1, txnCount());
  }

  @Test
  void removingATransferLineOnPutDeletesItsOtherSide() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100), transfer(-200, b)));
    String other = created.get("splits").get(1).get("transferTxnUid").asText();
    String keep = created.get("splits").get(0).get("uid").asText();

    update(created.get("uid").asText(), body("2024-03-01", -100, line(-100).put("uid", keep)));

    assertFalse(txnExists(other));
    assertEquals(1, txnCount());
  }

  @Test
  void deletingEitherSideOfATransferDeletesBothAndRecordsBothDeletions() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    for (int side = 0; side < 2; side++) {
      String[] t = seedTransfer(a, b, "2024-03-01", 1_234);

      Resp r = delete(side == 0 ? t[0] : t[2]);

      assertEquals(204, r.status(), "side " + side);
      assertNull(r.body(), "empty body");
      assertFalse(txnExists(t[0]));
      assertFalse(txnExists(t[2]));
      assertEquals(
          2,
          num(
              "select count(*) from deleted_row where table_name = 'txn' and row_key in (?, ?)",
              t[0],
              t[2]));
      assertEquals(0, txnCount());
      assertEquals(0, splitCount());
      assertConsistent();
      get("/api/transactions/" + t[0], 404);
    }
  }

  @Test
  void deletingASplitTransactionDeletesTheOtherSideOfItsTransferLine() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100), transfer(-200, b)));
    String other = created.get("splits").get(1).get("transferTxnUid").asText();

    Resp r = delete(created.get("uid").asText());

    assertEquals(204, r.status());
    assertFalse(txnExists(other));
    assertEquals(0, txnCount());
    assertEquals(0, splitCount());
    assertConsistent();
  }

  // ---- 2b. a transfer whose other side is a line of a multi-split transaction ------------------

  /**
   * Returns {single, multi, singleSplit, multiLine}: single (account a, -500) is the partner of the
   * first line (500) of multi (account b, total 700, second line 200).
   */
  private String[] seedTransferIntoMultiSplit(String a, String b) throws SQLException {
    String single = txn(a, "2024-03-01", "standard", -500);
    String singleSplit = split(single, 0, -500, null);
    String multi = txn(b, "2024-03-01", "standard", 700);
    String multiLine = split(multi, 0, 500, null);
    split(multi, 1, 200, null);
    link(singleSplit, multiLine);
    return new String[] {single, multi, singleSplit, multiLine};
  }

  @Test
  void deletingTheSingleSplitSideOfATransferIntoAMultiSplitIsAConflictAndChangesNothing()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] s = seedTransferIntoMultiSplit(a, b);

    assertError(delete(s[0]), 409, "TRANSFER_IN_SPLIT", null);

    assertEquals(2, txnCount());
    assertEquals(3, splitCount());
    assertEquals(0, num("select count(*) from deleted_row"));
    assertConsistent();
  }

  @Test
  void retargetingVoidingOrUncategorisingATransferIntoAMultiSplitIsAConflict() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_CARD", "credit_card");
    String[] s = seedTransferIntoMultiSplit(a, b);
    String splitUid = s[2];

    assertError(
        put(s[0], body("2024-03-01", -500, transfer(-500, c).put("uid", splitUid))),
        409,
        "TRANSFER_IN_SPLIT",
        null);
    assertError(
        put(
            s[0],
            body("2024-03-01", -500, transfer(-500, b).put("uid", splitUid)).put("voided", true)),
        409,
        "TRANSFER_IN_SPLIT",
        null);
    assertError(
        put(s[0], body("2024-03-01", -500, line(-500).put("uid", splitUid))),
        409,
        "TRANSFER_IN_SPLIT",
        null);

    assertEquals(2, txnCount());
    assertEquals(0, num("select is_void from txn where uid = ?", s[0]));
    assertConsistent();
  }

  @Test
  void changingOnlyTheAmountOfATransferIntoAMultiSplitMakesTheTotalTheSumOfItsLines()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] s = seedTransferIntoMultiSplit(a, b);
    String splitUid = s[2];

    JsonNode t = update(s[0], body("2024-03-01", -600, transfer(-600, b).put("uid", splitUid)));

    assertEquals(-600, t.get("amountCents").asLong());
    assertEquals(800, num("select amount_cents from txn where uid = ?", s[1]));
    assertEquals(600, num("select amount_cents from txn_split where uid = ?", s[3]));
    assertEquals(2, txnCount());
  }

  @Test
  void theOneLineSideOfATransferIntoAMultiSplitCannotBecomeASplitItself() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] s = seedTransferIntoMultiSplit(a, b);

    assertError(
        put(s[0], body("2024-03-01", -600, transfer(-500, b).put("uid", s[2]), line(-100))),
        409,
        "TRANSFER_IN_SPLIT",
        null);

    assertEquals(3, splitCount());
    assertEquals(-500, num("select amount_cents from txn where uid = ?", s[0]));
    assertConsistent();
  }

  @Test
  void aTransferWhoseOtherSideIsAnInvestmentActivityCannotBeChangedOrDeleted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SHARES", "investment");
    String ta = txn(a, "2024-03-01", "standard", -500);
    String sa = split(ta, 0, -500, null);
    String tb = txn(b, "2024-03-01", "investment", 500);
    String sb = split(tb, 0, 500, null);
    link(sa, sb);

    assertError(
        put(ta, body("2024-03-01", -600, transfer(-600, b).put("uid", sa))),
        409,
        "INVESTMENT_TXN",
        null);
    assertError(delete(ta), 409, "INVESTMENT_TXN", null);

    assertEquals(500, num("select amount_cents from txn where uid = ?", tb));
    assertEquals(2, txnCount());
  }

  @Test
  void aBodyThatIsNotJsonByContentTypeIsUnsupported() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String payload = json.writeValueAsString(simple("2024-03-01", -100));
    String t = create(a, simple("2024-03-01", -100)).get("uid").asText();

    for (String type : new String[] {"text/plain", "application/x-www-form-urlencoded", null}) {
      HttpRequest.Builder b =
          HttpRequest.newBuilder(
                  URI.create(
                      "http://127.0.0.1:" + app.port() + "/api/accounts/" + a + "/transactions"))
              .POST(HttpRequest.BodyPublishers.ofString(payload));
      if (type != null) {
        b.header("Content-Type", type);
      }
      HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(415, r.statusCode(), String.valueOf(type));
      assertEquals("UNSUPPORTED_MEDIA_TYPE", json.readTree(r.body()).get("code").asText());
    }
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + app.port() + "/api/transactions/" + t))
                .header("Content-Type", "text/plain")
                .PUT(HttpRequest.BodyPublishers.ofString(payload))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(415, r.statusCode());
    assertEquals(
        201,
        sendRaw("POST", "/api/accounts/" + a + "/transactions", payload).status(),
        "application/json is accepted");
    assertEquals(2, txnCount());
    assertLogHasNoCanary();
  }

  @Test
  void aFailureAfterTheFirstWritesRollsBackTheWholeRequest() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_CARD", "credit_card");
    // A fixture that refuses any row in account c: the request has by then written its own
    // transaction, its lines and the first other side, in account b. Not TEMP: a temporary
    // trigger would be seen only by this test's connection, not the server's.
    exec(
        "create trigger refuse_c before insert on txn when new.account_id = "
            + id("account", c)
            + " begin select raise(abort, 'refused'); end");

    Resp r = post(a, body("2024-03-01", -300, transfer(-100, b), line(-100), transfer(-100, c)));

    assertError(r, 500, "INTERNAL_ERROR", null);
    assertEquals(0, txnCount());
    assertEquals(0, splitCount());
  }

  // ---- 3. validation and atomicity -------------------------------------------------------------

  @Test
  void unknownAccountOrTransactionIsNotFound() throws Exception {
    String missing = Uid.next();

    assertError(post(missing, simple("2024-03-01", -1)), 404, "NOT_FOUND", null);
    assertError(send("GET", "/api/transactions/" + missing, null), 404, "NOT_FOUND", null);
    assertError(put(missing, simple("2024-03-01", -1)), 404, "NOT_FOUND", null);
    assertError(delete(missing), 404, "NOT_FOUND", null);
    assertError(send("GET", "/api/transactions/not-a-uid", null), 404, "NOT_FOUND", null);
    assertEquals(0, txnCount());
  }

  @Test
  void malformedBodiesAreBadRequestsNamingTheField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String ok = "{\"postedOn\":\"2024-03-01\",\"amountCents\":-100,\"currencyCode\":\"AUD\",";
    String line = "{\"amountCents\":-100}";
    String[][] cases = {
      {"[]", "body"},
      {"\"text\"", "body"},
      {ok + "\"splits\":[" + line + "],\"extra\":1}", "body"},
      {ok + "\"splits\":[" + line + ",{\"amountCents\":0,\"colour\":1}]}", "splits[1]"},
      {
        "{\"postedOn\":\"2024-02-30\",\"amountCents\":-100,\"currencyCode\":\"AUD\",\"splits\":["
            + line
            + "]}",
        "postedOn"
      },
      {
        "{\"postedOn\":\"03/01/2024\",\"amountCents\":-100,\"currencyCode\":\"AUD\",\"splits\":["
            + line
            + "]}",
        "postedOn"
      },
      {"{\"amountCents\":-100,\"currencyCode\":\"AUD\",\"splits\":[" + line + "]}", "postedOn"},
      {"{\"postedOn\":\"2024-03-01\",\"splits\":[" + line + "]}", "amountCents"},
      {
        "{\"postedOn\":\"2024-03-01\",\"amountCents\":-100,\"splits\":[" + line + "]}",
        "currencyCode"
      },
      {
        "{\"postedOn\":\"2024-03-01\",\"amountCents\":-1.5,\"currencyCode\":\"AUD\",\"splits\":["
            + line
            + "]}",
        "amountCents"
      },
      {
        "{\"postedOn\":\"2024-03-01\",\"amountCents\":\"-100\",\"currencyCode\":\"AUD\",\"splits\":["
            + line
            + "]}",
        "amountCents"
      },
      {ok + "\"clearedState\":\"maybe\",\"splits\":[" + line + "]}", "clearedState"},
      {ok + "\"voided\":\"no\",\"splits\":[" + line + "]}", "voided"},
      {ok + "\"splits\":[{\"amountCents\":-1.5}]}", "splits[0].amountCents"},
      {ok + "\"splits\":[{\"amountCents\":\"-100\"}]}", "splits[0].amountCents"},
      {ok + "\"splits\":[{}]}", "splits[0].amountCents"},
      {"{\"postedOn\":\"2024-03-01\",\"amountCents\":-100,\"currencyCode\":\"AUD\"}", "splits"},
      {ok + "\"splits\":[]}", "splits"},
      {ok + "\"splits\":{}}", "splits"},
      {ok + "\"splits\":[" + line + "]} CANARY_TRAILING", "body"},
      {ok + "\"splits\":[" + line + "]}{}", "body"},
      {ok + "\"amountCents\":-200,\"splits\":[" + line + "]}", "body"},
      {ok + "\"splits\":[{\"amountCents\":-100,\"amountCents\":-100}]}", "body"}
    };
    for (String[] c : cases) {
      Resp r = sendRaw("POST", "/api/accounts/" + a + "/transactions", c[0]);
      assertError(r, 400, "BAD_REQUEST", c[1]);
    }
    assertEquals(0, txnCount());
  }

  @Test
  void moreThanAThousandSplitsAreRefusedAndAThousandAreAccepted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    ObjectNode many = body("2024-03-01", 1_001);
    for (int i = 0; i < 1_001; i++) {
      ((ArrayNode) many.get("splits")).add(line(1));
    }
    assertError(post(a, many), 400, "BAD_REQUEST", "splits");
    assertEquals(0, txnCount());

    ObjectNode thousand = body("2024-03-01", 1_000);
    for (int i = 0; i < 1_000; i++) {
      ((ArrayNode) thousand.get("splits")).add(line(1));
    }
    assertEquals(1_000, create(a, thousand).get("splits").size());
  }

  @Test
  void unknownReferencesAreNamedByField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String unknown = Uid.next();

    ObjectNode badPayee = simple("2024-03-01", -100).put("payeeUid", unknown);
    assertError(post(a, badPayee), 400, "UNKNOWN_REFERENCE", "payeeUid");
    assertError(
        post(a, body("2024-03-01", -200, line(-100), line(-100, unknown))),
        400,
        "UNKNOWN_REFERENCE",
        "splits[1].categoryUid");
    assertError(
        post(a, body("2024-03-01", -100, transfer(-100, unknown))),
        400,
        "UNKNOWN_REFERENCE",
        "splits[0].transferAccountUid");
    assertEquals(0, txnCount());
  }

  @Test
  void aRequestWhoseSecondTransferLineIsInvalidLeavesNoNewRows() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String usd = accountIn("CANARY_USD", "bank", "USD");

    Resp r = post(a, body("2024-03-01", -300, transfer(-100, b), transfer(-200, usd)));

    assertError(r, 400, "TRANSFER_AMOUNT", "splits[1].transferAmountCents");
    assertEquals(0, txnCount());
    assertEquals(0, splitCount());
    assertEquals(0, num("select count(*) from deleted_row"));
  }

  @Test
  void aFailingPutLeavesTheTransactionAndItsTransferExactlyAsBefore() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String usd = accountIn("CANARY_USD", "bank", "USD");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100), transfer(-200, b)));
    String uid = created.get("uid").asText();
    String other = created.get("splits").get(1).get("transferTxnUid").asText();
    JsonNode otherBefore = detail(other);
    long updatedBefore = num("select updated_at_ms from txn where uid = ?", uid);

    // The earlier lines are valid and the transfer would move; the last line is invalid.
    Resp r =
        put(
            uid,
            body(
                "2024-04-01",
                -9,
                line(-3),
                transfer(-5, b).put("uid", created.get("splits").get(1).get("uid").asText()),
                transfer(-1, usd)));

    assertError(r, 400, "TRANSFER_AMOUNT", "splits[2].transferAmountCents");
    assertEquals(created, detail(uid));
    assertEquals(otherBefore, detail(other));
    assertEquals(updatedBefore, num("select updated_at_ms from txn where uid = ?", uid));
    assertEquals(2, txnCount());
    assertConsistent();
  }

  @Test
  void aFailingPutForSplitsThatDoNotSumChangesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100), line(-200)));

    Resp r = put(created.get("uid").asText(), body("2024-03-01", -300, line(-100)));

    assertError(r, 400, "SPLITS_DO_NOT_SUM", null);
    assertEquals(created, detail(created.get("uid").asText()));
  }

  @Test
  void transferLinesOnAnOpeningOrValuationTransactionAreNotAllowed() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    for (String kind : new String[] {"opening", "valuation"}) {
      String own = account("CANARY_USD_" + kind, "bank");
      String t = txn(own, "2024-01-01", kind, 1_000);
      String s = split(t, 0, 1_000, null);

      Resp r = put(t, body("2024-01-01", 1_000, transfer(1_000, b).put("uid", s)));

      assertError(r, 400, "TRANSFER_NOT_ALLOWED", "splits[0].transferAccountUid");
      assertEquals(kind, str("select kind from txn where uid = ?", t));
    }
    assertEquals(2, txnCount());
    // An ordinary edit of an opening transaction is fine and keeps its kind.
    String t = txn(a, "2023-01-01", "opening", 500);
    split(t, 0, 500, null);
    assertEquals("opening", update(t, simple("2023-01-01", 800)).get("kind").asText());
  }

  @Test
  void investmentTransactionsAndInvestmentCashLegsCannotBeEditedOrDeleted() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String shares = account("CANARY_SHARES", "investment");
    String invTxn = txn(shares, "2024-06-30", "investment", 0);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', 4200)",
        id("txn", invTxn));
    String cashTxn = txn(bank, "2024-06-30", "standard", 4_200);
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, 0, 4200, ?)",
        Uid.next(),
        id("txn", cashTxn),
        id("txn", invTxn));

    for (String uid : new String[] {invTxn, cashTxn}) {
      assertError(put(uid, simple("2024-06-30", 4_200)), 409, "INVESTMENT_TXN", null);
      assertError(delete(uid), 409, "INVESTMENT_TXN", null);
    }

    assertEquals(2, txnCount());
    assertEquals(1, splitCount());
    assertTrue(detail(cashTxn).get("splits").get(0).get("investmentCash").asBoolean());
  }

  @Test
  void errorBodiesCarryOnlyACodeAndAFieldParamNeverAValue() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    ObjectNode in = simple("2024-03-01", -100).put("memo", "CANARY_MEMO");
    in.put("payeeUid", Uid.next());

    Resp r = post(a, in);

    assertError(r, 400, "UNKNOWN_REFERENCE", "payeeUid");
    List<String> top = new ArrayList<>();
    r.body().fieldNames().forEachRemaining(top::add);
    assertEquals(List.of("code", "params"), top);

    Resp bad =
        sendRaw(
            "POST",
            "/api/accounts/" + a + "/transactions",
            "{\"postedOn\":\"CANARY_MEMO\",\"amountCents\":1,\"currencyCode\":\"AUD\",\"splits\":[{\"amountCents\":1}]}");
    assertError(bad, 400, "BAD_REQUEST", "postedOn");
    assertFalse(bad.body().toString().contains("CANARY"));
  }

  @Test
  void canaryValuesSentInBadPositionsAreNeverEchoed() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String path = "/api/accounts/" + a + "/transactions";
    // sendRaw checks every error body and the log for canaries.
    assertError(
        sendRaw(
            "POST",
            path,
            "{\"postedOn\":\"2024-03-01\",\"amountCents\":\"CANARY_AMOUNT\",\"currencyCode\":\"AUD\","
                + "\"splits\":[{\"amountCents\":1}]}"),
        400,
        "BAD_REQUEST",
        "amountCents");
    assertError(
        sendRaw(
            "POST",
            path,
            "{\"postedOn\":\"2024-03-01\",\"amountCents\":1,\"currencyCode\":\"AUD\","
                + "\"splits\":[{\"amountCents\":1,\"CANARY_PROPERTY\":1}]}"),
        400,
        "BAD_REQUEST",
        "splits[0]");
    assertError(
        post(a, body("2024-03-01", 1, line(1, "CANARY_CATEGORY_UID"))),
        400,
        "UNKNOWN_REFERENCE",
        "splits[0].categoryUid");
    assertError(
        post(a, body("2024-03-01", 1, transfer(1, "CANARY_ACCOUNT_UID"))),
        400,
        "UNKNOWN_REFERENCE",
        "splits[0].transferAccountUid");
    assertError(sendRaw("POST", path, "{CANARY_NOT_JSON"), 400, "BAD_REQUEST", "body");
    assertError(
        sendRaw("PUT", "/api/transactions/CANARY_TXN_UID", "{CANARY_NOT_JSON"),
        400,
        "BAD_REQUEST",
        "body");
  }

  // ---- 4. imported rows ------------------------------------------------------------------------

  private String seedImported(String accountUid) throws SQLException {
    exec(
        "insert into import_run(uid, source, started_at_ms, finished_at_ms, status)"
            + " values (?, 'mny', 1, 2, 'done')",
        Uid.next());
    String t = txn(accountUid, "2024-03-01", "standard", -1_000);
    split(t, 0, -1_000, null);
    exec(
        "update txn set mny_id = 4242, import_run_id = (select id from import_run),"
            + " updated_at_ms = 1000 where uid = ?",
        t);
    return t;
  }

  @Test
  void anImportedTransactionIsShownAsImportedAndCanBeEditedKeepingItsImportLinks()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = seedImported(a);
    assertTrue(detail(t).get("imported").asBoolean());

    JsonNode edited = update(t, simple("2024-03-02", -1_250).put("memo", "CANARY_MEMO"));

    assertTrue(edited.get("imported").asBoolean());
    assertEquals(-1_250, edited.get("amountCents").asLong());
    assertEquals(4242, num("select mny_id from txn where uid = ?", t));
    assertEquals(
        num("select id from import_run"), num("select import_run_id from txn where uid = ?", t));
    assertTrue(num("select updated_at_ms from txn where uid = ?", t) > 1000);
  }

  @Test
  void anImportedTransactionCanBeDeleted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = seedImported(a);

    assertEquals(204, delete(t).status());

    assertFalse(txnExists(t));
    assertEquals(1, num("select count(*) from deleted_row where row_key = ?", t));
  }

  // ---- 4b. concurrency: the version of a transaction ------------------------------------------

  /**
   * Pins updated_at_ms of every transaction to a known old value so a later stamp differs. Being a
   * change of data, it moves every revision too.
   */
  private void ageAll() throws SQLException {
    exec("update txn set updated_at_ms = 1000");
  }

  /** Every txn and txn_split row with its amounts, stamps and versions, as one string. */
  private String snapshot() throws SQLException {
    return str(
            "select coalesce(group_concat(x, '|'), '') from (select 't' || id || ',' || uid || ','"
                + " || amount_cents || ',' || updated_at_ms || ',' || revision || ',' ||"
                + " posted_on || ',' ||"
                + " coalesce(memo, '') as x from txn order by id)")
        + "#"
        + str(
            "select coalesce(group_concat(x, '|'), '') from (select 's' || id || ',' || uid || ','"
                + " || txn_id || ',' || line_no || ',' || amount_cents || ',' ||"
                + " coalesce(category_id, '') || ',' || coalesce(memo, '') as x from txn_split"
                + " order by id)");
  }

  private static void assertVersionParamError(Resp r) {
    assertError(r, 400, "BAD_REQUEST", "version");
  }

  @Test
  void putWithoutAVersionIsABadRequestOnTheVersionField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);

    assertVersionParamError(send("PUT", "/api/transactions/" + t, simple("2024-03-01", -100)));
    assertVersionParamError(
        send("PUT", "/api/transactions/" + t + "?version=", simple("2024-03-01", -100)));
  }

  @Test
  void putWithANonNumericOrFractionalVersionIsABadRequestOnTheVersionField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    String before = snapshot();

    for (String bad : new String[] {"abc", "1.5", "1e3", "0x10", "12abc"}) {
      assertVersionParamError(
          send("PUT", "/api/transactions/" + t + "?version=" + bad, simple("2024-03-01", -100)));
    }
    assertEquals(before, snapshot());
  }

  @Test
  void deleteWithoutAValidVersionIsABadRequestOnTheVersionFieldAndDeletesNothing()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);

    assertVersionParamError(send("DELETE", "/api/transactions/" + t, null));
    assertVersionParamError(send("DELETE", "/api/transactions/" + t + "?version=", null));
    assertVersionParamError(send("DELETE", "/api/transactions/" + t + "?version=abc", null));
    assertVersionParamError(send("DELETE", "/api/transactions/" + t + "?version=2.5", null));

    assertTrue(txnExists(t));
    assertEquals(0, num("select count(*) from deleted_row"));
  }

  @Test
  void anUnknownTransactionIsNotFoundWhateverTheVersion() throws Exception {
    String missing = Uid.next();

    assertError(put(missing, 0, simple("2024-03-01", -1)), 404, "NOT_FOUND", null);
    assertError(put(missing, 123_456, simple("2024-03-01", -1)), 404, "NOT_FOUND", null);
    assertError(delete(missing, 0), 404, "NOT_FOUND", null);
    assertError(delete(missing, 123_456), 404, "NOT_FOUND", null);
  }

  private long payeeCount() throws SQLException {
    return num("select count(*) from payee");
  }

  @Test
  void aNewPayeeNameCreatesExactlyOnePayeeWithAnAcceptedPostAndPut() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    long before = payeeCount();

    JsonNode created = create(a, simple("2024-03-01", -100).put("newPayeeName", "  CANARY_NEW  "));
    assertEquals(before + 1, payeeCount());
    assertEquals(1, num("select count(*) from payee where name = 'CANARY_NEW'"));
    assertEquals(
        created.get("payeeUid").asText(), str("select uid from payee where name = 'CANARY_NEW'"));

    String t = txn(a, "2024-03-02", "standard", -100);
    split(t, 0, -100, null);
    JsonNode updated = update(t, simple("2024-03-02", -100).put("newPayeeName", "CANARY_NEW2"));
    assertEquals(before + 2, payeeCount());
    assertEquals(
        updated.get("payeeUid").asText(), str("select uid from payee where name = 'CANARY_NEW2'"));
  }

  @Test
  void aRefusedPostOrPutWithANewPayeeNameCreatesNoPayee() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();
    long version = currentVersion(t);
    long before = payeeCount();

    ObjectNode unbalanced =
        body("2024-03-01", -1_000, line(-999)).put("newPayeeName", "CANARY_NEW");
    assertError(post(a, unbalanced), 400, "SPLITS_DO_NOT_SUM", null);
    ObjectNode badRef =
        body("2024-03-01", -100, line(-100, Uid.next())).put("newPayeeName", "CANARY_NEW");
    assertError(post(a, badRef), 400, "UNKNOWN_REFERENCE", "splits[0].categoryUid");
    assertError(put(t, unbalanced), 400, "SPLITS_DO_NOT_SUM", null);
    assertError(
        put(t, version + 1, simple("2024-03-01", -100).put("newPayeeName", "CANARY_NEW")),
        409,
        "STALE",
        null);
    assertEquals(before, payeeCount());
  }

  @Test
  void aNewPayeeNameIsCheckedAndRefusedWithAPayeeUid() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    long before = payeeCount();

    assertError(
        post(a, simple("2024-03-01", -100).put("payeeUid", p).put("newPayeeName", "CANARY_NEW")),
        400,
        "BAD_REQUEST",
        "newPayeeName");
    assertError(
        post(a, simple("2024-03-01", -100).put("newPayeeName", "   ")),
        400,
        "BAD_REQUEST",
        "newPayeeName");
    assertError(
        post(a, simple("2024-03-01", -100).put("newPayeeName", "x".repeat(201))),
        400,
        "BAD_REQUEST",
        "newPayeeName");
    assertEquals(before, payeeCount());
    assertEquals(0, txnCount());
  }

  @Test
  void aPutWithAStaleVersionIsAConflictStaleAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String bills = category("CANARY_BILLS");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();
    long version = currentVersion(t);
    String before = snapshot();

    Resp r =
        put(t, version + 1, body("2024-04-01", -300, line(-300, bills)).put("memo", "CANARY_MEMO"));

    assertError(r, 409, "STALE", null);
    assertEquals(before, snapshot());
    assertEquals(version, currentVersion(t));
    assertEquals(0, num("select count(*) from deleted_row"));
  }

  @Test
  void aDeleteWithAStaleVersionIsAConflictStaleAndDeletesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();
    long version = currentVersion(t);
    String before = snapshot();

    assertError(delete(t, version - 1), 409, "STALE", null);

    assertEquals(before, snapshot());
    assertEquals(0, num("select count(*) from deleted_row"));
    assertEquals(204, delete(t, version).status());
    assertFalse(txnExists(t));
  }

  @Test
  void aStaleDeleteOfATransferLeavesBothSidesInPlace() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] t = seedTransfer(a, b, "2024-03-01", 500);
    ageAll();
    String before = snapshot();

    assertError(delete(t[0], 1_000_000), 409, "STALE", null);

    assertEquals(before, snapshot());
    assertConsistent();
  }

  @Test
  void staleIsReportedBeforeTransferInSplitOnPutAndDelete() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] s = seedTransferIntoMultiSplit(a, b);
    ageAll();
    // With the current version the same call is TRANSFER_IN_SPLIT (see the tests in 2b).
    assertError(delete(s[0], currentVersion(s[0])), 409, "TRANSFER_IN_SPLIT", null);

    assertError(delete(s[0], 1_000_000), 409, "STALE", null);
    assertError(
        put(s[0], 1_000_000, body("2024-03-01", -500, line(-500).put("uid", s[2]))),
        409,
        "STALE",
        null);
  }

  @Test
  void staleIsReportedBeforeInvestmentTxn() throws Exception {
    String shares = account("CANARY_SHARES", "investment");
    String invTxn = txn(shares, "2024-06-30", "investment", 0);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', 4200)",
        id("txn", invTxn));
    ageAll();

    assertError(delete(invTxn, currentVersion(invTxn)), 409, "INVESTMENT_TXN", null);
    assertError(delete(invTxn, 1_000_000), 409, "STALE", null);
    assertError(put(invTxn, 1_000_000, simple("2024-06-30", 4_200)), 409, "STALE", null);
  }

  @Test
  void staleIsReportedBeforeAnUnknownReferenceInTheBody() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();
    ObjectNode bad = simple("2024-03-01", -100).put("payeeUid", Uid.next());

    assertError(put(t, currentVersion(t), bad), 400, "UNKNOWN_REFERENCE", "payeeUid");
    assertError(put(t, 1_000_000, bad), 409, "STALE", null);
  }

  @Test
  void theVersionIsInEveryDetailAndEqualsTheStoredRevision() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    JsonNode created = create(a, simple("2024-03-01", -100));
    String uid = created.get("uid").asText();

    assertTrue(created.get("version").isIntegralNumber(), "version is a whole number");
    assertEquals(currentVersion(uid), created.get("version").asLong());
    assertEquals(currentVersion(uid), detail(uid).get("version").asLong());
    JsonNode updated = update(uid, simple("2024-03-02", -100));
    assertEquals(currentVersion(uid), updated.get("version").asLong());
  }

  @Test
  void aChangingPutReturnsANewVersionThatGetReturnsAndTheOldOneIsThenStale() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();
    long old = detail(t).get("version").asLong();

    Resp r = put(t, old, simple("2024-03-01", -100).put("memo", "CANARY_MEMO"));

    assertEquals(200, r.status(), String.valueOf(r.body()));
    long fresh = r.body().get("version").asLong();
    assertNotEquals(old, fresh);
    assertEquals(fresh, detail(t).get("version").asLong());
    assertError(put(t, old, simple("2024-03-01", -100)), 409, "STALE", null);
    assertError(delete(t, old), 409, "STALE", null);
    assertEquals(
        200, put(t, fresh, simple("2024-03-01", -100).put("memo", "CANARY_MEMO")).status());
  }

  @Test
  void aPutThatChangesNothingLeavesTheVersionUnchanged() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String bills = category("CANARY_BILLS");
    JsonNode created =
        create(
            a,
            body("2024-03-01", -300, line(-100, bills).put("memo", "CANARY_MEMO"), line(-200))
                .put("memo", "CANARY_MEMO"));
    String t = created.get("uid").asText();
    ageAll();
    JsonNode current = detail(t);
    long version = current.get("version").asLong();
    ObjectNode same =
        body(
                "2024-03-01",
                -300,
                line(-100, bills)
                    .put("memo", "CANARY_MEMO")
                    .put("uid", current.get("splits").get(0).get("uid").asText()),
                line(-200).put("uid", current.get("splits").get(1).get("uid").asText()))
            .put("memo", "CANARY_MEMO");
    String before = snapshot();

    JsonNode again = update(t, same);

    assertEquals(version, again.get("version").asLong());
    assertEquals(version, currentVersion(t));
    assertEquals(before, snapshot());
  }

  @Test
  void changingOnlyASplitLineChangesTheVersion() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String bills = category("CANARY_BILLS");
    String power = category("CANARY_POWER");
    JsonNode created = create(a, body("2024-03-01", -300, line(-100, bills), line(-200)));
    String t = created.get("uid").asText();
    String l0 = created.get("splits").get(0).get("uid").asText();
    String l1 = created.get("splits").get(1).get("uid").asText();
    ageAll();
    long before = currentVersion(t);

    JsonNode memo =
        update(
            t,
            body(
                "2024-03-01",
                -300,
                line(-100, bills).put("uid", l0).put("memo", "CANARY_MEMO"),
                line(-200).put("uid", l1)));
    assertNotEquals(before, memo.get("version").asLong(), "line memo change moves it");
    assertEquals(memo.get("version").asLong(), currentVersion(t));
    assertEquals(1000, num("select updated_at_ms from txn where uid = ?", t), "header unstamped");

    before = currentVersion(t);
    JsonNode category =
        update(
            t,
            body(
                "2024-03-01",
                -300,
                line(-100, power).put("uid", l0).put("memo", "CANARY_MEMO"),
                line(-200).put("uid", l1)));
    assertNotEquals(before, category.get("version").asLong(), "line category change moves it");

    before = currentVersion(t);
    JsonNode removed =
        update(
            t,
            body("2024-03-01", -100, line(-100, power).put("uid", l0).put("memo", "CANARY_MEMO")));
    assertNotEquals(before, removed.get("version").asLong(), "removing a line moves it");

    before = currentVersion(t);
    JsonNode added =
        update(
            t,
            body(
                "2024-03-01",
                -300,
                line(-100, power).put("uid", l0).put("memo", "CANARY_MEMO"),
                line(-200)));
    assertNotEquals(before, added.get("version").asLong(), "adding a line moves it");
  }

  @Test
  void editingOneSideOfATransferChangesTheVersionOfTheOtherSideEvenForAHeaderOnlyChange()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] t = seedTransfer(a, b, "2024-03-01", 500);
    ageAll();
    long otherBefore = currentVersion(t[2]);
    long mineBefore = currentVersion(t[0]);

    // Only this side's header memo changes; nothing stored on the other side does.
    JsonNode edited =
        update(
            t[0],
            body("2024-03-01", -500, transfer(-500, b).put("uid", t[1]))
                .put("memo", "CANARY_MEMO"));

    assertNotEquals(otherBefore, currentVersion(t[2]));
    assertNotEquals(otherBefore, detail(t[2]).get("version").asLong());
    assertNotEquals(mineBefore, edited.get("version").asLong());
    // Nothing stored on the other side changed, so it is not stamped: a later re-import must not
    // take it for an edit made in the app (issue #147).
    assertEquals(1000, num("select updated_at_ms from txn where uid = ?", t[2]));
    assertEquals(
        edited.get("version").asLong(), detail(t[0]).get("version").asLong(), "own version");
  }

  @Test
  void aStaleEditorOfTheOtherSideOfATransferIsRefusedOnPutAndDelete() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] t = seedTransfer(a, b, "2024-03-01", 500);
    ageAll();
    long heldByOtherEditor = detail(t[2]).get("version").asLong();

    update(
        t[0],
        body("2024-03-01", -500, transfer(-500, b).put("uid", t[1])).put("memo", "CANARY_MEMO"));

    assertError(
        put(t[2], heldByOtherEditor, body("2024-03-01", 500, line(500).put("uid", t[3]))),
        409,
        "STALE",
        null);
    assertError(delete(t[2], heldByOtherEditor), 409, "STALE", null);
    assertTrue(txnExists(t[2]));
    assertConsistent();
  }

  @Test
  void editingTheOtherSideOfATransferChangesThisSidesVersionToo() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String[] t = seedTransfer(a, b, "2024-03-01", 500);
    ageAll();
    long mine = detail(t[0]).get("version").asLong();

    update(
        t[2],
        body("2024-03-01", 500, transfer(500, a).put("uid", t[3])).put("memo", "CANARY_MEMO"));

    assertNotEquals(mine, detail(t[0]).get("version").asLong());
    assertError(delete(t[0], mine), 409, "STALE", null);
  }

  @Test
  void removingALineThatLeavesTheHeaderAsItWasStillStampsTheHeader() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode created = create(a, body("2024-03-01", -100, line(-100), line(0)));
    String t = created.get("uid").asText();
    String l0 = created.get("splits").get(0).get("uid").asText();
    ageAll();
    long before = currentVersion(t);

    JsonNode removed = update(t, body("2024-03-01", -100, line(-100).put("uid", l0)));

    assertEquals(1, removed.get("splits").size());
    assertNotEquals(before, removed.get("version").asLong());
    // No row is left to carry the edit, so the header does: a re-import that drops the
    // transaction counts it as a replaced app edit (issue #147).
    assertTrue(num("select updated_at_ms from txn where uid = ?", t) > 1000);
  }

  @Test
  void anUpdateOfOnlyTheRevisionStampsNothingAndAnUpdateOfDataMovesBoth() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();
    long revision = currentVersion(t);

    exec("update txn set revision = revision + 1 where uid = ?", t);
    assertEquals(revision + 1, currentVersion(t));
    assertEquals(1000, num("select updated_at_ms from txn where uid = ?", t));

    exec("update txn set memo = 'CANARY_MEMO' where uid = ?", t);
    assertEquals(revision + 2, currentVersion(t));
    assertTrue(num("select updated_at_ms from txn where uid = ?", t) > 1000);
  }

  @Test
  void theRegisterRowVersionEqualsTheDetailVersion() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-03-01", "standard", -100);
    split(t, 0, -100, null);
    ageAll();

    JsonNode rows = get("/api/accounts/" + a + "/register", 200).get("rows");

    assertEquals(1, rows.size());
    assertTrue(rows.get(0).get("version").isIntegralNumber());
    assertEquals(detail(t).get("version").asLong(), rows.get(0).get("version").asLong());
    long fresh = update(t, simple("2024-03-05", -100)).get("version").asLong();
    assertEquals(
        fresh,
        get("/api/accounts/" + a + "/register", 200).get("rows").get(0).get("version").asLong());
  }

  @Test
  void theOpenApiDescriptionRequiresTheVersionQueryParameterOnPutAndDelete() throws Exception {
    JsonNode one = get("/api/openapi.json", 200).get("paths").get("/api/transactions/{uid}");

    for (String method : new String[] {"put", "delete"}) {
      JsonNode found = null;
      for (JsonNode p : one.get(method).get("parameters")) {
        if ("version".equals(p.get("name").asText())) {
          found = p;
        }
      }
      assertNotNull(found, method + " has a version parameter");
      assertEquals("query", found.get("in").asText());
      assertTrue(found.get("required").asBoolean(), method + " version is required");
    }
  }

  @Test
  void theOpenApiDescriptionRequiresVersionOnTxnDetailAndRegisterRow() throws Exception {
    JsonNode schemas = get("/api/openapi.json", 200).get("components").get("schemas");

    for (String name : new String[] {"TxnDetail", "RegisterRow"}) {
      JsonNode schema = schemas.get(name);
      assertNotNull(schema, name);
      assertNotNull(schema.get("properties").get("version"), name + ".version property");
      List<String> required = new ArrayList<>();
      schema.get("required").forEach(n -> required.add(n.asText()));
      assertTrue(required.contains("version"), name + " requires version: " + required);
    }
  }

  // ---- 5. OpenAPI ------------------------------------------------------------------------------

  @Test
  void theOpenApiDescriptionListsTheTransactionRoutesAndOperationIds() throws Exception {
    JsonNode paths = get("/api/openapi.json", 200).get("paths");

    JsonNode create = paths.get("/api/accounts/{uid}/transactions");
    assertNotNull(create, "create path");
    assertEquals("createTransaction", create.get("post").get("operationId").asText());
    assertEquals("Transactions", create.get("post").get("tags").get(0).asText());
    JsonNode one = paths.get("/api/transactions/{uid}");
    assertNotNull(one, "item path");
    assertEquals("getTransaction", one.get("get").get("operationId").asText());
    assertEquals("updateTransaction", one.get("put").get("operationId").asText());
    assertEquals("deleteTransaction", one.get("delete").get("operationId").asText());
  }

  @Test
  void theOpenApiDescriptionMarksTheDateAmountAndSplitsAsRequired() throws Exception {
    JsonNode input = get("/api/openapi.json", 200).get("components").get("schemas").get("TxnInput");
    List<String> required = new ArrayList<>();
    input.get("required").forEach(n -> required.add(n.asText()));

    assertTrue(required.containsAll(List.of("postedOn", "amountCents", "splits")), "" + required);
    assertFalse(required.contains("clearedState"), "defaulted fields stay optional");
  }

  // ---- 6. category path on each split line ------------------------------------------------------

  /** A category under parent (depth is the parent's depth + 1). */
  private String childCategory(String parentUid, String name) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into category(uid, parent_id, depth, kind, name)"
            + " select ?, id, depth + 1, 'expense', ? from category where uid = ?",
        uid,
        name,
        parentUid);
    return uid;
  }

  private static List<String> path(JsonNode splitLine) {
    JsonNode p = splitLine.get("categoryPath");
    assertNotNull(p, "categoryPath present");
    assertTrue(p.isArray(), "categoryPath is an array: " + p);
    List<String> names = new ArrayList<>();
    p.forEach(n -> names.add(n.asText()));
    return names;
  }

  @Test
  void categoryPathListsThreeLevelNamesFromTheTopDown() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String top = category("CANARY_HOME");
    String mid = childCategory(top, "CANARY_UTILITIES");
    String leaf = childCategory(mid, "CANARY_POWER");

    JsonNode created = create(a, body("2024-03-01", -100, line(-100, leaf)));

    assertEquals(
        List.of("CANARY_HOME", "CANARY_UTILITIES", "CANARY_POWER"),
        path(created.get("splits").get(0)));
    assertEquals(
        List.of("CANARY_HOME", "CANARY_UTILITIES", "CANARY_POWER"),
        path(detail(created.get("uid").asText()).get("splits").get(0)));
  }

  @Test
  void categoryPathOfADepthOneCategoryHasTwoNames() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String top = category("CANARY_HOME");
    String leaf = childCategory(top, "CANARY_POWER");

    JsonNode created = create(a, body("2024-03-01", -100, line(-100, leaf)));

    assertEquals(List.of("CANARY_HOME", "CANARY_POWER"), path(created.get("splits").get(0)));
  }

  @Test
  void categoryPathOfATopLevelCategoryIsItsOwnNameAlone() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String top = category("CANARY_BILLS");
    String uid = txn(a, "2024-03-01", "standard", -100);
    split(uid, 0, -100, top);

    assertEquals(List.of("CANARY_BILLS"), path(detail(uid).get("splits").get(0)));
  }

  @Test
  void categoryPathIsEmptyForAnUncategorisedLine() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    JsonNode created = create(a, simple("2024-03-01", -100));

    JsonNode p = created.get("splits").get(0).get("categoryPath");
    assertNotNull(p, "categoryPath present even when empty");
    assertTrue(p.isArray());
    assertEquals(0, p.size());
  }

  @Test
  void categoryPathIsEmptyForATransferLineOnBothSides() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");

    JsonNode created = create(a, body("2024-03-01", -500, transfer(-500, b)));

    assertEquals(List.of(), path(created.get("splits").get(0)));
    String other = created.get("splits").get(0).get("transferTxnUid").asText();
    assertEquals(List.of(), path(detail(other).get("splits").get(0)));
  }

  @Test
  void categoryPathIsGivenPerLineInAMixedSplitOnPost() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String top = category("CANARY_HOME");
    String leaf = childCategory(top, "CANARY_POWER");

    JsonNode created =
        create(a, body("2024-03-01", -600, line(-100, leaf), line(-200), transfer(-300, b)));

    JsonNode lines = created.get("splits");
    assertEquals(List.of("CANARY_HOME", "CANARY_POWER"), path(lines.get(0)));
    assertEquals(List.of(), path(lines.get(1)));
    assertEquals(List.of(), path(lines.get(2)));
  }

  @Test
  void putReturnsTheCategoryPathOfTheNewCategoryAndNotTheOldOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String top = category("CANARY_HOME");
    String leaf = childCategory(top, "CANARY_POWER");
    String bills = category("CANARY_BILLS");
    JsonNode created = create(a, body("2024-03-01", -100, line(-100, leaf)));
    String lineUid = created.get("splits").get(0).get("uid").asText();

    JsonNode changed =
        update(
            created.get("uid").asText(),
            body("2024-03-01", -100, line(-100, bills).put("uid", lineUid)));
    assertEquals(List.of("CANARY_BILLS"), path(changed.get("splits").get(0)));

    JsonNode cleared =
        update(
            created.get("uid").asText(), body("2024-03-01", -100, line(-100).put("uid", lineUid)));
    assertEquals(List.of(), path(cleared.get("splits").get(0)));
  }

  // ---- 7. idempotent create: a client-chosen uid (issue 174) ------------------------------------

  private static final String MISSING_UID = "01890000-0000-7000-8000-0000000000a1";

  /** The rows a refused or repeated create must not change: {txn, txn_split, payee}. */
  private long[] rowCounts() throws SQLException {
    return new long[] {txnCount(), splitCount(), payeeCount()};
  }

  private void assertRowCounts(long[] expected) throws SQLException {
    assertEquals(expected[0], txnCount(), "txn rows");
    assertEquals(expected[1], splitCount(), "txn_split rows");
    assertEquals(expected[2], payeeCount(), "payee rows");
  }

  /** A fully specified single-line body, so each field can be changed on its own. */
  private ObjectNode fullBody(String payeeUid, String categoryUid) {
    ObjectNode n =
        body("2024-02-29", -1_500, line(-1_500, categoryUid).put("memo", "CANARY_MEMO_L"));
    return n.put("payeeUid", payeeUid)
        .put("number", "CANARY_NUMBER")
        .put("memo", "CANARY_MEMO")
        .put("clearedState", "uncleared")
        .put("voided", false);
  }

  private static ObjectNode withUid(ObjectNode n, String uid) {
    return n.put("uid", uid);
  }

  @Test
  void aClientUidIsUsedForTheNewTransaction() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();

    Resp r = post(a, withUid(simple("2024-03-01", -100), uid));

    assertEquals(201, r.status(), String.valueOf(r.body()));
    assertEquals(uid, r.body().get("uid").asText());
    assertTrue(txnExists(uid));
    assertEquals(uid, detail(uid).get("uid").asText());
    assertConsistent();
  }

  @Test
  void aLiteralVersion7UidIsAccepted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    Resp r = post(a, withUid(simple("2024-03-01", -100), MISSING_UID));

    assertEquals(201, r.status(), String.valueOf(r.body()));
    assertEquals(MISSING_UID, r.body().get("uid").asText());
  }

  @Test
  void anAbsentOrNullUidMakesTheServerChooseOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    JsonNode absent = create(a, simple("2024-03-01", -100));
    JsonNode explicitNull = create(a, simple("2024-03-01", -100).putNull("uid"));

    assertTrue(absent.get("uid").asText().matches("[0-9a-f-]{36}"));
    assertTrue(explicitNull.get("uid").asText().matches("[0-9a-f-]{36}"));
    assertNotEquals(absent.get("uid").asText(), explicitNull.get("uid").asText());
    assertEquals(2, txnCount());
  }

  @Test
  void aMalformedUidIsABadRequestNamingUidAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    long[] before = rowCounts();
    String good = Uid.next();
    List<JsonNode> bad = new ArrayList<>();
    bad.add(json.getNodeFactory().textNode(good.toUpperCase()));
    bad.add(json.getNodeFactory().textNode("550e8400-e29b-41d4-a716-446655440000")); // version 4
    bad.add(json.getNodeFactory().textNode("01890000-0000-7000-c000-0000000000a1")); // variant c
    bad.add(json.getNodeFactory().textNode(good.substring(1))); // too short
    bad.add(json.getNodeFactory().textNode(good + "0")); // too long
    bad.add(json.getNodeFactory().textNode(good.replace("-", ""))); // no dashes
    bad.add(json.getNodeFactory().textNode(""));
    bad.add(json.getNodeFactory().textNode("CANARY_NOT_A_UID"));
    bad.add(json.getNodeFactory().numberNode(42));
    bad.add(json.getNodeFactory().booleanNode(true));
    bad.add(json.createObjectNode());

    for (JsonNode value : bad) {
      ObjectNode in = simple("2024-03-01", -100);
      in.set("uid", value);
      assertError(post(a, in), 400, "BAD_REQUEST", "uid");
    }

    assertRowCounts(before);
  }

  @Test
  void theSameUidAndBodyAgainReturnsTheFirstResponseAndWritesNothingNew() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String bills = category("CANARY_BILLS");
    String uid = Uid.next();
    ObjectNode in = withUid(fullBody(p, bills), uid);

    Resp first = post(a, in);
    assertEquals(201, first.status(), String.valueOf(first.body()));
    long[] afterFirst = rowCounts();
    Resp again = post(a, in);
    Resp thirdTime = post(a, in);

    assertEquals(201, again.status(), String.valueOf(again.body()));
    assertEquals(first.body(), again.body(), "same response, version included");
    assertEquals(first.body(), thirdTime.body());
    assertRowCounts(afterFirst);
    assertEquals(1, num("select count(*) from txn where uid = ?", uid));
    assertConsistent();
  }

  @Test
  void aRetryOfAPostWithANewPayeeNameCreatesNoSecondPayeeAndKeepsThePayeeUid() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();
    ObjectNode in = withUid(simple("2024-03-01", -100).put("newPayeeName", "CANARY_NEW"), uid);
    long before = payeeCount();

    Resp first = post(a, in);
    Resp again = post(a, in);

    assertEquals(201, first.status(), String.valueOf(first.body()));
    assertEquals(201, again.status(), String.valueOf(again.body()));
    assertEquals(before + 1, payeeCount());
    assertEquals(1, num("select count(*) from payee where name = 'CANARY_NEW'"));
    assertEquals(first.body().get("payeeUid").asText(), again.body().get("payeeUid").asText());
    assertEquals(first.body(), again.body());
  }

  @Test
  void copiesOfOneCreateSentAtOnceWriteItOnceAndAllGetTheSameAnswer() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    ObjectNode in =
        withUid(
            body("2024-03-01", -700, transfer(-700, b)).put("newPayeeName", "CANARY_AT_ONCE"),
            Uid.next());
    long[] before = rowCounts();
    int copies = 6;
    ExecutorService pool = Executors.newFixedThreadPool(copies);
    try {
      // Every copy waits at the gate, so they reach the server together.
      CountDownLatch gate = new CountDownLatch(1);
      List<Future<Resp>> sent = new ArrayList<>();
      for (int i = 0; i < copies; i++) {
        sent.add(
            pool.submit(
                () -> {
                  gate.await();
                  return post(a, in);
                }));
      }
      gate.countDown();
      List<Resp> answers = new ArrayList<>();
      for (Future<Resp> f : sent) {
        answers.add(f.get(30, TimeUnit.SECONDS));
      }
      for (Resp r : answers) {
        assertEquals(201, r.status(), String.valueOf(r.body()));
        assertEquals(answers.get(0).body(), r.body());
      }
    } finally {
      pool.shutdownNow();
    }
    // One transaction and its other side, their two lines, one new payee.
    assertRowCounts(new long[] {before[0] + 2, before[1] + 2, before[2] + 1});
    assertEquals(1, num("select count(*) from payee where name = 'CANARY_AT_ONCE'"));
    assertConsistent();
  }

  @Test
  void aRetryOfATransferWritesOneOtherSideOnly() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String uid = Uid.next();
    ObjectNode in = withUid(body("2024-03-01", -700, transfer(-700, b)), uid);

    Resp first = post(a, in);
    assertEquals(201, first.status(), String.valueOf(first.body()));
    assertEquals(2, txnCount(), "the transaction and its other side");
    long[] afterFirst = rowCounts();
    Resp again = post(a, in);

    assertEquals(201, again.status(), String.valueOf(again.body()));
    assertEquals(first.body(), again.body());
    assertRowCounts(afterFirst);
    assertEquals(
        first.body().get("splits").get(0).get("transferTxnUid"),
        again.body().get("splits").get(0).get("transferTxnUid"));
    assertConsistent();
  }

  @Test
  void aRetryOfASplitTransactionWritesItsLinesOnce() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String bills = category("CANARY_BILLS");
    String uid = Uid.next();
    ObjectNode in =
        withUid(body("2024-03-01", -900, line(-400, bills), line(-200), transfer(-300, b)), uid);

    Resp first = post(a, in);
    assertEquals(201, first.status(), String.valueOf(first.body()));
    long[] afterFirst = rowCounts();
    Resp again = post(a, in);

    assertEquals(201, again.status(), String.valueOf(again.body()));
    assertEquals(first.body(), again.body());
    assertEquals(3, again.body().get("splits").size());
    assertRowCounts(afterFirst);
    assertConsistent();
  }

  /** Each variant changes one thing about the request; the same uid then means a different one. */
  @Test
  void theSameUidWithADifferentRequestIsUidInUseAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String other = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String p2 = payee("CANARY_PAYEE2");
    String bills = category("CANARY_BILLS");
    String power = category("CANARY_POWER");
    String uid = Uid.next();
    assertEquals(201, post(a, withUid(fullBody(p, bills), uid)).status());
    long[] before = rowCounts();

    List<String> names = new ArrayList<>();
    List<ObjectNode> variants = new ArrayList<>();
    names.add("date");
    variants.add(withUid(fullBody(p, bills), uid).put("postedOn", "2024-03-01"));
    names.add("amount");
    ObjectNode amount = withUid(fullBody(p, bills), uid).put("amountCents", -1_501);
    ((ObjectNode) amount.get("splits").get(0)).put("amountCents", -1_501);
    variants.add(amount);
    names.add("number");
    variants.add(withUid(fullBody(p, bills), uid).put("number", "CANARY_NUMBER2"));
    names.add("memo");
    variants.add(withUid(fullBody(p, bills), uid).put("memo", "CANARY_MEMO2"));
    names.add("clearedState");
    variants.add(withUid(fullBody(p, bills), uid).put("clearedState", "cleared"));
    names.add("voided");
    variants.add(withUid(fullBody(p, bills), uid).put("voided", true));
    names.add("payeeUid");
    variants.add(withUid(fullBody(p2, bills), uid));
    names.add("newPayeeName instead of payeeUid");
    variants.add(
        withUid(fullBody(p, bills), uid).putNull("payeeUid").put("newPayeeName", "CANARY_N"));
    names.add("split category");
    variants.add(withUid(fullBody(p, power), uid));
    names.add("split memo");
    ObjectNode lineMemo = withUid(fullBody(p, bills), uid);
    ((ObjectNode) lineMemo.get("splits").get(0)).put("memo", "CANARY_MEMO_L2");
    variants.add(lineMemo);
    names.add("split as transfer");
    variants.add(withUid(body("2024-02-29", -1_500, transfer(-1_500, other)), uid));

    for (int i = 0; i < variants.size(); i++) {
      assertError(post(a, variants.get(i)), 409, "UID_IN_USE", null);
      assertRowCounts(before);
      assertEquals(1, num("select count(*) from txn where uid = ?", uid), names.get(i));
    }
    // Another account in the path.
    assertError(post(other, withUid(fullBody(p, bills), uid)), 409, "UID_IN_USE", null);
    assertRowCounts(before);
    assertEquals(id("account", a), num("select account_id from txn where uid = ?", uid));
  }

  @Test
  void theSameUidWithADifferentSplitAmountOrTransferAccountIsUidInUse() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_CARD", "bank");
    String uid = Uid.next();
    assertEquals(
        201,
        post(a, withUid(body("2024-03-01", -900, line(-600), transfer(-300, b)), uid)).status());
    long[] before = rowCounts();

    assertError(
        post(a, withUid(body("2024-03-01", -900, line(-500), transfer(-400, b)), uid)),
        409,
        "UID_IN_USE",
        null);
    assertError(
        post(a, withUid(body("2024-03-01", -900, line(-600), transfer(-300, c)), uid)),
        409,
        "UID_IN_USE",
        null);
    assertRowCounts(before);
  }

  @Test
  void retryingTheOriginalBodyAfterAPutChangedTheTransactionIsUidInUse() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();
    ObjectNode in = withUid(simple("2024-03-01", -100), uid);
    JsonNode created = create(a, in);
    String lineUid = created.get("splits").get(0).get("uid").asText();
    ObjectNode edit = body("2024-03-01", -250, line(-250).put("uid", lineUid));
    update(uid, edit);
    long[] before = rowCounts();

    assertError(post(a, in), 409, "UID_IN_USE", null);

    assertRowCounts(before);
    assertEquals(-250, num("select amount_cents from txn where uid = ?", uid));
  }

  @Test
  void retryingAfterTheTransactionWasDeletedIsUidInUseAndItIsNotCreatedAgain() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();
    ObjectNode in = withUid(simple("2024-03-01", -100), uid);
    create(a, in);
    assertEquals(204, delete(uid).status());
    long[] before = rowCounts();

    assertError(post(a, in), 409, "UID_IN_USE", null);

    assertFalse(txnExists(uid));
    assertRowCounts(before);
    assertEquals(0, txnCount());
  }

  @Test
  void aUidOfATransactionMadeAnotherWayIsUidInUseUnlessTheBodyMatches() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String seeded = txn(a, "2024-03-01", "standard", -100);
    split(seeded, 0, -100, null);
    long[] before = rowCounts();

    // Seeded row (as an import would leave it): a body that is not it is refused.
    assertError(post(a, withUid(simple("2024-03-05", -999), seeded)), 409, "UID_IN_USE", null);
    assertRowCounts(before);

    // Created without a uid, then its uid used in a post.
    JsonNode made = create(a, simple("2024-03-02", -200));
    String madeUid = made.get("uid").asText();
    long[] afterMade = rowCounts();
    assertError(post(a, withUid(simple("2024-03-02", -201), madeUid)), 409, "UID_IN_USE", null);
    assertRowCounts(afterMade);
    Resp same = post(a, withUid(simple("2024-03-02", -200), madeUid));
    assertEquals(201, same.status(), String.valueOf(same.body()));
    assertEquals(made, same.body());
    assertRowCounts(afterMade);
  }

  @Test
  void aDeletedTransactionsUidIsCheckedLikeAnyCreateBeforeItIsUidInUse() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();
    create(a, withUid(simple("2024-03-01", -100), uid));
    assertEquals(204, delete(uid).status());
    long[] before = rowCounts();

    assertError(
        post(a, withUid(body("2024-03-01", -1_000, line(-999)), uid)),
        400,
        "SPLITS_DO_NOT_SUM",
        null);
    assertError(
        post(a, withUid(simple("2024-03-01", -100).put("payeeUid", Uid.next()), uid)),
        400,
        "UNKNOWN_REFERENCE",
        "payeeUid");
    // A valid request is refused, and the payee it would have made is not left behind.
    assertError(
        post(a, withUid(simple("2024-03-01", -100).put("newPayeeName", "CANARY_GONE"), uid)),
        409,
        "UID_IN_USE",
        null);

    assertRowCounts(before);
    assertFalse(txnExists(uid));
  }

  @Test
  void anEditThatKeepsOrRestoresTheValuesStillEndsReplay() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_CARD", "bank");

    // Lines replaced with equal ones: the values match, but the lines are not the ones made.
    String one = Uid.next();
    ObjectNode simpleIn = withUid(simple("2024-03-01", -100), one);
    create(a, simpleIn);
    update(one, simple("2024-03-01", -100));
    long[] before = rowCounts();
    assertError(post(a, simpleIn), 409, "UID_IN_USE", null);
    assertRowCounts(before);

    // A transfer retargeted and then pointed back: a new other side with the original values.
    String two = Uid.next();
    ObjectNode transferIn = withUid(body("2024-03-02", -700, transfer(-700, b)), two);
    create(a, transferIn);
    update(two, body("2024-03-02", -700, transfer(-700, c)));
    update(two, body("2024-03-02", -700, transfer(-700, b)));
    before = rowCounts();
    assertError(post(a, transferIn), 409, "UID_IN_USE", null);
    assertRowCounts(before);
    assertConsistent();
  }

  @Test
  void aRetryWithAnInvalidBodyIsRefusedLikeAnyCreate() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();
    create(a, withUid(simple("2024-03-01", -100), uid));
    long[] before = rowCounts();

    assertError(
        post(a, withUid(body("2024-03-01", -1_000, line(-999)), uid)),
        400,
        "SPLITS_DO_NOT_SUM",
        null);

    assertRowCounts(before);
  }

  @Test
  void aNewUidWhoseBodyIsInvalidWritesNothingAndTheUidStaysFree() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String uid = Uid.next();

    assertError(
        post(a, withUid(body("2024-03-01", -1_000, line(-999)), uid)),
        400,
        "SPLITS_DO_NOT_SUM",
        null);
    assertFalse(txnExists(uid));

    assertEquals(201, post(a, withUid(simple("2024-03-01", -100), uid)).status());
  }

  @Test
  void aPutWithAUidInTheBodyIsABadRequestAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode created = create(a, simple("2024-03-01", -100));
    String uid = created.get("uid").asText();
    long version = currentVersion(uid);
    long[] before = rowCounts();

    assertError(
        put(uid, withUid(simple("2024-03-01", -300), Uid.next())), 400, "BAD_REQUEST", "uid");
    assertError(put(uid, withUid(simple("2024-03-01", -300), uid)), 400, "BAD_REQUEST", "uid");

    assertRowCounts(before);
    assertEquals(version, currentVersion(uid));
    assertEquals(-100, num("select amount_cents from txn where uid = ?", uid));
  }

  @Test
  void aPutWithANullOrAbsentUidIsStillAccepted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    JsonNode created = create(a, simple("2024-03-01", -100));
    String uid = created.get("uid").asText();
    String lineUid = created.get("splits").get(0).get("uid").asText();

    update(uid, body("2024-03-01", -300, line(-300).put("uid", lineUid)).putNull("uid"));
    update(uid, body("2024-03-01", -400, line(-400).put("uid", lineUid)));

    assertEquals(-400, num("select amount_cents from txn where uid = ?", uid));
  }

  @Test
  void theOpenApiDescriptionListsAnOptionalUidOnTxnInput() throws Exception {
    JsonNode input = get("/api/openapi.json", 200).get("components").get("schemas").get("TxnInput");

    JsonNode uid = input.get("properties").get("uid");
    assertNotNull(uid, "TxnInput.uid");
    // A nullable string, as the other optional text fields render: {"type": ["string", "null"]}.
    List<String> types = new ArrayList<>();
    uid.get("type").forEach(n -> types.add(n.asText()));
    assertEquals(List.of("string", "null"), types);
    List<String> required = new ArrayList<>();
    input.get("required").forEach(n -> required.add(n.asText()));
    assertFalse(required.contains("uid"), "uid stays optional: " + required);
  }
}
