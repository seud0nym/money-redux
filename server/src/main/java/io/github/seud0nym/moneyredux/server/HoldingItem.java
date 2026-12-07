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
 * @param costBasisCents cost of the units held, from the tax lots, in the account's currency; null
 *     when the lots do not account for the quantity, a lot's cost is unknown, or the holding is
 *     short
 * @param unrealisedGainCents market value minus cost basis; null if either is null or the
 *     currencies differ
 * @param realisedGainCents gains on sales from the tax lots, in the account's currency; null if a
 *     sold lot's cost is unknown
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
    @OpenApiNullable Long unrealisedGainCents,
    @OpenApiNullable Long realisedGainCents) {}
