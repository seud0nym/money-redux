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
 * Auto-balancing a statement (issue #535, decision D22): POST /api/statements/{uid}/auto-balance.
 * The statement date is 2024-12-31, so the 7 days start on 2024-12-24. Synthetic data, canary
 * strings.
 */
class StatementAutoBalanceApiTest extends ScheduleApiTestBase {

  private static final String END = "2024-12-31";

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

  private String uncleared(String date, long cents) throws SQLException {
    return seed(chq, date, cents, "uncleared");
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

  // ---- HTTP ------------------------------------------------------------------------------------

  private JsonNode send(String method, String path, Object body, int status) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("Content-Type", "application/json")
            .method(
                method,
                body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
    HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), method + " " + path + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    if (status < 400) {
      assertEquals(0, count("v_chk_statement_links"), "statement links after " + path);
    }
    return json.readTree(r.body());
  }

  private static String path(String uid, String action, Object version) {
    return "/api/statements/" + uid + action + "?version=" + version;
  }

  private ObjectNode input(long opening, long closing) {
    return json.createObjectNode()
        .put("statementOn", END)
        .put("openingBalanceCents", opening)
        .put("closingBalanceCents", closing)
        .put("currencyCode", "AUD");
  }

  private ObjectNode entry(long cents, String date) {
    return json.createObjectNode()
        .put("amountCents", cents)
        .put("postedOn", date)
        .put("categoryUid", cat);
  }

  private JsonNode start(String accountUid, ObjectNode in) throws Exception {
    return send("POST", "/api/accounts/" + accountUid + "/statements", in, 201);
  }

  private JsonNode start(long opening, long closing) throws Exception {
    return start(chq, input(opening, closing));
  }

  private JsonNode detail(JsonNode d) throws Exception {
    return get("/api/statements/" + uid(d), 200);
  }

  /** Ticks and unticks, and returns the statement as it is then. */
  private JsonNode ticks(JsonNode d, List<String> tick, List<String> untick) throws Exception {
    ObjectNode body = json.createObjectNode();
    ArrayNode t = body.putArray("tick");
    tick.forEach(t::add);
    ArrayNode u = body.putArray("untick");
    untick.forEach(u::add);
    send("POST", path(uid(d), "/ticks", version(d)), body, 200);
    return detail(d);
  }

  private JsonNode autoBalance(JsonNode d, int status) throws Exception {
    return send("POST", path(uid(d), "/auto-balance", version(d)), null, status);
  }

  private JsonNode autoBalance(JsonNode d) throws Exception {
    return autoBalance(d, 200);
  }

  // ---- reading answers -------------------------------------------------------------------------

  private static String uid(JsonNode d) {
    return d.get("statement").get("uid").asText();
  }

  private static long version(JsonNode d) {
    return d.get("statement").get("version").asLong();
  }

  private static long difference(JsonNode d) {
    return d.get("statement").get("differenceCents").asLong();
  }

  private static Map<String, Boolean> listed(JsonNode d) {
    Map<String, Boolean> out = new LinkedHashMap<>();
    for (JsonNode row : d.get("transactions")) {
      out.put(row.get("transaction").get("uid").asText(), row.get("ticked").asBoolean());
    }
    return out;
  }

  private static List<List<String>> answers(JsonNode r) {
    List<List<String>> out = new ArrayList<>();
    for (JsonNode answer : r.get("answers")) {
      List<String> leftOut = new ArrayList<>();
      answer.get("leftOut").forEach(u -> leftOut.add(u.asText()));
      out.add(leftOut);
    }
    return out;
  }

  private static void assertOutcome(JsonNode r, String outcome, List<List<String>> expected) {
    assertEquals(outcome, r.get("outcome").asText(), r.get("answers").toString());
    assertTrue(r.get("complete").asBoolean());
    assertEquals(expected, answers(r));
  }

  private static void assertTicked(JsonNode r, List<String> leftOut) {
    assertOutcome(r, "ticked", List.of(leftOut));
    assertEquals(0, difference(r.get("detail")));
  }

  private static void assertError(JsonNode e, String code, String field) {
    assertEquals(code, e.get("code").asText(), e.toString());
    if (field != null) {
      assertEquals(field, e.get("params").get("field").asText(), e.toString());
    }
  }

  // ---- everything up to the date ---------------------------------------------------------------

  @Test
  void everythingUpToTheStatementDateIsTicked() throws Exception {
    String old = uncleared("2024-11-02", 100);
    String onDate = uncleared(END, 20);
    String after = uncleared("2025-01-01", 3);
    JsonNode d = start(0, 120);

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of());
    assertEquals(Map.of(old, true, onDate, true, after, false), listed(r.get("detail")));
    assertEquals("cleared", state(old));
    assertEquals(uid(d), on(onDate));
    assertEquals("uncleared", state(after));
    assertNotEquals(version(d), version(r.get("detail")));
    assertEquals(detail(d), r.get("detail"));
  }

  @Test
  void aTickDatedAfterTheStatementDateIsRemoved() throws Exception {
    String mine = uncleared("2024-12-30", 100);
    String after = uncleared("2025-01-01", 3);
    JsonNode d = ticks(start(0, 100), List.of(after), List.of());

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of());
    assertEquals(Map.of(mine, true, after, false), listed(r.get("detail")));
    assertEquals("uncleared", state(after));
    assertEquals(null, on(after));
  }

  // ---- the cut-off and the fewest --------------------------------------------------------------

  @Test
  void anEarlierCutOffLeavesOutTheLastTransactions() throws Exception {
    String a = uncleared("2024-12-20", 100);
    String b = uncleared("2024-12-28", 30);
    String c = uncleared("2024-12-28", 5);
    String e = uncleared("2024-12-30", 7);
    JsonNode d = start(0, 130);

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of(c, e));
    assertEquals(Map.of(a, true, b, true, c, false, e, false), listed(r.get("detail")));
    assertEquals("uncleared", state(c));
    assertEquals(null, on(e));
  }

  @Test
  void theFewestTransactionsAreLeftOut() throws Exception {
    String a = uncleared("2024-12-26", 40);
    String b = uncleared("2024-12-28", 7);
    String c = uncleared("2024-12-30", 3);
    JsonNode d = start(0, 10);

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of(a));
    assertEquals(Map.of(a, false, b, true, c, true), listed(r.get("detail")));
  }

  @Test
  void aClearedTransactionLeftOutBecomesUnclearedUntilTheStatementIsDiscarded() throws Exception {
    String kept = uncleared("2024-12-20", 100);
    String was = seed(chq, "2024-12-30", 7, "cleared");
    JsonNode d = start(0, 100);
    assertEquals(uid(d), on(was));

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of(was));
    assertEquals("uncleared", state(was));
    assertEquals(null, on(was));
    assertEquals("cleared", state(kept));
    send("DELETE", path(uid(d), "", version(r.get("detail"))), null, 204);
    assertEquals("cleared", state(was));
    assertEquals("uncleared", state(kept));
  }

  @Test
  void aTransactionSevenDaysBeforeCanBeLeftOut() throws Exception {
    String a = uncleared("2024-12-24", 40);
    uncleared("2024-12-30", 7);

    assertTicked(autoBalance(start(0, 7)), List.of(a));
  }

  @Test
  void aTransactionEightDaysBeforeIsNeverLeftOut() throws Exception {
    uncleared("2024-12-23", 40);
    uncleared("2024-12-30", 7);

    assertOutcome(autoBalance(start(0, 7)), "none", List.of());
  }

  // ---- what the statement entered --------------------------------------------------------------

  @Test
  void aFeeDatedAfterTheStatementDateStaysTickedAndCounted() throws Exception {
    uncleared("2024-12-20", 1_000);
    ObjectNode in = input(0, 700);
    in.set("fee", entry(-300, "2025-01-03"));
    JsonNode d = start(chq, in);

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of());
    assertTrue(r.get("detail").get("fee").get("ticked").asBoolean());
  }

  @Test
  void anUntickedInterestIsTickedAgain() throws Exception {
    uncleared("2024-12-20", 1_000);
    ObjectNode in = input(0, 1_045);
    in.set("interest", entry(45, "2025-01-02"));
    JsonNode d = start(chq, in);
    String interest = d.get("interest").get("transactionUid").asText();
    d = ticks(d, List.of(), List.of(interest));

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of());
    assertTrue(r.get("detail").get("interest").get("ticked").asBoolean());
    assertEquals("cleared", state(interest));
  }

  @Test
  void aFeeIsNeverLeftOut() throws Exception {
    uncleared("2024-12-20", 1_000);
    ObjectNode in = input(0, 1_000);
    in.set("fee", entry(-300, "2024-12-30"));

    assertOutcome(autoBalance(start(chq, in)), "none", List.of());
  }

  @Test
  void theAdjustmentCanBeLeftOutLikeAnyOtherTransaction() throws Exception {
    JsonNode d = start(0, 50);
    ObjectNode body = json.createObjectNode().put("categoryUid", cat);
    d = send("POST", path(uid(d), "/adjustment", version(d)), body, 200);
    String adjustment = d.get("adjustment").get("transactionUid").asText();
    uncleared("2024-12-20", 50);

    JsonNode r = autoBalance(detail(d));

    assertTicked(r, List.of(adjustment));
    assertEquals("uncleared", state(adjustment));
  }

  // ---- several answers, none -------------------------------------------------------------------

  @Test
  void severalAnswersAreOfferedAndNothingIsTicked() throws Exception {
    String a = uncleared("2024-12-26", 40);
    uncleared("2024-12-27", 1);
    String c = uncleared("2024-12-28", 40);
    String e = uncleared("2024-12-29", 2);
    JsonNode d = ticks(start(0, 43), List.of(e), List.of());

    JsonNode r = autoBalance(d);

    assertOutcome(r, "choose", List.of(List.of(c), List.of(a)));
    assertEquals(d, r.get("detail"));
    assertEquals(d, detail(d));
  }

  @Test
  void tickingAllButOneAnswerThenBalancesTheStatement() throws Exception {
    String a = uncleared("2024-12-26", 40);
    String b = uncleared("2024-12-27", 1);
    String c = uncleared("2024-12-28", 40);
    String e = uncleared("2024-12-29", 2);
    JsonNode d = start(0, 43);
    List<String> leftOut = answers(autoBalance(d)).get(1);
    assertEquals(List.of(a), leftOut);

    d = ticks(d, List.of(b, c, e), leftOut);

    assertEquals(0, difference(d));
    JsonNode done = send("POST", path(uid(d), "/finish", version(d)), null, 200);
    assertEquals("done", done.get("statement").get("status").asText());
  }

  @Test
  void noAnswerChangesNothing() throws Exception {
    String a = seed(chq, "2024-12-30", 40, "cleared");
    String after = uncleared("2025-01-02", 3);
    JsonNode d = ticks(start(0, 999), List.of(after), List.of());
    long before = revision(a);

    JsonNode r = autoBalance(d);

    assertOutcome(r, "none", List.of());
    assertEquals(d, r.get("detail"));
    assertEquals(d, detail(d));
    assertEquals(before, revision(a));
    assertEquals(uid(d), on(after));
  }

  // ---- what is considered ----------------------------------------------------------------------

  @Test
  void voidReconciledAndOtherStatementsTransactionsAreIgnored() throws Exception {
    String mine = uncleared("2024-12-28", 100);
    String voided = uncleared("2024-12-29", 20);
    exec("update txn set is_void = 1 where uid = ?", voided);
    String reconciled = seed(chq, "2024-12-29", 300, "reconciled");
    String theirs = uncleared("2024-12-30", 4_000);
    String other = Uid.next();
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status) values (?, ?, '2024-10-31', 0, 0, 'done')",
        other,
        id("account", chq));
    JsonNode d = start(0, 100);
    exec(
        "update txn set statement_id = ?, cleared_state = 'cleared' where uid = ?",
        id("statement", other),
        theirs);
    exec("update statement set status = 'open' where uid = ?", other);

    JsonNode r = autoBalance(detail(d));

    assertTicked(r, List.of());
    assertEquals(Map.of(mine, true), listed(r.get("detail")));
    assertEquals(other, on(theirs));
    assertEquals(null, on(voided));
    assertEquals("reconciled", state(reconciled));
  }

  @Test
  void aTransferIsTickedOnThisAccountsSideOnly() throws Exception {
    String out = uncleared("2024-12-28", -900);
    String in = seed(sav, "2024-12-28", 900, "uncleared");
    link(out, in);
    long other = revision(in);

    assertTicked(autoBalance(start(0, -900)), List.of());

    assertEquals("cleared", state(out));
    assertEquals("uncleared", state(in));
    assertEquals(null, on(in));
    assertEquals(other, revision(in));
  }

  @Test
  void aCardStatementBalancesWithTheLedgersSign() throws Exception {
    seed(card, "2024-11-30", -50_000, "reconciled");
    seed(card, "2024-12-20", -2_599, "uncleared");
    seed(card, "2024-12-27", 1_000, "uncleared");
    String last = seed(card, "2024-12-30", -1_201, "uncleared");

    assertTicked(autoBalance(start(card, input(-50_000, -51_599))), List.of(last));
  }

  @Test
  void aBusyWeekOfAFewHundredTransactionsIsSearched() throws Exception {
    conn.setAutoCommit(false);
    String odd = null;
    long total = 0;
    for (int i = 1; i <= 300; i++) {
      uncleared("2024-12-27", 1_000L * i);
      total += 1_000L * i;
      if (i == 150) {
        odd = uncleared("2024-12-27", 7);
      }
    }
    conn.commit();
    conn.setAutoCommit(true);

    JsonNode d = start(0, total + 1);
    assertOutcome(autoBalance(d), "none", List.of());
    d = send("PUT", path(uid(d), "", version(d)), input(0, total), 200);

    assertTicked(autoBalance(d), List.of(odd));
  }

  @Test
  void theOnlyAnswerOfASearchCutShortIsOfferedNotTicked() throws Exception {
    // More pairs than the search tries; the three to leave out are among the first it does try.
    conn.setAutoCommit(false);
    String a = uncleared("2024-12-27", 1);
    String b = uncleared("2024-12-27", 10);
    for (int i = 0; i < 3_300; i++) {
      uncleared("2024-12-28", 1_000);
    }
    String c = uncleared("2024-12-29", 100);
    conn.commit();
    conn.setAutoCommit(true);
    JsonNode d = start(0, 3_300_000);

    JsonNode r = autoBalance(d);

    assertEquals("choose", r.get("outcome").asText());
    assertFalse(r.get("complete").asBoolean());
    assertEquals(List.of(List.of(a, b, c)), answers(r));
    assertEquals(version(d), version(r.get("detail")));
    assertEquals("uncleared", state(a));
  }

  // ---- what it never does, and refusals --------------------------------------------------------

  @Test
  void theStatementIsNotFinished() throws Exception {
    String a = uncleared("2024-12-28", 100);

    JsonNode r = autoBalance(start(0, 100));

    assertEquals("open", r.get("detail").get("statement").get("status").asText());
    assertEquals("cleared", state(a));
  }

  @Test
  void anAlreadyBalancedStatementKeepsItsVersion() throws Exception {
    seed(chq, "2024-12-28", 100, "cleared");
    JsonNode d = start(0, 100);

    JsonNode r = autoBalance(d);

    assertTicked(r, List.of());
    assertEquals(d, r.get("detail"));
  }

  @Test
  void anOldVersionIsStaleAndNothingIsTicked() throws Exception {
    String a = uncleared("2024-12-28", 100);
    JsonNode old = start(0, 100);
    send("PUT", path(uid(old), "", version(old)), input(0, 101), 200);

    assertError(autoBalance(old, 409), "STALE", null);

    assertEquals("uncleared", state(a));
  }

  @Test
  void aFinishedStatementIsRefused() throws Exception {
    JsonNode d = start(0, 0);
    d = send("POST", path(uid(d), "/finish", version(d)), null, 200);

    assertError(autoBalance(d, 409), "STATEMENT_FINISHED", null);
  }

  @Test
  void anUnknownStatementIsNotFound() throws Exception {
    JsonNode e = send("POST", path(Uid.next(), "/auto-balance", 1), null, 404);

    assertError(e, "NOT_FOUND", null);
  }

  @Test
  void theVersionIsRequired() throws Exception {
    JsonNode d = start(0, 0);

    JsonNode e = send("POST", "/api/statements/" + uid(d) + "/auto-balance", null, 400);

    assertError(e, "BAD_REQUEST", "version");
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

  private JsonNode change(JsonNode d, String action) {
    return json.createObjectNode()
        .put("type", "change")
        .put("entity", "statement")
        .put("uid", uid(d))
        .put("action", action);
  }

  @Test
  void tickingTellsOtherWindows() throws Exception {
    uncleared("2024-12-28", 100);
    JsonNode d = start(0, 100);
    connect();

    autoBalance(d);

    await(() -> !changes().isEmpty());
    assertEquals(change(d, "updated"), changes().get(0));
  }

  @Test
  void choosingNoneAndUnchangingRunsSendNoMessage() throws Exception {
    seed(chq, "2024-12-26", 40, "uncleared");
    seed(chq, "2024-12-27", 1, "uncleared");
    seed(chq, "2024-12-28", 40, "uncleared");
    seed(chq, "2024-12-29", 2, "uncleared");
    JsonNode choose = start(0, 43);
    seed(sav, "2024-12-28", 5, "cleared");
    JsonNode unchanged = start(sav, input(0, 5));
    JsonNode none = start(card, input(0, 999));
    connect();

    assertEquals("choose", autoBalance(choose).get("outcome").asText());
    assertEquals("ticked", autoBalance(unchanged).get("outcome").asText());
    assertEquals("none", autoBalance(none).get("outcome").asText());
    send("DELETE", path(uid(none), "", version(none)), null, 204);

    await(() -> !changes().isEmpty());
    assertEquals(change(none, "deleted"), changes().get(0));
  }

  @Test
  void theOpenApiDescriptionListsAutoBalance() throws Exception {
    JsonNode paths = get("/api/openapi.json", 200).get("paths");

    JsonNode path = paths.get("/api/statements/{uid}/auto-balance");

    assertNotNull(path);
    assertNotNull(path.get("post"));
  }
}
