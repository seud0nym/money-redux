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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * GET /api/payees/{uid}/last?account=: what to pre-fill a new entry with. The payee's most recent
 * standard, non-void transaction in the account; failing that, its latest usable one in another
 * account (whole in the same currency, only the category otherwise); failing that, the payee's
 * default category. Synthetic data, canary strings.
 */
class PayeeLastApiTest {

  private static final String[] CANARIES = {
    "CANARY_PAYEE",
    "CANARY_MEMO",
    "CANARY_NUMBER",
    "CANARY_CHEQUE",
    "CANARY_SAVINGS",
    "CANARY_SHARES",
    "CANARY_BILLS",
    "CANARY_EUROS",
    "CANARY_TOP",
    "CANARY_MIDDLE",
    "CANARY_LEAF"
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
    return account(name, kind, "AUD");
  }

  private String account(String name, String kind, String currency) throws SQLException {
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

  private String subcategory(String name, String parentUid) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into category(uid, parent_id, depth, kind, name)"
            + " select ?, id, depth + 1, 'expense', ? from category where uid = ?",
        uid,
        name,
        parentUid);
    return uid;
  }

  private void defaultCategory(String payeeUid, String categoryUid) throws SQLException {
    exec(
        "update payee set default_category_id = ? where uid = ?",
        id("category", categoryUid),
        payeeUid);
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
    return split(txnUid, 0, cents, categoryUid);
  }

  private String split(String txnUid, int lineNo, long cents, String categoryUid)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        uid,
        id("txn", txnUid),
        lineNo,
        cents,
        categoryUid == null ? null : id("category", categoryUid));
    return uid;
  }

  /** One standard transaction with a single split in a category. */
  private String categorised(
      String accountUid, String payeeUid, String date, long cents, String categoryUid)
      throws SQLException {
    String uid = txn(accountUid, payeeUid, date, "standard", cents, false);
    split(uid, cents, categoryUid);
    return uid;
  }

  /** Pairs two splits as the two sides of a transfer. */
  private void pair(String fromSplit, String toSplit) throws SQLException {
    String link = "update txn_split set transfer_split_id = ? where uid = ?";
    exec(link, id("txn_split", toSplit), fromSplit);
    exec(link, id("txn_split", fromSplit), toSplit);
  }

  /** A one-line transfer with the payee on the from side; returns that side's txn uid. */
  private String transfer(
      String fromAccount, String toAccount, String payeeUid, String date, long cents)
      throws SQLException {
    String from = txn(fromAccount, payeeUid, date, "standard", -cents, false);
    String to = txn(toAccount, null, date, "standard", cents, false);
    pair(split(from, -cents, null), split(to, cents, null));
    return from;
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

  /** The whole answer; all three keys are always present, and never both fills. */
  private JsonNode answer(String payeeUid, String accountUid) throws Exception {
    Resp r = get("/api/payees/" + payeeUid + "/last?account=" + accountUid);
    assertEquals(200, r.status(), String.valueOf(r.body()));
    assertNotNull(r.body().get("source"), "source key present");
    assertNotNull(r.body().get("transaction"), "transaction key present");
    assertNotNull(r.body().get("category"), "category key present");
    assertTrue(
        r.body().get("transaction").isNull() || r.body().get("category").isNull(),
        "never both: " + r.body());
    return r.body();
  }

  private JsonNode last(String payeeUid, String accountUid) throws Exception {
    return answer(payeeUid, accountUid).get("transaction");
  }

  private static void assertTransaction(JsonNode answer, String source, String txnUid) {
    assertEquals(source, answer.get("source").asText(), answer.toString());
    assertEquals(txnUid, answer.get("transaction").path("uid").asText(), answer.toString());
    assertTrue(answer.get("category").isNull(), answer.toString());
  }

  private static void assertCategory(
      JsonNode answer, String source, String categoryUid, String... path) {
    assertEquals(source, answer.get("source").asText(), answer.toString());
    assertTrue(answer.get("transaction").isNull(), answer.toString());
    assertEquals(categoryUid, answer.get("category").path("uid").asText(), answer.toString());
    List<String> names = new ArrayList<>();
    answer.get("category").path("path").forEach(n -> names.add(n.asText()));
    assertEquals(List.of(path), names);
  }

  private static void assertNothing(JsonNode answer) {
    assertEquals("none", answer.get("source").asText(), answer.toString());
    assertTrue(answer.get("transaction").isNull(), answer.toString());
    assertTrue(answer.get("category").isNull(), answer.toString());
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
  void aPayeeWithNoTransactionAndNoDefaultCategoryAnswersNone() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");

    assertNothing(answer(p, a));
  }

  @Test
  void aPayeeWhoseOnlyTransactionIsVoidAnswersNone() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String v = txn(a, p, "2024-01-01", "standard", -100, true);
    split(v, -100, null);

    assertNothing(answer(p, a));
  }

  // ---- this account first -----------------------------------------------------------------------

  @Test
  void anOlderTransactionInThisAccountBeatsANewerOneElsewhereAndTheDefault() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    defaultCategory(p, category("CANARY_BILLS"));
    String here = txn(a, p, "2023-12-31", -100);
    txn(b, p, "2024-01-01", -999);

    assertTransaction(answer(p, a), "this_account", here);
  }

  @Test
  void aTransferInThisAccountIsStillCopied() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String here = transfer(a, b, p, "2024-01-01", 100);

    assertTransaction(answer(p, a), "this_account", here);
  }

  // ---- other accounts ---------------------------------------------------------------------------

  @Test
  void theLatestTransactionAcrossOtherAccountsOfTheSameCurrencyIsAnswered() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_BILLS", "bank");
    String p = payee("CANARY_PAYEE");
    defaultCategory(p, category("CANARY_TOP"));
    txn(b, p, "2024-01-01", -100);
    String newest = categorised(c, p, "2024-02-29", -200, category("CANARY_LEAF"));
    txn(b, p, "2024-02-28", -300);

    JsonNode body = answer(p, a);

    assertTransaction(body, "other_account", newest);
    assertEquals(-200, body.get("transaction").get("amountCents").asLong());
    assertEquals(c, body.get("transaction").get("accountUid").asText());
  }

  @Test
  void theSameDayTieAcrossOtherAccountsGoesToTheOneEnteredLast() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_BILLS", "bank");
    String p = payee("CANARY_PAYEE");
    txn(c, p, "2024-12-31", -100);
    String enteredLast = txn(b, p, "2024-12-31", -200);

    assertTransaction(answer(p, a), "other_account", enteredLast);
  }

  @Test
  void aSplitInAnotherAccountOfTheSameCurrencyIsAnsweredWhole() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String split = txn(b, p, "2024-01-31", "standard", -101, false);
    split(split, 0, -34, category("CANARY_TOP"));
    split(split, 1, -67, null);

    JsonNode body = answer(p, a);

    assertTransaction(body, "other_account", split);
    JsonNode lines = body.get("transaction").get("splits");
    assertEquals(2, lines.size());
    assertEquals(-34, lines.get(0).get("amountCents").asLong());
    assertEquals(-67, lines.get(1).get("amountCents").asLong());
  }

  @Test
  void aZeroAmountTransactionElsewhereIsUsable() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String zero = txn(b, p, "2024-01-01", 0);

    assertTransaction(answer(p, a), "other_account", zero);
  }

  @Test
  void aTransferElsewhereIsSkippedForAnOlderTransaction() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_BILLS", "bank");
    String p = payee("CANARY_PAYEE");
    String older = txn(b, p, "2024-01-01", -100);
    transfer(b, c, p, "2024-06-01", 500);

    assertTransaction(answer(p, a), "other_account", older);
  }

  @Test
  void aSplitWithOneTransferLineElsewhereIsSkippedForAnOlderTransaction() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_BILLS", "bank");
    String p = payee("CANARY_PAYEE");
    String older = txn(b, p, "2024-01-01", -100);
    String mixed = txn(b, p, "2024-06-01", "standard", -300, false);
    split(mixed, 0, -100, category("CANARY_TOP"));
    String from = split(mixed, 1, -200, null);
    String to = txn(c, null, "2024-06-01", "standard", 200, false);
    pair(from, split(to, 200, null));

    assertTransaction(answer(p, a), "other_account", older);
  }

  @Test
  void aTransferIntoTheRequestedAccountFromElsewhereIsNotUsable() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    transfer(b, a, p, "2024-06-01", 500);

    assertNothing(answer(p, a));
  }

  @Test
  void voidNonStandardAndInvestmentCashTransactionsElsewhereAreSkipped() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String shares = account("CANARY_SHARES", "investment");
    String p = payee("CANARY_PAYEE");
    String plain = txn(b, p, "2024-01-01", -100);
    String voided = txn(b, p, "2024-06-30", "standard", 0, true);
    split(voided, 0, null);
    for (String kind : new String[] {"opening", "valuation", "investment"}) {
      split(txn(b, p, "2024-06-30", kind, 500, false), 500, null);
    }
    String invTxn = txn(shares, null, "2024-06-30", "investment", 0, false);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', 4200)",
        id("txn", invTxn));
    String cash = txn(b, p, "2024-06-30", "standard", 4_200, false);
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, 0, 4200, ?)",
        Uid.next(),
        id("txn", cash),
        id("txn", invTxn));

    assertTransaction(answer(p, a), "other_account", plain);
  }

  @Test
  void anotherCurrencyAnswersOnlyTheCategoryOfASingleLine() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String euros = account("CANARY_EUROS", "bank", "EUR");
    String p = payee("CANARY_PAYEE");
    String top = category("CANARY_TOP");
    String leaf = subcategory("CANARY_LEAF", top);
    defaultCategory(p, category("CANARY_BILLS"));
    categorised(euros, p, "2024-01-01", -4_200, leaf);

    assertCategory(answer(p, a), "other_account", leaf, "CANARY_TOP", "CANARY_LEAF");
  }

  @Test
  void anotherCurrencySkipsSplitsUncategorisedAndTransfersForAnOlderUsableOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String euros = account("CANARY_EUROS", "bank", "EUR");
    String b = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String bills = category("CANARY_BILLS");
    categorised(euros, p, "2024-01-01", -100, bills);
    String split = txn(euros, p, "2024-02-01", "standard", -200, false);
    split(split, 0, -100, bills);
    split(split, 1, -100, bills);
    txn(euros, p, "2024-03-01", -300);
    transfer(euros, b, p, "2024-04-01", 400);

    assertCategory(answer(p, a), "other_account", bills, "CANARY_BILLS");
  }

  @Test
  void theLatestUsableWinsBetweenASameCurrencyAndAnotherCurrencyAccount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String euros = account("CANARY_EUROS", "bank", "EUR");
    String p = payee("CANARY_PAYEE");
    String bills = category("CANARY_BILLS");
    String same = txn(b, p, "2024-01-01", -100);
    txn(euros, p, "2024-06-01", -300);

    assertTransaction(answer(p, a), "other_account", same);

    categorised(euros, p, "2024-05-01", -200, bills);

    assertCategory(answer(p, a), "other_account", bills, "CANARY_BILLS");
  }

  // ---- default category -------------------------------------------------------------------------

  @Test
  void aPayeeWithNoTransactionAnswersItsDefaultCategoryWithThePathFromTheTop() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String top = category("CANARY_TOP");
    String middle = subcategory("CANARY_MIDDLE", top);
    String leaf = subcategory("CANARY_LEAF", middle);
    defaultCategory(p, leaf);

    assertCategory(
        answer(p, a), "default_category", leaf, "CANARY_TOP", "CANARY_MIDDLE", "CANARY_LEAF");
  }

  @Test
  void voidAndTransferOnlyElsewhereFallThroughToTheDefaultCategory() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    String c = account("CANARY_EUROS", "bank");
    String p = payee("CANARY_PAYEE");
    String bills = category("CANARY_BILLS");
    defaultCategory(p, bills);
    String voided = txn(b, p, "2024-06-01", "standard", -100, true);
    split(voided, -100, null);
    transfer(b, c, p, "2024-06-02", 500);

    assertCategory(answer(p, a), "default_category", bills, "CANARY_BILLS");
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
    assertNotNull(schema.get("properties").get("source"), "source property");
    assertNotNull(schema.get("properties").get("category"), "category property");
    JsonNode category = doc.get("components").get("schemas").get("PayeeCategory");
    assertNotNull(category, "PayeeCategory schema");
    assertNotNull(category.get("properties").get("uid"), "uid property");
    assertNotNull(category.get("properties").get("path"), "path property");
  }
}
