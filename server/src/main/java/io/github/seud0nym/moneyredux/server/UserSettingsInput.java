package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * The body of {@code PUT /api/settings}. It has three parts, and a part left out keeps its value,
 * so that one screen never writes back an older value of another's: the first four fields and
 * {@code version}, sent together; {@code forecastAccountUids}; and {@code homePanels}. At least one
 * part is sent. Fields as in {@link UserSettings}.
 *
 * @param forecastAccountUids the accounts picked for the forecast, replacing the last choice; empty
 *     for the default set. One that names no account is dropped
 * @param homePanels the Home page's panels in order, replacing the last arrangement; empty for the
 *     default. An id is given once, and at most 50 are
 * @param version the {@link UserSettings#version()} read; a stale one is refused with {@code STALE}
 */
public record UserSettingsInput(
    @OpenApiNullable String locale,
    @OpenApiNullable Integer fyStartMonth,
    @OpenApiNullable Integer fyStartDay,
    @OpenApiNullable Integer firstDayOfWeek,
    @OpenApiNullable List<String> forecastAccountUids,
    @OpenApiNullable List<HomePanel> homePanels,
    @OpenApiNullable Long version) {}
