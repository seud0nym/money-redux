package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The {@link Portfolio}'s cash in one currency: the accounts' own balances and those of their
 * linked cash accounts, a cash account linked to several of them counted once.
 *
 * @param balanceCents in minor units of {@code currency}; null if it does not fit in 64 bits
 * @param shareE6 the balance as a share of the portfolio's total, x 10^6; null if left out, or if
 *     the total is zero or unknown
 * @param leftOut why the cash is not in the total; null if it is
 */
public record PortfolioCash(
    String currency,
    @OpenApiNullable Long balanceCents,
    @OpenApiNullable Long shareE6,
    @OpenApiNullable LeftOut leftOut) {}
