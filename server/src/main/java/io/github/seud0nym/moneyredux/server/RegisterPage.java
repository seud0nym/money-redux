package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * A page of {@code GET /api/accounts/{uid}/register}.
 *
 * @param startBalanceCents the balance before the page's first row: the sum of every non-void
 *     transaction ordered before it, the opening balance included
 * @param nextCursor pass as {@code cursor} for the next page; null when there are no more rows in
 *     the date range
 */
public record RegisterPage(
    String accountUid,
    String currency,
    long startBalanceCents,
    List<RegisterRow> rows,
    @OpenApiNullable String nextCursor) {}
