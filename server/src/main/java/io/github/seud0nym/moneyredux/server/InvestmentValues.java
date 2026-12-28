package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.db.tables.SecurityPrice;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Select;
import org.jooq.impl.DSL;

/**
 * What an investment account is worth: the one rule, and the reads it needs, behind both {@code GET
 * /api/investments} and {@code GET /api/accounts}, so the two always agree. The lots are not read
 * here: they say what a holding cost, not what it is worth.
 */
final class InvestmentValues {

  /**
   * SQLite's sum fails if it does not fit in 64 bits, so quantities and totals are added up in two
   * parts, each far from that: how many times they hold this number, and the rest.
   */
  private static final long SUM_PART = 1_000_000_000L;

  private static final Field<BigDecimal> QUANTITY_HIGH =
      DSL.sum(INVESTMENT_TXN.QUANTITY_E8.div(DSL.inline(SUM_PART))).as("quantity_high");
  private static final Field<BigDecimal> QUANTITY_LOW =
      DSL.sum(INVESTMENT_TXN.QUANTITY_E8.mod(DSL.inline(SUM_PART))).as("quantity_low");
  private static final Field<BigDecimal> TOTAL_HIGH =
      DSL.sum(INVESTMENT_TXN.TOTAL_CENTS.div(DSL.inline(SUM_PART))).as("total_high");
  private static final Field<BigDecimal> TOTAL_LOW =
      DSL.sum(INVESTMENT_TXN.TOTAL_CENTS.mod(DSL.inline(SUM_PART))).as("total_low");
  private static final Field<String> LAST_POSTED_ON = DSL.max(TXN.POSTED_ON).as("last_posted_on");

  private InvestmentValues() {}

  /** A holding's key: the account and the security. */
  record Key(long accountId, long securityId) {}

  record SecurityInfo(String uid, String name, String symbol, String currency, int minorUnits) {}

  record Price(String asOf, long priceE10) {}

  /** What a holding brings to its account's market value: see {@link HoldingItem}. */
  record Held(String currency, long quantityE8, Long marketValueCents) {}

  // ---- the rule --------------------------------------------------------------------------------

  /**
   * The market value of an account's holdings; null if one is unknown or priced in another
   * currency. A sold-out holding adds nothing, whatever its price or currency.
   */
  static Long marketValue(String accountCurrency, List<Held> holdings) {
    List<Long> values = new ArrayList<>();
    for (Held h : holdings) {
      if (Holdings.isHeld(h.quantityE8(), h.marketValueCents())) {
        values.add(h.currency().equals(accountCurrency) ? h.marketValueCents() : null);
      }
    }
    return Holdings.sum(values);
  }

  /**
   * An account's value: its securities, its own cash and its linked cash, or a value-only account's
   * balance. Null if the market value is null or a linked account's currency differs.
   */
  static Long value(
      boolean valueOnly,
      String accountCurrency,
      long ownCashCents,
      Long marketValueCents,
      List<LinkedCash> linkedCash) {
    if (valueOnly) {
      return ownCashCents;
    }
    if (marketValueCents == null
        || linkedCash.stream().anyMatch(l -> !l.currency().equals(accountCurrency))) {
      return null;
    }
    List<Long> parts = new ArrayList<>(List.of(marketValueCents, ownCashCents));
    linkedCash.forEach(l -> parts.add(l.balanceCents()));
    return Holdings.sum(parts);
  }

  /**
   * The market value of each account's holdings, by account id. An account that has never held a
   * security has no entry; one whose value is unknown has a null one.
   *
   * @param currencies each investment account's currency, by account id
   */
  static Map<Long, Long> marketValues(DSLContext dsl, String today, Map<Long, String> currencies) {
    Map<Key, List<Holdings.Activity>> activities = activities(dsl, today);
    if (activities.isEmpty()) {
      return Map.of();
    }
    Map<Long, SecurityInfo> securities = securities(dsl);
    Map<Long, Price> prices = latestPrices(dsl, today);
    Map<Long, List<Holdings.Split>> splits = splits(dsl, today);
    Map<Long, List<Held>> held = new HashMap<>();
    activities.forEach(
        (key, list) -> {
          SecurityInfo security = securities.get(key.securityId());
          Price price = prices.get(key.securityId());
          Holdings.Figures f =
              Holdings.figures(
                  list,
                  List.of(),
                  null,
                  splits.getOrDefault(key.securityId(), List.of()),
                  price == null ? null : price.priceE10(),
                  price == null ? null : price.asOf(),
                  security.minorUnits());
          Holdings.add(
              held,
              key.accountId(),
              new Held(security.currency(), f.quantityE8(), f.marketValueCents()));
        });
    Map<Long, Long> out = new HashMap<>();
    currencies.forEach(
        (accountId, currency) -> {
          List<Held> holdings = held.get(accountId);
          if (holdings != null) {
            out.put(accountId, marketValue(currency, holdings));
          }
        });
    return out;
  }

  // ---- the reads -------------------------------------------------------------------------------

  /**
   * The activities of each investment account's holdings, void ones left out. Those of one kind
   * between two of the security's splits come added together, as one activity dated within that
   * time: every date there is put in today's units alike, so a quantity worked out from them is the
   * same, from a few rows instead of decades of them.
   */
  static Map<Key, List<Holdings.Activity>> activities(DSLContext dsl, String today) {
    Map<Key, List<Holdings.Activity>> out = new LinkedHashMap<>();
    activitiesQuery(dsl, today)
        .forEach(
            r ->
                Holdings.add(
                    out,
                    new Key(r.get(TXN.ACCOUNT_ID), r.get(INVESTMENT_TXN.SECURITY_ID)),
                    new Holdings.Activity(
                        r.get(LAST_POSTED_ON),
                        r.get(INVESTMENT_TXN.ACTIVITY),
                        whole(r.get(QUANTITY_HIGH), r.get(QUANTITY_LOW)),
                        whole(r.get(TOTAL_HIGH), r.get(TOTAL_LOW)))));
    return out;
  }

  /** The sum whose two parts these are; null if there was nothing to add up. */
  private static BigInteger whole(BigDecimal high, BigDecimal low) {
    return high == null
        ? null
        : high.toBigIntegerExact()
            .multiply(BigInteger.valueOf(SUM_PART))
            .add(low.toBigIntegerExact());
  }

  /**
   * The cross joins fix SQLite's join order: from the few investment accounts to their own rows of
   * the covering index {@code txn_register}, not through every transaction of the book.
   */
  static Select<? extends Record> activitiesQuery(DSLContext dsl, String today) {
    // The first split to come after the activity: the same for all those between two splits.
    Field<String> nextSplit =
        DSL.field(
                DSL.select(DSL.min(SECURITY_SPLIT.EFFECTIVE_ON))
                    .from(SECURITY_SPLIT)
                    .where(SECURITY_SPLIT.SECURITY_ID.eq(INVESTMENT_TXN.SECURITY_ID))
                    .and(SECURITY_SPLIT.EFFECTIVE_ON.gt(TXN.POSTED_ON))
                    .and(SECURITY_SPLIT.EFFECTIVE_ON.le(today)))
            .as("next_split");
    return dsl.select(
            TXN.ACCOUNT_ID,
            INVESTMENT_TXN.SECURITY_ID,
            INVESTMENT_TXN.ACTIVITY,
            nextSplit,
            LAST_POSTED_ON,
            QUANTITY_HIGH,
            QUANTITY_LOW,
            TOTAL_HIGH,
            TOTAL_LOW)
        .from(ACCOUNT)
        .crossJoin(TXN)
        .crossJoin(INVESTMENT_TXN)
        .where(ACCOUNT.KIND.eq("investment"))
        .and(TXN.ACCOUNT_ID.eq(ACCOUNT.ID))
        .and(TXN.IS_VOID.eq(0L))
        .and(TXN.POSTED_ON.le(today))
        .and(INVESTMENT_TXN.TXN_ID.eq(TXN.ID))
        .and(INVESTMENT_TXN.SECURITY_ID.isNotNull())
        .groupBy(TXN.ACCOUNT_ID, INVESTMENT_TXN.SECURITY_ID, INVESTMENT_TXN.ACTIVITY, nextSplit);
  }

  /**
   * Every activity of these securities, one by one, for {@link AverageCost}: void ones left out. By
   * security id.
   */
  static Map<Long, List<AverageCost.Dated>> datedActivities(
      DSLContext dsl, String today, Collection<Long> securityIds) {
    Map<Long, List<AverageCost.Dated>> out = new HashMap<>();
    dsl.select(
            TXN.ID,
            TXN.ACCOUNT_ID,
            ACCOUNT.CURRENCY_CODE,
            TXN.POSTED_ON,
            INVESTMENT_TXN.SECURITY_ID,
            INVESTMENT_TXN.ACTIVITY,
            INVESTMENT_TXN.QUANTITY_E8,
            INVESTMENT_TXN.TOTAL_CENTS,
            INVESTMENT_TXN.TRANSFER_TXN_ID)
        .from(INVESTMENT_TXN)
        .join(TXN)
        .on(TXN.ID.eq(INVESTMENT_TXN.TXN_ID))
        .join(ACCOUNT)
        .on(ACCOUNT.ID.eq(TXN.ACCOUNT_ID))
        .where(INVESTMENT_TXN.SECURITY_ID.in(securityIds))
        .and(ACCOUNT.KIND.eq("investment"))
        .and(TXN.IS_VOID.eq(0L))
        .and(TXN.POSTED_ON.le(today))
        .forEach(
            r ->
                Holdings.add(
                    out,
                    r.get(INVESTMENT_TXN.SECURITY_ID),
                    new AverageCost.Dated(
                        r.get(TXN.ID),
                        r.get(TXN.ACCOUNT_ID),
                        r.get(ACCOUNT.CURRENCY_CODE),
                        r.get(TXN.POSTED_ON),
                        r.get(INVESTMENT_TXN.ACTIVITY),
                        r.get(INVESTMENT_TXN.QUANTITY_E8),
                        r.get(INVESTMENT_TXN.TOTAL_CENTS),
                        r.get(INVESTMENT_TXN.TRANSFER_TXN_ID))));
    return out;
  }

  static Map<Long, SecurityInfo> securities(DSLContext dsl) {
    Map<Long, SecurityInfo> out = new HashMap<>();
    securitiesQuery(dsl)
        .forEach(
            r ->
                out.put(
                    r.get(SECURITY.ID),
                    new SecurityInfo(
                        r.get(SECURITY.UID),
                        r.get(SECURITY.NAME),
                        r.get(SECURITY.SYMBOL),
                        r.get(SECURITY.CURRENCY_CODE),
                        Math.toIntExact(r.get(CURRENCY.MINOR_UNITS)))));
    return out;
  }

  static Select<? extends Record> securitiesQuery(DSLContext dsl) {
    return dsl.select(
            SECURITY.ID,
            SECURITY.UID,
            SECURITY.NAME,
            SECURITY.SYMBOL,
            SECURITY.CURRENCY_CODE,
            CURRENCY.MINOR_UNITS)
        .from(SECURITY)
        .join(CURRENCY)
        .on(CURRENCY.CODE.eq(SECURITY.CURRENCY_CODE));
  }

  /** The latest price of each security up to {@code today}: a later one is not in effect yet. */
  static Map<Long, Price> latestPrices(DSLContext dsl, String today) {
    Map<Long, Price> out = new HashMap<>();
    latestPricesQuery(dsl, today)
        .forEach(
            r ->
                out.put(
                    r.get(SECURITY_PRICE.SECURITY_ID),
                    new Price(r.get(SECURITY_PRICE.AS_OF), r.get(SECURITY_PRICE.PRICE_E10))));
    return out;
  }

  /**
   * One step into the key (security_id, as_of) for each security: the cross join keeps SQLite from
   * reading decades of daily prices instead.
   */
  static Select<? extends Record> latestPricesQuery(DSLContext dsl, String today) {
    SecurityPrice p = SECURITY_PRICE.as("p");
    return dsl.select(SECURITY_PRICE.SECURITY_ID, SECURITY_PRICE.AS_OF, SECURITY_PRICE.PRICE_E10)
        .from(SECURITY)
        .crossJoin(SECURITY_PRICE)
        .where(SECURITY_PRICE.SECURITY_ID.eq(SECURITY.ID))
        .and(
            SECURITY_PRICE.AS_OF.eq(
                DSL.select(DSL.max(p.AS_OF))
                    .from(p)
                    .where(p.SECURITY_ID.eq(SECURITY.ID))
                    .and(p.AS_OF.le(today))));
  }

  /** Only splits in effect: a split announced for a later date changes nothing yet. */
  static Map<Long, List<Holdings.Split>> splits(DSLContext dsl, String today) {
    Map<Long, List<Holdings.Split>> out = new HashMap<>();
    splitsQuery(dsl, today)
        .forEach(
            r ->
                Holdings.add(
                    out,
                    r.get(SECURITY_SPLIT.SECURITY_ID),
                    new Holdings.Split(
                        r.get(SECURITY_SPLIT.EFFECTIVE_ON),
                        r.get(SECURITY_SPLIT.NEW_UNITS),
                        r.get(SECURITY_SPLIT.OLD_UNITS))));
    return out;
  }

  static Select<? extends Record> splitsQuery(DSLContext dsl, String today) {
    return dsl.select(
            SECURITY_SPLIT.SECURITY_ID,
            SECURITY_SPLIT.EFFECTIVE_ON,
            SECURITY_SPLIT.NEW_UNITS,
            SECURITY_SPLIT.OLD_UNITS)
        .from(SECURITY_SPLIT)
        .where(SECURITY_SPLIT.EFFECTIVE_ON.le(today));
  }
}
