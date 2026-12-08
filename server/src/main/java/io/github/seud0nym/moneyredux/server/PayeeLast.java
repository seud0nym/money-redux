package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * Body of {@code GET /api/payees/{uid}/last}: the payee's latest transaction in the account, for
 * entry to copy its category and amount.
 *
 * @param transaction null when the payee has no such transaction in the account
 */
public record PayeeLast(@OpenApiNullable TxnDetail transaction) {}
