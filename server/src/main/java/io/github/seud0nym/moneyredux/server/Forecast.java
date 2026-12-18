package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * {@code GET /api/forecast}: the projected daily balance of a set of accounts, each on its own
 * line, and their total, for each day from today to {@code untilOn}.
 *
 * <p>The total is in the book's base currency and adds up only the accounts in that currency: an
 * account in another currency keeps its own line, in its own currency, but is left out of the total
 * ({@link ForecastAccount#inTotal()} false) and counted in {@code omittedAccounts}, because the
 * book holds no exchange rates yet. Balances are signed, so a credit card's debt lowers the total.
 *
 * @param currency the book's base currency, the total's currency
 * @param fromOn today, the first day
 * @param startBalanceCents the total at the end of today from transactions alone
 * @param endBalanceCents the total at the end of {@code untilOn}
 * @param omittedTransfers the sum of the {@code omittedTransfers} of the accounts in the total
 * @param omittedAccounts the number of accounts left out of the total for their currency
 * @param days the total for every day from {@code fromOn} to {@code untilOn}, in order
 * @param lowPoints the days the total bottoms out on (see {@link ForecastAccount#lowPoints()})
 * @param accounts each account of the set, in the order asked for, or else in display order
 */
public record Forecast(
    String currency,
    String fromOn,
    String untilOn,
    long startBalanceCents,
    long endBalanceCents,
    long omittedTransfers,
    long omittedAccounts,
    List<ForecastBalance> days,
    List<ForecastBalance> lowPoints,
    List<ForecastAccount> accounts) {}
