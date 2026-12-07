package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * Body of {@code POST /api/accounts/{uid}/valuations}.
 *
 * @param postedOn {@code YYYY-MM-DD}
 * @param valueCents the account's value at the end of that day, in minor units of its currency
 */
public record ValuationInput(
    @OpenApiRequired String postedOn,
    @OpenApiRequired long valueCents,
    @OpenApiNullable String memo) {}
