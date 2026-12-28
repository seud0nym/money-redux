package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * One security held, or once held, in an investment account. Quantities are in today's units (stock
 * splits applied); short positions are netted in, so a quantity can be negative.
 *
 * @param currency the currency the security is priced in
 * @param quantityE8 units x 10^8
 * @param priceE10 the latest price up to today x 10^10, in today's units: a price dated before a
 *     stock split is divided by its new over old units. Null if the security has none
 * @param priceOn the date of that price, or null
 * @param marketValueCents quantity x price in minor units of {@code currency}, or null without a
 *     price
 * @param costBasisCents cost of the units held, in the account's currency; null when it is unknown
 *     or a short sale is open
 * @param costMethod whether the cost basis and the realised gain come from the tax lots or, when
 *     there are none or they do not account for the quantity, from the activities' average cost
 * @param unrealisedGainCents market value minus cost basis; null if either is null or the
 *     currencies differ
 * @param realisedGainCents gains on sales, in the account's currency; null if what was sold has an
 *     unknown cost. By average cost, also capital returned beyond the cost
 * @param lastTransactionOn the date of its latest activity up to today, of any kind (a dividend
 *     counts), void ones left out; null if it has none
 * @param shareE6 market value as a share of the account's value, x 10^6. That value counts the
 *     account's own cash and its linked cash, so the shares of the holdings alone do not add up to
 *     the whole; a short position's is negative. Null if either value is unknown, the account's is
 *     not more than zero or its currency is another, and for a value-only account
 */
public record HoldingItem(
    String securityUid,
    String securityName,
    @OpenApiNullable String symbol,
    String currency,
    long quantityE8,
    @OpenApiNullable Long priceE10,
    @OpenApiNullable String priceOn,
    @OpenApiNullable Long marketValueCents,
    @OpenApiNullable Long costBasisCents,
    CostMethod costMethod,
    @OpenApiNullable Long unrealisedGainCents,
    @OpenApiNullable Long realisedGainCents,
    @OpenApiNullable String lastTransactionOn,
    @OpenApiNullable Long shareE6) {

  HoldingItem withShare(Long share) {
    return new HoldingItem(
        securityUid,
        securityName,
        symbol,
        currency,
        quantityE8,
        priceE10,
        priceOn,
        marketValueCents,
        costBasisCents,
        costMethod,
        unrealisedGainCents,
        realisedGainCents,
        lastTransactionOn,
        share);
  }
}
