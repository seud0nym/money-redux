package io.github.seud0nym.moneyredux.server;

/**
 * One security as the securities screen edits it.
 *
 * @param version the row's {@code updated_at_ms}; send it back with a {@code PUT} or {@code DELETE}
 * @param currencyLocked the security has a price or a transaction, so its currency cannot change
 * @param hasHistory the security has a price, a split, a transaction or a lot, so it cannot be
 *     deleted (hide or close it instead)
 */
public record SecurityDetail(
    String uid,
    String name,
    String symbol,
    String exchange,
    String kind,
    String currencyCode,
    boolean hidden,
    boolean closed,
    boolean taxExempt,
    String maturityOn,
    String notes,
    long version,
    boolean currencyLocked,
    boolean hasHistory) {}
