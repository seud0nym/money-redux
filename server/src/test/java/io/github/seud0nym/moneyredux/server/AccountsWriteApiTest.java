package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.AccountNumberEnvelope;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Create, update, close and reopen accounts. Synthetic data, canary strings. */
class AccountsWriteApiTest {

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

  @Test
  void wholeAccountNumbersAreOffRevealedOneByOneAndRemovedWhenTurnedOff() throws Exception {
    currency();
    Reply none = send("GET", "/api/book/account-numbers", "");
    assertEquals(409, none.status(), "the book's setup is not finished");
    assertEquals(409, send("PUT", "/api/book/account-numbers", "{\"keepFull\":true}").status());
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'CANARY_BOOK',"
            + " 'AUD')",
        Uid.next());
    JsonNode off = send("GET", "/api/book/account-numbers", "").body();
    assertFalse(off.get("keepFull").asBoolean());
    assertEquals(0, off.get("accounts").asInt());
    assertEquals(400, send("PUT", "/api/book/account-numbers", "{}").status());
    assertEquals(
        400, send("PUT", "/api/book/account-numbers", "{\"keepFull\":\"CANARY\"}").status());

    List<String> seen = listen();
    assertTrue(
        send("PUT", "/api/book/account-numbers", "{\"keepFull\":true}")
            .body()
            .get("keepFull")
            .asBoolean());
    String bookUid = book.dsl().select(BOOK.UID).from(BOOK).fetchOne(BOOK.UID);
    awaitMessageAbout(seen, bookUid);
    String body = body("CANARY_P", "bank", ",\"accountNumberLast4\":\"0042\"");
    String uid = create(body).body().get("uid").asText();
    String other = create(body("CANARY_Q", "bank", "")).body().get("uid").asText();
    setNumber(uid, "CANARY-12 0042");

    assertEquals(1, send("GET", "/api/book/account-numbers", "").body().get("accounts").asInt());
    JsonNode detail = send("GET", "/api/accounts/" + uid, "").body();
    assertTrue(detail.get("fullNumberKept").asBoolean());
    assertFalse(detail.toString().contains("CANARY-12"), "the detail only says there is one");
    assertFalse(send("GET", "/api/accounts/" + other, "").body().get("fullNumberKept").asBoolean());
    assertEquals(
        "CANARY-12 0042",
        send("GET", "/api/accounts/" + uid + "/number", "").body().get("accountNumber").asText());
    assertEquals(404, send("GET", "/api/accounts/" + other + "/number", "").status());
    assertEquals(404, send("GET", "/api/accounts/" + Uid.next() + "/number", "").status());

    // Another edit keeps the number; another ending is another account number.
    String edit = body("CANARY_R", "bank", ",\"accountNumberLast4\":\"0042\"");
    Reply kept = put(uid, detail.get("version").asLong(), edit);
    assertEquals(200, kept.status());
    assertTrue(kept.body().get("fullNumberKept").asBoolean());
    Reply changed = put(uid, kept.body().get("version").asLong(), edit.replace("0042", "0043"));
    assertEquals(200, changed.status());
    assertFalse(changed.body().get("fullNumberKept").asBoolean());

    setNumber(uid, "CANARY-12 0043");
    JsonNode removed = send("PUT", "/api/book/account-numbers", "{\"keepFull\":false}").body();
    assertFalse(removed.get("keepFull").asBoolean());
    assertEquals(0, removed.get("accounts").asInt());
    assertEquals(404, send("GET", "/api/accounts/" + uid + "/number", "").status());
    assertEquals(
        "0043", send("GET", "/api/accounts/" + uid, "").body().get("accountNumberLast4").asText());
  }

  @Test
  void aNumberThisBuildCannotReadIsAnErrorThatSaysNothingOfIt() throws Exception {
    currency();
    String uid = create(body("CANARY_P", "bank", "")).body().get("uid").asText();
    exec(
        "update account set account_number_secret = ? where uid = ?",
        "\u0001CANARY-of-a-later-version".getBytes(StandardCharsets.UTF_8),
        uid);
    Reply r = send("GET", "/api/accounts/" + uid + "/number", "");
    assertEquals(500, r.status());
    assertEquals("INTERNAL_ERROR", r.code());
  }

  private void setNumber(String uid, String number) throws SQLException {
    exec(
        "update account set account_number_secret = ? where uid = ?",
        AccountNumberEnvelope.seal(number),
        uid);
  }

  private Reply create(String body) throws Exception {
    return send("POST", "/api/accounts", body);
  }

  private Reply put(String uid, long version, String body) throws Exception {
    return send("PUT", "/api/accounts/" + uid + "?version=" + version, body);
  }

  /** A body with the required fields and {@code extra} (JSON members, leading comma included). */
  private static String body(String name, String kind, String extra) {
    return "{\"name\":\""
        + name
        + "\",\"kind\":\""
        + kind
        + "\",\"currencyCode\":\"AUD\",\"openedOn\":\"2020-01-01\",\"favourite\":false,"
        + "\"includeInForecast\":true,\"sortOrder\":0"
        + extra
        + "}";
  }

  private void currency() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('NZD', 2, 0, 1)");
  }

  private String created(String name, String kind, String extra) throws Exception {
    currency();
    Reply r = create(body(name, kind, extra));
    assertEquals(201, r.status(), String.valueOf(r.body()));
    return r.body().get("uid").asText();
  }

  private void txn(String accountUid) throws SQLException {
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, '2024-01-01', 'standard', 100, 'uncleared', 0)",
        Uid.next(),
        id("account", accountUid));
  }

  @Test
  void createMakesAnAccountWithDefaultsAndItsKindsGroup() throws Exception {
    currency();
    String g = Uid.next();
    exec("insert into account_group(uid, name, sort_order) values (?, 'CANARY_G', 1)", g);
    exec(
        "insert into account_kind_default(kind, account_group_id) values ('bank', ?)",
        id("account_group", g));

    Reply r =
        create(
            "{\"name\":\"CANARY_NEW\",\"kind\":\"bank\",\"currencyCode\":\"AUD\","
                + "\"openedOn\":\"2021-02-03\",\"notes\":\"CANARY_NOTE\"}");

    assertEquals(201, r.status());
    assertEquals("CANARY_NEW", r.body().get("name").asText());
    assertEquals(g, r.body().get("groupUid").asText());
    assertTrue(r.body().get("includeInForecast").asBoolean());
    assertFalse(r.body().get("favourite").asBoolean());
    assertEquals(0, r.body().get("balanceCents").asLong());
    assertTrue(r.body().get("version").asLong() > 0);
    Reply got = send("GET", "/api/accounts/" + r.body().get("uid").asText(), "");
    assertEquals("CANARY_NOTE", got.body().get("notes").asText());
  }

  @Test
  void createWithNullGroupHasNoGroupAndAssetsAreNotForecast() throws Exception {
    currency();
    Reply r =
        create(
            "{\"name\":\"CANARY_A\",\"kind\":\"asset\",\"currencyCode\":\"AUD\","
                + "\"openedOn\":\"2021-02-03\",\"groupUid\":null}");
    assertEquals(201, r.status());
    assertTrue(r.body().get("groupUid").isNull());
    assertFalse(r.body().get("includeInForecast").asBoolean());
  }

  @Test
  void updateReplacesEveryEditableFieldAndMovesTheVersion() throws Exception {
    String card = created("CANARY_CARD", "credit_card", "");
    String g = Uid.next();
    exec("insert into account_group(uid, name, sort_order) values (?, 'CANARY_G', 1)", g);
    String inst = Uid.next();
    exec("insert into institution(uid, name) values (?, 'CANARY_BANK')", inst);
    String prog = Uid.next();
    exec("insert into loyalty_program(uid, name, unit) values (?, 'CANARY_PROG', 'points')", prog);
    long v = send("GET", "/api/accounts/" + card, "").body().get("version").asLong();

    Reply r =
        put(
            card,
            v,
            body(
                "CANARY_RENAMED",
                "credit_card",
                ",\"groupUid\":\""
                    + g
                    + "\",\"institutionUid\":\""
                    + inst
                    + "\""
                    + ",\"closedOn\":\"2022-01-01\",\"accountNumberLast4\":\"1234\""
                    + ",\"creditLimitCents\":500000,\"minimumPaymentCents\":2500"
                    + ",\"paymentDueDay\":-1,\"annualRateE6\":19990000"
                    + ",\"loyaltyProgramUid\":\""
                    + prog
                    + "\",\"notes\":\"CANARY_N2\""));

    assertEquals(200, r.status(), String.valueOf(r.body()));
    JsonNode b = r.body();
    assertEquals("CANARY_RENAMED", b.get("name").asText());
    assertEquals(g, b.get("groupUid").asText());
    assertEquals(inst, b.get("institutionUid").asText());
    assertEquals("2022-01-01", b.get("closedOn").asText());
    assertTrue(b.get("closed").asBoolean());
    assertEquals("1234", b.get("accountNumberLast4").asText());
    assertEquals(500000, b.get("creditLimitCents").asLong());
    assertEquals(2500, b.get("minimumPaymentCents").asLong());
    assertEquals(-1, b.get("paymentDueDay").asLong());
    assertEquals(19990000, b.get("annualRateE6").asLong());
    assertEquals(prog, b.get("loyaltyProgramUid").asText());
    assertTrue(b.get("version").asLong() > v);
  }

  @Test
  void closingKeepsHistoryAndReopeningClearsTheDate() throws Exception {
    String a = created("CANARY_A", "bank", "");
    txn(a);
    long v = send("GET", "/api/accounts/" + a, "").body().get("version").asLong();

    Reply closed = put(a, v, body("CANARY_A", "bank", ",\"closedOn\":\"2023-01-01\""));
    assertEquals(200, closed.status());
    assertTrue(closed.body().get("closed").asBoolean());
    assertEquals(100, closed.body().get("balanceCents").asLong());

    Reply reopened = put(a, closed.body().get("version").asLong(), body("CANARY_A", "bank", ""));
    assertEquals(200, reopened.status());
    assertFalse(reopened.body().get("closed").asBoolean());
    assertNull(reopened.body().get("closedOn").textValue());
  }

  @Test
  void aStaleVersionIsRefusedAndNothingIsWritten() throws Exception {
    String a = created("CANARY_A", "bank", "");
    long v = send("GET", "/api/accounts/" + a, "").body().get("version").asLong();
    assertEquals(200, put(a, v, body("CANARY_B", "bank", "")).status());

    Reply stale = put(a, v, body("CANARY_C", "bank", ""));

    assertEquals(409, stale.status());
    assertEquals("STALE", stale.code());
    assertEquals("CANARY_B", send("GET", "/api/accounts/" + a, "").body().get("name").asText());
  }

  @Test
  void updateNeedsAVersionAndAKnownAccount() throws Exception {
    String a = created("CANARY_A", "bank", "");
    Reply none = send("PUT", "/api/accounts/" + a, body("CANARY_A", "bank", ""));
    assertEquals(400, none.status());
    assertEquals("version", none.param("field"));
    assertEquals(404, put(Uid.next(), 1, body("CANARY_A", "bank", "")).status());
  }

  @Test
  void kindCannotChange() throws Exception {
    String a = created("CANARY_A", "bank", "");
    long v = send("GET", "/api/accounts/" + a, "").body().get("version").asLong();
    Reply r = put(a, v, body("CANARY_A", "cash", ""));
    assertEquals(400, r.status());
    assertEquals("ACCOUNT_KIND_FIXED", r.code());
  }

  @Test
  void currencyCannotChangeOnceThereIsATransaction() throws Exception {
    String empty = created("CANARY_E", "bank", "");
    String used = created("CANARY_U", "bank", "");
    txn(used);
    String nzd = body("CANARY_U", "bank", "").replace("\"AUD\"", "\"NZD\"");
    long vu = send("GET", "/api/accounts/" + used, "").body().get("version").asLong();
    Reply refused = put(used, vu, nzd);
    assertEquals(400, refused.status());
    assertEquals("ACCOUNT_CURRENCY_LOCKED", refused.code());

    long ve = send("GET", "/api/accounts/" + empty, "").body().get("version").asLong();
    Reply ok = put(empty, ve, body("CANARY_E", "bank", "").replace("\"AUD\"", "\"NZD\""));
    assertEquals(200, ok.status());
    assertEquals("NZD", ok.body().get("currency").asText());
    assertFalse(ok.body().get("currencyLocked").asBoolean());
    assertTrue(send("GET", "/api/accounts/" + used, "").body().get("currencyLocked").asBoolean());
  }

  @Test
  void currencyCannotChangeOnceThereIsAStatement() throws Exception {
    String a = created("CANARY_S", "bank", "");
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status) values ('"
            + Uid.next()
            + "', (select id from account where uid = ?), '2024-12-31', 0, 100, 'open')",
        a);
    JsonNode before = send("GET", "/api/accounts/" + a, "").body();
    assertTrue(before.get("currencyLocked").asBoolean());

    Reply refused =
        put(
            a,
            before.get("version").asLong(),
            body("CANARY_S", "bank", "").replace("\"AUD\"", "\"NZD\""));

    assertEquals(400, refused.status());
    assertEquals("ACCOUNT_CURRENCY_LOCKED", refused.code());
  }

  @Test
  void theCurrencyOfAnAccountFromMoneyCannotChangeEvenWithNoTransaction() throws Exception {
    String a = created("CANARY_M", "bank", "");
    exec("update account set mny_id = 7 where uid = ?", a);
    JsonNode before = send("GET", "/api/accounts/" + a, "").body();
    assertTrue(before.get("currencyLocked").asBoolean());
    long v = before.get("version").asLong();

    Reply refused = put(a, v, body("CANARY_M", "bank", "").replace("\"AUD\"", "\"NZD\""));

    assertEquals(400, refused.status());
    assertEquals("ACCOUNT_CURRENCY_LOCKED", refused.code());
    assertEquals("currencyCode", refused.param("field"));
    assertEquals(before, send("GET", "/api/accounts/" + a, "").body());
    // The rest of the account can still be edited.
    assertEquals(200, put(a, v, body("CANARY_N", "bank", "")).status());
  }

  @Test
  void cardOnlyAndKindRestrictedFieldsAreRefusedWithTheirKind() throws Exception {
    currency();
    String[][] cases = {
      {"bank", ",\"creditLimitCents\":1", "creditLimitCents"},
      {"bank", ",\"minimumPaymentCents\":1", "minimumPaymentCents"},
      {"cash", ",\"paymentDueDay\":5", "paymentDueDay"},
      {"loan", ",\"annualRateE6\":1", "annualRateE6"},
      {"investment", ",\"annualRateE6\":1", "annualRateE6"},
      {"bank", ",\"relatedAccountUid\":\"" + Uid.next() + "\"", "relatedAccountUid"},
    };
    for (String[] c : cases) {
      Reply r = create(body("CANARY_" + c[2] + c[0], c[0], c[1]));
      assertEquals(400, r.status(), c[2]);
      assertEquals("ACCOUNT_FIELD_NOT_ALLOWED", r.code());
      assertEquals(c[2], r.param("field"));
      assertEquals(c[0], r.param("kind"));
    }
  }

  @Test
  void fieldValuesAreChecked() throws Exception {
    currency();
    String[][] cases = {
      {",\"paymentDueDay\":0", "paymentDueDay", "credit_card"},
      {",\"paymentDueDay\":32", "paymentDueDay", "credit_card"},
      {",\"creditLimitCents\":-1", "creditLimitCents", "credit_card"},
      {",\"minimumPaymentCents\":-1", "minimumPaymentCents", "credit_card"},
      {",\"accountNumberLast4\":\"12345\"", "accountNumberLast4", "bank"},
      {",\"closedOn\":\"2020-02-30\"", "closedOn", "bank"},
      {",\"creditLimitCents\":1.5", "creditLimitCents", "credit_card"},
    };
    for (String[] c : cases) {
      Reply r = create(body("CANARY_V", c[2], c[0]));
      assertEquals(400, r.status(), c[0]);
      assertEquals("BAD_REQUEST", r.code());
      assertEquals(c[1], r.param("field"));
    }
    assertEquals(400, create(body("CANARY_V", "savings", "")).status());
    assertEquals(400, create(body("   ", "bank", "")).status());
    assertEquals(400, create(body("CANARY_V", "bank", "").replace("\"AUD\"", "\"ZZZ\"")).status());
  }

  @Test
  void closedBeforeOpenedIsRefused() throws Exception {
    currency();
    Reply r = create(body("CANARY_D", "bank", ",\"closedOn\":\"2019-12-31\""));
    assertEquals(400, r.status());
    assertEquals("ACCOUNT_CLOSED_BEFORE_OPENED", r.code());
    // On the opening day is allowed.
    assertEquals(201, create(body("CANARY_D", "bank", ",\"closedOn\":\"2020-01-01\"")).status());
  }

  @Test
  void relatedAccountMustExistAndCannotBeTheAccountItself() throws Exception {
    String cash = created("CANARY_CASH", "bank", "");
    String inv = created("CANARY_INV", "investment", ",\"relatedAccountUid\":\"" + cash + "\"");
    assertEquals(
        cash, send("GET", "/api/accounts/" + inv, "").body().get("relatedAccountUid").asText());

    long v = send("GET", "/api/accounts/" + inv, "").body().get("version").asLong();
    Reply self =
        put(inv, v, body("CANARY_INV", "investment", ",\"relatedAccountUid\":\"" + inv + "\""));
    assertEquals(400, self.status());
    assertEquals("ACCOUNT_RELATED_SELF", self.code());

    Reply unknown =
        put(
            inv,
            v,
            body("CANARY_INV", "investment", ",\"relatedAccountUid\":\"" + Uid.next() + "\""));
    assertEquals(400, unknown.status());
    assertEquals("UNKNOWN_REFERENCE", unknown.code());
    assertEquals("relatedAccountUid", unknown.param("field"));
  }

  @Test
  void unknownGroupInstitutionAndProgramAreRefused() throws Exception {
    currency();
    for (String f : new String[] {"groupUid", "institutionUid", "loyaltyProgramUid"}) {
      Reply r = create(body("CANARY_X", "credit_card", ",\"" + f + "\":\"" + Uid.next() + "\""));
      assertEquals(400, r.status(), f);
      assertEquals("UNKNOWN_REFERENCE", r.code());
      assertEquals(f, r.param("field"));
    }
  }

  @Test
  void aDuplicateNameIsAConflictOnCreateAndUpdate() throws Exception {
    created("CANARY_ONE", "bank", "");
    String two = created("CANARY_TWO", "bank", "");
    Reply dup = create(body("canary_one", "bank", ""));
    assertEquals(409, dup.status());
    assertEquals("CONFLICT", dup.code());
    long v = send("GET", "/api/accounts/" + two, "").body().get("version").asLong();
    assertEquals(409, put(two, v, body("CANARY_ONE", "bank", "")).status());
    // Keeping its own name is not a clash.
    assertEquals(200, put(two, v, body("CANARY_TWO", "bank", ",\"notes\":\"x\"")).status());
  }

  @Test
  void unknownPropertiesAndBadBodiesAreRefused() throws Exception {
    currency();
    assertEquals(
        400, create(body("CANARY_P", "bank", ",\"accountNumberSecret\":\"CANARY_S\"")).status());
    assertEquals(400, create("[]").status());
    HttpRequest r =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/accounts"))
            .header("Content-Type", "text/plain")
            .POST(HttpRequest.BodyPublishers.ofString(body("CANARY_P", "bank", "")))
            .build();
    assertEquals(415, http.send(r, HttpResponse.BodyHandlers.ofString()).statusCode());
  }

  @Test
  void aWriteRollsBackAsAWholeWhenARuleFails() throws Exception {
    String a = created("CANARY_A", "bank", "");
    long v = send("GET", "/api/accounts/" + a, "").body().get("version").asLong();
    Reply r = put(a, v, body("CANARY_CHANGED", "bank", ",\"closedOn\":\"2019-01-01\""));
    assertEquals(400, r.status());
    Reply after = send("GET", "/api/accounts/" + a, "");
    assertEquals("CANARY_A", after.body().get("name").asText());
    assertEquals(v, after.body().get("version").asLong());
  }

  @Test
  void changesAreAnnouncedToOtherWindows() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    HttpClient ws = HttpClient.newHttpClient();
    ws.newWebSocketBuilder()
        .buildAsync(
            URI.create("ws://127.0.0.1:" + app.port() + "/api/ws"),
            new WebSocket.Listener() {
              @Override
              public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                seen.add(data.toString());
                w.request(1);
                return null;
              }
            })
        .get(5, TimeUnit.SECONDS)
        .request(1);
    // The handshake can finish before the server has added the window. The book's state is what
    // it sends once it has, so wait for that before changing anything.
    long connected = System.currentTimeMillis() + 5_000;
    while (seen.isEmpty() && System.currentTimeMillis() < connected) {
      Thread.sleep(10);
    }
    assertFalse(seen.isEmpty());
    String a = created("CANARY_W", "bank", "");
    long v = send("GET", "/api/accounts/" + a, "").body().get("version").asLong();
    put(a, v, body("CANARY_W2", "bank", ""));
    long deadline = System.currentTimeMillis() + 5_000;
    while (seen.stream().filter(m -> m.contains("\"entity\":\"account\"")).count() < 2
        && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    List<String> account = seen.stream().filter(m -> m.contains("\"entity\":\"account\"")).toList();
    assertEquals(2, account.size(), seen.toString());
    assertTrue(account.get(0).contains("\"action\":\"created\"") && account.get(0).contains(a));
    assertTrue(account.get(1).contains("\"action\":\"updated\""));
    assertFalse(account.toString().contains("CANARY"));
  }

  // ---- linking a cash account to an investment account (issue #455) ----------------------------

  private static String linkedTo(String uid) {
    return ",\"relatedAccountUid\":\"" + uid + "\"";
  }

  private boolean inForecast(String uid) throws Exception {
    return account(uid).get("includeInForecast").asBoolean();
  }

  private long version(String uid) throws Exception {
    return account(uid).get("version").asLong();
  }

  private Reply link(String investment, String name, String cash) throws Exception {
    Reply r = put(investment, version(investment), body(name, "investment", linkedTo(cash)));
    assertEquals(200, r.status(), String.valueOf(r.body()));
    return r;
  }

  /** The messages a window receives from now on. */
  private List<String> listen() throws Exception {
    List<String> seen = new CopyOnWriteArrayList<>();
    HttpClient.newHttpClient()
        .newWebSocketBuilder()
        .buildAsync(
            URI.create("ws://127.0.0.1:" + app.port() + "/api/ws"),
            new WebSocket.Listener() {
              @Override
              public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                seen.add(data.toString());
                w.request(1);
                return null;
              }
            })
        .get(5, TimeUnit.SECONDS)
        .request(1);
    long deadline = System.currentTimeMillis() + 5_000;
    while (seen.isEmpty() && System.currentTimeMillis() < deadline) {
      Thread.sleep(10);
    }
    assertFalse(seen.isEmpty());
    return seen;
  }

  private List<JsonNode> accountMessages(List<String> seen) throws Exception {
    List<JsonNode> out = new ArrayList<>();
    for (String m : seen) {
      JsonNode n = json.readTree(m);
      if (n.path("entity").asText().equals("account")) {
        out.add(n);
      }
    }
    return out;
  }

  /** Waits for the message about {@code uid}: every earlier change's messages are in by then. */
  private void awaitMessageAbout(List<String> seen, String uid) throws Exception {
    long deadline = System.currentTimeMillis() + 5_000;
    while (seen.stream().noneMatch(m -> m.contains(uid)) && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(seen.stream().anyMatch(m -> m.contains(uid)), "the marker's message");
  }

  private JsonNode change(String uid, String action) throws Exception {
    return json.readTree(
        "{\"type\":\"change\",\"entity\":\"account\",\"uid\":\""
            + uid
            + "\",\"action\":\""
            + action
            + "\"}");
  }

  @Test
  void creatingAnInvestmentAccountLinkedToACashAccountLeavesItOutOfTheForecast() throws Exception {
    for (String kind : new String[] {"bank", "cash"}) {
      String cash = created("CANARY_CASH_" + kind, kind, "");
      long v = version(cash);
      assertTrue(inForecast(cash));

      created("CANARY_INV_" + kind, "investment", linkedTo(cash));

      assertFalse(inForecast(cash), kind);
      assertTrue(version(cash) > v, "the version moves");
    }
  }

  @Test
  void linkingACashAccountOnUpdateLeavesItOutAndOnlyTheNewlyLinkedOne() throws Exception {
    String first = created("CANARY_FIRST", "bank", "");
    String second = created("CANARY_SECOND", "cash", "");
    String inv = created("CANARY_INV", "investment", "");

    link(inv, "CANARY_INV", first);
    assertFalse(inForecast(first));
    assertTrue(inForecast(second));
    long v = version(first);

    link(inv, "CANARY_INV", second);
    assertFalse(inForecast(second));
    assertFalse(inForecast(first), "unlinking does not put it back");
    assertEquals(v, version(first));
  }

  @Test
  void savingTheSameLinkAgainLeavesTheUsersSettingAlone() throws Exception {
    String cash = created("CANARY_CASH", "bank", "");
    String inv = created("CANARY_INV", "investment", linkedTo(cash));
    assertFalse(inForecast(cash));
    Reply on = put(cash, version(cash), body("CANARY_CASH", "bank", ""));
    assertEquals(200, on.status(), String.valueOf(on.body()));
    assertTrue(inForecast(cash), "the user can turn it on again");
    long v = version(cash);

    link(inv, "CANARY_INV", cash);

    assertTrue(inForecast(cash));
    assertEquals(v, version(cash));
  }

  @Test
  void aLinkTheCashAccountAlreadyHoldsIsNotANewLink() throws Exception {
    String cash = created("CANARY_CASH", "bank", "");
    String inv = created("CANARY_INV", "investment", "");
    exec("update account set related_account_id = ? where uid = ?", id("account", inv), cash);
    long v = version(cash);

    link(inv, "CANARY_INV", cash);

    assertTrue(inForecast(cash));
    assertEquals(v, version(cash));
  }

  @Test
  void linkingACreditCardLeavesItInTheForecast() throws Exception {
    String card = created("CANARY_CARD", "credit_card", "");
    String other = created("CANARY_CARD_TWO", "credit_card", "");
    long v = version(card);
    long vo = version(other);

    String inv = created("CANARY_INV", "investment", linkedTo(card));
    link(inv, "CANARY_INV", other);

    assertTrue(inForecast(card));
    assertTrue(inForecast(other));
    assertEquals(v, version(card));
    assertEquals(vo, version(other));
  }

  @Test
  void aRefusedSaveWithANewLinkLeavesTheCashAccountAlone() throws Exception {
    String cash = created("CANARY_CASH", "bank", "");
    String inv = created("CANARY_INV", "investment", "");
    long v = version(cash);
    long vi = version(inv);

    assertEquals(409, create(body("CANARY_INV", "investment", linkedTo(cash))).status());
    assertEquals(409, put(inv, vi - 1, body("CANARY_INV", "investment", linkedTo(cash))).status());
    assertEquals(
        400,
        put(
                inv,
                vi,
                body("CANARY_INV", "investment", linkedTo(cash) + ",\"closedOn\":\"2019-12-31\""))
            .status());

    assertTrue(inForecast(cash));
    assertEquals(v, version(cash));
  }

  @Test
  void aNewLinkAnnouncesTheCashAccountAsUpdatedToo() throws Exception {
    String first = created("CANARY_FIRST", "bank", "");
    String second = created("CANARY_SECOND", "cash", "");
    List<String> seen = listen();

    String inv = created("CANARY_INV", "investment", linkedTo(first));
    link(inv, "CANARY_INV", second);
    String marker = created("CANARY_MARKER", "asset", "");
    awaitMessageAbout(seen, marker);

    List<JsonNode> got = accountMessages(seen);
    assertEquals(5, got.size(), seen.toString());
    assertEquals(
        Set.of(change(inv, "created"), change(first, "updated")), Set.copyOf(got.subList(0, 2)));
    assertEquals(
        Set.of(change(inv, "updated"), change(second, "updated")), Set.copyOf(got.subList(2, 4)));
    assertEquals(change(marker, "created"), got.get(4));
  }

  @Test
  void aCashAccountAlreadyLeftOutKeepsItsVersionWhenLinked() throws Exception {
    String cash = created("CANARY_CASH", "bank", "");
    exec("update account set include_in_forecast = 0 where uid = ?", cash);
    long v = version(cash);
    List<String> seen = listen();

    String inv = created("CANARY_INV", "investment", linkedTo(cash));
    String marker = created("CANARY_MARKER", "asset", "");
    awaitMessageAbout(seen, marker);

    assertFalse(inForecast(cash));
    assertEquals(v, version(cash));
    assertEquals(List.of(change(inv, "created"), change(marker, "created")), accountMessages(seen));
  }

  // ---- values an import leaves (issue #387)
  // -------------------------------------------------------

  @Test
  void anImportedRelatedAccountAndLongNotesCanBeSentBackUnchanged() throws Exception {
    String inv = created("CANARY_INV", "investment", "");
    String cash = created("CANARY_CASH", "cash", "");
    String other = created("CANARY_OTHER", "bank", "");
    String longNotes = "CANARY".repeat(1_000);
    exec(
        "update account set related_account_id = ?, notes = ? where uid = ?",
        id("account", inv),
        longNotes,
        cash);
    String kept = ",\"relatedAccountUid\":\"" + inv + "\",\"notes\":\"" + longNotes + "\"";
    long v = account(cash).get("version").asLong();

    Reply r =
        put(
            cash,
            v,
            body("CANARY_CASH", "cash", kept).replace("\"favourite\":false", "\"favourite\":true"));

    assertEquals(200, r.status(), String.valueOf(r.body()));
    assertTrue(r.body().get("favourite").asBoolean());
    assertEquals(inv, r.body().get("relatedAccountUid").asText());
    assertEquals(longNotes, r.body().get("notes").asText());

    v = r.body().get("version").asLong();
    Reply moved =
        put(cash, v, body("CANARY_CASH", "cash", ",\"relatedAccountUid\":\"" + other + "\""));
    assertEquals("ACCOUNT_FIELD_NOT_ALLOWED", moved.code());
    Reply grown = put(cash, v, body("CANARY_CASH", "cash", ",\"notes\":\"" + longNotes + "x\""));
    assertBad(grown, "notes", "changed long notes");
  }

  // ---- statement day and payment rule (issue #260) ---------------------------------------------

  private static final String RULE = ",\"paymentRule\":\"statement_balance\"";

  private JsonNode account(String uid) throws Exception {
    return send("GET", "/api/accounts/" + uid, "").body();
  }

  private static void assertBad(Reply r, String field, String sent) {
    assertEquals(400, r.status(), sent);
    assertEquals("BAD_REQUEST", r.code(), sent);
    assertEquals(field, r.param("field"), sent);
  }

  @Test
  void aCardKeepsItsStatementDayAndPaymentRule() throws Exception {
    for (int day : new int[] {1, 31, -1}) {
      String uid = created("CANARY_CARD" + day, "credit_card", ",\"statementDay\":" + day + RULE);
      assertEquals(day, account(uid).get("statementDay").asInt());
      assertEquals("statement_balance", account(uid).get("paymentRule").asText());
    }
    String dayOnly = created("CANARY_DAY", "credit_card", ",\"statementDay\":15");
    assertEquals(15, account(dayOnly).get("statementDay").asInt());
    assertTrue(account(dayOnly).get("paymentRule").isNull());
    String neither =
        created("CANARY_NONE", "credit_card", ",\"statementDay\":null,\"paymentRule\":null");
    assertTrue(account(neither).get("statementDay").isNull());
    assertTrue(account(neither).get("paymentRule").isNull());
  }

  @Test
  void anUpdateSetsTheStatementFieldsAndLeavingThemOutClearsThem() throws Exception {
    String a = created("CANARY_CARD", "credit_card", "");
    Reply set =
        put(
            a,
            account(a).get("version").asLong(),
            body("CANARY_CARD", "credit_card", ",\"statementDay\":28" + RULE));
    assertEquals(200, set.status(), String.valueOf(set.body()));
    assertEquals(28, set.body().get("statementDay").asInt());
    assertEquals("statement_balance", set.body().get("paymentRule").asText());

    Reply cleared =
        put(a, set.body().get("version").asLong(), body("CANARY_CARD", "credit_card", ""));

    assertEquals(200, cleared.status(), String.valueOf(cleared.body()));
    assertTrue(cleared.body().get("statementDay").isNull());
    assertTrue(cleared.body().get("paymentRule").isNull());
  }

  @Test
  void statementFieldsAreRefusedOnAccountsThatAreNotCards() throws Exception {
    currency();
    String[][] cases = {{",\"statementDay\":5", "statementDay"}, {RULE, "paymentRule"}};
    for (String kind : new String[] {"bank", "cash", "asset", "liability", "loan", "investment"}) {
      for (String[] c : cases) {
        Reply r = create(body("CANARY_" + kind, kind, c[0]));
        assertEquals(400, r.status(), kind + c[1]);
        assertEquals("ACCOUNT_FIELD_NOT_ALLOWED", r.code());
        assertEquals(c[1], r.param("field"));
        assertEquals(kind, r.param("kind"));
      }
    }
    String a = created("CANARY_A", "bank", "");
    Reply update =
        put(a, account(a).get("version").asLong(), body("CANARY_A", "bank", cases[0][0]));
    assertEquals("ACCOUNT_FIELD_NOT_ALLOWED", update.code());
  }

  @Test
  void badStatementDaysAndPaymentRulesAreRefusedAndNothingIsWritten() throws Exception {
    String a = created("CANARY_CARD", "credit_card", "");
    long v = account(a).get("version").asLong();
    String[][] cases = {
      {",\"statementDay\":0", "statementDay"},
      {",\"statementDay\":32", "statementDay"},
      {",\"statementDay\":-2", "statementDay"},
      {",\"statementDay\":1.5", "statementDay"},
      {",\"statementDay\":5,\"paymentRule\":\"CANARY_RULE\"", "paymentRule"},
      {",\"statementDay\":5,\"paymentRule\":\"\"", "paymentRule"},
      // Reserved in the schema, not accepted by the API yet.
      {",\"statementDay\":5,\"paymentRule\":\"minimum\"", "paymentRule"},
      // A rule needs a day.
      {RULE, "statementDay"},
    };
    for (String[] c : cases) {
      assertBad(create(body("CANARY_NEW", "credit_card", c[0])), c[1], c[0]);
      assertBad(put(a, v, body("CANARY_CARD", "credit_card", c[0])), c[1], c[0]);
    }
    assertEquals(v, account(a).get("version").asLong());
  }
}
