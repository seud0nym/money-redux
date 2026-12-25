package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Reconciling an account against a statement (issue #531, decision D22): /api/accounts/{uid}/
 * statements and /api/statements/{uid} with its ticks, adjustment and finish. Fixed today
 * 2025-01-10. Synthetic data, canary strings.
 */
class StatementsApiTest extends ScheduleApiTestBase {

  private static final String END = "2024-12-31";
  private static final long MAX_CENTS = (1L << 53) - 1;

  private String chq;
  private String sav;
  private String card;
  private String cat;
  private String payee;
  private final List<String> messages = new CopyOnWriteArrayList<>();
  private final List<WebSocket> sockets = new ArrayList<>();

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    chq = account("CANARY_CHEQUE", "bank");
    sav = account("CANARY_SAVINGS", "bank");
    card = account("CANARY_CARD", "credit_card");
    cat = category("CANARY_BILLS", null, 0);
    payee = payee("CANARY_PAYEE");
  }

  @AfterEach
  void closeSockets() {
    for (WebSocket ws : sockets) {
      ws.abort();
    }
  }

  // ---- seeding ---------------------------------------------------------------------------------

  /** A transaction with its one split line, and a canary in every text of both. */
  private String seed(String accountUid, String date, long cents, String state)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void,"
            + " payee_id, memo, number)"
            + " values (?, ?, ?, 'standard', ?, ?, 0, ?, 'CANARY_MEMO', 'CANARY_NUMBER')",
        uid,
        id("account", accountUid),
        date,
        cents,
        state,
        id("payee", payee));
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, memo)"
            + " values (?, ?, 0, ?, 'CANARY_LINE')",
        Uid.next(),
        id("txn", uid),
        cents);
    return uid;
  }

  /** Makes the first lines of two transactions the two sides of a transfer. */
  private void link(String a, String b) throws SQLException {
    String line =
        "(select id from txn_split where line_no = 0"
            + " and txn_id = (select id from txn where uid = ?))";
    String link = "update txn_split set transfer_split_id = " + line + " where id = " + line;
    conn.setAutoCommit(false);
    exec(link, a, b);
    exec(link, b, a);
    conn.commit();
    conn.setAutoCommit(true);
  }

  private String cleared(long cents) throws SQLException {
    return seed(chq, "2024-12-15", cents, "cleared");
  }

  private String uncleared(long cents) throws SQLException {
    return seed(chq, "2024-12-16", cents, "uncleared");
  }

  /** A second unfinished statement, which the API itself never makes. */
  private String otherStatement(String accountUid, String on) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status) values (?, ?, ?, 0, 0, 'open')",
        uid,
        id("account", accountUid),
        on);
    return uid;
  }

  private void tickBySql(String txnUid, String statementUid) throws SQLException {
    exec(
        "update txn set statement_id = ?, cleared_state = 'cleared' where uid = ?",
        id("statement", statementUid),
        txnUid);
  }

  private String state(String txnUid) throws SQLException {
    return queryString("select cleared_state from txn where uid = ?", txnUid);
  }

  /** The uid of the statement the transaction is on, or null. */
  private String on(String txnUid) throws SQLException {
    return queryString(
        "select s.uid from txn t left join statement s on s.id = t.statement_id where t.uid = ?",
        txnUid);
  }

  private long revision(String txnUid) throws SQLException {
    return queryLong("select revision from txn where uid = ?", txnUid);
  }

  private boolean exists(String txnUid) throws SQLException {
    return queryLong("select count(*) from txn where uid = ?", txnUid) == 1;
  }

  // ---- HTTP ------------------------------------------------------------------------------------

  private HttpRequest request(String method, String path, String body) {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("Content-Type", "application/json");
    return b.method(
            method,
            body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body))
        .build();
  }

  private JsonNode send(String method, String path, Object body, int status) throws Exception {
    HttpResponse<String> r =
        http.send(
            request(method, path, body == null ? null : body.toString()),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), method + " " + path + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    if (status < 400 && !"GET".equals(method)) {
      assertEquals(0, count("v_chk_statement_links"), "statement links after " + path);
    }
    return json.readTree(r.body());
  }

  private static String list(String accountUid) {
    return "/api/accounts/" + accountUid + "/statements";
  }

  private static String path(String uid, String action, Object version) {
    return "/api/statements/" + uid + action + "?version=" + version;
  }

  private ObjectNode input(String statementOn, long opening, long closing) {
    return json.createObjectNode()
        .put("statementOn", statementOn)
        .put("openingBalanceCents", opening)
        .put("closingBalanceCents", closing)
        .put("currencyCode", "AUD");
  }

  private ObjectNode entry(long cents, String date, String categoryUid) {
    return json.createObjectNode()
        .put("amountCents", cents)
        .put("postedOn", date)
        .put("categoryUid", categoryUid);
  }

  private JsonNode start(String accountUid, ObjectNode in) throws Exception {
    return send("POST", list(accountUid), in, 201);
  }

  private JsonNode start(long opening, long closing) throws Exception {
    return start(chq, input(END, opening, closing));
  }

  private JsonNode detail(JsonNode d) throws Exception {
    return get("/api/statements/" + uid(d), 200);
  }

  private JsonNode update(JsonNode d, ObjectNode in, int status) throws Exception {
    return send("PUT", path(uid(d), "", version(d)), in, status);
  }

  private ObjectNode ticksBody(List<String> tick, List<String> untick) {
    ObjectNode n = json.createObjectNode();
    ArrayNode t = n.putArray("tick");
    tick.forEach(t::add);
    ArrayNode u = n.putArray("untick");
    untick.forEach(u::add);
    return n;
  }

  private JsonNode ticks(JsonNode d, List<String> tick, List<String> untick, int status)
      throws Exception {
    return send("POST", path(uid(d), "/ticks", version(d)), ticksBody(tick, untick), status);
  }

  private JsonNode adjust(JsonNode d, String categoryUid, int status) throws Exception {
    ObjectNode body = json.createObjectNode().put("categoryUid", categoryUid);
    return send("POST", path(uid(d), "/adjustment", version(d)), body, status);
  }

  private JsonNode finish(JsonNode d, int status) throws Exception {
    return send("POST", path(uid(d), "/finish", version(d)), null, status);
  }

  private void remove(JsonNode d, int status) throws Exception {
    send("DELETE", path(uid(d), "", version(d)), null, status);
  }

  // ---- reading answers -------------------------------------------------------------------------

  /** The summary of a StatementDetail or StatementTicks answer. */
  private static JsonNode summary(JsonNode d) {
    return d.get("statement");
  }

  private static String uid(JsonNode d) {
    return summary(d).get("uid").asText();
  }

  private static long version(JsonNode d) {
    return summary(d).get("version").asLong();
  }

  private static long difference(JsonNode d) {
    return summary(d).get("differenceCents").asLong();
  }

  private static Map<String, Boolean> listed(JsonNode d) {
    Map<String, Boolean> out = new LinkedHashMap<>();
    for (JsonNode row : d.get("transactions")) {
      out.put(row.get("transaction").get("uid").asText(), row.get("ticked").asBoolean());
    }
    return out;
  }

  private static String entryUid(JsonNode d, String name) {
    return d.get(name).get("transactionUid").asText();
  }

  private static void assertError(JsonNode e, String code, String field) {
    assertEquals(code, e.get("code").asText(), e.toString());
    if (field != null) {
      assertEquals(field, e.get("params").get("field").asText(), e.toString());
    }
  }

  // ---- starting --------------------------------------------------------------------------------

  @Test
  void anAccountWithNoStatementsOffersItsReconciledBalance() throws Exception {
    seed(chq, "2024-11-30", 10_000, "reconciled");
    cleared(500);
    uncleared(70);

    JsonNode l = get(list(chq), 200);

    assertEquals(chq, l.get("accountUid").asText());
    assertEquals("AUD", l.get("currency").asText());
    assertEquals(10_000, l.get("reconciledBalanceCents").asLong());
    assertEquals(0, l.get("statements").size());
  }

  @Test
  void theListSaysWhetherTheAccountCameFromMoney() throws Exception {
    assertFalse(get(list(chq), 200).get("fromMoney").asBoolean());

    exec("update account set mny_id = 1 where uid = ?", chq);

    assertTrue(get(list(chq), 200).get("fromMoney").asBoolean());
  }

  @Test
  void startingReturnsTheStatementAsEntered() throws Exception {
    JsonNode d = start(100, 250);

    JsonNode s = summary(d);
    assertEquals(chq, s.get("accountUid").asText());
    assertEquals(END, s.get("statementOn").asText());
    assertEquals(100, s.get("openingBalanceCents").asLong());
    assertEquals(250, s.get("closingBalanceCents").asLong());
    assertEquals("open", s.get("status").asText());
    assertTrue(isNull(s, "finishedAtMs"));
    assertEquals(0, s.get("tickedCount").asLong());
    assertEquals(150, difference(d));
    assertEquals("AUD", d.get("currency").asText());
    assertTrue(isNull(d, "fee") && isNull(d, "interest") && isNull(d, "adjustment"));
    assertEquals(d, detail(d));
  }

  @Test
  void aDifferentOpeningBalanceIsAcceptedAndTheDifferenceReported() throws Exception {
    seed(chq, "2024-11-30", 10_000, "reconciled");

    JsonNode d = start(12_345, 12_345);

    assertEquals(2_345, d.get("openingDifferenceCents").asLong());
  }

  @Test
  void anAccountWithNoTransactionsCanBeStartedAndFinished() throws Exception {
    JsonNode d = start(0, 0);

    assertEquals(0, d.get("transactions").size());
    assertEquals("done", summary(finish(d, 200)).get("status").asText());
  }

  @Test
  void clearedTransactionsDatedUpToTheStatementDateStartTicked() throws Exception {
    String before = seed(chq, "2024-02-28", 1, "cleared");
    String onDate = seed(chq, "2024-02-29", 20, "cleared");
    String after = seed(chq, "2024-03-01", 300, "cleared");
    String open = seed(chq, "2024-02-01", 4_000, "uncleared");

    JsonNode d = start(chq, input("2024-02-29", 0, 21));

    assertEquals(Map.of(before, true, onDate, true, after, false, open, false), listed(d));
    assertEquals(2, summary(d).get("tickedCount").asLong());
    assertEquals(21, summary(d).get("tickedCents").asLong());
    assertEquals(0, difference(d));
    assertEquals(uid(d), on(onDate));
    assertEquals(null, on(after));
    assertEquals("cleared", state(after));
  }

  @Test
  void voidReconciledAndOtherStatementsTransactionsAreNotListed() throws Exception {
    String mine = uncleared(1);
    String voided = cleared(20);
    exec("update txn set is_void = 1 where uid = ?", voided);
    seed(chq, "2024-12-01", 300, "reconciled");
    String theirs = cleared(4_000);
    String other = otherStatement(chq, "2024-10-31");
    tickBySql(theirs, other);
    // Only starting looks for an unfinished statement, so finish the seeded one while starting.
    exec("update statement set status = 'done' where uid = ?", other);
    JsonNode d = start(0, 0);
    exec("update statement set status = 'open' where uid = ?", other);

    assertEquals(Map.of(mine, false), listed(detail(d)));
    assertEquals(other, on(theirs));
    assertEquals(null, on(voided));
  }

  @Test
  void rowsCarryTheRunningBalanceFromTheOpeningBalanceTickedOrNot() throws Exception {
    seed(chq, "2024-12-01", 100, "cleared");
    seed(chq, "2024-12-02", -30, "uncleared");
    seed(chq, "2024-12-03", 7, "cleared");

    JsonNode d = start(1_000, 1_107);

    List<Long> balances = new ArrayList<>();
    for (JsonNode row : d.get("transactions")) {
      balances.add(row.get("transaction").get("runningBalanceCents").asLong());
    }
    assertEquals(List.of(1_100L, 1_070L, 1_077L), balances);
    assertEquals(0, difference(d));
  }

  @Test
  void largeBalancesAreExactToTheCent() throws Exception {
    cleared(1);

    JsonNode d = start(MAX_CENTS - 2, MAX_CENTS);

    assertEquals(MAX_CENTS - 2, summary(d).get("openingBalanceCents").asLong());
    assertEquals(1, difference(d));
  }

  @Test
  void theListGivesTheLatestStatementDateFirstAndTheNextOpeningBalance() throws Exception {
    cleared(250);
    finish(start(chq, input("2024-12-31", 0, 250)), 200);
    start(chq, input("2025-01-31", 250, 300));

    JsonNode l = get(list(chq), 200);

    assertEquals(List.of("2025-01-31", END), texts(l.get("statements"), "statementOn"));
    assertEquals(250, l.get("reconciledBalanceCents").asLong());
  }

  @Test
  void anInvestmentOrValuedAccountIsNotReconciled() throws Exception {
    String inv = account("CANARY_OTHER", "investment");
    String valued = account("CANARY_HIDDEN", "asset");
    exec("update account set is_value_only = 1 where uid = ?", valued);

    for (String a : List.of(inv, valued)) {
      JsonNode e = send("POST", list(a), input(END, 0, 0), 409);
      assertError(e, "ACCOUNT_NOT_RECONCILABLE", null);
    }
    assertEquals(0, count("statement"));
  }

  @Test
  void cashAssetLiabilityAndLoanAccountsAreReconciled() throws Exception {
    Map<String, String> accounts =
        Map.of(
            "CANARY_WALLET", "cash",
            "CANARY_OTHER", "asset",
            "CANARY_HIDDEN", "liability",
            "CANARY_LOAN", "loan");
    for (Map.Entry<String, String> a : accounts.entrySet()) {
      start(account(a.getKey(), a.getValue()), input(END, 0, 0));
    }
    assertEquals(4, count("statement"));
  }

  @Test
  void aSecondStatementIsRefusedWhileOneIsUnfinished() throws Exception {
    start(0, 0);

    JsonNode e = send("POST", list(chq), input("2025-01-31", 0, 0), 409);

    assertError(e, "STATEMENT_UNFINISHED", null);
    assertEquals(1, count("statement"));
    start(sav, input(END, 0, 0));
  }

  @Test
  void aStatementDateIsUsedOnce() throws Exception {
    finish(start(0, 0), 200);

    JsonNode e = send("POST", list(chq), input(END, 0, 0), 409);

    assertError(e, "CONFLICT", "statementOn");
  }

  @Test
  void amountsEnteredInAnotherCurrencyAreRefused() throws Exception {
    JsonNode e = send("POST", list(chq), input(END, 0, 0).put("currencyCode", "USD"), 409);

    assertError(e, "ACCOUNT_CURRENCY_CHANGED", null);
    assertEquals(0, count("statement"));
  }

  @Test
  void aMinimumPaymentOrDueDateIsForCardsOnly() throws Exception {
    Map<String, ObjectNode> bodies =
        Map.of(
            "minimumPaymentCents", input(END, 0, 0).put("minimumPaymentCents", 100),
            "paymentDueOn", input(END, 0, 0).put("paymentDueOn", "2025-01-25"));
    for (Map.Entry<String, ObjectNode> b : bodies.entrySet()) {
      JsonNode e = send("POST", list(chq), b.getValue(), 400);
      assertError(e, "ACCOUNT_FIELD_NOT_ALLOWED", b.getKey());
      assertEquals("bank", e.get("params").get("kind").asText());
    }
    assertEquals(0, count("statement"));
  }

  @Test
  void anUnknownFeeOrInterestCategoryIsRefusedAndNothingWritten() throws Exception {
    for (String name : List.of("fee", "interest")) {
      ObjectNode in = input(END, 0, 0);
      in.set(name, entry(-100, END, Uid.next()));
      JsonNode e = send("POST", list(chq), in, 400);
      assertError(e, "UNKNOWN_REFERENCE", name + ".categoryUid");
    }
    assertEquals(0, count("statement"));
    assertEquals(0, count("txn"));
  }

  @Test
  void badlyShapedDetailsAreRefusedNamingTheField() throws Exception {
    ObjectNode noDate = input(END, 0, 0);
    noDate.remove("statementOn");
    ObjectNode zeroFee = input(END, 0, 0);
    zeroFee.set("fee", entry(0, END, null));
    Map<String, ObjectNode> bad =
        Map.of(
            "statementOn", noDate,
            "fee.amountCents", zeroFee,
            "minimumPaymentCents", input(END, 0, 0).put("minimumPaymentCents", -1),
            "openingBalanceCents", input(END, MAX_CENTS + 1, 0),
            "closingBalanceCents", input(END, 0, -MAX_CENTS - 1),
            "body", input(END, 0, 0).put("CANARY_MEMO", 1));
    for (Map.Entry<String, ObjectNode> b : bad.entrySet()) {
      assertError(send("POST", list(card), b.getValue(), 400), "BAD_REQUEST", b.getKey());
    }
    assertEquals(0, count("statement"));
  }

  @Test
  void unknownAccountsAndStatementsAreNotFound() throws Exception {
    String none = Uid.next();

    assertError(get(list(none), 404), "NOT_FOUND", null);
    assertError(send("POST", list(none), input(END, 0, 0), 404), "NOT_FOUND", null);
    assertError(get("/api/statements/" + none, 404), "NOT_FOUND", null);
    assertError(send("DELETE", path(none, "", 1), null, 404), "NOT_FOUND", null);
    assertError(send("POST", path(none, "/finish", 1), null, 404), "NOT_FOUND", null);
  }

  // ---- fees and interest -----------------------------------------------------------------------

  private ObjectNode withFeeAndInterest(long closing) {
    ObjectNode in = input(END, 0, closing);
    in.set("fee", entry(-300, "2024-12-30", cat));
    in.set("interest", entry(45, END, null));
    return in;
  }

  @Test
  void feesAndInterestBecomeTickedTransactions() throws Exception {
    JsonNode d = start(chq, withFeeAndInterest(-255));

    String fee = entryUid(d, "fee");
    assertEquals(-300, d.get("fee").get("amountCents").asLong());
    assertEquals("2024-12-30", d.get("fee").get("postedOn").asText());
    assertEquals(cat, d.get("fee").get("categoryUid").asText());
    assertEquals("CANARY_BILLS", d.get("fee").get("categoryPath").get(0).asText());
    assertTrue(d.get("fee").get("ticked").asBoolean());
    assertTrue(isNull(d.get("interest"), "categoryUid"));
    assertEquals(Map.of(fee, true, entryUid(d, "interest"), true), listed(d));
    assertEquals(0, difference(d));
    JsonNode t = get("/api/transactions/" + fee, 200);
    assertEquals(chq, t.get("accountUid").asText());
    assertEquals("cleared", t.get("clearedState").asText());
    assertEquals(1, t.get("splits").size());
    assertEquals(cat, t.get("splits").get(0).get("categoryUid").asText());
  }

  @Test
  void repeatingTheSameDetailsEntersNothingTwiceAndChangesNothing() throws Exception {
    JsonNode d = start(chq, withFeeAndInterest(-255));

    JsonNode same = update(d, withFeeAndInterest(-255), 200);

    assertEquals(version(d), version(same));
    assertEquals(entryUid(d, "fee"), entryUid(same, "fee"));
    assertEquals(2, count("txn"));
    send("POST", list(chq), withFeeAndInterest(-255), 409);
    assertEquals(2, count("txn"));
  }

  @Test
  void changingAFeeChangesItsTransactionInPlace() throws Exception {
    JsonNode d = start(chq, withFeeAndInterest(-255));
    ObjectNode in = withFeeAndInterest(-355);
    in.set("fee", entry(-400, END, null));

    JsonNode u = update(d, in, 200);

    assertEquals(entryUid(d, "fee"), entryUid(u, "fee"));
    assertEquals(-400, u.get("fee").get("amountCents").asLong());
    assertEquals(END, u.get("fee").get("postedOn").asText());
    assertTrue(isNull(u.get("fee"), "categoryUid"));
    assertEquals(2, count("txn"));
    assertEquals(0, difference(u));
    assertNotEquals(version(d), version(u));
    assertError(update(d, in, 409), "STALE", null);
    assertEquals(0, count("v_chk_split_totals"));
  }

  @Test
  void leavingOutAFeeOrInterestDeletesItsTransaction() throws Exception {
    JsonNode d = start(chq, withFeeAndInterest(0));

    JsonNode u = update(d, input(END, 0, 0), 200);

    assertTrue(isNull(u, "fee") && isNull(u, "interest"));
    assertEquals(0, count("txn"));
    assertEquals(0, difference(u));
  }

  @Test
  void aFeeDeletedInTheRegisterIsEnteredAgainByTheNextPut() throws Exception {
    JsonNode d = start(chq, withFeeAndInterest(-255));
    String old = entryUid(d, "fee");
    send("DELETE", "/api/transactions/" + old + "?version=" + revision(old), null, 204);

    JsonNode u = update(detail(d), withFeeAndInterest(-255), 200);

    assertNotEquals(old, entryUid(u, "fee"));
    assertEquals(2, count("txn"));
    assertEquals(0, difference(u));
  }

  @Test
  void aSplitFeeCannotBeChangedFromTheStatementButCanBeEchoed() throws Exception {
    JsonNode d = start(chq, withFeeAndInterest(-255));
    String fee = entryUid(d, "fee");
    ObjectNode split =
        json.createObjectNode()
            .put("postedOn", "2024-12-30")
            .put("amountCents", -300)
            .put("currencyCode", "AUD")
            .put("clearedState", "cleared");
    split.putArray("splits").addObject().put("amountCents", -100).put("categoryUid", cat);
    ((ArrayNode) split.get("splits")).addObject().put("amountCents", -200);
    send("PUT", "/api/transactions/" + fee + "?version=" + revision(fee), split, 200);
    d = detail(d);
    assertTrue(isNull(d.get("fee"), "categoryUid"));

    for (ObjectNode changed :
        List.of(
            entry(-301, "2024-12-30", null),
            entry(-300, END, null),
            entry(-300, "2024-12-30", cat))) {
      ObjectNode in = withFeeAndInterest(-255);
      in.set("fee", changed);
      assertError(update(d, in, 409), "STATEMENT_ENTRY_LOCKED", "fee");
    }
    ObjectNode without = withFeeAndInterest(-255);
    without.remove("fee");
    assertError(update(d, without, 409), "STATEMENT_ENTRY_LOCKED", "fee");
    assertTrue(exists(fee));
    ObjectNode echo = withFeeAndInterest(-200);
    echo.set("fee", entry(-300, "2024-12-30", null));
    update(d, echo, 200);
    assertEquals(2, queryLong("select count(*) from txn_split where txn_id = ?", id("txn", fee)));
  }

  @Test
  void aCardStatementKeepsTheLedgerSignThroughToFinish() throws Exception {
    seed(card, "2024-11-30", -50_000, "reconciled");
    seed(card, "2024-12-10", -2_599, "cleared");
    ObjectNode in = input(END, -50_000, -54_134);
    in.put("minimumPaymentCents", 2_500).put("paymentDueOn", "2025-01-25");
    in.set("fee", entry(-301, END, cat));
    in.set("interest", entry(-1_234, END, cat));

    JsonNode d = start(card, in);

    assertEquals(0, d.get("openingDifferenceCents").asLong());
    assertEquals(0, difference(d));
    assertEquals(2_500, summary(d).get("minimumPaymentCents").asLong());
    assertEquals("2025-01-25", summary(d).get("paymentDueOn").asText());
    finish(d, 200);
    assertEquals(-54_134, get(list(card), 200).get("reconciledBalanceCents").asLong());
  }

  // ---- ticking ---------------------------------------------------------------------------------

  @Test
  void tickingAndUntickingSetTheStateAndTheFigures() throws Exception {
    String a = cleared(100);
    String b = uncleared(-40);
    JsonNode d = start(0, -40);

    JsonNode r = ticks(d, List.of(b), List.of(a), 200);

    assertEquals(List.of(b, a), texts(r.get("transactions"), "uid"));
    assertEquals(List.of("cleared", "uncleared"), texts(r.get("transactions"), "clearedState"));
    assertTrue(r.get("transactions").get(0).get("ticked").asBoolean());
    assertFalse(r.get("transactions").get(1).get("ticked").asBoolean());
    assertEquals(revision(b), r.get("transactions").get(0).get("version").asLong());
    assertEquals(-40, summary(r).get("tickedCents").asLong());
    assertEquals(0, difference(r));
    assertNotEquals(version(d), version(r));
    assertEquals("cleared", state(b));
    assertEquals(uid(d), on(b));
    assertEquals("uncleared", state(a));
    assertEquals(null, on(a));
  }

  @Test
  void tickingTheTickedAndUntickingTheUntickedChangesNothing() throws Exception {
    String a = cleared(100);
    String b = uncleared(5);
    JsonNode d = start(0, 100);
    long before = revision(a);

    JsonNode r = ticks(d, List.of(a), List.of(b), 200);

    assertEquals(version(d), version(r));
    assertEquals(before, revision(a));
    assertEquals("uncleared", state(b));
  }

  @Test
  void onlyWhatWasClearedBeforeATickIsNoted() throws Exception {
    String a = cleared(100);
    String b = uncleared(5);

    JsonNode d = start(0, 0);
    ticks(d, List.of(b), List.of(), 200);

    assertEquals(1, count("statement_cleared_before"));
    assertEquals(
        id("txn", a), queryLong("select txn_id from statement_cleared_before where 1 = 1"));
  }

  @Test
  void aLongListIsWholeAndTickedInOneRequest() throws Exception {
    // More than the register reads, or the server looks up, at a time (500).
    List<String> all = new ArrayList<>();
    conn.setAutoCommit(false);
    for (int i = 0; i < 1_101; i++) {
      all.add(uncleared(3));
    }
    conn.commit();
    conn.setAutoCommit(true);

    JsonNode d = start(1_000, 4_303);

    JsonNode rows = d.get("transactions");
    assertEquals(1_101, rows.size());
    for (int i = 0; i < rows.size(); i++) {
      JsonNode t = rows.get(i).get("transaction");
      assertEquals(all.get(i), t.get("uid").asText());
      assertEquals(1_000 + 3 * (i + 1), t.get("runningBalanceCents").asLong());
      assertEquals(1, t.get("splitCount").asInt());
    }
    JsonNode ticked = ticks(d, all, List.of(), 200);
    assertEquals(1_101, summary(ticked).get("tickedCount").asLong());
    assertEquals(0, difference(ticked));
  }

  @Test
  void aRefusedTickListWritesNothing() throws Exception {
    String good = uncleared(1);
    String elsewhere = seed(sav, END, 2, "uncleared");
    String voided = uncleared(3);
    exec("update txn set is_void = 1 where uid = ?", voided);
    String reconciled = seed(chq, "2024-11-01", 4, "reconciled");
    String theirs = uncleared(5);
    JsonNode d = start(0, 0);
    tickBySql(theirs, otherStatement(chq, "2024-10-31"));
    d = detail(d);

    for (String bad : List.of(elsewhere, Uid.next())) {
      assertError(ticks(d, List.of(good, bad), List.of(), 400), "UNKNOWN_REFERENCE", "tick[1]");
      assertError(ticks(d, List.of(good), List.of(bad), 400), "UNKNOWN_REFERENCE", "untick[0]");
    }
    assertError(ticks(d, List.of(good), List.of(good), 400), "BAD_REQUEST", "untick[0]");
    for (String bad : List.of(voided, reconciled, theirs)) {
      assertError(
          ticks(d, List.of(good, bad), List.of(), 409), "STATEMENT_TXN_NOT_LISTED", "tick[1]");
    }
    assertEquals("uncleared", state(good));
    assertEquals(null, on(good));
    assertEquals(version(d), version(detail(d)));
  }

  @Test
  void aTransferIsReconciledOneSideAtATime() throws Exception {
    String out = seed(chq, "2024-12-10", -900, "uncleared");
    String in = seed(sav, "2024-12-10", 900, "uncleared");
    link(out, in);
    long other = revision(in);

    JsonNode d = start(0, -900);
    ticks(d, List.of(out), List.of(), 200);
    finish(detail(d), 200);
    assertEquals("reconciled", state(out));
    assertEquals("uncleared", state(in));
    assertEquals(null, on(in));
    assertEquals(other, revision(in));
    remove(detail(d), 204);
    assertEquals("uncleared", state(in));
    assertEquals(other, revision(in));
  }

  // ---- adjustment ------------------------------------------------------------------------------

  @Test
  void theAdjustmentIsForTheWholeDifferenceDatedOnTheStatementAndTicked() throws Exception {
    cleared(100);

    JsonNode d = adjust(start(0, -23), cat, 200);

    JsonNode a = d.get("adjustment");
    assertEquals(-123, a.get("amountCents").asLong());
    assertEquals(END, a.get("postedOn").asText());
    assertEquals(cat, a.get("categoryUid").asText());
    assertTrue(a.get("ticked").asBoolean());
    assertEquals(0, difference(d));
    assertEquals(2, count("txn"));
    assertEquals(0, count("v_chk_split_totals"));
  }

  @Test
  void enteringAgainChangesTheOneAdjustmentAndDeletesItWhenNotNeeded() throws Exception {
    String part = uncleared(300);
    String rest = uncleared(700);
    JsonNode d = adjust(start(0, 1_000), cat, 200);
    String adj = entryUid(d, "adjustment");

    ticks(d, List.of(part), List.of(), 200);
    d = adjust(detail(d), cat, 200);
    assertEquals(adj, entryUid(d, "adjustment"));
    assertEquals(700, d.get("adjustment").get("amountCents").asLong());
    assertEquals(0, difference(d));

    ticks(d, List.of(rest), List.of(), 200);
    d = adjust(detail(d), cat, 200);
    assertTrue(isNull(d, "adjustment"));
    assertFalse(exists(adj));
    assertEquals(0, difference(d));
    assertEquals(2, count("txn"));
  }

  @Test
  void anUntickedAdjustmentIsReusedAndTickedAgain() throws Exception {
    JsonNode d = adjust(start(0, 50), cat, 200);
    String adj = entryUid(d, "adjustment");
    ticks(d, List.of(), List.of(adj), 200);
    d = detail(d);
    assertFalse(d.get("adjustment").get("ticked").asBoolean());

    d = adjust(d, cat, 200);

    assertEquals(adj, entryUid(d, "adjustment"));
    assertTrue(d.get("adjustment").get("ticked").asBoolean());
    assertEquals(50, d.get("adjustment").get("amountCents").asLong());
    assertEquals(1, count("txn"));
  }

  @Test
  void anAdjustmentWithNoDifferenceAndNoneEnteredChangesNothing() throws Exception {
    JsonNode d = start(10, 10);

    JsonNode r = adjust(d, cat, 200);

    assertTrue(isNull(r, "adjustment"));
    assertEquals(version(d), version(r));
    assertEquals(0, count("txn"));
  }

  @Test
  void theAdjustmentNeedsAKnownCategory() throws Exception {
    JsonNode d = start(0, 50);

    assertError(
        send("POST", path(uid(d), "/adjustment", version(d)), "{}", 400),
        "BAD_REQUEST",
        "categoryUid");
    assertError(adjust(d, Uid.next(), 400), "UNKNOWN_REFERENCE", "categoryUid");
    assertEquals(0, count("txn"));
  }

  @Test
  void changingTheStatementDateMovesTheAdjustment() throws Exception {
    JsonNode d = adjust(start(0, 50), cat, 200);

    JsonNode u = update(d, input("2025-01-01", 0, 50), 200);

    assertEquals("2025-01-01", u.get("adjustment").get("postedOn").asText());
    assertEquals(entryUid(d, "adjustment"), entryUid(u, "adjustment"));
  }

  // ---- finishing -------------------------------------------------------------------------------

  @Test
  void finishIsRefusedUnlessTheDifferenceIsZero() throws Exception {
    String a = cleared(100);
    JsonNode d = start(0, 101);

    JsonNode e = finish(d, 409);

    assertError(e, "STATEMENT_NOT_BALANCED", null);
    assertFalse(e.toString().contains("101"), "no amount in the error: " + e);
    assertEquals("cleared", state(a));
    assertEquals("open", queryString("select status from statement where 1 = 1"));
  }

  @Test
  void finishReconcilesTheTickedAndLeavesTheRest() throws Exception {
    seed(chq, "2024-11-01", 1_000, "reconciled");
    String a = cleared(100);
    String b = uncleared(7);

    JsonNode d = finish(start(1_000, 1_100), 200);

    assertEquals("done", summary(d).get("status").asText());
    assertEquals(
        Instant.parse(TODAY + "T12:00:00Z").toEpochMilli(),
        summary(d).get("finishedAtMs").asLong());
    assertTrue(isNull(d, "openingDifferenceCents"));
    assertEquals(Map.of(a, true), listed(d));
    assertEquals("reconciled", state(a));
    assertEquals(uid(d), on(a));
    assertEquals("uncleared", state(b));
    assertEquals(d, detail(d));
  }

  @Test
  void aTickedTransactionVoidedSinceDoesNotCountAndLeavesTheStatement() throws Exception {
    cleared(100);
    String gone = cleared(200);
    JsonNode d = start(0, 100);
    String line = queryString("select uid from txn_split where txn_id = ?", id("txn", gone));
    ObjectNode in =
        json.createObjectNode()
            .put("postedOn", "2024-12-15")
            .put("amountCents", 200)
            .put("currencyCode", "AUD")
            .put("clearedState", "cleared")
            .put("voided", true);
    in.putArray("splits").addObject().put("uid", line).put("amountCents", 200);
    send("PUT", "/api/transactions/" + gone + "?version=" + revision(gone), in, 200);
    d = detail(d);
    assertEquals(1, summary(d).get("tickedCount").asLong());
    assertEquals(0, difference(d));

    finish(d, 200);

    assertEquals(null, on(gone));
    assertNotEquals("reconciled", state(gone));
  }

  @Test
  void aFinishedStatementCannotBeWritten() throws Exception {
    String a = uncleared(5);
    JsonNode open = start(0, 0);
    JsonNode d = finish(open, 200);

    assertError(update(d, input(END, 0, 1), 409), "STATEMENT_FINISHED", null);
    assertError(ticks(d, List.of(a), List.of(), 409), "STATEMENT_FINISHED", null);
    assertError(adjust(d, cat, 409), "STATEMENT_FINISHED", null);
    assertError(finish(d, 409), "STATEMENT_FINISHED", null);
    assertError(finish(open, 409), "STALE", null);
    assertEquals("uncleared", state(a));
  }

  @Test
  void everyWriteNeedsTheCurrentVersion() throws Exception {
    String a = uncleared(5);
    JsonNode old = start(0, 0);
    update(old, input(END, 0, 5), 200);

    assertError(update(old, input(END, 0, 9), 409), "STALE", null);
    assertError(ticks(old, List.of(a), List.of(), 409), "STALE", null);
    assertError(adjust(old, cat, 409), "STALE", null);
    assertError(finish(old, 409), "STALE", null);
    assertError(send("DELETE", path(uid(old), "", version(old)), null, 409), "STALE", null);
    String base = "/api/statements/" + uid(old);
    ObjectNode ticks = ticksBody(List.of(a), List.of());
    assertError(send("PUT", base, input(END, 0, 9), 400), "BAD_REQUEST", "version");
    assertError(send("POST", base + "/ticks", ticks, 400), "BAD_REQUEST", "version");
    assertError(send("POST", base + "/finish", null, 400), "BAD_REQUEST", "version");
    assertError(send("DELETE", path(uid(old), "", "x"), null, 400), "BAD_REQUEST", "version");
    assertEquals("uncleared", state(a));
    assertEquals(1, count("txn"));
    assertEquals(5, summary(detail(old)).get("closingBalanceCents").asLong());
  }

  private void race(HttpRequest first, HttpRequest second) throws Exception {
    var a = http.sendAsync(first, HttpResponse.BodyHandlers.ofString());
    var b = http.sendAsync(second, HttpResponse.BodyHandlers.ofString());
    HttpResponse<String> x = a.get(10, TimeUnit.SECONDS);
    HttpResponse<String> y = b.get(10, TimeUnit.SECONDS);
    List<Integer> statuses = new ArrayList<>(List.of(x.statusCode(), y.statusCode()));
    statuses.sort(null);
    assertEquals(List.of(200, 409), statuses, x.body() + y.body());
    HttpResponse<String> lost = x.statusCode() == 409 ? x : y;
    assertError(json.readTree(lost.body()), "STALE", null);
    assertLogHasNoCanary();
  }

  @Test
  void aSplitAdjustmentThatIsNoLongerNeededIsNotDeleted() throws Exception {
    JsonNode d = adjust(start(0, 300), cat, 200);
    String adjustment = entryUid(d, "adjustment");
    ObjectNode split = asRead(adjustment, END, 300);
    split.putArray("splits").addObject().put("amountCents", 100);
    ((ArrayNode) split.get("splits")).addObject().put("amountCents", 200);
    send("PUT", "/api/transactions/" + adjustment + "?version=" + revision(adjustment), split, 200);
    String found = uncleared(300);
    ticks(detail(d), List.of(found), List.of(), 200);

    assertError(adjust(detail(d), cat, 409), "STATEMENT_ENTRY_LOCKED", "adjustment");

    assertTrue(exists(adjustment));
  }

  @Test
  void movingATickedTransactionToAnotherDateMakesTheStatementStale() throws Exception {
    String a = cleared(100);
    JsonNode d = start(0, 100);
    send(
        "PUT",
        "/api/transactions/" + a + "?version=" + revision(a),
        asRead(a, "2025-02-01", 100),
        200);

    assertError(finish(d, 409), "STALE", null);

    assertEquals("cleared", state(a));
    finish(detail(d), 200);
  }

  /** A {@code PUT} body for a ticked transaction of one line, on another date. */
  private ObjectNode asRead(String txnUid, String date, long cents) throws Exception {
    ObjectNode in =
        json.createObjectNode()
            .put("postedOn", date)
            .put("amountCents", cents)
            .put("currencyCode", "AUD")
            .put("clearedState", "cleared");
    String line = queryString("select uid from txn_split where txn_id = ?", id("txn", txnUid));
    in.putArray("splits").addObject().put("uid", line).put("amountCents", cents);
    return in;
  }

  @Test
  void ofTwoConcurrentFinishesOneIsStale() throws Exception {
    cleared(100);
    JsonNode d = start(0, 100);
    HttpRequest finish = request("POST", path(uid(d), "/finish", version(d)), null);

    race(finish, finish);
  }

  @Test
  void aFinishRacingATickNeverReconcilesAnUnbalancedStatement() throws Exception {
    String a = cleared(100);
    JsonNode d = start(0, 100);
    String body = ticksBody(List.of(), List.of(a)).toString();

    race(
        request("POST", path(uid(d), "/finish", version(d)), null),
        request("POST", path(uid(d), "/ticks", version(d)), body));

    String status = queryString("select status from statement where 1 = 1");
    assertEquals("done".equals(status) ? "reconciled" : "uncleared", state(a));
  }

  // ---- discarding and undoing ------------------------------------------------------------------

  @Test
  void discardPutsTransactionsBackAndDeletesWhatItEntered() throws Exception {
    String wasClearedTicked = cleared(100);
    String wasClearedUnticked = cleared(20);
    String wasOpen = uncleared(3);
    String untouched = uncleared(4);
    JsonNode d = start(chq, withFeeAndInterest(9_999));
    ticks(d, List.of(wasOpen), List.of(wasClearedUnticked, entryUid(d, "fee")), 200);
    d = adjust(detail(d), cat, 200);
    String later = uncleared(6);

    remove(d, 204);

    assertEquals("cleared", state(wasClearedTicked));
    assertEquals("cleared", state(wasClearedUnticked));
    assertEquals("uncleared", state(wasOpen));
    assertEquals("uncleared", state(untouched));
    assertTrue(exists(later));
    for (String entered : List.of("fee", "interest", "adjustment")) {
      assertFalse(exists(entryUid(d, entered)), entered);
    }
    assertEquals(5, count("txn"));
    assertEquals(0, queryLong("select count(*) from txn where statement_id is not null"));
    assertEquals(0, count("statement"));
    assertEquals(0, count("statement_cleared_before"));
    start(chq, withFeeAndInterest(0));
    assertEquals(7, count("txn"));
  }

  @Test
  void aDiscardIsRefusedWholeWhenItsFeeIsNowOneLineOfAnotherSplit() throws Exception {
    String wasOpen = uncleared(3);
    ObjectNode in = input(END, 0, 0);
    in.set("fee", entry(-300, END, null));
    JsonNode d = start(chq, in);
    ticks(d, List.of(wasOpen), List.of(), 200);
    String other = seed(sav, END, 500, "uncleared");
    exec("update txn_split set amount_cents = 300 where txn_id = ?", id("txn", other));
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, memo)"
            + " values (?, ?, 1, 200, 'CANARY_LINE')",
        Uid.next(),
        id("txn", other));
    link(entryUid(d, "fee"), other);
    d = detail(d);

    JsonNode refused = send("DELETE", path(uid(d), "", version(d)), null, 409);

    assertError(refused, "TRANSFER_IN_SPLIT", null);
    assertEquals(d, detail(d));
    assertEquals("cleared", state(wasOpen));
  }

  @Test
  void undoingAFinishedStatementPutsItsTransactionsBack() throws Exception {
    String was = cleared(100);
    String left = cleared(20);
    String open = uncleared(3);
    JsonNode d = start(chq, withFeeAndInterest(-152));
    ticks(d, List.of(open), List.of(left), 200);
    d = finish(detail(d), 200);

    remove(d, 204);

    assertEquals("cleared", state(was));
    assertEquals("cleared", state(left));
    assertEquals("uncleared", state(open));
    assertEquals(3, count("txn"));
    assertEquals(0, count("statement"));
    assertEquals(0, get(list(chq), 200).get("reconciledBalanceCents").asLong());
  }

  @Test
  void onlyTheLatestFinishedStatementCanBeUndone() throws Exception {
    JsonNode first = finish(start(chq, input("2024-11-30", 0, 0)), 200);
    JsonNode second = finish(start(chq, input(END, 0, 0)), 200);

    assertError(
        send("DELETE", path(uid(first), "", version(first)), null, 409),
        "STATEMENT_NOT_LATEST",
        null);
    remove(second, 204);
    remove(detail(first), 204);
    assertEquals(0, count("statement"));
  }

  @Test
  void anUnfinishedLaterStatementDoesNotStopAnUndo() throws Exception {
    JsonNode first = finish(start(chq, input("2024-11-30", 0, 0)), 200);
    start(chq, input(END, 0, 0));

    remove(detail(first), 204);

    assertEquals(1, count("statement"));
  }

  @Test
  void undoKeepsAnEnteredTransactionNowTickedForAnotherStatement() throws Exception {
    JsonNode first = start(chq, withFeeAndInterest(45));
    String fee = entryUid(first, "fee");
    String interest = entryUid(first, "interest");
    ticks(first, List.of(), List.of(fee), 200);
    first = finish(detail(first), 200);
    JsonNode second = start(chq, input("2025-01-31", 45, -255));
    ticks(second, List.of(fee), List.of(), 200);

    remove(detail(first), 204);

    assertTrue(exists(fee));
    assertEquals(uid(second), on(fee));
    assertFalse(exists(interest));
  }

  // ---- change messages and OpenAPI -------------------------------------------------------------

  private void connect() throws Exception {
    WebSocket ws =
        http.newWebSocketBuilder()
            .buildAsync(
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                new WebSocket.Listener() {
                  private final StringBuilder partial = new StringBuilder();

                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                    partial.append(data);
                    if (last) {
                      messages.add(partial.toString());
                      partial.setLength(0);
                    }
                    w.request(1);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS);
    sockets.add(ws);
    await(() -> !messages.isEmpty());
  }

  private void await(BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for a message: " + messages);
      }
      Thread.sleep(10);
    }
  }

  private List<JsonNode> changes() {
    List<JsonNode> out = new ArrayList<>();
    for (String m : messages) {
      assertFalse(m.contains("CANARY"), "a message must not contain a canary");
      try {
        JsonNode n = json.readTree(m);
        if ("change".equals(n.get("type").asText())) {
          out.add(n);
        }
      } catch (JsonProcessingException e) {
        throw new AssertionError("bad message", e);
      }
    }
    return out;
  }

  /** Waits for the n-th change message and checks it. */
  private void awaitChange(int n, JsonNode d, String action) throws Exception {
    await(() -> changes().size() >= n);
    JsonNode expected =
        json.createObjectNode()
            .put("type", "change")
            .put("entity", "statement")
            .put("uid", uid(d))
            .put("action", action);
    assertEquals(expected, changes().get(n - 1));
  }

  @Test
  void everyWriteTellsOtherWindows() throws Exception {
    String a = uncleared(5);
    connect();

    JsonNode d = start(0, 7);
    awaitChange(1, d, "created");
    d = update(d, input(END, 0, 8), 200);
    awaitChange(2, d, "updated");
    ticks(d, List.of(a), List.of(), 200);
    awaitChange(3, d, "updated");
    d = adjust(detail(d), cat, 200);
    awaitChange(4, d, "updated");
    d = finish(d, 200);
    awaitChange(5, d, "updated");
    remove(d, 204);
    awaitChange(6, d, "deleted");
  }

  @Test
  void refusedAndUnchangingRequestsSendNoMessage() throws Exception {
    String a = cleared(5);
    JsonNode d = start(0, 5);
    connect();

    ticks(d, List.of(a), List.of(), 200);
    update(d, input(END, 0, 5), 200);
    adjust(d, cat, 200);
    ticks(d, List.of(Uid.next()), List.of(), 400);
    JsonNode other = start(sav, input(END, 0, 0));

    awaitChange(1, other, "created");
  }

  @Test
  void theOpenApiDescriptionListsEveryStatementPathAndMethod() throws Exception {
    JsonNode paths = get("/api/openapi.json", 200).get("paths");

    Map<String, List<String>> expected =
        Map.of(
            "/api/accounts/{uid}/statements", List.of("get", "post"),
            "/api/statements/{uid}", List.of("get", "put", "delete"),
            "/api/statements/{uid}/ticks", List.of("post"),
            "/api/statements/{uid}/adjustment", List.of("post"),
            "/api/statements/{uid}/auto-balance", List.of("post"),
            "/api/statements/{uid}/finish", List.of("post"));
    for (Map.Entry<String, List<String>> e : expected.entrySet()) {
      assertNotNull(paths.get(e.getKey()), e.getKey());
      for (String method : e.getValue()) {
        assertNotNull(paths.get(e.getKey()).get(method), method + " " + e.getKey());
      }
    }
  }
}
