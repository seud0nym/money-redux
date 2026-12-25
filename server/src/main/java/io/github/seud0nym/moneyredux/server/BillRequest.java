package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The body of {@code POST /api/bills/{uid}/enter} and {@code /skip}.
 *
 * @param occurrenceOn the {@link Bill#occurrenceOn()} being entered or skipped: it must be the
 *     schedule's next occurrence, so a repeated request cannot enter it twice or skip the one after
 *     it
 * @param version the {@link Bill#version()} the user reviewed: a bill that has changed since is
 *     refused
 * @param postedOn the entered transaction's date, {@code YYYY-MM-DD}; null for the date it is due.
 *     Not used by a skip
 */
public record BillRequest(String occurrenceOn, long version, @OpenApiNullable String postedOn) {}
