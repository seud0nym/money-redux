package io.github.seud0nym.moneyredux.server;

import java.math.BigInteger;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The cost and realised gain of one security's holdings by average cost, for those whose tax lots
 * are missing or do not match (docs/schema-design.md, D23). Each account has a pool of units and
 * their cost; the accounts are worked out together, because a transfer carries its cost from one to
 * the other.
 *
 * <p>Everything is exact until the one rounding of each {@link Result} figure. Costs and gains are
 * kept as whole numbers over one denominator that all the pools share, so that adding, moving and
 * subtracting them never needs a common one to be found; only taking a part of a pool raises it.
 */
final class AverageCost {

  /** The order of a day's steps: Money records no time of day. */
  private static final int ADD = 0;

  private static final int RETURN_OF_CAPITAL = 1;
  private static final int LINKED_TRANSFER = 2;
  private static final int REMOVE = 3;

  /**
   * One activity on the security, not void.
   *
   * @param currency the account's currency, which {@code totalCents} is in
   * @param quantityE8 unsigned; may be null
   * @param transferTxnId the other side of a transfer between accounts, or null
   */
  record Dated(
      long txnId,
      long accountId,
      String currency,
      String postedOn,
      String activity,
      Long quantityE8,
      long totalCents,
      Long transferTxnId) {

    private int step() {
      if (activity.equals("return_of_capital")) {
        return RETURN_OF_CAPITAL;
      }
      if (transferTxnId != null) {
        return LINKED_TRANSFER;
      }
      return Holdings.LONG_REMOVES.contains(activity) ? REMOVE : ADD;
    }
  }

  /**
   * One account's figures.
   *
   * @param units the units in the pool, as {@link Holdings.Units#scaled} gives them
   * @param costCents what they cost; null if unknown
   * @param realisedGainCents null if unknown
   */
  record Result(BigInteger units, Long costCents, Long realisedGainCents) {

    /** The figures of an account with no activity. */
    static final Result NONE = new Result(BigInteger.ZERO, 0L, 0L);
  }

  /** One account's units and, over {@link #denominator}, cost and gain; null where unknown. */
  private static final class Pool {
    private BigInteger units = BigInteger.ZERO;
    private BigInteger cost = BigInteger.ZERO;
    private BigInteger gain = BigInteger.ZERO;
  }

  /** The cost that a transfer took out of a pool, over {@link #denominator}; null if unknown. */
  private record Moved(BigInteger cost, String currency) {}

  private static final Comparator<Dated> ORDER =
      Comparator.comparing(Dated::postedOn)
          .thenComparingInt(Dated::step)
          .thenComparingLong(Dated::txnId);

  private final Holdings.Units inTodaysUnits;
  private final Map<Long, Pool> pools = new HashMap<>();
  private final Map<Long, Moved> moved = new HashMap<>();
  private BigInteger denominator = BigInteger.ONE;

  private AverageCost(List<Holdings.Split> splits) {
    this.inTodaysUnits = new Holdings.Units(splits);
  }

  /**
   * The figures of each account that has one of the activities, by account id.
   *
   * @param activities all of the security's, in every account and any order
   * @param splits the security's splits in effect today
   */
  static Map<Long, Result> of(List<Dated> activities, List<Holdings.Split> splits) {
    AverageCost work = new AverageCost(splits);
    List<Dated> ordered = activities.stream().sorted(ORDER).toList();
    int next = 0;
    while (next < ordered.size()) {
      Dated a = ordered.get(next);
      int from = next++;
      if (a.step() != LINKED_TRANSFER) {
        work.apply(a);
        continue;
      }
      while (next < ordered.size()
          && ordered.get(next).step() == LINKED_TRANSFER
          && ordered.get(next).postedOn().equals(a.postedOn())) {
        next++;
      }
      work.applyTransfers(ordered.subList(from, next));
    }
    Map<Long, Result> out = new HashMap<>();
    work.pools.forEach(
        (account, p) ->
            out.put(account, new Result(p.units, work.rounded(p.cost), work.rounded(p.gain))));
    return out;
  }

  private Long rounded(BigInteger numerator) {
    return numerator == null ? null : Holdings.divideOrNull(numerator, denominator);
  }

  private void apply(Dated a) {
    Pool pool = pools.computeIfAbsent(a.accountId(), id -> new Pool());
    if (a.activity().equals("return_of_capital")) {
      returnCapital(pool, cents(a.totalCents()));
    } else if (Holdings.LONG_REMOVES.contains(a.activity())) {
      BigInteger cost = remove(pool, a);
      if (a.activity().equals("sell")) {
        pool.gain =
            pool.gain == null || cost == null
                ? null
                : pool.gain.add(cents(a.totalCents())).subtract(cost);
      } else if (a.transferTxnId() != null) {
        moved.put(a.txnId(), new Moved(cost, a.currency()));
      }
    } else if (a.activity().equals("transfer_in")) {
      add(pool, a, transferredCost(a));
    } else if (Holdings.LONG_ADDS.contains(a.activity())) {
      add(pool, a, cents(a.totalCents()));
    }
    // Anything else is income, an expense or a short sale: it does not change what was paid.
  }

  /**
   * One day's linked transfers, each out followed by its in. Units can move on from an account the
   * day they reach it, whichever was entered first, so an out waits while its account holds too few
   * and another can go before it. When none can, the first entered goes.
   */
  private void applyTransfers(List<Dated> day) {
    Map<Long, Dated> outs = new LinkedHashMap<>();
    Map<Long, Dated> insByOut = new HashMap<>();
    for (Dated a : day) {
      if (a.activity().equals("transfer_out")) {
        outs.put(a.txnId(), a);
      }
    }
    for (Dated a : day) {
      if (a.activity().equals("transfer_in")) {
        if (outs.containsKey(a.transferTxnId())) {
          insByOut.put(a.transferTxnId(), a);
        } else {
          // Its other side is on an earlier day, or not in the book.
          apply(a);
        }
      }
    }
    while (!outs.isEmpty()) {
      Dated out =
          outs.values().stream()
              .filter(this::holdsEnough)
              .findFirst()
              .orElseGet(() -> outs.values().iterator().next());
      outs.remove(out.txnId());
      apply(out);
      Dated in = insByOut.get(out.txnId());
      if (in != null) {
        apply(in);
      }
    }
  }

  private boolean holdsEnough(Dated out) {
    Pool pool = pools.get(out.accountId());
    BigInteger held = pool == null ? BigInteger.ZERO : pool.units;
    return out.quantityE8() == null
        || inTodaysUnits.scaled(out.quantityE8(), out.postedOn()).compareTo(held) <= 0;
  }

  private BigInteger cents(long cents) {
    return BigInteger.valueOf(cents).multiply(denominator);
  }

  /**
   * What the units of a {@code transfer_in} cost: the cost its other side took out. Money records
   * no total on a transfer, so without the other side a total of 0 means that the cost is unknown.
   */
  private BigInteger transferredCost(Dated a) {
    Moved from = a.transferTxnId() == null ? null : moved.remove(a.transferTxnId());
    if (from != null) {
      return from.currency().equals(a.currency()) ? from.cost() : null;
    }
    return a.totalCents() == 0 ? null : cents(a.totalCents());
  }

  /** Adds an activity's units, at this cost; null if it is unknown. */
  private void add(Pool pool, Dated a, BigInteger cost) {
    if (a.quantityE8() == null) {
      pool.cost = null;
      return;
    }
    pool.cost = pool.cost == null || cost == null ? null : pool.cost.add(cost);
    changeUnits(pool, inTodaysUnits.scaled(a.quantityE8(), a.postedOn()));
  }

  /** Changes the units held. When that leaves none, what they cost is known again: nothing. */
  private static void changeUnits(Pool pool, BigInteger change) {
    pool.units = pool.units.add(change);
    if (pool.cost == null && change.signum() != 0 && pool.units.signum() == 0) {
      pool.cost = BigInteger.ZERO;
    }
  }

  /** Takes an activity's units out, and returns their share of the cost; null if it is unknown. */
  private BigInteger remove(Pool pool, Dated a) {
    if (a.quantityE8() == null) {
      pool.cost = null;
      return null;
    }
    BigInteger quantity = inTodaysUnits.scaled(a.quantityE8(), a.postedOn());
    if (quantity.compareTo(pool.units) > 0) {
      pool.cost = null;
    }
    BigInteger share;
    if (pool.cost == null) {
      share = null;
    } else if (quantity.signum() == 0) {
      share = BigInteger.ZERO;
    } else if (quantity.equals(pool.units)) {
      share = pool.cost;
      pool.cost = BigInteger.ZERO;
    } else {
      // cost x quantity / units, in lowest terms to keep the denominator short.
      BigInteger common = quantity.gcd(pool.units);
      share = pool.cost.multiply(quantity.divide(common));
      multiplyDenominator(pool.units.divide(common));
      pool.cost = pool.cost.subtract(share);
    }
    changeUnits(pool, quantity.negate());
    return share;
  }

  /** Lowers the cost, to 0 at most: capital returned beyond what the units cost is a gain. */
  private static void returnCapital(Pool pool, BigInteger returned) {
    if (pool.cost == null) {
      // How much of it is beyond the cost is unknown.
      pool.gain = null;
      return;
    }
    BigInteger fromCost = returned.min(pool.cost);
    pool.cost = pool.cost.subtract(fromCost);
    if (pool.gain != null) {
      pool.gain = pool.gain.add(returned.subtract(fromCost));
    }
  }

  /** Raises the shared denominator, and with it everything that is kept over it. */
  private void multiplyDenominator(BigInteger factor) {
    denominator = denominator.multiply(factor);
    for (Pool p : pools.values()) {
      p.cost = p.cost == null ? null : p.cost.multiply(factor);
      p.gain = p.gain == null ? null : p.gain.multiply(factor);
    }
    moved.replaceAll(
        (id, m) -> m.cost() == null ? m : new Moved(m.cost().multiply(factor), m.currency()));
  }
}
