package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * A transaction the statement entered itself: its fees, its interest or its adjustment. Discarding
 * or undoing the statement deletes it.
 *
 * @param categoryUid its category; null for none, and when it has been split
 * @param categoryPath that category's names from the top level down; null when {@code categoryUid}
 *     is. A void one is not among the statement's transactions, so it is named here
 * @param ticked whether it is ticked for the statement; one that is not is still the statement's
 */
public record StatementEntry(
    String transactionUid,
    long amountCents,
    String postedOn,
    @OpenApiNullable String categoryUid,
    @OpenApiNullable List<String> categoryPath,
    boolean ticked) {}
