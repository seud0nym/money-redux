package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Classification values on transactions and split lines (issue #626): returned by GET, POST, PUT
 * and the payee's last transaction, written by POST and PUT, kept when not sent. Synthetic data,
 * canary strings.
 */
class TxnClassificationsApiTest extends ScheduleApiTestBase {

  private String chq;
  private String sav;
  private String payee;
  // Two classifications: "trip" sorts before "who", against both their names and creation order.
  private String who;
  private String trip;
  private String alex;
  private String sam;
  private String beach;
  private String snow;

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
    payee = payee("CANARY_PAYEE");
    who = classification("CANARY_A_WHO", 2);
    trip = classification("CANARY_B_TRIP", 1);
    alex = value(who, "CANARY_ALEX", null);
    sam = value(who, "CANARY_SAM", null);
    beach = value(trip, "CANARY_BEACH", null);
    snow = value(trip, "CANARY_SNOW", null);
  }

  // ---- seeding ---------------------------------------------------------------------------------

  private String classification(String name, int sortOrder) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into classification(uid, name, sort_order) values (?, ?, ?)", uid, name, sortOrder);
    return uid;
  }

  private String value(String classUid, String name, String parentUid) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into classification_value(uid, classification_id, parent_id, name)"
            + " values (?, ?, ?, ?)",
        uid,
        id("classification", classUid),
        parentUid == null ? null : id("classification_value", parentUid),
        name);
    return uid;
  }

  /** Stores a value on a transaction by SQL. */
  private void tag(String txnUid, String valueUid) throws SQLException {
    exec(
        "insert into txn_classification(txn_id, classification_id, value_id)"
            + " select ?, classification_id, id from classification_value where uid = ?",
        id("txn", txnUid),
        valueUid);
  }

  /** Stores a value on a split line by SQL. */
  private void tagLine(String splitUid, String valueUid) throws SQLException {
    exec(
        "insert into split_classification(split_id, classification_id, value_id)"
            + " select ?, classification_id, id from classification_value where uid = ?",
        id("txn_split", splitUid),
        valueUid);
  }

  // ---- bodies and expected answers -------------------------------------------------------------

  private ObjectNode line(long cents) {
    return json.createObjectNode().put("amountCents", cents);
  }

  /** A line that keeps the stored line this answer's index names. */
  private ObjectNode kept(JsonNode txn, int index) {
    JsonNode s = txn.get("splits").get(index);
    return line(s.get("amountCents").asLong()).put("uid", s.get("uid").asText());
  }

  private ObjectNode body(long cents, ObjectNode... lines) {
    ObjectNode n =
        json.createObjectNode()
            .put("postedOn", "2024-12-31")
            .put("amountCents", cents)
            .put("currencyCode", "AUD");
    ArrayNode splits = n.putArray("splits");
    for (ObjectNode l : lines) {
      splits.add(l);
    }
    return n;
  }

  private ObjectNode cv(String classUid, String valueUid) {
    return json.createObjectNode().put("classificationUid", classUid).put("valueUid", valueUid);
  }

  /** Sets {@code classifications} on a body or a line; no values gives an empty array. */
  private static ObjectNode with(ObjectNode target, ObjectNode... values) {
    ArrayNode a = target.putArray("classifications");
    for (ObjectNode v : values) {
      a.add(v);
    }
    return target;
  }

  private ObjectNode read(String classUid, String valueUid, String... path) {
    ObjectNode n = cv(classUid, valueUid);
    ArrayNode p = n.putArray("valuePath");
    for (String name : path) {
      p.add(name);
    }
    return n;
  }

  private ObjectNode alexRead() {
    return read(who, alex, "CANARY_ALEX");
  }

  private ObjectNode samRead() {
    return read(who, sam, "CANARY_SAM");
  }

  private ObjectNode beachRead() {
    return read(trip, beach, "CANARY_BEACH");
  }

  private ObjectNode snowRead() {
    return read(trip, snow, "CANARY_SNOW");
  }

  /** The answer's {@code classifications} are exactly these, in this order. */
  private void assertValues(JsonNode owner, ObjectNode... expected) {
    ArrayNode a = json.createArrayNode();
    for (ObjectNode e : expected) {
      a.add(e);
    }
    assertEquals(a, owner.get("classifications"), owner.toString());
  }

  private static JsonNode lineOf(JsonNode txn, int index) {
    return txn.get("splits").get(index);
  }

  // ---- HTTP ------------------------------------------------------------------------------------

  private JsonNode send(String method, String path, JsonNode body, int status) throws Exception {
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
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY"), "canary in log");
    if (status >= 400) {
      assertFalse(r.body().contains("CANARY"), "canary in error body");
    } else {
      assertEquals(0, count("v_chk_split_totals"), "split totals");
      assertEquals(0, count("v_chk_transfers"), "transfer pairs");
    }
    return json.readTree(r.body());
  }

  private JsonNode create(ObjectNode body) throws Exception {
    return send("POST", "/api/accounts/" + chq + "/transactions", body, 201);
  }

  private JsonNode update(JsonNode txn, ObjectNode body) throws Exception {
    String uid = txn.get("uid").asText();
    return send("PUT", "/api/transactions/" + uid + "?version=" + revision(uid), body, 200);
  }

  private JsonNode detail(JsonNode txn) throws Exception {
    return get("/api/transactions/" + txn.get("uid").asText(), 200);
  }

  private void assertRefused(JsonNode error, String code, String field) {
    assertEquals(code, error.get("code").asText(), error.toString());
    assertEquals(json.createObjectNode().put("field", field), error.get("params"));
  }

  // ---- stored state ----------------------------------------------------------------------------

  private long revision(String txnUid) throws SQLException {
    return queryLong("select revision from txn where uid = ?", txnUid);
  }

  private long headerStamp(JsonNode txn) throws SQLException {
    return queryLong("select updated_at_ms from txn where uid = ?", txn.get("uid").asText());
  }

  private long stamp(String table, String classUid) throws SQLException {
    return queryLong(
        "select updated_at_ms from " + table + " where classification_id = ?",
        id("classification", classUid));
  }

  private void ageAll() throws SQLException {
    exec("update txn set updated_at_ms = 1000");
    exec("update txn_classification set updated_at_ms = 1000");
    exec("update split_classification set updated_at_ms = 1000");
  }

  /** The value uid that applies to a line for a classification, by the override view. */
  private String effective(JsonNode txnLine, String classUid) throws SQLException {
    return queryString(
        "select v.uid from v_split_classification e"
            + " join classification_value v on v.id = e.value_id"
            + " where e.split_id = ? and e.classification_id = ?",
        id("txn_split", txnLine.get("uid").asText()),
        id("classification", classUid));
  }

  /** Everything a refused request must leave as it was. */
  private String snapshot() throws SQLException {
    return queryString(
        "select coalesce((select group_concat(concat_ws('|', uid, amount_cents, memo, revision,"
            + " updated_at_ms), ';' order by id) from txn), '')"
            + " || '#' || coalesce((select group_concat(concat_ws('|', uid, txn_id, amount_cents,"
            + " memo), ';' order by id) from txn_split), '')"
            + " || '#' || coalesce((select group_concat(concat_ws('|', txn_id, value_id,"
            + " updated_at_ms), ';' order by txn_id, classification_id)"
            + " from txn_classification), '')"
            + " || '#' || coalesce((select group_concat(concat_ws('|', split_id, value_id,"
            + " updated_at_ms), ';' order by split_id, classification_id)"
            + " from split_classification), '')");
  }

  // ---- reading ---------------------------------------------------------------------------------

  @Test
  void getReturnsEachLevelsOwnValuesInClassificationOrder() throws Exception {
    JsonNode t = create(body(-300, line(-100), line(-200)));
    String uid = t.get("uid").asText();
    tag(uid, alex);
    tag(uid, beach);
    tagLine(lineOf(t, 1).get("uid").asText(), sam);

    JsonNode out = detail(t);

    assertValues(out, beachRead(), alexRead());
    assertValues(lineOf(out, 0));
    assertValues(lineOf(out, 1), samRead());
  }

  @Test
  void classificationsWithTheSameSortOrderAreListedByName() throws Exception {
    exec("update classification set sort_order = 5");

    JsonNode t = create(with(body(-100, line(-100)), cv(trip, beach), cv(who, alex)));

    assertValues(t, alexRead(), beachRead());
  }

  @Test
  void aSubValueIsReturnedWithItsPathFromTheTop() throws Exception {
    String surf = value(trip, "CANARY_SURF", beach);

    JsonNode t = create(with(body(-100, with(line(-100), cv(trip, surf))), cv(trip, surf)));

    ObjectNode expected = read(trip, surf, "CANARY_BEACH", "CANARY_SURF");
    assertValues(t, expected);
    assertValues(lineOf(detail(t), 0), expected);
  }

  @Test
  void aValueUnderManyOthersIsReturnedWithItsWholePath() throws Exception {
    String[] path = new String[70];
    String deepest = null;
    for (int i = 0; i < path.length; i++) {
      path[i] = "CANARY_LEVEL_" + i;
      deepest = value(who, path[i], deepest);
    }

    JsonNode t = create(with(body(-100, line(-100)), cv(who, deepest)));

    assertValues(t, read(who, deepest, path));
  }

  @Test
  void aHiddenValueIsStillReadAndAccepted() throws Exception {
    exec("update classification_value set is_hidden = 1 where uid = ?", alex);

    JsonNode t = create(with(body(-100, line(-100)), cv(who, alex)));
    JsonNode out = update(t, with(body(-100, with(kept(t, 0), cv(who, alex))), cv(who, alex)));

    assertValues(out, alexRead());
    assertValues(lineOf(out, 0), alexRead());
  }

  @Test
  void thePayeesLastTransactionCarriesTheValuesOfItAndItsLines() throws Exception {
    create(
        with(body(-300, with(line(-100), cv(who, sam)), line(-200)), cv(who, alex), cv(trip, snow))
            .put("payeeUid", payee));

    for (String account : new String[] {chq, sav}) {
      JsonNode last =
          get("/api/payees/" + payee + "/last?account=" + account, 200).get("transaction");

      assertValues(last, snowRead(), alexRead());
      assertValues(lineOf(last, 0), samRead());
      assertValues(lineOf(last, 1));
    }
  }

  // ---- writing ---------------------------------------------------------------------------------

  @Test
  void aPostWithoutClassificationsOrWithNullStoresNone() throws Exception {
    ObjectNode nulls = body(-100, line(-100).putNull("classifications"));
    nulls.putNull("classifications");

    for (ObjectNode in : new ObjectNode[] {body(-100, line(-100)), nulls}) {
      JsonNode t = create(in);

      assertValues(t);
      assertValues(lineOf(t, 0));
    }
    assertEquals(0, count("txn_classification"));
    assertEquals(0, count("split_classification"));
  }

  @Test
  void aLinesValueOverridesTheTransactionsForThatClassificationOnly() throws Exception {
    JsonNode t =
        create(
            with(
                body(-300, with(line(-100), cv(who, sam)), line(-200)),
                cv(who, alex),
                cv(trip, beach)));

    assertValues(t, beachRead(), alexRead());
    assertValues(lineOf(t, 0), samRead());
    assertValues(lineOf(t, 1));
    assertEquals(sam, effective(lineOf(t, 0), who));
    assertEquals(beach, effective(lineOf(t, 0), trip));
    assertEquals(alex, effective(lineOf(t, 1), who));
  }

  @Test
  void onePutKeepsOneValueChangesAnotherAndRemovesAThird() throws Exception {
    String pay = classification("CANARY_C_PAY", 3);
    String cash = value(pay, "CANARY_CASH", null);
    ObjectNode[] first = {cv(who, alex), cv(trip, beach), cv(pay, cash)};
    JsonNode t = create(with(body(-100, with(line(-100), first)), first));

    JsonNode out =
        update(
            t,
            with(
                body(-100, with(kept(t, 0), cv(who, alex), cv(trip, snow))),
                cv(who, alex),
                cv(trip, snow)));

    assertValues(out, snowRead(), alexRead());
    assertValues(lineOf(out, 0), snowRead(), alexRead());
    assertValues(detail(t), snowRead(), alexRead());
    assertEquals(2, count("txn_classification"));
    assertEquals(2, count("split_classification"));
  }

  @Test
  void aPutThatDoesNotSendClassificationsKeepsThem() throws Exception {
    JsonNode t = create(with(body(-100, with(line(-100), cv(who, sam))), cv(who, alex)));

    JsonNode absent = update(t, body(-100, kept(t, 0)).put("memo", "CANARY_MEMO"));
    ObjectNode nulls = body(-100, kept(t, 0).putNull("classifications"));
    nulls.putNull("classifications");
    JsonNode given = update(t, nulls);

    for (JsonNode out : new JsonNode[] {absent, given}) {
      assertValues(out, alexRead());
      assertValues(lineOf(out, 0), samRead());
    }
  }

  @Test
  void anEmptyArrayRemovesTheValuesOfThatLevelOnly() throws Exception {
    JsonNode t = create(with(body(-100, with(line(-100), cv(who, sam))), cv(who, alex)));

    JsonNode noHeader = update(t, with(body(-100, kept(t, 0))));

    assertValues(noHeader);
    assertValues(lineOf(noHeader, 0), samRead());

    update(t, with(body(-100, kept(t, 0)), cv(who, alex)));
    JsonNode noLine = update(t, body(-100, with(kept(t, 0))));

    assertValues(noLine, alexRead());
    assertValues(lineOf(noLine, 0));
    assertEquals(0, count("split_classification"));
  }

  @Test
  void aNewLineOnAPutHasOnlyWhatItSends() throws Exception {
    JsonNode t = create(body(-100, with(line(-100), cv(who, sam))));

    JsonNode out = update(t, body(-300, kept(t, 0), line(-150), with(line(-50), cv(trip, snow))));

    assertValues(lineOf(out, 0), samRead());
    assertValues(lineOf(out, 1));
    assertValues(lineOf(out, 2), snowRead());
  }

  @Test
  void aRemovedLineTakesItsValuesWithIt() throws Exception {
    JsonNode t = create(body(-100, line(-100), with(line(0), cv(who, sam))));
    ageAll();

    JsonNode out = update(t, body(-100, kept(t, 0)));

    assertEquals(1, out.get("splits").size());
    assertValues(lineOf(out, 0));
    assertEquals(0, count("split_classification"));
    assertTrue(headerStamp(t) > 1000, "a removal leaves no row, so the header carries it");
  }

  // ---- versions, stamps, transfers, reconciled -------------------------------------------------

  @Test
  void addingOrChangingOnlyAValueMovesTheVersionAndStampsItsRowNotTheHeader() throws Exception {
    JsonNode t = create(with(body(-100, line(-100)), cv(who, alex)));
    ageAll();

    JsonNode changed = update(t, with(body(-100, kept(t, 0)), cv(who, sam)));

    assertNotEquals(t.get("version").asLong(), changed.get("version").asLong());
    assertTrue(stamp("txn_classification", who) > 1000, "the changed value");
    assertEquals(1000, headerStamp(t));

    JsonNode added = update(t, body(-100, with(kept(t, 0), cv(trip, beach))));

    assertNotEquals(changed.get("version").asLong(), added.get("version").asLong());
    assertEquals(added.get("version").asLong(), detail(t).get("version").asLong());
    assertTrue(stamp("split_classification", trip) > 1000, "the added value");
    assertEquals(1000, headerStamp(t));
  }

  @Test
  void removingOnlyAValueMovesTheVersionAndStampsTheHeader() throws Exception {
    ObjectNode in = with(body(-100, with(line(-100), cv(who, sam))), cv(who, alex));
    JsonNode t = create(in);

    for (ObjectNode removal :
        new ObjectNode[] {with(body(-100, kept(t, 0))), body(-100, with(kept(t, 0)))}) {
      ageAll();
      long before = revision(t.get("uid").asText());

      update(t, removal);

      assertNotEquals(before, revision(t.get("uid").asText()));
      assertTrue(headerStamp(t) > 1000, "header stamp after " + removal);
    }
  }

  @Test
  void sendingTheStoredValuesAgainMovesNothing() throws Exception {
    JsonNode t =
        create(
            with(
                body(-100, with(line(-100), cv(who, sam), cv(trip, snow))),
                cv(who, alex),
                cv(trip, beach)));
    ageAll();
    long version = revision(t.get("uid").asText());
    String before = snapshot();

    JsonNode out =
        update(
            t,
            with(
                body(-100, with(kept(t, 0), cv(trip, snow), cv(who, sam))),
                cv(trip, beach),
                cv(who, alex)));

    assertEquals(version, out.get("version").asLong());
    assertEquals(before, snapshot());
  }

  @Test
  void aValueOnOneSideOfATransferIsNotCopiedAndMovesBothVersions() throws Exception {
    ObjectNode transfer = line(-500).put("transferAccountUid", sav);
    JsonNode t = create(body(-500, transfer));
    String other = queryString("select uid from txn where account_id = ?", id("account", sav));
    long mine = revision(t.get("uid").asText());
    long theirs = revision(other);

    JsonNode out =
        update(
            t,
            with(
                body(-500, with(kept(t, 0).put("transferAccountUid", sav), cv(trip, beach))),
                cv(who, alex)));

    assertValues(out, alexRead());
    assertValues(lineOf(out, 0), beachRead());
    JsonNode otherSide = get("/api/transactions/" + other, 200);
    assertValues(otherSide);
    assertValues(lineOf(otherSide, 0));
    assertNotEquals(mine, revision(t.get("uid").asText()));
    assertNotEquals(theirs, revision(other));
  }

  @Test
  void aReconciledTransactionsValuesChangeWithoutConfirmationAndItsStatementStaysDone()
      throws Exception {
    JsonNode t = create(body(-700, line(-700)).put("clearedState", "cleared"));
    String statements = "/api/accounts/" + chq + "/statements";
    ObjectNode input =
        json.createObjectNode()
            .put("statementOn", "2024-12-31")
            .put("openingBalanceCents", 0)
            .put("closingBalanceCents", -700)
            .put("currencyCode", "AUD");
    JsonNode s = send("POST", statements, input, 201).get("statement");
    String statement = "/api/statements/" + s.get("uid").asText();
    send("POST", statement + "/finish?version=" + s.get("version").asLong(), null, 200);
    assertEquals("reconciled", detail(t).get("clearedState").asText());
    long before = revision(t.get("uid").asText());
    ObjectNode in = with(body(-700, with(kept(t, 0), cv(trip, snow))), cv(who, alex));

    JsonNode out = update(t, in);

    assertValues(out, alexRead());
    assertEquals("reconciled", out.get("clearedState").asText());
    assertNotEquals(before, out.get("version").asLong());
    assertEquals("done", get(statement, 200).get("statement").get("status").asText());
    assertEquals(
        1,
        queryLong(
            "select count(*) from txn where uid = ? and statement_id is not null",
            t.get("uid").asText()));
  }

  // ---- errors ----------------------------------------------------------------------------------

  @Test
  void aMissingUidARepeatedClassificationOrAnUnknownPropertyIsABadRequest() throws Exception {
    ObjectNode noClass = cv(who, alex);
    noClass.remove("classificationUid");
    ObjectNode noValue = cv(who, alex);
    noValue.remove("valueUid");
    String path = "/api/accounts/" + chq + "/transactions";

    assertRefused(
        send("POST", path, with(body(-100, line(-100)), noClass), 400),
        "BAD_REQUEST",
        "classifications[0].classificationUid");
    assertRefused(
        send("POST", path, body(-100, with(line(-100), noValue)), 400),
        "BAD_REQUEST",
        "splits[0].classifications[0].valueUid");
    assertRefused(
        send("POST", path, with(body(-100, line(-100)), cv(who, alex), cv(who, sam)), 400),
        "BAD_REQUEST",
        "classifications[1].classificationUid");
    assertRefused(
        send(
            "POST", path, body(-100, line(0), with(line(-100), cv(who, alex), cv(who, alex))), 400),
        "BAD_REQUEST",
        "splits[1].classifications[1].classificationUid");
    assertRefused(
        send(
            "POST",
            path,
            with(body(-100, line(-100)), cv(who, alex).put("note", "CANARY_NOTE")),
            400),
        "BAD_REQUEST",
        "classifications[0]");
    assertEquals(0, count("txn"));
  }

  @Test
  void anUnknownClassificationOrValueOrAValueOfAnotherClassificationIsRefused() throws Exception {
    String path = "/api/accounts/" + chq + "/transactions";

    assertRefused(
        send("POST", path, with(body(-100, line(-100)), cv(Uid.next(), alex)), 400),
        "UNKNOWN_REFERENCE",
        "classifications[0].classificationUid");
    assertRefused(
        send("POST", path, with(body(-100, line(-100)), cv(who, Uid.next())), 400),
        "UNKNOWN_REFERENCE",
        "classifications[0].valueUid");
    assertRefused(
        send("POST", path, with(body(-100, line(-100)), cv(who, alex), cv(trip, sam)), 400),
        "UNKNOWN_REFERENCE",
        "classifications[1].valueUid");
    assertRefused(
        send("POST", path, body(-100, with(line(-100), cv(who, beach))), 400),
        "UNKNOWN_REFERENCE",
        "splits[0].classifications[0].valueUid");
    assertEquals(0, count("txn"));
  }

  @Test
  void aRefusedPutWritesNothing() throws Exception {
    JsonNode t = create(with(body(-100, with(line(-100), cv(who, sam))), cv(who, alex)));
    String uid = t.get("uid").asText();
    ageAll();
    String before = snapshot();
    ObjectNode in = with(body(-200, with(kept(t, 0), cv(who, alex)), line(-100)), cv(trip, snow));
    with((ObjectNode) in.get("splits").get(1), cv(trip, alex));
    in.put("memo", "CANARY_MEMO");

    JsonNode error = send("PUT", "/api/transactions/" + uid + "?version=" + revision(uid), in, 400);

    assertRefused(error, "UNKNOWN_REFERENCE", "splits[1].classifications[0].valueUid");
    assertEquals(before, snapshot());
  }

  // ---- replay ----------------------------------------------------------------------------------

  @Test
  void aReplayedPostWithTheSameValuesAnswersTheSameAndWithOthersIsUidInUse() throws Exception {
    String uid = Uid.next();
    ObjectNode[] header = {cv(who, alex), cv(trip, beach)};
    ObjectNode in = with(body(-100, with(line(-100), cv(who, sam))), header).put("uid", uid);
    JsonNode first = create(in);
    String before = snapshot();

    assertEquals(first, create(in));

    String path = "/api/accounts/" + chq + "/transactions";
    ObjectNode otherHeader = in.deepCopy();
    with(otherHeader, cv(who, alex), cv(trip, snow));
    ObjectNode otherLine = in.deepCopy();
    with((ObjectNode) otherLine.get("splits").get(0), cv(who, alex));
    ObjectNode none = in.deepCopy();
    none.remove("classifications");
    for (ObjectNode other : new ObjectNode[] {otherHeader, otherLine, none}) {
      JsonNode error = send("POST", path, other, 409);
      assertEquals("UID_IN_USE", error.get("code").asText(), other.toString());
    }
    assertEquals(before, snapshot());
  }

  // ---- OpenAPI ---------------------------------------------------------------------------------

  private static List<String> required(JsonNode schema) {
    List<String> out = new ArrayList<>();
    schema.path("required").forEach(n -> out.add(n.asText()));
    return out;
  }

  @Test
  void theOpenApiDescriptionListsClassificationsInAnswersAndAsOptionalInRequests()
      throws Exception {
    JsonNode schemas = get("/api/openapi.json", 200).get("components").get("schemas");

    for (String name : new String[] {"TxnDetail", "TxnSplitDetail"}) {
      JsonNode property = schemas.get(name).get("properties").get("classifications");
      assertNotNull(property, name + ".classifications");
      assertEquals("array", property.path("type").asText(), name + ": " + property);
    }
    for (String name : new String[] {"TxnInput", "TxnSplitInput"}) {
      JsonNode property = schemas.get(name).get("properties").get("classifications");
      assertNotNull(property, name + ".classifications");
      assertTrue(property.toString().contains("\"null\""), name + " is nullable: " + property);
      assertFalse(required(schemas.get(name)).contains("classifications"), name);
    }
    assertEquals(
        List.of("classificationUid", "valueUid"),
        required(schemas.get("AssignedClassificationInput")));
  }
}
