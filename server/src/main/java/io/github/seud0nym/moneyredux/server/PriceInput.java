package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiRequired;

/**
 * Body of {@code POST /api/securities/{uid}/prices}.
 *
 * @param asOf {@code YYYY-MM-DD}; a price already held for that day is replaced
 * @param priceE10 price x 10^10, at least 0
 */
public record PriceInput(@OpenApiRequired String asOf, @OpenApiRequired long priceE10) {}
