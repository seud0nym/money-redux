package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The result of entering or skipping a bill.
 *
 * @param txnUid the transaction entered in the schedule's account; null for a skip
 * @param nextDueOn the schedule's next occurrence, or null when it has ended
 * @param active false once the schedule has ended
 */
public record BillResult(
    String scheduleUid,
    @OpenApiNullable String txnUid,
    @OpenApiNullable String nextDueOn,
    boolean active) {}
