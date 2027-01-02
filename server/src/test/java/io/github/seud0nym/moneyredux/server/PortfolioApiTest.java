package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The investment portfolio (GET /api/portfolio, issue 386) over a seeded book with an AUD base
 * currency. Synthetic data, canary strings. Quantities are e8, prices e10 (1 cent per unit of a
 * two-decimal currency is 10^8). Dates are well before the real today, which the investments read
 * uses for prices and splits.
 */
class PortfolioApiTest extends ScheduleApiTestBase {

  private static final long U = 100_000_000L; // one unit, e8
  private static final Map<String, Integer> MINOR = Map.of("AUD", 2, "USD", 2, "JPY", 0, "KWD", 3);

  private int names;

  @BeforeEach
  void seedBook() throws SQLException {
    currency("AUD");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
  }

  // ---- seeding helpers -------------------------------------------------------------------------

  private void currency(String code) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values (?, ?, 0, 1)",
        code,
        MINOR.get(code));
  }

  private String accountOfKind(String kind, String currency) throws SQLException {
    currency(currency);
    return account("CANARY_SHARES_" + ++names, kind, currency);
  }

  private String investment() throws SQLException {
    return accountOfKind("investment", "AUD");
  }

  private String investment(String currency) throws SQLException {
    return accountOfKind("investment", currency);
  }

  private String bank() throws SQLException {
    return accountOfKind("bank", "AUD");
  }

  private String valueOnly(String kind, String currency, long balanceCents) throws SQLException {
    String uid = accountOfKind(kind, currency);
    exec("update account set is_value_only = 1 where uid = ?", uid);
    txn(uid, "2024-01-01", balanceCents);
    return uid;
  }

  private void closeAccount(String uid) throws SQLException {
    exec("update account set closed_on = '2024-12-31' where uid = ?", uid);
  }

  /** Sets {@code from}'s related_account_id to {@code to}. */
  private void link(String from, String to) throws SQLException {
    exec("update account set related_account_id = ? where uid = ?", id("account", to), from);
  }

  private String security(String name, String currency) throws SQLException {
    currency(currency);
    String uid = Uid.next();
    exec(
        "insert into security(uid, name, symbol, kind, currency_code)"
            + " values (?, ?, null, 'share', ?)",
        uid,
        name,
        currency);
    return uid;
  }

  private String security(String name) throws SQLException {
    return security(name, "AUD");
  }

  private void price(String securityUid, String date, long priceE10) throws SQLException {
    exec(
        "insert into security_price(security_id, as_of, price_e10, source)"
            + " values (?, ?, ?, 'import')",
        id("security", securityUid),
        date,
        priceE10);
  }

  /** A price on 2024-07-01 in cents per unit, for a two-decimal currency. */
  private void priceCents(String securityUid, long cents) throws SQLException {
    price(securityUid, "2024-07-01", cents * 100_000_000L);
  }

  private void stockSplit(String securityUid, String date, long newUnits, long oldUnits)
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

  private String inv(
      String accountUid,
      String date,
      String securityUid,
      String activity,
      long quantityE8,
      int isVoid)
      throws SQLException {
    String uid = txn(accountUid, date, 0, isVoid);
    exec("update txn set kind = 'investment' where uid = ?", uid);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, quantity_e8, total_cents)"
            + " values (?, ?, ?, ?, 0)",
        id("txn", uid),
        id("security", securityUid),
        activity,
        quantityE8);
    return uid;
  }

  private String inv(
      String accountUid, String date, String securityUid, String activity, long quantityE8)
      throws SQLException {
    return inv(accountUid, date, securityUid, activity, quantityE8, 0);
  }

  private long lot(
      String accountUid,
      String securityUid,
      String openTxnUid,
      String openedOn,
      long quantityE8,
      Long costCents)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into investment_lot(uid, account_id, security_id, open_txn_id, opened_on,"
            + " quantity_e8, cost_cents) values (?, ?, ?, ?, ?, ?, ?)",
        uid,
        id("account", accountUid),
        id("security", securityUid),
        id("txn", openTxnUid),
        openedOn,
        quantityE8,
        costCents);
    return id("investment_lot", uid);
  }

  /** A buy on 2024-01-02 with the lot it opens, at this cost. */
  private long hold(String accountUid, String securityUid, long quantityE8, long costCents)
      throws SQLException {
    String buy = inv(accountUid, "2024-01-02", securityUid, "buy", quantityE8);
    return lot(accountUid, securityUid, buy, "2024-01-02", quantityE8, costCents);
  }

  /** An unlinked transfer in with a total of 0 and no lot, so its cost is unknown. */
  private void holdUnknownCost(String accountUid, String securityUid, long quantityE8)
      throws SQLException {
    inv(accountUid, "2024-01-02", securityUid, "transfer_in", quantityE8);
  }

  private void dispose(long lotId, String closeTxnUid, String closedOn, long quantityE8)
      throws SQLException {
    exec(
        "insert into lot_disposal(uid, lot_id, close_txn_id, closed_on, quantity_e8)"
            + " values (?, ?, ?, ?, ?)",
        Uid.next(),
        lotId,
        id("txn", closeTxnUid),
        closedOn,
        quantityE8);
  }

  private void sellAll(String accountUid, String securityUid, long lotId, long quantityE8)
      throws SQLException {
    String sell = inv(accountUid, "2024-03-01", securityUid, "sell", quantityE8);
    dispose(lotId, sell, "2024-03-01", quantityE8);
  }

  // ---- response helpers ------------------------------------------------------------------------

  private JsonNode portfolio() throws Exception {
    JsonNode p = get("/api/portfolio", 200);
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY_"), "canary in log");
    return p;
  }

  private static JsonNode securityOf(JsonNode p, String uid) {
    return securityOf(p, "securities", uid);
  }

  private static JsonNode securityOf(JsonNode node, String list, String uid) {
    for (JsonNode s : node.get(list)) {
      if (uid.equals(s.get("securityUid").asText())) {
        return s;
      }
    }
    throw new AssertionError("security not listed: " + uid);
  }

  private static JsonNode cashOf(JsonNode p, String currency) {
    for (JsonNode c : p.get("cash")) {
      if (currency.equals(c.get("currency").asText())) {
        return c;
      }
    }
    throw new AssertionError("cash not listed: " + currency);
  }

  private static List<String> uids(JsonNode p) {
    List<String> out = new ArrayList<>();
    for (JsonNode s : p.get("securities")) {
      out.add(s.get("securityUid").asText());
    }
    return out;
  }

  /** A figure as the API sends it: a quantity or price as a decimal string, cents as a number. */
  private static void assertNumber(long expected, JsonNode node, String field) {
    assertFalse(isNull(node, field), field + " must not be null");
    boolean scaled = field.endsWith("E8") || field.endsWith("E10");
    assertEquals(scaled, node.get(field).isTextual(), field + " as a string");
    assertEquals(Long.toString(expected), node.get(field).asText(), field);
  }

  private static void assertNullField(JsonNode node, String field) {
    assertTrue(isNull(node, field), field + " must be null");
  }

  private static void assertLeftOut(String reason, JsonNode entry) {
    assertEquals(reason, entry.path("leftOut").asText(), "leftOut");
    assertNullField(entry, "shareE6");
  }

  // ---- empty book and no book ------------------------------------------------------------------

  @Test
  void emptyBookHasZeroTotalOneZeroBaseCashEntryAndNothingElse() throws Exception {
    JsonNode p = portfolio();

    assertEquals("AUD", p.get("currency").asText());
    assertNumber(0, p, "accounts");
    assertNumber(0, p, "totalCents");
    assertEquals(0, p.get("securities").size());
    assertEquals(1, p.get("cash").size());
    JsonNode cash = p.get("cash").get(0);
    assertEquals("AUD", cash.get("currency").asText());
    assertNumber(0, cash, "balanceCents");
    assertNullField(cash, "shareE6"); // a total of zero has no shares
    assertNullField(cash, "leftOut");
    assertNumber(0, p.get("valueOnly"), "accounts");
    assertNumber(0, p.get("valueOnly"), "valueCents");
  }

  @Test
  void aBookWithNoBaseCurrencySaysSo() throws Exception {
    exec("delete from book");

    assertEquals("NO_BASE_CURRENCY", get("/api/portfolio", 409).get("code").asText());
  }

  // ---- combining accounts ----------------------------------------------------------------------

  @Test
  void oneSecurityInTwoAccountsIsOneEntryWithFiguresAddedAndShareOfTheTotal() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 10 * U, 10_000);
    hold(b, s, 5 * U, 8_000);
    priceCents(s, 2_000);
    txn(a, "2024-02-01", 10_000);

    JsonNode p = portfolio();

    assertNumber(2, p, "accounts");
    assertEquals(1, p.get("securities").size());
    JsonNode e = securityOf(p, s);
    assertEquals("CANARY_FUND", e.get("securityName").asText());
    assertNullField(e, "symbol");
    assertEquals("AUD", e.get("currency").asText());
    assertNumber(15 * U, e, "quantityE8");
    assertNumber(30_000, e, "marketValueCents");
    assertNumber(18_000, e, "costBasisCents");
    assertNumber(120_000_000_000L, e, "averageCostE10"); // 180.00 / 15 = 12.00
    assertNumber(666_667, e, "gainE6"); // 120.00 / 180.00
    assertNumber(750_000, e, "shareE6"); // 30,000 of 40,000
    assertNullField(e, "leftOut");
    assertNumber(40_000, p, "totalCents");
    assertNumber(250_000, cashOf(p, "AUD"), "shareE6");
  }

  @Test
  void aTransferOfSharesBetweenAccountsLeavesQuantityAndCostUnchanged() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    long from = hold(a, s, 10 * U, 5_000);
    String out = inv(a, "2024-02-01", s, "transfer_out", 4 * U);
    dispose(from, out, "2024-02-01", 4 * U);
    String in = inv(b, "2024-02-01", s, "transfer_in", 4 * U);
    lot(b, s, in, "2024-02-01", 4 * U, 2_000L);
    priceCents(s, 600);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(10 * U, e, "quantityE8");
    assertNumber(5_000, e, "costBasisCents"); // 3,000 left and 2,000 moved
    assertNumber(6_000, e, "marketValueCents");
    assertNumber(200_000, e, "gainE6");
  }

  @Test
  void quantityIsTheExactSumOverAccountsRoundedOnceAndAverageCostUsesIt() throws Exception {
    String s = security("CANARY_FUND");
    stockSplit(s, "2024-06-01", 1, 3);
    for (int i = 0; i < 3; i++) {
      hold(investment(), s, U, 100); // a third of a unit after the consolidation
    }
    priceCents(s, 1_000);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(U, e, "quantityE8"); // not 3 x 33,333,333
    assertNumber(300, e, "costBasisCents");
    assertNumber(30_000_000_000L, e, "averageCostE10"); // 3.00 for exactly 1 unit
    assertNumber(999, e, "marketValueCents"); // each account's 333 added, as on /api/investments
    assertNumber(2_330_000, e, "gainE6"); // 699 / 300
  }

  @Test
  void fractionsThatEachRoundToZeroStillAddUpWithTheirCost() throws Exception {
    String s = security("CANARY_FUND");
    stockSplit(s, "2024-06-01", 1, 3);
    for (int i = 0; i < 3; i++) {
      hold(investment(), s, 1L, 5); // a third of 10^-8 units after the consolidation
    }

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(1, e, "quantityE8");
    assertNumber(15, e, "costBasisCents");
    assertLeftOut("NO_PRICE", e);
  }

  @Test
  void marketValueAndCostAreTheSumsOfTheFiguresOnTheInvestmentsPage() throws Exception {
    String s = security("CANARY_FUND");
    hold(investment(), s, U, 101);
    hold(investment(), s, U, 202);
    price(s, "2024-07-01", 150_000_000L); // 1.5 cents a unit: 2 in each account, not 3 in all

    JsonNode e = securityOf(portfolio(), s);
    long value = 0;
    long cost = 0;
    for (JsonNode a : get("/api/investments", 200).get("accounts")) {
      value += a.get("marketValueCents").asLong();
      cost += a.get("costBasisCents").asLong();
    }

    assertEquals(4, value);
    assertNumber(value, e, "marketValueCents");
    assertNumber(cost, e, "costBasisCents");
  }

  @Test
  void aStockSplitAcrossAYearEndAdjustsQuantityAndAverageCost() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    stockSplit(s, "2024-01-01", 2, 1);
    String before = inv(a, "2023-12-31", s, "buy", 10 * U);
    lot(a, s, before, "2023-12-31", 10 * U, 100_000L);
    String on = inv(a, "2024-01-01", s, "buy", 5 * U);
    lot(a, s, on, "2024-01-01", 5 * U, 25_000L);
    priceCents(s, 6_000);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(25 * U, e, "quantityE8"); // 10 x 2 + 5
    assertNumber(125_000, e, "costBasisCents");
    assertNumber(500_000_000_000L, e, "averageCostE10"); // 1,250.00 / 25 = 50.00
    assertNumber(150_000, e, "marketValueCents");
    assertNumber(200_000, e, "gainE6");
  }

  // ---- average cost and gain -------------------------------------------------------------------

  @Test
  void averageCostRoundsHalfUp() throws Exception {
    String a = investment();
    String down = security("CANARY_FUND down");
    String up = security("CANARY_FUND up");
    String half = security("CANARY_FUND half");
    hold(a, down, 3 * U, 100);
    hold(a, up, 3 * U, 200);
    hold(a, half, 20_000_000_000_000_000L, 1); // 0.01 over 2 x 10^8 units: exactly 0.5 in e10

    JsonNode p = portfolio();

    assertNumber(3_333_333_333L, securityOf(p, down), "averageCostE10");
    assertNumber(6_666_666_667L, securityOf(p, up), "averageCostE10");
    assertNumber(1, securityOf(p, half), "averageCostE10");
  }

  @Test
  void averageCostAndGainHonourTheCurrencysMinorUnits() throws Exception {
    String yen = security("CANARY_FUND yen", "JPY");
    String dinar = security("CANARY_FUND dinar", "KWD");
    hold(investment("JPY"), yen, 3 * U, 1_000); // 1000 yen
    hold(investment("KWD"), dinar, 3 * U, 1_000); // 1.000 dinar
    price(yen, "2024-07-01", 5_000_000_000_000L); // 500 yen a unit
    price(dinar, "2024-07-01", 5_000_000_000L); // 0.500 dinar a unit

    JsonNode p = portfolio();
    JsonNode y = securityOf(p, yen);
    JsonNode d = securityOf(p, dinar);

    assertNumber(3_333_333_333_333L, y, "averageCostE10"); // 333.333... yen
    assertNumber(1_500, y, "marketValueCents");
    assertNumber(500_000, y, "gainE6");
    assertNumber(3_333_333_333L, d, "averageCostE10"); // 0.333333... dinar
    assertNumber(1_500, d, "marketValueCents");
    assertNumber(500_000, d, "gainE6");
  }

  @Test
  void gainRoundsHalfAwayFromZeroForGainsAndLosses() throws Exception {
    String a = investment();
    String gain = security("CANARY_FUND gain");
    String loss = security("CANARY_FUND loss");
    String third = security("CANARY_FUND third");
    hold(a, gain, U, 2_000_000);
    hold(a, loss, U, 2_000_000);
    hold(a, third, U, 300);
    priceCents(gain, 2_000_001);
    priceCents(loss, 1_999_999);
    priceCents(third, 200);

    JsonNode p = portfolio();

    assertNumber(1, securityOf(p, gain), "gainE6"); // +0.5
    assertNumber(-1, securityOf(p, loss), "gainE6"); // -0.5
    assertNumber(-333_333, securityOf(p, third), "gainE6");
  }

  @Test
  void anUnknownCostInAnyAccountLeavesNoCostAverageOrGain() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 10 * U, 1_000);
    holdUnknownCost(b, s, 5 * U);
    priceCents(s, 100);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(15 * U, e, "quantityE8");
    assertNumber(1_500, e, "marketValueCents");
    assertNullField(e, "costBasisCents");
    assertNullField(e, "averageCostE10");
    assertNullField(e, "gainE6");
    assertNumber(1_000_000, e, "shareE6"); // still counted
    assertNullField(e, "leftOut");
  }

  @Test
  void aHoldingWithoutLotsButAKnownTotalContributesItsCostAverageAndGain() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 10 * U, 1_000);
    String buy = inv(b, "2024-01-02", s, "buy", 5 * U); // no lot
    exec("update investment_txn set total_cents = 800 where txn_id = ?", id("txn", buy));
    priceCents(s, 150);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(15 * U, e, "quantityE8");
    assertNumber(1_800, e, "costBasisCents"); // 1,000 + 800
    assertNumber(12_000_000_000L, e, "averageCostE10"); // 18.00 / 15 = 1.20
    assertNumber(2_250, e, "marketValueCents"); // 15 x 1.50
    assertNumber(250_000, e, "gainE6"); // 450 / 1,800
  }

  @Test
  void aZeroCostHasNoAverageCostAndNoGain() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 10 * U, 0);
    priceCents(s, 100);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(0, e, "costBasisCents");
    assertNullField(e, "averageCostE10");
    assertNullField(e, "gainE6");
    assertNumber(1_000, e, "marketValueCents");
  }

  @Test
  void aPriceOfZeroIsAValueOfZeroWithNoShareAndAWholeLoss() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 10 * U, 1_000);
    priceCents(s, 0);
    txn(a, "2024-02-01", 500);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(0, e, "marketValueCents");
    assertNumber(0, e, "shareE6");
    assertNumber(-1_000_000, e, "gainE6");
    assertNullField(e, "leftOut");
  }

  // ---- left out: price and currency ------------------------------------------------------------

  @Test
  void aHoldingWithNoPriceUpToTodayIsListedButNotCounted() throws Exception {
    String a = investment();
    String none = security("CANARY_FUND none");
    String future = security("CANARY_FUND future");
    String priced = security("CANARY_FUND priced");
    hold(a, none, 10 * U, 1_000);
    hold(a, future, U, 100);
    price(future, "2999-01-01", 100_000_000L);
    hold(a, priced, U, 100);
    priceCents(priced, 400);

    JsonNode p = portfolio();

    JsonNode e = securityOf(p, none);
    assertLeftOut("NO_PRICE", e);
    assertNumber(10 * U, e, "quantityE8");
    assertNullField(e, "marketValueCents");
    assertNumber(1_000, e, "costBasisCents");
    assertNumber(10_000_000_000L, e, "averageCostE10");
    assertNullField(e, "gainE6");
    assertLeftOut("NO_PRICE", securityOf(p, future));
    assertNumber(400, p, "totalCents");
    assertNumber(1_000_000, securityOf(p, priced), "shareE6");
  }

  @Test
  void aSecurityInAnotherCurrencyIsListedWithItsOwnFiguresButNotCounted() throws Exception {
    String usd = investment("USD");
    String s = security("CANARY_FUND usd", "USD");
    hold(usd, s, 10 * U, 1_000);
    priceCents(s, 150);

    JsonNode p = portfolio();

    JsonNode e = securityOf(p, s);
    assertLeftOut("OTHER_CURRENCY", e);
    assertEquals("USD", e.get("currency").asText());
    assertNumber(1_500, e, "marketValueCents");
    assertNumber(1_000, e, "costBasisCents");
    assertNumber(10_000_000_000L, e, "averageCostE10");
    assertNumber(500_000, e, "gainE6");
    assertNumber(0, p, "totalCents");
  }

  @Test
  void aCostInAnAccountOfAnotherCurrencyThanTheSecurityIsUnknown() throws Exception {
    String aud = investment();
    String usd = investment("USD");
    String foreign = security("CANARY_FUND usd", "USD");
    String local = security("CANARY_FUND aud");
    hold(usd, foreign, U, 100);
    hold(aud, foreign, U, 100);
    hold(usd, local, U, 100);
    priceCents(foreign, 150);
    priceCents(local, 150);

    JsonNode p = portfolio();

    JsonNode f = securityOf(p, foreign);
    assertLeftOut("OTHER_CURRENCY", f);
    assertNumber(300, f, "marketValueCents");
    assertNullField(f, "costBasisCents");
    assertNullField(f, "averageCostE10");
    assertNullField(f, "gainE6");
    JsonNode l = securityOf(p, local);
    assertNullField(l, "leftOut"); // priced in the base currency
    assertNumber(150, l, "marketValueCents");
    assertNullField(l, "costBasisCents");
    assertNullField(l, "gainE6");
    assertNumber(150, p, "totalCents");
  }

  // ---- shorts ----------------------------------------------------------------------------------

  @Test
  void aShortNettedAgainstALargerLongHasUnknownCost() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 10 * U, 1_000);
    inv(b, "2024-01-02", s, "short_sell", 4 * U);
    priceCents(s, 100);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(6 * U, e, "quantityE8");
    assertNumber(600, e, "marketValueCents");
    assertNullField(e, "costBasisCents");
    assertNullField(e, "averageCostE10");
    assertNullField(e, "gainE6");
    assertNumber(1_000_000, e, "shareE6");
    assertNullField(e, "leftOut");
  }

  @Test
  void aNetShortIsListedAsNegativeAndNotCounted() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, U, 100);
    inv(b, "2024-01-02", s, "short_sell", 3 * U);
    priceCents(s, 100);
    txn(a, "2024-02-01", 500);

    JsonNode p = portfolio();

    JsonNode e = securityOf(p, s);
    assertLeftOut("NEGATIVE", e);
    assertNumber(-2 * U, e, "quantityE8");
    assertNumber(-200, e, "marketValueCents");
    assertNullField(e, "costBasisCents");
    assertNullField(e, "gainE6");
    assertNumber(500, p, "totalCents");
  }

  @Test
  void aLongAndAnEqualShortNetToNothingAndAreAbsent() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 5 * U, 500);
    inv(b, "2024-01-02", s, "short_sell", 5 * U);
    priceCents(s, 100);

    assertEquals(0, portfolio().get("securities").size());
  }

  @Test
  void aZeroNetQuantityIsAbsentEvenWhenTheRoundedValuesLeaveACent() throws Exception {
    String s = security("CANARY_FUND");
    hold(investment(), s, U, 1);
    hold(investment(), s, U, 1);
    inv(investment(), "2024-01-02", s, "short_sell", 2 * U);
    price(s, "2024-01-02", 150_000_000L); // 1.5 cents: 2 + 2 - 3

    JsonNode p = portfolio();

    assertEquals(0, p.get("securities").size());
    assertNumber(0, p, "totalCents");
  }

  @Test
  void theFirstReasonThatAppliesIsGiven() throws Exception {
    String a = investment();
    String foreignShort = security("CANARY_FUND usd short", "USD");
    String foreignUnpriced = security("CANARY_FUND usd unpriced", "USD");
    String unpricedShort = security("CANARY_FUND short unpriced");
    inv(a, "2024-01-02", foreignShort, "short_sell", U);
    holdUnknownCost(a, foreignUnpriced, U);
    inv(a, "2024-01-02", unpricedShort, "short_sell", U);

    JsonNode p = portfolio();

    assertLeftOut("OTHER_CURRENCY", securityOf(p, foreignShort));
    assertLeftOut("OTHER_CURRENCY", securityOf(p, foreignUnpriced));
    assertLeftOut("NEGATIVE", securityOf(p, unpricedShort));
  }

  // ---- sold out and closed ---------------------------------------------------------------------

  @Test
  void aSoldOutHoldingIsAbsentEvenWithNoPrice() throws Exception {
    String a = investment();
    String priced = security("CANARY_FUND priced");
    String unpriced = security("CANARY_FUND unpriced");
    String foreign = security("CANARY_FUND usd", "USD");
    for (String s : List.of(priced, unpriced, foreign)) {
      sellAll(a, s, hold(a, s, U, 100), U);
    }
    priceCents(priced, 100);

    assertEquals(0, portfolio().get("securities").size());
  }

  @Test
  void anAccountThatSoldOutDoesNotSpoilTheCostOfTheOthers() throws Exception {
    String a = investment();
    String b = investment();
    String usd = investment("USD");
    String s = security("CANARY_FUND");
    hold(a, s, 2 * U, 200);
    sellAll(usd, s, hold(usd, s, U, 999), U);
    // Sold out, its cost never known.
    holdUnknownCost(b, s, U);
    inv(b, "2024-03-01", s, "sell", U);
    priceCents(s, 150);

    JsonNode e = securityOf(portfolio(), s);

    assertNumber(2 * U, e, "quantityE8");
    assertNumber(200, e, "costBasisCents");
    assertNumber(500_000, e, "gainE6");
  }

  @Test
  void voidActivitiesAndVoidCashAreIgnored() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    String onlyVoid = security("CANARY_FUND void");
    hold(a, s, U, 100);
    inv(a, "2024-01-03", s, "buy", 5 * U, 1);
    inv(a, "2024-01-03", onlyVoid, "buy", U, 1);
    priceCents(s, 100);
    txn(a, "2024-02-01", 300);
    txn(a, "2024-02-01", 7_777, 1);

    JsonNode p = portfolio();

    assertEquals(List.of(s), uids(p));
    assertNumber(U, securityOf(p, s), "quantityE8");
    assertNumber(300, cashOf(p, "AUD"), "balanceCents");
    assertNumber(400, p, "totalCents");
  }

  @Test
  void closedAccountsAreExcludedWithTheirHoldingsAndCash() throws Exception {
    String open = investment();
    String closed = investment();
    String both = security("CANARY_FUND both");
    String closedOnly = security("CANARY_FUND closed only");
    String linked = bank();
    link(closed, linked);
    hold(open, both, U, 100);
    hold(closed, both, 9 * U, 900);
    hold(closed, closedOnly, U, 100);
    priceCents(both, 100);
    priceCents(closedOnly, 100);
    txn(closed, "2024-02-01", 7_777);
    txn(linked, "2024-02-01", 8_888);
    closeAccount(closed);

    JsonNode p = portfolio();

    assertEquals(List.of(both), uids(p));
    assertNumber(U, securityOf(p, both), "quantityE8");
    assertNumber(100, securityOf(p, both), "costBasisCents");
    assertNumber(0, cashOf(p, "AUD"), "balanceCents");
    assertNumber(100, p, "totalCents");
  }

  // ---- cash ------------------------------------------------------------------------------------

  @Test
  void cashIsOwnAndLinkedBalancesInEitherLinkDirectionWithASharedAccountCountedOnce()
      throws Exception {
    String a = investment();
    String b = investment();
    String shared = bank();
    String other = bank();
    String unlinked = bank();
    link(a, shared); // the investment account names the cash account
    link(b, shared);
    link(other, a); // the cash account names the investment account
    txn(a, "2024-02-01", 1);
    txn(b, "2024-02-01", 20);
    txn(shared, "2024-02-01", 300);
    txn(other, "2024-02-01", 4_000);
    txn(unlinked, "2024-02-01", 50_000);

    JsonNode p = portfolio();

    assertEquals(1, p.get("cash").size());
    assertNumber(4_321, cashOf(p, "AUD"), "balanceCents");
    assertNumber(1_000_000, cashOf(p, "AUD"), "shareE6");
    assertNumber(4_321, p, "totalCents");
  }

  @Test
  void cashLinkedOnlyToAValueOnlyOrClosedAccountIsNotCounted() throws Exception {
    String valued = valueOnly("investment", "AUD", 1_000);
    String closed = investment();
    String ofValued = bank();
    String ofClosed = bank();
    link(valued, ofValued);
    link(ofClosed, closed);
    txn(ofValued, "2024-02-01", 2_000);
    txn(ofClosed, "2024-02-01", 3_000);
    closeAccount(closed);

    JsonNode p = portfolio();

    assertNumber(0, p, "accounts"); // one is value-only, the other closed
    assertNumber(0, cashOf(p, "AUD"), "balanceCents");
    assertNumber(0, p, "totalCents");
    assertNumber(1_000, p.get("valueOnly"), "valueCents"); // its own balance only
  }

  @Test
  void baseCashThatNetsNegativeAcrossAccountsIsListedAndNotCounted() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    hold(a, s, U, 100);
    priceCents(s, 100);
    txn(a, "2024-02-01", 300);
    txn(b, "2024-02-01", -800);

    JsonNode p = portfolio();

    JsonNode cash = cashOf(p, "AUD");
    assertLeftOut("NEGATIVE", cash);
    assertNumber(-500, cash, "balanceCents");
    assertNumber(100, p, "totalCents");
    assertNumber(1_000_000, securityOf(p, s), "shareE6");
  }

  @Test
  void anOverdrawnAccountIsNettedBeforeTheCashIsJudgedNegative() throws Exception {
    txn(investment(), "2024-02-01", 800);
    txn(investment(), "2024-02-01", -300);

    JsonNode cash = cashOf(portfolio(), "AUD");

    assertNumber(500, cash, "balanceCents");
    assertNumber(1_000_000, cash, "shareE6");
    assertNullField(cash, "leftOut");
  }

  @Test
  void otherCurrencyCashFollowsTheBaseInCodeOrderAndAZeroBalanceIsOmitted() throws Exception {
    txn(investment("USD"), "2024-02-01", -700);
    txn(investment("JPY"), "2024-02-01", 900);
    String kwd = investment("KWD");
    txn(kwd, "2024-02-01", 400);
    txn(kwd, "2024-02-02", -400);

    JsonNode p = portfolio();

    assertEquals(List.of("AUD", "JPY", "USD"), texts(p.get("cash"), "currency"));
    assertNumber(0, cashOf(p, "AUD"), "balanceCents");
    assertLeftOut("OTHER_CURRENCY", cashOf(p, "JPY"));
    assertNumber(900, cashOf(p, "JPY"), "balanceCents");
    assertLeftOut("OTHER_CURRENCY", cashOf(p, "USD")); // ahead of NEGATIVE
    assertNumber(-700, cashOf(p, "USD"), "balanceCents");
    assertNumber(0, p, "totalCents");
  }

  // ---- shares ----------------------------------------------------------------------------------

  @Test
  void eachShareIsRoundedHalfUpOnItsOwn() throws Exception {
    String a = investment();
    for (int i = 0; i < 3; i++) {
      String s = security("CANARY_FUND " + i);
      hold(a, s, U, 100);
      priceCents(s, 100);
    }

    JsonNode p = portfolio();

    assertNumber(300, p, "totalCents");
    for (JsonNode s : p.get("securities")) {
      assertNumber(333_333, s, "shareE6");
    }
    assertNumber(0, cashOf(p, "AUD"), "shareE6");
  }

  @Test
  void aShareOfExactlyHalfAMillionthRoundsUp() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    hold(a, s, U, 1);
    priceCents(s, 1);
    txn(a, "2024-02-01", 1_999_999);

    JsonNode p = portfolio();

    assertNumber(1, securityOf(p, s), "shareE6"); // 0.5
    assertNumber(1_000_000, cashOf(p, "AUD"), "shareE6"); // 999,999.5
  }

  @Test
  void sharesAreExactWhereValueTimesAMillionOverflowsSixtyFourBits() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    hold(a, s, 1_000_000_000L * U, 100);
    priceCents(s, 100_000_000); // 10^9 units x 10^8 cents = 10^17 cents
    txn(a, "2024-02-01", 300_000_000_000_000_000L);

    JsonNode p = portfolio();

    assertNumber(400_000_000_000_000_000L, p, "totalCents");
    assertNumber(250_000, securityOf(p, s), "shareE6");
    assertNumber(750_000, cashOf(p, "AUD"), "shareE6");
  }

  // ---- figures that do not fit -----------------------------------------------------------------

  @Test
  void aTotalBeyondSixtyFourBitsIsUnknownAndSoAreTheShares() throws Exception {
    String a = investment();
    for (int i = 0; i < 2; i++) {
      String s = security("CANARY_FUND " + i);
      hold(a, s, 1_000_000_000L * U, 100);
      priceCents(s, 5_000_000_000L); // 5 x 10^18 cents each
    }

    JsonNode p = portfolio();

    assertNullField(p, "totalCents");
    for (JsonNode s : p.get("securities")) {
      assertNumber(5_000_000_000_000_000_000L, s, "marketValueCents");
      assertNullField(s, "shareE6");
      assertNullField(s, "leftOut");
    }
    assertNullField(cashOf(p, "AUD"), "shareE6");
  }

  @Test
  void aMarketValueThatDoesNotFitInOneAccountOrInTheSumIsValueUnknown() throws Exception {
    String a = investment();
    String b = investment();
    String one = security("CANARY_FUND one account");
    String sum = security("CANARY_FUND two accounts");
    hold(a, one, 1_000_000_000L * U, 100);
    priceCents(one, 10_000_000_000L); // 10^19 cents
    hold(a, sum, 1_000_000_000L * U, 100);
    hold(b, sum, 1_000_000_000L * U, 100);
    priceCents(sum, 5_000_000_000L);
    txn(a, "2024-02-01", 500);

    JsonNode p = portfolio();

    for (String uid : List.of(one, sum)) {
      JsonNode e = securityOf(p, uid);
      assertLeftOut("VALUE_UNKNOWN", e);
      assertNullField(e, "marketValueCents");
      assertNullField(e, "gainE6");
    }
    assertNumber(500, p, "totalCents");
    assertNumber(1_000_000, cashOf(p, "AUD"), "shareE6");
  }

  @Test
  void aQuantityThatDoesNotFitIsUnknown() throws Exception {
    String s = security("CANARY_FUND");
    holdUnknownCost(investment(), s, 5_000_000_000_000_000_000L);
    holdUnknownCost(investment(), s, 5_000_000_000_000_000_000L);
    price(s, "2024-07-01", 1); // each account is worth 500 cents

    JsonNode e = securityOf(portfolio(), s);

    assertNullField(e, "quantityE8");
    assertNumber(1_000, e, "marketValueCents");
    assertNullField(e, "leftOut");
  }

  @Test
  void aGainOrAverageCostThatDoesNotFitIsUnknown() throws Exception {
    String a = investment();
    String gain = security("CANARY_FUND gain");
    String average = security("CANARY_FUND average");
    hold(a, gain, 1_000_000_000L * U, 1);
    priceCents(gain, 1_000_000_000L); // 10^18 cents on a cost of 1 cent
    hold(a, average, 1, 1_000_000_000_000_000_000L);

    JsonNode p = portfolio();

    assertNumber(1, securityOf(p, gain), "costBasisCents");
    assertNullField(securityOf(p, gain), "gainE6");
    assertNumber(1_000_000_000_000_000_000L, securityOf(p, average), "costBasisCents");
    assertNullField(securityOf(p, average), "averageCostE10");
  }

  @Test
  void aCashBalanceThatDoesNotFitIsUnknown() throws Exception {
    txn(investment(), "2024-02-01", 5_000_000_000_000_000_000L);
    txn(investment(), "2024-02-01", 5_000_000_000_000_000_000L);

    JsonNode cash = cashOf(portfolio(), "AUD");

    assertNullField(cash, "balanceCents");
    assertNullField(cash, "shareE6");
  }

  // ---- value-only accounts ---------------------------------------------------------------------

  @Test
  void openValueOnlyInvestmentAccountsAreCountedBesideTheSharesNotInThem() throws Exception {
    String first = valueOnly("investment", "AUD", 1_000);
    valueOnly("investment", "AUD", 250);
    closeAccount(valueOnly("investment", "AUD", 7_777));
    valueOnly("asset", "AUD", 8_888);
    String s = security("CANARY_FUND");
    hold(first, s, U, 100);
    priceCents(s, 100);

    JsonNode p = portfolio();

    assertNumber(0, p, "accounts");
    assertNumber(2, p.get("valueOnly"), "accounts");
    assertNumber(1_250, p.get("valueOnly"), "valueCents");
    assertEquals(0, p.get("securities").size());
    assertNumber(0, cashOf(p, "AUD"), "balanceCents");
    assertNumber(0, p, "totalCents");
  }

  @Test
  void theValueOnlyValueIsUnknownWhenOneAccountIsInAnotherCurrency() throws Exception {
    valueOnly("investment", "AUD", 1_000);
    valueOnly("investment", "USD", 2_000);

    JsonNode p = portfolio();

    assertNumber(2, p.get("valueOnly"), "accounts");
    assertNullField(p.get("valueOnly"), "valueCents");
    assertEquals(1, p.get("cash").size());
  }

  @Test
  void theValueOnlyValueIsUnknownWhenTheSumDoesNotFit() throws Exception {
    valueOnly("investment", "AUD", 5_000_000_000_000_000_000L);
    valueOnly("investment", "AUD", 5_000_000_000_000_000_000L);

    JsonNode v = portfolio().get("valueOnly");

    assertNumber(2, v, "accounts");
    assertNullField(v, "valueCents");
  }

  // ---- order -----------------------------------------------------------------------------------

  @Test
  void countedSecuritiesComeByValueThenNameThenUidAndLeftOutOnesLastByName() throws Exception {
    String a = investment();
    String outB = security("canary_fund m no price");
    String outC = security("CANARY_FUND z usd", "USD");
    String outA = security("CANARY_FUND a short");
    String tieC = security("CANARY_FUND c");
    String tieB = security("canary_fund b");
    String same1 = security("CANARY_FUND d");
    String same2 = security("CANARY_FUND d");
    String largest = security("CANARY_FUND y");
    for (String s : List.of(same2, tieC, tieB, same1)) {
      hold(a, s, U, 100);
      priceCents(s, 100);
    }
    hold(a, largest, U, 100);
    priceCents(largest, 900);
    hold(a, outB, U, 100);
    hold(a, outC, U, 100);
    priceCents(outC, 5_000);
    inv(a, "2024-01-02", outA, "short_sell", U);
    priceCents(outA, 100);

    String lower = same1.compareTo(same2) < 0 ? same1 : same2;
    String higher = lower.equals(same1) ? same2 : same1;
    assertEquals(List.of(largest, tieB, tieC, lower, higher, outA, outB, outC), uids(portfolio()));
  }

  // ---- each holding's share, in GET /api/investments -------------------------------------------

  private JsonNode holding(String accountUid, String securityUid) throws Exception {
    for (JsonNode a : get("/api/investments", 200).get("accounts")) {
      if (accountUid.equals(a.get("uid").asText())) {
        return securityOf(a, "holdings", securityUid);
      }
    }
    throw new AssertionError("account not listed: " + accountUid);
  }

  @Test
  void aHoldingsShareIsOfTheWholePortfolioCashCounted() throws Exception {
    String a = investment();
    String b = investment();
    String cash = bank();
    link(a, cash);
    txn(cash, "2024-01-01", 5_000);
    txn(b, "2024-01-01", 1_000);
    String s = security("CANARY_FUND");
    String other = security("CANARY_OTHER");
    priceCents(s, 100);
    priceCents(other, 100);
    hold(a, s, 10 * U, 1_000);
    hold(b, s, 20 * U, 2_000);
    hold(b, other, 10 * U, 1_000);

    // 1,000, 2,000 and 1,000 of 10,000, whichever account they are in.
    assertNumber(10_000, portfolio(), "totalCents");
    assertNumber(100_000, holding(a, s), "shareE6");
    assertNumber(200_000, holding(b, s), "shareE6");
    assertNumber(100_000, holding(b, other), "shareE6");
    assertNumber(300_000, securityOf(portfolio(), s), "shareE6");
  }

  @Test
  void aShortHoldingNettedAgainstALongerOneHasANegativeShare() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    priceCents(s, 100);
    hold(a, s, 30 * U, 3_000);
    inv(b, "2024-01-02", s, "short_sell", 10 * U);

    assertNumber(1_500_000, holding(a, s), "shareE6");
    assertNumber(-500_000, holding(b, s), "shareE6");
  }

  @Test
  void aHoldingThatIsNotInThePortfoliosTotalHasNoShare() throws Exception {
    String open = investment();
    String closed = investment();
    closeAccount(closed);
    String kept = valueOnly("investment", "AUD", 5_000);
    String s = security("CANARY_FUND");
    String unpriced = security("CANARY_UNPRICED");
    String yen = security("CANARY_YEN", "JPY");
    String gone = security("CANARY_GONE");
    for (String priced : List.of(s, yen, gone)) {
      priceCents(priced, 100);
    }
    for (String account : List.of(open, closed, kept)) {
      hold(account, s, 10 * U, 1_000);
    }
    hold(open, unpriced, U, 100);
    hold(open, yen, U, 100);
    sellAll(open, gone, hold(open, gone, U, 100), U);

    assertNumber(1_000_000, holding(open, s), "shareE6");
    assertNullField(holding(closed, s), "shareE6");
    assertNullField(holding(kept, s), "shareE6");
    for (String none : List.of(unpriced, yen, gone)) {
      assertNullField(holding(open, none), "shareE6");
    }
  }

  @Test
  void aBookWithNoBaseCurrencyListsItsHoldingsWithoutShares() throws Exception {
    String a = investment();
    String s = security("CANARY_FUND");
    priceCents(s, 100);
    hold(a, s, 10 * U, 1_000);
    exec("delete from book");

    assertNumber(1_000, holding(a, s), "marketValueCents");
    assertNullField(holding(a, s), "shareE6");
  }

  @Test
  void aHoldingSoldOutInOneAccountHasNoShareThoughAnotherHoldsTheSecurity() throws Exception {
    String a = investment();
    String b = investment();
    String s = security("CANARY_FUND");
    priceCents(s, 100);
    hold(a, s, 10 * U, 1_000);
    sellAll(b, s, hold(b, s, U, 100), U);

    assertNumber(1_000_000, holding(a, s), "shareE6");
    assertNullField(holding(b, s), "shareE6");
  }

  // ---- OpenAPI ---------------------------------------------------------------------------------

  @Test
  void openApiDescriptionHasThePortfolioPathAndItsResponseSchema() throws Exception {
    JsonNode api = get("/api/openapi.json", 200);

    assertTrue(api.get("paths").has("/api/portfolio"));
    assertEquals(
        "#/components/schemas/Portfolio",
        api.get("paths")
            .get("/api/portfolio")
            .path("get")
            .path("responses")
            .path("200")
            .path("content")
            .path("application/json")
            .path("schema")
            .path("$ref")
            .asText());
    assertTrue(api.path("components").path("schemas").has("Portfolio"));
  }
}
