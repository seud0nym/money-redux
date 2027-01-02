package io.github.seud0nym.moneyredux.server;

import com.fasterxml.jackson.annotation.JsonFormat;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiPropertyType;

/**
 * One security of the {@link Portfolio}, its holdings in all the accounts added up.
 *
 * @param currency the currency the security is priced in, the currency of every amount here
 * @param quantityE8 units x 10^8 in today's units, short positions netted in; null if it does not
 *     fit in 64 bits
 * @param marketValueCents the sum of the holdings' market values; null without a price
 * @param costBasisCents the sum of the holdings' cost bases; null (unknown) if one is unknown or is
 *     in an account of another currency
 * @param averageCostE10 cost basis per unit x 10^10, in major units; null unless the cost basis is
 *     known and positive
 * @param gainE6 the gain since purchase as a share of the cost basis, x 10^6: market value less
 *     cost basis, over cost basis. Not annualised, without dividends and realised gains. Null
 *     unless the market value is known and the cost basis is known and positive
 * @param shareE6 market value as a share of the portfolio's total, x 10^6; null if left out, or if
 *     the total is zero or unknown
 * @param leftOut why the security is not in the total; null if it is
 */
public record PortfolioSecurity(
    String securityUid,
    String securityName,
    @OpenApiNullable String symbol,
    String currency,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long quantityE8,
    @OpenApiNullable Long marketValueCents,
    @OpenApiNullable Long costBasisCents,
    @OpenApiPropertyType(definedBy = String.class)
        @JsonFormat(shape = JsonFormat.Shape.STRING)
        @OpenApiNullable
        Long averageCostE10,
    @OpenApiNullable Long gainE6,
    @OpenApiNullable Long shareE6,
    @OpenApiNullable LeftOut leftOut) {}
