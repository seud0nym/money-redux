package io.github.seud0nym.moneyredux.server;

/**
 * A balance at the end of a day: a day of a {@link Forecast}'s total, or a low point.
 *
 * @param on {@code YYYY-MM-DD}
 */
public record ForecastBalance(String on, long balanceCents) {}
