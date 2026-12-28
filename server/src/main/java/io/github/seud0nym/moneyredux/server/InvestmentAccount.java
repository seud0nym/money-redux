package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One investment account in {@code GET /api/investments}. Cents fields are minor units of {@code
 * currency}, except where a holding's security is priced in another currency (see {@link
 * HoldingItem}). A null total is unknown: a part of it is unknown or in another currency.
 *
 * @param valueOnly the account is kept by valuation adjustments (decision D5)
 * @param cashCents the account's own balance, void transactions excluded
 * @param valuedOn value-only accounts: the date of the latest valuation adjustment; else null
 * @param linkedCash the linked cash accounts, in account order: every non-investment account linked
 *     to this one, whichever of the two names the other
 * @param marketValueCents sum of the holdings' market values; null if one is unknown or priced in
 *     another currency
 * @param costBasisCents sum of the holdings' cost bases; null if one is unknown
 * @param unrealisedGainCents market value minus cost basis; null if either is null
 * @param realisedGainCents gains on sales, sold-out holdings included; null if one is unknown
 * @param heldTotal the cost, gain and income of what is held now, holdings with an unknown gain
 *     left out of the first two
 * @param valueCents value-only accounts: {@code cashCents}; else market value plus cash plus the
 *     linked cash balances, null if the market value is null or a linked account's currency differs
 */
public record InvestmentAccount(
    String uid,
    String name,
    String currency,
    boolean closed,
    boolean valueOnly,
    long cashCents,
    @OpenApiNullable String valuedOn,
    List<LinkedCash> linkedCash,
    List<HoldingItem> holdings,
    @OpenApiNullable Long marketValueCents,
    @OpenApiNullable Long costBasisCents,
    @OpenApiNullable Long unrealisedGainCents,
    @OpenApiNullable Long realisedGainCents,
    HeldTotal heldTotal,
    @OpenApiNullable Long valueCents) {

  InvestmentAccount withHoldings(List<HoldingItem> replaced) {
    return new InvestmentAccount(
        uid,
        name,
        currency,
        closed,
        valueOnly,
        cashCents,
        valuedOn,
        linkedCash,
        replaced,
        marketValueCents,
        costBasisCents,
        unrealisedGainCents,
        realisedGainCents,
        heldTotal,
        valueCents);
  }
}
