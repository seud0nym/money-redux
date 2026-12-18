package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * One changed occurrence of a {@link ScheduleDetail}.
 *
 * @param occurrenceOn the date the rule gives
 * @param action {@code skip} or {@code change}
 * @param movedToOn the date it is due instead, or null
 * @param amountCents the amount instead, or null
 */
public record ScheduleExceptionDetail(
    String occurrenceOn,
    String action,
    @OpenApiNullable String movedToOn,
    @OpenApiNullable Long amountCents) {}
