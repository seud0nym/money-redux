package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.LongNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Creating, editing and deleting investment transactions (issue 641) through the HTTP API.
 * Synthetic data, canary strings. Quantities are e8 (1 unit = 100_000_000), prices e10 (1 cent per
 * unit = 100_000_000).
 */
class InvestmentTxnWriteApiTest extends ScheduleApiTestBase {

  private static final long U = 100_000_000L; // one unit, e8

  private String shares; // investment account, no linked cash account
  private String bank;
  private String fund;

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    shares = account("CANARY_OTHER shares", "investment");
    bank = account("CANARY_CHEQUE", "bank");
    fund = security("CANARY_GROUP fund", "AUD");
  }

  // ---- seeding ---------------------------------------------------------------------------------

  private String security(String name, String currency) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values (?, 2, 0, 1)",
        currency);
    String uid = Uid.next();
    exec(
        "insert into security(uid, name, symbol, kind, currency_code)"
            + " values (?, ?, 'CANARY_HIDDEN', 'share', ?)",
        uid,
        name,
        currency);
    return uid;
  }

  private void relate(String accountUid, String relatedUid) throws SQLException {
    exec(
        "update account set related_account_id = ? where uid = ?",
        id("account", relatedUid),
        accountUid);
  }

  /** An investment transaction written straight to the tables, with no cash. */
  private String seed(
      String date, String activity, long quantityE8, long priceE10, long total, Integer mnyId)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void,"
            + " mny_id) values (?, ?, ?, 'investment', 0, 'uncleared', 0, ?)",
        uid,
        id("account", shares),
        date,
        mnyId);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, quantity_e8, price_e10,"
            + " total_cents) values (?, ?, ?, ?, ?, ?)",
        id("txn", uid),
        id("security", fund),
        activity,
        quantityE8,
        priceE10,
        total);
    return uid;
  }

  private void seedLot(String openUid, String date, long quantityE8, int mnyId)
      throws SQLException {
    exec(
        "insert into investment_lot(uid, account_id, security_id, open_txn_id, opened_on,"
            + " quantity_e8, mny_id) values (?, ?, ?, ?, ?, ?, ?)",
        Uid.next(),
        id("account", shares),
        id("security", fund),
        id("txn", openUid),
        date,
        quantityE8,
        mnyId);
  }

  private void seedDisposal(String lotOpenUid, String closeUid, String date, long quantityE8)
      throws SQLException {
    exec(
        "insert into lot_disposal(uid, lot_id, close_txn_id, closed_on, quantity_e8) values (?,"
            + " (select id from investment_lot where open_txn_id = ?), ?, ?, ?)",
        Uid.next(),
        id("txn", lotOpenUid),
        id("txn", closeUid),
        date,
        quantityE8);
  }

  // ---- bodies ----------------------------------------------------------------------------------

  /** Price in e10 for a price given in cents per unit. */
  private static long cents(long priceCents) {
    return priceCents * 100_000_000L;
  }

  /** A quantity or price as the API takes it. */
  private static String text(long scaled) {
    return Long.toString(scaled);
  }

  /** Any figure as the API takes it: a quantity or price as a string, cents as a number. */
  private static JsonNode figure(String field, long value) {
    return field.endsWith("Cents") ? LongNode.valueOf(value) : TextNode.valueOf(text(value));
  }

  private static ObjectNode with(ObjectNode body, String field, long value) {
    ObjectNode out = body.deepCopy();
    out.set(field, figure(field, value));
    return out;
  }

  private ObjectNode entry(String date, String activity) {
    return json.createObjectNode()
        .put("postedOn", date)
        .put("activity", activity)
        .put("currencyCode", "AUD");
  }

  /** A buy, sell or reinvestment without commission. */
  private ObjectNode trade(
      String date, String activity, long quantityE8, long priceE10, long total) {
    return entry(date, activity)
        .put("securityUid", fund)
        .put("quantityE8", text(quantityE8))
        .put("priceE10", text(priceE10))
        .put("priceCurrencyCode", "AUD")
        .put("totalCents", total);
  }

  private ObjectNode buy(String date, long units, long unitCents) {
    return trade(date, "buy", units * U, cents(unitCents), units * unitCents);
  }

  private ObjectNode sell(String date, long units, long unitCents) {
    return trade(date, "sell", units * U, cents(unitCents), units * unitCents);
  }

  private ObjectNode removal(String date, long units) {
    return entry(date, "remove_shares").put("securityUid", fund).put("quantityE8", text(units * U));
  }

  private ObjectNode income(String date, String activity, long total) {
    return entry(date, activity).put("totalCents", total);
  }

  /** A PUT body that changes nothing. */
  private ObjectNode asRead(String uid) throws Exception {
    JsonNode t = detail(uid);
    ObjectNode in = json.createObjectNode();
    for (String f :
        List.of(
            "postedOn",
            "activity",
            "securityUid",
            "quantityE8",
            "priceE10",
            "priceCurrencyCode",
            "commissionCents",
            "totalCents",
            "currencyCode",
            "memo",
            "clearedState",
            "voided")) {
      if (!isNull(t, f)) {
        in.set(f, t.get(f));
      }
    }
    return in;
  }

  private ObjectNode change(String uid, Consumer<ObjectNode> edit) throws Exception {
    ObjectNode in = asRead(uid);
    edit.accept(in);
    return in;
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
    assertEquals(status, r.statusCode(), method + " " + path + " " + body + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    if (status < 400) {
      assertChecksPass(method + " " + path);
    }
    return r.body().isEmpty() ? json.createObjectNode() : json.readTree(r.body());
  }

  private void assertChecksPass(String after) throws SQLException {
    List<String> views = new ArrayList<>();
    try (PreparedStatement ps =
            conn.prepareStatement(
                "select name from sqlite_master where type = 'view' and name like 'v\\_chk\\_%'"
                    + " escape '\\'");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        views.add(rs.getString(1));
      }
    }
    assertFalse(views.isEmpty(), "no check views found");
    for (String view : views) {
      assertEquals(0, count(view), view + " after " + after);
    }
  }

  private static String listPath(String accountUid) {
    return "/api/accounts/" + accountUid + "/investment-transactions";
  }

  private static String item(String uid) {
    return "/api/investment-transactions/" + uid;
  }

  private JsonNode create(String accountUid, ObjectNode in) throws Exception {
    return send("POST", listPath(accountUid), in, 201);
  }

  /** Creates in the investment account and gives the new uid. */
  private String made(ObjectNode in) throws Exception {
    return create(shares, in).get("uid").asText();
  }

  private JsonNode detail(String uid) throws Exception {
    return get(item(uid), 200);
  }

  private String versioned(String uid) throws Exception {
    return item(uid) + "?version=" + detail(uid).get("version").asLong();
  }

  private JsonNode put(String uid, ObjectNode in, int status) throws Exception {
    return send("PUT", versioned(uid), in, status);
  }

  private JsonNode delete(String uid, int status) throws Exception {
    return send("DELETE", versioned(uid), null, status);
  }

  private static void assertError(JsonNode e, String code, String field) {
    assertEquals(code, e.path("code").asText(), e.toString());
    if (field != null) {
      assertEquals(field, e.path("params").path("field").asText(), e.toString());
    }
  }

  /** The POST is refused and writes nothing. */
  private JsonNode refused(ObjectNode in, int status, String code, String field) throws Exception {
    String before = snapshot();
    JsonNode e = send("POST", listPath(shares), in, status);
    assertError(e, code, field);
    assertEquals(before, snapshot(), "nothing written");
    return e;
  }

  private void putTooSmall(String uid, ObjectNode in) throws Exception {
    String before = snapshot();
    assertError(put(uid, in, 409), "HOLDING_TOO_SMALL", null);
    assertEquals(before, snapshot(), "nothing written");
  }

  // ---- the database ----------------------------------------------------------------------------

  private String snapshot() throws SQLException {
    return queryString(
        "select coalesce((select group_concat(concat_ws('|', uid, account_id, posted_on,"
            + " amount_cents, cleared_state, is_void, memo, statement_id, revision), ';' order by"
            + " id) from txn), '') || '#' || coalesce((select group_concat(concat_ws('|', txn_id,"
            + " amount_cents, investment_txn_id), ';' order by id) from txn_split), '') || '#' ||"
            + " coalesce((select group_concat(concat_ws('|', txn_id, activity, security_id,"
            + " quantity_e8, price_e10, total_cents, commission_cents), ';' order by txn_id) from"
            + " investment_txn), '') || '#' || coalesce((select group_concat(concat_ws('|', id,"
            + " open_txn_id, quantity_e8, cost_cents), ';' order by id) from investment_lot), '')"
            + " || '#' || coalesce((select group_concat(concat_ws('|', lot_id, close_txn_id,"
            + " quantity_e8), ';' order by id) from lot_disposal), '')");
  }

  private record Cash(
      String accountUid, String txnUid, long amount, String date, String memo, boolean voided) {}

  /** The cash transaction of an activity as stored, or null. */
  private Cash cash(String uid) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "select a.uid, t.uid, s.amount_cents, t.posted_on, t.memo, t.is_void, t.amount_cents"
                + " from txn_split s join txn t on t.id = s.txn_id join account a on a.id ="
                + " t.account_id where s.investment_txn_id = (select id from txn where uid = ?)")) {
      ps.setString(1, uid);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        Cash c =
            new Cash(
                rs.getString(1),
                rs.getString(2),
                rs.getLong(3),
                rs.getString(4),
                rs.getString(5),
                rs.getBoolean(6));
        assertEquals(c.amount(), rs.getLong(7), "cash txn amount is its split's");
        assertFalse(rs.next(), "one cash split");
        return c;
      }
    }
  }

  private void assertCash(String uid, String accountUid, long amount) throws SQLException {
    Cash c = cash(uid);
    assertTrue(c != null, "no cash");
    assertEquals(accountUid, c.accountUid(), "cash account");
    assertEquals(amount, c.amount(), "cash amount");
  }

  private long amountOf(String txnUid) throws SQLException {
    return queryLong("select amount_cents from txn where uid = ?", txnUid);
  }

  private long revision(String txnUid) throws SQLException {
    return queryLong("select revision from txn where uid = ?", txnUid);
  }

  private String state(String txnUid) throws SQLException {
    return queryString("select cleared_state from txn where uid = ?", txnUid);
  }

  private boolean exists(String txnUid) throws SQLException {
    return queryLong("select count(*) from txn where uid = ?", txnUid) == 1;
  }

  private long lotQuantity(String openUid) throws SQLException {
    return queryLong(
        "select coalesce(sum(l.quantity_e8), 0) from investment_lot l join txn t on t.id ="
            + " l.open_txn_id where t.uid = ?",
        openUid);
  }

  private long taken(String openUid, String closeUid) throws SQLException {
    return queryLong(
        "select coalesce(sum(d.quantity_e8), 0) from lot_disposal d join investment_lot l on"
            + " l.id = d.lot_id join txn o on o.id = l.open_txn_id join txn c on c.id ="
            + " d.close_txn_id where o.uid = ? and c.uid = ?",
        openUid,
        closeUid);
  }

  private JsonNode holding() throws Exception {
    for (JsonNode a : get("/api/investments", 200).get("accounts")) {
      if (shares.equals(a.get("uid").asText())) {
        for (JsonNode h : a.get("holdings")) {
          if (fund.equals(h.get("securityUid").asText())) {
            return h;
          }
        }
      }
    }
    throw new AssertionError("holding not listed");
  }

  private void assertHolding(String method, long units, long cost, long realised) throws Exception {
    JsonNode h = holding();
    assertEquals(method, h.path("costMethod").asText(), h.toString());
    assertEquals(text(units * U), h.path("quantityE8").asText(), h.toString());
    assertEquals(cost, h.path("costBasisCents").asLong(), h.toString());
    assertEquals(realised, h.path("realisedGainCents").asLong(), h.toString());
  }

  // ---- 1. routes and detail --------------------------------------------------------------------

  @Test
  void aCreatedBuyAnswersWithItsDetailAndReadsBackTheSame() throws Exception {
    relate(shares, bank);
    ObjectNode in = buy("2024-02-29", 10, 1_000).put("commissionCents", 995);
    in.put("totalCents", 10_995).put("memo", "CANARY_MEMO").put("clearedState", "cleared");

    JsonNode d = create(shares, in);

    String uid = d.get("uid").asText();
    assertEquals(shares, d.get("accountUid").asText());
    assertEquals("2024-02-29", d.get("postedOn").asText());
    assertEquals("buy", d.get("activity").asText());
    assertEquals(fund, d.get("securityUid").asText());
    assertEquals("CANARY_GROUP fund", d.get("securityName").asText());
    assertEquals("CANARY_HIDDEN", d.get("symbol").asText());
    assertEquals(text(10 * U), d.get("quantityE8").textValue());
    assertEquals(text(cents(1_000)), d.get("priceE10").textValue());
    assertEquals("AUD", d.get("priceCurrencyCode").asText());
    assertEquals(995, d.get("commissionCents").asLong());
    assertTrue(isNull(d, "accruedInterestCents"));
    assertEquals(10_995, d.get("totalCents").asLong());
    assertEquals("AUD", d.get("currencyCode").asText());
    assertEquals("CANARY_MEMO", d.get("memo").asText());
    assertEquals("cleared", d.get("clearedState").asText());
    assertFalse(d.get("voided").asBoolean());
    assertFalse(d.get("imported").asBoolean());
    assertEquals(0, d.get("version").asLong());
    assertEquals(bank, d.get("cash").get("accountUid").asText());
    assertEquals("CANARY_CHEQUE", d.get("cash").get("accountName").asText());
    assertEquals(cash(uid).txnUid(), d.get("cash").get("txnUid").asText());
    assertEquals(d, detail(uid));
  }

  @Test
  void aUidThatIsNotAnInvestmentTransactionIsNotFoundOnEveryItemRoute() throws Exception {
    String ordinary = txn(bank, "2024-01-01", -100);
    for (String uid : List.of(ordinary, Uid.next(), "not-a-uid")) {
      assertError(send("GET", item(uid), null, 404), "NOT_FOUND", null);
      assertError(
          send("PUT", item(uid) + "?version=0", buy("2024-01-01", 1, 100), 404), "NOT_FOUND", null);
      assertError(send("DELETE", item(uid) + "?version=0", null, 404), "NOT_FOUND", null);
    }
    assertTrue(exists(ordinary));
  }

  // ---- 2. fields by activity -------------------------------------------------------------------

  /** R required, P required above zero, O optional, X refused, in the order of the contract. */
  @ParameterizedTest
  @CsvSource({
    "buy,R,P,R,O,R,out",
    "sell,R,P,R,O,R,in",
    "reinvest_dividend,R,P,R,O,R,none",
    "reinvest_interest,R,P,R,O,R,none",
    "reinvest_cap_gain_untaxed,R,P,R,O,R,none",
    "reinvest_cap_gain_tapered,R,P,R,O,R,none",
    "reinvest_cap_gain_taxed,R,P,R,O,R,none",
    "add_shares,R,P,O,X,R,none",
    "remove_shares,R,P,X,X,X,none",
    "return_of_capital,R,X,X,X,R,in",
    "dividend,O,X,X,X,R,in",
    "interest,O,X,X,X,R,in",
    "other_income,O,X,X,X,R,in",
    "cap_gain_untaxed,O,X,X,X,R,in",
    "cap_gain_tapered,O,X,X,X,R,in",
    "cap_gain_taxed,O,X,X,X,R,in",
    "other_expense,O,X,X,X,R,out"
  })
  void eachActivityRequiresAndRefusesItsFields(
      String activity,
      String security,
      String quantity,
      String price,
      String commission,
      String total,
      String cash)
      throws Exception {
    made(buy("2024-01-01", 100, 1_000));
    String[] fields = {"securityUid", "quantityE8", "priceE10", "commissionCents", "totalCents"};
    String[] rules = {security, quantity, price, commission, total};
    boolean priced = price.equals("R");
    ObjectNode valid = entry("2024-02-01", activity);
    if (!security.equals("X")) {
      valid.put("securityUid", fund);
    }
    if (quantity.equals("P")) {
      valid.put("quantityE8", text(2 * U));
    }
    if (priced) {
      valid.put("priceE10", text(cents(1_000))).put("priceCurrencyCode", "AUD");
    }
    if (total.equals("R")) {
      valid.put("totalCents", 2_000);
    }

    for (int i = 0; i < fields.length; i++) {
      String field = fields[i];
      ObjectNode in = valid.deepCopy();
      if (rules[i].equals("R") || rules[i].equals("P")) {
        in.remove(field);
        if (field.equals("priceE10")) {
          in.remove("priceCurrencyCode");
        }
        refused(in, 400, "BAD_REQUEST", field);
      }
      if (rules[i].equals("P")) {
        refused(with(valid, field, 0), 400, "BAD_REQUEST", field);
      }
      if (rules[i].equals("X")) {
        in = valid.deepCopy();
        if (field.equals("securityUid")) {
          in.put(field, fund);
        } else {
          in.set(field, figure(field, 100));
        }
        if (field.equals("priceE10")) {
          in.put("priceCurrencyCode", "AUD");
        }
        refused(in, 400, "BAD_REQUEST", field);
        if (!field.equals("priceE10")) {
          create(shares, with(valid, field, 0));
        }
      }
    }
    if (cash.equals("none")) {
      refused(valid.deepCopy().put("cashAccountUid", bank), 400, "BAD_REQUEST", "cashAccountUid");
    }

    JsonNode made = create(shares, valid);

    if (cash.equals("none")) {
      assertTrue(isNull(made, "cash"));
      assertEquals(null, cash(made.get("uid").asText()));
    } else {
      assertCash(made.get("uid").asText(), shares, cash.equals("in") ? 2_000 : -2_000);
    }
    if (activity.equals("remove_shares")) {
      assertTrue(isNull(made, "totalCents"));
    }
  }

  @Test
  void aRefusedPriceSentAsZeroCountsAsNotSent() throws Exception {
    create(shares, income("2024-01-01", "dividend", 100).put("priceE10", "0"));
  }

  @Test
  void optionalSecurityAndCommissionAndAZeroTotalForAddedSharesAreAccepted() throws Exception {
    made(income("2023-12-31", "dividend", 500).put("securityUid", fund));
    String added =
        made(
            entry("2024-01-01", "add_shares")
                .put("securityUid", fund)
                .put("quantityE8", text(U))
                .put("totalCents", 0));

    assertEquals(0, detail(added).get("totalCents").asLong());
    assertHolding("LOTS", 1, 0, 0);
  }

  @Test
  void negativeAmountsAreBadRequestsNamingTheField() throws Exception {
    for (String field : List.of("quantityE8", "priceE10", "commissionCents", "totalCents")) {
      refused(with(buy("2024-01-01", 1, 100), field, -1), 400, "BAD_REQUEST", field);
    }
  }

  @Test
  void quantitiesAndPricesBeyondTwoToThe53AreExactThereAndBack() throws Exception {
    long huge = 9_007_199_254_740_993L; // 2^53 + 1: a JavaScript number would lose the 1
    // 0.00000001 units at 900,719.9254740993, and the other way round: each comes to one cent.
    String dear = made(trade("2024-01-01", "buy", 1, huge, 1));
    String many = made(trade("2024-01-02", "buy", huge, 1, 1));

    assertEquals(text(huge), detail(dear).get("priceE10").textValue());
    assertEquals(text(huge), detail(many).get("quantityE8").textValue());
    put(dear, asRead(dear).put("memo", "CANARY_MEMO"), 200);
    assertEquals(text(huge), detail(dear).get("priceE10").textValue());
  }

  @Test
  void quantitiesAndPricesAreStringsAndCentsAreNumbersWithinTwoToThe53() throws Exception {
    for (String field : List.of("quantityE8", "priceE10")) {
      for (String bad : List.of("", "1.5", "1e3", "+1", "01", "-0", "9223372036854775808")) {
        refused(buy("2024-01-01", 1, 100).put(field, bad), 400, "BAD_REQUEST", field);
      }
      refused(buy("2024-01-01", 1, 100).put(field, 1), 400, "BAD_REQUEST", field);
    }
    for (String field : List.of("commissionCents", "totalCents")) {
      refused(buy("2024-01-01", 1, 100).put(field, "100"), 400, "BAD_REQUEST", field);
      refused(buy("2024-01-01", 1, 100).put(field, 1L << 53), 400, "BAD_REQUEST", field);
    }
  }

  @Test
  void malformedBodiesUnknownPropertiesAndClosedSetsAreRefused() throws Exception {
    refused(buy("2024-01-01", 1, 100).put("accruedInterestCents", 1), 400, "BAD_REQUEST", "body");
    refused(buy("2023-02-29", 1, 100), 400, "BAD_REQUEST", "postedOn");
    for (String activity :
        List.of(
            "short_sell",
            "cover_short",
            "transfer_in",
            "transfer_out",
            "transfer_in_short",
            "transfer_out_short",
            "CANARY_MEMO")) {
      refused(trade("2024-01-01", activity, U, cents(100), 100), 400, "BAD_REQUEST", "activity");
    }
    refused(
        buy("2024-01-01", 1, 100).put("clearedState", "reconciled"),
        400,
        "BAD_REQUEST",
        "clearedState");
    ObjectNode noCurrency = buy("2024-01-01", 1, 100);
    noCurrency.remove("currencyCode");
    refused(noCurrency, 400, "BAD_REQUEST", "currencyCode");
    ObjectNode noPriceCurrency = buy("2024-01-01", 1, 100);
    noPriceCurrency.remove("priceCurrencyCode");
    refused(noPriceCurrency, 400, "BAD_REQUEST", "priceCurrencyCode");
    refused(
        income("2024-01-01", "dividend", 100).put("priceCurrencyCode", "AUD"),
        400,
        "BAD_REQUEST",
        "priceCurrencyCode");
  }

  @Test
  void unknownReferencesAreNamedByField() throws Exception {
    refused(
        buy("2024-01-01", 1, 100).put("securityUid", Uid.next()),
        400,
        "UNKNOWN_REFERENCE",
        "securityUid");
    refused(
        buy("2024-01-01", 1, 100).put("cashAccountUid", Uid.next()),
        400,
        "UNKNOWN_REFERENCE",
        "cashAccountUid");
  }

  // ---- 3. arithmetic ---------------------------------------------------------------------------

  @Test
  void aTotalACentOffIsRefusedForBuyAndSellAndCommissionHasTheActivitysSign() throws Exception {
    made(buy("2024-01-01", 10, 1_000));
    for (String activity : List.of("buy", "sell")) {
      long right = activity.equals("buy") ? 2_150 : 1_850;
      long wrongSign = activity.equals("buy") ? 1_850 : 2_150;
      for (long total : new long[] {right - 1, right + 1, wrongSign}) {
        ObjectNode in = trade("2024-01-02", activity, 2 * U, cents(1_000), total);
        refused(in.put("commissionCents", 150), 400, "INVESTMENT_TOTAL_MISMATCH", null);
      }
      ObjectNode in = trade("2024-01-02", activity, 2 * U, cents(1_000), right);
      create(shares, in.put("commissionCents", 150));
    }
  }

  @Test
  void reinvestmentsAndAddedSharesAreCheckedWithCommissionAdded() throws Exception {
    refused(
        trade("2024-01-01", "reinvest_dividend", 2 * U, cents(100), 201),
        400,
        "INVESTMENT_TOTAL_MISMATCH",
        null);
    ObjectNode added = trade("2024-01-01", "add_shares", 2 * U, cents(100), 199);
    refused(added, 400, "INVESTMENT_TOTAL_MISMATCH", null);
    create(shares, added.put("totalCents", 200));
    ObjectNode reinvested = trade("2024-01-02", "reinvest_dividend", 2 * U, cents(100), 205);
    create(shares, reinvested.put("commissionCents", 5));
  }

  @Test
  void threeUnitsForOneHundredAcceptsTheRoundedPriceButNotACentEitherWay() throws Exception {
    long price = 333_333_333_333L; // 33.3333333333

    create(shares, trade("2024-01-31", "buy", 3 * U, price, 10_000));

    for (long total : new long[] {9_999, 10_001}) {
      refused(
          trade("2024-01-31", "buy", 3 * U, price, total), 400, "INVESTMENT_TOTAL_MISMATCH", null);
    }
  }

  @Test
  void theGrossIsRoundedHalfUpToTheCent() throws Exception {
    // 0.5 units at 0.25 = 12.5 cents.
    refused(
        trade("2024-01-01", "buy", U / 2, cents(25), 12), 400, "INVESTMENT_TOTAL_MISMATCH", null);
    create(shares, trade("2024-01-01", "buy", U / 2, cents(25), 13));
  }

  @Test
  void aQuantityThatIsWhatTheTotalAndPriceGiveIsAccepted() throws Exception {
    // 100.00 at 3,000,000.00 a unit is 0.00003333 units to 8 places; the gross of that is 99.99.
    long price = 3_000_000L * 10_000_000_000L;

    create(shares, trade("2024-12-31", "buy", 3_333, price, 10_000));

    refused(
        trade("2024-12-31", "buy", 3_332, price, 10_000), 400, "INVESTMENT_TOTAL_MISMATCH", null);
  }

  @Test
  void aLargeQuantityAcceptsTheRoundedPriceAndStillRefusesACentOff() throws Exception {
    // 300,000,000 units for 100,000,000.00: quantity x rounded price is a cent short.
    long quantity = 300_000_000L * U;
    long price = 3_333_333_333L; // 0.3333333333

    create(shares, trade("2024-01-01", "buy", quantity, price, 10_000_000_000L));

    refused(
        trade("2024-01-01", "buy", quantity, price, 10_000_000_001L),
        400,
        "INVESTMENT_TOTAL_MISMATCH",
        null);
  }

  @Test
  void anotherCurrencysSecurityIsNotCheckedButItsPriceCurrencyMustMatch() throws Exception {
    String foreign = security("CANARY_USD fund", "USD");
    ObjectNode in = buy("2024-01-01", 2, 100).put("securityUid", foreign).put("totalCents", 777);

    JsonNode e = refused(in, 409, "SECURITY_CURRENCY_CHANGED", "priceCurrencyCode");
    assertEquals("USD", e.get("params").get("currency").asText());

    create(shares, in.put("priceCurrencyCode", "USD"));
  }

  @Test
  void aBodyInAnotherCurrencyThanTheAccountsIsRefused() throws Exception {
    JsonNode e =
        refused(
            buy("2024-01-01", 1, 100).put("currencyCode", "USD"),
            409,
            "ACCOUNT_CURRENCY_CHANGED",
            "currencyCode");

    assertEquals("AUD", e.get("params").get("currency").asText());
  }

  @Test
  void aPutThatLeavesTheFiguresAloneIsNotChecked() throws Exception {
    String uid = seed("2024-01-01", "buy", 2 * U, cents(100), 999, null);

    put(uid, change(uid, b -> b.put("memo", "CANARY_MEMO")), 200);

    assertEquals("CANARY_MEMO", detail(uid).get("memo").asText());
    assertError(
        put(uid, change(uid, b -> b.put("totalCents", 998)), 400),
        "INVESTMENT_TOTAL_MISMATCH",
        null);
  }

  // ---- 4. cash ---------------------------------------------------------------------------------

  @Test
  void theCashGoesToTheLinkedAccountNamedByEitherSide() throws Exception {
    relate(shares, bank);
    String first = made(buy("2024-01-01", 1, 500));
    assertCash(first, bank, -500);
    assertEquals(0, amountOf(first));

    exec("update account set related_account_id = null where uid = ?", shares);
    relate(bank, shares);
    String second = made(sell("2024-01-02", 1, 700));
    assertCash(second, bank, 700);
    assertEquals(0, amountOf(second));

    String savings = account("CANARY_SAVINGS", "bank");
    relate(shares, savings);
    assertCash(made(income("2024-01-03", "dividend", 40)), savings, 40);
  }

  @Test
  void theCashStaysInTheInvestmentAccountWhenNoLinkedAccountCanBeUsed() throws Exception {
    assertCash(made(income("2024-01-01", "interest", 40)), shares, 40);

    relate(shares, bank);
    exec("update account set closed_on = '2024-01-01' where uid = ?", bank);
    String closed = made(income("2024-01-02", "other_expense", 40));
    assertCash(closed, shares, -40);
    assertEquals(closed, cash(closed).txnUid());

    String asset = account("CANARY_CARD", "asset");
    exec("update account set is_value_only = 1 where uid = ?", asset);
    relate(shares, asset);
    assertCash(made(income("2024-01-03", "dividend", 40)), shares, 40);
  }

  @Test
  void aNamedCashAccountWinsAndOneOfAnotherCurrencyIsRefused() throws Exception {
    relate(shares, bank);
    String savings = account("CANARY_SAVINGS", "bank");
    String uid = made(buy("2024-01-01", 1, 500).put("cashAccountUid", savings));
    assertCash(uid, savings, -500);

    assertCash(made(buy("2024-01-02", 1, 500).put("cashAccountUid", shares)), shares, -500);

    String foreign = account("CANARY_USD", "bank", "USD");
    refused(
        buy("2024-01-03", 1, 500).put("cashAccountUid", foreign),
        400,
        "INVESTMENT_CASH_CURRENCY",
        "cashAccountUid");
    assertError(
        put(uid, asRead(uid).put("cashAccountUid", foreign), 400),
        "INVESTMENT_CASH_CURRENCY",
        "cashAccountUid");
    assertCash(uid, savings, -500);
  }

  @Test
  void aPutWithoutACashAccountKeepsItAndWithAnotherMovesIt() throws Exception {
    relate(shares, bank);
    String savings = account("CANARY_SAVINGS", "bank");
    String uid = made(buy("2024-01-01", 1, 500));
    relate(shares, savings);

    put(uid, change(uid, b -> b.put("priceE10", text(cents(600))).put("totalCents", 600)), 200);
    assertCash(uid, bank, -600);

    put(uid, asRead(uid).put("cashAccountUid", savings), 200);
    assertCash(uid, savings, -600);
    assertEquals(
        0, queryLong("select count(*) from txn where account_id = ?", id("account", bank)));

    put(uid, asRead(uid).put("cashAccountUid", shares), 200);
    assertCash(uid, shares, -600);
    assertEquals(-600, amountOf(uid));
    assertEquals(1, count("txn"));

    put(uid, asRead(uid).put("cashAccountUid", bank), 200);
    assertCash(uid, bank, -600);
    assertEquals(0, amountOf(uid));
  }

  @Test
  void theCashAmountFollowsTheActivityAndItsDirection() throws Exception {
    relate(shares, bank);
    made(buy("2023-12-31", 10, 100));
    String uid = made(buy("2024-01-01", 1, 500));

    put(uid, change(uid, b -> b.put("activity", "sell")), 200);

    assertCash(uid, bank, 500);
  }

  @Test
  void theDateAndMemoFollowOnlyWhileTheyMatchTheActivitysAndTheStateIsItsOwn() throws Exception {
    relate(shares, bank);
    String uid = made(buy("2024-01-31", 1, 500).put("memo", "CANARY_MEMO one"));
    String cashUid = cash(uid).txnUid();
    assertEquals("2024-01-31", cash(uid).date());
    assertEquals("CANARY_MEMO one", cash(uid).memo());
    assertEquals("uncleared", state(cashUid));

    exec("update txn set cleared_state = 'cleared' where uid = ?", cashUid);
    put(uid, asRead(uid).put("postedOn", "2024-02-01").put("memo", "CANARY_MEMO two"), 200);
    assertEquals("2024-02-01", cash(uid).date());
    assertEquals("CANARY_MEMO two", cash(uid).memo());
    assertEquals("cleared", state(cashUid));

    exec("update txn set posted_on = '2024-02-05', memo = 'CANARY_LINE' where uid = ?", cashUid);
    put(uid, asRead(uid).put("postedOn", "2024-03-01").put("memo", "CANARY_MEMO three"), 200);
    assertEquals("2024-02-05", cash(uid).date());
    assertEquals("CANARY_LINE", cash(uid).memo());
    assertEquals("cleared", state(cashUid));
  }

  @Test
  void voidingVoidsTheCashAndUnvoidingBringsItBack() throws Exception {
    relate(shares, bank);
    String uid = made(buy("2024-01-01", 1, 500).put("voided", true));
    assertTrue(cash(uid).voided());

    put(uid, asRead(uid).put("voided", false), 200);
    assertFalse(cash(uid).voided());

    put(uid, asRead(uid).put("voided", true), 200);
    assertTrue(cash(uid).voided());
    assertTrue(detail(uid).get("voided").asBoolean());
  }

  @Test
  void changingToAnActivityWithoutCashRemovesIt() throws Exception {
    relate(shares, bank);
    String linked = made(buy("2024-01-01", 2, 500));
    String linkedCash = cash(linked).txnUid();
    String own = made(buy("2024-01-02", 2, 500).put("cashAccountUid", shares));

    for (String uid : List.of(linked, own)) {
      put(uid, asRead(uid).put("activity", "reinvest_dividend"), 200);
      assertEquals(null, cash(uid));
      assertTrue(isNull(detail(uid), "cash"));
      assertEquals(0, amountOf(uid));
    }
    assertFalse(exists(linkedCash));
  }

  @Test
  void deletingRemovesTheActivityAndItsCash() throws Exception {
    relate(shares, bank);
    String linked = made(buy("2024-01-01", 1, 500));
    String linkedCash = cash(linked).txnUid();
    String own = made(income("2024-01-02", "dividend", 40).put("cashAccountUid", shares));

    delete(linked, 204);
    delete(own, 204);

    assertEquals(0, count("txn"));
    assertEquals(0, count("txn_split"));
    assertEquals(0, count("investment_txn"));
    assertEquals(0, count("investment_lot"));
    assertFalse(exists(linkedCash));
    get(item(linked), 404);
  }

  @Test
  void anImportedActivityWithoutCashStaysWithoutOnAPut() throws Exception {
    relate(shares, bank);
    String uid = seed("2024-01-01", "buy", 2 * U, cents(100), 200, 901);

    JsonNode d =
        put(uid, asRead(uid).put("priceE10", text(cents(150))).put("totalCents", 300), 200);

    assertTrue(d.get("imported").asBoolean());
    assertTrue(isNull(d, "cash"));
    assertEquals(null, cash(uid));
    assertEquals(1, count("txn"));
  }

  @Test
  void theOrdinaryTransactionRoutesStillRefuseTheActivityAndItsCash() throws Exception {
    relate(shares, bank);
    String uid = made(income("2024-01-01", "dividend", 40));
    String before = snapshot();

    for (String t : List.of(uid, cash(uid).txnUid())) {
      String path = "/api/transactions/" + t + "?version=" + revision(t);
      assertError(send("DELETE", path, null, 409), "INVESTMENT_TXN", null);
      ObjectNode in =
          json.createObjectNode()
              .put("postedOn", "2024-01-01")
              .put("amountCents", 1)
              .put("currencyCode", "AUD");
      in.putArray("splits").addObject().put("amountCents", 1);
      assertError(send("PUT", path, in, 409), "INVESTMENT_TXN", null);
    }
    assertEquals(before, snapshot());
  }

  // ---- 5. accounts, version and retry ----------------------------------------------------------

  @Test
  void onlyAnInvestmentAccountThatIsNotValueOnlyTakesThem() throws Exception {
    String valueOnly = account("CANARY_WALLET", "investment");
    exec("update account set is_value_only = 1 where uid = ?", valueOnly);

    for (String a : List.of(bank, valueOnly)) {
      assertError(
          send("POST", listPath(a), buy("2024-01-01", 1, 100), 409),
          "NOT_INVESTMENT_ACCOUNT",
          null);
    }
    assertError(
        send("POST", listPath(Uid.next()), buy("2024-01-01", 1, 100), 404), "NOT_FOUND", null);
    assertEquals(0, count("txn"));
  }

  @Test
  void aStaleVersionIsRefusedAndAnUnchangedPutKeepsTheVersion() throws Exception {
    relate(shares, bank);
    String uid = made(buy("2024-01-01", 1, 500));
    String cashUid = cash(uid).txnUid();
    long cashRevision = revision(cashUid);

    JsonNode same = put(uid, asRead(uid), 200);
    assertEquals(0, same.get("version").asLong());
    assertEquals(cashRevision, revision(cashUid));

    JsonNode changed =
        put(uid, asRead(uid).put("priceE10", text(cents(600))).put("totalCents", 600), 200);
    long version = changed.get("version").asLong();
    assertNotEquals(0, version);
    JsonNode row = send("GET", listPath(shares), null, 200).get("rows").get(0);
    assertEquals(version, row.get("version").asLong());
    assertNotEquals(cashRevision, revision(cashUid));

    String before = snapshot();
    assertError(send("PUT", item(uid) + "?version=0", asRead(uid), 409), "STALE", null);
    assertError(send("DELETE", item(uid) + "?version=0", null, 409), "STALE", null);
    assertEquals(before, snapshot());
  }

  @Test
  void aRetriedCreateAnswersTheSameAndWritesNothingUntilTheUidIsUsedUp() throws Exception {
    relate(shares, bank);
    String uid = Uid.next();
    ObjectNode in = buy("2024-01-01", 1, 500).put("uid", uid);
    JsonNode first = create(shares, in);
    assertEquals(uid, first.get("uid").asText());
    String before = snapshot();

    assertEquals(first, create(shares, in));
    assertEquals(before, snapshot());
    assertError(
        send("POST", listPath(shares), in.deepCopy().put("postedOn", "2024-01-02"), 409),
        "UID_IN_USE",
        null);
    assertEquals(before, snapshot());

    put(uid, asRead(uid).put("memo", "CANARY_MEMO"), 200);
    refused(in, 409, "UID_IN_USE", null);
    delete(uid, 204);
    refused(in, 409, "UID_IN_USE", null);
  }

  // ---- 6. reconciled ---------------------------------------------------------------------------

  /** Ticks the cash transaction and finishes a statement over it. Gives the statement's uid. */
  private String reconcile(String accountUid, String cashUid) throws Exception {
    exec("update txn set cleared_state = 'cleared' where uid = ?", cashUid);
    ObjectNode in =
        json.createObjectNode()
            .put("statementOn", "2024-12-31")
            .put("openingBalanceCents", 0)
            .put("closingBalanceCents", amountOf(cashUid))
            .put("currencyCode", "AUD");
    JsonNode s =
        send("POST", "/api/accounts/" + accountUid + "/statements", in, 201).get("statement");
    String uid = s.get("uid").asText();
    String path = "/api/statements/" + uid + "/finish?version=" + s.get("version").asLong();
    send("POST", path, null, 200);
    assertEquals("reconciled", state(cashUid));
    return uid;
  }

  private String statementStatus(String uid) throws SQLException {
    return queryString("select status from statement where uid = ?", uid);
  }

  /** Sends without an answer, checks the question and that nothing changed, then confirms. */
  private void confirmed(String method, String uid, ObjectNode in, String accountUid, int status)
      throws Exception {
    String path = versioned(uid);
    String before = snapshot();
    JsonNode e = send(method, path, in, 409);
    assertEquals("TXN_RECONCILED", e.get("code").asText(), e.toString());
    JsonNode p = e.get("params");
    assertEquals("1", p.get("count").asText());
    assertEquals("0", p.get("withoutStatement").asText());
    assertEquals("2024-12-31", p.get("statementOn").asText());
    assertEquals(accountUid, p.get("accountUid").asText());
    assertEquals(before, snapshot(), "nothing written by the question");
    send(method, path + "&confirmReconciled=" + p.get("confirm").asText(), in, status);
  }

  @Test
  void changingTheAmountOfAReconciledCashAsksAndReopensItsStatement() throws Exception {
    relate(shares, bank);
    String uid = made(buy("2024-01-01", 1, 500));
    String cashUid = cash(uid).txnUid();
    String statement = reconcile(bank, cashUid);

    confirmed(
        "PUT",
        uid,
        asRead(uid).put("priceE10", text(cents(600))).put("totalCents", 600),
        bank,
        200);

    assertEquals("open", statementStatus(statement));
    assertCash(uid, bank, -600);
  }

  @Test
  void voidingDeletingOrMovingAReconciledCashAsks() throws Exception {
    relate(shares, bank);
    String savings = account("CANARY_SAVINGS", "bank");
    String card = account("CANARY_CARD", "credit_card");

    String voided = made(buy("2024-01-01", 1, 500));
    String s1 = reconcile(bank, cash(voided).txnUid());
    confirmed("PUT", voided, asRead(voided).put("voided", true), bank, 200);
    assertEquals("open", statementStatus(s1));
    assertTrue(cash(voided).voided());

    String deleted = made(buy("2024-01-02", 1, 500).put("cashAccountUid", savings));
    String deletedCash = cash(deleted).txnUid();
    String s2 = reconcile(savings, deletedCash);
    confirmed("DELETE", deleted, null, savings, 204);
    assertEquals("open", statementStatus(s2));
    assertFalse(exists(deletedCash));

    String moved = made(buy("2024-01-03", 1, 500).put("cashAccountUid", card));
    String s3 = reconcile(card, cash(moved).txnUid());
    confirmed("PUT", moved, asRead(moved).put("cashAccountUid", shares), card, 200);
    assertEquals("open", statementStatus(s3));
    assertCash(moved, shares, -500);
  }

  @Test
  void changingTheMemoOrDateOfAReconciledCashAsksNothing() throws Exception {
    relate(shares, bank);
    String uid = made(buy("2024-01-01", 1, 500));
    String cashUid = cash(uid).txnUid();
    String statement = reconcile(bank, cashUid);

    put(uid, asRead(uid).put("memo", "CANARY_MEMO").put("postedOn", "2024-01-02"), 200);

    assertEquals("done", statementStatus(statement));
    assertEquals("reconciled", state(cashUid));
    assertEquals("2024-01-02", cash(uid).date());
  }

  @Test
  void aReconciledCashOnNoStatementIsCountedAsWithoutOne() throws Exception {
    String uid = made(buy("2024-01-01", 1, 500));
    exec("update txn set cleared_state = 'reconciled' where uid = ?", uid);
    String path = versioned(uid);

    JsonNode e = send("DELETE", path, null, 409);

    assertEquals("TXN_RECONCILED", e.get("code").asText(), e.toString());
    assertEquals("1", e.get("params").get("count").asText());
    assertEquals("1", e.get("params").get("withoutStatement").asText());
    send(
        "DELETE",
        path + "&confirmReconciled=" + e.get("params").get("confirm").asText(),
        null,
        204);
    assertEquals(0, count("txn"));
  }

  // ---- 7. holding too small --------------------------------------------------------------------

  @Test
  void sellingOrRemovingMoreThanIsHeldIsRefusedAndExactlyAllIsNot() throws Exception {
    made(buy("2024-01-01", 10, 100));
    refused(sell("2024-02-01", 11, 100), 409, "HOLDING_TOO_SMALL", null);
    refused(removal("2024-02-01", 11), 409, "HOLDING_TOO_SMALL", null);
    refused(
        trade("2024-02-01", "sell", 10 * U + 1, cents(100), 1_000), 409, "HOLDING_TOO_SMALL", null);

    made(sell("2024-02-01", 10, 100));
  }

  @Test
  void aRefusalDoesNotGiveTheFiguresAway() throws Exception {
    // 9,876,543 units at 7.77, and the same with the total a cent off.
    ObjectNode sale = sell("2024-02-01", 9_876_543, 777);
    JsonNode tooSmall = refused(sale, 409, "HOLDING_TOO_SMALL", null);
    long total = sale.get("totalCents").asLong();
    JsonNode mismatch =
        refused(sale.put("totalCents", total + 1), 400, "INVESTMENT_TOTAL_MISMATCH", null);
    for (String text :
        List.of(
            tooSmall.toString(), mismatch.toString(), logBuffer.toString(StandardCharsets.UTF_8))) {
      assertFalse(text.contains("9876543"), "no quantity");
      assertFalse(text.contains(String.valueOf(total)), "no total");
    }
  }

  @Test
  void aBackDatedSaleIsCountedOnItsDayWithThatDaysPurchasesFirst() throws Exception {
    made(buy("2024-03-01", 10, 100));
    refused(sell("2024-02-29", 1, 100), 409, "HOLDING_TOO_SMALL", null);
    // Same day as the purchase.
    made(sell("2024-03-01", 10, 100));

    // All sold on 2024-03-01: a sale on a later day has nothing, even with a later purchase.
    made(buy("2024-05-01", 5, 100));
    refused(sell("2024-04-01", 1, 100), 409, "HOLDING_TOO_SMALL", null);
  }

  @Test
  void deletingVoidingLoweringOrMovingAPurchaseThatASaleNeedsIsRefused() throws Exception {
    String bought = made(buy("2024-01-01", 10, 100));
    made(sell("2024-02-01", 8, 100));
    String other = security("CANARY_BILLS fund", "AUD");

    String before = snapshot();
    assertError(delete(bought, 409), "HOLDING_TOO_SMALL", null);
    assertEquals(before, snapshot());
    putTooSmall(bought, asRead(bought).put("voided", true));
    putTooSmall(bought, asRead(bought).put("quantityE8", text(7 * U)).put("totalCents", 700));
    putTooSmall(bought, asRead(bought).put("postedOn", "2024-02-02"));
    putTooSmall(bought, asRead(bought).put("securityUid", other));
    putTooSmall(bought, asRead(bought).put("activity", "sell"));

    // Still enough for the sale, and on its day.
    put(bought, asRead(bought).put("quantityE8", text(8 * U)).put("totalCents", 800), 200);
    put(bought, asRead(bought).put("postedOn", "2024-02-01"), 200);
  }

  @Test
  void anAlreadyNegativeHoldingMayOnlyImproveAndVoidAndShortsDoNotCount() throws Exception {
    String oversold = seed("2024-02-01", "sell", 5 * U, cents(100), 500, 902);
    seed("2024-01-01", "short_sell", 50 * U, cents(100), 5_000, 903);
    made(sell("2024-03-01", 9, 100).put("voided", true));

    made(buy("2024-01-15", 2, 100));
    refused(sell("2024-03-01", 1, 100), 409, "HOLDING_TOO_SMALL", null);
    put(oversold, asRead(oversold).put("quantityE8", text(4 * U)).put("totalCents", 400), 200);
    putTooSmall(oversold, asRead(oversold).put("quantityE8", text(6 * U)).put("totalCents", 600));
  }

  // ---- 8. tax lots -----------------------------------------------------------------------------

  @Test
  void aSaleTakesTheOldestLotsFirstAcrossAYearEnd() throws Exception {
    String old = made(buy("2023-12-31", 10, 1_000));
    String young = made(buy("2024-01-01", 10, 2_000));
    String sold = made(sell("2024-02-29", 15, 3_000));

    assertEquals(10 * U, lotQuantity(old));
    assertEquals(10 * U, lotQuantity(young));
    assertEquals(10 * U, taken(old, sold));
    assertEquals(5 * U, taken(young, sold));
    assertHolding("LOTS", 5, 10_000, 25_000);
  }

  @Test
  void aBackDatedPurchaseReworksTheLots() throws Exception {
    String first = made(buy("2024-01-31", 10, 1_000));
    String second = made(buy("2024-02-29", 10, 2_000));
    String sold = made(sell("2024-03-31", 15, 3_000));

    String earlier = made(buy("2023-12-31", 10, 500));

    assertEquals(10 * U, taken(earlier, sold));
    assertEquals(5 * U, taken(first, sold));
    assertEquals(0, taken(second, sold));
    assertHolding("LOTS", 15, 25_000, 35_000);
  }

  @Test
  void editingVoidingAndDeletingReworkTheLots() throws Exception {
    String first = made(buy("2024-01-01", 10, 1_000));
    String second = made(buy("2024-02-01", 10, 2_000));
    String sold = made(sell("2024-03-01", 15, 3_000));

    put(sold, asRead(sold).put("quantityE8", text(5 * U)).put("totalCents", 15_000), 200);
    assertEquals(5 * U, taken(first, sold));
    assertEquals(0, taken(second, sold));
    assertHolding("LOTS", 15, 25_000, 10_000);

    put(first, asRead(first).put("postedOn", "2024-02-15"), 200);
    assertEquals(5 * U, taken(second, sold));
    assertEquals(0, taken(first, sold));
    assertHolding("LOTS", 15, 20_000, 5_000);

    put(sold, asRead(sold).put("voided", true), 200);
    assertEquals(0, count("lot_disposal"));
    assertHolding("LOTS", 20, 30_000, 0);

    delete(second, 204);
    assertEquals(0, lotQuantity(second));
    assertHolding("LOTS", 10, 10_000, 0);

    delete(sold, 204);
    delete(first, 204);
    assertEquals(0, count("investment_lot"));
    assertEquals(0, count("lot_disposal"));
  }

  /** Two Money purchases and a Money sale that Money took from the newer lot. */
  private String[] seedMoneyHolding() throws SQLException {
    String a = seed("2024-01-01", "buy", 10 * U, cents(1_000), 10_000, 911);
    String b = seed("2024-02-01", "buy", 10 * U, cents(2_000), 20_000, 912);
    String s = seed("2024-03-01", "sell", 4 * U, cents(3_000), 12_000, 913);
    seedLot(a, "2024-01-01", 10 * U, 921);
    seedLot(b, "2024-02-01", 10 * U, 922);
    seedDisposal(b, s, "2024-03-01", 4 * U);
    return new String[] {a, b, s};
  }

  @Test
  void moneysLotsStayWhileOnlyTheAppsEntriesChange() throws Exception {
    String[] money = seedMoneyHolding();

    String sold = made(sell("2024-04-01", 12, 3_000));

    assertEquals(4 * U, taken(money[1], money[2]));
    assertEquals(0, taken(money[0], money[2]));
    assertEquals(10 * U, taken(money[0], sold));
    assertEquals(2 * U, taken(money[1], sold));
    assertHolding("LOTS", 4, 8_000, 26_000);

    String earlier = made(buy("2023-12-31", 10, 500));
    assertEquals(4 * U, taken(money[1], money[2]));
    delete(sold, 204);
    delete(earlier, 204);
    assertEquals(4 * U, taken(money[1], money[2]));
    assertEquals(1, count("lot_disposal"));
    assertEquals(2, queryLong("select count(*) from investment_lot where mny_id is not null"));
  }

  @Test
  void changingAMoneyEntrysQuantityReworksAllTheLotsFirstInFirstOut() throws Exception {
    String[] money = seedMoneyHolding();

    put(money[2], asRead(money[2]).put("quantityE8", text(5 * U)).put("totalCents", 15_000), 200);

    assertEquals(5 * U, taken(money[0], money[2]));
    assertEquals(0, taken(money[1], money[2]));
    assertHolding("LOTS", 15, 25_000, 10_000);
  }

  @Test
  void deletingAMoneyEntryReworksAllTheLotsFirstInFirstOut() throws Exception {
    String[] money = seedMoneyHolding();
    String sold = made(sell("2024-04-01", 3, 3_000));

    delete(money[2], 204);

    assertEquals(3 * U, taken(money[0], sold));
    assertEquals(0, taken(money[1], sold));
    assertHolding("LOTS", 17, 27_000, 6_000);
  }

  @Test
  void whatAVoidMoneySaleClosedIsOpenForALaterSale() throws Exception {
    String[] money = seedMoneyHolding();
    // Money's void sale closed units of the first purchase.
    exec("update txn set is_void = 1 where uid = ?", money[2]);
    exec(
        "update lot_disposal set lot_id = (select id from investment_lot where open_txn_id = ?)",
        id("txn", money[0]));

    String sold = made(sell("2024-04-01", 10, 3_000));

    assertEquals(10 * U, taken(money[0], sold));
    assertEquals(0, taken(money[1], sold));
    assertHolding("LOTS", 10, 20_000, 20_000);
  }

  @Test
  void aVoidMoneyPurchaseMovedToAnotherSecurityLeavesNoLotBehindAndCanBeDeleted() throws Exception {
    String bought = seed("2024-01-01", "buy", 10 * U, cents(1_000), 10_000, 951);
    seedLot(bought, "2024-01-01", 10 * U, 952);
    exec("update txn set is_void = 1 where uid = ?", bought);

    put(bought, asRead(bought).put("securityUid", security("CANARY_BILLS fund", "AUD")), 200);

    assertEquals(0, count("investment_lot"));
    delete(bought, 204);
  }

  @Test
  void accruedInterestIsKeptWhateverTheActivityBecomes() throws Exception {
    // 10 at 10.00 and 1.50 of interest.
    String bought = seed("2024-01-01", "buy", 10 * U, cents(1_000), 10_150, 961);
    exec(
        "update investment_txn set accrued_interest_cents = 150 where txn_id = ?",
        id("txn", bought));

    // It is no part of the total of units added.
    ObjectNode added = asRead(bought).put("activity", "add_shares").put("totalCents", 10_000);
    assertEquals(150, put(bought, added, 200).get("accruedInterestCents").asLong());
    ObjectNode again = asRead(bought).put("activity", "buy");
    assertError(put(bought, again, 400), "INVESTMENT_TOTAL_MISMATCH", null);
    JsonNode back = put(bought, again.put("totalCents", 10_150), 200);
    assertEquals(150, back.get("accruedInterestCents").asLong());
  }

  @Test
  void aHoldingWhoseLotsDoNotAccountForItStaysOnAverageCost() throws Exception {
    String imported = seed("2024-01-01", "buy", 10 * U, cents(1_000), 10_000, 931);

    String bought = made(buy("2024-02-01", 10, 2_000));
    made(sell("2024-03-01", 5, 3_000));

    assertEquals("AVERAGE", holding().get("costMethod").asText());
    assertEquals(0, count("investment_lot"));
    assertEquals(0, count("lot_disposal"));
    put(imported, asRead(imported).put("postedOn", "2024-01-02"), 200);
    delete(bought, 204);
    assertEquals("AVERAGE", holding().get("costMethod").asText());
    assertEquals(0, count("investment_lot"));
  }

  // ---- 9. stored kinds the app does not write --------------------------------------------------

  @Test
  void shortSalesAndShareTransfersCanBeReadButNotChangedOrDeleted() throws Exception {
    int mnyId = 940;
    for (String activity :
        List.of(
            "short_sell",
            "cover_short",
            "transfer_in",
            "transfer_out",
            "transfer_in_short",
            "transfer_out_short")) {
      String uid = seed("2024-01-01", activity, U, cents(100), 100, ++mnyId);

      assertEquals(activity, detail(uid).get("activity").asText());
      String before = snapshot();
      assertError(put(uid, buy("2024-01-01", 1, 100), 409), "INVESTMENT_TXN", null);
      assertError(delete(uid, 409), "INVESTMENT_TXN", null);
      assertEquals(before, snapshot());
    }
  }
}
