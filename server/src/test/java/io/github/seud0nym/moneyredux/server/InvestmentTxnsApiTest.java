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
import java.net.URLEncoder;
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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An investment account's transactions (issue 631): GET /api/accounts/{uid}/investment-transactions
 * over a seeded book. Synthetic data, canary strings. Quantities are e8 (1 unit = 100_000_000),
 * prices e10 (1 cent per unit = 100_000_000).
 */
class InvestmentTxnsApiTest {

  private static final String[] CANARIES = {
    "CANARY_SHARES", "CANARY_FUND", "CANARY_SYM", "CANARY_MEMO", "CANARY_CASH"
  };
  private static final long U = 100_000_000L; // one unit, e8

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
    try (PreparedStatement ps =
        conn.prepareStatement("select id from " + table + " where uid = ?")) {
      ps.setString(1, uid);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  /** Price in e10 for a price given in cents per unit. */
  private static long cents(long priceCents) {
    return priceCents * 100_000_000L;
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

  private String security(String name, String symbol) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into security(uid, name, symbol, kind, currency_code)"
            + " values (?, ?, ?, 'share', 'AUD')",
        uid,
        name,
        symbol);
    return uid;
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

  private String txn(String accountUid, String date, String kind, long amountCents)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, ?, ?, ?, 'cleared', 0)",
        uid,
        id("account", accountUid),
        date,
        kind,
        amountCents);
    return uid;
  }

  /** An investment txn with its investment_txn row (amount 0: the cash is elsewhere). */
  private String inv(
      String accountUid,
      String date,
      String securityUid,
      String activity,
      Long quantityE8,
      Long priceE10,
      long totalCents)
      throws SQLException {
    String uid = txn(accountUid, date, "investment", 0);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, quantity_e8, price_e10,"
            + " total_cents) values (?, ?, ?, ?, ?, ?)",
        id("txn", uid),
        securityUid == null ? null : id("security", securityUid),
        activity,
        quantityE8,
        priceE10,
        totalCents);
    return uid;
  }

  private String dividend(String accountUid, String date) throws SQLException {
    return inv(accountUid, date, null, "dividend", null, null, 4_200);
  }

  private void voidTxn(String uid) throws SQLException {
    exec("update txn set is_void = 1 where uid = ?", uid);
  }

  /** A split of cashTxnUid that is the cash leg of the activity invUid. */
  private void cashLeg(String cashTxnUid, String invUid, long amountCents) throws SQLException {
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, 0, ?, ?)",
        Uid.next(),
        id("txn", cashTxnUid),
        amountCents,
        id("txn", invUid));
  }

  /** Pairs the two sides of a transfer of shares: each row points at the other. */
  private void linkTransfer(String outUid, String inUid) throws SQLException {
    String sql = "update investment_txn set transfer_txn_id = ? where txn_id = ?";
    exec(sql, id("txn", inUid), id("txn", outUid));
    exec(sql, id("txn", outUid), id("txn", inUid));
  }

  // ---- HTTP helpers ----------------------------------------------------------------------------

  private JsonNode get(String path, int expectedStatus) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), "status of " + path);
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
    if (expectedStatus >= 400) {
      assertFalse(r.body().contains("CANARY"), "error body must not echo data");
    }
    return json.readTree(r.body());
  }

  private static String path(String accountUid) {
    return "/api/accounts/" + accountUid + "/investment-transactions";
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static boolean isNull(JsonNode node, String field) {
    JsonNode n = node.get(field);
    return n == null || n.isNull();
  }

  private static void assertNulls(JsonNode node, String... fields) {
    for (String field : fields) {
      assertTrue(isNull(node, field), field + " must be null");
    }
  }

  /** A figure as the API sends it: a quantity or price as a decimal string, cents as a number. */
  private static void assertLong(long expected, JsonNode node, String field) {
    assertFalse(isNull(node, field), field + " must not be null");
    boolean scaled = field.endsWith("E8") || field.endsWith("E10");
    assertEquals(scaled, node.get(field).isTextual(), field + " as a string");
    assertEquals(Long.toString(expected), node.get(field).asText(), field);
  }

  private static List<String> uids(JsonNode page) {
    List<String> out = new ArrayList<>();
    for (JsonNode r : page.get("rows")) {
      out.add(r.get("uid").asText());
    }
    return out;
  }

  private static JsonNode rowOf(JsonNode page, String uid) {
    for (JsonNode r : page.get("rows")) {
      if (uid.equals(r.get("uid").asText())) {
        return r;
      }
    }
    throw new AssertionError("row not on page: " + uid);
  }

  private static void assertEmptyPage(JsonNode page) {
    assertEquals(0, page.get("rows").size());
    assertEquals(0, page.get("totalRows").asInt());
    assertEquals(0, page.get("firstIndex").asInt());
    assertNulls(page, "prevCursor", "nextCursor");
  }

  /** Seven activities across month and year ends, the fourth void. Uids in register order. */
  private List<String> seedSeven(String a) throws SQLException {
    String last = dividend(a, "2025-01-01");
    String first = dividend(a, "2023-12-31");
    String second = dividend(a, "2024-01-01");
    String third = dividend(a, "2024-01-01");
    String fourth = dividend(a, "2024-01-31");
    String fifth = dividend(a, "2024-02-29");
    String sixth = dividend(a, "2024-03-01");
    voidTxn(third);
    return List.of(first, second, third, fourth, fifth, sixth, last);
  }

  // ---- 1. rows ---------------------------------------------------------------------------------

  @Test
  void aRowGivesTheStoredActivityItsSecurityAndItsFigures() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", "CANARY_SYM");
    String buy = inv(a, "2024-06-30", s, "buy", 35 * U, cents(35_000), 1_226_250);
    exec("update investment_txn set commission_cents = 1250 where txn_id = ?", id("txn", buy));
    exec("update txn set memo = 'CANARY_MEMO', cleared_state = 'reconciled' where uid = ?", buy);

    JsonNode page = get(path(a), 200);

    assertEquals(a, page.get("accountUid").asText());
    assertEquals("AUD", page.get("currency").asText());
    assertEquals(1, page.get("totalRows").asInt());
    JsonNode r = rowOf(page, buy);
    assertEquals("2024-06-30", r.get("postedOn").asText());
    assertEquals("buy", r.get("activity").asText());
    assertEquals(s, r.get("securityUid").asText());
    assertEquals("CANARY_FUND", r.get("securityName").asText());
    assertEquals("CANARY_SYM", r.get("symbol").asText());
    assertEquals("AUD", r.get("securityCurrency").asText());
    assertEquals("reconciled", r.get("clearedState").asText());
    assertFalse(r.get("voided").asBoolean());
    assertLong(35 * U, r, "quantityE8");
    assertLong(cents(35_000), r, "priceE10");
    assertLong(1_250, r, "commissionCents");
    assertLong(1_226_250, r, "totalCents");
    assertFalse(r.get("splitAdjusted").asBoolean());
    assertEquals("CANARY_MEMO", r.get("memo").asText());
    assertNulls(r, "transfer", "cash");
  }

  @Test
  void absentSecuritySymbolAndFiguresAreNullAndTotalsStayUnsigned() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", null);
    String income = dividend(a, "2024-01-01");
    String sell = inv(a, "2024-01-02", s, "sell", U, cents(100), 100);
    String expense = inv(a, "2024-01-03", null, "other_expense", null, null, 0);

    JsonNode page = get(path(a), 200);

    JsonNode d = rowOf(page, income);
    assertNulls(d, "securityUid", "securityName", "symbol", "securityCurrency");
    assertNulls(d, "quantityE8", "priceE10", "commissionCents", "memo");
    assertLong(4_200, d, "totalCents");
    JsonNode sold = rowOf(page, sell);
    assertNulls(sold, "symbol");
    assertLong(U, sold, "quantityE8");
    assertLong(100, sold, "totalCents");
    assertLong(0, rowOf(page, expense), "totalCents");
  }

  @Test
  void aZeroTotalOrPriceIsNullOnlyForRemovalsAndShareTransfers() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", null);
    List<String> without = new ArrayList<>();
    List<String> with = new ArrayList<>();
    for (String activity :
        List.of(
            "remove_shares",
            "transfer_in",
            "transfer_out",
            "transfer_in_short",
            "transfer_out_short")) {
      without.add(inv(a, "2024-01-01", s, activity, U, 0L, 0));
      with.add(inv(a, "2024-01-02", s, activity, U, cents(7), 7));
    }
    String add = inv(a, "2024-01-03", s, "add_shares", U, 0L, 0);

    JsonNode page = get(path(a), 200);

    for (String uid : without) {
      assertNulls(rowOf(page, uid), "totalCents", "priceE10");
    }
    for (String uid : with) {
      assertLong(7, rowOf(page, uid), "totalCents");
      assertLong(cents(7), rowOf(page, uid), "priceE10");
    }
    assertLong(0, rowOf(page, add), "totalCents");
    assertLong(0, rowOf(page, add), "priceE10");
  }

  @Test
  void onlyInvestmentActivitiesOfThisAccountAreListedAndCounted() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String other = account("CANARY_SHARES other", "investment");
    String own = dividend(a, "2024-01-02");
    dividend(other, "2024-01-02");
    txn(a, "2024-01-01", "standard", 500);
    txn(a, "2024-01-03", "valuation", 500);

    JsonNode page = get(path(a), 200);

    assertEquals(List.of(own), uids(page));
    assertEquals(1, page.get("totalRows").asInt());
  }

  @Test
  void anAccountWithoutInvestmentActivitiesGivesAnEmptyPage() throws Exception {
    String bank = account("CANARY_CASH", "bank");
    txn(bank, "2024-01-01", "standard", 100);
    String a = account("CANARY_SHARES", "investment");

    for (String uid : List.of(bank, a)) {
      for (String query : List.of("", "?direction=backward")) {
        JsonNode page = get(path(uid) + query, 200);
        assertEquals(uid, page.get("accountUid").asText());
        assertEquals("AUD", page.get("currency").asText());
        assertEmptyPage(page);
      }
    }
  }

  // ---- 2. transfers and cash legs --------------------------------------------------------------

  @Test
  void bothSidesOfAShareTransferNameTheOtherAccount() throws Exception {
    String a = account("CANARY_SHARES from", "investment");
    String b = account("CANARY_SHARES to", "investment");
    String s = security("CANARY_FUND", null);
    String out = inv(a, "2024-01-31", s, "transfer_out", U, null, 0);
    String in = inv(b, "2024-02-01", s, "transfer_in", U, null, 0);
    linkTransfer(out, in);

    JsonNode fromA = rowOf(get(path(a), 200), out).get("transfer");
    JsonNode fromB = rowOf(get(path(b), 200), in).get("transfer");

    assertEquals(b, fromA.get("accountUid").asText());
    assertEquals("CANARY_SHARES to", fromA.get("accountName").asText());
    assertEquals(in, fromA.get("txnUid").asText());
    assertEquals(a, fromB.get("accountUid").asText());
    assertEquals("CANARY_SHARES from", fromB.get("accountName").asText());
    assertEquals(out, fromB.get("txnUid").asText());
  }

  @Test
  void theCashLegNamesTheTransactionWhoseSplitItIsInEitherAccount() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String bank = account("CANARY_CASH", "bank");
    String linked = dividend(a, "2024-01-01");
    String bankTxn = txn(bank, "2024-01-01", "standard", 4_200);
    cashLeg(bankTxn, linked, 4_200);
    String own = dividend(a, "2024-01-02");
    exec("update txn set amount_cents = 4200 where uid = ?", own);
    cashLeg(own, own, 4_200);

    JsonNode page = get(path(a), 200);

    JsonNode other = rowOf(page, linked).get("cash");
    assertEquals(bank, other.get("accountUid").asText());
    assertEquals("CANARY_CASH", other.get("accountName").asText());
    assertEquals(bankTxn, other.get("txnUid").asText());
    JsonNode here = rowOf(page, own).get("cash");
    assertEquals(a, here.get("accountUid").asText());
    assertEquals("CANARY_SHARES", here.get("accountName").asText());
    assertEquals(own, here.get("txnUid").asText());
    assertNulls(rowOf(page, linked), "transfer");
  }

  // ---- 3. stock splits -------------------------------------------------------------------------

  @Test
  void aSaleBeforeAnEightForOneSplitIsGivenInTodaysUnits() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", null);
    splitOf(s, "2024-12-03", 8, 1);
    String sell = inv(a, "2024-12-02", s, "sell", 20 * U, cents(500_000), 9_950_000);
    exec("update investment_txn set commission_cents = 50000 where txn_id = ?", id("txn", sell));

    JsonNode r = rowOf(get(path(a), 200), sell);

    assertLong(160 * U, r, "quantityE8");
    assertLong(cents(62_500), r, "priceE10");
    assertLong(9_950_000, r, "totalCents");
    assertLong(50_000, r, "commissionCents");
    assertTrue(r.get("splitAdjusted").asBoolean());
  }

  @Test
  void aSplitAppliesOnlyToEarlierRowsOfItsSecurityThatHaveAQuantityOrPrice() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", null);
    String other = security("CANARY_FUND other", null);
    splitOf(s, "2024-06-01", 2, 1);
    String before = inv(a, "2024-05-31", s, "buy", U, cents(100), 100);
    String on = inv(a, "2024-06-01", s, "buy", U, cents(100), 100);
    String unsplit = inv(a, "2024-01-01", other, "buy", U, cents(100), 100);
    String income = inv(a, "2024-01-01", s, "dividend", null, null, 100);
    String quantityOnly = inv(a, "2024-01-01", s, "add_shares", U, null, 0);
    splitOf(other, "2999-01-01", 2, 1);

    JsonNode page = get(path(a), 200);

    assertTrue(rowOf(page, before).get("splitAdjusted").asBoolean());
    assertLong(2 * U, rowOf(page, before), "quantityE8");
    assertLong(cents(50), rowOf(page, before), "priceE10");
    for (String uid : List.of(on, unsplit)) {
      assertFalse(rowOf(page, uid).get("splitAdjusted").asBoolean());
      assertLong(U, rowOf(page, uid), "quantityE8");
      assertLong(cents(100), rowOf(page, uid), "priceE10");
    }
    assertFalse(rowOf(page, income).get("splitAdjusted").asBoolean());
    assertNulls(rowOf(page, income), "quantityE8", "priceE10");
    assertTrue(rowOf(page, quantityOnly).get("splitAdjusted").asBoolean());
    assertLong(2 * U, rowOf(page, quantityOnly), "quantityE8");
    assertNulls(rowOf(page, quantityOnly), "priceE10");
  }

  @Test
  void compoundedSplitsAreRoundedHalfUpOnceFromTheExactValue() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String twice = security("CANARY_FUND twice", null);
    String forward = security("CANARY_FUND forward", null);
    String back = security("CANARY_FUND back", null);
    splitOf(twice, "2024-03-01", 3, 2);
    splitOf(twice, "2024-06-01", 3, 2);
    splitOf(forward, "2024-06-01", 2, 1);
    splitOf(back, "2024-06-01", 1, 2);
    // 1 x 9/4 = 2.25 -> 2 (step by step: 3); 10 x 4/9 = 4.44 -> 4 (step by step: 5).
    String compound = inv(a, "2024-01-01", twice, "buy", 1L, 10L, 100);
    String halfPrice = inv(a, "2024-01-01", forward, "buy", 1L, 3L, 100); // 1.5 -> 2
    String halfQuantity = inv(a, "2024-01-01", back, "buy", 5L, 3L, 100); // 2.5 -> 3

    JsonNode page = get(path(a), 200);

    assertLong(2, rowOf(page, compound), "quantityE8");
    assertLong(4, rowOf(page, compound), "priceE10");
    assertLong(2, rowOf(page, halfPrice), "priceE10");
    assertLong(3, rowOf(page, halfQuantity), "quantityE8");
    assertLong(6, rowOf(page, halfQuantity), "priceE10");
    assertLong(100, rowOf(page, compound), "totalCents");
  }

  @Test
  void aQuantityOrPriceBeyondSixtyFourBitsAfterASplitIsNullAndThePageStillAnswers()
      throws Exception {
    String a = account("CANARY_SHARES", "investment");
    String s = security("CANARY_FUND", null);
    splitOf(s, "2024-06-01", 2, 1);
    String huge = inv(a, "2024-01-01", s, "buy", 9_000_000_000_000_000_000L, cents(100), 100);
    String fine = inv(a, "2024-01-02", s, "buy", U, cents(100), 100);
    String merged = security("CANARY_FUND merged", null);
    splitOf(merged, "2024-06-01", 1, 2);
    String dear = inv(a, "2024-01-03", merged, "buy", 2 * U, 9_000_000_000_000_000_000L, 100);

    JsonNode page = get(path(a), 200);

    assertNulls(rowOf(page, huge), "quantityE8");
    assertLong(cents(50), rowOf(page, huge), "priceE10");
    assertLong(2 * U, rowOf(page, fine), "quantityE8");
    assertNulls(rowOf(page, dear), "priceE10");
    assertLong(U, rowOf(page, dear), "quantityE8");
  }

  // ---- 4. order, paging and dates --------------------------------------------------------------

  @Test
  void rowsComeInRegisterOrderAndVoidRowsAreMarkedAndCounted() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    List<String> u = seedSeven(a);

    JsonNode page = get(path(a), 200);

    assertEquals(u, uids(page));
    assertEquals(7, page.get("totalRows").asInt());
    assertEquals(0, page.get("firstIndex").asInt());
    assertNulls(page, "prevCursor", "nextCursor");
    for (String uid : u) {
      assertEquals(uid.equals(u.get(2)), rowOf(page, uid).get("voided").asBoolean());
    }
  }

  @Test
  void cursorsPageForwardAndBackwardOverEveryRowOnce() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    List<String> u = seedSeven(a);

    for (boolean backward : new boolean[] {false, true}) {
      for (int limit : new int[] {1, 2, 3, 7}) {
        List<String> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
          String query =
              "?limit="
                  + limit
                  + (backward ? "&direction=backward" : "")
                  + (cursor == null ? "" : "&cursor=" + enc(cursor));
          JsonNode page = get(path(a) + query, 200);
          List<String> rows = uids(page);
          assertEquals(7, page.get("totalRows").asInt());
          int firstIndex = backward ? 7 - seen.size() - rows.size() : seen.size();
          assertEquals(firstIndex, page.get("firstIndex").asInt(), query);
          assertEquals(firstIndex == 0, isNull(page, "prevCursor"), query);
          assertEquals(firstIndex + rows.size() == 7, isNull(page, "nextCursor"), query);
          seen.addAll(backward ? 0 : seen.size(), rows);
          String next = backward ? "prevCursor" : "nextCursor";
          cursor = isNull(page, next) ? null : page.get(next).asText();
          pages++;
        } while (cursor != null && pages <= 7);
        assertEquals(u, seen, "limit " + limit + (backward ? " backward" : " forward"));
        assertEquals((7 + limit - 1) / limit, pages);
      }
    }
  }

  @Test
  void fromAndToAreInclusiveAndCountOnlyTheRange() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    List<String> u = seedSeven(a);

    JsonNode range = get(path(a) + "?from=2024-01-01&to=2024-02-29", 200);
    JsonNode newest =
        get(path(a) + "?from=2024-01-01&to=2024-02-29&limit=2&direction=backward", 200);

    assertEquals(u.subList(1, 5), uids(range));
    assertEquals(4, range.get("totalRows").asInt());
    assertEquals(0, range.get("firstIndex").asInt());
    assertNulls(range, "prevCursor", "nextCursor");
    assertEquals(u.subList(3, 5), uids(newest));
    assertEquals(2, newest.get("firstIndex").asInt());
    assertEmptyPage(get(path(a) + "?from=2030-01-01", 200));
    assertEmptyPage(get(path(a) + "?from=2024-03-01&to=2024-01-01", 200));
  }

  @Test
  void defaultLimitIsOneHundredAndTheLimitsAtTheEdgesAreAccepted() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    for (int i = 0; i < 101; i++) {
      dividend(a, LocalDate.of(2024, 1, 1).plusDays(i).toString());
    }

    JsonNode first = get(path(a), 200);
    JsonNode all = get(path(a) + "?limit=500", 200);

    assertEquals(100, first.get("rows").size());
    assertFalse(isNull(first, "nextCursor"));
    assertEquals(101, all.get("rows").size());
    assertEquals(uids(all).subList(0, 100), uids(first));
    assertEquals(1, get(path(a) + "?limit=1", 200).get("rows").size());
    List<String> newestFirst = new ArrayList<>(uids(get(path(a) + "?direction=backward", 200)));
    Collections.reverse(newestFirst);
    assertEquals(uids(all).get(100), newestFirst.get(0));
    assertEquals(100, newestFirst.size());
  }

  // ---- 5. errors -------------------------------------------------------------------------------

  @Test
  void unknownAccountIsNotFoundWithAnErrorCode() throws Exception {
    for (String uid : List.of(Uid.next(), "not-a-uid")) {
      JsonNode e = get(path(uid), 404);
      assertEquals("NOT_FOUND", e.path("code").asText());
      assertEquals(0, e.path("params").size());
    }
  }

  @Test
  void malformedQueryParametersAreBadRequestsNamingTheField() throws Exception {
    String a = account("CANARY_SHARES", "investment");
    dividend(a, "2024-01-01");
    String[][] cases = {
      {"from=2024-02-30", "from"},
      {"from=%2B10000-01-01", "from"},
      {"to=2024-13-01", "to"},
      {"to=20240101", "to"},
      {"cursor=garbage!!", "cursor"},
      {"direction=BACKWARD", "direction"},
      {"direction=", "direction"},
      {"limit=0", "limit"},
      {"limit=501", "limit"},
      {"limit=-1", "limit"},
      {"limit=abc", "limit"}
    };
    for (String[] c : cases) {
      JsonNode e = get(path(a) + "?" + c[0], 400);
      assertEquals("BAD_REQUEST", e.path("code").asText(), c[0]);
      assertEquals(c[1], e.path("params").path("field").asText(), c[0]);
    }
  }

  // ---- 6. OpenAPI ------------------------------------------------------------------------------

  @Test
  void theOpenApiDescriptionListsTheRouteAndSaysTheTotalIsUnsigned() throws Exception {
    JsonNode paths = get("/api/openapi.json", 200).get("paths");

    String route = "/api/accounts/{uid}/investment-transactions";
    assertTrue(paths.has(route), "no " + route);
    String description = paths.get(route).get("get").path("description").asText();
    assertTrue(description.toLowerCase(Locale.ROOT).contains("unsigned"), "description");
  }
}
