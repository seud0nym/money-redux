package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The investments API (issue 35): GET /api/investments, POST /api/securities/{uid}/prices and POST
 * /api/accounts/{uid}/valuations over a seeded book. Synthetic data, canary strings. Quantities are
 * e8 (1 unit = 100_000_000), prices e10 (1 cent per unit = 100_000_000), so a price of 1234 cents
 * per unit is {@code cents(1234)}.
 */
class InvestmentsApiTest {

  private static final String[] CANARIES = {
    "CANARY_SHARES", "CANARY_FUND", "CANARY_SYM", "CANARY_MEMO", "CANARY_PROP", "CANARY_CASH"
  };
  private static final long U = 100_000_000L; // one unit, e8
  private static final long MAX_CENTS = (1L << 53) - 1; // the largest the API takes
  private static final Map<String, Integer> MINOR = Map.of("AUD", 2, "USD", 2, "JPY", 0, "KWD", 3);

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
    return count("select id from " + table + " where uid = ?", uid);
  }

  /** The first column of the first row of a query, as a long. */
  private long count(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** Price in e10 for a price given in cents (minor units) per unit. */
  private static long cents(long priceCents) {
    return priceCents * 100_000_000L;
  }

  private void currency(String code) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values (?, ?, 0, 1)",
        code,
        MINOR.get(code));
  }

  private String account(
      String name,
      String kind,
      String currency,
      boolean valueOnly,
      int sortOrder,
      String closedOn,
      String relatedUid)
      throws SQLException {
    currency(currency);
    String uid = Uid.next();
    Long related = relatedUid == null ? null : id("account", relatedUid);
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, closed_on,"
            + " related_account_id, is_value_only, is_favourite, include_in_forecast, sort_order)"
            + " values (?, ?, ?, ?, '2000-01-01', ?, ?, ?, 0, 1, ?)",
        uid,
        name,
        kind,
        currency,
        closedOn,
        related,
        valueOnly ? 1 : 0,
        sortOrder);
    return uid;
  }

  private String account(String name, String kind) throws SQLException {
    return account(name, kind, "AUD", false, 0, null, null);
  }

  private String valueOnly(String name, String kind) throws SQLException {
    return account(name, kind, "AUD", true, 0, null, null);
  }

  private String security(String name, String symbol, String currency) throws SQLException {
    currency(currency);
    String uid = Uid.next();
    exec(
        "insert into security(uid, name, symbol, kind, currency_code)"
            + " values (?, ?, ?, 'share', ?)",
        uid,
        name,
        symbol,
        currency);
    return uid;
  }

  private String security(String name) throws SQLException {
    return security(name, null, "AUD");
  }

  private void price(String securityUid, String date, long priceE10, String source)
      throws SQLException {
    exec(
        "insert into security_price(security_id, as_of, price_e10, source) values (?, ?, ?, ?)",
        id("security", securityUid),
        date,
        priceE10,
        source);
  }

  private void price(String securityUid, String date, long priceE10) throws SQLException {
    price(securityUid, date, priceE10, "import");
  }

  private void splitOf(String securityUid, String date, long newUnits, long oldUnits)
      throws SQLException {
    exec(
        "insert into security_split(uid, security_id, effective_on, new_units, old_units)"
            + " values (?, ?, ?, ?, ?)",
        Uid.next(),
        id("security", securityUid),
        date,
        newUnits,
        oldUnits);
  }

  private String txn(String accountUid, String date, String kind, long cents, int isVoid)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, ?, ?, ?, 'cleared', ?)",
        uid,
        id("account", accountUid),
        date,
        kind,
        cents,
        isVoid);
    return uid;
  }

  private String cash(String accountUid, String date, long cents) throws SQLException {
    return txn(accountUid, date, "standard", cents, 0);
  }

  /** An investment txn with its investment_txn row (amount 0: the cash is elsewhere). */
  private String inv(
      String accountUid,
      String date,
      String securityUid,
      String activity,
      Long quantityE8,
      long totalCents,
      int isVoid)
      throws SQLException {
    String uid = txn(accountUid, date, "investment", 0, isVoid);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, quantity_e8, total_cents)"
            + " values (?, ?, ?, ?, ?)",
        id("txn", uid),
        securityUid == null ? null : id("security", securityUid),
        activity,
        quantityE8,
        totalCents);
    return uid;
  }

  private String inv(
      String accountUid, String date, String securityUid, String activity, long quantityE8)
      throws SQLException {
    return inv(accountUid, date, securityUid, activity, quantityE8, 0, 0);
  }

  /** A buy of quantityE8 for totalCents, with the lot it opens (cost null: from the txn). */
  private long buyLot(
      String accountUid,
      String date,
      String securityUid,
      long quantityE8,
      long totalCents,
      Long lotCostCents)
      throws SQLException {
    String buy = inv(accountUid, date, securityUid, "buy", quantityE8, totalCents, 0);
    return lot(accountUid, securityUid, buy, date, quantityE8, lotCostCents);
  }

  private long lot(
      String accountUid,
      String securityUid,
      String openTxnUid,
      String openedOn,
      long quantityE8,
      Long costCents)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into investment_lot(uid, account_id, security_id, open_txn_id, opened_on,"
            + " quantity_e8, cost_cents) values (?, ?, ?, ?, ?, ?, ?)",
        uid,
        id("account", accountUid),
        id("security", securityUid),
        openTxnUid == null ? null : id("txn", openTxnUid),
        openedOn,
        quantityE8,
        costCents);
    return id("investment_lot", uid);
  }

  private void dispose(long lotId, String closeTxnUid, String closedOn, long quantityE8)
      throws SQLException {
    exec(
        "insert into lot_disposal(uid, lot_id, close_txn_id, closed_on, quantity_e8)"
            + " values (?, ?, ?, ?, ?)",
        Uid.next(),
        lotId,
        closeTxnUid == null ? null : id("txn", closeTxnUid),
        closedOn,
        quantityE8);
  }

  // ---- HTTP helpers ----------------------------------------------------------------------------

  private void assertLogHasNoCanary() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
  }

  private HttpResponse<String> send(String method, String path, String contentType, String body)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .method(method, HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
    if (contentType != null) {
      b.header("Content-Type", contentType);
    }
    return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode get(String path, int expectedStatus) throws Exception {
    HttpResponse<String> r = send("GET", path, null, null);
    assertEquals(expectedStatus, r.statusCode(), "status of " + path);
    assertLogHasNoCanary();
    return json.readTree(r.body());
  }

  private JsonNode post(String path, String body, int expectedStatus) throws Exception {
    return post(path, "application/json", body, expectedStatus);
  }

  private JsonNode post(String path, String contentType, String body, int expectedStatus)
      throws Exception {
    HttpResponse<String> r = send("POST", path, contentType, body);
    assertEquals(expectedStatus, r.statusCode(), "status of POST " + path + " " + body);
    assertLogHasNoCanary();
    if (expectedStatus >= 400) {
      assertFalse(r.body().contains("CANARY"), "error body must not echo request values");
    }
    return json.readTree(r.body());
  }

  private void assertBadRequest(JsonNode e, String field, String what) {
    assertEquals("BAD_REQUEST", e.get("code").asText(), what);
    assertEquals(field, e.get("params").get("field").asText(), what);
  }

  private JsonNode investments() throws Exception {
    return get("/api/investments", 200);
  }

  private JsonNode accountOf(String uid) throws Exception {
    for (JsonNode a : investments().get("accounts")) {
      if (uid.equals(a.get("uid").asText())) {
        return a;
      }
    }
    throw new AssertionError("account not listed: " + uid);
  }

  private static JsonNode holdingOf(JsonNode account, String securityUid) {
    for (JsonNode h : account.get("holdings")) {
      if (securityUid.equals(h.get("securityUid").asText())) {
        return h;
      }
    }
    throw new AssertionError("holding not listed: " + securityUid);
  }

  private JsonNode holding(String accountUid, String securityUid) throws Exception {
    return holdingOf(accountOf(accountUid), securityUid);
  }

  private static boolean isNull(JsonNode node, String field) {
    JsonNode n = node.get(field);
    return n == null || n.isNull();
  }

  /** A figure as the API sends it: a quantity or price as a decimal string, cents as a number. */
  private static void assertCents(long expected, JsonNode node, String field) {
    assertFalse(isNull(node, field), field + " must not be null");
    boolean scaled = field.endsWith("E8") || field.endsWith("E10");
    assertEquals(scaled, node.get(field).isTextual(), field + " as a string");
    assertEquals(Long.toString(expected), node.get(field).asText(), field);
  }

  private static void assertNullField(JsonNode node, String field) {
    assertTrue(isNull(node, field), field + " must be null");
  }

  // ---- 1. holdings: quantity -------------------------------------------------------------------

  @Test
  void quantityNetsEveryAddingAndSubtractingActivityAndIgnoresTheRest() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 1_050_000_000L); // +10.5
    for (String add :
        List.of(
            "reinvest_dividend",
            "reinvest_interest",
            "add_shares",
            "reinvest_cap_gain_untaxed",
            "reinvest_cap_gain_tapered",
            "reinvest_cap_gain_taxed",
            "transfer_in",
            "cover_short",
            "transfer_out_short")) {
      inv(a, "2024-01-02", s, add, U); // +9 in all
    }
    for (String sub :
        List.of("sell", "remove_shares", "transfer_out", "short_sell", "transfer_in_short")) {
      inv(a, "2024-01-03", s, sub, U); // -5 in all
    }
    inv(a, "2024-01-04", s, "dividend", 5 * U); // no effect
    inv(a, "2024-01-04", s, "buy", null, 0, 0); // null quantity counts 0

    // 10.5 + 9 - 5 = 14.5 units
    assertCents(1_450_000_000L, holding(a, s), "quantityE8");
  }

  @Test
  void eachActivityMovesQuantityTheDocumentedWayOnItsOwn() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    Map<String, Long> expected = new LinkedHashMap<>();
    for (String add :
        List.of(
            "buy",
            "reinvest_dividend",
            "reinvest_interest",
            "add_shares",
            "reinvest_cap_gain_untaxed",
            "reinvest_cap_gain_tapered",
            "reinvest_cap_gain_taxed",
            "transfer_in",
            "cover_short",
            "transfer_out_short")) {
      expected.put(add, U);
    }
    for (String sub :
        List.of("sell", "remove_shares", "transfer_out", "short_sell", "transfer_in_short")) {
      expected.put(sub, -U);
    }
    for (String same :
        List.of(
            "dividend",
            "interest",
            "other_income",
            "other_expense",
            "return_of_capital",
            "cap_gain_untaxed",
            "cap_gain_tapered",
            "cap_gain_taxed")) {
      expected.put(same, 0L);
    }
    Map<String, String> secs = new LinkedHashMap<>();
    for (String activity : expected.keySet()) {
      String s = security("CANARY_FUND " + activity);
      secs.put(activity, s);
      inv(a, "2024-02-01", s, activity, U);
    }

    JsonNode account = accountOf(a);
    for (var e : expected.entrySet()) {
      assertCents(e.getValue(), holdingOf(account, secs.get(e.getKey())), "quantityE8");
    }
  }

  @Test
  void voidTxnsAreIgnoredAndASecurityWithOnlyVoidTxnsIsNotListed() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    String onlyVoid = security("CANARY_FUND void");
    inv(a, "2024-01-01", s, "buy", 10 * U, 0, 0);
    inv(a, "2024-01-02", s, "buy", 5 * U, 0, 1);
    inv(a, "2024-01-02", onlyVoid, "buy", 5 * U, 0, 1);

    JsonNode account = accountOf(a);

    assertEquals(1, account.get("holdings").size());
    assertCents(10 * U, holdingOf(account, s), "quantityE8");
  }

  @Test
  void aSecurityWithOnlyAnIncomeActivityIsListedWithQuantityAndCostZero() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "dividend", null, 4_200, 0);
    price(s, "2024-01-01", cents(1234));

    JsonNode h = holding(a, s);

    assertCents(0, h, "quantityE8");
    assertCents(0, h, "costBasisCents");
    assertCents(0, h, "marketValueCents"); // 0 x price
    assertCents(0, h, "realisedGainCents");
  }

  @Test
  void aTxnBeforeASplitIsMultipliedAndOneOnTheSplitDateIsNot() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    String other = security("CANARY_FUND other");
    splitOf(s, "2024-06-01", 2, 1);
    inv(a, "2024-01-01", s, "buy", 10 * U); // x2 = 20
    inv(a, "2024-05-31", s, "sell", U); // x2 = -2
    inv(a, "2024-06-01", s, "buy", 5 * U); // on the split date: 5
    inv(a, "2024-06-02", s, "buy", 3 * U); // after: 3
    inv(a, "2024-01-01", other, "buy", U); // another security's split does not apply

    // 20 - 2 + 5 + 3 = 26 units
    assertCents(26 * U, holding(a, s), "quantityE8");
    assertCents(U, holding(a, other), "quantityE8");
  }

  @Test
  void splitsCompound() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    splitOf(s, "2024-03-01", 2, 1);
    splitOf(s, "2024-06-01", 3, 1);
    inv(a, "2024-01-01", s, "buy", U); // before both: x6 = 6
    inv(a, "2024-03-01", s, "buy", U); // on the first, before the second: x3 = 3
    inv(a, "2024-06-01", s, "buy", U); // on the second: 1

    assertCents(10 * U, holding(a, s), "quantityE8"); // 6 + 3 + 1
  }

  @Test
  void splitAdjustedQuantityIsRoundedOnceFromTheExactSum() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String twice = security("CANARY_FUND two");
    String once = security("CANARY_FUND one");
    String consolidated = security("CANARY_FUND consolidated");
    splitOf(twice, "2024-06-01", 3, 2);
    splitOf(once, "2024-06-01", 3, 2);
    splitOf(consolidated, "2024-06-01", 1, 4);
    inv(a, "2024-01-01", twice, "buy", 1); // 1.5
    inv(a, "2024-01-02", twice, "buy", 1); // 1.5: exact sum 3 (rounding each would give 4)
    inv(a, "2024-01-01", once, "buy", 1); // 1.5 rounds half-up to 2
    inv(a, "2024-01-01", consolidated, "buy", 8 * U); // 8 x 1/4 = 2 units

    JsonNode account = accountOf(a);

    assertCents(3, holdingOf(account, twice), "quantityE8");
    assertCents(2, holdingOf(account, once), "quantityE8");
    assertCents(2 * U, holdingOf(account, consolidated), "quantityE8");
  }

  // ---- 2. latest price and market value --------------------------------------------------------

  @Test
  void latestPriceIsTheGreatestAsOfWhateverTheInsertionOrder() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", "CANARY_SYM", "AUD");
    inv(a, "2024-01-01", s, "buy", 10 * U);
    price(s, "2024-01-31", cents(1000));
    price(s, "2024-03-31", cents(1234));
    price(s, "2024-02-29", cents(1100));

    JsonNode h = holding(a, s);

    assertEquals(s, h.get("securityUid").asText());
    assertEquals("CANARY_FUND", h.get("securityName").asText());
    assertEquals("CANARY_SYM", h.get("symbol").asText());
    assertEquals("AUD", h.get("currency").asText());
    assertCents(cents(1234), h, "priceE10");
    assertEquals("2024-03-31", h.get("priceOn").asText());
    assertCents(12_340, h, "marketValueCents"); // 10 units x 12.34 = 123.40
  }

  @Test
  void noPriceGivesNullPriceDateAndMarketValueAndANullSymbolStaysNull() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U);

    JsonNode h = holding(a, s);

    assertNullField(h, "priceE10");
    assertNullField(h, "priceOn");
    assertNullField(h, "marketValueCents");
    assertNullField(h, "symbol");
    assertNullField(h, "unrealisedGainCents");
  }

  @Test
  void marketValueRoundsHalfUpOnceAndAwayFromZeroForShorts() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String half = security("CANARY_FUND half");
    String twoHalf = security("CANARY_FUND two and a half");
    String below = security("CANARY_FUND below");
    String shortPos = security("CANARY_FUND short");
    String big = security("CANARY_FUND big");
    inv(a, "2024-01-01", half, "buy", U);
    price(half, "2024-01-01", 150_000_000L); // 1 unit x 1.5 cents = 1.5 -> 2
    inv(a, "2024-01-01", twoHalf, "buy", U);
    price(twoHalf, "2024-01-01", 250_000_000L); // 2.5 -> 3, not banker's 2
    inv(a, "2024-01-01", below, "buy", U);
    price(below, "2024-01-01", 149_999_999L); // 1.49999999 -> 1
    inv(a, "2024-01-01", shortPos, "short_sell", U);
    price(shortPos, "2024-01-01", 150_000_000L); // -1.5 -> -2
    inv(a, "2024-01-01", big, "buy", 1000 * U);
    price(big, "2024-01-01", cents(100_000)); // 1000 x 1000.00 = 1,000,000.00 = 100,000,000 cents

    JsonNode account = accountOf(a);

    assertCents(2, holdingOf(account, half), "marketValueCents");
    assertCents(3, holdingOf(account, twoHalf), "marketValueCents");
    assertCents(1, holdingOf(account, below), "marketValueCents");
    assertCents(-2, holdingOf(account, shortPos), "marketValueCents");
    assertCents(100_000_000L, holdingOf(account, big), "marketValueCents");
  }

  @Test
  void marketValueUsesTheMinorUnitsOfTheSecurityCurrencyZeroAndThree() throws Exception {
    String yen = account("CANARY_SHARES yen", "investment", "JPY", false, 0, null, null);
    String sy = security("CANARY_FUND yen", null, "JPY");
    inv(yen, "2024-01-01", sy, "buy", 3 * U);
    price(sy, "2024-01-01", 12_345_000_000_000L); // 1234.5 yen: 3 x 1234.5 = 3703.5 -> 3704

    String dinar = account("CANARY_SHARES dinar", "investment", "KWD", false, 0, null, null);
    String sk = security("CANARY_FUND dinar", null, "KWD");
    String sh = security("CANARY_FUND dinar half", null, "KWD");
    inv(dinar, "2024-01-01", sk, "buy", 2 * U);
    price(sk, "2024-01-01", 12_345_600_000L); // 2 x 1.23456 = 2.46912 -> 2469 fils
    inv(dinar, "2024-01-01", sh, "buy", U);
    price(sh, "2024-01-01", 5_000_000L); // 1 x 0.0005 = 0.5 fils -> 1

    assertCents(3_704, holding(yen, sy), "marketValueCents");
    assertCents(3_704, accountOf(yen), "marketValueCents");
    assertCents(3_704, accountOf(yen), "valueCents"); // no cash
    assertCents(2_469, holding(dinar, sk), "marketValueCents");
    assertCents(1, holding(dinar, sh), "marketValueCents");
  }

  // ---- 3. cost basis ---------------------------------------------------------------------------

  @Test
  void costComesFromTheLotsCostOrElseTheOpeningTxnTotal() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String fromTxn = security("CANARY_FUND txn");
    String fromLot = security("CANARY_FUND lot");
    buyLot(a, "2024-01-01", fromTxn, 10 * U, 100_000, null);
    buyLot(a, "2024-01-01", fromLot, 10 * U, 100_000, 95_000L);
    price(fromTxn, "2024-02-01", cents(12_000));

    JsonNode account = accountOf(a);

    assertCents(100_000, holdingOf(account, fromTxn), "costBasisCents");
    assertCents(95_000, holdingOf(account, fromLot), "costBasisCents");
    // 10 units x 120.00 = 1200.00 = 120,000; gain 120,000 - 100,000
    assertCents(20_000, holdingOf(account, fromTxn), "unrealisedGainCents");
  }

  @Test
  void aPartialSaleLeavesTheRemainingShareOfTheLotAndRealisesTheSoldShare() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long lot = buyLot(a, "2024-01-01", s, 10 * U, 100_000, null);
    String sell = inv(a, "2024-03-01", s, "sell", 4 * U, 60_000, 0);
    dispose(lot, sell, "2024-03-01", 4 * U);
    price(s, "2024-04-01", cents(12_000));

    JsonNode h = holding(a, s);

    assertCents(6 * U, h, "quantityE8");
    assertCents(60_000, h, "costBasisCents"); // 100,000 x 6/10
    assertCents(72_000, h, "marketValueCents"); // 6 x 120.00
    assertCents(12_000, h, "unrealisedGainCents"); // 72,000 - 60,000
    // proceeds 60,000 x 4/4 = 60,000; cost 100,000 x 4/10 = 40,000
    assertCents(20_000, h, "realisedGainCents");
  }

  @Test
  void costAndGainAreRoundedPerLotAndPerDisposalNotOnTheTotals() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long lotA = buyLot(a, "2024-01-01", s, 3 * U, 1_000, null);
    long lotB = buyLot(a, "2024-01-02", s, 3 * U, 1_000, null);
    String sell = inv(a, "2024-02-01", s, "sell", 2 * U, 1_001, 0);
    dispose(lotA, sell, "2024-02-01", U);
    dispose(lotB, sell, "2024-02-01", U);

    JsonNode h = holding(a, s);

    assertCents(4 * U, h, "quantityE8");
    // each lot: 1000 x 2/3 = 666.67 -> 667; two lots 1334 (not 1333 from the total)
    assertCents(1_334, h, "costBasisCents");
    // each disposal: proceeds 1001 x 1/2 = 500.5 -> 501, cost 1000 x 1/3 = 333.33 -> 333,
    // gain 168; two disposals 336
    assertCents(336, h, "realisedGainCents");
  }

  @Test
  void lotQuantitiesAreSplitAdjustedByOpenAndCloseDate() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String after = security("CANARY_FUND after");
    String before = security("CANARY_FUND before");
    splitOf(after, "2024-06-01", 2, 1);
    splitOf(before, "2024-06-01", 2, 1);

    // Sale after the split: 10 units x2 = 20 held, 5 sold unadjusted, 15 left.
    long lot1 = buyLot(a, "2024-01-01", after, 10 * U, 100_000, null);
    String sell1 = inv(a, "2024-07-01", after, "sell", 5 * U, 40_000, 0);
    dispose(lot1, sell1, "2024-07-01", 5 * U);
    // Sale before the split: 4 sold x2 = 8 today, so 20 - 8 = 12 left.
    long lot2 = buyLot(a, "2024-01-01", before, 10 * U, 100_000, null);
    String sell2 = inv(a, "2024-03-01", before, "sell", 4 * U, 50_000, 0);
    dispose(lot2, sell2, "2024-03-01", 4 * U);

    JsonNode account = accountOf(a);
    JsonNode ha = holdingOf(account, after);
    JsonNode hb = holdingOf(account, before);

    assertCents(15 * U, ha, "quantityE8");
    assertCents(75_000, ha, "costBasisCents"); // 100,000 x 15/20
    // proceeds 40,000 x 5/5; cost 100,000 x 5/20 = 25,000
    assertCents(15_000, ha, "realisedGainCents");
    assertCents(12 * U, hb, "quantityE8");
    assertCents(60_000, hb, "costBasisCents"); // 100,000 x 12/20
    // proceeds use the raw sale quantities: 50,000 x 4/4; cost 100,000 x 8/20 = 40,000
    assertCents(10_000, hb, "realisedGainCents");
  }

  @Test
  void costIsTheAverageOfTheActivitiesWhenLotsDoNotMatchTheQuantityOrThereAreNoLots()
      throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String mismatch = security("CANARY_FUND mismatch");
    String none = security("CANARY_FUND none");
    inv(a, "2024-01-01", mismatch, "buy", 10 * U, 100_000, 0);
    lot(a, mismatch, null, "2024-01-01", 6 * U, 60_000L); // lots cover 6 of 10
    inv(a, "2024-01-01", none, "buy", 5 * U, 50_000, 0); // no lots at all

    JsonNode account = accountOf(a);

    // Average cost: the buys' totals, not the lot's 60,000.
    assertCents(100_000, holdingOf(account, mismatch), "costBasisCents");
    assertMethod("AVERAGE", holdingOf(account, mismatch));
    assertCents(50_000, holdingOf(account, none), "costBasisCents");
    assertMethod("AVERAGE", holdingOf(account, none));
    assertNullField(holdingOf(account, none), "unrealisedGainCents"); // no price
  }

  @Test
  void costBasisIsNullForAShortPositionAndForALotWithUnknownCost() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String shortSec = security("CANARY_FUND short");
    String unknown = security("CANARY_FUND unknown");
    inv(a, "2024-01-01", shortSec, "short_sell", 2 * U);
    inv(a, "2024-01-01", unknown, "add_shares", 5 * U);
    lot(a, unknown, null, "2024-01-01", 5 * U, null); // no cost, no opening txn

    JsonNode account = accountOf(a);

    assertCents(-2 * U, holdingOf(account, shortSec), "quantityE8");
    assertNullField(holdingOf(account, shortSec), "costBasisCents");
    assertCents(5 * U, holdingOf(account, unknown), "quantityE8");
    assertNullField(holdingOf(account, unknown), "costBasisCents");
  }

  @Test
  void costBasisIsZeroWhenQuantityIsZeroAndAnUnknownCostOnAFullyDisposedLotDoesNotMatter()
      throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String soldOut = security("CANARY_FUND sold out");
    String moved = security("CANARY_FUND moved");
    long lot = buyLot(a, "2024-01-01", soldOut, 10 * U, 100_000, null);
    String sell = inv(a, "2024-02-01", soldOut, "sell", 10 * U, 130_000, 0);
    dispose(lot, sell, "2024-02-01", 10 * U);
    // A lot with unknown cost, wholly moved out; a second lot with a known cost remains.
    inv(a, "2024-01-01", moved, "add_shares", 5 * U);
    long unknown = lot(a, moved, null, "2024-01-01", 5 * U, null);
    buyLot(a, "2024-01-02", moved, 5 * U, 5_000, null);
    String out = inv(a, "2024-02-01", moved, "transfer_out", 5 * U);
    dispose(unknown, out, "2024-02-01", 5 * U);

    JsonNode account = accountOf(a);

    assertCents(0, holdingOf(account, soldOut), "quantityE8");
    assertCents(0, holdingOf(account, soldOut), "costBasisCents");
    assertCents(5 * U, holdingOf(account, moved), "quantityE8");
    assertCents(5_000, holdingOf(account, moved), "costBasisCents");
    assertCents(0, holdingOf(account, moved), "realisedGainCents");
  }

  // ---- 4. realised gains -----------------------------------------------------------------------

  @Test
  void disposalsByTransferOutOrRemoveSharesGiveNoRealisedGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long lot = buyLot(a, "2024-01-01", s, 10 * U, 100_000, null);
    String out = inv(a, "2024-02-01", s, "transfer_out", 3 * U, 33_000, 0);
    String removed = inv(a, "2024-02-02", s, "remove_shares", 2 * U, 22_000, 0);
    dispose(lot, out, "2024-02-01", 3 * U);
    dispose(lot, removed, "2024-02-02", 2 * U);

    JsonNode h = holding(a, s);

    assertCents(5 * U, h, "quantityE8");
    assertCents(50_000, h, "costBasisCents"); // 100,000 x 5/10
    assertCents(0, h, "realisedGainCents");
  }

  @Test
  void disposalsWithoutACloseTxnOrWithAVoidCloseTxnGiveNoRealisedGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String noClose = security("CANARY_FUND no close");
    String voided = security("CANARY_FUND void close");
    long lot1 = buyLot(a, "2024-01-01", noClose, 10 * U, 100_000, null);
    dispose(lot1, null, "2024-02-01", 4 * U);
    long lot2 = buyLot(a, "2024-01-01", voided, 10 * U, 100_000, null);
    String voidSell = inv(a, "2024-02-01", voided, "sell", 4 * U, 60_000, 1);
    dispose(lot2, voidSell, "2024-02-01", 4 * U);

    JsonNode account = accountOf(a);

    assertCents(0, holdingOf(account, noClose), "realisedGainCents");
    assertCents(0, holdingOf(account, voided), "realisedGainCents");
    assertCents(0, account, "realisedGainCents");
    // A void sale counts nowhere: the lot keeps all 10 units and its whole cost.
    assertCents(10 * U, holdingOf(account, voided), "quantityE8");
    assertCents(100_000, holdingOf(account, voided), "costBasisCents");
  }

  @Test
  void aSaleWithoutAQuantityMakesTheRealisedGainUnknown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long lot = buyLot(a, "2024-01-01", s, 10 * U, 100_000, null);
    String sell = inv(a, "2024-02-01", s, "sell", null, 60_000, 0);
    dispose(lot, sell, "2024-02-01", 4 * U);

    JsonNode account = accountOf(a);

    assertNullField(holdingOf(account, s), "realisedGainCents");
    assertNullField(account, "realisedGainCents");
  }

  @Test
  void aSplitDatedAfterTodayChangesNothingYet() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    buyLot(a, "2024-01-01", s, 10 * U, 100_000, null);
    price(s, "2024-02-01", cents(10_000));
    splitOf(s, "2999-01-01", 2, 1);

    JsonNode h = holding(a, s);

    assertCents(10 * U, h, "quantityE8");
    assertCents(cents(10_000), h, "priceE10");
    assertCents(100_000, h, "marketValueCents");
    assertCents(100_000, h, "costBasisCents");
  }

  @Test
  void aPriceDatedBeforeASplitIsPutInTodaysUnits() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String before = security("CANARY_FUND before");
    String on = security("CANARY_FUND on");
    for (String s : List.of(before, on)) {
      buyLot(a, "2024-01-01", s, 10 * U, 100_000, null);
      splitOf(s, "2024-06-01", 2, 1);
    }
    price(before, "2024-02-01", cents(10_000));
    price(on, "2024-06-01", cents(10_000));

    JsonNode account = accountOf(a);
    JsonNode hb = holdingOf(account, before);
    JsonNode ho = holdingOf(account, on);

    // 20 units today; the 100.00 price predates the split, so 50.00 in today's units: 1000.00.
    assertCents(20 * U, hb, "quantityE8");
    assertCents(cents(5_000), hb, "priceE10");
    assertEquals("2024-02-01", hb.get("priceOn").asText());
    assertCents(100_000, hb, "marketValueCents");
    assertCents(0, hb, "unrealisedGainCents");
    // A price on the split date is already in the new units: 20 x 100.00.
    assertCents(cents(10_000), ho, "priceE10");
    assertCents(200_000, ho, "marketValueCents");
  }

  @Test
  void aLotOpenedByAVoidActivityCountsNowhere() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String onlyVoid = security("CANARY_FUND only void");
    String mixed = security("CANARY_FUND mixed");
    String voidBuy = inv(a, "2024-01-01", onlyVoid, "buy", 10 * U, 100_000, 1);
    lot(a, onlyVoid, voidBuy, "2024-01-01", 10 * U, null);
    buyLot(a, "2024-01-01", mixed, 10 * U, 100_000, null);
    String voidMixed = inv(a, "2024-02-01", mixed, "buy", 5 * U, 60_000, 1);
    lot(a, mixed, voidMixed, "2024-02-01", 5 * U, null);

    JsonNode account = accountOf(a);

    assertEquals(1, account.get("holdings").size());
    assertCents(10 * U, holdingOf(account, mixed), "quantityE8");
    assertCents(100_000, holdingOf(account, mixed), "costBasisCents");
  }

  @Test
  void aHoldingWhoseQuantityRoundsToZeroStillAddsItsValueToTheAccount() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    // A 1-for-4 consolidation: 1e-8 units become 0.25e-8 (shown as 0); the pre-split price
    // 1,000,000.00 is 4,000,000.00 today: 0.25e-8 x 4,000,000.00 = 0.01 -> 1 cent.
    splitOf(s, "2024-06-01", 1, 4);
    inv(a, "2024-01-01", s, "buy", 1L);
    price(s, "2024-02-01", 10_000_000_000_000_000L);

    JsonNode account = accountOf(a);

    assertCents(0, holdingOf(account, s), "quantityE8");
    assertCents(1, holdingOf(account, s), "marketValueCents");
    assertCents(1, account, "marketValueCents");
  }

  @Test
  void aPriceDatedAfterTodayIsNotUsedYet() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U);
    splitOf(s, "2999-01-01", 2, 1);
    price(s, "2024-02-01", cents(10_000));
    price(s, "2999-01-02", cents(5_000));

    JsonNode h = holding(a, s);

    assertCents(cents(10_000), h, "priceE10");
    assertEquals("2024-02-01", h.get("priceOn").asText());
    assertCents(100_000, h, "marketValueCents");
  }

  @Test
  void marketValueUsesTheExactQuantityNotItsRounding() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    // A 1-for-2 consolidation: 1e-8 units become exactly 0.5e-8 (shown rounded to 1e-8). The
    // pre-split price 1,000,000.00 is 2,000,000.00 today: 0.5e-8 x 2,000,000.00 = 0.01 -> 1 cent,
    // where the rounded quantity would give 2.
    splitOf(s, "2024-06-01", 1, 2);
    inv(a, "2024-01-01", s, "buy", 1L);
    price(s, "2024-02-01", 10_000_000_000_000_000L);

    JsonNode h = holding(a, s);

    assertCents(1, h, "quantityE8");
    assertCents(20_000_000_000_000_000L, h, "priceE10");
    assertCents(1, h, "marketValueCents");
  }

  @Test
  void lotsMustAccountForTheQuantityExactlyNotJustAfterRounding() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    // A 1-for-2 consolidation: 3e-8 units become 1.5e-8 (rounds to 2), a lot of 4e-8 becomes 2e-8.
    splitOf(s, "2024-06-01", 1, 2);
    String buy = inv(a, "2024-01-01", s, "buy", 3L, 100, 0);
    lot(a, s, buy, "2024-01-01", 4, 100L);

    JsonNode h = holding(a, s);

    assertCents(2, h, "quantityE8");
    // The lot does not match, so average cost: the buy's whole total, for exactly 1.5e-8 units.
    assertCents(100, h, "costBasisCents");
    assertMethod("AVERAGE", h);
  }

  @Test
  void aMarketValueBeyondSixtyFourBitsIsNullAndTheRestIsStillListed() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String other = account("CANARY_OTHER", "investment");
    String huge = security("CANARY_FUND huge");
    String fine = security("CANARY_FUND fine");
    // 9 x 10^10 units at 9 x 10^8 each: about 8 x 10^21 cents.
    inv(a, "2024-01-01", huge, "buy", 9_000_000_000_000_000_000L);
    price(huge, "2024-01-01", 9_000_000_000_000_000_000L);
    inv(a, "2024-01-01", fine, "buy", U);
    price(fine, "2024-01-01", cents(500));
    inv(other, "2024-01-01", fine, "buy", 2 * U);

    JsonNode account = accountOf(a);

    assertNullField(holdingOf(account, huge), "marketValueCents");
    assertCents(500, holdingOf(account, fine), "marketValueCents");
    assertNullField(account, "marketValueCents");
    assertNullField(account, "valueCents");
    assertCents(1_000, holdingOf(accountOf(other), fine), "marketValueCents");
  }

  @Test
  void realisedGainIsNullWhenACountedDisposalsLotCostIsUnknown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "add_shares", 10 * U);
    long lot = lot(a, s, null, "2024-01-01", 10 * U, null);
    String sell = inv(a, "2024-02-01", s, "sell", 10 * U, 90_000, 0);
    dispose(lot, sell, "2024-02-01", 10 * U);

    assertNullField(holding(a, s), "realisedGainCents");
    assertNullField(accountOf(a), "realisedGainCents");
  }

  @Test
  void aLossIsNegative() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long lot = buyLot(a, "2024-01-01", s, 10 * U, 100_000, null);
    String sell = inv(a, "2024-02-01", s, "sell", 10 * U, 70_000, 0);
    dispose(lot, sell, "2024-02-01", 10 * U);

    assertCents(-30_000, holding(a, s), "realisedGainCents"); // 70,000 - 100,000
  }

  // ---- 5. account totals -----------------------------------------------------------------------

  @Test
  void aClosedLinkedCashAccountSaysSo() throws Exception {
    String bank = account("CANARY_OLD_CASH", "bank");
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    exec("update account set closed_on = '2024-06-01' where uid = ?", bank);

    assertTrue(accountOf(a).get("linkedCash").get(0).get("closed").asBoolean());
  }

  @Test
  void accountTotalsSumTheHoldingsAndAddCashAndLinkedCash() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", 10_000);
    cash(bank, "2024-01-02", -3_000);
    txn(bank, "2024-01-03", "standard", 1, 1); // void
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    cash(a, "2024-01-01", 50_000);
    cash(a, "2024-01-02", -2_000);
    txn(a, "2024-01-03", "standard", 9_999, 1); // void
    String sa = security("CANARY_FUND A");
    String sb = security("CANARY_FUND B");
    String sc = security("CANARY_FUND C");
    buyLot(a, "2024-01-01", sa, 10 * U, 10_000, null);
    price(sa, "2024-02-01", cents(1234));
    buyLot(a, "2024-01-01", sb, 5 * U, 1_200, null);
    price(sb, "2024-02-01", cents(200));
    long lotC = buyLot(a, "2024-01-01", sc, 4 * U, 4_000, null);
    String sellC = inv(a, "2024-02-01", sc, "sell", 4 * U, 4_500, 0);
    dispose(lotC, sellC, "2024-02-01", 4 * U);

    JsonNode account = accountOf(a);

    assertEquals(a, account.get("uid").asText());
    assertEquals("CANARY_SHARES", account.get("name").asText());
    assertEquals("AUD", account.get("currency").asText());
    assertFalse(account.get("closed").asBoolean());
    assertFalse(account.get("valueOnly").asBoolean());
    assertNullField(account, "valuedOn");
    assertEquals(3, account.get("holdings").size());
    assertCents(12_340, holdingOf(account, sa), "marketValueCents");
    assertCents(2_340, holdingOf(account, sa), "unrealisedGainCents"); // 12,340 - 10,000
    assertCents(1_000, holdingOf(account, sb), "marketValueCents"); // 5 x 2.00
    assertCents(-200, holdingOf(account, sb), "unrealisedGainCents"); // 1,000 - 1,200
    assertNullField(holdingOf(account, sc), "marketValueCents"); // sold out, no price
    assertCents(13_340, account, "marketValueCents"); // 12,340 + 1,000; sold-out C counts 0
    assertCents(11_200, account, "costBasisCents"); // 10,000 + 1,200 + 0
    assertCents(2_140, account, "unrealisedGainCents"); // 13,340 - 11,200
    assertCents(500, account, "realisedGainCents"); // C: 4,500 - 4,000
    assertCents(48_000, account, "cashCents"); // 50,000 - 2,000, void ignored
    assertEquals(1, account.get("linkedCash").size());
    JsonNode linked = account.get("linkedCash").get(0);
    assertEquals(bank, linked.get("accountUid").asText());
    assertEquals("CANARY_CASH", linked.get("name").asText());
    assertEquals("AUD", linked.get("currency").asText());
    assertEquals(7_000, linked.get("balanceCents").asLong()); // 10,000 - 3,000
    assertFalse(linked.get("closed").asBoolean());
    assertCents(68_340, account, "valueCents"); // 13,340 + 48,000 + 7,000
  }

  @Test
  void aNewInvestmentAccountHasZeroTotalsAndNoLinkedCash() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    cash(a, "2024-01-01", 2_500);

    JsonNode account = accountOf(a);

    assertEquals(0, account.get("holdings").size());
    assertEquals(0, account.get("linkedCash").size());
    assertCents(0, account, "marketValueCents");
    assertCents(0, account, "costBasisCents");
    assertCents(0, account, "unrealisedGainCents");
    assertCents(0, account, "realisedGainCents");
    assertCents(2_500, account, "cashCents");
    assertCents(2_500, account, "valueCents");
  }

  @Test
  void aMissingPriceOnAHeldSecurityNullsMarketValueUnrealisedAndValue() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    buyLot(a, "2024-01-01", s, 10 * U, 10_000, null);

    JsonNode account = accountOf(a);

    assertNullField(account, "marketValueCents");
    assertNullField(account, "unrealisedGainCents");
    assertNullField(account, "valueCents");
    assertCents(10_000, account, "costBasisCents");
    assertCents(0, account, "realisedGainCents");
  }

  @Test
  void anUnknownCostNullsCostAndUnrealisedButNotTheValue() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    cash(a, "2024-01-01", 2_500);
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "transfer_in", 10 * U); // unlinked, total 0, no lots
    price(s, "2024-02-01", cents(100));

    JsonNode account = accountOf(a);

    assertCents(1_000, account, "marketValueCents"); // 10 x 1.00
    assertNullField(account, "costBasisCents");
    assertNullField(account, "unrealisedGainCents");
    assertCents(3_500, account, "valueCents"); // 1,000 + 2,500
  }

  @Test
  void incomeIsWhatTheHoldingPaidReinvestedOrNotLessItsOtherExpenses() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    List<String> paid =
        List.of(
            "dividend",
            "interest",
            "other_income",
            "cap_gain_untaxed",
            "cap_gain_tapered",
            "cap_gain_taxed",
            "reinvest_dividend",
            "reinvest_interest",
            "reinvest_cap_gain_untaxed",
            "reinvest_cap_gain_tapered",
            "reinvest_cap_gain_taxed");
    for (int i = 0; i < paid.size(); i++) {
      inv(a, "2024-02-01", s, paid.get(i), null, 1L << i, 0); // 1 + 2 + 4 ... = 2,047
    }
    inv(a, "2024-02-02", s, "dividend", null, 3_000, 0);
    inv(a, "2024-02-03", s, "other_expense", null, 47, 0);
    // None of these is income: capital paid back, a sale, a void dividend and one still to come.
    inv(a, "2024-03-01", s, "return_of_capital", null, 100_000, 0);
    inv(a, "2024-03-02", s, "sell", U, 100_000, 0);
    inv(a, "2024-03-03", s, "dividend", null, 100_000, 1);
    inv(a, "2999-01-01", s, "dividend", null, 100_000, 0);
    String none = security("CANARY_FUND none");
    inv(a, "2024-01-01", none, "buy", U, 1_000, 0);

    JsonNode account = accountOf(a);

    assertCents(5_000, holdingOf(account, s), "incomeCents"); // 2,047 + 3,000 - 47
    assertCents(0, holdingOf(account, none), "incomeCents");
    assertCents(5_000, account.get("heldTotal"), "incomeCents");
  }

  @Test
  void incomeBeyondSixtyFourBitsIsNullAndTheRestIsStillListed() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", U, 1_000, 0);
    inv(a, "2024-01-02", s, "dividend", null, Long.MAX_VALUE, 0);
    inv(a, "2024-01-03", s, "dividend", null, Long.MAX_VALUE, 0);

    JsonNode account = accountOf(a);

    assertNullField(holdingOf(account, s), "incomeCents");
    assertNullField(account.get("heldTotal"), "incomeCents");
    assertCents(1_000, holdingOf(account, s), "costBasisCents");
  }

  @Test
  void theHeldTotalLeavesOutAHoldingWhoseGainIsUnknownAndWhatIsSold() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String up = security("CANARY_FUND up");
    inv(a, "2024-01-01", up, "buy", 10 * U, 10_000, 0);
    price(up, "2024-02-01", cents(1_500));
    String down = security("CANARY_FUND down");
    inv(a, "2024-01-01", down, "buy", 10 * U, 20_000, 0);
    price(down, "2024-02-01", cents(1_900));
    String unknown = security("CANARY_FUND unknown");
    inv(a, "2024-01-01", unknown, "transfer_in", 10 * U); // unlinked: its cost is unknown
    inv(a, "2024-01-02", unknown, "dividend", null, 70, 0);
    price(unknown, "2024-02-01", cents(100));
    String sold = security("CANARY_FUND sold");
    inv(a, "2024-01-01", sold, "buy", U, 1_000, 0);
    inv(a, "2024-01-02", sold, "dividend", null, 9_000, 0);
    inv(a, "2024-01-03", sold, "sell", U, 1_000, 0);

    JsonNode account = accountOf(a);

    assertCents(500_000, holdingOf(account, up), "gainE6"); // 5,000 / 10,000
    assertCents(-50_000, holdingOf(account, down), "gainE6"); // -1,000 / 20,000
    assertNullField(holdingOf(account, unknown), "gainE6");
    assertNullField(holdingOf(account, sold), "gainE6");
    assertNullField(account, "unrealisedGainCents");
    JsonNode total = account.get("heldTotal");
    assertCents(30_000, total, "costBasisCents");
    assertCents(4_000, total, "unrealisedGainCents");
    assertCents(133_333, total, "gainE6"); // 4,000 / 30,000
    assertCents(70, total, "incomeCents"); // the unknown one's counts, the sold one's does not
  }

  @Test
  void theHeldTotalIsUnknownWhenNoGainIsKnownAndZeroWhenNothingIsHeld() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", U, 1_000, 0); // no price
    String empty = account("CANARY_SHARES empty", "investment");

    JsonNode total = accountOf(a).get("heldTotal");
    assertNullField(total, "costBasisCents");
    assertNullField(total, "unrealisedGainCents");
    assertNullField(total, "gainE6");
    JsonNode nothing = accountOf(empty).get("heldTotal");
    assertCents(0, nothing, "costBasisCents");
    assertCents(0, nothing, "unrealisedGainCents");
    assertNullField(nothing, "gainE6");
    assertCents(0, nothing, "incomeCents");
  }

  @Test
  void anUnknownRealisedGainNullsTheAccountRealisedGainOnly() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    String ok = security("CANARY_FUND ok");
    inv(a, "2024-01-01", s, "add_shares", 5 * U);
    long lot = lot(a, s, null, "2024-01-01", 5 * U, null);
    String sell = inv(a, "2024-02-01", s, "sell", 2 * U, 2_000, 0);
    dispose(lot, sell, "2024-02-01", 2 * U);
    buyLot(a, "2024-01-01", ok, U, 100, null);
    price(ok, "2024-02-01", cents(100));

    JsonNode account = accountOf(a);

    assertNullField(account, "realisedGainCents");
    assertCents(0, holdingOf(account, ok), "realisedGainCents");
  }

  @Test
  void aSecurityInAnotherCurrencyKeepsItsHoldingValueButNullsGainsAndTheAccountValue()
      throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND yen", null, "JPY");
    buyLot(a, "2024-01-01", s, 3 * U, 500_000, null);
    price(s, "2024-02-01", 12_345_000_000_000L);

    JsonNode account = accountOf(a);
    JsonNode h = holdingOf(account, s);

    assertEquals("JPY", h.get("currency").asText());
    assertCents(3_704, h, "marketValueCents"); // in yen
    assertCents(500_000, h, "costBasisCents");
    assertNullField(h, "unrealisedGainCents");
    assertNullField(account, "marketValueCents");
    assertNullField(account, "unrealisedGainCents");
    assertNullField(account, "valueCents");
    assertCents(500_000, account, "costBasisCents");
  }

  @Test
  void aSoldOutHoldingInAnotherCurrencyDoesNotNullTheAccountMarketValue() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND yen", null, "JPY");
    long lot = buyLot(a, "2024-01-01", s, U, 100, null);
    String sell = inv(a, "2024-02-01", s, "sell", U, 150, 0);
    dispose(lot, sell, "2024-02-01", U);

    assertCents(0, accountOf(a), "marketValueCents");
  }

  @Test
  void linkedCashInAnotherCurrencyIsListedButNullsTheValue() throws Exception {
    String usd = account("CANARY_CASH", "bank", "USD", false, 0, null, null);
    cash(usd, "2024-01-01", 1_234);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, usd);
    cash(a, "2024-01-01", 100);

    JsonNode account = accountOf(a);

    assertEquals("USD", account.get("linkedCash").get(0).get("currency").asText());
    assertEquals(1_234, account.get("linkedCash").get(0).get("balanceCents").asLong());
    assertCents(0, account, "marketValueCents");
    assertNullField(account, "valueCents");
    assertCents(100, account, "cashCents");
  }

  @Test
  void anAccountThatLinksToTheInvestmentAccountIsItsCashToo() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    cash(a, "2024-01-01", 100);
    String bank = account("CANARY_CASH", "bank", "AUD", false, 0, null, a);
    cash(bank, "2024-01-01", 7_000);

    JsonNode account = accountOf(a);

    assertEquals(1, account.get("linkedCash").size());
    assertEquals(bank, account.get("linkedCash").get(0).get("accountUid").asText());
    assertCents(7_100, account, "valueCents");
  }

  @Test
  void cashLinkedFromBothSidesIsCountedOncePerAccountInAccountOrder() throws Exception {
    String own = account("CANARY_CASH b", "bank");
    cash(own, "2024-01-01", 1_000);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, own);
    exec("update account set related_account_id = ? where uid = ?", id("account", a), own);
    String other = account("CANARY_CASH a", "cash", "AUD", false, 0, null, a);
    cash(other, "2024-01-01", 20);

    JsonNode account = accountOf(a);

    assertEquals(2, account.get("linkedCash").size());
    assertEquals(other, account.get("linkedCash").get(0).get("accountUid").asText());
    assertEquals(own, account.get("linkedCash").get(1).get("accountUid").asText());
    assertCents(1_020, account, "valueCents");
  }

  @Test
  void aLinkBetweenTwoInvestmentAccountsAddsNoCashToEither() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    cash(a, "2024-01-01", 100);
    String b = account("CANARY_SHARES b", "investment", "AUD", false, 0, null, a);
    cash(b, "2024-01-01", 2_000);

    assertEquals(0, accountOf(a).get("linkedCash").size());
    assertEquals(0, accountOf(b).get("linkedCash").size());
    assertCents(100, accountOf(a), "valueCents");
    assertCents(2_000, accountOf(b), "valueCents");
  }

  @Test
  void anyLinkedAccountInAnotherCurrencyNullsTheValue() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    account("CANARY_CASH aud", "bank", "AUD", false, 0, null, a);
    account("CANARY_CASH usd", "bank", "USD", false, 0, null, a);

    JsonNode account = accountOf(a);

    assertEquals(2, account.get("linkedCash").size());
    assertNullField(account, "valueCents");
  }

  // ---- 6. value-only accounts ------------------------------------------------------------------

  @Test
  void valueOnlyAccountValueIsItsBalanceAndValuedOnIsTheLatestNonVoidValuation() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 100_000);
    txn(v, "2024-03-31", "valuation", 5_000, 0);
    txn(v, "2024-04-30", "valuation", -1_000, 0);
    txn(v, "2024-05-31", "valuation", 9_999, 1); // void: ignored for the date and the balance
    txn(v, "2024-06-30", "standard", 250, 0); // not a valuation: ignored for the date

    JsonNode account = accountOf(v);

    assertTrue(account.get("valueOnly").asBoolean());
    assertCents(104_250, account, "cashCents"); // 100,000 + 5,000 - 1,000 + 250
    assertCents(104_250, account, "valueCents");
    assertEquals("2024-04-30", account.get("valuedOn").asText());
  }

  @Test
  void valuedOnIsNullForAValueOnlyAccountWithoutValuationsAndForOtherAccounts() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 100);
    String plain = account("CANARY_SHARES plain", "investment");
    txn(plain, "2024-01-01", "valuation", 100, 0);

    assertNullField(accountOf(v), "valuedOn");
    assertNullField(accountOf(plain), "valuedOn");
  }

  // ---- 7. listing ------------------------------------------------------------------------------

  @Test
  void onlyInvestmentAccountsAreListedIncludingClosedOnes() throws Exception {
    account("CANARY_CASH", "bank");
    valueOnly("CANARY_CASH asset", "asset");
    account("CANARY_CASH liability", "liability");
    String open = account("CANARY_SHARES open", "investment");
    String closed =
        account("CANARY_SHARES closed", "investment", "AUD", false, 0, "2020-12-31", null);

    JsonNode list = investments().get("accounts");

    assertEquals(2, list.size());
    assertFalse(accountOf(open).get("closed").asBoolean());
    assertTrue(accountOf(closed).get("closed").asBoolean());
  }

  @Test
  void accountsComeInSortOrderThenNameAndHoldingsByNameThenUid() throws Exception {
    String b = account("B account", "investment", "AUD", false, 1, null, null);
    String c = account("C account", "investment", "AUD", false, 0, null, null);
    String a = account("A account", "investment", "AUD", false, 0, null, null);
    String z = security("Zeta");
    String m1 = security("Same");
    String m2 = security("Same");
    String f = security("Alpha");
    for (String s : List.of(z, m1, m2, f)) {
      inv(c, "2024-01-01", s, "buy", U);
    }

    JsonNode list = investments().get("accounts");

    assertEquals(
        List.of(a, c, b),
        List.of(
            list.get(0).get("uid").asText(),
            list.get(1).get("uid").asText(),
            list.get(2).get("uid").asText()));
    List<String> sameUids = new ArrayList<>(List.of(m1, m2));
    Collections.sort(sameUids);
    List<String> expected = new ArrayList<>();
    expected.add(f);
    expected.addAll(sameUids);
    expected.add(z);
    List<String> order = new ArrayList<>();
    for (JsonNode h : list.get(1).get("holdings")) {
      order.add(h.get("securityUid").asText());
    }
    assertEquals(expected, order);
  }

  @Test
  void aBookWithNoInvestmentAccountsGivesAnEmptyList() throws Exception {
    account("CANARY_CASH", "bank");

    assertEquals(0, investments().get("accounts").size());
  }

  // ---- last transaction and share of the account (issue 631) -----------------------------------

  @Test
  void lastTransactionOnIsTheLatestNonVoidActivityOfAnyKindUpToToday() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    String lotOnly = security("CANARY_FUND lot only");
    inv(a, "2023-12-31", s, "buy", 10 * U);
    inv(a, "2024-02-29", s, "dividend", null, 4_200, 0);
    inv(a, "2024-03-01", s, "buy", U, 0, 1); // void
    inv(a, "2999-01-01", s, "buy", U); // after today
    lot(a, lotOnly, null, "2024-01-01", U, 100L);

    JsonNode account = accountOf(a);

    assertEquals("2024-02-29", holdingOf(account, s).path("lastTransactionOn").asText());
    assertNullField(holdingOf(account, lotOnly), "lastTransactionOn");
  }

  // ---- 8. POST prices --------------------------------------------------------------------------

  private String prices(String securityUid) {
    return "/api/securities/" + securityUid + "/prices";
  }

  private String sourceOf(String securityUid, String asOf) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "select source from security_price where security_id = ? and as_of = ?")) {
      ps.setLong(1, id("security", securityUid));
      ps.setString(2, asOf);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  @Test
  void postingAPriceInsertsItAsManualAndTheNextGetUsesItWhenItIsTheLatest() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U);
    price(s, "2024-01-31", cents(1000));

    JsonNode ok =
        post(
            prices(s),
            "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\""
                + cents(1100)
                + "\"}",
            200);

    assertEquals(s, ok.get("securityUid").asText());
    assertEquals("2024-02-29", ok.get("asOf").asText());
    assertCents(cents(1100), ok, "priceE10");
    assertEquals("manual", ok.get("source").asText());
    assertEquals("manual", sourceOf(s, "2024-02-29"));
    assertCents(cents(1100), holding(a, s), "priceE10");
    assertEquals("2024-02-29", holding(a, s).get("priceOn").asText());
    assertCents(11_000, holding(a, s), "marketValueCents"); // 10 x 11.00

    post(
        prices(s),
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-01-01\",\"priceE10\":\"1\"}",
        200); // older: not the latest
    assertEquals("2024-02-29", holding(a, s).get("priceOn").asText());
  }

  @Test
  void postingAPriceForADayThatHasOneReplacesItAndMakesItManual() throws Exception {
    String s = security("CANARY_FUND");
    price(s, "2024-02-29", cents(1000), "download");

    post(
        prices(s),
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"" + cents(1200) + "\"}",
        200);

    assertEquals(
        1, count("select count(*) from security_price where security_id = ?", id("security", s)));
    assertEquals("manual", sourceOf(s, "2024-02-29"));
    assertEquals(
        cents(1200),
        count("select price_e10 from security_price where security_id = ?", id("security", s)));
  }

  @Test
  void aZeroPriceAndAPriceBeyondTwoToThe53AreStoredExactly() throws Exception {
    String s = security("CANARY_FUND");
    long exact = 9_007_199_254_740_993L; // 2^53 + 1

    JsonNode zero =
        post(
            prices(s),
            "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"0\"}",
            200);
    JsonNode big =
        post(
            prices(s),
            "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-03-01\",\"priceE10\":\"" + exact + "\"}",
            200);

    assertCents(0, zero, "priceE10");
    assertCents(exact, big, "priceE10");
    assertEquals(
        exact,
        count(
            "select price_e10 from security_price where security_id = ? and as_of = '2024-03-01'",
            id("security", s)));
  }

  @Test
  void aPriceEnteredAfterTheCurrencyChangedIsRefusedWithTheCurrentCurrency() throws Exception {
    String s = security("CANARY_FUND");
    currency("USD");
    JsonNode read = get("/api/securities/" + s, 200);
    String body =
        "{\"currencyCode\":\""
            + read.get("currencyCode").asText()
            + "\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}";
    // Another window changes the currency while the security still has no price.
    exec("update security set currency_code = 'USD' where uid = ?", s);

    JsonNode e = post(prices(s), body, 409);

    assertEquals("SECURITY_CURRENCY_CHANGED", e.get("code").asText());
    assertEquals("currencyCode", e.get("params").get("field").asText());
    assertEquals("USD", e.get("params").get("currency").asText());
    assertEquals(0, count("select count(*) from security_price"));
  }

  @Test
  void aPriceWaitsForACurrencyChangeInProgressAndIsThenRefused() throws Exception {
    String s = security("CANARY_FUND");
    currency("USD");
    CompletableFuture<JsonNode> posted;

    conn.setAutoCommit(false);
    try {
      // Another window's edit holds the write lock and has not committed yet.
      exec("update security set currency_code = 'USD' where uid = ?", s);
      posted =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  return post(
                      prices(s),
                      "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}",
                      409);
                } catch (Exception ex) {
                  throw new CompletionException(ex);
                }
              });
      assertThrows(TimeoutException.class, () -> posted.get(500, TimeUnit.MILLISECONDS));
      conn.commit();
    } finally {
      conn.setAutoCommit(true);
    }

    JsonNode e = posted.get(30, TimeUnit.SECONDS);
    assertEquals("SECURITY_CURRENCY_CHANGED", e.get("code").asText());
    assertEquals("USD", e.get("params").get("currency").asText());
    assertEquals(0, count("select count(*) from security_price"));
  }

  @Test
  void postingAPriceForAnUnknownSecurityIsNotFound() throws Exception {
    JsonNode e =
        post(
            prices(Uid.next()),
            "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}",
            404);

    assertEquals("NOT_FOUND", e.get("code").asText());
    assertEquals(0, count("select count(*) from security_price"));
  }

  @Test
  void postingAPriceWithoutAJsonContentTypeIsUnsupportedMediaType() throws Exception {
    String s = security("CANARY_FUND");

    JsonNode e =
        post(
            prices(s),
            "text/plain",
            "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}",
            415);

    assertEquals("UNSUPPORTED_MEDIA_TYPE", e.get("code").asText());
    assertEquals(0, count("select count(*) from security_price"));
  }

  /** What the web's types come from: a JavaScript number would not hold every quantity or price. */
  @Test
  void theOpenApiDescriptionHasEveryQuantityAndPriceAsAString() throws Exception {
    JsonNode schemas = get("/api/openapi.json", 200).get("components").get("schemas");

    int scaled = 0;
    for (JsonNode schema : schemas) {
      for (Map.Entry<String, JsonNode> p : schema.path("properties").properties()) {
        if (p.getKey().matches(".*E(8|10|12)")) {
          scaled++;
          String type = p.getValue().get("type").toString();
          assertTrue(type.contains("string") && !type.contains("integer"), p.getKey() + type);
        }
      }
    }
    assertEquals(12, scaled);
  }

  @Test
  void badPriceBodiesAreBadRequestsNamingTheFieldAndStoreNothing() throws Exception {
    String s = security("CANARY_FUND");
    String[][] cases = {
      {"{\"priceE10\":\"100\"}", "asOf"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\"}", "priceE10"},
      {"{\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}", "currencyCode"},
      {"{\"currencyCode\":null,\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}", "currencyCode"},
      {"{\"currencyCode\":36,\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}", "currencyCode"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":1.5}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":100}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\" 1\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1.0\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1e3\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"+1\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"01\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"-0\"}", "priceE10"},
      {
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"9223372036854775808\"}",
        "priceE10"
      },
      {
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"CANARY_MEMO\"}",
        "priceE10"
      },
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":true}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":null}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"-1\"}", "priceE10"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2023-02-29\",\"priceE10\":\"1\"}", "asOf"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-13-01\",\"priceE10\":\"1\"}", "asOf"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"20240229\",\"priceE10\":\"1\"}", "asOf"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":20240229,\"priceE10\":\"1\"}", "asOf"},
      {"{\"currencyCode\":\"AUD\",\"asOf\":null,\"priceE10\":\"1\"}", "asOf"},
      {
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\",\"CANARY_PROP\":1}",
        "body"
      },
      {"{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"12345\"} x", "body"},
      {
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\",\"priceE10\":\"2\"}",
        "body"
      },
      {"[]", "body"},
      {"\"CANARY_MEMO\"", "body"},
      {"null", "body"},
      {"not json CANARY_MEMO", "body"},
      {"", "body"}
    };
    for (String[] c : cases) {
      assertBadRequest(post(prices(s), c[0], 400), c[1], c[0]);
    }
    assertEquals(0, count("select count(*) from security_price"));
  }

  // ---- 9. POST valuations ----------------------------------------------------------------------

  private String valuations(String accountUid) {
    return "/api/accounts/" + accountUid + "/valuations";
  }

  private String valuationBody(String postedOn, long valueCents) {
    return "{\"postedOn\":\""
        + postedOn
        + "\",\"currencyCode\":\"AUD\",\"valueCents\":"
        + valueCents
        + "}";
  }

  private JsonNode registerRow(String accountUid, String txnUid) throws Exception {
    JsonNode page = get("/api/accounts/" + accountUid + "/register?limit=500", 200);
    for (JsonNode r : page.get("rows")) {
      if (txnUid.equals(r.get("uid").asText())) {
        return r;
      }
    }
    throw new AssertionError("row not in register: " + txnUid);
  }

  @Test
  void valuationAmountIsTheValueMinusTheBalanceUpToTheDateAndTheRegisterShowsTheValue()
      throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 100_000);
    txn(v, "2024-01-15", "standard", 777, 1); // void: ignored
    cash(v, "2024-02-01", 5_000);
    cash(v, "2024-02-15", 1_000); // same day: included
    String after = cash(v, "2024-03-01", -2_000); // after the date: not in the balance

    JsonNode r = post(valuations(v), valuationBody("2024-02-15", 120_000), 201);

    // balance up to 2024-02-15 = 100,000 + 5,000 + 1,000 = 106,000; amount 120,000 - 106,000
    assertNotNull(r.get("txnUid"));
    assertEquals("2024-02-15", r.get("postedOn").asText());
    assertEquals(14_000, r.get("amountCents").asLong());
    assertEquals(120_000, r.get("valueCents").asLong());
    JsonNode row = registerRow(v, r.get("txnUid").asText());
    assertEquals(120_000, row.get("runningBalanceCents").asLong());
    assertEquals("valuation", row.get("kind").asText());
    assertEquals("uncleared", row.get("clearedState").asText());
    assertEquals(14_000, row.get("amountCents").asLong());
    assertEquals(118_000, registerRow(v, after).get("runningBalanceCents").asLong());
  }

  private String valuationBodyWithUid(String uid, String postedOn, long valueCents) {
    return "{\"uid\":\""
        + uid
        + "\",\"postedOn\":\""
        + postedOn
        + "\",\"currencyCode\":\"AUD\",\"valueCents\":"
        + valueCents
        + "}";
  }

  @Test
  void aValuationMadeInACurrencyTheAccountIsNoLongerInIsRefusedAndWritesNothing() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    currency("USD");
    exec("update account set currency_code = 'USD' where uid = ?", v);

    JsonNode e = post(valuations(v), valuationBody("2024-01-31", 10_000), 409);

    assertEquals("ACCOUNT_CURRENCY_CHANGED", e.get("code").asText());
    assertEquals("currencyCode", e.get("params").get("field").asText());
    assertEquals("USD", e.get("params").get("currency").asText());
    assertEquals(0, count("select count(*) from txn"));
  }

  @Test
  void aValuationWithAClientUidIsStoredUnderItAndARepeatReturnsTheSameAnswerAndWritesNothing()
      throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 100_000);
    String uid = Uid.next();

    JsonNode first = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 201);
    // The balance moves before the retry: a second adjustment would take it back to 120,000.
    cash(v, "2024-03-01", 7_000);
    JsonNode again = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 201);

    assertEquals(uid, first.get("txnUid").asText());
    assertEquals(first, again);
    assertEquals(20_000, again.get("amountCents").asLong());
    assertEquals(1, count("select count(*) from txn where kind = 'valuation'"));
  }

  @Test
  void aRepeatedUidWithADifferentValueDateOrAccountIsUidInUse() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    String other = valueOnly("CANARY_OTHER", "investment");
    String uid = Uid.next();
    post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 201);

    for (JsonNode e :
        new JsonNode[] {
          post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_001), 409),
          post(valuations(v), valuationBodyWithUid(uid, "2024-02-16", 120_000), 409),
          post(valuations(other), valuationBodyWithUid(uid, "2024-02-15", 120_000), 409)
        }) {
      assertEquals("UID_IN_USE", e.get("code").asText());
    }
    assertEquals(1, count("select count(*) from txn where kind = 'valuation'"));
  }

  @Test
  void aRepeatAfterABackdatedValuationIsUidInUseEvenWhenTheValueMatchesTheNewBalance()
      throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 100_000);
    String uid = Uid.next();
    post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 201);
    post(valuations(v), valuationBody("2024-01-31", 110_000), 201); // moves the balance to 130,000

    JsonNode changed = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 130_000), 409);
    JsonNode original = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 409);

    assertEquals("UID_IN_USE", changed.get("code").asText());
    assertEquals("UID_IN_USE", original.get("code").asText());
    assertEquals(2, count("select count(*) from txn where kind = 'valuation'"));
  }

  @Test
  void aRepeatAfterAZeroAmountBackdatedValuationIsStillTheSameRequest() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 100_000);
    String uid = Uid.next();
    JsonNode first = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 201);
    post(valuations(v), valuationBody("2024-01-31", 100_000), 201); // amount 0: balance unchanged

    JsonNode again = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 120_000), 201);

    assertEquals(first, again);
    assertEquals(2, count("select count(*) from txn where kind = 'valuation'"));
  }

  @Test
  void aValuationUidOfAnotherKindOrADeletedTransactionIsUidInUse() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    String cashUid = cash(v, "2024-01-01", 100);
    JsonNode e = post(valuations(v), valuationBodyWithUid(cashUid, "2024-01-01", 100), 409);
    assertEquals("UID_IN_USE", e.get("code").asText());

    String uid = Uid.next();
    post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 500), 201);
    // The txn_deleted trigger records the uid in deleted_row.
    exec("delete from txn_split where txn_id = (select id from txn where uid = ?)", uid);
    exec("delete from txn where uid = ?", uid);
    JsonNode gone = post(valuations(v), valuationBodyWithUid(uid, "2024-02-15", 500), 409);
    assertEquals("UID_IN_USE", gone.get("code").asText());
  }

  @Test
  void aBadValuationUidIsABadRequestNamingTheField() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    assertBadRequest(
        post(valuations(v), valuationBodyWithUid("not-a-uid", "2024-02-15", 1), 400), "uid", "uid");
  }

  @Test
  void valuationStoresATxnWithOneUncategorisedSplitEqualToTheAmountAndTheMemo() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 30_000);

    JsonNode r =
        post(
            valuations(v),
            "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":10000,\"memo\":\"CANARY_MEMO\"}",
            201);

    long txnId = id("txn", r.get("txnUid").asText());
    assertEquals(-20_000, r.get("amountCents").asLong()); // 10,000 - 30,000
    assertEquals(
        1,
        count(
            "select count(*) from txn where id = ? and kind = 'valuation'"
                + " and posted_on = '2024-01-31' and cleared_state = 'uncleared'"
                + " and memo = 'CANARY_MEMO' and amount_cents = -20000 and is_void = 0"
                + " and account_id = ?",
            txnId,
            id("account", v)));
    assertEquals(1, count("select count(*) from txn_split where txn_id = ?", txnId));
    assertEquals(
        1,
        count(
            "select count(*) from txn_split where txn_id = ? and line_no = 0"
                + " and category_id is null and amount_cents = -20000",
            txnId));
  }

  @Test
  void aValuationWithoutAMemoStoresNoMemoAndOnAnEmptyAccountTheAmountIsTheValue() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");

    JsonNode r = post(valuations(v), valuationBody("2024-01-31", 250_000), 201);

    assertEquals(250_000, r.get("amountCents").asLong());
    assertEquals(
        1,
        count("select count(*) from txn where uid = ? and memo is null", r.get("txnUid").asText()));
  }

  @Test
  void aValuationEqualToTheBalanceIsStillRecordedWithAZeroAmountAndSplit() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 5_000);

    JsonNode r = post(valuations(v), valuationBody("2024-01-31", 5_000), 201);

    assertEquals(0, r.get("amountCents").asLong());
    long txnId = id("txn", r.get("txnUid").asText());
    assertEquals(
        1, count("select count(*) from txn_split where txn_id = ? and amount_cents = 0", txnId));
    assertEquals(
        5_000, registerRow(v, r.get("txnUid").asText()).get("runningBalanceCents").asLong());
  }

  @Test
  void aNegativeValueGivesANegativeBalanceAfterTheValuation() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    cash(v, "2024-01-01", 1_000);

    JsonNode r = post(valuations(v), valuationBody("2024-01-31", -500), 201);

    assertEquals(-1_500, r.get("amountCents").asLong()); // -500 - 1,000
    assertEquals(
        -500, registerRow(v, r.get("txnUid").asText()).get("runningBalanceCents").asLong());
  }

  @Test
  void aValueOnlyAssetAccountAcceptsAValuationAndTheInvestmentsListShowsTheNewValue()
      throws Exception {
    String asset = valueOnly("CANARY_SHARES asset", "asset");
    String investment = valueOnly("CANARY_SHARES investment", "investment");
    cash(investment, "2024-01-01", 100_000);

    post(valuations(asset), valuationBody("2024-06-30", 80_000), 201);
    post(valuations(investment), valuationBody("2024-06-30", 130_000), 201);

    assertEquals(
        1,
        count(
            "select count(*) from txn where account_id = ? and kind = 'valuation'"
                + " and amount_cents = 80000",
            id("account", asset)));
    JsonNode account = accountOf(investment);
    assertCents(130_000, account, "cashCents");
    assertCents(130_000, account, "valueCents");
    assertEquals("2024-06-30", account.get("valuedOn").asText());
  }

  @Test
  void valuationOnAnAccountThatIsNotValueOnlyIsAConflictAndStoresNothing() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    String investment = account("CANARY_SHARES", "investment");
    String asset = account("CANARY_SHARES asset", "asset");

    for (String uid : List.of(bank, investment, asset)) {
      JsonNode e = post(valuations(uid), valuationBody("2024-01-31", 1_000), 409);
      assertEquals("NOT_VALUE_ONLY", e.get("code").asText());
    }
    assertEquals(0, count("select count(*) from txn"));
  }

  @Test
  void valuationForAnUnknownAccountIsNotFoundAndWithoutJsonIsUnsupportedMediaType()
      throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");

    JsonNode missing = post(valuations(Uid.next()), valuationBody("2024-01-31", 1_000), 404);
    JsonNode media = post(valuations(v), "text/plain", valuationBody("2024-01-31", 1_000), 415);

    assertEquals("NOT_FOUND", missing.get("code").asText());
    assertEquals("UNSUPPORTED_MEDIA_TYPE", media.get("code").asText());
    assertEquals(0, count("select count(*) from txn"));
  }

  @Test
  void badValuationBodiesAreBadRequestsNamingTheFieldAndStoreNothing() throws Exception {
    String v = valueOnly("CANARY_SHARES", "investment");
    String[][] cases = {
      {"{\"valueCents\":100}", "postedOn"},
      {"{\"postedOn\":\"2024-01-31\"}", "valueCents"},
      {"{\"postedOn\":\"2024-01-31\",\"valueCents\":1}", "currencyCode"},
      {"{\"postedOn\":\"2023-02-29\",\"currencyCode\":\"AUD\",\"valueCents\":1}", "postedOn"},
      {"{\"postedOn\":\"2024-13-01\",\"currencyCode\":\"AUD\",\"valueCents\":1}", "postedOn"},
      {"{\"postedOn\":\"31/01/2024\",\"currencyCode\":\"AUD\",\"valueCents\":1}", "postedOn"},
      {"{\"postedOn\":20240131,\"currencyCode\":\"AUD\",\"valueCents\":1}", "postedOn"},
      {"{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1.5}", "valueCents"},
      {
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":\"100\"}",
        "valueCents"
      },
      {"{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":null}", "valueCents"},
      {
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1,\"memo\":5}", "memo"
      },
      {
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1,\"CANARY_PROP\":1}",
        "body"
      },
      {"[]", "body"},
      {"\"CANARY_MEMO\"", "body"},
      {"not json CANARY_MEMO", "body"},
      {"", "body"},
      {"{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1} x", "body"},
      {"{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1}{}", "body"},
      {
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1,\"valueCents\":2}",
        "body"
      }
    };
    for (String[] c : cases) {
      assertBadRequest(post(valuations(v), c[0], 400), c[1], c[0]);
    }
    assertEquals(0, count("select count(*) from txn"));
    // Whitespace after the object is fine.
    post(valuations(v), valuationBody("2024-01-31", 1) + " \n", 201);
  }

  @Test
  void aValuationThatWouldOverflowALaterRunningBalanceIsRefusedAndStoresNothing() throws Exception {
    String v = valueOnly("CANARY_SHARES", "asset");
    txn(v, "2024-06-01", "valuation", Long.MAX_VALUE - MAX_CENTS + 1, 0);

    // The running balance after the June row would be Long.MAX_VALUE + 1.
    assertBadRequest(
        post(valuations(v), valuationBody("2024-01-01", MAX_CENTS), 400),
        "valueCents",
        "later overflow");
    assertEquals(1, count("select count(*) from txn"));
    assertEquals(0, count("select count(*) from txn_split"));
    // One less fits exactly.
    post(valuations(v), valuationBody("2024-01-01", MAX_CENTS - 1), 201);
  }

  @Test
  void aValueBeyondWhatJavaScriptHoldsExactlyIsRefused() throws Exception {
    String v = valueOnly("CANARY_SHARES", "asset");

    for (long value : new long[] {MAX_CENTS + 1, -MAX_CENTS - 1, Long.MAX_VALUE}) {
      assertBadRequest(
          post(valuations(v), valuationBody("2024-01-01", value), 400), "valueCents", "too large");
    }
    assertEquals(0, count("select count(*) from txn"));
    post(valuations(v), valuationBody("2024-01-01", MAX_CENTS), 201);
    // The value is small enough, but not the adjustment to it from the value before.
    assertBadRequest(
        post(valuations(v), valuationBody("2024-01-02", -1), 400), "valueCents", "adjustment");
    assertEquals(1, count("select count(*) from txn"));
    post(valuations(v), valuationBody("2024-01-02", 0), 201);
  }

  @Test
  void aValuationWhoseAdjustmentWouldBeTheSmallestLongIsRefused() throws Exception {
    String v = valueOnly("CANARY_SHARES", "asset");
    txn(v, "2024-01-01", "valuation", Long.MAX_VALUE, 0);

    // -1 - Long.MAX_VALUE is Long.MIN_VALUE, whose absolute value is negative.
    assertBadRequest(
        post(valuations(v), valuationBody("2024-01-02", -1), 400), "valueCents", "smallest");
    assertEquals(1, count("select count(*) from txn"));
  }

  // ---- 10. account list (issue 454) ------------------------------------------------------------

  /** GET /api/accounts. */
  private JsonNode listedAccounts() throws Exception {
    return get("/api/accounts", 200).get("accounts");
  }

  /** One item of GET /api/accounts, which must carry the three fields, null or not. */
  private JsonNode listedAccount(String uid) throws Exception {
    for (JsonNode a : listedAccounts()) {
      if (uid.equals(a.get("uid").asText())) {
        assertTrue(a.has("valueOnly"), "valueOnly is given");
        assertTrue(a.has("valueCents"), "valueCents is given");
        assertTrue(a.has("linkedCashOf") && a.get("linkedCashOf").isArray(), "linkedCashOf");
        return a;
      }
    }
    throw new AssertionError("account not listed: " + uid);
  }

  private List<String> linkedCashOf(String uid) throws Exception {
    List<String> uids = new ArrayList<>();
    for (JsonNode u : listedAccount(uid).get("linkedCashOf")) {
      uids.add(u.asText());
    }
    return uids;
  }

  /** Every investment account in the account list has the value the investments list gives it. */
  private void assertListValuesMatchInvestments() throws Exception {
    Map<String, Long> listed = new LinkedHashMap<>();
    for (JsonNode a : listedAccounts()) {
      if ("investment".equals(a.get("kind").asText())) {
        assertTrue(a.has("valueCents"), "valueCents is given");
        listed.put(
            a.get("uid").asText(), isNull(a, "valueCents") ? null : a.get("valueCents").asLong());
      }
    }
    Map<String, Long> invested = new LinkedHashMap<>();
    for (JsonNode a : investments().get("accounts")) {
      invested.put(
          a.get("uid").asText(), isNull(a, "valueCents") ? null : a.get("valueCents").asLong());
    }
    assertEquals(invested, listed);
  }

  @Test
  void theAccountListGivesSecuritiesPlusOwnCashPlusLinkedCashAndKeepsTheBalances()
      throws Exception {
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", 7_000);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    cash(a, "2024-01-01", 48_000);
    String s = security("CANARY_FUND");
    buyLot(a, "2024-01-01", s, 10 * U, 10_000, null);
    price(s, "2024-02-01", cents(1234));

    JsonNode investment = listedAccount(a);

    assertCents(67_340, investment, "valueCents"); // 12,340 + 48,000 + 7,000
    assertCents(48_000, investment, "balanceCents");
    assertCents(48_000, investment, "clearedBalanceCents");
    assertFalse(investment.get("valueOnly").asBoolean());
    assertEquals(List.of(), linkedCashOf(a));
    assertNullField(listedAccount(bank), "valueCents");
    assertCents(7_000, listedAccount(bank), "balanceCents");
    assertEquals(List.of(a), linkedCashOf(bank));
    assertEquals(2, listedAccounts().size());
    assertListValuesMatchInvestments();
  }

  // ---- 11. as at today and available (issue 457) -----------------------------------------------

  @Test
  void valueIsAsAtTodayAndAvailableValueAddsOnlyFutureCash() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", 7_000);
    cash(bank, "2999-01-01", 100);
    txn(bank, "2999-01-01", "standard", 9_999, 1); // void
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    cash(a, "2024-01-01", 48_000);
    cash(a, "2999-12-31", -500);
    String held = security("CANARY_FUND held");
    inv(a, "2024-01-01", held, "buy", 10 * U);
    inv(a, "2999-01-01", held, "buy", 5 * U);
    inv(a, "2999-01-01", security("CANARY_FUND unpriced, not yet held"), "buy", U);
    price(held, "2024-02-01", cents(100));

    JsonNode listed = listedAccount(a);

    assertCents(56_000, listed, "valueCents"); // 1,000 + 48,000 + 7,000
    assertCents(55_600, listed, "availableValueCents"); // and -500 + 100
    assertCents(48_000, listed, "balanceCents");
    assertCents(47_500, listed, "availableCents");
    assertCents(7_000, listedAccount(bank), "balanceCents");
    assertCents(7_100, listedAccount(bank), "availableCents");
    assertNullField(listedAccount(bank), "availableValueCents");

    JsonNode invested = accountOf(a);
    assertCents(56_000, invested, "valueCents");
    assertCents(48_000, invested, "cashCents");
    assertCents(7_000, invested.get("linkedCash").get(0), "balanceCents");
    assertCents(1_000, invested, "marketValueCents");
  }

  @Test
  void lotsAndDisposalsDatedAfterTodayChangeNeitherCostNorGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long held = buyLot(a, "2024-01-01", s, 10 * U, 10_000, null);
    dispose(held, inv(a, "2024-06-01", s, "sell", 2 * U, 3_000, 0), "2024-06-01", 2 * U);
    dispose(held, inv(a, "2999-01-01", s, "sell", 4 * U, 9_000, 0), "2999-01-01", 4 * U);
    buyLot(a, "2999-01-01", s, 5 * U, 7_000, null);
    price(s, "2024-07-01", cents(1_000));

    JsonNode holding = accountOf(a).get("holdings").get(0);

    assertCents(8 * U, holding, "quantityE8");
    assertCents(8_000, holding, "costBasisCents"); // 10,000 less the 2,000 sold
    assertCents(1_000, holding, "realisedGainCents"); // 3,000 - 2,000
  }

  @Test
  void availableValueOfAValueOnlyAccountIsItsAvailableAndIsNullWhenTheValueIs() throws Exception {
    String v = valueOnly("CANARY_PROP", "investment");
    cash(v, "2024-01-01", 100_000);
    cash(v, "2999-01-01", 1);
    String unpriced = account("CANARY_SHARES", "investment");
    cash(unpriced, "2999-01-01", 25);
    inv(unpriced, "2024-01-01", security("CANARY_FUND"), "buy", U);

    assertCents(100_000, listedAccount(v), "valueCents");
    assertCents(100_001, listedAccount(v), "availableValueCents");
    assertNullField(listedAccount(unpriced), "valueCents");
    assertTrue(listedAccount(unpriced).has("availableValueCents"));
    assertNullField(listedAccount(unpriced), "availableValueCents");
  }

  @Test
  void voidTransactionsAndVoidActivitiesDoNotChangeTheListValue() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", 200);
    txn(bank, "2024-01-02", "standard", 9_999, 1);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    cash(a, "2024-01-01", 500);
    txn(a, "2024-01-02", "standard", 8_888, 1);
    String s = security("CANARY_FUND");
    String onlyVoid = security("CANARY_FUND void, never priced");
    inv(a, "2024-01-01", s, "buy", 10 * U);
    inv(a, "2024-01-02", s, "buy", 5 * U, 0, 1);
    inv(a, "2024-01-02", onlyVoid, "buy", 5 * U, 0, 1);
    price(s, "2024-02-01", cents(100));

    assertCents(1_700, listedAccount(a), "valueCents"); // 1,000 + 500 + 200
    assertListValuesMatchInvestments();
  }

  @Test
  void theListValueRoundsEachHoldingHalfUpToCents() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s1 = security("CANARY_FUND one");
    String s2 = security("CANARY_FUND two");
    inv(a, "2024-12-31", s1, "buy", U);
    inv(a, "2024-12-31", s2, "buy", U);
    price(s1, "2024-12-31", 150_000_000L); // 1.5 cents -> 2
    price(s2, "2024-12-31", 150_000_000L);

    assertCents(4, listedAccount(a), "valueCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void aSoldOutHoldingWithoutAPriceLeavesTheListValueKnown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    cash(a, "2024-01-01", 2_500);
    String s = security("CANARY_FUND");
    long lot = buyLot(a, "2024-01-01", s, 4 * U, 4_000, null);
    String sell = inv(a, "2024-02-01", s, "sell", 4 * U, 4_500, 0);
    dispose(lot, sell, "2024-02-01", 4 * U);

    assertCents(2_500, listedAccount(a), "valueCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void anUnpricedHeldSecurityMakesTheListValueNullButNotTheBalance() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    cash(a, "2024-01-01", 2_500);
    inv(a, "2024-01-01", security("CANARY_FUND"), "buy", U);

    assertNullField(listedAccount(a), "valueCents");
    assertCents(2_500, listedAccount(a), "balanceCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void aHeldSecurityInAnotherCurrencyMakesTheListValueNull() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", null, "USD");
    inv(a, "2024-01-01", s, "buy", U);
    price(s, "2024-02-01", cents(100));

    assertNullField(listedAccount(a), "valueCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void linkedCashInAnotherCurrencyMakesTheListValueNull() throws Exception {
    String usd = account("CANARY_CASH", "bank", "USD", false, 0, null, null);
    cash(usd, "2024-01-01", 1_234);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, usd);
    cash(a, "2024-01-01", 100);

    assertNullField(listedAccount(a), "valueCents");
    assertEquals(List.of(a), linkedCashOf(usd));
    assertListValuesMatchInvestments();
  }

  @Test
  void aValueOnlyAccountsListValueIsItsBalanceEvenWithLinkedCash() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", 7_000);
    String v = account("CANARY_SHARES", "investment", "AUD", true, 0, null, bank);
    cash(v, "2024-01-01", 100_000);
    txn(v, "2024-12-31", "valuation", -1_000, 0);
    txn(v, "2025-01-01", "valuation", 9_999, 1); // void

    assertTrue(listedAccount(v).get("valueOnly").asBoolean());
    assertCents(99_000, listedAccount(v), "valueCents");
    assertCents(99_000, listedAccount(v), "balanceCents");
    assertEquals(List.of(v), linkedCashOf(bank));
    assertListValuesMatchInvestments();
  }

  @Test
  void anAccountThatNeverHeldASecurityIsWorthItsOwnAndLinkedCash() throws Exception {
    String empty = account("CANARY_SHARES empty", "investment");
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", -900);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    cash(a, "2024-01-01", 400);

    assertCents(0, listedAccount(empty), "valueCents");
    assertCents(-500, listedAccount(a), "valueCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void theListValueUsesOnlyPricesAndSplitsUpToToday() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U);
    splitOf(s, "2024-06-01", 2, 1);
    splitOf(s, "2999-01-01", 3, 1);
    price(s, "2024-07-01", cents(100));
    price(s, "2999-01-02", cents(5_000));

    assertCents(2_000, listedAccount(a), "valueCents"); // 20 units x 1.00
    assertListValuesMatchInvestments();
  }

  @Test
  void linkedCashOfNamesTheInvestmentAccountWhicheverSideHoldsTheLink() throws Exception {
    String fromInvestment = account("CANARY_CASH one", "bank");
    String a = account("CANARY_SHARES one", "investment", "AUD", false, 0, null, fromInvestment);
    String b = account("CANARY_SHARES two", "investment");
    String fromCash = account("CANARY_CASH two", "cash", "AUD", false, 0, null, b);
    String both = account("CANARY_CASH three", "bank");
    String c = account("CANARY_SHARES three", "investment", "AUD", false, 0, null, both);
    exec("update account set related_account_id = ? where uid = ?", id("account", c), both);
    String unlinked = account("CANARY_CASH four", "bank");

    assertEquals(List.of(a), linkedCashOf(fromInvestment));
    assertEquals(List.of(b), linkedCashOf(fromCash));
    assertEquals(List.of(c), linkedCashOf(both));
    assertEquals(List.of(), linkedCashOf(unlinked));
    assertEquals(List.of(), linkedCashOf(a));
    assertEquals(List.of(), linkedCashOf(b));
    assertListValuesMatchInvestments();
  }

  @Test
  void oneCashAccountOfTwoInvestmentAccountsListsThemInListOrder() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    cash(bank, "2024-01-01", 1_000);
    String later = account("CANARY_SHARES a", "investment", "AUD", false, 2, null, bank);
    String earlier = account("CANARY_SHARES b", "investment", "AUD", false, 1, null, bank);

    assertEquals(List.of(earlier, later), linkedCashOf(bank));
    assertCents(1_000, listedAccount(earlier), "valueCents");
    assertCents(1_000, listedAccount(later), "valueCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void aLinkBetweenTwoInvestmentAccountsMakesNeitherTheOthersLinkedCash() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    cash(a, "2024-01-01", 100);
    String b = account("CANARY_SHARES b", "investment", "AUD", false, 0, null, a);
    cash(b, "2024-01-01", 2_000);

    assertEquals(List.of(), linkedCashOf(a));
    assertEquals(List.of(), linkedCashOf(b));
    assertCents(100, listedAccount(a), "valueCents");
    assertCents(2_000, listedAccount(b), "valueCents");
    assertListValuesMatchInvestments();
  }

  @Test
  void accountsOfOtherKindsHaveNoListValue() throws Exception {
    List<String> others = new ArrayList<>();
    for (String kind : List.of("bank", "credit_card", "cash", "loan", "asset", "liability")) {
      String uid = account("CANARY_CASH " + kind, kind);
      cash(uid, "2024-01-01", 424_242);
      others.add(uid);
    }
    String house = valueOnly("CANARY_CASH valued asset", "asset");
    cash(house, "2024-01-01", 999_999);
    others.add(house);

    for (String uid : others) {
      assertNullField(listedAccount(uid), "valueCents");
    }
    assertTrue(listedAccount(house).get("valueOnly").asBoolean());
    assertFalse(listedAccount(others.get(0)).get("valueOnly").asBoolean());
  }

  @Test
  void closedAccountsStillCarryTheirValueAndLinkedCashOf() throws Exception {
    String bank = account("CANARY_CASH", "bank", "AUD", false, 0, "2024-12-31", null);
    cash(bank, "2024-01-01", 300);
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, "2024-12-31", bank);
    cash(a, "2024-12-31", 50);

    assertCents(350, listedAccount(a), "valueCents");
    assertEquals(List.of(a), linkedCashOf(bank));
    assertListValuesMatchInvestments();
  }

  @Test
  void activitiesWhoseQuantitiesAddUpBeyondSixtyFourBitsStillNetToTheHolding() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    long huge = 6_000_000_000_000_000_001L;
    inv(a, "2024-01-01", s, "buy", huge);
    inv(a, "2024-01-02", s, "buy", huge);
    inv(a, "2024-01-03", s, "sell", huge);
    inv(a, "2024-01-04", s, "sell", huge - U);
    price(s, "2024-01-05", cents(1234));

    JsonNode h = holding(a, s);

    assertCents(U, h, "quantityE8");
    assertCents(1234, h, "marketValueCents");
    assertListValuesMatchInvestments();
  }

  // ---- average cost without matching lots (issue 95) -------------------------------------------

  private static void assertMethod(String expected, JsonNode holding) {
    assertEquals(expected, holding.path("costMethod").asText(), "costMethod");
  }

  /** Pairs the two sides of a transfer of shares: each row points at the other. */
  private void linkTransfer(String outUid, String inUid) throws SQLException {
    String sql = "update investment_txn set transfer_txn_id = ? where txn_id = ?";
    exec(sql, id("txn", inUid), id("txn", outUid));
    exec(sql, id("txn", outUid), id("txn", inUid));
  }

  /** Asserts an average-cost holding's cost and realised gain. */
  private static void assertAverage(long cost, long realised, JsonNode holding) {
    assertMethod("AVERAGE", holding);
    assertCents(cost, holding, "costBasisCents");
    assertCents(realised, holding, "realisedGainCents");
  }

  @Test
  void buysWithoutLotsAddUpToTheCostAndTheAccountTotalsAreKnown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2023-12-31", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-01-01", s, "buy", 5 * U, 8_000, 0);
    price(s, "2024-02-01", cents(2_000));

    JsonNode account = accountOf(a);
    JsonNode h = holdingOf(account, s);

    assertAverage(18_000, 0, h); // 10,000 + 8,000
    assertCents(12_000, h, "unrealisedGainCents"); // 15 x 20.00 = 30,000, less 18,000
    assertCents(18_000, account, "costBasisCents");
    assertCents(12_000, account, "unrealisedGainCents");
    assertCents(0, account, "realisedGainCents");
  }

  @Test
  void everyCostAddingActivityAddsItsTotalToTheAverageCost() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", U, 100, 0);
    inv(a, "2024-01-02", s, "reinvest_dividend", U, 200, 0);
    inv(a, "2024-01-03", s, "reinvest_interest", U, 300, 0);
    inv(a, "2024-01-04", s, "add_shares", U, 400, 0);
    inv(a, "2024-01-05", s, "reinvest_cap_gain_untaxed", U, 500, 0);
    inv(a, "2024-01-06", s, "reinvest_cap_gain_tapered", U, 600, 0);
    inv(a, "2024-01-07", s, "reinvest_cap_gain_taxed", U, 700, 0);
    inv(a, "2024-01-08", s, "add_shares", U, 0, 0); // a cost of 0, not an unknown one
    inv(a, "2024-01-09", s, "dividend", null, 9_999, 0); // income does not touch the cost
    inv(a, "2024-01-09", s, "interest", null, 9_999, 0);
    inv(a, "2024-01-09", s, "other_expense", null, 9_999, 0);
    inv(a, "2024-01-09", s, "cap_gain_taxed", null, 9_999, 0);

    JsonNode h = holding(a, s);

    assertCents(8 * U, h, "quantityE8");
    assertAverage(2_800, 0, h); // 100 + 200 + ... + 700 + 0
  }

  @Test
  void aPartialSaleWithoutLotsRemovesCostProRataAndRealisesTheRest() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "sell", 4 * U, 6_000, 0);
    price(s, "2024-03-01", cents(1_200));

    JsonNode h = holding(a, s);

    assertCents(6 * U, h, "quantityE8");
    assertAverage(6_000, 2_000, h); // removed 10,000 x 4/10 = 4,000; gain 6,000 - 4,000
    assertCents(1_200, h, "unrealisedGainCents"); // 6 x 12.00 = 7,200, less 6,000
  }

  @Test
  void buysAfterAPartialSaleJoinTheSameAverageCostPool() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "sell", 5 * U, 4_000, 0); // removes 5,000: gain -1,000
    inv(a, "2024-03-01", s, "buy", 5 * U, 9_000, 0); // pool: 10 units, 14,000
    inv(a, "2024-04-01", s, "sell", 2 * U, 3_000, 0); // removes 2,800: gain 200

    JsonNode h = holding(a, s);

    assertCents(8 * U, h, "quantityE8");
    assertAverage(11_200, -800, h); // 14,000 - 2,800; -1,000 + 200
  }

  @Test
  void aFullSaleWithoutLotsLeavesNoCostAndCountsTheRealisedGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "sell", 10 * U, 13_000, 0);

    JsonNode account = accountOf(a);

    assertAverage(0, 3_000, holdingOf(account, s));
    assertCents(0, account, "costBasisCents");
    assertCents(0, account, "unrealisedGainCents");
    assertCents(3_000, account, "realisedGainCents");
  }

  @Test
  void aBuyAfterAFullSaleStartsAFreshCostAndKeepsTheEarlierGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "sell", 10 * U, 13_000, 0);
    inv(a, "2024-03-01", s, "buy", 4 * U, 6_000, 0);

    assertAverage(6_000, 3_000, holding(a, s));
  }

  @Test
  void removeSharesAndAnUnlinkedTransferOutRemoveCostProRataWithNoGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "remove_shares", 2 * U, 9_999, 0); // 10,000 x 8/10 = 8,000 left
    inv(a, "2024-03-01", s, "transfer_out", 3 * U, 7_777, 0); // 8,000 x 5/8 = 5,000 left

    JsonNode h = holding(a, s);

    assertCents(5 * U, h, "quantityE8");
    assertAverage(5_000, 0, h);
  }

  @Test
  void aReturnOfCapitalBeforeASaleLowersTheCost() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "return_of_capital", null, 2_000, 0); // cost 8,000
    inv(a, "2024-03-01", s, "sell", 5 * U, 6_000, 0); // removes 4,000

    assertAverage(4_000, 2_000, holding(a, s));
  }

  @Test
  void aReturnOfCapitalLargerThanTheCostRealisesTheExcess() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String held = security("CANARY_FUND held");
    String sold = security("CANARY_FUND sold");
    for (String s : List.of(held, sold)) {
      inv(a, "2024-01-01", s, "buy", 10 * U, 1_000, 0);
      inv(a, "2024-02-01", s, "return_of_capital", null, 1_500, 0); // cost 0, excess 500
    }
    inv(a, "2024-03-01", sold, "sell", 10 * U, 300, 0); // removes a cost of 0

    JsonNode account = accountOf(a);

    assertAverage(0, 500, holdingOf(account, held));
    assertAverage(0, 800, holdingOf(account, sold)); // 500 + 300
  }

  @Test
  void aReturnOfCapitalAfterEverythingIsSoldIsAllRealisedGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 1_000, 0);
    inv(a, "2024-02-01", s, "sell", 10 * U, 1_200, 0); // gain 200
    inv(a, "2024-03-01", s, "return_of_capital", null, 300, 0);

    assertAverage(0, 500, holding(a, s)); // 200 + 300
  }

  @Test
  void averageCostPutsUnitsOnEitherSideOfASplitInTodaysUnits() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String after = security("CANARY_FUND after");
    String before = security("CANARY_FUND before");
    splitOf(after, "2025-01-01", 2, 1);
    splitOf(before, "2025-01-01", 2, 1);
    inv(a, "2024-12-31", after, "buy", 10 * U, 10_000, 0); // 20 units today
    inv(a, "2025-01-01", after, "sell", 5 * U, 4_000, 0); // on the split date: 5 units
    inv(a, "2024-01-01", before, "buy", 10 * U, 10_000, 0); // 20 units today
    inv(a, "2024-12-31", before, "sell", 4 * U, 5_000, 0); // 8 units today

    JsonNode account = accountOf(a);

    assertCents(15 * U, holdingOf(account, after), "quantityE8");
    assertAverage(7_500, 1_500, holdingOf(account, after)); // removed 10,000 x 5/20 = 2,500
    assertCents(12 * U, holdingOf(account, before), "quantityE8");
    assertAverage(6_000, 1_000, holdingOf(account, before)); // removed 10,000 x 8/20 = 4,000
  }

  @Test
  void averageCostCompoundsASplitAndAConsolidation() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    splitOf(s, "2024-03-01", 3, 1);
    splitOf(s, "2024-09-01", 1, 2);
    inv(a, "2024-01-01", s, "buy", 10 * U, 9_000, 0); // 10 x 3/2 = 15 units today
    inv(a, "2024-04-01", s, "buy", 4 * U, 3_000, 0); // 2 units today
    inv(a, "2024-05-01", s, "sell", 340_000_000L, 2_000, 0); // 3.4 units: 1.7 today
    inv(a, "2024-10-01", s, "buy", U, 1_000, 0);

    JsonNode h = holding(a, s);

    assertCents(1_630_000_000L, h, "quantityE8"); // 15 + 2 - 1.7 + 1 = 16.3
    // removed 12,000 x 1.7/17 = 1,200; 10,800 + 1,000; gain 2,000 - 1,200
    assertAverage(11_800, 800, h);
  }

  @Test
  void lotsThatDoNotMatchTheQuantityAreLeftOutOfCostAndGain() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String fewer = security("CANARY_FUND fewer");
    String more = security("CANARY_FUND more");
    String buy = inv(a, "2024-01-01", fewer, "buy", 10 * U, 10_000, 0);
    long lot = lot(a, fewer, buy, "2024-01-01", 6 * U, 60_000L);
    String sell = inv(a, "2024-02-01", fewer, "sell", 2 * U, 3_000, 0);
    dispose(lot, sell, "2024-02-01", 2 * U); // lots keep 4 units, the holding 8
    inv(a, "2024-01-01", more, "buy", 5 * U, 500, 0);
    lot(a, more, null, "2024-01-01", 7 * U, 70_000L);

    JsonNode account = accountOf(a);

    // removed 10,000 x 2/10 = 2,000; gain 3,000 - 2,000
    assertAverage(8_000, 1_000, holdingOf(account, fewer));
    assertAverage(500, 0, holdingOf(account, more));
  }

  @Test
  void matchingLotsAreUsedAsTheyAreAndReportedAsLots() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    buyLot(a, "2024-01-01", s, 10 * U, 1_000, null);
    long dear = buyLot(a, "2024-01-02", s, 10 * U, 3_000, null);
    String sell = inv(a, "2024-02-01", s, "sell", 10 * U, 5_000, 0);
    dispose(dear, sell, "2024-02-01", 10 * U);

    JsonNode h = holding(a, s);

    // The lot sold is the dear one (an average would leave 2,000 and gain 3,000).
    assertMethod("LOTS", h);
    assertCents(1_000, h, "costBasisCents");
    assertCents(2_000, h, "realisedGainCents"); // 5,000 - 3,000
  }

  @Test
  void matchingLotsWithAnUnknownCostStayLotsWithNoCost() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "add_shares", 5 * U, 4_000, 0);
    lot(a, s, null, "2024-01-01", 5 * U, null); // no cost and no opening txn

    JsonNode h = holding(a, s);

    assertMethod("LOTS", h);
    assertNullField(h, "costBasisCents"); // not the 4,000 an average would give
  }

  @Test
  void aSecurityWithOnlyADividendHasAnAverageCostOfZero() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "dividend", null, 4_200, 0);

    assertAverage(0, 0, holding(a, s));
  }

  @Test
  void aLinkedTransferCarriesTheExactCostToTheOtherAccountAndBack() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    String b = account("CANARY_SHARES b", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(b, "2024-01-01", s, "buy", 6 * U, 9_000, 0);
    // The totals on the transfer rows are not the cost and are not used.
    String in = inv(b, "2024-02-01", s, "transfer_in", 4 * U, 7_777, 0);
    String out = inv(a, "2024-02-01", s, "transfer_out", 4 * U, 9_999, 0);
    linkTransfer(out, in); // moves 10,000 x 4/10 = 4,000: a 6,000, b 13,000
    String backOut = inv(b, "2024-03-01", s, "transfer_out", 5 * U, 0, 0);
    String backIn = inv(a, "2024-03-01", s, "transfer_in", 5 * U, 0, 0);
    linkTransfer(backOut, backIn); // moves 13,000 x 5/10 = 6,500

    JsonNode ha = holding(a, s);
    JsonNode hb = holding(b, s);

    assertCents(11 * U, ha, "quantityE8");
    assertAverage(12_500, 0, ha); // 6,000 + 6,500
    assertCents(5 * U, hb, "quantityE8");
    assertAverage(6_500, 0, hb);
  }

  @Test
  void anUnlinkedTransferInCostsItsTotalOrIsUnknownWhenThatIsZero() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String stated = security("CANARY_FUND stated");
    String unstated = security("CANARY_FUND unstated");
    inv(a, "2024-01-01", stated, "transfer_in", 5 * U, 5_000, 0);
    inv(a, "2024-01-01", unstated, "buy", 5 * U, 1_000, 0);
    inv(a, "2024-02-01", unstated, "transfer_in", 5 * U, 0, 0);

    JsonNode account = accountOf(a);

    assertAverage(5_000, 0, holdingOf(account, stated));
    assertMethod("AVERAGE", holdingOf(account, unstated));
    assertNullField(holdingOf(account, unstated), "costBasisCents");
    assertNullField(account, "costBasisCents");
    assertCents(0, account, "realisedGainCents");
  }

  @Test
  void aLinkedTransferFromAnAccountOfAnotherCurrencyHasAnUnknownCost() throws Exception {
    String aud = account("CANARY_SHARES aud", "investment");
    String usd = account("CANARY_SHARES usd", "investment", "USD", false, 0, null, null);
    String s = security("CANARY_FUND");
    inv(aud, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    String out = inv(aud, "2024-02-01", s, "transfer_out", 4 * U, 0, 0);
    String in = inv(usd, "2024-02-01", s, "transfer_in", 4 * U, 0, 0);
    linkTransfer(out, in);

    assertAverage(6_000, 0, holding(aud, s));
    assertMethod("AVERAGE", holding(usd, s));
    assertNullField(holding(usd, s), "costBasisCents");
  }

  @Test
  void aLinkedTransferFromAnUnknownCostStaysUnknown() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    String b = account("CANARY_SHARES b", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "transfer_in", 10 * U, 0, 0); // unlinked, total 0
    String out = inv(a, "2024-02-01", s, "transfer_out", 4 * U, 0, 0);
    String in = inv(b, "2024-02-01", s, "transfer_in", 4 * U, 0, 0);
    linkTransfer(out, in);

    assertNullField(holding(a, s), "costBasisCents");
    assertNullField(holding(b, s), "costBasisCents");
    assertMethod("AVERAGE", holding(b, s));
  }

  @Test
  void sellingMoreThanIsHeldMakesCostAndRealisedGainUnknown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 2 * U, 200, 0);
    inv(a, "2024-02-01", s, "sell", 3 * U, 900, 0);

    JsonNode account = accountOf(a);

    assertMethod("AVERAGE", holdingOf(account, s));
    assertNullField(holdingOf(account, s), "costBasisCents");
    assertNullField(holdingOf(account, s), "realisedGainCents");
    assertNullField(account, "realisedGainCents");
  }

  @Test
  void theCostIsKnownAgainAfterAnOversoldPoolReturnsToZero() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 2 * U, 200, 0);
    inv(a, "2024-02-01", s, "sell", 3 * U, 900, 0); // 1 unit more than held
    inv(a, "2024-03-01", s, "buy", U, 100, 0); // back to 0 units
    inv(a, "2024-04-01", s, "buy", 4 * U, 400, 0);

    JsonNode h = holding(a, s);

    assertCents(4 * U, h, "quantityE8");
    assertCents(400, h, "costBasisCents");
    assertNullField(h, "realisedGainCents");
  }

  @Test
  void anActivityWithoutAQuantityMakesTheCostUnknown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String added = security("CANARY_FUND added");
    String removed = security("CANARY_FUND removed");
    inv(a, "2024-01-01", added, "buy", 10 * U, 1_000, 0);
    inv(a, "2024-02-01", added, "buy", null, 500, 0);
    inv(a, "2024-01-01", removed, "buy", 10 * U, 1_000, 0);
    inv(a, "2024-02-01", removed, "remove_shares", null, 0, 0);

    JsonNode account = accountOf(a);

    for (String s : List.of(added, removed)) {
      assertMethod("AVERAGE", holdingOf(account, s));
      assertNullField(holdingOf(account, s), "costBasisCents");
      assertCents(0, holdingOf(account, s), "realisedGainCents"); // nothing was sold
    }
  }

  @Test
  void aFirstActivityWithoutAQuantityLeavesTheCostOfLaterBuysUnknown() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", null, 500, 0); // nothing held yet, and 500 paid for it
    inv(a, "2024-02-01", s, "buy", 10 * U, 1_000, 0);
    inv(a, "2024-03-01", s, "sell", 4 * U, 600, 0);

    JsonNode h = holding(a, s);

    assertCents(6 * U, h, "quantityE8");
    assertNullField(h, "costBasisCents");
    assertNullField(h, "realisedGainCents");
  }

  @Test
  void transfersOnOneDayCarryTheCostOnWhicheverWasEnteredFirst() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    String b = account("CANARY_SHARES b", "investment");
    String c = account("CANARY_SHARES c", "investment");
    String s = security("CANARY_FUND");
    // From b to c is entered before the transfer from a to b that brings b the units.
    String outB = inv(b, "2024-02-01", s, "transfer_out", 4 * U);
    String inC = inv(c, "2024-02-01", s, "transfer_in", 4 * U);
    linkTransfer(outB, inC);
    String outA = inv(a, "2024-02-01", s, "transfer_out", 5 * U);
    String inB = inv(b, "2024-02-01", s, "transfer_in", 5 * U);
    linkTransfer(outA, inB);
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);

    assertAverage(5_000, 0, holding(a, s)); // 10,000 x 5/10
    assertAverage(1_000, 0, holding(b, s)); // 5,000 x 1/5
    assertAverage(4_000, 0, holding(c, s)); // 5,000 x 4/5
  }

  @Test
  void transfersOnOneDayThatNoAccountHoldsEnoughForHaveAnUnknownCost() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    String b = account("CANARY_SHARES b", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", U, 100, 0);
    String outA = inv(a, "2024-02-01", s, "transfer_out", 5 * U);
    String inB = inv(b, "2024-02-01", s, "transfer_in", 5 * U);
    linkTransfer(outA, inB);

    assertNullField(holding(a, s), "costBasisCents");
    assertNullField(holding(b, s), "costBasisCents");
  }

  @Test
  void aSaleWhileTheCostIsUnknownLeavesTheGainUnknownAfterTheCostRecovers() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 2 * U, 200, 0);
    inv(a, "2024-02-01", s, "add_shares", null, 0, 0); // cost unknown
    inv(a, "2024-03-01", s, "sell", 2 * U, 300, 0); // the pool is back to 0 units
    inv(a, "2024-04-01", s, "buy", 3 * U, 900, 0);

    JsonNode h = holding(a, s);

    assertCents(900, h, "costBasisCents");
    assertNullField(h, "realisedGainCents");
  }

  @Test
  void anOpenShortWithoutLotsHasNoCostAndACoveredOneDoesNotTouchIt() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String open = security("CANARY_FUND open");
    String only = security("CANARY_FUND only");
    String covered = security("CANARY_FUND covered");
    inv(a, "2024-01-01", open, "buy", 10 * U, 1_000, 0);
    inv(a, "2024-02-01", open, "short_sell", 4 * U, 800, 0);
    inv(a, "2024-02-01", only, "short_sell", 4 * U, 800, 0);
    inv(a, "2024-01-01", covered, "buy", 10 * U, 1_000, 0);
    inv(a, "2024-02-01", covered, "short_sell", 4 * U, 800, 0);
    inv(a, "2024-03-01", covered, "cover_short", 4 * U, 600, 0);

    JsonNode account = accountOf(a);

    for (String s : List.of(open, only)) {
      assertMethod("AVERAGE", holdingOf(account, s));
      assertNullField(holdingOf(account, s), "costBasisCents");
    }
    assertAverage(1_000, 0, holdingOf(account, covered));
  }

  @Test
  void anOpenShortBesideLotsThatMatchTheLongUnitsStaysLots() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    buyLot(a, "2024-01-01", s, 10 * U, 1_000, null);
    inv(a, "2024-02-01", s, "short_sell", 4 * U, 800, 0);

    JsonNode h = holding(a, s);

    assertCents(6 * U, h, "quantityE8");
    assertMethod("LOTS", h);
    assertNullField(h, "costBasisCents");
  }

  @Test
  void activitiesOfOneDayApplyInAFixedOrderWhateverTheRowOrder() throws Exception {
    String a = account("CANARY_SHARES a", "investment");
    String b = account("CANARY_SHARES b", "investment");
    String s = security("CANARY_FUND");
    // Each day's rows are inserted in the reverse of the order they apply in.
    String out = inv(a, "2024-01-31", s, "transfer_out", 4 * U, 0, 0);
    inv(a, "2024-01-31", s, "buy", 4 * U, 4_000, 0);
    inv(b, "2024-01-31", s, "sell", 6 * U, 9_000, 0);
    String in = inv(b, "2024-01-31", s, "transfer_in", 4 * U, 0, 0);
    inv(b, "2024-01-31", s, "return_of_capital", null, 7_000, 0);
    inv(b, "2024-01-31", s, "buy", 6 * U, 6_000, 0);
    linkTransfer(out, in);

    JsonNode hb = holding(b, s);

    assertAverage(0, 0, holding(a, s));
    assertCents(4 * U, hb, "quantityE8");
    // buy 6,000; capital 7,000 leaves 0 and 1,000 gain; transfer adds 4,000 (10 units); the sale
    // removes 4,000 x 6/10 = 2,400: cost 1,600, gain 1,000 + 9,000 - 2,400
    assertAverage(1_600, 7_600, hb);
  }

  @Test
  void voidAndFutureActivitiesDoNotTouchTheAverageCost() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND");
    inv(a, "2024-01-01", s, "buy", 10 * U, 10_000, 0);
    inv(a, "2024-02-01", s, "buy", 5 * U, 50_000, 1);
    inv(a, "2024-02-01", s, "sell", 5 * U, 50_000, 1);
    inv(a, "2024-02-01", s, "return_of_capital", null, 500, 1);
    inv(a, "2999-01-01", s, "buy", 5 * U, 50_000, 0);
    inv(a, "2999-01-01", s, "sell", 5 * U, 50_000, 0);
    inv(a, "2999-01-01", s, "return_of_capital", null, 500, 0);

    JsonNode h = holding(a, s);

    assertCents(10 * U, h, "quantityE8");
    assertAverage(10_000, 0, h);
  }

  @Test
  void averageCostAndGainAreRoundedOnceNotPerSale() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String cost = security("CANARY_FUND cost");
    String gain = security("CANARY_FUND gain");
    String half = security("CANARY_FUND half");
    inv(a, "2024-01-01", cost, "buy", 3 * U, 200, 0);
    inv(a, "2024-02-01", cost, "sell", U, 100, 0);
    inv(a, "2024-03-01", cost, "sell", U, 100, 0);
    inv(a, "2024-01-01", gain, "buy", 3 * U, 1_000, 0);
    inv(a, "2024-02-01", gain, "sell", U, 500, 0);
    inv(a, "2024-03-01", gain, "sell", U, 500, 0);
    inv(a, "2024-01-01", half, "buy", 2 * U, 101, 0);
    inv(a, "2024-02-01", half, "sell", U, 50, 0);

    JsonNode account = accountOf(a);

    // cost 200 / 3 = 66.67 -> 67 (rounding each sale leaves 66); gain 200 - 133.33 = 66.67 -> 67
    // (33 + 33 = 66 per sale)
    assertAverage(67, 67, holdingOf(account, cost));
    // cost 1,000 / 3 = 333.33; gain 1,000 - 666.67 = 333.33 -> 333 (167 + 167 = 334 per sale)
    assertAverage(333, 333, holdingOf(account, gain));
    // cost 50.5 -> 51; gain 50 - 50.5 = -0.5 -> -1, away from zero
    assertAverage(51, -1, holdingOf(account, half));
  }

  @Test
  void anAverageCostBeyondSixtyFourBitsIsNullAndTheRestIsStillListed() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String huge = security("CANARY_FUND huge");
    String edge = security("CANARY_FUND edge");
    String fine = security("CANARY_FUND fine");
    inv(a, "2024-01-01", huge, "buy", U, 9_000_000_000_000_000_000L, 0);
    inv(a, "2024-01-02", huge, "buy", U, 9_000_000_000_000_000_000L, 0);
    inv(a, "2024-01-01", edge, "buy", U, Long.MAX_VALUE, 0);
    inv(a, "2024-01-01", fine, "buy", U, 100, 0);

    JsonNode account = accountOf(a);

    assertNullField(holdingOf(account, huge), "costBasisCents");
    assertCents(Long.MAX_VALUE, holdingOf(account, edge), "costBasisCents");
    assertCents(100, holdingOf(account, fine), "costBasisCents");
    assertNullField(account, "costBasisCents");
  }

  // ---- 11. privacy -----------------------------------------------------------------------------

  @Test
  void namesSymbolsAndMemosNeverReachTheLogEvenAfterErrorResponses() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    String a = account("CANARY_SHARES", "investment", "AUD", false, 0, null, bank);
    String s = security("CANARY_FUND", "CANARY_SYM", "AUD");
    String v = valueOnly("CANARY_SHARES value", "investment");
    buyLot(a, "2024-01-01", s, 10 * U, 10_000, null);

    investments();
    post(
        prices(s),
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"" + cents(100) + "\"}",
        200);
    post(
        valuations(v),
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":100,\"memo\":\"CANARY_MEMO\"}",
        201);
    // Error responses: none echoes a request value, none logs one.
    post(
        prices(s),
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\",\"CANARY_PROP\":1}",
        400);
    post(prices(s), "{\"currencyCode\":\"AUD\",\"asOf\":\"CANARY_MEMO\",\"priceE10\":\"1\"}", 400);
    post(
        prices(s),
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"} CANARY_MEMO",
        400);
    post(prices(s), "{\"CANARY_PROP\":1,\"CANARY_PROP\":2}", 400);
    post(
        prices(Uid.next()),
        "{\"currencyCode\":\"AUD\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}",
        404);
    post(prices(s), "text/plain", "CANARY_MEMO", 415);
    post(
        prices(s),
        "{\"currencyCode\":\"CANARY_PROP\",\"asOf\":\"2024-02-29\",\"priceE10\":\"1\"}",
        409);
    post(
        valuations(v),
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":\"CANARY_MEMO\"}",
        400);
    // Larger than the API takes.
    post(
        valuations(v),
        "{\"postedOn\":\"2024-01-01\",\"currencyCode\":\"AUD\",\"valueCents\":"
            + Long.MAX_VALUE
            + ",\"memo\":\"CANARY_MEMO\"}",
        400);
    post(
        valuations(v),
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1,\"memo\":[\"CANARY_MEMO\"]}",
        400);
    post(
        valuations(bank),
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1,\"memo\":\"CANARY_MEMO\"}",
        409);
    post(
        valuations(Uid.next()),
        "{\"postedOn\":\"2024-01-31\",\"currencyCode\":\"AUD\",\"valueCents\":1}",
        404);

    assertLogHasNoCanary();
  }
}
