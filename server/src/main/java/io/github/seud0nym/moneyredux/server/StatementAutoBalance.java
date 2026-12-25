package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * The answer of {@code POST /api/statements/{uid}/auto-balance}.
 *
 * @param outcome {@code ticked}: the one answer is ticked, in place of what was ticked before;
 *     {@code choose}: nothing has changed, and the user picks one of the answers; {@code none}:
 *     nothing fits and nothing has changed
 * @param complete false when the search was cut short, so there can be other answers. A single
 *     answer is then not ticked but offered, as it may not be the only one
 * @param answers the one ticked, or those to choose from, those that leave out the latest
 *     transactions first. To use one, tick the fee, the interest and every listed transaction dated
 *     on or before the statement date but those it leaves out, and untick the rest
 * @param detail the statement as it is now
 */
public record StatementAutoBalance(
    String outcome, boolean complete, List<StatementAnswer> answers, StatementDetail detail) {}
