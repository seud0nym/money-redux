package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * {@code GET /api/forecast}: one account's projected balance for each day from today to {@code
 * untilOn}. Amounts are minor units of {@code currency}, signed from the account's point of view.
 *
 * @param fromOn today, the first day
 * @param startBalanceCents the balance at the end of today from its transactions alone: every
 *     non-void transaction dated today or earlier
 * @param endBalanceCents the balance at the end of {@code untilOn}
 * @param omittedTransfers transfers into this account from schedules in another currency, or with
 *     no account, that are left out: one for each occurrence
 * @param days every day from {@code fromOn} to {@code untilOn}, in order
 */
public record Forecast(
    String accountUid,
    String currency,
    String fromOn,
    String untilOn,
    long startBalanceCents,
    long endBalanceCents,
    long omittedTransfers,
    List<ForecastDay> days) {}
