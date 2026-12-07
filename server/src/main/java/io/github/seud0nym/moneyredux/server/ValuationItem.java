package io.github.seud0nym.moneyredux.server;

/**
 * A recorded valuation adjustment.
 *
 * @param txnUid the adjustment's transaction
 * @param amountCents the change it makes: the value less the balance up to its date
 * @param valueCents the account's value after it
 */
public record ValuationItem(String txnUid, String postedOn, long amountCents, long valueCents) {}
