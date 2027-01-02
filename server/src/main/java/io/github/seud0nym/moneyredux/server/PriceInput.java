package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiPropertyType;
import io.javalin.openapi.OpenApiRequired;

/**
 * Body of {@code POST /api/securities/{uid}/prices}.
 *
 * @param asOf {@code YYYY-MM-DD}; a price already held for that day is replaced
 * @param priceE10 price x 10^10, at least 0
 * @param currencyCode the security's currency as the price was entered in it; refused with {@link
 *     ErrorCode#SECURITY_CURRENCY_CHANGED} when the security's currency is now another
 */
public record PriceInput(
    @OpenApiRequired String asOf,
    @OpenApiPropertyType(definedBy = String.class) @OpenApiRequired long priceE10,
    @OpenApiRequired String currencyCode) {}
