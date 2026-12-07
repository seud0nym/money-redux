package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * One change to a {@link ForecastDay}'s balance.
 *
 * @param kind {@code transaction}: a transaction dated after today; {@code schedule}: a schedule
 *     occurrence, the account's own or a transfer into it from another account's schedule
 * @param scheduleUid the schedule, for {@code schedule}; else null
 * @param txnUid the transaction, for {@code transaction}; else null
 * @param occurrenceOn the date the schedule's rule gives, for {@code schedule}; else null
 * @param dueOn the date it is due or dated; an overdue occurrence is counted today but keeps its
 *     date here
 */
public record ForecastItem(
    String kind,
    @OpenApiNullable String scheduleUid,
    @OpenApiNullable String txnUid,
    @OpenApiNullable String occurrenceOn,
    String dueOn,
    @OpenApiNullable String payeeName,
    long amountCents) {}
