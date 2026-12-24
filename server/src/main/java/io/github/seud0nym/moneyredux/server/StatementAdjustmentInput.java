package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code POST /api/statements/{uid}/adjustment}. The amount is the whole difference and
 * the date the statement's, so neither is sent.
 *
 * @param categoryUid the category of the adjustment
 */
public record StatementAdjustmentInput(@OpenApiRequired String categoryUid) {}
