package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * A transaction the statement entered itself: its fees, its interest or its adjustment. Discarding
 * or undoing the statement deletes it.
 *
 * @param categoryUid its category; null for none, and when it has been split
 * @param ticked whether it is ticked for the statement; one that is not is still the statement's
 */
public record StatementEntry(
    String transactionUid,
    long amountCents,
    String postedOn,
    @OpenApiNullable String categoryUid,
    boolean ticked) {}
