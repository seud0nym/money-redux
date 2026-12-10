package io.github.seud0nym.moneyredux.server;

/**
 * The current user's settings: the body of {@code GET} and {@code PUT /api/settings}.
 *
 * @param locale a BCP 47 language tag such as {@code en-AU}
 * @param fyStartMonth financial-year start month, 1 to 12
 * @param fyStartDay financial-year start day, a real day of that month in a non-leap year
 * @param firstDayOfWeek 1 = Monday to 7 = Sunday (ISO)
 */
public record UserSettings(String locale, int fyStartMonth, int fyStartDay, int firstDayOfWeek) {}
