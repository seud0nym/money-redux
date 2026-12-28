package io.github.seud0nym.moneyredux.server;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The arithmetic of holdings: quantity, cost basis, realised gain and market value of one security
 * in one account. Everything is exact (BigInteger) until the single half-up rounding of each
 * figure; nothing here multiplies scaled values in SQL (docs/schema-design.md, section 1,
 * Arithmetic). A figure that does not fit in a long is null (unknown), so one extreme holding
 * cannot stop the others from being listed. The Money import's checks use the same activity sets
 * and market value.
 */
public final class Holdings {

  /** Activities that raise the net quantity (adds, and the closing side of a short). */
  public static final Set<String> ADDS =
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
  public static final Set<String> REMOVES =
      Set.of("sell", "remove_shares", "transfer_out", "short_sell", "transfer_in_short");

  /** The {@link #ADDS} that are of units held long: they add to what the holding cost. */
  static final Set<String> LONG_ADDS =
      Set.of(
          "buy",
          "reinvest_dividend",
          "reinvest_interest",
          "add_shares",
          "reinvest_cap_gain_untaxed",
          "reinvest_cap_gain_tapered",
          "reinvest_cap_gain_taxed",
          "transfer_in");

  /** The {@link #REMOVES} that are of units held long. */
  static final Set<String> LONG_REMOVES = Set.of("sell", "remove_shares", "transfer_out");

  /**
   * Activities that pay the holding's income, in cash or in units. {@code other_expense} lowers it.
   */
  static final Set<String> INCOME =
      Set.of(
          "dividend",
          "interest",
          "other_income",
          "cap_gain_untaxed",
          "cap_gain_tapered",
          "cap_gain_taxed",
          "reinvest_dividend",
          "reinvest_interest",
          "reinvest_cap_gain_untaxed",
          "reinvest_cap_gain_tapered",
          "reinvest_cap_gain_taxed");

  /** The kinds of linked cash account ({@link #linkedCash}) that start out of the forecast. */
  public static final Set<String> CASH_KINDS = Set.of("bank", "cash");

  /** Quantities are units x 10^8 and prices x 10^10: their product is major units x 10^18. */
  private static final int QUANTITY_PRICE_SCALE = 18;

  private Holdings() {}

  /**
   * The cash accounts of each investment account, as Money counts them: every non-investment
   * account linked to it, whichever of the two names the other. An investment account with none has
   * no entry. A link between two investment accounts is not cash.
   *
   * @param kinds each account's kind, by account id
   * @param related each account's {@code related_account_id}, by account id, where it has one
   * @return the linked cash account ids, by investment account id
   */
  public static Map<Long, Set<Long>> linkedCash(Map<Long, String> kinds, Map<Long, Long> related) {
    Map<Long, Set<Long>> out = new HashMap<>();
    related.forEach(
        (from, to) -> {
          boolean fromInvests = "investment".equals(kinds.get(from));
          if (fromInvests != "investment".equals(kinds.get(to))) {
            out.computeIfAbsent(fromInvests ? from : to, x -> new HashSet<>())
                .add(fromInvests ? to : from);
          }
        });
    return out;
  }

  /** A stock split: from {@code effectiveOn}, {@code oldUnits} became {@code newUnits}. */
  record Split(String effectiveOn, long newUnits, long oldUnits) {}

  /**
   * One investment activity on the holding, or several of a kind that no split comes between, added
   * together: its date, activity, unsigned quantity, which may be null, and unsigned total.
   */
  record Activity(String postedOn, String activity, BigInteger quantityE8, BigInteger totalCents) {}

  /**
   * A lot's disposal. The close fields describe the closing activity, or are null when there is
   * none. A disposal whose closing activity is void counts nowhere: it neither reduces its lot nor
   * realises a gain.
   */
  record Disposal(
      String closedOn,
      long quantityE8,
      String closeActivity,
      boolean closeVoid,
      Long closeQuantityE8,
      Long closeTotalCents) {}

  /** A tax lot; {@code costCents} is null when neither the lot nor its opening activity has one. */
  record Lot(String openedOn, long quantityE8, Long costCents, List<Disposal> disposals) {}

  /**
   * An exact quantity x 10^8, {@code numerator / denominator}. The denominator is positive, and the
   * same for every holding of one security (see {@link Units#denominator}).
   */
  record ExactQuantity(BigInteger numerator, BigInteger denominator) {

    /** The sum of two quantities of the same security. */
    ExactQuantity plus(ExactQuantity other) {
      if (!denominator.equals(other.denominator)) {
        throw new IllegalArgumentException("quantities of different securities");
      }
      return new ExactQuantity(numerator.add(other.numerator), denominator);
    }

    /** Rounded to 10^-8 units; null if it does not fit in a long. */
    Long rounded() {
      return divideOrNull(numerator, denominator);
    }
  }

  /**
   * The figures of a holding; null fields are unknown, as the API describes.
   *
   * @param exactQuantityE8 the quantity before its rounding
   * @param priceE10 the latest price in today's units (see {@link Units#price}), or null
   * @param costBasisCents the cost of the exact quantity, even if that rounds to 0
   * @param costMethod what the cost basis and the realised gain come from
   */
  record Figures(
      long quantityE8,
      ExactQuantity exactQuantityE8,
      Long priceE10,
      Long marketValueCents,
      Long costBasisCents,
      Long realisedGainCents,
      CostMethod costMethod) {}

  /**
   * Puts a quantity or a price recorded on some date into today's units. A split applies to what is
   * dated before its effective date. To stay exact, quantities are today's units times {@link
   * #denominator()}, the product of every split's old units.
   */
  static final class Units {

    private final List<Split> splits;
    private final BigInteger denominator;

    /**
     * @param splits the splits in effect today: none dated after today
     */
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
      return scaled(BigInteger.valueOf(quantity), date);
    }

    /** As {@link #scaled(long, String)}, for a sum of quantities. */
    BigInteger scaled(BigInteger quantity, String date) {
      BigInteger q = quantity;
      for (Split s : splits) {
        q =
            q.multiply(
                BigInteger.valueOf(
                    date.compareTo(s.effectiveOn()) < 0 ? s.newUnits() : s.oldUnits()));
      }
      return q;
    }

    /** Whether a split came after {@code date}: what is recorded on it is not in today's units. */
    boolean adjusts(String date) {
      return splits.stream().anyMatch(s -> date.compareTo(s.effectiveOn()) < 0);
    }

    /**
     * A price recorded on {@code date} in today's units, as the fraction {@code {numerator,
     * denominator}}: each split after {@code date} multiplies it by old over new units.
     */
    BigInteger[] price(long priceE10, String date) {
      BigInteger num = BigInteger.valueOf(priceE10);
      BigInteger den = BigInteger.ONE;
      for (Split s : splits) {
        if (date.compareTo(s.effectiveOn()) < 0) {
          num = num.multiply(BigInteger.valueOf(s.oldUnits()));
          den = den.multiply(BigInteger.valueOf(s.newUnits()));
        }
      }
      return new BigInteger[] {num, den};
    }
  }

  /** {@code numerator / denominator} rounded half away from zero; fails if it overflows a long. */
  static long divide(BigInteger numerator, BigInteger denominator) {
    return new BigDecimal(numerator)
        .divide(new BigDecimal(denominator), 0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  /** As {@link #divide}, but null when the result does not fit in a long. */
  static Long divideOrNull(BigInteger numerator, BigInteger denominator) {
    try {
      return divide(numerator, denominator);
    } catch (ArithmeticException e) {
      return null;
    }
  }

  /**
   * The market value of an exact quantity ({@code quantityNumerator / quantityDenominator}, units x
   * 10^8) at a price given as a fraction (see {@link Units#price}), in minor units of a currency
   * with {@code minorUnits} decimal places, rounded once; null if it does not fit in a long.
   */
  public static Long marketValue(
      BigInteger quantityNumerator,
      BigInteger quantityDenominator,
      BigInteger[] priceE10,
      int minorUnits) {
    BigInteger product =
        quantityNumerator.multiply(priceE10[0]).multiply(BigInteger.TEN.pow(minorUnits));
    return divideOrNull(
        product,
        BigInteger.TEN
            .pow(QUANTITY_PRICE_SCALE)
            .multiply(priceE10[1])
            .multiply(quantityDenominator));
  }

  /**
   * Whether a holding is still held. One whose quantity only rounds to 0 can still be worth
   * something, so it is.
   */
  static boolean isHeld(long quantityE8, Long marketValueCents) {
    return quantityE8 != 0 || (marketValueCents != null && marketValueCents != 0);
  }

  /**
   * The cost basis per unit in major units x 10^10, of a currency with {@code minorUnits} decimal
   * places, rounded once; null if it does not fit in a long.
   *
   * @param quantityE8 the quantity held, more than zero
   */
  static Long averageCostE10(long costBasisCents, ExactQuantity quantityE8, int minorUnits) {
    return divideOrNull(
        BigInteger.valueOf(costBasisCents)
            .multiply(BigInteger.TEN.pow(QUANTITY_PRICE_SCALE))
            .multiply(quantityE8.denominator()),
        quantityE8.numerator().multiply(BigInteger.TEN.pow(minorUnits)));
  }

  /**
   * {@code part / whole} x 10^6, rounded once; null if it does not fit in a long.
   *
   * @param whole more than zero
   */
  static Long ratioE6(BigInteger part, BigInteger whole) {
    return divideOrNull(part.multiply(BigInteger.valueOf(1_000_000)), whole);
  }

  /**
   * The income a holding has paid, less its other expenses; null if it does not fit in a long.
   * Money counts the same activities in the gain of its Portfolio Manager.
   */
  static Long income(List<Activity> activities) {
    BigInteger income = BigInteger.ZERO;
    for (Activity a : activities) {
      if (INCOME.contains(a.activity())) {
        income = income.add(a.totalCents());
      } else if ("other_expense".equals(a.activity())) {
        income = income.subtract(a.totalCents());
      }
    }
    return exactOrNull(income);
  }

  /**
   * Whether a holding's lots give its cost and gains: it has some, and what remains of them is
   * exactly the quantity held, or the units held long when it also has a short sale open. The
   * figures of any other come from its average cost.
   */
  static boolean lotsAccountFor(List<Activity> activities, List<Lot> lots, List<Split> splits) {
    if (lots.isEmpty()) {
      return false;
    }
    Units units = new Units(splits);
    BigInteger remaining = BigInteger.ZERO;
    for (Lot lot : lots) {
      BigInteger ofLot = remaining(lot, units);
      if (ofLot.signum() > 0) {
        remaining = remaining.add(ofLot);
      }
    }
    return remaining.equals(net(activities, units, ADDS, REMOVES))
        || remaining.equals(net(activities, units, LONG_ADDS, LONG_REMOVES));
  }

  /** What is left of a lot in today's units, see {@link Units#scaled}. */
  private static BigInteger remaining(Lot lot, Units units) {
    BigInteger remaining = units.scaled(lot.quantityE8(), lot.openedOn());
    for (Disposal disposal : lot.disposals()) {
      if (!disposal.closeVoid()) {
        remaining = remaining.subtract(units.scaled(disposal.quantityE8(), disposal.closedOn()));
      }
    }
    return remaining;
  }

  /** The adds less the removes in today's units, see {@link Units#scaled}. */
  private static BigInteger net(
      List<Activity> activities, Units units, Set<String> adds, Set<String> removes) {
    BigInteger net = BigInteger.ZERO;
    for (Activity a : activities) {
      if (a.quantityE8() == null) {
        continue;
      }
      if (adds.contains(a.activity())) {
        net = net.add(units.scaled(a.quantityE8(), a.postedOn()));
      } else if (removes.contains(a.activity())) {
        net = net.subtract(units.scaled(a.quantityE8(), a.postedOn()));
      }
    }
    return net;
  }

  /**
   * The figures of one holding.
   *
   * @param average its figures by average cost, when the lots do not account for it (see {@link
   *     #lotsAccountFor}); null to take the cost and gains from the lots
   * @param splits the security's splits in effect today
   * @param priceE10 the latest price, or null when the security has none
   * @param priceOn the date of that price, or null
   * @param minorUnits decimal places of the security's currency
   */
  static Figures figures(
      List<Activity> activities,
      List<Lot> lots,
      AverageCost.Result average,
      List<Split> splits,
      Long priceE10,
      String priceOn,
      int minorUnits) {
    Units units = new Units(splits);
    BigInteger d = units.denominator();

    BigInteger net = net(activities, units, ADDS, REMOVES);
    long quantity = divide(net, d);

    BigInteger remainingTotal = BigInteger.ZERO;
    BigInteger cost = BigInteger.ZERO;
    boolean costUnknown = false;
    BigInteger realised = BigInteger.ZERO;
    boolean realisedUnknown = false;
    for (Lot lot : lots) {
      BigInteger lotScaled = units.scaled(lot.quantityE8(), lot.openedOn());
      BigInteger remaining = lotScaled;
      for (Disposal disposal : lot.disposals()) {
        if (disposal.closeVoid()) {
          continue;
        }
        BigInteger disposed = units.scaled(disposal.quantityE8(), disposal.closedOn());
        remaining = remaining.subtract(disposed);
        if (!"sell".equals(disposal.closeActivity())) {
          continue;
        }
        Long closeQuantity = disposal.closeQuantityE8();
        if (lot.costCents() == null
            || closeQuantity == null
            || closeQuantity <= 0
            || disposal.closeTotalCents() == null) {
          realisedUnknown = true;
          continue;
        }
        // Proceeds share by the sale's own quantities: both are recorded on the sale, in the same
        // units. Each share is rounded on its own.
        Long proceeds =
            divideOrNull(
                BigInteger.valueOf(disposal.closeTotalCents())
                    .multiply(BigInteger.valueOf(disposal.quantityE8())),
                BigInteger.valueOf(closeQuantity));
        Long costShare =
            divideOrNull(BigInteger.valueOf(lot.costCents()).multiply(disposed), lotScaled);
        if (proceeds == null || costShare == null) {
          realisedUnknown = true;
          continue;
        }
        realised =
            realised.add(BigInteger.valueOf(proceeds)).subtract(BigInteger.valueOf(costShare));
      }
      if (remaining.signum() > 0) {
        remainingTotal = remainingTotal.add(remaining);
        Long share =
            lot.costCents() == null
                ? null
                : divideOrNull(BigInteger.valueOf(lot.costCents()).multiply(remaining), lotScaled);
        if (share == null) {
          costUnknown = true;
        } else {
          cost = cost.add(BigInteger.valueOf(share));
        }
      }
    }

    // The lots, or the average's pool, must account for the quantity exactly, before any rounding.
    Long costBasis;
    if (net.signum() == 0) {
      costBasis = 0L;
    } else if (average != null) {
      costBasis = net.signum() > 0 && average.units().equals(net) ? average.costCents() : null;
    } else if (net.signum() < 0 || costUnknown || remainingTotal.compareTo(net) != 0) {
      costBasis = null;
    } else {
      costBasis = exactOrNull(cost);
    }

    Long todayPrice = null;
    Long marketValue = null;
    if (priceE10 != null) {
      BigInteger[] price = units.price(priceE10, priceOn);
      todayPrice = divideOrNull(price[0], price[1]);
      // The exact quantity, not the rounded one: a consolidation can leave a fraction of 10^-8.
      marketValue = marketValue(net, d, price, minorUnits);
    }
    return new Figures(
        quantity,
        new ExactQuantity(net, d),
        todayPrice,
        marketValue,
        costBasis,
        average != null
            ? average.realisedGainCents()
            : realisedUnknown ? null : exactOrNull(realised),
        average != null ? CostMethod.AVERAGE : CostMethod.LOTS);
  }

  private static Long exactOrNull(BigInteger value) {
    return value.bitLength() < Long.SIZE ? value.longValue() : null;
  }

  /** Sums values, or null if any is null or the sum does not fit in a long. */
  static Long sum(List<Long> values) {
    BigInteger total = BigInteger.ZERO;
    for (Long v : values) {
      if (v == null) {
        return null;
      }
      total = total.add(BigInteger.valueOf(v));
    }
    return exactOrNull(total);
  }

  /** {@code a - b}, or null if either is null or the difference does not fit in a long. */
  static Long difference(Long a, Long b) {
    return a == null || b == null
        ? null
        : exactOrNull(BigInteger.valueOf(a).subtract(BigInteger.valueOf(b)));
  }

  /** Groups items by key, keeping their order. */
  static <K, V> void add(Map<K, List<V>> map, K key, V value) {
    map.computeIfAbsent(key, k -> new ArrayList<>()).add(value);
  }
}
