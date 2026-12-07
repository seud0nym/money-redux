package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The body of {@code POST /api/bills/{uid}/enter} and {@code .../skip}.
 *
 * @param occurrenceOn the {@link Bill#occurrenceOn()} being entered or skipped: it must be the
 *     schedule's next occurrence, so a repeated request cannot enter it twice
 * @param postedOn enter only: the transaction's date, {@code YYYY-MM-DD}; null for the date it is
 *     due
 */
public record BillRequest(String occurrenceOn, @OpenApiNullable String postedOn) {}
