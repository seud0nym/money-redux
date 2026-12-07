package io.github.seud0nym.moneyredux.server;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The arithmetic of holdings: quantity, cost basis, realised gain and market value of one security
 * in one account. Everything is exact (BigInteger) until the single half-up rounding of each
 * figure; nothing here multiplies scaled values in SQL (docs/schema-design.md, section 1,
 * Arithmetic).
 */
final class Holdings {

  /** Activities that raise the net quantity (adds, and the closing side of a short). */
  static final Set<String> ADDS =
      Set.of(
          "buy",
          "reinvest_dividend",
          "reinvest_interest",
          "add_shares",
          "reinvest_cap_gain_untaxed",
          "reinvest_cap_gain_tapered",
          "reinvest_cap_gain_taxed",
          "transfer_in",
          "cover_short",
          "transfer_out_short");

  /** Activities that lower the net quantity (removes, and the opening side of a short). */
  static final Set<String> REMOVES =
      Set.of("sell", "remove_shares", "transfer_out", "short_sell", "transfer_in_short");

  /** Quantities are units x 10^8 and prices x 10^10: their product is major units x 10^18. */
  private static final int QUANTITY_PRICE_SCALE = 18;

  private Holdings() {}

  /** A stock split: from {@code effectiveOn}, {@code oldUnits} became {@code newUnits}. */
  record Split(String effectiveOn, long newUnits, long oldUnits) {}

  /** One investment activity on the holding: its date, activity and unsigned quantity. */
  record Activity(String postedOn, String activity, Long quantityE8) {}

  /**
   * A lot's disposal. The close fields describe the closing activity, or are null when there is
   * none; a disposal counts towards realised gain only when it closed by a non-void sale.
   */
  record Disposal(
      String closedOn,
      long quantityE8,
      String closeActivity,
      boolean closeVoid,
      Long closeQuantityE8,
      Long closeTotalCents) {

    boolean isSale() {
      return "sell".equals(closeActivity)
          && !closeVoid
          && closeQuantityE8 != null
          && closeQuantityE8 > 0
          && closeTotalCents != null;
    }
  }

  /** A tax lot; {@code costCents} is null when neither the lot nor its opening activity has one. */
  record Lot(String openedOn, long quantityE8, Long costCents, List<Disposal> disposals) {}

  /** The figures of a holding; null fields are unknown, as the API describes. */
  record Figures(
      long quantityE8, Long marketValueCents, Long costBasisCents, Long realisedGainCents) {}

  /**
   * Puts a quantity recorded on some date into today's units. A split applies to quantities dated
   * before its effective date. To stay exact, results are today's units times {@link
   * #denominator()}, the product of every split's old units.
   */
  static final class Units {

    private final List<Split> splits;
    private final BigInteger denominator;

    Units(List<Split> splits) {
      this.splits = List.copyOf(splits);
      BigInteger d = BigInteger.ONE;
      for (Split s : splits) {
        d = d.multiply(BigInteger.valueOf(s.oldUnits()));
      }
      this.denominator = d;
    }

    BigInteger denominator() {
      return denominator;
    }

    /**
     * {@code quantity} in today's units, times {@link #denominator()}: each split after {@code
     * date} contributes its new units, each other split its old units.
     */
    BigInteger scaled(long quantity, String date) {
      BigInteger q = BigInteger.valueOf(quantity);
      for (Split s : splits) {
        q =
            q.multiply(
                BigInteger.valueOf(
                    date.compareTo(s.effectiveOn()) < 0 ? s.newUnits() : s.oldUnits()));
      }
      return q;
    }
  }

  /** {@code numerator / denominator} rounded half away from zero; fails if it overflows a long. */
  static long divide(BigInteger numerator, BigInteger denominator) {
    return new BigDecimal(numerator)
        .divide(new BigDecimal(denominator), 0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  /**
   * The market value of a quantity at a price, in minor units of a currency with {@code minorUnits}
   * decimal places, rounded once.
   */
  static long marketValue(long quantityE8, long priceE10, int minorUnits) {
    BigInteger product =
        BigInteger.valueOf(quantityE8)
            .multiply(BigInteger.valueOf(priceE10))
            .multiply(BigInteger.TEN.pow(minorUnits));
    return divide(product, BigInteger.TEN.pow(QUANTITY_PRICE_SCALE));
  }

  /**
   * The figures of one holding.
   *
   * @param priceE10 the latest price, or null when the security has none
   * @param minorUnits decimal places of the security's currency
   */
  static Figures figures(
      List<Activity> activities,
      List<Lot> lots,
      List<Split> splits,
      Long priceE10,
      int minorUnits) {
    Units units = new Units(splits);
    BigInteger d = units.denominator();

    BigInteger net = BigInteger.ZERO;
    for (Activity a : activities) {
      if (a.quantityE8() == null) {
        continue;
      }
      if (ADDS.contains(a.activity())) {
        net = net.add(units.scaled(a.quantityE8(), a.postedOn()));
      } else if (REMOVES.contains(a.activity())) {
        net = net.subtract(units.scaled(a.quantityE8(), a.postedOn()));
      }
    }
    long quantity = divide(net, d);

    BigInteger remainingTotal = BigInteger.ZERO;
    long cost = 0;
    boolean costUnknown = false;
    long realised = 0;
    boolean realisedUnknown = false;
    for (Lot lot : lots) {
      BigInteger lotScaled = units.scaled(lot.quantityE8(), lot.openedOn());
      BigInteger remaining = lotScaled;
      for (Disposal disposal : lot.disposals()) {
        BigInteger disposed = units.scaled(disposal.quantityE8(), disposal.closedOn());
        remaining = remaining.subtract(disposed);
        if (disposal.isSale()) {
          if (lot.costCents() == null) {
            realisedUnknown = true;
            continue;
          }
          // Proceeds share by the sale's own quantities: both are recorded on the sale, in the
          // same units.
          long proceeds =
              divide(
                  BigInteger.valueOf(disposal.closeTotalCents())
                      .multiply(BigInteger.valueOf(disposal.quantityE8())),
                  BigInteger.valueOf(disposal.closeQuantityE8()));
          long costShare =
              divide(BigInteger.valueOf(lot.costCents()).multiply(disposed), lotScaled);
          realised = Math.subtractExact(Math.addExact(realised, proceeds), costShare);
        }
      }
      if (remaining.signum() > 0) {
        remainingTotal = remainingTotal.add(remaining);
        if (lot.costCents() == null) {
          costUnknown = true;
        } else {
          cost =
              Math.addExact(
                  cost, divide(BigInteger.valueOf(lot.costCents()).multiply(remaining), lotScaled));
        }
      }
    }

    Long costBasis;
    if (quantity == 0) {
      costBasis = 0L;
    } else if (quantity < 0 || costUnknown || divide(remainingTotal, d) != quantity) {
      costBasis = null;
    } else {
      costBasis = cost;
    }
    Long marketValue = priceE10 == null ? null : marketValue(quantity, priceE10, minorUnits);
    return new Figures(quantity, marketValue, costBasis, realisedUnknown ? null : realised);
  }

  /** Sums values, or null if any is null. */
  static Long sum(List<Long> values) {
    long total = 0;
    for (Long v : values) {
      if (v == null) {
        return null;
      }
      total = Math.addExact(total, v);
    }
    return total;
  }

  /** {@code a - b}, or null if either is null. */
  static Long difference(Long a, Long b) {
    return a == null || b == null ? null : Math.subtractExact(a, b);
  }

  /** Groups items by key, keeping their order. */
  static <K, V> void add(Map<K, List<V>> map, K key, V value) {
    map.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
  }
}
