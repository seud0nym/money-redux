package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * {@code GET /api/spending}: what was spent in each top-level category from {@code fromOn} to
 * {@code toOn}, both inclusive, in the book's base currency.
 *
 * @param currency the book's base currency, the currency of every amount
 * @param fromOn the first day
 * @param toOn the last day
 * @param categories each top-level category with a non-zero amount, largest first
 * @param omittedAccounts the number of accounts in another currency that had counted lines in the
 *     period and were left out
 */
public record Spending(
    String currency,
    String fromOn,
    String toOn,
    List<SpendingCategory> categories,
    long omittedAccounts) {}
