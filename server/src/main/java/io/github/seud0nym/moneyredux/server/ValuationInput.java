package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * Body of {@code POST /api/accounts/{uid}/valuations}.
 *
 * @param uid the new valuation transaction's uid, made by the client (a lowercase UUIDv7), so that
 *     a retry is safe: a repeat of the same request returns the valuation already made, writing
 *     nothing; any other request with a uid already used, or used by a transaction since deleted,
 *     is refused ({@code UID_IN_USE}). The server makes one when none is given.
 * @param postedOn {@code YYYY-MM-DD}
 * @param valueCents the account's value at the end of that day, in minor units of its currency
 */
public record ValuationInput(
    @OpenApiNullable String uid,
    @OpenApiRequired String postedOn,
    @OpenApiRequired long valueCents,
    @OpenApiNullable String memo) {}
