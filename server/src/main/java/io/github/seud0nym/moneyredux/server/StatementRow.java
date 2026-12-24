package io.github.seud0nym.moneyredux.server;

/**
 * One transaction in a statement's list.
 *
 * @param ticked whether it is ticked for the statement
 * @param transaction the transaction, as the register shows it, but {@code runningBalanceCents} is
 *     the statement's opening balance and the listed transactions up to and including this one,
 *     ticked or not
 */
public record StatementRow(boolean ticked, RegisterRow transaction) {}
