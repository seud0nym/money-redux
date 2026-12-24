package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * The current user's settings: the answer of {@code GET} and {@code PUT /api/settings}.
 *
 * @param locale a BCP 47 language tag such as {@code en-AU}
 * @param fyStartMonth financial-year start month, 1 to 12
 * @param fyStartDay financial-year start day, a real day of that month in a non-leap year
 * @param firstDayOfWeek 1 = Monday to 7 = Sunday (ISO)
 * @param forecastAccountUids the accounts picked for the forecast, in display order; empty for the
 *     default set, every open account included in forecasts. One that has closed since is still
 *     listed: leave it out of the forecast
 * @param version of the locale and dates, not of the forecast accounts; send it back to change them
 */
public record UserSettings(
    String locale,
    int fyStartMonth,
    int fyStartDay,
    int firstDayOfWeek,
    List<String> forecastAccountUids,
    long version) {}
