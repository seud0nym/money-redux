package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.math.BigInteger;
import java.util.List;

/**
 * The totals of an account's holdings, sold-out ones left out, in the account's currency. Unlike
 * the totals of {@link InvestmentAccount}, one holding whose gain is unknown does not make these
 * unknown: the cost, the gain and its share are of the holdings whose {@code unrealisedGainCents}
 * is known.
 *
 * @param costBasisCents the cost of the holdings whose gain is known; null if none of them is
 * @param unrealisedGainCents the gain of the same holdings; null if none of them is known
 * @param gainE6 that gain as a share of that cost, x 10^6; null unless the cost is positive
 * @param incomeCents the income of every holding, see {@link HoldingItem}; null if one is unknown
 */
public record HeldTotal(
    @OpenApiNullable Long costBasisCents,
    @OpenApiNullable Long unrealisedGainCents,
    @OpenApiNullable Long gainE6,
    @OpenApiNullable Long incomeCents) {

  static HeldTotal of(List<HoldingItem> holdings) {
    List<HoldingItem> held = holdings.stream().filter(h -> h.quantityE8() != 0).toList();
    List<HoldingItem> known = held.stream().filter(h -> h.unrealisedGainCents() != null).toList();
    boolean noneKnown = known.isEmpty() && !held.isEmpty();
    Long cost =
        noneKnown ? null : Holdings.sum(known.stream().map(HoldingItem::costBasisCents).toList());
    Long gain =
        noneKnown
            ? null
            : Holdings.sum(known.stream().map(HoldingItem::unrealisedGainCents).toList());
    return new HeldTotal(
        cost,
        gain,
        gainE6(gain, cost),
        Holdings.sum(held.stream().map(HoldingItem::incomeCents).toList()));
  }

  /** A gain as a share of its cost, x 10^6; null unless both are known and the cost is positive. */
  static Long gainE6(Long gainCents, Long costBasisCents) {
    return gainCents == null || costBasisCents == null || costBasisCents <= 0
        ? null
        : Holdings.ratioE6(BigInteger.valueOf(gainCents), BigInteger.valueOf(costBasisCents));
  }
}
