package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Moving a transaction to another account (issue #635, decisions D15 and D22): {@code POST
 * /api/transactions/{uid}/move}. Synthetic data, canary strings.
 */
class TxnMoveApiTest extends ScheduleApiTestBase {

  private static final String END = "2024-12-31";

  private String chq;
  private String sav;
  private String card;
  private String wallet;
  private final List<String> messages = new CopyOnWriteArrayList<>();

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
    wallet = account("CANARY_WALLET", "cash");
  }

  // ---- seeding ---------------------------------------------------------------------------------

  /** A transaction with one line. */
  private String seed(String accountUid, long cents, String state) throws SQLException {
    String uid = txn(accountUid, END, cents);
    exec("update txn set cleared_state = ?, memo = 'CANARY_MEMO' where uid = ?", state, uid);
    addLine(uid, 0, cents);
    return uid;
  }

  private void addLine(String txnUid, int lineNo, long cents) throws SQLException {
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, memo)"
            + " values (?, ?, ?, ?, 'CANARY_LINE')",
        Uid.next(),
        id("txn", txnUid),
        lineNo,
        cents);
  }

  /** Makes a line of each of two transactions the two sides of a transfer. */
  private void link(String a, int lineA, String b, int lineB) throws SQLException {
    String line =
        "(select id from txn_split where line_no = ?"
            + " and txn_id = (select id from txn where uid = ?))";
    String link = "update txn_split set transfer_split_id = " + line + " where id = " + line;
    conn.setAutoCommit(false);
    exec(link, lineB, b, lineA, a);
    exec(link, lineA, a, lineB, b);
    conn.commit();
    conn.setAutoCommit(true);
  }

  private String statement(String accountUid, String on, String status) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status, finished_at_ms) values (?, ?, ?, 0, 0, ?, ?)",
        uid,
        id("account", accountUid),
        on,
        status,
        "done".equals(status) ? 1 : null);
    return uid;
  }

  private void tick(String txnUid, String statementUid) throws SQLException {
    exec("update txn set statement_id = ? where uid = ?", id("statement", statementUid), txnUid);
  }

  private void clearedBefore(String txnUid, String statementUid) throws SQLException {
    exec(
        "insert into statement_cleared_before(statement_id, txn_id) values (?, ?)",
        id("statement", statementUid),
        id("txn", txnUid));
  }

  /** An activity in an investment account; the uid of its transaction. */
  private String activity(String investmentUid) throws SQLException {
    String uid = txn(investmentUid, END, 0);
    exec("update txn set kind = 'investment', cleared_state = 'reconciled' where uid = ?", uid);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, null, 'dividend', 4200)",
        id("txn", uid));
    return uid;
  }

  private void cashOf(String txnUid, int lineNo, String activityUid) throws SQLException {
    exec(
        "update txn_split set investment_txn_id = ? where txn_id = ? and line_no = ?",
        id("txn", activityUid),
        id("txn", txnUid),
        lineNo);
  }

  // ---- reading ---------------------------------------------------------------------------------

  private long revision(String txnUid) throws SQLException {
    return queryLong("select revision from txn where uid = ?", txnUid);
  }

  private String accountOf(String txnUid) throws SQLException {
    return queryString(
        "select a.uid from txn t join account a on a.id = t.account_id where t.uid = ?", txnUid);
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

  private String status(String statementUid) throws SQLException {
    return queryString("select status from statement where uid = ?", statementUid);
  }

  /** Everything of a transaction that a move keeps. */
  private String kept(String txnUid) throws SQLException {
    long id = id("txn", txnUid);
    return queryString(
        "select (select concat_ws('|', uid, posted_on, kind, number, payee_id, memo, amount_cents,"
            + " cleared_state, is_void, import_run_id, mny_id, schedule_id,"
            + " schedule_occurrence_on) from txn where id = ?)"
            + " || (select group_concat(concat_ws('|', uid, line_no, amount_cents, category_id,"
            + " memo, transfer_split_id, investment_txn_id), ';' order by id)"
            + " from txn_split where txn_id = ?)"
            + " || coalesce((select group_concat(concat_ws('|', classification_id, value_id))"
            + " from txn_classification where txn_id = ?), '')"
            + " || coalesce((select group_concat(concat_ws('|', c.split_id, c.value_id))"
            + " from split_classification c join txn_split s on s.id = c.split_id"
            + " where s.txn_id = ?), '')",
        id,
        id,
        id,
        id);
  }

  /** Everything a refused request must leave as it was. */
  private String snapshot() throws SQLException {
    return queryString(
        "select (select group_concat(concat_ws('|', uid, account_id, cleared_state, statement_id,"
            + " external_id, revision, updated_at_ms), ';' order by id) from txn)"
            + " || (select group_concat(concat_ws('|', uid, transfer_split_id), ';' order by id)"
            + " from txn_split)"
            + " || coalesce((select group_concat(concat_ws('|', uid, status, finished_at_ms,"
            + " fee_txn_id, interest_txn_id, adjustment_txn_id), ';' order by id)"
            + " from statement), '')"
            + " || (select count(*) from statement_cleared_before)");
  }

  // ---- HTTP ------------------------------------------------------------------------------------

  private HttpRequest request(String pathAndQuery, String body, String contentType) {
    return HttpRequest.newBuilder(
            URI.create("http://127.0.0.1:" + app.port() + "/api/transactions/" + pathAndQuery))
        .header("Content-Type", contentType)
        .POST(HttpRequest.BodyPublishers.ofString(body))
        .build();
  }

  private JsonNode send(String pathAndQuery, String body, int status) throws Exception {
    HttpResponse<String> r =
        http.send(
            request(pathAndQuery, body, "application/json"), HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), pathAndQuery + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    return json.readTree(r.body());
  }

  private String to(String accountUid) {
    return json.createObjectNode().put("accountUid", accountUid).toString();
  }

  private String path(String txnUid) throws SQLException {
    return txnUid + "/move?version=" + revision(txnUid);
  }

  /** A move that succeeds: the answer is what GET gives, and the book's checks stay empty. */
  private JsonNode move(String txnUid, String accountUid) throws Exception {
    return moved(path(txnUid), txnUid, accountUid);
  }

  private JsonNode moved(String pathAndQuery, String txnUid, String accountUid) throws Exception {
    JsonNode out = send(pathAndQuery, to(accountUid), 200);
    assertEquals(get("/api/transactions/" + txnUid, 200), out);
    assertEquals(accountUid, out.get("accountUid").asText());
    assertEquals(accountUid, accountOf(txnUid));
    assertEquals(0, count("v_chk_statement_links"));
    assertEquals(0, count("v_chk_split_totals"));
    return out;
  }

  private void assertRefused(String txnUid, String accountUid, int status, String code)
      throws Exception {
    String before = snapshot();
    JsonNode e = send(path(txnUid), to(accountUid), status);
    assertEquals(code, e.get("code").asText(), e.toString());
    assertEquals(before, snapshot(), code);
  }

  /** The question, about one transaction; returns the answer that confirms it. */
  private long asked(String txnUid, String target, String statementOn) throws Exception {
    String before = snapshot();
    JsonNode e = send(path(txnUid), to(target), 409);
    assertEquals("TXN_RECONCILED", e.get("code").asText(), e.toString());
    JsonNode params = e.get("params");
    assertEquals("1", params.get("count").asText());
    assertEquals(statementOn == null ? "1" : "0", params.get("withoutStatement").asText());
    if (statementOn != null) {
      assertEquals(statementOn, params.get("statementOn").asText());
      assertEquals(accountOf(txnUid), params.get("accountUid").asText());
    }
    assertEquals(before, snapshot());
    return Long.parseLong(params.get("confirm").asText());
  }

  // ---- what a move keeps -----------------------------------------------------------------------

  @Test
  void aMoveKeepsTheTransactionItsLinesClassificationsAndLinks() throws Exception {
    String t = seed(chq, -700, "cleared");
    exec("update txn_split set amount_cents = -600 where txn_id = ?", id("txn", t));
    addLine(t, 1, -100);
    String payee = payee("CANARY_PAYEE");
    exec(
        "insert into import_run(uid, source, started_at_ms, finished_at_ms, status)"
            + " values (?, 'mny', 1, 2, 'done')",
        Uid.next());
    String bill = schedule(chq, -700, "monthly", 1, END, "2025-01-31");
    exec(
        "update txn set number = 'CANARY_NUMBER', payee_id = ?, mny_id = 901,"
            + " import_run_id = (select id from import_run), external_id = 'CANARY_MEMO_ID',"
            + " schedule_id = ?, schedule_occurrence_on = ? where uid = ?",
        id("payee", payee),
        id("schedule", bill),
        END,
        t);
    // The institution's id is unique within an account, so keeping it would stop the move.
    String same = seed(sav, 1, "cleared");
    exec("update txn set external_id = 'CANARY_MEMO_ID' where uid = ?", same);
    exec("insert into classification(uid, name) values (?, 'CANARY_GROUP')", Uid.next());
    exec(
        "insert into classification_value(uid, classification_id, name)"
            + " values (?, (select id from classification), 'CANARY_OTHER')",
        Uid.next());
    exec(
        "insert into txn_classification(txn_id, classification_id, value_id)"
            + " select ?, classification_id, id from classification_value",
        id("txn", t));
    exec(
        "insert into split_classification(split_id, classification_id, value_id)"
            + " select s.id, v.classification_id, v.id from txn_split s, classification_value v"
            + " where s.txn_id = ? and s.line_no = 1",
        id("txn", t));
    String before = kept(t);
    long version = revision(t);

    move(t, sav);

    assertEquals(before, kept(t));
    assertTrue(revision(t) > version);
    assertEquals(1, queryLong("select count(*) from txn where uid = ? and external_id is null", t));
    assertEquals("CANARY_MEMO_ID", queryString("select external_id from txn where uid = ?", same));
  }

  @Test
  void aVoidZeroAmountTransactionMovesOutOfAClosedAccount() throws Exception {
    String t = seed(chq, 0, "uncleared");
    exec("update txn set is_void = 1 where uid = ?", t);
    exec("update account set closed_on = ? where uid = ?", END, chq);
    String before = kept(t);

    move(t, card);

    assertEquals(before, kept(t));
  }

  // ---- the request -----------------------------------------------------------------------------

  @Test
  void aMissingOrInvalidVersionIsABadRequest() throws Exception {
    String t = seed(chq, -700, "cleared");
    String before = snapshot();

    for (String query : List.of("", "?version=", "?version=x", "?version=1.5")) {
      JsonNode e = send(t + "/move" + query, to(sav), 400);
      assertEquals("BAD_REQUEST", e.get("code").asText());
      assertEquals("version", e.get("params").get("field").asText());
    }

    assertEquals(before, snapshot());
  }

  @Test
  void aBodyWithoutAnAccountOrWithAnUnknownPropertyOrNotJsonIsRefused() throws Exception {
    String t = seed(chq, -700, "cleared");
    String before = snapshot();
    String extra = "{\"accountUid\":\"" + sav + "\",\"colour\":1}";

    for (String body : List.of("", "{}", "[]", "{\"accountUid\":null}", extra)) {
      assertEquals("BAD_REQUEST", send(path(t), body, 400).get("code").asText(), body);
    }
    HttpResponse<String> r =
        http.send(request(path(t), to(sav), "text/plain"), HttpResponse.BodyHandlers.ofString());
    assertEquals(415, r.statusCode(), r.body());

    assertEquals(before, snapshot());
  }

  @Test
  void unknownTransactionsAndAccountsAreRefusedAndAStaleVersionComesFirst() throws Exception {
    String t = seed(chq, -700, "reconciled");
    exec("update account set closed_on = ? where uid = ?", END, card);
    String before = snapshot();

    JsonNode missing = send(Uid.next() + "/move?version=0", to(Uid.next()), 404);
    assertEquals("NOT_FOUND", missing.get("code").asText());
    JsonNode unknown = send(path(t), to(Uid.next()), 400);
    assertEquals("UNKNOWN_REFERENCE", unknown.get("code").asText());
    assertEquals("accountUid", unknown.get("params").get("field").asText());
    for (String target : List.of(Uid.next(), card, sav)) {
      JsonNode stale = send(t + "/move?version=" + (revision(t) + 1), to(target), 409);
      assertEquals("STALE", stale.get("code").asText());
    }

    assertEquals(before, snapshot());
  }

  // ---- refusals, each before the question about a reconciled transaction -----------------------

  @Test
  void investmentActivitiesTheirCashAndTransfersToThemAreRefused() throws Exception {
    String inv = account("CANARY_OTHER", "investment");
    String activity = activity(inv);
    String cash = seed(chq, 4_200, "reconciled");
    cashOf(cash, 0, activity);
    String toActivity = seed(chq, -500, "reconciled");
    String other = activity(inv);
    exec("update txn set amount_cents = 500 where uid = ?", other);
    addLine(other, 0, 500);
    link(toActivity, 0, other, 0);
    String toCash = seed(chq, -100, "reconciled");
    String mixed = seed(sav, 100, "cleared");
    addLine(mixed, 1, 50);
    exec("update txn set amount_cents = 150 where uid = ?", mixed);
    cashOf(mixed, 1, activity(inv));
    link(toCash, 0, mixed, 0);

    for (String t : List.of(activity, cash, toActivity, toCash)) {
      assertRefused(t, card, 409, "INVESTMENT_TXN");
    }
  }

  @Test
  void openingBalancesAndValuationsAreRefused() throws Exception {
    for (String kind : List.of("opening", "valuation")) {
      String t = seed(chq, 1_000, "reconciled");
      exec("update txn set kind = ? where uid = ?", kind, t);
      assertRefused(t, sav, 409, "TXN_MOVE_KIND");
    }
  }

  @Test
  void investmentAndValueOnlyAccountsAreRefusedAsSourceAndTarget() throws Exception {
    String inv = account("CANARY_OTHER", "investment");
    String valued = account("CANARY_HIDDEN", "asset");
    exec("update account set is_value_only = 1 where uid = ?", valued);
    String t = seed(chq, -700, "reconciled");

    for (String special : List.of(inv, valued)) {
      assertRefused(t, special, 409, "TXN_MOVE_ACCOUNT");
      assertRefused(seed(special, -700, "reconciled"), chq, 409, "TXN_MOVE_ACCOUNT");
    }
  }

  @Test
  void aClosedTargetIsRefused() throws Exception {
    exec("update account set closed_on = ? where uid = ?", END, sav);

    assertRefused(seed(chq, -700, "reconciled"), sav, 409, "TXN_MOVE_CLOSED");
  }

  @Test
  void aTargetInAnotherCurrencyIsRefused() throws Exception {
    String usd = account("CANARY_USD", "bank", "USD");

    assertRefused(seed(chq, -700, "reconciled"), usd, 409, "TXN_MOVE_CURRENCY");
  }

  @Test
  void theAccountAtTheOtherSideOfAnyTransferLineIsRefused() throws Exception {
    String single = seed(chq, -900, "reconciled");
    link(single, 0, seed(sav, 900, "cleared"), 0);
    String split = seed(chq, -100, "reconciled");
    addLine(split, 1, -200);
    exec("update txn set amount_cents = -300 where uid = ?", split);
    link(split, 0, seed(sav, 100, "cleared"), 0);
    link(split, 1, seed(card, 200, "cleared"), 0);

    for (List<String> c : List.of(List.of(single, sav), List.of(split, card))) {
      assertRefused(c.get(0), c.get(1), 400, "TRANSFER_SAME_ACCOUNT");
      JsonNode e = send(path(c.get(0)), to(c.get(1)), 400);
      assertEquals("accountUid", e.get("params").get("field").asText());
    }
  }

  // ---- transfers -------------------------------------------------------------------------------

  /** Moves {@code t} to the wallet and checks that each of {@code others} still pairs with it. */
  private void assertStaysPaired(String t, String... others) throws Exception {
    String pairs =
        "select group_concat(concat_ws('>', id, transfer_split_id), ';' order by id)"
            + " from txn_split";
    String paired = queryString(pairs);
    List<String> before = new ArrayList<>();
    List<Long> versions = new ArrayList<>();
    for (String o : others) {
      before.add(kept(o));
      versions.add(revision(o));
    }

    move(t, wallet);

    assertEquals(paired, queryString(pairs));
    for (int i = 0; i < others.length; i++) {
      assertEquals(before.get(i), kept(others[i]));
      assertTrue(revision(others[i]) > versions.get(i), "the other side's version moves on");
      List<String> seen = new ArrayList<>();
      for (JsonNode s : get("/api/transactions/" + others[i], 200).get("splits")) {
        if (!isNull(s, "transferTxnUid") && s.get("transferTxnUid").asText().equals(t)) {
          seen.add(s.get("transferAccountUid").asText());
        }
      }
      assertEquals(List.of(wallet), seen);
    }
  }

  @Test
  void movingTheOneLineSideOfATransferKeepsThePair() throws Exception {
    String out = seed(chq, -900, "uncleared");
    String in = seed(sav, 900, "uncleared");
    link(out, 0, in, 0);

    assertStaysPaired(out, in);
  }

  @Test
  void movingASplitKeepsThePairOfEachOfItsTransferLines() throws Exception {
    String split = seed(chq, -100, "uncleared");
    addLine(split, 1, -200);
    exec("update txn set amount_cents = -300 where uid = ?", split);
    String first = seed(sav, 100, "uncleared");
    String second = seed(card, 200, "uncleared");
    link(split, 0, first, 0);
    link(split, 1, second, 0);

    assertStaysPaired(split, first, second);
  }

  @Test
  void movingTheOneLineSideOfATransferIntoALineOfASplitKeepsThePair() throws Exception {
    String out = seed(chq, -500, "uncleared");
    String split = seed(sav, 500, "uncleared");
    addLine(split, 1, 200);
    exec("update txn set amount_cents = 700 where uid = ?", split);
    link(out, 0, split, 0);

    assertStaysPaired(out, split);
  }

  @Test
  void aTransferToAPlainTransactionInAnInvestmentAccountCanBeMoved() throws Exception {
    String out = seed(chq, -900, "uncleared");
    String in = seed(account("CANARY_OTHER", "investment"), 900, "uncleared");
    link(out, 0, in, 0);

    assertStaysPaired(out, in);
  }

  // ---- reconciled and ticked -------------------------------------------------------------------

  @Test
  void aReconciledTransactionIsAskedAboutAndItsStatementBecomesUnfinished() throws Exception {
    String t = seed(chq, -700, "reconciled");
    String other = seed(chq, 1_000, "reconciled");
    String done = statement(chq, END, "done");
    tick(t, done);
    tick(other, done);
    long answer = asked(t, sav, END);
    String before = snapshot();
    JsonNode again = send(path(t) + "&confirmReconciled=" + (answer + 1), to(sav), 409);
    assertEquals("TXN_RECONCILED", again.get("code").asText());
    assertEquals(before, snapshot());

    moved(path(t) + "&confirmReconciled=" + answer, t, sav);

    assertEquals("cleared", state(t));
    assertEquals(null, on(t));
    assertEquals("open", status(done));
    assertEquals("cleared", state(other));
    assertEquals(done, on(other));
  }

  @Test
  void aTransactionMoneyReconciledIsAskedAboutAndStaysReconciled() throws Exception {
    String t = seed(chq, -700, "reconciled");
    String mine = statement(chq, END, "done");
    long answer = asked(t, sav, null);

    moved(path(t) + "&confirmReconciled=" + answer, t, sav);

    assertEquals("reconciled", state(t));
    assertEquals(null, on(t));
    assertEquals("done", status(mine));
  }

  @Test
  void aReconciledOtherSideIsNotAskedAboutAndStaysOnItsStatement() throws Exception {
    String out = seed(chq, -900, "cleared");
    String in = seed(sav, 900, "reconciled");
    link(out, 0, in, 0);
    String done = statement(sav, END, "done");
    tick(in, done);

    move(out, wallet);

    assertEquals("reconciled", state(in));
    assertEquals(done, on(in));
    assertEquals("done", status(done));
  }

  @Test
  void aTickOnAnUnfinishedStatementIsRemovedWithoutAQuestion() throws Exception {
    String t = seed(chq, -700, "cleared");
    String open = statement(chq, END, "open");
    tick(t, open);
    clearedBefore(t, open);

    move(t, sav);

    assertEquals("cleared", state(t));
    assertEquals(null, on(t));
    assertEquals(0, count("statement_cleared_before"));
    assertEquals("open", status(open));
  }

  @Test
  void everyStatementLinkGoesWithTheMove() throws Exception {
    String first = statement(chq, "2024-11-30", "open");
    String second = statement(chq, END, "open");
    for (String column : List.of("fee_txn_id", "interest_txn_id", "adjustment_txn_id")) {
      String t = seed(chq, -700, "cleared");
      clearedBefore(t, first);
      clearedBefore(t, second);
      exec("update statement set " + column + " = ? where uid = ?", id("txn", t), second);

      move(t, sav);

      assertEquals(0, count("statement_cleared_before"), column);
      String unlinked = "select count(*) from statement where uid = ? and " + column + " is null";
      assertEquals(1, queryLong(unlinked, second), column);
    }
  }

  // ---- retries ---------------------------------------------------------------------------------

  @Test
  void aRetryAfterALostAnswerChangesNothing() throws Exception {
    String t = seed(chq, -700, "reconciled");
    String first = path(t);
    long answer = asked(t, sav, null);
    JsonNode out = moved(first + "&confirmReconciled=" + answer, t, sav);
    String before = snapshot();

    for (String query : List.of("", "&confirmReconciled=" + answer, "&confirmReconciled=99")) {
      assertEquals(out, send(first + query, to(sav), 200));
    }
    assertEquals(out, send(t + "/move?version=999", to(sav), 200));

    assertEquals(before, snapshot());
  }

  @Test
  void copiesOfOneMoveSentAtOnceMoveItOnce() throws Exception {
    String t = seed(chq, -700, "reconciled");
    String done = statement(chq, END, "done");
    tick(t, done);
    String once = path(t) + "&confirmReconciled=" + asked(t, sav, END);

    List<CompletableFuture<HttpResponse<String>>> sent = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      sent.add(
          http.sendAsync(
              request(once, to(sav), "application/json"), HttpResponse.BodyHandlers.ofString()));
    }
    Set<String> answers = new HashSet<>();
    for (CompletableFuture<HttpResponse<String>> f : sent) {
      HttpResponse<String> r = f.get(30, TimeUnit.SECONDS);
      assertEquals(200, r.statusCode(), r.body());
      answers.add(r.body());
    }

    // Each answer holds the version, so a second write would have made two of them.
    assertEquals(1, answers.size());
    assertEquals(get("/api/transactions/" + t, 200), json.readTree(answers.iterator().next()));
    assertEquals(sav, accountOf(t));
    assertEquals("open", status(done));
    assertLogHasNoCanary();
  }

  // ---- change messages and OpenAPI -------------------------------------------------------------

  @Test
  void windowsAreToldOfTheStatementMadeUnfinishedOnceAndNotWhenAsked() throws Exception {
    String t = seed(chq, -700, "reconciled");
    String done = statement(chq, END, "done");
    tick(t, done);
    WebSocket ws = listen();
    await(() -> !messages.isEmpty());

    long answer = asked(t, sav, END);
    moved(path(t) + "&confirmReconciled=" + answer, t, sav);
    // A later message, so that all before it have arrived.
    ObjectNode next =
        json.createObjectNode()
            .put("statementOn", END)
            .put("openingBalanceCents", 0)
            .put("closingBalanceCents", 0)
            .put("currencyCode", "AUD");
    post("/api/accounts/" + card + "/statements", next.toString(), 201);
    await(() -> messages.stream().anyMatch(m -> m.contains("\"created\"")));
    ws.abort();

    List<JsonNode> updated = new ArrayList<>();
    for (String m : messages) {
      assertFalse(m.contains("CANARY"), "a message must not contain a canary");
      JsonNode n = json.readTree(m);
      if ("statement".equals(n.path("entity").asText())
          && "updated".equals(n.path("action").asText())) {
        updated.add(n);
      }
    }
    assertEquals(
        List.of(
            json.createObjectNode()
                .put("type", "change")
                .put("entity", "statement")
                .put("uid", done)
                .put("action", "updated")),
        updated);
  }

  // ---- a copy -----------------------------------------------------------------------------------

  /** A new transaction, as a copy sends it. */
  private ObjectNode copy() {
    ObjectNode body =
        json.createObjectNode()
            .put("uid", Uid.next())
            .put("postedOn", END)
            .put("memo", "CANARY_MEMO")
            .put("amountCents", -700)
            .put("currencyCode", "AUD");
    body.putArray("splits").addObject().put("amountCents", -700);
    return body;
  }

  private JsonNode create(String accountUid, String query, ObjectNode body, int status)
      throws Exception {
    HttpRequest r =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + app.port()
                        + "/api/accounts/"
                        + accountUid
                        + "/transactions"
                        + query))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            .build();
    HttpResponse<String> out = http.send(r, HttpResponse.BodyHandlers.ofString());
    assertEquals(status, out.statusCode(), query + ": " + out.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(out);
    return json.readTree(out.body());
  }

  private void assertNoCopy(String accountUid, String code) throws Exception {
    String transactions = "select count(*) from txn";
    long before = queryLong(transactions);
    JsonNode e = create(accountUid, "?copy=true", copy(), 409);
    assertEquals(code, e.get("code").asText(), e.toString());
    assertEquals(before, queryLong(transactions), code);
  }

  @Test
  void aCopyIsNotMadeInAnAccountThatCouldNotTakeAMove() throws Exception {
    exec("update account set closed_on = ? where uid = ?", END, sav);
    String inv = account("CANARY_OTHER", "investment");
    String valued = account("CANARY_VALUED", "asset");
    exec("update account set is_value_only = 1 where uid = ?", valued);

    assertNoCopy(sav, "TXN_COPY_CLOSED");
    assertNoCopy(inv, "TXN_COPY_ACCOUNT");
    assertNoCopy(valued, "TXN_COPY_ACCOUNT");
    // Ordinary entry is as it was.
    create(sav, "", copy(), 201);
    create(chq, "?copy=true", copy(), 201);
  }

  @Test
  void aCopySentAgainIsStillAnsweredOnceItsAccountHasClosed() throws Exception {
    ObjectNode body = copy();
    JsonNode made = create(sav, "?copy=true", body, 201);
    exec("update account set closed_on = ? where uid = ?", END, sav);

    assertEquals(made, create(sav, "?copy=true", body, 201));
  }

  @Test
  void aCopyParameterThatIsNeitherTrueNorFalseIsABadRequest() throws Exception {
    JsonNode e = create(chq, "?copy=CANARY", copy(), 400);

    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals("copy", e.get("params").get("field").asText());
  }

  private WebSocket listen() throws Exception {
    return TestSocket.open(
            http.newWebSocketBuilder(),
            URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
            messages)
        .ws;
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

  @Test
  void theOpenApiDescriptionListsTheRouteWithARequiredVersion() throws Exception {
    JsonNode route = get("/api/openapi.json", 200).get("paths").get("/api/transactions/{uid}/move");
    assertNotNull(route);
    JsonNode post = route.get("post");
    assertEquals("moveTransaction", post.get("operationId").asText());
    JsonNode version = null;
    for (JsonNode p : post.get("parameters")) {
      if ("version".equals(p.get("name").asText())) {
        version = p;
      }
    }
    assertNotNull(version);
    assertTrue(version.path("required").asBoolean());
  }
}
