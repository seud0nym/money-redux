package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiPropertyType;
import io.javalin.openapi.OpenApiRequired;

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
 * @param gainE6 the unrealised gain as a share of the cost basis, x 10^6; null unless the gain is
 *     known and the cost basis is positive
 * @param incomeCents what the holding has paid since it was first bought, in the account's
 *     currency, reinvested or not: dividends, interest, other income and capital gains
 *     distributions, less other expense. It is in neither gain. Null only if it does not fit in 64
 *     bits
 * @param realisedGainCents gains on sales, in the account's currency; null if what was sold has an
 *     unknown cost. By average cost, also capital returned beyond the cost
 * @param lastTransactionOn the date of its latest activity up to today, of any kind (a dividend
 *     counts), void ones left out; null if it has none
 * @param shareE6 market value as a share of the whole portfolio's total, x 10^6, cash counted: the
 *     {@code totalCents} of {@link Portfolio}. Null if the holding is not in that total (it is sold
 *     out, its account is closed or value-only, or its security is left out), or the total is zero
 *     or unknown
 */
public record HoldingItem(
    String securityUid,
    String securityName,
    @OpenApiNullable String symbol,
    String currency,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiRequired
        long quantityE8,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long priceE10,
    @OpenApiNullable String priceOn,
    @OpenApiNullable Long marketValueCents,
    @OpenApiNullable Long costBasisCents,
    CostMethod costMethod,
    @OpenApiNullable Long unrealisedGainCents,
    @OpenApiNullable Long gainE6,
    @OpenApiNullable Long incomeCents,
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
        gainE6,
        incomeCents,
        realisedGainCents,
        lastTransactionOn,
        share);
  }
}
