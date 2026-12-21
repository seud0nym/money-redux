package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * One account's line in a {@link Forecast}. Amounts are minor units of {@code currency}, signed
 * from the account's point of view.
 *
 * @param inTotal whether the account is in the forecast's currency and so added into its total
 * @param startBalanceCents the balance at the end of today from its transactions alone: every
 *     non-void transaction dated today or earlier
 * @param endBalanceCents the balance at the end of the forecast's last day
 * @param omittedTransfers transfers into this account from schedules in another currency, or with
 *     no account, that are left out: one for each occurrence
 * @param paymentMissing an open credit card set to be paid its statement balance that no active
 *     schedule pays, so its debt is not paid off here
 * @param days every day of the forecast, in order
 * @param lowPoints the days the balance bottoms out on: each day lower than the last different
 *     balance before it and the next different balance after it (a flat stretch counts once, on its
 *     first day), and the lowest day of all (the first, if several) when it is lower than the first
 *     day or there is another low point; in date order
 */
public record ForecastAccount(
    String accountUid,
    String currency,
    boolean inTotal,
    long startBalanceCents,
    long endBalanceCents,
    long omittedTransfers,
    boolean paymentMissing,
    List<ForecastDay> days,
    List<ForecastBalance> lowPoints) {}
