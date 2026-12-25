package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * The body of {@code POST /api/bills/{uid}/enter}.
 *
 * @param occurrenceOn the {@link Bill#occurrenceOn()} being entered: it must be the schedule's next
 *     occurrence, so a repeated request cannot enter it twice
 * @param version the {@link Bill#version()} the user reviewed: a bill that has changed since is
 *     refused
 * @param postedOn the transaction's date, {@code YYYY-MM-DD}; null for the date it is due
 */
public record EnterBillRequest(
    String occurrenceOn, long version, @OpenApiNullable String postedOn) {}
