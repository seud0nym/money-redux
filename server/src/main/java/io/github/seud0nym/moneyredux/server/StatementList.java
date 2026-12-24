package io.github.seud0nym.moneyredux.server;

import java.util.List;

/**
 * The body of {@code GET /api/accounts/{uid}/statements}.
 *
 * @param currency the account's currency
 * @param reconciledBalanceCents the account's reconciled balance: the opening balance to offer for
 *     the next statement
 * @param statements every statement of the account, unfinished ones included, the latest statement
 *     date first
 */
public record StatementList(
    String accountUid,
    String currency,
    long reconciledBalanceCents,
    List<StatementSummary> statements) {}
