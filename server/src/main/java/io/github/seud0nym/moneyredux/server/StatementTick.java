package io.github.seud0nym.moneyredux.server;

/**
 * What a transaction named in {@code POST /api/statements/{uid}/ticks} is afterwards.
 *
 * @param clearedState {@code cleared} when ticked; {@code uncleared} when unticked
 * @param version the transaction's version, as in {@link TxnDetail}
 */
public record StatementTick(String uid, boolean ticked, String clearedState, long version) {}
