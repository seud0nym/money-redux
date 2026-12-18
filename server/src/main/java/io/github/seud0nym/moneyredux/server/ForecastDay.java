package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * One day of a {@link ForecastAccount}.
 *
 * @param on {@code YYYY-MM-DD}
 * @param balanceCents the projected balance at the end of the day
 * @param items what changes the balance that day; empty on most days
 */
public record ForecastDay(String on, long balanceCents, List<ForecastItem> items) {}
