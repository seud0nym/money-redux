package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.DELETED_ROW;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOT_DISPOSAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.InvestmentTxn;
import io.github.seud0nym.moneyredux.server.db.tables.SecurityPrice;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * The investments page: {@code GET /api/investments} (holdings, cost, gains and value per
 * investment account), {@code POST /api/securities/{uid}/prices} (enter a price) and {@code POST
 * /api/accounts/{uid}/valuations} (record a valuation adjustment, decision D5).
 *
 * <p>SQL only reads rows and sums cents; every product of scaled values (quantity x price, cost x
 * share of a lot) is computed in {@link Holdings} with exact arithmetic.
 */
final class InvestmentsHandler {

  static final String LIST_PATH = "/api/investments";
  static final String PRICES_PATH = "/api/securities/{uid}/prices";
  static final String VALUATIONS_PATH = "/api/accounts/{uid}/valuations";

  private static final Set<String> PRICE_FIELDS = Set.of("asOf", "priceE10", "currencyCode");
  private static final Set<String> VALUATION_FIELDS =
      Set.of("uid", "postedOn", "valueCents", "currencyCode", "memo");

  private InvestmentsHandler() {}

  /** A holding's key: the account and the security. */
  private record Key(long accountId, long securityId) {}

  private record SecurityInfo(
      String uid, String name, String symbol, String currency, int minorUnits) {}

  private record Price(String asOf, long priceE10) {}

  /**
   * A holding as listed, with what the list rounds or leaves out.
   *
   * @param figures the figures the item was made from
   * @param minorUnits decimal places of the security's currency
   */
  record Holding(HoldingItem item, Holdings.Figures figures, int minorUnits) {}

  /** An investment account as listed, and its holdings in the same order. */
  record AccountHoldings(InvestmentAccount account, List<Holding> holdings) {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.GET,
      operationId = "listInvestments",
      summary = "Investment accounts with holdings, cost basis, gains and market value",
      tags = {"Investments"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = InvestmentList.class)})
      })
  static void list(Context ctx) {
    // One read transaction: in WAL mode it reads one snapshot, so the parts agree.
    List<AccountHoldings> read = ServerApp.dsl(ctx).transactionResult(tx -> read(tx.dsl()));
    ctx.json(new InvestmentList(read.stream().map(AccountHoldings::account).toList()));
  }

  /**
   * Every investment account in list order, closed ones included. Call it in a transaction, so that
   * its parts agree.
   */
  static List<AccountHoldings> read(DSLContext dsl) {
    // Prices and splits dated after today are not in effect yet.
    String today = LocalDate.now().toString();
    Map<Long, Long> balances =
        dsl.select(V_ACCOUNT_BALANCE.ACCOUNT_ID, V_ACCOUNT_BALANCE.BALANCE_CENTS)
            .from(V_ACCOUNT_BALANCE)
            .fetchMap(V_ACCOUNT_BALANCE.ACCOUNT_ID, V_ACCOUNT_BALANCE.BALANCE_CENTS);

    Map<Long, String> valuedOn =
        dsl.select(TXN.ACCOUNT_ID, DSL.max(TXN.POSTED_ON))
            .from(TXN)
            .where(TXN.KIND.eq("valuation"))
            .and(TXN.IS_VOID.eq(0L))
            .groupBy(TXN.ACCOUNT_ID)
            .fetchMap(r -> r.value1(), r -> r.value2());

    Map<Long, SecurityInfo> securities = new HashMap<>();
    dsl.select(
            SECURITY.ID,
            SECURITY.UID,
            SECURITY.NAME,
            SECURITY.SYMBOL,
            SECURITY.CURRENCY_CODE,
            CURRENCY.MINOR_UNITS)
        .from(SECURITY)
        .join(CURRENCY)
        .on(CURRENCY.CODE.eq(SECURITY.CURRENCY_CODE))
        .forEach(
            r ->
                securities.put(
                    r.get(SECURITY.ID),
                    new SecurityInfo(
                        r.get(SECURITY.UID),
                        r.get(SECURITY.NAME),
                        r.get(SECURITY.SYMBOL),
                        r.get(SECURITY.CURRENCY_CODE),
                        Math.toIntExact(r.get(CURRENCY.MINOR_UNITS)))));

    // The latest price of each security up to today: the key (security_id, as_of) is the index.
    SecurityPrice later = SECURITY_PRICE.as("later");
    Map<Long, Price> prices = new HashMap<>();
    dsl.select(SECURITY_PRICE.SECURITY_ID, SECURITY_PRICE.AS_OF, SECURITY_PRICE.PRICE_E10)
        .from(SECURITY_PRICE)
        .where(SECURITY_PRICE.AS_OF.le(today))
        .andNotExists(
            DSL.selectOne()
                .from(later)
                .where(later.SECURITY_ID.eq(SECURITY_PRICE.SECURITY_ID))
                .and(later.AS_OF.gt(SECURITY_PRICE.AS_OF))
                .and(later.AS_OF.le(today)))
        .forEach(
            r ->
                prices.put(
                    r.get(SECURITY_PRICE.SECURITY_ID),
                    new Price(r.get(SECURITY_PRICE.AS_OF), r.get(SECURITY_PRICE.PRICE_E10))));

    // Only splits in effect: a split announced for a later date changes nothing yet.
    Map<Long, List<Holdings.Split>> splits = new HashMap<>();
    dsl.select(
            SECURITY_SPLIT.SECURITY_ID,
            SECURITY_SPLIT.EFFECTIVE_ON,
            SECURITY_SPLIT.NEW_UNITS,
            SECURITY_SPLIT.OLD_UNITS)
        .from(SECURITY_SPLIT)
        .where(SECURITY_SPLIT.EFFECTIVE_ON.le(today))
        .forEach(
            r ->
                Holdings.add(
                    splits,
                    r.get(SECURITY_SPLIT.SECURITY_ID),
                    new Holdings.Split(
                        r.get(SECURITY_SPLIT.EFFECTIVE_ON),
                        r.get(SECURITY_SPLIT.NEW_UNITS),
                        r.get(SECURITY_SPLIT.OLD_UNITS))));

    // Each holding's activities and lots; the key set keeps every security the account has an
    // activity or a lot for, sold-out ones included.
    Set<Key> keys = new LinkedHashSet<>();
    Map<Key, List<Holdings.Activity>> activities = new HashMap<>();
    dsl.select(
            TXN.ACCOUNT_ID,
            INVESTMENT_TXN.SECURITY_ID,
            TXN.POSTED_ON,
            INVESTMENT_TXN.ACTIVITY,
            INVESTMENT_TXN.QUANTITY_E8)
        .from(INVESTMENT_TXN)
        .join(TXN)
        .on(TXN.ID.eq(INVESTMENT_TXN.TXN_ID))
        .where(TXN.IS_VOID.eq(0L))
        .and(INVESTMENT_TXN.SECURITY_ID.isNotNull())
        .forEach(
            r -> {
              Key key = new Key(r.get(TXN.ACCOUNT_ID), r.get(INVESTMENT_TXN.SECURITY_ID));
              keys.add(key);
              Holdings.add(
                  activities,
                  key,
                  new Holdings.Activity(
                      r.get(TXN.POSTED_ON),
                      r.get(INVESTMENT_TXN.ACTIVITY),
                      r.get(INVESTMENT_TXN.QUANTITY_E8)));
            });

    InvestmentTxn close = INVESTMENT_TXN.as("close");
    Txn closeTxn = TXN.as("close_txn");
    Map<Long, List<Holdings.Disposal>> disposals = new HashMap<>();
    dsl.select(
            LOT_DISPOSAL.LOT_ID,
            LOT_DISPOSAL.CLOSED_ON,
            LOT_DISPOSAL.QUANTITY_E8,
            close.ACTIVITY,
            closeTxn.IS_VOID,
            close.QUANTITY_E8,
            close.TOTAL_CENTS)
        .from(LOT_DISPOSAL)
        .leftJoin(close)
        .on(close.TXN_ID.eq(LOT_DISPOSAL.CLOSE_TXN_ID))
        .leftJoin(closeTxn)
        .on(closeTxn.ID.eq(close.TXN_ID))
        .orderBy(LOT_DISPOSAL.ID)
        .forEach(
            r ->
                Holdings.add(
                    disposals,
                    r.get(LOT_DISPOSAL.LOT_ID),
                    new Holdings.Disposal(
                        r.get(LOT_DISPOSAL.CLOSED_ON),
                        r.get(LOT_DISPOSAL.QUANTITY_E8),
                        r.get(close.ACTIVITY),
                        Objects.equals(r.get(closeTxn.IS_VOID), 1L),
                        r.get(close.QUANTITY_E8),
                        r.get(close.TOTAL_CENTS))));

    InvestmentTxn open = INVESTMENT_TXN.as("open");
    Txn openTxn = TXN.as("open_txn");
    Map<Key, List<Holdings.Lot>> lots = new HashMap<>();
    dsl.select(
            INVESTMENT_LOT.ID,
            INVESTMENT_LOT.ACCOUNT_ID,
            INVESTMENT_LOT.SECURITY_ID,
            INVESTMENT_LOT.OPENED_ON,
            INVESTMENT_LOT.QUANTITY_E8,
            INVESTMENT_LOT.COST_CENTS,
            open.TOTAL_CENTS)
        .from(INVESTMENT_LOT)
        .leftJoin(open)
        .on(open.TXN_ID.eq(INVESTMENT_LOT.OPEN_TXN_ID))
        .leftJoin(openTxn)
        .on(openTxn.ID.eq(open.TXN_ID))
        // A lot opened by a void activity counts nowhere, as the activity does not.
        .where(openTxn.IS_VOID.isNull().or(openTxn.IS_VOID.eq(0L)))
        .orderBy(INVESTMENT_LOT.ID)
        .forEach(
            r -> {
              Key key =
                  new Key(r.get(INVESTMENT_LOT.ACCOUNT_ID), r.get(INVESTMENT_LOT.SECURITY_ID));
              keys.add(key);
              Long cost = r.get(INVESTMENT_LOT.COST_CENTS);
              Holdings.add(
                  lots,
                  key,
                  new Holdings.Lot(
                      r.get(INVESTMENT_LOT.OPENED_ON),
                      r.get(INVESTMENT_LOT.QUANTITY_E8),
                      cost != null ? cost : r.get(open.TOTAL_CENTS),
                      disposals.getOrDefault(r.get(INVESTMENT_LOT.ID), List.of())));
            });

    Map<Long, List<Key>> keysByAccount = new HashMap<>();
    for (Key key : keys) {
      Holdings.add(keysByAccount, key.accountId(), key);
    }

    // Every account in list order, so each investment account's linked cash is listed in it.
    Map<Long, String> kinds = new HashMap<>();
    Map<Long, Long> related = new HashMap<>();
    Map<Long, LinkedCash> byId = new LinkedHashMap<>();
    dsl.select(
            ACCOUNT.ID,
            ACCOUNT.UID,
            ACCOUNT.NAME,
            ACCOUNT.KIND,
            ACCOUNT.CURRENCY_CODE,
            ACCOUNT.RELATED_ACCOUNT_ID)
        .from(ACCOUNT)
        .orderBy(ACCOUNT.SORT_ORDER, ACCOUNT.NAME, ACCOUNT.ID)
        .forEach(
            r -> {
              long id = r.get(ACCOUNT.ID);
              kinds.put(id, r.get(ACCOUNT.KIND));
              Long to = r.get(ACCOUNT.RELATED_ACCOUNT_ID);
              if (to != null) {
                related.put(id, to);
              }
              byId.put(
                  id,
                  new LinkedCash(
                      r.get(ACCOUNT.UID),
                      r.get(ACCOUNT.NAME),
                      r.get(ACCOUNT.CURRENCY_CODE),
                      balances.getOrDefault(id, 0L)));
            });
    Map<Long, Set<Long>> linkedIds = Holdings.linkedCash(kinds, related);

    List<AccountHoldings> accounts = new ArrayList<>();
    for (Record r :
        dsl.select(
                ACCOUNT.ID,
                ACCOUNT.UID,
                ACCOUNT.NAME,
                ACCOUNT.CURRENCY_CODE,
                ACCOUNT.CLOSED_ON,
                ACCOUNT.IS_VALUE_ONLY)
            .from(ACCOUNT)
            .where(ACCOUNT.KIND.eq("investment"))
            .orderBy(ACCOUNT.SORT_ORDER, ACCOUNT.NAME, ACCOUNT.ID)
            .fetch()) {
      long accountId = r.get(ACCOUNT.ID);
      String currency = r.get(ACCOUNT.CURRENCY_CODE);
      List<Holding> holdings = new ArrayList<>();
      for (Key key : keysByAccount.getOrDefault(accountId, List.of())) {
        SecurityInfo security = securities.get(key.securityId());
        Price price = prices.get(key.securityId());
        Holdings.Figures f =
            Holdings.figures(
                activities.getOrDefault(key, List.of()),
                lots.getOrDefault(key, List.of()),
                splits.getOrDefault(key.securityId(), List.of()),
                price == null ? null : price.priceE10(),
                price == null ? null : price.asOf(),
                security.minorUnits());
        // A quantity shown as 0 is shown with no cost.
        Long cost = f.quantityE8() == 0 ? Long.valueOf(0) : f.costBasisCents();
        HoldingItem item =
            new HoldingItem(
                security.uid(),
                security.name(),
                security.symbol(),
                security.currency(),
                f.quantityE8(),
                f.priceE10(),
                price == null ? null : price.asOf(),
                f.marketValueCents(),
                cost,
                security.currency().equals(currency)
                    ? Holdings.difference(f.marketValueCents(), cost)
                    : null,
                f.realisedGainCents());
        holdings.add(new Holding(item, f, security.minorUnits()));
      }
      holdings.sort(
          Comparator.comparing(
                  (Holding h) -> h.item().securityName(), String.CASE_INSENSITIVE_ORDER)
              .thenComparing(h -> h.item().securityUid()));
      Set<Long> cashIds = linkedIds.getOrDefault(accountId, Set.of());
      List<LinkedCash> linkedCash =
          byId.entrySet().stream()
              .filter(e -> cashIds.contains(e.getKey()))
              .map(Map.Entry::getValue)
              .toList();
      List<HoldingItem> items = holdings.stream().map(Holding::item).toList();
      accounts.add(
          new AccountHoldings(
              account(r, currency, items, balances, valuedOn, linkedCash), holdings));
    }
    return accounts;
  }

  private static InvestmentAccount account(
      Record r,
      String currency,
      List<HoldingItem> holdings,
      Map<Long, Long> balances,
      Map<Long, String> valuedOn,
      List<LinkedCash> linkedCash) {
    long accountId = r.get(ACCOUNT.ID);
    boolean valueOnly = r.get(ACCOUNT.IS_VALUE_ONLY) == 1;
    long cash = balances.getOrDefault(accountId, 0L);

    List<Long> values = new ArrayList<>();
    List<Long> costs = new ArrayList<>();
    List<Long> realised = new ArrayList<>();
    for (HoldingItem h : holdings) {
      realised.add(h.realisedGainCents());
      // A sold-out holding adds nothing, whatever its price or currency.
      Long value = h.marketValueCents();
      if (Holdings.isHeld(h.quantityE8(), value)) {
        values.add(h.currency().equals(currency) ? value : null);
      }
      if (h.quantityE8() != 0) {
        costs.add(h.costBasisCents());
      }
    }
    Long marketValue = Holdings.sum(values);
    Long costBasis = Holdings.sum(costs);

    Long value;
    if (valueOnly) {
      value = cash;
    } else if (marketValue == null
        || linkedCash.stream().anyMatch(l -> !l.currency().equals(currency))) {
      value = null;
    } else {
      List<Long> parts = new ArrayList<>(List.of(marketValue, cash));
      linkedCash.forEach(l -> parts.add(l.balanceCents()));
      value = Holdings.sum(parts);
    }

    return new InvestmentAccount(
        r.get(ACCOUNT.UID),
        r.get(ACCOUNT.NAME),
        currency,
        r.get(ACCOUNT.CLOSED_ON) != null,
        valueOnly,
        cash,
        valueOnly ? valuedOn.get(accountId) : null,
        linkedCash,
        holdings,
        marketValue,
        costBasis,
        Holdings.difference(marketValue, costBasis),
        Holdings.sum(realised),
        value);
  }

  @OpenApi(
      path = PRICES_PATH,
      methods = HttpMethod.POST,
      operationId = "putSecurityPrice",
      summary = "Enter a security's price for a day, replacing any price held for that day",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = PriceInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SecurityPriceItem.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void putPrice(Context ctx) {
    RequestBody body = RequestBody.read(ctx, PRICE_FIELDS);
    String asOf = body.requiredDate("asOf");
    long priceE10 = body.requiredLong("priceE10");
    if (priceE10 < 0) {
      throw RequestBody.badRequest("priceE10");
    }
    String currencyCode = body.requiredString("currencyCode");
    String uid = ctx.pathParam("uid");
    ctx.json(
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  DSLContext dsl = tx.dsl();
                  // Take the write lock first, so the currency cannot change between the check
                  // and the insert.
                  dsl.update(SECURITY)
                      .set(SECURITY.KIND, SECURITY.KIND)
                      .where(DSL.falseCondition())
                      .execute();
                  Record security =
                      dsl.select(SECURITY.ID, SECURITY.CURRENCY_CODE)
                          .from(SECURITY)
                          .where(SECURITY.UID.eq(uid))
                          .fetchOne();
                  if (security == null) {
                    throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
                  }
                  String current = security.get(SECURITY.CURRENCY_CODE);
                  if (!current.equals(currencyCode)) {
                    throw new ApiException(
                        409,
                        ErrorCode.SECURITY_CURRENCY_CHANGED,
                        Map.of("field", "currencyCode", "currency", current));
                  }
                  long securityId = security.get(SECURITY.ID);
                  dsl.insertInto(SECURITY_PRICE)
                      .set(SECURITY_PRICE.SECURITY_ID, securityId)
                      .set(SECURITY_PRICE.AS_OF, asOf)
                      .set(SECURITY_PRICE.PRICE_E10, priceE10)
                      .set(SECURITY_PRICE.SOURCE, "manual")
                      .onConflict(SECURITY_PRICE.SECURITY_ID, SECURITY_PRICE.AS_OF)
                      .doUpdate()
                      .set(SECURITY_PRICE.PRICE_E10, priceE10)
                      .set(SECURITY_PRICE.SOURCE, "manual")
                      .execute();
                  return new SecurityPriceItem(uid, asOf, priceE10, "manual");
                }));
  }

  @OpenApi(
      path = VALUATIONS_PATH,
      methods = HttpMethod.POST,
      operationId = "createValuation",
      summary =
          "Record a value-only account's value on a day, as a valuation adjustment for the"
              + " difference",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ValuationInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = ValuationItem.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void createValuation(Context ctx) {
    RequestBody body = RequestBody.read(ctx, VALUATION_FIELDS);
    String postedOn = body.requiredDate("postedOn");
    long valueCents = body.requiredLong("valueCents");
    String currencyCode = body.requiredString("currencyCode");
    String memo = body.optionalString("memo");
    String clientUid = body.optionalString("uid");
    if (clientUid != null && !Uid.isValid(clientUid)) {
      throw new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", "uid"));
    }
    String uid = ctx.pathParam("uid");
    ValuationItem created =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  DSLContext dsl = tx.dsl();
                  // Take the write lock before reading the balance: a write that waits for it
                  // waits on the busy timeout, whereas one whose snapshot went stale would fail.
                  // SQLite starts the write transaction with this statement, though it changes
                  // no row.
                  dsl.update(TXN)
                      .set(TXN.ACCOUNT_ID, TXN.ACCOUNT_ID)
                      .where(DSL.falseCondition())
                      .execute();
                  Record account =
                      dsl.select(ACCOUNT.ID, ACCOUNT.IS_VALUE_ONLY, ACCOUNT.CURRENCY_CODE)
                          .from(ACCOUNT)
                          .where(ACCOUNT.UID.eq(uid))
                          .fetchOne();
                  if (account == null) {
                    throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
                  }
                  if (account.get(ACCOUNT.IS_VALUE_ONLY) != 1) {
                    throw new ApiException(409, ErrorCode.NOT_VALUE_ONLY, Map.of());
                  }
                  AccountStore.requireEntryCurrency(
                      currencyCode, account.get(ACCOUNT.CURRENCY_CODE), "currencyCode");
                  long accountId = account.get(ACCOUNT.ID);
                  if (clientUid != null) {
                    ValuationItem again =
                        replay(dsl, clientUid, accountId, postedOn, valueCents, memo);
                    if (again != null) {
                      return again;
                    }
                  }
                  long balance =
                      dsl.select(DSL.coalesce(DSL.sum(TXN.AMOUNT_CENTS).coerce(Long.class), 0L))
                          .from(TXN)
                          .where(TXN.ACCOUNT_ID.eq(accountId))
                          .and(TXN.IS_VOID.eq(0L))
                          .and(TXN.POSTED_ON.le(postedOn))
                          .fetchSingle()
                          .value1();
                  long amount = amountWithinRange(dsl, accountId, postedOn, valueCents, balance);
                  String txnUid = clientUid != null ? clientUid : Uid.next();
                  long txnId =
                      dsl.insertInto(TXN)
                          .set(TXN.UID, txnUid)
                          .set(TXN.ACCOUNT_ID, accountId)
                          .set(TXN.POSTED_ON, postedOn)
                          .set(TXN.KIND, "valuation")
                          .set(TXN.MEMO, memo)
                          .set(TXN.AMOUNT_CENTS, amount)
                          .returning(TXN.ID)
                          .fetchSingle()
                          .get(TXN.ID);
                  dsl.insertInto(TXN_SPLIT)
                      .set(TXN_SPLIT.UID, Uid.next())
                      .set(TXN_SPLIT.TXN_ID, txnId)
                      .set(TXN_SPLIT.LINE_NO, 0L)
                      .set(TXN_SPLIT.AMOUNT_CENTS, amount)
                      .execute();
                  return new ValuationItem(txnUid, postedOn, amount, valueCents);
                });
    ctx.status(201).json(created);
  }

  /**
   * The answer to a request whose uid is already in use: the stored valuation when it is the one
   * this request would make (same account, date, memo and value, and nothing has changed it since:
   * its revision is still 0, no row has been put before it since, and the balance through it is
   * still the value; an edit or delete of an earlier row is not detected), else {@link
   * ErrorCode#UID_IN_USE}, as is the uid of a deleted transaction. Null when the uid is free.
   * Writes nothing.
   */
  private static ValuationItem replay(
      DSLContext dsl,
      String clientUid,
      long accountId,
      String postedOn,
      long valueCents,
      String memo) {
    Record t =
        dsl.select(
                TXN.ID,
                TXN.ACCOUNT_ID,
                TXN.KIND,
                TXN.POSTED_ON,
                TXN.MEMO,
                TXN.AMOUNT_CENTS,
                TXN.REVISION,
                TXN.IS_VOID)
            .from(TXN)
            .where(TXN.UID.eq(clientUid))
            .fetchOne();
    if (t == null) {
      if (dsl.fetchExists(
          DELETED_ROW,
          DELETED_ROW.TABLE_NAME.eq(TXN.getName()).and(DELETED_ROW.ROW_KEY.eq(clientUid)))) {
        throw new ApiException(409, ErrorCode.UID_IN_USE, Map.of());
      }
      return null;
    }
    long id = t.get(TXN.ID);
    // The balance through this row, as it was when made: it came last on its date.
    long through =
        dsl.select(DSL.coalesce(DSL.sum(TXN.AMOUNT_CENTS).coerce(Long.class), 0L))
            .from(TXN)
            .where(TXN.ACCOUNT_ID.eq(accountId))
            .and(TXN.IS_VOID.eq(0L))
            .and(TXN.POSTED_ON.lt(postedOn).or(TXN.POSTED_ON.eq(postedOn).and(TXN.ID.le(id))))
            .fetchSingle()
            .value1();
    // A row put before this one in the account's order after it was made (a later id, an earlier
    // place) (one that counts and is not zero) has moved the balance through it, so the value it
    // was made for can no longer be told
    // from the ledger: the request is not known to be the same.
    boolean movedByLaterInsert =
        dsl.fetchExists(
            TXN,
            TXN.ACCOUNT_ID
                .eq(accountId)
                .and(TXN.ID.gt(id))
                .and(TXN.IS_VOID.eq(0L))
                .and(TXN.AMOUNT_CENTS.ne(0L))
                .and(TXN.POSTED_ON.lt(postedOn).or(TXN.POSTED_ON.eq(postedOn).and(TXN.ID.lt(id)))));
    boolean same =
        !movedByLaterInsert
            && t.get(TXN.ACCOUNT_ID) == accountId
            && "valuation".equals(t.get(TXN.KIND))
            && t.get(TXN.REVISION) == 0
            && t.get(TXN.IS_VOID) == 0
            && postedOn.equals(t.get(TXN.POSTED_ON))
            && Objects.equals(memo, t.get(TXN.MEMO))
            && through == valueCents;
    if (!same) {
      throw new ApiException(409, ErrorCode.UID_IN_USE, Map.of());
    }
    return new ValuationItem(clientUid, postedOn, t.get(TXN.AMOUNT_CENTS), valueCents);
  }

  /**
   * The adjustment that takes the balance up to {@code postedOn} to {@code valueCents}. The new row
   * comes last on its date, so the running balance after it is the value, and every later row's
   * running balance moves by the adjustment: all of them must still fit in a long, or the request
   * is refused (field {@code valueCents}) and nothing is written.
   */
  private static long amountWithinRange(
      DSLContext dsl, long accountId, String postedOn, long valueCents, long balance) {
    try {
      long amount = Math.subtractExact(valueCents, balance);
      long running = valueCents;
      for (long later :
          dsl.select(TXN.AMOUNT_CENTS)
              .from(TXN)
              .where(TXN.ACCOUNT_ID.eq(accountId))
              .and(TXN.IS_VOID.eq(0L))
              .and(TXN.POSTED_ON.gt(postedOn))
              .orderBy(TXN.POSTED_ON, TXN.ID)
              .fetch(TXN.AMOUNT_CENTS)) {
        running = Math.addExact(running, later);
      }
      return amount;
    } catch (ArithmeticException e) {
      throw RequestBody.badRequest("valueCents");
    }
  }
}
