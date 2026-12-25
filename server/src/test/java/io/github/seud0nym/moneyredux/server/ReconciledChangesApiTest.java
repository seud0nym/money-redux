package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Changing a reconciled transaction (issue #532, decision D22): the question ({@code
 * TXN_RECONCILED}, {@code confirmReconciled}) and the statements it makes unfinished. Synthetic
 * data, canary strings.
 */
class ReconciledChangesApiTest extends ScheduleApiTestBase {

  private static final String SEP = "2024-10-31";
  private static final String NOV = "2024-11-30";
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

  /** Starts and finishes a statement, which ticks what is cleared up to its date. */
  private JsonNode reconcile(String accountUid, String on, long opening, long closing)
      throws Exception {
    return finish(start(accountUid, input(on, opening, closing)), 200);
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

  private long amount(String txnUid) throws SQLException {
    return queryLong("select amount_cents from txn where uid = ?", txnUid);
  }

  private long revision(String txnUid) throws SQLException {
    return queryLong("select revision from txn where uid = ?", txnUid);
  }

  private boolean exists(String txnUid) throws SQLException {
    return queryLong("select count(*) from txn where uid = ?", txnUid) == 1;
  }

  /** Everything a refused request must leave as it was. */
  private String snapshot() throws SQLException {
    return queryString(
        "select (select group_concat(concat_ws('|', uid, account_id, posted_on, amount_cents,"
            + " cleared_state, is_void, statement_id, revision), ';' order by id) from txn)"
            + " || (select group_concat(concat_ws('|', uid, txn_id, amount_cents, category_id,"
            + " transfer_split_id), ';' order by id) from txn_split)"
            + " || coalesce((select group_concat(concat_ws('|', uid, status, finished_at_ms),"
            + " ';' order by id) from statement), '')");
  }

  // ---- HTTP ------------------------------------------------------------------------------------

  private JsonNode send(String method, String path, Object body, int status) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .header("Content-Type", "application/json")
                .method(
                    method,
                    body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), method + " " + path + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    if (status < 400) {
      assertEquals(0, count("v_chk_statement_links"), "statement links after " + path);
      assertEquals(0, count("v_chk_split_totals"), "split totals after " + path);
    }
    return json.readTree(r.body());
  }

  /**
   * Sends a write that may confirm. For one expected to succeed, {@code confirm} is how many
   * transactions the question must be about: the write is sent without an answer first, and then
   * with the one the question gives. Otherwise it is sent as it is.
   */
  private JsonNode ask(String method, String path, ObjectNode body, Object confirm, int status)
      throws Exception {
    Object answer = confirm;
    if (confirm != null && status < 400) {
      JsonNode asked = send(method, path, body, 409);
      assertEquals(confirm.toString(), asked.get("params").get("count").asText());
      answer = answerTo(asked);
    }
    return send(
        method, path + (answer == null ? "" : "&confirmReconciled=" + answer), body, status);
  }

  private static long answerTo(JsonNode asked) {
    return Long.parseLong(asked.get("params").get("confirm").asText());
  }

  private JsonNode put(String txnUid, ObjectNode in, Object confirm, int status) throws Exception {
    String path = "/api/transactions/" + txnUid + "?version=" + revision(txnUid);
    return ask("PUT", path, in, confirm, status);
  }

  private JsonNode delete(String txnUid, Object confirm, int status) throws Exception {
    String path = "/api/transactions/" + txnUid + "?version=" + revision(txnUid);
    return ask("DELETE", path, null, confirm, status);
  }

  private JsonNode remove(JsonNode statement, Object confirm, int status) throws Exception {
    JsonNode s = statement.get("statement");
    String path = "/api/statements/" + uid(statement) + "?version=" + s.get("version").asLong();
    return ask("DELETE", path, null, confirm, status);
  }

  /** A {@code PUT} body that changes nothing. */
  private ObjectNode asRead(String txnUid) throws Exception {
    JsonNode t = get("/api/transactions/" + txnUid, 200);
    ObjectNode in = json.createObjectNode().put("currencyCode", "AUD");
    copy(t, in, "postedOn", "amountCents", "clearedState", "voided", "payeeUid", "memo", "number");
    ArrayNode splits = in.putArray("splits");
    for (JsonNode s : t.get("splits")) {
      copy(
          s, splits.addObject(), "uid", "amountCents", "categoryUid", "memo", "transferAccountUid");
    }
    return in;
  }

  private static void copy(JsonNode from, ObjectNode to, String... fields) {
    for (String f : fields) {
      if (!isNull(from, f)) {
        to.set(f, from.get(f));
      }
    }
  }

  private static ObjectNode line(ObjectNode body, int i) {
    return (ObjectNode) body.get("splits").get(i);
  }

  /** {@link #asRead} with a new amount for a transaction of one line. */
  private ObjectNode withAmount(String txnUid, long cents) throws Exception {
    ObjectNode in = asRead(txnUid).put("amountCents", cents);
    line(in, 0).put("amountCents", cents);
    return in;
  }

  private ObjectNode change(String txnUid, Consumer<ObjectNode> edit) throws Exception {
    ObjectNode in = asRead(txnUid);
    edit.accept(in);
    return in;
  }

  private ObjectNode input(String statementOn, long opening, long closing) {
    return json.createObjectNode()
        .put("statementOn", statementOn)
        .put("openingBalanceCents", opening)
        .put("closingBalanceCents", closing)
        .put("currencyCode", "AUD");
  }

  private JsonNode start(String accountUid, ObjectNode in) throws Exception {
    return send("POST", list(accountUid), in, 201);
  }

  private JsonNode finish(JsonNode d, int status) throws Exception {
    long version = d.get("statement").get("version").asLong();
    String path = "/api/statements/" + uid(d) + "/finish?version=" + version;
    return send("POST", path, null, status);
  }

  private static String list(String accountUid) {
    return "/api/accounts/" + accountUid + "/statements";
  }

  private JsonNode detail(JsonNode d) throws Exception {
    return get("/api/statements/" + uid(d), 200);
  }

  // ---- reading answers -------------------------------------------------------------------------

  private static String uid(JsonNode d) {
    return d.get("statement").get("uid").asText();
  }

  private static Map<String, Boolean> listed(JsonNode d) {
    Map<String, Boolean> out = new LinkedHashMap<>();
    for (JsonNode row : d.get("transactions")) {
      out.put(row.get("transaction").get("uid").asText(), row.get("ticked").asBoolean());
    }
    return out;
  }

  private static void assertError(JsonNode e, String code, String field) {
    assertEquals(code, e.get("code").asText(), e.toString());
    if (field != null) {
      assertEquals(field, e.get("params").get("field").asText(), e.toString());
    }
  }

  /** The question: exactly these params, so no amount and no name. */
  private void assertAsks(
      JsonNode e, int count, int withoutStatement, String statementOn, String accounts) {
    assertEquals("TXN_RECONCILED", e.get("code").asText(), e.toString());
    ObjectNode params =
        json.createObjectNode()
            .put("count", Integer.toString(count))
            .put("withoutStatement", Integer.toString(withoutStatement));
    if (statementOn != null) {
      params.put("statementOn", statementOn).put("accountUid", accounts);
    }
    ObjectNode given = e.get("params").deepCopy();
    assertTrue(given.remove("confirm").asText().matches("[0-9]{1,16}"), e.toString());
    assertEquals(params, given);
  }

  private void assertUnfinished(JsonNode statement, long difference) throws Exception {
    JsonNode s = detail(statement).get("statement");
    assertEquals("open", s.get("status").asText());
    assertTrue(isNull(s, "finishedAtMs"));
    assertEquals(difference, s.get("differenceCents").asLong());
  }

  private void assertStillFinished(JsonNode statement) throws Exception {
    assertEquals("done", detail(statement).get("statement").get("status").asText());
  }

  // ---- asking ----------------------------------------------------------------------------------

  @Test
  void changingTheAmountVoidingDeletingOrUnreconcilingAsksAndWritesNothing() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    reconcile(chq, END, 0, -700);
    String before = snapshot();

    assertAsks(put(t, withAmount(t, -701), null, 409), 1, 0, END, chq);
    assertAsks(put(t, asRead(t).put("voided", true), null, 409), 1, 0, END, chq);
    assertAsks(put(t, asRead(t).put("clearedState", "cleared"), null, 409), 1, 0, END, chq);
    assertAsks(put(t, asRead(t).put("clearedState", "uncleared"), null, 409), 1, 0, END, chq);
    assertAsks(delete(t, null, 409), 1, 0, END, chq);

    assertEquals(before, snapshot());
  }

  @Test
  void unvoidingAReconciledTransactionAsks() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "reconciled");
    exec("update txn set is_void = 1 where uid = ?", t);
    String before = snapshot();

    assertAsks(put(t, asRead(t).put("voided", false), null, 409), 1, 1, null, null);

    assertEquals(before, snapshot());
  }

  @Test
  void confirmingAnotherNumberAsksAgainAndWritesNothing() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    reconcile(chq, END, 0, -700);
    String before = snapshot();

    for (int wrong : new int[] {0, 2}) {
      assertAsks(put(t, withAmount(t, -701), wrong, 409), 1, 0, END, chq);
      assertAsks(delete(t, wrong, 409), 1, 0, END, chq);
    }

    assertEquals(before, snapshot());
  }

  @Test
  void aConfirmationThatIsNotAWholeNumberIsABadRequest() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    JsonNode d = reconcile(chq, END, 0, -700);
    String before = snapshot();

    for (String bad : List.of("x", "1.5", "")) {
      String field = "confirmReconciled";
      assertError(put(t, asRead(t), bad, 400), "BAD_REQUEST", field);
      assertError(delete(t, bad, 400), "BAD_REQUEST", field);
      assertError(remove(d, bad, 400), "BAD_REQUEST", field);
    }

    assertEquals(before, snapshot());
  }

  // ---- confirmed -------------------------------------------------------------------------------

  @Test
  void aConfirmedAmountChangeMakesTheStatementUnfinishedWithEverythingStillTicked()
      throws Exception {
    String changed = seed(chq, "2024-12-15", -700, "cleared");
    String other = seed(chq, "2024-12-16", 1_000, "cleared");
    JsonNode d = reconcile(chq, END, 0, 300);

    JsonNode out = put(changed, withAmount(changed, -750), 1, 200);

    assertEquals("cleared", out.get("clearedState").asText());
    assertEquals(-750, amount(changed));
    assertUnfinished(d, 50);
    assertEquals(Map.of(changed, true, other, true), listed(detail(d)));
    assertEquals("cleared", state(other));
    assertEquals(uid(d), on(changed));
    assertEquals(uid(d), on(other));

    // No longer reconciled, so it goes back without a question and the statement can be finished.
    put(changed, withAmount(changed, -700), null, 200);
    finish(detail(d), 200);
    assertEquals("reconciled", state(changed));
    assertEquals("reconciled", state(other));
  }

  @Test
  void aConfirmedVoidIsNoLongerCounted() throws Exception {
    String voided = seed(chq, "2024-12-15", -700, "cleared");
    seed(chq, "2024-12-16", 1_000, "cleared");
    JsonNode d = reconcile(chq, END, 0, 300);

    put(voided, asRead(voided).put("voided", true), 1, 200);

    assertUnfinished(d, -700);
    assertEquals(1, detail(d).get("statement").get("tickedCount").asLong());
  }

  @Test
  void aConfirmedDeleteLeavesTheOthersClearedAndTicked() throws Exception {
    String gone = seed(chq, "2024-12-15", -700, "cleared");
    String other = seed(chq, "2024-12-16", 1_000, "cleared");
    JsonNode d = reconcile(chq, END, 0, 300);

    delete(gone, 1, 204);

    assertFalse(exists(gone));
    assertUnfinished(d, -700);
    assertEquals(Map.of(other, true), listed(detail(d)));
    assertEquals("cleared", state(other));
  }

  @Test
  void aConfirmedUnclearedTakesTheTransactionOffTheStatement() throws Exception {
    String off = seed(chq, "2024-12-15", -700, "cleared");
    String other = seed(chq, "2024-12-16", 1_000, "cleared");
    JsonNode d = reconcile(chq, END, 0, 300);

    put(off, asRead(off).put("clearedState", "uncleared"), 1, 200);

    assertEquals("uncleared", state(off));
    assertEquals(null, on(off));
    assertEquals("cleared", state(other));
    assertEquals(uid(d), on(other));
    assertUnfinished(d, -700);
  }

  @Test
  void aConfirmedClearedStaysTickedOnTheUnfinishedStatement() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    JsonNode d = reconcile(chq, END, 0, -700);

    put(t, asRead(t).put("clearedState", "cleared"), 1, 200);

    assertEquals("cleared", state(t));
    assertEquals(uid(d), on(t));
    assertUnfinished(d, 0);
  }

  @Test
  void laterFinishedStatementsAreUntouchedAndNotPartOfTheOpeningDifference() throws Exception {
    String early = seed(chq, "2024-10-15", 100, "cleared");
    JsonNode first = reconcile(chq, SEP, 0, 100);
    String late = seed(chq, "2024-11-15", 50, "cleared");
    JsonNode second = reconcile(chq, NOV, 100, 150);

    put(early, withAmount(early, 110), 1, 200);

    assertUnfinished(first, -10);
    assertStillFinished(second);
    assertEquals("reconciled", state(late));
    assertEquals(uid(second), on(late));
    assertEquals(0, detail(first).get("openingDifferenceCents").asLong());
  }

  @Test
  void aReconciledTransactionOnNoStatementAsksAndStaysReconciled() throws Exception {
    String money = seed(chq, "2024-09-15", -700, "reconciled");
    String mine = seed(chq, "2024-12-15", 100, "cleared");
    JsonNode d = reconcile(chq, END, -700, -600);
    String before = snapshot();
    assertAsks(put(money, withAmount(money, -701), null, 409), 1, 1, null, null);
    assertAsks(delete(money, null, 409), 1, 1, null, null);
    assertEquals(before, snapshot());

    put(money, withAmount(money, -701), 1, 200);

    assertEquals(-701, amount(money));
    assertEquals("reconciled", state(money));
    assertEquals(null, on(money));
    assertStillFinished(d);
    assertEquals("reconciled", state(mine));
  }

  // ---- no question -----------------------------------------------------------------------------

  @Test
  void payeeCategoryMemoNumberDateAndSplittingNeedNoQuestion() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    JsonNode d = reconcile(chq, END, 0, -700);
    String line = queryString("select uid from txn_split where txn_id = ?", id("txn", t));
    exec("insert into classification(uid, name) values (?, 'CANARY_GROUP')", Uid.next());
    exec(
        "insert into classification_value(uid, classification_id, name)"
            + " values (?, (select id from classification), 'CANARY_OTHER')",
        Uid.next());
    exec(
        "insert into split_classification(split_id, classification_id, value_id)"
            + " select ?, classification_id, id from classification_value",
        id("txn_split", line));
    ObjectNode in = asRead(t);
    in.put("payeeUid", payee("CANARY_POWER")).put("memo", "CANARY_OTHER");
    in.put("number", "CANARY_GROUP").put("postedOn", "2025-01-01");
    line(in, 0).put("amountCents", -600).put("categoryUid", cat);
    ((ArrayNode) in.get("splits")).addObject().put("amountCents", -100);

    JsonNode out = put(t, in, null, 200);

    assertEquals("reconciled", out.get("clearedState").asText());
    assertEquals(2, out.get("splits").size());
    assertEquals(uid(d), on(t));
    assertStillFinished(d);
    assertEquals(1, count("split_classification"));
  }

  @Test
  void leavingClearedStateOutKeepsAReconciledTransactionReconciled() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    JsonNode d = reconcile(chq, END, 0, -700);
    ObjectNode in = asRead(t).put("memo", "CANARY_OTHER");
    in.remove("clearedState");

    put(t, in, null, 200);

    assertEquals("reconciled", state(t));
    assertEquals(uid(d), on(t));
    assertStillFinished(d);
  }

  @Test
  void onlyFinishingAStatementSetsReconciled() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "cleared");
    ObjectNode in =
        json.createObjectNode()
            .put("postedOn", "2024-12-15")
            .put("amountCents", 5)
            .put("currencyCode", "AUD")
            .put("clearedState", "reconciled");
    in.putArray("splits").addObject().put("amountCents", 5);
    String before = snapshot();

    JsonNode post = send("POST", "/api/accounts/" + chq + "/transactions", in, 400);
    JsonNode update = put(t, asRead(t).put("clearedState", "reconciled"), null, 400);

    assertError(post, "BAD_REQUEST", "clearedState");
    assertError(update, "BAD_REQUEST", "clearedState");
    assertEquals(before, snapshot());
  }

  // ---- through a transfer's other side ---------------------------------------------------------

  @Test
  void changingTheOtherSidesAmountAsksAndMakesItsStatementUnfinished() throws Exception {
    String out = seed(chq, "2024-12-10", -900, "uncleared");
    String in = seed(sav, "2024-12-10", 900, "cleared");
    link(out, in);
    JsonNode d = reconcile(sav, END, 0, 900);
    String before = snapshot();
    assertAsks(put(out, withAmount(out, -950), null, 409), 1, 0, END, sav);
    assertEquals(before, snapshot());

    put(out, withAmount(out, -950), 1, 200);

    assertEquals(950, amount(in));
    assertEquals("cleared", state(in));
    assertEquals(uid(d), on(in));
    assertUnfinished(d, -50);
    assertEquals("uncleared", state(out));
  }

  @Test
  void removingOrVoidingAReconciledOtherSideAsks() throws Exception {
    String out = seed(chq, "2024-12-10", -900, "uncleared");
    String in = seed(sav, "2024-12-10", 900, "cleared");
    link(out, in);
    reconcile(sav, END, 0, 900);
    String before = snapshot();

    ObjectNode voided = asRead(out).put("voided", true);
    ObjectNode moved = change(out, b -> line(b, 0).put("transferAccountUid", card));
    ObjectNode categorised =
        change(out, b -> line(b, 0).put("categoryUid", cat).remove("transferAccountUid"));
    ObjectNode replaced = asRead(out);
    replaced.putArray("splits").addObject().put("amountCents", -900);
    for (ObjectNode body : List.of(voided, moved, categorised, replaced)) {
      assertAsks(put(out, body, null, 409), 1, 0, END, sav);
    }
    assertAsks(delete(out, null, 409), 1, 0, END, sav);

    assertEquals(before, snapshot());
  }

  @Test
  void movingATransferToAnotherAccountTakesTheReconciledSideOffItsStatement() throws Exception {
    String out = seed(chq, "2024-12-10", -900, "uncleared");
    String in = seed(sav, "2024-12-10", 900, "cleared");
    link(out, in);
    String stays = seed(sav, "2024-12-11", 40, "cleared");
    JsonNode d = reconcile(sav, END, 0, 940);

    JsonNode moved = put(out, change(out, b -> line(b, 0).put("transferAccountUid", card)), 1, 200);

    assertFalse(exists(in));
    assertUnfinished(d, 900);
    assertEquals(Map.of(stays, true), listed(detail(d)));
    assertEquals("cleared", state(stays));
    String now = moved.get("splits").get(0).get("transferTxnUid").asText();
    assertEquals("uncleared", state(now));
    assertEquals(null, on(now));
  }

  @Test
  void bothSidesReconciledAreBothNamedNamedSideFirstAndBothBecomeUnfinished() throws Exception {
    String out = seed(chq, "2024-11-10", -900, "cleared");
    String in = seed(sav, "2024-11-10", 900, "cleared");
    link(out, in);
    JsonNode savings = reconcile(sav, NOV, 0, 900);
    JsonNode cheque = reconcile(chq, END, 0, -900);
    String dates = END + "," + NOV;
    assertAsks(delete(out, null, 409), 2, 0, dates, chq + "," + sav);
    assertAsks(delete(out, 1, 409), 2, 0, dates, chq + "," + sav);

    delete(out, 2, 204);

    assertFalse(exists(out) || exists(in));
    assertUnfinished(cheque, -900);
    assertUnfinished(savings, 900);
  }

  @Test
  void transfersInSeveralLinesNameEachStatementOnceInLineOrder() throws Exception {
    ObjectNode body =
        json.createObjectNode()
            .put("postedOn", "2024-10-10")
            .put("amountCents", -600)
            .put("currencyCode", "AUD");
    ArrayNode splits = body.putArray("splits");
    splits.addObject().put("amountCents", -100).put("transferAccountUid", card);
    splits.addObject().put("amountCents", -200).put("transferAccountUid", sav);
    splits.addObject().put("amountCents", -300).put("transferAccountUid", sav);
    String t =
        send("POST", "/api/accounts/" + chq + "/transactions", body, 201).get("uid").asText();
    exec("update txn set cleared_state = 'cleared' where uid <> ?", t);
    reconcile(card, NOV, 0, 100);
    reconcile(sav, SEP, 0, 500);

    assertAsks(delete(t, null, 409), 3, 0, NOV + "," + SEP, card + "," + sav);
  }

  @Test
  void theCountIncludesThoseOnNoStatement() throws Exception {
    String out = seed(chq, "2024-12-10", -900, "reconciled");
    String in = seed(sav, "2024-12-10", 900, "cleared");
    link(out, in);
    reconcile(sav, END, 0, 900);

    assertAsks(delete(out, null, 409), 2, 1, END, sav);
  }

  // ---- with another unfinished statement -------------------------------------------------------

  @Test
  void twoStatementsAreUnfinishedAndTheEarlierIsOfferedFirst() throws Exception {
    String t = seed(chq, "2024-11-10", -700, "cleared");
    JsonNode first = reconcile(chq, NOV, 0, -700);
    JsonNode none = get(list(chq), 200);
    assertTrue(none.has("unfinishedUid") && none.get("unfinishedUid").isNull(), none.toString());
    JsonNode second = start(chq, input(END, -700, -700));
    assertEquals(uid(second), get(list(chq), 200).path("unfinishedUid").asText());

    put(t, withAmount(t, -750), 1, 200);

    assertUnfinished(first, 50);
    assertEquals("open", detail(second).get("statement").get("status").asText());
    assertEquals(uid(first), get(list(chq), 200).path("unfinishedUid").asText());
    JsonNode refused = send("POST", list(chq), input("2025-01-31", 0, 0), 409);
    assertError(refused, "STATEMENT_UNFINISHED", null);
  }

  // ---- the question changing -------------------------------------------------------------------

  @Test
  void anAnswerDoesNotCoverAnotherStatementThatTookThePlaceOfTheOneNamed() throws Exception {
    String out = seed(chq, "2024-11-10", -900, "uncleared");
    String in = seed(sav, "2024-11-10", 900, "cleared");
    link(out, in);
    JsonNode first = reconcile(sav, NOV, 0, 900);
    JsonNode asked = delete(out, null, 409);
    remove(first, null, 204);
    exec("update txn set cleared_state = 'cleared' where uid = ?", in);
    JsonNode second = reconcile(sav, END, 0, 900);
    String before = snapshot();

    JsonNode again = delete(out, answerTo(asked), 409);

    assertAsks(asked, 1, 0, NOV, sav);
    assertAsks(again, 1, 0, END, sav);
    assertEquals(before, snapshot());
    delete(out, 1, 204);
    assertUnfinished(second, 900);
  }

  @Test
  void anOtherSideMayChangeByMoreThanALongHolds() throws Exception {
    String out = seed(chq, "2024-11-10", -Long.MAX_VALUE, "uncleared");
    String in = seed(sav, "2024-11-10", Long.MAX_VALUE, "uncleared");
    link(out, in);

    put(out, withAmount(out, 2), null, 200);

    assertEquals(-2, queryLong("select amount_cents from txn where uid = ?", in));
  }

  // ---- removing a statement --------------------------------------------------------------------

  @Test
  void removingAStatementNeverAsksAboutItsOwnTransactions() throws Exception {
    String t = seed(chq, "2024-12-10", -900, "cleared");
    ObjectNode in = input(END, 0, -1_200);
    in.putObject("fee").put("amountCents", -300).put("postedOn", END);
    JsonNode d = finish(start(chq, in), 200);

    remove(d, null, 204);

    assertEquals("cleared", state(t));
    assertEquals(1, count("txn"));
  }

  @Test
  void removingAStatementAsksAboutEnteredTransfersReconciledInTheOtherAccount() throws Exception {
    ObjectNode in = input(END, 0, -255);
    in.putObject("fee").put("amountCents", -300).put("postedOn", "2024-11-20");
    in.putObject("interest").put("amountCents", 45).put("postedOn", "2024-11-21");
    JsonNode d = start(chq, in);
    for (String name : List.of("fee", "interest")) {
      String entered = d.get(name).get("transactionUid").asText();
      put(entered, change(entered, b -> line(b, 0).put("transferAccountUid", sav)), null, 200);
    }
    exec("update txn set cleared_state = 'cleared' where account_id = ?", id("account", sav));
    String stays = seed(sav, "2024-11-22", 40, "cleared");
    JsonNode savings = reconcile(sav, NOV, 0, 295);
    JsonNode cheque = finish(detail(d), 200);
    String before = snapshot();
    assertAsks(remove(cheque, null, 409), 2, 0, NOV, sav);
    assertAsks(remove(cheque, 1, 409), 2, 0, NOV, sav);
    assertEquals(before, snapshot());

    remove(cheque, 2, 204);

    assertEquals(1, count("statement"));
    assertUnfinished(savings, 255);
    assertEquals(Map.of(stays, true), listed(detail(savings)));
    assertEquals("cleared", state(stays));
  }

  // ---- what is refused first -------------------------------------------------------------------

  @Test
  void aStaleVersionWinsOverTheQuestion() throws Exception {
    String t = seed(chq, "2024-12-15", -700, "reconciled");
    String path = "/api/transactions/" + t + "?version=" + (revision(t) + 1);

    assertError(send("PUT", path, withAmount(t, -701), 409), "STALE", null);
    assertError(send("DELETE", path, null, 409), "STALE", null);
  }

  @Test
  void aTransferIntoALineOfASplitIsRefusedBeforeTheQuestion() throws Exception {
    String out = seed(chq, "2024-12-10", -300, "reconciled");
    String split = seed(sav, "2024-12-10", 500, "reconciled");
    exec("update txn_split set amount_cents = 300 where txn_id = ?", id("txn", split));
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents) values (?, ?, 1, 200)",
        Uid.next(),
        id("txn", split));
    link(out, split);

    assertError(delete(out, null, 409), "TRANSFER_IN_SPLIT", null);
    assertError(put(out, asRead(out).put("voided", true), null, 409), "TRANSFER_IN_SPLIT", null);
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

  private List<JsonNode> statementChanges() {
    List<JsonNode> out = new ArrayList<>();
    for (String m : messages) {
      assertFalse(m.contains("CANARY"), "a message must not contain a canary");
      try {
        JsonNode n = json.readTree(m);
        if ("change".equals(n.get("type").asText())
            && "statement".equals(n.get("entity").asText())) {
          out.add(n);
        }
      } catch (JsonProcessingException e) {
        throw new AssertionError("bad message", e);
      }
    }
    return out;
  }

  private JsonNode message(JsonNode statement, String action) {
    return json.createObjectNode()
        .put("type", "change")
        .put("entity", "statement")
        .put("uid", uid(statement))
        .put("action", action);
  }

  @Test
  void everyWindowIsToldOfEachStatementMadeUnfinishedAndNothingWhenRefused() throws Exception {
    String out = seed(chq, "2024-11-10", -900, "cleared");
    String in = seed(sav, "2024-11-10", 900, "cleared");
    link(out, in);
    JsonNode savings = reconcile(sav, NOV, 0, 900);
    JsonNode cheque = reconcile(chq, END, 0, -900);
    connect();

    delete(out, null, 409);
    delete(out, 2, 204);
    // A later message, so that all before it have arrived.
    JsonNode other = start(card, input(END, 0, 0));
    JsonNode created = message(other, "created");
    await(() -> statementChanges().contains(created));

    List<JsonNode> got = statementChanges();
    assertEquals(3, got.size(), got.toString());
    assertEquals(
        Set.of(message(cheque, "updated"), message(savings, "updated")),
        Set.copyOf(got.subList(0, 2)));
  }

  @Test
  void theOpenApiDescriptionListsTheConfirmationAsOptional() throws Exception {
    JsonNode paths = get("/api/openapi.json", 200).get("paths");

    for (List<String> op :
        List.of(
            List.of("/api/transactions/{uid}", "put"),
            List.of("/api/transactions/{uid}", "delete"),
            List.of("/api/statements/{uid}", "delete"))) {
      JsonNode found = null;
      for (JsonNode p : paths.get(op.get(0)).get(op.get(1)).get("parameters")) {
        if ("confirmReconciled".equals(p.get("name").asText())) {
          found = p;
        }
      }
      assertNotNull(found, op.toString());
      assertFalse(found.path("required").asBoolean(), op.toString());
    }
  }
}
