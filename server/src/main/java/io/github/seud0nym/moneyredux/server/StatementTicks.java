package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * The answer of {@code POST /api/statements/{uid}/ticks}: the statement's figures, and the
 * transactions the request named, those to tick first.
 */
public record StatementTicks(StatementSummary statement, List<StatementTick> transactions) {}
