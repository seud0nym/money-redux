package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code PUT /api/schedules/{uid}/exceptions/{occurrenceOn}}: one occurrence skipped,
 * or changed without changing the series.
 *
 * @param action {@code skip} (nothing else given) or {@code change} (a new date, a new amount or
 *     both)
 * @param movedToOn the date it is due instead, {@code YYYY-MM-DD}
 * @param amountCents the amount instead; the schedule's lines must be able to take the difference
 *     (one line, or a loan payment's principal)
 */
public record ScheduleExceptionInput(
    @OpenApiRequired String action,
    @OpenApiNullable String movedToOn,
    @OpenApiNullable Long amountCents) {}
