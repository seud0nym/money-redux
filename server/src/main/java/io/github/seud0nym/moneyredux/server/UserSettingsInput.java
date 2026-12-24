package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * The body of {@code PUT /api/settings}. It has two parts, and a part left out keeps its value, so
 * that one screen never writes back an older value of the other's: the first four fields and {@code
 * version}, sent together, and {@code forecastAccountUids}. At least one part is sent. Fields as in
 * {@link UserSettings}.
 *
 * @param forecastAccountUids the accounts picked for the forecast, replacing the last choice; empty
 *     for the default set. One that names no account is dropped
 * @param version the {@link UserSettings#version()} read; a stale one is refused with {@code STALE}
 */
public record UserSettingsInput(
    @OpenApiNullable String locale,
    @OpenApiNullable Integer fyStartMonth,
    @OpenApiNullable Integer fyStartDay,
    @OpenApiNullable Integer firstDayOfWeek,
    @OpenApiNullable List<String> forecastAccountUids,
    @OpenApiNullable Long version) {}
