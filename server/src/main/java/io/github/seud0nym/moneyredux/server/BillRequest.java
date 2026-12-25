package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The body of {@code POST /api/bills/{uid}/skip}.
 *
 * @param occurrenceOn the {@link Bill#occurrenceOn()} being skipped: it must be the schedule's next
 *     occurrence, so a repeated request cannot skip the one after it
 * @param postedOn not used by a skip; a {@code YYYY-MM-DD} date when given
 */
public record BillRequest(String occurrenceOn, @OpenApiNullable String postedOn) {}
