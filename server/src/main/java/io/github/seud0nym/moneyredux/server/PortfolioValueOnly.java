package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The open investment accounts kept by valuation adjustments (decision D5).
 *
 * @param accounts how many there are
 * @param valueCents their combined value in the base currency; null (unknown) if one of them is in
 *     another currency or the sum does not fit in 64 bits
 */
public record PortfolioValueOnly(int accounts, @OpenApiNullable Long valueCents) {}
