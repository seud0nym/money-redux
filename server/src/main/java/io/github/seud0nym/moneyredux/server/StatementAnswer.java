package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * One way to reach a statement's closing balance: tick everything up to the statement date, but for
 * a few transactions.
 *
 * @param leftOut the uids of the transactions dated on or before the statement date that are not on
 *     it, in register order; empty when all of them are on it
 */
public record StatementAnswer(List<String> leftOut) {}
