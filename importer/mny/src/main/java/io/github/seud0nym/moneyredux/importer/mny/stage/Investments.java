package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * SEC, SP, TRN_INV and LOT rows, plus staged investment transactions, to staging securities,
 * prices, transaction details, lots and holdings. Pure.
 *
 * <p>Holdings: for each account and security, the sum over non-void investment transactions with a
 * TRN_INV detail of {@code sign(act) x qty}. The sign of each activity code comes from {@link
 * #DEFAULT_SIGNS}; the value search ({@link ValueSearch}) checks it against Money's account values.
 */
public final class Investments {

  /**
   * Quantity effect per Money activity code. Codes named from the synthetic sample (2026-12-03),
   * where every activity was entered once with its name in the memo:
   *
   * <ul>
   *   <li>add: 1 Buy, 9 Reinvest Dividend, 10 Reinvest Interest, 12 Add Shares, 27 Reinvest Untaxed
   *       Cap Gains, 28 Reinvest Tapered Cap Gains, 29 Reinvest Taxed Cap Gains, 32 Transfer In;
   *   <li>remove: 2 Sell, 13 Remove Shares, 33 Transfer Out;
   *   <li>short positions, netted into the holding: 21 Short Sell and 34 Transfer In Short lower
   *       it, 22 Cover Short and 35 Transfer Out Short raise it (Money's Portfolio Manager nets
   *       them too: 187 long and 1 short shows as 186);
   *   <li>no shares: 3 Dividend, 4 Interest, 6 Other Income, 7 Other Expense, 8 Return of Capital,
   *       24 Untaxed Cap Gains Dist, 25 Cap Gains with Taper Relief, 26 Taxed Cap Gains Dist, and
   *       anything else.
   * </ul>
   *
   * The value search on the real file (2026-12-01) matched 7 of 8 account values with the
   * add/remove codes it holds. The activity code is staged unchanged ({@code src_act}), so a target
   * that keeps shorts apart can split them out.
   */
  public static final Map<Long, Integer> DEFAULT_SIGNS =
      Map.ofEntries(
          Map.entry(1L, 1),
          Map.entry(9L, 1),
          Map.entry(10L, 1),
          Map.entry(12L, 1),
          Map.entry(27L, 1),
          Map.entry(28L, 1),
          Map.entry(29L, 1),
          Map.entry(32L, 1),
          Map.entry(2L, -1),
          Map.entry(13L, -1),
          Map.entry(33L, -1),
          Map.entry(21L, -1),
          Map.entry(34L, -1),
          Map.entry(22L, 1),
          Map.entry(35L, 1));

  /**
   * Staging kind per Money security type code (SEC.sct), named from the synthetic sample
   * (2026-12-24), whose securities are named after their type. 6 and 8 have not been seen. 10 is
   * Money's own "other"; 9 is on the {@code *Cash*} row Money makes itself.
   */
  static final Map<Long, String> SECURITY_KINDS =
      Map.of(
          1L, "share",
          2L, "managed_fund",
          3L, "bond",
          4L, "cash",
          5L, "bond",
          7L, "index",
          9L, "cash",
          10L, "other");

  public record SecRow(long hsec, String name, String symbol, Long sct, boolean hidden) {}

  public record PriceRow(long hsp, long hsec, String dt, Double price) {}

  public record DetailRow(
      long htrn, Double price, Double qty, String commission, Long lott, String interest) {}

  public record LotRow(
      long hlot,
      long hacct,
      long hsec,
      Double qty,
      String dtOpen,
      String dtClose,
      Long htrnOpen,
      Long htrnClose,
      Long hlotOpen,
      Long lott) {}

  public record Security(
      long id, String name, String symbol, String kind, Long srcType, boolean hidden) {}

  /**
   * {@code fromTransaction}: no price-list entry; the security's latest transaction price, as Money
   * shows it.
   */
  public record Price(long securityId, LocalDate asOf, long priceMicros, boolean fromTransaction) {
    public Price(long securityId, LocalDate asOf, long priceMicros) {
      this(securityId, asOf, priceMicros, false);
    }
  }

  public record Detail(
      long htrn,
      Long quantityE6,
      Long priceMicros,
      Long commissionCents,
      Long interestCents,
      Long lott) {}

  public record Lot(
      long id,
      long accountId,
      long securityId,
      long quantityE6,
      LocalDate openedOn,
      LocalDate closedOn,
      Long openHtrn,
      Long closeHtrn,
      Long openLotId,
      Long srcType) {
    public boolean open() {
      return closeHtrn == null && closedOn == null;
    }
  }

  public record Holding(long accountId, long securityId, long quantityE6) {}

  /**
   * Quantity (x1e6, unsigned as stored) per account, security and activity code; input to the value
   * search.
   */
  public record QtyKey(long accountId, long securityId, long act) {}

  public record Result(
      List<Security> securities,
      List<Price> prices,
      Map<Long, Detail> details,
      List<Lot> lots,
      List<Holding> holdings,
      List<Holding> negativeHoldings,
      Map<QtyKey, Long> quantities,
      Map<QtyKey, Integer> quantityCounts,
      Map<Long, Long> securityTypes,
      Map<Long, LocalDate> txnPriceDates,
      Map<Long, Long> txnPrices,
      int priceRows,
      int detailRows,
      int detailsAttached,
      int lotRows,
      int lotsSkipped,
      Tally tally,
      Map<Long, Integer> typeCounts) {}

  private Investments() {}

  public static Result transform(
      List<SecRow> secRows,
      List<PriceRow> priceRows,
      List<DetailRow> detailRows,
      List<LotRow> lotRows,
      List<Transactions.InvestmentTxn> investments,
      Set<Long> accountIds,
      Map<Long, Integer> signs) {
    Tally tally = new Tally();

    // Securities.
    Set<Long> secIds = new HashSet<>();
    Map<Long, Integer> types = new TreeMap<>();
    List<Security> securities = new ArrayList<>();
    List<SecRow> ss = new ArrayList<>(secRows);
    ss.sort(Comparator.comparingLong(SecRow::hsec));
    for (SecRow r : ss) {
      if (!secIds.add(r.hsec())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hsec());
      }
      types.merge(r.sct() == null ? -1L : r.sct(), 1, Integer::sum);
      String name = MoneyValues.clean(r.name());
      if (name == null) {
        name = "Security " + r.hsec();
        tally.add(Adjustment.NAME_MISSING);
      }
      String kind = r.sct() == null ? null : SECURITY_KINDS.get(r.sct());
      if (kind == null) {
        kind = "other";
        tally.add(Adjustment.SECURITY_TYPE_UNKNOWN);
      }
      securities.add(
          new Security(r.hsec(), name, MoneyValues.clean(r.symbol()), kind, r.sct(), r.hidden()));
    }

    // Prices: one per security and day; on a tie the latest entered (highest hsp) wins.
    Map<Long, Map<LocalDate, long[]>> byDay = new TreeMap<>();
    for (PriceRow r : priceRows) {
      LocalDate d = MoneyValues.usableDate(r.dt());
      if (!secIds.contains(r.hsec())) {
        tally.add(Adjustment.PRICE_SECURITY_MISSING);
        continue;
      }
      if (d == null || r.price() == null || r.price() < 0) {
        tally.add(Adjustment.PRICE_UNUSABLE);
        continue;
      }
      long micros = micros(r.price());
      long[] prev = byDay.computeIfAbsent(r.hsec(), k -> new TreeMap<>()).get(d);
      if (prev != null) {
        tally.add(Adjustment.PRICE_SAME_DAY_DUPLICATE);
        if (prev[0] > r.hsp()) {
          continue;
        }
      }
      byDay.get(r.hsec()).put(d, new long[] {r.hsp(), micros});
    }
    List<Price> prices = new ArrayList<>();
    byDay.forEach((sec, days) -> days.forEach((d, v) -> prices.add(new Price(sec, d, v[1]))));

    // Transaction details.
    Map<Long, Transactions.InvestmentTxn> invById = new HashMap<>();
    investments.forEach(i -> invById.put(i.id(), i));
    Map<Long, Detail> details = new TreeMap<>();
    Map<Long, Long> txnPrices = new HashMap<>();
    Map<Long, LocalDate> txnPriceDates = new HashMap<>();
    for (DetailRow r : detailRows) {
      Transactions.InvestmentTxn inv = invById.get(r.htrn());
      if (inv == null) {
        tally.add(Adjustment.DETAIL_WITHOUT_INVESTMENT_TXN);
        continue;
      }
      if (details.containsKey(r.htrn())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.htrn());
      }
      Long qty = r.qty() == null ? null : micros(r.qty());
      if (qty != null && qty < 0) {
        tally.add(Adjustment.QUANTITY_NEGATIVE_IN_MONEY);
      }
      Long price = r.price() == null ? null : micros(r.price());
      details.put(
          r.htrn(),
          new Detail(
              r.htrn(),
              qty,
              price,
              cents(r.commission(), r.htrn()),
              cents(r.interest(), r.htrn()),
              r.lott()));
      if (price != null
          && price > 0
          && !inv.isVoid()
          && inv.securityId() != null
          && secIds.contains(inv.securityId())) {
        LocalDate prevDate = txnPriceDates.get(inv.securityId());
        if (prevDate == null || !inv.postedOn().isBefore(prevDate)) {
          txnPriceDates.put(inv.securityId(), inv.postedOn());
          txnPrices.put(inv.securityId(), price);
        }
      }
    }

    // A security with no price-list entry takes its latest transaction price (Money's "last price";
    // verified on
    // the sample file, 2026-12-02: a savings bond bought at 1.00 with no price list is valued at
    // 1.00).
    Set<Long> listed = new HashSet<>(byDay.keySet());
    for (Map.Entry<Long, Long> e : new TreeMap<>(txnPrices).entrySet()) {
      if (!listed.contains(e.getKey())) {
        prices.add(new Price(e.getKey(), txnPriceDates.get(e.getKey()), e.getValue(), true));
        tally.add(Adjustment.PRICE_FROM_TRANSACTION);
      }
    }

    // Quantities and holdings.
    Comparator<QtyKey> order =
        Comparator.comparingLong(QtyKey::accountId)
            .thenComparingLong(QtyKey::securityId)
            .thenComparingLong(QtyKey::act);
    Map<QtyKey, Long> quantities = new TreeMap<>(order);
    Map<QtyKey, Integer> quantityCounts = new TreeMap<>(order);
    for (Transactions.InvestmentTxn inv : investments) {
      Detail d = details.get(inv.id());
      if (inv.isVoid() || d == null || d.quantityE6() == null || d.quantityE6() == 0) {
        continue;
      }
      if (inv.securityId() == null || !secIds.contains(inv.securityId())) {
        tally.add(Adjustment.QUANTITY_SECURITY_MISSING);
        continue;
      }
      QtyKey key =
          new QtyKey(inv.accountId(), inv.securityId(), inv.act() == null ? -1 : inv.act());
      quantities.merge(key, d.quantityE6(), Long::sum);
      quantityCounts.merge(key, 1, Integer::sum);
    }
    Map<Long, Map<Long, Long>> held = holdings(quantities, signs);
    List<Holding> holdings = new ArrayList<>();
    List<Holding> negative = new ArrayList<>();
    held.forEach(
        (acct, secs) ->
            secs.forEach(
                (sec, q) -> {
                  if (q > 0) {
                    holdings.add(new Holding(acct, sec, q));
                  } else if (q < 0) {
                    negative.add(new Holding(acct, sec, q));
                    tally.add(Adjustment.HOLDING_NEGATIVE);
                  }
                }));

    // Lots.
    List<Lot> lots = new ArrayList<>();
    int lotsSkipped = 0;
    Set<Long> lotIds = new HashSet<>();
    for (LotRow r : lotRows) {
      if (!lotIds.add(r.hlot())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hlot());
      }
      if (!accountIds.contains(r.hacct()) || !secIds.contains(r.hsec()) || r.qty() == null) {
        tally.add(Adjustment.LOT_UNUSABLE);
        lotsSkipped++;
        continue;
      }
      lots.add(
          new Lot(
              r.hlot(),
              r.hacct(),
              r.hsec(),
              micros(r.qty()),
              MoneyValues.usableDate(r.dtOpen()),
              MoneyValues.usableDate(r.dtClose()),
              handle(r.htrnOpen()),
              handle(r.htrnClose()),
              handle(r.hlotOpen()),
              r.lott()));
    }
    lots.sort(Comparator.comparingLong(Lot::id));

    Map<Long, Long> secTypes = new TreeMap<>();
    securities.forEach(x -> secTypes.put(x.id(), x.srcType() == null ? -1L : x.srcType()));
    return new Result(
        securities,
        prices,
        details,
        lots,
        holdings,
        negative,
        quantities,
        quantityCounts,
        secTypes,
        txnPriceDates,
        txnPrices,
        priceRows.size(),
        detailRows.size(),
        details.size(),
        lotRows.size(),
        lotsSkipped,
        tally,
        types);
  }

  /** Signed quantity per account and security under the given activity-code signs. */
  public static Map<Long, Map<Long, Long>> holdings(
      Map<QtyKey, Long> quantities, Map<Long, Integer> signs) {
    Map<Long, Map<Long, Long>> out = new TreeMap<>();
    quantities.forEach(
        (k, q) -> {
          int sign = signs.getOrDefault(k.act(), 0);
          if (sign != 0) {
            out.computeIfAbsent(k.accountId(), x -> new TreeMap<>())
                .merge(k.securityId(), sign * q, Long::sum);
          }
        });
    return out;
  }

  /**
   * A double from Money as an x1e6 integer, rounded half-even (Money stores quantities and prices
   * as doubles).
   */
  static long micros(double d) {
    return BigDecimal.valueOf(d)
        .movePointRight(6)
        .setScale(0, RoundingMode.HALF_EVEN)
        .longValueExact();
  }

  private static Long cents(String decimal, long htrn) {
    if (decimal == null) {
      return null;
    }
    try {
      return MoneyValues.cents(decimal);
    } catch (ArithmeticException | NumberFormatException e) {
      throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(htrn);
    }
  }

  private static Long handle(Long h) {
    return h == null || h == -1 ? null : h;
  }
}
