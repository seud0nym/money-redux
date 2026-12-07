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
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The account register endpoint (GET /api/accounts/{uid}/register) over a seeded book: order,
 * running balances, paging, date ranges, split summaries, transfers, investment cash legs, errors
 * and speed. Synthetic data, canary strings.
 */
class RegisterApiTest {

  private static final String[] CANARIES = {
    "CANARY_PAYEE",
    "CANARY_MEMO",
    "CANARY_NUMBER",
    "CANARY_BILLS",
    "CANARY_POWER",
    "CANARY_CHEQUE",
    "CANARY_SAVINGS",
    "CANARY_SHARES",
    "CANARY_OTHER"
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
    app = ServerApp.create(c, log, tracker, null, book, null);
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

  private String category(String name, String parentUid, int depth) throws SQLException {
    String uid = Uid.next();
    Long parentId = parentUid == null ? null : id("category", parentUid);
    exec(
        "insert into category(uid, parent_id, depth, kind, name) values (?, ?, ?, 'expense', ?)",
        uid,
        parentId,
        depth,
        name);
    return uid;
  }

  private String txn(String accountUid, String date, long cents) throws SQLException {
    return txn(accountUid, date, "standard", cents, 0, null, null, null);
  }

  private String txn(
      String accountUid,
      String date,
      String kind,
      long cents,
      int isVoid,
      String payeeUid,
      String memo,
      String number)
      throws SQLException {
    String uid = Uid.next();
    Long payeeId = payeeUid == null ? null : id("payee", payeeUid);
    exec(
        "insert into txn(uid, account_id, posted_on, kind, number, payee_id, memo, amount_cents,"
            + " cleared_state, is_void) values (?, ?, ?, ?, ?, ?, ?, ?, 'cleared', ?)",
        uid,
        id("account", accountUid),
        date,
        kind,
        number,
        payeeId,
        memo,
        cents,
        isVoid);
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

  /**
   * Inserts count txns (one split each) into one account in batches inside one transaction, with
   * explicit ids from firstId. perDay txns share each date. Every voidEvery-th txn is void (0:
   * none). Returns the effective (non-void) amount of each txn, in order: void ones are 0.
   */
  private long[] bulk(
      String accountUid, long firstId, int count, LocalDate firstDate, int perDay, int voidEvery)
      throws SQLException {
    long accountId = id("account", accountUid);
    long[] effective = new long[count];
    conn.setAutoCommit(false);
    try {
      try (PreparedStatement t =
          conn.prepareStatement(
              "insert into txn(id, uid, account_id, posted_on, kind, amount_cents, cleared_state,"
                  + " is_void) values (?, ?, ?, ?, 'standard', ?, 'cleared', ?)")) {
        for (int i = 0; i < count; i++) {
          long cents = ((i * 37L) % 2001) - 1000;
          boolean isVoid = voidEvery > 0 && (i + 1) % voidEvery == 0;
          effective[i] = isVoid ? 0 : cents;
          t.setLong(1, firstId + i);
          t.setString(2, Uid.next());
          t.setLong(3, accountId);
          t.setString(4, firstDate.plusDays(i / perDay).toString());
          t.setLong(5, cents);
          t.setInt(6, isVoid ? 1 : 0);
          t.addBatch();
          if ((i + 1) % 5_000 == 0) {
            t.executeBatch();
          }
        }
        t.executeBatch();
      }
      try (PreparedStatement s =
          conn.prepareStatement(
              "insert into txn_split(uid, txn_id, line_no, amount_cents) values (?, ?, 0, ?)")) {
        for (int i = 0; i < count; i++) {
          long cents = ((i * 37L) % 2001) - 1000;
          s.setString(1, Uid.next());
          s.setLong(2, firstId + i);
          s.setLong(3, cents);
          s.addBatch();
          if ((i + 1) % 5_000 == 0) {
            s.executeBatch();
          }
        }
        s.executeBatch();
      }
      conn.commit();
    } catch (SQLException | RuntimeException e) {
      conn.rollback();
      throw e;
    } finally {
      conn.setAutoCommit(true);
    }
    return effective;
  }

  // ---- HTTP helpers ----------------------------------------------------------------------------

  private void assertLogHasNoCanary() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
  }

  private JsonNode get(String path, int expectedStatus) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), "status of " + path);
    assertLogHasNoCanary();
    return json.readTree(r.body());
  }

  /** Wall time in milliseconds of the best of three GETs, each of which must answer 200. */
  private long bestMillis(String path) throws Exception {
    long best = Long.MAX_VALUE;
    for (int i = 0; i < 3; i++) {
      long t0 = System.nanoTime();
      HttpResponse<String> r =
          http.send(
              HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
              HttpResponse.BodyHandlers.ofString());
      long ms = (System.nanoTime() - t0) / 1_000_000;
      assertEquals(200, r.statusCode(), "status of " + path);
      best = Math.min(best, ms);
    }
    assertLogHasNoCanary();
    return best;
  }

  private String reg(String accountUid) {
    return "/api/accounts/" + accountUid + "/register";
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static boolean isNull(JsonNode node, String field) {
    JsonNode n = node.get(field);
    return n == null || n.isNull();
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

  private static long lastRunning(JsonNode page) {
    JsonNode rows = page.get("rows");
    return rows.get(rows.size() - 1).get("runningBalanceCents").asLong();
  }

  /** Follows nextCursor with the given limit and extra query (from/to) until it is null. */
  private List<JsonNode> pages(String accountUid, String query, int limit) throws Exception {
    List<JsonNode> pages = new ArrayList<>();
    String cursor = null;
    for (int guard = 0; guard < 1_000; guard++) {
      String path =
          reg(accountUid)
              + "?limit="
              + limit
              + (query.isEmpty() ? "" : "&" + query)
              + (cursor == null ? "" : "&cursor=" + enc(cursor));
      JsonNode page = get(path, 200);
      pages.add(page);
      assertTrue(page.get("rows").size() <= limit, "page larger than limit");
      if (isNull(page, "nextCursor")) {
        return pages;
      }
      assertFalse(page.get("nextCursor").asText().isEmpty());
      cursor = page.get("nextCursor").asText();
    }
    throw new AssertionError("paging did not end");
  }

  /** Pages are continuous: same rows as one big page, each start balance is the previous end. */
  private void assertPagesMatchBig(List<JsonNode> pages, JsonNode big) {
    List<String> joined = new ArrayList<>();
    for (JsonNode p : pages) {
      joined.addAll(uids(p));
    }
    assertEquals(uids(big), joined);
    assertEquals(
        big.get("startBalanceCents").asLong(), pages.get(0).get("startBalanceCents").asLong());
    int bigIndex = 0;
    for (int i = 0; i < pages.size(); i++) {
      JsonNode p = pages.get(i);
      if (i > 0 && pages.get(i - 1).get("rows").size() > 0) {
        assertEquals(
            lastRunning(pages.get(i - 1)),
            p.get("startBalanceCents").asLong(),
            "start balance of page " + i);
      }
      for (JsonNode r : p.get("rows")) {
        assertEquals(
            big.get("rows").get(bigIndex).get("runningBalanceCents").asLong(),
            r.get("runningBalanceCents").asLong(),
            "running balance of row " + bigIndex);
        bigIndex++;
      }
    }
    assertTrue(isNull(pages.get(pages.size() - 1), "nextCursor"));
    for (int i = 0; i < pages.size() - 1; i++) {
      assertFalse(isNull(pages.get(i), "nextCursor"), "page " + i + " must have a next cursor");
    }
  }

  // ---- 1. ordering -----------------------------------------------------------------------------

  @Test
  void rowsComeInDateOrderThenInsertionOrderAcrossMonthAndYearEnds() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String x = txn(a, "2024-01-01", 100);
    String y = txn(a, "2023-12-31", 200);
    String z = txn(a, "2024-02-29", 300);
    String w = txn(a, "2024-01-31", 400);
    String x2 = txn(a, "2024-01-01", 500);
    String v = txn(a, "2024-02-01", 600);
    String u = txn(a, "2025-01-01", 700);
    String y2 = txn(a, "2023-12-31", 800);

    JsonNode page = get(reg(a), 200);

    assertEquals(List.of(y, y2, x, x2, w, v, z, u), uids(page));
    List<String> dates = new ArrayList<>();
    for (JsonNode r : page.get("rows")) {
      dates.add(r.get("postedOn").asText());
    }
    assertEquals(
        List.of(
            "2023-12-31",
            "2023-12-31",
            "2024-01-01",
            "2024-01-01",
            "2024-01-31",
            "2024-02-01",
            "2024-02-29",
            "2025-01-01"),
        dates);
  }

  // ---- 2. running balance ----------------------------------------------------------------------

  @Test
  void runningBalanceStartsFromTheOpeningTxnAndSkipsVoidRows() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String opening = txn(a, "2024-01-01", "opening", 100_000, 0, null, null, null);
    String plus = txn(a, "2024-01-02", 2_550);
    String minus = txn(a, "2024-01-03", -10_000);
    String zero = txn(a, "2024-01-04", 0);
    String voided = txn(a, "2024-01-05", "standard", 999_999, 1, null, null, null);
    String last = txn(a, "2024-01-06", -300);

    JsonNode page = get(reg(a), 200);

    assertEquals(a, page.get("accountUid").asText());
    assertEquals("AUD", page.get("currency").asText());
    assertEquals(0, page.get("startBalanceCents").asLong());
    assertEquals(List.of(opening, plus, minus, zero, voided, last), uids(page));
    long[] expected = {100_000, 102_550, 92_550, 92_550, 92_550, 92_250};
    for (int i = 0; i < expected.length; i++) {
      assertEquals(
          expected[i], page.get("rows").get(i).get("runningBalanceCents").asLong(), "row " + i);
    }
    JsonNode openRow = rowOf(page, opening);
    assertEquals("opening", openRow.get("kind").asText());
    assertEquals("standard", rowOf(page, plus).get("kind").asText());
    assertEquals("cleared", openRow.get("clearedState").asText());
    assertFalse(openRow.get("voided").asBoolean());
    JsonNode voidRow = rowOf(page, voided);
    assertTrue(voidRow.get("voided").asBoolean());
    assertEquals(999_999, voidRow.get("amountCents").asLong());
    assertEquals(-10_000, rowOf(page, minus).get("amountCents").asLong());
    assertEquals(0, rowOf(page, zero).get("amountCents").asLong());
    assertEquals(0, rowOf(page, zero).get("splitCount").asInt());
    assertTrue(isNull(rowOf(page, zero), "categoryUid"));
    assertEquals(0, rowOf(page, zero).get("categoryPath").size());
    assertTrue(isNull(rowOf(page, zero), "transfer"));
  }

  // ---- 3. across pages -------------------------------------------------------------------------

  @Test
  void pagingByCursorGivesTheSameRowsAndContinuousBalancesAsOnePage() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2024-01-01", "opening", 50_000, 0, null, null, null);
    txn(a, "2024-01-10", -1_250);
    txn(a, "2024-01-10", 3_000);
    txn(a, "2024-01-31", "standard", 7_777, 1, null, null, null);
    txn(a, "2024-02-01", -450);
    txn(a, "2024-02-01", 0);
    txn(a, "2024-02-29", 12_345);

    JsonNode big = get(reg(a) + "?limit=500", 200);
    assertEquals(7, big.get("rows").size());
    assertTrue(isNull(big, "nextCursor"));

    for (int limit : new int[] {1, 2, 3, 4, 7, 100}) {
      List<JsonNode> pages = pages(a, "", limit);
      assertEquals((7 + limit - 1) / limit, pages.size(), "page count for limit " + limit);
      assertPagesMatchBig(pages, big);
      assertEquals(0, pages.get(0).get("startBalanceCents").asLong());
    }
  }

  @Test
  void defaultLimitIsOneHundredRows() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    bulk(a, 1, 150, LocalDate.of(2024, 1, 1), 3, 0);

    JsonNode first = get(reg(a), 200);
    assertEquals(100, first.get("rows").size());
    assertFalse(isNull(first, "nextCursor"));

    JsonNode all = get(reg(a) + "?limit=500", 200);
    assertEquals(150, all.get("rows").size());
    assertTrue(isNull(all, "nextCursor"));
    assertEquals(uids(first), uids(all).subList(0, 100));
  }

  // ---- 4. any start date -----------------------------------------------------------------------

  @Test
  void fromDateStartsFromEverythingBeforeItAndToExcludesLaterRows() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String opening = txn(a, "2024-01-01", "opening", 10_000, 0, null, null, null);
    String jan15 = txn(a, "2024-01-15", -500);
    String feb1 = txn(a, "2024-02-01", 700);
    String feb1Void = txn(a, "2024-02-01", "standard", 5_000, 1, null, null, null);
    String mar1 = txn(a, "2024-03-01", -200);
    String mar31 = txn(a, "2024-03-31", 50);

    JsonNode fromFeb = get(reg(a) + "?from=2024-02-01", 200);
    assertEquals(9_500, fromFeb.get("startBalanceCents").asLong());
    assertEquals(List.of(feb1, feb1Void, mar1, mar31), uids(fromFeb));
    assertEquals(10_200, rowOf(fromFeb, feb1).get("runningBalanceCents").asLong());
    assertEquals(10_200, rowOf(fromFeb, feb1Void).get("runningBalanceCents").asLong());
    assertEquals(10_000, rowOf(fromFeb, mar1).get("runningBalanceCents").asLong());
    assertEquals(10_050, rowOf(fromFeb, mar31).get("runningBalanceCents").asLong());

    JsonNode toMar1 = get(reg(a) + "?to=2024-03-01", 200);
    assertEquals(0, toMar1.get("startBalanceCents").asLong());
    assertEquals(List.of(opening, jan15, feb1, feb1Void, mar1), uids(toMar1));
    assertTrue(isNull(toMar1, "nextCursor"));

    JsonNode oneDay = get(reg(a) + "?from=2024-01-15&to=2024-01-15", 200);
    assertEquals(10_000, oneDay.get("startBalanceCents").asLong());
    assertEquals(List.of(jan15), uids(oneDay));
    assertEquals(9_500, lastRunning(oneDay));

    JsonNode beforeAll = get(reg(a) + "?from=1999-01-01", 200);
    assertEquals(0, beforeAll.get("startBalanceCents").asLong());
    assertEquals(6, beforeAll.get("rows").size());

    JsonNode afterAll = get(reg(a) + "?from=2030-01-01", 200);
    assertEquals(0, afterAll.get("rows").size());
    assertEquals(10_050, afterAll.get("startBalanceCents").asLong());
    assertTrue(isNull(afterAll, "nextCursor"));
  }

  @Test
  void fromAfterToIsAnEmptyPageNotAnError() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2024-01-01", 100);
    txn(a, "2024-03-01", 200);

    JsonNode page = get(reg(a) + "?from=2024-03-01&to=2024-01-01", 200);

    assertEquals(0, page.get("rows").size());
    assertTrue(isNull(page, "nextCursor"));
  }

  @Test
  void pagingWithAFromDateStaysContinuous() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2024-01-01", "opening", 10_000, 0, null, null, null);
    txn(a, "2024-01-15", -500);
    txn(a, "2024-02-01", 700);
    txn(a, "2024-02-01", "standard", 5_000, 1, null, null, null);
    txn(a, "2024-03-01", -200);
    txn(a, "2024-03-31", 50);
    txn(a, "2024-04-30", 25);

    String q = "from=2024-01-15&to=2024-03-31";
    JsonNode big = get(reg(a) + "?limit=500&" + q, 200);
    assertEquals(5, big.get("rows").size());
    assertEquals(10_000, big.get("startBalanceCents").asLong());

    for (int limit : new int[] {1, 2, 3}) {
      List<JsonNode> pages = pages(a, q, limit);
      assertPagesMatchBig(pages, big);
      assertEquals(10_000, pages.get(0).get("startBalanceCents").asLong());
    }
    // Second page of limit 2: start is everything up to and including the cursor's row.
    List<JsonNode> two = pages(a, q, 2);
    assertEquals(10_200, two.get(1).get("startBalanceCents").asLong());
  }

  // ---- 5. exact arithmetic ---------------------------------------------------------------------

  @Test
  void amountsBeyondIntAndExactDoubleGiveExactBalances() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    long big = 9_007_199_254_740_993L; // 2^53 + 1: not exact in a double
    String r1 = txn(a, "2024-01-01", big);
    String r2 = txn(a, "2024-01-02", 1);
    String r3 = txn(a, "2024-01-03", 5_000_000_000L);
    String r4 = txn(a, "2024-01-04", -big);

    JsonNode page = get(reg(a), 200);

    assertEquals(big, rowOf(page, r1).get("runningBalanceCents").asLong());
    assertEquals(big + 1, rowOf(page, r2).get("runningBalanceCents").asLong());
    assertEquals(big + 1 + 5_000_000_000L, rowOf(page, r3).get("runningBalanceCents").asLong());
    assertEquals(1 + 5_000_000_000L, rowOf(page, r4).get("runningBalanceCents").asLong());
    assertEquals(big, rowOf(page, r1).get("amountCents").asLong());

    JsonNode later = get(reg(a) + "?from=2024-01-02", 200);
    assertEquals(big, later.get("startBalanceCents").asLong());
    assertEquals(big + 1, rowOf(later, r2).get("runningBalanceCents").asLong());

    JsonNode paged = pages(a, "", 1).get(1);
    assertEquals(big, paged.get("startBalanceCents").asLong());
  }

  // ---- 6. splits summarised --------------------------------------------------------------------

  @Test
  void singleCategorySplitGivesCategoryUidAndPathFromTopLevelDown() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String bills = category("CANARY_BILLS", null, 0);
    String power = category("CANARY_POWER", bills, 1);
    String child = txn(a, "2024-01-01", -4_000);
    split(child, 0, -4_000, power);
    String top = txn(a, "2024-01-02", -100);
    split(top, 0, -100, bills);

    JsonNode page = get(reg(a), 200);

    JsonNode c = rowOf(page, child);
    assertEquals(1, c.get("splitCount").asInt());
    assertEquals(power, c.get("categoryUid").asText());
    assertEquals(2, c.get("categoryPath").size());
    assertEquals("CANARY_BILLS", c.get("categoryPath").get(0).asText());
    assertEquals("CANARY_POWER", c.get("categoryPath").get(1).asText());
    assertTrue(isNull(c, "transfer"));

    JsonNode t = rowOf(page, top);
    assertEquals(bills, t.get("categoryUid").asText());
    assertEquals(1, t.get("categoryPath").size());
    assertEquals("CANARY_BILLS", t.get("categoryPath").get(0).asText());
  }

  @Test
  void singleUncategorisedSplitHasNoCategoryAndNoTransfer() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String t = txn(a, "2024-01-01", -1_000);
    split(t, 0, -1_000, null);

    JsonNode row = rowOf(get(reg(a), 200), t);

    assertEquals(1, row.get("splitCount").asInt());
    assertTrue(isNull(row, "categoryUid"));
    assertEquals(0, row.get("categoryPath").size());
    assertTrue(isNull(row, "transfer"));
  }

  @Test
  void multiSplitRowHasCountButNoCategoryOrTransfer() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = account("CANARY_SAVINGS", "bank");
    String bills = category("CANARY_BILLS", null, 0);
    String power = category("CANARY_POWER", bills, 1);
    String t = txn(a, "2024-01-01", -6_000);
    split(t, 0, -1_000, bills);
    split(t, 1, -2_000, power);
    String toSavings = split(t, 2, -3_000, null);
    String other = txn(s, "2024-01-01", 3_000);
    String otherSplit = split(other, 0, 3_000, null);
    link(toSavings, otherSplit);

    JsonNode row = rowOf(get(reg(a), 200), t);

    assertEquals(3, row.get("splitCount").asInt());
    assertEquals(-6_000, row.get("amountCents").asLong());
    assertTrue(isNull(row, "categoryUid"));
    assertEquals(0, row.get("categoryPath").size());
    assertTrue(isNull(row, "transfer"));
  }

  @Test
  void transferBetweenTwoAccountsShowsOnBothRegistersNamingTheOtherSide() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = account("CANARY_SAVINGS", "bank");
    String outTxn = txn(a, "2024-01-10", -2_500);
    String outSplit = split(outTxn, 0, -2_500, null);
    String inTxn = txn(s, "2024-01-11", 2_500);
    String inSplit = split(inTxn, 0, 2_500, null);
    link(outSplit, inSplit);

    JsonNode fromA = rowOf(get(reg(a), 200), outTxn);
    JsonNode fromS = rowOf(get(reg(s), 200), inTxn);

    assertEquals(1, fromA.get("splitCount").asInt());
    assertTrue(isNull(fromA, "categoryUid"));
    assertEquals(0, fromA.get("categoryPath").size());
    JsonNode ta = fromA.get("transfer");
    assertEquals(s, ta.get("accountUid").asText());
    assertEquals("CANARY_SAVINGS", ta.get("accountName").asText());
    assertEquals(inTxn, ta.get("txnUid").asText());

    assertEquals(1, fromS.get("splitCount").asInt());
    JsonNode ts = fromS.get("transfer");
    assertEquals(a, ts.get("accountUid").asText());
    assertEquals("CANARY_CHEQUE", ts.get("accountName").asText());
    assertEquals(outTxn, ts.get("txnUid").asText());
  }

  @Test
  void payeeMemoAndNumberComeBackAndAreNullWhenAbsent() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String full = txn(a, "2024-01-01", "standard", -1_999, 0, p, "CANARY_MEMO", "CANARY_NUMBER_1");
    String bare = txn(a, "2024-01-02", 5);

    JsonNode page = get(reg(a), 200);

    JsonNode f = rowOf(page, full);
    assertEquals(p, f.get("payeeUid").asText());
    assertEquals("CANARY_PAYEE", f.get("payeeName").asText());
    assertEquals("CANARY_MEMO", f.get("memo").asText());
    assertEquals("CANARY_NUMBER_1", f.get("number").asText());
    assertEquals("cleared", f.get("clearedState").asText());

    JsonNode b = rowOf(page, bare);
    assertTrue(isNull(b, "payeeUid"));
    assertTrue(isNull(b, "payeeName"));
    assertTrue(isNull(b, "memo"));
    assertTrue(isNull(b, "number"));
  }

  // ---- 7. investment cash leg ------------------------------------------------------------------

  @Test
  void investmentActivityAndItsCashLegPointAtEachOther() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String shares = account("CANARY_SHARES", "investment");
    String invTxn = txn(shares, "2024-06-30", "investment", 0, 0, null, null, null);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', 4200)",
        id("txn", invTxn));
    String cashTxn = txn(bank, "2024-06-30", 4_200);
    String cashSplit = Uid.next();
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, 0, 4200, ?)",
        cashSplit,
        id("txn", cashTxn),
        id("txn", invTxn));

    JsonNode bankPage = get(reg(bank), 200);
    JsonNode sharesPage = get(reg(shares), 200);

    JsonNode cashRow = rowOf(bankPage, cashTxn);
    assertEquals(1, cashRow.get("splitCount").asInt());
    assertTrue(isNull(cashRow, "categoryUid"));
    JsonNode t1 = cashRow.get("transfer");
    assertEquals(shares, t1.get("accountUid").asText());
    assertEquals("CANARY_SHARES", t1.get("accountName").asText());
    assertEquals(invTxn, t1.get("txnUid").asText());
    assertEquals(4_200, cashRow.get("runningBalanceCents").asLong());

    JsonNode invRow = rowOf(sharesPage, invTxn);
    assertEquals("investment", invRow.get("kind").asText());
    assertEquals(0, invRow.get("amountCents").asLong());
    assertEquals(0, invRow.get("splitCount").asInt());
    assertEquals(0, invRow.get("runningBalanceCents").asLong());
    JsonNode t2 = invRow.get("transfer");
    assertEquals(bank, t2.get("accountUid").asText());
    assertEquals("CANARY_CHEQUE", t2.get("accountName").asText());
    assertEquals(cashTxn, t2.get("txnUid").asText());
  }

  // ---- 8. errors -------------------------------------------------------------------------------

  @Test
  void unknownAccountIsNotFoundWithAnErrorCode() throws Exception {
    JsonNode e = get(reg(Uid.next()), 404);
    assertEquals("NOT_FOUND", e.get("code").asText());
    assertEquals(0, e.get("params").size());
    JsonNode bad = get(reg("not-a-uid"), 404);
    assertEquals("NOT_FOUND", bad.get("code").asText());
  }

  @Test
  void malformedQueryParametersAreBadRequestsNamingTheField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2024-01-01", 100);
    String[][] cases = {
      {"from=2024-13-01", "from"},
      {"from=2024-02-30", "from"},
      {"from=yesterday", "from"},
      {"from=%2B10000-01-01", "from"},
      {"to=-0001-01-01", "to"},
      {"to=2024-13-01", "to"},
      {"to=20240101", "to"},
      {"cursor=garbage!!", "cursor"},
      {"limit=0", "limit"},
      {"limit=501", "limit"},
      {"limit=-1", "limit"},
      {"limit=abc", "limit"}
    };
    for (String[] c : cases) {
      JsonNode e = get(reg(a) + "?" + c[0], 400);
      assertEquals("BAD_REQUEST", e.get("code").asText(), c[0]);
      assertEquals(c[1], e.get("params").get("field").asText(), c[0]);
    }
  }

  @Test
  void aBalanceBeyondALongFailsLoudlyWithoutLeakingData() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    txn(a, "2024-01-01", "standard", Long.MAX_VALUE, 0, p, "CANARY_MEMO", "CANARY_NUMBER");
    txn(a, "2024-01-02", "standard", 1, 0, p, "CANARY_MEMO", "CANARY_NUMBER");

    // The running balance overflows in Java on the page, and the start balance in SQL's sum().
    for (String query : new String[] {"", "?from=2024-01-03"}) {
      JsonNode e = get(reg(a) + query, 500);
      assertEquals("INTERNAL_ERROR", e.get("code").asText(), query);
      assertEquals(0, e.get("params").size(), query);
    }
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains(String.valueOf(Long.MAX_VALUE)), "log must not hold amounts");
  }

  @Test
  void limitsAtTheEdgesOfTheRangeAreAccepted() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2024-01-01", 100);
    txn(a, "2024-01-02", 200);

    assertEquals(1, get(reg(a) + "?limit=1", 200).get("rows").size());
    assertEquals(2, get(reg(a) + "?limit=500", 200).get("rows").size());
  }

  // ---- 9. isolation and empty accounts ---------------------------------------------------------

  @Test
  void rowsAndBalancesOfOtherAccountsNeverAppear() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String o = account("CANARY_OTHER", "bank");
    String a1 = txn(a, "2024-01-01", 100);
    txn(o, "2024-01-01", 7_000);
    String a2 = txn(a, "2024-01-03", 200);
    txn(o, "2024-01-02", 9_000);

    JsonNode page = get(reg(a), 200);

    assertEquals(List.of(a1, a2), uids(page));
    assertEquals(300, lastRunning(page));
    JsonNode later = get(reg(a) + "?from=2024-01-03", 200);
    assertEquals(100, later.get("startBalanceCents").asLong());
  }

  @Test
  void accountWithNoTransactionsGivesAnEmptyPage() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");

    JsonNode page = get(reg(a), 200);

    assertEquals(a, page.get("accountUid").asText());
    assertEquals("AUD", page.get("currency").asText());
    assertEquals(0, page.get("rows").size());
    assertEquals(0, page.get("startBalanceCents").asLong());
    assertTrue(isNull(page, "nextCursor"));
  }

  // ---- 10. performance -------------------------------------------------------------------------

  @Test
  void pagesOfALargeRegisterAnswerQuicklyAndTheBalanceIsExact() throws Exception {
    String big = account("CANARY_CHEQUE", "bank");
    String small = account("CANARY_OTHER", "bank");
    LocalDate first = LocalDate.of(2000, 1, 1);
    int count = 50_000;
    int perDay = 5;
    long[] eff = bulk(big, 1, count, first, perDay, 97);
    bulk(small, count + 1, 1_000, first, perDay, 0);

    long total = 0;
    for (long v : eff) {
      total = Math.addExact(total, v);
    }
    String lastDate = first.plusDays((count - 1) / perDay).toString();
    int midDays = 5_000;
    String midDate = first.plusDays(midDays).toString();
    long beforeMid = 0;
    for (int i = 0; i < midDays * perDay; i++) {
      beforeMid = Math.addExact(beforeMid, eff[i]);
    }

    // Warm-up.
    get(reg(big), 200);

    long firstMs = bestMillis(reg(big));
    assertTrue(firstMs < 200, "first page took " + firstMs + " ms");

    String midPath = reg(big) + "?from=" + midDate;
    long fromMs = bestMillis(midPath);
    assertTrue(fromMs < 200, "page at a from date took " + fromMs + " ms");
    JsonNode midPage = get(midPath, 200);
    assertEquals(beforeMid, midPage.get("startBalanceCents").asLong());
    assertEquals(midDate, midPage.get("rows").get(0).get("postedOn").asText());
    assertEquals(100, midPage.get("rows").size());
    assertFalse(isNull(midPage, "nextCursor"));

    String cursorPath = midPath + "&cursor=" + enc(midPage.get("nextCursor").asText());
    long cursorMs = bestMillis(cursorPath);
    assertTrue(cursorMs < 200, "page at a cursor took " + cursorMs + " ms");
    JsonNode cursorPage = get(cursorPath, 200);
    long upToCursor = beforeMid;
    for (int i = 0; i < 100; i++) {
      upToCursor = Math.addExact(upToCursor, eff[midDays * perDay + i]);
    }
    assertEquals(upToCursor, cursorPage.get("startBalanceCents").asLong());
    assertEquals(upToCursor, lastRunning(midPage));

    String lastPath = reg(big) + "?from=" + lastDate + "&limit=500";
    long lastMs = bestMillis(lastPath);
    assertTrue(lastMs < 200, "last page took " + lastMs + " ms");
    JsonNode lastPage = get(lastPath, 200);
    assertTrue(isNull(lastPage, "nextCursor"));
    assertEquals(perDay, lastPage.get("rows").size());
    assertEquals(total, lastRunning(lastPage));
  }

  // ---- 11. OpenAPI -----------------------------------------------------------------------------

  @Test
  void theOpenApiDescriptionListsTheRegisterRoute() throws Exception {
    JsonNode spec = get("/api/openapi.json", 200);
    assertNotNull(spec.get("paths"));
    assertTrue(spec.get("paths").has("/api/accounts/{uid}/register"));
  }
}
