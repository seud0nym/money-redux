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
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The text filter of the account register ({@code GET /api/accounts/{uid}/register?q=...}): what
 * matches, running balances over the full register, counts, paging, exact arithmetic and speed.
 * Synthetic data, canary strings.
 */
class RegisterFilterTest {

  /**
   * Every searched or stored string holds one of these (lower case), so none may be in the log. The
   * data directory's name, "canary-data-dir", holds none of them.
   */
  private static final String[] CANARIES = {"canary_", "canary ", "café", "éclair"};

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

  private String memoTxn(String accountUid, String date, long cents, String memo)
      throws SQLException {
    return txn(accountUid, date, "standard", cents, 0, null, memo, null);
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

  /**
   * Makes line {@code lineNo} of the transaction a transfer of {@code cents} to the other account,
   * adding the other side there. Returns the other side's transaction.
   */
  private String transfer(String txnUid, int lineNo, long cents, String otherUid, String date)
      throws SQLException {
    String here = split(txnUid, lineNo, cents, null);
    String otherTxn = txn(otherUid, date, -cents);
    String there = split(otherTxn, 0, -cents, null);
    long a = id("txn_split", here);
    long b = id("txn_split", there);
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
    return otherTxn;
  }

  private String investment(String accountUid, String date, long totalCents) throws SQLException {
    String uid = txn(accountUid, date, "investment", 0, 0, null, null, null);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', ?)",
        id("txn", uid),
        totalCents);
    return uid;
  }

  private void cashLeg(String cashTxnUid, int lineNo, long cents, String investmentTxnUid)
      throws SQLException {
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, ?, ?, ?)",
        Uid.next(),
        id("txn", cashTxnUid),
        lineNo,
        cents,
        id("txn", investmentTxnUid));
  }

  // ---- HTTP helpers ----------------------------------------------------------------------------

  private void assertLogHasNoCanary() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
  }

  private HttpResponse<String> send(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode get(String path, int expectedStatus) throws Exception {
    HttpResponse<String> r = send(path);
    assertEquals(expectedStatus, r.statusCode(), "status of " + path);
    assertLogHasNoCanary();
    return json.readTree(r.body());
  }

  /** Wall time in milliseconds of the best of three GETs, each of which must answer 200. */
  private long bestMillis(String path) throws Exception {
    long best = Long.MAX_VALUE;
    for (int i = 0; i < 3; i++) {
      long t0 = System.nanoTime();
      HttpResponse<String> r = send(path);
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

  private String filtered(String accountUid, String q) {
    return reg(accountUid) + "?limit=500&q=" + enc(q);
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

  /** The full register's rows with these uids, in register order. */
  private static List<JsonNode> pick(JsonNode full, List<String> wanted) {
    List<JsonNode> out = new ArrayList<>();
    for (JsonNode r : full.get("rows")) {
      if (wanted.contains(r.get("uid").asText())) {
        out.add(r);
      }
    }
    assertEquals(wanted.size(), out.size(), "rows of the full register");
    return out;
  }

  /** The account's balance before the row, from the row as the full register gives it. */
  private static long before(JsonNode row) {
    long running = row.get("runningBalanceCents").asLong();
    return row.get("voided").asBoolean() ? running : running - row.get("amountCents").asLong();
  }

  /**
   * A filtered page holds the matches {@code [first, end)}, each row exactly as the full register
   * gives it, with the balance, counts and cursors that go with them. {@code first == end} is an
   * empty page: its balance is {@code emptyStart} and {@code first} its index.
   */
  private static void assertPage(
      JsonNode page, List<JsonNode> matches, int first, int end, long emptyStart, String what) {
    List<JsonNode> rows = new ArrayList<>();
    page.get("rows").forEach(rows::add);
    assertEquals(matches.subList(first, end), rows, what + ": rows");
    boolean empty = first == end;
    assertEquals(
        empty ? emptyStart : before(matches.get(first)),
        page.get("startBalanceCents").asLong(),
        what + ": startBalanceCents");
    assertEquals(matches.size(), page.get("totalRows").asLong(), what + ": totalRows");
    assertEquals(first, page.get("firstIndex").asLong(), what + ": firstIndex");
    assertEquals(empty || first == 0, isNull(page, "prevCursor"), what + ": prevCursor");
    assertEquals(empty || end == matches.size(), isNull(page, "nextCursor"), what + ": nextCursor");
  }

  /** One big filtered page holds exactly the expected rows. {@code expected} is in any order. */
  private void assertFinds(String accountUid, String q, String... expected) throws Exception {
    JsonNode full = get(reg(accountUid) + "?limit=500", 200);
    List<JsonNode> matches = pick(full, List.of(expected));
    JsonNode page = get(filtered(accountUid, q), 200);
    assertPage(page, matches, 0, matches.size(), 0, "q=" + q);
  }

  /** Pages through the filtered rows both ways with several limits. */
  private void assertPagesBothWays(String accountUid, String query, List<JsonNode> matches, long at)
      throws Exception {
    int total = matches.size();
    for (int limit : new int[] {1, 2, 3, 100}) {
      String cursor = null;
      int first = 0;
      do {
        String what = "forward " + query + " limit " + limit + " from index " + first;
        JsonNode page =
            get(
                reg(accountUid)
                    + "?"
                    + query
                    + "&limit="
                    + limit
                    + (cursor == null ? "" : "&cursor=" + enc(cursor)),
                200);
        int end = Math.min(total, first + limit);
        assertPage(page, matches, first, end, at, what);
        cursor = isNull(page, "nextCursor") ? null : page.get("nextCursor").asText();
        first = end;
      } while (cursor != null);
      assertEquals(total, first, "forward paging reached the end, limit " + limit);

      int end = total;
      do {
        String what = "backward " + query + " limit " + limit + " up to index " + end;
        JsonNode page =
            get(
                reg(accountUid)
                    + "?direction=backward&"
                    + query
                    + "&limit="
                    + limit
                    + (cursor == null ? "" : "&cursor=" + enc(cursor)),
                200);
        int start = Math.max(0, end - limit);
        assertPage(page, matches, start, end, at, what);
        cursor = isNull(page, "prevCursor") ? null : page.get("prevCursor").asText();
        end = start;
      } while (cursor != null);
      assertEquals(0, end, "backward paging reached the start, limit " + limit);
    }
  }

  /** The cursor naming row {@code i} of an unfiltered register of {@code n} rows. */
  private String cursorOfRow(String accountUid, int i, int n) throws Exception {
    if (i < n - 1) {
      return get(reg(accountUid) + "?limit=" + (i + 1), 200).get("nextCursor").asText();
    }
    return get(reg(accountUid) + "?direction=backward&limit=1", 200).get("prevCursor").asText();
  }

  // ---- 1. the q parameter ----------------------------------------------------------------------

  @Test
  void absentOrBlankQMeansNoFilter() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    txn(a, "2024-01-01", 100);
    memoTxn(a, "2024-01-02", 200, "canary memo");
    txn(a, "2024-01-03", -50);

    for (String direction : new String[] {"forward", "backward"}) {
      String base = reg(a) + "?limit=2&direction=" + direction;
      JsonNode plain = get(base, 200);
      for (String blank : new String[] {"", " ", "   ", "\t \n"}) {
        assertEquals(plain, get(base + "&q=" + enc(blank), 200), "blank q, " + direction);
      }
    }
  }

  @Test
  void qIsStrippedOfSurroundingWhitespace() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String hit = memoTxn(a, "2024-01-01", 100, "canary_hit");
    memoTxn(a, "2024-01-02", 200, "canary_other");

    assertFinds(a, "  canary_hit \t", hit);
    assertFinds(a, "\ncanary_hit\n", hit);
  }

  // ---- 2. what matches -------------------------------------------------------------------------

  @Test
  void payeeMemoAndNumberMatchAsCaseInsensitiveSubstrings() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE Grocer");
    String byPayee = txn(a, "2024-01-01", "standard", -100, 0, p, null, null);
    String byMemo = memoTxn(a, "2024-01-02", -200, "weekly CANARY_MEMO shop");
    String byNumber = txn(a, "2024-01-03", "standard", -300, 0, null, null, "CANARY_NUM-0042");
    txn(a, "2024-01-04", -400);

    assertFinds(a, "canary_payee gro", byPayee);
    assertFinds(a, "ARY_PAYEE", byPayee);
    assertFinds(a, "Canary_Memo", byMemo);
    assertFinds(a, "num-0042", byNumber);
    assertFinds(a, "0042", byNumber);
    assertFinds(a, "canary_", byPayee, byMemo, byNumber);
    assertFinds(a, "canary_absent");
  }

  @Test
  void matchingIgnoresTheCaseOfNonAsciiLettersInEveryField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String eclairAccount = account("canary éclair savings", "bank");
    String p = payee("CANARY ÉCLAIR");
    String byPayee = txn(a, "2024-01-01", "standard", -100, 0, p, null, null);
    String byMemo = memoTxn(a, "2024-01-02", -200, "canary café");
    String byNumber = txn(a, "2024-01-03", "standard", -300, 0, null, null, "canary ñ-7");
    String byCategory = txn(a, "2024-01-04", -400);
    split(byCategory, 0, -400, category("canary Über", null, 0));
    String byAccount = txn(a, "2024-01-05", -500);
    transfer(byAccount, 0, -500, eclairAccount, "2024-01-05");

    assertFinds(a, "éclair", byPayee, byAccount);
    assertFinds(a, "ÉCLAIR", byPayee, byAccount);
    assertFinds(a, "canary éclair sav", byAccount);
    assertFinds(a, "CAFÉ", byMemo);
    assertFinds(a, "café", byMemo);
    assertFinds(a, "CANARY Ñ-7", byNumber);
    assertFinds(a, "canary üBER", byCategory);
  }

  @Test
  void likeWildcardAndEscapeCharactersInQAreLiteral() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String percent = memoTxn(a, "2024-01-01", 1, "canary 100% sure");
    memoTxn(a, "2024-01-02", 2, "canary 100X sure");
    String underscore = memoTxn(a, "2024-01-03", 3, "canary a_b");
    memoTxn(a, "2024-01-04", 4, "canary aXb");
    String bang = memoTxn(a, "2024-01-05", 5, "canary hey!% there");
    String backslash = memoTxn(a, "2024-01-06", 6, "canary c\\d");
    memoTxn(a, "2024-01-07", 7, "canary cd");
    String p = payee("canary 5%_off");
    String payeeRow = txn(a, "2024-01-08", "standard", 8, 0, p, null, null);

    assertFinds(a, "%", percent, bang, payeeRow);
    assertFinds(a, "canary 100%", percent);
    assertFinds(a, "canary%sure");
    assertFinds(a, "_", underscore, payeeRow);
    assertFinds(a, "canary a_b", underscore);
    assertFinds(a, "!", bang);
    assertFinds(a, "!%", bang);
    assertFinds(a, "!_");
    assertFinds(a, "\\", backslash);
    assertFinds(a, "canary c\\d", backslash);
    assertFinds(a, "\\%");
    assertFinds(a, "%_", payeeRow);
  }

  @Test
  void categoryNamesOfTheWholePathMatchOnAnySplitLine() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String top = category("canary household", null, 0);
    String mid = category("canary utilities", top, 1);
    String leaf = category("canary power", mid, 2);
    String other = category("canary leisure", null, 0);

    String topRow = txn(a, "2024-01-01", -100);
    split(topRow, 0, -100, top);
    String midRow = txn(a, "2024-01-02", -200);
    split(midRow, 0, -200, mid);
    String leafRow = txn(a, "2024-01-03", -300);
    split(leafRow, 0, -300, leaf);
    String several = txn(a, "2024-01-04", -600);
    split(several, 0, -100, other);
    split(several, 1, -200, null);
    split(several, 2, -300, leaf);
    String unmatched = txn(a, "2024-01-05", -50);
    split(unmatched, 0, -50, null);

    assertFinds(a, "HOUSEHOLD", topRow, midRow, leafRow, several);
    assertFinds(a, "utilities", midRow, leafRow, several);
    assertFinds(a, "power", leafRow, several);
    assertFinds(a, "leisure", several);
  }

  @Test
  void eachNameIsMatchedOnItsOwnNotJoinedToAnother() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String top = category("canary upper", null, 0);
    String leaf = category("lower canary", top, 1);
    String p = payee("canary alpha");
    String row = txn(a, "2024-01-01", "standard", -100, 0, p, "omega canary", "canary 9");
    split(row, 0, -100, leaf);

    assertFinds(a, "canary upper", row);
    assertFinds(a, "lower canary", row);
    for (String joined :
        new String[] {
          "upperlower",
          "upper lower",
          "upper:lower",
          "upper : lower",
          "alphaomega",
          "alpha omega",
          "canary 9canary"
        }) {
      assertFinds(a, joined);
    }
  }

  @Test
  void memosOfSplitLinesAreNotSearched() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String one = txn(a, "2024-01-01", -100);
    split(one, 0, -100, null);
    String two = txn(a, "2024-01-02", -300);
    split(two, 0, -100, null);
    split(two, 1, -200, null);
    exec("update txn_split set memo = 'canary_linememo'");

    assertFinds(a, "canary_linememo");
  }

  @Test
  void transferAccountNameMatchesOnBothSidesAndOnAnyLine() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = account("CANARY_SAVINGS", "bank");
    String o = account("CANARY_HOLIDAY", "bank");
    String bills = category("canary bills", null, 0);
    String single = txn(a, "2024-01-01", -100);
    String singleOther = transfer(single, 0, -100, s, "2024-01-01");
    String several = txn(a, "2024-01-02", -600);
    split(several, 0, -100, bills);
    String severalSavings = transfer(several, 1, -200, s, "2024-01-02");
    String severalHoliday = transfer(several, 2, -300, o, "2024-01-02");
    txn(a, "2024-01-03", -1);

    assertFinds(a, "canary_savings", single, several);
    assertFinds(a, "canary_holiday", several);
    assertFinds(s, "canary_cheque", singleOther, severalSavings);
    assertFinds(o, "canary_cheque", severalHoliday);
    // Only the other account is named: not what the other side's row holds.
    assertFinds(s, "canary bills");
  }

  @Test
  void theOtherSidesPayeeMemoAndNumberDoNotMatch() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = account("CANARY_SAVINGS", "bank");
    String here = txn(a, "2024-01-01", -100);
    String there = transfer(here, 0, -100, s, "2024-01-01");
    String p = payee("canary_theirpayee");
    exec(
        "update txn set memo = 'canary_theirmemo', number = 'canary_theirnumber', payee_id = ?"
            + " where uid = ?",
        id("payee", p),
        there);

    assertFinds(a, "canary_their");
    assertFinds(s, "canary_their", there);
  }

  @Test
  void theAccountsOwnNameDoesNotMatchItsRows() throws Exception {
    String a = account("CANARY_OWNNAME", "bank");
    String s = account("CANARY_SAVINGS", "bank");
    txn(a, "2024-01-01", 100);
    String out = txn(a, "2024-01-02", -100);
    transfer(out, 0, -100, s, "2024-01-02");

    assertFinds(a, "canary_ownname");
  }

  @Test
  void investmentCashLegsNameTheAccountOnTheOtherSideBothWays() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String shares = account("CANARY_SHARES", "investment");
    // The cash is in the bank account.
    String noSplits = investment(shares, "2024-06-30", 4_200);
    String cash = txn(bank, "2024-06-30", 4_200);
    cashLeg(cash, 0, 4_200, noSplits);
    // A cash row with several lines, one of them a cash leg.
    String second = investment(shares, "2024-07-31", 500);
    String severalLines = txn(bank, "2024-07-31", 600);
    split(severalLines, 0, 100, null);
    cashLeg(severalLines, 1, 500, second);
    // The investment row holds its own cash: there is no other side.
    String own = investment(shares, "2024-08-31", 0);
    cashLeg(own, 0, 0, own);

    assertFinds(bank, "canary_shares", cash, severalLines);
    assertFinds(shares, "canary_cheque", noSplits, second);
    assertFinds(shares, "canary_shares");
    assertFinds(bank, "canary_cheque");
  }

  @Test
  void aRowMatchingInSeveralWaysOrLinesAppearsOnce() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = account("canary_many savings", "bank");
    String top = category("canary_many top", null, 0);
    String leaf = category("canary_many leaf", top, 1);
    String p = payee("canary_many payee");
    String row =
        txn(a, "2024-01-01", "standard", -900, 0, p, "canary_many memo", "canary_many number");
    split(row, 0, -100, leaf);
    split(row, 1, -100, leaf);
    split(row, 2, -100, top);
    transfer(row, 3, -300, s, "2024-01-01");
    transfer(row, 4, -300, s, "2024-01-01");
    txn(a, "2024-01-02", 1);

    assertFinds(a, "canary_many", row);
  }

  @Test
  void rowsOfOtherAccountsNeverAppear() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String o = account("CANARY_OTHER", "bank");
    String cat = category("canary_hit category", null, 0);
    String p = payee("canary_hit payee");
    String mine = memoTxn(a, "2024-01-02", 100, "canary_hit");
    memoTxn(o, "2024-01-01", 7_000, "canary_hit");
    String theirs = txn(o, "2024-01-03", "standard", 9_000, 0, p, null, null);
    split(theirs, 0, 9_000, cat);

    assertFinds(a, "canary_hit", mine);
  }

  // ---- 3. balances, ranges and paging ----------------------------------------------------------

  /**
   * A register with matches ("canary_hit", by every kind of field) among hidden rows, void rows of
   * both sorts, month and year ends and several rows to a date. Returns the matching uids.
   */
  private List<String> seedMixed(String a) throws SQLException {
    String s = account("canary_hit savings", "bank");
    String cat = category("canary_hit category", null, 0);
    String p = payee("canary_hit payee");
    List<String> hits = new ArrayList<>();
    hits.add(txn(a, "2023-12-30", "opening", 100_000, 0, null, "canary_hit opening", null));
    txn(a, "2023-12-31", -1_001);
    hits.add(txn(a, "2023-12-31", "standard", -250, 0, p, null, null));
    txn(a, "2024-01-01", "standard", 999_999, 1, null, "canary_hidden void", null);
    txn(a, "2024-01-01", 33);
    hits.add(txn(a, "2024-01-31", "standard", 777_777, 1, null, "canary_hit void", null));
    txn(a, "2024-01-31", -5);
    hits.add(txn(a, "2024-02-01", "standard", -19, 0, null, null, "canary_hit 7"));
    String byCategory = txn(a, "2024-02-29", -4_001);
    split(byCategory, 0, -4_001, cat);
    hits.add(byCategory);
    txn(a, "2024-02-29", 0);
    String byTransfer = txn(a, "2024-03-01", -88);
    transfer(byTransfer, 0, -88, s, "2024-03-01");
    hits.add(byTransfer);
    txn(a, "2024-03-31", 12_345);
    hits.add(memoTxn(a, "2024-03-31", 0, "canary_hit zero"));
    txn(a, "2024-12-31", -1);
    txn(a, "2025-01-01", 2);
    return hits;
  }

  @Test
  void runningBalancesAreThoseOfTheFullRegisterNotOfTheMatches() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    List<String> hits = seedMixed(a);

    JsonNode page = get(filtered(a, "canary_hit"), 200);

    assertEquals(hits, uids(page));
    long[] running = {100_000, 98_749, 98_782, 98_758, 94_757, 94_669, 107_014};
    for (int i = 0; i < running.length; i++) {
      assertEquals(
          running[i], page.get("rows").get(i).get("runningBalanceCents").asLong(), "row " + i);
    }
    assertEquals(0, page.get("startBalanceCents").asLong());
    assertFinds(a, "canary_hit", hits.toArray(String[]::new));
  }

  @Test
  void filteredPagesJoinToOneBigPageForwardAndBackward() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    List<String> hits = seedMixed(a);
    List<JsonNode> matches = pick(get(reg(a) + "?limit=500", 200), hits);

    assertPagesBothWays(a, "q=canary_hit", matches, 0);
  }

  @Test
  void filterCombinesWithFromAndToInBothDirections() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    List<String> hits = seedMixed(a);
    String range = "from=2024-01-01&to=2024-03-01";
    JsonNode full = get(reg(a) + "?limit=500&" + range, 200);
    List<String> inRange = new ArrayList<>(uids(full));
    inRange.retainAll(hits);
    assertEquals(hits.subList(2, 6), inRange);

    assertPagesBothWays(
        a, range + "&q=canary_hit", pick(full, inRange), full.get("startBalanceCents").asLong());
  }

  @Test
  void emptyPagesKeepTheBalanceOfTheirPlaceInTheRegister() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    seedMixed(a);
    JsonNode full = get(reg(a) + "?limit=500", 200);
    long everything =
        full.get("rows").get(full.get("rows").size() - 1).get("runningBalanceCents").asLong();

    for (String direction : new String[] {"forward", "backward"}) {
      String base = reg(a) + "?direction=" + direction + "&q=";
      assertPage(get(base + "canary_absent", 200), List.of(), 0, 0, 0, direction);
      assertPage(
          get(base + "canary_absent&from=2024-02-01", 200),
          List.of(),
          0,
          0,
          get(reg(a) + "?from=2024-02-01", 200).get("startBalanceCents").asLong(),
          direction + " from");
      assertPage(
          get(base + "canary_hit&from=2030-01-01", 200),
          List.of(),
          0,
          0,
          everything,
          direction + " from after every row");
      assertPage(
          get(base + "canary_hit&from=2024-03-01&to=2024-01-01", 200),
          List.of(),
          0,
          0,
          get(reg(a) + "?from=2024-03-01", 200).get("startBalanceCents").asLong(),
          direction + " inverted range");
    }
  }

  @Test
  void cursorsFromAnUnfilteredPageWorkInBothDirections() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    List<String> hits = seedMixed(a);
    JsonNode full = get(reg(a) + "?limit=500", 200);
    List<JsonNode> matches = pick(full, hits);
    int n = full.get("rows").size();

    for (int i = 0; i < n; i++) {
      String cursor = enc(cursorOfRow(a, i, n));
      JsonNode row = full.get("rows").get(i);
      List<String> upTo = uids(full).subList(0, i + 1);
      int throughRow = (int) hits.stream().filter(upTo::contains).count();
      int beforeRow = throughRow - (hits.contains(row.get("uid").asText()) ? 1 : 0);

      JsonNode forward = get(reg(a) + "?limit=2&q=canary_hit&cursor=" + cursor, 200);
      assertPage(
          forward,
          matches,
          throughRow,
          Math.min(matches.size(), throughRow + 2),
          row.get("runningBalanceCents").asLong(),
          "forward from row " + i);

      JsonNode backward =
          get(reg(a) + "?direction=backward&limit=2&q=canary_hit&cursor=" + cursor, 200);
      assertPage(
          backward, matches, Math.max(0, beforeRow - 2), beforeRow, 0, "backward from row " + i);
    }
  }

  @Test
  void aCursorDatedBeforeFromIsIgnoredForwardAndGivesAnEmptyPageBackward() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    seedMixed(a);
    String query = "?limit=500&q=canary_hit&from=2024-02-01";
    String cursor = "&cursor=" + enc(cursorOfRow(a, 0, 15));

    assertEquals(get(reg(a) + query, 200), get(reg(a) + query + cursor, 200));

    JsonNode backward = get(reg(a) + query + cursor + "&direction=backward", 200);
    assertEquals(0, backward.get("rows").size());
    assertEquals(
        get(reg(a) + "?from=2024-02-01", 200).get("startBalanceCents").asLong(),
        backward.get("startBalanceCents").asLong());
    assertEquals(0, backward.get("firstIndex").asLong());
    assertTrue(isNull(backward, "prevCursor"));
    assertTrue(isNull(backward, "nextCursor"));
  }

  // ---- 4. exact arithmetic ---------------------------------------------------------------------

  @Test
  void hiddenAmountsBeyondExactDoubleGiveExactBalances() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    long big = 9_007_199_254_740_993L; // 2^53 + 1: not exact in a double
    txn(a, "2024-01-01", big);
    String first = memoTxn(a, "2024-01-02", 1, "canary_hit");
    txn(a, "2024-01-03", big);
    txn(a, "2024-01-04", 3);
    String second = memoTxn(a, "2024-01-05", -2, "canary_hit");

    JsonNode page = get(filtered(a, "canary_hit"), 200);

    assertEquals(List.of(first, second), uids(page));
    assertEquals(big, page.get("startBalanceCents").asLong());
    assertEquals(big + 1, page.get("rows").get(0).get("runningBalanceCents").asLong());
    assertEquals(2 * big + 2, page.get("rows").get(1).get("runningBalanceCents").asLong());
    assertFinds(a, "canary_hit", first, second);
  }

  @Test
  void aFilteredBalanceBeyondALongFailsLoudlyWithoutLeakingData() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    memoTxn(a, "2024-01-01", Long.MAX_VALUE, "canary_first");
    memoTxn(a, "2024-01-02", 1, "canary_second");

    for (String q : new String[] {"canary_", "canary_second"}) {
      JsonNode e = get(filtered(a, q), 500);
      assertEquals("INTERNAL_ERROR", e.get("code").asText(), q);
      assertEquals(0, e.get("params").size(), q);
    }
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains(String.valueOf(Long.MAX_VALUE)), "log must not hold amounts");
  }

  // ---- 5. speed --------------------------------------------------------------------------------

  private static final int LARGE = 50_000;
  private static final int[] RARE_CATEGORY_ROWS = {10, 25_000, 49_990};

  /**
   * 50,000 rows with payees, memos on most, one category line each and every 97th void. The first
   * and last have the memo "canary_needle"; {@link #RARE_CATEGORY_ROWS} are in the category
   * "canary_rarecat". Returns each row's effective amount (void rows: 0).
   */
  private long[] seedLarge(String accountUid) throws SQLException {
    long accountId = id("account", accountUid);
    long[] payees = new long[200];
    for (int i = 0; i < payees.length; i++) {
      payees[i] = id("payee", payee("canary_payee " + i));
    }
    long[] categories = new long[20];
    for (int i = 0; i < categories.length; i++) {
      categories[i] = id("category", category("canary_category " + i, null, 0));
    }
    long rare = id("category", category("canary_rarecat", null, 0));
    long[] effective = new long[LARGE];
    LocalDate firstDate = LocalDate.of(2000, 1, 1);
    conn.setAutoCommit(false);
    try {
      try (PreparedStatement t =
              conn.prepareStatement(
                  "insert into txn(id, uid, account_id, posted_on, kind, payee_id, memo,"
                      + " amount_cents, cleared_state, is_void)"
                      + " values (?, ?, ?, ?, 'standard', ?, ?, ?, 'cleared', ?)");
          PreparedStatement s =
              conn.prepareStatement(
                  "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
                      + " values (?, ?, 0, ?, ?)")) {
        for (int i = 0; i < LARGE; i++) {
          long cents = ((i * 37L) % 2001) - 1000;
          boolean isVoid = (i + 1) % 97 == 0;
          effective[i] = isVoid ? 0 : cents;
          String memo = i % 5 == 1 ? null : "canary_memo " + (i % 50);
          if (i == 0 || i == LARGE - 1) {
            memo = "canary_needle";
          }
          t.setLong(1, i + 1);
          t.setString(2, Uid.next());
          t.setLong(3, accountId);
          t.setString(4, firstDate.plusDays(i / 5).toString());
          t.setLong(5, payees[i % payees.length]);
          t.setString(6, memo);
          t.setLong(7, cents);
          t.setInt(8, isVoid ? 1 : 0);
          t.addBatch();
          long categoryId = categories[i % categories.length];
          for (int rareRow : RARE_CATEGORY_ROWS) {
            if (i == rareRow) {
              categoryId = rare;
            }
          }
          s.setString(1, Uid.next());
          s.setLong(2, i + 1);
          s.setLong(3, cents);
          s.setLong(4, categoryId);
          s.addBatch();
          if ((i + 1) % 5_000 == 0) {
            t.executeBatch();
            s.executeBatch();
          }
        }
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

  private static long sumThrough(long[] v, int lastInclusive) {
    long t = 0;
    for (int i = 0; i <= lastInclusive; i++) {
      t = Math.addExact(t, v[i]);
    }
    return t;
  }

  private JsonNode timed(String path) throws Exception {
    long ms = bestMillis(path);
    assertTrue(ms < 200, path.substring(path.indexOf('?')) + " took " + ms + " ms");
    return get(path, 200);
  }

  /** The page's rows are those of the seeded indexes, with their exact balances. */
  private static void assertLargeRows(JsonNode page, long[] eff, int... indexes) {
    assertEquals(indexes.length, page.get("rows").size());
    for (int k = 0; k < indexes.length; k++) {
      JsonNode r = page.get("rows").get(k);
      assertEquals(
          LocalDate.of(2000, 1, 1).plusDays(indexes[k] / 5).toString(), r.get("postedOn").asText());
      assertEquals(sumThrough(eff, indexes[k]), r.get("runningBalanceCents").asLong());
    }
    assertEquals(sumThrough(eff, indexes[0] - 1), page.get("startBalanceCents").asLong());
  }

  @Test
  void rareAndAbsentTermsAnswerQuicklyOnALargeRegisterWithExactBalances() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    long[] eff = seedLarge(a);
    get(reg(a), 200); // warm-up
    get(filtered(a, "canary_absent"), 200);

    String rare = reg(a) + "?q=canary_needle";
    JsonNode both = timed(rare);
    assertLargeRows(both, eff, 0, LARGE - 1);
    assertEquals(2, both.get("totalRows").asLong());
    assertEquals(0, both.get("firstIndex").asLong());
    assertTrue(isNull(both, "prevCursor"));
    assertTrue(isNull(both, "nextCursor"));

    JsonNode oldest = timed(rare + "&limit=1");
    assertLargeRows(oldest, eff, 0);
    assertEquals(2, oldest.get("totalRows").asLong());
    JsonNode next = timed(rare + "&limit=1&cursor=" + enc(oldest.get("nextCursor").asText()));
    assertLargeRows(next, eff, LARGE - 1);
    assertEquals(1, next.get("firstIndex").asLong());
    assertTrue(isNull(next, "nextCursor"));

    String back = rare + "&direction=backward";
    assertLargeRows(timed(back), eff, 0, LARGE - 1);
    JsonNode newest = timed(back + "&limit=1");
    assertLargeRows(newest, eff, LARGE - 1);
    assertEquals(1, newest.get("firstIndex").asLong());
    assertEquals(2, newest.get("totalRows").asLong());
    JsonNode prev = timed(back + "&limit=1&cursor=" + enc(newest.get("prevCursor").asText()));
    assertLargeRows(prev, eff, 0);
    assertEquals(0, prev.get("firstIndex").asLong());
    assertTrue(isNull(prev, "prevCursor"));

    for (String direction : new String[] {"forward", "backward"}) {
      JsonNode none = timed(reg(a) + "?q=canary_absent&direction=" + direction);
      assertPage(none, List.of(), 0, 0, 0, "absent term, " + direction);
    }

    JsonNode byCategory = timed(reg(a) + "?q=canary_rarecat");
    assertLargeRows(byCategory, eff, RARE_CATEGORY_ROWS);
    assertEquals(RARE_CATEGORY_ROWS.length, byCategory.get("totalRows").asLong());
    assertTrue(isNull(byCategory, "nextCursor"));
  }

  // ---- 6. OpenAPI ------------------------------------------------------------------------------

  @Test
  void theOpenApiDescriptionListsTheQQueryParameter() throws Exception {
    JsonNode spec = get("/api/openapi.json", 200);

    JsonNode params =
        spec.get("paths").get("/api/accounts/{uid}/register").get("get").get("parameters");
    List<String> query = new ArrayList<>();
    for (JsonNode p : params) {
      if ("query".equals(p.get("in").asText())) {
        query.add(p.get("name").asText());
      }
    }
    assertTrue(query.contains("q"), "query parameters: " + query);
  }
}
